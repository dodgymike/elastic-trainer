// Package pgtest is the shared test harness: a throwaway database with its own owner and app logins on a
// local PostgreSQL server. Only tests import it.
//
// PGSTORE_TEST_ADMIN_URL names a superuser connection; without it tests are skipped. With it,
// PGSTORE_TEST_SERVER_LOG is required: a test fails if the server logged an error, or one of its markers, while it ran.
package pgtest

import (
	"context"
	"crypto/rand"
	"encoding/base64"
	"encoding/hex"
	"io"
	"net"
	"net/url"
	"os"
	"regexp"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/pgxdb"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/schema"
)

// Env is one test's database. It is removed when the test ends.
type Env struct {
	Store    *pgstore.Store // connected as the app login
	App      db.DB          // the app login
	Owner    db.DB          // the database's owner, which ran Migrate
	Admin    db.DB          // the server's superuser, connected to this database
	AppLogin string
	// URLs of this database for each login, for tests that need their own connection. Never print them.
	AppURL, OwnerURL, AdminURL string

	mu      sync.Mutex
	markers []string
	marked  map[string]bool
}

// errorLine matches the severities that carry a failed statement's text into the log.
var errorLine = regexp.MustCompile(`\b(ERROR|FATAL|PANIC):.*`)

// Dropping a test database while autovacuum is in it logs this. It carries no statement and no data.
const autovacuumStopped = "FATAL:  terminating autovacuum process due to administrator command"

// A client's message would quote a name, so this is only an autovacuum worker reaching a dropped database.
var databaseGone = regexp.MustCompile(`^FATAL:  database [0-9]+ does not exist$`)

// Marker adds values that must never appear in the server log. It is safe for concurrent use.
func (e *Env) Marker(values ...string) {
	e.mu.Lock()
	defer e.mu.Unlock()
	if e.marked == nil {
		e.marked = map[string]bool{}
	}
	for _, v := range values {
		if !e.marked[v] {
			e.marked[v] = true
			e.markers = append(e.markers, v)
		}
	}
}

// Setup changes what New makes.
type Setup struct {
	// Quiet silences the server's error log for this database only, for tests that cause errors on purpose.
	Quiet bool
	// Unmigrated leaves the database without the schema.
	Unmigrated bool
}

// New creates a database with a random name and two logins with random names and passwords, migrates it
// as the owner, and returns it. The options apply to Env.Store.
func New(t testing.TB, opts ...pgstore.Option) *Env {
	t.Helper()
	return NewWith(t, Setup{}, opts...)
}

// NewWith is New with a Setup.
func NewWith(t testing.TB, setup Setup, opts ...pgstore.Option) *Env {
	t.Helper()
	adminURL := os.Getenv("PGSTORE_TEST_ADMIN_URL")
	if adminURL == "" {
		t.Skip("PGSTORE_TEST_ADMIN_URL is not set: no local PostgreSQL to test against")
	}
	base, err := url.Parse(adminURL)
	if err != nil || !loopback(base.Hostname()) {
		t.Fatal("pgtest: the admin URL must be a URL naming a loopback address")
	}
	env := &Env{}
	watchLog(t, env) // first, so that it runs after everything has been dropped

	ctx, cancel := context.WithTimeout(context.Background(), time.Minute)
	t.Cleanup(cancel)
	admin := open(t, ctx, adminURL)

	name := "pgt_" + random(8)
	owner, ownerPassword := "pgt_owner_"+random(8), random(24)
	app, appPassword := "pgt_app_"+random(8), random(24)
	env.AppLogin = app
	env.Marker(owner, ownerPassword, app, appPassword)

	exec := func(sql string) {
		t.Helper()
		if _, err := admin.Query(ctx, sql, nil); err != nil {
			t.Fatalf("pgtest setup: %v", err)
		}
	}
	// Registered before creating, so a setup that fails half way is still cleaned up.
	t.Cleanup(func() {
		ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
		defer cancel()
		for _, sql := range []string{
			"DROP DATABASE IF EXISTS " + name, // waits for closing connections; FORCE would log FATAL
			"DROP ROLE IF EXISTS " + app,
			"DROP ROLE IF EXISTS " + owner,
		} {
			if _, err := admin.Query(ctx, sql, nil); err != nil {
				t.Errorf("pgtest cleanup: %v", err)
			}
		}
	})
	// The passwords are in the statement text: they are random, short-lived and marked, so a log of them fails.
	exec("CREATE ROLE " + owner + " LOGIN PASSWORD '" + ownerPassword + "'")
	exec("CREATE ROLE " + app + " LOGIN PASSWORD '" + appPassword + "'")
	exec("CREATE DATABASE " + name + " OWNER " + owner)
	// What whoever makes the real database must also do: PUBLIC gets nothing, the app login may connect.
	exec("REVOKE ALL ON DATABASE " + name + " FROM PUBLIC")
	exec("GRANT CONNECT ON DATABASE " + name + " TO " + app)
	exec("ALTER DATABASE " + name + " SET log_error_verbosity = 'terse'")
	if setup.Quiet {
		// Before any connection to it: the setting applies to sessions that start later.
		exec("ALTER DATABASE " + name + " SET log_min_messages = 'panic'")
	}

	as := func(user *url.Userinfo, plain *string) *pgxdb.DB {
		u := *base
		u.User, u.Path = user, "/"+name
		*plain = u.String()
		q := u.Query()
		q.Set("pool_max_conns", "12") // enough for racing goroutines to hold separate connections
		u.RawQuery = q.Encode()
		return open(t, ctx, u.String())
	}
	env.Admin = as(base.User, &env.AdminURL)
	env.Owner = as(url.UserPassword(owner, ownerPassword), &env.OwnerURL)
	env.App = marking{as(url.UserPassword(app, appPassword), &env.AppURL), env}
	if !setup.Unmigrated {
		if _, err := schema.Migrate(ctx, env.Owner, app); err != nil {
			t.Fatalf("pgtest: migrate: %v", err)
		}
	}
	env.Store = pgstore.New(env.App, opts...)
	return env
}

