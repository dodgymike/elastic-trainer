// The behaviour of each operation.
package pgstore_test

import (
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"maps"
	"reflect"
	"slices"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
)

// Each row gets a fresh user and family, puts them in one state and calls one operation.
func TestTypedErrors(t *testing.T) {
	e := newEnv(t)
	type subject struct {
		key string
		u   pgstore.User
		f   pgstore.Family
	}
	later := func() time.Time { return e.now.Add(time.Hour) }
	missingUser := func(s *subject) { s.u.ID = newID() }
	missingFamily := func(s *subject) { s.f.ID = newID() }
	atExpiry := func(s *subject) { e.now = s.f.ExpiresAt }
	pastExpiry := func(s *subject) { e.now = s.f.ExpiresAt.Add(48 * time.Hour) }
	justBefore := func(s *subject) { e.now = s.f.ExpiresAt.Add(-time.Nanosecond) }
	deleted := func(s *subject) { want(t, e.s.DeleteUser(e.ctx, s.u.ID), nil) }
	moved := func(s *subject) { want(t, e.s.AdvanceFamily(e.ctx, s.u.ID, s.f.ID, 1, s.f.ExpiresAt), nil) }

	getUser := func(s *subject) error { _, err := e.s.GetUser(e.ctx, s.u.ID); return err }
	touch := func(s *subject) error { s.u.LastSeen = time.Time{}; return e.s.TouchLastSeen(e.ctx, s.u) }
	deleteUser := func(s *subject) error { return e.s.DeleteUser(e.ctx, s.u.ID) }
	rate := func(s *subject) error { _, err := e.s.IncrementRate(e.ctx, s.u.ID); return err }
	put := func(s *subject) error { _, err := e.s.PutNew(e.ctx, s.u.ID, e.now, batch("a")); return err }
	create := func(s *subject) error { _, err := e.s.CreateFamily(e.ctx, s.u.ID, newID(), later()); return err }
	createAt := func(s *subject) error { _, err := e.s.CreateFamily(e.ctx, s.u.ID, newID(), e.now); return err }
	get := func(s *subject) error { _, err := e.s.GetFamily(e.ctx, s.u.ID, s.f.ID); return err }
	advance := func(gen int64) func(*subject) error {
		return func(s *subject) error { return e.s.AdvanceFamily(e.ctx, s.u.ID, s.f.ID, gen, later()) }
	}
	mark := func(gen int64) func(*subject) error {
		return func(s *subject) error { return e.s.MarkFamilyUsed(e.ctx, s.u.ID, s.f.ID, gen) }
	}
	revoke := func(s *subject) error { return e.s.RevokeFamily(e.ctx, s.u.ID, s.f.ID) }

	for _, c := range []struct {
		name  string
		setup func(*subject)
		op    func(*subject) error
		want  error
	}{
		{"get user, missing", missingUser, getUser, pgstore.ErrNotFound},
		{"get user, deleted", deleted, getUser, pgstore.ErrNotFound},
		{"touch, missing", missingUser, touch, pgstore.ErrNotFound},
		{"touch, deleted", deleted, touch, pgstore.ErrNotFound},
		{"delete, missing", missingUser, deleteUser, pgstore.ErrNotFound},
		{"delete, again", deleted, deleteUser, pgstore.ErrNotFound},
		{"rate, missing user", missingUser, rate, pgstore.ErrNotFound},
		{"put, missing user", missingUser, put, pgstore.ErrUserNotActive},
		{"put, deleted", deleted, put, pgstore.ErrUserNotActive},
		{"create, missing user", missingUser, create, pgstore.ErrNotFound},
		{"create, deleted", deleted, create, pgstore.ErrNotFound},
		{"create, expiry not after now", nil, createAt, pgstore.ErrInvalid},
		{"get, missing", missingFamily, get, pgstore.ErrNotFound},
		{"get, just before expiry", justBefore, get, nil},
		{"get, at expiry", atExpiry, get, pgstore.ErrNotFound},
		{"get, long expired", pastExpiry, get, pgstore.ErrNotFound},
		{"advance, missing user", missingUser, advance(1), pgstore.ErrNotFound},
		{"advance, missing family", missingFamily, advance(1), pgstore.ErrNotFound},
		{"advance, just before expiry", justBefore, advance(1), nil},
		{"advance, at expiry", atExpiry, advance(1), pgstore.ErrNotFound},
		{"advance, long expired", pastExpiry, advance(1), pgstore.ErrNotFound},
		{"advance, old generation", moved, advance(1), pgstore.ErrConditionLost},
		{"advance, future generation", nil, advance(2), pgstore.ErrConditionLost},
		{"advance, deleted", deleted, advance(1), pgstore.ErrNotFound},
		{"mark, missing", missingFamily, mark(1), pgstore.ErrNotFound},
		{"mark, just before expiry", justBefore, mark(1), nil},
		{"mark, at expiry", atExpiry, mark(1), pgstore.ErrNotFound},
		{"mark, expired and wrong generation", atExpiry, mark(2), pgstore.ErrNotFound},
		{"mark, old generation", moved, mark(1), pgstore.ErrConditionLost},
		{"mark, future generation", nil, mark(2), pgstore.ErrConditionLost},
		{"mark, deleted", deleted, mark(1), pgstore.ErrNotFound},
		{"revoke, missing", missingFamily, revoke, pgstore.ErrNotFound},
		{"revoke, expired", pastExpiry, revoke, nil},
		{"revoke, any generation", moved, revoke, nil},
		{"revoke, deleted", deleted, revoke, pgstore.ErrNotFound},
	} {
		t.Run(c.name, func(t *testing.T) {
			e.t, e.now = t, testNow
			s := &subject{key: e.GoogleKey()}
			s.u = e.signIn(s.key)
			s.f = e.family(s.u)
			if c.setup != nil {
				c.setup(s)
			}
			if err := c.op(s); !errors.Is(err, c.want) {
				t.Fatalf("error = %v, want %v", err, c.want)
			}
		})
	}
}

