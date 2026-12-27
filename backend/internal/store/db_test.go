package store

import (
	"context"
	"crypto/sha256"
	"errors"
	"fmt"
	"maps"
	"slices"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/aws/aws-sdk-go-v2/service/dynamodb"
)

const racers = 24

// recorder passes requests through to the real client and keeps them.
type recorder struct {
	API
	mu   sync.Mutex
	reqs []any
}

func (r *recorder) keep(in any) {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.reqs = append(r.reqs, in)
}

func (r *recorder) take() []any {
	r.mu.Lock()
	defer r.mu.Unlock()
	out := r.reqs
	r.reqs = nil
	return out
}

func (r *recorder) GetItem(ctx context.Context, in *dynamodb.GetItemInput, o ...func(*dynamodb.Options)) (*dynamodb.GetItemOutput, error) {
	r.keep(in)
	return r.API.GetItem(ctx, in, o...)
}
func (r *recorder) PutItem(ctx context.Context, in *dynamodb.PutItemInput, o ...func(*dynamodb.Options)) (*dynamodb.PutItemOutput, error) {
	r.keep(in)
	return r.API.PutItem(ctx, in, o...)
}
func (r *recorder) UpdateItem(ctx context.Context, in *dynamodb.UpdateItemInput, o ...func(*dynamodb.Options)) (*dynamodb.UpdateItemOutput, error) {
	r.keep(in)
	return r.API.UpdateItem(ctx, in, o...)
}
func (r *recorder) DeleteItem(ctx context.Context, in *dynamodb.DeleteItemInput, o ...func(*dynamodb.Options)) (*dynamodb.DeleteItemOutput, error) {
	r.keep(in)
	return r.API.DeleteItem(ctx, in, o...)
}
func (r *recorder) TransactWriteItems(ctx context.Context, in *dynamodb.TransactWriteItemsInput, o ...func(*dynamodb.Options)) (*dynamodb.TransactWriteItemsOutput, error) {
	r.keep(in)
	return r.API.TransactWriteItems(ctx, in, o...)
}

type env struct {
	t      *testing.T
	client *dynamodb.Client
	table  string
	rec    *recorder
	now    time.Time // change only while no other goroutine uses the store
	s      *Store
	ctx    context.Context
}

var testNow = time.Date(2030, 1, 2, 3, 4, 5, 0, time.UTC)

func newEnv(t *testing.T) *env {
	t.Helper()
	client := localClient(t)
	e := &env{t: t, client: client, table: newTable(t, client), rec: &recorder{API: client}, now: testNow, ctx: context.Background()}
	e.s = New(e.rec, e.table, WithClock(func() time.Time { return e.now }))
	return e
}

func (e *env) user(googleKey string) User {
	e.t.Helper()
	u, err := e.s.FindOrCreateUser(e.ctx, googleKey)
	want(e.t, err, nil)
	return u
}

func (e *env) family(u User) Family {
	e.t.Helper()
	f, err := e.s.CreateFamily(e.ctx, u.ID, newID(), e.now.Add(time.Hour))
	want(e.t, err, nil)
	return f
}

// scan returns every item, keyed by "pk|sk".
func (e *env) scan() map[string]item {
	e.t.Helper()
	out, err := e.client.Scan(e.ctx, &dynamodb.ScanInput{TableName: &e.table, ConsistentRead: new(true)})
	want(e.t, err, nil)
	if out.LastEvaluatedKey != nil {
		e.t.Fatal("scan was truncated")
	}
	all := map[string]item{}
	for _, it := range out.Items {
		pk, _ := getStr(it, "pk")
		sk, _ := getStr(it, "sk")
		all[pk+"|"+sk] = it
	}
	return all
}

func (e *env) remove(k item) {
	e.t.Helper()
	_, err := e.client.DeleteItem(e.ctx, &dynamodb.DeleteItemInput{TableName: &e.table, Key: k})
	want(e.t, err, nil)
}

