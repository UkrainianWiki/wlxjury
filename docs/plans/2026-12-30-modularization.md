# Modules of the application, and passwords that can be switched off (2026-12-30)

**State:** design, waiting for the maintainer's approval (§9 has the open questions). Nothing is built.

## 1. Why, and what is decided

The maintainer wants the application in modules, so that sign-in by password, email and Google, the two APIs, the
server-rendered pages and the database access can each be changed, left unused or (the pages) replaced on their own.

Decided (the maintainer, 2026-12-30):

- **sbt modules, one application.** One repository, one release ZIP, one process.
- **Our own server stays supported in full,** beside a possible installation on Toolforge. Toolforge can be
  unreliable: by the maintainer's account a PHP vulnerability took it down for weeks, services without PHP included.
- **Passwords are not dropped yet,** but can be switched off gradually.

**Goals:** boundaries the compiler enforces; an installation without passwords, typed-in emails and Google by
configuration alone; an API that doesn't pull in the pages; each step useful if the next one never comes.

**Non-goals:** separate services; a separate build per installation; a single-page application; a rewrite of the
queries; moving to Scala 3 (#608, its own work).

**What would make it a failure:** a permission or visibility rule that changes on the way; a security guard that no
longer sees the code it guards; a long-lived branch; a juror locked out by a stage they weren't warned of.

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
root (wiring, configuration, conf/routes)
 ├─→ accounts-password ─┐
 ├─→ accounts-email ────┼─→ web ─┐
 ├─→ graphql ─→ api ─────────────┼─→ web-auth ─→ services ─→ core
 └─→ flow ←── web
```

| Module | Holds | Must not contain |
|---|---|---|
| `core` | `org.intracer.wmua`, `db`, all Flyway migrations, the values stored in a row (`Theme`, `Style`'s value, `FeatureFlag`, `TileLoading`, `Greeting`), `WikiTitle`, job kinds | requests, pages, HTTP clients |
| `services` | the business rules, jobs, imports, the gallery's query values (`ListOrder`, `VoteFilter`, `RoundList`, `ImageCursor`), the account rules and the Wikimedia provider | `Request`, `Result`, templates |
| `web-auth` | the session, the permission decisions of `Secured`, CSRF helpers, the execution contexts, request timing | templates |
| `api` | Tapir's REST endpoints, `ApiAuth`, `ApiRouter` | pages, Sangria |
| `graphql` | Sangria and the schema | pages |
| `web` | the Twirl pages and their controllers, `Secured`'s action builders with the refusal pages | SQL |
| `accounts-password` | the sign-in form's password part, the set-password pages, `PasswordHasher`, the legacy hashes' retirement | |
| `accounts-email` | mail (`SendMail`), invitations and resets by mail, email change, the Google provider | |

Rules for all of them:

- **Packages keep their names.** A file moves to another folder and nothing else, so git follows it, an open PR
  merges, and imports stay.
- **One schema.** The migrations stay together in `core` with one Flyway history, whatever an installation uses.
  `users.email` is nullable since V67, so an installation without emails needs no other schema. `users.fullname` is
  not null: there it holds the wiki username. Moving emails to a table of their own is possible later and not
  needed for the modules.
- **SQL in services** is allowed at first and moves to `core` when its file is worked on. ScalikeJDBC stays.
- **All modules are in the one ZIP.** What an installation offers is configuration (§5, §6), not another build.
- **Sign-in methods plug in.** `services` defines a `SignInMethod` (its id, whether it is offered on this host,
  whether an account can use it); the account modules bind theirs in Guice; the pages list what is bound and offered.
  `web` never names `accounts-password` or `accounts-email`.

### What it does and doesn't do for Vue

A module of Twirl pages doesn't make Vue easier by itself. What does is that a rule is in a service that returns
values, which a page and an API can both call. So the rules leave the controllers in the `services` step, and `web`
is split off afterwards. The decision of 2026-11-24 stands: components inside Twirl pages, no single-page
application ([UI approach](../investigations/2026-11-24-ui-approach.md) §8). Whether the framework is Vue is Q4.

### The shared monuments and images module

Not a step of this plan. The research on one database for the contests' programs (2026-12-28, in the scalawiki
repository) recommends the same rules first, then shared Scala 3 code, and a shared database only once there is a
second reader. The gallery joins `monument` with photos and votes, so the jury keeps a local table in any case.
Shared code can be used here after the Scala 3 port. What this plan does for it: `MonumentJdbc` depends on no other
file of the application already, and `core` gives the monument and image types a place without web code.

## 5. Switching passwords off

One setting for the installation, since an account and its password belong to no single contest:

```
wlxjury.auth.passwords = on        # on | no-new | unlinked-only | off
```

| Stage | Who can sign in with a password | Who can set one |
|---|---|---|
| `on` (default) | everybody who has one, as today | as today |
| `no-new` | everybody who has one | only an account that has one (change, reset); nobody gets a first password |
| `unlinked-only` | only an account without a linked Google or Wikimedia sign-in that is offered on this host | the same accounts, if they have one |
| `off` | nobody; the form is gone | nobody |

The gradual part is `unlinked-only`: an account leaves passwords when its owner links a sign-in, and nobody is
locked out by the stage itself.

**Rules**

1. **Every stage can be undone** by the setting and a restart. No stage changes or deletes a hash. This is also the
   way in when a provider is down. Deleting the hashes and the module is a later decision of its own.
2. **A switched-off password is still a password in the trust rules.** `password.isEmpty` means today "nobody but
   the email's owner can hold this account" (`User.mayTakeAccessRole`, `IdentityLinker`, `ShareLinkService`,
   `AccountTokenService.acceptByProvider`). Those reads keep looking at the stored value. Only "can sign in with it"
   follows the stage: `User.usableHash`, the one place a hash is taken from for a check. `hasUsablePassword` callers
   are gone through one by one, since some ask the first question and some the second.
3. **A stage that would leave people out says so first.** The page for root shows how many active accounts have a
   usable password and no linked sign-in, in all and by contest, and how many have neither. Counts only; a contest's
   admin sees their own contest's people on its users page. The application logs the count at start and does not
   refuse to start.
4. **An unknown value fails the start,** as an unknown migration key does. So do `no-new`, `unlinked-only` and `off`
   with no provider configured.
5. **Sessions go on.** A stage ends no session.
6. **The refusal is the same for every account:** "sign in with Google or Wikimedia" is shown to everybody at
   `unlinked-only`, so that the form doesn't tell which account is linked.

**What needs a replacement before `no-new`**

- **An invitation accepted with a provider.** Today a provider sign-in accepts an invitation only if its verified
  address is the invited one. An invitee with another address could only set a password. New: the invitation's page
  starts a provider sign-in, and the link itself is the proof, as it is for setting a password. The flow keeps the
  link's hash, never the link; the link is checked again and used up under the account's row lock; an identity that
  belongs, or ever belonged, to another account is refused; `AccountTokenService.applyProof`'s effects (sessions
  ended, tokens revoked) stay. It gets a security review of its own.
  - **This breaks a trust rule, which changes in the same PR.** An account claimed this way has no password and
    an unproven address, but somebody holds it. `password.isEmpty` alone would then call it unclaimed: another
    contest's admin could give it an access role directly, and the address's owner could take it over. So
    "unclaimed" becomes "no password **and** no identity ever linked" (`UserIdentityJdbc.everLinked`, which
    `ShareLinkService` already asks) in one named function, and every read of `password.isEmpty` named in rule 2
    uses it or says why not.
- **Shared links** to an account with an email go the same way. An account without one is refused such a link while
  Wikimedia sign-in is offered, and keeps being: it signs in by its wiki account.
- **The current password** asked for an own email change: a provider sign-in of the last few minutes instead.
- **The first root:** `/setup` with its token then starts a provider sign-in and links it. Until that is built,
  a new installation starts at `on`.

**A banner** from `no-new` on asks a signed-in user with a password and no linked sign-in to link one. The existing
rule stays that an unverified address can't be linked with a password alone
([oauth.md](../oauth.md)); such people get a fresh link from their admin.

## 6. An installation on Toolforge

A second setting refuses what the platform's terms don't allow, so that a mistake doesn't start:

```
wlxjury.auth.mode = full           # full | wikimedia
```

`wikimedia` requires `passwords = off` and refuses to start with Google or a mailer configured. What it changes is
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
| M0 `source-roots` | One list of the source folders of all modules, given to the tests by the build; the path-based guards read it. A guard that finds no file in a listed folder fails | the 39 files are gone through; a planted violation in `flow` is found by each guard that applies to it |
| M1 `core` | Cut the 19 references of `db` and the domain; move both and the migrations | `core/compile` passes without Play's server on its classpath |
| M2 `services` | Cut the 31 references; the values out of the controllers' files, `ImageCursor` down; move | no `play.api.mvc` in the module |
| M3 `web-auth` | Split `Secured`: decisions that return a value, and the builders that render. No rule changes | `RouteAuthSpec`, `SeriesReachGuardSpec` and the negative tests pass unchanged |
| M4 `api`, `graphql` | Move both; Sangria and Tapir become their modules' libraries | neither has `views` on its classpath |
| M5 `web` | The Twirl pages and controllers leave the root | the root holds wiring and configuration |
| M6 `accounts` | `SignInMethod`; `accounts-password` and `accounts-email` split off | `web` compiles without them, and the application starts with neither bound |

M3 is the one with the most risk, M6 the one with the most work.

**Track P, passwords,** in today's packages:

| Step | What |
|---|---|
| P1 `password-stage` | the setting, `on` and `unlinked-only`, `off`; `usableHash`; the callers of `hasUsablePassword`; root's counts |
| P2 `provider-invitation` | an invitation or shared link accepted with a provider |
| P3 `no-new` | the stage, the banner, the replacement for the current password |
| P4 `setup-by-provider` | the first root without a password |
| P5 `wikimedia-mode` | §6's setting; after M6, and only if a pilot is decided |

**Order:** P1 and M0 can start now, in parallel. P2 and P3 before M6, so that the code that moves is final. Which stage
an installation is at is the maintainer's decision each time, from root's counts.

**The build, in each M step:** the shared compile cache's keys, the warts, coverage, formatting,
`BuildIdentity.SourcePaths` (or a change in a module wouldn't mark a build as dirty), Docker's layer of our own
jars. `flow` is the model for each. The tests stay in the root at first; a module's pure specs move with it, the
ones on the shared test database later or never.

**Beside the Scala 3 port (#608):** the port changes lines, these steps move files, and git merges the two if a move
changes nothing else. Neither waits for the other; an M step is merged into the port's branch right after it lands.

## 8. Tests

- M steps change no behaviour: the suite passes with moved files and changed imports only. A changed assertion is
  a finding.
- P1: each stage by each kind of account (password only, linked only, both, neither, retired hash, a linked provider
  not offered on this host), for sign-in, the chooser's password proof, change, reset and Set password.
- P1: at every stage an account with a switched-off password is refused what one with a password is refused: joining
  with an access role by an unverified address, linking by wiki account, sharing an Admin's link.
- P1: back from `off` to `on`, the old password signs in.
- P2: an account claimed with a provider under another address: refused an access role given directly, not linked by
  its address's owner, not shared as unclaimed.
- P2: another account's identity, an unlinked one, a used, expired and revoked link, a link used twice at once, an
  account in a join.
- Start: an unknown stage, a stage without a provider, `wikimedia` with a mailer or Google.

Secure-coding §3 and §14, the register and [oauth.md](../oauth.md) are updated in the PRs that change them.

## 9. Open questions

1. **The stages of §5:** are these four the ones wanted? *Recommended: yes.*
2. **The setting for the whole installation,** or also by contest? *Recommended: the installation only. An account in
   two contests with different settings would have no clear answer.*
3. **People with neither a Google nor a Wikimedia account** at `off`: is making one a fair demand of every juror?
   *Recommended: decide it from root's counts, after `unlinked-only` has run for a contest season.*
4. **Vue for the new components?** Open since 2026-11-24, when React was the default until the UI developer answered.
   *Recommended: Vue, if the other programs use it.* Nothing in this plan waits for it.
