package httpapi

import (
	"context"
	"errors"
	"log/slog"
	"net/http"
	"strings"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
)

const (
	requestsPerMinute = 60              // each user's limit
	touchTimeout      = 2 * time.Second // of one last-seen write
)

// userHandler serves a signed-in request.
type userHandler func(r *http.Request, user pgstore.User) (response, error)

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
		if err := a.lookupError(ctx, userID, err); err != nil {
			return response{}, err
		}
		if !acceptable(claims.Generation, family) {
			return response{}, a.refuse(ctx, userID)
		}
		// The new pair is marked as used before the handler runs.
		if claims.Generation == family.Generation && !family.Used {
			err := accounts.MarkFamilyUsed(ctx, userID, claims.FamilyID, claims.Generation)
			switch {
			case errors.Is(err, pgstore.ErrConditionLost):
				family, err = accounts.GetFamily(ctx, userID, claims.FamilyID)
				if err := a.lookupError(ctx, userID, err); err != nil {
					return response{}, err
				}
				if !acceptable(claims.Generation, family) {
					return response{}, a.refuse(ctx, userID)
				}
				if claims.Generation == family.Generation && !family.Used {
					return response{}, unavailable(pgstore.ErrConditionLost)
				}
			default:
				if err := a.lookupError(ctx, userID, err); err != nil {
					return response{}, err
				}
			}
		}

		// Counted once the session is known to be good and its pair marked, and before anything else is read.
		count, err := accounts.IncrementRate(ctx, userID)
		if err := a.lookupError(ctx, userID, err); err != nil {
			return response{}, err
		}
		if err := a.overLimit(count); err != nil {
			return response{}, err
		}

		user, err := accounts.GetUser(ctx, userID)
		if err := a.lookupError(ctx, userID, err); err != nil {
			return response{}, err
		}
		return next(r, user)
	}
}

// overLimit is the 429 for a user's count of requests in this minute, or nil.
func (a *api) overLimit(count int64) error {
	if count <= requestsPerMinute {
		return nil
	}
	now := a.services.Clock()
	return rateLimited(now.Truncate(time.Minute).Add(time.Minute).Sub(now))
}

// seen records the use of the account before next. DELETE must not go through it.
func (a *api) seen(next userHandler) userHandler {
	return func(r *http.Request, user pgstore.User) (response, error) {
		if a.touch(r.Context(), user, true) {
			return response{}, a.refuse(r.Context(), user.ID)
		}
		return next(r, user)
	}
}

// touch is every last-seen write, with its own time limit. A failure is only logged, as the next request
// retries it and inactivity is judged over months. A caller that canRefuse is told of a vanished user instead.
func (a *api) touch(ctx context.Context, user pgstore.User, canRefuse bool) (vanished bool) {
	limited, cancel := context.WithTimeout(ctx, a.touchTimeout)
	defer cancel()
	switch err := a.services.Accounts.TouchLastSeen(limited, user); {
	case canRefuse && errors.Is(err, pgstore.ErrNotFound):
		return true
	case err != nil:
		id, _ := ctx.Value(requestIDKey{}).(string)
		a.log.LogAttrs(ctx, slog.LevelWarn, "last seen not updated",
			slog.String("request_id", id), slog.String("cause", safeCause(err)))
	}
	return false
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
func acceptable(generation int64, f pgstore.Family) bool {
	return generation <= f.Generation && generation >= f.Generation-1
}

// lookupError is nil, or the reply for a failed read or write of the account's rows.
func (a *api) lookupError(ctx context.Context, userID string, err error) error {
	switch {
	case err == nil:
		return nil
	case errors.Is(err, pgstore.ErrNotFound):
		return a.refuse(ctx, userID)
	}
	return unavailable(err)
}
