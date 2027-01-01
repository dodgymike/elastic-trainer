package httpapi

import (
	"bytes"
	"fmt"
	"net/http"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
)

const (
	changesPath = "/v1/progress/MARKER-p/changes"
	clearPath   = "/v1/progress/MARKER-p/clear"
	twoChanges  = `{"changes":[{"day":3,"done":true,"changedAtEpochMs":5},{"day":4,"done":false,"changedAtEpochMs":6}]}`
	oneClear    = `{"clearedAtEpochMs":7}`
)

func refusedBody(code string) string {
	return `{"error":"` + code + `","message":"the request body is not valid"}`
}

func TestDaysDoneReplies(t *testing.T) {
	f := newFakes()
	f.applied = 1
	var logs bytes.Buffer
	checkReply(t, serve(f.api(&logs), request("POST", changesPath, twoChanges)), 200, `{"applied":1,"ignored":1}`)
	if want := calls(family, rate, user, touch, "ApplyDayChanges u1 MARKER-p [{3 true 5} {4 false 6}]"); !slices.Equal(f.calls, want) {
		t.Errorf("calls %q, want %q", f.calls, want)
	}
	checkCause(t, &logs, "")
	if got := logLines(t, &logs)[0]["route"]; got != "/v1/progress/{programmeId}/changes" {
		t.Errorf("route %v", got)
	}

	f = newFakes()
	logs.Reset()
	w := serve(f.api(&logs), request("POST", clearPath, oneClear))
	if w.Code != 204 || w.Body.Len() != 0 {
		t.Errorf("clear: %d %s", w.Code, w.Body)
	}
	if want := calls(family, rate, user, touch, "ClearProgress u1 MARKER-p 7"); !slices.Equal(f.calls, want) {
		t.Errorf("calls %q, want %q", f.calls, want)
	}
	if got := logLines(t, &logs)[0]["route"]; got != "/v1/progress/{programmeId}/clear" {
		t.Errorf("route %v", got)
	}
	checkCause(t, &logs, "")
}

// The app tells a wrong phone clock from any other refusal by this exact code.
func TestDaysDoneInTheFuture(t *testing.T) {
	f := newFakes()
	latest := f.now.Add(24 * time.Hour).UnixMilli()
	for name, tc := range map[string]struct{ path, body string }{
		"changes": {changesPath, `{"changes":[{"day":1,"done":true,"changedAtEpochMs":5},{"day":3,"done":true,"changedAtEpochMs":%d}]}`},
		"clear":   {clearPath, `{"clearedAtEpochMs":%d}`},
	} {
		t.Run(name, func(t *testing.T) {
			var logs bytes.Buffer
			f.calls = nil
			checkReply(t, serve(f.api(&logs), request("POST", tc.path, fmt.Sprintf(tc.body, latest+1))), 400,
				`{"error":"in_future","message":"the request body is not valid"}`)
			if len(f.calls) != 4 {
				t.Errorf("the store was called: %q", f.calls)
			}
			if w := serve(f.api(&logs), request("POST", tc.path, fmt.Sprintf(tc.body, latest))); w.Code >= 300 {
				t.Errorf("exactly 24 h ahead: %d %s", w.Code, w.Body)
			}
			bad := strings.Replace(tc.path, "MARKER-p", "no%20good", 1)
			checkReply(t, serve(f.api(&logs), request("POST", bad, fmt.Sprintf(tc.body, latest+1))), 400, refusedBody("invalid_request"))
		})
	}
}

func TestDaysDoneRefusals(t *testing.T) {
	large := strings.Repeat(" ", 256*1024+1)
	for _, tc := range []struct {
		name, body, contentType string
		status                  int
		want                    string
	}{
		{"malformed", "{", "application/json", 400, refusedBody("malformed_json")},
		{"unknown field", `{"MARKER":1}`, "application/json", 400, refusedBody("unknown_field")},
		{"no field", `{}`, "application/json", 400, refusedBody("invalid_request")},
		{"too large", large, "application/json", 413, bodyTooLarge},
		{"wrong type", "{}", "text/plain", 400, bodyType},
	} {
		for _, path := range []string{changesPath, clearPath} {
			f := newFakes()
			var logs bytes.Buffer
			r := request("POST", path, tc.body)
			r.Header.Set("Content-Type", tc.contentType)
			checkReply(t, serve(f.api(&logs), r), tc.status, tc.want)
			if len(f.calls) != 4 {
				t.Errorf("%s: calls %q", tc.name, f.calls)
			}
			checkCause(t, &logs, "")
		}
	}
}

