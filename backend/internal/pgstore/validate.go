package pgstore

import (
	"crypto/sha256"
	"encoding/base64"
	"strings"
	"time"
)

const (
	idBytes       = 16
	tagLen        = 43      // 32 bytes in unpadded base64url
	maxGeneration = 1 << 53 // as in the refresh token
	maxLimit      = 1000
)

// Ids are 32 lowercase hex characters, so they can sit in a dot-separated token.
func validID(id string) bool {
	return len(id) == 2*idBytes && strings.Trim(id, "0123456789abcdef") == ""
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

// validTime accepts the years 2000 to 2999.
func validTime(t time.Time) bool {
	y := t.UTC().Year()
	return y >= 2000 && y < 3000
}

func validGeneration(g int64) bool { return g >= 1 && g <= maxGeneration }

func validLimit(limit int) bool { return limit >= 1 && limit <= maxLimit }
