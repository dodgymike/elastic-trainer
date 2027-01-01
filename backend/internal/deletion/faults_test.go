package deletion

import (
	"context"
	"errors"
	"strings"
	"testing"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
)

// cleanRestore runs the scene once with no failures, then puts the copy back.
func cleanRestore(t *testing.T, s *sides) (start, end snapshot, r RedeleteReport) {
	t.Helper()
	start = dump(t, s.copy)
	r, err := s.run(t.Context(), small, apply)
	must(t, err)
	end = dump(t, s.copy)
	load(t, s.copy, start)
	s.liveSpy.sent, s.copySpy.sent = nil, nil
	return start, end, r
}

// converges repeats the run without faults and compares the result with a clean run's.
func converges(t *testing.T, what string, s *sides, end snapshot) {
	t.Helper()
	s.liveSpy.before, s.liveSpy.after, s.copySpy.before, s.copySpy.after = nil, nil, nil, nil
	noRecordForAnAccount(t, s.copy)
	if _, err := s.run(t.Context(), small, apply); err != nil {
		t.Errorf("%s, repeat: %v", what, err)
	}
	unchanged(t, what, end, dump(t, s.copy))
}

// The process dies at each database call in turn: before it is sent, or after it was applied.
func TestRestoreInterruptedAtEveryCall(t *testing.T) {
	parallel(t)
	s, h := restoreScene(t)
	liveBefore := dump(t, s.live)
	start, end, _ := cleanRestore(t, s)
	_, err := s.run(t.Context(), small, apply)
	must(t, err)
	total := len(s.liveSpy.sent) + len(s.copySpy.sent)
	if total < 25 {
		t.Fatal("only", total, "calls")
	}
	for k := 1; k <= total; k++ {
		for _, lostReply := range []bool{false, true} {
			load(t, s.copy, start)
			ctx, cancel := context.WithCancel(t.Context())
			calls, dead := 0, false
			die := func() error {
				dead = true
				cancel()
				return db.NewError("ConnectionFailed", "", true, nil)
			}
			before := func(context.Context, sent) error {
				calls++
				if dead || calls == k && !lostReply {
					return die()
				}
				return nil
			}
			after := func(context.Context, sent) error {
				if calls == k && lostReply {
					return die()
				}
				return nil
			}
			s.liveSpy.before, s.liveSpy.after, s.copySpy.before, s.copySpy.after = before, after, before, after
			_, err := s.run(ctx, small, apply)
			cancel()
			what := "call " + time.Duration(k).String() + map[bool]string{true: " reply lost", false: " not sent"}[lostReply]
			if !dead || err == nil {
				t.Errorf("%s: %v", what, err)
				continue
			}
			noIDs(t, err.Error(), h.ids()...)
			converges(t, what, s, end)
		}
	}
	unchanged(t, "live", liveBefore, dump(t, s.live))
}

