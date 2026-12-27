package session

// Everything specific to DynamoDB Local is here.

import (
	"context"
	"crypto/rand"
	"encoding/base64"
	"errors"
	"net"
	"net/http"
	"net/url"
	"os"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"testing"
	"time"

	"github.com/aws/aws-sdk-go-v2/aws"
	sdkretry "github.com/aws/aws-sdk-go-v2/aws/retry"
	"github.com/aws/aws-sdk-go-v2/service/dynamodb"
	"github.com/aws/aws-sdk-go-v2/service/dynamodb/types"

	"github.com/dodgymike/elastic-trainer/backend/internal/store"
)

const endpointEnv = "STORE_TEST_DYNAMODB_ENDPOINT"

func init() { harnesses = append(harnesses, harness{endpointEnv, startDynamoDB}) }

func isLoopback(host string) bool {
	ip := net.ParseIP(host)
	return ip != nil && ip.IsLoopback()
}

func loopbackTransport(t *testing.T) *http.Transport {
	dialer := &net.Dialer{}
	tr := &http.Transport{DialContext: func(ctx context.Context, network, addr string) (net.Conn, error) {
		host, _, err := net.SplitHostPort(addr)
		if err != nil || !isLoopback(host) {
			return nil, errors.New("test client refuses a non-loopback address")
		}
		return dialer.DialContext(ctx, network, addr)
	}}
	t.Cleanup(tr.CloseIdleConnections)
	return tr
}

func options(rt http.RoundTripper) dynamodb.Options {
	return dynamodb.Options{
		Region:       "local",
		BaseEndpoint: new(os.Getenv(endpointEnv)),
		HTTPClient:   &http.Client{Transport: rt},
		Credentials: aws.CredentialsProviderFunc(func(context.Context) (aws.Credentials, error) {
			return aws.Credentials{AccessKeyID: "fake", SecretAccessKey: "fake"}, nil
		}),
	}
}

// dynamo is a table of its own on the real store. The store has no deletion record, so records are kept here.
type dynamo struct {
	client  *dynamodb.Client
	table   string
	clock   func() time.Time
	records sync.Map
}

// recorded is a store plus the harness's deletion records. Its IsDeleted shadows any the store gains.
type recorded struct {
	*store.Store
	d *dynamo
}

func (r recorded) IsDeleted(ctx context.Context, user string) (bool, error) {
	_, ok := r.d.records.Load(user)
	return ok, ctx.Err()
}

func startDynamoDB(t *testing.T, clock func() time.Time) backend {
	t.Helper()
	if u, err := url.Parse(os.Getenv(endpointEnv)); err != nil || !isLoopback(u.Hostname()) {
		t.Fatal(endpointEnv + " must be a URL with a loopback IP address")
	}
	d := &dynamo{client: dynamodb.New(options(loopbackTransport(t))), table: "session-test-" + newID(), clock: clock}
	_, err := d.client.CreateTable(context.Background(), &dynamodb.CreateTableInput{
		TableName:   &d.table,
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
		if _, err := d.client.DeleteTable(context.Background(), &dynamodb.DeleteTableInput{TableName: &d.table}); err != nil {
			t.Errorf("delete table: %v", err)
		}
	})
	return d
}

func (d *dynamo) over(c *dynamodb.Client) recorded {
	return recorded{store.New(c, d.table, store.WithClock(d.clock)), d}
}

func (d *dynamo) store() Store { return d.over(d.client) }

func (d *dynamo) newUser(t *testing.T) string {
	b := make([]byte, 32)
	rand.Read(b)
	subject := "1." + base64.RawURLEncoding.EncodeToString(b)
	return must(d.over(d.client).FindOrCreateUser(context.Background(), subject)).ID
}

func str(v string) types.AttributeValue { return &types.AttributeValueMemberS{Value: v} }
func num(v int64) types.AttributeValue {
	return &types.AttributeValueMemberN{Value: strconv.FormatInt(v, 10)}
}

func itemKey(user, sk string) map[string]types.AttributeValue {
	return map[string]types.AttributeValue{"pk": str("USER#" + user), "sk": str(sk)}
}

// putFamily writes the raw item (layout in the store's families file).
func (d *dynamo) putFamily(t *testing.T, user, family string, f stored) {
	it := itemKey(user, "FAMILY#"+family)
	it["generation"], it["createdAt"], it["expiresAt"] = num(f.gen), num(f.created), num(f.expires)
	it["used"] = &types.AttributeValueMemberBOOL{Value: f.used}
	must(d.client.PutItem(context.Background(), &dynamodb.PutItemInput{TableName: &d.table, Item: it}))
}

