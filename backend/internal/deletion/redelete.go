package deletion

import (
	"context"
	"errors"
	"slices"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
)

const (
	redeletePage  = 100
	familiesBatch = 500
	redeleteBusy  = 2 * time.Minute
	// restoreSlack is how much later than the restore point a copy's own activity may seem to be.
	restoreSlack = 5 * time.Minute
	// quietAfter is how much older than the restore point a copy's newest activity may be without a warning.
	quietAfter = 24 * time.Hour
	// familiesTime bounds the deletion of the families, and then of the website sessions; maxStalled, the rounds in
	// a row without progress.
	familiesTime = 10 * time.Minute
	maxStalled   = 3
)

// Records is all that Redelete may do with the live database: read.
type Records interface {
	ListDeletionRecords(ctx context.Context, after string, limit int) ([]pgstore.DeletionRecord, error)
	NewestActivity(ctx context.Context) (time.Time, bool, error)
	Clock(ctx context.Context) (time.Time, error)
}

// Copy is the restored database. *pgstore.Store and Extra together implement it.
type Copy interface {
	GetUser(ctx context.Context, userID string) (pgstore.User, error)
	DeleteUser(ctx context.Context, userID string) error
	ImportDeletionRecords(ctx context.Context, records []pgstore.DeletionRecord) (int64, error)
	CountMissingRecords(ctx context.Context, records []pgstore.DeletionRecord) (int64, error)
	CountFamilies(ctx context.Context) (int64, error)
	DeleteFamilies(ctx context.Context, limit int) (int64, error)
	CountWebSessions(ctx context.Context) (int64, error)
	DeleteWebSessions(ctx context.Context, limit int) (int64, error)
	NewestActivity(ctx context.Context) (time.Time, bool, error)
	LastSeenEnd(ctx context.Context) (time.Time, bool, error)
	ListDeletionRecords(ctx context.Context, after string, limit int) ([]pgstore.DeletionRecord, error)
	Clock(ctx context.Context) (time.Time, error)
}

// RedeleteOptions says what one run is for.
type RedeleteOptions struct {
	RestoredTo time.Time // the restore point of the copy
	Apply      bool      // write to the copy; otherwise only count
	// NoActivitySince lets Apply go on when the live side has no activity after the restore point.
	NoActivitySince bool
	// CopyIsQuiet lets Apply go on when the copy looks older than the restore point; see RedeleteReport.CopyQuiet.
	CopyIsQuiet bool
}

// RedeleteReport counts what Redelete saw and did.
type RedeleteReport struct {
	Records         int64 // deletion records read from the live side
	Present         int64 // of those, accounts that were in the copy
	Deleted         int64 // of those, deleted from the copy
	Failed          int64 // accounts that could not be checked or deleted
	FamiliesFound   int64 // token families in the copy
	FamiliesDeleted int64
	// The same for website sessions.
	WebSessionsFound   int64
	WebSessionsDeleted int64
	RecordsMissing     int64 // live records to copy in
	RecordsCopied      int64
	Indistinct         bool // the live side has no activity after the restore point either
	Wrote              bool // the checks passed and a write to the copy was sent
	// The copy is old if its newest activity is over 24 hours before the restore point, or it has none. That
	// is CopyQuiet, which -delete needs CopyIsQuiet for, unless QuietSkipped: see Redeleter.repeats.
	CopyQuiet    bool
	QuietSkipped bool
	CopyEmpty    bool  // the copy has no activity at all
	CopyGapHours int64 // if old, at least this many whole hours from that activity to the restore point
}

// Redeleter repeats on a restored copy the deletions recorded on the live side. A zero field means the default.
type Redeleter struct {
	Wait          Wait
	Busy          time.Duration // how long one busy call is retried
	Page          int           // at most 500
	FamiliesBatch int           // at most 1000; also of website sessions
	FamiliesTime  time.Duration // how long deleting the families may take, and the website sessions
	Now           func() time.Time
}

// Redelete is Redeleter{}.Redelete.
func Redelete(ctx context.Context, live Records, restored Copy, o RedeleteOptions) (RedeleteReport, error) {
	return Redeleter{}.Redelete(ctx, live, restored, o)
}

