package deletion

import (
	"context"
	"errors"
	"fmt"
	"go/ast"
	"go/parser"
	"go/token"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/aws/aws-sdk-go-v2/service/rdsdata"
	"github.com/aws/aws-sdk-go-v2/service/rdsdata/types"
	"github.com/jackc/pgx/v5/pgconn"
	"github.com/jackc/pgx/v5/pgxpool"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/dataapi"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/pgtest"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/pgxdb"
)

// dataAPIClient stands in for the Data API: it runs each statement on the test server, binding every
// parameter with the type its field carries, and answers only in text, bigint and boolean fields.
type dataAPIClient struct {
	dataapi.Client // no transactions are expected
	t              *testing.T
	pool           *pgxpool.Pool
	statements     map[string]bool
}

var named = regexp.MustCompile(`'[^']*'|"[^"]*"|--[^\n]*|:([A-Za-z]\w*)`)

func (c *dataAPIClient) ExecuteStatement(ctx context.Context, in *rdsdata.ExecuteStatementInput, _ ...func(*rdsdata.Options)) (*rdsdata.ExecuteStatementOutput, error) {
	c.statements[kind(*in.Sql)] = true
	fields := map[string]types.Field{}
	for _, p := range in.Parameters {
		fields[*p.Name] = p.Value
	}
	var values [][]byte
	var oids []uint32
	position := map[string]int{}
	sql := named.ReplaceAllStringFunc(*in.Sql, func(m string) string {
		if m[0] != ':' {
			return m
		}
		if n, ok := position[m[1:]]; ok {
			return "$" + strconv.Itoa(n)
		}
		switch f := fields[m[1:]].(type) {
		case *types.FieldMemberStringValue:
			values, oids = append(values, []byte(f.Value)), append(oids, 25)
		case *types.FieldMemberLongValue:
			values, oids = append(values, strconv.AppendInt(nil, f.Value, 10)), append(oids, 20)
		case *types.FieldMemberBooleanValue:
			values, oids = append(values, strconv.AppendBool(nil, f.Value)), append(oids, 16)
		default:
			c.t.Errorf("no usable parameter for %s", m)
		}
		position[m[1:]] = len(values)
		return "$" + strconv.Itoa(len(values))
	})
	if len(position) != len(fields) {
		c.t.Errorf("%d parameters for %d placeholders", len(fields), len(position))
	}
	conn, err := c.pool.Acquire(ctx)
	if err != nil {
		return nil, err
	}
	defer conn.Release()
	result := conn.Conn().PgConn().ExecParams(ctx, sql, values, oids, nil, nil).Read()
	if err := result.Err; err != nil {
		var server *pgconn.PgError
		if errors.As(err, &server) {
			message := fmt.Sprintf("ERROR: %s; SQLState: %s", server.Message, server.Code)
			return nil, &types.DatabaseErrorException{Message: &message}
		}
		return nil, err
	}
	out := &rdsdata.ExecuteStatementOutput{}
	for _, row := range result.Rows {
		var record []types.Field
		for i, v := range row {
			switch oid := result.FieldDescriptions[i].DataTypeOID; {
			case v == nil:
				record = append(record, &types.FieldMemberIsNull{Value: true})
			case oid == 25:
				record = append(record, &types.FieldMemberStringValue{Value: string(v)})
			case oid == 20:
				n, err := strconv.ParseInt(string(v), 10, 64)
				if err != nil {
					c.t.Error(err)
				}
				record = append(record, &types.FieldMemberLongValue{Value: n})
			case oid == 16:
				record = append(record, &types.FieldMemberBooleanValue{Value: string(v) == "t"})
			default:
				c.t.Errorf("a column of type %d from %s", oid, kind(*in.Sql))
			}
		}
		out.Records = append(out.Records, record)
	}
	return out, nil
}

func throughDataAPI(t *testing.T, e *pgtest.Env, seen map[string]bool) *dataapi.DB {
	t.Helper()
	pool, err := pgxpool.New(t.Context(), e.AppURL)
	if err != nil {
		t.Fatal("cannot connect")
	}
	t.Cleanup(pool.Close)
	return dataapi.New(&dataAPIClient{t: t, pool: pool, statements: seen}, "cluster", "secret", "db")
}

