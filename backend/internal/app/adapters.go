package app

import (
	"context"
	"encoding/hex"
	"errors"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/auth"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
	"github.com/dodgymike/elastic-trainer/backend/internal/results"
)

// signInStore is what sign-in needs of *pgstore.Store.
type signInStore interface {
	ConsumeNonce(ctx context.Context, hash pgstore.NonceHash, expiresAt time.Time) error
	FindOrCreateUser(ctx context.Context, googleKey string) (pgstore.User, error)
	CreateFamily(ctx context.Context, userID, familyID string, expiresAt time.Time) (pgstore.Family, error)
}

// authStore is an auth.Store for one sign-in. It keeps the store's error, which auth drops.
type authStore struct {
	db  signInStore
	err error
}

func (s *authStore) UseNonce(ctx context.Context, nonceHash string, expiresAt time.Time) error {
	raw, err := hex.DecodeString(nonceHash)
	var hash pgstore.NonceHash
	if err != nil || len(raw) != len(hash) {
		return errors.New("app: malformed nonce hash")
	}
	copy(hash[:], raw)
	s.err = s.db.ConsumeNonce(ctx, hash, expiresAt)
	// ErrInvalid: the nonce expired after auth checked it, so the token is refused.
	if errors.Is(s.err, pgstore.ErrConditionLost) || errors.Is(s.err, pgstore.ErrInvalid) {
		return auth.ErrNonceUsed
	}
	return s.err
}

// FindOrCreateUser ignores auth's new id and time: the store makes its own, and records the user as seen.
func (s *authStore) FindOrCreateUser(ctx context.Context, googleKey, _ string, _ time.Time) (string, error) {
	user, err := s.db.FindOrCreateUser(ctx, googleKey)
	s.err = err
	if err != nil {
		return "", err
	}
	return user.ID, nil
}

func (s *authStore) CreateFamily(ctx context.Context, f auth.Family) error {
	_, s.err = s.db.CreateFamily(ctx, f.UserID, f.FamilyID, f.ExpiresAt)
	// The account was deleted since it was found: an ordinary refusal, and the app signs in again.
	if errors.Is(s.err, pgstore.ErrNotFound) {
		return auth.ErrAccountUnavailable
	}
	return s.err
}

// signer is the httpapi.SignerIn. Each call has its own store adapter, so no error is shared.
type signer struct {
	db      signInStore
	service func(auth.Store) (*auth.SignInService, error)
}

func (s *signer) SignIn(ctx context.Context, idToken string) (auth.Session, error) {
	adapter := &authStore{db: s.db}
	service, err := s.service(adapter)
	if err != nil {
		return auth.Session{}, err
	}
	session, err := service.SignIn(ctx, idToken)
	if err != nil && adapter.err != nil {
		err = &signInError{err, adapter.err}
	}
	return session, err
}

// identify returns the key of a Google account, having spent the token's nonce, and makes nothing.
func (s *signer) identify(ctx context.Context, idToken string) (string, error) {
	adapter := &authStore{db: s.db}
	service, err := s.service(adapter)
	if err != nil {
		return "", err
	}
	key, err := service.Identify(ctx, idToken)
	if err != nil && adapter.err != nil {
		err = &signInError{err, adapter.err}
	}
	return key, err
}

// signInError matches both auth's error and the store error behind it; its text is auth's.
type signInError struct{ auth, store error }

func (e *signInError) Error() string   { return e.auth.Error() }
func (e *signInError) Unwrap() []error { return []error{e.auth, e.store} }

// resultWriter is what uploads need of *pgstore.Store.
type resultWriter interface {
	PutNew(ctx context.Context, userID string, receivedAt time.Time, batch []pgstore.Result) ([]string, error)
}

// resultStore is a results.Store.
type resultStore struct{ db resultWriter }

func (s resultStore) PutNew(ctx context.Context, userID string, receivedAt time.Time, batch []results.Result) ([]string, error) {
	converted := make([]pgstore.Result, len(batch))
	for i, r := range batch {
		exercises := make([]pgstore.Exercise, len(r.Exercises))
		for j, e := range r.Exercises {
			exercises[j] = pgstore.Exercise(e)
		}
		converted[i] = pgstore.Result{
			ResultID: r.ResultID, SessionID: r.SessionID, ProgrammeID: r.ProgrammeID,
			StartedAtEpochMs: r.StartedAtEpochMs, FinishedAtEpochMs: r.FinishedAtEpochMs,
			ActiveSeconds: r.ActiveSeconds, Completed: r.Completed, Activity: string(r.Activity), Exercises: exercises,
		}
	}
	existing, err := s.db.PutNew(ctx, userID, receivedAt, converted)
	if errors.Is(err, pgstore.ErrUserNotActive) {
		return nil, results.ErrUserNotActive
	}
	if full, ok := errors.AsType[*pgstore.FullError](err); ok {
		return nil, &results.FullError{IDs: full.IDs}
	}
	if late, ok := errors.AsType[*pgstore.DailyLimitError](err); ok {
		return nil, &results.DailyLimitError{RetryAfter: late.RetryAfter}
	}
	return existing, err
}
