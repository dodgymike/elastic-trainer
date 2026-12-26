package auth_test

import (
	"bytes"
	"context"
	"crypto"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math/big"
	"net/http"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/auth"
	"github.com/dodgymike/elastic-trainer/backend/internal/auth/localkeys"
)

const (
	testClient   = "test-client"
	testIssuer   = "test-issuer"
	testAudience = "test-audience"
)

func must[T any](v T, err error) T {
	if err != nil {
		panic(err)
	}
	return v
}

var b64 = base64.RawURLEncoding.EncodeToString

// Keys are generated once per run and shared; [1] is never published.
var rsaKeys = sync.OnceValue(func() [2]*rsa.PrivateKey {
	return [2]*rsa.PrivateKey{must(rsa.GenerateKey(rand.Reader, 2048)), must(rsa.GenerateKey(rand.Reader, 2048))}
})

var iapKey = sync.OnceValue(func() *ecdsa.PrivateKey { return must(ecdsa.GenerateKey(elliptic.P256(), rand.Reader)) })

func randomHex() string {
	b := make([]byte, 12)
	must(rand.Read(b))
	return hex.EncodeToString(b)
}

// now is a whole second close to the real time, which the ID token library uses.
func now() time.Time { return time.Now().Truncate(time.Second) }

func at(t time.Time) func() time.Time { return func() time.Time { return t } }

// checkErr asserts the sentinel and that no input, or segment of one, appears in the error text.
func checkErr(t *testing.T, err, want error, secrets ...string) {
	t.Helper()
	if !errors.Is(err, want) {
		t.Fatalf("got error %v, want %v", err, want)
	}
	for _, other := range []error{auth.ErrBadToken, auth.ErrUnavailable} {
		if other != want && errors.Is(err, other) {
			t.Fatalf("error %v also matches %v", err, other)
		}
	}
	for _, text := range []string{fmt.Sprintf("%v", err), fmt.Sprintf("%+v", err)} {
		for _, secret := range secrets {
			for _, part := range append(strings.Split(secret, "."), secret) {
				if len(part) >= 6 && strings.Contains(text, part) {
					t.Fatalf("error text repeats %d bytes of input: %q", len(part), text)
				}
			}
		}
	}
}

// keyServer stands in for Google's two key endpoints.
type keyServer struct {
	mu       sync.Mutex
	status   int
	header   http.Header
	body     []byte // overrides the key sets when not nil
	err      error
	urls     []string
	deadline []time.Duration
}

func newKeyServer() *keyServer { return &keyServer{status: http.StatusOK, header: http.Header{}} }

func rsaJWKS() []byte {
	k := rsaKeys()[0]
	return must(json.Marshal(map[string]any{"keys": []map[string]string{{
		"kid": "rsa-test", "kty": "RSA", "n": b64(k.N.Bytes()), "e": b64(big.NewInt(int64(k.E)).Bytes()),
	}}}))
}

func iapJWKS() []byte {
	point := must(iapKey().PublicKey.Bytes())
	return must(json.Marshal(map[string]any{"keys": []map[string]string{{
		"kid": "ec-test", "kty": "EC", "crv": "P-256", "x": b64(point[1:33]), "y": b64(point[33:]),
	}}}))
}

func (s *keyServer) RoundTrip(r *http.Request) (*http.Response, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.urls = append(s.urls, r.URL.String())
	if d, ok := r.Context().Deadline(); ok {
		s.deadline = append(s.deadline, time.Until(d))
	}
	if err := r.Context().Err(); err != nil {
		return nil, err
	}
	if s.err != nil {
		return nil, s.err
	}
	body := s.body
	if body == nil {
		if strings.Contains(r.URL.Path, "iap") {
			body = iapJWKS()
		} else {
			body = rsaJWKS()
		}
	}
	return &http.Response{StatusCode: s.status, Header: s.header.Clone(), Body: io.NopCloser(bytes.NewReader(body)), Request: r}, nil
}

func (s *keyServer) fetches() int {
	s.mu.Lock()
	defer s.mu.Unlock()
	return len(s.urls)
}

