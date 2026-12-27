package session

import (
	"context"
	"testing"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/auth"
	"github.com/dodgymike/elastic-trainer/backend/internal/auth/localkeys"
)

func TestRules(t *testing.T) {
	w := newWorld(t)
	const (
		unchanged = iota
		advanced
		ended
	)
	for _, c := range []struct {
		rule   string
		stored int64 // family generation
		used   bool
		token  int64
		want   error
		after  int
	}{
		{"b first", 1, false, 1, nil, advanced},
		{"b unused", 5, false, 5, nil, advanced},
		{"b used", 5, true, 5, nil, advanced},
		{"c", 2, false, 1, nil, unchanged},
		{"c later", 6, false, 5, nil, unchanged},
		{"d previous used", 6, true, 5, ErrSignedOut, ended},
		{"d two behind unused", 6, false, 4, ErrSignedOut, ended},
		{"d two behind used", 6, true, 4, ErrSignedOut, ended},
		{"d far behind unused", 6, false, 1, ErrSignedOut, ended},
		{"d far behind used", 6, true, 1, ErrSignedOut, ended},
		{"ahead of the record", 5, false, 6, ErrSignedOut, ended},
		{"far ahead", 5, true, 60, ErrSignedOut, ended},
	} {
		t.Run(c.rule, func(t *testing.T) {
			w.t = t
			user, id := w.family(c.stored, c.used)
			other := w.put(user, w.fam(c.stored, c.used))
			before := w.fam(c.stored, c.used)
			w.now = w.now.Add(time.Hour)
			got := w.refresh(w.token(user, id, c.token), c.want)
			switch c.after {
			case advanced:
				w.pair(got, user, id, c.stored+1)
				w.check(user, id, stored{gen: c.stored + 1, created: before.created, expires: w.now.Add(idle).Unix(), advanced: w.now.Unix()})
			case unchanged:
				w.pair(got, user, id, c.stored)
				w.check(user, id, before)
			case ended:
				w.check(user, id, revoked(before))
			}
			w.check(user, other, before) // only the token's own family is touched
		})
	}
}

func TestRuleAChangesNothing(t *testing.T) {
	w := newWorld(t)
	user, id := w.family(3, false)
	expired := w.fam(3, false)
	expired.created, expired.expires = w.now.Add(-idle).Unix(), w.now.Unix()
	old := w.put(user, expired)
	unknown := newID()
	tokens := badTokens(w.rig, user, id)
	tokens["unknown family"] = w.token(user, unknown, 3)
	tokens["unknown user"] = w.token(newID(), id, 3)
	tokens["ids never issued"] = w.token("someone", "something", 3)
	for _, gen := range []int64{1, 2, 3, 4} {
		tokens["expired family, generation "+string('0'+rune(gen))] = w.token(user, old, gen)
	}
	for name, token := range tokens {
		t.Run(name, func(t *testing.T) {
			w.t = t
			w.refresh(token, ErrSignedOut)
			w.logout(w.token(user, unknown, 1))
			w.check(user, id, w.fam(3, false))
			w.check(user, old, expired)
			w.check(user, unknown, stored{})
			w.holds(user, true, 2)
		})
	}
	w.t = t
	// An id we never issue has no family to log out of.
	w.logout(w.token("someone", "something", 3))
}

// Rule c repeats the same token; rule e ends that, whichever way the new pair was first used.
func TestRuleE(t *testing.T) {
	w := newWorld(t)
	// use returns the record it leaves, given the one before it.
	for name, use := range map[string]func(user, id string, next auth.Session, f stored) stored{
		"marked used": func(user, id string, _ auth.Session, f stored) stored {
			w.use(user, id, 2)
			f.used = true
			return f
		},
		"refreshed": func(_, _ string, next auth.Session, f stored) stored {
			w.refresh(next.RefreshToken, nil)
			f.gen, f.expires, f.advanced = 3, w.now.Add(idle).Unix(), w.now.Unix()
			return f
		},
	} {
		t.Run(name, func(t *testing.T) {
			w.t = t
			user, id := w.family(1, false)
			first := w.token(user, id, 1)
			next := w.refresh(first, nil)
			after := w.fam(2, false)
			for range 3 { // however often the reply is lost
				w.now = w.now.Add(day / 2)
				again := w.refresh(first, nil)
				w.pair(again, user, id, 2)
				if again.RefreshToken != next.RefreshToken {
					t.Fatal("rule c gave a different refresh token")
				}
				w.check(user, id, after) // and does not extend the expiry
			}
			last := use(user, id, next, after)
			w.refresh(first, ErrSignedOut)
			w.check(user, id, revoked(last))
			w.refresh(next.RefreshToken, ErrSignedOut)
			w.check(user, id, revoked(last))
		})
	}
}

