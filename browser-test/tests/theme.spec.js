// The colour modes (UI §3.1): the login page's switch sets the cookie without a request; the
// navbar's switch is a CSRF POST that stores the mode; and `auto` follows the browser's scheme
// from the first frame, light and dark, with no frame in the other mode (the "Firefox theme
// flash" check of the roadmap's "Every release", now in all three engines).
import AxeBuilder from '@axe-core/playwright';
import { test, expect } from '../lib/fixtures.js';
import { allowFirefoxLeavingGallery, galleryPath, openCollapse, signIn } from '../lib/actions.js';

/** Before the page's scripts: from the first animation frame (whose callbacks run before it is
  * painted) until the page has loaded, each frame's mode attribute, the root's computed
  * color-scheme (the canvas's colour before any background) and the page's computed background:
  * the body's once it exists, else the root's. */
function framesProbe() {
  window.wlxFrames = [];
  (function frame() {
    requestAnimationFrame(() => {
      const root = document.documentElement;
      const painted = document.body || root;
      window.wlxFrames.push({
        theme: root.getAttribute('data-bs-theme'),
        colorScheme: getComputedStyle(root).colorScheme,
        background: getComputedStyle(painted).backgroundColor,
        body: !!document.body,
      });
      if (document.readyState !== 'complete' || window.wlxFrames.length < 2) frame();
    });
  }());
}

/** "light" or "dark" for an rgb(a) colour, null for a transparent one (the canvas shows). */
function shade(color) {
  const [r, g, b, a = 1] = color.match(/[\d.]+/g).map(Number);
  if (a === 0) return null;
  return (r + g + b) / 3 > 127 ? 'light' : 'dark';
}

test.describe('the colour mode', { tag: '@J-30' }, () => {
  test('the login page\'s switch sets the mode at once, without a request', async ({ page, context, baseURL }) => {
    await context.addCookies([{ name: 'theme', value: 'light', url: baseURL }]);
    await page.goto('/auth');
    await expect(page.locator('html')).toHaveAttribute('data-bs-theme', 'light');
    const group = page.getByRole('group', { name: /Brightness/ });
    const requests = [];
    page.on('request', (r) => requests.push(r.url()));
    await group.getByRole('button', { name: 'Dark' }).click();
    await expect(page.locator('html')).toHaveAttribute('data-bs-theme', 'dark');
    await expect(group.getByRole('button', { name: 'Dark' })).toHaveAttribute('aria-pressed', 'true');
    await expect(group.getByRole('button', { name: 'Light' })).toHaveAttribute('aria-pressed', 'false');
    expect(requests, 'no request').toEqual([]);
    const theme = (await context.cookies()).find((c) => c.name === 'theme');
    expect(theme?.value).toBe('dark');
    // and the next page is rendered dark
    await page.reload();
    await expect(page.locator('html')).toHaveAttribute('data-bs-theme', 'dark');
  });

  test('the navbar\'s switch posts the mode, which the next pages show', async ({ page, fixture, diagnostics, browserName }) => {
    allowFirefoxLeavingGallery(diagnostics, browserName); // U22: the switch's POST leaves a gallery
    const juror = fixture.freshJuror;
    await signIn(page, juror);
    const gallery = galleryPath(fixture.roundBinaryId, juror.id);
    await page.goto(gallery);
    const current = await page.locator('html').getAttribute('data-theme-pref');
    const [next, label] = current === 'dark' ? ['light', 'Light'] : ['dark', 'Dark'];

    await page.getByRole('button', { name: /^Appearance: / }).click();
    const posted = page.waitForRequest((r) => r.method() === 'POST' && new URL(r.url()).pathname === '/theme');
    await page.getByRole('group', { name: 'Brightness' }).getByRole('button', { name: label }).click();
    const form = new URLSearchParams((await posted).postData() ?? '');
    expect(form.get('theme')).toBe(next);
    expect(form.get('csrfToken'), 'the switch sends its CSRF token').toBeTruthy();

    // back on the same page, in the new mode, the switch saying so
    await expect(page).toHaveURL(new RegExp(`${gallery}$`));
    await expect(page.locator('html')).toHaveAttribute('data-bs-theme', next);
    await expect(page.getByRole('button', { name: new RegExp(`^Appearance: ${label}, `) })).toBeAttached();
    await page.goto('/auth');
    await expect(page.locator('html')).toHaveAttribute('data-bs-theme', next);

    // back to light for the next run
    await page.goto(gallery);
    if (next !== 'light') {
      await page.getByRole('button', { name: /^Appearance: / }).click();
      await page.getByRole('group', { name: 'Brightness' }).getByRole('button', { name: 'Light' }).click();
      await expect(page.locator('html')).toHaveAttribute('data-bs-theme', 'light');
    }
  });

  for (const scheme of ['light', 'dark']) {
    test(`auto shows the ${scheme} scheme from the first frame, never the other`, async ({ contextAs, baseURL, fixture }) => {
      for (const [role, path] of [
        [null, '/auth'],
        ['juror', galleryPath(fixture.roundBinaryId, fixture.accounts.juror.id)],
      ]) {
        const context = await contextAs(role, { colorScheme: scheme });
        await context.addCookies([{ name: 'theme', value: 'auto', url: baseURL }]);
        await context.addInitScript(framesProbe);
        const page = await context.newPage();
        await page.goto(path, { waitUntil: 'load' });
        await expect.poll(() => page.evaluate(() => window.wlxFrames.length), { message: `frames of ${path}` })
          .toBeGreaterThanOrEqual(2);
        const frames = await page.evaluate(() => window.wlxFrames);
        // every frame: the scheme's mode, the canvas in the scheme (a light canvas is also the
        // default, "normal"), and any background drawn in the scheme's shade
        const wrong = frames.filter((f) => f.theme !== scheme
          || !(f.colorScheme === scheme || (scheme === 'light' && f.colorScheme === 'normal'))
          || (shade(f.background) !== null && shade(f.background) !== scheme));
        expect(wrong, `${path}: frames not in the ${scheme} mode, of ${frames.length}`).toEqual([]);
        expect(frames.some((f) => f.body && shade(f.background) === scheme), `${path}: a frame with the page`).toBe(true);
        await expect(page.locator('html')).toHaveAttribute('data-theme-pref', 'auto');
      }
    });
  }
});

