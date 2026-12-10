# Contest themes: "Spring" and "Autumn" beside Wikimedia Codex

**Status:** partly decided (2026-12-10). The maintainer's decisions so far are under [Decisions](#decisions). Q1 (Autumn's
colour), Q4, Q6, Q7 and Q8 are still open. Nothing is built.

**Goal:** besides today's look, "Wikimedia Codex", two more colour sets, after the two Ukrainian contest sites:

- **Spring:** a leaf green, after https://wikilovesearth.org.ua/ but stronger than that site's green. It is the default
  for WLE contests.
- **Autumn:** warm wood or stone. It is the default for WLM contests, after https://wlm.org.ua/ but not its red, which is
  the ✗ vote colour.

A WLE contest defaults to Spring, a WLM contest to Autumn, and every other contest to Wikimedia Codex. Each user can choose
for themselves, with one choice for all contests. Brightness (Light / Dark / System) stays as it is, and each colour set
has both a light and a dark version.

**Spec:** the maintainer's request of 2026-12-10 and the answers below. Read with:

- [UI practices](../ui/practices.md): §3.1 (the three modes), §3.2 (colours are variables) and §6.1a (the browser floor:
  Chrome 109, Firefox 115);
- [secure-coding](../security/secure-coding.md): §6 (only fixed strings reach the page) and §11 (CSRF);
- `docs/vendor/codex.md`.

## Decisions

All decided by the maintainer on 2026-12-10.

**D1. Users choose themselves, with one choice for all contests.**

- **The setting:** each user has one setting, "As the contest" by default, which they can set to Wikimedia Codex, Spring
  or Autumn. It applies in every contest. There is no choice per contest.
