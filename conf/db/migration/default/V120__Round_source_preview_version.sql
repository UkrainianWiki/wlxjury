-- A source preview's proposed list version (docs/plans/2026-11-30-round-source-preview.md §3, "List
-- version, V120"; R2b PR 2 of docs/plans/2026-11-28-round-editing-parity.md). A preview of a changed
-- file list on a distributed round writes the list as a version of V117's round_source, its lines
-- pending, in the transaction that queues its job (kind round_source_preview), and the job looks the lines
-- up as a fill does. preview_job_id is that job: NULL for an applied version (every row before this
-- migration). A version with it set is never the round's source: the app's three readers of the current
-- version (DistributionSource.currentSource, RoundSourceSnapshot.summaries and the applied versions'
-- retention in RoundSourceSnapshot.write) take only preview_job_id IS NULL. A round keeps at most one
-- proposed version: a new preview deletes the earlier one, its Cancel deletes its own (a failed one keeps
-- it for Retry), and deleting the job deletes it (ON DELETE CASCADE, with its lines and files by V117's
-- keys). R4's apply promotes it by clearing the column.
--
-- Numbered V120: reserved for it (roadmap, "Migration numbers"). V121 (R3a, #255) was merged first, but
-- V120 must reach each database before V121 or with it: Flyway refuses a migration older than the applied
-- top (outOfOrder off), so a database that ran V121 without V120 is rebuilt.
--
-- Schema only, no data changes; each statement rerunnable. A 60 s lock_wait_timeout on each (a long
-- transaction or backup: it fails with nothing changed).
--  1. The column, ALGORITHM=INSTANT, LOCK=NONE, as V118 and V119: metadata only.
--  2. Its index, ALGORITHM=INPLACE, LOCK=NONE: an index is never instant; built online over
--     round_source's rows (one per saved source, at most three per round: milliseconds).
--  3. The foreign key, with foreign_key_checks off as V58, V65 and V82 add theirs (db practices §8.6):
--     ALGORITHM=INSTANT, metadata only, no copy and no read of the table; every row satisfies it (the
--     column is NULL until the app writes a job's id). With foreign_key_checks on, MariaDB 10.6 adds a
--     foreign key only by ALGORITHM=COPY (a copy of round_source, a few thousand rows at most, under a
--     shared lock: a second or so), which this avoids.
SET STATEMENT lock_wait_timeout = 60 FOR
ALTER TABLE round_source
  ADD COLUMN IF NOT EXISTS preview_job_id BIGINT UNSIGNED NULL DEFAULT NULL,
  ALGORITHM=INSTANT, LOCK=NONE;

SET STATEMENT lock_wait_timeout = 60 FOR
ALTER TABLE round_source
  ADD INDEX IF NOT EXISTS round_source_preview_job_idx (preview_job_id),
  ALGORITHM=INPLACE, LOCK=NONE;

SET @saved_fk_checks = @@foreign_key_checks;
SET foreign_key_checks = 0;
SET STATEMENT lock_wait_timeout = 60 FOR
ALTER TABLE round_source
  ADD CONSTRAINT round_source_preview_job_fk FOREIGN KEY IF NOT EXISTS (preview_job_id)
    REFERENCES job (id) ON DELETE CASCADE,
  ALGORITHM=INSTANT;
SET foreign_key_checks = @saved_fk_checks;

-- An older binary runs on this schema but reads a proposed version as the round's source (its latest
-- row): its fills and "Distribute new files" would take the previewed list. So, before rolling back
-- past V120 (also without dropping the column):
--   DELETE FROM round_source WHERE preview_job_id IS NOT NULL;
-- Undo, after reopen (the proposed versions are lost; their preview jobs stay, Retry refused):
--   DELETE FROM round_source WHERE preview_job_id IS NOT NULL;
--   ALTER TABLE round_source DROP FOREIGN KEY IF EXISTS round_source_preview_job_fk;
--   ALTER TABLE round_source DROP INDEX IF EXISTS round_source_preview_job_idx, DROP COLUMN IF EXISTS preview_job_id;
--   DELETE FROM flyway_schema_history WHERE version = '120';
