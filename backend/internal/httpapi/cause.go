package httpapi

import (
	"errors"

	"github.com/dodgymike/elastic-trainer/backend/internal/auth"
	"github.com/dodgymike/elastic-trainer/backend/internal/store"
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
	if e, ok := errors.AsType[*store.Error](err); ok {
		return e.Error()
	}
	for _, sentinel := range []error{
		store.ErrNotFound, store.ErrConditionLost, store.ErrUserDeleting,
		store.ErrBusy, store.ErrUserNotActive, store.ErrInvalid,
	} {
		if errors.Is(err, sentinel) {
			return sentinel.Error()
		}
	}
	if errors.Is(err, auth.ErrUnavailable) {
		return err.Error()
	}
	return "unknown"
}
