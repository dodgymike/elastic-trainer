package pgstore_test

import (
	"context"
	"errors"
	"fmt"
	"slices"
	"testing"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
)

const unlimited = 1 << 40

// limits makes e.s a store with these limits.
func (e *env) limits(stored, daily int64) {
	e.s = pgstore.New(e.rec, pgstore.WithClock(func() time.Time { return e.now }), pgstore.WithResultLimits(stored, daily))
}

// fill inserts n results received at at.
func (e *env) fill(userID, prefix string, n int64, at time.Time) {
	e.t.Helper()
	e.sql(`INSERT INTO trainer.results SELECT CAST(:u AS text), CAST(:p AS text) || g, 's', 'p', 0, 0, 0, false,
		jsonb_build_array(), to_timestamp(CAST(:at AS bigint)) FROM generate_series(1, CAST(:n AS bigint)) AS g`,
		db.Args{"u": userID, "p": prefix, "n": n, "at": at.Unix()})
}

// full wants exactly these results refused for lack of room.
func (e *env) full(userID string, results []pgstore.Result, unfit ...string) {
	e.t.Helper()
	ids, err := e.s.PutNew(e.ctx, userID, e.now, results)
	refused, ok := errors.AsType[*pgstore.FullError](err)
	if !ok || ids != nil || !slices.Equal(refused.IDs, unfit) {
		e.t.Fatalf("got %v, %v, want no room for %v", ids, err, unfit)
	}
}

// late wants the whole call refused for the day, with this wait.
func (e *env) late(userID string, results []pgstore.Result, wait time.Duration) {
	e.t.Helper()
	before := e.held(userID).results
	ids, err := e.s.PutNew(e.ctx, userID, e.now, results)
	refused, ok := errors.AsType[*pgstore.DailyLimitError](err)
	if !ok || ids != nil || refused.RetryAfter != wait {
		e.t.Fatalf("got %v, %+v, want a wait of %v", ids, err, wait)
	}
	if n := e.held(userID).results; n != before {
		e.t.Fatalf("%d results, then %d: a refused call wrote", before, n)
	}
}

func (e *env) holds(userID string, n int64) {
	e.t.Helper()
	if got := e.held(userID).results; got != n {
		e.t.Fatalf("%d results, want %d", got, n)
	}
}

func TestStorageLimit(t *testing.T) {
	e := newEnv(t)
	e.limits(10, unlimited)
	u, other := e.user(), e.user()
	e.fill(u.ID, "old", 7, testNow.Add(-1000*time.Hour))

	// Exactly full, then one more.
	e.fill(other.ID, "old", 7, testNow)
	e.putNew(other.ID, batch("a", "b", "c"), nil, nil)
	e.holds(other.ID, 10)
	e.full(other.ID, batch("d"), "d")

	// One too many: those that fit are the first sent, not the first by id.
	sent := batch("z", "m", "k", "a")
	e.full(u.ID, sent, "a")
	e.holds(u.ID, 10)
	if all := e.stored(u.ID); all["z"] == "" || all["m"] == "" || all["k"] == "" {
		t.Fatal("not the first three sent")
	}

	// The reply was lost and the same call is made again, then a later upload repeats it.
	e.full(u.ID, sent, "a")
	e.putNew(u.ID, sent[:3], nil, nil)
	e.now = e.now.Add(time.Minute)
	e.putNew(u.ID, sent, []string{"z", "m", "k"}, nil)
	e.full(u.ID, sent[3:], "a")

	// Full: repeats are still answered as repeats, and only new ones are refused.
	e.putNew(u.ID, batch("old1", "k"), []string{"old1", "k"}, nil)
	e.putNew(u.ID, batch("new", "old1"), []string{"old1"}, nil)
	e.full(u.ID, batch("new2", "new1"), "new2", "new1")
	e.holds(u.ID, 10)
	e.putNew(newID(), batch("a"), nil, pgstore.ErrUserNotActive)

	// Another account is not affected.
	e.putNew(e.user().ID, batch("a"), nil, nil)
}

