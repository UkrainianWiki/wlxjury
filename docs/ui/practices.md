# UI, i18n and accessibility

How pages are built and checked: messages and translations, scripts under the CSP, the theme
modes and design system, accessible names and keyboard use, the screenshot harness, supported
browsers, and the vendored gallery. Each rule has a short why and an example. The security side
of pages (CSP, raw HTML sinks, cookies) is [secure-coding.md](../security/secure-coding.md) §5,
§6, §8; how UI tests assert is [testing/practices.md](../testing/practices.md) §6. **Sources:**
the theme-modes plan (`98a8a79e:docs/plans/2026-10-31-theme-modes-and-design-system.md`: design
system, phases, invariants); secure-coding §5, §8; performance §1.7; `scripts/ui-shots.py`,
`scripts/ui_checks.py`; `views.texts.MessagesCompletenessSpec`.

## Contents

1. [Messages and translations](#1-messages-and-translations)
2. [Scripts under the CSP](#2-scripts-under-the-csp)
3. [Theme modes and the design system](#3-theme-modes-and-the-design-system)
4. [Accessibility and the keyboard](#4-accessibility-and-the-keyboard)
5. [The screenshot harness](#5-the-screenshot-harness)
6. [Supported browsers](#6-supported-browsers)
7. [The vendored gallery](#7-the-vendored-gallery)
8. [Guards](#8-guards)
9. [Where the code doesn't follow these yet (for triage)](#9-where-the-code-doesnt-follow-these-yet-for-triage)

## 1. Messages and translations

**1.1 Every text a user sees is a message key.** Templates and controllers use
`Messages("key")`; error pages show keys only, never request or exception text (secure-coding
§12). Scripts get their texts from the page (`JsTexts`, JSON-escaped, `JsTextsSpec`), not from
literals in `public/javascripts/`.

**1.2 In all four files, with the same placeholders.** A new key goes into `conf/messages.en`,
`.fr`, `.uk` and `.ru` in the same commit, with the same `{0}`, `{1}` placeholders;
`MessagesCompletenessSpec` fails otherwise (testing §6.4). *Why:* a missing key shows the raw key (or English) on that language's pages.

**1.3 Keys, not free text, for things organizers name in the app's vocabulary** (criteria
names are keys, `2026-11-02-criteria-rounds.md`).

**1.4 Translations: two channels.** Interface messages (the message keys) are to be translated on
translatewiki (planned; today the four files are edited in the repository). Long user-facing
pages (the planned user guides, [docs/README.md](../README.md) §5) are written in English in the
repository and reviewed with the code; a release step publishes them to a wiki page and marks it
for translation, and translations happen there with MediaWiki's Translate extension. The wiki is
Commons, where the jury tools' pages already are (the user, 2026-11-03); nothing is published until
the user decides. Repository docs, user docs included, are English only.

## 2. Scripts under the CSP

**2.1 No inline code.** No inline `<script>`, `on*=` attribute, `javascript:` URL or inline style
(a `style` attribute or `<style>` element, in a template or set by a script); scripts are files under
`public/javascripts/` that read `data-*` attributes (`data-vote-url`, `data-csrf-token`,
`data-regions-url`). A size that varies is a small set of classes (the pager's `pager-digits-N`); an
element a script shows or hides has the `hidden` attribute (`el.hidden`, jQuery's `.prop('hidden', …)`,
never `.toggle()`/`.show()`, which write `display` and lose to Bootstrap's `[hidden]`). A script's
CSSOM writes (`el.style.maxHeight = …`, `style.setProperty('--x', …)`) stay allowed: the policy
doesn't restrict them. The two hashed inline scripts (the theme script, the large view's restore)
are the only exceptions. Everything is served from this host: webjars or files
under `public/`, never a CDN (secure-coding §5).

**2.2 Write text, not HTML.** Scripts set `textContent` or attributes; a raw HTML sink only in a
listed file (secure-coding §8, `RawHtmlSinksSpec`).

**2.3 Votes and POSTs carry the CSRF token** (`csrfField`, or `Csrf-Token` from `data-csrf-token`);
a form marked `data-submit-once` is sent once (`submit-once.js`) (secure-coding §11).

**2.4 A button whose start a running job would refuse is disabled, with its reason.** While a
queued or running job holds what the button starts (read by the job's dedupe key,
`JobJdbc.activeByDedupeKey`, not from "the latest job" of the page), the page renders the button
`disabled` with `aria-describedby` naming the reason beside it (`snippets.jobWait`), and
`job-wait.js` polls that job (as `job-status.js` and `round-form-wait.js` do: first soon after the page's load,
`job-status.js` at once and the two others at 250 ms, the floor of `pollMs`, never after a script's own 3 s; then
again after the `pollMs` of each answer, `jobs.statusPollInterval`, 3 s; a `pollMs` below 250 ms or above 60 s, which `setTimeout` could
overflow, leaves a script at its own 3 s, and the app refuses to start with such a setting) and gives the button back when it has ended in any way (done, failed,
cancelled), without a reload. What was typed is kept after a failed or cancelled job; after a job
that ends done the files page is loaded again by `job-status.js`, to show the import's counts, and
what was typed is lost (as before this rule). A page with no form to lose is loaded again by
`job-wait.js` itself (`reload`: the reuse report). A button is never enabled while its job may
still run: another contest's job, which the page's users may not read, is not polled
(`poll = false`), and its reason says to reload the page, as it does once a poll is refused and
while polls keep failing (a long outage; they are still retried). The button has
`autocomplete="off"`, so a reload never restores a disabled state the server did not render
(Firefox keeps a form control's). The POST refuses all the same (a second tab). Used by the files
page's **Import files** and **Update monuments** and the reuse report's **Scan every contest**;
the round form's wait box (`round-form-wait.js`) is the same for a refused save. *Why:* the refusal
came after the click, as a flash on a page that had lost what was typed.

**2.5 Typed text is kept in the tab.** The round form's draft guard (`round-form-draft.js`) keeps the
form's changed editable fields in `sessionStorage` under the form's key (`controllers.RoundFormDraft`:
a UUID of the account, the contest and the form, no personal data), restores them when the page is
shown again with a notice and **Reset form**, asks before the page is left with unsaved changes, and
forgets the draft at the receipt of a save that succeeded (`layout.scala.html`'s
`data-round-draft-saved`). The texts' form of "Jurors and voting" uses the same script under a key of
its own (`RoundFormDraft.textsKey`), with `data-round-draft-keep`: its draft is kept past the browser's
question, because Pause/Resume and the sections' previews come back to the page. The round form drops
its draft then (the maintainer, 2026-12-02). Where the draft is kept, the browser doesn't ask for the
page's own way out and back: a form inside the element `data-round-draft-keep` names (`round-frame`,
the round's frame: its header's buttons, the previews, the confirms, Pause/Resume) or a link to the page's own address (not one that only
changes the `#fragment`), once the draft is stored again (if that fails, it asks); a link to another
page, a reload, Back, closing the tab and a form outside it (sign-out) still ask. Signing out in the tab forgets every round draft of the tab
(`sign-out-drafts.js`, loaded by the layout with the sign-out addresses). Only the listed editable
fields are stored, never a token or a hidden field.

## 3. Theme modes and the design system

**3.1 Three modes.** `light`, `dark`, `auto` from the `theme` cookie (and `users.theme`, V71,
copied to the cookie at sign-in); `Theme.parse` accepts exactly those, and no cookie or anything
else is `Theme.Default`, `dark`; only the fixed strings reach the page. `layout.scala.html` renders
`<html data-bs-theme=… data-theme-pref=…>`; for `auto` the hashed inline script resolves
`prefers-color-scheme` before the first paint. The navbar's Appearance menu (`#theme-menu`) has
the mode's group, Brightness, a CSRF POST to `/theme`; the login page's switch only sets the
cookie. *Why:* no flash of the wrong mode, and a cookie value is never written into HTML as given
(secure-coding §6).

Apart from the mode, the page has a **colour set** (docs/plans/2026-12-10-contest-themes.md): Wikimedia
Codex, Spring or Autumn, each with a light and a dark version, so either goes with any mode. In code the set is the
"style" (`controllers.Style`, the `style` cookie, `data-wlx-style`), "theme" stays the mode. `Style.parse` accepts
exactly `codex`, `spring` and `autumn`; no cookie or anything else is `Style.Default`, Codex. `layout.scala.html`
renders `data-wlx-style="spring"` or `"autumn"` on `<html>` beside `data-bs-theme`, and nothing for Codex: the server
always knows the set, so no script sets it and no frame shows another. A signed-in page's set is the user's choice
(`users.style`, V126, POST `/style` with `contest` for "As the contest"), else the default of the contest the page runs
in (`services.ContestStyles`: the series' type, else the campaign's, else the name's; WLE Spring, WLM Autumn, any other
Codex), else Codex without a contest: `SecuredController`'s builders put it on the request (`PageStyle.Page`) before the action,
an action's own switch moves it, and the layout reads `PageStyle.forPage`. Such a page GET writes the HttpOnly `style`
cookie of what it showed when that changed (`modules.StyleCookieFilter`); a signed-out page shows that cookie's set,
an invitation its contest's. The browser fixture fixes a set on any page with its own cookie (`wlx-fixture-style`,
`gatling.setup.FixtureStyleFilter`), for the colour checks on shared accounts. Users choose the set in the
Appearance menu's second group, Colours (a CSRF POST to `/style`), and in the profile's Appearance fieldset, Colours
stacked under Brightness; "As the contest" names the set the page's contest gives (`Style.label`, from
`PageStyle.contestSet`, which the builders read also for a user with a choice of their own), or none on a page
without it (an error page). Messages: `theme` is "Brightness", `style` "Colours", `appearance` the menu's and the
fieldset's name; "Wikimedia Codex" is not translated.

**3.2 Colours are variables.** Bootstrap 5.3's `--bs-*` and the app's own `--wlx-*` in
`public/stylesheets/theme.css` and `codex-theme.css` (Wikimedia Codex tokens, `docs/vendor/codex.md`:
`--wlx-image-bg`, `--wlx-selected`/`--wlx-rejected`, `--wlx-current-bg` (the selected highlight, pointed at `--wlx-current-hover-bg`; `--wlx-selected` is the vote green), `--wlx-hover-bg`, …), per mode; `main.css` has no hex colour, templates no inline colour. An `rgb()` companion of a Codex token (`--bs-link-color-rgb`, `--wlx-link-on-image-rgb`) is written only on the root of `codex-theme.css` or a colour set, once per mode and naming its token; any other rule, `main.css`'s too, reads it with `var()` (`scripts/codex-tokens.py --check`, `docs/vendor/codex.md`). The other `rgb()` variables, such as `theme.css`'s danger `--bs-danger-rgb`, are not companions of a token. Text
on the navbar's vote tabs has at least 4.5:1 contrast in both modes. In light mode photos sit on a
neutral grey, not white. The tab icon (`public/images/favicon.svg`, the wordmark's ✓ and ✗) is the
exception: a file the browser draws outside the page can't read the variables, so it repeats
`--wlx-selected`/`--wlx-rejected` of both modes as hex, switched by its own `prefers-color-scheme`;
a change of those colours changes it too, and its PNGs and `favicon.ico` are drawn again from it
(`cd browser-test && npm ci && node favicon.mjs`). *Why:* one place per colour and mode; photos
are judged without glare.

A colour set (§3.1) is a section at the end of `theme.css`: per set, one rule for both modes,
`:root[data-wlx-style=<set>]`, and one for dark, `:root[data-wlx-style=<set>][data-bs-theme=dark]`, whose weight (0,2,0)
and (0,3,0) beats the tokens' (0,1,0) whatever the order of the files. They override only the Codex tokens of the
plan's roles (the progressive text, fill, subtle fill and border with their hover and active tones, the focus border)
and the root's `rgb()` companions of those, as plain hex: `light-dark()` and `color-mix()` are below the browser
floor (§6.1a). `codex-theme.css` reads the tokens by name, so a component styled there follows every set with no rule
of its own; a colour that must follow the set reads a Codex token or a `--wlx-*` built on one, never a set's hex or
Bootstrap's own primary (`--bs-primary-text-emphasis`, `.nav-pills`' `#0d6efd`). The greys, the text, the vote, danger
and star colours and the tab icon are the same in every set. The navbar's band, `--wlx-accent` on `body > .navbar`'s
3 px top border, is transparent in Codex, so the bar is as tall in every set. Every pair of the plan's contrast
tables is asserted per set and mode on the real page (`theme.spec.js`, "the colour sets"), and axe's colour rules run on
the page tour in each set and mode (`pages.spec.js`). In forced colours the band takes `Canvas`, unseen in every set.

**3.3 One set of form helpers.** `web/app/views/bs/` (`text`, `password`, `textarea`, `select`,
`checkbox`, `form`, with `Layout`) render Bootstrap 5 markup: the label's `for`, `is-invalid` with
`invalid-feedback`, `form-text` help, `visually-hidden` for `_hiddenLabel` (`BsFormHelpersSpec`).
New forms use them, not hand-written markup. An argument that is an attribute is given a string (or `true`, a
number), never an `Option` or a `Seq`: the helpers render it by its `toString`, `Some(round-filters-locked)`; `None`,
`false` or, for `aria-describedby`, `""` leave it out. An id that `aria-describedby`, `aria-labelledby`,
`aria-controls` or `for` names is in the page (`RoundRulesPageSpec` scans the round form in every phase). A field's
constraints give `min`, `max`, `minlength`, `maxlength` and `pattern` as their values are, never looked up as
message keys: play-bootstrap did, and a number that is a key (a region code, `32`) became that message. A text field
saved to a `VARCHAR` column has the column's length as its constraint, `controllers.ColumnLength` with the column's one
constant beside its DAO (`Round.NameMaxLength`), counted in characters as the column counts them: a longer value is a
field error, never the database's, and the input gets that `maxlength` (db practices §2.5). A browser counts `maxlength`
in UTF-16 units, so for characters outside the BMP (an emoji) it stops typing earlier than the server refuses, never later.

A single select whose list can be long (people, accounts, contests: "Juror to add", a series admin's account,
the source contest of "Add people from another of your contests", the timezone) is a searchable list
(`data-select-search`, `select-search.js`), whose list is the page's own and opens under the field. *Why:* Chrome
opened a long native list (one with its own scrollbar) upward, clamped at the top of the page area and so over the
field, and the release of the click that opened it picked the option under the pointer (the maintainer,
2026-12-10). Browser tests can't catch that on a native select: Playwright's input reaches the page, never
Chrome's popup.

**3.4 Buttons and widths.** One `btn-primary` per form or page for its main action,
`btn-outline-secondary` for the others, `btn-danger` only for destructive actions; real
`<button>`s for actions. Galleries and the large view use the full width; admin pages and tables
`container-xxl`. A round's four tabs (File rules, Matching files, Jurors and voting, Statistics) are one page at the
window's width (`main`'s fluid container, the round's frame of §3.7): their tables and the gallery at the frame's
width, their forms in a column of `max-inline-size: 60rem` that starts at the frame's start edge, never centred
(`.wlx-round-content-form`), so that the content starts where the header does on every tab.

**3.5 Unchanged behaviour is part of a UI change.** Gallery vote buttons, the region menu, the
pager's page box, the round form's dependent fields, the large view's keys and failed or deleted
thumbnails still work after any restyling; the screenshots (§5) and the specs show it.

**3.6 The sticky top bar (2026-11-23).** A gallery or list page opts in with `stickyBar = true`
on `main` or `mainAdmin` (the body class `wlx-topbar-sticky`; on now: the galleries, by-rate, file
list, comments report, contest files, Rounds, a round's four tabs, the forms of File rules and Jurors and voting
included, a preview, Contests, Users). From 576 px wide
its navbar is `position: sticky; top: 0` and never hides, as MediaWiki's Vector 2022 header; below
576 px (a phone, the bar wraps to about 200 px) it scrolls away with the page. Not in the large
views, nor on the other forms. A round's tab with tools (Matching files: its place menu and pager, `round/tools`) has
them in a row under its help line, `nav#round-tools.navbar.wlx-round-tools`, as wide as the window (out over the
frame's gutters, its first control's text at the frame's start edge), which sticks under the bar
(`top: var(--wlx-topbar-height)`) from 576 px; the bar of rounds, the round's header and its tabs scroll away. The
help line's tooltip, while shown, is one layer above the row.
`topbar.js` only keeps two heights on the root: `--wlx-topbar-height`, the bar's, and `--wlx-sticky-height`, the bar's
and the tools row's together (the bar's alone on a page without the row), which is the root's `scroll-padding-top`
from 576 px: a focused element, a fragment's target or Back to gallery's file lands below both (WCAG 2.4.11).
A script's scroll to where a page opens (`file-anchor.js`'s file or cut) is `behavior: 'instant'`, as a fragment's
jump: the root's `scroll-behavior: smooth` (Bootstrap's reboot) would animate it, and `file-anchor.js`'s check at the
load, meant for a layout that moved the file since, would take its own animation for the user's scroll.
The file it opens at is marked last viewed (the own-gallery plan §3.7: the class `wlx-last-viewed`, a dashed outline
in the text's colour, never styled like the focus ring, so a marked tile never looks focused once the focus moves on;
a label from the list's `data-last-viewed-text`; the focus on the file's link, which the label describes,
`preventScroll`, never once the user has pressed a key or the pointer on the page), in every tile gallery and the
comments report; it scrolls and marks only on a `navigate`, or on a `back_forward` to a page that set
`history.scrollRestoration = 'manual'` (every tile gallery, `tile-loader.js`, 3.6b), and there only to the file opened
from that history entry (`wlxOpened`), never on a reload. A list that shows files carries `data-file-anchor` and
`data-page-id` on each, never an id equal to the page id, and the label's text on its container; a script that adds
files dispatches `wlx-files-added` on the document (`file-anchor.test.js`, `gallery-back.spec.js`).
Something else sticky at the top of such a page must sit below them. A menu in the bar or the tools row stays above
the content (z-index), fits the window (`menu-fit.js` fits it inside its `.navbar`, and both rows are as wide as the
window) and scrolls inside itself (main.css); a tools row's menu while the row is not stuck (at the page's top, or on a
phone) is capped by the room under its own top where that room is at least 12rem, following the page's scroll while
open and gone once the row sticks (`menu-fit.js`). *Why:* the bar's menus and a tab's tools
within reach on long pages (`topbar.test.js`, `topbar.spec.js`).

**3.6a Pages or Continuous (2026-12-26).** Every tile gallery (a round's gallery and by-rate lists, the contest's files,
Matching files' In and Deleted tabs) has the **Loading files** menu (`snippets/tileLoadingMenu`, `#tile-loading-menu`)
in the pager's group, before the pager: in the top bar, and on Matching files in its tools row. Not on the file list,
the comments report, a tab without tiles or a list with no files. The group is named "Pages" with the pager in it, and
"File display" (`nav.group.loading`, `views.PagerGroup`) on a gallery of one page, where it holds the menu alone, so
that a screen reader does not hear "Pages" twice, the group's name and the menu's choice. It is the Appearance menu's pattern: a Bootstrap dropdown holding one form,
a CSRF POST to `/tile-loading` with a submit button per choice (`pages`, the default, or `continuous`), the current one
`aria-current`, coming back to the page's own GET address (`returnTo`, a local path only). The choice is the account's
(`users.tile_loading`, V129, NULL until chosen; `controllers.TileLoading`), so it follows the person to another browser; no browser
storage. *Why:* one control in one place on every gallery, and the choice not lost on a new device (the own-gallery
plan §3.6, Q20).

**3.6b Continuous loading (2026-12-26).** For an account on Continuous, a round's gallery and list by rate are
batches of `n` files (`controllers.TileBatch`: the URL's `n`, else the window's size the page's script stored in the
`wlx-tiles` cookie, else the client hints `Sec-CH-Viewport-Width` / `-Height` the page asks for with `Accept-CH`, else
15; capped 10–80). Every link of the list carries `n` (`RoundList.params`: its pages, `atUrl`, `largeUrl`, the round
form's cut link, `CutPickerLinks.viewUrl`), so a URL means the same files with or without script, and on Pages. The page
ends in `snippets/tileMore`: the link to the next page, whose tiles alone `tile-loader.js` reads from the batch route
(`/…/page/:page/tiles`, `X-Wlx-Chunk: 1`; a juror's list goes on from its last file's cursor, `after=`, so a vote
between batches skips no file; all the jurors' list and a juror's sub-region list, which joins the monuments, by
the page's offset, as Pages, till G-5b) when the link is a window away (IntersectionObserver) or clicked. Only a 2xx
`text/html` answer with the marker and exactly one `section.wlx-tile-batch` is taken, parsed by `DOMParser` and its
tiles moved in; a file already shown is dropped; any refusal (JSON), sign-in page or error stops the loading and
leaves the link a link. The status line (`role=status`) says what was added or why it stopped; the link's click
moves the focus to the first file added; a skip link before the tiles goes to their end. At `TileChunk.Cap` (480)
tiles the script stops and the link reads "Continue with the next files", as does the status line; the link (and
the one a failed load leaves) goes on from the last file's cursor too (`RoundList.pageUrlAfter`: the page route reads
`after=`), so a vote skips no file there either. The focus leaving the link while it is still near loads what the
observer held back. The address follows the file at the top (`history.replaceState`, `RoundList.atUrlTemplate`) with
`top=1` and `#top-<pageId>` (`RoundList.TopParam`: the `/pageid/` route's redirect keeps that fragment, which
`file-anchor.js` marks nothing at, a file only seen), taken at the line a file is put back at (the bar's scroll
padding and the tile's scroll margin), so that putting it back and following agree; a tile's click sets it to that
file with `#file-<pageId>` first; with Pages a tile's click writes `#file-<pageId>` into the page's address.
On every page of tiles (`snippets/tileScripts`) the browser's scroll restoration is off and the script puts the place
back on a reload or Back/Forward: with Pages the scroll position it keeps in the history entry's state (`wlxScrollY`,
on a throttled scroll, `beforeunload` and `pagehide`: a state replaced in `pagehide` alone is lost on a reload), at
once and again at `load` unless the person has moved the page; with Continuous the address's `#top-` file at the
window's top, again at `load` and after each batch until it is there or the person moves the page (the entry's state
does not survive the `/pageid/` redirect, so the fragment carries the place). `file-anchor.js` (G-4) records the file
opened in the entry's state (`wlxOpened`); on Back it marks a `#file-` fragment's file, and where Pages put the scroll
position back only the file opened from that entry, where it is, its link focused only in view; `#top-` and any
other file mark nothing; it waits for a file a batch brings (the `wlx-files-added` event the script sends after each
batch). No animation: every scroll is `behavior: 'instant'`. *Why:* the plan's
§3.6 and Q15, Q18; a batch is a page, so nothing depends on the script.
A page after the first has the page before's plain link, **Earlier files**, before its tiles (`snippets/tileSkip`);
the script loads nothing upwards. **Behind a root-only trial** (decided 2026-12-26: `controllers.FeatureFlag`, the
account's `users.feature_flags`, V130; a root account switches it for itself in the File display menu, POST
`/feature-flag`; `FeatureFlag.isOn` is root and the flag, so a value in another account's row does nothing), and
only there: a page that does not start the list (a page after the first, a list opened at a file, the page `after=`
opens) has **Show earlier files** in its place, and the page names its number (`data-page`) for the pager's links to
follow; without the trial no `data-earlier-*`, no `data-page`, and the pager's links stay the page's own
(`tile-loader.js` follows only where `data-page` is). The `before=` batch route answers either way (nothing links to
it without the control). With the trial on, the page has
**Show earlier files** before its tiles (`snippets/tileSkip`, `a.wlx-tile-prev`: the page before without script,
`TileChunk.earlier`, `ContestFilesView.earlier`). Its click reads the batch before the first file shown from the same
batch route and its checks: a juror's list from that file's cursor (`before=`, `RoundList.batchBefore`: the `n` files
ordered before its place when it was shown, nearest first, put back in order; another list's cursor, or `after=` and
`before=` together, 400 `bad_cursor`), any other list by the page before's offset. Every batch's section carries the
batch after it (`data-next-*`) and, where earlier files remain, the one before it (`data-earlier-*`). The tiles go in
above the first one (their images lazy, the batch's first ones too, as they are above the window), and what the
person looks at is kept where it was: its top measured before the insert and the window scrolled by what it moved, at
once (no reliance on CSS scroll anchoring, which WebKit lacks). That is the file at the window's top, or, with the
control in the keyboard's focus (`:focus-visible`), the control itself, the files added below it, so that its focus
ring stays in view; once no earlier files remain and the control goes, the focus moves to the list's first file
(`preventScroll`), which the keyboard's case puts where the control was. The status line says how many were added
(nothing for none). It never loads upwards by itself. Over `TileChunk.Cap`
the script drops whole batches from the list's end (never the batch of the file at the window's top, nor one above
it) and the next files' link goes on to the first dropped one as "Continue with the next files", a page of its own; a
batch going down that was read before a drop is not added. Each batch is a nominal page (the page's `data-page`, plus
or minus one per batch); the pager's first, previous, next and last links (`pageLinks`' items named by `data-pager`) and the
page box's number follow the batch of the file at the window's top, from the page box's `data-page-url`; the range
stays the files shown. A page opened at the list's last batch has no next files' link: a drop makes one (`tile-loader.test.js`, `tile-loading.spec.js`, `files-loading.spec.js`).
**The windowing trial** (G-5b, decided 2026-12-26: `controllers.FeatureFlag.Windowing`, root only, the same switch,
V131), with Continuous on any tile gallery: the page marks its list's end (`data-window`) and loads `tile-window.js`
(`snippets/tileScripts`), which `tile-loader.js` drives; without it neither. Whole rows more than two windows from the
window go off the page, kept, and a spacer (`.wlx-tile-spacer`, a flex line of its own; its height through the CSSOM,
`hidden` while empty: no style attribute) stands in for them, so the rows shown stay where they were; they come back at
half that distance. A row with the focus stays (and the rows between it and the window); Tab or Shift+Tab from the
last or first row shown brings the next row back first, and Tab into the list from outside it goes to its first (or
last) file (corrected only where such a Tab lands, the first or last file shown, never after a click inside the
list, from where the browser's Tab goes on). On a change of width every row comes back and the file at the window's top, as the last frame found it,
is put back as far below the sticky bar as it was (not left to CSS scroll anchoring); it stays the file kept while its
row is the top one, though it is no longer the row's first. Whatever counts the list counts the window's tiles (the cap,
the pager's range, the check for files already shown); whatever changes it (a batch below, earlier files above, a drop
at the cap) first brings back the rows on that side; what reads the layout (the file at the top, the address, the
anchoring) reads the tiles shown. The list is `role=list`, each tile `role=listitem` with `aria-posinset` (its
number in the list) and `aria-setsize` (the list's count), the cut's line an item without a number. Lost while rows
are off the page, and said in the switch's help: find in page, and a screen reader's reading and list of links beyond
them (`tile-window.test.js`, `tile-window.spec.js`).
The contest's files and Matching files' In and Deleted tabs (Q22) load the same way (`ContestFilesView`: `withBatch`,
`more`, `next`, `chunkUrl`, `atUrlTemplate`, the large view's `largeUrl` with `n` and its way back at the page of
`n`): their batch routes `/contest/:id/files/tiles` and `/admin/rounds/:id/files/tiles?tab=` (the page's permission,
JSON refusals; Matching files' other tabs a JSON 404, and no files while the round's files are being searched, as
its page) go on by the page's offset (not a juror's list: a file imported meanwhile may show twice or be skipped,
and the script drops a repeat); the list at a file is `…/files/at/:pageId` (a redirect to the page that holds it,
`#file-`, or `#top-` with `top=1`). Their tiles are one snippet on the page and in a batch (`snippets/contestTiles`),
so a deleted file's badge, its undeletion link and a conflict of interest's person are the same in both.

**3.7 The round pages follow a model.** Which round page offers which link, button, Back or Cancel, to whom and in
which state of the round, where it leads and what it carries, is written down in
`flow/src/main/scala/flow/models/AsBuilt.scala`. A change of a round page's links, buttons or their targets changes
that model in the same PR, and its report and the specs' expected files are written again (`sbt "flow/runMain
flow.FlowTool render"`, then `expected`; testing §4.6). The module's
rules then check the change (one name per page, the same tab, the filter kept, a way back, one link per target), and
its view scan fails when a round template and the model no longer list the same links and forms. A button's row
says every viewer and every phase its page shows it in, and two rules hold it to `flow.RoundActions`, the one
function that says whether an action would be done: a button is shown only where its action would be done (O1),
and an action has its button wherever it would be done (O2). A page that shows a button where it would be refused
is a finding, listed in the model's report; a new page has none. An action allowed in a new state, or to someone
else, changes `RoundActions` first, with its example. A link's row is listed for an admin and an organizer in the
six phases of a round being set up or given out, until its page is rebuilt.

A page of the round's menu ("File rules": the round form, or its sections read for an organizer; the review page, "Matching files"; "Jurors and voting";
the statistics) is one of four tabs of one page: it renders the round's frame, `round/frame`
(`views.html.round.frame`), from one value, `controllers.RoundFrame`, that its controller builds once from what it
read already (the contest's rounds and its lineage), inside `main`, which gets the frame's menus and nothing else of
it (docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md, part A). The frame is the bar of rounds
(`snippets/roundTabs`, `#round-stat-rounds`: each round's link to the same tab of that round, the Rounds page's filter
kept, nothing of the page's tab of files, page or place; its Status, Type, Track and Order menus in the top bar; on
Statistics as before, now on every tab), the round's header and menu, the tab's help line (`#round-tab-help`: what the
tab is for, with its guide's topic; the statistics' help is there, not in the top bar), the tab's tools row (§3.6;
only where the tab has tools), then the tab's content at the frame's width or in the forms' column (§3.4). The
frame's rows are one gap apart on every tab, whichever rows it has (`--wlx-round-frame-gap`, main.css; their templates
carry no margin utility), the content's first row at the frame's start edge, and no mark beside the tab's own sentences
repeats the help line's (Matching files' notice that the files were given out, its state line); a setting's field keeps
its own mark (§4.4) even where it shares the help line's topic (Jurors and voting's Jurors while the round is set up).
The top bar
is the same on the four tabs, its items in the same boxes: the Pages button names the page but takes the room of the
widest of the viewer's tabs' names (`RoundFrame.pageNameKeys`, the names laid in one grid cell, the others hidden and
`aria-hidden`; the shown one at the button's start), and the window's scrollbar's room is kept on every page a
round's tabs lead to (`scrollbar-gutter: stable` on `html.wlx-round-tab`, which `main` sets where the top bar carries
the tabs' names); the bars' menus are capped by the window's layout width (`--wlx-window-width`, `menu-fit.js`), never
`100vw`, which counts the scrollbar's room in some engines; the frame's markup above the content is the same but for the current tab's mark, the
help line's words and its `data-tab` (`RoundFrameSpec`, `round-frame.spec.js`). A new round's form has the frame
without the bar of rounds (no round yet), and so does a page of a tab (a preview). The header inside it is `round/menu`
(`views.html.round.menu`), from one value, `controllers.RoundHeader`, that the controller builds once
(`RoundHeader.load`, or `RoundHeader.of` with the phase and facts the page read already; the new-round form
`RoundHeader.forNewRound`), for the user its `SecuredController` builder passes. The header is the page's one `h1` (the round, `views.RoundLabel`), then the round's state and its buttons on
one line: Start or Stop, in words, only for a round given out or held (`RoundHeader.StartStopPhases`), and every
button (Start or Stop, root's release and abandon) as `flow.RoundActions` answers, each posting the page as its
origin so that it lands back there (on Matching files also its tab, `tab`, and on its List lines tab the version its address named, `version`, none on the unversioned tab, which means the round's current list before and after the button, a preview's proposed list included: `RoundOrigin.landing`). On Matching files `from` rides only on the List lines tab's own links while a preview's proposed list is shown with its "Back to Preview of a file change" (which keeps the preview's origin, except after a header button: the landing carries no `from`), that is to a viewer who may open the preview. The page's title is a `views.PageTitle` (`RoundHeader.title`): the navbar names
the page by its tab, the browser by the tab and the round (`RoundHeader.pageTitle`). The menu
is a `nav` of links, not an ARIA tab list: the current tab is text with `aria-current`, never a link to the page
itself, marked by its underline, never by a bolder weight, which would change its width from tab to tab; which tab a viewer gets in a phase is `flow.RoundMenuRule`, which `RoundMenuParitySpec` holds equal to what
each tab's page lets that viewer open; while a round is set up its first three tabs are the numbered steps, and
there is no step bar of its own. Links between a round's pages go through the menu: a page's own link to another
tab's page is a finding of the flow model (D1, one link per target; the model's `RoundMenu` puts the menu's links
on the pages in `RoundMenu.on`). One such link stays deliberately: the review page's forward button "Next: jurors and
voting", which names the next step, not the page; the model lists it as a D1 finding accepted with design D's reason
(the step's own Next button, its main action, beside the menu's step 3). The round's source line (`snippets/roundSource`) links Matching files on purpose, on every
page that shows it: its List lines tab where the source has lines, else its first tab; the model lists it as a link
of its own use (the variant "the source line"). The header's help is the menu's topic (`round-menu`), right after the round's name and outside
the `h1`, so the heading's words stay the round's; while a round is set up, the setup's steps (`setup-steps`) follow
the state line's words. The page of a tab (a preview, of the tab its Back leads to, `RoundHeader.tabOf`: File rules
from File rules, else Matching files; the preview's "Edit source and filters…" leads to File rules' Which files)
renders the same header
with the tab it belongs to as `here`: there the tab is a link to the tab's page, marked `aria-current="true"` with
the current tab's look, and text only where its address is the page itself (`RoundHeader.ownPage`). Only a page an
origin names passes its `origin` and has the header's buttons (the four tabs); on the others (origin none) the header
has none and reads no fact for them. `controllers.RoundOrigin` names the page a POST pressed on a round's page lands
back on (the header's buttons, a juror's Pause/Resume, root's repair), with the Rounds page's filter (the image cache's
start always lands on File rules' cache section, with the filter only);
its way back with a "Back to …" text (`RoundOrigin.Back`) is the preview's only. No tab carries an origin: File rules is one address for everyone
(`…/rounds/{id}/rules`), with no Back and no Cancel; once the round is given out, each of its sections is a form of its
own with its own button (`RoundRulesPage.forms`, `SavedFields`), each with a draft of its own (round-form-draft.js:
another form of the page sent keeps it, `data-round-draft-home`), a section's refused POST shown in that section. Matching files' four tabs (In the round, Deleted on Commons, Disqualified and,
where the round's source has lines, List lines) are the page itself, not pages of a tab: their header has its
buttons. Each
such page's own name is its `h2` and its browser's title with the round (`RoundHeader.titleOf`). Everyone a round
page opens for gets its header (`RoundMenuParitySpec`), so a page keeps no heading of its own for a missing header;
the round form alone has one, for a refused save shown again after the round was deleted. *Why:*
one way between a round's pages, the same on each, where each page linked the others by its own rules and names.

The Rounds page's row of a round has no buttons of its own to the round's pages: the round's name is a link, while
the round is set up to the tab of its next step (`flow.RoundMenuRule.nameTab`), else to Statistics, and beside it one
button opens the menu of the round's tabs (`round/tabsMenu`), a Bootstrap dropdown of links as the navbar's menus are
(no `role="menu"`). Both are built from the same `controllers.RoundHeader.Tab` values the round's header renders
(`RoundHeader.row`, from the phases the page read for all its rounds at once, `RoundPhases.readings`, each round's
the one its own pages read: no statement per round), so the row and the round's own tabs
never disagree (`RoundMenuParitySpec`). The row keeps its next step's button ("Next: matching files", "Next: file
rules", "Next: jurors and voting"), each named as the page it opens; the model accepts its second link to that page
(design D §9, 1). The table scrolls sideways in its own box on a narrow screen, never the page; its short columns'
cells (Number, Jurors per file, Rating type, Files; Active's Start or Stop with its Yes or No) stay on one line at every width, their headings wrap
below 576 px, and the files' counts end their column. The menu is positioned against the
window (`data-bs-popper-config='{"strategy":"fixed"}'`), never clipped by the box.

A round page's retired address (a page folded into a tab, a page moved) answers a redirect (303) to where its content
lives now, from `controllers.RetiredRoundPages`, routed in the block "RETIRED ROUND PAGES" of `web/conf/web.routes`, never from
the page's own controller: a GET that only redirects, with the check of the page it was first, and one INFO line on
`round.retired` with the address's fixed name and the account's, the round's and the contest's ids. Each route of the block says the release that retired it and where it
leads. No template or script links one (`controllers.round.header.RetiredRoundPagesSpec`). The set goes at once, once the log shows
the addresses unused (the maintainer reads the log four weeks after the release that has design D's step 6, and says
when): the class, the block, that spec and the rest `RetiredRoundPages`' doc lists are deleted
together. *Why:* the redirects of several steps of design D can be found and removed as one.

A rebuilt round page (the first: "Jurors and voting", `controllers.RoundJurorsPage`) asks the model, not its own
checks. Its controller reads the round's phase, the viewer and the facts once (`RoundPhases.read`,
`RoundViewers.of`, `RoundActionFacts.read`) and asks `flow.RoundActions` for each action the page has. Its template
renders each button through one helper, `round/jurors/action` (`views.html.round.jurors.action`): the button where
the action is offered, the reason's message in the button's place where it is refused, nothing where it is hidden
(the jurors' table, shared with the statistics, takes the answer for Pause/Resume and puts the reason once above
the table; the statistics' controller asks for that one action, `RoundJurorsPage.availability`, and passes the
table none of the jury's changes, which are made on "Jurors and voting" only). A change of the jury is a GET of the
page with the choice (`?add=`, `?reassign=`, `?perFile=`): its section shows the preview, with the confirm, a POST,
where the action is offered, and Cancel, the page without the choice; the POST lands back on the section, or
shows its preview again with the reason when it refuses. The texts' save asks the same function before it acts
(`RoundJurorsPage.offered`), so its Save shown is a POST allowed; the Rating section's Save is shown, and its POST
acts, where the model offers what the section saves (`RoundJurorsPage.ratingSaveShown`: the vote type and highest
rate's action, or a rated round's other fields by the round form's save), each field open by its own rule;
Pause/Resume posts to `RoundController.setRoundUser`, which keeps its own check, and the step's Distribute keeps
`RoundReviewController.distribute`'s. The round pages rebuilt after it do the same. *Why:* the
round pages contradicted each other in ways no single page's review saw (`docs/plans/2026-12-04-flow-model.md`
§1), and a page that decides with its own checks drifts from the model again.

## 4. Accessibility and the keyboard

**4.1 Every control has an accessible name.** An icon-only button or link has `aria-label` or
`visually-hidden` text, from a message key; a form field has a `<label for>` (the `bs` helpers);
a toggle shows its state (`aria-pressed` on the current theme). A field a library hides behind
its own control keeps its label's name: Tom Select points the label's `for` at its control, so
`select-labels.js`'s `tomLabel` names the hidden select or input by the label's id
(`aria-labelledby`). Tests find controls by role and
name (testing §6.1); a single Tom Select's hidden select is then a second combo box of the same
name, so a test finds its control by `#<id>-ts-control`. *Why:* a screen reader announces an unnamed icon as "button".

A Tom Select is passed to `select-labels.js`'s `tomLabel`, which also has a failed submit reported at its
control, not at the field it hides, and shows that field's changes there (`tomField`). A script that sets
such a field's value fires `change` on it; one that writes it beside Tom Select calls `refreshField`
(`category-suggest.js`). *Why:* the browser focused the hidden field, whose arrow keys changed the posted
value while the control showed none; a value written without either leaves the control's error stale.

**4.2 One `h1` per page,** its title: visible on admin and error pages, `visually-hidden` where the
page shows none (a gallery, the large view) (`HeadingsViewSpec`).

**4.3 The large view is keyboard-first, and votes by path.** Keys vote and move (`large-keys.js`
reads its paths from `#large-keys`' `data-vote-key-*` and `data-key-*`: Space/Del to select or
reject, digits to rate; Up/Down, Page Up/Down, Home/End and Esc to move); each vote posts to a
path on this host, never an `http://` URL. *Why:* `Call.absoluteURL` behind the HTTPS proxy
redirected the POST to a GET and lost the vote (`views.large.LargeViewControllerSpec` guards it). Back after a vote shows the stored vote (pages are `no-store`; `ui_checks.py`). Decision (the maintainer, 2026-11-24): keep `no-store`; the back/forward cache stays off for the vote pages.

**4.4 Help links: every setting and every page, to the paragraph that explains exactly it.** A
question-mark icon (`@snippets.helpLink("<topic>")`) follows each setting's label, each page's
heading and each section's heading of the admins' and organizers' pages, and opens the user guide's
paragraph that explains that setting or page, not its page or a wider section (the maintainer,
2026-11-27 and decision D3 of `docs/plans/2026-11-30-release-26-11-18-docs.md`; WCAG 3.3.5 Help).
**Round name** is the only setting without one; jurors have one **Help** in their gallery's bar. The
topics are one table, `views.HelpLinks`: a key, its page of `docs/user` and an explicit `<a id>` there,
inline at the start of the paragraph or list item when that is narrower than the heading (ids unique
across the topic pages, `scripts/docs-links.py`). A field's topic also names its English label's
message key (`field(page, anchor, label)`); a section's or a page's names none. The link's text is
`help.more.<key>` in all four languages. On a form field the `bs` helpers place it
(`Symbol("_helpTopic") -> "<topic>"`, also `snippets.collapsible`'s `helpTopic`); elsewhere it follows
its title or label with no whitespace between them: the snippet puts a word joiner before the icon so
that it never wraps alone onto a line, and the icon's gap is its own margin (`.help-link`). The joiner
only holds between text: the icon's glyph is inline (main.css, not Bootstrap Icons' inline-block), a
label before it is inline (`wlx-label-with-help`), and after a button or other inline-block the two
are wrapped in `text-nowrap`, since browsers break before and after an inline-block whatever the
characters around it.
`HelpLinksSpec` checks that each topic's page and id exist, that the paragraph after a field's id
(up to the next id or heading) says its label in bold, `**<label>**`, as `messages.en` has it with a
trailing "(optional)" left out (or as a run-in heading, `**<label>.**`), that every key has its texts
and is placed in a template, and that the templates name no other key; `HelpLinksPageSpec` checks the
icons by role on the pages. *Why:* a help link that opens the top of a long page, or a paragraph
about something else, is no help; the label check catches a guide that renamed a setting or a topic
left pointing at an older section.

## 5. The screenshot harness

**5.1 Shoot before and after a visible change.** `scripts/ui-shots.py shoot --label <name>
--start-server` (Python with Playwright 1.48.0 and Pillow, the installed Chrome or Edge) runs
`gatling.setup.UiShotsServer` on the Gatling fixture and shoots a fixed list of pages per mode
(`--mode light,dark,auto`, `--scheme` for auto); `diff <a> <b>` writes diff images. Commons and the
image proxy's URLs get one placeholder image; any other host is blocked and listed. `--csp` runs
the production CSP; `requests.json` lists each page's scripts and stylesheets. Command and logins:
performance §1.7.

**5.2 Browser checks.** `--checks` runs `ui_checks.py` after the shots: a vote by key in the large
view of both rounds, then Back, shows the stored vote; the large view's side sections are drawn in
their stored state from the first frame. The browser tests (testing §10) run these checks, and
more, in one current build of each engine on every PR, except the side sections' first frame:
they enforce the restore by DOMContentLoaded, and the first-frame check is `fixme` there (U18).
`--checks` stays as the harness's quick check in Chrome.

**5.3 Every release:** the manual UI checks (the `auto` screenshots looked at, Back after a vote
in Safari, category suggestions against live Commons) are in the
[release checklist](../deployment.md#release-checklist), with what the browser tests cover.

**5.4 The user guide's screenshots** (`docs/user/images/`, [docs README](../README.md) §5) are made
on one platform, CI's, since text rendering differs between operating systems: `gh workflow run
browser.yml --ref <branch> -f docs_screenshots=true` runs `docs-screenshots.spec.js` on the
browser-tests runner (`ubuntu-24.04`, the pinned Playwright and its Chromium) and uploads the
images as the artifact `docs-screenshots-attempt-<n>`; the job commits nothing. Download it (`gh run
download <run> -n docs-screenshots-attempt-<n> -D <new empty folder>`), look at each image, copy the
ones whose content changed into `docs/user/images/` and update its README's platform line. A local
run only checks selectors and crops; its images are not committed.

- **A UI PR** that changes a page the guide shows regenerates that page's shots this way, or lists
  in its body the shots it affects, for the release step.
- **Every release** regenerates every shot and commits each one whose content changed (the
  [release checklist](../deployment.md#release-checklist)), so that the guide at the release's tag,
  which the help links open, shows that release.

## 6. Supported browsers

**6.1 Desktop** (the user, 2026-11-03): supported are the current and previous major versions of
Chromium-based browsers (Chrome, Edge, Opera), Firefox and Safari (WebKit). A major is the first
version number: Chromium and Firefox ship one every four weeks, Safari once a year with the OS.
*Tested in a browser* is less: the browser tests (testing §10) run one current build of each
engine on every PR, the one Playwright 1.64.1 bundles (Chromium 156, Firefox 157, WebKit 27.2).
The previous majors are *linted* only (`.browserslistrc`, the compatibility lint: our scripts'
APIs and the CSS features caniuse lists), never run. A visible change is still looked at by hand in at
least Chromium and Firefox (§5). *Why:* the engines the browser tests run.

**6.1a Compatibility floor: Chrome 109 and Firefox 115.** Signing in, voting and the core pages
must keep working there (cosmetic issues aren't fixed): no JavaScript or CSS feature newer than
those versions. *Checked by:* the compatibility lint only (`.browserslistrc` includes them;
`npm --prefix javascript-test run lint`, a step of `ci.yml`'s job), which sees our scripts' browser
APIs, their syntax (ES2022) and the CSS features caniuse lists (not every property: `text-wrap:
balance` isn't flagged), not how a page renders or behaves there, nor a feature a fallback
covers. The inline scripts in templates aren't linted (three today, all trivial: the layout's
theme script and the two large views' section restore, `InlineScriptHashesSpec`); the lint fails on its own
fixtures (`npm --prefix javascript-test run lint:selftest`), and reports a needless disable. Nothing runs in these versions, and nothing is planned to
(the user, 2026-11-04): a difference there is found by users or by hand. *Why:* in a 14-day sample of production's signed-in visitors (2026-11-03, 105
client and browser pairs) about a fifth used old browsers: Firefox 115 ESR, Chrome 109 (the last
for Windows 7/8) and old Opera releases. Rerun the count each contest season and raise the floor as
they drop out: `ssh <server> 'python3 -' < scripts/browser-stats.py` (read-only; prints counts only,
no addresses or user agents; the last 14 days, `'python3 - 30'` for another window, every major
version seen, and a warning when the logs don't reach back that far).

**6.2 Mobile: not supported yet.** Pages render on phones but are not designed or tested for
them. Mobile support is queued in the roadmap ("Mobile support (not supported yet)"), and the
browser tests' mobile profiles come with it. Write "not supported yet", never "broken", in issues and docs.
One part is done already: the top bar's menus stay inside a window below 576 px (the
maintainer's decision of 2026-11-20: `menu-fit.js` and `main.css`; `phone-menus.spec.js` opens
every top-bar menu of the main pages at 390 and 412 px in Chromium). The fit applies below
576 px only: a phone held sideways or a small tablet (576 to about 700 px) can still have a menu
run past the edge when the bar does not wrap.

## 7. The vendored gallery

`public/javascripts/unitegallery.js` (24,670 lines) and `ug-theme-tiles.js` are vendored and
patched (`wlxjury:` comments: escaping of titles and attributes, `.on("load")` for jQuery 3,
failed-thumbnail and deleted-file marks, the theme lookup); `jquery.hotkeys.js` and `jquery.raty.js`
are vendored too. A change to a vendored file is marked `wlxjury:` with its reason, and comes
with a test in `unitegallery-patches.test.js` that fails when the change is reverted. That file
runs the gallery in jsdom on tiles built as the templates build them, and reads what the gallery
renders and its defaults, never the vendored file's text (testing §4.1a). Every patch (Unite Gallery 1.7.28, marked and formerly unmarked),
its commits and its test are listed in [docs/vendor/unitegallery.md](../vendor/unitegallery.md).
The files stay outside Jest coverage (testing §9.1). **Decision (user, 2026-11-04):** our own
tiles will replace the gallery later, planned with a UI developer with the other frontend
changes after the API is prepared; the patched copy stays until then
([investigation](../investigations/2026-11-04-gallery-keep-or-replace.md)). The own tiles replaced it step by step
([own-gallery plan](../plans/2026-11-19-own-gallery-tiles.md) §5): the by-rate lists in G-1b, the contest files and
Matching files in G-2, a binary round's galleries in G-3 (all 2026-12-25). **No page loads it since G-3**; the files
and their tests stay until G-6 removes them.

## 8. Guards

| Rule | Enforced by | State |
|---|---|---|
| 1.2 messages in all four files, same placeholders | `views.texts.MessagesCompletenessSpec` | enforced |
| 1.1 script texts escaped | `views.scripts.JsTextsSpec` | enforced |
| 2.1 no inline scripts, hashes, CSP | `views.scripts.NoInlineScriptsSpec`, `InlineScriptHashesSpec`, `ContentSecurityPolicySpec`, `security.output.SecurityHeadersSpec` | enforced |
| 2.1 no inline styles | `views.scripts.NoInlineStylesSpec` (every template's source, and rendered pages), the scripts' lint (`no-restricted-syntax` in `javascript-test/eslint.config.mjs`: style attributes, `<style>`, jQuery `.toggle()`/`.show()`/`.hide()`), the browser tests' report-only listener | enforced; the policy itself reported only until G-7 step 3 |
| 2.1 frameworks from this host | `views.site.LayoutSpec` | enforced |
| 2.2 raw HTML sinks listed | `security.output.RawHtmlSinksSpec` | enforced |
| 3.1 theme value parsed; switch | `ThemeViewSpec`, `ThemeSwitchSpec`, `theme-switch.test.js` | enforced |
| 3.3 form helpers | `BsFormHelpersSpec` | enforced |
| 3.7 the round pages' model: its rules, and the views' links and forms against it | the `flow` module's specs (`flow.RulesSpec`, `flow.ViewScanSpec`, `flow.ReportSpec`, `flow.ActionsMatrixSpec`), run by `sbt test` | enforced for the links and forms a round template names, and for a model's buttons against `flow.RoundActions` (rules O1, O2); for a page rebuilt on `flow.RoundActions` ("Jurors and voting", and the statistics' Pause/Resume), its buttons and refusal reasons in every phase and for each account (`controllers.round.header.RoundActionsPagesSpec`, `controllers.round.jurors.RoundJurorsPageSpec`); when a link shows, where a button lands, and whether a template shows a button as its model's row says, by review until the pages are built on the model; the retired addresses of round pages: their block of `web/conf/web.routes` against `controllers.RetiredRoundPages`, each route's release comment, a 303 to a page that opens, and no retired address linked or written in `app/` or a script (`controllers.round.header.RetiredRoundPagesSpec`) |
| 4.2 one h1 | `views.site.HeadingsViewSpec` | enforced |
| 4.4 help links: topics, ids, labels, placed | `views.texts.HelpLinksSpec`, `controllers.site.HelpLinksPageSpec` | enforced (the icon on every setting: by review) |
| 4.3 keys vote by path | `views.large.LargeViewControllerSpec`, `large-view-keys.test.js` | enforced |
| 4.1 accessible names | axe-core per page in the browser tests' tour (`pages.spec.js`, Chromium) | enforced in CI once the job runs, for serious and critical findings not triaged for that page (none is since U19–U21 closed, 2026-12-10), and against a triage entry whose rule no longer fails on its page; the rest a report; not yet a required check |
| 5 zero CSP violations and console errors | the browser tests' guards (`browser-test/lib/fixtures.js`), every page of every test | enforced in CI once the job runs; not yet a required check |
| 6.1 one current build per engine, in a browser | `browser.yml`: a job per engine on every PR | enforced in CI once the job runs; not yet a required check |
| 6.1, 6.1a the supported range: previous majors, Chrome 109, Firefox 115 | the compatibility lint (`.browserslistrc`; `eslint-plugin-compat`, `stylelint-no-unsupported-browser-features`), a step of `ci.yml`'s job | enforced for our scripts' APIs and syntax and the CSS features caniuse lists; not run in those browsers |

## 9. Where the code doesn't follow these yet (for triage)

- **U1 (testing §6.1):** `ui_checks.py`'s `SIGNATURE_JS` reads the large view's binary round
  buttons by `.btn-success[data-vote-url]` / `.btn-danger[data-vote-url]`, so a restyled button breaks the
  check; a `data-vote` value would not. Left as it is: the browser tests' copy of the check
  (`voting.spec.js`) finds the large view's buttons by role and name ("Select image", "Reject image";
  a gallery tile's ✓ and ✗ are named for the vote, "Selected" and "Rejected", the own-gallery plan §3.1), and
  `--checks` may be dropped once the browser tests have run in CI for a while.
- **U2 (2.1):** `style-src 'unsafe-inline'` stays for one more release (secure-coding §5
  exceptions, P3): no template renders an inline style since the own-gallery plan's G-7 steps 1
  and 2 (#641; `pageLinks`, `round/edit/previousRounds` and `snippets/jobStatus` were the last),
  and the policy without it is sent reported only (`Content-Security-Policy-Report-Only`), which
  every browser test checks. The release after removes `'unsafe-inline'` if no violation is seen
  (G-7 step 3).

Found while writing the juror guide (2026-11-03, confirmed in its review); none fixed yet:

- **U3 (4.3), medium: the large view's window clamps its keys.** It knows only the files around
  its file (`Neighbourhood.Side = 2`, `Window = 5`), so Page Up/Down and Home/End move at most two
  files mid-list (a little more near its start), not five files or to the list's ends, as
  `fileKeyboardNav`'s comment and the keys' names suggest.
- **U4 (4.3), low bug: key 0 in a comments-only round.** `keyboardNav` binds the digits 0 to
  `min(maxRate, 9)` for any non-binary round; a comments-only round has maxRate 0, so 0 posts a
  vote that the server refuses ("This round doesn't take that rate…"). Guard on `round.isRated`.
- **U5 (4.3), low–medium: top rates unreachable by key** where maxRate > 9 (a 1–10 round, or a
  half-star round past 4.5 stars): the digits stop at 9.
- **U6, low–medium: three forms of a rate's text.** The gallery's `rateString` shows stored
  units ("7" in a half-star round), the large view's number shows stars ("3.5"), and
  `voteMoved` shows "★ 3.5".
- **U7 (4.3), low: Delete on a Mac.** Its Delete key sends keyCode 8 (backspace), which is not
  bound; only Fn+Delete (46) rejects, while the tooltip says "<Delete>".
- **U8 (4.3), low–medium: no on-page list of the large view's keys;** only the buttons'
  tooltips name them.
- **U9 (3.5), low bug: no failed-image mark in the rated grid and the thumbs bar.** Fixed: the large
  view's "Next files" strip by `large-view.js` (`div.thumb_small`), and the by-rate lists and the comments
  report by `gallery-tiles.js` on the shared tile (2026-12-25, the own-gallery plan's G-1b): a thumbnail that
  fails keeps its box, grey with the ⊘ mark.
- **U10, question for the user: comments are visible to every juror, with names.** The large view
  loads all the file's comments in the contest (`CommentJdbc.findBySubjectAndContest`). Intended,
  or should jurors see only their own (judging bias)?
- **U11 (4.1), medium accessibility bug: a focused binary thumb is invisible.** The thumbs take
  the focus (`tile-votes.js`), but sit in the tile's overlay at opacity 0 until hovered, so the
  keyboard focus can't be seen (WCAG 2.4.7). Fixed (2026-12-25, the own-gallery plan's G-3): a
  binary round's tile's ✓ and ✗ are buttons after the tile's link, shown while the tile has the
  focus within it (main.css `.wlx-tile-over:focus-within`) and always on a device with a touch screen
  (`voting.spec.js`, "take the focus after its link", and the touch tests beside it).
- **U12 (1), low: "No round configured yet" wording.** `no.round.yet` also shows when the
  juror's rounds are stopped, paused for them or being distributed, not only before any round is
  configured.
- **U13, low–medium: the large view shows no file title;** only the image's `alt` and the
  Commons link carry it.
- **U14, low: "Edit user" heading on one's own profile** (`editUser.scala.html`).
- **U15 (1), low: "(Jury)" vs "Juror".** Fixed (2026-11-05): every role name is
  `Messages("role." + r)` (contest menu, users page, imports, account chooser, role selects;
  `role.no` "No role"); the plain `jury` key is gone.
- **U16 (1), low: whom to ask.** Fixed (2026-11-05): `signin.password.link.hint` and every
  message that says whom to ask name the contest admin, the role that invites, re-invites and
  creates a link to share (`UserController.users`, `reinvite`, `shareInvitation`,
  `sharePasswordLink`); root alone mails a reset (`resetPassword`).
- **U17, low bug: "No contests" in the account chooser.** `OAuthChooserController.entry` lists
  contests only for directly choosable accounts; one that needs its password or a mailed link
  shows "No contests" even when it has some.

Found by the browser tests (2026-11-04; testing §10). None of U3–U17 but U11 is checked by them yet:
they press Space, Delete and digits, not Page Up/Down or Home/End, and not on a Mac (U3, U5,
U7); the fixture has no comments-only or half-star round and no deleted file (U4, U6, U9); axe
doesn't check that the focus is visible (U11's fix has its own test in `voting.spec.js`: a tile's
✓ and ✗ shown with the focus); U12–U17 are texts, for view specs. Each can get a browser test with its fix.

- **U18 (4.3, testing §10):** the large view's and the contest file's side sections can show
  their default states for a frame before the column's restore script runs: the browser tests'
  probe sees such a frame in about one load of eight in Chromium and Firefox under parallel load
  (2026-11-04). It may be a frame the browser ran but didn't paint (Chromium holds the old page's
  paint while navigating), or a real one (the parser yielding between the sections and the
  script). `sections.spec.js` enforces the restore by DOMContentLoaded and keeps the first-frame
  check as `fixme`. A fix would hide the sections until restored, or restore from the layout's
  first script.
- **U19 (3.2, 4.1):** colour contrast below 4.5:1 (axe `color-contrast`, serious) on 7 of the
  tour's 17 pages: the `btn-outline-secondary` buttons and links (round form, new round form,
  contest files' import, contest images, users), the theme switch's unpressed labels (login
  page, profile), and `text-muted`-like text on the users page. Gone (re-checked 2026-12-10):
  after the theme and layout work the rule passes on all of them and on the two comments lists
  added on 2026-11-15, in the tour's Chromium scan (and in a one-off Firefox scan); axe leaves a
  few contrasts to review (text over a background image or partly covered), which it doesn't
  fail. The entries left `pages.spec.js`, which now fails an entry whose rule passes on its
  page: only a finding that shows on every run is triaged there, and an intermittent one (a
  fading tooltip or menu, a page still loading) is fixed instead, or the test would be flaky.
- **U20 (4.1):** controls without an accessible name (axe `button-name` critical, `link-name`
  serious): the icon-only buttons nested in links on the users page (31, one per row,
  `<a><button>`; the contests page's two were fixed on 2026-11-05: links styled as buttons, with
  `aria-label` and a tooltip), and an empty thumbnail link in the rated gallery's strip;
  `aria-prohibited-attr` (serious): `aria-label` on the navbar's disabled view links (round
  statistics, and round info, now the organizer's File rules page). Gone (re-checked
  2026-12-10): all three rules pass on the users page, the rated gallery, round statistics and
  the organizer's File rules page in the tour's Chromium scan (and in a one-off Firefox scan),
  and on the statistics page `rounds-filter.spec.js` scans in light and dark mode; the entries
  left both specs.
- **U21 (4.1, 3.3):** form fields without a label (axe `label`, `select-name`, critical): the
  contest images page's `#source`, and the new round form's `#jurors` select behind Tom Select.
  Fixed (2026-12-10): both were fields Tom Select hides; `select-labels.js` names them by their
  label (§4.1), and `pages.spec.js` no longer accepts the rule on any page. The new round form's
  entry was stale before the fix (its `#jurors` is in a hidden block there); the shown `#jurors`
  is on Jurors and voting while the round is ready, which the tour doesn't open: Jest holds its
  name.
- **U22 (2, testing §10.2):** in Firefox, leaving a gallery by a form POST (sign-out, the theme
  switch) twice raised a page error on the page being left, `TypeError: can't access property
  "hasAttribute", document.body is null` (Bootstrap 5.3's jQuery check, `document.body.hasAttribute`),
  in two of five three-engine runs (2026-11-04); not seen in 24 Firefox runs of those specs alone.
  Suspected cause: a Bootstrap tooltip's delayed hide (the gallery's buttons have tooltips)
  firing after Firefox removed the page's body. Still open; accepted, by its exact message, only
  in the two tests that leave a gallery by a POST (`sign-in.spec.js`'s sign-out, `theme.spec.js`'s
  navbar switch) and only in Firefox (`allowFirefoxLeavingGallery`). Users don't see it (the page
  is being left).
- **U23 (4.3), medium bug: in Chromium, Back after a vote shows the old vote.** Chromium 156 (the
  browser tests' routeless browser, its back/forward cache on) brings the large view back from
  its back/forward cache although it is `no-store`, so Back shows the file with its vote from
  before; with the cache off (`WLX_CHROMIUM_BFCACHE=off`) Back loads it again and shows the stored
  vote. Likely Chrome's back/forward cache for `no-store` pages, which restores such a page when
  no cookie changed, as after a vote. In Chromium `voting.spec.js`'s four Back checks assert it
  (the `pageshow` event `persisted`, the old vote shown, a fresh load showing the stored one,
  annotated `U23`), so they fail once Chromium stops restoring the stale page, the signal to
  revisit this (2026-11-04); to confirm in a real Chrome by hand. One exception, local runs
  only: when Chromium reports (over CDP) that it dropped its whole back/forward cache for the
  host's critical memory pressure (`CacheLimitPrunedOnCriticalMemoryPressure`, seen in full
  parallel runs on a 16 GB Windows host), the check takes the reloaded page's stored vote instead,
  as in Firefox and WebKit, annotated `U23` "not checked" with the reasons on the console; on CI
  that reason fails, and any other reason fails everywhere (2026-11-19). The browser tests' server
  refreshes a session once a day (2026-11-30, `-Dwlxjury.session.touchMinutes=1440`,
  `fixture-server.mjs`; the app's default is 5): `SessionLifetimeFilter` refreshes a session on a
  page response or a POST once its `last_seen` is `touchMinutes` old, a Set-Cookie of the HttpOnly
  session cookie, and Chromium then kept the large view out of the cache
  (`CacheControlNoStoreHTTPOnlyCookieModified`), failing a check whose load-to-Back span held the
  moment 5 minutes after the sign-in. A first fix refreshed the session before the load, which
  didn't take while the session was a second short of 5 minutes: a CI trace showed the vote's
  POST answering with the refreshed cookie. The checks fail with a clear message if any response
  from the load to Back sets the session cookie, and list the cookies the responses set when the
  page wasn't restored. A fix would reload on `pageshow`
  with `persisted` (`SecuredController.noStore`'s comment weighs that against a flash of the old votes), or
  change a cookie on a vote: that trace shows that Chromium 156 keeps a `no-store` page out of the
  cache once the vote's own response changed an HttpOnly cookie, so the second would work if that cookie is HttpOnly
  (untested as a fix).
- **U24 (1.1), low: the job status line's words are English.** `job-status.js` writes "Queued",
  "Done", "Failed at …" and the labels of the older counts in a job's details (`JOB_COUNTS`: new,
  linked, not found, …) as literals, and `views.JobStatusText` renders the first text the same way.
  The first-upload counts take their labels from the page (`views.JsTexts.jobCounts`, the
  partial's `data-count-texts`, message keys `job.count.*`); the rest can move to it the same way.