func (e *env) put(it item) {
	e.t.Helper()
	_, err := e.client.PutItem(e.ctx, &dynamodb.PutItemInput{TableName: &e.table, Item: it})
	want(e.t, err, nil)
}

// race releases n goroutines together and returns their errors.
func race(n int, f func(i int) error) []error {
	errs := make([]error, n)
	start := make(chan struct{})
	var wg sync.WaitGroup
	for i := range n {
		wg.Go(func() {
			<-start
			errs[i] = f(i)
		})
	}
	close(start)
	wg.Wait()
	return errs
}

// oneWinner asserts exactly one nil and every other error matching loser.
func oneWinner(t *testing.T, errs []error, loser error) {
	t.Helper()
	wins := 0
	for _, err := range errs {
		switch {
		case err == nil:
			wins++
		case !errors.Is(err, loser):
			t.Errorf("loser got %v, want %v", err, loser)
		}
	}
	if wins != 1 {
		t.Fatalf("%d winners of %d, want 1", wins, len(errs))
	}
}

func TestRaceFirstSignIn(t *testing.T) {
	e := newEnv(t)
	for round := range 3 {
		gk := fakeKey("1", "racer"+strconv.Itoa(round))
		ids := make([]string, racers)
		for _, err := range race(racers, func(i int) error {
			u, err := e.s.FindOrCreateUser(e.ctx, gk)
			ids[i] = u.ID
			return err
		}) {
			want(t, err, nil)
		}
		if n := len(slices.Compact(slices.Sorted(slices.Values(ids)))); n != 1 {
			t.Fatalf("round %d: %d user ids, want 1", round, n)
		}
		var links, profiles int
		for _, it := range e.scan() {
			if v, _ := getStr(it, "pk"); v == "GOOGLE#"+gk {
				links++
			}
			if v, _ := getStr(it, "googleKey"); v == gk {
				profiles++
			}
		}
		if links != 1 || profiles != 1 {
			t.Fatalf("round %d: %d links, %d profiles", round, links, profiles)
		}
		if total := len(e.scan()); total != 2*(round+1) {
			t.Fatalf("round %d: %d items in the table", round, total)
		}
	}
}

func TestRaceAdvanceNonceRate(t *testing.T) {
	e := newEnv(t)
	u := e.user(fakeKey("1", "1"))
	f := e.family(u)

	oneWinner(t, race(racers, func(int) error {
		return e.s.AdvanceFamily(e.ctx, u.ID, f.ID, 1, e.now.Add(time.Hour))
	}), ErrConditionLost)
	got, err := e.s.GetFamily(e.ctx, u.ID, f.ID)
	want(t, err, nil)
	if got.Generation != 2 {
		t.Fatalf("generation = %d, want 2", got.Generation)
	}

	hash := NonceHash(sha256.Sum256([]byte("made-up nonce")))
	oneWinner(t, race(racers, func(int) error {
		return e.s.ConsumeNonce(e.ctx, hash, e.now.Add(time.Minute))
	}), ErrConditionLost)

	counts := make([]int64, racers)
	for _, err := range race(racers, func(i int) (err error) {
		counts[i], err = e.s.IncrementRate(e.ctx, u.ID)
		return err
	}) {
		want(t, err, nil)
	}
	slices.Sort(counts)
	for i, n := range counts {
		if n != int64(i+1) {
			t.Fatalf("returned counts are not 1..%d: %v", racers, counts)
		}
	}
	stored := e.scan()["USER#"+u.ID+"|RATE#"+strconv.FormatInt(e.now.Unix()/60, 10)]
	if n, _ := getNum(stored, "count"); n != racers {
		t.Fatalf("stored count = %d, want %d", n, racers)
	}
}

