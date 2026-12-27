package results

import (
	"context"
	"errors"
	"fmt"
	"slices"
	"strings"
	"testing"
	"time"
)

// fakeStore enforces the Store contract: 1-50 distinct ids, all-or-nothing, never overwrite.
type fakeStore struct {
	t       *testing.T
	stored  map[string]Result
	max     int     // most results stored; 0 means no limit
	perCall int     // most existing ids reported per call; 0 means all
	errs    []error // errs[i] fails call i
	unknown []string
	calls   [][]Result // as received, not copied
	sent    []string   // JSON of each call at the time it was made
}

func newFakeStore(t *testing.T, existing ...string) *fakeStore {
	s := &fakeStore{t: t, stored: map[string]Result{}}
	for _, id := range existing {
		s.stored[id] = Result{ResultID: id}
	}
	return s
}

func (s *fakeStore) PutNew(_ context.Context, userID string, receivedAt time.Time, results []Result) ([]string, error) {
	call := len(s.calls)
	s.calls = append(s.calls, results)
	s.sent = append(s.sent, mustJSON(s.t, results))
	if call > 60 {
		s.t.Fatal("store called without end")
	}
	if userID != "u1" || !receivedAt.Equal(now) {
		s.t.Errorf("PutNew(%q, %v)", userID, receivedAt)
	}
	if len(results) < 1 || len(results) > 50 {
		s.t.Errorf("PutNew with %d results", len(results))
	}
	var existing []string
	seen := map[string]bool{}
	for _, r := range results {
		if seen[r.ResultID] {
			s.t.Errorf("PutNew with repeated id %q", r.ResultID)
		}
		seen[r.ResultID] = true
		if _, ok := s.stored[r.ResultID]; ok {
			existing = append(existing, r.ResultID)
		}
	}
	if call < len(s.errs) && s.errs[call] != nil {
		return nil, s.errs[call]
	}
	if s.unknown != nil {
		return s.unknown, nil
	}
	if len(existing) > 0 {
		if s.perCall > 0 && len(existing) > s.perCall {
			existing = existing[:s.perCall]
		}
		return existing, nil
	}
	var unfit []string
	for _, r := range results {
		if s.max > 0 && len(s.stored) >= s.max {
			unfit = append(unfit, r.ResultID)
			continue
		}
		s.stored[r.ResultID] = r
	}
	if unfit != nil {
		return nil, &FullError{unfit}
	}
	return nil, nil
}

func upload(t *testing.T, s Store, batch Batch) (Response, error) {
	t.Helper()
	return Upload(context.Background(), s, "u1", now, batch)
}

func valid(ids ...string) Batch {
	var b Batch
	for _, id := range ids {
		b = append(b, Entry{Result: Result{ResultID: id, Exercises: []Exercise{}}})
	}
	return b
}

func TestUploadRepeatsAndFirstContentWins(t *testing.T) {
	first := goodResult("a").with("activeSeconds", "1").json()
	later := goodResult("a").with("activeSeconds", "2").json()
	s := newFakeStore(t)
	resp, err := upload(t, s, mustParse(t, body(first, later, goodResult("b").json(), later)))
	if err != nil {
		t.Fatal(err)
	}
	if got := mustJSON(t, resp); got != `{"accepted":["a","b"],"duplicate":["a","a"],"rejected":[]}` {
		t.Errorf("response = %s", got)
	}
	if len(s.calls) != 1 || len(s.calls[0]) != 2 || s.stored["a"].ActiveSeconds != 1 {
		t.Errorf("calls = %+v", s.calls)
	}
	resp, err = upload(t, s, mustParse(t, body(later)))
	if err != nil || mustJSON(t, resp) != `{"accepted":[],"duplicate":["a"],"rejected":[]}` || s.stored["a"].ActiveSeconds != 1 {
		t.Errorf("second upload: %s, %v", mustJSON(t, resp), err)
	}
}

