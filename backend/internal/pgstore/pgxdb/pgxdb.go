// Package pgxdb is the db.DB driver over a direct connection, for tests and local runs only.
// It refuses any server that is not on this machine.
package pgxdb

import (
	"context"
	"errors"
	"net"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgconn"
	"github.com/jackc/pgx/v5/pgxpool"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
)

var (
	// ErrNotLocal means the connection string names a server that is not a loopback address or a Unix socket.
	ErrNotLocal = errors.New("pgxdb: the server is not local")
	// ErrConfig means the connection string could not be used. It is never quoted.
	ErrConfig = errors.New("pgxdb: bad connection string")
)

const rollbackTimeout = 5 * time.Second

// DB is a pool of local connections.
type DB struct{ pool *pgxpool.Pool }

// Open makes a pool. It connects on first use. Call Close when done.
func Open(ctx context.Context, connString string) (*DB, error) {
	config, err := pgxpool.ParseConfig(connString)
	if err != nil {
		return nil, ErrConfig
	}
	c := config.ConnConfig
	hosts := []string{c.Host}
	for _, f := range c.Fallbacks {
		hosts = append(hosts, f.Host)
	}
	for _, h := range hosts {
		if !localHost(h) {
			return nil, ErrNotLocal
		}
	}
	// Traffic never leaves the machine, so no TLS and no other address to fall back to.
	c.TLSConfig, c.Fallbacks = nil, nil
	c.DialFunc = dialLocal
	pool, err := pgxpool.NewWithConfig(ctx, config)
	if err != nil {
		return nil, ErrConfig
	}
	return &DB{pool}, nil
}

func localHost(host string) bool {
	if host == "localhost" || (len(host) > 0 && host[0] == '/') {
		return true
	}
	ip := net.ParseIP(host)
	return ip != nil && ip.IsLoopback()
}

// dialLocal checks the resolved address, whatever name led to it.
func dialLocal(ctx context.Context, network, addr string) (net.Conn, error) {
	if network != "unix" {
		host, _, err := net.SplitHostPort(addr)
		if ip := net.ParseIP(host); err != nil || ip == nil || !ip.IsLoopback() {
			return nil, ErrNotLocal
		}
	}
	return (&net.Dialer{}).DialContext(ctx, network, addr)
}

// Close closes every connection.
func (d *DB) Close() { d.pool.Close() }

// Query runs one statement in its own transaction.
func (d *DB) Query(ctx context.Context, sql string, args db.Args) ([]db.Row, error) {
	return query(ctx, d.pool, sql, args)
}

// InTx runs fn in one READ COMMITTED transaction.
func (d *DB) InTx(ctx context.Context, fn func(db.Querier) error) error {
	t, err := d.pool.BeginTx(ctx, pgx.TxOptions{IsoLevel: pgx.ReadCommitted})
	if err != nil {
		return failure(err)
	}
	defer func() {
		ctx, cancel := context.WithTimeout(context.WithoutCancel(ctx), rollbackTimeout)
		defer cancel()
		_ = t.Rollback(ctx) // does nothing after a commit
	}()
	if err := fn(tx{t}); err != nil {
		return err
	}
	if err := t.Commit(ctx); err != nil {
		return failure(err)
	}
	return nil
}

type tx struct{ pgx.Tx }

func (t tx) Query(ctx context.Context, sql string, args db.Args) ([]db.Row, error) {
	return query(ctx, t.Tx, sql, args)
}

type runner interface {
	Query(ctx context.Context, sql string, args ...any) (pgx.Rows, error)
}

func query(ctx context.Context, r runner, sql string, args db.Args) ([]db.Row, error) {
	text, values, err := rewrite(sql, args)
	if err != nil {
		return nil, err
	}
	rows, err := r.Query(ctx, text, values...)
	if err != nil {
		return nil, failure(err)
	}
	defer rows.Close()
	out := []db.Row{}
	for rows.Next() {
		row, err := rows.Values()
		if err != nil {
			return nil, failure(err)
		}
		for _, v := range row {
			switch v.(type) {
			case nil, string, int64, bool:
			default:
				return nil, db.NewError("UnsupportedResult", "", false, nil)
			}
		}
		out = append(out, db.Row(row))
	}
	if err := rows.Err(); err != nil {
		return nil, failure(err)
	}
	return out, nil
}

// failure keeps only the SQLSTATE of a server error. Anything else is a lost or failed connection.
func failure(err error) error {
	var server *pgconn.PgError
	if errors.As(err, &server) {
		return db.NewError(server.Code, "", db.BusyState(server.Code), err)
	}
	return db.NewError("ConnectionFailed", "", true, err)
}
