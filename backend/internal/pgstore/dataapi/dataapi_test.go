package dataapi_test

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"reflect"
	"strings"
	"testing"
	"time"

	"github.com/aws/aws-sdk-go-v2/aws"
	"github.com/aws/aws-sdk-go-v2/service/rdsdata"
	"github.com/aws/aws-sdk-go-v2/service/rdsdata/types"
	"github.com/aws/smithy-go"
	smithyhttp "github.com/aws/smithy-go/transport/http"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/dataapi"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
)

// fake records every call, in order, and answers from its fields.
type fake struct {
	calls                        []any
	records                      [][]types.Field
	execute, begin, commit, roll error
	noID                         bool
	rollCtxErr                   error
	rollHasDeadline              bool
}

func (f *fake) ExecuteStatement(_ context.Context, in *rdsdata.ExecuteStatementInput, _ ...func(*rdsdata.Options)) (*rdsdata.ExecuteStatementOutput, error) {
	f.calls = append(f.calls, in)
	if f.execute != nil {
		return nil, f.execute
	}
	return &rdsdata.ExecuteStatementOutput{Records: f.records}, nil
}

func (f *fake) BeginTransaction(_ context.Context, in *rdsdata.BeginTransactionInput, _ ...func(*rdsdata.Options)) (*rdsdata.BeginTransactionOutput, error) {
	f.calls = append(f.calls, in)
	if f.begin != nil {
		return nil, f.begin
	}
	if f.noID {
		return &rdsdata.BeginTransactionOutput{}, nil
	}
	return &rdsdata.BeginTransactionOutput{TransactionId: aws.String("tx-1")}, nil
}

func (f *fake) CommitTransaction(_ context.Context, in *rdsdata.CommitTransactionInput, _ ...func(*rdsdata.Options)) (*rdsdata.CommitTransactionOutput, error) {
	f.calls = append(f.calls, in)
	return &rdsdata.CommitTransactionOutput{}, f.commit
}

func (f *fake) RollbackTransaction(ctx context.Context, in *rdsdata.RollbackTransactionInput, _ ...func(*rdsdata.Options)) (*rdsdata.RollbackTransactionOutput, error) {
	f.calls = append(f.calls, in)
	f.rollCtxErr = ctx.Err()
	_, f.rollHasDeadline = ctx.Deadline()
	return &rdsdata.RollbackTransactionOutput{}, f.roll
}

func (f *fake) kinds() string {
	var out []string
	for _, c := range f.calls {
		out = append(out, strings.TrimSuffix(strings.TrimPrefix(fmt.Sprintf("%T", c), "*rdsdata."), "Input"))
	}
	return strings.Join(out, " ")
}

func open(f *fake) *dataapi.DB { return dataapi.New(f, "cluster-x", "secret-x", "database-x") }

var (
	cluster, secret, database = "cluster-x", "secret-x", "database-x"
	txID                      = "tx-1"
)

// The whole request, parameters in name order with their exact types and no type hint.
func TestExecuteRequest(t *testing.T) {
	f := &fake{}
	sql := "SELECT :s, :n, :b, :z"
	args := db.Args{"s": "text", "n": int64(-9223372036854775808), "b": false, "z": nil}
	_, err := open(f).Query(t.Context(), sql, args)
	if err != nil {
		t.Fatal(err)
	}
	param := func(name string, v types.Field) types.SqlParameter { return types.SqlParameter{Name: &name, Value: v} }
	expected := &rdsdata.ExecuteStatementInput{
		ResourceArn: &cluster, SecretArn: &secret, Database: &database, Sql: &sql,
		Parameters: []types.SqlParameter{
			param("b", &types.FieldMemberBooleanValue{Value: false}),
			param("n", &types.FieldMemberLongValue{Value: -9223372036854775808}),
			param("s", &types.FieldMemberStringValue{Value: "text"}),
			param("z", &types.FieldMemberIsNull{Value: true}),
		},
	}
	if len(f.calls) != 1 || !reflect.DeepEqual(f.calls[0], expected) {
		t.Fatalf("sent %+v", f.calls)
	}
}

