package main

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json/v2"
	"errors"
	"flag"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

// limit only stops a broken test from hanging; nothing waits for it when passing.
const limit = 30 * time.Second

// lines passes each log record to the test.
type lines chan string

func (l lines) Write(p []byte) (int, error) {
	l <- string(p)
	return len(p), nil
}

func next[T any](t *testing.T, c <-chan T) T {
	t.Helper()
	select {
	case v := <-c:
		return v
	case <-time.After(limit):
		t.Fatal("timed out")
		panic("unreachable")
	}
}

func listeningAddr(t *testing.T, line string) string {
	t.Helper()
	var entry struct {
		Msg  string `json:"msg"`
		Addr string `json:"addr"`
	}
	if err := json.Unmarshal([]byte(line), &entry); err != nil || entry.Msg != "listening" {
		t.Fatalf("first log line %q (%v)", line, err)
	}
	return entry.Addr
}

// noDatabase names a loopback port nothing listens on. The pool connects on first use and start-up asks
// nothing of it, so these tests need no PostgreSQL.
const noDatabase = "postgres://app@127.0.0.1:1/none"

func start(t *testing.T) (addr string, out lines, cancel context.CancelFunc, done chan error) {
	t.Helper()
	ctx, cancel := context.WithCancel(context.Background())
	t.Cleanup(cancel)
	out, done = make(lines, 16), make(chan error, 1)
	args := []string{"-addr", "127.0.0.1:0", "-database", noDatabase}
	go func() { done <- run(ctx, args, out) }()
	return listeningAddr(t, next(t, out)), out, cancel, done
}

func dial(t *testing.T, addr string) net.Conn {
	t.Helper()
	conn, err := net.Dial("tcp", addr)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { conn.Close() })
	conn.SetDeadline(time.Now().Add(limit))
	return conn
}

func readReply(t *testing.T, conn net.Conn) (int, string) {
	t.Helper()
	res, err := http.ReadResponse(bufio.NewReader(conn), nil)
	if err != nil {
		t.Fatal(err)
	}
	defer res.Body.Close()
	body, err := io.ReadAll(res.Body)
	if err != nil {
		t.Fatal(err)
	}
	return res.StatusCode, string(body)
}

