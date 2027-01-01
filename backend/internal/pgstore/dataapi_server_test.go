// The Data API driver over a fake client that runs the statements on the real test server, binding each
// parameter with the type its Data API field carries.
package pgstore_test

import (
	"context"
	"errors"
	"fmt"
	"regexp"
	"strconv"
	"sync"
	"testing"
	"time"

	"github.com/aws/aws-sdk-go-v2/service/rdsdata"
	"github.com/aws/aws-sdk-go-v2/service/rdsdata/types"
	"github.com/jackc/pgx/v5/pgconn"
	"github.com/jackc/pgx/v5/pgxpool"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/dataapi"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/pgtest"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/schema"
)

const (
	oidBool   = 16
	oidBigint = 20
	oidText   = 25
)

type serverClient struct {
	t    *testing.T
	pool *pgxpool.Pool

	mu                 sync.Mutex
	open               map[string]*pgxpool.Conn
	begun, ended, sent int
}

func newServerClient(t *testing.T, url string) *serverClient {
	t.Helper()
	pool, err := pgxpool.New(t.Context(), url)
	if err != nil {
		t.Fatal("cannot connect")
	}
	c := &serverClient{t: t, pool: pool, open: map[string]*pgxpool.Conn{}}
	t.Cleanup(func() {
		if len(c.open) != 0 || c.begun != c.ended {
			t.Errorf("%d transactions begun, %d ended", c.begun, c.ended)
		}
		for _, conn := range c.open { // or Close would wait for them for ever
			_ = conn.Hijack().Close(context.Background())
		}
		pool.Close()
	})
	return c
}

// quoted text and comments are left alone.
var named = regexp.MustCompile(`'[^']*'|"[^"]*"|--[^\n]*|:([A-Za-z]\w*)`)

func (c *serverClient) ExecuteStatement(ctx context.Context, in *rdsdata.ExecuteStatementInput, _ ...func(*rdsdata.Options)) (*rdsdata.ExecuteStatementOutput, error) {
	fields := map[string]types.Field{}
	for _, p := range in.Parameters {
		fields[*p.Name] = p.Value
	}
	var values [][]byte
	var oids []uint32
	position := map[string]int{}
	sql := named.ReplaceAllStringFunc(*in.Sql, func(m string) string {
		if m[0] != ':' {
			return m
		}
		name := m[1:]
		if n, ok := position[name]; ok {
			return "$" + strconv.Itoa(n)
		}
		var value []byte
		var oid uint32
		switch f := fields[name].(type) {
		case *types.FieldMemberStringValue:
			value, oid = append([]byte{}, f.Value...), oidText
		case *types.FieldMemberLongValue:
			value, oid = strconv.AppendInt(nil, f.Value, 10), oidBigint
		case *types.FieldMemberBooleanValue:
			value, oid = strconv.AppendBool(nil, f.Value), oidBool
		case *types.FieldMemberIsNull:
		default:
			c.t.Errorf("no usable parameter %q", name)
		}
		values, oids = append(values, value), append(oids, oid)
		position[name] = len(values)
		return "$" + strconv.Itoa(len(values))
	})
	if len(position) != len(fields) {
		c.t.Errorf("%d parameters for %d placeholders", len(fields), len(position))
	}

	c.mu.Lock()
	c.sent++
	var conn *pgxpool.Conn
	if in.TransactionId != nil {
		conn = c.open[*in.TransactionId]
	}
	c.mu.Unlock()
	if conn == nil {
		if in.TransactionId != nil {
			return nil, &types.TransactionNotFoundException{}
		}
		var err error
		if conn, err = c.pool.Acquire(ctx); err != nil {
			return nil, err
		}
		defer conn.Release()
	}
	// The extended protocol, which like the Data API takes one statement only.
	result := conn.Conn().PgConn().ExecParams(ctx, sql, values, oids, nil, nil).Read()
	if err := result.Err; err != nil {
		var server *pgconn.PgError
		if errors.As(err, &server) {
			message := fmt.Sprintf("ERROR: %s; SQLState: %s", server.Message, server.Code)
			return nil, &types.DatabaseErrorException{Message: &message}
		}
		return nil, err
	}
	out := &rdsdata.ExecuteStatementOutput{}
	for _, row := range result.Rows {
		var record []types.Field
		for i, v := range row {
			switch oid := result.FieldDescriptions[i].DataTypeOID; {
			case v == nil:
				record = append(record, &types.FieldMemberIsNull{Value: true})
			case oid == oidText:
				record = append(record, &types.FieldMemberStringValue{Value: string(v)})
			case oid == oidBigint:
				n, err := strconv.ParseInt(string(v), 10, 64)
				if err != nil {
					c.t.Error(err)
				}
				record = append(record, &types.FieldMemberLongValue{Value: n})
			case oid == oidBool:
				record = append(record, &types.FieldMemberBooleanValue{Value: string(v) == "t"})
			default:
				c.t.Errorf("a column of type %d in %s", oid, sql)
			}
		}
		out.Records = append(out.Records, record)
	}
	return out, nil
}