func TestUnsupportedParameterSendsNothing(t *testing.T) {
	var none *string
	for _, v := range []any{1, int32(1), uint64(1), 1.5, []byte("x"), none, struct{}{}, []string{"a"}} {
		f := &fake{}
		rows, err := open(f).Query(t.Context(), "SELECT :a, :b", db.Args{"a": "ok", "b": v})
		var e *db.Error
		if !errors.As(err, &e) || e.Code != "UnsupportedParameter" || e.Busy || rows != nil || len(f.calls) != 0 {
			t.Errorf("%T: %v after %d calls", v, err, len(f.calls))
		}
	}
}

func TestResultFields(t *testing.T) {
	f := &fake{records: [][]types.Field{
		{&types.FieldMemberStringValue{Value: ""}, &types.FieldMemberLongValue{Value: 9223372036854775807},
			&types.FieldMemberBooleanValue{Value: true}, &types.FieldMemberIsNull{Value: true}},
		{},
	}}
	rows, err := open(f).Query(t.Context(), "x", nil)
	if err != nil || !reflect.DeepEqual(rows, []db.Row{{"", int64(9223372036854775807), true, nil}, {}}) {
		t.Fatalf("%#v, %v", rows, err)
	}
	for _, field := range []types.Field{
		&types.FieldMemberDoubleValue{Value: 1}, &types.FieldMemberBlobValue{Value: []byte("x")},
		&types.FieldMemberArrayValue{Value: &types.ArrayValueMemberStringValues{}}, &types.UnknownUnionMember{Tag: "new"}, nil,
	} {
		f := &fake{records: [][]types.Field{{&types.FieldMemberLongValue{Value: 1}, field}}}
		rows, err := open(f).Query(t.Context(), "x", nil)
		var e *db.Error
		if !errors.As(err, &e) || e.Code != "UnsupportedResult" || rows != nil {
			t.Errorf("%T: %v, %v", field, rows, err)
		}
	}
}

