package results

import (
	"context"
	"encoding/json"
	"maps"
	"reflect"
	"slices"
	"testing"
	"time"
)

// aheadOfApp is the approved field that the server takes and the app does not send yet. Once the app sends it, add
// it to uploadFields and remove this.
const aheadOfApp = "activity"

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
	if got, want := names(Result{}), sorted(append(slices.Clone(uploadFields), "resultId", aheadOfApp)); !slices.Equal(got, want) {
		t.Errorf("Result fields = %v, want %v", got, want)
	}
	if got, want := names(Exercise{}), sorted(exerciseUploadFields); !slices.Equal(got, want) {
		t.Errorf("Exercise fields = %v, want %v", got, want)
	}
}

// The fixture is shared with the app; its values, ids and length are not assumed.
// Synthetic data only: never a real export, as this repo is public.
func TestAppExport(t *testing.T) {
	export := appExport(t)
	var request struct {
		Results []json.RawMessage `json:"results"`
	}
	if err := json.Unmarshal(export, &request); err != nil {
		t.Fatal(err)
	}
	if len(request.Results) == 0 || len(request.Results) > MaxResults {
		t.Fatalf("fixture has %d results", len(request.Results))
	}
	keys := func(v map[string]any) []string { return slices.Sorted(maps.Keys(v)) }
	sorted := func(s []string) []string { return slices.Sorted(slices.Values(s)) }
	var ids []string
	var newest int64
	for i, raw := range request.Results {
		var entry map[string]any
		if err := json.Unmarshal(raw, &entry); err != nil {
			t.Fatal(err)
		}
		if got, want := keys(entry), sorted(append(slices.Clone(uploadFields), "resultId")); !slices.Equal(got, want) {
			t.Fatalf("fixture entry %d fields = %v", i, got)
		}
		exercises, _ := entry["exercises"].([]any)
		for _, e := range exercises {
			exercise, _ := e.(map[string]any)
			if got := keys(exercise); !slices.Equal(got, sorted(exerciseUploadFields)) {
				t.Fatalf("fixture entry %d exercise fields = %v", i, got)
			}
		}
		var r Result
		if err := json.Unmarshal(raw, &r); err != nil {
			t.Fatal(err)
		}
		newest = max(newest, r.FinishedAtEpochMs)
		ids = append(ids, r.ResultID)
	}
	// Equal as JSON values, whatever the fixture's spacing and field order, with the activity a result has
	// when none is sent.
	same := func(r Result, sent json.RawMessage) {
		t.Helper()
		var got any
		var want map[string]any
		if err := json.Unmarshal([]byte(mustJSON(t, r)), &got); err != nil {
			t.Fatal(err)
		}
		if err := json.Unmarshal(sent, &want); err != nil {
			t.Fatal(err)
		}
		want[aheadOfApp] = "training"
		if !reflect.DeepEqual(got, any(want)) {
			t.Errorf("result = %v\nwant %v", got, want)
		}
	}

	// Received as the newest result finishes, so no fixture date is in the future.
	batch, err := Parse(export, time.UnixMilli(newest))
	if err != nil || len(batch) != len(ids) {
		t.Fatalf("Parse: %d of %d entries, %v", len(batch), len(ids), err)
	}
	for i, e := range batch {
		if e.Rejection != nil {
			t.Fatalf("entry rejected: %+v", e.Rejection)
		}
		same(e.Result, request.Results[i])
	}
	store := newFakeStore(t)
	resp, err := Upload(context.Background(), store, "u1", now, batch)
	if err != nil || len(resp.Duplicate) != 0 || len(resp.Rejected) != 0 {
		t.Fatalf("Upload: %+v, %v", resp, err)
	}
	if !slices.Equal(resp.Accepted, ids) || len(store.stored) != len(ids) {
		t.Fatalf("accepted %v, %d stored, want %v", resp.Accepted, len(store.stored), ids)
	}
	for i, id := range ids {
		same(store.stored[id], request.Results[i])
	}
}
