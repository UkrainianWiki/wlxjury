# Tests at the right level: what the suite tests through the app that it needn't

Status: analysis done (2026-12-15, read-only, no tests run); decided 2026-12-16 (§5): §4's order,
`shared-fake-commons` first after the parallel forks (#408), the parity oracles retired, `extract-rules`
its own PR under this plan.
Related: [test build cost](2026-11-30-test-framework-evaluation.md) (§5.6's `swappable-commons-source`,
the parallel forks), [testing practices](../testing/practices.md).

**Goal.** Test each piece of behaviour once, at the lowest level that shows it: a pure spec for a page
model's or a component's logic, a view spec for a template rendered from values, a DAO spec with
minimal data for a query; the app-level spec keeps authorization, CSRF, routing and wiring, and one
smoke render. The suite gets faster, failures point at the piece that broke, and fixtures shrink.

**How it was found.** Three read-only passes over `test/` (round controller specs; the other
controller specs; views, services, GraphQL, API and the rest), each example classified under the
labels below. Times are the per-suite times of a full run on master (JUnit XML, one JVM, 959 s of
suites); "share" is the reader's estimate of the part of a spec's time that would move or go, not a
measurement. Authorization and negative-permission examples, CSRF, `security.*` and the browser
tests were out of scope (they belong where they are).

Already under way, not repeated here: the pager's template spec (`GalleryOrderSpec`), the authors
page model spec (`AuthorsSpec`), exact-source-text specs (#403), historical migration specs, shared
test helpers and fixtures, the packages of `test/controllers` and `test/db`.

## 1. Labels

- `page-logic-via-app`: a page model's or service's pure logic (sorting, counting, shares, formats,
  URLs, filter parsing, rules) exercised through a Play app and the database.
- `component-render-repeated`: a reusable component's rendering asserted in many page specs instead of
  once in a view spec of the component.
- `sql-via-page`: a query's correctness checked through a rendered page instead of a DAO spec.
- `app-per-example`: a fresh Play app built for each example, to bind a fake `CommonsSource` or set
  one config key.
- `fixed-waits`: `Thread.sleep` or a loop for a fixed time standing in for a lock wait or a job's
  progress (testing §3.1 names `LockWaits`).
- `db-only-in-app`: database-only examples inside an app they never use (`testDbApp { _ => … }`).
- `repeat-of-pure`: an app-level example repeating what a pure spec already covers.
- `big-fixture`: a fixture or `setUp` over about 25 lines, or one large fixture run for examples that
  each need little of it.

Counts (a spec may carry several): `page-logic-via-app` about 38 specs, `component-render-repeated`
about 18, `sql-via-page` 9, `big-fixture` 13, and about 44 other findings, most of them
`app-per-example`, `fixed-waits` and `db-only-in-app`.

## 2. A rule broken: live Wikimedia in the default suite

Found on the way; fixed as a bug, not part of this plan's decisions:
`services.imports.MwMonumentListSourceSpec` lists and parses uk.wikipedia pages without the
`-Dintegration=true` gate, and two `ImportFilesPageSpec` examples and one `ContestTemplateSpec`
example import through the shared app's real Commons client. CLAUDE.md allows live Wikimedia only
behind the gate. Fixed by #406: those three, and four more a sweep under `strace` found, are gated or
faked (`services.NoLiveWikimedia`, `OfflineWikiAccounts`); the PR proposes a JVM-wide guard, not yet
decided.

## 3. Workstreams, by expected saving

| Label | What | Where (main specs) | Saving (estimate) | Effort |
|---|---|---|---|---|
| `shared-fake-commons` | One fake `CommonsSource` bound in the shared app, its answers set per example, instead of a fresh app per example; one app per spec where a config key differs. **Part 1 done in #443 (2026-12-17):** the shared app's swappable Commons, monument lists and category files (`testkit.SharedWikimedia`, `testDbAppFaking`), reset before every example with the two caches of their answers (testing practices §2.6); `RoundSourceCheckSpec`, `ImportSourceCheckSpec` and `CommonsCategorySourceSpec` converted, 52 apps fewer, the three specs 14–23 s before and 9–10 s after in one JVM. **Part 2 done 2026-12-17 in #451:** the other per-test apps that only injected a fake use `testDbAppFaking` (a fake with state of its own, `FlakyCommons`, passed as it is); `RoundReviewJurorsReapplyPageSpec`'s apps set only the tests' default `jobs.mode`; `CriteriaOffSpec` and `GalleryRegionsSpec` share one app per config per spec (`db.scalikejdbc.OwnDbApp`). 20 specs, 353 examples, 167 app builds before and 4 after; in one JVM 102–130 s before (median 106) and 59–104 s after (median 74), about 0.2 s an app. Left: four examples through `ProductionFilters.withAppWith` with a fake Commons (that shared app has no swappable sources), apps that bind a stub service, and about a dozen specs with one config-key example each | 9 round specs (about 149 app starts: `RoundListCsvSpec`, `RoundSourceCheckSpec`, `RoundSourcePreviewSpec`, `RoundSourceApplySpec`, `RoundUploadDatesSpec`, …), `CriteriaOffSpec`, `ImportSourceCheckSpec`, `CommonsCategorySourceSpec`, `GalleryRegionsSpec` and 8 with one such example | 70–85 s of suite time | M |
| `no-fixed-waits` | Latches, `LockWaits`, "run voters until the job is done", an injected clock for leases | `RoundRebalanceJobSpec`, `RoundReassignJobSpec` (fixed 3 s voter loops), `JobSchedulerSpec` (≈ 3.2 s), `RoundCountsVoteSpec` (waits out a 3 s vote gate twice), `RetireAccountSpec` (4 × 500 ms), `CommentsFilterSpec` (1.1 s), `ProvidersSpec`' 2 s endpoint, `LocalImageCacheServiceSpec` (4 × 200 ms) | 25–30 s | S–M |
| `provider-server-once` | One fake OAuth provider server per spec, not per example; the ID-token checks as a pure spec once `GoogleProvider`'s validation is a value | `services.oauth.ProvidersSpec` (28 s, 11 of 12 examples start a server) | ≈ 20 s | M |
| `round-header-view` | A view spec of the round header (`RoundHeader` + `views.html.round.menu`) from values; page specs keep one wiring check each. **Done 2026-12-17 in #452:** `views.RoundHeaderViewSpec` renders the header for every phase, viewer, page and the facts its buttons read (1,302 cases, about 1 s, no app), its expectations from `flow.RoundMenuRule` and `flow.RoundActions`; `RoundActionsPagesSpec`'s pages compare their `#round-header` with the render of `RoundHeader.load` (an admin and an organizer in every phase, root, a series admin and an admin who judges once per page); `RoundHeaderSpec` 20 → 12 examples, `RoundRulesPageSpec` 46 → 45. In one JVM `RoundActionsPagesSpec` 25.7–42.9 s before, 19.1–28.4 s after (its header examples 21.2 → 14.1 s), `RoundHeaderSpec` 2.4–3.6 → 1.3–1.6 s plus the view spec's 1.0–1.5 s: about 7–9 s; the rest is `phase-pages-once`'s | `RoundActionsPagesSpec` (14 phases × 4–5 accounts in 5 examples), `RoundHeaderSpec`, `RoundMenuParitySpec`, `RoundRulesPageSpec`, `RoundSetupStepsSpec`, `RoundLabelPagesSpec`, `RoundHeadingsSpec` (252 page loads), `RoundInfoPageSpec` | 20–30 s | M |
| `page-model-specs` | Pure specs of models that have none, and the page specs trimmed | `RoundRulesPage.availability`/`reason` (`RoundRulesPageSpec`, 70+ page loads), `RoundFormErrors`, `views.RoundChangeText`, `ContestsFilter` (393 lines, no spec), `UsersFilter`, `RoundHeader.url`/`RoundFrame.tabUrl` (the Rounds filter carried on links, 12 specs), `FormFileParser.large`/`overCap`, `ImageCursor`, `RecentActivity`, `RoundList`'s URLs in the comments specs | 15–25 s, and clearer failures | M each |
| `extract-rules` | Logic in a controller or service that needs extracting before it can be tested as a value | `ImageController.checkedSource` (page/category/both/neither, `ImportSourceCheckSpec`), the list-intake rules (found, duplicate, renamed; `RoundSourceCheckSpec`), the rating-change rules written twice in `RoundService` and tested only through POSTs in 9 specs | 10–15 s; removes a duplicated rule | M–L (app code) |
| `navbar-menus-view` | A view spec of the navbar's Votes, Comments and Pages menus; the `NavMenus` page checks trimmed | 8 specs | small; clarity | L |
| `db-only-out-of-app` | Database-only examples moved to `DbSpec`s. *Done 2026-12-17 in #441: 86 examples of 22 specs (also unused `implicit app` blocks), no measurable time saved* | 29 examples in 5 specs | small | S |
| `trim-repeats` | Drop app-level repeats of pure specs | `CategoryClauseSpec` (18 truth-table cases through round creation; `CategoryRuleSpec` covers them), `GraphQLApiSpec` (limits, page size), region naming in 4 specs (`RegionSchemeSpec`), `RoundCountsVoteSpec`'s counts (`RoundCountsSpec`) | 5–10 s | S |
| `round-hold-once` | One spec of the round hold over the pausing job kinds (Start or Stop while a job holds the round, takeover, Abandon versus Retry) with a minimal handler, one integration example per handler | `RoundMembershipHandlerSpec`, `RoundQuorumJobSpec`, `RoundRebalanceJobSpec`, `RoundReassignJobSpec`, partly `RoundConflictsHandlerSpec` | 10–20 s | M |
| `phase-pages-once` | The 14-phase round fixture and its page loads built once and shared by the specs that read them; next, on `fixture-once-per-spec`'s read-only fixture (one mechanism) | `RoundActionsPagesSpec`, `RoundMenuParitySpec`, `RoundHeadingsSpec`, `RoundLabelPagesSpec`, `RoundRulesPageSpec`, `RoundJurorsPageSpec` | overlaps `round-header-view` | M |
| `shared-fixtures` | Named fixtures in `testkit` for the scenarios specs rebuild inline (found 2026-12-16 by a second read-only pass): an authorization cast (contests 10 and 20; juror, organizer, admin, inactive, the other contest's admin and juror, root; the `other-*` request helper), a contest with its admin (`adminContest`), the viewers of a phase contest; and the existing `LogCapture`, `TestData.createFiles`/`addToContestCategory` adopted where specs copy them. Deliberate differences (four kinds of "inactive", which contest is "the other", verified or not) are parameters, never hidden; a scenario that is the example's point stays inline | the cast: 24 specs (14 copy the request helper); `adminContest`: about 150 examples in 20 account specs (`AccountJoinSpec` 23, `RoleAssignmentSpec` 21, `AccountSearchSpec` 19); the viewers: 4 round specs and parts of 2; log capture 24 specs; files in a category 57 specs | clarity: about 950 lines of setup; little time | M (one PR per fixture) |
| `fixture-once-per-spec` | A spec whose examples only read builds its fixture once (one cleanup before it, none per example), with a write check before and after each example so any write fails it: the tables' checksums and definitions against the baseline after the build, read when MariaDB's counters (handler, commit, DDL) moved; a spec that mixes reads and writes splits in two (testing practices §2.1b). Page GETs write nothing to the database (the contest switch and `last_seen` are the cookie); Bearer requests and OAuth sign-in touch their rows | about 40 specs, about 335 truncations: `CommentsReportSpec`, `RoundsFilterSpec`, `CommentsFilterSpec`, `NavbarMenusSpec`, `RoundFrameSpec`, `OwnVotesSpec`, `RoundInfoPageSpec`, … | about 9 s of truncation plus the skipped per-example builds (57–186 ms an example in these specs); sized below. *Top ten done in #453; the rest recorded below, not planned for speed alone (the maintainer, 2026-12-17)* | M |

**`fixture-once-per-spec`, sized (2026-12-17).** A one-fork full run with a scratch hook (not
committed) timed each `testDbApp` call: the cleanup, the time to its first request (the fixture),
the rest, and MariaDB's global write counters at each point. The cleanup is about 5 ms a call since
#424; a fixture 20–230 ms. An example qualifies when it writes nothing after its first request and
builds the spec's common fixture (the most frequent rows-written count); the saving is that group's
cleanups and builds less one. All specs: about 11.6 s of the 712 s run (33 specs above 0.1 s). The
largest, without the nine specs of `round-header-view`/`phase-pages-once` (`RoundActionsPagesSpec`
0.67 s, `RoundMenuParitySpec` 0.32, `RoundRulesPageSpec` 0.27, `RoundInfoPageSpec` 0.19,
`RoundJurorsPageSpec` 0.17, and smaller):

| Spec | Saving (s) | Examples | Read-only | On the common fixture |
|---|---:|---:|---:|---:|
| `RoundSourcePreviewSpec` | 0.92 | 45 | 20 | 13 |
| `RoundFrameSpec` | 0.88 | 13 | 11 | 10 |
| `RoundQuorumAuthorizationSpec` | 0.59 | 20 | 12 | 7 |
| `VoteRatingGuardSpec` | 0.47 | 35 | 21 | 9 |
| `GraphQLApiSpec` | 0.44 | 36 | 24 | 21 |
| `RoundsFilterSpec` | 0.40 | 25 | 20 | 20 |
| `NavbarMenusSpec` | 0.36 | 20 | 17 | 16 |
| `CutPickerFormSpec` | 0.34 | 32 | 11 | 6 |
| `GraphQLRoundsSpec` | 0.27 | 28 | 19 | 11 |
| `AuthorsSpec` | 0.23 | 13 | 12 | 11 |

The counts are the hook's `testDbApp` calls (an example on an app of its own has none). The ten,
done in #453 (146 of their 280 examples moved to ten `…ReadSpec`s): about 4.9 s estimated; measured,
2.8 s (8 %) in one fork (36.3 s to 33.5 s, medians of 4 alternating runs alone on the lock), less
than estimated by the write check and the ten more spec classes. The write check, as reviewed
(table checksums gated by the counters), costs about 1 ms a check, two an example, and 12–25 ms a
build: about 0.4 s over the ten.

**Planned, not covered (the maintainer, 2026-12-17: not converted for speed alone).** The other
specs of the sizing, with their estimated saving in seconds (one fork, before #452):

- *The phase specs, now `phase-pages-once`'s* (built on #453's base; sized before #452 changed
  `RoundActionsPagesSpec` and `RoundHeaderSpec`): `RoundActionsPagesSpec` 0.67, `RoundMenuParitySpec`
  0.32, `RoundRulesPageSpec` 0.27, `RoundInfoPageSpec` 0.19, `RoundJurorsPageSpec` 0.17,
  `RoundHeaderSpec` 0.05, `RoundSetupStepsSpec` 0.03; `RoundLabelPagesSpec` and `RoundHeadingsSpec`
  0 (one example on the fixture each).
- *Small savings, 0.1–0.23 each* (about 4.1 s together): `RoundFormRefusalSpec` 0.23,
  `RoundListCsvSpec` 0.19, `RoundTrackSpec` 0.19, `CriteriaResultsPageSpec` 0.18,
  `RoundStatCountsSpec` 0.18, `RoundImagesReviewSpec` 0.17, `RoundJurorsAuthorizationSpec` 0.17,
  `RoundFilesPageSpec` 0.17, `MonumentControllerSpec` 0.15, `RoundFilesDisqualifiedSpec` 0.15,
  `RoundFilesLinesSpec` 0.15, `RoundEditPageSpec` 0.15, `JurorCommentsReportSpec` 0.14,
  `ContestFilesPageSpec` 0.14, `CommentsReportSpec` 0.13, `OwnVotesSpec` 0.12, `CommentsFilterSpec`
  0.11, `RoundAuthorFilterSpec` 0.10.
- *Smaller still, 0.05–0.1 each* (about 1.9 s together): `UsersFilterSpec`, `ContestsFilterSpec`,
  `VoteTimeOrderSpec`, `RoundReviewJurorsReapplyPageSpec`, `ViewMenuSpec`, `RoundLinksSpec`,
  `HelpLinksPageSpec`, `CommentsByPersonSpec`, `StyleSpec`, `CoiAuthorizationSpec`,
  `RoundSetupWizardSpec`, `RegionMenuSpec`, `RoundExcludeRoundsFormSpec`, `JurorConflictVotesSpec`,
  `ContestFilesMonumentSpec`, `GalleryOrderSpec`, `RoundSourceApplySpec`,
  `AdminPagesCurrentContestSpec`, `RoundOriginSpec`, `JurorContestsSpec`; 35 more below 0.05 s
  (about 0.85 s together).
- *No saving by this mechanism:* `RoundsRowSpec` (its two read-only examples build different
  fixtures) and `RoundPhasesBatchSpec` (two examples, two fixtures).

Smaller findings, done alongside the specs they touch: HTML read by regex where Jsoup is used
elsewhere (`LayoutSpec`, `GalleryRegionsSpec`), view specs selecting by CSS class, an app started
only to read message texts (5 specs; `views.RoundLabelSpec` loads them without one), a forced fresh
app from `Map("jobs.mode" -> "inline")` though the test config already sets it
(`RoundReviewJurorsReapplyPageSpec`, 16 examples), and large `setUp`s in the GraphQL and API specs whose
examples are mostly authorization cases needing one round and one account.

Not at the wrong level: `ListPositionSpec` (20 s) and `GroupedListParitySpec` (15.5 s) are parity specs
(testing §4.3) whose cost is their many filter × order × region combinations, with the old rank
queries kept as a permanent oracle (retired by decision, §5 `parity-oracles`: workstream
`retire-parity-oracles`); `RoundMembershipHandlerSpec` and the other heavy job-handler specs
test handlers, locking and SQL on the database.

**Together** the estimates come to roughly 3–4 minutes of the 16 minutes of suite time in one JVM,
before the parallel forks divide what remains; the largest single lever is `shared-fake-commons`,
which is §5.6's `swappable-commons-source`.

## 4. Suggested order

1. `no-fixed-waits` and `db-only-out-of-app`: small, independent, no design.
2. `shared-fake-commons`, right after the parallel forks merge, so that §5.6's re-measurement and this
   step are one piece of work.
3. `round-header-view` with `phase-pages-once`, then `page-model-specs` spec by spec, each PR one page
   or component, with the old example → new place table the pager and authors PRs use.
4. `provider-server-once`, `trim-repeats`, `round-hold-once`, `retire-parity-oracles` (the old rank
   queries out of `ListPositionSpec` and `GroupedListParitySpec`, a small spec of fixed expectations
   instead, as with the historical migration specs).
5. `extract-rules` and `navbar-menus-view` last: they change app code or need a design.

Added 2026-12-16 (the maintainer): `shared-fixtures` after the controllers' second-level packages
merge, one PR per fixture (the authorization cast, `adminContest`, the phase contest's viewers, then
the adoption of `LogCapture` and the file builders); `fixture-once-per-spec` after the time profile
(test-cost plan §12) has measured what truncation and fixture building cost, its top ten specs
first.

Each PR keeps every behaviour checked somewhere and reports the specs' example counts and times
before and after.

## 5. Questions for the maintainer

- **order**: take §4's order, or another? **Decided (the maintainer, 2026-12-16): §4's order.**
- **shared-fake-commons-timing**: do `shared-fake-commons` right after the parallel forks (it is
  §5.6's `swappable-commons-source`, decided for "after Q10's parallel forks, measured again then"), or
  now, before them? Recommended: right after, as decided. **Decided (2026-12-16): right after;** #408
  merged, so it is next with step 1. *Measured since (the test-cost plan §12, "For
  `swappable-commons-source`"):* the 235 per-test apps take 44–49 s in all, about 0.2 s each since #399,
  not this table's 70–85 s; at 3 forks moving them all saves at most about 20 s of a 400 s run, and
  §12 reads that as not worth it for speed. Put back to the maintainer before it is built.
- **parity-oracles**: keep `ListPositionSpec`'s and `GroupedListParitySpec`'s old queries as permanent
  oracles (35 s), or retire them now that the rewritten reads have run in production, keeping a
  small fixed-expectation spec instead? Recommended: retire, as with the historical migration specs.
  **Decided (2026-12-16): retire** (`retire-parity-oracles`, §4 step 4).
- **extract-rules-scope**: extracting the rating-change rules from `RoundService` (written twice) is an
  app change with its own review; do it under this plan, or as its own refactoring plan? Recommended:
  its own PR under this plan, reviewed with db and security checklists since it guards round edits.
  **Decided (2026-12-16): its own PR under this plan,** reviewed with the db and security checklists.
