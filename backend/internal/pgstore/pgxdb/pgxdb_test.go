package pgxdb

import (
	"context"
	"errors"
	"fmt"
	"net"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"testing"

	"github.com/jackc/pgx/v5"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
)

// noPG empties every PG* variable this process has, so that a case sets only its own.
func noPG(t *testing.T) {
	for _, kv := range os.Environ() {
		if name, _, _ := strings.Cut(kv, "="); strings.HasPrefix(name, "PG") && !strings.HasPrefix(name, "PGSTORE_") {
			t.Setenv(name, "")
			os.Unsetenv(name)
		}
	}
}

func TestOpenRefusesOtherServers(t *testing.T) {
	noPG(t)
	refused := func(name, conn string) {
		t.Helper()
		d, err := Open(t.Context(), conn)
		if !errors.Is(err, ErrNotLocal) || d != nil {
			t.Errorf("%s: %v", name, err)
		}
	}
	for _, conn := range []string{
		"postgres://u@192.0.2.1/x", "postgres://u@db.example.invalid/x", "postgres://u@127.0.0.1.example.invalid/x",
		"postgres://u@[2001:db8::1]/x", "postgres://u@0.0.0.0/x", "host=192.0.2.1 user=u",
		"postgres://u@127.0.0.1,192.0.2.1/x", "postgres://u@192.0.2.1,127.0.0.1/x", "host=127.0.0.1,example.invalid",
		"postgres://u@127.0.0.1/x?host=192.0.2.1", "postgres://u@LOCALHOST.example.invalid/x",
	} {
		refused(conn, conn)
	}
	t.Run("PGHOST", func(t *testing.T) {
		t.Setenv("PGHOST", "192.0.2.1")
		refused("PGHOST", "user=u")
		refused("PGHOST", "postgres:///x")
	})
	t.Run("PGHOST list", func(t *testing.T) {
		t.Setenv("PGHOST", "127.0.0.1,192.0.2.1")
		refused("PGHOST list", "user=u")
	})
	t.Run("PGSERVICE", func(t *testing.T) {
		file := filepath.Join(t.TempDir(), "services")
		if err := os.WriteFile(file, []byte("[away]\nhost=192.0.2.1\n"), 0o600); err != nil {
			t.Fatal(err)
		}
		t.Setenv("PGSERVICEFILE", file)
		t.Setenv("PGSERVICE", "away")
		refused("PGSERVICE", "user=u")
	})
	// A bad string is never quoted back.
	_, err := Open(t.Context(), "postgres://u:MARKERpassword@127.0.0.1:MARKERport/x")
	if !errors.Is(err, ErrConfig) || strings.Contains(fmt.Sprintf("%v %+v %#v", err, err, err), "MARKER") {
		t.Errorf("%v", err)
	}
}

