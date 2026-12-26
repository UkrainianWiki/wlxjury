// The windowing trial (controllers.FeatureFlag.Windowing, root only; the own-gallery plan's G-5b, decided 2026-12-26):
// with it on and Continuous chosen, tile-window.js takes the rows of tiles far from the window off the page, a spacer
// of their height in their place, and puts them back as the window nears them. As this engine's trial root of its own
// (lib/server.js trialRoots.window), who views the fresh juror's lists, chooses Continuous and switches the trial on
// through the menu, both put back at the end. Checked: the place kept on a scroll away and back and on a resize, every
// tile counted (the pager's range, each tile's number in the list), Tab and Shift+Tab across rows taken out, Back from
// a file's large view marking it, Show earlier files beside it; and with the trial off, no windowing at all.
import AxeBuilder from '@axe-core/playwright';
import { test, expect } from '../lib/fixtures.js';
import { allowFirefoxLeavingGallery, galleryPath, signIn, switchTrial } from '../lib/actions.js';

const WINDOWING = 'Windowing far files';
const SHOW_EARLIER = 'Show earlier files';

test.describe('the windowing trial', () => {
  /** As this engine's trial root, with Continuous chosen and the windowing trial `on` (and Show earlier files with
    * `showEarlier`), runs `body` with the juror whose lists it views; Pages and both trials off again at the end. */
  async function windowed(page, fixture, body, { on = true, showEarlier = false } = {}) {
    test.skip(!fixture.trialRoots || !fixture.trialRoots.window, 'a fixture server that lists the windowing trial roots');
    const juror = fixture.freshJuror;
    await signIn(page, fixture.trialRoots.window);
    const gallery = galleryPath(fixture.roundBinaryId, juror.id);
    async function choose(label) {
      await page.goto(gallery);
      await page.locator('#tile-loading-toggle').click();
      await page.getByRole('group', { name: 'Loading files' }).getByRole('button', { name: label }).click();
      await expect(page.locator('#tile-loading-toggle')).toHaveAttribute('title', `Loading files: ${label}`);
    }
    try {
      await choose('Continuous');
      await switchTrial(page, WINDOWING, on);
      await switchTrial(page, SHOW_EARLIER, showEarlier);
      await body(juror);
    } finally {
      await choose('Pages');
      await switchTrial(page, WINDOWING, false);
      await switchTrial(page, SHOW_EARLIER, false);
    }
  }

  const frames = (page) => page.evaluate(() => new Promise((r) =>
    requestAnimationFrame(() => requestAnimationFrame(() => requestAnimationFrame(r)))));

  /** The pager's range: the list's first and last file shown or loaded, and its count. */
  const range = async (page) => {
    const m = /^([\d,]+)–([\d,]+) of ([\d,]+)/.exec(await page.locator('#pagenav .pager-range').textContent());
    return m.slice(1).map((n) => Number(n.replace(/,/g, '')));
  };

  /** The list's batches loaded, by its end's link, until the range reaches `n` files. */
  async function loadTo(page, n) {
    for (let i = 0; i < 40; i++) {
      const [, last] = await range(page);
      if (last >= n) return last;
      await page.locator('a.wlx-tile-next').evaluate((el) => el.scrollIntoView({ block: 'end', behavior: 'instant' }));
      await expect.poll(async () => (await range(page))[1], { message: 'the next batch' }).toBeGreaterThan(last);
    }
    return (await range(page))[1];
  }

  /** The file at the window's top (below the sticky bar), its number in the list and where it is. */
  const topFile = (page) => page.evaluate(() => {
    const room = parseFloat(getComputedStyle(document.documentElement).scrollPaddingTop) || 0;
    const tile = [...document.querySelectorAll('.wlx-tiles .wlx-tile[data-page-id]')]
      .find((t) => t.getBoundingClientRect().bottom > room + 1);
    return tile && { id: tile.dataset.pageId, n: Number(tile.getAttribute('aria-posinset')),
      top: Math.round(tile.getBoundingClientRect().top) };
  });

  const scrollTo = async (page, y) => {
    await page.evaluate((top) => window.scrollTo({ top, behavior: 'instant' }), y);
    await frames(page);
    await frames(page);
  };

  const shownTiles = (page) => page.locator('.wlx-tiles .wlx-tile[data-page-id]').count();

  test('takes far rows off the page and puts them back, the place kept, every file counted and numbered', { tag: '@J-41' }, async ({ page, fixture, diagnostics, browserName }) => {
    allowFirefoxLeavingGallery(diagnostics, browserName);
    await windowed(page, fixture, async (juror) => {
      await page.setViewportSize({ width: 1280, height: 600 });
      await page.goto(`${galleryPath(fixture.roundBinaryId, juror.id)}?n=24`);
      await expect(page.locator('script[src*="tile-window"]')).toHaveCount(1);
      await expect(page.locator('.wlx-tiles')).toHaveAttribute('role', 'list');
      const loaded = await loadTo(page, 168);
      expect(loaded).toBeGreaterThanOrEqual(168);
      await scrollTo(page, 0);
      // the rows far below off the page, a spacer in their place; the range still every file loaded
      await expect(page.locator('.wlx-tile-spacer:not([hidden])')).toHaveCount(1);
      expect(await shownTiles(page)).toBeLessThan(loaded);
      const [first, last, count] = await range(page);
      expect([first, last]).toEqual([1, loaded]);
      await expect(page.locator('.wlx-tile[data-page-id]').first()).toHaveAttribute('aria-setsize', String(count));
      await expect(page.locator('.wlx-tile[data-page-id]').first()).toHaveAttribute('aria-posinset', '1');

      // the list's middle: its top file, then the list's end and back: the same file, where it was
      const middle = await page.evaluate(() => Math.round(document.documentElement.scrollHeight / 2));
      await scrollTo(page, middle);
      const before = await topFile(page);
      await expect(page.locator('.wlx-tile-spacer:not([hidden])')).toHaveCount(2);
      await scrollTo(page, 1e6);
      await scrollTo(page, middle);
      const after = await topFile(page);
      expect(after.id, 'the same file at the top').toBe(before.id);
      expect(Math.abs(after.top - before.top), 'where it was').toBeLessThanOrEqual(1);
      // its number its place in the list: the tiles before it, shown or not
      expect(before.n).toBeGreaterThan(1);
      // the address following the top file, as without the windowing
      await expect(page).toHaveURL(new RegExp(`#top-${before.id}$`));

      // the list and its items as axe reads them: no list without its items, no item outside a list
      const results = await new AxeBuilder({ page }).include('.wlx-tiles').withRules(['list', 'listitem', 'aria-required-children', 'aria-required-parent', 'aria-allowed-attr']).analyze();
      expect(results.violations.map((v) => v.id)).toEqual([]);
    });
  });

  test('Tab and Shift+Tab go file by file across the rows taken off the page', { tag: '@J-41' }, async ({ page, fixture, diagnostics, browserName }) => {
    allowFirefoxLeavingGallery(diagnostics, browserName);
    await windowed(page, fixture, async (juror) => {
      await page.setViewportSize({ width: 1280, height: 400 });
      await page.goto(`${galleryPath(fixture.roundBinaryId, juror.id)}?n=24`);
      await loadTo(page, 144);
      await scrollTo(page, 0);
      // the last file on the page, the rows after it off it
      const lastShown = await page.locator('.wlx-tile[data-page-id]').last().getAttribute('aria-posinset');
      const start = Number(lastShown) - 4;
      await page.locator(`.wlx-tile[aria-posinset="${start}"] a.wlx-tile-link`).focus();
      /** Presses `key` until the focus is in file `target`, each press's file noted: every file in turn, none twice. */
      async function walk(key, target) {
        const seen = [];
        for (let i = 0; i < 400; i++) {
          await page.keyboard.press(key);
          const n = await page.evaluate(() => Number(document.activeElement.closest('.wlx-tile')?.getAttribute('aria-posinset') || 0));
          if (n && seen[seen.length - 1] !== n) seen.push(n);
          if (n === target) break;
        }
        return seen;
      }
      // the walk's order across the gap; which part brings the rows back first differs: in Chromium the keydown
      // handler, in Firefox the frame's update may already have (tile-window.test.js's Tab tests are the keydown
      // handler's proof)
      const forward = await walk('Tab', start + 40);
      const expected = Array.from({ length: 40 }, (_, i) => start + 1 + i);
      expect(forward, 'Tab: each file in the list\'s order, across the gap').toEqual(expected);
      const back = await walk('Shift+Tab', start);
      expect(back, 'Shift+Tab likewise').toEqual([...expected].reverse().slice(1).concat([start]));
    });
  });

  test('Tab after a click on a file\'s caption goes on from there, not to the list\'s first or last file', { tag: '@J-41' }, async ({ page, fixture, diagnostics, browserName }) => {
    allowFirefoxLeavingGallery(diagnostics, browserName);
    await windowed(page, fixture, async (juror) => {
      await page.setViewportSize({ width: 1280, height: 600 });
      // the organizer's list by rate of all the jurors' votes: each file with its caption (snippets/tileRankLine)
      await page.goto(`/byrate/round/${fixture.roundRatingId}/user/0/page/1?n=24`);
      await loadTo(page, 144);
      await scrollTo(page, Math.round(await page.evaluate(() => document.documentElement.scrollHeight / 2)));
      await expect(page.locator('.wlx-tile-spacer:not([hidden])')).toHaveCount(2);
      /** A click on a spot of a file in the window that takes no focus (its caption, not in a link or a
        * button: the focus to the body, the browser's Tab starting there), then `key`: the file clicked, the file
        * focused and how far the window moved. */
      async function clickThen(key) {
        const spot = await page.evaluate(() => {
          const focusable = 'a[href], button, input, select, textarea, [tabindex]';
          for (const tile of document.querySelectorAll('.wlx-tiles .wlx-tile[data-page-id]')) {
            for (const el of tile.querySelectorAll('*')) {
              const r = el.getBoundingClientRect();
              const holder = el.closest(focusable);
              if (r.width < 6 || r.height < 6 || r.top < innerHeight / 4 || r.bottom > innerHeight || (holder && tile.contains(holder)) || el.querySelector(focusable)) continue;
              const x = r.left + r.width / 2;
              const y = r.top + r.height / 2;
              if (document.elementFromPoint(x, y) !== el) continue;
              return { x, y, n: Number(tile.getAttribute('aria-posinset')) };
            }
          }
          return null;
        });
        expect(spot, 'a spot of a file that takes no focus').not.toBeNull();
        await page.mouse.click(spot.x, spot.y);
        const y = await page.evaluate(() => Math.round(scrollY));
        await page.keyboard.press(key);
        await frames(page);
        const at = await page.evaluate(() => ({
          n: Number(document.activeElement.closest('.wlx-tile')?.getAttribute('aria-posinset') || 0), y: Math.round(scrollY) }));
        return { clicked: spot.n, focused: at.n, moved: Math.abs(at.y - y) };
      }
      // from the caption, Tab goes to what follows it: in its file or the next; Shift+Tab to its file's link
      const tab = await clickThen('Tab');
      expect(tab.focused, 'Tab: on from the file clicked').toBeGreaterThanOrEqual(tab.clicked);
      expect(tab.focused, 'Tab: on from the file clicked').toBeLessThanOrEqual(tab.clicked + 1);
      expect(tab.moved, 'Tab: the window where it was').toBeLessThan(300);
      const back = await clickThen('Shift+Tab');
      expect(back.focused, 'Shift+Tab: back from the file clicked').toBeLessThanOrEqual(back.clicked);
      expect(back.focused, 'Shift+Tab: back from the file clicked').toBeGreaterThanOrEqual(back.clicked - 1);
      expect(back.moved, 'Shift+Tab: the window where it was').toBeLessThan(300);
    });
  });

  test('Back from a file\'s large view comes to it, marked (the mark off a file taken out: file-anchor.test.js)', { tag: '@J-41' }, async ({ page, fixture, diagnostics, browserName }) => {
    allowFirefoxLeavingGallery(diagnostics, browserName);
    await windowed(page, fixture, async (juror) => {
      await page.setViewportSize({ width: 1280, height: 600 });
      await page.goto(`${galleryPath(fixture.roundBinaryId, juror.id)}?n=24`);
      await loadTo(page, 120);
      await scrollTo(page, Math.round(await page.evaluate(() => document.documentElement.scrollHeight / 2)));
      const { id } = await topFile(page);
      const tile = page.locator(`.wlx-tile[data-page-id="${id}"]`);
      await tile.evaluate((el) => el.scrollIntoView({ block: 'center', behavior: 'instant' }));
      await tile.locator('a.wlx-tile-link').click({ position: { x: 10, y: 10 } });
      await page.waitForURL(/\/large\//);
      await page.goBack();
      await page.waitForURL(new RegExp(`#file-${id}$`));
      await expect(tile).toBeInViewport();
      await expect(tile).toHaveClass(/\bwlx-last-viewed\b/);
    });
  });

  test('with Show earlier files, adds the earlier files above, counted with the rows taken off the page', { tag: '@J-41' }, async ({ page, fixture, diagnostics, browserName }) => {
    allowFirefoxLeavingGallery(diagnostics, browserName);
    await windowed(page, fixture, async (juror) => {
      await page.setViewportSize({ width: 1280, height: 600 });
      // page 5 of 24: the list opened in the middle, its later batches loaded, so rows below are off the page
      await page.goto(`${galleryPath(fixture.roundBinaryId, juror.id, 5)}?n=24`);
      const control = page.getByRole('link', { name: 'Show earlier files' });
      await expect(control).toBeVisible();
      const [first] = await range(page);
      expect(first).toBe(97);
      const loaded = await loadTo(page, 96 + 144);
      await scrollTo(page, 0);
      await expect(page.locator('.wlx-tile-spacer:not([hidden])')).toHaveCount(1);
      const top = await page.locator('.wlx-tile[data-page-id]').first().getAttribute('data-page-id');
      const topBefore = await page.locator(`.wlx-tile[data-page-id="${top}"]`).evaluate((el) => el.getBoundingClientRect().top);
      await control.evaluate((el) => el.blur());
      await control.click();
      await expect(page.locator('.wlx-tile-status')).toHaveText('24 earlier files shown');
      // every file loaded counted, the 24 added and those off the page
      expect(await range(page)).toEqual([73, loaded, (await range(page))[2]]);
      await expect(page.locator('.wlx-tile[data-page-id]').first()).toHaveAttribute('aria-posinset', '73');
      await expect(page.locator(`.wlx-tile[data-page-id="${top}"]`)).toHaveAttribute('aria-posinset', '97');
      const topAfter = await page.locator(`.wlx-tile[data-page-id="${top}"]`).evaluate((el) => el.getBoundingClientRect().top);
      expect(Math.abs(topAfter - topBefore), 'the file that was first where it was').toBeLessThanOrEqual(1);
      // the rows far below off the page again
      await frames(page);
      await expect(page.locator('.wlx-tile-spacer:not([hidden])')).toHaveCount(1);
    }, { showEarlier: true });
  });

  test('a resize and back keeps the file at the window\'s top', { tag: '@J-41' }, async ({ page, fixture, diagnostics, browserName }) => {
    allowFirefoxLeavingGallery(diagnostics, browserName);
    await windowed(page, fixture, async (juror) => {
      await page.setViewportSize({ width: 1280, height: 600 });
      await page.goto(`${galleryPath(fixture.roundBinaryId, juror.id)}?n=24`);
      await loadTo(page, 168);
      await scrollTo(page, Math.round(await page.evaluate(() => document.documentElement.scrollHeight / 2)));
      const before = await topFile(page);
      // where that file is below the sticky bar (whose height may change with the width), and whether it is in the
      // window's top row (the rows break anew at another width: it may then stand after others in its row)
      const placeOf = (id) => page.evaluate((pageId) => {
        const room = parseFloat(getComputedStyle(document.documentElement).scrollPaddingTop) || 0;
        const tile = document.querySelector(`.wlx-tiles .wlx-tile[data-page-id="${pageId}"]`);
        const r = tile && tile.getBoundingClientRect();
        return r && { below: Math.round(r.top - room), topRow: r.bottom > room + 1 && r.top <= room + 1 };
      }, id);
      const was = await placeOf(before.id);
      await page.setViewportSize({ width: 1000, height: 600 });
      await frames(page);
      await frames(page);
      const narrow = await placeOf(before.id);
      await page.setViewportSize({ width: 1280, height: 600 });
      await frames(page);
      await frames(page);
      const after = await topFile(page);
      expect(narrow, 'narrower: the file still on the page').not.toBeNull();
      expect(narrow.topRow, 'narrower: the file in the window\'s top row').toBe(true);
      expect(Math.abs(narrow.below - was.below), 'narrower: as far below the bar as before').toBeLessThanOrEqual(2);
      expect(after.id, 'back: the same file at the top').toBe(before.id);
      expect(Math.abs(after.top - before.top)).toBeLessThanOrEqual(2);
    });
  });

  test('with the trial off, no windowing: every file on the page, no spacer, no script', { tag: '@J-41' }, async ({ page, fixture, diagnostics, browserName }) => {
    allowFirefoxLeavingGallery(diagnostics, browserName);
    await windowed(page, fixture, async (juror) => {
      await page.setViewportSize({ width: 1280, height: 600 });
      await page.goto(`${galleryPath(fixture.roundBinaryId, juror.id)}?n=24`);
      await expect(page.locator('script[src*="tile-window"]')).toHaveCount(0);
      await expect(page.locator('.wlx-tile-more[data-window]')).toHaveCount(0);
      const loaded = await loadTo(page, 120);
      await scrollTo(page, 0);
      expect(await shownTiles(page)).toBe(loaded);
      await expect(page.locator('.wlx-tile-spacer')).toHaveCount(0);
      await expect(page.locator('.wlx-tiles[role]')).toHaveCount(0);
      await expect(page.locator('[aria-posinset]')).toHaveCount(0);
    }, { on: false });
  });
});
