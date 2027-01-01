package pgstore

import (
	"context"
	"encoding/hex"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
)

// WebSessionHash is a SHA-256 of a website session's id. The id itself is never stored.
type WebSessionHash [32]byte

const (
	// WebSessionIdle and WebSessionLife end a website session: this long after its last recorded use, and this
	// long after sign-in. Every read checks both, whatever the sweep has removed.
	WebSessionIdle = 2 * time.Hour
	WebSessionLife = 12 * time.Hour
	// MaxWebSessions is how many website sessions an account keeps, the newest ones, ended ones included.
	MaxWebSessions = 5

	// webSessionStep is how old the recorded use must be before another is written. The idle limit counts from the
	// recorded use, so a session can end up to this much early, 1 h 55 min after its last request, and never late.
	webSessionStep = 5 * time.Minute

	// webSessionTries bounds CreateWebSession. Each failed try means another write of the user's row succeeded.
	webSessionTries = 8
)

const (
	// The user's row is locked first, and the statement does nothing unless the row is still as it was when the
	// statement began ("ok"). Each of these writes the row, so sign-ins take turns and each one sees the sessions
	// of those before it: an account never has more than the limit. xmin is the row version's own number.
	//
	// "old" is what the new session leaves too old to keep. "del" also ends the browser's earlier session, whoever's
	// it is. A repeat of the same call finds its own session and changes nothing else.
	sqlCreateWebSession = `WITH was AS (
    SELECT id, xmin AS version FROM trainer.users WHERE google_key = CAST(:google_key AS text)
), u AS (
    SELECT id, xmin AS version FROM trainer.users WHERE google_key = CAST(:google_key AS text) FOR NO KEY UPDATE
), ok AS (
    SELECT u.id FROM u JOIN was ON was.id = u.id AND was.version = u.version
), seen AS (
    UPDATE trainer.users AS t SET last_seen_on = GREATEST(t.last_seen_on, CAST(CAST(:today AS text) AS date))
    FROM ok WHERE t.id = ok.id
), ins AS (
    INSERT INTO trainer.web_sessions (hash, user_id, created_at, last_used_at)
    SELECT CAST(:hash AS text), ok.id, pg_catalog.to_timestamp(CAST(:now_ms AS bigint) / 1000.0),
        pg_catalog.to_timestamp(CAST(:now_ms AS bigint) / 1000.0) FROM ok
    ON CONFLICT (hash) DO NOTHING
), old AS (
    SELECT s.hash FROM trainer.web_sessions AS s JOIN ok ON ok.id = s.user_id
    WHERE s.hash <> CAST(:hash AS text) AND s.hash <> CAST(:replaced AS text)
    ORDER BY s.created_at DESC, s.hash OFFSET CAST(:others AS bigint)
), del AS (
    DELETE FROM trainer.web_sessions AS t USING ok
    WHERE t.hash = CAST(:replaced AS text) OR t.hash IN (SELECT old.hash FROM old)
)
SELECT CAST((SELECT pg_catalog.count(*) FROM u) AS bigint), CAST((SELECT pg_catalog.count(*) FROM ok) AS bigint)`

	sqlUseWebSession = `WITH s AS (
    SELECT user_id FROM trainer.web_sessions
    WHERE hash = CAST(:hash AS text) AND created_at > pg_catalog.to_timestamp(CAST(:oldest_start AS bigint) / 1000.0)
        AND last_used_at > pg_catalog.to_timestamp(CAST(:oldest_use AS bigint) / 1000.0)
), upd AS (
    UPDATE trainer.web_sessions SET last_used_at = pg_catalog.to_timestamp(CAST(:now_ms AS bigint) / 1000.0)
    WHERE hash = CAST(:hash AS text) AND created_at > pg_catalog.to_timestamp(CAST(:oldest_start AS bigint) / 1000.0)
        AND last_used_at > pg_catalog.to_timestamp(CAST(:oldest_use AS bigint) / 1000.0)
        AND last_used_at <= pg_catalog.to_timestamp(CAST(:due AS bigint) / 1000.0)
)
SELECT CAST(user_id AS text) FROM s`

	sqlEndWebSession = `DELETE FROM trainer.web_sessions WHERE hash = CAST(:hash AS text) RETURNING CAST(hash AS text)`
)

// CreateWebSession starts a website session for the account of a Google key, counts as using the account, and
// keeps the account's MaxWebSessions newest. It never makes an account: without one it is ErrNotFound and nothing is
// written. replaced, if not nil, is the browser's earlier session, which ends in the same statement.
// Repeating a call whose reply was lost succeeds. ErrBusy can also mean too many sign-ins of one account at once.
func (s *Store) CreateWebSession(ctx context.Context, googleKey string, session WebSessionHash, replaced *WebSessionHash) error {
	const op = "CreateWebSession"
	now := s.now()
	if !validGoogleKey(googleKey) || !validTime(now) || replaced != nil && *replaced == session {
		return ErrInvalid
	}
	args := db.Args{
		"google_key": googleKey, "hash": hex.EncodeToString(session[:]), "replaced": "",
		"now_ms": now.UnixMilli(), "today": day(now).Format(time.DateOnly), "others": int64(MaxWebSessions - 1),
	}
	if replaced != nil {
		args["replaced"] = hex.EncodeToString(replaced[:])
	}
	for range webSessionTries {
		n, err := s.counts(ctx, op, 2, sqlCreateWebSession, args)
		switch {
		case err != nil:
			return err
		case n[0] == 0:
			return ErrNotFound
		case n[1] > 0:
			return nil
		}
	}
	return ErrBusy
}

// UseWebSession returns the user of a live website session, and records the use if the last one recorded is over
// five minutes old. ErrNotFound means there is no such session, or it has ended.
func (s *Store) UseWebSession(ctx context.Context, session WebSessionHash) (string, error) {
	const op = "UseWebSession"
	now := s.now()
	if !validTime(now) {
		return "", ErrInvalid
	}
	row, err := s.one(ctx, op, sqlUseWebSession, db.Args{
		"hash": hex.EncodeToString(session[:]), "now_ms": now.UnixMilli(), "due": now.Add(-webSessionStep).UnixMilli(),
		"oldest_use": now.Add(-WebSessionIdle).UnixMilli(), "oldest_start": now.Add(-WebSessionLife).UnixMilli(),
	})
	if err != nil {
		return "", err
	}
	if row == nil {
		return "", ErrNotFound
	}
	userID, ok := row.Text(0)
	if !ok || !validID(userID) {
		return "", malformed(op)
	}
	return userID, nil
}

// EndWebSession removes a website session. ErrNotFound means there is none, which is safe to treat as done.
// On ErrBusy it may not have happened.
func (s *Store) EndWebSession(ctx context.Context, session WebSessionHash) error {
	row, err := s.one(ctx, "EndWebSession", sqlEndWebSession, db.Args{"hash": hex.EncodeToString(session[:])})
	if err == nil && row == nil {
		return ErrNotFound
	}
	return err
}
