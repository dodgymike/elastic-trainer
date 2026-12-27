package pgstore_test

import (
	"go/ast"
	"go/parser"
	"go/token"
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"testing"
)

// statements returns every string literal in the two packages that starts like a query.
func statements(t *testing.T) map[string]string {
	t.Helper()
	starts := regexp.MustCompile(`^(SELECT|INSERT|UPDATE|DELETE|WITH)\s`)
	out := map[string]string{}
	for _, dir := range []string{".", "schema"} {
		paths, err := filepath.Glob(filepath.Join(dir, "*.go"))
		if err != nil {
			t.Fatal(err)
		}
		for _, path := range paths {
			if strings.HasSuffix(path, "_test.go") {
				continue
			}
			set := token.NewFileSet()
			file, err := parser.ParseFile(set, path, nil, 0)
			if err != nil {
				t.Fatal(err)
			}
			ast.Inspect(file, func(n ast.Node) bool {
				lit, ok := n.(*ast.BasicLit)
				if !ok || lit.Kind != token.STRING {
					return true
				}
				s, err := strconv.Unquote(lit.Value)
				if err != nil {
					t.Fatal(err)
				}
				if starts.MatchString(s) {
					out[set.Position(lit.Pos()).String()] = s
				}
				return true
			})
		}
	}
	return out
}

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

// TestSQLRules holds every statement to what both drivers need.
func TestSQLRules(t *testing.T) {
	all := statements(t)
	if len(all) < 20 {
		t.Fatalf("found only %d statements", len(all))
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
			keyword := name == "SET" || name == "SKIP" || name == "LATERAL"
			if !keyword && !call && !cte[name] && !strings.HasPrefix(name, "trainer.") && !strings.HasPrefix(name, "pg_catalog.") {
				t.Errorf("%s: unqualified table %q", where, name)
			}
		}
		columns := output(sql)
		if len(columns) == 0 && !strings.HasPrefix(sql, "INSERT") {
			t.Errorf("%s: no output columns found", where)
		}
		for _, c := range columns {
			if !outputColumn.MatchString(c) {
				t.Errorf("%s: output column is not cast: %q", where, c)
			}
		}
	}
}

var (
	quoted = regexp.MustCompile(`'[^']*'`)
	// A word, or nothing, and then a name followed by "(".
	called = regexp.MustCompile(`(?:([A-Za-z_]+)\s+)?\b([A-Za-z_][\w.]*)\s*\(`)
)

// Words that take a parenthesis without being a function's name.
var syntax = map[string]bool{
	"all": true, "and": true, "as": true, "between": true, "case": true, "cast": true, "check": true, "coalesce": true,
	"conflict": true, "else": true, "exists": true, "extract": true, "filter": true, "from": true, "greatest": true, "in": true,
	"join": true, "key": true, "lateral": true, "least": true, "not": true, "offset": true, "on": true, "or": true, "over": true, "select": true, "then": true,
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
	all := map[string]string{}
	for _, dir := range []string{".", "schema"} {
		paths, err := filepath.Glob(filepath.Join(dir, "*.go"))
		if err != nil {
			t.Fatal(err)
		}
		for _, path := range paths {
			if strings.HasSuffix(path, "_test.go") {
				continue
			}
			set := token.NewFileSet()
			file, err := parser.ParseFile(set, path, nil, 0)
			if err != nil {
				t.Fatal(err)
			}
			ast.Inspect(file, func(n ast.Node) bool {
				if lit, ok := n.(*ast.BasicLit); ok && lit.Kind == token.STRING {
					if s, err := strconv.Unquote(lit.Value); err == nil &&
						regexp.MustCompile(`^(SELECT|INSERT|UPDATE|DELETE|WITH|CREATE|ALTER|SET)\s`).MatchString(s) {
						all[set.Position(lit.Pos()).String()] = s
					}
				}
				return true
			})
		}
	}
	files, err := filepath.Glob("schema/sql/*.sql")
	if err != nil || len(files) == 0 {
		t.Fatalf("%d schema files, %v", len(files), err)
	}
	for _, path := range files {
		body, err := os.ReadFile(path)
		if err != nil {
			t.Fatal(err)
		}
		all[path] = string(body)
	}
	if len(all) < 25 {
		t.Fatalf("found only %d statements", len(all))
	}
	for where, sql := range all {
		if bad := unqualified(sql); len(bad) != 0 {
			t.Errorf("%s: write pg_catalog. before %q", where, bad)
		}
	}
}
