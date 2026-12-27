package main

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/base64"
	"encoding/json/v2"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"slices"
	"strings"
	"testing"
	"time"
)

func TestRefusesNonLoopback(t *testing.T) {
	// Already cancelled: an accepted address would return at once instead of serving.
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	for _, addr := range []string{"0.0.0.0:0", ":0", "[::]:0", "192.0.2.1:0", "localhost:0", "example.invalid:0"} {
		err := run(ctx, []string{"-addr", addr, "-database", noDatabase}, io.Discard)
		if err == nil || !strings.HasPrefix(err.Error(), "-addr:") {
			t.Errorf("-addr %s: %v", addr, err)
		}
	}
	const planted = "MARKER-planted"
	for _, url := range []string{
		"", "postgres://app:" + planted + "@192.0.2.1/db", "postgres://app:" + planted + "@example.invalid/db",
		"postgres://app:" + planted + "@0.0.0.0/db", "postgres://app:" + planted + "@127.0.0.1.example.invalid/db",
		"postgres://app:" + planted + "@127.0.0.1,192.0.2.1/db", "host=192.0.2.1 password=" + planted,
		"postgres://app:" + planted + "@127.0.0.1:port/db",
	} {
		for flag, args := range map[string][]string{
			"-database": {"-database", url},
			"-owner":    {"-database", noDatabase, "-owner", url},
		} {
			if flag == "-owner" && url == "" {
				continue // no owner is allowed
			}
			var out bytes.Buffer
			err := run(ctx, append([]string{"-addr", "127.0.0.1:0"}, args...), &out)
			if err == nil || !strings.HasPrefix(err.Error(), flag) || strings.Contains(err.Error(), "MARKER") || out.Len() != 0 {
				t.Errorf("%s %q: %v %s", flag, url, err, &out)
			}
		}
	}
}

func TestHostCheck(t *testing.T) {
	pool, err := openDatabase(t.Context(), noDatabase, "")
	if err != nil {
		t.Fatal(err)
	}
	defer pool.Close()
	svc, err := newService(pool, time.Now, io.Discard)
	if err != nil {
		t.Fatal(err)
	}
	status := func(host, method, path string) *httptest.ResponseRecorder {
		r := httptest.NewRequest(method, path, nil)
		r.Host = host
		w := httptest.NewRecorder()
		svc.handler.ServeHTTP(w, r)
		return w
	}
	for _, host := range []string{
		"127.0.0.1", "127.0.0.1:8080", "127.1.2.3:1", "[::1]", "[::1]:8080", "localhost", "localhost:8080",
		"10.0.2.2", "10.0.2.2:8080",
	} {
		if w := status(host, "GET", "/v1/health"); w.Code != 200 {
			t.Errorf("Host %q: %d %s", host, w.Code, w.Body)
		}
	}
	for _, host := range []string{
		"", ":8080", "example.invalid", "example.invalid:8080", "localhost.example.invalid",
		"127.0.0.1.example.invalid:8080", "10.0.2.2.example.invalid", "192.0.2.1:8080", "0.0.0.0:8080",
	} {
		// Every route, known or not.
		for _, route := range [][2]string{{"GET", "/v1/health"}, {"POST", localGoogleRoute}, {"POST", "/v1/auth/nonce"}, {"GET", "/x"}} {
			w := status(host, route[0], route[1])
			if w.Code != 403 || w.Body.String() != "host not allowed\n" {
				t.Errorf("Host %q, %v: %d %s", host, route, w.Code, w.Body)
			}
		}
	}
}

// local is the whole service over storage of its own.
type local struct {
	t        *testing.T
	svc      *service
	storage  *storage
	now      time.Time
	logs     bytes.Buffer
	requests int // to the API, each of which logs one line
}

func newLocal(t *testing.T) *local {
	t.Helper()
	// Fixed, so no minute boundary can pass, and near real time, as Google's library reads the clock itself.
	l := &local{t: t, now: time.Now().Truncate(time.Minute).Add(30 * time.Second)}
	l.storage, l.svc = newStorage(t, func() time.Time { return l.now }, &l.logs)
	return l
}

