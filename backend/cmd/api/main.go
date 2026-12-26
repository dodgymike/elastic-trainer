// Command api is the Lambda entry point behind an API Gateway HTTP API.
package main

import (
	"log/slog"
	"os"

	"github.com/aws/aws-lambda-go/lambda"

	"github.com/dodgymike/elastic-trainer/backend/internal/httpapi"
)

func main() {
	log := slog.New(slog.NewJSONHandler(os.Stdout, nil))
	lambda.Start(adapt(httpapi.New(log)))
}
