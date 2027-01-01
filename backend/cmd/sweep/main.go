// Command sweep is the Lambda run daily: it deletes inactive accounts and expired rows. It ignores its event.
package main

import (
	"context"
	"errors"
	"log/slog"
	"os"
	"strings"
	"time"

	"github.com/aws/aws-lambda-go/lambda"
	"github.com/aws/aws-sdk-go-v2/config"
	"github.com/aws/aws-sdk-go-v2/service/rdsdata"

	"github.com/dodgymike/elastic-trainer/backend/internal/deletion"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/dataapi"
)

const (
	// startTimeout is within Lambda's 10 seconds for start-up.
	startTimeout = 8 * time.Second
	runTimeout   = deletion.DefaultBudget
	// margin is left before Lambda's deadline, to log and to answer.
	margin = 15 * time.Second
)

type settings struct{ cluster, secret, database string }

// readSettings names every missing setting and never quotes a value.
func readSettings(getenv func(string) string) (settings, error) {
	var missing []string
	get := func(name string) string {
		value := getenv(name)
		if value == "" {
			missing = append(missing, name)
		}
		return value
	}
	s := settings{cluster: get("DB_CLUSTER_ARN"), secret: get("DB_SECRET_ARN"), database: get("DB_NAME")}
	if len(missing) > 0 {
		return settings{}, errors.New("missing settings: " + strings.Join(missing, ", "))
	}
	return s, nil
}

// setup builds the sweeper. Its errors have fixed or already safe text.
func setup(ctx context.Context, getenv func(string) string) (*deletion.Sweeper, error) {
	s, err := readSettings(getenv)
	if err != nil {
		return nil, err
	}
	cfg, err := config.LoadDefaultConfig(ctx)
	if err != nil {
		return nil, errors.New("cannot load the AWS configuration")
	}
	database := dataapi.New(rdsdata.NewFromConfig(cfg), s.cluster, s.secret, s.database)
	return deletion.NewSweeper(deletion.Config{Store: pgstore.New(database), DB: database}), nil
}

// deadline is the earlier of runTimeout from now and margin before the context's own deadline.
func deadline(ctx context.Context, now time.Time) time.Time {
	end := now.Add(runTimeout)
	if d, ok := ctx.Deadline(); ok && d.Add(-margin).Before(end) {
		return d.Add(-margin)
	}
	return end
}

// handler runs one sweep and logs one line. Any error is returned, so that the invocation fails.
func handler(sweeper *deletion.Sweeper, log *slog.Logger) func(context.Context) error {
	return func(ctx context.Context) error {
		ctx, cancel := context.WithDeadline(ctx, deadline(ctx, time.Now()))
		defer cancel()
		r, err := sweeper.Run(ctx)
		level, reason := slog.LevelInfo, "ok"
		if err != nil {
			level, reason = slog.LevelError, strings.ReplaceAll(err.Error(), "\n", "; ")
		}
		log.LogAttrs(context.Background(), level, "sweep",
			slog.Int64("found", r.Found),
			slog.Int64("inactive", r.Inactive),
			slog.Int64("inactiveFailed", r.InactiveFailed),
			slog.Int64("inactiveNotTried", r.InactiveNotTried),
			slog.Int64("expiredFamilies", r.Expired.Families),
			slog.Int64("expiredNonces", r.Expired.Nonces),
			slog.Int64("expiredRateCounters", r.Expired.RateCounters),
			slog.Int64("expiredDeletionRecords", r.Expired.DeletionRecords),
			slog.Int64("expiredWebSessions", r.Expired.WebSessions),
			slog.Int("expiredBatches", r.ExpiredBatches),
			slog.Int64("inactiveMs", r.InactiveTime.Milliseconds()),
			slog.Int64("expiredMs", r.ExpiredTime.Milliseconds()),
			slog.String("reason", reason))
		return err
	}
}

func main() {
	log := slog.New(slog.NewJSONHandler(os.Stdout, nil))
	ctx, cancel := context.WithTimeout(context.Background(), startTimeout)
	sweeper, err := setup(ctx, os.Getenv)
	cancel()
	if err != nil {
		log.Error("cannot start", "reason", err.Error())
		os.Exit(1)
	}
	lambda.Start(handler(sweeper, log))
}
