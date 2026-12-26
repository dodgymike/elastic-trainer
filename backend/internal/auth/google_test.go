package auth_test

import (
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"errors"
	"math/big"
	"net/http"
	"strings"
	"testing"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/auth"
)

func newGoogle(ks http.RoundTripper, clock func() time.Time) *auth.GoogleVerifier {
	return must(auth.NewGoogleVerifier(testClient, ks, clock))
}

// oddModulus is a made-up odd RSA modulus of exactly the given number of bits.
func oddModulus(bits int) []byte {
	return new(big.Int).Sub(new(big.Int).Lsh(big.NewInt(1), uint(bits)), big.NewInt(1)).Bytes()
}

func TestGoogleAccepts(t *testing.T) {
	for _, iss := range []string{"accounts.google.com", "https://accounts.google.com"} {
		t.Run(iss, func(t *testing.T) {
			claims := idClaims(now(), "subject-1", "nonce-1")
			claims["iss"] = iss
			ks := newKeyServer()
			sub, nonce, err := newGoogle(ks, time.Now).Verify(context.Background(), signID(idHeader(), claims))
			if err != nil || sub != "subject-1" || nonce != "nonce-1" {
				t.Fatalf("got %q %q %v", sub, nonce, err)
			}
			if ks.fetches() != 1 || !strings.HasSuffix(ks.urls[0], "/oauth2/v3/certs") {
				t.Fatalf("fetched %v", ks.urls)
			}
		})
	}
	t.Run("longest subject", func(t *testing.T) {
		sub := strings.Repeat("7", 255)
		got, _, err := newGoogle(newKeyServer(), time.Now).Verify(context.Background(), signID(idHeader(), idClaims(now(), sub, "n")))
		if err != nil || got != sub {
			t.Fatalf("got %d bytes, %v", len(got), err)
		}
	})
	t.Run("RSA key beside one of the largest size", func(t *testing.T) {
		var set map[string][]map[string]string
		if err := json.Unmarshal(rsaJWKS(), &set); err != nil {
			t.Fatal(err)
		}
		large := map[string]string{"kid": "rsa-large", "kty": "RSA", "n": b64(oddModulus(8192)), "e": "AQAB"}
		ks := newKeyServer()
		ks.body = must(json.Marshal(map[string]any{"keys": append([]map[string]string{large}, set["keys"]...)}))
		_, _, err := newGoogle(ks, time.Now).Verify(context.Background(), signID(idHeader(), idClaims(now(), "subject-1", "nonce-1")))
		if err != nil {
			t.Fatal(err)
		}
	})
	t.Run("RSA key beside one with the largest exponent", func(t *testing.T) {
		var set map[string][]map[string]string
		if err := json.Unmarshal(rsaJWKS(), &set); err != nil {
			t.Fatal(err)
		}
		e := b64(big.NewInt(1<<31 - 1).Bytes())
		extra := map[string]string{"kid": "rsa-large-e", "kty": "RSA", "n": b64(oddModulus(2048)), "e": e}
		ks := newKeyServer()
		ks.body = must(json.Marshal(map[string]any{"keys": append([]map[string]string{extra}, set["keys"]...)}))
		_, _, err := newGoogle(ks, time.Now).Verify(context.Background(), signID(idHeader(), idClaims(now(), "subject-1", "nonce-1")))
		if err != nil {
			t.Fatal(err)
		}
	})
	t.Run("RSA key beside an EC key", func(t *testing.T) {
		var rsaSet, ecSet map[string][]map[string]string
		if err := errors.Join(json.Unmarshal(rsaJWKS(), &rsaSet), json.Unmarshal(iapJWKS(), &ecSet)); err != nil {
			t.Fatal(err)
		}
		ks := newKeyServer()
		ks.body = must(json.Marshal(map[string]any{"keys": append(ecSet["keys"], rsaSet["keys"]...)}))
		_, _, err := newGoogle(ks, time.Now).Verify(context.Background(), signID(idHeader(), idClaims(now(), "subject-1", "nonce-1")))
		if err != nil {
			t.Fatal(err)
		}
	})
}

