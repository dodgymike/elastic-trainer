package auth_test

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"crypto/x509"
	"encoding/asn1"
	"encoding/base64"
	"encoding/json"
	"errors"
	"math"
	"math/big"
	"reflect"
	"strings"
	"testing"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/auth"
)

func newIssuer(s auth.Signer, clock func() time.Time) *auth.AccessTokenIssuer {
	return must(auth.NewAccessTokenIssuer(s, testIssuer, testAudience, clock))
}

func newVerifier(clock func() time.Time, keys ...*ecdsa.PublicKey) *auth.AccessTokenVerifier {
	return must(auth.NewAccessTokenVerifier(testIssuer, testAudience, clock, keys...))
}

func accessClaims(t time.Time) map[string]any {
	return map[string]any{"iss": testIssuer, "aud": testAudience, "sub": "user-0001", "fam": "family-0001",
		"gen": 3, "iat": t.Unix(), "exp": t.Add(15 * time.Minute).Unix()}
}

func signAccess(s *testSigner, header, claims map[string]any) string {
	signed := jsonSegment(header) + "." + jsonSegment(claims)
	return signed + "." + b64(es256(s.key, signed))
}

func accessHeaderFor(s *testSigner) map[string]any {
	return map[string]any{"alg": "ES256", "typ": "JWT", "kid": s.KeyID()}
}

func segmentJSON(t *testing.T, s string) map[string]any {
	t.Helper()
	var m map[string]any
	if err := json.Unmarshal(must(base64.RawURLEncoding.DecodeString(s)), &m); err != nil {
		t.Fatal(err)
	}
	return m
}

func TestAccessTokenShape(t *testing.T) {
	start, s := now(), newTestSigner()
	token, lifetime, err := newIssuer(s, at(start)).Mint(context.Background(), "user-0001", "family-0001", 3)
	if err != nil || lifetime != 15*time.Minute {
		t.Fatal(lifetime, err)
	}
	p := strings.Split(token, ".")
	if len(p) != 3 {
		t.Fatal(token)
	}
	// Independent RFC 7638 thumbprint: a P-256 PKIX key ends with X and Y; map keys marshal sorted.
	der := must(x509.MarshalPKIXPublicKey(&s.key.PublicKey))
	xy := der[len(der)-64:]
	sum := sha256.Sum256(must(json.Marshal(map[string]string{"crv": "P-256", "kty": "EC", "x": b64(xy[:32]), "y": b64(xy[32:])})))
	want := map[string]any{"alg": "ES256", "typ": "JWT", "kid": b64(sum[:])}
	if got := segmentJSON(t, p[0]); !reflect.DeepEqual(got, want) {
		t.Fatalf("header %v, want %v", got, want)
	}
	claims := accessClaims(start)
	claims["gen"], claims["iat"], claims["exp"] = 3.0, float64(start.Unix()), float64(start.Unix()+900)
	if got := segmentJSON(t, p[1]); !reflect.DeepEqual(got, claims) {
		t.Fatalf("claims %v, want %v", got, claims)
	}
	sig := must(base64.RawURLEncoding.DecodeString(p[2]))
	digest := sha256.Sum256([]byte(p[0] + "." + p[1]))
	if len(sig) != 64 || !ecdsa.Verify(&s.key.PublicKey, digest[:], new(big.Int).SetBytes(sig[:32]), new(big.Int).SetBytes(sig[32:])) {
		t.Fatal("signature does not verify")
	}
	got, err := newVerifier(at(start), s.PublicKey()).Verify(token)
	wantClaims := auth.AccessClaims{UserID: "user-0001", FamilyID: "family-0001", Generation: 3, ExpiresAt: time.Unix(start.Unix()+900, 0).UTC()}
	if err != nil || got != wantClaims {
		t.Fatal(got, err)
	}
}