/** WCAG contrast of two rgb(a) strings, the foreground drawn over the (opaque) background. */
function contrast(fg, bg) {
  const parse = (c) => c.match(/[\d.]+/g).map(Number);
  const [br, bgG, bb] = parse(bg);
  const [r, g, b, a = 1] = parse(fg);
  const lum = (rgb) => {
    const [x, y, z] = rgb.map((v) => { const s = v / 255; return s <= 0.03928 ? s / 12.92 : ((s + 0.055) / 1.055) ** 2.4; });
    return 0.2126 * x + 0.7152 * y + 0.0722 * z;
  };
  const over = [r, g, b].map((v, i) => v * a + [br, bgG, bb][i] * (1 - a));
  const [hi, lo] = [lum(over), lum([br, bgG, bb])].sort((p, q) => q - p);
  return (hi + 0.05) / (lo + 0.05);
}

/** A colour drawn over another (rgb(a) strings): the opaque result, as rgb(). */
function over(fg, bg) {
  const [r, g, b, a = 1] = fg.match(/[\d.]+/g).map(Number);
  const [br, bgG, bb] = bg.match(/[\d.]+/g).map(Number);
  return `rgb(${r * a + br * (1 - a)}, ${g * a + bgG * (1 - a)}, ${b * a + bb * (1 - a)})`;
}

/** The computed value of a `property` set to `value` (e.g. a var()) on a probe in `parent`. */
async function resolved(page, property, value, parent = 'body') {
  return page.evaluate(([prop, val, sel]) => {
    const probe = document.createElement('span');
    probe.style.setProperty(prop, val);
    document.querySelector(sel).append(probe);
    const out = getComputedStyle(probe).getPropertyValue(prop);
    probe.remove();
    return out;
  }, [property, value, parent]);
}

// The navbar's Votes toggle on the selected or the rejected (?filter=): the real button, which is
// never .active, in its vote colour at rest, pointed at and with its menu open (the hover grey
// under it then, never the selected blue), at 4.5:1 on what is under it, in both modes (the
// colours come from theme.css)
test.describe('the Votes toggle\'s contrast', { tag: '@J-30' }, () => {
  test.use({ role: 'juror' }); // signed out, the gallery is the sign-in page, which has no tabs bar
  for (const mode of ['light', 'dark']) {
    test(`the Votes toggle keeps its vote colour at rest, pointed at and open, at 4.5:1, in ${mode} mode`, async ({ context, page, fixture, baseURL }) => {
      await context.addCookies([{ name: 'theme', value: mode, url: baseURL }]);
      for (const kind of ['selected', 'rejected']) {
        await page.goto(`${galleryPath(fixture.roundBinaryId, fixture.accounts.juror.id)}?filter=${kind}`);
        const toggle = page.locator(`#votes-menu.vote-${kind} > button.nav-link`);
        await expect(toggle).toBeVisible();
        await expect(toggle).not.toHaveClass(/\bactive\b/);
        const tint = await resolved(page, 'color', `var(--wlx-${kind})`, 'nav.navbar');
        const hoverBg = await resolved(page, 'background-color', 'var(--wlx-hover-bg)', 'nav.navbar');
        const read = () => toggle.evaluate((el) => {
          const s = getComputedStyle(el);
          return { color: s.color, bg: s.backgroundColor, bar: getComputedStyle(el.closest('nav.navbar')).backgroundColor };
        });
        // Bootstrap's nav links fade their colours (.15 s): each state read once it has settled
        const settled = async (bg) => {
          await expect.poll(async () => (await read()).bg).toBe(bg);
          return read();
        };
        await page.mouse.move(0, 0);
        const states = { rest: await settled('rgba(0, 0, 0, 0)') };
        await toggle.hover();
        states.pointed = await settled(hoverBg);
        await toggle.click();
        await expect(toggle).toHaveClass(/\bshow\b/);
        await page.mouse.move(0, 0);
        states.open = await settled(hoverBg);
        for (const [state, { color, bg, bar }] of Object.entries(states)) {
          expect(color, `${mode}: the ${kind} toggle's text ${state}`).toBe(tint);
          const ratio = contrast(color, over(bg, bar));
          expect(ratio, `${mode}: the ${kind} toggle's text ${color} ${state}`).toBeGreaterThanOrEqual(4.5);
        }
        await page.keyboard.press('Escape');
      }
    });
  }
});

