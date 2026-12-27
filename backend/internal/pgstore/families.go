package pgstore

import (
	"context"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
)

// Family is a refresh token family. Times are in whole seconds.
type Family struct {
	UserID     string
	ID         string
	Generation int64
	Used       bool
	CreatedAt  time.Time
	ExpiresAt  time.Time
	AdvancedAt time.Time // when it moved to Generation; at 1, when it was made
}

const (
	// MaxFamilies is how many families an account keeps, the newest ones, ended ones included.
	MaxFamilies = 20

	maxFamiliesRemoved = 100 // by one CreateFamily, so that it stays quick
)

// Writers under a user lock the user's row first (FOR KEY SHARE): they wait for a deletion in progress
// and then find no user, so the foreign key never fails.
const (
	// "rep" repeats a create whose family is there and "ins" makes a new one, so an id seen by this statement
	// is never inserted. "old" picks what a new family leaves too old to keep, oldest first. Only families with
	// MaxFamilies newer ones, by created_at, are removed, and "ins" refuses a family like that. So a create that
	// arrives late can't bring back an id that was removed: the newer ones are there until its own expiry.
	//
	// "cut" skips a family that is in use at that moment instead of waiting for it, and sign-ins at the same time
	// don't see each other. The next sign-in removes what they left. created_at has milliseconds to order them.
	sqlCreateFamily = `WITH u AS (
    SELECT id FROM trainer.users WHERE id = CAST(:user AS text) FOR KEY SHARE
), had AS (
    SELECT id FROM trainer.families WHERE user_id = CAST(:user AS text) AND id = CAST(:family AS text)
), rep AS (
    UPDATE trainer.families AS f SET used = f.used FROM u
    WHERE f.user_id = u.id AND f.id = CAST(:family AS text) AND NOT f.revoked AND f.generation = 1 AND NOT f.used
        AND f.expires_at = pg_catalog.to_timestamp(CAST(:expires AS bigint))
    RETURNING f.created_at
), ins AS (
    INSERT INTO trainer.families AS f (user_id, id, generation, used, created_at, expires_at, advanced_at)
    SELECT u.id, CAST(:family AS text), 1, false, pg_catalog.to_timestamp(CAST(:now_ms AS bigint) / 1000.0), pg_catalog.to_timestamp(CAST(:expires AS bigint)),
        pg_catalog.to_timestamp(CAST(:now_ms AS bigint) / 1000.0) FROM u
    WHERE NOT EXISTS (SELECT 1 FROM had) AND CAST(:keep AS bigint) > (SELECT pg_catalog.count(*) FROM trainer.families AS n
        WHERE n.user_id = CAST(:user AS text) AND n.created_at > pg_catalog.to_timestamp(CAST(:now_ms AS bigint) / 1000.0))
    ON CONFLICT (user_id, id) DO UPDATE SET used = f.used
    WHERE NOT f.revoked AND f.generation = 1 AND NOT f.used AND f.expires_at = EXCLUDED.expires_at
    RETURNING f.created_at
), old AS (
    SELECT o.id FROM (
        SELECT f.id, f.created_at, pg_catalog.rank() OVER (ORDER BY f.created_at DESC) AS place
        FROM trainer.families AS f WHERE f.user_id = CAST(:user AS text)
    ) AS o
    WHERE EXISTS (SELECT 1 FROM ins)
        AND o.place + CASE WHEN o.created_at < pg_catalog.to_timestamp(CAST(:now_ms AS bigint) / 1000.0) THEN 1 ELSE 0 END > CAST(:keep AS bigint)
    ORDER BY o.created_at, o.id LIMIT CAST(:most AS bigint)
), cut AS (
    SELECT user_id, id FROM trainer.families
    WHERE user_id = CAST(:user AS text) AND id IN (SELECT old.id FROM old) FOR UPDATE SKIP LOCKED
), del AS (
    DELETE FROM trainer.families AS t USING cut WHERE t.user_id = cut.user_id AND t.id = cut.id
)
SELECT CAST((SELECT pg_catalog.count(*) FROM u) AS bigint),
    CAST(coalesce((SELECT pg_catalog.floor(extract(epoch FROM created_at)) FROM ins), (SELECT pg_catalog.floor(extract(epoch FROM created_at)) FROM rep)) AS bigint)`

	sqlGetFamily = `SELECT CAST(generation AS bigint), CAST(used AS boolean),
    CAST(pg_catalog.floor(extract(epoch FROM created_at)) AS bigint), CAST(extract(epoch FROM expires_at) AS bigint),
    CAST(pg_catalog.floor(extract(epoch FROM advanced_at)) AS bigint)
FROM trainer.families
WHERE user_id = CAST(:user AS text) AND id = CAST(:family AS text) AND NOT revoked
    AND expires_at > pg_catalog.to_timestamp(CAST(:now AS bigint))`

	sqlAdvanceFamily = `WITH upd AS (
    UPDATE trainer.families
    SET generation = CAST(:expected AS bigint) + 1, used = false, advanced_at = pg_catalog.to_timestamp(CAST(:now AS bigint)),
        expires_at = GREATEST(expires_at, pg_catalog.to_timestamp(CAST(:expires AS bigint)))
    WHERE user_id = CAST(:user AS text) AND id = CAST(:family AS text) AND generation = CAST(:expected AS bigint)
        AND NOT revoked AND expires_at > pg_catalog.to_timestamp(CAST(:now AS bigint)) AND created_at < pg_catalog.to_timestamp(CAST(:expires AS bigint))
    RETURNING id
)
SELECT CAST((SELECT pg_catalog.count(*) FROM upd) AS bigint),
    CAST((SELECT pg_catalog.count(*) FROM trainer.families WHERE user_id = CAST(:user AS text) AND id = CAST(:family AS text)
        AND NOT revoked AND expires_at > pg_catalog.to_timestamp(CAST(:now AS bigint))) AS bigint)`

	sqlMarkFamilyUsed = `WITH upd AS (
    UPDATE trainer.families SET used = true
    WHERE user_id = CAST(:user AS text) AND id = CAST(:family AS text) AND generation = CAST(:generation AS bigint)
        AND NOT revoked AND expires_at > pg_catalog.to_timestamp(CAST(:now AS bigint))
    RETURNING id
)
SELECT CAST((SELECT pg_catalog.count(*) FROM upd) AS bigint),
    CAST((SELECT pg_catalog.count(*) FROM trainer.families WHERE user_id = CAST(:user AS text) AND id = CAST(:family AS text)
        AND NOT revoked AND expires_at > pg_catalog.to_timestamp(CAST(:now AS bigint))) AS bigint)`

	// The row stays, marked, until it expires or MaxFamilies are newer, so that its id cannot be used for a new
	// family.
	sqlRevokeFamily = `WITH u AS (
    SELECT id FROM trainer.users WHERE id = CAST(:user AS text) FOR KEY SHARE
)
UPDATE trainer.families AS f SET revoked = true FROM u
WHERE f.user_id = u.id AND f.id = CAST(:family AS text) AND NOT f.revoked
RETURNING CAST(f.id AS text)`
)

