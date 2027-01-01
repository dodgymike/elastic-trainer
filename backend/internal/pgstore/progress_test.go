package pgstore_test

import (
	"cmp"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"reflect"
	"slices"
	"strings"
	"testing"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
	"github.com/dodgymike/elastic-trainer/backend/internal/results"
)

// days marks each day done at time 10.
func days(list ...int64) []pgstore.DayChange {
	out := make([]pgstore.DayChange, len(list))
	for i, d := range list {
		out[i] = change(d, true, 10)
	}
	return out
}

func change(day int64, done bool, at int64) pgstore.DayChange {
	return pgstore.DayChange{Day: day, Done: done, ChangedAtEpochMs: at}
}

// apply wants this many of the changes applied.
func (e *env) apply(userID, programme string, applied int64, changes ...pgstore.DayChange) {
	e.t.Helper()
	n, err := e.s.ApplyDayChanges(e.ctx, userID, programme, changes)
	want(e.t, err, nil)
	if n != applied {
		e.t.Errorf("%s %v: %d applied, want %d", programme, changes, n, applied)
	}
}

func (e *env) clear(userID, programme string, at int64) {
	e.t.Helper()
	want(e.t, e.s.ClearProgress(e.ctx, userID, programme, at), nil)
}

// view wants the account's programmes as "id [days] updated".
func (e *env) view(userID string, expected ...string) {
	e.t.Helper()
	got, err := e.s.GetProgress(e.ctx, userID)
	want(e.t, err, nil)
	text := make([]string, len(got))
	for i, p := range got {
		text[i] = fmt.Sprint(p.ID, " ", p.DaysDone, " ", p.UpdatedAtEpochMs)
	}
	if got == nil || !slices.Equal(text, expected) {
		e.t.Errorf("progress %q, want %q", text, expected)
	}
}

func TestDayChangesMerge(t *testing.T) {
	e := newEnv(t)
	u, other := e.user(), e.user()
	e.view(u.ID)
	e.apply(u.ID, "p", 3, change(10, true, 100), change(9, true, 100), change(2, false, 100))
	e.view(u.ID, "p [9 10] 100")
	for _, c := range []struct {
		name    string
		change  pgstore.DayChange
		applied int64
		view    string
	}{
		{"older", change(9, false, 99), 0, "p [9 10] 100"},
		{"the same again", change(9, true, 100), 1, "p [9 10] 100"},
		{"a tie, not done", change(9, false, 100), 1, "p [10] 100"},
		{"a tie, done", change(9, true, 100), 0, "p [10] 100"},
		{"newer", change(9, true, 101), 1, "p [9 10] 101"},
		{"newer, the same value", change(9, true, 102), 1, "p [9 10] 102"},
		{"older than that", change(9, false, 101), 0, "p [9 10] 102"},
		{"newer, not done", change(9, false, 103), 1, "p [10] 103"},
		{"another day, older", change(0, true, 0), 1, "p [0 10] 103"},
	} {
		t.Run(c.name, func(t *testing.T) {
			e.t = t
			e.apply(u.ID, "p", c.applied, c.change)
			e.view(u.ID, c.view)
		})
	}
	e.t = t
	// A mixed request counts each.
	e.apply(u.ID, "p", 2, change(10, false, 1), change(11, true, 1), change(0, false, 0))
	e.view(u.ID, "p [10 11] 103")
	// Programmes and accounts are apart, and ids are ordered by byte.
	e.apply(u.ID, "Z", 1, change(1, true, 5))
	e.view(u.ID, "Z [1] 5", "p [10 11] 103")
	e.view(other.ID)
	e.apply(other.ID, "p", 1, change(1, true, 1))
	e.clear(other.ID, "p", 1000)
	e.view(u.ID, "Z [1] 5", "p [10 11] 103")
}

