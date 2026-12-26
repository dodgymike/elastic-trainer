package auth_test

import (
	"context"
	"encoding/base64"
	"errors"
	"strconv"
	"strings"
	"testing"

	"github.com/dodgymike/elastic-trainer/backend/internal/auth"
)

func TestRefreshRoundTripAndMACInput(t *testing.T) {
	ctx, key := context.Background(), newSpyMAC()
	long := strings.Repeat("i", 64)
	for _, c := range []struct {
		name, user, family string
		gen                int64
	}{
		{"first", "user-1", "family_1", 1},
		{"largest", long, long, auth.MaxGeneration},
	} {
		t.Run(c.name, func(t *testing.T) {
			key.calls = nil
			token, err := auth.EncodeRefreshToken(ctx, keysOf(key), c.user, c.family, c.gen)
			if err != nil {
				t.Fatal(err)
			}
			gen := strconv.FormatInt(c.gen, 10)
			input := "et-refresh-v1|" + key.KeyID() + "|" + c.user + "|" + c.family + "|" + gen
			want := strings.Join([]string{"v1", key.KeyID(), c.user, c.family, gen, key.tag(input)}, ".")
			if token != want || len(key.calls) != 1 || key.calls[0] != input {
				t.Fatalf("token %q, MAC inputs %q", token, key.calls)
			}
			if mac := must(base64.RawURLEncoding.DecodeString(strings.Split(token, ".")[5])); len(mac) != 32 {
				t.Fatalf("tag is %d bytes", len(mac))
			}
			got, err := auth.VerifyRefreshToken(ctx, keysOf(key), token)
			if err != nil || got != (auth.RefreshClaims{UserID: c.user, FamilyID: c.family, Generation: c.gen}) {
				t.Fatal(got, err)
			}
		})
	}
}

func TestRefreshTampered(t *testing.T) {
	ctx, current, older := context.Background(), newSpyMAC(), newSpyMAC()
	keys := keysOf(current, older)
	token := must(auth.EncodeRefreshToken(ctx, keys, "user-0001", "family-0001", 5))
	p := strings.Split(token, ".")
	for name, bad := range map[string]string{
		"key id":     with(p, 1, older.KeyID()),
		"user":       with(p, 2, "user-0002"),
		"family":     with(p, 3, "family-0002"),
		"generation": with(p, 4, "6"),
		"MAC":        with(p, 5, otherChar(p[5])),
		"swapped":    strings.Join([]string{p[0], p[1], p[3], p[2], p[4], p[5]}, "."),
	} {
		t.Run(name, func(t *testing.T) {
			got, err := auth.VerifyRefreshToken(ctx, keys, bad)
			checkErr(t, err, auth.ErrBadToken, bad, token)
			if got != (auth.RefreshClaims{}) {
				t.Fatal(got)
			}
		})
	}
}

func TestRefreshMalformedMakesNoMACCall(t *testing.T) {
	ctx, key := context.Background(), newSpyMAC()
	keys := keysOf(key)
	token := must(auth.EncodeRefreshToken(ctx, keys, "user-0001", "family-0001", 5))
	p := strings.Split(token, ".")
	signed := func(user, family, gen string) string {
		return strings.Join([]string{"v1", key.KeyID(), user, family, gen,
			key.tag("et-refresh-v1|" + key.KeyID() + "|" + user + "|" + family + "|" + gen)}, ".")
	}
	long := strings.Repeat("i", 65)
	cases := map[string]string{
		"empty":                   "",
		"oversize":                token + strings.Repeat("A", 300),
		"five segments":           strings.Join(p[:5], "."),
		"seven segments":          token + ".x",
		"version":                 with(p, 0, "v2"),
		"unknown key":             with(p, 1, "nobody"),
		"generation zero":         signed("u", "f", "0"),
		"generation negative":     signed("u", "f", "-1"),
		"generation zero led":     signed("u", "f", "05"),
		"generation plus":         signed("u", "f", "+5"),
		"generation too big":      signed("u", "f", strconv.Itoa(auth.MaxGeneration+1)),
		"generation overflow":     signed("u", "f", "99999999999999999999"),
		"generation empty":        signed("u", "f", ""),
		"generation not a number": signed("u", "f", "1e3"),
		"user empty":              signed("", "f", "1"),
		"family empty":            signed("u", "", "1"),
		"user with pipe":          signed("u|v", "f", "1"),
		"family with space":       signed("u", "f g", "1"),
		"user too long":           signed(long, "f", "1"),
		"family too long":         signed("u", long, "1"),
		"user with dot":           signed("u.v", "f", "1"),
		"MAC non-canonical":       with(p, 5, reencoded(p[5])),
		"MAC padded":              with(p, 5, p[5]+"="),
		"MAC with newline":        with(p, 5, p[5]+"\n"),
		"MAC short":               with(p, 5, b64(make([]byte, 16))),
		"MAC long":                with(p, 5, b64(make([]byte, 33))),
	}
	for name, bad := range cases {
		t.Run(name, func(t *testing.T) {
			before := len(key.calls)
			got, err := auth.VerifyRefreshToken(ctx, keys, bad)
			checkErr(t, err, auth.ErrBadToken, bad, token)
			if name == "oversize" && !strings.Contains(err.Error(), "refresh token too long") {
				t.Fatalf("got %v, want the length refusal", err)
			}
			if got != (auth.RefreshClaims{}) || len(key.calls) != before {
				t.Fatalf("%+v, %d MAC calls", got, len(key.calls)-before)
			}
		})
	}
}

