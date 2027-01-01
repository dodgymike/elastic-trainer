package httpapi

import (
	"bytes"
	"context"
	"encoding/json/v2"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"reflect"
	"slices"
	"strings"
	"testing"

	"github.com/dodgymike/elastic-trainer/backend/internal/auth"
	"github.com/dodgymike/elastic-trainer/backend/internal/auth/localkeys"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
	"github.com/dodgymike/elastic-trainer/backend/internal/results"
)

const (
	testOrigin = "https://site.example.invalid"

	bodyBadOrigin     = `{"error":"bad_origin","message":"this origin is not allowed"}`
	bodyInvalidToken  = `{"error":"invalid_token","message":"sign in with Google again"}`
	bodyNoAccount     = `{"error":"no_account","message":"sign in with the app first"}`
	bodyInvalidCursor = `{"error":"invalid_cursor","message":"start again from the first page"}`
	bodyInvalidQuery  = `{"error":"invalid_request","message":"the query is not valid"}`
)

// testCursors are real ones, so that the handler's use of them is tested too.
var testCursors = func() *auth.Cursors {
	mac, err := localkeys.NewMAC()
	if err != nil {
		panic(err)
	}
	keys, err := auth.NewMACKeys(mac)
	if err != nil {
		panic(err)
	}
	c, err := auth.NewCursors(keys)
	if err != nil {
		panic(err)
	}
	return c
}()

// webFakes is the website's services. Its calls are kept apart from the accounts'.
type webFakes struct {
	calls                             []string
	userID, newID                     string
	signInErr, useErr, endErr, getErr error
	stored                            []results.Result // in order
	queries                           []pgstore.ResultQuery
	cursors                           *auth.Cursors
	programmes                        []pgstore.Programme
	progressOf                        []string // whose was read
}

func (w *webFakes) SignIn(_ context.Context, idToken, replaced string) (string, error) {
	w.calls = append(w.calls, fmt.Sprintf("SignIn %s %s", idToken, replaced))
	return w.newID, w.signInErr
}

func (w *webFakes) Use(_ context.Context, id string) (string, error) {
	w.calls = append(w.calls, "Use "+id)
	if id != "sid" {
		return "", pgstore.ErrNotFound
	}
	return w.userID, w.useErr
}

func (w *webFakes) End(_ context.Context, id string) error {
	w.calls = append(w.calls, "End "+id)
	return w.endErr
}

func (w *webFakes) ListResults(_ context.Context, userID string, q pgstore.ResultQuery) ([]results.Result, bool, error) {
	w.queries = append(w.queries, q)
	var page []results.Result
	skip := q.After != nil
	for _, r := range w.stored {
		if skip {
			skip = r.ResultID != q.After.ResultID
			continue
		}
		page = append(page, r)
	}
	if page == nil {
		page = []results.Result{}
	}
	return page[:min(len(page), q.Limit)], len(page) > q.Limit, w.getErr
}

func (w *webFakes) GetProgress(_ context.Context, userID string) ([]pgstore.Programme, error) {
	w.progressOf = append(w.progressOf, userID)
	return w.programmes, w.getErr
}

// webRequest is what a browser on the site sends, with a live session.
func webRequest(method, path, body string) *http.Request {
	r := httptest.NewRequest(method, path, strings.NewReader(body))
	r.Header.Set("Cookie", "__Host-et_web=sid")
	if method != http.MethodGet {
		r.Header.Set("Origin", testOrigin)
		r.Header.Set("Content-Type", "application/json")
	}
	return r
}

func (f *fakes) do(r *http.Request) *httptest.ResponseRecorder {
	return serve(f.api(new(bytes.Buffer)), r)
}

const (
	tokenBody = `{"idToken":"tok"}`
	cleared   = "__Host-et_web=; HttpOnly; Secure; SameSite=Strict; Path=/; Max-Age=0"
)

func wantCookie(t *testing.T, w *httptest.ResponseRecorder, want string) {
	t.Helper()
	got := w.Header().Values("Set-Cookie")
	if want == "" && len(got) != 0 || want != "" && !slices.Equal(got, []string{want}) {
		t.Errorf("Set-Cookie %q, want %q", got, want)
	}
}

