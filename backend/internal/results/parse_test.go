package results

import (
	"math/big"
	"math/rand/v2"
	"slices"
	"strconv"
	"strings"
	"testing"
)

func TestWholeRequestRefused(t *testing.T) {
	r, e := goodResult("r1"), goodExercise()
	good := r.json()
	bad := r.with("activeSeconds", "-1").json()
	inResult := func(extra string) string { return body(strings.Replace(good, "{", "{"+extra+",", 1)) }
	inExercise := func(extra string) string {
		return body(r.with("exercises", list(strings.Replace(e.json(), "{", "{"+extra+",", 1))).json())
	}
	deep := func(n int) string { return strings.Repeat("[", n) + strings.Repeat("]", n) }
	many := func(n int, last string) string { return body(append(repeat(good, n-1), last)...) }

	cases := map[string]struct {
		body string
		code Code
	}{
		"unknown top":             {`{"results":[],"x":1}`, CodeUnknownField},
		"unknown top first":       {`{"x":1,"results":[]}`, CodeUnknownField},
		"wrong case top":          {`{"Results":[]}`, CodeUnknownField},
		"unknown in result":       {inResult(`"x":1`), CodeUnknownField},
		"wrong case in result":    {body(strings.Replace(good, "resultId", "resultID", 1)), CodeUnknownField},
		"unknown in exercise":     {inExercise(`"x":1`), CodeUnknownField},
		"wrong case in exercise":  {inExercise(`"Skipped":false`), CodeUnknownField},
		"unknown after bad":       {body(bad, `{"x":1}`), CodeUnknownField},
		"repeated top":            {`{"results":[],"results":[]}`, CodeRepeatedField},
		"repeated top escaped":    {`{"results":[],"result\u0073":[]}`, CodeRepeatedField},
		"repeated in result":      {inResult(`"resultId":"r2"`), CodeRepeatedField},
		"repeated result escaped": {inResult(`"result\u0049d":"r2"`), CodeRepeatedField},
		"repeated in exercise":    {inExercise(`"skipped":true`), CodeRepeatedField},
		"repeated ex escaped":     {inExercise(`"exercise\u0049d":"e2"`), CodeRepeatedField},
		"repeated in skipped id":  {body(r.with("sessionId", `{"a":1,"a":2}`).json()), CodeRepeatedField},
		"repeated in skipped num": {body(r.with("activeSeconds", `[{"a":1,"a":2}]`).json()), CodeRepeatedField},
		"repeated in non-object":  {body(`[{"a":1,"a":2}]`), CodeRepeatedField},
		"repeated in results obj": {`{"results":{"a":1,"a":2}}`, CodeRepeatedField},
		"repeated after bad":      {body(bad, `{"resultId":1,"resultId":1}`), CodeRepeatedField},

		"empty":                 {"", CodeMalformedJSON},
		"spaces":                {"  \n", CodeMalformedJSON},
		"BOM":                   {"\ufeff" + body(good), CodeMalformedJSON},
		"truncated":             {`{"results":[` + good, CodeMalformedJSON},
		"truncated after bad":   {`{"results":[` + bad + `,`, CodeMalformedJSON},
		"truncated at limit":    {`{"results":[` + strings.Join(repeat(good, 50), ",") + ",", CodeMalformedJSON},
		"trailing comma":        {`{"results":[` + good + `,]}`, CodeMalformedJSON},
		"trailing value":        {body(good) + "{}", CodeMalformedJSON},
		"trailing junk":         {body(good) + "x", CodeMalformedJSON},
		"trailing brace":        {body(good) + "}", CodeMalformedJSON},
		"invalid UTF-8 value":   {body(r.with("sessionId", "\"s\xff\"").json()), CodeMalformedJSON},
		"invalid UTF-8 name":    {"{\"\xff\":1}", CodeMalformedJSON},
		"invalid UTF-8 skipped": {body(r.with("completed", "[\"\xc0\xaf\"]").json()), CodeMalformedJSON},
		"lone surrogate":        {body(r.with("sessionId", `"\ud800"`).json()), CodeMalformedJSON},
		"leading zero":          {body(r.with("activeSeconds", "01").json()), CodeMalformedJSON},
		"deep top":              {deep(100_000), CodeMalformedJSON},
		"deep unclosed":         {`{"results":` + strings.Repeat("[", 100_000), CodeMalformedJSON},
		"deep in skipped":       {body(r.with("sessionId", deep(100_000)).json()), CodeMalformedJSON},

		"top array":           {`[]`, CodeInvalidRequest},
		"top bare results":    {list(good), CodeInvalidRequest},
		"top string":          {`"results"`, CodeInvalidRequest},
		"top null":            {`null`, CodeInvalidRequest},
		"no results":          {`{}`, CodeInvalidRequest},
		"results null":        {`{"results":null}`, CodeInvalidRequest},
		"results object":      {`{"results":{}}`, CodeInvalidRequest},
		"results number":      {`{"results":1}`, CodeInvalidRequest},
		"51 results":          {many(51, good), CodeTooManyResults},
		"51, last not object": {many(51, `1`), CodeTooManyResults},
		"51, first bad":       {body(append([]string{bad}, repeat(good, 50)...)...), CodeTooManyResults},
		"51 non-objects":      {body(repeat(`null`, 51)...), CodeTooManyResults},
	}
	for name, c := range cases {
		t.Run(name, func(t *testing.T) { wantCode(t, c.body, c.code) })
	}
}

