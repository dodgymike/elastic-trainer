package deletion

import (
	"context"
	"errors"
	"sync"
	"testing"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/pgtest"
)

// inTx runs statements in a transaction that is already open.
type inTx struct{ db.Querier }

func (inTx) InTx(context.Context, func(db.Querier) error) error { return errors.New("nested") }

// behind runs first in a transaction and, before it commits, starts second. It waits until second either
// finishes or is blocked by a lock, then commits. It reports whether second blocked.
func behind(t *testing.T, e *pgtest.Env, first func(tx db.DB) error, second func(ctx context.Context) error) (blocked bool, err error) {
	t.Helper()
	ctx, cancel := context.WithTimeout(t.Context(), 30*time.Second)
	defer cancel()
	done := make(chan error, 1)
	must(t, e.App.InTx(ctx, func(q db.Querier) error {
		if err := first(inTx{q}); err != nil {
			return err
		}
		go func() { done <- second(ctx) }()
		for {
			select {
			case err = <-done:
				return nil
			default:
			}
			rows, qerr := e.Admin.Query(ctx, `SELECT CAST(count(*) AS bigint) FROM pg_catalog.pg_stat_activity
				WHERE datname = current_database() AND wait_event_type = 'Lock'`, nil)
			if qerr != nil {
				return qerr
			}
			if n, _ := rows[0].Int(0); n > 0 {
				blocked = true
				return nil
			}
		}
	}))
	if blocked {
		err = <-done
	}
	return blocked, err
}

// held counts a user's rows.
type held struct{ users, families, results, records, programmes int64 }

func holds(t *testing.T, e *pgtest.Env, id string) held {
	t.Helper()
	args := db.Args{"u": id}
	return held{
		count(t, e, "trainer.users WHERE id = CAST(:u AS text)", args),
		count(t, e, "trainer.families WHERE user_id = CAST(:u AS text)", args),
		count(t, e, "trainer.results WHERE user_id = CAST(:u AS text)", args),
		count(t, e, "trainer.deletion_records WHERE user_id = CAST(:u AS text)", args),
		count(t, e, "trainer.progress_programmes WHERE user_id = CAST(:u AS text)", args),
	}
}

// returning is an inactive user with a session and a result, who now does something.
type returning struct {
	u      pgstore.User
	key    string
	family string
}

func comeback(t *testing.T, e *pgtest.Env) returning {
	t.Helper()
	key := e.GoogleKey()
	u := signIn(t, e, longGone, key)
	f := family(t, e, u.ID, longGone, 5*365*24*time.Hour)
	result(t, e, u.ID, longGone, "r1")
	return returning{u, key, f}
}

var actions = map[string]func(context.Context, *pgstore.Store, returning) error{
	"sign in": func(ctx context.Context, s *pgstore.Store, r returning) error {
		_, err := s.FindOrCreateUser(ctx, r.key)
		return err
	},
	"touch": func(ctx context.Context, s *pgstore.Store, r returning) error { return s.TouchLastSeen(ctx, r.u) },
	"refresh": func(ctx context.Context, s *pgstore.Store, r returning) error {
		return s.AdvanceFamily(ctx, r.u.ID, r.family, 1, now.Add(time.Hour))
	},
	"mark a day": func(ctx context.Context, s *pgstore.Store, r returning) error {
		_, err := s.ApplyDayChanges(ctx, r.u.ID, "p", []pgstore.DayChange{{Day: 1, Done: true, ChangedAtEpochMs: 1}})
		return err
	},
	"clear": func(ctx context.Context, s *pgstore.Store, r returning) error {
		return s.ClearProgress(ctx, r.u.ID, "p", 1)
	},
	"upload": func(ctx context.Context, s *pgstore.Store, r returning) error {
		_, err := s.PutNew(ctx, r.u.ID, now, []pgstore.Result{{ResultID: "r2", SessionID: "s", ProgrammeID: "p", Activity: "training"}})
		return err
	},
}

// The action holds its locks when the sweep runs.
func TestSweepWhileAUserComesBack(t *testing.T) {
	parallel(t)
	for name, act := range actions {
		t.Run(name, func(t *testing.T) {
			g := newRig(t)
			r := comeback(t, g.e)
			var report Report
			blocked, err := behind(t, g.e,
				func(tx db.DB) error { return act(t.Context(), storeAt(tx, now), r) },
				func(ctx context.Context) (err error) { report, err = g.run(ctx); return err })
			must(t, err)
			got := holds(t, g.e, r.u.ID)
			switch name {
			case "sign in", "touch": // seen today: kept whole
				if blocked || report.Inactive != 0 || got != (held{1, 1, 1, 0, 0}) {
					t.Errorf("blocked %v, %+v, %+v", blocked, report, got)
				}
			case "upload": // in use: skipped until the next run
				if blocked || report.Inactive != 0 || got != (held{1, 1, 2, 0, 0}) {
					t.Errorf("blocked %v, %+v, %+v", blocked, report, got)
				}
			case "mark a day", "clear": // the same
				if blocked || report.Inactive != 0 || got != (held{1, 1, 1, 0, 1}) {
					t.Errorf("blocked %v, %+v, %+v", blocked, report, got)
				}
			case "refresh": // not seen: the deletion waits for it, then takes everything
				if !blocked || report.Inactive != 1 || got != (held{records: 1}) {
					t.Errorf("blocked %v, %+v, %+v", blocked, report, got)
				}
			}
		})
	}
}

