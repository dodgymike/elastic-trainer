package session

import (
	"context"
	"errors"
	"testing"

	"github.com/dodgymike/elastic-trainer/backend/internal/auth"
)

// afterLostReply finishes a refresh of a family at 3 that lost a reply; next 0 means the token was a reuse.
func (w *world) afterLostReply(user, id, token string, got auth.Session, err error, retried bool, next int64) {
	w.t.Helper()
	switch {
	case !retried:
		is(w.t, err, ErrUnavailable, got)
		if next == 0 {
			w.refresh(token, ErrSignedOut)
			w.check(user, id, revoked(w.fam(3, false)))
			return
		}
		got = w.refresh(token, nil) // the client's retry
	case next == 0:
		is(w.t, err, ErrSignedOut, got)
		w.check(user, id, revoked(w.fam(3, false)))
		return
	default:
		is(w.t, err, nil)
	}
	w.pair(got, user, id, next)
	w.check(user, id, w.fam(next, false))
	w.pair(w.refresh(got.RefreshToken, nil), user, id, next+1) // and the pair works
}

var retries = map[string]bool{"client retries": true, "client gives up": false}

// The write is applied and its reply lost, inside the storage client.
func TestLostReply(t *testing.T) {
	w := newWorld(t)
	for _, c := range []struct {
		name  string
		token int64 // the family is at 3
		next  int64 // generation of the pair; 0 means reuse, which ends signed out
	}{{"rotate", 3, 4}, {"reuse", 1, 0}} {
		for name, retried := range retries {
			t.Run(c.name+"/"+name, func(t *testing.T) {
				w.t = t
				user, id := w.family(3, false)
				token := w.token(user, id, c.token)
				st, lost := w.be.lossy(t, retried)
				if st == nil {
					t.Skip("this storage client never retries a write")
				}
				got, err := w.service(st).Refresh(context.Background(), token)
				if !lost() {
					t.Fatal("no write was made")
				}
				w.afterLostReply(user, id, token, got, err, retried, c.next)
			})
		}
	}
	// Our own reply is lost: the client still holds the old token.
	t.Run("reply to the client", func(t *testing.T) {
		w.t = t
		user, id := w.family(3, false)
		lost := w.refresh(w.token(user, id, 3), nil)
		got := w.refresh(w.token(user, id, 3), nil)
		w.pair(got, user, id, 4)
		if got.RefreshToken != lost.RefreshToken {
			t.Fatal("a different token on retry")
		}
		w.refresh(got.RefreshToken, nil)
	})
	for name, retried := range retries {
		t.Run("logout/"+name, func(t *testing.T) {
			w.t = t
			user, id := w.family(3, false)
			token := w.token(user, id, 3)
			st, lost := w.be.lossy(t, retried)
			if st == nil {
				t.Skip("this storage client never retries a write")
			}
			var want error
			if !retried {
				want = ErrUnavailable
			}
			is(t, w.service(st).Logout(context.Background(), token), want)
			if !lost() {
				t.Fatal("no write was made")
			}
			w.logout(token)
			w.check(user, id, revoked(w.fam(3, false)))
		})
	}
}

// An unknown outcome that reaches the service: the write happened and the store returns a plain error.
func TestUnknownOutcome(t *testing.T) {
	w := newWorld(t)
	for _, c := range []struct {
		name, call string
		token      int64 // the family is at 3
		next       int64
	}{{"rotate", "AdvanceFamily", 3, 4}, {"reuse", "RevokeFamily", 1, 0}} {
		t.Run(c.name, func(t *testing.T) {
			w.t = t
			user, id := w.family(3, false)
			token := w.token(user, id, c.token)
			h := hook(w.db)
			h.lose[c.call] = leaky(errors.New("reply lost"), token, user, id)
			got, err := w.service(h).Refresh(context.Background(), token)
			w.afterLostReply(user, id, token, got, err, false, c.next)
		})
	}
	t.Run("logout", func(t *testing.T) {
		w.t = t
		user, id := w.family(3, false)
		token := w.token(user, id, 3)
		h := hook(w.db)
		h.lose["RevokeFamily"] = errors.New("reply lost")
		is(t, w.service(h).Logout(context.Background(), token), ErrUnavailable)
		w.check(user, id, revoked(w.fam(3, false)))
		w.logout(token)
	})
}
