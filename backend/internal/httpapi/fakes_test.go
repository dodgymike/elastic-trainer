package httpapi

import (
	"bytes"
	"context"
	"encoding/json/v2"
	"fmt"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/auth"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
	"github.com/dodgymike/elastic-trainer/backend/internal/results"
)

const (
	bodyUnauthorized = `{"error":"unauthorized","message":"sign in again"}`
	bodyGone         = `{"error":"account_gone","message":"this account no longer exists"}`
	bodyUnavailable  = `{"error":"unavailable","message":"try again later"}`
	bodyRateLimited  = `{"error":"rate_limited","message":"too many requests"}`
)

type familyReply struct {
	generation int64
	used       bool
	err        error
}

type userReply struct {
	err      error
	lastSeen time.Time
}

// fakes is every service at once; it records the calls in order. A second read takes the second reply.
type fakes struct {
	calls []string

	claims    auth.AccessClaims
	verifyErr error
	families  []familyReply
	users     []userReply
	markErr   error
	count     int64
	rateErr   error
	touchErr  error
	deleted   bool
	recordErr error
	putErr    error
	deleteErr error
	applied   int64
	daysErr   error // of ApplyDayChanges and ClearProgress
	now       time.Time
	touched   pgstore.User
	received  time.Time

	nonceErr  error
	session   auth.Session
	signInErr error
	idToken   string

	refreshErr error
	logoutErr  error
	presented  string // the refresh token
	// The website's.
	web       webFakes
	webOrigin string
	// hang makes TouchLastSeen wait for its context to end.
	hang bool
}

// newFakes is a signed-in request that succeeds: current generation, already used.
func newFakes() *fakes {
	return &fakes{
		claims:   auth.AccessClaims{UserID: "u1", FamilyID: "f1", Generation: 5},
		families: []familyReply{{generation: 5, used: true}},
		users:    []userReply{{}},
		count:    1,
		now:      time.Date(2030, 1, 2, 3, 4, 5, 0, time.UTC),

		webOrigin: testOrigin, web: webFakes{userID: "u1", newID: "new-id", cursors: testCursors},
	}
}

func (f *fakes) call(format string, args ...any) {
	f.calls = append(f.calls, fmt.Sprintf(format, args...))
}

func (f *fakes) Verify(token string) (auth.AccessClaims, error) {
	if token != "tok" {
		return auth.AccessClaims{}, auth.ErrBadToken
	}
	return f.claims, f.verifyErr
}

func (f *fakes) GetFamily(_ context.Context, userID, familyID string) (pgstore.Family, error) {
	f.call("GetFamily %s/%s", userID, familyID)
	r := f.families[0]
	if len(f.families) > 1 {
		f.families = f.families[1:]
	}
	if r.err != nil {
		return pgstore.Family{}, r.err
	}
	return pgstore.Family{UserID: userID, ID: familyID, Generation: r.generation, Used: r.used}, nil
}

func (f *fakes) MarkFamilyUsed(_ context.Context, userID, familyID string, generation int64) error {
	f.call("MarkFamilyUsed %s/%s %d", userID, familyID, generation)
	return f.markErr
}

func (f *fakes) GetUser(_ context.Context, userID string) (pgstore.User, error) {
	f.call("GetUser %s", userID)
	r := f.users[0]
	if len(f.users) > 1 {
		f.users = f.users[1:]
	}
	if r.err != nil {
		return pgstore.User{}, r.err
	}
	return pgstore.User{ID: userID, LastSeen: r.lastSeen}, nil
}

func (f *fakes) IncrementRate(_ context.Context, userID string) (int64, error) {
	f.call("IncrementRate %s", userID)
	return f.count, f.rateErr
}

func (f *fakes) TouchLastSeen(ctx context.Context, u pgstore.User) error {
	f.call("TouchLastSeen %s", u.ID)
	f.touched = u
	if f.hang {
		<-ctx.Done()
		return ctx.Err()
	}
	return f.touchErr
}

func (f *fakes) DeleteUser(_ context.Context, userID string) error {
	f.call("DeleteUser %s", userID)
	return f.deleteErr
}

