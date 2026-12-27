package httpapi

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"log/slog"
	"slices"
	"testing"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/auth"
	"github.com/dodgymike/elastic-trainer/backend/internal/store"
)

const (
	family  = "GetFamily u1/f1"
	mark    = "MarkFamilyUsed u1/f1 5"
	user    = "GetUser u1"
	rate    = "IncrementRate u1"
	touch   = "TouchLastSeen u1"
	record  = "IsDeleted u1"
	handled = "handler u1"
)

var errMarker = errors.New("MARKER-arbitrary")

func calls(c ...string) []string { return c }

func TestSignedIn(t *testing.T) {
	ok := calls(family, user, rate, touch, handled)
	fams := func(r ...familyReply) []familyReply { return r }
	users := func(r ...userReply) []userReply { return r }
	missing := users(userReply{err: store.ErrNotFound})
	deleting := users(userReply{status: store.StatusDeleting})
	unused := fams(familyReply{generation: 5})
	noFamily := fams(familyReply{err: store.ErrNotFound})
	// lost is an unused family whose mark loses its condition, then what the re-read finds.
	lost := func(second familyReply) func(*fakes) {
		return func(f *fakes) {
			f.families, f.markErr = fams(familyReply{generation: 5}, second), store.ErrConditionLost
		}
	}
	gen := func(token int64) func(*fakes) {
		return func(f *fakes) { f.claims.Generation, f.families = token, unused }
	}

	tests := []struct {
		name   string
		set    func(*fakes)
		status int // 204 means the handler ran
		body   string
		calls  []string
		cause  string
	}{
		{name: "current and used", status: 204, calls: ok},
		{name: "current and unused is marked first", set: func(f *fakes) { f.families = unused },
			status: 204, calls: calls(family, mark, user, rate, touch, handled)},
		{name: "previous generation, new pair unused", set: gen(4), status: 204, calls: ok},
		{name: "previous generation, new pair used", set: func(f *fakes) { f.claims.Generation = 4 }, status: 204, calls: ok},
		{name: "two generations behind", set: gen(3), status: 401, body: bodyUnauthorized, calls: calls(family, user)},
		{name: "ahead of the family", set: gen(6), status: 401, body: bodyUnauthorized, calls: calls(family, user)},
		{name: "old generation, deleting", set: func(f *fakes) { gen(3)(f); f.users = deleting },
			status: 401, body: bodyGone, calls: calls(family, user)},

		{name: "no family, active user", set: func(f *fakes) { f.families = noFamily },
			status: 401, body: bodyUnauthorized, calls: calls(family, user)},
		{name: "no family, deleting", set: func(f *fakes) { f.families, f.users = noFamily, deleting },
			status: 401, body: bodyGone, calls: calls(family, user)},
		{name: "no family, no profile, record", set: func(f *fakes) { f.families, f.users, f.deleted = noFamily, missing, true },
			status: 401, body: bodyGone, calls: calls(family, user, record)},
		{name: "no family, no profile, no record", set: func(f *fakes) { f.families, f.users = noFamily, missing },
			status: 401, body: bodyUnauthorized, calls: calls(family, user, record)},
		{name: "no family, record check fails", set: func(f *fakes) {
			f.families, f.users, f.recordErr = noFamily, missing, &store.Error{Op: "IsDeleted", Code: "Boom"}
		}, status: 503, body: bodyUnavailable, calls: calls(family, user, record), cause: "store: IsDeleted: Boom"},
		{name: "record check says true with an error", set: func(f *fakes) {
			f.families, f.users, f.deleted, f.recordErr = noFamily, missing, true, errMarker
		}, status: 503, body: bodyUnavailable, calls: calls(family, user, record), cause: "unknown"},
		{name: "no family, user read fails", set: func(f *fakes) { f.families, f.users = noFamily, users(userReply{err: store.ErrBusy}) },
			status: 503, body: bodyUnavailable, calls: calls(family, user), cause: "store: busy"},
		{name: "family read fails", set: func(f *fakes) { f.families, f.users = fams(familyReply{err: errMarker}), deleting },
			status: 503, body: bodyUnavailable, calls: calls(family), cause: "unknown"},

		{name: "mark finds no family", set: func(f *fakes) { f.families, f.markErr = unused, store.ErrNotFound },
			status: 401, body: bodyUnauthorized, calls: calls(family, mark, user)},
		{name: "mark finds no family, deleting", set: func(f *fakes) {
			f.families, f.markErr, f.users = unused, store.ErrNotFound, deleting
		}, status: 401, body: bodyGone, calls: calls(family, mark, user)},
		{name: "mark busy", set: func(f *fakes) { f.families, f.markErr = unused, store.ErrBusy },
			status: 503, body: bodyUnavailable, calls: calls(family, mark), cause: "store: busy"},
		{name: "mark fails", set: func(f *fakes) { f.families, f.markErr = unused, errMarker },
			status: 503, body: bodyUnavailable, calls: calls(family, mark), cause: "unknown"},

		{name: "lost, now used", set: lost(familyReply{generation: 5, used: true}),
			status: 204, calls: calls(family, mark, family, user, rate, touch, handled)},
		{name: "lost, now previous", set: lost(familyReply{generation: 6}),
			status: 204, calls: calls(family, mark, family, user, rate, touch, handled)},
		{name: "lost, now two behind", set: lost(familyReply{generation: 7}),
			status: 401, body: bodyUnauthorized, calls: calls(family, mark, family, user)},
		{name: "lost, now behind the token", set: lost(familyReply{generation: 4}),
			status: 401, body: bodyUnauthorized, calls: calls(family, mark, family, user)},
		{name: "lost, family gone", set: lost(familyReply{err: store.ErrNotFound}),
			status: 401, body: bodyUnauthorized, calls: calls(family, mark, family, user)},
		{name: "lost, family gone, deleting", set: func(f *fakes) { lost(familyReply{err: store.ErrNotFound})(f); f.users = deleting },
			status: 401, body: bodyGone, calls: calls(family, mark, family, user)},
		{name: "lost, re-read fails", set: lost(familyReply{err: store.ErrBusy}),
			status: 503, body: bodyUnavailable, calls: calls(family, mark, family), cause: "store: busy"},
		{name: "lost, still current and unused", set: lost(familyReply{generation: 5}),
			status: 503, body: bodyUnavailable, calls: calls(family, mark, family), cause: "store: condition lost"},

		{name: "deleting with a family", set: func(f *fakes) { f.users = deleting }, status: 401, body: bodyGone, calls: calls(family, user)},
		{name: "profile missing, no record", set: func(f *fakes) { f.users = missing },
			status: 401, body: bodyUnauthorized, calls: calls(family, user, record)},
		{name: "profile missing, record", set: func(f *fakes) { f.users, f.deleted = missing, true },
			status: 401, body: bodyGone, calls: calls(family, user, record)},
		{name: "profile missing, record check fails", set: func(f *fakes) { f.users, f.recordErr = missing, errMarker },
			status: 503, body: bodyUnavailable, calls: calls(family, user, record), cause: "unknown"},
		{name: "user read fails", set: func(f *fakes) { f.users = users(userReply{err: errMarker}) },
			status: 503, body: bodyUnavailable, calls: calls(family, user), cause: "unknown"},

		{name: "rate count fails", set: func(f *fakes) { f.rateErr = &store.Error{Op: "IncrementRate", Code: "Boom"} },
			status: 503, body: bodyUnavailable, calls: calls(family, user, rate), cause: "store: IncrementRate: Boom"},
		{name: "request 60", set: func(f *fakes) { f.count = 60 }, status: 204, calls: ok},
		{name: "request 61", set: func(f *fakes) { f.count = 61 }, status: 429, body: bodyRateLimited, calls: calls(family, user, rate)},

		{name: "touch finds deleting, profile says so", set: func(f *fakes) {
			f.touchErr, f.users = store.ErrUserDeleting, users(userReply{status: store.StatusActive}, userReply{status: store.StatusDeleting})
		}, status: 401, body: bodyGone, calls: calls(family, user, rate, touch, user)},
		{name: "touch finds deleting, profile then missing with record", set: func(f *fakes) {
			f.touchErr, f.users, f.deleted = store.ErrUserDeleting, users(userReply{status: store.StatusActive}, userReply{err: store.ErrNotFound}), true
		}, status: 401, body: bodyGone, calls: calls(family, user, rate, touch, user, record)},
		{name: "touch finds deleting, no evidence", set: func(f *fakes) { f.touchErr = store.ErrUserDeleting },
			status: 401, body: bodyUnauthorized, calls: calls(family, user, rate, touch, user)},
		{name: "touch finds deleting, user read fails", set: func(f *fakes) {
			f.touchErr, f.users = store.ErrUserDeleting, users(userReply{status: store.StatusActive}, userReply{err: store.ErrBusy})
		}, status: 503, body: bodyUnavailable, calls: calls(family, user, rate, touch, user), cause: "store: busy"},
		{name: "touch finds nothing, record check fails", set: func(f *fakes) {
			f.touchErr, f.users, f.recordErr = store.ErrNotFound, users(userReply{status: store.StatusActive}, userReply{err: store.ErrNotFound}), errMarker
		}, status: 503, body: bodyUnavailable, calls: calls(family, user, rate, touch, user, record), cause: "unknown"},
		{name: "touch finds nothing, profile then missing with record", set: func(f *fakes) {
			f.touchErr, f.users, f.deleted = store.ErrNotFound, users(userReply{status: store.StatusActive}, userReply{err: store.ErrNotFound}), true
		}, status: 401, body: bodyGone, calls: calls(family, user, rate, touch, user, record)},
		{name: "touch finds nothing, no record", set: func(f *fakes) {
			f.touchErr, f.users = store.ErrNotFound, users(userReply{status: store.StatusActive}, userReply{err: store.ErrNotFound})
		}, status: 401, body: bodyUnauthorized, calls: calls(family, user, rate, touch, user, record)},
		{name: "touch busy does not fail the request", set: func(f *fakes) { f.touchErr = store.ErrBusy }, status: 204, calls: ok},
		{name: "touch fails does not fail the request", set: func(f *fakes) { f.touchErr = errMarker }, status: 204, calls: ok},
	}
	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			f := newFakes()
			if tc.set != nil {
				tc.set(f)
			}
			var logs bytes.Buffer
			w := f.probe(&logs, "Bearer tok")
			if w.Code != tc.status || w.Body.String() != tc.body {
				t.Errorf("got %d %s, want %d %s", w.Code, w.Body, tc.status, tc.body)
			}
			if !slices.Equal(f.calls, tc.calls) {
				t.Errorf("calls %q, want %q", f.calls, tc.calls)
			}
			// Nothing but the code tells one refusal from another.
			if tc.status == 401 && len(w.Header()) != 3 {
				t.Errorf("401 headers %v", w.Header())
			}
			if tc.status != 429 {
				checkRetryAfter(t, w, tc.status)
			}
			checkCause(t, &logs, tc.cause)
		})
	}
}

