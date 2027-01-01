package auth_test

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/base64"
	"errors"
	"slices"
	"strings"
	"testing"

	"github.com/dodgymike/elastic-trainer/backend/internal/auth"
)

func TestWebSessionID(t *testing.T) {
	raw := bytes.Repeat([]byte{0xfb}, 32)
	id, hash, err := auth.NewWebSessionID(bytes.NewReader(raw))
	if err != nil || id != base64.RawURLEncoding.EncodeToString(raw) || hash != sha256.Sum256(raw) {
		t.Fatal("not the 32 random bytes and their hash", err)
	}
	if got, ok := auth.WebSessionHash(id); !ok || got != hash {
		t.Error("the id does not lead back to its hash")
	}
	a, _, _ := auth.NewWebSessionID(nil)
	b, _, _ := auth.NewWebSessionID(nil)
	if a == b || len(a) != 43 {
		t.Error("ids repeat or are short")
	}
	if id, _, err := auth.NewWebSessionID(bytes.NewReader(raw[:31])); err == nil || id != "" {
		t.Error("made from too few random bytes")
	}
	// The last character's two spare bits must be 0, or one session would have several cookies.
	for _, bad := range []string{"", id[:42], id + "A", id + "=", id[:42] + "t", id[:42] + "\n", strings.Repeat(" ", 43)} {
		if _, ok := auth.WebSessionHash(bad); ok {
			t.Errorf("%q passes for an id", bad)
		}
	}
}

// Identify spends the nonce and returns the same key as sign-in uses, and asks the store for nothing else.
func TestIdentify(t *testing.T) {
	r := newRig(nil)
	token := r.idToken(r.nonce(t))
	key, err := r.service.Identify(context.Background(), token)
	if err != nil || key != "1."+r.accountMAC.tag("et-google-sub-v1|"+r.sub) {
		t.Fatal(key, err)
	}
	if want := []string{"mac et-nonce-v1", "UseNonce", "mac et-google-sub-v1"}; !slices.Equal(r.store.log, want) {
		t.Fatalf("calls %v, want %v", r.store.log, want)
	}
	if key, err := r.service.Identify(context.Background(), token); key != "" || !errors.Is(err, auth.ErrBadToken) {
		t.Error("the nonce works twice", err)
	}
	if _, err := r.service.SignIn(context.Background(), token); !errors.Is(err, auth.ErrBadToken) {
		t.Error("the nonce works again for the app", err)
	}
}

var (
	cursorScope = auth.CursorScope{UserID: "user-1", Activity: "training", Since: 5}
	cursorAt    = auth.CursorPosition{StartedAtEpochMs: 1767000000000, ResultID: "a.b_c:d-e"}
)

func TestCursorRoundTrip(t *testing.T) {
	ctx, key, older := context.Background(), newSpyMAC(), newSpyMAC()
	c := must(auth.NewCursors(keysOf(key)))
	got := must(c.Encode(ctx, cursorScope, cursorAt))
	position := b64([]byte("1767000000000|a.b_c:d-e"))
	input := "et-web-cursor-v1|" + key.KeyID() + "|user-1|training|5|" + position
	if want := "v1." + key.KeyID() + "." + position + "." + key.tag(input); got != want || key.calls[0] != input {
		t.Fatalf("%q, MAC inputs %q", got, key.calls)
	}
	longest := auth.CursorPosition{StartedAtEpochMs: 1 << 53, ResultID: strings.Repeat("i", 64)}
	for _, scope := range []auth.CursorScope{cursorScope, {UserID: strings.Repeat("u", 32)}, {UserID: "u", Activity: "post_run", Since: 1 << 53}} {
		for _, p := range []auth.CursorPosition{cursorAt, longest, {ResultID: "r"}} {
			text := must(c.Encode(ctx, scope, p))
			if back, err := c.Decode(ctx, scope, text); err != nil || back != p {
				t.Errorf("%+v: %+v, %v", p, back, err)
			}
			if strings.ContainsAny(text, "+/=&%?# ") {
				t.Errorf("%q needs escaping in a query", text)
			}
		}
	}
	// A cursor of the key before still works after a key change, and one of an unknown key does not.
	if p, err := must(auth.NewCursors(keysOf(older, key))).Decode(ctx, cursorScope, got); err != nil || p != cursorAt {
		t.Error("after a key change", p, err)
	}
	_, err := must(auth.NewCursors(keysOf(older))).Decode(ctx, cursorScope, got)
	checkErr(t, err, auth.ErrBadToken, got)
	if _, err := auth.NewCursors(nil); err == nil {
		t.Error("no keys accepted")
	}
}

func TestCursorRefused(t *testing.T) {
	ctx, key, older := context.Background(), newSpyMAC(), newSpyMAC()
	keys := keysOf(key, older)
	c := must(auth.NewCursors(keys))
	good := must(c.Encode(ctx, cursorScope, cursorAt))
	p := strings.Split(good, ".")
	for name, scope := range map[string]auth.CursorScope{
		"another user":     {UserID: "user-2", Activity: "training", Since: 5},
		"another activity": {UserID: "user-1", Activity: "post_run", Since: 5},
		"no activity":      {UserID: "user-1", Since: 5},
		"another since":    {UserID: "user-1", Activity: "training", Since: 6},
		"no since":         {UserID: "user-1", Activity: "training"},
	} {
		got, err := c.Decode(ctx, scope, good)
		checkErr(t, err, auth.ErrBadToken, good)
		if got != (auth.CursorPosition{}) {
			t.Errorf("%s: %+v", name, got)
		}
	}
	refresh := must(auth.EncodeRefreshToken(ctx, keys, "user-1", "f", 1))
	for name, bad := range map[string]string{
		"empty": "", "another token": refresh, "three parts": strings.Join(p[:3], "."), "five parts": good + ".x",
		"version": with(p, 0, "v2"), "key id": with(p, 1, older.KeyID()), "unknown key": with(p, 1, "nobody"),
		"position": with(p, 2, b64([]byte("1|a"))), "empty position": with(p, 2, ""), "no tag": with(p, 3, ""),
		"tag": with(p, 3, otherChar(p[3])), "short tag": with(p, 3, p[3][:20]), "reencoded tag": with(p, 3, reencoded(p[3])),
		"long": good + strings.Repeat("A", 256), "newline": good + "\n", "separator": with(p, 2, "a|b"),
	} {
		got, err := c.Decode(ctx, cursorScope, bad)
		checkErr(t, err, auth.ErrBadToken)
		if got != (auth.CursorPosition{}) {
			t.Errorf("%s: %+v", name, got)
		}
	}
}