func TestTransactions(t *testing.T) {
	boom := errors.New("boom")
	query := func(ctx context.Context, q db.Querier) error { _, err := q.Query(ctx, "x", nil); return err }
	check := func(f *fake, kinds string) {
		t.Helper()
		if got := f.kinds(); got != kinds {
			t.Fatalf("calls = %s, want %s", got, kinds)
		}
		for _, c := range f.calls {
			v := reflect.ValueOf(c).Elem()
			get := func(name string) string {
				field := v.FieldByName(name)
				if !field.IsValid() || field.IsNil() {
					return ""
				}
				return field.Elem().String()
			}
			if get("ResourceArn") != cluster || get("SecretArn") != secret {
				t.Fatalf("%T: wrong cluster or secret", c)
			}
			switch c.(type) {
			case *rdsdata.BeginTransactionInput:
				if get("Database") != database {
					t.Fatal("begin without the database")
				}
			case *rdsdata.ExecuteStatementInput:
				if get("Database") != database || get("TransactionId") != txID {
					t.Fatal("statement outside the transaction or database")
				}
			default:
				if get("TransactionId") != txID {
					t.Fatalf("%T: wrong transaction", c)
				}
			}
		}
	}

	t.Run("success", func(t *testing.T) {
		f := &fake{}
		err := open(f).InTx(t.Context(), func(q db.Querier) error { return errors.Join(query(t.Context(), q), query(t.Context(), q)) })
		if err != nil {
			t.Fatal(err)
		}
		check(f, "BeginTransaction ExecuteStatement ExecuteStatement CommitTransaction")
	})
	t.Run("error", func(t *testing.T) {
		f := &fake{roll: errors.New("rollback failed")}
		if err := open(f).InTx(t.Context(), func(db.Querier) error { return boom }); err != boom {
			t.Fatal(err)
		}
		check(f, "BeginTransaction RollbackTransaction")
		if f.rollCtxErr != nil || !f.rollHasDeadline {
			t.Fatal("rollback context")
		}
	})
	t.Run("failed statement", func(t *testing.T) {
		f := &fake{execute: &types.StatementTimeoutException{}}
		err := open(f).InTx(t.Context(), func(q db.Querier) error { return query(t.Context(), q) })
		var e *db.Error
		if !errors.As(err, &e) || !e.Busy {
			t.Fatal(err)
		}
		check(f, "BeginTransaction ExecuteStatement RollbackTransaction")
	})
	t.Run("panic", func(t *testing.T) {
		f := &fake{}
		func() {
			defer func() {
				if recover() != "bang" {
					t.Error("the panic did not pass through")
				}
			}()
			_ = open(f).InTx(t.Context(), func(db.Querier) error { panic("bang") })
		}()
		check(f, "BeginTransaction RollbackTransaction")
	})
	t.Run("cancelled", func(t *testing.T) {
		f := &fake{}
		ctx, cancel := context.WithCancel(t.Context())
		defer cancel()
		err := open(f).InTx(ctx, func(db.Querier) error { cancel(); return ctx.Err() })
		if !errors.Is(err, context.Canceled) {
			t.Fatal(err)
		}
		check(f, "BeginTransaction RollbackTransaction")
		if f.rollCtxErr != nil || !f.rollHasDeadline {
			t.Fatalf("rollback with an ended context: %v", f.rollCtxErr)
		}
	})
	// The outcome is unknown: one commit, then one rollback in case it never arrived.
	t.Run("failed commit", func(t *testing.T) {
		f := &fake{commit: &types.ServiceUnavailableError{}}
		err := open(f).InTx(t.Context(), func(db.Querier) error { return nil })
		var e *db.Error
		if !errors.As(err, &e) || !e.Busy {
			t.Fatal(err)
		}
		check(f, "BeginTransaction CommitTransaction RollbackTransaction")
	})
	for name, f := range map[string]*fake{"failed begin": {begin: &types.DatabaseResumingException{}}, "no id": {noID: true}} {
		t.Run(name, func(t *testing.T) {
			err := open(f).InTx(t.Context(), func(db.Querier) error { t.Error("ran"); return nil })
			var e *db.Error
			if !errors.As(err, &e) || len(f.calls) != 1 {
				t.Fatalf("%v after %s", err, f.kinds())
			}
		})
	}
}

// failure runs one statement that fails with err, through each way of failing.
func failures(t *testing.T, err error) []*db.Error {
	t.Helper()
	nothing := func(db.Querier) error { return nil }
	var out []*db.Error
	for _, got := range []error{
		func() error { _, e := open(&fake{execute: err}).Query(t.Context(), "x", nil); return e }(),
		open(&fake{begin: err}).InTx(t.Context(), nothing),
		open(&fake{commit: err}).InTx(t.Context(), nothing),
	} {
		var e *db.Error
		if !errors.As(got, &e) {
			t.Fatalf("%v is not a *db.Error", got)
		}
		out = append(out, e)
	}
	return out
}

type status int

func (s status) Error() string       { return "MARKERstatus" }
func (s status) HTTPStatusCode() int { return int(s) }