func TestWebSession(t *testing.T) {
	f := newFakes()
	w := f.do(webRequest("POST", "/v1/web/session", tokenBody))
	if w.Code != 204 || w.Body.Len() != 0 || w.Header().Get("Cache-Control") != "no-store" || w.Header().Get("Content-Type") != "" {
		t.Errorf("sign-in: %d %q %v", w.Code, w.Body, w.Header())
	}
	wantCookie(t, w, "__Host-et_web=new-id; HttpOnly; Secure; SameSite=Strict; Path=/")
	w = f.do(webRequest("GET", "/v1/web/session", ""))
	checkReply(t, w, 200, `{"signedIn":true}`)
	wantCookie(t, w, "")
	w = f.do(webRequest("DELETE", "/v1/web/session", ""))
	if w.Code != 204 || w.Body.Len() != 0 {
		t.Errorf("sign-out: %d %q", w.Code, w.Body)
	}
	wantCookie(t, w, cleared)
	// The old cookie goes with the sign-in. Only the read counts towards the rate limit.
	if want := []string{"SignIn tok sid", "Use sid", "End sid"}; !slices.Equal(f.web.calls, want) || !slices.Equal(f.calls, []string{"IncrementRate u1"}) {
		t.Errorf("calls %q and %q", f.web.calls, f.calls)
	}
	// Signing out without a session, or with one that is gone, works the same.
	for _, cookie := range []string{"", "other=1", "__Host-et_web="} {
		f := newFakes()
		r := webRequest("DELETE", "/v1/web/session", "ignored")
		r.Header.Set("Cookie", cookie)
		w := f.do(r)
		if w.Code != 204 || len(f.web.calls) != 0 {
			t.Errorf("cookie %q: %d, %q", cookie, w.Code, f.web.calls)
		}
		wantCookie(t, w, cleared)
	}
}

// Origin and then Content-Type come before the cookie, the body and every service.
func TestWebCallsFromElsewhere(t *testing.T) {
	for _, method := range []string{"POST", "DELETE"} {
		for name, c := range map[string]struct {
			change func(http.Header)
			status int
			body   string
		}{
			"no origin":        {func(h http.Header) { h.Del("Origin") }, 403, bodyBadOrigin},
			"null":             {func(h http.Header) { h.Set("Origin", "null") }, 403, bodyBadOrigin},
			"another site":     {func(h http.Header) { h.Set("Origin", "https://example.invalid") }, 403, bodyBadOrigin},
			"a subdomain":      {func(h http.Header) { h.Set("Origin", "https://a.site.example.invalid") }, 403, bodyBadOrigin},
			"http":             {func(h http.Header) { h.Set("Origin", "http://site.example.invalid") }, 403, bodyBadOrigin},
			"a port":           {func(h http.Header) { h.Set("Origin", testOrigin+":443") }, 403, bodyBadOrigin},
			"a final slash":    {func(h http.Header) { h.Set("Origin", testOrigin+"/") }, 403, bodyBadOrigin},
			"upper case":       {func(h http.Header) { h.Set("Origin", strings.ToUpper(testOrigin)) }, 403, bodyBadOrigin},
			"two origins":      {func(h http.Header) { h.Add("Origin", testOrigin) }, 403, bodyBadOrigin},
			"only a referer":   {func(h http.Header) { h.Del("Origin"); h.Set("Referer", testOrigin+"/") }, 403, bodyBadOrigin},
			"both wrong":       {func(h http.Header) { h.Del("Origin"); h.Del("Content-Type") }, 403, bodyBadOrigin},
			"no content type":  {func(h http.Header) { h.Del("Content-Type") }, 400, ""},
			"a form":           {func(h http.Header) { h.Set("Content-Type", "application/x-www-form-urlencoded") }, 400, ""},
			"plain text":       {func(h http.Header) { h.Set("Content-Type", "text/plain") }, 400, ""},
			"two content ones": {func(h http.Header) { h.Add("Content-Type", "text/plain") }, 400, ""},
		} {
			f := newFakes()
			r := webRequest(method, "/v1/web/session", "not JSON")
			r.Header.Add("Cookie", "__Host-et_web=second") // would be a 401 later on
			c.change(r.Header)
			w := f.do(r)
			if w.Code != c.status || c.body != "" && w.Body.String() != c.body ||
				c.body == "" && !strings.Contains(w.Body.String(), `"invalid_content_type"`) {
				t.Errorf("%s, %s: %d %s", method, name, w.Code, w.Body)
			}
			if len(f.web.calls)+len(f.calls) != 0 || w.Header().Get("Cache-Control") != "no-store" {
				t.Errorf("%s, %s: calls %q %q, %v", method, name, f.web.calls, f.calls, w.Header())
			}
			wantCookie(t, w, "")
		}
	}
}