func TestClearProgress(t *testing.T) {
	e := newEnv(t)
	u := e.user()
	e.apply(u.ID, "p", 3, change(1, true, 100), change(2, true, 101), change(3, false, 100))
	e.clear(u.ID, "p", 100)
	e.view(u.ID, "p [2] 101")
	if n := e.held(u.ID).days; n != 1 {
		t.Errorf("%d days, want the older two dropped", n)
	}
	e.apply(u.ID, "p", 1, change(1, true, 100), change(4, true, 99), change(5, true, 101))
	e.view(u.ID, "p [2 5] 101")
	// An older clear changes nothing, and a newer one wins.
	e.clear(u.ID, "p", 50)
	e.apply(u.ID, "p", 0, change(1, true, 100))
	e.clear(u.ID, "p", 200)
	e.view(u.ID, "p [] 200")
	e.clear(u.ID, "p", 150)
	e.apply(u.ID, "p", 0, change(1, true, 200), change(2, false, 200))
	e.view(u.ID, "p [] 200")
	// Only a clear, for a programme never seen; time 0 is a time like any other.
	e.clear(u.ID, "q", 0)
	e.apply(u.ID, "q", 0, change(1, true, 0))
	e.apply(u.ID, "r", 1, change(1, true, 0))
	e.view(u.ID, "p [] 200", "q [] 0", "r [1] 0")
	if h := e.held(u.ID); h.programmes != 3 || h.days != 1 {
		t.Errorf("held %+v", h)
	}
}

// fillProgress gives the user n programmes with a day, and m with only a clear time.
func (e *env) fillProgress(userID string, n, m int) {
	e.t.Helper()
	args := db.Args{"u": userID, "n": int64(n), "m": int64(m)}
	e.sql(`INSERT INTO trainer.progress_programmes SELECT CAST(:u AS text), 'full' || g, -1 FROM generate_series(1, CAST(:n AS bigint)) g
		UNION ALL SELECT CAST(:u AS text), 'empty' || g, 50 FROM generate_series(1, CAST(:m AS bigint)) g`, args)
	e.sql(`INSERT INTO trainer.progress_days SELECT CAST(:u AS text), 'full' || g, 1, g % 2 = 0, 60 FROM generate_series(1, CAST(:n AS bigint)) g`,
		db.Args{"u": userID, "n": int64(n)})
}

// counts is how many programmes have days, and how many only a clear time.
func (e *env) counts(userID string) (stored, empty int64) {
	e.t.Helper()
	stored = e.n(`SELECT count(DISTINCT programme_id) FROM trainer.progress_days WHERE user_id = CAST(:u AS text)`, db.Args{"u": userID})
	return stored, e.held(userID).programmes - stored
}

func (e *env) wantCounts(userID string, stored, empty int64) {
	e.t.Helper()
	if s, m := e.counts(userID); s != stored || m != empty {
		e.t.Errorf("%d programmes with days and %d without, want %d and %d", s, m, stored, empty)
	}
}

func TestProgrammeLimit(t *testing.T) {
	if pgstore.MaxProgrammes != 50 || pgstore.MaxEmptyClears != 50 {
		t.Fatal("the contract's limits are 50 and 50")
	}
	e := newEnv(t)
	u := e.user()
	tooMany := func(programme string) {
		t.Helper()
		before := e.held(u.ID)
		n, err := e.s.ApplyDayChanges(e.ctx, u.ID, programme, days(1, 2))
		want(t, err, pgstore.ErrTooManyProgrammes)
		if n != 0 || e.held(u.ID) != before {
			t.Errorf("%s: %d applied, or something was stored", programme, n)
		}
	}
	// Every other one has no day done, and counts all the same. Empty clears do not.
	e.fillProgress(u.ID, 49, 49)
	e.apply(u.ID, "fiftieth", 1, change(1, false, 1))
	tooMany("new")
}