func TestCodes(t *testing.T) {
	generic := func(code, message string) error { return &smithy.GenericAPIError{Code: code, Message: message} }
	message := func(state string) *string { return aws.String("ERROR: MARKERtext; SQLState: " + state) }
	type row struct {
		err  error
		code string
		busy bool
	}
	rows := []row{
		{&types.DatabaseResumingException{}, "DatabaseResumingException", true},
		{&types.DatabaseUnavailableException{}, "DatabaseUnavailableException", true},
		{&types.StatementTimeoutException{}, "StatementTimeoutException", true},
		{&types.InternalServerErrorException{}, "InternalServerErrorException", true},
		{&types.ServiceUnavailableError{}, "ServiceUnavailableError", true},
		{&types.AccessDeniedException{}, "AccessDeniedException", false},
		{&types.BadRequestException{}, "BadRequestException", false},
		{&types.DatabaseErrorException{}, "DatabaseErrorException", false},
		{&types.DatabaseNotFoundException{}, "DatabaseNotFoundException", false},
		{&types.ForbiddenException{}, "ForbiddenException", false},
		{&types.HttpEndpointNotEnabledException{}, "HttpEndpointNotEnabledException", false},
		{&types.InvalidResourceStateException{}, "InvalidResourceStateException", false},
		{&types.InvalidSecretException{}, "InvalidSecretException", false},
		{&types.NotFoundException{}, "NotFoundException", false},
		{&types.SecretsErrorException{}, "SecretsErrorException", false},
		{&types.TransactionNotFoundException{}, "TransactionNotFoundException", false},
		{&types.UnsupportedResultException{}, "UnsupportedResultException", false},
		{errors.New("MARKERtransport"), "RequestFailed", false},
		{generic("SomethingNew", "MARKER; SQLState: 40001"), "SomethingNew", false}, // only database errors carry a state
	}
	for _, code := range []string{"InternalFailure", "ServiceUnavailable", "ServiceUnavailableException", "Throttling",
		"ThrottlingException", "ThrottledException", "TooManyRequestsException", "RequestLimitExceeded"} {
		rows = append(rows, row{generic(code, "MARKER"), code, true})
	}
	for state, busy := range map[string]bool{"40001": true, "40P01": true, "55P03": true, "57014": true, "57P01": true,
		"53300": true, "08006": true, "23505": false, "23503": false, "42501": false, "42P01": false, "22P02": false} {
		rows = append(rows,
			row{&types.DatabaseErrorException{Message: message(state)}, state, busy},
			row{&types.BadRequestException{Message: message(state)}, state, busy})
	}
	// An SQLSTATE counts only at the very end of the message.
	for _, text := range []string{"SQLState: 40001.", "SQLState: 40001\n", "SQLState: 40001 ", "SQLState: 4000", "SQLState: 400012",
		"SQLState: 40p01", "Detail: Key (x)=(SQLState: 40001) MARKER", "SQLState:40001"} {
		rows = append(rows, row{&types.DatabaseErrorException{Message: &text}, "DatabaseErrorException", false})
	}
	rows = append(rows, row{&types.DatabaseErrorException{
		Message: aws.String("ERROR: x Detail: Key (k)=(SQLState: 40001) exists; SQLState: 23505")}, "23505", false})
	for _, n := range []int{429, 500, 502, 503, 504} {
		rows = append(rows, row{status(n), "RequestFailed", true})
	}
	for _, n := range []int{200, 400, 403, 404, 501} {
		rows = append(rows, row{status(n), "RequestFailed", false})
	}
	for _, c := range rows {
		for i, e := range failures(t, c.err) {
			if e.Code != c.code || e.Busy != c.busy {
				t.Errorf("%T %q, way %d: %s busy=%v, want %s busy=%v", c.err, c.code, i, e.Code, e.Busy, c.code, c.busy)
			}
			if strings.Contains(fmt.Sprintf("%v %+v %#v", e, e, e), "MARKER") {
				t.Errorf("%q leaked: %#v", c.code, e)
			}
		}
	}
	t.Logf("%d error shapes, each through 3 calls", len(rows))
}

type transport func(*http.Request) (*http.Response, error)

func (f transport) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

// sdk is the real SDK client on a network that answers from reply, so error shapes and retries are its own.
func sdk(reply transport) *dataapi.DB {
	client := rdsdata.New(rdsdata.Options{
		Region: "local", BaseEndpoint: aws.String("http://127.0.0.1:1"), HTTPClient: &http.Client{Transport: reply},
		RetryMaxAttempts: 1,
		Credentials: aws.CredentialsProviderFunc(func(context.Context) (aws.Credentials, error) {
			return aws.Credentials{AccessKeyID: "fake", SecretAccessKey: "fake"}, nil
		}),
	})
	return dataapi.New(client, "cluster-x", "secret-x", "database-x")
}

