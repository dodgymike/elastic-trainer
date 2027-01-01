package pgstore

import (
	"context"
	"encoding/json"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
)

// MaxPage is the most results ListResults returns at once.
const MaxPage = 500

// The Data API refuses a reply over 1 MiB. A page stops before its rows are estimated at maxPageBytes: each counts
// pageRowBytes for everything but its exercises (three ids of 64, five numbers, and the reply's JSON around ten
// columns), and 5/4 of the exercises' text, whose quotes the reply escapes. Both are more than a row can take.
const (
	maxPageBytes = 900_000
	pageRowBytes = 512
)

// ResultQuery selects a page of an account's results, newest start first and then by id.
type ResultQuery struct {
	Activity string // "training", "post_run", or "" for both
	Since    int64  // the earliest start, in epoch milliseconds
	After    *ResultPosition
	Limit    int // 1 to MaxPage
}

// ResultPosition is a result's place in that order. A page after it does not need the result to exist.
type ResultPosition struct {
	StartedAtEpochMs int64
	ResultID         string
}

// "page" reads one row more than asked for, in the order of the index results_started, so that the last column can
// say whether any are left. "size" adds up the rows' sizes; the first is returned whatever its size.
const sqlListResults = `WITH page AS (
    SELECT r.id, r.session_id, r.programme_id, r.started_at_epoch_ms, r.finished_at_epoch_ms, r.active_seconds,
        r.completed, r.activity, CAST(r.exercises AS text) AS exercises
    FROM trainer.results AS r
    WHERE r.user_id = CAST(:user AS text) AND r.started_at_epoch_ms >= CAST(:since AS bigint)
        AND r.started_at_epoch_ms <= CAST(:after_start AS bigint)
        AND (r.started_at_epoch_ms < CAST(:after_start AS bigint) OR r.id > CAST(:after_id AS text))
        AND (CAST(:activity AS text) = '' OR r.activity = CAST(:activity AS text))
    ORDER BY r.started_at_epoch_ms DESC, r.id LIMIT CAST(:limit AS bigint) + 1
), sized AS (
    SELECT page.*, pg_catalog.row_number() OVER w AS n, pg_catalog.count(*) OVER () AS total,
        pg_catalog.sum(CAST(:row_bytes AS bigint) + pg_catalog.octet_length(page.exercises) * 5 / 4) OVER w AS size
    FROM page WINDOW w AS (ORDER BY page.started_at_epoch_ms DESC, page.id ROWS UNBOUNDED PRECEDING)
)
SELECT CAST(id AS text), CAST(session_id AS text), CAST(programme_id AS text), CAST(started_at_epoch_ms AS bigint),
    CAST(finished_at_epoch_ms AS bigint), CAST(active_seconds AS bigint), CAST(completed AS boolean),
    CAST(activity AS text), CAST(exercises AS text), CAST(n < total AS boolean)
FROM sized WHERE n <= CAST(:limit AS bigint) AND (n = 1 OR size <= CAST(:max_bytes AS bigint)) ORDER BY n`

// ListResults returns a page of an account's results and whether there are more. A page can be shorter than its
// limit although there are more, because its size is bounded too. An unknown user has none.
// userID must come from a live session.
func (s *Store) ListResults(ctx context.Context, userID string, q ResultQuery) (results []Result, more bool, err error) {
	const op = "ListResults"
	after := ResultPosition{StartedAtEpochMs: maxEpochMs} // before the first: every id is after ""
	if q.After != nil {
		after = *q.After
		if !validResultID(after.ResultID) {
			return nil, false, ErrInvalid
		}
	}
	if !validID(userID) || !within(q.Since, maxEpochMs) || !within(after.StartedAtEpochMs, maxEpochMs) ||
		q.Limit < 1 || q.Limit > MaxPage || q.Activity != "" && q.Activity != "training" && q.Activity != "post_run" {
		return nil, false, ErrInvalid
	}
	rows, err := s.query(ctx, op, sqlListResults, db.Args{
		"user": userID, "since": q.Since, "activity": q.Activity, "limit": int64(q.Limit),
		"after_start": after.StartedAtEpochMs, "after_id": after.ResultID,
		"row_bytes": int64(pageRowBytes), "max_bytes": int64(maxPageBytes),
	})
	if err != nil {
		return nil, false, err
	}
	results = make([]Result, len(rows))
	for i, row := range rows {
		var ok bool
		if results[i], more, ok = readResult(row); !ok {
			return nil, false, malformed(op)
		}
	}
	return results, more, nil
}

func readResult(row db.Row) (r Result, more, ok bool) {
	var oks [10]bool
	var exercises string
	r.ResultID, oks[0] = row.Text(0)
	r.SessionID, oks[1] = row.Text(1)
	r.ProgrammeID, oks[2] = row.Text(2)
	r.StartedAtEpochMs, oks[3] = row.Int(3)
	r.FinishedAtEpochMs, oks[4] = row.Int(4)
	r.ActiveSeconds, oks[5] = row.Int(5)
	r.Completed, oks[6] = row.Bool(6)
	r.Activity, oks[7] = row.Text(7)
	exercises, oks[8] = row.Text(8)
	more, oks[9] = row.Bool(9)
	var list []jsonExercise
	if oks != [10]bool{true, true, true, true, true, true, true, true, true, true} ||
		json.Unmarshal([]byte(exercises), &list) != nil {
		return Result{}, false, false
	}
	r.Exercises = make([]Exercise, len(list))
	for i, e := range list {
		r.Exercises[i] = Exercise(e)
	}
	return r, more, true
}
