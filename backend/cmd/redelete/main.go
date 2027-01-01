// Command redelete is run by a person after a database has been restored: accounts deleted since the restore
// point are back in the copy, and this deletes them again, using the live side's deletion records.
// It prints counts only.
package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"io"
	"os"
	"os/signal"
	"regexp"
	"strings"
	"time"

	"github.com/aws/aws-sdk-go-v2/config"
	"github.com/aws/aws-sdk-go-v2/service/rdsdata"

	"github.com/dodgymike/elastic-trainer/backend/internal/deletion"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/dataapi"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
)

const usage = `usage: redelete -live-cluster-arn ARN -live-secret-arn ARN -live-database NAME
                -copy-cluster-arn ARN -copy-secret-arn ARN -copy-database NAME
                -restored-to TIME [-delete] [-no-activity-since] [-copy-is-quiet]`

const help = usage + `

Makes a restored copy ready for use. On the copy it deletes every token family and website session, so that
everyone is signed out and no revoked session comes back; deletes again the accounts that were deleted on the
live side; and copies in the live side's other deletion records, keeping their dates. An account deleted again
in the copy gets a new record, kept for 14 days from that run. -restored-to is the RFC 3339 time the copy
was restored to: it must be the time used for the restore itself, not typed from memory, as an older copy
can hold accounts whose deletion records are already gone. Without -delete it only counts (a dry run).

What must be true first:
  - nothing uses the copy yet;
  - the live side no longer accepts requests, nor runs its sweep, or this is run again after it stops
    (a later deletion is missed otherwise);
  - the copy was restored at most 7 days back and this is run promptly: deletion records last 14 days, so a
    deletion more than 14 days ago has no record and that account would come back in a copy old enough to
    hold it;
  - the Data API is on for the copy and its secret holds the app login.

It refuses, writing nothing, if this computer's clock and either database's differ by more than 1 hour.

It also refuses if the copy has an account, sign-in or result more than 5 minutes later than
-restored-to, or an account last seen on a later day (counted from midnight UTC): live and copy may be
swapped, or the copy is in use. If the live side has none of these that late either, the two cannot be told
apart this way: check the arguments, then add -no-activity-since to -delete.

If the newest of these in the copy (an account's last-seen day counted to its end) is more than 24 hours
before -restored-to, or the copy has none, the dry run warns and -delete is refused: check the time the copy
was restored to, then add -copy-is-quiet.

That check is skipped, with a note, only if both hold: the copy has a deletion record dated later than
-restored-to and every such record is on the live side too; and the live side has activity after -restored-to.
An earlier run of this command leaves that, but the sweep or the app run on the copy, or swapped live and copy,
can leave such records too: if you have not run this on the copy with this -restored-to, stop and check both.
So where the live side has been idle, a repeat on such a copy needs both -copy-is-quiet and -no-activity-since.

Only the copy is written. Accounts made on the live side since the restore point are not touched, nor moved
to the copy. It is safe to repeat. Afterwards run it without -delete: every count for the copy must be 0.

Any backup of the copy made before this has run still holds the deleted accounts. The last-seen dates in the
copy are as at the restore point, so someone who has come back since can look unused to the sweep.

Exit status: 0, 1 (failure or refusal) or 2 (usage).`

var clusterARN = regexp.MustCompile(`^arn:aws(-[a-z]+)*:rds:[a-z0-9-]+:[0-9]{12}:cluster:[A-Za-z0-9-]+$`)

type target struct{ cluster, secret, database string }

type options struct {
	live, copy target
	run        deletion.RedeleteOptions
}