// Redelete deletes every token family and website session in the copy, deletes there the account of every live
// deletion record (which writes the copy's own, new record) and copies in the other records; without o.Apply it only
// counts. It first refuses wrong clocks and a copy that looks in use, or older than the restore point says.
func (d Redeleter) Redelete(ctx context.Context, live Records, restored Copy, o RedeleteOptions) (RedeleteReport, error) {
	if d.Busy <= 0 {
		d.Busy = redeleteBusy
	}
	if d.Page <= 0 {
		d.Page = redeletePage
	}
	if d.FamiliesBatch <= 0 {
		d.FamiliesBatch = familiesBatch
	}
	if d.FamiliesTime <= 0 {
		d.FamiliesTime = familiesTime
	}
	if d.Now == nil {
		d.Now = time.Now
	}
	d.Page, d.FamiliesBatch = min(d.Page, maxImport), min(d.FamiliesBatch, maxFamilies)

	var r RedeleteReport
	if err := d.check(ctx, live, restored, o, &r); err != nil {
		return r, err
	}
	// Sign-ins first, so that the count matches the dry run and no cascade hides any.
	kinds := signIns(restored, &r)
	signedIn := make([]error, len(kinds))
	for i, k := range kinds {
		signedIn[i] = d.signOut(ctx, k, o.Apply, &r)
	}

	var accounts, records error // the first failure of each
	failed := func(err, ended error) {
		r.Failed++
		if accounts == nil {
			accounts = fail("copy", err, ended)
		}
	}
	joined := func(more ...error) error {
		return errors.Join(slices.Concat(signedIn, []error{accounts, records}, more)...)
	}
	for after := ""; ; {
		var page []pgstore.DeletionRecord
		err, ended := d.call(ctx, func(ctx context.Context) (err error) {
			page, err = live.ListDeletionRecords(ctx, after, d.Page)
			return err
		})
		if err != nil {
			return r, joined(fail("live", err, ended))
		}
		for _, record := range page {
			if ctx.Err() != nil {
				return r, joined(fail("copy", nil, ctx.Err()))
			}
			r.Records++
			err, ended := d.call(ctx, func(ctx context.Context) error {
				_, err := restored.GetUser(ctx, record.UserID)
				return err
			})
			if errors.Is(err, pgstore.ErrNotFound) {
				continue
			}
			if err != nil {
				failed(err, ended)
				continue
			}
			r.Present++
			if !o.Apply {
				continue
			}
			err, ended = d.call(ctx, func(ctx context.Context) error {
				r.Wrote = true
				return restored.DeleteUser(ctx, record.UserID)
			})
			// Not found is done: it is also what a repeat after a lost reply reports.
			if err != nil && !errors.Is(err, pgstore.ErrNotFound) {
				failed(err, ended)
				continue
			}
			r.Deleted++
		}
		if len(page) > 0 {
			if err := d.records(ctx, restored, page, o.Apply, &r); err != nil && records == nil {
				records = err
			}
		}
		if len(page) < d.Page {
			// Whatever the deletion of the sign-ins saw, the run must not end with any.
			for i, k := range kinds {
				if o.Apply && signedIn[i] == nil {
					signedIn[i] = d.none(ctx, k)
				}
			}
			return r, joined()
		}
		after = page[len(page)-1].UserID
	}
}

