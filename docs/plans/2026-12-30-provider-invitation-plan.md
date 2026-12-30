# Accepting a link with Google or Wikimedia (modularization P1) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A person with an invitation or password link can accept it by signing in with any Google or Wikimedia account, without setting a password.

**Architecture:** The link's page stores the link's hash and a nonce in the session and shows the providers' buttons beside the password form. A new start action opens the existing provider flow in a third mode, `accept`. The callback accepts the link and links the identity in one transaction, in a new method beside `acceptByProvider`.

**Tech Stack:** Play 3, ScalikeJDBC, Twirl, specs2, MariaDB in Testcontainers.

**Spec:** [2026-12-30-modularization.md](2026-12-30-modularization.md) §5, "What must be there first" and "The trust rule stays as it is"; §9, decision 2.

## Global Constraints

- Branch `feature/provider-invitation` from `origin/master`, a worktree of its own.
- The link's value is never in the flow, a log line, a flash or a URL we make; its hash only in the signed session.
- A mailed link proves the invited address whatever address the provider has; a shared link proves none: `emailProven = !link.shared`.
- An acceptance with a provider clears the account's password.
- An identity that belongs, or ever belonged, to another account is refused, and the link stays unused.
- `User.mayTakeAccessRole` doesn't change.
- Setting a password with a link works as before, everywhere.
- The lock order is the account's row, then the link's (secure-coding §14). Log lines hold ids and our own codes only, written after the commit.
- New message keys are in all four `conf/messages.*`.
- sbt as in [the M0 plan](2026-12-30-source-roots-plan.md)'s Global Constraints. Imports, not full names; `sbt fmt`; `git commit -F <file> -- <paths>`.
- Before task 3's template, consult the Modern Web Guidance skill (CLAUDE.md, "Front-end work").

## Review Focus

1. **Another site sends a signed-out visitor straight to the start address,** to bind their Google account to the attacker's invitation: refused, nothing leaves for the provider. Task 2.
2. **The link is used, revoked or expires while the person is at the provider:** a message that the link is no longer valid; no identity linked. Tasks 1 and 2.
3. **Two tabs with two links open:** the last page opened wins; the older page's button is refused with a message, and never accepts the other link. Task 2.
4. **The person cancels at the provider:** the link is unused and works again. Task 2.
5. **Somebody else is signed in in this browser:** the acceptance signs in the link's account, and the other account gets no identity. Task 2.

---

### Task 1: The acceptance in one transaction