// One "selected" highlight (Codex progressive-subtle fill, progressive text and border) and one
// hover colour (neutral grey), distinct from each other (the 2026-11-17 Codex restyle): the
// navbar's active item and the pager's range box are the selected one, a pointed-at navbar item
// and pager link the grey; selected text reads at 4.5:1 on its own fill, and the selected border
// is 3:1 against the page.
test.describe('the selected and hover colours', { tag: '@J-30' }, () => {
  test.use({ role: 'admin' });
  for (const mode of ['light', 'dark']) {
    test(`the selected highlight and the hover grey differ and read in ${mode} mode`, async ({ context, page, fixture, baseURL }) => {
      await context.addCookies([{ name: 'theme', value: mode, url: baseURL }]);
      // the users page: its bar's pages are links, this page's the active one (the rounds page's
      // bar has its menus, so the Pages menu)
      await page.goto(`/admin/users?contestId=${fixture.contestId}`);
      const style = (loc, props) => loc.evaluate((el, ps) => {
        const s = getComputedStyle(el);
        return Object.fromEntries(ps.map((p) => [p, s[p]]));
      }, props);
      const pageBg = await page.evaluate(() => getComputedStyle(document.body).backgroundColor);
      const navBg = await page.evaluate(() => getComputedStyle(document.querySelector('nav.navbar')).backgroundColor);
      const active = page.locator('nav.navbar .navbar-nav .nav-link.active').first();
      const selected = await style(active, ['backgroundColor', 'color']);
      const idle = page.locator('nav.navbar .navbar-nav > .nav-item > .nav-link:not(.active)').first();
      await idle.hover();
      // read once Bootstrap's fade (.15 s) has settled on the hover grey
      const hoverBg = await resolved(page, 'background-color', 'var(--wlx-hover-bg)', 'nav.navbar');
      await expect.poll(async () => (await style(idle, ['backgroundColor'])).backgroundColor).toBe(hoverBg);
      const hovered = await style(idle, ['backgroundColor', 'color', 'textDecorationLine']);
      expect(selected.backgroundColor, 'the active item has a fill').not.toBe('rgba(0, 0, 0, 0)');
      expect(hovered.backgroundColor, `${mode}: hover is not the selected fill`).not.toBe(selected.backgroundColor);
      expect(hovered.backgroundColor, 'the pointed-at item has a fill').not.toBe('rgba(0, 0, 0, 0)');
      expect(hovered.textDecorationLine, 'chrome is not underlined on hover').toBe('none');
      expect(contrast(selected.color, selected.backgroundColor), `${mode}: the active item's text on its fill`).toBeGreaterThanOrEqual(4.5);
      expect(contrast(hovered.color, hovered.backgroundColor), `${mode}: the pointed-at item's text on its fill`).toBeGreaterThanOrEqual(4.5);
      // the selected text differs from the hover's (blue, not neutral): selected is told by hue
      expect(selected.color).not.toBe(hovered.color);
      // the pager's range box: progressive border 3:1 against the page, its fill the selected one
      const range = page.locator('.page-link.pager-range').first();
      if (await range.count()) { // the users page has no pager: the gallery's is checked in the gallery test below
        const box = await style(range, ['backgroundColor', 'color', 'borderTopColor']);
        expect(box.backgroundColor, 'the range box is the selected fill').toBe(selected.backgroundColor);
        expect(contrast(box.borderTopColor, pageBg), `${mode}: the range box's border on the page`).toBeGreaterThanOrEqual(3);
        expect(contrast(box.color, box.backgroundColor), `${mode}: its text on its fill`).toBeGreaterThanOrEqual(4.5);
      }
      expect(contrast(selected.color, navBg), `${mode}: the active item's text on the bar`).toBeGreaterThanOrEqual(3);
      // the bar on the page's background (white, #101418), apart from the page by its border;
      // both fills differ from it
      const base = await resolved(page, 'background-color', 'var(--background-color-base)');
      expect(navBg, `${mode}: the bar on the page's background`).toBe(base);
      const border = await page.evaluate(() => {
        const s = getComputedStyle(document.querySelector('nav.navbar'));
        return { width: parseFloat(s.borderBottomWidth), color: s.borderBottomColor };
      });
      expect(border.width, 'the bar\'s bottom border').toBeGreaterThanOrEqual(1);
      expect(border.color, `${mode}: its border is not the bar's colour`).not.toBe(navBg);
      expect(selected.backgroundColor, `${mode}: the selected fill shows on the bar`).not.toBe(navBg);
      expect(hovered.backgroundColor, `${mode}: the hover grey shows on the bar`).not.toBe(navBg);
      // a menu open: its toggle the hover grey in the neutral text, not the selected blue; the
      // menu on the page's background, a pointed-at item the hover grey
      const toggle = page.locator('nav.navbar .navbar-nav .nav-link.dropdown-toggle:not(.active):visible').first();
      await toggle.click();
      await expect(toggle).toHaveClass(/\bshow\b/);
      await page.mouse.move(0, 0);
      await expect.poll(async () => (await style(toggle, ['backgroundColor'])).backgroundColor,
        `${mode}: an open menu's toggle is the hover grey`).toBe(hovered.backgroundColor);
      const open = await style(toggle, ['backgroundColor', 'color']);
      expect(open.color, `${mode}: an open menu's toggle is not the selected blue`).not.toBe(selected.color);
      const menu = toggle.locator('xpath=following-sibling::*[contains(@class,"dropdown-menu")]');
      expect((await style(menu, ['backgroundColor'])).backgroundColor, `${mode}: the menu on the page's background`).toBe(base);
      const item = menu.locator('.dropdown-item:not(.active):not(.disabled)').first();
      if (await item.count()) {
        await item.hover();
        await expect.poll(async () => (await style(item, ['backgroundColor'])).backgroundColor, `${mode}: a pointed-at menu item`)
          .toBe(hovered.backgroundColor);
      }
      await page.keyboard.press('Escape');
    });
  }
});

// Links: the link colour, no underline, underlined on hover and keyboard focus (everywhere but
// interface chrome); text at 4.5:1 on the page in both modes, controls' borders 3:1.
test.describe('the links and controls', { tag: '@J-30' }, () => {
  test.use({ role: 'juror' });
  for (const mode of ['light', 'dark']) {
    test(`a text link is not underlined until hovered, and controls keep their contrast in ${mode} mode`, async ({ context, page, fixture, baseURL }) => {
      await context.addCookies([{ name: 'theme', value: mode, url: baseURL }]);
      await page.goto(galleryPath(fixture.roundBinaryId, fixture.accounts.juror.id));
      await page.evaluate(() => {
        const a = document.createElement('a'); a.id = 'probe-link'; a.href = '#'; a.textContent = 'probe link';
        const p = document.createElement('div'); p.append(a); document.body.append(p);
        const sentence = document.createElement('p'); sentence.innerHTML = 'See <a id="probe-inline" href="#">the rules</a> first'; document.body.append(sentence);
        // a count of 0 (snippets/textLink): an anchor without href, plain text
        const plain = document.createElement('p'); plain.innerHTML = '<a id="probe-plain" class="text-body-secondary" aria-disabled="true" tabindex="-1">Comments: none</a>'; document.body.append(plain);
        const f = document.createElement('input'); f.id = 'probe-field'; f.className = 'form-control'; f.placeholder = 'placeholder';
        document.body.append(f);
        const controls = document.createElement('div'); controls.id = 'probe-controls';
        controls.innerHTML = '<button class="btn btn-primary">Save</button><button class="btn btn-outline-secondary">Back</button>'
          + '<select class="form-select"><option>One</option></select>'
          + '<button class="btn btn-outline-secondary btn-lg">Large</button><input class="form-control form-control-lg">'
          + '<button class="btn btn-outline-secondary btn-sm">Small</button><input class="form-control form-control-sm">';
        document.body.append(controls);
      });
      const probe = page.locator('#probe-link');
      const rest = await probe.evaluate((el) => ({ deco: getComputedStyle(el).textDecorationLine, color: getComputedStyle(el).color }));
      expect(rest.deco, 'a link standing alone: no underline at rest').toBe('none');
      expect(await page.locator('#probe-inline').evaluate((el) => getComputedStyle(el).textDecorationLine), 'a link in a sentence: underlined (WCAG 1.4.1)').toBe('underline');
      const plain = page.locator('#probe-plain');
      expect(await plain.evaluate((el) => getComputedStyle(el).textDecorationLine), 'an anchor without href in a sentence: plain text').toBe('none');
      await plain.hover();
      expect(await plain.evaluate((el) => getComputedStyle(el).textDecorationLine), 'an anchor without href, pointed at: plain text').toBe('none');
      await probe.hover();
      expect(await probe.evaluate((el) => getComputedStyle(el).textDecorationLine)).toBe('underline');
      const pageBg = await page.evaluate(() => getComputedStyle(document.body).backgroundColor);
      expect(contrast(rest.color, pageBg), `${mode}: link on the page`).toBeGreaterThanOrEqual(4.5);
      const field = await page.locator('#probe-field').evaluate((el) => {
        const s = getComputedStyle(el); const ph = getComputedStyle(el, '::placeholder');
        return { border: s.borderTopColor, bg: s.backgroundColor, placeholder: ph.color, height: el.getBoundingClientRect().height, radius: s.borderTopLeftRadius };
      });
      expect(contrast(field.border, pageBg), `${mode}: control border on the page`).toBeGreaterThanOrEqual(3);
      expect(contrast(field.placeholder, field.bg), `${mode}: placeholder on the field`).toBeGreaterThanOrEqual(4.5);
      expect(field.height, 'a 32 px control').toBe(32);
      // Codex's sizes exactly: 32 px, large 44, small 28 (Bootstrap's would be 38, 48, 31)
      const heights = await page.locator('#probe-controls > *').evaluateAll((els) => els.map((el) => [el.className, el.getBoundingClientRect().height]));
      for (const [cls, height] of heights) {
        const want = /-lg\b/.test(cls) ? 44 : /-sm\b/.test(cls) ? 28 : 32;
        expect(height, `${cls}: ${want} px`).toBe(want);
      }
      expect(field.radius, 'Codex 2 px corners').toBe('2px');
    });
  }
});

