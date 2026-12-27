// An account keeps its newest families.
package pgstore_test

import (
	"errors"
	"fmt"
	"sync"
	"testing"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
)

const month = 30 * 24 * time.Hour

// later makes n families, one a second, each lasting a month from then.
func (e *env) later(u pgstore.User, n int) []pgstore.Family {
	e.t.Helper()
	out := make([]pgstore.Family, n)
	for i := range out {
		e.now = e.now.Add(time.Second)
		f, err := e.s.CreateFamily(e.ctx, u.ID, newID(), e.now.Add(month))
		want(e.t, err, nil)
		out[i] = f
	}
	return out
}

// hasOnly wants exactly these families stored for the user.
func (e *env) hasOnly(u pgstore.User, families ...pgstore.Family) {
	e.t.Helper()
	have := map[string]bool{}
	for _, r := range e.sql(`SELECT CAST(id AS text) FROM trainer.families WHERE user_id = CAST(:u AS text)`, db.Args{"u": u.ID}) {
		id, _ := r.Text(0)
		have[id] = true
	}
	for i, f := range families {
		if !have[f.ID] {
			e.t.Errorf("family %d of %d is missing", i, len(families))
		}
	}
	if len(have) != len(families) {
		e.t.Fatalf("%d families, want %d", len(have), len(families))
	}
}

// missing wants every call for a family that is not there refused.
func (e *env) missing(f pgstore.Family) {
	e.t.Helper()
	_, err := e.s.GetFamily(e.ctx, f.UserID, f.ID)
	want(e.t, err, pgstore.ErrNotFound)
	want(e.t, e.s.AdvanceFamily(e.ctx, f.UserID, f.ID, 1, e.now.Add(month)), pgstore.ErrNotFound)
	want(e.t, e.s.MarkFamilyUsed(e.ctx, f.UserID, f.ID, 1), pgstore.ErrNotFound)
	want(e.t, e.s.RevokeFamily(e.ctx, f.UserID, f.ID), pgstore.ErrNotFound)
}

// again replays a captured create as it was first sent.
func (e *env) again(sent statement, f pgstore.Family) error {
	_, err := e.storeAt(replay{e.App, sent}, func() time.Time { return f.CreatedAt }).CreateFamily(e.ctx, f.UserID, f.ID, f.ExpiresAt)
	return err
}

func TestNewestFamiliesAreKept(t *testing.T) {
	e := newEnv(t)
	u, other := e.user(), e.user()
	others := e.later(other, 3)
	all := e.later(u, pgstore.MaxFamilies)
	e.hasOnly(u, all...)

	// Ended families count like the others, and how recently a family was used does not.
	want(t, e.s.RevokeFamily(e.ctx, u.ID, all[5].ID), nil)
	want(t, e.s.AdvanceFamily(e.ctx, u.ID, all[0].ID, 1, e.now.Add(2*month)), nil)
	e.sql(`UPDATE trainer.families SET expires_at = created_at + interval '1 second' WHERE id = CAST(:f AS text)`, db.Args{"f": all[6].ID})
	all = append(all, e.later(u, 1)...)
	e.hasOnly(u, all[1:]...)
	e.missing(all[0])

	// The reply to the last one was lost: the repeat succeeds and removes nothing.
	last := all[len(all)-1]
	e.now = e.now.Add(time.Minute)
	got, err := e.s.CreateFamily(e.ctx, u.ID, last.ID, last.ExpiresAt)
	want(t, err, nil)
	if got != last {
		t.Fatalf("repeat = %+v, want %+v", got, last)
	}
	e.hasOnly(u, all[1:]...)

	all = append(all, e.later(u, 7)...)
	e.hasOnly(u, all[8:]...)
	e.hasOnly(other, others...)
}

