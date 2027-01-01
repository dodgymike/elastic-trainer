package deletion

import (
	"context"
	"errors"
	"slices"
	"strings"
	"sync"
	"testing"
	"testing/synctest"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/pgtest"
)

var (
	longGone = date(2028, 1, 1) // inactive at now
	cutDay   = date(2028, 6, 15)
)

// sweepRig is a database, a spy between it and the sweeper, and the sweeper's two clocks fixed at now.
type sweepRig struct {
	e   *pgtest.Env
	spy *spy
	w   *waits
	c   Config
}

func newRig(t *testing.T) *sweepRig { return rigOn(pgtest.New(t)) }

func rigOn(e *pgtest.Env) *sweepRig {
	g := &sweepRig{e: e, spy: &spy{DB: e.App, clock: now}, w: &waits{}}
	g.c = Config{Store: storeAt(g.spy, now), DB: g.spy, Now: clockAt(now), Wait: g.w.wait}
	return g
}

func (g *sweepRig) run(ctx context.Context) (Report, error) { return NewSweeper(g.c).Run(ctx) }

// untimed drops what depends on how long a run took.
func untimed(r Report) Report {
	r.InactiveTime, r.ExpiredTime = 0, 0
	return r
}

// due makes one inactive user and one expired nonce, work for each part.
func due(t *testing.T, e *pgtest.Env) (inactive string) {
	t.Helper()
	u := userSeen(t, e, longGone)
	must(t, storeAt(e.App, now.Add(-48*time.Hour)).ConsumeNonce(t.Context(), pgstore.NonceHash{7}, now.Add(-40*time.Hour)))
	return u.ID
}

func TestCutoff(t *testing.T) {
	east, west := time.FixedZone("east", 5*3600), time.FixedZone("west", -5*3600)
	for _, c := range []struct{ today, want time.Time }{
		{date(2030, 5, 15), date(2028, 5, 15)},
		{date(2030, 1, 31), date(2028, 1, 31)},
		{date(2030, 4, 30), date(2028, 4, 30)},
		{date(2030, 1, 1), date(2028, 1, 1)},
		{date(2030, 12, 31), date(2028, 12, 31)},
		{date(2028, 2, 29), date(2026, 2, 28)},
		{date(2028, 2, 28), date(2026, 2, 28)},
		{date(2030, 2, 28), date(2028, 2, 28)}, // not the 29th: the same day of the month
		{date(2030, 3, 1), date(2028, 3, 1)},
		{time.Date(2030, 3, 1, 23, 59, 59, 0, time.UTC), date(2028, 3, 1)},
		// The UTC day counts, whatever the zone says.
		{time.Date(2030, 3, 1, 2, 0, 0, 0, east), date(2028, 2, 28)},
		{time.Date(2029, 12, 31, 22, 0, 0, 0, west), date(2028, 1, 1)},
	} {
		if got := Cutoff(c.today); got != c.want {
			t.Errorf("Cutoff(%v) = %v, want %v", c.today, got, c.want)
		}
	}
}

func TestGuard(t *testing.T) {
	today := date(2030, 5, 15)
	for _, c := range []struct {
		cutoff time.Time
		refuse bool
	}{
		{date(2028, 5, 15), false}, // exactly 24 months
		{date(2028, 5, 14), false},
		{date(2028, 4, 30), false},
		{date(2000, 1, 1), false},
		{date(2028, 5, 16), true}, // a day short
		{date(2028, 6, 1), true},  // 23 months, though an earlier day of the month
		{date(2029, 5, 15), true},
		{today, true},
		{date(2031, 1, 1), true},
	} {
		if got := tooRecent(c.cutoff, today); got != c.refuse {
			t.Errorf("tooRecent(%v) = %v", c.cutoff, got)
		}
	}
	for day := date(2027, 1, 1); day.Before(date(2033, 1, 1)); day = day.AddDate(0, 0, 1) {
		c := Cutoff(day)
		if tooRecent(c, day) {
			t.Fatalf("the guard refuses Cutoff(%v)", day)
		}
		// Never before 24 full months: no more than a few days older than that either.
		if c.AddDate(2, 0, -1).After(day) || c.AddDate(2, 0, 3).Before(day) {
			t.Fatalf("Cutoff(%v) = %v", day, c)
		}
	}
}

func TestSweepKeepsTheBoundaryDay(t *testing.T) {
	parallel(t)
	g := newRig(t)
	kept := userSeen(t, g.e, cutDay)
	keptLate := userSeen(t, g.e, cutDay.Add(23*time.Hour+59*time.Minute))
	gone := userSeen(t, g.e, cutDay.Add(-time.Second))
	// Our clock in a zone already on the next day: the UTC day counts.
	g.c.Now = clockAt(now.In(time.FixedZone("east", 13*3600)))
	r, err := g.run(t.Context())
	must(t, err)
	if r.Found != 1 || r.Inactive != 1 || exists(t, g.e, gone.ID) || !exists(t, g.e, kept.ID) || !exists(t, g.e, keptLate.ID) {
		t.Errorf("%+v", r)
	}
	if got := g.spy.calls("countInactive")[0].args["before"]; got != "2028-06-15" {
		t.Error("counted before", got)
	}
	if count(t, g.e, "trainer.deletion_records WHERE user_id = CAST(:u AS text)", db.Args{"u": gone.ID}) != 1 {
		t.Error("no record")
	}
}

// Near midnight the two clocks can be on different days: the earlier one decides.
func TestSweepEarlierClockWins(t *testing.T) {
	parallel(t)
	before, after := time.Date(2030, 6, 14, 23, 40, 0, 0, time.UTC), time.Date(2030, 6, 15, 0, 20, 0, 0, time.UTC)
	e := pgtest.New(t)
	for name, c := range map[string]struct{ ours, theirs time.Time }{
		"database behind": {after, before},
		"database ahead":  {before, after},
	} {
		t.Run(name, func(t *testing.T) {
			u := userSeen(t, e, date(2028, 6, 14))
			g := rigOn(e)
			g.spy.clock, g.c.Now = c.theirs, clockAt(c.ours)
			r, err := g.run(t.Context())
			if err != nil || r.Found != 0 || !exists(t, e, u.ID) {
				t.Errorf("%+v, %v", r, err)
			}
		})
	}
}

