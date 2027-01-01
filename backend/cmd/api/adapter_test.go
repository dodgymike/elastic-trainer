package main

import (
	"bufio"
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json/v2"
	"io"
	"log"
	"log/slog"
	"maps"
	"net"
	"net/http"
	"net/http/httptest"
	"slices"
	"strings"
	"testing"

	"github.com/aws/aws-lambda-go/events"
	"github.com/aws/aws-lambda-go/lambda"

	"github.com/dodgymike/elastic-trainer/backend/internal/httpapi"
)

// healthEvent is a made-up payload 2.0 event, as API Gateway would send it.
const healthEvent = `{
  "version": "2.0",
  "routeKey": "$default",
  "rawPath": "/v1/health",
  "rawQueryString": "MARKER-query=1",
  "headers": {"accept": "*/*", "host": "MARKER-host", "x-request-id": "MARKER-client-id"},
  "requestContext": {
    "requestId": "gateway-id-1",
    "http": {"method": "GET", "path": "/v1/health", "protocol": "HTTP/1.1", "sourceIp": "MARKER-ip", "userAgent": "MARKER-agent"}
  },
  "isBase64Encoded": false
}`

func event(t *testing.T) events.APIGatewayV2HTTPRequest {
	t.Helper()
	var e events.APIGatewayV2HTTPRequest
	if err := json.Unmarshal([]byte(healthEvent), &e); err != nil {
		t.Fatal(err)
	}
	return e
}

func invoke(t *testing.T, h http.Handler, e events.APIGatewayV2HTTPRequest) events.APIGatewayV2HTTPResponse {
	t.Helper()
	res, err := adapt(h)(context.Background(), e)
	if err != nil {
		t.Fatalf("adapter returned a Go error: %v", err)
	}
	return res
}

func service(out io.Writer) http.Handler {
	return httpapi.New(slog.New(slog.NewJSONHandler(out, nil)), httpapi.Services{})
}

func checkHeaders(t *testing.T, got map[string]string, extra map[string]string) {
	t.Helper()
	want := map[string]string{"Content-Type": "application/json", "Cache-Control": "no-store", "X-Content-Type-Options": "nosniff"}
	maps.Copy(want, extra)
	if !maps.Equal(got, want) {
		t.Errorf("headers %v, want %v", got, want)
	}
}

func checkLog(t *testing.T, out string, status int, route, code string) map[string]any {
	t.Helper()
	if strings.Count(out, "\n") != 1 {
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
			t.Errorf("error_code %v, want %s", line["error_code"], code)
		}
	}
	if got := slices.Sorted(maps.Keys(line)); !slices.Equal(got, want) {
		t.Errorf("log keys %v, want %v", got, want)
	}
	if line["status"] != float64(status) || line["route"] != route {
		t.Errorf("log %v %v, want %d %s", line["status"], line["route"], status, route)
	}
	if strings.Contains(strings.ToUpper(out), "MARKER") {
		t.Errorf("client data in log: %s", out)
	}
	return line
}

func TestAdapterHealth(t *testing.T) {
	var out bytes.Buffer
	res := invoke(t, service(&out), event(t))
	if res.StatusCode != 200 || res.Body != `{"status":"ok"}` || res.IsBase64Encoded {
		t.Errorf("got %d %q base64=%v", res.StatusCode, res.Body, res.IsBase64Encoded)
	}
	checkHeaders(t, res.Headers, nil)
	if line := checkLog(t, out.String(), 200, "/v1/health", ""); line["request_id"] != "gateway-id-1" {
		t.Errorf("request_id %v, want the API Gateway id", line["request_id"])
	}
}

