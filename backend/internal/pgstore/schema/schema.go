// Package schema holds the database schema, applies it and checks it. Both need the owner login.
//
// Verify does not look at: objects outside schema trainer; members of the owner's role and of predefined roles;
// whether tables still match the files; logging extensions; what the log keeps when a statement fails.
package schema

import (
	"crypto/sha256"
	"embed"
	"encoding/hex"
	"errors"
	"fmt"
	"io/fs"
	"regexp"
	"slices"
	"strconv"
	"strings"
)

//go:embed sql/*.sql
var files embed.FS

var (
	// ErrLogin means the app login's name is unusable, does not exist, or is the login running this.
	ErrLogin = errors.New("schema: the app login is unusable, missing or the owner itself")
	// ErrChanged means an applied schema file differs from this program's copy.
	ErrChanged = errors.New("schema: an applied version differs from this program's")
	// ErrForeign means schema trainer, or something in it, was made by another login, so none of it is used.
	ErrForeign = errors.New("schema: the schema or something in it belongs to another login")
	// ErrNewer means the database has a version this program does not know.
	ErrNewer = errors.New("schema: the database is newer than this program")
	// ErrReply means the database answered in an unexpected shape.
	ErrReply = errors.New("schema: unexpected reply")
)

var loginName = regexp.MustCompile(`^[a-z_][a-z0-9_]{0,62}$`)

func validLogin(name string) bool {
	return loginName.MatchString(name) && !strings.HasPrefix(name, "pg_")
}

type migration struct {
	version    int64
	checksum   string
	statements []string
}

// migrations reads the embedded files, named NNNN_name.sql and numbered from 1 without gaps.
func migrations() ([]migration, error) {
	names, err := fs.Glob(files, "sql/*.sql")
	if err != nil {
		return nil, err
	}
	slices.Sort(names)
	out := make([]migration, 0, len(names))
	for i, name := range names {
		number, _, _ := strings.Cut(strings.TrimPrefix(name, "sql/"), "_")
		if v, err := strconv.Atoi(number); err != nil || v != i+1 {
			return nil, fmt.Errorf("schema: badly numbered file %s", name)
		}
		body, err := files.ReadFile(name)
		if err != nil {
			return nil, err
		}
		sum := sha256.Sum256(body)
		out = append(out, migration{int64(i + 1), hex.EncodeToString(sum[:]), split(string(body))})
	}
	return out, nil
}

// split drops comment lines and cuts at each semicolon that ends a line.
func split(body string) []string {
	var statements []string
	var current strings.Builder
	for line := range strings.Lines(body) {
		line = strings.TrimRight(line, " \t\r\n")
		if line == "" || strings.HasPrefix(strings.TrimSpace(line), "--") {
			continue
		}
		rest, done := strings.CutSuffix(line, ";")
		current.WriteString(rest + "\n")
		if done {
			statements = append(statements, strings.TrimSpace(current.String()))
			current.Reset()
		}
	}
	if s := strings.TrimSpace(current.String()); s != "" {
		statements = append(statements, s)
	}
	return statements
}