func TestAccessTokenRejects(t *testing.T) {
	start, s, stranger := now(), newTestSigner(), newTestSigner()
	good := signAccess(s, accessHeaderFor(s), accessClaims(start))
	p := strings.Split(good, ".")
	header := func(key string, value any) string {
		h := accessHeaderFor(s)
		if value == nil {
			delete(h, key)
		} else {
			h[key] = value
		}
		return signAccess(s, h, accessClaims(start))
	}
	claim := func(key string, value any) string {
		c := accessClaims(start)
		if value == nil {
			delete(c, key)
		} else {
			c[key] = value
		}
		return signAccess(s, accessHeaderFor(s), c)
	}
	sig := must(base64.RawURLEncoding.DecodeString(p[2]))
	r, sv := new(big.Int).SetBytes(sig[:32]), new(big.Int).SetBytes(sig[32:])
	raw := func(b []byte) string { return with(p, 2, b64(b)) }
	zeroed := func(from int) []byte {
		out := append([]byte(nil), sig...)
		clear(out[from : from+32])
		return out
	}
	hs := jsonSegment(map[string]any{"alg": "HS256", "typ": "JWT", "kid": s.KeyID()}) + "." + p[1]
	mac := hmac.New(sha256.New, must(x509.MarshalPKIXPublicKey(&s.key.PublicKey)))
	mac.Write([]byte(hs))

	cases := map[string]string{
		"empty":                 "",
		"two segments":          p[0] + "." + p[1],
		"four segments":         good + ".x",
		"oversize":              claim("sub", strings.Repeat("u", 4096)),
		"header not base64":     with(p, 0, "!!!!"),
		"payload not base64":    with(p, 1, "!!!!"),
		"signature not base64":  with(p, 2, "!!!!"),
		"signature padded":      with(p, 2, p[2]+"=="),
		"signature newline":     with(p, 2, p[2]+"\n"),
		"signature reencoded":   with(p, 2, reencoded(p[2])),
		"tampered header":       with(p, 0, jsonSegment(map[string]any{"alg": "ES256", "typ": "JWT", "kid": s.KeyID(), "x": 1})),
		"tampered payload":      with(p, 1, strings.Split(claim("sub", "user-0002"), ".")[1]),
		"tampered signature":    with(p, 2, otherChar(p[2])),
		"signature empty":       with(p, 2, ""),
		"signature short":       raw(sig[:63]),
		"signature long":        raw(append(append([]byte(nil), sig...), 0)),
		"DER signature":         raw(must(asn1.Marshal(struct{ R, S *big.Int }{r, sv}))),
		"r zero":                raw(zeroed(0)),
		"s zero":                raw(zeroed(32)),
		"r and s zero":          raw(make([]byte, 64)),
		"alg none":              header("alg", "none"),
		"alg none unsigned":     jsonSegment(map[string]any{"alg": "none", "typ": "JWT", "kid": s.KeyID()}) + "." + p[1] + ".",
		"alg HS256":             header("alg", "HS256"),
		"HS256 with public key": hs + "." + b64(mac.Sum(nil)),
		"alg RS256":             header("alg", "RS256"),
		"alg ES384":             header("alg", "ES384"),
		"alg lower case":        header("alg", "es256"),
		"alg missing":           header("alg", nil),
		"typ wrong":             header("typ", "at+jwt"),
		"typ missing":           header("typ", nil),
		"kid unknown":           header("kid", stranger.KeyID()),
		"kid missing":           header("kid", nil),
		"signed by another key": with(p, 2, b64(es256(stranger.key, p[0]+"."+p[1]))),
		"wrong iss":             claim("iss", "other"),
		"iss missing":           claim("iss", nil),
		"wrong aud":             claim("aud", "other"),
		"aud array":             claim("aud", []string{testAudience}),
		"aud missing":           claim("aud", nil),
		"sub missing":           claim("sub", nil),
		"sub empty":             claim("sub", ""),
		"fam missing":           claim("fam", nil),
		"fam empty":             claim("fam", ""),
		"gen missing":           claim("gen", nil),
		"gen zero":              claim("gen", 0),
		"gen negative":          claim("gen", -1),
		"gen string":            claim("gen", "3"),
		"exp missing":           claim("exp", nil),
		"iat missing":           claim("iat", nil),
		"lifetime one too long": claim("exp", start.Unix()+901),
		"lifetime a day":        claim("exp", start.Add(24*time.Hour).Unix()),
	}
	v := newVerifier(at(start), s.PublicKey())
	if _, err := v.Verify(good); err != nil {
		t.Fatal(err)
	}
	for name, bad := range cases {
		t.Run(name, func(t *testing.T) {
			got, err := v.Verify(bad)
			checkErr(t, err, auth.ErrBadToken, bad)
			if name == "oversize" && !strings.Contains(err.Error(), "access token too long") {
				t.Fatalf("got %v, want the length refusal", err)
			}
			if got != (auth.AccessClaims{}) {
				t.Fatal(got)
			}
		})
	}
}

