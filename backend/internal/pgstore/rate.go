package pgstore

import (
	"context"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
)

// A stored minute one ahead of the caller's is another instance's clock, so it is counted on.
const sqlIncrementRate = `WITH u AS (
    SELECT id FROM trainer.users WHERE id = CAST(:user AS text) FOR KEY SHARE
)
INSERT INTO trainer.rate_counters AS r (user_id, minute, count)
SELECT u.id, CAST(:minute AS bigint), 1 FROM u
ON CONFLICT (user_id) DO UPDATE SET
    minute = CASE WHEN r.minute BETWEEN EXCLUDED.minute AND EXCLUDED.minute + 1 THEN r.minute ELSE EXCLUDED.minute END,
    count = CASE WHEN r.minute BETWEEN EXCLUDED.minute AND EXCLUDED.minute + 1 THEN r.count + 1 ELSE 1 END
RETURNING CAST(r.count AS bigint)`

// IncrementRate counts one request and returns the user's total for the current UTC minute.
// The caller applies the limit, and must refuse the request on error. ErrNotFound means there is no user.
// After a lost reply one request can be counted more than once.
func (s *Store) IncrementRate(ctx context.Context, userID string) (int64, error) {
	const op = "IncrementRate"
	now := s.now()
	if !validID(userID) || !validTime(now) {
		return 0, ErrInvalid
	}
	row, err := s.one(ctx, op, sqlIncrementRate, db.Args{"user": userID, "minute": now.Unix() / 60})
	if err != nil {
		return 0, err
	}
	if row == nil {
		return 0, ErrNotFound
	}
	n, ok := row.Int(0)
	if !ok {
		return 0, malformed(op)
	}
	return n, nil
}
