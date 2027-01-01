// Command api is the Lambda entry point behind an API Gateway HTTP API.
package main

import (
	"context"
	"errors"
	"log/slog"
	"net/http"
	"os"
	"strings"
	"time"

	"github.com/aws/aws-lambda-go/lambda"
	"github.com/aws/aws-sdk-go-v2/config"
	"github.com/aws/aws-sdk-go-v2/service/kms"
	"github.com/aws/aws-sdk-go-v2/service/rdsdata"

	"github.com/dodgymike/elastic-trainer/backend/internal/app"
	"github.com/dodgymike/elastic-trainer/backend/internal/auth"
	"github.com/dodgymike/elastic-trainer/backend/internal/httpapi"
	"github.com/dodgymike/elastic-trainer/backend/internal/originlock"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/dataapi"
)

// startTimeout is within Lambda's 10 seconds for start-up.
const startTimeout = 8 * time.Second

type settings struct {
	dbClusterARN, dbSecretARN, dbName string

	signingKeyID, macKeyID, accountMACKeyID, googleClientID, issuer, audience string

	webOrigin string // optional: without it the website's routes are off
}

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
	s := settings{
		dbClusterARN:    get("DB_CLUSTER_ARN"),
		dbSecretARN:     get("DB_SECRET_ARN"),
		dbName:          get("DB_NAME"),
		signingKeyID:    get("SIGNING_KEY_ID"),
		macKeyID:        get("MAC_KEY_ID"),
		accountMACKeyID: get("ACCOUNT_MAC_KEY_ID"),
		googleClientID:  get("GOOGLE_CLIENT_ID"),
		issuer:          get("TOKEN_ISSUER"),
		audience:        get("TOKEN_AUDIENCE"),
		webOrigin:       getenv("WEB_ORIGIN"),
	}
	if len(missing) > 0 {
		return settings{}, errors.New("missing settings: " + strings.Join(missing, ", "))
	}
	return s, nil
}

// setup builds the service. Its errors, and configure's, have fixed or already safe text.
func setup(ctx context.Context, getenv func(string) string, log *slog.Logger) (http.Handler, error) {
	lock, err := originlock.FromEnv(getenv)
	if err != nil {
		return nil, err
	}
	c, err := configure(ctx, getenv, log)
	if err != nil {
		return nil, err
	}
	h, err := app.New(c)
	if err != nil {
		return nil, err
	}
	return lock.Wrap(h, log, httpapi.RequestID), nil
}

// configure reads the settings and builds the clients and keys.
func configure(ctx context.Context, getenv func(string) string, log *slog.Logger) (app.Config, error) {
	var none app.Config
	s, err := readSettings(getenv)
	if err != nil {
		return none, err
	}
	aws, err := config.LoadDefaultConfig(ctx)
	if err != nil {
		return none, errors.New("cannot load the AWS configuration")
	}
	keys := kms.NewFromConfig(aws)
	signer, err := auth.NewKMSSigner(ctx, keys, s.signingKeyID)
	if err != nil {
		return none, err
	}
	mac, err := auth.NewKMSMAC(keys, s.macKeyID)
	if err != nil {
		return none, err
	}
	accountMAC, err := auth.NewKMSMAC(keys, s.accountMACKeyID)
	if err != nil {
		return none, err
	}
	// Nothing is asked of the database until a request needs it, so a paused one does not stop a start.
	database := dataapi.New(rdsdata.NewFromConfig(aws), s.dbClusterARN, s.dbSecretARN, s.dbName)
	return app.Config{
		Log: log, Store: pgstore.New(database, pgstore.WithClock(time.Now)),
		Signer: signer, MAC: mac, AccountMAC: accountMAC,
		GoogleClientID: s.googleClientID, Issuer: s.issuer, Audience: s.audience,
		Transport: http.DefaultTransport, Clock: time.Now,
		WebOrigin: s.webOrigin,
	}, nil
}

func main() {
	log := slog.New(slog.NewJSONHandler(os.Stdout, nil))
	ctx, cancel := context.WithTimeout(context.Background(), startTimeout)
	handler, err := setup(ctx, os.Getenv, log)
	cancel()
	if err != nil {
		log.Error("cannot start", "reason", err.Error())
		os.Exit(1)
	}
	lambda.Start(adapt(handler))
}