func TestServeAndShutDown(t *testing.T) {
	addr, out, cancel, done := start(t)
	if !strings.HasPrefix(addr, "127.0.0.1:") || strings.HasSuffix(addr, ":0") {
		t.Errorf("listening on %q", addr)
	}
	for target, want := range map[string]struct {
		status int
		body   string
	}{
		"GET /v1/health": {200, `{"status":"ok"}`},
		"OPTIONS *":      {404, `{"error":"not_found","message":"no such resource"}`},
	} {
		conn := dial(t, addr)
		io.WriteString(conn, target+" HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
		if status, body := readReply(t, conn); status != want.status || body != want.body {
			t.Errorf("%s: %d %s", target, status, body)
		}
		if line := next(t, out); !strings.Contains(line, `"msg":"request"`) || strings.Contains(line, "127.0.0.1") {
			t.Errorf("log line %q", line)
		}
	}
	cancel()
	if err := next(t, done); err != nil {
		t.Errorf("run returned %v", err)
	}
	if conn, err := net.Dial("tcp", addr); err == nil {
		conn.Close()
		t.Error("still listening after return")
	}
}

func TestShutdownFinishesInFlightRequest(t *testing.T) {
	addr, out, cancel, done := start(t)
	conn := dial(t, addr)
	// net/http holds the reply until the unread body arrives, which keeps the request in flight.
	io.WriteString(conn, "GET /v1/health HTTP/1.1\r\nHost: localhost\r\nContent-Length: 5\r\n\r\n")
	next(t, out) // the handler has run
	cancel()
	// Shutdown has started once new connections are refused.
	for deadline := time.Now().Add(limit); ; time.Sleep(time.Millisecond) {
		probe, err := net.Dial("tcp", addr)
		if err != nil {
			break
		}
		probe.Close()
		if time.Now().After(deadline) {
			t.Fatal("listener never closed")
		}
	}
	select {
	case err := <-done:
		t.Fatalf("run returned %v with a request in flight", err)
	default:
	}
	io.WriteString(conn, "12345")
	if status, body := readReply(t, conn); status != 200 || body != `{"status":"ok"}` {
		t.Errorf("in-flight reply %d %s", status, body)
	}
	if err := next(t, done); err != nil {
		t.Errorf("run returned %v", err)
	}
}

func TestWritesNoFiles(t *testing.T) {
	dir := t.TempDir()
	t.Chdir(dir)
	addr, out, cancel, done := start(t)
	conn := dial(t, addr)
	io.WriteString(conn, "GET /v1/health HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
	if status, body := readReply(t, conn); status != 200 {
		t.Errorf("got %d %s", status, body)
	}
	next(t, out) // the request has been logged
	cancel()
	if err := next(t, done); err != nil {
		t.Errorf("run returned %v", err)
	}
	if entries, err := os.ReadDir(dir); err != nil || len(entries) != 0 {
		t.Errorf("working directory holds %v (%v), want nothing", entries, err)
	}
}

func TestDefaultAddressIsLoopback(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	out, done := make(lines, 16), make(chan error, 1)
	args := []string{"-database", noDatabase}
	go func() { done <- run(ctx, args, out) }()
	const want = "127.0.0.1:8080"
	select {
	case line := <-out:
		if got := listeningAddr(t, line); got != want {
			t.Errorf("default address %q, want %q", got, want)
		}
		cancel()
		if err := next(t, done); err != nil {
			t.Error(err)
		}
	case err := <-done:
		// The port is taken on this machine; the error still names the address tried.
		var op *net.OpError
		if !errors.As(err, &op) || op.Addr == nil || op.Addr.String() != want {
			t.Errorf("run returned %v, want a listen error for %s", err, want)
		}
	case <-time.After(limit):
		t.Fatal("timed out")
	}
}

func TestRunErrors(t *testing.T) {
	taken, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer taken.Close()
	// Keep flag's usage text out of the test output.
	null, err := os.OpenFile(os.DevNull, os.O_WRONLY, 0)
	if err != nil {
		t.Fatal(err)
	}
	stderr := os.Stderr
	os.Stderr = null
	defer func() { os.Stderr = stderr; null.Close() }()

	ctx, cancel := context.WithTimeout(context.Background(), limit)
	defer cancel()
	for name, args := range map[string][]string{
		"occupied port": {"-addr", taken.Addr().String(), "-database", noDatabase},
		"bad address":   {"-addr", "not-an-address"},
		"unknown flag":  {"-nope"},
	} {
		if err := run(ctx, args, io.Discard); err == nil {
			t.Errorf("%s: no error", name)
		}
	}
	if err := run(ctx, []string{"-h"}, io.Discard); !errors.Is(err, flag.ErrHelp) {
		t.Errorf("-h returned %v", err)
	}
}

// The flag package's own messages repeat what was typed, so none of them may get out.
func TestBadFlagIsNotRepeated(t *testing.T) {
	output := captureOutput(t)
	const typed = "postgres://app:MARKER-typed@192.0.2.1/db"
	for _, arg := range []string{"---database=" + typed, "-" + typed} {
		var out bytes.Buffer
		err := run(t.Context(), []string{arg}, &out)
		if err == nil || strings.Contains(err.Error(), "MARKER") || out.Len() != 0 {
			t.Errorf("%s: %v %s", arg, err, &out)
		}
	}
	if got := output(); got != "" {
		t.Errorf("written to stdout or stderr: %q", got)
	}
}

func TestServerLimits(t *testing.T) {
	s := newServer(http.NotFoundHandler())
	for name, v := range map[string]struct{ got, want time.Duration }{
		"ReadHeaderTimeout": {s.ReadHeaderTimeout, 5 * time.Second},
		"ReadTimeout":       {s.ReadTimeout, 15 * time.Second},
		"WriteTimeout":      {s.WriteTimeout, 15 * time.Second},
		"IdleTimeout":       {s.IdleTimeout, 60 * time.Second},
	} {
		if v.got != v.want {
			t.Errorf("%s = %v, want %v", name, v.got, v.want)
		}
	}
	if s.MaxHeaderBytes != 16*1024 {
		t.Errorf("MaxHeaderBytes = %d", s.MaxHeaderBytes)
	}
}

func TestServerErrorLogIsDiscarded(t *testing.T) {
	// Swapped before the server is built, so a logger bound to any of them is seen.
	output := captureOutput(t)

	s := newServer(http.NotFoundHandler())
	if s.ErrorLog == nil {
		t.Fatal("no ErrorLog, so net/http would use the default logger")
	}
	s.ErrorLog.Print("MARKER-server-error")

	if got := output(); got != "" {
		t.Errorf("ErrorLog reached the process's output: %q", got)
	}
}

// captureOutput diverts os.Stdout, os.Stderr and the standard log until the test ends, and returns what
// they have received.
func captureOutput(t *testing.T) func() string {
	t.Helper()
	file, err := os.Create(filepath.Join(t.TempDir(), "output"))
	if err != nil {
		t.Fatal(err)
	}
	previousStdout, previousStderr, previousLog := os.Stdout, os.Stderr, log.Writer()
	os.Stdout, os.Stderr = file, file
	log.SetOutput(file)
	t.Cleanup(func() {
		os.Stdout, os.Stderr = previousStdout, previousStderr
		log.SetOutput(previousLog)
		file.Close()
	})
	return func() string {
		written, err := os.ReadFile(file.Name())
		if err != nil {
			t.Fatal(err)
		}
		return string(written)
	}
}
