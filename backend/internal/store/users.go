package store

import (
	"context"
	"crypto/sha256"
	"encoding/base64"
	"errors"
	"strings"
	"time"

	"github.com/aws/aws-sdk-go-v2/service/dynamodb"
	"github.com/aws/aws-sdk-go-v2/service/dynamodb/types"
)

// Status is the state of an account.
type Status string

const (
	StatusActive   Status = "active"
	StatusDeleting Status = "deleting"
)

// User is a profile without its Google key. LastSeen is midnight UTC of the last day seen.
type User struct {
	ID        string
	CreatedAt time.Time
	LastSeen  time.Time
	Status    Status
}

const (
	notExists = "attribute_not_exists(pk)"
	tagLen    = 43 // 32 bytes in unpadded base64url
)

func accountKey(googleKey string) item { return key("GOOGLE#"+googleKey, "USER") }
func profileKey(userID string) item    { return key("USER#"+userID, "PROFILE") }

func day(t time.Time) time.Time {
	y, m, d := t.UTC().Date()
	return time.Date(y, m, d, 0, 0, 0, 0, time.UTC)
}

// validGoogleKey accepts only <version>.<tag>: a version from 1 to 999 with no leading zero, and a 32-byte
// tag in canonical unpadded base64url. The decoder skips newlines, so both lengths are checked.
func validGoogleKey(googleKey string) bool {
	version, tag, ok := strings.Cut(googleKey, ".")
	if !ok || version == "" || len(version) > 3 || version[0] == '0' || strings.Trim(version, "0123456789") != "" {
		return false
	}
	if len(tag) != tagLen {
		return false
	}
	decoded, err := base64.RawURLEncoding.Strict().DecodeString(tag)
	return err == nil && len(decoded) == sha256.Size
}

// FindOrCreateUser returns the user for a Google account, creating it on first sign-in.
// googleKey is a keyed hash of the Google account identifier, shaped <version>.<tag>. The caller computes it;
// this package never sees or stores the plain identifier. A different version is a different link.
// A deleting account, or a link left without its profile, is ErrUserDeleting.
func (s *Store) FindOrCreateUser(ctx context.Context, googleKey string) (User, error) {
	const op = "FindOrCreateUser"
	if !validGoogleKey(googleKey) {
		return User{}, ErrInvalid
	}
	orphan := false
	for attempt := range maxAttempts {
		if attempt > 0 {
			if err := pause(ctx, attempt-1); err != nil {
				return User{}, opError(op, err)
			}
		}
		orphan = false
		link, err := s.get(ctx, op, accountKey(googleKey))
		if errors.Is(err, ErrNotFound) {
			u, err := s.createUser(ctx, googleKey)
			if errors.Is(err, ErrConditionLost) {
				continue // another sign-in got there first: read theirs
			}
			return u, err
		}
		if err != nil {
			return User{}, err
		}
		id, ok := getStr(link, "userId")
		if !ok || !validID(id) {
			return User{}, malformed(op)
		}
		u, err := s.GetUser(ctx, id)
		if errors.Is(err, ErrNotFound) {
			orphan = true // deletion may be between the two items: look again
			continue
		}
		if err != nil {
			return User{}, err
		}
		if u.Status != StatusActive {
			return User{}, ErrUserDeleting
		}
		return u, nil
	}
	if orphan {
		return User{}, ErrUserDeleting
	}
	return User{}, ErrBusy
}

// createUser writes the link and the profile together. ErrConditionLost means the caller should re-read.
func (s *Store) createUser(ctx context.Context, googleKey string) (User, error) {
	const op = "FindOrCreateUser"
	now := s.now()
	u := User{ID: newID(), CreatedAt: time.Unix(now.Unix(), 0).UTC(), LastSeen: day(now), Status: StatusActive}
	link := accountKey(googleKey)
	link["userId"] = str(u.ID)
	profile := profileKey(u.ID)
	profile["googleKey"] = str(googleKey)
	profile["createdAt"] = num(u.CreatedAt.Unix())
	profile["lastSeenAt"] = str(u.LastSeen.Format(time.DateOnly))
	profile["status"] = str(string(u.Status))

	_, err := s.api.TransactWriteItems(ctx, &dynamodb.TransactWriteItemsInput{TransactItems: []types.TransactWriteItem{
		{Put: &types.Put{TableName: &s.table, Item: link, ConditionExpression: new(notExists)}},
		{Put: &types.Put{TableName: &s.table, Item: profile, ConditionExpression: new(notExists)}},
	}})
	var cancelled *types.TransactionCanceledException
	switch {
	case err == nil:
		return u, nil
	case isConflict(err):
		return User{}, ErrConditionLost
	case errors.As(err, &cancelled) && anyReason(cancelled, reasonCheck):
		return User{}, ErrConditionLost
	}
	return User{}, opError(op, err)
}

