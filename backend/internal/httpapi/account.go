package httpapi

// Every account_gone is decided here: the app drops an account's queued results on it, so it needs
// positive evidence.

import (
	"context"
	"errors"

	"github.com/dodgymike/elastic-trainer/backend/internal/auth"
	"github.com/dodgymike/elastic-trainer/backend/internal/session"
)

// refuse decides every refusal of a signed-in call once its access token has verified (a bad token is
// refused without it). Only a deletion record makes it account_gone. It never returns nil.
func (a *api) refuse(ctx context.Context, userID string) error {
	deleted, err := a.services.Accounts.IsDeleted(ctx, userID)
	switch {
	case err != nil:
		return unavailable(err)
	case deleted:
		return errAccountGone
	}
	return errUnauthorized
}

// signInRefusal is the reply to a failed sign-in. It is never account_gone: a user who vanished part
// way is auth.ErrAccountUnavailable, an ordinary 401, and the app tries again.
func signInRefusal(err error) error {
	if errors.Is(err, auth.ErrBadToken) || errors.Is(err, auth.ErrAccountUnavailable) {
		return errUnauthorized
	}
	return unavailable(err)
}

// refreshRefusal is the reply to a failed refresh. package session has already read the deletion record.
func refreshRefusal(err error) error {
	switch {
	case errors.Is(err, session.ErrSignedOut):
		return errUnauthorized
	case errors.Is(err, session.ErrAccountGone):
		return errAccountGone
	}
	return unavailable(err)
}