func TestMarkUsedAndNonceAndRate(t *testing.T) {
	e := newEnv(t)
	u := e.user()
	f := e.family(u)
	want(t, e.s.MarkFamilyUsed(e.ctx, u.ID, f.ID, 1), nil)
	want(t, e.s.MarkFamilyUsed(e.ctx, u.ID, f.ID, 1), nil) // repeatable
	got, err := e.s.GetFamily(e.ctx, u.ID, f.ID)
	want(t, err, nil)
	if !got.Used || got.Generation != 1 {
		t.Fatalf("after mark: %+v", got)
	}
	newExp := f.ExpiresAt.Add(time.Hour)
	want(t, e.s.AdvanceFamily(e.ctx, u.ID, f.ID, 1, newExp), nil)
	got, err = e.s.GetFamily(e.ctx, u.ID, f.ID)
	want(t, err, nil)
	if got.Used || got.Generation != 2 || !got.ExpiresAt.Equal(newExp) || !got.CreatedAt.Equal(f.CreatedAt) {
		t.Fatalf("after advance: %+v", got)
	}

	hash := pgstore.NonceHash(sha256.Sum256([]byte("made-up nonce")))
	exp := e.now.Add(time.Minute)
	want(t, e.s.ConsumeNonce(e.ctx, hash, e.now), pgstore.ErrInvalid)
	want(t, e.s.ConsumeNonce(e.ctx, hash, exp), nil)
	want(t, e.s.ConsumeNonce(e.ctx, hash, exp), pgstore.ErrConditionLost)
	e.now = exp // expired, still stored
	want(t, e.s.ConsumeNonce(e.ctx, hash, exp), pgstore.ErrInvalid)
	// A stored nonce past its expiry is still used up.
	e.now = exp.Add(48 * time.Hour)
	want(t, e.s.ConsumeNonce(e.ctx, hash, e.now.Add(time.Minute)), pgstore.ErrConditionLost)

	for _, step := range []struct {
		at    time.Duration
		count int64
	}{
		{0, 1}, {54 * time.Second, 2}, {55 * time.Second, 1}, // 55s on is the next minute
		{56 * time.Second, 2},
		{-5 * time.Second, 3}, // a clock one minute behind counts on
		{-65 * time.Second, 1},
		{10 * time.Minute, 1},
	} {
		e.now = testNow.Add(step.at)
		n, err := e.s.IncrementRate(e.ctx, u.ID)
		want(t, err, nil)
		if n != step.count {
			t.Fatalf("at %v: count = %d, want %d", step.at, n, step.count)
		}
	}
	if n := e.held(u.ID).rates; n != 1 {
		t.Fatalf("%d rate rows for one user, want 1", n)
	}
}

// One statement per operation, and a condition never reaches a neighbour: the same family id under
// another user, and another family of the same user, stay as they were.
func TestFamilyConditionsTouchOneRow(t *testing.T) {
	e := newEnv(t)
	u, other := e.user(), e.user()
	f, sibling := e.family(u), e.family(u)
	twin, err := e.s.CreateFamily(e.ctx, other.ID, f.ID, f.ExpiresAt)
	want(t, err, nil)
	read := func(userID, id string) pgstore.Family {
		t.Helper()
		got, err := e.s.GetFamily(e.ctx, userID, id)
		want(t, err, nil)
		return got
	}
	untouched := func() {
		t.Helper()
		if read(other.ID, f.ID) != twin || read(u.ID, sibling.ID) != sibling {
			t.Fatalf("a neighbour changed: %+v %+v", read(other.ID, f.ID), read(u.ID, sibling.ID))
		}
	}
	e.rec.take()
	want(t, e.s.MarkFamilyUsed(e.ctx, u.ID, f.ID, 1), nil)
	untouched()
	want(t, e.s.AdvanceFamily(e.ctx, u.ID, f.ID, 1, f.ExpiresAt), nil)
	untouched()
	want(t, e.s.RevokeFamily(e.ctx, u.ID, f.ID), nil)
	untouched()
	if sent := e.rec.take(); len(sent) != 3+6 { // three writes and the six reads of untouched
		t.Fatalf("%d statements", len(sent))
	}

	// The family is gone: a neighbour with the same id or user must not make it "moved on".
	want(t, e.s.AdvanceFamily(e.ctx, u.ID, f.ID, 1, f.ExpiresAt), pgstore.ErrNotFound)
	want(t, e.s.MarkFamilyUsed(e.ctx, u.ID, f.ID, 1), pgstore.ErrNotFound)
	want(t, e.s.RevokeFamily(e.ctx, u.ID, f.ID), pgstore.ErrNotFound)
	untouched()
}

// An instance whose clock is behind may ask for an expiry before the family was created.
func TestAdvanceWithExpiryBeforeCreation(t *testing.T) {
	e := newEnv(t)
	u := e.user()
	f := e.family(u)
	early := e.fixed(testNow.Add(-2 * time.Hour))
	want(t, early.AdvanceFamily(e.ctx, u.ID, f.ID, 1, testNow.Add(-time.Hour)), pgstore.ErrConditionLost)
	want(t, early.AdvanceFamily(e.ctx, u.ID, f.ID, 1, testNow), pgstore.ErrConditionLost) // equal is not after
	got, err := e.s.GetFamily(e.ctx, u.ID, f.ID)
	want(t, err, nil)
	if got != f {
		t.Fatalf("changed: %+v", got)
	}
}

