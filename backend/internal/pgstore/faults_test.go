package pgstore_test

import (
	"context"
	"errors"
	"fmt"
	"strings"
	"testing"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/pgtest"
)

type operation struct {
	name string
	run  func(context.Context, *pgstore.Store) error
}

var (
	markerUser   = strings.Repeat("ab", 16)
	markerFamily = strings.Repeat("cd", 16)
	markerKey    = "1." + strings.Repeat("A", 43)
	hourAhead    = testNow.Add(time.Hour)
)

// writeOps is every operation that writes. allOps adds the reads.
var writeOps = []operation{
	{"FindOrCreateUser", func(c context.Context, s *pgstore.Store) error {
		u, err := s.FindOrCreateUser(c, markerKey)
		return zeroOnError(u, err)
	}},
	{"TouchLastSeen", func(c context.Context, s *pgstore.Store) error {
		return s.TouchLastSeen(c, pgstore.User{ID: markerUser})
	}},
	{"CreateFamily", func(c context.Context, s *pgstore.Store) error {
		f, err := s.CreateFamily(c, markerUser, markerFamily, hourAhead)
		return zeroOnError(f, err)
	}},
	{"AdvanceFamily", func(c context.Context, s *pgstore.Store) error {
		return s.AdvanceFamily(c, markerUser, markerFamily, 1, hourAhead)
	}},
	{"MarkFamilyUsed", func(c context.Context, s *pgstore.Store) error {
		return s.MarkFamilyUsed(c, markerUser, markerFamily, 1)
	}},
	{"RevokeFamily", func(c context.Context, s *pgstore.Store) error { return s.RevokeFamily(c, markerUser, markerFamily) }},
	{"ConsumeNonce", func(c context.Context, s *pgstore.Store) error {
		return s.ConsumeNonce(c, pgstore.NonceHash{7}, hourAhead)
	}},
	{"IncrementRate", func(c context.Context, s *pgstore.Store) error {
		n, err := s.IncrementRate(c, markerUser)
		return zeroOnError(n, err)
	}},
	{"PutNew", func(c context.Context, s *pgstore.Store) error {
		existing, err := s.PutNew(c, markerUser, testNow, batch("MARKERresult"))
		if err != nil && existing != nil {
			return errors.New("ids returned with an error")
		}
		return err
	}},
	{"ApplyDayChanges", func(c context.Context, s *pgstore.Store) error {
		n, err := s.ApplyDayChanges(c, markerUser, "MARKERprogramme", days(1))
		return zeroOnError(n, err)
	}},
	{"ClearProgress", func(c context.Context, s *pgstore.Store) error {
		return s.ClearProgress(c, markerUser, "MARKERprogramme", 1)
	}},
	{"CreateWebSession", func(c context.Context, s *pgstore.Store) error {
		return s.CreateWebSession(c, markerKey, pgstore.WebSessionHash{7}, &pgstore.WebSessionHash{8})
	}},
	{"UseWebSession", func(c context.Context, s *pgstore.Store) error {
		id, err := s.UseWebSession(c, pgstore.WebSessionHash{7})
		return zeroOnError(id, err)
	}},
	{"EndWebSession", func(c context.Context, s *pgstore.Store) error { return s.EndWebSession(c, pgstore.WebSessionHash{7}) }},
	{"DeleteUser", func(c context.Context, s *pgstore.Store) error { return s.DeleteUser(c, markerUser) }},
	{"DeleteInactive", func(c context.Context, s *pgstore.Store) error {
		n, err := s.DeleteInactive(c, markerUser, testNow, testNow, 1000)
		return zeroOnError(n, err)
	}},
	{"DeleteExpired", func(c context.Context, s *pgstore.Store) error {
		n, err := s.DeleteExpired(c, 10)
		return zeroOnError(n, err)
	}},
}

