// A round's four tabs as one page (the round's frame, docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md, part A,
// question A10): File rules, Matching files, Jurors and voting and Statistics of one round given out show the bar of
// rounds, the round's header and its tabs at the same place and width, on the same background, under the same top
// bar, at 1920, 1366 and 390 px, for an admin (four tabs) and an organizer (three: their File rules is Round info until
// part B); nothing on a tab is wider than the window. Under stress (Review Focus 4): a contest of 30 rounds on four
// tracks, one named with 200 characters, at 390 px; Matching files' place menu open in its sticky tools row, inside
// the window; a focused element of the content below the bar and the tools row.
import { test, expect } from '../lib/fixtures.js';

const WIDTHS = [1920, 1366, 390];

/** The tabs of `id` (a round given out) an admin has, by their addresses; an organizer's File rules is Round info. */
const adminTabs = (contestId, id) => ({
  rules: `/admin/rounds/edit?id=${id}&contestId=${contestId}`,
  files: `/admin/rounds/${id}/files`,
  jurors: `/admin/rounds/${id}/jurors`,
  stat: `/roundstat/${id}`,
});
const organizerTabs = (id) => ({ rules: `/admin/rounds/${id}/info`, files: `/admin/rounds/${id}/files`, stat: `/roundstat/${id}` });

/** What must be the same on every tab: the header's and its menu's boxes (x, y, width; rounded), the backgrounds, the
  * top bar's item ids; and what each must have: the bar of rounds (its rounds, so that a round added meanwhile by
  * another test is seen), no sideways overflow of the page. */
async function read(page) {
  return page.evaluate(() => {
    const box = (sel) => {
      const r = document.querySelector(sel)?.getBoundingClientRect();
      return r ? { x: Math.round(r.x), y: Math.round(r.y + window.scrollY), width: Math.round(r.width) } : null;
    };
    const bar = document.querySelector('#round-stat-rounds, #round-info-rounds');
    return {
      header: box('#round-header'),
      menu: box('#round-header-menu'),
      body: getComputedStyle(document.body).backgroundColor,
      headerBg: getComputedStyle(document.querySelector('#round-header')).backgroundColor,
      topBar: [...document.querySelectorAll('body > nav.navbar [id]')].map((e) => e.id),
      rounds: bar ? [...bar.querySelectorAll('.page-item[data-round]')].map((li) => li.dataset.round) : null,
      overflow: document.documentElement.scrollWidth - document.documentElement.clientWidth,
    };
  });
}

/** Reads every tab of `tabs` as `role` at `width` and compares them. */
async function sameOnEveryTab(contextAs, role, tabs, id, width) {
  const context = await contextAs(role, { viewport: { width, height: 900 } });
  const page = await context.newPage();
  // other tests add rounds to the fixture's contest as they run: read all the tabs again until their bars list the
  // same rounds, then compare
  let seen;
  await expect(async () => {
    seen = {};
    for (const [tab, url] of Object.entries(tabs)) {
      await page.goto(url);
      await page.waitForLoadState('load');
      seen[tab] = await read(page);
    }
    const lists = Object.values(seen).map((s) => JSON.stringify(s.rounds));
    expect(new Set(lists).size, 'the same rounds in every tab\'s bar').toBe(1);
  }).toPass({ timeout: 60_000, intervals: [1_000, 3_000] });
  const [first, ...rest] = Object.entries(seen);
  for (const [tab, s] of Object.entries(seen)) {
    expect(s.rounds, `${tab}: the bar of rounds`).not.toBeNull();
    expect(s.rounds, `${tab}: the bar lists this round`).toContain(String(id));
    expect(s.overflow, `${tab}: nothing wider than the window`).toBeLessThanOrEqual(0);
  }
  for (const [tab, s] of rest) {
    expect(s.header, `${tab}: the header where ${first[0]}'s is`).toEqual(first[1].header);
    expect(s.menu, `${tab}: the tabs where ${first[0]}'s are`).toEqual(first[1].menu);
    expect(s.body, `${tab}: the page's background`).toBe(first[1].body);
    expect(s.headerBg, `${tab}: the header's background`).toBe(first[1].headerBg);
    expect(s.topBar, `${tab}: the same top bar`).toEqual(first[1].topBar);
  }
  await context.close();
}

for (const width of WIDTHS) {
  test(`admin: the round's four tabs are one page at ${width} px`, { tag: '@A-43' }, async ({ contextAs, fixture }) => {
    await sameOnEveryTab(contextAs, 'admin', adminTabs(fixture.contestId, fixture.roundBinaryId), fixture.roundBinaryId, width);
  });
  test(`organizer: the round's three tabs are one page at ${width} px`, { tag: '@O-13' }, async ({ contextAs, fixture }) => {
    await sameOnEveryTab(contextAs, 'organizer', organizerTabs(fixture.roundBinaryId), fixture.roundBinaryId, width);
  });
}