func TestLifetimes(t *testing.T) {
	w := newWorld(t)
	user := w.user()
	for _, c := range []struct {
		name          string
		age           time.Duration // since sign-in
		left          time.Duration // until the stored expiry
		want          error
		newExpiryFrom time.Duration // expected new expiry, from now
	}{
		{"idle, last second", idle - time.Second, time.Second, nil, idle},
		{"idle, on the dot", idle, 0, ErrSignedOut, 0},
		{"idle, after", idle + time.Second, -time.Second, ErrSignedOut, 0},
		{"crossover, one second before", year - idle - time.Second, idle, nil, idle},
		{"crossover", year - idle, idle, nil, idle},
		// The new expiry stops at the year's end, but a stored later one never moves earlier.
		{"crossover, one second after", year - idle + time.Second, idle, nil, idle},
		{"crossover, one second after, short expiry", year - idle + time.Second, time.Hour, nil, idle - time.Second},
		{"year, last second", year - time.Second, time.Second, nil, time.Second},
		// The stored expiry is wrongly later here: the service's own limit must hold.
		{"year, on the dot", year, day, ErrSignedOut, 0},
		{"year, after", year + time.Second, day, ErrSignedOut, 0},
	} {
		t.Run(c.name, func(t *testing.T) {
			w.t = t
			f := stored{gen: 3, created: w.now.Add(-c.age).Unix(), expires: w.now.Add(c.left).Unix()}
			id := w.put(user, f)
			got := w.refresh(w.token(user, id, 3), c.want)
			if c.want != nil {
				w.refresh(w.token(user, id, 2), c.want) // no repeat either
				w.refresh(w.token(user, id, 1), c.want) // and nothing revoked
				w.check(user, id, f)
				w.logout(w.token(user, id, 3))
				w.check(user, id, revoked(f))
				return
			}
			w.pair(got, user, id, 4)
			w.check(user, id, stored{gen: 4, created: f.created, expires: w.now.Add(c.newExpiryFrom).Unix(), advanced: w.now.Unix()})
		})
	}
}

// Refreshing for ever cannot take a family past 365 days, and the 60 idle days apply after each step.
func TestChainEndsAfterAYear(t *testing.T) {
	w := newWorld(t)
	user, id := w.family(1, false)
	start := w.now
	end := start.Add(year)
	token, gen, expires := w.token(user, id, 1), int64(1), start.Add(idle)
	for {
		at := expires.Add(-time.Second)
		if !at.After(w.now) {
			break
		}
		w.now = at
		token = w.refresh(token, nil).RefreshToken
		gen++
		if expires = w.now.Add(idle); end.Before(expires) {
			expires = end
		}
		w.check(user, id, stored{gen: gen, created: start.Unix(), expires: expires.Unix(), advanced: w.now.Unix()})
		if gen > 20 {
			t.Fatal("the chain did not end")
		}
	}
	if !w.now.Equal(end.Add(-time.Second)) || gen != 8 {
		t.Fatalf("chain ended at generation %d, %v after sign-in", gen, w.now.Sub(start))
	}
	w.now = end
	w.refresh(token, ErrSignedOut)
}

func TestMaxGeneration(t *testing.T) {
	w := newWorld(t)
	const last = auth.MaxGeneration
	user, id := w.family(last-1, false)
	before := w.token(user, id, last-1)
	got := w.refresh(before, nil)
	w.pair(got, user, id, last)
	w.check(user, id, w.fam(last, false))
	w.pair(w.refresh(before, nil), user, id, last)
	w.refresh(got.RefreshToken, ErrSignedOut)
	w.check(user, id, revoked(w.fam(last, false)))
}

func TestKeyRotation(t *testing.T) {
	w := newWorld(t)
	user, id := w.family(1, false)
	first := w.token(user, id, 1)
	text := w.refresh(first, nil).RefreshToken // under the old key
	next := must(localkeys.NewMAC())
	both, only := w.service(w.db, next, w.mac), w.service(w.db, next)
	ctx := context.Background()

	again, err := both.Refresh(ctx, first)
	is(t, err, nil)
	if _, err := w.verifier.Verify(again.AccessToken); err != nil {
		t.Fatal(err)
	}
	claims, err := auth.VerifyRefreshToken(ctx, must(auth.NewMACKeys(next)), again.RefreshToken)
	if err != nil || claims != (auth.RefreshClaims{UserID: user, FamilyID: id, Generation: 2}) || again.RefreshToken == text {
		t.Fatalf("repeated token is not generation 2 under the new key: %+v, %v", claims, err)
	}
	w.check(user, id, w.fam(2, false))

	// Retired: the old text is refused and the family untouched.
	got, err := only.Refresh(ctx, text)
	is(t, err, ErrSignedOut, got)
	is(t, only.Logout(ctx, text), nil)
	w.check(user, id, w.fam(2, false))

	// While the old key is accepted, the old text works, both as current and then as previous.
	a, err := both.Refresh(ctx, text)
	is(t, err, nil)
	w.check(user, id, w.fam(3, false))
	b, err := both.Refresh(ctx, text)
	is(t, err, nil)
	if a.RefreshToken != b.RefreshToken {
		t.Fatal("rule c gave a different token")
	}
	// The new text works with only the new key.
	_, err = only.Refresh(ctx, a.RefreshToken)
	is(t, err, nil)
	w.check(user, id, w.fam(4, false))
}

