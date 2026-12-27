package main

import (
	"bufio"
	"crypto/tls"
	"crypto/x509"
	"encoding/json/v2"
	"io"
	"log"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"testing"
	"time"
)

// marker stands for anything the server says that must never be printed.
const marker = "Sup3rSecretMarker"

const asMain = "SMOKE_TEST_AS_MAIN"

// dbNote opens every run.
const dbNote = "note: a pass says nothing about the database, which these checks may not reach\n"

func TestMain(m *testing.M) {
	if os.Getenv(asMain) != "" {
		main()
		os.Exit(0)
	}
	os.Exit(m.Run())
}

type reply struct {
	status int
	header http.Header
	body   string
}

type request struct{ method, path, auth, contentType, body string }

const bearer = "Bearer " + madeUp

// wanted is every request a full run makes, in order, keyed by the check's name.
var wanted = []struct {
	name string
	request
}{
	{"health", request{"GET", "/v1/health", "", "", ""}},
	{"unknown path", request{"GET", "/v1/smoke-no-such-path", "", "", ""}},
	{"wrong method", request{"DELETE", "/v1/health", "", "", ""}},
	{"nonce", request{"POST", "/v1/auth/nonce", "", "application/json", `{}`}},
	{"bad Google sign-in", request{"POST", "/v1/auth/google", "", "application/json", `{"idToken":"` + madeUp + `"}`}},
	{"upload signed out", request{"POST", "/v1/results", "", "application/json", `{"results":[]}`}},
	{"upload made-up sign-in", request{"POST", "/v1/results", bearer, "application/json", `{"results":[]}`}},
	{"bad refresh", request{"POST", "/v1/auth/refresh", "", "application/json", `{"refreshToken":"` + madeUp + `"}`}},
}

func good(name string) reply {
	r := reply{http.StatusUnauthorized, http.Header{
		"Content-Type":           {"application/json"},
		"Cache-Control":          {"no-store"},
		"X-Content-Type-Options": {"nosniff"},
	}, `{"error":"unauthorized","message":"` + marker + `"}`}
	switch name {
	case "health":
		r.status, r.body = 200, `{"status":"ok"}`
	case "unknown path":
		r.status, r.body = 404, `{"error":"not_found","message":"`+marker+`"}`
	case "wrong method":
		r.status, r.body = 405, `{"error":"method_not_allowed","message":"`+marker+`"}`
		r.header.Set("Allow", "GET")
	case "nonce":
		r.status, r.body = 200, `{"nonce":"`+marker+`","expiresIn":600}`
	}
	return r
}

// fake answers as a correct service except where break_ changes a reply, and records every request.
type fake struct {
	t      *testing.T
	break_ map[string]func(http.ResponseWriter, *http.Request, *reply) bool // true: already answered
	mu     sync.Mutex
	seen   []request
}

func (f *fake) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	body, _ := io.ReadAll(r.Body)
	got := request{r.Method, r.URL.Path, r.Header.Get("Authorization"), r.Header.Get("Content-Type"), string(body)}
	f.mu.Lock()
	f.seen = append(f.seen, got)
	f.mu.Unlock()
	if r.URL.Path == "/v1/results" {
		var upload struct {
			Results []any `json:"results"`
		}
		if err := json.Unmarshal(body, &upload); err != nil || upload.Results == nil || len(upload.Results) != 0 {
			f.t.Errorf("an upload did not carry an empty results list: %q", body)
		}
	}
	for _, w2 := range wanted {
		if w2.request != got {
			continue
		}
		res := good(w2.name)
		if change := f.break_[w2.name]; change != nil && change(w, r, &res) {
			return
		}
		for name, values := range res.header {
			w.Header()[name] = values
		}
		w.WriteHeader(res.status)
		_, _ = io.WriteString(w, res.body)
		return
	}
	f.t.Errorf("unexpected request %+v", got)
	w.WriteHeader(http.StatusTeapot)
}

func (f *fake) requests() []request {
	f.mu.Lock()
	defer f.mu.Unlock()
	return slices.Clone(f.seen)
}

var quick = settings{timeout: 5 * time.Second, plainTimeout: 5 * time.Second,
	budget: time.Second, second: time.Millisecond}

func smoke(t *testing.T, base string, s settings) (int, string) {
	t.Helper()
	var out strings.Builder
	code := run(base, s, &out)
	if text := out.String(); strings.Contains(text, marker) || strings.Contains(text, madeUp) {
		t.Errorf("the output holds a secret:\n%s", text)
	}
	return code, out.String()
}

