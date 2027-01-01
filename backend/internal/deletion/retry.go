package deletion

import (
	"context"
	"errors"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
)

var (
	// ErrClockSkew means our clock and a database's are too far apart, so nothing was deleted.
	ErrClockSkew = errors.New("deletion: clocks differ")
	// ErrCutoff means the guard refused a cut-off that is too recent.
	ErrCutoff = errors.New("deletion: cut-off too recent")
	// ErrTooMany means more users are inactive than may be deleted in a day, so some are left.
	ErrTooMany = errors.New("deletion: too many inactive users")
	// ErrCopyInUse means the copy holds activity later than the restore point, so nothing was written.
	ErrCopyInUse = errors.New("deletion: the copy has newer activity")
	// ErrIndistinct means the live side has no activity after the restore point either, so nothing was written.
	ErrIndistinct = errors.New("deletion: live and copy cannot be told apart")
	// ErrCopyQuiet means the copy's newest activity is long before the restore point, so nothing was written.
	ErrCopyQuiet = errors.New("deletion: the copy is older than the restore point")
	// ErrFamiliesLeft means a delete run could not leave the copy without token families.
	ErrFamiliesLeft = errors.New("deletion: token families are left")
	// ErrWebSessionsLeft is the same for website sessions.
	ErrWebSessionsLeft = errors.New("deletion: website sessions are left")
	// ErrOutOfTime means the time ran out with work left.
	ErrOutOfTime = errors.New("deletion: out of time")
)

const (
	codeOutOfTime = "OutOfTime"
	codeCanceled  = "Canceled"
)

// Error is a failed part of a run. It holds a part name, a code and a request id, and no other text.
type Error struct {
	Part      string
	Code      string
	RequestID string
	kind      error // one of the errors above, context.Canceled or nil
}

func (e *Error) Error() string {
	s := "deletion: " + e.Part + ": " + e.Code
	if e.RequestID != "" {
		s += " (request " + e.RequestID + ")"
	}
	if e.kind == ErrOutOfTime && e.Code != codeOutOfTime {
		s += ", out of time"
	}
	return s
}

// Unwrap lets errors.Is see what kind of failure it was.
func (e *Error) Unwrap() error { return e.kind }

// fail words err for a part. ended is why retrying stopped, or nil.
func fail(part string, err, ended error) *Error {
	e := &Error{Part: part, Code: code(err), RequestID: requestID(err)}
	switch {
	case errors.Is(ended, context.Canceled):
		e.kind = context.Canceled
		if e.Code == "" {
			e.Code = codeCanceled
		}
	case ended != nil:
		e.kind = ErrOutOfTime
		if e.Code == "" {
			e.Code = codeOutOfTime
		}
	}
	return e
}

// requestID takes the request id of pgstore's and db's own errors.
func requestID(err error) string {
	var stored *pgstore.Error
	var failed *db.Error
	switch {
	case errors.As(err, &stored):
		return stored.RequestID
	case errors.As(err, &failed):
		return failed.RequestID
	}
	return ""
}

// code takes the code of pgstore's and db's own errors, and nothing from any other.
func code(err error) string {
	var stored *pgstore.Error
	var failed *db.Error
	switch {
	case err == nil:
		return ""
	case errors.Is(err, context.DeadlineExceeded):
		return codeOutOfTime
	case errors.Is(err, context.Canceled):
		return codeCanceled
	case errors.As(err, &stored):
		return stored.Code
	case errors.As(err, &failed):
		return failed.Code
	case errors.Is(err, pgstore.ErrBusy):
		return "Busy"
	case errors.Is(err, pgstore.ErrInvalid):
		return "Invalid"
	}
	return "Failed"
}

func busy(err error) bool {
	var failed *db.Error
	return errors.Is(err, pgstore.ErrBusy) || errors.As(err, &failed) && failed.Busy
}

// Wait waits for d, or returns an error as soon as there is no point in trying again.
type Wait func(ctx context.Context, d time.Duration) error

func sleep(ctx context.Context, d time.Duration) error {
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-t.C:
		return nil
	}
}

var delays = []time.Duration{time.Second, 2 * time.Second, 5 * time.Second}

// retry repeats a call, which must be safe to repeat, while it is busy: until ctx ends or, if most is
// not zero, until the waits would add up to more than most. It returns the call's last error, which is nil
// only on success, and why the time ended if it did.
func retry(ctx context.Context, wait Wait, most time.Duration, call func() error) (err, ended error) {
	if wait == nil {
		wait = sleep
	}
	var waited time.Duration
	for i := 0; ; i++ {
		if ended = ctx.Err(); ended != nil {
			if err == nil {
				err = ended // no call was made
			}
			return err, ended
		}
		if err = call(); err == nil {
			return nil, nil
		}
		if !busy(err) {
			return err, ctx.Err()
		}
		d := delays[min(i, len(delays)-1)]
		if most > 0 && waited+d > most {
			return err, ctx.Err()
		}
		if ended = wait(ctx, d); ended != nil {
			return err, ended
		}
		waited += d
	}
}
