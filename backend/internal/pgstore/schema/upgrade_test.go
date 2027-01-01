package schema_test

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/pgtest"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/schema"
)

// newer is how many schema files come after version 1.
func newer(t *testing.T) int {
	t.Helper()
	files, err := filepath.Glob("sql/*.sql")
	if err != nil || len(files) < 2 {
		t.Fatalf("%d schema files, %v", len(files), err)
	}
	return len(files) - 1
}

// versionOne makes the database that the release with only 0001 left, its rights included.
func versionOne(t *testing.T, env *pgtest.Env) {
	t.Helper()
	body, err := os.ReadFile("sql/0001_init.sql")
	if err != nil {
		t.Fatal(err)
	}
	sum := sha256.Sum256(body)
	run(t, env.Owner, "CREATE SCHEMA trainer", `CREATE TABLE trainer.schema_migrations (version bigint NOT NULL PRIMARY KEY,
		checksum text NOT NULL, applied_at timestamptz NOT NULL DEFAULT pg_catalog.now())`)
	run(t, env.Owner, schema.Split(string(body))...)
	run(t, env.Owner, "INSERT INTO trainer.schema_migrations (version, checksum) VALUES (1, '"+hex.EncodeToString(sum[:])+"')")
	for _, s := range []string{"USAGE ON SCHEMA trainer", "SELECT, INSERT, UPDATE(last_seen_on), DELETE ON trainer.users",
		"SELECT, INSERT, UPDATE(generation), UPDATE(used), UPDATE(expires_at), UPDATE(revoked), DELETE ON trainer.families",
		"SELECT, INSERT ON trainer.results", "SELECT, INSERT, UPDATE(expires_at), DELETE ON trainer.nonces",
		"SELECT, INSERT, UPDATE(minute), UPDATE(count), DELETE ON trainer.rate_counters",
		"SELECT, INSERT, UPDATE(deleted_at), UPDATE(expires_at), DELETE ON trainer.deletion_records"} {
		run(t, env.Owner, "GRANT "+s+" TO "+env.AppLogin)
	}
}

// oldWrites are the writes of that release, which names neither new column, for the user with this id.
func oldWrites(user, family, result string) []string {
	return []string{
		`INSERT INTO trainer.families (user_id, id, generation, used, created_at, expires_at)
			VALUES ('` + user + `', '` + family + `', 1, false, to_timestamp(1000), now() + interval '1 day')`,
		`UPDATE trainer.families SET generation = 2, used = false, expires_at = now() + interval '60 days' WHERE id = '` + family + `'`,
		`INSERT INTO trainer.results (user_id, id, session_id, programme_id, started_at_epoch_ms, finished_at_epoch_ms,
			active_seconds, completed, exercises, received_at)
			VALUES ('` + user + `', '` + result + `', 's', 'p', 1, 2, 1, true, '[]', to_timestamp(2000))`,
	}
}

