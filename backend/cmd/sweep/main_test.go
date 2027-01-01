package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"log/slog"
	"maps"
	"os"
	"os/exec"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/aws/aws-lambda-go/lambda"

	"github.com/dodgymike/elastic-trainer/backend/internal/deletion"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/pgtest"
)

// spy sees every statement and can fail it.
type spy struct {
	db.DB
	deadlines []time.Time
	before    func(sql string) error
}

func (s *spy) Query(ctx context.Context, sql string, args db.Args) ([]db.Row, error) {
	d, _ := ctx.Deadline()
	s.deadlines = append(s.deadlines, d)
	if s.before != nil {
		if err := s.before(sql); err != nil {
			return nil, err
		}
	}
	return s.DB.Query(ctx, sql, args)
}

func sweeperOn(d db.DB, now func() time.Time) *deletion.Sweeper {
	return deletion.NewSweeper(deletion.Config{Store: pgstore.New(d, pgstore.WithClock(now)), DB: d, Now: now})
}

// invoke runs the handler once and returns its log, which must be one JSON line.
func invoke(t *testing.T, ctx context.Context, sweeper *deletion.Sweeper) (map[string]any, string, error) {
	t.Helper()
	var out bytes.Buffer
	err := handler(sweeper, slog.New(slog.NewJSONHandler(&out, nil)))(ctx)
	var line map[string]any
	if strings.Count(out.String(), "\n") != 1 || json.Unmarshal(out.Bytes(), &line) != nil {
		t.Fatalf("not one JSON line: %q", out.String())
	}
	return line, out.String(), err
}

// work makes one inactive user and one expired nonce, and returns the user's id and account key.
func work(t *testing.T, e *pgtest.Env) (id, key string) {
	t.Helper()
	long := time.Date(2000, 1, 1, 0, 0, 0, 0, time.UTC)
	s := pgstore.New(e.App, pgstore.WithClock(func() time.Time { return long }))
	key = e.GoogleKey()
	u, err := s.FindOrCreateUser(t.Context(), key)
	if err != nil {
		t.Fatal(err)
	}
	if err := s.ConsumeNonce(t.Context(), pgstore.NonceHash{1}, long.Add(time.Minute)); err != nil {
		t.Fatal(err)
	}
	e.Marker(u.ID)
	return u.ID, key
}

var fields = []string{"expiredBatches", "expiredDeletionRecords", "expiredFamilies", "expiredMs", "expiredNonces",
	"expiredRateCounters", "expiredWebSessions", "found", "inactive", "inactiveFailed", "inactiveMs", "inactiveNotTried", "level", "msg", "reason", "time"}

func TestHandlerLogsOneLine(t *testing.T) {
	e := pgtest.New(t)
	id, key := work(t, e)
	at := time.Now()
	s := &spy{DB: e.App, before: func(string) error { return nil }}
	s.before = func(sql string) error {
		switch {
		case strings.Contains(sql, "ORDER BY last_seen_on"):
			at = at.Add(3 * time.Second)
		case strings.Contains(sql, "DELETE FROM trainer.nonces"):
			at = at.Add(5 * time.Second)
		}
		return nil
	}
	line, text, err := invoke(t, t.Context(), sweeperOn(s, func() time.Time { return at }))
	if err != nil {
		t.Fatal(err)
	}
	if got := slices.Sorted(maps.Keys(line)); !slices.Equal(got, fields) {
		t.Error("fields:", got)
	}
	for name, want := range map[string]any{"msg": "sweep", "level": "INFO", "reason": "ok", "found": 1.0, "inactive": 1.0,
		"expiredNonces": 1.0, "expiredFamilies": 0.0, "expiredRateCounters": 0.0, "expiredDeletionRecords": 0.0, "expiredWebSessions": 0.0,
		"inactiveFailed": 0.0, "inactiveNotTried": 0.0, "expiredBatches": 1.0, "inactiveMs": 3000.0, "expiredMs": 5000.0} {
		if line[name] != want {
			t.Errorf("%s = %v, want %v", name, line[name], want)
		}
	}
	if strings.Contains(text, id) || strings.Contains(text, key[2:]) {
		t.Error("an id is in the log")
	}
}

