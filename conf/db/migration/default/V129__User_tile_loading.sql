-- How the account's tile galleries load their files (controllers.TileLoading, docs/plans/2026-11-19-own-gallery-tiles.md
-- §3.6, Q20, decided): 'pages', the pager as always, or 'continuous', the next files loaded as the person scrolls.
-- NULL, every account's to begin with and a new one's, is Pages, as V126's NULL style is "As the contest": a user row
-- read back equals the one written. Only the account itself changes it, from a gallery's Loading files menu
-- (POST /tile-loading, the account's own row only). The app reads only those two values (TileLoading.find).
--
-- 1. The column: ALGORITHM = INSTANT, metadata only (existing rows read NULL; the statement fails rather than
--    copies). Rerunnable. A 60 s lock_wait_timeout for the metadata lock (a long transaction or backup: the statement
--    fails with nothing changed).
SET STATEMENT lock_wait_timeout = 60 FOR
ALTER TABLE users
  ADD COLUMN IF NOT EXISTS tile_loading VARCHAR(16) NULL DEFAULT NULL,
  ALGORITHM = INSTANT;

-- 2. The allowlist, compared byte for byte (db practices §1); NULL passes. One statement, so a failure can't leave the
--    column without its check; rerunnable. MariaDB checks the existing rows (all NULL) as it adds it, which copies the
--    table (as V126's check did), stated so (db practices §8.6): ALGORITHM = COPY, LOCK = SHARED, reads go on and
--    writes to `users` wait for the copy; `users` is small (a few thousand rows: under a second).
SET STATEMENT lock_wait_timeout = 60 FOR
ALTER TABLE users DROP CONSTRAINT IF EXISTS users_tile_loading_chk,
  ADD CONSTRAINT users_tile_loading_chk CHECK (BINARY tile_loading IN ('pages', 'continuous')),
  ALGORITHM = COPY, LOCK = SHARED;

-- An older binary runs on this schema but neither reads nor writes the column: its galleries show pages. Nothing to
-- finish before rolling back.
-- Undo, after reopen (the accounts' choices are lost; every account is on pages again):
--   ALTER TABLE users DROP CONSTRAINT IF EXISTS users_tile_loading_chk, DROP COLUMN IF EXISTS tile_loading;
--   DELETE FROM flyway_schema_history WHERE version = '129';
