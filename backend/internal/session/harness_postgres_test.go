package session

// Everything specific to PostgreSQL is here.

import (
	"context"
	"slices"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/pgtest"
)

const adminURLEnv = "PGSTORE_TEST_ADMIN_URL"

func init() { harnesses = append(harnesses, harness{adminURLEnv, startPostgres}) }

// postgres is a database of its own with the real store.
type postgres struct {
	env   *pgtest.Env
	clock func() time.Time
}

func startPostgres(t *testing.T, clock func() time.Time) backend {
	t.Helper()
	return &postgres{pgtest.New(t, pgstore.WithClock(clock)), clock}
}

func (p *postgres) store() Store { return p.env.Store }

func (p *postgres) newUser(t *testing.T) string {
	t.Helper()
	return must(p.env.Store.FindOrCreateUser(context.Background(), p.env.GoogleKey())).ID
}

// owner runs a statement as the database's owner, outside the store.
func (p *postgres) owner(t *testing.T, sql string, args db.Args) []db.Row {
	t.Helper()
	rows, err := p.env.Owner.Query(context.Background(), sql, args)
	if err != nil {
		t.Fatal(err)
	}
	return rows
}

func (p *postgres) putFamily(t *testing.T, user, family string, f stored) {
	t.Helper()
	p.owner(t, `INSERT INTO trainer.families (user_id, id, generation, used, created_at, expires_at, advanced_at, revoked)
VALUES (CAST(:user AS text), CAST(:family AS text), CAST(:gen AS bigint), CAST(:used AS boolean),
    to_timestamp(CAST(:created AS bigint)), to_timestamp(CAST(:expires AS bigint)), to_timestamp(CAST(:advanced AS bigint)),
    CAST(:revoked AS boolean))
ON CONFLICT (user_id, id) DO UPDATE SET generation = EXCLUDED.generation, used = EXCLUDED.used,
    created_at = EXCLUDED.created_at, expires_at = EXCLUDED.expires_at,
    advanced_at = EXCLUDED.advanced_at, revoked = EXCLUDED.revoked`, db.Args{
		"user": user, "family": family, "gen": f.gen, "used": f.used, "created": f.created, "expires": f.expires,
		"advanced": f.advanced, "revoked": f.revoked,
	})
}

func (p *postgres) readFamily(t *testing.T, user, family string) stored {
	t.Helper()
	rows := p.owner(t, `SELECT CAST(generation AS bigint), used, CAST(extract(epoch FROM created_at) AS bigint),
    CAST(extract(epoch FROM expires_at) AS bigint),
    (SELECT CAST(count(*) AS bigint) FROM jsonb_object_keys(to_jsonb(f))), revoked,
    CAST(extract(epoch FROM advanced_at) AS bigint)
FROM trainer.families AS f WHERE user_id = CAST(:user AS text) AND id = CAST(:family AS text)`,
		db.Args{"user": user, "family": family})
	if len(rows) == 0 {
		return stored{}
	}
	gen, ok1 := rows[0].Int(0)
	used, ok2 := rows[0].Bool(1)
	created, ok3 := rows[0].Int(2)
	expires, ok4 := rows[0].Int(3)
	revoked, ok5 := rows[0].Bool(5)
	advanced, ok6 := rows[0].Int(6)
	// A family holds nothing beyond these eight.
	if columns, ok := rows[0].Int(4); !ok || !ok1 || !ok2 || !ok3 || !ok4 || !ok5 || !ok6 || columns != 8 {
		t.Fatalf("family row %v", rows[0])
	}
	return stored{gen, used, created, expires, advanced, revoked}
}

