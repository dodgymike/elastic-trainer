package httpapi

import (
	"context"
	"errors"
	"log/slog"
	"net/http"
	"strings"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/store"
)

// requestsPerMinute is each user's limit.
const requestsPerMinute = 60

// userHandler serves a signed-in request.
type userHandler func(r *http.Request, user store.User) (response, error)

// signedIn checks the access token and the account before next. The order of the checks matters.
func (a *api) signedIn(next userHandler) handlerFunc {
	return func(r *http.Request) (response, error) {
		ctx, accounts := r.Context(), a.services.Accounts
		token, ok := bearerToken(r.Header.Values("Authorization"))
		if !ok {
			return response{}, errUnauthorized
		}
		claims, err := a.services.Tokens.Verify(token)
		if err != nil {
			return response{}, errUnauthorized
		}
		userID := claims.UserID

		family, err := accounts.GetFamily(ctx, userID, claims.FamilyID)
		if err := a.familyError(ctx, userID, err); err != nil {
			return response{}, err
		}
		if !acceptable(claims.Generation, family) {
			return response{}, a.refuse(ctx, userID)
		}
		// The new pair is marked as used before the handler runs.
		if claims.Generation == family.Generation && !family.Used {
			err := accounts.MarkFamilyUsed(ctx, userID, claims.FamilyID, claims.Generation)
			switch {
			case errors.Is(err, store.ErrConditionLost):
				family, err = accounts.GetFamily(ctx, userID, claims.FamilyID)
				if err := a.familyError(ctx, userID, err); err != nil {
					return response{}, err
				}
				if !acceptable(claims.Generation, family) {
					return response{}, a.refuse(ctx, userID)
				}
				if claims.Generation == family.Generation && !family.Used {
					return response{}, unavailable(store.ErrConditionLost)
				}
			default:
				if err := a.familyError(ctx, userID, err); err != nil {
					return response{}, err
				}
			}
		}

		user, err := accounts.GetUser(ctx, userID)
		if err := a.accountRefusal(ctx, userID, user, err); err != nil {
			return response{}, err
		}

		count, err := accounts.IncrementRate(ctx, userID)
		if err != nil {
			return response{}, unavailable(err)
		}
		if count > requestsPerMinute {
			now := a.services.Clock()
			return response{}, rateLimited(now.Truncate(time.Minute).Add(time.Minute).Sub(now))
		}

		switch err := accounts.TouchLastSeen(ctx, user); {
		case errors.Is(err, store.ErrUserDeleting), errors.Is(err, store.ErrNotFound):
			return response{}, a.refuse(ctx, userID)
		case err != nil:
			// The next request retries it, and inactivity is judged over months.
			id, _ := ctx.Value(requestIDKey{}).(string)
			a.log.LogAttrs(ctx, slog.LevelWarn, "last seen not updated",
				slog.String("request_id", id), slog.String("cause", safeCause(err)))
		}
		return next(r, user)
	}
}

// bearerToken accepts exactly one Authorization header with the Bearer scheme.
func bearerToken(values []string) (string, bool) {
	if len(values) != 1 {
		return "", false
	}
	scheme, token, found := strings.Cut(values[0], " ")
	return token, found && strings.EqualFold(scheme, "Bearer") && token != ""
}

// acceptable allows the family's current generation and the one before it.
func acceptable(generation int64, f store.Family) bool {
	return generation <= f.Generation && generation >= f.Generation-1
}

// familyError is nil, or the reply for a failed family operation.
func (a *api) familyError(ctx context.Context, userID string, err error) error {
	switch {
	case err == nil:
		return nil
	case errors.Is(err, store.ErrNotFound):
		return a.refuse(ctx, userID)
	}
	return unavailable(err)
}
