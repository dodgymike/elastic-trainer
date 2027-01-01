package deletion

import (
	"context"
	"encoding/hex"
	"errors"
	"regexp"
	"strings"
	"testing"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/pgtest"
)

// sides are a live database and its copy, each behind a spy, with stores at now.
type sides struct {
	live, copy       *pgtest.Env
	liveSpy, copySpy *spy
}

func newSides(t *testing.T) *sides {
	live, copied := pgtest.New(t), pgtest.New(t)
	return &sides{live: live, copy: copied, liveSpy: &spy{DB: live.App, clock: now}, copySpy: &spy{DB: copied.App, clock: now}}
}

// database is one side as the command builds it.
type database struct {
	*pgstore.Store
	Extra
}

func side(d db.DB, at time.Time) database { return database{storeAt(d, at), NewExtra(d)} }

func (s *sides) run(ctx context.Context, d Redeleter, o RedeleteOptions) (RedeleteReport, error) {
	if d.Now == nil {
		d.Now = clockAt(now)
	}
	return d.Redelete(ctx, side(s.liveSpy, now), side(s.copySpy, now), o)
}

var (
	dryRun = RedeleteOptions{RestoredTo: point}
	apply  = RedeleteOptions{RestoredTo: point, Apply: true}
	forced = RedeleteOptions{RestoredTo: point, Apply: true, NoActivitySince: true, CopyIsQuiet: true}
	small  = Redeleter{Page: 2, FamiliesBatch: 2, Now: clockAt(now)}
)

var writing = regexp.MustCompile(`\b(INSERT|UPDATE|DELETE|TRUNCATE|FOR|nextval)\b`)

// onlyReads fails if a statement sent to p was anything but a plain SELECT.
func onlyReads(t *testing.T, p *spy) {
	t.Helper()
	p.mu.Lock()
	defer p.mu.Unlock()
	if len(p.sent) == 0 {
		t.Fatal("no statement was sent")
	}
	for _, s := range p.sent {
		if s.sql[:7] != "SELECT " || writing.MatchString(s.sql) {
			t.Errorf("not a plain SELECT: %s", s.kind)
		}
	}
}

// history is what happened before and after the restore point.
type history struct {
	stay, leaver, expired, revoked, idle, again, failing pgstore.User
	againKey                                             string
	againNew, lateGone, lateStays                        pgstore.User
}

// deletedLive are the accounts the live side has deleted since the restore point.
func (h history) deletedLive() []string {
	return []string{h.leaver.ID, h.idle.ID, h.again.ID, h.failing.ID, h.lateGone.ID}
}

// deletedInCopy are those of them that the copy holds.
func (h history) deletedInCopy() []string {
	return []string{h.leaver.ID, h.idle.ID, h.again.ID, h.failing.ID}
}

func (h history) ids() []string {
	return append(h.deletedLive(), h.stay.ID, h.expired.ID, h.revoked.ID, h.againNew.ID, h.lateStays.ID)
}

// restoreScene makes a live database, copies every row at the restore point, then carries on using the live one.
func restoreScene(t *testing.T) (*sides, history) {
	t.Helper()
	s := newSides(t)
	var h history
	before := point.Add(-time.Hour)
	month := 30 * 24 * time.Hour
	h.stay = userSeen(t, s.live, before)
	everything(t, s.live, h.stay.ID, before)
	h.leaver = userSeen(t, s.live, before)
	everything(t, s.live, h.leaver.ID, before)
	h.expired = userSeen(t, s.live, before)
	family(t, s.live, h.expired.ID, before.Add(-48*time.Hour), time.Hour)
	h.revoked = userSeen(t, s.live, before)
	revoked := family(t, s.live, h.revoked.ID, before, month)
	h.idle = userSeen(t, s.live, date(2028, 6, 1))
	family(t, s.live, h.idle.ID, date(2028, 6, 1), time.Hour)
	h.againKey = s.live.GoogleKey()
	h.again = signIn(t, s.live, before, h.againKey)
	family(t, s.live, h.again.ID, before, month)
	h.failing = userSeen(t, s.live, before)
	family(t, s.live, h.failing.ID, before, month)

	// The restore point.
	load(t, s.copy, dump(t, s.live))

	after := point.Add(time.Hour)
	must(t, storeAt(s.live.App, after).RevokeFamily(t.Context(), h.revoked.ID, revoked))
	// idle had not yet gone 24 months at the restore point; it goes by the sweep's condition here.
	deleted, err := storeAt(s.live.App, after).DeleteInactive(t.Context(), h.idle.ID, date(2028, 6, 2), after, 50)
	must(t, err)
	if !deleted {
		t.Fatal("the idle account stays")
	}
	for _, id := range []string{h.leaver.ID, h.again.ID, h.failing.ID} {
		must(t, storeAt(s.live.App, after).DeleteUser(t.Context(), id))
	}
	h.againNew = signIn(t, s.live, after.Add(time.Minute), h.againKey)
	h.lateGone = userSeen(t, s.live, after)
	must(t, storeAt(s.live.App, after.Add(time.Minute)).DeleteUser(t.Context(), h.lateGone.ID))
	h.lateStays = userSeen(t, s.live, after)
	family(t, s.live, h.lateStays.ID, after, month)
	s.copy.Marker(h.ids()...)
	return s, h
}