- **The contest's default is derived,** from the series type, else the campaign, else the name ([Which colours a page
  shows](#which-colours-a-page-shows)). Nobody sets it.
- **No admin override per contest:** users choose for themselves, so an override would add little. It would serve one
  case: a contest whose series, campaign and name don't show its type, for example a WLE contest named only after a region.
  Putting that contest in its series fixes it: root does that anyway, and the series' `contest_type` then gives the
  default. If such a case still comes up, a nullable `contest_jury.style` can be added later without changing anything
  here.

**D2. The wording is "Brightness" and "Colours",** under "Appearance" ([Wording](#wording)):

| | en | fr | ru | uk |
|---|---|---|---|---|
| The menu and the profile's fieldset | Appearance | Apparence | Внешний вид | Зовнішній вигляд |
| Light / Dark / System | **Brightness** | **Luminosité** | **Яркость** | **Яскравість** |
| The colour set | **Colours** | **Couleurs** | **Цвета** | **Кольори** |

- ru and uk keep today's values for Light / Dark / System.
- In fr, "Clair" becomes "Claire".

**D3. The two new colour sets are "Spring" and "Autumn",** not "WLM" and "WLE":

- Spring: Printemps / Весна / Весна.
- Autumn: Automne / Осень / Осінь.
- A WLE contest defaults to Spring, and a WLM contest to Autumn.
- The names are about the colours, not the contests, so a user of any contest can pick either.

**D4. Today's look is called "Wikimedia Codex",** in every language, untranslated. So the choices read: As the contest /
Wikimedia Codex / Spring / Autumn.

**D5. Spring's colours are the leaf green of the first draft:** `#3c7000`, and `#b3d65a` in dark mode. The maintainer liked
them on the palettes sheet. `spring-pages-*.png` shows them on the real pages beside Codex.

## Today

### Brightness: Light / Dark / System

- `controllers.Theme` (`app/controllers/Theme.scala`) has three values, `light`, `dark` and `auto`. With no cookie, or with
  any other cookie value, the mode is `Theme.Default`, which is `dark`.
- **Where the choice is kept:**
  - the `theme` cookie: not HttpOnly, `SameSite=Lax`, kept for a year (`ThemeCookies`);
  - the account's `users.theme` column (V71). Signing in copies it into the cookie (`LoginResults`, `ThemeCookies.setStored`).
- **Where the user changes it:**
  - **navbar:** the user menu's switch (`logged.scala.html`, `#theme-menu`) is a CSRF POST to `/theme`
    (`UserController.setTheme`), which writes the row and the cookie;
  - **profile:** a radio group (`editUser.scala.html`) that the profile form saves (`UserController`, the own profile only);
  - **login page:** a button group (`login.scala.html`, `theme-switch.js`) that sets only the cookie, with no request.
- **How the page applies it:** `layout.scala.html` renders `<html data-bs-theme="light|dark" data-theme-pref=…>`. For
  `auto` it leaves out `data-bs-theme`, and the first, hashed inline script sets it from `prefers-color-scheme` before any
  stylesheet loads. Each stylesheet keys its colours on `[data-bs-theme=light]` and `[data-bs-theme=dark]`. No template nests
  a second `data-bs-theme`; one script sets it, on the root.
- **Messages:** `theme` is "Theme", `theme.light` / `theme.dark` / `theme.auto` are "Light" / "Dark" / "System", and
  `theme.switch` is "Theme: {0}". In fr the label is "Thème", in ru and uk "Тема".

### How Codex maps onto Bootstrap

- `stylesheets/vendor/codex/codex-tokens.css` holds the Codex tokens, unmodified (v2.7.0). It is generated by
  `scripts/codex-tokens.py` from the two vendored files. The selectors are `:root, [data-bs-theme=light]` and
  `[data-bs-theme=dark]`.
- `stylesheets/codex-theme.css` maps those tokens onto Bootstrap's variables:
  - **Link colour:** `--bs-link-color` is `--color-progressive`, and its hover is `--color-progressive--hover`.
  - **Primary:** `--bs-primary` and `.btn-primary`'s fill are `--background-color-progressive`. The fill is `#36c` in both
    modes, with white text.
  - **Focus ring:** `--wlx-focus-ring` is 1 px of the page colour inside 2 px of `--border-color-progressive--focus`.
  - **Selected:** one "current" highlight, `--wlx-current-bg` / `-fg` / `-border`, built from the progressive-subtle fill,
    the progressive text and the progressive border. It marks the navbar's active item, the active tab, the pager's current
    page and range box, a chosen menu item and a pressed toggle.
    - In light mode this is `#e8eeff` with `#36c` text.
    - In dark mode it is `#1b223d` with `#88a3e8` text. This is the "dark violet" of the request: Codex's dark
      progressive-subtle is a blue-violet navy.
  - **Hover:** grey, `--background-color-interactive-subtle--hover`.
- Some values are hard-coded and checked against the tokens by `codex-tokens.py --check`:
  - Bootstrap's `rgb()` companions, such as `--bs-primary-rgb: 51, 102, 204` and `--bs-link-color-rgb`;
  - the light image grey's link override (`[data-bs-theme=light] body.gallery, .wlx-image-panel, .large-side`). There the
    link takes the hover blue `#3056a9`, because `#36c` has only 4.2:1 on `#e3e3e3`.
- **A gap in Codex itself:** the selected text on the *hovered* selected fill fails the text minimum. In light mode that is
  `#36c` on `#d9e2ff`, 4.16:1. It shows on `.dropdown-item.active:hover`, `.pager-range:hover` and Tom Select's
  `.active.selected`. `#3056a9` on that fill gives 5.37:1. The fix is small and separate (see PR 1 below).

### `theme.css`

`theme.css` holds the app's own colours, which Codex doesn't set:

- **Votes:** `--wlx-selected` and `--wlx-rejected` (navbar text), and `--wlx-vote-selected` and `--wlx-vote-rejected`
  (the ✓ and ✗ buttons). They come from the WLM logo's dark green and red: `#025935` and `#8f0000` in light mode. In dark
  mode they are `#44cc8e` and `#ff968a` as text, and `#019f62` and `#d85546` as fills.
- **Danger:** Bootstrap's danger family, as the "WLM red" `#8f0000` (`#f46e5d` in dark mode).
- **Stars:** the rating star `--wlx-star`, `#a36a00` (`#ffc107` in dark mode).
- **Failed files:** the failed-thumbnail greys and the deleted-file frame.
- **Track chips:** the round lineage's track chips.

None of these depends on the colour set, and this plan keeps all of them. **The wordmark** (`snippets/wordmark`) draws the
W in the text colour and the ✓ and ✗ in the vote colours, so it needs no change.

**The tab icon,** being built on `fix/tab-icon`, is `public/images/favicon.svg`. It shows the wordmark's ✓ and ✗ in the
vote text colours and follows the browser's `prefers-color-scheme`. It doesn't depend on the colour set either.

### Whether a contest knows it is WLM or WLE

`ContestJury` has no type field. It has `name`, `country`, `year`, `images` (the Commons category), `campaign` (V36) and
`seriesId` (V109). The type is already derived in two places:

- **`services.series.SeriesIdentity.typeOf(contest)`** finds the type in this order:
  1. the campaign's type, through `services.regions.ContestKind.of`;
  2. scalawiki's `ContestType` of the name ("Wiki Loves Monuments");
  3. the word after "Wiki Loves", or a "WL\<x\>" abbreviation, in the name.

  It returns a `SeriesType` whose `code` is scalawiki's: `wlm`, `wle`, or a lower-case word for other types (`folklore`,
  `science`).
- **`series.contest_type`** (V109) is a series' type code, which root sets when creating the series.

So the default needs no new column. Read the contest's series type if it has one, else `typeOf(contest)`.

| Type code | Default colours |
|---|---|
| `wle` | Spring |
| `wlm` | Autumn |
| anything else, or none | Wikimedia Codex |

## The two sites

Both are WordPress sites on the ColorMag theme. Their colours are in the theme's Customizer `<style>` blocks, read on
2026-12-10. We take only colours: no logo, no artwork and no font.

| | wlm.org.ua | wikilovesearth.org.ua |
|---|---|---|
| Primary (buttons, current menu item, the menu's top border) | `#8f0000` | `#0c8e63` |
| Second accent | none | `#32a33b` (category labels) |
| Footer links | `#207daf` | `#207daf` |
| Imagery | the WLM logo (red and grey); a cover photo of sky blue, teal near `#48a8a8`, stone greys and beiges | — |

**What they mean for us:**

- **wlm.org.ua's primary is our red.** `#8f0000` is already the ✗ vote colour and the danger colour. A colour set in that
  red would give a chosen menu item the colour of "rejected" and "error". The maintainer rejected every red, so Autumn takes
  the site's stone and wood tones instead.
- **wikilovesearth.org.ua's green is our ✓ green.** `#0c8e63` is the "washed-out green" of the request.
  - It has only 4.15:1 on white, so it fails the text minimum as a link.
  - Its hue, 163° in OKLCH, is 5° from the ✓ green `#025935` (158°), and it is almost the dark-mode ✓ fill `#019f62`.
  - As the primary, it would make "selected" and "voted for" one colour. Spring takes a stronger leaf green, in the
    direction of the site's second accent `#32a33b` and beyond it, darker so that it carries text.

## Palettes

### Roles

Each colour set sets these roles, the same Codex tokens that `codex-theme.css` already reads:

- **Link / selected text:** `--color-progressive`, with `--hover` and `--active` tones.
- **Button fill:** `--background-color-progressive`, with `--hover` and `--active` tones. Buttons have white text in both
  modes, as in Codex.
- **Selected fill:** `--background-color-progressive-subtle`, with `--hover` and `--active` tones.
- **Border, focus ring and navbar band:** `--border-color-progressive` and `--border-color-progressive--focus`, and the new
  `--wlx-accent`.
- **Bootstrap's rgb companions:** `--bs-primary-rgb`, `--bs-link-color-rgb` and `--bs-link-hover-color-rgb`.
- **Links on the light image grey:** the hover tone, as Codex does.

Everything else stays Codex's: the greys, the text, the hover grey, the borders of controls, alerts, badges other than
primary, and the vote, danger and star colours.

Autumn's column is the recommended variant of Q1, Chestnut. It is not decided yet.

| Role | Spring light | Spring dark | Autumn light (Chestnut, Q1) | Autumn dark (Chestnut, Q1) | Codex light / dark (today) |
|---|---|---|---|---|---|
| Link, selected text | `#3c7000` | `#b3d65a` | `#704c32` | `#c8ab92` | `#3366cc` / `#88a3e8` |
| … hover | `#2f5900` | `#c9e38a` | `#5c3e29` | `#d8c4b3` | `#3056a9` / `#a6bbf5` |
| … active | `#224000` | `#dcedb3` | `#452f1f` | `#e3d5c8` | `#233566` / `#b6d4fb` |
| Button fill (white text) | `#3c7000` | `#3c7000` | `#704c32` | `#7e5e46` | `#3366cc` / `#3366cc` |
| … hover | `#2f5900` | `#2f5900` | `#5c3e29` | `#6b503c` | `#3056a9` / `#3056a9` |
| … active | `#224000` | `#224000` | `#452f1f` | `#584231` | `#233566` / `#233566` |
| Selected fill | `#edf6e0` | `#1e2b0c` | `#ece2d6` | `#403025` | `#e8eeff` / `#1b223d` |
| … hover | `#dfefc9` | `#2b3f12` | `#e4d7ca` | `#4e3829` | `#d9e2ff` / `#233566` |
| … active | `#c7e3a3` | `#3a5519` | `#d1c1b2` | `#5d412d` | `#b6d4fb` / `#3056a9` |
| Border, focus ring, navbar band | `#3c7000` | `#8fb83c` | `#704c32` | `#9a8573` | `#3366cc` / `#6485d1` |
| Link on the image grey | `#2f5900` | `#b3d65a` | `#5c3e29` | `#c8ab92` | `#3056a9` / `#88a3e8` |

**Spring** is a leaf green with more chroma than the site's (OKLCH C 0.16 against 0.12). It sits on the yellow side of
green, about 24° from the ✓ green in light mode and 36° from it in dark mode, where it is a lime.

### Spring's contrast (WCAG 2)

The minimums are 4.5:1 for text and 3:1 for control borders, the focus ring and checkbox fills. The surfaces are:

| | Light | Dark |
|---|---|---|
| Page | `#ffffff` | `#101418` |
| Image grey | `#e3e3e3` | `#202122` |
| Hover grey | `#eaecf0` | `#27292d` |

Computed with the WCAG 2 relative-luminance formula. Every pair passes.

**Spring, light**

| Pair | Colours | Ratio | Needs |
|---|---|---:|---:|
| link / selected text on page | `#3c7000` on `#ffffff` | 5.98 | 4.5 |
| link on hover grey | `#3c7000` on `#eaecf0` | 5.06 | 4.5 |
| link on image grey (galleries) | `#2f5900` on `#e3e3e3` | 6.42 | 4.5 |
| link hover on page | `#2f5900` on `#ffffff` | 8.24 | 4.5 |
| selected text on selected fill | `#3c7000` on `#edf6e0` | 5.37 | 4.5 |
| selected text on selected fill, hovered | `#3c7000` on `#dfefc9` | 4.94 | 4.5 |
| primary button: white on fill | `#ffffff` on `#3c7000` | 5.98 | 4.5 |
| primary button hovered | `#ffffff` on `#2f5900` | 8.24 | 4.5 |
| primary button pressed | `#ffffff` on `#224000` | 11.66 | 4.5 |
| selected border on page | `#3c7000` on `#ffffff` | 5.98 | 3 |
| selected border on its fill | `#3c7000` on `#edf6e0` | 5.37 | 3 |
| focus ring on page | `#3c7000` on `#ffffff` | 5.98 | 3 |
| focus ring on image grey | `#3c7000` on `#e3e3e3` | 4.66 | 3 |
| checkbox fill on page | `#3c7000` on `#ffffff` | 5.98 | 3 |
| navbar band on page | `#3c7000` on `#ffffff` | 5.98 | 3 |

**Spring, dark**

| Pair | Colours | Ratio | Needs |
|---|---|---:|---:|
| link / selected text on page | `#b3d65a` on `#101418` | 11.17 | 4.5 |
| link on hover grey | `#b3d65a` on `#27292d` | 8.80 | 4.5 |
| link on image grey (galleries) | `#b3d65a` on `#202122` | 9.74 | 4.5 |
| link hover on page | `#c9e38a` on `#101418` | 13.07 | 4.5 |
| selected text on selected fill | `#b3d65a` on `#1e2b0c` | 9.02 | 4.5 |
| selected text on selected fill, hovered | `#b3d65a` on `#2b3f12` | 6.96 | 4.5 |
| primary button: white on fill | `#ffffff` on `#3c7000` | 5.98 | 4.5 |
| primary button hovered | `#ffffff` on `#2f5900` | 8.24 | 4.5 |
| primary button pressed | `#ffffff` on `#224000` | 11.66 | 4.5 |
| selected border on page | `#8fb83c` on `#101418` | 8.01 | 3 |
| selected border on its fill | `#8fb83c` on `#1e2b0c` | 6.46 | 3 |
| focus ring on page | `#8fb83c` on `#101418` | 8.01 | 3 |
| focus ring on image grey | `#8fb83c` on `#202122` | 6.98 | 3 |
| checkbox fill on page | `#3c7000` on `#101418` | 3.09 | 3 |
| navbar band on page | `#8fb83c` on `#101418` | 8.01 | 3 |

For comparison, Codex fails one of these rows today: in light mode, selected text on the hovered selected fill, `#36c` on
`#d9e2ff`, is 4.16:1.

Autumn's tables are under [Q1](#open-questions).

### Telling Spring from the vote colours

The table below gives two distances:

- **ΔE:** the Euclidean distance in OKLab. 0.02 is barely visible, and 0.1 is clearly different side by side.
- **Δh:** the hue difference in OKLCH.

| Spring | vs ✓ | vs ✗ / danger | Codex for comparison |
|---|---|---|---|
| light (`#3c7000`) | ΔE **0.10**, Δh **24°** | ΔE 0.26, Δh 105° | ✓: ΔE 0.25, Δh 105° |
| dark text (`#b3d65a`) | ✓ text `#44cc8e`: ΔE **0.12**, Δh **36°** | ΔE 0.22 | ✓ text: ΔE 0.21 |
| dark fill (`#3c7000`) | ✓ fill `#019f62`: ΔE **0.14**, Δh 24° | ΔE 0.28 | ✓ fill: ΔE 0.26 |
| *the site's own `#0c8e63`* | *✓ `#025935`: Δh 5°, and near the dark ✓ fill `#019f62`* | | |

**Reading:**

- Codex's blue is 0.2–0.36 from every vote colour. A green can't reach that from the ✓ green and stay a green.
- It is still clearly apart: the ✓ green is a dark blue-green, Spring a yellow leaf green.
- The vote is never told by colour alone (WCAG 1.4.1). Its marks are the ✓ and ✗ glyphs, and the menus and tabs carry
  the words "Selected" and "Rejected". So the closeness is a matter of taste and quick reading, not of accessibility.

## Mechanism

### Recommended: `data-wlx-style` on `<html>`, overriding the Codex tokens

- **Rendering:** `layout.scala.html` renders `data-wlx-style="spring"` or `"autumn"` next to `data-bs-theme`. For
  Wikimedia Codex it renders nothing.
  - The value is one of the fixed strings of a new `controllers.Style` (`Codex`, `Spring`, `Autumn`), as `Theme` does. No
    cookie or database text reaches the page (secure-coding §6).
  - The server always knows the colours, so it needs no script and gets no flash. The `auto` mode keeps its script, which
    only sets `data-bs-theme`.
- **Name:** `data-wlx-style`, not `data-wlx-theme`. The code and the cookie already use "theme" for brightness (`Theme`,
  `theme`, `users.theme`, `data-bs-theme`), so "style" keeps the two apart in code. Users see "Colours" (D2).
- **CSS:** a new section of `theme.css`, about 3 KB. It is already linked on every page, so the colour sets cost **no extra
  request**: about 1 KB more after compression, cached with the file.
  - It overrides the Codex tokens of the roles above under `:root[data-wlx-style=spring]` and
    `:root[data-wlx-style=spring][data-bs-theme=dark]` (and the same for `autumn`). Their specificity (0,2,0) and (0,3,0)
    beats the tokens' (0,1,0), whatever the order of the files.
  - `codex-theme.css` reads the tokens by name, so every component it styles follows: links, buttons, the selected
    highlight, focus, tabs, the pager, menus, checkboxes and Tom Select. None of its rules is repeated.
- **Values:** plain hex, per colour set and mode, like today's `[data-bs-theme=…]` blocks. Three newer features are below
  the floor, so the CSS doesn't use them:
  - `light-dark()` needs Chrome 123 and Firefox 120;
  - `color-mix()` needs Chrome 111;
  - container style queries need Chrome 111 and Firefox 151.

  The modern-web-guidance `design-token-reactivity` guide names the attribute selector as the way for a core feature.
- **Hard-coded companions:** first, give them a variable each, so that a colour set overrides a variable instead of
  repeating selectors:
  - `--bs-primary-rgb` and the link rgb values;
  - the light image grey's link override, through a new `--wlx-link-on-image-rgb`.

  Then `codex-tokens.py --check` learns to check each set's `/* = token */` companions against that set's values.
- **Navbar band:** a 3 px band along the top of the navbar in `--wlx-accent`, after the two sites' menus. It is
  `border-top` on `body > .navbar` and transparent for Wikimedia Codex, so the bar is the same height in every set. The
  previews add it only for Spring and Autumn, so there the bar is 3 px taller. The band is decoration and carries no meaning.
- **Unchanged:** `color-scheme` is still set by Bootstrap per `data-bs-theme`. Print stays black on white.

**Alternatives considered:**

- **One stylesheet per colour set** (`styles/autumn.css`, linked only where it applies). It costs one request on those
  pages, though a cached one, and gives a second place per colour. Choose it only if the sets grow beyond colours.
- **A body class** instead of a root attribute. The tokens live on `:root`, so the override has to be on the root.
- **Generating the sets with `color-mix()` from one colour each:** below the floor (Chrome 111), and the guide warns that
  mixed tints come out washed out.

### Which colours a page shows

1. **The user's choice:** a new column, `users.style` (a nullable `VARCHAR(16)` in a new migration).
   - NULL, the default, means "As the contest".
   - `codex`, `spring` and `autumn` are explicit choices.
   - As with `users.theme`, only those values are ever read.
2. **Else the page's contest:**
   - Which contest: the contest the request runs in, that is the permitted user's `contestId` after `Secured`'s
     switch, so a link into another contest shows that contest's colours.
   - Its type: the series' `contest_type` if the contest has a series, else `SeriesIdentity.typeOf(contest)`. `wle` gives
     Spring, `wlm` gives Autumn, and anything else gives Wikimedia Codex.
   - How it reaches the page: `Secured` puts the resolved `Style` on the request (a `TypedKey`), and the layout reads it.
     The lookup is one primary-key read of the contest and its series per page, or it is folded into the session user's
     load. It is cheap enough not to need a cache. A contest saved with a new name or campaign shows its new colours on the
     next page.
3. **Else, with no contest (root without one, a signed-out page):** the `style` cookie if it holds an explicit choice,
   else Wikimedia Codex.

**One choice per user, for all contests** (D1): "As the contest" is the default. It already gives a juror of a WLM and a
WLE contest each contest's own colours. Someone who wants one set everywhere picks it once.

**Cookie:** `style`, like `theme`: not HttpOnly, `SameSite=Lax`, a year, holding only explicit choices.

- **Writes:** signing in copies `users.style`, as it does `users.theme`.
- **Reads:** the cookie serves only the signed-out pages. A signed-in page reads the user's row, which the session's user
  already carries.

**Where the choice is offered:**

- **Navbar:** today's mode menu (`#theme-menu`) becomes one "Appearance" menu with two groups: Brightness (Light, Dark,
  System) and Colours (As the contest (…), Wikimedia Codex, Spring, Autumn).
  - Each group is its own CSRF form: today's POST `/theme`, and a new POST `/style` with `withAuth(_ => true)` on the own
    row only. Each sends `returnTo`, as `/theme` does.
  - The "As the contest" item names the colours it gives now, for example "As the contest (Autumn)", so the user sees what
    it means.
  - The toggle keeps the brightness icon.
- **Profile:** an "Appearance" fieldset with the Brightness group, as today, and the Colours group stacked under it (see
  [At phone width](#at-phone-width)), saved by the profile form.
- **Login page:** only the Brightness switch, as today (open question Q4).

**Signed-out pages** (sign-in, password links, invitations, signed-out errors): Wikimedia Codex, unless the browser's
`style` cookie holds an explicit choice (open question Q4).

**The wordmark and the tab icon:** unchanged in every set. Both draw the ✓ and ✗ in the vote colours, which no set
changes. The tab icon is one static SVG with a `prefers-color-scheme` rule. A per-set icon would need per-set link
`href`s and image files, and would set the WLX mark apart from the votes it shows (open question Q6).

**Tests:**

- `theme.spec.js`'s contrast assertions run for each colour set in both modes, and axe's `color-contrast` runs on the same
  pages.
- A view spec checks that the layout renders only the fixed values: an unknown cookie or column value gives Codex.
- Authorization specs for POST `/style`, as for `/theme`: signed out, CSRF missing, and the own row only.
- A unit spec covers the contest's default: by campaign, by name, by series type, other types and no contest.
- `codex-tokens.py --check` covers the sets' companions.
- A browser spec at 360 px checks that the Appearance menu and the profile's groups stay inside the window.

## Wording

**Decided (D2):** "Brightness" and "Colours", under "Appearance". The colour sets are named "Wikimedia Codex", "Spring"
and "Autumn" (D3, D4).

### The messages

| Key | en | fr | ru | uk |
|---|---|---|---|---|
| `appearance` (menu, fieldset) | Appearance | Apparence | Внешний вид | Зовнішній вигляд |
| `theme` (Brightness) | Brightness | Luminosité | Яркость | Яскравість |
| `theme.light` | Light | Claire | Светлая | Світла |
| `theme.dark` | Dark | Sombre | Тёмная | Темна |
| `theme.auto` | System | Système | Как в системе | Як у системі |
| `style` (Colours) | Colours | Couleurs | Цвета | Кольори |
| `style.contest` | As the contest ({0}) | Selon le concours ({0}) | Как в конкурсе ({0}) | Як у конкурсу ({0}) |
| `style.codex` | Wikimedia Codex | Wikimedia Codex | Wikimedia Codex | Wikimedia Codex |
| `style.spring` | Spring | Printemps | Весна | Весна |
| `style.autumn` | Autumn | Automne | Осень | Осінь |
| `theme.switch` (the toggle's title) | Appearance: {0}, {1} | Apparence : {0}, {1} | Внешний вид: {0}, {1} | Зовнішній вигляд: {0}, {1} |

**Notes on the messages:**

- **What changes:** only `theme` and fr `theme.light` change. ru "Яркость" and uk "Яскравість" are feminine like
  today's "Тема", so "Светлая / Тёмная", "Світла / Темна" stay. In fr, "Luminosité" is feminine, so "Clair" becomes
  "Claire". "Sombre" and "Système" don't change.
- **"Wikimedia Codex" in ru and uk:** the name stays in Latin letters, as a product's name. The same files already
  write "Wikimedia" so where it names the sign-in ("Входить через Wikimedia як {0}"), beside the Cyrillic "Вікімедіа" /
  "Викимедиа" in running text. In a list of Cyrillic words it reads as a name, not a description.
- **`style.contest`:** its `{0}` is the localised name of the set the contest gives: "As the contest (Autumn)",
  "Selon le concours (Automne)", "Как в конкурсе (Осень)", "Як у конкурсу (Осінь)".
- **Collisions:** no message today uses "Brightness", "Colours", "Spring", "Autumn", "Luminosité", "Couleurs", "Яркость",
  "Яскравість", "Цвета", "Кольори", "Весна", "Осень" or "Осінь". The nearest is uk `nav.group.order` "Порядок і вигляд"
  (ru "Порядок и вид"), the sort menu's group, which is close to uk "Зовнішній вигляд".
- **"Colour scheme" is avoided for the colour set:** CSS calls light or dark `color-scheme` (the property and the
  `prefers-color-scheme` media query), and so do the browsers' settings.

**How other products put it** (for the record):

- **Wikipedia's Appearance menu** (messages read from each wiki's API on 2026-12-10):

  | | en | fr | ru | uk |
  |---|---|---|---|---|
  | Menu | Appearance | Apparence | Внешний вид | Зовнішній вигляд |
  | The light/dark choice | Color | Couleur | Цвета | Кольорова тема |

  The maintainer rejected "colour" for light or dark: "it's a luminosity, shades of grey choice".
- **MediaWiki's name for a look** is "Skin" / Habillage / Тема оформления / Оформлення.
- **GitHub** has "Theme mode", **Slack** "Color mode" and "Themes".

### At phone width

Checked at 360 px, the narrowest common phone, in all four languages. Each group was mocked into a real fixture page
(`mobile-*.png`):

- **The navbar's Appearance menu fits** in every language. The widest item is fr "Selon le concours (Automne)", which fits
  in the menu inside the window. "Wikimedia Codex" is shorter than the "As the contest (…)" item in every language. No
  wrapping is needed.
- **The profile's Colours group doesn't fit as one row of buttons** (`.btn-group`, like today's Brightness group):
  - en: 366 px wide;
  - fr: 412 px;
  - ru and uk: just fit, at 353 and 349 px.

  It wraps inside its buttons and runs out of the window. **Proposal:** stack the four choices
  (`.btn-group-vertical`, one per line, full labels). Stacked, they take 205–258 px in every language (`mobile-profile-vertical.png`).
  Brightness stays one row.
- **Today, ru's Brightness row** already wraps "Как в системе" inside its button at 360 px. It is still readable; this is
  not new and not in scope.

## Previews

The previews were made with the browser fixture server (production CSP; jurors' placeholder images). The colour sets were
injected as the CSS of [Mechanism](#mechanism) for the screenshots only. They are rendered locally into the git-ignored
`.superpowers/tmp/themes/` of the worktree and are not committed.

Each sheet below has one row per variant, with light and dark side by side at full size. Each covers four kinds of page:

- **`votes`:** the gallery with the Votes menu open on "All";
- **`rejected`:** the gallery filtered to Rejected, with the menu open again;
- **`navbar`:** the navbar with its menu open;
- **`round`:** a round's Statistics tab, with the bar of rounds, the tabs and the help marks.

The sheets:

- **`spring-pages-<kind>.png`:** Wikimedia Codex (first row) and Spring.
- **`autumn-<kind>.png`:** the five Autumn variants of Q1.
- **`mobile-menu.png`, `mobile-profile.png`, `mobile-profile-vertical.png`:** the Appearance menu and the profile's groups
  at 360 px, in en, fr, ru and uk.
- **Earlier rounds:**
  - `palettes.png` and `sheet-*.png` (the first draft);
  - `wlm-variants-*.png` (the rejected reds);
  - `wlm-alt-*.png` (the four candidates that were not red).

## Work order

Each step is a PR to `master`, merged after review.

1. **Variables first** (no visible change):
   - give the hard-coded companions variables: `--wlx-link-on-image-rgb`, and the primary and link rgb values;
   - extend `codex-tokens.py --check` to the per-set blocks;
   - fix Codex's hovered selected text (4.16:1): `--wlx-current-fg` becomes the hover tone on the hover fill.
2. **The sets' CSS and `Style`:**
   - the Spring and Autumn blocks in `theme.css`, with the navbar band;
   - `controllers.Style` (the fixed values and the parse), and the layout's `data-wlx-style`, read from the `style` cookie
     only;
   - `theme.spec.js`'s contrast checks and axe per set;
   - UI practices §3.2 and §3.1.

   No user-facing control yet: a tester sets the cookie.
3. **The contest's default and the user's choice:**
   - the migration (`users.style`) and the resolution in `Secured` (contest type, series type);
   - POST `/style` and the sign-in copy;
   - the specs, including the negative authorization cases for `/style`;
   - the register line if the security review asks for one.
4. **The Appearance menu and the profile:**
   - the navbar menu's two groups and the profile fieldset, with Colours stacked;
   - the messages of D2 to D4 in all four files;
   - the user guide's text and screenshots;
   - the changelog fragment.

The tab icon (`fix/tab-icon`) is independent of all of these. It needs no change, whichever way Q6 goes.

## Open questions

**Q1. Autumn's colour: which wood or stone?**

**Where it stands:** of the four candidates that were not red (below), the maintainer liked stone `#6b5d4f` best ("stone
(wood?)") and asked for more variants around warm wood and stone. Here are four, with stone as the reference.

**Each one is checked against:**

- the ✗ red `#8f0000` (dark `#ff968a`);
- the rating star `--wlx-star` `#a36a00` (dark `#ffc107`);
- Spring's `#3c7000` (dark `#b3d65a`);
- Codex's `#3366cc` (dark `#88a3e8`).

Each one passes 4.5:1 for text and 3:1 for borders, focus and checkbox fills in both modes.

The selected fills are warm tints:

- **light mode:** the colour mixed with a cream `#fff8ee`, so that a chosen item doesn't read as the grey hover;
- **dark mode:** the light-mode colour mixed with the page.

The previews are `autumn-*.png`.

| Variant | Light text | Dark text / fill / border | Lowest text ratio, light / dark | Lowest border, focus, fill ratio, light / dark | ΔE ✗, light / dark | ΔE star | ΔE Spring | ΔE Codex |
|---|---|---|---:|---:|---:|---:|---:|---:|
| Stone | `#6b5d4f` | `#cbb89f` / `#726558` / `#9c8f7d` | 4.63 / 5.03 | 4.95 / 3.27 | 0.17 / 0.11 | 0.13 / 0.14 | 0.13 / 0.14 | 0.20 / 0.16 |
| Walnut | `#5e4b3c` | `#cbb3a2` / `#766659` / `#9c8b80` | 5.79 / 5.50 | 6.42 / 3.36 | 0.14 / 0.10 | 0.17 / 0.15 | 0.15 / 0.15 | 0.23 / 0.15 |
| Chestnut | `#704c32` | `#c8ab92` / `#7e5e46` / `#9a8573` | 5.37 / 5.05 | 5.91 / 3.15 | 0.12 / 0.10 | 0.14 / 0.15 | 0.15 / 0.15 | 0.24 / 0.16 |
| Oak (amber-brown) | `#705425` | `#d6b27a` / `#7e653b` / `#a48a62` | 5.05 / 5.17 | 5.48 / 3.36 | 0.14 / 0.10 | 0.12 / 0.11 | 0.12 / 0.12 | 0.25 / 0.20 |
| Olive-brown | `#615628` | `#cdc39a` / `#71673e` / `#9e977a` | 5.21 / 5.66 | 5.70 / 3.27 | 0.16 / 0.12 | 0.14 / 0.12 | 0.10 / 0.11 | 0.25 / 0.19 |

**Reading:**

- **Distances:** every variant is at least ΔE 0.10 from every reference colour.
  - The tightest pair is a warm dark-mode text against the dark ✗ text `#ff968a`, a salmon: Stone 0.11, the others 0.10.
    In dark mode every warm light tone is near a salmon, and none is a red.
  - Oak is nearest the rating star, at 0.11–0.12, and Olive-brown nearest Spring, at 0.10–0.11.
- **Stone** is the quietest: its highlight is close to the hover grey's warmth, and the set reads as "no colour".
- **Walnut** is a darker, deeper stone.
- **Chestnut** is the warmest wood. Its selected highlight is the clearest of the five on the previews, and it reads as
  autumn at a glance.
- **Oak** turns golden in dark mode, near the stars.
- **Olive-brown** turns khaki, near Spring's green family.

*Recommendation:* **Chestnut** (`#704c32`, dark `#c8ab92`), or **Walnut** (`#5e4b3c`, dark `#cbb3a2`) if the
maintainer wants to stay close to the stone they liked. Not Oak (the stars) or Olive-brown (Spring).

<details><summary>The contrast tables of the five Autumn variants</summary>

**Stone, light**

| Pair | Colours | Ratio | Needs |
|---|---|---:|---:|
| link / selected text on page | `#6b5d4f` on `#ffffff` | 6.36 | 4.5 |
| link on hover grey | `#6b5d4f` on `#eaecf0` | 5.37 | 4.5 |
| link on image grey (galleries) | `#584c41` on `#e3e3e3` | 6.48 | 4.5 |
| link hover on page | `#584c41` on `#ffffff` | 8.32 | 4.5 |
| selected text on selected fill | `#6b5d4f` on `#ece4d9` | 5.04 | 4.5 |
| selected text on selected fill, hovered | `#6b5d4f` on `#e3dbd0` | 4.63 | 4.5 |
| primary button: white on fill | `#ffffff` on `#6b5d4f` | 6.36 | 4.5 |
| primary button hovered | `#ffffff` on `#584c41` | 8.32 | 4.5 |
| primary button pressed | `#ffffff` on `#423a31` | 11.16 | 4.5 |
| selected border on page | `#6b5d4f` on `#ffffff` | 6.36 | 3 |
| selected border on its fill | `#6b5d4f` on `#ece4d9` | 5.04 | 3 |
| focus ring on page | `#6b5d4f` on `#ffffff` | 6.36 | 3 |
| focus ring on image grey | `#6b5d4f` on `#e3e3e3` | 4.95 | 3 |
| checkbox fill on page | `#6b5d4f` on `#ffffff` | 6.36 | 3 |
| navbar band on page | `#6b5d4f` on `#ffffff` | 6.36 | 3 |

**Stone, dark**

| Pair | Colours | Ratio | Needs |
|---|---|---:|---:|
| link / selected text on page | `#cbb89f` on `#101418` | 9.60 | 4.5 |
| link on hover grey | `#cbb89f` on `#27292d` | 7.56 | 4.5 |
| link on image grey (galleries) | `#cbb89f` on `#202122` | 8.37 | 4.5 |
| link hover on page | `#dbcdbc` on `#101418` | 11.87 | 4.5 |
| selected text on selected fill | `#cbb89f` on `#3e3834` | 5.99 | 4.5 |
| selected text on selected fill, hovered | `#cbb89f` on `#4b433c` | 5.03 | 4.5 |
| primary button: white on fill | `#ffffff` on `#726558` | 5.65 | 4.5 |
| primary button hovered | `#ffffff` on `#61564b` | 7.14 | 4.5 |
| primary button pressed | `#ffffff` on `#50473e` | 9.08 | 4.5 |
| selected border on page | `#9c8f7d` on `#101418` | 5.85 | 3 |
| selected border on its fill | `#9c8f7d` on `#3e3834` | 3.65 | 3 |
| focus ring on page | `#9c8f7d` on `#101418` | 5.85 | 3 |
| focus ring on image grey | `#9c8f7d` on `#202122` | 5.10 | 3 |
| checkbox fill on page | `#726558` on `#101418` | 3.27 | 3 |
| navbar band on page | `#9c8f7d` on `#101418` | 5.85 | 3 |

**Walnut, light**

| Pair | Colours | Ratio | Needs |
|---|---|---:|---:|
| link / selected text on page | `#5e4b3c` on `#ffffff` | 8.24 | 4.5 |
| link on hover grey | `#5e4b3c` on `#eaecf0` | 6.97 | 4.5 |
| link on image grey (galleries) | `#4d3e31` on `#e3e3e3` | 7.99 | 4.5 |
| link hover on page | `#4d3e31` on `#ffffff` | 10.25 | 4.5 |
| selected text on selected fill | `#5e4b3c` on `#eae2d7` | 6.42 | 4.5 |
| selected text on selected fill, hovered | `#5e4b3c` on `#e0d7cc` | 5.79 | 4.5 |
| primary button: white on fill | `#ffffff` on `#5e4b3c` | 8.24 | 4.5 |
| primary button hovered | `#ffffff` on `#4d3e31` | 10.25 | 4.5 |
| primary button pressed | `#ffffff` on `#3a2f25` | 13.02 | 4.5 |
| selected border on page | `#5e4b3c` on `#ffffff` | 8.24 | 3 |
| selected border on its fill | `#5e4b3c` on `#eae2d7` | 6.42 | 3 |
| focus ring on page | `#5e4b3c` on `#ffffff` | 8.24 | 3 |
| focus ring on image grey | `#5e4b3c` on `#e3e3e3` | 6.42 | 3 |
| checkbox fill on page | `#5e4b3c` on `#ffffff` | 8.24 | 3 |
| navbar band on page | `#5e4b3c` on `#ffffff` | 8.24 | 3 |

**Walnut, dark**

| Pair | Colours | Ratio | Needs |
|---|---|---:|---:|
| link / selected text on page | `#cbb3a2` on `#101418` | 9.26 | 4.5 |
| link on hover grey | `#cbb3a2` on `#27292d` | 7.29 | 4.5 |
| link on image grey (galleries) | `#cbb3a2` on `#202122` | 8.07 | 4.5 |
| link hover on page | `#dbcabe` on `#101418` | 11.63 | 4.5 |
| selected text on selected fill | `#cbb3a2` on `#37302a` | 6.49 | 4.5 |
| selected text on selected fill, hovered | `#cbb3a2` on `#43382f` | 5.69 | 4.5 |
| primary button: white on fill | `#ffffff` on `#766659` | 5.50 | 4.5 |
| primary button hovered | `#ffffff` on `#64574c` | 6.98 | 4.5 |
| primary button pressed | `#ffffff` on `#53473e` | 8.98 | 4.5 |
| selected border on page | `#9c8b80` on `#101418` | 5.65 | 3 |
| selected border on its fill | `#9c8b80` on `#37302a` | 3.97 | 3 |
| focus ring on page | `#9c8b80` on `#101418` | 5.65 | 3 |
| focus ring on image grey | `#9c8b80` on `#202122` | 4.93 | 3 |
| checkbox fill on page | `#766659` on `#101418` | 3.36 | 3 |
| navbar band on page | `#9c8b80` on `#101418` | 5.65 | 3 |

**Chestnut, light**

| Pair | Colours | Ratio | Needs |
|---|---|---:|---:|
| link / selected text on page | `#704c32` on `#ffffff` | 7.58 | 4.5 |
| link on hover grey | `#704c32` on `#eaecf0` | 6.41 | 4.5 |
| link on image grey (galleries) | `#5c3e29` on `#e3e3e3` | 7.52 | 4.5 |
| link hover on page | `#5c3e29` on `#ffffff` | 9.65 | 4.5 |
| selected text on selected fill | `#704c32` on `#ece2d6` | 5.93 | 4.5 |
| selected text on selected fill, hovered | `#704c32` on `#e4d7ca` | 5.37 | 4.5 |
| primary button: white on fill | `#ffffff` on `#704c32` | 7.58 | 4.5 |
| primary button hovered | `#ffffff` on `#5c3e29` | 9.65 | 4.5 |
| primary button pressed | `#ffffff` on `#452f1f` | 12.50 | 4.5 |
| selected border on page | `#704c32` on `#ffffff` | 7.58 | 3 |
| selected border on its fill | `#704c32` on `#ece2d6` | 5.93 | 3 |
| focus ring on page | `#704c32` on `#ffffff` | 7.58 | 3 |
| focus ring on image grey | `#704c32` on `#e3e3e3` | 5.91 | 3 |
| checkbox fill on page | `#704c32` on `#ffffff` | 7.58 | 3 |
| navbar band on page | `#704c32` on `#ffffff` | 7.58 | 3 |

**Chestnut, dark**

| Pair | Colours | Ratio | Needs |
|---|---|---:|---:|
| link / selected text on page | `#c8ab92` on `#101418` | 8.54 | 4.5 |
| link on hover grey | `#c8ab92` on `#27292d` | 6.73 | 4.5 |
| link on image grey (galleries) | `#c8ab92` on `#202122` | 7.45 | 4.5 |
| link hover on page | `#d8c4b3` on `#101418` | 10.98 | 4.5 |
| selected text on selected fill | `#c8ab92` on `#403025` | 5.81 | 4.5 |
| selected text on selected fill, hovered | `#c8ab92` on `#4e3829` | 5.05 | 4.5 |
| primary button: white on fill | `#ffffff` on `#7e5e46` | 5.87 | 4.5 |
| primary button hovered | `#ffffff` on `#6b503c` | 7.40 | 4.5 |
| primary button pressed | `#ffffff` on `#584231` | 9.38 | 4.5 |
| selected border on page | `#9a8573` on `#101418` | 5.26 | 3 |
| selected border on its fill | `#9a8573` on `#403025` | 3.58 | 3 |
| focus ring on page | `#9a8573` on `#101418` | 5.26 | 3 |
| focus ring on image grey | `#9a8573` on `#202122` | 4.59 | 3 |
| checkbox fill on page | `#7e5e46` on `#101418` | 3.15 | 3 |
| navbar band on page | `#9a8573` on `#101418` | 5.26 | 3 |

**Oak (amber-brown), light**

| Pair | Colours | Ratio | Needs |
|---|---|---:|---:|
| link / selected text on page | `#705425` on `#ffffff` | 7.04 | 4.5 |
| link on hover grey | `#705425` on `#eaecf0` | 5.95 | 4.5 |
| link on image grey (galleries) | `#5c451e` on `#e3e3e3` | 7.04 | 4.5 |
| link hover on page | `#5c451e` on `#ffffff` | 9.03 | 4.5 |
| selected text on selected fill | `#705425` on `#ece3d4` | 5.53 | 4.5 |
| selected text on selected fill, hovered | `#705425` on `#e4d9c8` | 5.05 | 4.5 |
| primary button: white on fill | `#ffffff` on `#705425` | 7.04 | 4.5 |
| primary button hovered | `#ffffff` on `#5c451e` | 9.03 | 4.5 |
| primary button pressed | `#ffffff` on `#453417` | 11.95 | 4.5 |
| selected border on page | `#705425` on `#ffffff` | 7.04 | 3 |
| selected border on its fill | `#705425` on `#ece3d4` | 5.53 | 3 |
| focus ring on page | `#705425` on `#ffffff` | 7.04 | 3 |
| focus ring on image grey | `#705425` on `#e3e3e3` | 5.48 | 3 |
| checkbox fill on page | `#705425` on `#ffffff` | 7.04 | 3 |
| navbar band on page | `#705425` on `#ffffff` | 7.04 | 3 |

**Oak (amber-brown), dark**

| Pair | Colours | Ratio | Needs |
|---|---|---:|---:|
| link / selected text on page | `#d6b27a` on `#101418` | 9.26 | 4.5 |
| link on hover grey | `#d6b27a` on `#27292d` | 7.29 | 4.5 |
| link on image grey (galleries) | `#d6b27a` on `#202122` | 8.07 | 4.5 |
| link hover on page | `#e2c9a2` on `#101418` | 11.55 | 4.5 |
| selected text on selected fill | `#d6b27a` on `#40341e` | 6.08 | 4.5 |
| selected text on selected fill, hovered | `#d6b27a` on `#4e3e20` | 5.17 | 4.5 |
| primary button: white on fill | `#ffffff` on `#7e653b` | 5.51 | 4.5 |
| primary button hovered | `#ffffff` on `#6b5632` | 6.99 | 4.5 |
| primary button pressed | `#ffffff` on `#584729` | 8.94 | 4.5 |
| selected border on page | `#a48a62` on `#101418` | 5.63 | 3 |
| selected border on its fill | `#a48a62` on `#40341e` | 3.70 | 3 |
| focus ring on page | `#a48a62` on `#101418` | 5.63 | 3 |
| focus ring on image grey | `#a48a62` on `#202122` | 4.91 | 3 |
| checkbox fill on page | `#7e653b` on `#101418` | 3.36 | 3 |
| navbar band on page | `#a48a62` on `#101418` | 5.63 | 3 |

**Olive-brown, light**

| Pair | Colours | Ratio | Needs |
|---|---|---:|---:|
| link / selected text on page | `#615628` on `#ffffff` | 7.32 | 4.5 |
| link on hover grey | `#615628` on `#eaecf0` | 6.19 | 4.5 |
| link on image grey (galleries) | `#504721` on `#e3e3e3` | 7.23 | 4.5 |
| link hover on page | `#504721` on `#ffffff` | 9.27 | 4.5 |
| selected text on selected fill | `#615628` on `#eae3d4` | 5.73 | 4.5 |
| selected text on selected fill, hovered | `#615628` on `#e1d9c8` | 5.21 | 4.5 |
| primary button: white on fill | `#ffffff` on `#615628` | 7.32 | 4.5 |
| primary button hovered | `#ffffff` on `#504721` | 9.27 | 4.5 |
| primary button pressed | `#ffffff` on `#3c3519` | 12.24 | 4.5 |
| selected border on page | `#615628` on `#ffffff` | 7.32 | 3 |
| selected border on its fill | `#615628` on `#eae3d4` | 5.73 | 3 |
| focus ring on page | `#615628` on `#ffffff` | 7.32 | 3 |
| focus ring on image grey | `#615628` on `#e3e3e3` | 5.70 | 3 |
| checkbox fill on page | `#615628` on `#ffffff` | 7.32 | 3 |
| navbar band on page | `#615628` on `#ffffff` | 7.32 | 3 |

**Olive-brown, dark**

| Pair | Colours | Ratio | Needs |
|---|---|---:|---:|
| link / selected text on page | `#cdc39a` on `#101418` | 10.45 | 4.5 |
| link on hover grey | `#cdc39a` on `#27292d` | 8.23 | 4.5 |
| link on image grey (galleries) | `#cdc39a` on `#202122` | 9.12 | 4.5 |
| link hover on page | `#dcd5b8` on `#101418` | 12.55 | 4.5 |
| selected text on selected fill | `#cdc39a` on `#383520` | 6.99 | 4.5 |
| selected text on selected fill, hovered | `#cdc39a` on `#453f22` | 5.97 | 4.5 |
| primary button: white on fill | `#ffffff` on `#71673e` | 5.66 | 4.5 |
| primary button hovered | `#ffffff` on `#605835` | 7.13 | 4.5 |
| primary button pressed | `#ffffff` on `#4f482b` | 9.15 | 4.5 |
| selected border on page | `#9e977a` on `#101418` | 6.31 | 3 |
| selected border on its fill | `#9e977a` on `#383520` | 4.22 | 3 |
| focus ring on page | `#9e977a` on `#101418` | 6.31 | 3 |
| focus ring on image grey | `#9e977a` on `#202122` | 5.50 | 3 |
| checkbox fill on page | `#71673e` on `#101418` | 3.27 | 3 |
| navbar band on page | `#9e977a` on `#101418` | 6.31 | 3 |

</details>

<details><summary>Rejected earlier (2026-12-10): the WLM reds and the candidates that were not red</summary>

**The three reds:** rejected as reds.

| Red | Light | Dark | ΔE from ✗, light / dark |
|---|---|---|---|
| (a) crimson | `#b3164b` | `#f490c8` | 0.11 / 0.09 |
| (b) the site's own red, the ✗ colour itself | `#8f0000` | `#ff968a` | 0 / 0 |
| (c) magenta-crimson | `#a8166e` | `#ec8fd9` | 0.15 / 0.12 |

**The four candidates that were not red.** The maintainer liked Stone best, which led to Q1's variants.

| Option | Mode | Text | ΔE ✓ | ΔE ✗ | ΔE Spring | ΔE Codex | ΔE star | Lowest text ratio | Lowest border/focus ratio |
|---|---|---|---:|---:|---:|---:|---:|---:|---:|
| Steel blue | light | `#1d6a96` | 0.16 | 0.28 | 0.19 | 0.09 | 0.23 | 4.60 | 4.60 |
| Steel blue | dark | `#7cc0e8` | 0.15 | 0.21 | 0.21 | 0.08 | 0.26 | 5.91 | 3.13 |
| Teal | light | `#006d77` | 0.11 | 0.26 | 0.14 | 0.15 | 0.21 | 4.71 | 4.74 |
| Teal | dark | `#62c2d6` | 0.12 | 0.22 | 0.19 | 0.10 | 0.26 | 5.67 | 3.26 |
| Slate violet | light | `#5b4e8c` | 0.19 | 0.21 | 0.24 | 0.12 | 0.23 | 5.42 | 5.62 |
| Slate violet | dark | `#c4aaf5` | 0.24 | 0.16 | 0.27 | 0.09 | 0.27 | 5.74 | 3.22 |
| Stone | light | `#6b5d4f` | 0.13 | 0.17 | 0.13 | 0.20 | 0.13 | 4.94 | 4.95 |
| Stone | dark | `#cbb89f` | 0.15 | 0.11 | 0.14 | 0.16 | 0.14 | 5.20 | 3.56 |

**Directions dropped before rendering:**

- **Brick or terracotta** (`#9c4a1a`, dark `#f5a66b`): its dark text is ΔE 0.06 from the ✗ text.
- **Gold or ochre** (`#8a6500`, dark `#e8b04a`): it is ΔE 0.05–0.07 from the rating star.

**(a) crimson, light**

| Pair | Colours | Ratio | Needs |
|---|---|---:|---:|
| link / selected text on page | `#b3164b` on `#ffffff` | 6.70 | 4.5 |
| link on hover grey | `#b3164b` on `#eaecf0` | 5.67 | 4.5 |
| link on image grey (galleries) | `#93123e` on `#e3e3e3` | 6.83 | 4.5 |
| link hover on page | `#93123e` on `#ffffff` | 8.76 | 4.5 |
| selected text on selected fill | `#b3164b` on `#fdebf1` | 5.85 | 4.5 |
| selected text on selected fill, hovered | `#b3164b` on `#fad7e3` | 5.07 | 4.5 |
| primary button: white on fill | `#ffffff` on `#b3164b` | 6.70 | 4.5 |
| primary button hovered | `#ffffff` on `#93123e` | 8.76 | 4.5 |
| primary button pressed | `#ffffff` on `#6e0e2f` | 11.89 | 4.5 |
| selected border on page | `#b3164b` on `#ffffff` | 6.70 | 3 |
| selected border on its fill | `#b3164b` on `#fdebf1` | 5.85 | 3 |
| focus ring on page | `#b3164b` on `#ffffff` | 6.70 | 3 |
| focus ring on image grey | `#b3164b` on `#e3e3e3` | 5.22 | 3 |
| checkbox fill on page | `#b3164b` on `#ffffff` | 6.70 | 3 |
| navbar band on page | `#b3164b` on `#ffffff` | 6.70 | 3 |

**(a) crimson, dark**

| Pair | Colours | Ratio | Needs |
|---|---|---:|---:|
| link / selected text on page | `#f490c8` on `#101418` | 8.52 | 4.5 |
| link on hover grey | `#f490c8` on `#27292d` | 6.71 | 4.5 |
| link on image grey (galleries) | `#f490c8` on `#202122` | 7.43 | 4.5 |
| link hover on page | `#f8b5da` on `#101418` | 11.11 | 4.5 |
| selected text on selected fill | `#f490c8` on `#3a1229` | 7.45 | 4.5 |
| selected text on selected fill, hovered | `#f490c8` on `#53193b` | 6.16 | 4.5 |
| primary button: white on fill | `#ffffff` on `#c2185b` | 5.87 | 4.5 |
| primary button hovered | `#ffffff` on `#a3154d` | 7.58 | 4.5 |
| primary button pressed | `#ffffff` on `#7d103b` | 10.45 | 4.5 |
| selected border on page | `#e062a6` on `#101418` | 5.70 | 3 |
| selected border on its fill | `#e062a6` on `#3a1229` | 4.98 | 3 |
| focus ring on page | `#e062a6` on `#101418` | 5.70 | 3 |
| focus ring on image grey | `#e062a6` on `#202122` | 4.97 | 3 |
| checkbox fill on page | `#c2185b` on `#101418` | 3.15 | 3 |
| navbar band on page | `#e062a6` on `#101418` | 5.70 | 3 |

**(b) the site's red, light**

| Pair | Colours | Ratio | Needs |
|---|---|---:|---:|
| link / selected text on page | `#8f0000` on `#ffffff` | 9.69 | 4.5 |
| link on hover grey | `#8f0000` on `#eaecf0` | 8.19 | 4.5 |
| link on image grey (galleries) | `#8f0000` on `#e3e3e3` | 7.55 | 4.5 |
| link hover on page | `#6f0000` on `#ffffff` | 12.53 | 4.5 |
| selected text on selected fill | `#8f0000` on `#f8e5e5` | 7.99 | 4.5 |
| selected text on selected fill, hovered | `#8f0000` on `#f0cfcf` | 6.70 | 4.5 |
| primary button: white on fill | `#ffffff` on `#8f0000` | 9.69 | 4.5 |
| primary button hovered | `#ffffff` on `#6f0000` | 12.53 | 4.5 |
| primary button pressed | `#ffffff` on `#5c0000` | 14.43 | 4.5 |
| selected border on page | `#8f0000` on `#ffffff` | 9.69 | 3 |
| selected border on its fill | `#8f0000` on `#f8e5e5` | 7.99 | 3 |
| focus ring on page | `#8f0000` on `#ffffff` | 9.69 | 3 |
| focus ring on image grey | `#8f0000` on `#e3e3e3` | 7.55 | 3 |
| checkbox fill on page | `#8f0000` on `#ffffff` | 9.69 | 3 |
| navbar band on page | `#8f0000` on `#ffffff` | 9.69 | 3 |

**(b) the site's red, dark**

| Pair | Colours | Ratio | Needs |
|---|---|---:|---:|
| link / selected text on page | `#ff968a` on `#101418` | 8.79 | 4.5 |
| link on hover grey | `#ff968a` on `#27292d` | 6.93 | 4.5 |
| link on image grey (galleries) | `#ff968a` on `#202122` | 7.67 | 4.5 |
| link hover on page | `#ffb8ae` on `#101418` | 11.20 | 4.5 |
| selected text on selected fill | `#ff968a` on `#2b110e` | 8.39 | 4.5 |
| selected text on selected fill, hovered | `#ff968a` on `#46190f` | 7.10 | 4.5 |
| primary button: white on fill | `#ffffff` on `#c80e0e` | 5.96 | 4.5 |
| primary button hovered | `#ffffff` on `#a60b0b` | 7.85 | 4.5 |
| primary button pressed | `#ffffff` on `#850909` | 10.29 | 4.5 |
| selected border on page | `#f46e5d` on `#101418` | 6.37 | 3 |
| selected border on its fill | `#f46e5d` on `#2b110e` | 6.08 | 3 |
| focus ring on page | `#f46e5d` on `#101418` | 6.37 | 3 |
| focus ring on image grey | `#f46e5d` on `#202122` | 5.56 | 3 |
| checkbox fill on page | `#c80e0e` on `#101418` | 3.10 | 3 |
| navbar band on page | `#f46e5d` on `#101418` | 6.37 | 3 |

**(c) magenta-crimson, light**

| Pair | Colours | Ratio | Needs |
|---|---|---:|---:|
| link / selected text on page | `#a8166e` on `#ffffff` | 6.99 | 4.5 |
| link on hover grey | `#a8166e` on `#eaecf0` | 5.91 | 4.5 |
| link on image grey (galleries) | `#89125a` on `#e3e3e3` | 7.12 | 4.5 |
| link hover on page | `#89125a` on `#ffffff` | 9.14 | 4.5 |
| selected text on selected fill | `#a8166e` on `#fbe8f3` | 5.97 | 4.5 |
| selected text on selected fill, hovered | `#a8166e` on `#f6d2e8` | 5.09 | 4.5 |
| primary button: white on fill | `#ffffff` on `#a8166e` | 6.99 | 4.5 |
| primary button hovered | `#ffffff` on `#89125a` | 9.14 | 4.5 |
| primary button pressed | `#ffffff` on `#670d44` | 12.23 | 4.5 |
| selected border on page | `#a8166e` on `#ffffff` | 6.99 | 3 |
| selected border on its fill | `#a8166e` on `#fbe8f3` | 5.97 | 3 |
| focus ring on page | `#a8166e` on `#ffffff` | 6.99 | 3 |
| focus ring on image grey | `#a8166e` on `#e3e3e3` | 5.45 | 3 |
| checkbox fill on page | `#a8166e` on `#ffffff` | 6.99 | 3 |
| navbar band on page | `#a8166e` on `#ffffff` | 6.99 | 3 |

**(c) magenta-crimson, dark**

| Pair | Colours | Ratio | Needs |
|---|---|---:|---:|
| link / selected text on page | `#ec8fd9` on `#101418` | 8.37 | 4.5 |
| link on hover grey | `#ec8fd9` on `#27292d` | 6.59 | 4.5 |
| link on image grey (galleries) | `#ec8fd9` on `#202122` | 7.29 | 4.5 |
| link hover on page | `#f3b4e6` on `#101418` | 10.99 | 4.5 |
| selected text on selected fill | `#ec8fd9` on `#3a1030` | 7.32 | 4.5 |
| selected text on selected fill, hovered | `#ec8fd9` on `#521843` | 6.05 | 4.5 |
| primary button: white on fill | `#ffffff` on `#c4207f` | 5.44 | 4.5 |
| primary button hovered | `#ffffff` on `#a51b6b` | 7.07 | 4.5 |
| primary button pressed | `#ffffff` on `#821555` | 9.60 | 4.5 |
| selected border on page | `#d965b9` on `#101418` | 5.74 | 3 |
| selected border on its fill | `#d965b9` on `#3a1030` | 5.02 | 3 |
| focus ring on page | `#d965b9` on `#101418` | 5.74 | 3 |
| focus ring on image grey | `#d965b9` on `#202122` | 5.00 | 3 |
| checkbox fill on page | `#c4207f` on `#101418` | 3.40 | 3 |
| navbar band on page | `#d965b9` on `#101418` | 5.74 | 3 |

**Steel blue, light**

| Pair | Colours | Ratio | Needs |
|---|---|---:|---:|
| link / selected text on page | `#1d6a96` on `#ffffff` | 5.91 | 4.5 |
| link on hover grey | `#1d6a96` on `#eaecf0` | 5.00 | 4.5 |
| link on image grey (galleries) | `#17577b` on `#e3e3e3` | 6.09 | 4.5 |
| link hover on page | `#17577b` on `#ffffff` | 7.82 | 4.5 |
| selected text on selected fill | `#1d6a96` on `#e6f1f8` | 5.15 | 4.5 |
| selected text on selected fill, hovered | `#1d6a96` on `#d2e6f2` | 4.60 | 4.5 |
| primary button: white on fill | `#ffffff` on `#1d6a96` | 5.91 | 4.5 |
| primary button hovered | `#ffffff` on `#17577b` | 7.82 | 4.5 |
| primary button pressed | `#ffffff` on `#11415d` | 10.84 | 4.5 |
| selected border on page | `#1d6a96` on `#ffffff` | 5.91 | 3 |
| selected border on its fill | `#1d6a96` on `#e6f1f8` | 5.15 | 3 |
| focus ring on page | `#1d6a96` on `#ffffff` | 5.91 | 3 |
| focus ring on image grey | `#1d6a96` on `#e3e3e3` | 4.60 | 3 |
| checkbox fill on page | `#1d6a96` on `#ffffff` | 5.91 | 3 |
| navbar band on page | `#1d6a96` on `#ffffff` | 5.91 | 3 |

**Steel blue, dark**

| Pair | Colours | Ratio | Needs |
|---|---|---:|---:|
| link / selected text on page | `#7cc0e8` on `#101418` | 9.30 | 4.5 |
| link on hover grey | `#7cc0e8` on `#27292d` | 7.33 | 4.5 |
| link on image grey (galleries) | `#7cc0e8` on `#202122` | 8.11 | 4.5 |
| link hover on page | `#a6d5f0` on `#101418` | 11.80 | 4.5 |
| selected text on selected fill | `#7cc0e8` on `#102838` | 7.64 | 4.5 |
| selected text on selected fill, hovered | `#7cc0e8` on `#173a52` | 5.99 | 4.5 |
| primary button: white on fill | `#ffffff` on `#1d6a96` | 5.91 | 4.5 |
| primary button hovered | `#ffffff` on `#17577b` | 7.82 | 4.5 |
| primary button pressed | `#ffffff` on `#11415d` | 10.84 | 4.5 |
| selected border on page | `#4fa3d4` on `#101418` | 6.63 | 3 |
| selected border on its fill | `#4fa3d4` on `#102838` | 5.44 | 3 |
| focus ring on page | `#4fa3d4` on `#101418` | 6.63 | 3 |
| focus ring on image grey | `#4fa3d4` on `#202122` | 5.78 | 3 |
| checkbox fill on page | `#1d6a96` on `#101418` | 3.13 | 3 |
| navbar band on page | `#4fa3d4` on `#101418` | 6.63 | 3 |

**Teal, light**

| Pair | Colours | Ratio | Needs |
|---|---|---:|---:|
| link / selected text on page | `#006d77` on `#ffffff` | 6.08 | 4.5 |
| link on hover grey | `#006d77` on `#eaecf0` | 5.14 | 4.5 |
| link on image grey (galleries) | `#005961` on `#e3e3e3` | 6.29 | 4.5 |
| link hover on page | `#005961` on `#ffffff` | 8.07 | 4.5 |
| selected text on selected fill | `#006d77` on `#e2f3f4` | 5.32 | 4.5 |
| selected text on selected fill, hovered | `#006d77` on `#cbe8ea` | 4.71 | 4.5 |
| primary button: white on fill | `#ffffff` on `#006d77` | 6.08 | 4.5 |
| primary button hovered | `#ffffff` on `#005961` | 8.07 | 4.5 |
| primary button pressed | `#ffffff` on `#00434a` | 11.04 | 4.5 |
| selected border on page | `#006d77` on `#ffffff` | 6.08 | 3 |
| selected border on its fill | `#006d77` on `#e2f3f4` | 5.32 | 3 |
| focus ring on page | `#006d77` on `#ffffff` | 6.08 | 3 |
| focus ring on image grey | `#006d77` on `#e3e3e3` | 4.74 | 3 |
| checkbox fill on page | `#006d77` on `#ffffff` | 6.08 | 3 |
| navbar band on page | `#006d77` on `#ffffff` | 6.08 | 3 |

**Teal, dark**

| Pair | Colours | Ratio | Needs |
|---|---|---:|---:|
| link / selected text on page | `#62c2d6` on `#101418` | 8.99 | 4.5 |
| link on hover grey | `#62c2d6` on `#27292d` | 7.08 | 4.5 |
| link on image grey (galleries) | `#62c2d6` on `#202122` | 7.84 | 4.5 |
| link hover on page | `#93d6e3` on `#101418` | 11.42 | 4.5 |
| selected text on selected fill | `#62c2d6` on `#0b2a30` | 7.35 | 4.5 |
| selected text on selected fill, hovered | `#62c2d6` on `#103d45` | 5.75 | 4.5 |
| primary button: white on fill | `#ffffff` on `#00727d` | 5.67 | 4.5 |
| primary button hovered | `#ffffff` on `#005e67` | 7.51 | 4.5 |
| primary button pressed | `#ffffff` on `#004a51` | 10.01 | 4.5 |
| selected border on page | `#3aa9be` on `#101418` | 6.69 | 3 |
| selected border on its fill | `#3aa9be` on `#0b2a30` | 5.47 | 3 |
| focus ring on page | `#3aa9be` on `#101418` | 6.69 | 3 |
| focus ring on image grey | `#3aa9be` on `#202122` | 5.84 | 3 |
| checkbox fill on page | `#00727d` on `#101418` | 3.26 | 3 |
| navbar band on page | `#3aa9be` on `#101418` | 6.69 | 3 |

**Slate violet, light**

| Pair | Colours | Ratio | Needs |
|---|---|---:|---:|
| link / selected text on page | `#5b4e8c` on `#ffffff` | 7.21 | 4.5 |
| link on hover grey | `#5b4e8c` on `#eaecf0` | 6.09 | 4.5 |
| link on image grey (galleries) | `#4a3f74` on `#e3e3e3` | 7.26 | 4.5 |
| link hover on page | `#4a3f74` on `#ffffff` | 9.32 | 4.5 |
| selected text on selected fill | `#5b4e8c` on `#efedf7` | 6.22 | 4.5 |
| selected text on selected fill, hovered | `#5b4e8c` on `#e1ddf0` | 5.42 | 4.5 |
| primary button: white on fill | `#ffffff` on `#5b4e8c` | 7.21 | 4.5 |
| primary button hovered | `#ffffff` on `#4a3f74` | 9.32 | 4.5 |
| primary button pressed | `#ffffff` on `#372f57` | 12.30 | 4.5 |
| selected border on page | `#5b4e8c` on `#ffffff` | 7.21 | 3 |
| selected border on its fill | `#5b4e8c` on `#efedf7` | 6.22 | 3 |
| focus ring on page | `#5b4e8c` on `#ffffff` | 7.21 | 3 |
| focus ring on image grey | `#5b4e8c` on `#e3e3e3` | 5.62 | 3 |
| checkbox fill on page | `#5b4e8c` on `#ffffff` | 7.21 | 3 |
| navbar band on page | `#5b4e8c` on `#ffffff` | 7.21 | 3 |

**Slate violet, dark**

| Pair | Colours | Ratio | Needs |
|---|---|---:|---:|
| link / selected text on page | `#c4aaf5` on `#101418` | 9.17 | 4.5 |
| link on hover grey | `#c4aaf5` on `#27292d` | 7.23 | 4.5 |
| link on image grey (galleries) | `#c4aaf5` on `#202122` | 8.00 | 4.5 |
| link hover on page | `#d8c6f9` on `#101418` | 11.77 | 4.5 |
| selected text on selected fill | `#c4aaf5` on `#251d3d` | 7.88 | 4.5 |
| selected text on selected fill, hovered | `#c4aaf5` on `#342a55` | 6.48 | 4.5 |
| primary button: white on fill | `#ffffff` on `#6a5ba6` | 5.74 | 4.5 |
| primary button hovered | `#ffffff` on `#5b4e8c` | 7.21 | 4.5 |
| primary button pressed | `#ffffff` on `#4a3f74` | 9.32 | 4.5 |
| selected border on page | `#9d86dc` on `#101418` | 6.06 | 3 |
| selected border on its fill | `#9d86dc` on `#251d3d` | 5.20 | 3 |
| focus ring on page | `#9d86dc` on `#101418` | 6.06 | 3 |
| focus ring on image grey | `#9d86dc` on `#202122` | 5.28 | 3 |
| checkbox fill on page | `#6a5ba6` on `#101418` | 3.22 | 3 |
| navbar band on page | `#9d86dc` on `#101418` | 6.06 | 3 |

**Stone (first version), light**

| Pair | Colours | Ratio | Needs |
|---|---|---:|---:|
| link / selected text on page | `#6b5d4f` on `#ffffff` | 6.36 | 4.5 |
| link on hover grey | `#6b5d4f` on `#eaecf0` | 5.37 | 4.5 |
| link on image grey (galleries) | `#574b3f` on `#e3e3e3` | 6.59 | 4.5 |
| link hover on page | `#574b3f` on `#ffffff` | 8.46 | 4.5 |
| selected text on selected fill | `#6b5d4f` on `#f3f0ec` | 5.60 | 4.5 |
| selected text on selected fill, hovered | `#6b5d4f` on `#e8e2db` | 4.94 | 4.5 |
| primary button: white on fill | `#ffffff` on `#6b5d4f` | 6.36 | 4.5 |
| primary button hovered | `#ffffff` on `#574b3f` | 8.46 | 4.5 |
| primary button pressed | `#ffffff` on `#40372e` | 11.64 | 4.5 |
| selected border on page | `#6b5d4f` on `#ffffff` | 6.36 | 3 |
| selected border on its fill | `#6b5d4f` on `#f3f0ec` | 5.60 | 3 |
| focus ring on page | `#6b5d4f` on `#ffffff` | 6.36 | 3 |
| focus ring on image grey | `#6b5d4f` on `#e3e3e3` | 4.95 | 3 |
| checkbox fill on page | `#6b5d4f` on `#ffffff` | 6.36 | 3 |
| navbar band on page | `#6b5d4f` on `#ffffff` | 6.36 | 3 |

**Stone (first version), dark**

| Pair | Colours | Ratio | Needs |
|---|---|---:|---:|
| link / selected text on page | `#cbb89f` on `#101418` | 9.60 | 4.5 |
| link on hover grey | `#cbb89f` on `#27292d` | 7.56 | 4.5 |
| link on image grey (galleries) | `#cbb89f` on `#202122` | 8.37 | 4.5 |
| link hover on page | `#ddcfbc` on `#101418` | 12.09 | 4.5 |
| selected text on selected fill | `#cbb89f` on `#2a241d` | 7.96 | 4.5 |
| selected text on selected fill, hovered | `#cbb89f` on `#3a3228` | 6.54 | 4.5 |
| primary button: white on fill | `#ffffff` on `#7a6a5a` | 5.20 | 4.5 |
| primary button hovered | `#ffffff` on `#6b5d4f` | 6.36 | 4.5 |
| primary button pressed | `#ffffff` on `#574b3f` | 8.46 | 4.5 |
| selected border on page | `#a8957e` on `#101418` | 6.40 | 3 |
| selected border on its fill | `#a8957e` on `#2a241d` | 5.31 | 3 |
| focus ring on page | `#a8957e` on `#101418` | 6.40 | 3 |
| focus ring on image grey | `#a8957e` on `#202122` | 5.58 | 3 |
| checkbox fill on page | `#7a6a5a` on `#101418` | 3.56 | 3 |
| navbar band on page | `#a8957e` on `#101418` | 6.40 | 3 |

</details>

**Q4. Which colours do the signed-out pages show?**

- (a) **Wikimedia Codex, unless the browser's `style` cookie holds an explicit choice.**
- (b) The last contest's colours, from a cookie written with the resolved set on each page.
- (c) As (a), and an invitation or password page that names a contest shows that contest's colours.

*Recommendation:* (a). (c) is a small addition later. No Colours switch on the login page.

**Q6. Do the wordmark and the tab icon follow the colour set?**

- (a) **No.** Both show the vote colours, which are the same in every set.
- (b) The wordmark's W in the set's colour.
- (c) A tab icon per set.

*Recommendation:* (a).

**Q7. The navbar band.**

- (a) **A 3 px band in the set's colour on Spring and Autumn**, as the sites have, and none for Wikimedia Codex.
- (b) No band: only the controls change colour.

*Recommendation:* (a). It is what makes the set recognisable at a glance in the previews.

**Q8. Does the default brightness change with the colour set?** Today a user who never chose one gets dark.
*Recommendation:* no. Brightness and colours stay independent.

Decided and closed:

- Q2 (who decides a contest's default) and Q3 (per user or per contest): D1.
- Q5 (the wording): D2 to D4.

## Not in this plan

- Fonts, shapes or layouts per colour set: a set is only colours.
- Changing the vote, danger, star or track colours.
- A default set for other contest types (Wiki Loves Folklore, Science): they get Wikimedia Codex (D1).
- An admin's override of a contest's default (D1).
- The user guide's screenshots, which step 4 updates.