func TestDailyLimit(t *testing.T) {
	e := newEnv(t)
	e.limits(unlimited, 10)
	u := e.user()
	const day, hour = 24 * time.Hour, time.Hour
	e.putNew(u.ID, batch("a1", "a2", "a3", "a4", "a5"), nil, nil)
	e.now = testNow.Add(hour)
	five := batch("b1", "b2", "b3", "b4", "b5")
	e.late(u.ID, append(batch("b0"), five...), 23*hour) // one over
	e.putNew(u.ID, five, nil, nil)                      // exactly the limit
	e.putNew(u.ID, five, nil, nil)                      // the reply was lost
	e.now = testNow.Add(2 * hour)
	e.putNew(u.ID, batch("a1", "b1"), []string{"a1", "b1"}, nil)
	e.putNew(u.ID, batch("a1", "c1"), []string{"a1"}, nil)
	e.putNew(e.user().ID, batch("a1"), nil, nil)

	// The wait is until enough of the oldest have left the window: the first five, then a later one too.
	c := batch("c1", "c2", "c3", "c4", "c5", "c6")
	e.late(u.ID, c[:1], 22*hour)
	e.late(u.ID, c[:5], 22*hour)
	e.late(u.ID, c, 23*hour)
	e.late(u.ID, append(c, batch("d1", "d2", "d3", "d4", "d5")...), day) // more than any day takes

	e.now = testNow.Add(day - time.Second)
	e.late(u.ID, c[:5], time.Second)
	e.now = testNow.Add(day)
	e.late(u.ID, c, hour)
	e.putNew(u.ID, c[:5], nil, nil)
	e.holds(u.ID, 15)

	// Rows from a clock that is ahead never make the wait longer than a day.
	ahead := e.user()
	e.fill(ahead.ID, "x", 10, e.now.Add(3*hour))
	e.late(ahead.ID, c[:1], day)
}

func TestBothLimits(t *testing.T) {
	e := newEnv(t)
	u := e.user()
	e.fill(u.ID, "x", 10, testNow)
	three := batch("a", "b", "c")
	e.limits(12, 10)
	e.late(u.ID, three, 24*time.Hour)
	e.limits(12, 12)
	e.full(u.ID, three, "c") // the two that fit are within the day, and "c" does not count for it
	e.holds(u.ID, 12)
	e.full(u.ID, three, "c") // the reply was lost

	// Only the two that fit are waited for: when the oldest two results have left, not three.
	v := e.user()
	for i := range int64(10) {
		e.fill(v.ID, fmt.Sprint("x", i, "-"), 1, testNow.Add(time.Duration(i-10)*time.Hour))
	}
	e.limits(12, 10)
	e.late(v.ID, three, 15*time.Hour)
	e.now = testNow.Add(15*time.Hour - time.Second)
	e.late(v.ID, three, time.Second)
	e.now = testNow.Add(15 * time.Hour)
	e.full(v.ID, three, "c")
	e.holds(v.ID, 12)

	e.now, u = testNow, e.user()
	e.fill(u.ID, "x", 10, testNow)
	e.limits(10, 10)
	e.full(u.ID, three, "a", "b", "c")
	e.limits(9, 5) // as after a limit was lowered
	e.full(u.ID, three, "a", "b", "c")
	e.now = testNow.Add(time.Second)
	e.putNew(u.ID, batch("x1"), []string{"x1"}, nil)
}

// The store as the service makes it uses the named limits.
func TestDefaultLimits(t *testing.T) {
	e := newEnv(t)
	u, busy := e.user(), e.user()
	e.fill(u.ID, "x", pgstore.MaxStoredResults-1, testNow.Add(-24*time.Hour))
	e.full(u.ID, batch("a", "b"), "b")
	e.fill(busy.ID, "x", pgstore.MaxDailyResults-1, testNow)
	e.late(busy.ID, batch("a", "b"), 24*time.Hour)
	e.putNew(busy.ID, batch("a"), nil, nil)
	e.late(busy.ID, batch("b"), 24*time.Hour)
}

// Over the daily limit but not full, repeats alone are answered as repeats.
func TestRepeatsOverTheDailyLimit(t *testing.T) {
	e := newEnv(t)
	e.limits(100, 10)
	u := e.user()
	e.fill(u.ID, "x", 12, testNow)
	e.now = testNow.Add(time.Second)
	e.putNew(u.ID, batch("x1", "x2"), []string{"x1", "x2"}, nil)
	e.late(u.ID, batch("new"), 24*time.Hour-time.Second)
}

