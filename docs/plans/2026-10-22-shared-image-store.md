# Shared Commons image store for wlxjury and the scalawiki WLX reports (October 2026)

**Goal:** the WLM/WLE statistics engine (`scalawiki-wlx`, "wlx report") and the jury tool keep **one** copy of the contests' Commons file metadata, in the jury's MariaDB, kept current by **one** sync implementation run by **one** scheduler:
1. the report's fetched image info is stored in the DB instead of `csv-cache/*.csv`;
2. the reports run from the DB.

**Status:** investigation and plan only. No code changed. Code read: wlxjury `codex/deployment-procedure` @ `2298f1a` (contains `ukwikidev/background-import` and `ukwikidev/commons-bot-login`); scalawiki `subregion-stat` @ `a19d6d3f` and `daily-server-run` @ `749dc031` (19 commits ahead: cron wrappers `scripts/server/wlx-daily.sh` / `wlx-resync.sh`, `--resync-only`, `--csv-cache-resync-interval`).

**Key fact:** the daily stats run is meant for the **same server as the jury** (wlm.org.ua: `wlx-daily.sh` raises its own OOM score "rather than the jury tool or the database"). So the reports can reach the jury's MariaDB locally, without a tunnel, and two schedulers (cron + `JobScheduler`) already run on one host.

---

## 1. Findings: what overlaps

| Concern | scalawiki-wlx (reports) | wlxjury |
|---|---|---|
| Storage | CSV per campaign-year: `csv-cache/<campaign>-<year>-images.csv`, plus `<campaign>-all-images.csv` with the all-time files that are in no per-year CSV (`ImageCsvExporter` / `ImageCsvImporter`) | MariaDB `images` (one global row per `page_id`), linked to contests through `category` / `category_members` |
| Sources | per-year category (`contest.imagesCategory`), all-time file template (`contest.fileTemplate`), uk.wikipedia-hosted files (`imageQueryWiki`) | the contest's `images` source: a category, template, page or pasted list (`ImportSource`) |
| Change detection | sweep of id + latest revision (`ImageQuery.imageIdsFromCategory` / `imageIdsWithTemplate`), diff by `rev_id` (`ImageDbProvider.syncImageDb`). Only new or changed files are refetched | none: every import fetches the details of **every** file, then compares fields (`ImageService.changedImages`) |
| Deletions / removals | dropped, but only after a sweep that looks complete (≥ 90% of `categoryinfo.files`) | never; and `DELETE FROM images` would cascade to `selection` (V58), so votes would go too |
| Renames | page id is stable; a move adds a revision, so the revid diff catches it | caught only because the title is one of the compared fields |
| Paging / memory | whole set in memory (`DslQuery` follows `continue` to the end), with slim past-year images and a `ValuePool` | one API page per job step (`MwApi`, `CommonsSource`, `FetchingJobHandler`), constant memory |
| Scheduling | cron (`daily-server-run`): `wlx-daily.sh` nightly publishes the reports and syncs the current year; `wlx-resync.sh` weekly runs `--resync-only` over past years (`--csv-cache-resync-interval`). They share a `flock`, run with a 1 GB heap, `nice`/`ionice` | `JobScheduler`: fetch lane, per-kind limits, lease, Cancel/Retry, job UI. No recurring triggers |
| Wikitext parsing | `Image.fromPage`: every monument id, special nomination templates, author (+ `AuthorsMap.renames`), categories by regex | `ImageText.withText`: the first monument id (cut to 100 chars), `{{Information}}` description and raw author |
| Monuments | `MonumentDbProvider` + `csv-cache/<campaign>-monuments.csv`, synced by list-page revid | `monument_list_import` job → `monument` table, no revids |

Volumes (from the local CSV cache): WLM UA ≈ 490k files across the per-year sets (max 46k/year), WLE UA ≈ 140k per-year + 143k template-only extras. That is about **800k files** in all: a modest MariaDB table, but more than fits the jury's 512 MB heap as `Image` objects.

### What the jury schema lacks for the reports

`images` today has: `page_id, contest, title, url, page_url, last_round, width, height, monument_id, description, size INT, author, mime, media_type`.