func (l *local) post(path, token, body string) (*httptest.ResponseRecorder, map[string]any) {
	l.t.Helper()
	r := httptest.NewRequest(http.MethodPost, path, strings.NewReader(body))
	r.Host = "127.0.0.1:8080"
	r.Header.Set("Content-Type", "application/json")
	if token != "" {
		r.Header.Set("Authorization", "Bearer "+token)
	}
	w := httptest.NewRecorder()
	l.svc.handler.ServeHTTP(w, r)
	if path != localGoogleRoute {
		l.requests++
	}
	var reply map[string]any
	if err := json.Unmarshal(w.Body.Bytes(), &reply); err != nil {
		l.t.Fatalf("%s: %d %s", path, w.Code, w.Body)
	}
	return w, reply
}

func (l *local) want(path, token, body string, status int, code string) map[string]any {
	l.t.Helper()
	w, reply := l.post(path, token, body)
	got, _ := reply["error"].(string)
	if w.Code != status || got != code {
		l.t.Fatalf("%s: %d %s, want %d %q", path, w.Code, w.Body, status, code)
	}
	return reply
}

func keys(m map[string]any) []string {
	var k []string
	for name := range m {
		k = append(k, name)
	}
	slices.Sort(k)
	return k
}

func (l *local) nonce() string {
	l.t.Helper()
	reply := l.want("/v1/auth/nonce", "", "", 200, "")
	if !slices.Equal(keys(reply), []string{"expiresIn", "nonce"}) || reply["expiresIn"] != float64(600) {
		l.t.Fatalf("nonce reply %v", reply)
	}
	return reply["nonce"].(string)
}

type session struct{ idToken, nonce, access, refresh, userID string }

func idTokenBody(token string) string { return `{"idToken":"` + token + `"}` }

// signIn goes the way a developer would: a nonce, the local Google route, then the API.
func (l *local) signIn(account string) session {
	l.t.Helper()
	nonce := l.nonce()
	made := l.want(localGoogleRoute, "", `{"nonce":"`+nonce+`","account":"`+account+`"}`, 200, "")
	s := session{idToken: made["idToken"].(string), nonce: nonce}
	reply := l.want("/v1/auth/google", "", idTokenBody(s.idToken), 200, "")
	if !slices.Equal(keys(reply), []string{"accessToken", "accessTokenExpiresIn", "refreshToken", "userId"}) ||
		reply["accessTokenExpiresIn"] != float64(900) {
		l.t.Fatalf("sign-in reply %v", keys(reply))
	}
	s.access, s.refresh, s.userID = reply["accessToken"].(string), reply["refreshToken"].(string), reply["userId"].(string)
	return s
}

func familyID(t *testing.T, access string) string {
	t.Helper()
	payload, err := base64.RawURLEncoding.DecodeString(strings.Split(access, ".")[1])
	var claims struct {
		Fam string `json:"fam"`
	}
	if err != nil || json.Unmarshal(payload, &claims) != nil || claims.Fam == "" {
		t.Fatal("no family in the access token")
	}
	return claims.Fam
}

// -owner applies the schema, and applying it again keeps what is stored.
func TestMigratesAndReusesTheDatabase(t *testing.T) {
	db, flags := unmigratedStorage(t)
	serveOnce := func() {
		t.Helper()
		ctx, cancel := context.WithCancel(context.Background())
		defer cancel()
		out, done := make(lines, 16), make(chan error, 1)
		go func() { done <- run(ctx, append([]string{"-addr", "127.0.0.1:0"}, flags...), out) }()
		select {
		case line := <-out:
			listeningAddr(t, line)
		case err := <-done:
			t.Fatalf("run returned %v", err)
		}
		cancel()
		if err := next(t, done); err != nil {
			t.Fatal(err)
		}
	}
	serveOnce()
	l := &local{t: t, now: time.Now()}
	svc, err := db.connect(func() time.Time { return l.now }, &l.logs)
	if err != nil {
		t.Fatal(err)
	}
	l.svc = svc
	l.signIn("alice")
	before := db.contents()
	if len(before) == 0 {
		t.Fatal("nothing stored")
	}
	serveOnce()
	if after := db.contents(); !slices.Equal(after, before) {
		t.Errorf("%d rows, then %d", len(before), len(after))
	}
}

