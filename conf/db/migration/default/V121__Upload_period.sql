-- Contest upload dates and a round's upload-date rule (docs/plans/2026-11-28-round-editing-parity.md,
-- R3a; the maintainer's decision 4 of 2026-11-30): the rule is the file's first upload on Commons
-- (V118's first_upload_ms), a file whose first upload is unknown is not taken (listed apart, looked up
-- again by each later fill), and the contest's named timezone decides the days.
--
--  * contest_jury.upload_first_day, upload_last_day: the contest's eligible upload period, two dates
--    (both or neither; NULL: none, as every existing contest keeps); set on the contest's files page
--    by its admins (controllers.ImageController.saveUploadPeriod);
--  * contest_jury.timezone: the contest's IANA timezone (java.time.ZoneId), Europe/Kyiv for every
--    contest until changed; the period runs from local midnight of its first day to the local midnight
--    after its last day (exclusive), daylight-saving changes included;
--  * round.upload_rule: NULL (no date rule: every existing round, and the default), 'contest' (the
--    contest's dates as they were when the round was saved) or 'custom' (the round's own days);
--  * round.upload_start_ms, upload_end_ms: the window applied, [start, end) in UTC epoch milliseconds,
--    as V118's first_upload_ms; upload_zone: the timezone the days were read in, to show them. A change
--    of the contest's dates or timezone never changes a saved round: only a new round or a re-apply in
--    review computes the window again;
--  * round_source_file.disposition: a list's file the rule leaves out is 'early' or 'late', one whose
--    first upload is not checked yet 'unknown' (a later fill looks it up again and records what it
--    finds), one Commons answered with no upload time 'no_time' (never asked again).
--
-- Schema only, no data changes. The columns are added instantly (ALGORITHM=INSTANT, LOCK=NONE, as
-- V118 and V119: a server that would copy the table refuses the statement, and the deploy stops with
-- V121 failed before that table changed). The disposition check is dropped and re-added in one
-- statement on V117's round_source_file (small: its rows are this release's lists), which MariaDB
-- copies; rerunnable (DROP CONSTRAINT IF EXISTS). A 60 s lock_wait_timeout on each statement (a long
-- transaction or backup: it fails with nothing changed).
--
-- Flyway applies migrations in order: V120 is reserved for R2b's list preview. If this reaches
-- production before V120 exists there, renumber whichever is deployed later (Flyway refuses a
-- migration older than the applied top).
SET STATEMENT lock_wait_timeout = 60 FOR
ALTER TABLE contest_jury
  ADD COLUMN IF NOT EXISTS upload_first_day DATE NULL DEFAULT NULL,
  ADD COLUMN IF NOT EXISTS upload_last_day DATE NULL DEFAULT NULL,
  ADD COLUMN IF NOT EXISTS timezone VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'Europe/Kyiv',
  ALGORITHM=INSTANT, LOCK=NONE;

SET STATEMENT lock_wait_timeout = 60 FOR
ALTER TABLE round
  ADD COLUMN IF NOT EXISTS upload_rule VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NULL DEFAULT NULL,
  ADD COLUMN IF NOT EXISTS upload_start_ms BIGINT NULL DEFAULT NULL,
  ADD COLUMN IF NOT EXISTS upload_end_ms BIGINT NULL DEFAULT NULL,
  ADD COLUMN IF NOT EXISTS upload_zone VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL DEFAULT NULL,
  ALGORITHM=INSTANT, LOCK=NONE;

SET STATEMENT lock_wait_timeout = 60 FOR
ALTER TABLE round_source_file
  DROP CONSTRAINT IF EXISTS round_source_file_disposition_chk,
  ADD CONSTRAINT round_source_file_disposition_chk
    CHECK (BINARY disposition IN ('eligible', 'ineligible', 'deleted', 'early', 'late', 'unknown', 'no_time'));

-- An older binary runs on this schema but neither reads nor writes the new columns: it fills a round
-- that has a date rule WITHOUT the rule (its new rounds have none; its new contests get the default
-- timezone), and its list fills take only 'eligible' files. A fill of a dated round still in its
-- 'uploads' phase fails under it (an unknown phase): let those fills finish before rolling back.
-- Undo, after reopen (the contests' periods and timezones and the rounds' rules are lost; a list's
-- 'early', 'late', 'unknown' and 'no_time' files become 'ineligible', as an older release lists them):
--   UPDATE round_source_file SET disposition = 'ineligible' WHERE disposition IN ('early', 'late', 'unknown', 'no_time');
--   ALTER TABLE round_source_file DROP CONSTRAINT IF EXISTS round_source_file_disposition_chk,
--     ADD CONSTRAINT round_source_file_disposition_chk CHECK (BINARY disposition IN ('eligible', 'ineligible', 'deleted'));
--   ALTER TABLE round DROP COLUMN IF EXISTS upload_rule, DROP COLUMN IF EXISTS upload_start_ms,
--     DROP COLUMN IF EXISTS upload_end_ms, DROP COLUMN IF EXISTS upload_zone;
--   ALTER TABLE contest_jury DROP COLUMN IF EXISTS upload_first_day, DROP COLUMN IF EXISTS upload_last_day,
--     DROP COLUMN IF EXISTS timezone;
--   DELETE FROM flyway_schema_history WHERE version = '121';
