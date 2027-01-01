package httpapi

import (
	"bytes"
	"context"
	"encoding/json/v2"
	"errors"
	"fmt"
	"io"
	"log"
	"log/slog"
	"maps"
	"math"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
	"testing/iotest"
	"time"
)

const (
	bodyNotFound = `{"error":"not_found","message":"no such resource"}`
	bodyMethod   = `{"error":"method_not_allowed","message":"method not allowed"}`
	bodyInternal = `{"error":"internal_error","message":"something went wrong"}`
	bodyTooLarge = `{"error":"body_too_large","message":"the request body is too large"}`
	bodyType     = `{"error":"invalid_content_type","message":"content type must be application/json"}`
	bodyInvalid  = `{"error":"invalid_body","message":"the request body is not valid"}`
)

type testInput struct {
	Name  string `json:"name"`
	Items []struct {
		Count int `json:"count"`
	} `json:"items"`
}

// testAPI is the real handler with extra routes in its table.
func testAPI(out io.Writer) http.Handler {
	a := New(slog.New(slog.NewJSONHandler(out, nil)), Services{}).(*api)
	a.routes["/v1/read"] = map[string]handlerFunc{
		http.MethodPost: func(r *http.Request) (response, error) {
			v, err := readJSON[testInput](r)
			return response{http.StatusCreated, v}, err
		},
		http.MethodDelete: health,
	}
	add := func(path string, h handlerFunc) { a.routes[path] = map[string]handlerFunc{http.MethodGet: h} }
	add("/v1/panic", func(*http.Request) (response, error) { panic("MARKER-panic") })
	add("/v1/fail", func(*http.Request) (response, error) {
		return response{http.StatusOK, "MARKER-result"}, errors.New("MARKER-error")
	})
	add("/v1/wrapped", func(*http.Request) (response, error) {
		return response{}, fmt.Errorf("MARKER-wrap: %w", errNotFound)
	})
	add("/v1/unmarshalable", func(*http.Request) (response, error) {
		return response{http.StatusOK, map[string]any{"a": "MARKER-partial", "b": func() {}}}, nil
	})
	return a
}

func serve(h http.Handler, r *http.Request) *httptest.ResponseRecorder {
	w := httptest.NewRecorder()
	h.ServeHTTP(w, r)
	return w
}

func post(body io.Reader, contentTypes ...string) *http.Request {
	r := httptest.NewRequest(http.MethodPost, "/v1/read", body)
	for _, v := range contentTypes {
		r.Header.Add("Content-Type", v)
	}
	return r
}

func checkReply(t *testing.T, w *httptest.ResponseRecorder, status int, body string) {
	t.Helper()
	if w.Code != status || w.Body.String() != body {
		t.Errorf("got %d %.200s, want %d %s", w.Code, w.Body.String(), status, body)
	}
	for name, want := range map[string]string{
		"Content-Type": "application/json", "Cache-Control": "no-store", "X-Content-Type-Options": "nosniff",
	} {
		if got := w.Header().Values(name); !slices.Equal(got, []string{want}) {
			t.Errorf("header %s = %q, want %q", name, got, want)
		}
	}
	if got := w.Header().Get("Location"); got != "" {
		t.Errorf("unexpected redirect to %q", got)
	}
	// A 429's wait varies, so its tests check it.
	if status != http.StatusTooManyRequests {
		checkRetryAfter(t, w, status)
	}
}

// checkRetryAfter wants exactly "5" on a 503 and no header otherwise.
func checkRetryAfter(t *testing.T, w *httptest.ResponseRecorder, status int) {
	t.Helper()
	var want []string
	if status == http.StatusServiceUnavailable {
		want = []string{"5"}
	}
	if got := w.Header().Values("Retry-After"); !slices.Equal(got, want) {
		t.Errorf("Retry-After %q on a %d, want %q", got, status, want)
	}
}