test.describe('the pager range box', { tag: '@J-30' }, () => {
  test.use({ role: 'juror' });
  for (const mode of ['light', 'dark']) {
    test(`is the selected highlight, its border 3:1 on the page, in ${mode} mode`, async ({ context, page, fixture, baseURL }) => {
      await context.addCookies([{ name: 'theme', value: mode, url: baseURL }]);
      await page.goto(galleryPath(fixture.roundBinaryId, fixture.accounts.juror.id));
      const pageBg = await page.evaluate(() => getComputedStyle(document.body).backgroundColor);
      const range = page.locator('.page-link.pager-range').first();
      const read = () => range.evaluate((el) => {
        const s = getComputedStyle(el);
        return { bg: s.backgroundColor, color: s.color, border: s.borderTopColor };
      });
      const box = await read();
      const other = await page.locator('.pagination .page-item:not(.disabled) > a.page-link').first().evaluate((el) => getComputedStyle(el).backgroundColor);
      expect(box.bg, 'the range box differs from a plain page link').not.toBe(other);
      expect(contrast(box.border, pageBg), `${mode}: border on the page`).toBeGreaterThanOrEqual(3);
      expect(contrast(box.color, box.bg), `${mode}: text on its fill`).toBeGreaterThanOrEqual(4.5);
      // pointed at: the selected highlight's hover tones, its text at 4.5:1 (Codex's progressive
      // text on that fill was 4.16:1 in light); read once Bootstrap's fade (.15 s) has settled
      const hoverBg = await resolved(page, 'background-color', 'var(--wlx-current-hover-bg)');
      const hoverFg = await resolved(page, 'color', 'var(--wlx-current-hover-fg)');
      await range.hover();
      await expect.poll(async () => (await read()).bg, `${mode}: the range box pointed at`).toBe(hoverBg);
      await expect.poll(async () => (await read()).color, `${mode}: its text pointed at`).toBe(hoverFg);
      const hovered = await read();
      expect(contrast(hovered.color, hovered.bg), `${mode}: text on its fill, pointed at`).toBeGreaterThanOrEqual(4.5);
    });
  }
});

// A navbar menu's chosen item (the Votes menu's current filter) pointed at: the selected
// highlight's hover tones, its text at 4.5:1 (Codex's progressive text on that fill was 4.16:1 in
// light)
test.describe('a chosen menu item pointed at', { tag: '@J-30' }, () => {
  test.use({ role: 'juror' });
  for (const mode of ['light', 'dark']) {
    test(`has the selected hover fill and text, at 4.5:1, in ${mode} mode`, async ({ context, page, fixture, baseURL }) => {
      await context.addCookies([{ name: 'theme', value: mode, url: baseURL }]);
      await page.goto(galleryPath(fixture.roundBinaryId, fixture.accounts.juror.id));
      const menu = page.locator('#votes-menu');
      await menu.getByRole('button').click();
      const item = menu.locator('.dropdown-menu a[aria-current="page"]');
      await expect(item).toHaveCount(1);
      await expect(item).toBeVisible();
      await expect(item).toHaveClass(/\bactive\b/);
      const hoverBg = await resolved(page, 'background-color', 'var(--wlx-current-hover-bg)');
      const hoverFg = await resolved(page, 'color', 'var(--wlx-current-hover-fg)');
      await item.hover();
      const read = () => item.evaluate((el) => ({ bg: getComputedStyle(el).backgroundColor, color: getComputedStyle(el).color }));
      await expect.poll(async () => (await read()).bg, `${mode}: the chosen item pointed at`).toBe(hoverBg);
      await expect.poll(async () => (await read()).color, `${mode}: its text pointed at`).toBe(hoverFg);
      const hovered = await read();
      expect(contrast(hovered.color, hovered.bg), `${mode}: its text on its fill, pointed at`).toBeGreaterThanOrEqual(4.5);
      await page.keyboard.press('Escape');
    });
  }
});

