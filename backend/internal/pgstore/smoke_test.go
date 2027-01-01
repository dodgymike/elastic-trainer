package pgstore_test

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"errors"
	"slices"
	"testing"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/pgtest"
)

func newID() string {
	b := make([]byte, 16)
	rand.Read(b)
	return hex.EncodeToString(b)
}

// TestEveryOperation runs each operation once, with its usual refusals, as the app login.
func TestEveryOperation(t *testing.T) {
	env := pgtest.New(t)
	everyOperation(t, env, env.App)
}

// everyOperation runs the scenario on a fresh database, reaching it through database.
func everyOperation(t *testing.T, env *pgtest.Env, database db.DB) {
	now := time.Date(2030, 5, 1, 12, 0, 30, 0, time.UTC)
	s := pgstore.New(database, pgstore.WithClock(func() time.Time { return now }))
	ctx := context.Background()
	want := func(err, target error) {
		t.Helper()
		if !errors.Is(err, target) {
			t.Fatalf("error = %v, want %v", err, target)
		}
	}

	key := env.GoogleKey()
	u, err := s.FindOrCreateUser(ctx, key)
	want(err, nil)
	env.Marker(u.ID)
	again, err := s.FindOrCreateUser(ctx, key)
	want(err, nil)
	got, err := s.GetUser(ctx, u.ID)
	want(err, nil)
	if again != u || got != u || !u.CreatedAt.Equal(now) {
		t.Fatalf("users differ: %v %v %v", u, again, got)
	}
	missing := newID()
	_, err = s.GetUser(ctx, missing)
	want(err, pgstore.ErrNotFound)

	family, expiry := newID(), now.Add(time.Hour)
	f, err := s.CreateFamily(ctx, u.ID, family, expiry)
	want(err, nil)
	repeat, err := s.CreateFamily(ctx, u.ID, family, expiry)
	want(err, nil)
	read, err := s.GetFamily(ctx, u.ID, family)
	want(err, nil)
	if repeat != f || read != f || f.Generation != 1 || f.Used {
		t.Fatalf("families differ: %v %v %v", f, repeat, read)
	}
	_, err = s.CreateFamily(ctx, u.ID, family, expiry.Add(time.Second))
	want(err, pgstore.ErrConditionLost)
	_, err = s.CreateFamily(ctx, missing, family, expiry)
	want(err, pgstore.ErrNotFound)

	want(s.MarkFamilyUsed(ctx, u.ID, family, 1), nil)
	want(s.MarkFamilyUsed(ctx, u.ID, family, 1), nil)
	want(s.MarkFamilyUsed(ctx, u.ID, family, 2), pgstore.ErrConditionLost)
	want(s.MarkFamilyUsed(ctx, u.ID, missing, 1), pgstore.ErrNotFound)
	want(s.AdvanceFamily(ctx, u.ID, family, 1, expiry.Add(time.Hour)), nil)
	want(s.AdvanceFamily(ctx, u.ID, family, 1, expiry.Add(time.Hour)), pgstore.ErrConditionLost)
	want(s.AdvanceFamily(ctx, u.ID, missing, 1, expiry), pgstore.ErrNotFound)
	if read, err = s.GetFamily(ctx, u.ID, family); err != nil || read.Generation != 2 || read.Used {
		t.Fatalf("after advance: %v %v", read, err)
	}
	want(s.RevokeFamily(ctx, u.ID, family), nil)
	want(s.RevokeFamily(ctx, u.ID, family), pgstore.ErrNotFound)
	_, err = s.GetFamily(ctx, u.ID, family)
	want(err, pgstore.ErrNotFound)

	for i, applied := range []int64{2, 0} { // the second time after the clear
		n, err := s.ApplyDayChanges(ctx, u.ID, "p", days(1, 2))
		want(err, nil)
		progress, err := s.GetProgress(ctx, u.ID)
		want(err, nil)
		if n != applied || len(progress) != 1 || len(progress[0].DaysDone) != int(applied) || progress[0].UpdatedAtEpochMs != int64(10+i) {
			t.Fatalf("%d applied, progress %v", n, progress)
		}
		want(s.ClearProgress(ctx, u.ID, "p", 11), nil)
	}
	_, err = s.ApplyDayChanges(ctx, missing, "p", days(1))
	want(err, pgstore.ErrUserNotActive)
	want(s.ClearProgress(ctx, missing, "p", 11), pgstore.ErrUserNotActive)

	hash := pgstore.NonceHash{1, 2, 3}
	want(s.ConsumeNonce(ctx, hash, now.Add(time.Minute)), nil)
	want(s.ConsumeNonce(ctx, hash, now.Add(time.Minute)), pgstore.ErrConditionLost)
	want(s.ConsumeNonce(ctx, pgstore.NonceHash{4}, now), pgstore.ErrInvalid)

	for i := int64(1); i <= 2; i++ {
		if n, err := s.IncrementRate(ctx, u.ID); err != nil || n != i {
			t.Fatalf("rate = %d, %v, want %d", n, err, i)
		}
	}
	_, err = s.IncrementRate(ctx, missing)
	want(err, pgstore.ErrNotFound)

	r := pgstore.Result{
		ResultID: "r-" + newID(), SessionID: "s.1", ProgrammeID: "p:1", StartedAtEpochMs: 1, FinishedAtEpochMs: 1 << 53,
		ActiveSeconds: 86400, Completed: true, Activity: "post_run",
		Exercises: []pgstore.Exercise{{ExerciseID: "squat", SetsCompleted: 1000, RepsCompleted: 100000, WorkSeconds: 86400}},
	}
	env.Marker(r.ResultID)
	other := r
	other.ResultID, other.Exercises = "r-"+newID(), nil
	put := func(user string, at time.Time, wantIDs []string, results ...pgstore.Result) {
		t.Helper()
		existing, err := s.PutNew(ctx, user, at, results)
		want(err, nil)
		if !slices.Equal(existing, wantIDs) {
			t.Fatalf("existing = %v, want %v", existing, wantIDs)
		}
	}
	put(u.ID, now, nil, r)
	put(u.ID, now, nil, r) // the same call again counts as written
	put(u.ID, now.Add(time.Second), []string{r.ResultID}, other, r)
	put(u.ID, now.Add(time.Second), nil, other) // nothing of the refused batch was written
	_, err = s.PutNew(ctx, missing, now, []pgstore.Result{r})
	want(err, pgstore.ErrUserNotActive)

	page, more, err := s.ListResults(ctx, u.ID, pgstore.ResultQuery{Limit: 1})
	if err != nil || !more || len(page) != 1 || page[0].ResultID != min(r.ResultID, other.ResultID) {
		t.Fatalf("page = %v, %v, %v", page, more, err)
	}
	web, newer := pgstore.WebSessionHash{1}, pgstore.WebSessionHash{2}
	want(s.CreateWebSession(ctx, key, web, nil), nil)
	want(s.CreateWebSession(ctx, key, newer, &web), nil)
	want(s.CreateWebSession(ctx, env.GoogleKey(), web, nil), pgstore.ErrNotFound)
	if id, err := s.UseWebSession(ctx, newer); err != nil || id != u.ID {
		t.Fatalf("session of %q, %v", id, err)
	}
	_, err = s.UseWebSession(ctx, web)
	want(err, pgstore.ErrNotFound)
	want(s.EndWebSession(ctx, newer), nil)
	want(s.EndWebSession(ctx, newer), pgstore.ErrNotFound)

	now = now.Add(48 * time.Hour)
	want(s.TouchLastSeen(ctx, u), nil)
	if got, err = s.GetUser(ctx, u.ID); err != nil || !got.LastSeen.After(u.LastSeen) {
		t.Fatalf("not touched: %v %v", got, err)
	}
	want(s.TouchLastSeen(ctx, got), nil)
	want(s.TouchLastSeen(ctx, pgstore.User{ID: missing}), pgstore.ErrNotFound)

	// The revoked family above expires too, and is cleaned up with this one.
	_, err = s.CreateFamily(ctx, u.ID, newID(), now.Add(time.Second))
	want(err, nil)
	now = now.Add(2 * time.Hour)
	expired, err := s.DeleteExpired(ctx, 1000)
	want(err, nil)
	if expired != (pgstore.Expired{Families: 2, Nonces: 1, RateCounters: 1}) {
		t.Fatalf("expired = %+v", expired)
	}

	if n, err := deleteInactive(ctx, s, got.LastSeen, 10); err != nil || n != 0 {
		t.Fatalf("deleted a user seen that day: %d %v", n, err)
	}
	idle, err := s.FindOrCreateUser(ctx, env.GoogleKey())
	want(err, nil)
	now = now.Add(48 * time.Hour)
	if _, err = s.FindOrCreateUser(ctx, key); err != nil {
		t.Fatal(err)
	}
	if n, err := deleteInactive(ctx, s, now, 10); err != nil || n != 1 {
		t.Fatalf("DeleteInactive = %d, %v, want 1", n, err)
	}

	want(s.DeleteUser(ctx, u.ID), nil)
	want(s.DeleteUser(ctx, u.ID), pgstore.ErrNotFound)
	_, err = s.GetUser(ctx, u.ID)
	want(err, pgstore.ErrNotFound)
	for _, id := range []string{u.ID, idle.ID, missing} {
		deleted, err := s.IsDeleted(ctx, id)
		want(err, nil)
		if deleted != (id != missing) {
			t.Fatalf("IsDeleted = %v", deleted)
		}
	}
	first, err := s.ListDeletionRecords(ctx, "", 1)
	want(err, nil)
	second, err := s.ListDeletionRecords(ctx, first[0].UserID, 10)
	want(err, nil)
	if len(first) != 1 || len(second) != 1 || first[0].UserID >= second[0].UserID ||
		first[0].ExpiresAt.Sub(first[0].DeletedAt) != pgstore.DeletionKeep {
		t.Fatalf("records: %v %v", first, second)
	}
	fresh, err := s.FindOrCreateUser(ctx, key)
	want(err, nil)
	if fresh.ID == u.ID {
		t.Fatal("a new sign-up reused the deleted id")
	}
	now = now.Add(pgstore.DeletionKeep)
	expired, err = s.DeleteExpired(ctx, 1000)
	want(err, nil)
	if expired.DeletionRecords != 2 {
		t.Fatalf("expired = %+v", expired)
	}
}
