# The test work's next steps: specs in flight, packages, the serial group, small follow-ups (2026-12-23)

**State:** plan, asked for by the maintainer (2026-12-23); **decided 2026-12-23: every decision of §6 as recommended, and #489 waits for the packages plan's U7** (§6). It continues
the explicit-sessions plan's `parallel-specs` row and §7 ([2026-12-16-explicit-db-sessions.md](2026-12-16-explicit-db-sessions.md)),
the test-cost plan's §12, "Parallel spike" ([2026-11-30-test-framework-evaluation.md](2026-11-30-test-framework-evaluation.md)),
and testing practices §2.7 (the serial group), §2.7a (`sequential` or a reason) and §8.5 (forks, specs in flight).
It repeats none of them: what was built and measured is there.

**Where the figures come from.** Master `db949e15`. The spec classes, their bases, the serial marker and its reason
are read from the test sources (a class's lineage up to `SerialGroup` and the bases); each spec's seconds are its row
in `project/test-durations.tsv`: CI's per-spec times of #553's run (3 forks on 4 cores), the rows of specs split since
then estimated from one-fork times (#566, #570; testing §8.5). 548 spec classes, 546 in the file (not `QueryPlanSpec`,
run only with its flag, nor #571's `HeldConnectionCallSpec`), 652.6 s in all:

| Base | Specs | Seconds |
|---|---:|---:|
| the serial group (`SerialGroup`, any base) | 155 | 262.1 |
| `AppDbSpec`, `sequential`, not serial | 94 | 189.1 |
| `DbSpec`, `sequential`, not serial | 64 | 86.3 |
| `ScopedAppDbSpec` (#571, #573) | 22 | 54.2 |
| plain specs2 specs saying `sequential` | 135 | 48.2 |
| plain specs with `ExamplesAtOnce` | 8 | 5.6 |
| `AppSpec` (no shared database), not serial | 29 | 3.4 |
| `ScopedDbSpec` (#560) | 21 | 2.8 |
| `ScopedRollbackDbSpec` (#562) | 16 | 0.9 |
| `RollbackDbSpec`, munit, not serial | 3 | 0.0 |

**A caveat on the file: three rows are a fork's warm-up.** In #553's run the serial specs ran first in each fork, and
the first spec of a fork carried the shared app's start and the JIT's warm-up. `AuthorNormalizeAuthorizationSpec`
(21.2 s), `SeriesControllerSpec` (22.5 s) and `AccountSearchSpec` (21.1 s) take 0.1–2.5 s, 0.4–0.7 s and 0.7–1.3 s in
the latest local JUnit reports (2026-12-20 to 12-22). The warm-up is real time, but it belongs to whichever spec runs
first, so the file overstates those three and the fork balance places them as long specs. §1's `durations-refresh`
step deals with it. **Done 2026-12-23 in #585:** the file refreshed from CI run 51410343507 of master `40205f7f`; the
three rows are their real times now (1.7, 0.3 and 0.7 s), and the run's own warm-up rows (`ConnectionPoolConfigSpec`,
`GraphQLApiSpec`, `SeriesAssignSpec`) take their times from runs where they ran later (testing §8.5).

## 1. The full-suite A/B of specs in flight (`specs-ab`)

### Where it stands

- **Built:** `-Dwlxjury.test.specs-in-flight=N` (#553, off by default): up to N specs at once in each fork through
  `testkit.SpecGate`'s slots, the serial group alone through the gate's exclusive side, specs2's pool 2N (at least
  4), the shared pool `max(8, specs2 threads + 4)` (12 at 4, 14 at 5, 20 at 8; kept by the maintainer on #571's
  proposal, "revisited at the full-suite A/B before specs in flight becomes a default", the test-cost plan's §12).
- **Measured by chunk, never the whole suite:** at 4 in flight in one fork, `controllers.round.*` 1,489 pass (227.6 s
  at the default, 110–112 s at 4 after #571; 104 s after #573), the other controllers 1,551, `* -controllers.* -views.*`
  2,507 (#570); no failure only in parallel since #558.
- **The base to beat:** CI's test task 288–291 s at 3 forks on 4 cores (run 51406311149, master `d138e22f`, 6,051
  tests); locally 270 s at 3 forks (#449) and 205 s at 5 alone on the lock (the spike's ceiling run, test-cost plan §12),
  both on older bases.
- **The serial group's share:** 155 specs, 262.1 of 652.6 s (40.2 %); without the warm-up row of
  `AuthorNormalizeAuthorizationSpec`, about 241 of 631 s (38 %). By the refreshed file (#585): 256.7 of 629.3 s
  (40.8 %); at 3 forks 64, 94 and 99 s of serial specs in the three groups. It runs alone in each fork whatever N: at 3 forks that
  is about 87 s a fork in CI's seconds by #585's file, against about 130 s of the rest, which specs in flight can shorten. Once the rest
  runs at 4 in flight, the serial group is most of a fork's time, which is why §3 matters for the A/B's outcome.
  By the file of #678 (2026-12-30): 113 specs, 238.1 of 1,298.4 s (18.3 %); at 3 forks one spec at a time 101, 67 and
  71 s of serial specs in the three groups. At 3 forks and 4 in flight that is about 79 s of serial specs a fork
  against 88 s for the rest (353 s over 4), so by the rows the serial group is no longer most of a fork's time. But the
  rows overweight the specs whose examples run at once (testing §8.5, "A row is not a spec's wall time"): by the
  specs' wall times in that run the serial group is 32.8 % of the forks' time, about 105 s a fork against 54 s for
  the rest by the same model (215 s over 4), still most of it.

### The run

One builder, alone on the lock (`--lock --exclusive`, workflow §4.2), after one warm `Test/compile`, on a master that
has §5's `durations-refresh` (and `sbt-patch`, if taken first). The spike's cell runner and sampler (branch
`docs/parallel-spike-tools`, the test-cost plan's §12) record each run's process memory, the containers' memory and CPU,
and the forks' JUnit reports. Each fork logs its GC (`-Xlog:gc` to a file per fork), since the forks' 384m heap was
sized for one spec at a time (testing §8.5).

| Budget | A (today) | B (specs in flight) |
|---|---|---|
| the 5 GB slot | `slot-today`: 2 forks recycled (`-Dwlxjury.test.forks=2 -Dwlxjury.test.recycle=on`) | `slot-flight`: 1 fork, 8 in flight |
| 7 GB | `three-today`: 3 forks | `three-flight`: 3 forks, 4 in flight |
| 10 GB | `five-today`: 5 forks | `five-flight`: 5 forks, 4 in flight |

- **Runs:** A B A B A B per budget, the whole suite (`test`), 18 timed runs; then one more run of each B cell with
  `-Dwlxjury.test.pool-peak=true` (testing §8.6; it adds about 8 %, so not in the timed runs). The spike's three
  runs of today's setup spread by 1.0–2.2 %: a gain above about 5 % shows in three pairs.
- **Time:** about 4–6 minutes a run, so about 2 hours alone on the lock in all, at a quiet time (it holds every other
  builder's sbt run back).
- **CI's side:** the CI runner is CPU-bound (the spike: at most about 10 % to gain, by fewer forks' starts), so its cells
  are a memory question: `three-today` against 1 fork at 4 in flight and 2 forks at 2, three runs each by
  `workflow_dispatch`, which needs an input for specs in flight in `ci.yml` (`ab-ci`).

### What decides, and what follows

| Number | Read from | Rule |
|---|---|---|
| wall time | sbt's total, median and spread of the three | a B that is 5 % or more under its A is a gain |
| failures | the JUnit reports | any failure only in B is diagnosed by the explicit-sessions plan's rule for a failure seen only in parallel runs (§7), fixed in its own PR, and that budget's pair run again; none is retried away |
| flakes | the same example across a cell's runs | an example failing in some runs of a cell, either side, is a flake to fix before a default changes |
| the pool | `PoolPeak`'s files | a Hikari timeout, or a longest wait above about 100 ms, reopens `pool-rule` |
| memory | the sampler; the forks' GC logs | B's peak within its budget's figure (`--run-gb`, testing §8.5); an `OutOfMemoryError` or GC above a few per cent of a fork's time sets the fork heap for flight by its own measurement first |

What each outcome changes (`flight-default`, one PR, with testing §8.5, workflow §4.7 and CLAUDE.md's figures):
- **`slot-flight` wins:** the memory-limited runs (`AGENT_CHECK_ADMITTED_GB` below 3 forks' room) take 1 fork with 8 in
  flight instead of recycled forks (`TestForks.plan`), and the full suite's `--run-gb` for an agent's slot falls.
- **`three-flight` or `five-flight` wins:** an unset `specs-in-flight` defaults to the winning N for local runs; CI
  follows its own cells.
- **Neither:** specs in flight stays a measurement setting, §3's steps go first, and the B side of one pair is run
  again after them.
- **Any default change** also redoes the fork balance (`balance-serial`): `TestForks` balances on the specs'
  summed time, which assumes one spec at a time; with specs in flight a fork takes about its serial specs' time plus
  the rest's divided by N, so the serial specs are spread over the forks by their own time, and the warm-up row
  (above) is kept out of the balance.

### Steps

| Step | Label | What its PR shows |
|---|---|---|
| **Done 2026-12-23 in #585:** CI run 51410343507 of master `40205f7f`, 548 rows (321 changed), three warm-up rows set from runs where those specs ran later; the forks' expected times 218, 218, 218 s → 210, 210, 210 s at 3 (the old groups in the new times 201, 201, 227 s) and 131 → 126 s at 5 (the old groups 102–161 s); the serial share 40.8 %. With the new groups a fork ran out of heap: `SerialGroupSpec`'s and `ExamplesAtOnceSpec`'s class scans were held JVM-wide (about 120 MB to the fork's end), now held by each spec. **Open:** `SerialGroupSpec` takes 31–37 s in CI (3–9 s before 2026-12-23) and needs about 260 MB live while it runs, at a 384m heap: a follow-up. **Done 2026-12-24 in #590** (`serial-guard-cost`): one copy of each name and reference of the class reads, each method's steps and hits found once, no test class loaded to find the specs; the verdicts dumped before and after, no difference; alone in one fork 7–13 s → 3–4 s and about 165 → 75 MB live; after the 90 specs before it in its fork of 3, 22–38 s (37 full collections of a full heap) → 4–6 s. Its row in the durations file waits for the next refresh. **Done 2026-12-24 in #595** (`durations-touchup`): `SerialGroupSpec` 31.4 → 7.0 s and `ExamplesAtOnceSpec` 7.0 → 5.4 s from master's CI run 51455834586 of `b7d61474`, nothing else; the forks' expected times 210 → 201 s each at 3, 126 → 121 s at 5. Refresh the durations file from master's latest green CI run (its `test-reports` artifact, testing §8.5), the warm-up rows named in the PR. **Done 2026-12-30 in #678** (`durations-again`): CI run 52754693154 of master `be219f36` (#671), 607 rows (446 changed by 0.1 s or more; seven added, from #672's run for its four), five rows of a fork's start set from runs where those specs ran later or from one fork locally; the rows' sum 662.9 → 1,298.4 s, since a spec whose examples run at once counts each example's time (1.75–1.84 times its wall time); the forks' expected times 222 → 433 s each at 3 forks one spec at a time (CI; the old groups in the new times 408–455 s), 87 → 168 s each at 3 forks 4 in flight (165–171 s) and 52 → 101 s each at 5 (93–107 s); the serial group (113 specs) 18.3 % of the rows' seconds, 32.8 % of the forks' wall time. **Open:** the file in each spec's wall time instead of the sum of its examples (`durations-walls`, proposed in #678) | `durations-refresh` | the file's specs against the compiled ones; the three forks' expected times before and after |
| **Done 2026-12-24 in #599:** the results in the test-cost plan's §12 ("The full-suite A/B of specs in flight"): 4 in flight −28.0 % at 3 forks (286 → 206 s) and −24.4 % at 5 (225 → 170 s; −10.6 % on master after #596), 1 fork at 8 in flight +14.5 % at the 384m heap (−5 % at 768m); the failures seen only in flight fixed in #596 and #598, one distribution failure at 8 in flight open; CI's cells within CI's noise; recommended: 4 in flight for local runs of 3 or more forks that aren't recycled, with `balance-serial`. **Done 2026-12-24 in #603** (`spec-ids-own`): the other fixtures that assumed nobody beside them writes their rows: the monument rows of `GroupedListSpec`, `RoundListDbSpec`, `RegionMenuSpec` and `HelpLinksPageSpec` in a block of a range of their own (`Unique.monuments`, the ranges listed there), and `SecuredSpec`'s `getId + 1` and `MutationAuthorizationSpec`'s `job.id + 1000` as missing ids now 999999; no failure reproduced (the specs read no column the upsert rewrites); the specs' literal wiki account names (`"Board member"` in 15 files), which the app looks up across every account, listed in the PR for later. **Done 2026-12-24 in #605** (`wiki-names-own`): those names of each example's own, `Unique.wikiName("Board member")` (`Board member <n>`), in every spec that writes a wiki account name or a file author naming one; expectations built from the same value, not by `CoiMembers.normalize`; testing practices §1.9a. The A/B: results as a subsection of the test-cost plan's §12, with a decision for the maintainer | `specs-ab` | the 18 runs and the pool runs (medians, spreads, gains), failures only in one side with their causes, memory, CI's cells |
| **Done 2026-12-24 in #600:** an unset `specs-in-flight` is 4 in a local run of 3 forks or more that `TestForks.plan` doesn't recycle, 1 on CI, in a recycled run and with fewer forks; with specs in flight the serial specs are spread over the forks by their own time and the others counted at their time over N (expected per fork at 4 in flight 127, 115, 103 → 115 s each at 3 forks, 51–83 → 69 s at 5); the full run at the default alone on the lock passed at 3 forks (6,118 examples, peak 6.06 GB of 7) and 5 (7.89 GB of 10), under outside load, so its times aren't comparable with the A/B's; the durations refreshed one spec at a time. **Open:** the distribution failure at 8 in flight, the slot cell at a 768m heap (a quiet timed A/B), the pool rule for 8 in flight (379 ms). The default and the balance, by the result | `flight-default`, `balance-serial` | `TestForksSpec` examples for the new rules; one full run at the new default, alone on the lock; the docs' figures |

### Decisions

- **`ab-matrix`:** the six cells above, three alternated runs each, plus one pool run per B cell. Recommended: yes;
  examples in flight need no cell of their own, since each converted package already runs its examples at once at
  any N.
- **`ab-rule`:** a default changes only on a gain of 5 % or more, no failure only in B in any run, no pool timeout,
  and memory within the budget. Recommended: yes.
- **`ab-ci`:** add a `workflow_dispatch` input for specs in flight to `ci.yml` in the A/B's PR, for CI's cells.
  Recommended: yes; it is off unless set.
- **`ab-timing`:** run the A/B now (after `durations-refresh`) or after §3's serial steps? Recommended: now. Specs in
  flight already reaches every spec (unconverted ones keep their examples in order), so the result stands; after §3,
  one pair per budget again.
- **`flight-default`** (asked after #599's results): should local test runs with 3 or more forks run 4 specs at a
  time per fork by default, together with the serial group spread by its own time (`balance-serial`), while CI and
  the memory-limited runs stay as they are? **Decided 2026-12-24 (the maintainer): yes**, as #599 recommends: an
  unset `specs-in-flight` defaults to 4 for local runs of 3 or more forks that `TestForks.plan` doesn't recycle.
  The memory-limited runs (its recycled forks, such as 3 recycled forks at `--run-gb 6` on 12 cores) stay one spec
  at a time even with 3 or more forks; one fork at 8 in flight waits for its own heap, a quiet timed A/B, a pool
  run under 100 ms and the open distribution failure resolved (diagnosed and fixed, or shown to be unrelated).
  CI keeps 3 forks, one spec at a time; `balance-serial` in the same PR.

## 2. More `ScopedAppDbSpec` packages

### Where it stands

Converted: 22 specs on `ScopedAppDbSpec` (#571's 20 `controllers.round` page specs, `RoundUploadDatesSpec` in #573,
`HeldConnectionCallSpec`), 21 on `ScopedDbSpec` (#560), 16 on `ScopedRollbackDbSpec` (#562): 57.9 s of the file.
Still `sequential` on a database base outside the serial group: **159 specs, 275.4 s** (94 `AppDbSpec`, 189.1 s; 64
`DbSpec`, 86.3 s; `db.ColumnLengthSpec` on `RollbackDbSpec`), about 233 s without the two warm-up rows. What a
conversion gained: #560's package −38 % of its examples' time in one fork, #571's −42 % (median 53.3 → 30.9 s).

### Inventory, by the packages a PR would take

Seconds from the file; (App) `AppDbSpec`, (Db) `DbSpec`.

| Package | Specs | Seconds | Specs and seconds | What its conversion likely needs | Size |
|---|---:|---:|---|---|---|
| `services.distribution`, `.source` | 14 | 49.9 | RoundMembershipHandlerSpec 12.2, RoundDistributionJobSpec 10.7, RoundRedistributionFiltersSpec 5.4, RoundConflictsHandlerSpec 5.1, RoundReviewFlowSpec 3.1, SourcePreviewSpec 2.8, CoiRoundSpec 2.5, CommonsCategoryIntakeSpec 2.0, ExcludeRoundsSpec 1.8, RoundReviewJurorsReapplySpec 1.4, SourcePreviewListSpec 1.3, PreviousRoundsMergeSpec 0.7, CategoryClauseSpec 0.7, ListReasonsSpec 0.2 (all Db) | jobs read by the example's round (16 reads of `job`), the whole-database recount scoped or repeated until the example's round is clean (#560's `RoundImageVotelessReadersSpec`), `RoundImageCounts` reads (3), five fixed ids; no app, so no held-connection check (packages 1 and 2's shape) | M |
| `controllers.round.header` | 2 | 17.7 | RoundActionsParitySpec 16.3, RoundHeaderDbSpec 1.4 (Db) | the longest unconverted spec, 21 examples each building a phase contest (`RoundPhaseFixtures`, already per example); a spec-level service `val` to check for shared state | S |
| `controllers.round.edit`, `.steps`, `.form`, `.settings` | 17 | 47.4 | RoundRulesPageSpec 12.4, RoundFormRefusalSpec 8.7, CutPickerFormSpec 8.5, RoundEditPageSpec 4.6, RoundSaveContestAuthorizationSpec 3.8, RoundTrackSpec 2.4, RoundSetupWizardSpec 1.3, RoundDetailsSpec 1.3, RoundSetupStepsSpec 1.2, RoundChangesSpec 0.7, RoundExcludeRoundsFormSpec 0.7, RoundAverageRuleFormSpec 0.4, RoundCutListContestAuthorizationSpec 0.4, RoundWorstMarkFormSpec 0.3, RoundEditStateLoadSpec 0.3, RoundScoreRuleWarningSpec 0.2 (App), RoundEditStateLoadDbSpec 0.2 (Db) | Commons fakes by key (8 uses), the recount's `counts_gen_done` (#571's fix in `RoundRulesPageSpec`), 20 `DB.localTx` to check against `ScopedAppDbSpec`'s call check (no `route` while holding a connection, testing §2.4a) | M |
| `controllers.round.source` | 9 | 30.2 | RoundSourceApplySpec 10.2, RoundListCsvSpec 8.6, RoundSourcePreviewSpec 7.9, RoundMembershipAbandonSpec 1.0, RoundSourcePreviewCutSpec 0.7, CommonsCategorySourceSpec 0.6, RoundReapplySourceSpec 0.6, RoundFindFilesAgainSpec 0.4, RoundSourceReasonsSpec 0.2 (App) | the most app calls next to a spec's own transactions (54 `DB.localTx`), jobs (11), Commons fakes (15); requests read after without awaiting (#571's review, testing §7.5) | M |
| `controllers.round.jurors` | 9 | 27.1 | RoundJurorsPageSpec 11.4, RoundJurorsAuthorizationSpec 4.3, OwnVotesJurorChangesSpec 4.1, RoundReassignAuthorizationSpec 2.4, RoundQuorumAuthorizationSpec 2.3, ReviewPlacesJurorsFormSpec 1.4, ReviewAfterDistributionSpec 0.8, RoundJurorWarningsSpec 0.3 (App), ReviewPlacesJurorsFormDbSpec 0.1 (Db) | the distribution's inline jobs and their reads (6), rebalance jobs left active (#566's app bug, `AccountJoinJdbc.rebalancesAdding`) ended by each example | M |
| `controllers.round` rest | 11 | 6.2 | RoundPhasesSpec 1.2, RoundViewersSpec 1.2, GroupedListSpec 1.1, RoundsPageReadsSpec 0.9, RoundListDbSpec 0.6, the four `files.list` list specs 0.1 each (Db); RoundStatCountsSpec 0.4, RoundsFilterSpec 0.4 (App) | the recount in `files.list` (8 uses) | S |
| `controllers.contest.series` | 2 | 27.5 (about 5.5) | SeriesControllerSpec 22.5 (a warm-up row), SeriesAdminAuthorizationSpec 5.0 (App) | one `findAll()`; root's lists already split to `SeriesAssignSpec` (#566) | S |
| `controllers.account.*` | 19 | 26.4 (about 6) | AccountSearchSpec 21.1 (a warm-up row), RemoveMemberSpec 0.8, AccountOverrideSpec 0.7, PasswordLinksListSpec 0.7, DuplicateAccountsSpec 0.5, OwnAccountSpec 0.5, LoginSpacesSpec 0.4, and 12 more under 0.4 s (App and Db) | captures by ids already (#558); the search by a word of the example's own (#566) | S |
| `controllers.gallery.*` | 18 | 16.3 | ImageProxyWidthSpec 3.3 (Db), OwnVotesSpec 1.6, VoteRatingGuardSpec 1.4, JurorCommentsReportSpec 1.4, CommentsReportSpec 1.3, LargeImageSpec 1.2, CriteriaResultsPageSpec 1.1, CommentsByPersonSpec 1.0, ViewMenuSpec 1.0, and 9 more under 1 s | `CriteriaResultsPageSpec`'s committed criteria (#562's note), one `findAll()` | S |
| `controllers.jobs` | 6 | 8.1 | RoundsJobManageSpec 6.9 (3 examples), RoundJobHoldSpec 0.6, JobControlsReturnSpec 0.3, JobTitleLabelSpec 0.3, JobControllerSpec 0.0 (App), RoundJobHoldDbSpec 0.0 (Db) | 12 `DB.localTx` next to requests, Commons fakes (3) | S |
| `services.*` rest | 14 | 4.8 | FileAuthorSpec 1.1, DeletedFilesSpec 0.5, SeriesAdminsSpec 0.5, LocalImageCacheFileCheckSpec 0.6, the `services.round` four 1.2 in all, and 6 more (Db) | five `findAll()` to scope | S |
| the rest. **`MutationAuthorizationSpec` and `CoiAuthorizationSpec` done 2026-12-27 in #652:** on `ScopedAppDbSpec`, 66 examples at once; the rows and reads were the example's own, so what changed is four queued jobs' fixed subject round 1 (a stopped round of the job's contest now), five votes through the spec's `call` (the held-connection check) and a round's conflicts jobs read by subject type; every refusal unchanged (104 before and after); one fork 9–13 s `-- sequential` → 5–6 s at once; at 4 in flight twice (once shuffled), 114 examples passing with five serial specs and the two guards; two mutations, each failing its scoped read. **19 more done 2026-12-30 in #671 (`last-specs-scoped`):** the specs on `DbSpec` (5) and `AppDbSpec` (14) outside the serial group but three (`bases-end-state`, below), the ten own-app specs of #654 and #657 among them, on `ScopedDbSpec` and `ScopedAppDbSpec`, 145 examples at once; their rows and reads were the example's own already, so what changed is `OAuthRouterSpec`'s fake Google (one provider an app, not one object whose profile each example set), `ThumbSwitchBackPagesSpec`'s Wikimedia requests (read by the example's contest's files, not a queue cleared before each example) and `StyleSpec`'s direct filter call (through `runChecked`); one fork 22–45 s `-- sequential` → 23–27 s at once in three alternated pairs (a loaded host); at 4 in flight twice (once shuffled) | 38 | 13.8 | MutationAuthorizationSpec 2.3, DistributeImagesBatchSpec 1.3, CoiAuthorizationSpec 1.2, HelpLinksPageSpec 1.1, AppendImagesSpec 1.0, and 33 more under 1 s in `controllers`, `controllers.site(.http)`, `controllers.contest(.imports)`, `api`, `graphql`, `security.access`, `views.site`, `modules`, `org.intracer.wmua(.cmd)`, `db`, `db.scalikejdbc.platform`, `testkit` and the default package | most need only the base (`controllers.site.http`'s literal ids are values in log-line checks, not rows) | S |

**What a conversion needs** (the patterns of #560, #562, #569, #571; testing §1.9a, §2.7a "Converting a spec"):
fixtures on database-assigned ids and `Unique` values per example, not per spec (a spec's `private val` is shared
by examples at once); Commons titles, categories and wiki names each example's own (#569: the registry refuses a key
another running example holds); reads scoped to the example's rows (no whole-table counts, `findAll()` or whole-database
recounts asserted); no app call while the example's thread holds a connection (`HeldConnectionCallSpec`); requests
awaited before what they wrote is read; the caches reset at each example's start (`RoundImageCounts`' generation since
#571); no joining of expectations: a mutable spec throws a failed `must` or `===` where it is, so every line is
checked (testing §2.7a, checked in #622); only an acceptance spec or a `Result` built without a matcher needs `and`.
Each PR measures its package in one fork, `-- sequential` against at once, alternately, and runs it at 4 in flight.

**Order by time saved per effort.** A package's examples at once save about 40 % of its examples' time in one fork,
and with specs in flight they shorten a fork's tail most where a long spec ends it. So: `parity-package`
(`RoundActionsParitySpec` alone, 16.3 s, small), `distribution-package` (49.9 s, DAO-level like packages 1 and 2),
`edit-package` (47.4 s), `source-package` (30.2 s), `jurors-package` (27.1 s), then `small-sweep`: the account,
gallery, jobs, series, services and remaining packages (about 75 s of the file, about 35 s without the warm-up rows),
most of whose specs need only the base, as 15 of #560's 20 did. When the last `DbSpec` spec is converted, `DbSpec`
drops `sequential` and `ScopedDbSpec` goes (testing §2.7a's end state); the same for `AppDbSpec`.

**The bases' end state (`bases-end-state`), after `last-specs-scoped` (2026-12-30).** Every spec left on `DbSpec` (38)
and `AppDbSpec` (55) is in the serial group but three beside it on `DbSpec`, and none of them says `sequential` itself:
each runs its examples in order because its base does. So "`DbSpec` drops `sequential` and `ScopedDbSpec` goes" now
takes:
- **the three beside the group converted:** `VoteGalleryIndexSpec` (its examples run their DDL in turn on one scratch
  database of the spec's), `TxRunnerSpec` (its titles' suffix, a `var` the spec sets before each example, and
  `TxRunnerTitles`' self-type on `DbSpec`) and `JobSchedulerSpec` (its schedulers in one buffer of the spec's, stopped
  after each example, #669), each on `ScopedDbSpec` with that state made the example's own, or saying `sequential` with
  its reason; `ExamplesAtOnceSpec` lists them (`OnSequentialBaseBeside`) until then. **Done 2026-12-30 in #681
  (`three-beside`):** all three on `ScopedDbSpec`, 56 examples at once, none `sequential`: a scratch database an example
  (`VoteGalleryIndexSpec`, dropped after the spec), the titles a value an example makes (`TxRunnerTitles()`, no
  self-type; `TxRunnerQuietLogSpec`, serial, makes its own too) and the background schedulers stopped by the example
  that made them (`JobSchedulerSpec`'s `ownSchedulers`, which a scheduler needs to be made at all); its two examples
  timed by a big job's length hold its last step on a latch, and the hand-back's wait is 10 s; it passed at 4 in flight
  in ten runs (one shuffled) at a load average of 20–41 on 12 cores; one fork 10.0–13.5 s
  `-- sequential` → 5.5–6.6 s at once in three alternated pairs; three app mutations, each failing its spec;
  `OnSequentialBaseBeside` is empty (#672's two FakeOAuth specs are on `ScopedAppDbSpec`, `sequential` with their
  reason, since #676). **Done 2026-12-30 in #686 (`fake-oauth-own`):** those two, `OAuthAcceptSpec` and
  `LinkPageProvidersSpec`, run their 29 examples at once, none `sequential`: each example that signs in takes fake
  providers and a tag of its own (`FakeOAuth.oauthApp`, an `ExampleOAuth`), not the spec's one Google, one Wikimedia
  and a tag set before each example; `OAuthControllerSpec` and `AccountHandoverSpec` take the same and stay serial
  (lock waits); one fork 2.1–2.7 s `-- sequential` → 0.8–1.7 s at once in three alternated pairs; three mutations
  (a controller on other providers, one `ExampleOAuth` for the spec, providers shared by the examples), each failing;
- **the serial specs keep their order:** `SerialGroup` says `sequential` (a self-type `SpecificationLike`, as
  `CleanTablesEachExample` has; its probes, `SerialGroupProbes`' `Reasoned` and the rest, which are no specs, get a
  spec parent), or each of the 90 says it; `ExamplesAtOnceSpec` takes the `serialReason` as the reason already;
- **the rename:** `ScopedDbSpec` → `DbSpec` (110 specs since `three-beside`) and `ScopedAppDbSpec` → `AppDbSpec` (159), the bases' bodies
  joined (`DbSpecBase`, `AppDbSpecBase` stay, or go into the bases), the call check on the joined `AppDbSpec`, which
  the serial lock specs then pass by too (they hold a lock while a request waits for it on purpose, testing §2.4a:
  they would need `AppDbSpecBase` or an exemption), and `ExamplesAtOnceSpec`'s and `ExamplesAtOnceProbes`' bases;
- **`ReadOnlyFixtureSpec`** (on `AppDbSpec`; 10 of its specs without the serial marker) says `sequential` itself or is shown
  to run its read-only examples at once (its write check is per example);
- **`RollbackDbSpec`** the same way, once its five specs outside the group (`ColumnLengthSpec`, `ImageSpec`,
  `SelectionSpec`, `RoundSpec`, `UserDbSpec`) are on `ScopedRollbackDbSpec`.

Not done in `last-specs-scoped`: the rename touches about 270 spec files, most of them also in open PRs, and the
lock specs' call check is a decision. Recommended: one PR of its own when few spec PRs are open, the `SerialGroup`
change first (small, and the rest only renames).

### Decisions

- **`package-order`:** the order above. Recommended: yes; `parity-package` first as the smallest with the largest
  single tail.
- **`small-sweep`:** convert the small packages by area in a few larger PRs (each with its measurement and a
  mutation per pattern used), not one PR per package. Recommended: yes; their specs are under 1 s each and mostly
  need only the base.

## 3. More specs out of the serial group

### Where it stands

155 specs, 262.1 s of the file (above). Shrunk by #559 (165 → 162), #566 (166 → 161), #565 (`FlywayUpgradeSpec`), #570 (161 →
156 of 546) and #573 (`RoundUploadDatesSpec`). With specs in flight a spec that leaves frees its seconds of a fork's exclusive time, less what it then
costs among the others (roughly its seconds divided by N).

### Inventory, by reason

Each spec in one group, by its hardest reason; seconds from the file.

| Reason | Specs | Seconds | Specs and seconds | What would let it leave, or why it stays |
|---|---:|---:|---|---|
| a `ReadOnlyFixtureSpec`'s write check, every table's state read as root | 13 | 48.7 | RoundMenuParitySpec 16.8, RoundActionsPagesReadSpec 7.0, RoundsFilterReadSpec 5.2, RoundRulesPageReadSpec 4.3, GraphQLRoundsReadSpec 4.3, RoundQuorumAuthorizationReadSpec 3.3, RoundFrameReadSpec 2.6, CutPickerFormReadSpec 1.9, RoundSourcePreviewReadSpec 0.9, NavbarMenusReadSpec 0.8, GraphQLApiReadSpec 0.7, VoteRatingGuardReadSpec 0.6, AuthorsReadSpec 0.3 | the check reads the server's counters and every table's checksum (testing §2.1b), which another spec's writes change; it could leave only if the check were scoped to the fixture's own rows (by its contests and accounts), a design change (`write-check-scope`); the spike must also scope the fixture's setup, since `ReadOnlyFixtureSpec.setUp` runs `SharedPlayApp.truncateAll()` before each build and each rebuild after a write, deleting the rows of examples beside it: the setup deletes only the fixture's own rows, or the specs keep the serial marker |
| a root-wide job's one dedupe key, or a started scheduler | 16 | 38.2 (about 17) | AuthorNormalizeAuthorizationSpec 21.2 (a warm-up row; 0.1–2.5 s), JobSchedulerSpec 10.2, RoundJuryChangesSpec 1.4, RoundDistributionJobLockSpec 0.9, SeriesAssignSpec 0.8, RoundHoldSpec 0.7, RoundImageCheckSpec 0.6, RoundImageCheckAuthorizationSpec 0.6, ReuseReportControllerSpec 0.6, RoundImageCheckResultPageSpec 0.5, FirstUploadBackfillAuthorizationSpec 0.3, AuthorNormalizeSpec 0.3, JobNumberFlashSpec 0.1, JobFollowUpSpec, ImportScaleSpec, FirstUploadBackfillSpec 0.0 | the global keys are by design: stay. `JobSchedulerSpec` is the scheduler's own spec: stays (its lease waits, triage T7, could be backdated to shorten it). `RoundJuryChangesSpec`, `RoundHoldSpec` and `ImportScaleSpec` could run their jobs by id (`JobById`, #570): about 2 s |
| a Play app of its own | 23 | 35.0 | SecurityHeadersSpec 5.0, RoundSourceCheckSpec 3.3, ThemeSwitchSpec 3.2, GalleryOrderSpec 2.3, CriteriaOffSpec 2.1, GalleryRegionsSpec 1.9, ContestsFilterSpec 1.9, ContestFilesPageSpec 1.9, ImportSourceCheckSpec 1.8, SharedMessagesSpec 1.4, AverageRulePagesSpec 1.4, RoundListCsvOwnAppSpec 1.1, SetupSpec 0.9, RoundEditPageOwnAppSpec 0.9, PageCsrfTokenSpec 0.9, LoginCsrfSpec 0.9, StyleSpec 0.8, RoundJurorsOwnAppSpec 0.7, ImageProxyControllerSpec 0.7, OAuthRouterSpec 0.6, RoundFilesDisqualifiedJobSpec 0.5, FormColumnLengthSpec 0.5, AccountReviewFixesSpec 0.3 | an app's start resets logback and its stop may take the default pool (testing §2.7). They could leave only if a test app could start without either: unknown, a spike (`own-app-spike`) |
| memory | 1 | 29.0 | LocalImageCacheServiceSpec 29.0 | its 48 MB decodes, two at a time, in a 384 MB heap stay serial. But most of its time is elsewhere (local reports): the widths example 10.9 s, the retries' backoff 6.0 + 3.8 + 2.0 s. Those examples to specs of their own, the backoff injected (`image-cache-split`): up to about 23 s out of the group |
| a lock wait read as root. **Done 2026-12-30 in #667 (the vote gate):** the gate's wait the setting `wlxjury.votes.gateWaitSeconds` (production's 3 s), 1 s in the tests' config: `RoundRatingChangeSpec`'s and `RoundCountsVoteSpec`'s waits 3 → 1 s, `VotePauseLockSpec` waits out production's 3 s once; `VoteGateWaitSpec` added | 19 | 23.7 | RoundRatingChangeSpec 5.0, VotePauseLockSpec 3.8, VoteMovesLockSpec 2.4, AccountInvitationSpec 1.6, MonumentListImportSpec 1.3, RoundRulesLockSpec 1.1, RoundMembershipHandlerLockSpec 1.1, RetireAccountDbSpec 1.1, CriteriaRateSpec 1.0, AccountSearchLockSpec 0.9, JurorRecheckSpec 0.8, WritePathLockSpec 0.6, RoundFormRefusalLockSpec 0.6, OAuthControllerSpec 0.6, CoiDisqualifyLockSpec 0.6, RemoveMemberDbSpec 0.4, LastAdminGuardSpec 0.4, RoundImageLockSpec 0.2, RoundHoldLockSpec 0.2 | `LockWaits` reads the whole server's `INNODB_TRX`: stay, already small lock specs. The two longest waited out the 3 s vote gate (triage T7): now 1 s in the tests (#667) |
| a cleanup inside an example or before each | 25 | 19.7 | RoundCriteriaSpec 3.4, UsersFilterSpec 3.3, RoundReviewJurorsReapplyPageSpec 2.5, JurorConflictVotesSpec 2.1, CutPickerRankingSpec 1.3, AddFromContestSpec 1.3, AuthorsSpec 0.7, SecuredSpec 0.6, RoundImageReadParitySpec 0.6, ReuseApiSpec 0.6, ContestTemplateSpec 0.6, SharedCategoryGuardsSpec 0.5, LoginControllerSpec 0.5, ReuseReportSpec 0.4, RoundJurorChangesSpec 0.3, DiagnosticsApiSpec 0.3, and 9 under 0.2 s (`SelectionSpec`, `RoundSpec`, `ImageSpec`, `UserDbSpec`, the munit `ContestSpec`, …) | assertions scoped to the example's rows and the cleanup dropped (#566's `AccountSearchSpec`: a word of the example's own); the examples that must read every row to a small serial spec. #566 and #570 found several cleanups were leftovers (`clean-scope`) |
| the handlers' lock specs | 4 | 17.9 | RoundReassignJobSpec 5.9 (31 examples), RoundRebalanceJobSpec 5.8 (51), HandlerLocksSpec 3.4 (9), RoundQuorumJobSpec 2.8 (24) | each mixes lock waits, threads, a started scheduler, DDL (`RoundRebalanceJobSpec`'s `ALTER TABLE round_user`) and cleanups inside examples with plain examples: the waits, threads and DDL to `<Name>LockSpec`, the scheduler's runs by id (`JobById`), the cleanups scoped (`handler-split`) |
| DDL, or a connection outside the pools | 9 | 14.1 | PasswordStorageSpec 6.7, GraphQLApiSpec 3.5, RoleAssignmentSpec 1.7, SessionsSpec 1.1, VoteGalleryIndexSpec 0.3, NewAccountProductionSchemaSpec 0.3, ApiTokenScopeSpec 0.3, TxRunnerSpec 0.1, SqlLoggingSpec 0.1 | the DDL examples to a spec of their own (`PasswordStorageSpec`: one `DROP TABLE` example of 26 and two every-thread captures), or on a scratch database as `FlywayUpgradeSpec` (`SerialGroupSpec.Beside`) (`ddl-split`) |
| threads of the spec's own, no lock wait | 9 | 11.6 | RoundCountsVoteSpec 3.3, ImageProxyFileCheckSpec 2.7, AccountJoinSpec 2.1, RoundFileListSpec 0.9, CommonsFileCheckSpec 0.9, RoundCreationResubmitSpec 0.7, DistributeEndCheckSpec 0.6, PageImportSpec 0.3, ReadinessControllerSpec 0.1 | the guard counts threads on the database because a thread may wait on another spec's rows; where its threads touch only the example's rows, a listed allowance with its reason, as `SerialGroupSpec.Beside` (`threads-allow`, a guard decision) |
| the test harness's own specs | 8 | 7.7 | WriteCheckSpec 3.6, SpecGateSpec 2.3, SharedWikimediaSpec 1.8, StatementsSpec, ReadOnlyFixtureBaseSpec, LogCaptureSpec, ExamplesAtOnceRunSpec, DbWritesSpec 0.0 | stay: they check the JVM-wide facilities themselves |
| a swap of the default pool | 7 | 5.6 | ConnectionPoolConfigSpec 2.1, RoundCountsLockSpec 1.1, RoundCountsSpec 0.8, MigrationOrderSpec 0.8, AllowedHostsSpec 0.7, UserPasswordSpec 0.1, ReadinessDatabaseSpec 0.0 | stay |
| a request's statements on the app's threads | 6 | 5.0 | RoundsRowSpec 2.1, RoundPhasesBatchSpec 0.9, RoundFilesDisqualifiedStatementsSpec 0.9, RegionMenuSpec 0.5, RoundFilesStatementsSpec 0.4, RoundJurorsStatementsSpec 0.2 | a count by request (the request's statements tagged on the app's threads) would let them leave: M for 5 s; not proposed |
| "no line of any thread names …" | 7 | 4.6 | ShareLinkSpec 1.4, ApiTokenPageSpec 0.8, WikiConfirmSpec 0.7, ApiSpec 0.6, AdminSetPasswordSpec 0.5, RetireAccountSpec 0.4, OAuthChooserSpec 0.2 | the value checked absent is the example's own (a `Unique` email, token or name): another spec's lines can't contain it, so an absence check over every thread is safe beside others; a capture for it apart from `everyThread` (`absent-lines`, a guard decision). `ApiSpec`'s lines with no id stay |
| a container or database of its own | 5 | 1.1 | GatlingSmokeSpec 1.0, CurrentDatabaseColumnsSpec 0.1, SchemaBaselineSpec, LocalImageCacheServiceDockerSpec 0.0, (QueryPlanSpec, its own group) | stay |
| a JVM-wide cache (`SerialGroupSpec.Unseen`) | 4 | 0.2 | RoundImageCountsDbSpec 0.1, RegionCountInvalidationSpec 0.1, RoundImageCountsSpec, RegionCountCacheSpec 0.0 | stay |

**The ones named as next** (the maintainer): the reassign, rebalance and quorum handler specs with `HandlerLocksSpec`
(17.9 s, `handler-split`); `RoundCriteriaSpec` (3.4 s: the criteria catalogue page lists every criterion, the shipped
ones exactly, names unique, every criteria rate counted: the shipped ones checked present, the example's own by
`Unique` names, the rates counted by its round) and `UsersFilterSpec` (3.3 s: root's all-users page counts every
account: filtered by a word of the example's own, the unfiltered totals to a small serial spec), both `clean-scope`;
`RoundCountsVoteSpec` (3.3 s: two requests that each wait out the vote gate on its own round's row, `threads-allow`).

### Steps, by seconds freed

| Step | Label | Frees (file seconds) | What its PR shows |
|---|---|---:|---|
| `LocalImageCacheServiceSpec`'s widths and retry examples to specs of their own, the backoff injected. **Done 2026-12-24 in #610:** the service's `retryUnit` (a second by default); `LocalImageCacheRetrySpec` (the retries at a millisecond a second, `retryDelay` at the default, 2 examples added, each proved by mutation) out of the group; `LocalImageCacheWidthsSpec` beside it (`SerialGroupSpec.Beside`: its futures, on services whose database reads its examples never reach; about 50 MB after a collection); the 16 MB response kept in the group; one fork 24.8–26.0 s of the group → 6.6–8.6 s, about 17–19 s out; `Retry-After: 0` found parsed as a date by Pekko HTTP 1.0.1 (the old examples timed the backoff) | `image-cache-split` | up to about 23 | the moved examples' requests and expectations unchanged (testing §4.1a), the backoff's wiring by mutation, one-fork times |
| the four handler specs split. **Done 2026-12-25 in #613:** `RoundReassignJobSpec`, `RoundRebalanceJobSpec` and `RoundQuorumJobSpec` on `ScopedDbSpec` (28, 44 and 20 examples at once); their examples with another transaction at once (another request inside a step, voters beside a started scheduler, waits seen as root, the `ALTER TABLE`) unchanged in `RoundReassignJobLockSpec`, `RoundRebalanceJobLockSpec` and `RoundQuorumJobLockSpec` (3, 7 and 4), each pair on a fixture trait whose lock-spec subclasses add the other request; `HandlerLocksSpec` whole (each example waits on a lock); `JobById` unused (only the moved voter examples start a scheduler); the reads of every row scoped to the round, each proved by mutation; one fork 27.0–40.2 s of the group → 11.6–12.1 s (14.0 s by the durations file); the plain specs at 4 in flight twice, 580 examples of `services.distribution` passing | `handler-split` | up to 17.9 | the lock specs' examples unchanged, the rest at 4 in flight twice, a mutation per scoped read |
| `RoundCriteriaSpec`, `UsersFilterSpec`, the leftover cleanups. **Done 2026-12-25 in #618 and #619** (two parts). #618: `RoundCriteriaSpec` reads its own criteria by `Unique` names after the shipped nine and counts its round's rates; `UsersFilterSpec` reads its own accounts and a contest type of its own (`UsersFilterPages`), its two examples over every account to `UsersFilterAllAccountsSpec` (serial); the cleanups of `RoundReviewJurorsReapplyPageSpec`, `JurorConflictVotesSpec` and `CutPickerRankingSpec` were leftovers; 14.9 s out of the group and about 1.3 s in. #619: six more leftovers dropped; `RoundSpec`, `ImageSpec`, `SelectionSpec`, `ContestSpec`, `ContestTemplateSpec`, `AddFromContestSpec` and `RoundImageReadParitySpec` read their own rows (a foreign row added proves each read); the examples over every row, unchanged, to five small serial specs (`FindAllFreshTableSpec`, `ContestTemplateListSpec`, `LoginEmptyDatabaseSpec`, `FirstRootAuthVersionSpec`, `AddFromContestRootSpec`); 4.8 s out and 0.4 s in; the group 158 → 143 specs with both. Left: `ReuseApiSpec`, `ReuseReportSpec`, `DiagnosticsApiSpec`, `SharedCategoryGuardsSpec` (root-wide reads or a key of the whole table: a design change each) | `clean-scope` | up to 19.7 | scoped assertions by mutation (a foreign row counted fails), every negative authorization case kept |
| the write check scoped to the fixture's rows. **Done 2026-12-26 in #639:** each spec names its fixture's roots (`fixtureRows`), `testkit.FixtureRows` reads 37 of the 40 tables by their keys; beside other specs the check reads the fixture's rows only and a build again deletes only them; one spec at a time (CI) the check stays the whole server's and the build fails on a row its roots miss (`WriteCheckScopeSpec`: 9 writes seen by both, 11 by the whole check alone). Out of the group: `RoundMenuParitySpec`, `RoundActionsPagesReadSpec`, `RoundsFilterReadSpec`, `RoundRulesPageReadSpec`, `RoundQuorumAuthorizationReadSpec`, `CutPickerFormReadSpec`, `NavbarMenusReadSpec`, `VoteRatingGuardReadSpec`, `AuthorsReadSpec` (40.2 s of the file) and `ReadOnlyFixtureBaseSpec`; in it, for a facility of their own, `GraphQLApiReadSpec` and `RoundSourcePreviewReadSpec` (every thread's lines), `GraphQLRoundsReadSpec` (every thread's lines, ScalikeJDBC's listener) and `RoundFrameReadSpec` (ScalikeJDBC's listener), 8.5 s, which keep the cleanup before each build and the whole check | `write-check-scope` | up to 48.7 | a decision first (§6), then a spike: whether a write outside the fixture's rows is still caught |
| threads on the example's rows allowed by a listed reason; absence checks beside others. **Done 2026-12-25 in #621:** `SerialGroupSpec.OwnRowThreads` (each spec with what its threads do and why they wait on no other spec's rows; threads and another request only; a probe each way, a listed probe's cleanup still flagged) and the nine specs out: `RoundCountsVoteSpec` recounting its own round, `ImageProxyFileCheckSpec` and `CommonsFileCheckSpec` naming their files per example (the former's cleanup before each example dropped); `LogCapture.byValues` (every thread's lines given only by the example's own values they name, not a guard hit) for the seven specs' absence checks, their positive ones by `ids`, a password and token names made unique; `ApiSpec`'s refused-token example unchanged in the serial `ApiRefusedTokenLogSpec`; each absence check failed by a mutation logging its value in a line with no id; the group 143 → 128 specs (18.1 s of the file out, 0.3 s in); the 17 specs in one fork at 4 in flight 47–54 s → 20–29 s; their packages twice at 4 in flight, 1958 examples passing | `threads-allow`, `absent-lines` | 11.6 + 4.6 | the guard's new list and its self-tests (a probe each way), as `Beside` |
| the DDL examples apart. **Done 2026-12-26 in #631:** the examples that run DDL, move a row every spec reads, take the JVM's password-hasher turns or capture every thread's lines unchanged in small serial specs (`LegacyPasswordRetirementSpec`, `PasswordHasherBusySpec`, `PasswordWritePathsSpec`, `GraphQLRootContestsSpec`, `GraphQLTimeoutSpec`, `SessionUpgradeWindowSpec`, `ApiTokenUnknownScopeSpec`, `TxRunnerQuietLogSpec`); `PasswordStorageSpec`, `GraphQLApiSpec`, `SessionsSpec`, `ApiTokenScopeSpec` and `SqlLoggingTemplateSpec` out of the group, their denial and account lines read by `byValues` (a `ref=`, the token) and `ids`, each proved by mutation; `VoteGalleryIndexSpec` and `TxRunnerSpec` beside it (`SerialGroupSpec.Beside`); `RoleAssignmentSpec` (whole-table `state()` in 12 examples) and `NewAccountProductionSchemaSpec` stay; 14.9 s of the file → 10.2 s in the group, 4.8 s out, less than estimated: `PasswordHasherBusySpec`'s three waits for a turn (about 2 s each) stay | `ddl-split` | about 10 | the moved examples unchanged |
| can a test app start without resetting logback or taking the pool? **Spike 2026-12-27 in #654** (the subsection below): yes, on `SharedDbApp`: its apps run in an environment without Play's logging configurator (the tests' logback configured when the fork's runner starts, and
again after a spec of the serial group that changed it), their pool was already their own, and a setting that reaches past the app (`SharedDbApp.jvmWide`) is refused beside other specs; the guard's own-app facility split, an app on `SharedDbApp` listed spec by spec in `Beside`; `ThemeSwitchSpec` and `SharedMessagesSpec` out of the group, `SharedDbAppSpec` (serial) the evidence; ten specs have only the app (12.3 s of the file), the ten moved together 14–24 s → 6–11 s in one fork | `own-app-spike` | up to 35; 12.3 by this step | a measurement only, with a decision |

### The spike: test apps beside other specs (`own-app-spike`, 2026-12-27)

**What an app's start and stop change of the JVM's** (read in Play 3.0.12's `play`, `play-guice`, `play-logback`,
`play-jdbc` and `play-test` sources and in the app's start-up code):

- **logback, at every start:** `GuiceApplicationBuilder.applicationModule` calls `configureLoggerFactory`, which
  finds Play's `LoggerConfigurator` through play-logback's `logger-configurator.properties` on the environment's class
  loader; `LogbackLoggerConfigurator.configure` runs `LoggerContext.reset()` (every logger's level, appender and turbo
  filter) and loads `logback-test.xml` again. The stop leaves logback alone (only the dev and production loaders shut
  it down). `LogCapture` puts its filter back on a reset, but a line logged by a spec beside it between the reset and
  the filter's return is lost to its capture, and a level a spec beside it set would be gone.
- **the pool:** not taken. `SharedDbApp` (#428) disables `PlayDBApiAdapterModule`, so an app of its own registers no
  pool and its stop closes only its own Play pool (`DBApi`, HikariCP) and deregisters only its own proxy driver;
  `SharedTestDb.reregisterDefault()` after it is a no-op and ScalikeJDBC's column cache stays full. The pool is taken
  only by apps of Play's builder with production's modules (`ConnectionPoolConfigSpec`, `MigrationOrderSpec`,
  `UserPasswordSpec`, `AllowedHostsSpec`, the Docker and Gatling specs), all in the group for a swap of the pool too.
- **the rest of the start:** the same values as the shared app's, so nothing another spec sees: `SqlLogging.install`
  (the JVM's slow-statement threshold and ScalikeJDBC's two logging flags), `SharedDbSettings`
  (`scalikejdbc.global.*`), `AnonymousBots.seed`, `KOATUU.load`; Flyway's `migrate` with nothing pending (its named
  lock, for that moment), the migrations' `information_schema` reads, `MapperColumns.loadAtStart` (nothing to read);
  the scheduler inline, the round counts manual, the legacy passwords' timer off, the Commons check anonymous. Not so
  with a setting of the app's own: `jobs.mode` background (a scheduler whose poll claims every queued job),
  `roundCounts.mode` background (every round recounted), `wlxjury.legacyPasswords.retire` (every account),
  `wlxjury.sql.slowStatementMillis` and `scalikejdbc.global.*` (the JVM's), and `modules.RequestTimingFilter` in
  `play.filters.enabled` (it wraps ScalikeJDBC's JVM-wide statement listener and, at its stop, puts back the one it
  found, dropping a wrapper set meanwhile, `Statements.onThread`'s). Two of the 23 pass one: `RoundJurorsOwnAppSpec`
  and `RoundFilesDisqualifiedJobSpec` (`jobs.mode` background).
- **`running(app)` and `TestServer`:** `Play.start` makes the app Play's global one if there is none, and the server
  takes a port; not tried.

**What was built** (#654, a prototype): `SharedDbApp`'s apps (the shared ones, `testDbAppWith`, `testDbApp` with a
config, `OwnDbApp`, `ProductionFilters`' apps) run in an `Environment` whose class loader doesn't find
`logger-configurator.properties`, so Play takes the JVM's logger factory as it is; the tests' configuration of
logback (`TestLogging`) is applied when the fork's runner is made, before any spec, and again after each spec of the
serial group, by the JVM's gate (`GatedFramework.AfterSerial`; `SharedDbApp.builder` applies it too, for a run
outside sbt's runner): an app of Play's own builder in `Mode.Prod` (`MigrationOrderSpec`'s, before
the review) loaded production's `logback.xml`, its file appender included, and nothing put the tests' back for the
rest of the fork. `MigrationOrderSpec` now builds on `SharedDbApp.environment` in `Mode.Prod`. The apps' pools keep
one idle connection (`minimumIdle` 1).
`SharedDbApp.jvmWide` names the settings above and
`SharedDbApp.requireAppScoped` refuses an app with one while a spec outside the group holds the JVM's gate shared
(`PlayTestDb.build`, `ProductionFilters.build`). `SerialGroupSpec`'s own-app facility is split: Play's builder,
`running(app)`, a `TestServer` and an app's `stop` stay "builds or stops a Play app of its own" (after the review
also Play's loader, `Play.start` / `Play.stop`, specs2's `WithApplication`, `WithServer` and `WithBrowser`, and `stop`
on an app typed `DefaultApplication`, each with a probe); an app on
`SharedDbApp` gets a label of its own, still a facility of the group but for a spec `Beside` lists with it (probes
each way: `testDbApp` with a config and `testDbAppWith` allowed when listed, flagged when not; Play's builder and a
served app flagged when listed). `ThemeSwitchSpec` (one example's app, `play.http.session.secure`) and
`SharedMessagesSpec` (apps of their own that read their bindings, no row) left the group so.

**Evidence.** `SharedDbAppSpec` (serial: it counts the JVM's resets): four apps built and stopped
(`testDbAppWith`, `testDbApp` with a config, `OwnDbApp`, `ProductionFilters.withAppWith`) reset logback 0 times, and
the same builder in Play's own environment at least once (the control); the default pool is the same object, open,
and ScalikeJDBC's three listeners the same after two apps; an app with a JVM-wide setting is built when the spec
runs alone. `SharedMessagesSpec`: refused beside other specs through both builders; `jvmWide`'s keys and values.
Mutations, each run and reverted, each failing exactly its example and nothing else:

| Mutation | Fails |
|---|---|
| `SharedDbApp.builder` in Play's default environment | `SharedDbAppSpec` "leave logback as it is …" (4 resets, one per app) |
| `PlayTestDb.build` without `requireAppScoped` | `SharedMessagesSpec` "be refused by testDbApp …" |
| `ProductionFilters.build` without `requireAppScoped` | `SharedMessagesSpec` "be refused by ProductionFilters.withAppWith …" |
| `ThemeSwitchSpec` out of `Beside` | `SerialGroupSpec` "hold every spec that reaches a facility …", naming it and its `testDbApp` with a config |

**What it frees.** The scan's facilities for the specs with an app of their own (the guard's own view, dumped
once): ten have nothing else, 12.3 s of the file: `CriteriaOffSpec` 2.8, `ThemeSwitchSpec` 2.2, `SharedMessagesSpec`
2.0, `GalleryRegionsSpec` 1.7, `ThumbSwitchBackPagesSpec` 0.9, `StyleSpec` 0.8, `ImageProxyControllerSpec` 0.6,
`OAuthRouterSpec` 0.6, `DeletedFilePagesSpec` 0.4, `RoundEditPageOwnAppSpec` 0.3 (two not in the inventory's 23,
which a later refresh of the file added; `CriteriaOffSpec`'s and `GalleryRegionsSpec`'s reasons still name a cleanup
the scan no longer finds). The rest keep a reason of their own: a cleanup in an example or a fixture
(`ContestFilesPageSpec`, `GalleryOrderSpec`, `AverageRulePagesSpec`, `AccountReviewFixesSpec`, `FormColumnLengthSpec`,
`GraphQLTimeoutSpec`, `SharedWikimediaSpec`), a cleanup before each example (`RoundSourceCheckSpec`,
`ContestsFilterSpec`, `ImportSourceCheckSpec`, `PageCsrfTokenSpec`, `LoginCsrfSpec`, `SetupSpec`,
`RoundFilesDisqualifiedJobSpec`), every thread's lines (`SecurityHeadersSpec`, also a `TestServer`;
`SessionUpgradeWindowSpec`), another request (`RoundJurorsOwnAppSpec`) or the parser's permits
(`RoundListCsvOwnAppSpec`): those leave with their other reason (`clean-scope`, the every-thread captures), not by
this step. So of the inventory's 35.0 s, this step frees at most the 12.3 s, less what the specs then cost beside the
others.

**Numbers** (one fork, 4 specs in flight, master and the branch alternated three times each, on a host shared with
other builders; the window is from the first spec's JUnit end to the last's, testing §2.7a, and the `testOnly`
command's total adds the fork's, container's and first app's start):

| Specs run | Master | Branch |
|---|---|---|
| `controllers.site.*`, `db.scalikejdbc.platform.*` (33 specs, 288 examples; the branch moves two and adds `SharedDbAppSpec`'s 4 and 5 examples) | window 22–26 s, total 28–35 s | window 21–25 s, total 26–33 s |
| the ten specs with only the app, and `LoginSpacesSpec` (105 / 110 examples); all ten moved (a state measured, not committed) | window 14–24 s, total 27–49 s | window 6–11 s, total 30–42 s |
| five packages (`controllers.site`, `controllers.gallery`, `controllers.round.edit`, `controllers.account.signin`, `db.scalikejdbc.platform`: 124 specs, 1459 examples), the ten moved | total 108–137 s (window 83–125 s) | total 65–111 s (window 58–101 s) |

The two specs alone are within the noise: in a warm fork each takes 1–2 s. The ten take 14–24 s one at a time on
master (the window misses the first, `CriteriaOffSpec`, about 3 s) and 6–11 s beside one another, so about 8–13 s
of a fork's serial time, in line with their 12.3 s of the file. In the five packages the gain looks larger, but a
`testOnly` of several patterns runs its serial specs among the others, each waiting for the specs in flight to end,
where a full run runs each fork's serial specs first (`TestForks.serialFirst`): that row overstates it. Every
example passed in every run, the ten specs beside the five packages' other specs three times and beside one another three times, no
fork out of heap (384m).

**Recommendation.** Keep the mechanism (this PR): an app on `SharedDbApp` no longer resets logback, its pool was
never the default's, and the settings that would reach past it are refused beside other specs; the guard keeps the
app a facility of the group, listed spec by spec. Then a small follow-up (`own-app-beside`) lists the other eight specs
with only the app in `Beside`, each read for a whole-table assertion first (none failed beside others here): about 8 s
more of the file, 12.3 s with these two, about 9 s of a fork's time at 4 in flight. Not the label dropped altogether:
the other 13 specs of the inventory keep a reason of their own (above), so it would free nothing more, and the
listing keeps each spec's review. Play's builder, `running(app)` and `TestServer` stay in the group (not tried; the
one spec they keep, `SecurityHeadersSpec`, also captures every thread's lines). So the step frees about 12 s of the
inventory's 35 s; the rest goes with `clean-scope` and the every-thread captures. (The eight: §5's step 15, #657.)

### Decisions

- **`write-check-scope`:** scope `ReadOnlyFixtureSpec`'s write check to the fixture's own rows (its contests, rounds,
  accounts and files) so that its 13 specs run beside others, at the cost that a write by the spec to another
  contest's rows is no longer seen. Recommended: a spike first; the 13 specs are 48.7 s, the largest group, and
  `RoundMenuParitySpec` (16.8 s) is the longest serial spec but one. **Spike 2026-12-26 in #639** (a draft, the
  decision left to the maintainer): each spec names its fixture's roots (`fixtureRows`: its contests, root and other
  accounts of no contest), `testkit.FixtureRows` reads 37 of the 40 tables by their keys (three `Unscoped`: Flyway's
  history, the legacy password retirement, the session upgrade window); beside other specs the check reads those rows
  only, and a build again deletes them instead of emptying the tables; one spec at a time (CI) the check stays the
  whole server's and the build fails if it made a row its roots miss (it found the phase contests' files, in their
  category, and root accounts). `WriteCheckScopeSpec`'s table: the scoped check catches 8 writes to the fixture's rows
  (one in another contest) and a DDL, and misses 11 (another contest's rows; an account, a file, a category, a job, a
  criterion of no fixture key; an unscoped table; a transaction left open), all caught by the whole check on CI. 9 of
  the 13 specs leave the group (40.2 s of the file); `GraphQLApiReadSpec`, `GraphQLRoundsReadSpec`,
  `RoundFrameReadSpec` and `RoundSourcePreviewReadSpec` (8.5 s) stay for an every-thread capture or ScalikeJDBC's
  listener. The eight packages at 4 in flight twice (once shuffled), 1932 examples passing; one fork alternated,
  master 262–317 s, the branch 180–335 s on a shared host (noise over the effect), the nine specs 29.0–30.8 s alone,
  27.5–45.1 s beside others. 23 files. Recommended there: scope it this way (scoped beside others, whole on CI).
  **Decided 2026-12-26 by the maintainer:** the middle way of #639's spike.
- **`threads-allow`:** let a spec on the database start threads beside others when they touch only its example's
  rows, listed in `SerialGroupSpec` with a reason, the reviewers checking it. Recommended: yes, as `Beside` was.
  **Decided 2026-12-25 by the maintainer: yes.**
- **`absent-lines`:** an absence check of the example's own unique values over every thread's lines, not marked
  serial. Recommended: yes; it revisits #558's choice for those seven specs only.
  **Decided 2026-12-25 by the maintainer: yes.**
- **`own-app-spike`:** spend a spike on test apps beside other specs. Recommended: after `specs-ab`, if the serial
  group is then still most of a fork's time. **Spike 2026-12-27 in #654** (the decision the maintainer's; the
  subsection above): an app on `SharedDbApp` keeps logback and the pool, a JVM-wide setting is refused beside others;
  two specs out, the other eight with only the app (about 8 s of the file) a follow-up, `own-app-beside`.
  Recommended there: keep the mechanism and list the eight spec by spec. **The eight listed 2026-12-27 in #657**
  (`own-app-beside`, §5's step 15).

## 4. Older small follow-ups

| Item | Source | Size | Where it stands | Recommendation |
|---|---|---|---|---|
| `helper-route-check`: a helper object's requests unchecked. **Done 2026-12-27 in #653:** the helpers take the spec's `route` (`testkit.AppRequests`, an implicit of `AppDbSpecBase`); the wart `warts.NoHelpersRequest` refuses a request through Play's `Helpers` in the tests | testing §2.4a | S | done; an action applied to a request directly still passes by the check (testing §12, `direct-action-calls`) | `direct-action-calls` next, with the request's shape kept |
| `direct-action-calls`: an action applied to a request directly passes by the check. **Done 2026-12-27 in #656:** the 65 call sites in 7 specs go through `ScopedAppDbSpec`'s `runChecked` (`action(request).run()`) or `applyChecked` (`action(request)`), which run the check and keep the request's shape; the wart `warts.NoDirectActionCall` refuses a direct apply in a class on `ScopedAppDbSpec` | testing §2.4a | S | done | — |
| `WriteCheck.reset`'s residual | testing §2.1b | S if it shows | a baseline taken while InnoDB's statistics thread saves may refuse it; not seen on CI; the fix named there | leave recorded |
| the job wait's first poll. **Done 2026-12-25 in #614:** `job-wait.js` and `round-form-wait.js` poll first at `FIRST_POLL_MS` (the 250 ms floor), then at the answer's `pollMs`; a Jest test each; no browser spec found that waits on either script, the timings within the host's noise | #505's PR body; UI practices §2.4 | S | done in #614 | done |
| `sendChooseLink` logs before its commit | the explicit-sessions plan's `writers-no-default` row; oauth-login-port plan, F5 | S | still so: `AccountTokenService.create` with `logCreated` on inside `UserService.sendChooseLink`'s `tx.localTx`; nothing after the insert in that transaction, so only a failed commit logs a link that isn't there | leave recorded; fold into the next PR on `UserService`, with the rollback test the row asks for |
| `chosen` takes any `sourceAs`. **Done 2026-12-25 in #612:** only `AsPage` and `AsCategory` count; any other value for the name is `UnknownChoice`, refused with a 400 and `import.source.check.choice`, Commons not asked; one example in `ImportSourceCheckUnitSpec`, one wiring example in `ImportSourceCheckSpec` | the test-levels plan's `extract-rules` row (#475's review) | XS | done in #612 | done |
| an unknown `action` of the import form. **Done 2026-12-25 in #617:** `sourceOutcome` refuses an `action` that is neither `import.files` nor `update.monuments` first, as `UnknownAction` (a send without one too: the form binds it as empty): a 400 with `import.action.unknown`, the value not shown, Commons not asked, no job; one example in `ImportSourceCheckUnitSpec` (in place of the one that took it as typed), one wiring example in `ImportSourceCheckSpec` | #612's review | XS | done in #617 | done |
| the `saveResized` cascade. **Done 2026-12-23 in #587** (changed by the maintainer on 2026-12-23 from "leave recorded" to "do now"): the writes awaited by the download job and a failed one counted, `ImageIO.write`'s `false` a failure (`NoJpegWriter`), the claim atomic (`putIfAbsent`, each write removes only its own), a write dropped if the image was evicted after its source was read (an eviction count per directory, checked with the move under the directory's lock); 14 examples added to `LocalImageCacheServiceSpec` (88 → 102), each wiring proved by mutation | pr-review-triage, R185-1 items 2, 3 and 8; docs-consolidation's deleted design | M | done in #587; a 16-bit grey source at a cached width is drawn as RGB and cached; the standard-widths investigation would still remove the cascade | done (the maintainer, 2026-12-23: "do") |
| tmpfs for the test MariaDB | explicit-sessions plan §7, sbt-run-slots plan, open-followups | — | done: on tmpfs since #233 (testing §2.2); its data directory measured at 141–165 MB a fork after `cleanup-per-fork` (#551) | drop; if another tmpfs was meant (sbt's `target/`, the forks' temporary files), say which and it becomes a measurement |
| sbt 1.13.2 | roadmap's dependency table; the test-cost plan's §13 | S | the build has 1.13.1; §13 measured 1.13.2 with no change; due from 2026-12-21 | do (`sbt-patch`) before `specs-ab`, so the A/B runs on the build that stays |
| PR #489, scalawiki 0.7.0 from GitHub Packages | the CI and scalawiki packages plan, A5 | S to finish | open since 2026-12-18, CI green then, no review thread (CodeRabbit was rate-limited) and no decision; it merges into today's master without a conflict but is about 90 commits behind. What blocks it: the maintainer's decision, and the plan's U7: the development host's sbt has no GitHub Packages credentials, and its local Ivy repository holds only `0.7.0-SNAPSHOT`, so every local and agent build would fail to resolve `0.7.0` once merged | decide (`packages-pr`); if yes: U7 first, master merged into the branch, a fresh CI run, the agents' briefs told |
| trailing spaces in the log tables' checks | #565's PR body (`LogTablesSpec`) | — | `contest_change.kind` and `account_join_request`'s values compare without `BINARY`; the column's collation pads, so `'pending '` passes; the app writes them from constants | leave as is (recommended before) |
| `QueryPlanSpec` on PRs by paths **Done 2026-12-23 in #580:** a step in `ci.yml` (`git diff` against the merge commit's first parent); the path set also takes the SQL its scenarios run (the DAOs `app/db/scalikejdbc/`, `CommentJdbc`, `CriteriaRate`, `RoundService`, `app/services/distribution/`), beyond the recommended pool, guard, `MapperColumns`, `test/plans/` and migrations (plus `TestDb`, `TestDocker`, `TestDbAddress`, `MigrationScript`, `db.Migrations`), since the label had to be remembered for a query change and was not: 71 of the 200 merges before #577 match, 37 with the recommended set; `build.sbt` and the other services left out (testing §4.5) | #577's PR body | S | it runs on master pushes, the weekly and manual runs, `release/*` PRs and PRs labelled `query-plans` (testing §4.5) | do (`plan-paths`): a step in `ci.yml` lists the PR's changed files with `git diff` and sets `QUERY_PLANS` for §4.5's paths (the tests' pool and nesting guard, `MapperColumns`, `test/plans/`) and the migrations; no new action; about a minute on those PRs |
| a notice when master's CI fails **Done 2026-12-23 in #582:** `master-red.yml` and `scripts/master_red.py`; each run reconciles the issue with the CI run of master's head that finished last (push or weekly), so only the head's result opens or closes it and a dropped or late event changes nothing; `issues: write` on its one job (workflow §6.6) | #577's PR body (master red for #563–#576) | S | nothing tells anyone | do (`master-red`): a workflow on `workflow_run` of CI on `master` that opens one issue (or comments on the open one) on a failure and closes it on a success only for the commit that is master's head then (CI's runs of different commits overlap, since its concurrency group has the commit: an older run's success must not close a newer failure); `issues: write` for that workflow only |
| the reads of a whole table in specs beside others (`read-sweep`). **Done 2026-12-25 in #624:** every `findAll()` outside the serial group read by the example's rows in SQL (`findAllBy`, a `WHERE` of its account or name), 13 reads in 12 specs; the "latest N" reads of series batches and grants under a limit above the fork's rows; a probe of unusual rows (an image without a width, a round without a contest, a comment without a round, five newer batches, fifty newer grants) failed the old reads in 7 specs (20 examples) and none of the new; the guard's facility `WholeTable` (`SerialGroupSpec`): a spec whose code reaches a mapper's `findAll()` is in the group; the specs that commit unusual rows listed in testing §2.1a | #620's PR body (`SelectionSpec` beside a vote without a page id; the maintainer, 2026-12-25) | S | done in #624 | done |

## 5. The order across the four items

| Order | Step | Label | Depends on | Size | Gain |
|---:|---|---|---|---|---|
| 1 | the durations file refreshed | `durations-refresh` | — | S | balanced forks; the A/B's base |
| 2 | sbt 1.13.2 | `sbt-patch` | — | S | none measured; the A/B on the build that stays |
| 3 | the full-suite A/B | `specs-ab` | 1, 2 | M (about 2 h alone on the lock, CI runs) | decides the default |
| 4 | the default and the balance | `flight-default`, `balance-serial` | 3 | S–M | by the A/B |
| 5 | `RoundActionsParitySpec`. **Done 2026-12-26 in #630:** on `ScopedDbSpec`, its 21 examples at once; each example's phase contest, rounds, jobs and change log rows were its own already, its service keeps no state and its schedulers run only their own job or none, and "Give out the files"' high-water marks hold with their deletes scoped by the contest; no example moved, no lock spec, not split (examples of 0.8–3.2 s); one fork 55–58 s `-- sequential` → 25–31 s at once (a loaded host); at 4 in flight twice (once shuffled), 115 examples passing; three mutations, each failing its scoped read | `parity-package` | — | S | the longest unconverted spec's tail |
| 6 | `LocalImageCacheServiceSpec` split | `image-cache-split` | — | S–M | up to about 23 s out of the group |
| 7 | the handler specs split | `handler-split` | — | M | up to 17.9 s out of the group |
| 8 | scoped cleanups | `clean-scope` | — | S–M | up to 19.7 s out of the group |
| 9 | the distribution package. **Done 2026-12-25 in #622:** the 14 specs of `services.distribution` and `.source` on `ScopedDbSpec` (314 examples at once); their rows, reads and lock specs were the example's own already (#596, #605, #613), so what changed is the spec's shared state (`RoundReviewFlowSpec`'s counter of legacy round numbers, now `Unique.next()`; `RoundConflictsHandlerSpec`'s list of never-started schedulers stopped after each example, dropped), three job counts by `subject_id` alone given the subject type, and `RoundConflictsHandlerSpec`'s comparisons of 1,200 files by `sameAs` (a failed one ran the 384m heap out); one fork 92–113 s `-- sequential` → 37–50 s at once; at 4 in flight twice (once shuffled), 593 examples passing; three app mutations, each failing its scoped read | `distribution-package` | — | M | about 40 % of 49.9 s in one fork |
| 10 | the round edit, source and jurors packages. **source-package done 2026-12-26 in #636:** the nine `AppDbSpec` specs of `controllers.round.source` on `ScopedAppDbSpec` (159 examples at once); the call check refused none of their 54 `DB.localTx`, their requests were answered before the reads and their jobs run inline by id; two job reads by `subject_id` alone named the subject type, a change log read of every contest's scoped to the round's, a category title and three fixture job ids (12345, 12346, 23456) the example's own; no example moved, no lock spec, not split; one fork 113–129 s `-- sequential` → 69–87 s at once (sbt's time, the fork's start in it); at 4 in flight twice (once shuffled), 230 examples passing with the guards; one app mutation and three probes, each as expected **edit-package done 2026-12-26 in #637:** the 18 database specs of `controllers.round.edit` (`.steps`, `.form`, `.settings`; with `RoundCriteriaSpec`, out of the serial group since #618) at once, 17 on `ScopedAppDbSpec` and `RoundEditStateLoadDbSpec` on `ScopedDbSpec`; their rows, Commons keys and log lines were the example's own already, so what changed is the self-type of the request helpers they share with the lock specs (`AppDbSpecBase`), a count of a round's jobs by its subject type and a job poll answered before the example ends the job; no example moved, no lock spec, not split; one fork 132–168 s `-- sequential` → 72–96 s at once (sbt's time, a loaded host); at 4 in flight twice (once shuffled), 549 examples passing; four mutations, each failing its scoped read; **jurors-package done 2026-12-26 in #638:** the 12 specs of `controllers.round.jurors` outside the serial group on `ScopedAppDbSpec` (10) and `ScopedDbSpec` (2), 200 examples at once; their rows and reads were the example's own already (jobs by the example's contests or round, change log by contest and round, log lines by ids), the distribution's jobs inline and read by the example's contest or round, and a rebalance job left active is harmless since #567 (`rebalancesAdding` reads the given accounts' adds); `OwnVotesJurorChangesSpec`'s five walks, in two lazy values, still run one after another (only its root example runs beside them); no example moved, no lock spec, not split (examples up to 6 s, but for `OwnVotesJurorChangesSpec`'s two that compute its walks); one fork, wall time from a forked run's report end times, 77–88 s `-- sequential` → 39–63 s at once (a loaded host); at 4 in flight twice (once shuffled), 226 examples passing with the serial three and the two guards; three mutations (the jobs' count by contest, the change log's read by contest and round, the open rounds without a juror by their ids), each failing its scoped read | `edit-package`, `source-package`, `jurors-package` | — | M each | about 40 % of 47.4, 30.2 and 27.1 s |
| 11 | guard allowances | `threads-allow`, `absent-lines` | decisions | S | 16.2 s out of the group |
| 12 | the DDL examples apart | `ddl-split` | — | S | about 10 s out of the group |
| 13 | the write check scoped. **Done 2026-12-26 in #639:** 9 specs out of the group, 4 in it for every thread's lines or ScalikeJDBC's listener | `write-check-scope` | decision, a spike | M–L | up to 48.7 s out of the group |
| 14 | the small packages. **sweep-accounts done 2026-12-26 in #644:** the 67 database specs of `controllers.account`, `controllers.contest`, `controllers.site` and `controllers.round` outside the serial group on `ScopedAppDbSpec` (47) and `ScopedDbSpec` (20), 679 examples at once; their rows and reads were the example's own already, so what changed is what examples at once shared: `WikiConfirmSpec`'s and `RetireAccountSpec`'s wiki-name tag kept in a `var` (made in each example), `OAuthChooserSpec`'s fake Wikimedia whose profile each sign-in set (a provider of each sign-in's own), and `HealthFixtures.importJob`, where two examples deadlocked (run again as a deadlock's victim); a job update by `subject_id` alone names the subject type; `AccountJoinSpec`'s three examples with another request inside a join's step moved unchanged to `AccountJoinLockSpec` (serial group); not split (examples under 3 s at once); one fork, from the reports' end times, 48–77 s `-- sequential` → 25–32 s at once (a loaded host); at 4 in flight twice (once shuffled), 1,338 examples passing with the packages' serial specs and the two guards; four mutations, each failing its scoped read. **sweep-services done 2026-12-26 in #645:** the 63 database specs of `controllers.gallery`, `controllers.jobs`, `services` (but `distribution`'s converted ones), `db.scalikejdbc.platform`, `RoundImageReadParitySpec`, `api`, `graphql` and `views.site` outside the serial group on `ScopedAppDbSpec` (29) and `ScopedDbSpec` (34), 676 examples at once; most needed only the base, as their rows and reads were the example's own; what changed is the state a spec kept for its examples (`LargeImageSpec`'s five fields an `Example` each example makes, `ImageProxyFileCheckSpec`'s name tag a value per example, `ImageProxyWidthSpec`'s Wikimedia requests read by the example's names, `RoundCountsVoteSpec`'s counter `Unique.next()`), two specs' fixed monument ids blocks of their own (`Unique.monuments`), two request helpers' self-type `AppDbSpecBase`, and `HealthFixtures.importJob`'s insert and status change committed apart, each retried (two of `ContestHealthSpec`'s examples deadlocked on `job_active_dedupe_uidx`); no example moved, no lock spec, not split; one fork 52–109 s `-- sequential` → 40–62 s at once (five alternated pairs, a loaded host); at 4 in flight four times (once shuffled, once reversed), 691 examples passing with the two guards (712 with `VoteRatingGuardReadSpec` in the reversed run); four mutations, each failing its scoped read | `small-sweep` | 9, 10 | M | about 35 s of real time |
| 15 | test apps beside others. **own-app-beside done 2026-12-27 in #657:** the other eight specs whose one facility was an app of their own on `SharedDbApp` (`CriteriaOffSpec`, `GalleryRegionsSpec`, `ThumbSwitchBackPagesSpec`, `StyleSpec`, `ImageProxyControllerSpec`, `OAuthRouterSpec`, `DeletedFilePagesSpec`, `RoundEditPageOwnAppSpec`) out of the serial group, each in `SerialGroupSpec.Beside` with its reason; read for whole-table reads and fixed keys, only `ImageProxyControllerSpec`'s needed a change: its thumbnails named fixed files (`NoSuchFile.jpg`, `My Image.jpg`, `Missing.jpg`, `Report.pdf`, `Scan.tif`), which the proxy finds by title in the shared tables, now the example's own (`Unique.wikiName`); `CriteriaOffSpec`'s catalogue read checks the absence of names of its own; the cleanup `CriteriaOffSpec`'s and `GalleryRegionsSpec`'s serial reasons named went with #551 (the tables emptied once per fork; `OwnDbApp`'s start of an example since then only resets the caches); no example moved; the eight specs (74 examples) in one fork at 4 in flight, master and the branch alternated three times, window 8–13 s → 4–7 s, `testOnly` 29–31 s → 16–29 s; at 4 in flight twice (once shuffled) with their four packages (`controllers.gallery`, `controllers.site.assets`, `controllers.round.edit`, `controllers.account.signin`: 101 specs, 14 of the serial group, and the two guards), 1,289 examples passing; three mutations (`CriteriaOffSpec`'s entry dropped, a whole-table read in `StyleSpec`, a cleanup in `GalleryRegionsSpec`), each caught by the guard, naming the spec | `own-app-spike`, `own-app-beside` | 4 | S (a spike); S | up to 35 s, if it works; 12.3 s of the file with the spike's two |
| any | CI and small fixes | `plan-paths`, `master-red`, `chooser-values`, `first-poll`, `packages-pr` | decisions | XS–S | a red master seen; the rest small |

**Recommendation.** Steps 1 and 2 now, then the A/B (step 3): it needs nothing converted, and its answer decides
whether the default changes and how much the serial group then weighs. The serial steps (6–8, 11–13) go before the
remaining packages where builders must choose, because with specs in flight the serial group, which no N shortens,
becomes most of a fork's time; the packages (5, 9, 10, 14) run beside them, one area at a time. The CI items and
`chooser-values` and `first-poll` fit between, each a small PR of its own.

## 6. Decisions for the maintainer

**Decided 2026-12-23 (the maintainer): all as recommended.** `ab-timing`: the A/B now, after
`durations-refresh` (and `sbt-patch`, §5's order). `packages-pr`: #489 stays open until U7 (a GitHub Packages token for
local and agent builds) is done; merged after it.

**Decided 2026-12-24 (the maintainer):** `flight-default` and `balance-serial` as #599 recommends (§1's decisions):
4 specs in flight by default for local runs of 3 or more forks that aren't recycled, the serial group spread by its
own time; CI and the memory-limited (recycled) runs one spec at a time, as before.

**Changed 2026-12-23 (the maintainer):** §4's `saveResized` cascade from "leave recorded" to "do"; done in #587
(R185-1 items 2, 3 and 8).

Each with its recommendation; the sections above give the reasons.

- **`ab-matrix`** (§1): six cells by budget, three alternated runs each, one pool run per B cell. Recommended: yes.
- **`ab-rule`** (§1): a default changes on a gain of 5 % or more with no failure only in B, no pool timeout and memory
  within the budget. Recommended: yes.
- **`ab-ci`** (§1): a `workflow_dispatch` input for specs in flight in `ci.yml`, for CI's cells. Recommended: yes.
- **`ab-timing`** (§1): the A/B now, after `durations-refresh`. Recommended: now.
- **`package-order`** (§2): `parity-package`, `distribution-package`, `edit-package`, `source-package`,
  `jurors-package`, then `small-sweep`. Recommended: yes.
- **`small-sweep`** (§2): the small packages in a few PRs by area. Recommended: yes.
- **`write-check-scope`** (§3): a spike on scoping the read-only fixtures' write check. Recommended: a spike.
  **Decided 2026-12-26 by the maintainer:** the middle way of #639's spike.
- **`threads-allow`** (§3): a listed allowance for threads on the example's own rows. Recommended: yes.
  **Decided 2026-12-25 by the maintainer: yes.**
- **`absent-lines`** (§3): absence checks of the example's unique values beside other specs. Recommended: yes.
  **Decided 2026-12-25 by the maintainer: yes.**
- **`own-app-spike`** (§3): a spike on test apps beside others. Recommended: after `specs-ab`. **Spike 2026-12-27 in
  #654:** works on `SharedDbApp`; recommended there: keep it, the other eight specs with only the app in a follow-up
  (`own-app-beside`), **done 2026-12-27 in #657**.
- **`bases-end-state`** (§2): `DbSpec` and `AppDbSpec` without `sequential`, their scoped variants gone, now that only the serial group is on them: `SerialGroup` says `sequential`, then the rename, and the lock specs' call check decided. Recommended: yes, in a PR of its own when few spec PRs are open.
- **`packages-pr`** (§4): merge #489 or not. Recommended: decide; if yes, U7 before the merge.
- **`plan-paths`** and **`master-red`** (§4): the two CI changes from #577. Recommended: yes, each its own PR.
- **The small items** (§4): `chooser-values`, `first-poll` and `sbt-patch` do; `WriteCheck.reset`, `sendChooseLink`
  and the cascade left recorded; tmpfs dropped; the trailing spaces left as they are. Recommended: as listed.
