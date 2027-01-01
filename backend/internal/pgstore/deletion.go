package pgstore

import (
	"context"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
)

// DeletionKeep is how long the record of a deletion is kept.
const DeletionKeep = 14 * 24 * time.Hour

// DeletionRecord says that an account was deleted, so that a restored copy can be deleted again.
type DeletionRecord struct {
	UserID    string
	DeletedAt time.Time
	ExpiresAt time.Time
}

// Expired counts the expired rows that DeleteExpired removed.
type Expired struct {
	Families        int64
	Nonces          int64
	RateCounters    int64
	DeletionRecords int64
	WebSessions     int64
}

const (
	// The user's other rows go with it, by cascade.
	sqlDeleteUser = `WITH d AS (
    DELETE FROM trainer.users WHERE id = CAST(:user AS text) RETURNING id
)
INSERT INTO trainer.deletion_records AS r (user_id, deleted_at, expires_at)
SELECT d.id, pg_catalog.to_timestamp(CAST(:now AS bigint)), pg_catalog.to_timestamp(CAST(:until AS bigint)) FROM d
ON CONFLICT (user_id) DO UPDATE SET deleted_at = EXCLUDED.deleted_at, expires_at = EXCLUDED.expires_at
RETURNING CAST(r.user_id AS text)`

	sqlListInactive = `SELECT CAST(id AS text) FROM trainer.users
WHERE last_seen_on < CAST(CAST(:before AS text) AS date)
ORDER BY last_seen_on, id LIMIT CAST(:limit AS bigint)`

	// Locking re-checks the newest row, so a user who has just signed in is kept. A user in the middle
	// of a request is skipped until the next run. "day" counts the deletion in the same statement, so a repeat
	// finds no user and counts nothing. Two calls at once take turns on the day's row.
	sqlDeleteInactive = `WITH c AS (
    SELECT id FROM trainer.users
    WHERE id = CAST(:user AS text) AND last_seen_on < CAST(CAST(:before AS text) AS date)
    FOR UPDATE SKIP LOCKED
), day AS (
    INSERT INTO trainer.inactive_deletions AS i (day, count) SELECT CAST(CAST(:today AS text) AS date), 1 FROM c
    ON CONFLICT (day) DO UPDATE SET count = i.count + 1 WHERE i.count < CAST(:most AS bigint)
    RETURNING i.day
), d AS (
    DELETE FROM trainer.users AS t USING c, day
    WHERE t.id = c.id AND t.last_seen_on < CAST(CAST(:before AS text) AS date)
    RETURNING t.id
), rec AS (
    INSERT INTO trainer.deletion_records (user_id, deleted_at, expires_at)
    SELECT d.id, pg_catalog.to_timestamp(CAST(:now AS bigint)), pg_catalog.to_timestamp(CAST(:until AS bigint)) FROM d
    ON CONFLICT (user_id) DO UPDATE SET deleted_at = EXCLUDED.deleted_at, expires_at = EXCLUDED.expires_at
    RETURNING user_id
)
SELECT CAST((SELECT pg_catalog.count(*) FROM rec) AS bigint), CAST((SELECT pg_catalog.count(*) FROM c) AS bigint)`

	sqlDeleteExpired = `WITH cf AS (
    SELECT user_id, id FROM trainer.families WHERE expires_at <= pg_catalog.to_timestamp(CAST(:now AS bigint))
    ORDER BY expires_at LIMIT CAST(:limit AS bigint) FOR UPDATE SKIP LOCKED
), df AS (
    DELETE FROM trainer.families AS t USING cf
    WHERE t.user_id = cf.user_id AND t.id = cf.id AND t.expires_at <= pg_catalog.to_timestamp(CAST(:now AS bigint))
    RETURNING t.id
), cn AS (
    SELECT hash FROM trainer.nonces WHERE expires_at <= pg_catalog.to_timestamp(CAST(:now AS bigint))
    ORDER BY expires_at LIMIT CAST(:limit AS bigint) FOR UPDATE SKIP LOCKED
), dn AS (
    DELETE FROM trainer.nonces AS t USING cn
    WHERE t.hash = cn.hash AND t.expires_at <= pg_catalog.to_timestamp(CAST(:now AS bigint))
    RETURNING t.hash
), cr AS (
    SELECT user_id FROM trainer.rate_counters WHERE minute < CAST(:oldest_minute AS bigint)
    ORDER BY minute LIMIT CAST(:limit AS bigint) FOR UPDATE SKIP LOCKED
), dr AS (
    DELETE FROM trainer.rate_counters AS t USING cr
    WHERE t.user_id = cr.user_id AND t.minute < CAST(:oldest_minute AS bigint)
    RETURNING t.user_id
), cd AS (
    SELECT user_id FROM trainer.deletion_records WHERE expires_at <= pg_catalog.to_timestamp(CAST(:now AS bigint))
    ORDER BY expires_at LIMIT CAST(:limit AS bigint) FOR UPDATE SKIP LOCKED
), dd AS (
    DELETE FROM trainer.deletion_records AS t USING cd
    WHERE t.user_id = cd.user_id AND t.expires_at <= pg_catalog.to_timestamp(CAST(:now AS bigint))
    RETURNING t.user_id
), cw AS (
    SELECT hash FROM trainer.web_sessions WHERE created_at <= pg_catalog.to_timestamp(CAST(:oldest_start AS bigint) / 1000.0)
        OR last_used_at <= pg_catalog.to_timestamp(CAST(:oldest_use AS bigint) / 1000.0)
    ORDER BY last_used_at LIMIT CAST(:limit AS bigint) FOR UPDATE SKIP LOCKED
), dw AS (
    DELETE FROM trainer.web_sessions AS t USING cw
    WHERE t.hash = cw.hash AND (t.created_at <= pg_catalog.to_timestamp(CAST(:oldest_start AS bigint) / 1000.0)
        OR t.last_used_at <= pg_catalog.to_timestamp(CAST(:oldest_use AS bigint) / 1000.0))
    RETURNING t.hash
), di AS (
    DELETE FROM trainer.inactive_deletions WHERE day < CAST(CAST(:oldest_day AS text) AS date)
)
SELECT CAST((SELECT pg_catalog.count(*) FROM df) AS bigint), CAST((SELECT pg_catalog.count(*) FROM dn) AS bigint),
    CAST((SELECT pg_catalog.count(*) FROM dr) AS bigint), CAST((SELECT pg_catalog.count(*) FROM dd) AS bigint),
    CAST((SELECT pg_catalog.count(*) FROM dw) AS bigint)`

	sqlIsDeleted = `SELECT CAST(pg_catalog.count(*) AS bigint) FROM trainer.deletion_records
WHERE user_id = CAST(:user AS text) AND expires_at > pg_catalog.to_timestamp(CAST(:now AS bigint))`

	sqlListDeletionRecords = `SELECT CAST(user_id AS text), CAST(extract(epoch FROM deleted_at) AS bigint),
    CAST(extract(epoch FROM expires_at) AS bigint)
FROM trainer.deletion_records
WHERE user_id > CAST(:after AS text) AND expires_at > pg_catalog.to_timestamp(CAST(:now AS bigint))
ORDER BY user_id LIMIT CAST(:limit AS bigint)`
)

