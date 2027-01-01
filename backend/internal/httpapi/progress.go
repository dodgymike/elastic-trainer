package httpapi

import (
	"context"
	"errors"
	"net/http"
	"net/url"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
	"github.com/dodgymike/elastic-trainer/backend/internal/results"
)

type changesReply struct {
	Applied int64 `json:"applied"`
	Ignored int64 `json:"ignored"`
}

func (a *api) changeDays(r *http.Request, user pgstore.User) (response, error) {
	programmeID, err := programmeIn(r)
	if err != nil {
		return response{}, err
	}
	parsed, err := parseBody(r, a.services.Clock(), results.ParseChanges)
	if err != nil {
		return response{}, err
	}
	changes := make([]pgstore.DayChange, len(parsed))
	for i, c := range parsed {
		changes[i] = pgstore.DayChange(c)
	}
	applied, err := a.services.Progress.ApplyDayChanges(r.Context(), user.ID, programmeID, changes)
	if err != nil {
		return response{}, a.progressRefusal(r.Context(), user.ID, err)
	}
	return response{http.StatusOK, changesReply{applied, int64(len(changes)) - applied}}, nil
}

func (a *api) clearDays(r *http.Request, user pgstore.User) (response, error) {
	programmeID, err := programmeIn(r)
	if err != nil {
		return response{}, err
	}
	clearedAt, err := parseBody(r, a.services.Clock(), results.ParseClear)
	if err != nil {
		return response{}, err
	}
	if err := a.services.Progress.ClearProgress(r.Context(), user.ID, programmeID, clearedAt); err != nil {
		return response{}, a.progressRefusal(r.Context(), user.ID, err)
	}
	return response{status: http.StatusNoContent}, nil
}

// programmeIn is the id in the request's path. It is checked before the body: in_future means that nothing else is wrong.
func programmeIn(r *http.Request) (string, error) {
	id, err := url.PathUnescape(r.PathValue("programmeId"))
	if err != nil || !results.ValidID(id) {
		return "", refusedRequest(results.CodeInvalidRequest)
	}
	return id, nil
}

// progressRefusal is the reply to a failed write of days done.
func (a *api) progressRefusal(ctx context.Context, userID string, err error) error {
	switch {
	case errors.Is(err, pgstore.ErrUserNotActive):
		return a.refuse(ctx, userID)
	case errors.Is(err, pgstore.ErrTooManyProgrammes):
		return errTooManyProgrammes
	}
	return unavailable(err)
}
