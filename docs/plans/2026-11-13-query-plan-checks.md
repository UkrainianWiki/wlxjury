# Query plan checks: statements captured from the code, plans checked in CI and at release (v3)

**Status:** decided, 2026-11-13: the maintainer took all 11 decisions (§8), each as recommended
except 9 (10.11), which is C: 10.6 only until the server move is scheduled. **P1 is built**
(`stack/127-query-plan-spec`, §5 "P1 as built", measurements in §3.5); P2 is next. Two pilots
ran (§3): one on the Gatling fixture (v1), one of a seeded spec database (option D, v2).

**Revisions:**
- **v1** (af4d4c64): capture from the browser flows on the fixture, a history corner with an
  injected `n_rows`, a CI check in `browser.yml`, a release check.
- **v2**, after an independent review: option D (a seeded spec in `sbt test`) piloted and
  recommended as P1, the browser capture moved after it; the injection is a complete statistics
  snapshot, with auto-recalc off and read back, redone after the canary's ALTER; the corner on its
  own juror and contest; caller identities without line numbers; R2 tied to a request or scenario
  context, R4 defined; rebinding of inlined literals; capture blind spots; `plans.py time`
  SELECT-only; the effort re-estimated with the review cycles.
- **v3**, after the follow-up review:
  - D runs in its own forked JVM and container, not in the shared test DB (whose tmpfs and
    buffer pool don't fit 1M votes);
  - the seeded snapshot is trusted only for constant-bound single-table vote access (R1, the
    canary, a narrowed R3); production's own index statistics are the target for anything
    wider;
  - the snapshot gets plausibility and coverage checks;
  - R4 counts handler reads instead of `r_rows`;
  - R2's context is set explicitly per scenario, and "no context" is recorded as such;
  - the distribution runs last and only feeds the statement inventory;
  - the seed size is measured on CI in P1;
  - a snapshot per server version;
  - P1 +0.5 day.
- **Decisions** (2026-11-13): §8 records the maintainer's choice for each item. Decision 9 = C
  moves the 10.11 work out of this plan: QueryPlanSpec skips (with its reason) on ci.yml's 10.11
  leg, and the 10.11 snapshot and one deliberate run are a step of the server-move plan
  ([MariaDB 10.11](2026-10-19-mariadb-10.11.md), "Moving production").

## 1. Problem

V99 (voted_at in the juror gallery index) and V100 (vote's four single-column indexes dropped)
were validated by EXPLAINing ~636 vote statements on production's copy (MariaDB 10.6.22,
3.35M votes): 44 statements used an `index_merge` **intersect** (round ∩ juror) before V100, 0
after. That check was a one-off (scratchpad `bench2.py` → `bench3.py` → `relcheck.py`), and
its weak spot is the catalog: every statement was **rebuilt by hand** from ImageDbNew, VoteJdbc,
RoundCounts, the distribution, … So:

- it drifts from the code as soon as a query changes (and nobody notices: the hand copy still
  passes);
- it only covers what someone remembered to copy (the follow-up had to add 40 page_id write paths
  the first catalog lacked);
- each new question (an index, an optimizer switch) starts a new ad-hoc script.

Goal: statements taken **from the code that runs**, their plans checked **automatically** so a
regression (a new intersect, a full scan on a juror page, a lost key) is caught, and one harness
the next index or optimizer question reuses.

## 2. What exists

| Piece | What it gives | Limit |
|---|---|---|
| scratchpad `bench2.py` / `bench3.py` / `relcheck.py` | 636 statements × variants (`IGNORE INDEX`, `optimizer_switch`), EXPLAIN tables, paired timings, summaries | hand-built SQL, prod copy only, outside the repo |
| `test/gatling/setup/ExplainQueries.scala` | EXPLAIN + ANALYZE of ~17 literal statements on the fixture | literal SQL again; prints, asserts nothing |
| `test/db/VoteGalleryIndexSpec` | one EXPLAIN assertion (filesort or not, with `FORCE INDEX`) | tiny data: the optimizer's choice isn't tested, only what the index can give |
| Gatling fixture (`GatlingDbSetup`/`GatlingDbCache`) | ~38k images, 20 jurors, a binary and a rated round, cached dump; built in CI by `browser.yml` (~1.5 min on a miss) | uniform (§3.2); shared with the Gatling baselines, the browser tests and the UI shots |
| `ci.yml` | `sbt test` on 10.6.22 for every PR, plus 10.11.14 weekly and on master | — |
| `scripts/schema_parity.py` + release checklist row | precedent: a release-time check on the rehearsal's production copy, with its own CI unit tests | — |
| ScalikeJDBC `GlobalSettings.queryCompletionListener` | already used by `RequestTimingFilter` and `RegionMenuSpec`; `RequestTiming` keeps the current request (method, path) in a thread-local | — |
| MariaDB Connector/J 3.5 (text protocol by default) | the server sees each statement with its literals (general log, performance_schema) | — |

## 3. Pilots (2026-11-13, on `stack/123-drop-vote-single-indexes`)

No pilot code is committed. It stays in the session's scratchpad: `PlanCapturePilot.scala`, a
test-only `Test/runMain`, and the scripts `explain_captured.py`, `pilot_d.py` and
`pilot_d_small.py`.

### 3.1 Capture from the code works (fixture)

A `queryCompletionListener` (chained after the existing one) recorded, for 16 requests (juror
login; gallery page 1, page 5 and a region page, large view, a vote and the large view again, in
both rounds; organizer login, `/roundstat`, the all-jurors gallery): **39 statement shapes, 19
on `vote`**, each with a count, its first raw statement with typed bound values, and its caller
(`ImageDbNew$SelectionQuery.countBefore:303`, `VoteJdbc$.rateIn:243`,
`User$.findRoundJurorsToView:570`, …; background ones too: `JobJdbc.claimable`,
`RoundCounts.roundsToRecount`). All 39 rendered and EXPLAINed on the fixture with no error (the
two vote `UPDATE`s included: `EXPLAIN UPDATE` doesn't write). Lessons:
- **5 shapes carry inlined numeric literals** (`ImageDbNew.regionRateCounts` builds
  `s.jury_id = 1 AND s.round_id = 2` with `createUnsafely`; `RoundCounts` has `active = 1`).
  Unless the shape key folds the literals compared with id columns, each juror × round is a new
  shape; flags such as `active = 1` stay.
- `ImageDbNew$SelectionQuery.list` alone gave 7 shapes (tab, order, grouping). The caller is a
  group, not one statement; and its raw form (line numbers, `$anonfun$…$1`) changes with
  unrelated edits (§4.3).
- **Rebinding to another DB is feasible by column:** of 35 parameterised shapes, 24 have every
  `?` on an id column (`round_id` 23×, `jury_id` 11×, `page_id`, `contest_id`, `user_id`, `id`,
  `monument_id`). The other 11 also bind status, rate or email values, which keep the sample's.

### 3.2 The fixture as it is does not reproduce V100's problem

767,340 votes, 2 rounds × 20 jurors × ~19.2k each: perfectly uniform. With V100's four indexes
re-added (+ `ANALYZE`), the 39 captured shapes' plans are **identical** to V100's: 0 index
merges. The independence estimate (juror's share × round's share) is right when every juror
votes in every round. And each round is half the table, so scanning its single-column index is
never cheap.

### 3.3 A production-shaped corner reproduces it (fixture)

Production's case is r759: one juror, 20,501 votes, the juror with votes in other rounds, 3.35M
rows; the optimizer estimates the intersection at 487 rows. On the fixture, with the four
indexes re-added:

| Added to the fixture | `vote` rows (`n_rows` the optimizer sees) | gallery inner query (the corner's juror and round) | juror count query |
|---|---|---|---|
| nothing (rounds 1 and 2 only) | 0.77M | ref, gallery index | ref |
| nothing, `n_rows` set to 3.35M | 0.77M (3.35M) | ref | ref |
| nothing, `n_rows` set to 30M | 0.77M (30M) | **intersect** (est. 2,347) | ref |
| "history": juror 1 with 4 past rounds × 15k votes and the only juror of a 20k-file round (80k rows) | 0.85M | ref | **intersect** (est. 14,526) |
| history + 0.77M filler votes (20 other rounds) | 1.6M | **intersect** (est. 6,695) | **intersect** |
| history + 2.66M filler votes (70 other rounds) | 3.53M | **intersect** (est. 3,207; 20,000 real) | **intersect** |
| history, `n_rows` set to 3.35M | 0.85M (3.35M) | **intersect** (3,248) | **intersect** |
| history + 2.66M filler, **V100 applied** | 3.53M | ref, gallery index | ref (`vote_round_jury_rate_idx`) |

- The trigger is the **shape**: a small round wholly inside one juror who has votes elsewhere.
  The table's size comes second; size alone needs an absurd 30M.
- Timing on the 3.53M table (warm, `ANALYZE FORMAT=JSON`, 3 reps): intersect 69–143 ms, gallery
  index 14–18 ms, the same 4–5× as production's 107 → 28 ms. One cold run (438 ms) shows why
  timings stay out of CI.
- Only `n_rows` was faked here (`mysql.innodb_table_stats`, `STATS_AUTO_RECALC=0`,
  `FLUSH TABLE vote` after the `ANALYZE`); §3.4 shows why that alone isn't enough.

### 3.4 Option D: a seeded database, a statistics snapshot, three fresh runs

`pilot_d.py` starts a fresh `mariadb:10.6.22` container with `--innodb-stats-auto-recalc=0`. It
creates `images` and `vote` with the pre-V100 indexes, and seeds only **the corner** and
**filler** with `seq_*` inserts: 40k images; juror 9001 with 4 rounds × 15k votes and the only
juror of round 9105 (20k files); then 25 other rounds × 40k with 7 other jurors. Then:
1. `ANALYZE`: EXPLAIN with the real statistics.
2. `n_rows` set to 3.35M: EXPLAIN.
3. A snapshot injected: EXPLAIN. The snapshot is taken once in run 1:
   `STATS_SAMPLE_PAGES=2000`, `ANALYZE`, all of `vote`'s `innodb_index_stats` rows as sampled,
   `n_rows` and the page sizes scaled to 3.35M. In each run it is injected after a fresh
   `ANALYZE` and read back.
4. V100's four indexes dropped, `ANALYZE` and the snapshot injected again: EXPLAIN.

| Seed (`vote` rows; seed time) | Statistics | gallery inner query | juror count query |
|---|---|---|---|
| 1.08M (45–62 s) | real (`ANALYZE`) | **intersect** (est. 5,075) | ref |
| 1.08M | `n_rows` 3.35M only | **intersect** (1,630) | **intersect** (1,630) |
| 1.08M | full snapshot | **intersect** (1,630) | **intersect** (1,630) |
| 1.08M | full snapshot, **V100 applied** | ref, gallery index (40,748) | ref, `vote_round_jury_rate_idx` |
| 0.2M (21–24 s) | real | ref, `vote_round_page_rate_idx` | **intersect** (20,101) |
| 0.2M | `n_rows` 3.35M only | **intersect** (1,630) | **intersect** (1,630) |
| 0.2M | full snapshot (high sample) | **ref, gallery index** | **intersect** (1,630) |
| 0.2M | full snapshot, V100 applied | ref, gallery index | ref |

- **Stable:** 4 fresh runs of the 1.08M seed (one took the snapshot) and 3 of the 0.2M seed gave
  the same plans and the same estimates in every row. Each run's default-sample `n_diff` values
  were identical too, since the data is built the same way each time. The review's flakiness
  concern holds where the data is not rebuilt identically: on the fixture after
  UiShotsServer's URL update, and with a different sample. Hence a committed snapshot, injected
  and read back.
- **What the pilot environment was:** local, a 512M buffer pool, a minimal schema (`images` and
  `vote` only, `vote`'s FK to `images`). CI's test container has a 128M pool, a 1 GB tmpfs
  datadir and the full schema. The 45–62 s seed time is not CI's; P1 measures it there.
- **At 1.08M the gallery query takes the intersect with any statistics;** there the snapshot's
  job is the scale (`n_rows`), which brings the count query to the intersect too.
- **The snapshot as taken has anomalies:** `n_leaf_pages = 1` for every secondary index
  against `size` 1,315–4,531 pages; the per-index sizes were left unscaled while the table's
  sizes were scaled ×3.1. A snapshot taken right after a bulk insert needs plausibility checks
  (§4.3).
- **The index statistics matter**, not only `n_rows`. On the 0.2M seed, the high-sample
  snapshot moves the gallery query back to the gallery index, while `n_rows` alone gives the
  intersect. A check that injects only `n_rows` could pass or fail depending on what the sample
  happened to see. On the 1.08M seed the intersect holds whatever the statistics: that is the
  robust seed.
- The canary's order is written into the procedure: ALTER, then `ANALYZE`, then inject the
  snapshot, then read it back, then EXPLAIN. Both the ALTER and the `ANALYZE` rewrite the
  persistent statistics.
- Not piloted: injection for `images` and `round_image` (only `vote` was injected, in both
  pilots), MariaDB 10.11, the services' own statements on this seed (the pilot EXPLAINed the two
  statements by hand), capture over the full `sbt test`, the production copy
  (wlxjury-rehearsal2 was left alone).

### 3.5 P1's measurements (2026-11-13, local)

Measured with P1's code (`stack/127-query-plan-spec`) on the maintainer's laptop (Docker
Desktop, `mariadb:10.6.22`, the real schema after every migration, the container's datadir on
disk, a 256M buffer pool). CI's numbers come from the job summary, which every run prints
(decision 2: the size is one constant, `PlanSeed.FillerRounds`, adjusted after the first CI run).

**Seed size** (`Test/runMain plans.QueryPlanTool measure 12,25 indexes-after,indexes-before`),
each in a fresh container. "Canary, real statistics": with V100's four indexes added back and a
default `ANALYZE`, no injection, whether the named shapes show the intersection:

| Filler | `vote` rows | Secondary indexes | Inserts | Index build | Canary, real statistics: `list` / `regionRateCounts` / `countBefore` |
|---|---|---|---|---|---|
| 12 × 40k | 0.56M | built after the inserts | 5.0 s | 4.0 s | yes / no / no |
| 12 × 40k | 0.56M | in place during the inserts | 14.6 s | — | yes / no / no |
| 25 × 40k | 1.08M | built after the inserts | 11.7 s | 9.5 s | yes / yes / yes |
| 25 × 40k | 1.08M | in place during the inserts | 28.3 s | — | yes / yes / yes |

Kept: **25 filler rounds (1.08M rows), the indexes built after the inserts**: the smallest seed on
which every named shape fires with real statistics (at 0.56M only the gallery page does); the
sorted build is the faster. The seed takes ~20–30 s here, not the pilot's 45–62 s (the inserts in
page order, no doublewrite, no flush at each commit).

**The spec's own runs** (3 fresh runs, each in its own JVM and container, after a fourth that
regenerated the snapshot): all pass, with the same plans (91 shapes, 56 on vote or round_image;
16 plans with the intersection in the canary, 19 with real statistics). Each run's `testOnly`
took 59–70 s: container start 10–11 s, migrations 9–13 s, seed 21–30 s (inserts 11–17 s, index
build 8–11 s), scenarios ~2 s, EXPLAINs < 0.5 s, canary ~6 s, distribution ~1.4 s. The first
measurement run's container start was 17–29 s (image layers cold).

**After merging stack/128** (the comments toggle and badges, added to the scenarios): 2 fresh
runs pass with 101 shapes (64 vote plans), 17 plans with the intersection in the canary, 20
with real statistics; one run's container was slow (migrations 34 s, inserts 43 s), the other's
as above (seed 19.6 s). With V100's indexes in the schema, R1 fails on the same 17 shapes (13 ×
`list`, 2 × `countBefore`, 2 × `regionRateCounts`) and R3 on the 3 canary groups, whose only
constant-bound access is then the intersection. The full suite after the merge: 2453 tests, 2442
passed, 9 skipped, 1 pending, 2 failed. The 2 failures are FlywayUpgradeSpec's, from stack/128
itself (they fail the same way on its own tip, 5746ec74): V101 leaves `FK_comment_contest` beside
`comment_contest_room_idx` on the upgraded database, not on a fresh one.

