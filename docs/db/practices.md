# Database access practices

The rules every change to SQL, schema, transactions or migrations follows: the rule, why, and
an example in this repository. The counterpart of
[secure-coding.md](../security/secure-coding.md) (whose §1 SQL and §13 logs this document
extends, not replaces). Reviewers tick [review-checklist.md](review-checklist.md).

Stack: Play 3, Scala 2.13, ScalikeJDBC 4.3, MariaDB 10.6 (production; 10.11 after the server
move, `docs/plans/2026-10-19-mariadb-10.11.md`), Flyway 13 run by `db.Migrations`
(`docs/plans/2026-11-03-flyway.md`), HikariCP in the app, DBCP in the tests.

**Guards** are specs (§10 lists them); a hit is fixed, or that one file (or, in
`MigrationSchemaSpec`, that one name) is allowlisted with a one-line reason, never silenced by widening a pattern (the security rule). §11 lists where
the code doesn't follow a rule yet. **Sources:** the
write-path document (`docs/plans/2026-11-03-write-path-simplification.md`, matrix §2,
decisions W1–W10 §9, results §11), the round-images plan §5 and §12–§13, the criteria plan
(C1/C2), the follow-ups plan B9–B12, `docs/history/db-performance-analysis.md` (2026-03), the PR
review triage ([`docs/plans/2026-11-03-pr-review-triage.md`](../plans/2026-11-03-pr-review-triage.md)).

## Contents