func TestSweepClockSkew(t *testing.T) {
	parallel(t)
	g := newRig(t)
	id := due(t, g.e)
	before := dump(t, g.e)
	for _, off := range []time.Duration{time.Hour + time.Second, -time.Hour - time.Second, 48 * time.Hour, -48 * time.Hour} {
		g.spy.sent, g.spy.clock = nil, now.Add(off)
		r, err := g.run(t.Context())
		if !errors.Is(err, ErrClockSkew) || err.Error() != "deletion: clock: ClockSkew" || r != (Report{}) {
			t.Errorf("%v: %+v, %v", off, r, err)
		}
		if len(g.spy.sent) != 1 {
			t.Errorf("%v: %v", off, g.spy.kinds())
		}
	}
	unchanged(t, "skew", before, dump(t, g.e))
	for _, off := range []time.Duration{time.Hour, -time.Hour, 0} {
		g.spy.clock = now.Add(off)
		if _, err := g.run(t.Context()); err != nil {
			t.Errorf("%v: %v", off, err)
		}
	}
	if exists(t, g.e, id) {
		t.Error("not deleted")
	}
}

// The clock really is read from the database.
func TestSweepReadsTheDatabaseClock(t *testing.T) {
	parallel(t)
	e := pgtest.New(t)
	if _, err := NewSweeper(Config{Store: e.Store, DB: e.App}).Run(t.Context()); err != nil {
		t.Error(err)
	}
	for _, off := range []time.Duration{2 * time.Hour, -2 * time.Hour} {
		s := NewSweeper(Config{Store: e.Store, DB: e.App, Now: func() time.Time { return time.Now().Add(off) }})
		if _, err := s.Run(t.Context()); !errors.Is(err, ErrClockSkew) {
			t.Errorf("%v: %v", off, err)
		}
	}
}

func TestSweepGuardRefuses(t *testing.T) {
	parallel(t)
	g := newRig(t)
	id := due(t, g.e)
	for _, cutoff := range []time.Time{now, cutDay.AddDate(0, 0, 1)} {
		s := NewSweeper(g.c)
		s.cutoff = func(time.Time) time.Time { return cutoff }
		g.spy.sent = nil
		r, err := s.Run(t.Context())
		if !errors.Is(err, ErrCutoff) || err.Error() != "deletion: inactive: CutoffTooRecent" || r.Found != 0 || r.Inactive != 0 {
			t.Errorf("%+v, %v", r, err)
		}
		if k := g.spy.kinds(); k["countInactive"] != 0 || k["deleteInactive"] != 0 || k["deleteExpired"] != 1 {
			t.Error(k)
		}
	}
	if !exists(t, g.e, id) {
		t.Error("deleted")
	}
}

// inactive inserts n users last seen long ago.
func inactive(t *testing.T, e *pgtest.Env, n int) {
	t.Helper()
	owner(t, e, `INSERT INTO trainer.users (id, google_key, created_at, last_seen_on)
		SELECT md5('inactive' || g), '1.' || rpad(md5('key' || g), 43, 'x'), TIMESTAMPTZ '2027-01-01 00:00Z', DATE '2028-01-01'
		FROM generate_series(1, CAST(:n AS bigint)) AS g`, db.Args{"n": int64(n)})
}

func TestSweepMaximum(t *testing.T) {
	parallel(t)
	if MaxInactive != 50 {
		t.Fatal("MaxInactive is", MaxInactive)
	}
	g := newRig(t)
	inactive(t, g.e, 51)
	must(t, storeAt(g.e.App, now.Add(-48*time.Hour)).ConsumeNonce(t.Context(), pgstore.NonceHash{7}, now.Add(-40*time.Hour)))
	r, err := g.run(t.Context())
	if !errors.Is(err, ErrTooMany) || err.Error() != "deletion: inactive: TooManyInactive" {
		t.Error(err)
	}
	if untimed(r) != (Report{Found: 51, Inactive: 50, InactiveNotTried: 1, Expired: pgstore.Expired{Nonces: 1}, ExpiredBatches: 1}) {
		t.Errorf("%+v", r)
	}
	if count(t, g.e, "trainer.users", nil) != 1 || g.spy.kinds()["deleteInactive"] != 50 {
		t.Error("not 50 were deleted")
	}

	owner(t, g.e, `DELETE FROM trainer.users`, nil)
	owner(t, g.e, `DELETE FROM trainer.inactive_deletions`, nil)
	inactive(t, g.e, 50)
	g.spy.sent = nil
	r, err = g.run(t.Context())
	must(t, err)
	if r.Found != 50 || r.Inactive != 50 || g.spy.kinds()["deleteInactive"] != 50 || count(t, g.e, "trainer.users", nil) != 0 {
		t.Errorf("%+v", r)
	}
	for _, c := range g.spy.calls("deleteExpired") {
		if c.args["limit"] != int64(500) {
			t.Error("expired batch", c.args["limit"])
		}
	}
}

// With 120 due, each day's run deletes the 50 unused longest, also when the reply to every statement is lost once, and
// fails until no more than 50 are due.
func TestSweepTakesTheLongestUnusedFirst(t *testing.T) {
	parallel(t)
	for name, lossy := range map[string]bool{"": false, "lost replies": true} {
		t.Run(name, func(t *testing.T) {
			g := newRig(t)
			inactive(t, g.e, 120)
			// Number 120 is unused longest, number 1 the least.
			owner(t, g.e, `UPDATE trainer.users AS u SET last_seen_on = DATE '2028-01-01' - CAST(g AS integer)
				FROM generate_series(1, 120) AS g WHERE u.id = md5('inactive' || g)`, nil)
			userSeen(t, g.e, cutDay.AddDate(0, 0, 2)) // not due on any of the days
			for i, c := range []struct{ found, deleted, left int64 }{{120, 50, 70}, {70, 50, 20}, {20, 20, 0}} {
				g.at(now.AddDate(0, 0, i))
				lost := map[string]bool{}
				if lossy {
					g.spy.after = func(_ context.Context, s sent) error {
						key := s.kind
						if id, ok := s.args["user"].(string); ok {
							key += id
						}
						if lost[key] {
							return nil
						}
						lost[key] = true
						return busyErr()
					}
				}
				r, err := g.run(t.Context())
				if over := c.found > 50; over != errors.Is(err, ErrTooMany) || over != (err != nil) {
					t.Errorf("%d due: %v", c.found, err)
				}
				counted := c.deleted
				if lossy {
					counted = 0 // "at least": the work of a lost reply is not counted
				}
				if r.Found != c.found || r.Inactive != counted || r.InactiveFailed != 0 || r.InactiveNotTried != max(c.found-50, 0) {
					t.Errorf("%+v", r)
				}
				right := count(t, g.e, `generate_series(1, CAST(:left AS bigint)) AS g JOIN trainer.users AS u ON u.id = md5('inactive' || g)`, db.Args{"left": c.left})
				if all := count(t, g.e, "trainer.users", nil); all != c.left+1 || right != c.left {
					t.Errorf("%d accounts left, %d of them the right ones, want %d", all-1, right, c.left)
				}
			}
		})
	}
}

