package main

import (
	"context"
	"errors"
	"io"
	"log/slog"
	"net"
	"net/http"
	"net/url"
	"strings"
	"time"

	"github.com/aws/aws-sdk-go-v2/aws"
	"github.com/aws/aws-sdk-go-v2/service/dynamodb"
	"github.com/aws/aws-sdk-go-v2/service/dynamodb/types"

	"github.com/dodgymike/elastic-trainer/backend/internal/app"
	"github.com/dodgymike/elastic-trainer/backend/internal/auth/localkeys"
	"github.com/dodgymike/elastic-trainer/backend/internal/store"
)

var errNotLoopback = errors.New("only a loopback IP address is allowed")

func isLoopback(host string) bool {
	ip := net.ParseIP(host)
	return ip != nil && ip.IsLoopback()
}

// isLocalHost accepts a Host header naming this machine, or the host as the Android emulator sees it.
func isLocalHost(hostport string) bool {
	host, _, err := net.SplitHostPort(hostport)
	if err != nil { // no port
		host = strings.TrimSuffix(strings.TrimPrefix(hostport, "["), "]")
	}
	return isLoopback(host) || host == "localhost" || host == "10.0.2.2"
}

// dynamoClient reaches only a loopback endpoint, with made-up credentials, no proxy and no AWS settings.
func dynamoClient(endpoint string) (*dynamodb.Client, error) {
	u, err := url.Parse(endpoint)
	if err != nil || u.Scheme != "http" || !isLoopback(u.Hostname()) {
		return nil, errors.New("-dynamodb must be an http:// URL with a loopback IP address")
	}
	dialer := &net.Dialer{}
	transport := &http.Transport{DialContext: func(ctx context.Context, network, addr string) (net.Conn, error) {
		host, _, err := net.SplitHostPort(addr)
		if err != nil || !isLoopback(host) {
			return nil, errNotLoopback
		}
		return dialer.DialContext(ctx, network, addr)
	}}
	return dynamodb.New(dynamodb.Options{
		Region:       "local",
		BaseEndpoint: &endpoint,
		HTTPClient:   &http.Client{Transport: transport},
		Credentials: aws.CredentialsProviderFunc(func(context.Context) (aws.Credentials, error) {
			return aws.Credentials{AccessKeyID: "fake", SecretAccessKey: "fake"}, nil
		}),
	}), nil
}

func createTable(ctx context.Context, db *dynamodb.Client, name string) error {
	_, err := db.CreateTable(ctx, &dynamodb.CreateTableInput{
		TableName:   &name,
		BillingMode: types.BillingModePayPerRequest,
		AttributeDefinitions: []types.AttributeDefinition{
			{AttributeName: new("pk"), AttributeType: types.ScalarAttributeTypeS},
			{AttributeName: new("sk"), AttributeType: types.ScalarAttributeTypeS},
		},
		KeySchema: []types.KeySchemaElement{
			{AttributeName: new("pk"), KeyType: types.KeyTypeHash},
			{AttributeName: new("sk"), KeyType: types.KeyTypeRange},
		},
	})
	if _, exists := errors.AsType[*types.ResourceInUseException](err); exists {
		return nil
	}
	return err
}

type service struct {
	handler http.Handler
	google  *fakeGoogle
	db      *dynamodb.Client
}

// newService builds the whole service with keys made in memory and the fake Google issuer, creating the
// table if it is missing.
func newService(ctx context.Context, endpoint, table string, clock func() time.Time, logs io.Writer) (*service, error) {
	db, err := dynamoClient(endpoint)
	if err != nil {
		return nil, err
	}
	signer, err := localkeys.NewSigner()
	if err != nil {
		return nil, err
	}
	mac, err := localkeys.NewMAC()
	if err != nil {
		return nil, err
	}
	accountMAC, err := localkeys.NewMAC()
	if err != nil {
		return nil, err
	}
	google, err := newFakeGoogle(clock)
	if err != nil {
		return nil, err
	}
	api, err := app.New(app.Config{
		Log: slog.New(slog.NewJSONHandler(logs, nil)), Store: store.New(db, table, store.WithClock(clock)),
		Signer: signer, MAC: mac, AccountMAC: accountMAC,
		GoogleClientID: localClientID, Issuer: "local-issuer", Audience: "local-audience",
		Transport: google, Clock: clock,
		Deletions: app.NoDeletionRecords{}, // stand-in until the store can look up deletion records
	})
	if err != nil {
		return nil, err
	}
	if err := createTable(ctx, db, table); err != nil {
		return nil, err
	}
	handler := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		// Before anything else: a web page could otherwise reach the fake sign-in by DNS rebinding.
		if !isLocalHost(r.Host) {
			http.Error(w, "host not allowed", http.StatusForbidden)
			return
		}
		if r.URL.EscapedPath() == localGoogleRoute {
			google.ServeHTTP(w, r)
			return
		}
		api.ServeHTTP(w, r)
	})
	return &service{handler, google, db}, nil
}
