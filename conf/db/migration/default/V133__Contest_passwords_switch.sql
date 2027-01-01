-- A contest's password switch (modularization P2, docs/plans/2026-12-30-password-switches-plan.md): 1, the default,
-- its members may sign in with a password; 0, they use Google or Wikimedia, unless another contest of theirs has
-- passwords on (db.scalikejdbc.PasswordUse). Every existing contest has them on, and so has a new one. Switching
-- changes no hash and ends no session. The app reads and sets it through ContestJuryJdbc.passwordsOn and setPasswordsOn.
--
-- A switch is logged as a contest_change kind of its own, passwords.
--
-- Schema only: one column and the kind CHECK (V115's values kept), no data changes. Rerunnable (ADD COLUMN IF NOT
-- EXISTS; the CHECK dropped if there and added again). The column: ALGORITHM = INSTANT, metadata only (existing rows
-- read the default; the statement fails rather than copies). The CHECK copies contest_change, stated so (db practices
-- §8.6): ALGORITHM = COPY, LOCK = SHARED, reads go on and writes wait for it (a small log table). A 60 s
-- lock_wait_timeout (a long transaction or backup: the statement fails with nothing changed).
SET STATEMENT lock_wait_timeout = 60 FOR
ALTER TABLE contest_jury
  ADD COLUMN IF NOT EXISTS passwords_on TINYINT(1) NOT NULL DEFAULT 1,
  ALGORITHM = INSTANT;

SET STATEMENT lock_wait_timeout = 60 FOR
ALTER TABLE contest_change DROP CONSTRAINT IF EXISTS contest_change_kind_chk,
  ADD CONSTRAINT contest_change_kind_chk
    CHECK (kind IN ('created', 'identity', 'series_assigned', 'series_unassigned', 'series_changed',
                    'split_out', 'split_in', 'split_undone', 'retired', 'unretired',
                    'round_juror_stopped', 'round_juror_reopened', 'round_juror_closed',
                    'round_created', 'round_changed', 'round_filters_reapplied', 'round_track_changed',
                    'passwords')),
  ALGORITHM = COPY, LOCK = SHARED;

-- An older binary runs on this schema but neither reads nor writes the column: every password works again, in a
-- contest that switched them off too; its change log shows a switch by a message key it lacks.
-- Undo, after reopen (the contests' switches and their entries are lost: passwords are on everywhere):
--   DELETE FROM contest_change WHERE kind = 'passwords';
--   ALTER TABLE contest_change DROP CONSTRAINT IF EXISTS contest_change_kind_chk,
--     ADD CONSTRAINT contest_change_kind_chk CHECK (kind IN ('created', 'identity', 'series_assigned',
--     'series_unassigned', 'series_changed', 'split_out', 'split_in', 'split_undone', 'retired', 'unretired',
--     'round_juror_stopped', 'round_juror_reopened', 'round_juror_closed', 'round_created', 'round_changed',
--     'round_filters_reapplied', 'round_track_changed'));
--   ALTER TABLE contest_jury DROP COLUMN IF EXISTS passwords_on;
--   DELETE FROM flyway_schema_history WHERE version = '133';