var allOps = append([]operation{
	{"GetUser", func(c context.Context, s *pgstore.Store) error {
		u, err := s.GetUser(c, markerUser)
		return zeroOnError(u, err)
	}},
	{"GetFamily", func(c context.Context, s *pgstore.Store) error {
		f, err := s.GetFamily(c, markerUser, markerFamily)
		return zeroOnError(f, err)
	}},
	{"GetProgress", func(c context.Context, s *pgstore.Store) error {
		p, err := s.GetProgress(c, markerUser)
		if err != nil && p != nil {
			return errors.New("programmes returned with an error")
		}
		return err
	}},
	{"IsDeleted", func(c context.Context, s *pgstore.Store) error {
		d, err := s.IsDeleted(c, markerUser)
		return zeroOnError(d, err)
	}},
	{"ListInactive", func(c context.Context, s *pgstore.Store) error {
		ids, err := s.ListInactive(c, testNow, 10)
		if err != nil && ids != nil {
			return errors.New("ids returned with an error")
		}
		return err
	}},
	{"ListResults", func(c context.Context, s *pgstore.Store) error {
		r, more, err := s.ListResults(c, markerUser, pgstore.ResultQuery{Limit: 10, After: &pgstore.ResultPosition{ResultID: "MARKERresult"}})
		if err != nil && (r != nil || more) {
			return errors.New("results returned with an error")
		}
		return err
	}},
	{"ListDeletionRecords", func(c context.Context, s *pgstore.Store) error {
		r, err := s.ListDeletionRecords(c, "", 10)
		if err != nil && r != nil {
			return errors.New("records returned with an error")
		}
		return err
	}},
}, writeOps...)

func zeroOnError[T comparable](v T, err error) error {
	var zero T
	if err != nil && v != zero {
		return errors.New("a value came with the error")
	}
	return err
}

// fakeDB answers every statement with the same reply.
type fakeDB struct {
	rows  []db.Row
	err   error
	calls int
}

func (f *fakeDB) Query(context.Context, string, db.Args) ([]db.Row, error) {
	f.calls++
	return f.rows, f.err
}

func (f *fakeDB) InTx(context.Context, func(db.Querier) error) error {
	return errors.New("the store needs no transaction")
}

func fakeStore(f *fakeDB) *pgstore.Store {
	return pgstore.New(f, pgstore.WithClock(func() time.Time { return testNow }))
}

// Busy is ErrBusy after one request: there is no retry loop, and no operation claims an outcome.
func TestBusyAndFailedRequests(t *testing.T) {
	for _, c := range []struct {
		err  error
		code string
		busy bool
	}{
		{db.NewError("DatabaseResumingException", "req-1", true, nil), "DatabaseResumingException", true},
		{db.NewError("23505", "req-1", false, nil), "23505", false},
		{fmt.Errorf("MARKERtext %s", markerUser), "RequestFailed", false},
	} {
		for _, op := range allOps {
			f := &fakeDB{err: c.err}
			err := op.run(t.Context(), fakeStore(f))
			var e *pgstore.Error
			if !errors.As(err, &e) || e.Code != c.code || e.Op != op.name || errors.Is(err, pgstore.ErrBusy) != c.busy || f.calls != 1 {
				t.Errorf("%s, %s: %v after %d requests", op.name, c.code, err, f.calls)
				continue
			}
			for _, other := range []error{pgstore.ErrNotFound, pgstore.ErrConditionLost, pgstore.ErrUserNotActive, pgstore.ErrInvalid} {
				if errors.Is(err, other) {
					t.Errorf("%s: a failure reads as %v", op.name, other)
				}
			}
			var inner *db.Error
			if errors.As(err, &inner) || (c.code == "RequestFailed" && errors.Is(err, c.err)) {
				t.Errorf("%s: the driver's error is reachable", op.name)
			}
			text := fmt.Sprintf("%v|%+v|%#v|%s", err, err, err, err.Error())
			if strings.Contains(text, "MARKER") || strings.Contains(text, markerUser) || strings.Contains(text, "trainer.") {
				t.Errorf("%s: leaked: %s", op.name, text)
			}
		}
	}
}