func TestRaceMarkUsedAndRevokeAgainstAdvance(t *testing.T) {
	e := newEnv(t)
	u := e.user(fakeKey("1", "1"))
	exp := e.now.Add(time.Hour)
	for round := range 8 {
		f := e.family(u)
		errs := race(8, func(i int) error {
			if i == round%8 {
				return e.s.AdvanceFamily(e.ctx, u.ID, f.ID, 1, exp)
			}
			return e.s.MarkFamilyUsed(e.ctx, u.ID, f.ID, 1)
		})
		want(t, errs[round%8], nil)
		for i, err := range errs {
			if i != round%8 && err != nil {
				want(t, err, ErrConditionLost)
			}
		}
		got, err := e.s.GetFamily(e.ctx, u.ID, f.ID)
		want(t, err, nil)
		if got.Generation != 2 || got.Used {
			t.Fatalf("round %d: an old generation marked the new one: %+v", round, got)
		}

		errs = race(8, func(i int) error {
			if i == round%8 {
				return e.s.RevokeFamily(e.ctx, u.ID, f.ID)
			}
			return e.s.AdvanceFamily(e.ctx, u.ID, f.ID, 2, exp)
		})
		want(t, errs[round%8], nil)
		for i, err := range errs {
			if i != round%8 && err != nil && !errors.Is(err, ErrNotFound) && !errors.Is(err, ErrConditionLost) {
				t.Fatalf("advance: %v", err)
			}
		}
		if _, ok := e.scan()["USER#"+u.ID+"|FAMILY#"+f.ID]; ok {
			t.Fatalf("round %d: a revoked family is back", round)
		}
	}
}

func TestRaceDeletingAgainstCreateAndAdvance(t *testing.T) {
	e := newEnv(t)
	families := func() (n int) {
		for k := range e.scan() {
			if strings.Contains(k, "|FAMILY#") {
				n++
			}
		}
		return n
	}
	total := 0
	for round := range 5 {
		u := e.user(fakeKey("1", strconv.Itoa(round)))
		f := e.family(u)
		exp := e.now.Add(time.Hour)
		atMark := 0
		errs := race(12, func(i int) error {
			switch {
			case i == 6:
				if err := e.s.MarkUserDeleting(e.ctx, u.ID); err != nil {
					return err
				}
				atMark = families()
				return nil
			case i%2 == 0:
				_, err := e.s.CreateFamily(e.ctx, u.ID, newID(), exp)
				return err
			}
			return e.s.AdvanceFamily(e.ctx, u.ID, f.ID, 1, exp)
		})
		want(t, errs[6], nil)
		created := 0
		for i, err := range errs {
			switch {
			case i == 6:
			case err == nil:
				if i%2 == 0 {
					created++
				}
			case i%2 == 1 && errors.Is(err, ErrConditionLost):
			default:
				want(t, err, ErrUserDeleting)
			}
		}
		total += 1 + created
		if end := families(); end != atMark || end != total {
			t.Fatalf("round %d: families at mark %d, at end %d, want %d: one was created after the mark", round, atMark, end, total)
		}
		_, err := e.s.CreateFamily(e.ctx, u.ID, newID(), exp)
		want(t, err, ErrUserDeleting)
		want(t, e.s.AdvanceFamily(e.ctx, u.ID, f.ID, 2, exp), ErrUserDeleting)
	}
}

