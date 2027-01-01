// The website's sessions and result pages.
package pgstore_test

import (
	"encoding/json"
	"errors"
	"fmt"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
	"github.com/dodgymike/elastic-trainer/backend/internal/results"
)

func webHash(n int) pgstore.WebSessionHash {
	return pgstore.WebSessionHash{byte(n >> 8), byte(n), 0xab}
}

// live reports which of the sessions numbered 0 to n-1 are live now.
func (e *env) live(n int) (out []int) {
	e.t.Helper()
	for i := range n {
		_, err := e.s.UseWebSession(e.ctx, webHash(i))
		if err == nil {
			out = append(out, i)
		} else {
			want(e.t, err, pgstore.ErrNotFound)
		}
	}
	return out
}

// Both limits are applied by the read itself, and a use is written at most every five minutes.
func TestWebSessionLimits(t *testing.T) {
	e := newEnv(t)
	start := testNow
	at := func(d time.Duration) *pgstore.Store { e.now = start.Add(d); return e.s }
	use := func(d time.Duration, expected error) {
		t.Helper()
		_, err := at(d).UseWebSession(e.ctx, webHash(0))
		if !errors.Is(err, expected) {
			t.Fatalf("after %v: %v, want %v", d, err, expected)
		}
	}
	used := func(expected time.Duration) {
		t.Helper()
		n := e.n(`SELECT CAST(extract(epoch FROM last_used_at) * 1000 AS bigint) FROM trainer.web_sessions`, nil)
		if got := time.UnixMilli(n).Sub(start); got != expected {
			t.Fatalf("recorded use after %v, want %v", got, expected)
		}
	}
	sign := func() {
		t.Helper()
		key := e.GoogleKey()
		e.now = start
		e.signIn(key)
		want(t, e.s.CreateWebSession(e.ctx, key, webHash(0), nil), nil)
	}
	sign()
	use(5*time.Minute-time.Millisecond, nil)
	used(0)
	// The unrecorded use just before costs the session under five minutes: this is the documented edge.
	use(2*time.Hour-time.Millisecond, nil)
	used(2*time.Hour - time.Millisecond)
	use(4*time.Hour-time.Millisecond, pgstore.ErrNotFound)
	use(4*time.Hour-2*time.Millisecond, nil)
	used(4*time.Hour - 2*time.Millisecond)
	// In use all along, it still ends 12 hours after sign-in.
	for d := 5 * time.Hour; d < 12*time.Hour; d += time.Hour {
		use(d, nil)
	}
	use(12*time.Hour-time.Millisecond, nil)
	use(12*time.Hour, pgstore.ErrNotFound)
	if n := e.n(`SELECT count(*) FROM trainer.web_sessions`, nil); n != 1 {
		t.Fatalf("%d rows: the limits must not depend on a clean-up", n)
	}
	// A clock behind the recorded use changes nothing.
	use(11*time.Hour, nil)
	used(12*time.Hour - time.Millisecond)
}

