package main

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"maps"
	"os/exec"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/pgtest"
)

// Fixed times, so that nothing depends on the time of day.
var (
	point = time.Date(2030, 6, 14, 12, 0, 0, 0, time.UTC)
	now   = point.Add(24 * time.Hour)
)

// arn builds a made-up cluster ARN.
func arn(name string) string {
	return strings.Join([]string{"arn", "aws", "rds", "xx-test-1", strings.Repeat("0", 12), "cluster", name}, ":")
}

func values() map[string]string {
	return map[string]string{
		"live-cluster-arn": arn("live"), "live-secret-arn": "MARKERlive", "live-database": "MARKERdb",
		"copy-cluster-arn": arn("copy"), "copy-secret-arn": "MARKERcopy", "copy-database": "MARKERdb",
		"restored-to": point.Format(time.RFC3339),
	}
}

// arguments are the good ones with some changed, and extra ones after.
func arguments(change map[string]string, extra ...string) []string {
	v := values()
	maps.Copy(v, change)
	var out []string
	for _, k := range slices.Sorted(maps.Keys(v)) {
		out = append(out, "-"+k, v[k])
	}
	return append(out, extra...)
}

// spy records the statements sent to a database and can fail them.
type spy struct {
	db.DB
	sent   []string
	before func(sql string) error
	clock  time.Time // answers the read of the database's clock
}

func (s *spy) Query(ctx context.Context, sql string, args db.Args) ([]db.Row, error) {
	s.sent = append(s.sent, sql)
	if s.before != nil {
		if err := s.before(sql); err != nil {
			return nil, err
		}
	}
	if strings.Contains(sql, "now()") {
		return []db.Row{{s.clock.Unix()}}, nil
	}
	return s.DB.Query(ctx, sql, args)
}

// world is the two databases, reached by cluster ARN as the command does.
type world struct {
	t                     *testing.T
	live, copy            *pgtest.Env
	liveSpy, copySpy      *spy
	targets               []target
	at                    time.Time // when the command runs
	skewed                bool      // the test sets the databases' clocks itself
	gone, stays, newcomer pgstore.User
}

func newWorld(t *testing.T) *world {
	w := &world{t: t, live: pgtest.New(t), copy: pgtest.New(t)}
	w.liveSpy, w.copySpy = &spy{DB: w.live.App, clock: now}, &spy{DB: w.copy.App, clock: now}
	w.at = now
	return w
}

func store(e *pgtest.Env, at time.Time) *pgstore.Store {
	return pgstore.New(e.App, pgstore.WithClock(func() time.Time { return at }))
}

// user makes an account with a session, in one or both databases, as of at.
func (w *world) user(at time.Time, both bool) pgstore.User {
	w.t.Helper()
	key := w.live.GoogleKey()
	u, err := store(w.live, at).FindOrCreateUser(w.t.Context(), key)
	if err != nil {
		w.t.Fatal(err)
	}
	w.live.Marker(u.ID)
	w.copy.Marker(u.ID, key[2:])
	if both {
		if _, err := w.copy.Owner.Query(w.t.Context(), `INSERT INTO trainer.users (id, google_key, created_at, last_seen_on)
			VALUES (CAST(:id AS text), CAST(:key AS text), to_timestamp(CAST(:at AS bigint)), CAST(CAST(:day AS text) AS date))`,
			db.Args{"id": u.ID, "key": key, "at": at.Unix(), "day": at.Format(time.DateOnly)}); err != nil {
			w.t.Fatal(err)
		}
		if _, err := store(w.copy, at).CreateFamily(w.t.Context(), u.ID, u.ID, at.Add(240*time.Hour)); err != nil {
			w.t.Fatal(err)
		}
	}
	return u
}

// restored has one account deleted on the live side since the restore point and one that stays.
func restored(t *testing.T) *world {
	w := newWorld(t)
	w.gone, w.stays = w.user(point.Add(-time.Hour), true), w.user(point.Add(-time.Hour), true)
	if err := store(w.live, point.Add(time.Hour)).DeleteUser(t.Context(), w.gone.ID); err != nil {
		t.Fatal(err)
	}
	return w
}

func (w *world) moveOn() { w.newcomer = w.user(point.Add(2*time.Hour), false) }

// everyRow is all of one database.
func everyRow(t *testing.T, e *pgtest.Env) string {
	t.Helper()
	out := ""
	for _, table := range []string{"users", "families", "results", "nonces", "rate_counters", "web_sessions", "deletion_records"} {
		rows, err := e.Owner.Query(t.Context(), "SELECT CAST(x AS text) FROM trainer."+table+" AS x ORDER BY 1", nil)
		if err != nil {
			t.Fatal(err)
		}
		out += fmt.Sprint(table, rows, "\n")
	}
	return out
}

