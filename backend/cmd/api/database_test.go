package main

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/x509"
	"encoding/json"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/app"
	"github.com/dodgymike/elastic-trainer/backend/internal/auth"
)

// A paused database, through the real Data API client and the whole service. AWS is a fake on loopback.
func TestResumingDatabaseIsUnavailable(t *testing.T) {
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	der, err := x509.MarshalPKIXPublicKey(&key.PublicKey)
	if err != nil {
		t.Fatal(err)
	}
	var asked int // of the database
	aws := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/x-amz-json-1.1")
		if r.URL.Path == "/Execute" {
			asked++
			w.Header().Set("Content-Type", "application/json")
			w.Header().Set("X-Amzn-Errortype", "DatabaseResumingException")
			w.Header().Set("X-Amzn-Requestid", "made-up-request")
			w.WriteHeader(400)
			_, _ = w.Write([]byte(`{"message":"MARKER is resuming"}`))
			return
		}
		var in struct {
			KeyId   string
			Message []byte
		}
		if err := json.NewDecoder(r.Body).Decode(&in); err != nil {
			t.Error(err)
		}
		_, operation, _ := strings.Cut(r.Header.Get("X-Amz-Target"), ".")
		out := map[string]any{"KeyId": in.KeyId}
		switch operation {
		case "GetPublicKey":
			out["PublicKey"], out["KeySpec"], out["KeyUsage"] = der, "ECC_NIST_P256", "SIGN_VERIFY"
		case "GenerateMac":
			out["Mac"] = make([]byte, 32)
		case "Sign":
			out["Signature"], err = ecdsa.SignASN1(rand.Reader, key, in.Message)
			if err != nil {
				t.Error(err)
			}
		}
		_ = json.NewEncoder(w).Encode(out)
	}))
	defer aws.Close()
	fakeAWS(t, aws.URL)
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()

	var logs bytes.Buffer
	c, err := configure(ctx, environment(), slog.New(slog.NewJSONHandler(&logs, nil)))
	if err != nil {
		t.Fatal(err)
	}
	h, err := app.New(c)
	if err != nil {
		t.Fatal(err)
	}
	if asked != 0 {
		t.Fatalf("%d database calls at start-up", asked)
	}
	user, family := strings.Repeat("a", 32), strings.Repeat("b", 32)
	keys, err := auth.NewMACKeys(c.MAC)
	if err != nil {
		t.Fatal(err)
	}
	refresh, err := auth.EncodeRefreshToken(ctx, keys, user, family, 1)
	if err != nil {
		t.Fatal(err)
	}
	issuer, err := auth.NewAccessTokenIssuer(c.Signer, c.Issuer, c.Audience, c.Clock)
	if err != nil {
		t.Fatal(err)
	}
	access, _, err := issuer.Mint(ctx, user, family, 1)
	if err != nil {
		t.Fatal(err)
	}
	refreshBody := `{"refreshToken":"` + refresh + `"}`
	for _, tc := range []struct{ method, path, body, operation string }{
		{"POST", "/v1/auth/refresh", refreshBody, "GetFamily"},
		{"POST", "/v1/auth/logout", refreshBody, "RevokeFamily"},
		{"POST", "/v1/results", `{"results":[]}`, "GetFamily"},
		{"DELETE", "/v1/me", "", "GetFamily"},
	} {
		logs.Reset()
		asked = 0
		r := httptest.NewRequest(tc.method, tc.path, strings.NewReader(tc.body)).WithContext(ctx)
		r.Header.Set("Content-Type", "application/json")
		r.Header.Set("Authorization", "Bearer "+access)
		w := httptest.NewRecorder()
		h.ServeHTTP(w, r)
		const body = `{"error":"unavailable","message":"try again later"}`
		if w.Code != 503 || w.Body.String() != body || w.Header().Get("Retry-After") != "5" || asked == 0 {
			t.Errorf("%s: %d %s Retry-After %q, %d calls", tc.path, w.Code, w.Body, w.Header().Get("Retry-After"), asked)
		}
		cause := `"cause":"pgstore: ` + tc.operation + `: DatabaseResumingException (request made-up-request)"`
		if !strings.Contains(logs.String(), cause) || strings.Contains(logs.String(), "MARKER") {
			t.Errorf("%s: log %s", tc.path, &logs)
		}
	}
}