// records reads deletion_records, expired or not.
func records(t *testing.T, e *pgtest.Env) map[string]pgstore.DeletionRecord {
	t.Helper()
	out := map[string]pgstore.DeletionRecord{}
	for _, r := range owner(t, e, `SELECT CAST(user_id AS text), CAST(extract(epoch FROM deleted_at) AS bigint),
		CAST(extract(epoch FROM expires_at) AS bigint) FROM trainer.deletion_records`, nil) {
		id, _ := r.Text(0)
		deleted, _ := r.Int(1)
		expires, _ := r.Int(2)
		out[id] = pgstore.DeletionRecord{UserID: id, DeletedAt: time.Unix(deleted, 0).UTC(), ExpiresAt: time.Unix(expires, 0).UTC()}
	}
	return out
}

// noRecordForAnAccount is the rule that must hold whatever happened.
func noRecordForAnAccount(t *testing.T, e *pgtest.Env) {
	t.Helper()
	if n := count(t, e, "trainer.deletion_records AS d JOIN trainer.users AS u ON u.id = d.user_id", nil); n != 0 {
		t.Errorf("%d records are of accounts that carry on", n)
	}
}

func TestRestore(t *testing.T) {
	parallel(t)
	s, h := restoreScene(t)
	liveBefore, copyBefore := dump(t, s.live), dump(t, s.copy)
	families := count(t, s.copy, "trainer.families", nil)

	dry, err := s.run(t.Context(), small, dryRun)
	must(t, err)
	want := RedeleteReport{Records: 5, Present: 4, FamiliesFound: families, WebSessionsFound: 2, RecordsMissing: 1}
	if dry != want || families != 9 {
		t.Fatalf("dry run: %+v, %d families", dry, families)
	}
	unchanged(t, "dry run, copy", copyBefore, dump(t, s.copy))
	onlyReads(t, s.copySpy)

	done, err := s.run(t.Context(), small, apply)
	must(t, err)
	want.Deleted, want.FamiliesDeleted, want.RecordsCopied = dry.Present, dry.FamiliesFound, dry.RecordsMissing
	want.Wrote, want.WebSessionsDeleted = true, dry.WebSessionsFound
	if done != want {
		t.Fatalf("delete run: %+v, want %+v", done, want)
	}
	// 9 families by 2 end with a short batch; 5 records by 2 is three pages.
	if n, pages := len(s.copySpy.calls("deleteFamilies")), len(s.copySpy.calls("import")); n != 5 || pages != 3 {
		t.Errorf("%d family batches, %d imports", n, pages)
	}

	unchanged(t, "live", liveBefore, dump(t, s.live))
	onlyReads(t, s.liveSpy)
	if count(t, s.copy, "trainer.families", nil)+count(t, s.copy, "trainer.web_sessions", nil) != 0 {
		t.Error("a session is still in the copy")
	}
	noRecordForAnAccount(t, s.copy)
	for _, id := range h.deletedInCopy() {
		nothingLeft(t, s.copy, id)
	}
	// Accounts made on the live side since are not moved; the others carry on.
	for id, want := range map[string]bool{h.stay.ID: true, h.expired.ID: true, h.revoked.ID: true,
		h.againNew.ID: false, h.lateStays.ID: false, h.lateGone.ID: false} {
		if exists(t, s.copy, id) != want {
			t.Errorf("an account: present = %v", !want)
		}
	}
	if count(t, s.copy, "trainer.users", nil) != 3 || count(t, s.copy, "trainer.results", nil) != 1 ||
		count(t, s.copy, "trainer.progress_days", nil) != 1 || count(t, s.copy, "trainer.progress_programmes", nil) != 1 {
		t.Error("the copy's other rows changed")
	}
	// The live side's deletions answer "gone" on the copy, and nobody else does.
	deleted := map[string]bool{}
	for _, id := range h.deletedLive() {
		deleted[id] = true
	}
	for _, id := range h.ids() {
		got, err := storeAt(s.copy.App, now).IsDeleted(t.Context(), id)
		must(t, err)
		if got != deleted[id] {
			t.Errorf("IsDeleted = %v", got)
		}
	}
	liveRecords, copyRecords := records(t, s.live), records(t, s.copy)
	if len(liveRecords) != 5 || len(copyRecords) != 5 {
		t.Fatal(len(liveRecords), len(copyRecords))
	}
	// Copied in: the live side's dates. Deleted here: the copy's own fresh record, which lasts longer.
	if got := copyRecords[h.lateGone.ID]; got != liveRecords[h.lateGone.ID] {
		t.Error("the copied record's dates differ")
	}
	for _, id := range h.deletedInCopy() {
		fresh := pgstore.DeletionRecord{UserID: id, DeletedAt: now, ExpiresAt: now.Add(pgstore.DeletionKeep)}
		if copyRecords[id] != fresh || !copyRecords[id].ExpiresAt.After(liveRecords[id].ExpiresAt) {
			t.Errorf("record: %+v", copyRecords[id])
		}
	}

	// Again, with no flag: it still passes, finds nothing and changes nothing.
	end := dump(t, s.copy)
	for _, o := range []RedeleteOptions{apply, dryRun} {
		again, err := s.run(t.Context(), small, o)
		must(t, err)
		if again != (RedeleteReport{Records: 5, Wrote: o.Apply}) {
			t.Errorf("repeat: %+v", again)
		}
	}
	unchanged(t, "repeat", end, dump(t, s.copy))
}