func TestWebSignInRefusals(t *testing.T) {
	for name, c := range map[string]struct {
		set    func(*fakes)
		body   string
		status int
		want   string
	}{
		"bad token":      {func(f *fakes) { f.web.signInErr = fmt.Errorf("x: %w", auth.ErrBadToken) }, tokenBody, 401, bodyInvalidToken},
		"no account":     {func(f *fakes) { f.web.signInErr = ErrNoAccount }, tokenBody, 403, bodyNoAccount},
		"store busy":     {func(f *fakes) { f.web.signInErr = pgstore.ErrBusy }, tokenBody, 503, bodyUnavailable},
		"anything else":  {func(f *fakes) { f.web.signInErr = errMarker }, tokenBody, 503, bodyUnavailable},
		"not JSON":       {func(*fakes) {}, `{`, 400, ""},
		"no token":       {func(*fakes) {}, ``, 400, ""},
		"body too large": {func(*fakes) {}, strings.Repeat(" ", 2<<20), 413, ""},
	} {
		f := newFakes()
		c.set(f)
		w := f.do(webRequest("POST", "/v1/web/session", c.body))
		if w.Code != c.status || c.want != "" && w.Body.String() != c.want || w.Header().Get("Cache-Control") != "no-store" {
			t.Errorf("%s: %d %s", name, w.Code, w.Body)
		}
		wantCookie(t, w, "") // the old cookie is left alone
	}
}

// A browser guards the __Host- prefix only in the exact name, so a page on a sibling subdomain can set these. They
// must neither count as the session nor get in the way of the real one.
func TestLookalikeCookies(t *testing.T) {
	for _, space := range []string{"\u2000", "\u00a0", "\u0085", "\u3000", "\xa0", "\x85", "\v", "\f"} {
		for _, fake := range []string{space + "__Host-et_web=evil", "__Host-et_web" + space + "=evil"} {
			for _, c := range []struct {
				cookie string
				status int
				call   []string
			}{
				{fake, 401, nil},
				{fake + "; __Host-et_web=sid", 200, []string{"Use sid"}},
				{"__Host-et_web=sid; " + fake, 200, []string{"Use sid"}},
			} {
				f := newFakes()
				r := webRequest("GET", "/v1/web/session", "")
				r.Header.Set("Cookie", c.cookie)
				if w := f.do(r); w.Code != c.status || !slices.Equal(f.web.calls, c.call) {
					t.Errorf("%q: %d, calls %q", c.cookie, w.Code, f.web.calls)
				}
			}
			f := newFakes()
			r := webRequest("POST", "/v1/web/session", tokenBody)
			r.Header.Set("Cookie", fake)
			if w := f.do(r); w.Code != 204 || !slices.Equal(f.web.calls, []string{"SignIn tok "}) {
				t.Errorf("sign-in with %q: %d, calls %q", fake, w.Code, f.web.calls)
			}
		}
	}
}

// A read from another site's page is refused before its session is looked at. Old browsers send no such header.
func TestWebReadsFromOtherSites(t *testing.T) {
	for _, path := range []string{"/v1/web/session", "/v1/web/results", "/v1/web/progress"} {
		for _, site := range [][]string{{"same-site"}, {"cross-site"}, {"none"}, {""}, {"same-origin", "same-site"}, {"same-origin"}} {
			f := newFakes()
			r := webRequest("GET", path, "")
			r.Header["Sec-Fetch-Site"] = site
			w := f.do(r)
			if slices.Equal(site, []string{"same-origin"}) {
				if w.Code != 200 {
					t.Errorf("%s from the site: %d", path, w.Code)
				}
				continue
			}
			checkReply(t, w, 403, `{"error":"bad_origin","message":"this origin is not allowed"}`)
			if len(f.web.calls)+len(f.calls) != 0 {
				t.Errorf("%s from %q: %q %q", path, site, f.web.calls, f.calls)
			}
		}
	}
}

