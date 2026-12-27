-- Schema version 1. A statement ends with a semicolon at the end of a line. Never edit once applied.
CREATE TABLE trainer.users (
    id           text COLLATE "C" NOT NULL PRIMARY KEY CHECK (id ~ '^[0-9a-f]{32}$'),
    google_key   text COLLATE "C" NOT NULL UNIQUE CHECK (google_key ~ '^[1-9][0-9]{0,2}\.[A-Za-z0-9_-]{43}$'),
    created_at   timestamptz NOT NULL,
    last_seen_on date NOT NULL
);

CREATE INDEX users_last_seen ON trainer.users (last_seen_on);

CREATE TABLE trainer.families (
    user_id    text COLLATE "C" NOT NULL REFERENCES trainer.users (id) ON DELETE CASCADE,
    id         text COLLATE "C" NOT NULL CHECK (id ~ '^[0-9a-f]{32}$'),
    generation bigint NOT NULL CHECK (generation >= 1),
    used       boolean NOT NULL,
    created_at timestamptz NOT NULL,
    expires_at timestamptz NOT NULL CHECK (expires_at > created_at),
    revoked    boolean NOT NULL DEFAULT false,
    PRIMARY KEY (user_id, id)
);

CREATE INDEX families_expiry ON trainer.families (expires_at);

CREATE TABLE trainer.results (
    user_id              text COLLATE "C" NOT NULL REFERENCES trainer.users (id) ON DELETE CASCADE,
    id                   text COLLATE "C" NOT NULL CHECK (id ~ '^[A-Za-z0-9._:-]{1,64}$'),
    session_id           text COLLATE "C" NOT NULL CHECK (session_id ~ '^[A-Za-z0-9._:-]{1,64}$'),
    programme_id         text COLLATE "C" NOT NULL CHECK (programme_id ~ '^[A-Za-z0-9._:-]{1,64}$'),
    started_at_epoch_ms  bigint NOT NULL CHECK (started_at_epoch_ms BETWEEN 0 AND 9007199254740992),
    finished_at_epoch_ms bigint NOT NULL CHECK (finished_at_epoch_ms BETWEEN 0 AND 9007199254740992),
    active_seconds       bigint NOT NULL CHECK (active_seconds BETWEEN 0 AND 86400),
    completed            boolean NOT NULL,
    exercises            jsonb NOT NULL CHECK (CASE WHEN pg_catalog.jsonb_typeof(exercises) = 'array'
                             THEN pg_catalog.jsonb_array_length(exercises) <= 100 ELSE false END),
    received_at          timestamptz NOT NULL,
    PRIMARY KEY (user_id, id),
    CHECK (finished_at_epoch_ms >= started_at_epoch_ms)
);

CREATE TABLE trainer.nonces (
    hash       text COLLATE "C" NOT NULL PRIMARY KEY CHECK (hash ~ '^[0-9a-f]{64}$'),
    expires_at timestamptz NOT NULL
);

CREATE INDEX nonces_expiry ON trainer.nonces (expires_at);

-- No foreign key: the record outlives the user.
CREATE TABLE trainer.deletion_records (
    user_id    text COLLATE "C" NOT NULL PRIMARY KEY CHECK (user_id ~ '^[0-9a-f]{32}$'),
    deleted_at timestamptz NOT NULL,
    expires_at timestamptz NOT NULL CHECK (expires_at > deleted_at)
);

CREATE INDEX deletion_records_expiry ON trainer.deletion_records (expires_at);

-- One row per user, reused each minute, so no trail of request times is kept.
CREATE TABLE trainer.rate_counters (
    user_id text COLLATE "C" NOT NULL PRIMARY KEY REFERENCES trainer.users (id) ON DELETE CASCADE,
    minute  bigint NOT NULL,
    count   bigint NOT NULL CHECK (count >= 1)
);

CREATE INDEX rate_counters_minute ON trainer.rate_counters (minute);

-- The planner keeps no sample of any column about a user, which would outlive the rows they came from.
ALTER TABLE trainer.users ALTER COLUMN id SET STATISTICS 0, ALTER COLUMN google_key SET STATISTICS 0,
    ALTER COLUMN created_at SET STATISTICS 0, ALTER COLUMN last_seen_on SET STATISTICS 0;
ALTER TABLE trainer.families ALTER COLUMN user_id SET STATISTICS 0, ALTER COLUMN id SET STATISTICS 0,
    ALTER COLUMN created_at SET STATISTICS 0, ALTER COLUMN revoked SET STATISTICS 0,
    ALTER COLUMN expires_at SET STATISTICS 0, ALTER COLUMN generation SET STATISTICS 0,
    ALTER COLUMN used SET STATISTICS 0;
ALTER TABLE trainer.results ALTER COLUMN user_id SET STATISTICS 0, ALTER COLUMN id SET STATISTICS 0,
    ALTER COLUMN session_id SET STATISTICS 0, ALTER COLUMN programme_id SET STATISTICS 0,
    ALTER COLUMN exercises SET STATISTICS 0, ALTER COLUMN started_at_epoch_ms SET STATISTICS 0,
    ALTER COLUMN finished_at_epoch_ms SET STATISTICS 0, ALTER COLUMN active_seconds SET STATISTICS 0,
    ALTER COLUMN completed SET STATISTICS 0, ALTER COLUMN received_at SET STATISTICS 0;
ALTER TABLE trainer.nonces ALTER COLUMN hash SET STATISTICS 0, ALTER COLUMN expires_at SET STATISTICS 0;
ALTER TABLE trainer.deletion_records ALTER COLUMN user_id SET STATISTICS 0,
    ALTER COLUMN deleted_at SET STATISTICS 0, ALTER COLUMN expires_at SET STATISTICS 0;
ALTER TABLE trainer.rate_counters ALTER COLUMN user_id SET STATISTICS 0, ALTER COLUMN minute SET STATISTICS 0,
    ALTER COLUMN count SET STATISTICS 0;
