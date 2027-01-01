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
	if err != nil || len(m) != 4 || len(m[0].statements) != 17 || len(m[1].statements) != 6 || len(m[2].statements) != 4 || len(m[3].statements) != 4 {
		t.Fatalf("%d migrations, %v", len(m), err)
	}
	// Applied on a live database, so these files may never change.
	for i, want := range []string{
		"d85caaa1321f8bb9f8068812d43c422e94aa03bf1bcc28243b5481ca12ce1884",
		"4aa9621a8ab170d38576267f3c35caac783ad33a60b690d0f48e45d4b10fc62e",
	} {
		if m[i].checksum != want {
			t.Errorf("schema file %d has changed", i+1)
		}
	}
	for _, s := range slices.Concat(m[0].statements, m[1].statements, m[2].statements, m[3].statements) {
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
