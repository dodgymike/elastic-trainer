-- Schema version 4. The build before it knows neither the table nor the index, and needs neither. Never edit once applied.

-- A sign-in on the website. Only a SHA-256 of the session id is kept, so the table cannot be used to sign in.
-- Both time limits are applied by the code and the sweep, which may change them; neither is stored.
CREATE TABLE trainer.web_sessions (
    hash         text COLLATE "C" NOT NULL PRIMARY KEY CHECK (hash ~ '^[0-9a-f]{64}$'),
    user_id      text COLLATE "C" NOT NULL REFERENCES trainer.users (id) ON DELETE CASCADE,
    created_at   timestamptz NOT NULL,
    last_used_at timestamptz NOT NULL CHECK (last_used_at >= created_at)
);

-- Accounts have at most a few rows each, so the daily sweep reads the whole table and needs no index of its own.
CREATE INDEX web_sessions_user ON trainer.web_sessions (user_id);

-- The website's order: an account's results, newest start first.
CREATE INDEX results_started ON trainer.results (user_id, started_at_epoch_ms DESC, id);

-- As in version 1: the planner keeps no sample of a column about a user.
ALTER TABLE trainer.web_sessions ALTER COLUMN hash SET STATISTICS 0, ALTER COLUMN user_id SET STATISTICS 0,
    ALTER COLUMN created_at SET STATISTICS 0, ALTER COLUMN last_used_at SET STATISTICS 0;
