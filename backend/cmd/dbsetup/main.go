// Command dbsetup is run by a person with the owner login, through the RDS Data API.
//
//	dbsetup migrate|verify -cluster-arn ARN -secret-arn ARN -database NAME -app-login NAME
//
// migrate applies the schema and gives the app login its rights; verify checks them. The database and
// the logins are made elsewhere. It prints check names and counts only.
package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"io"
	"os"
	"os/signal"
	"time"

	"github.com/aws/aws-sdk-go-v2/config"
	"github.com/aws/aws-sdk-go-v2/service/rdsdata"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/dataapi"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/schema"
)

const (
	usage = "usage: dbsetup migrate|verify -cluster-arn ARN -secret-arn ARN (owner login) -database NAME -app-login NAME\n" +
		"DB_CLUSTER_ARN and DB_NAME are the defaults for -cluster-arn and -database."
	busyMessage = "the database is starting, busy or cannot be reached; wait 20 seconds and run it again"
	timeout     = 2 * time.Minute
)

func main() {
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt)
	defer stop()
	os.Exit(run(ctx, os.Args[1:], os.Getenv, os.Stdout, os.Stderr, newClient))
}

func newClient(ctx context.Context) (dataapi.Client, error) {
	cfg, err := config.LoadDefaultConfig(ctx)
	if err != nil {
		return nil, err
	}
	return rdsdata.NewFromConfig(cfg), nil
}

// run returns the exit status: 0, or 1 for any failure, including a check that is not ok.
func run(ctx context.Context, args []string, getenv func(string) string, stdout, stderr io.Writer,
	client func(context.Context) (dataapi.Client, error)) int {
	fail := func(message string) int {
		fmt.Fprintln(stderr, "dbsetup:", message)
		return 1
	}
	if len(args) == 0 || (args[0] != "migrate" && args[0] != "verify") {
		return fail(usage)
	}
	flags := flag.NewFlagSet("dbsetup", flag.ContinueOnError)
	flags.SetOutput(io.Discard) // its messages repeat what was typed
	cluster := flags.String("cluster-arn", getenv("DB_CLUSTER_ARN"), "")
	secret := flags.String("secret-arn", "", "")
	database := flags.String("database", getenv("DB_NAME"), "")
	login := flags.String("app-login", "", "")
	if flags.Parse(args[1:]) != nil || flags.NArg() != 0 ||
		*cluster == "" || *secret == "" || *database == "" || *login == "" {
		return fail(usage)
	}

	ctx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()
	api, err := client(ctx)
	if err != nil {
		return fail("cannot load the AWS configuration")
	}
	target := dataapi.New(api, *cluster, *secret, *database)

	if args[0] == "migrate" {
		applied, err := schema.Migrate(ctx, target, *login)
		if err != nil {
			return fail(describe(err))
		}
		fmt.Fprintf(stdout, "migrated: %d schema files applied, rights set\n", applied)
		return 0
	}
	checks, err := schema.Verify(ctx, target, *login)
	if err != nil {
		return fail(describe(err))
	}
	bad := 0
	for _, c := range checks {
		word := "ok    "
		if !c.OK {
			word = "NOT OK"
			bad++
		}
		fmt.Fprintln(stdout, word, c.Name)
	}
	fmt.Fprintf(stdout, "%d of %d checks ok\n", len(checks)-bad, len(checks))
	if bad > 0 {
		return 1
	}
	return 0
}

// describe words an error. The errors of db and schema hold nothing secret; anything else is not printed.
func describe(err error) string {
	var failed *db.Error
	if errors.As(err, &failed) {
		if failed.Busy {
			return busyMessage + " (" + failed.Code + ")"
		}
		return failed.Error()
	}
	for _, known := range []error{schema.ErrLogin, schema.ErrChanged, schema.ErrForeign, schema.ErrNewer, schema.ErrReply} {
		if errors.Is(err, known) {
			return known.Error()
		}
	}
	return "failed"
}
