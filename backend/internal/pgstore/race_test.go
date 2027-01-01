// Real concurrency against the server, many rounds. The server-log check fails a test on any database error,
// deadlocks included.
package pgstore_test

import (
	"context"
	"crypto/sha256"
	"errors"
	"fmt"
	"slices"
	"testing"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/pgtest"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/schema"
	"github.com/dodgymike/elastic-trainer/backend/internal/results"
)

func TestRaceFirstSignIn(t *testing.T) {
	e := newEnv(t)
	e.warm()
	for round := range 20 {
		key := e.GoogleKey()
		ids := make([]string, racers)
		for _, err := range race(racers, func(i int) error {
			u, err := e.s.FindOrCreateUser(e.ctx, key)
			ids[i] = u.ID
			return err
		}) {
			want(t, err, nil)
		}
		e.Marker(ids[0])
		if n := len(slices.Compact(slices.Sorted(slices.Values(ids)))); n != 1 {
			t.Fatalf("round %d: %d user ids, want 1", round, n)
		}
		if n := e.total(); n != int64(round+1) {
			t.Fatalf("round %d: %d rows", round, n)
		}
	}
}

func TestRaceAdvanceNonceRate(t *testing.T) {
	e := newEnv(t)
	e.warm()
	u := e.user()
	for round := range 15 {
		f := e.family(u)
		oneWinner(t, race(racers, func(int) error {
			return e.s.AdvanceFamily(e.ctx, u.ID, f.ID, 1, e.now.Add(time.Hour))
		}), pgstore.ErrConditionLost)
		got, err := e.s.GetFamily(e.ctx, u.ID, f.ID)
		want(t, err, nil)
		if got.Generation != 2 {
			t.Fatalf("generation = %d, want 2", got.Generation)
		}

		hash := pgstore.NonceHash(sha256.Sum256([]byte{byte(round)}))
		oneWinner(t, race(racers, func(int) error {
			return e.s.ConsumeNonce(e.ctx, hash, e.now.Add(time.Minute))
		}), pgstore.ErrConditionLost)

		// The same create sent many times at once succeeds every time and makes one family.
		id := newID()
		for _, err := range race(racers, func(int) error {
			_, err := e.s.CreateFamily(e.ctx, u.ID, id, e.now.Add(time.Hour))
			return err
		}) {
			want(t, err, nil)
		}

		// A new minute each round, so the counter starts again, sometimes on an existing row.
		e.now = testNow.Add(time.Duration(2*round) * time.Minute)
		counts := make([]int64, racers)
		for _, err := range race(racers, func(i int) (err error) {
			counts[i], err = e.s.IncrementRate(e.ctx, u.ID)
			return err
		}) {
			want(t, err, nil)
		}
		slices.Sort(counts)
		for i, n := range counts {
			if n != int64(i+1) {
				t.Fatalf("round %d: returned counts are not 1..%d: %v", round, racers, counts)
			}
		}
		if n := e.n(`SELECT count FROM trainer.rate_counters`, nil); n != racers {
			t.Fatalf("stored count = %d", n)
		}
	}
}

func TestRaceMarkUsedAndRevokeAgainstAdvance(t *testing.T) {
	e := newEnv(t)
	e.warm()
	u := e.user()
	exp := e.now.Add(time.Hour)
	for round := range 24 {
		f := e.family(u)
		errs := race(8, func(i int) error {
			if i == round%8 {
				return e.s.AdvanceFamily(e.ctx, u.ID, f.ID, 1, exp)
			}
			return e.s.MarkFamilyUsed(e.ctx, u.ID, f.ID, 1)
		})
		want(t, errs[round%8], nil)
		for i, err := range errs {
			if i != round%8 && err != nil {
				want(t, err, pgstore.ErrConditionLost)
			}
		}
		got, err := e.s.GetFamily(e.ctx, u.ID, f.ID)
		want(t, err, nil)
		if got.Generation != 2 || got.Used {
			t.Fatalf("round %d: an old generation marked the new one: %+v", round, got)
		}

		errs = race(8, func(i int) error {
			if i == round%8 {
				return e.s.RevokeFamily(e.ctx, u.ID, f.ID)
			}
			return e.s.AdvanceFamily(e.ctx, u.ID, f.ID, 2, exp)
		})
		want(t, errs[round%8], nil)
		for i, err := range errs {
			if i != round%8 && err != nil && !errors.Is(err, pgstore.ErrNotFound) && !errors.Is(err, pgstore.ErrConditionLost) {
				t.Fatalf("advance: %v", err)
			}
		}
		_, err = e.s.GetFamily(e.ctx, u.ID, f.ID)
		want(t, err, pgstore.ErrNotFound)
	}
}