// command runs the program. It checks that neither what was typed nor an id is printed.
func (w *world) command(args []string) (int, string, string) {
	w.t.Helper()
	var stdout, stderr bytes.Buffer
	if !w.skewed {
		w.liveSpy.clock, w.copySpy.clock = w.at, w.at
	}
	p := program{now: func() time.Time { return w.at }, stdout: &stdout, stderr: &stderr,
		connect: func(context.Context) (func(target) db.DB, error) {
			return func(to target) db.DB {
				w.targets = append(w.targets, to)
				return map[string]db.DB{arn("live"): w.liveSpy, arn("copy"): w.copySpy}[to.cluster]
			}, nil
		}}
	code := p.run(w.t.Context(), args)
	for _, secret := range []string{"MARKER", arn("live"), arn("copy"), w.gone.ID, w.stays.ID, w.newcomer.ID} {
		if secret != "" && strings.Contains(stdout.String()+stderr.String(), secret) {
			w.t.Error("something typed, or an id, is printed")
		}
	}
	return code, stdout.String(), stderr.String()
}

// counts is what a run prints. The website sessions found and deleted come last in n, and are 0 when left out.
func counts(mode string, n ...int) string {
	n = append(n, 0, 0)
	return fmt.Sprintf("%s\ndeletion records on the live side: %d\nof those, present in the copy: %d\n"+
		"deleted from the copy: %d\nfailed: %d\ntoken families found in the copy: %d\n"+
		"token families deleted: %d\nweb sessions found in the copy: %d\nweb sessions deleted: %d\ndeletion records to copy: %d\ndeletion records copied: %d\n",
		mode, n[0], n[1], n[2], n[3], n[4], n[5], n[8], n[9], n[6], n[7])
}

const (
	dry     = "dry run: nothing was changed"
	written = "delete run: the copy was written to"
	idle    = "delete run: there was nothing to change"
	mayHave = "delete run: the copy may have been changed"

	warning   = "warning: the live side has no activity clearly after -restored-to either, so live and copy cannot be told apart this way; check that they are not swapped; -delete will need -no-activity-since\n"
	noRecords = "the live side has no deletion records: this is normal only if nobody was deleted in the last 14 days; check that live and copy are not swapped\n"
	noneThere = "none of them is in the copy: this is normal only if every account deleted since the restore point was also made after it, nobody was deleted since, or they have been deleted from the copy already; otherwise check that live and copy are not swapped\n"
)

func (w *world) expect(args []string, stdout string) {
	w.t.Helper()
	code, out, errs := w.command(args)
	if code != 0 || errs != "" || out != stdout {
		w.t.Errorf("exit %d, stderr %q, stdout:\n%s\nwant:\n%s", code, errs, out, stdout)
	}
}

func TestDryRunThenDelete(t *testing.T) {
	w := restored(t)
	w.moveOn()
	liveBefore, copyBefore := everyRow(t, w.live), everyRow(t, w.copy)

	w.expect(arguments(nil), counts(dry, 1, 1, 0, 0, 2, 0, 0, 0))
	if everyRow(t, w.copy) != copyBefore {
		t.Error("the dry run wrote")
	}
	w.expect(arguments(nil, "-delete"), counts(written, 1, 1, 1, 0, 2, 2, 0, 0))
	w.expect(arguments(nil), counts(dry, 1, 0, 0, 0, 0, 0, 0, 0)+noneThere)
	w.expect(arguments(nil, "-delete"), counts(idle, 1, 0, 0, 0, 0, 0, 0, 0)+noneThere)

	if everyRow(t, w.live) != liveBefore {
		t.Error("the live side changed")
	}
	for _, sql := range w.liveSpy.sent {
		if !strings.HasPrefix(sql, "SELECT ") || strings.Contains(sql, "UPDATE") || strings.Contains(sql, "DELETE") || strings.Contains(sql, "INSERT") {
			t.Error("the live side was sent more than a SELECT")
		}
	}
	if len(w.liveSpy.sent) == 0 {
		t.Error("the live side was not read")
	}
	if _, err := w.copy.Store.GetUser(t.Context(), w.gone.ID); !errors.Is(err, pgstore.ErrNotFound) {
		t.Error("not deleted", err)
	}
	if _, err := w.copy.Store.GetUser(t.Context(), w.stays.ID); err != nil {
		t.Error("the other account:", err)
	}
	// Each side got its own secret and database.
	for _, to := range w.targets {
		want := target{arn("live"), "MARKERlive", "MARKERdb"}
		if to.cluster == arn("copy") {
			want = target{arn("copy"), "MARKERcopy", "MARKERdb"}
		}
		if to != want {
			t.Error("the wrong settings reached a side")
		}
	}
}

func TestRecordsOnlyOnTheLiveSideAreCopied(t *testing.T) {
	w := restored(t)
	w.moveOn()
	late := w.user(point.Add(time.Hour), false)
	if err := store(w.live, point.Add(3*time.Hour)).DeleteUser(t.Context(), late.ID); err != nil {
		t.Fatal(err)
	}
	w.expect(arguments(nil), counts(dry, 2, 1, 0, 0, 2, 0, 1, 0))
	w.expect(arguments(nil, "-delete"), counts(written, 2, 1, 1, 0, 2, 2, 1, 1))
}

func TestSwappedOrInUse(t *testing.T) {
	w := restored(t)
	w.moveOn()
	liveBefore, copyBefore := everyRow(t, w.live), everyRow(t, w.copy)
	swapped := arguments(map[string]string{"live-cluster-arn": arn("copy"), "copy-cluster-arn": arn("live")})
	for _, extra := range [][]string{nil, {"-delete"}, {"-delete", "-no-activity-since"}} {
		code, stdout, stderr := w.command(append(slices.Clone(swapped), extra...))
		want := "redelete: refused, nothing was changed: the copy has activity later than -restored-to; " +
			"check that live and copy are not swapped and that nothing uses the copy. If the copy has been used since an earlier run, do not swap the arguments: stop\ndeletion: copy: NewerThanRestore\n"
		if code != 1 || stdout != "" || stderr != want {
			t.Error(extra, code, stdout, stderr)
		}
	}
	if everyRow(t, w.live) != liveBefore || everyRow(t, w.copy) != copyBefore {
		t.Error("something changed")
	}
}

