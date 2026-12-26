// The shared gallery tile on the rated round's by-rate lists (snippets/galleryTile, main.css .wlx-tiles; the
// own-gallery plan §3.2–§3.4, step G-1b): what only an engine's layout and srcset choice show.
//   - Justified rows: the images of a row are one height, from 200 px up to 247 px; a short row (three files left
//     on the page) keeps 200 px and is not stretched to the page's width.
//   - The caption: never clipped, and a tile at least as wide as its caption's least width, a narrow portrait's
//     image centred in it at the width the row gives it, the page's grey beside it.
//   - Sharp, never enlarged: at DPR 1 and 2 each image takes the narrowest candidate whose width reaches its `sizes`
//     times the DPR, else its widest (Chromium 156 and Firefox 157 alike, the plan's §9.5), this server's proxy
//     URLs only, the widest perhaps the file itself through the proxy at its own width; the contest is in the legacy
//     scheme (the fixture's), whose widths sit at 1x, 1.5x and 2x.
//   - A file lower than the tallest row (wlx-tile-small) is shown at most at its own size, inside its box.
//   - A thumbnail that fails (here a 404 from the proxy) keeps its box, grey (gallery-tiles.js), its alt still the
//     link's name.
// Read-only: the organizer's list of all the jurors' votes and the juror's own list, no vote cast. The fixture's
// thumbnails are the guard's placeholder, so `currentSrc` says what was chosen, not what a photo looks like.
import { test, expect } from '../lib/fixtures.js';
import { galleryPath } from '../lib/actions.js';

const byRate = (round, user, page = 1) => `/byrate/round/${round}/user/${user}/page/${page}`;

/** The page's tiles: their boxes, their images' and captions' boxes, and their images' srcset facts. */
const tilesOf = (page) => page.evaluate(() => [...document.querySelectorAll('.wlx-tile')].map((tile) => {
  const img = tile.querySelector('.wlx-tile-link img');
  const caption = tile.querySelector('.rank-line');
  const t = tile.getBoundingClientRect();
  const i = img.getBoundingClientRect();
  const candidates = (img.getAttribute('srcset') || '').split(',').map((s) => s.trim()).filter(Boolean)
    .map((s) => { const [url, w] = s.split(/\s+/); return { url: new URL(url, location.href).href, w: parseInt(w, 10) }; });
  return {
    pageId: tile.dataset.pageId,
    tile: { left: t.left, right: t.right, top: t.top, width: t.width },
    img: { left: i.left, right: i.right, top: i.top, width: i.width, height: i.height },
    captionMin: parseFloat(getComputedStyle(tile).getPropertyValue('--wlx-caption-min')) *
      parseFloat(getComputedStyle(document.documentElement).fontSize) || 0,
    captionClipped: caption ? caption.scrollWidth > caption.clientWidth + 1 : false,
    sizes: parseInt(img.getAttribute('sizes'), 10) || null,
    candidates,
    currentSrc: img.currentSrc,
    complete: img.complete,
  };
}));

/** The tiles grouped in rows, by their tops. */
function rowsOf(tiles) {
  const rows = [];
  for (const t of [...tiles].sort((a, b) => a.tile.top - b.tile.top)) {
    const row = rows[rows.length - 1];
    if (row && Math.abs(row[0].tile.top - t.tile.top) < 2) row.push(t);
    else rows.push([t]);
  }
  return rows;
}

/** The page loaded, its lazy thumbnails too (scrolled to its end and back), each image settled. */
async function settled(page) {
  await page.waitForLoadState('load');
  await page.evaluate(() => window.scrollTo(0, document.documentElement.scrollHeight));
  await expect.poll(async () => (await tilesOf(page)).every((t) => t.complete), { timeout: 30_000 }).toBe(true);
  await page.evaluate(() => window.scrollTo(0, 0));
  await expect.poll(async () => (await tilesOf(page)).every((t) => t.complete), { timeout: 30_000 }).toBe(true);
}