// CreateFamily starts a family at generation 1, under the caller's family id, for a user that exists.
// It keeps the user's MaxFamilies newest and removes older ones, up to 100 in one call.
// Repeating a call whose reply was lost succeeds, and removes nothing more. ErrConditionLost means the id is
// taken by a family that is revoked, has moved on or differs, or that MaxFamilies are newer than this call.
func (s *Store) CreateFamily(ctx context.Context, userID, familyID string, expiresAt time.Time) (Family, error) {
	const op = "CreateFamily"
	now := s.now()
	if !validID(userID) || !validID(familyID) || !validTime(now) || !validTime(expiresAt) || expiresAt.Unix() <= now.Unix() {
		return Family{}, ErrInvalid
	}
	row, err := s.one(ctx, op, sqlCreateFamily, db.Args{
		"user": userID, "family": familyID, "now_ms": now.UnixMilli(), "expires": expiresAt.Unix(),
		"keep": int64(MaxFamilies), "most": int64(maxFamiliesRemoved),
	})
	if err != nil {
		return Family{}, err
	}
	users, ok := row.Int(0)
	if !ok || len(row) != 2 {
		return Family{}, malformed(op)
	}
	if users == 0 {
		return Family{}, ErrNotFound
	}
	if row[1] == nil {
		return Family{}, ErrConditionLost
	}
	created, ok := row.Int(1)
	if !ok {
		return Family{}, malformed(op)
	}
	return Family{
		UserID: userID, ID: familyID, Generation: 1,
		CreatedAt: unix(created), ExpiresAt: unix(expiresAt.Unix()), AdvancedAt: unix(created),
	}, nil
}

