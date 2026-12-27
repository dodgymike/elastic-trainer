// Command smoke checks a deployed API: health, the error format and refused sign-ins and uploads.
// A pass says nothing about the database, which these checks may not reach.
//
// Usage: smoke BASE_URL (https, or http for loopback). Exit 0 all passed, 1 a check failed, 2 usage.
// It never prints a nonce, token, body, header value or transport error text from the server.
// Only a 503 is retried (the database may be resuming), within one time budget for the whole run.
package main

import (
	"bufio"
	"cmp"
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/json/v2"
	"errors"
	"fmt"
	"io"
	"log"
	"mime"
	"net"
	"net/http"
	"net/http/httptrace"
	"net/netip"
	"net/url"
	"os"
	"slices"
	"strconv"
	"strings"
	"sync/atomic"
	"syscall"
	"time"
)

// madeUp stands in for every credential; no server may accept it.
const madeUp = "smoke-test-not-a-value"

const maxBody = 64 * 1024

type check struct {
	name, method, path string
	headers            map[string]string
	body               string
	want               int
	// extra returns why the reply is wrong, or "". Its text must hold nothing from the reply.
	extra func(h http.Header, body []byte) string
}

var jsonType = map[string]string{"Content-Type": "application/json"}

// Every status from 400 up must also carry the contract's error body.
var checks = []check{
	{"health", "GET", "/v1/health", nil, "", 200, exactBody(`{"status":"ok"}`)},
	{"unknown path", "GET", "/v1/smoke-no-such-path", nil, "", 404, errorCode("not_found")},
	{"wrong method", "DELETE", "/v1/health", nil, "", 405, both(allow("GET"), errorCode("method_not_allowed"))},
	{"nonce", "POST", "/v1/auth/nonce", jsonType, `{}`, 200, nonce},
	{"bad Google sign-in", "POST", "/v1/auth/google", jsonType, `{"idToken":"` + madeUp + `"}`, 401, errorCode("unauthorized")},
	{"upload signed out", "POST", "/v1/results", jsonType, `{"results":[]}`, 401, errorCode("unauthorized")},
	{"upload made-up sign-in", "POST", "/v1/results",
		map[string]string{"Content-Type": "application/json", "Authorization": "Bearer " + madeUp},
		`{"results":[]}`, 401, errorCode("unauthorized")},
	{"bad refresh", "POST", "/v1/auth/refresh", jsonType, `{"refreshToken":"` + madeUp + `"}`, 401, errorCode("unauthorized")},
}

func exactBody(want string) func(http.Header, []byte) string {
	return func(_ http.Header, body []byte) string {
		if string(body) != want {
			return "unexpected body"
		}
		return ""
	}
}

func object(body []byte) map[string]any {
	var m map[string]any
	if json.Unmarshal(body, &m) != nil {
		return nil
	}
	return m
}

func errorCode(want string) func(http.Header, []byte) string {
	return func(_ http.Header, body []byte) string {
		if object(body)["error"] != want {
			return "error code is not " + want
		}
		return ""
	}
}

func allow(want string) func(http.Header, []byte) string {
	return func(h http.Header, _ []byte) string {
		if !slices.Equal(h.Values("Allow"), []string{want}) {
			return "Allow is not " + want
		}
		return ""
	}
}

// both gives the first reason either has.
func both(a, b func(http.Header, []byte) string) func(http.Header, []byte) string {
	return func(h http.Header, body []byte) string { return cmp.Or(a(h, body), b(h, body)) }
}

func nonce(_ http.Header, body []byte) string {
	m := object(body)
	if s, ok := m["nonce"].(string); !ok || s == "" {
		return "no nonce"
	}
	if m["expiresIn"] != float64(600) {
		return "expiresIn is not 600"
	}
	return ""
}

// settings are the client's; tests change them.
type settings struct {
	roots        *x509.CertPool // nil means the system's
	timeout      time.Duration  // per request, long enough for a Lambda cold start
	plainTimeout time.Duration  // for the plain HTTP probe
	plainAddr    string         // host:port of that probe; empty means the base host, port 80
	budget       time.Duration  // for all 503 retries of a run, from the first 503
	second       time.Duration  // the length of one Retry-After second
}

var defaults = settings{timeout: 10 * time.Second, plainTimeout: 4 * time.Second,
	budget: 60 * time.Second, second: time.Second}