// Every kind of write under a user, all at once with its deletion: nothing is left, and each caller
// gets success or a typed refusal.
func TestRaceWritesAgainstDeleteUser(t *testing.T) {
	e := newEnv(t)
	e.warm()
	refused := map[string]int{}
	for round := range 30 {
		u := e.user()
		f, g := e.family(u), e.family(u)
		ops := []struct {
			name    string
			allowed []error
			run     func() error
		}{
			{"upload", []error{pgstore.ErrUserNotActive}, func() error {
				_, err := e.s.PutNew(e.ctx, u.ID, e.now, batch("a", "b", "c"))
				return err
			}},
			{"upload again", []error{pgstore.ErrUserNotActive}, func() error {
				_, err := e.s.PutNew(e.ctx, u.ID, e.now.Add(time.Second), batch("c", "b", "d"))
				return err
			}},
			{"create", []error{pgstore.ErrNotFound}, func() error {
				_, err := e.s.CreateFamily(e.ctx, u.ID, newID(), e.now.Add(time.Hour))
				return err
			}},
			{"create repeat", []error{pgstore.ErrNotFound, pgstore.ErrConditionLost}, func() error {
				_, err := e.s.CreateFamily(e.ctx, u.ID, f.ID, f.ExpiresAt)
				return err
			}},
			{"advance", []error{pgstore.ErrNotFound, pgstore.ErrConditionLost}, func() error {
				return e.s.AdvanceFamily(e.ctx, u.ID, f.ID, 1, f.ExpiresAt)
			}},
			{"mark used", []error{pgstore.ErrNotFound, pgstore.ErrConditionLost}, func() error {
				return e.s.MarkFamilyUsed(e.ctx, u.ID, g.ID, 1)
			}},
			{"rate", []error{pgstore.ErrNotFound}, func() error { _, err := e.s.IncrementRate(e.ctx, u.ID); return err }},
			{"rate again", []error{pgstore.ErrNotFound}, func() error { _, err := e.s.IncrementRate(e.ctx, u.ID); return err }},
			{"delete", nil, func() error { return e.s.DeleteUser(e.ctx, u.ID) }},
		}
		// Rotate, so that the deletion starts in every position.
		errs := race(len(ops), func(i int) error { return ops[(i+round)%len(ops)].run() })
		for i, err := range errs {
			op := ops[(i+round)%len(ops)]
			if err == nil {
				continue
			}
			if !slices.ContainsFunc(op.allowed, func(a error) bool { return errors.Is(err, a) }) {
				t.Fatalf("round %d, %s: %v", round, op.name, err)
			}
			refused[op.name]++
		}
		if h := e.held(u.ID); h != gone {
			t.Fatalf("round %d: left after deletion: %+v", round, h)
		}
	}
	t.Logf("refusals in 30 rounds: %v", refused)
}

