-- Why a list's file is not eligible (fix/file-list-reasons; the maintainer's report: the round's file list showed files
-- as not eligible without saying why): round_source_file.reason, beside V117's disposition, set by the list step
-- (services.distribution.RoundDistributionHandler's resolve step, of a fill and of a source preview, a Commons category's
-- files too) for a file it decides is 'ineligible', the first rule the file fails in a fixed order
-- (org.intracer.wmua.cmd.FilterReason.Order):
--
--  * 'coi': its author is one of the contest's people (a round that leaves out conflicts of interest);
--  * 'excluded_round': it is in a round this round leaves out (round.exclude_rounds, V95);
--  * 'category', 'region', 'monument', 'nomination', 'media_type', 'size', 'mpx': the round's filter of that name (its
--    category rule, regions, monument ids, special nomination, media type, minimum file size, minimum megapixels);
--  * 'previous': the previous rounds' thresholds; 'other': a filter not named (none today).
--
-- NULL for every other disposition, and for the rows written before this migration, which keep "Not eligible" without
-- a reason (no backfill: a version's dispositions never change, and the reason is the one that held when it was
-- decided). The round's file list page shows the reason (a conflict of interest only to those who may see the round's
-- conflicts) and counts the files not eligible by reason.
--
-- Schema only, no data changes. The column is added instantly (ALGORITHM=INSTANT, LOCK=NONE, as V118, V121 and V123: a
-- server that would copy the table refuses the statement, and the deploy stops with V124 failed before the table
-- changed), its check a column check in the same statement: a table check (CONSTRAINT round_source_file_reason_chk)
-- added to existing rows copies the table, which a list of up to 100,000 files a version makes large; a column check
-- is named after its column (`reason`), and a later value is added with MODIFY COLUMN, also instant. Rerunnable (ADD
-- COLUMN IF NOT EXISTS). A 60 s lock_wait_timeout (a long transaction or backup: it fails with nothing changed).
SET STATEMENT lock_wait_timeout = 60 FOR
ALTER TABLE round_source_file
  ADD COLUMN IF NOT EXISTS reason VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NULL DEFAULT NULL
    CHECK (BINARY reason IN ('coi', 'excluded_round', 'category', 'region', 'monument', 'nomination', 'media_type',
      'size', 'mpx', 'previous', 'other')),
  ALGORITHM=INSTANT, LOCK=NONE;

-- An older binary runs on this schema but neither reads nor writes the column: its list steps write no reason (NULL:
-- "Not eligible", as before), and its pages show none. Nothing to finish before rolling back.
-- Undo, after reopen (the reasons recorded are lost; the files stay 'ineligible'):
--   ALTER TABLE round_source_file DROP COLUMN IF EXISTS reason, ALGORITHM=INSTANT, LOCK=NONE;
--   DELETE FROM flyway_schema_history WHERE version = '124';