// Each page's accounts are deleted before its records are imported. The import skips an account that is
// still there, so only the order of the statements shows this.
func TestRestoreDeletesBeforeItImports(t *testing.T) {
	parallel(t)
	s, h := restoreScene(t)
	_, err := s.run(t.Context(), small, apply)
	must(t, err)
	imported := map[string]bool{}
	deleted := 0
	for _, c := range s.copySpy.sent {
		switch c.kind {
		case "import":
			for _, id := range h.deletedLive() {
				if strings.Contains(c.args["records"].(string), id) {
					imported[id] = true
				}
			}
		case "deleteUser":
			deleted++
			if imported[c.args["user"].(string)] {
				t.Error("a record was imported before its account was deleted")
			}
		}
	}
	if deleted != 4 || len(imported) != 5 {
		t.Error(deleted, "deletions and", len(imported), "records imported")
	}
}

// The package function, with the default sizes.
func TestRedeleteDefaults(t *testing.T) {
	parallel(t)
	s, _ := restoreScene(t)
	// The package function reads our real clock.
	s.liveSpy.clock, s.copySpy.clock = time.Now(), time.Now()
	r, err := Redelete(t.Context(), side(s.liveSpy, now), side(s.copySpy, now), apply)
	must(t, err)
	if r.Deleted != 4 || r.FamiliesDeleted != 9 || r.RecordsCopied != 1 {
		t.Errorf("%+v", r)
	}
	if got := s.liveSpy.calls("list")[0].args["limit"]; got != int64(100) {
		t.Error("page", got)
	}
	if got := s.copySpy.calls("deleteFamilies")[0].args["limit"]; got != int64(500) {
		t.Error("families batch", got)
	}
}

// The copy goes live, is used, and is itself restored.
func TestSecondRestore(t *testing.T) {
	parallel(t)
	for _, when := range []string{"before the run", "after the run"} {
		t.Run(when, func(t *testing.T) {
			s, h := restoreScene(t)
			third := pgtest.New(t)
			// The second copy's point is in the first copy's past: either side of the first run.
			var second snapshot
			if when == "before the run" {
				second = dump(t, s.copy)
			}
			_, err := s.run(t.Context(), small, apply)
			must(t, err)
			if second == nil {
				second = dump(t, s.copy)
			}
			load(t, third, second)
			// The first copy is now live: one more account leaves.
			must(t, storeAt(s.copy.App, now.Add(time.Hour)).DeleteUser(t.Context(), h.stay.ID))

			at := now.Add(30 * time.Minute)
			o := RedeleteOptions{RestoredTo: at, Apply: true, NoActivitySince: true, CopyIsQuiet: true}
			later := now.Add(2 * time.Hour)
			r, err := small.Redelete(t.Context(), side(&spy{DB: s.copy.App, clock: now}, later), side(&spy{DB: third.App, clock: now}, later), o)
			must(t, err)
			if r.Records != 6 {
				t.Errorf("%+v", r)
			}
			for _, id := range append(h.deletedLive(), h.stay.ID) {
				if exists(t, third, id) {
					t.Error("a deleted account is back")
				}
				got, err := storeAt(third.App, now.Add(2*time.Hour)).IsDeleted(t.Context(), id)
				must(t, err)
				if !got {
					t.Error("not answered as gone")
				}
			}
			if count(t, third, "trainer.users", nil) != 2 || count(t, third, "trainer.families", nil) != 0 {
				t.Error("left over")
			}
			noRecordForAnAccount(t, third)
		})
	}
}

