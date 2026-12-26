package auth

import (
	"context"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"io"
	"strconv"
	"strings"
	"time"
)

const maxNonceLen = 256

// Nonces issues and checks stateless sign-in nonces: v1.<key id>.<random>.<expiry>.<MAC>.
type Nonces struct {
	keys  *MACKeys
	clock func() time.Time
	rand  io.Reader
}

// NewNonces uses crypto/rand when random is nil.
func NewNonces(keys *MACKeys, clock func() time.Time, random io.Reader) (*Nonces, error) {
	if keys == nil {
		return nil, nilDependency("MAC keys")
	}
	if clock == nil {
		return nil, nilDependency("clock")
	}
	if random == nil {
		random = rand.Reader
	}
	return &Nonces{keys, clock, random}, nil
}

// Issue returns a new nonce and how long it lasts.
func (n *Nonces) Issue(ctx context.Context) (string, time.Duration, error) {
	random, err := randomBytes(n.rand, 32)
	if err != nil {
		return "", 0, err
	}
	expiry := n.clock().Add(NonceLifetime).Unix()
	encoded, expires := encodeSegment(random), strconv.FormatInt(expiry, 10)
	input, ok := macInput(nonceDomain, encoded, expires)
	if !ok {
		return "", 0, unavailable("invalid nonce fields", nil)
	}
	mac, err := sum(ctx, n.keys.current, input)
	if err != nil {
		return "", 0, err
	}
	return "v1." + n.keys.current.KeyID() + "." + encoded + "." + expires + "." + encodeSegment(mac), NonceLifetime, nil
}

// Verify returns the hex SHA-256 of the nonce's random bytes and its expiry, for single-use storage.
func (n *Nonces) Verify(ctx context.Context, nonce string) (string, time.Time, error) {
	fail := func(reason string) (string, time.Time, error) { return "", time.Time{}, badToken(reason) }
	if len(nonce) > maxNonceLen {
		return fail("nonce too long")
	}
	p := strings.Split(nonce, ".")
	if len(p) != 5 || p[0] != "v1" {
		return fail("malformed nonce")
	}
	random, err := decodeSegment(p[2])
	if err != nil || len(random) != 32 {
		return fail("malformed nonce")
	}
	mac, err := decodeSegment(p[4])
	if err != nil || len(mac) != sha256.Size {
		return fail("malformed nonce")
	}
	expiry, err := strconv.ParseInt(p[3], 10, 64)
	if err != nil || strconv.FormatInt(expiry, 10) != p[3] {
		return fail("malformed nonce")
	}
	key, ok := n.keys.byID[p[1]]
	if !ok {
		return fail("unknown nonce key")
	}
	now := n.clock().Unix()
	if now >= expiry {
		return fail("nonce expired")
	}
	if expiry > now+int64(NonceLifetime/time.Second) {
		return fail("nonce expiry too far ahead")
	}
	input, ok := macInput(nonceDomain, p[2], p[3])
	if !ok {
		return fail("malformed nonce")
	}
	want, err := sum(ctx, key, input)
	if err != nil {
		return "", time.Time{}, err
	}
	if !hmac.Equal(mac, want) {
		return fail("wrong nonce MAC")
	}
	hash := sha256.Sum256(random)
	return hex.EncodeToString(hash[:]), time.Unix(expiry, 0).UTC(), nil
}
