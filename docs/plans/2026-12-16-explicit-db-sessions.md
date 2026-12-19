# Database sessions passed, not defaulted (2026-12-16)

**State:** plan, recorded at the maintainer's request (2026-12-16); §6's questions decided as
recommended (2026-12-16): readers and writers, an injected runner, `CRUDMapper` per DAO, and
`session-guard` and `tx-runner` started now. It came out of the test-run profile (the test-cost plan's §12) but is an application
change for the application's own sake: the tests' gain is a side effect (§5).

## 1. The problem

A DAO method that defaults its session to `AutoSession` borrows a connection of its own for each
call, in autocommit mode. Called from inside a transaction, that is a second connection:

- **It doesn't see the caller's writes,** and a write through it commits at once, outside the
  caller's transaction: a rollback or a retry (`WriteTx`) leaves it behind (db practices §5.1, §5.3).
- **It can wait on the caller's own locks** until the lock timeout (§5.1's "until 1205").
- **It doubles a thread's share of the pool.** The dispatchers hold up to 20 connections at once
  (db practices §5.6: blocking 8, votes 4, sign-in 4, job and fetch workers 2 + 2) against
  Hikari's 30. A thread inside a transaction that calls a defaulted read holds two, so the worst
  case is 40: threads then wait on each other for connections, up to the 30 s connection timeout.
- **It can't be composed.** Code that reads through defaulted methods can't be handed a
  transaction's session. Recent PRs met this: #283's `RoundEditState.load` "takes no session"
  because what it calls reads with `AutoSession` inside, and #379 had to change
  `RoundStartBlock.latestByKind` and `latestJobs`, which used `AutoSession` inside the caller's
  session.

Today's rules state the problem but leave it to review: db practices §5.2 says defaults are for
reads and writers take a session without a default; `RoundWrites.requireRounds` refuses a
structural write outside a transaction, at run time.

## 2. Where the code is (master `5deab4fc`, counted by grep, approximate)

- 415 method parameters in `app/` default a `DBSession` to `AutoSession`;
- 36 of them are on methods named as writers (`create`, `update`, `delete`, `set…`, `add…`, `revoke…`,
  …), against §5.2: most in `User`, `AccountTokenJdbc`, `UserIdentityJdbc`, `Round`,
  `ContestJuryJdbc`, `ApiTokenJdbc`; and the 12 `CRUDMapper` DAOs inherit `create`, `save` and
  `destroy`, which default to `AutoSession` as well;
- 38 service, controller and API files open transactions themselves (`DB.localTx`, `readOnly`,
  `autoCommit`, `ReadCommitted.localTx`, `WriteTx`); db practices §11 V8 lists the plain
  `DB.localTx` writers outside the vote tables;
- `ReadinessCheck` reads through Play's `DBApi`, `Migrations` through `DriverManager`: both stay as
  they are.

## 3. The design