// Each row of the error table gets a fresh user and family, puts them in one state and calls one operation.
func TestTypedErrors(t *testing.T) {
	e := newEnv(t)
	type subject struct {
		gk string
		u  User
		f  Family
	}
	later := func() time.Time { return e.now.Add(time.Hour) }
	missingUser := func(s *subject) { s.u.ID = newID() }
	missingFamily := func(s *subject) { s.f.ID = newID() }
	atExpiry := func(s *subject) { e.now = s.f.ExpiresAt }
	pastExpiry := func(s *subject) { e.now = s.f.ExpiresAt.Add(48 * time.Hour) }
	justBefore := func(s *subject) { e.now = s.f.ExpiresAt.Add(-time.Nanosecond) }
	deleting := func(s *subject) { want(t, e.s.MarkUserDeleting(e.ctx, s.u.ID), nil) }
	moved := func(s *subject) { want(t, e.s.AdvanceFamily(e.ctx, s.u.ID, s.f.ID, 1, s.f.ExpiresAt), nil) }

	getUser := func(s *subject) error { _, err := e.s.GetUser(e.ctx, s.u.ID); return err }
	signIn := func(s *subject) error { _, err := e.s.FindOrCreateUser(e.ctx, s.gk); return err }
	touch := func(s *subject) error { s.u.LastSeen = time.Time{}; return e.s.TouchLastSeen(e.ctx, s.u) }
	markDeleting := func(s *subject) error { return e.s.MarkUserDeleting(e.ctx, s.u.ID) }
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
	orphan := func(s *subject) { e.remove(profileKey(s.u.ID)) }

	for _, c := range []struct {
		name  string
		setup func(*subject)
		op    func(*subject) error
		want  error
	}{
		{"get user, missing", missingUser, getUser, ErrNotFound},
		{"get user, deleting", deleting, getUser, nil},
		{"sign in, deleting", deleting, signIn, ErrUserDeleting},
		{"sign in, link without profile", orphan, signIn, ErrUserDeleting},
		{"touch, missing", missingUser, touch, ErrNotFound},
		{"touch, deleting", deleting, touch, ErrUserDeleting},
		{"mark deleting, missing", missingUser, markDeleting, ErrNotFound},
		{"mark deleting, again", deleting, markDeleting, nil},
		{"create, missing user", missingUser, create, ErrNotFound},
		{"create, deleting", deleting, create, ErrUserDeleting},
		{"create, expiry not after now", nil, createAt, ErrInvalid},
		{"get, missing", missingFamily, get, ErrNotFound},
		{"get, just before expiry", justBefore, get, nil},
		{"get, at expiry", atExpiry, get, ErrNotFound},
		{"get, long expired", pastExpiry, get, ErrNotFound},
		{"advance, missing user", missingUser, advance(1), ErrNotFound},
		{"advance, missing family", missingFamily, advance(1), ErrNotFound},
		{"advance, just before expiry", justBefore, advance(1), nil},
		{"advance, at expiry", atExpiry, advance(1), ErrNotFound},
		{"advance, long expired", pastExpiry, advance(1), ErrNotFound},
		{"advance, old generation", moved, advance(1), ErrConditionLost},
		{"advance, future generation", nil, advance(2), ErrConditionLost},
		{"advance, deleting", deleting, advance(1), ErrUserDeleting},
		{"mark, missing", missingFamily, mark(1), ErrNotFound},
		{"mark, just before expiry", justBefore, mark(1), nil},
		{"mark, at expiry", atExpiry, mark(1), ErrNotFound},
		{"mark, expired and wrong generation", atExpiry, mark(2), ErrNotFound},
		{"mark, old generation", moved, mark(1), ErrConditionLost},
		{"mark, future generation", nil, mark(2), ErrConditionLost},
		{"mark, deleting is allowed", deleting, mark(1), nil},
		{"revoke, missing", missingFamily, revoke, ErrNotFound},
		{"revoke, expired", pastExpiry, revoke, nil},
		{"revoke, any generation", moved, revoke, nil},
		{"revoke, deleting", deleting, revoke, nil},
	} {
		t.Run(c.name, func(t *testing.T) {
			e.t, e.now = t, testNow
			s := &subject{gk: fakeKey("1", newID())}
			s.u = e.user(s.gk)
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
	u := e.user(fakeKey("1", "1"))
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

	hash := NonceHash(sha256.Sum256([]byte("made-up nonce")))
	exp := e.now.Add(time.Minute)
	want(t, e.s.ConsumeNonce(e.ctx, hash, e.now), ErrInvalid)
	want(t, e.s.ConsumeNonce(e.ctx, hash, exp), nil)
	want(t, e.s.ConsumeNonce(e.ctx, hash, exp), ErrConditionLost)
	e.now = exp // expired, still stored
	want(t, e.s.ConsumeNonce(e.ctx, hash, exp), ErrInvalid)

	for _, step := range []struct {
		at    time.Duration
		count int64
	}{{0, 1}, {54 * time.Second, 2}, {55 * time.Second, 1}} {
		e.now = testNow.Add(step.at)
		n, err := e.s.IncrementRate(e.ctx, u.ID)
		want(t, err, nil)
		if n != step.count {
			t.Fatalf("at +%v count = %d, want %d", step.at, n, step.count)
		}
	}
}

func clauses(t *testing.T, got *string, expected ...string) {
	t.Helper()
	if got == nil {
		t.Fatalf("no condition, want %q", expected)
	}
	parts := strings.Split(*got, " AND ")
	slices.Sort(parts)
	slices.Sort(expected)
	if !slices.Equal(parts, expected) {
		t.Fatalf("condition = %q, want the clauses %q", *got, expected)
	}
}

// R1, R2 and R3 as sent on the wire.
func TestRequestShapes(t *testing.T) {
	e := newEnv(t)
	u := e.user(fakeKey("1", "1"))
	f := e.family(u)
	e.rec.take()

	want(t, e.s.MarkFamilyUsed(e.ctx, u.ID, f.ID, 1), nil)
	reqs := e.rec.take()
	in, ok := reqs[0].(*dynamodb.UpdateItemInput)
	if len(reqs) != 1 || !ok {
		t.Fatalf("mark used sent %d requests, first %T", len(reqs), reqs[0])
	}
	clauses(t, in.ConditionExpression, "attribute_exists(pk)", "#generation = :generation", "#used = :false", "#expires > :now")

	want(t, e.s.AdvanceFamily(e.ctx, u.ID, f.ID, 1, f.ExpiresAt), nil)
	reqs = e.rec.take()
	if len(reqs) != 2 {
		t.Fatalf("advance sent %d requests, want the status read and one update", len(reqs))
	}
	if _, ok := reqs[0].(*dynamodb.GetItemInput); !ok {
		t.Fatalf("first request is %T", reqs[0])
	}
	if in, ok = reqs[1].(*dynamodb.UpdateItemInput); !ok {
		t.Fatalf("advance wrote with %T, want one UpdateItem", reqs[1])
	}
	clauses(t, in.ConditionExpression, "attribute_exists(pk)", "#generation = :expected", "#expires > :now")
	if in.ExpressionAttributeNames["#generation"] != "generation" || in.ExpressionAttributeNames["#expires"] != "expiresAt" {
		t.Fatalf("names = %v", in.ExpressionAttributeNames)
	}
	for name, v := range map[string]int64{":expected": 1, ":next": 2, ":now": e.now.Unix()} {
		if n, _ := getNum(in.ExpressionAttributeValues, name); n != v {
			t.Fatalf("%s = %d, want %d", name, n, v)
		}
	}

	want(t, e.s.RevokeFamily(e.ctx, u.ID, f.ID), nil)
	reqs = e.rec.take()
	del, ok := reqs[0].(*dynamodb.DeleteItemInput)
	if len(reqs) != 1 || !ok {
		t.Fatalf("revoke sent %d requests, first %T", len(reqs), reqs[0])
	}
	clauses(t, del.ConditionExpression, "attribute_exists(pk)")

	e.now = e.now.Add(24 * time.Hour)
	want(t, e.s.TouchLastSeen(e.ctx, u), nil)
	want(t, e.s.MarkUserDeleting(e.ctx, u.ID), nil)
	reqs = e.rec.take()
	if len(reqs) != 2 {
		t.Fatalf("touch and mark deleting sent %d requests", len(reqs))
	}
	for _, r := range reqs {
		c := r.(*dynamodb.UpdateItemInput).ConditionExpression
		if c == nil || !slices.Contains(strings.Split(*c, " AND "), "attribute_exists(pk)") || strings.Contains(*c, " OR ") {
			t.Fatalf("profile update condition = %v", c)
		}
	}
}

func TestDeletedItemsAreNeverRecreated(t *testing.T) {
	e := newEnv(t)
	u := e.user(fakeKey("1", "1"))
	f := e.family(u)
	stale := u
	stale.LastSeen = time.Time{}

	// The family alone is gone, so AdvanceFamily gets past the user read and its own condition decides.
	e.remove(familyKey(u.ID, f.ID))
	want(t, e.s.AdvanceFamily(e.ctx, u.ID, f.ID, 1, f.ExpiresAt), ErrNotFound)
	want(t, e.s.MarkFamilyUsed(e.ctx, u.ID, f.ID, 1), ErrNotFound)
	want(t, e.s.RevokeFamily(e.ctx, u.ID, f.ID), ErrNotFound)

	e.remove(accountKey(fakeKey("1", "1")))
	e.remove(profileKey(u.ID))
	e.now = e.now.Add(24 * time.Hour)
	want(t, e.s.TouchLastSeen(e.ctx, stale), ErrNotFound)
	want(t, e.s.MarkUserDeleting(e.ctx, u.ID), ErrNotFound)
	want(t, e.s.AdvanceFamily(e.ctx, u.ID, f.ID, 1, e.now.Add(time.Hour)), ErrNotFound)
	_, err := e.s.CreateFamily(e.ctx, u.ID, newID(), e.now.Add(time.Hour))
	want(t, err, ErrNotFound)
	if left := e.scan(); len(left) != 0 {
		t.Fatalf("recreated: %v", slices.Collect(maps.Keys(left)))
	}
}

// R8: only <version>.<tag> is accepted, and only that reaches the table.
func TestStoredAttributes(t *testing.T) {
	e := newEnv(t)
	full := fakeKey("1", "0")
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
		_, err := e.s.FindOrCreateUser(e.ctx, c.key)
		if !errors.Is(err, ErrInvalid) {
			t.Errorf("%s: error = %v, want %v", c.name, err, ErrInvalid)
		}
		if reqs, items := e.rec.take(), e.scan(); len(reqs) != 0 || len(items) != 0 {
			t.Fatalf("%s: %d requests and %d items", c.name, len(reqs), len(items))
		}
	}

	digest := sha256.Sum256([]byte("made up"))
	// The last has the same tag as the first under another version.
	keys := []string{full, fakeKey("12", "1"), fakeKey("999", "2"), fakeKey("2", "0")}
	ids := map[string]bool{}
	var u User
	for _, gk := range keys {
		u = e.user(gk)
		if again := e.user(gk); again != u {
			t.Fatalf("%q: second sign-in = %+v, want %+v", gk, again, u)
		}
		read, err := e.s.GetUser(e.ctx, u.ID)
		want(t, err, nil)
		if read != u {
			t.Fatalf("GetUser = %+v, want %+v", read, u)
		}
		ids[u.ID] = true
		if id, _ := getStr(e.scan()["GOOGLE#"+gk+"|USER"], "userId"); id != u.ID {
			t.Fatalf("link for %q points at %q, want %q", gk, id, u.ID)
		}
	}
	if len(ids) != len(keys) {
		t.Fatalf("%d users for %d keys", len(ids), len(keys))
	}

	f := e.family(u)
	got, err := e.s.GetFamily(e.ctx, u.ID, f.ID)
	want(t, err, nil)
	if got != f {
		t.Fatalf("GetFamily = %+v, want %+v", got, f)
	}
	want(t, e.s.MarkFamilyUsed(e.ctx, u.ID, f.ID, 1), nil)
	want(t, e.s.AdvanceFamily(e.ctx, u.ID, f.ID, 1, f.ExpiresAt), nil)
	want(t, e.s.ConsumeNonce(e.ctx, NonceHash(digest), e.now.Add(time.Minute)), nil)
	_, err = e.s.IncrementRate(e.ctx, u.ID)
	want(t, err, nil)
	e.now = e.now.Add(24 * time.Hour)
	want(t, e.s.TouchLastSeen(e.ctx, u), nil)
	e.putNew(u.ID, []Result{{ResultID: "r1", SessionID: "s", ProgrammeID: "p", Exercises: manyExercises(1)}}, nil, nil)
	want(t, e.s.MarkUserDeleting(e.ctx, u.ID), nil)

	expected := map[string]string{ // item type to attribute names, from DESIGN.md section 5
		"GOOGLE/USER":  "pk sk userId",
		"USER/PROFILE": "createdAt googleKey lastSeenAt pk sk status",
		"USER/FAMILY":  "createdAt expiresAt generation pk sk used",
		"NONCE/USED":   "expiresAt pk sk",
		"USER/RATE":    "count expiresAt pk sk",
		"USER/RESULT":  "activeSeconds completed exercises finishedAtEpochMs pk programmeId receivedAt sessionId sk startedAtEpochMs",
	}
	seen := map[string]bool{}
	for k, it := range e.scan() {
		pk, sk, _ := strings.Cut(k, "|")
		p, _, _ := strings.Cut(pk, "#")
		s, _, _ := strings.Cut(sk, "#")
		kind := p + "/" + s
		seen[kind] = true
		for name := range it {
			v, _ := getStr(it, name)
			if v == numeric || strings.HasPrefix(v, "fake-account-") {
				t.Errorf("%s: %s holds a plain account id", kind, name)
			}
		}
		if names := strings.Join(slices.Sorted(maps.Keys(it)), " "); names != expected[kind] {
			t.Errorf("%s has attributes %q, want %q", kind, names, expected[kind])
		}
	}
	if len(seen) != len(expected) {
		t.Fatalf("item types seen: %v", seen)
	}
}

// R7: BE-6's tombstone must not disturb anything.
func TestDeletedMarkerDoesNotInterfere(t *testing.T) {
	e := newEnv(t)
	u := e.user(fakeKey("1", "1"))
	marker := key("DELETED#"+u.ID, "DELETED")
	marker["expiresAt"] = num(e.now.Add(14 * 24 * time.Hour).Unix())
	e.put(marker)

	if again := e.user(fakeKey("1", "1")); again != u {
		t.Fatalf("sign-in = %+v", again)
	}
	f := e.family(u)
	want(t, e.s.MarkFamilyUsed(e.ctx, u.ID, f.ID, 1), nil)
	want(t, e.s.AdvanceFamily(e.ctx, u.ID, f.ID, 1, f.ExpiresAt), nil)
	_, err := e.s.GetFamily(e.ctx, u.ID, f.ID)
	want(t, err, nil)
	_, err = e.s.IncrementRate(e.ctx, u.ID)
	want(t, err, nil)
	e.now = e.now.Add(24 * time.Hour)
	want(t, e.s.TouchLastSeen(e.ctx, u), nil)
	want(t, e.s.RevokeFamily(e.ctx, u.ID, f.ID), nil)
	want(t, e.s.MarkUserDeleting(e.ctx, u.ID), nil)
	if got := e.scan()["DELETED#"+u.ID+"|DELETED"]; len(got) != len(marker) {
		t.Fatalf("marker changed: %v", got)
	}
}

func TestLastSeen(t *testing.T) {
	e := newEnv(t)
	u := e.user(fakeKey("1", "1"))
	stored := func() string {
		v, _ := getStr(e.scan()["USER#"+u.ID+"|PROFILE"], "lastSeenAt")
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
			t.Fatalf("at %v: lastSeenAt = %s, want %s", c.now, got, c.seen)
		}
		var err error
		u, err = e.s.GetUser(e.ctx, u.ID)
		want(t, err, nil)
	}
	// A stale copy with an earlier clock sends a request, which the condition turns into a no-op.
	old := u
	old.LastSeen = time.Time{}
	e.now = time.Date(2030, 1, 5, 0, 0, 0, 0, time.UTC)
	want(t, e.s.TouchLastSeen(e.ctx, old), nil)
	if got := stored(); got != "2030-01-09" {
		t.Fatalf("lastSeenAt moved backwards to %s", got)
	}
}

func TestEveryReadIsConsistent(t *testing.T) {
	e := newEnv(t)
	u := e.user(fakeKey("1", "1"))
	f := e.family(u)
	e.rec.take()
	e.user(fakeKey("1", "1"))
	_, err := e.s.GetUser(e.ctx, u.ID)
	want(t, err, nil)
	_, err = e.s.GetFamily(e.ctx, u.ID, f.ID)
	want(t, err, nil)
	want(t, e.s.AdvanceFamily(e.ctx, u.ID, f.ID, 1, f.ExpiresAt), nil)

	kinds := map[string]int{}
	for _, r := range e.rec.take() {
		in, ok := r.(*dynamodb.GetItemInput)
		if !ok {
			continue
		}
		pk, _ := getStr(in.Key, "pk")
		sk, _ := getStr(in.Key, "sk")
		kind, _, _ := strings.Cut(sk, "#")
		if strings.HasPrefix(pk, "GOOGLE#") {
			kind = "LINK"
		}
		kinds[kind]++
		if in.ConsistentRead == nil || !*in.ConsistentRead {
			t.Errorf("%s read is not strongly consistent", kind)
		}
	}
	if expected := map[string]int{"LINK": 1, "PROFILE": 3, "FAMILY": 1}; !maps.Equal(kinds, expected) {
		t.Fatalf("reads = %v, want %v", kinds, expected)
	}
}

func TestStoredExpiry(t *testing.T) {
	e := newEnv(t) // the clock reads 03:04:05
	u := e.user(fakeKey("1", "1"))
	at := func(h, m, s int) int64 { return time.Date(2030, 1, 2, h, m, s, 0, time.UTC).Unix() }
	stored := func(k string) int64 {
		n, ok := getNum(e.scan()[k], "expiresAt")
		if !ok {
			t.Fatalf("%s has no numeric expiresAt", k)
		}
		return n
	}
	check := func(name, k string, expected int64) {
		if got := stored(k); got != expected {
			t.Errorf("%s: expiresAt = %d, want %d", name, got, expected)
		}
	}
	f, err := e.s.CreateFamily(e.ctx, u.ID, newID(), time.Date(2030, 1, 2, 5, 6, 7, 800, time.UTC))
	want(t, err, nil)
	familyItem := "USER#" + u.ID + "|FAMILY#" + f.ID
	check("created family", familyItem, at(5, 6, 7))
	want(t, e.s.AdvanceFamily(e.ctx, u.ID, f.ID, 1, time.Date(2030, 1, 2, 8, 9, 10, 0, time.UTC)), nil)
	check("advanced family", familyItem, at(8, 9, 10))

	hash := NonceHash(sha256.Sum256([]byte("made-up nonce")))
	want(t, e.s.ConsumeNonce(e.ctx, hash, time.Date(2030, 1, 2, 3, 14, 15, 0, time.UTC)), nil)
	check("nonce", fmt.Sprintf("NONCE#%x|USED", hash[:]), at(4, 14, 15))

	_, err = e.s.IncrementRate(e.ctx, u.ID)
	want(t, err, nil)
	check("rate", "USER#"+u.ID+"|RATE#"+strconv.FormatInt(at(3, 4, 0)/60, 10), at(3, 6, 0))
}