func TestGoogleRejects(t *testing.T) {
	sub, nonce := "sub-"+randomHex(), "nonce-"+randomHex()
	type tc struct {
		name  string
		token func() string
	}
	claim := func(name, key string, value any) tc {
		return tc{name, func() string {
			c := idClaims(now(), sub, nonce)
			if value == nil {
				delete(c, key)
			} else {
				c[key] = value
			}
			return signID(idHeader(), c)
		}}
	}
	// alg variants carry a good RSA signature, so only the header is wrong.
	alg := func(value any) tc {
		return tc{"alg " + string(must(json.Marshal(value))), func() string {
			h := idHeader()
			h["alg"] = value
			return signID(h, idClaims(now(), sub, nonce))
		}}
	}
	good := func() []string { return strings.Split(signID(idHeader(), idClaims(now(), sub, nonce)), ".") }
	cases := []tc{
		claim("wrong aud", "aud", "someone-else"),
		claim("aud array", "aud", []string{testClient}),
		claim("aud missing", "aud", nil),
		claim("aud empty", "aud", ""),
		claim("wrong iss", "iss", "https://issuer.example.com"),
		claim("iss with slash", "iss", "https://accounts.google.com/"),
		claim("iss missing", "iss", nil),
		claim("expired by real clock", "exp", now().Add(-time.Minute).Unix()),
		claim("exp missing", "exp", nil),
		claim("sub missing", "sub", nil),
		claim("sub empty", "sub", ""),
		claim("sub number", "sub", 7),
		claim("sub too long", "sub", strings.Repeat("7", 256)),
		claim("sub with space", "sub", "a b"),
		claim("sub not ASCII", "sub", "sub-é"),
		claim("nonce missing", "nonce", nil),
		claim("nonce empty", "nonce", ""),
		claim("nonce number", "nonce", 12),
		claim("nonce array", "nonce", []string{nonce}),
		alg("none"), alg("None"), alg("HS256"), alg("rs256"), alg("RS384"), alg(""), alg(nil), alg(256),
		{"alg none unsigned", func() string {
			return jsonSegment(map[string]any{"alg": "none"}) + "." + good()[1] + "."
		}},
		{"alg HS256 keyed with the public key", func() string {
			signed := jsonSegment(map[string]any{"alg": "HS256", "kid": "rsa-test"}) + "." + good()[1]
			h := hmac.New(sha256.New, rsaKeys()[0].N.Bytes())
			h.Write([]byte(signed))
			return signed + "." + b64(h.Sum(nil))
		}},
		{"bad signature", func() string { p := good(); return with(p, 2, otherChar(p[2])) }},
		{"signed by another key", func() string {
			p := good()
			return with(p, 2, b64(rs256(rsaKeys()[1], p[0]+"."+p[1])))
		}},
		{"tampered payload", func() string {
			p := good()
			c := idClaims(now(), "another-subject", nonce)
			return with(p, 1, jsonSegment(c))
		}},
		{"unknown key id", func() string {
			h := idHeader()
			h["kid"] = "nobody"
			return signID(h, idClaims(now(), sub, nonce))
		}},
		{"empty", func() string { return "" }},
		{"one segment", func() string { return good()[0] }},
		{"two segments", func() string { p := good(); return p[0] + "." + p[1] }},
		{"four segments", func() string { return strings.Join(good(), ".") + ".extra" }},
		{"header not base64", func() string { return with(good(), 0, "!!!!") }},
		{"header padded", func() string { p := good(); return with(p, 0, p[0]+"=") }},
		{"header not JSON", func() string { return with(good(), 0, b64([]byte("junk"))) }},
		{"payload not base64", func() string { return with(good(), 1, "!!!!") }},
		{"payload not JSON", func() string {
			signed := good()[0] + "." + b64([]byte("junk"))
			return signed + "." + b64(rs256(rsaKeys()[0], signed))
		}},
		{"signature not base64", func() string { return with(good(), 2, "!!!!") }},
		{"signature empty", func() string { return with(good(), 2, "") }},
	}
	v := newGoogle(newKeyServer(), time.Now)
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			token := c.token()
			gotSub, gotNonce, err := v.Verify(context.Background(), token)
			checkErr(t, err, auth.ErrBadToken, token, sub, nonce)
			if gotSub != "" || gotNonce != "" {
				t.Fatalf("returned %q %q with an error", gotSub, gotNonce)
			}
		})
	}
}

