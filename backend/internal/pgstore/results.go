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

// "old" holds the stored rows with these ids. One that equals this call's in every column, received_at
// included, is its own earlier write and counts as written. Any other means nothing is inserted.
// "taken" adds the ids that another upload committed while this statement ran, which DO NOTHING skips.
const sqlPutNew = `WITH u AS (
    SELECT id FROM trainer.users WHERE id = CAST(:user AS text) FOR KEY SHARE
), b AS (
    SELECT * FROM pg_catalog.jsonb_to_recordset(CAST(CAST(:batch AS text) AS jsonb)) AS x(
        id text, session_id text, programme_id text, started bigint, finished bigint,
        active_seconds bigint, completed boolean, exercises jsonb)
), old AS (
    SELECT r.id, (r.session_id = b.session_id AND r.programme_id = b.programme_id
        AND r.started_at_epoch_ms = b.started AND r.finished_at_epoch_ms = b.finished
        AND r.active_seconds = b.active_seconds AND r.completed = b.completed AND r.exercises = b.exercises
        AND r.received_at = pg_catalog.to_timestamp(CAST(:received AS bigint))) AS same
    FROM b JOIN trainer.results AS r ON r.user_id = CAST(:user AS text) AND r.id = b.id
), ins AS (
    INSERT INTO trainer.results (user_id, id, session_id, programme_id, started_at_epoch_ms,
        finished_at_epoch_ms, active_seconds, completed, exercises, received_at)
    SELECT u.id, b.id, b.session_id, b.programme_id, b.started, b.finished,
        b.active_seconds, b.completed, b.exercises, pg_catalog.to_timestamp(CAST(:received AS bigint))
    FROM u CROSS JOIN b
    WHERE NOT EXISTS (SELECT 1 FROM old WHERE NOT old.same) AND NOT EXISTS (SELECT 1 FROM old WHERE old.id = b.id)
    ORDER BY b.id
    ON CONFLICT (user_id, id) DO NOTHING
    RETURNING id
), taken AS (
    SELECT old.id FROM old WHERE NOT old.same
    UNION ALL
    SELECT b.id FROM b
    WHERE NOT EXISTS (SELECT 1 FROM old WHERE NOT old.same)
        AND b.id NOT IN (SELECT old.id FROM old) AND b.id NOT IN (SELECT ins.id FROM ins)
)
SELECT CAST((SELECT pg_catalog.count(*) FROM u) AS bigint),
    CAST((SELECT coalesce(pg_catalog.jsonb_agg(taken.id), pg_catalog.jsonb_build_array()) FROM taken) AS text)`

type jsonResult struct {
	ID            string         `json:"id"`
	SessionID     string         `json:"session_id"`
	ProgrammeID   string         `json:"programme_id"`
	Started       int64          `json:"started"`
	Finished      int64          `json:"finished"`
	ActiveSeconds int64          `json:"active_seconds"`
	Completed     bool           `json:"completed"`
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
			len(r.Exercises) > maxExercises {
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
			ID: r.ResultID, SessionID: r.SessionID, ProgrammeID: r.ProgrammeID,
			Started: r.StartedAtEpochMs, Finished: r.FinishedAtEpochMs,
			ActiveSeconds: r.ActiveSeconds, Completed: r.Completed, Exercises: exercises,
		}
	}
	text, err := json.Marshal(batch)
	return string(text), err == nil
}

// PutNew stores 1 to 50 results with distinct ids for a user that exists, and never overwrites.
//
// No ids and a nil error: every result is stored. Ids and a nil error: those ids are already stored, and
// normally nothing was written. ErrUserNotActive takes precedence over ids. After any other error the
// outcome is unknown.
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
	row, err := s.one(ctx, op, sqlPutNew, db.Args{"user": userID, "batch": batch, "received": receivedAt.Unix()})
	if err != nil {
		return nil, err
	}
	users, ok1 := row.Int(0)
	text, ok2 := row.Text(1)
	var taken []string
	if !ok1 || !ok2 || json.Unmarshal([]byte(text), &taken) != nil {
		return nil, malformed(op)
	}
	if users == 0 {
		return nil, ErrUserNotActive
	}
	// In the order given.
	var existing []string
	for _, r := range results {
		if slices.Contains(taken, r.ResultID) {
			existing = append(existing, r.ResultID)
		}
	}
	if len(existing) != len(taken) {
		return nil, malformed(op)
	}
	return existing, nil
}
