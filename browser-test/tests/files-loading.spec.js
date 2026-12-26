// Continuous loading of the contest's files and of a round's Matching files (the own-gallery plan §3.6, G-5, Q22): the
// next files' tiles added as the list's end comes near, by the page's offset; at the cap of 480 tiles the link,
// "Continue with the next files", opens them as a page of their own; Back from a file's large view comes to it, marked.
// In the fixture's contest of its own with 520 files (lib/server.js filesBatches), as this engine's admin of it, who
// chooses Continuous in a session of their own; Pages again at the end.
import { test, expect } from '../lib/fixtures.js';
import { signIn, switchShowEarlier } from '../lib/actions.js';

test.describe('continuous loading of the contest\'s files and Matching files', () => {
  test.use({ viewport: { width: 1440, height: 900 } });

  /** Signs in as this engine's admin of the batches contest with Continuous chosen through the menu, and runs `body`
    * with the contest's files' and the round's Matching files' addresses; Pages again at the end. */
  async function continuously(page, fixture, body, { trial = false } = {}) {
    test.skip(!fixture.filesBatches, 'the fixture\'s batches contest (not in the guides\' screenshot mode)');
    // with the trial "Show earlier files": this engine's root of its own for this spec
    if (trial) test.skip(!fixture.trialRoots, 'a fixture server that lists the trial roots');
    const { contestId, roundId, admin } = fixture.filesBatches;
    await signIn(page, trial ? fixture.trialRoots.files : admin);
    const files = `/contest/${contestId}/files`;
    async function choose(label) {
      await page.goto(files);
      await page.locator('#tile-loading-toggle').click();
      await page.getByRole('group', { name: 'Loading files' }).getByRole('button', { name: label }).click();
      await expect(page.locator('#tile-loading-toggle')).toHaveAttribute('title', `Loading files: ${label}`);
    }
    // in the try: a choice saved before a failed check is put back too
    try {
      await choose('Continuous');
      if (trial) await switchShowEarlier(page, true);
      await body({ files, matching: `/admin/rounds/${roundId}/files` });
    } finally {
      await choose('Pages');
      if (trial) await switchShowEarlier(page, false);
    }
  }

  const tileIds = (page) => page.locator('.wlx-tiles .wlx-tile[data-page-id]')
    .evaluateAll((tiles) => tiles.map((t) => t.dataset.pageId));

  for (const list of ['files', 'matching']) {
    const name = list === 'files' ? 'the contest\'s files' : 'Matching files';

    test(`loads the next files of ${name} as the list's end comes near, each once, the pager following`, { tag: '@A-12' }, async ({ page, fixture }) => {
      await continuously(page, fixture, async (paths) => {
        const path = `${paths[list]}?n=10`;
        await page.goto(path);
        // in a window taller than ten tiles, the next batches come by themselves
        await expect(page.locator('.wlx-tiles .wlx-tile')).not.toHaveCount(10);
        await page.locator('a.wlx-tile-next').scrollIntoViewIfNeeded();
        await expect(page.locator('.wlx-tile-status')).toHaveText(/10 more files shown/);
        const ids = await tileIds(page);
        expect(ids.length).toBeGreaterThanOrEqual(20);
        expect(new Set(ids).size, 'no file twice').toBe(ids.length);
        // in the list's order: the fixture's files by page id
        expect([...ids].sort()).toEqual(ids);
        const [range, shown] = await page.evaluate(() => [document.querySelector('#pagenav .pager-range').textContent,
          document.querySelectorAll('.wlx-tiles .wlx-tile[data-page-id]').length]);
        expect(range).toMatch(new RegExp(`^1–${shown} of 520$`));
      });
    });

    test(`stops at the cap in ${name}, its link opening the next files as a page`, { tag: '@A-12' }, async ({ page, fixture }) => {
      await continuously(page, fixture, async (paths) => {
        await page.goto(`${paths[list]}?n=80`);
        const next = page.locator('a.wlx-tile-next');
        // scrolled to the link until the script stops by itself at the cap: 480 tiles, six batches of 80
        await expect(async () => {
          await next.scrollIntoViewIfNeeded();
          await expect(page.locator('.wlx-tiles .wlx-tile')).toHaveCount(480, { timeout: 1000 });
        }).toPass({ timeout: 60000 });
        await expect(next).toHaveText('Continue with the next files');
        await expect(page.locator('.wlx-tile-status')).toHaveText('Continue with the next files');
        const ids = await tileIds(page);
        // no batch more by itself, also with the link in view
        await next.scrollIntoViewIfNeeded();
        await page.evaluate(() => new Promise((r) => requestAnimationFrame(() => requestAnimationFrame(r))));
        await expect(page.locator('.wlx-tiles .wlx-tile')).toHaveCount(480);
        await Promise.all([page.waitForURL(/[?&]page=7(&|$)/), next.click()]);
        // the rest of the list from the file after the last one shown, a page of its own
        const rest = await tileIds(page);
        expect(rest).toHaveLength(40);
        expect(Number(rest[0])).toBe(Number(ids[ids.length - 1]) + 1);
        await expect(page.locator('.wlx-tile-earlier a')).toHaveAttribute('href', /[?&]page=6(&|$)/);
      });
    });

    test(`shows the earlier files of ${name} above a page after the first, nothing in view moving`, { tag: '@A-12' }, async ({ page, fixture }) => {
      await continuously(page, fixture, async (paths) => {
        await page.goto(`${paths[list]}?page=3&n=10`);
        const control = page.getByRole('link', { name: 'Show earlier files' });
        await expect(control).toHaveAttribute('href', /[?&]page=2(&|$)/);
        const [firstId] = await tileIds(page);
        const top = () => page.locator(`.wlx-tile[data-page-id="${firstId}"]`)
          .evaluate((el) => el.getBoundingClientRect().top);
        const before = await top();
        await control.click();
        await expect(page.locator('.wlx-tile-status')).toHaveText('10 earlier files shown');
        expect(Math.abs((await top()) - before), 'page 3\'s first file where it was').toBeLessThanOrEqual(1);
        const ids = await tileIds(page);
        // page 2's files before page 3's, in the list's order (by page id)
        expect(ids.indexOf(firstId)).toBe(10);
        expect([...ids].sort()).toEqual(ids);
        expect(Number(ids[9]) + 1).toBe(Number(firstId));
        // page 1, the route's default page, not written
        await expect(control).not.toHaveAttribute('href', /[?&]page=/);
        await expect(control).toHaveAttribute('data-chunk', /\/files\/tiles\?/);
      }, { trial: true });
    });

    if (list === 'files') {
      test('over the cap, drops the last files of a page opened at the list\'s end, the link going on to them', { tag: '@A-12' }, async ({ page, fixture }) => {
        await continuously(page, fixture, async (paths) => {
          // the list's last page, 40 files, with no next files' link of its own
          await page.goto(`${paths.files}?page=7&n=80`);
          await expect(page.locator('a.wlx-tile-next')).toHaveCount(0);
          const control = page.getByRole('link', { name: 'Show earlier files' });
          const last = (await tileIds(page)).at(-1);
          // six batches of 80 above: 520 files, over the cap of 480
          for (let i = 0; i < 6; i++) {
            await control.click();
            await expect(page.locator('.wlx-tile-status')).toHaveText('80 earlier files shown');
            await page.locator('.wlx-tile-status').evaluate((el) => { el.textContent = ''; });
          }
          await expect(control).toHaveCount(0);
          await expect(page.locator('.wlx-tiles .wlx-tile')).toHaveCount(480);
          await expect(page.locator(`.wlx-tile[data-page-id="${last}"]`)).toHaveCount(0);
          const next = page.locator('a.wlx-tile-next');
          await expect(next).toHaveText('Continue with the next files');
          await Promise.all([page.waitForURL(/[?&]page=7(&|$)/), next.click()]);
          expect((await tileIds(page)).at(-1)).toBe(last);
        }, { trial: true });
      });
    }

    test(`keeps the address at the file opened in ${name}, and Back and Esc from its large view come to it, marked`, { tag: '@A-12' }, async ({ page, fixture }) => {
      await continuously(page, fixture, async (paths) => {
        await page.goto(`${paths[list]}?n=10`);
        await page.locator('a.wlx-tile-next').scrollIntoViewIfNeeded();
        await expect(page.locator('.wlx-tiles .wlx-tile')).not.toHaveCount(10);
        const ids = await tileIds(page);
        // a file of a batch the script added, not of the page
        const id = ids[ids.length - 1];
        const tile = page.locator(`.wlx-tile[data-page-id="${id}"]`);
        await tile.scrollIntoViewIfNeeded();
        await tile.locator('a.wlx-tile-link').click({ position: { x: 10, y: 10 } });
        await page.waitForURL(new RegExp(`/files/(file/)?${id}(\\?|$)`));
        await page.goBack();
        // the list at the file (…/files/at/<id>, a redirect to the page that holds it now)
        await page.waitForURL(new RegExp(`#file-${id}$`));
        const back = page.locator(`.wlx-tile[data-page-id="${id}"]`);
        await expect(back).toBeInViewport();
        await expect(back).toHaveClass(/\bwlx-last-viewed\b/);
        // a reload asks the server for the address (Back may come from the back/forward cache), the list at the file
        // the address names (the one opened, or the window's top file once the scroll has followed it): the redirect
        // to the page that holds it at the batch's size, that file in the window
        // the thumbnails in the window loaded first: Firefox logs one cut short by the reload as corrupt
        await page.waitForFunction(() => [...document.querySelectorAll('.wlx-tiles img')]
          .filter((img) => { const r = img.getBoundingClientRect(); return r.bottom > 0 && r.top < window.innerHeight; })
          .every((img) => img.complete));
        await page.reload();
        await page.waitForURL(/[?&]page=\d+[^#]*#(file|top)-\d+$/);
        const named = /#(?:file|top)-(\d+)$/.exec(page.url())[1];
        await expect(page.locator(`.wlx-tile[data-page-id="${named}"]`)).toBeInViewport();
        // the large view's Esc: the page of the file at the batch's size, at its fragment, marked
        await back.locator('a.wlx-tile-link').click({ position: { x: 10, y: 10 } });
        await page.waitForURL(new RegExp(`/files/(file/)?${id}(\\?|$)`));
        await Promise.all([page.waitForURL(new RegExp(`[?&]n=10[^#]*#file-${id}$`)), page.keyboard.press('Escape')]);
        const escaped = page.locator(`.wlx-tile[data-page-id="${id}"]`);
        await expect(escaped).toBeInViewport();
        await expect(escaped).toHaveClass(/\bwlx-last-viewed\b/);
      });
    });
  }
});
