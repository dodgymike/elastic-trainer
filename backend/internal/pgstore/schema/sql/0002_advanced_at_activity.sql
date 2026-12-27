-- Schema version 2. The build before it writes neither new column, so both keep a default. Never edit once applied.

-- When the family moved to its current generation. Families that exist count from this migration.
ALTER TABLE trainer.families ADD COLUMN advanced_at timestamptz NOT NULL DEFAULT pg_catalog.now();

ALTER TABLE trainer.results ADD COLUMN activity text COLLATE "C" NOT NULL DEFAULT 'training'
    CHECK (activity IN ('training', 'post_run'));

-- How many accounts were deleted for inactivity on each UTC day, so that a day's runs share one maximum.
CREATE TABLE trainer.inactive_deletions (
    day   date NOT NULL PRIMARY KEY,
    count bigint NOT NULL CHECK (count >= 1)
);

-- As in version 1: the planner keeps no sample of a column about a user.
ALTER TABLE trainer.families ALTER COLUMN advanced_at SET STATISTICS 0;
ALTER TABLE trainer.results ALTER COLUMN activity SET STATISTICS 0;
ALTER TABLE trainer.inactive_deletions ALTER COLUMN day SET STATISTICS 0, ALTER COLUMN count SET STATISTICS 0;