// check refuses, before any write, wrong clocks and what looks like swapped sides, a copy in use or one
// older than the restore point says.
func (d Redeleter) check(ctx context.Context, live Records, restored Copy, o RedeleteOptions, r *RedeleteReport) error {
	for _, side := range []struct {
		part  string
		clock func(context.Context) (time.Time, error)
	}{{"copy", restored.Clock}, {"live", live.Clock}} {
		var theirs time.Time
		err, ended := d.call(ctx, func(ctx context.Context) (err error) {
			theirs, err = side.clock(ctx)
			return err
		})
		if err != nil {
			return fail(side.part, err, ended)
		}
		if err := skewed(side.part, theirs, d.Now().UTC()); err != nil {
			return err
		}
	}

	latest := o.RestoredTo.Add(restoreSlack)
	newest := func(part string, read func(context.Context) (time.Time, bool, error)) (time.Time, bool, error) {
		var at time.Time
		var found bool
		err, ended := d.call(ctx, func(ctx context.Context) (err error) {
			at, found, err = read(ctx)
			return err
		})
		if err != nil {
			return at, false, fail(part, err, ended)
		}
		return at, found, nil
	}
	at, found, err := newest("copy", restored.NewestActivity)
	if err != nil {
		return err
	}
	if found && at.After(latest) {
		return &Error{Part: "copy", Code: "NewerThanRestore", kind: ErrCopyInUse}
	}
	r.CopyEmpty = !found
	old, err := d.old(ctx, restored, o.RestoredTo, at, found, r)
	if err != nil {
		return err
	}
	at, found, err = newest("live", live.NewestActivity)
	if err != nil {
		return err
	}
	r.Indistinct = !found || !at.After(latest)
	if old {
		// Never with an indistinct live side: an unused copy in its place must not pass.
		if !r.Indistinct {
			if r.QuietSkipped, err = d.repeats(ctx, live, restored, o.RestoredTo); err != nil {
				return err
			}
		}
		r.CopyQuiet = !r.QuietSkipped
	}
	if r.CopyQuiet && o.Apply && !o.CopyIsQuiet {
		return &Error{Part: "copy", Code: "CopyIsQuiet", kind: ErrCopyQuiet}
	}
	if r.Indistinct && o.Apply && !o.NoActivitySince {
		return &Error{Part: "live", Code: "NoActivitySince", kind: ErrIndistinct}
	}
	return nil
}

// old reports whether the copy's newest activity is long before the restore point, and sets r.CopyGapHours.
func (d Redeleter) old(ctx context.Context, restored Copy, restoredTo, newest time.Time, found bool, r *RedeleteReport) (bool, error) {
	if found && restoredTo.Sub(newest) <= quietAfter {
		return false, nil
	}
	if found {
		// A day counts to its end: a sign-in late on it must not look older once its family is gone. An end
		// after the restore point gives a negative gap, so it needs no cap.
		var end time.Time
		var seen bool
		err, ended := d.call(ctx, func(ctx context.Context) (err error) {
			end, seen, err = restored.LastSeenEnd(ctx)
			return err
		})
		if err != nil {
			return false, fail("copy", err, ended)
		}
		if seen && end.After(newest) {
			newest = end
		}
		if restoredTo.Sub(newest) <= quietAfter {
			return false, nil
		}
		r.CopyGapHours = int64(restoredTo.Sub(newest) / time.Hour)
	}
	return true, nil
}

// repeats reports whether the copy has deletion records dated after the restore point, to the second, and
// the live side has every one of them. An earlier run leaves that; the sweep or the app on the copy would
// add others. A swapped live side can have such records too.
func (d Redeleter) repeats(ctx context.Context, live Records, restored Copy, restoredTo time.Time) (bool, error) {
	later := map[string]bool{}
	err := d.eachRecord(ctx, "copy", restored.ListDeletionRecords, func(record pgstore.DeletionRecord) {
		if record.DeletedAt.Unix() > restoredTo.Unix() {
			later[record.UserID] = true
		}
	})
	if err != nil || len(later) == 0 {
		return false, err
	}
	err = d.eachRecord(ctx, "live", live.ListDeletionRecords, func(record pgstore.DeletionRecord) {
		delete(later, record.UserID)
	})
	return err == nil && len(later) == 0, err
}

// eachRecord pages through one side's deletion records.
func (d Redeleter) eachRecord(ctx context.Context, part string,
	list func(context.Context, string, int) ([]pgstore.DeletionRecord, error), f func(pgstore.DeletionRecord)) error {
	for after := ""; ; {
		var page []pgstore.DeletionRecord
		err, ended := d.call(ctx, func(ctx context.Context) (err error) {
			page, err = list(ctx, after, d.Page)
			return err
		})
		if err != nil {
			return fail(part, err, ended)
		}
		for _, record := range page {
			f(record)
		}
		if len(page) < d.Page {
			return nil
		}
		after = page[len(page)-1].UserID
	}
}

// signInKind is one kind of sign-in, none of which may stay in the copy.
type signInKind struct {
	part, code     string
	left           error // what it means when some stay
	count          func(context.Context) (int64, error)
	remove         func(ctx context.Context, limit int) (int64, error)
	found, deleted *int64
}