// With more than 50 due, one that fails is reported as well, and the next one is taken in its place.
func TestSweepOverTheMaximumWithAFailure(t *testing.T) {
	parallel(t)
	g := newRig(t)
	inactive(t, g.e, 51)
	failed := false
	g.spy.before = func(_ context.Context, s sent) error {
		if s.kind == "deleteInactive" && !failed {
			failed = true
			return permanent()
		}
		return nil
	}
	r, err := g.run(t.Context())
	if !errors.Is(err, ErrTooMany) || err.Error() != "deletion: inactive: TooManyInactive\ndeletion: inactive: 42501 (request req-1)" {
		t.Error(err)
	}
	if r.Found != 51 || r.Inactive != 50 || r.InactiveFailed != 1 || r.InactiveNotTried != 0 || count(t, g.e, "trainer.users", nil) != 1 {
		t.Errorf("%+v", r)
	}
}

// at sets every clock of the rig.
func (g *sweepRig) at(at time.Time) {
	g.spy.clock = at
	g.c.Store, g.c.Now = storeAt(g.spy, at), clockAt(at)
}

// The runs of one UTC day share the 50, whatever the first one was told; a new day has its own.
func TestSweepsOfOneDayShareTheMaximum(t *testing.T) {
	parallel(t)
	for name, first := range map[string]int64{"after a whole run": 50, "after a run that ended early": 30} {
		t.Run(name, func(t *testing.T) {
			g := newRig(t)
			inactive(t, g.e, 120)
			// Accounts deleted by their users are neither limited nor counted.
			leave := func() {
				for range 3 {
					must(t, storeAt(g.e.App, now).DeleteUser(t.Context(), userSeen(t, g.e, longGone).ID))
				}
			}
			leave()
			ctx, cancel := context.WithCancel(t.Context())
			defer cancel()
			tried := int64(0)
			g.spy.after = func(_ context.Context, s sent) error {
				if s.kind == "deleteInactive" {
					if tried++; tried == first && first < 50 {
						cancel()
					}
				}
				return nil
			}
			left := func(want int64) {
				t.Helper()
				if n := count(t, g.e, "trainer.users", nil); n != want {
					t.Fatalf("%d accounts left, want %d", n, want)
				}
			}
			if _, err := g.run(ctx); !errors.Is(err, ErrTooMany) {
				t.Error(err)
			}
			g.spy.after = nil
			left(120 - first)
			leave()
			for _, at := range []time.Time{now.Add(time.Minute), date(2030, 6, 16).Add(-time.Second)} {
				g.at(at)
				r, err := g.run(t.Context())
				if !errors.Is(err, ErrTooMany) || r.Found != 120-first || r.Inactive != 50-first || r.InactiveFailed != 0 || r.InactiveNotTried != 70 {
					t.Errorf("%+v, %v", r, err)
				}
				left(70)
				first = 50
			}
			g.at(date(2030, 6, 16))
			r, err := g.run(t.Context())
			if !errors.Is(err, ErrTooMany) || r.Found != 70 || r.Inactive != 50 || r.InactiveNotTried != 20 {
				t.Errorf("the next day: %+v, %v", r, err)
			}
			left(20)
			// Fewer than 50 are due, but the day's maximum is used up: that fails with the same reason.
			r, err = g.run(t.Context())
			if err == nil || err.Error() != "deletion: inactive: TooManyInactive" || r.Found != 20 || r.Inactive != 0 || r.InactiveNotTried != 20 {
				t.Errorf("used up: %+v, %v", r, err)
			}
			left(20)
			// Counts of earlier days go after two days.
			g.at(date(2030, 6, 18))
			_, err = g.run(t.Context())
			must(t, err)
			left(0)
			if n := count(t, g.e, "trainer.inactive_deletions", nil); n != 2 {
				t.Errorf("%d days are kept", n)
			}
		})
	}
}

// Runs at the same time share the 50 too, also when each loses the reply to every deletion once.
func TestSweepsAtOnceShareTheMaximum(t *testing.T) {
	parallel(t)
	for name, lossy := range map[string]bool{"": false, "lost replies": true} {
		t.Run(name, func(t *testing.T) {
			g := newRig(t)
			inactive(t, g.e, 120)
			var reports [3]Report
			var wg sync.WaitGroup
			for i := range reports {
				wg.Go(func() {
					p := &spy{DB: g.e.App, clock: now}
					lost := map[any]bool{}
					p.after = func(_ context.Context, s sent) error {
						if !lossy || s.kind != "deleteInactive" || lost[s.args["user"]] {
							return nil
						}
						lost[s.args["user"]] = true
						return busyErr()
					}
					var err error
					reports[i], err = NewSweeper(Config{Store: storeAt(p, now), DB: p, Now: clockAt(now), Wait: g.w.wait}).Run(t.Context())
					if !errors.Is(err, ErrTooMany) {
						t.Error(err)
					}
				})
			}
			wg.Wait()
			if total := reports[0].Inactive + reports[1].Inactive + reports[2].Inactive; !lossy && total != 50 {
				t.Errorf("%d counted", total)
			}
			if n := count(t, g.e, "trainer.users", nil); n != 70 {
				t.Errorf("%d accounts left", n)
			}
			if n := count(t, g.e, "trainer.inactive_deletions WHERE count = 50 AND day = DATE '2030-06-15'", nil); n != 1 {
				t.Error("the day's count is not 50")
			}
		})
	}
}