// A database with only version 1, with rows, takes the later versions and keeps every row. The release before still writes.
func TestMigrateFromVersionOne(t *testing.T) {
	env := pgtest.NewWith(t, pgtest.Setup{Unmigrated: true})
	versionOne(t, env)
	text := func(sql string) string {
		t.Helper()
		rows, err := env.Owner.Query(t.Context(), sql, nil)
		if err != nil {
			t.Fatal(err)
		}
		s, _ := rows[0].Text(0)
		return s
	}
	user := strings.Repeat("a", 32)
	first, second := strings.Repeat("e", 32), strings.Repeat("f", 32)
	run(t, env.App, `INSERT INTO trainer.users (id, google_key, created_at, last_seen_on)
		VALUES ('`+user+`', '1.`+strings.Repeat("A", 43)+`', to_timestamp(1000), '2030-01-01')`)
	run(t, env.App, oldWrites(user, first, "before")...)
	if got, _ := failed(t, env, env.AppLogin); !slices.Equal(got, []string{checkVersion, checkRights}) {
		t.Fatalf("before: not ok: %q", got)
	}

	const kept = `SELECT CAST(jsonb_build_array((SELECT jsonb_agg(to_jsonb(u)) FROM trainer.users u),
		(SELECT jsonb_agg(to_jsonb(f) - 'advanced_at') FROM trainer.families f), (SELECT jsonb_agg(to_jsonb(r) - 'activity') FROM trainer.results r)) AS text)`
	before, began := text(kept), time.Now()
	var after string
	for i, files := range []int{newer(t), 0} { // the second time changes nothing
		n, err := schema.Migrate(t.Context(), env.Owner, env.AppLogin)
		if err != nil || n != files {
			t.Fatalf("Migrate %d = %d, %v", i, n, err)
		}
		if got, total := failed(t, env, env.AppLogin); len(got) != 0 || total != checkCount {
			t.Fatalf("after: not ok: %q of %d", got, total)
		}
		const added = `SELECT CAST(concat(f.advanced_at, r.activity) AS text) FROM trainer.families f, trainer.results r`
		if i == 0 {
			after = text(added)
		} else if text(added) != after {
			t.Fatal("the second Migrate changed a row")
		}
	}
	if text(kept) != before {
		t.Fatalf("rows changed: %s, then %s", before, text(kept))
	}
	s := pgstore.New(env.App)
	f, err := s.GetFamily(t.Context(), user, first)
	if err != nil || f.Generation != 2 || f.AdvancedAt.Before(began.Add(-2*time.Second)) || f.AdvancedAt.After(time.Now().Add(time.Second)) {
		t.Fatalf("the family counts from %v, %v, migrated at %v", f.AdvancedAt, err, began)
	}
	if got := text(`SELECT activity FROM trainer.results`); got != "training" {
		t.Fatalf("activity = %q", got)
	}

	// Its advance leaves advanced_at as it is, which package session allows for.
	run(t, env.App, oldWrites(user, second, "after")...)
	if g, err := s.GetFamily(t.Context(), user, second); err != nil || g.Generation != 2 || g.AdvancedAt.Before(f.AdvancedAt) {
		t.Fatalf("%+v, %v", g, err)
	}
	// What it stored is training, and is a duplicate of a later upload.
	r := pgstore.Result{ResultID: "after", SessionID: "s", ProgrammeID: "p", Activity: "post_run"}
	if ids, err := s.PutNew(t.Context(), user, time.Now(), []pgstore.Result{r}); err != nil || !slices.Equal(ids, []string{"after"}) {
		t.Fatalf("PutNew = %q, %v", ids, err)
	}
	rows, err := env.Owner.Query(t.Context(), `SELECT CAST(count(*) AS bigint) FROM trainer.results WHERE activity = 'training'`, db.Args{})
	if err != nil {
		t.Fatal(err)
	}
	if n, _ := rows[0].Int(0); n != 2 {
		t.Fatalf("%d training results", n)
	}
}

// A migration that cannot get a lock gives up within seconds and leaves nothing, and works once the lock is gone.
func TestMigrateGivesUpOnALock(t *testing.T) {
	env := pgtest.NewWith(t, pgtest.Setup{Unmigrated: true, Quiet: true})
	versionOne(t, env)
	// The first table to change, and one that comes after others have been changed.
	for _, table := range []string{"families", "results", "nonces"} {
		err := env.App.InTx(t.Context(), func(q db.Querier) error {
			if _, err := q.Query(t.Context(), "SELECT CAST(count(*) AS bigint) FROM trainer."+table, nil); err != nil {
				return err
			}
			began := time.Now()
			ctx, cancel := context.WithTimeout(t.Context(), 20*time.Second)
			defer cancel()
			n, err := schema.Migrate(ctx, env.Owner, env.AppLogin)
			var failed *db.Error
			if table == "nonces" { // only its rights are set, which waits for no reader
				if n != newer(t) || err != nil {
					t.Errorf("%s: Migrate = %d, %v", table, n, err)
				}
				return nil
			}
			if n != 0 || !errors.As(err, &failed) || failed.Code != "55P03" || !failed.Busy || time.Since(began) > 10*time.Second {
				t.Errorf("%s: Migrate = %d, %v after %v", table, n, err, time.Since(began))
			}
			return nil
		})
		if err != nil {
			t.Fatal(err)
		}
		want := []string{checkVersion, checkRights}
		if table == "nonces" {
			want = nil
		}
		if got, _ := failed(t, env, env.AppLogin); !slices.Equal(got, want) {
			t.Fatalf("%s: not ok: %q", table, got)
		}
		rows, err := env.Owner.Query(t.Context(), `SELECT CAST(count(*) AS bigint) FROM information_schema.columns
			WHERE table_schema = 'trainer' AND (column_name IN ('advanced_at', 'activity') OR table_name IN ('inactive_deletions', 'progress_days', 'web_sessions'))`, nil)
		if err != nil {
			t.Fatal(err)
		}
		if n, _ := rows[0].Int(0); (n != 0) != (table == "nonces") {
			t.Fatalf("%s: %d new columns", table, n)
		}
		// The limit ends with the migration's transaction.
		rows, err = env.Owner.Query(t.Context(), `SELECT pg_catalog.current_setting('lock_timeout')`, nil)
		if err != nil {
			t.Fatal(err)
		}
		if limit, _ := rows[0].Text(0); limit != "0" {
			t.Fatalf("%s: lock_timeout is %q afterwards", table, limit)
		}
	}
}
