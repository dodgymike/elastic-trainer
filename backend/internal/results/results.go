// Package results decodes, validates and stores uploaded results, and decodes days done. It logs nothing, and its errors never
// quote the request. A bad request is refused whole; a bad value rejects only the result that holds it.
package results

import "time"

// Upload limits.
const (
	MaxResults       = 50
	MaxExercises     = 100
	MaxIDLength      = 64
	MaxActiveSeconds = 24 * 60 * 60
	MaxWorkSeconds   = 24 * 60 * 60
	MaxSetsCompleted = 1000
	MaxRepsCompleted = 100_000
	MaxInteger       = 1 << 53        // no number in a request may be larger
	MaxFutureSkew    = 24 * time.Hour // how far after now a result may finish
)

// Result is one uploaded result. It holds exactly the contract's fields.
type Result struct {
	ResultID          string     `json:"resultId"`
	SessionID         string     `json:"sessionId"`
	ProgrammeID       string     `json:"programmeId"`
	StartedAtEpochMs  int64      `json:"startedAtEpochMs"`
	FinishedAtEpochMs int64      `json:"finishedAtEpochMs"`
	ActiveSeconds     int64      `json:"activeSeconds"`
	Completed         bool       `json:"completed"`
	Activity          Activity   `json:"activity"`
	Exercises         []Exercise `json:"exercises"`
}

// Activity is what a result is of.
type Activity string

// The activities. A result sent without one is ActivityTraining.
const (
	ActivityTraining Activity = "training"
	ActivityPostRun  Activity = "post_run"
)

// Exercise is one entry in a Result.
type Exercise struct {
	ExerciseID    string `json:"exerciseId"`
	SetsCompleted int64  `json:"setsCompleted"`
	RepsCompleted int64  `json:"repsCompleted"`
	WorkSeconds   int64  `json:"workSeconds"`
	Skipped       bool   `json:"skipped"`
}

// Response is the upload reply. Upload never leaves a list nil.
type Response struct {
	Accepted  []string    `json:"accepted"`
	Duplicate []string    `json:"duplicate"`
	Rejected  []Rejection `json:"rejected"`
}

// Rejection says why one result was not stored. ResultID is "" when the sent id is unusable.
type Rejection struct {
	ResultID string `json:"resultId"`
	Reason   Reason `json:"reason"`
}

// Reason is why a result was rejected.
type Reason string

// Reasons, in order of precedence when a result has several problems.
const (
	ReasonInvalidResult         Reason = "invalid_result"
	ReasonInvalidResultID       Reason = "invalid_result_id"
	ReasonInvalidSessionID      Reason = "invalid_session_id"
	ReasonInvalidProgrammeID    Reason = "invalid_programme_id"
	ReasonInvalidStartedAt      Reason = "invalid_started_at"
	ReasonInvalidFinishedAt     Reason = "invalid_finished_at"
	ReasonInvalidActiveSeconds  Reason = "invalid_active_seconds"
	ReasonInvalidCompleted      Reason = "invalid_completed"
	ReasonInvalidActivity       Reason = "invalid_activity"
	ReasonInvalidExercises      Reason = "invalid_exercises"
	ReasonTooManyExercises      Reason = "too_many_exercises"
	ReasonInvalidExercise       Reason = "invalid_exercise"
	ReasonFinishedBeforeStarted Reason = "finished_before_started"
	ReasonInFuture              Reason = "in_future"
	// ReasonStorageFull is a valid result that no longer fits in the account.
	ReasonStorageFull Reason = "storage_full"
)

// Batch is a parsed request: its entries in request order.
type Batch []Entry

// Entry is a valid Result, or a Rejection with a zero Result.
type Entry struct {
	Result    Result
	Rejection *Rejection // nil when Result is valid
}

// Code is why a whole request was refused.
type Code string

// Whole-request codes.
const (
	CodeMalformedJSON  Code = "malformed_json"
	CodeUnknownField   Code = "unknown_field"
	CodeRepeatedField  Code = "repeated_field"
	CodeTooManyResults Code = "too_many_results"
	CodeInvalidRequest Code = "invalid_request"
	// CodeInFuture refuses days done with a time over MaxFutureSkew ahead and nothing else wrong. The app relies on it
	// to tell a wrong phone clock from any other refusal.
	CodeInFuture Code = "in_future"
)

// RequestError refuses a whole request.
type RequestError struct{ Code Code }

func (e *RequestError) Error() string { return "results: request refused: " + string(e.Code) }
