package app

import (
	"bytes"
	"context"
	"crypto/rand"
	"crypto/rsa"
	"encoding/json/v2"
	"errors"
	"fmt"
	"log/slog"
	"net/http/httptest"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/auth"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
)

var (
	userID   = strings.Repeat("a", 32)
	familyID = strings.Repeat("b", 32)
)

// scripted is a store on which everything works, except the calls told to fail.
type scripted struct {
	fail    map[string]error
	family  pgstore.Family
	deleted bool
	calls   []string
}

func (s *scripted) call(name string) error {
	s.calls = append(s.calls, name)
	if err := s.fail[name]; err != nil {
		return fmt.Errorf("MARKER: %w", err)
	}
	return nil
}

func (s *scripted) ConsumeNonce(context.Context, pgstore.NonceHash, time.Time) error {
	return s.call("ConsumeNonce")
}
func (s *scripted) FindOrCreateUser(context.Context, string) (pgstore.User, error) {
	return pgstore.User{ID: userID}, s.call("FindOrCreateUser")
}
func (s *scripted) CreateFamily(context.Context, string, string, time.Time) (pgstore.Family, error) {
	return s.family, s.call("CreateFamily")
}
func (s *scripted) GetFamily(context.Context, string, string) (pgstore.Family, error) {
	return s.family, s.call("GetFamily")
}
func (s *scripted) MarkFamilyUsed(context.Context, string, string, int64) error {
	return s.call("MarkFamilyUsed")
}
func (s *scripted) AdvanceFamily(context.Context, string, string, int64, time.Time) error {
	return s.call("AdvanceFamily")
}
func (s *scripted) RevokeFamily(context.Context, string, string) error { return s.call("RevokeFamily") }
func (s *scripted) GetUser(context.Context, string) (pgstore.User, error) {
	return pgstore.User{ID: userID}, s.call("GetUser")
}
func (s *scripted) IncrementRate(context.Context, string) (int64, error) {
	return 1, s.call("IncrementRate")
}
func (s *scripted) TouchLastSeen(context.Context, pgstore.User) error { return s.call("TouchLastSeen") }
func (s *scripted) DeleteUser(context.Context, string) error          { return s.call("DeleteUser") }
func (s *scripted) IsDeleted(context.Context, string) (bool, error) {
	return s.deleted, s.call("IsDeleted")
}
func (s *scripted) ApplyDayChanges(context.Context, string, string, []pgstore.DayChange) (int64, error) {
	return 1, s.call("ApplyDayChanges")
}
func (s *scripted) GetProgress(context.Context, string) ([]pgstore.Programme, error) {
	return nil, s.call("GetProgress")
}
func (s *scripted) ClearProgress(context.Context, string, string, int64) error {
	return s.call("ClearProgress")
}
func (s *scripted) PutNew(context.Context, string, time.Time, []pgstore.Result) ([]string, error) {
	return nil, s.call("PutNew")
}

func (s *scripted) CreateWebSession(context.Context, string, pgstore.WebSessionHash, *pgstore.WebSessionHash) error {
	return s.call("CreateWebSession")
}
func (s *scripted) UseWebSession(context.Context, pgstore.WebSessionHash) (string, error) {
	return userID, s.call("UseWebSession")
}
func (s *scripted) EndWebSession(context.Context, pgstore.WebSessionHash) error {
	return s.call("EndWebSession")
}
func (s *scripted) ListResults(context.Context, string, pgstore.ResultQuery) ([]pgstore.Result, bool, error) {
	return []pgstore.Result{{ResultID: "r"}}, true, s.call("ListResults")
}

// flakyMAC fails once told to.
type flakyMAC struct {
	inner auth.MAC
	down  *bool
}

func (m flakyMAC) KeyID() string { return m.inner.KeyID() }

func (m flakyMAC) MAC(ctx context.Context, msg []byte) ([]byte, error) {
	if *m.down {
		return nil, errors.New("MARKER-kms")
	}
	return m.inner.MAC(ctx, msg)
}

// world is the whole service over a scripted store, and everything needed to call each route.
type world struct {
	config  Config
	macDown bool
	keys    *auth.MACKeys
	nonces  *auth.Nonces
	google  issuer
	down    func() // runs once the request is built
}