// onlyFailure asserts that exactly the named check of total failed, for the given reason.
func onlyFailure(t *testing.T, code int, out, name, reason string, total int) {
	t.Helper()
	var failures []string
	for line := range strings.Lines(out) {
		if strings.HasPrefix(line, "FAIL ") {
			failures = append(failures, strings.TrimSpace(line))
		}
	}
	if code != 1 || len(failures) != 1 || failures[0] != "FAIL "+name+": "+reason {
		t.Errorf("exit %d, failures %q; want only %q: %q", code, failures, name, reason)
	}
	summary := strings.Join([]string{"", itoa(total - 1), " of ", itoa(total), " checks passed\nfailed: ", name, "\n"}, "")
	if !strings.HasSuffix(out, summary) {
		t.Errorf("output does not end with %q:\n%s", summary, out)
	}
}

func itoa(n int) string { return string(rune('0' + n)) }

func checkRequests(t *testing.T, got []request) {
	t.Helper()
	var want []request
	for _, w := range wanted {
		want = append(want, w.request)
	}
	if !slices.Equal(got, want) {
		t.Errorf("requests:\n%+v\nwant exactly:\n%+v", got, want)
	}
}

func TestGoodServer(t *testing.T) {
	f := &fake{t: t}
	server := httptest.NewServer(f)
	defer server.Close()
	for _, base := range []string{server.URL, server.URL + "/"} {
		f.seen = nil
		code, out := smoke(t, base, quick)
		var want strings.Builder
		want.WriteString(dbNote)
		for _, w := range wanted {
			want.WriteString("ok   " + w.name + "\n")
		}
		want.WriteString("8 of 8 checks passed\n")
		if code != 0 || out != want.String() {
			t.Errorf("exit %d:\n%s", code, out)
		}
		checkRequests(t, f.requests())
	}
}

func TestEachFaultFailsOnlyItsCheck(t *testing.T) {
	edit := func(f func(*reply)) change {
		return func(_ http.ResponseWriter, _ *http.Request, r *reply) bool { f(r); return false }
	}
	status := func(n int) change { return edit(func(r *reply) { r.status = n }) }
	body := func(s string) change { return edit(func(r *reply) { r.body = s }) }
	set := func(name string, values ...string) change {
		return edit(func(r *reply) { r.header[name] = values })
	}
	drop := func(name string) change { return edit(func(r *reply) { delete(r.header, name) }) }
	raw := func(bytes string) change {
		return func(w http.ResponseWriter, _ *http.Request, _ *reply) bool {
			conn, _, err := http.NewResponseController(w).Hijack()
			if err != nil {
				return false
			}
			_, _ = io.WriteString(conn, bytes)
			_ = conn.Close()
			return true
		}
	}
	// A valid nonce reply padded to the given size.
	sized := func(n int) string {
		head, tail := `{"nonce":"`, `","expiresIn":600}`
		return head + strings.Repeat("a", n-len(head)-len(tail)) + tail
	}

	type fault struct {
		check, fault, reason string
		change               change
	}
	var faults []fault
	add := func(check, name, reason string, c change) { faults = append(faults, fault{check, name, reason, c}) }

	for _, w := range wanted {
		n, want := w.name, good(w.name).status
		add(n, "status 500", "status 500, want "+status3(want), status(500))
		add(n, "no Content-Type", "Content-Type is not application/json", set("Content-Type"))
		add(n, "text Content-Type", "Content-Type is not application/json", set("Content-Type", "text/"+marker))
		add(n, "two Content-Types", "Content-Type is not application/json",
			set("Content-Type", "application/json", "application/json"))
		add(n, "no Cache-Control", "Cache-Control is not no-store", drop("Cache-Control"))
		add(n, "wrong Cache-Control", "Cache-Control is not no-store", set("Cache-Control", "max-age=60, "+marker))
		add(n, "no nosniff", "X-Content-Type-Options is not nosniff", drop("X-Content-Type-Options"))
		add(n, "wrong nosniff", "X-Content-Type-Options is not nosniff", set("X-Content-Type-Options", marker))
		add(n, "oversized", "reply is too large", body(strings.Repeat(marker, maxBody/len(marker)+1)))
		add(n, "malformed status line", "bad reply", raw("HTTP/1.1 "+marker+"\r\n\r\n"))
		add(n, "malformed header", "bad reply", raw("HTTP/1.1 200 OK\r\n"+marker+"\r\n\r\n"))
		add(n, "closed without a reply", "connection failed", raw(""))
		add(n, "cut off body", "bad reply", raw("HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\n"+marker))
		add(n, "redirect", "status 302, want "+status3(want), edit(func(r *reply) {
			r.status = 302
			r.header.Set("Location", "/v1/health?"+marker)
		}))
		if want >= 400 {
			const reason = "not our JSON error body"
			add(n, "API Gateway body", reason, body(`{"message":"Not Found"}`))
			add(n, "no message", reason, body(`{"error":"x"}`))
			add(n, "numeric error", reason, body(`{"error":1,"message":"x"}`))
			add(n, "HTML error", reason, body("<html>"+marker))
			add(n, "array error", reason, body(`["`+marker+`"]`))
		}
		if want == 401 {
			for _, code := range []string{"account_gone", "invalid_token", "forbidden", marker} {
				add(n, "error code "+code, "error code is not unauthorized",
					body(`{"error":"`+code+`","message":"x"}`))
			}
			add(n, "accepts the made-up value", "status 200, want 401", edit(func(r *reply) {
				r.status, r.body = 200, `{"accessToken":"`+marker+`"}`
			}))
		}
	}
	for _, code := range []string{"not_found", "unauthorized", marker} {
		add("wrong method", "error code "+code, "error code is not method_not_allowed",
			body(`{"error":"`+code+`","message":"x"}`))
	}
	add("unknown path", "API Gateway 404", "not our JSON error body", body(`{"message":"Not Found"}`))
	add("unknown path", "other error code", "error code is not not_found", body(`{"error":"`+marker+`","message":"x"}`))
	for _, b := range []string{`{"status":"ok"}` + "\n", `{"status":"` + marker + `"}`, "", `{}`} {
		add("health", "body "+b, "unexpected body", body(b))
	}
	add("wrong method", "no Allow", "Allow is not GET", drop("Allow"))
	add("wrong method", "wider Allow", "Allow is not GET", set("Allow", "GET, DELETE"))
	add("wrong method", "other Allow", "Allow is not GET", set("Allow", marker))
	add("wrong method", "two Allows", "Allow is not GET", set("Allow", "GET", "GET"))
	for _, b := range []string{
		`{"expiresIn":600}`, `{"nonce":"","expiresIn":600}`, `{"nonce":1,"expiresIn":600}`, `[]`, marker,
		`{"nonce":"a","nonce":"b","expiresIn":600}`,
	} {
		add("nonce", "body "+b, "no nonce", body(b))
	}
	for _, v := range []string{``, `,"expiresIn":300`, `,"expiresIn":601`, `,"expiresIn":"600"`, `,"expiresIn":{}`} {
		add("nonce", "expiry "+v, "expiresIn is not 600", body(`{"nonce":"`+marker+`"`+v+`}`))
	}
	add("nonce", "one byte too large", "reply is too large", body(sized(maxBody+1)))

	for _, tc := range faults {
		t.Run(tc.check+"/"+tc.fault, func(t *testing.T) {
			f := &fake{t: t, break_: map[string]func(http.ResponseWriter, *http.Request, *reply) bool{tc.check: tc.change}}
			server := httptest.NewServer(f)
			defer server.Close()
			code, out := smoke(t, server.URL, quick)
			onlyFailure(t, code, out, tc.check, tc.reason, len(wanted))
			// One request per check: nothing is retried and no redirect is followed.
			checkRequests(t, f.requests())
		})
	}

	t.Run("largest allowed reply passes", func(t *testing.T) {
		f := &fake{t: t, break_: map[string]func(http.ResponseWriter, *http.Request, *reply) bool{
			"nonce": body(sized(maxBody)),
		}}
		server := httptest.NewServer(f)
		defer server.Close()
		if code, out := smoke(t, server.URL, quick); code != 0 {
			t.Errorf("exit %d:\n%s", code, out)
		}
	})
}

