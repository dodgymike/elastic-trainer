package store

import (
	"context"
	"errors"
	"fmt"
	"maps"
	"reflect"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/aws/aws-sdk-go-v2/service/dynamodb"
	"github.com/aws/aws-sdk-go-v2/service/dynamodb/types"
)

// batch returns one plain result per id.
func batch(ids ...string) []Result {
	out := make([]Result, len(ids))
	for i, id := range ids {
		out[i] = Result{ResultID: id, SessionID: "s", ProgrammeID: "p"}
	}
	return out
}

func manyExercises(n int) []Exercise {
	out := make([]Exercise, n)
	for i := range out {
		v := int64(i)
		out[i] = Exercise{ExerciseID: fmt.Sprintf("e%d", i), SetsCompleted: v + 1, RepsCompleted: v + 1000, WorkSeconds: v + 2000, Skipped: i%2 == 1}
	}
	return out
}

// wantItem spells out the stored form independently of the code under test.
func wantItem(userID string, received int64, r Result) item {
	list := []types.AttributeValue{}
	for _, e := range r.Exercises {
		list = append(list, &types.AttributeValueMemberM{Value: item{
			"exerciseId": str(e.ExerciseID), "setsCompleted": num(e.SetsCompleted), "repsCompleted": num(e.RepsCompleted),
			"workSeconds": num(e.WorkSeconds), "skipped": boolean(e.Skipped),
		}})
	}
	return item{
		"pk": str("USER#" + userID), "sk": str("RESULT#" + r.ResultID),
		"sessionId": str(r.SessionID), "programmeId": str(r.ProgrammeID),
		"startedAtEpochMs": num(r.StartedAtEpochMs), "finishedAtEpochMs": num(r.FinishedAtEpochMs),
		"activeSeconds": num(r.ActiveSeconds), "completed": boolean(r.Completed),
		"exercises": &types.AttributeValueMemberL{Value: list}, "receivedAt": num(received),
	}
}

func (e *env) results() map[string]item {
	e.t.Helper()
	all := e.scan()
	maps.DeleteFunc(all, func(k string, _ item) bool { return !strings.Contains(k, "|RESULT#") })
	return all
}

func (e *env) putNew(userID string, results []Result, existing []string, expected error) {
	e.t.Helper()
	got, err := e.s.PutNew(e.ctx, userID, e.now, results)
	want(e.t, err, expected)
	if !slices.Equal(got, existing) {
		e.t.Fatalf("existing = %v, want %v", got, existing)
	}
}

func TestPutNewStoresEveryAttribute(t *testing.T) {
	received := time.Date(2029, 12, 31, 23, 59, 59, 999_000_000, time.FixedZone("ahead", 3600))
	full := func(i int, ex []Exercise) Result {
		v := int64(i)
		return Result{
			ResultID: fmt.Sprintf("r.%d_x:y-Z", i), SessionID: fmt.Sprintf("session%d", i), ProgrammeID: fmt.Sprintf("programme%d", i),
			StartedAtEpochMs: 1<<53 - 1000 + v, FinishedAtEpochMs: 1<<53 - 500 + v, ActiveSeconds: 100 + v,
			Completed: i%2 == 0, Exercises: ex,
		}
	}
	fifty := []Result{full(0, nil), full(1, []Exercise{}), full(2, manyExercises(100))}
	for i := 3; i < 50; i++ {
		fifty = append(fifty, full(i, manyExercises(2)))
	}
	e := newEnv(t)
	for name, results := range map[string][]Result{
		"one": {full(7, manyExercises(3))}, "fifty": fifty,
		"longest id": batch(strings.Repeat("A", 64)),
	} {
		u := e.user(fakeKey("1", name))
		existing, err := e.s.PutNew(e.ctx, u.ID, received, results)
		want(t, err, nil)
		if existing != nil {
			t.Fatalf("%s: existing = %v", name, existing)
		}
		all := e.results()
		n := 0
		for k := range all {
			if strings.HasPrefix(k, "USER#"+u.ID+"|") {
				n++
			}
		}
		if n != len(results) {
			t.Fatalf("%s: %d items, want %d", name, n, len(results))
		}
		for _, r := range results {
			got, expected := all["USER#"+u.ID+"|RESULT#"+r.ResultID], wantItem(u.ID, received.Unix(), r)
			if !reflect.DeepEqual(got, expected) {
				t.Fatalf("%s, %s: stored %v, want %v", name, r.ResultID, got, expected)
			}
		}
	}
}

