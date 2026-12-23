-- The contest's thumbnail size scheme (org.intracer.wmua.ThumbSizes, docs/plans/2026-11-19-own-gallery-tiles.md
-- §3.5, decided Q4): 'legacy', the widths its pages have asked for since before the plan, or 'standard', Wikimedia's
-- own widths. Every existing contest is 'legacy' (the default), and so is a new one until the plan's G-3; only the
-- contest's "Switch to standard sizes" run, or root by hand, sets 'standard'. The app reads it through
-- ContestJuryJdbc.thumbSizes.
--
-- 1. The column: ALGORITHM = INSTANT, metadata only (existing rows read the default; the statement fails rather
--    than copies). Rerunnable. A 60 s lock_wait_timeout for the metadata lock (a long transaction or backup: the
--    statement fails with nothing changed).
SET STATEMENT lock_wait_timeout = 60 FOR
ALTER TABLE contest_jury
  ADD COLUMN IF NOT EXISTS thumb_sizes VARCHAR(16) NOT NULL DEFAULT 'legacy',
  ALGORITHM = INSTANT;

-- 2. The allowlist, compared byte for byte (db practices §1). One statement, so a failure can't leave the column
--    without its check; rerunnable. MariaDB checks the existing rows (all 'legacy') as it adds it, which copies the
--    table (as V126's check did), stated so (db practices §8.6): ALGORITHM = COPY, LOCK = SHARED, reads go on and
--    writes to `contest_jury` wait for the copy; `contest_jury` is small (a few hundred rows: well under a second).
SET STATEMENT lock_wait_timeout = 60 FOR
ALTER TABLE contest_jury DROP CONSTRAINT IF EXISTS contest_jury_thumb_sizes_chk,
  ADD CONSTRAINT contest_jury_thumb_sizes_chk CHECK (BINARY thumb_sizes IN ('legacy', 'standard')),
  ALGORITHM = COPY, LOCK = SHARED;

-- An older binary runs on this schema but neither reads nor writes the column: its pages ask for the legacy widths,
-- which the cache keeps for every contest. Nothing to finish before rolling back.
-- Undo, after reopen (a switched contest's choice is lost; its standard thumbnails stay on disk):
--   ALTER TABLE contest_jury DROP CONSTRAINT IF EXISTS contest_jury_thumb_sizes_chk, DROP COLUMN IF EXISTS thumb_sizes;
--   DELETE FROM flyway_schema_history WHERE version = '127';
