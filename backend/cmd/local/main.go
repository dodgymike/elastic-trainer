// Command local serves the API over plain HTTP for development. It is never deployed.
package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"log/slog"
	"net"
	"net/http"
	"net/url"
	"os"
	"os/signal"
	"syscall"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/pgxdb"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/schema"
)

const shutdownTimeout = 10 * time.Second

func main() {
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	context.AfterFunc(ctx, stop) // a second signal kills the process

	err := run(ctx, os.Args[1:], os.Stdout)
	if err != nil && !errors.Is(err, flag.ErrHelp) {
		fmt.Fprintln(os.Stderr, "local:", err)
		os.Exit(1)
	}
}

// run serves until ctx is cancelled, then shuts down gracefully. Logs go to out.
func run(ctx context.Context, args []string, out io.Writer) error {
	flags := flag.NewFlagSet("local", flag.ContinueOnError)
	addr := flags.String("addr", "127.0.0.1:8080", "loopback address to listen on")
	database := flags.String("database", "", "PostgreSQL on this machine: the app login's URL (required)")
	owner := flags.String("owner", "", "the owner login's URL; when given, the schema is applied first")
	flags.SetOutput(io.Discard) // its messages repeat what was typed, which may be a URL with a password
	switch err := flags.Parse(args); {
	case errors.Is(err, flag.ErrHelp):
		flags.SetOutput(os.Stderr)
		flags.PrintDefaults()
		return err
	case err != nil:
		return errors.New("unknown or incomplete flag; -h lists them")
	}
	// The fake sign-in must not be reachable from another machine.
	if host, _, err := net.SplitHostPort(*addr); err != nil || !isLoopback(host) {
		return fmt.Errorf("-addr: %w", errNotLoopback)
	}
	listener, err := net.Listen("tcp", *addr)
	if err != nil {
		return err
	}
	defer listener.Close()

	pool, err := openDatabase(ctx, *database, *owner)
	if err != nil {
		return err
	}
	defer pool.Close()
	svc, err := newService(pool, time.Now, out)
	if err != nil {
		return err
	}
	logger := slog.New(slog.NewJSONHandler(out, nil))
	server := newServer(svc.handler)
	logger.Info("listening", "addr", listener.Addr().String())

	served := make(chan error, 1)
	go func() { served <- server.Serve(listener) }()
	select {
	case err := <-served:
		return err
	case <-ctx.Done():
	}

	shutdownCtx, cancel := context.WithTimeout(context.Background(), shutdownTimeout)
	defer cancel()
	if err := server.Shutdown(shutdownCtx); err != nil {
		return errors.Join(err, server.Close())
	}
	return nil
}

// openDatabase connects as the app login, on first use, after applying the schema if ownerURL is given.
// Its errors never quote a URL.
func openDatabase(ctx context.Context, appURL, ownerURL string) (*pgxdb.DB, error) {
	if appURL == "" {
		return nil, errors.New("-database is required")
	}
	if ownerURL != "" {
		if err := migrate(ctx, appURL, ownerURL); err != nil {
			return nil, err
		}
	}
	pool, err := pgxdb.Open(ctx, appURL)
	if err != nil {
		return nil, fmt.Errorf("-database: %w", err)
	}
	return pool, nil
}

// migrate applies the schema as the owner and gives the login named in appURL its rights.
func migrate(ctx context.Context, appURL, ownerURL string) error {
	u, err := url.Parse(appURL)
	if err != nil || u.User == nil {
		return errors.New("-database must be a URL naming the app login")
	}
	owner, err := pgxdb.Open(ctx, ownerURL)
	if err != nil {
		return fmt.Errorf("-owner: %w", err)
	}
	defer owner.Close()
	if _, err := schema.Migrate(ctx, owner, u.User.Username()); err != nil {
		return fmt.Errorf("applying the schema: %w", err)
	}
	return nil
}

func newServer(handler http.Handler) *http.Server {
	return &http.Server{
		Handler:           handler,
		ReadHeaderTimeout: 5 * time.Second,
		ReadTimeout:       15 * time.Second,
		WriteTimeout:      15 * time.Second,
		IdleTimeout:       60 * time.Second,
		MaxHeaderBytes:    16 * 1024,
		// net/http logs client addresses here.
		ErrorLog:                     log.New(io.Discard, "", 0),
		DisableGeneralOptionsHandler: true, // so "OPTIONS *" gets a contract reply too
	}
}
