// Package auth verifies Google sign-ins and mints our own tokens: nonces, ES256 access tokens and
// MAC'd refresh tokens. It does no logging, and its errors never carry input or underlying error text.
package auth

import (
	"encoding/base64"
	"errors"
	"fmt"
	"io"
	"strings"
	"time"

	"github.com/aws/smithy-go"
)

// Lifetimes from DESIGN.md section 3.
const (
	NonceLifetime       = 10 * time.Minute
	AccessTokenLifetime = 15 * time.Minute
	RefreshIdleLifetime = 60 * 24 * time.Hour  // a family ends this long after its last refresh
	SessionLifetime     = 365 * 24 * time.Hour // and this long after sign-in
	ClockAllowance      = 30 * time.Second     // clock difference tolerated on access token exp and iat
)

// MaxGeneration is the highest refresh generation issued or accepted.
const MaxGeneration = 1_000_000

var (
	// ErrBadToken means the caller's token or nonce is not acceptable.
	ErrBadToken = errors.New("bad token")
	// ErrUnavailable means it could not be checked or issued; the caller may retry.
	ErrUnavailable = errors.New("could not check")
	// ErrNonceUsed is returned by Store.UseNonce for a repeated nonce.
	ErrNonceUsed = errors.New("nonce already used")
	// ErrAccountUnavailable is returned by a Store for an account that was deleted meanwhile.
	ErrAccountUnavailable = errors.New("account unavailable")
)

// fault is an error made only of a sentinel and fixed text.
type fault struct {
	kind   error
	reason string
}

func (f *fault) Error() string { return f.kind.Error() + ": " + f.reason }
func (f *fault) Unwrap() error { return f.kind }

func badToken(reason string) error { return &fault{ErrBadToken, reason} }

// unavailable drops the cause, keeping only an AWS error code.
func unavailable(reason string, cause error) error {
	var api smithy.APIError
	if errors.As(cause, &api) {
		reason += " (" + api.ErrorCode() + ")"
	}
	return &fault{ErrUnavailable, reason}
}

// SafeText is the text of this package's own error within err, without what wraps it. It holds no input.
func SafeText(err error) (string, bool) {
	if f, ok := errors.AsType[*fault](err); ok {
		return f.Error(), true
	}
	return "", false
}

// sanitised passes our own faults through and replaces any other error.
func sanitised(reason string, err error) error {
	if f, ok := err.(*fault); ok {
		return f
	}
	return unavailable(reason, err)
}

// decodeSegment is strict unpadded base64url; the stdlib decoder alone skips CR and LF.
func decodeSegment(s string) ([]byte, error) {
	if strings.ContainsAny(s, "\r\n") {
		return nil, badToken("bad encoding")
	}
	b, err := base64.RawURLEncoding.Strict().DecodeString(s)
	if err != nil {
		return nil, badToken("bad encoding")
	}
	return b, nil
}

func encodeSegment(b []byte) string { return base64.RawURLEncoding.EncodeToString(b) }

// safeID reports whether s is non-empty and only [A-Za-z0-9_-].
func safeID(s string) bool {
	for _, c := range []byte(s) {
		switch {
		case c >= 'a' && c <= 'z', c >= 'A' && c <= 'Z', c >= '0' && c <= '9', c == '_', c == '-':
		default:
			return false
		}
	}
	return s != ""
}

func randomBytes(r io.Reader, n int) ([]byte, error) {
	b := make([]byte, n)
	if _, err := io.ReadFull(r, b); err != nil {
		return nil, unavailable("no randomness", nil)
	}
	return b, nil
}

func nilDependency(name string) error { return fmt.Errorf("auth: %s is required", name) }
