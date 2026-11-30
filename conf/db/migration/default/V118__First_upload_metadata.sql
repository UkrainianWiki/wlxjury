-- First Commons file upload (the file's oldest version), separate from the credited author
-- (docs/plans/2026-11-28-round-editing-parity.md, R3). Epoch milliseconds are UTC and avoid
-- JDBC/session timezone conversion. first_upload_checked is TRUE only once Commons answered the
-- file's upload history (a field may still be NULL: a hidden user); FALSE is not checked yet, also
-- after a lookup that got no answer. Additive and rerunnable; refuses rather than copy the images
-- table if instant DDL is unavailable.
-- Pre-deploy queries and the rollback SQL: docs/plans/2026-11-02-roadmap.md, "Before any production
-- deploy of 26.11.18". Rollback loses this metadata: ALTER TABLE round_source_file and images
-- DROP COLUMN IF EXISTS first_upload_ms, DROP COLUMN IF EXISTS original_uploader,
-- DROP COLUMN IF EXISTS first_upload_checked; then DELETE version 118 from flyway_schema_history.
-- Rolling back V117 needs this rollback first.
SET STATEMENT lock_wait_timeout = 60 FOR
ALTER TABLE images
  ADD COLUMN IF NOT EXISTS first_upload_ms BIGINT NULL DEFAULT NULL,
  ADD COLUMN IF NOT EXISTS original_uploader VARCHAR(255) NULL DEFAULT NULL,
  ADD COLUMN IF NOT EXISTS first_upload_checked BOOLEAN NOT NULL DEFAULT FALSE,
  ALGORITHM=INSTANT, LOCK=NONE;

-- A list version's files keep the same facts as the fill job found them (eligible and ineligible
-- files alike). Rows from before V118 keep first_upload_checked = FALSE. Dropping these columns in a
-- rollback loses them: a list then needs checking again before any upload-date rule is applied.
SET STATEMENT lock_wait_timeout = 60 FOR
ALTER TABLE round_source_file
  ADD COLUMN IF NOT EXISTS first_upload_ms BIGINT NULL DEFAULT NULL,
  ADD COLUMN IF NOT EXISTS original_uploader VARCHAR(255) NULL DEFAULT NULL,
  ADD COLUMN IF NOT EXISTS first_upload_checked BOOLEAN NOT NULL DEFAULT FALSE,
  ALGORITHM=INSTANT, LOCK=NONE;
