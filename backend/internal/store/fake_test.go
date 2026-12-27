package store

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/base64"
	"errors"
	"fmt"
	"io"
	"net/http"
	"strings"
	"syscall"
	"testing"
	"time"

	"github.com/aws/aws-sdk-go-v2/aws"
	sdkretry "github.com/aws/aws-sdk-go-v2/aws/retry"
	"github.com/aws/aws-sdk-go-v2/service/dynamodb"
	"github.com/aws/aws-sdk-go-v2/service/dynamodb/types"
	"github.com/aws/smithy-go"
)

// fakeAPI answers reads with an active profile, or no item for a link, and writes with whatever write returns.
type fakeAPI struct {
	get    func(*dynamodb.GetItemInput) (item, error)
	write  func() error
	writes int
	calls  int
}

func activeProfile() item {
	return item{"createdAt": num(1), "lastSeenAt": str("2000-01-01"), "status": str("active")}
}

func (f *fakeAPI) GetItem(_ context.Context, in *dynamodb.GetItemInput, _ ...func(*dynamodb.Options)) (*dynamodb.GetItemOutput, error) {
	f.calls++
	if f.get != nil {
		it, err := f.get(in)
		return &dynamodb.GetItemOutput{Item: it}, err
	}
	if pk, _ := getStr(in.Key, "pk"); strings.HasPrefix(pk, "GOOGLE#") {
		return &dynamodb.GetItemOutput{}, nil
	}
	return &dynamodb.GetItemOutput{Item: activeProfile()}, nil
}

func (f *fakeAPI) w() error {
	f.calls++
	f.writes++
	if f.write == nil {
		return nil
	}
	return f.write()
}

func (f *fakeAPI) PutItem(context.Context, *dynamodb.PutItemInput, ...func(*dynamodb.Options)) (*dynamodb.PutItemOutput, error) {
	return &dynamodb.PutItemOutput{}, f.w()
}
func (f *fakeAPI) UpdateItem(context.Context, *dynamodb.UpdateItemInput, ...func(*dynamodb.Options)) (*dynamodb.UpdateItemOutput, error) {
	return &dynamodb.UpdateItemOutput{Attributes: item{"count": num(1)}}, f.w()
}
func (f *fakeAPI) DeleteItem(context.Context, *dynamodb.DeleteItemInput, ...func(*dynamodb.Options)) (*dynamodb.DeleteItemOutput, error) {
	return &dynamodb.DeleteItemOutput{}, f.w()
}
func (f *fakeAPI) TransactWriteItems(context.Context, *dynamodb.TransactWriteItemsInput, ...func(*dynamodb.Options)) (*dynamodb.TransactWriteItemsOutput, error) {
	return &dynamodb.TransactWriteItemsOutput{}, f.w()
}

const (
	markerNonce     = "MARKERnonce"
	markerResult    = "MARKERresult"
	markerSession   = "MARKERsession"
	markerProgramme = "MARKERprogramme"
	markerExercise  = "MARKERexercise"
)

// fakeKey builds a well-formed googleKey from obviously fake input.
func fakeKey(version, account string) string {
	digest := sha256.Sum256([]byte("fake-account-" + account))
	return version + "." + base64.RawURLEncoding.EncodeToString(digest[:])
}

var (
	markerKey    = fakeKey("1", "marker")
	markerUser   = strings.Repeat("ab", 16)
	markerFamily = strings.Repeat("cd", 16)
)

type operation struct {
	name string
	run  func(context.Context, *Store) error
}

var hourAhead = testNow.Add(time.Hour)

