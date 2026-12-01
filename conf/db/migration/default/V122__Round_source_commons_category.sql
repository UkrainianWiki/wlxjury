-- A round's source taken directly from a Commons category (docs/plans/2026-11-28-round-editing-parity.md,
-- R6b; the plan's decision 1 "Category intake" and the maintainer's decision of 2026-11-30 on files from
-- outside the contest's set): round_source.mode 'commons_category', "Commons category (all its files)",
-- besides V117's 'category' ("Category within contest files"). Its version is a list's: the round's fill
-- lists the category's files on Commons into round_source_input (their titles, 'pending'), then looks them
-- up as a pasted list's lines (round_source_file), so the version's outcomes, dispositions and pages are a
-- list's. The category is the round's own category rule (round.category, category2, category_clause), as for
-- 'category'; no new column.
--
-- Schema only, no data changes: the mode check is dropped and re-added in one statement on V117's
-- round_source, which MariaDB copies (small: a row per saved source, at most three applied and one proposed
-- per round; milliseconds to a second), rerunnable (DROP CONSTRAINT IF EXISTS). A 60 s lock_wait_timeout
-- (a long transaction or backup: it fails with nothing changed). 'commons_category' is 16 characters, the
-- column's width.
SET STATEMENT lock_wait_timeout = 60 FOR
ALTER TABLE round_source
  DROP CONSTRAINT IF EXISTS round_source_mode_chk,
  ADD CONSTRAINT round_source_mode_chk
    CHECK (BINARY mode IN ('all', 'category', 'previous', 'list', 'commons_category'));

-- An older binary runs on this schema but reads a 'commons_category' version as no list: its next fill of
-- such a round takes the contest's files in the round's category (the 'category' source), not the category's
-- own files, and a fill of one still in its 'resolve' phase fails (no list to resolve). So, before rolling
-- back past V122, let those rounds' fills and previews finish or cancel them (pre-deploy and rollback steps:
-- docs/plans/2026-11-02-roadmap.md, "Before any production deploy of 26.11.18", and docs/deployment.md).
-- Undo, after reopen (those rounds keep their files; their source reads as "Category within contest files"):
--   UPDATE round_source SET mode = 'category' WHERE mode = 'commons_category';
--   ALTER TABLE round_source DROP CONSTRAINT IF EXISTS round_source_mode_chk,
--     ADD CONSTRAINT round_source_mode_chk CHECK (BINARY mode IN ('all', 'category', 'previous', 'list'));
--   DELETE FROM flyway_schema_history WHERE version = '122';