func status3(n int) string { return itoa(n/100) + itoa(n/10%10) + itoa(n%10) }

func TestSlowServerTimesOut(t *testing.T) {
	for _, stall := range []string{"before the headers", "inside the body"} {
		t.Run(stall, func(t *testing.T) {
			release := make(chan struct{})
			f := &fake{t: t, break_: map[string]func(http.ResponseWriter, *http.Request, *reply) bool{
				"health": func(w http.ResponseWriter, r *http.Request, _ *reply) bool {
					if stall == "inside the body" {
						_, _ = io.WriteString(w, `{"sta`)
						_ = http.NewResponseController(w).Flush()
					}
					select {
					case <-r.Context().Done():
					case <-release:
					}
					return true
				},
			}}
			server := httptest.NewServer(f)
			defer server.Close()
			defer close(release)
			s := quick
			s.timeout = 200 * time.Millisecond
			result := make(chan string, 1)
			var code int
			go func() {
				var out strings.Builder
				code = run(server.URL, s, &out)
				result <- out.String()
			}()
			select {
			case out := <-result:
				onlyFailure(t, code, out, "health", "timeout", len(wanted))
			case <-time.After(20 * time.Second):
				t.Fatal("the short timeout was not applied")
			}
		})
	}
}

// listen serves each connection with handle and counts what it reads; all are closed at the end.
func listen(t *testing.T, handle func(net.Conn)) string {
	t.Helper()
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	var mu sync.Mutex
	var conns []net.Conn
	var wg sync.WaitGroup
	wg.Go(func() {
		for {
			conn, err := l.Accept()
			if err != nil {
				return
			}
			mu.Lock()
			conns = append(conns, conn)
			mu.Unlock()
			wg.Go(func() { handle(conn) })
		}
	})
	t.Cleanup(func() {
		_ = l.Close()
		mu.Lock()
		for _, c := range conns {
			_ = c.Close()
		}
		mu.Unlock()
		wg.Wait()
	})
	return l.Addr().String()
}

