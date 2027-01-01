package results

import (
	"bytes"
	"encoding/json/jsontext"
	"errors"
	"io"
	"strconv"
	"time"
)

// Parse decodes and validates a request body. The caller has already enforced the 256 KB limit and the
// content type. Any error is a *RequestError, which the caller answers with 400.
func Parse(body []byte, now time.Time) (Batch, error) {
	p := newParser(body, now)
	var batch Batch
	found := false
	err := p.document(func(name string) error {
		if name != "results" {
			return &RequestError{CodeUnknownField}
		}
		if p.d.PeekKind() != '[' {
			if _, err := p.value(); err != nil {
				return err
			}
			return &RequestError{CodeInvalidRequest}
		}
		found = true
		return p.array(func() error {
			// PeekKind is 0 on bad syntax, which is reported as such.
			if len(batch) == MaxResults && p.d.PeekKind() != 0 {
				return &RequestError{CodeTooManyResults}
			}
			entry, err := p.result()
			batch = append(batch, entry)
			return err
		})
	})
	if err != nil {
		return nil, err
	}
	if !found {
		return nil, &RequestError{CodeInvalidRequest}
	}
	return batch, nil
}

type parser struct {
	d      *jsontext.Decoder
	latest int64 // greatest allowed finishedAtEpochMs, changedAtEpochMs and clearedAtEpochMs
}

func newParser(body []byte, now time.Time) *parser {
	return &parser{
		d:      jsontext.NewDecoder(bytes.NewReader(body)),
		latest: now.Add(MaxFutureSkew).UnixMilli(),
	}
}

// document reads the whole body, which must be one object.
func (p *parser) document(field func(name string) error) error {
	if p.d.PeekKind() != '{' {
		if _, err := p.value(); err != nil {
			return err
		}
		return &RequestError{CodeInvalidRequest}
	}
	if err := p.object(field); err != nil {
		return err
	}
	if _, err := p.d.ReadToken(); !errors.Is(err, io.EOF) {
		return &RequestError{CodeMalformedJSON} // trailing data
	}
	return nil
}

// syntaxError replaces a decoder error, whose text quotes the request.
func syntaxError(err error) error {
	if errors.Is(err, jsontext.ErrDuplicateName) {
		return &RequestError{CodeRepeatedField}
	}
	return &RequestError{CodeMalformedJSON}
}

func (p *parser) token() (jsontext.Token, error) {
	t, err := p.d.ReadToken()
	if err != nil {
		return t, syntaxError(err)
	}
	return t, nil
}

// value reads or skips one whole value. It is valid until the next read.
func (p *parser) value() (jsontext.Value, error) {
	v, err := p.d.ReadValue()
	if err != nil {
		return nil, syntaxError(err)
	}
	return v, nil
}

// object reads the object that starts here; field must consume each member's value.
func (p *parser) object(field func(name string) error) error {
	if _, err := p.token(); err != nil {
		return err
	}
	for p.d.PeekKind() != '}' {
		name, err := p.token()
		if err != nil {
			return err
		}
		if err := field(name.String()); err != nil {
			return err
		}
	}
	_, err := p.token()
	return err
}

// array reads the array that starts here; element must consume each element.
func (p *parser) array(element func() error) error {
	if _, err := p.token(); err != nil {
		return err
	}
	for p.d.PeekKind() != ']' {
		if err := element(); err != nil {
			return err
		}
	}
	_, err := p.token()
	return err
}

