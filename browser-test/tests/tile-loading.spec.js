// The galleries' Loading files menu (snippets/tileLoadingMenu, the own-gallery plan §3.6, Q20): Pages or Continuous,
// before the pager, posted with the CSRF token, kept in the account and shown again on its next pages. As the engine's
// fresh juror (lib/server.js), who signs in in its own session; the choice is put back to Pages at the end, so that
// the other specs of that juror see the pages they expect.
import { test, expect } from '../lib/fixtures.js';
import { allowFirefoxLeavingGallery, galleryPath, signIn } from '../lib/actions.js';

test.describe('the Loading files menu', () => {
  test('posts the choice, which the next pages show, the gallery\'s and the by-rate list\'s', { tag: '@J-41' }, async ({ page, fixture, diagnostics, browserName }) => {
    allowFirefoxLeavingGallery(diagnostics, browserName); // U22: the menu's POST leaves a gallery
    const juror = fixture.freshJuror;
    await signIn(page, juror);
    const gallery = galleryPath(fixture.roundBinaryId, juror.id);
    const byRate = `/byrate/round/${fixture.roundRatingId}/user/${juror.id}/page/1`;

    /** Chooses `label` in the menu of the page shown: the form it posts, then the page it comes back to. */
    async function choose(label) {
      await page.locator('#tile-loading-toggle').click();
      const group = page.getByRole('group', { name: 'Loading files' });
      await expect(group).toBeVisible();
      const posted = page.waitForRequest((r) => r.method() === 'POST' && new URL(r.url()).pathname === '/tile-loading');
      await group.getByRole('button', { name: label }).click();
      return new URLSearchParams((await posted).postData() ?? '');
    }

    try {
      await page.goto(gallery);
      // in the pager's group, before the pager
      await expect(page.locator('ul.wlx-nav-pager > #tile-loading-menu')).toHaveCount(1);
      await expect(page.locator('#tile-loading-toggle')).toHaveAttribute('title', 'Loading files: Pages');
      const form = await choose('Continuous');
      expect(form.get('loading')).toBe('continuous');
      expect(form.get('csrfToken'), 'the menu sends its CSRF token').toBeTruthy();

      // back on the same page, the menu saying so, and on the by-rate list too
      await expect(page).toHaveURL(new RegExp(`${gallery}$`));
      await expect(page.locator('#tile-loading-toggle')).toHaveAttribute('title', 'Loading files: Continuous');
      await page.locator('#tile-loading-toggle').click();
      await expect(page.getByRole('group', { name: 'Loading files' }).getByRole('button', { name: 'Continuous' }))
        .toHaveAttribute('aria-current', 'true');
      await page.goto(byRate);
      await expect(page.locator('#tile-loading-toggle')).toHaveAttribute('title', 'Loading files: Continuous');
    } finally {
      // Pages again for the next run and the other specs of this juror
      await page.goto(gallery);
      if ((await page.locator('#tile-loading-toggle').getAttribute('title')) !== 'Loading files: Pages') {
        await choose('Pages');
        await expect(page.locator('#tile-loading-toggle')).toHaveAttribute('title', 'Loading files: Pages');
      }
    }
  });

  /** Signs in as the engine's fresh juror with Continuous chosen through the menu (posted as the menu posts it), and
    * runs `body`; Pages again at the end, for the other specs of this juror. */
  async function continuously(page, fixture, body) {
    const juror = fixture.freshJuror;
    await signIn(page, juror);
    const gallery = galleryPath(fixture.roundBinaryId, juror.id);
    async function choose(label) {
      await page.goto(gallery);
      await page.locator('#tile-loading-toggle').click();
      await page.getByRole('group', { name: 'Loading files' }).getByRole('button', { name: label }).click();
      await expect(page.locator('#tile-loading-toggle')).toHaveAttribute('title', `Loading files: ${label}`);
    }
    await choose('Continuous');
    try {
      await body(juror);
    } finally {
      await choose('Pages');
    }
  }

  const tileIds = (page) => page.locator('.wlx-tiles .wlx-tile[data-page-id]')
    .evaluateAll((tiles) => tiles.map((t) => t.dataset.pageId));

  test('loads the next files as the list\'s end comes near, each once, the pager and the status line following', { tag: '@J-41' }, async ({ page, fixture, diagnostics, browserName }) => {
    allowFirefoxLeavingGallery(diagnostics, browserName);
    await continuously(page, fixture, async (juror) => {
      const path = `/gallery/round/${fixture.roundBinaryId}/user/${juror.id}/page/1?n=10`;
      // the page itself is a batch of ten, with the link to the next ones
      const html = await (await page.request.get(path)).text();
      expect(html.match(/class="wlx-tile [^"]*" data-page-id=/g)).toHaveLength(10);
      expect(html).toContain('class="wlx-tile-next');
      // in a window taller than ten tiles, the next batches come by themselves, until the link is a window away
      await page.goto(path);
      await expect(page.locator('.wlx-tiles .wlx-tile')).not.toHaveCount(10);
      await page.locator('a.wlx-tile-next').scrollIntoViewIfNeeded();
      await expect(page.locator('.wlx-tile-status')).toHaveText(/10 more files shown/);
      const ids = await tileIds(page);
      expect(ids.length).toBeGreaterThanOrEqual(20);
      expect(new Set(ids).size, 'no file twice').toBe(ids.length);
      // the pager's range and the tiles read at once: a batch may come in between two reads
      const [range, shown] = await page.evaluate(() => [document.querySelector('#pagenav .pager-range').textContent,
        document.querySelectorAll('.wlx-tiles .wlx-tile[data-page-id]').length]);
      expect(range).toMatch(new RegExp(`^1–${shown} of `));
      // the loaded tiles' images load too, lazily, and none is marked failed
      await expect(page.locator('.wlx-tile-link.wlx-thumb-failed')).toHaveCount(0);
    });
  });

  test('on the link\'s Enter, loads the next files and takes the focus to the first of them', { tag: '@J-41' }, async ({ page, fixture, diagnostics, browserName }) => {
    allowFirefoxLeavingGallery(diagnostics, browserName);
    await continuously(page, fixture, async (juror) => {
      // a batch as large as the window's at most, so that the link is not in view at once (no load by itself)
      await page.setViewportSize({ width: 1280, height: 400 });
      const batches = [];
      page.on('request', (r) => { if (new URL(r.url()).pathname.endsWith('/tiles')) batches.push(r.url()); });
      await page.goto(`/byrate/round/${fixture.roundRatingId}/user/${juror.id}/page/1?n=80`);
      await expect(page.locator('.wlx-tiles .wlx-tile')).toHaveCount(80);
      const next = page.locator('a.wlx-tile-next');
      await next.focus();
      // focused (and so scrolled into view), the link loads nothing by itself: two frames for the observer's report
      await page.evaluate(() => new Promise((r) => requestAnimationFrame(() => requestAnimationFrame(r))));
      expect(batches, 'no batch read while the link has the focus').toEqual([]);
      await page.keyboard.press('Enter');
      await expect(page.locator('.wlx-tiles .wlx-tile')).not.toHaveCount(80);
      const focused = await page.evaluate(() => document.activeElement.closest('.wlx-tile')?.dataset.pageId);
      const ids = await tileIds(page);
      expect(focused).toBe(ids[80]);
      // the juror's stars on the added tiles too (tile-votes.js addListStars)
      const added = page.locator(`.wlx-tile[data-page-id="${ids[80]}"] .wlx-byrate-stars`);
      await expect(added.locator('img, i, span').first()).toBeVisible();
    });
  });

  test('keeps the address at the file opened, and Back from its large view comes to it', { tag: '@J-41' }, async ({ page, fixture, diagnostics, browserName }) => {
    allowFirefoxLeavingGallery(diagnostics, browserName);
    await continuously(page, fixture, async (juror) => {
      // the list by rate: its tiles' votes are in the caption, so a click on the image opens the file
      await page.goto(`/byrate/round/${fixture.roundRatingId}/user/${juror.id}/page/1?n=10`);
      await page.locator('a.wlx-tile-next').scrollIntoViewIfNeeded();
      await expect(page.locator('.wlx-tiles .wlx-tile')).not.toHaveCount(10);
      const ids = await tileIds(page);
      const id = ids[ids.length - 1];
      const tile = page.locator(`.wlx-tile[data-page-id="${id}"]`);
      await tile.scrollIntoViewIfNeeded();
      await tile.locator('a.wlx-tile-link').click({ position: { x: 10, y: 10 } });
      await page.waitForURL(/\/large\//);
      await page.goBack();
      await page.waitForURL(new RegExp(`#file-${id}$`));
      const back = page.locator(`.wlx-tile[data-page-id="${id}"]`);
      await expect(back).toBeInViewport();
      // marked last viewed by file-anchor.js (G-4), which scrolls where the page restores its own scroll
      await expect(back).toHaveClass(/\bwlx-last-viewed\b/);
    });
  });

  test('with Pages, a tile\'s click writes its file into the address, and Back from its large view comes to it, marked', { tag: '@J-41' }, async ({ page, fixture, diagnostics, browserName }) => {
    allowFirefoxLeavingGallery(diagnostics, browserName);
    const juror = fixture.freshJuror;
    await signIn(page, juror);
    // a short window, so that the last tile of the page is below it
    await page.setViewportSize({ width: 1280, height: 500 });
    const path = `/byrate/round/${fixture.roundRatingId}/user/${juror.id}/page/1`;
    await page.goto(path);
    await expect(page.locator('#tile-loading-toggle')).toHaveAttribute('title', 'Loading files: Pages');
    expect(await page.evaluate(() => window.history.scrollRestoration)).toBe('manual');
    const ids = await tileIds(page);
    const id = ids[ids.length - 1];
    const tile = page.locator(`.wlx-tile[data-page-id="${id}"]`);
    await tile.scrollIntoViewIfNeeded();
    await tile.locator('a.wlx-tile-link').click({ position: { x: 10, y: 10 } });
    await page.waitForURL(/\/large\//);
    await page.goBack();
    await page.waitForURL(new RegExp(`${path}(\\?[^#]*)?#file-${id}$`));
    await expect(tile).toBeInViewport();
    await expect(tile).toHaveClass(/\bwlx-last-viewed\b/);
    expect(await page.evaluate(() => window.scrollY), 'scrolled down to it').toBeGreaterThan(0);
  });
});
