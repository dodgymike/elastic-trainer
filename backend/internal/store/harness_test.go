package store

import (
	"context"
	"errors"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"strings"
	"testing"

	"github.com/aws/aws-sdk-go-v2/aws"
	"github.com/aws/aws-sdk-go-v2/service/dynamodb"
	"github.com/aws/aws-sdk-go-v2/service/dynamodb/types"
)

const endpointEnv = "STORE_TEST_DYNAMODB_ENDPOINT"

var errNotLoopback = errors.New("test client refuses a non-loopback address")

func isLoopback(host string) bool {
	ip := net.ParseIP(host)
	return ip != nil && ip.IsLoopback()
}

// loopbackTransport dials loopback IPs only and uses no proxy.
func loopbackTransport() *http.Transport {
	dialer := &net.Dialer{}
	return &http.Transport{DialContext: func(ctx context.Context, network, addr string) (net.Conn, error) {
		host, _, err := net.SplitHostPort(addr)
		if err != nil || !isLoopback(host) {
			return nil, errNotLoopback
		}
		return dialer.DialContext(ctx, network, addr)
	}}
}

func fakeOptions(endpoint string, rt http.RoundTripper) dynamodb.Options {
	return dynamodb.Options{
		Region:       "local",
		BaseEndpoint: &endpoint,
		HTTPClient:   &http.Client{Transport: rt},
		Credentials: aws.CredentialsProviderFunc(func(context.Context) (aws.Credentials, error) {
			return aws.Credentials{AccessKeyID: "fake", SecretAccessKey: "fake"}, nil
		}),
	}
}

// clientFor refuses any endpoint that is not a loopback IP, before a client exists.
func clientFor(endpoint string, rt http.RoundTripper) (*dynamodb.Client, error) {
	u, err := url.Parse(endpoint)
	if err != nil || !isLoopback(u.Hostname()) {
		return nil, errNotLoopback
	}
	return dynamodb.New(fakeOptions(endpoint, rt)), nil
}

// localClient can only reach a loopback address, with made-up credentials and no ambient AWS config.
func localClient(t *testing.T) *dynamodb.Client {
	t.Helper()
	endpoint := os.Getenv(endpointEnv)
	if endpoint == "" {
		t.Skip(endpointEnv + " is not set: DynamoDB Local tests skipped")
	}
	transport := loopbackTransport()
	t.Cleanup(transport.CloseIdleConnections)
	client, err := clientFor(endpoint, transport)
	if err != nil {
		t.Fatal(endpointEnv + " must be a URL with a loopback IP address")
	}
	return client
}

func newTable(t *testing.T, client *dynamodb.Client) string {
	t.Helper()
	name := "store-test-" + newID()
	_, err := client.CreateTable(context.Background(), &dynamodb.CreateTableInput{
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
	if err != nil {
		t.Fatalf("create table: %v", err)
	}
	t.Cleanup(func() {
		if _, err := client.DeleteTable(context.Background(), &dynamodb.DeleteTableInput{TableName: &name}); err != nil {
			t.Errorf("delete table: %v", err)
		}
	})
	return name
}

func want(t *testing.T, got, expected error) {
	t.Helper()
	if !errors.Is(got, expected) {
		t.Fatalf("error = %v, want %v", got, expected)
	}
}

func TestHarnessRefusesNonLoopback(t *testing.T) {
	// A hostile environment must change nothing.
	for k, v := range map[string]string{
		"AWS_ENDPOINT_URL": "https://example.invalid", "AWS_ENDPOINT_URL_DYNAMODB": "https://example.invalid",
		"AWS_ACCESS_KEY_ID": "fromenv", "AWS_SECRET_ACCESS_KEY": "fromenv", "AWS_REGION": "eu-west-1",
		"AWS_PROFILE": "fromenv", "HTTP_PROXY": "http://example.invalid:1", "HTTPS_PROXY": "http://example.invalid:1",
	} {
		t.Setenv(k, v)
	}
	for _, endpoint := range []string{
		"https://dynamodb.eu-west-1.amazonaws.com", "http://192.0.2.1:8000", "http://localhost:8000",
		"http://127.0.0.1.example.invalid", "127.0.0.1:8000", "", "://",
	} {
		if c, err := clientFor(endpoint, loopbackTransport()); err == nil || c != nil {
			t.Errorf("endpoint %q was accepted", endpoint)
		}
	}
	transport := loopbackTransport()
	for _, addr := range []string{"192.0.2.1:80", "example.invalid:443", "localhost:80", "[2001:db8::1]:80", "nonsense"} {
		if conn, err := transport.DialContext(context.Background(), "tcp", addr); conn != nil || !errors.Is(err, errNotLoopback) {
			t.Errorf("dial %q: %v", addr, err)
		}
	}
	_, err := (&http.Client{Transport: transport}).Get("http://192.0.2.1/")
	want(t, err, errNotLoopback)

	// The client goes to its own endpoint with its own credentials, whatever the environment says.
	var auth string
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		auth = r.Header.Get("Authorization")
		_, _ = w.Write([]byte("{}"))
	}))
	defer server.Close()
	defer transport.CloseIdleConnections()
	client, err := clientFor(server.URL, transport)
	want(t, err, nil)
	_, err = New(client, "t").GetUser(context.Background(), newID())
	want(t, err, ErrNotFound)
	if !strings.Contains(auth, "Credential=fake/") || !strings.Contains(auth, "/local/dynamodb/") {
		t.Fatalf("request was not signed with the made-up credentials: %q", auth)
	}
}