// The day is that of the earlier clock, as for the cut-off.
func TestSweepDayIsTheEarlierClocks(t *testing.T) {
	parallel(t)
	midnight := date(2030, 6, 15)
	for _, c := range []struct{ theirs, ours time.Time }{
		{midnight.Add(-time.Minute), midnight.Add(time.Minute)}, {midnight.Add(time.Minute), midnight.Add(-time.Minute)},
	} {
		g := newRig(t)
		inactive(t, g.e, 1)
		g.at(c.ours)
		g.spy.clock = c.theirs
		_, err := g.run(t.Context())
		must(t, err)
		if count(t, g.e, "trainer.inactive_deletions WHERE day = DATE '2030-06-14'", nil) != 1 {
			t.Error("counted for another day")
		}
	}
}

// Sixty accounts that always fail, unused longest, do not keep the ten after them from being deleted.
func TestSweepGoesPastManyFailingAccounts(t *testing.T) {
	parallel(t)
	for _, c := range []struct{ failing, healthy, deleted, failed, notTried int64 }{
		{60, 10, 10, 60, 0},
		{60, 60, 50, 60, 10},  // still no more than 50
		{205, 10, 0, 200, 15}, // no more than 200 are tried
	} {
		g := newRig(t)
		inactive(t, g.e, int(c.failing+c.healthy))
		owner(t, g.e, `UPDATE trainer.users AS u SET last_seen_on = DATE '2027-01-01' + CAST(g AS integer)
			FROM generate_series(1, 300) AS g WHERE u.id = md5('inactive' || g)`, nil)
		bad := map[any]bool{}
		for _, r := range owner(t, g.e, `SELECT id FROM trainer.users ORDER BY last_seen_on LIMIT CAST(:n AS bigint)`, db.Args{"n": c.failing}) {
			id, _ := r.Text(0)
			bad[id] = true
		}
		g.spy.before = func(_ context.Context, s sent) error {
			if s.kind == "deleteInactive" && bad[s.args["user"]] {
				return permanent()
			}
			return nil
		}
		r, err := g.run(t.Context())
		if err == nil || err.Error() != "deletion: inactive: TooManyInactive\ndeletion: inactive: 42501 (request req-1)" {
			t.Error(err)
		}
		if r.Found != c.failing+c.healthy || r.Inactive != c.deleted || r.InactiveFailed != c.failed || r.InactiveNotTried != c.notTried {
			t.Errorf("%+v", r)
		}
		if n := count(t, g.e, "trainer.users", nil); n != c.failing+c.healthy-c.deleted {
			t.Errorf("%d accounts left", n)
		}
	}
}

// endless is a store that always returns more inactive users than it is asked for.
type endless struct{ limits []int }

func (s *endless) ListInactive(_ context.Context, _ time.Time, limit int) ([]string, error) {
	s.limits = append(s.limits, limit)
	return make([]string, limit+3), nil
}

func (s *endless) DeleteInactive(context.Context, string, time.Time, time.Time, int) (bool, error) {
	return true, nil
}

func (s *endless) DeleteExpired(context.Context, int) (pgstore.Expired, error) {
	return pgstore.Expired{}, nil
}

func TestSweepNeverDeletesMoreThanTheMaximum(t *testing.T) {
	parallel(t)
	g := newRig(t)
	s := &endless{}
	g.c.Store, g.c.MaxInactive = s, 7
	inactive(t, g.e, 1) // something to look for
	r, err := g.run(t.Context())
	if !errors.Is(err, ErrTooMany) {
		t.Error(err)
	}
	if r.Inactive != 7 || len(s.limits) != 1 || s.limits[0] != 200 {
		t.Errorf("%+v, limits %v", r, s.limits)
	}
}

// The account unused longest cannot be deleted: the others still go, the expired rows too, and the run fails.
func TestSweepGoesOnPastAFailingAccount(t *testing.T) {
	parallel(t)
	const accounts = 6
	for name, c := range map[string]struct {
		fail    func(context.Context, sent) error
		failing int
		message string
	}{
		"refused":       {on("deleteInactive", permanent()), 1, "deletion: inactive: 42501 (request req-1)"},
		"two refused":   {on("deleteInactive", permanent()), 2, "deletion: inactive: 42501 (request req-1)"},
		"always busy":   {on("deleteInactive", busyErr()), 1, "deletion: inactive: DatabaseResumingException"},
		"never answers": {hang("deleteInactive"), 1, "deletion: inactive: OutOfTime"},
	} {
		t.Run(name, func(t *testing.T) {
			g := newRig(t)
			bad := map[any]bool{}
			for i := range accounts {
				u := userSeen(t, g.e, longGone.AddDate(0, 0, i))
				if i < c.failing {
					bad[u.ID] = true
				}
			}
			expire(t, g.e, "nonces", "", 1)
			g.c.AccountTime = 20 * time.Second
			if name == "never answers" || name == "always busy" {
				g.c.AccountTime = 300 * time.Millisecond
			}
			g.spy.before = func(ctx context.Context, s sent) error {
				if bad[s.args["user"]] {
					return c.fail(ctx, s)
				}
				return nil
			}
			r, err := g.run(t.Context())
			if err == nil || !strings.HasPrefix(err.Error(), c.message) || strings.Contains(err.Error(), "\n") {
				t.Errorf("%v", err)
			}
			if r.Found != accounts || r.Inactive != accounts-int64(c.failing) || r.InactiveFailed != int64(c.failing) || r.InactiveNotTried != 0 || r.Expired.Nonces != 1 {
				t.Errorf("%+v", r)
			}
			if left := count(t, g.e, "trainer.users", nil); left != int64(c.failing) {
				t.Errorf("%d accounts left", left)
			}
			// The next run, with nothing wrong, finishes the work.
			g.spy.before = nil
			r, err = g.run(t.Context())
			must(t, err)
			if r.Inactive != int64(c.failing) || r.InactiveFailed != 0 || count(t, g.e, "trainer.users", nil) != 0 {
				t.Errorf("the next run: %+v", r)
			}
		})
	}
}

// listed is a store and a database in memory: its inactive accounts, of which some never answer.
type listed struct {
	ids  []string
	hang map[string]bool
}

