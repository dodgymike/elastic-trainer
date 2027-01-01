package app

import (
	"bytes"
	"context"
	"encoding/hex"
	"errors"
	"reflect"
	"slices"
	"testing"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/auth"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
	"github.com/dodgymike/elastic-trainer/backend/internal/results"
)

var errStore = errors.New("some store failure")

// fakeDB records what the adapters pass on, and fails each operation as told. It is read-only after set-up
// when shared between goroutines.
type fakeDB struct {
	consumeErr, findErr, createErr, putErr error
	deletedErr                             error
	deleted                                bool

	hash     pgstore.NonceHash
	expires  time.Time
	key      string
	family   [2]string
	existing []string
	userID   string
	received time.Time
	batch    []pgstore.Result

	webErr   error
	web      pgstore.WebSessionHash
	replaced *pgstore.WebSessionHash
	page     []pgstore.Result
}

func (f *fakeDB) ConsumeNonce(_ context.Context, hash pgstore.NonceHash, expiresAt time.Time) error {
	f.hash, f.expires = hash, expiresAt
	return f.consumeErr
}

func (f *fakeDB) FindOrCreateUser(_ context.Context, googleKey string) (pgstore.User, error) {
	f.key = googleKey
	if f.findErr != nil {
		return pgstore.User{}, f.findErr
	}
	return pgstore.User{ID: "store-user", LastSeen: at}, nil
}

func (f *fakeDB) CreateFamily(_ context.Context, userID, familyID string, expiresAt time.Time) (pgstore.Family, error) {
	f.family, f.expires = [2]string{userID, familyID}, expiresAt
	return pgstore.Family{}, f.createErr
}

func (f *fakeDB) PutNew(_ context.Context, userID string, receivedAt time.Time, batch []pgstore.Result) ([]string, error) {
	f.userID, f.received, f.batch = userID, receivedAt, batch
	return f.existing, f.putErr
}

// The store records last seen in FindOrCreateUser, so sign-in must not.
func (*fakeDB) TouchLastSeen(context.Context, pgstore.User) error {
	panic("sign-in called TouchLastSeen")
}

func (f *fakeDB) IsDeleted(context.Context, string) (bool, error) { return f.deleted, f.deletedErr }

// The other account methods only complete Store.
func (*fakeDB) GetFamily(context.Context, string, string) (pgstore.Family, error) {
	return pgstore.Family{}, errStore
}
func (*fakeDB) MarkFamilyUsed(context.Context, string, string, int64) error { return errStore }
func (*fakeDB) GetUser(context.Context, string) (pgstore.User, error) {
	return pgstore.User{}, errStore
}
func (*fakeDB) IncrementRate(context.Context, string) (int64, error) { return 0, errStore }
func (*fakeDB) RevokeFamily(context.Context, string, string) error   { return errStore }
func (*fakeDB) ApplyDayChanges(context.Context, string, string, []pgstore.DayChange) (int64, error) {
	return 0, errStore
}
func (*fakeDB) GetProgress(context.Context, string) ([]pgstore.Programme, error) {
	return nil, errStore
}
func (*fakeDB) ClearProgress(context.Context, string, string, int64) error { return errStore }
func (*fakeDB) DeleteUser(context.Context, string) error                   { return errStore }
func (*fakeDB) AdvanceFamily(context.Context, string, string, int64, time.Time) error {
	return errStore
}

func (f *fakeDB) CreateWebSession(_ context.Context, key string, session pgstore.WebSessionHash, replaced *pgstore.WebSessionHash) error {
	f.key, f.web, f.replaced = key, session, replaced
	return f.webErr
}

func (f *fakeDB) UseWebSession(_ context.Context, session pgstore.WebSessionHash) (string, error) {
	f.web = session
	return "store-user", f.webErr
}

func (f *fakeDB) EndWebSession(_ context.Context, session pgstore.WebSessionHash) error {
	f.web = session
	return f.webErr
}

func (f *fakeDB) ListResults(_ context.Context, userID string, _ pgstore.ResultQuery) ([]pgstore.Result, bool, error) {
	f.userID = userID
	return f.page, true, f.webErr
}

var at = time.Date(2030, 1, 2, 3, 4, 5, 0, time.UTC)

// check wants got to match want, or to be nil when want is nil.
func check(t *testing.T, name string, got, want error) {
	t.Helper()
	if !errors.Is(got, want) {
		t.Errorf("%s: %v, want %v", name, got, want)
	}
}