// Whatever the environment says, an accepted pool dials only loopback, without TLS or a fallback.
func TestPoolDialsOnlyLoopback(t *testing.T) {
	noPG(t)
	for k, v := range map[string]string{"PGHOSTADDR": "192.0.2.1", "PGSSLMODE": "require", "PGPORT": "1"} {
		t.Setenv(k, v)
	}
	for _, conn := range []string{"postgres://u@localhost/x", "postgres://u@127.0.0.1/x?sslmode=prefer", "postgres://u@[::1]/x", "host=/nowhere user=u"} {
		d, err := Open(t.Context(), conn)
		if err != nil {
			t.Fatalf("%s: %v", conn, err)
		}
		c := d.pool.Config().ConnConfig
		if c.TLSConfig != nil || len(c.Fallbacks) != 0 {
			t.Errorf("%s: TLS or fallbacks kept", conn)
		}
		// Where "localhost" or anything else might resolve to.
		for _, addr := range []string{"192.0.2.1:5432", "198.51.100.1:5432", "[2001:db8::1]:5432", "0.0.0.0:5432", "example.invalid:5432", "localhost:5432", "nonsense"} {
			if conn, err := c.DialFunc(t.Context(), "tcp", addr); conn != nil || !errors.Is(err, ErrNotLocal) {
				t.Errorf("dial %s: %v", addr, err)
			}
		}
		d.Close()
	}
	// A name that resolves elsewhere is stopped at the dial, so nothing is sent there.
	d, err := Open(t.Context(), "postgres://u@localhost/x")
	if err != nil {
		t.Fatal(err)
	}
	defer d.Close()
	config := d.pool.Config().ConnConfig
	config.LookupFunc = func(context.Context, string) ([]string, error) { return []string{"192.0.2.1"}, nil }
	_, err = pgx.ConnectConfig(t.Context(), config)
	if !errors.Is(err, ErrNotLocal) {
		t.Errorf("resolved elsewhere: %v", err)
	}
	// And loopback itself does dial.
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	conn, err := dialLocal(t.Context(), "tcp", listener.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	conn.Close()
}

func TestRewrite(t *testing.T) {
	for _, c := range []struct {
		sql    string
		args   db.Args
		out    string
		values []any
	}{
		{"SELECT :a, :b_2", db.Args{"a": "x", "b_2": int64(1)}, "SELECT $1, $2", []any{"x", int64(1)}},
		{"SELECT :b, :a, :b, :a", db.Args{"a": 1, "b": 2}, "SELECT $1, $2, $1, $2", []any{2, 1}},
		{"SELECT CAST(:a AS text)", db.Args{"a": nil}, "SELECT CAST($1 AS text)", []any{nil}},
		{"SELECT ':no', 'it''s :no', \":no\", :a", db.Args{"a": true}, "SELECT ':no', 'it''s :no', \":no\", $1", []any{true}},
		{"-- :no\nSELECT :a -- :no", db.Args{"a": 1}, "-- :no\nSELECT $1 -- :no", []any{1}},
		{"SELECT 1-:a", db.Args{"a": 1}, "SELECT 1-$1", []any{1}},
		{"SELECT '^[A-Za-z0-9._:-]$', x[1:2], ':", nil, "SELECT '^[A-Za-z0-9._:-]$', x[1:2], ':", nil},
		{"SELECT 1 :", nil, "SELECT 1 :", nil},
	} {
		out, values, err := rewrite(c.sql, c.args)
		if err != nil || out != c.out || !reflect.DeepEqual(values, c.values) {
			t.Errorf("rewrite(%q) = %q %v %v", c.sql, out, values, err)
		}
	}
	for name, c := range map[string]struct {
		sql  string
		args db.Args
	}{
		"missing argument":      {"SELECT :a", nil},
		"unused argument":       {"SELECT 1", db.Args{"a": 1}},
		"only inside quotes":    {"SELECT ':a'", db.Args{"a": 1}},
		"only inside a comment": {"SELECT 1 -- :a", db.Args{"a": 1}},
		"a longer name":         {"SELECT :ab", db.Args{"a": 1}},
		"different case":        {"SELECT :A", db.Args{"a": 1}},
		// "::" is not supported (no statement may use it): it is refused, not sent half rewritten.
		"a double colon cast": {"SELECT 1::bigint", nil},
	} {
		_, _, err := rewrite(c.sql, c.args)
		var e *db.Error
		if !errors.As(err, &e) || e.Code != "BadParameters" || e.Busy {
			t.Errorf("%s: %v", name, err)
		}
	}
}

// Only the SQLSTATE of a server's error is kept, and a failed connection is busy.
func TestFailureKeepsNoText(t *testing.T) {
	noPG(t)
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	addr := listener.Addr().String()
	listener.Close()
	d, err := Open(t.Context(), "postgres://u:MARKERpassword@"+addr+"/x")
	if err != nil {
		t.Fatal(err)
	}
	defer d.Close()
	_, err = d.Query(t.Context(), "SELECT 1", nil)
	err2 := d.InTx(t.Context(), func(db.Querier) error { return nil })
	for _, err := range []error{err, err2} {
		var e *db.Error
		if !errors.As(err, &e) || e.Code != "ConnectionFailed" || !e.Busy || strings.Contains(fmt.Sprintf("%v %#v", err, err), "MARKER") {
			t.Errorf("%#v", err)
		}
	}
}