func TestCreateFamilyRepeatAndClash(t *testing.T) {
	e := newEnv(t)
	u := e.user()
	f := e.family(u)
	e.now = e.now.Add(time.Minute) // a retry comes later
	again, err := e.s.CreateFamily(e.ctx, u.ID, f.ID, f.ExpiresAt)
	want(t, err, nil)
	if again != f {
		t.Fatalf("repeat = %+v, want %+v", again, f)
	}
	clash := func() {
		t.Helper()
		got, err := e.s.CreateFamily(e.ctx, u.ID, f.ID, f.ExpiresAt)
		want(t, err, pgstore.ErrConditionLost)
		if got != (pgstore.Family{}) {
			t.Fatalf("a family came with the error: %+v", got)
		}
	}
	want(t, e.s.MarkFamilyUsed(e.ctx, u.ID, f.ID, 1), nil)
	clash() // used
	want(t, e.s.AdvanceFamily(e.ctx, u.ID, f.ID, 1, f.ExpiresAt), nil)
	clash() // moved on, unused again
}

func TestDeletedItemsAreNeverRecreated(t *testing.T) {
	e := newEnv(t)
	u := e.user()
	f := e.family(u)
	stale := u
	stale.LastSeen = time.Time{}
	want(t, e.s.DeleteUser(e.ctx, u.ID), nil)
	e.now = e.now.Add(24 * time.Hour)
	want(t, e.s.TouchLastSeen(e.ctx, stale), pgstore.ErrNotFound)
	want(t, e.s.AdvanceFamily(e.ctx, u.ID, f.ID, 1, e.now.Add(time.Hour)), pgstore.ErrNotFound)
	want(t, e.s.MarkFamilyUsed(e.ctx, u.ID, f.ID, 1), pgstore.ErrNotFound)
	_, err := e.s.CreateFamily(e.ctx, u.ID, f.ID, e.now.Add(time.Hour))
	want(t, err, pgstore.ErrNotFound)
	_, err = e.s.IncrementRate(e.ctx, u.ID)
	want(t, err, pgstore.ErrNotFound)
	_, err = e.s.PutNew(e.ctx, u.ID, e.now, batch("a"))
	want(t, err, pgstore.ErrUserNotActive)
	if h := e.held(u.ID); h != gone || e.total() != 1 {
		t.Fatalf("recreated: %+v, %d rows", h, e.total())
	}
}

// A live user with a deletion record (a restored copy) works as usual until it is deleted again.
func TestDeletionRecordDoesNotInterfere(t *testing.T) {
	e := newEnv(t)
	key := e.GoogleKey()
	u := e.signIn(key)
	e.sql(`INSERT INTO trainer.deletion_records VALUES (CAST(:u AS text),
		to_timestamp(CAST(:at AS bigint)), to_timestamp(CAST(:until AS bigint)))`,
		db.Args{"u": u.ID, "at": e.now.Unix() - 100, "until": e.now.Unix() + 100})
	if e.signIn(key) != u {
		t.Fatal("sign-in changed")
	}
	f := e.family(u)
	want(t, e.s.MarkFamilyUsed(e.ctx, u.ID, f.ID, 1), nil)
	want(t, e.s.AdvanceFamily(e.ctx, u.ID, f.ID, 1, f.ExpiresAt), nil)
	_, err := e.s.IncrementRate(e.ctx, u.ID)
	want(t, err, nil)
	if d, err := e.s.IsDeleted(e.ctx, u.ID); err != nil || !d {
		t.Fatalf("IsDeleted = %v, %v", d, err)
	}
	want(t, e.s.DeleteUser(e.ctx, u.ID), nil) // replaces the old record
	records, err := e.s.ListDeletionRecords(e.ctx, "", 10)
	want(t, err, nil)
	expected := []pgstore.DeletionRecord{{UserID: u.ID, DeletedAt: e.now, ExpiresAt: e.now.Add(pgstore.DeletionKeep)}}
	if !slices.Equal(records, expected) || pgstore.DeletionKeep != 14*24*time.Hour {
		t.Fatalf("records = %v", records)
	}
}

// Expired rows are missing to reads before any clean-up, and clean-up removes exactly the expired ones.
func TestExpiryBoundaries(t *testing.T) {
	e := newEnv(t)
	u := e.user()
	f, err := e.s.CreateFamily(e.ctx, u.ID, newID(), testNow.Add(3*time.Hour))
	want(t, err, nil)
	doomed := e.user()
	want(t, e.s.DeleteUser(e.ctx, doomed.ID), nil) // record expires testNow+14d
	// Stored an hour past its expiry: until testNow+150m.
	want(t, e.s.ConsumeNonce(e.ctx, pgstore.NonceHash{1}, e.now.Add(90*time.Minute)), nil)
	_, err = e.s.IncrementRate(e.ctx, u.ID)
	want(t, err, nil)
	clean := func(at time.Time, expected pgstore.Expired) {
		t.Helper()
		e.now = at
		got, err := e.s.DeleteExpired(e.ctx, 1000)
		want(t, err, nil)
		if got != expected {
			t.Fatalf("at %v: removed %+v, want %+v", at, got, expected)
		}
	}
	minute := testNow.Truncate(time.Minute)
	clean(testNow, pgstore.Expired{})
	clean(minute.Add(60*time.Minute+59*time.Second), pgstore.Expired{}) // the counter is kept for an hour
	clean(minute.Add(61*time.Minute), pgstore.Expired{RateCounters: 1})
	clean(testNow.Add(150*time.Minute-time.Second), pgstore.Expired{})
	clean(testNow.Add(150*time.Minute), pgstore.Expired{Nonces: 1})
	clean(f.ExpiresAt.Add(-time.Second), pgstore.Expired{})
	clean(f.ExpiresAt, pgstore.Expired{Families: 1})

	until := testNow.Add(pgstore.DeletionKeep)
	for _, c := range []struct {
		at   time.Time
		live bool
	}{{until.Add(-time.Second), true}, {until, false}} {
		e.now = c.at
		deleted, err := e.s.IsDeleted(e.ctx, doomed.ID)
		want(t, err, nil)
		records, err := e.s.ListDeletionRecords(e.ctx, "", 10)
		want(t, err, nil)
		if deleted != c.live || (len(records) == 1) != c.live {
			t.Fatalf("at %v: IsDeleted = %v, records = %v", c.at, deleted, records)
		}
	}
	clean(until.Add(-time.Second), pgstore.Expired{})
	clean(until, pgstore.Expired{DeletionRecords: 1})
}