// GetFamily reads a live family.
func (s *Store) GetFamily(ctx context.Context, userID, familyID string) (Family, error) {
	const op = "GetFamily"
	now := s.now()
	if !validID(userID) || !validID(familyID) || !validTime(now) {
		return Family{}, ErrInvalid
	}
	row, err := s.one(ctx, op, sqlGetFamily, db.Args{"user": userID, "family": familyID, "now": now.Unix()})
	if err != nil {
		return Family{}, err
	}
	if row == nil {
		return Family{}, ErrNotFound
	}
	generation, ok1 := row.Int(0)
	used, ok2 := row.Bool(1)
	created, ok3 := row.Int(2)
	expires, ok4 := row.Int(3)
	advanced, ok5 := row.Int(4)
	if !ok1 || !ok2 || !ok3 || !ok4 || !ok5 {
		return Family{}, malformed(op)
	}
	return Family{
		UserID: userID, ID: familyID, Generation: generation, Used: used,
		CreatedAt: unix(created), ExpiresAt: unix(expires), AdvancedAt: unix(advanced),
	}, nil
}

// changeFamily reads the answer of an update of one live family: done, moved on, or no such family.
func (s *Store) changeFamily(ctx context.Context, op, sql string, args db.Args) error {
	n, err := s.counts(ctx, op, 2, sql, args)
	switch {
	case err != nil:
		return err
	case n[0] > 0:
		return nil
	case n[1] > 0:
		return ErrConditionLost
	}
	return ErrNotFound
}

// AdvanceFamily moves a live family to expectedGeneration+1, unused, with a new expiry.
// The expiry never moves earlier. AdvancedAt becomes now, and a repeated call does not move it again.
//
// On ErrConditionLost the caller must re-read the family and decide from what it finds, and must never
// revoke on that error alone: a retry of a write that succeeded reports it too.
func (s *Store) AdvanceFamily(ctx context.Context, userID, familyID string, expectedGeneration int64, newExpiresAt time.Time) error {
	const op = "AdvanceFamily"
	now := s.now()
	if !validID(userID) || !validID(familyID) || !validGeneration(expectedGeneration) ||
		!validTime(now) || !validTime(newExpiresAt) || newExpiresAt.Unix() <= now.Unix() {
		return ErrInvalid
	}
	return s.changeFamily(ctx, op, sqlAdvanceFamily, db.Args{
		"user": userID, "family": familyID, "expected": expectedGeneration,
		"expires": newExpiresAt.Unix(), "now": now.Unix(),
	})
}

// MarkFamilyUsed marks generation as used, only while it is current. It may be repeated;
// callers that have just read Used=true can skip it.
// On ErrBusy it may not have happened, so don't carry on as if it had.
func (s *Store) MarkFamilyUsed(ctx context.Context, userID, familyID string, generation int64) error {
	const op = "MarkFamilyUsed"
	now := s.now()
	if !validID(userID) || !validID(familyID) || !validGeneration(generation) || !validTime(now) {
		return ErrInvalid
	}
	return s.changeFamily(ctx, op, sqlMarkFamilyUsed, db.Args{
		"user": userID, "family": familyID, "generation": generation, "now": now.Unix(),
	})
}

// RevokeFamily ends a family at any generation, expired or not. ErrNotFound means there is none, which
// is safe to treat as done unless a CreateFamily for this id may still be in flight.
// On ErrBusy it may not have happened, so don't carry on as if it had.
func (s *Store) RevokeFamily(ctx context.Context, userID, familyID string) error {
	const op = "RevokeFamily"
	if !validID(userID) || !validID(familyID) {
		return ErrInvalid
	}
	row, err := s.one(ctx, op, sqlRevokeFamily, db.Args{"user": userID, "family": familyID})
	if err != nil {
		return err
	}
	if row == nil {
		return ErrNotFound
	}
	return nil
}