func TestUseNonce(t *testing.T) {
	raw := bytes.Repeat([]byte{0xab, 0x01}, 16)
	for _, tc := range []struct{ db, want error }{
		{nil, nil},
		{pgstore.ErrConditionLost, auth.ErrNonceUsed},
		{pgstore.ErrInvalid, auth.ErrNonceUsed},
		{pgstore.ErrBusy, pgstore.ErrBusy},
		{errStore, errStore},
	} {
		db := &fakeDB{consumeErr: tc.db}
		a := &authStore{db: db}
		got := a.UseNonce(context.Background(), hex.EncodeToString(raw), at)
		check(t, "use nonce", got, tc.want)
		check(t, "remembered", a.err, tc.db)
		if !bytes.Equal(db.hash[:], raw) || !db.expires.Equal(at) {
			t.Errorf("passed %x, %v", db.hash, db.expires)
		}
	}
	for _, bad := range []string{"", "zz", hex.EncodeToString(raw[:31]), hex.EncodeToString(append(raw, 1))} {
		db := &fakeDB{}
		if err := (&authStore{db: db}).UseNonce(context.Background(), bad, at); err == nil || errors.Is(err, auth.ErrNonceUsed) {
			t.Errorf("%q: %v", bad, err)
		}
		if !db.expires.IsZero() {
			t.Errorf("%q reached the store", bad)
		}
	}
}

func TestFindOrCreateUser(t *testing.T) {
	for _, stored := range []error{nil, pgstore.ErrBusy, pgstore.ErrNotFound, errStore} {
		db := &fakeDB{findErr: stored}
		a := &authStore{db: db}
		id, err := a.FindOrCreateUser(context.Background(), "the-key", "auth-new-id", at)
		check(t, "find", err, stored) // passed on, so a 503
		check(t, "remembered", a.err, stored)
		want := ""
		if stored == nil {
			want = "store-user" // never auth's new id
		}
		if id != want || db.key != "the-key" {
			t.Errorf("id %q, key %q", id, db.key)
		}
	}
}

func TestCreateFamily(t *testing.T) {
	for _, tc := range []struct{ db, want error }{
		{nil, nil},
		{pgstore.ErrNotFound, auth.ErrAccountUnavailable},
		{pgstore.ErrConditionLost, pgstore.ErrConditionLost},
		{pgstore.ErrBusy, pgstore.ErrBusy},
		{errStore, errStore},
	} {
		db := &fakeDB{createErr: tc.db}
		a := &authStore{db: db}
		err := a.CreateFamily(context.Background(), auth.Family{UserID: "u", FamilyID: "f", ExpiresAt: at})
		check(t, "create", err, tc.want)
		check(t, "remembered", a.err, tc.db)
		if db.family != [2]string{"u", "f"} || !db.expires.Equal(at) {
			t.Errorf("passed %v, %v", db.family, db.expires)
		}
	}
}

func TestResultStore(t *testing.T) {
	in := []results.Result{{
		ResultID: "r", SessionID: "s", ProgrammeID: "p", StartedAtEpochMs: 1, FinishedAtEpochMs: 2, ActiveSeconds: 3,
		Completed: true, Activity: "post_run",
		Exercises: []results.Exercise{{ExerciseID: "e", SetsCompleted: 4, RepsCompleted: 5, WorkSeconds: 6, Skipped: true}},
	}}
	want := []pgstore.Result{{
		ResultID: "r", SessionID: "s", ProgrammeID: "p", StartedAtEpochMs: 1, FinishedAtEpochMs: 2, ActiveSeconds: 3,
		Completed: true, Activity: "post_run",
		Exercises: []pgstore.Exercise{{ExerciseID: "e", SetsCompleted: 4, RepsCompleted: 5, WorkSeconds: 6, Skipped: true}},
	}}
	db := &fakeDB{existing: []string{"r"}}
	existing, err := resultStore{db}.PutNew(context.Background(), "u", at, in)
	if err != nil || !slices.Equal(existing, []string{"r"}) {
		t.Errorf("%v, %v", existing, err)
	}
	if db.userID != "u" || !db.received.Equal(at) || !reflect.DeepEqual(db.batch, want) {
		t.Errorf("passed %q %v %+v", db.userID, db.received, db.batch)
	}
	for _, tc := range []struct{ db, want error }{
		{pgstore.ErrUserNotActive, results.ErrUserNotActive},
		{pgstore.ErrBusy, pgstore.ErrBusy},
		{errStore, errStore},
	} {
		_, err := resultStore{&fakeDB{putErr: tc.db}}.PutNew(context.Background(), "u", at, in)
		check(t, "put", err, tc.want)
	}
	_, err = resultStore{&fakeDB{putErr: &pgstore.FullError{IDs: []string{"r"}}}}.PutNew(context.Background(), "u", at, in)
	if full, ok := errors.AsType[*results.FullError](err); !ok || !slices.Equal(full.IDs, []string{"r"}) {
		t.Errorf("full: %v", err)
	}
	_, err = resultStore{&fakeDB{putErr: &pgstore.DailyLimitError{RetryAfter: time.Hour}}}.PutNew(context.Background(), "u", at, in)
	if late, ok := errors.AsType[*results.DailyLimitError](err); !ok || late.RetryAfter != time.Hour {
		t.Errorf("daily limit: %v", err)
	}
}
