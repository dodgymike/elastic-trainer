-- Schema version 3. Two new tables, which the build before it does not use. Never edit once applied.

-- A programme with a row for any of its days, or one that only has a clear time. -1 means never cleared.
CREATE TABLE trainer.progress_programmes (
    user_id             text COLLATE "C" NOT NULL REFERENCES trainer.users (id) ON DELETE CASCADE,
    id                  text COLLATE "C" NOT NULL CHECK (id ~ '^[A-Za-z0-9._:-]{1,64}$'),
    cleared_at_epoch_ms bigint NOT NULL DEFAULT -1 CHECK (cleared_at_epoch_ms BETWEEN -1 AND 9007199254740992),
    PRIMARY KEY (user_id, id)
);

-- Each day's newest change. A day that is no longer done keeps its row, so that an older change stays ignored.
CREATE TABLE trainer.progress_days (
    user_id             text COLLATE "C" NOT NULL,
    programme_id        text COLLATE "C" NOT NULL,
    day                 bigint NOT NULL CHECK (day BETWEEN 0 AND 999),
    done                boolean NOT NULL,
    changed_at_epoch_ms bigint NOT NULL CHECK (changed_at_epoch_ms BETWEEN 0 AND 9007199254740992),
    PRIMARY KEY (user_id, programme_id, day),
    FOREIGN KEY (user_id, programme_id) REFERENCES trainer.progress_programmes (user_id, id) ON DELETE CASCADE
);

-- As in version 1: the planner keeps no sample of a column about a user.
ALTER TABLE trainer.progress_programmes ALTER COLUMN user_id SET STATISTICS 0, ALTER COLUMN id SET STATISTICS 0,
    ALTER COLUMN cleared_at_epoch_ms SET STATISTICS 0;
ALTER TABLE trainer.progress_days ALTER COLUMN user_id SET STATISTICS 0, ALTER COLUMN programme_id SET STATISTICS 0,
    ALTER COLUMN day SET STATISTICS 0, ALTER COLUMN done SET STATISTICS 0,
    ALTER COLUMN changed_at_epoch_ms SET STATISTICS 0;
