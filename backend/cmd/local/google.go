package main

import (
	"bytes"
	"crypto"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json/v2"
	"io"
	"math/big"
	"mime"
	"net/http"
	"strings"
	"time"
)

// The fake Google issuer is in package main, so that no other package can import it.
const (
	localGoogleRoute = "/local/google-token"
	localClientID    = "local-client-id"
	fakeKeyID        = "local-fake-key"
)

type fakeGoogle struct {
	key   *rsa.PrivateKey
	clock func() time.Time
}

// newFakeGoogle makes a key that lasts as long as the process.
func newFakeGoogle(clock func() time.Time) (*fakeGoogle, error) {
	key, err := rsa.GenerateKey(rand.Reader, 2048)
	if err != nil {
		return nil, err
	}
	return &fakeGoogle{key, clock}, nil
}

func segment(b []byte) string { return base64.RawURLEncoding.EncodeToString(b) }

// RoundTrip answers every request with the key set, without any network.
func (g *fakeGoogle) RoundTrip(req *http.Request) (*http.Response, error) {
	body, err := json.Marshal(map[string]any{"keys": []map[string]string{{
		"kty": "RSA", "alg": "RS256", "use": "sig", "kid": fakeKeyID,
		"n": segment(g.key.N.Bytes()), "e": segment(big.NewInt(int64(g.key.E)).Bytes()),
	}}})
	if err != nil {
		return nil, err
	}
	return &http.Response{
		StatusCode: http.StatusOK, Proto: "HTTP/1.1", ProtoMajor: 1, ProtoMinor: 1,
		Header: http.Header{"Content-Type": {"application/json"}},
		Body:   io.NopCloser(bytes.NewReader(body)), ContentLength: int64(len(body)), Request: req,
	}, nil
}

// claims are those of a Google ID token, including the made-up email and name Google would send.
func (g *fakeGoogle) claims(nonce, account string) map[string]any {
	now := g.clock()
	return map[string]any{
		"iss": "https://accounts.google.com", "aud": localClientID, "sub": "local-sub-" + account,
		"email": account + "@example.invalid", "email_verified": true, "name": "Made Up " + account,
		"picture": "https://example.invalid/" + account + ".png",
		"nonce":   nonce, "iat": now.Unix(), "exp": now.Add(time.Hour).Unix(),
	}
}

func (g *fakeGoogle) sign(claims map[string]any) (string, error) {
	header, err := json.Marshal(map[string]string{"alg": "RS256", "kid": fakeKeyID, "typ": "JWT"})
	if err != nil {
		return "", err
	}
	payload, err := json.Marshal(claims)
	if err != nil {
		return "", err
	}
	signed := segment(header) + "." + segment(payload)
	digest := sha256.Sum256([]byte(signed))
	signature, err := rsa.SignPKCS1v15(rand.Reader, g.key, crypto.SHA256, digest[:])
	if err != nil {
		return "", err
	}
	return signed + "." + segment(signature), nil
}

func validAccount(s string) bool {
	return s != "" && len(s) <= 32 &&
		strings.Trim(s, "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_") == ""
}

// ServeHTTP is the local-only route that stands in for signing in on a phone. It logs nothing.
func (g *fakeGoogle) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	refuse := func(status int, message string) { http.Error(w, message, status) }
	if r.Method != http.MethodPost {
		w.Header().Set("Allow", http.MethodPost)
		refuse(http.StatusMethodNotAllowed, "use POST")
		return
	}
	// Requiring the type stops a web page from posting here without a preflight.
	if media, _, err := mime.ParseMediaType(r.Header.Get("Content-Type")); err != nil || media != "application/json" {
		refuse(http.StatusBadRequest, "content type must be application/json")
		return
	}
	var in struct {
		Nonce   string `json:"nonce"`
		Account string `json:"account"`
	}
	if err := json.UnmarshalRead(io.LimitReader(r.Body, 4096), &in, json.RejectUnknownMembers(true)); err != nil ||
		in.Nonce == "" || !validAccount(in.Account) {
		refuse(http.StatusBadRequest, "want a nonce and an account of letters, digits, - or _")
		return
	}
	token, err := g.sign(g.claims(in.Nonce, in.Account))
	if err != nil {
		refuse(http.StatusInternalServerError, "cannot sign")
		return
	}
	body, err := json.Marshal(map[string]string{"idToken": token})
	if err != nil {
		refuse(http.StatusInternalServerError, "cannot encode")
		return
	}
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	_, _ = w.Write(body)
}