The reports also read (see `ImageCsvExporter.columns` and `ImageCsvImporter.slim`):
- `upload_date` (the imageinfo timestamp), the uploader;
- **all** monument ids (`monumentIds: Seq`), not only the first;
- Commons categories: ineligibility categories and the interior-images bonus (`keptInSlim`), plus other categories that some reports use;
- special nominations (template names found on the page);
- EXIF `DateTimeOriginal` and camera model (the "taken after deadline" checks);
- `last_revid`, `last_revision_ts` (the change token);
- a "deleted / no longer in the set" state.

Also: `size` is `INT` and `ImageJdbc.fromPage` calls `.toInt`, which overflows for files over 2 GiB (Commons allows 5 GiB videos). It needs `BIGINT` either way.

---

## 2. Target design

```
                 Commons API
                     │  (one page at a time; revid sweep → details only for new/changed)
          ┌──────────▼──────────┐
          │ ImageSetSync         │  scalawiki-wlx (shared algorithm + parsing)
          │  over ImageStore port│
          └──────────┬──────────┘
        runs as      │                      also runnable one-shot from the CLI
  `image_set_sync`   │                      (inline loop, same steps) for dev/bootstrap
  jobs in wlxjury's  │
  JobScheduler       ▼
          ┌──────────────────────────────────────────────┐
          │ MariaDB (wlxjury's): images + image_set +     │
          │ image_set_member + image_monument +           │
          │ image_category + image_nomination             │
          └───────┬───────────────────────────┬──────────┘
                  │ jury: galleries, rounds   │ reports: streamed read → ImageDB
                  ▼                           ▼
              wlxjury UI            scalawiki-wlx CLI (`--images-from-db`)
                                    ReportRunner, unchanged
```

Principles:
- **The jury's DB is the store, and jury's Flyway owns its schema.** Its `images` table is extended, not duplicated, so the tuned gallery and distribution queries keep reading the same table.
- **One writer of Commons data: the sync.** In production it runs in the jury app (it already has the scheduler, the lease, the bot login and the fetch lane). The CLI connects with a **read-only** DB user to run reports. A read-write CLI sync is only for a local DB (dev, bootstrap).
- **Never delete an image row.** Deleted files get `images.deleted_at`; files that leave a set get `image_set_member.removed_at`. Votes are never cascaded away.
- **One parser.** scalawiki's `Image.fromPage` (and the special-nomination templates) is the only wikitext parser. The jury maps scalawiki's `Image` to its own `Image` and keeps its 100-char cut and `{{Information}}` description as a mapping step.
- **Reports stay a CLI process, run by cron as today** (`wlx-daily.sh`, its own 1 GB heap, OOM-killed before the jury). ReportRunner over all-time WLM UA doesn't fit the jury's 512 MB heap. What moves to the jury is the **image sync** (`wlx-resync.sh` and the current-year sync inside `wlx-daily.sh`), not the reports.

### Schema (wlxjury migration V63, all `IF NOT EXISTS`, no data rewrite of existing columns except `size`)

