// Package session rotates refresh tokens (DESIGN.md section 3) and ends sessions. It does no logging.
// ErrSignedOut and ErrAccountGone are bare; an ErrUnavailable carries its cause for the caller's log.
//
// Refresh reads the family, signs the new pair, then advances, so a failed signature changes nothing.
// A lost reply before the advance changes nothing. If the advance's reply or our own reply is lost, the
// old token is now the previous one and gets the same refresh token again while the new pair is unused,
// for previousWindow after the advance.
// Advancing resets "used" and makes the generation before last "older", which covers the refresh half of
// rule e. Revoking after a read is safe because generation, used and time only move forward; if the revoke's
// reply is lost, the next attempt finds no live family and is refused.
//
// Repeating the refresh token does not look up the account: deleting one writes its deletion record and
// removes the user and every family in one transaction, so a family just read had a live account. Only
// the deletion record makes a refusal ErrAccountGone.
//
// If the current MAC key has changed since, the token repeated for a generation is made with the current
// key: different text, equally valid, and the old text works until its key is retired.
package session

import (
	"context"
	"errors"
	"fmt"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/auth"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
)

var (
	// ErrSignedOut means the refresh token is refused.
	ErrSignedOut = errors.New("signed out")
	// ErrAccountGone means the account has been deleted.
	ErrAccountGone = errors.New("account gone")
	// ErrUnavailable means nothing could be decided or finished; the caller may retry.
	ErrUnavailable = errors.New("try again")
)

// unavailableError is an ErrUnavailable with its cause. Its text is the sentinel's, so it quotes nothing.
type unavailableError struct{ cause error }

func (e *unavailableError) Error() string        { return ErrUnavailable.Error() }
func (e *unavailableError) Is(target error) bool { return target == ErrUnavailable }
func (e *unavailableError) Unwrap() error        { return e.cause }

func unavailable(cause error) error { return &unavailableError{cause} }

// previousWindow is how long after an advance the previous generation still gets the new pair, the last
// second included. Later it is a reuse.
const previousWindow = 48 * time.Hour

// oldIdleLifetime is how far ahead the build before advanced_at set the expiry with each advance. It describes
// rows already written, so it does not follow auth.RefreshIdleLifetime.
const oldIdleLifetime = 60 * 24 * time.Hour

// maxAttempts bounds how often Refresh starts over after losing a race.
const maxAttempts = 3

// Store is what refresh and logout need from storage; errors are those of package pgstore.
type Store interface {
	GetFamily(ctx context.Context, userID, familyID string) (pgstore.Family, error)
	AdvanceFamily(ctx context.Context, userID, familyID string, expectedGeneration int64, newExpiresAt time.Time) error
	RevokeFamily(ctx context.Context, userID, familyID string) error
	// IsDeleted reports whether a deletion record exists for the user.
	IsDeleted(ctx context.Context, userID string) (bool, error)
}

// Service refreshes and ends sessions.
type Service struct {
	keys   *auth.MACKeys
	access *auth.AccessTokenIssuer
	store  Store
	clock  func() time.Time
}

// New requires every dependency.
func New(keys *auth.MACKeys, access *auth.AccessTokenIssuer, store Store, clock func() time.Time) (*Service, error) {
	switch {
	case keys == nil:
		return nil, nilDependency("MAC keys")
	case access == nil:
		return nil, nilDependency("access token issuer")
	case store == nil:
		return nil, nilDependency("store")
	case clock == nil:
		return nil, nilDependency("clock")
	}
	return &Service{keys, access, store, clock}, nil
}

func nilDependency(name string) error { return fmt.Errorf("session: %s is required", name) }