test.describe('the organizer\'s by-rate list of all the jurors\' votes', () => {
  test.use({ role: 'admin', viewport: { width: 1440, height: 900 } });

  test('lays the tiles out in justified rows of one height, a short row kept short, no caption clipped',
    { tag: ['@O-02'] }, async ({ page, fixture }) => {
      await page.goto(byRate(fixture.roundRatingId, 0));
      await settled(page);
      const tiles = await tilesOf(page);
      expect(tiles.length).toBeGreaterThan(5);
      const rows = rowsOf(tiles);
      for (const [n, row] of rows.entries()) {
        const heights = row.map((t) => t.img.height);
        expect(Math.max(...heights) - Math.min(...heights), `row ${n}: one height`).toBeLessThanOrEqual(1.5);
        expect(heights[0], `row ${n}: 200 to 247 px high`).toBeGreaterThanOrEqual(199);
        expect(heights[0], `row ${n}: 200 to 247 px high`).toBeLessThanOrEqual(248);
      }
      for (const t of tiles) {
        expect(t.captionClipped, `${t.pageId}: caption not clipped`).toBe(false);
        expect(t.tile.width + 0.5, `${t.pageId}: at least the caption's least width`).toBeGreaterThanOrEqual(t.captionMin);
        // centred: as much room on its left as on its right
        expect(Math.abs((t.img.left - t.tile.left) - (t.tile.right - t.img.right)), `${t.pageId}: centred`)
          .toBeLessThanOrEqual(1.5);
      }

      // three files left: one row, 200 px high, not stretched to the page's width
      await page.evaluate(() => [...document.querySelectorAll('.wlx-tile')].slice(3).forEach((t) => t.remove()));
      const three = await tilesOf(page);
      expect(rowsOf(three)).toHaveLength(1);
      for (const t of three) expect(Math.round(t.img.height)).toBe(200);
      const width = await page.locator('.wlx-tiles').evaluate((el) => el.getBoundingClientRect().width);
      expect(three[2].tile.right - three[0].tile.left).toBeLessThan(width * 0.9);
    });

  test('widens a narrow portrait\'s tile to its caption, the image centred at its own width',
    { tag: ['@O-02'] }, async ({ page, fixture }) => {
      await page.goto(byRate(fixture.roundRatingId, 0));
      await settled(page);
      const tiles = await tilesOf(page);
      const widened = tiles.filter((t) => t.captionMin > t.img.width + 1);
      test.skip(widened.length === 0, 'no tile on the page is narrower than its caption');
      for (const t of widened) {
        expect(t.tile.width + 0.5, `${t.pageId}: as wide as its caption needs`).toBeGreaterThanOrEqual(t.captionMin);
        expect(t.img.width, `${t.pageId}: the image not widened`).toBeLessThan(t.tile.width - 1);
      }
    });

  test('keeps a failed thumbnail\'s box, grey', { tag: ['@J-18'] }, async ({ page, fixture, diagnostics }) => {
    diagnostics.allow(/^HTTP 404: \/wikipedia\/commons\/thumb\//);
    diagnostics.allow(/^console error: Failed to load resource: the server responded with a status of 404\b/);
    let first = null;
    await page.route('**/wikipedia/commons/thumb/**', (route) => {
      const path = new URL(route.request().url()).pathname;
      const dir = path.slice(0, path.lastIndexOf('/'));
      if (first === null) first = dir;
      return dir === first ? route.fulfill({ status: 404, body: '' }) : route.fallback();
    });
    await page.goto(byRate(fixture.roundRatingId, 0));
    const failed = page.locator('.wlx-tile-link.wlx-thumb-failed');
    await expect(failed).toHaveCount(1);
    const box = await failed.locator('img').boundingBox();
    expect(box.height).toBeGreaterThanOrEqual(199);
    expect(box.width).toBeGreaterThan(30);
    const look = await failed.evaluate((el) => ({
      background: getComputedStyle(el).backgroundColor, image: getComputedStyle(el.querySelector('img')).opacity,
      alt: el.querySelector('img').alt,
    }));
    expect(look.image).toBe('0');
    expect(look.background).not.toBe('rgba(0, 0, 0, 0)');
    // transparent, not hidden: its alt still names the link for screen readers
    expect(look.alt).not.toBe('');
    await expect(failed).toHaveAccessibleName(look.alt);
  });

  test('keeps each chip under a tile at its own width, the comments link\'s focus ring inside it',
    { tag: ['@O-02'] }, async ({ page, fixture }) => {
      // the binary round's tally chips; a comments link (snippets.commentChip) added where the fixture's files have
      // no comments
      await page.goto(byRate(fixture.roundBinaryId, 0));
      const chips = page.locator('.wlx-tile .wlx-tile-chips > .wlx-chip');
      await expect(chips.first()).toBeVisible();
      const shrink = await chips.evaluateAll((els) => els.map((el) => getComputedStyle(el).flexShrink));
      expect(new Set(shrink), 'no chip shrinks').toEqual(new Set(['0']));
      const links = page.locator('.wlx-tile .wlx-tile-chips > a.wlx-chip');
      if (await links.count() === 0) {
        await page.locator('.wlx-tile .wlx-tile-chips').first().evaluate((row) => {
          const a = document.createElement('a');
          a.className = 'badge wlx-chip wlx-chip-comments';
          a.href = '#comments';
          a.textContent = '1';
          row.append(a);
        });
      }
      const link = links.first();
      await link.focus();
      const ring = await link.evaluate((el) => ({ visible: el.matches(':focus-visible'), offset: getComputedStyle(el).outlineOffset }));
      expect(ring).toEqual({ visible: true, offset: '-2px' });
    });

  test('shows a file lower than the tallest row at most at its own size, in a row that would enlarge it',
    { tag: ['@O-02'] }, async ({ page, fixture }) => {
      await page.goto(byRate(fixture.roundRatingId, 0));
      await settled(page);
      // a small file's tile (views.TileImage.tile: less than 247 px high), as the server draws it, at the head of
      // the first row: its image the narrowest thumbnail of the page's first file, without srcset, so its own size
      // is that thumbnail's, and a wide ratio (4.00), so that its box, as high as the row, is wider than that
      await page.evaluate(() => {
        const first = document.querySelector('.wlx-tile');
        const tile = first.cloneNode(true);
        tile.className = 'wlx-tile wlx-r-400 wlx-tile-small wlx-cap-0';
        tile.dataset.pageId = 'small';
        const copy = tile.querySelector('img');
        const narrowest = copy.getAttribute('srcset').split(',')[0].trim().split(/\s+/)[0];
        copy.removeAttribute('srcset');
        copy.removeAttribute('sizes');
        copy.removeAttribute('loading');
        copy.src = narrowest;
        first.before(tile);
      });
      const small = page.locator('.wlx-tile[data-page-id="small"]');
      await expect.poll(() => small.locator('img').evaluate((i) => i.complete && i.naturalWidth > 0)).toBe(true);
      const own = { width: await small.locator('img').evaluate((i) => i.naturalWidth) };
      const [link, img] = [await small.locator('.wlx-tile-link').boundingBox(), await small.locator('img').boundingBox()];
      // the image's box is its link's, wider than the file here (a full row), so the picture in it is enlarged
      // unless it is only scaled down (object-fit: scale-down, its size min(1, box / file) of the file's)
      expect(link.width, 'a box wider than the file: the case').toBeGreaterThan(own.width);
      expect(img.width, 'the box').toBeLessThanOrEqual(link.width + 0.5);
      expect(img.height, 'the box').toBeLessThanOrEqual(link.height + 0.5);
      const fit = await small.locator('img').evaluate((i) => getComputedStyle(i).objectFit);
      expect(fit, 'scaled down only, never up').toBe('scale-down');
    });
});

for (const dpr of [1, 2]) {
  test.describe(`the juror's own by-rate list at DPR ${dpr}`, () => {
    test.use({ role: 'juror', viewport: { width: 1440, height: 900 }, deviceScaleFactor: dpr });

    test(`takes the narrowest proxy thumbnail at least ${dpr}x its shown width, else the widest`,
      { tag: ['@J-17'] }, async ({ page, fixture }) => {
        await page.goto(byRate(fixture.roundRatingId, fixture.accounts.juror.id));
        await settled(page);
        const tiles = (await tilesOf(page)).filter((t) => t.candidates.length);
        expect(tiles.length).toBeGreaterThan(5);
        const origin = new URL(page.url()).origin;
        for (const t of tiles) {
          // this server's proxy URLs only, never Wikimedia's: the widest perhaps the file itself (a file a DPR 2
          // screen would otherwise enlarge a thumbnail of, Global.ownCandidate), through the proxy at its own width
          for (const c of t.candidates) {
            expect(c.url.startsWith(`${origin}/wikipedia/commons/thumb/`), `${t.pageId}: ${c.url} through the proxy`)
              .toBe(true);
          }
          expect(t.currentSrc.startsWith(`${origin}/`), `${t.pageId}: its image from this server`).toBe(true);
          const want = t.candidates.find((c) => c.w >= t.sizes * dpr) || t.candidates[t.candidates.length - 1];
          expect(t.currentSrc, `${t.pageId}: sizes ${t.sizes} at DPR ${dpr}`).toBe(want.url);
          // never shown wider than its sizes
          expect(t.img.width).toBeLessThanOrEqual(t.sizes + 1);
        }
      });
  });
}

// The contest's files and a round's Matching files on the shared tile (the own-gallery plan's G-2): no votes, no tally,
// no caption (votes = none), Unite Gallery gone from these pages; their marks (deleted, conflict) are below.
test.describe('the contest files and Matching files', () => {
  test.use({ role: 'admin', viewport: { width: 1440, height: 900 } });

  const pages = [
    ['the contest files', (f) => `/contest/${f.contestId}/files`],
    ['Matching files', (f) => `/admin/rounds/${f.roundBinaryId}/files`],
  ];
  for (const [name, path] of pages) {
    test(`${name}: the shared tiles in rows of one height, without Unite Gallery, the link opening the large view by Enter`,
      { tag: ['@O-02'] }, async ({ page, fixture }) => {
        await page.goto(path(fixture));
        await settled(page);
        await expect(page.locator('#gallery')).toHaveCount(0);
        expect(await page.evaluate(() => Boolean(window.jQuery && window.jQuery.fn.unitegallery)), 'no unitegallery')
          .toBe(false);
        const tiles = await tilesOf(page);
        expect(tiles.length).toBeGreaterThan(5);
        for (const [n, row] of rowsOf(tiles).entries()) {
          const heights = row.map((t) => t.img.height);
          expect(Math.max(...heights) - Math.min(...heights), `row ${n}: one height`).toBeLessThanOrEqual(1.5);
          expect(heights[0], `row ${n}: 200 to 247 px high`).toBeGreaterThanOrEqual(199);
          expect(heights[0], `row ${n}: 200 to 247 px high`).toBeLessThanOrEqual(248);
        }
        // votes = none: no buttons, stars or caption
        await expect(page.locator('.wlx-tile button, .wlx-tile .rank-line, .wlx-tile .wlx-byrate-stars')).toHaveCount(0);
        const link = page.locator('.wlx-tile a.wlx-tile-link').first();
        const href = await link.getAttribute('href');
        await link.focus();
        await page.keyboard.press('Enter');
        await expect(page).toHaveURL((url) => url.pathname + url.search === href);
        await expect(page.locator('#large_image')).toHaveCount(1);
      });
  }
});

// A binary round's gallery on the shared tile (snippets/tileOverlay, main.css .wlx-tile-over; the own-gallery plan's
// G-3): the juror's own ✓ and ✗ and the chips lie on the image, the chips on one line in the tile's width (the least
// width views.TileOptions.overlayClass gives a tile), whatever the order (a vote's time is the widest chip) and
// whoever views (the organizer: all the jurors' tally).
test.describe('a binary round\'s gallery', () => {
  test.use({ viewport: { width: 1440, height: 900 } });

  /** Each tile's image, its chips and its ✓ and ✗ (shown or not), as boxes. */
  const overlaysOf = (page) => page.evaluate(() => [...document.querySelectorAll('#gallery-tiles > .wlx-tile')].map((tile) => {
    const box = (el) => { const r = el.getBoundingClientRect(); return { left: r.left, right: r.right, top: r.top, bottom: r.bottom }; };
    return {
      pageId: tile.dataset.pageId,
      tile: box(tile),
      img: box(tile.querySelector('.wlx-tile-link img')),
      chips: [...tile.querySelectorAll('.wlx-tile-chips > .wlx-chip')].map(box),
      buttons: [...tile.querySelectorAll('.wlx-tile-votes > button')].map(box),
    };
  }));

  const views = [
    ['the juror\'s own, by file', 'juror', (f, juror) => galleryPath(f.roundBinaryId, juror)],
    ['the juror\'s own, by the latest vote', 'juror', (f, juror) => `${galleryPath(f.roundBinaryId, juror)}?sort=latest-vote`],
    ['all the jurors\' tally, the organizer\'s', 'organizer', (f) => galleryPath(f.roundBinaryId, 0)],
  ];
  for (const [name, role, path] of views) {
    test(`${name}: rows of one height without Unite Gallery, the chips on one line on the image, the ✓ and ✗ on it`,
      { tag: ['@J-16', '@O-02'] }, async ({ contextAs, fixture }) => {
        const context = await contextAs(role);
        const page = await context.newPage();
        await page.goto(path(fixture, fixture.accounts.juror.id));
        await settled(page);
        await expect(page.locator('#gallery')).toHaveCount(0);
        expect(await page.evaluate(() => Boolean(window.jQuery && window.jQuery.fn.unitegallery)), 'no unitegallery')
          .toBe(false);
        for (const [n, row] of rowsOf(await tilesOf(page)).entries()) {
          const heights = row.map((t) => t.img.height);
          expect(Math.max(...heights) - Math.min(...heights), `row ${n}: one height`).toBeLessThanOrEqual(1.5);
        }
        const tiles = await overlaysOf(page);
        expect(tiles.length).toBeGreaterThan(5);
        if (role === 'organizer') expect(tiles.every((t) => t.chips.length > 0), 'a tally on every tile').toBe(true);
        else expect(tiles.every((t) => t.buttons.length === 2), 'the ✓ and ✗ on every tile').toBe(true);
        for (const t of tiles) {
          if (t.chips.length) {
            const tops = t.chips.map((c) => c.top);
            expect(Math.max(...tops) - Math.min(...tops), `${t.pageId}: its chips on one line`).toBeLessThanOrEqual(1);
            expect(Math.max(...t.chips.map((c) => c.right)), `${t.pageId}: the chips in the tile`)
              .toBeLessThanOrEqual(t.tile.right + 0.5);
            expect(Math.max(...t.chips.map((c) => c.bottom)), `${t.pageId}: the chips on the image`)
              .toBeLessThanOrEqual(t.img.bottom + 0.5);
          }
          for (const b of t.buttons) {
            expect(b.left >= t.tile.left - 0.5 && b.right <= t.tile.right + 0.5 && b.top >= t.img.top &&
              b.bottom <= t.img.bottom, `${t.pageId}: the ✓ and ✗ in the tile, on the image`).toBe(true);
          }
        }
        await context.close();
      });
  }
});

// The server's own marks on the contest files page (snippets/galleryTile, main.css .wlx-tile-marks): a contest of the
// fixture's own (UiShotsServer marksContest) whose 4:3 photo, narrow portrait (wlx-r-030) and video are deleted on
// Commons and whose fourth file is a board member's, a conflict of interest. Root opens it.
test.describe('the contest files page\'s marks', () => {
  test.use({ role: 'root', viewport: { width: 1440, height: 900 } });

  const box = (locator) => locator.evaluate((el) => {
    const r = el.getBoundingClientRect();
    return { left: r.left, right: r.right, top: r.top, bottom: r.bottom, width: r.width, height: r.height };
  });

  test('names a conflict of interest\'s person and role once to screen readers, and under the image to the eye',
    { tag: ['@O-02'] }, async ({ page, fixture }) => {
      test.skip(!fixture.marksContest, 'the fixture\'s marks contest (not in the guides\' screenshot mode)');
      const { contestId, pageIds } = fixture.marksContest;
      await page.goto(`/contest/${contestId}/files?coi=true`);
      await settled(page);
      const tile = page.locator(`.wlx-tile[data-page-id="${pageIds[3]}"]`);
      const link = tile.locator('.wlx-tile-link');
      const who = 'Marks tour board — Board';
      // in the name, and not again as its description (no title)
      await expect(link).toHaveAccessibleName(new RegExp(`, A conflict of interest: ${who}$`));
      await expect(link).not.toHaveAttribute('title', /./);
      await expect(link).toHaveAccessibleDescription('');
      const seen = tile.locator('.wlx-tile-coi');
      await expect(seen).toBeVisible();
      await expect(seen).toHaveText(who);
      // under the image, inside the tile, the image the row's height
      const [t, l, c] = [await box(tile), await box(link), await box(seen)];
      expect(c.top, 'under the image').toBeGreaterThanOrEqual(l.bottom - 0.5);
      expect(c.bottom, 'inside the tile').toBeLessThanOrEqual(t.bottom + 0.5);
      expect(l.height, 'the image the row\'s height').toBeGreaterThanOrEqual(199);
    });

  test('frames each file deleted on Commons, its two links inside its tile, never above it, over a video\'s mark, each tappable',
    { tag: ['@O-02'] }, async ({ page, fixture }) => {
      test.skip(!fixture.marksContest, 'the fixture\'s marks contest (not in the guides\' screenshot mode)');
      const { contestId, pageIds } = fixture.marksContest;
      await page.goto(`/contest/${contestId}/files`);
      await settled(page);
      const [photo, narrow, video] = pageIds.slice(0, 3).map((id) => page.locator(`.wlx-tile[data-page-id="${id}"]`));
      await expect(narrow).toHaveClass(/\bwlx-r-030\b/);
      await expect(video.locator('.wlx-video-mark')).toHaveCount(1);
      for (const [name, tile] of [['the photo', photo], ['the narrow portrait', narrow], ['the video', video]]) {
        const link = tile.locator('.wlx-tile-link');
        const frame = await link.evaluate((el) => getComputedStyle(el, '::before').borderTopWidth);
        expect(frame, `${name}: the red frame`).toBe('3px');
        const [t, l] = [await box(tile), await box(link)];
        expect(Math.abs(l.top - t.top), `${name}: the image at the tile's top`).toBeLessThanOrEqual(0.5);
        const marks = tile.locator('.wlx-tile-marks > a');
        await expect(marks).toHaveCount(2);
        // the server's text, its last word and the external mark kept together
        await expect(marks.nth(0)).toContainText('Deleted on Commons');
        await expect(marks.nth(1)).toContainText('Request undeletion');
        for (const mark of await marks.all()) {
          await expect(mark.locator('.wlx-ext-nowrap .wlx-ext-mark')).toHaveCount(1);
          const m = await box(mark);
          expect(m.height, `${name}: tappable`).toBeGreaterThanOrEqual(24);
          expect(m.top, `${name}: inside the tile, not in the row above`).toBeGreaterThanOrEqual(t.top - 0.5);
          expect(m.bottom, `${name}: inside the tile`).toBeLessThanOrEqual(t.bottom + 0.5);
          expect(m.left, `${name}: inside the tile`).toBeGreaterThanOrEqual(t.left - 0.5);
          expect(m.right, `${name}: inside the tile`).toBeLessThanOrEqual(t.right + 0.5);
          expect(await mark.evaluate((el) => el.scrollWidth <= el.clientWidth + 1), `${name}: wrapped, not cut`)
            .toBe(true);
          expect(await mark.evaluate((el) => getComputedStyle(el).backgroundColor),
            `${name}: on a background of its own, not the image`).not.toMatch(/^(transparent|rgba\(0, 0, 0, 0\))$/);
          // what a tap on its middle reaches: the mark, never the video mark or the image over it
          expect(await mark.evaluate((el) => {
            const r = el.getBoundingClientRect();
            return el.contains(document.elementFromPoint(r.left + r.width / 2, r.top + r.height / 2));
          }), `${name}: on top where it lies`).toBe(true);
        }
      }
      // a wide file's marks on its image's lower edge, inside the image
      const [pl, pm] = [await box(photo.locator('.wlx-tile-link')), await box(photo.locator('.wlx-tile-marks'))];
      expect(pm.bottom, 'the photo: on the image').toBeLessThanOrEqual(pl.bottom + 0.5);
      expect(pm.top, 'the photo: on the image').toBeGreaterThanOrEqual(pl.top - 0.5);
      // Tab: the tile's link, its badge, then the undeletion link
      await photo.locator('.wlx-tile-link').focus();
      await page.keyboard.press('Tab');
      await expect(photo.locator('.wlx-deleted-label')).toBeFocused();
      await page.keyboard.press('Tab');
      await expect(photo.locator('.wlx-undelete-link')).toBeFocused();
    });
});
