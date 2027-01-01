package deletion

import (
	"context"
	"encoding/json"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
)

// The operations a restore needs and pgstore lacks, shaped like its own so that they can move there.

const maxImport, maxFamilies = 500, 1000

const (
	// An id with a users row is skipped: there is never a record for an account that carries on. A record
	// already there stays.
	sqlImportRecords = `WITH ins AS (
    INSERT INTO trainer.deletion_records (user_id, deleted_at, expires_at)
    SELECT x.user_id, pg_catalog.to_timestamp(x.deleted), pg_catalog.to_timestamp(x.expires)
    FROM pg_catalog.jsonb_to_recordset(CAST(CAST(:records AS text) AS jsonb)) AS x(user_id text, deleted bigint, expires bigint)
    WHERE NOT EXISTS (SELECT 1 FROM trainer.users AS u WHERE u.id = x.user_id)
    ON CONFLICT (user_id) DO NOTHING
    RETURNING user_id
)
SELECT CAST(pg_catalog.count(*) AS bigint) FROM ins`

	// An account still in the copy is not counted: deleting it writes its own record.
	sqlCountMissingRecords = `SELECT CAST(pg_catalog.count(*) AS bigint)
FROM pg_catalog.jsonb_to_recordset(CAST(CAST(:records AS text) AS jsonb)) AS x(user_id text, deleted bigint, expires bigint)
WHERE NOT EXISTS (SELECT 1 FROM trainer.users AS u WHERE u.id = x.user_id)
    AND NOT EXISTS (SELECT 1 FROM trainer.deletion_records AS d WHERE d.user_id = x.user_id)`

	sqlCountFamilies = `SELECT CAST(pg_catalog.count(*) AS bigint) FROM trainer.families`

	// Expired ones too. No locking clause: nothing else uses a restored copy.
	sqlDeleteFamilies = `WITH c AS (
    SELECT user_id, id FROM trainer.families ORDER BY user_id, id LIMIT CAST(:limit AS bigint)
), d AS (
    DELETE FROM trainer.families AS f USING c WHERE f.user_id = c.user_id AND f.id = c.id
    RETURNING f.id
)
SELECT CAST(pg_catalog.count(*) AS bigint) FROM d`

	sqlCountWebSessions = `SELECT CAST(pg_catalog.count(*) AS bigint) FROM trainer.web_sessions`

	sqlDeleteWebSessions = `WITH c AS (
    SELECT hash FROM trainer.web_sessions ORDER BY hash LIMIT CAST(:limit AS bigint)
), d AS (
    DELETE FROM trainer.web_sessions AS w USING c WHERE w.hash = c.hash
    RETURNING w.hash
)
SELECT CAST(pg_catalog.count(*) AS bigint) FROM d`

	// Deletion records are left out on purpose: a restore run writes them. So are the times of days done, which are
	// the phone's and may be ahead; the request that sent them counted as being seen.
	sqlNewestActivity = `SELECT CAST(extract(epoch FROM greatest(
    (SELECT pg_catalog.max(created_at) FROM trainer.users),
    (SELECT pg_catalog.max(created_at) FROM trainer.families),
    (SELECT pg_catalog.max(created_at) FROM trainer.web_sessions),
    (SELECT pg_catalog.max(received_at) FROM trainer.results),
    CAST((SELECT pg_catalog.max(last_seen_on) FROM trainer.users) AS timestamp) AT TIME ZONE 'UTC')) AS bigint)`

	// Midnight UTC of the latest day any account was seen.
	sqlLastSeen = `SELECT CAST(extract(epoch FROM CAST(pg_catalog.max(last_seen_on) AS timestamp) AT TIME ZONE 'UTC') AS bigint)
FROM trainer.users`
)

// Extra runs those operations on one database, as the app login.
type Extra struct{ db db.Querier }

// NewExtra returns an Extra.
func NewExtra(q db.Querier) Extra { return Extra{q} }

// ImportDeletionRecords writes 1 to 500 records of another database, keeping their dates, and returns how
// many it inserted.
func (x Extra) ImportDeletionRecords(ctx context.Context, records []pgstore.DeletionRecord) (int64, error) {
	return x.withRecords(ctx, sqlImportRecords, records)
}

