package main

// Accounts over their whole life, through the HTTP handler and a real database.

import (
	"context"
	"encoding/base64"
	"encoding/json/v2"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
)

const (
	ok           = ""
	unauthorized = "unauthorized"
	gone         = "account_gone"
)

func uploadBody(ids ...string) string {
	var results []string
	for _, id := range ids {
		results = append(results, `{"resultId":"`+id+`","sessionId":"s","programmeId":"p","startedAtEpochMs":1,`+
			`"finishedAtEpochMs":2,"activeSeconds":1,"completed":true,"exercises":[]}`)
	}
	return `{"results":[` + strings.Join(results, ",") + `]}`
}

func refreshBody(token string) string { return `{"refreshToken":"` + token + `"}` }

// send is one request; unlike post it may be called from any goroutine.
func (l *local) send(ctx context.Context, method, path, token, body string) (int, string) {
	r := httptest.NewRequestWithContext(ctx, method, path, strings.NewReader(body))
	r.Host = "127.0.0.1:8080"
	r.Header.Set("Content-Type", "application/json")
	if token != "" {
		r.Header.Set("Authorization", "Bearer "+token)
	}
	w := httptest.NewRecorder()
	l.svc.handler.ServeHTTP(w, r)
	return w.Code, w.Body.String()
}

// call wants the status and error code; a 204 has no body.
func (l *local) call(method, path, token, body string, status int, code string) map[string]any {
	l.t.Helper()
	got, text := l.send(l.t.Context(), method, path, token, body)
	l.requests++
	var reply map[string]any
	if status == 204 && text != "" || status != 204 && json.Unmarshal([]byte(text), &reply) != nil {
		l.t.Fatalf("%s %s: %d %q", method, path, got, text)
	}
	if errorCode, _ := reply["error"].(string); got != status || errorCode != code {
		l.t.Fatalf("%s %s: %d %s, want %d %q", method, path, got, text, status, code)
	}
	return reply
}

func (l *local) upload(s session, status int, code string, ids ...string) map[string]any {
	l.t.Helper()
	return l.call("POST", "/v1/results", s.access, uploadBody(ids...), status, code)
}

// days marks one day of a programme done, after a clear. That is new to the account, so the change is applied.
func (l *local) days(s session, programme string) {
	l.t.Helper()
	now := l.now.UnixMilli()
	l.call("POST", "/v1/progress/"+programme+"/clear", s.access, fmt.Sprintf(`{"clearedAtEpochMs":%d}`, now-1), 204, ok)
	reply := l.call("POST", "/v1/progress/"+programme+"/changes", s.access,
		fmt.Sprintf(`{"changes":[{"day":1,"done":true,"changedAtEpochMs":%d},{"day":2,"done":true,"changedAtEpochMs":%d}]}`, now, now-1), 200, ok)
	if reply["applied"] != float64(1) || reply["ignored"] != float64(1) {
		l.t.Errorf("days done: %v", reply)
	}
}

// refresh trades s's refresh token; the sessions seen are added to all.
func (l *local) refresh(s session, all *[]session) session {
	l.t.Helper()
	reply := l.call("POST", "/v1/auth/refresh", "", refreshBody(s.refresh), 200, ok)
	if !slices.Equal(keys(reply), []string{"accessToken", "accessTokenExpiresIn", "refreshToken", "userId"}) ||
		reply["accessTokenExpiresIn"] != float64(900) || reply["userId"] != s.userID {
		l.t.Fatalf("refresh reply %v", keys(reply))
	}
	next := session{access: reply["accessToken"].(string), refresh: reply["refreshToken"].(string), userID: s.userID}
	*all = append(*all, next)
	return next
}

func (l *local) refused(s session, code string) {
	l.t.Helper()
	l.call("POST", "/v1/auth/refresh", "", refreshBody(s.refresh), 401, code)
}

func (l *local) logout(s session) {
	l.t.Helper()
	l.call("POST", "/v1/auth/logout", "", refreshBody(s.refresh), 204, ok)
}