// Every website route refuses everyone without one live session cookie, and takes no notice of a bearer token.
func TestWebRoutesTakeOnlyTheCookie(t *testing.T) {
	type route struct{ method, path string }
	var got []string
	for path, methods := range newFakes().api(new(bytes.Buffer)).(*api).routes {
		for method := range methods {
			if strings.HasPrefix(path, "/v1/web/") {
				got = append(got, method+" "+path)
			}
		}
	}
	slices.Sort(got)
	if want := []string{"DELETE /v1/web/session", "GET /v1/web/progress", "GET /v1/web/results", "GET /v1/web/session", "POST /v1/web/session"}; !slices.Equal(got, want) {
		t.Fatalf("routes %q, want %q", got, want)
	}
	for _, name := range got {
		method, path, _ := strings.Cut(name, " ")
		for _, cookie := range []string{
			"__Host-et_web=sid; __Host-et_web=sid", "__Host-et_web=sid; a=b; __Host-et_web=other",
			"__Host-et_web=sid;__Host-et_web", "__Host-et_web=; __Host-et_web=sid",
		} {
			f := newFakes()
			r := webRequest(method, path, tokenBody)
			r.Header.Set("Cookie", cookie)
			w := f.do(r)
			checkReply(t, w, 401, bodyUnauthorized)
			wantCookie(t, w, "")
			if len(f.web.calls)+len(f.calls) != 0 {
				t.Errorf("%s with %q: %q %q", name, cookie, f.web.calls, f.calls)
			}
		}
		// The same over two headers, as HTTP/2 may split them.
		r := webRequest(method, path, tokenBody)
		r.Header.Add("Cookie", "__Host-et_web=sid")
		checkReply(t, newFakes().do(r), 401, bodyUnauthorized)
		if method != "GET" {
			continue
		}
		for _, cookie := range []string{"", "__Host-et_web", "__Host-et_web=", "__host-et_web=sid", "et_web=sid", "__Host-et_web=gone"} {
			f := newFakes()
			r := webRequest(method, path, "")
			r.Header.Set("Cookie", cookie)
			r.Header.Set("Authorization", "Bearer tok") // a good one
			checkReply(t, f.do(r), 401, bodyUnauthorized)
			if len(f.calls) != 0 {
				t.Errorf("%s with %q: %q", name, cookie, f.calls)
			}
		}
		for what, c := range map[string]struct {
			set    func(*fakes)
			status int
			want   string
		}{
			"deleted meanwhile":   {func(f *fakes) { f.rateErr, f.deleted = pgstore.ErrNotFound, true }, 401, bodyUnauthorized},
			"session unreadable":  {func(f *fakes) { f.web.useErr = pgstore.ErrBusy }, 503, bodyUnavailable},
			"rate unreadable":     {func(f *fakes) { f.rateErr = pgstore.ErrBusy }, 503, bodyUnavailable},
			"over the rate limit": {func(f *fakes) { f.count = 61 }, 429, bodyRateLimited},
		} {
			f := newFakes()
			c.set(f)
			w := f.do(webRequest(method, path, ""))
			checkReply(t, w, c.status, c.want)
			if c.status == 429 && w.Header().Get("Retry-After") != "55" {
				t.Errorf("%s, %s: Retry-After %q", name, what, w.Header().Get("Retry-After"))
			}
			if len(f.web.queries)+len(f.web.progressOf) != 0 || slices.Contains(f.calls, record) {
				t.Errorf("%s, %s: %q, %v", name, what, f.calls, f.web.queries)
			}
		}
		f := newFakes()
		f.count = 60
		if w := f.do(webRequest(method, path, "")); w.Code != 200 {
			t.Errorf("%s: the 60th request: %d", name, w.Code)
		}
	}
	// A failed sign-out says so and keeps the cookie.
	f := newFakes()
	f.web.endErr = pgstore.ErrBusy
	w := f.do(webRequest("DELETE", "/v1/web/session", ""))
	checkReply(t, w, 503, bodyUnavailable)
	wantCookie(t, w, "")
}

func TestCookieIsNotForBearerRoutes(t *testing.T) {
	for _, r := range []*http.Request{webRequest("POST", "/v1/results", oneResult), webRequest("DELETE", "/v1/me", "")} {
		f := newFakes()
		checkReply(t, f.do(r), 401, bodyUnauthorized)
		if len(f.calls)+len(f.web.calls) != 0 {
			t.Errorf("%s: %q %q", r.URL.Path, f.calls, f.web.calls)
		}
	}
}

func TestNoWebRoutesWithoutAnOrigin(t *testing.T) {
	for _, c := range [][2]string{{"POST", "/v1/web/session"}, {"GET", "/v1/web/session"}, {"DELETE", "/v1/web/session"}, {"GET", "/v1/web/results"}, {"GET", "/v1/web/progress"}} {
		for _, origin := range []string{"", testOrigin} {
			f := newFakes()
			f.webOrigin = ""
			r := webRequest(c[0], c[1], tokenBody)
			r.Header.Set("Origin", origin)
			checkReply(t, f.do(r), 404, bodyNotFound)
			if len(f.web.calls) != 0 {
				t.Errorf("%v: %q", c, f.web.calls)
			}
		}
	}
}

