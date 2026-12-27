package app

import (
	"bytes"
	"context"
	"crypto"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json/v2"
	"io"
	"log/slog"
	"math/big"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/auth"
	"github.com/dodgymike/elastic-trainer/backend/internal/auth/localkeys"
	"github.com/dodgymike/elastic-trainer/backend/internal/httpapi"
	"github.com/dodgymike/elastic-trainer/backend/internal/store"
)

func must[T any](v T, err error) T {
	if err != nil {
		panic(err)
	}
	return v
}

func segment(b []byte) string { return base64.RawURLEncoding.EncodeToString(b) }

// issuer is a Google that signs with a key made for this run and serves its key set with no network.
type issuer struct{ key *rsa.PrivateKey }

func (g issuer) RoundTrip(req *http.Request) (*http.Response, error) {
	body := must(json.Marshal(map[string]any{"keys": []map[string]string{{
		"kty": "RSA", "alg": "RS256", "use": "sig", "kid": "k",
		"n": segment(g.key.N.Bytes()), "e": segment(big.NewInt(int64(g.key.E)).Bytes()),
	}}}))
	return &http.Response{StatusCode: 200, Header: http.Header{}, Body: io.NopCloser(bytes.NewReader(body)), Request: req}, nil
}

func (g issuer) token(nonce string) string {
	signed := segment([]byte(`{"alg":"RS256","kid":"k"}`)) + "." + segment(must(json.Marshal(map[string]any{
		"iss": "https://accounts.google.com", "aud": "client", "sub": "made-up-sub", "nonce": nonce,
		"exp": time.Now().Add(time.Hour).Unix(),
	})))
	digest := sha256.Sum256([]byte(signed))
	return signed + "." + segment(must(rsa.SignPKCS1v15(rand.Reader, g.key, crypto.SHA256, digest[:])))
}

// signInHandler is the real sign-in route, adapter and auth service over db.
func signInHandler(t *testing.T) (handler func(db signInStore) http.Handler, token func() string) {
	t.Helper()
	g := issuer{must(rsa.GenerateKey(rand.Reader, 2048))}
	keys := must(auth.NewMACKeys(must(localkeys.NewMAC())))
	nonces := must(auth.NewNonces(keys, time.Now, nil))
	google := must(auth.NewGoogleVerifier("client", g, time.Now))
	access := must(auth.NewAccessTokenIssuer(must(localkeys.NewSigner()), "i", "a", time.Now))
	account := must(localkeys.NewMAC())
	handler = func(db signInStore) http.Handler {
		return httpapi.New(slog.New(slog.DiscardHandler), httpapi.Services{SignIn: &signer{db, func(s auth.Store) (*auth.SignInService, error) {
			return auth.NewSignInService(google, nonces, access, keys, account, s, time.Now, nil)
		}}})
	}
	token = func() string {
		nonce, _, err := nonces.Issue(context.Background())
		if err != nil {
			t.Fatal(err)
		}
		return g.token(nonce)
	}
	return handler, token
}

func signIn(h http.Handler, idToken string) (int, string) {
	r := httptest.NewRequest(http.MethodPost, "/v1/auth/google", strings.NewReader(`{"idToken":"`+idToken+`"}`))
	r.Header.Set("Content-Type", "application/json")
	w := httptest.NewRecorder()
	h.ServeHTTP(w, r)
	return w.Code, w.Body.String()
}

const (
	gone         = `{"error":"account_gone","message":"this account no longer exists"}`
	unauthorized = `{"error":"unauthorized","message":"sign in again"}`
	unavailable  = `{"error":"unavailable","message":"try again later"}`
)

func TestSignInVerdicts(t *testing.T) {
	handler, token := signInHandler(t)
	cases := []struct {
		name   string
		db     *fakeDB
		status int
		body   string
	}{
		{"deleting at find", &fakeDB{findErr: store.ErrUserDeleting}, 401, gone},
		{"deleting at create", &fakeDB{createErr: store.ErrUserDeleting}, 401, gone},
		{"profile missing at create", &fakeDB{createErr: store.ErrNotFound}, 401, unauthorized},
		{"deleting at touch", &fakeDB{touchErr: store.ErrUserDeleting}, 401, gone},
		{"profile missing at touch", &fakeDB{touchErr: store.ErrNotFound}, 401, unauthorized},
		{"touch fails", &fakeDB{touchErr: store.ErrBusy}, 503, unavailable},
		{"neither active nor deleting", &fakeDB{createErr: store.ErrUserNotActive}, 401, unauthorized},
		{"nonce used", &fakeDB{consumeErr: store.ErrConditionLost}, 401, unauthorized},
		{"nonce expired meanwhile", &fakeDB{consumeErr: store.ErrInvalid}, 401, unauthorized},
		{"nonce store busy", &fakeDB{consumeErr: store.ErrBusy}, 503, unavailable},
		{"find fails", &fakeDB{findErr: errStore}, 503, unavailable},
		{"create busy", &fakeDB{createErr: store.ErrBusy}, 503, unavailable},
	}
	for _, tc := range cases {
		if status, body := signIn(handler(tc.db), token()); status != tc.status || body != tc.body {
			t.Errorf("%s: %d %s, want %d %s", tc.name, status, body, tc.status, tc.body)
		}
	}
	db := &fakeDB{}
	if status, body := signIn(handler(db), token()); status != 200 || !strings.Contains(body, `"userId":"store-user"`) {
		t.Errorf("success: %d %s", status, body)
	}
	if db.family[0] != "store-user" || len(db.family[1]) != 32 || db.key == "" || strings.Contains(db.key, "made-up-sub") {
		t.Errorf("family %v, key %q", db.family, db.key)
	}
}