func (l *listed) ListInactive(context.Context, time.Time, int) ([]string, error) {
	return slices.Clone(l.ids), nil
}

func (l *listed) DeleteInactive(ctx context.Context, id string, _, _ time.Time, _ int) (bool, error) {
	if l.hang[id] {
		<-ctx.Done()
		return false, ctx.Err()
	}
	l.ids = slices.DeleteFunc(l.ids, func(have string) bool { return have == id })
	return true, nil
}

func (l *listed) DeleteExpired(context.Context, int) (pgstore.Expired, error) {
	return pgstore.Expired{}, nil
}

func (l *listed) Query(_ context.Context, sql string, _ db.Args) ([]db.Row, error) {
	if sql == sqlNow {
		return []db.Row{{time.Now().Unix()}}, nil
	}
	return []db.Row{{int64(len(l.ids))}}, nil
}

// With five accounts that never answer first in the list, more than a run has time for, the others are deleted
// within a few daily runs, whatever day the first run is on. The time is simulated.
func TestSweepReachesEveryAccountWithinDays(t *testing.T) {
	for wait := range 8 {
		synctest.Test(t, func(t *testing.T) {
			l := &listed{hang: map[string]bool{"h1": true, "h2": true, "h3": true, "h4": true, "h5": true},
				ids: []string{"h1", "h2", "h3", "h4", "h5", "a", "b", "c"}}
			time.Sleep(time.Duration(wait) * 24 * time.Hour)
			notTried := false
			for range 3 {
				before := int64(len(l.ids))
				r, err := NewSweeper(Config{Store: l, DB: l}).Run(t.Context())
				if err == nil {
					t.Error("the run did not fail")
				}
				if r.Found != before || r.Inactive+r.InactiveFailed+r.InactiveNotTried != before ||
					before-r.Inactive != int64(len(l.ids)) {
					t.Errorf("%d accounts, %d left: %+v", before, len(l.ids), r)
				}
				notTried = notTried || r.InactiveNotTried > 0
				time.Sleep(24 * time.Hour)
			}
			if len(l.ids) != 5 {
				t.Errorf("first run on day %d: %v left", wait, l.ids)
			}
			if wait == 3 && !notTried { // the day that starts at the first of the five
				t.Error("every account was tried, so the time was not used up")
			}
		})
	}
}

func TestSweepStartsOnePlaceFurtherEachDay(t *testing.T) {
	day := date(2030, 6, 15)
	seen := map[int]bool{}
	for i := range 8 {
		at := day.AddDate(0, 0, i)
		first := place(at, 8)
		if first != place(at.Add(24*time.Hour-time.Second), 8) || first != (place(day, 8)+i)%8 {
			t.Errorf("day %d starts at %d", i, first)
		}
		seen[first] = true
	}
	if len(seen) != 8 || place(day, 1) != 0 || place(day, 0) != 0 {
		t.Error(seen)
	}
}

// expire inserts n expired rows of one kind, and one that is still live.
func expire(t *testing.T, e *pgtest.Env, kind string, userID string, n int) {
	t.Helper()
	switch kind {
	case "families":
		for range n {
			family(t, e, userID, now.Add(-48*time.Hour), time.Hour)
		}
		family(t, e, userID, now, time.Hour)
	case "web_sessions":
		for i := range n {
			u := userSeen(t, e, now)
			webSession(t, e, u.ID, now.Add(-pgstore.WebSessionIdle-time.Duration(i)*time.Hour))
		}
		webSession(t, e, userID, now.Add(-time.Hour))
	case "nonces":
		for i := range n {
			must(t, storeAt(e.App, now.Add(-48*time.Hour)).ConsumeNonce(t.Context(), pgstore.NonceHash{byte(i)}, now.Add(-40*time.Hour)))
		}
		must(t, storeAt(e.App, now).ConsumeNonce(t.Context(), pgstore.NonceHash{255}, now.Add(time.Minute)))
	case "rate_counters":
		for range n {
			u := userSeen(t, e, now)
			_, err := storeAt(e.App, now.Add(-2*time.Hour)).IncrementRate(t.Context(), u.ID)
			must(t, err)
		}
		_, err := storeAt(e.App, now).IncrementRate(t.Context(), userID)
		must(t, err)
	case "deletion_records":
		for i := range n + 1 {
			u := userSeen(t, e, now)
			at := now.Add(-pgstore.DeletionKeep - time.Hour)
			if i == n {
				at = now
			}
			must(t, storeAt(e.App, at).DeleteUser(t.Context(), u.ID))
		}
	}
}

func TestSweepExpiredBatchesOfEveryKind(t *testing.T) {
	parallel(t)
	g := newRig(t)
	empty := dump(t, g.e)
	for _, kind := range []string{"families", "nonces", "rate_counters", "deletion_records", "web_sessions"} {
		for _, c := range []struct{ rows, batches int }{{0, 1}, {1, 1}, {2, 2}, {4, 3}, {5, 3}} {
			load(t, g.e, empty)
			u := userSeen(t, g.e, now)
			expire(t, g.e, kind, u.ID, c.rows)
			before := count(t, g.e, "trainer."+kind, nil)
			g.c.ExpiredBatch = 2
			r, err := g.run(t.Context())
			must(t, err)
			want := map[string]pgstore.Expired{
				"families": {Families: int64(c.rows)}, "nonces": {Nonces: int64(c.rows)},
				"rate_counters": {RateCounters: int64(c.rows)}, "deletion_records": {DeletionRecords: int64(c.rows)},
				"web_sessions": {WebSessions: int64(c.rows)},
			}[kind]
			if r.Expired != want || r.ExpiredBatches != c.batches {
				t.Errorf("%d %s: %+v", c.rows, kind, r)
			}
			if left := count(t, g.e, "trainer."+kind, nil); left != before-int64(c.rows) || left != 1 {
				t.Errorf("%d %s: %d left of %d", c.rows, kind, left, before)
			}
		}
	}
}