// Only an advance that happens moves the time of the last one: not its repeat, a use or a refused advance.
func TestAdvancedAt(t *testing.T) {
	e := newEnv(t)
	u := e.user()
	f := e.family(u)
	at := func(step string, expected time.Time) {
		t.Helper()
		got, err := e.s.GetFamily(e.ctx, u.ID, f.ID)
		want(t, err, nil)
		if !got.AdvancedAt.Equal(expected) {
			t.Fatalf("%s: advanced at %v, want %v", step, got.AdvancedAt, expected)
		}
	}
	at("new", testNow)
	e.now = testNow.Add(time.Minute + 900*time.Millisecond)
	moved := testNow.Add(time.Minute) // in whole seconds
	want(t, e.s.AdvanceFamily(e.ctx, u.ID, f.ID, 1, e.now.Add(month)), nil)
	at("advanced", moved)
	e.now = testNow.Add(time.Hour)
	want(t, e.s.AdvanceFamily(e.ctx, u.ID, f.ID, 1, e.now.Add(month)), pgstore.ErrConditionLost)
	at("repeated", moved)
	want(t, e.s.MarkFamilyUsed(e.ctx, u.ID, f.ID, 2), nil)
	at("used", moved)
	want(t, e.s.AdvanceFamily(e.ctx, u.ID, f.ID, 2, e.now.Add(month)), nil)
	at("advanced again", e.now)
}

// Sign-ins within one second are in order too.
func TestNewestFamiliesWithinASecond(t *testing.T) {
	e := newEnv(t)
	u := e.user()
	var all []pgstore.Family
	for range 30 {
		e.now = e.now.Add(time.Millisecond)
		all = append(all, e.family(u))
		if all[0].CreatedAt != all[len(all)-1].CreatedAt || all[0].CreatedAt != testNow {
			t.Fatalf("created at %v", all[len(all)-1].CreatedAt)
		}
	}
	e.hasOnly(u, all[10:]...)
	e.now = testNow.Add(999 * time.Millisecond) // the time is given in whole seconds, never rounded up
	f := e.family(u)
	got, err := e.s.GetFamily(e.ctx, u.ID, f.ID)
	want(t, err, nil)
	if f.CreatedAt != testNow || got != f {
		t.Fatalf("created %+v, read %+v", f, got)
	}
}

// Families of one instant are equally old, so they are kept together until MaxFamilies are newer than them.
func TestFamiliesOfOneInstant(t *testing.T) {
	e := newEnv(t)
	u := e.user()
	var all []pgstore.Family
	for range pgstore.MaxFamilies + 5 {
		all = append(all, e.family(u))
	}
	e.hasOnly(u, all...)
	newer := e.later(u, pgstore.MaxFamilies-1)
	e.hasOnly(u, append(all, newer...)...)
	newer = append(newer, e.later(u, 1)...)
	e.hasOnly(u, newer...)
}

// Many old families go a hundred at a time, oldest first; a repeated create removes no more.
func TestManyOldFamilies(t *testing.T) {
	e := newEnv(t)
	u := e.user()
	e.sql(`INSERT INTO trainer.families (user_id, id, generation, used, created_at, expires_at)
		SELECT CAST(:u AS text), lpad(to_hex(g), 32, '0'), 1, true, to_timestamp(CAST(:at AS bigint) - 1000 + g), to_timestamp(CAST(:at AS bigint) + 86400)
		FROM generate_series(1, 230) AS g`, db.Args{"u": u.ID, "at": e.now.Unix()})
	oldest := func() int64 {
		return e.n(`SELECT CAST(min(extract(epoch FROM created_at)) AS bigint) FROM trainer.families WHERE user_id = CAST(:u AS text)`, db.Args{"u": u.ID}) -
			testNow.Unix() + 1000
	}
	for _, c := range []struct{ left, oldest int64 }{{131, 101}, {32, 201}, {20, 214}, {20, 215}} {
		f := e.later(u, 1)[0]
		for range 2 {
			if left := e.held(u.ID).families; left != c.left || oldest() != c.oldest {
				t.Fatalf("%d left from number %d, want %+v", left, oldest(), c)
			}
			_, err := e.s.CreateFamily(e.ctx, u.ID, f.ID, f.ExpiresAt)
			want(t, err, nil)
		}
	}
}

