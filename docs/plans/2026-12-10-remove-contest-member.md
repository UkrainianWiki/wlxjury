# Removing a person from a contest

**Status:** Decided (2026-12-10). The maintainer's decisions are under [Decisions](#decisions). No question is open.
Step 1 is built (#389, merged); step 2 is built in #392 ([Work order](#work-order), with what it does differently).

**Goal:** an admin who added a person to a contest by mistake (with the users page's add row, Import users, a search
result's "Add to this contest" or "Add people from another of your contests") can take them out of it again.

**Spec:** the maintainer's report of 2026-12-10: "Once you have added a user, you cannot remove it." Read with:

- [secure-coding](../security/secure-coding.md): §9 (authorization), §10 (roles), §11 (CSRF), §13 (logs) and §14
  (accounts: retirement, joins, the change log);
- [db practices](../db/practices.md): §5 (transactions) and §7.1 (lock order);
- the [existing accounts plan](2026-11-16-existing-accounts.md) (retiring an account, A-4) and the
  [account join plan](2026-11-03-account-join.md).

## Decisions

All decided by the maintainer on 2026-12-10, each the recommended answer.

- **D1 (Q1):** a member with rounds, votes or comments in the contest is not removed; the page offers "No role" instead.
- **D2 (Q2):** the last-admin guard also applies to a role change away from admin, for everyone but root, in PR 1.
- **D3 (Q3):** an admin may remove themselves while another admin remains, with the `member.remove.self` line.
- **D4 (Q4):** a placeholder left with no ties is retired in the same step, automatically, as the confirm page says.
- **D5 (Q5):** the owner learns of the removal by an in-app notice only, no mail.
- **D6 (Q6):** one person at a time: no bulk removal and none from Import users.
- **D7 (Q7):** board, auditor and staff members are removed like any empty member, with the COI line on the confirm page.
- **D8 (Q8):** an admin may remove another admin of the contest, except the last one and a series-protected Admin row.

## Today

The users page (`UserController.users`, UserController.scala:47) is for root, the contest's admins and the admins of
its series (`accountAdminPermission`, Secured.scala:296). Organizers and jurors can't open it, and they manage nobody.

| The person | An admin of the contest (series admins too) | Root |
|---|---|---|
| **A member** (a `user_contest` row) | Can change the role, "No role" included (`updateAccount`, UserController.scala:976). Can't remove the row: `UserContestJdbc.delete` (UserContestJdbc.scala:104) is called only by tests. | The same. Also edits any account, root's own field included. |
| **A pending invitee** (an existing account that may not take the role directly, so the role waits in an invitation; no membership) | **Cancel** on the users page's links table (`cancelInvitation`, UserController.scala:1429; users.scala.html:396). This removes them. | The same. |
| **A new person, invited** (an account created by the add, with a membership and an invitation) | Cancel revokes the link only. The membership stays, and so does the account. | The same. |
| **A placeholder** (no email, no password, no identity: `UserService.isPlaceholder`, UserService.scala:887) | Can change the role. On Edit user, the "wiki account taken" panel can add the real account instead and retire this one in the same step (`AccountRetirement.retire`, UserController.scala:159). That panel appears only when another account has the same wiki account. | The same. |

**Retiring an account** (`services.AccountRetirement`) is the only way an account leaves a contest today. It isn't a
removal from one contest, though:

- it deletes all of the account's memberships and closes the account;
- it is allowed only for an empty account (no votes, rounds, comments, identities or API tokens);
- it is offered only in the wiki-account-taken panel, beside an add of the other account. Root has no other way to
  retire an account either.

The account join is the other path, and it is for duplicates only.

**What "No role" (`User.NO_ROLE`, User.scala:220) does:**

- The membership is inactive (`UserContest.active`, `User.INACTIVE_ROLES`, User.scala:233). The person opens nothing
  in the contest: a page there is denied as `membership_inactive`.
- They can still sign in, to their other contests, or to a denial page if they have none.
- They can't vote: `User.mayVoteIn` needs the jury role.
- Their files are no longer conflicts of interest (`User.COI_ROLES` leaves out "no").

**What "No role" doesn't do:**

- The person stays on the users page, with "No role" in the role column.
- Their `round_user` rows stay active, so their unrated files stay theirs until an admin pauses them or reassigns the
  files.
- Their live invitations into the contest stay. The role change revokes only the ones that would give a role
  (`revokePendingRoles`).
- The membership still counts as a tie. Other contests' admins can't edit the account (`canEditAccount`), and an admin
  of this contest can still retire it.

**Gaps found while reading** (to check with a test in PR 1):

- Nothing refuses an admin who demotes themselves, or the contest's last admin, to "No role": the role write at
  UserController.scala:976 has no such check.
- The writers of `round_user` re-check that the account isn't retired (`User.lockLive`: RoundService.scala:177 and :615,
  RoundRebalanceService.scala:223, RoundRebalanceHandler.scala:373 and :708). They don't re-check that it still holds
  the jury role. Today a juror set to "No role" while a round's form or review page is open can still be given files.
  A removal would have the same race.

## What removal means

A removal acts on one contest only and is decided by what the person has **in that contest**:

| What the person has in this contest | What Remove does |
|---|---|
| Nothing: no `round_user` row in its rounds, no `vote`, `vote_aside` or `vote_orphan` row in its rounds, no comment with its `contest_id` | It deletes the `user_contest` row. It revokes the account's unused invitations into this contest and the password links made in it. It records one change log row. |
| Rounds, votes or comments (a juror who judged, or who was given files) | **Refused (Q1).** These rows are the round's results and history. Juror menus, statistics and exports read them from `vote` and `round_user`, not from memberships. The page offers "No role" instead and, for an open round, says to pause the juror on its "Jurors and voting" page. |
| Only an invitation (a pending invitee) | Nothing to remove: the users page's Cancel covers it. The confirm page links there. |
| A board, auditor or staff role | It is removed like any empty member. The confirm page says that their files will no longer be conflicts of interest (Q7). "No role" does the same today. |
| A placeholder that is in no other contest and has no live invitation | It is removed, and the account is retired in the same transaction through `AccountRetirement.retireIn` (Q4). Otherwise nobody but root could ever retire it. |

**Never removed:**

- a root account or a series admin (`User.isProtectedTarget`, User.scala:1104), by anyone but root;
- the contest's last admin (Q2). The last admin means that the contest has no other active admin membership and no
  live series admin grant (`SeriesAdminJdbc.liveForContest`). Root may remove the last admin, since root administers
  every contest. This keeps the rule that a contest's only admin can always administer it.
- an account that an account join holds (`AccountJoinJdbc.joining`, as the role change refuses it);
- anyone while a `round_distribution` or `round_rebalance` job is queued or running in the contest (the M4 rule of
  `AccountRetirement.busy`, limited to this contest).

The removal is one short transaction, so it needs no job. The lock order is §14's: the account's `users` row
(`User.lockRow`), then `user_contest`, then `account_token`. Inside the transaction:

1. Every rule above is read again under the lock.
2. The membership is deleted and the links are revoked.
3. "Nothing in this contest" is read once more.
4. The change log row is written.

PR 1 closes the race with round creation. Every `round_user` writer that calls `User.lockLive` also requires an active
jury membership in the round's contest (one helper, `User.lockLiveJurors(contestId, ids)`). So an assignment either
commits first, and the removal is refused, or waits for the removal and leaves the person out.

After a removal, the person's other contests are unchanged. If this contest was their only tie to another admin's
reach, that admin may now edit the account (`canEditAccount`). That is the same as if they had never been added: the
person had no votes or rounds here.

## Who may remove whom

The rules match the add rules (`User.mayAssignRoles`, User.scala:257) and the role change (`seriesRoleWriteAllowed`,
UserController.scala:1698):

- **Root:** any member of any contest, root accounts and the last admin included.
- **An admin of the contest, or a series admin through `accountReach`:** a member of this contest who isn't a protected
  target. Another admin may be removed (Q8), except a series-protected Admin row and the last admin. The actor may
  remove themselves only if another admin remains (Q3).
- **Refused:** organizers, jurors, a membership without access ("No role", board), another contest's admin, and anyone
  signed out. The `Secured` builder refuses all of these with a denial logged on `security.authz`.

**The action:** `withAuth(accountAdminPermission(Some(contestId)))`. The person is looked up with
`User.findInContest(id, contestId)`. Someone who isn't a member, or whose account is retired, gets a 404, never a `.get`.
The check runs as the user in that contest (`Secured.inContest`) and never switches the session's contest.

**The negative tests** (one spec, `RemoveMemberSpec`): another contest's admin, an organizer, a juror, an admin whose
membership is "No role", signed out, a missing CSRF token, a GET that changes nothing, and a target that is root or a
series admin (as an admin). Also: the last admin (as an admin, and as themselves), a target with votes, a round
assignment or a comment, a target in a join, a round job running, and the race of a removal with a round creation.
`RouteAuthSpec` and `SignedOutSpec` cover the two new routes.

## UI

- **Where:** on the users page, a **Remove…** button on each member's row, beside Edit. Edit user also gets the link,
  under the role. Both open a confirm page:
  - `GET /users/:id/remove?contestId=` (`UserController.removeFromContestPage`). It only reads. It says what will happen
    or why it can't happen, with the facts the confirm needs: counts of rounds, votes and comments in this contest, the
    COI role, and whether the account is a placeholder.
  - `POST /users/:id/remove?contestId=` with `@csrfField()` (`UserController.removeFromContest`). It decides
    everything again and redirects to the users page with a flash.

  The page works without script. The Modern Web Guidance skill is consulted for the button and the page.
- **The wording** (proposed English, keys in all four `conf/messages.*` files):

| Key | English |
|---|---|
| `member.remove` | Remove… |
| `member.remove.title` | Remove {0} from {1}? |
| `member.remove.what` | They will no longer be able to open this contest. Their account and their other contests stay as they are. Their unused invitations and password links into this contest are cancelled. |
| `member.remove.coi` | Their files will then no longer be conflicts of interest in this contest. |
| `member.remove.self` | You will no longer be able to open this contest. |
| `member.remove.placeholder` | Nobody can sign in to this account, and it is in no other contest, so it will be closed too. |
| `member.remove.confirm` | Remove from this contest |
| `member.removed` | {0} was removed from this contest. |
| `member.remove.refused.work` | {0} has rounds, votes or comments in this contest, which stay in its results. Set their role to "No role" instead: they will no longer be able to open the contest. To stop them in an open round, pause them on its "Jurors and voting" page. |
| `member.remove.refused.last.admin` | {0} is this contest's only admin. Make someone else an admin first, or ask root. |
| `member.remove.refused.protected` | Only root can remove a root user or a series admin. |
| `member.remove.refused.round.job` | A round of this contest is being given out to its jurors. Try again when that has finished. |
| `member.remove.invitee` | {0} has only an invitation into this contest: cancel it in the links below. |

An account in a join reuses `account.join.in.progress`. A target that is gone gets `error.user.not.found` (404).

## Audit

- **The change log:** one `account_change` row, with the new field `membership_removed`, the contest's id and the old
  role in `old_value`. Each revoked invitation also gets an `invitation_cancelled` row, as Cancel writes today. A
  retired placeholder gets the `account_retired` row that `retireIn` writes. The contest's change log page
  (`/admin/account-changes`) keeps showing these rows after the person has left.
  - The new field widens V96's `account_change_field_chk`. It needs one migration with a single `ALTER` that drops the
    constraint and adds it again with every current value kept (as V112 does; db §8.0).
- **The owner's notice (Q5):** an in-app notice, "{admin} removed you from {contest}", read from that row
  (`AccountNotices`). No mail.
- **The logs** (`security.account`, ids only; the event names go in operations §1.3):
  - `membership_removed accountId= byAccountId= contestId= role= links= retired=true|false`
  - `membership_remove_refused accountId= byAccountId= contestId= reason=not_allowed|invitee|last_admin|work|protected|join|round_job`

## Undo

Adding the person again works as any add (the add row, search, Import users, Add from contest) and gives a new
membership. Nothing in rounds is lost, since only members with nothing in the contest are removed. What is lost:

- **The former role.** The change log row has it.
- **The revoked invitations and links.** A new invitation is mailed only if ticked.
- **The retired placeholder (Q4).** An add by the same wiki account makes a new placeholder: a retired row is never
  matched (`UserService.matchAccount`, `User.otherAccountsWithWikiAccount`).

## Options

- **A. Remove empty members only; refuse the rest and offer "No role" (recommended).** No result or history loses its
  person, the transaction is small, and it reuses retirement's checks, limited to one contest.
- **B. Remove anyone, keeping their votes, comments and `round_user` rows.**
  - Round pages would show a juror whom the users page no longer lists. The contest's admin couldn't open their Edit
    user page (`editableUser` needs a membership) to fix anything.
  - Compared with "No role", it adds only that the person is hidden.
- **C. Hide "No role" members from the users page instead of deleting rows.** This doesn't cover the case that was
  reported (a mistaken add), and it leaves the invitations live.

## Open questions

None. Q1 to Q8 were decided and closed as D1 to D8 ([Decisions](#decisions)).

## Work order

Each step is a PR to `master`, merged after review.

1. **`fix/round-jurors-recheck-membership`:**
   - `User.lockLiveJurors(contestId, ids)`, used by every `round_user` writer that uses `lockLive` today;
   - the last-admin guard on the role change (Q2);
   - specs for both races, and the negative cases of Q2;
   - a register line if the security review asks for one.
2. **`feature/remove-contest-member`:**
   - the migration (`membership_removed`);
   - `services.MembershipRemoval` (`refusal` for the page, `remove` under the locks, the Q4 retirement through
     `retireIn`);
   - the two routes and the confirm page, the users page's button and Edit user's link;
   - the messages in all four files, and the `AccountNotices` entry (Q5);
   - `RemoveMemberSpec` with the negative cases, and `RouteAuthSpec` / `SignedOutSpec`;
   - secure-coding §14 ("Removing a person from a contest"), operations §1.3's event names and the users help topic;
   - the changelog fragment.

   Built in #392, with these differences from the text above:
   - one's own removal (D3) writes its `membership_removed` row with `AccountChangeJdbc.create`, since
     `AccountChangeLog.record` skips a change by the account itself; the notice leaves it out;
   - a placeholder is retired (D4) when it has no live link into *another* contest (this contest's are revoked by the
     removal) and only where `AccountRetirement.refusal` allows it (not, for example, an admin placeholder removed by
     a non-root admin); otherwise only its membership goes. A retirement refused inside the transaction after all
     refuses the removal (`round_job` or `work`);
   - a series admin can't remove their own Admin row: protected targets are root's, as for the role change; D3 is
     for ordinary admins;
   - message keys beyond the UI table: `member.remove.facts`, `member.remove.back`, `account.notices.removed`,
     `account.change.field.membership_removed`, `help.more.remove-person`; `member.remove.invitee` points to the users
     page's list of invitations; `account.notices.title` and `.bar` say removals too;
   - the refusal log's reasons add `not_allowed` and `invitee`; a retirement through a removal is also logged
     `account_retired … via=membership_removed`;
   - a form sent twice lands on the users page with the removal's message, not a 404;
   - an accepted gap: a comment's insert takes no lock on its author's `users` row, so a comment committed between the
     last read and the commit stays (secure-coding §14). The review found that a co-admin who administers all of
     another admin's contests can demote or remove that admin and then set their password: register AA1 (open,
     older than this plan).

## Not in this plan

- A person leaving a contest on their own (from their profile).
- Removing jurors who have votes or rounds (option B), and moving their votes.
- Closing an account with work (retirement stays for empty accounts only).
- Changing what "No role" does in rounds (pausing the juror automatically).