// The store writes at most once a day, so it needs the profile as just read.
func TestTouchGetsTheUserRead(t *testing.T) {
	f := newFakes()
	seen := time.Date(2029, 12, 30, 0, 0, 0, 0, time.UTC)
	f.users = []userReply{{status: store.StatusActive, lastSeen: seen}}
	var logs bytes.Buffer
	f.probe(&logs, "Bearer tok")
	if want := (store.User{ID: "u1", Status: store.StatusActive, LastSeen: seen}); f.touched != want {
		t.Errorf("touched %+v, want %+v", f.touched, want)
	}
}

func TestSignedInUnverifiedTouchesNothing(t *testing.T) {
	for name, headers := range map[string][]string{
		"no header": nil, "two headers": {"Bearer tok", "Bearer tok"}, "basic": {"Basic tok"}, "no scheme": {"tok"},
		"empty token": {"Bearer "}, "scheme only": {"Bearer"}, "bad token": {"Bearer other"}, "two spaces": {"Bearer  tok"},
	} {
		f := newFakes()
		// Were the store consulted, this account would look gone.
		f.users, f.deleted = []userReply{{status: store.StatusDeleting}}, true
		var logs bytes.Buffer
		w := f.probe(&logs, headers...)
		checkReply(t, w, 401, bodyUnauthorized)
		if len(f.calls) != 0 {
			t.Errorf("%s: calls %q", name, f.calls)
		}
		checkCause(t, &logs, "")
	}
	f := newFakes()
	f.verifyErr = fmt.Errorf("MARKER: %w", auth.ErrUnavailable)
	var logs bytes.Buffer
	checkReply(t, f.probe(&logs, "Bearer tok"), 401, bodyUnauthorized)
	if len(f.calls) != 0 {
		t.Errorf("calls %q", f.calls)
	}
}