func accepted(reply map[string]any) string {
	return fmt.Sprint(reply["accepted"], reply["duplicate"], reply["rejected"])
}

// serverLog marks the database server's log and returns a check that what was written since is really there.
func serverLog(t *testing.T, s *storage) func() {
	path := os.Getenv("PGSTORE_TEST_SERVER_LOG")
	before, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	return func() {
		t.Helper()
		tag := fmt.Sprintf("log-probe-%d", time.Now().UnixNano())
		err := s.env.Admin.InTx(t.Context(), func(q db.Querier) error {
			if _, err := q.Query(t.Context(), "SET LOCAL log_statement = 'all'", nil); err != nil {
				return err
			}
			_, err := q.Query(t.Context(), "SELECT CAST('"+tag+"' AS text)", nil)
			return err
		})
		if err != nil {
			t.Fatal(err)
		}
		f, err := os.Open(path)
		if err != nil {
			t.Fatal(err)
		}
		defer f.Close()
		if _, err := f.Seek(before.Size(), io.SeekStart); err != nil {
			t.Fatal(err)
		}
		// The logger may still be writing: read until the probe shows.
		for deadline := time.Now().Add(limit); ; {
			added, err := io.ReadAll(f)
			if err != nil {
				t.Fatal(err)
			}
			if strings.Contains(string(added), tag) {
				return
			}
			if time.Now().After(deadline) {
				t.Fatal("the named file is not the server's log: the probe never reached it")
			}
		}
	}
}

