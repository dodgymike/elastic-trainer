// Package pgstore stores the service's data in PostgreSQL (Aurora): users, token families, results, days done, used
// nonces, rate counters, website sessions and deletion records. It only provides conditional operations; callers own
// the rules.
// Every operation is one statement. It does not log, and its errors never carry SQL, values or database text.
package pgstore

import (
	"context"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
)

// Store reads and writes one database. It is safe for concurrent use.
type Store struct {
	db                  db.DB
	now                 func() time.Time
	maxStored, maxDaily int64
}

// Option configures a Store.
type Option func(*Store)

// WithClock replaces time.Now.
func WithClock(now func() time.Time) Option {
	return func(s *Store) { s.now = now }
}

// WithResultLimits replaces MaxStoredResults and MaxDailyResults.
func WithResultLimits(stored, daily int64) Option {
	return func(s *Store) { s.maxStored, s.maxDaily = stored, daily }
}

// New returns a Store that uses database, signed in as the app login.
func New(database db.DB, opts ...Option) *Store {
	s := &Store{db: database, now: time.Now, maxStored: MaxStoredResults, maxDaily: MaxDailyResults}
	for _, o := range opts {
		o(s)
	}
	return s
}

func (s *Store) query(ctx context.Context, op, sql string, args db.Args) ([]db.Row, error) {
	rows, err := s.db.Query(ctx, sql, args)
	if err != nil {
		return nil, opError(op, err)
	}
	return rows, nil
}

// one runs a statement that returns at most one row. No row is a nil Row.
func (s *Store) one(ctx context.Context, op, sql string, args db.Args) (db.Row, error) {
	rows, err := s.query(ctx, op, sql, args)
	switch {
	case err != nil:
		return nil, err
	case len(rows) == 0:
		return nil, nil
	case len(rows) == 1 && len(rows[0]) > 0:
		return rows[0], nil
	}
	return nil, malformed(op)
}

// counts runs a statement that returns one row of n integers.
func (s *Store) counts(ctx context.Context, op string, n int, sql string, args db.Args) ([]int64, error) {
	row, err := s.one(ctx, op, sql, args)
	if err != nil {
		return nil, err
	}
	out := make([]int64, n)
	for i := range out {
		var ok bool
		if out[i], ok = row.Int(i); !ok {
			return nil, malformed(op)
		}
	}
	return out, nil
}

func unix(seconds int64) time.Time { return time.Unix(seconds, 0).UTC() }

func day(t time.Time) time.Time {
	y, m, d := t.UTC().Date()
	return time.Date(y, m, d, 0, 0, 0, 0, time.UTC)
}
