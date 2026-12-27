package pgstore

import (
	"context"
	"encoding/json"
	"slices"
	"strings"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
)

// Result is one uploaded result.
type Result struct {
	ResultID          string
	SessionID         string
	ProgrammeID       string
	StartedAtEpochMs  int64
	FinishedAtEpochMs int64
	ActiveSeconds     int64
	Completed         bool
	Activity          string // "training" or "post_run"
	Exercises         []Exercise
}

// Exercise is one entry in a Result.
type Exercise struct {
	ExerciseID    string
	SetsCompleted int64
	RepsCompleted int64
	WorkSeconds   int64
	Skipped       bool
}

// The limits of package results, repeated as constraints in the schema.
const (
	maxResults       = 50
	maxExercises     = 100
	maxIDLen         = 64
	maxActiveSeconds = 24 * 60 * 60
	maxWorkSeconds   = 24 * 60 * 60
	maxSetsCompleted = 1000
	maxRepsCompleted = 100_000
	maxEpochMs       = 1 << 53
	idChars          = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789._:-"
)

const (
	// MaxStoredResults is the most results one account holds.
	MaxStoredResults = 5000
	// MaxDailyResults is the most results stored for one account in any 24 hours.
	MaxDailyResults = 500

	dailyWindow = 24 * time.Hour
)

// "old" holds the stored rows with these ids. One that equals this call's in every column, received_at
// included, is its own earlier write and counts as written. Any other means nothing is inserted.
// "taken" adds the ids that another upload committed while this statement ran, which DO NOTHING skips.
//
// "fresh" numbers the ids not stored yet in the order sent, "kept" counts the account's rows and "gate" decides:
// "room" is how many of them the account can hold. If those would exceed the day's limit, "late" refuses all of
// the fresh ones; otherwise those go in. An account that is full is never "late". With nothing fresh nothing is
// counted, and so nothing is refused.
//
// The limits are approximate when several uploads of one account arrive at once.
const sqlPutNew = `WITH u AS (
    SELECT id FROM trainer.users WHERE id = CAST(:user AS text) FOR KEY SHARE
), b AS (
    SELECT * FROM pg_catalog.jsonb_to_recordset(CAST(CAST(:batch AS text) AS jsonb)) AS x(
        pos bigint, id text, session_id text, programme_id text, started bigint, finished bigint,
        active_seconds bigint, completed boolean, activity text, exercises jsonb)
), old AS (
    SELECT r.id, (r.session_id = b.session_id AND r.programme_id = b.programme_id
        AND r.started_at_epoch_ms = b.started AND r.finished_at_epoch_ms = b.finished
        AND r.active_seconds = b.active_seconds AND r.completed = b.completed AND r.activity = b.activity AND r.exercises = b.exercises
        AND r.received_at = pg_catalog.to_timestamp(CAST(:received AS bigint))) AS same
    FROM b JOIN trainer.results AS r ON r.user_id = CAST(:user AS text) AND r.id = b.id
), fresh AS (
    SELECT b.*, pg_catalog.row_number() OVER (ORDER BY b.pos) AS n FROM b
    WHERE NOT EXISTS (SELECT 1 FROM old WHERE NOT old.same) AND NOT EXISTS (SELECT 1 FROM old WHERE old.id = b.id)
), kept AS (
    SELECT pg_catalog.count(*) AS total, pg_catalog.count(*) FILTER (WHERE r.received_at
        > pg_catalog.to_timestamp(CAST(:received AS bigint) - CAST(:window AS bigint))) AS recent
    FROM trainer.results AS r WHERE r.user_id = CAST(:user AS text) AND EXISTS (SELECT 1 FROM fresh)
), gate AS (
    SELECT g.room, g.recent + least(g.n, g.room) - CAST(:max_daily AS bigint) AS excess,
        g.room > 0 AND g.recent + least(g.n, g.room) > CAST(:max_daily AS bigint) AS late
    FROM (SELECT kept.recent, greatest(CAST(:max_total AS bigint) - kept.total, 0) AS room,
        (SELECT pg_catalog.count(*) FROM fresh) AS n FROM kept) AS g
), ins AS (
    INSERT INTO trainer.results (user_id, id, session_id, programme_id, started_at_epoch_ms,
        finished_at_epoch_ms, active_seconds, completed, activity, exercises, received_at)
    SELECT u.id, f.id, f.session_id, f.programme_id, f.started, f.finished,
        f.active_seconds, f.completed, f.activity, f.exercises, pg_catalog.to_timestamp(CAST(:received AS bigint))
    FROM u CROSS JOIN fresh AS f CROSS JOIN gate
    WHERE NOT gate.late AND f.n <= gate.room
    ORDER BY f.id
    ON CONFLICT (user_id, id) DO NOTHING
    RETURNING id
), taken AS (
    SELECT old.id FROM old WHERE NOT old.same
    UNION ALL
    SELECT f.id FROM fresh AS f CROSS JOIN gate
    WHERE NOT gate.late AND f.n <= gate.room AND f.id NOT IN (SELECT ins.id FROM ins)
), unfit AS (
    SELECT f.id FROM fresh AS f CROSS JOIN gate WHERE NOT gate.late AND f.n > gate.room
)
SELECT CAST((SELECT pg_catalog.count(*) FROM u) AS bigint),
    CAST((SELECT coalesce(pg_catalog.jsonb_agg(taken.id), pg_catalog.jsonb_build_array()) FROM taken) AS text),
    CAST((SELECT coalesce(pg_catalog.jsonb_agg(unfit.id), pg_catalog.jsonb_build_array()) FROM unfit) AS text),
    CAST((SELECT gate.late FROM gate) AS boolean),
    CAST((SELECT CASE WHEN gate.late THEN (SELECT extract(epoch FROM r.received_at) FROM trainer.results AS r
            WHERE r.user_id = CAST(:user AS text)
                AND r.received_at > pg_catalog.to_timestamp(CAST(:received AS bigint) - CAST(:window AS bigint))
            ORDER BY r.received_at OFFSET (SELECT greatest(gate.excess, 1) - 1 FROM gate) LIMIT 1)
        END FROM gate) AS bigint)`

