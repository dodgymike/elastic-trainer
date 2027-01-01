// The constraints as a safety net, and validation that never lets a value reach them.
package pgstore_test

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"slices"
	"strings"
	"testing"
	"time"
	"unicode/utf8"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgconn"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/pgtest"
	"github.com/dodgymike/elastic-trainer/backend/internal/results"
)

// direct is a connection that shows which constraint refused a row. Use it on a Quiet database only.
func direct(t *testing.T, url string) *pgx.Conn {
	t.Helper()
	conn, err := pgx.Connect(t.Context(), url)
	if err != nil {
		t.Fatal("cannot connect")
	}
	t.Cleanup(func() { _ = conn.Close(context.Background()) })
	return conn
}

type column struct{ name, value string }

// Each table's good row; a case replaces one or more of its values with SQL.
var rows = map[string][]column{
	"users": {{"id", "'" + strings.Repeat("a", 32) + "'"}, {"google_key", "'1." + strings.Repeat("A", 43) + "'"},
		{"created_at", "now()"}, {"last_seen_on", "current_date"}},
	"families": {{"user_id", "'" + markerUser + "'"}, {"id", "'" + strings.Repeat("e", 32) + "'"}, {"generation", "1"},
		{"used", "false"}, {"created_at", "to_timestamp(10)"}, {"expires_at", "to_timestamp(11)"}, {"revoked", "false"}, {"advanced_at", "now()"}},
	"results": {{"user_id", "'" + markerUser + "'"}, {"id", "'r2'"}, {"session_id", "'s'"}, {"programme_id", "'p'"},
		{"started_at_epoch_ms", "0"}, {"finished_at_epoch_ms", "0"}, {"active_seconds", "0"}, {"completed", "true"}, {"activity", "'post_run'"},
		{"exercises", "jsonb_build_array()"}, {"received_at", "now()"}},
	"progress_programmes": {{"user_id", "'" + markerUser + "'"}, {"id", "'q'"}, {"cleared_at_epoch_ms", "-1"}},
	"progress_days": {{"user_id", "'" + markerUser + "'"}, {"programme_id", "'p'"}, {"day", "0"}, {"done", "false"},
		{"changed_at_epoch_ms", "0"}},
	"nonces":             {{"hash", "'" + strings.Repeat("a", 64) + "'"}, {"expires_at", "now()"}},
	"deletion_records":   {{"user_id", "'" + strings.Repeat("a", 32) + "'"}, {"deleted_at", "to_timestamp(10)"}, {"expires_at", "to_timestamp(11)"}},
	"rate_counters":      {{"user_id", "'" + markerUser + "'"}, {"minute", "1"}, {"count", "1"}},
	"inactive_deletions": {{"day", "current_date"}, {"count", "1"}},
	"web_sessions":       {{"hash", "'" + strings.Repeat("a", 64) + "'"}, {"user_id", "'" + markerUser + "'"}, {"created_at", "now()"}, {"last_used_at", "now()"}},
	"schema_migrations":  {{"version", "999"}, {"checksum", "'x'"}, {"applied_at", "now()"}},
}

func insert(table string, change map[string]string) string {
	var names, values []string
	for _, c := range rows[table] {
		names = append(names, c.name)
		if v, ok := change[c.name]; ok {
			c.value = v
		}
		values = append(values, c.value)
	}
	return "INSERT INTO trainer." + table + " (" + strings.Join(names, ",") + ") VALUES (" + strings.Join(values, ",") + ")"
}