// closing accepts every connection and closes it at once. The listener stays open, so the port stays ours.
func closing(t *testing.T) string {
	t.Helper()
	return listen(t, func(conn net.Conn) { _ = conn.Close() })
}

// refusing is a loopback address that refuses connections: its port is bound, so no one else can take it,
// but nothing listens on it.
func refusing(t *testing.T) string {
	t.Helper()
	fd, err := syscall.Socket(syscall.AF_INET, syscall.SOCK_STREAM, 0)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = syscall.Close(fd) })
	if err := syscall.Bind(fd, &syscall.SockaddrInet4{Addr: [4]byte{127, 0, 0, 1}}); err != nil {
		t.Fatal(err)
	}
	bound, err := syscall.Getsockname(fd)
	if err != nil {
		t.Fatal(err)
	}
	return net.JoinHostPort("127.0.0.1", strconv.Itoa(bound.(*syscall.SockaddrInet4).Port))
}

// tlsFake is a correct service over TLS, with the settings that trust it.
func tlsFake(t *testing.T, config *tls.Config) (*fake, *httptest.Server, settings) {
	t.Helper()
	f := &fake{t: t}
	server := httptest.NewUnstartedServer(f)
	server.TLS = config
	server.Config.ErrorLog = log.New(io.Discard, "", 0)
	server.StartTLS()
	t.Cleanup(server.Close)
	s := quick
	s.roots = x509.NewCertPool()
	s.roots.AddCert(server.Certificate())
	return f, server, s
}

func TestTLS(t *testing.T) {
	noPlain := closing(t)

	allTLSFail := func(t *testing.T, code int, out string) {
		t.Helper()
		if code != 1 || strings.Count(out, ": TLS failed\n") != len(wanted) || !strings.Contains(out, "ok   plain HTTP\n") ||
			!strings.Contains(out, "1 of 9 checks passed\n") {
			t.Errorf("exit %d:\n%s", code, out)
		}
	}

	t.Run("trusted", func(t *testing.T) {
		f, server, s := tlsFake(t, nil)
		s.plainAddr = noPlain
		code, out := smoke(t, server.URL, s)
		if code != 0 || !strings.HasSuffix(out, "ok   plain HTTP\n9 of 9 checks passed\n") {
			t.Errorf("exit %d:\n%s", code, out)
		}
		checkRequests(t, f.requests())
	})
	t.Run("untrusted", func(t *testing.T) {
		f, server, s := tlsFake(t, nil)
		s.plainAddr, s.roots = noPlain, x509.NewCertPool()
		code, out := smoke(t, server.URL, s)
		allTLSFail(t, code, out)
		if got := f.requests(); len(got) != 0 {
			t.Errorf("requests reached an untrusted server: %+v", got)
		}
	})
	t.Run("older than TLS 1.2", func(t *testing.T) {
		_, server, s := tlsFake(t, &tls.Config{MinVersion: tls.VersionTLS10, MaxVersion: tls.VersionTLS11})
		s.plainAddr = noPlain
		code, out := smoke(t, server.URL, s)
		allTLSFail(t, code, out)
	})
}

