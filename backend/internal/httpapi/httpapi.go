// Package httpapi is the service's HTTP handler, shared by the Lambda and local entry points.
package httpapi

import (
	"context"
	"crypto/rand"
	"encoding/json/v2"
	"errors"
	"log/slog"
	"maps"
	"net/http"
	"slices"
	"strconv"
	"strings"
	"time"
)

// response is a handler's success: a 2xx status and a body to marshal, which a 204 leaves nil.
type response struct {
	status int
	body   any
}

// handlerFunc never sees the ResponseWriter, so a panic cannot leave a half-written reply.
type handlerFunc func(r *http.Request) (response, error)

// routeTable maps an exact wire path to its handlers by method. Only under progressPrefix does a path hold an id.
type routeTable map[string]map[string]handlerFunc

const progressPrefix = "/v1/progress/"

// match returns the table's own path for a wire path, or "" if it has none, and the id in it, still escaped.
func (t routeTable) match(path string) (route, programmeID string) {
	if rest, ok := strings.CutPrefix(path, progressPrefix); ok {
		id, action, _ := strings.Cut(rest, "/")
		path, programmeID = progressPrefix+"{programmeId}/"+action, id
	}
	if t[path] == nil {
		return "", ""
	}
	return path, programmeID
}

// apiError is an error whose code and message are safe to send to the client.
type apiError struct {
	status  int
	code    string
	message string
}

func (e *apiError) Error() string { return e.code }

// retryError adds the wait before retrying to an apiError; only a 429 reply sends it.
type retryError struct {
	*apiError
	retryAfter time.Duration
}

func (e *retryError) Unwrap() error { return e.apiError }

// rateLimited is the 429 error for a client that should retry after the given wait.
func rateLimited(retryAfter time.Duration) error {
	return &retryError{errRateLimited, retryAfter}
}

type errorBody struct {
	Error   string `json:"error"`
	Message string `json:"message"`
}

var (
	errNotFound         = &apiError{http.StatusNotFound, "not_found", "no such resource"}
	errMethodNotAllowed = &apiError{http.StatusMethodNotAllowed, "method_not_allowed", "method not allowed"}
	errInternal         = &apiError{http.StatusInternalServerError, "internal_error", "something went wrong"}
	errRateLimited      = &apiError{http.StatusTooManyRequests, "rate_limited", "too many requests"}
	errUnavailable      = &apiError{http.StatusServiceUnavailable, "unavailable", "try again later"}
	// Every ordinary 401 is this one, whatever the reason.
	errUnauthorized      = &apiError{http.StatusUnauthorized, "unauthorized", "sign in again"}
	errAccountGone       = &apiError{http.StatusUnauthorized, "account_gone", "this account no longer exists"}
	errMalformedJSON     = &apiError{http.StatusBadRequest, "malformed_json", "the request body is not valid"}
	errStorageFull       = &apiError{http.StatusForbidden, "storage_full", "this account cannot hold more results"}
	errTooManyProgrammes = &apiError{http.StatusForbidden, "too_many_programmes", "this account cannot hold more programmes"}
)

// retryUnavailable is the Retry-After of every 503, in seconds.
const retryUnavailable = "5"

type requestIDKey struct{}

// WithRequestID supplies a request id from a trusted entry point; never pass a client's value.
func WithRequestID(ctx context.Context, id string) context.Context {
	return context.WithValue(ctx, requestIDKey{}, id)
}

// RequestID returns the id given to WithRequestID, or "".
func RequestID(r *http.Request) string {
	id, _ := r.Context().Value(requestIDKey{}).(string)
	return id
}

type api struct {
	log          *slog.Logger
	services     Services
	routes       routeTable
	touchTimeout time.Duration // tests shorten it
}

// New returns the service handler. It writes one log line per request to log.
func New(log *slog.Logger, services Services) http.Handler {
	a := &api{log: log, services: services, touchTimeout: touchTimeout}
	a.routes = routeTable{
		"/v1/health": {http.MethodGet: health},
		// Without an access token.
		"/v1/auth/nonce":   {http.MethodPost: a.nonce},
		"/v1/auth/google":  {http.MethodPost: a.signIn},
		"/v1/auth/refresh": {http.MethodPost: a.refresh},
		"/v1/auth/logout":  {http.MethodPost: a.logout},
		// Signed in.
		"/v1/me":                                 {http.MethodDelete: a.signedIn(a.deleteMe)},
		"/v1/results":                            {http.MethodPost: a.signedIn(a.seen(a.upload))},
		progressPrefix + "{programmeId}/changes": {http.MethodPost: a.signedIn(a.seen(a.changeDays))},
		progressPrefix + "{programmeId}/clear":   {http.MethodPost: a.signedIn(a.seen(a.clearDays))},
	}
	// The website's. Without its origin they don't exist, so they answer 404.
	if services.Web.Origin != "" {
		maps.Copy(a.routes, a.webRoutes())
	}
	return a
}

