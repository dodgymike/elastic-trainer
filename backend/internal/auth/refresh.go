package auth

import (
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"strconv"
	"strings"
)

const (
	maxRefreshLen = 256
	maxRefreshID  = 64 // user and family ids, so that every issued token fits maxRefreshLen
)

// RefreshClaims is what a refresh token with a good MAC says; rotation rules are the caller's job.
type RefreshClaims struct {
	UserID     string
	FamilyID   string
	Generation int64
}

func validRefreshFields(userID, familyID string, generation int64) bool {
	return safeID(userID) && len(userID) <= maxRefreshID && safeID(familyID) && len(familyID) <= maxRefreshID &&
		generation >= 1 && generation <= MaxGeneration
}

// EncodeRefreshToken returns v1.<key id>.<userID>.<familyID>.<generation>.<MAC>.
func EncodeRefreshToken(ctx context.Context, keys *MACKeys, userID, familyID string, generation int64) (string, error) {
	invalid := unavailable("invalid refresh token fields", nil)
	if keys == nil || !validRefreshFields(userID, familyID, generation) {
		return "", invalid
	}
	keyID, gen := keys.current.KeyID(), strconv.FormatInt(generation, 10)
	input, ok := macInput(refreshDomain, keyID, userID, familyID, gen)
	if !ok {
		return "", invalid
	}
	mac, err := sum(ctx, keys.current, input)
	if err != nil {
		return "", err
	}
	return "v1." + keyID + "." + userID + "." + familyID + "." + gen + "." + encodeSegment(mac), nil
}

// VerifyRefreshToken checks the format and MAC only; it reads no stored state.
func VerifyRefreshToken(ctx context.Context, keys *MACKeys, token string) (RefreshClaims, error) {
	fail := func(reason string) (RefreshClaims, error) { return RefreshClaims{}, badToken(reason) }
	if keys == nil {
		return RefreshClaims{}, unavailable("no MAC keys", nil)
	}
	if len(token) > maxRefreshLen {
		return fail("refresh token too long")
	}
	p := strings.Split(token, ".")
	if len(p) != 6 || p[0] != "v1" {
		return fail("malformed refresh token")
	}
	key, ok := keys.byID[p[1]]
	if !ok {
		return fail("unknown refresh token key")
	}
	generation, err := strconv.ParseInt(p[4], 10, 64)
	if err != nil || strconv.FormatInt(generation, 10) != p[4] || !validRefreshFields(p[2], p[3], generation) {
		return fail("malformed refresh token")
	}
	mac, err := decodeSegment(p[5])
	if err != nil || len(mac) != sha256.Size {
		return fail("malformed refresh token")
	}
	input, ok := macInput(refreshDomain, p[1:5]...)
	if !ok {
		return fail("malformed refresh token")
	}
	want, err := sum(ctx, key, input)
	if err != nil {
		return RefreshClaims{}, err
	}
	if !hmac.Equal(mac, want) {
		return fail("wrong refresh token MAC")
	}
	return RefreshClaims{p[2], p[3], generation}, nil
}