func (p *postgres) account(t *testing.T, user string) (exists bool, families int) {
	t.Helper()
	row := p.owner(t, `SELECT CAST((SELECT count(*) FROM trainer.users WHERE id = CAST(:user AS text)) AS bigint),
    CAST((SELECT count(*) FROM trainer.families WHERE user_id = CAST(:user AS text)) AS bigint),
    CAST((SELECT count(*) FROM trainer.results WHERE user_id = CAST(:user AS text))
        + (SELECT count(*) FROM trainer.rate_counters WHERE user_id = CAST(:user AS text)) AS bigint)`,
		db.Args{"user": user})[0]
	users, ok1 := row.Int(0)
	n, ok2 := row.Int(1)
	others, ok3 := row.Int(2)
	if !ok1 || !ok2 || !ok3 || others != 0 {
		t.Fatalf("unexpected rows for the user: %v", row)
	}
	return users == 1, int(n)
}

// deleteAccount is called between the service's store calls.
func (p *postgres) deleteAccount(t *testing.T, user string) {
	t.Helper()
	if err := p.env.Store.DeleteUser(context.Background(), user); err != nil {
		t.Fatal(err)
	}
}

// statement says what one of the store's statements does.
func statement(sql string) string {
	switch {
	case strings.Contains(sql, "deletion_records"):
		return "deletion record"
	case strings.Contains(sql, "SET revoked = true"):
		return "revoke"
	case strings.HasPrefix(sql, "SELECT"):
		return "read"
	case strings.Contains(sql, "UPDATE"):
		return "update"
	}
	return "other"
}

// lossyDB applies the first statement matching drop and loses its reply. With retried it then sends the
// statement again, as the AWS SDK does. sent lists the statements.
type lossyDB struct {
	db.DB
	retried bool
	drop    func(i int, kind string) bool
	sent    []string
	lost    bool
}

func (l *lossyDB) Query(ctx context.Context, sql string, args db.Args) ([]db.Row, error) {
	rows, err := l.DB.Query(ctx, sql, args)
	kind := statement(sql)
	l.sent = append(l.sent, kind)
	if err != nil || l.lost || !l.drop(len(l.sent)-1, kind) {
		return rows, err
	}
	l.lost = true
	if l.retried {
		l.sent = append(l.sent, kind)
		return l.DB.Query(ctx, sql, args)
	}
	return nil, db.NewError("ConnectionFailed", "", true, nil)
}

func (p *postgres) dropping(retried bool, drop func(i int, kind string) bool) (Store, *lossyDB) {
	l := &lossyDB{DB: p.env.App, retried: retried, drop: drop}
	return pgstore.New(l, pgstore.WithClock(p.clock)), l
}

func (p *postgres) lossy(t *testing.T, retried bool) (Store, func() bool) {
	st, l := p.dropping(retried, func(_ int, kind string) bool { return kind == "update" || kind == "revoke" })
	return st, func() bool { return l.lost }
}

// Every statement this store sends for a refresh, reads included, with its reply lost in turn.
func TestLostReplyOnTheWire(t *testing.T) {
	w := newWorld(t)
	p, ok := w.be.(*postgres)
	if !ok {
		t.Skip("another storage harness is in use")
	}
	for _, c := range []struct {
		name  string
		token int64 // the family is at 3
		kinds []string
		next  int64 // generation of the pair; 0 means reuse, which ends signed out
	}{
		{"rotate", 3, []string{"read", "update"}, 4},
		{"repeat", 2, []string{"read"}, 3},
		{"reuse", 1, []string{"read", "revoke", "deletion record"}, 0},
	} {
		for i, kind := range c.kinds {
			for name, retried := range map[string]bool{"SDK retries": true, "SDK gives up": false} {
				t.Run(c.name+"/"+kind+strconv.Itoa(i+1)+"/"+name, func(t *testing.T) {
					w.t = t
					user, id := w.family(3, false)
					token := w.token(user, id, c.token)
					st, l := p.dropping(retried, func(j int, _ string) bool { return j == i })
					got, err := w.service(st).Refresh(context.Background(), token)
					if !l.lost || !slices.Equal(l.sent[:i+1], c.kinds[:i+1]) {
						t.Fatalf("statements = %v, want %v lost at %d", l.sent, c.kinds, i)
					}
					w.afterLostReply(user, id, token, got, err, retried, c.next)
				})
			}
		}
	}
}