1. **A transaction runner,** one small class bound by Guice (`db.Tx` or similar), with
   `write(f)` (today's `WriteTx.write`: a transaction retried when it is a deadlock's
   victim, error 1213), `localTx(f)` (a plain transaction, no retry) and `read(f)` (a read-only
   session). Services and controllers get their sessions only from it. The job scheduler's
   step transaction stays where it is (it is the step's owner, §5.1) and passes its session on.
   **Name decided (`tx-runner`, #423): `db.scalikejdbc.TxRunner`,** a trait, with the pool's
   `PoolTxRunner` bound in `AppModule`. Not `Tx`: `import scalikejdbc._`, in nearly every DAO
   and service, brings in ScalikeJDBC's own `scalikejdbc.Tx`, which takes the place of a
   `db.scalikejdbc.Tx` defined in another file of the package (the first compile failed on it).
   `ReadCommitted.localTx` went with it: its one caller is a `WriteTx.write` (db practices §5.1a).
   **A round trip to consider** (the test-cost plan's §12, "Run levers (2026-12-17)", decided
   `runner-note`): ScalikeJDBC's `Tx` sends `set autocommit=0` at a transaction's start and
   `set autocommit=1` after its `COMMIT` or `ROLLBACK`, real state changes that no driver or pool
   setting skips. A runner that sends `START TRANSACTION` on a connection left in autocommit (its
   `COMMIT` leaves autocommit on) would save one of the three round trips per transaction: about
   97,000 statements of a full test run (2–3 s at 3 forks) and a fraction of a millisecond per
   transaction in production. Not a step of its own: a choice for the runner's design, with its
   cost (the runner, not ScalikeJDBC, then owns the transaction's start and end, and
   `getAutoCommit` reads true inside it).
2. **DAO methods take `(implicit session: DBSession)` with no default,** readers too. A caller
   without a transaction takes `tx.read { implicit s => … }` around the reads of one request,
   which is also one connection per request instead of one per read.
3. **The `CRUDMapper` DAOs** get their inherited `create` / `save` / `destroy` wrapped or
   replaced by methods without defaults (§6 `crudmapper`).
4. **A guard spec** (beside `security.RawSqlSpec`): no `DBSession = AutoSession` (or
   `autoSession`, `ReadOnlyAutoSession`) default in `app/`, except a listed allowance per file
   that only shrinks. Added first, so new code stops adding defaults while the rest moves.
5. **The docs:** db practices §5.1–§5.2 rewritten for the runner, §11 V8 closed as its entries
   move, testing practices §2.1 for the tests' runner (§5).

In Scala 3 the same shape is a `using DBSession` parameter; an implicit parameter without a
default, written now, compiles under both and converts mechanically.

## 4. Steps and where they fit

Each step is its own PR, reviewed with the db and security checklists (it touches SQL paths and
the accounts' writers), and none mixes with a feature.

| Step | What | Size | When |
|---|---|---|---|
| `session-guard` | The guard with today's allowance per file, and §5.2's text. **Done 2026-12-16 in #418:** `security.data.SessionDefaultsSpec`, an allowance per file for parameters and one for implicit providers, both only shrinking | S | First, any time: it changes no behaviour |
| `tx-runner` | The runner, bound by Guice; `WriteTx.write` becomes its method (callers unchanged in this step; `ReadCommitted.localTx` removed instead, §3.1). **Done 2026-12-16 in #423:** `db.scalikejdbc.TxRunner`, `PoolTxRunner` bound in `AppModule`; `WriteTx` delegates to it | S–M | Right after |
| `writers-no-default` | The 36 writers and the inherited `CRUDMapper` writers lose their defaults; callers pass the runner's session; §11 V8's plain transactions move to `tx.localTx`. **Accounts' first part done 2026-12-18 in #473:** the writers of `UserIdentityJdbc`, `AccountTokenJdbc`, `ApiTokenJdbc` and `AccountChangeJdbc`, and `AccountChangeLog.record`, take a session without a default (16 + 1 defaults gone); a caller outside a transaction runs each former auto-session write in the runner's new `autoCommit` (the old behaviour exactly), and V8's transactions of these callers moved to the runner (`UserService`, `UserController`, `OAuthController` inject it, by default `PoolTxRunner` for the specs that build them; the objects use `PoolTxRunner`). **`User`'s writers but `create` done 2026-12-18:** they take a session without a default (7 defaults gone, `endSessions` and `quietTx` removed, `setVerifiedWikiAccount`, `createFirstRoot` and `setPasswordHash` run in the caller's session); the runner gained `quiet`, a `QuietTxRunner` whose sessions log neither statements nor failures, handed out as a `QuietSession` that only it makes, and every statement that binds a hash takes one (`setPasswordHash`, `replaceHash`, `createFirstRoot`, `AccountTokenService`'s proof, the legacy retirement), so it can't run in a plain session (#478's review); `setPassword` is gone; `User` keeps extending `CRUDMapper` (its finders are used in many places; its writers wrap the inherited `updateById` with the caller's session), and `SessionDefaultsSpec` refuses a call of its inherited writers on `User` in `app/` and `test/`, and a bare one in `User.scala` outside a method taking the caller's session; the specs create accounts with `TestData.createAccount`. **`User.create` done 2026-12-18:** no default; split into `create` (requiring `password.isEmpty`) and `createWithHash(...)(implicit q: QuietSession)`, the auto session's quiet branch and the overloads with a hash gone; the last about 90 spec files (`test/controllers/round`, `gallery`, `contest`) create accounts with `TestData.createAccount` (allowance 23 → 22), and a spec in a session of its own with `TestData.createAccountIn`, whose hash goes through the test-only `SpecSessions.asQuiet` (the spec's own session as a `QuietSession`, its fixture hashes possibly logged; #481). **`UserContestJdbc` done 2026-12-18:** its 4 writers (`createMembership`, `setMembership`, `updateRole`, `delete`) take a session without a default (allowance 9 → 5, the readers' left); it keeps extending `JoinTable` (its finders, `where`, are used), wrapping the inherited `updateBy`/`deleteBy` with the caller's session, and `SessionDefaultsSpec`'s inherited-writer guard covers it as it covers `User`; its app callers (`UserService.addToContest`, `UserController`'s save, `AccountTokenService`'s proof, `MembershipRemoval`, `User.create`) were all in transactions, so nothing moved; the specs set memberships up with `TestData.addMembership`, `setMembership`, `setRole` and `removeMembership` (beside `memberOf`). **The accounts' service writers done 2026-12-18:** `AccountTokenService.create`, `ApiTokenService.create` and `IdentityLinker.link` take a session without a default (3 defaults gone; the accounts area's remaining defaults are readers'); their callers outside a transaction run them in the runner's `autoCommit` (`UserService`'s password and email-change links, `OAuthController`'s link from the profile, `IdentityLinker`'s own sign-in links), the ones in a transaction pass theirs; a link's `account_token_created` line is unchanged: at once after the auto-commit insert, or after the commit where the caller logs it. Left recorded, not changed: `UserService.sendChooseLink` creates its link inside its `tx.localTx` with `logCreated` on, so that line is written before the commit (a rolled-back link would be logged); the fix (`logCreated = false`, then `logCreated(…)` after the transaction) wants a test that rolls the transaction back after the insert. The accounts' writers are done; next, area by area (§4: when no feature PR is open on that area), `Round`, `ContestJuryJdbc` and the other areas' DAOs. **`Round`'s writers but `create` done 2026-12-18:** `updateRound`, `setTrack`, `setDetails`, `deleteUser`, `setActive` and `RoundUser.setActive` take a session without a default (6 defaults gone, allowance 25 → 19; `setActive` and `RoundUser.setActive` had none to remove but ran in an auto session, `Round`'s implicit provider and `JoinTable`'s default); the test-only `addUser`, `addUsers` (a V8 `DB.localTx`) and `setExcludeCoi` are gone; `Round` keeps extending `CRUDMapper` and `RoundUser` `JoinTable` (their finders are used), wrapping the inherited `updateById` (`updateColumns`, for specs) and `updateBy` with the caller's session, and `SessionDefaultsSpec`'s inherited-writer guard covers both; their app callers (`RoundController`'s save and its sections, `RoundReviewController`'s texts, `RoundService`'s reviewed distribution and Rating section) were all in their transactions under the round's lock, so nothing moved; the specs go through `TestData.addRoundUsers`, `setRoundActive`, `setRoundUserActive`, `setExcludeCoi`, `setRoundColumns`, `updateRound`, `setRoundTrack`, `setRoundDetails` and `removeRoundUser`. Next: `Round.create` (about 160 spec files create rounds with it, its own PR, split by package if it passes about 150), then `ContestJuryJdbc` and the other areas' DAOs. **`Round.create`, first part, done 2026-12-18:** `TestData.insertRound` (the caller's session, else the auto session, as `setRoundActive`) creates the rounds of `test/controllers/round` and `test/db/scalikejdbc` (84 files); `Round.create` keeps its default until the second part moves the other 84 spec files and removes it, with `RoundRepo.create`'s and the allowance. **`Round.create`, second part, done 2026-12-18:** the other 84 spec files create their rounds with `TestData.insertRound`; `Round.create` and `RoundRepo.create` take a session without a default (allowances `Round.scala` 19 → 18, `RoundRepo.scala` 2 → 1, the readers' left); their one app caller, `RoundService.insert`, binds its `WriteTx.write` transaction's session, so nothing moved. `Round`'s writers are done; next, `ContestJuryJdbc` and the other areas' DAOs. **`ContestJuryJdbc` done 2026-12-18:** its 6 writers (`create`, `batchInsert`, `setUploadPeriod`, `setImagesSource`, `setCategory`, `updateGreeting`, the last without a default but in the object's implicit auto session) take the caller's session (allowance 5 → 0); it keeps extending `CRUDMapper` (its finders are used), wrapping the inherited `updateById` in `updateIdentity` (the contest form's edit, `ContestService.updateContest`) and `deleteById` in `deleteContest` (specs), and `SessionDefaultsSpec`'s inherited-writer guard covers it; three single auto-session writes now run in the runner's `autoCommit` (`ImageController`'s upload period, `RoundController.setImages`, `UserController.saveGreeting`; `ImageController` and `RoundController` inject the runner as `UserController` does), the others were in their transactions (`ContestService.createContest`'s `DB.localTx`, `ContestSeries.editIdentity`'s, `ImageService`'s import transaction and `linkToContest`'s caller's); the specs go through `TestData.insertContest`, `insertContests`, `setUploadPeriod`, `setContestSource`, `setContestCategory`, `setGreeting` and `deleteContest`. Next, the other areas' DAOs. **The other areas, counted 2026-12-18 (master after #494):** the writers still defaulting are `JobJdbc`'s `claim`, `heartbeat`, `requeueOwned` (their 3 app callers, `JobScheduler`'s poll, heartbeat and stop, write outside a transaction; 1 spec file); `VoteJdbc`'s `create`, `batchInsert`, `rate` (app callers in job steps' sessions; about 140 spec files, split); `ImageJdbc.batchInsert` and the provider-bound, unused `updateResolution` (test-only callers; about 116 spec files); `CategoryJdbc`'s `findOrInsert`, `addToCategory`, `batchInsert` (12); `MonumentJdbc`'s `batchInsert`, `batchInsertFresh` (13); `CommentJdbc.create` (15); the rest of the allowances are readers'. **Jobs done 2026-12-18:** `claim`, `heartbeat` and `requeueOwned` take the caller's session (allowance `Job.scala` 25 → 22); `JobScheduler` runs each in the runner's `autoCommit` (`PoolTxRunner`: it is built by its provider, not injected), the single statement each was; the step transactions stay the scheduler's (§3.1). **Votes, first part, done 2026-12-18:** `TestData.insertVote`, `insertVotes` and `rateVote` (which keeps `rate`'s retried transaction for a spec's `AutoSession`) take the votes of `test/controllers/round` and `test/db/scalikejdbc` (70 files); the defaults of `VoteJdbc.create`, `batchInsert` and `rate` stay until the second part moves the other 66 files and removes them. **Votes, second part, done 2026-12-18:** the other 65 spec files go through the helpers (the 66th counted, `JurorVoteWritesSpec`, names `rate` only in its guard's samples); `create`, `batchInsert` and `rate` take the caller's session (allowance `VoteJdbc.scala` 5 → 2), and `rate` always runs in it (its `AutoSession` branch, a retried transaction of its own, is `TestData.rateVote`'s now: the app's votes go through `rateIfOpen`); `create` and `batchInsert` keep `RoundImageJdbc.inTransaction`, which opens a retried transaction for an `AutoSession`, so no write moves; the app's callers (`RoundRebalanceHandler`'s two moves, `DistributeImages.insertRows`) bind their job steps' sessions; `VoteJdbc`, which calls no inherited writer, is in the inherited-writer guard. **Images done 2026-12-18:** `ImageJdbc.batchInsert` takes the caller's session (allowance `ImageJdbc.scala` 25 → 24); it has no app caller (the app inserts files with `insertIgnore`, which took the caller's session already), and the 115 spec files that called it go through `TestData.insertImages` (the caller's session, else the auto session, as before); the unused `updateResolution`, an inherited `updateById` in the object's auto session, is gone, so `ImageJdbc`'s bare inherited writers (`updateIn`, `updateFileInfo`, `updateMonumentIdIn`) all take the caller's session and `ImageJdbc` is in the inherited-writer guard. **Categories, monuments and comments done 2026-12-18:** `CategoryJdbc.findOrInsert`, `CategoryLinkJdbc.addToCategory` and `batchInsert`, `MonumentJdbc.batchInsert` and `batchInsertFresh` and `CommentJdbc.create` take the caller's session (allowances `CategoryJdbc.scala` 3 → 0, `MonumentJdbc.scala` 4 → 2, `Comment.scala` 10 → 9, the readers' left); their app callers were in their transactions, so nothing moved (`ImageService.ownCategoryId`: `start`'s `DB.localTx` or `linkToContest`'s caller's; `MonumentListImportHandler.write`: the job step's; `CommentJdbc.createLive`: its `DB.localTx`); the 37 test files that called them go through `TestData.findOrInsertCategory`, `addToCategory`, `insertCategoryLinks`, `insertMonuments`, `insertFreshMonuments` and `insertComment`; `CategoryJdbc`, whose one bare inherited writer (`findOrInsert`'s `createWithAttributes`) now takes the caller's session, is in the inherited-writer guard. The writers' defaults are gone (the readers' are `readers-no-default`'s); left in this row: §11 V8's plain `DB.localTx` transactions (db practices V8's list) **V8's plain transactions done 2026-12-18:** the services' and DAOs' `DB.localTx` transactions run on the runner, each unchanged (`ContestService.createContest` and `ImageService`'s `updateMonuments` and `start` on the injected runner, a constructor default `PoolTxRunner` until `tests-tx-runner`; the objects' on `PoolTxRunner`: `CriterionJdbc.add`, `DuplicateAccounts.keepSeparate`, `CommentJdbc.createLive`, `ContestSeries`' six, `SeriesAdmins`' four, and `RoundCriterion.update` as the runner's `write`, the retried transaction it was); the unused `RoundWrites.inRounds` is gone; `JobScheduler`'s step transactions are `tests-tx-runner`'s | M–L, by DAO | Done 2026-12-18 |
| `readers-no-default` | The readers, one package or page area per PR, a request's reads in one `tx.read`. **A residual until then (#488's review):** `object Round`'s `implicit def session = autoSession` (`Round.scala`, the readers' provider) would silently bind a future writer call made inside `object Round` without a session parameter of its own; `SessionDefaultsSpec` counts the providers, not what binds to them. The same for `object ContestJuryJdbc`'s `implicit def session = autoSession` (#494's review): a future call inside it to its own wrappers (`setCategory`, `create`, …) from a method without a session parameter would bind it. No such call today; both providers go with this step. **The maintainer's decisions of 2026-12-19 (§6 `spec-reads`, `inherited-finders`):** the specs get one implicit auto session from their bases, not a wrapper per read: `s` in `testkit.DbSpec` and `PlayTestDb` (so `AppDbSpec` and `ReadOnlyFixtureSpec`), named as the specs' own transactions name theirs (`DB.localTx { implicit s => }`), so that a local one shadows it (Scala 2 gives a nested implicit no priority: another name beside it is ambiguous), and `session` in `RollbackDbSpec`, as `AutoRollbackDb`'s; the ORM's inherited finders (`findById`, `findAll`, `where`, `countBy`, …) keep the library's default, an accepted residual, not wrapped. **The test bases' session and the series area done 2026-12-19:** the bases carry the session (testing practices §1.4); 22 specs' own class-level `implicit val autoSession` are gone, their transactions' sessions are named `s` (`session` in a `RollbackDbSpec`), and local values named `s` beside a read are renamed (a series id `sid`, a fixture `fx`, a scheduler `scheduler`); `SeriesAdminJdbc`, `SeriesJdbc`, `ContestReuse`, `ContestSeries`, `ReuseScanHandler` and `SeriesAdmins` lose their 37 reader defaults (allowances 17, 4, 1, 5, 3 and 7 → 0; no provider there); their app callers outside a transaction read in the runner's `read`: on `PoolTxRunner`, `Secured`'s series reach, `withSeries` (its grants and their reach in one read) and the denial page's series, `ContestsSeriesInfo`, `JurorContests`, `AccountSearch.administered` and `ContestStyles.byId`; on the injected runner, `UserController`'s three and `ContestController`'s bar (it injects the runner now); `SeriesController`, which injects it too, reads each page in one `tx.read` and renders after it (its POSTs read only their lookup); `User.findByIds`, which had no session parameter and so read in `object User`'s own auto session, connection and all, even inside a page's read (#510's review), takes the caller's session now, as `SeriesAdmins.names` does: its callers in a session pass theirs (`SeriesAdmins.candidates`, `ContestsSeriesInfo`, `DuplicateAccounts`, `RoundRebalanceService.juryOf`), the others read in the runner's `read` (`AccountJoinController`, which injects the runner now, `RoundController`'s jurors page, `AccountJoinHandler.mayManage`, `AccountChangeLog.rows`, `ContestHealth`'s creators); the others were in their transactions or job steps. Next areas: files, contests and comments; distribution and jobs; accounts; rounds last (#304) | L in all, M each | Area by area, when no feature PR is open on that area (round pages' Part D polish, accounts' join); a feature that touches a DAO does this step for that DAO first, in a PR before its own. Series done 2026-12-19 |
| `tests-tx-runner` | The tests' runner (§5) and the specs moved off truncation where it fits. Not reached by a bound test runner yet (#473's review): the objects that call `PoolTxRunner` directly (`ApiTokenService`, `AccountTokenService`, `ShareLinkService`, `IdentityLinker`, `WriteTx`, `LegacyPasswordRetirementJdbc`, `User.replaceHash`, and since V8's move `CriterionJdbc`, `RoundCriterion`, `DuplicateAccounts`, `CommentJdbc`, `ContestSeries` and `SeriesAdmins`; since `readers-no-default`'s series area, the reads of `Secured`, `JurorContests`, `ContestsSeriesInfo`, `AccountSearch`, `ContestStyles`, `AccountJoinHandler.mayManage`, `AccountChangeLog.rows` and `ContestHealth`'s creators), and `JobScheduler`'s poll, heartbeat, stop and step transactions (built by its provider, not injected) and the `tx: TxRunner = PoolTxRunner` constructor defaults of `UserService`, `UserController`, `OAuthController`, `LoginController`, `ImageController`, `RoundController`, `ContestService` and `ImageService` (for the specs that build them by hand); this step injects the former and drops the defaults. **The constructor defaults dropped 2026-12-18:** the 8 classes take the runner from Guice only, and the specs that build them by hand pass it (`tx = PoolTxRunner`, the runner the default gave). How the objects get the runner is open, decided with the tests' runner itself (§6 `runner-objects`) | M | After `writers-no-default`, measured against what targeted truncation left |

**Where this sits in the current work.** The test-cost work in flight (targeted truncation, the pool
registration, the fixture hash, `no-fixed-waits`, the shared fixtures) changes only tests and goes
first; `session-guard` and `tx-runner` don't touch the same files and can start beside it. The DAO
steps touch the files the feature work touches most (`Round`, `User`, the round services), so
they go area by area in the gaps between features rather than as one sweep, as the
`test/controllers` package moves did. Before the move to Scala 3, so that the move converts
finished `implicit` sessions rather than defaults.

## 5. What it gives the tests

With every session coming from the runner, a test binds a runner that hands out the example's
own transaction (inner transactions as savepoints) and rolls it back at the end. The specs through
services and the app then need no truncation, and no proxy connection that fakes commits (the
alternative recorded in the [test database plan](2026-12-16-test-db-isolation-and-parallelism.md),
`shared-test-connection`). The lock, stress and concurrency specs, and those that check a commit
is visible to another connection, bind the production runner.

## 6. Questions for the maintainer

- **session-scope:** writers only (§5.2 as written, about 40 methods plus `CRUDMapper`), or readers too
  (all 415)? Recommended: both, writers first: the composition and pool problems of §1 come
  from readers called inside transactions. **Decided (the maintainer, 2026-12-16): as recommended.**
- **runner-shape:** an injected class (`Tx`), or ScalikeJDBC's `DB` calls kept with a guard only?
  Recommended: the injected class: one place for the isolation, the retry and the tests' runner. **Decided (the maintainer, 2026-12-16): as recommended.**
- **crudmapper:** wrap the inherited methods, or stop extending `CRUDMapper` where the DAO uses
  little of it? Recommended: decide per DAO in `writers-no-default`; wrap by default. **Decided (the maintainer, 2026-12-16): as recommended.**
- **timing:** start `session-guard` and `tx-runner` now, beside the test-cost work, and the DAO
  steps between features? Recommended: yes. **Decided (the maintainer, 2026-12-16): as recommended.**
- **runner-objects:** how the objects that start their own transactions get the runner a test binds (the
  `tests-tx-runner` row's list: the object services `AccountTokenService`, `ApiTokenService`, `ShareLinkService`,
  `IdentityLinker`, `ContestSeries`, `SeriesAdmins` and `DuplicateAccounts`; the DAOs' own transactions, through
  `PoolTxRunner` (`CriterionJdbc`, `RoundCriterion`, `CommentJdbc`, `LegacyPasswordRetirementJdbc`, `User.replaceHash`)
  or `WriteTx` (27 app files, among them `VoteJdbc.rateIfOpen`, `Round`, `ImageJdbc`, `RoundImageJdbc.inTransaction`,
  `CriteriaRate`, `RoundService`, `AccountJoin` and the distribution services); and `JobScheduler`'s poll,
  heartbeat, stop and step transactions, built by its provider). Counted 2026-12-18.
  - **(A) Inject,** as §3 item 1 has it ("services and controllers get their sessions only from it"): the object
    services become Guice classes, passed to their callers (about 60 app files and 105 spec files name them); the
    DAOs' own transactions move up to injected callers, which pass their sessions down; `JobScheduler`'s provider
    passes the bound runner. L, several PRs by area, and much churn in controllers and specs; no state outside Guice.
  - **(B) A scoped, switchable runner:** the objects and `WriteTx` call one `TxRunner.current`, `PoolTxRunner`
    unless a test sets another for its scope. S, a handful of files, no churn. Its cost: state outside Guice,
    which §3 doesn't foresee; one value for the whole JVM, so specs of one fork can't run at once while it is set
    (a thread-local wouldn't do: the work runs on the blocking pool's and the jobs' threads, not the test's).
  - **Open: decide with the tests' runner itself** (the rest of `tests-tx-runner`), whose needs (savepoints, which specs keep the
    production runner) show which of the two it takes.
  **Decided (the maintainer, 2026-12-19): stays open, decided with the tests' runner itself (`tests-tx-runner`'s Part 2).**
- **spec-reads:** once the readers lose their defaults (`readers-no-default`, about 2,200 spec read sites), how do the
  specs get a session: a wrapper per read site, or one implicit auto session in the test bases? Recommended: the bases'
  session. **Decided (the maintainer, 2026-12-19): as recommended** (`readers-no-default`'s row: its names).
- **inherited-finders:** the ORM's inherited readers (`findById`, `findAll`, `where`, `countBy`, …) default to the
  library's auto session, as its writers did. Wrap them per DAO, as `crudmapper` decided for the writers, or keep the
  default? **Decided (the maintainer, 2026-12-19): keep it, a residual accepted:** they are not wrapped, and a call of one
  inside a transaction still takes the caller's session where it passes one.