// DeleteUser removes the user and everything belonging to them, and records the deletion, all at once.
// ErrNotFound means there is no such user, which is safe to treat as done: it is also what a repeat of a
// call whose reply was lost reports. On ErrBusy it may not have happened.
func (s *Store) DeleteUser(ctx context.Context, userID string) error {
	const op = "DeleteUser"
	now := s.now()
	if !validID(userID) || !validTime(now) {
		return ErrInvalid
	}
	row, err := s.one(ctx, op, sqlDeleteUser, db.Args{
		"user": userID, "now": now.Unix(), "until": now.Add(DeletionKeep).Unix(),
	})
	if err != nil {
		return err
	}
	if row == nil {
		return ErrNotFound
	}
	return nil
}

// ListInactive returns the ids of up to limit (1 to 1000) users last seen on a day before before's UTC day,
// those unused longest first.
func (s *Store) ListInactive(ctx context.Context, before time.Time, limit int) ([]string, error) {
	const op = "ListInactive"
	if !validTime(before) || !validLimit(limit) {
		return nil, ErrInvalid
	}
	rows, err := s.query(ctx, op, sqlListInactive, db.Args{"before": day(before).Format(time.DateOnly), "limit": int64(limit)})
	if err != nil {
		return nil, err
	}
	ids := make([]string, len(rows))
	for i, row := range rows {
		id, ok := row.Text(0)
		if !ok || !validID(id) {
			return nil, malformed(op)
		}
		ids[i] = id
	}
	return ids, nil
}

