package pgstore

import (
	"context"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
)

// Family is a refresh token family. Times have whole-second precision.
type Family struct {
	UserID     string
	ID         string
	Generation int64
	Used       bool
	CreatedAt  time.Time
	ExpiresAt  time.Time
}

// Writers under a user lock the user's row first (FOR KEY SHARE): they wait for a deletion in progress
// and then find no user, so the foreign key never fails.
const (
	sqlCreateFamily = `WITH u AS (
    SELECT id FROM trainer.users WHERE id = CAST(:user AS text) FOR KEY SHARE
), ins AS (
    INSERT INTO trainer.families AS f (user_id, id, generation, used, created_at, expires_at)
    SELECT u.id, CAST(:family AS text), 1, false, pg_catalog.to_timestamp(CAST(:now AS bigint)), pg_catalog.to_timestamp(CAST(:expires AS bigint)) FROM u
    ON CONFLICT (user_id, id) DO UPDATE SET used = f.used
    WHERE NOT f.revoked AND f.generation = 1 AND NOT f.used AND f.expires_at = EXCLUDED.expires_at
    RETURNING f.created_at
)
SELECT CAST((SELECT pg_catalog.count(*) FROM u) AS bigint),
    CAST((SELECT extract(epoch FROM created_at) FROM ins) AS bigint)`

	sqlGetFamily = `SELECT CAST(generation AS bigint), CAST(used AS boolean),
    CAST(extract(epoch FROM created_at) AS bigint), CAST(extract(epoch FROM expires_at) AS bigint)
FROM trainer.families
WHERE user_id = CAST(:user AS text) AND id = CAST(:family AS text) AND NOT revoked
    AND expires_at > pg_catalog.to_timestamp(CAST(:now AS bigint))`

	sqlAdvanceFamily = `WITH upd AS (
    UPDATE trainer.families
    SET generation = CAST(:expected AS bigint) + 1, used = false,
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

	// The row stays, marked, until it expires, so that its id cannot be used for a new family.
	sqlRevokeFamily = `WITH u AS (
    SELECT id FROM trainer.users WHERE id = CAST(:user AS text) FOR KEY SHARE
)
UPDATE trainer.families AS f SET revoked = true FROM u
WHERE f.user_id = u.id AND f.id = CAST(:family AS text) AND NOT f.revoked
RETURNING CAST(f.id AS text)`
)

// CreateFamily starts a family at generation 1, under the caller's family id, for a user that exists.
// Repeating a call whose reply was lost succeeds. ErrConditionLost means the id is taken by a family
// that is revoked, has moved on or differs.
func (s *Store) CreateFamily(ctx context.Context, userID, familyID string, expiresAt time.Time) (Family, error) {
	const op = "CreateFamily"
	now := s.now()
	if !validID(userID) || !validID(familyID) || !validTime(now) || !validTime(expiresAt) || expiresAt.Unix() <= now.Unix() {
		return Family{}, ErrInvalid
	}
	row, err := s.one(ctx, op, sqlCreateFamily, db.Args{
		"user": userID, "family": familyID, "now": now.Unix(), "expires": expiresAt.Unix(),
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
		CreatedAt: unix(created), ExpiresAt: unix(expiresAt.Unix()),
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
	if !ok1 || !ok2 || !ok3 || !ok4 {
		return Family{}, malformed(op)
	}
	return Family{
		UserID: userID, ID: familyID, Generation: generation, Used: used,
		CreatedAt: unix(created), ExpiresAt: unix(expires),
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
// The expiry never moves earlier.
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