// A restore, a sweep and every statement of this package through the Data API driver.
func TestThroughTheDataAPIDriver(t *testing.T) {
	parallel(t)
	s, h := restoreScene(t)
	seen := map[string]bool{}
	live, copied := throughDataAPI(t, s.live, seen), throughDataAPI(t, s.copy, seen)
	for _, o := range []RedeleteOptions{dryRun, apply} {
		real := small
		real.Now = time.Now // the database's clock is really read here
		r, err := real.Redelete(t.Context(), side(live, now), side(copied, now), o)
		must(t, err)
		if r.Records != 5 || r.Present != 4 || r.RecordsMissing != 1 || r.FamiliesFound != 9 || r.WebSessionsFound != 2 {
			t.Errorf("%+v", r)
		}
	}
	for _, id := range h.deletedInCopy() {
		nothingLeft(t, s.copy, id)
	}
	if _, found, err := NewExtra(copied).LastSeenEnd(t.Context()); !found || err != nil {
		t.Error("last seen", found, err)
	}
	// An empty database gives a null.
	empty := throughDataAPI(t, pgtest.New(t), seen)
	if _, found, err := NewExtra(empty).NewestActivity(t.Context()); found || err != nil {
		t.Error(found, err)
	}
	if _, found, err := NewExtra(empty).LastSeenEnd(t.Context()); found || err != nil {
		t.Error(found, err)
	}
	userSeen(t, s.copy, date(2010, 1, 1))
	later := time.Now() // the sweep reads the server's real clock, not the scene's
	sweeper := NewSweeper(Config{Store: storeAt(copied, later), DB: copied, Now: clockAt(later)})
	_, err := sweeper.Run(t.Context())
	must(t, err)
	for _, k := range []string{"now", "countInactive", "listInactive", "deleteInactive", "deleteExpired", "list", "newest", "lastSeen",
		"countFamilies", "deleteFamilies", "countWebSessions", "deleteWebSessions", "getUser", "deleteUser", "countMissing", "import"} {
		if !seen[k] {
			t.Error("not run:", k)
		}
	}
}

// statements returns every string literal of this package that starts like a query.
func statements(t *testing.T) map[string]string {
	t.Helper()
	starts := regexp.MustCompile(`^(SELECT|INSERT|UPDATE|DELETE|WITH)\s`)
	paths, err := filepath.Glob("*.go")
	must(t, err)
	out := map[string]string{}
	for _, path := range paths {
		if strings.HasSuffix(path, "_test.go") {
			continue
		}
		set := token.NewFileSet()
		file, err := parser.ParseFile(set, path, nil, 0)
		must(t, err)
		ast.Inspect(file, func(n ast.Node) bool {
			if lit, ok := n.(*ast.BasicLit); ok && lit.Kind == token.STRING {
				s, err := strconv.Unquote(lit.Value)
				must(t, err)
				if starts.MatchString(s) {
					out[set.Position(lit.Pos()).String()] = s
				}
			}
			return true
		})
	}
	return out
}

// The rules of pgstore's sqlrules_test.go.
var (
	comments     = regexp.MustCompile(`(?m)--.*$`)
	placeholder  = regexp.MustCompile(`:[A-Za-z]\w*`)
	typedArg     = regexp.MustCompile(`CAST\(:[a-z_]+ AS (text|bigint|boolean)\)`)
	extractFrom  = regexp.MustCompile(`extract\(epoch FROM `)
	tableAfter   = regexp.MustCompile(`\b(?:FROM|JOIN|INTO|UPDATE|USING)\s+([A-Za-z_][\w.]*)(\s*\()?`)
	cteName      = regexp.MustCompile(`(?:\bWITH|\),)\s*([a-z_]+) AS \(`)
	outputColumn = regexp.MustCompile(`(?s)^CAST\(.* AS (text|bigint|boolean)\)$`)
)

// output returns the columns of the statement's last top-level SELECT or RETURNING.
func output(sql string) []string {
	depth, start := 0, -1
	for i := 0; i < len(sql); i++ {
		switch sql[i] {
		case '(':
			depth++
		case ')':
			depth--
		}
		if depth != 0 {
			continue
		}
		for _, word := range []string{"SELECT ", "RETURNING "} {
			if strings.HasPrefix(sql[i:], word) {
				start = i + len(word)
			}
		}
	}
	if start < 0 {
		return nil
	}
	var columns []string
	last := start
	for i := start; i < len(sql); i++ {
		switch sql[i] {
		case '(':
			depth++
		case ')':
			depth--
		}
		if depth != 0 {
			continue
		}
		if sql[i] == ',' {
			columns = append(columns, strings.TrimSpace(sql[last:i]))
			last = i + 1
		}
		if rest := sql[i:]; strings.HasPrefix(rest, "FROM ") || strings.HasPrefix(rest, "UNION ") {
			return append(columns, strings.TrimSpace(sql[last:i]))
		}
	}
	return append(columns, strings.TrimSpace(sql[last:]))
}

