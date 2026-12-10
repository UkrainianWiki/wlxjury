# Contest themes: "Spring" and "Autumn" beside Wikimedia Codex

**Status:** Decided (2026-12-10). The maintainer's decisions are under [Decisions](#decisions). No question is open.
Built: step 1 (#386); step 2 (#391), the sets' CSS and `controllers.Style` read from the `style` cookie; step 3 (#393),
the contest's default and the user's choice; step 4, the Appearance menu and the profile (see [Work order](#work-order),
[As built in step 3](#as-built-in-step-3) and [As built in step 4](#as-built-in-step-4)). Steps 3 and 4 ship in the same
release.

**Goal:** besides today's look, "Wikimedia Codex", two more colour sets, after the two Ukrainian contest sites:

- **Spring:** a leaf green, after https://wikilovesearth.org.ua/ but stronger than that site's green. It is the default
  for WLE contests.
- **Autumn:** chestnut brown (D6). It is the default for WLM contests, after https://wlm.org.ua/ but not its red, which is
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

**D6. Autumn's colours are Chestnut:** `#704c32`, and `#c8ab92` in dark mode (2026-12-10).

- **The full set:** in [Palettes](#roles), with its contrast under [Autumn's contrast](#autumns-contrast-wcag-2).
- **Rejected candidates:** listed in [Autumn: the candidates not chosen](#autumn-the-candidates-not-chosen):
  - the earlier reds;
  - the four candidates that were not red;
  - the other wood and stone variants: Stone, Walnut, Oak and Olive-brown.

**D7. The wordmark and the tab icon stay fixed** (2026-12-10, was Q6). They don't follow the colour set. Both draw the ✓
and ✗ in the vote colours, which are the same in every set.

**D8. Spring and Autumn get a 3 px band in their colour on the navbar** (2026-12-10, was Q7). Wikimedia Codex gets none.
See "Navbar band" under [Mechanism](#mechanism).

**D9. The default brightness doesn't change with the colour set** (2026-12-10, was Q8). Brightness and colours stay
independent. A user who never chose a brightness gets dark, as today, in every set.

**D10. The signed-out pages** (2026-12-10, was Q4):

- **No Colours picker before sign-in.** The login page keeps its Brightness switch only. Brightness is a comfort setting
  for day and night; the colours aren't needed before sign-in.
- **An invitation page** (`/invitation/:token` with a live invitation) shows the look of the contest it invites to, by
  the "As the contest" rule: a WLM contest gives Autumn, a WLE contest Spring, and any other contest Wikimedia Codex.
- **The login page and the other signed-out pages** show the look this browser last showed while signed in. The `style`
  cookie stores that resolved set (`codex`, `spring` or `autumn`), never "As the contest".
- **A first visit with no cookie** shows Wikimedia Codex.
- **Rejected: choosing by calendar or season.** The hemisphere is unknown, and colours that change with the date would
  feel arbitrary.

The cookie and the security points are under [Which colours a page shows](#which-colours-a-page-shows).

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
- **Links on the image grey:** `--wlx-link-on-image-rgb` and its hover, `--wlx-link-hover-on-image-rgb` (step 1). In light
  mode the link takes the hover tone and its hover the active tone, as Codex does; in dark mode they are the page's link
  and link hover.
- **The selected highlight pointed at:** `--wlx-current-hover-bg` and `--wlx-current-hover-fg` (step 1), the selected
  fill's hover tone with the link's hover tone. They follow the tokens above, so a set sets nothing more for them.

Everything else stays Codex's: the greys, the text, the hover grey, the borders of controls, alerts, badges other than
primary, and the vote, danger and star colours.

Autumn's columns are Chestnut (D6).

| Role | Spring light | Spring dark | Autumn light (Chestnut) | Autumn dark (Chestnut) | Codex light / dark (today) |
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
| Border, focus ring, navbar band, cut line | `#3c7000` | `#8fb83c` | `#704c32` | `#9a8573` | `#3366cc` / `#6485d1` |
| Link on the image grey | `#2f5900` | `#b3d65a` | `#5c3e29` | `#c8ab92` | `#3056a9` / `#88a3e8` |
| … hover | `#224000` | `#c9e38a` | `#452f1f` | `#d8c4b3` | `#233566` / `#a6bbf5` |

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
| link hover on image grey | `#224000` on `#e3e3e3` | 9.08 | 4.5 |
| link hover on page | `#2f5900` on `#ffffff` | 8.24 | 4.5 |
| selected text on selected fill | `#3c7000` on `#edf6e0` | 5.37 | 4.5 |
| selected text on selected fill, hovered (the hover tone, step 1) | `#2f5900` on `#dfefc9` | 6.80 | 4.5 |
| primary button: white on fill | `#ffffff` on `#3c7000` | 5.98 | 4.5 |
| primary button hovered | `#ffffff` on `#2f5900` | 8.24 | 4.5 |
| primary button pressed | `#ffffff` on `#224000` | 11.66 | 4.5 |
| selected border on page | `#3c7000` on `#ffffff` | 5.98 | 3 |
| selected border on its fill | `#3c7000` on `#edf6e0` | 5.37 | 3 |
| focus ring on page | `#3c7000` on `#ffffff` | 5.98 | 3 |
| focus ring on image grey | `#3c7000` on `#e3e3e3` | 4.66 | 3 |
| checkbox fill on page | `#3c7000` on `#ffffff` | 5.98 | 3 |
| navbar band on page | `#3c7000` on `#ffffff` | 5.98 | 3 |
| cut line border on image grey | `#3c7000` on `#e3e3e3` | 4.66 | 3 |

**Spring, dark**

| Pair | Colours | Ratio | Needs |
|---|---|---:|---:|
| link / selected text on page | `#b3d65a` on `#101418` | 11.17 | 4.5 |
| link on hover grey | `#b3d65a` on `#27292d` | 8.80 | 4.5 |
| link on image grey (galleries) | `#b3d65a` on `#202122` | 9.74 | 4.5 |
| link hover on image grey | `#c9e38a` on `#202122` | 11.40 | 4.5 |
| link hover on page | `#c9e38a` on `#101418` | 13.07 | 4.5 |
| selected text on selected fill | `#b3d65a` on `#1e2b0c` | 9.02 | 4.5 |
| selected text on selected fill, hovered (the hover tone, step 1) | `#c9e38a` on `#2b3f12` | 8.14 | 4.5 |
| primary button: white on fill | `#ffffff` on `#3c7000` | 5.98 | 4.5 |
| primary button hovered | `#ffffff` on `#2f5900` | 8.24 | 4.5 |
| primary button pressed | `#ffffff` on `#224000` | 11.66 | 4.5 |
| selected border on page | `#8fb83c` on `#101418` | 8.01 | 3 |
| selected border on its fill | `#8fb83c` on `#1e2b0c` | 6.46 | 3 |
| focus ring on page | `#8fb83c` on `#101418` | 8.01 | 3 |
| focus ring on image grey | `#8fb83c` on `#202122` | 6.98 | 3 |
| checkbox fill on page | `#3c7000` on `#101418` | 3.09 | 3 |
| navbar band on page | `#8fb83c` on `#101418` | 8.01 | 3 |
| cut line border on image grey | `#8fb83c` on `#202122` | 6.98 | 3 |

For comparison, Codex fails one of these rows today: in light mode, selected text on the hovered selected fill, `#36c` on
`#d9e2ff`, is 4.16:1.

### Autumn's contrast (WCAG 2)

Chestnut (D6), on the same surfaces. Every pair passes.

**Chestnut, light**

| Pair | Colours | Ratio | Needs |
|---|---|---:|---:|
| link / selected text on page | `#704c32` on `#ffffff` | 7.58 | 4.5 |
| link on hover grey | `#704c32` on `#eaecf0` | 6.41 | 4.5 |
| link on image grey (galleries) | `#5c3e29` on `#e3e3e3` | 7.52 | 4.5 |
| link hover on image grey | `#452f1f` on `#e3e3e3` | 9.74 | 4.5 |
| link hover on page | `#5c3e29` on `#ffffff` | 9.65 | 4.5 |
| selected text on selected fill | `#704c32` on `#ece2d6` | 5.93 | 4.5 |
| selected text on selected fill, hovered (the hover tone, step 1) | `#5c3e29` on `#e4d7ca` | 6.83 | 4.5 |
| primary button: white on fill | `#ffffff` on `#704c32` | 7.58 | 4.5 |
| primary button hovered | `#ffffff` on `#5c3e29` | 9.65 | 4.5 |
| primary button pressed | `#ffffff` on `#452f1f` | 12.50 | 4.5 |
| selected border on page | `#704c32` on `#ffffff` | 7.58 | 3 |
| selected border on its fill | `#704c32` on `#ece2d6` | 5.93 | 3 |
| focus ring on page | `#704c32` on `#ffffff` | 7.58 | 3 |
| focus ring on image grey | `#704c32` on `#e3e3e3` | 5.91 | 3 |
| checkbox fill on page | `#704c32` on `#ffffff` | 7.58 | 3 |
| navbar band on page | `#704c32` on `#ffffff` | 7.58 | 3 |
| cut line border on image grey | `#704c32` on `#e3e3e3` | 5.91 | 3 |

**Chestnut, dark**

| Pair | Colours | Ratio | Needs |
|---|---|---:|---:|
| link / selected text on page | `#c8ab92` on `#101418` | 8.54 | 4.5 |
| link on hover grey | `#c8ab92` on `#27292d` | 6.73 | 4.5 |
| link on image grey (galleries) | `#c8ab92` on `#202122` | 7.45 | 4.5 |
| link hover on image grey | `#d8c4b3` on `#202122` | 9.57 | 4.5 |
| link hover on page | `#d8c4b3` on `#101418` | 10.98 | 4.5 |
| selected text on selected fill | `#c8ab92` on `#403025` | 5.81 | 4.5 |
| selected text on selected fill, hovered (the hover tone, step 1) | `#d8c4b3` on `#4e3829` | 6.49 | 4.5 |
| primary button: white on fill | `#ffffff` on `#7e5e46` | 5.87 | 4.5 |
| primary button hovered | `#ffffff` on `#6b503c` | 7.40 | 4.5 |
| primary button pressed | `#ffffff` on `#584231` | 9.38 | 4.5 |
| selected border on page | `#9a8573` on `#101418` | 5.26 | 3 |
| selected border on its fill | `#9a8573` on `#403025` | 3.58 | 3 |
| focus ring on page | `#9a8573` on `#101418` | 5.26 | 3 |
| focus ring on image grey | `#9a8573` on `#202122` | 4.59 | 3 |
| checkbox fill on page | `#7e5e46` on `#101418` | 3.15 | 3 |
| navbar band on page | `#9a8573` on `#101418` | 5.26 | 3 |
| cut line border on image grey | `#9a8573` on `#202122` | 4.59 | 3 |

**Distances.** ΔE is measured to the ✗ red `#8f0000` (dark `#ff968a`), the rating star `--wlx-star` `#a36a00` (dark
`#ffc107`), Spring and Codex:

| Variant | Light text | Dark text / fill / border | Lowest text ratio, light / dark | Lowest border, focus, fill ratio, light / dark | ΔE ✗, light / dark | ΔE star | ΔE Spring | ΔE Codex |
|---|---|---|---:|---:|---:|---:|---:|---:|
| Chestnut | `#704c32` | `#c8ab92` / `#7e5e46` / `#9a8573` | 5.37 / 5.05 | 5.91 / 3.15 | 0.12 / 0.10 | 0.14 / 0.15 | 0.15 / 0.15 | 0.24 / 0.16 |

- **Selected fills:** warm tints, so that a chosen item doesn't read as the grey hover.
  - In light mode: the colour mixed with a cream `#fff8ee`.
  - In dark mode: the light-mode colour mixed with the page.
- **The tightest pair** is the dark text against the dark ✗ text, a salmon, at ΔE 0.10. Chestnut's text is a light warm
  brown, not a red. The vote is still told by its ✓ and ✗ marks and its words.

### Autumn: the candidates not chosen

All rejected by the maintainer on 2026-12-10.

<details><summary>The reds, the candidates that were not red, and the other wood and stone variants</summary>

**The wood and stone variants:** Chestnut was chosen. The rest are rejected.

| Variant | Light text | Dark text / fill / border | Lowest text ratio, light / dark | Lowest border, focus, fill ratio, light / dark | ΔE ✗, light / dark | ΔE star | ΔE Spring | ΔE Codex |
|---|---|---|---:|---:|---:|---:|---:|---:|
| Stone | `#6b5d4f` | `#cbb89f` / `#726558` / `#9c8f7d` | 4.63 / 5.03 | 4.95 / 3.27 | 0.17 / 0.11 | 0.13 / 0.14 | 0.13 / 0.14 | 0.20 / 0.16 |
| Walnut | `#5e4b3c` | `#cbb3a2` / `#766659` / `#9c8b80` | 5.79 / 5.50 | 6.42 / 3.36 | 0.14 / 0.10 | 0.17 / 0.15 | 0.15 / 0.15 | 0.23 / 0.15 |
| Chestnut (chosen, D6) | `#704c32` | `#c8ab92` / `#7e5e46` / `#9a8573` | 5.37 / 5.05 | 5.91 / 3.15 | 0.12 / 0.10 | 0.14 / 0.15 | 0.15 / 0.15 | 0.24 / 0.16 |
| Oak (amber-brown) | `#705425` | `#d6b27a` / `#7e653b` / `#a48a62` | 5.05 / 5.17 | 5.48 / 3.36 | 0.14 / 0.10 | 0.12 / 0.11 | 0.12 / 0.12 | 0.25 / 0.20 |
| Olive-brown | `#615628` | `#cdc39a` / `#71673e` / `#9e977a` | 5.21 / 5.66 | 5.70 / 3.27 | 0.16 / 0.12 | 0.14 / 0.12 | 0.10 / 0.11 | 0.25 / 0.19 |

**The three reds:** rejected as reds.

| Red | Light | Dark | ΔE from ✗, light / dark |
|---|---|---|---|
| (a) crimson | `#b3164b` | `#f490c8` | 0.11 / 0.09 |
| (b) the site's own red, the ✗ colour itself | `#8f0000` | `#ff968a` | 0 / 0 |
| (c) magenta-crimson | `#a8166e` | `#ec8fd9` | 0.15 / 0.12 |

**The four candidates that were not red.** The maintainer liked Stone best, which led to the wood and stone variants.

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

</details>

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
  repeating selectors (done in step 1, #386):
  - `--bs-primary-rgb` and the link rgb values, set on the root once per mode;
  - the image grey's link override, through the new root companions `--wlx-link-on-image-rgb` and
    `--wlx-link-hover-on-image-rgb`;
  - the selected highlight pointed at, through `--wlx-current-hover-bg` and `--wlx-current-hover-fg`, which read the
    tokens.

  Then `codex-tokens.py --check` learns to check each set's `/* = token */` companions against that set's values.
- **Navbar band (D8):** a 3 px band along the top of the navbar in `--wlx-accent`, after the two sites' menus. It is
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
3. **Else, signed in with no contest (root without one):** Wikimedia Codex.

A signed-out page follows [Signed-out pages](#signed-out-pages-d10) below.

**One choice per user, for all contests** (D1): "As the contest" is the default. It already gives a juror of a WLM and a
WLE contest each contest's own colours. Someone who wants one set everywhere picks it once.

**Cookie (D10):** `style`, beside today's `theme` cookie (`ThemeCookies`).

- **Value:** the resolved set this browser last showed while signed in: `codex`, `spring` or `autumn`. It never holds
  "As the contest" or a contest id.
- **Attributes:** as `theme`'s: `Secure` when the session cookie is (`play.http.session.secure`), `SameSite=Lax`, path
  `/`, kept for a year and renewed when written. One difference: it is `HttpOnly`. No script writes it, since the login
  page has no Colours switch, and secure-coding §6 makes a new cookie `HttpOnly` unless script must read it.
- **Written:** on a signed-in page GET (`Secured.isPageRequest`), when the page's resolved set differs from the
  request's cookie value. So a page sets it only on a change: after a switch of contest, a change of the user's choice,
  or a contest's new type. A POST, a poll or a JSON call never writes it. Signing out keeps it: that is its purpose.
- **Read:** only by the signed-out pages. A signed-in page resolves from the user's row and the contest, which the
  request already carries, and never from the cookie.
- **No personal data:** one of three fixed words. No account, email, name or contest id is in it. It tells at most which
  of three looks the browser last showed (secure-coding §22).
- **Not an auth cookie:** it only picks the page's colours. It is parsed into `Style`'s three values, any other value
  gives Wikimedia Codex, and the raw value never reaches a page or an authorization check (secure-coding §6).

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
- **Login page:** only the Brightness switch, as today (D10).

### Signed-out pages (D10)

- **An invitation page** (`LoginController.invitation`) with a live invitation token: the look of the token's contest
  (`account_token.contest_id`), by the "As the contest" rule. A token without a contest gives the cookie rule below.
- **Every other signed-out page** (sign-in, password links, the invalid-link page, signed-out errors): the `style`
  cookie's set, else Wikimedia Codex.

**Security points:**

- **The invitation page's contest comes from the token only,** after `AccountTokenService.check` accepts it. It is never
  a request parameter, so no contest's look can be asked for by id. The route stays public and token-checked
  (secure-coding §9, "Exceptions"; §14).
- **It reveals no more than the page shows.** The page gains one of three looks, not the contest's name or anything
  else. Only the holder of a live link sees it.
- **The invalid-link page doesn't change.** An expired, used, revoked or unknown token gets the same page in the
  cookie's look, whatever the reason, so the look tells nothing about the token (N7, secure-coding §14).
- **The cookie** is not an auth cookie and holds no personal data (see Cookie above; secure-coding §6 and §22).

**The wordmark and the tab icon:** unchanged in every set. Both draw the ✓ and ✗ in the vote colours, which no set
changes. The tab icon is one static SVG with a `prefers-color-scheme` rule. A per-set icon would need per-set link
`href`s and image files, and would set the WLX mark apart from the votes it shows (D7).

**Tests:**

- `theme.spec.js`'s contrast assertions run for each colour set in both modes, and axe's `color-contrast` runs on the same
  pages.
- A view spec checks that the layout renders only the fixed values: an unknown cookie or column value gives Codex.
- Authorization specs for POST `/style`, as for `/theme`: signed out, CSRF missing, and the own row only.
- Cookie specs (D10): a signed-in page GET writes `style` with the resolved set only on a change, with `theme`'s
  attributes and `HttpOnly`; a POST or a poll doesn't write it; the login page shows the cookie's set, and Codex with
  none; an invitation page with a live token shows its contest's set; the invalid-link page looks the same for every
  reason.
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
- **`autumn-<kind>.png`:** the five Autumn variants; Chestnut was chosen (D6).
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
   - UI practices §3.2 and §3.1;
   - two colours that don't follow a set yet, found in step 1:
     - the add-from page's active pill (`.nav-pills` in `app/views/addFromContest.scala.html`) keeps Bootstrap's own
       blue, `--bs-nav-pills-link-active-bg: #0d6efd`: map it to `--wlx-current-bg` and `--wlx-current-fg`;
     - the round's cut line (`li.wlx-cut-divider` in `main.css`) has its text in `--bs-primary-text-emphasis`, Bootstrap's
       blue: point it at a Codex token such as `--color-progressive--active`, so that it follows a set without a new
       role.

   No user-facing control yet: a tester sets the cookie. Step 3 makes the cookie the signed-out pages' only (D10).
3. **The contest's default and the user's choice:**
   - the migration (`users.style`) and the resolution in `Secured` (contest type, series type);
   - POST `/style`, the `style` cookie of the resolved set written by signed-in page GETs, and the invitation page's
     look (D10);
   - the specs, including the negative authorization cases for `/style`;
   - the register line if the security review asks for one.
   As built, see [As built in step 3](#as-built-in-step-3).
4. **The Appearance menu and the profile:**
   - the navbar menu's two groups and the profile fieldset, with Colours stacked;
   - the messages of D2 to D4 in all four files;
   - the user guide's text and screenshots;
   - the changelog fragment.

The tab icon (`fix/tab-icon`) is independent of all of these. It needs no change (D7).

### As built in step 3

Refinements of the design above, none changing a decision:

- **The resolution:** `PageStyle` (in `controllers/Style.scala`) holds the user's choice and the contest the page runs
  in; `Secured.styled`, in the page builders (`withAuth`, `withAuthForm`, `withAuthOn`), puts it on the request as
  `Style.Page` and reads the contest's set (`services.ContestStyles.byId`: the contest and its series by primary key)
  before the action of any request not sent by script, so that no template runs the read. `Secured.switchingContest`
  moves it to the resource's contest. A user with a choice costs no read; without one, a signed-in page costs one
  statement more (the contest by primary key, and its series if it is in one), the same on every page, none per row:
  `RoundsRowSpec`'s budgets for the Rounds page name it. The JSON builders put nothing on the request.
- **The cookie is written by a filter,** `modules.StyleCookieFilter` (after `SessionLifetimeFilter` in
  `play.filters.enabled`): the builders mark a page GET's result with the set it showed (`Style.Shown`), and the filter
  writes the cookie if the request's differs. A filter, because the cookie's `Secure` follows the session's setting,
  which the builders can't inject. Never on a response a shared cache may keep, as the session cookie.
- **POST `/style`** takes `codex`, `spring`, `autumn`, or `contest` for "As the contest" (NULL); it writes no cookie,
  the page it goes back to does.
- **V126** adds `users.style VARCHAR(16)` with a check of the three values (`users_style_chk`).
  The column is metadata only; the check copies `users` (`ALGORITHM = COPY, LOCK = SHARED`, under a second: `users`
  is small). Pre-deploy checks: the roadmap's "Before any production deploy".
  Rollback: the script's last comment, and [deployment.md](../deployment.md).
- **A signed-in page without `Style.Page`** shows the cookie's set, the last one this browser showed signed in: the
  error handler's pages, and the builders' own refusals (`denied` and `onUnAuthenticated` get the request as it came,
  before `Secured.styled`). So does a request sent by script that renders a page anyway: the builders don't read its
  contest's set, and `PageStyle` never reads one lazily, inside a template (`Style.forPage` takes only a set already
  read).
- **An action's own switch** (`Secured.switchingContest`) moves the colours only where the switch happens: a page GET
  into another contest; an error result there switches nothing, and the set shown (so the cookie) goes back to the
  session contest's. A POST runs in the session's contest and keeps its colours.
- **Root always gets Wikimedia Codex** unless it chose a set: root has no contest (`users.is_root`, no membership), so
  "As the contest" has no contest's look to give it, whatever contest's pages it opens. This matches the resolution
  above (no contest: Codex). Step 4's Appearance menu must not claim a contest's look for root: its "As the contest
  (…)" item names no set for root, or says Wikimedia Codex.
- **The browser tests:** the fixture contest is WLM, so its signed-in pages are now Autumn, the page tour's included.
  The colour checks need every set on pages of shared accounts, which a user's choice can't give in parallel: the
  fixture's own filter, `gatling.setup.FixtureStyleFilter` (test code, never in the app), fixes the set from a cookie of
  its own (`wlx-fixture-style`) by putting a `Style.Page` on the request, which the builders keep. One test checks the
  real resolution with the engine's fresh juror (theme.spec.js, "the contest's set and the user's choice").

### As built in step 4

- **The navbar's Appearance menu** (`logged.scala.html`, `#theme-menu`): the toggle keeps the mode's icon and is named
  "Appearance: {mode}, {set shown}" (`theme.switch`); the menu has two groups, each a `role="group"` form named by its
  header and posting with the CSRF token and `returnTo` as before: Brightness (`#theme-switch`, POST `/theme`), a
  divider, then Colours (`#style-switch`, POST `/style`). The current choice of each is `.active` with
  `aria-current="true"`, as the mode's was; Bootstrap's arrow keys run through both groups. Without script the
  dropdown doesn't open, as today's brightness menu.
- **"As the contest (…)" names the contest's set for every user,** a user with a choice of their own too: the
  builders now read the contest's set before the action also when the user has a choice (`PageStyle.contestSet`),
  so a signed-in page costs that one read (the contest, and its series if it has one) for everyone, not only for
  users without a choice (step 3 had "a user with a choice costs no read"). The per-page budgets already counted it.
  Root and a user in no contest get "As the contest (Wikimedia Codex)" (step 3's constraint).
- **A page whose set the builders didn't read** (the error handler's pages, a request sent by script that renders a
  page) names no set: "As the contest" alone, one more message key, `style.contest.plain`, in all four files. The
  template still never reads.
- **The profile** (`editUser.scala.html`): an "Appearance" fieldset with a help link (topic `appearance`, to
  `settings.md#j-theme`; `help.more.appearance`), holding two fieldsets, Brightness (one row, as before) and Colours
  (`.btn-group-vertical`, one choice per line). The profile form's `style` field takes `contest`, `codex`, `spring` or
  `autumn`; the own profile's save stores it (`contest` clears it), another value or none changes nothing, and
  another user's save never touches it. No cookie: the next page writes it.
- **The guide:** `settings.md`'s section "Appearance: brightness and colours" (its id `j-theme` kept, `j-colours` for
  the Colours paragraph), with a new picture of the open menu (`juror-appearance-menu`) and the profile's
  (`juror-profile-theme`) made again; the guide's other pictures of the fixture's WLM contest now show Autumn.

## Open questions

None.

Decided and closed:

- Q2 (who decides a contest's default) and Q3 (per user or per contest): D1.
- Q5 (the wording): D2 to D4.
- Q1 (Autumn's colour): D6.
- Q6 (the wordmark and the tab icon): D7.
- Q7 (the navbar band): D8.
- Q8 (the default brightness): D9.
- Q4 (the signed-out pages): D10.

## Not in this plan

- Fonts, shapes or layouts per colour set: a set is only colours.
- Changing the vote, danger, star or track colours.
- A default set for other contest types (Wiki Loves Folklore, Science): they get Wikimedia Codex (D1).
- An admin's override of a contest's default (D1).
