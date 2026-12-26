# One gallery of our own tiles: replacing Unite Gallery (plan, 2026-11-19)

**Status (2026-12-23):** started 2026-12-23 (the maintainer's choice). G-0 is done: its
measurements are in §9, with proposals for the maintainer. G-1a is next, once
`fix/image-cache-writes` has merged (§5). **All questions (Q1–Q26) and the one-criterion rule are
decided by the maintainer** (2026-11-19 to 2026-11-23); the decisions are applied in the sections
they affect and listed in §8. The plan was checked against master on 2026-12-23 (revision history);
what that check found was decided by the maintainer on 2026-12-23: §8, "Decided after the 2026-12-23 check" (C1–C3).

This plan carries out option C of the
[gallery investigation](../investigations/2026-11-04-gallery-keep-or-replace.md) ("our own
tiles"), which the maintainer chose on 2026-11-04 for "later". It also weighs lightGallery 3
(§2), at the maintainer's request.

**Revision history:**

- **2026-11-19:** three independent reviews and the first decisions (Q1–Q4, one gallery for every
  view). They produced keyset continuation for chunks, JSON refusals for chunks, the engines'
  real `srcset` choice, a cache cleanup that fails closed, ratio classes instead of a
  script-set ratio, and the two size schemes.
- **2026-11-23:** the maintainer's answers to Q5–Q25, the one-criterion rule (decided
  2026-11-20) and the review fixes applied: the Pages / Continuous choice, window-sized batches,
  a screen profile and prefetch of the large sizes, a switch that reuses cached images, the
  caption-aware tile width.
- **2026-12-23:** checked against master (40205f7f) before G-0, no decided question reopened.
  §1's file and line references were brought up to date. Five facts changed the plan:
  - the by-rate grid and the comments report already load lazily with sizes (#150);
  - the thumbnail cache shares one download and one decode per file and caps widths at 3840
    (#552);
  - `/thumb_urls` is gone (#303), so its G-1a items are dropped;
  - the round review is now Matching files, a tab of the round's frame with its own routes and
    its pager in the tools row;
  - `SelectionQuery.keyed` already leaves out `groupWithDetails` lists.
  Also added: the order after `fix/image-cache-writes` and the parallel-tests plan's
  `image-cache-split`, scoped spec bases for new specs, the by-rate cut divider, the Modern Web
  Guidance rule and the browser floor. Three questions for the maintainer are listed in §8.
- **2026-12-23 (G-0):** step G-0's measurements, in Chromium and Firefox on the fixture server, as
  §9 "Measured". WebKit was not measured. Its proposals (Q12, Q24, the cap, the switch's cost)
  are for the maintainer; §1–§8 are unchanged except for pointers to §9.
- **2026-12-23 (decided):** the maintainer accepted §9.8's six proposals (§9.8).

Written from the code at the 26.11.13.1 hotfix and checked against master on 2026-12-23. Nothing
was run for it: no sbt, fixture server, browser or Docker. Where a fact needs a browser, it is a
measurement step (§5, G-0), not a claim.

**Builds on, does not reopen:**

- The patch inventory and tests of the vendored gallery: [docs/vendor/unitegallery.md](../vendor/unitegallery.md).
- The galleries' authorization: `GalleryService.viewerRounds`, `refusal`, `pausedFor`, `viewAs`
  and the comments-report rule, all in `GalleryController.gallery` (CLAUDE.md "Own votes").
- The image proxy and the local image cache ("Download images locally"):
  `ImageProxyController`, `LocalImageCacheService`, `Global.thumbnailWidths`.
- The large view's Back-to-gallery link and Esc key (`RoundList.atUrl`), the vote endpoint
  `selectWS` with its CSRF header, and the by-rate stars (`tile-votes.js addListStars`).
- The maintainer's earlier layout decisions: chips at the tile's lower left on gallery tiles
  (2026-11-15), and in the by-rate list with the rank under the thumbnail, not on it
  (2026-11-16).
- UI practices U2 and U11 (docs/ui/practices.md §9), secure-coding §5 (CSP exceptions),
  dependencies §1 and §6.
- **The sticky top bar** (merged, #128): on the gallery and list pages the bar stays at the top
  from 576 px wide. `topbar.js` sets `--wlx-topbar-height` and `--wlx-sticky-height` on the root.
  `--wlx-sticky-height` is the bar's height, plus the round tools row's on a round's tab that has
  one, such as Matching files (UI §3.6). It feeds the root's `scroll-padding-top`. This plan uses
  those variables (§3.7); it does not change the bar.
- **Front-end rules added since the plan was written:**
  - every step that changes a template, a script or CSS consults the Modern Web Guidance skill
    first (CLAUDE.md, "Front-end work as an agent") and ends its PR with the skill's note;
  - the browser floor is Chrome 109 and Firefox 115 (UI §6.1a). The CSS and script features this
    plan uses are within it: `aspect-ratio`, `max()`, `display: contents`, `:focus-visible`,
    `loading="lazy"`, IntersectionObserver and `DOMParser`.

## Contents

- [Goals and non-goals](#goals-and-non-goals)
- [1. What exists today](#1-what-exists-today)
- [2. Option A (own tiles) and option B (lightGallery 3)](#2-option-a-own-tiles-and-option-b-lightgallery-3)
- [3. Design](#3-design)
- [4. Server and API changes](#4-server-and-api-changes)
- [5. Steps: small reviewable PRs, in order](#5-steps-small-reviewable-prs-in-order)
- [6. Test plan](#6-test-plan)
- [7. Risks](#7-risks)
- [8. Questions and decisions](#8-questions-and-decisions)
- [9. Measured (G-0, 2026-12-23)](#9-measured-g-0-2026-12-23)

## Goals and non-goals

**Goals**

1. **One gallery.** One Twirl partial, one stylesheet section and one script module serve
   every gallery:
   - the binary galleries;
   - the rated galleries and every by-rate list;
   - the contest files;
   - the round review.
   Where the views differ, the tile has options: vote controls, tally, caption, chips' place.
2. **Tiles show as they load.** Each tile appears as soon as its own thumbnail arrives. A slow or
   failed thumbnail never hides the others. Off-screen thumbnails load only when needed
   (`loading="lazy"`), and every tile has its size before its image arrives (no layout shift).
3. **Sharp thumbnails, never enlarged** (Q3, decided). Each image gets a `srcset`/`sizes` (a
   list of sizes, from which the browser picks the one its screen and zoom need), all served
   from this server's cache.
   - Rows keep their height: 200 px, growing to at most 247 px to fill a full row.
   - A short row (the last, or the only one) stays short.
   - Each contest uses one of two size schemes (Q4, decided): Wikimedia's standard widths for
     new or re-downloaded contests' caches, today's widths for existing caches.
4. **Pages or continuous loading, the person's choice** (Q16, Q18, Q20, decided). The view menu
   offers **Pages** (the default: the pager, as today) and **Continuous** (the next files load
   as the person scrolls, in server-rendered batches of one screen, Q15). Either way votes cast
   on the page never make the list skip files. In Continuous the URL follows the scroll, so Back
   from the large view returns to the same place. Without script, the pager still works.
5. **Position** (Q26, decided). Back and Esc from the large view scroll to the file only when it
   is out of view, by master's `file-anchor.js`, as the by-rate gallery and the comments report
   do today, and the returned-to tile is marked (outline and label). No jump button.
6. **Everything the tiles and the by-rate list do now**, plus a keyboard path: the tile is a
   real link, focusable, opens with Enter and opens in a new tab.
7. **Justified rows**, in CSS (flex-wrap and each file's aspect ratio). No new jQuery code.
   Unite Gallery's four files, its patch tests and its notice are removed at the end, and so is
   the by-rate grid's old markup.

**Non-goals**

- No lightbox or quick preview (Q2, decided). A tile opens the large view, where jurors vote
  with the keyboard, read comments and see the file's details.
- **The comments report stays its own layout** (§3.11): it is a list of comments with their
  thumbnails, not a gallery. It shares the tile's image (`srcset`, lazy loading) and the
  last-viewed mark. The file list stays a table.
- **No forced migration of existing caches.** A contest keeps its current thumbnail widths until
  its images are downloaded again (§3.5). Thumbnails of files deleted on Commons are never
  deleted (Q5–Q7).
- No image straight from `upload.wikimedia.org` in a tile (Q3): its thumbnails and the file itself
  come through this server's cache. The large view's main image keeps its direct Wikimedia URLs, as
  today.
- No windowing (removing far tiles from the page) in the first build; a later spike compares a
  windowing library with our own (G-5b, Q18).
- The large view does not change, apart from its thumbnail bar's widths per scheme.
- The sticky top bar (already merged, #128).
- Removing `'unsafe-inline'` from `style-src` is prepared here, as its own last step (§3.10).

## 1. What exists today

### 1.1 Two galleries

| Gallery | Pages | Template | Built by |
|---|---|---|---|
| **Unite Gallery** (vendored, patched) | A **binary** round's gallery (a juror's own, one juror's as organizers see it, all jurors' with the tally); the contest's files; the round review (Matching files' In and Deleted tabs) | `gallery.scala.html`, `contestFiles.scala.html` | `GalleryController.scala:304-310` (`GalleryView.Gallery if round.isBinary`), `contestFiles` `:690-731`; `RoundReviewController.files` (`:104`, renders `contestFiles` at `:341`) |
| **The by-rate grid** (ours, server-rendered) | A **rated** round's gallery and every by-rate list, binary or rated | `galleryByRate.scala.html` | `GalleryController.scala:373-405` (`GalleryView.Gallery`, on a rated round, falls through to it) |

**The round review is now Matching files** (the round tabs frame, design D step 4).
- **Where:** `/admin/rounds/:id/files`, a tab of the round's frame, with its own file large view at
  `/admin/rounds/:id/files/file/:pageId` (`RoundReviewController.file`).
- **Tabs:** In and Deleted are galleries (`contestFiles` inside the frame). Disqualified and the
  lines tab are lists, not galleries (`noGallery`).
- **Its place menu and pager** are in the round tools row under the tabs (`round/tools`,
  `nav#round-tools`), not in the top bar. The contest files page keeps them in the top bar.

**Unite Gallery pages.** Both templates write one `<img>` per file inside
`<div id="gallery" style="display:none;">` (`gallery.scala.html:42`,
`contestFiles.scala.html:47`):

- the caption as escaped HTML in `alt`;
- `data-*` for the size, the vote, the large-view URL, the tally, the comments and the deleted
  mark.

`snippets/galleryScripts.scala.html` loads `unitegallery.js` (564 KB), `ug-theme-tiles.js`, two
stylesheets and `gallery-init.js`, which starts the tiles theme (`gallery-init.js:23-45`: rows
200 px high, 5 px apart). The binary gallery's `<img>` has a `srcset` (heights 375 and 500); the
contest files' has only `src`.

**The by-rate grid** (`galleryByRate.scala.html:136-164`).

- **Boxes.** `<li class="gallerybox" id="@file.pageId">` boxes of a fixed 300 × 250, holding:
  - a link around the cropped image (`img.cropped`, `main.css:527-534`);
  - under it, the rank line (`showRateGalery`, `:31-61`): the rank, a rated round's stars and
    rate text (the juror's own stars clickable, `tile-votes.js addListStars`, raty), a criteria
    round's averages, and the chips (tally or vote, vote time, comments; `rankChips` and its
    helpers, `:72-84`).
- **The hint.** "A changed rate keeps its place until reload" (`.wlx-byrate-hint`).
- **No group headings.** By-rate shows each file's rank in its own line; it has no headings
  per rate.
- **The cut divider** (the round form's cut picker, #237). A rating view opened at `?cut=N#cut`
  shows `<li class="wlx-cut-divider" data-file-anchor="cut">` after file N, and `file-anchor.js`
  scrolls to it. The pager's links carry `cut`.
- **A one-criterion round's name** is shown once above the list (`.wlx-single-criterion`,
  `:102-108`). The 2026-11-20 decision moves it to the round menu (§3.1, G-1b).
- **Already lazy, with sizes** (F1–F3, #150).
  - From the fifth image on, the images have `loading="lazy"`; all have `decoding="async"`.
  - `width`/`height` come from `Global.thumbBox`.
  - `src` and a `1.5x`/`2x` `srcset` of the box.

The tile stars of patch T1 (`data-stars`, `addStars` on a `.ug-tile`) are not reachable:
`views.TileStars.round` is `None` for a binary round, and `gallery.scala.html` is rendered only
for binary rounds. Rated rounds' stars live in the by-rate list. The T1 path is dropped (Q21,
decided).

The comments report (`commentsReport.scala.html:189-196`) is a list of `<article>` rows: a
thumbnail, the title, then the file's comments. Its thumbnails are lazy, with the file's own
`width`/`height` for the ratio. Its page has 20 files (`RoundList.CommentsPageSize`). It is a list
of comments, not a gallery (§3.11). The file list is a table.

### 1.2 How thumbnails are built

- `Global.resizeTo(image, gallerySizeY)` (`Global.scala:66-69`): the thumbnail 250 px **high**,
  at whatever width that gives the file. It is a path on this server,
  `/wikipedia/commons/thumb/...`, served by `ImageProxyController.serve` (`conf/routes:14`).
- The proxy serves only the widths in `LocalImageCacheService.servedWidths`
  (`LocalImageCacheService.scala:834-837`):
  - `Global.thumbnailWidths` (`Global.scala:40-44`, the boxes `thumbnailBoxes` `:25-33`):
    heights 250, 375 and 500 for the binary gallery, the 300 × 250 box and its multiples for the
    by-rate grid and the comments report, and 150 × 120 for the large view's thumbnail bar;
  - plus the large view's fallback (`Global.largeFallbackPx`).
  - **No width is wider than 3840** (#552): `Global.thumbnailPx` caps each width at
    `maxThumbnailPx`, Wikimedia's widest step. A panorama shown wider than that is scaled up by
    the browser, and the proxy answers a wider request with 404 (`MaxAllowedPx`).

  Any other width is redirected (302) to the nearest served one
  (`ImageProxyController.scala:120-122`, `atServedWidth` `:142-150`).
- **A miss** fetches the nearest **Wikimedia standard width** at or above the target
  (`Global.wikimediaSteps` = 20, 40, 60, 120, 250, 330, 500, 960, 1280, 1920, 3840;
  `Global.scala:121`) and scales it down here. It caches every target size of that file on the
  way, largest first, each scaled from the one before (`fetchAndCacheAll` `:143-194`, `source`
  `:517-529`, `saveResized` and `cascadeScale` `:678-765`).
  - **Concurrent misses on one file share one download and one decode** (#552). A `Flight` per
    Wikimedia URL is kept in `inFlight` (`:98-114`). Misses on different files are not shared:
    each fetches on its own.
  - A 429 from Wikimedia is retried (`downloadWithRetry` `:608-646`, `retryDelay` `:657-669`).
    It waits for `Retry-After` when the answer has one, else 2^n seconds (capped at 300), plus up
    to 30 % jitter. It gives up after `wlxjury.thumbs.max-attempts` (default 3).
  - A file replaced on Commons (`FileCheck.Changed`) has all its cached sizes deleted
    (`evict`, `:213-219`), so the new version's are fetched.
  - An in-flight PR, `fix/image-cache-writes`, changes `saveResized` and `evict`; G-1a builds on
    it (§5).
- "Download images locally" fills the same widths ahead of time, per contest or per round
  (`startDownload`, `startDownloadForRound`, `:340-375`). It runs in memory: its progress is in a
  map, not in a `job` row, and it does not survive a restart.
- **The cache is shared.** It has one directory per Commons file (`localFile`, `:558-569`),
  whatever contests the file is in. An in-memory registry holds the paths of the cached files
  (`registry` `:97`, `initRegistry` `:221-236`).
- **The cleanup.** It runs at start-up (`unusedSizesCleanedUp`, `:767-773`). When the global
  `.cache-sizes` marker differs from `cachedSizes` (`:244-252`: `Global.thumbnailBoxes` and
  `max3840`), `cleanUpUnusedSizes` (`:259-292`) deletes the cached files of other widths
  (`unusedFiles`, `:302-316`).
  - `unusedFiles` reads the widest file of each directory and recomputes the used widths from
    its dimensions, capped at its width (`ImageUtil.resizeTo(w, h, y)` takes `min(…, w)`). That
    is right while the widest file follows the current widths.
  - Since #552 it also deletes every file wider than 3840: a panorama's, cached before the cap.
  - Nothing protects the thumbnails of **files deleted on Commons**, which cannot be fetched
    again (`Global.cachedSrcSet`, `largestCachedThumbnail`, `Global.scala:91-107`).
- **`largestCachedWidth`** (`Global.scala:105-107`) is the widest **listed** width below the
  file's own, not the widest on disk. A deleted file's large view uses it
  (`large/contestFile.scala.html:92`, `:120`, `:126`).
- **`/thumb_urls` is gone** (#303, 2026-12-03): thumbnails come through the proxy. No external
  list of widths is left to keep per scheme.
- The binary gallery's `srcset` offers heights 375 (1.5x) and 500 (2x)
  (`gallery.scala.html:52`). The by-rate grid's, the comments report's and the thumbnail bar's
  offer the box at 1.5x and 2x (`Global.srcSet`). `Global.thumbBox` gives the box's `width` and
  `height` attributes.

### 1.3 Why tiles show late, or not at all

Read from the code; step G-0 confirms it in a browser.

1. **The gallery waits for every thumbnail.** The justified type hides all tiles
   (`objTiles.fadeTo(0,0)`) and shows them only when `checkImagesLoaded` has counted every image
   as loaded or failed (`unitegallery.js:9416-9424`, `:2126-2180`). The slowest thumbnail of the
   page decides when the first one shows. An uncached thumbnail goes proxy → Wikimedia → scale
   here. With Wikimedia's 429 backoff, that can take seconds, sometimes tens of seconds.
2. **"No images at all":**
   - **A thumbnail that never settles.** A request that stays pending (a stalled fetch on the
     server, a proxy waiting on Wikimedia's backoff) never fires `load` or `error`, so the
     counter never completes, and the page stays blank. There is no timeout.
   - **A script error before the layout.** `#gallery` starts as `display:none` and only the
     library shows it (`unitegallery.js:19571-19573`). If the library fails to load or throws,
     the files stay hidden, with no fallback. P5 (jQuery 3's `.load`) was one such error, on
     every gallery page, until 2026-10.
   - **A session that lapsed.** The proxy answers 401 to every thumbnail
     (`ImageProxyController.scala:51-62`). Every tile then turns into P6's grey failed box, which
     looks like "no images".
3. **All files at once.** Every `<img>` of the page is in the HTML with its `src`, inside a
   hidden container. The browser fetches them all at once, and the page also builds and runs the
   unused lightbox (`ug-theme-tiles.js:122`, `:169`).
4. **Double downloads (to confirm).** The theme builds its own `<img src=urlThumb>` for each tile,
   without `srcset` (`unitegallery.js:10648`). The template's `<img>` with `srcset` is only
   parsed and then removed (`clearInitData`, `:19772-19775`). On a HiDPI screen the browser may
   fetch the hidden image's 2x candidate **and** the tile's 1x `src`, and it shows the 1x one.

### 1.4 Why thumbnails are blurry

1. **The visible tile never gets a `srcset`** (§1.3 item 4). It always shows the 250 px-high
   thumbnail, whatever the screen's pixel ratio or zoom.
2. **Rows stretch, the last one too.** The library splits the files into
   `ceil(total width / gallery width)` rows and scales every row, the last included, to the
   gallery's width (`unitegallery.js:9230-9270`). With three files on a 1,900 px screen, the one
   row is about 470 px high, made from 250 px thumbnails: "blurry with few images".
3. **Zoom.** Zooming raises the device pixel ratio. A `srcset` would let the browser pick a
   larger file, but the tile has none.

### 1.5 Paging and position

- **Page sizes.** The galleries and by-rate take `Pager.pageSize = 15` (`Pager.scala:31`), through
  `RoundList.pageSizeOf` (`RoundList.scala:1049-1052`, `RoundList.pageSize` `:370`). The file list
  takes its own size (`FileListPageSize`), the comments report 20. The contest files and Matching
  files take the `Pager` default.
- **Where the pager is.** On the galleries and the contest files it is in the navbar
  (`pagerNav`), showing "46–60 of 5,712" with first, previous, next, last and a page box. On
  Matching files it is in the round tools row (§1.1).
- **Pages are read by `OFFSET`** (`RoundList.files`, `RoundList.scala:488-489`).
- **One read per action.** Each gallery action reads everything inside one `tx.read`, then draws
  the page (`GalleryController.listGeneric` `:134-160`, the explicit-sessions plan).
- **Placing a file by key:**
  - A juror's list can be placed by key: `SelectionQuery.keyed`, `orderKey` and `countBefore`
    (`ImageDbNew.scala:386-410`), used by `RoundList.position` and `around`
    (`RoundList.scala:564-603`).
  - `orderKey` reads a file's order values **as they are now**. After a vote those are the new
    values, which move the file in every order except file order.
  - A binary juror gallery has four orders: file order, by rate, latest vote and oldest vote
    (`ListOrder`, `RoundList.scala:107-138`). The last two sort on `UnratedLast` and `VoteTime`.
  - `keyed` is `userId.isDefined && roundId.isDefined && !grouped && !groupWithDetails &&
    order.nonEmpty && !monumentJoin` (`ImageDbNew.scala:389-390`). It is false for lists that
    need the monument table: several regions, or a sub-region (`monumentJoin`, `:570`).
- **Back to the gallery:**
  - The large view's button (`large/navigationButtons.scala.html:80`) and its Esc key
    (`large/fileKeyboardNav.scala.html:9`) both go to `RoundList.atUrl(pageId)`
    (`RoundList.scala:828-836`), which already ends in `#file-<pageId>`.
  - `listAtId` / `byRateAt` / `commentsAt` redirect to the page holding the file, with
    `#file-<pageId>` (`RoundList.fileFragment` `:1010`, `GalleryController.scala:225-232`).
  - The contest files' large view links its page (`ContestFilesView.listUrl`,
    `large/contestFile.scala.html:45`, `:51`). From Matching files' Disqualified tab it links that
    tab (`back=dq`).
- **What the fragment does:**
  - In the binary gallery, nothing: unitegallery's tiles have no `id`.
  - In the by-rate grid and the comments report, the element carries `data-file-anchor="<pageId>"`
    (and still `id="@file.pageId"`). The fragment `#file-<pageId>` matches no id, so the browser
    does not jump. `file-anchor.js` scrolls the file to the middle of the window only if it is
    not wholly in view (not on a reload or Back/Forward). It leaves room for the sticky bar above
    the file (`--wlx-file-anchor-offset` and the root's `scroll-padding-top`), and scrolls
    instantly, not smoothly (UI §3.6). It also scrolls to the cut divider (`#cut`). Without
    script the page opens at its top. The tiles reuse it (§3.7, Q26).

### 1.6 What the galleries do

| Feature | Today | In the shared tile |
|---|---|---|
| Opens the file's large view (keeps filter and order) | Unite: T3, a click handler on a `div`; by-rate: a link | `<a href>` holding the image (works without script, middle-click, Ctrl+click, Enter) |
| Binary vote ✓ / ✗, toggles, pressed state, Enter/Space | P11, T4, T5, `tile-votes.js addVote/vote` | Option `votes = thumbs`: server-rendered `<button aria-pressed>`, the same `vote()` |
| A rated round's own stars, worst mark, rate text | by-rate: `addListStars` (raty) in the rank line | Option `votes = stars`: the same stars in the caption; a one-criterion round's gallery shows them like any rated round (§3.1) |
| Rank, a criteria round's averages | by-rate rank line | Option `caption = rank`: the same line under the image |
| Organizers' tally | Unite: T2, P9, `addTally`; by-rate: `binaryTally(chip = true)` | Option `tally`: the server-rendered chip |
| One juror's vote, read-only; vote time; comments | Unite: `addVoteMark`, `addVoteTime`, `addComments`; by-rate: `snippets.voteChip`, `commentChip` | The server-rendered chips, in either place (option `chips`) |
| "A changed rate keeps its place" hint | by-rate | Kept, on lists with own stars |
| Deleted on Commons: red frame, badge to Commons | P7, P8, P9 | Server-rendered; the badge beside the link, not inside it; it links to the file's Commons page, with a second "request undeletion" link (Q7, §3.4) |
| Failed thumbnail: grey box, keeps its size | P6, `main.css:643-657`, `:777-790`; the by-rate grid has none (U9) | Box from `width`/`height`; `wlx-thumb-failed` from an `error` listener |
| Hover overlay, icons shown | upstream `UGTileDesign` | CSS `:hover` / `:focus-within`; always shown where `(hover: none)` |
| Zoom icon (decorative) | P11/upstream | Dropped (Q17): G-3 mock-ups try bigger Yes/No vote areas instead |
| Conflict-of-interest line (`data-coi`) | `contestFiles.scala.html:57-62` | Visually hidden text in the link, and the line seen under the image, hidden from screen readers (as built in G-2: no `title`, which screen readers said again as the link's description) |
| Video mark | by-rate (`snippets.videoMark`) | Kept in the link |
| Keyboard | Unite: only the thumbs focus, invisibly (U11); by-rate: the link | Link and buttons focus, visible focus ring |
| The cut divider (`?cut=N#cut`, #237) | by-rate: `li.wlx-cut-divider` after file N, `data-file-anchor="cut"` | Kept after file N's tile, on a line of its own across the rows, with its `data-file-anchor`; its look in G-1b's screenshots |

## 2. Option A (own tiles) and option B (lightGallery 3)

**Decided by the maintainer, 2026-11-19: A, our own tiles** (Q1). The comparison is kept for
the record. Facts read on 2026-11-19 from lightGallery's documentation, its npm entry and the
3.0.0 sources on unpkg (`lightgallery.umd.js`, `plugins/justified/lg-justified.umd.js`).
Nothing was installed.

- **Version and age.** 3.0.0, released 2026-10-09 after a week of betas; no patch since. The 2.x
  line ran 2021–2025.
- **License.** `(GPL-3.0-only OR LicenseRef-Commercial)`.
  - With no key, the default test key applies and a warning is logged.
  - An empty key logs an error.
  - The documentation's "free key for open-source projects by email" is unverified.
- **Size.** 18.6 KB gzipped core, 2.4 KB justified plugin, no dependencies.
- **Justified plugin.**
  - It reads ratios from `data-lg-size` or `width`/`height` and lays out at once.
  - With `justifiedReveal: 'image'`, tiles show one by one as their images load.
  - It places tiles through the CSSOM (allowed by our CSP) and writes `sizes`.
  - It relays out all tiles on `refresh()`.
  - It lays out non-dynamic galleries only, and keeps thumbnails hidden until laid out.
- **Core.**
  - `openGalleryOnItemClick` binds every trigger's click with `preventDefault()` and opens the
    lightbox. `lgBeforeOpen` can't cancel it, and only `dynamic` mode, which has no grid, skips
    it.
  - Its lightbox sets `style` attributes, which a strict `style-src` refuses.
- **Virtualization** covers the lightbox only. **Infinite scroll** is not built in.

**Why A:**

1. The tile's click belongs to lightGallery's lightbox, with no way to cancel it, and tiles must
   open the voting page.
2. Its layout needs script; ours is CSS.
3. It is GPL-3.0-only and needs a key, or a console warning.
4. It is a brand-new major, five weeks old with no patch release.

The row maths it would add is what flex-wrap does in CSS.

## 3. Design

### 3.1 One tile, with options

**One partial, `snippets/galleryTile.scala.html`**, renders a file's tile for every gallery.

- **Inside a page:** `snippets/galleryTiles.scala.html` wraps the tiles in a section (§3.6).
- **Who uses them:**
  - `gallery.scala.html` (binary galleries);
  - `galleryByRate.scala.html` (rated galleries and by-rate lists), rewritten around it;
  - `contestFiles.scala.html` (contest files and round review);
  - the chunk responses.
- **The options:** one Scala value, `views.TileOptions`, built per page. It is computed by the
  controllers from what they already compute today: `GalleryTiles.jury`, `TileStars.round`,
  `list.aggregateBinary`, `GalleryTiles.viewVotes`, `list.ranked`, `list.showsVoteTimes`.

| Option | Values | Binary gallery | Rated gallery / by-rate | Contest files, round review |
|---|---|---|---|---|
| `votes` | `thumbs` / `stars` / `none` | `thumbs` for a juror's own active round, else `none` | `stars` for a juror's own active rated round, one-criterion rounds included (a multi-criteria round shows averages only, `none`), else `none` | `none` |
| `tally` | on / off | on for all jurors' votes (`aggregateBinary`) | on for a binary round's by-rate of all jurors | off |
| `caption` | `none` / `rank` | `none` | `rank`: the rank (ranked lists), stars or rate text, criteria averages | `none` |
| `chips` | `overlay` / `caption` | `overlay` (lower left on the image, the 2026-11-15 decision) | `caption` (in the rank line, the 2026-11-16 decision) | `overlay` |
| `layout` | `rows` | `rows` | `rows` (one look everywhere, Q14) | `rows` |

**One-criterion rounds** (decided 2026-11-20): the gallery shows stars like any rated round
(`votes = stars`). The criterion's name is shown in the top bar's round menu, next to the round
name, never on a tile and never above the tiles. A multi-criteria round keeps showing averages
only on its tiles. `TileStars.round` and the by-rate stars already accept a
one-criterion round (`Round.singleCriterion`). G-1b keeps that in the tile, adds the criterion's
name to the menu, and removes the name shown above the by-rate list today (`.wlx-single-criterion`,
§1.1). The large view keeps its name above its stars (it does not change, non-goals).
**As built (G-1b's second PR, `gallery-one-criterion`, #616, 2026-12-25):** the name ("Rate: …",
`criteria.single`) is the bar's item right after the round's menu, or after the round's name for a
juror of one round, who has no round menu (`navbar` `roundCriterion`, `.wlx-round-criterion`), on
every page whose bar shows the round; `NavbarFacts.criterion` reads it (`RoundCriterion.ofRound`,
in the navbar's one read) for a round of at most one criterion whose name or menu the bar shows,
whether the page read the criteria or not. A long name (the catalogue's, up to 255 characters) is
cut with an ellipsis and whole in its `title`, as the round menu's current round (`wlx-truncate`).
Not in the round menu's items, nor on its button: the button is the shared dropdown's, cut short
for a long round name.

**As built (G-2, `gallery-contest-files`, #620, 2026-12-25):** the partial is the tile's shell for every gallery,
`snippets/galleryTile(file: views.TileFile, index)(caption)`: the link, its image, the video mark, a conflict of
interest's text and the deleted file's marks, with the caption as content. A round's lists give
`snippets/tileRankLine` (the rank line moved out of the partial unchanged, its options `TileOptions`) and build the
file's facts with `TileFile.ofRound`; the contest's files and Matching files give no caption and build them with
`TileFile.ofContest` (`votes = none`, no tally, no options needed), a deleted file's image from its widths on disk
(`TileImage.deleted`). `TileOptions` stays the caption's options, so no template is forked. A deleted file's
badges lie on its image's lower edge; where they are taller than the image (a narrow portrait, whose badges wrap) the
tile grows below it, never above, and they lie over a video's mark (from the review).

Sketch of a tile (attribute order and class names are for the PR):

```html
<div class="wlx-tile wlx-r-130" data-page-id="123" data-round-id="7" data-rate="1"
     data-w="4000" data-h="3000" [data-deleted …]>
  <a class="wlx-tile-link" href="/large/…">
    <!-- standard scheme (§3.5); the current scheme lists 333w, 500w, 666w -->
    <img src="…/330px-…" srcset="…/250px-… 250w, …/330px-… 330w, …/500px-… 500w, …/960px-… 960w"
         sizes="329px" width="266" height="200" loading="lazy" decoding="async" alt="File title">
  </a>
  <span class="visually-hidden" id="tile-title-123">File title</span>
  <div class="wlx-tile-votes">        <!-- votes = thumbs -->
    <button type="button" class="… wlx-vote-btn-select" aria-pressed="true" aria-label="Selected"
            aria-describedby="tile-title-123">…</button>
    <button type="button" class="… wlx-vote-btn-reject" aria-pressed="false" aria-label="Rejected"
            aria-describedby="tile-title-123">…</button>
  </div>
  <div class="wlx-tile-foot"><div class="wlx-tile-chips">…</div></div>   <!-- chips = overlay -->
  <div class="wlx-tile-caption rank-line wlx-byrate-line">…</div>          <!-- caption = rank: rank, stars, chips -->
  <a class="wlx-deleted-label badge …" href="https://commons…" target="_blank" rel="noopener">Deleted on Commons 2026-…</a>
  <a class="wlx-undelete-link" href="https://commons…/Commons:Undeletion_requests" target="_blank" rel="noopener">Request undeletion</a>
</div>
```

- **The link holds the image**, so the tile works before scripts, opens in a new tab, and Enter
  opens it.
  - `alt` is the file's title as text (Twirl escapes it once), with "Video:" before a video's,
    as by-rate does today.
  - The double-escaped caption HTML that Unite Gallery needed in `alt` and `data-description`
    goes away, and with it register items N8, N14 and N15.
- **Buttons, the caption's stars, the deleted badge and the undeletion link are siblings of the
  link**, never inside it (interactive content can't nest in `<a>`). A deleted file's tile has
  two links: the badge to the file's Commons page, where the reason is visible, and "Request
  undeletion" to Commons:Undeletion requests (Q7).
- **Bigger vote areas** (Q17): instead of a zoom or magnifier on the tile, G-3's mock-ups try
  larger Yes/No vote areas on binary tiles. Nothing beyond mock-ups is decided.
- **The vote buttons keep their names** "Selected" / "Rejected", which the browser tests and UI
  checks find them by. `aria-describedby` points at the file's title, so a screen reader says
  which file a button votes on.
- **The caption** is today's rank line (`showRateGalery` and `rankChips`), moved from
  `galleryByRate.scala.html:31-84` into the partial unchanged, with the same CSS classes
  (`.rank-line`, `.wlx-byrate-line`, `.wlx-byrate-stars`), so `addListStars` and the by-rate
  styles keep working.
- **Chips are always server-rendered** with the existing snippets (`snippets.voteChip`,
  `snippets.commentChip`, `binaryTally(…, chip = true)`). `tile-votes.js` only updates them
  after a vote.
- **`width`/`height`** are the displayed size at the base row height (200 px × aspect ratio),
  or the file's own size for a file less than 247 px high (`wlx-tile-small`, §3.2; 200 before
  G-1b's review). A file with
  no stored size gets 4:3, as P6 does.
- **The ratio class** `wlx-r-NNN` (§3.2) is computed by the server from the stored size.
- **No `id` equal to the page id** on any element (`tile-title-<id>` is prefixed). The tile
  carries `data-page-id` and `data-file-anchor` (§3.7).

### 3.2 One layout: justified rows, never enlarged (Q3, decided)

**Each tile's aspect ratio is a server-rendered class.** The class `wlx-r-NNN` gives the ratio
in steps of 0.05, from 0.30 to 4.00 (75 classes, written once in `main.css`, for example
`.wlx-r-130 { --r: 1.30; }`).

- The server **rounds the file's width ÷ height down** to the step, so the tile is never wider
  in proportion than the file. The image then fills it with `object-fit: cover`, losing at
  most one step's sliver at the sides (under 4 % for a 4:3 file).
- **Files taller than 0.30** (narrower ratio) take 0.30 with `object-fit: contain`: grey beside
  the image, never enlarged.
- **Files wider than 4.00** take 4.00, cropped at the sides.
- **No script and no style attribute set the layout.** The page is laid out correctly before
  any script runs, with no reflow when scripts start, and the CSP needs nothing. (An earlier
  draft set `--r` from script, which reflowed the page and left the layout wrong without
  script.)

```css
.wlx-tiles { display: flex; flex-wrap: wrap; gap: 5px; }
.wlx-tiles::after { content: ""; flex-grow: 1000000; }      /* a short row keeps its height */
.wlx-tile { flex: var(--r) 1 max(calc(var(--r) * 200px), var(--wlx-caption-min, 0px));
            max-width: max(calc(var(--r) * 247px), var(--wlx-caption-min, 0px));
            position: relative; }   /* no overflow: hidden, so no info line is clipped */
.wlx-tile-link img { display: block; aspect-ratio: var(--r); object-fit: cover; height: auto;
                     width: calc(100% - max(0px, var(--wlx-caption-min, 0px) - var(--r) * 200px));
                     max-width: calc(var(--r) * 247px); margin-inline: auto; }
.wlx-tile-small .wlx-tile-link img { width: auto; max-width: 100%; aspect-ratio: auto; }
```

**How the rows behave:**

- **Rows keep their height.** A tile grows in proportion to `--r` from a 200 px-high basis, so
  all tiles in a row reach the same height, and a full row fills the width.
- **Growth is capped at 247 px high** through the tile's `max-width`. A row that would need
  more ends a little short of the right edge.
- **A short row stays short.** The last row, or the only one on a page with few files, keeps its
  200 px height (the `::after` filler) and is not stretched to the page width. That ends §1.4
  item 2.
- **Never enlarged:**
  - `sizes` (§3.4) is the widest the image can be shown, the file's exact aspect × 247. Since
    the class rounds the ratio down, the tile is never wider than that.
  - **A file smaller than the row** (less than 247 px high, the tallest row, as built in G-1b:
    #615's review found a 400 × 200 file enlarged to 494 × 247 in a full row when only files
    under 200 px were small) gets `wlx-tile-small`. Its `width` and `height` attributes are the
    file's own size, and the image is shown at that size at most, smaller in a lower row,
    centred in its box (the tile's link, `aspect-ratio: var(--r)`) with grey around it, never
    larger than the file itself.
  - **A panorama wider than the page** shrinks to the page width, smaller, never larger.
- **Why 247:**
  - The common 4:3 file is then at most 329 px wide, so at 1x it lands on Wikimedia's 330 px
    width in the standard scheme.
  - The current scheme's widths stay at least 1x, 1.5x and 2x of `sizes`, despite
    `ImageUtil.resizeTo`'s truncation (§3.4).

**Info lines wider than the image** (Q14, decided). One look everywhere, with this rule: when a
tile's info line (the by-rate caption with its stars and rate text, or the chips) is wider than
its image, as for narrow or portrait files, the tile gets more width and spacing.

- **Tile width = max(image width, the info's minimum width).** The image stays at the width it
  would have had without the info (the `width: calc(…)` above), centred, with grey beside it. No
  image is widened, so the images in a row keep one height. The info is never overlapped or
  clipped: only the image is cropped (by `object-fit`, as always), never the tile or its info.
- **The caption's minimum width**, `--wlx-caption-min`, is a class per star count, in CSS: enough
  for the stars, the worst-mark button and the rate text (about 13rem for 10 stars). The chips'
  minimum is set the same way, from the widest chip set the tile can show.
- Tiles in a row take the row's tallest caption height (flex `stretch`), so captions line up.
- G-1b checks the row heights and the narrow-portrait case in its screenshots.

**Looks change:** the binary galleries' last rows and crops, and the by-rate list, from equal
boxes to rows. The screenshots change (R1).

**Why one layout and not the 300 × 250 box for by-rate** (Q14, decided: no view keeps another
look):

- The box crops every file to 6:5 (`img.cropped`). Rows show whole files, as the binary gallery
  does, and the no-stretch rule keeps them sharp.
- The box's merits were equal cells for comparing ranks by eye and room for the caption; the
  info's minimum width keeps the room, and each tile shows its rank.

### 3.3 Lazy loading

- **`loading="lazy"` and `decoding="async"`** on every thumbnail. The first chunk's first 8 are
  `loading="eager"`. No script is needed for lazy loading. (The by-rate grid loads its first 4
  eagerly since #150. G-0 (c) shows how many tiles the first screen holds.)
- **No layout shift.** `width`/`height` and the ratio class give each tile its box before the
  image arrives, shown in the page's grey in both colour modes.
- **Failed thumbnail:**
  - One `error` listener on the container in the capture phase (`error` doesn't bubble) adds
    `wlx-thumb-failed`. At start-up the script also marks images that already failed
    (`complete && naturalWidth === 0`).
  - The box keeps its size.
  - There are no inline `onerror` attributes, which would need `'unsafe-inline'` in
    `script-src`.
- **No "wait for all" and no hidden container.**
  - A stalled thumbnail delays only its own tile.
  - A script error leaves working tiles, laid out, and the pager.
  - A lapsed session shows grey boxes as now. The chunk requests (§3.6) then get a JSON 401,
    and the page says to sign in again.

### 3.4 Sharp images

**Decided (Q3):**

- a tile is never shown larger than its thumbnail (§3.2);
- the tiles' **markup** lists only this server's proxy URLs, never `upload.wikimedia.org`, the file
  itself included: what a tile shows is cached by this server (maintainer, 2026-12-25; the file itself
  through the proxy at its own width since `own-file-cache`, #623);
- which widths a page lists depends on its contest's size scheme (§3.5).

**What Q3 doesn't change: the proxy's redirects.** A miss it can't fill, or a failed fetch,
is still answered with a redirect to Wikimedia (`ImageProxyController` `wikimedia` /
`onWikimedia`, 303). For that one request the browser then loads from `upload.wikimedia.org`,
as today.

**Where sizes are fetched.** The browser never asks Wikimedia for a tile size. The server
fetches from Wikimedia, through the proxy and at its throttled rate, and caches what it fetched:
the 500 px source (or the file's own width when narrower) on a first miss or a prefetch, a
960 or 1280 px size only for a juror whose screen needs it (§3.5, "Screen profile"), and the file
itself at its own width where a tile shows it (`LocalImageCacheService.ownWidth`), on its first
request, not prefetched. The one exception is the proxy's redirect above.

**Candidates**, width descriptors through the proxy:

- **Current scheme:** the file's three cached tile widths, `image.resizeTo(250)`,
  `resizeTo(375)` and `resizeTo(500)`, exactly what `Global.thumbnailWidths` lists (truncated,
  as `ImageUtil.resizeTo` does). A 4000 × 3000 file: 333w, 500w, 666w.
- **Standard scheme:** 250, 330, 500 and 960, **plus 1280 for files wider than 1.9:1**. Without
  it, a panorama's `sizes` (up to 4.00 × 247 = 988) would pass the widest candidate even at
  DPR 1, and the file would be enlarged. The same 4000 × 3000 file: 250w, 330w, 500w, 960w.
- **In both schemes:**
  - Only widths below the file's own are listed.
  - A file narrower than the smallest candidate keeps today's `src` (the file itself, through the
    proxy at its own width since #623, `Global.fileItself`) and no `srcset`; so does one where no listed width reaches `sizes` (as built in G-1b, from #615's
    review: a 300 × 150 file in the standard scheme listed only 250w, which the browser enlarged
    to 300).
  - A file of unknown width (0) gets `src` only, with no `srcset` or `sizes`, as
    `Global.resizeTo` gives it now.
  - **The file itself as the widest candidate** (as built in G-1b, from #615's review), at its own
    width, through the proxy, which caches it (since #623): where the file is narrower than the scheme's narrowest width of at least twice `sizes`,
    a DPR-2 screen would otherwise take a thumbnail narrower than it needs and enlarge it (a 400 ×
    300 file: 333w, or 250w and 330w, for a 329 px tile), where the old 1.5x/2x `srcset` took the
    file. Never for a file only thumbnails show (`thumbnailOnly`), and never wider than that width
    (`Global.ownCandidate`). Nothing above forbade it: the rule "below the file's own" is about the
    thumbnails, and a file narrower than the smallest candidate has the file as its `src` already.
  - A file with a width but no height (`LocalImageCacheService.servedWidths` lists such files) has
    the unknown size's 4:3 tile and fits its image into the 300 × 250 gallery box, whose widths the
    server serves for it, instead of asking for its full width (from #615's review).

**`sizes` = exactly `ImageUtil.resizeTo(width, height, 247)` px**, the widest the image can be
shown (§3.2). For a `wlx-tile-small` file, `sizes` is the file's own width. The browser divides
each candidate's width by `sizes` to get its density, but **the engines choose differently**:

- **Firefox** takes the candidate with the smallest density at least the screen's pixel ratio
  (DPR), or the widest there is.
- **Chromium** was expected, from its source, to take the next lower candidate above DPR 1 when the DPR is below
  the geometric mean of the two densities around it. **Measured (§9.5): it doesn't.** Chromium 156 chose as
  Firefox 157 did in all 56 cases, so the soft DPR-2 tiles once expected here (a 4:3 file's 500w, a 3:4 file's
  330w) don't occur (Q12 moot, §9.8; corrected in G-1b). The browser tests assert this one rule in both
  engines (`gallery-tiles.spec.js`).
- **WebKit** was not measured (§9.8 item 6); its browser test asserts the same rule, and fails if WebKit
  differs.

**4:3 file, `sizes` = 329** (both engines):

| Screen | Current scheme | Standard scheme |
|---|---|---|
| DPR 1 (needs 329) | 333w (1.01x) | 330w (1.003x) |
| DPR 1.5 (494) | 500w (1.52x) | 500w (1.52x) |
| DPR 2 (658) | 666w (2.02x) | 960w (2.92x) |
| Phone, DPR 3 (987) | 666w, the widest (2.02x) | 960w, the widest (2.92x) |

**3:4 file, `sizes` = 185**, standard scheme at DPR 2: 500w (2.70x).

**The trade-off (Q12): moot.** It was that Chromium would show DPR-2 tiles in the standard scheme slightly soft,
since no standard width lies between 500 and 960. The engines take the next wider one instead; what remains is
the standard scheme's overshoot (below, and §9.5's bytes per screen). The current scheme's widths sit at 1x, 1.5x
and 2x.

**Clean densities in the current scheme.** Its widths come out just above 1x, 1.5x and 2x for
every aspect ratio, because `trunc(a × 250) ≥ trunc(a × 247)`, and so on. A rounded-up `sizes`
(334 for a 333 px thumbnail) would put them just under, and the engines would take the next
candidate.

**Overshoot in the standard scheme.** The ladder is fixed (250, 330, 500, 960), so in Firefox a
tile gets between 1x and about 1.9x the pixels it needs (a 3:2 file, `sizes` 370, takes 500w at
DPR 1). 247 makes the most common ratio, 4:3, land on 330 at 1x and 500 at 1.5x. G-0 (e)
measures the bytes per page in both schemes and all three engines.

**Zoom.** Chromium and Firefox choose again on page zoom, up to the widest candidate. Whether
WebKit does is G-0 (e).

**Files deleted on Commons (Q5–Q7, decided).** Their `srcset` lists **the widths actually on
disk**, of either scheme or any older one (Q5: show whatever is on disk). These thumbnails are
never removed (Q6: no switch and no cleanup removes them; the cleanup fails closed, §3.5) and
never fetched from Wikimedia (Q7).

- The controller lists the directories of the page's deleted files (`Files.list`, a few
  directories per page; the "deleted" tab has at most a page of them) and passes the widths to
  the template. There is no in-memory index; the 512 MB production heap is left alone.
- **The proxy serves any width that is on disk**, before its `servedWidths` redirect, so a
  listed width is always answered with its file.
- Never the original upload URL (`resizeToPx` returns it when a width reaches the file's own;
  the file is gone) and never a Wikimedia URL.
- With no width on disk, the box shows as failed, as now.
- **The deleted mark** links to the file's Commons page, to see why it was deleted, and a second
  link, "Request undeletion", leads to Commons:Undeletion requests (Q7).

**The comments report's thumbnails** (§3.11) use the same image partial with their 300 × 250 box's
widths; `sizes` follows main.css: at most 200 × 200 px beside the text, and on a phone (below 576 px)
the column's width at most 240 px high, `(max-width: 575.98px) 320px, 200px` for a 4:3 file (`100vw`
for one as wide as a phone's window; as built in G-1b, from #615's review: it was 300 px):

- **current scheme:** the box's cached widths at 1x, 1.5x and 2x;
- **standard scheme:** 250/330/500/960.

### 3.5 Two size schemes (Q4, decided 2026-11-19)

**The two schemes:**

- **Current** (`legacy`): today's widths, `Global.thumbnailBoxes`.
  - Heights 250/375/500 at any width for the tiles.
  - The 300 × 250 box and its 1.5x and 2x for the comments report (and the by-rate grid until
    G-1b).
  - The 150 × 120 box and multiples for the large view's thumbnail bar.
  - All are truncated by aspect ratio, so they differ per file.
- **Standard** (`standard`): Wikimedia's widths (`Global.wikimediaSteps`), the same for every
  file and view: **250, 330, 500 and 960, plus 1280 for files wider than 1.9:1**, below the
  file's own width.
  - The thumbnail bar takes 250 at 1x (150 px shown) and 330 at 2x.
  - To fill 250, 330 and 500, the cache fetches one Wikimedia width, 500, and **scales the
    smaller ones down here**, as `fetchAndCacheAll` does today. Only that fetch hits Wikimedia's
    own thumbnail cache at a standard width.
  - 960 and 1280 are fetched and stored when first requested (Q11).

**Where the scheme lives: a column on the contest**, `contest_jury.thumb_sizes`, `legacy` or
`standard`.

- **Migration:** the next free number when G-1a merges (no number is named here; other plans
  have reserved the numbers just above the last merged one). G-1a adds its reservation to the
  roadmap's migration list ("Next free").
- **Reading it.** The `ContestJury` case class is not widened: that would touch
  `api/JsonFormat`, `ApiSpec` and every constructor. Instead:
  - a small read `ContestJuryJdbc.thumbSizes(contestId)` and `setThumbSizes`. Both take the
    caller's session (`implicit session: DBSession`, with no default), and the action reads
    through them inside its one read (explicit sessions, the maintainer's rule of 2026-12-19);
  - behind them, an in-memory map contestId → scheme, refreshed after a minute and cleared for a
    contest when its scheme flips.
  The galleries, the large views and the contest files page all read through it, so a page
  costs at most one tiny query a minute per contest. `LargeViewController` reads the contest row
  today only for a monument filter's regions (`:299`).
- **Defaults.**
  - Existing contests get `legacy`.
  - **New contests are created as `legacy` until G-3 and as `standard` from G-3 on** (Q10).
    Between G-1a and G-3 the binary galleries still render through Unite Gallery, with one
    `src` per tile and no `srcset`, which has no defined mapping to the standard widths.
- **It is per contest, not per cache directory.** A directory belongs to a Commons file shared by
  every contest the file is in (§1.2). A file in a `legacy` contest and in a `standard` one
  simply holds both sets.

**How the views pick widths.**

- Every page that shows thumbnails knows its contest: the round's for the galleries, the comments
  report and the large view, and the page's own for contest files and Matching files. (Built in #594
  for all of them but the round-source preview, whose 120-high thumbnails stay legacy.)
- It passes the contest's scheme (from the map above) to the URL helpers, new in `Global`:
  `tileSrcSet(image, scheme)`, `boxSrcSet(image, scheme)` and `stripSrcSet(image, scheme)`.
- (`/thumb_urls`, which the plan had following the scheme, was removed in #303.)

**How the proxy and the cache serve each scheme.** A proxy URL names a file and a width, not a
contest.

- **Served widths** (`servedWidths`) become the union: the current scheme's widths, the standard
  widths and the large view's fallback. Before that check comes **any width on disk**, which is
  served as it is (§3.4).
- **On a miss**, `fetchAndCacheAll` fills one set:
  - **the current set if the width is one of the file's current widths**, checked first;
  - otherwise the standard set, if it is a standard width.
  Several widths are in both: 250, or 500, which is a 4:3 file's height-375 width and a 1:1
  file's height-500 width. Checking the file's current widths first keeps a `legacy` contest's
  misses from filling the standard set.
- **The 960 and 1280 px files are stored on demand** (Q11, decided): a contest's full download
  or switch does not fetch them for every file. They are fetched for the jurors whose screens
  need them (below), and any remaining miss fetches once through the proxy and is cached.
  Filling 250, 330 and 500 needs one Wikimedia width, 500, and scales the smaller two here.
- **`localSourceFile` scales from any cached width at least as wide as the target, in either
  scheme**, read from the registry, not only from the target set's own widths. So filling the
  second set for a file never fetches from Wikimedia again when a wide enough file is on disk.
  Only a width wider than everything cached needs a fetch.
- **"Download images locally" never switches the scheme** (Q8, decided). A run, for the whole
  contest or for a round (`startDownloadForRound`), fills the files that are missing **at the
  contest's current sizes**, whichever scheme that is.

**Screen profile and prefetch** (decided 2026-11-23). Only standard contests list 960 and 1280.

- **A coarse profile per account**: a density class (1x, 2x or 3x) and a rough width bucket (for
  example phone, laptop, large). It is not a fingerprint: two values, no exact sizes. The script
  reports it when it changes; it is stored in a small table (a Flyway migration, numbered the
  next free one at merge).
- **When files are distributed to a juror with a known profile** (a new round, a top-up, "Add a
  juror", "Distribute new files"), the distribution job queues a **paced prefetch** of the sizes
  that profile needs for that juror's files, at `wlxjury.thumbs.rate-per-second`.
  - The jobs that give a juror files are `JobHandler` kinds: `round_distribution` (a new round, a
    top-up, "Distribute new files") and `round_rebalance` ("Add a juror"). The Jurors and voting
    form's `round_membership` apply may be one too. G-1a lists them all from the code and hooks
    each.
- **A juror without a profile:** the prefetch is queued on the first visit, once the profile is
  reported.
- **Any miss left** is fetched once through the proxy and cached.
- **As built (G-1a PR 6b, #607, with its review's fixes):**
  - One `thumb_prefetch` job per round at a time, under the round's key: a request while the
    round's job is queued and not started adds nothing (its steps read the round's jurors and
    their profiles afresh); one while it is under way marks it to cover its rounds again from the
    start at its end (`rescan`), since the new files may be before its cursor. So a round has at
    most one job, never two streams beside each other.
  - Each step covers the round's jurors who can vote there now (active, the account not deleted,
    a jury member of its contest) with a profile: a juror removed or paused meanwhile is left
    out; a round no longer open is skipped; a contest back at the legacy sizes ends the job.
  - A switch to the standard sizes queues, as its flip's follow-up, one job over the contest's
    open rounds (under the contest's key): the profiles stored while the contest was legacy, and
    the distributions that ended then, queued none.
  - The widths: the standard set at 1x, with 960 from a pixel ratio above 1.5, and 1280 for a
    panorama (wider than 1.9:1) at any ratio, as the standard set has it. Density 2 and 3 take
    the same widths, so a profile that changes only between them queues nothing.
  - A step waits for the shared fill lane for at most its 10 minutes, then fills nothing and is
    tried again; its 10 minutes for the fill itself count from when it took the lane. So a
    prefetch ahead at Wikimedia's 429s doesn't fail a switch, nor the reverse. Each such wait is
    logged (`thumb_lane_wait`, the job's id), and six in a row (about an hour) fail the job with
    `job.error.thumbs.lane`, so a lane blocked by a fill that never ends shows instead of looping;
    a step that fills counts them from 0 again.
  - Known and accepted (the re-review of #607): a pass with no file given to a profiled juror
    still pages the whole round, 50 files a step (bounded: one job per round plus one rescan; a
    wider window for steps without such files is a possible later optimisation); a round stopped
    during a step is skipped for good, and starting it again queues nothing (a miss fills); a
    contest-key job (after a switch) and a round-key job can cover one round one after the other
    (cost only, the second finds the files cached); the rescan spec doesn't drive a request between
    a step's fetch and its write (the write reads the locked row, which keeps `rescan`, and the
    cursor check leaves `rescan` out: correct by reading).
  - Writers not hooked: a requalify (`round_conflicts`), `DeletedFiles.restoreVotes` and an
    account join give jurors files back without a prefetch; the next page view's misses fill
    them, as any miss. An add's Retry that gave again from the start (its count of files given
    reset) queues it, as every add does.

**The switch** (Q8, Q9, Q10 and the 2026-11-23 decision):

- **New contests** start in `standard` once G-3 has shipped (Q10, below).
- **An existing contest switches only by its own admin button, "Switch to standard sizes"**,
  separate from "Download images locally". The run **scales the standard sizes from cached
  images that are wide enough** and downloads only the files that have no wide-enough source;
  there is no full re-download. Scaled thumbnails differ slightly from the ones Wikimedia makes;
  at these sizes the difference is small. The run asks for the standard set explicitly (the
  current-set-first rule of a miss does not apply to it; a test covers it). The column flips to
  `standard` when the run **completes**.
  - "Completes" means the download stream ends. Per-file errors are counted, as today, but
    don't stop it.
  - An interrupted run or a server restart during it means no flip; the contest stays as it
    was. (Built in G-1a's PR 5 as a `job` row, C1: a restart resumes the job at its cursor; a Cancel
    or a failure flips nothing.)
  - Today "Download images locally" runs in memory, not as a `job` row (§1.2). db §5.5a says long
    work is a job, with a lease, Cancel and Retry, and resumes after a restart. The switch and the
    prefetch follow that rule: both run as `job` rows (§8, C1, decided 2026-12-23).
- **What the switch costs, told before it starts:** the number of files that need a download
  (the rest is scaled here) and the extra disk. **Unmeasured until G-0 (f):** the plan had
  assumed about an hour per 40,000 images and about 6 GB for 38k files, which holds only if all
  were downloaded and all 960 px sizes stored. The button shows the counts. Measured on the
  fixture (§9.6): 17,275 of 38,370 files need a download, and the standard set is about 4.0 GB.
  - The admins' guide's advice to download before a round opens says the same for a `legacy`
    contest.
- **Races are harmless.** The proxy serves both schemes' widths at all times, so a page rendered
  just before the flip and its thumbnails fetched after it, or the other way round, are always
  answered.
- **Never automatic**, not even when a cache is empty: checking that means a registry scan over
  every file of the contest, and a running contest's cache is rarely empty.
- **No way back in the UI.** Root can set the column; both sets stay on disk, so it works at
  once.

**Cleanup, redone so that no scheme deletes another's files, failing closed:**

- **The marker.** `.cache-sizes` becomes a versioned description of both schemes,
  `v2 legacy=<thumbnailBoxes> standard=250,330,500,960,1280`. The first start after deploy sees
  a new marker and runs the cleanup once.
- **Deleted files first, or nothing.** The run starts by reading the files deleted on Commons
  from the database and skips their directories entirely. **If that read fails, there is no
  cleanup and no marker is written**, so it runs again at the next start.
- **`unusedFiles`, per directory:**
  - It keeps any standard width.
  - It keeps any width matching the current scheme's widths, computed from the **aspect ratio
    only** (the widest file's height-to-width ratio, with the existing tolerance), never capped
    at the widest file's width. The old rule would have treated a directory holding only 330
    and 500 standard files as an original 500 px wide.
  - **It never deletes a directory's widest file**, whatever its width.
  - It deletes only widths in neither scheme, which today means none.
  - **Widths wider than 3840.** Since #552 the cleanup deletes them: a panorama's, cached before
    the cap. Production's next start after #552 does that once, before v2 exists. v2 keeps the
    rule, but "never the widest" would keep a directory's widest file even if it is wider than
    3840. Decided 2026-12-23 (§8, C2): a file wider than 3840 is deleted when the directory holds a narrower one; a directory
    whose only copy is wider keeps it.
- **Why "never the widest":** a file can be deleted on Commons without being marked yet.
  `deleted_at` (V63) is set only after a failed fetch and the check that follows. Its only copy
  may be a single odd-sized file, and keeping the widest file of every directory keeps that
  copy.
- **The current scheme's files of a contest that switched stay on disk** while any contest uses
  the current sizes (Q13, decided). Another contest may still use them, and a directory doesn't
  know its contests. Once none does, removing them is a separate ops step, decided then.
- **Deleted files' thumbnails are never removed** by the switch or the cleanup (Q6, decided).

**`largestCachedWidth` and a deleted file's large view**, in both schemes:

- **Today** it is the widest **listed** width below the file's own (`Global.scala:105-107`), not
  necessarily on disk. Once the standard widths are listed, a 3:4 deleted file would get 500,
  while its directory holds only the current scheme's 375, and its large view would break
  (`large/contestFile.scala.html:120-126`).
- **It becomes the widest width on disk**, from a `Files.list` of the file's directory (one
  directory, in that view).
- `largestCachedThumbnail`, `largestCachedWidth` and `cachedSrcSet` move from `Global` to
  `LocalImageCacheService`. Their only caller, the contest file's large view
  (`large/contestFile.scala.html:92`, `:120`, `:126`), gets the values from its controller.

**The large view's thumbnail bar** uses the contest's scheme (`stripSrcSet`). Its main image keeps
its direct Wikimedia `srcset` and its fallback through the proxy at `largeFallbackPx`, as today.

### 3.6 Pages and continuous scrolling

**Which galleries:** every tile gallery: binary, rated and by-rate, contest files. The round
review offers the same choice (Q22, decided).

**The choice: Pages or Continuous** (Q16, Q18 and Q20, decided).

- The view menu has a **Pages / Continuous** choice. **Pages is the default**: the pager as
  today, no chunk loading.
- **It is remembered per person, in the account.** That needs storage, so the first PR that
  builds it carries a Flyway migration, numbered the next free one at merge. The view menu reads
  it with the page, and a change is saved by a CSRF-protected POST. The browser's own storage is
  not used (it would not follow the person between devices).
- **Windowing** (removing far tiles) may become a third option later, if it is not too complex
  to maintain (G-5b, below).

**Batches and pages** (Q15, decided; window size and page links decided 2026-11-23).

- **A batch is one screen**, and so is a page. The script computes how many tiles fill the
  viewport (its width and height, the 200 px row height) and stores the window size in a
  **cookie**. The server renders every later page at exactly that many tiles, capped to 10..80.
  Where the browser supports them (Chromium), the viewport client hints (`Accept-CH`,
  `Sec-CH-Viewport-Width`) let the server size the first page of a visit too. The first visit
  without a cookie or hint, and a browser without script, get the default of about 24; if that
  doesn't fill the screen, the script tops up with a chunk. Chunk requests send `n` explicitly.
- **Page links carry the batch size** (`?n=…`) once it is set: the pager, `atUrl` /
  `listAtId` (the large view's Back and Esc) and the navbar pager's links all honour it, so a
  shared or reloaded link shows the same files, and Back from the large view lands on the same
  page even if the window has changed since.
  - The round form's cut link (`CutPicker.viewUrl`, `?cut=N#cut`) computes the page that holds
    file N with `RoundList.pageSizeOf`. With one-screen pages it must use the same `n` and carry
    it, or it lands on another page (G-5).
- The first chunk of a page is exactly that page of the pager, so every URL stays meaningful
  without script: `/gallery/round/7/user/12/page/5?n=24…` is both "page 5" and where continuous
  scrolling starts.
- **Tile galleries get one size rule**: binary, rated, by-rate, contest files and the round
  review. The comments report and the file list keep their page sizes.

**Continuing by key, not by offset.** A chunk after the first must not be "page n+1 by
`OFFSET`":

- A juror under the Unrated filter votes the tiles on screen (a batch) and scrolls. The voted
  files have left the filter, so `OFFSET n` skips the next `n` unvoted files.
- By-rate, latest-vote and oldest-vote orders shift the same way when the juror votes.
- "Distribute new files" adds rows mid-list, which `OFFSET` would show twice.

**So each chunk continues from the key its last row had when it was rendered.**

- **The cursor travels in the URL.** When the server renders a chunk, it writes the last row's
  values of the list's order columns into the next chunk's URL, `after=<pageId>&k=<v1>&k=<v2>…`.
  For example, in latest-vote order:
  `k=<unrated 0|1>&k=<vote time ms>&k=<monument id>&k=<page id>`.
- **Chunks never call `orderKey`.** It would read the values as they are at request time; after
  a vote on the chunk's last tile, the next chunk would start from the tile's new place and
  jump back.
- **The server's side:**
  - It parses each `k` by its column's type, in `ListOrder.columns` order, and refuses a wrong
    count or an unparseable value with JSON 400.
  - It binds the values as SQL parameters, never as SQL text.
  - It reads the next `n + 1` rows with `Keyset(values, before = false)` (the row at the
    key and those after it) plus `s.page_id <> after`. The order columns end in `s.page_id`, so
    no other row has the same key.
  - A tampered key only selects another slice of the same list. The list's conditions (juror,
    round, filters) are unchanged.
- **Which lists continue by key:** every list of one juror in one round that isn't grouped,
  `userId.isDefined && roundId.isDefined && !grouped && !groupWithDetails`. `keyed` already
  leaves out `groupWithDetails` lists (§1.5), so the old "G-5 checks it" item is done.
  - The carried key's conditions are on `s.*` columns only, so they don't need `keyed`'s
    monument-table restriction (`!monumentJoin`, `ImageDbNew.scala:389-390`, `:570`).
  - That includes a juror's list in a sub-region round, and a juror's by-rate list. A rated
    round's by-rate order is the rate, then file order; a juror's change of rate is the case
    the carried key exists for.
- **Lists that don't continue by key** are the organizers' all-jurors views (grouped, binary or
  by-rate) and the contest files. They continue by `OFFSET` and can change while the viewer
  scrolls (jurors voting, an import, "Distribute new files"), so a file can appear twice or be
  skipped there.
- **The script drops tiles whose `data-page-id` is already on the page**, so a repeat is
  harmless. A skip in those views is accepted: they are the organizers' overviews, and a reload
  shows the list as it now is.
- **By-rate's ranks per chunk.** A ranked list's chunk computes its files' ranks as the page
  does (`list.ranks(files)`, one grouped `rankCounts` query; `GalleryController.scala:261-262`).
  A criteria round's chunk reads its criteria averages for its files (`criteriaResults`, one
  read). So a by-rate chunk costs about what a by-rate page costs today, without the navbar's
  counts.

**Page markup** (all server-rendered):

- **Sections.** `<section class="wlx-tile-chunk" data-page="5" data-first="161" data-last="200">`
  wraps each chunk's tiles, inside one flex container, with `display: contents` on the section so
  rows flow across chunks.
  - `data-page`, `data-first` and `data-last` are nominal for chunks after the first: the first
    chunk's page plus one per chunk.
  - After in-page votes under a filter they can be off until a reload (R10).
- **At the end:** a "Next files" link (`rel="next"`), the fallback without script.
  - For a list that continues by key, its `href` is `pageUrl(page + 1)` with the same
    `after=…&k=…`. The page action honours them and computes its range with one
    `countBefore`, so votes don't skip files even without script.
  - Otherwise it is `pageUrl(page + 1)`.
  - It carries `data-chunk-url`, the next chunk's URL (§4).
- **At the start**, on pages after the first: a "Show earlier files" link to `pageUrl(page − 1)`.
  Its `data-chunk-url` carries the **first** tile's key as `before=<pageId>&k=…`. The server
  reads `Keyset(values, before = true)` nearest first, takes `n` rows and reverses them,
  as `RoundList.around` does (`RoundList.scala:583-603`). Lists that don't continue by key use
  `OFFSET`.
- **Before the tiles:** a skip link "Skip to the end of the files", visually hidden until
  focused. It moves focus to the status line after the tiles.
- The navbar's pager stays as it is.

**Script** (`gallery-tiles.js`, plain DOM, no jQuery). The loading, URL and earlier-files parts
below run only in Continuous; the failed-box and last-viewed parts run in both.

1. **Loading.** An IntersectionObserver on the "Next files" link, with a root margin of about one
   screen, fetches `data-chunk-url` with exactly `X-Requested-With: XMLHttpRequest` (the value
   `Secured.isScriptRequest` checks, `Secured.scala:1054-1056`; a browser's `Sec-Fetch-Mode`
   other than `navigate` counts too).
   - **What gets inserted.** Only a response that is `ok`, `text/html`, carries the header
     `X-Wlx-Chunk: 1`, and after parsing holds exactly one `section.wlx-tile-chunk`. Anything
     else, an HTML page included, is never inserted.
   - A JSON refusal (401, 403, 404, 409 `round_paused`, the round state) stops loading and shows
     its text from `voteTexts()`. Any other non-OK answer shows a generic "Couldn't load more
     files" and leaves the link for a retry.
   - **Parsing.** The chunk is parsed with `DOMParser` (inert: no script runs) and its nodes are
     moved in. `RawHtmlSinksSpec` gets `DOMParser`/`parseFromString` in its `DomRaw` sinks and
     lists `gallery-tiles.js` with what it inserts.
   - **After inserting:**
     - tiles already on the page are dropped;
     - on lists with own stars, `addListStars` runs on the new section.
   - One fetch at a time. An aborted or failed fetch leaves the link for a click.
   - **Keyboard:** while focus is on the end link (reached by Tab), it doesn't load by itself;
     Enter loads it. So Tab can pass it and reach the footer. The cap also ends auto-loading.
2. **URL.**
   - An IntersectionObserver on the sections keeps the URL at the nominal page of the topmost
     section in view, with `history.replaceState`, never `pushState`.
   - On a tile link's plain click (not a modified or middle click), the script replaces the URL
     with that file's `atUrl` (`/pageid/`, which redirects to the file's current page +
     `#file-<pageId>`). Browser Back from the large view then lands on the right page, even after
     votes, and marks the tile.
   - Contest files have no `/pageid/` route and don't change by voting: there it is the
     chunk's page + `#file-<pageId>`.
   - Esc and the large view's Back already go to `atUrl`.
3. **Scroll restoration.** `history.scrollRestoration = 'manual'` on these pages. After a Back
   the page starts at the file's page, so the browser's remembered offset would point elsewhere.
   `file-anchor.js`'s scroll and the mark take its place.
4. **The pager** follows the topmost section: its range text from `data-first`/`data-last`,
   and its previous/next links set to that page ± 1. The page box is unchanged. That is the
   navbar's pager on the galleries and the contest files, and the round tools row's on Matching
   files (§1.1).
5. **Earlier files.** A click on "Show earlier files" loads the chunk before the first tile (by
   key, `before=`) above. The script keeps the view in place by measuring the first visible
   tile before and after the insert; WebKit has no CSS scroll anchoring to rely on. It never
   loads upwards by itself (Q16, decided: simple now, downwards plus "Show earlier files").

**Very large rounds.** A screening round can give one juror all 38k files (about 1,600 chunks of
24 tiles).

- Native lazy loading keeps far-away images from loading, and browsers drop the decoded data of
  off-screen images. The DOM is what grows: about 12 nodes per tile, more with a caption.
- **Cap (Q18, decided by measurement):** G-0 (g) measures 100, 250, 500, 1,000 and 2,000 tiles
  (memory, scroll smoothness, vote response; Chromium and Firefox; a modest-laptop and a phone
  profile). The cap is set below the point where it degrades and rechecked in G-5b; about 480
  tiles is a placeholder until then. Measured (§9.7): the slowed laptop degrades between 500 and
  1,000 tiles. At the cap the script stops loading by
  itself and leaves the end link, "Continue with the next files", which opens them as a fresh
  page, with `after=…&k=…` where the list continues by key.
- **Windowing** (removing far chunks and leaving a spacer of their height) is not in the first
  build: justified rows change height on every resize, which makes spacers fragile.
  **Spike G-5b** (after G-5) compares a windowing library with our own windowing on the fixture:
  code size, resize behaviour, scroll anchoring, keyboard and screen readers. If it is not too
  complex to maintain, windowing becomes a third choice beside Pages and Continuous.
  - **One more input for the spike** (the Modern Web Guidance's `performance` guide, read
    2026-12-23): `content-visibility: auto` with `contain-intrinsic-size` lets the browser skip
    off-screen layout and paint without removing tiles. It ships only from Firefox 125, above the
    floor, so it could only be an enhancement. It has no effect on a `display: contents` element,
    which the chunk sections are (§3.6, page markup).
- **Keyset reads stay fast at any depth**, unlike `OFFSET`. G-5 measures chunks at pages 1, 100
  and 900 on the Gatling fixture.

**Load on Wikimedia.** Each batch can start as many proxy misses at once as it has tiles (10 to
80), from the server's one IP address. A 429 backoff then stalls those tiles: only their own
boxes, not the page. Since #552 the misses of one file share one download (§1.2). Different files
still fetch at once, and nothing paces them in the proxy (the download runs' `rate-per-second`
does not apply to it). *Since #611 (2026-12-24, Q24):* every download from Wikimedia waits for one gate, a few at
a time within `rate-per-second`, the misses first and the newest first, each miss given up 20 s after it started
(§9.8 item 2). Measured over three runs each (§9.3), at the default 4 decoders: a 24-tile burst no slower than
master, a shorter longest wait and slow tail at the server, but more misses over 1 s and more tiles loaded from
Wikimedia directly (2 decoders made the 24-tile burst slower).

- G-0 (c) measures a cold, fast scroll. Measured (§9.3): no tile hung for good, but a batch of
  80 cold tiles took 2 minutes and some misses gave up on 429; the proposal on Q24 is in §9.8.
- **A queue for proxy misses in `ImageProxyController` only if stalls are observed** (Q24,
  decided); no queue is built before then. Stalls were observed (§9.3); built in #611 (§9.8 item 2).
- Either way, the admins' guide advises "Download images locally" before a round opens.

### 3.7 Position: scroll when out of view, and mark the tile (Q26, decided 2026-11-23)

- **What is "last viewed":** the file in the fragment `#file-<pageId>`
  (`RoundList.fileFragment`).
  - The large view's Back and Esc set it (`atUrl`), and so does the tile click (§3.6).
  - Tiles carry `data-page-id` and `data-file-anchor`, not `id="<pageId>"`, so the fragment
    matches no element and the browser does not jump by itself.
- **The scroll is master's `file-anchor.js`, extended on one point:** it scrolls the tile to the
  middle of the window only if it is not wholly in view, and without script the page opens at
  its top. Master's `reveal()` returns early unless the navigation type is `navigate`, and a
  browser Back is `back_forward`. On the tile pages `history.scrollRestoration = 'manual'` (§3.6),
  so the browser puts nothing back and the page would stay at the top. So **the extended script
  also scrolls on `back_forward` when the page has set `scrollRestoration = 'manual'`** (the
  tile pages; the by-rate grid and the comments report keep master's behaviour until they are
  tile pages), and **never on a reload**, whatever the fragment. **One shared script serves every
  gallery**: the tile galleries (by-rate included, since it is a tile gallery now), the comments
  report (Q19), and so every list brings you back the same way. The script is already loaded on
  every page by the main layout.
- **Continuous mode:** the script scrolls only after the target tile is rendered. The target is
  normally in the first chunk, because `atUrl` redirects to the page holding the file; if the
  tile is not in the DOM yet, the script waits for the chunk that inserts it and then scrolls, once,
  under the same navigation-type guard (no scroll on a reload of a URL with a file fragment); the
  wait gives up if the user scrolls first or the cap evicts the target, as master's script skips
  when the user has scrolled.
- **The mark** (added to the same script): the class `wlx-last-viewed` (a 3 px outline in the
  theme's focus colour) and a small "Last viewed" label in the tile's top-left corner.
  - The label is a server-rendered translated text on the container, put into a `span` and
    announced once (`role="status"`).
  - The mark stays until another tile is opened.
  - **No jump button.**
- **Room for the sticky top bar:** already given by the root's `scroll-padding-top:
  var(--wlx-sticky-height, var(--wlx-topbar-height, 0px))` (the bar, and on Matching files the
  tools row too) and `[data-file-anchor] { scroll-margin-top: var(--wlx-file-anchor-offset) }`
  in `main.css`. The tile keeps `data-file-anchor`, so the scroll lands below the bar and no new
  rule is needed.
- **The cut divider** keeps `data-file-anchor="cut"`, and the extended script keeps scrolling to
  `#cut` as master's does. The mark is only for a file's fragment.
- The comments report's `id="@file.pageId"` becomes `data-page-id` (keeping its
  `data-file-anchor`); G-4 checks with `rg` that those `id`s serve only as fragment targets.

### 3.8 Keyboard and accessibility

- **Tab order** per tile:
  - the link (image and title);
  - ✓ and ✗, or the stars;
  - the chips' links;
  - the deleted badge and the "Request undeletion" link.
- **Button names** stay "Selected" / "Rejected", described by the file's title. The stars keep
  raty's own labels, as today.
- **Visibility:** the vote buttons show on `:hover` and `:focus-within`, and
  always on touch screens (`@media (hover: none)`). A focused button is fully opaque (fixes U11).
  The caption's stars are always visible, as today.
- **Focus ring:** `:focus-visible` on the link (the whole tile) and on each button, at least 3:1
  against the photo (an inner white and outer dark ring), in both colour modes.
- **Hit areas** stay at least 24 × 24 px.
- **The status line** under the tiles is `role="status"`.
- **The footer stays reachable:** the skip link, no auto-load while the end link has focus, and
  the cap.
- **Section labels:** each chunk section gets an `aria-label` ("Files 161–200"). Sections are
  `display: contents`, which older WebKit dropped from the accessibility tree; G-5 checks it in
  WebKit and drops the labels if they aren't announced.

### 3.9 Votes (`tile-votes.js`)

- **Binary thumbs** (`votes = thumbs`) today work from Unite Gallery's `item` objects. After the
  change:
  - They read the tile's `data-*`.
  - One delegated `click` listener on the container serves the page's tiles and appended
    chunks, through `vote()`, `pressed()` and `busy()`, with the vote-time and vote-chip updates
    after a vote.
  - Enter/Space come free with `<button>`.
- **Stars** (`votes = stars`): `addListStars` keeps working on `.wlx-byrate-stars` inside the
  caption.
  - Its `.closest('.gallerybox')` (`tile-votes.js:415`) becomes `.closest('.wlx-tile')`.
  - It runs again on each appended chunk.
  - The "changed rate keeps its place" hint stays.
- **A tile voted out of the list's filter** stays shown with its new vote until a reload, as now
  (Q25, decided; to be revisited after a juror trial). The carried key keeps the next chunk
  right either way.
- **Unchanged:** the CSRF header (`data-csrf-token`) and the error texts (`voteTexts`).

### 3.10 CSP

- **Remaining inline `style` after Unite Gallery goes:**
  - the templates `pageLinks` (the page box's width), `round/edit/previousRounds` and
    `snippets/jobStatus` (`display: none` until a script shows the element). UI U2 still names
    `round/edit/imageFiltering`, whose attributes have since moved to `previousRounds`;
  - possibly libraries (Bootstrap's JS, Tom Select, raty).
- `conf/application.conf:138-139` names them as the reasons. So `'unsafe-inline'` cannot go in
  the same PR.
- **Step G-7** (Q23, decided: remove `'unsafe-inline'` from `style-src` after one Report-Only
  release):
  1. Classes instead of the three templates' `style` attributes.
  2. **One release with a `Content-Security-Policy-Report-Only` header** without
     `'unsafe-inline'` in `style-src`. Report-Only means the browser reports what the stricter
     policy would block but blocks nothing. Reports go to a small endpoint, or are caught by the
     browser tests' `securitypolicyviolation` listener.
  3. Remove `'unsafe-inline'` when clean. Update `ContentSecurityPolicySpec`, secure-coding §5 and
     UI U2.

### 3.11 Views

| View | Shared tile (options) | srcset/lazy, schemes | Continuous (when chosen; Pages by default) | Last-viewed mark |
|---|---|---|---|---|
| Binary gallery, a juror's own | yes (`thumbs`, chips overlay) | yes | yes, by key | yes |
| Binary gallery, organizers (one juror's; all jurors' with tally) | yes (`none`, `tally` for all) | yes | yes (one juror's by key; all jurors' by offset) | yes |
| Rated gallery and every by-rate list | yes (`stars` or `none`, `caption = rank`, chips in caption) | yes | yes (Q20, covered by the choice): a juror's by key, all jurors' by offset | yes |
| Contest files (all, deleted, COI, a round's deleted) | yes (`none`) | yes | yes, by offset | yes |
| Round review: Matching files' In and Deleted tabs (its Disqualified and lines tabs are lists) | yes (`none`) | yes | yes, the same Pages / Continuous choice (Q22), by offset | yes |
| Comments report | **no**: its own article rows (below) | the shared image partial | no | yes (Q19) |
| File list | no (a table) | — | no | no |

**Why the comments report is not a gallery.** Each row's main content is the file's comments, of
any length, with their authors, rounds and links. The thumbnail is a small handle beside them, not
the content. In tiles, the comments would have to be cut or hidden behind a click. That is the
opposite of what the report is for: reading the discussion in one place. It shares the tile's
image partial (`srcset` per scheme, lazy loading, the failed box) and the last-viewed mark, so it
looks and behaves the same where it overlaps.

## 4. Server and API changes

**One chunk route per tile gallery, through the same action code.** Chunks must be authorized
exactly as their page, so they run the same path, not a copy.

**The gallery and by-rate chunks.** `GalleryController.listGeneric(view, asUserId, at, region,
roundId)` gains a `part` mode (`Page` / `Chunk(cursor)`).

- **Routes:**
  - `GET /gallery/round/:round/user/:user/region/:region/page/:page/tiles?after=…&k=…` (or
    `before=…&k=…`) → `listGeneric(Some(GalleryView.Gallery), …, part = Chunk(cursor))`.
  - `GET /byrate/round/:round/user/:user/region/:region/page/:page/tiles?…` →
    `listGeneric(Some(GalleryView.ByRate), …)`.
  - The page routes accept the same optional cursor (§3.6, "Next files" without script).
- **The cursor** is parsed by the order's columns, bound as parameters, and never looked up with
  `orderKey`. A wrong count or type → JSON 400.
- **Checks.** Everything in `gallery()` runs unchanged before rendering, in the action's one read
  (`GalleryController.scala:162-241`):
  - `viewerRounds` and `refusal` (denied → 403, round state);
  - `pausedFor` (409 `round_paused`);
  - the comments rule;
  - `viewAs` (another juror's votes only for `canViewOrgInfo`, only of a juror of the round,
    else 404).
- **Every answer in chunk mode that isn't a chunk is JSON.** Most refusals already answer a
  script request with JSON. Chunk mode changes the rest:
  - **Round 0** (the user's active round) gets `JurorContests.noRoundPageOf`, a 200 `text/html`
    page (`GalleryController.scala:146-150`). Chunk mode refuses round 0 with JSON 404.
  - **No such round** (`:151`), **an unknown view** (`:208`) or **no such contest**
    (`:217-219`): JSON 404.
  - **`viewAs`'s refusal**, rendered with `viewAsRefused(…, json = false)` (`:206`), passes
    `json = Secured.isScriptRequest(request)`.
  - **A round not yet distributed.** Its page redirects to Matching files
    (`RoundReviewController.filesPageFor`, `:214`, added 2026-12-02), but not for a script
    request. In chunk mode its list is empty: no tiles, no next link.
  - **A gallery-view chunk** renders the shared tiles for both binary and rated rounds. A rated
    round's gallery is its by-rate list, so its chunk has `caption = rank`, as its page. No case
    falls through to a full page.
- Only `galleryOf` picks the chunk partial over the full page, and **only a chunk carries
  `X-Wlx-Chunk: 1`**.

**The contest files chunk.**

- `GET /contest/:contestId/files/tiles?page=…&…`, placed **before**
  `/contest/:contestId/files/:pageId` in `conf/routes` (`:304`). After it, `tiles` would match
  `:pageId`, and the `Long` binder's failure gives a 400; Play doesn't fall through to a later
  route.
- It shares `contestFiles`'s body but is built with `withAuthJsonOn(blocking)` (same
  `contestPermission`). `withAuthOn` would answer a refused permission with the HTML 403 page
  (`Secured.scala:265-285`).
- Its not-found answers are JSON 404 in chunk mode, and only its chunk carries the marker.
- It carries the page's list parameters (`deleted`, `round`, `region`, `country`, `coi`,
  `author`, `monument`).

**The Matching files chunk** (the round review, Q22). The plan of 2026-11-23 named no route for
it; Matching files has since moved to routes of its own (§1.1).

- `GET /admin/rounds/:id/files/tiles?tab=…&page=…&…` shares `RoundReviewController.files`'s
  body: the same `rolePermission(ViewRoles)` and `withRound`, built with `withAuthJsonOn`.
- Only the In and Deleted tabs have chunks. Another tab (Disqualified, lines) is a JSON 404, and so
  are `withRound`'s not-found answers in chunk mode.
- It carries the page's own parameters and the Rounds page's filter (`RoundsFilter`), as its
  pager's links do. Only its chunk carries the marker.

**Rendering a chunk:** `snippets/galleryTiles` in chunk form: the `<section>` and the next link.
No navbar or menus, and no counts the chunk doesn't show.

- **The batch size** is the request's `n` (tiles per screen, Q15), parsed and capped to 10..80
  by the server. A missing `n` takes the window-size cookie, then the viewport client hint, then
  the default of about 24; a bad `n` takes the default. Every page link the server writes (the
  pager, the navbar pager, `atUrl` / `listAtId`, "Next files", "Show earlier files") carries
  `n`.
- A list that continues by key reads `n + 1` rows after the carried key to know `hasNext`, and
  writes the last shown row's key into the next link. Other lists read `Limit(n + 1, offset)`.
- A ranked list computes its chunk's ranks (`rankCounts`). A criteria round reads its chunk's
  averages.
- `commentCounts` is the one grouped query the page already runs.
- The juror counts, place menu and Votes menu (lazy in `galleryOf`) are not touched.
- **No sort cookie:** a chunk does not set `RoundList.remembered`.

**Headers and switching:**

- `noStore`; `text/html` with `X-Wlx-Chunk: 1`; `RequestTiming` label `gallery chunk`.
- **Never switches contest:** `Secured.switchingContest` acts only on page requests
  (`isPageRequest`), and a fetch with `X-Requested-With: XMLHttpRequest` isn't one.

**Size schemes** (§3.5):

- a Flyway migration for `contest_jury.thumb_sizes`; contest creation sets `standard` from G-3
  on (Q10);
- `Global.tileSrcSet`/`boxSrcSet`/`stripSrcSet` per scheme;
- `servedWidths` as the union, and the miss filling the requested width's scheme; 960 and 1280
  stored when first requested (Q11);
- the admin action "Switch to standard sizes": it scales the standard set from cached images
  that are wide enough, downloads only the files without one, requests the standard set
  explicitly, and flips the column on completion; "Download images locally" never flips it (Q8, Q9);
- the cleanup's v2 marker, the aspect-only rule and the deleted-file skip;
- the proxy serving any width on disk; deleted files' widths and `largestCachedWidth` read from
  their directory, with `largestCached*` moved to `LocalImageCacheService`;
- `ContestJuryJdbc.thumbSizes`/`setThumbSizes` and the per-contest scheme cache.

**The screen profile** (§3.5): a small table keyed by account (a Flyway migration, numbered the
next free one at merge), written by a CSRF-protected POST from the script, read by the
distribution job to queue the paced prefetch.

**The Pages / Continuous preference** (§3.6): a column on the account (a Flyway migration,
numbered the next free one at merge), read with the page for the view menu and saved by a POST
with the CSRF token; the default is Pages.

No JSON API; the Tapir API is unchanged.

## 5. Steps: small reviewable PRs, in order

Each PR gets the usual review and fix cycle, and the browser tests in three engines where it
touches the tiles. Each step that changes a template, a script or CSS consults the Modern Web
Guidance skill first and ends its PR with the skill's note (CLAUDE.md). It stays within the
browser floor (UI §6.1a) or uses the guide's fallback. **Total: about 28–33 days.**

| Step | Content | Size |
|---|---|---|
| **G-0** | **Measure first, no product code.** On the fixture server (38k-file Gatling fixture DB), with Playwright's network log and traces, in Chromium, Firefox and WebKit, for the binary gallery, a by-rate list and contest files, at DPR 1, 2 and a phone viewport at DPR 3: <br>(a) does the hidden lightbox fetch large images; <br>(b) are both the hidden `srcset` image and the tile's `src` fetched (the binary gallery only: the contest files' `<img>` has no `srcset`); <br>(c) time to first tile and to all tiles, cold and warm cache, and a **cold, fast scroll** (proxy misses, 429s, stalled tiles); <br>(d) bytes per page; <br>(e) which candidate each engine takes at 100 %, 150 % and 200 % zoom, and bytes per chunk of about one screen (24 tiles), in the current and the standard widths (the latter fetched through the proxy at those widths); <br>(f) disk and download count for the standard set (250/330/500, and 960 as it is requested) against the current set, and the switch's number of files without a wide-enough source on the fixture; <br>(g) the Continuous cap: 100, 250, 500, 1,000 and 2,000 tiles, memory, scroll smoothness and vote response, in Chromium and Firefox, with a modest-laptop and a phone profile. <br>Results go into this plan as a "Measured" section. **Done 2026-12-23: §9** (WebKit not measured). | S (2 days) |
| **G-1a** | **Built as six PRs (2026-12-24), merged in this order:** (1) `gallery-sizes-serve`, done in #591: the standard widths served beside the legacy ones, any width on disk served first, the miss rule, `localSourceFile` from either scheme, the scheme filled when asked for; (2) `gallery-sizes-schemes`, done in #594: the migration, `ContestJuryJdbc.thumbSizes` and its cache, the pages' thumbnails and the large views' strips per scheme (all but the round-source preview's 120-high thumbnails, an admin's page, which stay legacy), "Download images locally" at the contest's scheme; (3) `gallery-sizes-cleanup`, done in #593: cleanup v2 and its walk timed; (4) `gallery-sizes-deleted`, done in #597: deleted files' widths and `largestCached*` from their directory, **and the round lists' deleted files** (from #594's review, a must-fix before (5)): the binary gallery, by-rate lists, the comments report and the large view's strip (`gallery.scala.html`, `galleryByRate`, `commentsReport`, `large/thumbsBar`) give a file deleted on Commons the contest's scheme; they take the legacy scheme; the image proxy serves a deleted file from its disk alone (`serveDeleted`): a width on disk as it is, else scaled from the narrowest wider width on disk of either scheme, else redirected to the widest on disk, never asking Wikimedia (from #597's review: a file cached only at the standard widths, all narrower than a legacy width asked for, was 404) (contest files and Matching files, which list deleted files, ask for the widths on disk narrower than the file); (5) `gallery-sizes-switch`, done in #601: "Switch back to legacy sizes" (C4: no job; refused while a switch runs), and the switch job (`contest_thumb_switch`, `ThumbSwitchHandler`, 50 files a step by page id, flipping after its last) and its page with the counts (`ThumbSwitchService.cost`, from the registry: files to fill, downloads, bytes at 0.25 B/px), its flip the first caller of `setThumbSizes` outside the tests, which drops the cached scheme after its commit (`ctx.afterCommit(ContestThumbSizes.invalidate)`, db practices §3.4), after (3) and (4), so that no cleanup deletes a switched contest's files and a deleted file cached only in the standard scheme still shows; (6) the screen profile and the paced prefetch, as two PRs: (6a) `gallery-sizes-profile`, **done in #604**: the profile table (V128), its POST, the account's own row only, and `screen-profile.js` on a juror's own gallery and by-rate list (the density class 1 up to a pixel ratio of 1.5, 2 up to 2, 3 above; the width bucket, which doesn't turn with the screen: phone when its narrower side is under 768 CSS px, else laptop when its wider side is under 1600, else large), posted only when it differs from the stored one; a retirement, and so an account join for the joined account, deletes the account's row; (6b) `gallery-sizes-prefetch`, **done in #607**: the paced prefetch as `job` rows (`thumb_prefetch`, `ThumbPrefetchHandler`, one per round at a time, under the round's key, a request while it runs marking it to cover the round again at its end; 50 of the round's files a step by `round_image`'s key, those given to its jurors who can vote there now and not deleted on Commons, a round no longer open skipped, at the widths their density classes need: the standard set at 1x, with 960 from a pixel ratio above 1.5, and 1280 for a panorama at any ratio; density 2 and 3 alike; the width bucket changes nothing), queued by the jobs that give jurors files as they end (`round_distribution`'s end, which a `round_membership` apply's distribution reaches too; `round_rebalance`'s add, also after a Retry that gave again from the start, reassign and raise of the jurors per file), when one of them has a profile, in a contest at the standard sizes, by a juror's first profile or one of other widths (their open rounds there), and by a switch to the standard sizes as its flip's follow-up (the contest's open rounds, under the contest's key); a requalify, `DeletedFiles.restoreVotes` and an account join are not hooked (§3.5: a miss fills them); #601's fill generalised (`LocalImageCacheService.fill`) and one fill lane for the switch's and the prefetch's fills, so they download at most `rate-per-second` together, a step's wait for the lane not counted in its 10 minutes, six such waits in a row failing the job (§3.5, with the re-review's accepted limits); the rate limit's older gaps (`runDownload` and gallery misses off the lane, 429 retries and re-downloads past the throttle) go to the Q24 queue's PR (§9.8), **Done 2026-12-24 in #611** (one gate for every download, §9.8 item 2). Follow-up for a later G-1a PR (from #591's review): `fetchAndCacheAll` decodes a cached source (`ImageIO.read`) on the caller's thread, Play's default execution context, as before but now more often (either scheme's source); the decode moves into the future. **Done 2026-12-24 in #611** (the Q24 queue's PR): a miss decodes and scales its source, cached or downloaded, on a pool of its own (`wlxjury.thumbs.decoders`, 4 threads), a source decoded and scaled in one task, so the misses hold at most four decoded sources at once (about 192 MB; a sharer that joins a download already decoded is the rare exception); it answers once its requested size is encoded, its other sizes encoded and written as tasks of their own on the pool, each holding only its scaled image; a miss with nothing cached goes straight to the gate; `scaledFromDisk` runs on the pool too. <br>**Two size schemes, server side** (§3.5): migration (the next free number at merge, reserved in the roadmap) and `ContestJuryJdbc.thumbSizes` with its per-contest cache (no change to the `ContestJury` case class); `servedWidths` union, and any width on disk served first; a miss fills the file's current set first, else the standard set; `localSourceFile` from any cached width ≥ the target; "Download images locally" (contest or round) never switches: it fills missing files at the contest's current sizes (Q8); the separate admin button "Switch to standard sizes" scales from cached images and downloads only the files without a wide-enough source, requests the standard set explicitly and flips the contest on completion, with the counts on the button (Q8, Q9); 960 and 1280 px files stored on demand, with the screen profile table and the distribution job's paced prefetch (Q11, §3.5); new contests still `legacy` (Q10); cleanup v2 (marker, deleted files first or nothing, aspect-only rule, the widest file kept); deleted files' widths and `largestCached*` from their directory, moved to `LocalImageCacheService`; the large view's thumbnail bar per scheme (`/thumb_urls` was removed in #303). The tile pages keep their markup; their `src` follows the scheme. | L (7–8 days) |
| **G-1b** | **Built as two PRs (2026-12-25):** (1) `gallery-shared-tile`, **done 2026-12-25 in #615**: the tile (`snippets/galleryTile`, `galleryTiles`, `views.TileOptions`, `views.TileImage`), its rows and caption widths (`wlx-cap-0` 8.5rem, measured), `gallery-tiles.js`, `srcset`/`sizes` per scheme, the first 8 tiles eager, the cut divider, the comments report's image partial; bytes after it in §9.4; (2) `gallery-one-criterion`, **done 2026-12-25 in #616**: the criterion's name in the top bar beside the round's name or its menu (a long one cut with an ellipsis, whole in its title), read only where the bar shows it, the name above the list removed (§3.1). <br>**The shared tile, first on by-rate** (the rated galleries and every by-rate list, already server-rendered): `snippets/galleryTile` and `galleryTiles` with `TileOptions`; the ratio classes and `wlx-tile-small`; the caption (rank line) moved in unchanged; the `rows` layout with the caption minimum width; `gallery-tiles.js` (failed box) and the shared CSS; `srcset`/`sizes` per scheme; lazy loading; `addListStars` on `.wlx-tile`; the one-criterion round's stars kept in the tile, the round menu's criterion name and the name above the list removed (§3.1); the cut divider kept (§1.6); the script's screen-profile report. The comments report gets the shared image partial. Unite Gallery is untouched. | M–L (3–4 days) |
| **G-2** | **Done 2026-12-25 in #620:** the contest files page and a round's Matching files (In and Deleted tabs) on the shared tile, Unite Gallery's script and CSS gone from them; `snippets/galleryTile` the shell for every gallery (`views.TileFile`), the by-rate caption moved to `snippets/tileRankLine` (§3.1, as built); a deleted file framed, its badge and "Request undeletion" (`Global.commonsUndeletionUrl`, C3, also in its large view) on its image's lower edge, its image from its widths on disk (`TileImage.deleted`); a conflict of interest's person and role in the link's name (hidden text) and, seen, under the image (no `title`, which screen readers said a second time, from the review); new contests stay `legacy`; bytes after it in §9.4. <br>**Contest files and round review (Matching files' In and Deleted tabs) on the shared tile** (`votes = none`): deleted badge with the "Request undeletion" link, COI text. Unite Gallery leaves these pages. | M (2 days) |
| **G-2b** | **Done 2026-12-25 in #623 (`own-file-cache`):** the file itself, a small file's tile `src` (`Global.resizeTo`'s fallback) or its widest candidate (`Global.ownCandidate`), through the image proxy at its own width (`Global.fileItself`), which downloads it once through the download gate and caches it beside its thumbnails (`LocalImageCacheService.ownWidth`, `fetchOwn`): as it came if a JPEG, PNG, GIF or WebP by its first bytes of at most `wlxjury.thumbs.own-file-max-bytes` (1 MiB), else as a JPEG at its own width; never for a file only thumbnails show (an SVG stays Wikimedia's PNG thumbnail) or of another type than those four by its name, nor one of unknown height or more than 3840 × 2880 pixels (such a file's tile still links the file on Wikimedia where it is no wider than its box, as before); from the security reviews, nothing the cache decodes or keeps as it came may declare more pixels in its header, nor more than about 44 MB decoded (`withinPixelLimit`, the thumbnails' decodes too), every decode runs on the decode pool (a fill's too), and a download's body is read to at most `wlxjury.thumbs.download-max-bytes` (16 MiB); Q3 back to no direct Wikimedia requests from the tiles; bytes after it in §9.4. | S |
| **G-3** | **Done 2026-12-25 in #625:** a binary round's galleries (the juror's own, one juror's and all the jurors' as the organisers view them) on the shared tile, Unite Gallery's script gone from them, so no page loads it; `views.TileOptions.binary` (`thumbs` only in the juror's own list of an active round, `GalleryTiles.jury`), `snippets/tileOverlay` (the ✓ and ✗ as `<button>`s beside the tile's link, `aria-pressed`, named "Selected" and "Rejected", described by the file's title in a hidden element, shown while the tile is pointed at or has the focus within it, always under `(hover: none)`, `(any-hover: none)` or `(any-pointer: coarse)` (a touch screen beside a mouse too), taking no clicks while hidden, a click by a pointer a vote only if it came down on the button (a tap's emulated hover shows them before its click lands: Chromium voted on such a tap without it; review of #625), dimmed and `aria-disabled` while a vote is pending, a quarter of the way down, clear of a video's ▶) and `snippets/tileChips` (shared with the by-rate caption: the read-only vote mark, the tally, a vote's time in an order by it, the comments' link) on the image's lower edge in one grid cell; a least width per tile (`TileOptions.overlayClass`, `wlx-over-5`, `-8`, `-11`) that keeps the chips on one line (checked in both engines, `gallery-tiles.spec.js`); `tile-votes.js` on elements, one delegated click listener on the document (Enter and Space are the buttons' own), Unite's item code removed; the triage's U11 fixed; Q17's mock-ups in #627 (`browser-test/mockups/vote-areas.mjs`); Q10 in #626, merged only with the maintainer's say; bytes after it in §9.4. Left for G-6 besides its list: the `.wlx-tile-btn` rules and the Unite tile-button block in `main.css`, and `GalleryTiles` (now only `jury`) folded into `TileOptions`. <br>**Binary galleries on the shared tile** (`thumbs`, tally, chips overlay, read-only vote mark): `tile-votes.js` from items to elements with a delegated listener; `voting.spec.js` reworked; screenshots redone; mock-ups of bigger Yes/No vote areas on tiles (Q17; not decided beyond the mock-ups). Unite Gallery is no longer used. **New contests are created as `standard` from here on** (Q10). | M–L (3–4 days, mock-ups included) |
| **G-4** | **Done 2026-12-26 in #633:** the last-viewed mark in `file-anchor.js`, the one script for every tile gallery (by-rate, binary, contest files and Matching files) and the comments report: the fragment's file gets `wlx-last-viewed` (a dashed outline in the text's colour, unlike the focus ring, from the review) and a label in its top-left corner from its list's `data-last-viewed-text` (`last.viewed`, four languages), hidden from screen readers, which hear it as the description of the file's link, where the focus goes (`preventScroll`, only while nothing else has it and the user hasn't pressed a key or the pointer on the page; the plan's `role="status"` dropped: a live region inserted with its text is not reliably announced, the focus's description is); scrolled to and marked on `navigate`, and on `back_forward` where `history.scrollRestoration` is `manual`, never on a reload; where the state lives: the URL's `#file-<pageId>` alone, as §3.7 has it (no storage, nothing on the server); a click on a link to another file's large view (also a middle-click, never a right-click) moves the mark there, which matters mostly for a file opened in a new tab beside the list (the vote pages stay `no-store`, the back/forward cache off for them, UI review checklist); a file not yet on the page is waited for until a script dispatches `wlx-files-added` on the document (G-5's chunk insert), given up once the user scrolls; the contest files' and Matching files' Back and Esc now end in the file's fragment (`ContestFilesView.backUrl`; the Disqualified tab's does not); the comments report's `id="<pageId>"` became `data-page-id` (only specs read it); `#cut` scrolls as before, unmarked. Left for G-5: the tile click's `replaceState` to `atUrl` and `scrollRestoration = 'manual'`, so that the browser's own Back marks the tile too. <br>**Last-viewed mark added to `file-anchor.js`** (Q26), one shared script for every tile gallery and the comments report (Q19): the script also scrolls on `back_forward` where the page set `scrollRestoration = 'manual'`, never on reload (§3.7); its header comment is updated (it now says lists without such elements, the tiles, open at the top); tiles keep `data-file-anchor`, and the script scrolls only once the target tile is rendered, which matters in Continuous; the comments report's `id="@pageId"` becomes `data-page-id`. No jump button. | S (1 day) |
| **G-5** | **Built as PRs (2026-12-26):** (a) `gallery-continuous`, **done 2026-12-26 in #632**: the choice, Pages (the default) or Continuous, in a **Loading files** menu before the pager on every tile gallery (`snippets/tileLoadingMenu`; the organisers' view menu is theirs only and a juror's bar has none, so the menu sits with the pager it replaces: in the top bar's pager group, on Matching files in its tools row), the account's column `users.tile_loading` (V129, NULL by default, which is Pages, as V126's style; its check copying `users`), POST `/tile-loading` (CSRF, signed in, the own row only, two fixed values, back to a local path); until (b) the choice changes nothing else, so no release between them; (b) `gallery-continuous-load`, **done 2026-12-26 in #635**: continuous loading of a round's gallery and list by rate: `TileBatch` (the URL's `n`, the `wlx-tiles` cookie the script stores, client hints asked by `Accept-CH`, else 15; 10..80), carried by every list link and the cut link; the batch routes `/…/page/:page/tiles` (`X-Wlx-Chunk`, the page's checks with JSON refusals, no cookie, no contest switch); a juror's list goes on from its last file's place (`after=`, `graphql.ImageCursor`, `RoundList.batchAt`, n + 2 rows), all the jurors' and a juror's sub-region list (which joins the monuments, so `ImageDbNew.keyed` is false) by the page's offset; ranks and criteria per batch; `tile-loader.js` (IntersectionObserver, marker and one-section check, duplicates dropped, stars added, status line, focus on the link's click, cap 480, pager range, `replaceState` to `atUrl` of the top file and on a tile's click, `wlx-files-added` for G-4's `file-anchor.js`); on every tile page `scrollRestoration = 'manual'` and, with Pages, a tile's click writes `#file-<pageId>`; the place on a reload or Back (from the review): with Pages the scroll position in the history entry's state (`wlxScrollY`), with Continuous the address's file at the window's top (`top=1`, `#top-<pageId>`, `RoundList.TopParam`, which the `/pageid/` redirect keeps); `file-anchor.js` marks on Back a `#file-` fragment's file, and where Pages put the scroll back only the file opened from that entry (`wlxOpened`); the link left at the cap or on a failed load goes on from the cursor too (`RoundList.pageUrlAfter`, the page route reading `after=`); page offsets in Long, capped (`RoundList.offsetOf`, `Pager.offset`); skip and Earlier files links; `GalleryChunkSimulation`; (c) `files-batches`, **done 2026-12-26 in #640**: the contest's files and Matching files' In and Deleted tabs in batches (Q22): `ContestFilesView.withBatch` (the same `TileBatch`, its links, `largeUrl` and the large view's way back at the page of `n`), the batch routes `/contest/:id/files/tiles` (its page's `contestPermission`) and `/admin/rounds/:id/files/tiles?tab=` (`rolePermission(ViewRoles)`, the round in its contest), both `withAuthJsonOn`, every refusal JSON, Matching files' Disqualified and lines tabs a JSON 404, by the page's offset (`Pager.offsetOf`, Long, capped), no files while the round's files are searched; the list at a file `…/files/at/:pageId` (a redirect to its page at `n`, `#file-` or `#top-`), the address `tile-loader.js` keeps, unchanged; one tile snippet for the page and the batch (`snippets/contestTiles`); `GalleryChunkSimulation`'s organizer scenario. Left for a later step: "Show earlier files" loading above by `before=`, the pager's previous/next links following the top section, the cap's measurement (G-5b), and a keyed continuation for the lists that still go on by the page's offset (all the jurors' votes, and a juror's sub-region list, which joins the monuments; as Pages, a vote between batches can skip a file there: G-5b). <br>**The Pages / Continuous choice and continuous loading** for binary, by-rate and contest files (§3.6): the view-menu choice (default Pages) and its account column with a migration (next free number at merge); one-screen batches: the window-size cookie, client hints, `n` capped 10..80 and carried by every page link (Q15); the chunk routes, marker and JSON-only answers (§4); the carried key (`after=`/`before=` with `k=`) for every one-juror list, sub-regions included, and on the page routes; ranks and criteria per chunk; dropping duplicates; sections, next/earlier/skip links; history and the tile click's `atUrl`; navbar pager follow; DOM cap from G-0 (g) (Q18); the round review offered the same choice (Q22), with its Matching files chunk route (§4); the cut link's page by `n` (§3.6). Gatling: chunks keyed and not, binary and by-rate. | L (6 days) |
| **G-5b** | **Spike 2026-12-26 in #643** (a draft, not merged; §9.9): Continuous as built against `content-visibility: auto` on the tiles, our own windowing (whole rows far from the window swapped for a spacer of their height) and TanStack Virtual's core (MIT; rows made from CSS's layout, placed by the library), on the fixture's real gallery at 24, 240, 480 and 960 tiles, Chromium slowed 4× and Firefox. The cap: 480 holds (the slowed Chromium's frame p95 50–67 ms, a vote's INP 120–152 ms; at 960 p95 133–167 ms and a vote up to 688 ms). Our own windowing keeps every behaviour checked (the place on a resize, reload and Back, the address, Tab and Shift+Tab) in 219 lines; the library (46.6 KB minified with its glue, a bundler's define needed) loses the place on a resize, the address, Back's mark and the focus on Shift+Tab. Both bring a vote's INP at 960 to 64–120 ms, but neither smooths the slowed Chromium's scroll nor saves memory (the rows are kept), and both lose find in page and the accessibility tree's view of the rest of the list. `content-visibility` alone helps only a vote at 960, in Chromium, and CDP's accessibility tree loses its skipped tiles' links. Proposed: keep Continuous as is, cap 480, no third choice; **the decision is the maintainer's**. <br>**Windowing spike** (Q16, Q18): a windowing library against our own windowing on the fixture (code size, resize, scroll anchoring, keyboard and screen readers); the result decides whether windowing becomes a third choice beside Pages and Continuous; it also rechecks the Continuous cap. No product code merged. | S (1–2 days) |
| **G-6** | **Remove Unite Gallery and the by-rate grid's old markup:** `unitegallery.js`, `ug-theme-tiles.js`, both stylesheets, `galleryScripts.scala.html`, `gallery-init.js`, its images, the `ug-*` and `li.gallerybox`/`img.cropped` rules in `main.css`, `unitegallery-patches.test.js`, `unitegallery-alt.test.js`, `gallery-init.test.js`. Also: the `NOTICE` entry, `RawHtmlSinksSpec`'s exemption, dependencies §7 and T4, and `docs/vendor/unitegallery.md` (to `docs/history/`). The T1 tile-star path goes too (Q21, decided). | S (1 day) |
| **G-7** | **CSP `style-src` without `'unsafe-inline'`**: templates to classes, one release Report-Only, then enforce (§3.10). | S–M, over two releases |

**Order notes:**

- **G-0 first** (the maintainer's start, 2026-12-23): measurements only, no product code.
- **G-1a after `fix/image-cache-writes` has merged.** That PR, in flight on 2026-12-23, changes
  `LocalImageCacheService.saveResized` and `evict`, which G-1a's miss rule and cleanup build on.
- **G-1a first of the product steps:** server only, so every later step renders per scheme from
  its first release.
- **The parallel-tests plan's `image-cache-split` comes after G-1a.** That plan is
  `docs/plans/2026-12-23-parallel-tests-next.md`, on its PR #579 at the time of writing. The step
  moves `LocalImageCacheServiceSpec`'s widths and retry examples to specs of their own, with the
  backoff injected. G-1a changes those widths and their examples, so the split moves G-1a's
  examples, not today's.
- **G-1b before G-2 and G-3:** by-rate is already ours and server-rendered, so it is the shared
  tile's lowest-risk first user. The partial, layout, captions, `srcset` and schemes meet real
  jurors (rated rounds) before the vote-heavy binary galleries move.
- **G-2 before G-3:** contest files have no votes.
- **G-4 before G-5:** G-5's Back behaviour relies on the mark.
- **G-6** only after G-2 and G-3 have run in a real contest round for a few days.
- **G-5b** after G-5, once the continuous mode has run with real jurors.
- **A proxy-miss queue (Q24)** is a separate small PR, only if G-0 (c) or G-5 shows stalls (decided). Done in
  #611 (2026-12-24).
- **Open before the release of G-1a (C5):** the two schemes compared locally, on a restored
  production dump, with the switch and the switch-back (#601). If that leaves questions about
  production, a root-only override of the scheme for the session (a cookie; not stored, no
  migration, never seen by jurors) is added before the release, after (6) and before G-1b. Not
  built until then.

## 6. Test plan

**Scala (specs2/munit), per step:**

**How new specs are written** (testing practices, added since the plan was written):

- **Scoped bases.** Every new spec on the database, in every G step, starts on the scoped bases:
  `ScopedAppDbSpec`, `ScopedDbSpec` or `ScopedRollbackDbSpec`, with its `parallelReason`
  (testing §2.7a). Each example uses its own rows, ids, Commons keys and log lines, so its examples
  run at once. Use a plain `AppDbSpec` or `DbSpec` only where the spec must read every row, with
  the reason. A view spec with no database (`GalleryTileViewSpec`) says why its examples may run
  at once.
- **Fixtures** take their ids from the database (the id an insert returns), never a fixed contest
  or round. Emails, names and Commons page ids are unique per example (the maintainer's rule,
  2026-12-20).
- **Sessions:** a spec uses its base's session. Readers take the caller's session with no default
  (explicit sessions).
- **No spec checks the text of code:** a spec checks behaviour and rendered output (testing
  §4.1a). The existing security guards (`RawHtmlSinksSpec`, `InlineScriptHashesSpec`) are updated
  as this section says.
- **A rule with a pure spec** (the ratio class, `sizes`, the scheme's widths, the batch size `n`)
  is checked as values. Specs through the app keep one example per call site, proved by mutation,
  plus every authorization and negative case (testing §1.6a).

- **New `GalleryTileViewSpec`** (the partial, for each set of options):
  - The link's `href` is `largeUrl`; `alt` is the title escaped once ("Video:" for a video).
  - The `img` has `width`/`height`, `loading`, `decoding` and `sizes` =
    `ImageUtil.resizeTo(w, h, 247)`. A file less than 247 px high has `wlx-tile-small`, its
    own `width`/`height`, and `sizes` = its width.
  - **The ratio class** is the file's ratio rounded **down** to 0.05, clamped to 0.30–4.00. So
    the tile is never proportionally wider than the file, and `sizes` ≥ the tile's widest.
  - Its `srcset` holds only proxy URLs:
    - the current scheme's three widths, or the standard 250/330/500/960, plus 1280 for files
      wider than 1.9:1;
    - only below the file's width;
    - none for a file narrower than the smallest, or of width 0.
  - A deleted file's `srcset` lists only the widths given as on disk: no original upload URL,
    no Wikimedia URL.
  - **Options:**
    - `thumbs` gives buttons with `aria-pressed` and an existing `aria-describedby` target;
    - `stars` gives the caption's `.wlx-byrate-stars` with its data attributes;
    - `caption = rank` gives the rank line as `galleryByRate` renders it today, the criteria
      averages included;
    - `tally` gives the chip;
    - the chips sit overlaid or in the caption per option.
  - The deleted badge is outside the link, with `rel="noopener"`, next to the "Request
    undeletion" link (Commons:Undeletion requests).
  - **A one-criterion round's tile** shows stars and no criterion name; the name is in the top
    bar's round menu.
  - **Info wider than the image:** a narrow portrait tile with 10 stars or full chips has a width
    of at least the info's minimum, the image is centred at its own width, and the info is not
    clipped (browser test, G-1b).
  - **No `style=` attribute** anywhere, and **no `id` equal to a page id**.
  - A title with `<`, `"`, `'` and `&` stays text.
- **New, for the choice (G-5):** the view menu's Pages / Continuous choice defaults to Pages,
  is saved per account by a CSRF-protected POST, is read back with the page, and a refused or
  signed-out POST changes nothing.
- **Updated:**
  - `GalleryByRateViewSpec`, `CriteriaResultsViewSpec`, `HeadingsViewSpec`: the rank line, stars
    and averages, now inside tiles; a juror's own stars only per `TileStars.round`.
  - `GalleryDescriptionViewSpec` (single escape), `GalleryTileStarsViewSpec` (per Q21).
  - `ContestFilesPageSpec`, `ContestFilesMonumentSpec`.
  - `CommentsFilterSpec`, `JurorCommentsReportSpec`, `VoteTimeOrderSpec`, `ViewMenuSpec`,
    `NavbarMenusSpec`.
  - `ChipFixturesSpec`, `PagerSpec`, `RoundListSpec` (the batch size `n`: capped 10..80, the
    default for a missing or bad value, one rule for every tile gallery; the cookie and client
    hint order) and `PagerSpec` (every page link, the navbar pager's included, carries `n`;
    `atUrl` / `listAtId` honour it, so Back lands on the same page after a window change).
  - `LargeViewFixturesSpec` and `LargeViewSideSpec`: the thumbnail bar per scheme (G-1a).
  - More specs read the galleries' markup since the plan was written. Each step updates those its
    markup touches:
    - Scala: `CommentsReportSpec`, `CriteriaResultsPageSpec`, `AverageRulePagesSpec`,
      `CutPickerFormReadSpec`, `GalleryOrderSpec`, `GalleryRegionsSpec`, `NavbarMenusReadSpec`,
      `RoundCriteriaSpec`, `RoundFilesPageSpec`, `RoundFilesLinesSpec`, `RoundFrameSpec`,
      `RoundSetupStepsSpec`;
    - Jest: `worst-mark.test.js`;
    - Playwright: `rating.spec.js`, `cut-picker.spec.js`, `criteria-form.spec.js`,
      `theme.spec.js`, `topbar.spec.js`.
    They read `gallerybox`, `#gallery`, `wlx-byrate-*` or the cut divider.
- **New `GalleryChunkSpec`: authorization equals the page's.** A table run against the page and
  the chunk URL, for the binary gallery and by-rate, as JSON for the chunk:
  - a juror's own list → 200;
  - another juror's list as a juror → refusal (JSON, not the `viewAsRefused` page);
  - all jurors' (`asUserId` 0) as a juror → refusal (JSON);
  - another juror's as an organizer → 200, but not for a juror outside the round (404);
  - a round of another contest → 403 JSON;
  - an inactive membership → 403 JSON;
  - a stopped round / one being distributed / a stopped juror → the state (JSON);
  - paused → 409 `round_paused`;
  - signed out → JSON 401;
  - round 0, no such round, no such contest, an unknown view → JSON 404;
  - a juror on the contest files chunk → 403 JSON.
  No refusal carries `X-Wlx-Chunk`; every chunk does.
- **The tile's options follow the viewer**, on the page and in the chunk:
  - an organizer viewing one juror's list gets `votes = none`: no thumbs, no clickable stars,
    only the read-only vote chip or rate;
  - a juror viewing their own list in a stopped round gets `votes = none` too;
  - only a juror's own active round gets `thumbs` or `stars`.
- **More chunk cases:**
  - no change to `current_contest_id`;
  - `Cache-Control: no-store`, no sort cookie;
  - `hasNext` right at the end;
  - no count query beyond a ranked list's `rankCounts` (a query counter);
  - the contest files `tiles` route not taken as a page id;
  - a by-rate chunk's ranks match the same files' ranks on the full page;
  - a criteria round's chunk has the averages.
- **Keyset continuation** (in `GalleryChunkSpec` or `RoundListDbSpec`):
  - under Unrated, vote the first chunk's files, then follow its next link: it starts at the
    next unvoted file;
  - the same in a **sub-region round**;
  - in by-rate, latest-vote and oldest-vote order, vote the chunk's last tile, then follow its
    next link: it continues after that tile's old place, nothing repeated or skipped;
  - a **juror's by-rate list in a rated round**: change the rate of the chunk's last file, then
    the same check;
  - file order, the same;
  - "Show earlier files" by `before=`: the `n` files before the first tile, in order;
  - "Distribute new files" adds rows: no file twice across a juror's chunks;
  - a wrong number of `k` values, or a bad type → JSON 400;
  - a `k` with a quote is only a value (bound parameters).
- **Size schemes** (G-1a):
  - **`GlobalSrcSetSpec`**:
    - `tileSrcSet`, `boxSrcSet` and `stripSrcSet` per scheme and aspect ratio;
    - the current scheme's widths ≥ 1x/1.5x/2x of `sizes` for aspect ratios 0.3–4;
    - width-0 and narrow files.
  - **`GlobalLargeImageSpec`**: the large view's own image unchanged.
  - **`ImageProxyWidthSpec`:**
    - every width of both schemes is served without a redirect;
    - **any width on disk is served** even if it is in neither scheme (a deleted file's old
      size);
    - **a miss on a width in both schemes** (a 4:3 file's 500, a 1:1 file's 250) fills the
      **current** set and fetches no 960;
    - a miss on a standard-only width fills the standard set;
    - **filling the second set when the first is cached** scales from the cached files and
      makes no Wikimedia request, unless a wider width is needed.
  - **New `LocalImageCacheCleanupSpec`**:
    - a directory holding **only standard files (330, 500)** loses nothing;
    - a directory holding both schemes loses nothing;
    - an odd width (400) is deleted, **unless it is the directory's widest file**;
    - **a directory holding a single odd-sized file keeps it** (a file deleted on Commons, not
      yet marked);
    - a marked deleted file's directory is untouched, odd widths included;
    - **if reading the deleted files fails, nothing is deleted and no marker is written**;
    - the v2 marker runs the cleanup once.
  - **`largestCachedWidth` by disk:**
    - a 3:4 deleted file whose directory holds only the current scheme's widths gets 375, not
      500;
    - one holding only standard widths gets its widest;
    - its large view renders.
  - **The scheme read:**
    - `ContestJuryJdbc.thumbSizes` and its cache;
    - a flip clears the contest's entry;
    - the large view's thumbnail bar follows it;
    - `ApiSpec` and `JsonFormat` are unchanged.
  - **The switch:**
    - "Download images locally", for the contest or a round, fills missing files at the current
      sizes and never flips the column (Q8);
    - a completed "Switch to standard sizes" run flips the column, even with per-file errors;
    - an interrupted run, or a restart during it, doesn't flip it;
    - the switch scales from cached images that are wide enough and downloads only files
      without one; it requests the standard set explicitly, so a width in both schemes fills the
      standard set;
    - 960 and 1280 px files are stored on demand, not by the switch (Q11);
    - **screen profile:** stored per account, coarse values only; a distribution (new round,
      top-up, Add a juror, Distribute new files) queues the paced prefetch for a juror with a
      profile, and a juror without one gets it on the first visit; a legacy contest queues
      none;
    - new contests are `legacy` before G-3 and `standard` from G-3;
    - the migration leaves existing ones `legacy`;
    - the switch button shows the cost text on a `legacy` contest, and is absent on a `standard` one.
- **`ContentSecurityPolicySpec` and `InlineScriptHashesSpec`** stay green. `RawHtmlSinksSpec`
  gains `DOMParser`/`parseFromString` and lists `gallery-tiles.js`, then loses the vendored
  exemption in G-6.

**Jest (jsdom):**

- **New `gallery-tiles.test.js`:**
  - `error` → `wlx-thumb-failed`, and an already-failed image is marked at start;
  - the chunk fetch sends `X-Requested-With: XMLHttpRequest` with the link's cursor, one at a
    time;
  - a response is inserted only with `ok`, `text/html`, `X-Wlx-Chunk: 1` and exactly one
    section;
  - JSON refusals stop loading with their text; other failures show the generic text and leave
    the link;
  - `DOMParser`, so no script runs from a chunk;
  - duplicates are dropped;
  - `addListStars` runs on a by-rate chunk;
  - `replaceState` follows the top section;
  - a plain click sets `atUrl`, a modified click doesn't;
  - the end link doesn't auto-load while focused;
  - the cap holds;
  - none of this runs in Pages mode;
  - the cap comes from the measured value (G-0 (g)).
  - "earlier" keeps the view in place.
  IntersectionObserver is faked.
- **`file-anchor.test.js` (extended):**
  - the fragment marks the tile;
  - it scrolls only if the tile is out of view;
  - `navigate` scrolls; `back_forward` scrolls when `scrollRestoration` is `'manual'` and not
    otherwise; `reload` never scrolls, even with a file fragment;
  - in Continuous, it waits until the chunk holding the tile is inserted, then scrolls once;
  - an unknown id does nothing.
- **`tile-votes.test.js`:**
  - reworked to element tiles: the six click cases, pressed, busy, the vote-time chip, errors;
  - `addListStars` inside `.wlx-tile` captions, and the hint.
  The coverage thresholds stay.

**Playwright, Chromium, Firefox and WebKit:**

- **`voting.spec.js`:**
  - Tiles are found by role (`link` with the title, `button` "Selected" / "Rejected").
  - **The by-rate cases** (rate with stars in the list, the hint, chips under the image) run on
    the shared tile from G-1b.
  - The existing checks stay: vote, toggle, 24 px hit areas in both modes, chip links.
  - `organizer.spec.js`, `pages.spec.js`, `navbar.spec.js`, `access.spec.js` and
    `large-side.spec.js` follow the markup change where they touch `gallerybox` or tiles.
- **Keyboard:**
  - Tab to the tile link, and Enter opens it;
  - Tab to ✓/✗ (visible when focused) and Space votes;
  - Tab to the stars in a by-rate list;
  - the buttons' description is the title;
  - Ctrl+click opens a new tab;
  - the skip link and Tab past the end link reach the footer.
- **New `gallery-scroll.spec.js`**, for the binary gallery and a by-rate list:
  - scrolling loads the next chunk and the URL changes;
  - under Unrated, vote every tile of the first chunk, then scroll: the next chunk starts at the
    next unvoted file, no tile twice;
  - in latest-vote order, and in a rated by-rate list, change the last tile's vote, then
    scroll: no jump back;
  - open a file, then browser Back: the same page, the tile marked; Esc gives the same;
  - Back to a far tile scrolls to it and marks it, by the browser's Back button and by the large
    view's Back link and Esc; a tile already in view causes no scroll; a reload of the URL with
    the fragment does not scroll;
  - `scrollY` stays 0 on a plain load;
  - with JS disabled, the tiles and the "Next files" link work.
- **Sharpness, per engine, for both schemes** (the expectation fixed from G-0 (e), §9.5: Chromium and Firefox
  alike; corrected in G-1b):
  - **every engine, either scheme:** the narrowest candidate whose width reaches `sizes` × DPR, else the widest
    (`currentSrc`); in the current scheme DPR 1 takes the `resizeTo(250)` width, DPR 1.5 the `resizeTo(375)` width,
    DPR 2 the `resizeTo(500)` width; in the standard scheme a 4:3 file at DPR 2 takes 960w;
  - **WebKit:** not measured (§9.8 item 6); asserted to the same rule;
  - **as built in G-1b** (`gallery-tiles.spec.js`): the rule at DPR 1 and 2 on the fixture's by-rate list, in the
    current scheme (the fixture's); the standard scheme's candidates are checked as values (`TileImageSpec`);
  - a panorama (5:1) at DPR 1 takes a candidate at least as wide as it is shown (1280w);
  - a file less than 247 px high is shown at most at its own size;
  - only proxy URLs appear;
  - with three files, the row is 200 px high, not stretched;
  - at DPR 1, no image is shown wider than its `currentSrc`'s natural width. At DPR 2 that
    holds for Firefox, while Chromium may show the next lower candidate (Q12).
- **CSP:** no `securitypolicyviolation` on every gallery page; with Report-Only in G-7.
- **Screenshots:** `docs-screenshots.spec.js` and `ui-shots.py` redone (by-rate in G-1b, the
  rest in G-2/G-3).

**Performance:**

- **Gatling, on the 38k fixture:** `JurorGallerySimulation` with chunk scenarios for the binary
  gallery and by-rate. Pages 1, 100 and 900 by carried key (a juror's list, also in a
  sub-region round) and by `OFFSET` (all jurors'); the page versus its chunk. Per-query SQL
  debug logging is off for both variants, and absolute deltas and run variation are reported
  separately.
- **Browser:** G-0's measurements repeated after G-1b, G-3 and G-5.

## 7. Risks

- **R1. The galleries look different.**
  - The binary galleries' last row is no longer stretched, and wide or tall files crop
    differently.
  - **The by-rate list changes from equal boxes to rows.**
  - The screenshots and the juror guide's pictures change.
  - Mitigation: by-rate first (G-1b), with screenshots in the PR for the maintainer. Q14 is
    decided: no view keeps a different look.
- **R2. Voting regressions** in G-1b (stars) and G-3 (thumbs). Mitigation: the browser tests
  already vote in both kinds of list in three engines; they are reworked in the same PRs.
- **R3. Skipped or repeated files while voting.** `OFFSET` chunks skip files under a vote filter,
  and a cursor re-read at request time jumps back after a vote.
  - Mitigation: the key carried in the URL for every one-juror list, duplicates dropped, and the
    Unrated, sub-region and per-order tests.
  - The organizers' all-jurors views and contest files keep `OFFSET`, where a skip or a
    (dropped) repeat is possible while others vote or import.
- **R4. Cache, schemes and deleted files.**
  - A cleanup bug could delete thumbnails of files gone from Commons, marked or not yet marked.
    Mitigation:
    - the cleanup reads the deleted files first or does nothing, and skips their directories;
    - it never deletes a directory's widest file;
    - the aspect-only rule keeps both schemes;
    - specs cover each case.
  - The v2 marker makes the first start after deploy walk the cache once. Not measured in G-0: the
    fixture's cache was too small (§9.6). Timed in G-1a on a synthetic cache of a full contest
    (38,370 directories, 268,590 files): 5.1–5.4 s warm, after the registry's own walk, in the
    background (§9.6); a lower bound (hard links of a few small JPEGs share their inodes in the page
    cache): production's log line gives the real figure.
  - **A rollback past cleanup v2** (#593): an older release sees the `v2 …` marker, which differs from
    its own, and runs v1's cleanup once: it deletes every standard width that isn't also a legacy one,
    and doesn't skip the directories of files deleted on Commons. Harmless before PR 5 (the standard
    sets are only the proxy's on-demand widths); once PR 5 is deployed it would delete switched contests'
    standard sets, the only copies of deleted files' among them. So, once PR 5 has been deployed, a
    rollback past #593 needs a cache backup, or the older release's marker written first (deployment.md,
    "Before rolling back past the two thumbnail schemes"), besides the switches' step below.
  - **A rollback past PR 5** (the switch, a `contest_thumb_switch` job, C1): a release before it has no
    handler for the job, so a queued or running switch never runs there and can't be cancelled; its
    contest stays as it was, since only the job's last step flips it. A rollback past PR 5 alone, to a
    release from #593 on, needs only each switch let finish or cancelled first (deployment.md, "Before
    rolling back past 'Switch to standard sizes'"): that release's cleanup is v2, which keeps the
    standard sets. A switched contest stays standard in a release from #594 on, which reads
    `contest_jury.thumb_sizes`, unless switched back first ("Switch back to legacy sizes", C4, which
    needs no job and so nothing on rolling back); one from before #594 (V127) asks for the legacy widths again, which its
    files keep (Q13), and before #597 shows a deleted file cached only in the standard widths as a broken
    tile.
  - **A switch that turns out wrong for a contest** is undone on the files page, without a release:
    "Switch back to legacy sizes" (C4) flips it back at once. Most files' legacy widths are on disk
    (both schemes' files stay); a file with only its standard set (imported after the switch, or not
    shown before it) is fetched from Wikimedia once, on its first view: the miss fills its legacy set,
    whose widest is wider than the standard set's 500 (`ThumbSwitchBackPagesSpec`). A later switch
    forward again finds its standard sets cached.
- **R5. Disk.**
  - Contests that switch keep their current-scheme files (Q13) and add the standard set. The
    960 px files (about 150 KB each) are stored for the jurors who need them (Q11), so the disk
    grows with use; the earlier figure of about 6 GB for 38k files is unmeasured and holds only
    if every file's 960 is stored. G-0 (f) measures. Measured (§9.6): about 7.8 GB for the
    current set and 4.0 GB for the standard set; a 960 is about 265 KB.
  - A `legacy` contest's misses never fill the standard set, since the current set is checked
    first.
  - Mitigation: switching is per contest, explicit and costed on its button; the images page
    shows the cache size.
- **R5a. Switching takes time.** "Switch to standard sizes" scales most files here and
  downloads those without a wide-enough source, throttled at 10 a second. The count is
  unmeasured until G-0 (f); the button and the admins' guide show it. Measured (§9.6): 45 % of
  the fixture's files (the portraits), about 29 minutes.
- **R6. Wikimedia load.** All sizes are fetched by the server, from its one IP, never by the
  browser (§3.4). A batch can burst up to 80 proxy misses, and a 429 backoff stalls those tiles.
  Mitigation: the paced prefetch at distribution time (§3.5) means most sizes are cached before
  a juror opens the round; lazy loading limits the remaining misses to tiles near the view;
  G-0 (c) measures; Q24's queue only if stalls are observed. Measured: §9.3, proposal §9.8; the queue built in
  #611 (§9.8 item 2).
- **R7. History and Back differ by engine.** bfcache is usually not used for `no-store` pages,
  but engines differ. The design relies on neither bfcache nor scroll restoration, and the
  browser tests cover Back in three engines.
- **R8. WebKit's `srcset` choice on zoom** may not change. Zoomed WebKit then stays at the DPR's
  candidate, still sharper than today's single 250 px image.
- **R9. Page numbers change meaning.** A page is one screen of tiles (`n`, Q15), so page
  numbers depend on the screen, and by-rate used to have 15 files per page. Every page link
  carries `n`, so a reloaded or shared link means the same files. Low impact: the pager always
  lands somewhere valid, and `atUrl` links are by file.
- **R10. Nominal page numbers.** After in-page votes under a filter, the URL's page and the
  navbar's range can be off until a reload. A tile click uses the file's `atUrl`, so Back is
  exact.
- **R11. The carried key is client input.** It is parsed by column type and bound as parameters,
  and it selects only another slice of the viewer's own list. Specs cover a bad count, a bad
  type and a value with a quote.
- **R12. Narrow portrait tiles with long info lines** (10 stars plus the rate text, or the
  chips) are widened to the info's minimum, with grey beside the image and nothing clipped
  (Q14). That is a visible change in rated rounds, checked in G-1b's screenshots.
- **R13. Chromium at DPR 2 in the standard scheme** shows tiles at 1.5–1.8x, slightly soft,
  where the current scheme gives 2x (Q12).
- **R14. Ratio classes crop a sliver.** Rounding the ratio down to 0.05 crops up to one step at
  the sides (under 4 % for 4:3), in exchange for a layout without script.

## 8. Questions and decisions

Each question was asked on its own. **All are decided** (the maintainer, 2026-11-19 to
2026-11-23); the decisions are applied in the sections they affect.

- **Revisit later:** Q25 (after a juror trial), and the Continuous cap (about 480 tiles since G-0,
  rechecked in G-5b). Q12 is moot since G-0 (§9.8, decided 2026-12-23).

**Decided after the 2026-12-23 check** (code that landed after the decisions, or a decision that
meets code it did not mention; the maintainer, 2026-12-23: C1 (a), C2 (b), C3 (b)):

- **C1. Should the switch and the prefetch be jobs?** (§3.5) db §5.5a says long work runs as a
  `job` row: a lease, Cancel and Retry, and a resume after a restart. "Download images locally"
  does not follow it today: it runs in memory and is lost on a restart (§1.2). The switch was
  decided to flip only when its run completes, with no flip after an interruption or a restart
  (Q8, Q9, 2026-11-23).
  - (a) Both as jobs. The switch resumes after a restart and flips when it completes, and the
    prefetch is paced by its steps.
  - (b) Both in memory, as the download is: an interrupted switch is started again by hand.
  - Either way, it flips only on completion.
  - **Decided 2026-12-23: (a), both as jobs** (db §5.5a). "Download images locally" stays in memory
    for now (outside this plan).
- **C2. The cleanup's "never the widest" against the 3840 cap.** (§3.5) Since #552 (2026-12-22)
  the cleanup deletes every cached file wider than 3840. v2's "never delete a directory's widest
  file" (the safety for files deleted on Commons but not yet marked) would keep a directory's
  widest file even when it is wider than 3840. Production's first start after #552 deletes those
  files before v2 exists, so this matters only for a cache restored from before #552.
  - (a) The widest file is kept, whatever its width.
  - (b) A file wider than 3840 is deleted when the directory holds a narrower one, so the
    directory keeps a copy.
  - **Decided 2026-12-23: (b).** #552's cap wins wherever a narrower copy is left; a directory
    whose only copy is wider than 3840 keeps it, since that copy may be the only one of a file
    deleted on Commons and not yet marked, which the proxy could not fetch again.
- **C3. Which page the undeletion link opens.** (Q7, §3.1) The tile's "Request undeletion" link
  was decided to lead to Commons:Undeletion requests. A deleted file's large view in contest files
  already has an "Undelete on Commons" link to `Special:Undelete/<title>`
  (`Global.commonsUndeleteUrl`, since 2026-10). That page is for Commons admins; others see the
  deletion log. The plan did not mention that link.
  - (a) As decided for the tile, and the large view keeps its own link.
  - (b) Both lead to Commons:Undeletion requests.
  - (c) Both lead to `Special:Undelete`.
  - **Decided 2026-12-23: (b), both lead to Commons:Undeletion requests**, where anyone can ask;
    `Special:Undelete` restores only for Commons admins. `Global.commonsUndeleteUrl` changes with G-2.
    **Done in G-2 (#620):** `Global.commonsUndeletionUrl`, the one page for every file (its address holds nothing of
    the file), linked by the tile's "Request undeletion" and the contest file's large view, whose link says the same
    (`files.undelete.request`, in place of "Undelete on Commons").
- **C4. A way back from the standard sizes.** (§3.5, Q8) The plan had a contest switch one way.
  **Decided 2026-12-24 (the maintainer): "Switch back to legacy sizes" in #601**, for the same people
  as the forward switch (the contest's admins, root, a series admin): no job (the legacy widths stay
  on disk, Q13, and a miss fills at the contest's scheme: from a cached width wide enough for the
  whole set, else one download from Wikimedia), refused while a switch is queued or running, so a switch never flips a
  contest to standard after it is switched back; and a Retry of a failed switch is refused once a
  newer switch exists or the contest isn't legacy, so a stale one doesn't flip it either.
- **C5. Comparing the two schemes.** **Decided 2026-12-24 (the maintainer):** "Comparing the two
  schemes: tested locally first, on a restored production dump with the switch and the switch-back
  (#601). A root-only override of the scheme for the session (a cookie, not stored on the account,
  no migration, jurors never see it) may be added before the release if the local test leaves
  questions about production. A per-user setting for everyone is not planned." The override is not
  built; it is an open item before the release (§5's order notes).

**Terms used:**

- **srcset:** an image's list of sizes, from which the browser picks the one its screen and zoom
  need.
- **DPR (device pixel ratio):** screen pixels per CSS pixel: 1 on an ordinary monitor, 2 on most
  laptops' sharp screens, about 3 on phones; page zoom raises it.
- **Size scheme:** the set of thumbnail widths a contest's pages ask for and its cache holds:
  "current" (today's) or "standard" (Wikimedia's widths).
- **Keyset continuation:** asking for "the files after this place" in the list's order, the place
  written into the link when the page was shown, instead of "files 41 to 80".
- **Windowing:** removing far-away tiles from the page and keeping a blank space of their height.
- **Report-Only:** a CSP header under which the browser reports what a stricter policy would
  block, without blocking it.

**Decided (maintainer, 2026-11-19 unless stated):**

- **Q1.** Our own tiles, not lightGallery 3.
- **Q2.** No lightbox.
- **Q3.** Tiles are never enlarged beyond their thumbnail, short rows stay short, and only
  cached sizes are used: no direct Wikimedia requests from the tiles (maintainer, 2026-12-25: what
  tiles show is cached by this server). A small file's tile shows the file itself (its `src`, or its
  widest candidate since G-1b, §3.4, `Global.ownCandidate`), through the proxy at its own width,
  which caches it (#623).
- **Q4.** Two size schemes, chosen per contest: standard Wikimedia widths for the caches of new
  or re-downloaded contests; the current layout keeps serving existing caches (§3.5).
- **Q5.** Deleted files' thumbnails: show whatever is on disk (§3.4).
- **Q6.** They are never removed: no switch and no cleanup removes them, and the cleanup fails
  closed (§3.5).
- **Q7.** They are never fetched from Wikimedia. The deleted mark links to the file's Commons
  page, to see why, and a "Request undeletion" link leads to Commons:Undeletion requests
  (§3.1, §3.4).
- **Q8.** "Download images locally" never switches the scheme: it fills missing files at the
  contest's current sizes. Switching is a separate admin button, "Switch to standard sizes"
  (§3.5).
- **Q9.** Obsolete, merged into Q8. Switching scales the standard sizes from cached images that
  are wide enough and downloads only the files without one (decided 2026-11-23); the button
  shows the counts (§3.5).
- **Q10.** New contests are created with the current sizes until G-3 (§3.5).
- **Q11.** The 960 px files are stored on demand: prefetched, paced, for jurors whose coarse
  screen profile needs them, otherwise on a first miss (§3.5).
- **Q12.** Accept Chromium's slightly soft DPR-2 tiles in the standard scheme; revisit after
  G-0's measurements (§3.4).
- **Q13.** Keep the old-size files while any contest uses them (§3.5).
- **Q14.** One look everywhere, the justified rows. When a tile's info line is wider than its
  image (narrow or portrait files), the tile gets more width and spacing: tile width = max(image,
  the info's minimum), the image centred, nothing overlapped or clipped (§3.2).
- **Q15.** A batch is one screen: the script stores the window size in a cookie, the server
  renders every later page at that size (capped 10..80; Chromium viewport client hints where
  supported), the first visit and no-script default to about 24, and every page link carries
  `?n=…` (§3.6).
- **Q16, Q18.** Simple now: continuous loading downwards, "Show earlier files" and a cap set by
  measurement (G-0 (g), about 480 tiles as a placeholder). A later spike (G-5b) compares a
  windowing library with our own windowing (§3.6).
- **Q17.** Instead of a whole-tile zoom or magnifier, G-3's mock-ups try bigger Yes/No vote
  areas on tiles (the maintainer's idea; not decided beyond the mock-ups) (§3.1). **Mock-ups made
  2026-12-25 in #627** (`browser-test/mockups/vote-areas.mjs`, stylesheets laid over G-3's tile by the script only,
  nothing shipped): G-3 as built (the large view's buttons, a quarter of the way down), the same at 44 px, the image's
  lower half in two, a bar along its lower edge, and its left and right quarters, each on a 1280 px desktop (pointed
  at) and a 390 px touch screen, in the docs photos. For the maintainer to choose; until then G-3's stays.
- **Q20.** Covered by the Pages / Continuous choice in the view menu, remembered per person in
  the account (a migration, numbered the next free one at merge). The default is Pages; windowing
  may become a third choice later if it is not too complex to maintain (§3.6).
- **Q21.** Drop the unreachable tile-stars path (T1), in G-6.
- **Q23.** Remove `'unsafe-inline'` from `style-src` after one Report-Only release (§3.10).
- **Q24.** A queue for proxy misses only if stalls are observed (§3.6). Observed (§9.3); built in #611 (§9.8 item 2).
- **Q25.** A tile voted out of the list's filter stays shown with its new vote; revisit after a
  juror trial (§3.9).
- **One gallery** for every gallery view.
- **One-criterion rounds (2026-11-20, refined 2026-11-23):** the gallery shows stars like normal
  rated rounds; the criterion's name is in the top bar's round menu next to the round name,
  never on a tile (§3.1).
- **Q19.** The last-viewed mark on the comments report too: yes (2026-11-23).
- **Q26 (2026-11-23).** Keep scroll and add the mark: the tile galleries reuse master's
  `file-anchor.js` (Back/Esc scrolls to the file only when it is out of view, as the by-rate
  gallery and the comments report do) and also mark the returned-to tile. No jump button. This
  replaces the earlier "mark and jump button, no scroll by script" decision (§3.7).
- **Q22.** The round review offers the same Pages / Continuous choice as the other galleries
  (2026-11-23).

## 9. Measured (G-0, 2026-12-23)

Step G-0's results, items (a)–(g) of §5's table. Nothing in §1–§8 is decided by them; the
proposals at the end are for the maintainer.

**How they were taken:**

- **Server:** the fixture server (`UiShotsServer`, performance §1.7) at master 40205f7f, with live
  thumbnails (no `-Dui.images`), so every thumbnail went through the image proxy to Wikimedia as
  in production. Its cache was an empty folder of its own (`-Dwlxjury.thumbs.local-path`), and
  per-request timing was on (`-Dgatling.timing=true`). The production CSP was on, and the server
  used Wikimedia anonymously. Fixture: the 38,370 files of the Gatling CSV.
- **Browsers:** Playwright 1.64.1, Chromium 156 and Firefox 157, headless, on Linux, from the
  same machine as the server. Every number is from one run unless it says otherwise.
- **The tool:** `browser-test/measure/gallery.mjs` (performance §1.8). It prints JSON lines and
  is repeated after G-1b, G-3 and G-5 (§6). The (f) counts come from one-off probes over the
  fixture database's `images.width`/`height` and the cache folder. They are not kept, and their
  method is given below.
- **Profiles:**
  - desktop at DPR 1 and 2: 1440 × 900;
  - phone at DPR 3: 390 × 844 (`isMobile` in Chromium only);
  - a modest laptop for (g): 1366 × 768 at DPR 1, with Chromium's CPU slowed 4×.
- **Cold and warm:** "cold" is the first visit to a list page no earlier run had opened, so its
  files were not in the proxy's cache. "Warm" is the same page again in a new browser context:
  the server's cache is filled and the browser's is empty.
- **WebKit: not measured.** Playwright's WebKit build does not start on this host: it is missing
  system libraries, and installing system packages for it was ruled out. The CI browser job runs
  WebKit on the stub fixture, which has no live thumbnails and no measurement harness. WebKit's
  `srcset` choice (§3.4) is therefore still unknown. The proposals below say how it can be
  measured.

### 9.1 (a) The hidden lightbox fetches large images: yes

On every binary gallery page and every contest files page, Unite Gallery's unused lightbox loads
large images **directly from `upload.wikimedia.org`** (the large view's `srcset`, not the proxy):

- Chromium: 3 images per page (960, 1280 and 1280 px on the desktop), 580–1,454 KB;
- Firefox: 6 requests on a binary page (952–1,188 KB) and 3 on a contest files page
  (549–829 KB).

On the desktop at DPR 1 that is 4–5 times the bytes of the page's 15 tiles (desktop, DPR 1, Chromium: 228 KB of tiles
and 1,084 KB of lightbox on a binary page; 320 KB and 1,380 KB on a contest files page). The
by-rate list has no lightbox and loads none. The fetch happens on every visit, cold or warm,
since it is the browser's request, not the proxy's.

### 9.2 (b) Both the hidden `srcset` image and the tile's `src`: yes, at DPR above 1

Binary gallery, 15 files a page:

| Profile | Engine | Files fetched at two widths | Proxy requests | Tile bytes (warm) |
|---|---|---|---|---|
| desktop, DPR 1 | Chromium | 0 of 15 | 15 | 228 KB |
| desktop, DPR 2 | Chromium | 15 of 15 | 30 (warm), 45 (cold) | 977 KB |
| desktop, DPR 2 | Firefox | 15 of 15 | 45 | 1,332 KB |
| phone, DPR 3 | Chromium | 15 of 15 | 30 (warm), 45 (cold) | 1,139 KB |
| phone, DPR 3 | Firefox | 15 of 15 | 45 | 1,669 KB |

- At DPR 2 and 3 the browser fetches the template's hidden `<img>` at its 2x candidate and the
  theme's own tile `<img>` at the 1x `src`, and shows the 1x one (§1.3 item 4 confirmed). The
  tile bytes rise 4–7× over DPR 1 for no sharper picture.
- A cold page also counts up to 14 aborted requests: Unite removes the hidden images while
  their requests are still running.
- The contest files page (one `src`, no `srcset`) fetches each file once at every DPR.

### 9.3 (c) Time to the first tile and to all tiles

Time from navigation to the first and the last thumbnail painted. A list page of 15 files, cold
then warm, one run each (the matrix's other rows are in the tool's output, not repeated here):

| Page | Profile | Engine | Cold: first tile | Cold: all | Warm: first | Warm: all |
|---|---|---|---|---|---|---|
| Binary gallery | desktop, DPR 1 | Chromium | 23.3 s | 23.3 s | 0.35 s | 0.35 s |
| Binary gallery | desktop, DPR 1 | Firefox | 11.1 s | 11.0 s ¹ | 0.48 s | 0.48 s |
| Binary gallery | desktop, DPR 2 | Chromium | 29.4 s | 29.4 s ¹ | 0.32 s | 0.32 s |
| Binary gallery | phone, DPR 3 | Chromium | 17.1 s | 17.1 s | 0.33 s | 0.33 s |
| Binary gallery | phone, DPR 3 | Firefox | 23.9 s | 23.9 s | 0.84 s | 0.84 s |
| By-rate list | desktop, DPR 1 | Chromium | 0.53 s | 16.8 s | 0.35 s | 0.50 s |
| By-rate list | desktop, DPR 1 | Firefox | 0.53 s | 14.7 s ¹ | 0.18 s | 0.30 s |
| By-rate list | desktop, DPR 2 | Chromium | 0.66 s | 20.5 s | 0.25 s | 0.29 s |
| By-rate list | phone, DPR 3 | Chromium | 0.55 s | 5.4 s | 0.50 s | 0.58 s |
| Contest files | desktop, DPR 1 | Chromium | 25.0 s | 25.0 s | 0.45 s | 0.45 s |
| Contest files | desktop, DPR 1 | Firefox | 24.8 s | 24.8 s | 0.29 s | 0.29 s |
| Contest files | phone, DPR 3 | Firefox | 18.2 s | 18.2 s | 0.63 s | 0.63 s |

¹ some thumbnails failed or were aborted; "all" is the last image that settled.

- **§1.3 item 1 is confirmed.** On a Unite page, the first tile shows when the slowest one has
  loaded: cold, a binary or contest files page is blank for 11–32 s, then shows at once. The
  by-rate list (ours, lazy since #150) shows its first tile in about 0.5 s on the same cold
  cache, and the rest as they arrive.
- **Warm, every page is fast:** 0.2–1.2 s to the first tile in both engines.
- **Why a cold page takes so long:**
  - In the server's timing log over all the runs, 1,364 of 1,882 proxy requests took under 100 ms (cached).
  - 337 took over 1 s: a miss, median 11.5 s, 90th percentile 21.3 s, longest 44.6 s.
  - The browser opens 6 connections to the server, so 6 misses run at a time and the rest wait
    in the browser.
  - The server log shows 6 misses that gave up after 3 attempts on 429 and were redirected to
    Wikimedia (303), and 11 that failed with 404 (files renamed or deleted on Commons since
    the CSV).
  - A miss fetches the Wikimedia step at or above the widest cached width: 960 for a landscape,
    500 for a portrait (§9.6).

**A cold, fast scroll** (contest files, Chromium, desktop DPR 1). N thumbnails of pages no run
had opened were requested at once, as a fast scroll through a continuous list would ask:

| Thumbnails at once | First | Median | 90th percentile | Last | Failed |
|---|---|---|---|---|---|
| 24 | 0.57 s | 14.4 s | 35.9 s | 37.8 s | 0 |
| 80 | 0.01 s | 65.5 s | 124.7 s | 132.4 s | 0 |

- No tile stalled for good: every request ended. A tile that gave up after its 429 retries was
  answered with a redirect to Wikimedia, and the browser then loaded it from there.
- The proxy filled about 0.6 files a second: 6 misses at a time, about 10 s each, with 429
  backoffs among them. At that rate a batch of 80 cold tiles takes two minutes to fill.

**Again with the Q24 queue (#611, 2026-12-24).** The same command before and after the gate (§9.8 item 2), one run
each, the fixture server as above at master 65923514 and on the PR's branch (`wlxjury.thumbs.fetches` 3,
`rate-per-second` 10), each with an empty cache folder of its own, `burst --first-page 600` before, `700` after and
`800` after the review's fixes (one deadline a miss, a cold miss straight to the gate, decode and scale in one task),
so that each met files the proxy hadn't cached:

| Thumbnails at once | Run | First | Median | 90th percentile | Last | Failed |
|---|---|---|---|---|---|---|
| 24 | before | 0.66 s | 12.2 s | 25.1 s | 26.2 s | 0 |
| 24 | after | 0.56 s | 13.3 s | 26.3 s | 28.4 s | 0 |
| 80 | before | 0.27 s | 53.7 s | 105.8 s | 133.6 s | 0 |
| 80 | after | 0.36 s | 54.6 s | 108.4 s | 111.3 s | 0 |
| 24 | after the review | 1.50 s | 17.8 s | 30.2 s | 31.5 s | 0 |
| 80 | after the review | 0.28 s | 54.1 s | 105.4 s | 119.3 s | 1 |

- The server's timing log, of the 104 thumbnail requests of each run: before, 97 answered 200 and 7 redirected to
  Wikimedia after three 429s; 51 took over 1 s (median 13.5 s, 90th percentile 26.2 s, longest 35.0 s). After, the
  same 97 and 7; 49 over 1 s (median 12.6 s, 90th percentile 26.9 s, longest 29.2 s). No miss waited out its 20 s.
  After the first review: 83 answered 200, 20 redirected to Wikimedia and 1 was a 404 (a file whose 960 px
  thumbnail Wikimedia doesn't have: the 80's one failure); 78 over 1 s (median 12.2 s, 90th percentile 14.3 s,
  longest 24.9 s). One run of each state can't tell a change from the run's own spread; the three runs below can.
- The first two runs: no change a burst from one browser can show, but the last of 80 (134 s, then 111 s). Chromium
  opens 6 HTTP/1.1 connections, so the server sees at most 6 misses at once, as in G-0: the gate holds three of them
  for a slot, and the newest-first order and the wait's bound don't come into play. They do when more misses arrive
  at once than the gate lets through: several jurors on a cold round, or a browser over HTTP/2 (whether production's
  Apache offers it is wlxjury-infra's).
- **The 429s stayed:** Wikimedia still refused 7 misses after three attempts at three at a time and about 0.7 files a
  second, far below `rate-per-second`; its limit counts misses per address over time (§9.5), not the misses at once.
  What would answer it is a pause of the whole gate for a 429's `Retry-After`, not of the one download: not built
  (a proposal for the maintainer).

**Three runs each, after the second review (#611, 2026-12-24).** The miss answers once its width is encoded, its
other widths written after the answer. Master at db80ce19 (#610, the branch's base) and the branch alternating, each
run on a fresh fixture server with an empty cache folder, `burst --sizes 24,80` at `--first-page` 900 to 1000 in steps
of 20, so that no run met a file an earlier one had asked Wikimedia for. The median of the three runs, their range in
brackets:

| | Master | Branch |
|---|---|---|
| 24 at once: median tile | 13.0 s (12.7–14.1) | 15.9 s (15.7–18.8) |
| 24 at once: last tile | 28.4 s (28.2–33.6) | 35.1 s (30.2–45.7) |
| 80 at once: median tile | 54.4 s (52.6–55.6) | 48.2 s (43.2–57.8) |
| 80 at once: last tile | 115.3 s (107.7–116.0) | 108.2 s (101.8–120.8) |
| Failed tiles | 0, 1, 0 (the 1 a 404) | 0, 0, 0 |
| Server: thumbnail requests over 1 s, of 104 | 58 (52–67) | 71 (68–87) |
| Server: 90th percentile of those | 25.4 s (24.5–25.7) | 15.1 s (14.7–15.3) |
| Server: longest | 29.0 s (28.0–34.6) | 31.6 s (30.9–40.5) |
| Server: redirected to Wikimedia | 3 (2–6), at 23–26 s | 11 (10–12), at 11–20 s |

- **What the branch buys:** the slow tail at the server is shorter. The 90th percentile of the slow misses falls from
  about 25 s to about 15 s, since a miss that meets a 429 goes to Wikimedia at its 20 s deadline (at 11–20 s) instead
  of after its third 429 (23–26 s).
- **The longest wait is not down:** 31–41 s against 28–35 s. The deadline bounds a miss's waits for the gate and a
  retry's start, not a download already under way (its own 60 s limit), the decode pool's queue or the wait for
  another miss's writes.
- **More misses over 1 s** (68–87 against 52–67), and **the 24's median tile is slower in all three runs** (15.7–18.8 s
  against 12.7–14.1 s, the ranges apart). The 80's median and last tiles overlap master's.
- **More tiles from Wikimedia directly:** 10–12 misses redirected a run against 2–6.
- The guess: the slower 24 is the decode pool, whose 2 threads now do every miss's decode, scale, encode and writes,
  which ran on Play's default context on master. Measured next, with 4.

**Four decoders (#611, 2026-12-24).** The same way, `wlxjury.thumbs.decoders` 4 on the branch (at ed80fa76) against
three new runs of master at db80ce19, alternating, `--first-page` 1020 to 1120 in steps of 20. Master's numbers differ
from the runs above (Wikimedia's load differs between batches), so each batch compares only within itself:

| | Master | Branch, 4 decoders |
|---|---|---|
| 24 at once: median tile | 14.7 s (14.3–15.4) | 14.8 s (14.3–15.9) |
| 24 at once: last tile | 38.0 s (35.6–41.5) | 32.2 s (28.6–36.3) |
| 80 at once: median tile | 51.9 s (41.8–52.3) | 44.3 s (42.2–53.0) |
| 80 at once: last tile | 112.4 s (109.1–125.2) | 111.8 s (105.0–116.5) |
| Failed tiles | 0, 0, 0 | 0, 0, 2 (both 404s: files Wikimedia lacks) |
| Server: thumbnail requests over 1 s, of 104 | 64 (53–66) | 68 (68–69) |
| Server: 90th percentile of those | 25.1 s (25.0–25.8) | 16.4 s (15.0–19.6) |
| Server: longest | 30.4 s (27.0–35.2) | 24.8 s (24.6–24.9) |
| Server: redirected to Wikimedia | 3 (1–4), at 24–26 s | 13 (12–13), at 8–20 s |

- **The 24's gap closes:** its median tile overlaps master's, and its last tile is below or overlapping. The 80's
  ranges overlap.
- **The longest wait is down** (about 25 s against 27–35 s), and the 90th percentile of the slow misses at the server
  is about 16 s against 25 s.
- **More misses over 1 s** (68–69 against 53–66) and **more tiles from Wikimedia directly** (12–13 against 1–4): a
  miss that meets a 429 is redirected at its 20 s deadline.
- **Decided:** 4 decoders are the default, about 192 MB of decoded sources at most (48 MB each).

### 9.4 (d) Bytes per page

One list page of 15 files, warm (the browser's cache empty). "Lightbox" is the direct
`upload.wikimedia.org` images of §9.1:

| Page | Engine | DPR 1 tiles + lightbox | DPR 2 tiles + lightbox | Phone DPR 3 tiles + lightbox |
|---|---|---|---|---|
| Binary gallery | Chromium | 228 + 1,084 KB | 977 + 580 KB | 1,139 + 750 KB |
| Binary gallery | Firefox | 246 + 952 KB | 1,332 + 1,078 KB | 1,669 + 1,188 KB |
| By-rate list | Chromium | 220 KB | 777 KB | 704 KB (26 of 30 requests) |
| By-rate list | Firefox | 192 KB | 827 KB | 549 KB |
| Contest files | Chromium | 320 + 1,380 KB | 232 + 1,454 KB | 343 KB + 0 ² |
| Contest files | Firefox | 257 + 829 KB | 174 + 606 KB | 208 + 549 KB |

² the phone's warm visit counted no lightbox bytes in Chromium; its cold visit had 771 KB.

- The by-rate list's bytes at DPR 2 (777 KB) are the price of sharp tiles: its `srcset` takes
  the 2x width once.
- The binary gallery at DPR 2 pays a similar amount of tile bytes (977 KB), but for blurry tiles
  (§9.2), plus the lightbox.

**After G-1b (2026-12-25), the by-rate list.** A juror's own list of the rated round, one page of
15 files (pages 30–35, one per engine and profile, so each cold visit meets files no earlier run
cached), on the fixture server with live thumbnails and an empty thumbnail cache, measured on
master just before G-1b and then on G-1b's branch (`measure/gallery.mjs pages --pages byrate
--first-page 30`); one run each, proxy bytes, warm:

| Engine | DPR 1 before → after | DPR 2 before → after | Phone DPR 3 before → after |
|---|---|---|---|
| Chromium | 220 → 274 KB | 777 → 1,012 KB | 878 → 873 KB |
| Firefox | 192 → 269 KB | 966 → 1,502 KB | 549 → 832 KB |

- The landscape tiles are larger: a row of whole images is 200–247 px high, so `sizes` is the
  image's width at 247 px, 329 px for 4:3 where the old 300×250 box showed it 300 wide (about a
  fifth more area); a 3:4 portrait's stays about the same (185 px against 187). At DPR 1 that is
  a quarter to two fifths more bytes.
- At DPR 2 both engines take the candidate of at least twice `sizes` (§9.5's rule), about 666 px
  for a 4:3 file where the old list's widest was 600. Firefox asked for 30 thumbnails for the 15
  files at DPR 2 before and after, and on the phone 20 before and 23 after (Chromium, warm: 15
  and 15, 30 and 28); why it asks for more than one a file was not looked into here.
- The time until every tile in the window had loaded (`allTilesMs`: all 15 on a desktop, 2 or 3
  on the phone; the script doesn't scroll), cold, fell from 14–28 s to 1–6 s in both engines. One
  run each, against Wikimedia's answers of the moment, so not a figure; not looked into here.
- Firefox's 3 failed requests, before and after, are its 3 direct `upload.wikimedia.org` requests.

**After G-2 (2026-12-25), the contest files.** The organizer's contest files page, one page of 15
files (pages 40–45, one per engine and profile), the fixture contest at the legacy scheme, measured
as above on master just before G-2 and then on G-2's branch (`measure/gallery.mjs pages --pages
files --first-page 40`); one run each, warm, proxy bytes + the lightbox's direct
`upload.wikimedia.org` bytes:

| Engine | DPR 1 before → after | DPR 2 before → after | Phone DPR 3 before → after |
|---|---|---|---|
| Chromium | 218 + 1,106 → 218 + 0 KB | 248 + 686 → 964 + 0 KB | 280 + 1,187 → 1,146 + 0 KB |
| Firefox | 247 + 1,098 → 247 + 0 KB | 228 + 1,095 → 872 + 0 KB | 253 + 713 → 511 + 0 KB |

- The lightbox is gone, and on the measured pages every direct request to Wikimedia with it (3 a
  page before, in both engines; a small file's tile could still ask for the file itself, its widest
  candidate since G-1b, §3.4, until #623): at DPR 1 the page's bytes fall from about 1.3 MB to a fifth or a
  sixth of it, the tiles' the same widths as before.
- At DPR 2 and on the phone the tiles are sharp: `srcset` takes the candidate of at least twice the
  shown width (§9.5), about 666 px for a 4:3 file where Unite's tile had one `src` at the legacy width for DPR 1, so the
  tiles' bytes rise two- to fourfold; with the lightbox gone the page's total stays within a few
  per cent at DPR 2 in Chromium (934 → 964 KB) and falls in the others (Firefox 1,323 → 872 KB;
  the phone 1,467 → 1,146 and 966 → 511 KB). Firefox's phone loaded 8 of the 15 thumbnails (its
  lazy margin), Chromium's all 15.
- The time until every tile in the window had loaded, cold, fell from 10–21 s to 1–3 s in both
  engines (one run each, so not a figure); before, the tiles waited for Unite's script.
- Chromium's cold DPR 2 visit had 6 failed thumbnail requests (626 KB), its warm one none; not
  looked into here.

**After own-file-cache (#623, 2026-12-25), the file itself through the proxy.** The pages of the
fixture whose tiles named the file itself on master (by-rate pages 47, 81 and 135 of all the
jurors' votes, contest files pages 702, 1036 and 1408 at the legacy scheme; one page per profile,
each engine), measured as above (`measure/gallery.mjs pages`) on master just before #623 and then
on its branch with a fresh cache; one run each, warm, proxy bytes + direct `upload.wikimedia.org`
bytes (direct requests):

| Page | Engine | DPR 1 before → after | DPR 2 before → after | Phone DPR 3 before → after |
|---|---|---|---|---|
| By rate | Chromium | 309 + 0 (0) → 309 + 0 (0) KB | 984 + 46 (1) → 1,028 + 0 (0) KB | 1,155 + 72 (1) → 1,225 + 0 (0) KB |
| By rate | Firefox | 309 + 0 (3) → 309 + 0 (3) KB | 1,283 + 44 (4) → 1,327 + 0 (3) KB | 707 + 70 (4) → 862 + 0 (3) KB |
| Contest files | Chromium | 262 + 0 (0) → 262 + 0 (0) KB | 1,127 + 698 (3) → 1,819 + 0 (0) KB | 1,171 + 103 (3) → 1,268 + 0 (0) KB |
| Contest files | Firefox | 262 + 0 (0) → 262 + 0 (0) KB | 1,127 + 692 (3) → 1,819 + 0 (0) KB | 657 + 58 (2) → 715 + 0 (0) KB |

- Every request for the file itself (1 to 3 a page at DPR 2 and on the phone) now goes to this
  server, and the page's bytes stay the same within 1 % but for Firefox's phone by rate (777 →
  862 KB: it loaded one tile more within its lazy margin, and 3 failed requests instead of 8). The
  measured files were all under the 1 MiB cap, so each is stored and served as it came.
- Firefox's 3 direct requests on by rate, before and after, are not a tile's: thumbnails at 960
  and 1280 px, a large view's widths, which fail (0 bytes); where the page asks for them was not
  looked into here. Chromium's cold DPR 1 visit had 3 failed proxy requests, for files Wikimedia
  answered with 404, its warm one none.

**After G-3 (2026-12-25), the binary gallery.** A juror's own gallery of the binary round, one page of 15 files
(pages 56–61 before, 66–71 after, one per engine and profile; a first run on page 50 broke off on a local network
change), on the fixture server with live thumbnails and an empty thumbnail cache, measured on master just before G-3
and then on G-3's branch (`measure/gallery.mjs pages --pages binary --first-page N`); one run each, warm, proxy bytes
+ the lightbox's direct `upload.wikimedia.org` bytes:

| Engine | DPR 1 before → after | DPR 2 before → after | Phone DPR 3 before → after |
|---|---|---|---|
| Chromium | 281 + 1,261 → 238 + 0 KB | 1,568 + 1,124 → 1,287 + 0 KB | 1,580 + 1,158 → 1,045 + 0 KB |
| Firefox | 248 + 1,351 → 300 + 0 KB | 1,828 + 1,396 → 1,289 + 0 KB | 1,587 + 1,374 → 720 + 0 KB |

- The lightbox is gone, and every direct request to Wikimedia with it (3 to 6 a page before): each page's total
  falls to between a sixth and a half of what it was.
- Before, at DPR 2 and on the phone, the page fetched 44 or 45 thumbnails for its 15 files (Unite's tile `src` and the
  hidden `srcset` image of §9.1 (b), at two widths); after, one a file in Chromium (20 at DPR 2 warm: 5 files at two
  widths), 22 in Firefox at DPR 1 and 2 (as G-1b's by-rate list, §9.4 above: not looked into), and Firefox's phone
  8 (its lazy margin).
- The time until every tile in the window had loaded, cold, was 17–28 s before and 5–20 s after (one run each,
  against Wikimedia's answers of the moment, so not a figure); warm, 0.4 s before and 0.1–1.5 s after in Chromium,
  and 0.5–0.8 s before and 0.1–8 s after in Firefox (not looked into here).
- Failed requests: before, 9 to 23 on the cold visits at DPR 2 and on the phone (both engines), 6 on Firefox's cold
  DPR 1 visit and 3 or 4 on its warm ones; after, Chromium's one on its cold DPR 1 visit, and Firefox's 10 and 5 on
  its cold desktop visits and 7 on its warm DPR 2 one (not looked into here).

### 9.5 (e) Which candidate each engine takes, and bytes per screen

**The choice.** A synthetic page per engine and DPR (1, 1.5, 2 and 3; the page-zoom levels of
§5's table give the same DPRs). Each page has one `<img>` with §3.4's `srcset` and `sizes` per
aspect ratio and scheme; the candidates were answered by a stub, so no Wikimedia request was
made. The engine's pick was read from `currentSrc`.

**Chromium 156 and Firefox 157 chose identically in all 56 cases: the smallest candidate whose
density reaches the DPR, else the widest.** Chromium's geometric-mean rule, which §3.4 expected
from Chromium's source, did not occur. In particular, a 4:3 file at DPR 2 in the standard scheme
gets 960w (2.92x) in Chromium as well, not 500w.

| File (`sizes`) | Current scheme, DPR 1 / 1.5 / 2 / 3 | Standard scheme, DPR 1 / 1.5 / 2 / 3 |
|---|---|---|
| 4:3 (329) | 333 / 500 / 666 / 666 | 330 / 500 / 960 / 960 |
| 3:2 (370) | 375 / 562 / 750 / 750 | **500** (1.35x) / 960 / 960 / 960 |
| 3:4 (185) | 187 / 281 / 375 / 375 | 250 (1.35x) / 330 / 500 / 960 |
| 1:1 (247) | 250 / 375 / 500 / 500 | 250 / 500 / 500 / 960 |
| 16:9 (439) | 444 / 666 / 888 / 888 | 500 / 960 / 960 / 960 |
| 2:1 (494) | 500 / 750 / 1000 / 1000 | 500 / 960 / 1280 / 1280 |
| 5:1 (1235) | 1250 / 1875 / 2500 / 2500 | 1280 at every DPR (1.04x) |

- **Current scheme:** 1.01x, 1.52x and 2.02x at DPR 1, 1.5 and 2 for every ratio, as §3.4
  says. At DPR 3 it stays at 2x.
- **Standard scheme:**
  - sharp at every DPR, with the overshoot §3.4 expected. A 3:2 file, the fixture's most common
    landscape, takes 500w at DPR 1 (1.35x, 1.8 times the pixels) and 960w from DPR 1.5;
  - a panorama wider than about 4:1 gets 1280 at every DPR, so it is soft from DPR 1.5.

**Bytes per screen of 24 tiles** (24 files of a contest files page; 9 are 4:3, 9 are 3:2, 6 are
2:3):

- Current scheme, measured through the proxy: 503 KB at DPR 1, 1,099 KB at DPR 1.5, 2,085 KB at
  DPR 2 and 3.
- Standard scheme, estimated: about 860 KB at DPR 1, 2.75 MB at 1.5, 4.9 MB at 2 and 5.3 MB at 3
  (1.7–2.6 times the current scheme).
  - The standard widths could not all be fetched. The proxy serves only cached widths, so they
    were asked of `upload.wikimedia.org` directly, one at a time, after the bursts above, from
    the same address.
  - Wikimedia answered 80 of 96 with 429 (`x-cache-status: int-front`). 14 of the 16 that
    passed were edge-cache hits (960s), and 2 were misses (250 and 330 of the first file).
  - The estimate scales each file's three current-width sizes to the standard widths by a
    power-law fit. For 500 and 960 it multiplies by 1.33: Wikimedia's own JPEGs were 1.33 times
    the fit (median of the 11 measured 960s).
- **Wikimedia's thumbnails are larger per pixel than this server's:** 0.30–0.49 bytes per pixel
  (median 0.40, 16 files), against 0.26 for the proxy's own scaled files (3,440 files). A 960px
  thumbnail weighed 182–338 KB (median about 265 KB), not the 150 KB §7 R5 assumed.

### 9.6 (f) Disk and downloads: current set against standard set

From the fixture's 38,370 files (their stored width and height):

- **Shapes:** 17,288 portrait (45 %); 364 wider than 1.9:1; none under 200 px high. Aspect
  ratio: 10th percentile 0.67, median 1.33, 90th percentile 1.5.
- **Files on disk:**
  - current set (`Global.thumbnailBoxes`, capped at 3840, below the file's width): 271,599
    files, 7.08 per file;
  - standard set 250/330/500: 115,057, 3.00 per file;
  - with 960 (and 1280 above 1.9:1) for every file: 151,323.
  - 10,890 widths are in both sets.
- **What a miss fetches from Wikimedia** (the step at or above the widest width to fill):
  - current set: 960 for 20,547 files, 500 for 15,499, 330 for 1,450, 250 for 445, 1280 for 311,
    1920 for 29, 3840 for 6, and the original for 83;
  - standard set: 500 for 38,319 files (250 or 330 for 51 narrow files).
  - **So a current-scheme miss downloads a 960 for most landscapes, 3.7 times the pixels of the
    500 the standard scheme needs.**
- **Disk, estimated** (pixels × the bytes per pixel measured on the fixture's cache by width,
  0.22–0.29; Wikimedia's own files, 0.30–0.49):
  - current set: 31,069 megapixels, about 7.8 GB;
  - standard set: 16,601 megapixels, about 4.0 GB;
  - a 960/1280 for every file would add 33,283 megapixels: about 8.3 GB re-encoded here, 10–16 GB
    as Wikimedia's own files. Q11 stores them only for jurors who need them.
- **The switch** ("Switch to standard sizes"): **17,275 files (45.0 %, the portraits) have no
  cached width at least 500 px**: a portrait's widest current width is its height-500 width,
  under 500. They need a download, about 29 minutes at 10 a second if Wikimedia doesn't slow it
  down. The other 21,095 are scaled here from their widest current width, 500 px or more.
- **The v2 cleanup's walk of the cache** (§7 R4): not measurable in G-0 (the v2 marker didn't exist
  yet, and the fixture's cache held 3,440 files after these runs; a full contest's holds about
  270,000). **Timed in G-1a** (2026-12-24, `services.images.CleanupWalkTiming`) on a synthetic cache of
  the fixture's size, 38,370 directories of 7 legacy widths (268,590 files), warm page cache, local
  NVMe: the cleanup 5.1–5.4 s, the service's start (the registry's walk, then the cleanup) 8.2–9.0 s,
  three runs. Nothing is deleted on such a cache: every width is in one scheme. A lower bound: every
  file is a hard link of one of a few dozen small JPEGs, so the header reads hit shared inodes in the
  page cache; production's log line ("Deleted … in N ms (the walk N ms)") is the real figure.

### 9.7 (g) The Continuous cap

A synthetic tile list on a by-rate page. The page's list was replaced with N tiles of §3.1's
markup and §3.2's layout, and every image was answered with one cached thumbnail (333 × 249,
15 KB), so neither the network nor Wikimedia counted. Measured per N, each in a fresh browser:

- the frame intervals during a scroll from top to bottom at 0.8 screens every 50 ms;
- a vote's click to its painted state (the endpoint stubbed);
- appending one more chunk of 24 tiles to the next frame;
- the browser's resident memory (all its processes) and, in Chromium, the JS heap.

Frame intervals at the 95th percentile, frames over 50 ms of all frames, a vote's time, a chunk's
insertion and the browser's resident memory:

| Tiles | Chromium, laptop (CPU 4× slower) | Chromium, phone DPR 3 | Firefox, laptop ³ | Firefox, phone DPR 3 |
|---|---|---|---|---|
| 100 | 17 ms, 0 of 86; vote 43 ms, chunk 68 ms; 598 MB | 17 ms, 0 of 174; 29 / 30 ms; 570 MB | 17 ms, 0 of 84; 34 / 30 ms; 930 MB | 17 ms, 0 of 178; 23 / 30 ms; 941 MB |
| 250 | 33 ms, 2 of 105; 42 / 39 ms; 678 MB | 17 ms, 0 of 344; 24 / 30 ms; 613 MB | 17 ms, 0 of 120; 32 / 29 ms; 1,048 MB | 17 ms, 0 of 352; 39 / 22 ms; 1,079 MB |
| 500 | 33 ms, 4 of 143; 41 / 38 ms; 749 MB | 17 ms, 0 of 635; 51 / 16 ms; 702 MB | 17 ms, 0 of 186; 35 / 17 ms; 1,190 MB | 17 ms, 0 of 648; 27 / 29 ms; 1,309 MB |
| 1,000 | **67 ms, 13 of 257**; 38 / 50 ms; 888 MB | 17 ms, 0 of 1,225; 39 / 29 ms; 864 MB | 17 ms, 0 of 305; 38 / 29 ms; 1,528 MB | 33 ms, 4 of 1,265; 35 / 40 ms; **1,756 MB** |
| 2,000 | **100 ms, 107 of 442**; 75 / 93 ms; 1,030 MB | 17 ms, 4 of 2,628; 40 / 30 ms; 1,086 MB | 34 ms, 11 of 501; 40 / 27 ms; 1,928 MB | 33 ms, 7 of 2,512; 25 / 38 ms; **2,745 MB** |

³ Firefox has no CPU slowdown in Playwright, so its "laptop" is the laptop's screen at full
speed.

- **Smoothness:** the slowed Chromium is the first to degrade. Its 95th-percentile frame
  doubles between 500 tiles (33 ms, 3 % of frames over 50 ms) and 1,000 (67 ms, 5 %). At 2,000 a
  quarter of its frames take over 50 ms. Unslowed, both engines stay smooth to 1,000.
- **Memory:** Firefox grows by about 0.9 MB a tile at DPR 3 (941 MB at 100 tiles, 1,756 MB at
  1,000), Chromium by about 0.25 MB. A phone with 3–4 GB of memory is at risk past about 1,000
  tiles in Firefox.
- **A vote and a chunk's insertion** stay under 100 ms at every size: 23–51 ms per vote below
  2,000 tiles, and 75 ms per vote at 2,000 tiles in the slowed Chromium.
- The tiles were simpler than the real ones: no captions, one small image, a stubbed vote. Real
  tiles cost somewhat more, so the cap should sit below the measured knee.
- The DOM: 11.25 elements per tile (Firefox's element count). Chromium's `Nodes` metric also
  counts text nodes and nodes not yet collected, so it is not given.

### 9.8 Proposals for the maintainer

**Decided 2026-12-23 (the maintainer): all six as proposed.** Q12 is moot (G-1b corrects §3.4's Chromium
paragraph and §6's sharpness expectations); the Q24 queue is built as its own small PR after G-1a; the Continuous cap is
about 480 tiles (G-5b rechecks it); no stopgap in the vendored library unless G-3 is more than a release away; G-1a puts
§9.6's figures into §3.5 and §7 and times the v2 cleanup's walk; WebKit's `srcset` run once before G-1b. The items
below keep their wording as the record of what was proposed.

1. **Q12 (revisit after G-0): the trade-off doesn't occur.** Chromium 156 chose as Firefox did,
   so in the standard scheme no engine shows soft DPR-2 tiles (§9.5). What remains is the
   overshoot's cost: about 1.7 times the current scheme's bytes per screen at DPR 1 and 2.3–2.6
   times at DPR 1.5 and above, on a sample of 4:3, 3:2 and 2:3 files.
   - Proposal: record Q12 as moot. Correct §3.4's Chromium paragraph and the browser tests'
     sharpness expectations (§6) to the measured rule, both in G-1b, which writes those tests.
   - Weigh the extra bytes against what the standard scheme saves: half the disk, and a
     500 px source per miss instead of a 960 (§9.6).
2. **Q24 (a proxy-miss queue only if stalls are observed): stalls were observed.** No tile hung
   for good. But cold misses took 11.5 s at the median and up to 45 s, six misses gave up on 429
   after three attempts, and a batch of 80 cold tiles took 2 minutes to fill (§9.3). Wikimedia's
   limit is per address and counts misses, not only concurrent ones: shortly after the bursts,
   one request at a time got 429 for 80 of 96 (§9.5).
   - Proposal: build the Q24 queue as its separate small PR, after G-1a. It would allow a few
     Wikimedia fetches at a time (2–4) and serve the newest request first, so the tiles in view
     go before the ones scrolled past.
   - Measure it with `burst` before and after.
   - The paced prefetch (§3.5) and "Download images locally" before a round opens stay the main
     defence.
   - **Done 2026-12-24 in #611:** one gate for every download from Wikimedia (`DownloadGate`): at most
     `wlxjury.thumbs.fetches` (3) at once and one start every 1 / `rate-per-second` s, so the misses, "Download images
     locally", the switch's and the prefetch's fills, a 429's retries and a renamed or re-uploaded file's download again
     download at most `rate-per-second` together (the runs' own throttles dropped); the misses first, newest first, and
     the background downloads at most `max(1, fetches - 1)` at once, so with `fetches` 2 or more a miss never waits for a fill's downloads to end (with 1, for the one under way); a
     miss has one deadline, 20 s (`miss-wait`) after it started, for all its waits, at the gate and before a 429's
     retry (one that would start past it is not made), then is redirected to Wikimedia as after its 429s, and at most
     100 wait (`miss-queue`, a new one dropping the oldest); the settings are checked at start; a fill stopped while
     its download waits asks nothing. Play doesn't
     tell an action that its client went away, so an abandoned miss leaves the queue only so; no tile script retries a
     failed thumbnail (the large view marks it, `wlx-thumb-failed`), hence the redirect, which the browser follows.
     The lane stays (one fill at a time). `burst` before and after: §9.3, "Again with the Q24 queue".
   - With it, the rate limit's gaps found in #607's review (all older than G-1a's PR 6): "Download
     images locally" (`runDownload`) and the gallery's misses don't take the fill lane, so they
     download beside a switch or a prefetch, each at `rate-per-second`; and a 429's retries and
     `afterFailedDownload`'s downloads again (a file re-uploaded or renamed) bypass the fill's
     throttle. The queue's PR puts them all behind one limit.
   - **Follow-up, not built in #611: a sharer's own deadline.** A miss that joins a download already
     waiting for the gate (another width of the same file) shares that download's deadline, set by the
     miss that started it: one joining at 19 s is redirected at 20 s, after about a second of its own.
     The fallback is the designed one (a redirect to Wikimedia), so the cost is an earlier redirect, not
     an error. A fix keeps the shared download waiting while any sharer's deadline lasts (the gate's
     waiter given the latest of its sharers' deadlines) and redirects each sharer at its own; raised by
     CodeRabbit on #611.
3. **The Continuous cap (Q18): keep about 480 tiles** (20 batches of 24). The slowed laptop
   degrades between 500 and 1,000 tiles, and Firefox's memory at DPR 3 passes 1.7 GB at 1,000
   (§9.7). 480 sits below both, with room for real tiles' captions. G-5b rechecks it with real
   tiles.
4. **The hidden lightbox and the double fetch** (§9.1, §9.2) cost 0.6–1.5 MB of direct
   Wikimedia images on every binary and contest files page, and 4–7 times the tile bytes at
   DPR 2 and above.
   - G-2 (contest files) and G-3 (binary) remove both with Unite Gallery.
   - Proposal: no stopgap in the vendored library unless G-3 is more than a release away. If
     one is wanted, it would be a small vendor patch, recorded in docs/vendor/unitegallery.md,
     that stops the theme building the lightbox.
5. **The switch's cost and the disk figures** (§9.6), for the switch button and §7 R5/R5a:
   - 17,275 of 38,370 files (45 %) need a download, about 29 minutes at 10 a second;
   - the standard set is about 4.0 GB beside the current set's 7.8 GB, which stays on disk
     (Q13);
   - a 960 thumbnail is about 265 KB, not 150 KB.
   - Proposal: G-1a takes these figures into §3.5 and §7 when it builds the button, and times
     the v2 cleanup's walk on a full download.
6. **WebKit (§3.4, §6).** `gallery.mjs srcset --engines webkit` needs no server. Proposal: run
   it once in the CI browser job's WebKit container (a manual workflow run, or one step on a
   branch), or on a Mac, before G-1b writes the sharpness tests. Until then, the WebKit browser
   test asserts only that some candidate at least the DPR, or the widest, is taken.

### 9.9 G-5b: the windowing spike (2026-12-26)

Step G-5b's results (§5's table, Q16, Q18): Continuous as built against `content-visibility: auto` on the tiles, our own
windowing and a windowing library's, on the fixture's real pages. Nothing is decided by them; the proposal at the end is
for the maintainer. The prototypes and the tool stay on the spike's branch (draft PR, not merged).

**How they were taken:**

- **Server:** the browser tests' fixture server (`node fixture-server.mjs start`, master b0787ad3): the production CSP,
  placeholder thumbnails (`-Dui.images=stub`, nothing fetched from Wikimedia). Page: the fixture juror's own gallery of
  the binary round (19,154 files), on Continuous, `n=24`, its batches loaded until it held N tiles (24, 240, 480, 960).
  The page's cap was raised by rewriting its `data-cap` in the response and the batches stopped at N by the tool, so the
  same page holds any N.
- **Browsers:** Playwright 1.64.1, Chromium 156 with its CPU slowed 4× (§9.7's laptop) and Firefox 157 at full speed,
  headless, 1366 × 768 at DPR 1; a browser of its own per run, so its resident memory is the page's.
- **The tool:** `browser-test/measure/windowing/windowing.mjs` (`cost`, `checks`, `find`), on the spike's branch.
  It injects the prototypes by Playwright (a context with `bypassCSP`); the app serves none of them.
- **What is measured** (`cost`): the page's elements; the DOM nodes the page holds, also those taken out and kept
  (Chromium's `Memory.getDOMCounters`); the browser's resident memory; a scroll to the end and back at 0.8 of a window
  every 50 ms (frame intervals, long tasks in Chromium); five votes on tiles in view at the list's middle: Event Timing's
  duration of the click (the vote's INP; none is reported under 16 ms: "under 16") and the time to the vote stored and shown.
  `performance.measureUserAgentSpecificMemory` needs a cross-origin isolated page, which the app's are not, so the JS
  heap is Chromium's `JSHeapUsedSize` after a collection: about 2 MB in every run, so not given. Each engine ran 480
  and 960 three times (own four in Firefox), as built twice at 24 and 240, the others once there (ranges over the runs).
- **The four modes:**
  - *as built:* Continuous today (`tile-loader.js`).
  - *cv:* `.wlx-tile { content-visibility: auto; contain-intrinsic-size: auto none auto 200px }` (the Modern Web
    Guidance's `defer-rendering-heavy-content`). Per tile, as the batch sections are gone once their tiles are moved in.
  - *own:* `own-window.js` (219 lines): whole rows more than two windows above or below the window are taken out and
    kept, a spacer as wide as the list (a flex line of its own) and as high as the rows stands in for them, so the rows
    left break as before and nothing moves; a row comes back at half that margin. A row with the focus stays; Tab from
    the last row shown (Shift+Tab from the first) brings the next row back first. A change of the list's width brings
    every row back and windows again. Each tile a list item with `aria-setsize` (the files loaded) and
    `aria-posinset`.
  - *lib:* TanStack Virtual's framework-free core, `@tanstack/virtual-core` 3.22.2 (MIT), with `lib-window.mjs` (143
    lines). **Why this library:** the maintained windowing libraries with a framework-free API are few. `@lit-labs/virtualizer`
    needs Lit and is a labs package; `virtua` has no public framework-free API; `virtual-scroller` and Clusterize.js lay out
    equal rows or columns; HyperList is unmaintained. TanStack's core is released weekly, has no dependencies and windows
    items of measured, varying size along the window's scroll. None of them lays out justified rows: a library windows
    rows, and the rows must be made. So after each batch the list's rows, as CSS broke them, all but the last, move into
    row elements of their own (each a one-line `.wlx-tiles`), which the library places absolutely at their measured
    offsets while they are near the window; a change of width puts every tile back and makes the rows again.

**Cost** (Chromium slowed 4× / Firefox; ranges over the runs):

| Tiles | Mode | Elements | Resident memory, MB | Frame p95, ms | Frames over 50 ms | A vote's INP, ms (max of 5) |
|---|---|---|---|---|---|---|
| 24 | as built | 590–602 / 584–590 | 500–503 / 856–859 | 17 / 17 | 0 % / 0 % | 128–160 / 24–32 |
| 240 | as built | 3,776–3,830 / 3,764–3,806 | 617–623 / 953–987 | 50 / 17–50 | 3–5 % / 0–5 % | 104–256 / 32–48 |
| 480 | as built | 7,364–7,406 / 7,352–7,370 | 705–724 / 1,100–1,177 | 50–67 / 33–50 | 1–8 % / 1–5 % | 120–152 / 24–40 |
| 480 | cv | 7,371–7,395 / 7,347–7,377 | 693–707 / 1,060–1,170 | 34–83 / 33–67 | 2–15 % / 1–11 % | 80–184 / 32–56 |
| 480 | own | 1,051–1,057 / 1,057 | 679–688 / 1,035–1,161 | 67–150 / 33–83 | 9–35 % / 4–27 % | 32–128 / under 16–40 |
| 480 | lib | 839 / 839 | 674–687 / 1,112–1,186 | 67–83 / 34–67 | 8–27 % / 2–17 % | 80–104 / 24–32 |
| 960 | as built | 14,554–14,590 / 14,542–14,554 | 781–884 / 1,356–1,466 | 133–167 / 33–84 | 34–49 % / 1–13 % | 216–688 / 40–112 |
| 960 | cv | 14,213–14,561 / 14,537–14,561 | 845–872 / 1,346–1,350 | 50–150 / 49–100 | 8–42 % / 3–19 % | 120–408 / 32–72 |
| 960 | own | 1,051–1,057 / 1,057 | 822–829 / 1,324–1,468 | 100–117 / 32–67 | 28–34 % / 1–22 % | 64–72 / under 16–40 |
| 960 | lib | 854 / 854 | 833–838 / 1,398–1,453 | 67–183 / 18–84 | 11–44 % / 0–33 % | 64–120 / under 16–32 |

- No vote moved its tile in any mode (0 px), and the time to a vote stored and shown follows its INP.
- The DOM nodes the page holds hardly drop with windowing: 29,400–29,560 (own, lib) against 32,100–32,190 at 960 in
  Chromium, since the rows taken out are kept to be put back. Windowing saves layout and style, not memory: resident
  memory stays within as built's spread in both engines.
- The figures move a lot between runs (the slowed Chromium's scroll most): read a difference smaller than the ranges'
  spread as none.

**Behaviour** (`checks` at 480 tiles, `find` at 480; both engines unless named):

| | as built | cv | own | lib |
|---|---|---|---|---|
| The same file at the list's middle after a scroll to the end and back | yes | yes (Firefox: the list 62 px short until its last tiles were drawn, from the 200 px placeholder) | yes | yes (the page 3 px taller) |
| The address follows the top file (`#top-`) | yes | yes | yes | **no**: `tile-loader.js` reads the tiles in the list, which are the last row's only |
| A resize to 1,000 px and back keeps the top file (zoom is the same change of width) | yes | Firefox yes; Chromium **no**, about a row off | yes | **no**: Chromium about 3,200 px off, Firefox at the top |
| Reload: the address's file at the top | yes (8 px) | yes | yes | yes in the gallery; 361 px off in a by-rate list (Chromium) |
| Back from the file's large view: the file marked, in view (G-4) | yes | yes | yes | **no**: the mark is on a tile in a row not drawn |
| Tab, 300 presses from the middle (about 100 files) | in order | in order | in order (a by-rate list in Chromium: 4 jumps, as built 1) | in order |
| Shift+Tab, 300 presses | in order | in order | in order | the focus lost to the page 30 times (Chromium), 240 (Firefox) |
| Links in Chromium's accessibility tree (CDP) | 461 | **78** | 99 | 80 |
| Find (`window.find`) of a file near the end, from the top | found | found | **not found** | **not found** |

- **Screen readers:** neither windowing leaves the tiles out of the window in the accessibility tree. The prototypes
  mark the list a list and each tile an item of `aria-setsize` files at `aria-posinset`; Chromium lists the items, but
  CDP shows neither attribute, and no screen reader was run (none on this host), so whether the count and place are
  read is not known. *cv:* CDP's tree lacks the links of the tiles skipped (78 of 461); the Modern Web Guidance warns of
  the same ("off-screen nodes … may be excluded from the accessibility tree"); not checked with a screen reader either.
- **Find in page:** no tile has a visible text of its own today (its title is the image's alt text and a hidden
  span, neither of which find searches), so the check gave each tile one; a real list loses only the chips and ranks.
- **What windowing would change in `tile-loader.js`:** both prototypes leave the tiles taken out invisible to it, so
  its count (the cap and the navbar pager's range: "1–107 of 19,154" with own at 480), its check for files already
  shown, and, with lib, the address and `file-anchor.js`'s mark would each read the window's store instead of the DOM.
- **Code:** own 219 lines, 3.5 KB minified (1.4 KB gzipped), on top of the changes above. lib 143 lines and the library,
  46.6 KB minified (13.5 KB gzipped) together; the library's ESM files read `process.env.NODE_ENV`, which a browser lacks,
  so it needs a bundler's define or a patched copy, and the app serves plain files (no bundler). An adoption would also
  need: a version at least 14 days old (3.22.2 was released on 2026-12-18; dependencies §1.1), its MIT notice kept
  (§6.2), and §6.1's licence check (MIT is compatible). And still the rows made from CSS's layout and remade on a resize.

**Answers:**

1. **The cap (480) stands.** With real tiles the slowed Chromium is still smooth enough at 480 (frame p95 50–67 ms, 1–8
   % of frames over 50 ms; a vote's INP 120–152 ms, under the 200 ms of a good INP), and degraded at 960 (p95 133–167
   ms, a third to a half of the frames over 50 ms, a vote up to 688 ms, 14,554 elements). Real tiles cost about twice
   G-0's simple ones at 480 (§9.7: p95 33 ms). Firefox: smooth at 480 and still at 960 (p95 33–84 ms, a vote at most 112 ms), but its resident memory passes 1.35 GB at 960 (1.10–1.18 GB at 480), which §9.7 found a risk on a phone.
2. **Our own windowing beats the library** on every behaviour checked (the place on a resize, the address, Back's
   mark, Shift+Tab) at a thirteenth of the minified code, as it keeps CSS's rows and only stands spacers in for whole
   rows; the library makes rows of its own, which `tile-loader.js` and `file-anchor.js` do not see. Both cut a vote's
   INP at 960 to 64–120 ms. But in the slowed Chromium both scroll worse than as built at 240 and 480 (own's p95 67–150
   ms against 50–67 at 480) and only a little better at 960 (own 100–117 against 133–167, still a third of the frames
   over 50 ms): each move of the window lays the flex container out again, which a list left alone never does while
   scrolling. Neither saves memory (the rows are kept), and both lose find in page and the accessibility tree's view of
   the rest of the list.
3. **`content-visibility: auto` alone is no free gain.** It changes nothing at 480; at 960 it brings a vote's INP down
   (120–408 ms against 216–688) and sometimes the scroll, in Chromium only, not the memory. It keeps find and
   Tab, but CDP's accessibility tree loses the skipped tiles' links in Chromium, and in Chromium a resize moved the place
   by about a row. Firefox 115 of the floor ignores it (the guide's Baseline: Chrome 108, Firefox 130).

**Proposal:** keep Continuous as it is, with the cap at 480: neither windowing nor `content-visibility` raises the point
where the slowed laptop degrades enough to pay for what they cost in accessibility, find in page and `tile-loader.js`,
and windowing does not become a third choice. If a vote's INP past 480 ever matters, look at the one flex container
first: the INP grows with the tiles in it (at most 160 ms at 24, 688 ms at 960) and falls to 64–120 ms when windowing
leaves about 70 in it, which suggests that a vote lays out every tile in the container. A section of its own per batch
(rows breaking at each batch's end, which `display: contents` was chosen to avoid) would bound that without windowing;
not measured.
