// Back to the gallery from a file's large view, and Esc there (the maintainer's decisions of
// 2026-11-19): the list opens at #file-<pageId> (RoundList.fileFragment), which matches no element
// id, so the browser no longer jumps the file to the window's top edge and scrolls the navbar out of
// view; file-anchor.js scrolls to the file (data-file-anchor) only when it is not wholly in view, and
// marks it last viewed (the own-gallery plan's G-4, §3.7: its outline, the "Last viewed" label, the
// focus on its link, described by the label), in the by-rate gallery, a binary gallery, the contest's
// files and the comments report:
//   - from the first file: the page at its top, the navbar in view, the file marked;
//   - from a file several rows down: that file in view, marked;
//   - the mark is a dashed outline, never the focus ring's look, with contrast in both colour modes;
//   - a reload of the list at the fragment neither scrolls nor marks; Back to a page that set
//     history.scrollRestoration = 'manual' (every tile gallery since G-5, tile-loader.js) keeps its place and
//     marks the file opened;
//   - the cause, kept as a check: the old #<pageId> fragment, which jumped the by-rate gallery's first
//     file to the top edge (its tile's id), has no target since the shared tile (G-1b), so it opens the
//     list at its top, as the new one does.
// As an organizer, all the jurors' votes (user 0), read-only; the contest's files as an admin; the comments report as
// root, in lib/server.js anchorRound, a round of one juror in a contest of its own, whose files get this
// spec's own comments (written once per server), so that no other spec sees them, nor this one
// theirs.
import { test, expect } from '../lib/fixtures.js';
import { largePath } from '../lib/actions.js';

/** The page's scroll position once its scripts ran (file-anchor.js runs on DOMContentLoaded). Its
  * scroll is at once (behavior 'instant'), never an animation still under way at the load. */
async function settledScrollY(page) {
  await page.waitForLoadState('load');
  // a frame for a scroll to apply
  return page.evaluate(() => new Promise((r) => requestAnimationFrame(() => r(window.scrollY))));
}

/** Whether the element is wholly in the window now, read once: toBeInViewport retries, and so would
  * pass a smooth scroll that reaches the file a second later, or miss why one ended short of it (the
  * root's scroll-behavior: smooth in file-anchor.js's scroll, WebKit, CI, 2026-12-19). */
const wholeInWindow = (locator) => locator.evaluate((el) => {
  const r = el.getBoundingClientRect();
  return r.top >= 0 && r.bottom <= window.innerHeight;
});