func (p *parser) result() (Entry, error) {
	if p.d.PeekKind() != '{' {
		_, err := p.value()
		return Entry{Rejection: &Rejection{Reason: ReasonInvalidResult}}, err
	}
	r := Result{Activity: ActivityTraining, Exercises: []Exercise{}}
	// Each flag is set only by a present and valid field.
	var resultID, sessionID, programmeID, startedAt, finishedAt, activeSeconds, completed, exercises bool
	activity := true // it may be absent
	var tooMany, badExercise bool
	err := p.object(func(name string) (err error) {
		switch name {
		case "resultId":
			r.ResultID, resultID, err = p.id()
		case "sessionId":
			r.SessionID, sessionID, err = p.id()
		case "programmeId":
			r.ProgrammeID, programmeID, err = p.id()
		case "startedAtEpochMs":
			r.StartedAtEpochMs, startedAt, err = p.integer(MaxInteger)
		case "finishedAtEpochMs":
			r.FinishedAtEpochMs, finishedAt, err = p.integer(MaxInteger)
		case "activeSeconds":
			r.ActiveSeconds, activeSeconds, err = p.integer(MaxActiveSeconds)
		case "completed":
			r.Completed, completed, err = p.boolean()
		case "activity":
			r.Activity, activity, err = p.activity()
		case "exercises":
			if p.d.PeekKind() != '[' {
				_, err = p.value()
				return err
			}
			exercises = true
			return p.array(func() error {
				e, ok, err := p.exercise()
				badExercise = badExercise || !ok
				if len(r.Exercises) < MaxExercises {
					r.Exercises = append(r.Exercises, e)
				} else {
					tooMany = true
				}
				return err
			})
		default:
			return &RequestError{CodeUnknownField}
		}
		return err
	})
	if err != nil {
		return Entry{}, err
	}

	var reason Reason
	switch {
	case !resultID:
		return Entry{Rejection: &Rejection{Reason: ReasonInvalidResultID}}, nil
	case !sessionID:
		reason = ReasonInvalidSessionID
	case !programmeID:
		reason = ReasonInvalidProgrammeID
	case !startedAt:
		reason = ReasonInvalidStartedAt
	case !finishedAt:
		reason = ReasonInvalidFinishedAt
	case !activeSeconds:
		reason = ReasonInvalidActiveSeconds
	case !completed:
		reason = ReasonInvalidCompleted
	case !activity:
		reason = ReasonInvalidActivity
	case !exercises:
		reason = ReasonInvalidExercises
	case tooMany:
		reason = ReasonTooManyExercises
	case badExercise:
		reason = ReasonInvalidExercise
	case r.FinishedAtEpochMs < r.StartedAtEpochMs:
		reason = ReasonFinishedBeforeStarted
	case r.FinishedAtEpochMs > p.latest:
		reason = ReasonInFuture
	default:
		return Entry{Result: r}, nil
	}
	return Entry{Rejection: &Rejection{ResultID: r.ResultID, Reason: reason}}, nil
}

// exercise reads one element of exercises; ok is false if it is not a complete, valid object.
func (p *parser) exercise() (e Exercise, ok bool, err error) {
	if p.d.PeekKind() != '{' {
		_, err = p.value()
		return e, false, err
	}
	var exerciseID, sets, reps, work, skipped bool
	err = p.object(func(name string) (err error) {
		switch name {
		case "exerciseId":
			e.ExerciseID, exerciseID, err = p.id()
		case "setsCompleted":
			e.SetsCompleted, sets, err = p.integer(MaxSetsCompleted)
		case "repsCompleted":
			e.RepsCompleted, reps, err = p.integer(MaxRepsCompleted)
		case "workSeconds":
			e.WorkSeconds, work, err = p.integer(MaxWorkSeconds)
		case "skipped":
			e.Skipped, skipped, err = p.boolean()
		default:
			return &RequestError{CodeUnknownField}
		}
		return err
	})
	return e, exerciseID && sets && reps && work && skipped, err
}

// id reads a value that should be an id; ok is false, and the id "", if it is not.
func (p *parser) id() (string, bool, error) {
	v, err := p.value()
	if err != nil || v.Kind() != '"' {
		return "", false, err
	}
	s, err := jsontext.AppendUnquote(nil, v)
	if err != nil {
		return "", false, syntaxError(err)
	}
	if !ValidID(string(s)) {
		return "", false, nil
	}
	return string(s), true, nil
}

// ValidID reports whether s may be a result, session, programme or exercise id.
func ValidID(s string) bool {
	if len(s) < 1 || len(s) > MaxIDLength {
		return false
	}
	for _, c := range []byte(s) {
		switch {
		case 'a' <= c && c <= 'z', 'A' <= c && c <= 'Z', '0' <= c && c <= '9',
			c == '.', c == '_', c == ':', c == '-':
		default:
			return false
		}
	}
	return true
}

// activity reads a value that should be one of the activities; ok is false if it is not.
func (p *parser) activity() (Activity, bool, error) {
	s, ok, err := p.id() // each is a valid id
	a := Activity(s)
	return a, ok && (a == ActivityTraining || a == ActivityPostRun), err
}

// integer reads a value that should be a digits-only number from 0 to max.
func (p *parser) integer(max int64) (int64, bool, error) {
	v, err := p.value()
	if err != nil {
		return 0, false, err
	}
	// ParseUint accepts digits only: no sign, fraction or exponent.
	n, err := strconv.ParseUint(string(v), 10, 63)
	if err != nil || int64(n) > max {
		return 0, false, nil
	}
	return int64(n), true, nil
}

func (p *parser) boolean() (value, ok bool, err error) {
	v, err := p.value()
	if err != nil {
		return false, false, err
	}
	kind := v.Kind()
	return kind == 't', kind == 't' || kind == 'f', nil
}