func (f *fakes) Refresh(_ context.Context, token string) (auth.Session, error) {
	f.presented = token
	f.call("Refresh")
	return f.session, f.refreshErr
}

func (f *fakes) Logout(_ context.Context, token string) error {
	f.presented = token
	f.call("Logout")
	return f.logoutErr
}

func (f *fakes) IsDeleted(_ context.Context, userID string) (bool, error) {
	f.call("IsDeleted %s", userID)
	return f.deleted, f.recordErr
}

func (f *fakes) PutNew(_ context.Context, userID string, receivedAt time.Time, batch []results.Result) ([]string, error) {
	f.received = receivedAt
	f.call("PutNew %s %d", userID, len(batch))
	return nil, f.putErr
}

func (f *fakes) ApplyDayChanges(_ context.Context, userID, programmeID string, changes []pgstore.DayChange) (int64, error) {
	f.call("ApplyDayChanges %s %s %v", userID, programmeID, changes)
	return f.applied, f.daysErr
}

func (f *fakes) ClearProgress(_ context.Context, userID, programmeID string, clearedAt int64) error {
	f.call("ClearProgress %s %s %d", userID, programmeID, clearedAt)
	return f.daysErr
}

func (f *fakes) Issue(context.Context) (string, time.Duration, error) {
	return "the-nonce", auth.NonceLifetime, f.nonceErr
}

func (f *fakes) SignIn(_ context.Context, idToken string) (auth.Session, error) {
	f.idToken = idToken
	return f.session, f.signInErr
}

// api is the real handler over the fakes, plus a signed-in route that only records that it ran.
func (f *fakes) api(logs *bytes.Buffer) http.Handler {
	a := New(slog.New(slog.NewJSONHandler(logs, nil)), Services{
		Nonces: f, SignIn: f, Tokens: f, Sessions: f, Accounts: f, Results: f, Progress: f,
		Clock: func() time.Time { return f.now },
		Web:   Web{Origin: f.webOrigin, Sessions: &f.web, Results: &f.web, Cursors: f.web.cursors, Progress: &f.web},
	}).(*api)
	// As the upload route: signed in and seen.
	a.routes["/v1/probe"] = map[string]handlerFunc{http.MethodGet: a.signedIn(a.seen(func(_ *http.Request, u pgstore.User) (response, error) {
		f.call("handler %s", u.ID)
		return response{status: http.StatusNoContent}, nil
	}))}
	return a
}

func (f *fakes) probe(logs *bytes.Buffer, authorization ...string) *httptest.ResponseRecorder {
	r := httptest.NewRequest(http.MethodGet, "/v1/probe", nil)
	for _, v := range authorization {
		r.Header.Add("Authorization", v)
	}
	return serve(f.api(logs), r)
}

func request(method, path, body string) *http.Request {
	r := httptest.NewRequest(method, path, strings.NewReader(body))
	r.Header.Set("Content-Type", "application/json")
	r.Header.Set("Authorization", "Bearer tok")
	return r
}

// logLines decodes every captured line.
func logLines(t *testing.T, logs *bytes.Buffer) (all []map[string]any) {
	t.Helper()
	for line := range strings.Lines(logs.String()) {
		var v map[string]any
		if err := json.Unmarshal([]byte(line), &v); err != nil {
			t.Fatalf("log line %q: %v", line, err)
		}
		all = append(all, v)
	}
	return all
}

// checkCause wants exactly one request line, with this cause on a 503 and none otherwise.
func checkCause(t *testing.T, logs *bytes.Buffer, cause string) {
	t.Helper()
	var requests []map[string]any
	for _, l := range logLines(t, logs) {
		if l["msg"] == "request" {
			requests = append(requests, l)
		}
	}
	if len(requests) != 1 {
		t.Fatalf("want one request line, got %q", logs.String())
	}
	got, present := requests[0]["cause"]
	if present != (cause != "") || present && got != cause {
		t.Errorf("cause = %v (present %t), want %q", got, present, cause)
	}
	for _, secret := range []string{"MARKER", `"u1"`, `"f1"`, "Bearer"} {
		if strings.Contains(logs.String(), secret) {
			t.Errorf("log holds %q: %s", secret, logs.String())
		}
	}
}