// CountMissingRecords returns how many of 1 to 500 records ImportDeletionRecords would insert, once the
// accounts among them are deleted. It writes nothing.
func (x Extra) CountMissingRecords(ctx context.Context, records []pgstore.DeletionRecord) (int64, error) {
	return x.withRecords(ctx, sqlCountMissingRecords, records)
}

func (x Extra) withRecords(ctx context.Context, sql string, records []pgstore.DeletionRecord) (int64, error) {
	if len(records) < 1 || len(records) > maxImport {
		return 0, pgstore.ErrInvalid
	}
	type record struct {
		UserID  string `json:"user_id"`
		Deleted int64  `json:"deleted"`
		Expires int64  `json:"expires"`
	}
	batch := make([]record, len(records))
	for i, r := range records {
		batch[i] = record{r.UserID, r.DeletedAt.Unix(), r.ExpiresAt.Unix()}
	}
	text, err := json.Marshal(batch)
	if err != nil {
		return 0, pgstore.ErrInvalid
	}
	return x.number(ctx, sql, db.Args{"records": string(text)})
}

// CountFamilies returns how many token families there are, expired or not.
func (x Extra) CountFamilies(ctx context.Context) (int64, error) {
	return x.number(ctx, sqlCountFamilies, nil)
}

// DeleteFamilies deletes up to limit (1 to 1000) token families, whoever's and whatever their state, and
// returns how many.
func (x Extra) DeleteFamilies(ctx context.Context, limit int) (int64, error) {
	if limit < 1 || limit > maxFamilies {
		return 0, pgstore.ErrInvalid
	}
	return x.number(ctx, sqlDeleteFamilies, db.Args{"limit": int64(limit)})
}

// CountWebSessions returns how many website sessions there are, ended or not.
func (x Extra) CountWebSessions(ctx context.Context) (int64, error) {
	return x.number(ctx, sqlCountWebSessions, nil)
}

// DeleteWebSessions is DeleteFamilies for website sessions.
func (x Extra) DeleteWebSessions(ctx context.Context, limit int) (int64, error) {
	if limit < 1 || limit > maxFamilies {
		return 0, pgstore.ErrInvalid
	}
	return x.number(ctx, sqlDeleteWebSessions, db.Args{"limit": int64(limit)})
}

// NewestActivity is the latest time an account, token family or website session was made, a result received or an
// account last seen (midnight UTC of that day), and false if there is none.
func (x Extra) NewestActivity(ctx context.Context) (time.Time, bool, error) {
	return x.instant(ctx, sqlNewestActivity)
}

// LastSeenEnd is the end of the latest UTC day on which an account was seen, and false if there is none.
func (x Extra) LastSeenEnd(ctx context.Context) (time.Time, bool, error) {
	day, found, err := x.instant(ctx, sqlLastSeen)
	if !found {
		return day, false, err
	}
	return day.Add(24 * time.Hour), true, nil
}

// instant runs a query that returns seconds since the epoch, or null.
func (x Extra) instant(ctx context.Context, sql string) (time.Time, bool, error) {
	row, err := x.row(ctx, sql, nil)
	if err != nil || row[0] == nil {
		return time.Time{}, false, err
	}
	seconds, ok := row.Int(0)
	if !ok {
		return time.Time{}, false, malformed()
	}
	return time.Unix(seconds, 0).UTC(), true, nil
}

// Clock is the database's time.
func (x Extra) Clock(ctx context.Context) (time.Time, error) {
	seconds, err := x.number(ctx, sqlNow, nil)
	if err != nil {
		return time.Time{}, err
	}
	return time.Unix(seconds, 0).UTC(), nil
}

// row runs a query that returns one row of one column.
func (x Extra) row(ctx context.Context, sql string, args db.Args) (db.Row, error) {
	rows, err := x.db.Query(ctx, sql, args)
	if err != nil {
		return nil, err
	}
	if len(rows) != 1 || len(rows[0]) != 1 {
		return nil, malformed()
	}
	return rows[0], nil
}

// number runs a query that returns one integer.
func (x Extra) number(ctx context.Context, sql string, args db.Args) (int64, error) {
	row, err := x.row(ctx, sql, args)
	if err != nil {
		return 0, err
	}
	n, ok := row.Int(0)
	if !ok {
		return 0, malformed()
	}
	return n, nil
}

func malformed() error { return db.NewError("MalformedReply", "", false, nil) }