// Whichever activity shows a database is in use, swapped or busy sides are refused before any write.
func TestRefusesACopyInUse(t *testing.T) {
	parallel(t)
	later := point.Add(time.Hour)
	for name, use := range map[string]func(t *testing.T, e *pgtest.Env, u pgstore.User){
		"a new account": func(t *testing.T, e *pgtest.Env, u pgstore.User) {
			owner(t, e, `UPDATE trainer.users SET created_at = to_timestamp(CAST(:at AS bigint))`, db.Args{"at": later.Unix()})
		},
		"an account seen on a later day": func(t *testing.T, e *pgtest.Env, u pgstore.User) {
			must(t, storeAt(e.App, point.Add(24*time.Hour)).TouchLastSeen(t.Context(), u))
		},
		"a new session": func(t *testing.T, e *pgtest.Env, u pgstore.User) { family(t, e, u.ID, later, time.Hour) },
		"a new website session": func(t *testing.T, e *pgtest.Env, u pgstore.User) {
			// Dated the day before, so that only the session itself is late.
			hash := webSession(t, e, u.ID, point.Add(-48*time.Hour))
			owner(t, e, `UPDATE trainer.web_sessions SET created_at = to_timestamp(CAST(:at AS bigint)),
				last_used_at = to_timestamp(CAST(:at AS bigint)) WHERE hash = CAST(:h AS text)`,
				db.Args{"at": later.Unix(), "h": hex.EncodeToString(hash[:])})
		},
		"a new result": func(t *testing.T, e *pgtest.Env, u pgstore.User) { result(t, e, u.ID, later, "new") },
	} {
		t.Run(name, func(t *testing.T) {
			s := newSides(t)
			before := point.Add(-48 * time.Hour)
			u := userSeen(t, s.live, before)
			everything(t, s.live, u.ID, before)
			gone := userSeen(t, s.live, before)
			load(t, s.copy, dump(t, s.live))
			must(t, storeAt(s.live.App, later).DeleteUser(t.Context(), gone.ID))
			use(t, s.copy, u)
			liveBefore, copyBefore := dump(t, s.live), dump(t, s.copy)
			for _, o := range []RedeleteOptions{dryRun, apply, forced} {
				r, err := s.run(t.Context(), small, o)
				if !errors.Is(err, ErrCopyInUse) || err.Error() != "deletion: copy: NewerThanRestore" || r != (RedeleteReport{}) {
					t.Errorf("%+v: %+v, %v", o, r, err)
				}
			}
			unchanged(t, "live", liveBefore, dump(t, s.live))
			unchanged(t, "copy", copyBefore, dump(t, s.copy))
			onlyReads(t, s.copySpy)
			if k := s.copySpy.kinds(); len(k) != 2 || k["newest"] != 3 || k["now"] != 3 || len(s.liveSpy.kinds()) != 1 {
				t.Error("more than the first look:", k, s.liveSpy.kinds())
			}
		})
	}
}

// Swapping the arguments after real use: the live side, in the copy's place, is newer.
func TestRefusesSwappedSides(t *testing.T) {
	parallel(t)
	s, _ := restoreScene(t)
	liveBefore, copyBefore := dump(t, s.live), dump(t, s.copy)
	for _, o := range []RedeleteOptions{dryRun, apply, forced} {
		_, err := small.Redelete(t.Context(), side(s.copySpy, now), side(s.liveSpy, now), o)
		if !errors.Is(err, ErrCopyInUse) {
			t.Error(err)
		}
	}
	unchanged(t, "live", liveBefore, dump(t, s.live))
	unchanged(t, "copy", copyBefore, dump(t, s.copy))
	onlyReads(t, s.liveSpy)
}