func TestHealth(t *testing.T) {
	h := New(slog.New(slog.DiscardHandler), Services{})
	for _, target := range []string{"/v1/health", "/v1/health?MARKER=query"} {
		checkReply(t, serve(h, httptest.NewRequest(http.MethodGet, target, nil)), 200, `{"status":"ok"}`)
	}
}

func TestErrorReplies(t *testing.T) {
	tests := []struct {
		name, method, target string
		status               int
		body, allow          string
	}{
		{"unknown route", "GET", "/v1/nope", 404, bodyNotFound, ""},
		{"unknown route any method", "POST", "/v1/nope", 404, bodyNotFound, ""},
		{"root", "GET", "/", 404, bodyNotFound, ""},
		{"double slash", "GET", "//v1/health", 404, bodyNotFound, ""},
		{"inner double slash", "GET", "/v1//health", 404, bodyNotFound, ""},
		{"trailing slash", "GET", "/v1/health/", 404, bodyNotFound, ""},
		{"encoded letter", "GET", "/v1/%68ealth", 404, bodyNotFound, ""},
		{"encoded slash", "GET", "/v1%2Fhealth", 404, bodyNotFound, ""},
		{"dot segment", "GET", "/v1/./health", 404, bodyNotFound, ""},
		{"dot dot segment", "GET", "/v1/x/../health", 404, bodyNotFound, ""},
		{"wrong case", "GET", "/v1/Health", 404, bodyNotFound, ""},
		{"wrong method", "POST", "/v1/health", 405, bodyMethod, "GET"},
		{"head", "HEAD", "/v1/health", 405, bodyMethod, "GET"},
		{"options", "OPTIONS", "/v1/health", 405, bodyMethod, "GET"},
		{"sorted allow", "PUT", "/v1/read", 405, bodyMethod, "DELETE, POST"},
		{"panic", "GET", "/v1/panic", 500, bodyInternal, ""},
		{"non-API error", "GET", "/v1/fail", 500, bodyInternal, ""},
		{"wrapped API error", "GET", "/v1/wrapped", 404, bodyNotFound, ""},
		{"unmarshalable", "GET", "/v1/unmarshalable", 500, bodyInternal, ""},
	}
	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			w := serve(testAPI(io.Discard), httptest.NewRequest(tc.method, tc.target, nil))
			checkReply(t, w, tc.status, tc.body)
			if got := w.Header().Get("Allow"); got != tc.allow {
				t.Errorf("Allow = %q, want %q", got, tc.allow)
			}
			var fields map[string]any
			if err := json.Unmarshal(w.Body.Bytes(), &fields); err != nil || len(fields) != 2 {
				t.Errorf("want exactly two fields, got %v (%v)", fields, err)
			}
		})
	}
}

// sized returns a valid object of exactly n bytes.
func sized(n int) string { return `{"name":"` + strings.Repeat("a", n-11) + `"}` }

