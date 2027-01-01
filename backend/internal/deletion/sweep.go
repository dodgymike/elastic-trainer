// Package deletion removes what is due to be removed: the daily sweep of inactive accounts and expired
// rows, and the repeat of recorded deletions on a restored copy. It never logs, and its errors and reports
// hold counts, durations and codes, never an id.
package deletion

import (
	"context"
	"errors"
	"slices"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
)

const (
	// MaxInactive is the most users deleted for inactivity in one UTC day, by all runs together. With roughly a
	// thousand users one or two a day are due, and a launch-day group may be tens. When more are due the run
	// also fails, so a human looks. Raising it is a deliberate code change.
	MaxInactive = 50
	// maxListed is how many inactive users one run may try, so that those that fail do not use up MaxInactive.
	maxListed = 200
	// DefaultBudget is the time for a run whose context has no deadline.
	DefaultBudget = 4 * time.Minute

	inactiveMonths = 24
	// accountTime bounds the deletion of one inactive account, repeats included, so that the few that use it
	// up leave time for the others.
	accountTime  = 25 * time.Second
	expiredBatch = 500
	maxSkew      = time.Hour
)

const (
	sqlNow = `SELECT CAST(extract(epoch FROM pg_catalog.now()) AS bigint)`
	// The same condition as pgstore's ListInactive.
	sqlCountInactive = `SELECT CAST(pg_catalog.count(*) AS bigint) FROM trainer.users
WHERE last_seen_on < CAST(CAST(:before AS text) AS date)`
)

// Store is what the sweep deletes with. *pgstore.Store implements it; give it the same clock.
type Store interface {
	ListInactive(ctx context.Context, before time.Time, limit int) ([]string, error)
	DeleteInactive(ctx context.Context, userID string, before, today time.Time, most int) (bool, error)
	DeleteExpired(ctx context.Context, limit int) (pgstore.Expired, error)
}

// Config makes a Sweeper. Store and DB are needed; a zero value elsewhere means the default.
type Config struct {
	Store        Store
	DB           db.Querier
	Now          func() time.Time
	Wait         Wait
	MaxInactive  int
	AccountTime  time.Duration
	ExpiredBatch int
}

// Sweeper runs the daily clean-up. Every step is safe to repeat.
type Sweeper struct {
	c      Config
	cutoff func(time.Time) time.Time // Cutoff; a field so that the guard can be tested
}

// NewSweeper returns a Sweeper.
func NewSweeper(c Config) *Sweeper {
	if c.Now == nil {
		c.Now = time.Now
	}
	if c.MaxInactive <= 0 {
		c.MaxInactive = MaxInactive
	}
	if c.AccountTime <= 0 {
		c.AccountTime = accountTime
	}
	if c.ExpiredBatch <= 0 {
		c.ExpiredBatch = expiredBatch
	}
	return &Sweeper{c: c, cutoff: Cutoff}
}

// Report says what a run did. Every count is "at least": the work of a lost reply is not counted.
type Report struct {
	Found            int64 // users who looked inactive
	Inactive         int64 // users deleted for it
	InactiveFailed   int64 // users whose deletion failed
	InactiveNotTried int64 // users the run did not get to, those past the day's MaxInactive included
	Expired          pgstore.Expired
	ExpiredBatches   int
	InactiveTime     time.Duration
	ExpiredTime      time.Duration
}

// Cutoff is the same UTC calendar day 24 months before today's, clamped to the month's last day.
// Users last seen on a day before it have been away for 24 full months.
func Cutoff(today time.Time) time.Time {
	y, m, d := today.UTC().Date()
	y -= inactiveMonths / 12
	last := time.Date(y, m+1, 0, 0, 0, 0, 0, time.UTC).Day()
	return time.Date(y, m, min(d, last), 0, 0, 0, 0, time.UTC)
}

// tooRecent is the guard: it counts calendar months itself instead of trusting Cutoff.
func tooRecent(cutoff, today time.Time) bool {
	cy, cm, cd := cutoff.UTC().Date()
	ty, tm, td := today.UTC().Date()
	months := (ty-cy)*12 + int(tm) - int(cm)
	return months < inactiveMonths || months == inactiveMonths && cd > td
}

// Run deletes inactive users and then expired rows. If the database's clock cannot be read or differs from
// ours, nothing is deleted; otherwise both parts run, whatever happens to the other. Errors are *Error,
// joined, and the Report holds what was done even then.
func (s *Sweeper) Run(ctx context.Context) (Report, error) {
	var r Report
	if _, ok := ctx.Deadline(); !ok {
		var cancel context.CancelFunc
		ctx, cancel = context.WithTimeout(ctx, DefaultBudget)
		defer cancel()
	}
	today, err := s.today(ctx)
	if err != nil {
		return r, err
	}

	// The first part gets at most half of what is left, so it cannot starve the second.
	deadline, _ := ctx.Deadline()
	first, cancel := context.WithTimeout(ctx, time.Until(deadline)/2)
	defer cancel()
	start := s.c.Now()
	inactive := s.inactive(first, today, &r)
	middle := s.c.Now()
	expired := s.expired(ctx, &r)
	r.InactiveTime, r.ExpiredTime = middle.Sub(start), s.c.Now().Sub(middle)
	return r, errors.Join(inactive, expired)
}