func anyReason(c *types.TransactionCanceledException, code string) bool {
	for i := range c.CancellationReasons {
		if reason(c, i) == code {
			return true
		}
	}
	return false
}

func reason(c *types.TransactionCanceledException, i int) string {
	if i >= len(c.CancellationReasons) || c.CancellationReasons[i].Code == nil {
		return ""
	}
	return *c.CancellationReasons[i].Code
}

// GetUser reads a profile, including one that is being deleted.
func (s *Store) GetUser(ctx context.Context, userID string) (User, error) {
	const op = "GetUser"
	if !validID(userID) {
		return User{}, ErrInvalid
	}
	it, err := s.get(ctx, op, profileKey(userID))
	if err != nil {
		return User{}, err
	}
	created, ok1 := getTime(it, "createdAt")
	seen, ok2 := getStr(it, "lastSeenAt")
	status, ok3 := getStr(it, "status")
	lastSeen, perr := time.Parse(time.DateOnly, seen)
	if !ok1 || !ok2 || !ok3 || perr != nil {
		return User{}, malformed(op)
	}
	return User{ID: userID, CreatedAt: created, LastSeen: lastSeen, Status: Status(status)}, nil
}

// MarkUserDeleting is one-way and may be repeated.
// On ErrBusy it may not have happened, so don't carry on as if it had.
func (s *Store) MarkUserDeleting(ctx context.Context, userID string) error {
	const op = "MarkUserDeleting"
	if !validID(userID) {
		return ErrInvalid
	}
	return retry(ctx, op, func() error {
		_, err := s.api.UpdateItem(ctx, &dynamodb.UpdateItemInput{
			TableName:                 &s.table,
			Key:                       profileKey(userID),
			UpdateExpression:          new("SET #status = :deleting"),
			ConditionExpression:       new("attribute_exists(pk)"),
			ExpressionAttributeNames:  map[string]string{"#status": "status"},
			ExpressionAttributeValues: item{":deleting": str(string(StatusDeleting))},
		})
		var failed *types.ConditionalCheckFailedException
		switch {
		case err == nil:
			return nil
		case errors.As(err, &failed):
			return ErrNotFound
		case isConflict(err):
			return err
		}
		return opError(op, err)
	})
}

// TouchLastSeen records today for a user the caller has just read. It writes at most once a day.
func (s *Store) TouchLastSeen(ctx context.Context, u User) error {
	const op = "TouchLastSeen"
	if !validID(u.ID) {
		return ErrInvalid
	}
	today := day(s.now())
	if !u.LastSeen.Before(today) {
		return nil
	}
	return retry(ctx, op, func() error {
		_, err := s.api.UpdateItem(ctx, &dynamodb.UpdateItemInput{
			TableName:                &s.table,
			Key:                      profileKey(u.ID),
			UpdateExpression:         new("SET #seen = :today"),
			ConditionExpression:      new("attribute_exists(pk) AND #status = :active AND #seen < :today"),
			ExpressionAttributeNames: map[string]string{"#seen": "lastSeenAt", "#status": "status"},
			ExpressionAttributeValues: item{
				":today":  str(today.Format(time.DateOnly)),
				":active": str(string(StatusActive)),
			},
			ReturnValuesOnConditionCheckFailure: types.ReturnValuesOnConditionCheckFailureAllOld,
		})
		var failed *types.ConditionalCheckFailedException
		switch {
		case err == nil:
			return nil
		case errors.As(err, &failed):
			if len(failed.Item) == 0 {
				return ErrNotFound
			}
			if status, _ := getStr(failed.Item, "status"); status != string(StatusActive) {
				return ErrUserDeleting
			}
			return nil // already today or later
		case isConflict(err):
			return err
		}
		return opError(op, err)
	})
}