func TestRestoreFailureOfEachCall(t *testing.T) {
	parallel(t)
	const tail = ": 42501 (request req-1)"
	for _, c := range []struct {
		statement string
		onLive    bool
		part      string
		want      RedeleteReport
	}{
		{"newest", false, "copy", RedeleteReport{}},
		{"newest", true, "live", RedeleteReport{}},
		{"countFamilies", false, "families", RedeleteReport{Wrote: true, WebSessionsFound: 2, WebSessionsDeleted: 2, Records: 5, Present: 4, Deleted: 4, FamiliesDeleted: 9,
			RecordsMissing: 1, RecordsCopied: 1}},
		{"deleteFamilies", false, "families", RedeleteReport{Wrote: true, WebSessionsFound: 2, WebSessionsDeleted: 2, Records: 5, Present: 4, Deleted: 4, FamiliesFound: 9,
			RecordsMissing: 1, RecordsCopied: 1}},
		{"list", true, "live", RedeleteReport{Wrote: true, WebSessionsFound: 2, WebSessionsDeleted: 2, FamiliesFound: 9, FamiliesDeleted: 9}},
		{"getUser", false, "copy", RedeleteReport{Wrote: true, WebSessionsFound: 2, WebSessionsDeleted: 2, Records: 5, Failed: 5, FamiliesFound: 9, FamiliesDeleted: 9,
			RecordsMissing: 1, RecordsCopied: 1}},
		{"deleteUser", false, "copy", RedeleteReport{Wrote: true, WebSessionsFound: 2, WebSessionsDeleted: 2, Records: 5, Present: 4, Failed: 4, FamiliesFound: 9, FamiliesDeleted: 9,
			RecordsMissing: 1, RecordsCopied: 1}},
		{"countMissing", false, "records", RedeleteReport{Wrote: true, WebSessionsFound: 2, WebSessionsDeleted: 2, Records: 5, Present: 4, Deleted: 4, FamiliesFound: 9,
			FamiliesDeleted: 9, RecordsCopied: 1}},
		{"import", false, "records", RedeleteReport{Wrote: true, WebSessionsFound: 2, WebSessionsDeleted: 2, Records: 5, Present: 4, Deleted: 4, FamiliesFound: 9,
			FamiliesDeleted: 9, RecordsMissing: 1}},
		{"countWebSessions", false, "web sessions", RedeleteReport{Wrote: true, WebSessionsDeleted: 2, Records: 5, Present: 4,
			Deleted: 4, FamiliesFound: 9, FamiliesDeleted: 9, RecordsMissing: 1, RecordsCopied: 1}},
		{"deleteWebSessions", false, "web sessions", RedeleteReport{Wrote: true, WebSessionsFound: 2, Records: 5, Present: 4,
			Deleted: 4, FamiliesFound: 9, FamiliesDeleted: 9, RecordsMissing: 1, RecordsCopied: 1}},
	} {
		what := c.statement + " " + c.part
		s, h := restoreScene(t)
		start, end, _ := cleanRestore(t, s)
		p := s.copySpy
		if c.onLive {
			p = s.liveSpy
		}
		p.before = on(c.statement, permanent())
		r, err := s.run(t.Context(), small, apply)
		if err == nil || err.Error() != "deletion: "+c.part+tail || errors.Is(err, ErrOutOfTime) {
			t.Errorf("%s: %v", what, err)
		}
		if r != c.want {
			t.Errorf("%s: %+v", what, r)
		}
		if c.part == "copy" && c.statement == "newest" || c.part == "live" && c.statement == "newest" {
			unchanged(t, what, start, dump(t, s.copy))
		}
		for _, id := range h.deletedInCopy() {
			if !exists(t, s.copy, id) && count(t, s.copy, "trainer.deletion_records WHERE user_id = CAST(:u AS text)",
				db.Args{"u": id}) != 1 {
				t.Errorf("%s: an account went without a record", what)
			}
		}
		converges(t, what, s, end)
	}
}

func TestRestoreOneFailedAccountDoesNotStopTheRest(t *testing.T) {
	parallel(t)
	s, h := restoreScene(t)
	_, end, _ := cleanRestore(t, s)
	s.copySpy.before = func(_ context.Context, c sent) error {
		if c.kind == "deleteUser" && c.args["user"] == h.failing.ID {
			return permanent()
		}
		return nil
	}
	r, err := s.run(t.Context(), small, apply)
	want := RedeleteReport{Wrote: true, WebSessionsFound: 2, WebSessionsDeleted: 2, Records: 5, Present: 4, Deleted: 3, Failed: 1, FamiliesFound: 9, FamiliesDeleted: 9,
		RecordsMissing: 1, RecordsCopied: 1}
	if err == nil || err.Error() != "deletion: copy: 42501 (request req-1)" || r != want {
		t.Errorf("%+v, %v", r, err)
	}
	if !exists(t, s.copy, h.failing.ID) || records(t, s.copy)[h.failing.ID].UserID != "" {
		t.Error("the failed account should carry on, with no record")
	}
	converges(t, "one account", s, end)
}