// The library checks only the real time and allows exp == now; ours must use the injected clock.
func TestGoogleExpiryByInjectedClock(t *testing.T) {
	start := now()
	token := signID(idHeader(), idClaims(start, "subject-1", "nonce-1"))
	exp := start.Add(time.Hour)
	for _, c := range []struct {
		name  string
		clock time.Time
		ok    bool
	}{
		{"one second before", exp.Add(-time.Second), true},
		{"at exp", exp, false},
		{"an hour after", exp.Add(time.Hour), false},
	} {
		t.Run(c.name, func(t *testing.T) {
			_, _, err := newGoogle(newKeyServer(), at(c.clock)).Verify(context.Background(), token)
			if c.ok && err != nil {
				t.Fatal(err)
			} else if !c.ok {
				checkErr(t, err, auth.ErrBadToken, token)
			}
		})
	}
	t.Run("library clock still applies", func(t *testing.T) {
		c := idClaims(start, "subject-1", "nonce-1")
		c["exp"] = start.Add(-time.Hour).Unix()
		old := signID(idHeader(), c)
		_, _, err := newGoogle(newKeyServer(), at(start.Add(-2*time.Hour))).Verify(context.Background(), old)
		checkErr(t, err, auth.ErrBadToken, old)
	})
}

// An ES256 token signed by a key in the IAP set would satisfy the library.
func TestGoogleES256FetchesNothing(t *testing.T) {
	for name, header := range map[string]string{
		"plain":           `{"alg":"ES256","kid":"ec-test"}`,
		"last alg wins":   `{"alg":"RS256","alg":"ES256","kid":"ec-test"}`,
		"case-folded alg": `{"alg":"RS256","ALG":"ES256","kid":"ec-test"}`,
	} {
		t.Run(name, func(t *testing.T) {
			signed := b64([]byte(header)) + "." + jsonSegment(idClaims(now(), "subject-1", "nonce-1"))
			token := signed + "." + b64(es256(iapKey(), signed))
			ks := newKeyServer()
			_, _, err := newGoogle(ks, time.Now).Verify(context.Background(), token)
			checkErr(t, err, auth.ErrBadToken, token)
			if ks.fetches() != 0 {
				t.Fatalf("keys fetched: %v", ks.urls)
			}
		})
	}
}

func TestGoogleLengthCap(t *testing.T) {
	const limit = 16 << 10
	sized := func(pad int) string {
		c := idClaims(now(), "subject-1", "nonce-1")
		c["pad"] = strings.Repeat("x", pad)
		return signID(idHeader(), c)
	}
	pad := (limit - len(sized(0))) * 3 / 4
	under, over := sized(pad-4), sized(pad+8)
	if len(under) > limit || len(over) <= limit {
		t.Fatalf("bad sizes %d %d", len(under), len(over))
	}
	ks := newKeyServer()
	_, _, err := newGoogle(ks, time.Now).Verify(context.Background(), over)
	checkErr(t, err, auth.ErrBadToken, over)
	if ks.fetches() != 0 {
		t.Fatal("keys fetched for an oversize token")
	}
	if _, _, err := newGoogle(ks, time.Now).Verify(context.Background(), under); err != nil {
		t.Fatal(err)
	}
}

