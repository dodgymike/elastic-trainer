package httpapi

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"log/slog"
	"slices"
	"testing"
	"testing/iotest"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/auth"
	"github.com/dodgymike/elastic-trainer/backend/internal/auth/localkeys"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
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
	ok := calls(family, rate, user, touch, handled)
	fams := func(r ...familyReply) []familyReply { return r }
	users := func(r ...userReply) []userReply { return r }
	missing := users(userReply{err: pgstore.ErrNotFound})
	unused := fams(familyReply{generation: 5})
	noFamily := fams(familyReply{err: pgstore.ErrNotFound})
	// lost is an unused family whose mark loses its condition, then what the re-read finds.
	lost := func(second familyReply) func(*fakes) {
		return func(f *fakes) {
			f.families, f.markErr = fams(familyReply{generation: 5}, second), pgstore.ErrConditionLost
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
			status: 204, calls: calls(family, mark, rate, user, touch, handled)},
		{name: "previous generation, new pair unused", set: gen(4), status: 204, calls: ok},
		{name: "previous generation, new pair used", set: func(f *fakes) { f.claims.Generation = 4 }, status: 204, calls: ok},
		{name: "two generations behind", set: gen(3), status: 401, body: bodyUnauthorized, calls: calls(family, record)},
		{name: "ahead of the family", set: gen(6), status: 401, body: bodyUnauthorized, calls: calls(family, record)},
		{name: "old generation, deleted", set: func(f *fakes) { gen(3)(f); f.deleted = true },
			status: 401, body: bodyGone, calls: calls(family, record)},

		{name: "no family, record", set: func(f *fakes) { f.families, f.deleted = noFamily, true },
			status: 401, body: bodyGone, calls: calls(family, record)},
		{name: "no family, no record", set: func(f *fakes) { f.families = noFamily },
			status: 401, body: bodyUnauthorized, calls: calls(family, record)},
		{name: "no family, record check fails", set: func(f *fakes) {
			f.families, f.recordErr = noFamily, &pgstore.Error{Op: "IsDeleted", Code: "Boom"}
		}, status: 503, body: bodyUnavailable, calls: calls(family, record), cause: "pgstore: IsDeleted: Boom"},
		{name: "record check says true with an error", set: func(f *fakes) {
			f.families, f.deleted, f.recordErr = noFamily, true, errMarker
		}, status: 503, body: bodyUnavailable, calls: calls(family, record), cause: "unknown"},
		{name: "family read fails", set: func(f *fakes) { f.families, f.deleted = fams(familyReply{err: errMarker}), true },
			status: 503, body: bodyUnavailable, calls: calls(family), cause: "unknown"},

		{name: "mark finds no family", set: func(f *fakes) { f.families, f.markErr = unused, pgstore.ErrNotFound },
			status: 401, body: bodyUnauthorized, calls: calls(family, mark, record)},
		{name: "mark finds no family, deleted", set: func(f *fakes) {
			f.families, f.markErr, f.deleted = unused, pgstore.ErrNotFound, true
		}, status: 401, body: bodyGone, calls: calls(family, mark, record)},
		{name: "mark busy", set: func(f *fakes) { f.families, f.markErr = unused, pgstore.ErrBusy },
			status: 503, body: bodyUnavailable, calls: calls(family, mark), cause: "pgstore: busy"},
		{name: "mark fails", set: func(f *fakes) { f.families, f.markErr = unused, errMarker },
			status: 503, body: bodyUnavailable, calls: calls(family, mark), cause: "unknown"},

		{name: "lost, now used", set: lost(familyReply{generation: 5, used: true}),
			status: 204, calls: calls(family, mark, family, rate, user, touch, handled)},
		{name: "lost, now previous", set: lost(familyReply{generation: 6}),
			status: 204, calls: calls(family, mark, family, rate, user, touch, handled)},
		{name: "lost, now two behind", set: lost(familyReply{generation: 7}),
			status: 401, body: bodyUnauthorized, calls: calls(family, mark, family, record)},
		{name: "lost, now behind the token", set: lost(familyReply{generation: 4}),
			status: 401, body: bodyUnauthorized, calls: calls(family, mark, family, record)},
		{name: "lost, family gone", set: lost(familyReply{err: pgstore.ErrNotFound}),
			status: 401, body: bodyUnauthorized, calls: calls(family, mark, family, record)},
		{name: "lost, family gone, deleted", set: func(f *fakes) { lost(familyReply{err: pgstore.ErrNotFound})(f); f.deleted = true },
			status: 401, body: bodyGone, calls: calls(family, mark, family, record)},
		{name: "lost, re-read fails", set: lost(familyReply{err: pgstore.ErrBusy}),
			status: 503, body: bodyUnavailable, calls: calls(family, mark, family), cause: "pgstore: busy"},
		{name: "lost, still current and unused", set: lost(familyReply{generation: 5}),
			status: 503, body: bodyUnavailable, calls: calls(family, mark, family), cause: "pgstore: condition lost"},

		{name: "profile missing, no record", set: func(f *fakes) { f.users = missing },
			status: 401, body: bodyUnauthorized, calls: calls(family, rate, user, record)},
		{name: "profile missing, record", set: func(f *fakes) { f.users, f.deleted = missing, true },
			status: 401, body: bodyGone, calls: calls(family, rate, user, record)},
		{name: "profile missing, record check fails", set: func(f *fakes) { f.users, f.recordErr = missing, errMarker },
			status: 503, body: bodyUnavailable, calls: calls(family, rate, user, record), cause: "unknown"},
		{name: "user read fails", set: func(f *fakes) { f.users = users(userReply{err: errMarker}) },
			status: 503, body: bodyUnavailable, calls: calls(family, rate, user), cause: "unknown"},

		{name: "rate count fails", set: func(f *fakes) { f.rateErr = &pgstore.Error{Op: "IncrementRate", Code: "Boom"} },
			status: 503, body: bodyUnavailable, calls: calls(family, rate), cause: "pgstore: IncrementRate: Boom"},
		{name: "rate finds no user, record", set: func(f *fakes) { f.rateErr, f.deleted = pgstore.ErrNotFound, true },
			status: 401, body: bodyGone, calls: calls(family, rate, record)},
		{name: "rate finds no user, no record", set: func(f *fakes) { f.rateErr = pgstore.ErrNotFound },
			status: 401, body: bodyUnauthorized, calls: calls(family, rate, record)},
		{name: "request 60", set: func(f *fakes) { f.count = 60 }, status: 204, calls: ok},
		{name: "request 61", set: func(f *fakes) { f.count = 61 }, status: 429, body: bodyRateLimited, calls: calls(family, rate)},
		{name: "request 61, pair unused", set: func(f *fakes) { f.count, f.families = 61, unused },
			status: 429, body: bodyRateLimited, calls: calls(family, mark, rate)},
		{name: "request 61, lost, now used", set: func(f *fakes) { lost(familyReply{generation: 5, used: true})(f); f.count = 61 },
			status: 429, body: bodyRateLimited, calls: calls(family, mark, family, rate)},
		{name: "request 61, no family", set: func(f *fakes) { f.count, f.families = 61, noFamily },
			status: 401, body: bodyUnauthorized, calls: calls(family, record)},

		{name: "touch finds nothing, record check fails", set: func(f *fakes) { f.touchErr, f.recordErr = pgstore.ErrNotFound, errMarker },
			status: 503, body: bodyUnavailable, calls: calls(family, rate, user, touch, record), cause: "unknown"},
		{name: "touch finds nothing, record", set: func(f *fakes) { f.touchErr, f.deleted = pgstore.ErrNotFound, true },
			status: 401, body: bodyGone, calls: calls(family, rate, user, touch, record)},
		{name: "touch finds nothing, no record", set: func(f *fakes) { f.touchErr = pgstore.ErrNotFound },
			status: 401, body: bodyUnauthorized, calls: calls(family, rate, user, touch, record)},
		{name: "touch busy does not fail the request", set: func(f *fakes) { f.touchErr = pgstore.ErrBusy }, status: 204, calls: ok},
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
	f.users = []userReply{{lastSeen: seen}}
	var logs bytes.Buffer
	f.probe(&logs, "Bearer tok")
	if want := (pgstore.User{ID: "u1", LastSeen: seen}); f.touched != want {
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
		f.users, f.deleted = []userReply{{err: pgstore.ErrNotFound}}, true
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
	}{{pgstore.ErrBusy, "pgstore: busy"}, {errMarker, "unknown"}} {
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
	storeErr := &pgstore.Error{Op: "GetUser", Code: "Throttled", RequestID: "r1"}
	for _, tc := range []struct {
		err  error
		want string
	}{
		{storeErr, "pgstore: GetUser: Throttled (request r1)"},
		{fmt.Errorf("MARKER: %w", storeErr), "pgstore: GetUser: Throttled (request r1)"},
		{fmt.Errorf("MARKER: %w", pgstore.ErrNotFound), "pgstore: not found"},
		{fmt.Errorf("MARKER: %w", pgstore.ErrConditionLost), "pgstore: condition lost"},
		{fmt.Errorf("MARKER: %w", pgstore.ErrBusy), "pgstore: busy"},
		{fmt.Errorf("MARKER: %w", pgstore.ErrUserNotActive), "pgstore: user is not active"},
		{fmt.Errorf("MARKER: %w", pgstore.ErrInvalid), "pgstore: invalid argument"},
		// Only auth's own text is kept, not what wraps it.
		{fmt.Errorf("MARKER: %w", authFault(t)), "could not check: no randomness"},
		{fmt.Errorf("%w: MARKER", auth.ErrUnavailable), "unknown"},
		{auth.ErrBadToken, "unknown"},
		{context.DeadlineExceeded, "unknown"},
		{errMarker, "unknown"},
	} {
		if got := safeCause(tc.err); got != tc.want {
			t.Errorf("safeCause(%v) = %q, want %q", tc.err, got, tc.want)
		}
	}
}

// authFault is an error of package auth's own making.
func authFault(t *testing.T) error {
	t.Helper()
	mac, err := localkeys.NewMAC()
	if err != nil {
		t.Fatal(err)
	}
	keys, err := auth.NewMACKeys(mac)
	if err != nil {
		t.Fatal(err)
	}
	nonces, err := auth.NewNonces(keys, time.Now, iotest.ErrReader(errMarker))
	if err != nil {
		t.Fatal(err)
	}
	_, _, err = nonces.Issue(context.Background())
	return err
}

// A touch that never answers is cut off, by its own limit or the request's end, and the request goes on.
func TestHungTouch(t *testing.T) {
	// The longer of the two limits only stops a broken touch from hanging the run.
	const long, prompt = 10 * time.Second, 5 * time.Second
	for _, tc := range []struct {
		name                     string
		touchTimeout, requestFor time.Duration
	}{
		{"own limit", time.Millisecond, long},
		{"request ends", long, 5 * time.Millisecond},
	} {
		for _, path := range []string{"/v1/results", "/v1/auth/refresh"} {
			f := newFakes()
			f.hang = true
			var logs bytes.Buffer
			h := f.api(&logs)
			h.(*api).touchTimeout = tc.touchTimeout
			body := oneResult
			if path == "/v1/auth/refresh" {
				body = `{"refreshToken":"r"}`
			}
			ctx, cancel := context.WithTimeout(t.Context(), tc.requestFor)
			defer cancel()
			start := time.Now()
			w := serve(h, request("POST", path, body).WithContext(ctx))
			if took := time.Since(start); w.Code != 200 || took >= prompt {
				t.Errorf("%s, %s: %d %s after %v", tc.name, path, w.Code, w.Body, took)
			}
			if lines := logLines(t, &logs); len(lines) != 2 || lines[0]["msg"] != "last seen not updated" {
				t.Errorf("%s, %s: lines %q", tc.name, path, logs.String())
			}
		}
	}
}

// Uploads count as using the account; deleting it must not wait for, or make, that write.
func TestWhichRoutesTouch(t *testing.T) {
	for _, tc := range []struct {
		method, path, body string
		status             int
		calls              []string
	}{
		{"POST", "/v1/results", oneResult, 200, calls(family, rate, user, touch, "PutNew u1 1")},
		{"DELETE", "/v1/me", "MARKER-ignored", 204, calls(family, rate, user, "DeleteUser u1")},
	} {
		f := newFakes()
		f.hang = tc.method == "DELETE"
		var logs bytes.Buffer
		w := serve(f.api(&logs), request(tc.method, tc.path, tc.body))
		if w.Code != tc.status || !slices.Equal(f.calls, tc.calls) {
			t.Errorf("%s: %d, calls %q, want %q", tc.path, w.Code, f.calls, tc.calls)
		}
	}
}