func TestResultCount(t *testing.T) {
	for _, n := range []int{0, 1, MaxResults} {
		if got := len(mustParse(t, body(repeat(goodResult("r1").json(), n)...))); got != n {
			t.Errorf("%d results: got %d", n, got)
		}
	}
	if MaxResults != 50 || MaxExercises != 100 || MaxIDLength != 64 || MaxActiveSeconds != 86400 || MaxInteger != 9007199254740992 {
		t.Error("contract limits changed")
	}
	// Surrounding whitespace is not trailing data; escaped names that are not repeats are accepted.
	mustParse(t, " \n"+body()+"\r\n\t ")
	b := mustParse(t, strings.Replace(body(goodResult("r1").json()), "resultId", `result\u0049d`, 1))
	if b[0].Rejection != nil || b[0].Result.ResultID != "r1" {
		t.Errorf("escaped name: %+v", b[0])
	}
}

var resultReasons = map[string]Reason{
	"resultId": ReasonInvalidResultID, "sessionId": ReasonInvalidSessionID,
	"programmeId": ReasonInvalidProgrammeID, "startedAtEpochMs": ReasonInvalidStartedAt,
	"finishedAtEpochMs": ReasonInvalidFinishedAt, "activeSeconds": ReasonInvalidActiveSeconds,
	"completed": ReasonInvalidCompleted, "activity": ReasonInvalidActivity, "exercises": ReasonInvalidExercises,
}

// wrong lists values of the wrong type for each kind of field.
var wrong = map[string][]string{
	"id":   {"null", "1", "true", "{}", `["r1"]`},
	"int":  {"null", `"5"`, "true", "{}", "[5]"},
	"bool": {"null", `"true"`, "0", "1", "{}", "[true]"},
	"list": {"null", `"x"`, "0", "false", "{}"},
	"activity": {"null", "1", "true", "{}", `["training"]`, `""`, `"Training"`, `"TRAINING"`, `"post-run"`, `"postRun"`,
		`"Post_run"`, `"post_run "`, `" training"`, `"training\u0000"`, `"other"`, `"trainingpost_run"`},
}

func kind(name string) string {
	switch {
	case strings.HasSuffix(name, "Id"):
		return "id"
	case name == "completed" || name == "skipped":
		return "bool"
	case name == "exercises":
		return "list"
	case name == "activity":
		return "activity"
	}
	return "int"
}

func TestMissingAndWrongType(t *testing.T) {
	r := goodResult("r1")
	for _, f := range r {
		id := "r1"
		if f.name == "resultId" {
			id = ""
		}
		bad := append([]string{""}, wrong[kind(f.name)]...)
		if f.name == "activity" {
			bad = bad[1:] // it may be absent: TestActivity
		}
		for _, raw := range bad {
			t.Run(f.name+"="+raw, func(t *testing.T) {
				checkOne(t, r.with(f.name, raw).json(), resultReasons[f.name], id)
			})
		}
	}
	for _, f := range goodExercise() {
		for _, raw := range append([]string{""}, wrong[kind(f.name)]...) {
			t.Run("exercise "+f.name+"="+raw, func(t *testing.T) {
				// A good exercise after the bad one must not hide it.
				ex := list(goodExercise().with(f.name, raw).json(), goodExercise().json())
				checkOne(t, r.with("exercises", ex).json(), ReasonInvalidExercise, "r1")
			})
		}
	}
	for _, raw := range []string{"null", "1", `"x"`, "true", "[]", "{}"} {
		t.Run("exercise element "+raw, func(t *testing.T) {
			checkOne(t, r.with("exercises", list(goodExercise().json(), raw)).json(), ReasonInvalidExercise, "r1")
		})
		if raw != "{}" {
			t.Run("result element "+raw, func(t *testing.T) { checkOne(t, raw, ReasonInvalidResult, "") })
		}
	}
	t.Run("empty object", func(t *testing.T) { checkOne(t, "{}", ReasonInvalidResultID, "") })
	t.Run("no exercises", func(t *testing.T) {
		empty := r.with("exercises", "[]").json()
		checkOne(t, empty, "", "r1")
		if got := mustJSON(t, mustParse(t, body(empty))[0].Result); !strings.Contains(got, `"exercises":[]`) {
			t.Errorf("marshals as %s", got)
		}
	})
}