func TestCleanUpLimitsAndPages(t *testing.T) {
	e := newEnv(t)
	var ids []string
	for range 5 {
		u := e.user()
		e.family(u)
		ids = append(ids, u.ID)
		e.now = e.now.Add(time.Second)
	}
	for i := range 3 {
		want(t, e.s.ConsumeNonce(e.ctx, pgstore.NonceHash{byte(i)}, e.now.Add(time.Minute)), nil)
	}
	e.now = e.now.Add(3 * time.Hour)
	for _, expected := range []pgstore.Expired{{Families: 2, Nonces: 2}, {Families: 2, Nonces: 1}, {Families: 1}, {}} {
		got, err := e.s.DeleteExpired(e.ctx, 2)
		want(t, err, nil)
		if got != expected {
			t.Fatalf("removed %+v, want %+v", got, expected)
		}
	}

	// Only users seen on an earlier UTC day than before's, oldest first, up to the limit.
	for i, id := range ids {
		e.sql(`UPDATE trainer.users SET last_seen_on = CAST(CAST(:d AS text) AS date) WHERE id = CAST(:u AS text)`,
			db.Args{"u": id, "d": fmt.Sprintf("2029-12-%02d", 10+i)})
	}
	inactive := func(before time.Time, limit int, n int64) {
		t.Helper()
		got, err := deleteInactive(e.ctx, e.s, before, limit)
		want(t, err, nil)
		if got != n {
			t.Fatalf("DeleteInactive(%v, %d) = %d, want %d", before, limit, got, n)
		}
	}
	// 01:00 on the 14th, five hours ahead, is still the 13th in UTC.
	before := time.Date(2029, 12, 14, 1, 0, 0, 0, time.FixedZone("ahead", 5*3600))
	inactive(before, 2, 2)
	if e.held(ids[0]) != gone || e.held(ids[1]) != gone {
		t.Fatal("not the two oldest")
	}
	inactive(before, 1000, 1)
	inactive(before, 1000, 0)
	if e.held(ids[3]).users != 1 || e.held(ids[4]).users != 1 || e.held(ids[2]) != gone {
		t.Fatal("the wrong users went")
	}

	var listed []string
	for after := ""; ; after = listed[len(listed)-1] {
		page, err := e.s.ListDeletionRecords(e.ctx, after, 2)
		want(t, err, nil)
		for _, r := range page {
			listed = append(listed, r.UserID)
		}
		if len(page) < 2 {
			break
		}
	}
	if !slices.Equal(listed, slices.Sorted(slices.Values(ids[:3]))) {
		t.Fatalf("listed %d records, not the three deleted in order", len(listed))
	}
}

func TestLastSeen(t *testing.T) {
	e := newEnv(t)
	key := e.GoogleKey()
	u := e.signIn(key)
	stored := func() string {
		v, _ := e.sql(`SELECT to_char(last_seen_on, 'YYYY-MM-DD') FROM trainer.users`, nil)[0].Text(0)
		return v
	}
	ahead := time.FixedZone("ahead", 5*3600)
	behind := time.FixedZone("behind", -5*3600)
	for _, c := range []struct {
		now    time.Time
		seen   string
		writes int
	}{
		{testNow.Add(20 * time.Hour), "2030-01-02", 0},                 // same UTC day
		{time.Date(2030, 1, 3, 0, 30, 0, 0, ahead), "2030-01-02", 0},   // local 3rd, UTC still the 2nd
		{time.Date(2030, 1, 2, 23, 30, 0, 0, behind), "2030-01-03", 1}, // local 2nd, UTC the 3rd
		{time.Date(2030, 1, 9, 0, 0, 0, 0, time.UTC), "2030-01-09", 1},
		{time.Date(2030, 1, 5, 0, 0, 0, 0, time.UTC), "2030-01-09", 0}, // clock behind the caller's copy
	} {
		e.now = c.now
		e.rec.take()
		want(t, e.s.TouchLastSeen(e.ctx, u), nil)
		if n := len(e.rec.take()); n != c.writes {
			t.Fatalf("at %v: %d requests, want %d", c.now, n, c.writes)
		}
		if got := stored(); got != c.seen {
			t.Fatalf("at %v: last seen %s, want %s", c.now, got, c.seen)
		}
		var err error
		u, err = e.s.GetUser(e.ctx, u.ID)
		want(t, err, nil)
	}
	// A stale copy, and a sign-in, from an earlier clock never move it backwards.
	old := u
	old.LastSeen = time.Time{}
	e.now = time.Date(2030, 1, 5, 0, 0, 0, 0, time.UTC)
	want(t, e.s.TouchLastSeen(e.ctx, old), nil)
	e.signIn(key)
	if got := stored(); got != "2030-01-09" {
		t.Fatalf("last seen moved backwards to %s", got)
	}
	e.now = time.Date(2030, 2, 1, 23, 59, 59, 0, time.UTC)
	if e.signIn(key).LastSeen != time.Date(2030, 2, 1, 0, 0, 0, 0, time.UTC) || stored() != "2030-02-01" {
		t.Fatal("a sign-in did not count as being seen")
	}
}

