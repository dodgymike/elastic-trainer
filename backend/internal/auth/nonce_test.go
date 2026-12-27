package auth_test

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"strconv"
	"strings"
	"testing"
	"testing/iotest"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/auth"
)

func newNonces(keys *auth.MACKeys, clock func() time.Time) *auth.Nonces {
	return must(auth.NewNonces(keys, clock, nil))
}

func TestNonceRoundTripAndMACInput(t *testing.T) {
	ctx, start, key := context.Background(), now(), newSpyMAC()
	random := make([]byte, 32)
	for i := range random {
		random[i] = byte(i + 200)
	}
	n := must(auth.NewNonces(keysOf(key), at(start), bytes.NewReader(random)))
	nonce, lifetime, err := n.Issue(ctx)
	if err != nil || lifetime != 10*time.Minute {
		t.Fatal(lifetime, err)
	}
	expiry := strconv.FormatInt(start.Add(10*time.Minute).Unix(), 10)
	input := "et-nonce-v1|" + b64(random) + "|" + expiry
	want := "v1." + key.KeyID() + "." + b64(random) + "." + expiry + "." + key.tag(input)
	if nonce != want || len(key.calls) != 1 || key.calls[0] != input {
		t.Fatalf("nonce %q, MAC inputs %q", nonce, key.calls)
	}
	if mac := must(base64.RawURLEncoding.DecodeString(strings.Split(nonce, ".")[4])); len(mac) != 32 {
		t.Fatalf("tag is %d bytes", len(mac))
	}
	hash, exp, err := n.Verify(ctx, nonce)
	sum := sha256.Sum256(random)
	if err != nil || hash != hex.EncodeToString(sum[:]) || !exp.Equal(start.Add(10*time.Minute)) || key.calls[1] != input {
		t.Fatal(hash, exp, err)
	}
}

func TestNoncesAreRandom(t *testing.T) {
	n := newNonces(keysOf(newSpyMAC()), time.Now)
	a, _, errA := n.Issue(context.Background())
	b, _, errB := n.Issue(context.Background())
	if errA != nil || errB != nil || strings.Split(a, ".")[2] == strings.Split(b, ".")[2] {
		t.Fatal(a, b, errA, errB)
	}
}