func TestRestoreEveryPartFails(t *testing.T) {
	parallel(t)
	s, _ := restoreScene(t)
	s.copySpy.before = func(_ context.Context, c sent) error {
		if c.kind == "newest" || c.kind == "now" {
			return nil
		}
		return permanent()
	}
	_, err := s.run(t.Context(), small, apply)
	// Each part says its line once, though counting and writing both fail.
	var want []string
	for _, part := range []string{"families", "web sessions", "copy", "records"} {
		want = append(want, "deletion: "+part+": 42501 (request req-1)")
	}
	// Each of the three pages of records adds only the first failure.
	if err == nil || err.Error() != strings.Join(want, "\n") {
		t.Error(err)
	}
}

func TestRestoreRetriesBusyCalls(t *testing.T) {
	parallel(t)
	s, _ := restoreScene(t)
	start, end, clean := cleanRestore(t, s)
	w := &waits{}
	d := small
	d.Wait = w.wait
	calls := 0
	everyOther := func(context.Context, sent) error {
		calls++
		if calls%2 == 1 {
			return busyErr()
		}
		return nil
	}
	s.liveSpy.before, s.copySpy.before = everyOther, everyOther
	r, err := s.run(t.Context(), d, apply)
	must(t, err)
	if r != clean || len(w.got) != calls/2 || calls < 40 {
		t.Errorf("%+v after %d calls and %d waits", r, calls, len(w.got))
	}
	unchanged(t, "busy", end, dump(t, s.copy))

	// Replies lost after the work was done: not found counts as done, and the counts are "at least".
	for _, statement := range []string{"deleteUser", "deleteFamilies", "deleteWebSessions", "import"} {
		load(t, s.copy, start)
		lost := false
		s.liveSpy.before, s.copySpy.before = nil, nil
		s.copySpy.after = func(_ context.Context, c sent) error {
			if c.kind == statement && !lost {
				lost = true
				return busyErr()
			}
			return nil
		}
		r, err := s.run(t.Context(), d, apply)
		must(t, err)
		want := clean
		switch statement {
		case "deleteFamilies":
			want.FamiliesDeleted -= 2
		case "deleteWebSessions":
			want.WebSessionsDeleted -= 2
		case "import":
			// The one record to copy is on the page that holds it; its reply may be any page's.
			want.RecordsCopied = r.RecordsCopied
		}
		if !lost || r != want {
			t.Errorf("%s: %+v", statement, r)
		}
		unchanged(t, statement, end, dump(t, s.copy))
	}
}

func TestRestoreBusyForever(t *testing.T) {
	parallel(t)
	for _, c := range []struct {
		statement string
		onLive    bool
		message   string
		calls     int // of the failing statement, per use
	}{
		{"newest", false, "deletion: copy: DatabaseResumingException", 1},
		{"list", true, "deletion: live: DatabaseResumingException", 1},
		{"import", false, "deletion: records: DatabaseResumingException", 3},
	} {
		s, _ := restoreScene(t)
		p := s.copySpy
		if c.onLive {
			p = s.liveSpy
		}
		p.before = on(c.statement, busyErr())
		w := &waits{}
		d := small
		d.Wait = w.wait
		start := time.Now()
		_, err := s.run(t.Context(), d, apply)
		if err == nil || err.Error() != c.message {
			t.Errorf("%s: %v", c.statement, err)
		}
		var waited time.Duration
		for _, x := range w.got {
			waited += x
		}
		// Two minutes a call: 1, 2, then 5 s until the next would pass it.
		if each := waited / time.Duration(c.calls); each != 118*time.Second {
			t.Errorf("%s: waited %v a call", c.statement, each)
		}
		for _, call := range p.calls(c.statement) {
			if !near(call.deadline, start, 2*time.Minute) {
				t.Errorf("%s: deadline %v", c.statement, call.deadline.Sub(start))
			}
		}
	}
}

