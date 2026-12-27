package pgstore_test

import (
	"go/parser"
	"go/token"
	"io/fs"
	"os"
	"os/exec"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"testing"
)

const pgstorePath = "github.com/dodgymike/elastic-trainer/backend/internal/pgstore"

// What a service on the Data API links has no pgx in it, even indirectly. Every command is held to that
// except cmd/local, the development server, which never ships.
func TestServicePackagesDoNotLinkPgx(t *testing.T) {
	args := []string{"list", "-deps", ".", "./db", "./dataapi", "./schema"}
	commands, err := os.ReadDir("../../cmd")
	if err != nil {
		t.Fatal(err)
	}
	for _, c := range commands {
		if c.IsDir() && c.Name() != "local" {
			args = append(args, "../../cmd/"+c.Name()+"/...")
		}
	}
	for _, shipped := range []string{"../../cmd/api/...", "../../cmd/dbsetup/..."} {
		if !slices.Contains(args, shipped) {
			t.Fatalf("%s is not checked", shipped)
		}
	}
	out, err := exec.CommandContext(t.Context(), "go", args...).CombinedOutput()
	if err != nil {
		t.Fatalf("go list: %v: %s", err, out)
	}
	deps := strings.Fields(string(out))
	if len(deps) < 50 {
		t.Fatalf("only %d packages listed", len(deps))
	}
	for _, d := range deps {
		if strings.HasPrefix(d, "github.com/jackc/") || d == pgstorePath+"/pgxdb" || d == pgstorePath+"/pgtest" {
			t.Errorf("linked: %s", d)
		}
	}
}

// In the whole module only pgxdb (and tests) import pgx, and only pgtest, cmd/local and tests
// import pgxdb.
func TestOnlyPgxdbImportsPgx(t *testing.T) {
	files := 0
	err := filepath.WalkDir("../..", func(path string, d fs.DirEntry, err error) error {
		if err != nil || d.IsDir() || !strings.HasSuffix(path, ".go") || strings.HasSuffix(path, "_test.go") {
			return err
		}
		files++
		file, err := parser.ParseFile(token.NewFileSet(), path, nil, parser.ImportsOnly)
		if err != nil {
			return err
		}
		dir := filepath.ToSlash(filepath.Dir(path))
		for _, i := range file.Imports {
			name, _ := strconv.Unquote(i.Path.Value)
			if strings.HasPrefix(name, "github.com/jackc/") && !strings.HasSuffix(dir, "/pgstore/pgxdb") {
				t.Errorf("%s imports %s", path, name)
			}
			if name == pgstorePath+"/pgxdb" && !strings.HasSuffix(dir, "/pgstore/pgtest") && dir != "../../cmd/local" {
				t.Errorf("%s imports pgxdb", path)
			}
			if name == pgstorePath+"/pgtest" {
				t.Errorf("%s imports the test harness", path)
			}
		}
		return nil
	})
	if err != nil || files < 20 {
		t.Fatalf("%d files scanned, %v", files, err)
	}
}