func TestPutNewNeverOverwrites(t *testing.T) {
	e := newEnv(t)
	u, other := e.user(fakeKey("1", "1")), e.user(fakeKey("1", "2"))
	e.putNew(u.ID, batch("a", "b", "c"), nil, nil)
	before := e.results()

	changed := batch("new1", "c", "new2", "a")
	for i := range changed {
		changed[i].SessionID, changed[i].Completed, changed[i].Exercises = "different", true, manyExercises(1)
	}
	e.now = e.now.Add(time.Hour)
	e.putNew(u.ID, changed, []string{"c", "a"}, nil)
	e.putNew(u.ID, batch("c", "b", "a"), []string{"c", "b", "a"}, nil)
	if !reflect.DeepEqual(e.results(), before) {
		t.Fatalf("stored results changed: %v", e.results())
	}

	// The same id under another user is a different result.
	e.putNew(other.ID, changed, nil, nil)
	all := e.results()
	if len(all) != len(before)+len(changed) || !reflect.DeepEqual(all["USER#"+u.ID+"|RESULT#a"], before["USER#"+u.ID+"|RESULT#a"]) {
		t.Fatalf("the users are not independent: %v", slices.Collect(maps.Keys(all)))
	}

	// Not active wins over existing ids, and nothing is written.
	want(t, e.s.MarkUserDeleting(e.ctx, u.ID), nil)
	e.remove(profileKey(other.ID))
	stored := e.results()
	for _, id := range []string{u.ID, other.ID, newID()} {
		e.putNew(id, batch("a", "c"), nil, ErrUserNotActive)
		e.putNew(id, batch("a", "fresh"), nil, ErrUserNotActive)
		e.putNew(id, batch("fresh"), nil, ErrUserNotActive)
	}
	if !reflect.DeepEqual(e.results(), stored) {
		t.Fatalf("results changed for a user who is not active")
	}
}

func TestPutNewInvalidSendsNothing(t *testing.T) {
	ids := make([]string, 51)
	for i := range ids {
		ids[i] = fmt.Sprint(i)
	}
	cases := map[string]struct {
		user    string
		results []Result
	}{
		"empty user":    {"", batch("a")},
		"bad user":      {"someone@example.invalid", batch("a")},
		"long user":     {markerUser + "0", batch("a")},
		"nil results":   {markerUser, nil},
		"no results":    {markerUser, []Result{}},
		"51 results":    {markerUser, batch(ids...)},
		"repeated":      {markerUser, batch("a", "b", "a")},
		"empty id":      {markerUser, batch("a", "")},
		"65 characters": {markerUser, batch(strings.Repeat("A", 65))},
	}
	for _, c := range []string{" ", "/", "#", "|", "+", "=", "\n", "\x00", "é", "\uff11"} {
		cases[fmt.Sprintf("id with %q", c)] = struct {
			user    string
			results []Result
		}{markerUser, batch("ok", "a"+c)}
	}
	for name, c := range cases {
		f := &fakeAPI{}
		existing, err := fakeStore(f).PutNew(context.Background(), c.user, testNow, c.results)
		if !errors.Is(err, ErrInvalid) || existing != nil || f.calls != 0 {
			t.Errorf("%s: %v, %v after %d requests", name, existing, err, f.calls)
		}
	}
}

// snapshotAPI copies each transaction as it was when sent.
type snapshotAPI struct {
	*fakeAPI
	sent []dynamodb.TransactWriteItemsInput
}

func (a *snapshotAPI) TransactWriteItems(ctx context.Context, in *dynamodb.TransactWriteItemsInput, o ...func(*dynamodb.Options)) (*dynamodb.TransactWriteItemsOutput, error) {
	c := *in
	if in.ClientRequestToken != nil {
		c.ClientRequestToken = new(*in.ClientRequestToken)
	}
	a.sent = append(a.sent, c)
	return a.fakeAPI.TransactWriteItems(ctx, in, o...)
}

