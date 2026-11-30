-- A round's file source, explicit (docs/plans/2026-11-28-round-editing-parity.md, R1). A round
-- without a row keeps the legacy selection rules. Each save of a source writes a new version (a row
-- here) with its round, in the round's transaction; the round's latest row is its source, and a
-- distribution job is pinned to the version it was queued with.
CREATE TABLE IF NOT EXISTS round_source (
  id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY,
  round_id BIGINT UNSIGNED NOT NULL,
  contest_id BIGINT UNSIGNED NOT NULL,
  checked_by BIGINT UNSIGNED NOT NULL,
  created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  mode VARCHAR(16) NOT NULL,
  KEY round_source_round_idx (round_id, id),
  KEY round_source_contest_idx (contest_id),
  CONSTRAINT round_source_round_fk FOREIGN KEY (round_id) REFERENCES round (id) ON DELETE CASCADE,
  CONSTRAINT round_source_contest_fk FOREIGN KEY (contest_id) REFERENCES contest_jury (id) ON DELETE CASCADE,
  CONSTRAINT round_source_mode_chk CHECK (BINARY mode IN ('all', 'category', 'previous', 'list'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_general_ci;

-- A list version's lines: every non-empty line as submitted, with its outcome. A line is 'pending'
-- until the round's fill job resolves it on Commons; 'unreadable' and 'duplicate' (the same title
-- as an earlier line) are known when the list is saved.
CREATE TABLE IF NOT EXISTS round_source_input (
  source_id BIGINT UNSIGNED NOT NULL,
  line_number INT UNSIGNED NOT NULL,
  submitted MEDIUMTEXT NOT NULL,
  outcome VARCHAR(16) NOT NULL,
  page_id BIGINT NULL,
  PRIMARY KEY (source_id, line_number),
  -- the next pending lines, and the lines of one status on the list's page
  KEY round_source_input_outcome_idx (source_id, outcome, line_number),
  CONSTRAINT round_source_input_source_fk FOREIGN KEY (source_id) REFERENCES round_source (id) ON DELETE CASCADE,
  CONSTRAINT round_source_input_outcome_chk CHECK (BINARY outcome IN
    ('pending', 'found', 'renamed', 'duplicate', 'missing', 'unreadable', 'unresolved'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_general_ci;

-- The files a list version's lines name, with the information Commons gave when the job resolved
-- them (checked_info), kept apart from the shared images row (local_info: that row then, for the
-- page's difference marker), and whether the round's rules took them then ('deleted': a file the tool
-- had marked deleted on Commons then, not eligible; a version's dispositions never change, a
-- re-apply writes a new version). Keyed by the Commons
-- page id: never replaced by title.
CREATE TABLE IF NOT EXISTS round_source_file (
  source_id BIGINT UNSIGNED NOT NULL,
  page_id BIGINT NOT NULL,
  checked_title VARCHAR(512) NULL,
  checked_info MEDIUMTEXT NULL,
  local_info MEDIUMTEXT NULL,
  disposition VARCHAR(16) NOT NULL,
  PRIMARY KEY (source_id, page_id),
  CONSTRAINT round_source_file_source_fk FOREIGN KEY (source_id) REFERENCES round_source (id) ON DELETE CASCADE,
  CONSTRAINT round_source_file_disposition_chk CHECK (BINARY disposition IN ('eligible', 'ineligible', 'deleted'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_general_ci;

-- An older release ignores these tables and fills a list round from the whole contest. What to do
-- before rolling back, and the rollback SQL: docs/plans/2026-11-02-roadmap.md, "Before any
-- production deploy of 26.11.18".
