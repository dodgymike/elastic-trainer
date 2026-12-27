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
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
	"github.com/dodgymike/elastic-trainer/backend/internal/results"
	"github.com/dodgymike/elastic-trainer/backend/internal/session"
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
	f.nonceErr = authFault(t)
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
	storeErr := &pgstore.Error{Op: "FindOrCreateUser", Code: "Boom"}
	vanished := errors.Join(auth.ErrAccountUnavailable, pgstore.ErrNotFound)
	for _, tc := range []struct {
		name      string
		err       error
		deleted   bool
		recordErr error
		status    int
		body      string
		cause     string
	}{
		{"bad token", auth.ErrBadToken, true, nil, 401, bodyUnauthorized, ""},
		{"unavailable account", auth.ErrAccountUnavailable, true, nil, 401, bodyUnauthorized, ""},
		{"vanished, no record", vanished, false, nil, 401, bodyUnauthorized, ""},
		{"vanished, deleted", vanished, true, nil, 401, bodyUnauthorized, ""},
		{"vanished, record unreadable", vanished, false, pgstore.ErrBusy, 401, bodyUnauthorized, ""},
		{"session's account gone", session.ErrAccountGone, true, nil, 503, bodyUnavailable, "unknown"},
		{"not found alone is not a verdict", pgstore.ErrNotFound, true, nil, 503, bodyUnavailable, "pgstore: not found"},
		{"store failed", errors.Join(auth.ErrUnavailable, storeErr), false, nil, 503, bodyUnavailable, "pgstore: FindOrCreateUser: Boom"},
		{"auth unavailable", authFault(t), false, nil, 503, bodyUnavailable, "could not check: no randomness"},
		{"anything else", errMarker, false, nil, 503, bodyUnavailable, "unknown"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			f := newFakes()
			f.signInErr, f.deleted, f.recordErr = tc.err, tc.deleted, tc.recordErr
			var logs bytes.Buffer
			checkReply(t, serve(f.api(&logs), request("POST", "/v1/auth/google", `{"idToken":"x"}`)), tc.status, tc.body)
			checkCause(t, &logs, tc.cause)
		})
	}
}

// Whatever sign-in returns, the reply is never account_gone and no deletion record is read.
func TestSignInNeverSaysAccountGone(t *testing.T) {
	sentinels := []error{
		auth.ErrBadToken, auth.ErrUnavailable, auth.ErrNonceUsed, auth.ErrAccountUnavailable,
		pgstore.ErrNotFound, pgstore.ErrConditionLost, pgstore.ErrBusy, pgstore.ErrUserNotActive, pgstore.ErrInvalid,
		&pgstore.Error{Op: "CreateFamily", Code: "Boom"},
		session.ErrSignedOut, session.ErrAccountGone, session.ErrUnavailable,
	}
	var all []error
	for _, a := range sentinels {
		all = append(all, a, fmt.Errorf("wrapped: %w", a))
		for _, b := range sentinels {
			all = append(all, errors.Join(a, b), fmt.Errorf("wrapped: %w", errors.Join(a, b)))
		}
	}
	for _, err := range all {
		f := newFakes()
		f.signInErr, f.deleted = err, true
		var logs bytes.Buffer
		w := serve(f.api(&logs), request("POST", "/v1/auth/google", `{"idToken":"x"}`))
		status, body := 503, bodyUnavailable
		if errors.Is(err, auth.ErrBadToken) || errors.Is(err, auth.ErrAccountUnavailable) {
			status, body = 401, bodyUnauthorized
		}
		if w.Code != status || w.Body.String() != body {
			t.Errorf("%v: %d %s, want %d %s", err, w.Code, w.Body, status, body)
		}
		if len(f.calls) != 0 {
			t.Errorf("%v: calls %q", err, f.calls)
		}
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
	for _, tc := range []struct {
		name      string
		err       error
		deleted   bool
		recordErr error // what refuse finds
		status    int
		body      string
		cause     string
	}{
		{"not active, deleted", results.ErrUserNotActive, true, nil, 401, bodyGone, ""},
		{"not active, just missing", results.ErrUserNotActive, false, nil, 401, bodyUnauthorized, ""},
		{"not active, read fails", results.ErrUserNotActive, false, pgstore.ErrBusy, 503, bodyUnavailable, "pgstore: busy"},
		{"store error", &pgstore.Error{Op: "PutNew", Code: "Boom"}, true, nil, 503, bodyUnavailable, "pgstore: PutNew: Boom"},
		{"busy", pgstore.ErrBusy, true, nil, 503, bodyUnavailable, "pgstore: busy"},
		{"arbitrary", errMarker, true, nil, 503, bodyUnavailable, "unknown"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			f := newFakes()
			f.putErr, f.deleted, f.recordErr = tc.err, tc.deleted, tc.recordErr
			var logs bytes.Buffer
			checkReply(t, serve(f.api(&logs), request("POST", "/v1/results", oneResult)), tc.status, tc.body)
			checkCause(t, &logs, tc.cause)
		})
	}
}

func TestUploadLimits(t *testing.T) {
	const full = `{"error":"storage_full","message":"this account cannot hold more results"}`
	for _, tc := range []struct {
		name       string
		err        error
		status     int
		body       string
		retryAfter string
	}{
		{"nothing fits", &results.FullError{IDs: []string{"MARKER-r"}}, 403, full, ""},
		{"daily limit", &results.DailyLimitError{RetryAfter: 90 * time.Minute}, 429, bodyRateLimited, "5400"},
		{"daily limit, longest", &results.DailyLimitError{RetryAfter: 24 * time.Hour}, 429, bodyRateLimited, "86400"},
	} {
		f := newFakes()
		f.putErr = tc.err
		var logs bytes.Buffer
		w := serve(f.api(&logs), request("POST", "/v1/results", oneResult))
		if w.Code != tc.status || w.Body.String() != tc.body || w.Header().Get("Retry-After") != tc.retryAfter {
			t.Errorf("%s: %d %s Retry-After %q", tc.name, w.Code, w.Body, w.Header().Get("Retry-After"))
		}
		checkCause(t, &logs, "")
	}
	// Some fit: an ordinary reply, with the others rejected.
	f := newFakes()
	f.putErr = &results.FullError{IDs: []string{"b"}}
	one := strings.TrimSuffix(strings.TrimPrefix(oneResult, `{"results":[`), `]}`)
	body := `{"results":[` + strings.Replace(one, "MARKER-r", "b", 1) + "," + strings.Replace(one, "MARKER-r", "a", 1) + `]}`
	var logs bytes.Buffer
	checkReply(t, serve(f.api(&logs), request("POST", "/v1/results", body)), 200,
		`{"accepted":["a"],"duplicate":[],"rejected":[{"resultId":"b","reason":"storage_full"}]}`)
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
		"middleware": {func(f *fakes) { f.rateErr = pgstore.ErrBusy },
			func(f *fakes, logs *bytes.Buffer) *httptest.ResponseRecorder { return f.probe(logs, "Bearer tok") }},
		"upload": {func(f *fakes) { f.putErr = pgstore.ErrBusy },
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
