# Secure coding rules

The rules every change to this repository follows, one section per issue class that has
occurred here. Each section gives the rule, a correct example in this codebase, the guard that
enforces it and the known exceptions. Reviewers apply [review-checklist.md](review-checklist.md);
the status of each security item is in [register.md](register.md). This document replaces the
"Practices" and "Standards" of `incident-prevention-guidelines.md` (2026-04; deleted, at `98a8a79e`).

**Where things are.** The rules: this file, with the guard specs (`testOnly security.*`). The
review checklist, with the release gate: [review-checklist.md](review-checklist.md). The status of
every security item: [register.md](register.md). Past reviews and their evidence:
[docs/history/](../history/README.md) (the 2026-11-02 re-review; the earlier reviews are in git,
listed there). Authentication, authorization, CSRF and error handling in the app: `CLAUDE.md`,
"Authentication and authorization"; host names and secure cookies in production:
[deployment.md](../deployment.md).

**Guards** are specs in `test/security/` (`testOnly security.*`; most scan the sources and need
no database, `SignedOutSpec` starts the test app) and the named specs elsewhere. "Planned: G<n>"
names a guard not built yet; [§21](#21-guards) lists every guard, built and planned.

**Allowlists.** A guard's allowlist is a small map in the spec: one entry per file (or, for
`RouteAuthSpec`, per action), each with a one-line reason. Adding an entry is a review item.
When a guard fails, including after a merge, review the hit: fix the code, or allowlist that
one file (or action) with its reason. Never widen a pattern, drop a check or allowlist a
directory to make a guard pass.

## Threat model

Assets: signed-in sessions (juror, organizer, admin, root); credentials and password hashes;
contest, round and membership state; votes, comments and ratings; the Commons fetch and proxy
paths; deployment secrets and the production database. Incident classes: account takeover,
privilege escalation, CSRF, SQL injection, secret leakage, SSRF, error disclosure, host-header
abuse.

## Contents