// Tom Select (the round form's multiple selects): its Bootstrap 5 theme loads after main.css, so
// codex-theme.css's rules carry :root to win: 32 px, 2 px corners, the list on the page's
// background, the pointed-at option the hover grey (visible on the list), a chosen one the
// selected highlight; text at 4.5:1 on each
test.describe('Tom Select', { tag: '@J-30' }, () => {
  test.use({ role: 'admin' });
  for (const mode of ['light', 'dark']) {
    test(`a multiple select is a Codex control and menu in ${mode} mode`, async ({ context, page, fixture, baseURL }) => {
      await context.addCookies([{ name: 'theme', value: mode, url: baseURL }]);
      // the new round form's Filters section, opened: its rounds to leave out
      await page.goto(`/admin/rounds/new?contestId=${fixture.contestId}`);
      await openCollapse(page.locator('a[href="#collapseImageFiltering"]'));
      const wrapper = page.locator('#collapseImageFiltering .ts-wrapper.wlx-multi:not(.disabled)').first();
      await expect(wrapper).toBeVisible();
      const box = await wrapper.evaluate((el) => {
        const s = getComputedStyle(el);
        return { height: el.getBoundingClientRect().height, radius: s.borderTopLeftRadius };
      });
      expect(box.height, 'a 32 px control').toBe(32);
      expect(box.radius, 'Codex 2 px corners').toBe('2px');
      const base = await resolved(page, 'background-color', 'var(--background-color-base)');
      const hoverBg = await resolved(page, 'background-color', 'var(--wlx-hover-bg)');
      const currentBg = await resolved(page, 'background-color', 'var(--wlx-current-bg)');
      await wrapper.locator('.ts-control').click();
      const dropdown = wrapper.locator('.ts-dropdown');
      await expect(dropdown).toBeVisible();
      const list = await dropdown.evaluate((el) => {
        const s = getComputedStyle(el);
        return { bg: s.backgroundColor, radius: s.borderTopLeftRadius };
      });
      expect(list.bg, `${mode}: the list on the page's background`).toBe(base);
      expect(list.radius, 'the list\'s 2 px corners').toBe('2px');
      const options = dropdown.locator('.option[data-selectable]');
      await expect(options.nth(1), 'two options or more').toBeVisible();
      // choose the first, point at the second
      await options.nth(0).click();
      await expect(options.nth(0)).toHaveClass(/\bselected\b/);
      await options.nth(1).hover();
      await expect(options.nth(1)).toHaveClass(/\bactive\b/);
      const look = (loc) => loc.evaluate((el) => ({ bg: getComputedStyle(el).backgroundColor, color: getComputedStyle(el).color }));
      const [chosen, pointed] = [await look(options.nth(0)), await look(options.nth(1))];
      expect(pointed.bg, `${mode}: the pointed-at option is the hover grey`).toBe(hoverBg);
      expect(pointed.bg, `${mode}: ... which shows on the list`).not.toBe(list.bg);
      expect(chosen.bg, `${mode}: the chosen option is the selected highlight`).toBe(currentBg);
      expect(contrast(pointed.color, pointed.bg), `${mode}: the pointed-at option's text`).toBeGreaterThanOrEqual(4.5);
      expect(contrast(chosen.color, chosen.bg), `${mode}: the chosen option's text`).toBeGreaterThanOrEqual(4.5);
      // the chosen option pointed at: the selected highlight's hover tones, its text at 4.5:1
      // (Codex's progressive text there was 4.16:1 in light)
      const currentHoverBg = await resolved(page, 'background-color', 'var(--wlx-current-hover-bg)');
      const currentHoverFg = await resolved(page, 'color', 'var(--wlx-current-hover-fg)');
      await options.nth(0).hover();
      await expect(options.nth(0)).toHaveClass(/\bactive\b/);
      const both = await look(options.nth(0));
      expect(both.bg, `${mode}: the chosen option pointed at is the selected hover fill`).toBe(currentHoverBg);
      expect(both.color, `${mode}: ... in the selected hover text`).toBe(currentHoverFg);
      expect(contrast(both.color, both.bg), `${mode}: the chosen option's text, pointed at`).toBeGreaterThanOrEqual(4.5);
      await page.keyboard.press('Escape');
    });
  }
});

// The colour sets (docs/plans/2026-12-10-contest-themes.md): the fixture's own cookie
// (FIXTURE_STYLE, gatling.setup.FixtureStyleFilter) fixes the set on any page, whatever the user's
// choice and the contest's default (the fixture contest is WLM: Autumn), so that each set is checked
// here while other tests share the accounts; the page's root names it (data-wlx-style), nothing for
// Wikimedia Codex. Each set's roles take the plan's values (Palettes) in each mode, the vote,
// danger and grey colours stay, and every pair of the plan's contrast tables holds on the real
// page: text 4.5:1, borders, the focus ring, the checkbox's fill and the navbar's band 3:1.
const FIXTURE_STYLE = 'wlx-fixture-style';
const PALETTES = {
  codex: {
    light: { link: '#3366cc', linkHover: '#3056a9', linkActive: '#233566', fill: '#3366cc', fillHover: '#3056a9', fillActive: '#233566',
      subtle: '#e8eeff', subtleHover: '#d9e2ff', subtleActive: '#b6d4fb', border: '#3366cc', imageLink: '#3056a9', imageLinkHover: '#233566' },
    dark: { link: '#88a3e8', linkHover: '#a6bbf5', linkActive: '#b6d4fb', fill: '#3366cc', fillHover: '#3056a9', fillActive: '#233566',
      subtle: '#1b223d', subtleHover: '#233566', subtleActive: '#3056a9', border: '#6485d1', imageLink: '#88a3e8', imageLinkHover: '#a6bbf5' },
  },
  spring: {
    light: { link: '#3c7000', linkHover: '#2f5900', linkActive: '#224000', fill: '#3c7000', fillHover: '#2f5900', fillActive: '#224000',
      subtle: '#edf6e0', subtleHover: '#dfefc9', subtleActive: '#c7e3a3', border: '#3c7000', imageLink: '#2f5900', imageLinkHover: '#224000' },
    dark: { link: '#b3d65a', linkHover: '#c9e38a', linkActive: '#dcedb3', fill: '#3c7000', fillHover: '#2f5900', fillActive: '#224000',
      subtle: '#1e2b0c', subtleHover: '#2b3f12', subtleActive: '#3a5519', border: '#8fb83c', imageLink: '#b3d65a', imageLinkHover: '#c9e38a' },
  },
  autumn: {
    light: { link: '#704c32', linkHover: '#5c3e29', linkActive: '#452f1f', fill: '#704c32', fillHover: '#5c3e29', fillActive: '#452f1f',
      subtle: '#ece2d6', subtleHover: '#e4d7ca', subtleActive: '#d1c1b2', border: '#704c32', imageLink: '#5c3e29', imageLinkHover: '#452f1f' },
    dark: { link: '#c8ab92', linkHover: '#d8c4b3', linkActive: '#e3d5c8', fill: '#7e5e46', fillHover: '#6b503c', fillActive: '#584231',
      subtle: '#403025', subtleHover: '#4e3829', subtleActive: '#5d412d', border: '#9a8573', imageLink: '#c8ab92', imageLinkHover: '#d8c4b3' },
  },
};
// the colours no set changes: the page, the greys, the votes, danger and the rating star
const FIXED = {
  light: { page: '#ffffff', image: '#e3e3e3', hover: '#eaecf0', voteSelected: '#025935', voteRejected: '#8f0000', danger: '#8f0000', star: '#a36a00' },
  dark: { page: '#101418', image: '#202122', hover: '#27292d', voteSelected: '#44cc8e', voteRejected: '#ff968a', danger: '#f46e5d', star: '#ffc107' },
};

/** #rrggbb as getComputedStyle writes it. */
function rgbOf(hex) {
  const [r, g, b] = [1, 3, 5].map((i) => parseInt(hex.slice(i, i + 2), 16));
  return `rgb(${r}, ${g}, ${b})`;
}