**Files:**
- Modify: `app/services/AccountTokenService.scala` (beside `acceptByProvider`; `applyProof`'s `NoPassword` branch)
- Test: `test/services/AcceptLinkByProviderSpec.scala` (create, on `ScopedDbSpec`, with `IdentityLinkerSpec`'s fixtures as the model)

**Interfaces:**
- Produces:
  ```scala
  /** `tokenHash` is [[hash]] of the link's value. Left(Left(_)): the link is refused; Left(Right(_)): `link` refused.
    * Either way nothing is changed. */
  def acceptLinkByProvider[A](tokenHash: String, wikimediaSignIn: Boolean)(
      link: (User, DBSession) => Either[A, Unit]): Either[Either[Refusal, A], (AccountToken, User)]
  ```
- In `IdentityLinker` (modify `app/services/oauth/IdentityLinker.scala`):
  ```scala
  /** Links the identity of an accepted link: one this account had before too; another account's, unlinked ones
    * included, is LinkedToOther. */
  def linkAccepted(userId: Long, profile: ExternalProfile)(implicit session: DBSession): Either[LinkError, Unit]
  ```

- [ ] **Step 1: Write the failing tests.** `accept(token, profile)` below is a helper of the spec: `acceptLinkByProvider(AccountTokenService.hash(token), wikimediaSignIn = true)((u, s) => IdentityLinker.linkAccepted(u.getId, profile)(s))`.

| Test | Asserts |
|---|---|
| a mailed invitation, a Google account with another address | `Right`; `emailVerified` true; `password` None; the identity is the account's; the invitation's role in the contest is given |
| a shared invitation, another address | `Right`; `emailVerified` false; `wikiAccountVerified` false; the role is given; `mayTakeAccessRole` true |
| a password link of an account with a password | `password` None; `User.login(email, oldPassword)` is None; `authVersion` one higher; its API tokens revoked |
| the account's own identity, linked before | `Right`; linked again |
| another account's linked identity | `Left(Right(LinkedToOther))`; the link still `live`; the account's row unchanged |
| another account's unlinked identity | the same; the tombstone still names the other account (`findAny(...).map(_._1.userId)`) |
| a used, a revoked, an expired link | `Left(Left(NotLive))`; no identity |
| an email-change link's hash | `Left(Left(WrongPurpose))` |
| an unknown hash | `Left(Left(Unknown))` |
| an account an account join holds | `Left(Left(InJoin))` |
| a shared link whose creator is no longer an admin | `Left(Left(CreatorNotAllowed))` |
| a shared link, no email on the account, `wikimediaSignIn = true` | `Left(Left(SignsInWithWikimedia))` |
| the same link accepted a second time with another identity | the second is `Left(Left(NotLive))`; one identity on the account |

- [ ] **Step 2: Run them.** sbt: `testOnly services.AcceptLinkByProviderSpec`. Expected: a compile error, `acceptLinkByProvider` is not a member.
- [ ] **Step 3: Implement `linkAccepted`.** It reads `UserIdentityJdbc.findAny`; a row of another user is `LinkedToOther`; else `link(userId, profile, relink = true)`. This check is needed: `relink` moves any tombstone to the user given.
- [ ] **Step 4: Change `applyProof`'s `NoPassword` branch** to follow `emailProven`. True: `password = NULL`, `email_verified_at = NOW(3)`, `email_set_by_admin_at = NULL`, the version bumped. False: `password = NULL`, `email_verified_at = NULL`, `wiki_account_verified_at = NULL`, the version bumped. `acceptByProvider` passes `emailProven = true` and accepts only accounts without a password, so nothing changes there.
- [ ] **Step 5: Implement `acceptLinkByProvider`** on the model of `acceptByProvider`: `WriteTx.write`, the account's row locked by `findByHash(tokenHash)`, then `lockByHash`, the purpose in `SetsPassword`, `checked(t, wikimediaSignIn)`, `proveEmail(..., NoPassword(session), emailProven = !link.shared)`, then `link`. A refusal of any of them throws the abort, so the proof is undone.
- [ ] **Step 6: Run** `testOnly services.AcceptLinkByProviderSpec services.oauth.IdentityLinkerSpec controllers.account.own.AccountInvitationSpec controllers.account.members.passwords.ShareLinkSpec`. Expected: all pass, the last three unchanged.
- [ ] **Step 7: Commit.**

### Task 2: The flow's third mode

**Files:**
- Modify: `app/controllers/OAuthController.scala`, `conf/routes`, `conf/messages.{en,uk,fr,ru}`
- Modify: `test/security/access/RouteAuthSpec.scala` (the public list), `test/security/access/SeriesReachGuardSpec.scala` (one more log line)
- Test: `test/controllers/account/signin/OAuthAcceptSpec.scala` (create; the fake providers, `signIn` helpers and settings come out of `OAuthControllerSpec` into `test/controllers/account/signin/FakeOAuth.scala`, which both use)

**Interfaces:**
- Consumes: `acceptLinkByProvider`, `linkAccepted` (task 1).
- Produces:
  ```scala
  // conf/routes, beside /oauth/:provider/link:
  // GET /oauth/:provider/accept   @controllers.OAuthController.accept(provider: String, n: Option[String] ?= None)
  def accept(provider: String, n: Option[String] = None): Action[AnyContent]
  // object OAuthController
  val AcceptMode = "accept"
  val AcceptedLink = "oauth.accepted"            // a flow key (in FlowKeys): the link's hash
  val OfferedLink = "oauth.accept.link"          // set by the link's page: the link's hash
  val AcceptNonceKey = "oauth.accept.nonce"      // set by the link's page
  def offer(token: String, nonce: String): Seq[(String, String)]   // the two session entries of the page
  ```
- New messages: `oauth.accept.link.invalid` = "This link is not valid any more. Ask your contest admin for a new one, or sign in." and `oauth.accept.page.old` = "Another link was opened in this browser since. Open your link again." Both are added to `MessageKeys`.

- [ ] **Step 1: Write the failing tests** (`call` as in `OAuthControllerSpec`; the session of the page is `Session(OAuthController.offer(token, "n1").toMap)`):

| Test | Asserts |
|---|---|
| start with the page's nonce | 303 to the provider; the session has `Mode` = `accept` and `AcceptedLink` = `AccountTokenService.hash(token)`; no session value and no part of the address holds `token` |
| start with no nonce, a wrong one, and `Sec-Fetch-Site: cross-site` | 303 to the sign-in page, flash `oauth.accept.page.old`; the provider's address never |
| start after a second link's page was opened, with the first page's nonce | the same; no flow keys in the session |
| start with a provider this host doesn't offer | 404 |
| callback, a mailed invitation into a contest | signed in as the account (`actsAs`), `CurrentContestId` = the contest's id; no flow or page keys left; `Referrer-Policy: no-referrer` |
| callback after the link was revoked meanwhile | the sign-in page, flash `oauth.accept.link.invalid`; signed in as nobody; no identity |
| callback with another account's identity | flash `oauth.linked.other`; the link still live |
| callback with `error=access_denied` | flash `oauth.cancelled`; the link still live |
| a callback with a session user other than the link's account | signed in as the link's account; the other has no identity |
| a Wikimedia sign-in whose username is the account's wiki account | `wikiAccountVerified` true |
| a Wikimedia sign-in with another username | the account's wiki account unchanged and not verified |
| root's mailed password link | signed in; a WARN line `oauth_link_accepted provider=google accountId=<id> root=true` |
| the log lines of an acceptance | neither the token, its hash nor an address |

- [ ] **Step 2: Run them.** sbt: `testOnly controllers.account.signin.OAuthAcceptSpec`. Expected: a compile error, `accept` is not a member.
- [ ] **Step 3: Move the fakes to `FakeOAuth.scala`** and run `OAuthControllerSpec`. Expected: passes unchanged.
- [ ] **Step 4: Implement `accept`.** The rule on where it comes from is `fromOwnProfile`'s, with the session key as a parameter. It runs on `blocking`, as `login` does. The flow's data are `Mode -> AcceptMode` and `AcceptedLink ->` the session's `OfferedLink`.
- [ ] **Step 5: Add the mode to `finish` and `failure`** (its log line's `mode=accept`). The acceptance: `acceptLinkByProvider`, then `IdentityLinker.verifyWikiAccount(user, profile)`, then `signedIn(account, implicit s => ShareLinkService.loginName(account).getOrElse(account.emailLo), Some(routes.LoginController.index.url), keep = true, accepted.contestId)`, as `acceptInvitationResult` does. `Left(Left(_))` is `oauth.accept.link.invalid` whatever the reason; `Left(Right(e))` is `e.messageKey`.
- [ ] **Step 6: Add the route, the messages, and the guards' entries.** `RouteAuthSpec.Public`: "leaves for the provider with the session's own link (nonce, `Sec-Fetch-Site`); the link is checked at the callback".
- [ ] **Step 7: Run** `testOnly controllers.account.signin.* security.access.RouteAuthSpec security.access.SeriesReachGuardSpec security.output.LogHygieneSpec views.texts.MessagesCompletenessSpec`. Expected: all pass.
- [ ] **Step 8: Commit.**

### Task 3: The link's page

**Files:**
- Modify: `app/controllers/LoginController.scala` (`invitation`, `acceptInvitationResult`), `app/views/invitation.scala.html`, `conf/messages.{en,uk,fr,ru}`
- Test: `test/controllers/account/own/LinkPageProvidersSpec.scala` (create), and a browser spec beside the ones for signing in, `browser-test/tests/invitation-providers.spec.js`, if the fixture server offers a provider; else the PR says that it doesn't

**Interfaces:**
- Consumes: `OAuthController.offer`, `routes.OAuthController.accept` (task 2); `OAuthSettings.providersFor(host)`; `ApiTokensCard.newNonce()`.
- Produces: `invitation.scala.html` gets a parameter `providers: Seq[(String, String)]` (the provider and its start's address), empty by default.
- New messages: `invitation.or.password` = "or set a password"; `invitation.provider.replaces.password` = "Signing in with Google or Wikimedia here removes this account's password and signs out its other sessions."

- [ ] **Step 1: Write the failing tests:**

| Test | Asserts |
|---|---|
| the page where both providers are offered | two links to `/oauth/google/accept?n=…` and `/oauth/wikimedia/accept?n=…`; the session has the link's hash and the same nonce; no provider link holds the token; the password form is there |
| the page on a host without providers | no such link, no "or set a password", the session unchanged |
| an account that has a password | the text `invitation.provider.replaces.password` |
| a refused link | the "invalid link" page, no provider, the session unchanged |
| the page again after two different passwords (400) | both links, with a nonce the session has |
| the page, then the start it links to, then the callback | signed in as the account, with no password |

- [ ] **Step 2: Run them.** sbt: `testOnly controllers.account.own.LinkPageProvidersSpec`. Expected: FAIL, no provider links.
- [ ] **Step 3: Implement.** The buttons are the sign-in page's (`btn btn-lg btn-outline-secondary`, texts `oauth.signin.<provider>`), links, above the form. The "busy" pages show the form only.
- [ ] **Step 4: Run** the new spec, `AccountInvitationSpec`, `ShareLinkSpec`, `views.texts.MessagesCompletenessSpec` and the view specs that render the page. Expected: all pass. Then the affected browser specs in Chromium and Firefox.
- [ ] **Step 5: Commit.**

### Task 4: The documents, and the review

**Files:**
- Modify: `docs/security/secure-coding.md` §14 (Links; Passwords; Residual risks), `docs/security/register.md`, `docs/oauth.md` ("How an account is found", "Security notes"), `docs/user/invitations.md`, `docs/user/signing-in.md`, `docs/plans/2026-12-30-modularization.md` (P1's state)
- Create: `changes/unreleased/feature-provider-invitation.md`

- [ ] **Step 1: secure-coding §14 and the register.** The rule: what each kind of link proves, the password cleared, another account's identity refused, unlinked ones included. The residual risk, accepted by the maintainer on 2026-12-30: an account claimed by a shared link and a provider has no password and an unproven address, and another contest's admin who adds a person by that address gives the role to whoever used the shared link.
- [ ] **Step 2: The user pages** say that an invitation can be accepted with Google or Wikimedia, with any address, and that a password set before then stops working.
- [ ] **Step 3: The changelog fragment:** `section: Features`, then `- Invitation: accept it with any Google or Wikimedia account, without a password (#<PR>).`
- [ ] **Step 4: Run** `python3 scripts/docs-links.py`, `python3 scripts/changelog-fragments.py check`, then sbt `testOnly security.* views.texts.HelpLinksSpec`. Expected: all pass.
- [ ] **Step 5: Commit, push, open the PR** (ready for review), then a security review of the whole branch against `docs/security/review-checklist.md` by a reviewer who didn't build it.