func TestNothingNewOnTheLiveSide(t *testing.T) {
	w := restored(t)
	copyBefore := everyRow(t, w.copy)
	code, stdout, stderr := w.command(arguments(nil, "-delete"))
	want := "redelete: refused, nothing was changed: the live side has no activity clearly after -restored-to either, so live " +
		"and copy cannot be told apart; check they are not swapped, then add -no-activity-since\ndeletion: live: NoActivitySince\n"
	if code != 1 || stdout != "" || stderr != want {
		t.Error(code, stdout, stderr)
	}
	w.expect(arguments(nil), counts(dry, 1, 1, 0, 0, 2, 0, 0, 0)+warning)
	if everyRow(t, w.copy) != copyBefore {
		t.Error("something changed")
	}
	// The extra flag alone does not write.
	w.expect(arguments(nil, "-no-activity-since"), counts(dry, 1, 1, 0, 0, 2, 0, 0, 0)+warning)
	if everyRow(t, w.copy) != copyBefore {
		t.Error("something changed")
	}
	w.expect(arguments(nil, "-delete", "-no-activity-since"), counts(written, 1, 1, 1, 0, 2, 2, 0, 0))
}

func TestNoRecordsHint(t *testing.T) {
	w := newWorld(t)
	w.user(point.Add(-time.Hour), true)
	w.moveOn()
	w.expect(arguments(nil), counts(dry, 0, 0, 0, 0, 1, 0, 0, 0)+noRecords)
	w.expect(arguments(nil, "-delete"), counts(written, 0, 0, 0, 0, 1, 1, 0, 0)+noRecords)
}

func TestFailureExitsOne(t *testing.T) {
	w := restored(t)
	w.moveOn()
	failing := func(part string) func(string) error {
		return func(sql string) error {
			if strings.Contains(sql, part) {
				return db.NewError("42501", "req-1", false, errors.New("MARKERtext"))
			}
			return nil
		}
	}
	w.copySpy.before = failing("DELETE FROM trainer.users WHERE id")
	code, stdout, stderr := w.command(arguments(nil, "-delete"))
	if code != 1 || stdout != counts(mayHave, 1, 1, 0, 1, 2, 2, 0, 0) ||
		stderr != "redelete: not finished, counts are at least; run it again\ndeletion: copy: 42501 (request req-1)\n" {
		t.Error(code, stdout, stderr)
	}
	w.copySpy.before = nil
	w.liveSpy.before = failing("user_id > ")
	code, stdout, stderr = w.command(arguments(nil, "-delete"))
	if code != 1 || stdout != counts(mayHave, 0, 0, 0, 0, 0, 0, 0, 0) || !strings.Contains(stderr, "deletion: live: 42501") {
		t.Error(code, stdout, stderr)
	}
	// A dry run writes nothing, whatever fails.
	code, stdout, stderr = w.command(arguments(nil))
	if code != 1 || stdout != "" || stderr != nothing+"deletion: live: 42501 (request req-1)\n" {
		t.Error(code, stdout, stderr)
	}
}

const nothing = "redelete: failed, nothing was changed; run it again\n"

func TestFirstReadFails(t *testing.T) {
	w := restored(t)
	w.moveOn()
	copyBefore := everyRow(t, w.copy)
	fail := func(string) error { return db.NewError("42501", "req-1", false, nil) }
	for part, s := range map[string]*spy{"copy": w.copySpy, "live": w.liveSpy} {
		s.before = fail
		for _, extra := range [][]string{nil, {"-delete"}} {
			code, stdout, stderr := w.command(arguments(nil, extra...))
			if code != 1 || stdout != "" || stderr != nothing+"deletion: "+part+": 42501 (request req-1)\n" {
				t.Error(part, extra, code, stdout, stderr)
			}
		}
		s.before = nil
	}
	if everyRow(t, w.copy) != copyBefore {
		t.Error("something changed")
	}
}

func TestClockSkew(t *testing.T) {
	w := restored(t)
	w.moveOn()
	copyBefore := everyRow(t, w.copy)
	w.skewed = true
	for part, s := range map[string]*spy{"copy": w.copySpy, "live": w.liveSpy} {
		s.clock = now.Add(2 * time.Hour)
		for _, extra := range [][]string{nil, {"-delete"}} {
			code, stdout, stderr := w.command(arguments(nil, extra...))
			want := "redelete: refused, nothing was changed: this computer's clock and a database's differ by more " +
				"than 1 hour; correct the clock and run it again\ndeletion: " + part + ": ClockSkew\n"
			if code != 1 || stdout != "" || stderr != want {
				t.Error(part, extra, code, stdout, stderr)
			}
		}
		s.clock = now
	}
	if everyRow(t, w.copy) != copyBefore {
		t.Error("something changed")
	}
}

