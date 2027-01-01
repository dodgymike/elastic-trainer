package auth

import (
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"strconv"
	"strings"
)

// maxCursorLen fits the longest cursor issued: a key id of 64, a position of 81 characters and a MAC.
const maxCursorLen = 256

// Cursors issues and checks the website's paging cursors: v1.<key id>.<position>.<MAC>. The position is the last
// result the page showed. The MAC also covers whose results they are and the filters, which the cursor doesn't hold.
type Cursors struct{ keys *MACKeys }

// NewCursors returns a Cursors.
func NewCursors(keys *MACKeys) (*Cursors, error) {
	if keys == nil {
		return nil, nilDependency("MAC keys")
	}
	return &Cursors{keys}, nil
}

// CursorScope is what a cursor is good for.
type CursorScope struct {
	UserID   string
	Activity string // "" for every activity
	Since    int64
}

// CursorPosition is the last result of a page.
type CursorPosition struct {
	StartedAtEpochMs int64
	ResultID         string
}

func cursorInput(keyID string, scope CursorScope, position string) (string, bool) {
	return macInput(cursorDomain, keyID, scope.UserID, scope.Activity, strconv.FormatInt(scope.Since, 10), position)
}

// Encode returns the cursor for what follows position.
func (c *Cursors) Encode(ctx context.Context, scope CursorScope, position CursorPosition) (string, error) {
	key := c.keys.current
	encoded := encodeSegment([]byte(strconv.FormatInt(position.StartedAtEpochMs, 10) + "|" + position.ResultID))
	input, ok := cursorInput(key.KeyID(), scope, encoded)
	if !ok {
		return "", unavailable("invalid cursor fields", nil)
	}
	mac, err := sum(ctx, key, input)
	if err != nil {
		return "", err
	}
	return "v1." + key.KeyID() + "." + encoded + "." + encodeSegment(mac), nil
}

// Decode returns the position of a cursor that Encode made for the same scope. Any other is ErrBadToken.
func (c *Cursors) Decode(ctx context.Context, scope CursorScope, cursor string) (CursorPosition, error) {
	bad := func(reason string) (CursorPosition, error) { return CursorPosition{}, badToken(reason) }
	if len(cursor) > maxCursorLen {
		return bad("cursor too long")
	}
	p := strings.Split(cursor, ".")
	if len(p) != 4 || p[0] != "v1" {
		return bad("malformed cursor")
	}
	key, ok := c.keys.byID[p[1]]
	if !ok {
		return bad("unknown cursor key")
	}
	mac, err := decodeSegment(p[3])
	if err != nil || len(mac) != sha256.Size {
		return bad("malformed cursor")
	}
	input, ok := cursorInput(p[1], scope, p[2])
	if !ok {
		return bad("malformed cursor")
	}
	want, err := sum(ctx, key, input)
	if err != nil {
		return CursorPosition{}, err
	}
	if !hmac.Equal(mac, want) {
		return bad("wrong cursor MAC")
	}
	// Ours from here on, so none of this fails.
	raw, err := decodeSegment(p[2])
	if err != nil {
		return bad("malformed cursor")
	}
	started, id, _ := strings.Cut(string(raw), "|")
	at, err := strconv.ParseInt(started, 10, 64)
	if err != nil {
		return bad("malformed cursor")
	}
	return CursorPosition{at, id}, nil
}