func parseBase(raw string) (*url.URL, error) {
	u, err := url.Parse(raw)
	// The parse error would quote the input, which may hold a password.
	if err != nil || u.Opaque != "" || u.Hostname() == "" {
		return nil, errors.New("not a URL with a host")
	}
	switch {
	case u.User != nil:
		return nil, errors.New("user information is not allowed")
	case u.Path != "" && u.Path != "/", u.RawPath != "":
		return nil, errors.New("a path is not allowed")
	case u.RawQuery != "" || u.ForceQuery || strings.Contains(raw, "#"):
		return nil, errors.New("a query or fragment is not allowed")
	case u.Scheme == "https":
		return u, nil
	case u.Scheme != "http":
		return nil, errors.New("the scheme must be https")
	}
	ip, err := netip.ParseAddr(u.Hostname())
	if u.Hostname() != "localhost" && (err != nil || !ip.IsLoopback()) {
		return nil, errors.New("http is only for loopback; use https")
	}
	return u, nil
}

// run checks the service at base, reports to out and returns the exit status.
func run(base string, s settings, out io.Writer) int {
	u, err := parseBase(base)
	if err != nil {
		fmt.Fprintln(out, "smoke:", err)
		return 2
	}
	// No proxy, no reuse (so the transport resends nothing), HTTP/1.1, and RoundTrip follows no redirect.
	transport := &http.Transport{
		TLSClientConfig:    &tls.Config{MinVersion: tls.VersionTLS12, RootCAs: s.roots},
		DisableKeepAlives:  true,
		DisableCompression: true,
	}
	fmt.Fprintln(out, "note: a pass says nothing about the database, which these checks may not reach")
	var total int
	var failed []string
	report := func(name, problem, note string) {
		total++
		if problem == "" {
			fmt.Fprintf(out, "ok   %s%s\n", name, note)
			return
		}
		failed = append(failed, name)
		fmt.Fprintf(out, "FAIL %s: %s%s\n", name, problem, note)
	}
	var deadline time.Time // of all retries; set by the first 503
	for _, c := range checks {
		start, timeout, tries := time.Now(), s.timeout, 1
		var problem string
		for {
			var wait time.Duration
			problem = do(transport, u.Scheme+"://"+u.Host, c, timeout, s.second, &wait)
			if wait == 0 {
				break
			}
			if deadline.IsZero() {
				deadline = time.Now().Add(s.budget)
			}
			if wait >= time.Until(deadline) {
				break
			}
			time.Sleep(wait)
			// A context with no time left fails at once.
			timeout = min(s.timeout, time.Until(deadline))
			tries++
		}
		note := ""
		if tries > 1 {
			note = fmt.Sprintf(" (after %d s, %d tries)", time.Since(start).Round(time.Second)/time.Second, tries)
		}
		report(c.name, problem, note)
	}
	if u.Scheme == "https" {
		problem, note := plain(u.Hostname(), s)
		report("plain HTTP", problem, note)
	}
	fmt.Fprintf(out, "%d of %d checks passed\n", total-len(failed), total)
	if len(failed) > 0 {
		fmt.Fprintln(out, "failed:", strings.Join(failed, ", "))
		return 1
	}
	return 0
}

// retryAfter is the wait a 503 asks for: at least 1 second, 5 if it does not say in plain digits.
func retryAfter(h http.Header, second time.Duration) time.Duration {
	n := uint64(5)
	if v := h.Get("Retry-After"); v != "" && strings.Trim(v, "0123456789") == "" {
		n, _ = strconv.ParseUint(v, 10, 64) // too many digits give the largest value
	}
	// The upper limit keeps the multiplication from overflowing.
	return time.Duration(min(max(n, 1), 1e9)) * second
}