// No SQL, value or message text is reachable from a store error, however it is printed or unwrapped.
func TestNothingLeaksThroughTheRealClient(t *testing.T) {
	const marker = "MARKERleak"
	for _, c := range []struct {
		status int
		shape  string
		body   string
		code   string
		busy   bool
	}{
		{400, "DatabaseErrorException", `{"message":"ERROR: MARKERleak Detail: MARKERleak; SQLState: 23505"}`, "23505", false},
		{400, "DatabaseErrorException", `{"message":"MARKERleak; SQLState: 57P01"}`, "57P01", true},
		{400, "BadRequestException", `{"message":"MARKERleak"}`, "BadRequestException", false},
		{400, "DatabaseResumingException", `{"message":"MARKERleak"}`, "DatabaseResumingException", true},
		{400, "StatementTimeoutException", `{"message":"MARKERleak","dbConnectionId":1}`, "StatementTimeoutException", true},
		{503, "ServiceUnavailableError", `{}`, "ServiceUnavailableError", true},
		{400, "ThrottlingException", `{"message":"MARKERleak"}`, "ThrottlingException", true},
		{500, "InternalServerErrorException", `{"message":"MARKERleak"}`, "InternalServerErrorException", true},
		{0, "", "", "ConnectionFailed", true},
	} {
		d := sdk(func(*http.Request) (*http.Response, error) {
			if c.status == 0 {
				return nil, errors.New(marker + " transport")
			}
			return &http.Response{StatusCode: c.status,
				Header: http.Header{"X-Amzn-Errortype": {c.shape}, "X-Amzn-Requestid": {"req-9"}},
				Body:   io.NopCloser(strings.NewReader(c.body))}, nil
		})
		s := pgstore.New(d)
		_, err := s.GetUser(t.Context(), strings.Repeat("a", 32))
		var e *pgstore.Error
		if !errors.As(err, &e) {
			t.Fatalf("%s: %v", c.shape, err)
		}
		if e.Code != c.code || errors.Is(err, pgstore.ErrBusy) != c.busy || c.status != 0 && e.RequestID != "req-9" {
			t.Errorf("%s: %v, busy = %v", c.shape, err, errors.Is(err, pgstore.ErrBusy))
		}
		text := fmt.Sprintf("%s|%v|%+v|%#v", err.Error(), err, err, err)
		for _, secret := range []string{marker, "SELECT", "trainer.", strings.Repeat("a", 32), "cluster-x", "secret-x"} {
			if strings.Contains(text, secret) {
				t.Errorf("%s: %q leaked in %s", c.shape, secret, text)
			}
		}
		var api smithy.APIError
		var operation *smithy.OperationError
		var database *types.DatabaseErrorException
		var inner *db.Error
		if errors.As(err, &api) || errors.As(err, &operation) || errors.As(err, &database) || errors.As(err, &inner) || errors.Unwrap(err) != nil {
			t.Errorf("%s: the cause is reachable", c.shape)
		}
		// The driver's own error keeps nothing either.
		_, err = d.Query(t.Context(), "SELECT "+marker, nil)
		if errors.As(err, &api) || errors.As(err, &operation) || errors.Unwrap(err) != nil || strings.Contains(fmt.Sprintf("%v %#v", err, err), marker) {
			t.Errorf("%s: the driver error: %#v", c.shape, err)
		}
	}
}

