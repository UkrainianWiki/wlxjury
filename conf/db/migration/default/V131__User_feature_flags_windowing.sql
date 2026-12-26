-- The windowing trial (controllers.FeatureFlag.Windowing, docs/plans/2026-11-19-own-gallery-tiles.md G-5b, decided
-- 2026-12-26: our own windowing of a continuous list behind a root-only flag, to try on real rounds) appended to a root
-- account's trials, users.feature_flags (V130). The column keeps its values and its default; '' is still no trial.
--
-- The column: the SET's new member appended at its end, ALGORITHM = INSTANT, metadata only (MariaDB changes a SET in
-- place while its stored size stays one byte, eight members or fewer; the statement fails rather than copies).
-- Rerunnable (the same definition again). A 60 s lock_wait_timeout for the metadata lock (a long transaction or backup:
-- the statement fails with nothing changed).
SET STATEMENT lock_wait_timeout = 60 FOR
ALTER TABLE users
  MODIFY COLUMN feature_flags SET('show_earlier', 'windowing') NOT NULL DEFAULT '',
  ALGORITHM = INSTANT;

-- An older binary runs on this schema: it reads the column through FeatureFlag.parse, which takes only the flags it
-- knows, so the windowing member is ignored and that trial is off. Nothing to finish before rolling back.
-- Undo, after reopen (the windowing trial is switched off in every row first; the SET shrinks by a copy, not instantly):
--   UPDATE users SET feature_flags = feature_flags & ~2 WHERE FIND_IN_SET('windowing', feature_flags);
--   ALTER TABLE users MODIFY COLUMN feature_flags SET('show_earlier') NOT NULL DEFAULT '';
--   DELETE FROM flyway_schema_history WHERE version = '131';
