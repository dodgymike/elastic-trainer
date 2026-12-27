package auth

import (
	"errors"
	"fmt"
	"testing"
)

func TestSafeText(t *testing.T) {
	own := unavailable("sign failed", errors.New("MARKER-cause"))
	for _, err := range []error{own, fmt.Errorf("MARKER: %w", own), errors.Join(errors.New("MARKER"), own)} {
		if got, ok := SafeText(err); !ok || got != "could not check: sign failed" {
			t.Errorf("%v: %q, %t", err, got, ok)
		}
	}
	// A sentinel wrapped by someone else is not this package's text.
	for _, err := range []error{nil, ErrUnavailable, fmt.Errorf("%w: MARKER", ErrUnavailable)} {
		if got, ok := SafeText(err); ok || got != "" {
			t.Errorf("%v: %q, %t", err, got, ok)
		}
	}
}