test.describe('the colour sets', { tag: '@J-30' }, () => {
  test.use({ role: 'juror' });
  for (const [style, modes] of Object.entries(PALETTES)) {
    for (const mode of ['light', 'dark']) {
      test(`${style} in ${mode} mode: its roles' colours, each pair at its contrast`, async ({ context, page, fixture, baseURL }) => {
        const want = modes[mode];
        await context.addCookies([{ name: 'theme', value: mode, url: baseURL }, { name: FIXTURE_STYLE, value: style, url: baseURL }]);
        // the gallery: the page's colour under the navbar, the image grey under the tiles, the pager's range box
        await page.goto(galleryPath(fixture.roundBinaryId, fixture.accounts.juror.id));
        const root = page.locator('html');
        await expect(root).toHaveAttribute('data-bs-theme', mode);
        if (style === 'codex') await expect(root).not.toHaveAttribute('data-wlx-style', /.*/);
        else await expect(root).toHaveAttribute('data-wlx-style', style);

        const token = (name) => resolved(page, 'color', `var(${name})`);
        const tokens = {
          link: '--color-progressive', linkHover: '--color-progressive--hover', linkActive: '--color-progressive--active',
          fill: '--background-color-progressive', fillHover: '--background-color-progressive--hover',
          fillActive: '--background-color-progressive--active', subtle: '--background-color-progressive-subtle',
          subtleHover: '--background-color-progressive-subtle--hover', subtleActive: '--background-color-progressive-subtle--active',
          border: '--border-color-progressive',
        };
        const got = {};
        for (const [role, name] of Object.entries(tokens)) got[role] = await token(name);
        got.focus = await token('--border-color-progressive--focus');
        // the rgb() companions as Bootstrap reads them: the primary, the page's link, the image grey's (body.gallery)
        got.primaryRgb = await resolved(page, 'color', 'rgb(var(--bs-primary-rgb))', 'html');
        got.pageLink = await resolved(page, 'color', 'rgb(var(--bs-link-color-rgb))', 'html');
        got.pageLinkHover = await resolved(page, 'color', 'rgb(var(--bs-link-hover-color-rgb))', 'html');
        got.imageLinkHover = await resolved(page, 'color', 'rgb(var(--bs-link-hover-color-rgb))', 'body');
        got.imageLink = await page.evaluate(() => {
          const a = document.createElement('a'); a.href = '#'; a.textContent = 'probe';
          document.body.append(a);
          const color = getComputedStyle(a).color;
          a.remove();
          return color;
        });
        for (const role of Object.keys(tokens)) expect(got[role], `${style}, ${mode}: ${role}`).toBe(rgbOf(want[role]));
        expect(got.focus, `${style}, ${mode}: the focus ring is the border`).toBe(rgbOf(want.border));
        expect(got.primaryRgb, `${style}, ${mode}: --bs-primary-rgb`).toBe(rgbOf(want.fill));
        expect(got.pageLink, `${style}, ${mode}: --bs-link-color-rgb`).toBe(rgbOf(want.link));
        expect(got.pageLinkHover, `${style}, ${mode}: --bs-link-hover-color-rgb`).toBe(rgbOf(want.linkHover));
        expect(got.imageLink, `${style}, ${mode}: a link on the image grey`).toBe(rgbOf(want.imageLink));
        expect(got.imageLinkHover, `${style}, ${mode}: its hover`).toBe(rgbOf(want.imageLinkHover));

        // the surfaces and the vote and danger colours are the same in every set
        const fixed = FIXED[mode];
        // the page's own colour (the gallery's sticky navbar takes the body's image grey)
        const pageBg = await resolved(page, 'background-color', 'var(--background-color-base)');
        const navBg = await page.evaluate(() => getComputedStyle(document.querySelector('body > nav.navbar')).backgroundColor);
        const imageBg = await page.evaluate(() => getComputedStyle(document.body).backgroundColor);
        const hoverBg = await resolved(page, 'background-color', 'var(--wlx-hover-bg)');
        expect(pageBg, 'the page').toBe(rgbOf(fixed.page));
        expect(imageBg, 'the image grey').toBe(rgbOf(fixed.image));
        expect(hoverBg, 'the hover grey').toBe(rgbOf(fixed.hover));
        expect(await token('--wlx-selected'), 'the ✓ vote colour').toBe(rgbOf(fixed.voteSelected));
        expect(await token('--wlx-rejected'), 'the ✗ vote colour').toBe(rgbOf(fixed.voteRejected));
        expect(await token('--bs-danger'), 'danger').toBe(rgbOf(fixed.danger));
        expect(await token('--wlx-star'), 'the rating star').toBe(rgbOf(fixed.star));

        // the real controls: the pager's range box (the selected highlight), pointed at too; a
        // primary button, a checked box, the add-from page's pills and the cut line (probes)
        const range = page.locator('.page-link.pager-range').first();
        const readRange = () => range.evaluate((el) => {
          const s = getComputedStyle(el);
          return { bg: s.backgroundColor, color: s.color, border: s.borderTopColor };
        });
        const box = await readRange();
        expect(box, `${style}, ${mode}: the range box`).toEqual({ bg: rgbOf(want.subtle), color: rgbOf(want.link), border: rgbOf(want.border) });
        await range.hover();
        await expect.poll(async () => (await readRange()).bg, 'the range box pointed at').toBe(rgbOf(want.subtleHover));
        await expect.poll(async () => (await readRange()).color, 'its text pointed at').toBe(rgbOf(want.linkHover));
        await page.mouse.move(0, 0);
        const probes = await page.evaluate(() => {
          const holder = document.createElement('div');
          holder.innerHTML = '<button class="btn btn-primary">Save</button>'
            + '<input class="form-check-input" type="checkbox" checked>'
            + '<ul class="nav nav-pills"><li class="nav-item"><a class="nav-link active" href="#">All</a></li></ul>'
            + '<div class="wlx-tiles"><div class="wlx-cut-divider">cut</div></div>';
          document.querySelector('nav.navbar').after(holder);
          const s = (sel) => getComputedStyle(holder.querySelector(sel));
          const out = {
            button: { bg: s('.btn-primary').backgroundColor, color: s('.btn-primary').color },
            checkbox: s('.form-check-input').backgroundColor,
            pill: { bg: s('.nav-pills .nav-link').backgroundColor, color: s('.nav-pills .nav-link').color },
            cut: { color: s('.wlx-cut-divider').color, border: s('.wlx-cut-divider').borderTopColor },
          };
          holder.remove();
          return out;
        });
        expect(probes.button, 'a primary button: white on the fill').toEqual({ bg: rgbOf(want.fill), color: 'rgb(255, 255, 255)' });
        expect(probes.checkbox, 'a checked box').toBe(rgbOf(want.fill));
        expect(probes.pill, 'the active pill: the selected highlight').toEqual({ bg: rgbOf(want.subtle), color: rgbOf(want.link) });
        expect(probes.cut, 'the cut line').toEqual({ color: rgbOf(want.linkActive), border: rgbOf(want.border) });

        // the navbar's band: 3 px in every set, the border colour in Spring and Autumn, none in Codex
        const band = await page.evaluate(() => {
          const s = getComputedStyle(document.querySelector('body > nav.navbar'));
          return { width: s.borderTopWidth, style: s.borderTopStyle, color: s.borderTopColor };
        });
        expect(band.width, 'the band is 3 px in every set').toBe('3px');
        expect(band.style).toBe('solid');
        if (style === 'codex') expect(band.color, 'no band in Codex').toBe('rgba(0, 0, 0, 0)');
        else expect(band.color, 'the band in the set\'s colour').toBe(rgbOf(want.border));

        // the plan's pairs (Palettes: "Spring's contrast", "Autumn's contrast"), on the real colours
        const white = 'rgb(255, 255, 255)';
        const pairs = [
          ['link / selected text on page', got.link, pageBg, 4.5],
          ['link on hover grey', got.link, hoverBg, 4.5],
          ['link on image grey', got.imageLink, imageBg, 4.5],
          ['link hover on image grey', got.imageLinkHover, imageBg, 4.5],
          ['link hover on page', got.linkHover, pageBg, 4.5],
          ['selected text on selected fill', box.color, box.bg, 4.5],
          ['selected text on selected fill, hovered', rgbOf(want.linkHover), rgbOf(want.subtleHover), 4.5],
          ['primary button: white on fill', white, got.fill, 4.5],
          ['primary button hovered', white, got.fillHover, 4.5],
          ['primary button pressed', white, got.fillActive, 4.5],
          ['selected border on page', box.border, pageBg, 3],
          ['selected border on its fill', box.border, box.bg, 3],
          ['focus ring on page', got.focus, pageBg, 3],
          ['focus ring on image grey', got.focus, imageBg, 3],
          ['checkbox fill on page', probes.checkbox, pageBg, 3],
          ['cut line on image grey', probes.cut.color, imageBg, 4.5],
          ['cut line border on image grey', probes.cut.border, imageBg, 3],
        ];
        if (style !== 'codex') {
          pairs.push(['navbar band on page', band.color, pageBg, 3]);
          pairs.push(['navbar band on the bar (here the gallery\'s image grey)', band.color, navBg, 3]);
        }
        const low = pairs.map(([name, fg, bg, needs]) => ({ name, fg, bg, ratio: Math.round(contrast(fg, bg) * 100) / 100, needs }))
          .filter((p) => p.ratio < p.needs);
        expect(low, `${style}, ${mode}: pairs below their minimum`).toEqual([]);
      });
    }
  }
});

