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
	"github.com/dodgymike/elastic-trainer/backend/internal/results"
	"github.com/dodgymike/elastic-trainer/backend/internal/store"
)

var errStore = errors.New("some store failure")

// fakeDB records what the adapters pass on, and fails each operation as told. It is read-only after set-up
// when shared between goroutines.
type fakeDB struct {
	consumeErr, findErr, createErr, putErr, touchErr error

	hash     store.NonceHash
	expires  time.Time
	key      string
	family   [2]string
	existing []string
	userID   string
	received time.Time
	batch    []store.Result
	touched  store.User
}

func (f *fakeDB) ConsumeNonce(_ context.Context, hash store.NonceHash, expiresAt time.Time) error {
	f.hash, f.expires = hash, expiresAt
	return f.consumeErr
}

func (f *fakeDB) FindOrCreateUser(_ context.Context, googleKey string) (store.User, error) {
	f.key = googleKey
	if f.findErr != nil {
		return store.User{}, f.findErr
	}
	return store.User{ID: "store-user", LastSeen: at}, nil
}

func (f *fakeDB) CreateFamily(_ context.Context, userID, familyID string, expiresAt time.Time) (store.Family, error) {
	f.family, f.expires = [2]string{userID, familyID}, expiresAt
	return store.Family{}, f.createErr
}

func (f *fakeDB) PutNew(_ context.Context, userID string, receivedAt time.Time, batch []store.Result) ([]string, error) {
	f.userID, f.received, f.batch = userID, receivedAt, batch
	return f.existing, f.putErr
}

func (f *fakeDB) TouchLastSeen(_ context.Context, u store.User) error {
	f.touched = u
	return f.touchErr
}

// The other account methods only complete Store.
func (*fakeDB) GetFamily(context.Context, string, string) (store.Family, error) {
	return store.Family{}, errStore
}
func (*fakeDB) MarkFamilyUsed(context.Context, string, string, int64) error { return errStore }
func (*fakeDB) GetUser(context.Context, string) (store.User, error)         { return store.User{}, errStore }
func (*fakeDB) IncrementRate(context.Context, string) (int64, error)        { return 0, errStore }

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
		{store.ErrConditionLost, auth.ErrNonceUsed},
		{store.ErrInvalid, auth.ErrNonceUsed},
		{store.ErrBusy, store.ErrBusy},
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
	for _, tc := range []struct{ find, touch, want error }{
		{nil, nil, nil},
		{store.ErrUserDeleting, nil, auth.ErrAccountUnavailable},
		{store.ErrUserNotActive, nil, auth.ErrAccountUnavailable},
		{store.ErrBusy, nil, store.ErrBusy},
		{errStore, nil, errStore},
		{nil, store.ErrUserDeleting, auth.ErrAccountUnavailable},
		{nil, store.ErrNotFound, auth.ErrAccountUnavailable},
		{nil, store.ErrBusy, store.ErrBusy},
		{nil, errStore, errStore},
	} {
		db := &fakeDB{findErr: tc.find, touchErr: tc.touch}
		a := &authStore{db: db}
		id, err := a.FindOrCreateUser(context.Background(), "the-key", "auth-new-id", at)
		check(t, "find", err, tc.want)
		stored := tc.find
		if stored == nil {
			stored = tc.touch
		}
		check(t, "remembered", a.err, stored)
		want := ""
		if tc.want == nil {
			want = "store-user" // never auth's new id
		}
		if id != want || db.key != "the-key" {
			t.Errorf("id %q, key %q", id, db.key)
		}
		touched := store.User{} // not touched after a failed find
		if tc.find == nil {
			touched = store.User{ID: "store-user", LastSeen: at}
		}
		if db.touched != touched {
			t.Errorf("touched %+v", db.touched)
		}
	}
}

func TestCreateFamily(t *testing.T) {
	for _, tc := range []struct{ db, want error }{
		{nil, nil},
		{store.ErrUserDeleting, auth.ErrAccountUnavailable},
		{store.ErrNotFound, auth.ErrAccountUnavailable},
		{store.ErrUserNotActive, auth.ErrAccountUnavailable},
		{store.ErrBusy, store.ErrBusy},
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
		Completed: true,
		Exercises: []results.Exercise{{ExerciseID: "e", SetsCompleted: 4, RepsCompleted: 5, WorkSeconds: 6, Skipped: true}},
	}}
	want := []store.Result{{
		ResultID: "r", SessionID: "s", ProgrammeID: "p", StartedAtEpochMs: 1, FinishedAtEpochMs: 2, ActiveSeconds: 3,
		Completed: true,
		Exercises: []store.Exercise{{ExerciseID: "e", SetsCompleted: 4, RepsCompleted: 5, WorkSeconds: 6, Skipped: true}},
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
		{store.ErrUserNotActive, results.ErrUserNotActive},
		{store.ErrBusy, store.ErrBusy},
		{errStore, errStore},
	} {
		_, err := resultStore{&fakeDB{putErr: tc.db}}.PutNew(context.Background(), "u", at, in)
		check(t, "put", err, tc.want)
	}
}