func TestProgrammeLimitEdges(t *testing.T) {
	e := newEnv(t)
	u := e.user()
	refused := func(programme string, c pgstore.DayChange) {
		t.Helper()
		_, err := e.s.ApplyDayChanges(e.ctx, u.ID, programme, []pgstore.DayChange{c})
		want(t, err, pgstore.ErrTooManyProgrammes)
	}
	e.fillProgress(u.ID, 50, 49)
	refused("new", change(1, true, 100))
	refused("empty1", change(1, true, 51))
	e.apply(u.ID, "empty1", 0, change(1, true, 50)) // ignored, so there is nothing to refuse
	e.apply(u.ID, "full1", 1, change(2, true, 100)) // not a new one
	e.wantCounts(u.ID, 50, 49)

	// A clear of a new programme is the 50th without days; the next takes the place of empty1.
	e.clear(u.ID, "c50", 70)
	e.clear(u.ID, "c51", 70)
	e.wantCounts(u.ID, 50, 50)
	// Those already kept still move on, and so does a clear that leaves days.
	e.clear(u.ID, "c50", 80)
	e.clear(u.ID, "full1", 70)
	e.wantCounts(u.ID, 50, 50)
	if n := e.n(`SELECT cleared_at_epoch_ms FROM trainer.progress_programmes WHERE id = 'c50'`, nil); n != 80 {
		t.Errorf("cleared at %d", n)
	}
	// One that empties a programme is kept too, in the place of empty10, and frees a place for days.
	e.clear(u.ID, "full2", 60)
	e.wantCounts(u.ID, 49, 50)
	if n := e.n(`SELECT count(*) FROM trainer.progress_programmes WHERE id IN ('full2', 'c51')`, nil); n != 2 {
		t.Errorf("%d of the 2 newest clears kept", n)
	}
	e.apply(u.ID, "empty2", 1, change(1, true, 51))
	e.wantCounts(u.ID, 50, 49)
	refused("new", change(1, true, 100))
	e.clear(u.ID, "full3", 60) // there is room for its time again
	e.wantCounts(u.ID, 49, 50)
}

// Past the limit a clear is kept, and the oldest clear time of another programme without days goes.
func TestOldestClearGoes(t *testing.T) {
	e := newEnv(t)
	u, other := e.user(), e.user()
	e.fillProgress(other.ID, 1, 50)
	e.fillProgress(u.ID, 2, 47)
	e.clear(u.ID, "b", 20)
	e.clear(u.ID, "a", 20)
	e.clear(u.ID, "c", 10)
	e.wantCounts(u.ID, 2, 50)
	for _, c := range []struct {
		name, programme string
		at              int64
		goes            string // "" is none
		stored          int64  // programmes with days afterwards
	}{
		{"leaves newer days", "full1", 55, "", 2},
		{"already without days", "c", 11, "", 2},
		{"older than all the others", "old", 5, "c", 2},
		{"sent again", "old", 5, "", 2},
		{"newer than all the others", "x", 100, "old", 2},
		{"empties a programme, and two are as old", "full2", 60, "a", 1},
		{"the other of the two", "y", 100, "b", 1},
		{"one that went is sent again", "a", 20, "empty1", 1},
	} {
		t.Run(c.name, func(t *testing.T) {
			e.t = t
			before := e.ids(u.ID)
			e.clear(u.ID, c.programme, c.at)
			after := e.ids(u.ID)
			wanted := slices.DeleteFunc(before, func(id string) bool { return id == c.goes || id == c.programme })
			wanted = append(wanted, c.programme)
			slices.Sort(wanted)
			if !slices.Equal(after, wanted) {
				t.Errorf("programmes %q, want %q", after, wanted)
			}
			e.wantCounts(u.ID, c.stored, 50)
			e.apply(u.ID, c.programme, 0, change(7, true, c.at)) // so a late change brings no day back
		})
	}
	e.t = t
	e.wantCounts(other.ID, 1, 50)

	// An account past the limit comes back to it.
	v := e.user()
	e.fillProgress(v.ID, 1, 53)
	e.clear(v.ID, "new", 1)
	e.wantCounts(v.ID, 1, 50)
	e.apply(v.ID, "new", 0, change(1, true, 1))
}