func TestPlainHTTPProbe(t *testing.T) {
	answer := func(text string, got chan<- *http.Request) func(net.Conn) {
		return func(conn net.Conn) {
			defer conn.Close()
			r, err := http.ReadRequest(bufio.NewReader(conn))
			if err != nil {
				return
			}
			got <- r
			_, _ = io.WriteString(conn, text)
		}
	}
	status := func(line string, headers ...string) string {
		return "HTTP/1.1 " + line + "\r\n" + strings.Join(append(headers, "Content-Length: 0"), "\r\n") + "\r\n\r\n"
	}
	served := func(code string) string { return "served over plain HTTP, status " + code }
	cases := []struct{ name, text, reason string }{
		{"https redirect 301", status("301 Moved", "Location: https://127.0.0.1/v1/health"), ""},
		{"https redirect 308 with a port", status("308 Moved", "Location: https://127.0.0.1:443/"), ""},
		{"redirect to another host", status("301 Moved", "Location: https://example.com/v1/health"), served("301")},
		{"redirect to a longer host", status("301 Moved", "Location: https://127.0.0.1.example.com/"), served("301")},
		{"redirect with the host as user", status("301 Moved", "Location: https://127.0.0.1@example.com/"), served("301")},
		{"http redirect to the same host", status("301 Moved", "Location: http://127.0.0.1/"), served("301")},
		{"scheme-relative redirect", status("302 Found", "Location: //127.0.0.1/"), served("302")},
		{"forbidden", status("403 Forbidden"), ""},
		{"closed", "", ""},
		{"served 200", status("200 " + marker), served("200")},
		{"served 404", status("404 Not Found"), served("404")},
		{"served 401", status("401 Unauthorized"), served("401")},
		{"http redirect", status("301 Moved", "Location: http://example.com/"+marker), served("301")},
		{"relative redirect", status("302 Found", "Location: /"+marker), served("302")},
		{"redirect to nowhere", status("302 Found"), served("302")},
		{"https without a host", status("302 Found", "Location: https:/"+marker), served("302")},
		{"https Location on a 200", status("200 OK", "Location: https://example.com/"), served("200")},
		{"garbage", marker + "\r\n\r\n", "bad reply"},
		{"half a status line", "HTTP/1.1 " + marker, "bad reply"},
	}
	run1 := func(t *testing.T, addr, reason string) {
		t.Helper()
		_, server, s := tlsFake(t, nil)
		s.plainAddr = addr
		code, out := smoke(t, server.URL, s)
		if reason != "" {
			onlyFailure(t, code, out, "plain HTTP", reason, 9)
		} else if code != 0 || !strings.HasSuffix(out, "ok   plain HTTP\n9 of 9 checks passed\n") {
			t.Errorf("exit %d:\n%s", code, out)
		}
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			got := make(chan *http.Request, 10)
			run1(t, listen(t, answer(tc.text, got)), tc.reason)
			if len(got) != 1 {
				t.Fatalf("%d plain requests, want 1", len(got))
			}
			r := <-got
			if r.Method != "GET" || r.URL.Path != "/v1/health" || r.Header.Get("Authorization") != "" || r.ContentLength != 0 {
				t.Errorf("plain request %s %s %v", r.Method, r.URL, r.Header)
			}
		})
	}
	// Accepted but not answered in time. A short probe timeout, still long enough to connect.
	for _, tc := range []struct {
		name, early, late, reason string
	}{
		{"silent", "", "", "no answer on port 80"},
		{"answers too late", "", status("403 Forbidden"), "no answer on port 80"},
		{"stalls in the status line", "HTTP/1.1 ", "403 Forbidden\r\n\r\n", "bad reply"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			addr := listen(t, func(conn net.Conn) {
				_, _ = io.WriteString(conn, tc.early)
				// Returns when the client gives up, or at the cleanup.
				_, _ = io.Copy(io.Discard, conn)
				_, _ = io.WriteString(conn, tc.late)
			})
			_, server, s := tlsFake(t, nil)
			s.plainAddr, s.plainTimeout = addr, time.Second
			code, out := smoke(t, server.URL, s)
			onlyFailure(t, code, out, "plain HTTP", tc.reason, 9)
		})
	}
	t.Run("connect timeout", func(t *testing.T) {
		// The deadline has passed before the dial starts: a connect timeout with no network involved.
		got := make(chan *http.Request, 10)
		_, server, s := tlsFake(t, nil)
		s.plainAddr, s.plainTimeout = listen(t, answer(status("200 OK"), got)), time.Nanosecond
		code, out := smoke(t, server.URL, s)
		want := "ok   plain HTTP (could not connect: timeout)\n9 of 9 checks passed\n"
		if code != 0 || !strings.HasSuffix(out, want) || len(got) != 0 {
			t.Errorf("exit %d, %d plain requests:\n%s", code, len(got), out)
		}
	})
	t.Run("refused port", func(t *testing.T) {
		run1(t, refusing(t), "")
	})
	t.Run("name does not resolve", func(t *testing.T) {
		run1(t, "nowhere.invalid:80", "connection failed")
	})
	t.Run("name lookup times out", func(t *testing.T) {
		// Unlike a connect timeout, this is not a sign that nothing listens.
		s := quick
		s.plainAddr, s.plainTimeout = "nowhere.invalid:80", time.Nanosecond
		if problem, note := plain("nowhere.invalid", s); problem != "connection failed" || note != "" {
			t.Errorf("%q %q", problem, note)
		}
	})
	t.Run("not made for loopback http", func(t *testing.T) {
		got := make(chan *http.Request, 10)
		server := httptest.NewServer(&fake{t: t})
		defer server.Close()
		s := quick
		s.plainAddr = listen(t, answer(status("200 OK"), got))
		code, out := smoke(t, server.URL, s)
		if code != 0 || !strings.HasSuffix(out, "8 of 8 checks passed\n") || strings.Contains(out, "plain HTTP") ||
			len(got) != 0 {
			t.Errorf("exit %d, %d plain requests:\n%s", code, len(got), out)
		}
	})
}