func TestWebSessionReplaceAndEnd(t *testing.T) {
	e := newEnv(t)
	a, b := e.GoogleKey(), e.GoogleKey()
	ua, ub := e.signIn(a), e.signIn(b)
	zero, one, two := webHash(0), webHash(1), webHash(2)
	want(t, e.s.CreateWebSession(e.ctx, a, zero, nil), nil)
	want(t, e.s.CreateWebSession(e.ctx, a, one, &zero), nil)
	// Another account signing in on the same browser ends the first one's session too.
	want(t, e.s.CreateWebSession(e.ctx, b, two, &one), nil)
	if got := e.live(3); !slices.Equal(got, []int{2}) {
		t.Fatalf("live: %v", got)
	}
	if id, err := e.s.UseWebSession(e.ctx, two); err != nil || id != ub.ID {
		t.Fatalf("user %q, %v", id, err)
	}
	// Without an account nothing is made, and nothing ends.
	before := e.total()
	want(t, e.s.CreateWebSession(e.ctx, e.GoogleKey(), webHash(3), &two), pgstore.ErrNotFound)
	if e.total() != before || len(e.live(4)) != 1 {
		t.Fatal("a refused sign-in changed something")
	}
	want(t, e.s.CreateWebSession(e.ctx, a, one, &one), pgstore.ErrInvalid)
	want(t, e.s.CreateWebSession(e.ctx, "someone@example.invalid", one, nil), pgstore.ErrInvalid)
	want(t, e.s.EndWebSession(e.ctx, two), nil)
	want(t, e.s.EndWebSession(e.ctx, two), pgstore.ErrNotFound)

	// Signing in counts as using the account; reading does not, and the date never goes back.
	e.now = testNow.Add(72 * time.Hour)
	want(t, e.s.CreateWebSession(e.ctx, a, one, nil), nil)
	u, err := e.s.GetUser(e.ctx, ua.ID)
	want(t, err, nil)
	if u.LastSeen.Sub(ua.LastSeen) != 72*time.Hour {
		t.Fatalf("last seen %v", u.LastSeen)
	}
	e.now = testNow
	want(t, e.s.CreateWebSession(e.ctx, a, two, nil), nil)
	if again, _ := e.s.GetUser(e.ctx, ua.ID); again != u {
		t.Fatalf("last seen went back to %v", again.LastSeen)
	}
}

func TestWebSessionsKeepTheNewestFive(t *testing.T) {
	e := newEnv(t)
	key, other := e.GoogleKey(), e.GoogleKey()
	u := e.signIn(key)
	e.signIn(other)
	want(t, e.s.CreateWebSession(e.ctx, other, webHash(1000), nil), nil)
	for i := range 8 {
		e.now = e.now.Add(time.Second)
		want(t, e.s.CreateWebSession(e.ctx, key, webHash(i), nil), nil)
	}
	if got := e.live(8); !slices.Equal(got, []int{3, 4, 5, 6, 7}) {
		t.Fatalf("live: %v", got)
	}
	if _, err := e.s.UseWebSession(e.ctx, webHash(1000)); err != nil {
		t.Fatal("another account's session went", err)
	}

	// At once, and from the full five: never more than five, and everyone who was told yes was signed in.
	e.warm()
	for round := range 5 {
		e.now = e.now.Add(time.Minute)
		first := 10 + 20*round
		done := 0
		for _, err := range race(12, func(i int) error {
			for {
				err := e.s.CreateWebSession(e.ctx, key, webHash(first+i), nil)
				if !errors.Is(err, pgstore.ErrBusy) { // the site's user would try again
					return err
				}
			}
		}) {
			want(t, err, nil)
			done++
		}
		if n := e.held(u.ID).webSessions; n != pgstore.MaxWebSessions || done != 12 {
			t.Fatalf("round %d: %d sessions after %d sign-ins", round, n, done)
		}
	}
}

// A sign-in that waited for another sees its session: with a plain lock both would miss one of the limit's rows.
func TestWebSignInBehindAnother(t *testing.T) {
	e := newEnv(t)
	key := e.GoogleKey()
	u := e.signIn(key)
	for i := range 5 {
		e.now = e.now.Add(time.Second)
		want(t, e.s.CreateWebSession(e.ctx, key, webHash(i), nil), nil)
	}
	e.now = e.now.Add(time.Second)
	blocked, err := e.behind(
		func(tx *pgstore.Store) error { return tx.CreateWebSession(e.ctx, key, webHash(5), nil) },
		func() error { return e.s.CreateWebSession(e.ctx, key, webHash(6), nil) })
	want(t, err, nil)
	if n := e.held(u.ID).webSessions; !blocked || n != pgstore.MaxWebSessions {
		t.Fatalf("blocked %v, %d sessions", blocked, n)
	}
}

