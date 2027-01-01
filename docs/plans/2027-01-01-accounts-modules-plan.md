# The account modules, and mail that can be switched off (modularization M6) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**State:** done (#710, #711, #712); approved by the maintainer (2027-01-01) with all six decisions as recommended.

**Goal:** An installation runs without passwords, without mail and without Google, by configuration alone, and says so truthfully. What does each of them is in a module that the rest of the application doesn't see: `accounts-password` and `accounts-email`.

**Architecture:** `services` holds the interfaces (`Passwords`, `SendMail`, `OAuthProvider`) and what stands in for a missing one. `accounts-password → services` and `accounts-email → services` implement them. The root alone depends on both and binds them, by the installation's switches. One application and one ZIP, as before.

**Tech Stack:** sbt 1, Scala 2.13, Play 3, Guice, bcrypt (`at.favre.lib`), play-mailer, Nimbus, specs2.

**Spec:** [2026-12-30-modularization.md](2026-12-30-modularization.md) §4, §5 and §7, step M6, the last of track M. The model is [M5's plan](2026-12-31-web-module-plan.md).

## What a trial showed (2027-01-01)

In a throwaway worktree at `ef3ef692` both modules were made, with the interfaces:

- **It is a small cut.** Three files move (`PasswordHasher`, `GoogleProvider`, `GoogleIdTokens`) and the SMTP half of `SendMail`. One interface is new, `Passwords`. Three controllers and `PasswordSignIn` used the hasher as a global value (`PasswordHasher.default`) and get it injected.
- **`services`, `web-auth`, `web`, `api` and `graphql` compile without bcrypt and play-mailer.**
- **The affected specs:** 3,062 of 3,072 passed, 4 were skipped, 6 failed. Five of the 6 are lists and checks that have to learn of the modules (`AppClassesSpec`, `BuildIdentitySpec`, `ServicesModuleSpec`, `CoreModuleSpec`, `ClassRefsSpec`); the sixth is the trial's own spec, which wasn't marked as serial.
- **The application starts with neither bound,** passwords off and Wikimedia configured. Its sign-in page has no password form, no Google button, and the Wikimedia one.

**Without mail the application doesn't tell the truth.** With a mailer that does nothing, adding a person with "send an invitation" answered **Sent**. There is no setting for "this installation sends no mail": `play.mailer.host` is `localhost` by default, so without a mail server each mail fails, and the pages go on offering it. This is the part of M6 that changes what people see, and a module alone wouldn't solve it.

Not tried: the full suite, the release, the browser specs, the pages with mail off.

## What it brings, and what it doesn't

- **An honest installation without mail,** which Toolforge needs and a small own server may like. Shared links already exist (`ShareLinkService`) and need no mail.
- The compiler keeps bcrypt, SMTP and Google out of everything else, and one place shows what an installation is put together from.
- **Passwords and Google gain no new switch:** both can be left out by configuration today (`wlxjury.auth.passwords = off`; no `oauth.google` client).
- **The release doesn't get smaller:** both modules are in it, two jars more. Nimbus stays in `services`, since Wikimedia sign-in uses it, and `jakarta.mail` in `core`, which parses pasted addresses with it.
- It is not yet the Toolforge mode (`wlxjury.auth.mode = wikimedia`, the design's §6, P4): people are still added by email too. That needs this, and is its own step.

## Decisions (made 2027-01-01, each as recommended)

1. **Three pull requests:** the interfaces, then the mail switch, then the two modules? *Recommended: yes.* The second changes behaviour and needs a careful review; the first and the third change none. Each is useful if the next never comes. The alternative is to stop after the second: everything an installation can do is there by then, and only the compiler's check is missing.
2. **A switch for the whole installation, `wlxjury.auth.mail = on | off`, default on?** *Recommended: yes,* beside `wlxjury.auth.passwords`, with an unknown value refused at start. Not by contest: whether a mail server is there is a fact of the installation. The alternative, to take it from `play.mailer.host`, can't tell "no mail" from the default.
3. **With mail off, what about what is mailed today?** *Recommended:* the table below. In short: nothing is offered that can't happen, a shared link takes the place of a mailed one, and the notices are left out.
4. **May mail be off while passwords are on?** *Recommended: yes.* A person added gets their link from the admin. What is lost is that a mailed link proves the address and a shared one doesn't, so an address then stays unverified unless a provider vouches for it. The application starts, and logs it once.
5. **The retirement of the legacy hashes stays where it is?** *Recommended: yes,* against the design's table (§4). Its SQL is in `core`, and its timer is the root's wiring, as it waits for the migrations. Only the hasher moves.

6. **Whom a contest admin can't give a link, without mail?** The rules of `ShareLinkService` are narrower than those for mail, because a shared link's holder takes the account: no link for somebody who is also in a contest the admin doesn't administer, nor for another admin's account in use. Mail reaches these people today. *Recommended: the rules stay.* One who joined at once signs in as they do in their other contest, and the row says that; if they can't, root shares the link. One whose role waits for an invitation gets it only by accepting one, also if they can sign in: there the row says that root has to share the link. The alternative, a wider rule while mail is off, would let an admin of one contest into an account of another.

**With mail off:**

| Mailed today | With mail off |
|---|---|
| an invitation ("Send an invitation email" when adding, importing, adding from another contest, editing) | the checkbox isn't shown and a posted one is ignored: exactly what an unticked box does today (no invitation for a new account or a member who joined, an unsent one where the role waits for it, and none made in addition), and the row offers the shared link, or says why this admin can't make one (decision 6) |
| sending an invitation again | not offered; the shared link is |
| a password link by root | a shared link, which root may make for any account that may use a password |
| confirming a new email of one's own | the own profile shows the address and says to ask an admin to change it |
| the link that proves an account on the sign-in chooser | not offered; the password or an admin remain |
| notices: added to a contest, address changed, accounts joined | none; where the change log says "sent" or "not sent", it says "not sent" |
| the contest's greeting | not sent; its settings say so |

## Global Constraints

- The first and the third PR change no address, text, permission, log line or status: a test's assertion that has to change is a finding. Changed constructors, imports and the lists named here are expected.
- The second changes only what the table says, and nothing at all with mail on.
- **Mail off never widens who gets in.** A shared link is made by those who may make one today, for the accounts it may be made for today, and it still proves no address. No text or log line holds a link.
- A refused password takes as long as before for every account, while passwords are on.
- Read [secure-coding.md](../security/secure-coding.md) §3, §13 and §14 first. Each PR has an independent review with the [security checklist](../security/review-checklist.md); the second also with the [UI checklist](../ui/review-checklist.md).
- New texts are message keys in all four `conf/messages.*`; uk, ru and fr need a native reader.
- Packages keep their names, files move with `git mv`, imports and not full names, `sbt fmt`, commits by `git commit -F <file> -- <paths>`, sbt only through `scripts/agent-check.py --lock`.

## Review Focus

1. Every place that mails is in the table: the callers of `SendMail.sendMail` and `UserService.mailLink`, and the views with `sendInvitation`, `tellOwner` or `proof = mail`.
2. A posted field of a hidden control (an old page, a script) does nothing, and answers what happened.
3. One hasher in the application: two would each give out their own turns (`bcrypt.maxConcurrent`).
4. With passwords off at the installation, the stand-in refuses every password; switched on again, the old one signs in.

---

## First PR: `cleanup/account-interfaces`

### Task 1: `Passwords`, injected

**Files:** create `services/app/services/Passwords.scala`; modify `PasswordHasher`, `PasswordSignIn`, `LoginController`, `OAuthChooserController`, `UserController`, `app/modules/AppModule.scala`, the specs that build those controllers

**Interface, produced:** `trait Passwords` with `deadline()`, `hash(password, deadline)`, `check(stored, password, deadline): Verdict`, `admit()` and `leave()`. Its object has what needs no bcrypt: `Verdict`, `Accepted`, `Rejected`, `Busy`, `normalize`, `MaxBytes`, `newPasswordError`, `newPassword`; and `Passwords.Off`: `check` answers `Rejected`, `hash` is an error, which no page reaches.

- [ ] **Step 1:** An example of `Passwords.Off`, and one that the application has one hasher: the instance bound is the one that `LoginController` and `UserController` take turns from. See them fail.
- [ ] **Step 2:** The trait and its object, out of `PasswordHasher`. The three controllers and `PasswordSignIn.login` take a `Passwords`; `AppModule` binds `PasswordHasher.default`, or `Passwords.Off` where the installation's passwords are off.
- [ ] **Step 3:** The specs: a helper in `testkit` for their sign-ins with a password (`PasswordSignIn.login` has 89 calls in them), so that the signature changes in one place; the controllers' constructions (40) get the hasher.
- [ ] **Step 4:** sbt: `testOnly controllers.account.* controllers.site.SetupSpec services.* security.*`. Commit "Passwords as an interface, injected".

### Task 2: The mailer and the providers

- [ ] **Step 1:** `SMTPOrWikiMail` and `SendMailSMTP` to a file of their own; `SendWikiMail`, which nothing uses, is deleted.
- [ ] **Step 2:** `OAuthProviders` is made by the root, from the providers that are configured; `services` no longer names `GoogleProvider` in it. A spec: without a Google client none is made, and no discovery document is fetched.
- [ ] **Step 3:** The full suite with `fmtCheck`; the review; the PR.

---

## Second PR: `feature/mail-switch`

### Task 3: The switch

- [ ] **Step 1:** Specs: `on`, `off`, missing (on), unknown (the start fails), a misspelt key under `wlxjury.auth` (fails, as today).
- [ ] **Step 2:** `MailUse(installation: Boolean)`, read and bound as `PasswordUse` is. (Built without it: the mailer bound says itself whether it is switched off, `SendMail.switchedOff`, so the setting and the mailer can't disagree; the services ask `UserService.mailOn`.) With `off`, `SendMail` is bound to one that is an error to call: a place that was forgotten is found by the tests, and never answers "sent".
- [ ] **Step 3:** One line at start, numbers only: mail off, and how many live invitations were mailed. Commit.

### Task 4: The table, row by row

**Files:** `UserService`, `AddFromContest`, `AccountJoinHandler`, `UserController`, `AddFromContestController`, `OAuthChooserController`, the views `users`, `editUser`, `importUsers`, `addFromContest`, `wikiConfirm`, `oauthChoose`, the own profile and the greeting's settings, `conf/messages.*`

- [ ] **Step 1:** For each row a spec with mail off: the page without the control, the POST with the old field, the result said, no call of the mailer. And the whole `controllers.account` suite unchanged with mail on.
- [ ] **Step 2:** The services take the decision, the pages only show it (`Mail.NotAsked` is today's answer for an unsent invitation). One commit per row or two.
- [ ] **Step 3:** The two persons of decision 6, in two contests, added by the admin of one: joined at once, and with a role waiting. No link is offered, the row says what each needs, root can make one. Negative cases for the shared link in the password link's place: another contest's admin, an organizer, a juror, signed out, a root account.
- [ ] **Step 4:** The guides (`docs/user/`, the invitations page), `docs/deployment.md` (the mail section, the setting), `production.conf`'s comment, `docs/security/register.md`, a changelog fragment.
- [ ] **Step 5:** The full suite; a browser spec of the users page with mail off; the review; the PR. (Built without the browser spec: CI runs one fixture server per engine, with mail on. The search script's template without the mail boxes has a unit test, `javascript-test/account-search.test.js`, `MailOffSpec` reads the pages, and the pages were checked once by hand in Chromium and Firefox with mail off.)

---

## Third PR: `feature/accounts-modules`

### Task 5: The two modules

**Files:** move `PasswordHasher` to `accounts-password/app/services/`; `GoogleProvider`, `GoogleIdTokens` and the SMTP mailer to `accounts-email/app/services/`; modify `build.sbt`, `project/BuildIdentity.scala`, `AppClasses`, the lists in `AppClassesSpec`, `BuildIdentitySpec`, `ServicesModuleSpec`, `CoreModuleSpec` and `ClassRefsSpec`; create `test/security/access/AccountModulesSpec.scala`

- [x] **Step 1:** The specs that go with them: `PasswordHasherSpec` and `AcceptLinkByProviderSpec` to `accounts-password/test/`, `GoogleProviderSpec`, `GoogleIdTokensSpec` and `ProvidersSpec` to `accounts-email/test/`. `testkit.TestPasswords` makes its hashes with the bcrypt library itself, a test library of every module.
- [x] **Step 2:** `git mv`, one commit that only moves; then the build, modelled on `services` (with `moduleTests`), on `services % "compile->compile;test->test"`. bcrypt and play-mailer leave `servicesLibraries`.
- [x] **Step 3:** `AccountModulesSpec`: bcrypt is named by `accounts-password` alone, play-mailer and Google's provider by `accounts-email` alone, and the two modules only by the root; neither names a page or a route.
- [x] **Step 4:** The application with neither: a spec with passwords and mail off and Wikimedia configured signs a person in with Wikimedia, adds one, and lets them in by a shared link. It fails if `bcrypt` or the mailer is used.
- [x] **Step 5:** Plants, as in M5: a violation of `RawSqlSpec`, `LogHygieneSpec` and `ErrorTextSpec` in each module is found.

### Task 6: The whole application

- [x] **Step 1:** The full suite with `fmtCheck`; coverage in CI within 0.1 points of `master`'s.
- [x] **Step 2:** The shared cache in a fresh worktree; `sbt dist` and its start with the switches on, and with all off; the same third-party jars.
- [x] **Step 3:** The documents: CLAUDE.md's layers, testing §1.8a–§1.8e, workflow §4.8, `docs/deployment.md` (build ID), the design's §4 and §7, the roadmap.
- [x] **Step 4:** The review; the PR.

**Result.** Built as planned, with these differences:

- The fixture accounts' hashes need bcrypt in the tests of `services`, and the modules above get it from there; it isn't a test library of each.
- The application's spec is `WithoutPasswordsAndMailSpec`. Asking for a hash, or for a mail, fails it. That the root's wiring alone names the two modules' classes is `AccountModulesSpec`'s.
- The SMTP mailer, which had no spec, has one (`SendMailSMTPSpec`).
- The plants of step 5 were each found in both modules. The release has the same 189 third-party jars, and two more of our own. Unpacked and started on an empty database, it showed the password form with the switches on, and Wikimedia alone with passwords and mail off.

## Risks

- **Somebody added whom nobody can reach:** the row of decision 6 is the answer, and the one to read again in review.
- **A mail forgotten in the table:** the mailer bound with mail off is an error to call, and the spec of Task 5 goes through the ways in.
- **Invitations mailed before the switch went off** still work: nothing is revoked.
- **Scala 3 (#608)** changes some of these files. The third PR's moves change nothing in them, so git carries the changes over.
- **Undo:** the switch back to `on` with a restart; each PR reverts by itself, the last one first. No migration in any of them.