func TestPutNewRequestShape(t *testing.T) {
	f := &fakeAPI{}
	f.write = func() error {
		if f.writes < 3 {
			return conflicts["conflict"]
		}
		return nil
	}
	a := &snapshotAPI{fakeAPI: f}
	s := fakeStore(a)
	for range 2 {
		_, err := s.PutNew(context.Background(), markerUser, testNow, batch("a", "b"))
		want(t, err, nil)
	}
	if len(a.sent) != 4 || f.calls != 4 {
		t.Fatalf("%d transactions of %d requests, want 3 attempts then 1 and nothing else", len(a.sent), f.calls)
	}
	tokens := map[string]int{}
	for _, in := range a.sent {
		if in.ClientRequestToken == nil || len(*in.ClientRequestToken) == 0 || len(*in.ClientRequestToken) > 36 {
			t.Fatalf("token = %v", in.ClientRequestToken)
		}
		tokens[*in.ClientRequestToken]++
		if len(in.TransactItems) != 3 {
			t.Fatalf("%d actions, want 3", len(in.TransactItems))
		}
		check := in.TransactItems[0].ConditionCheck
		if check == nil {
			t.Fatal("the first action is not the profile check")
		}
		clauses(t, check.ConditionExpression, "attribute_exists(pk)", "#status = :active")
		pk, _ := getStr(check.Key, "pk")
		sk, _ := getStr(check.Key, "sk")
		active, _ := getStr(check.ExpressionAttributeValues, ":active")
		if pk != "USER#"+markerUser || sk != "PROFILE" || active != "active" || check.ExpressionAttributeNames["#status"] != "status" {
			t.Fatalf("check = %s %s %q %v", pk, sk, active, check.ExpressionAttributeNames)
		}
		old := []types.ReturnValuesOnConditionCheckFailure{check.ReturnValuesOnConditionCheckFailure}
		for _, act := range in.TransactItems[1:] {
			if act.Put == nil {
				t.Fatalf("action is not a put: %+v", act)
			}
			clauses(t, act.Put.ConditionExpression, "attribute_not_exists(pk)")
			old = append(old, act.Put.ReturnValuesOnConditionCheckFailure)
		}
		for _, v := range old {
			if v != "" && v != types.ReturnValuesOnConditionCheckFailureNone {
				t.Fatalf("old values requested: %q", v)
			}
		}
	}
	if len(tokens) != 2 || tokens[*a.sent[0].ClientRequestToken] != 3 {
		t.Fatalf("tokens per call = %v, want one for the 3 attempts and another for the next call", tokens)
	}
}

func TestCreateFamilyRequestToken(t *testing.T) {
	f := &fakeAPI{}
	f.write = func() error {
		if f.writes < 3 {
			return conflicts["conflict"]
		}
		return nil
	}
	a := &snapshotAPI{fakeAPI: f}
	s := fakeStore(a)
	for range 2 {
		_, err := s.CreateFamily(context.Background(), markerUser, markerFamily, hourAhead)
		want(t, err, nil)
	}
	if len(a.sent) != 4 {
		t.Fatalf("%d transactions, want 3 attempts then 1", len(a.sent))
	}
	tokens := map[string]int{}
	for _, in := range a.sent {
		if in.ClientRequestToken == nil || len(*in.ClientRequestToken) == 0 || len(*in.ClientRequestToken) > 36 {
			t.Fatalf("token = %v", in.ClientRequestToken)
		}
		tokens[*in.ClientRequestToken]++
	}
	if len(tokens) != 2 || tokens[*a.sent[0].ClientRequestToken] != 3 {
		t.Fatalf("tokens per call = %v, want one for the 3 attempts and another for the next call", tokens)
	}
}

func cancelledWith(codes ...string) error {
	c := &types.TransactionCanceledException{}
	for _, code := range codes {
		r := types.CancellationReason{}
		if code != "" {
			r.Code = new(code)
		}
		c.CancellationReasons = append(c.CancellationReasons, r)
	}
	return c
}

func TestPutNewCancellationReasons(t *testing.T) {
	const ok, exists, conflict, throttled = "None", "ConditionalCheckFailed", "TransactionConflict", "ThrottlingError"
	failed := &Error{} // stands for any *Error
	for _, c := range []struct {
		name     string
		replies  []error // the last one repeats
		existing []string
		want     error
		writes   int
	}{
		{"conflict only", []error{cancelledWith(ok, conflict, ok)}, nil, ErrBusy, maxAttempts},
		{"conflict on the check only", []error{cancelledWith(conflict, ok, ok)}, nil, ErrBusy, maxAttempts},
		{"throttled put", []error{cancelledWith(ok, throttled, ok)}, nil, failed, 1},
		{"throttled check", []error{cancelledWith(throttled, ok, ok)}, nil, failed, 1},
		{"throughput exception", []error{&types.ProvisionedThroughputExceededException{}}, nil, failed, 1},
		{"existing and a conflict", []error{cancelledWith(ok, exists, conflict)}, []string{"r1"}, nil, 1},
		{"existing and throttling", []error{cancelledWith(ok, throttled, exists)}, []string{"r2"}, nil, 1},
		{"check conflict, existing, then clear", []error{cancelledWith(conflict, exists, exists), cancelledWith(ok, ok, exists)}, []string{"r2"}, nil, 2},
		{"check conflict and existing for good", []error{cancelledWith(conflict, exists, exists)}, nil, ErrBusy, maxAttempts},
		{"check failed and existing", []error{cancelledWith(exists, exists, exists)}, nil, ErrUserNotActive, 1},
		{"check failed, conflict and existing", []error{cancelledWith(exists, conflict, exists)}, nil, ErrUserNotActive, 1},
		{"check throttled and existing", []error{cancelledWith(throttled, exists, exists)}, nil, failed, 1},
		{"check invalid and existing", []error{cancelledWith("ValidationError", exists, exists)}, nil, failed, 1},
		{"check without a code", []error{cancelledWith("", exists, exists)}, nil, failed, 1},
		{"no reasons", []error{cancelledWith()}, nil, failed, 1},
	} {
		t.Run(c.name, func(t *testing.T) {
			t.Parallel()
			f := &fakeAPI{}
			f.write = func() error { return c.replies[min(f.writes, len(c.replies))-1] }
			existing, err := fakeStore(f).PutNew(context.Background(), markerUser, testNow, batch("r1", "r2"))
			var e *Error
			if c.want == error(failed) {
				if !errors.As(err, &e) {
					t.Fatalf("error = %v, want *Error", err)
				}
			} else {
				want(t, err, c.want)
			}
			if !slices.Equal(existing, c.existing) || f.writes != c.writes {
				t.Fatalf("existing = %v after %d writes, want %v after %d", existing, f.writes, c.existing, c.writes)
			}
		})
	}
}

