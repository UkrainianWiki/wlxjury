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
| `provider-server-once` | One fake OAuth provider server per spec, not per example; the ID-token checks as a pure spec once `GoogleProvider`'s validation is a value. **Done 2026-12-18 in #464:** `ProvidersSpec` starts its server once (a free port; the requests it got and the slow endpoint's latch reset before each example), Google's ID-token check is a value (`services.oauth.GoogleIdTokens`, moved out of `GoogleProvider` unchanged) and `GoogleIdTokensSpec` (9 examples, no server) checks each refusal; `ProvidersSpec` keeps through the exchange a refused nonce, another key and an unknown key id against the fetched keys, and two clients on one provider; 12 → 11 + 9 examples; in one fork 27.0–35.8 s before, 5.5–10.2 s after for both specs (measured at 9 + 9). The 2 s endpoint of `no-fixed-waits` had gone in #430 (a latch) | `services.oauth.ProvidersSpec` (28 s, 11 of 12 examples start a server) | ≈ 20 s | M |
| `round-header-view` | A view spec of the round header (`RoundHeader` + `views.html.round.menu`) from values; page specs keep one wiring check each. **Done 2026-12-17 in #452:** `views.RoundHeaderViewSpec` renders the header for every phase, viewer, page and the facts its buttons read (1,302 cases, about 1 s, no app), its expectations from `flow.RoundMenuRule` and `flow.RoundActions`; `RoundActionsPagesSpec`'s pages compare their `#round-header` with the render of `RoundHeader.load` (an admin and an organizer in every phase, root, a series admin and an admin who judges once per page); `RoundHeaderSpec` 20 → 12 examples, `RoundRulesPageSpec` 46 → 45. In one JVM `RoundActionsPagesSpec` 25.7–42.9 s before, 19.1–28.4 s after (its header examples 21.2 → 14.1 s), `RoundHeaderSpec` 2.4–3.6 → 1.3–1.6 s plus the view spec's 1.0–1.5 s: about 7–9 s; the rest is `phase-pages-once`'s | `RoundActionsPagesSpec` (14 phases × 4–5 accounts in 5 examples), `RoundHeaderSpec`, `RoundMenuParitySpec`, `RoundRulesPageSpec`, `RoundSetupStepsSpec`, `RoundLabelPagesSpec`, `RoundHeadingsSpec` (252 page loads), `RoundInfoPageSpec` | 20–30 s | M |
| `page-model-specs` | Pure specs of models that have none, and the page specs trimmed. **`RoundRulesPage` done 2026-12-18 in #456:** `RoundRulesPageModelSpec` (pure, 20 examples, 0.4 s), the phase examples read once in `RoundRulesPageReadSpec`, `RoundRulesPageSpec` 45 → 39; one fork 16.9–18.2 s → 15.2–28.3 s (median 17.4 → 15.7). **`ContestsFilter` done 2026-12-18 in #455:** `ContestsFilterUnitSpec` (27 examples, no app), `ContestsFilterSpec` 21 → 12; in one fork 1.68–1.90 s → 1.32–1.64 s together. **`UsersFilter` done 2026-12-18 in #457:** `UsersFilterUnitSpec` (17 examples, no app), `UsersFilterSpec` 12 → 9 with one assertion per template read of the filter and the page's language (32 of 33 mutations caught); in one fork 2.90–3.87 s → 2.64–2.91 s together, measured at 8 examples. **The Rounds filter on links done 2026-12-18 in #458:** `RoundTabLinksUnitSpec` (9 examples, no app) checks `RoundHeader.url`/`RoundFrame.tabUrl`, the header's tabs, the Rounds row's menu and the bar for every tab, viewer, phase and 243 filter shapes, the page specs keep one mutation-checked wiring check per template call site (File rules' own tabs added), 2 duplicate examples and 2 page loads go, about 2–3 s of 48–70 s saved in one fork. **`RoundFormErrors` done 2026-12-18 in #462:** `RoundFormErrorsUnitSpec` (pure, 23 examples), `RoundFormRefusalSpec` 46 → 44 with its two placement examples folded into the logging one, and four call sites no spec checked now caught (each by a mutation); no measurable saving in one fork (6.98–9.57 s → 7.71–10.49 s together), the gain clearer failures. **`RoundChangeText` done 2026-12-18 in #460:** `views.round.RoundChangeTextSpec` (25 examples, no app; the templates' escaping rendered with Twirl), `RoundChangesSpec` 17 → 11 with one wiring example of the accounts an entry names, the page's language and the names in the head and the actor column escaped (25 of 25 mutations caught), one `RoundConflictsHandlerSpec` example moved; in one fork 1.94–2.20 s → 1.76–1.93 s together. **`ImageCursor` and `RoundList`'s URLs done 2026-12-18 in #469:** `ImageCursorUnitSpec` (9 examples, no app) and `round.files.list.RoundListUrlsUnitSpec` (7 examples, no app, beside `RoundListSpec`: every URL builder's page by reverse route, and the list read back from it over 1,000 shapes) take the rules, the three comments DB specs' URL checks moved there (`CommentsFilterDbSpec` 10 → 9), `GraphQLRoundsSpec` keeps one refusal per field and adds a same-columns order case (`LATEST_VOTE` cursor to `OLDEST_VOTE`) that a mutation of the order check showed missing; no page example was a pure re-check (21 of 21 mutations caught); no measurable saving in one fork (17.6–20.3 s → 14.6–24.3 s together, the GraphQL spec's noise). **`FormFileParser` and `RecentActivity` done 2026-12-18 in #468:** `round.source.FormFileParserUnitSpec` (12 examples, no app) states the upload limits and checks `large`/`declared`/`overCap`/`posted` at, below and above each cap, `RoundListCsvSpec`'s permit example keeps only its lying-body 413 and its two large-body 413s now check the permit is given back (untested on master), `RecentActivityUnitSpec` (15 examples) checks `facts`, `outcome` and the contests' order (now `RecentActivity.ordered`), and `DiagnosticsApiSpec` now catches four call-site mutations it missed (the order, `facts`, the slow-job setting both ways); no measurable saving in one fork (11.2–16.0 s → 13.8–17.2 s together) | `RoundRulesPage.availability`/`reason` (`RoundRulesPageSpec`, 70+ page loads), `RoundFormErrors`, `views.RoundChangeText`, `ContestsFilter` (393 lines, no spec), `UsersFilter`, `RoundHeader.url`/`RoundFrame.tabUrl` (the Rounds filter carried on links, 12 specs), `FormFileParser.large`/`overCap`, `ImageCursor`, `RecentActivity`, `RoundList`'s URLs in the comments specs | 15–25 s, and clearer failures | M each |
| `extract-rules` | Logic in a controller or service that needs extracting before it can be tested as a value. **The source checks done 2026-12-18 in #475:** moved unchanged into values: the files page's check of a source name (`ImageController.sourceOutcome`, out of `checkedSource`; Commons a `probe` the controller passes, which logs a failure), each list line's outcome on lookup (`ResolveChunk.outcomes`, out of `applyResolved`) and on saving (`RoundSourceSnapshot.savedOutcomes`, written twice before, in `parse` and `resetLookup`); `ImportSourceCheckUnitSpec` (17 examples) and `ListLineOutcomesUnitSpec` (15), no app. `ImportSourceCheckSpec` 14 → 13, one wiring example per outcome, argument and log line (10 of 10 call-site mutations caught); `RoundSourceCheckSpec` 28 → 27, its outcome example now looked up two titles a request, so that a fill that ignores the lines earlier chunks named fails it (no spec caught that before), and with a file Commons gives that no line names, never stored; `SourcePreviewListSpec` 7 → 8, a Retry's reset of the lines (uncaught before). 26 of 26 mutations caught. No measurable saving in one fork (the two request specs 20.1–25.8 s before, 19.0–24.9 s after with the two unit specs, four alternating runs): since #443 their examples share one app, and the rule examples took about 0.1 s each. Left: the rating-change rules of `RoundService`; and a follow-up found in review: `chosen` should accept only `AsPage`/`AsCategory` (a forged `sourceAs` of another value now skips counting the page's files, then shows the choice) **`rating-change-rules` done 2026-12-18 in #477:** the two copies in `RoundService` (the jurors form's Distribute, `distributeReviewed`; the Rating section, `saveRating`) read one value, `services.RatingEdit`, which takes the save and decides what it writes (vote type, criteria, worst mark) and which refusals apply; the reads stay at the call sites in their order, behaviour unchanged. The copies differ in three places, kept and named in the value for the maintainer: criteria posted for a round whose vote type stays unrated (Distribute ignores them, the section refuses them), a change of the criteria alone (Distribute refuses it by the rating's rule, the section only by the criteria's lock) and a stored worst mark the round can't have (Distribute keeps it unless posted on, and drops it when criteria come; the section refuses it). `services.round.RatingEditSpec` (11 examples, no app) states every case; 5 examples of 3 POST specs that repeated cases go, and Distribute's "say why the rating is locked" now also posts a criteria-only change, which a mutation (the rule not applied to it) showed untested, and its yes/no example posts the stored criteria in their selects, so that writing the posted criteria instead of the plan's fails it (found in review); 29 mutations of the call sites and the value, all caught. In one fork, alternating, the three POST specs and the new one 19.3–19.4 s before and 16.3–19.1 s after (62 examples → 57 + 11), most of it the first spec's app start; no measurable saving, the gain one rule and its differences stated. **The differences decided 2026-12-18** (§5, `rating-section-differences`; `fix/rating-section-rules`, #480): one rule for the criteria and the worst mark on both saves and the round form, the one difference left (criteria posted for a round staying unrated) named in the value; `RatingEditSpec` still 11 examples, its two-sided cases now shared and one added (a legacy criteria round's mark when its criteria are dropped, which a mutation showed untested); 7 request examples added (the Rating section 2, the round form 4, one of them a lock spec of a save committed while the form's save waits for the round's lock, Distribute 1) and one `RoundEditStateSpec` example (the criteria's reason for each of the rule's), the three specs' durations scaled by their examples; 23 mutations of the value and the call sites, all caught | `ImageController.checkedSource` (page/category/both/neither, `ImportSourceCheckSpec`), the list-intake rules (found, duplicate, renamed; `RoundSourceCheckSpec`), the rating-change rules written twice in `RoundService` and tested only through POSTs in 9 specs | 10–15 s; removes a duplicated rule | M–L (app code) |
| `navbar-menus-view` | A view spec of the navbar's Votes, Comments and Pages menus; the `NavMenus` page checks trimmed. **Done 2026-12-18 in #476:** the navbar's queries moved to `views.NavbarFacts`, read once per page by `NavbarFacts.load` in main and mainAdmin (the account menus and the title passed in), so the navbar renders values with its markup unchanged; `views.site.NavbarMenusViewSpec` (28 examples, no app, 0.3–0.5 s; `NavbarFactsLoadSpec` the load's gating) renders the menus for every kind of viewer on each list and the facts they read, the rules written out; `NavbarMenusReadSpec`, `GalleryOrderSpec`, `CommentsFilterSpec` and `JurorCommentsReportSpec` keep the counts they pass (59 → 59 examples), each fact's wiring is caught by one page spec (11 mutations), two wirings no spec checked added (the round menu's juror rounds, main's account menus); no measurable saving in one fork (14.2–17.3 s → 15.0–17.3 s together) | 8 specs | small; clarity | L |
| `db-only-out-of-app` | Database-only examples moved to `DbSpec`s. *Done 2026-12-17 in #441: 86 examples of 22 specs (also unused `implicit app` blocks), no measurable time saved* | 29 examples in 5 specs | small | S |
| `trim-repeats` | Drop app-level repeats of pure specs. **Done 2026-12-18 in #474:** each spec keeps one example per call site, each failed by a mutation of its wiring (17 mutations, all caught); `CategoryClauseSpec` 23 → 8 (a union and a minus through the reload, the reference filter, creation, "Count new files" and the top-up, and an older, never canonicalized exclusion row, which catches a place reading the round's columns instead of the rule's operands, as none of the 23 did at the production places; `CategoryRuleSpec` gained the identical-operand intersection), `GraphQLApiReadSpec` (where the limits moved from `GraphQLApiSpec`) 21 → 20, region naming in `GalleryRegionsSpec` 10 → 9, `ContestFilesPageSpec` 29 → 28 and `MonumentCardRegionSpec` (two page loads fewer), `RoundCountsVoteSpec` 11 → 8; 102 → 81 examples; in one fork the seven specs 15.8–17.8 s → 11.0–17.3 s (median 12.5), nearly all of it `CategoryClauseSpec` (5.7–6.7 → 2.0–3.9 s); testing practices §1.6a and its review-checklist line | `CategoryClauseSpec` (18 truth-table cases through round creation; `CategoryRuleSpec` covers them), `GraphQLApiSpec` (limits, page size), region naming in 4 specs (`RegionSchemeSpec`), `RoundCountsVoteSpec`'s counts (`RoundCountsSpec`) | 5–10 s | S |
| `round-hold-once` | One spec of the round hold over the pausing job kinds (Start or Stop while a job holds the round, takeover, Abandon versus Retry) with a minimal handler, one integration example per handler. **Done 2026-12-18 in #472:** `services.distribution.RoundHoldSpec` (7 examples, each over the three pausing kinds, named in the spec, with a handler of its own that freezes and releases its round) checks the pause for jurors, a Start or Stop saved for the job's end (also through a failure, a Cancel and a Retry), one applied at once before the hold, the round's key refusing a juror's Start or Stop and a round reading it, and a takeover; a job of another kind holds nothing. 11 examples left the handler specs (one more trimmed), each keeping one that its handler holds the round, proved by mutation (no pausing kinds; each handler's freeze skipped; `round_membership` dropped, against `RoundHoldSpec`). Abandon versus Retry stayed: only the source apply and the quorum change have it, each with its own rules. They also differ in their Retry after the commit, which freezes the round in `onRetry` and resumes at the cursor: their Retry examples now check the round paused during the Retry's work (a mutation that drops those freezes fails them), and the quorum's stopped round through a failure and its Retry stays in its spec. 213 → 209 examples; in one fork the five specs 39.2–43.8 s before, and with `RoundHoldSpec` 35.8–43.0 s after; the examples that left 3.2 s against `RoundHoldSpec`'s 1.3–3.0 s: about 1–2 s, not the estimate | `RoundMembershipHandlerSpec`, `RoundQuorumJobSpec`, `RoundRebalanceJobSpec`, `RoundReassignJobSpec`, partly `RoundConflictsHandlerSpec` | 10–20 s | M |
| `phase-pages-once` | The 14-phase round fixture and its page loads built once and shared by the specs that read them; next, on `fixture-once-per-spec`'s read-only fixture (one mechanism). **Done 2026-12-17 in #454:** page loads, not fixture building, were the cost; `RoundMenuParitySpec` read-only with each page loaded once (`testkit.PageLoads`), `RoundActionsPagesSpec` split, 8 of its 13 examples to `RoundActionsPagesReadSpec`; in one fork the two specs 39.0–57.7 s → 28.6–29.0 s; the rest recorded below | `RoundActionsPagesSpec`, `RoundMenuParitySpec`, `RoundHeadingsSpec`, `RoundLabelPagesSpec`, `RoundRulesPageSpec`, `RoundJurorsPageSpec` | overlaps `round-header-view` | M |
| `shared-fixtures` | Named fixtures in `testkit` for the scenarios specs rebuild inline (found 2026-12-16 by a second read-only pass): an authorization cast (contests 10 and 20; juror, organizer, admin, inactive, the other contest's admin and juror, root; the `other-*` request helper), a contest with its admin (`adminContest`), the viewers of a phase contest; and the existing `LogCapture`, `TestData.createFiles`/`addToContestCategory` adopted where specs copy them. Deliberate differences (four kinds of "inactive", which contest is "the other", verified or not) are parameters, never hidden; a scenario that is the example's point stays inline. **Log capture done 2026-12-18 in #483:** 25 specs and fixtures moved from appenders of their own to `testkit.LogCapture`, which gained `lines`/`events` of one logger at DEBUG or a given level (INFO in 4), `all` (the root's events, loggers lowered to DEBUG) and two formats; the same lines and assertions (406 examples), five mutations caught (an email in a denial line, the hash in a rehash warning, a token in a DEBUG line, the denial's level, the `coi` lines' level); one fork 47.5–48.4 s before, 47.6–47.7 s after; `WritePathStress` keeps its streaming appender. **The authorization cast done 2026-12-18 in #487** (its first 23 specs on 2026-12-16 in #420, with `SignIn.signedInTo` for the 14 copies of the `other-*` request helper): 15 more specs (13 files, `RoundJobHoldFixture` and `RoundsFilterPages` among them) that still built the cast in a fixture or one example take it from `testkit.AuthzCast`, which gained `admin = false` (the admin the spec's own contest helper makes); the same actors, roles, contests, sessions and examples (211), 69 lines fewer; the 16 refusals among them each caught by the mutation of its actor (another contest's admin, an organizer, a juror, an inactive membership) and of the cast (4 and 4 mutations); one fork 39.3–43.2 s before, 35.5–41.7 s after. Kept inline: the gallery specs' own-votes cast (another contest's juror, a juror of both), the files pages' matrices, `MutationAuthorizationSpec`'s performers, `RoundSourceReasonsSpec`'s reasons. **Files in a category done 2026-12-18 in #485 and #486:** 70 specs and fixtures (the controllers and `testkit` in #485; the services, DAOs and distributor in #486) stopped copying their files' insert and contest-category link: `TestData.addContestFiles` (new: a spec's own files inserted and put into the contest's own category), `addToContestCategory`, and `createFiles` with its size a visible parameter (640×480 unless given); six raw-SQL category setups in five specs and six private copies gone; the same ids, sizes, monuments and authors and the same assertions (1003 + 601 examples), three mutations caught (the category link dropped, the size ignored, the contest's category left unset); one fork, alternating: #485's specs 183.4–187.8 s before, 175.9–176.7 s after, #486's 68.1 s before, 72.3–77.0 s after (the sums of each spec's fastest run 67.6 and 68.6 s); inline with a reason: `AppendImagesSpec`'s shared categories, two `FileAuthorSpec` examples, the query-plan scenario. **A contest with its admin done 2026-12-18 in #490** (its first 162 calls on 2026-12-16 in #419, which named `adminContest` and `verifiedRoot`): the account specs that still made the contest and its admin (or root) inline take them from `testkit.Fixtures`, 31 calls in 6 specs: the duplicates specs (`DuplicateAccountsSpec`, `DuplicateAccountsDbSpec`, `WikiConfirmSpec`, `WikiTakenPanelSpec`), whose colliding accounts stay in the example while the admin before them comes from `adminContest` ("Admin" as `named`, "Admin Ten" as `adminName`, contests 10 and 20 as `contests`), `FormColumnLengthSpec`'s admin and `PageCsrfTokenSpec`'s root; the same accounts, names, emails, roles, verification, passwords and order, and the same 45 examples; 18 lines fewer; four mutations caught (the keep-separate rule for an admin of one account's contests; the wiki confirmation's permission widened to organizers; `alsoAdminOf` added to the admin of only some contests, in a keep-separate refusal and the panel's refusal of another contest's account); one fork, alternating, the six specs' `testOnly` 18–37 s before, 16–32 s after (a busy host). Kept inline: an admin made after other accounts (`WikiConfirmSpec`'s root-first-by-id example, the refusal matrices' admins), second admins, `FormColumnLengthSpec`'s unverified root, the root accounts that are the example's target. **The viewers of a phase contest done 2026-12-18 in #493** (`viewers(c)` and `seriesAccounts(c)` on 2026-12-16 in #422): `RoundPhaseFixtures` gained `outsiders(c)`, another contest's admin and an admin there whose membership of `c` has the role "no" (`AuthzCast.Inactive.NoRoleHere(admin)`), for `RoundJurorsPageSpec` (4 examples, which added the inactive membership one line after their helper) and `RoundHeaderSpec` (3), whose helpers made the same rows; and `seriesAdmin(c)`, the first of `seriesAccounts(c)` alone, for `RoundsJobManageSpec`, `RoundActionsPagesSpec` and `RoundsRowSpec`, which each made it; `RoundEditPageSpec`'s two copies of another contest's admin are one helper of the spec (its contest is not a phase contest). The same rows in the same order (the copies' extra `INSERT IGNORE` of an existing admin membership wrote nothing), the same 127 examples; 50 lines fewer in the specs, 27 more in the fixture; four mutations: an inactive membership putting the account in the contest with its other contest's roles (`Secured.inContest`) caught by the 5 refusals that reach it (not the 2 root-only ones) and by none once the outsiders' "no" row is left out, so the row is what they test; `seriesAdmin`'s grant a year later; `RoundEditPageSpec`'s outsider made an admin of the round's contest; one fork, alternating, the seven specs' `testOnly` 71–88 s before, 56–75 s after. Kept inline: `RoundSaveContestAuthorizationSpec`'s and `RoundCutListContestAuthorizationSpec`'s two-contest matrices, `RoundsJobManageSpec`'s own `Who` | the cast: 24 specs (14 copy the request helper); `adminContest`: about 150 examples in 20 account specs (`AccountJoinSpec` 23, `RoleAssignmentSpec` 21, `AccountSearchSpec` 19); the viewers: 4 round specs and parts of 2; log capture 24 specs; files in a category 57 specs | clarity: about 950 lines of setup; little time | M (one PR per fixture) |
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
  0 (one example on the fixture each). Re-sized and done, or recorded, under `phase-pages-once` below.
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

**`phase-pages-once`, re-sized (2026-12-17, on #452 and #453).** A one-fork run with a scratch
filter (not committed) logged every request with its time. Page loads, not fixture building, are
these specs' cost: `RoundActionsPagesSpec` made 1,125 requests (12.8 s of its 19.1 s in that run)
and `RoundMenuParitySpec` 2,439 (28.7 s of its 35.6 s), against 0.67 s and 0.32 s of fixture building
(#453's sizing); `RoundRulesPageSpec` 498, `RoundJurorsPageSpec` 339, `RoundHeadingsSpec` 256,
`RoundLabelPagesSpec` 116, `RoundInfoPageSpec` 66, `RoundSetupStepsSpec` 61. The lever is the
pages that several examples of a spec load with the same request: `RoundMenuParitySpec`'s
examples load the tabs, the lines tab and the preview of the same 14 rounds for the same ten
accounts, and the statistics' and File rules' examples of `RoundActionsPagesSpec` the same pages
(File rules' organizer example also follows the frame's links, its own page among them). Loading
each page once (`testkit.PageLoads` in the read-only fixture, testing practices §2.1b) is the
saving; building the fixture once is a small part of it.

**`phase-pages-once`, done (2026-12-17, in #454).** `RoundMenuParitySpec`'s six examples only read
(their list versions and previews now made in the fixture): a `ReadOnlyFixtureSpec` with its
pages loaded once, 2,439 → 1,023 page loads. `RoundActionsPagesSpec` 13 → 5 examples (the buttons'
matrix, whose rounds are made rated with a disqualified file and a conflict of interest; the
Pause reason under a job; root on a retired contest; a Start pressed; the wiring for root, a
series admin and an admin who judges, whose series grant and failed change would change the shared
rounds' headers); the other 8 (the statistics' Pause/Resume, its header and its messages, File
rules', Matching files', Jurors and voting's and the preview's headers, the new-round form) are
`RoundActionsPagesReadSpec`'s, 1,125 → 860 page loads between the two. Each read-only round has a
list version and a queued preview, as the examples that needed them made them (its phase
unchanged); `RoundMenuParitySpec`'s Open round is one of 15 rounds where two examples had it alone.
Every assertion kept. In one fork (three alternating runs, each after a warm-up spec in a fresh
JVM; the host shared): `RoundActionsPagesSpec` 29.0 / 24.2 / 18.7 s before, 10.3 / 10.4 / 9.9 s
plus the read spec's 6.0 / 5.4 / 5.5 s after; `RoundMenuParitySpec` 28.6 / 26.1 / 20.3 s before,
13.7 / 12.8 / 13.5 s after; the two together 57.7 / 50.4 / 39.0 → 29.0 / 28.6 / 28.8 s (10–29 s,
about 21 s by the medians).

Planned for this step and not covered, with the estimated saving in one fork and why:

- `RoundRulesPageSpec`, about 0.5 s: five read-only examples over the phases, but on different
  requests (with or without `Accept-Language`, with or without the session's contest), so they
  share about 14 page loads; their fixtures differ (a series grant, another contest's viewers),
  and a sixth example adds jurors to the rounds being created.
- `RoundJurorsPageSpec`, about 0.6 s: three examples over the phases share about 18 loads of the
  admin's page; their fixtures differ (a candidate juror, a rated round of each phase given out).
- `RoundHeadingsSpec`, about 1.3 s only if merged into `RoundActionsPagesReadSpec`, whose pages
  are about 112 of its 252 loads (an admin's and an organizer's statistics, File rules, Jurors and
  voting and Disqualified tab); on a fixture of its own it saves one build. Not merged: the outline
  and the buttons are two subjects.
- `RoundLabelPagesSpec`, 0: its phase example renames its rounds, one example on its fixture.
- `RoundInfoPageSpec` (0.19), `RoundHeaderSpec` (0.05), `RoundSetupStepsSpec` (0.03): no read-only
  example over the phases; their read-only examples are #453's list above (not converted for speed
  alone).

Smaller findings, done alongside the specs they touch: HTML read by regex where Jsoup is used
elsewhere (`LayoutSpec`, `GalleryRegionsSpec`), view specs selecting by CSS class, an app started
only to read message texts (5 specs; `views.RoundLabelSpec` loads them without one), a forced fresh
app from `Map("jobs.mode" -> "inline")` though the test config already sets it
(`RoundReviewJurorsReapplyPageSpec`, 16 examples), and large `setUp`s in the GraphQL and API specs whose
examples are mostly authorization cases needing one round and one account.

Not at the wrong level: `ListPositionSpec` (20 s) and `GroupedListParitySpec` (15.5 s) are parity specs
(testing §4.3) whose cost is their many filter × order × region combinations, with the old rank
queries kept as a permanent oracle (retired by decision, §5 `parity-oracles`: workstream
`retire-parity-oracles`, done in #467, §4); `RoundMembershipHandlerSpec` and the other heavy job-handler specs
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
   instead, as with the historical migration specs). **`retire-parity-oracles` done 2026-12-18 in
   #467:** the old rank queries were test-only (`RoundList.rankPosition`/`aroundAtOffset` stay,
   as all the jurors' lists' reads, now `private`), `GroupedListParitySpec`'s oracle an in-memory
   model; `JurorListPlacesSpec` (9 examples) and `GroupedListSpec` (19, each list read from the
   votes and the counts, its count, files and rank counts agreeing) state fixed places for each
   rule the combinations covered; 15 examples → 28. The review's 12 mutations: 4 survived the
   first version (a filter dropped from the counts' count, rank counts and file-list pages; a
   sub-region matched by its prefix), all caught after its fixes, whose filter, region and
   sub-region rules have rows of their own. In one fork, alternating: the two old specs 42–61 s, the new 7.8–13.6 s (most of it the
   fork's database start; the examples 21.0 + 14.6 s → 1.4 + 2.2 s).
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
- **rating-section-differences**: the three places where the two saves' copies of the rating rule differed
  (`rating-change-rules`, #477). **Decided (the maintainer, 2026-12-18), on the review's judgement:**
  1. criteria posted for a round whose vote type stays yes/no or comments only: kept as is, each save right
     for its form (Distribute, whose form has no criteria selects for such a round, ignores them; the Rating
     section refuses them);
  1. a change of the criteria alone: **fixed as Distribute did,** one rule for both saves: the criteria
     change with the rating, refused where the rating's rule refuses a new rating, and the Rating section
     lists them read only with the reason there (five `criteria.locked.*` messages); the round form's save of
     a round being set up, whose page posts no criteria, refuses an older or hand-made post's by the same rule;
  1. a stored worst mark the round can't have (a legacy criteria round's, a yes/no round's): **cleared** by
     both saves when not posted on, only one posted on refused, so a given-out criteria round with a legacy
     worst mark saves, and a yes/no round's stored mark no longer takes ✗ when it becomes rated; the round
     form's save of a round being set up clears it too when an older or hand-made post changes the rating or
     the criteria (`RatingEdit.storedWorstMarkKept`); a save that changes neither keeps it, as every value
     the form doesn't show (File rules' R3).
  Done in #480 (see `extract-rules`'s row).