type jsonResult struct {
	Pos           int            `json:"pos"`
	ID            string         `json:"id"`
	SessionID     string         `json:"session_id"`
	ProgrammeID   string         `json:"programme_id"`
	Started       int64          `json:"started"`
	Finished      int64          `json:"finished"`
	ActiveSeconds int64          `json:"active_seconds"`
	Completed     bool           `json:"completed"`
	Activity      string         `json:"activity"`
	Exercises     []jsonExercise `json:"exercises"`
}

// The stored form of an Exercise, with the app's names.
type jsonExercise struct {
	ExerciseID    string `json:"exerciseId"`
	SetsCompleted int64  `json:"setsCompleted"`
	RepsCompleted int64  `json:"repsCompleted"`
	WorkSeconds   int64  `json:"workSeconds"`
	Skipped       bool   `json:"skipped"`
}

func validResultID(id string) bool {
	return id != "" && len(id) <= maxIDLen && strings.Trim(id, idChars) == ""
}

func within(n, max int64) bool { return n >= 0 && n <= max }

// batchJSON checks 1 to 50 results with distinct ids against every constraint, and encodes them.
func batchJSON(results []Result) (string, bool) {
	if len(results) == 0 || len(results) > maxResults {
		return "", false
	}
	seen := map[string]bool{}
	batch := make([]jsonResult, len(results))
	for i, r := range results {
		if !validResultID(r.ResultID) || seen[r.ResultID] || !validResultID(r.SessionID) || !validResultID(r.ProgrammeID) ||
			!within(r.StartedAtEpochMs, maxEpochMs) || !within(r.FinishedAtEpochMs, maxEpochMs) ||
			r.FinishedAtEpochMs < r.StartedAtEpochMs || !within(r.ActiveSeconds, maxActiveSeconds) ||
			r.Activity != "training" && r.Activity != "post_run" || len(r.Exercises) > maxExercises {
			return "", false
		}
		seen[r.ResultID] = true
		exercises := make([]jsonExercise, len(r.Exercises))
		for j, e := range r.Exercises {
			if !validResultID(e.ExerciseID) || !within(e.SetsCompleted, maxSetsCompleted) ||
				!within(e.RepsCompleted, maxRepsCompleted) || !within(e.WorkSeconds, maxWorkSeconds) {
				return "", false
			}
			exercises[j] = jsonExercise(e)
		}
		batch[i] = jsonResult{
			Pos: i, ID: r.ResultID, SessionID: r.SessionID, ProgrammeID: r.ProgrammeID,
			Started: r.StartedAtEpochMs, Finished: r.FinishedAtEpochMs,
			ActiveSeconds: r.ActiveSeconds, Completed: r.Completed, Activity: r.Activity, Exercises: exercises,
		}
	}
	text, err := json.Marshal(batch)
	return string(text), err == nil
}

