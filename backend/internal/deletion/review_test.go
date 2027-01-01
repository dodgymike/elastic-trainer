package deletion

import (
	"context"
	"errors"
	"strings"
	"testing"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/pgtest"
)

// sessions makes n token families of one account in the copy.
func sessions(t *testing.T, s *sides, n int) {
	t.Helper()
	u := userSeen(t, s.copy, point.Add(-time.Hour))
	for range n {
		family(t, s.copy, u.ID, point.Add(-time.Hour), time.Hour)
	}
}

// An identical statement is still running when ours arrives (a lost reply and a retry, or two runs): ours
// waits for it and deletes nothing, which must not pass for the end.
func TestRestoreFamiliesBehindAnotherDelete(t *testing.T) {
	parallel(t)
	s := newSides(t)
	sessions(t, s, 5)
	d := small
	d.Wait = (&waits{}).wait
	var r RedeleteReport
	blocked, err := behind(t, s.copy,
		func(tx db.DB) error { _, err := NewExtra(tx).DeleteFamilies(t.Context(), 2); return err },
		func(ctx context.Context) (err error) { r, err = s.run(ctx, d, forced); return err })
	if !blocked || err != nil || r.FamiliesDeleted != 3 {
		t.Errorf("blocked %v, %+v, %v", blocked, r, err)
	}
	if n := count(t, s.copy, "trainer.families", nil); n != 0 {
		t.Errorf("%d families left", n)
	}
}

// elsewhere deletes one family a call but reports none, as if another statement had deleted it.
type elsewhere struct{ database }

func (e elsewhere) DeleteFamilies(ctx context.Context, _ int) (int64, error) {
	_, err := e.database.DeleteFamilies(ctx, 1)
	return 0, err
}

// Fewer families left is progress, whoever deleted them: it does not count towards giving up.
func TestRestoreFamiliesDeletedByAnother(t *testing.T) {
	parallel(t)
	s := newSides(t)
	sessions(t, s, 6)
	w := &waits{}
	d := small
	d.Wait = w.wait
	r, err := d.Redelete(t.Context(), side(s.liveSpy, now), elsewhere{side(s.copySpy, now)}, forced)
	if err != nil || r.FamiliesDeleted != 0 || len(w.got) != 0 || count(t, s.copy, "trainer.families", nil) != 0 {
		t.Errorf("%+v, waited %q, %v", r, w.seconds(), err)
	}
}

// stubborn answers every family delete with nothing deleted, without sending it.
type stubborn struct{ database }

func (stubborn) DeleteFamilies(context.Context, int) (int64, error) { return 0, nil }

func TestRestoreFamiliesThatStay(t *testing.T) {
	parallel(t)
	s := newSides(t)
	sessions(t, s, 3)
	w := &waits{}
	d := small
	d.Wait = w.wait
	r, err := d.Redelete(t.Context(), side(s.liveSpy, now), stubborn{side(s.copySpy, now)}, forced)
	if !errors.Is(err, ErrFamiliesLeft) || err.Error() != "deletion: families: FamiliesLeft" || !r.Wrote {
		t.Errorf("%+v, %v", r, err)
	}
	if w.seconds() != "1 2 5" {
		t.Error("waited", w.seconds())
	}
}

// hung answers a family delete only when its time is up.
type hung struct{ database }

func (hung) DeleteFamilies(ctx context.Context, _ int) (int64, error) {
	<-ctx.Done()
	return 0, ctx.Err()
}

func TestRestoreFamiliesOutOfTime(t *testing.T) {
	parallel(t)
	s := newSides(t)
	sessions(t, s, 1)
	d := small
	d.FamiliesTime = 50 * time.Millisecond // far less than one call's own time
	start := time.Now()
	r, err := d.Redelete(t.Context(), side(s.liveSpy, now), hung{side(s.copySpy, now)}, forced)
	if !errors.Is(err, ErrOutOfTime) || err.Error() != "deletion: families: OutOfTime" || !r.Wrote {
		t.Errorf("%+v, %v", r, err)
	}
	if time.Since(start) > time.Minute {
		t.Error("the families' time did not end the call")
	}
}

// onceOnly deletes one family, and then nothing. It gives up in the end, so that a loop that never stops fails.
type onceOnly struct {
	database
	calls *int
}

func (o onceOnly) DeleteFamilies(ctx context.Context, _ int) (int64, error) {
	switch *o.calls++; {
	case *o.calls == 1:
		return o.database.DeleteFamilies(ctx, 1)
	case *o.calls > 20:
		return 0, errors.New("called too often")
	}
	return 0, nil
}