func TestRefreshEncodeRefuses(t *testing.T) {
	long := strings.Repeat("i", 65)
	for _, c := range []struct {
		name, user, family string
		gen                int64
	}{
		{"dot in user", "a.b", "f", 1}, {"pipe in user", "a|b", "f", 1},
		{"dot in family", "u", "a.b", 1}, {"pipe in family", "u", "a|b", 1},
		{"empty user", "", "f", 1}, {"empty family", "u", "", 1},
		{"long user", long, "f", 1}, {"long family", "u", long, 1},
		{"generation zero", "u", "f", 0}, {"generation negative", "u", "f", -1},
		{"generation too big", "u", "f", auth.MaxGeneration + 1},
	} {
		t.Run(c.name, func(t *testing.T) {
			key := newSpyMAC()
			token, err := auth.EncodeRefreshToken(context.Background(), keysOf(key), c.user, c.family, c.gen)
			// Any refusal will do; these are caller faults, not the client's.
			if err == nil || token != "" || len(key.calls) != 0 {
				t.Fatalf("token %q, err %v, %d MAC calls", token, err, len(key.calls))
			}
		})
	}
}

func TestRefreshRotationAndFailures(t *testing.T) {
	ctx, old, fresh := context.Background(), newSpyMAC(), newSpyMAC()
	token := must(auth.EncodeRefreshToken(ctx, keysOf(old), "user-0001", "family-0001", 1))
	if _, err := auth.VerifyRefreshToken(ctx, keysOf(fresh, old), token); err != nil {
		t.Fatal(err)
	}
	_, err := auth.VerifyRefreshToken(ctx, keysOf(fresh), token)
	checkErr(t, err, auth.ErrBadToken, token)

	for name, breakKey := range map[string]func(){
		"MAC error": func() { old.err, old.short = errors.New("failed on "+token), false },
		"short MAC": func() { old.err, old.short = nil, true },
	} {
		t.Run(name, func(t *testing.T) {
			breakKey()
			got, err := auth.VerifyRefreshToken(ctx, keysOf(old), token)
			checkErr(t, err, auth.ErrUnavailable, token)
			issued, err := auth.EncodeRefreshToken(ctx, keysOf(old), "user-0001", "family-0001", 1)
			checkErr(t, err, auth.ErrUnavailable, token)
			if got != (auth.RefreshClaims{}) || issued != "" {
				t.Fatal("result returned with an error")
			}
		})
	}
}

func TestNonceAndRefreshNeverCross(t *testing.T) {
	ctx, key := context.Background(), newSpyMAC()
	keys := keysOf(key)
	nonces := newNonces(keys, at(now()))
	nonce, _, err := nonces.Issue(ctx)
	if err != nil {
		t.Fatal(err)
	}
	refresh := must(auth.EncodeRefreshToken(ctx, keys, "user-0001", "family-0001", 1))
	n, r := strings.Split(nonce, "."), strings.Split(refresh, ".")
	for name, bad := range map[string]string{
		"refresh with the nonce MAC": with(r, 5, n[4]),
		"nonce in refresh shape":     strings.Join([]string{"v1", n[1], n[2], n[3], "1", n[4]}, "."),
		"nonce":                      nonce,
	} {
		t.Run("as refresh: "+name, func(t *testing.T) {
			_, err := auth.VerifyRefreshToken(ctx, keys, bad)
			checkErr(t, err, auth.ErrBadToken, bad)
		})
	}
	for name, bad := range map[string]string{
		"nonce with the refresh MAC": with(n, 4, r[5]),
		"refresh in nonce shape":     strings.Join([]string{"v1", r[1], n[2], n[3], r[5]}, "."),
		"refresh":                    refresh,
	} {
		t.Run("as nonce: "+name, func(t *testing.T) {
			_, _, err := nonces.Verify(ctx, bad)
			checkErr(t, err, auth.ErrBadToken, bad)
		})
	}
}
