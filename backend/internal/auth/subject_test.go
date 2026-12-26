package auth_test

import (
	"bytes"
	"context"
	"encoding/base64"
	"errors"
	"fmt"
	"io"
	"log"
	"log/slog"
	"os"
	"os/exec"
	"regexp"
	"slices"
	"strings"
	"testing"
	"testing/iotest"

	"github.com/dodgymike/elastic-trainer/backend/internal/auth"
)

const subjectPrefix = "et-google-sub-v1|"

var googleKeyForm = regexp.MustCompile(`^1\.[A-Za-z0-9_-]{43}$`)

// signInKey signs in once and returns the value the store was given to find the user by.
func signInKey(t *testing.T, r *rig) string {
	t.Helper()
	token := r.idToken(r.nonce(t))
	r.store.args = nil
	if _, err := r.service.SignIn(context.Background(), token); err != nil {
		t.Fatal(err)
	}
	// UseNonce's two arguments come first, then FindOrCreateUser's key.
	return r.store.args[2].(string)
}

func TestGoogleKeyFormAndMACInput(t *testing.T) {
	r := newRig(nil)
	got := signInKey(t, r)
	if !slices.Equal(r.accountMAC.calls, []string{subjectPrefix + r.sub}) {
		t.Fatalf("account MAC inputs %q", r.accountMAC.calls)
	}
	if !googleKeyForm.MatchString(got) || got != "1."+r.accountMAC.tag(subjectPrefix+r.sub) {
		t.Fatalf("store key %q", got)
	}
	if tag := must(base64.RawURLEncoding.Strict().DecodeString(got[2:])); len(tag) != 32 {
		t.Fatalf("%d byte tag", len(tag))
	}
	for _, call := range append(r.mac.calls, r.refreshMAC.calls...) {
		if strings.HasPrefix(call, subjectPrefix) {
			t.Fatal("sub MACed with another key")
		}
	}
}

func TestGoogleKeyStableAndDistinct(t *testing.T) {
	r := newRig(nil)
	first := signInKey(t, r)
	if again := signInKey(t, r); again != first {
		t.Fatalf("same sub gave %q then %q", first, again)
	}
	sub := r.sub
	r.sub += "-other"
	if signInKey(t, r) == first {
		t.Fatal("different subs share a key")
	}
	other := newRig(nil)
	other.sub = sub
	if signInKey(t, other) == first {
		t.Fatal("different MAC keys give the same value")
	}
}

func TestGoogleKeyInputWithOneSharedKey(t *testing.T) {
	ctx := context.Background()
	r := newRig(nil)
	shared := r.mac
	keys := keysOf(shared)
	r.nonces = newNonces(keys, at(r.at))
	r.service = must(auth.NewSignInService(newGoogle(r.keys, at(r.at)), r.nonces, newIssuer(r.signer, at(r.at)),
		keys, shared, r.store, at(r.at), nil))
	signInKey(t, r)
	var others []string // every nonce and refresh MAC input seen
	for _, call := range shared.calls {
		if !strings.HasPrefix(call, subjectPrefix) {
			others = append(others, call)
		}
	}
	if len(others) != 3 { // nonce issue, nonce check, refresh issue
		t.Fatalf("MAC inputs %q", shared.calls)
	}
	for _, input := range others {
		domain, rest, _ := strings.Cut(input, "|")
		for name, c := range map[string]struct {
			sub     string
			refused bool
		}{
			"whole input":    {input, true},
			"fields only":    {rest, true},
			"dots for pipes": {strings.ReplaceAll(input, "|", "."), false},
			"domain only":    {domain, false},
		} {
			t.Run(domain+"/"+name, func(t *testing.T) {
				before := len(shared.calls)
				got, err := auth.GoogleKey(ctx, shared, c.sub)
				if c.refused {
					checkErr(t, err, auth.ErrBadToken, c.sub)
					if got != "" || len(shared.calls) != before {
						t.Fatalf("got %q after %d MAC calls", got, len(shared.calls)-before)
					}
					return
				}
				if err != nil || len(shared.calls) != before+1 {
					t.Fatal(got, err)
				}
				made := shared.calls[before]
				if made != subjectPrefix+c.sub || slices.Contains(others, made) {
					t.Fatalf("MAC input %q", made)
				}
			})
		}
	}
}