func TestHandlerFailureIsReturnedAndSafe(t *testing.T) {
	e := pgtest.New(t)
	id, key := work(t, e)
	// Both parts fail, with errors whose other text must not appear.
	s := &spy{DB: e.App, before: func(sql string) error {
		if strings.Contains(sql, "now()") {
			return nil
		}
		return db.NewError("42501", "req-1", false, errors.New("MARKERtext "+id))
	}}
	line, text, err := invoke(t, t.Context(), sweeperOn(s, time.Now))
	const part = ": 42501 (request req-1)"
	if err == nil || err.Error() != "deletion: inactive"+part+"\ndeletion: expired"+part {
		t.Fatal(err)
	}
	if line["level"] != "ERROR" || line["reason"] != "deletion: inactive"+part+"; deletion: expired"+part {
		t.Error(line)
	}
	for _, bad := range []string{"MARKER", id, key[2:]} {
		if strings.Contains(text+err.Error(), bad) {
			t.Error("foreign text in the log or the error")
		}
	}
	// A clock that is wrong fails the invocation too.
	line, _, err = invoke(t, t.Context(), sweeperOn(e.App, func() time.Time { return time.Now().Add(48 * time.Hour) }))
	if !errors.Is(err, deletion.ErrClockSkew) || line["reason"] != "deletion: clock: ClockSkew" || line["level"] != "ERROR" {
		t.Error(line, err)
	}
}

// One account that cannot be deleted fails the invocation, whatever else was done.
func TestHandlerFailsForOneAccount(t *testing.T) {
	e := pgtest.New(t)
	id, _ := work(t, e)
	s := &spy{DB: e.App, before: func(sql string) error {
		if strings.Contains(sql, "DELETE FROM trainer.users") {
			return db.NewError("42501", "req-1", false, nil)
		}
		return nil
	}}
	line, text, err := invoke(t, t.Context(), sweeperOn(s, time.Now))
	if err == nil || line["level"] != "ERROR" || line["inactiveFailed"] != 1.0 || line["inactiveNotTried"] != 0.0 || line["inactive"] != 0.0 ||
		line["expiredNonces"] != 1.0 || strings.Contains(text, id) {
		t.Error(err, line)
	}
}

// With 51 accounts due, 50 are deleted, and the invocation fails with a fixed reason that says how many were left.
func TestHandlerFailsWhenTooManyAreDue(t *testing.T) {
	e := pgtest.New(t)
	if _, err := e.Owner.Query(t.Context(), `INSERT INTO trainer.users (id, google_key, created_at, last_seen_on)
		SELECT md5('due' || g), '1.' || rpad(md5('key' || g), 43, 'x'), TIMESTAMPTZ '2000-01-01 00:00Z', DATE '2000-01-01'
		FROM generate_series(1, 51) AS g`, nil); err != nil {
		t.Fatal(err)
	}
	line, _, err := invoke(t, t.Context(), sweeperOn(e.App, time.Now))
	if !errors.Is(err, deletion.ErrTooMany) || line["level"] != "ERROR" || line["reason"] != "deletion: inactive: TooManyInactive" ||
		line["found"] != 51.0 || line["inactive"] != 50.0 || line["inactiveNotTried"] != 1.0 || line["inactiveFailed"] != 0.0 {
		t.Error(err, line)
	}
}

func TestHandlerStopsBeforeLambdaDoes(t *testing.T) {
	e := pgtest.New(t)
	for _, c := range []struct{ left, want time.Duration }{
		{0, 4 * time.Minute},
		{100 * time.Second, 85 * time.Second},
		{time.Hour, 4 * time.Minute},
	} {
		s := &spy{DB: e.App}
		ctx := t.Context()
		start := time.Now()
		if c.left > 0 {
			var cancel context.CancelFunc
			ctx, cancel = context.WithDeadline(ctx, start.Add(c.left))
			defer cancel()
		}
		if _, _, err := invoke(t, ctx, sweeperOn(s, time.Now)); err != nil {
			t.Fatal(err)
		}
		// The first call, the clock read, has the whole of the handler's time.
		if d := s.deadlines[0].Sub(start) - c.want; d < -5*time.Second || d > 5*time.Second {
			t.Errorf("%v left: %v", c.left, s.deadlines[0].Sub(start))
		}
	}
	// Inside the margin there is no time to do anything.
	s := &spy{DB: e.App}
	ctx, cancel := context.WithTimeout(t.Context(), margin-time.Second)
	defer cancel()
	_, _, err := invoke(t, ctx, sweeperOn(s, time.Now))
	if !errors.Is(err, deletion.ErrOutOfTime) || len(s.deadlines) != 0 {
		t.Error(err, len(s.deadlines))
	}
}