```sql
ALTER TABLE images
  MODIFY size BIGINT NULL,
  ADD COLUMN rev_id      BIGINT       NULL,   -- latest page revision when last synced (change token)
  ADD COLUMN rev_ts      TIMESTAMP(3) NULL,
  ADD COLUMN upload_ts   TIMESTAMP(3) NULL,   -- imageinfo timestamp (scalawiki Image.date)
  ADD COLUMN uploader    VARCHAR(255) NULL,
  ADD COLUMN exif_date   DATETIME     NULL,
  ADD COLUMN camera      VARCHAR(255) NULL,
  ADD COLUMN synced_at   TIMESTAMP(3) NULL,
  ADD COLUMN deleted_at  TIMESTAMP(3) NULL;   -- confirmed missing on Commons

-- A set of files the sync keeps current: generalises `category` (kept as is for the jury's FKs).
ALTER TABLE category
  ADD COLUMN kind   VARCHAR(16) NOT NULL DEFAULT 'category',  -- category | template | page | list
  ADD COLUMN site   VARCHAR(64) NOT NULL DEFAULT 'commons.wikimedia.org',
  ADD COLUMN prune  TINYINT(1)  NOT NULL DEFAULT 0,           -- may the sync mark members removed?
  ADD COLUMN last_complete_sweep_at TIMESTAMP(3) NULL;

ALTER TABLE category_members
  ADD COLUMN seen_by_job BIGINT UNSIGNED NULL,     -- the sweep (job id) that last listed it
  ADD COLUMN removed_at  TIMESTAMP(3)   NULL;

CREATE TABLE image_monument   (page_id BIGINT NOT NULL, ord TINYINT NOT NULL, monument_id VARCHAR(190) NOT NULL,
                               PRIMARY KEY (page_id, ord), KEY (monument_id), FK → images ON DELETE CASCADE);
CREATE TABLE image_category   (page_id BIGINT NOT NULL, category VARCHAR(255) NOT NULL,
                               PRIMARY KEY (page_id, category), KEY (category), FK → images ON DELETE CASCADE);
CREATE TABLE image_nomination (page_id BIGINT NOT NULL, template VARCHAR(255) NOT NULL,
                               PRIMARY KEY (page_id, template), FK → images ON DELETE CASCADE);
```

- `images.monument_id` stays as the first id: the jury and its `selection.monument_id` copy are unchanged.
- `image_category` holds every category from the page text, as `Image.fromPage` reads them today (~10 per file, ~8M rows at 800k files). If that is too much, store only the categories the reports read (`keptInSlim` plus a configured list); decide after measuring Phase 3.
- No wikitext is stored. Re-parsing after a rule change (e.g. the 2026 special nominations, `da8b0b22`) means resetting `rev_id` for the affected set so the next sync refetches it. A compressed `image_text` table can come later if that turns out to be frequent.

### The sync algorithm (`ImageSetSync`, in scalawiki-wlx)

Per set, as a job of steps (cursor in `job.state`):
1. **Sweep step:** list one API page of the set's file ids with their latest revision (generator, `prop=revisions&rvprop=ids|timestamp`, as `imageIdsByGenerator` does today, but one page at a time). In the step's transaction:
   - `SELECT page_id, rev_id FROM images WHERE page_id IN (…)`;
   - new or `rev_id` differs → queued for details (kept in the job state, or fetched right away in the same step: ≤ 500 ids with `apihighlimits`);
   - upsert membership with `seen_by_job = :job`, `removed_at = NULL`.
2. **Detail fetch (fetch lane):** `bot.run(imagesByIds(ids, withMetadata, withMediaType))` + revisions content → `Image.fromPage(fileTemplate, specialNominationTemplates)` → upsert `images` and replace the child rows. If an id comes back `missing`, set `deleted_at`.
3. **Finish:** if the sweep is complete (count ≥ 90% of `categoryinfo.files`, the rule in `sweepLooksComplete`) and `category.prune` is on: members with `seen_by_job <> :job` get `removed_at = now`. Those ids get one `pageids=` check, and missing files get `deleted_at`. Set `last_complete_sweep_at`.

This has the CSV path's semantics (diff by revid, guarded deletes, keep the stale row on a partial refetch) at the jury's memory profile (one page). It also makes the jury's re-imports cheap: details only for the files that changed.

Port (no SQL in the algorithm):
```scala
trait ImageStore {
  def revisions(pageIds: Seq[Long]): Map[Long, Option[Long]]
  def upsert(images: Seq[Image]): Unit                // incl. monuments/categories/nominations
  def markSeen(set: SetId, pageIds: Seq[Long], sweep: Long): Unit
  def markDeleted(pageIds: Seq[Long]): Unit
  def pruneUnseen(set: SetId, sweep: Long): Seq[Long]
}
```
Implementations: `JdbcImageStore` (new module `scalawiki-wlx-store`, ScalikeJDBC, used by the CLI **and** by jury) and an in-memory store for tests. The CSV path stays as it is: it is not ported onto the port.

---

## 3. Phases

