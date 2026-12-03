-- A round's "Also add these files to the contest's files" as a stored setting (the round editing workflow review,
-- decisions Q7a, Q7b and Q9, work-order item G9; docs/plans/2026-11-28-round-editing-parity.md, R6a and R6b):
--
--  * round.also_to_contest: 1 when every search for the round's files (its creation's, a re-apply's, "Distribute new
--    files", the follow-up of an applied source edit) also links every file of the round from outside the contest
--    into the contest's files, those already in the round included; 0 (the default, every existing round) when the
--    files stay the round's only. Set on the round form (a new round, a re-apply) and on a source edit's apply
--    page, for a File list or a Commons category source only; replaces the job param `listToContest` that R6a and
--    R6b carried from one fill to the next (`RoundService.categoryToContest`).
--
-- The column is added instantly (ALGORITHM=INSTANT, LOCK=NONE, as V118, V119 and V121: a server that would copy the
-- table refuses the statement, and the deploy stops with V123 failed before the table changed); rerunnable (ADD
-- COLUMN IF NOT EXISTS). A 60 s lock_wait_timeout (a long transaction or backup: it fails with nothing changed).
SET STATEMENT lock_wait_timeout = 60 FOR
ALTER TABLE round
  ADD COLUMN IF NOT EXISTS also_to_contest TINYINT(1) NOT NULL DEFAULT 0,
  ALGORITHM=INSTANT, LOCK=NONE;

-- The rounds that had the choice ticked before this setting existed, as R6a and R6b carried it on: their latest fill
-- (a round_distribution job of mode 'fill', the newest by id) is done and carried `listToContest`, and their current
-- source (the newest applied version, a preview's proposed version left out) is still a File list or a Commons
-- category: their setting on, so that their next search keeps it. A fill superseded by a newer one without the choice,
-- or a latest fill that failed or was cancelled, turns nothing on. Only rounds created by a release with R6a (none on
-- production before 26.11.18); rerunnable (sets 1 only).
UPDATE round r SET r.also_to_contest = 1, r.created_at = r.created_at
WHERE r.also_to_contest = 0
  AND (SELECT j.status = 'done' AND JSON_CONTAINS(j.params, 'true', '$.listToContest')
       FROM job j
       WHERE j.kind = 'round_distribution' AND j.subject_type = 'round' AND j.subject_id = r.id
         AND JSON_VALUE(j.params, '$.mode') = 'fill'
       ORDER BY j.id DESC LIMIT 1) = 1
  AND (SELECT s.mode FROM round_source s
       WHERE s.round_id = r.id AND s.preview_job_id IS NULL ORDER BY s.id DESC LIMIT 1)
      IN ('list', 'commons_category');

-- An older binary runs on this schema but neither reads nor writes the column: its fills link nothing for a list or
-- Commons category round (nor carry the choice on), and a fill in this release's `link` phase (the step that links the
-- round's files, between its last adding step and `verify`) fails under it (an unknown phase): let those fills finish
-- before rolling back.
-- Undo, after reopen (the rounds' settings are lost; files already linked stay in the contests' files):
--   ALTER TABLE round DROP COLUMN IF EXISTS also_to_contest;
--   DELETE FROM flyway_schema_history WHERE version = '123';
