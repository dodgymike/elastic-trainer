package httpapi

import (
	"context"
	"errors"
	"net/http"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/auth"
	"github.com/dodgymike/elastic-trainer/backend/internal/results"
	"github.com/dodgymike/elastic-trainer/backend/internal/store"
)

// NonceIssuer is implemented by *auth.Nonces.
type NonceIssuer interface {
	Issue(ctx context.Context) (string, time.Duration, error)
}

// SignerIn is implemented by the service's sign-in adapter. Its errors match auth's sentinels and, where
// the store caused them, the store's.
type SignerIn interface {
	SignIn(ctx context.Context, idToken string) (auth.Session, error)
}

// TokenVerifier is implemented by *auth.AccessTokenVerifier.
type TokenVerifier interface {
	Verify(token string) (auth.AccessClaims, error)
}

// AccountStore is what signed-in requests need of *store.Store.
type AccountStore interface {
	GetFamily(ctx context.Context, userID, familyID string) (store.Family, error)
	MarkFamilyUsed(ctx context.Context, userID, familyID string, generation int64) error
	GetUser(ctx context.Context, userID string) (store.User, error)
	IncrementRate(ctx context.Context, userID string) (int64, error)
	TouchLastSeen(ctx context.Context, u store.User) error
}

// DeletionChecker reports whether there is a deletion record for a user.
type DeletionChecker interface {
	IsDeleted(ctx context.Context, userID string) (bool, error)
}

// Services is what the routes use. Every field is required by the routes that need it.
type Services struct {
	Nonces    NonceIssuer
	SignIn    SignerIn
	Tokens    TokenVerifier
	Accounts  AccountStore
	Deletions DeletionChecker
	Results   results.Store // reports a user that is not active as results.ErrUserNotActive
	Clock     func() time.Time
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
	return response{http.StatusOK, sessionReply{
		s.AccessToken, int64(s.AccessTokenLifetime / time.Second), s.RefreshToken, s.UserID,
	}}, nil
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

func (a *api) upload(r *http.Request, user store.User) (response, error) {
	body, err := readBody(r)
	if errors.Is(err, errInvalidBody) {
		return response{}, errMalformedJSON
	}
	if err != nil {
		return response{}, err
	}
	now := a.services.Clock()
	batch, err := results.Parse(body, now)
	if refused, ok := errors.AsType[*results.RequestError](err); ok {
		return response{}, &apiError{http.StatusBadRequest, string(refused.Code), errInvalidBody.message}
	}
	if err != nil {
		return response{}, err
	}
	recorder := &recordingStore{Store: a.services.Results}
	reply, err := results.Upload(r.Context(), recorder, user.ID, now, batch)
	switch {
	case errors.Is(err, results.ErrUserNotActive):
		return response{}, a.refuse(r.Context(), user.ID)
	case err != nil:
		return response{}, unavailable(recorder.err)
	}
	return response{http.StatusOK, reply}, nil
}