func TestContextErrorsAreVisible(t *testing.T) {
	sent := 0
	d := sdk(func(*http.Request) (*http.Response, error) { sent++; return nil, errors.New("unreachable") })
	cancelled, cancel := context.WithCancel(t.Context())
	cancel()
	_, err := d.Query(cancelled, "x", nil)
	err2 := d.InTx(cancelled, func(db.Querier) error { return nil })
	for _, err := range []error{err, err2} {
		if !errors.Is(err, context.Canceled) {
			t.Errorf("%v", err)
		}
	}
	if sent != 0 {
		t.Errorf("%d requests", sent)
	}
	// Ending while the request is in flight.
	for _, cause := range []error{context.Canceled, context.DeadlineExceeded} {
		ctx, cancel := context.WithCancelCause(t.Context())
		var ended context.Context = ctx
		if cause == context.DeadlineExceeded {
			c, stop := context.WithTimeout(t.Context(), 100*time.Millisecond)
			defer stop()
			ended = c
		}
		d := sdk(func(r *http.Request) (*http.Response, error) {
			if cause == context.Canceled {
				cancel(nil)
			}
			<-r.Context().Done()
			return nil, r.Context().Err()
		})
		_, err := d.Query(ended, "x", nil)
		var e *db.Error
		if !errors.Is(err, cause) || !errors.As(err, &e) || e.Busy {
			t.Errorf("%v: %#v", cause, err)
		}
		cancel(nil)
	}
}

// timedOut is a connection's own time-out, which also reads as the context's.
type timedOut struct{}

func (timedOut) Error() string        { return "MARKERtimeout" }
func (timedOut) Timeout() bool        { return true }
func (timedOut) Temporary() bool      { return true }
func (timedOut) Is(target error) bool { return target == context.DeadlineExceeded }

// cut is a reply that stops half way.
type cut struct{ done bool }

func (c *cut) Read(p []byte) (int, error) {
	if c.done {
		return 0, io.ErrUnexpectedEOF
	}
	c.done = true
	return copy(p, `{"records":[`), nil
}

// calls makes each kind of request fail through the real client: a statement, a begin and a commit.
func calls(t *testing.T, fail func() (*http.Response, error)) []error {
	t.Helper()
	reply := func(failing string) *dataapi.DB {
		return sdk(func(r *http.Request) (*http.Response, error) {
			if r.URL.Path == failing {
				return fail()
			}
			return &http.Response{StatusCode: 200, Header: http.Header{},
				Body: io.NopCloser(strings.NewReader(`{"transactionId":"tx"}`))}, nil
		})
	}
	nothing := func(db.Querier) error { return nil }
	_, err := reply("/Execute").Query(t.Context(), "x", nil)
	return []error{err, reply("/BeginTransaction").InTx(t.Context(), nothing), reply("/CommitTransaction").InTx(t.Context(), nothing)}
}

func TestLostRequestsAreBusy(t *testing.T) {
	for name, fail := range map[string]func() (*http.Response, error){
		"refused":   func() (*http.Response, error) { return nil, &net.OpError{Op: "dial", Err: errors.New("MARKERrefused")} },
		"closed":    func() (*http.Response, error) { return nil, io.EOF },
		"timed out": func() (*http.Response, error) { return nil, &net.OpError{Op: "dial", Err: timedOut{}} },
		"cut reply": func() (*http.Response, error) {
			return &http.Response{StatusCode: 200, Header: http.Header{}, Body: io.NopCloser(&cut{})}, nil
		},
	} {
		for i, err := range calls(t, fail) {
			var e *db.Error
			if !errors.As(err, &e) || e.Code != "ConnectionFailed" || !e.Busy || errors.Unwrap(e) != nil ||
				strings.Contains(fmt.Sprintf("%v %#v", err, err), "MARKER") {
				t.Errorf("%s, call %d: %#v", name, i, err)
			}
		}
	}
	// The SDK still sees what it may send again.
	sent := 0
	client := rdsdata.New(rdsdata.Options{
		Region: "local", BaseEndpoint: aws.String("http://127.0.0.1:1"), RetryMaxAttempts: 2,
		HTTPClient:  &http.Client{Transport: transport(func(*http.Request) (*http.Response, error) { sent++; return nil, io.EOF })},
		Credentials: aws.AnonymousCredentials{},
	})
	if _, err := dataapi.New(client, "c", "s", "d").Query(t.Context(), "x", nil); err == nil || sent != 2 {
		t.Errorf("%d sends, %v", sent, err)
	}
}