func newWorld() *world {
	w := &world{config: config(), google: issuer{must(rsa.GenerateKey(rand.Reader, 2048))}}
	w.keys = must(auth.NewMACKeys(w.config.MAC))
	w.nonces = must(auth.NewNonces(w.keys, time.Now, nil))
	w.config.MAC = flakyMAC{w.config.MAC, &w.macDown}
	w.config.Transport = w.google
	return w
}

// flow is one way through the routes.
type flow struct {
	method, path string
	// generation the refresh token names; the family is at familyAt. 0 means no refresh token.
	generation, familyAt int64
	ok                   int
	calls                []string // when nothing fails
}

var flows = map[string]flow{
	"sign-in": {"POST", "/v1/auth/google", 0, 1, 200, []string{"ConsumeNonce", "FindOrCreateUser", "CreateFamily"}},
	"upload": {"POST", "/v1/results", 0, 1, 200,
		[]string{"GetFamily", "MarkFamilyUsed", "IncrementRate", "GetUser", "TouchLastSeen", "PutNew"}},
	"delete":  {"DELETE", "/v1/me", 0, 1, 204, []string{"GetFamily", "MarkFamilyUsed", "IncrementRate", "GetUser", "DeleteUser"}},
	"refresh": {"POST", "/v1/auth/refresh", 1, 1, 200, []string{"GetFamily", "AdvanceFamily", "TouchLastSeen"}},
	"reuse":   {"POST", "/v1/auth/refresh", 1, 3, 401, []string{"GetFamily", "RevokeFamily", "IsDeleted"}},
	"logout":  {"POST", "/v1/auth/logout", 1, 1, 204, []string{"RevokeFamily"}},

	"web sign-in":  {"POST", "/v1/web/session", 0, 1, 204, []string{"ConsumeNonce", "CreateWebSession"}},
	"web session":  {"GET", "/v1/web/session", 0, 1, 200, []string{"UseWebSession", "IncrementRate"}},
	"web sign-out": {"DELETE", "/v1/web/session", 0, 1, 204, []string{"EndWebSession"}},
	"web results":  {"GET", "/v1/web/results", 0, 1, 200, []string{"UseWebSession", "IncrementRate", "ListResults"}},
	"web progress": {"GET", "/v1/web/progress", 0, 1, 200, []string{"UseWebSession", "IncrementRate", "GetProgress"}},
}

func (w *world) send(t *testing.T, f flow, db *scripted) (*httptest.ResponseRecorder, string) {
	t.Helper()
	var logs bytes.Buffer
	c := w.config
	c.Store, c.Log = db, slog.New(slog.NewJSONHandler(&logs, nil))
	h := must(New(c))
	db.family = pgstore.Family{UserID: userID, ID: familyID, Generation: f.familyAt, CreatedAt: time.Now()}
	body := ""
	switch {
	case f.path == "/v1/auth/google" || f.path == "/v1/web/session" && f.method == "POST":
		nonce, _, err := w.nonces.Issue(t.Context())
		if err != nil {
			t.Fatal(err)
		}
		body = `{"idToken":"` + w.google.token(nonce) + `"}`
	case f.generation > 0:
		body = `{"refreshToken":"` + must(auth.EncodeRefreshToken(t.Context(), w.keys, userID, familyID, f.generation)) + `"}`
	case f.method == "POST":
		body = `{"results":[{"resultId":"r","sessionId":"s","programmeId":"p","startedAtEpochMs":1,` +
			`"finishedAtEpochMs":2,"activeSeconds":1,"completed":true,"exercises":[]}]}`
	}
	r := httptest.NewRequest(f.method, f.path, strings.NewReader(body))
	r.Header.Set("Content-Type", "application/json")
	r.Header.Set("Origin", c.WebOrigin)
	r.Header.Set("Cookie", "__Host-et_web="+strings.Repeat("A", 43))
	access := must(auth.NewAccessTokenIssuer(c.Signer, c.Issuer, c.Audience, c.Clock))
	token, _, err := access.Mint(t.Context(), userID, familyID, 1)
	if err != nil {
		t.Fatal(err)
	}
	r.Header.Set("Authorization", "Bearer "+token)
	if w.down != nil {
		w.down()
	}
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, r)
	return rec, logs.String()
}

