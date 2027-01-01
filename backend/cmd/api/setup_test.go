package main

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"errors"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"os/exec"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/auth"
	"github.com/dodgymike/elastic-trainer/backend/internal/httpapi"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
)

var settingNames = []string{
	"DB_CLUSTER_ARN", "DB_SECRET_ARN", "DB_NAME", "SIGNING_KEY_ID", "MAC_KEY_ID", "ACCOUNT_MAC_KEY_ID", "GOOGLE_CLIENT_ID", "TOKEN_ISSUER", "TOKEN_AUDIENCE",
}

func environment(missing ...string) func(string) string {
	return func(name string) string {
		if !slices.Contains(settingNames, name) || slices.Contains(missing, name) {
			return ""
		}
		return "VALUE-of-" + name
	}
}

func TestMissingSettingsAreNamedWithoutValues(t *testing.T) {
	cases := [][]string{settingNames, {"MAC_KEY_ID", "TOKEN_AUDIENCE"}}
	for _, name := range settingNames {
		cases = append(cases, []string{name})
	}
	for _, missing := range cases {
		h, err := setup(context.Background(), environment(missing...), slog.New(slog.DiscardHandler))
		if err == nil || h != nil {
			t.Fatalf("missing %v: accepted", missing)
		}
		for _, name := range settingNames {
			// ACCOUNT_MAC_KEY_ID contains MAC_KEY_ID, so look for the name as a whole list entry.
			listed := slices.Contains(strings.Split(strings.TrimPrefix(err.Error(), "missing settings: "), ", "), name)
			if listed != slices.Contains(missing, name) {
				t.Errorf("missing %v: %v", missing, err)
			}
		}
		if strings.Contains(err.Error(), "VALUE") {
			t.Errorf("value in %v", err)
		}
	}
	s, err := readSettings(environment())
	want := settings{
		"VALUE-of-DB_CLUSTER_ARN", "VALUE-of-DB_SECRET_ARN", "VALUE-of-DB_NAME", "VALUE-of-SIGNING_KEY_ID", "VALUE-of-MAC_KEY_ID", "VALUE-of-ACCOUNT_MAC_KEY_ID",
		"VALUE-of-GOOGLE_CLIENT_ID", "VALUE-of-TOKEN_ISSUER", "VALUE-of-TOKEN_AUDIENCE", "",
	}
	if err != nil || s != want {
		t.Errorf("%+v, %v", s, err)
	}
	// The website's origin is not required, and is taken as it is when set.
	s, err = readSettings(func(name string) string {
		if name == "WEB_ORIGIN" {
			return "VALUE-of-WEB_ORIGIN"
		}
		return environment()(name)
	})
	if want.webOrigin = "VALUE-of-WEB_ORIGIN"; err != nil || s != want {
		t.Errorf("%+v, %v", s, err)
	}
}

// fakeAWS points the AWS clients at a local server, with made-up credentials and no ambient settings.
func fakeAWS(t *testing.T, url string) {
	for name, value := range map[string]string{
		"AWS_ENDPOINT_URL_KMS": url, "AWS_ENDPOINT_URL_RDS_DATA": url, "AWS_REGION": "local",
		"AWS_ACCESS_KEY_ID": "fake", "AWS_SECRET_ACCESS_KEY": "fake", "AWS_SESSION_TOKEN": "", "AWS_PROFILE": "",
		"AWS_CONFIG_FILE": "/dev/null", "AWS_SHARED_CREDENTIALS_FILE": "/dev/null",
		"AWS_EC2_METADATA_DISABLED": "true", "AWS_IGNORE_CONFIGURED_ENDPOINT_URLS": "false",
	} {
		t.Setenv(name, value)
	}
}

// A KMS failure at start-up must not quote the key id or the service's message. The fake KMS is on loopback.
func TestStartUpErrorFromKMSIsSafe(t *testing.T) {
	var called bool
	kms := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		called = true
		w.Header().Set("Content-Type", "application/x-amz-json-1.1")
		w.WriteHeader(400)
		_, _ = w.Write([]byte(`{"__type":"NotFoundException","message":"MARKER VALUE-of-SIGNING_KEY_ID"}`))
	}))
	defer kms.Close()
	fakeAWS(t, kms.URL)
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	h, err := setup(ctx, environment(), slog.New(slog.DiscardHandler))
	if err == nil || h != nil || !called {
		t.Fatalf("err %v, KMS called %t", err, called)
	}
	if strings.Contains(err.Error(), "MARKER") || strings.Contains(err.Error(), "VALUE") {
		t.Errorf("unsafe error: %v", err)
	}
}