func TestLambdaEventIsIgnored(t *testing.T) {
	e := pgtest.New(t)
	h := lambda.NewHandler(handler(sweeperOn(e.App, time.Now), slog.New(slog.DiscardHandler)))
	for _, event := range []string{`{}`, `{"source":"MARKER","detail":{"a":1}}`, `"text"`, `null`} {
		if _, err := h.Invoke(t.Context(), []byte(event)); err != nil {
			t.Errorf("%s: %v", event, err)
		}
	}
}

func TestDeadline(t *testing.T) {
	now := time.Now()
	if got := deadline(t.Context(), now); !got.Equal(now.Add(4 * time.Minute)) {
		t.Error("no deadline:", got.Sub(now))
	}
	for left, want := range map[time.Duration]time.Duration{
		time.Minute: 45 * time.Second, 15 * time.Minute: 4 * time.Minute,
		4*time.Minute + 15*time.Second: 4 * time.Minute, 4*time.Minute + 14*time.Second: 4*time.Minute - time.Second,
	} {
		ctx, cancel := context.WithDeadline(t.Context(), now.Add(left))
		defer cancel()
		if got := deadline(ctx, now).Sub(now); got != want {
			t.Errorf("%v left: %v", left, got)
		}
	}
}

func TestSettings(t *testing.T) {
	all := map[string]string{"DB_CLUSTER_ARN": "MARKERcluster", "DB_SECRET_ARN": "MARKERsec", "DB_NAME": "MARKERname"}
	var asked []string
	got, err := readSettings(func(name string) string { asked = append(asked, name); return all[name] })
	if err != nil || got != (settings{"MARKERcluster", "MARKERsec", "MARKERname"}) || len(asked) != 3 {
		t.Fatal(got, err, asked)
	}
	for missing := range all {
		_, err := setup(t.Context(), func(name string) string {
			if name == missing {
				return ""
			}
			return all[name]
		})
		if err == nil || err.Error() != "missing settings: "+missing {
			t.Error(err)
		}
	}
	_, err = setup(t.Context(), func(string) string { return "" })
	if err == nil || err.Error() != "missing settings: DB_CLUSTER_ARN, DB_SECRET_ARN, DB_NAME" {
		t.Error(err)
	}
	// With all three it builds a sweeper without calling anything.
	t.Setenv("AWS_CONFIG_FILE", os.DevNull)
	t.Setenv("AWS_SHARED_CREDENTIALS_FILE", os.DevNull)
	t.Setenv("AWS_PROFILE", "")
	if s, err := setup(t.Context(), func(name string) string { return all[name] }); s == nil || err != nil {
		t.Error(err)
	}
}

// The program itself, run again as a child, fails at start-up when a setting is missing.
func TestMainWithoutSettings(t *testing.T) {
	if os.Getenv("SWEEP_RUN_MAIN") == "1" {
		main()
		return
	}
	cmd := exec.CommandContext(t.Context(), os.Args[0], "-test.run=^TestMainWithoutSettings$")
	cmd.Env = []string{"SWEEP_RUN_MAIN=1", "DB_NAME=MARKERname"}
	out, err := cmd.Output()
	var exit *exec.ExitError
	if !errors.As(err, &exit) || exit.ExitCode() != 1 {
		t.Fatal(err)
	}
	if !strings.Contains(string(out), "missing settings: DB_CLUSTER_ARN, DB_SECRET_ARN") || strings.Contains(string(out), "MARKER") {
		t.Errorf("%s", out)
	}
}

func TestDependencies(t *testing.T) {
	out, err := exec.CommandContext(t.Context(), "go", "list", "-deps", ".").CombinedOutput()
	if err != nil {
		t.Fatalf("go list: %v: %s", err, out)
	}
	deps := strings.Fields(string(out))
	if len(deps) < 50 || !slices.ContainsFunc(deps, func(d string) bool { return strings.HasSuffix(d, "/internal/deletion") }) {
		t.Fatalf("only %d packages listed", len(deps))
	}
	for _, d := range deps {
		for _, bad := range []string{"github.com/jackc/", "/pgxdb", "/pgtest", "elastic-trainer/backend/internal/auth", "/service/kms", "/service/dynamodb", "/cmd/local"} {
			if strings.Contains(d, bad) {
				t.Errorf("linked: %s", d)
			}
		}
	}
}