func signIns(restored Copy, r *RedeleteReport) []signInKind {
	return []signInKind{
		{"families", "FamiliesLeft", ErrFamiliesLeft, restored.CountFamilies, restored.DeleteFamilies,
			&r.FamiliesFound, &r.FamiliesDeleted},
		{"web sessions", "WebSessionsLeft", ErrWebSessionsLeft, restored.CountWebSessions, restored.DeleteWebSessions,
			&r.WebSessionsFound, &r.WebSessionsDeleted},
	}
}

// signOut counts the copy's sign-ins of one kind and, if apply, deletes them all.
func (d Redeleter) signOut(ctx context.Context, k signInKind, apply bool, r *RedeleteReport) error {
	found, counted := d.count(ctx, k)
	*k.found = found
	if !apply {
		return counted
	}
	return once(counted, d.deleteAll(ctx, k, r))
}

func (d Redeleter) count(ctx context.Context, k signInKind) (int64, error) {
	var n int64
	err, ended := d.call(ctx, func(ctx context.Context) (err error) {
		n, err = k.count(ctx)
		return err
	})
	if err != nil {
		return 0, fail(k.part, err, ended)
	}
	return n, nil
}

// none is an error unless the copy has none.
func (d Redeleter) none(ctx context.Context, k signInKind) error {
	n, err := d.count(ctx, k)
	if err != nil || n == 0 {
		return err
	}
	return &Error{Part: k.part, Code: k.code, kind: k.left}
}

// deleteAll deletes until none is counted. A short batch is not the end: an identical statement still
// running makes ours wait for it and then delete less, or nothing.
func (d Redeleter) deleteAll(ctx context.Context, k signInKind, r *RedeleteReport) error {
	ctx, cancel := context.WithTimeout(ctx, d.FamiliesTime)
	defer cancel()
	wait := d.Wait
	if wait == nil {
		wait = sleep
	}
	last, stalled := *k.found, 0
	for {
		var n int64
		err, ended := d.call(ctx, func(ctx context.Context) (err error) {
			r.Wrote = true
			n, err = k.remove(ctx, d.FamiliesBatch)
			return err
		})
		if err != nil {
			return fail(k.part, err, ended)
		}
		*k.deleted += n
		if n >= int64(d.FamiliesBatch) {
			stalled = 0
			continue
		}
		left, err := d.count(ctx, k)
		if err != nil || left == 0 {
			return err
		}
		// Progress is our own, or another's: fewer are left.
		progress := n > 0 || left < last
		last = left
		if progress {
			stalled = 0
			continue
		}
		if stalled == maxStalled {
			return &Error{Part: k.part, Code: k.code, kind: k.left}
		}
		if err := wait(ctx, delays[stalled]); err != nil {
			return fail(k.part, nil, err)
		}
		stalled++
	}
}

// records counts the page's records that the copy lacks and, if apply, imports them.
func (d Redeleter) records(ctx context.Context, restored Copy, page []pgstore.DeletionRecord, apply bool, r *RedeleteReport) error {
	const part = "records"
	var missing, copied int64
	var failed error
	err, ended := d.call(ctx, func(ctx context.Context) (err error) {
		missing, err = restored.CountMissingRecords(ctx, page)
		return err
	})
	if err != nil {
		failed = fail(part, err, ended)
	}
	r.RecordsMissing += missing
	if !apply {
		return failed
	}
	err, ended = d.call(ctx, func(ctx context.Context) (err error) {
		r.Wrote = true
		copied, err = restored.ImportDeletionRecords(ctx, page)
		return err
	})
	if err != nil {
		return once(failed, fail(part, err, ended))
	}
	r.RecordsCopied += copied
	return failed
}

// once joins two failures of one part, saying the same line only once.
func once(first, second error) error {
	if first != nil && second != nil && first.Error() == second.Error() {
		return first
	}
	return errors.Join(first, second)
}

// call makes one call, retrying while busy for at most d.Busy.
func (d Redeleter) call(ctx context.Context, f func(context.Context) error) (err, ended error) {
	ctx, cancel := context.WithTimeout(ctx, d.Busy)
	defer cancel()
	return retry(ctx, d.Wait, d.Busy, func() error { return f(ctx) })
}