// A page is the contract's example, field for field.
func TestWebResultsExample(t *testing.T) {
	raw, err := os.ReadFile("../../../docs/examples/web-results-page.json")
	if err != nil {
		t.Fatal(err)
	}
	var example struct {
		Results    []results.Result `json:"results"`
		NextCursor *string          `json:"nextCursor"`
	}
	if err := json.Unmarshal(raw, &example, json.RejectUnknownMembers(true)); err != nil || len(example.Results) == 0 {
		t.Fatalf("the example: %d results, %v", len(example.Results), err)
	}
	var want, got map[string]any
	if err := json.Unmarshal(raw, &want); err != nil {
		t.Fatal(err)
	}
	f := newFakes()
	f.web.stored = example.Results
	w := f.do(webRequest("GET", "/v1/web/results", ""))
	if err := json.Unmarshal(w.Body.Bytes(), &got); err != nil || w.Code != 200 {
		t.Fatalf("%d %s", w.Code, w.Body)
	}
	if fmt.Sprint(got["results"]) != fmt.Sprint(want["results"]) || len(got) != len(want) {
		t.Errorf("got %v, want %v", got, want)
	}
	if v, ok := got["nextCursor"]; !ok || v != nil {
		t.Errorf("nextCursor %v, %v on the last page", v, ok)
	}
	// Nothing stored is an empty list, not null.
	checkReply(t, newFakes().do(webRequest("GET", "/v1/web/results", "")), 200, `{"results":[],"nextCursor":null}`)
}

// The reply is the contract's example, field for field.
func TestWebProgress(t *testing.T) {
	raw, err := os.ReadFile("../../../docs/examples/web-progress.json")
	if err != nil {
		t.Fatal(err)
	}
	var example webProgressReply
	if err := json.Unmarshal(raw, &example, json.RejectUnknownMembers(true)); err != nil || len(example.Programmes) != 2 {
		t.Fatalf("the example: %+v, %v", example, err)
	}
	f := newFakes()
	for _, p := range example.Programmes {
		f.web.programmes = append(f.web.programmes, pgstore.Programme{ID: p.ProgrammeID, DaysDone: p.DaysDone, UpdatedAtEpochMs: p.UpdatedAtEpochMs})
	}
	w := f.do(webRequest("GET", "/v1/web/progress", ""))
	var got, want any
	if json.Unmarshal(raw, &want) != nil || json.Unmarshal(w.Body.Bytes(), &got) != nil || w.Code != 200 || !reflect.DeepEqual(got, want) {
		t.Errorf("%d %s, want %v", w.Code, w.Body, want)
	}
	if !slices.Equal(f.web.progressOf, []string{"u1"}) || w.Header().Get("Cache-Control") != "no-store" {
		t.Errorf("read for %q, %v", f.web.progressOf, w.Header())
	}
	// Nothing stored is an empty list, not null.
	checkReply(t, newFakes().do(webRequest("GET", "/v1/web/progress", "")), 200, `{"programmes":[]}`)
	f.web.getErr = pgstore.ErrBusy
	checkReply(t, f.do(webRequest("GET", "/v1/web/progress", "")), 503, bodyUnavailable)
}

func webResult(id string, started int64) results.Result {
	return results.Result{ResultID: id, StartedAtEpochMs: started, Exercises: []results.Exercise{}}
}

