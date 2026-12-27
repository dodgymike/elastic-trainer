package session

import (
	"context"
	"sync"
	"testing"

	"github.com/dodgymike/elastic-trainer/backend/internal/auth"
)

// run refreshes token on a service whose store calls set hooks, and requires the outcome.
func (w *world) run(token string, want error, set func(*hooked)) (auth.Session, *hooked) {
	w.t.Helper()
	h := hook(w.db)
	set(h)
	got, err := w.service(h).Refresh(context.Background(), token)
	is(w.t, err, want, got)
	if len(h.before)+len(h.after) != 0 {
		w.t.Fatal("a hook did not run")
	}
	return got, h
}

func TestTwoRefreshesOfOneToken(t *testing.T) {
	w := newWorld(t)
	for _, at := range []struct {
		name string
		set  func(*hooked, func())
	}{
		{"other first", func(h *hooked, f func()) { h.before["GetFamily"] = f }},
		{"other between read and advance", func(h *hooked, f func()) { h.after["GetFamily"] = f }},
		{"other just before advance", func(h *hooked, f func()) { h.before["AdvanceFamily"] = f }},
		{"other after advance", func(h *hooked, f func()) { h.after["AdvanceFamily"] = f }},
	} {
		t.Run(at.name, func(t *testing.T) {
			w.t = t
			user, id := w.family(1, false)
			token := w.token(user, id, 1)
			var other auth.Session
			got, _ := w.run(token, nil, func(h *hooked) { at.set(h, func() { other = w.refresh(token, nil) }) })
			w.pair(got, user, id, 2)
			w.pair(other, user, id, 2)
			if got.RefreshToken != other.RefreshToken {
				t.Fatal("two different refresh tokens")
			}
			w.check(user, id, w.fam(2, false))
		})
		if at.name == "other after advance" {
			continue // the first has already won
		}
		for name, c := range map[string]struct {
			use  func(user, id string, next auth.Session)
			gen  int64 // of the family when it is revoked
			used bool
		}{
			"marked":    {func(u, id string, _ auth.Session) { w.use(u, id, 2) }, 2, true},
			"refreshed": {func(_, _ string, next auth.Session) { w.refresh(next.RefreshToken, nil) }, 3, false},
		} {
			t.Run(at.name+", new pair "+name, func(t *testing.T) {
				w.t = t
				user, id := w.family(1, false)
				token := w.token(user, id, 1)
				w.run(token, ErrSignedOut, func(h *hooked) {
					at.set(h, func() { c.use(user, id, w.refresh(token, nil)) })
				})
				w.check(user, id, revoked(w.fam(c.gen, c.used)))
			})
		}
	}
}

func TestRefreshAgainstFirstUse(t *testing.T) {
	w := newWorld(t)
	t.Run("use before the read revokes", func(t *testing.T) {
		w.t = t
		user, id := w.family(2, false)
		w.run(w.token(user, id, 1), ErrSignedOut, func(h *hooked) {
			h.before["GetFamily"] = func() { w.use(user, id, 2) }
		})
		w.check(user, id, revoked(w.fam(2, true)))
	})
	t.Run("use after the read repeats once", func(t *testing.T) {
		w.t = t
		user, id := w.family(2, false)
		got, _ := w.run(w.token(user, id, 1), nil, func(h *hooked) {
			h.after["GetFamily"] = func() { w.use(user, id, 2) }
		})
		w.pair(got, user, id, 2)
		w.check(user, id, w.fam(2, true))
		w.refresh(w.token(user, id, 1), ErrSignedOut)
		w.check(user, id, revoked(w.fam(2, true)))
	})
	t.Run("new pair refreshed after the read", func(t *testing.T) {
		w.t = t
		user, id := w.family(2, false)
		got, _ := w.run(w.token(user, id, 1), nil, func(h *hooked) {
			h.after["GetFamily"] = func() { w.refresh(w.token(user, id, 2), nil) }
		})
		w.pair(got, user, id, 2) // decided on the earlier read; nothing is rolled back
		w.check(user, id, w.fam(3, false))
	})
	t.Run("new pair refreshed, old one arrives before its advance", func(t *testing.T) {
		w.t = t
		user, id := w.family(2, false)
		got, _ := w.run(w.token(user, id, 2), nil, func(h *hooked) {
			h.before["AdvanceFamily"] = func() { w.pair(w.refresh(w.token(user, id, 1), nil), user, id, 2) }
		})
		w.pair(got, user, id, 3)
		w.check(user, id, w.fam(3, false))
	})
	t.Run("marked used while being refreshed", func(t *testing.T) {
		w.t = t
		user, id := w.family(2, false)
		w.run(w.token(user, id, 2), nil, func(h *hooked) {
			h.before["AdvanceFamily"] = func() { w.use(user, id, 2) }
		})
		w.check(user, id, w.fam(3, false))
	})
	for name, point := range map[string]string{"reuse revokes before the advance": "AdvanceFamily", "reuse revokes before the read": "GetFamily"} {
		t.Run(name, func(t *testing.T) {
			w.t = t
			user, id := w.family(3, false)
			w.run(w.token(user, id, 3), ErrSignedOut, func(h *hooked) {
				h.before[point] = func() { w.refresh(w.token(user, id, 1), ErrSignedOut) }
			})
			w.check(user, id, revoked(w.fam(3, false)))
		})
	}
	t.Run("family advances before reuse revokes it", func(t *testing.T) {
		w.t = t
		user, id := w.family(3, false)
		w.run(w.token(user, id, 1), ErrSignedOut, func(h *hooked) {
			h.before["RevokeFamily"] = func() { w.refresh(w.token(user, id, 3), nil) }
		})
		w.check(user, id, revoked(w.fam(4, false)))
	})
}

