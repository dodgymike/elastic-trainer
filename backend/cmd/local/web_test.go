package main

import (
	"fmt"
	"net/http/httptest"
	"net/url"
	"reflect"
	"slices"
	"strings"
	"testing"
	"time"

	"encoding/json/v2"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
)

const webPath = "/v1/web/session"

// webToken is an ID token with a fresh nonce, as Google's button gives the page.
func (l *local) webToken(account string) string {
	l.t.Helper()
	made := l.want(localGoogleRoute, "", `{"nonce":"`+l.nonce()+`","account":"`+account+`"}`, 200, "")
	return made["idToken"].(string)
}

// webCall is a call from the site's page. It returns the reply and the value of the cookie that was set.
func (l *local) webCall(method, path, cookie, body string, status int, code string) (reply map[string]any, set string) {
	l.t.Helper()
	r := httptest.NewRequest(method, path, strings.NewReader(body))
	r.Host = "127.0.0.1:8080"
	r.Header.Set("Content-Type", "application/json")
	r.Header.Set("Origin", localWebOrigin)
	if cookie != "" {
		r.Header.Set("Cookie", "__Host-et_web="+cookie)
	}
	w := httptest.NewRecorder()
	l.svc.handler.ServeHTTP(w, r)
	l.requests++
	if w.Code != 204 {
		if err := json.Unmarshal(w.Body.Bytes(), &reply); err != nil {
			l.t.Fatalf("%s %s: %d %q", method, path, w.Code, w.Body)
		}
	}
	if got, _ := reply["error"].(string); w.Code != status || got != code || w.Header().Get("Cache-Control") != "no-store" {
		l.t.Fatalf("%s %s: %d %s %v, want %d %q", method, path, w.Code, w.Body, w.Header(), status, code)
	}
	header := w.Header().Get("Set-Cookie")
	set, attributes, _ := strings.Cut(strings.TrimPrefix(header, "__Host-et_web="), ";")
	if header != "" && !strings.HasPrefix(attributes, " HttpOnly; Secure; SameSite=Strict; Path=/") {
		l.t.Fatalf("%s %s: cookie attributes %q", method, path, attributes)
	}
	return reply, set
}

func (l *local) webSignIn(account, cookie string) string {
	l.t.Helper()
	_, set := l.webCall("POST", webPath, cookie, idTokenBody(l.webToken(account)), 204, ok)
	if len(set) != 43 {
		l.t.Fatalf("a session id of %d characters", len(set))
	}
	return set
}

