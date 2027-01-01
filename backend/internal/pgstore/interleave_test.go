// The orders a race may or may not hit, made certain: one side is held uncommitted while the other runs.
package pgstore_test

import (
	"errors"
	"testing"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
)

type subject struct {
	key string
	u   pgstore.User
	f   pgstore.Family
}

func (e *env) subject() *subject {
	e.t.Helper()
	s := &subject{key: e.GoogleKey()}
	s.u = e.signIn(s.key)
	s.f = e.family(s.u)
	return s
}

var userWrites = []struct {
	name    string
	refusal error // after the deletion
	blocks  bool  // behind the deletion: it takes the user's row, or a row the cascade removes
	during  error // behind the deletion
	run     func(*env, *pgstore.Store, *subject) error
}{
	{"PutNew", pgstore.ErrUserNotActive, true, pgstore.ErrUserNotActive, func(e *env, s *pgstore.Store, x *subject) error {
		_, err := s.PutNew(e.ctx, x.u.ID, e.now, batch("a"))
		return err
	}},
	{"ApplyDayChanges", pgstore.ErrUserNotActive, true, pgstore.ErrUserNotActive, func(e *env, s *pgstore.Store, x *subject) error {
		_, err := s.ApplyDayChanges(e.ctx, x.u.ID, "p", days(1, 2))
		return err
	}},
	{"ClearProgress", pgstore.ErrUserNotActive, true, pgstore.ErrUserNotActive, func(e *env, s *pgstore.Store, x *subject) error {
		return s.ClearProgress(e.ctx, x.u.ID, "p", 1)
	}},
	{"CreateFamily", pgstore.ErrNotFound, true, pgstore.ErrNotFound, func(e *env, s *pgstore.Store, x *subject) error {
		_, err := s.CreateFamily(e.ctx, x.u.ID, newID(), e.now.Add(time.Hour))
		return err
	}},
	{"IncrementRate", pgstore.ErrNotFound, true, pgstore.ErrNotFound, func(e *env, s *pgstore.Store, x *subject) error {
		_, err := s.IncrementRate(e.ctx, x.u.ID)
		return err
	}},
	// These find the family in their snapshot, so report that it moved on; the next call is ErrNotFound.
	{"AdvanceFamily", pgstore.ErrNotFound, true, pgstore.ErrConditionLost, func(e *env, s *pgstore.Store, x *subject) error {
		return s.AdvanceFamily(e.ctx, x.u.ID, x.f.ID, 1, x.f.ExpiresAt)
	}},
	{"MarkFamilyUsed", pgstore.ErrNotFound, true, pgstore.ErrConditionLost, func(e *env, s *pgstore.Store, x *subject) error {
		return s.MarkFamilyUsed(e.ctx, x.u.ID, x.f.ID, 1)
	}},
	{"RevokeFamily", pgstore.ErrNotFound, true, pgstore.ErrNotFound, func(e *env, s *pgstore.Store, x *subject) error {
		return s.RevokeFamily(e.ctx, x.u.ID, x.f.ID)
	}},
}

// The write starts while the deletion is uncommitted.
func TestWriteBehindDeletion(t *testing.T) {
	e := newEnv(t)
	for _, w := range userWrites {
		t.Run(w.name, func(t *testing.T) {
			e.t = t
			x := e.subject()
			blocked, err := e.behind(
				func(tx *pgstore.Store) error { return tx.DeleteUser(e.ctx, x.u.ID) },
				func() error { return w.run(e, e.s, x) })
			want(t, err, w.during)
			want(t, w.run(e, e.s, x), w.refusal)
			if blocked != w.blocks {
				t.Errorf("blocked = %v", blocked)
			}
			if h := e.held(x.u.ID); h != gone {
				t.Fatalf("left: %+v", h)
			}
		})
	}
}

// The deletion starts while the write is uncommitted: it waits, then removes what was written.
func TestDeletionBehindWrite(t *testing.T) {
	e := newEnv(t)
	for _, w := range userWrites {
		t.Run(w.name, func(t *testing.T) {
			e.t = t
			x := e.subject()
			blocked, err := e.behind(
				func(tx *pgstore.Store) error { return w.run(e, tx, x) },
				func() error { return e.s.DeleteUser(e.ctx, x.u.ID) })
			want(t, err, nil)
			if !blocked {
				t.Error("the deletion did not wait for the write")
			}
			if h := e.held(x.u.ID); h != gone {
				t.Fatalf("left: %+v", h)
			}
		})
	}
}