func TestActivity(t *testing.T) {
	r := goodResult("r1")
	for raw, want := range map[string]Activity{"": ActivityTraining, `"training"`: ActivityTraining,
		`"post_run"`: ActivityPostRun, `"post\u005frun"`: ActivityPostRun} {
		b := mustParse(t, body(r.with("activity", raw).json()))
		if b[0].Rejection != nil || b[0].Result.Activity != want {
			t.Errorf("%s: %+v, %+v", raw, b[0].Result, b[0].Rejection)
		}
	}
	// A field name in another case is unknown, and a repeat refuses the request, as for any field.
	wantCode(t, body(append(r.with("activity", ""), field{"Activity", `"training"`}).json()), CodeUnknownField)
	wantCode(t, body(append(r, field{"activity", `"post_run"`}).json()), CodeRepeatedField)
}

// pastUint64 is 2^64, too large for any Go integer.
var pastUint64 = new(big.Int).Lsh(big.NewInt(1), 64).String()

func TestNumberLimits(t *testing.T) {
	huge := []string{"-0", "-1", "1.0", "1.5", "1e3", "1E3", strconv.FormatUint(1<<63, 10), pastUint64,
		strings.Repeat("9", 400)}
	r := goodResult("r1")
	check := func(subject string, reason Reason) {
		t.Helper()
		checkOne(t, subject, reason, "r1")
	}
	for _, name := range []string{"startedAtEpochMs", "finishedAtEpochMs", "activeSeconds"} {
		for _, raw := range huge {
			check(r.with(name, raw).json(), resultReasons[name])
		}
	}
	check(r.with("activeSeconds", "0").json(), "")
	check(r.with("activeSeconds", "86400").json(), "")
	check(r.with("activeSeconds", "86401").json(), ReasonInvalidActiveSeconds)

	for name, limit := range map[string]int64{"setsCompleted": 1000, "repsCompleted": 100_000, "workSeconds": 86400} {
		ex := func(raw string) string {
			return r.with("exercises", list(goodExercise().with(name, raw).json())).json()
		}
		check(ex("0"), "")
		check(ex(itoa(limit)), "")
		check(ex(itoa(limit+1)), ReasonInvalidExercise)
		for _, raw := range huge {
			check(ex(raw), ReasonInvalidExercise)
		}
	}
}

func TestIDs(t *testing.T) {
	valid := []string{"a", strings.Repeat("a", 64), ".", "_", ":", "-", "azAZ09._:-"}
	invalid := []string{"", strings.Repeat("a", 65), "a b", "a/b", "a+b", "a@b", "a#b", "a,b", "é", "ａ",
		`a\n`, `a\u0000`, `\u00e9`, `a\"b`, `a\\b`, "a*", "a`", "a{", "a["}
	r := goodResult("r1")
	for _, name := range []string{"resultId", "sessionId", "programmeId", "exerciseId"} {
		subject := func(id string) string {
			if name == "exerciseId" {
				return r.with("exercises", list(goodExercise().with(name, `"`+id+`"`).json())).json()
			}
			return r.with(name, `"`+id+`"`).json()
		}
		for _, id := range valid {
			want := "r1"
			if name == "resultId" {
				want = id
			}
			t.Run(name+" valid "+id, func(t *testing.T) { checkOne(t, subject(id), "", want) })
		}
		for _, id := range invalid {
			reason, echo := resultReasons[name], "r1"
			switch name {
			case "resultId":
				echo = "" // never echoed
			case "exerciseId":
				reason = ReasonInvalidExercise
			}
			t.Run(name+" invalid "+id, func(t *testing.T) { checkOne(t, subject(id), reason, echo) })
		}
	}
	// The length limit applies to the decoded value.
	checkOne(t, r.with("resultId", `"`+strings.Repeat(`\u0061`, 64)+`"`).json(), "", strings.Repeat("a", 64))
}

