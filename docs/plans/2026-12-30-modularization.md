# Modules of the application, and passwords that can be switched off (2026-12-30)

**State:** design approved by the maintainer (2026-12-30), with one change (§9, decision 2). M0 is merged (#670), and
P1 (#672, #683) and P2 (#688). M1 is merged ([plan](2026-12-31-core-module-plan.md), #690, #691, #692). M2 `services` is merged ([plan](2026-12-31-services-module-plan.md), #693, #694, #695). M3 `web-auth` is merged ([plan](2026-12-31-web-auth-module-plan.md), #696, #697, #698). M4 `api` and `graphql` is merged ([plan](2026-12-31-api-modules-plan.md), #699, #700, #701). The step for the tests, `module-tests`, is merged ([plan](2026-12-31-module-tests-plan.md), #702, #703, #704): the guards read every module's tests, and the specs of `core` and `services` are in `core/test/` and `services/test/`. M5 `web` is merged ([plan](2026-12-31-web-module-plan.md), #705, #706, #707). M6 `accounts` ([plan](2027-01-01-accounts-modules-plan.md)) has its interfaces (#710) and the mail switch (#711) merged; its modules `accounts-password` and `accounts-email` are its last pull request, and the last of track M.

## 1. Why, and what is decided

The maintainer wants the application in modules, so that sign-in by password, email and Google, the two APIs, the
server-rendered pages and the database access can each be changed, left unused or (the pages) replaced on their own.

Decided (the maintainer, 2026-12-30):

- **sbt modules, one application.** One repository, one release ZIP, one process.
- **Our own server stays supported in full,** beside a possible installation on Toolforge. Toolforge can be
  unreliable: by the maintainer's account a PHP vulnerability took it down for weeks, services without PHP included.
- **Passwords are not dropped yet,** but can be switched off gradually: **on or off for each contest, and on or off
  for the whole installation.** Stages between on and off (no new passwords, only for accounts without a linked
  sign-in) were proposed and refused as complex and confusing.

**Goals:** boundaries the compiler enforces; an installation without passwords, typed-in emails and Google by
configuration alone; an API that doesn't pull in the pages; each step useful if the next one never comes.

**Non-goals:** separate services; a separate build per installation; a single-page application; a rewrite of the
queries; moving to Scala 3 (#608, its own work).

**What would make it a failure:** a permission or visibility rule that changes on the way; a security guard that no
longer sees the code it guards; a long-lived branch; a juror locked out by a switch nobody was warned about.

## 2. Today

An import scan (approximate: it reads names, not the compiler's symbols) of the 536 Scala and Twirl files of `app/`:

- 295 of them are in one dependency cycle, across `db`, `services`, `controllers`, `views`, `org.intracer.wmua`,
  `api` and `graphql`. No module can be cut out as it stands.
- 89 references point the wrong way, with the order domain and `db`, `services`, `controllers` and `views`, the APIs,
  the wiring:

| References | From → to | What they are |
|---|---|---|
| 37 | `controllers`, `api`, `graphql` → `modules` | the execution contexts and `RequestTiming`; they only need to move down |
| 31 | `services` → `controllers`, `views`, `modules` | 14 are `Secured`, mostly `logValue` and `newReference`; the others are values defined in a controller's file (`EditRound`, `RoundStat`, `Greeting`, `RoundList`, `Style`) |
| 19 | `db`, `org.intracer.wmua` → `services`, `controllers` | `PasswordHasher`, `WikiTitle`, `StoredAuthors`, `RoundLineage`, job kinds, `Theme`, `Style`, `FeatureFlag`, `TileLoading`, `Greeting` |
| 2 | `controllers` → `graphql` | `ImageCursor` |

- `Secured` both decides who may do what and renders the refusal pages, and it uses `GalleryController`,
  `RoundList` and `SeriesController`. The APIs need its decisions only.
- 29 files under `services` and 2 domain classes (`Comment`, `CriteriaRate`) hold SQL of their own.
- Email or full name is used in 60 files, passwords in 29.
- 39 tests, scripts and build files name `app/` by path, 13 of them security specs.

## 3. Approaches

| | Gives | Costs |
|---|---|---|
| A. Packages with a check on their imports | the cheapest; no build change | nothing can be left out of a classpath; the boundary is a rule beside the compiler |
| **B. sbt modules, one application (chosen)** | the compiler enforces the boundary; a module's libraries are its own | build work: the shared compile cache, the warts, coverage, the path-based guards |
| C. Separate services | separate deploys | permissions, votes and rounds share transactions; several deployments for one team |

## 4. The modules

An arrow means "depends on":

```
root (wiring, configuration, the /api mount)
 ├─→ accounts-password ───────────┐
 ├─→ accounts-email ──────────────┤
 ├─→ graphql ─→ api ─→ web-auth ──┼─→ services ─→ core
 └─→ web ───────────→ web-auth    │
      └─→ flow
```

| Module | Holds | Must not contain |
|---|---|---|
| `core` | `ua.org.wikimedia.wlx.jury`, `db`, the values stored in a row (`Theme`, `Style`'s value, `FeatureFlag`, `TileLoading`, `Greeting`), `WikiTitle`, job kinds; a password hash only as a stored text | requests, pages, HTTP clients, bcrypt |
| `services` | the business rules, jobs, imports, the gallery's query values (`ListOrder`, `VoteFilter`, `ImageCursor`, `RoundQuery`), the account, invitation and link rules, the Wikimedia provider, and the interfaces `Passwords`, `Mailer` and `OAuthProvider` | `Request`, `Result`, templates, reverse routes |
| `web-auth` | the session and its lifetime, the permission decisions of `Secured`, the page's colour set (the contest switch moves it), the execution contexts, request timing; the CSRF module stays in the root (M3's decision 4) | templates, routes, Play's filters |
| `api` | Tapir's REST endpoints, `ApiAuth`, `CallerRoutes`; `ApiRouter`, which mounts them, is the root's | pages, Sangria |
| `graphql` | Sangria and the schema | pages, Tapir |
| `web` | the Twirl pages, their controllers and routes, `Secured`'s action builders with the refusal pages | SQL |
| `accounts-password` | `Passwords` implemented: bcrypt and its turns, the check of a stored hash, the legacy ones included. The retirement of these stays where it was: its SQL in `core`, its timer in the root (M6's decision 5) | pages, routes |
| `accounts-email` | `SendMail` (the `Mailer` above) by SMTP, and the Google provider | pages, routes |

The two account modules are **thin on purpose**. They hold the mechanism and its libraries; the pages stay in `web`,
which shows a sign-in form, a mail box or a Google button only when its mechanism is there and offered. Moving the
pages and the account rules too would mean splitting `User`, `UserService`, `UserController` and `LoginController`
by sign-in method, several times the work, for code that is mostly shared between the methods. With a module unbound:

- without `accounts-password`, `Passwords` answers "off" to everything, as the installation's switch does (§5);
- without `accounts-email`, no mail is offered or sent. Notices in the tool and shared links need none and go on.

Rules for all of them:

- **Packages keep their names.** (But `org.intracer.wmua`, which becomes `ua.org.wikimedia.wlx.jury` before M1; the
  maintainer, 2026-12-31.) A file moves to another folder and nothing else, so git follows it, an open PR
  merges, and imports stay.
- **Sources are in `<module>/app/`,** with the tests' guards reading every module the build lists
  (`security.SourceScan`, M0): a guard's allowlist names `app/…` whichever module holds the file.
- **One schema.** The migrations stay together (in `conf/` until a second program uses `core`: M1's decision 1) with one Flyway history, whatever an installation uses.
  `users.email` is nullable since V67, so an installation without emails needs no other schema. `users.fullname` is
  not null: there it holds the wiki username. Moving emails to a table of their own is possible later and not
  needed for the modules.
- **SQL in services** is allowed at first and moves to `core` when its file is worked on. ScalikeJDBC stays.
- **Routes.** Play generates `controllers.routes` in the project that owns a routes file, so two modules with
  controllers in the package `controllers` can't each have one. All of today's routes go to `web` in one file; the
  root's `conf/routes` only mounts `/api` and then `web`'s router, in that order, since `web` ends with a catch-all.
  `services` built links from reverse routes in `UserService` and `CutPicker`. The mails' are now an interface
  (`services.AccountLinks`), implemented beside the routes; the cut's are the controllers' (M2's decision 4). Done so in M5: `web/conf/web.routes`, included as `web.Routes`.
- **`ApiRouter` moves to the root,** since it takes both `Api` and `GraphQLController`. `ApiRouterGuardSpec` keeps its
  assertions.
- **All modules are in the one ZIP.** What an installation offers is configuration (§5, §6), not another build.

### What it does and doesn't do for Vue

A module of Twirl pages doesn't make Vue easier by itself. What does is that a rule is in a service that returns
values, which a page and an API can both call. M2 moved only what `services` itself needed; a rule that is still
in a controller moves when an API or a component needs it ([M2's plan](2026-12-31-services-module-plan.md), decision 2). The decision of 2026-11-24 stands: components inside Twirl pages, no single-page
application ([UI approach](../investigations/2026-11-24-ui-approach.md) §8). The framework is Vue (§9).

### The shared monuments and images module

Not a step of this plan. The research on one database for the contests' programs (2026-12-28, in the scalawiki
repository) recommends the same rules first, then shared Scala 3 code, and a shared database only once there is a
second reader. The gallery joins `monument` with photos and votes, so the jury keeps a local table in any case.
Shared code can be used here after the Scala 3 port. What this plan does for it: `MonumentJdbc` depends on no other
file of the application already, and `core` gives the monument and image types a place without web code.

## 5. Switching passwords off

Two switches, each on or off:

| Switch | Where | Who changes it | Default |
|---|---|---|---|
| the installation's | `wlxjury.auth.passwords = on \| off` in the configuration | the operator, with a restart | on |
| a contest's | the contest's settings, a column of `contest_jury` | root, and the contest's admins | on |

**One question decides everything:** may this account use a password?

- The installation's switch is off: **no**, whatever the contests say.
- It is on: **yes, if at least one contest the account is an active member of, or is being invited to, has passwords
  on.** An account in no contest (root, for one) follows the installation's switch.

| The account's contests | Installation on | Installation off |
|---|---|---|
| all on | yes | no |
| some on, some off | yes | no |
| all off | no | no |
| none | yes | no |

The same answer holds for signing in, setting a first password, changing it, a reset and an admin's **Set
password**. So one contest never takes away the password somebody needs in another, and there is no third state.

What follows from the "some on, some off" row: a contest that is off can still be entered by a member who signed in
with a password they have through another contest. The maintainer chose this over the stricter reading (§9).

**Going gradually:** switch a contest off when its people have linked a sign-in, begin new contests off, then switch
off the old ones, whose members would otherwise keep their passwords through them. Last, the installation.

**Rules**

1. **Both switches can be undone.** Switching off changes and deletes no hash; switching on again, the old password
   signs in. The installation's switch is also the way in when a provider is down. Deleting the hashes is a later
   decision of its own.
2. **Warned before, not locked out after.** The contest's switch names, before it is saved, how many active members
   would be left with no way to sign in (no linked sign-in offered on this host, no password through another
   contest), with the list for those who may see it. The installation's count is on a page of root's and logged at
   start, as a number. Neither refuses.
3. **Off needs another way in:** with no provider offered, a contest can't be switched off, and the installation
   doesn't start with `off`. An unknown value of the setting fails the start too.
4. **The sign-in form** is shown while the installation's switch is on, since it can't know who is about to sign in.
   A password that may not be used is refused with the words of a wrong one, and the page always names the other
   ways, so it doesn't tell which account is in which contest.
5. **Sessions go on.** A switch ends no session.
6. **A change of a contest's switch** is recorded in the contest's change log.

**What must be there first: an invitation accepted with a provider.** Today a Google or Wikimedia sign-in accepts an
invitation only if its verified address is the invited one; an invitee with another address can only set a password.
New: the invitation's page starts a provider sign-in, and the link is the proof, as it is for setting a password.

- The flow keeps the link's hash, never the link; the link is checked again and used up under the account's row
  lock; an identity that belongs, or ever belonged, to another account is refused; `applyProof`'s effects (sessions
  ended, tokens revoked, other identities unlinked) stay.
- **What the link proves stays as today:** a mailed link proves the invited address, whatever address the provider
  has; a shared link doesn't (`emailProven = !link.shared`). `applyProof` marks the address verified for every
  proof without a password, so it has to follow `emailProven` there too.
- **A password the account already had is cleared** by such an acceptance, as setting a new one replaces it today.
  Otherwise a former holder's password would work again once a switch goes back on. This is not a switch, so rule 1
  isn't broken.
- A shared link to an account without an email stays refused while Wikimedia sign-in is offered: it signs in by its
  wiki account.

**The trust rule stays as it is.** `password.isEmpty` lets an account take an access role directly
(`User.mayTakeAccessRole`), and it goes on doing so for somebody who came by a shared link and a provider: they need
not confirm their address first (the maintainer, 2026-12-30). So:

| Account | May take an access role directly |
|---|---|
| root, or a verified email | yes, as today |
| no password: never used, a Wikimedia sign-in only, or claimed by a shared link and a provider | yes, as today's rule says |
| a password (usable or switched off) and an unverified email | no, as today: by an invitation |

A switched-off password still counts as one here, so a switch never changes who may take a role.

**The risk accepted with it:** another contest's admin who adds a person by an address nobody proved may give the role
to whoever used the shared link, not to the address's owner. P1 adds it to the security register and to secure-coding
§14's residual risks.

**Other places that ask for a password:** the current password for an own email change (a provider sign-in of the last
few minutes instead, where the account may use none), and `/setup` for the first root (its token, then a provider
sign-in that is linked; until that is built, a new installation starts with passwords on).

## 6. An installation on Toolforge

A second setting refuses what the platform's terms don't allow, so that a mistake doesn't start:

```
wlxjury.auth.mode = full           # full | wikimedia
```

`wikimedia` requires `wlxjury.auth.passwords = off` and refuses to start with Google or a mailer configured. What it changes is
in the [Wikimedia Cloud investigation](../investigations/2026-11-04-wikimedia-cloud.md) §4 and §7: people are
added by wiki username, no email or typed-in name is asked for or stored. Its terms allow names and emails that come
from OAuth; we would still store no email.

Before a pilot there: the investigation's questions to its administrators, and the connection pool (idle
connections are not permitted, and we keep 10 to 30).

**The own server depends on nothing on Toolforge:** a shared database there, if it ever comes, is imported from into
local tables, never read while serving a page.

## 7. Steps

Two tracks, independent of each other. A row is one PR or a few; each leaves `master` releasable.

**Track M, the modules**

| Step | What | Done when |
|---|---|---|
| M0 `source-roots` ([plan](2026-12-30-source-roots-plan.md)) | One list of the source folders of all modules, given to the tests by the build; the path-based guards read it. A guard that finds no file in a listed folder fails | the 39 files, and what reads `conf/routes`, are gone through; a planted violation in `flow` is found by each guard that applies to it |
| M1 `core` ([plan](2026-12-31-core-module-plan.md)) | Cut the 19 references of `db` and the domain; move both; the migrations stay in `conf/` | `core/compile` passes without Play's server on its classpath |
| M2 `services` ([plan](2026-12-31-services-module-plan.md)) | Cut the 31 references; the values out of the controllers' files, `ImageCursor` down; move | no `play.api.mvc` in the module |
| M3 `web-auth` ([plan](2026-12-31-web-auth-module-plan.md)) | Split `Secured`: decisions that return a value, and the builders that render. No rule changes | `RouteAuthSpec` and the negative tests pass unchanged, `SeriesReachGuardSpec` with its entry of `Secured.scala` divided between the two files |
| M4 `api`, `graphql` ([plan](2026-12-31-api-modules-plan.md)) | Move both; Sangria and Tapir become their modules' libraries | neither has `views` on its classpath; `ApiRouter` is in the root |
| `module-tests` ([plan](2026-12-31-module-tests-plan.md)) | The test harness divided; the specs that need nothing of the root move to their modules. A plan and a trial of its own | the same number of examples; a full run no slower |
| M5 `web` ([plan](2026-12-31-web-module-plan.md)) | The Twirl pages and controllers leave the root | the root holds wiring, configuration and the `/api` mount |
| M6 `accounts` ([plan](2027-01-01-accounts-modules-plan.md)) | `accounts-password` and `accounts-email` split off. Their interfaces are made in M1 (the hash check leaves `User`) and M2 (`Mailer`, which is `services.SendMail`) | the application starts with neither bound, and offers Wikimedia sign-in and shared links |

M0's result: a violation planted in `flow` was found by each of `RawSqlSpec`, `LogHygieneSpec`, `ErrorTextSpec`,
`ExportsSpec`, `RawHtmlSinksSpec` and `AnonymousBotsSpec`, and `flow` itself had no hit in any guard.

M1 took care of two of M0's findings (`security.data.CoreModuleSpec`, `testkit.AppClasses`): `ci.yml`'s list of
paths that decides whether a PR runs `QueryPlanSpec` started at `app/db/`, so after the move it would have skipped
those runs without a word; `MapperColumnsSpec` read the compiled classes of one place only, so it wouldn't have seen
mappers in another module. For the step that moves the templates:
`scripts/deployment/test_release_script.py` and `javascript-test/theme-switch.test.js` each read one of them by path.

M5 took care of what read the routes and the templates by path: the guards read every routes file through
`SourceScan.routes`, and `flow.ViewScan`, the release script's test and Jest's read `web/app/views`. What may stay in
the root's `app/` is a list (`security.access.WebModuleSpec`).

M3 is the one with the most risk.

**Track P, passwords,** in today's packages:

| Step | What |
|---|---|
| P1 `provider-invitation` ([plan](2026-12-30-provider-invitation-plan.md)) | an invitation or shared link accepted with a provider; a security review of its own |
| P2 `password-switches` ([plan](2026-12-30-password-switches-plan.md)) | the two switches, the one question everywhere a password is used, the counts, the current password's replacement |
| P3 `setup-by-provider` | the first root without a password |
| P4 `wikimedia-mode` | §6's setting; only if a pilot is decided |

P1's state: merged (#672), with a follow-up for accounts that change hands during a request (#683). This plan had missed two things. A link's use
belongs in the account change log, so a link accepted with a provider has an entry there too. And "no password" no
longer means "nobody's account": the rules that took it so now ask `User.unclaimed`, or `User.rootUnproven` for
root, and P2, which makes such accounts common, has to check every new rule for it.

P2's state: merged (#688, V133), with what P1 left on the own profile: a holder without a usable
password confirms with a linked Google or Wikimedia account in place of the current password, and unlinking the last way in is
warned of. "Is being invited to" (§5) means a live invitation that would give a role. Both switches are on: when a
contest or the installation is switched off is decided from the counts, once a provider is configured and tried.

**Order:** P1 and M0 can start now, in parallel. P1 is useful alone: invitees with another address no longer need a
password. P1 and P2 come before M6, so that the code that moves is final. When a contest or the installation is
switched off is decided each time from the counts.

**The build, in each M step:** the shared compile cache's keys, the warts, coverage, formatting,
`BuildIdentity.SourcePaths` (or a change in a module wouldn't mark a build as dirty), Docker's layer of our own
jars. `flow` is the model for each. The tests stayed in the root until `module-tests`, between M4 and M5; a spec now goes to the lowest module that
compiles it (testing practices §1.8e).

**Beside the Scala 3 port (#608):** the port changes lines, these steps move files, and git merges the two if a move
changes nothing else. Neither waits for the other; an M step is merged into the port's branch right after it lands.

## 8. Tests

- M steps change no behaviour: the suite passes with moved files and changed imports only. A changed assertion is
  a finding.
- P2: §5's table of contests and switches, for sign-in, the first password, a change, a reset and Set password; an
  inactive membership and a pending invitation; a retired legacy hash, which a link may replace where passwords are
  allowed.
- P2: on again after off, the old password signs in; a refused password looks like a wrong one.
- P2: the contest's switch by an admin of another contest, an organizer, a juror, an inactive admin, signed out.
- P1: each row of the trust table, for a direct role and for linking a second sign-in; a password switched off is
  still in the last row.
- P1: a mailed and a shared link, each with the invited and with another address; an account with an old password.
- P1: another account's identity, an unlinked one, a used, expired and revoked link, a link used twice at once, an
  account in a join.
- Start: an unknown value, `off` without a provider, `wikimedia` with a mailer or Google.

Secure-coding §3 and §14, the register and [oauth.md](../oauth.md) are updated in the PRs that change them.

## 9. Decisions (the maintainer, 2026-12-30)

1. **A person in two contests, one on and one off,** may enter the one that is off with their password. To be strict,
   switch the old contests off too.
2. **Direct roles:** an account with only a verified wiki account may take one. **One that came by a shared link and a
   provider may too, without confirming its email first** (the design had proposed to ask for it).
3. **A contest's switch** is changed by root and the contest's admins; the installation's by the operator.
4. **Vue** for the new interactive components, as in the other programs. This settles the choice left open on
   2026-11-24. Nothing in this plan waits for it.

Nothing is open. The accounts that have a password and an unverified email keep today's rule, since decision 2 was
asked about provider sign-ins.
