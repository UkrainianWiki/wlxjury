-- An account's coarse screen profile (org.intracer.wmua.ScreenProfile, docs/plans/2026-11-19-own-gallery-tiles.md
-- §3.5, "Screen profile and prefetch", decided 2026-11-23): two values only, not a fingerprint, no exact sizes:
--  * density: the screen's pixel ratio as a class, 1, 2 or 3 (1x, 2x, 3x);
--  * width:   the screen's size as a bucket, 'phone', 'laptop' or 'large' (screen-profile.js: by its narrower side
--             a phone, else by its wider side), the same whichever way the screen is turned.
-- A juror's gallery reports it by script when it differs from the stored one (POST /screen-profile, the account's
-- own row only); the paced prefetch of the thumbnail sizes it needs reads it. No row: none reported yet.
--
-- A new, empty table (db practices §8.6): a plain CREATE TABLE IF NOT EXISTS, rerunnable; its foreign key touches
-- only the metadata of `users`. A retirement deletes the account's row (services.AccountRetirement.retireIn, which
-- keeps the `users` row, so the cascade doesn't fire), and so does an account join, which retires the joined account;
-- the kept account keeps its own. The cascade covers a `users` row deleted by hand.
CREATE TABLE IF NOT EXISTS screen_profile (
  user_id    BIGINT UNSIGNED NOT NULL,
  density    TINYINT UNSIGNED NOT NULL,
  width      VARCHAR(8)       NOT NULL,
  updated_at TIMESTAMP        NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (user_id),
  CONSTRAINT screen_profile_user_id_fk FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE,
  CONSTRAINT screen_profile_density_chk CHECK (density IN (1, 2, 3)),
  CONSTRAINT screen_profile_width_chk CHECK (BINARY width IN ('phone', 'laptop', 'large'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_general_ci;

-- An older binary runs on this schema but neither reads nor writes the table. Nothing to finish before rolling back.
-- Undo, after reopen (the reported profiles are lost; the next gallery visits report them again):
--   DROP TABLE IF EXISTS screen_profile;
--   DELETE FROM flyway_schema_history WHERE version = '128';
