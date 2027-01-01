package results

import (
	"errors"
	"fmt"
	"os"
	"slices"
	"strings"
	"testing"
	"time"
)

func code(t *testing.T, err error) Code {
	t.Helper()
	if err == nil {
		return ""
	}
	var refused *RequestError
	if !errors.As(err, &refused) {
		t.Fatalf("not a RequestError: %v", err)
	}
	return refused.Code
}

func changeJSON(day, done, at string) string {
	return `{"day":` + day + `,"done":` + done + `,"changedAtEpochMs":` + at + `}`
}

func changesBody(changes ...string) string { return `{"changes":[` + strings.Join(changes, ",") + `]}` }

func TestParseChanges(t *testing.T) {
	good := changeJSON("3", "true", "5")
	latest := now.Add(24 * time.Hour).UnixMilli()
	many := func(n int) string {
		out := make([]string, n)
		for i := range out {
			out[i] = changeJSON(fmt.Sprint(i), "false", "1")
		}
		return changesBody(out...)
	}
	for _, c := range []struct {
		name, body string
		want       Code
	}{
		{"one", changesBody(good), ""},
		{"extremes", changesBody(changeJSON("0", "false", "0"), changeJSON("999", "true", fmt.Sprint(latest))), ""},
		{"400", many(400), ""},
		{"401", many(401), CodeInvalidRequest},
		{"none", changesBody(), CodeInvalidRequest},
		{"no changes", `{}`, CodeInvalidRequest},
		{"null", `{"changes":null}`, CodeInvalidRequest},
		{"an object", `{"changes":{}}`, CodeInvalidRequest},
		{"not an object", `[]`, CodeInvalidRequest},
		{"a repeated day", changesBody(good, changeJSON("3", "false", "6")), CodeInvalidRequest},
		{"an identical repeated day", changesBody(good, good), CodeInvalidRequest},
		{"day 1000", changesBody(changeJSON("1000", "true", "5")), CodeInvalidRequest},
		{"day -1", changesBody(changeJSON("-1", "true", "5")), CodeInvalidRequest},
		{"day 1.0", changesBody(changeJSON("1.0", "true", "5")), CodeInvalidRequest},
		{"day as text", changesBody(changeJSON(`"1"`, "true", "5")), CodeInvalidRequest},
		{"done as number", changesBody(changeJSON("1", "1", "5")), CodeInvalidRequest},
		{"done null", changesBody(changeJSON("1", "null", "5")), CodeInvalidRequest},
		{"negative time", changesBody(changeJSON("1", "true", "-5")), CodeInvalidRequest},
		{"time 1e3", changesBody(changeJSON("1", "true", "1e3")), CodeInvalidRequest},
		{"no day", changesBody(`{"done":true,"changedAtEpochMs":5}`), CodeInvalidRequest},
		{"no done", changesBody(`{"day":1,"changedAtEpochMs":5}`), CodeInvalidRequest},
		{"no time", changesBody(`{"day":1,"done":true}`), CodeInvalidRequest},
		{"a number for a change", changesBody("1"), CodeInvalidRequest},
		{"one bad among good", changesBody(good, changeJSON("4", "true", "x")), CodeMalformedJSON},
		{"over 24 h ahead", changesBody(good, changeJSON("4", "true", fmt.Sprint(latest+1))), CodeInFuture},
		{"ahead, and a bad value", changesBody(changeJSON("4", "true", fmt.Sprint(latest+1)), changeJSON("x", "true", "1")), CodeMalformedJSON},
		{"ahead, and a bad day", changesBody(changeJSON("4", "true", fmt.Sprint(latest+1)), changeJSON("1000", "true", "1")), CodeInvalidRequest},
		{"beyond 2^53", changesBody(changeJSON("4", "true", "9007199254740993")), CodeInvalidRequest},
		{"unknown field", `{"changes":[` + good + `],"x":1}`, CodeUnknownField},
		{"unknown field in a change", changesBody(`{"day":1,"done":true,"changedAtEpochMs":5,"x":1}`), CodeUnknownField},
		{"wrong case", changesBody(`{"Day":1,"done":true,"changedAtEpochMs":5}`), CodeUnknownField},
		{"repeated field", changesBody(`{"day":1,"day":1,"done":true,"changedAtEpochMs":5}`), CodeRepeatedField},
		{"repeated list", `{"changes":[],"changes":[]}`, CodeRepeatedField},
		{"trailing data", changesBody(good) + "1", CodeMalformedJSON},
		{"cut short", `{"changes":[`, CodeMalformedJSON},
		{"empty", "", CodeMalformedJSON},
	} {
		got, err := ParseChanges([]byte(c.body), now)
		if code(t, err) != c.want || (err == nil) != (got != nil) {
			t.Errorf("%s: %v, want %q", c.name, err, c.want)
		}
	}
	got, err := ParseChanges([]byte(changesBody(good, changeJSON("2", "false", "7"))), now)
	if err != nil || !slices.Equal(got, []DayChange{{3, true, 5}, {2, false, 7}}) {
		t.Errorf("%v, %v", got, err)
	}
}

func TestParseClear(t *testing.T) {
	latest := now.Add(24 * time.Hour).UnixMilli()
	for body, want := range map[string]Code{
		`{"clearedAtEpochMs":0}`:                         "",
		fmt.Sprintf(`{"clearedAtEpochMs":%d}`, latest):   "",
		fmt.Sprintf(`{"clearedAtEpochMs":%d}`, latest+1): CodeInFuture,
		`{"clearedAtEpochMs":9007199254740993}`:          CodeInvalidRequest,
		`{"clearedAtEpochMs":-1}`:                        CodeInvalidRequest,
		`{"clearedAtEpochMs":1.0}`:                       CodeInvalidRequest,
		`{"clearedAtEpochMs":"1"}`:                       CodeInvalidRequest,
		`{"clearedAtEpochMs":null}`:                      CodeInvalidRequest,
		`{}`:                                             CodeInvalidRequest,
		`1`:                                              CodeInvalidRequest,
		`{"clearedAtEpochMs":1,"x":1}`:                   CodeUnknownField,
		`{"clearedAtEpochMs":1,"clearedAtEpochMs":1}`:    CodeRepeatedField,
		`{"clearedAtEpochMs":1}{}`:                       CodeMalformedJSON,
		``:                                               CodeMalformedJSON,
	} {
		if _, err := ParseClear([]byte(body), now); code(t, err) != want {
			t.Errorf("%s: %v, want %q", body, err, want)
		}
	}
	if at, err := ParseClear([]byte(`{"clearedAtEpochMs":7}`), now); at != 7 || err != nil {
		t.Errorf("%d, %v", at, err)
	}
}

func TestParseChangesExample(t *testing.T) {
	body, err := os.ReadFile("../../../docs/examples/progress-changes.json")
	if err != nil {
		t.Fatal(err)
	}
	got, err := ParseChanges(body, now)
	want := []DayChange{{3, true, 1767003900000}, {4, true, 1767003900000}, {5, false, 1767004000000}}
	if err != nil || !slices.Equal(got, want) {
		t.Errorf("%v, %v", got, err)
	}
}