func TestRateLimitRetryAfter(t *testing.T) {
	minute := time.Date(2030, 1, 2, 3, 4, 0, 0, time.UTC)
	for offset, want := range map[time.Duration]string{
		0: "60", 5 * time.Second: "55", 30 * time.Second: "30",
		59 * time.Second: "1", 59*time.Second + 500*time.Millisecond: "1", 58500 * time.Millisecond: "2",
	} {
		f := newFakes()
		f.count, f.now = 61, minute.Add(offset)
		var logs bytes.Buffer
		w := f.probe(&logs, "Bearer tok")
		if got := w.Header().Get("Retry-After"); w.Code != 429 || got != want {
			t.Errorf("at +%v: %d Retry-After %q, want %s", offset, w.Code, got, want)
		}
	}
}

func TestTouchFailureIsLoggedWithSafeCause(t *testing.T) {
	for _, tc := range []struct {
		err   error
		cause string
	}{{store.ErrBusy, "store: busy"}, {errMarker, "unknown"}} {
		f := newFakes()
		f.touchErr = tc.err
		var logs bytes.Buffer
		f.probe(&logs, "Bearer tok")
		lines := logLines(t, &logs)
		if len(lines) != 2 || lines[0]["level"] != slog.LevelWarn.String() || lines[0]["cause"] != tc.cause ||
			lines[0]["request_id"] != lines[1]["request_id"] {
			t.Errorf("lines %q", logs.String())
		}
		checkCause(t, &logs, "")
	}
}

