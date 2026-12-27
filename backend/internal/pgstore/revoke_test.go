// A revoked family: its id stays taken until it expires.
package pgstore_test

import (
	"testing"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
)

// wantRevoked repeats the create of f and then every other call: f is refused, then missing.
func (e *env) wantRevoked(u pgstore.User, f pgstore.Family, expiry time.Time) {
	e.t.Helper()
	row := func() string {
		rows := e.sql(`SELECT CAST(f AS text) FROM trainer.families AS f WHERE id = CAST(:f AS text)`, db.Args{"f": f.ID})
		if len(rows) != 1 {
			e.t.Fatalf("%d rows for the family, want 1", len(rows))
		}
		s, _ := rows[0].Text(0)
		return s
	}
	before := row()
	got, err := e.s.CreateFamily(e.ctx, u.ID, f.ID, expiry)
	want(e.t, err, pgstore.ErrConditionLost)
	if got != (pgstore.Family{}) || row() != before {
		e.t.Fatal("the repeated create returned or changed something")
	}
	read, err := e.s.GetFamily(e.ctx, u.ID, f.ID)
	want(e.t, err, pgstore.ErrNotFound)
	if read != (pgstore.Family{}) {
		e.t.Fatalf("a family came with the error: %+v", read)
	}
	for _, generation := range []int64{1, 2} {
		want(e.t, e.s.AdvanceFamily(e.ctx, u.ID, f.ID, generation, expiry), pgstore.ErrNotFound)
		want(e.t, e.s.MarkFamilyUsed(e.ctx, u.ID, f.ID, generation), pgstore.ErrNotFound)
	}
	want(e.t, e.s.RevokeFamily(e.ctx, u.ID, f.ID), pgstore.ErrNotFound)
	if row() != before {
		e.t.Fatal("a refused call changed the row")
	}
}

func TestRevokedFamilyIsNotCreatedAgain(t *testing.T) {
	e := newEnv(t)
	for name, use := range map[string]func(pgstore.User, pgstore.Family){
		"new": func(pgstore.User, pgstore.Family) {},
		"used": func(u pgstore.User, f pgstore.Family) {
			want(e.t, e.s.MarkFamilyUsed(e.ctx, u.ID, f.ID, 1), nil)
		},
		"advanced and used": func(u pgstore.User, f pgstore.Family) {
			want(e.t, e.s.AdvanceFamily(e.ctx, u.ID, f.ID, 1, f.ExpiresAt.Add(time.Hour)), nil)
			want(e.t, e.s.MarkFamilyUsed(e.ctx, u.ID, f.ID, 2), nil)
		},
	} {
		t.Run(name, func(t *testing.T) {
			e.t = t
			u := e.user()
			f := e.family(u)
			use(u, f)
			want(t, e.s.RevokeFamily(e.ctx, u.ID, f.ID), nil)
			e.wantRevoked(u, f, f.ExpiresAt)
		})
	}
}

// The repeat starts while the revocation is uncommitted.
func TestRepeatedCreateBehindRevoke(t *testing.T) {
	e := newEnv(t)
	x := e.subject()
	blocked, err := e.behind(
		func(tx *pgstore.Store) error { return tx.RevokeFamily(e.ctx, x.u.ID, x.f.ID) },
		func() error { _, err := e.s.CreateFamily(e.ctx, x.u.ID, x.f.ID, x.f.ExpiresAt); return err })
	want(t, err, pgstore.ErrConditionLost)
	if !blocked {
		t.Error("the create did not wait for the revocation")
	}
	e.wantRevoked(x.u, x.f, x.f.ExpiresAt)
}

func TestRaceRevokeAgainstRepeatedCreate(t *testing.T) {
	e := newEnv(t)
	e.warm()
	u := e.user()
	refused := 0
	for round := range 100 {
		f := e.family(u)
		errs := race(4, func(i int) error {
			if i == round%4 {
				return e.s.RevokeFamily(e.ctx, u.ID, f.ID)
			}
			_, err := e.s.CreateFamily(e.ctx, u.ID, f.ID, f.ExpiresAt)
			return err
		})
		want(t, errs[round%4], nil)
		for i, err := range errs {
			if i != round%4 && err != nil {
				want(t, err, pgstore.ErrConditionLost)
				refused++
			}
		}
		_, err := e.s.GetFamily(e.ctx, u.ID, f.ID)
		want(t, err, pgstore.ErrNotFound)
		want(t, e.s.AdvanceFamily(e.ctx, u.ID, f.ID, 1, f.ExpiresAt), pgstore.ErrNotFound)
	}
	t.Logf("%d of 300 repeats came after the revocation", refused)
}