// Another upload commits one of the ids while a batch that does not all fit waits for it: that id is reported
// first, and the next round says which did not fit.
func TestStorageLimitIdCommittedMeanwhile(t *testing.T) {
	e := newEnv(t)
	e.limits(10, unlimited)
	u := e.user()
	e.fill(u.ID, "old", 8, testNow)
	other := batch("b")
	other[0].SessionID = "other"
	var existing []string
	blocked, err := e.behind(
		func(tx *pgstore.Store) error { _, err := tx.PutNew(e.ctx, u.ID, e.now, other); return err },
		func() (err error) { existing, err = e.s.PutNew(e.ctx, u.ID, e.now, batch("c", "b", "a")); return err })
	want(t, err, nil)
	if !blocked || !slices.Equal(existing, []string{"b"}) {
		t.Fatalf("blocked = %v, existing = %v", blocked, existing)
	}
	e.full(u.ID, batch("c", "a"), "a")
	e.holds(u.ID, 10)
}

// The limits are approximate when several uploads arrive at once.
func TestLimitsDuringAnotherUpload(t *testing.T) {
	e := newEnv(t)
	for _, limits := range [][2]int64{{10, unlimited}, {unlimited, 10}} {
		e.limits(limits[0], limits[1])
		u := e.user()
		e.fill(u.ID, "x", 8, testNow)
		txErr := e.App.InTx(e.ctx, func(q db.Querier) error {
			first := pgstore.New(inTx{q}, pgstore.WithClock(func() time.Time { return testNow }), pgstore.WithResultLimits(limits[0], limits[1]))
			if ids, err := first.PutNew(e.ctx, u.ID, testNow, batch("a", "b")); ids != nil || err != nil {
				return fmt.Errorf("%v, %w", ids, err)
			}
			e.putNew(u.ID, batch("c", "d"), nil, nil)
			return nil
		})
		want(t, txErr, nil)
		e.holds(u.ID, 12)
		if _, err := e.s.PutNew(e.ctx, u.ID, testNow, batch("e")); err == nil {
			t.Fatal("still accepted")
		}
	}
}

// Many uploads of one account at once, near each limit: the limits are approximate, every answer is true, and
// the next upload is refused.
func TestRaceUploadsAtALimit(t *testing.T) {
	e := newEnv(t)
	e.warm()
	const callers, limit = 8, 100
	for round := range 10 {
		for _, limits := range [][2]int64{{limit, unlimited}, {unlimited, limit}} {
			e.limits(limits[0], limits[1])
			u := e.user()
			e.fill(u.ID, "x", 70, testNow)
			var sent, refused [callers][]string
			for _, err := range race(callers, func(c int) error {
				for i := range 50 {
					sent[c] = append(sent[c], fmt.Sprintf("c%d-%d", c, i))
				}
				_, err := e.s.PutNew(context.WithoutCancel(e.ctx), u.ID, testNow, batch(sent[c]...))
				if full, ok := errors.AsType[*pgstore.FullError](err); ok {
					refused[c], err = full.IDs, nil
				} else if _, ok := errors.AsType[*pgstore.DailyLimitError](err); ok {
					refused[c], err = sent[c], nil
				}
				return err
			}) {
				want(t, err, nil)
			}
			all := e.stored(u.ID)
			for c := range callers {
				for _, id := range sent[c] {
					if (all[id] == "") != slices.Contains(refused[c], id) {
						t.Fatalf("round %d: the answer for %s is not true", round, id)
					}
				}
			}
			if len(all) > limit+50*(callers-1) {
				t.Fatalf("round %d: %d stored", round, len(all))
			}
			if limits[0] == limit && len(all) < limit {
				t.Fatalf("round %d: only %d stored", round, len(all))
			}
			if len(all) >= limit {
				if _, err := e.s.PutNew(e.ctx, u.ID, testNow, batch("more")); err == nil {
					t.Fatalf("round %d: accepted with %d stored", round, len(all))
				}
			}
		}
	}
}

// Whoever came back after the list was made is kept.
func TestInactiveUserComesBackAfterTheList(t *testing.T) {
	e := newEnv(t)
	u := e.user()
	e.now = testNow.Add(48 * time.Hour)
	ids, err := e.s.ListInactive(e.ctx, e.now, 10)
	want(t, err, nil)
	if !slices.Equal(ids, []string{u.ID}) {
		t.Fatalf("%d listed", len(ids))
	}
	want(t, e.s.TouchLastSeen(e.ctx, u), nil)
	if deleted, err := e.s.DeleteInactive(e.ctx, u.ID, e.now, e.now, 1000); deleted || err != nil || e.held(u.ID).users != 1 {
		t.Fatalf("deleted = %v, %v", deleted, err)
	}
}
