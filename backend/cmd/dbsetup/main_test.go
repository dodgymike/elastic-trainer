package main

import (
	"context"
	"errors"
	"net/http"
	"reflect"
	"strings"
	"testing"

	"github.com/aws/aws-sdk-go-v2/aws"
	"github.com/aws/aws-sdk-go-v2/service/rdsdata"
	"github.com/aws/aws-sdk-go-v2/service/rdsdata/types"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/dataapi"
)

// fake answers each statement through reply, and counts how transactions end.
type fake struct {
	reply                  func(sql string) ([][]types.Field, error)
	sent                   []*rdsdata.ExecuteStatementInput
	begun, commits, rolled int
}

func (f *fake) ExecuteStatement(_ context.Context, in *rdsdata.ExecuteStatementInput, _ ...func(*rdsdata.Options)) (*rdsdata.ExecuteStatementOutput, error) {
	f.sent = append(f.sent, in)
	records, err := f.reply(*in.Sql)
	return &rdsdata.ExecuteStatementOutput{Records: records}, err
}
func (f *fake) BeginTransaction(context.Context, *rdsdata.BeginTransactionInput, ...func(*rdsdata.Options)) (*rdsdata.BeginTransactionOutput, error) {
	f.begun++
	id := "tx"
	return &rdsdata.BeginTransactionOutput{TransactionId: &id}, nil
}
func (f *fake) CommitTransaction(context.Context, *rdsdata.CommitTransactionInput, ...func(*rdsdata.Options)) (*rdsdata.CommitTransactionOutput, error) {
	f.commits++
	return &rdsdata.CommitTransactionOutput{}, nil
}
func (f *fake) RollbackTransaction(context.Context, *rdsdata.RollbackTransactionInput, ...func(*rdsdata.Options)) (*rdsdata.RollbackTransactionOutput, error) {
	f.rolled++
	return &rdsdata.RollbackTransactionOutput{}, nil
}

func long(n int64) types.Field { return &types.FieldMemberLongValue{Value: n} }
func yes() types.Field         { return &types.FieldMemberBooleanValue{Value: true} }

// emptyDatabase answers as a database with a usable login and no schema yet.
func emptyDatabase(sql string) ([][]types.Field, error) {
	if strings.Contains(sql, "nspowner") {
		return [][]types.Field{{long(0)}}, nil
	}
	if strings.Contains(sql, "pg_roles WHERE rolname") && strings.Contains(sql, "current_user") {
		return [][]types.Field{{long(1)}}, nil
	}
	return nil, nil
}

const (
	givenCluster = "MARKERcluster"
	ownerLogin   = "MARKERowner"
)

var valid = []string{"-cluster-arn", givenCluster, "-secret-arn", ownerLogin, "-database", "MARKERdatabase", "-app-login", "markerlogin"}

type outcome struct {
	status         int
	stdout, stderr string
	clients        int
}

func start(f *fake, clientErr error, env map[string]string, args ...string) outcome {
	var out, errs strings.Builder
	o := outcome{}
	o.status = run(context.Background(), args, func(k string) string { return env[k] }, &out, &errs,
		func(context.Context) (dataapi.Client, error) { o.clients++; return f, clientErr })
	o.stdout, o.stderr = out.String(), errs.String()
	return o
}

// clean checks that nothing secret or typed is echoed.
func clean(t *testing.T, o outcome) {
	t.Helper()
	for _, m := range []string{"MARKER", "markerlogin"} {
		if strings.Contains(o.stdout+o.stderr, m) {
			t.Errorf("%q echoed: %q %q", m, o.stdout, o.stderr)
		}
	}
}

func TestArguments(t *testing.T) {
	with := func(command string, more ...string) []string {
		return append(append([]string{command}, valid...), more...)
	}
	bad := map[string][]string{
		"none":                 {},
		"unknown command":      with("MARKERcommand"),
		"flags first":          append(append([]string{}, valid...), "migrate"),
		"extra argument":       with("migrate", "MARKERextra"),
		"unknown flag":         with("verify", "-MARKERflag", "x"),
		"help":                 {"migrate", "-h"},
		"bad syntax":           {"migrate", "---MARKER"},
		"flag without a value": with("migrate", "-database"),
		"setup":                with("setup"),
	}
	for i := 0; i < len(valid); i += 2 {
		args := append(append([]string{"migrate"}, valid[:i]...), valid[i+2:]...)
		bad["without "+valid[i]] = args
		bad["empty "+valid[i]] = with("migrate", valid[i], "")
	}
	for name, args := range bad {
		o := start(&fake{}, nil, map[string]string{"DB_SECRET_ARN": "MARKERenv"}, args...)
		if o.status != 1 || o.clients != 0 || o.stdout != "" || !strings.HasPrefix(o.stderr, "dbsetup: usage: ") {
			t.Errorf("%s: %+v", name, o)
		}
		clean(t, o)
	}
}

// The environment supplies the cluster and database, never the owner's secret.
func TestDefaultsAndTargets(t *testing.T) {
	env := map[string]string{"DB_CLUSTER_ARN": "env-cluster", "DB_NAME": "env-db", "DB_SECRET_ARN": "env-secret"}
	f := &fake{reply: emptyDatabase}
	if o := start(f, nil, env, "migrate", "-app-login", "markerlogin"); o.status != 1 || o.clients != 0 {
		t.Fatalf("the secret was taken from the environment: %+v", o)
	}
	for _, c := range []struct {
		args              []string
		cluster, database string
	}{
		{[]string{"migrate", "-secret-arn", ownerLogin, "-app-login", "markerlogin"}, "env-cluster", "env-db"},
		{append([]string{"migrate"}, valid...), givenCluster, "MARKERdatabase"},
	} {
		f := &fake{reply: emptyDatabase}
		o := start(f, nil, env, c.args...)
		if o.status != 0 || o.stderr != "" || o.stdout != "migrated: 3 schema files applied, rights set\n" || f.begun != 1 || f.commits != 1 || f.rolled != 0 {
			t.Fatalf("%+v, %d %d %d", o, f.begun, f.commits, f.rolled)
		}
		clean(t, o)
		got := []string{*f.sent[0].ResourceArn, *f.sent[0].SecretArn, *f.sent[0].Database}
		if !reflect.DeepEqual(got, []string{c.cluster, ownerLogin, c.database}) {
			t.Fatalf("target = %v", got)
		}
	}
}