func TestReadJSONBody(t *testing.T) {
	const ok = "application/json"
	tests := []struct {
		name, body, contentType string
		status                  int
		want                    string // exact reply; empty skips the comparison
	}{
		{"valid", `{"name":"x","items":[{"count":2}]}`, ok, 201, `{"name":"x","items":[{"count":2}]}`},
		{"surrounding space", " \t\r\n{\"name\":\"x\"} \n", ok, 201, `{"name":"x","items":[]}`},
		{"empty object", `{}`, ok, 201, `{"name":"","items":[]}`},
		{"at limit", sized(262144), ok, 201, ""},
		{"over limit", sized(262145), ok, 413, bodyTooLarge},
		{"junk at limit", strings.Repeat("x", 262144), ok, 400, bodyInvalid},
		{"junk over limit", strings.Repeat("x", 262145), ok, 413, bodyTooLarge},
		{"over limit, wrong type", sized(262145), "text/plain", 413, bodyTooLarge},
		{"over limit, no type", sized(262145), "", 413, bodyTooLarge},
		{"wrong case", `{"Name":"MARKER"}`, ok, 400, bodyInvalid},
		{"wrong case nested", `{"items":[{"COUNT":1}]}`, ok, 400, bodyInvalid},
		{"duplicate", `{"name":"a","name":"MARKER"}`, ok, 400, bodyInvalid},
		{"duplicate nested", `{"items":[{"count":1,"count":2}]}`, ok, 400, bodyInvalid},
		{"duplicate escaped", `{"name":"a","n\u0061me":"b"}`, ok, 400, bodyInvalid},
		{"duplicate escaped nested", `{"items":[{"count":1,"c\u006funt":2}]}`, ok, 400, bodyInvalid},
		{"unknown", `{"MARKER":1}`, ok, 400, bodyInvalid},
		{"unknown nested", `{"items":[{"count":1,"MARKER":2}]}`, ok, 400, bodyInvalid},
		{"wrong value type", `{"name":123456}`, ok, 400, bodyInvalid},
		{"trailing object", `{"name":"a"}{}`, ok, 400, bodyInvalid},
		{"trailing text", `{"name":"a"} MARKER`, ok, 400, bodyInvalid},
		{"truncated", `{"name":"MARKER`, ok, 400, bodyInvalid},
		{"invalid UTF-8 value", "{\"name\":\"\xff\"}", ok, 400, bodyInvalid},
		{"invalid UTF-8 name", "{\"\xff\":1}", ok, 400, bodyInvalid},
		{"null", `null`, ok, 400, bodyInvalid},
		{"spaced null", "  null\n", ok, 400, bodyInvalid},
		{"array", `[]`, ok, 400, bodyInvalid},
		{"string", `"MARKER"`, ok, 400, bodyInvalid},
		{"empty", ``, ok, 400, bodyInvalid},
		{"blank", " \n", ok, 400, bodyInvalid},
	}
	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			var types []string
			if tc.contentType != "" {
				types = []string{tc.contentType}
			}
			w := serve(testAPI(io.Discard), post(strings.NewReader(tc.body), types...))
			want := tc.want
			if want == "" {
				want = w.Body.String()
			}
			checkReply(t, w, tc.status, want)
		})
	}
}

func TestReadJSONContentType(t *testing.T) {
	tests := []struct {
		name  string
		types []string
		ok    bool
	}{
		{"plain", []string{"application/json"}, true},
		{"utf-8", []string{"application/json; charset=utf-8"}, true},
		{"upper case", []string{"Application/JSON; Charset=UTF-8"}, true},
		{"missing", nil, false},
		{"empty", []string{""}, false},
		{"repeated", []string{"application/json", "application/json"}, false},
		{"comma joined", []string{"application/json,application/json"}, false},
		{"latin1", []string{"application/json; charset=latin1"}, false},
		{"empty charset", []string{`application/json; charset=""`}, false},
		{"text", []string{"text/plain"}, false},
		{"suffix type", []string{"application/json-patch+json"}, false},
		{"malformed", []string{"application/json; charset"}, false},
	}
	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			w := serve(testAPI(io.Discard), post(strings.NewReader(`{}`), tc.types...))
			if tc.ok {
				checkReply(t, w, 201, `{"name":"","items":[]}`)
			} else {
				checkReply(t, w, 400, bodyType)
			}
		})
	}
}

type countingReader struct{ n int }

func (c *countingReader) Read(p []byte) (int, error) {
	c.n += len(p)
	return len(p), nil
}

func TestReadJSONStopsAtLimit(t *testing.T) {
	body := &countingReader{} // never ends
	checkReply(t, serve(testAPI(io.Discard), post(body, "application/json")), 413, bodyTooLarge)
	if body.n != 262145 {
		t.Errorf("read %d bytes, want 262145", body.n)
	}
}

func TestReadJSONReadError(t *testing.T) {
	// A complete object followed by a failure must not be accepted.
	body := io.MultiReader(strings.NewReader(`{}`), iotest.ErrReader(errors.New("MARKER-read")))
	checkReply(t, serve(testAPI(io.Discard), post(body, "application/json")), 400, bodyInvalid)
}

