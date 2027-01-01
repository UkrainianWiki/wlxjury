# Performance practices: load tests, benchmarks, optimization, memory

The rules for measuring and changing the jury tool's speed and memory: the rule, why, and an
example in this repository. Query-level rules (indexes, `EXPLAIN`, paging SQL, batches, locks)
are in [db/practices.md](../db/practices.md) §3, §5 and §7, not repeated here. Reviewers tick
[review-checklist.md](review-checklist.md). **Sources:** [`bench/README.md`](../../bench/README.md), the history records
in `docs/history/` (production-like benchmark, 2026-10-07), and the deleted plans named in
`docs/history/README.md` (performance and memory, background distribution, gallery latency,
region improvements).

Production today: one VPS shared with Apache/WordPress; the app with `-Xmx1g
-XX:MaxDirectMemorySize=128m -XX:G1PeriodicGCInterval=60000 -XX:+ExitOnOutOfMemoryError`,
`MALLOC_ARENA_MAX=2` (`/etc/default/wlxjury`, mirrored in `bench/server/default-wlxjury`);
MariaDB with a 256 MiB buffer pool. Real rounds are 15–25× smaller per juror than the Gatling
fixture's.

## Contents

1. [Load tests (Gatling)](#1-load-tests-gatling)
2. [Benchmarks](#2-benchmarks)
3. [Optimization](#3-optimization)
4. [Memory and capacity sizing](#4-memory-and-capacity-sizing)

## 1. Load tests (Gatling)

**1.1 Pick the simulation for the path.** `test/gatling/simulations/`, settings in
`test/resources/gatling-perf.conf` (any key by `-Dgatling.<key>=…`); `sbt gatlingAll` runs all,
`RoundDistributionSimulation` first. They compile in the `Gatling` configuration (`sbt Gatling/compile`, which
`Gatling/testOnly` and `gatlingAll` run first), not in `Test/compile`; the fixture, its server and the
benchmarks (`test/gatling/setup/`) stay in `Test` (`Test/runMain gatling.setup.…`).

| Simulation | Run it for |
|---|---|
| `VotingSimulation`, `JurorGallerySimulation`, `JurorClickSimulation` | juror pages and votes: gallery, large view, vote → next file (per-click latency) |
| `GalleryChunkSimulation` | continuous loading's batches of a juror's gallery and list by rate: the first by its page's offset, the next ones by the cursor; beside them a tenth as many organizers scrolling the contest's files and the rounds' Matching files by the page's offset (`-Dgatling.batch`, default 24) |
| `RegionFilterSimulation` | the region filter and its counts |
| `RoundManagementSimulation`, `AggregatedRatingsSimulation` | organizer pages (round list, all-jurors views) |
| `RoundDistributionSimulation` | creating rounds through the form: each step's time (submit to the end of its background job), vote rows and heap after GC (`target/gatling/distribution-memory.txt`) |
| `ConcurrentRoundCreationSimulation` | 10 admins creating rounds at once (large, small, top-N, "distribute new files") while jurors vote and browse: per-admin submit-to-done times, solo reference times and heap (`target/gatling/concurrent-distribution.txt`); `gatling.jobs.*` sets the app's job workers and chunk size for a run |

*Why:* each covers one code path; a change to a juror query isn't measured by the organizer
simulations.

**1.2 The fixture.** Each simulation restores the fixture DB: `data/wlm-UA-images-2025.csv`
(~38k images, all in the contest's category), 20 jurors, a binary and a rated round. It is
cached as a dump in `data/cache/`, keyed by `GatlingDbCache.cacheKey` (migrations, CSV sizes,
fixture parameters, `FixtureVersion`); bump `GatlingDbCache.FixtureVersion` whenever
`GatlingDbSetup.load` changes what it writes. `load` reads the CSVs and draws the votes a batch at a
time, inserting each before the next, so the build holds about 0.1 GB of heap, not the whole
fixture (0.4–0.5 GB): keep it so, since the test forks' 384m heap counts on it (testing §8.5).
The dump holds every round's `round_image` counts complete: `load` recounts them with the app's own
recompute (`RoundCountsTask`'s, so its timer waits), a dump with a round not fully counted is not
saved, and `GatlingSmokeSpec` checks the rounds as dumped or restored (`GatlingDbSetup.uncountedRounds`).
Its container has a 512 MiB buffer pool (`GatlingTestFixture`, §4.6). *Why:* a stale dump
measures yesterday's schema. Never copy `data/cache` between worktrees. On Linux the app connects
to the container's own address, not the mapped port behind `docker-proxy` (testing §2.2a, from
2026-12-17): a run before that, or with `-Dwlxjury.test.db-direct=false`, paid the proxy's latency
on every statement, so compare runs on the same path (its `[test-db]` line says which).

**1.3 Organizers think; stress is opt-in.** The organizer flows model a few organizers with
think time; `-Dgatling.roundMgmt.stress=true` / `gatling.aggRatings.stress` run the old
many-sessions worst case. *Why:* dozens of organizers hammering the all-jurors views never
happens and drowned the juror numbers (2026-10 performance plan). Report which mode you ran.

**1.4 Production-like JVM.** Each simulation forks a JVM running `TestServer`. Set its heap and one GC log per JVM:
`set Gatling / javaOptions ++= Seq("-Xmx1g", "-Xlog:gc*:file=target/gatling/gc-%p.log:time,uptime,level,tags")`
(`%p`: one log per forked JVM). `-Xmx1g` is production's heap; run `-Xmx512m` too to check
headroom (§4.1).
`-Dgatling.timing=true` adds `modules.RequestTimingFilter`'s per-request JSON lines
(`target/gatling/timing-*.jsonl`; `scripts/timing-summary.py`); keep it on for both variants.

**1.5 The external target.** `-Dgatling.target=external` runs the simulations against an app
that is already running (the production-like bench server, `bench/scripts/bench.sh`) on whatever
data its database holds (`GatlingExternalTarget`, `gatling.external.*`). *Why:* production's data
shape and server packages, which the fixture doesn't have.

**1.6 Results.** `target/gatling/<simulation>-<timestamp>/`, per-request statistics in
`js/stats.json`. `GatlingCompare` compares runs pass by pass and writes
`target/gatling/gatling-comparison.txt` (until 2026-11-03 it wrote into `docs/`); the V45 index
run is `git show 0a43cc9f:docs/gatling-comparison.txt`. Copy the numbers you cite into the
plan; the directories stay on disk.

**1.7 The fixture by hand (UI checks, screenshots).** `Test/runMain gatling.setup.UiShotsServer`
serves the fixture with its own container. From Git Bash, with Docker running, in an ordinary slot
of the shared sbt lock admitted as a run of 8 GB ([workflow](../workflow/practices.md) §4.2; the
slot is given back when the server stops, and the limit of 2 h stops one left running):

```bash
python scripts/agent-check.py --lock --run-gb 8 --timeout 7200 -- \
  java -Xmx3g -Dfile.encoding=UTF-8 -jar 'C:/Program Files (x86)/sbt/bin/sbt-launch.jar' \
  'set Test / javaOptions ++= Seq("-Xmx1g", "-Dfile.encoding=UTF-8")' \
  'set Test / unmanagedClasspath += Attributed.blank((Assets / packageBin).value)' \
  'set Test / javaOptions += "-Dui.csp=production"' \
  'Test/runMain gatling.setup.UiShotsServer'
```

On Linux and macOS: `python3 scripts/agent-check.py … -- sbt -J-Xmx3g -J-Dfile.encoding=UTF-8`
with the same `set` and `runMain` commands. The third `set` (the production CSP, as `ui-shots.py --csp`) is optional. When
`target/ui-shots/server.json` appears, open its `baseUrl` and sign in as `organizer@gatling.test`
/ `orgpass` (admin of contest 1) or a juror `jurorN@gatling.test` / `passN` (`server.json` names
one with files in both rounds; round 1 is binary, round 2 rated). Create
`target/ui-shots/server.stop` to stop it (app, container and both files). `ui-shots.py shoot
--start-server` uses the same files, so stop a hand-started server first. While it runs, another
sbt in the checkout needs `-Dsbt.server.forcestart=true`. The server sets each image's Commons URL
from its title in its own container only; thumbnails then need the network, and files deleted or
renamed on Commons since the CSV are checked by the proxy as in production.

**1.8 Gallery measurements in a browser.** `browser-test/measure/gallery.mjs` (Playwright, Chromium and
Firefox) measures what the own-gallery plan's step G-0 measured
([plan](../plans/2026-11-19-own-gallery-tiles.md) §9) and is run again after its steps G-1b, G-3 and
G-5. It prints JSON lines for the plan; it is not a test and CI doesn't run it. Commands, run from
`browser-test/`:

- `pages`: time to first and last tile, bytes, proxy and direct Wikimedia requests;
- `burst`: a cold fast scroll;
- `srcset`: each engine's `srcset` choice;
- `bytes`: bytes per width;
- `cap`: memory and smoothness of a long tile list.

The header lists their options. The server is §1.7's, with two more `Test / javaOptions`:

- an empty cache folder of the run's own, `-Dwlxjury.thumbs.local-path=<worktree>/target/<folder>`;
- `-Dgatling.timing=true`, for the proxy's per-request times.

Leave out `-Dui.images`, so thumbnails come from Wikimedia through the proxy, as in production. *Why:*

- "cold" means files the proxy hasn't cached, so each command opens list pages no earlier run
  opened (`--first-page`), and a repeat run needs a fresh cache folder or other pages;
- the commands fetch from Wikimedia anonymously, so keep runs few and short (§1.7's server already
  runs without bot credentials);
- `bytes` asks `upload.wikimedia.org` directly at widths the proxy doesn't serve, and is answered
  with 429 after a few misses from one address: run it before `burst`, or read its 429s as
  missing values.

Report each number with its engine, DPR, viewport, cold or warm, and number of runs.

## 2. Benchmarks

Benchmark progressively: reuse relevant measurements, run a small paired pilot on the actual
application path, then expand only if the result could change the decision; stop when the
decision is supported. It applies to SQL, the app path and the production-like server alike.

**2.1 Reuse, then pilot, then expand.** Check the plans and `docs/history/` for a measurement of
the same path first (B10–B12, write-path §4). Then a small paired pilot on the *app path*
(`GalleryLatencyBenchmark`, a Gatling simulation), not only the narrow SQL: W10's −497 ms was
the SQL's; the app path's ordering constraints moved it to P2b. Expand only if the result could
change the decision; estimate the runtime before a matrix (bench/README lists each phase's).

**2.2 Paired and interleaved.** A and B in one warmed JVM on the same inputs, order alternating
(A, B, B, A per block, or AB/BA pairs), every pair's results compared for equality (B10 added
that: a wrong count had been timed unnoticed). *Examples:* `RegionCountPairedBenchmark`,
`RoundImageBenchmark`; `WritePathReadBenchmark` (15 interleaved pairs after 2 warm-ups) is kept in the
private archive only (commit `6628fd07` on the archived write-path investigation branch): it was written
for the schema before the round counts (V89) and the dropped single-column indexes (V100).

**2.3 Same settings for both, like with like.** SQL debug logging off
(`-Dscalikejdbc.global.loggingSQLAndTime.enabled=false`), recorded for both variants; the same
buffer pool, fixture and JVM flags; no other DB benchmark or test running against the server, and
no tests while a benchmark runs (check free memory first: the laptop is short of it): a
benchmark, a Gatling simulation and the stress harness run with `agent-check.py --lock
--exclusive`, which holds the whole sbt lock, every other worktree's runs kept out
([workflow](../workflow/practices.md) §4.2). Never
benchmark (Gatling, JMH or another) in an sbt session with `coverage` on: scoverage-instrumented
classes run slower (start a new session, or run `coverageOff`, first). A
production-like run models the server rather than throttling it: production's packages, MariaDB
configuration and JVM flags; a CPU count by `--cpuset-cpus`, no CPU quota or I/O limit. Compare
only runs made under the same conditions (suite, snapshot, machine state, on mains power); if
they changed, re-run the older one back to back. *Source:* bench/README §1.

**2.4 Absolute deltas and variation.** Medians with min–max (or p50/p95), the paired delta's
median and range, "B faster in k of n", per-block deltas. Never a percentage of one query as user
impact. Keep outliers; state the limitations (one run, the Docker VM, harness vs production
rates). Metrics of different scope (sampled RSS peaks, GC over the server's life, submit-to-done
including polling) are never substituted for one another (prod-like benchmark).

**2.5 Record it.** In the plan's results section: the commit ids of A and B, the command and
settings, the table, the log under `target/checks/` and the results directory. Machine-readable
results stay on disk. Stop when the decision is supported.

**2.6 The bench server.** `bench/server`: Ubuntu 22.04 with production's MariaDB 10.6.22 build,
OpenJDK 17, production's `/etc/mysql` and `/etc/default/wlxjury`, the app as `wlxjury.service`;
`Dockerfile.noble` is the server after the move (24.04, MariaDB 10.11.14). Runs use
`--cpuset-cpus=0,1 --memory=4900m`. One run at a time: runs share the container name, ports and
volumes. Snapshots (`v53-myisam`, `v53-innodb`, …) and dists live in `wlxjury-bench-*` Docker
volumes: never prune them while results are pending, and remove them only with the user's
agreement (register P10). The runbook is `bench/README.md`. Not modelled: Apache/WordPress and
the nightly stats job, the VPS's vCPU and disk, real network latency.

**2.7 Production data stays out of repositories.** A production dump holds emails, names and
password hashes: it lives outside every repository (the benchmark work folder), is restored
straight into the benchmark's database and anonymised there at once (`bench/scripts/anonymise.sql`).
Never commit a dump, a restored or derived copy, or query output with personal data, and never
put one under `data/cache`: commit scripts, never data. *Why:* a committed copy can't be
recalled.

**2.8 The stress harness.** `test/stress/WritePathStress.scala` (`db.stress.WritePathStress`, a
`main`, opt-in, never in `sbt test`): 16 production write paths on threads, each as its own
MariaDB user, invariants checked at the end (db practices §7.7). Its numbers are relative,
between variants of one harness: it uses 600-row chunks (production 15,000), runs jobs inline
without worker limits, and every statement is a round trip to the Docker VM, so a five-statement
vote shows 10 ms p50 there and 1.5 ms on the app path. Count deadlocks and invariant breaks; don't
quote its latencies as production's. Its line of distributes that failed their end check counts those whose files left were all
stripped by its test-only removals; one with another file left is a path's failure. A run without
the removals cannot fail that check at all, so it says nothing about it (db practices §7.7).
Its conflicts path disqualifies and requalifies on a stopped round and on an open one, whose
jurors vote through the gate (`vote_coi_open`). After each job on the open round it checks that the round takes
votes again (active, not frozen, not being set up) and that no vote row of the round keeps a `voted_at` between the
server's times of the steps that froze and released it. That is a check of the timestamps as read, not of every
write: it cannot see a vote cleared to 0 in the hold (its `voted_at` set to NULL), the same rate given again, or a
hold's timestamp a later vote overwrote. The gate itself is `CoiDisqualifyLockSpec`'s.

## 3. Optimization

**3.1 Measure before changing.** A change for speed starts from a measured problem on the
fixture or the bench server (§1, §2) and ends with the paired result. *Why:* the 2026-03 index
analysis estimated "20–40 % faster"; the measured V45 indexes did far less on some paths and
most on others (`git show 0a43cc9f:docs/gatling-comparison.txt`).

**3.2 Queries.** Indexes, `EXPLAIN`, covering indexes and deferred joins, keyset paging with a
unique tie-breaker, no filesort, no N+1, batch sizes: db practices §3.1–§3.8.

**3.3 Cache counts, invalidate after commit.** A count shown on a hot page is cached in memory:
`RoundImageCounts` (images per round) and `RegionCountCache` (a category's region counts, also
`gallery.regionCounts` in `conf/application.conf`), each with a 10-minute TTL that only bounds
staleness from outside writers, a version check against a load racing a commit, and an
invalidation by the writers *after* commit (`StepContext.afterCommit`). One app instance is
assumed (`docs/deployment.md`, "One app instance"). *Why:* a recount per view was the slow part
of the galleries (region improvements, 2026-10-25).

**3.4 No heavy aggregation per request.** A per-request `GROUP BY` over a round's votes is read
from `round_image` or a cache instead (db §3.4, §3.7). The region menu loads its counts by script
(`data-regions-url`) so the gallery page doesn't wait for them.

**3.5 Long work is a job.** Filling a round, imports and checks over every round run as jobs
(db §5.5a), in bounded steps (the sizes are in db §5.5). *Why:* in the request, ten admins creating rounds held 328 MB of heap and the threads;
as jobs, 131–161 MB and form answers in ~100 ms (background distribution, 2026-10-07).

**3.6 Image proxy and thumbnails.** The proxy serves a stored file only at the widths the pages
of either size scheme ask for (`LocalImageCacheService.servedWidths`: the legacy widths, the standard
250/330/500/960 and a panorama's 1280, the large view's fallback), or at a width already on disk; another
width is a 302 to the nearest (secure-coding §18, P5), so a URL can't make the server rescale per request.
A miss fills one scheme's set: the legacy one if the width is one of its own, checked first, so a legacy
contest's misses never fill the standard set; else the standard 250/330/500 from one download of Wikimedia's
500 and the width asked (960 and 1280 are stored only when asked for). Any cached width of either scheme wide
enough is scaled instead of a download (the own-gallery plan §3.5). So the large view's fallback through the proxy
(`largeFallbackPx`: 960 for a portrait wider than that, 1280 for a panorama) and a renamed file's thumbnail are
standard widths too: cached and served re-encoded (a transparent PNG flattened, as every cached thumbnail), no longer
Wikimedia's bytes passed on. An odd width is redirected to the nearest of the union (320 of an 800 × 600 file to 330,
before to 333), so an old or made-up URL can fill the standard set, which is bounded as every miss is. A page asks
for its contest's scheme's widths (`contest_jury.thumb_sizes`, V127, through `ContestThumbSizes`, kept a minute: at
most one query a minute per contest). A file deleted on Commons: contest files and Matching files ask for its widths
on disk (`widthsOnDisk`, one `Files.list` of its directory per deleted file shown, in either scheme, only those
narrower than the file); a round's lists (a finished round keeps its votes) for the legacy scheme's, one query of the
page's deleted files (`ImageJdbc.deletedAmong`, by primary key). The proxy serves a deleted file from its disk alone,
never asking Wikimedia (`serveDeleted`): a width on disk as it is; a served width scaled from the narrowest wider one
on disk (one `Files.list`, one decode), caching the widths it can; else a redirect to the widest on disk; 404 with none;
"Download images locally" fills the contest's
scheme. "Switch to standard sizes" is a job (`contest_thumb_switch`): 50 files a step by page id (the
`category_members` index), filled on the fetch lane, scaled here from a cached width wide enough, else downloaded at
`rate-per-second` (Commons files only, as the cost counts them); a step's fill that outlasts its 10 minutes is stopped
(a kill switch), so a Retry's fill is the only one downloading (a file re-uploaded on Commons still loses its old
thumbnails then, the check having stored its new size); its page counts the cost from the in-memory registry (no disk access), reading the contest's files
once (38k rows on the fixture), on the blocking pool. The paced prefetch of jurors' thumbnails is a job too
(`thumb_prefetch`, one per round at a time, queued as a distribution, a juror's add, a reassign or a raise of the jurors
per file ends, by a juror's first screen profile, and over a contest's open rounds by its switch's flip): 50 of the
round's files a step by `round_image`'s key, those given to its jurors who can vote there now, at the widths their
density classes need (beside the standard set, 960 from a pixel ratio above 1.5, and 1280 for a panorama at any ratio),
filled as the switch's, stopped as its; the fills of both share one lane (`LocalImageCacheService.fill`: the next starts
once the one before has ended, a stopped one's download under way included) and the kind runs one step at a time over
all contests, so they download at most `rate-per-second` together. A step waits for the lane for at most its 10 minutes,
then fills nothing and is tried again (logged, `thumb_lane_wait`; six in a row fail the job, a lane blocked); its 10
minutes for the fill count from when it took the lane, so one job at Wikimedia's 429s doesn't fail another. **One
limit for every download** (`DownloadGate`, the own-gallery plan §9.8 item 2): each request to Wikimedia, the gallery's
misses, "Download images locally", the fills, each 429 retry and a renamed or re-uploaded file's download again, waits
for one of `wlxjury.thumbs.fetches` slots (3), and one starts at most every 1 / `rate-per-second` s, so together they
download at most `rate-per-second`; the runs' streams are no longer throttled themselves. A waiting miss (a juror waiting
for a tile) goes before every background download, the newest first, so the tiles in view go before those scrolled
past; the background downloads hold at most `max(1, fetches - 1)` slots, so with `fetches` 2 or more a miss never waits for a fill's downloads to end (with 1 it waits for the one under way). A
miss has one deadline, `miss-wait` (20 s) after it started, for all its waits, at the gate and before a 429's retry (a
retry that would start past it is not made, which caps a `Retry-After`); past it the miss is redirected to Wikimedia as
after its 429s (logged `thumb_miss_wait` with the page id); a request under way finishes (its own 60 s limit). At most
`miss-queue` (100) wait, a new one dropping the oldest; Play doesn't tell an action that its client went away, so an
abandoned miss leaves only so. The settings are checked at start (`Limits`: a `miss-wait` without its unit reads as
milliseconds and is refused). A fill stopped while its download waits asks nothing. The lane stays: one fill at a time.
Measured (the own-gallery plan §9.3, three runs each against master, the median and range): with 2 decoders a 24-tile
burst's median tile was slower than master's in all three runs (15.7–18.8 s against 12.7–14.1 s); with the default 4
("Four decoders") it is not: 24 at once, median tile 14.8 s (14.3–15.9) against 14.7 s (14.3–15.4), last tile 32.2 s
(28.6–36.3) against 38.0 s (35.6–41.5); 80 at once, median 44.3 s (42.2–53.0) against 51.9 s (41.8–52.3), last
111.8 s (105.0–116.5) against 112.4 s (109.1–125.2). At the server, of 104 thumbnail requests: the longest wait is
down, 24.8 s (24.6–24.9) against 30.4 s (27.0–35.2), and the 90th percentile of those over 1 s 16.4 s (15.0–19.6)
against 25.1 s (25.0–25.8), since a miss that meets a 429 goes to Wikimedia at its 20 s deadline instead of after
its third 429; more take over 1 s, 68 (68–69) against 64 (53–66); and more go to Wikimedia directly, 13 (12–13)
against 3 (1–4). `MaxAllowedPx`
caps the width at 3840 and `MaxViewers` the size of its per-viewer cache. Thumbnails are resized in a
cascade from the next larger stored size (`saveResized`, `c60f6bb2`). The cache keeps thumbnails, never
large images: every width the pages ask for, and so every width cached, is at most Wikimedia's widest
size (`Global.thumbnailPx`, 3840), so a file is downloaded whole only when it is no wider than that; a
panorama shown wider in the binary gallery gets the 3840 px thumbnail, which the browser scales up.
Callers that share a download (`fetchAndCacheAll`, a page asking several widths of a file at once) share
its decoded image too. A miss decodes and scales its source, cached or downloaded, on a pool of its own
(`wlxjury.thumbs.decoders`, 4 threads, `thumb-decode-N`), off Play's threads; so does a file deleted on Commons scaled
from its disk (`scaledFromDisk`), and, since #623, a fill's or a "Download images locally" run's source, so the pool is
the one budget of every decode's memory. A source is decoded and scaled to all its sizes in one task (a downloaded one's
sharers scale it in the task that decoded it), so at most that many decoded sources are held at once. Each is bounded by
its header before it is decoded (`LocalImageCacheService.declaredSize`, `withinPixelLimit`): at most 3840 × 2880
pixels, a side of at most 65,500, and at most about 44 MB decoded (`MaxDecodeBytes`, 3840 × 2880 at 4 bytes a pixel, by
its reader's types: a 16-bit RGBA PNG takes 8 bytes a pixel, so it may have about 5.5 million pixels). With its scaling
a task holds at most about 133 MB (`decodeTaskBytes`: the source, its first scaled copy, an RGB image as large as the
source where the requested width is the source's own, and a 4-byte temporary Java2D may make for a source of an uncommon
type). That relies on an output bound: a scaled image is never wider than the source as it decoded, whatever the
database's width of the file (one replaced on Commons by a narrower, taller version: 170 × 65,000 where the database says
960 × 720 would have been scaled to 960 × 367,000, about 1.4 GB), nor of more than 3840 × 2880 pixels at 4 bytes
(`scale` refuses any other target). So at most about 530 MB at the default 4, in practice far less, since a
gallery's widths are scaled from Wikimedia's 1280 or 1920 px thumbnails of a few megapixels (2 were measured slower than master, plan §9.3 "Four decoders"). Native
memory comes on top: a progressive JPEG's decoder holds its coefficients, about 6 bytes a pixel, about 66 MB at the
limit, so about 265 MB at 4. A download's body is read to at most `wlxjury.thumbs.download-max-bytes` (16 MiB; Pekko's
own `max-to-strict-bytes`, 50 MB, bounded it before; the setting is checked at start to be no larger), held twice
while it is copied out, so at most about 100 MB over the 3 fetches. A body read then waits for the decode pool, up to
16 MiB each: one for each miss whose download is yet to be decoded (bounded by the requests in flight) and one for each
of a fill's `wlxjury.thumbs.parallelism` images (2 in production, checked at start: 1 to 16). The exception is a
sharer that joins a download already decoded, rare, whose task holds the image while it waits. The miss answers once its requested size is
encoded; the other sizes are encoded and written as tasks of their own on the pool, each holding only its scaled image
(a size that is the source itself is written after the answer, in the source's task, so the source never waits in the
queue; in the task that decoded a download, once every sharer has answered, so that none waits for another's write).
The queue holds closures and scaled images, bounded by Play's requests in flight. A miss on a file whose writes are
still under way waits for them (`writesSettled`), so it finds their files and asks Wikimedia nothing; at most
`miss-wait`, then it goes on, so a write that never ends delays a miss by that much at worst. A download then gets a
deadline of its own, `miss-wait` from when it is asked for: one carried over from before the wait could have passed, and
failed the shared download, with every sharer, at once. A write lets go of its claim whatever it ends in, a fatal error such as an `OutOfMemoryError` too
(`Future.apply` and `Try` leave a fatal error's future pending), and a cascade that throws lets go of the claims it
took; the answers fail on a fatal error too, so no request waits for ever. A miss looks
for a cached source on its own thread (the registry and a stat, no decode) and goes to the pool only with one to decode,
so a cold miss reaches the gate at once, in the order it came.
The background runs decode and write on the default context as before, at most their `parallelism` each. *Why:* a 10000 × 1000 panorama's 5000 px size came from its original, decoded
(about 40 MB) once per width asked; it ran a 384 MB test fork out of heap (#551). The download job awaits
the writes of the cached sizes and counts a failed one as an error; a miss writes them as tasks of their own on the
decode pool, after its answer (a failed write logged, not the miss's failure). An eviction (a file replaced on Commons, `evict`) waits on the image directory's
lock only for a move under way, never for an encode or a download: it deletes the files, then raises the
directory's eviction count, and a write whose source was read under the old count is dropped at its move
(`saveResized`). When the sizes cached change (the marker `.cache-sizes`, `cachedSizes`), the next start deletes
once the files of widths in neither scheme (`cleanUpUnusedSizes`, v2): one `Files.list` and one image header per
image directory. It runs after the registry's walk, in the background: the app answers at once (the proxy treats
a file as a miss until the registry is read; only the download job waits for it, `registryReady`). Timed on a
synthetic cache of a full contest (`services.images.CleanupWalkTiming`: 38,370 directories, 268,590 files, warm
page cache, local NVMe, 2026-12-24): the cleanup 5.1–5.4 s, with the registry's walk before it 8.2–9.0 s (three
runs). That is a lower bound: the files are hard links of a few dozen small JPEGs, so the header reads hit shared
inodes in the page cache. Production's figure is its log line ("Deleted … in N ms (the walk N ms)").

## 4. Memory and capacity sizing

**4.1 Heap after GC is the metric.** Judge memory by the live heap after GC from the GC log
(`HeapWatcher` in the distribution simulations), not by RSS or `-Xmx`. Pass criteria for a
memory change: no `OutOfMemoryError` and no full GC at `-Xmx512m`, max heap after GC under about
half of `-Xmx`. *Measured:* one distribution job 62–64 MB per step; 10 concurrent admins
131–161 MB at 1g, 200 MB at 512m (background distribution); the production-like suite 521 MB max
at 1g (prod-like benchmark).

*Measured (the conflicts job, `CoiJobBenchmark`, 2026-12-08, one run on the fixture at `-Xmx1g`, SQL logging
off):* the fixture's author of 2,706 files made a juror, the binary round open, 10 vote rows a file. Each "apply"
step's handler time (the step's work in its transaction, without the job row's update and the commit, which the
scheduler does after it), disqualify and requalify, at `jobs.roundConflicts.chunkFiles`: 500 files (5,000 vote rows) a median of
282 and 339 ms (max 571 and 356 ms, six steps each); 1,000 files 506 and 602 ms (max 585 and 657 ms); 2,000 files
(not clamped: `RoundImageJdbc.Chunk` is 2,000; 20,000 vote rows, over db §5.5's 15,000) up to 1,001 and 1,194 ms.
"pause" 58–193 ms, "verify" 58–209 ms. Heap: one GC in all those steps, 59 MB after it (that run matched a GC to a step by when its notice arrived, so it
may have been a forced one); 51–52 MB live after a GC forced at each step's end. *Again at `-Xmx512m`* (commit `c59a8cda`, GCs matched to steps by their own start time):
500 files 313 and 323 ms (max 682 and 387 ms), 1,000 files 496 and 601 ms, 2,000 files up to 933 and 1,099 ms; a job
of 2,706 files 1.9–2.9 s from the press to Done; no `OutOfMemoryError`, one GC in the steps (60 MB after it, a
2,000-file requalify), 50–51 MB live. The default stays 500 (docs/plans/2026-12-06-disqualify-open-round.md, "As
built: part 3").

**4.2 Out of memory ends the JVM.** Production runs `-XX:+ExitOnOutOfMemoryError` with systemd
`Restart=on-failure` (`conf/systemd/wlxjury.service.d/deployment.conf`): a clean restart beats a
half-broken JVM. Known risk (R198-1, PR review triage on `origin/stack/series-doc`): a job step
that runs out of memory is claimed again after its 60 s lease and crashes again, so the site
restarted about once a minute until the job was cancelled in SQL. *Fixed (run-hardening batch):*
`claim` takes over such a job at most `jobs.maxAttempts` times (5, counted again from a Retry);
the next poll fails it with `job.error.attempts`, so the site restarts at most 5 times. Keep
steps small (4.3) all the same.

**4.3 Chunks bound memory.** A step's memory is its chunk: the distribution step, the insert
batch, the import page and `IN` lists have the sizes of db §1.4, §3.5 and §5.5. A bigger chunk
needs a heap and lock measurement (§4.1, db §5.5).

**4.4 Packets.** A JDBC batch is one packet: it must fit `max_allowed_packet` (production 16 MB;
the tests keep 1 MB so an oversized batch fails there first, `DistributeImagesBatchSpec`; db §3.5).

**4.5 Pool and thread budget.** The connection pool, the dispatchers and the job workers have the
sizes of db §5.5–§5.6; a new pool, dispatcher or worker count is checked against that budget, and
MariaDB's `max_connections` (151) must allow the app's pool. The Gatling setups' and `WritePathStress`'s
`HikariTestPool`s keep the nesting guard off (`refuseNested`, testing §2.4a): a benchmark measures the nested borrows
production allows, it doesn't refuse them.

**4.6 MariaDB memory.** Production: a 256 MiB buffer pool (applied 2026-11-24)
(`bench/cnf/recommended-60-wlxjury.cnf`: concurrent buffer-pool reads 9,843 → 49, MariaDB peak
sampled RSS 268 → 392 MiB, everything else as production; the measurements are in
[history/2026-10-07-prod-like-benchmark.md](../history/2026-10-07-prod-like-benchmark.md)). The
Gatling fixture's container: 512 MiB (§1.2). The test server (`SharedTestDb.forTests`): 64 MiB on
a tmpfs data directory (`size=1g`, so a runaway spec fails with "table is full" instead of filling
the Docker VM), 16 MiB redo log, `MALLOC_ARENA_MAX=2`, no doublewrite, flush at commit off: fast, not durable, never a benchmark. Keep
production's durable flushing (`innodb_flush_log_at_trx_commit=1`).

**4.7 Native memory.** `MALLOC_ARENA_MAX=2` and `-XX:MaxDirectMemorySize=128m` bound what the heap
setting doesn't (glibc arenas, Netty buffers); `-XX:NativeMemoryTracking=summary` on the bench
server shows it. Check RSS on the server after a release that adds a library with native or
direct buffers.
