// The galleries' Loading files menu (snippets/tileLoadingMenu, the own-gallery plan §3.6, Q20): Pages or Continuous,
// before the pager, posted with the CSRF token, kept in the account and shown again on its next pages. As the engine's
// fresh juror (lib/server.js), who signs in in its own session; the choice is put back to Pages at the end, so that
// the other specs of that juror see the pages they expect.
import { test, expect } from '../lib/fixtures.js';
import { allowFirefoxLeavingGallery, galleryPath, signIn, switchShowEarlier } from '../lib/actions.js';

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
  async function continuously(page, fixture, body, { trial = false } = {}) {
    const juror = fixture.freshJuror;
    // with the trial "Show earlier files": this engine's root of its own for this spec, who views the juror's lists
    if (trial) test.skip(!fixture.trialRoots, 'a fixture server that lists the trial roots');
    await signIn(page, trial ? fixture.trialRoots.tiles : juror);
    const gallery = galleryPath(fixture.roundBinaryId, juror.id);
    async function choose(label) {
      await page.goto(gallery);
      await page.locator('#tile-loading-toggle').click();
      await page.getByRole('group', { name: 'Loading files' }).getByRole('button', { name: label }).click();
      await expect(page.locator('#tile-loading-toggle')).toHaveAttribute('title', `Loading files: ${label}`);
    }
    // in the try: a choice saved before a failed check is put back too, as later tests need Pages
    try {
      await choose('Continuous');
      if (trial) await switchShowEarlier(page, true);
      await body(juror);
    } finally {
      await choose('Pages');
      if (trial) await switchShowEarlier(page, false);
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

  /** The window's scroll position once the page has loaded and its scripts placed it (at once, never animated). */
  const settledY = async (page) => {
    await page.waitForLoadState('load');
    return page.evaluate(() => new Promise((r) => requestAnimationFrame(() => r(Math.round(window.scrollY)))));
  };

  /** A page the person goes to from the list that is no file's large view (their own file list), and back by the
    * browser's Back, the list kept out of the back/forward cache (an unload listener) so that its scripts place it. */
  async function awayAndBack(page, fixture, juror) {
    await page.evaluate(() => window.addEventListener('unload', () => {}));
    await page.goto(`/filelist/round/${fixture.roundRatingId}/user/${juror.id}/page/1`);
    await page.goBack();
    expect(await page.evaluate(() => performance.getEntriesByType('navigation')[0].type)).toBe('back_forward');
  }

  test('with Pages, a reload and Back from another page keep the list where it was, and mark nothing', { tag: '@J-41' }, async ({ page, fixture, diagnostics, browserName }) => {
    allowFirefoxLeavingGallery(diagnostics, browserName);
    const juror = fixture.freshJuror;
    await signIn(page, juror);
    await page.setViewportSize({ width: 1280, height: 500 });
    const path = `/byrate/round/${fixture.roundRatingId}/user/${juror.id}/page/1`;
    await page.goto(path);
    await expect(page.locator('#tile-loading-toggle')).toHaveAttribute('title', 'Loading files: Pages');
    const ids = await tileIds(page);
    await page.locator(`.wlx-tile[data-page-id="${ids[ids.length - 1]}"]`).scrollIntoViewIfNeeded();
    const where = await settledY(page);
    expect(where, 'scrolled down').toBeGreaterThan(0);
    await page.reload();
    expect(Math.abs((await settledY(page)) - where), 'the reload where it was').toBeLessThanOrEqual(1);
    await awayAndBack(page, fixture, juror);
    expect(Math.abs((await settledY(page)) - where), 'Back where it was').toBeLessThanOrEqual(1);
    await expect(page.locator('.wlx-last-viewed')).toHaveCount(0);
  });

  /** The top of the tile of file `id` in the window now. */
  const topOf = (page, id) => page.locator(`.wlx-tile[data-page-id="${id}"]`)
    .evaluate((el) => el.getBoundingClientRect().top);

  test('opened after the first page, shows the page before\'s link without the trial, and the page\'s own pager', { tag: '@J-41' }, async ({ page, fixture, diagnostics, browserName }) => {
    allowFirefoxLeavingGallery(diagnostics, browserName);
    await continuously(page, fixture, async (juror) => {
      // page 2 of ten, with page 3 after it (the trial's test opens that)
      await page.goto(`/byrate/round/${fixture.roundRatingId}/user/${juror.id}/page/2?n=10`);
      // the page before as a page, as before the trial: no control, no File display trial switch for a juror
      await expect(page.getByRole('link', { name: 'Show earlier files' })).toHaveCount(0);
      await expect(page.locator('.wlx-tile-earlier a')).toHaveText('Earlier files');
      await expect(page.locator('.wlx-tile-earlier a')).toHaveAttribute('href', /\/page\/1\?/);
      await expect(page.locator('.wlx-tile-more[data-page]')).toHaveCount(0);
      await page.locator('#tile-loading-toggle').click();
      await expect(page.getByRole('group', { name: 'Trials (root only)' })).toHaveCount(0);
      await page.keyboard.press('Escape');
      // the pager's links stay the page's own as the next batch comes to the window's top
      const prev = await page.locator('#pagenav [data-pager="prev"] a').getAttribute('href');
      await page.locator('a.wlx-tile-next').scrollIntoViewIfNeeded();
      await expect(page.locator('.wlx-tile-status')).toHaveText(/more files shown/);
      await page.locator('.wlx-tiles .wlx-tile[data-page-id]').last()
        .evaluate((el) => el.scrollIntoView({ block: 'start', behavior: 'instant' }));
      await page.evaluate(() => new Promise((r) => requestAnimationFrame(() => requestAnimationFrame(r))));
      await expect(page.locator('#pagenav [data-pager="prev"] a')).toHaveAttribute('href', prev);
    });
  });

  test('opened in the middle, shows earlier files above, nothing in view moving, the pager following, Back keeping the place', { tag: '@J-41' }, async ({ page, fixture, diagnostics, browserName }) => {
    allowFirefoxLeavingGallery(diagnostics, browserName);
    await continuously(page, fixture, async (juror) => {
      await page.setViewportSize({ width: 1280, height: 700 });
      // page 3 of ten: the list opened in the middle
      await page.goto(`/byrate/round/${fixture.roundRatingId}/user/${juror.id}/page/3?n=10`);
      const control = page.getByRole('link', { name: 'Show earlier files' });
      await expect(control).toBeVisible();
      const [firstId] = await tileIds(page);
      const controlTop = () => control.evaluate((el) => el.getBoundingClientRect().top);
      const before = await controlTop();

      // by the keyboard: the batch before added, the control in the keyboard's focus kept where it was (its focus
      // ring in view), the files added below it
      await control.focus();
      await page.keyboard.press('Enter');
      await expect(page.locator('.wlx-tile-status')).toHaveText('10 earlier files shown');
      expect(Math.abs((await controlTop()) - before), 'the focused control where it was').toBeLessThanOrEqual(1);
      await expect(control).toBeInViewport();
      let ids = await tileIds(page);
      expect(ids.indexOf(firstId), 'ten files added before it').toBe(10);
      expect(new Set(ids).size, 'no file twice').toBe(ids.length);
      expect(await page.evaluate(() => document.activeElement.classList.contains('wlx-tile-prev'))).toBe(true);

      // by a click: page 1's files, the control gone with the list's start, the file at the window's top (page 2's
      // first, under the control) still where it was; the keyboard's focus taken off the control first, as a pointer
      // click on a control still in that focus keeps the control's place instead
      await control.evaluate((el) => el.blur());
      const shown = await topOf(page, ids[0]);
      await control.click();
      await expect(control).toHaveCount(0);
      await expect(page.locator('.wlx-tile-status')).toHaveText('10 earlier files shown');
      expect(Math.abs((await topOf(page, ids[0])) - shown), 'page 2\'s first file where it was').toBeLessThanOrEqual(1);
      ids = await tileIds(page);
      expect(ids.indexOf(firstId)).toBe(20);
      expect(await page.locator('#pagenav .pager-range').textContent()).toMatch(/^1–/);

      // up to page 1's files: the pager's previous link gone, its next one at page 2
      await page.locator(`.wlx-tile[data-page-id="${ids[0]}"]`)
        .evaluate((el) => el.scrollIntoView({ block: 'start', behavior: 'instant' }));
      await expect(page.locator('#pagenav [data-pager="prev"] a')).toHaveCount(0);
      await expect(page.locator('#pagenav [data-pager="next"] a')).toHaveAttribute('href', /\/page\/2\?/);

      // an earlier file opened, and Back: the list at it, marked
      const id = ids[12];
      const tile = page.locator(`.wlx-tile[data-page-id="${id}"]`);
      await tile.evaluate((el) => el.scrollIntoView({ block: 'center', behavior: 'instant' }));
      await tile.locator('a.wlx-tile-link').click({ position: { x: 10, y: 10 } });
      await page.waitForURL(/\/large\//);
      await page.goBack();
      await page.waitForURL(new RegExp(`#file-${id}$`));
      const back = page.locator(`.wlx-tile[data-page-id="${id}"]`);
      await expect(back).toBeInViewport();
      await expect(back).toHaveClass(/\bwlx-last-viewed\b/);
      await expect(page.locator('.wlx-last-viewed')).toHaveCount(1);
    }, { trial: true });
  });

  test('with Continuous, a reload and Back from another page keep the file at the top, and mark nothing', { tag: '@J-41' }, async ({ page, fixture, diagnostics, browserName }) => {
    allowFirefoxLeavingGallery(diagnostics, browserName);
    await continuously(page, fixture, async (juror) => {
      await page.setViewportSize({ width: 1280, height: 500 });
      await page.goto(`/byrate/round/${fixture.roundRatingId}/user/${juror.id}/page/1?n=10`);
      // further down than the first batch: the address follows the file at the top
      await page.locator('a.wlx-tile-next').scrollIntoViewIfNeeded();
      await expect(page.locator('.wlx-tiles .wlx-tile')).not.toHaveCount(10);
      const ids = await tileIds(page);
      await page.locator(`.wlx-tile[data-page-id="${ids[12]}"]`).evaluate((el) => el.scrollIntoView({ block: 'start', behavior: 'instant' }));
      // the file at the top, seen, not opened: #top-<pageId> (file-anchor.js marks nothing at it)
      await page.waitForURL(/\/pageid\/\d+\?.*top=1#top-\d+$/);
      const top = new URL(page.url()).hash.replace('#top-', '');
      const tile = page.locator(`.wlx-tile[data-page-id="${top}"]`);
      /** The address's file at the window's top: in the window, its top in the window's upper quarter. */
      const atTop = async () => {
        await settledY(page);
        await expect(tile).toBeInViewport();
        // at once, or once the batches the page loads by itself made it long enough to bring the file up there
        await expect.poll(() => tile.evaluate((el) => el.getBoundingClientRect().top < window.innerHeight / 4)).toBe(true);
      };
      await page.reload();
      await atTop();
      await expect(page.locator('.wlx-last-viewed')).toHaveCount(0);
      await awayAndBack(page, fixture, juror);
      await atTop();
      await expect(page.locator('.wlx-last-viewed')).toHaveCount(0);
      await expect(page.locator('#wlx-last-viewed-label')).toHaveCount(0);
    });
  });
});