// Refresh applies the rotation rules. Its error matches ErrSignedOut, ErrAccountGone or ErrUnavailable.
func (s *Service) Refresh(ctx context.Context, refreshToken string) (auth.Session, error) {
	claims, err := auth.VerifyRefreshToken(ctx, s.keys, refreshToken)
	switch {
	case errors.Is(err, auth.ErrBadToken):
		return auth.Session{}, ErrSignedOut
	case err != nil:
		return auth.Session{}, unavailable(err)
	}
	userID, familyID := claims.UserID, claims.FamilyID

	for range maxAttempts {
		family, err := s.store.GetFamily(ctx, userID, familyID)
		switch {
		case errors.Is(err, pgstore.ErrInvalid): // an id we never issue
			return auth.Session{}, ErrSignedOut
		case errors.Is(err, pgstore.ErrNotFound):
			return auth.Session{}, s.refuse(ctx, userID)
		case err != nil:
			return auth.Session{}, unavailable(err)
		}
		now, end := s.clock(), family.CreatedAt.Add(auth.SessionLifetime)
		if end.Unix() <= now.Unix() { // in whole seconds, as the store compares them
			return auth.Session{}, s.refuse(ctx, userID)
		}

		switch {
		case claims.Generation == family.Generation && family.Generation < auth.MaxGeneration:
			next, err := s.sign(ctx, userID, familyID, family.Generation+1)
			if err != nil {
				return auth.Session{}, err
			}
			expires := now.Add(auth.RefreshIdleLifetime)
			if end.Before(expires) {
				expires = end
			}
			err = s.store.AdvanceFamily(ctx, userID, familyID, family.Generation, expires)
			switch {
			case err == nil:
				return next, nil
			case errors.Is(err, pgstore.ErrConditionLost):
				continue // read again: it may have been this call's own write
			case errors.Is(err, pgstore.ErrNotFound):
				return auth.Session{}, s.refuse(ctx, userID)
			}
			return auth.Session{}, unavailable(err)

		case claims.Generation == family.Generation-1 && !family.Used && inWindow(family, now):
			return s.sign(ctx, userID, familyID, family.Generation)

		default: // reused, too late, older, ahead of the record, or out of generations
			err := s.store.RevokeFamily(ctx, userID, familyID)
			if err != nil && !errors.Is(err, pgstore.ErrNotFound) {
				return auth.Session{}, unavailable(err)
			}
			return auth.Session{}, s.refuse(ctx, userID)
		}
	}
	return auth.Session{}, unavailable(pgstore.ErrConditionLost) // every attempt lost its race
}

// inWindow compares whole seconds, as the store keeps them. A few seconds between the clocks of two functions
// move the end of the window by as much.
func inWindow(f pgstore.Family, now time.Time) bool {
	advanced := f.AdvancedAt
	// A build from before AdvancedAt does not move it, but its advance leaves the expiry this far ahead.
	if t := f.ExpiresAt.Add(-oldIdleLifetime); t.After(advanced) {
		advanced = t
	}
	return now.Unix()-advanced.Unix() <= int64(previousWindow/time.Second)
}

// Logout revokes the token's family at any generation. Its only error matches ErrUnavailable.
func (s *Service) Logout(ctx context.Context, refreshToken string) error {
	claims, err := auth.VerifyRefreshToken(ctx, s.keys, refreshToken)
	switch {
	case errors.Is(err, auth.ErrBadToken):
		return nil
	case err != nil:
		return unavailable(err)
	}
	err = s.store.RevokeFamily(ctx, claims.UserID, claims.FamilyID)
	// ErrInvalid is an id we never issue, so there is no such family.
	if err == nil || errors.Is(err, pgstore.ErrNotFound) || errors.Is(err, pgstore.ErrInvalid) {
		return nil
	}
	return unavailable(err)
}

// sign makes the pair for one generation. Its only error matches ErrUnavailable.
func (s *Service) sign(ctx context.Context, userID, familyID string, generation int64) (auth.Session, error) {
	access, lifetime, err := s.access.Mint(ctx, userID, familyID, generation)
	if err != nil {
		return auth.Session{}, unavailable(err)
	}
	refresh, err := auth.EncodeRefreshToken(ctx, s.keys, userID, familyID, generation)
	if err != nil {
		return auth.Session{}, unavailable(err)
	}
	return auth.Session{AccessToken: access, AccessTokenLifetime: lifetime, RefreshToken: refresh, UserID: userID}, nil
}

// refuse picks the refusal for a verified token's user.
func (s *Service) refuse(ctx context.Context, userID string) error {
	deleted, err := s.store.IsDeleted(ctx, userID)
	switch {
	case err != nil:
		return unavailable(err)
	case deleted:
		return ErrAccountGone
	}
	return ErrSignedOut
}