func TestSweepLeavesLiveRowsAlone(t *testing.T) {
	parallel(t)
	g := newRig(t)
	u := userSeen(t, g.e, now)
	family(t, g.e, u.ID, now, time.Hour)
	webSession(t, g.e, u.ID, now.Add(-pgstore.WebSessionIdle+time.Second))
	result(t, g.e, u.ID, now, "r1")
	progress(t, g.e, u.ID, now)
	must(t, storeAt(g.e.App, now).ConsumeNonce(t.Context(), pgstore.NonceHash{1}, now.Add(time.Minute)))
	other := userSeen(t, g.e, now)
	must(t, storeAt(g.e.App, now).DeleteUser(t.Context(), other.ID))
	userSeen(t, g.e, cutDay)
	before := dump(t, g.e)
	r, err := g.run(t.Context())
	must(t, err)
	if untimed(r) != (Report{ExpiredBatches: 1}) {
		t.Errorf("%+v", r)
	}
	unchanged(t, "live rows", before, dump(t, g.e))
}

// userTables asks the catalogue which tables hold something of a user, so that a new one is covered.
func userTables(t *testing.T, e *pgtest.Env) []string {
	t.Helper()
	var out []string
	for _, r := range owner(t, e, `SELECT CAST(table_name AS text) FROM information_schema.columns
		WHERE table_schema = 'trainer' AND column_name = 'user_id' AND table_name <> 'deletion_records' ORDER BY 1`, nil) {
		name, _ := r.Text(0)
		out = append(out, name)
	}
	if len(out) < 3 {
		t.Fatalf("only %v have a user_id", out)
	}
	return out
}

// everything gives a user rows, made at at, in every table with a user_id.
func everything(t *testing.T, e *pgtest.Env, userID string, at time.Time) {
	t.Helper()
	family(t, e, userID, at, 30*24*time.Hour)
	family(t, e, userID, at.Add(-48*time.Hour), time.Hour) // expired
	result(t, e, userID, at, "r1")
	progress(t, e, userID, at)
	webSession(t, e, userID, at)
	for _, table := range userTables(t, e) {
		if count(t, e, "trainer."+table+" WHERE user_id = CAST(:u AS text)", db.Args{"u": userID}) == 0 {
			t.Fatalf("this test makes no row in %s: add one to everything()", table)
		}
	}
}

// nothingLeft fails unless all that remains of the user is its deletion record.
func nothingLeft(t *testing.T, e *pgtest.Env, userID string) {
	t.Helper()
	args := db.Args{"u": userID}
	for _, table := range userTables(t, e) {
		if n := count(t, e, "trainer."+table+" WHERE user_id = CAST(:u AS text)", args); n != 0 {
			t.Errorf("%d rows of a deleted user in %s", n, table)
		}
	}
	if count(t, e, "trainer.users WHERE id = CAST(:u AS text)", args) != 0 ||
		count(t, e, "trainer.deletion_records WHERE user_id = CAST(:u AS text)", args) != 1 {
		t.Error("the user row is there, or the record is not")
	}
}

func TestSweepLeavesNothingOfADeletedUser(t *testing.T) {
	parallel(t)
	g := newRig(t)
	u := userSeen(t, g.e, longGone)
	everything(t, g.e, u.ID, longGone)
	_, err := g.run(t.Context())
	must(t, err)
	nothingLeft(t, g.e, u.ID)
}

// One deletion of any kind takes an account's website sessions and its days done, and leaves another account's.
func TestSessionsAndDaysGoTogether(t *testing.T) {
	parallel(t)
	held := func(e *pgtest.Env, userID string) [3]int64 {
		args := db.Args{"u": userID}
		const of = " WHERE user_id = CAST(:u AS text)"
		return [3]int64{count(t, e, "trainer.web_sessions"+of, args), count(t, e, "trainer.progress_programmes"+of, args),
			count(t, e, "trainer.progress_days"+of, args)}
	}
	s := newSides(t)
	before := point.Add(-time.Hour)
	for name, c := range map[string]struct {
		at  time.Time // when the account was last used
		run func(t *testing.T, userID string)
		on  *pgtest.Env
		// The re-delete signs everyone in the copy out, and keeps their days.
		other [3]int64
	}{
		"the account is deleted": {before, func(t *testing.T, id string) {
			must(t, storeAt(s.live.App, now).DeleteUser(t.Context(), id))
		}, s.live, [3]int64{1, 1, 1}},
		"the sweep": {longGone, func(t *testing.T, id string) {
			g := newRig(t)
			load(t, g.e, dump(t, s.live))
			_, err := g.run(t.Context())
			must(t, err)
			load(t, s.live, dump(t, g.e))
		}, s.live, [3]int64{1, 1, 1}},
		"the re-delete": {before, func(t *testing.T, id string) {
			load(t, s.copy, dump(t, s.live))
			must(t, storeAt(s.live.App, now).DeleteUser(t.Context(), id))
			if got := held(s.copy, id); got != [3]int64{1, 1, 1} {
				t.Fatalf("the copy holds %v before", got)
			}
			_, err := s.run(t.Context(), small, forced)
			must(t, err)
		}, s.copy, [3]int64{0, 1, 1}},
	} {
		t.Run(name, func(t *testing.T) {
			empty := snapshot{}
			for table := range dump(t, s.live) {
				empty[table] = "[]"
			}
			load(t, s.live, empty)
			goes, stays := userSeen(t, s.live, c.at), userSeen(t, s.live, before)
			everything(t, s.live, goes.ID, c.at)
			everything(t, s.live, stays.ID, before)
			if name == "the sweep" { // whose clock is ahead of the scene's: keep this one's session live
				owner(t, s.live, "UPDATE trainer.web_sessions SET created_at = to_timestamp(CAST(:at AS bigint)), last_used_at = to_timestamp(CAST(:at AS bigint)) WHERE user_id = CAST(:u AS text)",
					db.Args{"at": now.Unix(), "u": stays.ID})
			}
			if got := held(s.live, goes.ID); got != [3]int64{1, 1, 1} {
				t.Fatalf("held %v before", got)
			}
			c.run(t, goes.ID)
			nothingLeft(t, c.on, goes.ID)
			if got := held(c.on, goes.ID); got != [3]int64{} {
				t.Errorf("left %v", got)
			}
			if got := held(c.on, stays.ID); got != c.other {
				t.Errorf("the other account holds %v, want %v", got, c.other)
			}
		})
	}
}

// manyDue makes work needing several batches of both parts.
func manyDue(t *testing.T, e *pgtest.Env) {
	t.Helper()
	inactive(t, e, 5)
	u := userSeen(t, e, now)
	expire(t, e, "families", u.ID, 5)
}