func health(*http.Request) (response, error) {
	return response{http.StatusOK, map[string]string{"status": "ok"}}, nil
}

func (a *api) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	start := time.Now()
	id := RequestID(r)
	if id == "" {
		id = rand.Text()
		r = r.WithContext(WithRequestID(r.Context(), id))
	}

	// Only the table's own path is logged, never the client's.
	route, programmeID := a.routes.match(r.URL.EscapedPath())
	methods, known := a.routes[route]
	if !known {
		route = "unmatched"
	}
	r.SetPathValue("programmeId", programmeID)

	var handle handlerFunc
	switch h, ok := methods[r.Method]; {
	case !known:
		handle = fail(errNotFound)
	case !ok:
		w.Header().Set("Allow", strings.Join(slices.Sorted(maps.Keys(methods)), ", "))
		handle = fail(errMethodNotAllowed)
	default:
		handle = h
	}
	status, body, code, cause := render(w.Header(), handle, r)

	header := w.Header()
	if status != http.StatusNoContent {
		header.Set("Content-Type", "application/json")
	}
	header.Set("Cache-Control", "no-store")
	header.Set("X-Content-Type-Options", "nosniff")
	w.WriteHeader(status)
	_, _ = w.Write(body) // a failed write means the client has gone

	attrs := []slog.Attr{
		slog.String("request_id", id),
		slog.String("route", route),
		slog.Int("status", status),
		slog.Int64("duration_ms", time.Since(start).Milliseconds()),
	}
	if code != "" {
		attrs = append(attrs, slog.String("error_code", code))
	}
	if status >= http.StatusInternalServerError && cause != nil {
		attrs = append(attrs, slog.String("cause", safeCause(cause)))
	}
	a.log.LogAttrs(r.Context(), slog.LevelInfo, "request", attrs...)
}

func fail(err error) handlerFunc {
	return func(*http.Request) (response, error) { return response{}, err }
}

// render runs the handler and marshals its result; code is empty on success. cause is set only for a
// reply made by unavailable.
func render(header http.Header, handle handlerFunc, r *http.Request) (status int, body []byte, code string, cause error) {
	defer func() {
		// The panic value and stack are dropped: they may hold user data.
		if recover() != nil {
			status, body, code = renderError(header, errInternal)
			cause = nil
		}
	}()
	res, err := handle(r)
	if cookie, ok := res.body.(setCookie); ok {
		// In any other reply the cookie would be lost, or sent as JSON.
		if err != nil || res.status != http.StatusNoContent {
			status, body, code = renderError(header, errInternal)
			return status, body, code, nil
		}
		header.Set("Set-Cookie", string(cookie))
		return res.status, nil, "", nil
	}
	switch {
	case err != nil:
		if caused, ok := errors.AsType[*causedError](err); ok {
			cause = caused.cause
			// A nil cause is still reported, as unknown.
			if cause == nil {
				cause = errInternal
			}
		}
		status, body, code = renderError(header, err)
		return status, body, code, cause
	case res.status < 200 || res.status > 299, res.status == http.StatusNoContent && res.body != nil:
		status, body, code = renderError(header, errInternal)
		return status, body, code, nil
	case res.status == http.StatusNoContent:
		return res.status, nil, "", nil
	}
	body, err = json.Marshal(res.body)
	if err != nil {
		status, body, code = renderError(header, err)
		return status, body, code, nil
	}
	return res.status, body, "", nil
}

func renderError(header http.Header, err error) (int, []byte, string) {
	e, ok := errors.AsType[*apiError](err)
	// Only a 4xx or 5xx is an error reply; WriteHeader runs outside the recover.
	if !ok || e.status < 400 || e.status > 599 {
		e = errInternal
	}
	body, marshalErr := json.Marshal(errorBody{e.code, e.message})
	if marshalErr != nil {
		panic("httpapi: error body does not marshal")
	}
	if e.status == http.StatusServiceUnavailable {
		header.Set("Retry-After", retryUnavailable)
	}
	if e.status == http.StatusTooManyRequests {
		var wait time.Duration
		if re, ok := errors.AsType[*retryError](err); ok {
			wait = re.retryAfter
		}
		// Whole seconds, rounded up, at least 1; dividing first cannot overflow.
		seconds := wait / time.Second
		if wait%time.Second > 0 {
			seconds++
		}
		header.Set("Retry-After", strconv.FormatInt(int64(max(seconds, 1)), 10))
	}
	return e.status, body, e.code
}
