package pgtest

import (
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
)

// judged is a testing.TB that keeps what watchLog reports instead of failing.
type judged struct {
	testing.TB
	cleanups []func()
	errors   []string
}

func (j *judged) Cleanup(f func())             { j.cleanups = append(j.cleanups, f) }
func (j *judged) Errorf(f string, args ...any) { j.errors = append(j.errors, fmt.Sprintf(f, args...)) }

// watch runs the log check over a file that held before and then gained added.
func watch(t *testing.T, markers []string, before, added string) []string {
	t.Helper()
	path := filepath.Join(t.TempDir(), "server.log")
	if err := os.WriteFile(path, []byte(before), 0o600); err != nil {
		t.Fatal(err)
	}
	t.Setenv("PGSTORE_TEST_SERVER_LOG", path)
	env, j := &Env{}, &judged{TB: t}
	watchLog(j, env)
	env.Marker(markers...)
	if err := os.WriteFile(path, []byte(before+added), 0o600); err != nil {
		t.Fatal(err)
	}
	for _, f := range j.cleanups {
		f()
	}
	return j.errors
}

func TestLogCheckDetects(t *testing.T) {
	const stamp = "2030-01-01 00:00:00.000 UTC [1] "
	old := stamp + "ERROR:  before the test, with MARKERone\n"
	quiet := stamp + "LOG:  checkpoint starting: time\n" + stamp + "WARNING:  no privileges were granted\n" + stamp + "LOG:  an error: not one\n"
	if got := watch(t, []string{"MARKERone", "MARKERtwo"}, old, quiet); len(got) != 0 {
		t.Fatalf("a clean log: %v", got)
	}
	for _, level := range []string{"ERROR", "FATAL", "PANIC"} {
		got := watch(t, nil, old, quiet+stamp+level+":  something\n"+stamp+"STATEMENT:  x\n")
		if len(got) != 1 || got[0] != "the server logged 1 errors during this test" {
			t.Errorf("%s: %v", level, got)
		}
	}
	// The one line let through, exactly: anything else FATAL still counts.
	if got := watch(t, nil, "", stamp+autovacuumStopped+"\n"); len(got) != 0 {
		t.Errorf("autovacuum stopped by DROP DATABASE: %v", got)
	}
	for _, line := range []string{"FATAL:  terminating connection due to administrator command", autovacuumStopped + " again"} {
		if got := watch(t, nil, "", stamp+line+"\n"); len(got) != 1 {
			t.Errorf("%s: %v", line, got)
		}
	}
	// An autovacuum worker reaching a dropped database, and nothing like it.
	if got := watch(t, nil, "", stamp+"FATAL:  database 16384 does not exist\n"); len(got) != 0 {
		t.Errorf("a dropped database: %v", got)
	}
	for _, line := range []string{`FATAL:  database "16384" does not exist`, "FATAL:  database x does not exist",
		"FATAL:  database 16384 does not exist, or else", "ERROR:  database 16384 does not exist"} {
		if got := watch(t, nil, "", stamp+line+"\n"); len(got) != 1 {
			t.Errorf("%s: %v", line, got)
		}
	}
	two := watch(t, nil, "", stamp+"ERROR:  a\n"+stamp+"ERROR:  b\n")
	if len(two) != 1 || !strings.Contains(two[0], "2 errors") {
		t.Errorf("two errors: %v", two)
	}
	got := watch(t, []string{"MARKERone", "MARKERtwo"}, old, stamp+"LOG:  value MARKERtwo\n")
	if len(got) != 1 || got[0] != "marker 1 is in the server log" { // the marker itself is not repeated
		t.Errorf("a marker: %v", got)
	}
}

// A line written on purpose reaches the file the other tests read, so their silence means something.
func TestRaisedLineIsInTheServerLog(t *testing.T) {
	path := os.Getenv("PGSTORE_TEST_SERVER_LOG")
	if path == "" {
		t.Skip("PGSTORE_TEST_SERVER_LOG is not set")
	}
	env := New(t)
	line := "raised-on-purpose-" + random(12) // not a marker: it is meant to be there
	info, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := env.Admin.Query(t.Context(), "DO $$ BEGIN RAISE LOG '"+line+"'; END $$", nil); err != nil {
		t.Fatal(err)
	}
	log, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(string(log[info.Size():]), "LOG:  "+line) {
		t.Fatal("the line is not in the log")
	}
}

func (j *judged) Fatal(args ...any) {
	j.errors = append(j.errors, fmt.Sprint(args...))
	runtime.Goexit()
}

func TestServerLogPathIsRequired(t *testing.T) {
	t.Setenv("PGSTORE_TEST_SERVER_LOG", "")
	j := &judged{TB: t}
	done := make(chan bool)
	went := false
	go func() {
		defer close(done)
		watchLog(j, &Env{})
		went = true
	}()
	<-done
	if went || len(j.errors) != 1 || !strings.Contains(j.errors[0], "PGSTORE_TEST_SERVER_LOG") {
		t.Fatalf("went on = %v, %v", went, j.errors)
	}
}

// What the app login sends and is told is looked for in the log without each test having to say so.
func TestValuesAreMarked(t *testing.T) {
	env := New(t)
	ctx := t.Context()
	key := "1." + strings.Repeat("Q", 43)
	u, err := env.Store.FindOrCreateUser(ctx, key)
	if err != nil {
		t.Fatal(err)
	}
	family, result := random(16), "result-"+random(8)
	at := time.Now()
	_, err1 := env.Store.CreateFamily(ctx, u.ID, family, at.Add(time.Hour))
	err2 := env.Store.ConsumeNonce(ctx, pgstore.NonceHash{0xab}, at.Add(time.Hour))
	_, err3 := env.Store.PutNew(ctx, u.ID, at, []pgstore.Result{{ResultID: result, SessionID: "s", ProgrammeID: "p", Activity: "training"}})
	if err := errors.Join(err1, err2, err3); err != nil {
		t.Fatal(err)
	}
	for name, v := range map[string]string{"user id": u.ID, "key": strings.Repeat("Q", 43), "family id": family,
		"nonce hash": "ab" + strings.Repeat("0", 62), "result id": result} {
		if !env.marked[v] {
			t.Errorf("the %s is not marked", name)
		}
	}
	if env.marked["s"] {
		t.Error("a value too short to search for is marked")
	}
}
