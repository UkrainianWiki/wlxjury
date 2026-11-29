-- Explicit sources are separate from legacy rounds, whose existing selection rules remain in force.
CREATE TABLE IF NOT EXISTS round_source (
  id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY,
  round_id BIGINT UNSIGNED NULL,
  target_round_id BIGINT UNSIGNED NULL,
  base_source_id BIGINT UNSIGNED NULL,
  base_settings_json MEDIUMTEXT NULL,
  contest_id BIGINT UNSIGNED NOT NULL,
  checked_by BIGINT UNSIGNED NOT NULL,
  created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  settings_json MEDIUMTEXT NULL,
  mode VARCHAR(16) NOT NULL,
  KEY round_source_round_idx (round_id, id),
  KEY round_source_target_idx (target_round_id),
  KEY round_source_contest_idx (contest_id),
  -- a check deletes the admin's drafts beyond the newest few (RoundSourceController.MaxDrafts)
  KEY round_source_actor_idx (checked_by, round_id, id),
  CONSTRAINT round_source_round_fk FOREIGN KEY (round_id) REFERENCES round (id) ON DELETE CASCADE,
  CONSTRAINT round_source_target_fk FOREIGN KEY (target_round_id) REFERENCES round (id) ON DELETE CASCADE,
  CONSTRAINT round_source_contest_fk FOREIGN KEY (contest_id) REFERENCES contest_jury (id) ON DELETE CASCADE,
  CONSTRAINT round_source_mode_chk CHECK (BINARY mode IN ('all', 'category', 'previous', 'list'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_general_ci;

-- Keep every submitted non-empty line, including those without a resolvable Commons ID.
CREATE TABLE IF NOT EXISTS round_source_input (
  source_id BIGINT UNSIGNED NOT NULL,
  line_number INT UNSIGNED NOT NULL,
  submitted MEDIUMTEXT NOT NULL,
  outcome VARCHAR(16) NOT NULL,
  page_id BIGINT NULL,
  PRIMARY KEY (source_id, line_number),
  CONSTRAINT round_source_input_source_fk FOREIGN KEY (source_id) REFERENCES round_source (id) ON DELETE CASCADE,
  CONSTRAINT round_source_input_outcome_chk CHECK (BINARY outcome IN ('found', 'renamed', 'duplicate', 'missing', 'unreadable', 'unresolved'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_general_ci;

-- Keep the checked Commons ID even if its local image is removed; never silently replace it by title.
CREATE TABLE IF NOT EXISTS round_source_file (
  source_id BIGINT UNSIGNED NOT NULL,
  page_id BIGINT NOT NULL,
  checked_title VARCHAR(512) NULL,
  checked_info MEDIUMTEXT NULL,
  local_info MEDIUMTEXT NULL,
  disposition VARCHAR(16) NOT NULL DEFAULT 'pending',
  PRIMARY KEY (source_id, page_id),
  CONSTRAINT round_source_file_source_fk FOREIGN KEY (source_id) REFERENCES round_source (id) ON DELETE CASCADE,
  CONSTRAINT round_source_file_disposition_chk CHECK (BINARY disposition IN ('pending', 'eligible', 'held'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_general_ci;