// A website session from sign-in to the account's deletion, through every layer.
func TestWebLife(t *testing.T) {
	l := newLocal(t)
	// No account: nothing is made, and the nonce is spent all the same.
	token := l.webToken("mallory")
	before := len(l.storage.contents())
	l.webCall("POST", webPath, "", idTokenBody(token), 403, "no_account")
	if got := len(l.storage.contents()); got != before+1 {
		t.Errorf("%d rows, then %d: want only the used nonce", before, got)
	}
	l.webCall("POST", webPath, "", idTokenBody(token), 401, "invalid_token")
	l.webCall("POST", webPath, "", idTokenBody("x.y.z"), 401, "invalid_token")

	app := l.signIn("mallory")
	l.want("/v1/auth/google", "", idTokenBody(token), 401, unauthorized) // nor for the app
	l.upload(app, 200, ok, "one", "two", "three")
	other := l.signIn("nina")
	l.upload(other, 200, ok, "theirs")

	first := l.webSignIn("mallory", "")
	if reply, set := l.webCall("GET", webPath, first, "", 200, ok); fmt.Sprint(reply) != "map[signedIn:true]" || set != "" {
		t.Errorf("session: %v, cookie %q", reply, set)
	}
	// Each page follows the one before, and holds the account's own results only.
	var ids []string
	query := "?limit=2&since=1"
	for page := 1; ; page++ {
		reply, _ := l.webCall("GET", "/v1/web/results"+query, first, "", 200, ok)
		for _, r := range reply["results"].([]any) {
			ids = append(ids, r.(map[string]any)["resultId"].(string))
		}
		next, more := reply["nextCursor"].(string)
		if !more {
			break
		}
		query = "?limit=2&since=1&cursor=" + url.QueryEscape(next)
		l.webCall("GET", "/v1/web/results?cursor="+url.QueryEscape(next), first, "", 400, "invalid_cursor")
		if page > 3 {
			t.Fatal("no last page")
		}
	}
	if !slices.Equal(ids, []string{"one", "three", "two"}) { // one start time, so by id
		t.Errorf("results %q", ids)
	}

	if reply, _ := l.webCall("GET", "/v1/web/progress", first, "", 200, ok); fmt.Sprint(reply) != "map[programmes:[]]" {
		t.Errorf("days done before any: %v", reply)
	}
	l.days(app, "programme-one")
	l.days(other, "theirs")
	reply, _ := l.webCall("GET", "/v1/web/progress", first, "", 200, ok)
	if programmes := reply["programmes"].([]any); len(programmes) != 1 || !reflect.DeepEqual(programmes[0], map[string]any{
		"programmeId": "programme-one", "daysDone": []any{float64(1)}, "updatedAtEpochMs": float64(l.now.UnixMilli())}) {
		t.Errorf("days done: %v", reply)
	}

	// Signing in again on the same browser ends the session before.
	second := l.webSignIn("mallory", first)
	l.webCall("GET", webPath, first, "", 401, unauthorized)
	l.webCall("GET", webPath, second, "", 200, ok)
	if _, set := l.webCall("DELETE", webPath, second, "", 204, ok); set != "" {
		t.Errorf("sign-out set %q", set)
	}
	l.webCall("GET", webPath, second, "", 401, unauthorized)
	l.webCall("DELETE", webPath, second, "", 204, ok)

	// The newest five, whatever the browser sends. Time moves on, so their order is known.
	var all []string
	for range pgstore.MaxWebSessions + 1 {
		l.now = l.now.Add(time.Minute)
		all = append(all, l.webSignIn("mallory", ""))
	}
	l.webCall("GET", webPath, all[0], "", 401, unauthorized)
	for _, cookie := range all[1:] {
		l.webCall("GET", webPath, cookie, "", 200, ok)
	}

	// After deletion every session gets a plain 401, and signing in again does not bring the account back.
	l.call("DELETE", "/v1/me", app.access, "", 204, ok)
	l.webCall("GET", webPath, all[1], "", 401, unauthorized)
	l.webCall("GET", "/v1/web/results", all[2], "", 401, unauthorized)
	l.webCall("GET", "/v1/web/progress", all[2], "", 401, unauthorized)
	l.webCall("POST", webPath, all[3], idTokenBody(l.webToken("mallory")), 403, "no_account")
	if got := l.storage.about(app.userID); !slices.Equal(got, []string{"trainer.deletion_records"}) {
		t.Errorf("left after deletion: %v", got)
	}

	// Neither the cookies nor what names the account is stored or logged.
	theirs := l.webSignIn("nina", "")
	stored, logs := strings.Join(l.storage.contents(), "\n"), l.logs.String()
	for _, secret := range append(all, first, second, theirs, token, app.userID, other.userID) {
		if strings.Contains(logs, secret) || secret != other.userID && secret != app.userID && strings.Contains(stored, secret) {
			t.Errorf("%.10q is stored or logged", secret)
		}
	}
	if lines := strings.Count(logs, "\n"); lines != l.requests {
		t.Errorf("%d log lines for %d requests", lines, l.requests)
	}
}

// Website reads and the app's requests share one budget.
func TestWebReadsAreCounted(t *testing.T) {
	l := newLocal(t)
	app := l.signIn("oscar")
	cookie := l.webSignIn("oscar", "")
	for range 30 {
		l.upload(app, 200, ok)
		l.webCall("GET", webPath, cookie, "", 200, ok)
	}
	l.webCall("GET", "/v1/web/results", cookie, "", 429, "rate_limited")
	l.upload(app, 429, "rate_limited")
	l.webCall("DELETE", webPath, cookie, "", 204, ok) // signing out always works
}
