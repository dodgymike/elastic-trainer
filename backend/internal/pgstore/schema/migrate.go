package schema

import (
	"context"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
)

// lockKey is this program's advisory lock, which makes concurrent migrations take turns.
const lockKey int64 = 0x7472_6169_6e65_72

const (
	// Run first in each transaction, so that no name or operator resolves to an object someone else made.
	sqlSearchPath = `SET LOCAL search_path = pg_catalog, pg_temp`

	// A statement that waits longer for a lock fails the migration, which can then be run again: while it waits,
	// it holds up the app's own statements.
	sqlLockTimeout = `SET LOCAL lock_timeout = '3s'`

	// Not 0 if our schema exists and it or a relation in it belongs to someone other than the login running
	// this, or it holds any function, as ours has none.
	sqlForeign = `SELECT CAST(pg_catalog.count(*) AS bigint) FROM pg_catalog.pg_namespace n
JOIN pg_catalog.pg_roles r ON r.rolname = current_user
WHERE n.nspname = 'trainer' AND (n.nspowner <> r.oid
    OR EXISTS (SELECT 1 FROM pg_catalog.pg_class c WHERE c.relnamespace = n.oid AND c.relowner <> r.oid)
    OR EXISTS (SELECT 1 FROM pg_catalog.pg_proc p WHERE p.pronamespace = n.oid))`

	// 1 if our schema exists and belongs to the login running this.
	sqlOwned = `SELECT CAST(pg_catalog.count(*) AS bigint) FROM pg_catalog.pg_namespace n
JOIN pg_catalog.pg_roles r ON r.oid = n.nspowner
WHERE n.nspname = 'trainer' AND r.rolname = current_user`

	sqlLock          = `SELECT CAST(pg_catalog.pg_advisory_xact_lock(CAST(:key AS bigint)) AS text)`
	sqlLoginUsable   = `SELECT CAST(pg_catalog.count(*) AS bigint) FROM pg_catalog.pg_roles WHERE rolname = CAST(:login AS text) AND rolname <> current_user`
	sqlCreateSchema  = `CREATE SCHEMA IF NOT EXISTS trainer`
	sqlCreateVersion = `CREATE TABLE IF NOT EXISTS trainer.schema_migrations (
    version    bigint NOT NULL PRIMARY KEY,
    checksum   text NOT NULL,
    applied_at timestamptz NOT NULL DEFAULT pg_catalog.now()
)`
	sqlVersions      = `SELECT CAST(version AS bigint), CAST(checksum AS text) FROM trainer.schema_migrations ORDER BY version`
	sqlRecordVersion = `INSERT INTO trainer.schema_migrations (version, checksum) VALUES (CAST(:version AS bigint), CAST(:checksum AS text))`
)

// grant is what the app login may do with one table. Each privilege is a name, or name(column).
type grant struct {
	table      string
	privileges []string
}

// appGrants is the whole of the app login's rights on our tables. FOR UPDATE and FOR KEY SHARE need
// UPDATE on at least one column.
var appGrants = []grant{
	{"users", []string{"SELECT", "INSERT", "UPDATE(last_seen_on)", "DELETE"}},
	{"families", []string{"SELECT", "INSERT", "UPDATE(generation)", "UPDATE(used)", "UPDATE(expires_at)", "UPDATE(revoked)",
		"UPDATE(advanced_at)", "DELETE"}},
	{"results", []string{"SELECT", "INSERT"}},
	{"progress_programmes", []string{"SELECT", "INSERT", "UPDATE(cleared_at_epoch_ms)", "DELETE"}},
	{"progress_days", []string{"SELECT", "INSERT", "UPDATE(done)", "UPDATE(changed_at_epoch_ms)", "DELETE"}},
	{"nonces", []string{"SELECT", "INSERT", "UPDATE(expires_at)", "DELETE"}},
	{"rate_counters", []string{"SELECT", "INSERT", "UPDATE(minute)", "UPDATE(count)", "DELETE"}},
	{"deletion_records", []string{"SELECT", "INSERT", "UPDATE(deleted_at)", "UPDATE(expires_at)", "DELETE"}},
	{"inactive_deletions", []string{"SELECT", "INSERT", "UPDATE(count)", "DELETE"}},
	{"web_sessions", []string{"SELECT", "INSERT", "UPDATE(last_used_at)", "DELETE"}},
}

