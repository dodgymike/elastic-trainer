package httpapi

import (
	"bytes"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"slices"
	"strings"
	"testing"
	"testing/iotest"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/auth"
	"github.com/dodgymike/elastic-trainer/backend/internal/results"
	"github.com/dodgymike/elastic-trainer/backend/internal/store"
)

func TestNonceReply(t *testing.T) {
	for _, body := range []string{"", "not json", `{"MARKER":1}`} {
		var logs bytes.Buffer
		f := newFakes()
		w := serve(f.api(&logs), httptest.NewRequest(http.MethodPost, "/v1/auth/nonce", strings.NewReader(body)))
		checkReply(t, w, 200, `{"nonce":"the-nonce","expiresIn":600}`)
		checkCause(t, &logs, "")
	}
	var logs bytes.Buffer
	f := newFakes()
	f.nonceErr = fmt.Errorf("%w: no randomness", auth.ErrUnavailable)
	checkReply(t, serve(f.api(&logs), request("POST", "/v1/auth/nonce", "")), 503, bodyUnavailable)
	checkCause(t, &logs, "could not check: no randomness")
}

func TestSignInReply(t *testing.T) {
	f := newFakes()
	f.session = auth.Session{AccessToken: "a", AccessTokenLifetime: 15 * time.Minute, RefreshToken: "r", UserID: "uid"}
	var logs bytes.Buffer
	w := serve(f.api(&logs), request("POST", "/v1/auth/google", `{"idToken":"given"}`))
	checkReply(t, w, 200, `{"accessToken":"a","accessTokenExpiresIn":900,"refreshToken":"r","userId":"uid"}`)
	if f.idToken != "given" {
		t.Errorf("id token %q", f.idToken)
	}
	checkCause(t, &logs, "")
}

func TestSignInErrors(t *testing.T) {
	storeErr := &store.Error{Op: "FindOrCreateUser", Code: "Boom"}
	for _, tc := range []struct {
		name   string
		err    error
		status int
		body   string
		cause  string
	}{
		{"bad token", auth.ErrBadToken, 401, bodyUnauthorized, ""},
		{"unavailable account", auth.ErrAccountUnavailable, 401, bodyUnauthorized, ""},
		{"unavailable, profile missing", errors.Join(auth.ErrAccountUnavailable, store.ErrNotFound), 401, bodyUnauthorized, ""},
		{"deleting", errors.Join(auth.ErrAccountUnavailable, store.ErrUserDeleting), 401, bodyGone, ""},
		{"deleting alone is not a verdict", store.ErrUserDeleting, 503, bodyUnavailable, "store: user is being deleted"},
		{"store failed", errors.Join(auth.ErrUnavailable, storeErr), 503, bodyUnavailable, "store: FindOrCreateUser: Boom"},
		{"auth unavailable", fmt.Errorf("%w: sign failed", auth.ErrUnavailable), 503, bodyUnavailable, "could not check: sign failed"},
		{"anything else", errMarker, 503, bodyUnavailable, "unknown"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			f := newFakes()
			f.signInErr = tc.err
			var logs bytes.Buffer
			checkReply(t, serve(f.api(&logs), request("POST", "/v1/auth/google", `{"idToken":"x"}`)), tc.status, tc.body)
			checkCause(t, &logs, tc.cause)
		})
	}
}

func TestSignInBadBody(t *testing.T) {
	for _, body := range []string{"", "null", `{"idToken":1}`, `{"idToken":"x","MARKER":1}`, `{"IdToken":"x"}`} {
		f := newFakes()
		f.idToken = "not called"
		var logs bytes.Buffer
		checkReply(t, serve(f.api(&logs), request("POST", "/v1/auth/google", body)), 400, bodyInvalid)
		if f.idToken != "not called" {
			t.Errorf("%q reached sign-in", body)
		}
		checkCause(t, &logs, "")
	}
}

type readCloser struct{ io.Reader }

func (readCloser) Close() error { return nil }

const oneResult = `{"results":[{"resultId":"MARKER-r","sessionId":"s","programmeId":"p","startedAtEpochMs":1,` +
	`"finishedAtEpochMs":2,"activeSeconds":1,"completed":true,"exercises":[]}]}`

func TestUploadRequestErrors(t *testing.T) {
	refused := func(code string) string {
		return `{"error":"` + code + `","message":"the request body is not valid"}`
	}
	tooMany := `{"results":[` + strings.TrimSuffix(strings.Repeat(`{},`, results.MaxResults+1), ",") + `]}`
	// Padded with spaces, so the only fault is the size.
	padded := func(n int) string { return oneResult + strings.Repeat(" ", n-len(oneResult)) }
	const accepted = `{"accepted":["MARKER-r"],"duplicate":[],"rejected":[]}`
	for _, tc := range []struct {
		name, body, contentType string
		status                  int
		want                    string
	}{
		{"accepted", oneResult, "application/json", 200, accepted},
		{"malformed", `{"results":[MARKER`, "application/json", 400, refused("malformed_json")},
		{"empty", "", "application/json", 400, refused("malformed_json")},
		{"unknown field", `{"results":[],"MARKER":1}`, "application/json", 400, refused("unknown_field")},
		{"repeated field", `{"results":[],"results":[]}`, "application/json", 400, refused("repeated_field")},
		{"too many", tooMany, "application/json", 400, refused("too_many_results")},
		{"not an object", `["MARKER"]`, "application/json", 400, refused("invalid_request")},
		{"no results", `{}`, "application/json", 400, refused("invalid_request")},
		{"at the limit", padded(256 * 1024), "application/json", 200, accepted},
		{"over the limit", padded(256*1024 + 1), "application/json", 413, bodyTooLarge},
		{"oversized and wrong type", padded(256*1024 + 1), "text/plain", 413, bodyTooLarge},
		{"wrong content type", oneResult, "text/plain", 400, bodyType},
	} {
		t.Run(tc.name, func(t *testing.T) {
			f := newFakes()
			var logs bytes.Buffer
			r := request("POST", "/v1/results", tc.body)
			r.Header.Set("Content-Type", tc.contentType)
			w := serve(f.api(&logs), r)
			if w.Code != tc.status || w.Body.String() != tc.want {
				t.Errorf("got %d %s, want %d %s", w.Code, w.Body, tc.status, tc.want)
			}
			if stored := slices.Contains(f.calls, "PutNew u1 1"); stored != (tc.status == 200) {
				t.Errorf("calls %q", f.calls)
			}
			for _, l := range logLines(t, &logs) {
				if _, ok := l["cause"]; ok {
					t.Errorf("cause on a %d", tc.status)
				}
			}
			if strings.Contains(logs.String(), "MARKER") {
				t.Errorf("log %s", &logs)
			}
		})
	}
}