func TestRestoreBusyLimits(t *testing.T) {
	parallel(t)
	s, _ := restoreScene(t)
	s.copySpy.before = on("newest", busyErr())
	w := &waits{}
	_, err := s.run(t.Context(), Redeleter{Wait: w.wait, Busy: 10 * time.Second}, apply)
	if w.seconds() != "1 2 5" || err == nil || errors.Is(err, ErrOutOfTime) {
		t.Error(w.seconds(), err)
	}
	w = &waits{most: 2}
	_, err = s.run(t.Context(), Redeleter{Wait: w.wait}, apply)
	if !errors.Is(err, ErrOutOfTime) || err.Error() != "deletion: copy: DatabaseResumingException, out of time" {
		t.Error(err)
	}
}

// One call that hangs uses its own time only, and the rest carry on.
func TestRestoreHungCall(t *testing.T) {
	parallel(t)
	s, h := restoreScene(t)
	s.copySpy.before = func(ctx context.Context, c sent) error {
		if c.kind == "deleteUser" && c.args["user"] == h.failing.ID {
			<-ctx.Done()
			return db.NewError("RequestCanceled", "", true, ctx.Err())
		}
		return nil
	}
	d := small
	d.Busy = 3 * time.Second // every call has this long, so it must cover a slow machine
	r, err := s.run(t.Context(), d, apply)
	if !errors.Is(err, ErrOutOfTime) || r.Failed != 1 || r.Deleted != 3 || r.RecordsCopied != 1 {
		t.Errorf("%+v, %v", r, err)
	}
}

func TestRestoreCancelledBetweenRecords(t *testing.T) {
	parallel(t)
	s, _ := restoreScene(t)
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	s.copySpy.after = func(_ context.Context, c sent) error {
		if c.kind == "getUser" {
			cancel()
		}
		return nil
	}
	r, err := s.run(ctx, Redeleter{}, dryRun)
	if !errors.Is(err, context.Canceled) || r.Records != 1 || s.copySpy.kinds()["getUser"] != 1 {
		t.Errorf("%+v, %v", r, err)
	}
}

// A later page that cannot be read: what was done stands, and it is an error.
func TestRestoreLaterPageFails(t *testing.T) {
	parallel(t)
	s, _ := restoreScene(t)
	_, end, _ := cleanRestore(t, s)
	s.liveSpy.before = func(_ context.Context, c sent) error {
		if c.kind == "list" && c.args["after"] != "" {
			return permanent()
		}
		return nil
	}
	r, err := s.run(t.Context(), small, apply)
	if err == nil || err.Error() != "deletion: live: 42501 (request req-1)" || r.Records != 2 {
		t.Errorf("%+v, %v", r, err)
	}
	converges(t, "later page", s, end)
}

// manyRecords writes n live records.
func manyRecords(t *testing.T, s *sides, n int) {
	t.Helper()
	owner(t, s.live, `INSERT INTO trainer.deletion_records (user_id, deleted_at, expires_at)
		SELECT md5('record' || g), to_timestamp(CAST(:at AS bigint)), to_timestamp(CAST(:until AS bigint))
		FROM generate_series(1, CAST(:n AS bigint)) AS g`,
		db.Args{"at": point.Unix(), "until": point.Add(pgstore.DeletionKeep).Unix(), "n": int64(n)})
}