func TestQuietCopy(t *testing.T) {
	w := newWorld(t)
	w.gone = w.user(point.Add(-72*time.Hour), true) // last seen on a day that ended 60 hours before the point
	// The copy's own record, from before the restore point, does not show an earlier run.
	earlier := w.user(point.Add(-90*time.Hour), true)
	for _, e := range []*pgtest.Env{w.live, w.copy} {
		if err := store(e, point.Add(-80*time.Hour)).DeleteUser(t.Context(), earlier.ID); err != nil {
			t.Fatal(err)
		}
	}
	if err := store(w.live, point.Add(time.Hour)).DeleteUser(t.Context(), w.gone.ID); err != nil {
		t.Fatal(err)
	}
	w.moveOn()
	copyBefore := everyRow(t, w.copy)
	w.expect(arguments(nil), counts(dry, 2, 1, 0, 0, 1, 0, 0, 0)+
		"warning: the newest activity in the copy is at least 60 hours before -restored-to; check that the copy was restored "+
		"to that time, as an older copy can hold accounts whose deletion records are already gone; -delete will need -copy-is-quiet\n")
	code, stdout, stderr := w.command(arguments(nil, "-delete"))
	want := "redelete: refused, nothing was changed: the newest activity in the copy is at least 60 hours before -restored-to; " +
		"check that the copy was restored to that time, as an older copy can hold accounts whose deletion records " +
		"are already gone, then add -copy-is-quiet\ndeletion: copy: CopyIsQuiet\n"
	if code != 1 || stdout != "" || stderr != want {
		t.Error(code, stdout, stderr)
	}
	if everyRow(t, w.copy) != copyBefore {
		t.Error("something changed")
	}
	w.expect(arguments(nil, "-delete", "-copy-is-quiet"), counts(written, 2, 1, 1, 0, 1, 1, 0, 0))

	empty := newWorld(t)
	empty.moveOn()
	empty.expect(arguments(nil), counts(dry, 0, 0, 0, 0, 0, 0, 0, 0)+
		"warning: the copy has no account, sign-in or result; check that it is the restored copy, restored to "+
		"-restored-to; -delete will need -copy-is-quiet\n"+noRecords)
	code, stdout, stderr = empty.command(arguments(nil, "-delete"))
	want = "redelete: refused, nothing was changed: the copy has no account, sign-in or result; check that it " +
		"is the restored copy, restored to -restored-to, then add -copy-is-quiet\ndeletion: copy: CopyIsQuiet\n"
	if code != 1 || stdout != "" || stderr != want {
		t.Error(code, stdout, stderr)
	}
}

// early is a restore point soon after midnight, and the arguments for it.
var early = time.Date(2030, 6, 14, 3, 0, 0, 0, time.UTC)

func earlyArgs(extra ...string) []string {
	return arguments(map[string]string{"restored-to": early.Format(time.RFC3339)}, extra...)
}

func (w *world) deleteLive(u pgstore.User, at time.Time) {
	w.t.Helper()
	if err := store(w.live, at).DeleteUser(w.t.Context(), u.ID); err != nil {
		w.t.Fatal(err)
	}
}

// The families go first, and with them the copy's latest times: the repeat must still pass.
func TestRepeatAfterAnInterruptedRun(t *testing.T) {
	w := newWorld(t)
	w.gone = w.user(early.Add(-7*24*time.Hour), true)
	signedIn := early.Add(-4 * time.Hour) // signed in again at 23:00: a new family, and seen that day
	if _, err := store(w.copy, signedIn).CreateFamily(t.Context(), w.gone.ID, strings.Repeat("f", 32), signedIn.Add(240*time.Hour)); err != nil {
		t.Fatal(err)
	}
	if err := store(w.copy, signedIn).TouchLastSeen(t.Context(), w.gone); err != nil {
		t.Fatal(err)
	}
	w.deleteLive(w.gone, early.Add(time.Hour))
	w.moveOn()
	w.expect(earlyArgs(), counts(dry, 1, 1, 0, 0, 2, 0, 0, 0))
	w.liveSpy.before = func(sql string) error {
		if strings.Contains(sql, "user_id > ") {
			return db.NewError("42501", "req-1", false, nil)
		}
		return nil
	}
	code, stdout, stderr := w.command(earlyArgs("-delete"))
	if code != 1 || stdout != counts(mayHave, 0, 0, 0, 0, 2, 2, 0, 0) {
		t.Fatal(code, stdout, stderr)
	}
	w.liveSpy.before = nil
	w.expect(earlyArgs("-delete"), counts(written, 1, 1, 1, 0, 0, 0, 0, 0))
}

// The copy's only account is deleted again, which leaves the copy empty: the repeats must still pass.
func TestRepeatWhenTheCopyIsLeftEmpty(t *testing.T) {
	w := newWorld(t)
	w.gone = w.user(point.Add(-time.Hour), true)
	w.deleteLive(w.gone, point.Add(time.Hour))
	w.moveOn()
	w.expect(arguments(nil), counts(dry, 1, 1, 0, 0, 1, 0, 0, 0))
	w.expect(arguments(nil, "-delete"), counts(written, 1, 1, 1, 0, 1, 1, 0, 0))
	w.expect(arguments(nil, "-delete"), counts(idle, 1, 0, 0, 0, 0, 0, 0, 0)+note(emptyCopy)+noneThere)
	w.expect(arguments(nil), counts(dry, 1, 0, 0, 0, 0, 0, 0, 0)+note(emptyCopy)+noneThere)
}