func TestSignInBehindDeletion(t *testing.T) {
	for name, remove := range map[string]func(*env, *pgstore.Store, *subject) error{
		"DeleteUser": func(e *env, s *pgstore.Store, x *subject) error { return s.DeleteUser(e.ctx, x.u.ID) },
		"DeleteInactive": func(e *env, s *pgstore.Store, x *subject) error {
			deleted, err := s.DeleteInactive(e.ctx, x.u.ID, e.now, e.now, 1000)
			if err == nil && !deleted {
				err = errors.New("did not delete")
			}
			return err
		},
	} {
		t.Run(name, func(t *testing.T) {
			e := newEnv(t)
			x := e.subject()
			e.now = e.now.Add(48 * time.Hour)
			var fresh pgstore.User
			blocked, err := e.behind(
				func(tx *pgstore.Store) error { return remove(e, tx, x) },
				func() (err error) { fresh, err = e.s.FindOrCreateUser(e.ctx, x.key); return err })
			want(t, err, nil)
			if !blocked || fresh.ID == x.u.ID {
				t.Fatalf("blocked = %v, same id = %v", blocked, fresh.ID == x.u.ID)
			}
			if e.held(x.u.ID) != gone || e.held(fresh.ID) != (held{users: 1}) {
				t.Fatalf("old %+v, new %+v", e.held(x.u.ID), e.held(fresh.ID))
			}
		})
	}
}

// DeleteInactive does not wait for a user in the middle of a request; it leaves them for the next run.
func TestDeleteInactiveSkipsBusyUsers(t *testing.T) {
	e := newEnv(t)
	for _, c := range []struct {
		name    string
		request func(*pgstore.Store, *subject) error
		later   int64 // what the next run deletes
	}{
		{"signing in", func(s *pgstore.Store, x *subject) error { _, err := s.FindOrCreateUser(e.ctx, x.key); return err }, 0},
		{"uploading", func(s *pgstore.Store, x *subject) error {
			_, err := s.PutNew(e.ctx, x.u.ID, e.now, batch("a"))
			return err
		}, 1},
		{"marking days", func(s *pgstore.Store, x *subject) error {
			_, err := s.ApplyDayChanges(e.ctx, x.u.ID, "p", days(1))
			return err
		}, 1},
		{"revoking", func(s *pgstore.Store, x *subject) error { return s.RevokeFamily(e.ctx, x.u.ID, x.f.ID) }, 1},
	} {
		t.Run(c.name, func(t *testing.T) {
			e.t, e.now = t, testNow
			x := e.subject()
			e.now = e.now.Add(48 * time.Hour)
			var n int64
			blocked, err := e.behind(
				func(tx *pgstore.Store) error { return c.request(tx, x) },
				func() (err error) { n, err = deleteInactive(e.ctx, e.s, e.now, 10); return err })
			want(t, err, nil)
			if blocked || n != 0 {
				t.Fatalf("blocked = %v, deleted %d", blocked, n)
			}
			n, err = deleteInactive(e.ctx, e.s, e.now, 10)
			want(t, err, nil)
			if n != c.later {
				t.Fatalf("the next run deleted %d, want %d", n, c.later)
			}
		})
	}
}

// A second clean-up does not wait for the rows the first has taken, only for the day's count.
func TestCleanUpsDoNotWaitForEachOther(t *testing.T) {
	e := newEnv(t)
	e.subject()
	leaver := e.subject()
	_, err := e.s.IncrementRate(e.ctx, e.subject().u.ID)
	want(t, err, nil)
	want(t, e.s.DeleteUser(e.ctx, leaver.u.ID), nil)
	want(t, e.s.ConsumeNonce(e.ctx, pgstore.NonceHash{1}, e.now.Add(time.Minute)), nil)
	e.now = e.now.Add(30 * 24 * time.Hour)

	var second pgstore.Expired
	blocked, err := e.behind(
		func(tx *pgstore.Store) error {
			first, err := tx.DeleteExpired(e.ctx, 1000)
			if first != (pgstore.Expired{Families: 2, Nonces: 1, RateCounters: 1, DeletionRecords: 1}) {
				t.Errorf("first removed %+v", first)
			}
			return err
		},
		func() (err error) { second, err = e.s.DeleteExpired(e.ctx, 1000); return err })
	want(t, err, nil)
	if blocked || second != (pgstore.Expired{}) {
		t.Fatalf("blocked = %v, second removed %+v", blocked, second)
	}

	var n int64
	blocked, err = e.behind(
		func(tx *pgstore.Store) error { _, err := deleteInactive(e.ctx, tx, e.now, 1); return err },
		func() (err error) { n, err = deleteInactive(e.ctx, e.s, e.now, 10); return err })
	want(t, err, nil)
	if !blocked || n != 1 { // it skips the first one's user, and takes its turn on the day's count
		t.Fatalf("blocked = %v, second deleted %d, want the other user", blocked, n)
	}
}