func TestRestorePaging(t *testing.T) {
	parallel(t)
	s := newSides(t)
	empty := dump(t, s.copy)
	for _, c := range []struct{ records, page, lists, imports int }{
		{0, 2, 1, 0}, {1, 2, 1, 1}, {2, 2, 2, 1}, {4, 2, 3, 2}, {5, 2, 3, 3}, {3, 1, 4, 3},
		{1200, 0, 13, 12}, {1200, 500, 3, 3}, {1200, 5000, 3, 3}, // never more than 500 a page
	} {
		load(t, s.live, empty)
		load(t, s.copy, empty)
		manyRecords(t, s, c.records)
		s.liveSpy.sent, s.copySpy.sent = nil, nil
		r, err := s.run(t.Context(), Redeleter{Page: c.page}, forced)
		must(t, err)
		n := int64(c.records)
		if r.Records != n || r.RecordsMissing != n || r.RecordsCopied != n || count(t, s.copy, "trainer.deletion_records", nil) != n {
			t.Errorf("%+v: %+v", c, r)
		}
		if lists, imports := len(s.liveSpy.calls("list")), len(s.copySpy.calls("import")); lists != c.lists || imports != c.imports {
			t.Errorf("%+v: %d lists, %d imports", c, lists, imports)
		}
		unchanged(t, "records", dump(t, s.live), dump(t, s.copy))
	}
}

func TestRestoreSkipsExpiredRecords(t *testing.T) {
	parallel(t)
	s := newSides(t)
	old := userSeen(t, s.live, point)
	must(t, storeAt(s.live.App, now.Add(-pgstore.DeletionKeep)).DeleteUser(t.Context(), old.ID))
	r, err := s.run(t.Context(), Redeleter{}, forced)
	must(t, err)
	if r.Records != 0 || len(records(t, s.copy)) != 0 {
		t.Errorf("%+v", r)
	}
}

func TestRestoreFamilyBatches(t *testing.T) {
	parallel(t)
	s := newSides(t)
	u := userSeen(t, s.copy, point.Add(-time.Hour))
	empty := dump(t, s.copy)
	for _, c := range []struct {
		families, batch, calls int
		limit                  int64
	}{{0, 2, 1, 2}, {1, 2, 1, 2}, {2, 2, 2, 2}, {4, 2, 3, 2}, {3, 1, 4, 1}, {1, 5000, 1, 1000}} {
		load(t, s.copy, empty)
		for i := range c.families {
			// Live and expired in turn.
			family(t, s.copy, u.ID, point.Add(-48*time.Hour), []time.Duration{100 * time.Hour, time.Hour}[i%2])
		}
		s.copySpy.sent = nil
		r, err := s.run(t.Context(), Redeleter{FamiliesBatch: c.batch}, forced)
		must(t, err)
		calls := s.copySpy.calls("deleteFamilies")
		if r.FamiliesFound != int64(c.families) || r.FamiliesDeleted != int64(c.families) || len(calls) != c.calls ||
			calls[0].args["limit"] != c.limit || count(t, s.copy, "trainer.families", nil) != 0 {
			t.Errorf("%+v: %+v, %d calls", c, r, len(calls))
		}
	}
}