// PutNew stores 1 to 50 results with distinct ids for a user that exists, and never overwrites.
//
// No ids and a nil error: every result is stored. Ids and a nil error: those ids are already stored, and
// normally nothing was written. ErrUserNotActive takes precedence over ids, and ids over the limits.
// A *FullError names the results that did not fit; all the others are stored. A *DailyLimitError means that
// nothing was written. Results already stored never count as new, so repeating a call at a limit gives its
// first answer. After any other error the outcome is unknown.
//
// Only when another upload commits one of the same new ids while this statement runs can the rest of the
// batch be written and ids be returned. Calling again without them, with the same receivedAt, finds the
// rest as written, so the answers stay true. An overlapping retry of the same call can report its ids as existing.
//
// userID must come from a verified token.
func (s *Store) PutNew(ctx context.Context, userID string, receivedAt time.Time, results []Result) ([]string, error) {
	const op = "PutNew"
	batch, ok := batchJSON(results)
	if !ok || !validID(userID) || !validTime(receivedAt) {
		return nil, ErrInvalid
	}
	row, err := s.one(ctx, op, sqlPutNew, db.Args{
		"user": userID, "batch": batch, "received": receivedAt.Unix(), "window": int64(dailyWindow / time.Second),
		"max_total": s.maxStored, "max_daily": s.maxDaily,
	})
	if err != nil {
		return nil, err
	}
	users, ok := row.Int(0)
	if !ok {
		return nil, malformed(op)
	}
	existing, ok1 := idsIn(row, 1, results)
	unfit, ok2 := idsIn(row, 2, results)
	late, ok3 := row.Bool(3)
	if !ok1 || !ok2 || !ok3 || len(row) != 5 {
		return nil, malformed(op)
	}
	switch {
	case users == 0:
		return nil, ErrUserNotActive
	case late:
		wait := dailyWindow
		// Null when more than the whole window's rows would have to leave it.
		if row[4] != nil {
			leaving, ok := row.Int(4)
			if !ok {
				return nil, malformed(op)
			}
			wait = unix(leaving).Add(dailyWindow).Sub(unix(receivedAt.Unix()))
		}
		return nil, &DailyLimitError{RetryAfter: min(max(wait, time.Second), dailyWindow)}
	case len(existing) == 0 && len(unfit) > 0:
		return nil, &FullError{IDs: unfit}
	}
	return existing, nil
}

// idsIn reads a column holding a JSON list of ids of results, and returns them in the order of results.
func idsIn(row db.Row, column int, results []Result) ([]string, bool) {
	text, ok := row.Text(column)
	var listed, out []string
	if !ok || json.Unmarshal([]byte(text), &listed) != nil {
		return nil, false
	}
	for _, r := range results {
		if slices.Contains(listed, r.ResultID) {
			out = append(out, r.ResultID)
		}
	}
	return out, len(out) == len(listed)
}
