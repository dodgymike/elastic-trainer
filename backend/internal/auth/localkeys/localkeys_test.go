package localkeys_test

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/sha256"
	"math/big"
	"os"
	"testing"

	"github.com/dodgymike/elastic-trainer/backend/internal/auth"
	"github.com/dodgymike/elastic-trainer/backend/internal/auth/localkeys"
)

var lambdaVars = []string{"AWS_LAMBDA_FUNCTION_NAME", "AWS_EXECUTION_ENV"}

// outsideLambda unsets both variables for one test; Setenv restores them afterwards.
func outsideLambda(t *testing.T) {
	for _, name := range lambdaVars {
		t.Setenv(name, "")
		if err := os.Unsetenv(name); err != nil {
			t.Fatal(err)
		}
	}
}

func TestKeysWork(t *testing.T) {
	outsideLambda(t)
	ctx := context.Background()
	s, err := localkeys.NewSigner()
	if err != nil {
		t.Fatal(err)
	}
	if kid, err := auth.Thumbprint(s.PublicKey()); err != nil || kid != s.KeyID() {
		t.Fatal("key id is not the thumbprint", err)
	}
	// Repeated so that short r or s values are likely to appear.
	for i := range 600 {
		digest := sha256.Sum256([]byte{byte(i), byte(i >> 8)})
		sig, err := s.SignDigest(ctx, digest[:])
		if err != nil || len(sig) != 64 ||
			!ecdsa.Verify(s.PublicKey(), digest[:], new(big.Int).SetBytes(sig[:32]), new(big.Int).SetBytes(sig[32:])) {
			t.Fatal("bad signature", err)
		}
	}
	a, errA := localkeys.NewMAC()
	b, errB := localkeys.NewMAC()
	if errA != nil || errB != nil || a.KeyID() == b.KeyID() {
		t.Fatal(errA, errB)
	}
	one, _ := a.MAC(ctx, []byte("message"))
	again, _ := a.MAC(ctx, []byte("message"))
	other, _ := b.MAC(ctx, []byte("message"))
	if len(one) != 32 || !bytes.Equal(one, again) || bytes.Equal(one, other) {
		t.Fatal("MAC keys do not behave")
	}
	if _, err := auth.NewMACKeys(a, b); err != nil {
		t.Fatal(err)
	}
}

func TestRefusedInLambda(t *testing.T) {
	for _, name := range lambdaVars {
		for _, value := range []string{"anything", ""} {
			t.Run(name+"="+value, func(t *testing.T) {
				outsideLambda(t)
				t.Setenv(name, value)
				if s, err := localkeys.NewSigner(); err == nil || s != nil {
					t.Fatal("signer allowed")
				}
				if m, err := localkeys.NewMAC(); err == nil || m != nil {
					t.Fatal("MAC allowed")
				}
			})
		}
	}
}