Each phase leaves both apps working; the CSV cache stays the default in the CLI until Phase 5.

### Phase 1: scalawiki groundwork (no DB yet)
- `DslQuery.runPage(action, continue): (Seq[Page], Option[Continue])` in scalawiki-core, with the retries that jury's `services.imports.MwApi` has (non-JSON body, 5xx/429, maxlag, timeouts). This is the "later, upstream" item of the background-import plan. Then jury's `MwApi` / `CommonsSource.listFiles` delegate to it.
- `ImageSetSync` + `ImageStore` port + `InMemoryImageStore`; specs: new / changed / unchanged / renamed / deleted / short sweep / partial refetch. Port the sync cases of `StatisticsCsvCacheSpec`.
- Make `Image.fromPage` the documented single parser; add what jury needs (the `{{Information}}` description) as an optional field, so jury can drop `ImageText`.

### Phase 2: jury schema (V63) and the shared store adapter
- V63 as above. Change `ImageJdbc.fromPage` to keep `size` as Long (`Image.size: Option[Long]`).
- New sbt module `scalawiki-wlx-store`: `JdbcImageStore` + the read API (Phase 3). It depends on ScalikeJDBC (align with jury's 4.3.x) and the MariaDB driver, and nothing from Play.
- **Schema contract across the two repos:** the store's specs run against `scalawiki-wlx-store/src/test/resources/store-schema.sql`, a `mysqldump --no-data` of the store tables after jury's migrations. jury gets a spec that dumps its migrated test-container schema for those tables and fails if it differs from the copy in the scalawiki version it depends on. jury stays the only owner of migrations.

### Phase 3: reports read from the DB
- `DbImageSource` in `scalawiki-wlx-store`: `imageDb(contest, year, slim)` streams `images ⋈ image_set_member` for the year's category set (`deleted_at IS NULL AND removed_at IS NULL`), plus the child tables, through `ImageCsvImporter.ValuePool`. In slim mode it selects only the slim columns and categories. The all-time DB is the template set ∪ the per-year sets, as `totalFromCsv` builds it.
- `ImageDbProvider` gets a third mode next to strict-CSV and auto-CSV: `--images-from-db` (+ `--db-url`, `--db-user`, password from an env var). In that mode it never writes CSVs and never syncs (the store is synced by jury). `--dry-run` still works.
- Equivalence check: for WLM UA 2025 and WLE UA 2025, the report output from the CSV and from the DB must be byte-identical (same wiki text, same rating tables). Also measure read time and heap against the CSV path.
- This phase still builds every `ImageDB` in memory. Section 6 removes that for the past years and the all-time set; it can come right after this phase or replace its read path.

### Phase 4: bootstrap the store from the existing CSV caches
- A CLI command `--import-csv-to-db` writes `csv-cache/*.csv` into a DB through `JdbcImageStore` (local DB first, then production through a maintenance window or a dump/restore). This saves refetching ~800k files from Commons. Rows keep their `last_revid`, so the first sync refetches only what changed since the CSV was written.
- The sets are created from the scalawiki `Contest` definitions: one `category` row per campaign-year category and per file template (`kind='template'`, `prune=1`). Existing jury contest categories keep `prune=0` until decided (open question 2).
- uk.wikipedia-hosted files are **not** imported (see open question 1).

### Phase 5: jury runs the sync, on a schedule
- New job kind `image_set_sync` (subject: the set; dedupe key `image_set_sync:<category_id>`), a `FetchingJobHandler` over `ImageSetSync` + `JdbcImageStore`, on the fetch lane with `jobs.concurrency.image_set_sync = 1`.
- `commons_image_import` mode `import` becomes "sync the contest's source set, then link its live members to the contest" (the linking rules of today's `ImageImportHandler.write`). Pasted lists stay as they are (a `kind='list'` set without a sweep).
- **Recurring triggers:** the scheduler has none today. Add a `job_schedule` table (`kind, subject, params, every_seconds, next_at`) or a config list, and a ticker that enqueues due jobs; the unique `active_dedupe_key` already makes double enqueueing harmless across instances. Defaults: current year's sets hourly during the upload window, daily until results; past years and templates weekly.
- UI: a small admin page of sets (last complete sweep, counts, Sync now, last job via `snippets/jobStatus`).
- Then on the server: `wlx-resync.sh` is retired (the weekly past-year schedule replaces it), and `wlx-daily.sh` runs with `--images-from-db` against the local MariaDB (read-only user), with no CSV cache and no Commons image fetches. The CLI defaults to `--images-from-db` when a DB URL is configured; the CSV cache remains for offline and laptop runs.
- **Freshness of the nightly reports:** schedule a current-year sync to finish before the cron run (e.g. 23:00 Kyiv for a 00:00 run). `wlx-daily.sh` checks `category.last_complete_sweep_at` for the year's set and warns, but still publishes, when it is older than a few hours.
- Fallback when the jury is down or not deployed: `--sync-to-db` runs the same `ImageSetSync` steps inline in the CLI. This is safe next to a jury sync, because every write is an idempotent, revid-based upsert. Still, take the set's `image_set_sync` dedupe key by inserting a `job` row, so the two don't duplicate the work.

### Phase 6 (optional): one scheduler for both
- Replace the cron line with a `wlx_report` job kind on the jury's schedule that runs the stats fat jar as a **child process** (its own heap, OOM score kept), with `--images-from-db` and the report flags in `params`, capturing the publish summary into `job.state`. Gains: it chains after the sync job (no time-based guess), and failures, Retry and history show in the jury's job UI instead of cron mail. Publishing keeps the stats bot password (`secrets.env`: edit rights on uk.wikipedia and Commons), separate from the jury's Commons bot.
- Worth it only if the cron setup turns out to be a burden; it is not needed for goals 1 and 2.

### Phase 7 (optional): monuments
The same overlap exists for monument lists: `MonumentDbProvider` with page revids, and jury's `monument_list_import` without them. Extend `monument` with `page`, `page_revid` and `other_params JSON` and apply the same pattern. Kept out of this plan's scope.

---

## 4. Risks and things to check

- **Cascades:** V58's `FK_selection_page_id … ON DELETE CASCADE` means any `DELETE FROM images` destroys votes. The sync must only tombstone. Add a spec that asserts the sync issues no `DELETE` on `images`.
- **Jury queries vs tombstones:** decide where `deleted_at` / `removed_at` must be filtered. Round distribution (`RoundDistributionHandler` reads `category_members`) should skip removed/deleted files. Existing rounds' galleries should keep showing what was voted on. Check each query that joins `category_members` (`CategoryJdbc`, `ImageJdbc`, `RoundDistributionHandler`) against the indexes from the DB performance work.
- **Renames and the local image cache:** a rename changes `url`; `LocalImageCacheService` will download again under the new URL and orphan the old file. That is harmless, but `scripts/image-cache-cleanup.sh` should know about it.
- **Production DB load from report reads:** a full all-time read is ~1M rows on the same host as the jury. It already runs at night under `nice`/`ionice`. Stream it (ScalikeJDBC `foreach` with `fetchSize(Int.MinValue)` for MariaDB streaming) so the DB doesn't buffer it, and check the jury's vote latency during one run. Laptop runs use a dump or an SSH tunnel with the read-only user.
- **Branches:** `daily-server-run` is not merged into `subregion-stat` yet. The scalawiki work here should start from it (or after it is merged), since it changes `ImageDbProvider` (bounded resync, `--resync-only`).
- **Version alignment:** `scalawiki-wlx-store` brings ScalikeJDBC into scalawiki. Keep it in that module only (core/wlx stay DB-free) and on the same version as jury. scalawiki's `-target:jvm-1.8` is fine for ScalikeJDBC 4.3.
- **Commons etiquette:** one sync job at a time against Commons (kind limit 1, serial requests), bot login with `apihighlimits` for 500-id pages.
- **`categoryinfo.files` lag:** it lags by a job-queue cycle; the 10% slack carries over. A set with `prune=0` never removes members.

## 5. Open questions (defaults in bold)

1. uk.wikipedia-hosted contest files live in another page-id space, which clashes with `images.page_id` as the primary key. **For Phase 3 (whole `ImageDB`s read from the DB), keep them out of the store; the CLI fetches them live (a small set), as `resyncTotalCsv` already refetches them each time.** For the SQL reports (section 6) they must be in the DB, because they are part of `totalImageDb` and therefore of `oldImages`, the rating bonuses and "newly pictured". Store them in their own `project_image` table keyed `(site, page_id)`, not in `images`, and have the reports read a `report_image` view that is a `UNION ALL` of the two. That avoids a `(site, page_id)` key in `images`, which would be a large jury change because of the selection FKs.
2. Should the jury's contest sets prune (mark files that left the category as removed)? Today the jury never unlinks. **No (`prune=0`) for jury contest categories; yes for the report's per-year and template sets.**
3. Store all page categories, or only the ones the reports read? **All, unless Phase 3 measurements show the table or the read is too heavy.**
4. Should the sync also run for years and campaigns that no jury contest exists for (e.g. WLM UA 2012–2019)? **Yes: the sets come from scalawiki's `Contest` definitions, not from `contest_jury`.**

---

## 6. Running the reports as SQL queries, without loading all images

**Question:** can the reports run as SQL queries instead of reading every image into memory?
**Answer:** yes for everything that reads past years or the all-time set. That is the part that costs memory: about 750k of the ~800k images, which is why the server run needs `-Xmx1g` and "regional stat alone measured ~400 MB live". The **current year** (≤ 46k images) is better kept in memory as full `Image`s, because its reports print galleries of titles and run the rating per image. Formatting stays in Scala; only the data access changes.

Reports analysed: every step of `wlx-daily.sh` (`--regional-stat --regional-details --special-nominations --authors-stat --most-popular-monuments --wrong-ids --missing-ids`, plus the always-on `RecentlyTaken`), on `daily-server-run` @ `749dc031`.

### 6.1 What each report reads from the past years and the all-time set

| Report (class) | All-time / past-year data it uses | As SQL |
|---|---|---|
| Regional statistics table (`MonumentsPicturedByRegion.monumentsPicturedTable`, `regionData`) | per year × region: distinct monument ids (`idsByRegion`), image count (`imagesByRegion`); all-time distinct ids per region; per-year id sets for the totals | `GROUP BY year, region` → `COUNT(DISTINCT monument_id), COUNT(*)`; one row per year and region (~14 × 27) |
| "Newly pictured" column and galleries (`oldImagesMonumentIds`) | set of monument ids pictured in the template set outside the current year (all ids of a file, not only the first) | `SELECT DISTINCT monument_id … WHERE page_id NOT IN current year` (≤ ~100k short strings); or only the current year's ids that are *not* in it (an anti-join that returns a few thousand) |
| Charts (`regionalStatImages`, `intersectionDiagram`) | per-year id sets (counts per region, and overlaps between years) | per-year × region counts as above; the overlap diagram needs the per-year id sets (`SELECT DISTINCT year, monument_id`, ≤ ~300k pairs), or the overlap counts computed in SQL |
| Raion/hromada breakdown (`RegionalCommunityBreakdown`) | `totalImageDb.containsId`: the set of monuments ever pictured | the same distinct-id set; the KATOTTH resolution is monument-side and stays in Scala |
| Authors contributed (`AuthorsStat.authorsContributedTable`) | per year × region and all-time × region: distinct named authors | `GROUP BY year, region` → `COUNT(DISTINCT account)` with blanks excluded |
| Author lists per region (`authorsContributedPerRegion`) | all-time distinct authors per region | `SELECT DISTINCT region, account` |
| Account lookup (`ContestStat.authors`, `AuthorsStat.accounts`) | every author name, all years | `SELECT DISTINCT author`; keep the result in an `author_account(author, account)` table instead of the cache file, and group by `COALESCE(account, author)` |
| Most photographed (`MostPopularMonuments`) | all-time per monument: image count, distinct authors; top 100 overall, top 5 per region | `GROUP BY monument_id` + `ROW_NUMBER() OVER (PARTITION BY region ORDER BY authors DESC)` (MariaDB ≥ 10.2); returns ~370 rows |
| Number of objects pictured by uploader + rating (`AuthorMonuments`, `Rater` and the bonuses) | `oldImages` (template set minus the current year), grouped by monument: distinct authors (`NumberOfAuthorsBonus`), images per place (`NumberOfImagesInPlaceBonus` via `PerPlaceStat`), interior images, photos before a date (`OldPhotosBonus`); "was this monument pictured by this author before" (`sameAuthorZeroBonus`, the "Existing / New for author" columns); `oldIds` | per monument: `COUNT(DISTINCT account), COUNT(*), SUM(interior), SUM(taken < :date)` (one row per monument pictured before). For the per-author check only the current year's (author, monument) pairs matter: join a temporary table of those pairs (≤ ~40k) against the old images |
| Previous-years gallery in the author pages (`galleryByRegionAndId`, `--previous-years-gallery`, off in the daily run) | old images of one author | per author: `SELECT title, monument_id … WHERE account = ?` |
| Images with bad / missing ids, every year (`ImageIdProblems`) | per year: titles of the files whose ids match no monument or that have no id, minus nomination files (`matchesFile`: nomination template or video) and "Obviously ineligible" | a filter query per year that returns only the problem files (titles), against a temporary table of the known ids (monument ids + nomination ids + nomination prefixes) |
| Special nominations (`SpecialNominations`) | `oldMonumentIds`: ids pictured outside the current year (here matched **by title**, elsewhere by page id) | the distinct-id set above |
| Fill lists, all years (`ImageFiller.bestImage`, not in the daily run) | the best image per monument over all years (`size + width*height`) | `ROW_NUMBER() OVER (PARTITION BY monument_id ORDER BY size + width*height DESC)` → one title per monument |

Everything here reduces to a few aggregates **keyed by monument, region, author or year**. Their results have tens of thousands of rows at most, against ~750k images with titles, categories and URLs.

### 6.2 What the queries need from the schema (beyond section 2)

- **Eligibility in SQL.** `ImageDB.sansIneligible` drops files whose first monument id isn't in the lists (`withCorrectIds`) and files that are ineligible: EXIF date after `latestAllowedPictured` unless the file has the year's interior nomination; in the year's "Ineligible submissions …" category; below `minMpx`; outside `--recently-taken-files` when that is given. These are all expressible as a `WHERE` with parameters, using `image_category`, `image_nomination`, `exif_date`, `width*height`. The known monument ids and the recently-taken file list go into **temporary tables** that the CLI loads from its in-memory `MonumentDB` (~100k ids, one batch insert per run).
- **Region as a stored column.** `Monument.getRegionId` falls back to the id's second segment. Compute it in Scala at write time into `image_monument.region_id`, plus the dash-less id for the KOATUU sub-region prefix lookups (`idsByRegion("1234")`), so that SQL and Scala can't disagree.
- **First id vs all ids.** `ImageGrouping.byMonument` and every `_by…` grouping use the **first** id (`monumentId`). `oldImagesMonumentIds`, `SpecialNominations` and `ImageIdProblems` use **all** ids (`monumentIds`). Queries pick `ord = 0` or all rows to match. This is the most likely source of equivalence differences.
- **Authors under current accounts.** `ContestStat.withAccounts` maps renamed authors to their current account before any report runs. Keep that mapping in `author_account` and group by `COALESCE(aa.account, i.author)` everywhere. Store authors already normalised by `Image.fromPage` (`AuthorsMap.renames`, `userName`).
- **uk.wikipedia files** in the template set (`project_image` and the `report_image` view, see open question 1).
- **Indexes:** `image_set_member (category_id, page_id)`, `image_monument (monument_id)` and `(region_id, monument_id)`, `image_category (category)`, `images (author)`. At ~800k files each aggregate scans one set's membership and joins by primary key, so I expect seconds, not minutes, on the server's MariaDB. To be measured (6.5).

### 6.3 Code shape

- A read model that the reports depend on instead of the past-year and all-time `ImageDB`s:
  ```scala
  trait ContestImageStats {
    def perYearRegion: Seq[YearRegionCounts]            // ids, images, authors per (year, region)
    def picturedIdsByYear: Map[Int, Set[String]]        // the charts' overlap diagram
    def picturedIdsAllTime: Set[String]
    def picturedOutsideCurrentYear: Set[String]         // oldImagesMonumentIds
    def authorsByRegion: Map[String, Seq[String]]
    def mostPopular(top: Int, topPerRegion: Int): MostPopular
    def oldMonumentStats: Map[String, OldMonumentStats] // authors, images, interior, old photos
    def pairsPicturedBefore(pairs: Set[(String, String)]): Set[(String, String)]
    def idProblems(year: Int, knownIds: Set[String]): IdProblems
  }
  ```
  - `InMemoryContestImageStats(stat: ContestStat)` implements it over today's `ImageDB`s. The CSV path and the existing specs keep working, and it is the oracle for the equivalence tests.
  - `SqlContestImageStats(session, sets, params)` lives in `scalawiki-wlx-store`.
- `ContestStat` keeps `currentYearImageDb` (full images, from the DB or CSV). `totalImageDb` and `dbsByYear` become optional and are loaded only by the reports that still need them (fill lists, `--export-images-csv`).
- The raters take an `OldImagesStats` (the per-monument aggregates + the pairs check) instead of reading `stat.oldImages`. The formulas (`RateRanges`, region base rates, `sameAuthorZeroBonus`) don't change. `NumberOfImagesInPlaceBonus` sums images per place in Scala from the per-monument counts and `MonumentDB.placeByMonumentId`. That data is monument-side and stays in memory: one `MonumentDB` per run, a fraction of the image data.
- Port the reports one at a time, each with an equivalence spec (6.4), in order of memory saved: rating inputs (`AuthorMonuments`), regional stat (`MonumentsPicturedByRegion` + `AuthorsStat` + community breakdown), most popular, id problems, the special nominations' `oldMonumentIds`.

### 6.4 Equivalence testing

- Load one campaign's CSV cache (all years, incl. the all-images CSV) into MariaDB in a Testcontainer through `JdbcImageStore`. Run each ported report with both implementations and compare the wiki text byte for byte.
- Tables need deterministic ordering: `topN` sorts only by count today, so ties may come out in a different order. Add a tie-breaker in Scala first so both implementations agree.
- Specific cases: a file with two monument ids; a renamed author; a blank author; an ineligible file of each kind; a uk.wiki file; a special-nomination id prefix (`88`, `93`, …); a file in two years' categories.

### 6.5 Expected gain, to be measured

- **Heap:** today's daily run holds every year as (slim) `Image`s. With SQL it holds the current year (~40k full images), the `MonumentDB` and aggregates of at most ~100k–300k small entries. I expect it to fit well under the current 1 GB. Measure with the run's `Memory:` line (`MemoryStats`), as the server script suggests.
- **Time:** the all-years CSV parse (or Phase 3's full DB read) is replaced by ~10 aggregate queries. Time each one on a production-sized copy, and once at night next to the jury's vote traffic (`nice` doesn't apply to MariaDB's own threads).
- **Consistency:** run all of a report run's queries in one `REPEATABLE READ` transaction, so a sync committing meanwhile can't make one report's tables disagree with each other.

### 6.6 Limits

- **Current-year reports stay in memory.** Galleries, RecentlyTaken, the special-nomination galleries and the per-author pages list titles, and the rating runs per (author, monument) pair. That is ≤ 46k images, which is cheap. Moving them to SQL would save little and add a lot of query code.
- **Exact semantics:** the in-memory code has quirks that SQL must reproduce, or that must be fixed on purpose: first id vs all ids; title- vs page-id-based "old" in `SpecialNominations`; `topN` without a tie-breaker; `named()` dropping blank authors; `idsByRegion` on dash-less KOATUU prefixes. Each one fixed changes the published output, so note it in the commit.
- **Monuments** stay in memory (`MonumentDB`, KATOTTH resolution, places). Phase 7 could move them to SQL too, but they are not the memory problem.