// writeOps is every operation that writes. allOps adds the reads.
var writeOps = []operation{
	{"FindOrCreateUser", func(c context.Context, s *Store) error { _, err := s.FindOrCreateUser(c, markerKey); return err }},
	{"TouchLastSeen", func(c context.Context, s *Store) error { return s.TouchLastSeen(c, User{ID: markerUser}) }},
	{"MarkUserDeleting", func(c context.Context, s *Store) error { return s.MarkUserDeleting(c, markerUser) }},
	{"CreateFamily", func(c context.Context, s *Store) error {
		_, err := s.CreateFamily(c, markerUser, markerFamily, hourAhead)
		return err
	}},
	{"AdvanceFamily", func(c context.Context, s *Store) error {
		return s.AdvanceFamily(c, markerUser, markerFamily, 1, hourAhead)
	}},
	{"MarkFamilyUsed", func(c context.Context, s *Store) error { return s.MarkFamilyUsed(c, markerUser, markerFamily, 1) }},
	{"RevokeFamily", func(c context.Context, s *Store) error { return s.RevokeFamily(c, markerUser, markerFamily) }},
	{"ConsumeNonce", func(c context.Context, s *Store) error {
		return s.ConsumeNonce(c, NonceHash(sha256.Sum256([]byte(markerNonce))), hourAhead)
	}},
	{"IncrementRate", func(c context.Context, s *Store) error { _, err := s.IncrementRate(c, markerUser); return err }},
	{"PutNew", func(c context.Context, s *Store) error {
		existing, err := s.PutNew(c, markerUser, testNow, []Result{{
			ResultID: markerResult, SessionID: markerSession, ProgrammeID: markerProgramme,
			Exercises: []Exercise{{ExerciseID: markerExercise}},
		}})
		if err != nil && existing != nil {
			return errors.New("ids returned with an error")
		}
		return err
	}},
}

var allOps = append([]operation{
	{"GetUser", func(c context.Context, s *Store) error { _, err := s.GetUser(c, markerUser); return err }},
	{"GetFamily", func(c context.Context, s *Store) error {
		_, err := s.GetFamily(c, markerUser, markerFamily)
		return err
	}},
}, writeOps...)

func fakeStore(api API) *Store { return New(api, "t", WithClock(func() time.Time { return testNow })) }

var conflicts = map[string]error{
	"conflict":   &types.TransactionConflictException{},
	"inProgress": &types.TransactionInProgressException{},
	"cancelled": &types.TransactionCanceledException{CancellationReasons: []types.CancellationReason{
		{Code: aws.String("None")}, {Code: aws.String("TransactionConflict")},
	}},
}

func TestConflictRetriedThenSucceeds(t *testing.T) {
	for _, op := range writeOps {
		for kind, conflict := range conflicts {
			t.Run(op.name+"/"+kind, func(t *testing.T) {
				t.Parallel()
				f := &fakeAPI{}
				f.write = func() error {
					if f.writes < 3 {
						return conflict
					}
					return nil
				}
				want(t, op.run(context.Background(), fakeStore(f)), nil)
				if f.writes != 3 {
					t.Fatalf("%d writes, want 3", f.writes)
				}
			})
		}
	}
}

func TestConflictRetriesAreBounded(t *testing.T) {
	for _, op := range writeOps {
		t.Run(op.name, func(t *testing.T) {
			t.Parallel()
			f := &fakeAPI{write: func() error { return conflicts["conflict"] }}
			want(t, op.run(context.Background(), fakeStore(f)), ErrBusy)
			if f.writes != maxAttempts || maxAttempts > 10 {
				t.Fatalf("%d writes, want %d", f.writes, maxAttempts)
			}
			// No pause follows the last attempt, so a context that ends during it is not noticed.
			ctx := newManual(context.Canceled)
			last := &fakeAPI{}
			last.write = func() error {
				if last.writes == maxAttempts {
					ctx.end()
				}
				return conflicts["conflict"]
			}
			want(t, op.run(ctx, fakeStore(last)), ErrBusy)
		})
	}
}

// manualContext ends with the chosen error when end is called, so a deadline needs no waiting.
type manualContext struct {
	context.Context
	done chan struct{}
	err  error
}

