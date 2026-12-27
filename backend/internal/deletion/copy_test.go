package deletion

import (
	"testing"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/pgtest"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/pgxdb"
)

func newest(t *testing.T, e *pgtest.Env) (time.Time, bool) {
	t.Helper()
	at, found, err := NewExtra(e.App).NewestActivity(t.Context())
	must(t, err)
	return at, found
}

// An account seen again after it was made shows that a database is in use, as midnight UTC of that day.
func TestNewestActivityCountsLastSeen(t *testing.T) {
	parallel(t)
	e := pgtest.New(t)
	u := userSeen(t, e, time.Date(2030, 1, 1, 8, 30, 0, 0, time.UTC))
	owner(t, e, `UPDATE trainer.users SET last_seen_on = DATE '2030-03-02' WHERE id = CAST(:u AS text)`, db.Args{"u": u.ID})
	// A session time zone must not move the day. The setting applies to sessions that start after it.
	name, _ := owner(t, e, "SELECT CAST(current_database() AS text)", nil)[0].Text(0)
	_, err := e.Admin.Query(t.Context(), "ALTER DATABASE "+name+" SET timezone = 'Pacific/Kiritimati'", nil)
	must(t, err)
	app, err := pgxdb.Open(t.Context(), e.AppURL)
	if err != nil {
		t.Fatal("cannot connect")
	}
	t.Cleanup(app.Close)
	rows, err := app.Query(t.Context(), "SELECT CAST(pg_catalog.current_setting('TimeZone') AS text)", nil)
	must(t, err)
	if zone, _ := rows[0].Text(0); zone != "Pacific/Kiritimati" {
		t.Fatal("the session's zone is", zone)
	}
	at, found, err := NewExtra(app).NewestActivity(t.Context())
	must(t, err)
	if !found || !at.Equal(date(2030, 3, 2)) {
		t.Errorf("%v %v", at, found)
	}
	// The day ends at the next midnight UTC, whatever the zone.
	at, found, err = NewExtra(app).LastSeenEnd(t.Context())
	must(t, err)
	if !found || !at.Equal(date(2030, 3, 3)) {
		t.Errorf("last seen: %v %v", at, found)
	}
}