func TestRaceSignInAgainstDeleteUser(t *testing.T) {
	e := newEnv(t)
	e.warm()
	for round := range 25 {
		key := e.GoogleKey()
		old := e.signIn(key)
		ids := make([]string, 6)
		for _, err := range race(len(ids)+1, func(i int) error {
			if i == len(ids) {
				return e.s.DeleteUser(e.ctx, old.ID)
			}
			u, err := e.s.FindOrCreateUser(e.ctx, key)
			ids[i] = u.ID
			return err
		}) {
			want(t, err, nil)
		}
		if h := e.held(old.ID); h != gone {
			t.Fatalf("round %d: the old user: %+v", round, h)
		}
		fresh := e.signIn(key)
		for _, id := range ids {
			if id != old.ID && id != fresh.ID {
				t.Fatalf("round %d: a third id", round)
			}
		}
		if fresh.ID == old.ID || e.held(fresh.ID) != (held{users: 1}) {
			t.Fatalf("round %d: the new user was touched: %+v", round, e.held(fresh.ID))
		}
	}
}

// A returning user is either kept, or gets a new id that no deletion has touched.
func TestRaceSignInAgainstDeleteInactive(t *testing.T) {
	e := newEnv(t)
	e.warm()
	const users = 8
	kept, replaced := 0, 0
	for round := range 12 {
		e.now = testNow
		keys, old := make([]string, users), make([]string, users)
		for i := range keys {
			keys[i] = e.GoogleKey()
			u := e.signIn(keys[i])
			old[i] = u.ID
			e.family(u)
		}
		e.now = testNow.Add(100 * 24 * time.Hour)
		cutoff := e.now.Add(-24 * time.Hour)
		now := make([]string, users)
		for _, err := range race(users+3, func(i int) error {
			if i >= users {
				_, err := deleteInactive(e.ctx, e.s, cutoff, 1000)
				return err
			}
			u, err := e.s.FindOrCreateUser(e.ctx, keys[i])
			now[i] = u.ID
			return err
		}) {
			want(t, err, nil)
		}
		// Whatever was skipped as locked is picked up here; nobody who signed in may be.
		_, err := deleteInactive(e.ctx, e.s, cutoff, 1000)
		want(t, err, nil)
		for i := range users {
			if now[i] == old[i] {
				kept++
				if h := e.held(old[i]); h != (held{users: 1, families: 1}) {
					t.Fatalf("round %d: a kept user lost something: %+v", round, h)
				}
				continue
			}
			replaced++
			if h := e.held(old[i]); h != gone {
				t.Fatalf("round %d: the replaced user: %+v", round, h)
			}
			if h := e.held(now[i]); h != (held{users: 1}) {
				t.Fatalf("round %d: the new user was touched: %+v", round, h)
			}
		}
	}
	t.Logf("%d kept, %d given a new id", kept, replaced)
}

// throughResults makes a Store what package results expects, as the service's adapter does.
type throughResults struct{ s *pgstore.Store }

func (a throughResults) PutNew(ctx context.Context, userID string, at time.Time, in []results.Result) ([]string, error) {
	out := make([]pgstore.Result, len(in))
	for i, r := range in {
		out[i] = pgstore.Result{ResultID: r.ResultID, SessionID: r.SessionID, ProgrammeID: r.ProgrammeID,
			StartedAtEpochMs: r.StartedAtEpochMs, FinishedAtEpochMs: r.FinishedAtEpochMs,
			ActiveSeconds: r.ActiveSeconds, Completed: r.Completed, Activity: string(r.Activity)}
		for _, x := range r.Exercises {
			out[i].Exercises = append(out[i].Exercises, pgstore.Exercise(x))
		}
	}
	ids, err := a.s.PutNew(ctx, userID, at, out)
	if errors.Is(err, pgstore.ErrUserNotActive) {
		err = results.ErrUserNotActive
	}
	return ids, err
}