// What is left after the run is much older than what it deleted.
func TestRepeatBesideAnIdleAccount(t *testing.T) {
	w := newWorld(t)
	w.stays = w.user(point.Add(-55*time.Hour), true) // its last day ended 36 hours before the point
	w.gone = w.user(point.Add(-time.Hour), true)
	w.deleteLive(w.gone, point.Add(time.Hour))
	w.moveOn()
	w.expect(arguments(nil), counts(dry, 1, 1, 0, 0, 2, 0, 0, 0))
	w.expect(arguments(nil, "-delete"), counts(written, 1, 1, 1, 0, 2, 2, 0, 0))
	w.expect(arguments(nil), counts(dry, 1, 0, 0, 0, 0, 0, 0, 0)+note(hoursOld(36))+noneThere)
	w.expect(arguments(nil, "-delete"), counts(idle, 1, 0, 0, 0, 0, 0, 0, 0)+note(hoursOld(36))+noneThere)
}

// A refresh makes no new family: only the last-seen day shows it.
func TestARefreshIsNotQuiet(t *testing.T) {
	w := newWorld(t)
	w.stays = w.user(early.Add(-7*24*time.Hour), true)
	if err := store(w.copy, early.Add(-7*time.Hour)).TouchLastSeen(t.Context(), w.stays); err != nil { // 20:00
		t.Fatal(err)
	}
	w.moveOn()
	w.expect(earlyArgs(), counts(dry, 0, 0, 0, 0, 1, 0, 0, 0)+noRecords)
	w.expect(earlyArgs("-delete"), counts(written, 0, 0, 0, 0, 1, 1, 0, 0)+noRecords)
}

// Families that went without being counted, as after a lost reply, are still a change.
func TestUncountedFamiliesAreAChange(t *testing.T) {
	w := restored(t)
	w.moveOn()
	w.deleteCopy(w.gone)
	w.copySpy.before = func(sql string) error {
		if strings.Contains(sql, "DELETE FROM trainer.families") {
			_, err := w.copy.Owner.Query(t.Context(), "DELETE FROM trainer.families", nil)
			return err
		}
		return nil
	}
	w.expect(arguments(nil, "-delete"), counts(written, 1, 0, 0, 0, 1, 0, 0, 0)+noneThere)
}

// A website session in the copy is counted, and goes.
func TestWebSessionsInTheCopy(t *testing.T) {
	w := restored(t)
	w.moveOn()
	w.deleteCopy(w.gone)
	hash := strings.Repeat("ab", 32)
	w.copy.Marker(hash)
	if _, err := w.copy.Owner.Query(t.Context(), `INSERT INTO trainer.web_sessions (hash, user_id, created_at, last_used_at)
		SELECT CAST(:h AS text), id, created_at, created_at FROM trainer.users`, db.Args{"h": hash}); err != nil {
		t.Fatal(err)
	}
	w.expect(arguments(nil), counts(dry, 1, 0, 0, 0, 1, 0, 0, 0, 1, 0)+noneThere)
	w.expect(arguments(nil, "-delete"), counts(written, 1, 0, 0, 0, 1, 1, 0, 0, 1, 1)+noneThere)
	w.expect(arguments(nil), counts(dry, 1, 0, 0, 0, 0, 0, 0, 0)+noneThere)
}

func (w *world) deleteCopy(u pgstore.User) {
	w.t.Helper()
	if err := store(w.copy, point.Add(time.Hour)).DeleteUser(w.t.Context(), u.ID); err != nil {
		w.t.Fatal(err)
	}
}

const emptyCopy = "the copy is empty"

func hoursOld(n int) string {
	return fmt.Sprintf("the newest activity in the copy is at least %d hours before -restored-to", n)
}

func note(why string) string {
	return "note: " + why + ". Not refused, because the copy's later deletion records are all on the live side too, " +
		"as after an earlier run of this command. If you have not run it on this copy with this -restored-to, stop and " +
		"check both.\n"
}

func quietWarning(hours int) string {
	return "warning: " + hoursOld(hours) + "; check that the copy was restored to that time, as an older copy can hold " +
		"accounts whose deletion records are already gone; -delete will need -copy-is-quiet\n"
}

func quietRefusal(hours int, then string) string {
	return "redelete: refused, nothing was changed: " + hoursOld(hours) + "; check that the copy was restored to that " +
		"time, as an older copy can hold accounts whose deletion records are already gone" + then +
		"\ndeletion: copy: CopyIsQuiet\n"
}

const (
	addQuiet = ", then add -copy-is-quiet"
	addBoth  = "; the live side has no activity clearly after -restored-to either, so check that live and copy are not " +
		"swapped; then add both -copy-is-quiet and -no-activity-since"
)

// refused checks that the arguments are refused with stderr and that neither database changes.
func (w *world) refused(args []string, stderr string) {
	w.t.Helper()
	liveBefore, copyBefore := everyRow(w.t, w.live), everyRow(w.t, w.copy)
	code, out, errs := w.command(args)
	if code != 1 || out != "" || errs != stderr {
		w.t.Errorf("exit %d, stdout %q, stderr:\n%s\nwant:\n%s", code, out, errs, stderr)
	}
	if everyRow(w.t, w.live) != liveBefore {
		w.t.Error("the live side changed")
	}
	if everyRow(w.t, w.copy) != copyBefore {
		w.t.Error("the copy changed")
	}
}

