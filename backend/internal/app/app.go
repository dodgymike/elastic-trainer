// Package app joins store, auth, results and httpapi into the service that both entry points serve.
package app

import (
	"context"
	"errors"
	"log/slog"
	"net/http"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/auth"
	"github.com/dodgymike/elastic-trainer/backend/internal/httpapi"
)

// Store is what the service needs of its storage; *store.Store is one.
type Store interface {
	signInStore
	httpapi.AccountStore
	resultWriter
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
	Deletions      httpapi.DeletionChecker
}

// NoDeletionRecords is a stand-in until the store can look up deletion records: it always answers false,
// so a deleted account with no profile gets an ordinary 401, not account_gone.
type NoDeletionRecords struct{}

// IsDeleted always reports false.
func (NoDeletionRecords) IsDeleted(context.Context, string) (bool, error) { return false, nil }

// New builds the service handler.
func New(c Config) (http.Handler, error) {
	switch {
	case c.Log == nil:
		return nil, errors.New("app: logger is required")
	case c.Store == nil:
		return nil, errors.New("app: store is required")
	case c.Clock == nil:
		return nil, errors.New("app: clock is required")
	case c.Deletions == nil:
		return nil, errors.New("app: deletion checker is required")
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
	signIn := &signer{c.Store, func(s auth.Store) (*auth.SignInService, error) {
		return auth.NewSignInService(google, nonces, issuer, keys, c.AccountMAC, s, c.Clock, nil)
	}}
	// Built once here only to report a missing dependency at start-up.
	if _, err := signIn.service(&authStore{db: c.Store}); err != nil {
		return nil, err
	}
	return httpapi.New(c.Log, httpapi.Services{
		Nonces:    nonces,
		SignIn:    signIn,
		Tokens:    verifier,
		Accounts:  c.Store,
		Deletions: c.Deletions,
		Results:   resultStore{c.Store},
		Clock:     c.Clock,
	}), nil
}
