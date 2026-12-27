package auth

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"math/big"
	"net/http"
	"net/url"
	"strings"
	"time"

	"google.golang.org/api/idtoken"
	"google.golang.org/api/option"
)

const (
	maxIDTokenLen = 16 << 10
	maxKeysBody   = 64 << 10
	keysTimeout   = 5 * time.Second
	maxSubjectLen = 255
	minRSABits    = 2048
	maxRSABits    = 8192
)

// GoogleVerifier checks Google ID tokens for one OAuth client id.
type GoogleVerifier struct {
	validator *idtoken.Validator
	clientID  string
	clock     func() time.Time
}

// NewGoogleVerifier fetches Google's keys through base.
func NewGoogleVerifier(clientID string, base http.RoundTripper, clock func() time.Time) (*GoogleVerifier, error) {
	// idtoken skips the audience check when it is empty.
	if clientID == "" {
		return nil, nilDependency("client id")
	}
	if base == nil {
		return nil, nilDependency("transport")
	}
	if clock == nil {
		return nil, nilDependency("clock")
	}
	client := &http.Client{Transport: keysTransport{base}, Timeout: keysTimeout}
	validator, err := idtoken.NewValidator(context.Background(), option.WithHTTPClient(client))
	if err != nil {
		return nil, errors.New("auth: cannot create ID token validator")
	}
	return &GoogleVerifier{validator, clientID, clock}, nil
}

// verify returns the token's subject and nonce claim; the nonce is not checked here.
// Unexported so that the plain subject never leaves the package.
func (v *GoogleVerifier) verify(ctx context.Context, idToken string) (subject, nonce string, err error) {
	if len(idToken) > maxIDTokenLen {
		return "", "", badToken("ID token too long")
	}
	// Checked first so that the library never fetches its IAP (ES256) keys.
	if !isRS256(idToken) {
		return "", "", badToken("ID token is not RS256")
	}
	// The library accepts altered encodings of the same bytes, so check payload and signature strictly.
	parts := strings.Split(idToken, ".")
	if len(parts) != 3 {
		return "", "", badToken("malformed ID token")
	}
	for _, part := range parts[1:] {
		if _, err := decodeSegment(part); err != nil {
			return "", "", badToken("malformed ID token")
		}
	}
	payload, err := v.validator.Validate(ctx, idToken, v.clientID)
	if err != nil {
		// The library's errors are untyped and may quote the token: never wrap them.
		var fetch *url.Error
		if errors.As(err, &fetch) {
			return "", "", unavailable("could not fetch Google keys", nil)
		}
		return "", "", badToken("ID token rejected")
	}
	if payload.Issuer != "accounts.google.com" && payload.Issuer != "https://accounts.google.com" {
		return "", "", badToken("wrong issuer")
	}
	if !validSubject(payload.Subject) {
		return "", "", badToken("missing or invalid subject")
	}
	if v.clock().Unix() >= payload.Expires {
		return "", "", badToken("ID token expired")
	}
	nonce, _ = payload.Claims["nonce"].(string)
	if nonce == "" {
		return "", "", badToken("missing nonce")
	}
	return payload.Subject, nonce, nil
}

func isRS256(token string) bool {
	head, _, found := strings.Cut(token, ".")
	if !found {
		return false
	}
	raw, err := decodeSegment(head)
	if err != nil {
		return false
	}
	var h struct {
		Alg string `json:"alg"`
	}
	return json.Unmarshal(raw, &h) == nil && h.Alg == "RS256"
}

func validSubject(s string) bool {
	for _, c := range []byte(s) {
		if c <= ' ' || c > '~' || c == '|' {
			return false
		}
	}
	return s != "" && len(s) <= maxSubjectLen
}

// jwk has the library's field types, so its decode of a reply cannot fail after ours passes.
type jwk struct{ Alg, Crv, Kid, Kty, Use, E, N, X, Y string }

// usableKeys requires distinct kids across all entries and at least one RSA key. An entry is skipped only
// if it names a type other than RSA and has neither n nor e. Every other entry needs a kid, an odd modulus
// of at least minRSABits in at most maxRSABits/8 bytes, and an odd exponent from 3 to 2^31-1.
func usableKeys(keys []jwk) bool {
	found := false
	kids := make(map[string]bool, len(keys))
	for _, k := range keys {
		// The library takes the first entry with a matching kid, whatever its type.
		if kids[k.Kid] {
			return false
		}
		kids[k.Kid] = true
		// The library ignores kty, so only an entry without RSA material is skipped.
		if k.Kty != "" && k.Kty != "RSA" && k.N == "" && k.E == "" {
			continue
		}
		// The library's own decoding, so that nothing it accepts is refused here.
		n, errN := base64.RawURLEncoding.DecodeString(k.N)
		e, errE := base64.RawURLEncoding.DecodeString(k.E)
		// The length comes before big.Int; the minimum size rules out an empty n before it is indexed.
		if k.Kid == "" || errN != nil || errE != nil || len(n) > maxRSABits/8 ||
			new(big.Int).SetBytes(n).BitLen() < minRSABits || n[len(n)-1]&1 == 0 {
			return false
		}
		if exp := new(big.Int).SetBytes(e); exp.BitLen() < 2 || exp.BitLen() > 31 || exp.Bit(0) == 0 {
			return false
		}
		found = true
	}
	return found
}

// keysTransport fails key responses that are not 200, are too long, do not parse or hold unusable
// RSA keys, before the library can cache them.
type keysTransport struct{ base http.RoundTripper }

func (t keysTransport) RoundTrip(req *http.Request) (*http.Response, error) {
	resp, err := t.base.RoundTrip(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return nil, errors.New("key server status")
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, maxKeysBody+1))
	if err != nil {
		return nil, err
	}
	var set struct{ Keys []jwk }
	if len(body) > maxKeysBody || json.Unmarshal(body, &set) != nil || !usableKeys(set.Keys) {
		return nil, errors.New("key server body")
	}
	out := *resp
	out.Body = io.NopCloser(bytes.NewReader(body))
	out.ContentLength = int64(len(body))
	return &out, nil
}
