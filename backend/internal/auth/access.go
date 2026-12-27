package auth

import (
	"context"
	"crypto/ecdsa"
	"crypto/sha256"
	"encoding/json"
	"math/big"
	"strings"
	"time"
)

const maxAccessTokenLen = 4096

type accessHeader struct {
	Alg string `json:"alg"`
	Typ string `json:"typ"`
	Kid string `json:"kid"`
}

type accessPayload struct {
	Iss string `json:"iss"`
	Aud string `json:"aud"`
	Sub string `json:"sub"`
	Fam string `json:"fam"`
	Gen int64  `json:"gen"`
	Iat int64  `json:"iat"`
	Exp int64  `json:"exp"`
}

// AccessClaims is what a verified access token says.
type AccessClaims struct {
	UserID     string
	FamilyID   string
	Generation int64
	ExpiresAt  time.Time
}

// AccessTokenIssuer mints ES256 access tokens.
type AccessTokenIssuer struct {
	signer           Signer
	kid              string
	issuer, audience string
	clock            func() time.Time
}

// NewAccessTokenIssuer requires the signer's key id to be its public key thumbprint.
func NewAccessTokenIssuer(signer Signer, issuer, audience string, clock func() time.Time) (*AccessTokenIssuer, error) {
	switch {
	case signer == nil:
		return nil, nilDependency("signer")
	case issuer == "":
		return nil, nilDependency("issuer")
	case audience == "":
		return nil, nilDependency("audience")
	case clock == nil:
		return nil, nilDependency("clock")
	}
	kid, err := Thumbprint(signer.PublicKey())
	if err != nil {
		return nil, err
	}
	if signer.KeyID() != kid {
		return nil, nilDependency("a signer whose key id is its thumbprint")
	}
	return &AccessTokenIssuer{signer, kid, issuer, audience, clock}, nil
}

// Mint returns a signed token and its lifetime.
func (a *AccessTokenIssuer) Mint(ctx context.Context, userID, familyID string, generation int64) (string, time.Duration, error) {
	if userID == "" || familyID == "" || generation < 1 || generation > MaxGeneration {
		return "", 0, unavailable("invalid token claims", nil)
	}
	now := a.clock()
	header, err := json.Marshal(accessHeader{"ES256", "JWT", a.kid})
	if err != nil {
		return "", 0, unavailable("cannot encode token", nil)
	}
	payload, err := json.Marshal(accessPayload{
		Iss: a.issuer, Aud: a.audience, Sub: userID, Fam: familyID, Gen: generation,
		Iat: now.Unix(), Exp: now.Add(AccessTokenLifetime).Unix(),
	})
	if err != nil {
		return "", 0, unavailable("cannot encode token", nil)
	}
	signed := encodeSegment(header) + "." + encodeSegment(payload)
	digest := sha256.Sum256([]byte(signed))
	sig, err := a.signer.SignDigest(ctx, digest[:])
	if err != nil {
		return "", 0, sanitised("sign failed", err)
	}
	if len(sig) != 64 {
		return "", 0, unavailable("signature has the wrong length", nil)
	}
	return signed + "." + encodeSegment(sig), AccessTokenLifetime, nil
}

// AccessTokenVerifier checks access tokens in memory.
type AccessTokenVerifier struct {
	keys             map[string]*ecdsa.PublicKey
	issuer, audience string
	clock            func() time.Time
}

// NewAccessTokenVerifier accepts tokens signed by any of the given P-256 keys.
func NewAccessTokenVerifier(issuer, audience string, clock func() time.Time, keys ...*ecdsa.PublicKey) (*AccessTokenVerifier, error) {
	switch {
	case issuer == "":
		return nil, nilDependency("issuer")
	case audience == "":
		return nil, nilDependency("audience")
	case clock == nil:
		return nil, nilDependency("clock")
	case len(keys) == 0:
		return nil, nilDependency("public key")
	}
	byID := map[string]*ecdsa.PublicKey{}
	for _, k := range keys {
		kid, err := Thumbprint(k)
		if err != nil {
			return nil, err
		}
		byID[kid] = k
	}
	return &AccessTokenVerifier{byID, issuer, audience, clock}, nil
}

// Verify checks the signature before reading any claim.
func (v *AccessTokenVerifier) Verify(token string) (AccessClaims, error) {
	fail := func(reason string) (AccessClaims, error) { return AccessClaims{}, badToken(reason) }
	if len(token) > maxAccessTokenLen {
		return fail("access token too long")
	}
	p := strings.Split(token, ".")
	if len(p) != 3 {
		return fail("malformed access token")
	}
	rawHeader, err := decodeSegment(p[0])
	if err != nil {
		return fail("malformed access token")
	}
	rawPayload, err := decodeSegment(p[1])
	if err != nil {
		return fail("malformed access token")
	}
	sig, err := decodeSegment(p[2])
	if err != nil || len(sig) != 64 {
		return fail("malformed access token")
	}
	var h accessHeader
	if json.Unmarshal(rawHeader, &h) != nil || h.Alg != "ES256" || h.Typ != "JWT" {
		return fail("wrong access token header")
	}
	key, ok := v.keys[h.Kid]
	if !ok {
		return fail("unknown signing key")
	}
	digest := sha256.Sum256([]byte(p[0] + "." + p[1]))
	if !ecdsa.Verify(key, digest[:], new(big.Int).SetBytes(sig[:32]), new(big.Int).SetBytes(sig[32:])) {
		return fail("wrong signature")
	}
	var c accessPayload
	if json.Unmarshal(rawPayload, &c) != nil {
		return fail("unreadable claims")
	}
	now := v.clock().Unix()
	switch {
	case c.Iss != v.issuer:
		return fail("wrong issuer")
	case c.Aud != v.audience:
		return fail("wrong audience")
	case now-int64(ClockAllowance/time.Second) >= c.Exp:
		return fail("access token expired")
	case c.Iat > now+int64(ClockAllowance/time.Second):
		return fail("issued in the future")
	// The first two keep the subtraction after them from wrapping around.
	case c.Iat < 0 || c.Exp <= c.Iat:
		return fail("invalid lifetime")
	case c.Exp-c.Iat > int64(AccessTokenLifetime/time.Second):
		return fail("lifetime too long")
	case c.Sub == "" || c.Fam == "" || c.Gen < 1:
		return fail("missing claims")
	}
	return AccessClaims{c.Sub, c.Fam, c.Gen, time.Unix(c.Exp, 0).UTC()}, nil
}
