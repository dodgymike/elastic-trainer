package pgstore_test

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

const racers = 24

var testNow = time.Date(2030, 1, 2, 3, 4, 5, 0, time.UTC)

type env struct {
	*pgtest.Env
	t   *testing.T
	ctx context.Context
	now time.Time // change only while no other goroutine uses the store
	s   *pgstore.Store
	rec *recorder // what s sends
}

func newEnv(t *testing.T) *env { return newEnvWith(t, pgtest.Setup{}) }

func newEnvWith(t *testing.T, setup pgtest.Setup) *env {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), time.Minute)
	t.Cleanup(cancel)
	e := &env{Env: pgtest.NewWith(t, setup), t: t, ctx: ctx, now: testNow}
	e.rec = &recorder{DB: e.App}
	e.s = e.storeAt(e.rec, func() time.Time { return e.now })
	return e
}

func (e *env) storeAt(d db.DB, clock func() time.Time) *pgstore.Store {
	return pgstore.New(d, pgstore.WithClock(clock))
}

// fixed is a store of its own clock that never moves.
func (e *env) fixed(at time.Time) *pgstore.Store {
	return e.storeAt(e.App, func() time.Time { return at })
}

func (e *env) signIn(key string) pgstore.User {
	e.t.Helper()
	u, err := e.s.FindOrCreateUser(e.ctx, key)
	want(e.t, err, nil)
	e.Marker(u.ID)
	return u
}

func (e *env) user() pgstore.User { e.t.Helper(); return e.signIn(e.GoogleKey()) }

func (e *env) family(u pgstore.User) pgstore.Family {
	e.t.Helper()
	f, err := e.s.CreateFamily(e.ctx, u.ID, newID(), e.now.Add(time.Hour))
	want(e.t, err, nil)
	return f
}

// sql runs a statement as the database's owner.
func (e *env) sql(sql string, args db.Args) []db.Row {
	e.t.Helper()
	rows, err := e.Owner.Query(e.ctx, sql, args)
	if err != nil {
		e.t.Fatalf("owner query: %v", err)
	}
	return rows
}

func (e *env) n(sql string, args db.Args) int64 {
	e.t.Helper()
	rows := e.sql(sql, args)
	if len(rows) != 1 {
		e.t.Fatalf("%d rows from a count", len(rows))
	}
	n, ok := rows[0].Int(0)
	if !ok {
		e.t.Fatal("not a count")
	}
	return n
}

// held is what a user has in each table.
type held struct{ users, families, results, rates, webSessions, records, programmes, days int64 }

func (e *env) held(userID string) held {
	e.t.Helper()
	r := e.sql(`SELECT
		(SELECT count(*) FROM trainer.users WHERE id = CAST(:u AS text)),
		(SELECT count(*) FROM trainer.families WHERE user_id = CAST(:u AS text)),
		(SELECT count(*) FROM trainer.results WHERE user_id = CAST(:u AS text)),
		(SELECT count(*) FROM trainer.rate_counters WHERE user_id = CAST(:u AS text)),
		(SELECT count(*) FROM trainer.deletion_records WHERE user_id = CAST(:u AS text)),
		(SELECT count(*) FROM trainer.web_sessions WHERE user_id = CAST(:u AS text)),
		(SELECT count(*) FROM trainer.progress_programmes WHERE user_id = CAST(:u AS text)),
		(SELECT count(*) FROM trainer.progress_days WHERE user_id = CAST(:u AS text))`, db.Args{"u": userID})[0]
	var h held
	h.users, _ = r.Int(0)
	h.families, _ = r.Int(1)
	h.results, _ = r.Int(2)
	h.rates, _ = r.Int(3)
	h.records, _ = r.Int(4)
	h.webSessions, _ = r.Int(5)
	h.programmes, _ = r.Int(6)
	h.days, _ = r.Int(7)
	return h
}

// gone is all that may remain of a deleted user.
var gone = held{records: 1}

// total counts every row of every table.
func (e *env) total() int64 {
	e.t.Helper()
	return e.n(`SELECT CAST((SELECT count(*) FROM trainer.users) + (SELECT count(*) FROM trainer.families)
		+ (SELECT count(*) FROM trainer.results) + (SELECT count(*) FROM trainer.rate_counters)
		+ (SELECT count(*) FROM trainer.progress_programmes) + (SELECT count(*) FROM trainer.progress_days)
		+ (SELECT count(*) FROM trainer.nonces) + (SELECT count(*) FROM trainer.deletion_records)
		+ (SELECT count(*) FROM trainer.web_sessions) AS bigint)`, nil)
}