// A sign-in and a deletion at once leave either no account or no session of a deleted one.
func TestWebSessionsGoWithTheAccount(t *testing.T) {
	e := newEnv(t)
	key := e.GoogleKey()
	u := e.signIn(key)
	want(t, e.s.CreateWebSession(e.ctx, key, webHash(0), nil), nil)
	blocked, err := e.behind(
		func(tx *pgstore.Store) error { return tx.DeleteUser(e.ctx, u.ID) },
		func() error { return e.s.CreateWebSession(e.ctx, key, webHash(1), nil) })
	want(t, err, pgstore.ErrNotFound)
	if !blocked || e.held(u.ID) != gone || len(e.live(2)) != 0 {
		t.Fatalf("blocked %v, left %+v", blocked, e.held(u.ID))
	}

	key = e.GoogleKey()
	u = e.signIn(key)
	blocked, err = e.behind(
		func(tx *pgstore.Store) error { return tx.CreateWebSession(e.ctx, key, webHash(2), nil) },
		func() error { return e.s.DeleteUser(e.ctx, u.ID) })
	want(t, err, nil)
	if !blocked || e.held(u.ID) != gone || len(e.live(3)) != 0 {
		t.Fatalf("blocked %v, left %+v", blocked, e.held(u.ID))
	}

	key = e.GoogleKey()
	u = e.signIn(key)
	want(t, e.s.CreateWebSession(e.ctx, key, webHash(3), nil), nil)
	e.now = e.now.Add(48 * time.Hour)
	if n, err := deleteInactive(e.ctx, e.s, e.now, 10); n != 1 || err != nil || e.held(u.ID) != gone {
		t.Fatalf("%d, %v, left %+v", n, err, e.held(u.ID))
	}
}

func TestDeleteExpiredWebSessions(t *testing.T) {
	e := newEnv(t)
	idle, used := e.GoogleKey(), e.GoogleKey()
	e.signIn(idle)
	e.signIn(used)
	want(t, e.s.CreateWebSession(e.ctx, idle, webHash(0), nil), nil)
	want(t, e.s.CreateWebSession(e.ctx, used, webHash(1), nil), nil)
	clean := func(d time.Duration, n int64) {
		t.Helper()
		e.now = testNow.Add(d)
		got, err := e.s.DeleteExpired(e.ctx, 1000)
		want(t, err, nil)
		if got.WebSessions != n {
			t.Fatalf("after %v: %+v, want %d website sessions", d, got, n)
		}
	}
	for d := time.Hour; d < 12*time.Hour; d += time.Hour {
		e.now = testNow.Add(d)
		_, err := e.s.UseWebSession(e.ctx, webHash(1))
		want(t, err, nil)
		if d == time.Hour {
			clean(2*time.Hour-time.Millisecond, 0)
			clean(2*time.Hour, 1)
		}
	}
	clean(12*time.Hour-time.Millisecond, 0)
	clean(12*time.Hour, 1)
}

func ids(page []pgstore.Result) (out []string) {
	for _, r := range page {
		out = append(out, r.ResultID)
	}
	return out
}

// walk reads every page and returns the ids in order.
func (e *env) walk(userID string, q pgstore.ResultQuery) (all []string, pages int) {
	e.t.Helper()
	for {
		page, more, err := e.s.ListResults(e.ctx, userID, q)
		want(e.t, err, nil)
		pages++
		all = append(all, ids(page)...)
		if !more {
			return all, pages
		}
		if len(page) == 0 {
			e.t.Fatal("an empty page that is not the last")
		}
		last := page[len(page)-1]
		q.After = &pgstore.ResultPosition{StartedAtEpochMs: last.StartedAtEpochMs, ResultID: last.ResultID}
	}
}