func TestAccountRefusals(t *testing.T) {
	w := newWorld(t)
	gone := [3]error{ErrAccountGone, ErrAccountGone, ErrAccountGone}
	for _, c := range []struct {
		name     string
		deleted  bool
		noFamily bool
		want     [3]error // older, previous, current
	}{
		{"deleted", true, false, gone},
		{"family missing, no record", false, true, [3]error{ErrSignedOut, ErrSignedOut, ErrSignedOut}},
		{"live", false, false, [3]error{ErrSignedOut, nil, nil}},
	} {
		for i, token := range []string{"older", "previous", "current"} {
			t.Run(c.name+"/"+token, func(t *testing.T) {
				w.t = t
				user := w.user()
				id := newID()
				if !c.noFamily {
					id = w.put(user, w.fam(3, false))
				}
				if c.deleted {
					w.delete(user)
				}
				w.refresh(w.token(user, id, int64(i+1)), c.want[i])
				switch {
				case c.deleted:
					w.holds(user, false, 0) // nothing comes back
				case c.noFamily:
					w.holds(user, true, 0)
				}
			})
		}
	}
}

// A bad MAC learns nothing about the account: the store is not called at all.
func TestBadMACForDeletedAccount(t *testing.T) {
	w := newWorld(t)
	user, id := w.family(3, false)
	w.delete(user)
	for name, token := range badTokens(w.rig, user, id) {
		h := hook(w.db)
		got, err := w.service(h).Refresh(context.Background(), token)
		t.Log(name)
		is(t, err, ErrSignedOut, got)
		is(t, w.service(h).Logout(context.Background(), token), nil)
		h.called(t)
	}
}

func TestLogout(t *testing.T) {
	w := newWorld(t)
	for _, c := range []struct {
		name    string
		token   int64
		deleted bool
		f       func() stored
	}{
		{"current", 4, false, nil},
		{"previous", 3, false, nil},
		{"old", 1, false, nil},
		{"ahead", 9, false, nil},
		{"expired", 4, false, func() stored {
			return stored{gen: 4, created: w.now.Add(-year - day).Unix(), expires: w.now.Unix() - 1}
		}},
		{"deleted account", 4, true, nil},
	} {
		t.Run(c.name, func(t *testing.T) {
			w.t = t
			user := w.user()
			f := w.fam(4, false)
			if c.f != nil {
				f = c.f()
			}
			id := w.put(user, f)
			other := w.put(user, w.fam(4, false))
			if c.deleted {
				w.delete(user)
			}
			h := hook(w.db)
			is(t, w.service(h).Logout(context.Background(), w.token(user, id, c.token)), nil)
			h.called(t, "RevokeFamily") // no account state is read
			left := revoked(f)
			if c.deleted {
				left = stored{} // the row went with the account
				w.holds(user, false, 0)
			} else {
				w.check(user, other, w.fam(4, false))
			}
			w.check(user, id, left)
			w.logout(w.token(user, id, c.token)) // repeated
			w.check(user, id, left)
		})
	}
}

// Once signed out, by logout or by reuse, neither generation that used to work does, and it is never account_gone.
func TestSignedOutFamilyStaysSignedOut(t *testing.T) {
	w := newWorld(t)
	for name, end := range map[string]func(user, id string){
		"logout": func(user, id string) { w.logout(w.token(user, id, 3)) },
		"reuse":  func(user, id string) { w.refresh(w.token(user, id, 1), ErrSignedOut) },
	} {
		t.Run(name, func(t *testing.T) {
			w.t = t
			user, id := w.family(3, false) // unused, so 2 would repeat and 3 would rotate
			end(user, id)
			for _, gen := range []int64{3, 2, 3} {
				w.refresh(w.token(user, id, gen), ErrSignedOut)
			}
			w.check(user, id, revoked(w.fam(3, false)))
		})
	}
}

// A real store whose context is cancelled leaves the family, for both operations.
func TestCancelledContext(t *testing.T) {
	w := newWorld(t)
	user, id := w.family(3, false)
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	for _, gen := range []int64{1, 2, 3} {
		got, err := w.svc.Refresh(ctx, w.token(user, id, gen))
		is(t, err, ErrUnavailable, got)
	}
	is(t, w.svc.Logout(ctx, w.token(user, id, 3)), ErrUnavailable)
	w.check(user, id, w.fam(3, false))
}