func (c *serverClient) BeginTransaction(ctx context.Context, _ *rdsdata.BeginTransactionInput, _ ...func(*rdsdata.Options)) (*rdsdata.BeginTransactionOutput, error) {
	conn, err := c.pool.Acquire(ctx)
	if err != nil {
		return nil, err
	}
	if _, err := conn.Exec(ctx, "BEGIN"); err != nil {
		conn.Release()
		return nil, err
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	c.begun++
	id := "tx" + strconv.Itoa(c.begun)
	c.open[id] = conn
	return &rdsdata.BeginTransactionOutput{TransactionId: &id}, nil
}

func (c *serverClient) end(ctx context.Context, id, sql string) error {
	c.mu.Lock()
	conn := c.open[id]
	delete(c.open, id)
	if conn != nil {
		c.ended++
	}
	c.mu.Unlock()
	if conn == nil {
		return &types.TransactionNotFoundException{}
	}
	defer conn.Release()
	_, err := conn.Exec(ctx, sql)
	return err
}

func (c *serverClient) CommitTransaction(ctx context.Context, in *rdsdata.CommitTransactionInput, _ ...func(*rdsdata.Options)) (*rdsdata.CommitTransactionOutput, error) {
	return &rdsdata.CommitTransactionOutput{}, c.end(ctx, *in.TransactionId, "COMMIT")
}

func (c *serverClient) RollbackTransaction(ctx context.Context, in *rdsdata.RollbackTransactionInput, _ ...func(*rdsdata.Options)) (*rdsdata.RollbackTransactionOutput, error) {
	return &rdsdata.RollbackTransactionOutput{}, c.end(ctx, *in.TransactionId, "ROLLBACK")
}

// Migrate, Verify and every store operation through the Data API driver.
func TestDataAPIAgainstTheServer(t *testing.T) {
	env := pgtest.NewWith(t, pgtest.Setup{Unmigrated: true})
	ownerClient, appClient := newServerClient(t, env.OwnerURL), newServerClient(t, env.AppURL)
	owner := dataapi.New(ownerClient, "cluster", "owner-secret", "db")
	for i, files := range []int{4, 0} {
		applied, err := schema.Migrate(t.Context(), owner, env.AppLogin)
		if err != nil || applied != files {
			t.Fatalf("Migrate %d = %d, %v", i, applied, err)
		}
	}
	checks, err := schema.Verify(t.Context(), owner, env.AppLogin)
	want(t, err, nil)
	for _, c := range checks {
		if !c.OK {
			t.Errorf("not ok: %s", c.Name)
		}
	}
	// A migration that is refused rolls its transaction back.
	_, err = schema.Migrate(t.Context(), owner, "no_such_login")
	want(t, err, schema.ErrLogin)

	app := dataapi.New(appClient, "cluster", "app-secret", "db")
	everyOperation(t, env, app)
	if appClient.sent < 40 || appClient.begun != 0 {
		t.Fatalf("%d statements, %d transactions", appClient.sent, appClient.begun)
	}
	// Uploads and their replies through the same fields.
	s := pgstore.New(app, pgstore.WithClock(func() time.Time { return testNow }))
	u, err := s.FindOrCreateUser(t.Context(), env.GoogleKey())
	want(t, err, nil)
	full := batch("a", "b")
	full[0].Exercises = manyExercises(100)
	for _, expected := range []int{0, 2} {
		ids, err := s.PutNew(t.Context(), u.ID, testNow.Add(time.Duration(expected)*time.Second), full)
		want(t, err, nil)
		if len(ids) != expected {
			t.Fatalf("existing = %v", ids)
		}
	}
}