// The lock is checked before anything else: no AWS call is made here, and a bad setting stops the start.
func TestEnforceWithoutASecretStopsTheStart(t *testing.T) {
	getenv := func(name string) string {
		if name == "ORIGIN_LOCK_MODE" {
			return "enforce"
		}
		return environment()(name)
	}
	h, err := setup(context.Background(), getenv, slog.New(slog.DiscardHandler))
	if err == nil || h != nil || !strings.Contains(err.Error(), "ORIGIN_SECRET") {
		t.Fatalf("handler %v, err %v", h, err)
	}
}

// Every setting reaches its place. The fake KMS and Data API are on loopback.
func TestSettingsReachTheirPlaces(t *testing.T) {
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	der, err := x509.MarshalPKIXPublicKey(&key.PublicKey)
	if err != nil {
		t.Fatal(err)
	}
	var asked []string // operation and the key, or cluster, secret and database, named
	aws := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, operation, _ := strings.Cut(r.Header.Get("X-Amz-Target"), ".")
		var in struct {
			KeyId                            string
			ResourceArn, SecretArn, Database string
		}
		if err := json.NewDecoder(r.Body).Decode(&in); err != nil {
			t.Error(err)
		}
		if r.URL.Path == "/Execute" { // the Data API
			asked = append(asked, strings.Join([]string{"Execute", in.ResourceArn, in.SecretArn, in.Database}, " "))
			_, _ = w.Write([]byte(`{"records":[]}`))
			return
		}
		asked = append(asked, operation+" "+in.KeyId)
		w.Header().Set("Content-Type", "application/x-amz-json-1.1")
		_ = json.NewEncoder(w).Encode(map[string]map[string]any{
			"GetPublicKey": {"KeyId": in.KeyId, "PublicKey": der, "KeySpec": "ECC_NIST_P256", "KeyUsage": "SIGN_VERIFY"},
			"GenerateMac":  {"Mac": make([]byte, 32)},
		}[operation])
	}))
	defer aws.Close()
	fakeAWS(t, aws.URL)
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()

	if h, err := setup(ctx, environment(), slog.New(slog.DiscardHandler)); err != nil || h == nil {
		t.Fatalf("setup: %v", err)
	}
	checkLockedSetup(ctx, t)
	// A paused database must not stop a start.
	if slices.ContainsFunc(asked, func(a string) bool { return strings.HasPrefix(a, "Execute") }) {
		t.Errorf("database asked at start-up: %q", asked)
	}
	asked = nil
	log := slog.New(slog.DiscardHandler)
	c, err := configure(ctx, environment(), log)
	if err != nil {
		t.Fatal(err)
	}
	if c.GoogleClientID != "VALUE-of-GOOGLE_CLIENT_ID" || c.Issuer != "VALUE-of-TOKEN_ISSUER" ||
		c.Audience != "VALUE-of-TOKEN_AUDIENCE" {
		t.Errorf("client id %q, issuer %q, audience %q", c.GoogleClientID, c.Issuer, c.Audience)
	}
	if c.Log != log {
		t.Error("Config.Log is not the logger passed in")
	}
	if _, err := c.MAC.MAC(ctx, []byte("m")); err != nil {
		t.Fatal(err)
	}
	if _, err := c.AccountMAC.MAC(ctx, []byte("m")); err != nil {
		t.Fatal(err)
	}
	if _, err := c.Store.GetUser(ctx, strings.Repeat("a", 32)); !errors.Is(err, pgstore.ErrNotFound) {
		t.Fatal(err)
	}
	want := []string{
		"GetPublicKey VALUE-of-SIGNING_KEY_ID", "GenerateMac VALUE-of-MAC_KEY_ID",
		"GenerateMac VALUE-of-ACCOUNT_MAC_KEY_ID", "Execute VALUE-of-DB_CLUSTER_ARN VALUE-of-DB_SECRET_ARN VALUE-of-DB_NAME",
	}
	if !slices.Equal(asked, want) {
		t.Errorf("asked %q, want %q", asked, want)
	}
}

// checkLockedSetup sends health checks through the Lambda adapter to a service that enforces the lock.
func checkLockedSetup(ctx context.Context, t *testing.T) {
	t.Helper()
	secret := strings.Repeat("s", 64)
	getenv := func(name string) string {
		switch name {
		case "ORIGIN_LOCK_MODE":
			return "enforce"
		case "ORIGIN_SECRET":
			return secret
		}
		return environment()(name)
	}
	var out bytes.Buffer
	h, err := setup(ctx, getenv, slog.New(slog.NewJSONHandler(&out, nil)))
	if err != nil {
		t.Fatal(err)
	}
	e := event(t)
	if res := invoke(t, h, e); res.StatusCode != 403 {
		t.Errorf("health without the header: %d", res.StatusCode)
	}
	if !strings.Contains(out.String(), "gateway-id-1") || strings.Contains(out.String(), "MARKER") {
		t.Errorf("log %s", out.String())
	}
	e.Headers["x-origin-verify"] = secret // API Gateway sends names in lower case
	if res := invoke(t, h, e); res.StatusCode != 200 {
		t.Errorf("health with the header: %d", res.StatusCode)
	}
}