// A create that is delivered again after its family was removed makes nothing, as long as the family would last.
func TestRemovedFamilyIsNotCreatedAgain(t *testing.T) {
	e := newEnv(t)
	for name, revoked := range map[string]bool{"revoked": true, "live": false} {
		t.Run(name, func(t *testing.T) {
			e.t, e.now = t, testNow
			u := e.user()
			id := newID()
			create := func(s *pgstore.Store) error {
				_, err := s.CreateFamily(e.ctx, u.ID, id, testNow.Add(month))
				return err
			}
			sent := e.capture(create)
			want(t, create(e.s), nil)
			f, err := e.s.GetFamily(e.ctx, u.ID, id)
			want(t, err, nil)
			if revoked {
				want(t, e.s.RevokeFamily(e.ctx, u.ID, id), nil)
			}
			newer := e.later(u, pgstore.MaxFamilies)
			e.hasOnly(u, newer...)
			want(t, e.again(sent, f), pgstore.ErrConditionLost)
			e.missing(f)

			// Still so once they have ended, and after more sign-ins and clean-ups, up to its expiry.
			for _, n := range newer {
				want(t, e.s.RevokeFamily(e.ctx, u.ID, n.ID), nil)
			}
			newer = append(newer, e.later(u, 5)...)
			e.now = f.ExpiresAt.Add(-time.Second)
			_, err = e.s.DeleteExpired(e.ctx, 1000)
			want(t, err, nil)
			want(t, e.again(sent, f), pgstore.ErrConditionLost)
			e.hasOnly(u, newer[5:]...)

			// After that it makes nothing that can be used.
			e.now = newer[len(newer)-1].ExpiresAt
			_, err = e.s.DeleteExpired(e.ctx, 1000)
			want(t, err, nil)
			e.hasOnly(u)
			_ = e.again(sent, f)
			_, err = e.s.GetFamily(e.ctx, u.ID, id)
			want(t, err, pgstore.ErrNotFound)
			want(t, e.s.AdvanceFamily(e.ctx, u.ID, id, 1, e.now.Add(month)), pgstore.ErrNotFound)
			want(t, e.s.MarkFamilyUsed(e.ctx, u.ID, id, 1), pgstore.ErrNotFound)
		})
	}
}

// A sign-in whose clock is behind is among the newest 20 until 20 are newer.
func TestSignInWithAnEarlierClock(t *testing.T) {
	e := newEnv(t)
	u := e.user()
	behind := e.fixed(testNow)
	newer := e.later(u, pgstore.MaxFamilies-1)
	f, err := behind.CreateFamily(e.ctx, u.ID, newID(), testNow.Add(month))
	want(t, err, nil)
	e.hasOnly(u, append(newer, f)...)
	newer = append(newer, e.later(u, 1)...)
	_, err = behind.CreateFamily(e.ctx, u.ID, newID(), testNow.Add(month))
	want(t, err, pgstore.ErrConditionLost)
	e.hasOnly(u, newer...)
}

// The repeat of a create starts while a sign-in that removes its family is uncommitted.
func TestRepeatedCreateBehindRemoval(t *testing.T) {
	e := newEnv(t)
	u := e.user()
	all := e.later(u, pgstore.MaxFamilies)
	e.now = e.now.Add(time.Second)
	first := all[0]
	blocked, err := e.behind(
		func(tx *pgstore.Store) error {
			_, err := tx.CreateFamily(e.ctx, u.ID, newID(), e.now.Add(month))
			return err
		},
		func() error { _, err := e.s.CreateFamily(e.ctx, u.ID, first.ID, first.ExpiresAt); return err })
	want(t, err, pgstore.ErrConditionLost)
	if !blocked {
		t.Error("the repeat did not wait for the removal")
	}
	e.missing(first)
	if n := e.held(u.ID).families; n != pgstore.MaxFamilies {
		t.Fatalf("%d families", n)
	}
}