// DeleteExpired leaves a family that is being refreshed rather than waiting for it.
func TestDeleteExpiredSkipsAFamilyInUse(t *testing.T) {
	e := newEnv(t)
	x := e.subject()
	late := e.fixed(x.f.ExpiresAt.Add(time.Second))
	var got pgstore.Expired
	blocked, err := e.behind(
		func(tx *pgstore.Store) error {
			return tx.AdvanceFamily(e.ctx, x.u.ID, x.f.ID, 1, x.f.ExpiresAt.Add(time.Hour))
		},
		func() (err error) { got, err = late.DeleteExpired(e.ctx, 10); return err })
	want(t, err, nil)
	if blocked || got.Families != 0 || e.held(x.u.ID).families != 1 {
		t.Fatalf("blocked = %v, removed %+v", blocked, got)
	}
}

// Another upload commits one of the ids while this one waits for it: that id is reported, the rest are
// written, and the next round of the same upload says so.
func TestPutNewIdCommittedMeanwhile(t *testing.T) {
	e := newEnv(t)
	u := e.user()
	var existing []string
	other := batch("b")
	other[0].SessionID = "other"
	blocked, err := e.behind(
		func(tx *pgstore.Store) error { _, err := tx.PutNew(e.ctx, u.ID, e.now, other); return err },
		func() (err error) { existing, err = e.s.PutNew(e.ctx, u.ID, e.now, batch("c", "b", "a")); return err })
	want(t, err, nil)
	if !blocked || len(existing) != 1 || existing[0] != "b" || len(e.stored(u.ID)) != 3 {
		t.Fatalf("blocked = %v, existing = %v, %d stored", blocked, existing, len(e.stored(u.ID)))
	}
	e.putNew(u.ID, batch("c", "a"), nil, nil)
}

// Rows go in id order, whatever order they came in. Both uploads are stopped at "m": without that order
// each would then hold what the other needs next, a deadlock.
func TestPutNewInsertsInIdOrder(t *testing.T) {
	e := newEnv(t)
	u := e.user()
	ids := []string{"a", "c", "m", "x", "z"}
	reversed := []string{"z", "x", "m", "c", "a"}
	stop := errors.New("roll back")
	got := make([][]string, 2)
	done := make(chan error, 2)
	var first error
	txErr := e.Owner.InTx(e.ctx, func(q db.Querier) error {
		if _, err := q.Query(e.ctx, `INSERT INTO trainer.results VALUES (CAST(:u AS text), 'm', 's', 'p', 0, 0, 0, false,
			jsonb_build_array(), to_timestamp(0))`, db.Args{"u": u.ID}); err != nil {
			return err
		}
		for i, order := range [][]string{ids, reversed} {
			results := batch(order...)
			for j := range results {
				results[j].SessionID = []string{"one", "two"}[i]
			}
			go func() {
				var err error
				got[i], err = e.s.PutNew(e.ctx, u.ID, e.now, results)
				done <- err
			}()
			// The first must be waiting before the second starts.
			for {
				rows, err := e.Admin.Query(e.ctx, `SELECT CAST(count(*) AS bigint) FROM pg_catalog.pg_stat_activity
					WHERE datname = current_database() AND wait_event_type = 'Lock'`, nil)
				if err != nil {
					return err
				}
				if n, _ := rows[0].Int(0); n == int64(i+1) {
					break
				}
				select {
				case first = <-done:
					return errors.New("an upload did not wait")
				default:
				}
			}
		}
		return stop
	})
	if !errors.Is(txErr, stop) {
		t.Fatalf("%v (%v)", txErr, first)
	}
	want(t, <-done, nil)
	want(t, <-done, nil)
	if len(got[0])+len(got[1]) != len(ids) || len(e.stored(u.ID)) != len(ids) {
		t.Fatalf("existing %v and %v, %d stored", got[0], got[1], len(e.stored(u.ID)))
	}
}