func TestEveryConstraintRefuses(t *testing.T) {
	env := pgtest.NewWith(t, pgtest.Setup{Quiet: true})
	ctx := t.Context()
	conn := direct(t, env.OwnerURL)
	exec := func(sql string) *pgconn.PgError {
		t.Helper()
		tx, err := conn.Begin(ctx)
		want(t, err, nil)
		defer func() { _ = tx.Rollback(ctx) }()
		_, err = tx.Exec(ctx, sql)
		var server *pgconn.PgError
		if err != nil && !errors.As(err, &server) {
			t.Fatal(err)
		}
		return server
	}
	if _, err := conn.Exec(ctx, insert("users", map[string]string{"id": "'" + markerUser + "'", "google_key": "'2." + strings.Repeat("B", 43) + "'"})); err != nil {
		t.Fatal(err)
	}
	// The programme that the good row of progress_days belongs to.
	if _, err := conn.Exec(ctx, insert("progress_programmes", map[string]string{"id": "'p'"})); err != nil {
		t.Fatal(err)
	}
	for table := range rows {
		if e := exec(insert(table, nil)); e != nil {
			t.Fatalf("the good row of %s is refused: %s", table, e.Code)
		}
	}

	quote := func(s string) string { return "'" + s + "'" }
	long := quote(strings.Repeat("a", 65))
	over := func(n int64) string { return fmt.Sprint(n + 1) }
	elements := func(n int) string {
		return fmt.Sprintf("(SELECT jsonb_agg(i) FROM generate_series(1,%d) i)", n)
	}
	covered := map[string]bool{}
	for _, c := range []struct {
		table, constraint string
		change            map[string]string
	}{
		{"users", "users_id_check", map[string]string{"id": quote(strings.Repeat("A", 32))}},
		{"users", "users_id_check", map[string]string{"id": quote(strings.Repeat("a", 31))}},
		{"users", "users_id_check", map[string]string{"id": quote(strings.Repeat("a", 33))}},
		{"users", "users_google_key_check", map[string]string{"google_key": quote("someone@example.invalid")}},
		{"users", "users_google_key_check", map[string]string{"google_key": quote("0." + strings.Repeat("A", 43))}},
		{"users", "users_google_key_check", map[string]string{"google_key": quote("1000." + strings.Repeat("A", 43))}},
		{"users", "users_google_key_check", map[string]string{"google_key": quote("1." + strings.Repeat("A", 42))}},
		{"users", "users_google_key_check", map[string]string{"google_key": quote("1." + strings.Repeat("A", 44))}},
		{"users", "users_pkey", map[string]string{"id": quote(markerUser)}},
		{"users", "users_google_key_key", map[string]string{"google_key": quote("2." + strings.Repeat("B", 43))}},
		{"families", "families_id_check", map[string]string{"id": "'x'"}},
		{"families", "families_generation_check", map[string]string{"generation": "0"}},
		{"families", "families_check", map[string]string{"expires_at": "to_timestamp(10)"}},
		{"families", "families_user_id_fkey", map[string]string{"user_id": quote(strings.Repeat("9", 32))}},
		{"results", "results_id_check", map[string]string{"id": "''"}},
		{"results", "results_id_check", map[string]string{"id": long}},
		{"results", "results_id_check", map[string]string{"id": "'a b'"}},
		{"results", "results_id_check", map[string]string{"id": "E'a\\n'"}},
		{"results", "results_session_id_check", map[string]string{"session_id": long}},
		{"results", "results_programme_id_check", map[string]string{"programme_id": long}},
		{"results", "results_started_at_epoch_ms_check", map[string]string{"started_at_epoch_ms": "-1"}},
		// A start beyond the limit needs a finish beyond it too (or before the start), so another check answers.
		{"results", "results_finished_at_epoch_ms_check", map[string]string{"started_at_epoch_ms": over(results.MaxInteger), "finished_at_epoch_ms": over(results.MaxInteger)}},
		{"results", "results_finished_at_epoch_ms_check", map[string]string{"finished_at_epoch_ms": over(results.MaxInteger)}},
		{"results", "results_active_seconds_check", map[string]string{"active_seconds": "-1"}},
		{"results", "results_active_seconds_check", map[string]string{"active_seconds": over(results.MaxActiveSeconds)}},
		{"results", "results_activity_check", map[string]string{"activity": "'Training'"}},
		{"results", "results_activity_check", map[string]string{"activity": "''"}},
		{"results", "results_exercises_check", map[string]string{"exercises": "jsonb_build_object()"}},
		{"results", "results_exercises_check", map[string]string{"exercises": "'null'::jsonb"}},
		{"results", "results_exercises_check", map[string]string{"exercises": elements(results.MaxExercises + 1)}},
		{"results", "results_check", map[string]string{"started_at_epoch_ms": "2", "finished_at_epoch_ms": "1"}},
		{"results", "results_user_id_fkey", map[string]string{"user_id": quote(strings.Repeat("9", 32))}},
		{"progress_programmes", "progress_programmes_id_check", map[string]string{"id": long}},
		{"progress_programmes", "progress_programmes_id_check", map[string]string{"id": "'a b'"}},
		{"progress_programmes", "progress_programmes_cleared_at_epoch_ms_check", map[string]string{"cleared_at_epoch_ms": "-2"}},
		{"progress_programmes", "progress_programmes_cleared_at_epoch_ms_check", map[string]string{"cleared_at_epoch_ms": over(results.MaxInteger)}},
		{"progress_programmes", "progress_programmes_user_id_fkey", map[string]string{"user_id": quote(strings.Repeat("9", 32))}},
		{"progress_days", "progress_days_day_check", map[string]string{"day": "-1"}},
		{"progress_days", "progress_days_day_check", map[string]string{"day": over(results.MaxDay)}},
		{"progress_days", "progress_days_changed_at_epoch_ms_check", map[string]string{"changed_at_epoch_ms": "-1"}},
		{"progress_days", "progress_days_changed_at_epoch_ms_check", map[string]string{"changed_at_epoch_ms": over(results.MaxInteger)}},
		{"progress_days", "progress_days_user_id_programme_id_fkey", map[string]string{"programme_id": "'other'"}},
		{"progress_days", "progress_days_user_id_programme_id_fkey", map[string]string{"user_id": quote(strings.Repeat("9", 32))}},
		{"nonces", "nonces_hash_check", map[string]string{"hash": "'ab'"}},
		{"deletion_records", "deletion_records_user_id_check", map[string]string{"user_id": "'x'"}},
		{"deletion_records", "deletion_records_check", map[string]string{"expires_at": "to_timestamp(10)"}},
		{"rate_counters", "rate_counters_count_check", map[string]string{"count": "0"}},
		{"inactive_deletions", "inactive_deletions_count_check", map[string]string{"count": "0"}},
		{"web_sessions", "web_sessions_hash_check", map[string]string{"hash": quote(strings.Repeat("A", 64))}},
		{"web_sessions", "web_sessions_hash_check", map[string]string{"hash": quote(strings.Repeat("a", 63))}},
		{"web_sessions", "web_sessions_check", map[string]string{"last_used_at": "now() - interval '1 second'"}},
		{"web_sessions", "web_sessions_user_id_fkey", map[string]string{"user_id": quote(strings.Repeat("9", 32))}},
		{"rate_counters", "rate_counters_user_id_fkey", map[string]string{"user_id": quote(strings.Repeat("9", 32))}},
	} {
		e := exec(insert(c.table, c.change))
		if e == nil || e.ConstraintName != c.constraint {
			t.Errorf("%s %v: refused by %v, want %s", c.table, c.change, e, c.constraint)
		}
		covered[c.constraint] = true
	}
	// The primary keys not tried above.
	for _, table := range []string{"families", "results", "progress_programmes", "progress_days", "nonces", "deletion_records", "rate_counters", "inactive_deletions", "web_sessions", "schema_migrations"} {
		change := map[string]string(nil)
		if table == "schema_migrations" {
			change = map[string]string{"version": "1"}
		}
		tx, err := conn.Begin(ctx)
		want(t, err, nil)
		_, first := tx.Exec(ctx, insert(table, change))
		second := first
		if first == nil {
			_, second = tx.Exec(ctx, insert(table, change))
		}
		_ = tx.Rollback(ctx)
		var server *pgconn.PgError
		if !errors.As(second, &server) || server.Code != "23505" || server.ConstraintName != table+"_pkey" {
			t.Errorf("%s: duplicate gave %v", table, second)
		}
		covered[table+"_pkey"] = true
	}

	// Every constraint the database has was tried.
	catalog, err := conn.Query(ctx, `SELECT conname FROM pg_constraint WHERE connamespace = 'trainer'::regnamespace`)
	want(t, err, nil)
	names, err := pgx.CollectRows(catalog, pgx.RowTo[string])
	want(t, err, nil)
	for _, n := range names {
		if !covered[n] {
			t.Errorf("constraint %s was not tried", n)
		}
	}
	if len(names) != len(covered) {
		t.Errorf("%d constraints in the database, %d tried", len(names), len(covered))
	}

	// NOT NULL on every column.
	nulls := 0
	for table, columns := range rows {
		for _, c := range columns {
			e := exec(insert(table, map[string]string{c.name: "NULL"}))
			if e == nil || e.Code != "23502" || e.ColumnName != c.name {
				t.Errorf("%s.%s: null gave %v", table, c.name, e)
			}
			nulls++
		}
	}
	var columns int
	want(t, conn.QueryRow(ctx, `SELECT count(*) FROM information_schema.columns WHERE table_schema = 'trainer'`).Scan(&columns), nil)
	if nulls != columns {
		t.Errorf("%d columns tried of %d", nulls, columns)
	}

	// A deleted user takes every row with them.
	for _, table := range []string{"families", "results", "progress_days", "rate_counters", "web_sessions"} {
		_, err := conn.Exec(ctx, insert(table, nil))
		want(t, err, nil)
	}
	_, err = conn.Exec(ctx, `DELETE FROM trainer.users`)
	want(t, err, nil)
	var left int
	want(t, conn.QueryRow(ctx, `SELECT (SELECT count(*) FROM trainer.families) + (SELECT count(*) FROM trainer.results)
		+ (SELECT count(*) FROM trainer.progress_programmes) + (SELECT count(*) FROM trainer.progress_days)
		+ (SELECT count(*) FROM trainer.rate_counters) + (SELECT count(*) FROM trainer.web_sessions)`).Scan(&left), nil)
	if left != 0 {
		t.Errorf("%d rows did not cascade", left)
	}
}