// today reads the database's clock, which also wakes a paused database, and returns the earlier of its
// time and ours.
func (s *Sweeper) today(ctx context.Context) (time.Time, error) {
	var theirs time.Time
	err, ended := retry(ctx, s.c.Wait, 0, func() (err error) {
		theirs, err = NewExtra(s.c.DB).Clock(ctx)
		return err
	})
	if err != nil {
		return time.Time{}, fail("clock", err, ended)
	}
	ours := s.c.Now().UTC()
	// A wrong clock would also make live sessions look expired.
	if err := skewed("clock", theirs, ours); err != nil {
		return time.Time{}, err
	}
	if theirs.Before(ours) {
		return theirs, nil
	}
	return ours, nil
}

// skewed refuses a database's clock that is more than maxSkew from ours.
func skewed(part string, theirs, ours time.Time) error {
	if skew := theirs.Sub(ours); skew > maxSkew || skew < -maxSkew {
		return &Error{Part: part, Code: "ClockSkew", kind: ErrClockSkew}
	}
	return nil
}

// number runs a query that returns one integer, retrying while busy.
func (s *Sweeper) number(ctx context.Context, part, sql string, args db.Args) (int64, error) {
	var n int64
	err, ended := retry(ctx, s.c.Wait, 0, func() (err error) {
		n, err = NewExtra(s.c.DB).number(ctx, sql, args)
		return err
	})
	if err != nil {
		return 0, fail(part, err, ended)
	}
	return n, nil
}

func (s *Sweeper) inactive(ctx context.Context, today time.Time, r *Report) error {
	const part = "inactive"
	before := s.cutoff(today)
	if tooRecent(before, today) {
		return &Error{Part: part, Code: "CutoffTooRecent", kind: ErrCutoff}
	}
	found, err := s.number(ctx, part, sqlCountInactive, db.Args{"before": before.Format(time.DateOnly)})
	if err != nil {
		return err
	}
	r.Found, r.InactiveNotTried = found, found
	if found == 0 {
		return nil
	}
	full, err := s.longestUnused(ctx, part, today, before, r)
	if full || found > int64(s.c.MaxInactive) {
		return errors.Join(&Error{Part: part, Code: "TooManyInactive", kind: ErrTooMany}, err)
	}
	return err
}

// longestUnused deletes inactive users, those unused longest first, until the day's MaxInactive are deleted (full),
// every listed one was tried or the time ends.
func (s *Sweeper) longestUnused(ctx context.Context, part string, today, before time.Time, r *Report) (full bool, _ error) {
	var ids []string
	err, ended := retry(ctx, s.c.Wait, 0, func() (err error) {
		ids, err = s.c.Store.ListInactive(ctx, before, maxListed)
		return err
	})
	if err != nil {
		return false, fail(part, err, ended)
	}
	r.InactiveNotTried = max(r.Found-maxListed, 0) + int64(len(ids))
	// The first MaxInactive start one place further on each day, so that accounts which use up the time do not hold
	// back the same others every day; the rest replace those that fail. The first failure is the run's. After a
	// lost reply the deleted user is not counted here, but the store counts it for the day.
	n := min(len(ids), s.c.MaxInactive)
	first := place(today, n)
	var failed error
	for _, id := range slices.Concat(ids[first:n], ids[:first], ids[n:]) {
		if ctx.Err() != nil {
			return false, once(failed, fail(part, nil, ctx.Err()))
		}
		if r.Inactive >= int64(s.c.MaxInactive) {
			return true, failed
		}
		deleted, err := s.account(ctx, part, id, before, today)
		if errors.Is(err, pgstore.ErrInactiveLimit) {
			return true, failed
		}
		r.InactiveNotTried--
		if err != nil {
			r.InactiveFailed++
			if failed == nil {
				failed = err
			}
			continue
		}
		if deleted {
			r.Inactive++
		}
	}
	return false, failed
}

// place is where in a list of n the run of this UTC day begins.
func place(today time.Time, n int) int {
	if n == 0 {
		return 0
	}
	return int(today.Unix() / (24 * 60 * 60) % int64(n))
}

// account deletes one inactive account, within AccountTime. pgstore.ErrInactiveLimit is returned as it is.
func (s *Sweeper) account(ctx context.Context, part, id string, before, today time.Time) (deleted bool, _ error) {
	ctx, cancel := context.WithTimeout(ctx, s.c.AccountTime)
	defer cancel()
	err, ended := retry(ctx, s.c.Wait, 0, func() (err error) {
		deleted, err = s.c.Store.DeleteInactive(ctx, id, before, today, s.c.MaxInactive)
		return err
	})
	if errors.Is(err, pgstore.ErrInactiveLimit) {
		return false, err
	}
	if err != nil {
		return false, fail(part, err, ended)
	}
	return deleted, nil
}

func (s *Sweeper) expired(ctx context.Context, r *Report) error {
	size := int64(s.c.ExpiredBatch)
	for {
		var n pgstore.Expired
		err, ended := retry(ctx, s.c.Wait, 0, func() (err error) {
			n, err = s.c.Store.DeleteExpired(ctx, s.c.ExpiredBatch)
			return err
		})
		if err != nil {
			return fail("expired", err, ended)
		}
		r.Expired.Families += n.Families
		r.Expired.Nonces += n.Nonces
		r.Expired.RateCounters += n.RateCounters
		r.Expired.DeletionRecords += n.DeletionRecords
		r.Expired.WebSessions += n.WebSessions
		r.ExpiredBatches++
		if max(n.Families, n.Nonces, n.RateCounters, n.DeletionRecords, n.WebSessions) < size {
			return nil
		}
	}
}