// dryRuns checks a dry run's output and that neither database changes.
func (w *world) dryRuns(args []string, stdout string) {
	w.t.Helper()
	liveBefore, copyBefore := everyRow(w.t, w.live), everyRow(w.t, w.copy)
	w.expect(args, stdout)
	if everyRow(w.t, w.live) != liveBefore || everyRow(w.t, w.copy) != copyBefore {
		w.t.Error("the dry run wrote")
	}
}

// quietWorld has a copy whose newest activity is 60 hours before the restore point, and one account deleted
// on the live side since.
func quietWorld(t *testing.T) *world {
	w := newWorld(t)
	w.gone, w.stays = w.user(point.Add(-72*time.Hour), true), w.user(point.Add(-72*time.Hour), true)
	w.deleteLive(w.gone, point.Add(time.Hour))
	return w
}

// A run stops part way, the live records expire, and a later run is given a wrong, later -restored-to.
func TestPartialRunThenAWrongLaterRestorePoint(t *testing.T) {
	const day = 24 * time.Hour
	w := newWorld(t)
	w.gone, w.stays = w.user(point.Add(-time.Hour), true), w.user(point.Add(-time.Hour), true)
	other := w.user(point.Add(-time.Hour), true)
	w.deleteLive(w.gone, point.Add(time.Hour))
	w.deleteLive(other, point.Add(time.Hour))
	w.moveOn()

	w.at = point.Add(6 * day)
	deletions := 0
	w.copySpy.before = func(sql string) error {
		if strings.Contains(sql, "DELETE FROM trainer.users WHERE id") {
			if deletions++; deletions == 2 {
				return db.NewError("42501", "req-1", false, nil)
			}
		}
		return nil
	}
	if code, stdout, stderr := w.command(arguments(nil, "-delete")); code != 1 || stdout != counts(mayHave, 2, 2, 1, 1, 3, 3, 0, 0) {
		t.Fatal(code, stdout, stderr)
	}
	w.copySpy.before = nil

	w.at = point.Add(15 * day)
	w.user(point.Add(10*day), false) // the live side is in use after the wrong point too
	wrong := map[string]string{"restored-to": point.Add(5 * day).Format(time.RFC3339)}
	w.dryRuns(arguments(wrong), counts(dry, 0, 0, 0, 0, 0, 0, 0, 0)+quietWarning(108)+noRecords)
	w.refused(arguments(wrong, "-delete"), quietRefusal(108, addQuiet))
	w.refused(arguments(wrong, "-delete", "-no-activity-since"), quietRefusal(108, addQuiet))
}

// The live side is idle since before the restore point, but has deleted an account since.
func TestSwappedWithAnIdleLiveSide(t *testing.T) {
	swap := map[string]string{"live-cluster-arn": arn("copy"), "copy-cluster-arn": arn("live")}
	for name, afterAProperRun := range map[string]bool{"before any run": false, "after a proper run": true} {
		t.Run(name, func(t *testing.T) {
			w := quietWorld(t)
			if afterAProperRun {
				w.expect(arguments(nil, "-delete", "-no-activity-since", "-copy-is-quiet"),
					counts(written, 1, 1, 1, 0, 2, 2, 0, 0))
			}
			w.refused(arguments(swap, "-delete", "-no-activity-since"), quietRefusal(60, addQuiet))
			w.refused(arguments(swap, "-delete"), quietRefusal(60, addBoth))
		})
	}
}

// The daily sweep, run on the copy, leaves later records that no run of this command wrote.
func TestASweepOnTheCopyIsNotAnEarlierRun(t *testing.T) {
	for name, afterAProperRun := range map[string]bool{"alone": false, "with an earlier run's records": true} {
		t.Run(name, func(t *testing.T) {
			w := quietWorld(t)
			unused := w.user(time.Date(2028, 1, 1, 0, 0, 0, 0, time.UTC), true) // long unused: the sweep takes it
			w.moveOn()
			families := 3
			if afterAProperRun {
				w.expect(arguments(nil, "-delete", "-copy-is-quiet"), counts(written, 1, 1, 1, 0, 3, 3, 0, 0))
				families = 0
			}
			deleted, err := store(w.copy, now).DeleteInactive(t.Context(), unused.ID, time.Date(2028, 6, 1, 0, 0, 0, 0, time.UTC), now, 50)
			if err != nil || !deleted {
				t.Fatal(deleted, err)
			}
			if families == 3 {
				families = 2 // the sweep took the unused account's
				w.dryRuns(arguments(nil), counts(dry, 1, 1, 0, 0, families, 0, 0, 0)+quietWarning(60))
			} else {
				w.dryRuns(arguments(nil), counts(dry, 1, 0, 0, 0, families, 0, 0, 0)+quietWarning(60)+noneThere)
			}
			w.refused(arguments(nil, "-delete"), quietRefusal(60, addQuiet))
		})
	}
}