// Refresh, a lost reply, reuse, logout, deletion and signing up again; then what was stored and logged.
func TestAccountLife(t *testing.T) {
	output := captureOutput(t)
	l := newLocal(t)
	probe := serverLog(t, l.storage)
	var sessions []session // every token ever handed out
	signIn := func(account string) session {
		t.Helper()
		s := l.signIn(account)
		sessions = append(sessions, s)
		return s
	}

	// Duplicates, then refresh, which counts as being seen.
	first := signIn("erin")
	if got := accepted(l.upload(first, 200, ok, "result-one")); got != "[result-one] [] []" {
		t.Errorf("upload: %s", got)
	}
	l.now = l.now.Add(time.Second)
	if got := accepted(l.upload(first, 200, ok, "result-one")); got != "[] [result-one] []" {
		t.Errorf("again: %s", got)
	}
	l.storage.notSeenSince(first.userID, "2000-01-01")
	second := l.refresh(first, &sessions)
	if got, want := l.storage.lastSeen(first.userID), l.now.UTC().Format(time.DateOnly); got != want {
		t.Errorf("last seen after refresh %s, want %s", got, want)
	}
	// The reply was lost: the old token gives the same refresh token, until the new pair is used.
	if again := l.refresh(first, &sessions); again.refresh != second.refresh {
		t.Error("a lost refresh reply gave another refresh token")
	}
	l.upload(second, 200, ok)
	// Reuse after use signs the family out, the new pair included.
	l.refused(first, unauthorized)
	l.upload(second, 401, unauthorized)
	l.refused(second, unauthorized)

	// Refreshing the new token is also a use of it.
	chain := signIn("erin")
	l.refresh(l.refresh(chain, &sessions), &sessions)
	l.refused(chain, unauthorized)

	// Logout.
	out := signIn("erin")
	l.logout(out)
	l.refused(out, unauthorized)
	l.upload(out, 401, unauthorized)
	l.call("DELETE", "/v1/me", out.access, "", 401, unauthorized)
	l.logout(out)

	// Deletion, with two devices signed in. The body is ignored.
	phone, tablet := signIn("erin"), signIn("erin")
	if phone.userID != first.userID {
		t.Fatal("a second user for one account")
	}
	l.upload(phone, 200, ok, "result-two")
	l.days(phone, "programme-one")
	if got := l.storage.about(phone.userID); !slices.Contains(got, "trainer.results") {
		t.Fatalf("nothing to delete: %v", got)
	}
	l.call("DELETE", "/v1/me", phone.access, "MARKER-body", 204, ok)
	if got := l.storage.about(phone.userID); !slices.Equal(got, []string{"trainer.deletion_records"}) {
		t.Errorf("after deletion: %v", got)
	}
	for _, s := range []session{phone, tablet} {
		l.upload(s, 401, gone, "result-three")
		l.call("DELETE", "/v1/me", s.access, "", 401, gone)
		l.refused(s, gone)
		l.logout(s)
	}
	back := signIn("erin")
	if back.userID == phone.userID {
		t.Fatal("the deleted user came back")
	}
	if got := accepted(l.upload(back, 200, ok, "result-one")); got != "[result-one] [] []" {
		t.Errorf("an old result survived: %s", got)
	}
	l.days(back, "programme-one")
	l.webCall("POST", "/v1/web/session", "", idTokenBody(l.webToken("erin")), 204, ok)
	rows := l.storage.about(back.userID)
	slices.Sort(rows)
	want := []string{"trainer.families", "trainer.progress_days", "trainer.progress_programmes", "trainer.rate_counters", "trainer.results", "trainer.users", "trainer.web_sessions"}
	if !slices.Equal(rows, want) {
		t.Errorf("new user's rows %v", rows)
	}
	l.upload(phone, 401, gone)

	// Privacy. Every table holds something now, so the scan of each means something. Only the sweep writes to
	// inactive_deletions, which has a day and a count.
	stored := l.storage.contents()
	tables := l.storage.tables()
	if len(tables) < 6 {
		t.Fatalf("tables %v", tables)
	}
	for _, table := range tables {
		if table != "trainer.inactive_deletions" && !slices.ContainsFunc(stored, func(item string) bool { return strings.HasPrefix(item, table+" ") }) {
			t.Errorf("%s is empty, so nothing was checked in it", table)
		}
	}
	all := strings.Join(stored, "\n")
	logs := l.logs.String()
	if lines := slices.Collect(strings.Lines(logs)); len(lines) != l.requests || l.requests < 30 {
		t.Errorf("%d log lines for %d requests", len(lines), l.requests)
	}
	if strings.Contains(logs, `"level":"ERROR"`) {
		t.Errorf("error lines: %s", logs)
	}

	secret := []string{"erin@example.invalid", "Made Up erin", "local-sub-erin", "https://example.invalid/erin.png"}
	for _, s := range sessions {
		for _, token := range []string{s.idToken, s.access, s.refresh} {
			if token == "" {
				continue // refresh gives no ID token
			}
			secret = append(secret, token)
			for part := range strings.SplitSeq(token, ".") {
				if len(part) > 32 {
					secret = append(secret, part)
				}
			}
		}
		if s.nonce != "" {
			secret = append(secret, s.nonce)
		}
	}
	private := []string{"MARKER", "programme-one", "result-one", "result-two", first.userID, back.userID,
		familyID(t, first.access), familyID(t, back.access)}
	// The deleted user's Google key is the new user's too, and used nonces outlive their users.
	private = append(private, l.storage.hashes()...)
	for _, s := range secret {
		if strings.Contains(all, s) {
			t.Errorf("storage holds %.40q", s)
		}
		if strings.Contains(logs, s) {
			t.Errorf("logs hold %.40q", s)
		}
	}
	// The claims the search is for were really in the ID token.
	payload, err := base64.RawURLEncoding.DecodeString(strings.Split(first.idToken, ".")[1])
	for _, claim := range secret[:4] {
		if err != nil || !strings.Contains(string(payload), claim) {
			t.Errorf("ID token lacks %q (%v)", claim, err)
		}
	}
	for _, s := range private {
		if strings.Contains(logs, s) {
			t.Errorf("logs hold %.40q", s)
		}
	}
	if got := output(); got != "" {
		t.Errorf("written outside the log: %.300q", got)
	}
	l.storage.env.Marker(append(secret, private...)...) // checked when the test ends
	probe()
}