func TestPlainHTTPHost(t *testing.T) {
	for _, tc := range []struct{ host, location, header, problem string }{
		{"api.trainer-dev.example.com", "https://API.Trainer-Dev.example.com/", "api.trainer-dev.example.com", ""},
		{"API.trainer-dev.example.com", "https://api.trainer-dev.example.com/", "API.trainer-dev.example.com", ""},
		{"::1", "https://[::1]/", "[::1]", ""},
		{"api.trainer-dev.example.com", "https://trainer-dev.example.com/", "api.trainer-dev.example.com",
			"served over plain HTTP, status 301"},
	} {
		hosts := make(chan string, 1)
		s := quick
		s.plainAddr = listen(t, func(conn net.Conn) {
			defer conn.Close()
			if r, err := http.ReadRequest(bufio.NewReader(conn)); err == nil {
				hosts <- r.Host
				_, _ = io.WriteString(conn, "HTTP/1.1 301 Moved\r\nLocation: "+tc.location+
					"\r\nContent-Length: 0\r\n\r\n")
			}
		})
		problem, note := plain(tc.host, s)
		if problem != tc.problem || note != "" {
			t.Errorf("%s to %s: %q %q, want %q", tc.host, tc.location, problem, note, tc.problem)
		}
		select {
		case got := <-hosts:
			if got != tc.header {
				t.Errorf("%s: Host %q, want %q", tc.host, got, tc.header)
			}
		default:
			t.Errorf("%s: no request arrived", tc.host)
		}
	}
}

func TestBaseURL(t *testing.T) {
	for _, base := range []string{
		"https://example.com", "https://example.com/", "https://example.com:8443", "HTTPS://example.com",
		"http://localhost:8080", "http://127.0.0.1:1", "http://[::1]:8080",
	} {
		if _, err := parseBase(base); err != nil {
			t.Errorf("%q refused: %v", base, err)
		}
	}
	for _, base := range []string{
		"", marker, "example.com", "//example.com", "ftp://example.com", "https://", "https://:443", "https:example.com",
		"mailto:x@example.com", "https://user:" + marker + "@example.com", "https://" + marker + "@example.com",
		"https://example.com/v1", "https://example.com//", "https://example.com/%2F",
		"https://example.com?k=" + marker, "https://example.com?", "https://example.com#" + marker,
		"https://example.com#", "https://example.com:" + marker, "https://%zz" + marker,
		"http://example.com", "http://192.0.2.1", "http://localhost.example.com", "http://127.0.0.1.example.com",
		"http://[2001:db8::1]",
	} {
		s := quick
		s.timeout, s.plainTimeout = time.Millisecond, time.Millisecond
		code, out := smoke(t, base, s)
		if code != 2 || !strings.HasPrefix(out, "smoke: ") || strings.Count(out, "\n") != 1 {
			t.Errorf("%q: exit %d, output %q", base, code, out)
		}
	}
}

func TestCommand(t *testing.T) {
	command := func(args ...string) (int, string) {
		cmd := exec.Command(os.Args[0], args...)
		cmd.Env = append(os.Environ(), asMain+"=1")
		out, _ := cmd.CombinedOutput()
		if strings.Contains(string(out), marker) {
			t.Errorf("the output holds a secret:\n%s", out)
		}
		return cmd.ProcessState.ExitCode(), string(out)
	}
	for _, args := range [][]string{nil, {"https://example.com", marker}} {
		if code, out := command(args...); code != 2 || out != "usage: smoke BASE_URL\n" {
			t.Errorf("%q: exit %d, output %q", args, code, out)
		}
	}
	server := httptest.NewServer(&fake{t: t})
	defer server.Close()
	if code, out := command(server.URL); code != 0 || !strings.HasSuffix(out, "8 of 8 checks passed\n") {
		t.Errorf("exit %d:\n%s", code, out)
	}
	// Neither stream of the real program may quote a malformed reply.
	garbled := listen(t, func(conn net.Conn) {
		defer conn.Close()
		if _, err := http.ReadRequest(bufio.NewReader(conn)); err == nil {
			_, _ = io.WriteString(conn, "HTTP/1.1 "+marker+"\r\n\r\n")
		}
	})
	if code, out := command("http://" + garbled); code != 1 || !strings.Contains(out, "0 of 8 checks passed\n") {
		t.Errorf("exit %d:\n%s", code, out)
	}
}

// lines is a full run's output; fails maps a check's name to the rest of its line, notes to an ok line's note.
func lines(fails, notes map[string]string) string {
	var b strings.Builder
	b.WriteString(dbNote)
	var failed []string
	for _, w := range wanted {
		if why, bad := fails[w.name]; bad {
			failed = append(failed, w.name)
			b.WriteString("FAIL " + w.name + ": " + why + "\n")
		} else {
			b.WriteString("ok   " + w.name + notes[w.name] + "\n")
		}
	}
	b.WriteString(itoa(len(wanted)-len(failed)) + " of " + itoa(len(wanted)) + " checks passed\n")
	if len(failed) > 0 {
		b.WriteString("failed: " + strings.Join(failed, ", ") + "\n")
	}
	return b.String()
}