// The sweep has deleted but not yet committed when the action arrives.
func TestActionWhileASweepDeletes(t *testing.T) {
	parallel(t)
	for name, act := range actions {
		t.Run(name, func(t *testing.T) {
			g := newRig(t)
			r := comeback(t, g.e)
			blocked, err := behind(t, g.e,
				func(tx db.DB) error {
					c := g.c
					c.Store = storeAt(tx, now)
					_, err := NewSweeper(c).Run(t.Context())
					return err
				},
				func(ctx context.Context) error { return act(ctx, storeAt(g.e.App, now), r) })
			// pgstore's second look in touch and refresh still sees the row as it was when the statement began,
			// so they answer "done" and "moved on" rather than "not found"; neither writes anything.
			want := map[string]error{"sign in": nil, "touch": nil, "refresh": pgstore.ErrConditionLost,
				"upload": pgstore.ErrUserNotActive, "mark a day": pgstore.ErrUserNotActive, "clear": pgstore.ErrUserNotActive}[name]
			if !blocked || !errors.Is(err, want) {
				t.Errorf("blocked %v, %v", blocked, err)
			}
			if got := holds(t, g.e, r.u.ID); got != (held{records: 1}) {
				t.Errorf("%+v", got)
			}
			// A sign-in makes a new account, with nothing of the old one.
			users := count(t, g.e, "trainer.users", nil)
			if want := int64(0); name != "sign in" && users != want || name == "sign in" && users != 1 {
				t.Error(users, "users")
			}
		})
	}
}

// Real concurrency, whatever the order turns out to be.
func TestSweepAmidManyReturningUsers(t *testing.T) {
	parallel(t)
	g := newRig(t)
	var all []returning
	for range 12 {
		all = append(all, comeback(t, g.e))
	}
	var wg sync.WaitGroup
	wg.Go(func() {
		if _, err := g.run(t.Context()); err != nil {
			t.Error(err)
		}
	})
	names := []string{"sign in", "touch", "refresh", "upload"}
	for i, r := range all {
		wg.Go(func() {
			err := actions[names[i%4]](t.Context(), storeAt(g.e.App, now), r)
			// What an action on an account being deleted may answer; see TestActionWhileASweepDeletes.
			if err != nil && !errors.Is(err, pgstore.ErrNotFound) && !errors.Is(err, pgstore.ErrUserNotActive) &&
				!errors.Is(err, pgstore.ErrConditionLost) {
				t.Error(err)
			}
		})
	}
	wg.Wait()
	for i, r := range all {
		got := holds(t, g.e, r.u.ID)
		whole := got.users == 1 && got.families == 1 && got.results >= 1 && got.records == 0
		if !whole && got != (held{records: 1}) {
			t.Errorf("%s: half deleted: %+v", names[i%4], got)
		}
	}
}

func TestTwoSweepsAtOnce(t *testing.T) {
	parallel(t)
	g := newRig(t)
	inactive(t, g.e, 40)
	u := userSeen(t, g.e, now)
	expire(t, g.e, "families", u.ID, 40)
	var reports [2]Report
	var wg sync.WaitGroup
	for i := range reports {
		wg.Go(func() {
			c := g.c
			c.ExpiredBatch = 3
			var err error
			if reports[i], err = NewSweeper(c).Run(t.Context()); err != nil {
				t.Error(err)
			}
		})
	}
	wg.Wait()
	// A run may stop early when the other holds the rows; the next one takes what is left.
	last, err := g.run(t.Context())
	must(t, err)
	deleted := reports[0].Inactive + reports[1].Inactive + last.Inactive
	expired := reports[0].Expired.Families + reports[1].Expired.Families + last.Expired.Families
	if deleted != 40 || expired != 40 {
		t.Errorf("%d users and %d families counted, of 40 each", deleted, expired)
	}
	if count(t, g.e, "trainer.users", nil) != 1 || count(t, g.e, "trainer.families", nil) != 1 ||
		count(t, g.e, "trainer.deletion_records", nil) != 40 {
		t.Error("rows left over")
	}
}