func newManual(err error) *manualContext {
	return &manualContext{Context: context.Background(), done: make(chan struct{}), err: err}
}
func (c *manualContext) end()                  { close(c.done) }
func (c *manualContext) Done() <-chan struct{} { return c.done }
func (c *manualContext) Err() error {
	select {
	case <-c.done:
		return c.err
	default:
		return nil
	}
}

func TestContextErrorsAreVisible(t *testing.T) {
	for _, cause := range []error{context.Canceled, context.DeadlineExceeded} {
		// Already ended: through the real SDK client, which must not reach the transport.
		ended := newManual(cause)
		ended.end()
		sent := 0
		sdk := dynamodb.New(fakeOptions("http://127.0.0.1:1", roundTrip(func(*http.Request) (*http.Response, error) {
			sent++
			return nil, errors.New("unreachable")
		})))
		for _, op := range allOps {
			err := op.run(ended, fakeStore(sdk))
			if !errors.Is(err, cause) {
				t.Errorf("%s, ended context: %v, want %v", op.name, err, cause)
			}
		}
		if sent != 0 {
			t.Errorf("%d requests sent with an ended context", sent)
		}
		// Ending during the first retry pause.
		for _, op := range writeOps {
			ctx := newManual(cause)
			f := &fakeAPI{}
			f.write = func() error {
				if f.writes == 1 {
					ctx.end()
				}
				return conflicts["conflict"]
			}
			err := op.run(ctx, fakeStore(f))
			if !errors.Is(err, cause) || f.writes != 1 {
				t.Errorf("%s, mid-retry: %v after %d writes, want %v after 1", op.name, err, f.writes, cause)
			}
		}
	}
}

type roundTrip func(*http.Request) (*http.Response, error)

func (f roundTrip) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

func reply(status int, body string) (*http.Response, error) {
	return &http.Response{
		StatusCode: status,
		Header:     http.Header{"X-Amzn-Requestid": {"req-1"}},
		Body:       io.NopCloser(bytes.NewBufferString(body)),
	}, nil
}

// sdkStore is a store on a real SDK client whose network is rt, with the SDK's retries and no backoff.
func sdkStore(rt roundTrip) *Store {
	o := fakeOptions("http://127.0.0.1:1", rt)
	o.Retryer = sdkretry.NewStandard(func(o *sdkretry.StandardOptions) {
		o.Backoff = sdkretry.BackoffDelayerFunc(func(int, error) (time.Duration, error) { return 0, nil })
	})
	return fakeStore(dynamodb.New(o))
}

const profileJSON = `{"Item":{"createdAt":{"N":"1"},"lastSeenAt":{"S":"2000-01-01"},"status":{"S":"active"}}}`

func TestLostReplyOnAdvanceIsConditionLost(t *testing.T) {
	updates := 0
	s := sdkStore(func(r *http.Request) (*http.Response, error) {
		if strings.HasSuffix(r.Header.Get("X-Amz-Target"), ".GetItem") {
			return reply(200, profileJSON)
		}
		if updates++; updates == 1 {
			return nil, syscall.ECONNRESET // the write was applied, the reply never came
		}
		return reply(400, fmt.Sprintf(`{"__type":"x#ConditionalCheckFailedException","message":"m",`+
			`"Item":{"generation":{"N":"2"},"expiresAt":{"N":"%d"}}}`, hourAhead.Unix()))
	})
	want(t, s.AdvanceFamily(context.Background(), markerUser, markerFamily, 1, hourAhead), ErrConditionLost)
	if updates != 2 {
		t.Fatalf("%d updates, want the lost one and one SDK retry", updates)
	}
}