func smallBatches(g *sweepRig) { g.c.ExpiredBatch = 2 }

// cleanEnd is the database after a run with no failures.
func cleanEnd(t *testing.T, g *sweepRig, start snapshot) snapshot {
	t.Helper()
	_, err := g.run(t.Context())
	must(t, err)
	end := dump(t, g.e)
	load(t, g.e, start)
	g.spy.sent = nil
	return end
}

func TestSweepRecoversWhenEveryCallIsBusyAtFirst(t *testing.T) {
	parallel(t)
	g := newRig(t)
	manyDue(t, g.e)
	start := dump(t, g.e)
	smallBatches(g)
	end := cleanEnd(t, g, start)
	calls := 0
	g.spy.before = func(context.Context, sent) error {
		calls++
		if calls%2 == 1 {
			return busyErr()
		}
		return nil
	}
	r, err := g.run(t.Context())
	must(t, err)
	if r.Inactive != 5 || r.Found != 5 || r.Expired.Families != 5 || r.ExpiredBatches != 3 {
		t.Errorf("%+v", r)
	}
	// Eleven calls (clock, count, list, five users, three batches), each busy once, so each wait is the first
	// of the schedule.
	if g.w.seconds() != "1 1 1 1 1 1 1 1 1 1 1" {
		t.Error("waits", g.w.seconds())
	}
	unchanged(t, "after busy calls", end, dump(t, g.e))
}

// bareBusy is a store whose first call of each kind returns pgstore.ErrBusy itself.
type bareBusy struct {
	Store
	inactive, expired int
}

func (s *bareBusy) DeleteInactive(ctx context.Context, id string, before, today time.Time, most int) (bool, error) {
	if s.inactive++; s.inactive == 1 {
		return false, pgstore.ErrBusy
	}
	return s.Store.DeleteInactive(ctx, id, before, today, most)
}

func (s *bareBusy) DeleteExpired(ctx context.Context, limit int) (pgstore.Expired, error) {
	if s.expired++; s.expired == 1 {
		return pgstore.Expired{}, pgstore.ErrBusy
	}
	return s.Store.DeleteExpired(ctx, limit)
}

func TestSweepRetriesPgstoreBusy(t *testing.T) {
	parallel(t)
	g := newRig(t)
	due(t, g.e)
	s := &bareBusy{Store: g.c.Store}
	g.c.Store = s
	r, err := g.run(t.Context())
	must(t, err)
	if r.Inactive != 1 || r.Expired.Nonces != 1 || s.inactive != 2 || s.expired != 2 || g.w.seconds() != "1 1" {
		t.Errorf("%+v, waits %s", r, g.w.seconds())
	}
}

func TestSweepBusyForever(t *testing.T) {
	parallel(t)
	const gaveUp = "DatabaseResumingException, out of time"
	for _, c := range []struct {
		statement, message string
		inactive, expired  int64
	}{
		{"now", "deletion: clock: " + gaveUp, 0, 0},
		{"countInactive", "deletion: inactive: " + gaveUp, 0, 1},
		{"listInactive", "deletion: inactive: " + gaveUp, 0, 1},
		{"deleteInactive", "deletion: inactive: " + gaveUp, 0, 1},
		{"deleteExpired", "deletion: expired: " + gaveUp, 1, 0},
	} {
		g := newRig(t)
		due(t, g.e)
		g.spy.before = on(c.statement, busyErr())
		g.w.most = 6
		r, err := g.run(t.Context())
		if !errors.Is(err, ErrOutOfTime) || err.Error() != c.message {
			t.Errorf("%s: %v", c.statement, err)
		}
		if r.Inactive != c.inactive || r.Expired.Nonces != c.expired {
			t.Errorf("%s: %+v", c.statement, r)
		}
		if g.w.seconds() != "1 2 5 5 5 5" || g.spy.kinds()[c.statement] != 6 {
			t.Errorf("%s: waits %s, calls %v", c.statement, g.w.seconds(), g.spy.kinds())
		}
	}
}

func TestSweepPermanentFailure(t *testing.T) {
	parallel(t)
	for _, c := range []struct {
		statement, part   string
		inactive, expired int64
	}{
		{"now", "clock", 0, 0},
		{"countInactive", "inactive", 0, 1},
		{"listInactive", "inactive", 0, 1},
		{"deleteInactive", "inactive", 0, 1},
		{"deleteExpired", "expired", 1, 0},
	} {
		g := newRig(t)
		id := due(t, g.e)
		g.spy.before = on(c.statement, permanent())
		r, err := g.run(t.Context())
		var failed *Error
		if !errors.As(err, &failed) || err.Error() != "deletion: "+c.part+": 42501 (request req-1)" || errors.Is(err, ErrOutOfTime) {
			t.Errorf("%s: %v", c.statement, err)
		}
		if r.Inactive != c.inactive || r.Expired.Nonces != c.expired || exists(t, g.e, id) != (c.inactive == 0) {
			t.Errorf("%s: %+v", c.statement, r)
		}
		if len(g.w.got) != 0 || g.spy.kinds()[c.statement] != 1 {
			t.Errorf("%s was retried: %v", c.statement, g.spy.kinds())
		}
	}
}

func TestSweepBothPartsFail(t *testing.T) {
	parallel(t)
	g := newRig(t)
	g.spy.before = func(_ context.Context, s sent) error {
		if s.kind == "now" {
			return nil
		}
		return permanent()
	}
	_, err := g.run(t.Context())
	want := "deletion: inactive: 42501 (request req-1)\ndeletion: expired: 42501 (request req-1)"
	if err == nil || err.Error() != want {
		t.Error(err)
	}
}

// loud is an error whose text must never be passed on.
type loud struct{ endless }

func (*loud) DeleteInactive(context.Context, string, time.Time, time.Time, int) (bool, error) {
	return false, errors.New("MARKERtext")
}

func (*loud) DeleteExpired(context.Context, int) (pgstore.Expired, error) {
	return pgstore.Expired{}, pgstore.ErrInvalid
}

func TestSweepErrorsCarryNoForeignText(t *testing.T) {
	parallel(t)
	g := newRig(t)
	g.c.Store = &loud{}
	inactive(t, g.e, 1)
	_, err := g.run(t.Context())
	if err == nil || err.Error() != "deletion: inactive: Failed\ndeletion: expired: Invalid" {
		t.Error(err)
	}
}

