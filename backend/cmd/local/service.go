package main

import (
	"errors"
	"io"
	"log/slog"
	"net"
	"net/http"
	"strings"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/app"
	"github.com/dodgymike/elastic-trainer/backend/internal/auth/localkeys"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
)

// localWebOrigin is the website's own, so that a page's calls can be repeated here with curl.
const localWebOrigin = "https://trainer.elasticninja.com"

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

type service struct {
	handler http.Handler
	google  *fakeGoogle
}

// newService builds the whole service over database, with keys made in memory and the fake Google issuer.
func newService(database db.DB, clock func() time.Time, logs io.Writer) (*service, error) {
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
		Log: slog.New(slog.NewJSONHandler(logs, nil)), Store: pgstore.New(database, pgstore.WithClock(clock)),
		Signer: signer, MAC: mac, AccountMAC: accountMAC,
		GoogleClientID: localClientID, Issuer: "local-issuer", Audience: "local-audience",
		Transport: google, Clock: clock, WebOrigin: localWebOrigin,
	})
	if err != nil {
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
	return &service{handler, google}, nil
}