func TestErrorsNeverCarrySDKData(t *testing.T) {
	hash := sha256.Sum256([]byte(markerNonce))
	markers := []string{markerKey, markerNonce, markerUser, markerFamily, fmt.Sprintf("%x", hash), "MARKERmessage",
		markerResult, markerSession, markerProgramme, markerExercise}
	all := strings.Join(markers, " ")
	itemJSON := fmt.Sprintf(`{"googleKey":{"S":%q},"pk":{"S":%q}}`, all, all)
	bodies := map[string]string{
		"ValidationException": fmt.Sprintf(`{"__type":"x#ValidationException","message":%q}`, all),
		"TransactionCanceledException": fmt.Sprintf(`{"__type":"x#TransactionCanceledException","message":%q,`+
			`"CancellationReasons":[{"Code":"ValidationError","Message":%q,"Item":%s}]}`, all, all, itemJSON),
		"InternalServerError": fmt.Sprintf(`{"__type":"x#InternalServerError","message":%q}`, all),
	}
	for code, body := range bodies {
		for _, op := range allOps {
			// Writes fail; reads fail only for the read operations, so each write path is reached.
			isRead := op.name == "GetUser" || op.name == "GetFamily"
			s := sdkStore(func(r *http.Request) (*http.Response, error) {
				if !isRead && strings.HasSuffix(r.Header.Get("X-Amz-Target"), ".GetItem") {
					sent, _ := io.ReadAll(r.Body)
					if bytes.Contains(sent, []byte("GOOGLE#")) {
						return reply(200, "{}")
					}
					return reply(200, profileJSON)
				}
				status := 400
				if code == "InternalServerError" {
					status = 500
				}
				return reply(status, body)
			})
			assertClean(t, op.name+"/"+code, op.run(context.Background(), s), code, markers)
		}
	}
	// A failed read on the way into a write, and a transport error that quotes the request.
	for _, op := range allOps {
		s := sdkStore(func(*http.Request) (*http.Response, error) { return nil, errors.New(all) })
		assertClean(t, op.name+"/transport", op.run(context.Background(), s), "RequestFailed", markers)
		f := &fakeAPI{
			get: func(*dynamodb.GetItemInput) (item, error) {
				return nil, &smithy.GenericAPIError{Code: "Boom", Message: all}
			},
			write: func() error { return &smithy.GenericAPIError{Code: "Boom", Message: all} },
		}
		assertClean(t, op.name+"/generic", op.run(context.Background(), fakeStore(f)), "Boom", markers)
	}
}

func assertClean(t *testing.T, name string, err error, code string, markers []string) {
	t.Helper()
	var e *Error
	if !errors.As(err, &e) {
		t.Errorf("%s: error = %v (%T), want *Error", name, err, err)
		return
	}
	if e.Code != code {
		t.Errorf("%s: code = %q, want %q", name, e.Code, code)
	}
	for _, text := range []string{err.Error(), fmt.Sprintf("%v", err), fmt.Sprintf("%+v", err), fmt.Sprintf("%#v", err)} {
		for _, m := range markers {
			if strings.Contains(text, m) {
				t.Errorf("%s: %q leaked in %s", name, m, text)
			}
		}
	}
	var api smithy.APIError
	var cancelled *types.TransactionCanceledException
	var operation *smithy.OperationError
	if errors.As(err, &api) || errors.As(err, &cancelled) || errors.As(err, &operation) {
		t.Errorf("%s: the SDK error is reachable through errors.As", name)
	}
}