// A schema failure may be the fault of either login, so it names neither flag.
func TestSchemaErrorBlamesNoFlag(t *testing.T) {
	_, flags := unmigratedStorage(t)
	// A login made up for this run, so that the server cannot have it.
	login, err := url.Parse(noDatabase)
	if err != nil {
		t.Fatal(err)
	}
	login.User = url.User("missing_" + strings.ToLower(rand.Text()))
	flags[1] = login.String()
	_, err = openDatabase(t.Context(), flags[1], flags[3])
	if err == nil || !strings.HasPrefix(err.Error(), "applying the schema: ") {
		t.Errorf("error %v", err)
	}
}

func TestSigningInMovesLastSeen(t *testing.T) {
	l := newLocal(t)
	signIn := func() string {
		claims := l.svc.google.claims(l.nonce(), "alice")
		claims["exp"] = time.Now().Add(time.Hour).Unix() // the ID token library reads the real clock
		token, err := l.svc.google.sign(claims)
		if err != nil {
			t.Fatal(err)
		}
		return l.want("/v1/auth/google", "", idTokenBody(token), 200, "")["userId"].(string)
	}
	l.now = l.now.Add(-48 * time.Hour)
	first := signIn()
	if got, want := l.storage.lastSeen(first), l.now.UTC().Format(time.DateOnly); got != want {
		t.Fatalf("last seen %s, want %s", got, want)
	}
	l.now = l.now.Add(48 * time.Hour)
	if again := signIn(); again != first {
		t.Fatal("a second user")
	}
	if got, want := l.storage.lastSeen(first), l.now.UTC().Format(time.DateOnly); got != want {
		t.Errorf("last seen %s, want %s", got, want)
	}
}