func TestAdapterErrors(t *testing.T) {
	tests := []struct {
		name, method, path string
		status             int
		route, code, body  string
		extra              map[string]string
	}{
		{"not found", "GET", "/v1/MARKER-path", 404, "unmatched", "not_found",
			`{"error":"not_found","message":"no such resource"}`, nil},
		{"wrong method", "MARKERMETHOD", "/v1/health", 405, "/v1/health", "method_not_allowed",
			`{"error":"method_not_allowed","message":"method not allowed"}`, map[string]string{"Allow": "GET"}},
	}
	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			var out bytes.Buffer
			e := event(t)
			e.RequestContext.HTTP.Method, e.RawPath, e.Body = tc.method, tc.path, "MARKER-body"
			res := invoke(t, service(&out), e)
			if res.StatusCode != tc.status || res.Body != tc.body {
				t.Errorf("got %d %s", res.StatusCode, res.Body)
			}
			checkHeaders(t, res.Headers, tc.extra)
			checkLog(t, out.String(), tc.status, tc.route, tc.code)
		})
	}
}

// Both entry points must agree on odd paths, with no redirect.
func TestPathsMatchNetHTTP(t *testing.T) {
	server := httptest.NewServer(httpapi.New(slog.New(slog.DiscardHandler), httpapi.Services{}))
	defer server.Close()
	const notFound = `{"error":"not_found","message":"no such resource"}`
	paths := map[string]int{
		"/v1/health": 200, "/": 404, "//v1/health": 404, "/v1//health": 404, "/v1/health/": 404,
		"/v1/%68ealth": 404, "/v1%2Fhealth": 404, "/v1/health%2F": 404, "/v1/health%20": 404,
		"/v1/./health": 404, "/v1/x/../health": 404, "/v1/%2e/health": 404, "/v1/health/..": 404,
		"/V1/health": 404, "/v1/h\u00e9alth": 404, "/v1/<health>": 404,
	}
	for path, status := range paths {
		t.Run(path, func(t *testing.T) {
			want := notFound
			if status == 200 {
				want = `{"status":"ok"}`
			}
			e := event(t)
			e.RawPath, e.RawQueryString = path, ""
			res := invoke(t, service(io.Discard), e)
			if res.StatusCode != status || res.Body != want || res.Headers["Location"] != "" {
				t.Errorf("adapter: %d %s %v", res.StatusCode, res.Body, res.Headers)
			}

			// Written by hand so no client tidies the path.
			conn, err := net.Dial("tcp", server.Listener.Addr().String())
			if err != nil {
				t.Fatal(err)
			}
			defer conn.Close()
			if _, err := io.WriteString(conn, "GET "+path+" HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n"); err != nil {
				t.Fatal(err)
			}
			reply, err := http.ReadResponse(bufio.NewReader(conn), nil)
			if err != nil {
				t.Fatal(err)
			}
			defer reply.Body.Close()
			body, err := io.ReadAll(reply.Body)
			if err != nil {
				t.Fatal(err)
			}
			if reply.StatusCode != status || string(body) != want || reply.Header.Get("Location") != "" ||
				reply.Header.Get("Content-Type") != "application/json" {
				t.Errorf("net/http: %d %s %v", reply.StatusCode, body, reply.Header)
			}
		})
	}
}

// capture returns the request the adapter built and the bytes its body yielded.
func capture(t *testing.T, e events.APIGatewayV2HTTPRequest) (r *http.Request, body []byte, readErr error) {
	t.Helper()
	invoke(t, http.HandlerFunc(func(_ http.ResponseWriter, got *http.Request) {
		r = got
		body, readErr = io.ReadAll(got.Body)
	}), e)
	return
}

func TestAdapterRequest(t *testing.T) {
	e := event(t)
	e.RequestContext.HTTP.Method = "POST"
	e.RawPath, e.RawQueryString = "/v1/a%2Fb", "x=1&x=2&y=%20"
	e.Headers = map[string]string{"content-type": "application/json", "x-thing": "a,b"}
	e.Body = `{"a":1}`
	r, body, err := capture(t, e)
	if r.Method != "POST" || r.URL.Path != "/v1/a/b" || r.URL.EscapedPath() != "/v1/a%2Fb" || r.URL.RawQuery != "x=1&x=2&y=%20" {
		t.Errorf("request %s %q %q %q", r.Method, r.URL.Path, r.URL.EscapedPath(), r.URL.RawQuery)
	}
	if got := r.Header.Values("Content-Type"); !slices.Equal(got, []string{"application/json"}) || r.Header.Get("X-Thing") != "a,b" {
		t.Errorf("headers %v", r.Header)
	}
	if err != nil || string(body) != e.Body || r.ContentLength != int64(len(e.Body)) {
		t.Errorf("body %q length %d err %v", body, r.ContentLength, err)
	}
}

