-- The trials a root account switches on for itself (controllers.FeatureFlag, docs/plans/2026-11-19-own-gallery-tiles.md
-- G-5 (d), decided 2026-12-26: "Show earlier files" behind a root-only flag). A SET of the app's flag values, so the
-- column holds only those (an unknown member is refused under STRICT_TRANS_TABLES, in MariaDB's default sql_mode;
-- members are matched without case, as the column's collation) and a second flag is one more member; '' is no flag,
-- every account's to begin with and a new one's. Only a root account changes its own (POST /feature-flag), and the
-- app takes a flag for a root account only (FeatureFlag.isOn), so a value left in another account's row does nothing.
--
-- The column: ALGORITHM = INSTANT, metadata only (existing rows read the default ''; the statement fails rather than
-- copies). Rerunnable. A 60 s lock_wait_timeout for the metadata lock (a long transaction or backup: the statement
-- fails with nothing changed). A later flag appends its value: `MODIFY COLUMN feature_flags SET('show_earlier', …)
-- NOT NULL DEFAULT ''`, also INSTANT while the list stays at eight members or fewer (the stored size, one byte, kept).
SET STATEMENT lock_wait_timeout = 60 FOR
ALTER TABLE users
  ADD COLUMN IF NOT EXISTS feature_flags SET('show_earlier') NOT NULL DEFAULT '',
  ALGORITHM = INSTANT;

-- An older binary runs on this schema but neither reads nor writes the column: no account sees a trial. Nothing to
-- finish before rolling back.
-- Undo, after reopen (the flags are lost; every trial is off):
--   ALTER TABLE users DROP COLUMN IF EXISTS feature_flags;
--   DELETE FROM flyway_schema_history WHERE version = '130';