func TestListResults(t *testing.T) {
	e := newEnv(t)
	u, other := e.user(), e.user()
	stored := batch("b", "a", "C", "late", "early", "max")
	for i, at := range []int64{50, 50, 50, 90, 0, 1 << 53} {
		stored[i].StartedAtEpochMs, stored[i].FinishedAtEpochMs = at, 1<<53
	}
	stored[1].Activity, stored[3].Activity = "post_run", "post_run"
	stored[3].Exercises = []pgstore.Exercise{{ExerciseID: "squat", SetsCompleted: 1, RepsCompleted: 2, WorkSeconds: 3}}
	stored[3].ActiveSeconds, stored[3].Completed = 7, true
	e.putNew(u.ID, stored, nil, nil)
	e.putNew(other.ID, batch("theirs"), nil, nil)

	for _, c := range []struct {
		name     string
		activity string
		since    int64
		want     []string
	}{
		{"all", "", 0, []string{"max", "late", "C", "a", "b", "early"}}, // ids by byte, as in the C collation
		{"training", "training", 0, []string{"max", "C", "b", "early"}},
		{"post-run", "post_run", 0, []string{"late", "a"}},
		{"since is inclusive", "", 50, []string{"max", "late", "C", "a", "b"}},
		{"since and activity", "post_run", 51, []string{"late"}},
		{"nothing", "post_run", 91, nil},
	} {
		for _, limit := range []int{1, 2, 3, 6, pgstore.MaxPage} {
			got, pages := e.walk(u.ID, pgstore.ResultQuery{Activity: c.activity, Since: c.since, Limit: limit})
			if expected := max(1, (len(c.want)+limit-1)/limit); !slices.Equal(got, c.want) || pages != expected {
				t.Errorf("%s by %d: %q in %d pages, want %q in %d", c.name, limit, got, pages, c.want, expected)
			}
		}
	}
	page, _, err := e.s.ListResults(e.ctx, u.ID, pgstore.ResultQuery{Since: 90, Limit: 2})
	want(t, err, nil)
	if fmt.Sprintf("%+v", page[1]) != fmt.Sprintf("%+v", stored[3]) || page[0].Exercises == nil {
		t.Errorf("read back %+v", page)
	}
	// A page does not need the result it follows, and uploads of newer ones move nothing.
	newer := batch("newer")
	newer[0].StartedAtEpochMs, newer[0].FinishedAtEpochMs = 70, 1<<53
	e.putNew(u.ID, newer, nil, nil)
	page, more, err := e.s.ListResults(e.ctx, u.ID, pgstore.ResultQuery{Limit: 2, After: &pgstore.ResultPosition{StartedAtEpochMs: 60, ResultID: "gone"}})
	if err != nil || !more || !slices.Equal(ids(page), []string{"C", "a"}) {
		t.Errorf("%q, %v, %v", ids(page), more, err)
	}
	if got, more, err := e.s.ListResults(e.ctx, newID(), pgstore.ResultQuery{Limit: 1}); len(got) != 0 || more || err != nil {
		t.Errorf("unknown user: %v, %v, %v", got, more, err)
	}
	e.rec.take()
	for _, q := range []pgstore.ResultQuery{
		{}, {Limit: -1}, {Limit: pgstore.MaxPage + 1}, {Limit: 1, Since: -1}, {Limit: 1, Since: 1<<53 + 1}, {Limit: 1, Activity: "Training"},
		{Limit: 1, After: &pgstore.ResultPosition{}}, {Limit: 1, After: &pgstore.ResultPosition{ResultID: "a b"}},
		{Limit: 1, After: &pgstore.ResultPosition{StartedAtEpochMs: -1, ResultID: "a"}},
	} {
		_, _, err := e.s.ListResults(e.ctx, u.ID, q)
		want(t, err, pgstore.ErrInvalid)
	}
	if len(e.rec.take()) != 0 {
		t.Error("an invalid query was sent")
	}
}

// largest is the biggest result the limits allow.
func largest(n int) pgstore.Result {
	id := func(c string, i int) string { return fmt.Sprintf("%s%05d", strings.Repeat(c, 59), i) }
	r := pgstore.Result{
		ResultID: id("r", n), SessionID: id("s", n), ProgrammeID: id("p", n), StartedAtEpochMs: results.MaxInteger - int64(n/2),
		FinishedAtEpochMs: results.MaxInteger, ActiveSeconds: results.MaxActiveSeconds, Activity: "post_run",
	}
	for i := range results.MaxExercises {
		r.Exercises = append(r.Exercises, pgstore.Exercise{ExerciseID: id("e", i), SetsCompleted: results.MaxSetsCompleted,
			RepsCompleted: results.MaxRepsCompleted, WorkSeconds: results.MaxWorkSeconds})
	}
	return r
}