// Overlapping uploads, half of them in the opposite order, each following results.Upload: no deadlock,
// each id stored once, and every "accepted" and "duplicate" true.
func TestRaceOverlappingUploads(t *testing.T) {
	e := newEnv(t)
	e.warm()
	const callers, size, total = 8, 30, 50
	for round := range 12 {
		u := e.user()
		sent := make([][]string, callers)
		replies := make([]results.Response, callers)
		for _, err := range race(callers, func(c int) (err error) {
			var batch results.Batch
			for i := range size {
				id := fmt.Sprintf("id%02d", (c*7+i)%total)
				sent[c] = append(sent[c], id)
				batch = append(batch, results.Entry{Result: results.Result{ResultID: id, SessionID: fmt.Sprint("caller", c), ProgrammeID: "p", Activity: "training"}})
			}
			if c%2 == 1 {
				slices.Reverse(batch)
			}
			replies[c], err = results.Upload(e.ctx, throughResults{e.s}, u.ID, e.now, batch)
			return err
		}) {
			want(t, err, nil)
		}
		owner := map[string]string{}
		for _, r := range e.sql(`SELECT id, session_id FROM trainer.results WHERE user_id = CAST(:u AS text)`, db.Args{"u": u.ID}) {
			id, _ := r.Text(0)
			owner[id], _ = r.Text(1)
		}
		accepted, all := 0, map[string]bool{}
		for c, reply := range replies {
			for _, id := range sent[c] {
				all[id] = true
			}
			if len(reply.Accepted)+len(reply.Duplicate) != size || len(reply.Rejected) != 0 {
				t.Fatalf("round %d: caller %d: reply does not cover the batch", round, c)
			}
			for _, id := range reply.Accepted {
				accepted++
				if owner[id] != fmt.Sprint("caller", c) {
					t.Errorf("round %d: caller %d told it wrote %s, held by %q", round, c, id, owner[id])
				}
			}
			for _, id := range reply.Duplicate {
				if owner[id] == "" || owner[id] == fmt.Sprint("caller", c) {
					t.Errorf("round %d: caller %d told %s is a duplicate, held by %q", round, c, id, owner[id])
				}
			}
		}
		if len(owner) != len(all) || accepted != len(all) {
			t.Fatalf("round %d: %d stored, %d accepted, %d sent", round, len(owner), accepted, len(all))
		}
	}
}

// Uploads keep arriving while the account is deleted: each landed whole before it, or was refused.
// Paced: uploads that always overlap, over a thousand a second, can keep a deletion waiting for its lock.
func TestRaceUploadStreamAgainstDeleteUser(t *testing.T) {
	e := newEnv(t)
	e.warm()
	// Limits out of reach: this is about the deletion.
	s := pgstore.New(e.App, pgstore.WithClock(func() time.Time { return e.now }), pgstore.WithResultLimits(1<<20, 1<<20))
	for round := range 8 {
		u := e.user()
		for i, err := range race(9, func(i int) error {
			if i == 8 {
				return e.s.DeleteUser(e.ctx, u.ID)
			}
			for n := range 500 {
				ids := batch(fmt.Sprintf("w%d-%d-a", i, n), fmt.Sprintf("w%d-%d-b", i, n))
				existing, err := s.PutNew(e.ctx, u.ID, e.now, ids)
				if existing != nil {
					return fmt.Errorf("fresh ids reported as stored: %v", existing)
				}
				if errors.Is(err, pgstore.ErrUserNotActive) {
					return nil
				}
				if err != nil {
					return err
				}
				time.Sleep(5 * time.Millisecond)
			}
			return errors.New("never refused")
		}) {
			if err != nil {
				t.Fatalf("round %d, goroutine %d: %v", round, i, err)
			}
		}
		if h := e.held(u.ID); h != gone {
			t.Fatalf("round %d: %+v", round, h)
		}
	}
}