// With the live side idle too, a repeat needs both flags, says so at once, and passes with both.
func TestRepeatWithAnIdleLiveSide(t *testing.T) {
	w := quietWorld(t)
	w.refused(arguments(nil, "-delete"), quietRefusal(60, addBoth))
	w.expect(arguments(nil, "-delete", "-no-activity-since", "-copy-is-quiet"), counts(written, 1, 1, 1, 0, 2, 2, 0, 0))

	w.dryRuns(arguments(nil), counts(dry, 1, 0, 0, 0, 0, 0, 0, 0)+quietWarning(60)+warning+noneThere)
	w.refused(arguments(nil, "-delete"), quietRefusal(60, addBoth))
	w.refused(arguments(nil, "-delete", "-no-activity-since"), quietRefusal(60, addQuiet))
	w.refused(arguments(nil, "-delete", "-copy-is-quiet"), "redelete: refused, nothing was changed: the live side has no "+
		"activity clearly after -restored-to either, so live and copy cannot be told apart; check they are not swapped, then add "+
		"-no-activity-since\ndeletion: live: NoActivitySince\n")
	w.expect(arguments(nil, "-delete", "-no-activity-since", "-copy-is-quiet"), counts(idle, 1, 0, 0, 0, 0, 0, 0, 0)+noneThere)
}

// The records that would let a quiet copy pass cannot be read: nothing is written.
func TestUnreadableRecordsStopAQuietCopy(t *testing.T) {
	w := quietWorld(t)
	w.moveOn()
	w.expect(arguments(nil, "-delete", "-copy-is-quiet"), counts(written, 1, 1, 1, 0, 2, 2, 0, 0))
	w.expect(arguments(nil), counts(dry, 1, 0, 0, 0, 0, 0, 0, 0)+note(hoursOld(60))+noneThere)
	fail := func(sql string) error {
		if strings.Contains(sql, "user_id > ") {
			return db.NewError("42501", "req-1", false, nil)
		}
		return nil
	}
	for part, s := range map[string]*spy{"copy": w.copySpy, "live": w.liveSpy} {
		s.before = fail
		for _, extra := range [][]string{nil, {"-delete"}, {"-delete", "-copy-is-quiet"}} {
			w.refused(arguments(nil, extra...), nothing+"deletion: "+part+": 42501 (request req-1)\n")
		}
		s.before = nil
	}
}

// The note is printed even when the run then fails.
func TestNoteWhenTheRunFailsLater(t *testing.T) {
	w := quietWorld(t)
	w.moveOn()
	w.expect(arguments(nil, "-delete", "-copy-is-quiet"), counts(written, 1, 1, 1, 0, 2, 2, 0, 0))
	w.copySpy.before = func(sql string) error {
		if strings.Contains(sql, "count(*) AS bigint) FROM trainer.families") {
			return db.NewError("42501", "req-1", false, nil)
		}
		return nil
	}
	for args, want := range map[string]string{"": note(hoursOld(60)), "-delete": counts(mayHave, 1, 0, 0, 0, 0, 0, 0, 0) + note(hoursOld(60))} {
		extra := strings.Fields(args)
		if code, stdout, stderr := w.command(arguments(nil, extra...)); code != 1 || stdout != want || stderr == "" {
			t.Error(extra, code, stdout, stderr)
		}
	}
}

func TestNoAWSConfiguration(t *testing.T) {
	var stdout, stderr bytes.Buffer
	p := program{now: func() time.Time { return now }, stdout: &stdout, stderr: &stderr,
		connect: func(context.Context) (func(target) db.DB, error) { return nil, errors.New("MARKERpath") }}
	if code := p.run(t.Context(), arguments(nil, "-delete")); code != 1 || stdout.Len() != 0 ||
		stderr.String() != "redelete: cannot load the AWS configuration; nothing was changed\n" {
		t.Error(code, stdout.String(), stderr.String())
	}
}

func TestRefusals(t *testing.T) {
	at := func(d time.Duration) map[string]string {
		return map[string]string{"restored-to": now.Add(d).Format(time.RFC3339)}
	}
	const (
		needed = "every flag but -delete, -no-activity-since and -copy-is-quiet is needed"
		notARN = "a cluster argument is not a cluster ARN"
		same   = "live and copy are the same database"
		old    = "-restored-to is 14 days or more ago: records of deletions soon after it may be gone; do not give a later time instead: restore again"
	)
	type refusal struct {
		args []string
		want string
	}
	cases := []refusal{
		{nil, needed},
		{arguments(map[string]string{"live-cluster-arn": "MARKERcluster"}), notARN},
		{arguments(map[string]string{"copy-cluster-arn": "MARKERcluster"}), notARN},
		{arguments(map[string]string{"copy-cluster-arn": strings.Replace(arn("copy"), ":cluster:", ":db:", 1)}), notARN},
		{arguments(map[string]string{"copy-cluster-arn": strings.Replace(arn("copy"), strings.Repeat("0", 12), strings.Repeat("0", 11), 1)}), notARN},
		{arguments(map[string]string{"copy-cluster-arn": arn("copy") + " MARKER"}), notARN},
		{arguments(map[string]string{"copy-cluster-arn": arn("live")}), same},
		{arguments(map[string]string{"copy-cluster-arn": arn("LIVE")}), same},
		{arguments(nil, "MARKERextra"), "there are arguments that are not flags"},
		{arguments(nil, "-delete", "false"), "there are arguments that are not flags"},
		{arguments(nil, "-MARKERflag"), "unknown flag or bad value"},
		{arguments(nil, "-delete=MARKER"), "unknown flag or bad value"},
		{arguments(nil, "-restored-to"), "unknown flag or bad value"},
		{arguments(map[string]string{"restored-to": "MARKERtime"}), "-restored-to is not an RFC 3339 time"},
		{arguments(map[string]string{"restored-to": "2030-06-14 12:00:00"}), "-restored-to is not an RFC 3339 time"},
		{arguments(at(time.Second)), "-restored-to is in the future"},
		{arguments(at(-14 * 24 * time.Hour)), old},
		{arguments(at(-400 * 24 * time.Hour)), old},
	}
	for name := range values() {
		cases = append(cases, refusal{arguments(map[string]string{name: ""}), needed})
	}
	for i, c := range cases {
		var stdout, stderr bytes.Buffer
		p := program{now: func() time.Time { return now }, stdout: &stdout, stderr: &stderr,
			connect: func(context.Context) (func(target) db.DB, error) {
				t.Errorf("case %d connected", i)
				return nil, errors.New("no")
			}}
		if code := p.run(t.Context(), c.args); code != 2 || stdout.Len() != 0 || stderr.String() != "redelete: "+c.want+"\n"+usage+"\n" {
			t.Errorf("case %d: %d %q %q", i, code, stdout.String(), stderr.String())
		}
	}
}

