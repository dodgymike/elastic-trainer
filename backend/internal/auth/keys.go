package auth

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/sha256"
	"errors"
	"strings"
)

// Signer signs SHA-256 digests with a P-256 key.
type Signer interface {
	// KeyID is Thumbprint(PublicKey()), never a provider's key name.
	KeyID() string
	PublicKey() *ecdsa.PublicKey
	// SignDigest returns the 64-byte r||s signature.
	SignDigest(ctx context.Context, digest []byte) ([]byte, error)
}

// MAC computes HMAC-SHA-256 with one key.
type MAC interface {
	KeyID() string
	MAC(ctx context.Context, msg []byte) ([]byte, error)
}

// Thumbprint is the RFC 7638 JWK thumbprint of a P-256 public key.
func Thumbprint(pub *ecdsa.PublicKey) (string, error) {
	if pub == nil || pub.Curve != elliptic.P256() {
		return "", errors.New("auth: not a P-256 public key")
	}
	point, err := pub.Bytes() // 0x04 || X || Y
	if err != nil || len(point) != 65 {
		return "", errors.New("auth: invalid public key")
	}
	jwk := `{"crv":"P-256","kty":"EC","x":"` + encodeSegment(point[1:33]) + `","y":"` + encodeSegment(point[33:]) + `"}`
	sum := sha256.Sum256([]byte(jwk))
	return encodeSegment(sum[:]), nil
}

const maxKeyIDLen = 64

// MACKeys is one current MAC key and any older ones still accepted.
type MACKeys struct {
	current MAC
	byID    map[string]MAC
}

// NewMACKeys indexes the keys by id; ids must be unique and token-safe.
func NewMACKeys(current MAC, older ...MAC) (*MACKeys, error) {
	k := &MACKeys{current: current, byID: map[string]MAC{}}
	for _, m := range append([]MAC{current}, older...) {
		if m == nil {
			return nil, nilDependency("MAC key")
		}
		id := m.KeyID()
		if !safeID(id) || len(id) > maxKeyIDLen {
			return nil, errors.New("auth: invalid MAC key id")
		}
		if _, dup := k.byID[id]; dup {
			return nil, errors.New("auth: duplicate MAC key id")
		}
		k.byID[id] = m
	}
	return k, nil
}

// MAC input prefixes; they differ so that no input of one kind can stand in for another.
const (
	nonceDomain   = "et-nonce-v1"
	refreshDomain = "et-refresh-v1"
	subjectDomain = "et-google-sub-v1"
	cursorDomain  = "et-web-cursor-v1"
)

// macInput joins a prefix and encoded fields with "|", refusing a field that holds a separator.
func macInput(domain string, fields ...string) (string, bool) {
	for _, f := range fields {
		if strings.ContainsAny(f, "|.") {
			return "", false
		}
	}
	return domain + "|" + strings.Join(fields, "|"), true
}

func sum(ctx context.Context, key MAC, msg string) ([]byte, error) {
	out, err := key.MAC(ctx, []byte(msg))
	if err != nil {
		return nil, sanitised("MAC failed", err)
	}
	if len(out) != sha256.Size {
		return nil, unavailable("MAC has the wrong length", nil)
	}
	return out, nil
}
