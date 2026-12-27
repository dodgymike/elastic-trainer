// Package dataapi is the db.DB driver for PostgreSQL (Aurora) over the RDS Data API.
package dataapi

import (
	"context"
	"maps"
	"slices"
	"time"

	"github.com/aws/aws-sdk-go-v2/service/rdsdata"
	"github.com/aws/aws-sdk-go-v2/service/rdsdata/types"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
)

// Client is the part of the RDS Data API client the driver uses. *rdsdata.Client implements it.
type Client interface {
	ExecuteStatement(context.Context, *rdsdata.ExecuteStatementInput, ...func(*rdsdata.Options)) (*rdsdata.ExecuteStatementOutput, error)
	BeginTransaction(context.Context, *rdsdata.BeginTransactionInput, ...func(*rdsdata.Options)) (*rdsdata.BeginTransactionOutput, error)
	CommitTransaction(context.Context, *rdsdata.CommitTransactionInput, ...func(*rdsdata.Options)) (*rdsdata.CommitTransactionOutput, error)
	RollbackTransaction(context.Context, *rdsdata.RollbackTransactionInput, ...func(*rdsdata.Options)) (*rdsdata.RollbackTransactionOutput, error)
}

// rollbackTimeout bounds a rollback, which runs even when the caller's context has ended.
const rollbackTimeout = 5 * time.Second

// DB reaches one database with one login. It is safe for concurrent use.
type DB struct {
	client                  Client
	cluster, secret, dbName string
}

// New returns a DB for the cluster and database, signing in with the login held in the secret.
func New(client Client, clusterARN, secretARN, database string) *DB {
	return &DB{client: client, cluster: clusterARN, secret: secretARN, dbName: database}
}

// Query runs one statement in its own transaction.
func (d *DB) Query(ctx context.Context, sql string, args db.Args) ([]db.Row, error) {
	return d.execute(ctx, nil, sql, args)
}

// InTx runs fn in one transaction, which is always ended.
func (d *DB) InTx(ctx context.Context, fn func(db.Querier) error) error {
	begun, err := d.client.BeginTransaction(ctx, &rdsdata.BeginTransactionInput{
		ResourceArn: &d.cluster, SecretArn: &d.secret, Database: &d.dbName,
	}, markLost)
	if err != nil {
		return failure(ctx, err)
	}
	if begun.TransactionId == nil {
		return db.NewError("MalformedReply", "", false, nil)
	}
	committed := false
	defer func() {
		if committed {
			return
		}
		ctx, cancel := context.WithTimeout(context.WithoutCancel(ctx), rollbackTimeout)
		defer cancel()
		// Best effort: a transaction that cannot be reached expires by itself.
		_, _ = d.client.RollbackTransaction(ctx, &rdsdata.RollbackTransactionInput{
			ResourceArn: &d.cluster, SecretArn: &d.secret, TransactionId: begun.TransactionId,
		})
	}()
	if err := fn(&tx{d, begun.TransactionId}); err != nil {
		return err
	}
	if _, err := d.client.CommitTransaction(ctx, &rdsdata.CommitTransactionInput{
		ResourceArn: &d.cluster, SecretArn: &d.secret, TransactionId: begun.TransactionId,
	}, markLost); err != nil {
		return failure(ctx, err)
	}
	committed = true
	return nil
}

type tx struct {
	d  *DB
	id *string
}

func (t *tx) Query(ctx context.Context, sql string, args db.Args) ([]db.Row, error) {
	return t.d.execute(ctx, t.id, sql, args)
}

func (d *DB) execute(ctx context.Context, txID *string, sql string, args db.Args) ([]db.Row, error) {
	params := make([]types.SqlParameter, 0, len(args))
	for _, name := range slices.Sorted(maps.Keys(args)) {
		var value types.Field
		switch v := args[name].(type) {
		case nil:
			value = &types.FieldMemberIsNull{Value: true}
		case string:
			value = &types.FieldMemberStringValue{Value: v}
		case int64:
			value = &types.FieldMemberLongValue{Value: v}
		case bool:
			value = &types.FieldMemberBooleanValue{Value: v}
		default:
			return nil, db.NewError("UnsupportedParameter", "", false, nil)
		}
		params = append(params, types.SqlParameter{Name: &name, Value: value})
	}
	out, err := d.client.ExecuteStatement(ctx, &rdsdata.ExecuteStatementInput{
		ResourceArn: &d.cluster, SecretArn: &d.secret, Database: &d.dbName,
		Sql: &sql, Parameters: params, TransactionId: txID,
	}, markLost)
	if err != nil {
		return nil, failure(ctx, err)
	}
	rows := make([]db.Row, len(out.Records))
	for i, record := range out.Records {
		row := make(db.Row, len(record))
		for j, field := range record {
			switch f := field.(type) {
			case *types.FieldMemberIsNull:
			case *types.FieldMemberStringValue:
				row[j] = f.Value
			case *types.FieldMemberLongValue:
				row[j] = f.Value
			case *types.FieldMemberBooleanValue:
				row[j] = f.Value
			default:
				return nil, db.NewError("UnsupportedResult", "", false, nil)
			}
		}
		rows[i] = row
	}
	return rows, nil
}
