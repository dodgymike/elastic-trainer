package schema

import (
	"slices"
	"strings"
	"testing"
)

func TestSplitAndLoginNames(t *testing.T) {
	got := split("-- c\nCREATE a (\n  x ';' y\r\n);  \n\n  -- c;\nCREATE b;\nCREATE c\n")
	if want := []string{"CREATE a (\n  x ';' y\n)", "CREATE b", "CREATE c"}; !slices.Equal(got, want) {
		t.Fatalf("split = %q", got)
	}
	m, err := migrations()
	if err != nil || len(m) != 1 || len(m[0].checksum) != 64 || len(m[0].statements) != 17 {
		t.Fatalf("%d migrations, %v", len(m), err)
	}
	for _, s := range m[0].statements {
		if strings.Contains(s, ";") || !strings.HasPrefix(s, "CREATE ") && !strings.HasPrefix(s, "ALTER TABLE ") {
			t.Errorf("statement %q", s)
		}
	}
	for name, ok := range map[string]bool{"a": true, "_a1": true, strings.Repeat("a", 63): true, "": false, "pg_a": false, "A": false, "a-b": false, "a\n": false} {
		if validLogin(name) != ok {
			t.Errorf("validLogin(%q) = %v", name, !ok)
		}
	}
}