// The limits of package results are stored at their extremes, and one beyond is refused unsent. The
// parser and the store agree on each.
func TestLimitsMatchPackageResults(t *testing.T) {
	e := newEnv(t)
	u := e.user()
	a := throughResults{e.s}
	base := func() results.Result {
		return results.Result{ResultID: "r", SessionID: "s", ProgrammeID: "p", Activity: "training",
			Exercises: []results.Exercise{{ExerciseID: "e"}}}
	}
	now := time.UnixMilli(results.MaxInteger) // so that nothing is "in the future"
	n := 0
	check := func(name string, ok bool, change func(*results.Result)) {
		t.Helper()
		n++
		r := base()
		change(&r)
		r.ResultID = strings.ReplaceAll(r.ResultID, "%n", fmt.Sprint(n))
		body, err := json.Marshal(map[string]any{"results": []results.Result{r}})
		want(t, err, nil)
		parsed, err := results.Parse(body, now)
		want(t, err, nil)
		if parsedOK := parsed[0].Rejection == nil; parsedOK != ok {
			t.Errorf("%s: package results accepts = %v, want %v", name, parsedOK, ok)
		}
		e.rec.take()
		_, err = a.PutNew(e.ctx, u.ID, e.now, []results.Result{r})
		if ok {
			if err != nil {
				t.Errorf("%s: %v", name, err)
			}
		} else if !errors.Is(err, pgstore.ErrInvalid) || len(e.rec.take()) != 0 {
			t.Errorf("%s: error = %v, or a request was sent", name, err)
		}
	}
	id := func(r *results.Result, v string) { r.ResultID = v }
	for _, f := range []struct {
		name string
		set  func(*results.Result, string)
	}{
		{"result id", id},
		{"session id", func(r *results.Result, v string) { r.ResultID, r.SessionID = "id%n", v }},
		{"programme id", func(r *results.Result, v string) { r.ResultID, r.ProgrammeID = "id%n", v }},
		{"exercise id", func(r *results.Result, v string) { r.ResultID, r.Exercises[0].ExerciseID = "id%n", v }},
	} {
		longest := strings.Repeat("Z", results.MaxIDLength)
		check(f.name+" longest", true, func(r *results.Result) { f.set(r, longest) })
		check(f.name+" too long", false, func(r *results.Result) { f.set(r, longest+"Z") })
		check(f.name+" empty", false, func(r *results.Result) { f.set(r, "") })
		check(f.name+" every kind of character", true, func(r *results.Result) { f.set(r, "AZaz09._:-") })
		for _, bad := range []string{" ", "/", "#", "|", "+", "=", "\n", "\x00", "é", "\uff11", "\\", "'", "\"", "@", "[", "`", "{", ";"} {
			check(fmt.Sprintf("%s with %q", f.name, bad), false, func(r *results.Result) { f.set(r, "a"+bad) })
		}
	}
	number := func(name string, max int64, set func(*results.Result, int64)) {
		check(name+" 0", true, func(r *results.Result) { r.ResultID = "n%n"; set(r, 0) })
		check(name+" max", true, func(r *results.Result) { r.ResultID = "n%n"; set(r, max) })
		check(name+" max+1", false, func(r *results.Result) { r.ResultID = "n%n"; set(r, max+1) })
		check(name+" -1", false, func(r *results.Result) { r.ResultID = "n%n"; set(r, -1) })
	}
	number("started", results.MaxInteger, func(r *results.Result, v int64) {
		r.StartedAtEpochMs, r.FinishedAtEpochMs = v, max(v, 0)
	})
	number("finished", results.MaxInteger, func(r *results.Result, v int64) { r.FinishedAtEpochMs = v })
	number("active", results.MaxActiveSeconds, func(r *results.Result, v int64) { r.ActiveSeconds = v })
	number("sets", results.MaxSetsCompleted, func(r *results.Result, v int64) { r.Exercises[0].SetsCompleted = v })
	number("reps", results.MaxRepsCompleted, func(r *results.Result, v int64) { r.Exercises[0].RepsCompleted = v })
	number("work", results.MaxWorkSeconds, func(r *results.Result, v int64) { r.Exercises[0].WorkSeconds = v })
	for v, ok := range map[results.Activity]bool{"training": true, "post_run": true, "": false, "Training": false, "post-run": false, "other": false} {
		check(fmt.Sprintf("activity %q", v), ok, func(r *results.Result) { r.ResultID, r.Activity = "n%n", v })
	}
	check("finished before started", false, func(r *results.Result) { r.ResultID, r.StartedAtEpochMs = "n%n", 1 })
	many := func(count int) func(*results.Result) {
		return func(r *results.Result) {
			r.ResultID = "n%n"
			r.Exercises = slices.Repeat([]results.Exercise{{ExerciseID: "e"}}, count)
		}
	}
	check("most exercises", true, many(results.MaxExercises))
	check("too many exercises", false, many(results.MaxExercises+1))

	// The batch limit.
	ids := make([]string, results.MaxResults+1)
	for i := range ids {
		ids[i] = fmt.Sprint("batch", i)
	}
	e.putNew(u.ID, batch(ids[:results.MaxResults]...), nil, nil)
	e.rec.take()
	e.putNew(u.ID, batch(ids...), nil, pgstore.ErrInvalid)
	for _, b := range [][]pgstore.Result{nil, {}, batch("a", "b", "a")} {
		e.putNew(u.ID, b, nil, pgstore.ErrInvalid)
	}
	if len(e.rec.take()) != 0 {
		t.Fatal("an invalid batch was sent")
	}
	t.Logf("%d field cases", n)
}

