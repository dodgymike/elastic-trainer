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
	PutNew(ctx context.Context, userID string, receivedAt time.Time, results []Result) (existing []string, err error)
}

// ErrUserNotActive means the user does not exist.
var ErrUserNotActive = errors.New("results: user is not active")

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
	if err := put(ctx, store, userID, now, pending, first); err != nil {
		return Response{}, err
	}

	response := Response{Accepted: []string{}, Duplicate: []string{}, Rejected: []Rejection{}}
	for i, entry := range batch {
		if entry.Rejection != nil {
			response.Rejected = append(response.Rejected, *entry.Rejection)
		} else if j, ok := first[entry.Result.ResultID]; ok && i == j {
			response.Accepted = append(response.Accepted, entry.Result.ResultID)
		} else {
			response.Duplicate = append(response.Duplicate, entry.Result.ResultID)
		}
	}
	return response, nil
}

// put writes pending, and removes from first the ids that were already stored.
func put(ctx context.Context, store Store, userID string, now time.Time, pending []Result, first map[string]int) error {
	for len(pending) > 0 {
		existing, err := store.PutNew(ctx, userID, now, slices.Clone(pending))
		switch {
		case errors.Is(err, ErrUserNotActive):
			return ErrUserNotActive
		case err != nil:
			return newStoreError(err)
		case len(existing) == 0:
			return nil
		}
		// An id that is not pending is a broken store; refusing it also means every round makes progress.
		for _, id := range existing {
			if !slices.ContainsFunc(pending, func(r Result) bool { return r.ResultID == id }) {
				return &storeError{}
			}
		}
		pending = slices.DeleteFunc(pending, func(r Result) bool { return slices.Contains(existing, r.ResultID) })
		for _, id := range existing {
			delete(first, id)
		}
	}
	return nil
}
