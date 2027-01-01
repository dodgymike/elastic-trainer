package pgstore

import (
	"context"
	"encoding/json"
	"strconv"
	"strings"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
)

// DayChange says that a day of a programme was marked done or not done at a time.
type DayChange struct {
	Day              int64
	Done             bool
	ChangedAtEpochMs int64
}

// Programme is the merged view of one programme's days.
type Programme struct {
	ID               string
	DaysDone         []int64 // ascending, never nil
	UpdatedAtEpochMs int64   // the newest change or clear
}

const (
	// MaxProgrammes is the most programmes with stored days one account holds. A day that is not done is stored
	// too, so a programme with no day done still counts.
	MaxProgrammes = 50
	// MaxEmptyClears is the most programmes without stored days whose clear time is kept for one account.
	MaxEmptyClears = 50

	maxDayChanges = 400
	maxDay        = 999
	// maxTurns is how often a write is tried when others of the same account keep getting in first.
	maxTurns = 10
)

// Both writes begin with "seen" and "turn", which make the writes of one account take turns so that the limits hold.
// "seen" has the user's row version in this statement's snapshot. "turn" writes the row, unchanged, only if that is
// still its version; waiting for another write changes it. So with a turn, nothing counted here is out of date, and
// without one nothing is written and the statement is sent again.
//
// "live" is the changes newer than the clear time. "kept" is those that are, or already were, their day's change.
// "room" is false if they would start one programme too many.
const sqlApplyDayChanges = `WITH seen AS (
    SELECT u.id, u.xmin AS version FROM trainer.users AS u WHERE u.id = CAST(:user AS text)
), turn AS (
    UPDATE trainer.users AS t SET last_seen_on = t.last_seen_on FROM seen
    WHERE t.id = seen.id AND t.xmin = seen.version
    RETURNING t.id
), live AS (
    SELECT b.day, b.done, b.changed
    FROM pg_catalog.jsonb_to_recordset(CAST(CAST(:changes AS text) AS jsonb)) AS b(day bigint, done boolean, changed bigint)
    WHERE NOT EXISTS (SELECT 1 FROM trainer.progress_programmes AS p WHERE p.user_id = CAST(:user AS text)
        AND p.id = CAST(:programme AS text) AND b.changed <= p.cleared_at_epoch_ms)
), stored AS (
    SELECT d.day, d.done, d.changed_at_epoch_ms AS changed FROM trainer.progress_days AS d
    WHERE d.user_id = CAST(:user AS text) AND d.programme_id = CAST(:programme AS text)
), kept AS (
    SELECT live.day, live.done, live.changed,
        coalesce(live.changed = stored.changed AND live.done = stored.done, false) AS same
    FROM live LEFT JOIN stored ON stored.day = live.day
    WHERE stored.day IS NULL OR live.changed > stored.changed
        OR live.changed = stored.changed AND (stored.done OR NOT live.done)
), room AS (
    SELECT EXISTS (SELECT 1 FROM stored) OR NOT EXISTS (SELECT 1 FROM kept)
        OR (SELECT pg_catalog.count(*) FROM trainer.progress_programmes AS p WHERE p.user_id = CAST(:user AS text)
            AND EXISTS (SELECT 1 FROM trainer.progress_days AS d WHERE d.user_id = p.user_id AND d.programme_id = p.id))
            < CAST(:most AS bigint) AS ok
), made AS (
    INSERT INTO trainer.progress_programmes (user_id, id)
    SELECT turn.id, CAST(:programme AS text) FROM turn CROSS JOIN room WHERE room.ok AND EXISTS (SELECT 1 FROM kept)
    ON CONFLICT (user_id, id) DO NOTHING
), put AS (
    INSERT INTO trainer.progress_days (user_id, programme_id, day, done, changed_at_epoch_ms)
    SELECT turn.id, CAST(:programme AS text), kept.day, kept.done, kept.changed
    FROM turn CROSS JOIN room CROSS JOIN kept WHERE room.ok AND NOT kept.same
    ON CONFLICT (user_id, programme_id, day) DO UPDATE
    SET done = EXCLUDED.done, changed_at_epoch_ms = EXCLUDED.changed_at_epoch_ms
)
SELECT CAST((SELECT pg_catalog.count(*) FROM seen) AS bigint), CAST((SELECT pg_catalog.count(*) FROM turn) AS bigint),
    CAST((SELECT room.ok FROM room) AS boolean), CAST((SELECT pg_catalog.count(*) FROM kept) AS bigint)`