1. [SQL](#1-sql)
2. [Secrets in configuration](#2-secrets-in-configuration)
3. [Password storage](#3-password-storage)
4. [Secrets in scripts](#4-secrets-in-scripts)
5. [CSP and inline JavaScript](#5-csp-and-inline-javascript)
6. [Cookies and security headers](#6-cookies-and-security-headers)
7. [Host header and absolute URLs](#7-host-header-and-absolute-urls)
8. [Raw HTML and DOM sinks](#8-raw-html-and-dom-sinks)
9. [Authorization and contest scoping](#9-authorization-and-contest-scoping)
10. [Roles and privileges](#10-roles-and-privileges)
11. [CSRF and mutating GETs](#11-csrf-and-mutating-gets)
12. [Errors shown to users](#12-errors-shown-to-users)
13. [Personal data in logs](#13-personal-data-in-logs)
14. [Accounts: linking and verification](#14-accounts-linking-and-verification)
15. [Sessions](#15-sessions)
16. [Exports](#16-exports)
17. [Outbound requests](#17-outbound-requests)
18. [Limits](#18-limits)
19. [Dependencies](#19-dependencies)
20. [Deployment configuration](#20-deployment-configuration)
21. [Guards](#21-guards)
22. [Privacy](#22-privacy)

## 1. SQL

**Rule.** Request values are bound (`sql"…"`/`sqls"…"` interpolation, `where.eq`, CRUDMapper
helpers). `SQLSyntax.createUnsafely` and `SQL(s"…")` take only constants, enumerated orders or
numbers. Dynamic `ORDER BY` comes from a fixed set owned by server code. Bind request data
through typed `Form` mappings or typed route parameters, never by hand-parsing.

**Example.** `ImageDbNew.SelectionQuery.where` returns `SQLSyntax` with bound values (the
region filter was Vuln 1); `orderBy` is built from the query's enumerated `sortOrder`.

**Guards.** `security.data.RawSqlSpec` (G4: `createUnsafely(`/`SQL(s"` only in listed files);
`SelectionQuerySpec`, `ImageDbNewDbSpec` (malicious region input).

**Exceptions** (`RawSqlSpec.Allowed`): `ImageJdbc` (`regionOf` over a fixed column),
`ImageDbNew` (structure, group, order and limit from enumerated options and numbers),
`RoundDistributionHandler` (an order from an enumerated set). (`DistributeImages` left the
list with its criteria ids, C2.)

## 2. Secrets in configuration

**Rule.** Secrets come from the environment or runtime files, never a literal in `conf/` or
any tracked file. Examples and templates name variables, never values.

**Example.** `conf/wlxjury/production.conf`: `play.http.secret.key = ${PLAY_HTTP_SECRET_KEY}`
and the DB credentials from `WLXJURY_DB_*`; `runtime.env.example` lists names only. The
`changeme` default in `application.conf` is for development and tests; Play refuses it in Prod.

**Guards.** `deployment.ProductionConfigSpec` (the key is required). Planned: G12 secret scan
of tracked files (`NoSecretsSpec` or the infra plan's `check-no-secrets.sh`; S10 deferred it to
the infra plan).

**Exceptions.** Test fixtures and `conf/application.conf`'s development default.

## 3. Password storage

**Rule.** Passwords are hashed only by `services.PasswordHasher` (bcrypt `$2b$`, cost 12, at
most 72 bytes); no other digest of a password. Statements that bind a hash are never logged: they
take a `QuietSession` (from the runner's `tx.quiet`), not a plain session. A legacy SHA-1 hash is only checked at sign-in and replaced; after its grace
period (V81, 3 months from the S6 deploy) it no longer signs in and is replaced by an unusable
value (`StoredPassword.RetiredLegacy`, `LegacyPasswordRetirementJdbc.retire`), the account
recorded in `legacy_password_retired`. A password is checked against `User.usableHash` (sign-in,
the current password of one's own change), and "has a password that signs in" (invitations, links to share, warnings)
gets the same answer from `PasswordUse.usable`: a retired hash is none, nor is a legacy one after the grace period.

**Two questions, never one for the other.**
- *Can this person get in with a password?* `PasswordUse` answers: the installation's switch
  (`wlxjury.auth.passwords`) and the contests' (`contest_jury.passwords_on`). Every check of a password, every
  offer to set one and every "has no way to sign in" asks it (`allowed`, `usable`, `usableAmong`), and takes the
  `PasswordUse` as a parameter without a default, so that a new caller can't forget it: `PasswordSignIn.login`,
  `User.usableHash`, `ShareLinkService`, `AccountTokenService`, `UserService`. Root ignores the contests' switches. A refused
  password that would be right gets the words, the status and the time of a wrong one. One's own new password
  is asked about once more in the transaction that stores it (`User.setPasswordHash`).
  A live invitation that would give a role counts as its contest does, also when its sender can no longer give that
  role, until it expires (at most 7 days). Accepted: only the account's own holder gains by it (with
  the password stored already, or one set on their profile after confirming it is them), and asking about the sender would
  copy a trust rule (`AccountTokenService.mayStillGrant`) into the query. Accepting such an invitation sets no
  password (§14).
- *Whose account is this?* The stored hash answers, whatever the switches say: a role given directly
  (`User.mayTakeAccessRole`), linking a sign-in, `User.unclaimed`, `User.rootUnproven`. A switch never changes who is
  trusted: these rules never ask `PasswordUse`.

A switch deletes no hash and ends no session, so that it can be undone.

**Example.** Code asks the injected `services.Passwords`, never `PasswordHasher.default`: `AppModule` binds the
JVM's one hasher (a second would give out turns of its own), or `Passwords.Off`, which refuses every password
at once for every account, where the installation's passwords are off (with the same limit in flight).
`PasswordHasher.hash` / `PasswordHasher.check` (constant time, a dummy hash for
unknown accounts, `bcrypt.maxConcurrent` turns). The cost is 12 (`bcrypt.*` in
`application.conf`), never below 10 outside the tests' cost 4. A password is set only by
`Passwords.hash` and then `User.setPasswordHash`, hashing before anything is written
(trimmed, at most 72 bytes: `Passwords.newPassword` on forms); `PasswordSignIn.login` accepts a legacy
SHA-1 hash once and replaces it. Sign-in and sign-up run on `SignInExecutionContext`. A statement
that binds a password hash takes `(implicit q: QuietSession)`: `User.setPasswordHash`,
`User.replaceHash`, `User.createWithHash` (`User.create` refuses a password), `User.createFirstRoot`, `AccountTokenService`'s proof of a link or an admin's
password, `LegacyPasswordRetirementJdbc.retire`. The runner makes one (`tx.quiet.localTx` /
`tx.quiet.autoCommit`, a `QuietTxRunner`, `db.scalikejdbc.TxRunner`), with ScalikeJDBC's statement
and error logging off (`TxRunner.QuietSettings`), so such a statement can't run in an ordinary
session; and, for specs only, `SpecSessions.asQuiet` on a spec's own session
(`TestData.createAccountIn`), whose fixture hashes may be logged.

**Guards.** `security.access.AccountModulesSpec` (bcrypt and `PasswordHasher` are in the module `accounts-password`, which only `AppModule` names), `WithoutPasswordsAndMailSpec`, `PasswordHasherSpec`, `PasswordsOffSpec`, `SignInBindingsSpec`, `PasswordStorageSpec` (never SHA-1; P8 grace period and
retirement; no hash in the SQL log with ScalikeJDBC's logs on), `SetupSpec` (the same for the first
root), `PasswordUseSpec`, `PasswordUseConfigSpec` and `PasswordSwitchSignInSpec` (the switches), `UserPasswordSpec` and `TxRunnerSpec` (the quiet sessions' contract),
`security.data.SessionDefaultsSpec` (a `QuietSession` is made only in `TxRunner.scala` and the
test-only `SpecSessions.scala`, and `asQuiet` is called only by `TestData`);
`security.data.RawSqlSpec` G4b (`MessageDigest` only in listed files, SHA-1 only in `PasswordHasher`).

**Exceptions** (`RawSqlSpec.Digests`): `ApiTokenService.hash`, SHA-256 of random 256-bit
tokens (API tokens; `AccountTokenService.hash` reuses it for account links); `LoginController`
hashes both sides of the setup token to compare them in constant time (nothing stored).

## 4. Secrets in scripts

**Rule.** Scripts pass DB passwords in option files (mode 600), never `MYSQL_PWD`,
`--password=` or another argument or exported variable; temporary files are removed by a trap.
Files of production data go in a directory of the user's own (mode 700), never at a fixed
name in a shared directory such as `/tmp`, where another local user can create the name first
(as a symlink, or a file they own) and have the data written through it. A connection to the
production DB goes through an SSH tunnel or uses TLS.

**Example.** `scripts/run-with-prod-dump.sh`: a `[client]` option file written mode 600,
mounted read-only, `--defaults-extra-file` first, an `--env-file`, a trap on every exit path;
the restored data's container publishes on `127.0.0.1` only, with passwords generated per
container (none in the script); the dump is kept in `${XDG_CACHE_HOME:-$HOME/.cache}/wlxjury/`
(mode 700, checked to be the user's own and not a symlink), written to a `mktemp` file there
(mode 600) and renamed over `prod.sql.gz` (triage R193-4). Its mysqldump doesn't force TLS (the
mariadb 10.6 client's defaults), so the connection must go through an SSH tunnel to the DB
server, or to a server with TLS. mysqldump runs in a container, where `127.0.0.1` is the
container: for a tunnel on the user's machine, `.env`'s `WLXJURY_DB_HOST` is
`host.docker.internal:<port>` with Docker Desktop (Windows, macOS), and `127.0.0.1:<port>` on
Linux, where the script runs the client with `--network host`; Docker Desktop on Linux and WSL2
with Docker Desktop also report Linux, but their host network is the Desktop VM's, so they use
`host.docker.internal:<port>` too. The script's header and `--help` say so.

**Guards.** `scripts/deployment/test_release_script.py`. Planned: G12 also flags `MYSQL_PWD`
and `--password=` in `scripts/`.

**Exceptions.** None.

## 5. CSP and inline JavaScript

**Rule.** No inline `<script>`, event-handler attribute or `javascript:` URL; scripts are files
under `public/javascripts/` reading `data-*` attributes. No inline style either: no `style`
attribute or `<style>` element in a template, and no script that sets one (`setAttribute('style', …)`,
markup with a `style` attribute, a `<style>` inserted); a class, or the `hidden` attribute where a
script shows an element; a script's writes through the CSSOM (`el.style.width = …`,
`style.setProperty`) are not restricted by the policy and stay allowed. The two inline scripts (the theme
script, the large views' restore) are allowed by their hashes. The CSP never gets wider.
No page loads a script, style or font from another host: libraries are webjars or files under
`public/`, never a CDN; only Commons' images, videos and the category suggestions are remote.
*Why:* a third-party host could change what runs on every page, and `'self'` stays enough.
*Source:* theme-modes plan (`98a8a79e:docs/plans/2026-10-31-theme-modes-and-design-system.md`), "Invariants
that every reviewer checks".

**Example.** `play.filters.csp.directives` in `conf/application.conf` (Play's `CSPFilter`; S7
moved it from the deprecated `play.filters.headers.contentSecurityPolicy`, P11): every directive
set there, none of Play's own, no nonce; `script-src 'self'` and two hashes, `object-src 'none'`,
`base-uri 'self'`, `form-action 'self'`, `frame-ancestors 'none'`. `submit-once.js` is a served
file, not inline. Swagger UI (`/api/docs`) runs under the same policy (no inline script; P17).
No route has the `nocsp` modifier. Beside it, `modules.CspReportOnlyFilter` sends
`Content-Security-Policy-Report-Only`: the same policy with `wlxjury.headers.cspReportOnly`'s
directives in place of its own, now `style-src 'self'` and the hash of the one inline `<style>`, in
Swagger UI's top bar logo (the own-gallery plan's G-7, step 2: one
release reported only, then `'unsafe-inline'` leaves the enforced `style-src`). It names no
`report-to`: there is no report endpoint (it would be a POST without the CSRF token, §11); the
browser tests fail on its `securitypolicyviolation` events, and a browser's console shows them.

**Guards.** `views.scripts.NoInlineScriptsSpec`, `views.scripts.InlineScriptHashesSpec`,
`views.scripts.ContentSecurityPolicySpec` (exact directive set, no wider than before S7; the
report-only policy is the enforced one with `style-src 'self'` and that hash), `views.scripts.NoInlineStylesSpec`
(every template's source, Twirl comments left out, has no `style` attribute, `<style>` element or
helper `style` argument; the layout, the large views and the pager, rendered, carry none), the
scripts' lint (`javascript-test/eslint.config.mjs`: no `setAttribute('style', …)`, `.attr('style', …)`,
`<style>` made by a script or jQuery `.toggle()`/`.show()`/`.hide()` in `public/javascripts`, with
its self-test), `security.output.SecurityHeadersSpec` (both
headers on real responses, Swagger UI's included), `ProductionConfigSpec` (production.conf changes
none of it), the browser tests' `securitypolicyviolation` listener (`browser-test/lib/fixtures.js`,
every page of every test, both policies; `guards.spec.js` proves it sees a report-only violation).

**Exceptions.** `style-src 'unsafe-inline'` until the release after the report-only one (G-7,
P3), and `img-src`/`media-src https://*` (P3: later, user decision).

## 6. Cookies and security headers

**Rule.** In production the session, flash, language, theme and gallery-sort cookies are
`Secure`; a new cookie follows `play.http.session.secure` and is `HttpOnly` unless script
must read it. Every response that passes the filters carries the CSP, `X-Frame-Options: DENY`,
`X-Content-Type-Options: nosniff`, `Referrer-Policy: same-origin`, `X-XSS-Protection: 0`,
`X-Permitted-Cross-Domain-Policies: master-only` and a `Permissions-Policy` that turns unused
browser features off (camera, microphone, geolocation, payment, ...). The header filters run
first (`play.filters.enabled`), so a CSRF refusal or a bad Host's 400 has them too; the allowed
hosts come next, so a foreign Host gets its 400 before any session or database work. Play's
server answers a server error, and a request it can't parse, outside the filters: `ErrorHandler`
adds the same headers to those (`modules.ResponseSecurityHeaders`, from the same configuration
and code). A page whose URL holds a secret (a mailed link's token) sends `no-referrer`; it is the
only header an action may set in place of the filter's (`modules.AppSecurityHeadersFilter`).
A cookie's value is parsed into its enumerated set (`Theme.parse`, `Style.parse`, `BinaryOrder.parse`): anything
else is the default, and the raw value is never written into a page or used for authorization.
*Why:* a cookie is request text. *Source:* theme-modes plan, "Invariants" ("The theme value").

**Example.** `ThemeCookies` (`controllers/ThemeCookies.scala`), `StyleCookies` (`controllers/PageStyle.scala`, the
colour set's `style` cookie, HttpOnly, written by `modules.StyleCookieFilter` on a signed-in page GET only) and
`RoundList.remembered` take `secure` from the session's setting; `production.conf` sets `play.http.session.secure`,
`play.http.flash.secure`, `play.i18n.langCookieSecure`. The tests' config has no `CSPFilter`;
`security.ProductionFilters` builds an app with the release's filters and policy
(`SecurityHeadersSpec`, `LoginCsrfSpec`).

**Guards.** `ProductionConfigSpec` ("the cookies in production", "the security headers and
CSRF in production"), `GalleryOrderSpec`, G6 `security.output.SecurityHeadersSpec` (S7, P4: a page, a
token page, a redirect, JSON errors, Swagger UI, a webjar, a CSRF refusal, a bad Host; through a
running server, a server error and an unparsable request).

**Exceptions.** None.

## 7. Host header and absolute URLs

**Rule.** Absolute URLs come from `wlxjury.host`, not the request. The request's host is used
only where it is named exactly in `wlxjury.allowedHosts` (no suffix, no port). Production
requires the allowed hosts (B5). A `returnTo` passes `Secured.safeLocalPath` (local paths only), which judges the
raw string as a browser reads a `Location`, not only as Java's `URI` parses it: one `/` and then neither `/` nor
`\` (`///host` has no authority to `URI` but is `https://host` to a browser), no backslash or control character
anywhere (a browser drops a tab or newline first), and the same start once decoded (register LR1). The round
form's error pages link back to the form by `ErrorHandler.formBack`: a `Referer` of the request's own host and the
exact path of a round's File rules (`/admin/rounds/<id>/rules`) or of Add round (`/admin/rounds/new`), as its path and
query only, else no link (`ErrorHandlerSpec`).

**Example.** `services.LinkHost` and `UserService.linkUrl` (mailed links: the request's host if
allowed exactly, else `wlxjury.host`; scheme always `wlxjury.host`'s); the large view's keys
vote by paths, never `Call.absoluteURL` (`LargeViewUrlsSpec`).

**Guards.** `controllers.site.http.AllowedHostsSpec`, `ProductionConfigSpec` ("the allowed hosts in
production"), `AccountReviewFixesSpec` (link host: forged, suffix, port), `SecuredSpec`
(`safeLocalPath`). Planned: G10b (no `request.host`/`absoluteURL` in `app/` outside a list, S6).

**Exceptions.** `controllers.LinkHosts.of` (checked as above).

## 8. Raw HTML and DOM sinks

**Rule.** Twirl escaping is the default. No `Html(...)`/`HtmlFormat.raw` of request or
database text. JavaScript writes text with `textContent`, never `.html()`/`innerHTML` of data.
Text given to a vendored library is escaped for the sink that library uses.

**Example.** `views.WikiLinks` (monument wikitext as links, text and hrefs escaped);
`region-menu.js` builds its items with `textContent`; the gallery tile caption is
`HtmlFormat.escape(file.title)` inside the `alt` attribute (`gallery.scala.html`).

**Vendored libraries**, copied and unmaintained upstream: `public/javascripts/unitegallery.js`
(Unite Gallery 1.7.28), `jquery.raty.js` (jQuery Raty 2.7.1), `jquery.hotkeys.js`. unitegallery
and raty insert with jQuery's `.html()`: the tile `alt` and `data-description` are escaped once
more (`gallery.scala.html`, `contestFiles.scala.html`); raty gets numbers and empty hints only
(`large-stars.js`). Local patch to unitegallery (S5): the thumbnail `alt` (`setHtmlThumb`, the
image-effect overlay) is `escapeAttr(htmlToText(title))` and `urlThumb` is escaped, and the
lightbox slide's url (`placeImageInsideParent`, `data-image`) is escaped (register N14,
2026-11-04); keep them if the file is replaced, and prefer replacing the library to patching more
of it. Every patch and the sinks left as upstream wrote them (the lightbox title and
description, `.html()` of the template-escaped `alt` and `data-description`; the link icon's
`href`, unreachable, N15) are listed in [the vendor doc](../vendor/unitegallery.md) §2–§3.
`RawHtmlSinksSpec` exempts `unitegallery.js`, `jquery.raty.js` and `jquery.hotkeys.js` by name,
so unitegallery's sinks are guarded by the Jest patch tests instead (no page loads it since the own-gallery plan's
G-3; G-6 removes it). It does scan
`ug-theme-tiles.js`. **G5 gap (register N16, Info):** its `DomRaw` pattern doesn't match
jQuery's `.append`, `.prepend`, `.before`, `.after` or `jQuery("<…")`, so it wouldn't flag
data inserted through them in any script. The spec isn't changed yet.

**Guards.** `security.output.RawHtmlSinksSpec` (G5), `views.texts.WikiLinksSpec`,
`views.gallery.BinaryTileViewSpec`, `ContestFilesPageSpec`, Jest `unitegallery-patches.test.js`
(hostile titles, urls and marks through the running gallery).

**Exceptions** (`RawHtmlSinksSpec.Allowed`, each with what it inserts): `bs/FieldView`,
`JsTexts`, `WikiLinks`, `contestFiles`, `large/contestFile`,
`large/fullSizeUrl`, `large/navigationButtons`, `large/fileKeyboardNav`, `main`, `mainAdmin`,
`navbar`, `pageLinks`, `cache-status.js`; the vendored files by name.

## 9. Authorization and contest scoping

**Rule.** Every action is built with a `SecuredController` builder (`withAuth`, `withAuthOn`,
`withAuthJson`, `withAuthJsonOn`, `withAuthForm`) with a contest-, round- or role-scoped permission,
or is on the public list. `withAuthForm` is for a form that a script may also post
(`async-form.js`, `data-async-form`): it answers both ways, a script request
(`Secured.isScriptRequest`) with 204 or JSON (401 signed out, a 403 denial with its reference, a
404 such as `round_not_found` with its reference, §12), the form posted without script with the 303 redirect, the login
redirect or the HTML denial page, as `withAuth`; the CSRF token is checked either way (the script
sends it in the `Csrf-Token` header). A resource (round, job, comment, file) is checked in its own contest as the
user's membership there (`Secured.inContest`, active memberships only; root needs no
membership), never by switching the session's contest on a POST or poll. Only a page GET switches the session's contest (`Secured.isPageRequest`: not a
script request, `Sec-Fetch-Mode` included, nor a prefetch); a background poll or fragment must
not move the user to another contest. The builders (`withAuth`, `withAuthOn`) switch, around the action,
to the contest where the coarse permission let the user in (`Secured.switchingContestAround`); an
action's own switch, to its resource's contest, wins over it. An action's own switch is made only
by `Secured.switchingContest` with an `inContest` user, after the action's own check passed, on a
page GET, and not for an error result (status 400 or more); it marks the result
(`Secured.OwnContestSwitch`, a result attribute), and only that mark makes the builder keep the
result's contest: a session an action copies to add another key carries no mark. No code writes
`CurrentContestId` directly but the CSRF POST `switchContest` and the sign-in's new session (`LoginResults`).
A request-supplied id is looked up with `fold`/`getOrElse` to a 404, never `.get`.
Editing another account checks the editor's admin or root role in the contest of the page
(`UserController.editUser`'s `contestId`, `saveUser`'s `contest` field), not in the session's, which
another tab may have switched: an admin only for its members, root any account. A save from a
contest the editor doesn't administer is a 403, one for an account that has left it a 404, both
before the form's errors are shown again (they show the account); no role is written in a contest
other than the page's. Every page sends the `contest` field; a request without it acts in the session's
contest, under the same checks.
A juror sees only their own votes (`GalleryService.viewerRounds`, `mayViewRound`, `viewAs`);
others' votes (or `asUserId == 0`, all jurors) only for `User.canViewOrgInfo`, and only of a
juror of the round (`User.isRoundJuror`; otherwise 404). The galleries' juror menu lists the same
set (`User.findRoundJurorsToView`).
Only a juror of the round's contest votes, by any path (`Secured.VotePermission`, `User.mayVoteIn`:
organizers are read-only apart from comments; admins and root without the jury role never vote),
and only their own vote rows, which only the round's jurors have, change.
A vote needs the round open to its jurors and the juror not stopped on it (`RoundUser.isStopped`:
an inactive `round_user` row, P6); otherwise the answer of a stopped round, nothing written. The
vote's update statements check the same, so a stop racing a vote wins.
Denials go through `onUnAuthorized` (403 page) or `onUnAuthorizedJson`
(`{error: "forbidden", reference}`) with a `Secured.Denial` (contest, resource, required roles,
reason). Each is logged at WARN on `security.authz` (`Secured.denialLogLine`, key-value,
untrusted text quoted) with the reference the user sees, the account by `accountId` only
(support looks the account up by id).
The REST API has no role model of its own: `api.ApiAuth` authorizes through the same `Secured`
permissions and `User` role checks. An API token is accepted only under `/api/`, and its value is
never logged, flashed, put in a URL or stored in plain text (SHA-256 only, §3). A token of the
read-only, server-only scope (`api_token.scope = local_read`, V110) is refused, before any
permission, on anything but a GET from the server itself (`ApiAuth.scopeRefusal`,
`ApiAuth.fromServerItself`: a literal loopback address and no `Forwarded` / `X-Forwarded-*`
header; headers only ever refuse), and a scope the binary doesn't know is never taken as full.
Every GET endpoint of the API only reads. *Why:* a second
model drifts from the first, and a token is a password. *Source:* api-auth
plan (`98a8a79e:docs/plans/2026-11-01-api-auth.md`), "Invariants".

**Example.** `GalleryController.selectWS`: `withAuthJson(Secured.VotePermission(roundId))`,
then the round open to jurors, then only the juror's own selection; `ImageDiscussionController
.addComment` checks the round's contest via `Secured.inContest` and `mayComment`. `withAuth` is
for pages, `withAuthOn(ec)` runs slow blocking JDBC work on that pool, `withAuthJson` is for
endpoints called by script. Role checks use `User.hasAnyRole` / `hasContestRole`, contest
membership `User.isInContest`.

**Guards.** `security.access.RouteAuthSpec` (G2: every routed action uses a builder or is listed),
`security.access.SignedOutSpec` (G2b: every non-public route refuses a request without a session),
`MutationAuthorizationSpec`, `CommentAuthorizationSpec`, `OwnVotesSpec`,
`CoiAuthorizationSpec`, `SecuredSpec`, `api.ApiSpec` (the API's own authentication).

**Exceptions** (`RouteAuthSpec.Public` / `ChecksSessionItself`): readiness (loopback only),
assets (with `/favicon.ico`, the tab icon's fixed file) and webjars, sign-in/sign-out pages, invitation and email-confirmation links
(token-checked), `/setup` (empty database and setup token only), the old GET
`/switch-contest` link (redirects only); `ImageProxyController.serve`,
`RoundController.newFilesCount` and `JobController.status` check the session themselves
(401 signed out).

**Tests.** A permission change has negative cases: another contest's admin, an organizer, a
juror, an inactive membership, signed out.

## 10. Roles and privileges

**Rule.** A stored contest role is exactly one value of `User.ContestRoles` (= `FORM_ROLES`):
exact match, no splitting, trimming or case folding. Root comes only from `users.is_root`, set
by root through `User.setRootLocked`, never from `user_contest`, and only with the edit page's
own **Root** field (`root`, root's only, never for oneself, only a toggle of the state the page
showed, `rootWas`, and only while the account's email is the one it showed, `emailWas`), never with a role value: a contest role change leaves it as it is. No new
account is made root (the add row's `root` is refused for everyone, and
`UserService.createAccount` strips it). It is decided again with the actor's and the target's
rows locked by primary key (deadlocks retried): the actor must still be an active root at the session's version (§15), other
than the target, so a removal always leaves a root; a grant needs an active target and L2
(`User.rootUnproven`: not for an account whose email is unverified while it has a password, or has,
or had, a Google or Wikimedia identity. A verified wiki account is proof only for an account with
neither an email nor a password: the holder of a shared link can link a Wikimedia account of their
own, which says nothing about the address on the account. The cost: a person who only signs in with
Wikimedia, and whose email an admin typed in, accepts one mailed link before becoming root). A role
field in a form has an allowlist `verifying`. No role can grant more than its holder has
(`User.mayAssignRoles`).
A contest's last admin (no other Admin membership, no other account's live series grant giving
Admin there) keeps the role: only root changes it, to any role, "No role" included
(`services.LastAdminGuard`: Edit user's save, a role that would wait for an invitation included,
and an invitation's acceptance, which drops such a role, unless root as stored now sent it, and logs
`invitation_role_dropped reason=last_admin`). It is read after the changed account's users row is
locked: the account's own membership plainly, then, for a change away from Admin only, the
contest's Admin memberships locked for update (`UserContestJdbc.lockAdmins`; an acceptance locks
its contests' in contest id order), so of two admins demoting each other at once the second is
refused. Series grants are read without a lock: a grant revoked or marked for confirmation by root
(`SeriesAdmins.revoke`, `markToConfirm`) or by a join's clash (`SeriesAdmins.onJoin`) at the same
moment as the last Admin membership is demoted can leave the contest to root alone (accepted).
A juror whose role changed from jury is refused or left out by the paths that add jurors or move
files to them: round creation (left out), the review's Distribute (its jurors, chosen or the
round's own, refused as changed), add juror and its "stop", reassign and its "stop", and jurors per
file's fill (given nothing). Each re-checks the jury membership of the round's contest under a
shared lock on the account's users row, then its membership (`User.lockLiveJurors`), as it does
for a retired account. A round the person is already a juror of can still give them files (its
own fill after creation, re-apply or a source edit, a top-up, Resume) until they are paused there:
"No role" doesn't pause them (the plan's "Not in this plan").
*Source:* the remove-member plan (docs/plans/2026-12-10-remove-contest-member.md), D2 and PR 1.
Adding a role needs a migration replacing V76's `CHECK` constraint. (N1: a free-text role
field split on commas made any contest admin root.)

**Example.** `UserController.editUserForm`'s `"roles"` verifies `User.isContestRole(r)` (root
is not one); `saveUser` refuses what `mayAssignRoles` rejects, `root` for a new account (400),
a `root` change from anyone but root (a 403 denial, `root_change`) or for oneself (400), before
any write;
`UserService.addToContest` checks it too;
`UserContestJdbc.createMembership`/`updateRole` and `User.create` `require` a contest role;
`UserContest.roles` ignores any other stored value (the membership is inactive).

**Guards.** `security.access.RoleValuesSpec` (G1: no split of a role value; role form fields
allowlisted; the allowlist is exact), `RoleAssignmentSpec` and `RoleAssignmentDbSpec`, `UserContestSpec` (the DAO's writers;
"the role constraint", V76's `CHECK`), `UserContestRolesSpec`, `LastAdminGuardSpec` and `LastAdminGuardDbSpec` (the last admin),
`services.distribution.jurors.JurorRecheckSpec` (a juror set to "No role" while a page is open).

The round form's hidden `"roles"` (always `jury`, `editRound.scala.html`; `round.roles` is
read only by the navbar) verifies `User.isContestRole` too.

**Exceptions** (`RoleValuesSpec.UncheckedRoleFields`): none.

## 11. CSRF and mutating GETs

**Rule.** Every state change is a POST with the CSRF token; no `+ nocsrf` route; a GET handler
changes nothing. Forms render `@csrfField()` (it renders the field only if the request has a
token); script calls send the `Csrf-Token` header from
`data-csrf-token`. A refused token goes to `CsrfErrorHandler`.

**Example.** Sign-out (`POST /logout`, `POST /logout/everywhere`), contest switching (`POST /switch-contest/:id`; the GET
only redirects), the theme switch, votes, API token management.

**Guards.** `SignOutAndSwitchSpec`, `ThemeSwitchSpec`, router tests under
`testkit.CsrfTestApp.withCsrfApp` (tests otherwise run with the filter off). Planned: G3
`CsrfCoverageSpec` (every POST route refused without a token) and G3b (GET actions with
mutating names allowlisted). `controllers.account.signin.LoginCsrfSpec` (N6, S7): a cookieless `POST /auth`,
`/setup`, `/invitation` or `/email/confirm` without the token is refused, the sign-in page sets
the token; `SecurityHeadersSpec` checks that no route has `nocsrf`, in any routes file.

**Exceptions.** A Bearer-token `/api/` request without a session needs no CSRF token. Every
other POST needs it, cookies or not (`play.filters.csrf.header.protectHeaders = null`, S7, N6):
a cookieless API POST with no credentials gets the JSON CSRF refusal (403, with a `hint` to send
`Authorization: Bearer <token>`), not a 401. A sign-in form left open after its session cookie
is gone gets the CSRF page asking to reload. The OAuth sign-in (`OAuthController`, docs/oauth.md):
its starts (`GET /oauth/<provider>/login`, `/link`, `/accept`) change only the session's flow keys (a POST
leaving for the provider would need the providers in the CSP's `form-action`), and its callback
(`GET`, from the provider) signs in, links or accepts a link only with the state of the flow this session
started. `/accept` leaves for the provider only with the nonce of the link's page last opened in this
browser and no cross-site `Sec-Fetch-Site`, as `/link` does with the profile's (`OAuthController.fromPage`); it
takes the link from the session, never from the request, and uses nothing up: the callback checks and uses
the link (§14). The link's page (`GET /invitation/<token>`) writes two session keys, only for a link
that may be used and on a host that offers a provider (`OAuthController.offer`): the link's SHA-256 (never
its value) and the nonce. They are in the visitor's own cookie only, and nothing is stored on the
server. Together they are enough to accept the link while it is live, with any Google or Wikimedia
account: whoever gets that cookie can take the account as somebody with the link can, though not
set a password. Once the link is used, expired or revoked, they give nothing.

## 12. Errors shown to users

**Rule.** Users see message keys and a logged reference, never request text or an exception's
message: pages, JSON, job status and persisted user-facing fields. A missing resource is a 404
with `views.html.errorPage`. A JSON endpoint answers its errors in JSON (`{error, reference}`,
`withAuthJson`), never an HTML page: a denial by `onUnAuthorizedJson` (its `security.authz` line), any
other error (a missing round, contest or job, a bad cursor, a rate the round doesn't take) by
`Secured.jsonError`, which logs one `json_error` line with the reference; `error` is the code the
scripts read, never text. A round's state is no error: its 409 (`round_closed`, `round_paused`,
`round_rating_changed`, `not_editable`) carries its code alone. Signed out, a script request
(`X-Requested-With` or a non-`navigate` `Sec-Fetch-Mode`) gets a JSON 401 and a
page GET goes to the sign-in page keeping `returnTo` (§7). *Why:* a script can't show a page,
and a lost destination makes the user start over. *Source:* error-handling
plan (`98a8a79e:docs/plans/2026-10-27-error-handling.md`) §3–§4.

**Example.** `ErrorHandler` (a server error shows a reference); `services.jobs.JobError` (a
job's error is a key, numeric arguments and the reference of its ERROR log line);
`Secured.jsonError` (a script request's 404, 400 or 503 with the reference of its `json_error` line).

**Guards.** `security.output.ErrorTextSpec` (G13), `ErrorHandlerSpec`, `JobControllerSpec`,
`controllers.site.http.JsonErrorReferenceSpec` (each script endpoint's 404 or 400 and its line).

**Exceptions** (`ErrorTextSpec.Allowed`, capped per file): `RoundController` (the text of our
own `require` on round settings), `Job` (the dedupe index's name), `DbErrors` (deadlock and lock
wait tests), `RoundService` (the submit token's unique index), `CriterionJdbc` (the unique index on a
criterion's name, C2): each tests the text, none shows it.

## 13. Personal data in logs

**Rule.** Log lines identify accounts by id (`accountId`, `userId`), never an email, name,
password, token, secret or a whole `User` (its `toString` has the email). No bound SQL values
in production logs. Paths with a token are masked (`Secured.logPath`).

**Example.** `Secured.denialLogLine` (key-value, `accountId`, quoted untrusted text);
`db.scalikejdbc.SqlLogging` (slow and failed statements as templates, `?` for values, the
exception's class, SQLState and code); `conf/logback-production.xml` keeps `org.mariadb.jdbc` at
ERROR (the driver's WARN lines carry bound values).

**Guards.** `security.output.LogHygieneSpec` (G9), `SqlLoggingSpec`, `SecuredSpec` (denial line),
`AccountReviewFixesSpec` (no token in log lines).

**Exceptions** (`LogHygieneSpec.Allowed`): none. The production logback ships in the release
(`conf/logback-production.xml`, checked by `ProductionConfigSpec`), so a logger change reaches
production with the code that logs.

## 14. Accounts: linking and verification

**Rule.**
- **Adding a person by email.** An access role (jury, organizer, admin) reaches an existing account
  directly only if it is root, its email is verified or it has no password (`User.mayTakeAccessRole`);
  otherwise the add becomes an invitation to that address. An account without a password may still be
  somebody's ("An account without a password" below, and the residual risks).
- **Adding a member of another contest** ("Add people from another of your contests",
  `services.AddFromContest`; the maintainer's decision of 2026-12-10, email verification being
  optional in this tool). A member of the source contest with an access role joins with the role
  chosen whether its email is verified or not: the actor picks the account by its membership of a
  contest they administer, not by an address, and trusts that membership; whoever controls the
  account there gets the role (see the residual risks below). `UserService.addAccountToContest`'s
  `fromSource` is only the source's id: `memberOfSource` decides, under the account's row lock,
  that the actor administers both contests (root, or an active Admin row or live series grant of
  each, read again; the series grants by `AccountSearch.administered`'s own connection), neither is
  retired, and the account is a member of the source with an access
  role. A role without access in the source vouches for nothing (it joins by email unproven), so
  such a member follows the email rule. A deleted, protected (root, series admin: root's only) or
  joining account is refused before, as for any add; a role is one the actor may assign. Logged
  `account_joined_unverified via=add_from_contest` by ids when the email rule alone wouldn't have
  let it join, and recorded in the account change log with the source.
- **Adding by wiki account alone.** For an access role, an account whose wiki account is unverified
  gets the role only after the admin picks it and ticks **This is the person I mean**
  (`UserController.confirmWikiAccount`); then the email rule above decides between joining and an
  invitation. The page lists the matches by name only (addresses masked outside the admin's
  contests, root accounts to root only), none preselected; the POST reads the matches again and a
  stale or forged pick is a 404. Import users never confirms: such rows go to the users page.
- **Finding accounts.** An admin's search matches a part (3 characters or more) of a name or wiki
  account; addresses are masked outside the admin's contests, an address outside them is found only
  whole, a name containing `@` is matched by a part only inside them, and only root finds root
  accounts. `LIKE` patterns are escaped (`ESCAPE '!'`).
- **The "wiki account taken" panel** (`services.WikiTakenPanel`, Edit user): only for who may edit
  the account (root, or an admin of the page's contest); the other accounts by the search's rules
  (masked outside the editor's contests, root accounts to root only); their votes, comments and
  rounds counted only within the contests the editor administers (root: all).
- **The duplicates report** (`services.DuplicateAccounts`): a contest's admins see the groups with
  an account in or worked in their contest, the accounts by the search's rules; groups by a
  verified address on another account's sign-in are root's only. **Keep separate** is offered only
  to the performer (root, or an admin of every contest of the group's accounts), checked again
  under the accounts' rows; it only hides the pair.
- **Normalised identifiers.** Emails are trimmed (`LoginText.clean`) and lowercased; wiki names are
  normalised and unique.
- **Links.** 32 random bytes, stored as SHA-256, single use, expiring, bound to the account and the
  address. A refused link always gives the same page (no account enumeration). A new link of a
  purpose revokes the account's unused ones.
- **Passwords.** One's own password or email change needs the current password, or, for an account that has none it
  may use, a sign-in with a linked Google or Wikimedia account in the last 10 minutes (`ProviderProof`, §15).
  Another account's
  password changes only through a single-use link, mailed (an invitation, root's reset) or shared
  ("Create a link to share": shown once in the POST's response, `no-store`, never stored, logged or
  flashed), or typed by root or an admin (**Set password**). Who may (`ShareLinkService.refusal`):
  root for any account; a contest admin only in the request's contest, for a member or pending
  invitee (for a reset, an active member) that is neither root nor themselves, holds only jury or
  organizer roles, and has every membership, past work and invitation in contests that admin
  administers. An invitation's link (never a reset or Set password) may also make a new Admin: an
  account with the Admin role that nobody could ever sign in to (no password, not even a retired
  one, no verified email or wiki account, no Google or Wikimedia identity ever linked), or one that
  is no active admin yet (a juror, organizer or invitee) whose Admin role waits for an invitation.
  An admin account in use stays root's. Mailing such a waiting invitation again keeps the stricter
  rule where an admin set the account's address (`UserService.invitationRefused`). Checked again
  under the account's row lock when the link is used or the password set. Either way
  (`AccountTokenService.applyProof`) the email and wiki verifications are cleared,
  sessions end, API tokens are revoked, identities are unlinked, unused links are revoked and only
  roles the setter may give stay pending; never together with an email or role change in the same
  save.
  - Neither a shared link nor Set password for an account without an email while Wikimedia sign-in
    is offered (it signs in there): refused at creation and again when the link is used.
  - No reset link, mailed or shared, and no Set password for an account that may use no password (`PasswordUse`,
    §3), decided under the account's row lock: an invitation is sent instead, accepted with Google or
    Wikimedia only. A link made before the switch works in the same way: the account's page has no
    password form, and a password posted to it is refused. It is decided again after the change's own effects, in
    the same transaction: an invitation that allowed the password but gives no role any more (its sender is no
    longer an admin there) would leave one that signs nobody in, so everything is rolled back and the link stays.
  - An account with neither an email nor a linked sign-in, its password switched off, isn't signed in by its wiki
    name (somebody has held it). An admin adds an address, then sends an invitation there.
  - Set password is written last, after the rest of the form, in its own transaction: a failure
    leaves the password unchanged.
- **Accepting a link with Google or Wikimedia** (`OAuthController.accept` and its callback,
  `AccountTokenService.acceptLinkByProvider`). An invitation's or a password link's page offers the
  host's providers beside the password form. Any identity is taken, whatever its address: the link is
  the proof, as for a password. One transaction, so a refusal at any point changes nothing and leaves
  the link usable.
  - It proves what the link proves, never more for the identity's address: a mailed link verifies the
    account's email, a shared one clears the email and wiki verifications. A Wikimedia identity whose
    username is the account's wiki account verifies that one, after the commit and only while the account is
    unchanged since (`IdentityLinker.verifyWikiAccount`, §15).
  - The stored password is cleared (its holder may be a former one), sessions end, API tokens are
    revoked, the other identities are unlinked, the other unused links revoked, and pending
    invitations give their roles by the same rules as with a password (`applyProof`).
  - Another account's identity is refused, an unlinked one included (`IdentityLinker.linkAccepted`,
    `LinkError.LinkedToOther`): by the account its row names, and again in the UPDATE, which links
    again only the account's own (`UserIdentityJdbc.relinkOwn`).
- **An account without a password** is not always nobody's: one a shared link and a provider accepted
  is held by somebody who proved neither its email nor its wiki account. A rule that means "nobody
  has ever held it" asks `User.unclaimed` (no password, no email, its wiki account never verified, no
  identity ever linked, unlinked ones included): the first sign-in by wiki name, the chooser's choice
  without a proof (`IdentityLinker.choosableDirectly`), both checked again under the account's lock,
  and `UserService.isPlaceholder`. Root asks `User.rootUnproven` (§10): a wiki account its holder
  verified later doesn't make the email on the account theirs. Never `password.isEmpty` alone.
- **Lock order.** A transaction that locks an account and its links takes the account's row first,
  then the links' rows and memberships: `AccountTokenService.acceptPasswordLink`,
  `acceptByProvider`, `acceptLinkByProvider` (the identity's row last), `confirmEmailChange`,
  `ShareLinkService.create`, `UserService.sendChooseLink`;
  `UserService.addToContest` takes the account's row, then the membership.
- **An installation without mail** (`wlxjury.auth.mail = off`, `SendMail.Off`, `UserService.mailOn`). The services
  decide, the pages only show it: a mail a form asks for is treated as not asked for, and a step that is nothing
  without its mail (an invitation again, a password link by mail, one's own new address, the chooser's link) is refused
  before anything is written. The bound mailer throws, so a place that forgets to ask never answers "sent". It widens
  nobody's rights: who may create a link to share, and for whom, is `ShareLinkService`'s as before (a person in another
  admin's contest gets theirs from root), and a shared link still verifies no address (using one unverifies it). So nobody new becomes verified, but by a
  link mailed before the switch went off or a provider that vouches for the account's own address (`AccountTokenService.acceptByProvider`), and the rules that ask for it (root, linking a sign-in, a role at once) refuse as they do for any unverified address.
  Guard: `MailOffSpec`.
- **Mail and notices.** No mail without the admin's choice: invitations, greetings and owner notices
  are unticked boxes, sent from `UserService.systemSender`, never from the admin's address. Every add
  that gives a membership or an invitation is a notice in the tool for the owner
  (`services.AccountNotices`), but one with the role "No role", which gives them nothing to open or
  do (no notice, no mail, no greeting); a later change by someone else from a role without access
  to one with access (`AccountNotices.isPromotion`) is a notice too. An account without a usable
  password that has a linked Google or Wikimedia identity of a provider offered on the add's host
  (`OAuthSettings.providersFor`; read under its row lock) joins without a set-password invitation:
  it signs in with the identity. The search's add form offers both mail choices for every account, so
  it tells the admin nothing about the account's other contests.
- **Retiring an empty account.** `services.AccountRetirement` is the only writer of
  `users.deleted_at`. Root, or an admin of every contest the account is in or worked in, retires an
  account without votes, comments, assignments, linked identities or usable API tokens, never
  themselves, root, or (for an admin) an account with another role than jury or organizer; not while
  a distribution or rebalance job runs in its contests. One transaction under the accounts' row
  locks; every `round_user` insert and new comment re-checks the account under a shared lock
  (`User.lockLive`, `CommentJdbc.createLive`; the paths §10 lists, which add jurors or move files
  to them, also their jury membership after it, `User.lockLiveJurors`; a round's other paths, a
  top-up among them, don't). Retired accounts are left out of sign-in, sessions,
  searches, member and juror lists.
  - An admin acts only from a contest the account is a member (any role) or a live invitee of
    (`AccountRetirement.tiedTo`): an account with no ties anywhere is retired by root only.
  - The checkbox's account id is a form field: the POST decides everything again, so a forged id
    is refused by the same rules.
- **Removing a person from a contest** (`services.MembershipRemoval`, `UserController.removeFromContestPage` and
  `removeFromContest`; the remove-member plan, D1-D8). Root, or an admin of the contest (a series admin through its
  account reach), removes one member at a time: a GET page that only reads, then a POST with the CSRF token that
  decides everything again; a missing or retired account, or one neither a member nor invited, is a 404. Refused:
  a root account or a series admin (`User.isProtectedTarget`) by anyone but root, the actor's own included; the
  contest's last admin (`LastAdminGuard.leavesNoAdmin`) by anyone but root, the actor's own membership included; a
  member with rounds, votes (set aside and orphaned too) or comments in the contest (`User.workInContest`: "No role"
  is the way); an account a join holds; while a distribution or rebalance job is queued or running in the contest;
  a pending invitee (Cancel covers it). One transaction in §14's lock order: the account's row
  (`User.lockRow`), every rule read again under it (the contest's Admin memberships locked for an admin's
  removal), its unused invitations into the contest and password links made in it revoked, the membership deleted,
  then the work read once more, so an assignment or vote that committed first refuses and nothing is written; a
  `round_user` writer that gives a juror tasks waits on the row and then finds no jury membership
  (`User.lockLiveJurors`). A placeholder in no other contest, with no live invitation into another one, is retired
  in the same transaction (`AccountRetirement.retireIn`) where retirement's rules allow it. Recorded as an
  `account_change` row `membership_removed` (the former role) and one `invitation_cancelled` row per invitation
  revoked, the owner's in-app notice (`AccountNotices`, no mail); a retirement is logged `account_retired
  via=membership_removed` too, and a retirement refused inside the transaction (a round job or work since the rules'
  read) refuses the removal. The GET's last-admin read takes no lock; the POST locks the Admin memberships. Accepted
  gap: a comment's insert takes no lock on its author's `users` row, so a comment by the person committed between
  the last read and the commit stays, by a non-member; the comment writers are not changed for it. Removing an
  admin's membership (D8), like demoting it, can leave another admin's account open to a co-admin's password or
  set-password link: register AA1, open (the planned sign-in by Google and Wikimedia only closes it).
- **Joining two accounts** (`services.AccountJoin`, the `account_join` job). Root, or an active
  admin of every contest each account is in or worked in; never a root account. The performer
  chooses the account kept; the preview is recomputed under both accounts' row locks and runs only
  if unchanged; a vote collision refuses the join, so no vote is dropped; identities are unlinked,
  never moved. While a join holds the accounts, the retiring one can't sign in, both lose their
  sessions and API tokens, and neither gets memberships, links, role or password changes or
  assignments. Cancel only before the first round step. No mail unless the performer ticks it.
  - Each account must be in one of the admin's contests (`AccountJoin.mayPerform`), and the retired
    one tied to the contest the join is done from: an account with no ties, root only.
  - The kept account is one with an owner-proven email where some have one (`AccountJoin.keepable`).
  - One active join per account: the kept account's dedupe key, and a queued, running or failed
    join holding either account refuses another.
  - The join's page, Cancel and Retry check the same rule (`JobHandler.mayManage`): who may not gets
    a 404, logged on `security.authz`; the join's POST refuses them with a 403; a missing or
    retired account is a 404.
- **Sign-in with Google or Wikimedia** (`services.oauth.IdentityLinker`) links an identity's first
  sign-in to an account by an email the provider is authoritative for, only if the account's email
  is verified (or it has no password and a live link to that address); by wiki account only for an
  account nobody has ever held (`User.unclaimed`); it never creates an account. Each is decided under the account's
  lock (§15). Unlinking ends the account's other sessions.
- Each of these actions is logged on `security.account` by ids only (§13); the event names are in
  [operations](../operations/practices.md) §1.3.

**Residual risks** (accepted by the maintainer; details in the
[existing accounts plan](../plans/2026-11-16-existing-accounts.md) and the
[account join plan](../plans/2026-11-03-account-join.md)):
- A contest admin can bring a verified account with no ties into their contest (by search or by
  email) and then share a reset link for it or set its password. The account becomes unverified, so
  an add by typed email or wiki account into another contest becomes an invitation; but "Add people
  from another of your contests" can still pull it in (next item). The owner gets it back through
  root's reset or a mailed invitation, and sees the add as a notice.
- **An account one admin controls can be pulled into other contests** (the maintainer's decision of
  2026-12-10, accepted until the planned move to sign-in by Google or Wikimedia only, which takes
  password and email verification out of the question). An admin of contest A can control an
  account that is a member of A with an access role: by creating it with an address they choose (a
  placeholder) and accepting its shared link themselves, or by setting the password of a juror or
  organizer whose ties are all in A. Root, a series admin or any co-admin of A and B who adds A's
  people into B ("Add people from another of your contests") then gives that account the role they
  pick in B, Admin included, without an invitation; and from B into C, and so on. The account
  change log (with the source contest), the `account_joined_unverified` log line and the owner's
  notice are what show it; the adding admin sees the person's address and can check it.
- An admin who shares a new Admin's link can use it themselves, or add an address of their own as
  Admin, and so hold a second admin account of their contests. They could already invite such an
  address by mail. The account's email stays unverified, and the change log shows the add, the link
  and its use.
- After a wiki-account confirmation the role goes to whoever controls the matched account, who may
  not be the person the admin meant. The confirmation, the email rule, the owner's notice and the log
  are what stand between them.
- A role without access (`board`, `auditor`, `staff`, `no`) given by wiki account alone joins the
  matched account directly; a later Edit user change to an access role follows only the email rule,
  so an access role can reach an unverified wiki account in two steps.
- Whoever controls an unverified account that is a juror or organizer (a shared link that reached the
  wrong person, a password an admin set) becomes an organizer or admin at once when an admin changes
  the role: no mailed link stands in between. The change log shows the change and who made it.
- **An account claimed by a shared link and a provider has no password and an unproven address** (the
  maintainer's decision of 2026-12-30, for contest roles only). Another contest's admin who adds a
  person by that address gives the role to whoever used the shared link, not to the address's owner,
  and no mailed link stands in between. Root still needs the proven email, or, for an account without
  one, the verified wiki account (`User.rootUnproven`, §10).
- **Whoever presses a provider's button on somebody else's link binds their own identity to that
  link's account,** and can't accept a link of their own with it. The page names the link's contest, if
  it has one; the account it names only by its wiki account, and only where that is the login (an
  account without an email or a password). Any such link has this property: a password typed there goes
  to that account too.
- **After an account join, the person's own Google or Wikimedia account can be refused on a link of the
  account kept** (`oauth.linked.other`): the join unlinks the joined account's identities and moves none,
  so their rows still name the retired account (`AccountJoinHandler`, `IdentityLinker.linkAccepted`).
  The link stays unused. The person accepts it with a password or another provider account, then links
  this one on their profile, which takes an unlinked identity over (after a password set by a shared
  link, only once the email is verified).
- **A holder of an account with an unverified email who sets its first password** comes under the rule for accounts
  with a password: no further sign-in can be linked, and roles come by invitation, until a mailed link verifies the
  address. The holder of an account without an email may set one as well.
- **Linking a sign-in asks for no proof but the session,** and a linked sign-in is the proof for a new email address where
  the account may use no password (register PS1, accepted). The old address, if verified, is told of a change.
- For an admin, a match that is only a root account keeps the "add them by email" message, which
  tells them that some account has that wiki account.
- A join can't be undone in the tool.

**Example.** `UserService.addToContest`, `addConfirmedWikiAccount`, `addAccountToContest` (looked up
before its row lock and checked again under it); `services.AccountSearch`; `services.WikiTakenPanel`;
`services.AccountRetirement`; `services.MembershipRemoval`; `services.AccountJoin`; `AccountTokenService.check` (acceptance in one
transaction with the token row locked); `ShareLinkService.refusal`.

**How it works.** There is no sign-up. An add of a new person creates an account without a
password and an invitation (`services.AccountTokenService`, table `account_token`, V77).
Accepting it (`/invitation/:token`) sets the password (a POST with CSRF) or links a Google or
Wikimedia identity in its place (the callback, which clears a password there was), sets
`users.email_verified_at` (a mailed link), bumps `users.auth_version` (§15), revokes the account's API tokens and
applies pending invitations. An edit-form role change that the email rule doesn't allow becomes
an invitation (O2), unless the member holds an access role in that contest already
(`UserController.roleNeedsInvitation`; the maintainer's decision of 2026-12-19): it is then given at
once, decided again under the account's row lock, the password and the unverified email as they were.
A role without access, or a role in another contest, vouches for nothing. One's own new email takes effect via a link mailed to it. An admin who may
edit the account (`UserController.canEditAccount`), or root, changes another account's email at
once, password or not (`UserService.changeEmailByAdmin`: unverified, password kept, sessions
ended, identities unlinked, a notice to a verified former address). Invitations on an add, an
import or an edit are mailed only if "Send an invitation email" is ticked (unticked by default;
an O2 invitation is then kept `account_token.unsent`). An account that can sign in (a password,
or a Google/Wikimedia identity, tombstones included) whose address a non-root admin set
(`users.email_set_by_admin_at`, V96; cleared when the owner proves it) gets an invitation only
from who may hand it a set-password link (`UserService.invitationRefused`,
`ShareLinkService.handOverRefusal`). Every change an admin or root makes to another person's
account is in the account change log (`account_change`, V96; `services.AccountChangeLog`, in the
change's transaction where there is one), and so is a set-password link's use, by the account
itself, in the use's transaction and in the contest the link was made in if the account is a
member of it then (`AccountChangeLog.linkUsed`: the link's kind and whether it was mailed, never
the token or its hash), read only by the contest's admins and root (`AccountChangeController`,
the edit page). A link's use is an entry of the field `password`: **Password set**, its value the link's
kind, or **Link accepted with Google or Wikimedia**, the kind with `_by_provider`
(`AccountChangeJdbc.ByProvider`), never whose identity. The change log is history, not a control, but for
one check: root can't confirm a waiting series grant if the account changed hands meanwhile, which reads
the field and so sees both (`SeriesAdminJdbc.accountChangedWhileWaiting`). The users page lists each person's
latest invitation and New password link only as the viewer sees that link on the person's edit
page (`UserController.passwordLinksListed`): for an admin, the contest's members only and never a
link of another contest (only this contest's, or root's contest-less ones); for root, as on
root's edit page, of any contest. Root's "reset password" mails a link. Every refused link shows
the same 404 page (N7). The first root of an empty database comes from `/setup` with
`wlxjury.setup.token` (P20).

**Guards.** `AccountInvitationSpec`, `ShareLinkSpec`, `AdminSetPasswordSpec`, `OwnAccountSpec`,
`OwnAccountDbSpec`, `AccountReviewFixesSpec`, `AccountReviewFixesDbSpec`, `SetupSpec`, `db.scalikejdbc.user.AccountTokenJdbcSpec`, `MultiContestUserSpec`,
`UserControllerSpec`, `AccountSearchSpec`, `WikiTakenPanelSpec`, `RetireAccountSpec`,
`RetireAccountDbSpec`, `DuplicateAccountsSpec`, `DuplicateAccountsDbSpec`, `AccountJoinSpec`, `WikiConfirmSpec`,
`PasswordLinksListSpec`, `RemoveMemberSpec`, `RemoveMemberDbSpec`, `AcceptLinkByProviderSpec`,
`IdentityLinkerSpec`, `OAuthAcceptSpec`, `LinkPageProvidersSpec`, `RoleAssignmentDbSpec` (root),
`PasswordSwitchLinksSpec`, `PasswordSwitchLinkLockSpec`, `ProviderProofSpec`, `UnlinkLastSpec`, `ContestSignInSwitchSpec`,
`InstallationSignInSpec`.

**Exceptions.** N5 (postponed): the greeting and invitation are sent "From" the inviter. Duplicate
wiki accounts are refused at sign-in, not merged; root or an admin joins them after the preview.

## 15. Sessions

**Rule.** A session carries the account id (`Secured.AccountId`) and the account's session
version (`Secured.AuthVersion`); `Secured.sessionUser` refuses another id or version. A
password or email change, invitation acceptance, "sign out everywhere" and an admin reset bump
`users.auth_version` (`User.BumpAuthVersion`), as does every other credential change. A session
also carries its sign-in time, with an absolute lifetime (1 year) and an idle timeout (1 month).

**A write rests on its proof until it commits.** An account can change hands while a request is under way: its
version is then another. A write to an account's credentials (its password, identities, wiki account, links to a new
address, API tokens) that rests on a proof checked before it (a session, the current password, a mailed link) takes the
account's row lock in the write's own transaction (`users` first, db §7.1) and goes ahead only if the account isn't
deleted and its `auth_version` is the one read with the proof (`User.lockUnchanged`). Otherwise nothing is written, and
no session is issued or gets the new version. So:
- check again in each transaction, not once per request: hashing, a provider's answer or a mail takes seconds;
- a session gets a new version (`AuthVersion ->`) only from the transaction that locked the row, found the session's
  version and raised it;
- a sign-in's session carries the version read with its proof, or read under the lock with the decision, never one read
  again after it. A sign-in by an identity rests on the identity's row, read again under the lock
  (`IdentityLinker.known`); a first one by a verified address on that address (`linkByEmail`);
- root's action on their own account is such a write too: a link to share for it (`ShareLinkService.create`), the
  unlinking with its password link (`UserController.unlinkIdentities`).

**A proof by a provider** (`controllers.ProviderProof`, session key `provider_proof`) stands in for the current
password on one's own profile where the account has none it may use. A sign-in at a provider by an identity of the session's own
account gives it: a normal sign-in, or the profile's "Confirm with …" (`OAuthController.confirm`, which starts only from the
profile, as `/link` does, and changes nothing else). It holds for 10 minutes and for the account's present `auth_version`, so
every credential change ends it. A password sign-in gives none, nor does linking an identity. The save
goes ahead only while that version is unchanged, under the account's row lock, as with any proof.

**Example.** `User.setPasswordHash`, `IdentityLinker.linkOwn` and `linkChosen`, `OAuthController.unlink` and
`setWikiAccount`, `UserService.requestEmailChange`, `ShareLinkService.create`, `ApiTokenService.createOnce` (the proof's version under the lock);
`Secured.sessionUserOf` (used by `ErrorHandler` and `CsrfErrorHandler` too);
`ImageProxyController.viewerKey` keys its cache by name, version and id.

**How it works.** The Play session cookie holds the user name (`"username"`), the account's id
(`"account_id"`) and its `auth_version` (`"auth_version"`). A sign-in stores `issued_at` and
`last_seen` (epoch seconds) and, if "Keep me signed in" (the form's `remember`, checked by
default) was checked, `keep` = 1. `controllers.SessionLifetime` (`wlxjury.session.absoluteDays`
365, `idleDays` 30, `touchMinutes` 5) refuses a session past either limit in
`Secured.sessionUserOf`. `modules.SessionLifetimeFilter` (in `play.filters.enabled` after the
header filters and the allowed hosts, before CSRF) takes an expired session's sign-in keys out of
the request and the browser; upgrades an older cookie without the two times in place (stamps
the account id, version and both times as now if it still resolves: by name at version 0, or by
the account and version it carries; else signs it out) only until the end V80 stored
(`session_upgrade_window.until_at`, 30 days after the migration ran; after it such a cookie is
signed out); refreshes `last_seen` at most every `touchMinutes` (an upgrade or refresh is written only
by a page request or a POST); and writes a kept session's cookie with Max-Age (Play's
`session.maxAge` stays unset: otherwise a browser-session cookie); never on a response a shared
cache may keep. Through the router a kept session is in `cookies(result)`, not
`session(result)`. `users.auth_version` ends every session of an account: `User.endSessionsIn`,
in the caller's transaction (`tx.localTx`; "Sign out everywhere", `POST /logout/everywhere`; root's "End sessions",
`POST /users/:id/sessions/end`), `User.setPasswordHash` (one's own change keeps that browser with
the new version), accepted links and email changes. API tokens survive one's own password
change; `POST /users/tokens/revoke-all` revokes them. Rotating `PLAY_HTTP_SECRET_KEY` ends every
session ([deployment.md](../deployment.md)).

**Guards.** `AccountHandoverSpec` and `IdentityLinkerSpec` (a handover between the proof and the write),
`SecuredSpec`, `AccountReviewFixesSpec` and `AccountReviewFixesDbSpec` (H2: old cookies, re-addressed accounts),
`PasswordStorageSpec`, `ApiTokenPageSpec`, `ProviderProofSpec`. Planned: G7 `SessionConfigSpec` (S3: `maxAge` set,
`httpOnly`, production `secure`).

**Exceptions.** Old cookies without an id resolve by name to version-0 accounts only (upgraded
in place within V80's window); key rotation (P16) ends every session. Without the version check under the lock, on
purpose: "sign out everywhere" and the revocation of API tokens, which a session ended meanwhile still completes: they
only end access and give none. Residual, accepted (register AH1): an admin's or root's action on *another* account,
already under way when their own session ends, completes; root's grant and removal of Root is refused
(`User.setRootLocked` checks the actor's version too).

## 16. Exports

**Rule.** Every export goes through `controllers.Csv`: `Csv.writeRow`/`Csv.write` pass each
cell through `Csv.cell` (numbers as they are, other text through `Csv.text`, which prefixes `'`
to a cell starting, after whitespace, with `= + - @`, tab or CR). Served by
`Csv.download` (`GalleryController.csvStream` calls it). The writer is FastCSV's (#258), configured to
write the bytes scala-csv wrote (`CsvFormatSpec`). An export's visibility is its page's: the
round entries and list line exports (R6a) are the review page's, with no vote-derived column.
Those two exports are meant to be uploaded again as a round's file list, so they are served by
`Csv.uploadDownload` (`Csv.uploadRow`, `Csv.uploadCell`, `Csv.uploadText`): `Csv.text`'s guard, and a
`'` before a text that starts with `'`, so that an upload, which removes one guard `'`
(`RoundListCsv.unguard`), reads every exported text back exactly. Every other export writes a text
starting with `'` as it is, its bytes as before (`CsvFormatSpec`).

**Example.** `Csv.rateRows` (juror names in the header, file titles in rows).

**Guards.** `security.output.ExportsSpec` (G8), `CsvSpec`.

**Exceptions** (`ExportsSpec.Allowed`): `Csv.scala`.

## 17. Outbound requests

**Rule.** Outbound requests go only to configured hosts: Commons (`commons.host`),
`upload.wikimedia.org`, the contest's lists host (set by root). Never fetch a URL taken from a
request. Remote and local paths are parsed strictly; the image proxy rebuilds the file from the
database entry.

**Example.** `LocalImageCacheService` (base `https://upload.wikimedia.org`, Commons thumbnail
paths only; `downloadWithRetry` fetches only from `wiki-base-url`'s scheme, host and port, and an
original only for a url `CommonsFileCheck.isCommonsUrl` accepts, a prefix match: P9; redirects
are never followed); `ImageProxyController.serve` (path → database file, width capped at 3840);
`MwBot.fromHost` in `AppModule.bot`.

**Guards.** `LocalImageCacheServiceSpec` ("a fetch": another host, scheme, port, userinfo,
a redirect, a stored foreign url), `ImageProxyFileCheckSpec`, `LargeViewUrlsSpec`. Planned: G10
`OutboundHostsSpec` (call sites of `singleRequest`, `ws.url`, `MwBot`, `new URL(` match a list;
not done in S6).

**Exceptions.** `MonumentListSource` uses `contest.listsHost` (root-set configuration). The OAuth
providers (`services.oauth`) call `oauth.google.issuer` (its discovery document's endpoints and
keys) and `oauth.wikimedia.baseUrl` only, with `oauth.connectTimeout`/`readTimeout`. The release
tool's `deploy` asks `release_tag_url` (root's `deployment.json`; default GitHub's page of the user
guide at the release's tag, `none` turns it off) once: only a version of numbers and dots goes into
the address, 10 seconds at most, no redirects followed, nothing else sent, and no answer ever stops
a deployment (`scripts/deployment/test_release_script.py`, the tag tests).

## 18. Limits

**Rule.** Authentication attempts and costly per-request work are bounded per address,
account or globally; a new unauthenticated or expensive endpoint gets a limit. The image proxy
serves a stored file only at the widths the pages of either size scheme ask for
(`LocalImageCacheService.servedWidths`), or at one already on disk, which costs no scaling;
another is a 302 to the nearest (P5). Among them is the file itself at its own width, where a tile
links it (`ownWidth`: a JPEG, PNG, GIF or WebP by its name, of known width and height):
downloaded once and cached, never at another width. It is kept and served as it came only if its
first bytes are a JPEG, PNG, GIF or WebP (`LocalImageCacheService.imageType`) and it is no larger
than `wlxjury.thumbs.own-file-max-bytes`; otherwise it is re-encoded as a JPEG. Every image the
proxy serves has the type its first bytes are and `nosniff`; bytes of another type are a 404 (a
file on disk) or not passed on (a download). A file that can carry script (an SVG) is never served
from this origin: only Wikimedia's PNG thumbnail of it (`Image.thumbnailOnly`). Nothing is decoded
whose header declares more than `LocalImageCacheService.MaxDecodePixels` (3840 × 2880), a side over
65,500 or more than `MaxDecodeBytes` decoded (about 44 MB, by its reader's types: a 16-bit image takes
more a pixel) (`withinPixelLimit`: the first image as its reader reads it, a GIF's first frame, not
its logical screen; a WebP's too): a download, a cached file and the file itself before it is kept
as it came, since a file deleted on Commons is decoded from the disk. Every decode runs on the decode
pool, a fill's too, so `wlxjury.thumbs.decoders` bounds them together. A download's body is read to at
most `wlxjury.thumbs.download-max-bytes` (`readInFull`'s `withSizeLimit`), and the file itself is not
asked for where the database's size of it is larger. A refused download is not asked for again until
the file is evicted or the server restarts; the proxy then redirects to Wikimedia, as after any failed
fetch. The database's size of a file is not trusted for memory: a file replaced on Commons may decode
narrower and taller than it says. The decoded size is used: no size is scaled wider than the image as it
decoded (the widths wider are not cached; a request for one is answered at the image's own width, not
cached), and no scaled image has more than `MaxDecodePixels` (4 bytes a pixel, so `MaxDecodeBytes`):
`scale` refuses any other target, the bound `decodeTaskBytes` relies on. A fatal error in a decode fails
its request or its fill's image (`onDecodePool`), never leaving a fill, and the fill lane, waiting. Native memory is not bounded by the heap: a progressive JPEG's coefficients, about 66 MB a
decode at the limit.

**Example.** `PasswordHasher` (at most `bcrypt.maxConcurrent` hash computations at once; a
sign-in waits up to `maxWait`, then 503 `signin.busy`; more than `maxQueued` sign-ins and
sign-ups in flight get 503 at once); `ApiTokenService.MaxActive` (20 tokens per account, checked under the
account's row lock); `ImageProxyController` (`MaxAllowedPx`, `MaxViewers`); the email-change
request (one live link, one per 60 s). Request bodies keep Play's 100 KB, except the round form's
actions, which carry a file list (`RoundSourceController.MaxFormBytes`, 2 MB, through
`SecuredController.withAuthOn`'s `maxBodyBytes` or `parser`; a list of up to 100,000 lines, about 30,000 of them
typed or pasted within the 2 MB). The
body is read before the session is checked, as for every action: such a request needs a valid CSRF
token (the filter runs first) but not a signed-in account, so up to 2 MB is buffered for it. The round form is
multipart (its CSV file, R6a), as is a distributed round's Which files on File rules (its preview POST,
`/admin/rounds/<id>/source/preview`, with the same CSV file, 2026-12-02; the source edit page's form until
it was retired), and `FormFileParser` bounds both before and
while they are read:
- **signed in first:** a multipart body whose signed session names no account, or is past its
  lifetime (`Secured.signedInSession`, from the cookie, no database read), is refused at once with
  the sign-in redirect, its body not read: a signed-out request holds no file in memory;
- **two large ones at once:** at most `FormFileParser.MaxInFlight` (2) multipart bodies larger than the
  form's 2 MB by their `Content-Length`, without a usable one, or with a `Transfer-Encoding` header, are read
  and converted at a time; past them a 503 page (`round.form.busy`), the body not read; the permit is released
  however the read ends. A body declared within 2 MB takes no permit, as a url-encoded form of that size takes
  none, so a save with no file or a small one never waits on uploads (the workflow review's F43); it is read at
  most 2 MB whatever it sends (a larger one, its length lied about, gets the 413), so the small path holds no more
  than a url-encoded form. Every `ErrorHandler.onClientError` page of the round form's save
  (`/admin/rounds/save`: its 400, 413 and 503; not a CSRF refusal or the sign-in redirect) links back to the form
  it came from, only a same-host `/admin/rounds/<id>/rules` or `/admin/rounds/new` `Referer`'s path and query
  (`ErrorHandler.formBack`, §7); the source preview's POST gets the same pages, linking back the same
  `Referer`s, File rules being the page its form is on (`ErrorHandler.isSourcePreviewPost`). *Accepted
  (#258):* a signed-in session of any role can hold both permits by sending two slow large bodies until
  the server's idle timeout; then only large uploads get the 503, nothing else waits on them;
- **per request:** its fields at most 2 MB, its file at most `FormFileParser.MaxFileBytes` (10 MB,
  bytes past that dropped as they stream in, then a 413 whose page says the file is over 10 MB,
  `round.form.file.too.large`, as it does for a body declared over the fields' limit that passes the whole cap
  of about 12 MB; fields over their limit, that a long list goes in a CSV file), in memory, never to disk. The file is converted to the list's text inside the body parser, on
  the blocking pool (not a stream thread), and its bytes dropped: the action gets the text only, and
  a field named as a conversion's (`FormFileParser.ConvertedPrefix`, `upload:`) is dropped from any
  posted body, so only the parser writes those. The decoded text is read in place (no copy for its BOM
  or line endings), and a long list is parsed once per request (`RoundSourceSnapshot.withParseMemo`
  around the action, dropped when it ends), so a request peaks at about the file (10 MB), its
  decoded text (up to 20 MB) and the list's text and lines (up to about the same again), within the
  two permits for large bodies; a small-path body (up to 2 MB, its file too) is converted without a permit;

an uploaded file is parsed by `RoundListCsv`, whose refusals are message keys, never a parser's text (FastCSV's
messages may quote the input: never shown or logged). The bound is FastCSV 4.4.1's single-pass reader
over the 10 MB at most, with explicit limits (1,024 columns, 11 MiB a cell or a row: above what 10 MB
decodes to), an unclosed quote refused (`allowUnclosedQuote(false)`, the library's default being to
read it silently to the end) naming its row, and the reading stopped at the list's 100,000 rows.
scala-csv's reader, used before, re-parsed an open quote's record from its start for each line it
joined (about 10^12 steps for a quote before a million short lines). No line count of the file's own:
valid multi-line cells (a description) may hold many more lines than rows.

**Guards.** `PasswordHasherSpec`, `ApiTokenPageSpec`, `AccountReviewFixesSpec` (L5),
`ImageProxyWidthSpec` (P5), `LocalImageCacheWidthsSpec` (the file itself). Planned: fail2ban on sign-in failures (S4, infra plan).

**Exceptions.** No per-address sign-in throttling in the app (P1; fail2ban, infra plan); no
per-user count of image proxy misses (P5's rate limit: not done). The
in-memory limits assume one app instance (`docs/deployment.md`).

## 19. Dependencies

**Rule.** No unused dependency; versions pinned; a new dependency is used, maintained and
reviewed. Pekko and Pekko HTTP stay in step with scalawiki, whose versions are in its own
`project/Dependencies.scala` (`Library.Pekko`: `PekkoV`, `PekkoHttpV`): bump scalawiki first,
then wlxjury's `PekkoVersion`/`PekkoHttpVersion` in `build.sbt`,
then rerun the image cache specs. Vendored JavaScript is listed with its version (§8).

**Example.** S10 removed `play-pac4j` (nothing used it) and checked the runtime classpath
before and after (`sbt dist`).

**Guards.** Planned: G11, a dependency report at the release gate (report only, decision 3):
not automated yet (no update or vulnerability plugin in `project/plugins.sbt`); see the
release gate in the checklist.

**Exceptions.** `pekko-http` 1.0.1 (deferred to a scalawiki-first bump); the vendored files.

## 20. Deployment configuration

**Rule.** Every setting `ProductionConfigSpec` requires is in the deployed template too
(`wlxjury-infra`'s `production.conf.j2`, later the in-repo `deploy/`); a config change in the
repo names what the server needs in the release notes. HTTPS everywhere, HSTS on HTTPS vhosts,
no directory listings, the maintenance switch tested.

**Example.** `conf/wlxjury/production.conf` (allowed hosts, Secure cookies, Flyway without
baseline or clean); `conf/apache/0002-wlxjury.conf` (HTTPS redirect),
`conf/apache/wlxjury-maintenance.conf`.

**Guards.** `ProductionConfigSpec`; the deploy tool tests in `scripts/deployment/`. Planned:
G14 `ProductionConfigParitySpec` (S8: B5's keys in the infra template), infra
`test_check_vhosts.py` (HSTS).

**Exceptions.** O1: the infra template lacks B5's block; applied by hand before any followups
deploy (register). `useSSL=false` for a local DB (S8).

## 21. Guards

A guard that scans the sources reads those of every module the build lists, through
`security.SourceScan` ([testing practices](../testing/practices.md) §1.8d): `app/` below means all of them.

| Rule | Enforced by | State |
|---|---|---|
| G1 §10 roles: no split of a role value; role form fields allowlisted | `security.access.RoleValuesSpec` | built (S1) |
| G2 §9 every routed action uses a `SecuredController` builder or is listed | `security.access.RouteAuthSpec` | built (S1) |
| G2b §9 every non-public route refuses a request without a session | `security.access.SignedOutSpec` | built (S1) |
| G3 §11 every POST route refused without a token; G3b GET actions with mutating names allowlisted | `security.CsrfCoverageSpec` | planned (S4 was skipped; with the infra plan's fail2ban work, postponed) |
| G4 §1 `createUnsafely(`/`SQL(s"` only in listed files; G4b §3 `MessageDigest`, SHA-1 only in listed files | `security.data.RawSqlSpec` | built (S5) |
| G5 §8 raw HTML sinks in `app/` and `public/javascripts/` only in listed files | `security.output.RawHtmlSinksSpec` | built (S5) |
| G6 §5, §6 security headers on real responses | `security.output.SecurityHeadersSpec` | built (S7) |
| G7 §15 session `maxAge`, `httpOnly`, production `secure` | `security.SessionConfigSpec` | planned (S3 left it) |
| G8 §16 CSV only through `Csv` / `csvStream` | `security.output.ExportsSpec` | built (S5) |
| G9 §13 log calls don't interpolate email, name, password, token, secret | `security.output.LogHygieneSpec` | built (S5) |
| G10 §17 outbound call sites match a list; G10b §7 no `request.host`/`absoluteURL` outside a list | `security.OutboundHostsSpec` | planned (not done in S6) |
| G11 §19 dependency update and vulnerability report at the release gate (a report, not a failure) | sbt/npm task | planned (S10: no plugin yet) |
| G12 §2, §4 no secret-shaped literal, `MYSQL_PWD` or `--password=` in tracked files | `security.NoSecretsSpec` or infra's `check-no-secrets.sh` | planned (infra plan) |
| G13 §12 no exception text in responses or user-visible persisted fields | `security.output.ErrorTextSpec` | built (S5) |
| G14 §20 B5's keys in the deployed config template | `deployment.ProductionConfigParitySpec` | planned (S8, infra plan) |
| §7.2 of db practices: raw structural writes listed with their lock | `security.data.StructuralWritesSpec` | built |
| §5.2 of db practices: `DBSession` parameters defaulting to an auto session, and implicit providers of one, within each file's allowances (which only shrink) | `security.data.SessionDefaultsSpec` | built |
| §22 juror confidentiality, file authors, conflicts of interest | `OwnVotesSpec`, `LargeImageSpec`, `CoiAuthorizationSpec` | built |
| §22 dumps anonymised, never committed | review | planned: none (a scan for dump-shaped files in tracked paths is possible) |

Each planned guard lands with the batch named; until then the checklist line is the check.
*Source:* the security practices plan (`98a8a79e:docs/plans/2026-11-02-security-practices.md`,
"Guard specs to add"), deleted after this table.

## 22. Privacy

**Rule: personal data.** The app holds jurors' and organizers' emails, names, wiki accounts,
password hashes, votes, comments and, in the one sign-in failure line that has one
(`oauth_choose_proof_failed`, operations §1.3), a client address. Collect only what a feature
needs; never put personal data in a log line (§13), a URL, a shared cache or a test fixture taken
from production. **A screen profile** (`screen_profile`, V128) is two coarse values a juror's
gallery reports by script, a density class (1, 2 or 3) and a width bucket (phone, laptop or
large): not a fingerprint, no exact sizes, stored for the account itself only
(`ScreenProfileController.report`) and read only to prefetch the thumbnail sizes it needs; a
retirement, and so an account join for the joined account, deletes it (`AccountRetirement.retireIn`).
**Emails** are shown to the account itself and on the contest's users page,
which is for admins and root only (`UserController.users`, `User.ADMIN_ROLES`). **Names** of a
round's jurors (the galleries' juror menu, `User.findRoundJurorsToView` read by `views.NavbarFacts.load`;
exports, §16) go to those who may see the round's organizer views, `User.canViewOrgInfo`: root
and the contest's admins and organizers, never a juror.

**Rule: no personal data in the repository.** Files, commit messages and identities carry no
names, account names, personal addresses, home folders or local paths of a checkout or a
worktree; tests use neutral samples. `scripts/check-private-strings.py` refuses the strings on a
list kept outside the repository (the hooks, and CI's `private-strings` job with the
`PRIVATE_STRINGS` secret; CONTRIBUTING.md, "Private strings"). The list doesn't cover every name,
so reviews look for others too.

**Rule: juror confidentiality.** A juror sees only their own votes. Other jurors' votes, the
all-jurors views and the juror list are for `canViewOrgInfo`, and only of jurors of that round
(`GalleryService.viewerRounds` / `mayViewRound` / `viewAs`, otherwise 404; §9). File authors are shown under the same condition (`GalleryController`'s `showAuthor`,
`large.scala.html`; the large view's JSON leaves out the author and the description, which may
name them, `LargeViewController.showFile`). The legacy `jury_org_view` column, which once let a
round's jurors see these, is ignored (no form ever set it; dropped by the multi-role contract
migration). Judging is still not anonymous: a file's Commons page, which the large view links
to, names its author. *Why:* votes and authors are the organizers' information.

**Rule: a juror of an open round sees only their own votes there, whatever their role.** An admin, organizer or root
who is a juror of a round sees only their own votes in it while it is open (`GalleryService.othersVotesVisible`,
`ownVotesOnlyRounds`; open by `Round.openCond`); once it is closed, its results as any admin. **An admin or root who
judges an open round administers it as one who does not (the maintainer's decision of 2026-12-10):** it changes the
round's source and filters (File rules' Which files, the source preview and its apply,
`RoundSourcePreviewController.mayEditSource`), its jurors per file (`RoundQuorumController`), its vote type and highest
rate (`RoundService.saveRating`), and disqualifies or requalifies its files (`RoundConflictsHandler.refusal` asks no
own-votes question at the press, at the job's "pause" or on Retry; the round form's tick, `RoundEditState.excludeCoi`);
it sees, cancels and retries those jobs (`JobHandler.mayManage` keeps its default for `round_membership`,
`round_rebalance`, `round_conflicts` and `round_source_preview`; the Rounds page asks `JobController.managed`, the
same rule with `Secured.realAdminOf` read once per contest, and draws the buttons for every viewer it admits); and it
reads the round's change log on Statistics
(`RoundController.roundStat` shows it to whoever administers the round, `Secured.administersRound`, as the user in the
round's contest). Adding a juror, resuming one and reassigning a juror's files were never refused to such an admin
(the maintainer, 2026-12-08): a contest's only admin, who also judges, must be able to administer it. Abandon stays
root's alone. What these flows show is each juror's progress and the files and counts a change touches (files given,
rated, unrated, voted, set aside, and their sums in previews, messages, job statuses and change-log entries), not how a
juror voted. The aggregates it sees as any admin, a cut's figures and the jurors per file's effect on the scores, are
below; the source preview's tiles and counts count open tasks and cast votes (`VoteJdbc.taskCounts`, `castCount`),
cast or not. An account that is itself an eligible receiver (root or a series' admin with a jury membership) also
learns which files a juror has not voted on when it reassigns them to itself. Organizers and jurors gain nothing by
it. Before 2026-12-10 the four changes were refused with `round.own.votes.changes` (removed) and
`round.rates.locked.own.votes` (removed); a conflicts job that an earlier version failed at its pause keeps
`job.error.coi.own.votes`, whose text now says who may retry it while it is failed and what a cancel leaves to do. `OwnVotesJurorChangesSpec` compares, page by page, what a
judging admin and a judging root are shown and answered with an admin who does not judge the round, area by area;
negative tests for organizers, jurors, another contest's admin, an inactive membership and the signed out:
`RoundQuorumAuthorizationSpec`, `RoundSourcePreviewSpec`, `RoundSourceApplySpec`, `RoundFilesDisqualifiedSpec`,
`CoiAuthorizationSpec`, `RoundRulesPageSpec`, `RoundsJobManageSpec`. *Why:* administering a round is the admin's work;
the votes are the jurors' and stay hidden from a juror while the round is open.

**What such a viewer still sees.** Not the round's galleries of all jurors or of another juror, other jurors' votes in
the large view, the statistics' table by vote (other jurors' selections, rejections, lists and totals, and the
comments report's link to all of them), Jurors and voting's columns of others' votes
(`RoundReviewController.JurorsReading.others`), the cut control's link to the previous open round's rating view, nor,
for one who does not administer the round (an organizer who judges it), a source preview's page, the review page's
latest-change line and the lines tab's link back to the preview, whose counts are every juror's votes
(`RoundSourcePreviewController.mayOpenPreview`, `othersVotesSeen`; `security.access.SeriesReachGuardSpec` lists every place
that applies the rule). An admin or root who judges the round opens the preview page as its administrator: its tiles
count the round's voted and unvoted files and tasks per file, not whose votes they are. A preview's proposed file list
is not behind the rule (the maintainer, 2026-12-08): its lines, its counts and its CSV hold no vote of the round, so
they follow Matching files' own access (`RoundReviewController.mayOpen`), without the link back to the preview for those
it is hidden from. A list version's dispositions and reasons are decided without any vote, of this round or of
another: a list takes no previous rounds (`RoundService.sourceRefusal`) and its step asks the round's filters with no
votes. A change that lets a list take previous rounds, or passes votes to that step, makes this a new question
([Matching files' plan](../plans/2026-12-05-matching-files.md), "As built: part 3").

**Aggregates of the votes are shown to a judging admin as to any admin (the maintainer's decisions of 2026-12-10).**
A cut's figures from its previous rounds (the cut picker's "score ≥ X", a yes/no source's counts by vote, its vote
filters' counts, a change-log entry's reasons for a candidate cut and a round's stored threshold, `prevMinAvgRate`)
and the jurors per file preview's effect on the scores ("N files' averages rise / M fall", `Plan.trimmedScored` /
`filledScored`) are shown to the round's admins and root also while they judge the open round they come from. Over
the usual group of files they don't tell which files they concern. They don't always keep a file anonymous: where a
figure covers one file the viewer can tell apart (a tie place of one file, a group of one file with equal vote
counts), it gives that file's aggregate result, and in a yes/no round with two jurors per file a juror who knows their
own vote can infer the other's. That limit is accepted: it is highly theoretical, since rating rounds have hundreds of
files until the final and the final has no next round; a shared sense of the range may even help jurors. Shown the same way every time, they
don't confuse an admin or juror with a page that shows a figure on one occasion and not on another. And an admin who
wanted the numbers could more easily use a second account than probe rare cases. (The review of #372; the commits
that hid them were reverted.) Only the rating view behind the cut control's link stays behind the rule
(`withCutLinks`).

Jurors don't open the contest files page, its large view or its region and country menus: all
four take `contestPermission(User.ADMIN_ROLES ++ User.ORG_COM_ROLES, …)`, the set of
`User.canViewContestFiles` (the maintainer's decision of 2026-11-14, which reverses D9 of
2026-11-13). A juror browses only within their round. The monument page
(`MonumentController.context`) counts files only for an active member of the contest
(`Secured.inContest`) whose role sees galleries, the contest's count only for
`canViewContestFiles`, and a round's only where `mayViewRound` allows: a juror's round count and
the gallery it links come from their own vote rows only, never `round_image` totals or others'
rows. A round list's monument filter (`RoundList.monument`, `monument=`) only narrows a list the
viewer may already see, after `viewAs`; its value is bound in every statement, never put into the
SQL text (`ContestFilesMonumentSpec`, `MonumentControllerSpec`, `RoundListMonumentSpec`).

A round list's author filter (`RoundList.author`, `author=`) is kept only for
`User.canViewAuthors` in the round's own contest (`RoundList.authorParam`, called by
`RoundList.of` with the user as `Secured.inContest` gives it; `LargeViewController.rateByPageId`
passes the session user, whose roles may be another contest's: the check then fails closed and the
author is dropped, and only jurors vote anyway): for anyone else it is dropped
without an error, as the contest files page drops it, so no list a juror sees carries, echoes or
shows an author (the page's echoes of the request's own URL, such as `returnTo`, repeat what was
sent). It too only narrows a list after `viewAs`, and the author is bound in every statement
(`RoundListAuthorSpec`, `RoundAuthorFilterSpec`, `AuthorsSpec`).

**Rule: conflicts of interest and lobbying.** The tool shows a round's jurors and votes only
under the rules above, never to a participant without a role in the contest, so an author can't
find and lobby a juror through it. Files by a contest member or root (`CoiMembers`: the file's
author matched to their wiki accounts) are left out of that contest's rounds when the round's
conflict-of-interest option is on. The matches, with whose they are, are listed to the contest's
organizers and admins on the contest files page (`CoiAuthorizationSpec`); taking them out of a
round from the round form or its Disqualified tab is admin-only, and runs as a `round_conflicts` job. Each
disqualified file is a `dq` row (code `coi`, the member as its detail) with an event in `round_image_event`; the `coi`
logger has the actions by ids and counts, and each disqualify's files with the member each matched (`coi_matched`:
page id, account id, role code), the only record of who a file matched once it is requalified. *Why:* a juror judging a member's file, or a
participant knowing whom to approach, undermines the result.

**Rule: dumps are anonymised at once.** A production dump lives outside every repository, is
restored only into an isolated database and anonymised there right after the restore
(`bench/scripts/anonymise.sql`: synthetic emails, names and passwords, same shapes); never commit
a dump, a restored or derived copy, or query output with personal data, and never put one under
`data/cache` (performance §2.7). *Why:* a committed copy can't be recalled.

**Guards.** `OwnVotesSpec`, `CoiAuthorizationSpec`, `security.output.LogHygieneSpec` (§13); dumps:
review only.

**Exceptions.** `scripts/run-with-prod-dump.sh` restores a production dump into a local
container without anonymising it (the dump stays in `${XDG_CACHE_HOME:-~/.cache}/wlxjury`,
mode 700; the app runs with mail mocked), for a developer's own check against real data: a
triage item (anonymise after the restore, or retire the script). The production dump in the benchmark work folder (register P10) waits for the
user's agreement to delete. *Source:* user, 2026-11-03 (docs phase); `bench/README.md` §1
"Personal data".
