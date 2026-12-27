// Package db is the small interface both PostgreSQL drivers implement. SQL uses :name placeholders.
package db

import (
	"context"
	"errors"
	"strings"
)

// Args holds a statement's named parameters: string, int64, bool or nil.
type Args map[string]any

// Row is one result row. Each column is a string, int64, bool or nil.
type Row []any

// Text returns column i, and false if there is no text there.
func (r Row) Text(i int) (string, bool) { return column[string](r, i) }

// Int returns column i, and false if there is no integer there.
func (r Row) Int(i int) (int64, bool) { return column[int64](r, i) }

// Bool returns column i, and false if there is no boolean there.
func (r Row) Bool(i int) (bool, bool) { return column[bool](r, i) }

func column[T any](r Row, i int) (T, bool) {
	var zero T
	if i < 0 || i >= len(r) {
		return zero, false
	}
	v, ok := r[i].(T)
	return v, ok
}

// Querier runs one statement. Its errors are always *Error.
type Querier interface {
	Query(ctx context.Context, sql string, args Args) ([]Row, error)
}

// DB is a Querier that can also run several statements in one transaction.
type DB interface {
	Querier
	// InTx commits if fn returns nil and otherwise rolls back and returns fn's error.
	// After a failed commit the outcome is unknown.
	InTx(ctx context.Context, fn func(Querier) error) error
}

// Error is a failed request. It never holds SQL, parameters or the database's message text.
type Error struct {
	Code      string // an SQLSTATE, a service exception name or a short driver code
	RequestID string
	Busy      bool  // worth trying again later; the outcome is unknown
	cause     error // only context.Canceled or context.DeadlineExceeded
}

// NewError builds an Error. Of err it keeps only a cancelled or expired context, which is never Busy.
func NewError(code, requestID string, busy bool, err error) *Error {
	e := &Error{Code: code, RequestID: requestID, Busy: busy}
	for _, c := range []error{context.Canceled, context.DeadlineExceeded} {
		if errors.Is(err, c) {
			e.Code, e.Busy, e.cause = c.Error(), false, c
		}
	}
	return e
}

func (e *Error) Error() string {
	s := "db: " + e.Code
	if e.RequestID != "" {
		s += " (request " + e.RequestID + ")"
	}
	return s
}

// Unwrap lets errors.Is see a cancelled or timed-out context.
func (e *Error) Unwrap() error { return e.cause }

// BusyState reports whether an SQLSTATE means the request is worth trying again later.
func BusyState(state string) bool {
	switch state {
	case "40001", "40P01", "55P03", "57014", "57P01", "57P02", "57P03":
		return true
	}
	return len(state) == 5 && (strings.HasPrefix(state, "53") || strings.HasPrefix(state, "08"))
}
