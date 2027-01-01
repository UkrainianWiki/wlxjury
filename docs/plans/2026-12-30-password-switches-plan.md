# Switching passwords off (modularization P2) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Passwords can be switched off, and on again, for one contest or for the whole installation, with a count beforehand of the people who would be left without a way to sign in.

**Architecture:** One class, `PasswordUse`, holds the installation's switch and answers "may this account use a password?" from the database. Everything that checks, sets or offers a password takes it as a required parameter, so the compiler finds the callers. A contest's switch is a column with a page of its own. Tasks 1–4 change nothing visible while both switches are on, except on the own profile of somebody without a password (task 4); task 5 adds the page that can switch a contest off.

**Tech Stack:** Play 3, ScalikeJDBC, Twirl, Flyway, specs2, MariaDB in Testcontainers.

**Spec:** [2026-12-30-modularization.md](2026-12-30-modularization.md) §5, §7 ("Left for P2"), §8 and §9.

**State:** approved by the maintainer on 2026-12-30; built on `feature/password-switches` (V133). The security review and the PR follow.

## Decided here (approved by the maintainer, 2026-12-30)

The spec leaves these open.

1. **Root ignores the contests' switches.** Root never gets a role from a contest, so only the installation's switch counts, even if the account has old memberships. Root can then always sign in to undo a contest's switch.
2. **A retired contest still counts.** Its members keep their passwords through it until it is switched off too. The other account rules count retired contests as well.
3. **A series admin without a membership** is "in no contest" and follows the installation's switch.
4. **No password link where the account may use no password.** An admin or root sends an invitation instead, accepted with Google or Wikimedia. For this, a verified account whose password is switched off counts as one that needs an invitation. Links already sent go on working, with Google or Wikimedia only. An account in no contest gets no invitation: it is added to a contest first.
5. **A new contest starts with passwords on,** and the REST API neither shows nor changes the switch.
6. **`/setup` is refused while the installation's switch is off,** until P3: the root it makes couldn't sign in.
7. **A risk to accept:** somebody with a stolen session can already link their own Google account to it. For an account that may use no password, they could then confirm with that account and ask for an email change too. The old address, if verified, is told of the change, as today. Asking for a proof before linking would close this, for every account; it isn't in this plan.

## Global Constraints

- Branch `feature/password-switches` from `origin/master`, a worktree of its own; one PR, opened ready, with a security review before the merge.
- `wlxjury.auth.passwords = on | off`, default `on`; a contest's switch, default on.
- The question: installation off → no. On → yes if at least one contest the account is an active member of, or is being invited to, has passwords on; an account in no contest: yes. "Is being invited to": a live invitation that would give a role; one without a role went to a member already.
- No switch changes or deletes a hash, or ends a session.
- `User.mayTakeAccessRole`, `unclaimed`, `nothingHeld` and `rootUnproven` don't change: a switched-off password still counts as one there. So do `UserService.invitationRefused` and `ShareLinkService.neverSignedIn`.
- A refused password looks exactly like a wrong one: same status, same message, a hash checked all the same.
- A write that rests on a proof checks `User.lockUnchanged` in its own transaction (secure-coding §15). Lock order: `users`, then `account_token`, then `user_contest`.
- Logs hold ids, counts and our own codes. New message keys are in all four `conf/messages.*`.
- New specs use `ScopedDbSpec` / `ScopedAppDbSpec` and send requests through `call(action, request)`; `testkit.ExamplesAtOnceSpec` enforces it.
- sbt as in [the M0 plan](2026-12-30-source-roots-plan.md)'s Global Constraints. Imports, not full names; `sbt fmt`; `git commit -F <file> -- <paths>`.
- Before a template changes (tasks 2–6), consult the Modern Web Guidance skill (CLAUDE.md, "Front-end work"). No new JavaScript is needed.

## Review Focus

