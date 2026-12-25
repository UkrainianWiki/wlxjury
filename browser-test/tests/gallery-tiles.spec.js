// The shared gallery tile on the rated round's by-rate lists (snippets/galleryTile, main.css .wlx-tiles; the
// own-gallery plan §3.2–§3.4, step G-1b): what only an engine's layout and srcset choice show.
//   - Justified rows: the images of a row are one height, from 200 px up to 247 px; a short row (three files left
//     on the page) keeps 200 px and is not stretched to the page's width.
//   - The caption: never clipped, and a tile at least as wide as its caption's least width, a narrow portrait's
//     image centred in it at the width the row gives it, the page's grey beside it.
//   - Sharp, never enlarged: at DPR 1 and 2 each image takes the narrowest candidate whose width reaches its `sizes`
//     times the DPR, else its widest (Chromium 156 and Firefox 157 alike, the plan's §9.5), this server's proxy
//     URLs, the widest perhaps the file itself; the contest is in the legacy scheme (the fixture's), whose widths
//     sit at 1x, 1.5x and 2x.
//   - A file lower than the tallest row (wlx-tile-small) is shown at most at its own size, inside its box.
//   - A thumbnail that fails (here a 404 from the proxy) keeps its box, grey (gallery-tiles.js), its alt still the
//     link's name.
// Read-only: the organizer's list of all the jurors' votes and the juror's own list, no vote cast. The fixture's
// thumbnails are the guard's placeholder, so `currentSrc` says what was chosen, not what a photo looks like.
import { test, expect } from '../lib/fixtures.js';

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
          // this server's thumbnails, the widest perhaps the file itself (a file a DPR 2 screen would otherwise
          // enlarge a thumbnail of, Global.ownCandidate), wider than each of them
          for (const [n, c] of t.candidates.entries()) {
            const own = n === t.candidates.length - 1 && n > 0 && c.url.startsWith('https://upload.wikimedia.org/') &&
              !c.url.includes('/thumb/');
            expect(own || c.url.startsWith(`${origin}/wikipedia/commons/thumb/`), `${t.pageId}: proxy, or the file itself`)
              .toBe(true);
          }
          const want = t.candidates.find((c) => c.w >= t.sizes * dpr) || t.candidates[t.candidates.length - 1];
          expect(t.currentSrc, `${t.pageId}: sizes ${t.sizes} at DPR ${dpr}`).toBe(want.url);
          // never shown wider than its sizes
          expect(t.img.width).toBeLessThanOrEqual(t.sizes + 1);
        }
      });
  });
}