// repeated is the full run's requests with check i sent times[name] times (once if absent).
func repeated(times map[string]int) []request {
	var out []request
	for _, w := range wanted {
		out = append(out, slices.Repeat([]request{w.request}, max(times[w.name], 1))...)
	}
	return out
}

type change = func(http.ResponseWriter, *http.Request, *reply) bool

// first answers the first n requests of a check with status and Retry-After (none if ""), then then (nil: rightly).
func first(n, status int, retryAfter string, then change) change {
	var seen atomic.Int32
	return func(w http.ResponseWriter, r *http.Request, res *reply) bool {
		if int(seen.Add(1)) <= n {
			res.status = status
			if retryAfter != "" {
				res.header.Set("Retry-After", retryAfter)
			}
			return false
		}
		return then != nil && then(w, r, res)
	}
}

func always(status int, retryAfter string) change { return first(1<<30, status, retryAfter, nil) }

// hang never answers until the client gives up.
func hang(_ http.ResponseWriter, r *http.Request, _ *reply) bool {
	select {
	case <-r.Context().Done():
	case <-time.After(20 * time.Second):
	}
	return true
}

func against(t *testing.T, s settings, changes map[string]change) (int, string, []request, time.Duration) {
	t.Helper()
	f := &fake{t: t, break_: changes}
	server := httptest.NewServer(f)
	defer server.Close()
	start := time.Now()
	code, out := smoke(t, server.URL, s)
	return code, out, f.requests(), time.Since(start)
}

func expect(t *testing.T, code int, out string, got []request, want string, times map[string]int) {
	t.Helper()
	wantCode := 0
	if strings.Contains(want, "FAIL ") {
		wantCode = 1
	}
	if code != wantCode || out != want {
		t.Errorf("exit %d, want %d; output:\n%swant:\n%s", code, wantCode, out, want)
	}
	if !slices.Equal(got, repeated(times)) {
		t.Errorf("requests:\n%+v\nwant each check once except %v", got, times)
	}
}

func TestUnavailableIsRetried(t *testing.T) {
	// A GET and a POST: the retry sends the whole request again.
	for _, name := range []string{"health", "upload made-up sign-in"} {
		t.Run("twice then right/"+name, func(t *testing.T) {
			code, out, got, _ := against(t, quick, map[string]change{name: first(2, 503, "1", nil)})
			expect(t, code, out, got, lines(nil, map[string]string{name: " (after 0 s, 3 tries)"}),
				map[string]int{name: 3})
		})
	}
	t.Run("the time taken is shown", func(t *testing.T) {
		s := quick
		s.budget, s.second = 10*time.Second, 600*time.Millisecond
		code, out, got, took := against(t, s, map[string]change{"health": first(1, 503, "1", nil)})
		expect(t, code, out, got, lines(nil, map[string]string{"health": " (after 1 s, 2 tries)"}),
			map[string]int{"health": 2})
		if took < s.second {
			t.Errorf("took %v, Retry-After was not waited out", took)
		}
	})
	t.Run("another wrong status after the retry", func(t *testing.T) {
		code, out, got, _ := against(t, quick, map[string]change{"health": first(1, 503, "1", always(500, "1"))})
		expect(t, code, out, got, lines(map[string]string{"health": "status 500, want 200 (after 0 s, 2 tries)"}, nil),
			map[string]int{"health": 2})
	})
	t.Run("503 forever", func(t *testing.T) {
		s := quick
		s.budget, s.second = 100*time.Millisecond, 20*time.Millisecond
		changes, fails := map[string]change{}, map[string]string{}
		for _, w := range wanted {
			changes[w.name] = always(503, "1")
			fails[w.name] = "status 503, want " + status3(good(w.name).status)
		}
		code, out, got, took := against(t, s, changes)
		tries := 0
		for _, r := range got {
			if r == wanted[0].request {
				tries++
			}
		}
		// Waits of 20 ms inside 100 ms: at most four fit.
		if tries < 2 || tries > 5 {
			t.Fatalf("%d tries of the first check:\n%s", tries, out)
		}
		fails["health"] += " (after 0 s, " + itoa(tries) + " tries)"
		// Later checks are sent once each: the budget is spent, so none is retried.
		expect(t, code, out, got, lines(fails, nil), map[string]int{"health": tries})
		if took > 5*time.Second {
			t.Errorf("took %v", took)
		}
	})
	t.Run("two checks share one budget", func(t *testing.T) {
		s := quick
		// Two waits fit, with three quarters of a wait to spare for a slow machine; then less than one is left.
		s.second = time.Second
		s.budget = 2*s.second + 3*s.second/4
		code, out, got, _ := against(t, s, map[string]change{
			"health":       first(2, 503, "1", nil),
			"unknown path": first(1, 503, "1", nil), // would pass if it had a budget of its own
		})
		// The time taken depends on the machine.
		out = regexp.MustCompile(`after \d+ s`).ReplaceAllString(out, "after N s")
		expect(t, code, out, got, lines(map[string]string{"unknown path": "status 503, want 404"},
			map[string]string{"health": " (after N s, 3 tries)"}), map[string]int{"health": 3})
	})
	t.Run("the budget starts at the first 503", func(t *testing.T) {
		s := quick
		s.budget, s.second = 200*time.Millisecond, 10*time.Millisecond
		unavailable := first(1, 503, "1", nil)
		slow := func(w http.ResponseWriter, r *http.Request, res *reply) bool {
			time.Sleep(250 * time.Millisecond)
			return false
		}
		var slowed atomic.Bool
		slowUnavailable := func(w http.ResponseWriter, r *http.Request, res *reply) bool {
			if !slowed.Swap(true) { // the retry itself is quick
				slow(w, r, res)
			}
			return unavailable(w, r, res)
		}
		code, out, got, _ := against(t, s, map[string]change{"health": slow, "unknown path": slowUnavailable})
		expect(t, code, out, got, lines(nil, map[string]string{"unknown path": " (after 0 s, 2 tries)"}),
			map[string]int{"unknown path": 2})
	})
	// The retry hangs: it gets what is left of the budget, and never more than a request's own timeout.
	for _, tc := range []struct {
		name            string
		timeout, budget time.Duration
	}{
		{"a retry ends with the budget", 30 * time.Second, 300 * time.Millisecond},
		{"a retry keeps the request timeout", 300 * time.Millisecond, 30 * time.Second},
	} {
		t.Run(tc.name, func(t *testing.T) {
			s := quick
			s.timeout, s.budget, s.second = tc.timeout, tc.budget, 10*time.Millisecond
			code, out, got, took := against(t, s, map[string]change{"health": first(1, 503, "1", hang)})
			expect(t, code, out, got, lines(map[string]string{"health": "timeout (after 0 s, 2 tries)"}, nil),
				map[string]int{"health": 2})
			if took > 10*time.Second {
				t.Errorf("took %v", took)
			}
		})
	}
}