1. **The link's page is open when the contest's switch goes off,** then the password is sent: the page comes back with the reason and the Google and Wikimedia buttons; the link is unused. Task 3.
2. **An admin switches their contest off and is on the list themselves:** the page marks their own row, they stay signed in and can switch it on again. Task 5.
3. **An invitation into a contest with passwords on expires unused:** the account's password stops again, and works while the invitation is live. Task 1.
4. **Two tabs of the profile, one unlinked account in each:** the second unlinking has become the last one; it is refused with the warning, not done. Task 4.
5. **The provider is taken out of the configuration while contests are off:** the start warns with the number, and root's password still signs in. Tasks 1 and 6.

---

### Task 1: The question and the installation's switch

**Files:**
- Create: `conf/db/migration/default/V133__Contest_passwords_switch.sql` (check `master` and the open PRs for the number first)
- Create: `app/db/scalikejdbc/PasswordUse.scala`
- Modify: `app/db/scalikejdbc/ContestJuryJdbc.scala`, `app/db/scalikejdbc/ContestChangeJdbc.scala`, `app/modules/AppModule.scala`, `conf/application.conf`
- Test: `test/db/scalikejdbc/user/PasswordUseSpec.scala`, `test/db/scalikejdbc/user/PasswordUseConfigSpec.scala` (create)

**Interfaces:**
- Produces:
  ```scala
  /** The installation's switch, and whether an account may use a password. */
  final case class PasswordUse(installation: Boolean) {
    def allowed(accountId: Long)(implicit session: DBSession): Boolean
    /** Those of the accounts that may, in one query. */
    def allowedAmong(accountIds: Seq[Long])(implicit session: DBSession): Set[Long]
    /** A password that signs in now: `User.usableHash(account, this)` is there. */
    def usable(account: User)(implicit session: DBSession): Boolean
  }
  object PasswordUse {
    val Key = "wlxjury.auth.passwords"
    val On: PasswordUse
    val Off: PasswordUse
    /** Throws on an unknown value, another key under `wlxjury.auth`, and off without a provider. */
    def from(configuration: Configuration, providerConfigured: Boolean): PasswordUse
  }
  // ContestJuryJdbc; the switch is not a field of ContestJury, so no other save writes it
  def passwordsOn(contestId: Long)(implicit session: DBSession): Option[Boolean]
  def setPasswordsOn(contestId: Long, on: Boolean)(implicit session: DBSession): Boolean // whether it changed
  // ContestChangeJdbc
  val Passwords = "passwords"
  val SettingKinds: Seq[String] = Seq(Passwords)
  ```
- `PasswordUse` is bound in `AppModule` with `toInstance`, made before the database is touched, as the other settings are; `providerConfigured` is `googleConfigured || wikimediaConfigured` (a value, so that `db` gets no new reference to `services.oauth`, which M1 would have to cut).

- [ ] **Step 1: Write the migration.** `contest_jury.passwords_on TINYINT(1) NOT NULL DEFAULT 1`, added only if absent, and `contest_change_kind_chk` with V115's 17 values and `passwords`. V114 is the model: rerunnable, `lock_wait_timeout = 60`, the undo in a comment.
- [ ] **Step 2: Write the failing tests.** `PasswordUseSpec`, for `PasswordUse.On`, each row for `allowed` and for `allowedAmong`; every row is false for `PasswordUse.Off`:

| The account | Allowed |
|---|---|
| in no contest | yes |
| active in one contest, on | yes |
| active in one contest, off | no |
| active in two, one on and one off | yes |
| active in two, both off | no |
| active in one that is off, role `no` in one that is on | no |
| role `no` only, in one that is off | yes: it is in no contest |
| active in one that is off, and one that is on but retired | yes |
| active in one that is off, a live invitation with a role into one that is on | yes |
| the same, the invitation without a role | no |
| the same, the invitation used, revoked, expired or sent to a former address | no |
| no membership, a live invitation into one that is off | no |
| root, with a membership of one that is off | yes |

  Also: `usable` and `usableAmong` are false for a `RetiredLegacy` hash, for no hash, and for a legacy hash once its grace period is over, retired yet or not (one answer with `User.usableHash`); `setPasswordsOn` returns false when nothing changes; the hash in `users` is byte for byte the same after off and on.

  `PasswordUseConfigSpec` (no database): absent → on; `on`, `off` read; `ON`, `true`, `no`, `""` throw with the key's name in the message; `wlxjury.auth.password = off` (misspelt) throws; `off` throws without a provider and is read with one.
