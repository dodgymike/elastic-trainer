package dataapi

import (
	"context"
	"errors"
	"regexp"

	"github.com/aws/aws-sdk-go-v2/service/rdsdata"
	"github.com/aws/smithy-go"
	"github.com/aws/smithy-go/middleware"
	smithyhttp "github.com/aws/smithy-go/transport/http"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
)

// sqlState finds the code the Data API puts at the end of a database error. The rest of that message
// can hold row values, so nothing else is taken from it.
var sqlState = regexp.MustCompile(`SQLState: ([0-9A-Z]{5})$`)

// busyCodes are service errors that pass: the database is resuming, or the service is overloaded.
var busyCodes = map[string]bool{
	"DatabaseResumingException":    true,
	"DatabaseUnavailableException": true,
	"StatementTimeoutException":    true,
	"InternalServerErrorException": true,
	"InternalFailure":              true,
	"ServiceUnavailable":           true,
	"ServiceUnavailableError":      true,
	"ServiceUnavailableException":  true,
	"Throttling":                   true,
	"ThrottlingException":          true,
	"ThrottledException":           true,
	"TooManyRequestsException":     true,
	"RequestLimitExceeded":         true,
}

// lostError marks a request of ours that could not be sent, or whose reply could not be read.
type lostError struct{ error }

func (e lostError) Unwrap() error { return e.error }

// markLost marks inside the call's own stack: looking up credentials has send errors of its own.
func markLost(o *rdsdata.Options) {
	o.APIOptions = append(o.APIOptions, func(stack *middleware.Stack) error {
		return stack.Deserialize.Add(middleware.DeserializeMiddlewareFunc("markLost", func(ctx context.Context,
			in middleware.DeserializeInput, next middleware.DeserializeHandler,
		) (middleware.DeserializeOutput, middleware.Metadata, error) {
			out, metadata, err := next.HandleDeserialize(ctx, in)
			var send *smithyhttp.RequestSendError
			var read *smithy.DeserializationError
			if errors.As(err, &send) || errors.As(err, &read) {
				err = lostError{err}
			}
			return out, metadata, err
		}), middleware.Before)
	})
}

// failure keeps a code and a request id from an SDK error, and none of its text.
func failure(ctx context.Context, err error) error {
	code, requestID, busy := "RequestFailed", "", false
	var api interface {
		ErrorCode() string
		ErrorMessage() string
	}
	if errors.As(err, &api) {
		code = api.ErrorCode()
		busy = busyCodes[code]
		if code == "DatabaseErrorException" || code == "BadRequestException" {
			if m := sqlState.FindStringSubmatch(api.ErrorMessage()); m != nil {
				code, busy = m[1], db.BusyState(m[1])
			}
		}
	}
	var req interface{ ServiceRequestID() string }
	if errors.As(err, &req) {
		requestID = req.ServiceRequestID()
	}
	var status interface{ HTTPStatusCode() int }
	if errors.As(err, &status) {
		switch status.HTTPStatusCode() {
		case 429, 500, 502, 503, 504:
			busy = true
		}
	}
	// A time-out of the connection reads like the context's own, so only the context says which it was.
	var lost lostError
	if api == nil && ctx.Err() == nil && errors.As(err, &lost) {
		return db.NewError("ConnectionFailed", requestID, true, nil)
	}
	return db.NewError(code, requestID, busy, err)
}