func TestGoogleCouldNotCheck(t *testing.T) {
	token := signID(idHeader(), idClaims(now(), "sub-"+randomHex(), "nonce-"+randomHex()))
	cancelled, cancel := context.WithCancel(context.Background())
	cancel()
	// Replies holding an unusable key ask to be cached, so that recovery shows they were not.
	cacheable := func(body string) func(*keyServer) {
		return func(s *keyServer) {
			s.body = []byte(body)
			s.header.Set("Cache-Control", "public, max-age=3600")
		}
	}
	n, e := b64(rsaKeys()[0].N.Bytes()), b64(big.NewInt(int64(rsaKeys()[0].E)).Bytes())
	key := func(n, e string) string { return `{"kid":"rsa-test","kty":"RSA","n":"` + n + `","e":"` + e + `"}` }
	keySet := func(keys ...string) func(*keyServer) {
		return cacheable(`{"keys":[` + strings.Join(keys, ",") + `]}`)
	}
	evenN := rsaKeys()[0].N.Bytes()
	evenN[len(evenN)-1] &^= 1
	// besideGood puts an entry with the token's kid next to a valid RSA key with another kid.
	besideGood := func(entry string) func(*keyServer) {
		return keySet(`{"kid":"rsa-other","kty":"RSA","n":"`+n+`","e":"`+e+`"}`, entry)
	}
	ec := func(n []byte) string { return `{"kid":"rsa-test","kty":"EC","n":"` + b64(n) + `","e":"` + e + `"}` }
	for _, c := range []struct {
		name  string
		ctx   context.Context
		setup func(*keyServer)
	}{
		{"transport error", context.Background(), func(s *keyServer) { s.err = errors.New("dial failed") }},
		{"status 500", context.Background(), func(s *keyServer) { s.status = 500 }},
		{"status 404", context.Background(), func(s *keyServer) { s.status = 404 }},
		{"status 204", context.Background(), func(s *keyServer) { s.status = 204 }},
		{"redirect", context.Background(), func(s *keyServer) {
			s.status = http.StatusFound
			s.header.Set("Location", "https://other.example.com/certs")
		}},
		{"junk JSON", context.Background(), func(s *keyServer) { s.body = []byte("<html>") }},
		{"truncated JSON", context.Background(), func(s *keyServer) { s.body = rsaJWKS()[:40] }},
		{"wrong types", context.Background(), func(s *keyServer) { s.body = []byte(`{"keys":[{"kid":5}]}`) }},
		{"empty key list", context.Background(), func(s *keyServer) { s.body = []byte(`{"keys":[]}`) }},
		{"no key list", context.Background(), func(s *keyServer) { s.body = []byte(`{}`) }},
		{"oversize body", context.Background(), cacheable(string(rsaJWKS()) + strings.Repeat(" ", 64<<10))},
		{"cancelled context", cancelled, func(*keyServer) {}},
		{"empty key", context.Background(), keySet(`{}`)},
		{"good key and empty key", context.Background(), keySet(key(n, e), `{}`)},
		{"no RSA key", context.Background(), keySet(`{"kid":"ec-test","kty":"EC"}`)},
		{"no kid", context.Background(), keySet(`{"kty":"RSA","n":"` + n + `","e":"` + e + `"}`)},
		{"undecodable n", context.Background(), keySet(key("!!!!", e))},
		{"no n", context.Background(), keySet(`{"kid":"rsa-test","kty":"RSA","e":"` + e + `"}`)},
		{"tiny n", context.Background(), keySet(key(b64([]byte{1, 0, 1}), e))},
		{"undecodable e", context.Background(), keySet(key(n, "!!!!"))},
		{"no e", context.Background(), keySet(key(n, ""))},
		{"e of one", context.Background(), keySet(key(n, b64([]byte{1})))},
		{"even e", context.Background(), keySet(key(n, b64([]byte{1, 0, 0})))},
		{"e too large", context.Background(), keySet(key(n, b64([]byte{0x80, 0, 0, 1})))},
		{"even n", context.Background(), keySet(key(b64(evenN), e))},
		{"n of 2047 bits", context.Background(), keySet(key(b64(oddModulus(2047)), e))},
		{"n over 8192 bits", context.Background(), keySet(key(b64(oddModulus(8193)), e))},
		{"EC entry first with the RSA kid", context.Background(), keySet(`{"kid":"rsa-test","kty":"EC"}`, key(n, e))},
		{"EC entry with an even n", context.Background(), besideGood(ec(evenN))},
		{"EC entry with n over 8192 bits", context.Background(), besideGood(ec(oddModulus(8193)))},
		{"lower-case rsa entry without n", context.Background(), besideGood(`{"kid":"rsa-test","kty":"rsa","e":"` + e + `"}`)},
		{"e with trailing junk", context.Background(), keySet(key(n, e+"!"))},
		// 3072 bits encode to whole base64 groups, so the text before the junk decodes to a usable modulus.
		{"n with trailing junk", context.Background(), keySet(key(b64(oddModulus(3072))+"!", e))},
	} {
		t.Run(c.name, func(t *testing.T) {
			ks := newKeyServer()
			c.setup(ks)
			v := newGoogle(ks, time.Now)
			sub, nonce, err := v.Verify(c.ctx, token)
			checkErr(t, err, auth.ErrUnavailable, token)
			if sub != "" || nonce != "" || ks.fetches() != 1 {
				t.Fatalf("returned %q %q after %d fetches", sub, nonce, ks.fetches())
			}
			// The failure is not cached.
			ks.mu.Lock()
			ks.status, ks.body, ks.err, ks.header = 200, nil, nil, http.Header{}
			ks.mu.Unlock()
			if _, _, err := v.Verify(context.Background(), token); err != nil {
				t.Fatalf("after recovery: %v", err)
			}
		})
	}
}

