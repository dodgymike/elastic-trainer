package store

import (
	"context"
	"encoding/hex"
	"errors"
	"time"

	"github.com/aws/aws-sdk-go-v2/service/dynamodb"
	"github.com/aws/aws-sdk-go-v2/service/dynamodb/types"
)

// NonceHash is a SHA-256 of a nonce. The raw nonce is never stored.
type NonceHash [32]byte

// nonceGrace keeps the record past the nonce's expiry, so clock skew cannot reopen it.
const nonceGrace = time.Hour

// ConsumeNonce records a nonce as used. A second use is ErrConditionLost; an expired nonce is ErrInvalid.
// After a lost reply a first use can also be ErrConditionLost; the user then signs in again.
func (s *Store) ConsumeNonce(ctx context.Context, hash NonceHash, expiresAt time.Time) error {
	const op = "ConsumeNonce"
	if !s.now().Before(expiresAt) {
		return ErrInvalid
	}
	it := key("NONCE#"+hex.EncodeToString(hash[:]), "USED")
	it["expiresAt"] = num(expiresAt.Add(nonceGrace).Unix())
	return retry(ctx, op, func() error {
		_, err := s.api.PutItem(ctx, &dynamodb.PutItemInput{TableName: &s.table, Item: it, ConditionExpression: new(notExists)})
		var failed *types.ConditionalCheckFailedException
		switch {
		case err == nil:
			return nil
		case errors.As(err, &failed):
			return ErrConditionLost
		case isConflict(err):
			return err
		}
		return opError(op, err)
	})
}