- [ ] **Step 3: Run them, see them fail:** `sbt.sh -- 'testOnly db.scalikejdbc.user.PasswordUse*'`; they don't compile yet.
- [ ] **Step 4: Implement.** "Active" is an access role (`User.ACCESS_ROLES`), as `UserContest.active` reads it. `Kinds` becomes `ContestKinds ++ SettingKinds ++ RoundKinds`: not in `ContestKinds`, because `latestOf` reads those to decide whether "Undo batch" is still possible, which a password switch must not prevent. In `application.conf`: `wlxjury.auth.passwords = on` and `${?WLXJURY_AUTH_PASSWORDS}`, with a comment.
- [ ] **Step 5: Run them, and `db.scalikejdbc.contest.*`, `db.scalikejdbc.platform.*`:** pass.
- [ ] **Step 6: Commit** "Passwords: whether an account may use one, per contest and installation".

### Task 2: Signing in

**Files:**
- Modify: `app/db/scalikejdbc/User.scala` (`login`, `usableHash`), `app/controllers/LoginController.scala` (`auth`, `loginPage`, `setupView`, `setup`), `app/controllers/OAuthChooserController.scala` (`choose`, `entry`, `passwordProof`), `app/views/index.scala.html`, `app/views/login.scala.html`, `conf/messages.*`
- Test: `test/controllers/account/signin/PasswordSwitchSignInSpec.scala` (create); the 15 specs that call `User.login` pass `PasswordUse.On`

**Interfaces:**
- Consumes: `PasswordUse` (task 1).
- Produces:
  ```scala
  def login(username: String, password: String, passwords: PasswordUse,
      deadline: Long = PasswordHasher.default.deadline()): Option[User]
  /** None also where the account may use no password. */
  def usableHash(user: User, passwords: PasswordUse)(implicit session: DBSession): Option[String]
  ```
  No default for `passwords`: a caller that forgets it must not compile.

- [ ] **Step 1: Write the failing tests.**

| Test | Asserts |
|---|---|
| the right password, the only contest off | 400; the page's text equals that of a wrong password for the same login, the typed login and the CSRF token aside |
| one contest on, one off | signed in |
| off, then on again | signed in with the old password |
| a session made before the switch went off | still opens a page |
| the installation off, any account, root too | 400, the same words |
| a legacy SHA-1 hash, the contest off | 400; the stored hash is not replaced |
| `GET /login`, a host with providers, installation on | the form and the buttons |
| the same, installation off | the buttons, no password field, no "or" line |
| installation off, a host that offers no provider | no form; `signin.passwords.off.no.provider` |
| the chooser, an account with a password, its only contest off | no password proof offered; a hand-made `proof=password` with the right password links nothing |
| `/setup` with no account, installation off | GET and POST answer 409 with `setup.passwords.off`; no account made |

- [ ] **Step 2: Run them, see them fail:** `sbt.sh -- 'testOnly controllers.account.signin.PasswordSwitchSignInSpec'`.
- [ ] **Step 3: Implement.** The question is asked in the read that loads the hash; a `None` hash is already checked in constant time. Texts:
  - `signin.password.link.hint`, as now, with "You can also sign in with Google or Wikimedia above." after it where the host offers a provider (new key `signin.other.ways`, on every refused sign-in alike);
  - `signin.passwords.off.no.provider` = "Passwords are switched off here, and this address offers no other way to sign in. Ask your contest admin for the right address.";
  - `setup.passwords.off` = "Switch passwords on (wlxjury.auth.passwords) to set up the first account."