func TestGoogleKeySubjectBounds(t *testing.T) {
	for name, c := range map[string]struct {
		sub string
		ok  bool
	}{
		"empty":            {"", false},
		"1 character":      {"7", true},
		"255 characters":   {strings.Repeat("s", 255), true},
		"256 characters":   {strings.Repeat("s", 256), false},
		"dot":              {"made.up.sub", true},
		"lowest printable": {"!", true},
		"highest":          {"~", true},
		"space":            {"made up", false},
		"NUL":              {"made\x00up", false},
		"newline":          {"madeup\n", false},
		"DEL":              {"made\x7fup", false},
		"non-ASCII":        {"made-é", false},
		"pipe":             {"made|up", false},
	} {
		t.Run(name, func(t *testing.T) {
			mac := newSpyMAC()
			got, err := auth.GoogleKey(context.Background(), mac, c.sub)
			if c.ok {
				if err != nil || !googleKeyForm.MatchString(got) || !slices.Equal(mac.calls, []string{subjectPrefix + c.sub}) {
					t.Fatal(got, err, mac.calls)
				}
			} else {
				checkErr(t, err, auth.ErrBadToken, c.sub)
				if got != "" || len(mac.calls) != 0 {
					t.Fatalf("got %q, MAC calls %q", got, mac.calls)
				}
			}

			// The same bounds through SignIn.
			r := newRig(nil)
			r.sub = c.sub
			token := r.idToken(r.nonce(t))
			session, err := r.service.SignIn(context.Background(), token)
			if c.ok {
				if err != nil || session.UserID == "" || !slices.Equal(r.accountMAC.calls, []string{subjectPrefix + c.sub}) {
					t.Fatal(session, err, r.accountMAC.calls)
				}
				return
			}
			checkErr(t, err, auth.ErrBadToken, token, c.sub)
			if session != (auth.Session{}) || len(r.accountMAC.calls) != 0 || len(r.store.args) != 0 {
				t.Fatal(session, r.accountMAC.calls, r.store.args)
			}
		})
	}
}

func TestSignInAccountMACFailure(t *testing.T) {
	for name, setup := range map[string]func(*rig){
		"error": func(r *rig) { r.accountMAC.err = errors.New("kms down for " + r.sub) },
		"short": func(r *rig) { r.accountMAC.short = true },
	} {
		t.Run(name, func(t *testing.T) {
			r := newRig(nil)
			token := r.idToken(r.nonce(t))
			setup(r)
			got, err := r.service.SignIn(context.Background(), token)
			checkErr(t, err, auth.ErrUnavailable, token, r.sub)
			want := []string{"mac et-nonce-v1", "UseNonce", "mac et-google-sub-v1"}
			if got != (auth.Session{}) || !slices.Equal(r.store.log, want) || len(r.store.families) != 0 {
				t.Fatalf("session %+v, calls %v", got, r.store.log)
			}
		})
	}
}

const leakEnv = "ET_AUTH_LEAK_VALUES"

var leakCases = []struct {
	name   string
	ok     bool
	random func() io.Reader
	before func(r *rig, claims map[string]any, cause error)
}{
	{name: "success", ok: true},
	{name: "replay", before: func(r *rig, _ map[string]any, _ error) { r.store.useErr = auth.ErrNonceUsed }},
	{name: "keys unreachable", before: func(r *rig, _ map[string]any, cause error) { r.keys.err = cause }},
	{name: "wrong audience", before: func(_ *rig, c map[string]any, _ error) { c["aud"] = "someone-else" }},
	{name: "wrong issuer", before: func(_ *rig, c map[string]any, _ error) { c["iss"] = "https://issuer.example.com" }},
	{name: "expired", before: func(r *rig, c map[string]any, _ error) { c["exp"] = r.at.Unix() }},
	{name: "bad sub", before: func(_ *rig, c map[string]any, _ error) { c["sub"] = c["sub"].(string) + "|x" }},
	{name: "bad nonce", before: func(_ *rig, c map[string]any, _ error) { c["nonce"] = "junk" }},
	{name: "nonce MAC", before: func(r *rig, _ map[string]any, cause error) { r.mac.err = cause }},
	{name: "UseNonce", before: func(r *rig, _ map[string]any, cause error) { r.store.useErr = cause }},
	{name: "randomness", random: func() io.Reader { return iotest.ErrReader(errors.New("no entropy")) }},
	{name: "account MAC", before: func(r *rig, _ map[string]any, cause error) { r.accountMAC.err = cause }},
	{name: "find", before: func(r *rig, _ map[string]any, cause error) { r.store.findErr = cause }},
	{name: "deleting at find", before: func(r *rig, _ map[string]any, cause error) {
		r.store.findErr = fmt.Errorf("%w: %w", auth.ErrAccountUnavailable, cause)
	}},
	{name: "unusable user id", before: func(r *rig, _ map[string]any, _ error) { r.store.userID = "a.b" }},
	{name: "signing", before: func(r *rig, _ map[string]any, cause error) { r.signer.err = cause }},
	{name: "refresh MAC", before: func(r *rig, _ map[string]any, cause error) { r.refreshMAC.err = cause }},
	{name: "create", before: func(r *rig, _ map[string]any, cause error) { r.store.familyErr = cause }},
	{name: "deleting at create", before: func(r *rig, _ map[string]any, cause error) {
		r.store.familyErr = fmt.Errorf("%w: %w", auth.ErrAccountUnavailable, cause)
	}},
}

