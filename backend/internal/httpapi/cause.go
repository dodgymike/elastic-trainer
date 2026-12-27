package httpapi

import (
	"errors"

	"github.com/dodgymike/elastic-trainer/backend/internal/auth"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
)

// causedError carries why a 5xx happened, for the operator's log only.
type causedError struct {
	*apiError
	cause error
}

func (e *causedError) Unwrap() error { return e.apiError }

// unavailable is the 503 reply.
func unavailable(cause error) error { return &causedError{errUnavailable, cause} }

// safeCause is an allow-list: only texts known to hold no request or user data are logged.
func safeCause(err error) string {
	if e, ok := errors.AsType[*pgstore.Error](err); ok {
		return e.Error()
	}
	for _, sentinel := range []error{
		pgstore.ErrNotFound, pgstore.ErrConditionLost, pgstore.ErrBusy, pgstore.ErrUserNotActive, pgstore.ErrInvalid,
	} {
		if errors.Is(err, sentinel) {
			return sentinel.Error()
		}
	}
	if text, ok := auth.SafeText(err); ok {
		return text
	}
	return "unknown"
}
