package store

import (
	"context"
	"errors"
	"time"

	"github.com/aws/aws-sdk-go-v2/service/dynamodb"
	"github.com/aws/aws-sdk-go-v2/service/dynamodb/types"
)

// Family is a refresh token family. Times have whole-second precision.
type Family struct {
	UserID     string
	ID         string
	Generation int64
	Used       bool
	CreatedAt  time.Time
	ExpiresAt  time.Time
}

func familyKey(userID, familyID string) item { return key("USER#"+userID, "FAMILY#"+familyID) }

var familyNames = map[string]string{"#generation": "generation", "#used": "used", "#expires": "expiresAt"}

// userActive is the condition check that stops family writes and result uploads during account deletion.
func (s *Store) userActive(userID string) types.TransactWriteItem {
	return types.TransactWriteItem{ConditionCheck: &types.ConditionCheck{
		TableName:                           &s.table,
		Key:                                 profileKey(userID),
		ConditionExpression:                 new("attribute_exists(pk) AND #status = :active"),
		ExpressionAttributeNames:            map[string]string{"#status": "status"},
		ExpressionAttributeValues:           item{":active": str(string(StatusActive))},
		ReturnValuesOnConditionCheckFailure: types.ReturnValuesOnConditionCheckFailureAllOld,
	}}
}

// userFailure explains a failed userActive check, which is always the first action.
func userFailure(c *types.TransactionCanceledException) error {
	if reason(c, 0) != reasonCheck {
		return nil
	}
	if len(c.CancellationReasons[0].Item) == 0 {
		return ErrNotFound
	}
	if status, _ := getStr(c.CancellationReasons[0].Item, "status"); status == string(StatusDeleting) {
		return ErrUserDeleting
	}
	return ErrUserNotActive
}

// CreateFamily starts family familyID at generation 1 for an active user; it never overwrites one.
func (s *Store) CreateFamily(ctx context.Context, userID, familyID string, expiresAt time.Time) (Family, error) {
	const op = "CreateFamily"
	now := s.now().Unix()
	if !validID(userID) || !validID(familyID) || expiresAt.Unix() <= now {
		return Family{}, ErrInvalid
	}
	f := Family{
		UserID: userID, ID: familyID, Generation: 1,
		CreatedAt: time.Unix(now, 0).UTC(), ExpiresAt: time.Unix(expiresAt.Unix(), 0).UTC(),
	}
	it := familyKey(userID, f.ID)
	it["generation"] = num(f.Generation)
	it["used"] = boolean(false)
	it["createdAt"] = num(f.CreatedAt.Unix())
	it["expiresAt"] = num(f.ExpiresAt.Unix())
	// One token for every attempt, so a write whose reply was lost is not reported as a failure.
	in := &dynamodb.TransactWriteItemsInput{TransactItems: []types.TransactWriteItem{
		s.userActive(userID),
		{Put: &types.Put{TableName: &s.table, Item: it, ConditionExpression: new(notExists)}},
	}, ClientRequestToken: new(newID())}
	err := retry(ctx, op, func() error {
		_, err := s.api.TransactWriteItems(ctx, in)
		var cancelled *types.TransactionCanceledException
		switch {
		case err == nil, isConflict(err):
			return err
		case errors.As(err, &cancelled):
			if uerr := userFailure(cancelled); uerr != nil {
				return uerr
			}
		}
		return opError(op, err)
	})
	if err != nil {
		return Family{}, err
	}
	return f, nil
}

// GetFamily reads a live family. It does not look at the user's status.
func (s *Store) GetFamily(ctx context.Context, userID, familyID string) (Family, error) {
	const op = "GetFamily"
	if !validID(userID) || !validID(familyID) {
		return Family{}, ErrInvalid
	}
	it, err := s.get(ctx, op, familyKey(userID, familyID))
	if err != nil {
		return Family{}, err
	}
	generation, ok1 := getNum(it, "generation")
	used, ok2 := it["used"].(*types.AttributeValueMemberBOOL)
	created, ok3 := getTime(it, "createdAt")
	expires, ok4 := getTime(it, "expiresAt")
	if !ok1 || !ok2 || !ok3 || !ok4 {
		return Family{}, malformed(op)
	}
	if !s.now().Before(expires) {
		return Family{}, ErrNotFound
	}
	return Family{
		UserID: userID, ID: familyID, Generation: generation, Used: used.Value,
		CreatedAt: created, ExpiresAt: expires,
	}, nil
}

// expired reports whether a stored family, as returned by a failed condition, is gone or past its expiry.
func expired(it item, now int64) bool {
	expires, ok := getNum(it, "expiresAt")
	return !ok || expires <= now
}