func open(t testing.TB, ctx context.Context, connString string) *pgxdb.DB {
	t.Helper()
	d, err := pgxdb.Open(ctx, connString)
	if err != nil {
		t.Fatalf("pgtest: %v", err)
	}
	t.Cleanup(d.Close)
	return d
}

// marking registers as markers the ids, keys and hashes the app login sends or is told.
type marking struct {
	db.DB
	env *Env
}

func (m marking) Query(ctx context.Context, sql string, args db.Args) ([]db.Row, error) {
	return m.env.query(ctx, m.DB, sql, args)
}

func (m marking) InTx(ctx context.Context, fn func(db.Querier) error) error {
	return m.DB.InTx(ctx, func(q db.Querier) error { return fn(markingTx{q, m.env}) })
}

type markingTx struct {
	q   db.Querier
	env *Env
}

func (m markingTx) Query(ctx context.Context, sql string, args db.Args) ([]db.Row, error) {
	return m.env.query(ctx, m.q, sql, args)
}

// Shorter values, such as the result id "a", would be found in any log.
const markerMin = 16

var (
	batchID = regexp.MustCompile(`"(?:id|session_id|programme_id|exerciseId)":"([^"]+)"`)
	userID  = regexp.MustCompile(`^[0-9a-f]{32}$`)
)

func (e *Env) query(ctx context.Context, q db.Querier, sql string, args db.Args) ([]db.Row, error) {
	mark := func(v string) {
		if len(v) >= markerMin {
			e.Marker(v)
		}
	}
	for name, value := range args {
		s, _ := value.(string)
		switch name {
		case "user", "family", "hash", "after", "programme":
			mark(s)
		case "google_key":
			_, tag, _ := strings.Cut(s, ".")
			mark(tag)
		case "batch":
			for _, m := range batchID.FindAllStringSubmatch(s, -1) {
				mark(m[1])
			}
		}
	}
	rows, err := q.Query(ctx, sql, args)
	for _, row := range rows {
		for _, v := range row {
			if s, ok := v.(string); ok && userID.MatchString(s) {
				mark(s)
			}
		}
	}
	return rows, err
}

func loopback(host string) bool {
	ip := net.ParseIP(host)
	return host == "localhost" || ip != nil && ip.IsLoopback()
}

func random(n int) string {
	b := make([]byte, n)
	rand.Read(b) // never fails
	return hex.EncodeToString(b)
}

// GoogleKey returns a fresh, well-formed account key and marks its tag.
func (e *Env) GoogleKey() string {
	b := make([]byte, 32)
	rand.Read(b)
	tag := base64.RawURLEncoding.EncodeToString(b)
	e.Marker(tag)
	return "1." + tag
}

// watchLog fails the test if the server's log gained an error or a marker while it ran. Tests of other
// packages share the server, so an error of theirs fails this one too.
func watchLog(t testing.TB, env *Env) {
	t.Helper()
	path := os.Getenv("PGSTORE_TEST_SERVER_LOG")
	if path == "" {
		t.Fatal("pgtest: PGSTORE_TEST_SERVER_LOG must name the server's log")
		return
	}
	info, err := os.Stat(path)
	if err != nil {
		t.Fatalf("pgtest: server log: %v", err)
	}
	t.Cleanup(func() {
		f, err := os.Open(path)
		if err != nil {
			t.Errorf("pgtest: server log: %v", err)
			return
		}
		defer f.Close()
		if _, err := f.Seek(info.Size(), io.SeekStart); err != nil {
			t.Errorf("pgtest: server log: %v", err)
			return
		}
		added, err := io.ReadAll(f)
		if err != nil {
			t.Errorf("pgtest: server log: %v", err)
			return
		}
		n := 0
		for _, line := range errorLine.FindAll(added, -1) {
			if string(line) != autovacuumStopped && !databaseGone.Match(line) {
				n++
			}
		}
		if n > 0 {
			t.Errorf("the server logged %d errors during this test", n)
		}
		env.mu.Lock()
		defer env.mu.Unlock()
		for i, m := range env.markers {
			if strings.Contains(string(added), m) {
				t.Errorf("marker %d is in the server log", i)
			}
		}
	})
}