// A rejected entry neither counts as the first use of its id nor blocks it.
func TestUploadRejectedThenValidSameID(t *testing.T) {
	s := newFakeStore(t)
	resp, err := upload(t, s, mustParse(t, body(goodResult("a").with("completed", "").json(), goodResult("a").json())))
	want := `{"accepted":["a"],"duplicate":[],"rejected":[{"resultId":"a","reason":"invalid_completed"}]}`
	if err != nil || mustJSON(t, resp) != want {
		t.Errorf("response = %s, %v", mustJSON(t, resp), err)
	}
}

func TestUploadMixedOverSeveralRounds(t *testing.T) {
	s := newFakeStore(t, "old1", "old2", "old3")
	s.perCall = 1
	rej := func(id string, r Reason) Entry { return Entry{Rejection: &Rejection{ResultID: id, Reason: r}} }
	v := func(id string) Entry { return valid(id)[0] }
	batch := Batch{v("new1"), v("old1"), rej("", ReasonInvalidResult), v("new2"), v("old2"), v("new1"),
		rej("bad", ReasonInFuture), v("old3"), v("old1"), v("new3")}
	resp, err := upload(t, s, batch)
	if err != nil {
		t.Fatal(err)
	}
	want := `{"accepted":["new1","new2","new3"],"duplicate":["old1","old2","new1","old3","old1"],` +
		`"rejected":[{"resultId":"","reason":"invalid_result"},{"resultId":"bad","reason":"in_future"}]}`
	if got := mustJSON(t, resp); got != want {
		t.Errorf("response = %s", got)
	}
	if n := len(resp.Accepted) + len(resp.Duplicate) + len(resp.Rejected); n != len(batch) {
		t.Errorf("%d of %d entries reported", n, len(batch))
	}
	var sizes []int
	for i, c := range s.calls {
		sizes = append(sizes, len(c))
		if mustJSON(t, c) != s.sent[i] {
			t.Errorf("slice given to call %d was changed afterwards", i)
		}
	}
	if !slices.Equal(sizes, []int{6, 5, 4, 3}) || len(s.stored) != 6 {
		t.Errorf("call sizes %v, %d stored", sizes, len(s.stored))
	}
}

func TestUploadToAFullAccount(t *testing.T) {
	rejected := Batch{{Rejection: &Rejection{ResultID: "bad", Reason: ReasonInFuture}}}
	for _, c := range []struct {
		name  string
		max   int
		batch Batch
		want  string // "" means ErrStorageFull
	}{
		{"exactly fits", 4, valid("a", "b"), `{"accepted":["a","b"],"duplicate":[],"rejected":[]}`},
		{"one too many", 3, valid("b", "a"),
			`{"accepted":["b"],"duplicate":[],"rejected":[{"resultId":"a","reason":"storage_full"}]}`},
		{"with a rejected one, in the order sent", 3, slices.Concat(valid("b", "a"), rejected, valid("c", "old1")),
			`{"accepted":["b"],"duplicate":["old1"],"rejected":[{"resultId":"a","reason":"storage_full"},` +
				`{"resultId":"bad","reason":"in_future"},{"resultId":"c","reason":"storage_full"}]}`},
		{"full, all stored before", 2, valid("old2", "old1"), `{"accepted":[],"duplicate":["old2","old1"],"rejected":[]}`},
		{"full, one stored before", 2, valid("a", "old1"),
			`{"accepted":[],"duplicate":["old1"],"rejected":[{"resultId":"a","reason":"storage_full"}]}`},
		// The app forgets a duplicate, so a repeat of a result that is not stored must not be called one.
		{"repeat of one that does not fit", 3, valid("b", "a", "a", "b"),
			`{"accepted":["b"],"duplicate":["b"],"rejected":[{"resultId":"a","reason":"storage_full"},{"resultId":"a","reason":"storage_full"}]}`},
		{"full, all new", 2, valid("a", "b", "a"), ""},
		{"full, all new or rejected", 2, slices.Concat(rejected, valid("a")), ""},
		{"full, nothing valid", 2, rejected, `{"accepted":[],"duplicate":[],"rejected":[{"resultId":"bad","reason":"in_future"}]}`},
	} {
		s := newFakeStore(t, "old1", "old2")
		s.max = c.max
		resp, err := upload(t, s, c.batch)
		if c.want == "" {
			if !errors.Is(err, ErrStorageFull) || mustJSON(t, resp) != mustJSON(t, Response{}) {
				t.Errorf("%s: %s, %v", c.name, mustJSON(t, resp), err)
			}
		} else if err != nil || mustJSON(t, resp) != c.want {
			t.Errorf("%s: %s, %v", c.name, mustJSON(t, resp), err)
		}
	}
	// A store that names a result it was not given, or none, is broken.
	for _, ids := range [][]string{{"zz"}, {"a", "zz"}, nil} {
		s := newFakeStore(t)
		s.errs = []error{&FullError{ids}}
		if _, err := upload(t, s, valid("a", "b")); err == nil || errors.Is(err, ErrStorageFull) {
			t.Errorf("%v: %v", ids, err)
		}
	}
}