// logLine asserts out holds exactly one line with exactly the allowed keys, and returns it.
func logLine(t *testing.T, out string, code string) map[string]any {
	t.Helper()
	if strings.Count(out, "\n") != 1 || !strings.HasSuffix(out, "\n") {
		t.Fatalf("want exactly one log line, got %q", out)
	}
	var line map[string]any
	if err := json.Unmarshal([]byte(out), &line); err != nil {
		t.Fatal(err)
	}
	want := []string{"duration_ms", "level", "msg", "request_id", "route", "status", "time"}
	if code != "" {
		want = slices.Insert(want, 1, "error_code")
		if line["error_code"] != code {
			t.Errorf("error_code = %v, want %s", line["error_code"], code)
		}
	}
	if got := slices.Sorted(maps.Keys(line)); !slices.Equal(got, want) {
		t.Errorf("log keys %v, want %v", got, want)
	}
	if d, ok := line["duration_ms"].(float64); !ok || d < 0 {
		t.Errorf("duration_ms = %v", line["duration_ms"])
	}
	if line["level"] != "INFO" || line["msg"] != "request" {
		t.Errorf("level/msg = %v/%v", line["level"], line["msg"])
	}
	return line
}

func TestLogLine(t *testing.T) {
	const good = `{"name":"MARKER-body"}`
	tests := []struct {
		name, method, path, body string
		status                   int
		route, code              string
	}{
		{"success", "GET", "/v1/health", "MARKER-body", 200, "/v1/health", ""},
		{"body success", "POST", "/v1/read", good, 201, "/v1/read", ""},
		{"not found", "GET", "/v1/MARKER-path", "MARKER-body", 404, "unmatched", "not_found"},
		{"wrong method", "MARKERMETHOD", "/v1/health", "MARKER-body", 405, "/v1/health", "method_not_allowed"},
		{"too large", "POST", "/v1/read", strings.Repeat("MARKER", 50000), 413, "/v1/read", "body_too_large"},
		{"bad body", "POST", "/v1/read", `{"MARKER-field":1}`, 400, "/v1/read", "invalid_body"},
		{"panic", "GET", "/v1/panic", "MARKER-body", 500, "/v1/panic", "internal_error"},
		{"error", "GET", "/v1/fail", "MARKER-body", 500, "/v1/fail", "internal_error"},
		{"wrapped", "GET", "/v1/wrapped", "", 404, "/v1/wrapped", "not_found"},
		{"unmarshalable", "GET", "/v1/unmarshalable", "", 500, "/v1/unmarshalable", "internal_error"},
	}
	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			var out bytes.Buffer
			r := httptest.NewRequest(tc.method, tc.path+"?MARKER-query=MARKER-value", strings.NewReader(tc.body))
			r.Header.Set("Content-Type", "application/json")
			r.Header.Set("Authorization", "MARKER-auth")
			r.Header.Set("User-Agent", "MARKER-agent")
			r.Header.Set("X-Request-Id", "MARKER-client-id")
			r.Header.Set("X-MARKER-name", "MARKER-header")
			r.RemoteAddr = "MARKER-remote"
			r.Host = "MARKER-host"

			w := serve(testAPI(&out), r)

			line := logLine(t, out.String(), tc.code)
			if w.Code != tc.status || line["status"] != float64(tc.status) || line["route"] != tc.route {
				t.Errorf("reply %d, log %v %v; want %d %s", w.Code, line["status"], line["route"], tc.status, tc.route)
			}
			if strings.Contains(strings.ToUpper(out.String()), "MARKER") {
				t.Errorf("client data in log: %.300s", out.String())
			}
		})
	}
}

