package deletion

import (
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"slices"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/pgtest"
)

// Every scenario runs at fixed times, so that none depends on the time of day.
var (
	now   = time.Date(2030, 6, 15, 12, 0, 0, 0, time.UTC)
	point = now.Add(-24 * time.Hour) // the restore point
)

func date(y int, m time.Month, d int) time.Time { return time.Date(y, m, d, 0, 0, 0, 0, time.UTC) }

func clockAt(at time.Time) func() time.Time { return func() time.Time { return at } }

func storeAt(d db.DB, at time.Time) *pgstore.Store {
	return pgstore.New(d, pgstore.WithClock(clockAt(at)))
}

// slots bounds the tests running at once, and so the connections to the test server.
var slots = make(chan struct{}, 4)

func parallel(t *testing.T) {
	t.Parallel()
	slots <- struct{}{}
	t.Cleanup(func() { <-slots })
}

// userSeen makes a user who signed in at at.
func userSeen(t *testing.T, e *pgtest.Env, at time.Time) pgstore.User {
	t.Helper()
	return signIn(t, e, at, e.GoogleKey())
}

func signIn(t *testing.T, e *pgtest.Env, at time.Time, key string) pgstore.User {
	t.Helper()
	u, err := storeAt(e.App, at).FindOrCreateUser(t.Context(), key)
	must(t, err)
	e.Marker(u.ID)
	return u
}

func must(t testing.TB, err error) {
	t.Helper()
	if err != nil {
		t.Fatal(err)
	}
}

var familyCounter struct {
	sync.Mutex
	n int
}

func newID() string {
	familyCounter.Lock()
	defer familyCounter.Unlock()
	familyCounter.n++
	return fmt.Sprintf("%032x", familyCounter.n)
}

// family makes a token family at at that lasts for life.
func family(t *testing.T, e *pgtest.Env, userID string, at time.Time, life time.Duration) string {
	t.Helper()
	id := newID()
	_, err := storeAt(e.App, at).CreateFamily(t.Context(), userID, id, at.Add(life))
	must(t, err)
	return id
}

var webCounter atomic.Int64

// webSession signs the user in on the website at at.
func webSession(t *testing.T, e *pgtest.Env, userID string, at time.Time) pgstore.WebSessionHash {
	t.Helper()
	key, _ := owner(t, e, `SELECT google_key FROM trainer.users WHERE id = CAST(:u AS text)`, db.Args{"u": userID})[0].Text(0)
	hash := pgstore.WebSessionHash{1}
	binary.BigEndian.PutUint64(hash[8:], uint64(webCounter.Add(1)))
	must(t, storeAt(e.App, at).CreateWebSession(t.Context(), key, hash, nil))
	return hash
}

// result uploads one result and counts one request.
func result(t *testing.T, e *pgtest.Env, userID string, at time.Time, id string) {
	t.Helper()
	s := storeAt(e.App, at)
	_, err := s.PutNew(t.Context(), userID, at, []pgstore.Result{{ResultID: id, SessionID: "s", ProgrammeID: "p", Activity: "training"}})
	must(t, err)
	_, err = s.IncrementRate(t.Context(), userID)
	must(t, err)
}

func exists(t *testing.T, e *pgtest.Env, id string) bool {
	t.Helper()
	_, err := e.Store.GetUser(t.Context(), id)
	if err != nil && !errors.Is(err, pgstore.ErrNotFound) {
		t.Fatal(err)
	}
	return err == nil
}

func owner(t testing.TB, e *pgtest.Env, sql string, args db.Args) []db.Row {
	t.Helper()
	rows, err := e.Owner.Query(context.Background(), sql, args)
	must(t, err)
	return rows
}

func count(t testing.TB, e *pgtest.Env, from string, args db.Args) int64 {
	t.Helper()
	n, ok := owner(t, e, "SELECT CAST(count(*) AS bigint) FROM "+from, args)[0].Int(0)
	if !ok {
		t.Fatal("not a count")
	}
	return n
}

// progress clears a programme and then marks a day of it done.
func progress(t *testing.T, e *pgtest.Env, userID string, at time.Time) {
	t.Helper()
	s := storeAt(e.App, at)
	must(t, s.ClearProgress(t.Context(), userID, "p", at.UnixMilli()-1))
	n, err := s.ApplyDayChanges(t.Context(), userID, "p", []pgstore.DayChange{{Day: 1, Done: true, ChangedAtEpochMs: at.UnixMilli()}})
	must(t, err)
	if n != 1 {
		t.Fatal("the change was ignored")
	}
}

// tables lists the schema's data tables from the catalogue, those that others refer to first.
func tables(t testing.TB, e *pgtest.Env) []string {
	t.Helper()
	out := []string{"users", "progress_programmes"}
	for _, r := range owner(t, e, `SELECT CAST(tablename AS text) FROM pg_catalog.pg_tables
		WHERE schemaname = 'trainer' AND tablename NOT IN ('users', 'progress_programmes', 'schema_migrations') ORDER BY tablename`, nil) {
		name, _ := r.Text(0)
		out = append(out, name)
	}
	if len(out) < 6 {
		t.Fatalf("only the tables %v", out)
	}
	return out
}

// snapshot is every row of every table, as JSON.
type snapshot map[string]string

func dump(t testing.TB, e *pgtest.Env) snapshot {
	t.Helper()
	out := snapshot{}
	for _, table := range tables(t, e) {
		out[table], _ = owner(t, e, `SELECT CAST(coalesce(jsonb_agg(to_jsonb(x) ORDER BY to_jsonb(x)), jsonb_build_array()) AS text)
			FROM trainer.`+table+` AS x`, nil)[0].Text(0)
	}
	return out
}

