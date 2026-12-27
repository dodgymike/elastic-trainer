package httpapi

import (
	"bytes"
	"encoding/json/v2"
	"io"
	"mime"
	"net/http"
	"strings"
)

const maxBodyBytes = 256 * 1024

// Messages are fixed text: they must never quote the body or its field names.
var (
	errBodyTooLarge = &apiError{http.StatusRequestEntityTooLarge, "body_too_large", "the request body is too large"}
	errContentType  = &apiError{http.StatusBadRequest, "invalid_content_type", "content type must be application/json"}
	errInvalidBody  = &apiError{http.StatusBadRequest, "invalid_body", "the request body is not valid"}
)

// readBody returns a JSON body of at most maxBodyBytes; errInvalidBody means it could not be read.
func readBody(r *http.Request) ([]byte, error) {
	// Size is checked first, so an oversized body is 413 whatever it holds.
	data, err := io.ReadAll(io.LimitReader(r.Body, maxBodyBytes+1))
	if len(data) > maxBodyBytes {
		return nil, errBodyTooLarge
	}
	if !isJSONContentType(r.Header.Values("Content-Type")) {
		return nil, errContentType
	}
	if err != nil {
		return nil, errInvalidBody
	}
	return data, nil
}

// readJSON strictly decodes a JSON object. encoding/json/v2 already refuses duplicate names,
// invalid UTF-8 and trailing data, and matches names case-sensitively.
func readJSON[T any](r *http.Request) (T, error) {
	var zero, v T
	data, err := readBody(r)
	if err != nil {
		return zero, err
	}
	// This also refuses a top-level null, which would decode without error.
	if !bytes.HasPrefix(bytes.TrimLeft(data, " \t\r\n"), []byte("{")) {
		return zero, errInvalidBody
	}
	if err := json.Unmarshal(data, &v, json.RejectUnknownMembers(true)); err != nil {
		return zero, errInvalidBody
	}
	return v, nil
}

func isJSONContentType(values []string) bool {
	if len(values) != 1 {
		return false
	}
	mediaType, params, err := mime.ParseMediaType(values[0])
	if err != nil || mediaType != "application/json" {
		return false
	}
	charset, ok := params["charset"]
	return !ok || strings.EqualFold(charset, "utf-8")
}