func (d *dynamo) readFamily(t *testing.T, user, family string) stored {
	t.Helper()
	out := must(d.client.GetItem(context.Background(), &dynamodb.GetItemInput{
		TableName: &d.table, Key: itemKey(user, "FAMILY#"+family), ConsistentRead: new(true)}))
	it := out.Item
	if len(it) == 0 {
		return stored{}
	}
	if len(it) != 6 {
		t.Fatalf("family item has %d attributes, want 6", len(it))
	}
	number := func(name string) int64 {
		return must(strconv.ParseInt(it[name].(*types.AttributeValueMemberN).Value, 10, 64))
	}
	return stored{number("generation"), it["used"].(*types.AttributeValueMemberBOOL).Value, number("createdAt"), number("expiresAt")}
}

// keys lists the sort keys of everything stored for the user.
func (d *dynamo) keys(user string) (sks []string) {
	out := must(d.client.Query(context.Background(), &dynamodb.QueryInput{
		TableName: &d.table, ConsistentRead: new(true), KeyConditionExpression: new("pk = :pk"),
		ExpressionAttributeValues: map[string]types.AttributeValue{":pk": str("USER#" + user)}}))
	for _, it := range out.Items {
		sks = append(sks, it["sk"].(*types.AttributeValueMemberS).Value)
	}
	return sks
}

func (d *dynamo) account(t *testing.T, user string) (exists bool, families int) {
	for _, sk := range d.keys(user) {
		switch {
		case sk == "PROFILE":
			exists = true
		case strings.HasPrefix(sk, "FAMILY#"):
			families++
		default:
			t.Fatalf("unexpected item for the user: %s", sk)
		}
	}
	return exists, families
}

// deleteAccount is called between the service's store calls, so to the service it happens at once.
func (d *dynamo) deleteAccount(t *testing.T, user string) {
	d.records.Store(user, true)
	for _, sk := range d.keys(user) {
		must(d.client.DeleteItem(context.Background(), &dynamodb.DeleteItemInput{TableName: &d.table, Key: itemKey(user, sk)}))
	}
}

type roundTrip func(*http.Request) (*http.Response, error)

func (f roundTrip) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

// dropping is a store whose first request matching drop is applied and its reply lost. sent lists the requests.
func (d *dynamo) dropping(t *testing.T, retried bool, drop func(i int, op string) bool) (Store, *[]string, *bool) {
	transport := loopbackTransport(t)
	sent, lost := new([]string), new(bool)
	o := options(roundTrip(func(r *http.Request) (*http.Response, error) {
		res, err := transport.RoundTrip(r)
		_, op, _ := strings.Cut(r.Header.Get("X-Amz-Target"), ".")
		*sent = append(*sent, op)
		if err == nil && !*lost && drop(len(*sent)-1, op) {
			*lost = true
			res.Body.Close()
			return nil, syscall.ECONNRESET
		}
		return res, err
	}))
	o.Retryer = aws.NopRetryer{}
	if retried {
		o.Retryer = sdkretry.NewStandard(func(o *sdkretry.StandardOptions) {
			o.Backoff = sdkretry.BackoffDelayerFunc(func(int, error) (time.Duration, error) { return 0, nil })
		})
	}
	return d.over(dynamodb.New(o)), sent, lost
}

func (d *dynamo) lossy(t *testing.T, retried bool) (Store, func() bool) {
	st, _, lost := d.dropping(t, retried, func(_ int, op string) bool { return op != "GetItem" && op != "Query" })
	return st, func() bool { return *lost }
}

// Every request this store makes for a refresh, reads included, with its reply lost in turn.
func TestLostReplyOnTheWire(t *testing.T) {
	w := newWorld(t)
	d, ok := w.be.(*dynamo)
	if !ok {
		t.Skip("another storage harness is in use")
	}
	for _, c := range []struct {
		name  string
		token int64 // the family is at 3
		ops   []string
		next  int64 // generation of the pair; 0 means reuse, which ends signed out
	}{
		{"rotate", 3, []string{"GetItem", "GetItem", "UpdateItem"}, 4},
		{"repeat", 2, []string{"GetItem"}, 3},
		{"reuse", 1, []string{"GetItem", "DeleteItem"}, 0},
	} {
		for i, op := range c.ops {
			for name, retried := range map[string]bool{"SDK retries": true, "SDK gives up": false} {
				t.Run(c.name+"/"+op+strconv.Itoa(i+1)+"/"+name, func(t *testing.T) {
					w.t = t
					user, id := w.family(3, false)
					token := w.token(user, id, c.token)
					st, sent, lost := d.dropping(t, retried, func(j int, _ string) bool { return j == i })
					got, err := w.service(st).Refresh(context.Background(), token)
					if !*lost || (*sent)[i] != op {
						t.Fatalf("requests = %v, want %s at %d", *sent, op, i)
					}
					w.afterLostReply(user, id, token, got, err, retried, c.next)
				})
			}
		}
	}
}