// Without credentials or configuration no request is made, and waiting would not help.
func TestNoCredentialsOrConfigurationIsNotBusy(t *testing.T) {
	sent := 0
	network := &http.Client{Transport: transport(func(*http.Request) (*http.Response, error) { sent++; return nil, io.EOF })}
	failing := func(err error) aws.CredentialsProvider {
		return aws.CredentialsProviderFunc(func(context.Context) (aws.Credentials, error) { return aws.Credentials{}, err })
	}
	good := aws.CredentialsProviderFunc(func(context.Context) (aws.Credentials, error) {
		return aws.Credentials{AccessKeyID: "fake", SecretAccessKey: "fake"}, nil
	})
	for name, options := range map[string]rdsdata.Options{
		"no credentials": {Region: "local", Credentials: failing(errors.New("MARKERnone"))},
		"no credential server": {Region: "local",
			Credentials: failing(&smithyhttp.RequestSendError{Err: errors.New("MARKERunreachable")})},
		"no region": {Credentials: good},
	} {
		options.HTTPClient, options.RetryMaxAttempts = network, 1
		_, err := dataapi.New(rdsdata.New(options), "c", "s", "d").Query(t.Context(), "x", nil)
		var e *db.Error
		if !errors.As(err, &e) || e.Code != "RequestFailed" || e.Busy {
			t.Errorf("%s: %#v", name, err)
		}
	}
	if sent != 0 {
		t.Errorf("%d requests", sent)
	}
}

// Over a real TLS connection, a reply cut off or reset half way, and one that is not what was asked for,
// leave the outcome unknown.
func TestUnreadRepliesAreBusy(t *testing.T) {
	for _, protocol := range []int{1, 2} {
		for name, reply := range map[string]func(http.ResponseWriter){
			"cut": func(w http.ResponseWriter) {
				_, _ = io.WriteString(w, `{"records":[`)
				w.(http.Flusher).Flush()
				panic(http.ErrAbortHandler) // HTTP/1.1 closes the connection, HTTP/2 resets the stream
			},
			"not JSON": func(w http.ResponseWriter) { _, _ = io.WriteString(w, "<MARKERhtml>") },
		} {
			server := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if r.ProtoMajor != protocol {
					t.Errorf("HTTP/%d, want %d", r.ProtoMajor, protocol)
				}
				_, _ = io.Copy(io.Discard, r.Body)
				if r.URL.Path == "/BeginTransaction" {
					_, _ = io.WriteString(w, `{"transactionId":"tx"}`)
					return
				}
				reply(w)
			}))
			server.EnableHTTP2 = protocol == 2
			server.StartTLS()
			client := rdsdata.New(rdsdata.Options{Region: "local", BaseEndpoint: aws.String(server.URL),
				HTTPClient: server.Client(), RetryMaxAttempts: 1, Credentials: aws.AnonymousCredentials{}})
			d := dataapi.New(client, "c", "s", "d")
			_, statement := d.Query(t.Context(), "x", nil)
			// The transaction begins; its commit is the reply that is lost.
			commit := d.InTx(t.Context(), func(db.Querier) error { return nil })
			for i, err := range []error{statement, commit} {
				var e *db.Error
				if !errors.As(err, &e) || e.Code != "ConnectionFailed" || !e.Busy || errors.Unwrap(e) != nil ||
					strings.Contains(fmt.Sprintf("%v %#v", err, err), "MARKER") {
					t.Errorf("HTTP/%d %s, call %d: %#v", protocol, name, i, err)
				}
			}
			server.Close()
		}
	}
}