// AdvanceFamily moves a live family to expectedGeneration+1, unused, with a new expiry.
//
// On ErrConditionLost the caller must re-read the family and decide from what it finds, and must never
// revoke on that error alone: an SDK retry of a write that succeeded reports it too.
//
// ErrBusy means collisions used up the attempts; the caller may try again.
//
// The user's status is read first; the write itself can never recreate a removed family. Account deletion
// must therefore remove families after it marks the user as deleting.
func (s *Store) AdvanceFamily(ctx context.Context, userID, familyID string, expectedGeneration int64, newExpiresAt time.Time) error {
	const op = "AdvanceFamily"
	if !validID(userID) || !validID(familyID) || newExpiresAt.Unix() <= s.now().Unix() {
		return ErrInvalid
	}
	u, err := s.GetUser(ctx, userID)
	if err != nil {
		return err
	}
	if u.Status != StatusActive {
		return ErrUserDeleting
	}
	return retry(ctx, op, func() error {
		now := s.now().Unix()
		_, err := s.api.UpdateItem(ctx, &dynamodb.UpdateItemInput{
			TableName:                &s.table,
			Key:                      familyKey(userID, familyID),
			UpdateExpression:         new("SET #generation = :next, #used = :false, #expires = :expires"),
			ConditionExpression:      new("attribute_exists(pk) AND #generation = :expected AND #expires > :now"),
			ExpressionAttributeNames: familyNames,
			ExpressionAttributeValues: item{
				":next": num(expectedGeneration + 1), ":expected": num(expectedGeneration),
				":false": boolean(false), ":expires": num(newExpiresAt.Unix()), ":now": num(now),
			},
			ReturnValuesOnConditionCheckFailure: types.ReturnValuesOnConditionCheckFailureAllOld,
		})
		var failed *types.ConditionalCheckFailedException
		switch {
		case err == nil, isConflict(err):
			return err
		case errors.As(err, &failed):
			if expired(failed.Item, now) {
				return ErrNotFound
			}
			return ErrConditionLost
		}
		return opError(op, err)
	})
}

// MarkFamilyUsed marks generation as used, only while it is current. It may be repeated;
// callers that have just read Used=true can skip it.
// On ErrBusy it may not have happened, so don't carry on as if it had.
func (s *Store) MarkFamilyUsed(ctx context.Context, userID, familyID string, generation int64) error {
	const op = "MarkFamilyUsed"
	if !validID(userID) || !validID(familyID) {
		return ErrInvalid
	}
	return retry(ctx, op, func() error {
		now := s.now().Unix()
		_, err := s.api.UpdateItem(ctx, &dynamodb.UpdateItemInput{
			TableName:                &s.table,
			Key:                      familyKey(userID, familyID),
			UpdateExpression:         new("SET #used = :true"),
			ConditionExpression:      new("attribute_exists(pk) AND #generation = :generation AND #expires > :now AND #used = :false"),
			ExpressionAttributeNames: familyNames,
			ExpressionAttributeValues: item{
				":true": boolean(true), ":false": boolean(false),
				":generation": num(generation), ":now": num(now),
			},
			ReturnValuesOnConditionCheckFailure: types.ReturnValuesOnConditionCheckFailureAllOld,
		})
		var failed *types.ConditionalCheckFailedException
		switch {
		case err == nil:
			return nil
		case errors.As(err, &failed):
			if expired(failed.Item, now) {
				return ErrNotFound
			}
			if current, _ := getNum(failed.Item, "generation"); current != generation {
				return ErrConditionLost
			}
			return nil // already used
		case isConflict(err):
			return err
		}
		return opError(op, err)
	})
}

// RevokeFamily deletes a family at any generation, expired or not. ErrNotFound means there is none,
// which is safe to treat as done.
// On ErrBusy it may not have happened, so don't carry on as if it had.
func (s *Store) RevokeFamily(ctx context.Context, userID, familyID string) error {
	const op = "RevokeFamily"
	if !validID(userID) || !validID(familyID) {
		return ErrInvalid
	}
	return retry(ctx, op, func() error {
		_, err := s.api.DeleteItem(ctx, &dynamodb.DeleteItemInput{
			TableName:           &s.table,
			Key:                 familyKey(userID, familyID),
			ConditionExpression: new("attribute_exists(pk)"),
		})
		var failed *types.ConditionalCheckFailedException
		switch {
		case err == nil, isConflict(err):
			return err
		case errors.As(err, &failed):
			return ErrNotFound
		}
		return opError(op, err)
	})
}