func TestRequestID(t *testing.T) {
	var out bytes.Buffer
	h := testAPI(&out)
	id := func(r *http.Request) string {
		out.Reset()
		serve(h, r)
		s, _ := logLine(t, out.String(), "")["request_id"].(string)
		return s
	}
	request := func() *http.Request {
		r := httptest.NewRequest(http.MethodGet, "/v1/health", nil)
		r.Header.Set("X-Request-Id", "MARKER-client-id")
		r.Header.Set("X-Amzn-Trace-Id", "MARKER-trace-id")
		return r
	}
	first, second := id(request()), id(request())
	if len(first) < 20 || len(second) < 20 || first == second || strings.Contains(first+second, "MARKER") {
		t.Errorf("generated ids %q, %q", first, second)
	}
	r := request()
	if got := id(r.WithContext(WithRequestID(context.Background(), "trusted-id"))); got != "trusted-id" {
		t.Errorf("trusted id = %q", got)
	}
	if got := id(r.WithContext(WithRequestID(context.Background(), ""))); len(got) < 20 {
		t.Errorf("empty trusted id gave %q, want a generated one", got)
	}
}

func TestRetryAfter(t *testing.T) {
	tests := []struct {
		name string
		err  error
		want string
	}{
		{"zero", rateLimited(0), "1"},
		{"negative", rateLimited(-90 * time.Second), "1"},
		{"most negative", rateLimited(math.MinInt64), "1"},
		{"1ns", rateLimited(time.Nanosecond), "1"},
		{"1s", rateLimited(time.Second), "1"},
		{"just over 1s", rateLimited(time.Second + 1), "2"},
		{"1.5s", rateLimited(1500 * time.Millisecond), "2"},
		{"longest", rateLimited(math.MaxInt64), "9223372037"},
		{"no wait", errRateLimited, "1"},
		{"wrapped", fmt.Errorf("MARKER-wrap: %w", rateLimited(1500*time.Millisecond)), "2"},
		{"wrapped, no wait", fmt.Errorf("MARKER-wrap: %w", errRateLimited), "1"},
	}
	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			var out bytes.Buffer
			h := testAPI(&out)
			h.(*api).routes["/v1/limited"] = map[string]handlerFunc{
				http.MethodGet: func(*http.Request) (response, error) { return response{}, tc.err },
			}
			w := serve(h, httptest.NewRequest(http.MethodGet, "/v1/limited", nil))
			checkReply(t, w, 429, `{"error":"rate_limited","message":"too many requests"}`)
			if got := w.Header().Values("Retry-After"); !slices.Equal(got, []string{tc.want}) {
				t.Errorf("Retry-After = %q, want %q", got, tc.want)
			}
			if line := logLine(t, out.String(), "rate_limited"); line["status"] != float64(429) || line["route"] != "/v1/limited" {
				t.Errorf("log %v %v", line["status"], line["route"])
			}
			if strings.Contains(out.String(), "MARKER") {
				t.Errorf("error text in log: %s", out.String())
			}
		})
	}
}

func TestErrorStatusMustBeClientOrServerError(t *testing.T) {
	serveError := func(out io.Writer, err error) *httptest.ResponseRecorder {
		h := testAPI(out)
		h.(*api).routes["/v1/status"] = map[string]handlerFunc{
			http.MethodGet: func(*http.Request) (response, error) { return response{}, err },
		}
		return serve(h, httptest.NewRequest(http.MethodGet, "/v1/status", nil))
	}
	for _, status := range []int{0, 204, 399, 600, 1000} {
		bare := &apiError{status, "MARKER-code", "MARKER-message"}
		for name, err := range map[string]error{"bare": bare, "wrapped": fmt.Errorf("MARKER-wrap: %w", bare)} {
			t.Run(fmt.Sprint(status, "/", name), func(t *testing.T) {
				var out bytes.Buffer
				checkReply(t, serveError(&out, err), 500, bodyInternal)
				if line := logLine(t, out.String(), "internal_error"); line["status"] != float64(500) {
					t.Errorf("logged status %v", line["status"])
				}
			})
		}
	}
	for _, status := range []int{400, 599} {
		checkReply(t, serveError(io.Discard, &apiError{status, "c", "m"}), status, `{"error":"c","message":"m"}`)
	}
}

type contextKey struct{}

