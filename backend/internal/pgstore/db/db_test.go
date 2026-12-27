package db_test

import (
	"context"
	"errors"
	"fmt"
	"strings"
	"testing"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
)

func TestRowAccessors(t *testing.T) {
	r := db.Row{"a", int64(2), true, nil}
	if v, ok := r.Text(0); v != "a" || !ok {
		t.Error("Text")
	}
	if v, ok := r.Int(1); v != 2 || !ok {
		t.Error("Int")
	}
	if v, ok := r.Bool(2); !v || !ok {
		t.Error("Bool")
	}
	for _, i := range []int{-1, 3, 4} {
		_, a := r.Text(i)
		_, b := r.Int(i)
		_, c := r.Bool(i)
		if a || b || c {
			t.Errorf("column %d read", i)
		}
	}
}

// Only a context error is kept: never the driver's own error, and an ended context is not busy.
func TestNewErrorKeepsNoCause(t *testing.T) {
	secret := errors.New("MARKERsecret")
	e := db.NewError("X", "req", true, secret)
	if errors.Is(e, secret) || errors.Unwrap(e) != nil || !e.Busy || e.Error() != "db: X (request req)" {
		t.Errorf("%#v", e)
	}
	for _, cause := range []error{context.Canceled, context.DeadlineExceeded} {
		e := db.NewError("X", "", true, fmt.Errorf("MARKER %w", cause))
		if !errors.Is(e, cause) || e.Busy || errors.Unwrap(e) != cause || strings.Contains(fmt.Sprintf("%+v %#v", e, e), "MARKER") {
			t.Errorf("%#v", e)
		}
	}
}

func TestBusyState(t *testing.T) {
	for _, s := range []string{"40001", "40P01", "55P03", "57014", "57P01", "57P02", "57P03", "53000", "53300", "08000", "08006"} {
		if !db.BusyState(s) {
			t.Errorf("%s is not busy", s)
		}
	}
	for _, s := range []string{"", "00000", "23505", "23503", "23514", "42501", "42601", "22001", "25P02", "40002", "57000", "57P04", "57P05", "53", "080000", "XX000"} {
		if db.BusyState(s) {
			t.Errorf("%s is busy", s)
		}
	}
}