func TestAdapterBody(t *testing.T) {
	big := strings.Repeat("\x00\xff", 131072) + "x" // 262145 bytes, one over the limit
	for name, tc := range map[string]struct {
		body    string
		encoded bool
		want    string
	}{
		"empty":           {"", false, ""},
		"plain oversized": {big, false, big},
		"base64":          {base64.StdEncoding.EncodeToString([]byte(`{"a":1}`)), true, `{"a":1}`},
		// The encoded text is over the limit, the decoded body is not.
		"base64 at limit":  {base64.StdEncoding.EncodeToString([]byte(big[:262144])), true, big[:262144]},
		"base64 oversized": {base64.StdEncoding.EncodeToString([]byte(big)), true, big},
	} {
		t.Run(name, func(t *testing.T) {
			e := event(t)
			e.Body, e.IsBase64Encoded = tc.body, tc.encoded
			r, body, err := capture(t, e)
			if err != nil || string(body) != tc.want || r.ContentLength != int64(len(tc.want)) {
				t.Errorf("got %d bytes, length %d, err %v; want %d", len(body), r.ContentLength, err, len(tc.want))
			}
		})
	}
}

func TestAdapterBadBase64(t *testing.T) {
	e := event(t)
	e.Body, e.IsBase64Encoded = "MARKER-not base64!", true
	r, body, err := capture(t, e)
	if err == nil || len(body) != 0 || r.ContentLength != -1 {
		t.Errorf("want a failing body, got %q length %d err %v", body, r.ContentLength, err)
	}

	// No shipped route reads a body, so health still answers; the 400 is covered in httpapi.
	var out bytes.Buffer
	if res := invoke(t, service(&out), e); res.StatusCode != 200 {
		t.Errorf("status %d", res.StatusCode)
	}
	checkLog(t, out.String(), 200, "/v1/health", "")
}

func TestAdapterJoinsReplyHeaders(t *testing.T) {
	res := invoke(t, http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Add("X-Thing", "a")
		w.Header().Add("X-Thing", "b")
	}), event(t))
	if res.StatusCode != 200 || res.Headers["X-Thing"] != "a,b" {
		t.Errorf("got %d %v", res.StatusCode, res.Headers)
	}
}

// No shipped route is rate limited, so a stub stands in for the 429.
func TestAdapterKeepsRetryAfter(t *testing.T) {
	res := invoke(t, http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Retry-After", "2")
		w.WriteHeader(http.StatusTooManyRequests)
	}), event(t))
	if res.StatusCode != 429 || !maps.Equal(res.Headers, map[string]string{"Retry-After": "2"}) {
		t.Errorf("got %d %v", res.StatusCode, res.Headers)
	}
}

// invokeRaw goes through the handler the library builds from what main passes to lambda.Start.
func invokeRaw(t *testing.T, h http.Handler, payload string) (res events.APIGatewayV2HTTPResponse) {
	t.Helper()
	out, err := lambda.NewHandler(adapt(h)).Invoke(context.Background(), []byte(payload))
	if err != nil {
		t.Fatalf("Invoke returned a Go error: %v", err)
	}
	if err := json.Unmarshal(out, &res); err != nil {
		t.Fatalf("reply %q: %v", out, err)
	}
	return res
}