// An identical upload within the same second is taken for the call's own earlier write, so it is accepted.
func TestIdenticalUploadAgain(t *testing.T) {
	l := newLocal(t)
	s := l.signIn("frank")
	rows := func() (items []string) {
		for _, item := range l.storage.contents() {
			if strings.HasPrefix(item, "trainer.results ") {
				items = append(items, item)
			}
		}
		slices.Sort(items)
		return items
	}
	const both = "[result-one result-two] [] []"
	if got := accepted(l.upload(s, 200, ok, "result-one", "result-two")); got != both {
		t.Fatalf("upload: %s", got)
	}
	stored := rows()
	one := func(id string) bool { return strings.Contains(strings.Join(stored, "\n"), `"`+id+`"`) }
	if len(stored) != 2 || !one("result-one") || !one("result-two") {
		t.Fatalf("stored %v", stored)
	}
	if got := accepted(l.upload(s, 200, ok, "result-one", "result-two")); got != both {
		t.Errorf("same second: %s", got)
	}
	if got := rows(); !slices.Equal(got, stored) {
		t.Errorf("same second: rows %v, were %v", got, stored)
	}
	l.now = l.now.Add(time.Second)
	if got := accepted(l.upload(s, 200, ok, "result-one", "result-two")); got != "[] [result-one result-two] []" {
		t.Errorf("a second later: %s", got)
	}
	if got := rows(); !slices.Equal(got, stored) {
		t.Errorf("a second later: rows %v, were %v", got, stored)
	}
}

// fill stores n more results for a user, received at at.
func (l *local) fill(userID, prefix string, n int, at time.Time) {
	l.t.Helper()
	l.storage.query(fmt.Sprintf(`INSERT INTO trainer.results SELECT '%s', '%s' || g, 's', 'p', 0, 0, 0, false,
		jsonb_build_array(), to_timestamp(%d) FROM generate_series(1, %d) AS g`, userID, prefix, at.Unix(), n))
}

// Uploads around both limits, through every layer.
func TestUploadsAtTheLimits(t *testing.T) {
	l := newLocal(t)
	s := l.signIn("grace")
	l.fill(s.userID, "old-", pgstore.MaxStoredResults-2, l.now.Add(-48*time.Hour))
	if got := accepted(l.upload(s, 200, ok, "z", "y", "b", "a")); got !=
		"[z y] [] [map[reason:storage_full resultId:b] map[reason:storage_full resultId:a]]" {
		t.Errorf("part fits: %s", got)
	}
	// The reply was lost and the app sends it all again.
	l.now = l.now.Add(time.Second)
	if got := accepted(l.upload(s, 200, ok, "z", "y", "b", "a")); got !=
		"[] [z y] [map[reason:storage_full resultId:b] map[reason:storage_full resultId:a]]" {
		t.Errorf("sent again: %s", got)
	}
	if got := accepted(l.upload(s, 200, ok, "z", "old-1")); got != "[] [z old-1] []" {
		t.Errorf("only repeats: %s", got)
	}
	l.upload(s, 403, "storage_full", "b", "a")

	busy := l.signIn("heidi")
	l.fill(busy.userID, "today-", pgstore.MaxDailyResults, l.now.Add(-time.Hour))
	w, reply := l.post("/v1/results", busy.access, uploadBody("a"))
	if w.Code != 429 || reply["error"] != "rate_limited" || w.Header().Get("Retry-After") != "82800" {
		t.Errorf("daily limit: %d %s Retry-After %q", w.Code, w.Body, w.Header().Get("Retry-After"))
	}
	if got := accepted(l.upload(busy, 200, ok, "today-1")); got != "[] [today-1] []" {
		t.Errorf("a repeat at the daily limit: %s", got)
	}
	// The daily limit does not stop the account from being deleted.
	l.call("DELETE", "/v1/me", busy.access, "", 204, ok)
	if left := l.storage.about(busy.userID); !slices.Equal(left, []string{"trainer.deletion_records"}) {
		t.Errorf("left %v", left)
	}
}