func TestWebResultsPaging(t *testing.T) {
	f := newFakes()
	f.web.stored = []results.Result{webResult("c", 9), webResult("a", 5), webResult("b", 5)}
	get := func(query string) (int, string, string) {
		t.Helper()
		w := f.do(webRequest("GET", "/v1/web/results?"+query, ""))
		var page struct {
			Results []struct {
				ResultID string `json:"resultId"`
			} `json:"results"`
			NextCursor string `json:"nextCursor"`
			Error      string `json:"error"`
		}
		if err := json.Unmarshal(w.Body.Bytes(), &page); err != nil {
			t.Fatal(err)
		}
		ids := page.Error
		for _, r := range page.Results {
			ids += r.ResultID
		}
		return w.Code, ids, page.NextCursor
	}
	const filter = "activity=post_run&since=3"
	status, ids, next := get(filter + "&limit=2")
	if status != 200 || ids != "ca" || next == "" {
		t.Fatalf("first page: %d %s %q", status, ids, next)
	}
	// The limit may change between pages.
	status, ids, last := get(filter + "&limit=1&cursor=" + next)
	if status != 200 || ids != "b" || last != "" {
		t.Errorf("second page: %d %s %q", status, ids, last)
	}
	q := f.web.queries[1]
	if q.Activity != "post_run" || q.Since != 3 || q.Limit != 1 || *q.After != (pgstore.ResultPosition{StartedAtEpochMs: 5, ResultID: "a"}) {
		t.Errorf("query %+v", q)
	}
	asked := len(f.web.queries)
	for _, query := range []string{
		"cursor=" + next, "since=3&cursor=" + next, "activity=post_run&cursor=" + next, "activity=training&since=3&cursor=" + next,
		"activity=post_run&since=4&cursor=" + next, filter + "&cursor=x", filter + "&cursor=", filter + "&cursor=" + next[:len(next)-1],
		filter + "&cursor=" + next + "A",
	} {
		if status, code, _ := get(query); status != 400 || code != "invalid_cursor" {
			t.Errorf("%s: %d %s", query, status, code)
		}
	}
	// Another account's cursor is as good as none.
	f.web.userID = "u2"
	if status, code, _ := get(filter + "&cursor=" + next); status != 400 || code != "invalid_cursor" {
		t.Errorf("another account: %d %s", status, code)
	}
	if len(f.web.queries) != asked {
		t.Error("a refused cursor reached the store")
	}
	f.web.getErr = pgstore.ErrBusy
	checkReply(t, f.do(webRequest("GET", "/v1/web/results", "")), 503, bodyUnavailable)
}

func TestWebResultsQuery(t *testing.T) {
	for query, want := range map[string]pgstore.ResultQuery{
		"":                                  {Limit: 100},
		"limit=1":                           {Limit: 1},
		"limit=500":                         {Limit: 500},
		"since=0":                           {Limit: 100},
		"since=9007199254740992":            {Limit: 100, Since: 1 << 53},
		"activity=training":                 {Limit: 100, Activity: "training"},
		"activity=post%5Frun":               {Limit: 100, Activity: "post_run"},
		"limit=7&since=5&activity=training": {Limit: 7, Since: 5, Activity: "training"},
	} {
		f := newFakes()
		if w := f.do(webRequest("GET", "/v1/web/results?"+query, "")); w.Code != 200 || len(f.web.queries) != 1 || f.web.queries[0] != want {
			t.Errorf("%q: %d %s, %+v", query, w.Code, w.Body, f.web.queries)
		}
	}
	for _, query := range []string{
		"limit=0", "limit=501", "limit=-1", "limit=", "limit=1.5", "limit=01", "limit=+1", "limit=%201", "limit=1e2", "limit=99999999999999999999",
		"since=-1", "since=", "since=9007199254740993", "since=now", "activity=", "activity=Training", "activity=post-run", "activity=other",
		"limit=5&limit=5", "since=1&since=2", "activity=training&activity=post_run", "cursor=a&cursor=a", "Limit=5", "user=u2", "limit", "limit=5;since=1", "%zz=1",
	} {
		f := newFakes()
		checkReply(t, f.do(webRequest("GET", "/v1/web/results?"+query, "")), 400, bodyInvalidQuery)
		if len(f.web.queries) != 0 {
			t.Errorf("%q reached the store", query)
		}
	}
}

// Neither the cookie, the ID token, the query nor the cursor is logged.
func TestWebLogs(t *testing.T) {
	for _, r := range []*http.Request{
		webRequest("POST", "/v1/web/session", `{"idToken":"MARKER"}`), webRequest("GET", "/v1/web/session", ""),
		webRequest("DELETE", "/v1/web/session", "MARKER-body"), webRequest("GET", "/v1/web/results?since=MARKER&cursor=MARKER", ""),
		webRequest("GET", "/v1/web/progress?MARKER=MARKER", ""),
	} {
		for _, err := range []error{nil, errMarker} {
			r.Header.Set("Cookie", "__Host-et_web=MARKER-id; other=MARKER")
			f := newFakes()
			f.web.signInErr, f.web.endErr, f.web.newID = err, err, "MARKER-new"
			var logs bytes.Buffer
			w := serve(f.api(&logs), r)
			line := logLines(t, &logs)
			if len(line) != 1 || line[0]["route"] != r.URL.Path || strings.Contains(logs.String(), "MARKER") || strings.Contains(w.Body.String(), "MARKER") {
				t.Errorf("%s %s: %s %s", r.Method, r.URL.Path, logs.String(), w.Body)
			}
		}
	}
}
