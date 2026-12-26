// Package localkeys holds in-memory signing and MAC keys for tests and local runs only.
// Keys are generated at run time and never written out.
package localkeys

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"errors"
	"os"

	"github.com/dodgymike/elastic-trainer/backend/internal/auth"
)

var (
	_ auth.Signer = (*Signer)(nil)
	_ auth.MAC    = (*MAC)(nil)
)

func refuseInLambda() error {
	for _, name := range []string{"AWS_LAMBDA_FUNCTION_NAME", "AWS_EXECUTION_ENV"} {
		if _, set := os.LookupEnv(name); set {
			return errors.New("localkeys: not allowed in Lambda")
		}
	}
	return nil
}

// Signer is an in-memory auth.Signer.
type Signer struct {
	key *ecdsa.PrivateKey
	kid string
}

// NewSigner generates a P-256 key.
func NewSigner() (*Signer, error) {
	if err := refuseInLambda(); err != nil {
		return nil, err
	}
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return nil, err
	}
	kid, err := auth.Thumbprint(&key.PublicKey)
	if err != nil {
		return nil, err
	}
	return &Signer{key, kid}, nil
}

// KeyID is the public key thumbprint.
func (s *Signer) KeyID() string { return s.kid }

// PublicKey is the key that verifies this signer.
func (s *Signer) PublicKey() *ecdsa.PublicKey { return &s.key.PublicKey }

// SignDigest returns r||s over a SHA-256 digest.
func (s *Signer) SignDigest(_ context.Context, digest []byte) ([]byte, error) {
	r, v, err := ecdsa.Sign(rand.Reader, s.key, digest)
	if err != nil {
		return nil, err
	}
	out := make([]byte, 64)
	r.FillBytes(out[:32])
	v.FillBytes(out[32:])
	return out, nil
}

// MAC is an in-memory auth.MAC.
type MAC struct {
	key []byte
	id  string
}

// NewMAC generates an HMAC-SHA-256 key with a random id.
func NewMAC() (*MAC, error) {
	if err := refuseInLambda(); err != nil {
		return nil, err
	}
	b := make([]byte, 32+12)
	if _, err := rand.Read(b); err != nil {
		return nil, err
	}
	return &MAC{key: b[:32], id: base64.RawURLEncoding.EncodeToString(b[32:])}, nil
}

// KeyID names this key.
func (m *MAC) KeyID() string { return m.id }

// MAC returns HMAC-SHA-256 of msg.
func (m *MAC) MAC(_ context.Context, msg []byte) ([]byte, error) {
	h := hmac.New(sha256.New, m.key)
	h.Write(msg)
	return h.Sum(nil), nil
}
