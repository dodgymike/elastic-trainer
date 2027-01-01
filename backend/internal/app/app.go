// Package app joins pgstore, auth, session, results and httpapi into the service that both entry points serve.
package app

import (
	"errors"
	"log/slog"
	"net/http"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/auth"
	"github.com/dodgymike/elastic-trainer/backend/internal/httpapi"
	"github.com/dodgymike/elastic-trainer/backend/internal/session"
)

// Store is what the service needs of its storage; *pgstore.Store is one.
type Store interface {
	signInStore
	httpapi.AccountStore
	resultWriter
	httpapi.ProgressStore
	session.Store
}

// Config is what the service is built from. Every field is required.
type Config struct {
	Log            *slog.Logger
	Store          Store       // built with the same Clock
	Signer         auth.Signer // access tokens
	MAC            auth.MAC    // nonces and refresh tokens
	AccountMAC     auth.MAC    // keys users by their Google account
	GoogleClientID string
	Issuer         string            // of our access tokens
	Audience       string            // of our access tokens
	Transport      http.RoundTripper // fetches Google's keys
	Clock          func() time.Time
}

// New builds the service handler.
func New(c Config) (http.Handler, error) {
	switch {
	case c.Log == nil:
		return nil, errors.New("app: logger is required")
	case c.Store == nil:
		return nil, errors.New("app: store is required")
	case c.Clock == nil:
		return nil, errors.New("app: clock is required")
	}
	keys, err := auth.NewMACKeys(c.MAC)
	if err != nil {
		return nil, err
	}
	nonces, err := auth.NewNonces(keys, c.Clock, nil)
	if err != nil {
		return nil, err
	}
	google, err := auth.NewGoogleVerifier(c.GoogleClientID, c.Transport, c.Clock)
	if err != nil {
		return nil, err
	}
	issuer, err := auth.NewAccessTokenIssuer(c.Signer, c.Issuer, c.Audience, c.Clock)
	if err != nil {
		return nil, err
	}
	verifier, err := auth.NewAccessTokenVerifier(c.Issuer, c.Audience, c.Clock, c.Signer.PublicKey())
	if err != nil {
		return nil, err
	}
	sessions, err := session.New(keys, issuer, c.Store, c.Clock)
	if err != nil {
		return nil, err
	}
	signIn := &signer{c.Store, func(s auth.Store) (*auth.SignInService, error) {
		return auth.NewSignInService(google, nonces, issuer, keys, c.AccountMAC, s, c.Clock, nil)
	}}
	// Built once here only to report a missing dependency at start-up.
	if _, err := signIn.service(&authStore{db: c.Store}); err != nil {
		return nil, err
	}
	return httpapi.New(c.Log, httpapi.Services{
		Nonces:   nonces,
		SignIn:   signIn,
		Tokens:   verifier,
		Sessions: sessions,
		Accounts: c.Store,
		Results:  resultStore{c.Store},
		Progress: c.Store,
		Clock:    c.Clock,
	}), nil
}