// The clean-ups and DeleteUser over the same rows at once: no deadlock, and each row is counted once.
func TestRaceCleanUps(t *testing.T) {
	e := newEnv(t)
	e.warm()
	const users = 12
	for round := range 8 {
		e.now = testNow
		var ids []string
		for i := range users {
			u := e.user()
			ids = append(ids, u.ID)
			e.family(u)
			e.family(u)
			_, err := e.s.IncrementRate(e.ctx, u.ID)
			want(t, err, nil)
			e.putNew(u.ID, batch("a", "b"), nil, nil)
			want(t, e.s.ConsumeNonce(e.ctx, pgstore.NonceHash{byte(round), byte(i)}, e.now.Add(time.Minute)), nil)
		}
		e.now = testNow.Add(100 * 24 * time.Hour)
		cutoff := e.now.Add(-24 * time.Hour)
		var inactive, deleted [16]int64
		var expired [16]pgstore.Expired
		for _, err := range race(16, func(i int) (err error) {
			switch i % 4 {
			case 0:
				inactive[i], err = deleteInactive(e.ctx, e.s, cutoff, 7)
			case 1, 2:
				expired[i], err = e.s.DeleteExpired(e.ctx, 9)
			default:
				for _, id := range ids[i/4*3 : i/4*3+3] {
					switch err := e.s.DeleteUser(e.ctx, id); {
					case err == nil:
						deleted[i]++
					case !errors.Is(err, pgstore.ErrNotFound):
						return err
					}
				}
			}
			return err
		}) {
			want(t, err, nil)
		}
		var removed, families, nonces int64
		for i := range 16 {
			removed += inactive[i] + deleted[i]
			families += expired[i].Families
			nonces += expired[i].Nonces
		}
		n, err := deleteInactive(e.ctx, e.s, cutoff, 1000)
		want(t, err, nil)
		rest, err := e.s.DeleteExpired(e.ctx, 1000)
		want(t, err, nil)
		if removed+n != users || nonces+rest.Nonces != users || families+rest.Families > 2*users {
			t.Fatalf("round %d: users %d, nonces %d, families %d", round, removed+n, nonces+rest.Nonces, families+rest.Families)
		}
		for _, id := range ids {
			if h := e.held(id); h != gone {
				t.Fatalf("round %d: %+v", round, h)
			}
		}
	}
}

func TestRaceMigrate(t *testing.T) {
	e := newEnvWith(t, pgtest.Setup{Unmigrated: true})
	ctx := e.ctx
	for round := range 6 {
		applied := make([]int, 2)
		for _, err := range race(2, func(i int) (err error) {
			applied[i], err = schema.Migrate(ctx, e.Owner, e.AppLogin)
			return err
		}) {
			want(t, err, nil)
		}
		if applied[0]+applied[1] != 4 || applied[0]*applied[1] != 0 {
			t.Fatalf("round %d: applied %v, want every file once", round, applied)
		}
		checks, err := schema.Verify(ctx, e.Owner, e.AppLogin)
		want(t, err, nil)
		for _, c := range checks {
			if !c.OK {
				t.Fatalf("round %d: not ok: %s", round, c.Name)
			}
		}
		e.sql(`DROP SCHEMA trainer CASCADE`, nil)
	}
}

// capture keeps the statement an operation sends, without running it.
func (e *env) capture(run func(*pgstore.Store) error) statement {
	e.t.Helper()
	c := &recorder{DB: &fakeDB{err: db.NewError("Captured", "", false, nil)}}
	_ = run(e.storeAt(c, func() time.Time { return e.now }))
	sent := c.take()
	if len(sent) != 1 {
		e.t.Fatalf("%d statements", len(sent))
	}
	return sent[0]
}

// replay sends one captured statement whatever it is asked to send, as a resent request does.
type replay struct {
	db.DB
	s statement
}

func (r replay) Query(ctx context.Context, _ string, _ db.Args) ([]db.Row, error) {
	return r.DB.Query(ctx, r.s.sql, r.s.args)
}