// A lost reply to a revocation: the repeat reports ErrNotFound, and the family stays revoked.
func TestRevokeReplyLost(t *testing.T) {
	e := newEnv(t)
	clock := func() time.Time { return e.now }
	x := e.subject()
	lossy := &twice{DB: e.App}
	want(t, e.storeAt(lossy, clock).RevokeFamily(e.ctx, x.u.ID, x.f.ID), pgstore.ErrNotFound)
	if lossy.sent != 2 {
		t.Fatalf("%d statements", lossy.sent)
	}
	e.wantRevoked(x.u, x.f, x.f.ExpiresAt)

	y := e.subject()
	want(t, e.storeAt(busyAfter{e.App}, clock).RevokeFamily(e.ctx, y.u.ID, y.f.ID), pgstore.ErrBusy)
	want(t, e.s.RevokeFamily(e.ctx, y.u.ID, y.f.ID), pgstore.ErrNotFound)
	e.wantRevoked(y.u, y.f, y.f.ExpiresAt)
}

func TestRevokedRowLastsUntilExpiry(t *testing.T) {
	e := newEnv(t)
	u := e.user()
	expiry := e.now.Add(time.Hour)
	id := newID()
	sent := e.capture(func(s *pgstore.Store) error { _, err := s.CreateFamily(e.ctx, u.ID, id, expiry); return err })
	f, err := e.s.CreateFamily(e.ctx, u.ID, id, expiry)
	want(t, err, nil)
	want(t, e.s.RevokeFamily(e.ctx, u.ID, id), nil)
	clean := func(at time.Time, removed, left int64) {
		t.Helper()
		e.now = at
		got, err := e.s.DeleteExpired(e.ctx, 1000)
		want(t, err, nil)
		if got != (pgstore.Expired{Families: removed}) || e.held(u.ID).families != left {
			t.Fatalf("at %v: removed %+v, %d left", at, got, e.held(u.ID).families)
		}
	}
	clean(expiry.Add(-time.Second), 0, 1)
	e.wantRevoked(u, f, expiry)
	clean(expiry, 1, 0)

	// The first request delivered again, once the row is gone, makes nothing that can be used.
	_, _ = e.storeAt(replay{e.App, sent}, func() time.Time { return testNow }).CreateFamily(e.ctx, u.ID, id, expiry)
	_, err = e.s.GetFamily(e.ctx, u.ID, id)
	want(t, err, pgstore.ErrNotFound)
	want(t, e.s.AdvanceFamily(e.ctx, u.ID, id, 1, expiry.Add(time.Hour)), pgstore.ErrNotFound)
	want(t, e.s.MarkFamilyUsed(e.ctx, u.ID, id, 1), pgstore.ErrNotFound)
}

// An earlier expiry given to AdvanceFamily does not let a revoked id become free sooner.
func TestAdvanceNeverShortensExpiry(t *testing.T) {
	e := newEnv(t)
	x := e.subject()
	want(t, e.s.AdvanceFamily(e.ctx, x.u.ID, x.f.ID, 1, x.f.ExpiresAt.Add(-30*time.Minute)), nil)
	got, err := e.s.GetFamily(e.ctx, x.u.ID, x.f.ID)
	want(t, err, nil)
	if !got.ExpiresAt.Equal(x.f.ExpiresAt) {
		t.Fatalf("expires %v, want %v", got.ExpiresAt, x.f.ExpiresAt)
	}
	want(t, e.s.RevokeFamily(e.ctx, x.u.ID, x.f.ID), nil)
	e.now = x.f.ExpiresAt.Add(-time.Second)
	_, err = e.s.DeleteExpired(e.ctx, 1000)
	want(t, err, nil)
	e.wantRevoked(x.u, x.f, x.f.ExpiresAt)
}

func TestDeleteUserRemovesRevokedFamilies(t *testing.T) {
	e := newEnv(t)
	x := e.subject()
	want(t, e.s.RevokeFamily(e.ctx, x.u.ID, x.f.ID), nil)
	if h := e.held(x.u.ID); h != (held{users: 1, families: 1}) {
		t.Fatalf("after revoke: %+v", h)
	}
	want(t, e.s.DeleteUser(e.ctx, x.u.ID), nil)
	if h := e.held(x.u.ID); h != gone {
		t.Fatalf("left: %+v", h)
	}
}