// Migrate applies the missing schema files and resets the app login's rights, in one transaction.
// It may be run again at any time, also after it gave up waiting for a lock (a busy db.Error, 55P03).
// It returns how many files it applied.
func Migrate(ctx context.Context, database db.DB, appLogin string) (int, error) {
	if !validLogin(appLogin) {
		return 0, ErrLogin
	}
	wanted, err := migrations()
	if err != nil {
		return 0, err
	}
	applied := 0
	err = database.InTx(ctx, func(q db.Querier) error {
		applied = 0
		if err := run(ctx, q, sqlSearchPath, sqlLockTimeout); err != nil {
			return err
		}
		if _, err := q.Query(ctx, sqlLock, db.Args{"key": lockKey}); err != nil {
			return err
		}
		if err := checkForeign(ctx, q); err != nil {
			return err
		}
		usable, err := count(ctx, q, sqlLoginUsable, db.Args{"login": appLogin})
		if err != nil {
			return err
		}
		if usable != 1 {
			return ErrLogin
		}
		if err := run(ctx, q, sqlCreateSchema, sqlCreateVersion); err != nil {
			return err
		}
		// Again: IF NOT EXISTS accepts what another login made since the first check.
		if err := checkForeign(ctx, q); err != nil {
			return err
		}
		have, err := versions(ctx, q)
		if err != nil {
			return err
		}
		if err := compare(wanted, have); err != nil {
			return err
		}
		for _, m := range wanted[len(have):] {
			if err := run(ctx, q, m.statements...); err != nil {
				return err
			}
			if _, err := q.Query(ctx, sqlRecordVersion, db.Args{"version": m.version, "checksum": m.checksum}); err != nil {
				return err
			}
			applied++
		}
		return run(ctx, q, grantStatements(appLogin)...)
	})
	if err != nil {
		return 0, err
	}
	return applied, nil
}

// checkForeign returns ErrForeign unless nothing in our schema, if it exists, is another login's.
func checkForeign(ctx context.Context, q db.Querier) error {
	foreign, err := count(ctx, q, sqlForeign, nil)
	if err == nil && foreign != 0 {
		return ErrForeign
	}
	return err
}

// checkOwned returns ErrForeign unless our schema exists and all of it is this login's. No other login can
// then replace the schema, or add to it unless this login lets it. The ownership check comes last, to
// refuse a schema made since the first.
func checkOwned(ctx context.Context, q db.Querier) error {
	if err := checkForeign(ctx, q); err != nil {
		return err
	}
	owned, err := count(ctx, q, sqlOwned, nil)
	if err == nil && owned != 1 {
		return ErrForeign
	}
	return err
}

// grantStatements takes every right away and then gives back appGrants. appLogin has been validated.
func grantStatements(appLogin string) []string {
	app := `"` + appLogin + `"`
	statements := []string{
		"REVOKE ALL ON SCHEMA trainer FROM PUBLIC, " + app,
		"REVOKE ALL ON TABLE trainer.schema_migrations FROM PUBLIC, " + app,
		"GRANT USAGE ON SCHEMA trainer TO " + app,
	}
	for _, g := range appGrants {
		list := ""
		for i, p := range g.privileges {
			if i > 0 {
				list += ", "
			}
			list += p
		}
		statements = append(statements,
			"REVOKE ALL ON TABLE trainer."+g.table+" FROM PUBLIC, "+app,
			"GRANT "+list+" ON TABLE trainer."+g.table+" TO "+app)
	}
	return statements
}

func run(ctx context.Context, q db.Querier, statements ...string) error {
	for _, s := range statements {
		if _, err := q.Query(ctx, s, nil); err != nil {
			return err
		}
	}
	return nil
}

func count(ctx context.Context, q db.Querier, sql string, args db.Args) (int64, error) {
	rows, err := q.Query(ctx, sql, args)
	if err != nil {
		return 0, err
	}
	if len(rows) != 1 {
		return 0, ErrReply
	}
	n, ok := rows[0].Int(0)
	if !ok {
		return 0, ErrReply
	}
	return n, nil
}

type version struct {
	number   int64
	checksum string
}

func versions(ctx context.Context, q db.Querier) ([]version, error) {
	rows, err := q.Query(ctx, sqlVersions, nil)
	if err != nil {
		return nil, err
	}
	out := make([]version, len(rows))
	for i, r := range rows {
		number, ok1 := r.Int(0)
		checksum, ok2 := r.Text(1)
		if !ok1 || !ok2 {
			return nil, ErrReply
		}
		out[i] = version{number, checksum}
	}
	return out, nil
}

// compare accepts applied versions that are a prefix of the wanted ones.
func compare(wanted []migration, have []version) error {
	if len(have) > len(wanted) {
		return ErrNewer
	}
	for i, v := range have {
		if v.number != wanted[i].version || v.checksum != wanted[i].checksum {
			return ErrChanged
		}
	}
	return nil
}
