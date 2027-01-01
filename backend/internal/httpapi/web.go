package httpapi

// The website's routes. They take only the session cookie, and no other route takes it. No reply here is
// account_gone: to the website a deleted account is an ordinary 401.

import (
	"context"
	"errors"
	"net/http"
	"strings"

	"github.com/dodgymike/elastic-trainer/backend/internal/auth"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
	"github.com/dodgymike/elastic-trainer/backend/internal/results"
)

// WebSessions is the website's sign-in. Its session ids are secrets.
type WebSessions interface {
	// SignIn starts a session for an account that exists, and ends the one replaced names, if any. Without an
	// account it is ErrNoAccount; a bad ID token is auth.ErrBadToken.
	SignIn(ctx context.Context, idToken, replaced string) (sessionID string, err error)
	// Use returns the user of a live session, and pgstore.ErrNotFound for anything else.
	Use(ctx context.Context, sessionID string) (userID string, err error)
	// End ends a session. One that doesn't exist is not an error.
	End(ctx context.Context, sessionID string) error
}

// WebResults reads an account's results a page at a time.
type WebResults interface {
	ListResults(ctx context.Context, userID string, q pgstore.ResultQuery) (page []results.Result, more bool, err error)
}

// WebProgress reads an account's days done. An account without any has an empty list.
type WebProgress interface {
	GetProgress(ctx context.Context, userID string) ([]pgstore.Programme, error)
}

// Cursors is implemented by *auth.Cursors.
type Cursors interface {
	Encode(ctx context.Context, scope auth.CursorScope, position auth.CursorPosition) (string, error)
	Decode(ctx context.Context, scope auth.CursorScope, cursor string) (auth.CursorPosition, error)
}

// Web is what the website's routes use. Without an Origin there are no such routes, and nothing else is needed.
type Web struct {
	Origin   string // the website's, exactly as browsers send it
	Sessions WebSessions
	Results  WebResults
	Cursors  Cursors
	Progress WebProgress
}

// ErrNoAccount means that a Google account has no account here. Only the app makes them.
var ErrNoAccount = errors.New("httpapi: no account")

const (
	webCookie = "__Host-et_web"
	// No Domain and no lifetime: the cookie stays on this host and ends with the browser session at the latest.
	webCookieAttributes = "; HttpOnly; Secure; SameSite=Strict; Path=/"
)

var (
	errBadOrigin    = &apiError{http.StatusForbidden, "bad_origin", "this origin is not allowed"}
	errInvalidToken = &apiError{http.StatusUnauthorized, "invalid_token", "sign in with Google again"}
	errNoAccount    = &apiError{http.StatusForbidden, "no_account", "sign in with the app first"}
)

// setCookie is the body of a 204 that sets a cookie. It is sent as the header's value, and never as a body.
type setCookie string

// webRoutes are the routes under /v1/web/. A read is webSignedIn(handler); a call that changes something goes
// through fromSite first.
func (a *api) webRoutes() routeTable {
	return routeTable{
		"/v1/web/session": {
			http.MethodPost:   a.fromSite(a.webSignIn),
			http.MethodGet:    a.webSignedIn(webSession),
			http.MethodDelete: a.fromSite(a.webSignOut),
		},
		"/v1/web/results":  {http.MethodGet: a.webSignedIn(a.webResults)},
		"/v1/web/progress": {http.MethodGet: a.webSignedIn(a.webProgress)},
	}
}

// fromSite lets a call through only from the website's own pages, and looks at nothing else before that.
func (a *api) fromSite(next handlerFunc) handlerFunc {
	return func(r *http.Request) (response, error) {
		if origin := r.Header.Values("Origin"); len(origin) != 1 || origin[0] != a.services.Web.Origin {
			return response{}, errBadOrigin
		}
		if !isJSONContentType(r.Header.Values("Content-Type")) {
			return response{}, errContentType
		}
		return next(r)
	}
}

// sessionCookie returns the session id, "" if there is none, and false if the cookie is there more than once.
// It reads the header itself because net/http drops cookies that it finds malformed. Only spaces and tabs are
// trimmed: a browser guards the __Host- prefix only in a name that is exactly ours.
func sessionCookie(r *http.Request) (id string, ok bool) {
	found := 0
	for _, header := range r.Header.Values("Cookie") {
		for pair := range strings.SplitSeq(header, ";") {
			name, value, _ := strings.Cut(pair, "=")
			if strings.Trim(name, " \t") == webCookie {
				found++
				id = strings.Trim(value, " \t")
			}
		}
	}
	return id, found <= 1
}

// webHandler serves a request with a live session.
type webHandler func(r *http.Request, userID string) (response, error)

// webSignedIn checks the session cookie before next, and counts the request with the account's others.
func (a *api) webSignedIn(next webHandler) handlerFunc {
	return func(r *http.Request) (response, error) {
		// SameSite still sends the cookie from sibling subdomains, whose pages could use up the account's requests.
		if site := r.Header.Values("Sec-Fetch-Site"); len(site) > 0 && (len(site) != 1 || site[0] != "same-origin") {
			return response{}, errBadOrigin
		}
		id, ok := sessionCookie(r)
		if !ok || id == "" {
			return response{}, errUnauthorized
		}
		userID, err := a.services.Web.Sessions.Use(r.Context(), id)
		if err != nil {
			return response{}, webRefusal(err)
		}
		count, err := a.services.Accounts.IncrementRate(r.Context(), userID)
		if err != nil {
			return response{}, webRefusal(err)
		}
		if err := a.overLimit(count); err != nil {
			return response{}, err
		}
		return next(r, userID)
	}
}

// webRefusal is the reply when a session or its account could not be read: a plain 401 when there is none.
func webRefusal(err error) error {
	if errors.Is(err, pgstore.ErrNotFound) {
		return errUnauthorized
	}
	return unavailable(err)
}

func (a *api) webSignIn(r *http.Request) (response, error) {
	replaced, ok := sessionCookie(r)
	if !ok {
		return response{}, errUnauthorized
	}
	in, err := readJSON[signInRequest](r)
	if err != nil {
		return response{}, err
	}
	id, err := a.services.Web.Sessions.SignIn(r.Context(), in.IDToken, replaced)
	switch {
	case errors.Is(err, auth.ErrBadToken):
		return response{}, errInvalidToken
	case errors.Is(err, ErrNoAccount):
		return response{}, errNoAccount
	case err != nil:
		return response{}, unavailable(err)
	}
	return response{http.StatusNoContent, setCookie(webCookie + "=" + id + webCookieAttributes)}, nil
}

type webSessionReply struct {
	SignedIn bool `json:"signedIn"`
}

func webSession(*http.Request, string) (response, error) {
	return response{http.StatusOK, webSessionReply{true}}, nil
}

// webSignOut ignores any request body. Like the app's logout it succeeds without a live session, and is not
// counted, so that signing out always works. On a 503 the cookie stays, so that the page can try again.
func (a *api) webSignOut(r *http.Request) (response, error) {
	id, ok := sessionCookie(r)
	if !ok {
		return response{}, errUnauthorized
	}
	if id != "" {
		if err := a.services.Web.Sessions.End(r.Context(), id); err != nil {
			return response{}, unavailable(err)
		}
	}
	return response{http.StatusNoContent, setCookie(webCookie + "=" + webCookieAttributes + "; Max-Age=0")}, nil
}