// A driver that applies the write and then reports Busy: the caller learns only that it does not know.
func TestAppliedButBusy(t *testing.T) {
	e := newEnv(t)
	u := e.user()
	f := e.family(u)
	lost := e.storeAt(busyAfter{e.App}, func() time.Time { return e.now })
	for name, run := range map[string]func() error{
		"FindOrCreateUser": func() error { _, err := lost.FindOrCreateUser(e.ctx, e.GoogleKey()); return err },
		"CreateFamily":     func() error { _, err := lost.CreateFamily(e.ctx, u.ID, newID(), hourAhead); return err },
		"MarkFamilyUsed":   func() error { return lost.MarkFamilyUsed(e.ctx, u.ID, f.ID, 1) },
		"AdvanceFamily":    func() error { return lost.AdvanceFamily(e.ctx, u.ID, f.ID, 1, hourAhead) },
		"RevokeFamily":     func() error { return lost.RevokeFamily(e.ctx, u.ID, f.ID) },
		"ConsumeNonce":     func() error { return lost.ConsumeNonce(e.ctx, pgstore.NonceHash{1}, hourAhead) },
		"IncrementRate": func() error {
			n, err := lost.IncrementRate(e.ctx, u.ID)
			return zeroOnError(n, err)
		},
		"PutNew": func() error {
			ids, err := lost.PutNew(e.ctx, u.ID, e.now, batch("a"))
			if ids != nil {
				t.Error("ids with an error")
			}
			return err
		},
		"ApplyDayChanges": func() error {
			n, err := lost.ApplyDayChanges(e.ctx, u.ID, "p", days(1))
			return zeroOnError(n, err)
		},
		"ClearProgress": func() error { return lost.ClearProgress(e.ctx, u.ID, "p", 1) },
		"TouchLastSeen": func() error { return lost.TouchLastSeen(e.ctx, pgstore.User{ID: u.ID}) },
		"DeleteInactive": func() error {
			n, err := lost.DeleteInactive(e.ctx, u.ID, e.now.Add(-48*time.Hour), e.now.Add(-48*time.Hour), 1000)
			return zeroOnError(n, err)
		},
		"DeleteExpired": func() error {
			n, err := lost.DeleteExpired(e.ctx, 10)
			return zeroOnError(n, err)
		},
		"DeleteUser": func() error { return lost.DeleteUser(e.ctx, u.ID) },
	} {
		if err := run(); !errors.Is(err, pgstore.ErrBusy) {
			t.Errorf("%s: %v, want ErrBusy", name, err)
		}
	}
}

type busyAfter struct{ db.DB }

func (b busyAfter) Query(ctx context.Context, sql string, args db.Args) ([]db.Row, error) {
	if _, err := b.DB.Query(ctx, sql, args); err != nil {
		return nil, err
	}
	return nil, db.NewError("ServiceUnavailableError", "", true, nil)
}

// twice applies every statement, drops the reply and sends it again, as an SDK retry does.
type twice struct {
	db.DB
	sent int
}

func (r *twice) Query(ctx context.Context, sql string, args db.Args) ([]db.Row, error) {
	r.sent++
	if _, err := r.DB.Query(ctx, sql, args); err != nil {
		return nil, err
	}
	r.sent++
	return r.DB.Query(ctx, sql, args)
}