func TestDaysDoneStoreErrors(t *testing.T) {
	for _, tc := range []struct {
		name    string
		err     error
		deleted bool
		status  int
		body    string
		cause   string
	}{
		{"not active, deleted", pgstore.ErrUserNotActive, true, 401, bodyGone, ""},
		{"not active, just missing", pgstore.ErrUserNotActive, false, 401, bodyUnauthorized, ""},
		{"too many", pgstore.ErrTooManyProgrammes, true, 403, `{"error":"too_many_programmes","message":"this account cannot hold more programmes"}`, ""},
		{"busy", pgstore.ErrBusy, true, 503, bodyUnavailable, "pgstore: busy"},
		{"store error", &pgstore.Error{Op: "ClearProgress", Code: "Boom"}, true, 503, bodyUnavailable, "pgstore: ClearProgress: Boom"},
		{"arbitrary", errMarker, true, 503, bodyUnavailable, "unknown"},
	} {
		for path, body := range map[string]string{changesPath: twoChanges, clearPath: oneClear} {
			f := newFakes()
			f.daysErr, f.deleted = tc.err, tc.deleted
			var logs bytes.Buffer
			w := serve(f.api(&logs), request("POST", path, body))
			checkReply(t, w, tc.status, tc.body)
			if got := w.Header().Get("Retry-After"); (got == "5") != (tc.status == 503) {
				t.Errorf("%s: Retry-After %q", tc.name, got)
			}
			checkCause(t, &logs, tc.cause)
		}
	}
	f := newFakes()
	f.count = 61
	var logs bytes.Buffer
	w := serve(f.api(&logs), request("POST", changesPath, twoChanges))
	checkReply(t, w, 429, bodyRateLimited)
	if w.Header().Get("Retry-After") != "55" || !slices.Equal(f.calls, calls(family, rate)) {
		t.Errorf("Retry-After %q, calls %q", w.Header().Get("Retry-After"), f.calls)
	}
}

func TestProgrammePaths(t *testing.T) {
	for _, tc := range []struct {
		segment, id string // id "" is refused
	}{
		{"p28", "p28"}, {"a%3Ab", "a:b"}, {"a:b", "a:b"}, {"AZaz09._-", "AZaz09._-"}, {strings.Repeat("a", 64), strings.Repeat("a", 64)},
		{"", ""}, {strings.Repeat("a", 65), ""}, {"a%2Fb", ""}, {"a%20b", ""}, {"%C3%A9", ""}, {"{programmeId}", ""}, {"a%00", ""}, {"a+b", ""},
	} {
		f := newFakes()
		var logs bytes.Buffer
		w := serve(f.api(&logs), request("POST", "/v1/progress/"+tc.segment+"/clear", oneClear))
		if tc.id == "" {
			checkReply(t, w, 400, refusedBody("invalid_request"))
			continue
		}
		if w.Code != 204 || f.calls[len(f.calls)-1] != "ClearProgress u1 "+tc.id+" 7" {
			t.Errorf("%s: %d %s, calls %q", tc.segment, w.Code, w.Body, f.calls)
		}
	}
	for _, path := range []string{"/v1/progress", "/v1/progress/", "/v1/progress/p", "/v1/progress/p/", "/v1/progress/p/other",
		"/v1/progress/p/clear/", "/v1/progress/p/q/clear", "/v1/progress/p/clea%72", "/v1/Progress/p/clear"} {
		var logs bytes.Buffer
		checkReply(t, serve(newFakes().api(&logs), request("POST", path, oneClear)), 404, bodyNotFound)
		if got := logLines(t, &logs)[0]["route"]; got != "unmatched" {
			t.Errorf("%s: route %v", path, got)
		}
	}
	for _, method := range []string{http.MethodGet, http.MethodPut, http.MethodDelete} {
		var logs bytes.Buffer
		w := serve(newFakes().api(&logs), request(method, clearPath, ""))
		checkReply(t, w, 405, bodyMethod)
		if w.Header().Get("Allow") != "POST" || strings.Contains(logs.String(), "MARKER") {
			t.Errorf("%s: Allow %q, log %s", method, w.Header().Get("Allow"), &logs)
		}
	}
}