// bothBehind holds first uncommitted and sends two calls, committing once each is finished or waiting.
func (e *env) bothBehind(first func(*pgstore.Store) error, call func(i int)) {
	e.t.Helper()
	done := make(chan struct{}, 2)
	err := e.App.InTx(e.ctx, func(q db.Querier) error {
		if err := first(e.storeAt(inTx{q}, func() time.Time { return e.now })); err != nil {
			return err
		}
		for i := range 2 {
			go func() {
				call(i)
				done <- struct{}{}
			}()
		}
		for {
			rows, err := e.Admin.Query(e.ctx, `SELECT CAST(count(*) AS bigint) FROM pg_catalog.pg_stat_activity
				WHERE datname = current_database() AND wait_event_type = 'Lock'`, nil)
			if err != nil {
				return err
			}
			if n, _ := rows[0].Int(0); int(n)+len(done) >= 2 {
				return nil
			}
		}
	})
	if err != nil {
		e.t.Fatalf("held transaction: %v", err)
	}
	<-done
	<-done
}

// The very same request twice at the same moment, as a retry sent while the first is still running: for
// every write, alone and behind a held deletion of the account, only documented results.
func TestRaceIdenticalRequests(t *testing.T) {
	ok, lost, missing := error(nil), pgstore.ErrConditionLost, pgstore.ErrNotFound
	inactive := pgstore.ErrUserNotActive
	const nextDay = 48 * time.Hour
	for _, op := range []struct {
		name         string
		later        time.Duration // when the calls are made
		alone        [2]error      // in either order
		behindDelete [2]error
		// prepare returns the call to make for x, and what it answers besides its error.
		prepare func(e *env, x *subject) func(*pgstore.Store) (string, error)
	}{
		{"FindOrCreateUser", 0, [2]error{ok, ok}, [2]error{ok, ok}, func(e *env, x *subject) func(*pgstore.Store) (string, error) {
			return func(s *pgstore.Store) (string, error) {
				u, err := s.FindOrCreateUser(e.ctx, x.key)
				return u.ID, err
			}
		}},
		{"TouchLastSeen", nextDay, [2]error{ok, ok}, [2]error{ok, ok}, func(e *env, x *subject) func(*pgstore.Store) (string, error) {
			return func(s *pgstore.Store) (string, error) { return "", s.TouchLastSeen(e.ctx, pgstore.User{ID: x.u.ID}) }
		}},
		{"CreateFamily", 0, [2]error{ok, ok}, [2]error{missing, missing}, func(e *env, x *subject) func(*pgstore.Store) (string, error) {
			id := newID()
			return func(s *pgstore.Store) (string, error) {
				_, err := s.CreateFamily(e.ctx, x.u.ID, id, e.now.Add(time.Hour))
				return "", err
			}
		}},
		{"AdvanceFamily", 0, [2]error{ok, lost}, [2]error{lost, lost}, func(e *env, x *subject) func(*pgstore.Store) (string, error) {
			return func(s *pgstore.Store) (string, error) {
				return "", s.AdvanceFamily(e.ctx, x.u.ID, x.f.ID, 1, x.f.ExpiresAt)
			}
		}},
		{"MarkFamilyUsed", 0, [2]error{ok, ok}, [2]error{lost, lost}, func(e *env, x *subject) func(*pgstore.Store) (string, error) {
			return func(s *pgstore.Store) (string, error) { return "", s.MarkFamilyUsed(e.ctx, x.u.ID, x.f.ID, 1) }
		}},
		{"RevokeFamily", 0, [2]error{ok, missing}, [2]error{missing, missing}, func(e *env, x *subject) func(*pgstore.Store) (string, error) {
			return func(s *pgstore.Store) (string, error) { return "", s.RevokeFamily(e.ctx, x.u.ID, x.f.ID) }
		}},
		{"ConsumeNonce", 0, [2]error{ok, lost}, [2]error{ok, lost}, func(e *env, x *subject) func(*pgstore.Store) (string, error) {
			hash := pgstore.NonceHash(sha256.Sum256([]byte(x.u.ID)))
			return func(s *pgstore.Store) (string, error) { return "", s.ConsumeNonce(e.ctx, hash, e.now.Add(time.Minute)) }
		}},
		{"IncrementRate", 0, [2]error{ok, ok}, [2]error{missing, missing}, func(e *env, x *subject) func(*pgstore.Store) (string, error) {
			return func(s *pgstore.Store) (string, error) {
				_, err := s.IncrementRate(e.ctx, x.u.ID)
				return "", err
			}
		}},
		{"PutNew", 0, [2]error{ok, ok}, [2]error{inactive, inactive}, func(e *env, x *subject) func(*pgstore.Store) (string, error) {
			return func(s *pgstore.Store) (string, error) {
				_, err := s.PutNew(e.ctx, x.u.ID, e.now, batch("a", "b"))
				return "", err
			}
		}},
		{"DeleteUser", 0, [2]error{ok, missing}, [2]error{missing, missing}, func(e *env, x *subject) func(*pgstore.Store) (string, error) {
			return func(s *pgstore.Store) (string, error) { return "", s.DeleteUser(e.ctx, x.u.ID) }
		}},
		{"DeleteInactive", nextDay, [2]error{ok, ok}, [2]error{ok, ok}, func(e *env, x *subject) func(*pgstore.Store) (string, error) {
			return func(s *pgstore.Store) (string, error) {
				_, err := s.DeleteInactive(e.ctx, x.u.ID, e.now, e.now, 1000)
				return "", err
			}
		}},
		{"DeleteExpired", nextDay, [2]error{ok, ok}, [2]error{ok, ok}, func(e *env, x *subject) func(*pgstore.Store) (string, error) {
			return func(s *pgstore.Store) (string, error) {
				_, err := s.DeleteExpired(e.ctx, 1000)
				return "", err
			}
		}},
	} {
		t.Run(op.name, func(t *testing.T) {
			e := newEnv(t)
			e.warm()
			for round := range 50 {
				held := round >= 40
				e.now = testNow
				x := e.subject()
				e.now = testNow.Add(op.later)
				call := op.prepare(e, x)
				sent := e.capture(func(s *pgstore.Store) error { _, err := call(s); return err })
				resent := e.storeAt(replay{e.App, sent}, func() time.Time { return e.now })
				var got [2]string
				var errs [2]error
				one := func(i int) { got[i], errs[i] = call(resent) }
				expected := op.alone
				if held {
					expected = op.behindDelete
					e.bothBehind(func(tx *pgstore.Store) error { return tx.DeleteUser(e.ctx, x.u.ID) }, one)
				} else {
					race(2, func(i int) error { one(i); return nil })
				}
				if !(errors.Is(errs[0], expected[0]) && errors.Is(errs[1], expected[1])) &&
					!(errors.Is(errs[0], expected[1]) && errors.Is(errs[1], expected[0])) {
					t.Fatalf("round %d, held %v: %v and %v, want %v", round, held, errs[0], errs[1], expected)
				}
				if got[0] != got[1] || op.name == "FindOrCreateUser" && (got[0] == x.u.ID) == held {
					t.Fatalf("round %d, held %v: the two answers differ, or name the wrong user", round, held)
				}
			}
		})
	}
}

// A sign-in request sent again after its account was deleted cannot bring the old id back.
func TestResentSignInAfterDeletion(t *testing.T) {
	e := newEnv(t)
	key := e.GoogleKey()
	sent := e.capture(func(s *pgstore.Store) error { _, err := s.FindOrCreateUser(e.ctx, key); return err })
	resent := e.storeAt(replay{e.App, sent}, func() time.Time { return e.now })
	first, err := resent.FindOrCreateUser(e.ctx, key)
	want(t, err, nil)
	want(t, e.s.DeleteUser(e.ctx, first.ID), nil)
	second, err := resent.FindOrCreateUser(e.ctx, key)
	want(t, err, nil)
	if second.ID == first.ID || e.held(first.ID) != gone || e.held(second.ID) != (held{users: 1}) {
		t.Fatalf("same id = %v, old %+v", second.ID == first.ID, e.held(first.ID))
	}
}
