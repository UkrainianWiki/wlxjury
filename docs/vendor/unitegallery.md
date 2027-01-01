# The vendored gallery: Unite Gallery 1.7.28, patched

**No page uses Unite Gallery since the own-gallery plan's G-3 (2026-12-25).** The juror and organizer galleries of a
binary round (`gallery.scala.html`) laid their tiles out with its tiles theme (`snippets/galleryScripts.scala.html`,
started by `gallery-init.js`) until G-3, which put them on the shared tile (`snippets/galleryTile`,
`snippets/tileOverlay`; their votes by `tile-votes.js`'s one delegated listener). The contest files page and a round's
Matching files (`contestFiles.scala.html`) left it in G-2 (2026-12-25). The files, their tests and this doc stay until
G-6 removes them (to `docs/history/`); until then nothing loads them, so the patches below and §3's sinks are reached
by no page, only by their Jest tests. The files are copied into
the tree and patched for wlxjury. This doc lists every patch, how the copy was compared with
upstream, the tests, and what is still unescaped. **Decision (user, 2026-11-04):** our own tiles
will replace the gallery later, planned with a UI developer with the other frontend changes
after the API is prepared; the patched copy stays until then
([investigation](../investigations/2026-11-04-gallery-keep-or-replace.md)).
Rules: [UI practices](../ui/practices.md) §7, [dependencies](../dependencies/practices.md) §7,
[secure coding](../security/secure-coding.md) §8.

## Contents

1. [Origin](#1-origin)
2. [The patches](#2-the-patches)
3. [Sinks left as upstream wrote them](#3-sinks-left-as-upstream-wrote-them)
4. [Tests and coverage](#4-tests-and-coverage)
5. [Comparing with upstream again](#5-comparing-with-upstream-again)

## 1. Origin

| File | Upstream | Changed by wlxjury |
|---|---|---|
| `public/javascripts/unitegallery.js` | Unite Gallery **1.7.28** (released 04 Jul 2016), [vvvmax/unitegallery](https://github.com/vvvmax/unitegallery) tag `1.7.28` (`caf7bbc4`), `package/unitegallery/js/unitegallery.js` | yes, §2 |
| `public/javascripts/ug-theme-tiles.js` | same tag, `package/unitegallery/themes/tiles/ug-theme-tiles.js` | yes, §2 (about 67 of its 246 non-blank lines, comments included) |
| `public/stylesheets/unite-gallery.css` | same tag, `package/unitegallery/css/unite-gallery.css` | yes: the select and reject icons (C1; Bootstrap Icons glyphs since 2026-11-15, styled in main.css) |
| `public/stylesheets/ug-theme-default.css` | same tag, `package/unitegallery/themes/default/ug-theme-default.css` | no |

**How the version was identified:** the file's first line says `Unite Gallery, Version: 1.7.28,
released 04 Jul 2016`. The first copy in this repository (`214b7998`, 2016-10-05) is
identical to the tag's file apart from line endings (CRLF here). Upstream is MIT-licensed. The
copies carry no license header (dependencies §9, T4); the upstream MIT notice is in `NOTICE`. Our
patches are GPL-3.0-or-later with the rest of the project; the unmodified parts stay MIT.

**Upstream since then:** tags `1.7.31` to `1.7.40` (2016-11-29) and a `master` commit "updated to
1.7.45" (2017-02-27). Those releases still look the theme up with `eval`, still put the title
unescaped in the image-effect overlay's `alt`, and still escape the thumbnail's `alt` with
`stripTags`. Updating to them would fix none of §2's issues. Maintenance status: the
investigation, §1.

The 2016 commits are the gallery voting of issue #6 (`214b7998` to `ebfcfefd`, 2016-10-05 to
2016-10-19). The 2026 ones came with the Commons deletions (`feba8519`, `52ad411b`), the
Bootstrap 5 theme (`5fc320ba`, `68c4716c`), binary aggregate votes (`340edf09`), the CSP
follow-ups B3 and B5 (`249ddc76`, `c5c6e881`) and security batch S5 (`eb7f706b`).

## 2. The patches

Every patch carries a `wlxjury:` comment at its place. *Was marked* says whether it had one
before this inventory: the unmarked ones were found by diffing against the tag (§5) and are
marked now. *Test* names the test in `javascript-test/unitegallery-patches.test.js` that fails
when the patch is reverted (`unitegallery-alt.test.js`'s tests moved there on 2026-12-30, run
through the gallery instead of its source text).

**What the revert proof showed (2026-11-04).** It is a local script, not committed. It applied
33 mutations, one at a time, then ran this file and the then `unitegallery-alt.test.js`, and every
mutation failed at least one test. The mutations were:
- **P1 and P2:** each alone, P1 returning its input as it is and P2 not escaping.
- **P3, P4, P13:** each restored to upstream's code.
- **P5–P10:** each reverted. For P8 the `stopPropagation` was removed on its own. For P9, the
  `data-deleted` read and the three tally reads were each removed; the `data-commonsUrl` read
  wasn't, though the mark test asserts its `href`.
- **P11:** each event name, each delegate, and the icons' HTML.
- **P12:** its placement branch switched off.
- **P14:** each of its four field reads.
- **T1:** the stored votes and the stars, separately.
- **T2, T3:** each reverted.
- **T4:** the select toggle and the reject toggle.
- **T5:** each binding.

Not mutated, so not shown by the proof:
- `getButtonSelect`/`getButtonReject` and the select/reject click handlers' bodies. They are
  run by the click tests, but not reverted one by one.
- P12's gap above a text panel (no text panel is on).
- P15 and C1, which change no behaviour a test can see.

The run's output lists each mutation with the tests it failed.

### unitegallery.js

| ID | Where | What and why | Commits | Was marked | Test |
|---|---|---|---|---|---|
| P1 | `UGFunctions.htmlToText` | An item's title (the tile's `alt`) is HTML: the caption link that `gallery.scala.html` writes. This returns its text, parsed inert with `DOMParser` (no scripts, no image loads), entities decoded once. **Security.** | `eb7f706b` (S5) | yes | "htmlToText runs nothing", "the caption's markup is text", "the thumbnail's alt is the caption's text, in both sinks" |
| P2 | `UGFunctions.escapeAttr` | Escapes text for a single- or double-quoted attribute (`& < > " '`). Upstream's `htmlentitles` left `'` alone, and the tile's attributes are single-quoted. **Security.** | `eb7f706b` | yes | every escaping test below |
| P3 | `UGTileDesign` `setHtmlThumb`: the thumbnail `<img>` | `alt` is `escapeAttr(htmlToText(title))` (was `htmlentitles(stripTags(title))`), and `src` is `escapeAttr(urlThumb)` (was unescaped). **Security.** | `eb7f706b` | yes | "an alt that would close the attribute stays its text", "a src with quotes stays the src", "the caption's markup is text", "the thumbnail's alt is the caption's text, in both sinks" |
| P4 | `setHtmlThumb`: the image effect's overlay `<img>` | The same for the copy that `tile_enable_image_effect` adds. Upstream put the raw title in `alt`. wlxjury doesn't turn the effect on (gallery-init.js), but the sink is fixed anyway. **Security.** | `eb7f706b` | yes | "the image effect's overlay copy too", "the thumbnail's alt is the caption's text, in both sinks" |
| P5 | `ismouseover` (minified, after `UGFunctions`) | `.on("load", e)` in place of `.load(e)`. jQuery 3 removed the event method, and `.load` is now the ajax method, which threw "a.indexOf is not a function" on document ready on every gallery page. | `249ddc76` (B3) | yes | "runs on document ready without an error" |
| P6 | `UGThumbsGeneral` `onThumbImageLoaded` | A thumbnail that failed to load (a file deleted or renamed on Commons) has no natural size, and its 0/0 ratio left every tile of the justified layout unplaced. This keeps the `data-width`/`data-height` size (else 4:3) and adds the class `wlx-thumb-failed` (main.css draws the grey box). | `feba8519` | yes | "is marked and keeps a size" |
| P7 | `setHtmlThumb`: the deleted-file mark | A file deleted on Commons (`data-deleted`) gets the tile class `wlx-deleted` (a red frame) and a badge, which links to the file's Commons page (`data-commonsUrl`) in a new tab with `rel=noopener`. The badge's text and title are set with `.text()` / `.attr()`. Bootstrap 5 classes since `5fc320ba`. | `52ad411b`, `5fc320ba` | yes | "its tile is marked…", "the mark's text is text" |
| P8 | `onDeletedLabelClick`, and its delegate in `initEvents` | Stops the mark's click from reaching the tile, whose click would open the large view in this tab. | `52ad411b` | yes (the delegate's comment is new) | "a click on the mark doesn't reach the tile" |
| P9 | The item parser (`UniteGalleryMain`, `<img>` children) | Reads `data-deleted`, `data-commonsUrl` (P7), and `data-approvals`, `data-rejections`, `data-tally` (the organizers' tally on a binary round, `tile-votes.js addTally`). | `52ad411b`, `340edf09` | yes | the P7 tests; theme: "the jurors' tally on every tile" |
| P10 | `UniteGalleryMain` `initTheme` | Looks the theme's constructor up as `window["UGTheme_" + name]` rather than with `eval`, which the CSP refuses (no `'unsafe-eval'`). A missing theme throws an error that names it. | `c5c6e881` (B5) | yes | "the tiles start with eval refused", "a theme that isn't loaded…" |
| P11 | `UGTileDesign`: events `SELECT_CLICK`, `REJECT_CLICK`; the select/reject icons in `setHtmlThumb` (only with the options `jury` and `binary`); `getButtonSelect`/`getButtonReject`; `onSelectButtonClick`/`onRejectButtonClick` and their delegates | The binary round's select (✓, `bi-check-lg`) and reject (✗, `bi-x-lg`) icons on a juror's tiles, each a Bootstrap Icons `<i>` in its `div` (styled in main.css, the two glyphs drawn at one optical size there; thumb pictures until 2026-11-15). The select icon takes the link icon's place in `setHtmlThumb`: upstream hid `.ug-icon-link` there, and made the tile clickable only when there was no link icon. | `40390606`, `bb0a59aa` (jury only), `ebfcfefd` (binary only) | **no**, marked now | "a juror's tiles in a binary round have them…", "no select or reject for an organiser, nor in a rated round", the six click cases |
| P12 | `UGTileDesign` `positionElements` | The zoom icon goes a third of the way down and select and reject below it, where upstream put zoom and link icons side by side. The gap above a text panel is a third of its height, not half. Layout only, for icons on portrait files. | `40390606`, `632e3121` | **no**, marked now | "select and reject sit below the zoom icon, select left of reject" (the positions the patch writes; jsdom's tile is 250 × 200 px). The text panel gap is untested |
| P13 | `UGFunctions.placeImageInsideParent` | The lightbox slide's url (`data-image`) is escaped for its double-quoted `src`. Upstream's `urlImage.replace('"','\"')` changed nothing, because `'\"'` is `'"'`. The lightbox is built and its first slides placed on every gallery page, although wlxjury never opens it. **Security** (register N14, Low). | this branch | new | "a data-image with a double quote stays the src" |
| P14 | The item parser | Reads `data-pageId`, `data-roundId`, `data-rate` and `data-largeUrl` for the theme's votes and clicks. | `51d67172` (page id, round), `7d5024a4` (rate), `cb782f30` and `52ad411b` (large-view url) | **no**, marked now | "a juror's tiles in a binary round have them…" (rate, page id, round), the click cases (rate), "a tile click opens the file's large view…" |
| P15 | `setHtmlThumb` `toSeparateIcon`; the item parser's `lazyLoadSrc`; the comment "prototype gallery function" | Spelling only (`toSaparateIcon`, `lasyLoadSrc`, `funciton`). No change in behaviour. | `40390606`, `632e3121`, `51d67172` | **no**, the first two marked now | — |

### ug-theme-tiles.js

| ID | Where | What and why | Commits | Was marked | Test |
|---|---|---|---|---|---|
| T1 | `setHtml` | Shows a juror's stored votes on the tiles of a binary round (`wlxTileVotes.addVote`) and a rated round's stars (`addStars`, option `wlx_stars`). | `68c4716c` | yes | "a juror's tiles in a binary round have them…", "a rated round's stars on every tile" |
| T2 | `setHtml` | Shows the jurors' tally on the organizers' tiles, if `tile-votes.js` is loaded (the contest files page doesn't load it), and with it the vote's time, one juror's read-only vote and the comments. Since 2026-11-15 `tile-votes.js` puts these in one row of chips at the tile's lower left (vote or tally first, comments after), in a foot above a rated round's stars, whatever order the theme calls it in; the theme's calls are unchanged, only their comment. | `340edf09` | yes | "the jurors' tally on every tile", "a page without tile-votes.js…" |
| T3 | `onTileClick` | A tile click opens the file's large view in this tab (`data-largeUrl`, which keeps the gallery's filter and order), not upstream's lightbox. | `cb782f30`, `51608464`, `52ad411b`, `cf56da73` | **no**, marked now | "a tile click opens the file's large view…" |
| T4 | `onSelectClick`, `onRejectClick`, `serviceCall` | A thumb click votes 1 / -1, or 0 when the file already has that vote. The vote is sent by `wlxTileVotes.vote`, which shows it once it is stored. | `49136f58`, `51d67172`, `7d5024a4`, `68c4716c` | **no** (only `serviceCall`'s comment), marked now | the six click cases |
| T5 | `initEvents` | Binds `SELECT_CLICK` and `REJECT_CLICK` (P11) to T4. | `49136f58` | **no**, marked now | the six click cases |

### unite-gallery.css

| ID | What | Commit | Was marked |
|---|---|---|---|
| C1 | The `ug-icon-select` and `ug-icon-reject` icon images (thumb pictures), removed 2026-11-15: the icons are Bootstrap Icons glyphs (✓, ✗) styled in main.css; only a comment is left | `40390606`, `stack/154-vote-icons` | **no**, marked now |

## 3. Sinks left as upstream wrote them

The vendored files insert markup with jQuery's `.html()` and string concatenation in many
places. `security.output.RawHtmlSinksSpec` (G5) exempts `unitegallery.js` by name (with
`jquery.raty.js` and `jquery.hotkeys.js`), but it scans `ug-theme-tiles.js`. The theme passes
because its insertions are `.append` of constant markup, which G5's `DomRaw` pattern doesn't
match anyway: the pattern misses `.append`, `.prepend`, `.before`, `.after` and `jQuery("<…")`
(register N16, Info). These are the sinks in `unitegallery.js` that item data reaches, or
could reach:

| Sink | What reaches it | State |
|---|---|---|
| The lightbox and text panel's title and description, `UGTextPanel.setTextPlain` (and `UniteGalleryMain.setTextContainers`), `.html()` | The tile's `alt` and `data-description` | Safe only because the templates escaped the text once more (`gallery.scala.html` until G-3, `contestFiles.scala.html` until G-2; register N8; `ContestFilesPageSpec`; no page reaches it since G-3). Jest: "the lightbox's title (upstream, not patched)". |
| The link icon's `href` in `setHtmlThumb` | `objItem.link`, the `href` of an `<a>` that wraps a tile's `<img>` | Unescaped and not reachable: `tile_show_link_icon` and `tile_as_link` are off, and no template wraps a tile in a link. Register N15 (Info). Escape it before turning either option on. Jest: "a tile whose `<img>` is in a link … shows no link and opens the file's large view" (no `.ug-icon-link` on the tile). |
| The thumbnail wrapper's `<a href='objItem.link'>` in `UGThumbsGeneral` | The same `objItem.link` | Unescaped and not reachable: `thumb_wrapper_as_link` is off, and `tile_as_link` (which turns it on) is off too. Part of N15. Jest asserts that gallery-init.js leaves all three options at their defaults, that the gallery's defaults are off (read from `UGTileDesign` and `UGThumbsGeneral`), and that a tile whose `<img>` is in a link shows the link nowhere and opens the large view. |
| The video players' HTML and urls (YouTube, Vimeo, HTML5, SoundCloud, Wistia) | `data-videoid` and the other video fields | Not reachable: an item is a video only by `data-type`, and no template sets it. |
| The gallery's error box, `innerHTML` | The message of an error thrown while starting the gallery, e.g. P10's theme name | The name is the constant `tiles` from gallery-init.js. |
| `placeImageInsideParent` | The lightbox slide's url | Escaped now (P13, N14). |

## 4. Tests and coverage

`javascript-test/unitegallery-patches.test.js` loads jQuery 3.7.1, `unitegallery.js` and
`ug-theme-tiles.js` into jsdom as the page loads them, then starts the gallery on a `#gallery`
of `<img>` tags built the way the templates write them. jsdom neither loads images nor lays
them out, so two fakes stand in: an image's natural size comes from a table keyed by its
`src`, and setting `src` fires `load`, or `error` when the src isn't in the table. With these,
the tiles, the lightbox and their events run unchanged. `tile-votes.js` is replaced by a
recording stub, since its own tests cover it. The options come from gallery-init.js's
`options(el)`, built from `#gallery`'s `data-jury`, `data-binary` and `data-stars`, so the
tests run what the pages run. The test file has 45 tests (2026-12-30), the two thumbnail sinks'
`alt` among them, which the older `unitegallery-alt.test.js` checked by the source's text until
then.

**What the image fake leaves out.** A thumbnail that hasn't loaded yet when the gallery checks
it (`checkImagesLoaded`, natural width 0) is loaded again through a proxy `<img>`, and the
gallery waits for that proxy. In the fake, an image's natural size depends only on its `src`,
not on time. So a thumbnail in the table has its size from the start and never goes through a
proxy, and one that isn't in the table gets a proxy that fails. The normal path for an
uncached thumbnail, a proxy that loads successfully, isn't modelled. The browser tests cover
it on real pages.

**Coverage.** Jest's V8 coverage sees only files loaded through its module system. The
vendored files are plain scripts that define globals, so the tests load them with an indirect
`eval`, and `collectCoverageFrom` keeps them excluded (with `jquery.hotkeys` and `jquery.raty`).
Measured once, with a throwaway transform that loaded the theme as a module (not committed):
the patch tests cover `ug-theme-tiles.js` at **86.2 % of lines, 82.4 % of branches**, and every
line of T1–T5. The uncovered lines are upstream code wlxjury doesn't use (`initThumbsPanel`,
the shuffle order, the lightbox auto-open, `destroy`). The theme is about a quarter ours, not
mostly ours, so it stays excluded like `unitegallery.js`. The patch tests assert the patches
instead (testing practices §9.1).

## 5. Comparing with upstream again

```bash
git clone https://github.com/vvvmax/unitegallery.git /tmp/ug   # into a scratch directory
git -C /tmp/ug show 1.7.28:package/unitegallery/js/unitegallery.js | tr -d '\r' > up.js
tr -d '\r' < public/javascripts/unitegallery.js > ours.js
diff -u -w -B up.js ours.js     # every hunk is one of §2's patches
```

Do the same for `themes/tiles/ug-theme-tiles.js` and `css/unite-gallery.css`. Ignoring
whitespace matters: `40390606` re-indented about 13,000 lines, and without `-w` the diff is
33,000 lines long. With it, `diff -u -w -B` on 2026-11-04 gave 20 hunks in `unitegallery.js`
(19 before P13), 3 in the theme and 1 in the CSS, all listed above. A hunk can hold several
patches.