// Every single character: the validator accepts it in an id exactly when the constraint does.
func TestIDCharactersMatchTheConstraint(t *testing.T) {
	e := newEnv(t)
	u := e.user()
	var all []rune
	for r := rune(1); r < 0x250; r++ {
		all = append(all, r)
	}
	all = append(all, 0x212a, 0x17f, 0x661, 0xff11, 0xff41, utf8.MaxRune) // lookalikes of ASCII
	for _, r := range all {
		id := "a" + string(r)
		row := e.sql(`SELECT CAST(CAST(:id AS text) ~ '^[A-Za-z0-9._:-]{1,64}$' AS boolean) FROM trainer.users LIMIT 1`, db.Args{"id": id})
		constraint, _ := row[0].Bool(0)
		_, err := e.s.PutNew(e.ctx, u.ID, e.now, batch(id))
		if (err == nil) != constraint || err != nil && !errors.Is(err, pgstore.ErrInvalid) {
			t.Errorf("%q: validator %v, constraint accepts %v", r, err, constraint)
		}
	}
}

// Times and generations at the edges of validation: none may make a statement fail.
func TestEdgeTimesAndGenerations(t *testing.T) {
	e := newEnv(t)
	first := time.Date(2000, 1, 1, 0, 0, 0, 0, time.UTC)
	last := time.Date(2999, 12, 31, 23, 59, 59, 999_999_999, time.UTC)
	zoned := last.In(time.FixedZone("ahead", 14*3600)) // the year 3000 locally
	for i, now := range []time.Time{first, last.Add(-time.Second), zoned.Add(-time.Second), first.Add(999 * time.Millisecond)} {
		e.now = now
		key := e.GoogleKey()
		u := e.signIn(key)
		e.signIn(key)
		for _, expiry := range []time.Time{now.Truncate(time.Second).Add(time.Second), last} {
			f, err := e.s.CreateFamily(e.ctx, u.ID, newID(), expiry)
			want(t, err, nil)
			want(t, e.s.MarkFamilyUsed(e.ctx, u.ID, f.ID, 1), nil)
			want(t, e.s.AdvanceFamily(e.ctx, u.ID, f.ID, 1, expiry), nil)
			_, err = e.s.GetFamily(e.ctx, u.ID, f.ID)
			want(t, err, nil)
		}
		_, err := e.s.CreateFamily(e.ctx, u.ID, newID(), first)
		want(t, err, pgstore.ErrInvalid)
		for _, at := range []time.Time{first, last} {
			_, err = e.s.PutNew(e.ctx, u.ID, at, batch(fmt.Sprint("t", at.Unix())))
			want(t, err, nil)
			_, err = deleteInactive(e.ctx, e.s, at, 1000)
			want(t, err, nil)
		}
		want(t, e.s.ConsumeNonce(e.ctx, pgstore.NonceHash{byte(i)}, last), nil) // stored into the year 3000
		u = e.signIn(key)
		_, err = e.s.IncrementRate(e.ctx, u.ID)
		want(t, err, nil)
		want(t, e.s.TouchLastSeen(e.ctx, pgstore.User{ID: u.ID}), nil)
		_, err = e.s.DeleteExpired(e.ctx, 1000)
		want(t, err, nil)
		want(t, e.s.DeleteUser(e.ctx, u.ID), nil) // the record may expire in the year 3000
		_, err = e.s.IsDeleted(e.ctx, u.ID)
		want(t, err, nil)
		_, err = e.s.ListDeletionRecords(e.ctx, "", 1000)
		want(t, err, nil)
	}

	// The largest generation can still be advanced, to one that is then refused as an argument.
	e.now = testNow
	u := e.user()
	f := e.family(u)
	e.sql(`UPDATE trainer.families SET generation = CAST(:g AS bigint) WHERE id = CAST(:f AS text)`, db.Args{"g": int64(1 << 53), "f": f.ID})
	want(t, e.s.MarkFamilyUsed(e.ctx, u.ID, f.ID, 1<<53), nil)
	want(t, e.s.AdvanceFamily(e.ctx, u.ID, f.ID, 1<<53, f.ExpiresAt), nil)
	got, err := e.s.GetFamily(e.ctx, u.ID, f.ID)
	want(t, err, nil)
	if got.Generation != 1<<53+1 {
		t.Fatalf("generation = %d", got.Generation)
	}
}