func TestSafeCauseAllowList(t *testing.T) {
	storeErr := &store.Error{Op: "GetUser", Code: "Throttled", RequestID: "r1"}
	unchecked := fmt.Errorf("%w: sign failed", auth.ErrUnavailable)
	for _, tc := range []struct {
		err  error
		want string
	}{
		{storeErr, "store: GetUser: Throttled (request r1)"},
		{fmt.Errorf("MARKER: %w", storeErr), "store: GetUser: Throttled (request r1)"},
		{fmt.Errorf("MARKER: %w", store.ErrNotFound), "store: not found"},
		{fmt.Errorf("MARKER: %w", store.ErrConditionLost), "store: condition lost"},
		{fmt.Errorf("MARKER: %w", store.ErrUserDeleting), "store: user is being deleted"},
		{fmt.Errorf("MARKER: %w", store.ErrBusy), "store: busy"},
		{fmt.Errorf("MARKER: %w", store.ErrUserNotActive), "store: user is not active"},
		{fmt.Errorf("MARKER: %w", store.ErrInvalid), "store: invalid argument"},
		{unchecked, "could not check: sign failed"},
		{auth.ErrBadToken, "unknown"},
		{context.DeadlineExceeded, "unknown"},
		{errMarker, "unknown"},
	} {
		if got := safeCause(tc.err); got != tc.want {
			t.Errorf("safeCause(%v) = %q, want %q", tc.err, got, tc.want)
		}
	}
}