func TestLostReplyThenRetry(t *testing.T) {
	e := newEnv(t)
	type subject struct {
		u pgstore.User
		f pgstore.Family
	}
	family := func(s *subject) pgstore.Family {
		f, err := e.s.GetFamily(e.ctx, s.u.ID, s.f.ID)
		want(e.t, err, nil)
		return f
	}
	ctx := e.ctx
	rows := map[string]struct {
		run   func(*pgstore.Store, *subject) error
		want  error
		check func(*subject)
	}{
		"FindOrCreateUser": {run: func(l *pgstore.Store, s *subject) error {
			key := e.GoogleKey()
			u, err := l.FindOrCreateUser(ctx, key)
			if err == nil && e.signIn(key) != u {
				e.t.Error("a different user")
			}
			if n := e.n(`SELECT count(*) FROM trainer.users WHERE google_key = CAST(:k AS text)`, db.Args{"k": key}); n != 1 {
				e.t.Errorf("%d users", n)
			}
			return err
		}},
		"TouchLastSeen": {run: func(l *pgstore.Store, s *subject) error {
			e.now = e.now.Add(24 * time.Hour)
			return l.TouchLastSeen(ctx, s.u)
		}},
		"CreateFamily": {
			run: func(l *pgstore.Store, s *subject) error {
				f, err := l.CreateFamily(ctx, s.u.ID, newID(), e.now.Add(time.Hour))
				s.f = f
				return err
			},
			check: func(s *subject) {
				if n := e.held(s.u.ID).families; n != 2 || family(s) != s.f {
					e.t.Errorf("%d families, want the earlier one and the returned one", n)
				}
			},
		},
		"AdvanceFamily": {
			run: func(l *pgstore.Store, s *subject) error {
				return l.AdvanceFamily(ctx, s.u.ID, s.f.ID, 1, s.f.ExpiresAt)
			},
			want: pgstore.ErrConditionLost,
			check: func(s *subject) {
				if f := family(s); f.Generation != 2 || f.Used {
					e.t.Errorf("re-read = %+v, want an unused generation 2", f)
				}
			},
		},
		"MarkFamilyUsed": {run: func(l *pgstore.Store, s *subject) error { return l.MarkFamilyUsed(ctx, s.u.ID, s.f.ID, 1) }},
		"RevokeFamily": {
			run:  func(l *pgstore.Store, s *subject) error { return l.RevokeFamily(ctx, s.u.ID, s.f.ID) },
			want: pgstore.ErrNotFound,
		},
		"ConsumeNonce": {
			run: func(l *pgstore.Store, s *subject) error {
				return l.ConsumeNonce(ctx, pgstore.NonceHash{3}, e.now.Add(time.Minute))
			},
			want: pgstore.ErrConditionLost,
		},
		"IncrementRate": {run: func(l *pgstore.Store, s *subject) error {
			n, err := l.IncrementRate(ctx, s.u.ID)
			if n != 2 {
				e.t.Errorf("count = %d, want the one request counted twice", n)
			}
			return err
		}},
		"PutNew": {
			run: func(l *pgstore.Store, s *subject) error {
				existing, err := l.PutNew(ctx, s.u.ID, e.now, batch("a", "b"))
				if existing != nil {
					e.t.Errorf("own write reported as stored: %v", existing)
				}
				return err
			},
			check: func(s *subject) {
				if n := e.held(s.u.ID).results; n != 2 {
					e.t.Errorf("%d results, want 2", n)
				}
			},
		},
		"ApplyDayChanges": {
			run: func(l *pgstore.Store, s *subject) error {
				n, err := l.ApplyDayChanges(ctx, s.u.ID, "p", days(1, 2))
				if n != 2 {
					e.t.Errorf("%d applied, want its own 2", n)
				}
				return err
			},
			check: func(s *subject) {
				if h := e.held(s.u.ID); h.programmes != 1 || h.days != 2 {
					e.t.Errorf("held %+v", h)
				}
			},
		},
		"ClearProgress": {
			run: func(l *pgstore.Store, s *subject) error { return l.ClearProgress(ctx, s.u.ID, "p", 1) },
			check: func(s *subject) {
				if h := e.held(s.u.ID); h.programmes != 1 || h.days != 0 {
					e.t.Errorf("held %+v", h)
				}
			},
		},
		"CreateWebSession": {
			run: func(l *pgstore.Store, s *subject) error {
				key := e.GoogleKey()
				s.u = e.signIn(key)
				want(e.t, e.s.CreateWebSession(ctx, key, pgstore.WebSessionHash{30}, nil), nil)
				return l.CreateWebSession(ctx, key, pgstore.WebSessionHash{31}, nil)
			},
			check: func(s *subject) {
				if n := e.held(s.u.ID).webSessions; n != 2 {
					e.t.Errorf("%d website sessions, want the earlier one and the new one", n)
				}
			},
		},
		"UseWebSession": {run: func(l *pgstore.Store, s *subject) error {
			key := e.GoogleKey()
			s.u = e.signIn(key)
			want(e.t, e.s.CreateWebSession(ctx, key, pgstore.WebSessionHash{32}, nil), nil)
			e.now = e.now.Add(time.Hour)
			id, err := l.UseWebSession(ctx, pgstore.WebSessionHash{32})
			if id != s.u.ID {
				e.t.Error("another user's session")
			}
			return err
		}},
		"EndWebSession": {
			run: func(l *pgstore.Store, s *subject) error {
				key := e.GoogleKey()
				s.u = e.signIn(key)
				want(e.t, e.s.CreateWebSession(ctx, key, pgstore.WebSessionHash{33}, nil), nil)
				return l.EndWebSession(ctx, pgstore.WebSessionHash{33})
			},
			want: pgstore.ErrNotFound,
		},
		"DeleteUser": {
			run:  func(l *pgstore.Store, s *subject) error { return l.DeleteUser(ctx, s.u.ID) },
			want: pgstore.ErrNotFound,
			check: func(s *subject) {
				if h := e.held(s.u.ID); h != gone {
					e.t.Errorf("left: %+v", h)
				}
			},
		},
		"DeleteInactive": {
			run: func(l *pgstore.Store, s *subject) error {
				e.now = e.now.Add(48 * time.Hour)
				deleted, err := l.DeleteInactive(ctx, s.u.ID, e.now, e.now, 1000)
				if deleted {
					e.t.Error("the repeat says it deleted")
				}
				return err
			},
			check: func(s *subject) {
				if h := e.held(s.u.ID); h != gone {
					e.t.Errorf("left: %+v", h)
				}
			},
		},
		"DeleteExpired": {
			run: func(l *pgstore.Store, s *subject) error {
				e.now = e.now.Add(2 * time.Hour)
				n, err := l.DeleteExpired(ctx, 1000)
				if n != (pgstore.Expired{}) {
					e.t.Errorf("the repeat counted %+v", n)
				}
				return err
			},
			check: func(s *subject) {
				if n := e.held(s.u.ID).families; n != 0 {
					e.t.Errorf("%d expired families left", n)
				}
			},
		},
	}
	if len(rows) != len(writeOps) {
		t.Fatalf("%d rows for %d write operations", len(rows), len(writeOps))
	}
	for _, op := range writeOps {
		c, ok := rows[op.name]
		if !ok {
			t.Fatalf("no row for %s", op.name)
		}
		t.Run(op.name, func(t *testing.T) {
			e.t, e.now = t, testNow
			s := &subject{u: e.user()}
			s.f = e.family(s.u)
			lossy := &twice{DB: e.App}
			want(t, c.run(e.storeAt(lossy, func() time.Time { return e.now }), s), c.want)
			if lossy.sent != 2 {
				t.Fatalf("%d statements, want the lost one and one retry", lossy.sent)
			}
			if c.check != nil {
				c.check(s)
			}
		})
	}
}