// deletingOnce is deleting for one account key lookup and has a missing profile for the rest.
type deletingOnce struct {
	fakeDB
	mu    sync.Mutex
	finds int
}

func (d *deletingOnce) FindOrCreateUser(context.Context, string) (store.User, error) {
	d.mu.Lock()
	defer d.mu.Unlock()
	d.finds++
	if d.finds%2 == 0 {
		return store.User{}, store.ErrUserDeleting
	}
	return store.User{ID: "u"}, nil
}

func (d *deletingOnce) ConsumeNonce(context.Context, store.NonceHash, time.Time) error { return nil }

func (d *deletingOnce) TouchLastSeen(context.Context, store.User) error { return nil }

func (d *deletingOnce) CreateFamily(context.Context, string, string, time.Time) (store.Family, error) {
	return store.Family{}, store.ErrNotFound
}

// One request's store error must never decide another's reply.
func TestSignInErrorsAreNotShared(t *testing.T) {
	handler, token := signInHandler(t)
	h := handler(&deletingOnce{})
	const n = 20
	tokens, bodies := make([]string, n), make([]string, n)
	for i := range tokens {
		tokens[i] = token()
	}
	var wg sync.WaitGroup
	for i := range n {
		wg.Go(func() { _, bodies[i] = signIn(h, tokens[i]) })
	}
	wg.Wait()
	counts := map[string]int{}
	for _, b := range bodies {
		counts[b]++
	}
	if counts[gone] != n/2 || counts[unauthorized] != n/2 {
		t.Errorf("replies %v", counts)
	}
}

type deletions bool

func (d deletions) IsDeleted(context.Context, string) (bool, error) { return bool(d), nil }

// emptyDB has neither the family nor the profile.
type emptyDB struct{ fakeDB }

func (*emptyDB) GetFamily(context.Context, string, string) (store.Family, error) {
	return store.Family{}, store.ErrNotFound
}

func (*emptyDB) GetUser(context.Context, string) (store.User, error) {
	return store.User{}, store.ErrNotFound
}

func TestNewPassesTheDeletionCheckerOn(t *testing.T) {
	for _, tc := range []struct {
		deleted deletions
		body    string
	}{{true, gone}, {false, unauthorized}} {
		c := config()
		c.Store, c.Deletions = &emptyDB{}, tc.deleted
		h := must(New(c))
		issuer := must(auth.NewAccessTokenIssuer(c.Signer, c.Issuer, c.Audience, c.Clock))
		token, _, err := issuer.Mint(context.Background(), strings.Repeat("a", 32), strings.Repeat("b", 32), 1)
		if err != nil {
			t.Fatal(err)
		}
		r := httptest.NewRequest(http.MethodPost, "/v1/results", strings.NewReader(`{"results":[]}`))
		r.Header.Set("Content-Type", "application/json")
		r.Header.Set("Authorization", "Bearer "+token)
		w := httptest.NewRecorder()
		h.ServeHTTP(w, r)
		if w.Code != 401 || w.Body.String() != tc.body {
			t.Errorf("deleted %t: %d %s", tc.deleted, w.Code, w.Body)
		}
	}
}

func config() Config {
	mac := must(localkeys.NewMAC())
	return Config{
		Log: slog.New(slog.DiscardHandler), Store: &fakeDB{},
		Signer: must(localkeys.NewSigner()), MAC: mac, AccountMAC: must(localkeys.NewMAC()),
		GoogleClientID: "client", Issuer: "i", Audience: "a", Transport: issuer{},
		Clock: time.Now, Deletions: deletions(false),
	}
}

func TestNewRequiresEverySetting(t *testing.T) {
	if h, err := New(config()); err != nil || h == nil {
		t.Fatalf("full config: %v", err)
	}
	for name, clear := range map[string]func(*Config){
		"Log": func(c *Config) { c.Log = nil }, "Store": func(c *Config) { c.Store = nil },
		"Signer": func(c *Config) { c.Signer = nil },
		"MAC":    func(c *Config) { c.MAC = nil }, "AccountMAC": func(c *Config) { c.AccountMAC = nil },
		"GoogleClientID": func(c *Config) { c.GoogleClientID = "" }, "Issuer": func(c *Config) { c.Issuer = "" },
		"Audience": func(c *Config) { c.Audience = "" }, "Transport": func(c *Config) { c.Transport = nil },
		"Clock": func(c *Config) { c.Clock = nil }, "Deletions": func(c *Config) { c.Deletions = nil },
	} {
		c := config()
		clear(&c)
		func() {
			defer func() {
				if p := recover(); p != nil {
					t.Errorf("missing %s: panic %v", name, p)
				}
			}()
			if h, err := New(c); err == nil || h != nil {
				t.Errorf("missing %s: accepted", name)
			}
		}()
	}
}

func TestNoDeletionRecords(t *testing.T) {
	if deleted, err := (NoDeletionRecords{}).IsDeleted(context.Background(), "u"); deleted || err != nil {
		t.Errorf("%t, %v", deleted, err)
	}
}