// parse checks the arguments. Its errors never repeat what was typed.
func parse(args []string, now time.Time) (options, error) {
	var o options
	var restoredTo string
	flags := flag.NewFlagSet("redelete", flag.ContinueOnError)
	flags.SetOutput(io.Discard) // its messages repeat what was typed
	for _, side := range []struct {
		name string
		t    *target
	}{{"live", &o.live}, {"copy", &o.copy}} {
		flags.StringVar(&side.t.cluster, side.name+"-cluster-arn", "", "")
		flags.StringVar(&side.t.secret, side.name+"-secret-arn", "", "")
		flags.StringVar(&side.t.database, side.name+"-database", "", "")
	}
	flags.StringVar(&restoredTo, "restored-to", "", "")
	flags.BoolVar(&o.run.Apply, "delete", false, "")
	flags.BoolVar(&o.run.NoActivitySince, "no-activity-since", false, "")
	flags.BoolVar(&o.run.CopyIsQuiet, "copy-is-quiet", false, "")
	if err := flags.Parse(args); errors.Is(err, flag.ErrHelp) {
		return o, flag.ErrHelp
	} else if err != nil {
		return o, errors.New("unknown flag or bad value")
	}
	if flags.NArg() != 0 {
		return o, errors.New("there are arguments that are not flags")
	}
	for _, v := range []string{o.live.cluster, o.live.secret, o.live.database,
		o.copy.cluster, o.copy.secret, o.copy.database, restoredTo} {
		if v == "" {
			return o, errors.New("every flag but -delete, -no-activity-since and -copy-is-quiet is needed")
		}
	}
	if !clusterARN.MatchString(o.live.cluster) || !clusterARN.MatchString(o.copy.cluster) {
		return o, errors.New("a cluster argument is not a cluster ARN")
	}
	if strings.EqualFold(o.live.cluster, o.copy.cluster) && o.live.database == o.copy.database {
		return o, errors.New("live and copy are the same database")
	}
	at, err := time.Parse(time.RFC3339, restoredTo)
	switch {
	case err != nil:
		return o, errors.New("-restored-to is not an RFC 3339 time")
	case at.After(now):
		return o, errors.New("-restored-to is in the future")
	case now.Sub(at) >= pgstore.DeletionKeep:
		return o, errors.New("-restored-to is 14 days or more ago: records of deletions soon after it may be gone; " +
			"do not give a later time instead: restore again")
	}
	o.run.RestoredTo = at
	return o, nil
}

// connector returns a way to reach a database.
type connector func(context.Context) (func(target) db.DB, error)

func dataAPI(ctx context.Context) (func(target) db.DB, error) {
	cfg, err := config.LoadDefaultConfig(ctx)
	if err != nil {
		return nil, err
	}
	client := rdsdata.NewFromConfig(cfg)
	return func(t target) db.DB { return dataapi.New(client, t.cluster, t.secret, t.database) }, nil
}

// program holds what tests replace.
type program struct {
	connect        connector
	now            func() time.Time
	redeleter      deletion.Redeleter
	stdout, stderr io.Writer
}