// A context that has ended is visible, is not "busy", and sends nothing the server could log.
func TestEndedContext(t *testing.T) {
	env := pgtest.New(t)
	s := pgstore.New(env.App, pgstore.WithClock(func() time.Time { return testNow }))
	cancelled, cancel := context.WithCancel(t.Context())
	cancel()
	expired, cancel2 := context.WithDeadline(t.Context(), time.Unix(0, 0))
	defer cancel2()
	for _, c := range []struct {
		ctx   context.Context
		cause error
	}{{cancelled, context.Canceled}, {expired, context.DeadlineExceeded}} {
		for _, op := range allOps {
			err := op.run(c.ctx, s)
			if !errors.Is(err, c.cause) || errors.Is(err, pgstore.ErrBusy) {
				t.Errorf("%s: %v, want %v", op.name, err, c.cause)
			}
		}
	}
	rows, err := env.Owner.Query(t.Context(), `SELECT CAST(count(*) AS bigint) FROM trainer.users`, nil)
	want(t, err, nil)
	if n, _ := rows[0].Int(0); n != 0 {
		t.Fatal("written with an ended context")
	}
}

func TestInvalidArgumentsSendNothing(t *testing.T) {
	f := &fakeDB{}
	s := fakeStore(f)
	ctx := t.Context()
	var calls []error
	for _, bad := range []string{"", "Made Up", "someone@example.invalid", strings.Repeat("A", 32), markerUser + "0", markerUser[:31] + "g"} {
		calls = append(calls,
			func() error { _, err := s.GetUser(ctx, bad); return err }(),
			s.TouchLastSeen(ctx, pgstore.User{ID: bad}),
			s.DeleteUser(ctx, bad),
			func() error { _, err := s.DeleteInactive(ctx, bad, testNow, testNow, 1000); return err }(),
			func() error { _, err := s.IsDeleted(ctx, bad); return err }(),
			func() error { _, err := s.CreateFamily(ctx, bad, markerFamily, hourAhead); return err }(),
			func() error { _, err := s.CreateFamily(ctx, markerUser, bad, hourAhead); return err }(),
			func() error { _, err := s.GetFamily(ctx, bad, markerFamily); return err }(),
			func() error { _, err := s.GetFamily(ctx, markerUser, bad); return err }(),
			s.AdvanceFamily(ctx, bad, markerFamily, 1, hourAhead),
			s.AdvanceFamily(ctx, markerUser, bad, 1, hourAhead),
			s.MarkFamilyUsed(ctx, bad, markerFamily, 1),
			s.MarkFamilyUsed(ctx, markerUser, bad, 1),
			s.RevokeFamily(ctx, bad, markerFamily),
			s.RevokeFamily(ctx, markerUser, bad),
			func() error { _, err := s.IncrementRate(ctx, bad); return err }(),
			func() error { _, err := s.PutNew(ctx, bad, testNow, batch("a")); return err }(),
			func() error { _, err := s.ApplyDayChanges(ctx, bad, "p", days(1)); return err }(),
			s.ClearProgress(ctx, bad, "p", 1),
			func() error { _, err := s.GetProgress(ctx, bad); return err }(),
		)
		if bad != "" { // "" is the first page
			calls = append(calls, func() error { _, err := s.ListDeletionRecords(ctx, bad, 1); return err }())
		}
	}
	for _, g := range []int64{0, -1, 1<<53 + 1} {
		calls = append(calls,
			s.AdvanceFamily(ctx, markerUser, markerFamily, g, hourAhead),
			s.MarkFamilyUsed(ctx, markerUser, markerFamily, g))
	}
	for _, limit := range []int{0, -1, 1001} {
		calls = append(calls,
			func() error { _, err := s.ListInactive(ctx, testNow, limit); return err }(),
			func() error { _, err := s.DeleteExpired(ctx, limit); return err }(),
			func() error { _, err := s.ListDeletionRecords(ctx, "", limit); return err }())
	}
	for _, at := range []time.Time{{}, time.Date(1999, 12, 31, 23, 59, 59, 0, time.UTC), time.Date(3000, 1, 1, 0, 0, 0, 0, time.UTC)} {
		calls = append(calls,
			func() error { _, err := s.CreateFamily(ctx, markerUser, markerFamily, at); return err }(),
			s.AdvanceFamily(ctx, markerUser, markerFamily, 1, at),
			s.ConsumeNonce(ctx, pgstore.NonceHash{}, at),
			func() error { _, err := s.ListInactive(ctx, at, 1); return err }(),
			func() error { _, err := s.DeleteInactive(ctx, markerUser, at, at, 1000); return err }(),
			func() error { _, err := s.PutNew(ctx, markerUser, at, batch("a")); return err }())
		// A broken clock sends nothing either. These take no time from it, or bring their own.
		broken := pgstore.New(f, pgstore.WithClock(func() time.Time { return at }))
		for _, op := range allOps {
			switch op.name {
			case "GetUser", "RevokeFamily", "PutNew", "ListInactive", "EndWebSession", "ListResults",
				"ApplyDayChanges", "ClearProgress", "GetProgress":
			default:
				calls = append(calls, op.run(ctx, broken))
			}
		}
	}
	calls = append(calls,
		func() error {
			_, err := s.CreateFamily(ctx, markerUser, markerFamily, testNow.Add(999*time.Millisecond))
			return err
		}(),
		s.AdvanceFamily(ctx, markerUser, markerFamily, 1, testNow),
		s.ConsumeNonce(ctx, pgstore.NonceHash{}, testNow))
	for i, err := range calls {
		if !errors.Is(err, pgstore.ErrInvalid) {
			t.Errorf("call %d: %v", i, err)
		}
	}
	want(t, s.TouchLastSeen(ctx, pgstore.User{ID: markerUser, LastSeen: testNow.Truncate(24 * time.Hour)}), nil) // already today
	if f.calls != 0 {
		t.Fatalf("%d requests were sent", f.calls)
	}
}