func TestTimeRules(t *testing.T) {
	cases := []struct {
		started, finished int64
		reason            Reason
	}{
		{0, 0, ""},
		{2000, 2000, ""},
		{2001, 2000, ReasonFinishedBeforeStarted},
		{0, latestMs, ""},
		{0, latestMs + 1, ReasonInFuture},
		{latestMs, latestMs, ""},
		{latestMs + 1, latestMs + 1, ReasonInFuture},
		{latestMs + 1, latestMs, ReasonFinishedBeforeStarted},
		{MaxInteger, MaxInteger, ReasonInFuture},
		{MaxInteger, 0, ReasonFinishedBeforeStarted},
		{MaxInteger + 1, MaxInteger, ReasonInvalidStartedAt},
		{MaxInteger, MaxInteger + 1, ReasonInvalidFinishedAt},
	}
	for _, c := range cases {
		r := goodResult("r1").with("startedAtEpochMs", itoa(c.started)).with("finishedAtEpochMs", itoa(c.finished))
		checkOne(t, r.json(), c.reason, "r1")
	}
	for _, name := range []string{"startedAtEpochMs", "finishedAtEpochMs"} {
		checkOne(t, goodResult("r1").with(name, pastUint64).json(), resultReasons[name], "r1")
	}
	if latestMs != now.UnixMilli()+86_400_000 {
		t.Errorf("skew = %d ms", latestMs-now.UnixMilli())
	}
}

func TestExerciseCount(t *testing.T) {
	ex := goodExercise().json()
	with := func(items []string) string { return goodResult("r1").with("exercises", list(items...)).json() }
	full := mustParse(t, body(with(repeat(ex, 100))))
	if full[0].Rejection != nil || len(full[0].Result.Exercises) != 100 {
		t.Fatalf("100 exercises: %+v", full[0].Rejection)
	}
	checkOne(t, with(repeat(ex, 101)), ReasonTooManyExercises, "r1")
	checkOne(t, with(repeat(ex, 500)), ReasonTooManyExercises, "r1")
	checkOne(t, with(append(repeat(ex, 100), `null`)), ReasonTooManyExercises, "r1")
	checkOne(t, with(append(repeat(ex, 99), `null`)), ReasonInvalidExercise, "r1")
	// Entries past the limit are still checked for names.
	wantCode(t, body(with(append(repeat(ex, 101), `{"x":1}`))), CodeUnknownField)
	wantCode(t, body(with(append(repeat(ex, 101), `{"skipped":1,"skipped":1}`))), CodeRepeatedField)
}

func TestReasonPrecedence(t *testing.T) {
	ex := goodExercise().json()
	r := goodResult("r1")
	for _, name := range []string{"resultId", "sessionId", "programmeId", "startedAtEpochMs",
		"finishedAtEpochMs", "activeSeconds", "completed", "activity", "exercises"} {
		r = r.with(name, "null")
	}
	future := itoa(latestMs + 1)
	// Each step checks the current reason, then repairs just that problem.
	steps := []struct {
		reason    Reason
		name, fix string
	}{
		{ReasonInvalidResultID, "resultId", `"r1"`},
		{ReasonInvalidSessionID, "sessionId", `"s1"`},
		{ReasonInvalidProgrammeID, "programmeId", `"p1"`},
		// Both times are far in the future and out of order once valid.
		{ReasonInvalidStartedAt, "startedAtEpochMs", itoa(latestMs + 2)},
		{ReasonInvalidFinishedAt, "finishedAtEpochMs", future},
		{ReasonInvalidActiveSeconds, "activeSeconds", "1"},
		{ReasonInvalidCompleted, "completed", "false"},
		{ReasonInvalidActivity, "activity", `"training"`},
		{ReasonInvalidExercises, "exercises", list(append([]string{"null"}, repeat(ex, 100)...)...)},
		{ReasonTooManyExercises, "exercises", list("null", ex)},
		{ReasonInvalidExercise, "exercises", list(ex)},
		{ReasonFinishedBeforeStarted, "startedAtEpochMs", "0"},
		{ReasonInFuture, "finishedAtEpochMs", "1"},
	}
	rng := rand.New(rand.NewPCG(1, 2))
	for _, s := range steps {
		id := "r1"
		if s.reason == ReasonInvalidResultID {
			id = ""
		}
		shuffled := slices.Clone(r)
		for range 20 {
			checkOne(t, shuffled.json(), s.reason, id)
			rng.Shuffle(len(shuffled), func(i, j int) { shuffled[i], shuffled[j] = shuffled[j], shuffled[i] })
		}
		r = r.with(s.name, s.fix)
	}
	checkOne(t, r.json(), "", "r1")
}
