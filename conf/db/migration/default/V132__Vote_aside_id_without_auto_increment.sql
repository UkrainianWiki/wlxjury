-- vote_aside.id without AUTO_INCREMENT. A row aside keeps its vote's id (ImageJdbc.moveVotesAside's
-- REPLACE INTO vote_aside SELECT s.* FROM vote, the only writer), so the table's own counter is never used; it came with
-- CREATE TABLE ... LIKE selection (V63). With it, each move aside took the table's AUTO-INC lock, which at
-- innodb_autoinc_lock_mode 1 (the default) a REPLACE ... SELECT holds to its statement's end: a move aside waiting
-- inside that statement for a row lock (the duplicate check past an entry not purged yet, db practices §6.2) held it,
-- and the holder of that row, at its next move aside, waited for it: a deadlock (DeletedFilesSpec on CI, 2026-12-27;
-- VoteMovesLockSpec). Without the counter no move aside takes the table lock, and the first one only waits.
--
-- The column keeps its type, read from information_schema (bigint(20) unsigned, SERIAL's, on fresh and production
-- databases), and its key (the primary key on fresh databases, UNIQUE KEY id on production's: db practices §11, V6).
-- ALGORITHM = INSTANT, metadata only (the statement fails rather than copies). Rerunnable: once the counter is gone,
-- no statement runs. A 60 s lock_wait_timeout for the metadata lock (a long transaction or backup: the statement fails
-- with nothing changed).
SET @v132_type = (SELECT COLUMN_TYPE FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'vote_aside' AND COLUMN_NAME = 'id'
    AND EXTRA LIKE '%auto_increment%');
EXECUTE IMMEDIATE IF(@v132_type IS NULL, 'DO 0',
  CONCAT('SET STATEMENT lock_wait_timeout = 60 FOR ALTER TABLE vote_aside MODIFY COLUMN id ', @v132_type,
    ' NOT NULL, ALGORITHM = INSTANT'));
SET @v132_type = NULL;

-- An older binary runs on this schema: it writes rows aside with their votes' ids too. Nothing to finish before
-- rolling back.
-- Undo, after reopen (the counter back by a copy of vote_aside, which holds the votes of deleted and disqualified files):
--   ALTER TABLE vote_aside MODIFY COLUMN id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT;
--   DELETE FROM flyway_schema_history WHERE version = '132';