// A reply of the wrong shape is MalformedReply, never a result or a refusal.
func TestMalformedReplies(t *testing.T) {
	one := func(v ...any) []db.Row { return []db.Row{v} }
	user := []any{markerUser, int64(1), "2030-01-01"}
	cases := map[string][][]db.Row{
		"FindOrCreateUser": {nil, {{}}, one(int64(1), int64(1), "2030-01-01"), one("bad", int64(1), "2030-01-01"),
			one(markerUser, "1", "2030-01-01"), one(markerUser, int64(1), "yesterday"), one(markerUser, int64(1)), {user, user}},
		"GetUser":        {one(markerUser, nil, "2030-01-01"), {{}}, {user, user}},
		"TouchLastSeen":  {nil, one(int64(0)), one("0", int64(0))},
		"CreateFamily":   {nil, one(int64(1)), one("1", int64(1)), one(int64(1), "x")},
		"GetFamily":      {one(int64(1), "false", int64(1), int64(2)), one(nil, false, int64(1), int64(2)), one(int64(1), false, int64(1))},
		"AdvanceFamily":  {nil, one(int64(1))},
		"MarkFamilyUsed": {nil, one(nil, int64(1))},
		"RevokeFamily":   {{{}}},
		"ConsumeNonce":   {{{}}},
		"IncrementRate":  {one("1"), one(nil)},
		"PutNew": {nil, one(int64(1)), one(int64(1), "{", "[]", false, nil), one("1", "[]", "[]", false, nil),
			one(int64(1), `["other"]`, "[]", false, nil), one(int64(1), `[1]`, "[]", false, nil), one(int64(1), "[]", "[]", false),
			one(int64(1), "[]", `["other"]`, false, nil), one(int64(1), "[]", nil, false, nil), one(int64(1), "[]", "[]", nil, nil),
			one(int64(1), "[]", "[]", true, "1")},
		"ApplyDayChanges": {nil, {{}}, one(int64(1)), one("1", int64(1), true, int64(1)), one(int64(1), int64(1), "true", int64(1)),
			one(int64(1), int64(1), true), one(int64(1), int64(1), true, int64(2)), one(int64(1), int64(1), true, int64(-1))},
		"ClearProgress": {nil, {{}}, one(int64(1)), one(int64(1), "1")},
		"GetProgress": {{{}}, one("p", "1", nil), one("p", nil, int64(1)), one("a b", "1", int64(1)), one("p", "1,", int64(1)),
			one("p", "1000", int64(1)), one("p", "x", int64(1)), one("p", "-1", int64(1))},
		"CreateWebSession": {nil, one(int64(1)), one("1", int64(1)), one(int64(1), nil)},
		"UseWebSession":    {{{}}, one(int64(1)), one("bad"), one(nil)},
		"EndWebSession":    {{{}}},
		"ListResults": {{{}}, one("r", "s", "p", int64(1), int64(2), int64(3), true, "training", "[]"),
			one("r", "s", "p", int64(1), int64(2), int64(3), true, "training", "{", false),
			one("r", "s", "p", "1", int64(2), int64(3), true, "training", "[]", false)},
		"DeleteUser":          {{{}}},
		"DeleteInactive":      {nil, one("1")},
		"ListInactive":        {{{}}, one(int64(1)), one("bad"), one(nil)},
		"DeleteExpired":       {nil, one(int64(1), int64(1), int64(1))},
		"IsDeleted":           {nil, one(true)},
		"ListDeletionRecords": {one(markerUser, int64(1)), one(int64(1), int64(1), int64(2))},
	}
	if len(cases) != len(allOps) {
		t.Fatalf("%d cases for %d operations", len(cases), len(allOps))
	}
	for _, op := range allOps {
		for i, rows := range cases[op.name] {
			err := op.run(t.Context(), fakeStore(&fakeDB{rows: rows}))
			var e *pgstore.Error
			if !errors.As(err, &e) || e.Code != "MalformedReply" || errors.Is(err, pgstore.ErrBusy) {
				t.Errorf("%s, case %d: %v", op.name, i, err)
			}
		}
	}
}