// The fakes' clock is years ahead, so by the real clock this result would be in the future.
func TestUploadUsesTheInjectedClock(t *testing.T) {
	f := newFakes()
	finished := fmt.Sprintf(`"finishedAtEpochMs":%d`, f.now.UnixMilli())
	body := strings.Replace(oneResult, `"finishedAtEpochMs":2`, finished, 1)
	var logs bytes.Buffer
	w := serve(f.api(&logs), request("POST", "/v1/results", body))
	checkReply(t, w, 200, `{"accepted":["MARKER-r"],"duplicate":[],"rejected":[]}`)
	if !f.received.Equal(f.now) {
		t.Errorf("received %v, want %v", f.received, f.now)
	}
}

func TestUploadUnreadableBody(t *testing.T) {
	f := newFakes()
	var logs bytes.Buffer
	r := request("POST", "/v1/results", "")
	r.Body = readCloser{iotest.ErrReader(errors.New("MARKER-read"))}
	checkReply(t, serve(f.api(&logs), r), 400, `{"error":"malformed_json","message":"the request body is not valid"}`)
	checkCause(t, &logs, "")
}

func TestUploadStoreErrors(t *testing.T) {
	active := userReply{status: store.StatusActive}
	for _, tc := range []struct {
		name    string
		err     error
		after   userReply // what refuse finds
		deleted bool
		status  int
		body    string
		cause   string
	}{
		{"not active, deleting", results.ErrUserNotActive, userReply{status: store.StatusDeleting}, false, 401, bodyGone, ""},
		{"not active, deleted", results.ErrUserNotActive, userReply{err: store.ErrNotFound}, true, 401, bodyGone, ""},
		{"not active, just missing", results.ErrUserNotActive, userReply{err: store.ErrNotFound}, false, 401, bodyUnauthorized, ""},
		{"not active, read says active", results.ErrUserNotActive, active, false, 401, bodyUnauthorized, ""},
		{"not active, read fails", results.ErrUserNotActive, userReply{err: store.ErrBusy}, false, 503, bodyUnavailable, "store: busy"},
		{"store error", &store.Error{Op: "PutNew", Code: "Boom"}, active, false, 503, bodyUnavailable, "store: PutNew: Boom"},
		{"busy", store.ErrBusy, active, false, 503, bodyUnavailable, "store: busy"},
		{"arbitrary", errMarker, active, false, 503, bodyUnavailable, "unknown"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			f := newFakes()
			f.putErr, f.users, f.deleted = tc.err, []userReply{active, tc.after}, tc.deleted
			var logs bytes.Buffer
			checkReply(t, serve(f.api(&logs), request("POST", "/v1/results", oneResult)), tc.status, tc.body)
			checkCause(t, &logs, tc.cause)
		})
	}
}

func TestRetryAfterOnUnavailable(t *testing.T) {
	signIn := request("POST", "/v1/auth/google", `{"idToken":"x"}`)
	upload := request("POST", "/v1/results", oneResult)
	for name, tc := range map[string]struct {
		set func(*fakes)
		do  func(*fakes, *bytes.Buffer) *httptest.ResponseRecorder
	}{
		"sign-in": {func(f *fakes) { f.signInErr = errMarker },
			func(f *fakes, logs *bytes.Buffer) *httptest.ResponseRecorder { return serve(f.api(logs), signIn) }},
		"middleware": {func(f *fakes) { f.rateErr = store.ErrBusy },
			func(f *fakes, logs *bytes.Buffer) *httptest.ResponseRecorder { return f.probe(logs, "Bearer tok") }},
		"upload": {func(f *fakes) { f.putErr = store.ErrBusy },
			func(f *fakes, logs *bytes.Buffer) *httptest.ResponseRecorder { return serve(f.api(logs), upload) }},
	} {
		f := newFakes()
		tc.set(f)
		var logs bytes.Buffer
		w := tc.do(f, &logs)
		if got := w.Header().Values("Retry-After"); w.Code != 503 || !slices.Equal(got, []string{"5"}) {
			t.Errorf("%s: %d Retry-After %q", name, w.Code, got)
		}
	}
	// A 500 carries none.
	f := newFakes()
	var logs bytes.Buffer
	h := f.api(&logs)
	h.(*api).routes["/v1/panic"] = map[string]handlerFunc{
		http.MethodGet: func(*http.Request) (response, error) { panic("boom") },
	}
	w := serve(h, httptest.NewRequest(http.MethodGet, "/v1/panic", nil))
	if got := w.Header().Values("Retry-After"); w.Code != 500 || got != nil {
		t.Errorf("500: %d Retry-After %q", w.Code, got)
	}
}