// check wants the status, code, Retry-After and logged cause, and nothing planted in the log or reply.
func checkVerdict(t *testing.T, name string, w *httptest.ResponseRecorder, logs string, status int, code, cause string) {
	t.Helper()
	var reply, line struct {
		Error string `json:"error"`
		Cause string `json:"cause"`
	}
	if status != 204 && status != 200 {
		_ = json.Unmarshal(w.Body.Bytes(), &reply)
	}
	// The request line is the last.
	lines := strings.Split(strings.TrimSpace(logs), "\n")
	if err := json.Unmarshal([]byte(lines[len(lines)-1]), &line); err != nil {
		t.Fatalf("%s: log %q", name, logs)
	}
	retry := ""
	if status == 503 {
		retry = "5"
	}
	if w.Code != status || reply.Error != code || w.Header().Get("Retry-After") != retry || line.Cause != cause {
		t.Errorf("%s: %d %s Retry-After %q cause %q, want %d %q %q cause %q",
			name, w.Code, w.Body, w.Header().Get("Retry-After"), line.Cause, status, code, retry, cause)
	}
	for _, planted := range []string{"MARKER", userID, familyID} {
		// A sign-in or refresh reply names its user.
		if strings.Contains(logs, planted) || status >= 300 && strings.Contains(w.Body.String(), planted) {
			t.Errorf("%s: %q leaked: %s %s", name, planted, w.Body, logs)
		}
	}
}

var storeErrors = map[string]error{
	"not found": pgstore.ErrNotFound, "not active": pgstore.ErrUserNotActive, "busy": pgstore.ErrBusy,
	"condition lost": pgstore.ErrConditionLost, "invalid": pgstore.ErrInvalid,
	"store error": &pgstore.Error{Op: "Op", Code: "Boom"},
}

const (
	refused = "refused" // the deletion record decides
	signOut = "401"     // ordinary, without asking
	carryOn = "ok"      // the failure does not fail the request

	refusedGoogle = "invalid_token" // the website's words for it
	noAccount     = "no_account"
)

// Every error of every store call on every route. What is not listed is a 503.
func TestStoreErrorMapping(t *testing.T) {
	verdicts := map[string]string{
		"sign-in ConsumeNonce condition lost": signOut, "sign-in ConsumeNonce invalid": signOut,
		"sign-in CreateFamily not found": signOut,
		"upload GetFamily not found":     refused, "upload MarkFamilyUsed not found": refused,
		"upload GetUser not found": refused, "upload IncrementRate not found": refused,
		"upload TouchLastSeen not found": refused, "upload PutNew not active": refused,
		"delete GetFamily not found": refused, "delete MarkFamilyUsed not found": refused,
		"delete GetUser not found": refused, "delete IncrementRate not found": refused,
		"delete DeleteUser not found": carryOn,
		"refresh GetFamily not found": refused, "refresh GetFamily invalid": signOut,
		"refresh AdvanceFamily not found": refused,
		"reuse GetFamily not found":       refused, "reuse GetFamily invalid": signOut,
		"reuse RevokeFamily not found":            refused,
		"web sign-in ConsumeNonce condition lost": refusedGoogle, "web sign-in ConsumeNonce invalid": refusedGoogle,
		"web sign-in CreateWebSession not found": noAccount,
		"web session UseWebSession not found":    signOut, "web session IncrementRate not found": signOut,
		"web results UseWebSession not found": signOut, "web results IncrementRate not found": signOut,
		"web progress UseWebSession not found": signOut, "web progress IncrementRate not found": signOut,
		"web sign-out EndWebSession not found": carryOn,
		"logout RevokeFamily not found":        carryOn, "logout RevokeFamily invalid": carryOn,
	}
	// The touch is only logged, apart from a vanished user on upload.
	for name := range storeErrors {
		verdicts["refresh TouchLastSeen "+name] = carryOn
		if name != "not found" {
			verdicts["upload TouchLastSeen "+name] = carryOn
		}
	}
	w := newWorld()
	for route, f := range flows {
		db := &scripted{}
		rec, logs := w.send(t, f, db)
		code := ""
		if f.ok == 401 {
			code = "unauthorized"
		}
		checkVerdict(t, route, rec, logs, f.ok, code, "")
		// The list of calls keeps the table honest, and shows no needless ones.
		if !slices.Equal(db.calls, f.calls) {
			t.Errorf("%s: calls %q, want %q", route, db.calls, f.calls)
		}
		for _, call := range f.calls {
			if call == "IsDeleted" {
				continue // below
			}
			for name, err := range storeErrors {
				for _, deleted := range []bool{false, true} {
					key := route + " " + call + " " + name
					db := &scripted{fail: map[string]error{call: err}, deleted: deleted}
					rec, logs := w.send(t, f, db)
					if !slices.Contains(db.calls, call) {
						t.Fatalf("%s: not reached: %q", key, db.calls)
					}
					status, code, cause := 503, "unavailable", err.Error()
					switch verdicts[key] {
					case carryOn:
						status, code, cause = f.ok, "", ""
					case signOut:
						status, code, cause = 401, "unauthorized", ""
					case refusedGoogle:
						status, code, cause = 401, "invalid_token", ""
					case noAccount:
						status, code, cause = 403, "no_account", ""
					case refused:
						status, code, cause = 401, "unauthorized", ""
						if deleted {
							code = "account_gone"
						}
					}
					checkVerdict(t, fmt.Sprintf("%s deleted=%t", key, deleted), rec, logs, status, code, cause)
					if asked := slices.Contains(db.calls, "IsDeleted"); route != "reuse" && asked != (verdicts[key] == refused) {
						t.Errorf("%s: record read %t: %q", key, asked, db.calls)
					}
					if call == "TouchLastSeen" && verdicts[key] == carryOn &&
						!strings.Contains(logs, `"msg":"last seen not updated"`) {
						t.Errorf("%s: failure not logged: %s", key, logs)
					}
				}
			}
		}
	}
}