func TestGoogleKeyFetchHasDeadline(t *testing.T) {
	ks := newKeyServer()
	token := signID(idHeader(), idClaims(now(), "subject-1", "nonce-1"))
	if _, _, err := newGoogle(ks, time.Now).Verify(context.Background(), token); err != nil {
		t.Fatal(err)
	}
	if len(ks.deadline) != 1 || ks.deadline[0] > 5*time.Second {
		t.Fatalf("key fetch deadline %v", ks.deadline)
	}
}

func TestGoogleKeyCache(t *testing.T) {
	for _, c := range []struct {
		name, cacheControl, age string
		fetches                 int
	}{
		{"max-age", "public, max-age=3600, must-revalidate", "", 1},
		{"max-age used up", "max-age=60", "120", 3},
	} {
		t.Run(c.name, func(t *testing.T) {
			ks := newKeyServer()
			ks.header.Set("Cache-Control", c.cacheControl)
			if c.age != "" {
				ks.header.Set("Age", c.age)
			}
			v := newGoogle(ks, time.Now)
			for range 3 {
				token := signID(idHeader(), idClaims(now(), "subject-1", "nonce-1"))
				if _, _, err := v.Verify(context.Background(), token); err != nil {
					t.Fatal(err)
				}
			}
			if ks.fetches() != c.fetches {
				t.Fatalf("%d fetches, want %d", ks.fetches(), c.fetches)
			}
		})
	}
}

// Re-encoding the signature leaves the same bytes; the token text is still a mutated one.
func TestGoogleRejectsReencodedSignature(t *testing.T) {
	p := strings.Split(signID(idHeader(), idClaims(now(), "subject-1", "nonce-1")), ".")
	for name, sig := range map[string]string{
		"unused bits set": reencoded(p[2]),
		"newline inside":  p[2][:10] + "\n" + p[2][10:],
	} {
		t.Run(name, func(t *testing.T) {
			if sig == p[2] || string(must(base64.RawURLEncoding.DecodeString(sig))) != string(must(base64.RawURLEncoding.DecodeString(p[2]))) {
				t.Fatal("bad fixture")
			}
			token := with(p, 2, sig)
			_, _, err := newGoogle(newKeyServer(), time.Now).Verify(context.Background(), token)
			checkErr(t, err, auth.ErrBadToken, token)
		})
	}
}
