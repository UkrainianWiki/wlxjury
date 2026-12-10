-- Removing a person from a contest (docs/plans/2026-12-10-remove-contest-member.md, step 2,
-- feature/remove-contest-member; decisions D1-D8 by the maintainer 2026-12-10): an admin of the contest, or root,
-- removes a member who has no rounds, votes or comments there (services.MembershipRemoval). The removal is recorded in
-- the account change log as one row of the new field membership_removed: on the removed account, the contest's id,
-- the former role in old_value. The contest's change log page and the account's edit page keep showing it after the
-- person has left; the owner reads it as an in-app notice (services.AccountNotices, D5).
--
-- account_change's field CHECK (V96, widened by V106, V107 and V112, whose values it keeps) gains membership_removed.
-- One ALTER that drops the check and adds it again (db practices §8.0): it either fails whole, the check unchanged, or
-- commits; rerunnable (DROP CONSTRAINT IF EXISTS). The CHECK copies the table (a few hundred rows in production;
-- milliseconds; writes wait for it). A 60 s lock_wait_timeout (a long transaction or backup: it fails with nothing
-- changed).
SET STATEMENT lock_wait_timeout = 60 FOR
ALTER TABLE account_change DROP CONSTRAINT IF EXISTS account_change_field_chk,
  ADD CONSTRAINT account_change_field_chk
    CHECK (BINARY field IN ('email', 'password', 'role', 'name', 'wiki_account', 'root', 'account_created',
                            'invitation', 'invitation_cancelled', 'password_link', 'share_link', 'sessions_ended',
                            'account_joined', 'account_retired', 'series_admin_granted', 'series_admin_revoked',
                            'series_admin_from_year', 'series_admin_confirmed', 'membership_removed'));

-- An older binary runs on this schema: it writes none of the new rows, and shows the ones written by its message key
-- (account.change.field.membership_removed), which it lacks. Nothing to finish before rolling back.
-- Undo, after reopen (the removals' log rows are lost; the memberships stay removed):
--   DELETE FROM account_change WHERE field = 'membership_removed';
--   ALTER TABLE account_change DROP CONSTRAINT IF EXISTS account_change_field_chk,
--     ADD CONSTRAINT account_change_field_chk CHECK (BINARY field IN ('email', 'password', 'role', 'name',
--     'wiki_account', 'root', 'account_created', 'invitation', 'invitation_cancelled', 'password_link', 'share_link',
--     'sessions_ended', 'account_joined', 'account_retired', 'series_admin_granted', 'series_admin_revoked',
--     'series_admin_from_year', 'series_admin_confirmed'));
--   DELETE FROM flyway_schema_history WHERE version = '125';