func TestRefreshAgainstLogout(t *testing.T) {
	w := newWorld(t)
	for _, c := range []struct {
		name, call string
		after      bool
		token      int64
		want       error
		left       int64 // generation of the revoked family
	}{
		{"before the read", "GetFamily", false, 3, ErrSignedOut, 3},
		{"between read and advance", "AdvanceFamily", false, 3, ErrSignedOut, 3},
		{"after the advance", "AdvanceFamily", true, 3, nil, 4},
		{"repeat, before the read", "GetFamily", false, 2, ErrSignedOut, 3},
		{"repeat, after the read", "GetFamily", true, 2, nil, 3},
		{"reuse, before the revoke", "RevokeFamily", false, 1, ErrSignedOut, 3},
	} {
		t.Run("logout "+c.name, func(t *testing.T) {
			w.t = t
			user, id := w.family(3, false)
			got, _ := w.run(w.token(user, id, c.token), c.want, func(h *hooked) {
				m := h.before
				if c.after {
					m = h.after
				}
				m[c.call] = func() { w.logout(w.token(user, id, 3)) }
			})
			w.check(user, id, revoked(w.fam(c.left, false)))
			if c.want == nil { // the pair is dead on arrival
				w.refresh(got.RefreshToken, ErrSignedOut)
			}
		})
	}
	// The other way round: the refresh happens inside the logout.
	for name, after := range map[string]bool{"refresh before the revoke": false, "refresh after the revoke": true} {
		t.Run(name, func(t *testing.T) {
			w.t = t
			user, id := w.family(3, false)
			h := hook(w.db)
			m, want, left := h.before, error(nil), int64(4)
			if after {
				m, want, left = h.after, ErrSignedOut, 3
			}
			m["RevokeFamily"] = func() { w.refresh(w.token(user, id, 3), want) }
			is(t, w.service(h).Logout(context.Background(), w.token(user, id, 3)), nil)
			w.check(user, id, revoked(w.fam(left, false)))
		})
	}
}

// The account is deleted before each of the service's store calls, for current, previous and older tokens.
func TestRefreshAgainstDeletion(t *testing.T) {
	w := newWorld(t)
	for _, p := range paths {
		setup := func() (user, id, token string) {
			user = w.user()
			id = newID()
			if !p.noFamily {
				id = w.put(user, w.fam(3, false))
			}
			return user, id, w.token(user, id, p.gen)
		}
		for i, call := range p.calls {
			t.Run(p.name+", before "+call, func(t *testing.T) {
				w.t = t
				user, id, token := setup()
				_, h := w.run(token, ErrAccountGone, func(h *hooked) {
					h.each = func(j int) {
						if j == i {
							w.delete(user)
						}
					}
				})
				if len(h.calls) <= i {
					t.Fatalf("the deletion point was not reached: %v", h.calls)
				}
				w.check(user, id, stored{})
				w.holds(user, false, 0)
				w.refresh(token, ErrAccountGone) // and from then on
				w.logout(token)
				w.holds(user, false, 0)
			})
		}
		// After the deciding call the reply already stands; nothing comes back.
		if p.want != nil {
			continue
		}
		t.Run(p.name+", after the last call", func(t *testing.T) {
			w.t = t
			user, _, token := setup()
			got, _ := w.run(token, nil, func(h *hooked) {
				h.after[p.calls[len(p.calls)-1]] = func() { w.delete(user) }
			})
			w.refresh(got.RefreshToken, ErrAccountGone)
			w.holds(user, false, 0)
		})
	}
}

func TestConcurrentRefreshes(t *testing.T) {
	w := newWorld(t)
	user, id := w.family(1, false)
	token := w.token(user, id, 1)
	got := make([]auth.Session, 8)
	errs := make([]error, len(got))
	var wg sync.WaitGroup
	for i := range got {
		wg.Go(func() { got[i], errs[i] = w.svc.Refresh(context.Background(), token) })
	}
	wg.Wait()
	for i := range got {
		is(t, errs[i], nil)
		w.pair(got[i], user, id, 2)
	}
	w.check(user, id, w.fam(2, false))
}