func TestRestoreTolerance(t *testing.T) {
	parallel(t)
	midnight := date(2030, 6, 10)
	for name, c := range map[string]struct {
		use  func(t *testing.T, e *pgtest.Env, restoredTo time.Time)
		at   time.Time // restore point at which the activity is exactly 5 minutes later
		late time.Duration
	}{
		"created": {func(t *testing.T, e *pgtest.Env, at time.Time) { userSeen(t, e, at) }, midnight.Add(15 * time.Hour), 0},
		"seen": {func(t *testing.T, e *pgtest.Env, at time.Time) {
			userSeen(t, e, midnight.Add(-48*time.Hour))
			owner(t, e, `UPDATE trainer.users SET last_seen_on = DATE '2030-06-10'`, nil)
		}, midnight.Add(-5 * time.Minute), 0},
	} {
		t.Run(name, func(t *testing.T) {
			s := newSides(t)
			c.use(t, s.copy, c.at.Add(5*time.Minute))
			for late, refuse := range map[time.Duration]bool{0: false, time.Second: true} {
				o := RedeleteOptions{RestoredTo: c.at.Add(-late)}
				_, err := s.run(t.Context(), small, o)
				if errors.Is(err, ErrCopyInUse) != refuse || !refuse && err != nil {
					t.Errorf("5 minutes and %v later: %v", late, err)
				}
			}
		})
	}
}

func TestNewestActivity(t *testing.T) {
	parallel(t)
	e := pgtest.New(t)
	if at, found := newest(t, e); found || !at.IsZero() {
		t.Error("empty:", at, found)
	}
	// Records, used nonces and rate counts say nothing: a restore run itself writes records.
	_, err := NewExtra(e.App).ImportDeletionRecords(t.Context(), []pgstore.DeletionRecord{
		{UserID: newID(), DeletedAt: now, ExpiresAt: now.Add(time.Hour)}})
	must(t, err)
	must(t, storeAt(e.App, now).ConsumeNonce(t.Context(), pgstore.NonceHash{1}, now.Add(time.Minute)))
	if _, found := newest(t, e); found {
		t.Error("a record or a nonce counts as activity")
	}
	u := userSeen(t, e, date(2030, 1, 1).Add(time.Hour))
	for i, step := range []func() time.Time{
		func() time.Time { return date(2030, 1, 1).Add(time.Hour) },
		func() time.Time {
			family(t, e, u.ID, date(2030, 2, 1).Add(time.Hour), time.Hour)
			return date(2030, 2, 1).Add(time.Hour)
		},
		func() time.Time {
			webSession(t, e, u.ID, date(2030, 2, 15).Add(time.Hour))
			return date(2030, 2, 15).Add(time.Hour)
		},
		func() time.Time {
			_, err := storeAt(e.App, now).PutNew(t.Context(), u.ID, date(2030, 3, 1).Add(time.Hour),
				[]pgstore.Result{{ResultID: "r", SessionID: "s", ProgrammeID: "p", Activity: "training"}})
			must(t, err)
			return date(2030, 3, 1).Add(time.Hour)
		},
		func() time.Time {
			must(t, storeAt(e.App, date(2030, 4, 1).Add(time.Hour)).TouchLastSeen(t.Context(), u))
			return date(2030, 4, 1)
		},
	} {
		want := step()
		if at, found := newest(t, e); !found || !at.Equal(want) {
			t.Errorf("step %d: %v %v, want %v", i, at, found, want)
		}
	}
}

func TestIndistinctSides(t *testing.T) {
	parallel(t)
	for _, liveUsed := range []bool{true, false} {
		s := newSides(t)
		// With nothing at all on the live side, or nothing since the restore point.
		if liveUsed {
			u := userSeen(t, s.live, point.Add(-48*time.Hour))
			load(t, s.copy, dump(t, s.live))
			must(t, storeAt(s.live.App, now).DeleteUser(t.Context(), u.ID))
		} else {
			userSeen(t, s.copy, point.Add(-48*time.Hour))
		}
		copyBefore := dump(t, s.copy)
		// A copy with nothing recent is refused for that first; this test is about the other refusal.
		o := apply
		o.CopyIsQuiet = true
		r, err := s.run(t.Context(), small, o)
		if !errors.Is(err, ErrIndistinct) || err.Error() != "deletion: live: NoActivitySince" || !r.Indistinct || r.Wrote {
			t.Errorf("%+v, %v", r, err)
		}
		unchanged(t, "refused", copyBefore, dump(t, s.copy))
		onlyReads(t, s.copySpy)
		r, err = s.run(t.Context(), small, dryRun)
		must(t, err)
		if !r.Indistinct {
			t.Error("the dry run does not say")
		}
		unchanged(t, "dry run", copyBefore, dump(t, s.copy))
		r, err = s.run(t.Context(), small, forced)
		must(t, err)
		if !r.Indistinct || liveUsed && r.Deleted != 1 {
			t.Errorf("%+v", r)
		}
	}
}
