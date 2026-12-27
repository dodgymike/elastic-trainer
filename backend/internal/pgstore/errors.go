package pgstore

import (
	"errors"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
)

var (
	// ErrNotFound means the item is missing or expired.
	ErrNotFound = errors.New("pgstore: not found")
	// ErrConditionLost means a condition failed because the state has moved on. After a lost reply it can be
	// this call's own write, so re-read before acting.
	ErrConditionLost = errors.New("pgstore: condition lost")
	// ErrBusy means the database is resuming or overloaded: the outcome is unknown; try again later.
	ErrBusy = errors.New("pgstore: busy")
	// ErrUserNotActive means the user does not exist, so no result was written.
	ErrUserNotActive = errors.New("pgstore: user is not active")
	// ErrInvalid means an argument was refused before any request was made.
	ErrInvalid = errors.New("pgstore: invalid argument")
)

// Error is a failed request, whose outcome is unknown. errors.Is(err, ErrBusy) is true if it is worth
// trying again later.
type Error struct {
	Op        string
	Code      string
	RequestID string
	busy      bool
	cause     error // only context.Canceled or context.DeadlineExceeded
}

func (e *Error) Error() string {
	s := "pgstore: " + e.Op + ": " + e.Code
	if e.RequestID != "" {
		s += " (request " + e.RequestID + ")"
	}
	return s
}

// Is matches ErrBusy.
func (e *Error) Is(target error) bool { return target == ErrBusy && e.busy }

// Unwrap lets errors.Is see a cancelled or timed-out context.
func (e *Error) Unwrap() error { return e.cause }

func opError(op string, err error) error {
	e := &Error{Op: op, Code: "RequestFailed"}
	var failed *db.Error
	if errors.As(err, &failed) {
		e.Code, e.RequestID, e.busy, e.cause = failed.Code, failed.RequestID, failed.Busy, failed.Unwrap()
	}
	return e
}

func malformed(op string) error { return &Error{Op: op, Code: "MalformedReply"} }