func TestEndToEnd(t *testing.T) {
	// Before the service is built, so that a logger bound to any of these is seen.
	output := captureOutput(t)
	l := newLocal(t)
	fixture, err := os.ReadFile("../../../docs/examples/upload-batch.json")
	if err != nil {
		t.Fatal(err)
	}
	var sent struct {
		Results []struct {
			ResultID string `json:"resultId"`
		} `json:"results"`
	}
	if err := json.Unmarshal(fixture, &sent); err != nil || len(sent.Results) == 0 {
		t.Fatalf("fixture: %v", err)
	}
	var ids []any
	for _, r := range sent.Results {
		ids = append(ids, r.ResultID)
	}

	alice := l.signIn("alice")
	upload := func(token string, status int, code string) map[string]any {
		t.Helper()
		return l.want("/v1/results", token, string(fixture), status, code)
	}
	first := upload(alice.access, 200, "")
	if !slices.Equal(first["accepted"].([]any), ids) || len(first["duplicate"].([]any)) != 0 || len(first["rejected"].([]any)) != 0 {
		t.Errorf("first upload %v", first)
	}
	// A second later: the store takes a same-second, identical upload for its own earlier write.
	l.now = l.now.Add(time.Second)
	again := upload(alice.access, 200, "")
	l.now = l.now.Add(-time.Second)
	if !slices.Equal(again["duplicate"].([]any), ids) || len(again["accepted"].([]any)) != 0 || len(again["rejected"].([]any)) != 0 {
		t.Errorf("second upload %v", again)
	}
	l.want("/v1/results", alice.access, `{"results":[],"MARKER-field":"MARKER-value"}`, 400, "unknown_field")

	// The same ID token, so the same nonce, a second time.
	l.want("/v1/auth/google", "", idTokenBody(alice.idToken), 401, "unauthorized")

	wrong := l.svc.google.claims(l.nonce(), "alice")
	wrong["aud"] = "another-client"
	wrongToken, err := l.svc.google.sign(wrong)
	if err != nil {
		t.Fatal(err)
	}
	l.want("/v1/auth/google", "", idTokenBody(wrongToken), 401, "unauthorized")

	// Revoked family.
	bob := l.signIn("bob")
	upload(bob.access, 200, "")
	l.storage.revokeFamily(bob.userID, familyID(t, bob.access))
	upload(bob.access, 401, "unauthorized")

	// Deleted user. Signing in again makes a new one.
	carol := l.signIn("carol")
	l.storage.deleteUser(carol.userID)
	upload(carol.access, 401, "account_gone")
	back := l.signIn("carol")
	if back.userID == carol.userID {
		t.Error("the deleted user came back")
	}
	upload(carol.access, 401, "account_gone")

	// Rate limit: 60 requests in the minute, then 429 until the next one.
	dave := l.signIn("dave")
	for i := range 60 {
		if w, _ := l.post("/v1/results", dave.access, `{"results":[]}`); w.Code != 200 {
			t.Fatalf("request %d: %d %s", i+1, w.Code, w.Body)
		}
	}
	w, _ := l.post("/v1/results", dave.access, `{"results":[]}`)
	if w.Code != 429 || w.Header().Get("Retry-After") != "30" {
		t.Fatalf("request 61: %d Retry-After %q", w.Code, w.Header().Get("Retry-After"))
	}

	items, logs := l.storage.contents(), l.logs.String()

	// The checks below mean nothing unless both hold what they should.
	stored := strings.Join(items, "\n")
	for _, record := range append(l.storage.records(ids[0].(string), alice.userID, dave.userID), "side-plank") {
		if !strings.Contains(stored, record) {
			t.Errorf("storage has no %q among %d items", record, len(items))
		}
	}
	lines := slices.Collect(strings.Lines(logs))
	if len(lines) != l.requests || l.requests < 70 {
		t.Errorf("%d log lines for %d requests", len(lines), l.requests)
	}
	for _, record := range []string{
		`"route":"/v1/auth/nonce"`, `"route":"/v1/auth/google"`, `"route":"/v1/results"`,
		`"status":200`, `"status":400`, `"status":401`, `"status":429`, `"error_code":"account_gone"`,
	} {
		if !strings.Contains(logs, record) {
			t.Errorf("logs have no %s", record)
		}
	}

	var secret []string // never stored or logged
	for account, token := range map[string]string{
		"alice": alice.idToken, "bob": bob.idToken, "carol": carol.idToken, "dave": dave.idToken,
	} {
		email, name, picture := account+"@example.invalid", "Made Up "+account, "https://example.invalid/"+account+".png"
		// The search means nothing unless the ID token carried these.
		payload, err := base64.RawURLEncoding.DecodeString(strings.Split(token, ".")[1])
		var claims struct{ Email, Name, Picture string }
		if err == nil {
			err = json.Unmarshal(payload, &claims, json.MatchCaseInsensitiveNames(true))
		}
		if err != nil || claims.Email != email || claims.Name != name || claims.Picture != picture {
			t.Fatalf("%s's ID token: %+v, %v", account, claims, err)
		}
		secret = append(secret, email, name, "local-sub-"+account, picture)
	}
	for _, token := range []string{
		alice.idToken, alice.access, alice.refresh, bob.idToken, bob.access, bob.refresh,
		carol.idToken, carol.access, carol.refresh, back.idToken, back.access, back.refresh, dave.idToken, dave.access, dave.refresh, wrongToken,
	} {
		secret = append(secret, token)
		// A part of a token is a leak too. Shorter parts are versions, counters and our own 32-digit ids.
		for part := range strings.SplitSeq(token, ".") {
			if len(part) > 32 {
				secret = append(secret, part)
			}
		}
	}
	// Fails the test at its end if the database's server logged one of these.
	l.storage.env.Marker(secret...)
	for _, s := range secret {
		if strings.Contains(stored, s) {
			t.Errorf("storage holds %.40q", s)
		}
		if strings.Contains(logs, s) {
			t.Errorf("logs hold %.40q", s)
		}
	}
	if got := output(); got != "" {
		t.Errorf("written outside the log: %.300q", got)
	}
	// Never in the logs: nonces, request content and user ids.
	private := []string{alice.nonce, carol.nonce, back.nonce, "MARKER", "side-plank", "quick-test", "squat",
		alice.userID, bob.userID, carol.userID, back.userID, dave.userID, familyID(t, alice.access)}
	for _, id := range ids {
		private = append(private, id.(string))
	}
	for _, n := range []string{alice.nonce, back.nonce} {
		private = append(private, strings.Split(n, ".")[2])
	}
	// Every account still has a user here, the deleted one a new one with the same Google key.
	private = append(private, l.storage.hashes()...)
	for _, s := range private {
		if strings.Contains(logs, s) {
			t.Errorf("logs hold %.40q", s)
		}
		if strings.Contains(s, "v1.") && strings.Contains(stored, s) {
			t.Errorf("storage holds a nonce")
		}
	}
}