// "fits" is true if the programme still has days, was already without any, or is one more without any that there is
// room for. If not, its row goes: no clear is refused, but this one's time is not kept.
const sqlClearProgress = `WITH seen AS (
    SELECT u.id, u.xmin AS version FROM trainer.users AS u WHERE u.id = CAST(:user AS text)
), turn AS (
    UPDATE trainer.users AS t SET last_seen_on = t.last_seen_on FROM seen
    WHERE t.id = seen.id AND t.xmin = seen.version
    RETURNING t.id
), stored AS (
    SELECT d.changed_at_epoch_ms AS changed FROM trainer.progress_days AS d
    WHERE d.user_id = CAST(:user AS text) AND d.programme_id = CAST(:programme AS text)
), empty AS (
    SELECT p.id FROM trainer.progress_programmes AS p WHERE p.user_id = CAST(:user AS text)
        AND NOT EXISTS (SELECT 1 FROM trainer.progress_days AS d WHERE d.user_id = p.user_id AND d.programme_id = p.id)
), room AS (
    SELECT EXISTS (SELECT 1 FROM stored WHERE stored.changed > CAST(:cleared AS bigint))
        OR EXISTS (SELECT 1 FROM empty WHERE empty.id = CAST(:programme AS text))
        OR (SELECT pg_catalog.count(*) FROM empty) < CAST(:most AS bigint) AS fits
), dropped AS (
    DELETE FROM trainer.progress_days AS d USING turn
    WHERE d.user_id = turn.id AND d.programme_id = CAST(:programme AS text) AND d.changed_at_epoch_ms <= CAST(:cleared AS bigint)
), forgotten AS (
    DELETE FROM trainer.progress_programmes AS p USING turn, room
    WHERE p.user_id = turn.id AND p.id = CAST(:programme AS text) AND NOT room.fits
), saved AS (
    INSERT INTO trainer.progress_programmes AS p (user_id, id, cleared_at_epoch_ms)
    SELECT turn.id, CAST(:programme AS text), CAST(:cleared AS bigint) FROM turn CROSS JOIN room WHERE room.fits
    ON CONFLICT (user_id, id) DO UPDATE SET cleared_at_epoch_ms = greatest(p.cleared_at_epoch_ms, EXCLUDED.cleared_at_epoch_ms)
)
SELECT CAST((SELECT pg_catalog.count(*) FROM seen) AS bigint), CAST((SELECT pg_catalog.count(*) FROM turn) AS bigint)`

// At most MaxProgrammes + MaxEmptyClears rows, with up to 1,000 days of up to 3 digits in each of the first: with both
// limits full it is about 210 KB, well inside the Data API's 1 MiB, so one statement reads it all.
const sqlGetProgress = `SELECT CAST(p.id AS text), CAST(coalesce(d.days, '') AS text),
    CAST(greatest(p.cleared_at_epoch_ms, d.changed) AS bigint)
FROM trainer.progress_programmes AS p CROSS JOIN LATERAL (
    SELECT pg_catalog.string_agg(CAST(x.day AS text), ',' ORDER BY x.day) FILTER (WHERE x.done) AS days,
        pg_catalog.max(x.changed_at_epoch_ms) AS changed
    FROM trainer.progress_days AS x WHERE x.user_id = p.user_id AND x.programme_id = p.id
) AS d
WHERE p.user_id = CAST(:user AS text) ORDER BY p.id`

type jsonChange struct {
	Day     int64 `json:"day"`
	Done    bool  `json:"done"`
	Changed int64 `json:"changed"`
}

// changesJSON checks 1 to 400 changes of distinct days against every constraint, and encodes them.
func changesJSON(changes []DayChange) (string, bool) {
	if len(changes) == 0 || len(changes) > maxDayChanges {
		return "", false
	}
	seen := map[int64]bool{}
	batch := make([]jsonChange, len(changes))
	for i, c := range changes {
		if !within(c.Day, maxDay) || seen[c.Day] || !within(c.ChangedAtEpochMs, maxEpochMs) {
			return "", false
		}
		seen[c.Day] = true
		batch[i] = jsonChange{c.Day, c.Done, c.ChangedAtEpochMs}
	}
	text, err := json.Marshal(batch)
	return string(text), err == nil
}

