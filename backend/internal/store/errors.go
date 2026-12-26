package store

import (
	"context"
	"errors"
	"math/rand/v2"
	"time"

	"github.com/aws/aws-sdk-go-v2/service/dynamodb/types"
)

var (
	// ErrNotFound means the item is missing or expired.
	ErrNotFound = errors.New("store: not found")
	// ErrConditionLost means a condition failed because the state has moved on. After a lost reply it can be
	// this call's own write, so re-read before acting.
	ErrConditionLost = errors.New("store: condition lost")
	// ErrUserDeleting means the account is being deleted.
	ErrUserDeleting = errors.New("store: user is being deleted")
	// ErrBusy means writers kept colliding: the outcome is unknown; try again.
	ErrBusy = errors.New("store: busy")
	// ErrUserNotActive means the user is missing or being deleted, so no result was written.
	ErrUserNotActive = errors.New("store: user is not active")
	// ErrInvalid means an argument was refused before any request was made.
	ErrInvalid = errors.New("store: invalid argument")
)

// Error is a failed request. It keeps no SDK text, because messages and cancellation reasons can hold item data.
type Error struct {
	Op        string
	Code      string
	RequestID string
	cause     error // only context.Canceled or context.DeadlineExceeded
}

func (e *Error) Error() string {
	s := "store: " + e.Op + ": " + e.Code
	if e.RequestID != "" {
		s += " (request " + e.RequestID + ")"
	}
	return s
}

// Unwrap lets errors.Is see a cancelled or timed-out context.
func (e *Error) Unwrap() error { return e.cause }

func opError(op string, err error) error {
	e := &Error{Op: op, Code: "RequestFailed"}
	var api interface{ ErrorCode() string }
	if errors.As(err, &api) {
		e.Code = api.ErrorCode()
	}
	var req interface{ ServiceRequestID() string }
	if errors.As(err, &req) {
		e.RequestID = req.ServiceRequestID()
	}
	for _, c := range []error{context.Canceled, context.DeadlineExceeded} {
		if errors.Is(err, c) {
			e.Code, e.cause = c.Error(), c
		}
	}
	return e
}

const (
	maxAttempts = 6
	baseBackoff = 5 * time.Millisecond
	reasonCheck = "ConditionalCheckFailed"
	reasonBusy  = "TransactionConflict"
)

// isConflict reports a collision with another transaction, which is worth retrying.
func isConflict(err error) bool {
	var conflict *types.TransactionConflictException
	var running *types.TransactionInProgressException
	if errors.As(err, &conflict) || errors.As(err, &running) {
		return true
	}
	var cancelled *types.TransactionCanceledException
	if errors.As(err, &cancelled) {
		for _, r := range cancelled.CancellationReasons {
			if r.Code != nil && *r.Code == reasonBusy {
				return true
			}
		}
	}
	return false
}

// pause waits, with jitter, before retry number attempt (from 0), or returns the context's error.
func pause(ctx context.Context, attempt int) error {
	d := baseBackoff << attempt
	t := time.NewTimer(d/2 + rand.N(d))
	defer t.Stop()
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-t.C:
		return nil
	}
}

// retry runs a write until it stops colliding. Running out of attempts is ErrBusy.
func retry(ctx context.Context, op string, write func() error) error {
	for attempt := range maxAttempts {
		if attempt > 0 {
			if err := pause(ctx, attempt-1); err != nil {
				return opError(op, err)
			}
		}
		if err := write(); !isConflict(err) {
			return err
		}
	}
	return ErrBusy
}
