package pgstore_test

import (
	"errors"
	"testing"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/pgtest"
)

// The store works with these rights (TestEveryOperation runs it all as the app login); the app login
// can do nothing to the schema.
func TestAppLoginCannot(t *testing.T) {
	env := pgtest.NewWith(t, pgtest.Setup{Quiet: true})
	refused := func(sql string) {
		t.Helper()
		_, err := env.App.Query(t.Context(), sql, nil)
		var failed *db.Error
		if !errors.As(err, &failed) || failed.Code != "42501" {
			t.Errorf("%s: %v, want permission denied", sql, err)
		}
	}
	for _, sql := range []string{
		"CREATE TABLE trainer.t (x int)",
		"CREATE TABLE public.t (x int)",
		"CREATE SCHEMA other",
		"CREATE TEMPORARY TABLE t (x int)",
		"ALTER TABLE trainer.users ADD COLUMN x int",
		"DROP TABLE trainer.users",
		"DROP SCHEMA trainer CASCADE",
		"DROP INDEX trainer.users_last_seen",
		"CREATE INDEX i ON trainer.users (created_at)",
		"UPDATE trainer.results SET completed = true",
		"DELETE FROM trainer.results",
		"UPDATE trainer.progress_days SET day = 1",
		"UPDATE trainer.progress_programmes SET id = 'x'",
		"UPDATE trainer.users SET google_key = 'x'",
		"UPDATE trainer.users SET id = 'x'",
		"UPDATE trainer.families SET user_id = 'x'",
		"UPDATE trainer.nonces SET hash = 'x'",
		"SELECT version FROM trainer.schema_migrations",
		"INSERT INTO trainer.schema_migrations (version, checksum) VALUES (9, 'x')",
		"CREATE ROLE " + env.AppLogin + "_more",
		"CREATE DATABASE " + env.AppLogin + "_more",
	} {
		refused(sql)
	}
	for _, table := range []string{"users", "families", "results", "progress_programmes", "progress_days", "nonces", "rate_counters", "deletion_records", "inactive_deletions", "schema_migrations"} {
		refused("TRUNCATE trainer." + table)
	}
	// GRANT without the grant option is a warning, not an error: nothing is given.
	if _, err := env.App.Query(t.Context(), "GRANT SELECT ON trainer.users TO PUBLIC", nil); err == nil {
		rows, err := env.Owner.Query(t.Context(), `SELECT CAST(count(*) AS bigint) FROM information_schema.role_table_grants
			WHERE table_schema = 'trainer' AND grantee = 'PUBLIC'`, nil)
		want(t, err, nil)
		if n, _ := rows[0].Int(0); n != 0 {
			t.Error("the app login granted a right")
		}
	}
}
