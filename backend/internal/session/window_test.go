package session

import (
	"context"
	"testing"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
)

// The previous generation is repeated up to and including 48 hours after the advance, while the new pair is
// unused. After that it is a reuse. The current generation works either way.
func TestPreviousGenerationWindow(t *testing.T) {
	w := newWorld(t)
	if previousWindow != 48*time.Hour {
		t.Fatal("the window is", previousWindow)
	}
	start := w.now
	for name, make := range map[string]func() (user, id string){
		"advanced here": func() (string, string) {
			user, id := w.family(2, true)
			w.refresh(w.token(user, id, 2), nil)
			return user, id
		},
		// A build from before advanced_at leaves the time of sign-in or of the migration, long ago here.
		"advanced by the build before": func() (string, string) {
			f := w.fam(3, false)
			f.created = w.now.Add(-100 * day).Unix()
			f.advanced = w.now.Add(-50 * day).Unix()
			user := w.user()
			return user, w.put(user, f)
		},
		// Its last advance was long ago, and its window counts from the migration.
		"there at the migration": func() (string, string) {
			f := w.fam(3, false)
			f.created, f.expires = w.now.Add(-100*day).Unix(), w.now.Add(10*day).Unix()
			user := w.user()
			return user, w.put(user, f)
		},
		// The expiry stops at the end of the year, so only the stored time says when it advanced.
		"near the end of the year": func() (string, string) {
			f := w.fam(3, false)
			f.created, f.expires = w.now.Add(-year+5*day).Unix(), w.now.Add(5*day).Unix()
			user := w.user()
			return user, w.put(user, f)
		},
	} {
		for _, c := range []struct {
			name string
			age  time.Duration
			want error
		}{
			{"at once", 0, nil},
			{"just before", 48*time.Hour - time.Second, nil},
			{"at 48 hours", 48 * time.Hour, nil},
			{"just after", 48*time.Hour + time.Second, ErrSignedOut},
			{"a day after", 72 * time.Hour, ErrSignedOut},
			// Another function's clock was a few seconds ahead when it wrote the time.
			{"a clock behind", -5 * time.Second, nil},
		} {
			t.Run(name+"/"+c.name, func(t *testing.T) {
				w.t, w.now = t, start
				user, id := make()
				before := w.be.readFamily(t, user, id)
				w.now = start.Add(c.age)
				got := w.refresh(w.token(user, id, 2), c.want)
				if c.want != nil {
					w.check(user, id, revoked(before))
					w.refresh(w.token(user, id, 3), ErrSignedOut)
					return
				}
				w.pair(got, user, id, 3)
				w.check(user, id, before) // a repeat moves nothing, so the window does not start again
				w.pair(w.refresh(got.RefreshToken, nil), user, id, 4)
			})
		}
		t.Run(name+"/the current one after the window", func(t *testing.T) {
			w.t, w.now = t, start
			user, id := make()
			w.now = start.Add(72 * time.Hour)
			w.pair(w.refresh(w.token(user, id, 3), nil), user, id, 4)
		})
	}
}

// The database client sends an advance again, hours after it succeeded: the window still counts from the first.
func TestRepeatedAdvanceKeepsTheWindow(t *testing.T) {
	w := newWorld(t)
	user, id := w.family(1, false)
	w.refresh(w.token(user, id, 1), nil)
	before := w.fam(2, false)
	w.now = w.now.Add(40 * time.Hour)
	if err := w.db.AdvanceFamily(context.Background(), user, id, 1, w.now.Add(idle)); err != pgstore.ErrConditionLost {
		t.Fatal(err)
	}
	w.check(user, id, before)
	w.now = w.now.Add(8*time.Hour + time.Second)
	w.refresh(w.token(user, id, 1), ErrSignedOut)
	w.check(user, id, revoked(before))
}
