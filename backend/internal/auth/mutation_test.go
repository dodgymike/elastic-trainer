package auth_test

import (
	"context"
	"go/parser"
	"go/token"
	"math/rand/v2"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/auth"
)

const alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_.|=+ \n"

func mutate(rng *rand.Rand, s string) string {
	b := []byte(s)
	for range 1 + rng.IntN(3) {
		i, c := rng.IntN(len(b)), alphabet[rng.IntN(len(alphabet))]
		switch rng.IntN(5) {
		case 0:
			b[i] = c
		case 1:
			b = append(b[:i], b[i+1:]...)
		case 2:
			b = append(b[:i], append([]byte{c}, b[i:]...)...)
		case 3:
			b = b[:i+1]
		case 4:
			b = append(b, b[i:]...)
		}
		if len(b) == 0 {
			b = []byte{c}
		}
	}
	return string(b)
}

func TestRandomMutationsNeverVerify(t *testing.T) {
	ctx, start := context.Background(), now()
	keys := keysOf(newSpyMAC())
	nonces := newNonces(keys, at(start))
	nonce, _, err := nonces.Issue(ctx)
	if err != nil {
		t.Fatal(err)
	}
	signer := newTestSigner()
	access, _, err := newIssuer(signer, at(start)).Mint(ctx, "user-0001", "family-0001", 1)
	if err != nil {
		t.Fatal(err)
	}
	verifier := newVerifier(at(start), signer.PublicKey())
	google := newGoogle(newKeyServer(), at(start))
	for _, c := range []struct {
		name, valid string
		verify      func(string) error
	}{
		{"nonce", nonce, func(s string) error { _, _, err := nonces.Verify(ctx, s); return err }},
		{"refresh", must(auth.EncodeRefreshToken(ctx, keys, "user-0001", "family-0001", 1)),
			func(s string) error { _, err := auth.VerifyRefreshToken(ctx, keys, s); return err }},
		{"access", access, func(s string) error { _, err := verifier.Verify(s); return err }},
		{"google", signID(idHeader(), idClaims(start, "subject-1", "nonce-1")),
			func(s string) error { _, _, err := google.Verify(ctx, s); return err }},
	} {
		t.Run(c.name, func(t *testing.T) {
			if err := c.verify(c.valid); err != nil {
				t.Fatal(err)
			}
			rng := rand.New(rand.NewPCG(1, 2))
			for i := range 400 {
				bad := mutate(rng, c.valid)
				if bad == c.valid {
					continue
				}
				if err := c.verify(bad); err == nil {
					t.Fatalf("mutation %d verified", i)
				} else {
					checkErr(t, err, auth.ErrBadToken)
				}
			}
		})
	}
}

func TestPackageDoesNotImportLocalKeys(t *testing.T) {
	files := must(filepath.Glob("*.go"))
	checked := 0
	for _, file := range files {
		if strings.HasSuffix(file, "_test.go") {
			continue
		}
		parsed, err := parser.ParseFile(token.NewFileSet(), file, must(os.ReadFile(file)), parser.ImportsOnly)
		if err != nil {
			t.Fatal(err)
		}
		checked++
		for _, spec := range parsed.Imports {
			// auth imports nothing else from this module, so there is no indirect route either.
			if path := must(strconv.Unquote(spec.Path.Value)); strings.HasPrefix(path, "github.com/dodgymike/") {
				t.Fatalf("%s imports %s", file, path)
			}
		}
	}
	if checked < 7 {
		t.Fatalf("only %d source files checked", checked)
	}
}

func TestLifetimes(t *testing.T) {
	day := 24 * time.Hour
	if auth.NonceLifetime != 10*time.Minute || auth.AccessTokenLifetime != 15*time.Minute ||
		auth.RefreshIdleLifetime != 60*day || auth.SessionLifetime != 365*day || auth.ClockAllowance != 30*time.Second {
		t.Fatal("lifetimes differ from the design")
	}
}