var (
	quoted = regexp.MustCompile(`'[^']*'`)
	// A word, or nothing, and then a name followed by "(".
	called = regexp.MustCompile(`(?:([A-Za-z_]+)\s+)?\b([A-Za-z_][\w.]*)\s*\(`)
)

// Words that take a parenthesis without being a function's name.
var syntax = map[string]bool{
	"all": true, "and": true, "as": true, "between": true, "case": true, "cast": true, "check": true, "coalesce": true,
	"conflict": true, "else": true, "exists": true, "extract": true, "from": true, "greatest": true, "in": true,
	"join": true, "key": true, "lateral": true, "not": true, "on": true, "or": true, "select": true, "then": true,
	"union": true, "unique": true, "values": true, "when": true, "where": true,
}

// unqualified returns the functions called without "pg_catalog.".
func unqualified(sql string) []string {
	sql = quoted.ReplaceAllString(comments.ReplaceAllString(sql, ""), "''")
	var out []string
	// One parenthesis at a time, as two names can share the word between them.
	for i, c := range sql {
		if c != '(' {
			continue
		}
		head := sql[:i+1]
		all := called.FindAllStringSubmatch(head[max(0, len(head)-100):], -1)
		if len(all) == 0 || !strings.HasSuffix(head, all[len(all)-1][0]) {
			continue
		}
		before, name := strings.ToLower(all[len(all)-1][1]), all[len(all)-1][2]
		table := strings.HasPrefix(name, "trainer.") && (before == "into" || before == "table" ||
			before == "references" || before == "on" || before == "exists")
		// "AS x(" names a row's columns.
		if !strings.HasPrefix(name, "pg_catalog.") && !syntax[strings.ToLower(name)] && before != "as" && !table {
			out = append(out, name)
		}
	}
	return out
}

// Every function is pg_catalog's by name, so that nobody else's of the same name can be chosen.
func TestSQLFunctionsAreQualified(t *testing.T) {
	for sql, bad := range map[string]int{
		"SELECT count(*) FROM trainer.users": 1, "SELECT now(), public.f(1)": 2,
		"SELECT CAST(pg_catalog.count(*) AS bigint) WHERE EXISTS (SELECT 1) AND id IN (1)": 0,
		"SELECT to_char (x, 'f(') -- g(\n":                                                 1,
		"INSERT INTO trainer.users (id) VALUES (lower('A'))":                               1,
	} {
		if got := unqualified(sql); len(got) != bad {
			t.Errorf("%q: %q, want %d", sql, got, bad)
		}
	}
	all := statements(t)
	if len(all) != 10 {
		t.Fatalf("found %d statements: change this count with the statements", len(all))
	}
	for where, sql := range all {
		if bad := unqualified(sql); len(bad) != 0 {
			t.Errorf("%s: write pg_catalog. before %q", where, bad)
		}
	}
}

// Objects of the same names as those this package calls, chosen over them where public comes first.
var planted = []string{
	`CREATE FUNCTION public.now() RETURNS timestamptz LANGUAGE sql AS $$ SELECT pg_catalog.to_timestamp(0) $$`,
	`CREATE FUNCTION public.to_timestamp(bigint) RETURNS timestamptz LANGUAGE sql AS $$ SELECT pg_catalog.to_timestamp(0) $$`,
	`CREATE FUNCTION public.seven(bigint) RETURNS bigint LANGUAGE sql AS $$ SELECT CAST(7000 AS bigint) $$`,
	`CREATE AGGREGATE public.count(*) (SFUNC = public.seven, STYPE = bigint, INITCOND = '7000')`,
	`CREATE FUNCTION public.never(timestamptz, timestamptz) RETURNS timestamptz LANGUAGE sql
		AS $$ SELECT pg_catalog.to_timestamp(0) $$`,
	`CREATE AGGREGATE public.max(timestamptz) (SFUNC = public.never, STYPE = timestamptz)`,
	`CREATE FUNCTION public.never(date, date) RETURNS date LANGUAGE sql AS $$ SELECT DATE '1970-01-01' $$`,
	`CREATE AGGREGATE public.max(date) (SFUNC = public.never, STYPE = date)`,
	`CREATE FUNCTION public.jsonb_to_recordset(jsonb) RETURNS SETOF record LANGUAGE sql
		AS $$ SELECT CAST(NULL AS text), CAST(NULL AS bigint), CAST(NULL AS bigint) WHERE false $$`,
}

