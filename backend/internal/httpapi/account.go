package httpapi

// Every account_gone is decided here: the app drops an account's queued results on it, so it needs
// positive evidence.

import (
	"context"
	"errors"

	"github.com/dodgymike/elastic-trainer/backend/internal/auth"
	"github.com/dodgymike/elastic-trainer/backend/internal/store"
)

// accountRefusal judges the result of a GetUser call: nil for an active account, else the reply.
func (a *api) accountRefusal(ctx context.Context, userID string, user store.User, err error) error {
	switch {
	case errors.Is(err, store.ErrNotFound):
		// A missing profile is gone only if there is a record that the account was deleted.
		deleted, err := a.services.Deletions.IsDeleted(ctx, userID)
		switch {
		case err != nil:
			return unavailable(err)
		case deleted:
			return errAccountGone
		}
		return errUnauthorized
	case err != nil:
		return unavailable(err)
	case user.Status == store.StatusDeleting:
		return errAccountGone
	case user.Status != store.StatusActive:
		return errUnauthorized
	}
	return nil
}

// refuse decides every refusal after token verification, looking at the user first: deletion removes
// families before the profile. It never returns nil.
func (a *api) refuse(ctx context.Context, userID string) error {
	user, err := a.services.Accounts.GetUser(ctx, userID)
	if refusal := a.accountRefusal(ctx, userID, user, err); refusal != nil {
		return refusal
	}
	return errUnauthorized
}

// signInRefusal is the reply to a failed sign-in.
func signInRefusal(err error) error {
	switch {
	case errors.Is(err, auth.ErrBadToken):
		return errUnauthorized
	case errors.Is(err, auth.ErrAccountUnavailable):
		if errors.Is(err, store.ErrUserDeleting) {
			return errAccountGone
		}
		return errUnauthorized
	}
	return unavailable(err)
}