func TestWaitPastTheBudgetIsNotMade(t *testing.T) {
	// The value is never printed, whatever it is: smoke() also looks for the marker.
	for _, value := range []string{"", "987654", marker, "99999999999999999999999999"} {
		t.Run("Retry-After "+value, func(t *testing.T) {
			s := quick
			s.budget, s.second = 100*time.Millisecond, time.Second
			code, out, got, took := against(t, s, map[string]change{"health": always(503, value)})
			// No note: the check was not retried.
			expect(t, code, out, got, lines(map[string]string{"health": "status 503, want 200"}, nil), nil)
			if took > 5*time.Second {
				t.Errorf("took %v", took)
			}
		})
	}
}

func TestOnlyUnavailableIsRetried(t *testing.T) {
	s := quick
	s.budget, s.timeout = 30*time.Second, 300*time.Millisecond
	for _, status := range []int{429, 500, 502, 504} {
		t.Run(status3(status), func(t *testing.T) {
			code, out, got, _ := against(t, s, map[string]change{"health": first(1, status, "1", nil)})
			expect(t, code, out, got, lines(map[string]string{"health": "status " + status3(status) + ", want 200"}, nil), nil)
		})
	}
	t.Run("timeout", func(t *testing.T) {
		code, out, got, _ := against(t, s, map[string]change{"health": hang})
		expect(t, code, out, got, lines(map[string]string{"health": "timeout"}, nil), nil)
	})
}

func TestRetryAfter(t *testing.T) {
	const second = time.Second
	for value, want := range map[string]time.Duration{
		"": 5, "0": 1, "1": 1, "2": 2, "007": 7, "120": 120,
		"-1": 5, "+3": 5, "1.5": 5, "3s": 5, "0x10": 5, "Wed, 21 Oct 2026 07:28:00 GMT": 5, marker: 5,
		"1000000000": 1e9, "1000000001": 1e9, "9223372036854775807": 1e9, "99999999999999999999999999": 1e9,
	} {
		h := http.Header{}
		if value != "" {
			h.Set("Retry-After", value)
		}
		if got := retryAfter(h, second); got != want*second {
			t.Errorf("Retry-After %q: %v, want %v", value, got, want*second)
		}
	}
}

func TestDefaults(t *testing.T) {
	if defaults.budget != 60*time.Second || defaults.second != time.Second {
		t.Errorf("retry defaults are %+v", defaults)
	}
	// The system's roots and port 80, with room for a Lambda cold start.
	if defaults.roots != nil || defaults.plainAddr != "" || defaults.timeout < 5*time.Second ||
		defaults.timeout > 30*time.Second || defaults.plainTimeout <= 0 || defaults.plainTimeout > 30*time.Second {
		t.Errorf("defaults are %+v", defaults)
	}
}
