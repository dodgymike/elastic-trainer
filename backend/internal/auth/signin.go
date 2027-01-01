package auth

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"errors"
	"io"
	"time"
)

// Family is a new refresh token family.
type Family struct {
	UserID     string
	FamilyID   string
	Generation int64
	CreatedAt  time.Time
	ExpiresAt  time.Time
}

// Store is what sign-in needs from storage. It returns ErrAccountUnavailable for a user deleted meanwhile.
type Store interface {
	// UseNonce records a nonce once, returning ErrNonceUsed for a repeat.
	UseNonce(ctx context.Context, nonceHash string, expiresAt time.Time) error
	// FindOrCreateUser returns the user for googleKey (a keyed hash of the Google sub), creating it with
	// newUserID if there is none.
	FindOrCreateUser(ctx context.Context, googleKey, newUserID string, now time.Time) (userID string, err error)
	CreateFamily(ctx context.Context, f Family) error
}

// Session is the result of a sign-in.
type Session struct {
	AccessToken         string
	AccessTokenLifetime time.Duration
	RefreshToken        string
	UserID              string
}

// SignInService turns a Google ID token into our tokens.
type SignInService struct {
	google  *GoogleVerifier
	nonces  *Nonces
	access  *AccessTokenIssuer
	refresh *MACKeys
	account MAC
	store   Store
	clock   func() time.Time
	rand    io.Reader
}

// NewSignInService uses crypto/rand when random is nil. account has its own setting because replacing it is
// not a normal rotation: the old key must be kept until every account has moved to the new one.
func NewSignInService(google *GoogleVerifier, nonces *Nonces, access *AccessTokenIssuer, refresh *MACKeys,
	account MAC, store Store, clock func() time.Time, random io.Reader) (*SignInService, error) {
	switch {
	case google == nil:
		return nil, nilDependency("Google verifier")
	case nonces == nil:
		return nil, nilDependency("nonces")
	case access == nil:
		return nil, nilDependency("access token issuer")
	case refresh == nil:
		return nil, nilDependency("MAC keys")
	case account == nil:
		return nil, nilDependency("account MAC key")
	case store == nil:
		return nil, nilDependency("store")
	case clock == nil:
		return nil, nilDependency("clock")
	}
	if random == nil {
		random = rand.Reader
	}
	return &SignInService{google, nonces, access, refresh, account, store, clock, random}, nil
}

// Identify verifies the ID token, spends its nonce and returns the key of the Google account. It neither needs nor
// makes an account of ours. The key must not leave the service.
func (s *SignInService) Identify(ctx context.Context, idToken string) (string, error) {
	sub, err := s.spend(ctx, idToken)
	if err != nil {
		return "", err
	}
	return googleKey(ctx, s.account, sub)
}

// spend verifies the ID token, spends its nonce and returns its sub.
func (s *SignInService) spend(ctx context.Context, idToken string) (string, error) {
	sub, nonce, err := s.google.verify(ctx, idToken)
	if err != nil {
		return "", err
	}
	hash, nonceExpiry, err := s.nonces.Verify(ctx, nonce)
	if err != nil {
		return "", err
	}
	if err := s.store.UseNonce(ctx, hash, nonceExpiry); err != nil {
		return "", storeError("use nonce failed", err)
	}
	return sub, nil
}

// SignIn verifies the ID token, spends its nonce and starts a token family.
func (s *SignInService) SignIn(ctx context.Context, idToken string) (Session, error) {
	sub, err := s.spend(ctx, idToken)
	if err != nil {
		return Session{}, err
	}
	newUserID, err := s.newID()
	if err != nil {
		return Session{}, err
	}
	familyID, err := s.newID()
	if err != nil {
		return Session{}, err
	}
	key, err := googleKey(ctx, s.account, sub)
	if err != nil {
		return Session{}, err
	}
	now := s.clock()
	userID, err := s.store.FindOrCreateUser(ctx, key, newUserID, now)
	if err != nil {
		return Session{}, storeError("find user failed", err)
	}
	access, lifetime, err := s.access.Mint(ctx, userID, familyID, 1)
	if err != nil {
		return Session{}, err
	}
	refresh, err := EncodeRefreshToken(ctx, s.refresh, userID, familyID, 1)
	if err != nil {
		return Session{}, err
	}
	// Last, so that a signing failure leaves no family behind.
	family := Family{UserID: userID, FamilyID: familyID, Generation: 1, CreatedAt: now, ExpiresAt: now.Add(RefreshIdleLifetime)}
	if err := s.store.CreateFamily(ctx, family); err != nil {
		return Session{}, storeError("create family failed", err)
	}
	return Session{access, lifetime, refresh, userID}, nil
}

func (s *SignInService) newID() (string, error) {
	b, err := randomBytes(s.rand, 16)
	if err != nil {
		return "", err
	}
	return hex.EncodeToString(b), nil
}

// accountKeyVersion prefixes every googleKey, so that a later release can tell account keys apart.
const accountKeyVersion = "1"

// googleKey is what the store keys users by: <version>.<HMAC of the sub>. A sub may hold ".", so no macInput.
func googleKey(ctx context.Context, account MAC, sub string) (string, error) {
	if !validSubject(sub) {
		return "", badToken("missing or invalid subject")
	}
	tag, err := sum(ctx, account, subjectDomain+"|"+sub)
	if err != nil {
		return "", err
	}
	return accountKeyVersion + "." + encodeSegment(tag), nil
}

// storeError drops the cause: a database message can contain what was stored about the user.
func storeError(reason string, err error) error {
	switch {
	case errors.Is(err, ErrNonceUsed):
		return badToken("nonce already used")
	case errors.Is(err, ErrAccountUnavailable):
		return ErrAccountUnavailable
	}
	return unavailable(reason, err)
}