// Progress is measured from the last count, not the first.
func TestRestoreFamiliesThatStopGoing(t *testing.T) {
	parallel(t)
	s := newSides(t)
	sessions(t, s, 3)
	w := &waits{}
	d := small
	d.Wait = w.wait
	calls := 0
	r, err := d.Redelete(t.Context(), side(s.liveSpy, now), onceOnly{side(s.copySpy, now), &calls}, forced)
	if !errors.Is(err, ErrFamiliesLeft) || r.FamiliesDeleted != 1 || w.seconds() != "1 2 5" || calls != 5 {
		t.Errorf("%+v, waited %q, %d calls, %v", r, w.seconds(), calls, err)
	}
}

// A session made after the families went is seen by the last count.
func TestRestoreCountsFamiliesAtTheEnd(t *testing.T) {
	parallel(t)
	s := newSides(t)
	sessions(t, s, 1)
	u := userSeen(t, s.copy, point.Add(-time.Hour))
	s.liveSpy.before = func(_ context.Context, c sent) error {
		if c.kind == "list" {
			family(t, s.copy, u.ID, point.Add(-time.Hour), time.Hour)
		}
		return nil
	}
	_, err := s.run(t.Context(), small, forced)
	if !errors.Is(err, ErrFamiliesLeft) {
		t.Error(err)
	}
	// A count that cannot be read is an error too.
	// The second count follows the short batch; the third is the last.
	s.liveSpy.before = nil
	for _, failing := range []int{2, 3} {
		sessions(t, s, 1)
		calls := 0
		s.copySpy.before = func(_ context.Context, c sent) error {
			if c.kind == "countFamilies" {
				if calls++; calls == failing {
					return permanent()
				}
			}
			return nil
		}
		_, err = s.run(t.Context(), small, forced)
		if err == nil || err.Error() != "deletion: families: 42501 (request req-1)" || calls != failing {
			t.Error(failing, calls, err)
		}
	}
}

// A copy whose newest activity is long before the restore point is warned of, and written only when told.
func TestRestoreQuietCopy(t *testing.T) {
	parallel(t)
	seen := date(2030, 6, 10) // made at midnight: its last-seen day ends 24 hours later
	for name, c := range map[string]struct {
		empty bool
		at    time.Time
		quiet bool
		hours int64
	}{
		"24 hours":       {false, seen.Add(48 * time.Hour), false, 0},
		"a second more":  {false, seen.Add(48*time.Hour + time.Second), true, 24},
		"almost 5 days":  {false, seen.Add(120*time.Hour - time.Second), true, 95},
		"nothing at all": {true, point, true, 0},
	} {
		t.Run(name, func(t *testing.T) {
			s := newSides(t)
			if !c.empty {
				userSeen(t, s.copy, seen)
			}
			userSeen(t, s.live, c.at.Add(time.Hour)) // so that the two sides can be told apart
			before := dump(t, s.copy)
			o := RedeleteOptions{RestoredTo: c.at}
			r, err := s.run(t.Context(), small, o)
			must(t, err)
			if r.CopyQuiet != c.quiet || r.CopyEmpty != c.empty || r.CopyGapHours != c.hours {
				t.Errorf("%+v", r)
			}
			o.Apply, o.NoActivitySince = true, true // the other flag does not stand in
			r, err = s.run(t.Context(), small, o)
			if c.quiet {
				if !errors.Is(err, ErrCopyQuiet) || err.Error() != "deletion: copy: CopyIsQuiet" || r.Wrote ||
					r.CopyEmpty != c.empty || r.CopyGapHours != c.hours {
					t.Errorf("%+v, %v", r, err)
				}
				unchanged(t, "refused", before, dump(t, s.copy))
				o.CopyIsQuiet = true
				r, err = s.run(t.Context(), small, o)
			}
			if err != nil || !r.Wrote {
				t.Errorf("%+v, %v", r, err)
			}
		})
	}
}

// The quiet check is skipped only if every record the copy has from after the restore point is on the live
// side too, however many pages that takes.
func TestRestoreQuietCopyRecords(t *testing.T) {
	parallel(t)
	s := newSides(t)
	userSeen(t, s.copy, point.Add(-96*time.Hour))
	userSeen(t, s.live, point.Add(time.Hour))
	add := func(e *pgtest.Env, deleted time.Time, id string) {
		_, err := NewExtra(e.App).ImportDeletionRecords(t.Context(), []pgstore.DeletionRecord{
			{UserID: id, DeletedAt: deleted, ExpiresAt: now.Add(time.Hour)}})
		must(t, err)
	}
	check := func(what string, skipped bool) {
		t.Helper()
		before := dump(t, s.copy)
		r, err := s.run(t.Context(), small, dryRun)
		must(t, err)
		if r.QuietSkipped != skipped || r.CopyQuiet == skipped || r.CopyGapHours == 0 {
			t.Errorf("%s: %+v", what, r)
		}
		r, err = s.run(t.Context(), small, apply)
		if skipped {
			if err != nil || !r.QuietSkipped {
				t.Errorf("%s: %+v, %v", what, r, err)
			}
			return
		}
		if !errors.Is(err, ErrCopyQuiet) || r.Wrote {
			t.Errorf("%s: %+v, %v", what, r, err)
		}
		unchanged(t, what, before, dump(t, s.copy))
	}
	// Neither an older record nor one dated at the restore point counts, though the live side has them.
	for _, at := range []time.Time{point.Add(-time.Hour), point} {
		id := newID()
		add(s.copy, at, id)
		add(s.live, at, id)
	}
	check("no later record", false)
	for range 5 {
		id := newID()
		add(s.copy, point.Add(time.Second), id)
		add(s.live, point.Add(time.Hour), id)
	}
	check("all on the live side", true)
	// The last in the order of ids: only the last page shows it.
	only := strings.Repeat("f", 32)
	add(s.copy, point.Add(time.Second), only)
	check("one only on the copy", false)
	add(s.live, point.Add(time.Hour), only)
	check("that one on the live side too", true)
}