func TestStoredExpiry(t *testing.T) {
	e := newEnv(t) // the clock reads 03:04:05
	u := e.user()
	at := func(h, m, s int) int64 { return time.Date(2030, 1, 2, h, m, s, 0, time.UTC).Unix() }
	check := func(name, column, table string, expected int64) {
		t.Helper()
		if got := e.n(`SELECT CAST(extract(epoch FROM `+column+`) AS bigint) FROM trainer.`+table, nil); got != expected {
			t.Errorf("%s: %d, want %d", name, got, expected)
		}
	}
	f, err := e.s.CreateFamily(e.ctx, u.ID, newID(), time.Date(2030, 1, 2, 5, 6, 7, 800, time.UTC))
	want(t, err, nil)
	check("created family", "expires_at", "families", at(5, 6, 7))
	want(t, e.s.AdvanceFamily(e.ctx, u.ID, f.ID, 1, time.Date(2030, 1, 2, 8, 9, 10, 0, time.UTC)), nil)
	check("advanced family", "expires_at", "families", at(8, 9, 10))
	want(t, e.s.ConsumeNonce(e.ctx, pgstore.NonceHash{9}, time.Date(2030, 1, 2, 3, 14, 15, 0, time.UTC)), nil)
	check("nonce", "expires_at", "nonces", at(4, 14, 15))
	_, err = e.s.IncrementRate(e.ctx, u.ID)
	want(t, err, nil)
	if got := e.n(`SELECT minute FROM trainer.rate_counters`, nil); got != at(3, 4, 0)/60 {
		t.Errorf("rate minute = %d", got)
	}
}

func TestStoredAttributes(t *testing.T) {
	e := newEnv(t)
	full := e.GoogleKey()
	_, tag, _ := strings.Cut(full, ".")
	numeric := strings.Repeat("1234567890", 2) + "1"
	// The last character carries two unused bits; setting one gives the same bytes, spelled differently.
	const alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
	loose := tag[:42] + string(alphabet[strings.IndexByte(alphabet, tag[42])+1])
	for _, c := range []struct{ name, key string }{
		{"plain numeric account id", numeric},
		{"email", "someone@example.invalid"},
		{"one-word name", "Madeup"},
		{"name with space", "Made Up"},
		{"empty", ""},
		{"bare tag", tag},
		{"version 0", "0." + tag},
		{"version 01", "01." + tag},
		{"version 1000", "1000." + tag},
		{"version empty", "." + tag},
		{"version negative", "-1." + tag},
		{"version Arabic-Indic digit", "\u0661." + tag},
		{"version fullwidth digit", "\uff11." + tag},
		{"version with a letter", "1a." + tag},
		{"tag of 42", "1." + tag[:42]},
		{"tag of 44", "1." + tag + "A"},
		{"padding added", full + "="},
		{"padding inside the length", "1." + tag[:42] + "="},
		{"standard plus", "1.+" + tag[1:]},
		{"standard slash", "1./" + tag[1:]},
		{"non-canonical final character", "1." + loose},
		{"trailing newline", full + "\n"},
		{"newline inside the length", "1." + tag[:42] + "\n"},
		{"carriage return inside the length", "1." + tag[:42] + "\r"},
		{"newline added inside the tag", "1." + tag[:20] + "\n" + tag[20:]},
		{"extra dot", full + "."},
		{"two dots", "1.1." + tag},
	} {
		if _, err := e.s.FindOrCreateUser(e.ctx, c.key); !errors.Is(err, pgstore.ErrInvalid) {
			t.Errorf("%s: error = %v, want %v", c.name, err, pgstore.ErrInvalid)
		}
		if sent := e.rec.take(); len(sent) != 0 {
			t.Fatalf("%s: %d requests", c.name, len(sent))
		}
	}

	// The last has the same tag as the first under another version.
	keys := []string{full, "12." + e.GoogleKey()[2:], "999." + e.GoogleKey()[2:], "2." + tag}
	ids := map[string]bool{}
	for _, key := range keys {
		u := e.signIn(key)
		again := e.signIn(key)
		read, err := e.s.GetUser(e.ctx, u.ID)
		want(t, err, nil)
		if again != u || read != u {
			t.Fatalf("%+v, %+v, %+v differ", u, again, read)
		}
		stored, _ := e.sql(`SELECT google_key FROM trainer.users WHERE id = CAST(:u AS text)`, db.Args{"u": u.ID})[0].Text(0)
		if stored != key {
			t.Fatal("the key is not stored as given")
		}
		ids[u.ID] = true
	}
	if len(ids) != len(keys) {
		t.Fatalf("%d users for %d keys", len(ids), len(keys))
	}

	// Data minimisation: these are all the columns there are.
	got := map[string]string{}
	for _, r := range e.sql(`SELECT CAST(table_name AS text), string_agg(column_name, ' ' ORDER BY column_name)
		FROM information_schema.columns WHERE table_schema = 'trainer' GROUP BY table_name`, nil) {
		table, _ := r.Text(0)
		got[table], _ = r.Text(1)
	}
	expected := map[string]string{
		"users":               "created_at google_key id last_seen_on",
		"families":            "advanced_at created_at expires_at generation id revoked used user_id",
		"results":             "active_seconds activity completed exercises finished_at_epoch_ms id programme_id received_at session_id started_at_epoch_ms user_id",
		"progress_programmes": "cleared_at_epoch_ms id user_id",
		"progress_days":       "changed_at_epoch_ms day done programme_id user_id",
		"nonces":              "expires_at hash",
		"rate_counters":       "count minute user_id",
		"deletion_records":    "deleted_at expires_at user_id",
		"inactive_deletions":  "count day",
		"schema_migrations":   "applied_at checksum version",
		"web_sessions":        "created_at hash last_used_at user_id",
	}
	if !maps.Equal(got, expected) {
		t.Fatalf("columns = %v", got)
	}
}