// definite reports an outcome that says whether the call wrote.
func definite(err error) bool { return err == nil || errors.Is(err, ErrUserNotActive) }

func TestRaceUploadsAgainstDeleting(t *testing.T) {
	e := newEnv(t)
	const uploaders, size, limit = 6, 3, 40
	for round := range 3 {
		u := e.user(fakeKey("1", fmt.Sprint("race", round)))
		type call struct {
			ids []string
			err error
		}
		calls := make([][]call, uploaders)
		landed := make(chan struct{})
		var once sync.Once
		var atMark map[string]item
		var wg sync.WaitGroup
		for w := range uploaders {
			wg.Go(func() {
				defer once.Do(func() { close(landed) }) // never leave the marker waiting
				for n := range limit {
					ids := []string{}
					for i := range size {
						ids = append(ids, fmt.Sprintf("w%d-%d-%d", w, n, i))
					}
					existing, err := e.s.PutNew(e.ctx, u.ID, e.now, batch(ids...))
					if existing != nil {
						t.Errorf("fresh ids reported as stored: %v", existing)
					}
					calls[w] = append(calls[w], call{ids, err})
					if errors.Is(err, ErrUserNotActive) {
						return
					}
					once.Do(func() { close(landed) })
				}
				t.Errorf("uploader %d was never refused", w)
			})
		}
		<-landed
		want(t, e.s.MarkUserDeleting(e.ctx, u.ID), nil)
		atMark = e.results()
		wg.Wait()

		end := e.results()
		if !reflect.DeepEqual(atMark, end) {
			t.Fatalf("round %d: %d results at the mark, %d at the end", round, len(atMark), len(end))
		}
		stored := 0
		for _, c := range slices.Concat(calls...) {
			n := 0
			for _, id := range c.ids {
				if _, ok := end["USER#"+u.ID+"|RESULT#"+id]; ok {
					n++
				}
			}
			if n != 0 && n != size || definite(c.err) && (n == size) != (c.err == nil) {
				t.Fatalf("round %d: %d of %d stored, call returned %v", round, n, size, c.err)
			}
			stored += n
		}
		if stored == 0 {
			t.Fatalf("round %d: nothing landed before the mark", round)
		}
	}
}

func TestRaceOverlappingUploads(t *testing.T) {
	e := newEnv(t)
	u := e.user(fakeKey("1", "1"))
	const callers, size, total = 8, 6, 20
	wrote := make([][]string, callers)
	for _, err := range race(callers, func(c int) error {
		pending := []Result{}
		for i := range size {
			r := batch(fmt.Sprint("id", (c*3+i)%total))[0]
			r.SessionID = fmt.Sprint("caller", c)
			pending = append(pending, r)
		}
		for len(pending) > 0 {
			existing, err := e.s.PutNew(e.ctx, u.ID, e.now, slices.Clone(pending))
			if errors.Is(err, ErrBusy) {
				continue
			}
			if err != nil {
				return err
			}
			if len(existing) == 0 {
				for _, r := range pending {
					wrote[c] = append(wrote[c], r.ResultID)
				}
				return nil
			}
			n := len(pending)
			pending = slices.DeleteFunc(pending, func(r Result) bool { return slices.Contains(existing, r.ResultID) })
			if len(pending) == n {
				return fmt.Errorf("unknown ids %v", existing)
			}
		}
		return nil
	}) {
		want(t, err, nil)
	}
	stored := e.results()
	claimed := 0
	for c, ids := range wrote {
		for _, id := range ids {
			claimed++
			if by, _ := getStr(stored["USER#"+u.ID+"|RESULT#"+id], "sessionId"); by != fmt.Sprint("caller", c) {
				t.Errorf("caller %d was told it wrote %s, but it holds %q", c, id, by)
			}
		}
	}
	if len(stored) != total || claimed != total {
		t.Fatalf("%d stored, %d claimed as written, want %d each", len(stored), claimed, total)
	}
}