// ids is the account's programmes in order.
func (e *env) ids(userID string) []string {
	e.t.Helper()
	got, err := e.s.GetProgress(e.ctx, userID)
	want(e.t, err, nil)
	out := make([]string, len(got))
	for i, p := range got {
		out[i] = p.ID
	}
	return out
}

// untilTurn repeats a call that gave up because others of the account kept getting in first.
func untilTurn(f func() error) error {
	for {
		if err := f(); !errors.Is(err, pgstore.ErrBusy) {
			return err
		}
	}
}

func TestProgressLimitsHoldAtOnce(t *testing.T) {
	e := newEnv(t)
	e.warm()
	for round := range 5 {
		u := e.user()
		e.fillProgress(u.ID, 45, 45)
		var wins, full int
		for _, err := range race(racers, func(i int) error {
			return untilTurn(func() error {
				if i%2 == 0 {
					return e.s.ClearProgress(e.ctx, u.ID, fmt.Sprint("c", i), 5)
				}
				_, err := e.s.ApplyDayChanges(e.ctx, u.ID, fmt.Sprint("n", i), days(1))
				return cmp.Or(err, errWon)
			})
		}) {
			switch {
			case errors.Is(err, errWon):
				wins++
			case errors.Is(err, pgstore.ErrTooManyProgrammes):
				full++
			case err != nil:
				t.Errorf("a clear was refused, or a write failed: %v", err)
			}
		}
		if wins != 5 || full != racers/2-5 {
			t.Errorf("round %d: %d programmes started and %d refused", round, wins, full)
		}
		e.wantCounts(u.ID, 50, 50)
	}
}

var errWon = errors.New("won")

// The write starts while another of the account is uncommitted: it waits, and then counts what that one wrote.
func TestProgressTakesTurns(t *testing.T) {
	e := newEnv(t)
	u := e.user()
	e.fillProgress(u.ID, 49, 49)
	blocked, err := e.behind(
		func(tx *pgstore.Store) error { _, err := tx.ApplyDayChanges(e.ctx, u.ID, "first", days(1)); return err },
		func() error { _, err := e.s.ApplyDayChanges(e.ctx, u.ID, "second", days(1)); return err })
	want(t, err, pgstore.ErrTooManyProgrammes)
	if !blocked {
		t.Error("the change did not wait")
	}
	blocked, err = e.behind(
		func(tx *pgstore.Store) error { return tx.ClearProgress(e.ctx, u.ID, "third", 1) },
		func() error { return e.s.ClearProgress(e.ctx, u.ID, "fourth", 1) })
	want(t, err, nil)
	if !blocked {
		t.Error("the clear did not wait")
	}
	e.wantCounts(u.ID, 50, 50)
	if ids := e.ids(u.ID); slices.Contains(ids, "third") || !slices.Contains(ids, "fourth") {
		t.Errorf("programmes %q, want fourth in the place of third", ids)
	}

	// A change behind a clear of its own programme is ignored, and one behind a newer change too.
	v := e.user()
	var n int64
	_, err = e.behind(
		func(tx *pgstore.Store) error { return tx.ClearProgress(e.ctx, v.ID, "p", 10) },
		func() (err error) { n, err = e.s.ApplyDayChanges(e.ctx, v.ID, "p", days(1)); return err })
	want(t, err, nil)
	if n != 0 {
		t.Error("a change got past the clear")
	}
	_, err = e.behind(
		func(tx *pgstore.Store) error {
			_, err := tx.ApplyDayChanges(e.ctx, v.ID, "p", []pgstore.DayChange{change(1, false, 12)})
			return err
		},
		func() (err error) {
			n, err = e.s.ApplyDayChanges(e.ctx, v.ID, "p", []pgstore.DayChange{change(1, true, 11)})
			return err
		})
	want(t, err, nil)
	if n != 0 {
		t.Error("an older change won")
	}
	e.view(v.ID, "p [] 12")

	// An upload and a request count of the account do not wait for it.
	for name, run := range map[string]func() error{
		"upload": func() error { _, err := e.s.PutNew(e.ctx, v.ID, e.now, batch("a")); return err },
		"count":  func() error { _, err := e.s.IncrementRate(e.ctx, v.ID); return err },
	} {
		blocked, err := e.behind(func(tx *pgstore.Store) error { return tx.ClearProgress(e.ctx, v.ID, "p", 20) }, run)
		want(t, err, nil)
		if blocked {
			t.Errorf("%s waited", name)
		}
	}
}