test.describe('the frame under stress [Review Focus 4]', () => {
  test('30 rounds on four tracks, one named with 200 characters: every tab of it fits a 390 px window', { tag: '@A-43' },
    async ({ contextAs, fixture }) => {
      test.skip(!fixture.frameContest, 'the fixture has no frame contest (the guides\' screenshot mode)');
      const { contestId, roundIds, longRoundId } = fixture.frameContest;
      expect(roundIds).toHaveLength(30);
      const context = await contextAs('root', { viewport: { width: 390, height: 844 } });
      const page = await context.newPage();
      for (const [tab, url] of Object.entries(adminTabs(contestId, longRoundId))) {
        await page.goto(url);
        await page.waitForLoadState('load');
        await expect(page.locator('#round-stat-rounds .page-item[data-round]'), `${tab}: the bar of 30 rounds`).toHaveCount(30);
        // grouped by track: four labels
        await expect(page.locator('#round-stat-rounds .wlx-round-tabs-label'), `${tab}: four tracks`).toHaveCount(4);
        const fit = await page.evaluate(() => ({
          overflow: document.documentElement.scrollWidth - document.documentElement.clientWidth,
          header: document.querySelector('#round-header').getBoundingClientRect().right,
          name: document.querySelector('#round-header-name').getBoundingClientRect().right,
          window: document.documentElement.clientWidth,
        }));
        expect(fit.overflow, `${tab}: nothing wider than the window`).toBeLessThanOrEqual(0);
        expect(fit.header, `${tab}: the header inside the window`).toBeLessThanOrEqual(fit.window);
        expect(fit.name, `${tab}: the long name wrapped inside the window`).toBeLessThanOrEqual(fit.window);
      }
      await context.close();
    });

  test("Matching files' place menu, open in the tools row, stays inside the window: stuck under the bar at 1366, on a phone at 390",
    { tag: '@A-43' }, async ({ contextAs, fixture }) => {
      for (const viewport of [{ width: 1366, height: 600 }, { width: 390, height: 844 }]) {
        const context = await contextAs('admin', { viewport });
        const page = await context.newPage();
        await page.goto(`/admin/rounds/${fixture.roundBinaryId}/files`);
        await page.waitForLoadState('load');
        const tools = page.locator('#round-tools');
        await expect(tools, 'the tools row').toHaveCount(1);
        await expect(page.locator('body > nav.navbar .region-menu'), 'no place menu in the top bar').toHaveCount(0);
        // stuck from 576 px: scrolled down, the row under the bar; on a phone it scrolls away, so it is opened at the top
        if (viewport.width >= 576) {
          await page.evaluate(() => window.scrollBy({ top: 1500, behavior: 'instant' }));
          await expect(tools).toBeInViewport({ ratio: 1 });
        }
        const place = tools.locator('.region-menu').first();
        await place.locator('> button').click();
        const list = place.locator('> .dropdown-menu');
        await expect(list).toBeVisible();
        await expect.poll(() => list.locator('a.dropdown-item').count(), 'the places listed').toBeGreaterThan(1);
        // inside the window's width; stuck under the bar, its height too (it scrolls inside itself, main.css); on a phone
        // it opens where the row is in the page, which scrolls (phone-menus.spec.js checks the same)
        const stuck = viewport.width >= 576;
        await expect.poll(async () => {
          const b = await list.boundingBox();
          return b.x >= 0 && b.x + b.width <= viewport.width && (!stuck || b.y + b.height <= viewport.height + 1);
        }, `${viewport.width} px: the open menu inside the window`).toBe(true);
        // stuck, above the content that scrolls under the row (z-index): the element at the list's top is the list's
        if (stuck) {
          expect(await list.evaluate((l) => {
            const r = l.getBoundingClientRect();
            return l.contains(document.elementFromPoint(r.x + r.width / 2, r.y + Math.min(r.height / 2, 40)));
          }), `${viewport.width} px: the menu above the content`).toBe(true);
        }
        expect(await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth),
          `${viewport.width} px: no sideways scroll`).toBeLessThanOrEqual(0);
        await page.keyboard.press('Escape');
        await expect(list).toBeHidden();
        await context.close();
      }
    });

  test("Matching files: an element of the content focused by the keyboard lands below the bar and the tools row",
    { tag: '@A-43' }, async ({ contextAs, fixture, browserName }) => {
      test.skip(browserName !== 'chromium', 'one engine is enough: the root scroll-padding-top is CSS');
      const context = await contextAs('admin', { viewport: { width: 1366, height: 500 } });
      const page = await context.newPage();
      await page.emulateMedia({ reducedMotion: 'reduce' });
      await page.goto(`/admin/rounds/${fixture.roundBinaryId}/files`);
      await page.waitForLoadState('load');
      // from the page's end, Shift+Tab back through the content until the page scrolls up
      await page.evaluate(() => window.scrollTo({ top: document.documentElement.scrollHeight, behavior: 'instant' }));
      const focusable = '#round-frame > .wlx-round-content :is(a[href], button:not([disabled]), [tabindex]:not([tabindex="-1"]))';
      await page.locator(focusable).last().focus();
      const start = await page.evaluate(() => window.scrollY);
      let moved = false;
      for (let i = 0; i < 40 && !moved; i++) {
        await page.keyboard.press('Shift+Tab');
        moved = await page.evaluate((y) => new Promise((done) => requestAnimationFrame(() => requestAnimationFrame(
          () => done(window.scrollY < y - 20)))), start);
      }
      expect(moved, 'Shift+Tab reached an element above the window').toBe(true);
      await expect.poll(() => page.evaluate(() => {
        const tools = document.querySelector('#round-tools').getBoundingClientRect();
        return Math.round(document.activeElement.getBoundingClientRect().top - tools.bottom);
      }), 'the focused element starts below the tools row').toBeGreaterThanOrEqual(0);
      await context.close();
    });
});