func TestInvokeRoundTrip(t *testing.T) {
	var out bytes.Buffer
	res := invokeRaw(t, service(&out), healthEvent)
	if res.StatusCode != 200 || res.Body != `{"status":"ok"}` || res.IsBase64Encoded {
		t.Errorf("got %d %q base64=%v", res.StatusCode, res.Body, res.IsBase64Encoded)
	}
	checkHeaders(t, res.Headers, nil)
	if line := checkLog(t, out.String(), 200, "/v1/health", ""); line["request_id"] != "gateway-id-1" {
		t.Errorf("request_id %v, want the API Gateway id", line["request_id"])
	}
}

func TestInvokeMalformedEvent(t *testing.T) {
	// The valid members around each fault show that nothing partly decoded is served.
	const route = `"rawPath":"/v1/health","requestContext":{"requestId":"MARKER-id","http":{"method":"GET"}}`
	for name, payload := range map[string]string{
		"not JSON":      "MARKER not json",
		"empty":         "",
		"truncated":     `{"rawPath":"/v1/MARKER`,
		"trailing data": `{` + route + `} MARKER`,
		"array":         `["MARKER"]`,
		"header number": `{` + route + `,"headers":{"MARKER-name":5}}`,
		"query number":  `{` + route + `,"queryStringParameters":{"MARKER-name":5}}`,
	} {
		t.Run(name, func(t *testing.T) {
			var out, std bytes.Buffer
			previous := log.Writer()
			log.SetOutput(&std)
			t.Cleanup(func() { log.SetOutput(previous) })

			res := invokeRaw(t, service(&out), payload)
			if res.StatusCode != 404 || res.Body != `{"error":"not_found","message":"no such resource"}` {
				t.Errorf("got %d %s", res.StatusCode, res.Body)
			}
			checkHeaders(t, res.Headers, nil)
			checkLog(t, out.String(), 404, "unmatched", "not_found")
			if std.Len() != 0 {
				t.Errorf("default log: %q", std.String())
			}
		})
	}
}

// No shipped route replies 204, so a stub stands in.
func TestAdapterNoContent(t *testing.T) {
	res := invokeRaw(t, http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.WriteHeader(http.StatusNoContent)
	}), healthEvent)
	if res.StatusCode != 204 || res.Body != "" || len(res.Headers) != 0 {
		t.Errorf("got %d %q %v", res.StatusCode, res.Body, res.Headers)
	}
}

// The cookies are read as the browser sent them, and not from API Gateway's list, whose names are tidied up. The reply's
// go in a list of their own.
func TestAdapterCookies(t *testing.T) {
	const set = "__Host-a=b; HttpOnly; Secure; SameSite=Strict; Path=/"
	sent := "\u2000__Host-et_web=one; b=2; __Host-et_web=two"
	listed := []string{"__Host-et_web=one", "b=2", "__Host-et_web=two"}
	for name, c := range map[string]struct {
		listed  []string
		headers map[string]string
		want    []string
	}{
		"as sent":              {listed, map[string]string{"x-sent-cookie": sent}, []string{sent}},
		"not copied":           {listed, nil, nil},
		"copied twice":         {listed, map[string]string{"x-sent-cookie": sent, "X-Sent-Cookie": sent}, nil},
		"the caller's own":     {nil, map[string]string{"x-sent-cookie": sent}, nil},
		"an unexpected header": {nil, map[string]string{"cookie": sent}, nil},
		"none":                 {nil, nil, nil},
	} {
		e := event(t)
		e.Cookies, e.Headers = c.listed, c.headers
		r, _, _ := capture(t, e)
		if got := r.Header.Values("Cookie"); !slices.Equal(got, c.want) {
			t.Errorf("%s: %q, want %q", name, got, c.want)
		}
		if got := r.Header.Values("X-Sent-Cookie"); got != nil {
			t.Errorf("%s: the copy is left: %q", name, got)
		}
	}
	res := invoke(t, http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Set-Cookie", set)
		w.WriteHeader(http.StatusNoContent)
	}), event(t))
	if _, joined := res.Headers["Set-Cookie"]; joined || !slices.Equal(res.Cookies, []string{set}) || res.StatusCode != 204 {
		t.Errorf("%d, cookies %q, headers %v", res.StatusCode, res.Cookies, res.Headers)
	}
}
