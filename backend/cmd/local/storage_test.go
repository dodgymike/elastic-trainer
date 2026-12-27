package main

// All that the end-to-end tests know about the database is in this file.

import (
	"context"
	"io"
	"strings"
	"testing"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/pgtest"
)

// storage is one test's PostgreSQL database.
type storage struct {
	t   *testing.T
	env *pgtest.Env
}

// newStorage is new, empty storage with a service connected to it, removed after the test.
func newStorage(t *testing.T, clock func() time.Time, logs io.Writer) (*storage, *service) {
	t.Helper()
	s := &storage{t, pgtest.New(t, pgstore.WithClock(clock))}
	svc, err := newService(s.env.App, clock, logs)
	if err != nil {
		t.Fatal(err)
	}
	return s, svc
}

// unmigratedStorage has no schema yet. It returns the flags that reach it, which must not be printed.
func unmigratedStorage(t *testing.T) (*storage, []string) {
	t.Helper()
	s := &storage{t, pgtest.NewWith(t, pgtest.Setup{Unmigrated: true})}
	return s, []string{"-database", s.env.AppURL, "-owner", s.env.OwnerURL}
}

// connect builds another service over this storage.
func (s *storage) connect(clock func() time.Time, logs io.Writer) (*service, error) {
	return newService(s.env.App, clock, logs)
}

func (s *storage) revokeFamily(userID, familyID string) {
	s.t.Helper()
	if err := s.env.Store.RevokeFamily(s.t.Context(), userID, familyID); err != nil {
		s.t.Fatal(err)
	}
}

func (s *storage) deleteUser(userID string) {
	s.t.Helper()
	if err := s.env.Store.DeleteUser(s.t.Context(), userID); err != nil {
		s.t.Fatal(err)
	}
}

// lastSeen is the day the user was last seen.
func (s *storage) lastSeen(userID string) string {
	s.t.Helper()
	u, err := s.env.Store.GetUser(s.t.Context(), userID)
	if err != nil {
		s.t.Fatal(err)
	}
	return u.LastSeen.Format(time.DateOnly)
}

// records are texts that contents holds once users have signed in and uploaded resultID.
func (s *storage) records(resultID string, userIDs ...string) []string {
	records := []string{
		`"google_key": "1.`, "trainer.users ", "trainer.families ", "trainer.results ", "trainer.rate_counters ",
		"trainer.nonces ", `"` + resultID + `"`,
	}
	for _, id := range userIDs {
		records = append(records, `"`+id+`"`)
	}
	return records
}

func (s *storage) query(sql string) []db.Row {
	s.t.Helper()
	rows, err := s.env.Admin.Query(context.Background(), sql, nil)
	if err != nil {
		s.t.Fatal(err)
	}
	return rows
}

// tables are all of the database's own, from the catalogue, so that a new one is scanned too.
func (s *storage) tables() (names []string) {
	s.t.Helper()
	for _, table := range s.query(`SELECT CAST(format('%I.%I', schemaname, tablename) AS text) FROM pg_catalog.pg_tables
WHERE schemaname NOT IN ('pg_catalog', 'information_schema') ORDER BY 1`) {
		name, ok := table.Text(0)
		if !ok {
			s.t.Fatal("no table name")
		}
		names = append(names, name)
	}
	return names
}

// contents is everything stored, one line of text per row.
func (s *storage) contents() []string {
	s.t.Helper()
	var items []string
	for _, name := range s.tables() {
		for _, row := range s.query("SELECT CAST(to_jsonb(t) AS text) FROM " + name + " AS t") {
			text, ok := row.Text(0)
			if !ok {
				s.t.Fatalf("unscanned row in %s", name)
			}
			items = append(items, name+" "+text)
		}
	}
	return items
}

// hashes are the stored Google key tags and nonce hashes, both text: fine to store, never to log.
func (s *storage) hashes() (values []string) {
	s.t.Helper()
	for _, sql := range []string{
		"SELECT CAST(split_part(google_key, '.', 2) AS text) FROM trainer.users", // also finds the whole key
		"SELECT CAST(hash AS text) FROM trainer.nonces",
	} {
		rows := s.query(sql)
		if len(rows) == 0 {
			s.t.Fatalf("nothing to look for: %s", sql)
		}
		for _, row := range rows {
			value, ok := row.Text(0)
			if !ok || value == "" {
				s.t.Fatalf("no value: %s", sql)
			}
			values = append(values, value)
		}
	}
	return values
}

// about is the tables of the rows that name the user, one entry per row.
func (s *storage) about(userID string) (tables []string) {
	s.t.Helper()
	for _, item := range s.contents() {
		if strings.Contains(item, userID) {
			table, _, _ := strings.Cut(item, " ")
			tables = append(tables, table)
		}
	}
	return tables
}

// notSeenSince puts the user's last-seen day in the past.
func (s *storage) notSeenSince(userID, day string) {
	s.t.Helper()
	s.query("UPDATE trainer.users SET last_seen_on = DATE '" + day + "' WHERE id = '" + userID + "'")
}
