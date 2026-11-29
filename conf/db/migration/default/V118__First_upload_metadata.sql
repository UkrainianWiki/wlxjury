-- First Commons file upload, separate from credited author. Epoch milliseconds are UTC and
-- avoid JDBC/session timezone conversion. The flag distinguishes unknown from not yet checked.
-- Additive and rerunnable. Refuse rather than copy the images table if instant DDL is unavailable.
-- Pre-deploy: inspect table size and confirm instant ADD COLUMN support on the target server.
-- Rollback loses this metadata: ALTER TABLE images DROP COLUMN IF EXISTS first_upload_ms,
--   DROP COLUMN IF EXISTS original_uploader, DROP COLUMN IF EXISTS first_upload_checked;
-- then remove version 118 from flyway_schema_history before reapplying.
SET STATEMENT lock_wait_timeout = 60 FOR
ALTER TABLE images
  ADD COLUMN IF NOT EXISTS first_upload_ms BIGINT NULL DEFAULT NULL,
  ADD COLUMN IF NOT EXISTS original_uploader VARCHAR(255) NULL DEFAULT NULL,
  ADD COLUMN IF NOT EXISTS first_upload_checked BOOLEAN NOT NULL DEFAULT FALSE,
  ALGORITHM=INSTANT, LOCK=NONE;

-- The checked-source version keeps the same facts for its preview, including held files.
-- Older checked sources keep first_upload_checked = FALSE and retain their existing JSON.
-- Rollback also drops these three columns from round_source_file; checked snapshots then lose
-- their upload metadata and must be checked again before any upload-window rule is applied.
SET STATEMENT lock_wait_timeout = 60 FOR
ALTER TABLE round_source_file
  ADD COLUMN IF NOT EXISTS first_upload_ms BIGINT NULL DEFAULT NULL,
  ADD COLUMN IF NOT EXISTS original_uploader VARCHAR(255) NULL DEFAULT NULL,
  ADD COLUMN IF NOT EXISTS first_upload_checked BOOLEAN NOT NULL DEFAULT FALSE,
  ALGORITHM=INSTANT, LOCK=NONE;