// The newest change of a day wins whatever order many requests arrive in.
func TestDayChangesAtOnce(t *testing.T) {
	e := newEnv(t)
	e.warm()
	u := e.user()
	for _, err := range race(racers, func(i int) error {
		return untilTurn(func() error {
			at := int64(i/2 + 1) // in pairs: done and not done at one time
			_, err := e.s.ApplyDayChanges(e.ctx, u.ID, "p", []pgstore.DayChange{change(1, i%2 == 0, at), change(2, true, int64(i))})
			return err
		})
	}) {
		want(t, err, nil)
	}
	e.view(u.ID, "p [2] 23")
}

// A write whose turn never comes is busy, and has sent a bounded number of statements.
func TestProgressGivesUp(t *testing.T) {
	f := &fakeDB{rows: []db.Row{{int64(1), int64(0), true, int64(0)}}}
	_, err := fakeStore(f).ApplyDayChanges(t.Context(), markerUser, "p", days(1))
	if !errors.Is(err, pgstore.ErrBusy) || f.calls != 10 {
		t.Errorf("%v after %d statements", err, f.calls)
	}
}

// Writes racing with the deletion of their account leave nothing, whichever comes first.
func TestProgressDuringDeletion(t *testing.T) {
	e := newEnv(t)
	e.warm()
	for range 10 {
		u := e.user()
		e.apply(u.ID, "p", 1, days(1)...)
		for i, err := range race(racers, func(i int) error {
			switch {
			case i == racers/2:
				return e.s.DeleteUser(e.ctx, u.ID)
			case i%2 == 0:
				return e.s.ClearProgress(e.ctx, u.ID, fmt.Sprint("c", i), 5)
			}
			_, err := e.s.ApplyDayChanges(e.ctx, u.ID, fmt.Sprint("n", i), days(1))
			return err
		}) {
			if err != nil && (i == racers/2 || !errors.Is(err, pgstore.ErrUserNotActive) && !errors.Is(err, pgstore.ErrBusy)) {
				t.Errorf("call %d: %v", i, err)
			}
		}
		if h := e.held(u.ID); h != gone {
			t.Fatalf("left: %+v", h)
		}
	}
}

// The writes use the user's row to take turns, and leave its values alone.
func TestProgressLeavesTheUserAlone(t *testing.T) {
	e := newEnv(t)
	u := e.user()
	e.now = e.now.AddDate(0, 0, 3)
	e.apply(u.ID, "p", 1, days(1)...)
	e.clear(u.ID, "p", 10)
	got, err := e.s.GetUser(e.ctx, u.ID)
	want(t, err, nil)
	if got != u {
		t.Errorf("user %+v, was %+v", got, u)
	}
}

// The largest account fits in one Data API reply of 1 MiB.
func TestLargestProgressIsSmall(t *testing.T) {
	e := newEnv(t)
	u := e.user()
	e.sql(`INSERT INTO trainer.progress_programmes SELECT CAST(:u AS text), rpad(CAST(100 + g AS text), 64, 'x'), 9007199254740992
		FROM generate_series(1, 100) g`, db.Args{"u": u.ID})
	e.sql(`INSERT INTO trainer.progress_days SELECT user_id, id, d, true, 9007199254740992 FROM trainer.progress_programmes, generate_series(0, 999) d
		WHERE id < '151'`, nil)
	got, err := e.s.GetProgress(e.ctx, u.ID)
	want(t, err, nil)
	if len(got) != 100 || len(got[0].DaysDone) != 1000 || len(got[99].DaysDone) != 0 {
		t.Fatalf("%d programmes", len(got))
	}
	text, err := json.Marshal(got)
	want(t, err, nil)
	if len(text) > 300_000 {
		t.Errorf("%d bytes", len(text))
	}
	e.apply(u.ID, got[0].ID, 0, change(1, true, 1))
}