// load replaces the database's rows with those of s.
func load(t testing.TB, e *pgtest.Env, s snapshot) {
	t.Helper()
	all := tables(t, e)
	for _, table := range slices.Backward(all) {
		owner(t, e, "DELETE FROM trainer."+table, nil)
	}
	for _, table := range all {
		owner(t, e, "INSERT INTO trainer."+table+" SELECT * FROM jsonb_populate_recordset(CAST(NULL AS trainer."+table+
			"), CAST(CAST(:rows AS text) AS jsonb))", db.Args{"rows": s[table]})
	}
}

func unchanged(t testing.TB, what string, before, after snapshot) {
	t.Helper()
	for table := range before {
		if before[table] != after[table] {
			t.Errorf("%s: the rows of %s differ", what, table)
		}
	}
	if len(before) != len(after) {
		t.Errorf("%s: %d tables, then %d", what, len(before), len(after))
	}
}

// noIDs fails if the text holds any of the values.
func noIDs(t testing.TB, text string, values ...string) {
	t.Helper()
	for i, v := range values {
		if v != "" && strings.Contains(text, v) {
			t.Errorf("value %d is in the text", i)
		}
	}
}

// kind names a statement.
func kind(sql string) string {
	switch {
	case sql == sqlNow:
		return "now"
	case sql == sqlCountInactive:
		return "countInactive"
	case sql == sqlImportRecords:
		return "import"
	case sql == sqlCountMissingRecords:
		return "countMissing"
	case sql == sqlCountFamilies:
		return "countFamilies"
	case sql == sqlDeleteFamilies:
		return "deleteFamilies"
	case sql == sqlCountWebSessions:
		return "countWebSessions"
	case sql == sqlDeleteWebSessions:
		return "deleteWebSessions"
	case sql == sqlNewestActivity:
		return "newest"
	case sql == sqlLastSeen:
		return "lastSeen"
	case strings.Contains(sql, "ORDER BY last_seen_on"):
		return "listInactive"
	case strings.Contains(sql, "last_seen_on") && strings.Contains(sql, "DELETE FROM trainer.users"):
		return "deleteInactive"
	case strings.Contains(sql, "DELETE FROM trainer.nonces"):
		return "deleteExpired"
	case strings.Contains(sql, "DELETE FROM trainer.users WHERE id"):
		return "deleteUser"
	case strings.Contains(sql, "FROM trainer.users WHERE id") && strings.HasPrefix(sql, "SELECT"):
		return "getUser"
	case strings.Contains(sql, "WHERE user_id > "):
		return "list"
	}
	return "other: " + sql
}

type sent struct {
	sql, kind string
	args      db.Args
	deadline  time.Time
}

// spy records what passes to a database and can fail it.
type spy struct {
	db.DB
	mu   sync.Mutex
	sent []sent
	// clock, if set, answers the read of the database's clock.
	clock time.Time
	// before fails a call without sending it; after loses the reply of a call that was applied.
	before, after func(ctx context.Context, s sent) error
}

func (p *spy) Query(ctx context.Context, sql string, args db.Args) ([]db.Row, error) {
	s := sent{sql: sql, kind: kind(sql), args: args}
	s.deadline, _ = ctx.Deadline()
	p.mu.Lock()
	p.sent = append(p.sent, s)
	p.mu.Unlock()
	if p.before != nil {
		if err := p.before(ctx, s); err != nil {
			return nil, err
		}
	}
	var rows []db.Row
	var err error
	if s.kind == "now" && !p.clock.IsZero() {
		rows = []db.Row{{p.clock.Unix()}}
	} else {
		rows, err = p.DB.Query(ctx, sql, args)
	}
	if p.after != nil && err == nil {
		if lost := p.after(ctx, s); lost != nil {
			return nil, lost
		}
	}
	return rows, err
}

// kinds counts the statements sent of each kind.
func (p *spy) kinds() map[string]int {
	p.mu.Lock()
	defer p.mu.Unlock()
	out := map[string]int{}
	for _, s := range p.sent {
		out[s.kind]++
	}
	return out
}

// calls returns the statements of one kind.
func (p *spy) calls(k string) []sent {
	p.mu.Lock()
	defer p.mu.Unlock()
	var out []sent
	for _, s := range p.sent {
		if s.kind == k {
			out = append(out, s)
		}
	}
	return out
}

func busyErr() error { return db.NewError("DatabaseResumingException", "", true, nil) }

func permanent() error { return db.NewError("42501", "req-1", false, nil) }

// on fails every call of the named kind with err.
func on(k string, err error) func(context.Context, sent) error {
	return func(_ context.Context, s sent) error {
		if s.kind == k {
			return err
		}
		return nil
	}
}

// waits records the waits asked for and gives up, as an ended budget does, after most of them.
type waits struct {
	mu   sync.Mutex
	most int // 0: never give up
	got  []time.Duration
}

func (w *waits) wait(_ context.Context, d time.Duration) error {
	w.mu.Lock()
	defer w.mu.Unlock()
	w.got = append(w.got, d)
	if w.most > 0 && len(w.got) >= w.most {
		return context.DeadlineExceeded
	}
	return nil
}

func (w *waits) seconds() string {
	var out []string
	for _, d := range w.got {
		out = append(out, strconv.FormatFloat(d.Seconds(), 'f', -1, 64))
	}
	return strings.Join(out, " ")
}