func TestMalformedStoredItems(t *testing.T) {
	family := func() item {
		return item{"generation": num(1), "used": boolean(false), "createdAt": num(1), "expiresAt": num(hourAhead.Unix())}
	}
	without := func(it item, name string) item { delete(it, name); return it }
	with := func(it item, name string, v types.AttributeValue) item { it[name] = v; return it }
	null := &types.AttributeValueMemberNULL{Value: true}
	getUser, getFamily, signIn := allOps[0], allOps[1], writeOps[0]
	cases := []struct {
		name string
		op   operation
		it   item
	}{
		{"link without userId", signIn, item{"other": str("x")}},
		{"link with a number userId", signIn, item{"userId": num(1)}},
		{"link with a bad userId", signIn, item{"userId": str("../x")}},
		{"profile createdAt not a number", getUser, with(activeProfile(), "createdAt", str("1"))},
		{"profile createdAt fraction", getUser, with(activeProfile(), "createdAt", &types.AttributeValueMemberN{Value: "1.5"})},
		{"profile bad date", getUser, with(activeProfile(), "lastSeenAt", str("yesterday"))},
		{"profile no status", getUser, without(activeProfile(), "status")},
		{"family generation null", getFamily, with(family(), "generation", null)},
		{"family used not bool", getFamily, with(family(), "used", str("false"))},
		{"family no createdAt", getFamily, without(family(), "createdAt")},
		{"family no expiresAt", getFamily, without(family(), "expiresAt")},
	}
	for _, c := range cases {
		f := &fakeAPI{get: func(*dynamodb.GetItemInput) (item, error) { return c.it, nil }}
		var e *Error
		if err := c.op.run(context.Background(), fakeStore(f)); !errors.As(err, &e) || e.Code != "MalformedItem" || f.writes != 0 {
			t.Errorf("%s: error = %v after %d writes, want MalformedItem and no write", c.name, err, f.writes)
		}
	}
	// A counter reply with no count.
	s := sdkStore(func(*http.Request) (*http.Response, error) { return reply(200, `{"Attributes":{}}`) })
	_, err := s.IncrementRate(context.Background(), markerUser)
	var e *Error
	if !errors.As(err, &e) || e.Code != "MalformedItem" {
		t.Errorf("rate without count: %v", err)
	}
	// An unknown status is not refused by GetUser, but must not be treated as active.
	f := &fakeAPI{get: func(in *dynamodb.GetItemInput) (item, error) {
		if pk, _ := getStr(in.Key, "pk"); strings.HasPrefix(pk, "GOOGLE#") {
			return item{"userId": str(markerUser)}, nil
		}
		return with(activeProfile(), "status", str("odd")), nil
	}}
	_, err = fakeStore(f).FindOrCreateUser(context.Background(), markerKey)
	want(t, err, ErrUserDeleting)
}

func TestInvalidArgumentsSendNothing(t *testing.T) {
	f := &fakeAPI{}
	s := fakeStore(f)
	ctx := context.Background()
	for _, bad := range []string{"", "Made Up", "someone@example.invalid", strings.Repeat("A", 32), markerUser + "0"} {
		calls := []error{
			func() error { _, err := s.GetUser(ctx, bad); return err }(),
			s.TouchLastSeen(ctx, User{ID: bad}),
			s.MarkUserDeleting(ctx, bad),
			func() error { _, err := s.CreateFamily(ctx, bad, markerFamily, hourAhead); return err }(),
			func() error { _, err := s.GetFamily(ctx, bad, markerFamily); return err }(),
			func() error { _, err := s.GetFamily(ctx, markerUser, bad); return err }(),
			s.AdvanceFamily(ctx, bad, markerFamily, 1, hourAhead),
			s.AdvanceFamily(ctx, markerUser, bad, 1, hourAhead),
			s.MarkFamilyUsed(ctx, bad, markerFamily, 1),
			s.MarkFamilyUsed(ctx, markerUser, bad, 1),
			s.RevokeFamily(ctx, bad, markerFamily),
			s.RevokeFamily(ctx, markerUser, bad),
			func() error { _, err := s.IncrementRate(ctx, bad); return err }(),
		}
		for i, err := range calls {
			if !errors.Is(err, ErrInvalid) {
				t.Errorf("call %d with %q: %v", i, bad, err)
			}
		}
	}
	want(t, s.AdvanceFamily(ctx, markerUser, markerFamily, 1, testNow), ErrInvalid)
	want(t, s.TouchLastSeen(ctx, User{ID: markerUser, LastSeen: day(testNow)}), nil) // already today
	if f.calls != 0 {
		t.Fatalf("%d requests were sent", f.calls)
	}
}