// batch returns one plain result per id.
func batch(ids ...string) []pgstore.Result {
	out := make([]pgstore.Result, len(ids))
	for i, id := range ids {
		out[i] = pgstore.Result{ResultID: id, SessionID: "s", ProgrammeID: "p", Activity: "training"}
	}
	return out
}

func manyExercises(n int) []pgstore.Exercise {
	out := make([]pgstore.Exercise, n)
	for i := range out {
		v := int64(i)
		out[i] = pgstore.Exercise{ExerciseID: fmt.Sprintf("e%d", i), SetsCompleted: v + 1, RepsCompleted: v + 1000, WorkSeconds: v + 2000, Skipped: i%2 == 1}
	}
	return out
}

// stored reads a user's results as text, one line per result, keyed by result id.
func (e *env) stored(userID string) map[string]string {
	e.t.Helper()
	out := map[string]string{}
	for _, r := range e.sql(`SELECT id, concat_ws('|', session_id, programme_id, started_at_epoch_ms, finished_at_epoch_ms,
		active_seconds, CAST(completed AS text), activity, CAST(extract(epoch FROM received_at) AS bigint)), CAST(exercises AS text)
		FROM trainer.results WHERE user_id = CAST(:u AS text)`, db.Args{"u": userID}) {
		id, _ := r.Text(0)
		fields, _ := r.Text(1)
		text, _ := r.Text(2)
		var exercises []map[string]any
		if err := json.Unmarshal([]byte(text), &exercises); err != nil {
			e.t.Fatal(err)
		}
		out[id] = fields + " " + fmt.Sprint(exercises)
	}
	return out
}

// wantStored spells out the stored form independently of the code under test.
func wantStored(received int64, r pgstore.Result) string {
	exercises := []map[string]any{}
	for _, e := range r.Exercises {
		exercises = append(exercises, map[string]any{
			"exerciseId": e.ExerciseID, "setsCompleted": float64(e.SetsCompleted), "repsCompleted": float64(e.RepsCompleted),
			"workSeconds": float64(e.WorkSeconds), "skipped": e.Skipped,
		})
	}
	return fmt.Sprintf("%s|%s|%d|%d|%d|%t|%s|%d %v", r.SessionID, r.ProgrammeID, r.StartedAtEpochMs, r.FinishedAtEpochMs,
		r.ActiveSeconds, r.Completed, r.Activity, received, exercises)
}

func TestPutNewStoresEveryAttribute(t *testing.T) {
	received := time.Date(2029, 12, 31, 23, 59, 59, 999_000_000, time.FixedZone("ahead", 3600))
	full := func(i int, ex []pgstore.Exercise) pgstore.Result {
		v := int64(i)
		return pgstore.Result{
			ResultID: fmt.Sprintf("r.%d_x:y-Z", i), SessionID: fmt.Sprintf("session%d", i), ProgrammeID: fmt.Sprintf("programme%d", i),
			StartedAtEpochMs: 1<<53 - 1000 + v, FinishedAtEpochMs: 1<<53 - 500 + v, ActiveSeconds: 100 + v,
			Completed: i%2 == 0, Activity: []string{"training", "post_run"}[i%2], Exercises: ex,
		}
	}
	fifty := []pgstore.Result{full(0, nil), full(1, []pgstore.Exercise{}), full(2, manyExercises(100))}
	for i := 3; i < 50; i++ {
		fifty = append(fifty, full(i, manyExercises(2)))
	}
	e := newEnv(t)
	for name, results := range map[string][]pgstore.Result{
		"one": {full(7, manyExercises(3))}, "fifty": fifty, "longest id": batch(strings.Repeat("A", 64)),
	} {
		u := e.user()
		e.rec.take()
		existing, err := e.s.PutNew(e.ctx, u.ID, received, results)
		want(t, err, nil)
		if existing != nil {
			t.Fatalf("%s: existing = %v", name, existing)
		}
		if sent := e.rec.take(); len(sent) != 1 || len(sent[0].args) != 6 {
			t.Fatalf("%s: not one statement with one batch parameter", name)
		}
		all := e.stored(u.ID)
		if len(all) != len(results) {
			t.Fatalf("%s: %d rows, want %d", name, len(all), len(results))
		}
		for _, r := range results {
			if got, expected := all[r.ResultID], wantStored(received.Unix(), r); got != expected {
				t.Fatalf("%s, %s: stored %s, want %s", name, r.ResultID, got, expected)
			}
		}
	}
}

func (e *env) putNew(userID string, results []pgstore.Result, existing []string, expected error) {
	e.t.Helper()
	got, err := e.s.PutNew(e.ctx, userID, e.now, results)
	want(e.t, err, expected)
	if !slices.Equal(got, existing) {
		e.t.Fatalf("existing = %v, want %v", got, existing)
	}
}