func TestPanicLogsNothingFromRequest(t *testing.T) {
	// The default loggers are captured too, so a stray log call in recovery also shows.
	var out bytes.Buffer
	previous := log.Writer()
	log.SetOutput(&out)
	t.Cleanup(func() { log.SetOutput(previous) })
	// This sees writes through os.Stdout and os.Stderr; print and println go to the descriptor and are not seen.
	stdout, err := os.Create(filepath.Join(t.TempDir(), "stdout"))
	if err != nil {
		t.Fatal(err)
	}
	stderr, err := os.Create(filepath.Join(t.TempDir(), "stderr"))
	if err != nil {
		t.Fatal(err)
	}
	previousStdout, previousStderr := os.Stdout, os.Stderr
	os.Stdout, os.Stderr = stdout, stderr
	t.Cleanup(func() {
		os.Stdout, os.Stderr = previousStdout, previousStderr
		stdout.Close()
		stderr.Close()
	})

	h := testAPI(&out)
	h.(*api).routes["/v1/explode"] = map[string]handlerFunc{
		http.MethodPost: func(r *http.Request) (response, error) {
			body, err := io.ReadAll(r.Body)
			if err != nil || len(body) == 0 || r.Context().Value(contextKey{}) == nil {
				return response{http.StatusOK, nil}, nil // the reply check below then fails
			}
			panic([]any{r, fmt.Errorf("cannot use %s", body), r.Context(), r.Context().Value(contextKey{})})
		},
	}
	r := httptest.NewRequest(http.MethodPost, "/v1/explode?q=MARKER-query", strings.NewReader("MARKER-body"))
	r.Header.Set("User-Agent", "MARKER-agent")
	r.RemoteAddr = "MARKER-remote"
	r = r.WithContext(context.WithValue(r.Context(), contextKey{}, "MARKER-context"))

	checkReply(t, serve(h, r), 500, bodyInternal)
	logLine(t, out.String(), "internal_error")
	if strings.Contains(out.String(), "MARKER") {
		t.Errorf("request data in log: %.300s", out.String())
	}
	for _, file := range []*os.File{stdout, stderr} {
		if written, err := os.ReadFile(file.Name()); err != nil || len(written) != 0 {
			t.Errorf("%s holds %.300q (%v), want nothing", filepath.Base(file.Name()), written, err)
		}
	}
}

// reply serves one GET from a handler that succeeds with res.
func reply(out io.Writer, res response) *httptest.ResponseRecorder {
	h := testAPI(out)
	h.(*api).routes["/v1/result"] = map[string]handlerFunc{
		http.MethodGet: func(*http.Request) (response, error) { return res, nil },
	}
	return serve(h, httptest.NewRequest(http.MethodGet, "/v1/result", nil))
}

func TestResultStatusMustBeSuccess(t *testing.T) {
	for _, status := range []int{0, -1, 100, 199, 300, 304, 404, 429, 500, 1000} {
		t.Run(fmt.Sprint(status), func(t *testing.T) {
			var out bytes.Buffer
			checkReply(t, reply(&out, response{status, "MARKER-result"}), 500, bodyInternal)
			if line := logLine(t, out.String(), "internal_error"); line["status"] != float64(500) {
				t.Errorf("logged status %v", line["status"])
			}
		})
	}
	for _, status := range []int{200, 201, 202, 299} {
		checkReply(t, reply(io.Discard, response{status, "x"}), status, `"x"`)
	}
}

func TestNoContent(t *testing.T) {
	var out bytes.Buffer
	w := reply(&out, response{status: http.StatusNoContent})
	if w.Code != 204 || w.Body.Len() != 0 {
		t.Errorf("got %d %q, want 204 and no body", w.Code, w.Body.String())
	}
	want := http.Header{"Cache-Control": {"no-store"}, "X-Content-Type-Options": {"nosniff"}}
	if got := w.Result().Header; !maps.EqualFunc(got, want, slices.Equal) {
		t.Errorf("headers %v, want %v", got, want)
	}
	if line := logLine(t, out.String(), ""); line["status"] != float64(204) {
		t.Errorf("logged status %v", line["status"])
	}
}