// Requests with the access token of a signed-out session are refused, and do not count for the user's others.
func TestSignedOutRequestsAreNotCounted(t *testing.T) {
	l := newLocal(t)
	out, other := l.signIn("ivan"), l.signIn("ivan")
	l.logout(out)
	for range 65 {
		l.upload(out, 401, unauthorized, "a")
	}
	if got := accepted(l.upload(other, 200, ok, "a")); got != "[a] [] []" {
		t.Errorf("the other session: %s", got)
	}
	l.call("DELETE", "/v1/me", other.access, "", 204, ok)
}

// A request over the limit still counts as using its token pair, so the refresh token before it is then a reused one.
func TestNewPairIsUsedOverTheLimit(t *testing.T) {
	l := newLocal(t)
	var all []session
	first := l.signIn("judy")
	second := l.refresh(first, &all)
	for range 60 {
		l.upload(first, 200, ok)
	}
	l.upload(second, 429, "rate_limited")
	l.refused(first, unauthorized)
	l.refused(second, unauthorized)
	l.now = l.now.Add(time.Minute)
	l.upload(second, 401, unauthorized)
}

// An account keeps its newest sign-ins. The one before them is signed out: 401 for its requests and refresh, and
// its logout answers as ever.
func TestOldestSignInEnds(t *testing.T) {
	l := newLocal(t)
	var all []session
	for range pgstore.MaxFamilies + 1 {
		l.now = l.now.Add(time.Second)
		all = append(all, l.signIn("karl"))
	}
	l.upload(all[0], 401, unauthorized, "a")
	l.call("DELETE", "/v1/me", all[0].access, "", 401, unauthorized)
	l.refused(all[0], unauthorized)
	l.logout(all[0])
	l.refresh(all[1], &all)
	l.upload(all[2], 200, ok, "a")
}

// vanishing deletes the user just before their new token family is written.
type vanishing struct {
	db.DB
	delete func(userID string)
}

func (v vanishing) Query(ctx context.Context, sql string, args db.Args) ([]db.Row, error) {
	if strings.Contains(sql, "INSERT INTO trainer.families") {
		v.delete(args["user"].(string))
	}
	return v.DB.Query(ctx, sql, args)
}

// A deletion that overtakes a sign-in gets an ordinary 401, and the next try makes a new account.
func TestSignInMeetsDeletion(t *testing.T) {
	l := newLocal(t)
	plain := l.svc
	var deleted []string
	svc, err := newService(vanishing{l.storage.env.App, func(userID string) {
		deleted = append(deleted, userID)
		l.storage.deleteUser(userID)
	}}, func() time.Time { return l.now }, &l.logs)
	if err != nil {
		t.Fatal(err)
	}
	l.svc = svc
	made := l.want(localGoogleRoute, "", `{"nonce":"`+l.nonce()+`","account":"grace"}`, 200, "")
	status, body := l.send(t.Context(), "POST", "/v1/auth/google", "", idTokenBody(made["idToken"].(string)))
	if status != 401 || body != `{"error":"unauthorized","message":"sign in again"}` {
		t.Fatalf("sign-in: %d %s", status, body)
	}
	if len(deleted) != 1 {
		t.Fatalf("deleted %d users", len(deleted))
	}
	if got := l.storage.about(deleted[0]); !slices.Equal(got, []string{"trainer.deletion_records"}) {
		t.Errorf("left %v", got)
	}
	l.svc = plain
	if again := l.signIn("grace"); again.userID == deleted[0] {
		t.Error("the deleted user came back")
	}
}

// gate lets the other request go when this one reaches its statement number at, or ends.
type gate struct {
	at, seen int
	open     func()
}

type gateKey struct{}

type gated struct{ db.DB }

func (g gated) Query(ctx context.Context, sql string, args db.Args) ([]db.Row, error) {
	if gate, ok := ctx.Value(gateKey{}).(*gate); ok {
		if gate.seen == gate.at {
			gate.open()
		}
		gate.seen++
	}
	return g.DB.Query(ctx, sql, args)
}

type result struct {
	status int
	body   string
}

