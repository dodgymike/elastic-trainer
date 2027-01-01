package auth

import (
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"io"
)

const webSessionBytes = 32

// NewWebSessionID returns a random id for a website session, and the hash to store in its place. A plain hash is
// enough, as 256 random bits cannot be guessed from it. It uses crypto/rand when random is nil.
func NewWebSessionID(random io.Reader) (id string, hash [sha256.Size]byte, err error) {
	if random == nil {
		random = rand.Reader
	}
	raw, err := randomBytes(random, webSessionBytes)
	if err != nil {
		return "", hash, err
	}
	return encodeSegment(raw), sha256.Sum256(raw), nil
}

// WebSessionHash returns the stored hash of an id, and false for text that NewWebSessionID cannot have made.
func WebSessionHash(id string) (hash [sha256.Size]byte, ok bool) {
	if len(id) != base64.RawURLEncoding.EncodedLen(webSessionBytes) {
		return hash, false
	}
	raw, err := decodeSegment(id)
	if err != nil || len(raw) != webSessionBytes {
		return hash, false
	}
	return sha256.Sum256(raw), true
}