**What the measurements changed in the design:**
- **`n_leaf_pages = 1`** (§3.4's anomaly) is 10.6's full-scan path: once `STATS_SAMPLE_PAGES`
  covers the index (65535 here), `ANALYZE` leaves `n_leaf_pages` at 1 for every index, PRIMARY
  included. The snapshot command takes `n_leaf_pages` from a default-sample `ANALYZE` and
  everything else from the full scan; the plausibility check catches the anomaly if it returns.
  Regenerated twice, the snapshot was identical.
- **R3 covers `ref`, `eq_ref` and `const` only, not ranges.** A range's rows are estimated by
  dives into the seeded rows, unscaled, while a `ref`'s come from the injected statistics, scaled
  ×3.1; the optimizer's choice between them is then not production's. Seen: the file order's
  region page and its large-view steps chose a range on `vote_round_monument_id_idx` (the corner
  round has one juror). Ranges are listed in the summary and left to P2's production copy.
- **Each EXPLAIN batch waits for purge first** (`SET GLOBAL innodb_max_purge_lag_wait = 0`),
  then `ANALYZE`, injection and read-back. Without the wait, the batch right after the vote
  scenario got other plans than the same batch 5 s later with the same injected statistics
  (with V100's indexes in the schema: 4 shapes with the intersection, then 16).
- **The read-back** checks the server's loaded row count (`information_schema.TABLES`, which
  only the injected statistics give) and each index's first-column cardinality as 10.6 derives
  it (rows per value `n_rows / n_diff`, halved, at least 1).

**The canary, proved both ways:** with a temporary migration that re-adds V100's four indexes
(not committed), the spec fails R1 with the 16 shapes (the gallery page in every order and tab,
the large view, `countBefore`, `regionRateCounts`), while the canary step passes; without it, the
spec passes. Before the purge wait, the same check failed with 4 shapes.

## 4. Options

### 4.1 Statement capture

| Option | How | For | Against |
|---|---|---|---|
| **A. ScalikeJDBC listener in the tests** | a test-only `StatementCapture`: every completed statement's template (with `?`), typed bound values, the caller (§4.3) and a **context**: a thread-local of the capture's own, set by an explicit `StatementCapture.within(scenario) { … }` around each scenario in D, and around each request in a Play app (a filter of its own; `RequestTiming`'s thread-local is set only while `RequestTimingFilter` runs). A Future hop or background work (`RoundCounts.roundsToRecount` in the shared app) has no context and is recorded as **"no context"**, never given a global "current scenario" | caller and context give stable names | only the JVM it's installed in; the blind spots below |
| B. Server-side log | `general_log` (or `performance_schema.events_statements_history_long`) while flows run, normalized in Python | any client: the packaged app on the rehearsal, Gatling's external target | no caller, no context; never on production |
| C. Hand catalog (today) | — | full control of cases | drifts; incomplete |

**Blind spots of A** (each listed in the report, none silent):
- batches: the listener gets the template, but no single parameter list (`singleParams` is
  empty), so a batch shape is recorded without a sample;
- failed statements go to `queryFailureListener`, not the completion listener: capture both;
- raw JDBC outside ScalikeJDBC is not seen (Flyway, a few maintenance paths);
- what no flow runs: the distribution, round creation and admin writes are not reached by the
  browser flows. D's spec can call `RoundDistributionHandler` on a small seeded round, last, with
  a fake Commons source. Its value is the statement inventory for P2's production-copy check,
  not a plan guarantee: `images` and `round_image` aren't injected, only R1 applies to its vote
  subqueries, and it writes vote rows after the injection;
- in a Play app, the capture file is written and flushed by a stop hook before the container
  stops (UiShotsServer stops the server, then the container).

**Rebinding to another DB** (the production copy): a **case profile** per target picks ids
(the biggest round and its heaviest juror, r759-like single-juror rounds, a 2026 rated round, a
hot page_id). Binding is by column: a `?` **and an inlined numeric literal** compared with
`jury_id`, `round_id`, `page_id`, `contest_id`, `monument_id` (`col = x`, `col IN (…)`) take the
case's value; other values keep the sample's. A plan whose Extra says `Impossible WHERE …`,
`no matching row in const table` or `Impossible WHERE noticed after reading const tables`
counts as **unbound** (the case doesn't fit), not as a pass.

### 4.2 Where plans are checked

| Option | For | Against |
|---|---|---|
| (a) CI on the Gatling fixture (capture from the browser flows) | what pages really run, every page the browser tests open | uniform data (§3.2); a corner there changes Gatling baselines and UI shots unless isolated; `browser.yml` runs 3 engines and no 10.11 leg |
| **(D) a spec in `sbt test`** (ci.yml), in its own forked JVM and container, that seeds only the corner and filler, injects the snapshot, calls the real services and DAOs for the corner's juror, captures in-JVM, EXPLAINs and asserts, canary included | deterministic (§3.4), no shared fixture to disturb, 10.6 on every PR (10.11 at the server move, decision 9); reaches the job paths | covers the scenarios the spec calls (the SQL is the code's, the call list is hand-kept); the seeded statistics are trustworthy only for constant-bound single-table vote access; seed time on CI unmeasured |
| (b) release-time on the rehearsal's production copy | the real data and statistics: the only place V100's problem was seen | once per release; late (but before deploy) |

### 4.3 What to assert, and identities

**Shape identity:** `group` = the caller's class and method, without line numbers and with
`$anonfun$…$N` and `$1` suffixes stripped (`ImageDbNew.SelectionQuery.list`), plus a hash of the
normalized text (whitespace, `?` lists, id literals folded). A changed hash in the same group
is reported as **"shape changed: old plan → new plan"**, not as one removed and one new. A
missing shape fails only for the **named groups** (R3's list); others are listed.

1. **Rules:**
   - R1: no `index_merge` with `intersect` on `vote` (or `round_image`). It only means something
     on statements bound to the corner. So the check **rebinds every vote shape to the corner's
     juror and round** (by column, §4.1), whatever ids the flow used, and the canary names the
     shapes that must show the intersect without V100: the gallery inner query
     (`ImageDbNew.SelectionQuery.list`, the deferred join's inner select) and the juror's count
     queries (`SelectionQuery`'s gallery count and `countBefore`; their exact group names are
     fixed in P1).
   - R2: no `type=ALL` on `vote`, `images`, `round_image`, `criteria_rate` **in a juror
     context**: the request's route (gallery, large view, vote) in a Play app, or the spec's
     scenario name in D. The first app frame can't decide it: DAO methods are shared by juror,
     organizer and job paths, and a Future loses the controller frame. An allow-list names the
     deliberate scans by group, with a reason (a round's full recount, the distribution's
     chunked scans, which run in a job context and so aren't juror ones).
   - R3: for named groups, the expected key. The juror gallery's inner query uses the gallery
     index; `VoteJdbc.byUser` the gallery index; a round's counts `vote_round_*`. Keys can differ
     per server version (10.6, 10.11). **In D, R3 covers only constant-bound single-table
     access to `vote`** (`col = const` on the leading columns, no join order, no non-constant
     `ref`, no `IN` list longer than `eq_range_index_dive_limit`). The seeded snapshot (8 jurors,
     30 rounds, scaled to 3.35M rows: `rec_per_key` for `jury_id` ≈ 419k) is inconsistent with
     production for anything that falls back on `rec_per_key`. Joins and wider statements are
     R3's at the production copy, or in D once production's own index statistics are the
     injected target (decision 3).
   - R4 (production copy only): rows **read**, not rows returned. `r_rows` of an intersect is
     counted after the intersection (~20,501 for r759) and would pass. So the harness reads the
     session's `Handler_read_key` + `Handler_read_next` (+ `_prev`, `_rnd_next`) before and after
     running each **SELECT** (`FLUSH STATUS` / `SHOW SESSION STATUS`, as
     `RegionCountBenchmark` does). For a statement bound to (juror, round) the delta must be
     ≤ 2 × that juror's votes in the round (counted by the harness) + 1,000. An intersect reads
     both indexes' ranges (the round's and all the juror's votes) and fails it.
2. **Baseline diff** (the browser capture, later): per shape × case, the table, access type,
   key and Extra flags (filesort, temporary, intersect/union), as a committed TSV, with no row
   estimates. Changes print as regression (to ALL, to index_merge, a key lost, filesort or
   temporary added) or improvement. A regression fails unless the same PR updates the baseline
   (`plans.py check --update-baseline`; the TSV diff is reviewed like code).
3. **Stability:**
   - the MariaDB image is pinned to the patch version (as CI does);
   - a **complete committed statistics snapshot** (`innodb_table_stats` + `innodb_index_stats`
     of the checked tables, high sample, scaled), injected after the last `ANALYZE` and read back
     **right before each EXPLAIN batch**;
   - auto-recalc is off from before the seed: `--innodb-stats-auto-recalc=0` on D's own
     container. A writer that touches >10% of a table, such as UiShotsServer's image URL update,
     otherwise queues a recalc that overwrites the injection;
   - `optimizer_switch` at defaults and printed in the report.

   The snapshot is checked when it is taken and when it is injected:
   - **coverage:** it holds exactly the current index set of each table plus the canary's
     indexes, taken with those present. The injection UPDATEs rows, so a missing index would
     silently keep its sampled statistics;
   - **plausibility:** `n_leaf_pages ≤ size`, `n_leaf_pages > 1` for a non-empty index (the
     pilot's snapshot had 1, §3.4), `n_diff_pfxNN ≤ n_rows` and non-decreasing in NN;
   - **one scaling factor** for `n_rows`, the table's page sizes and every index's `size` and
     `n_leaf_pages`.

### 4.4 Timings and the harness

Timings stay **out of CI** (shared runners: ±30% noise; a plan regression is caught by the plan).
A **harness in the repository** replaces the scratchpad scripts, so the next question reuses it:

```
scripts/perf/
  plans.py        # explain | check (rules, baseline diff) | variants | time | summarize
  profiles/       # prodcopy.sql: the cases (ids) per target; stats snapshot(s)
  baseline/       # fixture-10.6.tsv (the browser capture's, later)
  rules.yaml      # named groups: expected key per server, the R2 allow-list with reasons
  test_plans.py   # unit tests of the normalizer, binder, identities and diff (as schema_parity's)
```

Captured catalogs (with sample values) are CI artifacts, not committed (decision 7).

`plans.py` keeps bench2's tested pieces: variants per statement (`IGNORE INDEX` on every `vote`
reference) or per session (`optimizer_switch`), **paired interleaved timing** (each rep runs every
variant in a rotated order, medians and min/max per variant, the sbt lock checked so a run never
overlaps a test JVM), EXPLAIN tables to CSV, summaries (intersect count, keys used per table,
changed statements). `time` and R4's `ANALYZE` run **SELECTs only**; a write is only EXPLAINed (or
its SELECT equivalent timed, as bench3 did). It refuses a target not marked disposable or
read-only: the rehearsal copy runs read-only, never production. A DB is reached by
`docker exec` (container name) or a DSN; the rehearsal's secrets file stays outside the repo.

Where the output goes: in CI the check writes a Markdown table to the job summary
(`$GITHUB_STEP_SUMMARY`: failures, warnings, improvements) and the full CSV as an artifact. The
PR's author reads it, and so does the orchestrating agent that merges the stack. At release,
the release agent attaches the report to the release notes.

## 5. Recommendation

**D first, then the release check, then the browser capture.**

1. **P1, the D spec** (`test/db/QueryPlanSpec`, in `sbt test`, so 10.6 on every PR; on ci.yml's
   10.11 leg it skips with an explicit reason until the server move, decision 9), **in its own
   forked JVM and its own container**:
   - an sbt `testGrouping` gives it a JVM of its own. In that JVM it starts its own MariaDB
     container with production-like settings (a 256M buffer pool, the datadir on disk rather
     than the shared 1 GB tmpfs) and `--innodb-stats-auto-recalc=0` from the start, and makes it
     the default pool. The shared test DB (`SharedTestDb.forTests`: 1 GB tmpfs, 128M pool) can't
     hold 1M votes with the canary's indexes, the insert's undo, `images` and `round_image`
     beside `sbt -Xmx2g` on a runner;
   - migrates the real schema, then seeds a dedicated contest: the corner's juror (an account of
     its own, not a fixture juror), 4 past rounds and the single-juror round, ~1M rows of filler,
     with the rows `round`, `round_user` and `users` need;
   - injects the committed snapshot and reads it back before each EXPLAIN batch;
   - calls the real services and DAOs as that juror, each scenario inside
     `StatementCapture.within(name)`: gallery (every order, first and last page, region), large
     view, vote, counts;
   - EXPLAINs every vote statement captured and asserts R1, and R3 on constant-bound
     single-table vote access;
   - runs the canary: V100's four indexes re-added, then `ANALYZE`, injection and read-back; the
     named shapes must show the intersect;
   - last, `RoundDistributionHandler` on a small seeded round (a fake Commons source), for the
     statement inventory and R1 only;
   - the container is thrown away with the JVM, so there is nothing to restore;
   - P1 measures the seed on CI: ~1M rows against ~0.5M, and inserting before the secondary
     indexes are built (a sorted build) against inserting with them. It keeps the smallest seed
     whose canary still fires with real statistics.
2. **P2, the harness and the release check:**
   - `scripts/perf/plans.py`: render, bind, EXPLAIN, rules, report, then `variants` and `time`;
   - `profiles/prodcopy.sql`, R1–R4 on the rehearsal copy after the release's migrations, run on
     the shapes P1 captured;
   - a row in `docs/deployment.md`'s release checklist, next to schema parity.
3. **P3, the browser capture** (optional, coverage of what pages really run):
   - capture on in `browser.yml`'s UiShotsServer, chromium leg only;
   - the baseline diff, warn-only at first;
   - the injection, if any, after the browser tests in the same container;
   - no corner in the shared fixture: the corner stays D's, on its own juror and contest, so the
     Gatling baselines, the browser expectations and the UI shots don't change.
4. **Timings:** never in CI. `plans.py time` is the local and release-time tool.

Why D first: it is the only option that reproduced the failure deterministically from a fresh
database in about a minute (§3.4, measured locally). It runs on every PR, and its 10.11 run joins the
server move (decision 9). It disturbs no shared fixture or shared test DB. What it gives up:
- coverage of page composition, which P3 adds back;
- trust in its plans beyond constant-bound vote access, which comes from the release check, or
  from D once production's index statistics are its target (decision 3).

### P1 as built (2026-11-13, `stack/127-query-plan-spec`)

All test-only, in `test/plans/` (package `plans`, outside `db.`, so `testOnly db.*` doesn't run it; alone: `testOnly plans.QueryPlanSpec`):
- `StatementCapture`: ScalikeJDBC's completion and failure listeners chained; `within(scenario)`
  sets the context on the calling thread, a statement without one is "no context"; the caller
  group is the first application frame (compiled from `app/`, not `test/`), without the package,
  line numbers and lambda suffixes; the shape hash folds `(?, …)` lists and numbers compared with
  id columns; a batch is recorded without a sample.
- `PlanDb`: the spec's own container (256M pool, datadir on disk, `--innodb-stats-auto-recalc=0`
  from the start), every migration, the default pool; `skipReason` for a server other than 10.6.
- `PlanSeed`: two contests of their own (corner, filler), the corner juror (an account of its
  own) with 4 past rounds × 15k and the only juror of a 20k-file round, 7 filler jurors with 25
  rounds × 40k (`FillerRounds`, decision 2), 40k images; the DAOs create contests, accounts,
  rounds and `round_user`, the votes are `INSERT … SELECT` with vote's secondary indexes dropped
  and rebuilt in the migrated order (checked against the migrated definitions); the canary's
  `ADD INDEX IF NOT EXISTS` and V100's own script.
- `StatsSnapshot` and `test/resources/plans/vote-stats-10.6.json` (committed): the seed's
  statistics as sampled and one factor (production's 3,345,551 rows over the seed's), coverage
  and plausibility checked when taken and when injected, read back after each injection.
- `PlanScenarios`: as the corner juror, with `RoundList` and the DAOs the controllers call: the
  gallery in each of the 4 orders × 3 tabs (first and last page, its counts), a region page, a
  file's page, the large view (file order and by vote time), a vote from the large view and one
  from the unrated tab, the juror's counts; last, a 300-file round filled by
  `RoundDistributionHandler` (a fake Commons with no files) and "Distribute new files".
- `PlanCheck`: rebinding to the corner (§4.1), EXPLAIN (uncaptured), R1, R3's scope, and
  `test/resources/plans/rules.json` (committed): the named groups, their expected keys on
  10.6, which the canary checks, and R1's allow-list (empty). JSON, a subset of YAML, so P2's
  `plans.py` reads it with the standard library (decision 7's `rules.yaml`).
- `QueryPlanRun` (the order of §5's P1 list), `QueryPlanSpec` (4 examples: the run with every
  read-back, R1, R3, the canary; skipped on another server, saying why), `QueryPlanReport`
  (`target/query-plans/summary.md`, `catalog.jsonl`, `timings.json`), `QueryPlanTool`
  (`snapshot`, `measure`).

Build and CI: `Test / testGrouping` puts QueryPlanSpec in a forked JVM of its own after the
others' (same fork options; groups run one at a time); `ci.yml` appends the summary to the job
summary on every leg (the 10.11 leg's says it skipped) and uploads `target/query-plans/` with the
reports.

The named groups (rules.json): `ImageDbNew.SelectionQuery.list`, `.regionRateCounts` and
`.countBefore` (the canary's; the gallery index), `.orderKey` and `VoteJdbc.voteId` (the unique
key), `ImageJdbc.rateDistribution` (the gallery index or `vote_round_jury_rate_idx`).

After the review (2026-11-13):
- **Rebinding of IN lists:** a `page_id IN (…)` list takes distinct files of the corner round
  (it keeps its length); other ids in a list keep the sample's. A plan the corner's values leave
  unbound (`Impossible WHERE`, no row in a const table) is EXPLAINed again with the sample's own
  values; one unbound with both fails R1 unless rules.json's `unboundAllow` names its group. The
  summary counts both. (Before, `RoundImageJdbc.addVoted`'s 300-value list was bound to one
  page and passed unbound.)
- **Own JVM, enforced:** the `query-plans` group sets `-Dwlxjury.query-plans.own-jvm=true`;
  without it (an IDE, a non-forked run), or with the shared test database started, the spec
  skips, saying why, since it replaces the default pool. The capture is uninstalled in a
  `finally`; the run happens once, in `beforeAll`; `target/query-plans/` is emptied first.
- **Group order:** `Test / parallelExecution := false`, so the forked groups run in
  testGrouping's order (QueryPlanSpec last). With forked tests it only changes how the groups are
  folded: each JVM already ran its specs one after another (`Test / testForkedParallel` is
  false), and the full suite's totals are unchanged. `Gatling / testGrouping` (one group per
  simulation) is not affected.
- **Package `plans`**, not `db.plans`: `testOnly db.*` doesn't run it.
- **Read-back:** every column's cardinality (`SEQ_IN_INDEX`), not only the first; and no
  engine-independent statistics (`mysql.table_stats`, `index_stats`, `column_stats`) for vote.
  The purge wait has a 120 s limit. Rules and the snapshot are read from the classpath; the
  caller's code is told from a test helper by its classes' location, the app's.
- **Known limits** in every summary: the seed's distributions aren't production's, coverage is
  the juror scenarios and the distribution (organizer and aggregation statements aren't
  captured), ranges are listed, not checked.
- **A tmpfs datadir** (2 GB) was measured against the disk one, one run each: the same plans,
  migrations 3.8 s instead of 8.0 s, the seed the same (20.5 s against 19.2 s), the whole run
  50 s against 61 s. Not kept: it saves ~10 s and costs up to 2 GB of the runner's memory.

Not in P1 (P2 and later): `plans.py`, the release check, R2 and R4, the timing port,
`images`/`round_image` statistics, a 10.11 snapshot (decision 9).

## 6. Phases and effort

| Phase | Content | Effort (incl. one review and fix cycle) |
|---|---|---|
| P1 | `StatementCapture` (explicit context, caller identity, literal folding, failure listener) + `QueryPlanSpec` in its own JVM and container (seed, snapshot with coverage and plausibility checks, scenarios, R1 and narrowed R3, canary, distribution last) + the snapshot command; seed timing on CI; 10.6 only, skipped with its reason on 10.11 (decision 9) | 3–3.5 days |
| P2 | `scripts/perf/plans.py` (render, bind, explain, rules R1–R4, report) + `test_plans.py`; prodcopy profile; runbook row; first run at the next release's rehearsal; `ExplainQueries.scala` retired | 2–2.5 days |
| P2b | `variants` and paired `time` ported from bench2 (deferred out of P1/P2) | 0.5–1 day |
| P3 (optional) | Browser capture (chromium), baseline TSV + diff, job summary | 1.5–2 days |

About **6.5–8.5 days** with P3, **5–7** without, each phase reviewed as the repository's rules
require. P1 alone catches V100's class of regression on every PR.

## 7. Cost

- **CI minutes:** P1 adds an estimated ~1.5–2.5 min to each `ci.yml` leg: a second container
  start, the migrations, the seed, the canary's ALTER and two `ANALYZE` runs. It is unmeasured
  on CI: locally, with a 512M pool and a minimal schema, 1.08M rows took 45–62 s. P1 measures
  it and picks the seed size. P3 adds ~1–2 min to the chromium browser leg.
- **Maintenance:**
  - a deliberate query change that changes an expected key edits `rules.yaml` in the same PR;
  - a new scenario when a page or job is added;
  - the snapshot is regenerated (one command) when the seed changes;
  - production's `n_rows` in the snapshot is refreshed at a release when the vote count has
    moved by >25%.
- **False positives:**
  - the scaled `n_rows` can lead the optimizer to plans production wouldn't choose. The rules
    are narrow (an intersect on vote, full scans in juror contexts) and expected keys are per
    server;
  - a CI hit the release check doesn't reproduce becomes an allow-list entry with a reason, not
    a code change;
  - a MariaDB patch upgrade re-baselines deliberately.
- **False negatives:** plans that depend on production's distribution beyond the corner (many
  small rated rounds, round_image sizes; images and round_image statistics not yet injected) are
  caught only at release (P2).

## 8. Decisions (taken 2026-11-13)

The maintainer decided every item on 2026-11-13. Each entry gives the choice and what it means;
A is the recommendation as v3 wrote it.

1. **P1: the D spec or the browser capture.** Decided 2026-11-13: **A**. P1 is the D spec
   (`QueryPlanSpec`, §5); the browser capture is the optional later P3.
2. **Seed size.** Decided 2026-11-13: **A**. P1 measures ~0.5M against ~1M filler rows, inserted
   before against after the secondary indexes, and keeps the smallest seed whose canary still
   fires with real statistics; 0.2M is too small (the gallery plan then depends on the
   statistics, §3.4). The size is one constant, adjusted after the first CI run. Measured
   locally (§3.5): 1.08M with the indexes built after the inserts; at 0.56M only the gallery
   page fires.
3. **Statistics source.** Decided 2026-11-13: **A**, in two steps:
   - P1: the seeded data's own high-sample snapshot, scaled by one factor to production's size
     (`n_rows` 3,345,551), with the coverage and plausibility checks. It is trusted only for R1,
     the canary and R3 on constant-bound single-table vote access;
   - P2: production's own `vote` (and later `images`, `round_image`) index statistics, read with
     read-only SELECTs from the rehearsal copy and committed as the target profile; D's R3 then
     widens to joins.

   Mixing seeded `rec_per_key` with production's `n_rows` is not used for anything wider.
4. **D's database.** Decided 2026-11-13: **A**. Its own forked JVM (sbt `testGrouping`) with its
   own container (production-like buffer pool, datadir on disk, `--innodb-stats-auto-recalc=0`
   from the start), thrown away afterwards. Not chosen: a container the spec starts in the
   shared JVM with `SharedTestDb.reregisterDefault()` afterwards (fragile if the spec fails
   half-way).
5. **Capture mechanism.** Decided 2026-11-13: **A**. A test-only ScalikeJDBC listener with an
   explicit context (`StatementCapture.within(scenario)`); a statement outside any context is
   recorded as "no context". The server's general log (B) only if the release check later needs
   statements no scenario runs.
6. **Fail or warn.** Decided 2026-11-13: **A**. In D, R1, R3 and the canary fail from day one;
   the browser baseline (P3, if built) warns for ~2 weeks of runs, then fails. Results go to the
   CI job summary, read by the PR's author and the merging agent.
7. **What is committed.** Decided 2026-11-13: **A**. The statistics snapshot, `rules.yaml` and
   (P3) the baseline TSV are committed; captured catalogs with sample values are CI artifacts.
8. **Release check cadence.** Decided 2026-11-13: **A**. Every release, read-only on the
   rehearsal copy (≈1–2 min), as a release-checklist row next to schema parity.
9. **10.11.** Decided 2026-11-13: **C**, 10.6 only for now:
   - no 10.11 snapshot and no 10.11 run until the server move is scheduled;
   - on ci.yml's 10.11 leg (weekly and master) `QueryPlanSpec` **skips with an explicit reason**
     (the server version and this decision), never passes silently;
   - when the move is scheduled, a 10.11 snapshot and one deliberate `QueryPlanSpec` run on
     10.11 become a step of the move plan ([MariaDB 10.11](2026-10-19-mariadb-10.11.md), "Moving
     production"). That run decides the per-server expected keys; the snapshot is per server,
     since the statistics tables' contents may differ.

   Not chosen: A (D on the 10.11 leg now with per-server keys, one deliberate run before the
   move).
10. **Timings.** Decided 2026-11-13: **A**. Never in CI; `plans.py time` is SELECT-only, refuses
    a target not marked disposable, and runs locally (and at release when a plan changed).
11. **The scratchpad scripts and `ExplainQueries.scala`.** Decided 2026-11-13: **A**.
    `scripts/perf/plans.py` absorbs the scratchpad scripts (not copied in as they are: hard-coded
    SQL and a secrets path); `test/gatling/setup/ExplainQueries.scala` is deleted in P2.
12. **Where D runs (changed 2026-12-02 by the maintainer).** No longer on every PR: test runs had
    grown long locally and on CI, and D is the one spec with its own MariaDB on disk. It runs only
    with `-Dwlxjury.query-plans=true` (`build.sbt`, `Test / testGrouping`), which `ci.yml` sets on
    master pushes, the weekly and manual runs, `release/*` PRs and PRs labelled `query-plans`;
    other PRs, `coverage.yml` and local `sbt test` leave it out and say so. The cost: a V100-class
    regression in an unlabelled PR is caught on master's push, before the release, not before the
    merge. The mentions of "every PR" above describe the design as decided on 2026-11-13.