// Which set a page shows (the plan's steps 3 and 4), the real way, without the fixture's cookie: a signed-in
// page the contest's (the fixture contest is WLM: Autumn) unless the user chose one in the Appearance menu's
// Colours (POST /style with the CSRF token, stored in the account); each such page writes the HttpOnly style cookie
// of what it showed, and the signed-out pages show that. The engine's fresh juror, whose choice no other test sets;
// As the contest again at the end.
test.describe('the contest\'s set and the user\'s choice', { tag: '@J-30' }, () => {
  test('a WLM contest is Autumn, a chosen set wins, and the login page shows the last one', async ({ page, context, fixture, diagnostics, browserName }) => {
    allowFirefoxLeavingGallery(diagnostics, browserName); // U22: the menu's POST leaves a gallery
    const juror = fixture.freshJuror;
    const gallery = galleryPath(fixture.roundBinaryId, juror.id);
    const root = page.locator('html');
    const styleCookie = async () => (await context.cookies()).find((c) => c.name === 'style');
    // without the menu: should an earlier run have stopped half-way, and to reset at the end
    const post = async (style) => {
      const csrfToken = await page.locator('input[name="csrfToken"]').first().inputValue();
      const response = await page.request.post('/style', { form: { style, csrfToken, returnTo: gallery } });
      expect(response.ok(), `POST /style ${style}`).toBe(true);
    };
    const colours = () => page.getByRole('group', { name: 'Colours' });
    await signIn(page, juror);
    try {
      await page.goto(gallery);
      await post('contest');
      await page.goto(gallery);
      await expect(root).toHaveAttribute('data-wlx-style', 'autumn');
      const cookie = await styleCookie();
      expect(cookie?.value).toBe('autumn');
      expect(cookie?.httpOnly, 'no script reads it').toBe(true);
      expect(cookie?.sameSite).toBe('Lax');

      // the menu: As the contest names the contest's set and is the current choice
      await page.getByRole('button', { name: /^Appearance: .*, Autumn$/ }).click();
      await expect(colours().getByRole('button')).toHaveText(['As the contest (Autumn)', 'Wikimedia Codex', 'Spring', 'Autumn']);
      await expect(colours().getByRole('button', { name: 'As the contest (Autumn)' })).toHaveAttribute('aria-current', 'true');
      await expect(colours().locator('[aria-current]')).toHaveCount(1);

      // choosing Spring posts it with the token and comes back to the same page, in Spring
      const posted = page.waitForRequest((r) => r.method() === 'POST' && new URL(r.url()).pathname === '/style');
      await colours().getByRole('button', { name: 'Spring', exact: true }).click();
      const form = new URLSearchParams((await posted).postData() ?? '');
      expect(form.get('style')).toBe('spring');
      expect(form.get('csrfToken'), 'the menu sends its CSRF token').toBeTruthy();
      await expect(page).toHaveURL(new RegExp(`${gallery}$`));
      await expect(root).toHaveAttribute('data-wlx-style', 'spring');
      expect((await styleCookie())?.value).toBe('spring');
      await page.getByRole('button', { name: /^Appearance: .*, Spring$/ }).click();
      await expect(colours().getByRole('button', { name: 'Spring', exact: true })).toHaveAttribute('aria-current', 'true');
      await expect(colours().getByRole('button', { name: 'As the contest (Autumn)' })).not.toHaveAttribute('aria-current', /.*/);
      await page.keyboard.press('Escape');

      // signed out: the look this browser last showed signed in
      await context.clearCookies({ name: 'PLAY_SESSION' });
      await page.goto('/auth');
      await expect(root).toHaveAttribute('data-wlx-style', 'spring');
      // and a first visit is Wikimedia Codex
      await context.clearCookies({ name: 'style' });
      await page.goto('/auth');
      await expect(root).not.toHaveAttribute('data-wlx-style', /.*/);
    } finally {
      await signIn(page, juror);
      await page.goto(gallery);
      await post('contest');
    }
    await page.goto(gallery);
    await expect(root).toHaveAttribute('data-wlx-style', 'autumn');
  });

  test('the menu works by keyboard: arrow keys reach Colours, Enter chooses', async ({ page, fixture, diagnostics, browserName }) => {
    allowFirefoxLeavingGallery(diagnostics, browserName); // U22: the menu's POST leaves a gallery
    const juror = fixture.freshJuror;
    const gallery = galleryPath(fixture.roundBinaryId, juror.id);
    const root = page.locator('html');
    await signIn(page, juror);
    try {
      await page.goto(gallery);
      const toggle = page.locator('#theme-menu');
      await toggle.focus();
      await page.keyboard.press('Enter');
      await expect(toggle).toHaveAttribute('aria-expanded', 'true');
      // Light, Dark, System, then the Colours: As the contest, Wikimedia Codex
      for (let i = 0; i < 5; i++) await page.keyboard.press('ArrowDown');
      await expect(page.locator(':focus')).toHaveText('Wikimedia Codex');
      await page.keyboard.press('Enter');
      await expect(page).toHaveURL(new RegExp(`${gallery}$`));
      await expect(root).not.toHaveAttribute('data-wlx-style', /.*/);
    } finally {
      const csrfToken = await page.locator('input[name="csrfToken"]').first().inputValue();
      await page.request.post('/style', { form: { style: 'contest', csrfToken } });
    }
  });
});