1. [Query safety](#1-query-safety)
2. [Schema and keys](#2-schema-and-keys)
3. [Indexes and performance](#3-indexes-and-performance)
4. [Benchmarks](#4-benchmarks)
5. [Transactions](#5-transactions)
6. [Isolation](#6-isolation)
7. [Locking and deadlocks](#7-locking-and-deadlocks)
8. [Migrations](#8-migrations)
9. [Tests](#9-tests)
10. [Guards](#10-guards)
11. [Where the code doesn't follow these yet](#11-where-the-code-doesnt-follow-these-yet-for-triage)

## 1. Query safety

**1.1 Values are bound.** `sql"…"`/`sqls"…"` interpolation, `sqls.eq`/`sqls.in`, `where.eq`,
CRUDMapper helpers. Never `SQL(s"…")`, string concatenation or `createUnsafely` of a value.
*Why:* Vuln 1 (the region filter) was an interpolated value. *Example:* `VoteJdbc.voteId`
(`VoteJdbc.scala:187`: page, juror and round bound).

**1.2 `SQLSyntax` and `${…}` only for code-owned identifiers.** A table, column, order or
direction interpolated as `SQLSyntax` comes from a constant or an enumerated set in server
code (`RoundList.rankKey`, `BinaryOrder`), never from the request. `createUnsafely` only in
`RawSqlSpec.Allowed`'s files. *Why:* a `SQLSyntax` is pasted, not bound. *Example:*
`VoteJdbc.lockPairs(table: SQLSyntax, …)` takes `vote` or `vote_aside` from its callers.

**1.3 `LIKE` patterns are escaped.** A request value in a `LIKE` is bound *and* has `\`, `%`
and `_` escaped (`replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")`), with the
wildcard added after. *Why:* bound is injection-safe but `%` from the URL still widens the
match and turns a range scan into a full one. *Today:* `ImageDbNew.scala:466` binds
`region + "%"` from the path unescaped (§11, V1).

**1.4 `IN` lists are bounded.** A list from data (ids, titles) is `distinct`, sorted when it
also locks (§7.3), and chunked: titles 1,000 (`ImageJdbc.scala:131`), pages 2,000
(`RoundImageJdbc.Chunk`), deletes 5,000 (`VoteJdbc.DeleteChunk`), windows 20,000
(`RoundDistributionHandler.MaxWindow`). An empty list never reaches SQL (`IN ()` is a syntax
error): guard with `if (ids.isEmpty)`. *Why:* statement size, optimizer cost (a long `IN`
switches to a range scan) and lock footprint grow with the list.

**1.5 Comparisons know the collation.** Tables are `utf8mb4_general_ci`: case-insensitive,
accent-insensitive, `PAD SPACE` (`'a ' = 'A'`). Where case or trailing spaces matter (role
values, file titles, tokens, passwords' legacy checks) compare with `BINARY` and keep the
plain comparison for the index: `WHERE i.title IN ($c) AND BINARY i.title IN ($c)`
(`ImageJdbc.scala:133`). Allowlists in CHECK constraints are `BINARY` (V76:
`CHECK (BINARY role IN (…))`; V84's `round_image_status_chk`). A unique key on a `_ci` column
treats `Alice@x` and `alice@x` as one: normalise in code first (`LoginController`'s `login`
is trimmed and lower-cased). *Why:* under `_ci` and `PAD SPACE` a plain `IN ('jury')` also
accepts `Jury` and `jury `; V76 compares byte for byte (production had hand-edited `jury1`).
A `SET` column is its own allowlist: `users.feature_flags` (V130, `controllers.FeatureFlag`) is a `SET` of the
flags' values, which refuses an unknown member under strict mode and stores the canonical members (matched without
case, stored as declared), so the app reads back only its own values. Appending a member stays `ALGORITHM = INSTANT`
up to 8 members (V131 appended the second, `windowing`); the 9th grows the stored size from one byte to two and copies
the table. Taking a member off is a copy: switch it off in every row first (`feature_flags & ~<its bit>`).

**1.6 Database errors in logs are redacted.** Log `SqlLogging.describe(e)` (class, SQLState,
vendor code) and the statement template, never `e.getMessage` of a `java.sql.SQLException` or
the exception itself where its cause chain has one: MariaDB's text quotes values
(`Duplicate entry 'alice@example.org' for key 'users_email_uidx'`). R227-1 adds a redacting
converter (keep code, SQLState, key name, template; replace quoted values by a keyed hash).
`org.mariadb.jdbc` stays at ERROR in the production logback. *Today:* `ErrorHandler.scala:63`
and `JobScheduler.scala:377,444` log the whole exception (§11, V2). Users never see driver
text (`ErrorTextSpec`, secure-coding §12).

**1.7 Escape at render, never in SQL.** Text is stored as entered (no HTML entities, no
stripping) and escaped by Twirl at output; JavaScript writes it with `textContent`.
*Why:* escaping in SQL double-escapes and breaks search and uniqueness. See secure-coding §8.

**1.8 Strict mode, `INSERT IGNORE`, affected rows.** The app assumes the server's
`STRICT_TRANS_TABLES` (MariaDB's default; nothing sets `sql_mode`): a too-long or invalid value
fails the statement instead of being truncated, so lengths are checked in forms (§2.5).
Pre-deploy: `SELECT @@sql_mode;`. `INSERT IGNORE` turns *every* error into a warning, not only
the duplicate key (truncation, bad values, FK failures): use it only where a duplicate is the
one expected case and the input is checked, else `ON DUPLICATE KEY UPDATE id = id`. Row
counts: Connector/J reports *found* rows (`useAffectedRows=false`, the default), so an
`UPDATE` that changes nothing returns the matched count, and `INSERT … ON DUPLICATE KEY UPDATE`
returns 1 for an insert, 2 for a changed row, 1 for an unchanged one; don't read "changed"
from them. *Today:* `CategoryJdbc.scala:65-66` (§11, V7).

## 2. Schema and keys

**2.1 Naming** (P0, V82). New tables singular snake_case (`job`,
`round_image`, `criterion`), link tables `<owner>_<thing>` (`round_criterion`, `round_user`,
`user_contest`), foreign key
columns `<table>_id`. Index and constraint names start with the table name:
`<table>_<cols>_idx`, unique `<table>_<cols>_uidx`, foreign key `<table>_<col>_fk`, check
`<table>_<col>_chk`. *Example:* V83's `round_criterion_round_criterion_uidx`,
`round_criterion_round_id_fk`; V84's `round_image_status_chk`. Old plural tables (`images`,
`users`, `category_members`, …) keep their names; V82 renamed `rounds` to `round` and
`selection` and its copies to `vote`, `vote_aside`, `vote_orphan` (`criteria_rate.selection` to
`vote_id`). Scala names (`Round`, …) and URLs/routes are not affected. Guard: `db.migrations.MigrationSchemaSpec` (from V83; it checks the table prefix, the suffix and
that keys are named, not the `<cols>` part or singular names).

**2.2 Every table has a primary key**, a surrogate `BIGINT UNSIGNED AUTO_INCREMENT` or the
natural pair (`round_image (round_id, page_id)`, `round_criterion (round_id, position)`).
*Why:* InnoDB clusters by the primary key; without one it clusters by the first `UNIQUE NOT
NULL` key, else by a hidden row id nothing can reference. The key that clusters should be
declared as such, so plans, dumps and FKs agree. Production's `vote` (and `vote_aside`,
`vote_orphan`) and legacy `criteria` have only `UNIQUE KEY id` (production's V53 schema
dump, `0ef4ef2d:test/resources/db/prod-v53-myisam-schema.sql`), `monument` none on fresh
databases (V46's edit, flyway plan §1): §11, V6. V83 gave `criteria_rate` a primary key.

**2.3 Business invariants are unique keys**, not code checks: one vote per
(page, juror, round) (`vote_page_jury_round_uidx`), one rate per (vote, criterion)
(`criteria_rate_vote_criterion_uidx`), one active job per dedupe key
(`job_active_dedupe_uidx`), one round per submit token. Code catches the violation by the
key's name (`RoundService` matches `submit_token_uidx`) and answers with a message key.
*Why:* a check-then-insert races; the key doesn't.

**2.4 Foreign keys where the parent outlives the child** and the cascade is wanted
(`round_image` → `round`, `images`; `round_criterion` → `round`, `criterion`;
`vote.page_id` → `images` (V58); `round_image_event` → `round` (V88), but not → `images`: its
check would share-lock the image row after `round_image`, out of the §7.1 order; an image
deleted keeps its events, which the round's history shows as `#pageId`). **Exceptions:** `vote.round_id`, `vote_aside` and
`criteria_rate.vote_id` have none: a vote moves between `vote` and `vote_aside` keeping its
id (no single parent table), and an FK check takes a share lock on the parent row for every
child row written, which for `round` in a 15k-row step is a lock the round-first order must
account for (review B1 on `round_image`'s key). Their integrity is `RoundImageInvariants`
(1–8) and the repair job (`round_image_check`, round-images §5).

**2.5 Column types and lengths match the forms.** A `VARCHAR(n)` column's form field has
`controllers.ColumnLength(n)`, with `n` the column's one constant beside its DAO (`Round.NameMaxLength`,
`ContestJuryJdbc.NameMaxLength`, `User.EmailMaxLength`), counted in characters (code points) as a utf8mb4 column
counts them; a number has a typed mapping. Too-long input is then a 400 with a field error, not "Data too long"
under `STRICT_TRANS_TABLES` and a 500, and the input gets that `maxlength` (ui practices §3.3). Text that is not a
form field (an import's line, an API body) is checked against the same constants before it is written
(`UserController.tooLong`, `ContestJuryJdbc.fitsColumns`). `db.ColumnLengthSpec` holds each constant to its column
as migrated. *Today:* the round, contest, account and setup forms, the users import and the contests API follow
it; what is still open is §11, V3.

**2.6 TIMESTAMP columns are explicit.** `NULL` (or `NULL DEFAULT NULL`), or `NOT NULL DEFAULT
…`, never left to the server: MariaDB 10.10 turned `explicit_defaults_for_timestamp` on, so a
bare `TIMESTAMP NOT NULL` differs between 10.6 and 10.11 (V86 fixed V2, V3, V77). Guard:
`MigrationNamingSpec` (from V85).

**2.7 Charset and engine.** `ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE =
utf8mb4_general_ci` on every new table (V83, V84), stated, not inherited. InnoDB only: MyISAM
has no transactions, row locks or foreign keys (V55.1 converted production's tables, V113 its
legacy ones). Tables are `ROW_FORMAT = DYNAMIC` since V55.1, so an index
key may be 3,072 bytes (768 `utf8mb4` characters); 190 is the email convention (`users.email`,
`account_token.email`), not a limit. Pre-deploy for a new key on a legacy table:
`SELECT TABLE_NAME, ROW_FORMAT FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE()`
(all `Dynamic`). Guard: `MigrationSchemaSpec` (engine and charset).

**2.8 Generated columns over copies.** A value derived from a row (`round_image.region AS
(…) STORED`, V84) is a generated column; a copy kept in another table (`vote.monument_id`)
must be written under the source row's lock (h6) and is checked by an invariant (6).
*Why:* the copy drifted under concurrency (write-path §2, break 6).

**2.9 A vote's rate, by name.** `vote.rate` and `vote_aside.rate` are `INT NOT NULL DEFAULT 0`
(V91): 0 unrated (never voted, or cleared: not told apart); a yes/no round's 1 (yes) and -1 (no);
a rated round's stars 1…N in stored units (a half star 1), and -1 for its ✗, the worst mark, where
the round has the option (`round.worst_mark`, V92). A ✗ counts as 0 in every average and total
(the sum of grades: `SUM(GREATEST(rate, 0))`, the counts' `rate_sum + rejections`) and as a vote
(`rate <> 0`) in "the jurors who rated it" and a juror's progress. Code never compares a rate
itself: SQL uses `db.scalikejdbc.VoteSql` (`positive`, `rejected`, `unrated`, `voted`, `grade`,
`GradeSum`), Scala `Vote.isPositive` / `isRejected` / `isUnrated` / `isVoted` / `grade`. Which a
query means depends on the round's kind: a yes/no round's "rated" is a yes, a rated round's any
vote (`SelectionQuery.grades`, `RoundImageQuery.grades`, `PrevVotes.grades`). *Why:* the same
`rate > 0` meant a yes, stars and "rated" in about forty places; a ✗ changed the meaning of some
of them only (round images §18).

## 3. Indexes and performance

**3.1 `EXPLAIN` new queries on large tables.** `vote` (~3M rows in production, 384k a round
on the fixture), `vote_aside`, `round_image`, `images`, `criteria_rate`. Run `EXPLAIN` (or
`ANALYZE FORMAT=JSON`) on the Gatling fixture and record the plan in the plan doc: which
index, `Using index` (covering), `Using filesort`, rows examined. A spec may pin the plan
with `FORCE INDEX` where tiny test data would mislead the optimizer (`VoteGalleryIndexSpec`).

**3.2 Covering indexes and deferred joins for pages.** Page over the narrow table on an
index that covers the WHERE, ORDER BY and selected columns, then join the page's ids to the
wide tables: `ImageDbNew.deferredJoinPage` (`:168`) and `deferredGroupedPage` (`:192`, B12:
−103 to −337 ms). A column missing from the index makes every row a clustered-index read
(B12: the rated order's `s.monument_id`, 820 vs 180 ms).

**3.2a Paging.** Every paged `ORDER BY` ends in a unique tie-breaker (the galleries' `…,
monument_id, page_id`), else rows repeat or vanish between pages. Deep pages and "around this
file" use keysets (`ImageDbNew.Keyset`, `RoundList.scala:263-277`), not large `OFFSET`s. An
outer sort that carries `TEXT`/`BLOB` columns spills to an on-disk temporary table: sort the
ids narrow, join the wide columns after (the deferred join).

**3.3 No filesort on paged galleries.** The index's column order *and direction* match the
ORDER BY: V85's `vote_jury_round_ratedesc_mon_page_idx (…, rate DESC, …)` on 10.8+ (10.6
ignores `DESC`: the version-conditional DDL of §8.7, a startup WARN as backstop). An order by
expressions keeps its sort, but a covering index keeps it to index entries: V99 adds `voted_at`
last to the same index for the vote-time orders (2–4x faster on production's copy).

**3.4 Counts are cached or precomputed, not recounted per view.** `RoundImageCounts` (images
per round) and `RegionCountCache` (a category's region counts) are invalidated *after*
commit by the writers that change them, with a version check against a load racing the
commit, a TTL for outside writers, one app instance assumed; so is `ContestThumbSizes` (a contest's thumbnail
size scheme, read by every page with thumbnails). A new count on a hot page
reuses that pattern or reads `round_image` (one row per file and round).

**3.5 Batches fit `max_allowed_packet`.** A JDBC batch is one packet: 5,000 vote rows
(~200 KB, `DistributeImages.InsertChunk`); a distribution step is 15,000 rows in one
transaction (`jobs.roundDistribution.chunkRows`). The tests keep 1 MB so an oversized batch
fails there first (`DistributeImagesBatchSpec`); production's default is 16 MB.

**3.6 No N+1.** No query per row of a list: read the page's ids, then one `IN` query per
related table (chunked, §1.4), or a join. No mapper registers a default association (`hasMany…(…).byDefault`):
once registered, it joins every finder of the mapper and the mapper's `countBy`. `Round` had one, its jurors,
registered only by the tests' set-up: every spec's finder joined `round_user` and `users`, which production's
didn't, sorted the round's TEXT columns through on-disk temporary tables, and counted a row per juror. A round's
finders read `round` alone (`RoundSelectSpec`), its jurors are read by `User` (`findRoundJurors`,
`findRoundJurorsToView`), and a count of rounds is a statement of its own (`Round.countByContest`,
`RoundNumberSpec`). Commons-sized loops (titles, categories) are chunked reads.
Writes too: rows that each get their own values are one statement per chunk (`UPDATE … SET c = CASE key WHEN ? THEN ?
… END WHERE key IN (…)`, `RoundSourceInputJdbc.resolve`), not an `UPDATE` per row; a JDBC batch of `UPDATE`s is
still a statement per row on the server (the driver pipelines them, `useBulkStmts` is off; only inserts go in bulk).

**3.7 `round_image` for "which files are in the round".** Since V84 the round's files, their
status, region and monument copy are one row per (round, file): use it for membership,
counts by region and the all-jurors orders (W10, −497 ms measured) instead of `DISTINCT`
over `vote`. Use `vote` for per-juror rates and sums. Rewrites go behind a parity spec (§9.3).
A row's status is `in` (it has `vote` rows), `deleted` (votes only in `vote_aside`) or `dq`.
Every writer of `vote`/`vote_aside` keeps it in the same transaction, last in the lock order
(§7.1): a vote insert adds the file (`RoundImageJdbc.addVoted`), a bulk write re-syncs the pairs
it touched (`sync`). "Which images" reads (counts, the count check, regions of the whole round,
CoI files, deleted-file counts, open rounds of a file, previous-round windows without vote
filters) read it; `RoundImageInvariants.violations(roundId)` checks it (§9.4). A spec's raw
`INSERT INTO vote` must add the row too (or call `RoundImageJdbc.sync`). Plan:
[`2026-11-02-round-images-two-step.md`](../plans/2026-11-02-round-images-two-step.md).

**3.7a Derived counts read exactly, or from the source.** `round_image`'s vote counts (P2a,
V89) are kept by marks and a background recompute, so the stored numbers alone may be seconds
old. A reader of them (`RoundImageQuery`, behind `roundImage.read`; round-images §17) overlays
the files marked dirty with their votes' counts *in the same statement* (one READ COMMITTED
snapshot: with no bulk write since the last full recount, a file's stored counts equal its
votes or the file is marked), and proves that snapshot per statement: the round's generation
clean before the request's first statement and unchanged after each
(`RoundList.fromCounts`, `RoundCounts.cleanGeneration` and `generation`); a check in a statement
of its own before the read is not enough (a bulk write can commit in between). When it fails,
that statement and the rest of the request read the votes. Exact consumers (the
CSV, a top-N, a "min average rate", a finalize) read the votes. A new count on `round_image`
follows the same rule, with a spec that reads it from both sources and a dirty case
(`GroupedListSpec`).

**3.7b One vocabulary for an order on two sources.** A list's ORDER BY and rank keys are named
once over the vote rows (`ListOrder`, `BinaryOrder`, `RankKey`) and translated for the counts
(`RoundImageQuery.translate`); an unknown column reads the votes rather than guess. Averages
in keys are exact integers (`sum * 10^9 DIV n`, `AverageRule.keySql`), never a DOUBLE whose
text form a JDBC read may round: a key read back from SQL must equal the one computed in memory.

**3.8 Indexes cost writes.** Each secondary index on `vote` is one more insert-intention and
row lock per vote row in a 15k-row step. Add one with a measured read gain, drop one nothing
uses (§11 V11 lists the candidates; check with `information_schema.STATISTICS` and the plans
first).

## 4. Benchmarks

Moved to [performance/practices.md](../performance/practices.md) §2 (2026-11-03): reuse, then a
paired pilot on the app path; paired and interleaved runs; the same settings for both (SQL
logging off) and like-with-like comparisons; absolute deltas and variation; recording with
commit ids; the bench server; production data out of repositories; the stress harness. The
Gatling fixture and `FixtureVersion` are §1.2 there.

## 5. Transactions

**5.1 One owner per transaction.** Transactions and sessions start in the transaction runner,
`db.scalikejdbc.TxRunner`, bound by Guice (`AppModule`, to the pool's `PoolTxRunner`; a test may bind
another): `write` (a transaction run again when it is a deadlock's victim, §7.5), `localTx` (a
plain transaction, no retry), `read` (a read-only session) and `autoCommit` (no transaction: each
statement committed at once, for one statement or statements that need no atomicity, as a former
auto-session write outside any transaction ran). Its `quiet` runner (`QuietTxRunner`) has `localTx`
and `autoCommit` on sessions that log neither their statements nor their failures
(`TxRunner.QuietSettings`, every implementation's contract), handed out as a `QuietSession`, which
the runner makes, and for specs only `SpecSessions.asQuiet` on a spec's own session, whose fixture
hashes may be logged (`TestData.createAccountIn`): a statement that binds a password hash takes `(implicit q: QuietSession)`, never a
plain session (`User.setPasswordHash`, `createWithHash`, `createFirstRoot`, `replaceHash`;
secure-coding §3, §13), and
its body brings `q.session` in for the other calls of its transaction.
Services and controllers take
it injected and pass its session on (the explicit-sessions plan,
`docs/plans/2026-12-16-explicit-db-sessions.md` §3; `TxRunnerSpec`). The old names are what it
wraps for now, for the callers not moved yet: `WriteTx.write` is `PoolTxRunner.write`,
`WriteTx.retry` is `TxRunner.retry`. A write
transaction on the tables of the §7.1 lock order (W3's scope) starts in one place: the runner's
`write` (request paths; `WriteTx.write` until they take the runner), a job step
(`JobScheduler`: one transaction per step, the `job` row locked first, its session passed on),
or the caller of a DAO's `…In(…)(implicit session)` method. Other tables' transactions
(accounts, tokens, round members) may use a plain transaction, without retry: the runner's
`localTx`, or `DB.localTx` where not moved yet (§11, V8).
`…In` methods never open their own; a DAO method without a session wraps its `…In` in
`WriteTx.write` (`VoteJdbc.rate`, `VoteJdbc.scala:177-184`). *Why:* a `DB.localTx` nested in
a caller's transaction is a second connection: it doesn't see the caller's writes and can wait
on the caller's own locks until 1205. The tests' pool refuses one: a borrow from a thread inside
a session of the runner fails the test (testing §2.4a, the explicit-sessions plan's `nesting-guard`),
so code opens its sessions through the runner, not ScalikeJDBC's `DB` directly (`PoolTxRunner` in
the objects and jobs that can't inject it).

**5.1a Isolation is the pool's.** Don't set it per transaction: every connection is READ
COMMITTED (§6.1), so the runner sets no level (C2's `ReadCommitted.localTx`, which set it for
`CriteriaRate.rateCriterion`, is gone: that is a `WriteTx.write` now); a per-transaction level
would hide a pool misconfiguration from `/ready`.

**5.2 `AutoSession` defaults are for reads.** A DAO method defaulting to `AutoSession` runs
each call on its own autocommit connection. Inside a transaction pass the session; writers
take `(implicit session: DBSession)` without a default, and so do the readers: the explicit-sessions plan's
`readers-no-default` has done every area (the series, contests, comments, files, distribution and jobs, the accounts,
the votes and the rounds), so no app method defaults to one and no object provides one (`SessionDefaultsSpec`'s
allowances are empty); the ORM's inherited finders (`findById`, `findAll`, `where`, …) keep the library's default
(one called inside a session of the runner without its session is refused in the tests, testing §2.4a).
**One read per action** (the maintainer, 2026-12-19): each controller action, job step or service entry point opens one
read on the injected `TxRunner` (`PoolTxRunner` only in an object or a job that can't inject one), does all its reads
in it and renders after it (its templates' own reads, the navbar's, then take their connection once this one is back);
the helpers in between take the session implicitly. A runner's `read` around one lone call needs a written reason (a
read that must follow a write transaction's commit, say): it is the old auto-session default written out, since
ScalikeJDBC runs an auto session's statement as `DB.autoCommit`, borrowing a connection the same way, so it adds noise
and catches nothing; one read per action gives the action one connection, its reads one session, and a test one place
to bind its runner (the plan's `fold-lone-reads` folds the earlier areas' single-call reads). A spec reads in its base's
session (testing §1.4); the ORM's inherited finders (`findById`, `findAll`, `where`, `countBy`, …)
keep the library's default, a residual the maintainer accepted (2026-12-19). A writer's caller outside a transaction takes
the runner's `autoCommit` (or `localTx`, when the writes must commit together). An implicit provider of an auto session
(`implicit def session: DBSession = autoSession`, or an `implicit val`) is worse: it supplies one
to every call in its scope. New code adds neither: the guard `security.data.SessionDefaultsSpec`
counts, per file in `app/`, the `DBSession` parameters defaulting to an auto session
(`AutoSession`, `autoSession`, `ReadOnlyAutoSession`, the named ones) and the implicit providers
of one, each against its own allowance, and fails when a file has more than its allowance, or
fewer (its entry is then lowered in the same change: the allowances only shrink, as the
explicit-sessions plan moves the rest). It also refuses a call of the writers a wrapped mapper
inherits, which default to an auto session that an override can't take away (`User`'s, `Round`'s and
`ContestJuryJdbc`'s from `CRUDMapper`: `updateById`, `deleteById`, `createWith…`, …; `UserContestJdbc`'s and
`RoundUser`'s from `JoinTable`: `updateBy`, `deleteBy`, `deleteAll`, `createWith…`), on the mapper or a name for it in `app/` and
`test/`, directly or through a chain, and a bare one in its file outside a method taking the
caller's session. The round-first
guard (`RoundWrites.requireRounds`) refuses a structural write outside a transaction.

**5.3 Nothing outside the database before commit.** No HTTP (Commons, monument lists), mail
or file I/O inside a transaction: import jobs fetch before the step (`prepare`, on
`jobs.fetchWorkers`). Cache invalidations, log lines and job wake-ups run after commit
(`StepContext.afterCommit`, `JobHandler.scala:13`; `RoundImageCounts.invalidate` after the
block). *Why:* a rolled-back or retried transaction must leave no trace (W3), and a held lock
must not wait on the network.

**5.4 Decide inside the transaction.** Every decision a write depends on is read inside the
transaction, after its locks (a retry reruns only the body). A read before it may only choose
what to lock (`RoundWrites.lockForFiles`' unlocked lookup, then `lockMissing` for what it
missed).

**5.5 Short transactions.** A step holds its locks for well under a second: 15,000 vote rows
(`jobs.roundDistribution.chunkRows`), import pages of 500 files (with `apihighlimits`; 50 without, `CommonsSource.maxIdsPerRequest`), `sync` in 2,000-page groups,
250 criteria rates of no vote in a step of the file list repair (`RoundImageCheckHandler.OrphanBatch`: each rate is up
to five statements of its own, §7.3a; the worst step, 1,250 statements, measured 103 ms on the tests' database, where
5,000 rates in one step, 25,000 statements, took 1.1 to 2.1 s).
A request transaction does one action. The Hikari pool has 30 connections
(`conf/application.conf:67`); a request waiting on a round row holds one while it waits.

**5.5a Long work is a job.** Work that may take more than a request's few seconds (filling or
redistributing a round, imports from Commons, checks over every round) runs as a job on the `job`
table (`JobScheduler`, a `JobHandler` per kind), never on a request thread: one short
transaction per step (§5.5), a lease for restart recovery, Cancel and Retry, and a dedupe key
(§2.3). The request only creates the job and answers. A running job whose lease expired is
taken over at most `jobs.maxAttempts` times (claims since the user's last explicit Retry,
`job.attempts`, default 5; a claim whose run recorded an outcome, a failure or a graceful
handback of a job still held, is given back, so only runs that ended without one count); then
the next poll fails it
(`job.error.attempts`) with its handler's cleanup, so a job whose runs never record an outcome (a
step that ends the JVM) isn't rerun every lease forever. Implicit resumes (the round form again,
"Distribute new files") keep the count and refuse a job given up this way. A handler's `onRetry`
marks what its last run may have left stale, and the first resumed step recounts it (the
distribution's `imagesBefore` follows the round's other files, `othersBefore`, while its own
files are checked exactly, `ownBefore`). *Why:* a request that held a thread and a
transaction for minutes hit Play's and Apache's timeouts and blocked other admins (background
distribution and import, `c3f8e68b`, `7e20a35d`).

**5.5b Writing a job.** The generic `job` table (V60): `services.jobs.JobScheduler` runs one
short step (one transaction) of a job at a time on its own pool (`jobs.*` in
`application.conf`), taking turns between contests and jobs, with per-kind concurrency limits
and a lease (`owner`, `heartbeat_at`). A `JobHandler` per kind does the steps:
`round_distribution` (`services.distribution.RoundDistributionHandler`, the single fill path for
a new round, a resubmit and "Distribute new files"), `round_image_check`
(`RoundImageCheckHandler`: repairs `round_image` against the votes, a round's by its admins or
every round's and the criteria rates of no vote by root), `round_source_preview`
(`RoundSourcePreviewHandler`: a distributed round's source or filter change previewed, read only, with
its own dedupe key, R2b), `round_membership` (`RoundMembershipHandler`: a previewed source or filter change
applied to a distributed round under the round's dedupe key, its round paused meanwhile, R4), `round_rebalance`
(`RoundRebalanceHandler`: a juror's add, a reassign, and a change of the jurors per file, R5, under the round's
dedupe key, its round paused meanwhile), `round_conflicts` (`RoundConflictsHandler`: a round's conflicts of interest
disqualified, or its disqualified files requalified, `jobs.roundConflicts.chunkFiles` files a step, under the round's
dedupe key, its round held meanwhile (an open one paused for its jurors, as the other kinds that hold a round: part 3),
queued under the round's lock by `RoundConflictsService` for the Disqualified
tab's buttons and the round form's tick; docs/plans/2026-12-06-disqualify-open-round.md: each window checks its own
files in its transaction after its writes and, on a mismatch, throws `JobScheduler.StepCheckFailed`, so that the
window's writes and its cursor roll back together and the job fails with the check's key and a reference; never a
`StepResult.Failed` after a step's writes, which would commit them with the old state), `contest_thumb_switch`
(`ThumbSwitchHandler`: "Switch to standard sizes", a contest's files' standard sets filled 50 a step, then the contest
flipped, under the contest's dedupe key), `thumb_prefetch` (`ThumbPrefetchHandler`: the paced prefetch of a round's
jurors' thumbnails at their screens' widths, a follow-up of the jobs that give them files and of a switch's flip, one per
round under its dedupe key; a request while it runs sets its state's `rescan` under its row lock,
`JobJdbc.updateState`), both fetching (`FetchingJobHandler`: the fill on the fetch lane, outside the transaction), and
the import jobs. A round being
created stays hidden from jurors (`round.distributing`) until its count check passes. A handler
has a `kind` and a `step(job, ctx)` doing one bounded chunk in the transaction of its
`StepContext` (the job's row locked), returning `Continue`/`Done`/`Failed(JobError, …)` with the
state to resume from; `prepare` (outside any transaction) or a `FetchingJobHandler` for external
calls; `onFailed`/`onCancelled`/`onRetry` undo and redo in the same transaction as the status
change; cache invalidation via `ctx.afterCommit`. Register it in `modules.JobSchedulerProvider`.
Tests run jobs inline (testing §1.3).

**5.6 Blocking JDBC and the pool budget.** JDBC blocks its thread: actions with database work
run on the blocking dispatcher (`SecuredController.withAuthOn(blocking)`, `blocking-dispatcher` 8
threads; `vote-dispatcher` 4; `sign-in-dispatcher` 4; job workers 2 + fetch workers 2), never on
Play's default pool. The votes have their own dispatcher since the airtight pause (§7.1): their
gate may wait up to `Round.VoteGateWait` (`wlxjury.votes.gateWaitSeconds`, 3 s) for a structural writer of the round, and on the
blocking dispatcher a few such waits would stall every gallery, form save and statistics page.
The trade-off: at most 4 votes run at once, the others queue behind them (a busy round's waits
delay the other rounds' votes, never the other pages). Together they stay well under Hikari's 30 connections, so a thread waits for a lock, not
for a connection (`connectionTimeout = 30 seconds`, then an error). A new dispatcher or pool
size is checked against that budget. *Today:* `ImageProxyController.scala:104` runs its lookup
as `Future(blocking(…))` on the default execution context (§11, V9).

**5.6a The mappers' column names are read at the start.** ScalikeJDBC reads a mapper's column names (a
`SQLSyntaxSupport` object without `columnNames`: all but `ImageJdbc`, whose `ImageColumns` `ImageColumnsSpec` checks; it lists its own columns to keep V118's
first-upload columns (`first_upload_ms`, `original_uploader`, `first_upload_checked`) out of every `i.result.*` and
the finders' selects, since only the first-upload code reads them, with SQL of its own (kept 2026-12-23))
from the table's JDBC metadata at its first use, on a connection of its own from its pool (`NamedDB`), never the
caller's session, and keeps them for the JVM by pool name and table; threads that miss at once each read. Read there,
the first query of each table after a start holds a request's connection and borrows a second one, out of the
margin §5.6's budget keeps in Hikari's 30. So the start reads them all, one after another, before
the app serves: `modules.DatabaseMigrations`, after the migrations, through ScalikeJDBC's default pool (Play's,
which `PlayDBApiAdapter` registers; built first there), and what uses the database at the start comes after it
(its constructor dependency, `MigrationOrderSpec`). The list is `db.scalikejdbc.MapperColumns.Mappers`: a new mapper
goes in it (`MapperColumnsSpec` finds every mapper in the compiled classes and fails on one missing). A table it can't
read (a missing table, or no connection) fails the start, as a pending migration does, with
`column_names_unreadable table=… error=…` logged (the table and the error's class only) and the table in the
exception, the error its cause; `column_names_loaded mappers=… millis=…` is logged at INFO otherwise (the production
logback names the logger, `ProductionConfigSpec`). The tests read them once per fork
before any example (`SharedTestDb`; `QueryPlanSpec`'s own database after its migrations, `plans.PlanDb`), and their
pool refuses a mapper's read inside a session (testing §2.4a).
They come from the app's database only, because every URL says `nullDatabaseMeansCurrent=true`. ScalikeJDBC 4.3.5
asks the driver with no database named: `DBConnection.getAllColumns` passes the connection's catalog only when
`getDatabaseProductName` is `MySQL`, and MariaDB Connector/J 3.5 reports `MariaDB` for a MariaDB server, so it calls
`getColumns(null, null, table, "%")`, and `getTables(null, null, table, …)` for its check that the table exists.
The driver (`DatabaseMetaData.databaseCond`) adds no database condition for a null database unless the option is on,
so the read would cover every database on the server the account may see: another database there with tables of the
same names (a restored copy, a staging copy, a migration spec's scratch database) would add its columns to the
mapper's, or pass the existence check for a table missing from the app's. With the option on, a null database means
`database()`; the option changes nothing else (only that condition reads it; a named database, and `%` as a pattern,
are as before), and Flyway names its schema (`MySQLTable.exists`) and HikariCP reads no metadata. The URLs:
production's (`conf/wlxjury/production.conf`) and the release default (`conf/application.conf`, development), both
pinned by `ProductionConfigSpec`, and the tests' (`SharedTestDb`, `test/resources/application.conf`;
`CurrentDatabaseColumnsSpec` proves the effect as root, while the tests' own account sees only its database).
The setting can be reconsidered once a ScalikeJDBC release passes the catalog for `MariaDB` too
([scalikejdbc#3012](https://github.com/scalikejdbc/scalikejdbc/issues/3012)).

## 6. Isolation

**6.1 READ COMMITTED on every connection** (W1). Production's pool:
`db.default.hikaricp.transactionIsolation = "TRANSACTION_READ_COMMITTED"`
(`conf/application.conf:101`; `production.conf` must not override it: `ProductionConfigSpec`);
the tests' pools the same (`test/resources/application.conf`, and `HikariTestPool`, at READ
COMMITTED unless asked otherwise). `/ready`
answers 503 unless a pooled connection reports `READ-COMMITTED` (`ReadinessCheck.isolation`;
`ReadinessControllerSpec`, `ReadinessDatabaseSpec`). Write-path §4 (b): −60 % deadlocks. A criteria
vote depends on it (`CriteriaRate.rateCriterion` sums the vote's rates by a plain read after its
locks, so it sees the latest committed rates; `CriteriaRateSpec`). The counts' recompute depends on it (a plain read of the votes after its locks) and checks it in
each window's transaction (`@@tx_isolation`; MariaDB 10.6 has no `@@transaction_isolation`): at
another level it writes nothing and logs `round_counts_skipped reason=isolation` (round-images
§16).

**6.2 What it implies.**
- **No gap locks for reads.** A locking read or a searched `UPDATE`/`DELETE` locks the rows it
  finds, not the gaps: "no such row yet" is not protected. Uniqueness is a unique key (§2.3),
  never a `FOR UPDATE` that found nothing. **But** duplicate-key and foreign-key checks still
  take next-key (gap) locks at READ COMMITTED: `INSERT` into a unique index, `INSERT IGNORE`,
  `ON DUPLICATE KEY UPDATE` and `REPLACE` lock the duplicate's index entry and the gap before
  it, and a child row's FK check share-locks the parent (`vote.page_id` → `images`). So
  neighbouring upserts can still deadlock: the criteria vote's upsert
  (`CriteriaRate.scala:63-64`) is why its sum is a plain read (`:65-69`).
- **The vote moves' accepted limit: the duplicate check past an entry not purged yet.** It is the locks a vote move
  takes outside its own rounds (accepted, 2026-12-07; widened by the maintainer 2026-12-23 to the separator case below, so to any insert of a key that is a leaf page's separator; master has it too; no statement can avoid it while a vote moves
  between two tables with the key `(page_id, jury_id, round_id)`):
  - **When.** A vote is inserted into `vote` (a move back) or into `vote_aside` (a move aside) while an entry of its
    key in the unique index is still marked deleted: the same vote was moved the other way and InnoDB's purge has
    not removed the entry. Purge lags a few milliseconds behind a commit, and longer while an old read is open on the
    server.
  - **What is locked.** The insert checks for duplicates past that entry and takes next-key locks (the entry and
    the gap before it) on each entry marked deleted that it passes, and on the entry after them: the next one present
    in key order. That is the same juror's vote of the file in the next round, else the next juror's, else the next
    file's first vote, in any round. Shared locks for the `INSERT` into `vote`, exclusive for the `REPLACE` into
    `vote_aside`; held until the move's commit.
  - **What waits.** A delete or a move aside of the vote that entry belongs to; and an insert into a locked gap: a
    move back of the same file in a neighbouring round (a requalify there), a distribution's new row for the file in
    another round. A juror's vote does not wait (its `UPDATE` doesn't write that index).
  - **It can deadlock, not only wait** (the review's probe of 2026-12-07). Two workers moving the same 10 files back
    and aside, one in round 2 and one in round 3, 150 times each: 4 deadlocks, also without a held read. One's `DELETE … FROM vote_aside` of round 3
    waited for an entry of `vote_aside`'s key the other's `REPLACE` check held, while that one's `DELETE … FROM vote`
    of round 2 waited for an entry of `vote`'s key the first's `INSERT` check held. No vote is lost: the victim is
    rolled back whole and retried (`JobScheduler`'s transient retry, `WriteTx`).
  - **Also with nothing marked deleted, at a leaf page's separator** (found 2026-12-22, `VoteMovesLockSpec`'s CI
    failures; accepted as part of this limit by the maintainer 2026-12-23: the waits are short, a deadlock's victim is
    rolled back whole and rerun, and neither way out below is built for it). The reruns are bounded: a job step reruns
    a transient error up to `transientRetries` times (3 by default, `JobScheduler`), then fails its job
    (`job.error.crashed`), which an organizer retries from its row; a request's `WriteTx` makes 3 attempts (§7.5). Where the vote's entry was the first of a leaf page of the unique key when InnoDB split the page there,
    the parent keeps its key as that page's separator after the entry is moved and purged. An insert of the same key
    matches the separator on every column of the key, so InnoDB checks for a duplicate though there is none: from the
    previous page's end, shared next-key locks on that page's supremum and on the page's first entry now (the same
    juror's vote of the file in the next round present). Seen: a move back of a file's votes in round A, held open,
    locked its vote in round C, and a move back of the file in round B, inserting into that gap, waited;
    `History list length 0`, purge done to the transaction id counter. The same "what waits" applies, whatever purge
    does. The match is on the key's three columns `(page_id, jury_id, round_id)`, not the row's id: any insert of a
    key that is a separator meets the check, a moved vote and also a vote deleted and created again with a new id (a
    distribution, a rebalance). Production's indexes have a separator for every leaf page. Of the ways out below, not
    moving rows avoids it for the moves only; keys that start with the round leave it only for the round's own
    neighbouring entries and its last. The same case for `vote_aside`'s `REPLACE` (exclusive locks) is not pinned by
    a spec.
  - **A wait inside a statement that holds a table's AUTO-INC lock is a deadlock with any other insert there.** An
    `INSERT … SELECT` or `REPLACE … SELECT` into a table with an `AUTO_INCREMENT` column takes the table's AUTO-INC
    lock at its first row, also when it writes the ids itself, and at `innodb_autoinc_lock_mode` 1 (MariaDB's default,
    production's and the tests') holds it to the statement's end. A wait of that statement for one of the locks above
    (on another file's entry, which a transaction holds that has not committed) then makes that transaction's next
    insert into the table wait for the AUTO-INC lock: a cycle, though the two touch neither each other's files nor
    rounds. Found on CI 2026-12-27 (`DeletedFilesSpec`, two examples' moves aside of neighbouring files: one
    re-deleted file's `REPLACE` waited for the next file's entry in `vote_aside`, whose move went on to its next round
    and waited for the AUTO-INC lock). **Fixed for `vote_aside` in V132**: its `id` has no `AUTO_INCREMENT` (a row
    aside keeps its vote's id; nothing else writes the table), so a move aside takes no table lock and the first move
    only waits. `VoteMovesLockSpec` holds it ("a move aside of the next file, held open between two rounds"; without
    V132 it deadlocks in every run). `vote`'s counter stays: a move back's `INSERT … SELECT` holds it the same way,
    and the cycle's victim, which gets error 1467, is run again as a deadlock's (§7.5, §11 V12).
  - `VoteMovesLockSpec`'s accepted-limit examples hold two typical cases (a move back in the next round and a delete
    of the next round's vote wait; a juror's vote does not), with purge held back, and the separator case (the key's
    last leaf page filled so that the file's round A vote starts the next, `INNODB_BUFFER_PAGE`; purge waited for);
    its other examples wait for purge first, on emptied tables.
    The two ways out, neither built, are in the conflicts job's plan ("As built: part 1", open points).
- **Each statement sees the latest commit.** Two plain reads in one transaction can disagree;
  a value a write depends on is read with a lock (§7.4) or re-checked in the write's `WHERE`.
- **Subqueries in writes don't lock.** `INSERT … SELECT` and `UPDATE … WHERE (SELECT …)` read
  their source consistently, unlocked: a check there doesn't stop a concurrent writer. Lock,
  then write: the juror vote reads `round_user` and `round_criterion` `LOCK IN SHARE MODE`
  before its `UPDATE` (`VoteJdbc.scala:190-200`; C2 F2).
- RR-era locking reads ("as committed now") stay correct.

**6.3 Binlog.** With `log_bin` on, `binlog_format` must be `MIXED` or `ROW`: `STATEMENT` with
READ COMMITTED refuses writes. Pre-deploy: `SELECT @@log_bin, @@binlog_format;`.

## 7. Locking and deadlocks

**7.1 Lock order.** `job` (a step's own row) → `round` → `images` → `vote` →
(`round_user`, `round_criterion`: share-locked by a vote after its row) → `criteria_rate` →
`vote_aside` → `round_image` → `round_image_dirty` → `round_image_event` (round-images §5,
§15 and §16, write-path §8). A juror's vote whose rate changes marks its file last
(`RoundCounts.markFile`: an upsert of its `round_image_dirty` entry, an exclusive record lock;
not `INSERT IGNORE`, whose shared lock deadlocked votes re-inserting an entry the recompute had
just deleted); it never locks `round` for update, nor `round_image`. **The airtight pause**
(the maintainer's decision of 2026-12-01): the gallery's and the large view's votes and rating
clears (`VoteJdbc.rateIfOpen`, `CriteriaRate.rateCriterionIfOpen`) read their round row first,
`LOCK IN SHARE MODE` (`Round.voteGate`), and write only if it is open to jurors as committed now:
`round` (shared) → `vote` → … A job's freeze, under the round's `FOR UPDATE`, waits for the votes
in progress, and a vote after it waits for the step's commit and finds the round paused. Votes
share the lock; the gate reads only the round's columns under it (whether a closed round is
paused, a `job` lookup, is a plain read after it: `job` comes before `round`). The same statement
reads the round's rating (`rates`), compared with the one the vote's page showed: another one
refuses the vote before any `vote` row is read (`VoteGate.RatingChanged`). Every vote names its
page's rating; a request that names none is refused by its controller before the gate (the
maintainer's decision of 2026-12-05), so no vote reads `contest_change`. The counts' recompute locks the round
(a file window shared, `LOCK IN SHARE MODE NOWAIT`, beside the votes; a full recount for update,
`FOR UPDATE NOWAIT`), then a window's `round_image` rows, then their dirty entries, and reads `vote`
plainly; a bulk writer bumps its round's `counts_gen` under the round lock it holds. A
criteria change (`RoundCriterion.update`) locks the round and its votes before writing
`round_criterion`, so it never waits on a vote holding them. Within a table in key order:
rounds by id, files by `page_id`. `round_image` last in every transaction but for a
disqualify's or requalify's events (V88), inserted after its rows (`RoundImageEventJdbc.record`,
called by `RoundImageJdbc.disqualify` and `requalifyRows`; the round held for update, so the
insert's foreign key check on `round` waits on nothing); `criteria_rate` written only while
its vote row is locked.
Round file sources (V117): `round_source`, `round_source_input` and `round_source_file` come after
`round`. Saving a source (a round's creation or re-apply, `RoundSourceSnapshot.write`, under the
round's lock): `round` → `round_source` → `round_source_input` (older versions deleted last, with
their lines and files by the foreign keys; no job of the round runs then). A list's lookup in the
fill (`RoundDistributionHandler.resolve`): `job` → `round` → `images` (the rows of the files whose
first upload it records, V118, for update in page order, in one set; then a new eligible file
inserted) → `round_source_file` → `round_source_input`. Neither takes the other's tables in the
other order, and a save and a fill of one round never run together (the round's lock and its one
active job). Recording first uploads (the resolve step, an import, "Add files", the backfill) locks
only `images` rows, in page order and in one set with the files the step locks anyway, before it
inserts any, never the files' rounds: upload facts are not round membership.
A Commons category source (R6b, V122, `commons_category`) has its files listed on Commons in the fill's (or source
preview's) `prepare`, outside any transaction, then written as its version's lines by one step
(`RoundDistributionHandler.intakeStep`): `job` → `round` → `round_source_input` (up to 100,000 lines in JDBC
batches of 1,000, only while the version has none, read again under the round's lock); its lookup is then the
list's above. That step writes all the lines in one transaction, as saving a pasted list of 100,000 lines does
(`RoundSourceSnapshot.write`, above), and is not split across steps: a version has all its lines or none, which is
how the next run knows whether to list the category (`DistributionSource.needsIntake`); a split would need a
"listed completely" mark on the version. "Distribute new files" on such a round writes a new version of the same
source in its queueing transaction, as a save does: `round` → `round_source`.
"Also add these files to the contest's files" (R6a, `RoundDistributionHandler.alsoToContest`,
`ImageService.linkToContest`): a fill's List step (an add's extra files, ticked) links the files it admits
after their `images` rows and before the round's own rows: `job` → `round` → `images` → `category` (the
contest's own, added if missing; a concurrent add's duplicate key is read again) → `category_members` (a
switching contest's previous files copied) → `contest_jury` (the contest's row, only when it switches to its
own category) → `category_members` (the links) → `vote` → `round_image`. The round's stored setting (V123,
`round.also_to_contest`) is applied by the fill's `link` step after its last adding step: `job` → `round`
(`RoundWrites`, for update) → the round's `in` files outside the contest's category, read plainly (no
structural writer of the round runs under that lock) → `category` → `category_members` → `contest_jury` →
`category_members` → `contest_change` (what it added, path `to_contest`, in its last chunk); it writes no `vote`
or `round_image` row. One bounded chunk a step (§5.5b): the next `jobs.roundDistribution.linkChunk` files (5,000)
after its keyset cursor, the first chunk also switching the contest to its own file list. Two rounds' searches may
switch one contest at once: both copies and updates are idempotent (the same own category), and both log the switch. An import takes `images` → `category_members` too, and its queueing writes `category`
and `contest_jury` with no round held, so neither waits on the other in the opposite order.
A source preview (R2b, `round_source_preview`) has its own dedupe key, so it runs beside a fill of the
round: "a save and a fill never run together" does not cover it, and its writes are only its job and
its list's proposed version (V120, `round_source.preview_job_id`, never the round's current source).
Its POST cancels an earlier failed preview in its own transaction (as Cancel below), then queues in
another: `round`, then the job's insert, then `round_source` (the round's earlier proposed version
deleted, a list's written with its lines). Its Cancel (and that cancel of the POST): `job`, `round`,
`round_source` (the job's proposed version deleted, its lines and files by their keys); its Retry of a
list: `job`, `round`, `round_source_file`, `round_source_input` (the lookup undone). Its `resolve`
step (a list's lookup, the fill's code) takes the fill's order: `job` → `round` (`RoundWrites.lock`,
briefly: it blocks no vote, which never locks the round, §7.2, but the counts' recompute, which locks
the round for update, waits for it) → `images` → `round_source_file` → `round_source_input`. Its other
steps lock only their own `job` row and read plainly.
A preview's `uploads` step (a round with an upload-date rule) records first uploads as a fill's does:
`job` → `round` → `images` (page order), and a list version's `unknown` files' dispositions.
R4's apply of a source edit (`round_membership`, `RoundMembershipHandler`, the round's dedupe key):
its queueing transaction locks the round, its previous rounds (stored and proposed), the rounds it
leaves out and those leaving it out, in id order, then inserts the job. Its `uploads` step is the
fill's. Its `pause` takes `job` → the round and the previous rounds it reads, by id (then their
freeze). Its `commit` step: `job` → the round(s) by id → `round_source` (a new version, or a list's
proposed one promoted) → `images` (a list's: the shared rows its fills need, inserted with their first
uploads, `RoundSourceSnapshot.insertSharedRows`) → `contest_change` → then the first `remove` window's tables below. Each
`remove` window: `job` → the round(s) → `images` (the window's failing files, share mode, page order)
→ `vote` (their rows `FOR UPDATE`, by page and id) → `criteria_rate` → `vote_aside` (the votes moved
aside) → `round_image` → `round_image_event`, as `RoundConflicts`' disqualification. Its `verify`:
`job` → the round(s) → `round_source` (the old versions pruned) → the follow-up job's insert. Root's Abandon of
a job failed after `commit` (`RoundMembershipService.abandon`, its own transaction): `job` → the round(s) →
`round_source` (the versions past the three kept pruned) → `contest_change` → the job's update. The
planned undo (docs/plans/2026-11-30-round-membership-apply.md §8) would take `job` → the round(s) →
`images` (for update, page order) → `vote` → `vote_aside` → `criteria_rate` → `round_image` →
`round_image_event`, as `RoundConflicts.requalifyLocked`, then `round_source` and `contest_change`.
R5's change of a round's jurors per file (a `round_rebalance` job of action `quorum`, the round's dedupe key,
docs/plans/2026-11-30-round-quorum.md): its queueing transaction locks the round, reads the figures plainly,
then inserts the job. Its `stop` (the commit): `job` → `round` (`lockRun`, then its freeze and its new N) →
`contest_change`. Each `trim` window: `job` → `round` → `images` (the window's files, share mode, page order) →
`vote` (all their rows in the round `FOR UPDATE`, each file by one lookup) → `criteria_rate` (share-locked, then the removed rows' rate-0
rates deleted) → `round_image` (`syncPairs`). Each `fill` window, as the distribution's top-up (both through
`RoundTopUp.window`): `job` → `round` → `images` (share mode, page order) → `vote` (inserted) →
`round_image` (`addVoted`). Root's Abandon of one failed after its commit: `job` → `round` →
`contest_change` → the job's update.
A round's conflicts of interest disqualified or requalified as a job (`round_conflicts`, `RoundConflictsHandler`, the
round's dedupe key): its `pause`: `job` → `round` (`lockRun`, then its freeze) → `contest_change` (its start entry,
once). Each `apply` window of a disqualify, `RoundConflicts.disqualifyLocked` with the window as `only`: `job` →
`round` → `vote` (the window's conflicts' rows `FOR UPDATE`) → `vote_aside` (the rows `REPLACE` drops: an older row of
a moved vote under another id, joined from the rows aside to `vote` by its unique key) → `criteria_rate` (theirs) →
`vote_aside` (`REPLACE … SELECT` from `vote`) → `vote` (deleted) → `round_image` (`RoundImageJdbc.syncPairs`: `vote` and
`vote_aside` share-locked for the files, then their rows) → `round_image_event` (`ImageJdbc.moveVotesAside`); of a
requalify, `RoundConflicts.requalifyLocked`: `job` → `round` → `images` (the window's `dq` files for update, page
order) → `vote` (the files' rows in the round `FOR UPDATE`) → `vote_aside` (the files' rows aside `FOR UPDATE`) →
`vote` (the same votes of those rows, by `vote_page_jury_round_uidx` with all its columns bound, each row aside
driving) → `criteria_rate` → `vote` (the rows back, inserted) → `criteria_rate` → `vote_aside` (deleted) →
`round_image` → `round_image_event` (`ImageJdbc.moveVotesBack`). Each statement of both joins from the window's
files to `vote` and to `vote_aside` through the index that starts with the round, named in the statement, one lookup
by round and file for each file (§7.3a): the round's own rows of those files, at any size of the tables. Two reads
are not through that index, and reach single rows: the same vote in `vote` of a row aside, by the unique key with
its three columns bound, and, in the plain read of the rows whose rates go, `vote` by id. The locks either takes
outside its round are the engine's (§6.2: the insert of a row whose key's entry is still marked deleted). A move of
more than 500 files repeats the order within its transaction: `vote` → `vote_aside` → `criteria_rate` → `round_image`
once per 500 files (`ImageJdbc`'s `inChunks`), the archive of deleted files once per round as well, with
`RoundImageJdbc.markVotelessDeleted` between a round's chunks and the next round's (the restore:
`restoreVoteless` between its chunks), so a later chunk's `vote` comes after an earlier one's `round_image`: safe,
because every writer of these rows holds the round's lock, and overlapping archives or restores serialise on the
round and image rows before any vote lock. Its
`verify` (the invariants only: each window checked its own files): `job` → `round` (its release) → `contest_change`;
the queueing transaction (`RoundConflictsService.queueIn`): `round` (`lockRun`) → the job's insert; `onRetry`: `job` →
`round` (the refusals read, a freeze left by a failure released); `onFailed`
and `onCancelled`: `job` → `round` → `contest_change`. (The round form's distribution asked with the job as its
follow-up, and the lock order of that last step, went with the combined save on 2026-12-09; a job an older build stored
with it runs as above.) A Start or Stop of the held round (`Round.setActiveOutcome`)
locks the round first too, so it falls between two windows.
The round's change log entries of a distribution's end and of the jury's changes (`RoundChanges.event`, an insert,
no read) come after the round's lock and the locks the step takes on the round's own rows, as the entries above; no
lock is added. A juror's add or a reassign at its first `stop`: `job` → `round` → `users` (shared) → `round_user` →
`contest_change`. Its end: `verify`'s Done, `job` → `round` → `contest_change`; `onFailed` and `onCancelled`, `job`
→ `round` → `round_user` (a Cancel puts the juror back) → `contest_change`. A pause or resume: `round` →
`round_user` → `contest_change`. A distribution's end in `complete` and `endFill`: `job` → the rounds (updated) →
`contest_change`, before `settleFiles`'s `vote` and `round_image`; in `onFailed` and `onCancelled`: `job` → the
rounds → `to_contest`'s entry and this one (`contest_change`), before `end`'s `settleFiles`.
Accounts (the account join plan's J-2): `users` (ascending id) → `user_contest`,
`account_token` come before `round` in a transaction that holds both (an account join's step,
`AccountJoinHandler`, and the retirement it ends with, `AccountRetirement.retireIn`): `job` →
`users` → `user_contest` / `account_token` → `round` → … as above. A round-first transaction never
inserts a `round_user` row for an account in an active join (`AccountJoinJdbc.joining`, read
before and after the users row's shared lock, `User.lockLive`, which the join's start takes
exclusively): adding a juror, its "stop" phase and a review's jury refuse it, round creation
(users-first) leaves the retiring account out.
Jury memberships re-checked (the remove-member plan's PR 1): a path that gives a juror tasks (round creation, a
review's jurors, adding a juror and its "stop", a reassign and its "stop", a jurors per file fill) takes, after its
`round`, the jurors' `users` rows in share mode (ascending id), then their `user_contest` rows of the round's contest in
share mode (`User.lockLiveJurors`, every users row before any membership), before `images` and `vote`. A role change
takes the account's `users` row for update, then, only away from a stored Admin role, the contest's Admin
`user_contest` rows for update through `(contest_id, role)` (`UserContestJdbc.lockAdmins`, the last-admin guard), then
writes the membership; it locks no round. Edit user's save: `users` → `user_contest`. Every transaction that writes
both `users` and `user_identity` takes the account's `users` row first (`User.lockRow`, or the join's and the
invitation's own locks), then `user_identity`: a sign-in by a linked identity (`IdentityLinker.known`: the identity read
again under the lock, then touched), a sign-in's link to the account chosen or found by its wiki name or verified email
(`linkChosen`, `linkByName`: the account read again under the lock, for the chosen one root and a held
series grant checked on it, and without a proof that nobody has ever held it, `User.unclaimed`; `linkByEmail`: that
the address is still the account's and verified), a link from the own
profile (`linkOwn`), root's unlink of an account's
identities with its password reset (`UserController.unlinkIdentities`) and one's own unlink (`OAuthController.unlink`),
both of which end the account's sessions (`users`) after the unlink, an edit's change of the wiki account, an admin's
change of the email (`UserService.changeEmailByAdmin`), a proof of the email (`AccountTokenService`) and a join's last
step. Its reverse (the unlink's `user_identity` index locks, then `users`) deadlocked with a chooser's link. An invitation's acceptance:
`users` → `account_token` (its links marked used) → `user_contest` (the Admin rows of every contest whose Admin
membership its roles would lower, in contest id order, then the memberships written) → `account_token` (the unused
links revoked). A role change and a round path on the same
juror meet on the `users` row: the one that comes second waits for the first's commit.

**7.2 Round first** (W2). A structural write (inserting, deleting or moving votes or aside
rows, `round_image` rows, criteria, monument copies) locks its round(s) `FOR UPDATE` first, in
id order: `RoundWrites.lock` (`RoundWrites.scala:68`). A writer that starts from files locks
the files' rounds (`lockForFiles`, `:89`), then the files (`lockFiles`, page order);
`lockMissing` takes a round the lookup missed (out of order: a deadlock it causes is retried).
The DAO's structural writers `require` the recorded locks at run time (`requireRounds`,
`requireFiles`; `RoundWritesGuardSpec`); a raw write elsewhere fails
`security.data.StructuralWritesSpec` until listed with the lock it takes. Juror votes are row-level
and never lock the round for update; they share-lock it (the airtight pause, §7.1), so a
structural writer's `FOR UPDATE` waits for the votes in progress and blocks new ones until its
commit: keep structural transactions on an open round short (one window a step). A vote's gate
waits `Round.VoteGateWait` at most (`wlxjury.votes.gateWaitSeconds`: 3 s in production, from 1 to 10
whole seconds, checked at start; the tests' config 1 s), then answers "paused, reload shortly"
(`VoteGate.Busy`), and the votes run on their own `vote-dispatcher` (§5.6). An example whose vote waits
at the gate for a holder it then releases runs at production's wait (`testkit.GateWait`), not the tests' 1 s. The counts' file
window shares the round too (`LOCK IN SHARE MODE NOWAIT`); only the full recount takes it for
update. The rare deadlock stays possible where a writer locks a round out of order
(`lockMissing`, a restore's `moveVotesBack` that finds a round the lookup missed) while a vote
holds it shared and waits on a vote row the writer holds: one is rolled back and retried
(`WriteTx` for the vote, the job step's transient retry for the writer). The same for a counts'
file window, which shares the round and waits on `round_image` rows such a writer holds: rolled
back, its entries kept for the next tick. A full recount needs a moment with no vote in progress
on the round (`FOR UPDATE NOWAIT`); under steady voting it may find the round busy at several
ticks and runs at a later one. It is needed only after a bulk write bumped the round's
generation, and until then the lists read the votes (`RoundCounts.cleanGeneration`), so a late
recount costs read time, never a wrong count.

**7.3 Lock by primary key, sets in key order.** A single-row write finds its id with a plain
read and locks `WHERE id = ?` (h4, `VoteJdbc.rateIn`): locking through the secondary unique
key, then the clustered row, deadlocked with a delete that held them the other way round
(break 10). h4 narrows break 10 but doesn't remove it (a delete that found the row by another
index still meets the juror's statement), so the juror vote keeps `WriteTx`'s retry. Guard:
`db.VoteRowLockSpec` (a tripwire for the pre-h4 literal SQL). A set of rows is locked with one
`ORDER BY <key> FOR UPDATE` (`ImageJdbc.scala:311`), never row by row in listing order
(break 3, h2).

**7.3a A statement that locks or writes votes by round and file joins from its files, through a named index.**
`vote` and `vote_aside` each have an index that
starts with the round (`vote_round_page_rate_idx`, `vote_aside_round_page_rate_idx`: `round_id, page_id, rate`) and one
that starts with the file (`vote_page_jury_round_uidx`, `vote_aside_page_jury_round_uidx`: `page_id, jury_id,
round_id`). Both serve `round_id = ? AND page_id IN (…)`, and the second holds every round's entries of the files: a
locking read or a write through it locks them, and their rows, and keeps the locks until commit, at READ COMMITTED
too (a row that fails the rest of the `WHERE` is not released when it was read through a covering secondary index).
Which of the two the optimizer takes changes with the tables' sizes and with the select list (one more column made
the file's index the only covering one). Naming the round's index (`FORCE INDEX (…)`) is not enough while the files
are an `IN (…)` list: under the name the optimizer still chose, by size and statistics, to read the round alone (500
files of a round of 1,300 votes: every vote of the round locked) or, for a list by file, the whole index (200 files of
1,200 rows aside: every row aside of every round locked). So the statement **joins from its files**: the files are a
table of one bound value (`VoteMoveIndexes.files`: `JSON_TABLE` of a JSON array of the ids, as `f`), and
`STRAIGHT_JOIN vote s FORCE INDEX (vote_round_page_rate_idx) ON s.round_id = ? AND s.page_id = f.page_id` reads each
file by one lookup of round and file (`ref`, both columns bound), whatever the sizes. A join that reaches one vote
from another table's row names the unique key and binds its three columns. Beside it:
- **No subquery on `vote` or `vote_aside` in a write.** Whether it is a lookup per row or the whole table read first
  is the optimizer's choice, and in a write its rows are share-locked. Read the keys plainly first, once the locks
  are held, or join in a fixed order (`STRAIGHT_JOIN`).
- **No subquery on `round_image` in a vote move's statement either: a key lookup, joined.** The restore's check that a
  row aside is not a disqualified file's was `NOT EXISTS (SELECT 1 FROM round_image dq …)`. On a young table's
  statistics the server materialized it, a scan of every row of every round, share-locked in the move's `DELETE`, and
  the restore deadlocked with the sync of other files and with a round's delete (#575). From about 2,000 rows it was
  a lookup (`unique_subquery`), but nothing pinned that. It is now `LEFT JOIN round_image dq FORCE INDEX (PRIMARY) ON
  dq.round_id = d.round_id AND dq.page_id = d.page_id AND dq.status = 'dq'` with `dq.round_id IS NULL`
  (`ImageJdbc.disqualifiedJoin`): one lookup of the row aside's pair through the primary key, at any size. Not in a
  locking read: `FOR UPDATE` locks every table of its join, which would lock `round_image` for update before
  `criteria_rate` (§7.1). So the move's locking reads take every row aside of the files, a disqualified file's too.
  The disqualified pairs are then read plainly through the same lookup, once those rows are locked, and the code leaves
  them out; a restored file's rows aside in a round where it is disqualified so stay locked for update until the
  commit. The move's last `DELETE` of the rows aside (`DELETE d … FROM` the rows with the join) still share-locks the
  one `round_image` row it looks up for each row aside (a multi-table `DELETE` reads its other tables with shared
  locks, also at READ COMMITTED): after `criteria_rate`, in §7.1's order.
- **No access by an `IN` list of ids.** A range or a scan by the table's size (90 ids of 153 rows: a scan of an index
  of `vote_aside`, every row locked). Keep the join from the files as the access, the ids as a filter beside it
  (`VoteJdbc.deleteInRound`, and the locking read of a round's votes by their ids, `lockInRoundByIds`). A vote's
  criteria rates are joined from the votes' ids, a table of one bound value too (`VoteMoveIndexes.ids`, as `v`),
  through the rates' named key: one lookup for each id (`VoteJdbc.deleteRates`). A row by its own id, where that is
  all a statement has (a vote that may be in either table, a rate of no vote), is a statement for each id
  (`VoteJdbc.archiveOrphanRates`: `WHERE id = ?` is one lookup at any size; the id key has no name to give, and a
  join from the ids with none read a table of one row whole), and its caller bounds how many a step takes (250 rates:
  §5.5). Measured on the jobs that had the lists (2026-12-08):
  - `SELECT … FROM vote WHERE id IN (…) ORDER BY id FOR UPDATE` (and the same on `vote_aside`) was a range of the id
    key under 1,000 ids; from 1,000 ids that were more than about half of the table it read the table whole through
    that key (`index`), kept every row locked and waited for another round's row that another writer held (1,000 ids
    of 1,003 rows and of 1,700, 2,000 of 3,500; not 2,000 of 3,900), also where the id key is `UNIQUE KEY id`;
  - `DELETE FROM vote WHERE id IN (…)` read the whole table where the list was a quarter of it, and waited for
    another round's row that another writer held;
  - `SELECT id FROM vote_aside WHERE id IN (…) FOR UPDATE` with 1,000 ids of 3,240 rows read a whole index and kept
    every row of every round locked;
  - a delete of `criteria_rate` by a list of vote ids read the whole table also with its index named.
- **The files' rows of `images` are locked the same way, by primary key** (`ImageJdbc.lockShared`: joined from the
  files through the table's `PRIMARY`, named; §7.3). Not through `images_page_monument_idx`: a locking read through
  it takes the index entry, then the row, and a writer that holds the row by primary key and then changes
  `monument_id` (`ImageJdbc.lockFiles`, then `updateIn`) takes the row, then the entry: error 1213 where the read
  by primary key only waits. `SELECT … FROM images WHERE page_id IN (…) … LOCK IN SHARE MODE` was, by the
  table's size and the select list: the whole table from 1,000 files (every file's row share-locked: a requalify of
  any round and the marking of a deleted file waited); with `deleted_at IS NULL`, the index of `deleted_at` (the
  entry of every file not deleted locked); for a short list of page ids alone, an index entry without the row.
- **No `SELECT DISTINCT … FOR UPDATE` to lock a set.** The server may read one index entry of each group ("Using index
  for group-by") and lock only those: select the rows, de-duplicate in the code.
- **Lists are kept under 1,000 values, and a move takes 500 files at a time.** From
  `in_predicate_conversion_threshold` (1,000) the server turns an `IN` list into a subquery, and a named index no
  longer decides the access: `VoteJdbc.votedByCriteria` read the whole of `criteria_rate` for 5,000 vote ids, every
  vote's rates share-locked, and asks 500 at a time now; a restore of 1,000 files as one list read `vote_aside` whole.
  The moves' callers pass any number of files (`ImageJdbc.archiveVotes`, `restoreVotes`, the moves in a round): each
  500 run the same statements, in the caller's transaction, and the lists of vote ids that filter a write are 500
  too.
- **A named index is part of the schema's contract.** The names are one list (`db.scalikejdbc.VoteMoveIndexes`): the
  statements take them from it, and the application checks at its start (an ERROR line) and in its readiness (503)
  that the schema has them, each with its columns in their order ([operations](../operations/practices.md) §2.1): an
  index of the name with other columns fails no statement, it makes the statement read other rows (the round's index
  without the file: every row of the round). A migration that renames, drops or rebuilds one
  changes the list in the same PR (the statements fail otherwise, error 1176). Name only an index every schema has
  under one name (V82's, V83's `criteria_rate_vote_criterion_uidx`, V66's `images_page_monument_idx`, the primary
  keys of `images` and of `round_image`, which the migrations' schema and production's both have), never the
  `PRIMARY` of `vote` or `vote_aside` (V82: production's id keys differ, a `UNIQUE KEY id`): a locking statement
  that reaches a row by such an id alone takes one id (`WHERE id = ?`).

*Example:* `ImageJdbc.moveVotesAside`, `moveVotesBack`, the sync they end with (`RoundImageJdbc.syncChunk`, its
`round_image` rows too) and the read of criteria rates in a move back (`VoteJdbc.votedByCriteria`); the steps of
`RoundRebalanceHandler` (an added juror, a reassign, a change of the jurors per file) and of
`RoundImageCheckHandler`, through `ImageJdbc.lockShared` and `VoteJdbc.lockInRound`, `lockInRoundByIds`,
`votedByCriteria`, `deleteRates`, `deleteInRound` and `archiveOrphanRates`. None of their locking statements has a
list of ids or of files as its access, but one: `votedByCriteria` reads the rates of at most 500 votes as a range of
their key (measured: its own votes' rates only, at 5 of 8 up to 499 of 500 votes).
*Checked by:* `QueryPlanSpec`'s vote moves (each statement's access to both tables: the index, the access type and
the bytes of the key bound, round and file; on files that are in four rounds with three jurors, a small `vote_aside`,
and an archive and a restore of 1,100 files; a statement that several scenarios run is EXPLAINed for each, with that
scenario's own files, and a scenario that left no plan of its own move's statements fails by name; `round_image` in
the moves' own statements by one lookup of its primary key, round and file bound, never in a subquery, and the
restore must leave a plan of it), `VoteMovesLockSpec` (a juror's vote, a delete and a move of the same
file in another round are not blocked by a move held open; nor are the round's other files' votes, or another
round's rows aside, by an archive or a restore of 1,200 files); `QueryPlanSpec`'s handler locks (each of the
functions above on the same fixture: one lookup of its own row, no scan, no list as the access) and
`HandlerLocksSpec` (a juror's criteria vote in another round, a writer of another file's `images` row and the
marking of a deleted file are not blocked by a step held open; a step does not wait for another round's vote or
rate that another writer holds). *Why:* the conflicts job's reviews of 2026-12-06 and
12-07: master's restore read `vote` in two subqueries of its writes (shared locks on other rounds' rows, about
18,000 on the stress fixture); its rewrite by id lists made the page-first key the read's choice (the same files'
votes of every round locked for the step, a juror's vote in another round among them) and scanned the small
`vote_aside`; the statements with a named index and the files as a list still read a whole round, or a whole index,
at some sizes.

**7.4 `FOR UPDATE` or `LOCK IN SHARE MODE`.** Under READ COMMITTED a plain read holds nothing.
`FOR UPDATE`: rows the transaction writes, and parent rows that serialise writers (the round).
`LOCK IN SHARE MODE`: rows read to decide that must not change until commit, while other
readers proceed (the round row, `round_criterion` and `round_user` in a vote; the files' monument ids before
building vote rows, h6; the deleted files after the round, h5). A share lock later upgraded to
X deadlocks with a second upgrader: take `FOR UPDATE` at once if the row may be written.

**7.5 Retry a deadlock's victim only (1213, 1467), idempotent bodies only.** The runner's `write` (`TxRunner.write`,
`WriteTx`) reruns a deadlock victim up to 3 attempts: the whole transaction was rolled back. The victim gets 1213, or
1467 (`ER_AUTOINC_READ_FAILED`, SQLSTATE HY000) where its insert without an id waited for a table's AUTO-INC lock that
the other transaction's `INSERT … SELECT` held while it waited for a row (§11 V12). After 1467 from a timeout of that
wait only the statement was rolled back, but the rerun starts a new transaction all the same, as the failed one rolls
back on the throw. `DbErrors.isDeadlock` matches both by vendor code. A lock wait timeout (1205) rolls back
only the statement, after 50 s: request paths don't retry it. They do retry a 1467 that came from a timeout of the
AUTO-INC lock's wait, so a juror's add could wait up to 3 × the lock wait timeout; unlikely, as it needs two such
waits back to back. Job steps retry a victim and 1205 too
(`JobScheduler.isTransient`; its line names the code retried): each attempt is a fresh transaction with a fresh after-commit
buffer. Never retry inside a caller's transaction, nor after an unknown outcome (a connection
lost at commit): `Round.create` without a submit token would create twice.

**7.6 Testing a race: lock specs.** Hold the lock in one transaction, start the other on a
thread, wait until it blocks (`information_schema.INNODB_TRX`, `trx_state = 'LOCK WAIT'`,
read every 120 ms since the view refreshes only after 100 ms unread, 20 s at most, read as
root for PROCESS), assert nothing changed, release, assert the outcome. No sleeps. Check that
the spec fails without the lock (C1 M3). *Examples:* `CriteriaRateSpec`, `RoundImageLockSpec`,
`WritePathLockSpec`; `VoteMovesLockSpec` asserts the opposite, that a writer is not blocked (`LockWaits.blockedBy`
answers `done without waiting`), after InnoDB's purge has caught up (`SET GLOBAL innodb_max_purge_lag_wait = 0`: an
index entry still marked deleted makes an insert of its key lock the next entry, §6.2). "Not blocked" is checked
against the held transaction (`blockedBy`, its connection recorded): no transaction waits for a lock it holds, on any
table. A wait of InnoDB's own transaction or of one a spec before left is not the holder's: `lockWait`, which counts
any transaction of the server, could fail such an example with one. A wait `blockedBy` finds is named in its answer
(the connection, the lock's mode, table, index and key); that named the cause of its CI failures of 2026-12-22:
beside other examples' rows a page split of `vote`'s unique key fell at a file's vote, and the move back of that vote checked for a duplicate from the previous page's end,
locking the page's next entry (§6.2, the separator). It empties the tables before each example
(`CleanTablesEachExample`), so an example's few entries of each key go to a page with room for them and no split
falls among them, and one example builds the separator case on purpose. `HandlerLocksSpec` checks its held steps
the same way. Every lock spec waits through `LockWaits`, and reads the view only through it
(`LockWaits.asRoot`): a read within 100 ms of the last one gets that one's rows (and counts as a
read, so faster reads never see anything new), so the lock wait the example before saw, seen
again, once ended the wait before the waiter had asked for its lock (`RoundRatingChangeSpec`,
2026-12-05). So every read starts 120 ms after the JVM's last read ended, the first read of a wait
25 ms after it starts at the earliest (it was 200 ms, every time, before 2026-12-16). Where the example knows what its waiter must wait for (always where the order of two
waits is the point: a vote queued behind a waiting `FOR UPDATE`), the wait says so.
`LockWaits.rowLockWaits` counts only waits for that row's primary-key record lock in that mode
(`INNODB_LOCKS` through `trx_requested_lock_id`): it excludes waits on other rows, tables and
indexes, not another transaction's wait on the same row, so it proves which transaction waits
only with the waiter's connection (`of`, recorded in the waiter's transaction). Use it only where
the wait can be on that record alone: the waiter locks the row by primary key, or the holder holds
that record and no entry of another index (it locked by primary key and changed no indexed
column). Otherwise (the holder changed an indexed column, such as a vote's `rate`, or locked
through a secondary index, and the waiter's statement may read through one) use
`LockWaits.waitsFor`: a wait, on any index of the table, for a lock that the recorded holder's
transaction holds (`INNODB_LOCK_WAITS`). The other waits use `lockWait`. InnoDB grants a
new request on a row only if
no granted or waiting request on it conflicts (`lock_rec_other_has_conflicting`, MariaDB 10.6, which
has no other lock scheduling): a shared request made after an exclusive one is queued waits behind
it; one made before is granted beside the holders, and the exclusive one waits for it too.

**7.7 The stress harness.** `test/stress/WritePathStress.scala` (`db.stress.WritePathStress`,
a `main`, opt-in, never in `sbt test`): 17 production write paths on threads (the counts'
recompute, `recount`, since P2a), each as its own MariaDB user so a printed deadlock names its
pair, invariants checked at the end (5, the counts, after a final recount). Run it for a
change to a write path's locks; compare variants in one JVM (write-path §3; §11: 0, 1, 0
deadlocks over three 90 s runs). Two of its results are its own, not the code's:
- **A distribute's failed end check** (`job.error.distribute.left`, in phase `complete`: files
  of the round left without votes after its second pass; in results before that key,
  `job.error.count.mismatch` with a last argument 0). The test-only removals (`remove_image`,
  `set_round`, `remove_unrated`: `TestVoteWrites`) take a file's votes and keep its row `in`
  beside a running distribution, which no production writer does (the jobs that may leave a file
  without votes hold the round's dedupe key); a file left so behind a distribute's cursor in its
  first pass and again in its second fails that job's check, also through a Commons restore of a
  file they had left without votes (`DistributeEndCheckSpec`; 2 to 4 jobs in each of 6 runs of
  90 s, 2026-12-08). The harness tells such a failure from any other, with no read after the
  fact: each removal marks the files whose votes it took in its own transaction (the harness's
  table `stress_stripped`, `TestVoteWrites.Witness`), whatever gives a file votes again takes the
  mark off in its transaction, and the step that fails the check reads the files left and their
  marks in its transaction; each of them holds the round's lock. A failure whose files left are
  all marked is counted by job on its own line, not as its path's failure. One with a file no
  removal had stripped since it last had votes is its path's failure, printed with the files. A
  window of a distribute's pass that leaves a file it went over without votes is reported on a
  line of its own (a marked file a pass skipped would otherwise look like one stripped after
  it). Any other failed job is listed.
  **What a run can show.** With the removals, a distribute has files to give in almost every job
  of the removals' rounds, and a file left for another reason fails its path. Without them
  (`-Dstress.paths`) nothing leaves a file of a round without votes: the distributes have no file
  to give, and the end check cannot fail whatever the code does. The 2,567 jobs of 2 such runs
  with no failure (2026-12-08) show that the removals are needed for the failures, not that a
  distribution gives out every file. `-Dstress.unmarked=<paths>` checks the classification
  itself: those removals leave no mark, and the end checks they cause show as path failures.
- **The final recount is a recompute of its own.** The `recount` path's may hold a full recount
  part-way (a window found its round busy), which its next pass ends at the generation it began
  from: a round a bulk writer changed since stays not clean, its stored counts stale, until the
  pass after that (`RoundCountsLockSpec`), as in production, where the lists read the votes
  meanwhile (`RoundCounts.cleanGeneration`) and the next tick recounts. One `untilClean` on that
  recompute left such a round "not clean" with a drift of 2 to 1,997 files in 3 of 10 runs
  (2026-12-08).

## 8. Migrations

**8.0 DDL commits implicitly.** MariaDB commits before and after each DDL statement: a
migration is not a transaction, can't be rolled back, and a failure leaves it part-applied
(Flyway marks it failed; `wlxjury-release restore` is the way back). Hence §8.2–§8.3: a change
that must be all-or-nothing is one `ALTER` (V87 drops and re-adds `account_token`'s check in
one statement), and every other step is safe to run again. Such an `ALTER` either fails whole,
so a rerun starts from the state before it, or commits: it can't run twice (V87's `DROP
CONSTRAINT` names the old check, gone after the first run), so it is the migration's last
statement, or the steps after it are rerunnable.

**8.1 Names and order.** `V<n>__<description>.sql` only (Flyway silently skips what it can't
parse: V45a–V45g never ran). No `B` (baseline) files: from Flyway 9.21 the newest `B` builds
every empty database, and B44 didn't match V1–V44 (fresh databases failed at V51; flyway plan
§1). A baseline is cut deliberately with a schema diff against the replay, on 10.6 and 10.11.
Numbers are assigned at merge and renumbered on collision (roadmap, "Migration numbers").
Guards: `MigrationNamingSpec`, `MigrationsSettingsSpec`, `modules.MigrationOrderSpec`.

**8.2 Additive first, destructive last, each step rerunnable.** Add the new (columns, indexes,
tables) before old code stops using the old; rename or drop last (V82: index renames and the
FK swap on the old names, the atomic `RENAME TABLE` last). Each statement can be rerun after a
part-way failure: `IF NOT EXISTS`, `ON DUPLICATE KEY UPDATE id = id`, V85's reads of
`information_schema` that pick the statement for the state it finds.

**8.3 Step 0 refuses before changing anything.** Preconditions on production's data are
checked first and `SIGNAL SQLSTATE '45000'` stops the migration with nothing changed
(V83:51, "V83 stopped, nothing changed: …"); a failure leaves a failed Flyway row and the
deploy tool's restore path (V76's role query is run before the deploy for the same reason).

**8.4 Tested on production-like chains.** Production's history is not a fresh replay:
`FlywayUpgradeSpec` starts from 9.16.3's V70 and fresh-V82 databases (schemas and histories). A migration that touches legacy tables
gets an example there.

**8.5 Pre-deploy queries and rollback SQL.** Each migration's plan section lists read-only
queries run on production before the deploy (version, last Flyway row, the indexes and keys it
expects, rows it would refuse, views/triggers/grants on renamed tables: P0 §12), and the
roadmap's "Before any production deploy" links them. Rollback after `reopen` is SQL tested
forward, back (identical `SHOW CREATE TABLE`) and forward again, in `FlywayUpgradeSpec`'s check of
the migration, kept until a later release that migrates is deployed (§8.8). Until `reopen`,
`wlxjury-release restore` is the path.

**8.6 Online DDL, timed on a copy.** State `ALGORITHM=INSTANT`/`NOCOPY`/`INPLACE, LOCK=NONE`
so a statement fails rather than copies a large table (V56, V58, V82, V85); an FK on a large
table is added with `foreign_key_checks = 0` after a data check (V58, V65, V82). Time the DDL
and any backfill on production-sized data and record it (V82: ≤ 0.034 s on 1M rows; V85:
10.9 s on 3.07M rows). Backfills that don't fit a deploy window are jobs. A new, empty table
(V84 before its backfill, V88's `round_image_event`, V89's `round_image_dirty`) is a plain
`CREATE TABLE IF NOT EXISTS`: no copy, and its foreign keys only touch the parents' metadata.
Columns are added `ALGORITHM = INSTANT` with `ADD COLUMN IF NOT EXISTS` (V89's counts on
`round_image` and generations on `round`: metadata only, existing rows read the default). A
backfill a deploy needn't wait for is left to the app: V89's defaults mark every round dirty
and the background recompute fills the counts (round-images §16).

**8.7 Version-conditional DDL.** When a server version changes the meaning (10.6 parses
`DESC` in an index and ignores it), read `VERSION()` and `information_schema`, run the
statement by `EXECUTE IMMEDIATE`, and warn (`SIGNAL SQLSTATE '01000'`) instead of failing on
the old server (V85), with a startup check as backstop (`Migrations.galleryIndexState`)
and specs on both servers (`VoteGalleryIndexSpec`, `-Dwlxjury.test.mariadb-image`). A later
migration that changes such an index repeats the logic for every state (V99 does V85's swap
too), since an applied script can't change and its re-run would undo the later change.

**8.8 A data migration's spec goes once production has run it.** A spec of what a one-time
migration does to the rows it finds, or of the schema it leaves, is deleted once a release whose
last migration is past it runs on production. *Why:* production can never run it again, and a
fresh database gets the same schema from the migration whatever the spec says, so the spec only
re-tests history, and every run pays for its scratch databases and table copies. 26.12.2 (last
migration V123) let the specs up to V123 go. What stays:
- a guard the migration added that the app relies on (a `CHECK`, a foreign key, a unique key),
  asserted in its table's DAO spec, not the migration's: `UserContestSpec` "the role constraint"
  (V76), `RoundImageJdbcSpec` "the round_image table" (V84, the generated region too),
  `RoundStatusSpec` (V105's `CHECK`), `RoundSpec` "the round table" (V90's, V93's and V95's `CHECK`s),
  `VoteTableSpec` (V58's key, V91's NOT NULL rate; `vote_aside`'s columns), `CategoryMembersSpec` (V65's keys),
  `CriteriaRateSpec` "the criteria_rate table" (V83's key), `AccountTokenJdbcSpec` (V77, V87),
  `ApiTokenJdbcSpec` (V110's scopes), `SeriesAdminsSpec` (V112's one live grant), `ContestSeriesSpec` (V109's
  keys), `RoundStatePageSpec` (V108's NOT NULL `round_user.active`), `LogTablesSpec` (the fields of
  `account_change`, the kinds of `contest_change`, `account_join_request`'s keys and values: V96–V125);
- a migration that still runs differently on a fresh install by server version (§8.7):
  `VoteGalleryIndexSpec` (V85, V99, V100), `TimestampDefaultsMigrationSpec` (V86 on 10.10+);
- the migration tooling and rules: `MigrationNamingSpec`, `MigrationSchemaSpec`,
  `MigrationsSettingsSpec`, `SchemaBaselineSpec`;
- `FlywayUpgradeSpec`'s upgrade path (§8.4): production's chain from 9.16.3's V70 and fresh V82 to
  the latest migration, and the settings' refusals. Its per-migration checks (forward, rolled back,
  forward again: §8.5) are those of the latest deployed release that migrated and the unreleased
  ones; when a release that migrates is deployed, the checks before its first migration go
  (workflow §7.4), after a guard they assert that the app relies on is in the table's DAO spec
  (above). 26.12.1 (V116–V123) let V84–V115's go (2026-12-23). Each check starts from a copy of one
  database migrated forward once, not a chain from V1 of its own;
- how the app reads legacy rows still in production's data ("a round from before V72 (no
  order stored)", "a job from before V93"): those rows don't go with the migration.

## 9. Tests

**9.1 Isolation of specs.** Pure DAO specs with the session threaded: `AutoRollbackDb` /
`dbTest` (`testkit.RollbackDbSpec`). Anything through a service or `AutoSession`: `BeforeAll` +
`BeforeEach(SharedTestDb.truncateAll())`, `testkit.DbSpec` (the table in testing §2.1, the bases in §1.4). A spec using `running(app)`
calls `SharedTestDb.reregisterDefault()` after.

**9.2 One shared server.** `SharedTestDb` (tmpfs, 64M buffer pool, 1M `max_allowed_packet`,
READ COMMITTED URL) for every spec; databases of their own on it for migration specs
(`FlywayUpgradeSpec`, `VoteGalleryIndexSpec`, `TimestampDefaultsMigrationSpec`), dropped after. 10.11 by
`-Dwlxjury.test.mariadb-image`.

**9.3 Parity specs for rewritten reads.** A rewritten query passes the same spec as the old
one, checked against the old code once: `RoundImageReadParitySpec` (P1's reads from
`round_image` against `vote`). The spec covers the read's cases on the same data: juror and
organizer, binary and rated, with and without a region and a filter. Once production has run the
rewritten read, the old query or model goes and fixed expectations for each rule stay (testing
§4.3): `GroupedListParitySpec` (an in-memory model of the all-jurors lists, run on B12's base)
and `ListPositionSpec` (the old rank queries) are now `GroupedListSpec` and
`JurorListPlacesSpec`. *Source:* gallery-latency plan
(`98a8a79e:docs/plans/2026-10-28-gallery-latency.md`), "Rules".

**9.4 Invariants after writes.** Specs that write votes assert
`RoundImageInvariants.violations(roundId)` (or `all()`) empty after each scenario; the harness
checks them after stress.

**9.5 Anonymous Commons only.** Tests never use Commons credentials: the test config sets
`commons.user`/`commons.password` to `""` (no `${?COMMONS_USER}`), `CommonsLogin` refuses a
login in Mode.Test unless `commons.allowTestLogin`, and bots come from `AnonymousBots`
(`TestConfigAnonymousSpec`, `AnonymousBotsSpec`; details in testing §5.1). Still run
sbt by hand with `env -u COMMONS_USER -u COMMONS_PASSWORD -u SCALAWIKI_LOGIN -u
SCALAWIKI_PASSWORD`; live-Commons specs only with `-Dintegration=true`.

## 10. Guards

| Rule | Enforced by |
|---|---|
| 1.1, 1.2 no unbound SQL text outside listed files | `security.data.RawSqlSpec` |
| 1.6 no exception text shown (not log redaction) | `security.output.ErrorTextSpec`, `SqlLoggingSpec` (templates, `?` for values) |
| 2.1 index/constraint names: table prefix, kind suffix, no unnamed keys (not `<cols>` or singular tables); 2.7 InnoDB, utf8mb4 (from V83) | `db.migrations.MigrationSchemaSpec` (new; `(file, name)` allowlist) |
| 2.6 explicit TIMESTAMP (from V85); 8.1 names, no B files | `db.migrations.MigrationNamingSpec` |
| 3.3 no filesort on the juror gallery (10.8+) | `db.migrations.VoteGalleryIndexSpec` |
| 3.5 batches fit 1M packets | `DistributeImagesBatchSpec` |
| 5.2 no new `AutoSession` defaults or implicit auto sessions; each file's allowances only shrink | `security.data.SessionDefaultsSpec` |
| 5.1, 5.2 no second connection inside a session of the runner (an auto session's statement, a nested read or transaction) | `HikariTestPool` in the tests, at run time (testing §2.4a; `NestingGuardSpec`) |
| 6.1 READ COMMITTED | `ReadinessControllerSpec`, `ReadinessDatabaseSpec`, `ProductionConfigSpec`, `CriteriaRateSpec` |
| 7.2 round first | `RoundWritesGuardSpec`, `RoundImageEventSpec` and `RoundCountsSpec` (run time), `security.data.StructuralWritesSpec` (raw writes, `round_image_event` too since V88, `round_image_dirty` since V89) |
| 7.3 vote rows locked by primary key | `db.VoteRowLockSpec` (new): a tripwire for literal SQL of the pre-h4 shape (locking, writing or upserting a vote by `page_id` and `jury_id` without the id), not full enforcement |
| 8.4 production-like chains | `FlywayUpgradeSpec` |
| 9.4 invariants | `RoundImageInvariants` in the write specs; invariant 5 (the counts) once a round's counts are clean (`RoundCounts.isClean`), so after `RoundCountsRecompute.untilClean` |
| 7.1 the counts' marks and recompute | `RoundCountsLockSpec` (INNODB_TRX waits both ways; 20 jurors on one file while the recompute runs: no lost vote, no failure) |
| 9.5 anonymous Commons in tests | `TestConfigAnonymousSpec`, `AnonymousBotsSpec` |

**Proposed, by value and cost** (not built):
1. **Form length vs column length** (2.5, R225-1): high value, medium cost. A source scan
   ratchet that every `text`/`nonEmptyText`/`email` mapping in `web/app/controllers` has
   `ColumnLength` (or `maxLength`) or an allowlist entry. Its DB half is built: `db.ColumnLengthSpec`
   holds the constants to their columns.
2. **Log redaction** (1.6, R227-1): high value, medium cost: with the redacting converter, a
   spec logging a duplicate-key error and asserting no quoted value in the output.
3. **`LIKE` escaping** (1.3): low cost: `like $x` in SQL only through an escaping helper.
4. **Pre-deploy note per migration** (8.5): low cost: each new `V<n>` named in the roadmap's
   pre-deploy list or a plan section titled with it.
5. **Singular new tables** (2.1): low cost, noisy (`status`, `news`): allowlist-based.
6. **N+1 / missing `EXPLAIN`**: not mechanisable; review item.

## 11. Where the code doesn't follow these yet (for triage)

- **V1 (1.3), Low, correctness only:** `ImageDbNew.SelectionQuery.where` binds `region + "%"` from the URL
  without escaping `%`/`_`. Reached only with `subRegions` on (Віа Регіа) and a region of at
  most 2 characters; it stays within the juror's own files (a wider match, a range scan).
- **V2 (1.6, R227-1):** whole exceptions logged, and a driver message quotes values:
  `ErrorHandler.onServerError`; `JobScheduler`'s `stop`, `poll`, `heartbeat`, `fetch`, `work`,
  `prepareStep`, `runStep`, `fail`, `record` and `runAfterCommit`; `RoundController.saveRound`
  (its `failedOtherwise`); `ImageProxyController.serveThumbnail` (also the message and the
  filename) and `serveImage` (the message).
- **V3 (2.5, R225-1):** fixed for the round form's name and track, the contest form, the account
  form's name and email, the setup form, the users import and the contests API (`fix/round-name-length`).
  Still open, each a crafted POST or an edge only: the account form's `lang` (`users.lang` CHAR(10), a
  select: needs a whitelist), the round form's `mediaType` (`round.media_type` VARCHAR(256), a select:
  a whitelist) and `previousRound[]` (`round.previous` VARCHAR(255), ids joined with commas); the series
  form's `country` and `campaign` (`series` VARCHAR(255) and VARCHAR(32), read by hand in
  `SeriesController.create`, their inputs with `maxlength` only); TEXT columns without a limit, which a
  64–100 KB body (under Play's 100 KB) could overflow (`round.regions`, `round.monuments`,
  `contest_jury.greeting`, `comment.body`); and the contests' import from Commons
  (`monument_id_template`, `campaign`), not from a form.
- **V4 (9.5): fixed** (`9cc2fd85`, `0880122b`): the test config no longer reads
  `COMMONS_USER`/`COMMONS_PASSWORD`, and scalawiki's environment login is closed for its bots.
- **V5 (2.1):** pre-P0 names remain (`FK_round_user_round_id`, `fk_api_token_user`,
  `fk_account_token_*` from V75/V77, `fk_uc_*`): renamed only when a migration touches them
  (V87 renamed V77's `chk_account_token_purpose` to `account_token_purpose_chk`).
- **V6 (2.2):** no declared primary key: production's `vote`, `vote_aside`, `vote_orphan` and
  legacy `criteria` (only `UNIQUE KEY id`, which InnoDB clusters on; the V53 dump), and
  `monument` on fresh databases (flyway plan §1).
- **V7 (1.8, 1.5), Low:** `CategoryJdbc.addCountries` `INSERT IGNORE`s a Commons category title
  into `category.title` (`VARCHAR(190)`, `_ci`, unique): case variants collapse into one row,
  a longer title is truncated with a warning, and the following `SELECT … WHERE title = ?`
  then finds another row or none (`.get` throws).
- **V8 (5.1): fixed for the services and DAOs** (2026-12-18, the explicit-sessions plan's `writers-no-default`):
  their plain transactions run on the runner, each as before (the runner's `localTx` is `DB.localTx`, its `write`
  the retried `DB.localTx`). `ContestService.createContest` and `ImageService`'s `updateMonuments` and `start` take
  the injected runner's `localTx`; the objects take `PoolTxRunner`'s: `CriterionJdbc.add`,
  `DuplicateAccounts.keepSeparate`, `CommentJdbc.createLive`, `ContestSeries.createSeriesTx`, `rename`,
  `retireSeries`, `unretireSeries`, `inTx` and `confirm`, `SeriesAdmins.grant`, `revoke`, `setFromYear` and
  `confirm` its `localTx`, and `RoundCriterion.update` its `write` (it was `DbErrors.retryOnDeadlock(DB.localTx)`).
  The unused `RoundWrites.inRounds` is gone. Left: `JobScheduler`'s step transactions (plain `DB.localTx`, the
  scheduler's, §3.1 of the plan), which the plan's `tests-tx-runner` moves with its poll, heartbeat and stop. The accounts' services and controllers moved (`writers-no-default`, the explicit-sessions
  plan): `UserService`, `UserController` and `OAuthController` take the injected runner (so do `ImageController`
  and `RoundController`, since `ContestJuryJdbc`'s writers moved), `ApiTokenService`, `AccountTokenService` and `ShareLinkService` (objects) `PoolTxRunner`. `User`'s
  own transactions (`endSessions`, `setVerifiedWikiAccount`, `quietTx`) are its callers' now: they
  take the caller's session (a `QuietSession` for a hash), the callers run `localTx` or the quiet
  runner's. `UserContestJdbc`'s writers (`createMembership`, `setMembership`, `updateRole`, `delete`)
  take the caller's session too; their app callers were already in their transactions. So do the
  accounts' service writers (`AccountTokenService.create`, `ApiTokenService.create`,
  `IdentityLinker.link`): a caller outside a transaction runs them in the runner's `autoCommit`.
  `Round`'s writers take the caller's session too (`updateRound`, `setTrack`, `setDetails`,
  `deleteUser`, `setActive`, `RoundUser.setActive`, and `create` with `RoundRepo.create`); their app callers were
  already in their transactions. So do `ContestJuryJdbc`'s: a single write outside a transaction (the upload period,
  the source of files, the greeting) runs in the runner's `autoCommit`. `JobJdbc`'s `claim`, `heartbeat` and
  `requeueOwned` take the caller's session; `JobScheduler` runs each in `PoolTxRunner.autoCommit`.
  `VoteJdbc`'s `create`, `batchInsert` and `rate` take the caller's session: the app's callers are in their job
  steps' transactions; `create` and `batchInsert` still open a retried transaction for an `AutoSession`
  (`RoundImageJdbc.inTransaction`), and `rate` runs in the caller's (the specs' `TestData.rateVote` opens one).
  `ImageJdbc.batchInsert`, test-only, takes the caller's session too (the specs' `TestData.insertImages`).
  So do `CategoryJdbc.findOrInsert`, `CategoryLinkJdbc`'s `addToCategory` and `batchInsert`, `MonumentJdbc`'s
  `batchInsert` and `batchInsertFresh` and `CommentJdbc.create`; their app callers were in their transactions.
  `Round.addUsers`, a test-only `DB.localTx`, is gone: the specs' `TestData.addRoundUsers` runs `addUsersIn` in
  the runner's `localTx`.
- **V9 (5.6):** `ImageProxyController.serveThumbnail` runs its JDBC lookup on Play's default pool
  (marked `blocking`, not on a database pool).
- **V10 (6.2), Low:** `CriteriaRate.rateCriterionIn` checks `round_user` in an unlocked
  `NOT EXISTS` inside the vote's locking read: under READ COMMITTED the subquery is a
  consistent read, so a stop committed meanwhile isn't waited for. `VoteJdbc.rateIn` reads it
  `LOCK IN SHARE MODE` as a separate statement.
- **V11 (3.8), index candidates.** The 2026-03 analysis (`docs/history/db-performance-analysis.md`,
  pre-V82 names) is applied: V45–V47 indexes, V46 schema fixes (except `monument`'s key, V6),
  V50 region stats, the ranking and `roundUserStat` rewrites. V100 dropped `vote`'s four
  single-column indexes (V7's): `vote_round_idx` and `vote_jury_id_idx`, prefixes of composite
  ones, whose index-merge intersection 10.6 chose over the gallery index; `vote_rate_idx`, used
  by no plan; `vote_page_id_idx`, a prefix of `vote_page_jury_round_uidx`, which now serves
  `vote_page_id_fk`. Benchmarks of 2026-11-13 on production's copy (636 statements, the write
  paths included): the intersection's statements 3–10x faster, none slower. No candidates are
  left here; `vote_aside` and `vote_orphan` keep all their copies (nothing pages them).
- **V12 (6.2, 7.5): fixed** (`autoinc-retry`, #659): 1467 is read as a deadlock's victim (`DbErrors.isDeadlock`, by
  vendor code), so `WriteTx`, `TxRunner.write` and a job step's retry run the inserting transaction again;
  `VoteMovesLockSpec` holds the cycle with the app's moves and `VoteJdbc.create` ("a move back of a round's files that
  waits, holding vote's AUTO-INC lock, …": the victim's retry succeeds, every vote in place; without 1467 in the
  match it fails with that error). The lock itself stays, a wait as before. What was open: a move back's
  `INSERT … SELECT` into `vote` holds `vote`'s AUTO-INC lock to its statement's end
  (`ImageJdbc.moveVotesBack`: a restore of deleted files, a requalify), as `vote_aside`'s moves
  aside did before V132 (§6.2). A wait of that statement for another file's entry of `vote_page_jury_round_uidx` (the
  duplicate check past an entry not purged yet, or a page's separator) and the holder's next insert into `vote` (a
  distribution's or a juror's add's new row) close a cycle. Seen on MariaDB 10.6.22 with plain statements
  (2026-12-27, the `deleted-files-deadlock` probe): where InnoDB picks the inserting transaction as the victim, it
  rolls it back whole but reports error 1467 ("Failed to read auto-increment value from storage engine", SQLSTATE
  HY000), not 1213, so neither `WriteTx` nor a job step's transient retry runs it again (`DbErrors.isDeadlock`): a
  request fails, and a job fails whole (`JobScheduler`'s `job_crashed`, `job.error.crashed`), for an organizer to run
  again. Where it picks the move back instead, that one gets 1213 and is retried as any deadlock's victim (InnoDB
  picks the lighter transaction). Production's logs not checked for it. The other way out, not built: a move back
  that writes its rows with `INSERT … VALUES` (a simple insert takes no table lock at mode 1 unless another statement
  holds it), which would take the cycle away rather than retry it.