// ApplyDayChanges merges 1 to 400 changes of distinct days into a programme, and returns how many of them are now
// their day's stored change. The others lost to a newer change, to a "not done" of the same time, or to a clear.
// A repeat of a call gives its first answer, unless something newer came in between.
//
// ErrUserNotActive and ErrTooManyProgrammes mean that nothing was written. After any other error the outcome is
// unknown, and it is safe to call again. userID must come from a verified token.
func (s *Store) ApplyDayChanges(ctx context.Context, userID, programmeID string, changes []DayChange) (int64, error) {
	const op = "ApplyDayChanges"
	batch, ok := changesJSON(changes)
	if !ok || !validID(userID) || !validResultID(programmeID) {
		return 0, ErrInvalid
	}
	row, err := s.inTurn(ctx, op, sqlApplyDayChanges, db.Args{
		"user": userID, "programme": programmeID, "changes": batch, "most": int64(MaxProgrammes),
	})
	if err != nil {
		return 0, err
	}
	room, ok1 := row.Bool(2)
	kept, ok2 := row.Int(3)
	if !ok1 || !ok2 || !within(kept, int64(len(changes))) {
		return 0, malformed(op)
	}
	if !room {
		return 0, ErrTooManyProgrammes
	}
	return kept, nil
}

// ClearProgress drops a programme's days changed at or before a time and keeps the newest such time, so that older
// changes arriving later are ignored. For a programme left without days the time is kept only while the account has
// fewer than MaxEmptyClears others like it. Errors are as for ApplyDayChanges, but there is no limit to refuse it.
func (s *Store) ClearProgress(ctx context.Context, userID, programmeID string, clearedAtEpochMs int64) error {
	if !validID(userID) || !validResultID(programmeID) || !within(clearedAtEpochMs, maxEpochMs) {
		return ErrInvalid
	}
	_, err := s.inTurn(ctx, "ClearProgress", sqlClearProgress, db.Args{
		"user": userID, "programme": programmeID, "cleared": clearedAtEpochMs, "most": int64(MaxEmptyClears),
	})
	return err
}

// inTurn sends a statement until it gets its turn. Its first two columns count "seen" and "turn".
func (s *Store) inTurn(ctx context.Context, op, sql string, args db.Args) (db.Row, error) {
	for range maxTurns {
		row, err := s.one(ctx, op, sql, args)
		if err != nil {
			return nil, err
		}
		seen, ok1 := row.Int(0)
		turn, ok2 := row.Int(1)
		switch {
		case !ok1 || !ok2:
			return nil, malformed(op)
		case seen == 0:
			return nil, ErrUserNotActive
		case turn > 0:
			return row, nil
		}
	}
	return nil, ErrBusy
}

// GetProgress returns the account's programmes in order of id, never nil. Those with only a clear time, or with no day
// done, are among them. A user that does not exist has none.
func (s *Store) GetProgress(ctx context.Context, userID string) ([]Programme, error) {
	const op = "GetProgress"
	if !validID(userID) {
		return nil, ErrInvalid
	}
	rows, err := s.query(ctx, op, sqlGetProgress, db.Args{"user": userID})
	if err != nil {
		return nil, err
	}
	out := make([]Programme, len(rows))
	for i, row := range rows {
		id, ok1 := row.Text(0)
		list, ok2 := row.Text(1)
		updated, ok3 := row.Int(2)
		days, ok4 := daysIn(list)
		if !ok1 || !ok2 || !ok3 || !ok4 || !validResultID(id) {
			return nil, malformed(op)
		}
		out[i] = Programme{ID: id, DaysDone: days, UpdatedAtEpochMs: updated}
	}
	return out, nil
}

// daysIn reads a comma-separated list of days.
func daysIn(list string) ([]int64, bool) {
	days := []int64{}
	if list == "" {
		return days, true
	}
	for text := range strings.SplitSeq(list, ",") {
		day, err := strconv.ParseInt(text, 10, 64)
		if err != nil || !within(day, maxDay) {
			return nil, false
		}
		days = append(days, day)
	}
	return days, true
}
