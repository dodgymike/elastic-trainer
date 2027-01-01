package app

import (
	"context"
	"crypto/sha256"
	"encoding/base64"
	"errors"
	"reflect"
	"testing"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
	"github.com/dodgymike/elastic-trainer/backend/internal/results"
)

func TestValidOrigin(t *testing.T) {
	for origin, want := range map[string]bool{
		"": true, "https://a.example.invalid": true, "https://localhost:8443": true,
		"http://a.example.invalid": false, "https://a.example.invalid/": false, "https://a.example.invalid/x": false,
		"https://A.example.invalid": false, "https://a.example.invalid?x": false, "https://u@a.example.invalid": false,
		"https://": false, "a.example.invalid": false, "*": false, "null": false, "https://*.example.invalid": false,
		" https://a.example.invalid": false, "https://a.example.invalid\n": false, "https://a.example.invalid,https://b": false,
	} {
		if validOrigin(origin) != want {
			t.Errorf("%q: %v", origin, !want)
		}
	}
}

// The store gets hashes only, and only for text that can be one of our ids.
func TestWebSessionIDs(t *testing.T) {
	raw := make([]byte, 32)
	raw[0] = 7
	id := base64.RawURLEncoding.EncodeToString(raw)
	hash := pgstore.WebSessionHash(sha256.Sum256(raw))
	db := &fakeDB{}
	w := &webSessions{db: db}
	if user, err := w.Use(t.Context(), id); user != "store-user" || err != nil || db.web != hash {
		t.Errorf("use: %q, %v, %x", user, err, db.web)
	}
	db.web = pgstore.WebSessionHash{}
	if err := w.End(t.Context(), id); err != nil || db.web != hash {
		t.Errorf("end: %v, %x", err, db.web)
	}
	db.web = pgstore.WebSessionHash{}
	for _, bad := range []string{"", "x", id[:42], id + "A", id + "=", id[:42] + "B", id[:42] + "+"} {
		if _, err := w.Use(t.Context(), bad); !errors.Is(err, pgstore.ErrNotFound) {
			t.Errorf("use %q: %v", bad, err)
		}
		if err := w.End(t.Context(), bad); err != nil {
			t.Errorf("end %q: %v", bad, err)
		}
	}
	if db.web != (pgstore.WebSessionHash{}) {
		t.Error("something else was looked up")
	}
	for stored, want := range map[error]error{pgstore.ErrNotFound: nil, pgstore.ErrBusy: pgstore.ErrBusy} {
		if err := (&webSessions{db: &fakeDB{webErr: stored}}).End(t.Context(), id); !errors.Is(err, want) {
			t.Errorf("end with %v: %v", stored, err)
		}
	}
}

func TestWebResultsMapping(t *testing.T) {
	db := &fakeDB{page: []pgstore.Result{
		{ResultID: "r", SessionID: "s", ProgrammeID: "p", StartedAtEpochMs: 1, FinishedAtEpochMs: 2, ActiveSeconds: 3, Completed: true,
			Activity: "post_run", Exercises: []pgstore.Exercise{{ExerciseID: "e", SetsCompleted: 4, RepsCompleted: 5, WorkSeconds: 6}}},
		{ResultID: "q"},
	}}
	got, more, err := webResults{db}.ListResults(context.Background(), "u", pgstore.ResultQuery{})
	want := []results.Result{
		{ResultID: "r", SessionID: "s", ProgrammeID: "p", StartedAtEpochMs: 1, FinishedAtEpochMs: 2, ActiveSeconds: 3, Completed: true,
			Activity: "post_run", Exercises: []results.Exercise{{ExerciseID: "e", SetsCompleted: 4, RepsCompleted: 5, WorkSeconds: 6}}},
		{ResultID: "q", Exercises: []results.Exercise{}}, // [] in the reply, never null
	}
	if !reflect.DeepEqual(got, want) || !more || err != nil || db.userID != "u" {
		t.Errorf("%+v, %v, %v", got, more, err)
	}
	db.webErr = pgstore.ErrBusy
	if got, more, err := (webResults{db}).ListResults(context.Background(), "u", pgstore.ResultQuery{}); got != nil || more || !errors.Is(err, pgstore.ErrBusy) {
		t.Errorf("%v, %v, %v", got, more, err)
	}
}