// do sends one check's request once and returns why it failed, or "".
// On a 503 it also sets wait, the pause before another try.
func do(transport http.RoundTripper, origin string, c check, timeout, second time.Duration, wait *time.Duration) string {
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()
	var tlsFailed atomic.Bool
	ctx = httptrace.WithClientTrace(ctx, &httptrace.ClientTrace{
		TLSHandshakeDone: func(_ tls.ConnectionState, err error) { tlsFailed.Store(err != nil) },
	})
	req, err := http.NewRequestWithContext(ctx, c.method, origin+c.path, strings.NewReader(c.body))
	if err != nil {
		return "cannot build the request"
	}
	for name, value := range c.headers {
		req.Header.Set(name, value)
	}
	res, err := transport.RoundTrip(req)
	if err != nil {
		return class(err, tlsFailed.Load())
	}
	defer res.Body.Close()
	if res.StatusCode == http.StatusServiceUnavailable {
		*wait = retryAfter(res.Header, second)
	}
	body, err := io.ReadAll(io.LimitReader(res.Body, maxBody+1))
	switch {
	case err != nil:
		return class(err, false)
	case len(body) > maxBody:
		return "reply is too large"
	case res.StatusCode != c.want:
		return fmt.Sprintf("status %d, want %d", res.StatusCode, c.want)
	}
	types := res.Header.Values("Content-Type")
	mediaType, _, err := mime.ParseMediaType(res.Header.Get("Content-Type"))
	switch {
	case len(types) != 1 || err != nil || mediaType != "application/json":
		return "Content-Type is not application/json"
	case !slices.Equal(res.Header.Values("Cache-Control"), []string{"no-store"}):
		return "Cache-Control is not no-store"
	case !slices.Equal(res.Header.Values("X-Content-Type-Options"), []string{"nosniff"}):
		return "X-Content-Type-Options is not nosniff"
	}
	if c.want >= 400 {
		m := object(body)
		code, _ := m["error"].(string)
		message, _ := m["message"].(string)
		if code == "" || message == "" {
			return "not our JSON error body"
		}
	}
	if c.extra != nil {
		return c.extra(res.Header, body)
	}
	return ""
}

// class names a transport failure without its text, which can quote the server's bytes.
func class(err error, tlsFailed bool) string {
	var netErr net.Error
	var opErr *net.OpError
	switch {
	case errors.Is(err, context.DeadlineExceeded), errors.As(err, &netErr) && netErr.Timeout():
		return "timeout"
	case tlsFailed:
		return "TLS failed"
	case errors.As(err, &opErr), errors.Is(err, io.EOF):
		return "connection failed"
	}
	return "bad reply"
}

// plain passes when port 80 serves nothing: no connection, a connection closed without a reply, a redirect to
// https on the same host, or a 403. It returns why it failed, or "", and a note for the output line.
func plain(host string, s settings) (problem, note string) {
	addr := s.plainAddr
	if addr == "" {
		addr = net.JoinHostPort(host, "80")
	}
	deadline := time.Now().Add(s.plainTimeout)
	conn, err := (&net.Dialer{Deadline: deadline}).Dial("tcp", addr)
	if err != nil {
		var dns *net.DNSError
		switch {
		case errors.As(err, &dns):
		case timedOut(err):
			return "", " (could not connect: timeout)"
		case notServing(err):
			return "", ""
		}
		return "connection failed", ""
	}
	defer conn.Close()
	_ = conn.SetDeadline(deadline)
	header := host
	if strings.Contains(host, ":") {
		header = "[" + host + "]"
	}
	// A write error shows up in the read below.
	_, _ = fmt.Fprintf(conn, "GET /v1/health HTTP/1.1\r\nHost: %s\r\nConnection: close\r\n\r\n", header)
	reader := bufio.NewReader(io.LimitReader(conn, maxBody))
	if _, err := reader.Peek(1); err != nil {
		switch {
		case timedOut(err):
			return "no answer on port 80", ""
		case notServing(err):
			return "", ""
		}
		return "connection failed", ""
	}
	res, err := http.ReadResponse(reader, nil)
	if err != nil {
		return "bad reply", ""
	}
	defer res.Body.Close()
	location, err := url.Parse(res.Header.Get("Location"))
	switch {
	case res.StatusCode == http.StatusForbidden:
		return "", ""
	case res.StatusCode >= 300 && res.StatusCode < 400 && err == nil && location.Scheme == "https" &&
		strings.EqualFold(location.Hostname(), host):
		return "", ""
	}
	return fmt.Sprintf("served over plain HTTP, status %d", res.StatusCode), ""
}

// notServing reports a refused, reset or closed connection.
func notServing(err error) bool {
	return errors.Is(err, syscall.ECONNREFUSED) || errors.Is(err, syscall.ECONNRESET) || errors.Is(err, io.EOF)
}

func timedOut(err error) bool {
	var netErr net.Error
	return errors.As(err, &netErr) && netErr.Timeout()
}

func main() {
	// net/http can log server bytes through the default logger.
	log.SetOutput(io.Discard)
	if len(os.Args) != 2 {
		fmt.Fprintln(os.Stderr, "usage: smoke BASE_URL")
		os.Exit(2)
	}
	os.Exit(run(os.Args[1], defaults, os.Stdout))
}
