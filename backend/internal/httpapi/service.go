package httpapi

import (
	"context"
	"errors"
	"net/http"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/auth"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
	"github.com/dodgymike/elastic-trainer/backend/internal/results"
)

// NonceIssuer is implemented by *auth.Nonces.
type NonceIssuer interface {
	Issue(ctx context.Context) (string, time.Duration, error)
}

// SignerIn is implemented by the service's sign-in adapter. Its errors match auth's sentinels and, where
// the store caused them, the store's. No sign-in error is answered with account_gone.
type SignerIn interface {
	SignIn(ctx context.Context, idToken string) (auth.Session, error)
}

// TokenVerifier is implemented by *auth.AccessTokenVerifier.
type TokenVerifier interface {
	Verify(token string) (auth.AccessClaims, error)
}

// AccountStore is what signed-in requests need of *pgstore.Store.
type AccountStore interface {
	GetFamily(ctx context.Context, userID, familyID string) (pgstore.Family, error)
	MarkFamilyUsed(ctx context.Context, userID, familyID string, generation int64) error
	GetUser(ctx context.Context, userID string) (pgstore.User, error)
	IncrementRate(ctx context.Context, userID string) (int64, error)
	TouchLastSeen(ctx context.Context, u pgstore.User) error
	// IsDeleted reports whether there is a deletion record for the user.
	IsDeleted(ctx context.Context, userID string) (bool, error)
	DeleteUser(ctx context.Context, userID string) error
}

// Sessions is implemented by *session.Service.
type Sessions interface {
	Refresh(ctx context.Context, refreshToken string) (auth.Session, error)
	Logout(ctx context.Context, refreshToken string) error
}

// ProgressStore is what the days-done routes need of *pgstore.Store.
type ProgressStore interface {
	ApplyDayChanges(ctx context.Context, userID, programmeID string, changes []pgstore.DayChange) (applied int64, err error)
	ClearProgress(ctx context.Context, userID, programmeID string, clearedAtEpochMs int64) error
}

// Services is what the routes use. Every field is required by the routes that need it.
type Services struct {
	Nonces   NonceIssuer
	SignIn   SignerIn
	Tokens   TokenVerifier
	Sessions Sessions
	Accounts AccountStore
	Results  results.Store // reports a user that does not exist as results.ErrUserNotActive
	Progress ProgressStore
	Clock    func() time.Time
	Web      Web // its zero value leaves the website's routes out
}

type nonceReply struct {
	Nonce     string `json:"nonce"`
	ExpiresIn int64  `json:"expiresIn"` // seconds
}

// nonce ignores any request body.
func (a *api) nonce(r *http.Request) (response, error) {
	nonce, lifetime, err := a.services.Nonces.Issue(r.Context())
	if err != nil {
		return response{}, unavailable(err)
	}
	return response{http.StatusOK, nonceReply{nonce, int64(lifetime / time.Second)}}, nil
}

type signInRequest struct {
	IDToken string `json:"idToken"`
}

type sessionReply struct {
	AccessToken          string `json:"accessToken"`
	AccessTokenExpiresIn int64  `json:"accessTokenExpiresIn"` // seconds
	RefreshToken         string `json:"refreshToken"`
	UserID               string `json:"userId"`
}

func (a *api) signIn(r *http.Request) (response, error) {
	in, err := readJSON[signInRequest](r)
	if err != nil {
		return response{}, err
	}
	s, err := a.services.SignIn.SignIn(r.Context(), in.IDToken)
	if err != nil {
		return response{}, signInRefusal(err)
	}
	return sessionResponse(s), nil
}

func sessionResponse(s auth.Session) response {
	return response{http.StatusOK, sessionReply{
		s.AccessToken, int64(s.AccessTokenLifetime / time.Second), s.RefreshToken, s.UserID,
	}}
}

type refreshRequest struct {
	RefreshToken string `json:"refreshToken"`
}

func (a *api) refresh(r *http.Request) (response, error) {
	in, err := readJSON[refreshRequest](r)
	if err != nil {
		return response{}, err
	}
	s, err := a.services.Sessions.Refresh(r.Context(), in.RefreshToken)
	if err != nil {
		return response{}, refreshRefusal(err)
	}
	// The token has moved on, so the pair must reach the phone whatever this does.
	a.touch(r.Context(), pgstore.User{ID: s.UserID}, false)
	return sessionResponse(s), nil
}

func (a *api) logout(r *http.Request) (response, error) {
	in, err := readJSON[refreshRequest](r)
	if err != nil {
		return response{}, err
	}
	if err := a.services.Sessions.Logout(r.Context(), in.RefreshToken); err != nil {
		return response{}, unavailable(err)
	}
	return response{status: http.StatusNoContent}, nil
}

// deleteMe ignores any request body.
func (a *api) deleteMe(r *http.Request, user pgstore.User) (response, error) {
	// Not found: another request has just deleted it.
	if err := a.services.Accounts.DeleteUser(r.Context(), user.ID); err != nil && !errors.Is(err, pgstore.ErrNotFound) {
		return response{}, unavailable(err)
	}
	return response{status: http.StatusNoContent}, nil
}

// recordingStore keeps one request's store error, which results.Upload drops.
type recordingStore struct {
	results.Store
	err error
}

func (s *recordingStore) PutNew(ctx context.Context, userID string, receivedAt time.Time, batch []results.Result) ([]string, error) {
	existing, err := s.Store.PutNew(ctx, userID, receivedAt, batch)
	if err != nil {
		s.err = err
	}
	return existing, err
}

// parseBody reads the body and parses it with a parser of package results.
func parseBody[T any](r *http.Request, now time.Time, parse func([]byte, time.Time) (T, error)) (T, error) {
	var zero T
	body, err := readBody(r)
	if errors.Is(err, errInvalidBody) {
		return zero, errMalformedJSON
	}
	if err != nil {
		return zero, err
	}
	parsed, err := parse(body, now)
	if refused, ok := errors.AsType[*results.RequestError](err); ok {
		return zero, refusedRequest(refused.Code)
	}
	return parsed, err
}

func refusedRequest(code results.Code) error {
	return &apiError{http.StatusBadRequest, string(code), errInvalidBody.message}
}

func (a *api) upload(r *http.Request, user pgstore.User) (response, error) {
	now := a.services.Clock()
	batch, err := parseBody(r, now, results.Parse)
	if err != nil {
		return response{}, err
	}
	recorder := &recordingStore{Store: a.services.Results}
	reply, err := results.Upload(r.Context(), recorder, user.ID, now, batch)
	late, isLate := errors.AsType[*results.DailyLimitError](err)
	switch {
	case errors.Is(err, results.ErrUserNotActive):
		return response{}, a.refuse(r.Context(), user.ID)
	case errors.Is(err, results.ErrStorageFull):
		return response{}, errStorageFull
	case isLate:
		return response{}, rateLimited(late.RetryAfter)
	case err != nil:
		return response{}, unavailable(recorder.err)
	}
	return response{http.StatusOK, reply}, nil
}