// At phone width (the plan's "At phone width"): at 360 px, in each language, the Appearance menu stays inside the
// window, and the profile's Brightness row and stacked Colours too, with no sideways scroll. The shared juror's pages,
// read only.
test.describe('the Appearance menu and the profile at 360 px', { tag: '@J-30' }, () => {
  for (const lang of ['en', 'fr', 'ru', 'uk']) {
    test(`stay inside the window in ${lang}`, async ({ contextAs, fixture }) => {
      const width = 360;
      const context = await contextAs('juror', { viewport: { width, height: 800 } });
      await context.addCookies([{ name: 'PLAY_LANG', value: lang, url: fixture.baseUrl }]);
      const page = await context.newPage();
      const juror = fixture.accounts.juror;
      await page.goto(galleryPath(fixture.roundBinaryId, juror.id));
      await expect(page.locator('html')).toHaveAttribute('lang', lang);
      const inside = async (locator, name) => {
        await expect.poll(async () => {
          const b = await locator.boundingBox();
          return b.x >= 0 && b.x + b.width <= width;
        }, { message: `${lang}: ${name} inside the window` }).toBe(true);
      };
      await page.locator('#theme-menu').click();
      const menu = page.locator('#theme-menu + .dropdown-menu');
      await expect(menu).toBeVisible();
      await inside(menu, 'the Appearance menu');
      expect(await menu.evaluate((l) => l.scrollWidth <= l.clientWidth), `${lang}: the menu not scrolled sideways`).toBe(true);
      // the Colours items all as tall as one another: none grew a second line (a dropdown item doesn't wrap, so
      // this guards the nowrap more than the text)
      const heights = await menu.locator('#style-switch .dropdown-item').evaluateAll((items) =>
        items.map((i) => Math.round(i.getBoundingClientRect().height)));
      expect(new Set(heights).size, `${lang}: the Colours items one line each (${heights})`).toBe(1);
      await page.keyboard.press('Escape');

      await page.goto(`/users/edit/${juror.id}`);
      const appearance = page.locator('#appearance');
      await appearance.scrollIntoViewIfNeeded();
      await inside(appearance.locator('.btn-group'), 'the Brightness row');
      await inside(appearance.locator('.btn-group-vertical'), 'the stacked Colours');
      expect(await page.evaluate(() => document.documentElement.scrollWidth), `${lang}: no sideways scroll`)
        .toBeLessThanOrEqual(width);
      await context.close();
    });
  }
});

// axe on the Appearance menu open and on the profile's Appearance fieldset, in Spring and Autumn (the fixture's
// wlx-fixture-style cookie), light and dark: the chosen items in the set's selected highlight. Chromium: the rules
// are the engine's computed colours and the markup, the same in every engine (as health.spec.js's).
test.describe('the Appearance menu and fieldset, scanned by axe', { tag: '@J-30' }, () => {
  test.use({ role: 'juror' });
  for (const style of ['spring', 'autumn']) {
    for (const mode of ['light', 'dark']) {
      test(`no serious finding in ${style}, ${mode} mode`, async ({ context, page, fixture, baseURL, browserName }, testInfo) => {
        test.skip(browserName !== 'chromium', 'one engine is enough for axe (health.spec.js)');
        await context.addCookies([{ name: 'wlx-fixture-style', value: style, url: baseURL },
          { name: 'theme', value: mode, url: baseURL }]);
        const scan = async (name, include) => {
          const results = await new AxeBuilder({ page }).withTags(['wcag2a', 'wcag2aa', 'wcag21a', 'wcag21aa'])
            .include(include).analyze();
          const serious = results.violations.filter((v) => ['serious', 'critical'].includes(v.impact))
            .map((v) => ({ rule: v.id, impact: v.impact, nodes: v.nodes.map((n) => n.target.join(' ')) }));
          await testInfo.attach(`axe ${name}`, { body: JSON.stringify(serious, null, 1), contentType: 'application/json' });
          expect(serious, `${name}: serious or critical accessibility findings`).toEqual([]);
        };
        const juror = fixture.accounts.juror;
        await page.goto(galleryPath(fixture.roundBinaryId, juror.id));
        await expect(page.locator('html')).toHaveAttribute('data-wlx-style', style);
        await page.locator('#theme-menu').click();
        const menu = page.locator('#theme-menu + .dropdown-menu');
        await expect(menu).toBeVisible();
        await expect(menu.locator('.dropdown-item.active')).toHaveCount(2); // a mode and a set chosen
        await scan(`the Appearance menu, ${style} ${mode}`, '#theme-menu + .dropdown-menu');
        await page.keyboard.press('Escape');

        await page.goto(`/users/edit/${juror.id}`);
        await expect(page.locator('#appearance input:checked')).toHaveCount(2);
        await scan(`the profile's Appearance, ${style} ${mode}`, '#appearance');
      });
    }
  }
});