func TestProgressArguments(t *testing.T) {
	f := &fakeDB{}
	s := fakeStore(f)
	most := make([]pgstore.DayChange, 401)
	for i := range most {
		most[i] = change(int64(i), true, 1)
	}
	for _, c := range []struct {
		programme string
		changes   []pgstore.DayChange
	}{
		{"", days(1)}, {"a b", days(1)}, {strings.Repeat("a", 65), days(1)}, {"p", nil}, {"p", most}, {"p", days(1, 2, 1)},
		{"p", days(-1)}, {"p", days(1000)}, {"p", []pgstore.DayChange{change(1, true, -1)}}, {"p", []pgstore.DayChange{change(1, true, 1<<53+1)}},
	} {
		_, err := s.ApplyDayChanges(t.Context(), markerUser, c.programme, c.changes)
		want(t, err, pgstore.ErrInvalid)
	}
	for _, at := range []int64{-1, 1<<53 + 1} {
		want(t, s.ClearProgress(t.Context(), markerUser, "p", at), pgstore.ErrInvalid)
	}
	want(t, s.ClearProgress(t.Context(), markerUser, "a/b", 1), pgstore.ErrInvalid)
	if f.calls != 0 {
		t.Errorf("%d statements were sent", f.calls)
	}
	// The extremes are stored.
	e := newEnv(t)
	u := e.user()
	e.apply(u.ID, strings.Repeat("Z", 64), 400, most[:400]...)
	e.apply(u.ID, "AZaz09._:-", 2, change(0, true, 0), change(999, true, 1<<53))
	e.clear(u.ID, "AZaz09._:-", 1<<53)
}

// What the app sends in docs/examples gives the days that web-progress.json shows.
func TestProgressExamples(t *testing.T) {
	read := func(name string) []byte {
		t.Helper()
		b, err := os.ReadFile("../../../docs/examples/" + name)
		want(t, err, nil)
		return b
	}
	type programme struct {
		ProgrammeID      string  `json:"programmeId"`
		DaysDone         []int64 `json:"daysDone"`
		UpdatedAtEpochMs int64   `json:"updatedAtEpochMs"`
	}
	var page struct {
		Programmes []programme `json:"programmes"`
	}
	want(t, json.Unmarshal(read("web-progress.json"), &page), nil)
	if len(page.Programmes) == 0 {
		t.Fatal("no programmes in the example")
	}
	e := newEnv(t)
	u := e.user()
	for _, p := range page.Programmes {
		e.clear(u.ID, p.ProgrammeID, p.UpdatedAtEpochMs-1)
		if len(p.DaysDone) == 0 {
			e.clear(u.ID, p.ProgrammeID, p.UpdatedAtEpochMs)
			continue
		}
		changes := days(p.DaysDone...)
		for i := range changes {
			changes[i].ChangedAtEpochMs = p.UpdatedAtEpochMs
		}
		e.apply(u.ID, p.ProgrammeID, int64(len(changes)), changes...)
	}
	got, err := e.s.GetProgress(e.ctx, u.ID)
	want(t, err, nil)
	converted := make([]programme, len(got))
	for i, p := range got {
		converted[i] = programme{p.ID, p.DaysDone, p.UpdatedAtEpochMs}
	}
	if !reflect.DeepEqual(converted, page.Programmes) {
		t.Errorf("%+v, want %+v", converted, page.Programmes)
	}

	sent, err := results.ParseChanges(read("progress-changes.json"), e.now)
	want(t, err, nil)
	changes := make([]pgstore.DayChange, len(sent))
	for i, c := range sent {
		changes[i] = pgstore.DayChange(c)
	}
	e.apply(u.ID, "sent", int64(len(changes)), changes...)
}