/** Back from the file's large view (its "Back to gallery" link) or by Esc; waits for the list. */
async function backFrom(page, largeHref, how) {
  await page.goto(largeHref);
  const back = page.locator('a[data-nav="gallery"]');
  await expect(back).toBeVisible();
  expect(await back.getAttribute('href'), 'the link ends in #file-<pageId>').toMatch(/#file-\d+$/);
  if (how === 'esc') {
    await Promise.all([page.waitForURL(/#file-\d+$/), page.keyboard.press('Escape')]);
  } else {
    await Promise.all([page.waitForURL(/#file-\d+$/), back.click()]);
  }
}

/** The first file's large view in the list's HTML as the server sends it: its tile's or row's link. */
async function firstLargeHref(page, list) {
  // the by-rate page of all the jurors takes several seconds under a parallel run
  const html = await (await page.request.get(list, { timeout: 60_000 })).text();
  const m = html.match(/class="(?:wlx-tile-link|wlx-comments-thumb)" href="([^"]*)"/);
  expect(m, `${list} lists a file`).not.toBeNull();
  return m[1].replace(/&amp;/g, '&');
}

/** The file's element is the page's one marked last viewed: its outline's class, the label in it, the focus on its
  * link (its title's in the comments report), which the label describes. */
async function expectMarked(page, view, pageId) {
  const file = page.locator(`${view.file}[data-file-anchor="${pageId}"]`);
  await expect(page.locator('.wlx-last-viewed')).toHaveCount(1);
  await expect(file).toHaveClass(/\bwlx-last-viewed\b/);
  const label = file.locator('#wlx-last-viewed-label');
  await expect(label).toHaveText('Last viewed');
  await expect(label).toBeVisible();
  const link = file.locator(view.focus);
  await expect(link).toBeFocused();
  await expect(link).toHaveAccessibleDescription('Last viewed');
}

/** The comments report of lib/server.js anchorRound's juror, after making sure it lists four of
  * their files: this spec's own comments on them, written as root once per server, in a contest of
  * their own. */
async function commentsList(page, fixture) {
  const anchor = fixture.anchorRound;
  test.skip(!anchor, "the fixture has no comments anchor round (the guides' screenshot mode)");
  for (const pageId of anchor.pageIds.slice(0, 4)) {
    await page.goto(largePath(anchor.roundId, anchor.jurorId, pageId));
    if (await page.locator('a.wlx-chip-comments').count() === 0) {
      await page.locator('#addComment textarea').fill("A comment for the comments report's Back checks (browser test)");
      await Promise.all([page.waitForNavigation(), page.locator('#saySomething').click()]);
    }
  }
  return `/comments/round/${anchor.roundId}/user/${anchor.jurorId}/page/1`;
}

/** The lists, each with the role that opens it, its files' elements, the link on one that opens its large view, and the
  * link the focus goes to (the comments report's title: its thumbnail's link is out of the tab order). */
const VIEWS = [
  { name: 'the by-rate gallery', role: 'organizer', list: async (page, f) => `/byrate/round/${f.roundRatingId}/user/0/page/1`,
    file: '.wlx-tile', large: 'a.wlx-tile-link', focus: 'a.wlx-tile-link' },
  { name: 'a binary gallery', role: 'organizer', list: async (page, f) => `/gallery/round/${f.roundBinaryId}/user/0/page/1`,
    file: '.wlx-tile', large: 'a.wlx-tile-link', focus: 'a.wlx-tile-link' },
  { name: "the contest's files", role: 'admin', list: async (page, f) => `/contest/${f.contestId}/files`,
    file: '.wlx-tile', large: 'a.wlx-tile-link', focus: 'a.wlx-tile-link' },
  { name: 'the comments report', role: 'root', list: commentsList,
    file: 'article', large: 'a.wlx-comments-thumb', focus: 'h2 a' },
];

for (const view of VIEWS) {
  for (const how of ['back', 'esc']) {
    test(`${how === 'esc' ? 'Esc' : 'Back'} from the first file of ${view.name} keeps the navbar in view and marks the file`,
      { tag: '@O-02' }, async ({ contextAs, fixture }) => {
        const context = await contextAs(view.role);
        const page = await context.newPage();
        const list = await view.list(page, fixture);
        await backFrom(page, await firstLargeHref(page, list), how);
        expect(await settledScrollY(page), 'the page at its top').toBe(0);
        await expect(page.locator('nav.navbar').first()).toBeInViewport({ ratio: 1 });
        const pageId = new URL(page.url()).hash.replace('#file-', '');
        await expect(page.locator(`${view.file}[data-file-anchor]`).first()).toHaveAttribute('data-file-anchor', pageId);
        await expectMarked(page, view, pageId);
        await context.close();
      });
  }

  test(`Back from a file several rows down in ${view.name} shows that file, marked`, { tag: '@O-02' },
    async ({ contextAs, fixture }) => {
      // a short window: the list's last files below it
      const context = await contextAs(view.role, { viewport: { width: 1366, height: 500 } });
      const page = await context.newPage();
      const list = await view.list(page, fixture);
      await page.goto(list);
      await page.waitForLoadState('load');
      const last = page.locator(`${view.file}[data-file-anchor]`).last();
      // not wholly in the window (a binary gallery's last row may show its top edge), so Back scrolls to it
      expect(await wholeInWindow(last), 'the last file not wholly in the window').toBe(false);
      const pageId = await last.getAttribute('data-file-anchor');
      const largeHref = await last.locator(view.large).first().getAttribute('href');
      await backFrom(page, largeHref, 'back');
      expect(new URL(page.url()).hash).toBe(`#file-${pageId}`);
      await settledScrollY(page);
      const file = page.locator(`${view.file}[data-file-anchor="${pageId}"]`);
      // a comments report's row may be taller than the window: its title in it
      const seen = view.file === 'article' ? file.locator('h2') : file;
      expect(await wholeInWindow(seen), 'in the window once the page has loaded').toBe(true);
      await expect(seen).toBeInViewport({ ratio: 1 });
      expect(await page.evaluate(() => window.scrollY), 'scrolled down to it').toBeGreaterThan(0);
      await expectMarked(page, view, pageId);
      await context.close();
    });
}

/** A binary gallery opened at a file in its last row, by the large view's Back: scrolled down to it, marked. */
async function atLastFile(page, fixture) {
  const list = `/gallery/round/${fixture.roundBinaryId}/user/0/page/1`;
  await page.goto(list);
  const last = page.locator('.wlx-tile[data-file-anchor]').last();
  const pageId = await last.getAttribute('data-file-anchor');
  const largeHref = await last.locator('a.wlx-tile-link').getAttribute('href');
  await backFrom(page, largeHref, 'back');
  await settledScrollY(page);
  await expect(page.locator(`.wlx-tile[data-file-anchor="${pageId}"]`)).toHaveClass(/\bwlx-last-viewed\b/);
  return { pageId, largeHref };
}

/** The marked file's outline against what is behind it (the nearest ancestor with a background), and the focus ring
  * of its link, read in the page's current colour mode. */
const markStyle = (page, pageId) => page.locator(`.wlx-tile[data-file-anchor="${pageId}"]`).evaluate((el) => {
  const rgb = (c) => (c.match(/[\d.]+/g) || []).slice(0, 4).map(Number);
  const luminance = ([r, g, b]) => {
    const lin = (v) => { const c = v / 255; return c <= 0.03928 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4; };
    return 0.2126 * lin(r) + 0.7152 * lin(g) + 0.0722 * lin(b);
  };
  let behind = el.parentElement;
  while (behind && (rgb(getComputedStyle(behind).backgroundColor)[3] === 0)) behind = behind.parentElement;
  const s = getComputedStyle(el);
  const [a, b] = [luminance(rgb(s.outlineColor)), luminance(rgb(getComputedStyle(behind || document.body).backgroundColor))];
  const ring = getComputedStyle(document.documentElement).getPropertyValue('--bs-focus-ring-color').trim();
  const probe = document.createElement('span');
  probe.style.color = ring;
  document.body.appendChild(probe);
  const ringColor = getComputedStyle(probe).color;
  probe.remove();
  return { style: s.outlineStyle, color: s.outlineColor, ringColor,
    contrast: (Math.max(a, b) + 0.05) / (Math.min(a, b) + 0.05) };
});

test('the mark is never taken for the focus: a dashed outline in another colour than the focus ring, 3:1 and more in light and dark',
  { tag: '@O-02' }, async ({ contextAs, fixture }) => {
    const context = await contextAs('organizer', { viewport: { width: 1366, height: 500 } });
    const page = await context.newPage();
    const { pageId } = await atLastFile(page, fixture);
    for (const mode of ['light', 'dark']) {
      await page.evaluate((m) => document.documentElement.setAttribute('data-bs-theme', m), mode);
      const mark = await markStyle(page, pageId);
      expect(mark.style, `${mode}: dashed, the focus ring is solid`).toBe('dashed');
      expect(mark.color, `${mode}: not the focus ring's colour`).not.toBe(mark.ringColor);
      expect(mark.contrast, `${mode}: against what is behind it`).toBeGreaterThanOrEqual(3);
    }
    await context.close();
  });

test('a reload of the list at a file neither scrolls to it nor marks it', { tag: '@O-02' },
  async ({ contextAs, fixture }) => {
    const context = await contextAs('organizer', { viewport: { width: 1366, height: 500 } });
    const page = await context.newPage();
    await atLastFile(page, fixture);
    // the user went back to the top; the reload keeps where they are
    await page.evaluate(() => window.scrollTo({ top: 0, behavior: 'instant' }));
    await page.reload();
    expect(await settledScrollY(page), 'left at the top').toBe(0);
    await expect(page.locator('.wlx-last-viewed')).toHaveCount(0);
    await expect(page.locator('#wlx-last-viewed-label')).toHaveCount(0);
    await context.close();
  });

test('Back to a tile list, which puts back its own scroll position (tile-loader.js), keeps it and marks the file opened', { tag: '@O-02' },
  async ({ contextAs, fixture }) => {
    const context = await contextAs('organizer', { viewport: { width: 1366, height: 500 } });
    const page = await context.newPage();
    const { pageId, largeHref } = await atLastFile(page, fixture);
    // every tile list puts back its own position (G-5: history.scrollRestoration = 'manual', the position in the
    // history entry's state); kept out of the back/forward cache (an unload listener), so that Back loads it again
    // and only the scripts place it
    expect(await page.evaluate(() => window.history.scrollRestoration)).toBe('manual');
    await page.evaluate(() => window.addEventListener('unload', () => {}));
    const left = await settledScrollY(page);
    expect(left, 'scrolled down to the file').toBeGreaterThan(0);
    await page.goto(largeHref);
    await Promise.all([page.waitForURL(new RegExp(`#file-${pageId}$`)), page.goBack()]);
    expect(await page.evaluate(() => performance.getEntriesByType('navigation')[0].type)).toBe('back_forward');
    expect(Math.abs((await settledScrollY(page)) - left), 'where it was left').toBeLessThanOrEqual(1);
    const file = page.locator(`.wlx-tile[data-file-anchor="${pageId}"]`);
    expect(await wholeInWindow(file), 'the file in the window').toBe(true);
    await expectMarked(page, VIEWS[1], pageId);
    await context.close();
  });

test('an old #<pageId> fragment has no target (no tile has a page id as its id): the list opens at its top, as #file-<pageId> of its first file does',
  { tag: '@O-02' }, async ({ contextAs, fixture }) => {
    // the old fragment jumped the file to the top edge, under the bar (#file-<pageId> replaced it); since the
    // shared tile (G-1b) no element has the page id as its id, so a bookmark of it opens the list at its top
    const context = await contextAs('organizer');
    const page = await context.newPage();
    const list = `/byrate/round/${fixture.roundRatingId}/user/0/page/1`;
    await page.goto(list);
    const pageId = await page.locator('.wlx-tile[data-file-anchor]').first().getAttribute('data-file-anchor');
    await expect(page.locator(`[id="${pageId}"]`)).toHaveCount(0);
    for (const fragment of [`#${pageId}`, `#file-${pageId}`]) {
      await page.goto('about:blank');
      await page.goto(`${list}${fragment}`);
      expect(await settledScrollY(page), `${fragment}: at the top`).toBe(0);
      await expect(page.locator('nav.navbar').first()).toBeInViewport({ ratio: 1 });
    }
    await context.close();
  });
