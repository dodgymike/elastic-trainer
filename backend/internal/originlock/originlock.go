// Package originlock refuses requests that did not come through CloudFront, which adds a secret header to each.
package originlock

import (
	"crypto/sha256"
	"crypto/subtle"
	"errors"
	"log/slog"
	"net/http"
)

// Header is the header that CloudFront sets; it replaces a caller's own.
const Header = "X-Origin-Verify"

// minSecret is the least length of a secret, in bytes.
const minSecret = 32

// Settings are read from the environment.
type Settings struct {
	Mode         string // "off", "log" or "enforce"; empty means off
	Secret       string // what CloudFront sends
	AlsoAccepted string // during a rotation, the other secret to accept; may be empty
}

// Lock wraps a handler with the check.
type Lock struct {
	enabled, enforce bool
	accepted         [][sha256.Size]byte
}

// FromEnv reads the settings and checks them, so that a wrong one stops the start. Its errors never quote a value.
func FromEnv(getenv func(string) string) (*Lock, error) {
	return New(Settings{getenv("ORIGIN_LOCK_MODE"), getenv("ORIGIN_SECRET"), getenv("ORIGIN_SECRET_ALSO_ACCEPTED")})
}

// New checks the settings. Both "log" and "enforce" need a secret.
func New(s Settings) (*Lock, error) {
	l := &Lock{}
	switch s.Mode {
	case "", "off":
		return l, nil
	case "log":
	case "enforce":
		l.enforce = true
	default:
		return nil, errors.New("ORIGIN_LOCK_MODE must be off, log or enforce")
	}
	l.enabled = true
	if len(s.Secret) < minSecret {
		return nil, errors.New("ORIGIN_SECRET is missing or too short")
	}
	l.accepted = append(l.accepted, sha256.Sum256([]byte(s.Secret)))
	if s.AlsoAccepted != "" {
		if len(s.AlsoAccepted) < minSecret {
			return nil, errors.New("ORIGIN_SECRET_ALSO_ACCEPTED is too short")
		}
		l.accepted = append(l.accepted, sha256.Sum256([]byte(s.AlsoAccepted)))
	}
	return l, nil
}

// Wrap returns next behind the check. requestID names a request in the log.
func (l *Lock) Wrap(next http.Handler, log *slog.Logger, requestID func(*http.Request) string) http.Handler {
	if !l.enabled {
		return next
	}
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if !l.accepts(r.Header.Values(Header)) {
			// Never the header's value, the path or the caller's address.
			log.LogAttrs(r.Context(), slog.LevelWarn, "origin check failed",
				slog.String("request_id", requestID(r)), slog.Bool("refused", l.enforce))
			if l.enforce {
				refuse(w)
				return
			}
		}
		next.ServeHTTP(w, r)
	})
}

// accepts compares digests, so that the time taken depends on neither the length nor the content.
func (l *Lock) accepts(values []string) bool {
	if len(values) != 1 {
		return false
	}
	got := sha256.Sum256([]byte(values[0]))
	match := 0
	for _, want := range l.accepted {
		match |= subtle.ConstantTimeCompare(got[:], want[:])
	}
	return match == 1
}

func refuse(w http.ResponseWriter) {
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	w.WriteHeader(http.StatusForbidden)
	_, _ = w.Write([]byte(`{"error":"forbidden","message":"forbidden"}`))
}