// The sign-ins run in a child process with the default loggers, so that its real stdout and stderr hold
// everything written by any route.
func TestSignInLeaksNothingPersonal(t *testing.T) {
	if values := os.Getenv(leakEnv); values != "" {
		leakChild(t, strings.Split(values, "\n"))
		return
	}
	id := randomHex()
	// The sub, email, name and picture, all made up.
	values := []string{"plainsub-" + id, "person-" + id + "@example.com", "Made-Up Person " + id,
		"https://images.example.com/" + id + ".png"}
	cmd := exec.Command(os.Args[0], "-test.run=^TestSignInLeaksNothingPersonal$")
	cmd.Env = append(os.Environ(), leakEnv+"="+strings.Join(values, "\n"))
	var stdout, stderr bytes.Buffer
	cmd.Stdout, cmd.Stderr = &stdout, &stderr
	err := cmd.Run()
	output := stdout.String() + stderr.String()
	for _, value := range values {
		if strings.Contains(output, value) {
			t.Errorf("personal value written out:\n%s", output)
			break
		}
	}
	if err != nil {
		t.Fatalf("child: %v\n%s", err, output)
	}
	// Proof that each route was captured and that every case ran.
	for _, marker := range []string{"canary-log", "canary-slog", "canary-debug", "canary-stdout", "canary-stderr",
		fmt.Sprintf("ran %d cases", len(leakCases))} {
		if !strings.Contains(output, marker) {
			t.Fatalf("%q missing from child output:\n%s", marker, output)
		}
	}
}

func leakChild(t *testing.T, values []string) {
	slog.SetLogLoggerLevel(slog.LevelDebug)
	log.Print("canary-log")
	slog.Info("canary-slog")
	slog.Debug("canary-debug")
	fmt.Fprintln(os.Stdout, "canary-stdout")
	fmt.Fprintln(os.Stderr, "canary-stderr")
	ran := 0
	for _, c := range leakCases {
		fmt.Fprintln(os.Stderr, "case:", c.name)
		var random io.Reader
		if c.random != nil {
			random = c.random()
		}
		r := newRig(random)
		claims := idClaims(r.at, values[0], r.nonce(t))
		claims["email"], claims["name"], claims["picture"] = values[1], values[2], values[3]
		if c.before != nil {
			// The injected failure quotes everything, as a careless dependency might.
			c.before(r, claims, errors.New(strings.Join(values, " ")))
		}
		session, err := r.service.SignIn(context.Background(), signID(idHeader(), claims))
		if c.ok != (err == nil) {
			t.Errorf("%s: error %v", c.name, err)
		}
		seen := fmt.Sprintf("%v %+v %#v\n%v %+v %#v\n", r.store.args, r.store.args, r.store.args, session, session, session)
		if err != nil {
			seen += fmt.Sprintf("%v %+v", err, err)
		}
		if p := strings.Split(session.AccessToken, "."); len(p) == 3 {
			seen += string(must(base64.RawURLEncoding.DecodeString(p[0]))) + string(must(base64.RawURLEncoding.DecodeString(p[1])))
		}
		for i, value := range values {
			if strings.Contains(seen, value) {
				t.Errorf("%s: personal value %d in a store argument, error or result", c.name, i)
			}
		}
		ran++
	}
	fmt.Printf("ran %d cases\n", ran)
}
