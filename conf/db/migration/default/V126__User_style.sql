-- The user's colour set (controllers.Style, docs/plans/2026-12-10-contest-themes.md, D1): 'codex',
-- 'spring' or 'autumn' as chosen (POST /style). NULL, every account's to begin with, is "As the
-- contest": a page shows the set of the contest it runs in (WLE Spring, WLM Autumn, any other
-- Wikimedia Codex). The app reads only those three values (Style.find).
--
-- 1. The column: ALGORITHM = INSTANT, metadata only (existing rows read NULL; the statement fails
--    rather than copies). Rerunnable. A 60 s lock_wait_timeout for the metadata lock (a long
--    transaction or backup: the statement fails with nothing changed).
SET STATEMENT lock_wait_timeout = 60 FOR
ALTER TABLE users
  ADD COLUMN IF NOT EXISTS style VARCHAR(16) NULL DEFAULT NULL,
  ALGORITHM = INSTANT;

-- 2. The allowlist, compared byte for byte (db practices §1); NULL passes. One statement, so a
--    failure can't leave the column without its check; rerunnable. MariaDB checks the existing
--    rows (all NULL) as it adds it, which copies the table (as V90's check did), stated so
--    (db practices §8.6): ALGORITHM = COPY, LOCK = SHARED, reads go on and writes to `users`
--    wait for the copy; `users` is small (a few thousand rows: under a second).
SET STATEMENT lock_wait_timeout = 60 FOR
ALTER TABLE users DROP CONSTRAINT IF EXISTS users_style_chk,
  ADD CONSTRAINT users_style_chk CHECK (BINARY style IN ('codex', 'spring', 'autumn')),
  ALGORITHM = COPY, LOCK = SHARED;

-- An older binary runs on this schema but neither reads nor writes the column: its pages show the
-- `style` cookie's set, or Wikimedia Codex before step 2. Nothing to finish before rolling back.
-- Undo, after reopen (the users' choices are lost):
--   ALTER TABLE users DROP CONSTRAINT IF EXISTS users_style_chk, DROP COLUMN IF EXISTS style;
--   DELETE FROM flyway_schema_history WHERE version = '126';