func rs256(key *rsa.PrivateKey, signed string) []byte {
	d := sha256.Sum256([]byte(signed))
	return must(rsa.SignPKCS1v15(nil, key, crypto.SHA256, d[:]))
}

func es256(key *ecdsa.PrivateKey, signed string) []byte {
	d := sha256.Sum256([]byte(signed))
	r, s, err := ecdsa.Sign(rand.Reader, key, d[:])
	if err != nil {
		panic(err)
	}
	out := make([]byte, 64)
	r.FillBytes(out[:32])
	s.FillBytes(out[32:])
	return out
}

func jsonSegment(v any) string { return b64(must(json.Marshal(v))) }

func idHeader() map[string]any {
	return map[string]any{"alg": "RS256", "typ": "JWT", "kid": "rsa-test"}
}

func idClaims(t time.Time, sub, nonce string) map[string]any {
	return map[string]any{
		"iss": "accounts.google.com", "aud": testClient, "sub": sub, "nonce": nonce,
		"iat": t.Unix(), "exp": t.Add(time.Hour).Unix(),
	}
}

func signID(header, claims map[string]any) string {
	signed := jsonSegment(header) + "." + jsonSegment(claims)
	return signed + "." + b64(rs256(rsaKeys()[0], signed))
}

// spyMAC records calls to a real in-memory MAC key and can be made to fail.
type spyMAC struct {
	inner *localkeys.MAC
	calls []string
	err   error
	short bool
	log   *[]string
}

func newSpyMAC() *spyMAC { return &spyMAC{inner: must(localkeys.NewMAC())} }

func (m *spyMAC) KeyID() string { return m.inner.KeyID() }

func (m *spyMAC) MAC(ctx context.Context, msg []byte) ([]byte, error) {
	m.calls = append(m.calls, string(msg))
	if m.log != nil {
		*m.log = append(*m.log, "mac "+strings.SplitN(string(msg), "|", 2)[0])
	}
	if m.err != nil {
		return nil, m.err
	}
	out, err := m.inner.MAC(ctx, msg)
	if m.short {
		out = out[:16]
	}
	return out, err
}

// tag computes a MAC without recording a call, to build well-signed but otherwise bad input.
func (m *spyMAC) tag(msg string) string {
	return b64(must(m.inner.MAC(context.Background(), []byte(msg))))
}

func keysOf(current auth.MAC, older ...auth.MAC) *auth.MACKeys {
	return must(auth.NewMACKeys(current, older...))
}

// testSigner is a Signer whose private key the test can also use.
type testSigner struct {
	key   *ecdsa.PrivateKey
	err   error
	sig   []byte
	calls int
	log   *[]string
}

func newTestSigner() *testSigner {
	return &testSigner{key: must(ecdsa.GenerateKey(elliptic.P256(), rand.Reader))}
}

func (s *testSigner) KeyID() string               { return must(auth.Thumbprint(&s.key.PublicKey)) }
func (s *testSigner) PublicKey() *ecdsa.PublicKey { return &s.key.PublicKey }

func (s *testSigner) SignDigest(_ context.Context, digest []byte) ([]byte, error) {
	s.calls++
	if s.log != nil {
		*s.log = append(*s.log, "sign")
	}
	if s.err != nil || s.sig != nil {
		return s.sig, s.err
	}
	r, v, err := ecdsa.Sign(rand.Reader, s.key, digest)
	if err != nil {
		return nil, err
	}
	out := make([]byte, 64)
	r.FillBytes(out[:32])
	v.FillBytes(out[32:])
	return out, nil
}

// otherChar changes one character in the middle of s, where every bit is significant.
func otherChar(s string) string {
	i := len(s) / 2
	c := "A"
	if s[i] == 'A' {
		c = "B"
	}
	return s[:i] + c + s[i+1:]
}

// reencoded sets the unused low bits of the last base64url character: same bytes, different text.
func reencoded(s string) string {
	const alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
	return s[:len(s)-1] + string(alphabet[strings.IndexByte(alphabet, s[len(s)-1])|1])
}

func with(parts []string, i int, v string) string {
	out := append([]string(nil), parts...)
	out[i] = v
	return strings.Join(out, ".")
}
