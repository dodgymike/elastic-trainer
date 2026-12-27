package pgstore

import (
	"context"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
)

// User is a profile without its Google key. LastSeen is midnight UTC of the last day seen.
type User struct {
	ID        string
	CreatedAt time.Time
	LastSeen  time.Time
}

const (
	// The new id is a random UUID without its dashes (122 random bits), made by each execution, so a request
	// that is sent again never brings an id with it.
	sqlFindOrCreateUser = `INSERT INTO trainer.users AS u (id, google_key, created_at, last_seen_on)
VALUES (pg_catalog.replace(CAST(pg_catalog.gen_random_uuid() AS text), '-', ''), CAST(:google_key AS text), pg_catalog.to_timestamp(CAST(:now AS bigint)), CAST(CAST(:today AS text) AS date))
ON CONFLICT (google_key) DO UPDATE SET last_seen_on = GREATEST(u.last_seen_on, EXCLUDED.last_seen_on)
RETURNING CAST(u.id AS text), CAST(extract(epoch FROM u.created_at) AS bigint), CAST(pg_catalog.to_char(u.last_seen_on, 'YYYY-MM-DD') AS text)`

	sqlGetUser = `SELECT CAST(id AS text), CAST(extract(epoch FROM created_at) AS bigint), CAST(pg_catalog.to_char(last_seen_on, 'YYYY-MM-DD') AS text)
FROM trainer.users WHERE id = CAST(:user AS text)`

	// The second count is from before the update, so it says whether there was a user at all.
	sqlTouchLastSeen = `WITH upd AS (
    UPDATE trainer.users SET last_seen_on = CAST(CAST(:today AS text) AS date)
    WHERE id = CAST(:user AS text) AND last_seen_on < CAST(CAST(:today AS text) AS date)
    RETURNING id
)
SELECT CAST((SELECT pg_catalog.count(*) FROM upd) AS bigint),
    CAST((SELECT pg_catalog.count(*) FROM trainer.users WHERE id = CAST(:user AS text)) AS bigint)`
)

// FindOrCreateUser returns the user for a Google account, creating it on first sign-in, and counts the
// sign-in as being seen today.
// googleKey is a keyed hash of the Google account identifier, shaped <version>.<tag>. The caller computes it;
// this package never sees or stores the plain identifier. A different version is a different link.
func (s *Store) FindOrCreateUser(ctx context.Context, googleKey string) (User, error) {
	const op = "FindOrCreateUser"
	now := s.now()
	if !validGoogleKey(googleKey) || !validTime(now) {
		return User{}, ErrInvalid
	}
	row, err := s.one(ctx, op, sqlFindOrCreateUser, db.Args{
		"google_key": googleKey, "now": now.Unix(), "today": day(now).Format(time.DateOnly),
	})
	if err != nil {
		return User{}, err
	}
	return readUser(op, row)
}

// GetUser reads a profile.
func (s *Store) GetUser(ctx context.Context, userID string) (User, error) {
	const op = "GetUser"
	if !validID(userID) {
		return User{}, ErrInvalid
	}
	row, err := s.one(ctx, op, sqlGetUser, db.Args{"user": userID})
	if err != nil {
		return User{}, err
	}
	if row == nil {
		return User{}, ErrNotFound
	}
	return readUser(op, row)
}

func readUser(op string, row db.Row) (User, error) {
	id, ok1 := row.Text(0)
	created, ok2 := row.Int(1)
	seen, ok3 := row.Text(2)
	lastSeen, err := time.Parse(time.DateOnly, seen)
	if !ok1 || !ok2 || !ok3 || err != nil || !validID(id) {
		return User{}, malformed(op)
	}
	return User{ID: id, CreatedAt: unix(created), LastSeen: lastSeen}, nil
}

// TouchLastSeen records today for a user the caller has just read. It writes at most once a day.
// Nil can also mean the user was deleted at that moment; the next call is refused.
func (s *Store) TouchLastSeen(ctx context.Context, u User) error {
	const op = "TouchLastSeen"
	now := s.now()
	if !validID(u.ID) || !validTime(now) {
		return ErrInvalid
	}
	today := day(now)
	if !u.LastSeen.Before(today) {
		return nil
	}
	n, err := s.counts(ctx, op, 2, sqlTouchLastSeen, db.Args{"user": u.ID, "today": today.Format(time.DateOnly)})
	if err != nil {
		return err
	}
	if n[0] == 0 && n[1] == 0 {
		return ErrNotFound
	}
	return nil
}