// A sign-in does not wait for a family that is in use, and the next one removes it.
func TestSignInSkipsAFamilyInUse(t *testing.T) {
	for name, use := range map[string]func(*env, *pgstore.Store, pgstore.Family) error{
		"refresh": func(e *env, s *pgstore.Store, f pgstore.Family) error {
			return s.AdvanceFamily(e.ctx, f.UserID, f.ID, 1, f.ExpiresAt)
		},
		"revoke": func(e *env, s *pgstore.Store, f pgstore.Family) error { return s.RevokeFamily(e.ctx, f.UserID, f.ID) },
		"mark": func(e *env, s *pgstore.Store, f pgstore.Family) error {
			return s.MarkFamilyUsed(e.ctx, f.UserID, f.ID, 1)
		},
		"another sign-in": func(e *env, s *pgstore.Store, f pgstore.Family) error {
			_, err := s.CreateFamily(e.ctx, f.UserID, newID(), e.now.Add(month))
			return err
		},
	} {
		t.Run(name, func(t *testing.T) {
			e := newEnv(t)
			u := e.user()
			all := e.later(u, pgstore.MaxFamilies)
			e.now = e.now.Add(time.Second)
			blocked, err := e.behind(
				func(tx *pgstore.Store) error { return use(e, tx, all[0]) },
				func() error { _, err := e.s.CreateFamily(e.ctx, u.ID, newID(), e.now.Add(month)); return err })
			want(t, err, nil)
			if n := e.held(u.ID).families; blocked || n != pgstore.MaxFamilies+1 {
				t.Fatalf("blocked = %v, %d families", blocked, n)
			}
			e.later(u, 1)
			if n := e.held(u.ID).families; n != pgstore.MaxFamilies {
				t.Fatalf("%d families after the next sign-in", n)
			}
			e.missing(all[0])
		})
	}
}

// Sign-ins at once with everything else that touches the account's families: no deadlock, only documented
// answers, and the next sign-in leaves the newest 20. In half of the rounds the account is deleted too.
func TestRaceSignInsAtTheFamilyLimit(t *testing.T) {
	e := newEnv(t)
	e.warm()
	most := int64(0)
	for round := range 40 {
		e.now = testNow
		u := e.user()
		all := e.later(u, pgstore.MaxFamilies)
		e.sql(`UPDATE trainer.families SET expires_at = to_timestamp(CAST(:at AS bigint)) WHERE id = CAST(:f AS text)`,
			db.Args{"f": all[3].ID, "at": e.now.Unix()})
		var mu sync.Mutex
		signedIn := []string{}
		ops := []func() error{
			func() error { return e.s.AdvanceFamily(e.ctx, u.ID, all[0].ID, 1, all[0].ExpiresAt) },
			func() error { return e.s.RevokeFamily(e.ctx, u.ID, all[1].ID) },
			func() error { return e.s.MarkFamilyUsed(e.ctx, u.ID, all[2].ID, 1) },
			func() error { _, err := e.s.DeleteExpired(e.ctx, 1000); return err },
			func() error { _, err := e.s.PutNew(e.ctx, u.ID, e.now, batch(fmt.Sprint("r", round))); return err },
			func() error { _, err := e.s.DeleteInactive(e.ctx, u.ID, e.now, e.now, 1000); return err },
			func() error { _, err := e.s.CreateFamily(e.ctx, u.ID, all[4].ID, all[4].ExpiresAt); return err },
			func() error {
				if round%2 == 0 {
					return nil
				}
				return e.s.DeleteUser(e.ctx, u.ID)
			},
		}
		const signIns = 8
		for i := range signIns {
			ops = append(ops, func() error {
				at, id := e.now.Add(time.Duration(i+1)*time.Millisecond), newID()
				_, err := e.fixed(at).CreateFamily(e.ctx, u.ID, id, at.Add(month))
				if err == nil {
					mu.Lock()
					signedIn = append(signedIn, id)
					mu.Unlock()
				}
				return err
			})
		}
		for i, err := range race(len(ops), func(i int) error { return ops[(i+round)%len(ops)]() }) {
			if err == nil || errors.Is(err, pgstore.ErrNotFound) || errors.Is(err, pgstore.ErrConditionLost) || errors.Is(err, pgstore.ErrUserNotActive) {
				continue
			}
			t.Fatalf("round %d, call %d: %v", round, (i+round)%len(ops), err)
		}
		if round%2 == 1 {
			if h := e.held(u.ID); h != gone {
				t.Fatalf("round %d: left after deletion: %+v", round, h)
			}
			continue
		}
		if len(signedIn) != signIns {
			t.Fatalf("round %d: %d sign-ins", round, len(signedIn))
		}
		most = max(most, e.held(u.ID).families)
		last := e.later(u, 1)[0]
		if n := e.held(u.ID).families; n != pgstore.MaxFamilies {
			t.Fatalf("round %d: %d families after the next sign-in", round, n)
		}
		for _, id := range append(signedIn, last.ID) {
			_, err := e.s.GetFamily(e.ctx, u.ID, id)
			want(t, err, nil)
		}
	}
	t.Logf("at most %d families before the next sign-in", most)
}
