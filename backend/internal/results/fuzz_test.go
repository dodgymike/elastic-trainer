package results

import (
	"errors"
	"reflect"
	"slices"
	"strings"
	"testing"
)

func FuzzParse(f *testing.F) {
	export := appExport(f)
	good := goodResult("r1")
	for _, seed := range []string{
		"", "{}", "[]", `{"results":[]}`, string(export), body(good.json()), body(good.json(), "null", "{}"),
		body(good.with("activeSeconds", "1e3").with("resultId", `"a b"`).json()),
		body(good.with("activity", `"Training"`).json()), body(good.with("activity", "").json()),
		body(good.with("exercises", `[{},1]`).json()), body(good.with("exercises", "[]").json()),
		`{"results":[{"resultId":"a","result\u0049d":"a"}]}`,
		body(repeat("1", 51)...), "\ufeff{}", "{\"\xff\":1}",
	} {
		f.Add([]byte(seed))
	}
	codes := []Code{CodeMalformedJSON, CodeUnknownField, CodeRepeatedField, CodeTooManyResults, CodeInvalidRequest}
	reasons := []Reason{ReasonInvalidResult, ReasonInvalidResultID, ReasonInvalidSessionID, ReasonInvalidProgrammeID,
		ReasonInvalidStartedAt, ReasonInvalidFinishedAt, ReasonInvalidActiveSeconds, ReasonInvalidCompleted,
		ReasonInvalidActivity, ReasonInvalidExercises, ReasonTooManyExercises, ReasonInvalidExercise, ReasonFinishedBeforeStarted, ReasonInFuture}
	wellFormed := func(id string) bool {
		return len(id) >= 1 && len(id) <= 64 && strings.Trim(id,
			"abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789._:-") == ""
	}
	f.Fuzz(func(t *testing.T, data []byte) {
		batch, err := Parse(data, now)
		if err != nil {
			var re *RequestError
			if !errors.As(err, &re) || !slices.Contains(codes, re.Code) || batch != nil {
				t.Fatalf("bad error %v (%d entries)", err, len(batch))
			}
			return
		}
		if len(batch) > 50 {
			t.Fatalf("%d entries", len(batch))
		}
		for _, e := range batch {
			if r := e.Rejection; r != nil {
				if !slices.Contains(reasons, r.Reason) || (r.ResultID != "" && !wellFormed(r.ResultID)) {
					t.Fatalf("bad rejection %+v", r)
				}
				continue
			}
			again, err := Parse([]byte(body(mustJSON(t, e.Result))), now)
			if err != nil || len(again) != 1 || again[0].Rejection != nil || !reflect.DeepEqual(again[0].Result, e.Result) {
				t.Fatalf("round trip of %+v: %+v, %v", e.Result, again, err)
			}
		}
	})
}