func TestUploadOverTheDailyLimit(t *testing.T) {
	for _, errs := range [][]error{{&DailyLimitError{time.Hour}}, {nil, fmt.Errorf("x: %w", &DailyLimitError{time.Hour})}} {
		s := newFakeStore(t, "old")
		s.errs = errs
		resp, err := upload(t, s, valid("old", "new"))
		if late, ok := err.(*DailyLimitError); !ok || late.RetryAfter != time.Hour || resp.Rejected != nil {
			t.Errorf("%+v, %v", resp, err)
		}
	}
}

func TestUploadFullBatch(t *testing.T) {
	var ids []string
	for i := range MaxResults {
		ids = append(ids, fmt.Sprintf("r%d", i))
	}
	for name, existing := range map[string][]string{"none": nil, "all": ids} {
		s := newFakeStore(t, existing...)
		s.perCall = 1
		resp, err := upload(t, s, valid(ids...))
		if err != nil || len(resp.Accepted)+len(resp.Duplicate) != 50 || len(resp.Duplicate) != len(existing) {
			t.Errorf("%s: %d accepted, %d duplicate, %v", name, len(resp.Accepted), len(resp.Duplicate), err)
		}
		if wantCalls := max(1, len(existing)); len(s.calls) != wantCalls {
			t.Errorf("%s: %d calls", name, len(s.calls))
		}
	}
}

func TestUploadNothingValid(t *testing.T) {
	for name, c := range map[string]struct {
		batch Batch
		want  string
	}{
		"nil":          {nil, `{"accepted":[],"duplicate":[],"rejected":[]}`},
		"empty parsed": {mustParse(t, body()), `{"accepted":[],"duplicate":[],"rejected":[]}`},
		"all rejected": {mustParse(t, body("1")), `{"accepted":[],"duplicate":[],"rejected":[{"resultId":"","reason":"invalid_result"}]}`},
	} {
		s := newFakeStore(t)
		resp, err := upload(t, s, c.batch)
		if err != nil || mustJSON(t, resp) != c.want || len(s.calls) != 0 {
			t.Errorf("%s: %s, %v, %d calls", name, mustJSON(t, resp), err, len(s.calls))
		}
	}
}

func TestUploadStoreErrors(t *testing.T) {
	boom := errors.New("boom")
	cases := map[string]struct {
		err, is error // is nil: nothing of the store's error is reachable
	}{
		"other":              {boom, nil},
		"not active":         {ErrUserNotActive, ErrUserNotActive},
		"not active wrapped": {fmt.Errorf("tx: %w", ErrUserNotActive), ErrUserNotActive},
		"canceled":           {fmt.Errorf("tx: %w", context.Canceled), context.Canceled},
		"deadline":           {context.DeadlineExceeded, context.DeadlineExceeded},
	}
	batch := append(valid("old", "new"), Entry{Rejection: &Rejection{Reason: ReasonInvalidResult}})
	for name, c := range cases {
		for round, errs := range [][]error{{c.err}, {nil, c.err}} {
			s := newFakeStore(t, "old")
			s.errs = errs
			resp, err := upload(t, s, batch)
			if err == nil || (c.is != nil && !errors.Is(err, c.is)) || errors.Is(err, boom) {
				t.Errorf("%s round %d: error = %v", name, round, err)
			}
			if c.is != ErrUserNotActive && errors.Is(err, ErrUserNotActive) {
				t.Errorf("%s: reported as not active", name)
			}
			if resp.Accepted != nil || resp.Duplicate != nil || resp.Rejected != nil {
				t.Errorf("%s round %d: response not zero: %+v", name, round, resp)
			}
			if len(s.calls) != round+1 || len(s.stored) != 1 {
				t.Errorf("%s round %d: %d calls, %d stored", name, round, len(s.calls), len(s.stored))
			}
		}
	}
}