// The largest results: every page's reply stays under 1 MiB, counted generously, and none is lost between pages.
func TestListResultsStaysUnderTheReplyLimit(t *testing.T) {
	e := newEnv(t)
	u := e.user()
	const all = 150
	for n := 0; n < all; n += results.MaxResults {
		var b []pgstore.Result
		for i := n; i < min(all, n+results.MaxResults); i++ {
			b = append(b, largest(i))
		}
		e.putNew(u.ID, b, nil, nil)
	}
	var got []string
	q, biggest, pages := pgstore.ResultQuery{Limit: pgstore.MaxPage}, 0, 0
	for more := true; more; pages++ {
		e.rec.take()
		page, next, err := e.s.ListResults(e.ctx, u.ID, q)
		want(t, err, nil)
		sent := e.rec.take()
		rows, err := e.App.Query(e.ctx, sent[0].sql, sent[0].args)
		want(t, err, nil)
		// The Data API's reply: each column as {"stringValue":"..."}, text escaped once more.
		size := 0
		for _, r := range rows {
			for i := range r {
				cell, err := json.Marshal(map[string]any{"stringValue": fmt.Sprint(r[i])})
				want(t, err, nil)
				size += len(cell) + 1
			}
		}
		biggest = max(biggest, size)
		got, more = append(got, ids(page)...), next
		last := page[len(page)-1]
		q.After = &pgstore.ResultPosition{StartedAtEpochMs: last.StartedAtEpochMs, ResultID: last.ResultID}
	}
	if distinct := slices.Compact(slices.Sorted(slices.Values(got))); len(got) != all || len(distinct) != all {
		t.Errorf("%d results, %d of them distinct, want %d", len(got), len(distinct), all)
	}
	if biggest > 1<<20-64<<10 || biggest < 1<<19 || pages < 2 {
		t.Errorf("largest reply %d bytes in %d pages", biggest, pages)
	}
	t.Logf("%d pages, largest reply about %d bytes", pages, biggest)
}

// At the account limit every kind of page is read through the index, in order, and stops at its limit.
func TestListResultsUsesTheIndex(t *testing.T) {
	e := newEnv(t)
	u := e.user()
	e.sql(`INSERT INTO trainer.results (user_id, id, session_id, programme_id, started_at_epoch_ms, finished_at_epoch_ms,
			active_seconds, completed, activity, exercises, received_at)
		SELECT u.id, 'r' || n, 's', 'p', n / 3, 9999, 1, true, CASE WHEN n % 2 = 0 THEN 'training' ELSE 'post_run' END, '[]', now()
		FROM trainer.users AS u, generate_series(1, 5000) AS n WHERE u.id = CAST(:u AS text)`, db.Args{"u": u.ID})
	for _, analyzed := range []bool{false, true} {
		if analyzed {
			e.sql("ANALYZE trainer.results", nil)
		}
		for name, q := range map[string]pgstore.ResultQuery{
			"first":  {Limit: 100},
			"middle": {Limit: 100, After: &pgstore.ResultPosition{StartedAtEpochMs: 800, ResultID: "r2401"}},
			"filter": {Limit: 500, Activity: "post_run", Since: 10, After: &pgstore.ResultPosition{StartedAtEpochMs: 1500, ResultID: "r1"}},
		} {
			e.rec.take()
			page, more, err := e.s.ListResults(e.ctx, u.ID, q)
			if err != nil || !more || len(page) != q.Limit {
				t.Fatalf("%s: %d results, %v, %v", name, len(page), more, err)
			}
			sent := e.rec.take()[0]
			rows := e.sql("EXPLAIN (ANALYZE, BUFFERS OFF, TIMING OFF, COSTS OFF, SUMMARY OFF) "+sent.sql, sent.args)
			var plan strings.Builder
			for _, r := range rows {
				line, _ := r.Text(0)
				plan.WriteString(line + "\n")
			}
			if p := plan.String(); !strings.Contains(p, "Index Scan using results_started on results") || strings.Contains(p, "Seq Scan") {
				t.Errorf("%s, analyzed %v:\n%s", name, analyzed, p)
			}
		}
	}
	if got, pages := e.walk(u.ID, pgstore.ResultQuery{Limit: 500}); len(got) != 5000 || pages != 10 {
		t.Errorf("%d results in %d pages", len(got), pages)
	}
}
