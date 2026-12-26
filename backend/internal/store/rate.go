package store

import (
	"context"
	"strconv"

	"github.com/aws/aws-sdk-go-v2/service/dynamodb"
	"github.com/aws/aws-sdk-go-v2/service/dynamodb/types"
)

// IncrementRate counts one request and returns the user's total for the current UTC minute.
// The caller applies the limit, and must refuse the request on error.
// After a lost reply one request can be counted more than once.
// It does not check the user, so account deletion must clear counters last.
func (s *Store) IncrementRate(ctx context.Context, userID string) (int64, error) {
	const op = "IncrementRate"
	if !validID(userID) {
		return 0, ErrInvalid
	}
	minute := s.now().Unix() / 60
	var count int64
	err := retry(ctx, op, func() error {
		out, err := s.api.UpdateItem(ctx, &dynamodb.UpdateItemInput{
			TableName:                 &s.table,
			Key:                       key("USER#"+userID, "RATE#"+strconv.FormatInt(minute, 10)),
			UpdateExpression:          new("SET #expires = :expires ADD #count :one"),
			ExpressionAttributeNames:  map[string]string{"#count": "count", "#expires": "expiresAt"},
			ExpressionAttributeValues: item{":one": num(1), ":expires": num((minute + 2) * 60)},
			ReturnValues:              types.ReturnValueUpdatedNew,
		})
		if isConflict(err) {
			return err
		}
		if err != nil {
			return opError(op, err)
		}
		n, ok := getNum(out.Attributes, "count")
		if !ok {
			return malformed(op)
		}
		count = n
		return nil
	})
	return count, err
}