- [ ] **Step 4: Run it, `controllers.account.signin.*`, `controllers.site.SetupSpec` and `services.oauth.*`:** pass.
- [ ] **Step 5: Commit** "Sign-in: a password that is switched off is refused as a wrong one".

### Task 3: Links, resets, Set password and invitations

**Files:**
- Modify: `app/services/ShareLinkService.scala` (`needRefusal`, `mayCreate`, `mayCreateFor`), `app/services/AccountTokenService.scala` (`acceptPasswordLink`, `setPasswordByAdmin`), `app/services/UserService.scala` (`addToContest`, `invite`, `sendPasswordLink`), `app/controllers/UserController.scala` (the users list's candidates, `setPasswordRefusal`, `updateAccount`'s notices and `invitable`, `reinvite`, the reset), `app/controllers/LoginController.scala` (`checkedLink`, `passwordLinkPage`, `acceptInvitationResult`), `app/services/oauth/IdentityLinker.scala` (`signInWithWikimedia`), `app/views/invitation.scala.html`, `users.scala.html`, `editUser.scala.html`, `shareLink.scala.html`, `conf/messages.*`
- Test: `test/controllers/account/members/passwords/PasswordSwitchLinksSpec.scala` (create)

**Interfaces:**
- Consumes: `PasswordUse.allowed`, `allowedAmong`, `usable`.
- Produces: `ShareLinkService.PasswordsOff` (`Refusal("share_link_passwords_off", forbidden = false)`), `AccountTokenService.PasswordsOff` (reason `passwords_off`); `mayCreate`, `mayCreateFor`, `acceptPasswordLink`, `setPasswordByAdmin` and `signInWithWikimedia` take `passwords: PasswordUse` as a required parameter.

- [ ] **Step 1: Write the failing tests.** "Off" is an account whose only contest is off, with a verified email and a password.

| Test | Asserts |
|---|---|
| Set password on an off account, by the contest's admin and by root | the field isn't shown; a hand-made POST shows `password.switched.off`; the hash is unchanged |
| the same, the switch going off after the form's check | `setPasswordByAdmin` refuses under the account's lock |
| root's reset and "Create a link to share" (a password link) | refused with the same text; no `account_token` row; no mail |
| an off account on the users page | has the invitation buttons; `reinvite` and a shared invitation work, for exactly the admins who may do it today for an unverified one |
| a verified account with a usable password, contest on | no invitation buttons, as today |
| the off account accepts that invitation with a Google account | signed in; the identity linked; the password cleared |
| the link's page, off | the buttons, no password form; the text names no password |
| the link's page, off, a host that offers no provider | `invitation.passwords.off.no.provider`; no form |
| **the password sent after the switch went off** | 409, the page with `invitation.password.switched.off` and the buttons; the link still `live`; no hash |
| a person invited into a contest that is on, in one that is off | sets a password with the link; then signs in with it |
| the same, the invitation's sender no longer an admin there | the same 409: the role would be dropped and the password sign nobody in; the hash, the memberships and the link as they were; a Google account still accepts it |
| Set password by root where only such an invitation allows a password | refused; nothing changed |
| a member with only a password and a wiki account, no email, the contest switched off | no invitation, mailed or shared; once an admin adds an address, the mailed one is accepted with Google |
| a new invitee of a contest that is off | the mail says "sign in with Google or Wikimedia", nothing of a password or a login |
| an existing off account added directly to another contest that is off, no identity | an invitation is offered or mailed, as for an account without a password |
| the same, into a contest that is on | the greeting says `password.existing` |
| a retired legacy hash, contest on | a link replaces it, as today; contest off: only a provider accepts the link |