// run returns the exit status: 0, 1 for a failure or 2 for bad arguments.
func (p program) run(ctx context.Context, args []string) int {
	o, err := parse(args, p.now())
	switch {
	case errors.Is(err, flag.ErrHelp):
		fmt.Fprintln(p.stdout, help)
		return 0
	case err != nil:
		fmt.Fprintf(p.stderr, "redelete: %v\n%s\n", err, usage)
		return 2
	}
	open, err := p.connect(ctx)
	if err != nil {
		fmt.Fprintln(p.stderr, "redelete: cannot load the AWS configuration; nothing was changed")
		return 1
	}
	side := func(t target) database {
		d := open(t)
		return database{pgstore.New(d, pgstore.WithClock(p.now)), deletion.NewExtra(d)}
	}
	redeleter := p.redeleter
	redeleter.Now = p.now
	r, err := redeleter.Redelete(ctx, side(o.live), side(o.copy), o.run)
	switch {
	case errors.Is(err, deletion.ErrClockSkew):
		fmt.Fprintf(p.stderr, "redelete: refused, nothing was changed: this computer's clock and a database's differ "+
			"by more than 1 hour; correct the clock and run it again\n%v\n", err)
		return 1
	case errors.Is(err, deletion.ErrCopyQuiet):
		then := ", then add -copy-is-quiet"
		if r.Indistinct && !o.run.NoActivitySince {
			then = "; the live side has no activity clearly after -restored-to either, so check that live and copy are not " +
				"swapped; then add both -copy-is-quiet and -no-activity-since"
		}
		fmt.Fprintf(p.stderr, "redelete: refused, nothing was changed: %s%s\n%v\n", quiet(r), then, err)
		return 1
	case errors.Is(err, deletion.ErrCopyInUse):
		fmt.Fprintf(p.stderr, "redelete: refused, nothing was changed: the copy has activity later than -restored-to; "+
			"check that live and copy are not swapped and that nothing uses the copy. If the copy has been used since an "+
			"earlier run, do not swap the arguments: stop\n%v\n", err)
		return 1
	case errors.Is(err, deletion.ErrIndistinct):
		fmt.Fprintf(p.stderr, "redelete: refused, nothing was changed: the live side has no activity clearly after "+
			"-restored-to either, so live and copy cannot be told apart; check they are not swapped, then add "+
			"-no-activity-since\n%v\n", err)
		return 1
	}

	// Nothing was sent that writes: there are no counts worth showing.
	if err != nil && !r.Wrote {
		p.note(r)
		fmt.Fprintf(p.stderr, "redelete: failed, nothing was changed; run it again\n%v\n", err)
		return 1
	}

	switch {
	case !o.run.Apply:
		fmt.Fprintln(p.stdout, "dry run: nothing was changed")
	case err != nil:
		fmt.Fprintln(p.stdout, "delete run: the copy may have been changed")
	// Sign-ins or records found but not counted as done, as after a lost reply, were still a change.
	case r.Deleted == 0 && r.FamiliesFound == 0 && r.FamiliesDeleted == 0 && r.WebSessionsFound == 0 &&
		r.WebSessionsDeleted == 0 && r.RecordsMissing == 0 && r.RecordsCopied == 0:
		fmt.Fprintln(p.stdout, "delete run: there was nothing to change")
	default:
		fmt.Fprintln(p.stdout, "delete run: the copy was written to")
	}
	fmt.Fprintf(p.stdout, "deletion records on the live side: %d\nof those, present in the copy: %d\n"+
		"deleted from the copy: %d\nfailed: %d\ntoken families found in the copy: %d\n"+
		"token families deleted: %d\n"+
		"web sessions found in the copy: %d\nweb sessions deleted: %d\n"+
		"deletion records to copy: %d\ndeletion records copied: %d\n",
		r.Records, r.Present, r.Deleted, r.Failed, r.FamiliesFound, r.FamiliesDeleted,
		r.WebSessionsFound, r.WebSessionsDeleted, r.RecordsMissing, r.RecordsCopied)
	p.note(r)
	if err != nil {
		fmt.Fprintf(p.stderr, "redelete: not finished, counts are at least; run it again\n%v\n", err)
		return 1
	}
	if r.CopyQuiet && !o.run.Apply {
		fmt.Fprintf(p.stdout, "warning: %s; -delete will need -copy-is-quiet\n", quiet(r))
	}
	if r.Indistinct && !o.run.Apply {
		fmt.Fprintln(p.stdout, "warning: the live side has no activity clearly after -restored-to either, so live and "+
			"copy cannot be told apart this way; check that they are not swapped; -delete will need -no-activity-since")
	}
	switch {
	case r.Records == 0:
		fmt.Fprintln(p.stdout, "the live side has no deletion records: this is normal only if nobody was deleted in the "+
			"last 14 days; check that live and copy are not swapped")
	case r.Present == 0:
		fmt.Fprintln(p.stdout, "none of them is in the copy: this is normal only if every account deleted since the "+
			"restore point was also made after it, nobody was deleted since, or they have been deleted from the copy "+
			"already; otherwise check that live and copy are not swapped")
	}
	return 0
}

// quiet says why the copy looks older than -restored-to, and what to check.
func quiet(r deletion.RedeleteReport) string {
	if r.CopyEmpty {
		return "the copy has no account, sign-in or result; check that it is the restored copy, restored to -restored-to"
	}
	return gap(r) + "; check that the copy was restored to that time, as an older copy can hold accounts whose " +
		"deletion records are already gone"
}

func gap(r deletion.RedeleteReport) string {
	return fmt.Sprintf("the newest activity in the copy is at least %d hours before -restored-to", r.CopyGapHours)
}

// note says that an old copy was not refused, and why that may be wrong.
func (p program) note(r deletion.RedeleteReport) {
	if !r.QuietSkipped {
		return
	}
	why := gap(r)
	if r.CopyEmpty {
		why = "the copy is empty"
	}
	fmt.Fprintf(p.stdout, "note: %s. Not refused, because the copy's later deletion records are all on the live side "+
		"too, as after an earlier run of this command. If you have not run it on this copy with this -restored-to, stop "+
		"and check both.\n", why)
}

// database is one side: pgstore's operations and those it lacks.
type database struct {
	*pgstore.Store
	deletion.Extra
}

func main() {
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt)
	defer stop()
	p := program{connect: dataAPI, now: time.Now, stdout: os.Stdout, stderr: os.Stderr}
	os.Exit(p.run(ctx, os.Args[1:]))
}