func want(t testing.TB, got, expected error) {
	t.Helper()
	if !errors.Is(got, expected) {
		t.Fatalf("error = %v, want %v", got, expected)
	}
}

// race releases n goroutines together and returns their errors.
func race(n int, f func(i int) error) []error {
	errs := make([]error, n)
	start := make(chan struct{})
	var wg sync.WaitGroup
	for i := range n {
		wg.Go(func() {
			<-start
			errs[i] = f(i)
		})
	}
	close(start)
	wg.Wait()
	return errs
}

// oneWinner asserts exactly one nil and every other error matching loser.
func oneWinner(t *testing.T, errs []error, loser error) {
	t.Helper()
	wins := 0
	for _, err := range errs {
		switch {
		case err == nil:
			wins++
		case !errors.Is(err, loser):
			t.Errorf("loser got %v, want %v", err, loser)
		}
	}
	if wins != 1 {
		t.Fatalf("%d winners of %d, want 1", wins, len(errs))
	}
}

// warm opens the pool's connections, so that racing goroutines do not queue behind sign-ins to the server.
func (e *env) warm() {
	e.t.Helper()
	for _, err := range race(48, func(int) error { _, err := e.s.IsDeleted(e.ctx, newID()); return err }) {
		want(e.t, err, nil)
	}
	e.rec.take()
}

// deleteInactive lists up to limit inactive users and deletes each, as the sweep does. It returns how many went.
func deleteInactive(ctx context.Context, s *pgstore.Store, before time.Time, limit int) (int64, error) {
	ids, err := s.ListInactive(ctx, before, limit)
	if err != nil {
		return 0, err
	}
	var n int64
	for _, id := range ids {
		deleted, err := s.DeleteInactive(ctx, id, before, before, 1000)
		if err != nil {
			return n, err
		}
		if deleted {
			n++
		}
	}
	return n, nil
}

type statement struct {
	sql  string
	args db.Args
}

// recorder keeps the statements that pass through it.
type recorder struct {
	db.DB
	mu   sync.Mutex
	sent []statement
}

func (r *recorder) Query(ctx context.Context, sql string, args db.Args) ([]db.Row, error) {
	r.mu.Lock()
	r.sent = append(r.sent, statement{sql, args})
	r.mu.Unlock()
	return r.DB.Query(ctx, sql, args)
}

func (r *recorder) take() []statement {
	r.mu.Lock()
	defer r.mu.Unlock()
	out := r.sent
	r.sent = nil
	return out
}

// inTx runs a store's statements in a transaction that is already open.
type inTx struct{ db.Querier }

func (inTx) InTx(context.Context, func(db.Querier) error) error { return errors.New("nested") }

// behind runs first in a transaction as the app login and, before it commits, starts second. It waits
// until second either finishes or is blocked by a lock, then commits. It reports whether second blocked.
func (e *env) behind(first func(tx *pgstore.Store) error, second func() error) (blocked bool, err error) {
	e.t.Helper()
	done := make(chan error, 1)
	txErr := e.App.InTx(e.ctx, func(q db.Querier) error {
		if err := first(e.storeAt(inTx{q}, func() time.Time { return e.now })); err != nil {
			return err
		}
		go func() { done <- second() }()
		blocked, err = e.blockedOr(done)
		return nil
	})
	if txErr != nil {
		e.t.Fatalf("held transaction: %v", txErr)
	}
	if blocked {
		err = <-done
	}
	return blocked, err
}

// blockedOr polls until a session of this database waits for a lock (true), or done delivers.
func (e *env) blockedOr(done <-chan error) (bool, error) {
	for {
		select {
		case err := <-done:
			return false, err
		default:
		}
		rows, err := e.Admin.Query(e.ctx, `SELECT CAST(count(*) AS bigint) FROM pg_catalog.pg_stat_activity
			WHERE datname = current_database() AND wait_event_type = 'Lock'`, nil)
		if err != nil {
			e.t.Errorf("waiting for a lock: %v", err)
			return false, <-done
		}
		if n, _ := rows[0].Int(0); n > 0 {
			return true, nil
		}
	}
}
