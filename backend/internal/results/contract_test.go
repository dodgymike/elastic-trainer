package results

import (
	"context"
	"encoding/json"
	"maps"
	"reflect"
	"slices"
	"strconv"
	"strings"
	"testing"
	"time"
)

// Copied from the app's ResultExport.UPLOAD_FIELDS and EXERCISE_UPLOAD_FIELDS.
var (
	uploadFields = []string{"sessionId", "programmeId", "startedAtEpochMs", "finishedAtEpochMs",
		"activeSeconds", "completed", "exercises"}
	exerciseUploadFields = []string{"exerciseId", "setsCompleted", "repsCompleted", "workSeconds", "skipped"}
)

func TestJSONFieldsEqualKeepList(t *testing.T) {
	names := func(v any) []string {
		typ := reflect.TypeOf(v)
		var out []string
		for i := range typ.NumField() {
			out = append(out, typ.Field(i).Tag.Get("json"))
		}
		slices.Sort(out)
		return out
	}
	sorted := func(s []string) []string { s = slices.Clone(s); slices.Sort(s); return s }
	if got, want := names(Result{}), sorted(append(slices.Clone(uploadFields), "resultId")); !slices.Equal(got, want) {
		t.Errorf("Result fields = %v, want %v", got, want)
	}
	if got, want := names(Exercise{}), sorted(exerciseUploadFields); !slices.Equal(got, want) {
		t.Errorf("Exercise fields = %v, want %v", got, want)
	}
}

// The fixture can be replaced by any bare array in the app's current export shape, without resultId:
// its values, ids and length are not assumed.
// Synthetic data only: never a real export, as this repo is public.
func TestAppExport(t *testing.T) {
	export := appExport(t)
	wantCode(t, string(export), CodeInvalidRequest) // the bare array, as exported today

	var entries []json.RawMessage
	if err := json.Unmarshal(export, &entries); err != nil {
		t.Fatal(err)
	}
	if len(entries) == 0 {
		t.Fatal("fixture has no results")
	}
	var wrapped, ids []string
	var newest int64
	for i, raw := range entries {
		var keys map[string]any
		if err := json.Unmarshal(raw, &keys); err != nil {
			t.Fatal(err)
		}
		if got, want := slices.Sorted(maps.Keys(keys)), slices.Sorted(slices.Values(uploadFields)); !slices.Equal(got, want) {
			t.Fatalf("fixture entry %d fields = %v", i, got)
		}
		var times Result
		if err := json.Unmarshal(raw, &times); err != nil {
			t.Fatal(err)
		}
		newest = max(newest, times.FinishedAtEpochMs)
		// Only resultId is added; the app's bytes are otherwise untouched.
		ids = append(ids, "r"+strconv.Itoa(i+1))
		wrapped = append(wrapped, `{"resultId":"`+ids[i]+`",`+strings.TrimPrefix(string(raw), "{"))
	}
	// Equal as JSON values, whatever the export's spacing and field order.
	same := func(r Result, sent string) {
		t.Helper()
		var got, want any
		if err := json.Unmarshal([]byte(mustJSON(t, r)), &got); err != nil {
			t.Fatal(err)
		}
		if err := json.Unmarshal([]byte(sent), &want); err != nil {
			t.Fatal(err)
		}
		if !reflect.DeepEqual(got, want) {
			t.Errorf("result = %v\nwant %v", got, want)
		}
	}

	store := newFakeStore(t)
	var accepted []string
	for chunk := range slices.Chunk(wrapped, MaxResults) {
		// Received as the newest result finishes, so no fixture date is in the future.
		batch, err := Parse([]byte(body(chunk...)), time.UnixMilli(newest))
		if err != nil || len(batch) != len(chunk) {
			t.Fatalf("Parse: %d of %d entries, %v", len(batch), len(chunk), err)
		}
		for i, e := range batch {
			if e.Rejection != nil {
				t.Fatalf("entry rejected: %+v", e.Rejection)
			}
			same(e.Result, chunk[i])
		}
		resp, err := Upload(context.Background(), store, "u1", now, batch)
		if err != nil || len(resp.Duplicate) != 0 || len(resp.Rejected) != 0 {
			t.Fatalf("Upload: %+v, %v", resp, err)
		}
		accepted = append(accepted, resp.Accepted...)
	}
	if !slices.Equal(accepted, ids) || len(store.stored) != len(ids) {
		t.Fatalf("accepted %v, %d stored, want %v", accepted, len(store.stored), ids)
	}
	for i, id := range ids {
		same(store.stored[id], wrapped[i])
	}
}