// exp - iat must not wrap around int64 and pass the 15 minute limit.
func TestAccessTokenLifetimeOverflow(t *testing.T) {
	s := newTestSigner()
	c := accessClaims(now())
	c["iat"], c["exp"] = int64(math.MinInt64/2), int64(math.MaxInt64/2+2)
	token := signAccess(s, accessHeaderFor(s), c)
	_, err := newVerifier(time.Now, s.PublicKey()).Verify(token)
	checkErr(t, err, auth.ErrBadToken, token)
}

func TestAccessTokenClockAllowance(t *testing.T) {
	start, s := now(), newTestSigner()
	token, _, err := newIssuer(s, at(start)).Mint(context.Background(), "user-0001", "family-0001", 1)
	if err != nil {
		t.Fatal(err)
	}
	for _, c := range []struct {
		name   string
		offset time.Duration
		ok     bool
	}{
		{"last second of life", 899 * time.Second, true},
		{"at exp", 900 * time.Second, true},
		{"29 s after exp", 929 * time.Second, true},
		{"30 s after exp", 930 * time.Second, false},
		{"long after", 24 * time.Hour, false},
		{"iat 30 s ahead", -30 * time.Second, true},
		{"iat 31 s ahead", -31 * time.Second, false},
	} {
		t.Run(c.name, func(t *testing.T) {
			_, err := newVerifier(at(start.Add(c.offset)), s.PublicKey()).Verify(token)
			if c.ok && err != nil {
				t.Fatal(err)
			} else if !c.ok {
				checkErr(t, err, auth.ErrBadToken, token)
			}
		})
	}
}

func TestAccessTokenKeyRotation(t *testing.T) {
	ctx, old, fresh := context.Background(), newTestSigner(), newTestSigner()
	a, _, errA := newIssuer(old, time.Now).Mint(ctx, "u", "f", 1)
	b, _, errB := newIssuer(fresh, time.Now).Mint(ctx, "u", "f", 1)
	if errA != nil || errB != nil {
		t.Fatal(errA, errB)
	}
	both := newVerifier(time.Now, fresh.PublicKey(), old.PublicKey())
	for _, token := range []string{a, b} {
		if _, err := both.Verify(token); err != nil {
			t.Fatal(err)
		}
	}
	only := newVerifier(time.Now, fresh.PublicKey())
	_, err := only.Verify(a)
	checkErr(t, err, auth.ErrBadToken, a)
	if _, err := only.Verify(b); err != nil {
		t.Fatal(err)
	}
}

func TestMintFailures(t *testing.T) {
	for _, c := range []struct {
		name, user, family string
		gen                int64
		err                error
		sig                []byte
	}{
		{name: "no user", family: "f", gen: 1},
		{name: "no family", user: "u", gen: 1},
		{name: "generation zero", user: "u", family: "f"},
		{name: "generation too big", user: "u", family: "f", gen: auth.MaxGeneration + 1},
		{name: "signer error", user: "u", family: "f", gen: 1, err: errors.New("signer said no " + randomHex())},
		{name: "short signature", user: "u", family: "f", gen: 1, sig: make([]byte, 63)},
		{name: "long signature", user: "u", family: "f", gen: 1, sig: make([]byte, 70)},
	} {
		t.Run(c.name, func(t *testing.T) {
			s := newTestSigner()
			s.err, s.sig = c.err, c.sig
			token, lifetime, err := newIssuer(s, time.Now).Mint(context.Background(), c.user, c.family, c.gen)
			checkErr(t, err, auth.ErrUnavailable)
			if token != "" || lifetime != 0 {
				t.Fatal("token returned with an error")
			}
			if c.err != nil && strings.Contains(err.Error(), "said no") {
				t.Fatal(err)
			}
		})
	}
}

type badSigner struct {
	*testSigner
	kid string
	pub *ecdsa.PublicKey
}

func (s badSigner) KeyID() string               { return s.kid }
func (s badSigner) PublicKey() *ecdsa.PublicKey { return s.pub }

