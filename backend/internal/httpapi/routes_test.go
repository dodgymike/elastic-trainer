package httpapi

import (
	"bytes"
	"context"
	"net/http"
	"os"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
)

// Every route that is not listed here as open must need a token and heed a deletion, a new one included.
func TestEveryOtherRouteIsSignedIn(t *testing.T) {
	open := []string{
		"GET /v1/health", "POST /v1/auth/nonce", "POST /v1/auth/google", "POST /v1/auth/refresh", "POST /v1/auth/logout",
	}
	var logs bytes.Buffer
	routes := newFakes().api(&logs).(*api).routes
	var signedIn []string
	for path, methods := range routes {
		for method := range methods {
			if slices.Contains(open, method+" "+path) || path == "/v1/probe" || strings.HasPrefix(path, "/v1/web/") {
				continue // TestWebRoutesTakeOnlyTheCookie has the website's
			}
			signedIn = append(signedIn, method+" "+path)
			f := newFakes()
			r := request(method, path, oneResult)
			r.Header.Del("Authorization")
			checkReply(t, serve(f.api(&logs), r), 401, bodyUnauthorized)
			if len(f.calls) != 0 {
				t.Errorf("%s %s without a token: %q", method, path, f.calls)
			}
			f = newFakes()
			f.families, f.deleted = []familyReply{{err: pgstore.ErrNotFound}}, true
			checkReply(t, serve(f.api(&logs), request(method, path, oneResult)), 401, bodyGone)
		}
	}
	slices.Sort(signedIn)
	if want := []string{"DELETE /v1/me", "POST /v1/progress/{programmeId}/changes",
		"POST /v1/progress/{programmeId}/clear", "POST /v1/results"}; !slices.Equal(signedIn, want) {
		t.Errorf("signed-in routes %q, want %q", signedIn, want)
	}
}

// DELETE goes through the same checks as any signed-in request, and marks the pair as used first.
func TestDeleteIsGuarded(t *testing.T) {
	const del = "DeleteUser u1"
	unused := []familyReply{{generation: 5}}
	for _, tc := range []struct {
		name   string
		set    func(*fakes)
		status int
		calls  []string
	}{
		{"unused pair is marked first", func(f *fakes) { f.families = unused }, 204, calls(family, mark, rate, user, del)},
		{"previous generation", func(f *fakes) { f.claims.Generation, f.families = 4, unused }, 204, calls(family, rate, user, del)},
		{"two generations old", func(f *fakes) { f.claims.Generation = 3 }, 401, calls(family, record)},
		{"mark fails", func(f *fakes) { f.families, f.markErr = unused, pgstore.ErrBusy }, 503, calls(family, mark)},
		{"over the rate limit", func(f *fakes) { f.count = 61 }, 429, calls(family, rate)},
		{"bad token", func(f *fakes) { f.verifyErr = errMarker }, 401, nil},
	} {
		f := newFakes()
		tc.set(f)
		var logs bytes.Buffer
		w := serve(f.api(&logs), request("DELETE", "/v1/me", ""))
		if w.Code != tc.status || !slices.Equal(f.calls, tc.calls) || (w.Code == 204 && w.Body.Len() != 0) {
			t.Errorf("%s: %d %s, calls %q, want %d %q", tc.name, w.Code, w.Body, f.calls, tc.status, tc.calls)
		}
	}
}

// deadlines records the context the last-seen write was given.
type deadlines struct {
	*fakes
	got context.Context
}

func (d *deadlines) TouchLastSeen(ctx context.Context, _ pgstore.User) error {
	d.got = ctx
	return nil
}

type key struct{}

// A touch has two seconds of its own, under the request's context.
func TestTouchContext(t *testing.T) {
	d := &deadlines{fakes: newFakes()}
	var logs bytes.Buffer
	h := d.api(&logs).(*api)
	h.services.Accounts = d
	before := time.Now()
	r := request("POST", "/v1/results", oneResult)
	w := serve(h, r.WithContext(context.WithValue(r.Context(), key{}, "request")))
	if w.Code != http.StatusOK || d.got == nil {
		t.Fatalf("%d %s", w.Code, w.Body)
	}
	deadline, ok := d.got.Deadline()
	if left := deadline.Sub(before); !ok || left < 2*time.Second || left > 2*time.Second+time.Since(before) {
		t.Errorf("deadline in %v (set %t), want 2s", left, ok)
	}
	if d.got.Value(key{}) != "request" || d.got.Err() == nil {
		t.Errorf("not under the request's context, or left running: %v", d.got.Err())
	}
}

// API Gateway sends these calls through routes of their own, and everything else through its default route.
func TestSignInRoutes(t *testing.T) {
	terraform, err := os.ReadFile("../../infra/modules/service/api.tf")
	if err != nil {
		t.Fatal(err)
	}
	var logs bytes.Buffer
	h := newFakes().api(&logs)
	found := 0
	for path, methods := range h.(*api).routes {
		if !strings.HasPrefix(path, "/v1/auth/") {
			continue
		}
		found++
		if len(methods) != 1 || methods[http.MethodPost] == nil {
			t.Errorf("%s must take POST only", path)
		}
		if !strings.Contains(string(terraform), `"POST `+path+`"`) {
			t.Errorf("POST %s has no route of its own in api.tf", path)
		}
		for _, method := range []string{"GET", "HEAD", "PUT", "PATCH", "DELETE", "OPTIONS"} {
			w := serve(h, request(method, path, ""))
			checkReply(t, w, 405, bodyMethod)
			if got := w.Header().Get("Allow"); got != "POST" {
				t.Errorf("%s %s: Allow = %q, want POST", method, path, got)
			}
		}
		checkReply(t, serve(h, request("POST", path+"/", "")), 404, bodyNotFound)
	}
	if n := strings.Count(string(terraform), `"POST /v1/auth/`); found != 4 || n != found {
		t.Errorf("%d sign-in routes and %d in api.tf, want 4 of each", found, n)
	}
	checkReply(t, serve(h, request("POST", "/v1/auth/other", "")), 404, bodyNotFound)
	// The website's sign-in has one too. Its path takes other methods, which go through the default route.
	if h.(*api).routes["/v1/web/session"][http.MethodPost] == nil || !strings.Contains(string(terraform), `"POST /v1/web/session"`) {
		t.Error("POST /v1/web/session is missing here or in api.tf")
	}
	if n := strings.Count(string(terraform), `"POST /v1/`); n != found+1 {
		t.Errorf("%d routes of their own in api.tf, want the %d sign-in routes and the website's", n, found)
	}
}