// Deletion against another request of the same account, on real goroutines. Each round lets one start and
// releases the other at a later statement each time, the last being after it has ended: so both orders happen.
func TestDeletionRaces(t *testing.T) {
	const points = 8 // more than any route's statements
	for _, race := range []struct {
		name         string
		method, path string
		body         func(session) (token, body string)
		won          int // the other request's status when it got in first
	}{
		{"upload", "POST", "/v1/results",
			func(s session) (string, string) { return s.access, uploadBody("raced-result") }, 200},
		{"refresh", "POST", "/v1/auth/refresh",
			func(s session) (string, string) { return "", refreshBody(s.refresh) }, 200},
		{"delete", "DELETE", "/v1/me", func(s session) (string, string) { return s.access, "" }, 204},
	} {
		t.Run(race.name, func(t *testing.T) {
			l := newLocal(t)
			svc, err := newService(gated{l.storage.env.App}, func() time.Time { return l.now }, &l.logs)
			if err != nil {
				t.Fatal(err)
			}
			l.svc = svc
			statuses := map[int]int{}
			for round := range 2 * (points + 1) * 2 {
				s := l.signIn(fmt.Sprintf("racer%d", round))
				l.storage.notSeenSince(s.userID, "2000-01-01") // so that the upload writes it
				deletionLeads, at := round%2 == 0, round/2%(points+1)
				if at == points {
					at = 1000 // never reached
				}
				released := make(chan struct{})
				open := sync.OnceFunc(func() { close(released) })
				leading := context.WithValue(t.Context(), gateKey{}, &gate{at: at, open: open})

				token, body := race.body(s)
				var deletion, other result
				deletes := func(ctx context.Context) {
					deletion.status, deletion.body = l.send(ctx, "DELETE", "/v1/me", s.access, "")
				}
				others := func(ctx context.Context) {
					other.status, other.body = l.send(ctx, race.method, race.path, token, body)
				}
				lead, follow := deletes, others
				if !deletionLeads {
					lead, follow = others, deletes
				}
				var wg sync.WaitGroup
				wg.Go(func() { defer open(); lead(leading) })
				wg.Go(func() { <-released; follow(t.Context()) })
				wg.Wait()

				where := fmt.Sprintf("round %d (deletion leads %t, at %d)", round, deletionLeads, at)
				isGone := func(r result) bool { return r.status == 401 && strings.Contains(r.body, `"`+gone+`"`) }
				statuses[other.status]++
				// Two deletions: either may be the one refused.
				if deletion.status != 204 && !(race.name == "delete" && isGone(deletion) && other.status == 204) {
					t.Errorf("%s: DELETE %d %s", where, deletion.status, deletion.body)
				}
				switch {
				case isGone(other):
				case other.status != race.won:
					t.Errorf("%s: %s %d %s", where, race.path, other.status, other.body)
				case race.name == "upload" && !strings.Contains(other.body, `"accepted":["raced-result"]`):
					t.Errorf("%s: upload %s", where, other.body)
				case race.name == "refresh":
					// A pair made before the deletion is dead after it.
					var next struct{ AccessToken, RefreshToken string }
					if err := json.Unmarshal([]byte(other.body), &next, json.MatchCaseInsensitiveNames(true)); err != nil {
						t.Fatal(err)
					}
					made := session{access: next.AccessToken, refresh: next.RefreshToken}
					l.upload(made, 401, gone)
					l.refused(made, gone)
				}
				if got := l.storage.about(s.userID); !slices.Equal(got, []string{"trainer.deletion_records"}) {
					t.Errorf("%s: left %v", where, got)
				}
				if t.Failed() {
					break
				}
			}
			if statuses[race.won] == 0 || statuses[http.StatusUnauthorized] == 0 {
				t.Errorf("only one order happened: %v", statuses)
			}
			t.Logf("statuses of %s: %v", race.path, statuses)
			if strings.Contains(l.logs.String(), `"level":"ERROR"`) {
				t.Error("a racing request logged an error")
			}
		})
	}
}