func TestConstructorsRefuse(t *testing.T) {
	s, clock := newTestSigner(), time.Now
	p384 := &must(ecdsa.GenerateKey(elliptic.P384(), rand.Reader)).PublicKey
	keys := keysOf(newSpyMAC())
	nonces := newNonces(keys, clock)
	issuer := newIssuer(s, clock)
	google := newGoogle(newKeyServer(), clock)
	store := &fakeStore{}
	same := newSpyMAC()
	for name, build := range map[string]func() (any, error){
		"google no client id": func() (any, error) { return auth.NewGoogleVerifier("", newKeyServer(), clock) },
		"google no transport": func() (any, error) { return auth.NewGoogleVerifier(testClient, nil, clock) },
		"google no clock":     func() (any, error) { return auth.NewGoogleVerifier(testClient, newKeyServer(), nil) },
		"nonces no keys":      func() (any, error) { return auth.NewNonces(nil, clock, nil) },
		"nonces no clock":     func() (any, error) { return auth.NewNonces(keys, nil, nil) },
		"MAC keys nil":        func() (any, error) { return auth.NewMACKeys(nil) },
		"MAC keys nil older":  func() (any, error) { return auth.NewMACKeys(same, nil) },
		"MAC keys duplicate":  func() (any, error) { return auth.NewMACKeys(same, same) },
		"MAC key id empty":    func() (any, error) { return auth.NewMACKeys(namedMAC("")) },
		"MAC key id dot":      func() (any, error) { return auth.NewMACKeys(namedMAC("a.b")) },
		"MAC key id pipe":     func() (any, error) { return auth.NewMACKeys(namedMAC("a|b")) },
		"MAC key id long":     func() (any, error) { return auth.NewMACKeys(namedMAC(strings.Repeat("k", 65))) },
		"issuer no signer":    func() (any, error) { return auth.NewAccessTokenIssuer(nil, "i", "a", clock) },
		"issuer no issuer":    func() (any, error) { return auth.NewAccessTokenIssuer(s, "", "a", clock) },
		"issuer no audience":  func() (any, error) { return auth.NewAccessTokenIssuer(s, "i", "", clock) },
		"issuer no clock":     func() (any, error) { return auth.NewAccessTokenIssuer(s, "i", "a", nil) },
		"issuer foreign kid": func() (any, error) {
			return auth.NewAccessTokenIssuer(badSigner{s, "arn-like-name", s.PublicKey()}, "i", "a", clock)
		},
		"issuer P-384":         func() (any, error) { return auth.NewAccessTokenIssuer(badSigner{s, "", p384}, "i", "a", clock) },
		"verifier no issuer":   func() (any, error) { return auth.NewAccessTokenVerifier("", "a", clock, s.PublicKey()) },
		"verifier no audience": func() (any, error) { return auth.NewAccessTokenVerifier("i", "", clock, s.PublicKey()) },
		"verifier no clock":    func() (any, error) { return auth.NewAccessTokenVerifier("i", "a", nil, s.PublicKey()) },
		"verifier no keys":     func() (any, error) { return auth.NewAccessTokenVerifier("i", "a", clock) },
		"verifier nil key":     func() (any, error) { return auth.NewAccessTokenVerifier("i", "a", clock, nil) },
		"verifier P-384":       func() (any, error) { return auth.NewAccessTokenVerifier("i", "a", clock, p384) },
		"sign-in no google": func() (any, error) {
			return auth.NewSignInService(nil, nonces, issuer, keys, newSpyMAC(), store, clock, nil)
		},
		"sign-in no nonces": func() (any, error) {
			return auth.NewSignInService(google, nil, issuer, keys, newSpyMAC(), store, clock, nil)
		},
		"sign-in no issuer": func() (any, error) {
			return auth.NewSignInService(google, nonces, nil, keys, newSpyMAC(), store, clock, nil)
		},
		"sign-in no MAC keys": func() (any, error) {
			return auth.NewSignInService(google, nonces, issuer, nil, newSpyMAC(), store, clock, nil)
		},
		"sign-in no account key": func() (any, error) {
			return auth.NewSignInService(google, nonces, issuer, keys, nil, store, clock, nil)
		},
		"sign-in no store": func() (any, error) {
			return auth.NewSignInService(google, nonces, issuer, keys, newSpyMAC(), nil, clock, nil)
		},
		"sign-in no clock": func() (any, error) {
			return auth.NewSignInService(google, nonces, issuer, keys, newSpyMAC(), store, nil, nil)
		},
	} {
		t.Run(name, func(t *testing.T) {
			got, err := build()
			if err == nil || !reflect.ValueOf(got).IsNil() {
				t.Fatalf("accepted: %v %v", got, err)
			}
		})
	}
	if _, err := auth.EncodeRefreshToken(context.Background(), nil, "u", "f", 1); err == nil {
		t.Fatal("encoded without keys")
	}
	if _, err := auth.VerifyRefreshToken(context.Background(), nil, "x"); err == nil {
		t.Fatal("verified without keys")
	}
}

type namedMAC string

func (m namedMAC) KeyID() string                               { return string(m) }
func (m namedMAC) MAC(context.Context, []byte) ([]byte, error) { return make([]byte, 32), nil }
