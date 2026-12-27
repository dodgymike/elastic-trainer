package results

import (
	"encoding/json"
	"errors"
	"os"
	"slices"
	"strconv"
	"strings"
	"testing"
	"time"
)

// now is the injected receive time.
var now = time.UnixMilli(1_800_000_000_000)

var latestMs = now.Add(MaxFutureSkew).UnixMilli()

type field struct{ name, raw string }

type fields []field

// appExport is the only reader of the shared fixture: a whole upload request, as the app sends it.
func appExport(tb testing.TB) []byte {
	tb.Helper()
	b, err := os.ReadFile("../../../docs/examples/upload-batch.json")
	if err != nil {
		tb.Fatal(err)
	}
	return b
}

func goodExercise() fields {
	return fields{{"exerciseId", `"e1"`}, {"setsCompleted", "3"}, {"repsCompleted", "30"},
		{"workSeconds", "240"}, {"skipped", "false"}}
}

func goodResult(id string) fields {
	return fields{{"resultId", `"` + id + `"`}, {"sessionId", `"s1"`}, {"programmeId", `"p1"`},
		{"startedAtEpochMs", "1000"}, {"finishedAtEpochMs", "2000"}, {"activeSeconds", "60"},
		{"completed", "true"}, {"activity", `"post_run"`}, {"exercises", list(goodExercise().json())}}
}

// with returns a copy with name set to raw; raw "" drops the field.
func (f fields) with(name, raw string) fields {
	out := slices.Clone(f)
	i := slices.IndexFunc(out, func(x field) bool { return x.name == name })
	if i < 0 {
		panic("no field " + name)
	}
	if raw == "" {
		return slices.Delete(out, i, i+1)
	}
	out[i].raw = raw
	return out
}

func (f fields) json() string {
	parts := make([]string, len(f))
	for i, x := range f {
		parts[i] = `"` + x.name + `":` + x.raw
	}
	return "{" + strings.Join(parts, ",") + "}"
}

func list(items ...string) string { return "[" + strings.Join(items, ",") + "]" }

func body(results ...string) string { return `{"results":` + list(results...) + `}` }

func repeat(item string, n int) []string { return slices.Repeat([]string{item}, n) }

func itoa(n int64) string { return strconv.FormatInt(n, 10) }

func mustParse(t *testing.T, b string) Batch {
	t.Helper()
	batch, err := Parse([]byte(b), now)
	if err != nil {
		t.Fatalf("Parse: %v", err)
	}
	return batch
}

func mustJSON(t *testing.T, v any) string {
	t.Helper()
	b, err := json.Marshal(v)
	if err != nil {
		t.Fatal(err)
	}
	return string(b)
}

func wantCode(t *testing.T, b string, want Code) {
	t.Helper()
	batch, err := Parse([]byte(b), now)
	var re *RequestError
	if !errors.As(err, &re) || re.Code != want {
		t.Errorf("error = %v, want code %s", err, want)
	}
	if batch != nil {
		t.Errorf("refused request returned %d entries", len(batch))
	}
}

// checkOne parses subject between two good results. reason "" means accepted.
func checkOne(t *testing.T, subject string, reason Reason, id string) {
	t.Helper()
	batch := mustParse(t, body(goodResult("before").json(), subject, goodResult("after").json()))
	if len(batch) != 3 {
		t.Fatalf("got %d entries", len(batch))
	}
	for i, want := range map[int]string{0: "before", 2: "after"} {
		if batch[i].Rejection != nil || batch[i].Result.ResultID != want {
			t.Errorf("neighbour %d = %+v", i, batch[i])
		}
	}
	got := batch[1]
	if reason == "" {
		if got.Rejection != nil || got.Result.ResultID != id {
			t.Errorf("want accepted %q, got %+v %+v", id, got.Result, got.Rejection)
		}
		return
	}
	if got.Rejection == nil || *got.Rejection != (Rejection{ResultID: id, Reason: reason}) {
		t.Errorf("rejection = %+v, want %q %s", got.Rejection, id, reason)
		return
	}
	if mustJSON(t, got.Result) != mustJSON(t, Result{}) {
		t.Errorf("rejected entry has a non-zero result: %+v", got.Result)
	}
}
