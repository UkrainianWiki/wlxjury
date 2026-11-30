-- A round's directions for jurors, its coordinator note and its informational deadline
-- (docs/plans/2026-11-28-round-editing-parity.md, R2's first item). All three are set on the round form,
-- for a new round and an existing one at any time, also while its jurors vote
-- (db.scalikejdbc.Round.setDetails):
--
--  * directions: plain text for the round's jurors, shown on the pages where they vote and to those who
--    may view the round; escaped, its line breaks kept; no HTML or Markdown;
--  * coordinator_note: plain text for those who see the round's organisation info (root, the contest's
--    admins and organizers), never shown to jurors;
--  * deadline: a date only, no time and no timezone, so it reads the same for everyone; it enforces
--    nothing (voting is never blocked by it).
--
-- NULL is none. The texts' limit (Round.DetailsMaxLength) is the round form's, not a column's: TEXT
-- keeps the round row small. A change is logged through the round change log (V114,
-- db.scalikejdbc.RoundChanges) as part of the save's round_changed or round_created entry, its texts
-- cut there as every text value is; no new kind, so the kind CHECK is left as it is.
--
-- Schema only: three nullable columns, no data changes. Rerunnable (ADD COLUMN IF NOT EXISTS).
-- ALGORITHM=INSTANT, LOCK=NONE, as V118: nullable TEXT and DATE columns are added instantly on MariaDB
-- 10.6+; a server that would copy the table refuses the statement instead, and the deploy stops with V119
-- failed before `round` changed. A 60 s lock_wait_timeout (a long transaction or backup: it fails with
-- nothing changed).
SET STATEMENT lock_wait_timeout = 60 FOR
ALTER TABLE round
  ADD COLUMN IF NOT EXISTS directions TEXT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL,
  ADD COLUMN IF NOT EXISTS coordinator_note TEXT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL,
  ADD COLUMN IF NOT EXISTS deadline DATE NULL DEFAULT NULL,
  ALGORITHM=INSTANT, LOCK=NONE;

-- An older binary runs on this schema: it neither reads nor writes the columns, so its pages show none
-- of them and its saves keep them; its change log shows an entry's new fields by their stored names.
-- Undo, after reopen (the directions, notes and deadlines are lost; their change log entries stay):
--   ALTER TABLE round DROP COLUMN IF EXISTS directions, DROP COLUMN IF EXISTS coordinator_note,
--     DROP COLUMN IF EXISTS deadline;
--   DELETE FROM flyway_schema_history WHERE version = '119';