// A record that cannot be read is never a verdict, whatever the error.
func TestRecordCheckFails(t *testing.T) {
	w := newWorld()
	for route, trigger := range map[string]string{
		"upload": "GetFamily", "delete": "GetFamily", "refresh": "GetFamily", "reuse": "",
	} {
		for name, err := range storeErrors {
			db := &scripted{fail: map[string]error{"IsDeleted": err}, deleted: true}
			if trigger != "" {
				db.fail[trigger] = pgstore.ErrNotFound
			}
			rec, logs := w.send(t, flows[route], db)
			checkVerdict(t, route+" "+name, rec, logs, 503, "unavailable", err.Error())
			if !slices.Contains(db.calls, "IsDeleted") {
				t.Errorf("%s: record not read: %q", route, db.calls)
			}
		}
	}
}

// No failure of any store call sign-in makes is account_gone, even with a live deletion record.
func TestSignInIgnoresDeletionRecords(t *testing.T) {
	w := newWorld()
	for _, call := range flows["sign-in"].calls {
		for name, err := range storeErrors {
			db := &scripted{fail: map[string]error{call: err}, deleted: true}
			rec, _ := w.send(t, flows["sign-in"], db)
			if !slices.Contains(db.calls, call) || slices.Contains(db.calls, "IsDeleted") {
				t.Errorf("%s %s: calls %q", call, name, db.calls)
			}
			vanished := call == "CreateFamily" && name == "not found"
			if rec.Body.String() == gone || vanished && (rec.Code != 401 || rec.Body.String() != unauthorized) {
				t.Errorf("%s %s: %d %s", call, name, rec.Code, rec.Body)
			}
		}
	}
}

// A key service failure is a 503 whose cause reaches the log, on the routes that go through session too.
func TestKeyServiceFailureHasACause(t *testing.T) {
	w := newWorld()
	for _, route := range []string{"refresh", "logout", "web sign-in"} {
		// The token is made while the key still works.
		w.down = func() { w.macDown = true }
		rec, logs := w.send(t, flows[route], &scripted{})
		checkVerdict(t, route, rec, logs, 503, "unavailable", "could not check: MAC failed")
		w.down, w.macDown = nil, false
	}
}
