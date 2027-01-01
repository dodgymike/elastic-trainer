package app

import (
	"context"
	"errors"
	"net/url"

	"github.com/dodgymike/elastic-trainer/backend/internal/auth"
	"github.com/dodgymike/elastic-trainer/backend/internal/httpapi"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
	"github.com/dodgymike/elastic-trainer/backend/internal/results"
)

// webStore is what the website's sessions need of *pgstore.Store.
type webStore interface {
	CreateWebSession(ctx context.Context, googleKey string, session pgstore.WebSessionHash, replaced *pgstore.WebSessionHash) error
	UseWebSession(ctx context.Context, session pgstore.WebSessionHash) (string, error)
	EndWebSession(ctx context.Context, session pgstore.WebSessionHash) error
}

// webSessions is the httpapi.WebSessions. Ids become hashes here, so the store never sees one.
type webSessions struct {
	signIn *signer
	db     webStore
}

func (w *webSessions) SignIn(ctx context.Context, idToken, replaced string) (string, error) {
	googleKey, err := w.signIn.identify(ctx, idToken)
	if err != nil {
		return "", err
	}
	id, hash, err := auth.NewWebSessionID(nil)
	if err != nil {
		return "", err
	}
	// A cookie that is not one of our ids names no session.
	var old *pgstore.WebSessionHash
	if h, ok := auth.WebSessionHash(replaced); ok {
		old = new(pgstore.WebSessionHash(h))
	}
	if err := w.db.CreateWebSession(ctx, googleKey, hash, old); errors.Is(err, pgstore.ErrNotFound) {
		return "", httpapi.ErrNoAccount
	} else if err != nil {
		return "", err
	}
	return id, nil
}

func (w *webSessions) Use(ctx context.Context, id string) (string, error) {
	hash, ok := auth.WebSessionHash(id)
	if !ok {
		return "", pgstore.ErrNotFound
	}
	return w.db.UseWebSession(ctx, hash)
}

func (w *webSessions) End(ctx context.Context, id string) error {
	hash, ok := auth.WebSessionHash(id)
	if !ok {
		return nil
	}
	if err := w.db.EndWebSession(ctx, hash); !errors.Is(err, pgstore.ErrNotFound) {
		return err
	}
	return nil
}

// resultReader is what the website's reads need of *pgstore.Store.
type resultReader interface {
	ListResults(ctx context.Context, userID string, q pgstore.ResultQuery) ([]pgstore.Result, bool, error)
}

// webResults is the httpapi.WebResults.
type webResults struct{ db resultReader }

func (w webResults) ListResults(ctx context.Context, userID string, q pgstore.ResultQuery) ([]results.Result, bool, error) {
	stored, more, err := w.db.ListResults(ctx, userID, q)
	if err != nil {
		return nil, false, err
	}
	page := make([]results.Result, len(stored))
	for i, r := range stored {
		exercises := make([]results.Exercise, len(r.Exercises))
		for j, e := range r.Exercises {
			exercises[j] = results.Exercise(e)
		}
		page[i] = results.Result{
			ResultID: r.ResultID, SessionID: r.SessionID, ProgrammeID: r.ProgrammeID,
			StartedAtEpochMs: r.StartedAtEpochMs, FinishedAtEpochMs: r.FinishedAtEpochMs,
			ActiveSeconds: r.ActiveSeconds, Completed: r.Completed, Activity: results.Activity(r.Activity), Exercises: exercises,
		}
	}
	return page, more, nil
}

// validOrigin accepts "" (no website) and an https origin as a browser writes it: lower case, no path.
func validOrigin(origin string) bool {
	if origin == "" {
		return true
	}
	u, err := url.Parse(origin)
	if err != nil || u.Scheme != "https" || u.Hostname() == "" || origin != "https://"+u.Host {
		return false
	}
	for _, c := range []byte(u.Host) {
		if (c < 'a' || c > 'z') && (c < '0' || c > '9') && c != '.' && c != '-' && c != ':' {
			return false
		}
	}
	return true
}