func TestRequestDeadline(t *testing.T) {
	lambdaDeadline := time.Now().Add(time.Hour)
	for name, tc := range map[string]struct {
		parent func() (context.Context, context.CancelFunc)
		want   time.Time
	}{
		"500 ms before Lambda's": {func() (context.Context, context.CancelFunc) {
			return context.WithDeadline(context.Background(), lambdaDeadline)
		}, lambdaDeadline.Add(-500 * time.Millisecond)},
		"none without Lambda's": {func() (context.Context, context.CancelFunc) {
			return context.WithCancel(context.Background())
		}, time.Time{}},
	} {
		ctx, cancel := tc.parent()
		var got time.Time
		var inner context.Context
		h := http.HandlerFunc(func(_ http.ResponseWriter, r *http.Request) {
			inner = r.Context()
			got, _ = inner.Deadline()
		})
		if _, err := adapt(h)(ctx, event(t)); err != nil {
			t.Fatal(err)
		}
		if !got.Equal(tc.want) {
			t.Errorf("%s: deadline %v, want %v", name, got, tc.want)
		}
		if !tc.want.IsZero() && inner.Err() == nil {
			t.Errorf("%s: context not cancelled after the reply", name)
		}
		cancel()
	}
}

// signedInFakes lets one upload through the middleware.
type signedInFakes struct{ httpapi.AccountStore }

func (signedInFakes) Verify(string) (auth.AccessClaims, error) {
	return auth.AccessClaims{UserID: "u", FamilyID: "f", Generation: 1}, nil
}

func (signedInFakes) GetFamily(context.Context, string, string) (pgstore.Family, error) {
	return pgstore.Family{Generation: 1, Used: true}, nil
}

func (signedInFakes) GetUser(context.Context, string) (pgstore.User, error) {
	return pgstore.User{ID: "u"}, nil
}

func (signedInFakes) IncrementRate(context.Context, string) (int64, error) { return 1, nil }
func (signedInFakes) TouchLastSeen(context.Context, pgstore.User) error    { return nil }

func TestUploadThroughAdapter(t *testing.T) {
	h := httpapi.New(slog.New(slog.DiscardHandler), httpapi.Services{
		Tokens: signedInFakes{}, Accounts: signedInFakes{}, Clock: time.Now,
	})
	// Nothing valid to store, so no result store is needed.
	const empty = `{"results":[]}`
	padded := func(n int) string { return empty + strings.Repeat(" ", n-len(empty)) }
	encoded := func(s string) string { return base64.StdEncoding.EncodeToString([]byte(s)) }
	for _, tc := range []struct {
		name, body string
		status     int
		code       string
	}{
		{"bad base64", "MARKER-not base64!", 400, `"error":"malformed_json"`},
		// Encoded it is well over 256 KB.
		{"at the limit once decoded", encoded(padded(256 * 1024)), 200, `"accepted":[]`},
		{"over the limit once decoded", encoded(padded(256*1024 + 1)), 413, `"error":"body_too_large"`},
	} {
		e := event(t)
		e.RawPath, e.RequestContext.HTTP.Method = "/v1/results", "POST"
		e.Headers = map[string]string{"content-type": "application/json", "authorization": "Bearer t"}
		e.Body, e.IsBase64Encoded = tc.body, true
		res := invoke(t, h, e)
		if res.StatusCode != tc.status || !bytes.Contains([]byte(res.Body), []byte(tc.code)) ||
			strings.Contains(res.Body, "MARKER") {
			t.Errorf("%s: %d %.200s", tc.name, res.StatusCode, res.Body)
		}
	}
}

// The fake sign-in, the in-memory keys, the local database drivers and DynamoDB must not be linked into the Lambda.
func TestDependencies(t *testing.T) {
	out, err := exec.Command("go", "list", "-deps", ".").Output()
	if err != nil {
		t.Fatal(err)
	}
	deps := strings.Fields(string(out))
	if !slices.Contains(deps, "github.com/dodgymike/elastic-trainer/backend/internal/app") {
		t.Fatalf("unexpected list of %d packages", len(deps))
	}
	for _, dep := range deps {
		for _, banned := range []string{"localkeys", "/cmd/local", "jackc/pgx", "/pgxdb", "/pgtest", "dynamodb", "/internal/store"} {
			if strings.Contains(dep, banned) {
				t.Errorf("cmd/api depends on %s", dep)
			}
		}
	}
}