// DeleteInactive deletes one user, as DeleteUser does, if they were last seen on a day before before's UTC
// day. False means they were not deleted: they came back, are in the middle of a request, or are gone.
// ErrInactiveLimit means that most (at least 1) have been deleted like this for today's UTC day, by any run.
func (s *Store) DeleteInactive(ctx context.Context, userID string, before, today time.Time, most int) (bool, error) {
	const op = "DeleteInactive"
	now := s.now()
	if !validID(userID) || !validTime(before) || !validTime(today) || most < 1 || !validTime(now) {
		return false, ErrInvalid
	}
	n, err := s.counts(ctx, op, 2, sqlDeleteInactive, db.Args{
		"user": userID, "before": day(before).Format(time.DateOnly),
		"today": day(today).Format(time.DateOnly), "most": int64(most),
		"now": now.Unix(), "until": now.Add(DeletionKeep).Unix(),
	})
	if err != nil {
		return false, err
	}
	if n[0] == 0 && n[1] > 0 {
		return false, ErrInactiveLimit
	}
	return n[0] > 0, nil
}

// DeleteExpired removes up to limit (1 to 1000) expired rows of each kind. Rate counters are kept for an hour,
// and the days' counts of DeleteInactive, which are not reported, for two days.
func (s *Store) DeleteExpired(ctx context.Context, limit int) (Expired, error) {
	const op = "DeleteExpired"
	now := s.now()
	if !validLimit(limit) || !validTime(now) {
		return Expired{}, ErrInvalid
	}
	n, err := s.counts(ctx, op, 5, sqlDeleteExpired, db.Args{
		"now": now.Unix(), "oldest_minute": now.Unix()/60 - 60, "limit": int64(limit),
		"oldest_day": day(now).AddDate(0, 0, -2).Format(time.DateOnly),
		"oldest_use": now.Add(-WebSessionIdle).UnixMilli(), "oldest_start": now.Add(-WebSessionLife).UnixMilli(),
	})
	if err != nil {
		return Expired{}, err
	}
	return Expired{Families: n[0], Nonces: n[1], RateCounters: n[2], DeletionRecords: n[3], WebSessions: n[4]}, nil
}

// IsDeleted reports whether there is a live record that this account was deleted.
func (s *Store) IsDeleted(ctx context.Context, userID string) (bool, error) {
	const op = "IsDeleted"
	now := s.now()
	if !validID(userID) || !validTime(now) {
		return false, ErrInvalid
	}
	n, err := s.counts(ctx, op, 1, sqlIsDeleted, db.Args{"user": userID, "now": now.Unix()})
	if err != nil {
		return false, err
	}
	return n[0] > 0, nil
}

// ListDeletionRecords returns up to limit (1 to 1000) live records with a user id after after ("" first), in order.
// After a restore, read them from the database being replaced, once nothing writes to it any more, and call
// DeleteUser on the copy before it is used.
func (s *Store) ListDeletionRecords(ctx context.Context, after string, limit int) ([]DeletionRecord, error) {
	const op = "ListDeletionRecords"
	now := s.now()
	if (after != "" && !validID(after)) || !validLimit(limit) || !validTime(now) {
		return nil, ErrInvalid
	}
	rows, err := s.query(ctx, op, sqlListDeletionRecords, db.Args{"after": after, "now": now.Unix(), "limit": int64(limit)})
	if err != nil {
		return nil, err
	}
	out := make([]DeletionRecord, len(rows))
	for i, row := range rows {
		id, ok1 := row.Text(0)
		deleted, ok2 := row.Int(1)
		expires, ok3 := row.Int(2)
		if !ok1 || !ok2 || !ok3 {
			return nil, malformed(op)
		}
		out[i] = DeletionRecord{UserID: id, DeletedAt: unix(deleted), ExpiresAt: unix(expires)}
	}
	return out, nil
}