- [ ] **Step 2: Run them, see them fail:** `sbt.sh -- 'testOnly controllers.account.members.passwords.PasswordSwitchLinksSpec'`.
- [ ] **Step 3: Implement.**
  - Where a rule asks "does this person need an invitation or a link to get in", `hasUsablePassword` becomes `passwords.usable(account)`. Where it asks "whose account is this", nothing changes (Global Constraints).
  - `addToContest` asks after the membership is written, in the same transaction, so the new contest counts.
  - `needRefusal` answers `PasswordsOff` for `PasswordReset` only, never for `Invitation`.
  - `acceptPasswordLink` asks after both rows are locked and before `markUsed`; the link itself, while live, counts as the invitation it is. It asks again after the proof's effects, in the same transaction: an invitation whose sender may no longer give the role allows no password once it is used. If the answer is then no, everything is rolled back and it answers `PasswordsOff`. `setPasswordByAdmin` does the same, since it uses or revokes the account's pending invitations.
  - `passwordLinksListed` and revoking stay.
  - Texts: `password.switched.off` = "This account can't use a password: passwords are switched off for it. Send an invitation from a contest's users page instead: it is accepted with Google or Wikimedia."; on the link's page `invitation.password.switched.off` = "Passwords are switched off here. Sign in with one of the buttons."; `invitation.passwords.off.no.provider` = "Passwords are switched off here, and this address offers no other way to sign in. Ask your contest admin."
  - The invitation mails and the share-link pages (`invitation.body`, `.body.tool`, `invitation.link`, `invitation.sent.role.given`, `share.link.title`, `.invitation.help`, `.warning`) get three wordings, chosen by one function `UserService.linkWording(account, passwords, providers)`: password only (today's), password or provider, provider only. Name only the providers the host offers. Two of P1's leftovers go with it: `invitation.provider.replaces.password` names only the button's providers, and `root.needs.verified.email` says "Add an email address first, then send an invitation." for an account without one.
- [ ] **Step 4: Run it, `controllers.account.*`, `services.AcceptLinkByProviderSpec`, `services.oauth.*`:** pass.
- [ ] **Step 5: Commit** "Links and invitations follow the password switches".

### Task 4: The own profile without a password

**Files:**
- Create: `app/controllers/ProviderProof.scala`
- Modify: `app/controllers/OAuthController.scala` (a fourth mode, `confirm`; `signedInWith`; `unlink`), `app/controllers/UserController.scala` (`saveReads`, `updateUser`, `ownProfile`), `app/controllers/LinkedAccountsCard.scala`, `app/views/linkedAccounts.scala.html`, `app/views/editUser.scala.html`, `conf/routes`, `conf/messages.*`
- Test: `test/controllers/account/own/ProviderProofSpec.scala`, `test/controllers/account/own/UnlinkLastSpec.scala` (create)

**Interfaces:**
- Consumes: `User.usableHash(user, passwords)`, `PasswordUse.allowed`, `usable`.
- Produces:
  ```scala
  /** A sign-in at a provider, a short time ago, by an identity of the session's own account. */
  object ProviderProof {
    val SessionKey = "provider_proof"        // "<epoch seconds>:<auth_version>"
    val ValidSeconds = 600L
    def stamp(authVersion: Int): (String, String)
    def valid(session: Session, user: User, now: Long = SessionLifetime.nowSeconds()): Boolean
  }
  ```
  `GET /oauth/:provider/confirm?n=…` → `OAuthController.confirm(provider: String, n: Option[String] ?= None)`, for anyone signed in, with `link`'s nonce and `Sec-Fetch-Site` check.

One rule for a new password or email of one's own: with a usable password that may be used, the current password (as today); otherwise a valid `ProviderProof`.

- [ ] **Step 1: Write the failing tests.**

| Test | Asserts |
|---|---|
| a holder without a password, passwords allowed, a fresh proof | a first password is set; the session goes on with the new version; the proof no longer counts |
| the same, no proof, one older than 600 s, or one of an earlier `auth_version` | refused with `profile.confirm.needed`; nothing written |
| an off account, a fresh proof | an email change is mailed; a new password is refused with `password.own.switched.off` |
| an account with a usable password, a fresh proof, no current password | refused, as today |
| confirming with an identity of the account | back on the profile, stamped; no new session, `issued_at` unchanged |
| **confirming with another account's identity, or an unknown one** | `oauth.confirm.other`; no stamp; nobody signed in; nothing linked |
| the session ended, or another account signed in, while at the provider | no stamp |
| `confirm` without the nonce, or from another site | nothing leaves for the provider |
| an ordinary Google or Wikimedia sign-in | stamps the new session; a password's doesn't |
| linking an account from the profile | doesn't stamp |
| unlinking one of two linked accounts, no usable password | done, no warning |
| unlinking the last one, no password or a switched-off one | the card shows `oauth.unlink.last` at its button; the POST from it does it |
| **the POST without `last=true` when it is the last** (another tab) | refused with the warning; still linked; `auth_version` unchanged |
| a linked account of a provider this host doesn't offer | doesn't count as another way in |
| unlinking the last one with a usable, allowed password | no warning |
| the profile of an off account | no password fields; the text and the confirm buttons |

- [ ] **Step 2: Run them, see them fail:** `sbt.sh -- 'testOnly controllers.account.own.ProviderProofSpec controllers.account.own.UnlinkLastSpec'`.
- [ ] **Step 3: Implement.** `confirm`'s callback reads the identity with `UserIdentityJdbc.find` and changes nothing in the database. The version in the stamp ends the proof with every credential change, an unlinking included. "The last way in" is decided in `unlink`'s transaction, the account's row locked. `ProviderProof.SessionKey` joins `SessionLifetime.SignInKeys`, so signing out and expiry remove it. The save's own transactions keep `User.lockUnchanged`. Texts:
  - `profile.confirm.explain` = "To change your email address or set a password, first confirm that it is you:" with "Confirm with Google" / "Confirm with Wikimedia" (`oauth.confirm.google`, `oauth.confirm.wikimedia`);
  - `profile.confirmed` = "Confirmed. You can change your email address or password for the next 10 minutes.";
  - `profile.confirm.needed` = "Confirm that it is you first, with Google or Wikimedia.";
  - `oauth.confirm.other` = "That account isn't linked to your profile. Nothing was changed.";
  - `password.own.switched.off` = "Your account can't use a password: passwords are switched off for it.";
  - `oauth.unlink.last` = "This is your only way to sign in. If you unlink it, you will need a new invitation from your contest admin."
- [ ] **Step 4: Run them, `controllers.account.*`, `security.*`:** pass (`RouteAuthSpec` gets the new route).
- [ ] **Step 5: Commit** "Own profile: confirm with Google or Wikimedia where no password can be used".

### Task 5: A contest's switch

**Files:**
- Create: `app/services/SignInWays.scala`, `app/controllers/SignInSwitchController.scala`, `app/views/contestSignIn.scala.html`
- Modify: `conf/routes`, `app/views/users.scala.html` (a link to the page beside its other links), `conf/messages.*` (`series.change.passwords` for the change log)
- Test: `test/services/SignInWaysSpec.scala`, `test/controllers/contest/ContestSignInSwitchSpec.scala` (create)

**Interfaces:**
- Consumes: `PasswordUse`, `ContestJuryJdbc.passwordsOn` / `setPasswordsOn`, `ContestChangeJdbc.Passwords`, `OAuthSettings.providersFor(host)`.
- Produces:
  ```scala
  object SignInWays {
    /** `hasPassword`: has a password that would sign in if the switches allowed it; else has no way in yet. */
    final case class LeftOut(user: User, hasPassword: Boolean)
    /** The contest's active members with no way to sign in if its passwords are off. */
    def leftOut(contestId: Long, providers: Seq[String], passwords: PasswordUse)(implicit s: DBSession): Seq[LeftOut]
    /** Per contest, how many `leftOut` lists; in the same queries for all. */
    def leftOutCounts(contestIds: Seq[Long], providers: Seq[String], passwords: PasswordUse)(
        implicit s: DBSession): Map[Long, Int]
    /** Accounts with no way to sign in if the installation's passwords are off. */
    def leftOutOfInstallation(providers: Seq[String])(implicit s: DBSession): Int
  }
  ```
  `GET` and `POST /admin/contests/:id/sign-in` → `SignInSwitchController.contest(id)` and `.saveContest(id)`; the form's field `passwords`, `on` or `off`. Both with `contestPermission(User.ADMIN_ROLES, Some(id), derived = true)`, as the contest's other settings.

- [ ] **Step 1: Write the failing tests.**

`SignInWaysSpec`, a member of the contest: only a password → left out, `hasPassword`, whatever the contest's own switch says now; a linked Google account and Google offered → not; the same with only Wikimedia offered → left out; a password and another contest that is on → not; another contest that is off → left out; an unlinked identity → left out; no password, never signed in → left out, not `hasPassword`, but **not left out where Wikimedia is offered and the account's first sign-in is linked by its wiki account's name** (nobody has held it, and no other account has the name); a retired legacy hash → left out, not `hasPassword`, also where Wikimedia is offered (somebody has held the account, so its name alone lets nobody in); role `no`, root, a deleted account → never. `leftOutCounts` equals `leftOut`'s sizes. `leftOutOfInstallation`: another contest that is on makes no difference; accounts that are neither root, nor an active member anywhere, nor a series admin with a live grant (who signs in without a membership) aren't counted.

`ContestSignInSwitchSpec`:

| Test | Asserts |
|---|---|
| the page for the contest's admin and for root | the state, the number, each name with a link to the edit page, the two kinds told apart |
| **the admin's own row on the list** | marked `contest.sign.in.you`; after switching off, the next request is still signed in and can switch on |
| switching off, then on | the column; one `contest_change` row each, `{"from": true, "to": false}` and back, with the actor; the notice |
| sending the state it already has | no change-log row |
| off, on a host that offers no provider | 409 with `contest.sign.in.no.provider`; the column unchanged; the page has no button to do it |
| on, on such a host | allowed |
| an unknown value of `passwords`, or none | 400; unchanged |
| while the installation's switch is off | the page says so; the contest's switch can still be changed |
| **who may not:** another contest's admin, an organizer, a juror, an inactive admin; signed out | 403, or the sign-in page, for GET and POST; unchanged; the POST doesn't switch the session's contest |
| a contest that doesn't exist | 404 for root |
| the CSRF token missing (`CsrfTestApp`) | refused |
| "Undo batch" of a series assignment made before the switch | still possible |
| the change log on the contest's page for root | shows the entry |

- [ ] **Step 2: Run them, see them fail:** `sbt.sh -- 'testOnly services.SignInWaysSpec controllers.contest.ContestSignInSwitchSpec'`.
- [ ] **Step 3: Implement.** The column and the change-log row are written in one transaction, the contest's row locked for the "from" value. One log line on `security.account`: `contest_passwords contestId=… by=… on=…`. The page is `Cache-Control: no-store`. Texts:
  - title `contest.sign.in.title` = "Passwords in this contest";
  - `contest.sign.in.explain` = "Switched off, the members sign in with Google or Wikimedia only. Nobody is signed out, no password is deleted, and you can switch it on again. A member of another contest with passwords on can still use their password here too.";
  - `contest.sign.in.left.out` = "Active members with no way to sign in without a password: {0}" and `.none` = "Nobody would be left without a way to sign in.";
  - `contest.sign.in.only.password` = "has only a password", `.never` = "has no sign-in yet", `.you` = "you";
  - `contest.sign.in.left.out.help` = "Ask them to link Google or Wikimedia on their profile first. Someone who can't, because their email address isn't confirmed or passwords are off for them already, needs an invitation, which they accept with Google or Wikimedia. Someone without an email address needs one for the invitation: add it on their edit page first. If you can't send it, ask root.";
  - `contest.sign.in.left.out.may` = "Someone whose confirmed email address belongs to a Google or Wikimedia account may still be able to sign in with it; this list can't tell.";
  - buttons `contest.sign.in.switch.off` = "Switch passwords off", `.switch.on` = "Switch passwords on";
  - `contest.sign.in.no.provider` = "Passwords can't be switched off: this address offers no other way to sign in."
- [ ] **Step 4: Run them, `security.*`, `controllers.contest.*`, `services.series.*`:** pass.
- [ ] **Step 5: Commit** "A contest's passwords can be switched off and on".

### Task 6: The installation's count, and the documents

**Files:**
- Create: `app/modules/PasswordUseStartupReport.scala`, `app/views/installationSignIn.scala.html`
- Modify: `app/controllers/SignInSwitchController.scala`, `app/modules/AppModule.scala`, `conf/routes`, the root's menu in `app/views/navbar.scala.html`, `conf/messages.*`
- Docs: `docs/security/secure-coding.md` §3, §14 and §15, `docs/security/register.md`, `docs/oauth.md`, `docs/deployment.md` (the setting; what to do when a provider is down), `docs/user/signing-in.md`, `docs/plans/2026-12-30-modularization.md` §7, `changes/unreleased/password-switches.md`
- Test: `test/modules/PasswordUseStartupReportSpec.scala`, `test/controllers/contest/InstallationSignInSpec.scala` (create)

**Interfaces:**
- Consumes: `SignInWays.leftOutOfInstallation`, `leftOutCounts`.
- Produces: `GET /admin/sign-in` → `SignInSwitchController.installation()`, root only; read-only.

- [ ] **Step 1: Write the failing tests.**

| Test | Asserts |
|---|---|
| root's page | the installation's state, the setting's name, the number of accounts, and each contest with its state, its number and a link to its page |
| an admin, an organizer, a juror, signed out | 403, or the sign-in page |
| the start, installation on | one INFO line `password_use installation=on contestsOff=<n> accountsWithoutSignIn=<n>`; no name, no email |
| the start, installation off | the same line, at WARN if the number isn't 0 |
| **contests off and no provider configured** | WARN `password_use_no_provider contestsOff=<n>`; the application starts; root's password signs in |
| the database unavailable to the report | the application starts; one WARN with the exception's class only |

- [ ] **Step 2: Run them, see them fail:** `sbt.sh -- 'testOnly modules.PasswordUseStartupReportSpec controllers.contest.InstallationSignInSpec'`.
- [ ] **Step 3: Implement.** The report runs once, in the background, as `CommonsLoginStartupCheck` does; the start never waits for it. It counts with the providers configured on any host; the page with those of its own host.
- [ ] **Step 4: Write the documents.** Secure-coding §3: every password check and offer takes `PasswordUse`, and the difference between "can this person get in" and "whose account is this". §15: `ProviderProof`. The register: decision 7 above. The changelog line: "Passwords can be switched off for a contest or the whole installation".
- [ ] **Step 5: Run the full suite,** `sbt.sh --run-gb 7 --timeout 2400 -- fmtCheck test`, then `python3 scripts/docs-links.py` and `python3 scripts/check-private-strings.py --range origin/master..HEAD`: all pass.
- [ ] **Step 6: Commit** "The installation's password switch: root's page, the start's report, the documents".
- [ ] **Step 7: The security review,** by a fresh reviewer with [review-checklist.md](../security/review-checklist.md), before the PR is offered for merging. It looks first for a password use that doesn't ask the question, a way to tell a refused password from a wrong one, and a trust rule changed by accident. Then merge the newest `master` into the branch and wait for its CI.

## Afterwards

Switching anything off is a separate decision, made from the counts. The version with #683 and this one must be deployed, and Google or Wikimedia sign-in configured and tried in a real browser, before the first contest is switched off.