func TestParse(t *testing.T) {
	o, err := parse(arguments(nil), now)
	if err != nil || o.run.Apply || o.run.NoActivitySince || o.run.CopyIsQuiet || !o.run.RestoredTo.Equal(point) {
		t.Fatal(o.run, err)
	}
	if o.live != (target{arn("live"), "MARKERlive", "MARKERdb"}) || o.copy != (target{arn("copy"), "MARKERcopy", "MARKERdb"}) {
		t.Error("the sides are not as typed")
	}
	o, err = parse(arguments(nil, "-delete", "-no-activity-since", "-copy-is-quiet"), now)
	if err != nil || !o.run.Apply || !o.run.NoActivitySince || !o.run.CopyIsQuiet {
		t.Error(o.run, err)
	}
	// Accepted: another database of the same cluster, a zone offset, both ends of the time, another partition.
	for _, change := range []map[string]string{
		{"copy-cluster-arn": arn("live"), "copy-database": "other"},
		{"restored-to": "2030-06-14T14:00:00+02:00"},
		{"restored-to": now.Format(time.RFC3339)},
		{"restored-to": now.Add(-14*24*time.Hour + time.Second).Format(time.RFC3339)},
		{"copy-cluster-arn": strings.Replace(arn("copy"), ":aws:", ":aws-us-gov:", 1)},
	} {
		if _, err := parse(arguments(change), now); err != nil {
			t.Error(change["restored-to"], err)
		}
	}
}

func TestHelp(t *testing.T) {
	for _, flag := range []string{"-h", "-help", "--help"} {
		var stdout, stderr bytes.Buffer
		p := program{now: time.Now, stdout: &stdout, stderr: &stderr}
		if code := p.run(t.Context(), []string{flag}); code != 0 || stderr.Len() != 0 {
			t.Fatal(flag, code, stderr.String())
		}
		text := strings.Join(strings.Fields(stdout.String()), " ")
		for _, must := range []string{
			"-live-cluster-arn", "-copy-database", "-restored-to", "-delete", "-no-activity-since",
			"every token family", "everyone is signed out", "dry run", "nothing uses the copy yet",
			"no longer accepts requests, nor runs its sweep", "at most 7 days back", "14 days", "Data API", "app login",
			"more than 5 minutes later", "last seen on a later day", "Only the copy is written", "safe to repeat",
			"every count for the copy must be 0", "0, 1 (failure or refusal) or 2 (usage)",
			"copies in the live side's other deletion records, keeping their dates",
			"gets a new record, kept for 14 days from that run",
			"last-seen day counted to its end", "a deletion record dated later than -restored-to",
			"every such record is on the live side too", "the live side has activity after -restored-to",
			"the sweep or the app run on the copy", "swapped", "both -copy-is-quiet and -no-activity-since",
			"-copy-is-quiet", "the time used for the restore itself, not typed from memory",
			"an older copy can hold accounts whose deletion records are already gone",
			"more than 24 hours before -restored-to", "more than 1 hour",
			"Any backup of the copy made before this has run still holds the deleted accounts",
			"last-seen dates in the copy are as at the restore point",
			"can look unused to the sweep",
		} {
			if !strings.Contains(text, must) {
				t.Errorf("the help does not say %q", must)
			}
		}
	}
	for _, line := range strings.Split(help, "\n") {
		if len(line) > 116 {
			t.Errorf("a line of the help is %d long", len(line))
		}
	}
	// The library's ceiling and the message's "14 days" must stay the same thing.
	if pgstore.DeletionKeep != 14*24*time.Hour {
		t.Error("the help's 14 days is wrong")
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
		if strings.HasPrefix(d, "github.com/jackc/") || strings.HasSuffix(d, "/pgxdb") || strings.HasSuffix(d, "/pgtest") {
			t.Errorf("linked: %s", d)
		}
	}
}