func TestPutNewNeverOverwrites(t *testing.T) {
	e := newEnv(t)
	u, other := e.user(), e.user()
	e.putNew(u.ID, batch("a", "b", "c"), nil, nil)
	before := e.stored(u.ID)

	changed := batch("new1", "c", "new2", "a")
	for i := range changed {
		changed[i].SessionID, changed[i].Activity, changed[i].Exercises = "different", "post_run", manyExercises(1)
	}
	e.now = e.now.Add(time.Hour)
	e.putNew(u.ID, changed, []string{"c", "a"}, nil)
	e.putNew(u.ID, batch("c", "b", "a"), []string{"c", "b", "a"}, nil)
	if !reflect.DeepEqual(e.stored(u.ID), before) {
		t.Fatalf("stored results changed: %v", e.stored(u.ID))
	}

	// The same id under another user is a different result.
	e.putNew(other.ID, changed, nil, nil)
	if len(e.stored(other.ID)) != len(changed) || !reflect.DeepEqual(e.stored(u.ID), before) {
		t.Fatal("the users are not independent")
	}

	nobody := newID()
	e.putNew(nobody, batch("a", "c"), nil, pgstore.ErrUserNotActive)
	e.putNew(nobody, batch("fresh"), nil, pgstore.ErrUserNotActive)
	if len(e.stored(nobody)) != 0 {
		t.Fatal("stored for a user that does not exist")
	}
}

// A stored row is this call's own only if every column, received_at included, is the same.
func TestPutNewOwnWriteNeedsEveryColumn(t *testing.T) {
	e := newEnv(t)
	u := e.user()
	r := pgstore.Result{ResultID: "r", SessionID: "s", ProgrammeID: "p", StartedAtEpochMs: 5, FinishedAtEpochMs: 9,
		ActiveSeconds: 3, Completed: true, Activity: "post_run", Exercises: manyExercises(2)}
	e.putNew(u.ID, []pgstore.Result{r}, nil, nil)
	e.putNew(u.ID, []pgstore.Result{r}, nil, nil)
	for name, change := range map[string]func(*pgstore.Result){
		"session":   func(r *pgstore.Result) { r.SessionID = "x" },
		"programme": func(r *pgstore.Result) { r.ProgrammeID = "x" },
		"started":   func(r *pgstore.Result) { r.StartedAtEpochMs++ },
		"finished":  func(r *pgstore.Result) { r.FinishedAtEpochMs++ },
		"active":    func(r *pgstore.Result) { r.ActiveSeconds++ },
		"completed": func(r *pgstore.Result) { r.Completed = false },
		"activity":  func(r *pgstore.Result) { r.Activity = "training" },
		"exercises": func(r *pgstore.Result) { r.Exercises = r.Exercises[:1] },
		"order":     func(r *pgstore.Result) { r.Exercises = []pgstore.Exercise{r.Exercises[1], r.Exercises[0]} },
	} {
		c := r
		change(&c)
		got, err := e.s.PutNew(e.ctx, u.ID, e.now, []pgstore.Result{c})
		want(t, err, nil)
		if !slices.Equal(got, []string{"r"}) {
			t.Errorf("%s differs: existing = %v", name, got)
		}
	}
	got, err := e.s.PutNew(e.ctx, u.ID, e.now.Add(time.Second), []pgstore.Result{r})
	want(t, err, nil)
	if !slices.Equal(got, []string{"r"}) {
		t.Errorf("a later upload: existing = %v", got)
	}
	// Within the same second it cannot be told from this call's own write.
	e.putNew(u.ID, []pgstore.Result{r}, nil, nil)
}

// With more candidates than the limit, those unused longest go first.
func TestDeleteInactiveTakesTheLongestUnusedFirst(t *testing.T) {
	e := newEnv(t)
	// Signed in newest first, so that neither insertion order nor id order is the answer.
	var ids []string
	for i := range 6 {
		e.now = testNow.Add(time.Duration(10-i) * 24 * time.Hour)
		ids = append(ids, e.user().ID)
	}
	e.now = testNow.Add(30 * 24 * time.Hour)
	for _, left := range []int{4, 2, 0} {
		n, err := deleteInactive(e.ctx, e.s, e.now, 2)
		want(t, err, nil)
		if n != 2 {
			t.Fatalf("deleted %d", n)
		}
		for i, id := range ids {
			if (e.held(id).users == 1) != (i < left) {
				t.Fatalf("with %d left, user %d (0 is the newest) is wrong", left, i)
			}
		}
	}
}

