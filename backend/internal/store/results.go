package store

import (
	"context"
	"errors"
	"strings"
	"time"

	"github.com/aws/aws-sdk-go-v2/service/dynamodb"
	"github.com/aws/aws-sdk-go-v2/service/dynamodb/types"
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

const (
	maxResults     = 50
	maxResultIDLen = 64
	resultIDChars  = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789._:-"
	reasonNone     = "None"
)

func resultKey(userID, resultID string) item { return key("USER#"+userID, "RESULT#"+resultID) }

// validResults accepts 1 to 50 results with well-formed, distinct ids.
func validResults(results []Result) bool {
	if len(results) == 0 || len(results) > maxResults {
		return false
	}
	seen := map[string]bool{}
	for _, r := range results {
		id := r.ResultID
		if id == "" || len(id) > maxResultIDLen || strings.Trim(id, resultIDChars) != "" || seen[id] {
			return false
		}
		seen[id] = true
	}
	return true
}

func resultItem(userID string, receivedAt time.Time, r Result) item {
	exercises := make([]types.AttributeValue, 0, len(r.Exercises))
	for _, e := range r.Exercises {
		exercises = append(exercises, &types.AttributeValueMemberM{Value: item{
			"exerciseId":    str(e.ExerciseID),
			"setsCompleted": num(e.SetsCompleted),
			"repsCompleted": num(e.RepsCompleted),
			"workSeconds":   num(e.WorkSeconds),
			"skipped":       boolean(e.Skipped),
		}})
	}
	it := resultKey(userID, r.ResultID)
	it["sessionId"] = str(r.SessionID)
	it["programmeId"] = str(r.ProgrammeID)
	it["startedAtEpochMs"] = num(r.StartedAtEpochMs)
	it["finishedAtEpochMs"] = num(r.FinishedAtEpochMs)
	it["activeSeconds"] = num(r.ActiveSeconds)
	it["completed"] = boolean(r.Completed)
	it["exercises"] = &types.AttributeValueMemberL{Value: exercises}
	it["receivedAt"] = num(receivedAt.Unix())
	return it
}

// PutNew stores 1 to 50 results with distinct ids for an active user, all or none, and never overwrites.
//
// No ids and a nil error: every result is stored. Ids and a nil error: nothing was written, and those ids
// are already stored. ErrUserNotActive takes precedence over ids. After any other error the outcome is unknown.
//
// The caller must already have validated every field: only userID, the result ids and the count are checked here.
// userID must come from a verified token.
func (s *Store) PutNew(ctx context.Context, userID string, receivedAt time.Time, results []Result) ([]string, error) {
	const op = "PutNew"
	if !validID(userID) || !validResults(results) {
		return nil, ErrInvalid
	}
	check := s.userActive(userID)
	check.ConditionCheck.ReturnValuesOnConditionCheckFailure = types.ReturnValuesOnConditionCheckFailureNone
	actions := []types.TransactWriteItem{check}
	for _, r := range results {
		actions = append(actions, types.TransactWriteItem{Put: &types.Put{
			TableName: &s.table, Item: resultItem(userID, receivedAt, r), ConditionExpression: new(notExists),
		}})
	}
	// One token for every attempt, so a write whose reply was lost is not reported as already stored.
	in := &dynamodb.TransactWriteItemsInput{TransactItems: actions, ClientRequestToken: new(newID())}

	var existing []string
	err := retry(ctx, op, func() error {
		_, err := s.api.TransactWriteItems(ctx, in)
		var cancelled *types.TransactionCanceledException
		if errors.As(err, &cancelled) {
			switch reason(cancelled, 0) {
			case reasonCheck:
				return ErrUserNotActive
			case reasonNone: // the user is active, so stored ids can be reported
				for i, r := range results {
					if reason(cancelled, i+1) == reasonCheck {
						existing = append(existing, r.ResultID)
					}
				}
				if len(existing) > 0 {
					return nil
				}
			}
		}
		if err == nil || isConflict(err) {
			return err
		}
		return opError(op, err)
	})
	if err != nil {
		return nil, err
	}
	return existing, nil
}