func TestNonceExpiryBoundaries(t *testing.T) {
	start, key := now(), newSpyMAC()
	nonce, _, err := newNonces(keysOf(key), at(start)).Issue(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	for _, c := range []struct {
		name string
		age  time.Duration
		ok   bool
	}{
		{"just issued", 0, true},
		{"last second", 10*time.Minute - time.Second, true},
		{"at expiry", 10 * time.Minute, false},
		{"long after", 24 * time.Hour, false},
		{"expiry too far ahead", -time.Second, false},
	} {
		t.Run(c.name, func(t *testing.T) {
			before := len(key.calls)
			_, _, err := newNonces(keysOf(key), at(start.Add(c.age))).Verify(context.Background(), nonce)
			if c.ok {
				if err != nil {
					t.Fatal(err)
				}
				return
			}
			checkErr(t, err, auth.ErrBadToken, nonce)
			if len(key.calls) != before {
				t.Fatal("MAC called")
			}
		})
	}
}

// Malformed input is refused before the MAC call even when its MAC is right.
func TestNonceMalformedMakesNoMACCall(t *testing.T) {
	start, key := now(), newSpyMAC()
	n := newNonces(keysOf(key), at(start))
	nonce, _, err := n.Issue(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	p := strings.Split(nonce, ".")
	signed := func(random, expiry string) string {
		return "v1." + key.KeyID() + "." + random + "." + expiry + "." + key.tag("et-nonce-v1|"+random+"|"+expiry)
	}
	cases := map[string]string{
		"empty":                  "",
		"oversize":               nonce + strings.Repeat("A", 300),
		"four segments":          strings.Join(p[:4], "."),
		"extra segment":          nonce + ".x",
		"trailing dot":           nonce + ".",
		"version":                with(p, 0, "v2"),
		"unknown key id":         with(p, 1, "nobody"),
		"empty key id":           with(p, 1, ""),
		"random non-canonical":   signed(reencoded(p[2]), p[3]),
		"random padded":          signed(p[2]+"=", p[3]),
		"random with newline":    signed(p[2][:4]+"\n"+p[2][4:], p[3]),
		"random with return":     signed(p[2]+"\r", p[3]),
		"random short":           signed(b64(make([]byte, 31)), p[3]),
		"random long":            signed(b64(make([]byte, 33)), p[3]),
		"random with pipe":       signed(p[2][:4]+"|"+p[2][5:], p[3]),
		"expiry plus sign":       signed(p[2], "+"+p[3]),
		"expiry leading zero":    signed(p[2], "0"+p[3]),
		"expiry space":           signed(p[2], p[3]+" "),
		"expiry empty":           signed(p[2], ""),
		"expiry hex":             signed(p[2], "0x10"),
		"expiry negative":        signed(p[2], "-"+p[3]),
		"expiry overflow":        signed(p[2], "99999999999999999999"),
		"expired, well signed":   signed(p[2], strconv.FormatInt(start.Unix(), 10)),
		"far ahead, well signed": signed(p[2], strconv.FormatInt(start.Add(10*time.Minute).Unix()+1, 10)),
		"MAC non-canonical":      with(p, 4, reencoded(p[4])),
		"MAC padded":             with(p, 4, p[4]+"="),
		"MAC with newline":       with(p, 4, p[4]+"\n"),
		"MAC truncated to 16":    with(p, 4, b64(make([]byte, 16))),
		"MAC 33 bytes":           with(p, 4, b64(make([]byte, 33))),
	}
	for name, bad := range cases {
		t.Run(name, func(t *testing.T) {
			before := len(key.calls)
			hash, exp, err := n.Verify(context.Background(), bad)
			checkErr(t, err, auth.ErrBadToken, bad, nonce)
			if name == "oversize" && !strings.Contains(err.Error(), "nonce too long") {
				t.Fatalf("got %v, want the length refusal", err)
			}
			if hash != "" || !exp.IsZero() || len(key.calls) != before {
				t.Fatalf("hash %q, %d MAC calls", hash, len(key.calls)-before)
			}
		})
	}
}

func TestNonceTamperedFields(t *testing.T) {
	start, current, older := now(), newSpyMAC(), newSpyMAC()
	n := newNonces(keysOf(current, older), at(start))
	nonce, _, err := n.Issue(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	p := strings.Split(nonce, ".")
	expiry := must(strconv.ParseInt(p[3], 10, 64))
	for name, bad := range map[string]string{
		"key id swapped to another known key": with(p, 1, older.KeyID()),
		"random":                              with(p, 2, otherChar(p[2])),
		"expiry":                              with(p, 3, strconv.FormatInt(expiry-1, 10)),
		"MAC":                                 with(p, 4, otherChar(p[4])),
	} {
		t.Run(name, func(t *testing.T) {
			hash, _, err := n.Verify(context.Background(), bad)
			checkErr(t, err, auth.ErrBadToken, bad, nonce)
			if hash != "" {
				t.Fatal("hash returned")
			}
		})
	}
}

func TestNonceKeyRotation(t *testing.T) {
	ctx, old, fresh := context.Background(), newSpyMAC(), newSpyMAC()
	nonce, _, err := newNonces(keysOf(old), time.Now).Issue(ctx)
	if err != nil {
		t.Fatal(err)
	}
	rotated := newNonces(keysOf(fresh, old), time.Now)
	if _, _, err := rotated.Verify(ctx, nonce); err != nil {
		t.Fatal(err)
	}
	next, _, err := rotated.Issue(ctx)
	if err != nil || strings.Split(next, ".")[1] != fresh.KeyID() {
		t.Fatal(next, err)
	}
	_, _, err = newNonces(keysOf(fresh), time.Now).Verify(ctx, nonce)
	checkErr(t, err, auth.ErrBadToken, nonce)
}

func TestNonceCouldNotCheck(t *testing.T) {
	ctx, key := context.Background(), newSpyMAC()
	n := newNonces(keysOf(key), time.Now)
	nonce, _, err := n.Issue(ctx)
	if err != nil {
		t.Fatal(err)
	}
	for name, breakKey := range map[string]func(){
		"MAC error": func() { key.err, key.short = errors.New("failed on "+nonce), false },
		"short MAC": func() { key.err, key.short = nil, true },
	} {
		t.Run(name, func(t *testing.T) {
			breakKey()
			hash, _, err := n.Verify(ctx, nonce)
			checkErr(t, err, auth.ErrUnavailable, nonce)
			issued, lifetime, err := n.Issue(ctx)
			checkErr(t, err, auth.ErrUnavailable, nonce)
			if hash != "" || issued != "" || lifetime != 0 {
				t.Fatal("result returned with an error")
			}
		})
	}
	t.Run("randomness failure", func(t *testing.T) {
		key := newSpyMAC()
		for _, r := range []*auth.Nonces{
			must(auth.NewNonces(keysOf(key), time.Now, iotest.ErrReader(errors.New("no entropy")))),
			must(auth.NewNonces(keysOf(key), time.Now, bytes.NewReader(make([]byte, 31)))),
		} {
			issued, _, err := r.Issue(ctx)
			checkErr(t, err, auth.ErrUnavailable)
			if issued != "" || len(key.calls) != 0 {
				t.Fatal("issued without randomness")
			}
		}
	})
}