func TestSweepMalformedReply(t *testing.T) {
	for _, rows := range [][]db.Row{nil, {{}}, {{int64(1), int64(2)}}, {{"text"}}, {{nil}}, {{int64(1)}, {int64(1)}}} {
		s := NewSweeper(Config{Store: &endless{}, DB: fixedReply(rows), Now: clockAt(now)})
		if _, err := s.Run(t.Context()); err == nil || err.Error() != "deletion: clock: MalformedReply" {
			t.Errorf("%v: %v", rows, err)
		}
	}
}

type fixedReply []db.Row

func (f fixedReply) Query(context.Context, string, db.Args) ([]db.Row, error) { return f, nil }

// A reply lost after the commit: the retry is safe, and the lost work is not counted.
func TestSweepLostReply(t *testing.T) {
	parallel(t)
	for _, statement := range []string{"now", "countInactive", "listInactive", "deleteInactive", "deleteExpired"} {
		g := newRig(t)
		manyDue(t, g.e)
		start := dump(t, g.e)
		smallBatches(g)
		end := cleanEnd(t, g, start)
		lost := false
		g.spy.after = func(_ context.Context, s sent) error {
			if s.kind == statement && !lost {
				lost = true
				return busyErr()
			}
			return nil
		}
		r, err := g.run(t.Context())
		must(t, err)
		wantInactive, wantExpired := int64(5), int64(5)
		if statement == "deleteInactive" {
			wantInactive = 4
		}
		if statement == "deleteExpired" {
			wantExpired = 3
		}
		if !lost || r.Inactive != wantInactive || r.Expired.Families != wantExpired || g.w.seconds() != "1" {
			t.Errorf("%s: %+v, waits %s", statement, r, g.w.seconds())
		}
		unchanged(t, statement, end, dump(t, g.e))
	}
}

// near reports whether a deadline is want after start, give or take the time a test takes.
func near(got, start time.Time, want time.Duration) bool {
	d := got.Sub(start) - want
	return d > -5*time.Second && d < 5*time.Second
}

func TestSweepSharesTheTime(t *testing.T) {
	parallel(t)
	for _, c := range []struct{ deadline, whole time.Duration }{
		{10 * time.Minute, 10 * time.Minute},
		{0, DefaultBudget},
	} {
		g := newRig(t)
		due(t, g.e)
		ctx := t.Context()
		start := time.Now()
		if c.deadline > 0 {
			var cancel context.CancelFunc
			ctx, cancel = context.WithDeadline(ctx, start.Add(c.deadline))
			defer cancel()
		}
		_, err := g.run(ctx)
		must(t, err)
		for _, s := range g.spy.sent {
			want := c.whole
			switch s.kind {
			case "countInactive", "listInactive":
				want = c.whole / 2
			case "deleteInactive":
				want = accountTime
			}
			if !near(s.deadline, start, want) {
				t.Errorf("%s of %v has %v", s.kind, c.whole, s.deadline.Sub(start))
			}
		}
	}
}

// hang blocks a statement until its context ends, as a call to a stuck database would.
func hang(statement string) func(context.Context, sent) error {
	return func(ctx context.Context, s sent) error {
		if s.kind != statement {
			return nil
		}
		<-ctx.Done()
		return db.NewError("RequestCanceled", "", true, ctx.Err())
	}
}

func TestSweepDeadlineDuringEachPart(t *testing.T) {
	t.Parallel()
	for _, c := range []struct {
		statement, part   string
		inactive, expired int64
	}{
		{"now", "clock", 0, 0},
		{"countInactive", "inactive", 0, 1},
		{"listInactive", "inactive", 0, 1},
		{"deleteInactive", "inactive", 0, 1},
		{"deleteExpired", "expired", 1, 0},
	} {
		t.Run(c.statement, func(t *testing.T) {
			parallel(t)
			g := newRig(t)
			due(t, g.e)
			g.spy.before = hang(c.statement)
			// Long enough for the calls before the hung one on a slow machine.
			ctx, cancel := context.WithTimeout(t.Context(), 4*time.Second)
			defer cancel()
			r, err := g.run(ctx)
			if !errors.Is(err, ErrOutOfTime) || err.Error() != "deletion: "+c.part+": OutOfTime" {
				t.Error(err)
			}
			if r.Inactive != c.inactive || r.Expired.Nonces != c.expired {
				t.Errorf("%+v", r)
			}
		})
	}
}

// Time that runs out between two batches, with work left, is an error too.
func TestSweepOutOfTimeBetweenBatches(t *testing.T) {
	parallel(t)
	g := newRig(t)
	manyDue(t, g.e)
	smallBatches(g)
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	g.spy.after = func(_ context.Context, s sent) error {
		if s.kind == "deleteInactive" {
			cancel()
		}
		return nil
	}
	r, err := g.run(ctx)
	if !errors.Is(err, context.Canceled) || r.Inactive != 1 || r.Expired.Families != 0 {
		t.Errorf("%+v, %v", r, err)
	}
	if err.Error() != "deletion: inactive: Canceled\ndeletion: expired: Canceled" {
		t.Errorf("%q", err)
	}
}

func TestSweepReportsTheTimeOfEachPart(t *testing.T) {
	parallel(t)
	g := newRig(t)
	due(t, g.e)
	at := now
	g.c.Now = func() time.Time { return at }
	g.spy.before = func(_ context.Context, s sent) error {
		switch s.kind {
		case "deleteInactive":
			at = at.Add(3 * time.Second)
		case "deleteExpired":
			at = at.Add(5 * time.Second)
		}
		return nil
	}
	r, err := g.run(t.Context())
	must(t, err)
	if r.InactiveTime != 3*time.Second || r.ExpiredTime != 5*time.Second {
		t.Errorf("%v %v", r.InactiveTime, r.ExpiredTime)
	}
}

func TestSleepEndsWithTheContext(t *testing.T) {
	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	if err := sleep(ctx, time.Hour); !errors.Is(err, context.Canceled) {
		t.Error(err)
	}
	if err := sleep(t.Context(), 0); err != nil {
		t.Error(err)
	}
}