// leakyError stands for a store error whose fields hold item content.
type leakyError struct {
	item  string
	cause error
}

func (e *leakyError) Error() string { return "leaky: " + e.item }
func (e *leakyError) Unwrap() error { return e.cause }

func TestUploadStoreErrorNotReachable(t *testing.T) {
	const marker = "MARKER-item-content"
	for name, c := range map[string]struct{ cause, want error }{
		"plain":    {nil, nil},
		"other":    {errors.New(marker), nil},
		"canceled": {fmt.Errorf("%s: %w", marker, context.Canceled), context.Canceled},
		"deadline": {fmt.Errorf("%s: %w", marker, context.DeadlineExceeded), context.DeadlineExceeded},
	} {
		leaky := &leakyError{marker, c.cause}
		for _, storeErr := range []error{leaky, fmt.Errorf("%s: %w", marker, leaky)} {
			s := newFakeStore(t)
			s.errs = []error{storeErr}
			_, err := upload(t, s, valid("a"))
			if err == nil {
				t.Fatalf("%s: no error", name)
			}
			for _, e := range []error{err, fmt.Errorf("handler: %w", err)} {
				var target *leakyError
				if errors.As(e, &target) || errors.Is(e, leaky) {
					t.Errorf("%s: store error reachable from %v", name, e)
				}
				for _, verb := range []string{"%v", "%+v", "%#v", "%s", "%q", "%x", "%X", "%d"} {
					out := strings.ToLower(fmt.Sprintf(verb, e))
					if strings.Contains(out, "marker") || strings.Contains(out, fmt.Sprintf("%x", "MARKER")) {
						t.Errorf("%s: %s shows content: %s", name, verb, out)
					}
				}
				for _, sentinel := range []error{context.Canceled, context.DeadlineExceeded} {
					if errors.Is(e, sentinel) != (c.want == sentinel) {
						t.Errorf("%s: errors.Is(%v) = %t", name, sentinel, errors.Is(e, sentinel))
					}
				}
			}
			if got := errors.Unwrap(err); got != c.want {
				t.Errorf("%s: unwraps to %#v, want %v", name, got, c.want)
			}
		}
	}
}

func TestUploadEmptyUserID(t *testing.T) {
	for name, batch := range map[string]Batch{
		"valid":         valid("a"),
		"nil":           nil,
		"nothing valid": {{Rejection: &Rejection{Reason: ReasonInvalidResult}}},
	} {
		s := newFakeStore(t)
		resp, err := Upload(context.Background(), s, "", now, batch)
		if err == nil || err.Error() != "results: no user id" {
			t.Errorf("%s: error = %v", name, err)
		}
		if resp.Accepted != nil || resp.Duplicate != nil || resp.Rejected != nil || len(s.calls) != 0 {
			t.Errorf("%s: %+v, %d calls", name, resp, len(s.calls))
		}
	}
}

func TestUploadBrokenStore(t *testing.T) {
	for name, unknown := range map[string][]string{"unknown": {"zz"}, "known and unknown": {"a", "zz"}} {
		s := newFakeStore(t)
		s.unknown = unknown
		resp, err := upload(t, s, valid("a", "b"))
		if err == nil || resp.Accepted != nil || resp.Duplicate != nil || resp.Rejected != nil || len(s.calls) != 1 {
			t.Errorf("%s: %+v, %v, %d calls", name, resp, err, len(s.calls))
		}
	}
	// The same id reported in every round is not pending after the first.
	s := newFakeStore(t)
	s.unknown = []string{"a"}
	if _, err := upload(t, s, valid("a", "b")); err == nil || len(s.calls) != 2 {
		t.Errorf("repeating store: %v, %d calls", err, len(s.calls))
	}
}
