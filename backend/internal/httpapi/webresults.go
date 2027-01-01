package httpapi

import (
	"errors"
	"net/http"
	"net/url"
	"strconv"

	"github.com/dodgymike/elastic-trainer/backend/internal/auth"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
	"github.com/dodgymike/elastic-trainer/backend/internal/results"
)

const defaultPage = 100

var (
	errInvalidQuery  = &apiError{http.StatusBadRequest, string(results.CodeInvalidRequest), "the query is not valid"}
	errInvalidCursor = &apiError{http.StatusBadRequest, "invalid_cursor", "start again from the first page"}
)

type webResultsReply struct {
	Results    []results.Result `json:"results"`
	NextCursor *string          `json:"nextCursor"` // null on the last page
}

func (a *api) webResults(r *http.Request, userID string) (response, error) {
	q, cursor, err := resultQuery(r.URL.RawQuery)
	if err != nil {
		return response{}, err
	}
	ctx, web := r.Context(), a.services.Web
	scope := auth.CursorScope{UserID: userID, Activity: q.Activity, Since: q.Since}
	if cursor != "" {
		after, err := web.Cursors.Decode(ctx, scope, cursor)
		if errors.Is(err, auth.ErrBadToken) {
			return response{}, errInvalidCursor
		}
		if err != nil {
			return response{}, unavailable(err)
		}
		q.After = &pgstore.ResultPosition{StartedAtEpochMs: after.StartedAtEpochMs, ResultID: after.ResultID}
	}
	page, more, err := web.Results.ListResults(ctx, userID, q)
	if err != nil {
		return response{}, unavailable(err)
	}
	reply := webResultsReply{Results: page}
	if more && len(page) > 0 {
		last := page[len(page)-1]
		next, err := web.Cursors.Encode(ctx, scope, auth.CursorPosition{
			StartedAtEpochMs: last.StartedAtEpochMs, ResultID: last.ResultID,
		})
		if err != nil {
			return response{}, unavailable(err)
		}
		reply.NextCursor = &next
	}
	return response{http.StatusOK, reply}, nil
}

// resultQuery reads the query strictly: an unknown, repeated or empty parameter is refused like a bad value.
func resultQuery(raw string) (q pgstore.ResultQuery, cursor string, err error) {
	q.Limit = defaultPage
	refuse := func(err error) (pgstore.ResultQuery, string, error) { return pgstore.ResultQuery{}, "", err }
	values, err := url.ParseQuery(raw)
	if err != nil {
		return refuse(errInvalidQuery)
	}
	for name, all := range values {
		if len(all) != 1 {
			return refuse(errInvalidQuery)
		}
		value, ok := all[0], true
		switch name {
		case "activity":
			q.Activity = value
			ok = value == string(results.ActivityTraining) || value == string(results.ActivityPostRun)
		case "since":
			q.Since, ok = wholeNumber(value, results.MaxInteger)
		case "limit":
			var n int64
			n, ok = wholeNumber(value, pgstore.MaxPage)
			ok = ok && n >= 1
			q.Limit = int(n)
		case "cursor":
			cursor = value
		default:
			ok = false
		}
		if !ok {
			return refuse(errInvalidQuery)
		}
	}
	if values.Has("cursor") && cursor == "" {
		return refuse(errInvalidCursor)
	}
	return q, cursor, nil
}

// wholeNumber reads a number from 0 to most, written in the only usual way: no sign, spaces or leading zeros.
func wholeNumber(s string, most int64) (int64, bool) {
	n, err := strconv.ParseInt(s, 10, 64)
	return n, err == nil && n >= 0 && n <= most && strconv.FormatInt(n, 10) == s
}