func TestNoContentWithBody(t *testing.T) {
	var out bytes.Buffer
	checkReply(t, reply(&out, response{http.StatusNoContent, "MARKER-result"}), 500, bodyInternal)
	logLine(t, out.String(), "internal_error")
}

// A cookie goes out only as the header of a 204, never in a body.
func TestCookieOnlyWithNoContent(t *testing.T) {
	for _, c := range []struct {
		status int
		err    error
	}{
		{200, nil}, {201, nil}, {299, nil}, {0, nil}, {302, nil}, {404, nil},
		{204, errUnauthorized}, {200, errUnauthorized}, {204, unavailable(errors.New("x"))},
	} {
		t.Run(fmt.Sprint(c.status, c.err), func(t *testing.T) {
			var out bytes.Buffer
			h := testAPI(&out)
			h.(*api).routes["/v1/result"] = map[string]handlerFunc{
				http.MethodGet: func(*http.Request) (response, error) { return response{c.status, setCookie("MARKER-cookie")}, c.err },
			}
			w := serve(h, httptest.NewRequest(http.MethodGet, "/v1/result", nil))
			checkReply(t, w, 500, bodyInternal)
			if got := w.Header().Values("Set-Cookie"); len(got) != 0 {
				t.Errorf("Set-Cookie %q", got)
			}
			logLine(t, out.String(), "internal_error")
			if strings.Contains(out.String(), "MARKER") {
				t.Errorf("the cookie is in the log: %.300s", out.String())
			}
		})
	}
	w := reply(io.Discard, response{http.StatusNoContent, setCookie("a=b")})
	if got := w.Header().Values("Set-Cookie"); w.Code != 204 || w.Body.Len() != 0 || !slices.Equal(got, []string{"a=b"}) {
		t.Errorf("got %d %q with cookies %q", w.Code, w.Body.String(), got)
	}
}

type deepLeaf struct {
	N int `json:"n"`
}

type deepItem struct {
	N     int        `json:"n"`
	Inner deepLeaf   `json:"inner"`
	Subs  []deepLeaf `json:"subs"`
}

type deepInput struct {
	N     int                 `json:"n"`
	Items []deepItem          `json:"items"`
	Ptr   *deepLeaf           `json:"ptr"`
	ByKey map[string]deepLeaf `json:"byKey"`
}

func TestReadJSONStrictAtEveryLevel(t *testing.T) {
	read := func(body string) (deepInput, error) {
		return readJSON[deepInput](post(strings.NewReader(body), "application/json"))
	}
	levels := []struct{ name, object string }{
		{"root", `{%s}`},
		{"slice element", `{"items":[{%s}]}`},
		{"struct in slice element", `{"items":[{"inner":{%s}}]}`},
		{"slice in slice element", `{"items":[{"subs":[{%s}]}]}`},
		{"pointer", `{"ptr":{%s}}`},
		{"map value", `{"byKey":{"k":{%s}}}`},
	}
	faults := map[string]string{"unknown": `"n":7,"x":1`, "repeated": `"n":7,"n":7`, "wrong case": `"N":7`}
	for _, level := range levels {
		// The control shows the template reaches its field, so a refusal is due to the fault.
		v, err := read(fmt.Sprintf(level.object, `"n":7`))
		if got, _ := json.Marshal(v); err != nil || !bytes.Contains(got, []byte(`"n":7`)) {
			t.Errorf("%s control: %s, %v", level.name, got, err)
		}
		for fault, members := range faults {
			t.Run(level.name+"/"+fault, func(t *testing.T) {
				v, err := read(fmt.Sprintf(level.object, members))
				if !errors.Is(err, errInvalidBody) || v.N != 0 || v.Items != nil || v.Ptr != nil || v.ByKey != nil {
					t.Errorf("got %+v, %v; want invalid_body and a zero value", v, err)
				}
			})
		}
	}
	if _, err := read(`{"byKey":{"k":{},"k":{}}}`); !errors.Is(err, errInvalidBody) {
		t.Errorf("repeated map key: %v", err)
	}
}