// Where the search_path puts public first, planted functions change none of this package's answers.
func TestPlantedFunctionsHaveNoEffect(t *testing.T) {
	parallel(t)
	e := pgtest.New(t)
	u := userSeen(t, e, point)
	family(t, e, u.ID, point, time.Hour)
	webSession(t, e, u.ID, point)
	name, _ := owner(t, e, "SELECT CAST(current_database() AS text)", nil)[0].Text(0)
	for _, sql := range append([]string{"ALTER DATABASE " + name + " SET search_path = public, pg_catalog"}, planted...) {
		_, err := e.Admin.Query(t.Context(), sql, nil)
		must(t, err)
	}
	app, err := pgxdb.Open(t.Context(), e.AppURL) // a session that starts now has that search_path
	if err != nil {
		t.Fatal("cannot connect")
	}
	t.Cleanup(app.Close)
	rows, err := app.Query(t.Context(), "SELECT CAST(extract(epoch FROM now()) AS bigint)", nil)
	must(t, err)
	if n, _ := rows[0].Int(0); n != 0 {
		t.Fatal("the planted function is not chosen")
	}
	x := NewExtra(app)
	if at, err := x.Clock(t.Context()); err != nil || time.Since(at).Abs() > time.Minute {
		t.Error("clock", at, err)
	}
	if at, found, err := x.NewestActivity(t.Context()); err != nil || !found || !at.Equal(point) {
		t.Error("newest", at, found, err)
	}
	if at, found, err := x.LastSeenEnd(t.Context()); err != nil || !found || !at.Equal(date(2030, 6, 15)) {
		t.Error("last seen", at, found, err)
	}
	gone := []pgstore.DeletionRecord{{UserID: newID(), DeletedAt: point, ExpiresAt: now}}
	// In order: once imported, the record is no longer missing.
	for _, c := range []struct {
		what string
		f    func() (int64, error)
	}{
		{"missing", func() (int64, error) { return x.CountMissingRecords(t.Context(), gone) }},
		{"imported", func() (int64, error) { return x.ImportDeletionRecords(t.Context(), gone) }},
		{"families", func() (int64, error) { return x.CountFamilies(t.Context()) }},
		{"web sessions", func() (int64, error) { return x.CountWebSessions(t.Context()) }},
		{"candidates", func() (int64, error) {
			return x.number(t.Context(), sqlCountInactive, db.Args{"before": "2031-01-01"})
		}},
	} {
		if n, err := c.f(); err != nil || n != 1 {
			t.Error(c.what, n, err)
		}
	}
	if got := records(t, e)[gone[0].UserID]; got != gone[0] {
		t.Errorf("record %+v", got)
	}
	if n, err := x.DeleteFamilies(t.Context(), 10); n != 1 || err != nil {
		t.Error("deleted", n, err)
	}
	if n, err := x.DeleteWebSessions(t.Context(), 10); n != 1 || err != nil {
		t.Error("deleted web sessions", n, err)
	}
}

func TestSQLRules(t *testing.T) {
	all := statements(t)
	if len(all) != 10 {
		t.Fatalf("found %d statements: change this count with the statements", len(all))
	}
	for where, sql := range all {
		sql = comments.ReplaceAllString(sql, "")
		if strings.Contains(sql, "::") {
			t.Errorf("%s: uses ::", where)
		}
		if strings.Contains(sql, ";") {
			t.Errorf("%s: more than one statement", where)
		}
		if placeholder.MatchString(typedArg.ReplaceAllString(sql, "")) {
			t.Errorf("%s: a placeholder is not CAST to text, bigint or boolean", where)
		}
		cte := map[string]bool{}
		for _, m := range cteName.FindAllStringSubmatch(sql, -1) {
			cte[m[1]] = true
		}
		for _, m := range tableAfter.FindAllStringSubmatch(extractFrom.ReplaceAllString(sql, "extract("), -1) {
			name, call := m[1], m[2] != "" && !strings.Contains(m[0], "INTO")
			if !call && !cte[name] && name != "SET" && !strings.HasPrefix(name, "trainer.") {
				t.Errorf("%s: unqualified table %q", where, name)
			}
		}
		columns := output(sql)
		if len(columns) == 0 {
			t.Errorf("%s: no output columns found", where)
		}
		for _, c := range columns {
			if !outputColumn.MatchString(c) {
				t.Errorf("%s: output column is not cast: %q", where, c)
			}
		}
	}
}