// Both databases' clocks are compared with ours before anything else is done.
func TestRestoreClockSkew(t *testing.T) {
	parallel(t)
	s, _ := restoreScene(t)
	before := dump(t, s.copy)
	for part, p := range map[string]*spy{"copy": s.copySpy, "live": s.liveSpy} {
		for _, off := range []time.Duration{time.Hour + time.Second, -time.Hour - time.Second} {
			p.clock = now.Add(off)
			for _, o := range []RedeleteOptions{dryRun, apply} {
				r, err := s.run(t.Context(), small, o)
				if !errors.Is(err, ErrClockSkew) || err.Error() != "deletion: "+part+": ClockSkew" || r != (RedeleteReport{}) {
					t.Errorf("%s %v: %+v, %v", part, off, r, err)
				}
			}
		}
		for _, off := range []time.Duration{time.Hour, -time.Hour} {
			p.clock = now.Add(off)
			if _, err := s.run(t.Context(), small, dryRun); err != nil {
				t.Errorf("%s %v: %v", part, off, err)
			}
		}
		p.clock = now
	}
	unchanged(t, "skew", before, dump(t, s.copy))
}

// The clock really is read from the databases.
func TestRestoreReadsTheDatabaseClock(t *testing.T) {
	parallel(t)
	s := newSides(t)
	live, copied := side(s.live.App, now), side(s.copy.App, now)
	if _, err := (Redeleter{}).Redelete(t.Context(), live, copied, dryRun); err != nil {
		t.Error(err)
	}
	for _, off := range []time.Duration{2 * time.Hour, -2 * time.Hour} {
		d := Redeleter{Now: func() time.Time { return time.Now().Add(off) }}
		if _, err := d.Redelete(t.Context(), live, copied, dryRun); !errors.Is(err, ErrClockSkew) {
			t.Errorf("%v: %v", off, err)
		}
	}
}

// Website sessions go in batches as families do, ended ones too.
func TestRestoreWebSessionBatches(t *testing.T) {
	parallel(t)
	s := newSides(t)
	u := userSeen(t, s.copy, point.Add(-72*time.Hour))
	for i := range 5 {
		webSession(t, s.copy, u.ID, point.Add(-time.Duration(i+1)*13*time.Hour))
	}
	r, err := s.run(t.Context(), small, forced)
	must(t, err)
	if r.WebSessionsFound != 5 || r.WebSessionsDeleted != 5 || len(s.copySpy.calls("deleteWebSessions")) != 3 ||
		count(t, s.copy, "trainer.web_sessions", nil) != 0 {
		t.Errorf("%+v, %v", r, s.copySpy.kinds())
	}
}

// stubbornWeb is stubborn for website sessions.
type stubbornWeb struct{ database }

func (stubbornWeb) DeleteWebSessions(context.Context, int) (int64, error) { return 0, nil }

func TestRestoreWebSessionsThatStay(t *testing.T) {
	parallel(t)
	s := newSides(t)
	u := userSeen(t, s.copy, point.Add(-time.Hour))
	webSession(t, s.copy, u.ID, point.Add(-time.Hour))
	w := &waits{}
	d := small
	d.Wait = w.wait
	_, err := d.Redelete(t.Context(), side(s.liveSpy, now), stubbornWeb{side(s.copySpy, now)}, forced)
	if !errors.Is(err, ErrWebSessionsLeft) || err.Error() != "deletion: web sessions: WebSessionsLeft" || w.seconds() != "1 2 5" {
		t.Errorf("waited %q, %v", w.seconds(), err)
	}
	// One made while the run was under way is seen at its end.
	s.liveSpy.before = func(_ context.Context, c sent) error {
		if c.kind == "list" {
			webSession(t, s.copy, u.ID, point.Add(-time.Hour))
		}
		return nil
	}
	if _, err := s.run(t.Context(), small, forced); !errors.Is(err, ErrWebSessionsLeft) {
		t.Error(err)
	}
}
