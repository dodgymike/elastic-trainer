package pgstore

import (
	"context"
	"encoding/hex"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
)

// NonceHash is a SHA-256 of a nonce. The raw nonce is never stored.
type NonceHash [32]byte

// nonceGrace keeps the record past the nonce's expiry, so clock skew cannot reopen it.
const nonceGrace = time.Hour

const sqlConsumeNonce = `INSERT INTO trainer.nonces (hash, expires_at)
VALUES (CAST(:hash AS text), pg_catalog.to_timestamp(CAST(:expires AS bigint)))
ON CONFLICT (hash) DO NOTHING
RETURNING CAST(hash AS text)`

// ConsumeNonce records a nonce as used. A second use is ErrConditionLost; an expired nonce is ErrInvalid.
// After a lost reply a first use can also be ErrConditionLost; the user then signs in again.
func (s *Store) ConsumeNonce(ctx context.Context, hash NonceHash, expiresAt time.Time) error {
	const op = "ConsumeNonce"
	now := s.now()
	if !validTime(now) || !validTime(expiresAt) || !now.Before(expiresAt) {
		return ErrInvalid
	}
	row, err := s.one(ctx, op, sqlConsumeNonce, db.Args{
		"hash": hex.EncodeToString(hash[:]), "expires": expiresAt.Add(nonceGrace).Unix(),
	})
	if err != nil {
		return err
	}
	if row == nil {
		return ErrConditionLost
	}
	return nil
}