func TestVerifyOutput(t *testing.T) {
	// Nothing there: every check but PUBLIC's fails, and the status says so.
	f := &fake{reply: func(sql string) ([][]types.Field, error) {
		if strings.Contains(sql, "count(*)") {
			return [][]types.Field{{long(0)}}, nil
		}
		return nil, nil
	}}
	o := start(f, nil, nil, append([]string{"verify"}, valid...)...)
	if o.status != 1 || o.stderr != "" || !strings.HasSuffix(o.stdout, "3 of 22 checks ok\n") ||
		strings.Count(o.stdout, "NOT OK ") != 19 || f.begun != 1 || f.commits != 1 {
		t.Fatalf("%+v", o)
	}
	clean(t, o)
	// A check of the log settings names them, and no value.
	for _, name := range []string{"log_parameter_max_length_on_error", "log_parameter_max_length,", "log_statement",
		"log_min_duration_statement", "log_min_duration_sample", "log_transaction_sample_rate", "log_error_verbosity"} {
		if !strings.Contains(o.stdout, name) {
			t.Errorf("%s is not named: %q", name, o.stdout)
		}
	}
	// The role row is read column by column.
	f.reply = func(sql string) ([][]types.Field, error) {
		switch {
		case strings.Contains(sql, "rolbypassrls"):
			return [][]types.Field{{yes(), yes(), yes(), yes(), yes(), yes(), yes(), yes(), yes(), yes(), yes()}}, nil
		case strings.Contains(sql, "count(*)"):
			return [][]types.Field{{long(0)}}, nil
		}
		return nil, nil
	}
	o = start(f, nil, nil, append([]string{"verify"}, valid...)...)
	if o.status != 1 || !strings.HasSuffix(o.stdout, "15 of 22 checks ok\n") {
		t.Fatalf("%+v", o)
	}
}

func TestFailures(t *testing.T) {
	const starting = "dbsetup: the database is starting, busy or cannot be reached; wait 20 seconds and run it again"
	text := func(s string) *string { return &s }
	for name, c := range map[string]struct {
		err    error
		stderr string
	}{
		"resuming": {&types.DatabaseResumingException{Message: text("MARKER")}, starting + " (DatabaseResumingException)\n"},
		"lock":     {&types.DatabaseErrorException{Message: text("MARKER; SQLState: 55P03")}, starting + " (55P03)\n"},
		"denied":   {&types.DatabaseErrorException{Message: text("MARKER; SQLState: 42501")}, "dbsetup: db: 42501\n"},
		"other":    {errors.New("MARKER"), "dbsetup: db: RequestFailed\n"},
	} {
		for _, command := range []string{"migrate", "verify"} {
			f := &fake{reply: func(string) ([][]types.Field, error) { return nil, c.err }}
			o := start(f, nil, nil, append([]string{command}, valid...)...)
			if o.status != 1 || o.stdout != "" || o.stderr != c.stderr || f.begun != f.rolled {
				t.Errorf("%s %s: %+v", command, name, o)
			}
			clean(t, o)
		}
	}
	// A schema error is named; a configuration error is not repeated.
	none := &fake{reply: func(string) ([][]types.Field, error) { return [][]types.Field{{long(0)}}, nil }}
	o := start(none, nil, nil, append([]string{"migrate"}, valid...)...)
	if o.status != 1 || !strings.Contains(o.stderr, "the app login is unusable") || none.rolled != 1 {
		t.Errorf("%+v", o)
	}
	clean(t, o)
	o = start(nil, errors.New("MARKERconfig"), nil, append([]string{"migrate"}, valid...)...)
	if o.status != 1 || o.stderr != "dbsetup: cannot load the AWS configuration\n" {
		t.Errorf("%+v", o)
	}
}

type transport func(*http.Request) (*http.Response, error)

func (f transport) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

func TestUnreachableAndForeign(t *testing.T) {
	var out, errs strings.Builder
	status := run(context.Background(), append([]string{"migrate"}, valid...), func(string) string { return "" }, &out, &errs,
		func(context.Context) (dataapi.Client, error) {
			return rdsdata.New(rdsdata.Options{Region: "local", BaseEndpoint: aws.String("http://127.0.0.1:1"), RetryMaxAttempts: 1,
				HTTPClient: &http.Client{Transport: transport(func(*http.Request) (*http.Response, error) {
					return nil, errors.New("MARKERrefused")
				})},
				Credentials: aws.AnonymousCredentials{},
			}), nil
		})
	const want = "dbsetup: the database is starting, busy or cannot be reached; wait 20 seconds and run it again (ConnectionFailed)\n"
	if status != 1 || out.String() != "" || errs.String() != want {
		t.Errorf("%d %q %q", status, out.String(), errs.String())
	}
	foreign := &fake{reply: func(string) ([][]types.Field, error) { return [][]types.Field{{long(1)}}, nil }}
	o := start(foreign, nil, nil, append([]string{"migrate"}, valid...)...)
	if o.status != 1 || !strings.Contains(o.stderr, "belongs to another login") || foreign.rolled != 1 {
		t.Errorf("%+v", o)
	}
	clean(t, o)
}
