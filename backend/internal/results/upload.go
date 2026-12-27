package results

import (
	"context"
	"errors"
	"slices"
	"time"
)

// Store saves results and never overwrites one. PutNew is atomic and takes 1 to MaxResults distinct ids.
// An identical result of the same second, stored before the call, counts as its own earlier write; one that
// another upload commits during the call is reported as existing. No item content in an error's text or fields.
type Store interface {
	// No ids, nil error: all are stored. Ids: those were already stored; the rest may be too, so Upload calls
	// again with the same receivedAt. ErrUserNotActive (nothing written) comes before ids. After any other
	// error the outcome is unknown: nothing is reported saved, and ids make the app's retry safe.
	// *FullError: the results it names did not fit, and all the others are stored. *DailyLimitError: nothing
	// was written.
	PutNew(ctx context.Context, userID string, receivedAt time.Time, results []Result) (existing []string, err error)
}

// ErrUserNotActive means the user does not exist.
var ErrUserNotActive = errors.New("results: user is not active")

// ErrStorageFull means the account is full and the batch held nothing that is stored.
var ErrStorageFull = errors.New("results: the account is full")

// FullError names the results of a PutNew that did not fit in the account.
type FullError struct{ IDs []string }

func (*FullError) Error() string { return "results: some results did not fit" }

// DailyLimitError means the account has received as many results as it may for now.
type DailyLimitError struct{ RetryAfter time.Duration }

func (*DailyLimitError) Error() string { return "results: daily limit reached" }

var errNoUser = errors.New("results: no user id")

// storeError replaces a store's error, whose text or fields could hold content. It never retains it.
type storeError struct{ cause error } // context.Canceled, context.DeadlineExceeded or nil

func (e *storeError) Error() string { return "results: store failed" }
func (e *storeError) Unwrap() error { return e.cause }

func newStoreError(err error) error {
	for _, sentinel := range []error{context.Canceled, context.DeadlineExceeded} {
		if errors.Is(err, sentinel) {
			return &storeError{sentinel}
		}
	}
	return &storeError{}
}

// Upload stores the valid results of a batch, received at now. Each entry appears in exactly one list
// of the response, in request order. userID must not be empty. On error the response is zero.
// Results that do not fit are rejected, unless nothing in the batch is stored: that is ErrStorageFull.
// A *DailyLimitError is returned as it is.
// A batch with nothing valid never reaches the store, so the caller must already know the user is active.
func Upload(ctx context.Context, store Store, userID string, now time.Time, batch Batch) (Response, error) {
	if userID == "" {
		return Response{}, errNoUser
	}
	// The first valid entry with an id is the one uploaded.
	first := map[string]int{}
	var pending []Result
	for i, entry := range batch {
		if entry.Rejection != nil {
			continue
		}
		if _, seen := first[entry.Result.ResultID]; !seen {
			first[entry.Result.ResultID] = i
			pending = append(pending, entry.Result)
		}
	}
	unfit, err := put(ctx, store, userID, now, pending, first)
	if err != nil {
		return Response{}, err
	}

	response := Response{Accepted: []string{}, Duplicate: []string{}, Rejected: []Rejection{}}
	for i, entry := range batch {
		if entry.Rejection != nil {
			response.Rejected = append(response.Rejected, *entry.Rejection)
		} else if slices.Contains(unfit, entry.Result.ResultID) {
			// Repeats too: "duplicate" would say that it is stored.
			response.Rejected = append(response.Rejected, Rejection{entry.Result.ResultID, ReasonStorageFull})
		} else if j, ok := first[entry.Result.ResultID]; ok && i == j {
			response.Accepted = append(response.Accepted, entry.Result.ResultID)
		} else {
			response.Duplicate = append(response.Duplicate, entry.Result.ResultID)
		}
	}
	if len(unfit) > 0 && len(response.Accepted) == 0 && len(response.Duplicate) == 0 {
		return Response{}, ErrStorageFull
	}
	return response, nil
}

// put writes pending, and removes from first the ids that were already stored. It returns those that did not fit.
func put(ctx context.Context, store Store, userID string, now time.Time, pending []Result, first map[string]int) (unfit []string, err error) {
	for len(pending) > 0 {
		// An id that is not pending is a broken store; refusing it also means every round makes progress.
		known := func(ids []string) bool {
			return !slices.ContainsFunc(ids, func(id string) bool {
				return !slices.ContainsFunc(pending, func(r Result) bool { return r.ResultID == id })
			})
		}
		existing, err := store.PutNew(ctx, userID, now, slices.Clone(pending))
		full, isFull := errors.AsType[*FullError](err)
		late, isLate := errors.AsType[*DailyLimitError](err)
		switch {
		case errors.Is(err, ErrUserNotActive):
			return nil, ErrUserNotActive
		case isLate:
			return nil, &DailyLimitError{late.RetryAfter}
		case isFull && len(full.IDs) > 0 && known(full.IDs):
			return full.IDs, nil
		case err != nil:
			return nil, newStoreError(err)
		case len(existing) == 0:
			return nil, nil
		case !known(existing):
			return nil, &storeError{}
		}
		pending = slices.DeleteFunc(pending, func(r Result) bool { return slices.Contains(existing, r.ResultID) })
		for _, id := range existing {
			delete(first, id)
		}
	}
	return nil, nil
}