// The planner keeps no sample of any column about a user, so no value outlives its row there.
func TestPlannerKeepsNoKeys(t *testing.T) {
	e := newEnv(t)
	// Everyone's times differ, so that a column that is sampled has bounds to hold them.
	for i := range 20 {
		e.now = testNow.Add(time.Duration(i) * (24*time.Hour + time.Second))
		x := e.subject()
		kept := batch("result-kept-1", "result-kept-2")
		for j := range kept {
			kept[j].StartedAtEpochMs, kept[j].FinishedAtEpochMs, kept[j].ActiveSeconds = int64(i), int64(100+i), int64(i)
		}
		e.putNew(x.u.ID, kept, nil, nil)
		_, err := e.s.IncrementRate(e.ctx, x.u.ID)
		want(t, err, nil)
		want(t, e.s.ConsumeNonce(e.ctx, pgstore.NonceHash{byte(i)}, e.now.Add(time.Minute)), nil)
		if i%2 == 0 {
			want(t, e.s.DeleteUser(e.ctx, e.user().ID), nil)
		}
	}
	// The leaver's times are unlike anyone else's.
	signedUp := testNow.Add(12345678 * time.Second)
	uploaded, left := signedUp.Add(7919*time.Second), signedUp.Add(27449*time.Second)
	e.now = signedUp
	x := e.subject()
	// Two results, as a value seen only once may not be kept anyway.
	leaving := batch("result-of-the-leaver", "another-of-the-leaver")
	for j := range leaving {
		leaving[j].StartedAtEpochMs, leaving[j].FinishedAtEpochMs, leaving[j].ActiveSeconds = 1893456789123, 1893456999457, 43219
	}
	nonceExpiry := signedUp.Add(time.Minute)
	want(t, e.s.ConsumeNonce(e.ctx, pgstore.NonceHash{0xff}, nonceExpiry), nil)
	e.now = uploaded
	e.putNew(x.u.ID, leaving, nil, nil)
	_, err := e.s.IncrementRate(e.ctx, x.u.ID)
	want(t, err, nil)
	analyze := func() {
		for _, table := range []string{"users", "families", "results", "nonces", "deletion_records", "rate_counters", "inactive_deletions", "web_sessions", "schema_migrations"} {
			e.sql("ANALYZE trainer."+table, nil)
		}
	}
	analyze()
	e.now = left
	want(t, e.s.DeleteUser(e.ctx, x.u.ID), nil)

	count := func(sql string, args db.Args) int64 {
		rows, err := e.Admin.Query(e.ctx, sql, args)
		want(t, err, nil)
		n, _ := rows[0].Int(0)
		return n
	}
	if n := count(`SELECT count(*) FROM pg_catalog.pg_stats WHERE schemaname = 'trainer'`, nil); n == 0 {
		t.Fatal("ANALYZE kept nothing at all, so this shows nothing")
	}
	if n := count(`SELECT count(*) FROM pg_catalog.pg_stats WHERE schemaname = 'trainer' AND (tablename, attname) IN (
		('users', 'id'), ('users', 'google_key'), ('families', 'user_id'), ('families', 'id'), ('results', 'user_id'),
		('results', 'id'), ('results', 'session_id'), ('results', 'programme_id'), ('results', 'exercises'),
		('nonces', 'hash'), ('deletion_records', 'user_id'), ('rate_counters', 'user_id'))`, nil); n != 0 {
		t.Errorf("statistics of %d id, key or hash columns", n)
	}
	// The leaver's own times are looked for before the next ANALYZE, and the record's after it.
	held := func(name, sql string, args db.Args) {
		t.Helper()
		if n := count(`SELECT count(*) FROM pg_catalog.pg_stats s WHERE s.schemaname = 'trainer' AND strpos(concat(
			CAST(s.most_common_vals AS text), CAST(s.histogram_bounds AS text)), `+sql+`) > 0`, args); n != 0 {
			t.Errorf("the deleted user's %s is in %d statistics", name, n)
		}
	}
	for name, v := range map[string]string{"start": "1893456789123", "finish": "1893456999457", "active seconds": "43219"} {
		held(name, "CAST(:v AS text)", db.Args{"v": v})
	}
	const stamp = "CAST(pg_catalog.to_timestamp(CAST(:v AS bigint)) AS text)"
	held("sign-up time", stamp, db.Args{"v": signedUp.Unix()})
	held("upload time", stamp, db.Args{"v": uploaded.Unix()})
	// As above, but in the statistics of one column.
	heldIn := func(table, column, sql string, v any) {
		t.Helper()
		if n := count(`SELECT count(*) FROM pg_catalog.pg_stats s WHERE s.schemaname = 'trainer'
			AND s.tablename = CAST(:table AS text) AND s.attname = CAST(:column AS text) AND strpos(concat(
			CAST(s.most_common_vals AS text), CAST(s.histogram_bounds AS text)), `+sql+`) > 0`,
			db.Args{"table": table, "column": column, "v": v}); n != 0 {
			t.Errorf("the deleted user's %s.%s is in the statistics", table, column)
		}
	}
	heldIn("users", "last_seen_on", "CAST(:v AS text)", signedUp.Format(time.DateOnly))
	heldIn("families", "expires_at", stamp, x.f.ExpiresAt.Unix())
	heldIn("rate_counters", "minute", "CAST(:v AS text)", strconv.FormatInt(uploaded.Unix()/60, 10))
	// The nonce is kept for an hour past its expiry.
	heldIn("nonces", "expires_at", stamp, nonceExpiry.Add(time.Hour).Unix())
	analyze()
	held("deletion time", stamp, db.Args{"v": left.Unix()})
	heldIn("deletion_records", "expires_at", stamp, left.Add(pgstore.DeletionKeep).Unix())
	if n := count(`SELECT count(*) FROM pg_catalog.pg_stats WHERE schemaname = 'trainer' AND (tablename, attname) IN (
		('users', 'created_at'), ('families', 'created_at'), ('families', 'revoked'), ('results', 'started_at_epoch_ms'),
		('results', 'finished_at_epoch_ms'), ('results', 'active_seconds'), ('results', 'completed'),
		('results', 'received_at'), ('deletion_records', 'deleted_at'), ('users', 'last_seen_on'),
		('families', 'expires_at'), ('rate_counters', 'minute'), ('deletion_records', 'expires_at'),
		('nonces', 'expires_at'))`, nil); n != 0 {
		t.Errorf("statistics of %d activity columns", n)
	}
	// Every other column, and any added later, needs the same.
	if n := count(`SELECT count(*) FROM pg_catalog.pg_attribute a JOIN pg_catalog.pg_class c ON c.oid = a.attrelid
		WHERE c.relnamespace = CAST('trainer' AS regnamespace) AND c.relkind = 'r' AND a.attnum > 0
		AND NOT a.attisdropped AND c.relname <> 'schema_migrations' AND a.attstattarget IS DISTINCT FROM 0`, nil); n != 0 {
		t.Errorf("%d columns are sampled", n)
	}
	for name, v := range map[string]string{"key": strings.TrimPrefix(x.key, "1."), "user id": x.u.ID} {
		if n := count(`SELECT count(*) FROM pg_catalog.pg_stats s WHERE strpos(concat(CAST(s.most_common_vals AS text),
			CAST(s.histogram_bounds AS text), CAST(s.most_common_elems AS text)), CAST(:v AS text)) > 0`, db.Args{"v": v}); n != 0 {
			t.Errorf("the deleted %s is in %d statistics", name, n)
		}
	}
}