func TestImportDeletionRecords(t *testing.T) {
	parallel(t)
	s := newSides(t)
	x := NewExtra(s.copySpy)
	carriesOn := userSeen(t, s.copy, point)
	deleted := userSeen(t, s.copy, point)
	must(t, storeAt(s.copy.App, point).DeleteUser(t.Context(), deleted.ID))
	held := records(t, s.copy)[deleted.ID]
	new := newID()
	list := []pgstore.DeletionRecord{
		{UserID: carriesOn.ID, DeletedAt: now, ExpiresAt: now.Add(time.Hour)},
		{UserID: deleted.ID, DeletedAt: now, ExpiresAt: now.Add(time.Hour)},
		{UserID: new, DeletedAt: now.Add(-time.Hour), ExpiresAt: now.Add(time.Minute)},
	}
	before := dump(t, s.copy)
	n, err := x.CountMissingRecords(t.Context(), list)
	must(t, err)
	if n != 1 {
		t.Error("missing:", n)
	}
	unchanged(t, "count", before, dump(t, s.copy))
	for _, want := range []int64{1, 0} {
		n, err = x.ImportDeletionRecords(t.Context(), list)
		must(t, err)
		if n != want {
			t.Error("inserted:", n)
		}
	}
	got := records(t, s.copy)
	if len(got) != 2 || got[deleted.ID] != held || got[new] != list[2] {
		t.Errorf("%+v", got)
	}

	s.copySpy.sent = nil
	for _, bad := range [][]pgstore.DeletionRecord{nil, {}, make([]pgstore.DeletionRecord, 501)} {
		_, a := x.ImportDeletionRecords(t.Context(), bad)
		_, b := x.CountMissingRecords(t.Context(), bad)
		if !errors.Is(a, pgstore.ErrInvalid) || !errors.Is(b, pgstore.ErrInvalid) {
			t.Error(len(bad), a, b)
		}
	}
	for _, limit := range []int{-1, 0, 1001} {
		if _, err := x.DeleteFamilies(t.Context(), limit); !errors.Is(err, pgstore.ErrInvalid) {
			t.Error(limit, err)
		}
		if _, err := x.DeleteWebSessions(t.Context(), limit); !errors.Is(err, pgstore.ErrInvalid) {
			t.Error(limit, err)
		}
	}
	if len(s.copySpy.sent) != 0 {
		t.Error("a refused argument was sent", s.copySpy.kinds())
	}
	full := make([]pgstore.DeletionRecord, 500)
	for i := range full {
		full[i] = pgstore.DeletionRecord{UserID: newID(), DeletedAt: now, ExpiresAt: now.Add(time.Hour)}
	}
	if n, err := x.ImportDeletionRecords(t.Context(), full); n != 500 || err != nil {
		t.Error(n, err)
	}
	if n, err := x.DeleteFamilies(t.Context(), 1000); n != 0 || err != nil {
		t.Error(n, err)
	}
}

func TestExtraMalformedReplies(t *testing.T) {
	for _, rows := range [][]db.Row{nil, {{}}, {{"text"}}} {
		x := NewExtra(fixedReply(rows))
		_, a := x.CountFamilies(t.Context())
		_, _, b := x.NewestActivity(t.Context())
		_, c := x.Clock(t.Context())
		_, d := x.CountWebSessions(t.Context())
		for _, err := range []error{a, b, c, d} {
			var failed *db.Error
			if !errors.As(err, &failed) || failed.Code != "MalformedReply" {
				t.Errorf("%v: %v", rows, err)
			}
		}
	}
}

// Only the code and the request id of pgstore's and db's errors get into ours.
func TestErrorWording(t *testing.T) {
	for _, c := range []struct {
		err   error
		ended error
		want  string
		is    error
	}{
		{&pgstore.Error{Op: "MARKERop", Code: "C", RequestID: "r"}, nil, "deletion: p: C (request r)", nil},
		{db.NewError("C", "r", false, nil), nil, "deletion: p: C (request r)", nil},
		{errors.New("MARKER"), nil, "deletion: p: Failed", nil},
		{pgstore.ErrBusy, nil, "deletion: p: Busy", nil},
		{pgstore.ErrBusy, context.DeadlineExceeded, "deletion: p: Busy, out of time", ErrOutOfTime},
		{context.DeadlineExceeded, context.DeadlineExceeded, "deletion: p: OutOfTime", ErrOutOfTime},
		{context.Canceled, context.Canceled, "deletion: p: Canceled", context.Canceled},
		{nil, context.Canceled, "deletion: p: Canceled", context.Canceled},
		{nil, context.DeadlineExceeded, "deletion: p: OutOfTime", ErrOutOfTime},
	} {
		got := fail("p", c.err, c.ended)
		if got.Error() != c.want || c.is != nil && !errors.Is(got, c.is) || c.is == nil && got.Unwrap() != nil {
			t.Errorf("%v: %q", c.err, got)
		}
	}
}
