// A round's four tabs as one page (the round's frame, docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md, part A,
// question A10): File rules, Matching files, Jurors and voting and Statistics of one round given out show the bar of
// rounds, the round's header and its tabs at the same place and width, on the same background, under the same top
// bar, at 1920, 1366 and 390 px, for an admin (four tabs) and an organizer (three: their File rules read, since design
// D's step 5); nothing on a tab is wider than the window. Under stress (Review Focus 4): a contest of 30 rounds on four
// tracks, one named with 200 characters, at 390 px; Matching files' place menu open in its sticky tools row, inside
// the window; a focused element of the content below the bar and the tools row.
import { test, expect } from '../lib/fixtures.js';
import { signIn, statCountsIn } from '../lib/actions.js';

const WIDTHS = [1920, 1366, 390];

/** The tabs of `id` (a round given out) an admin has, by their addresses; an organizer's File rules is read. */
const adminTabs = (contestId, id) => ({
  rules: `/admin/rounds/${id}/rules`,
  files: `/admin/rounds/${id}/files`,
  jurors: `/admin/rounds/${id}/jurors`,
  stat: `/roundstat/${id}`,
});
const organizerTabs = (id) => ({ rules: `/admin/rounds/${id}/rules`, files: `/admin/rounds/${id}/files`, stat: `/roundstat/${id}` });

/** What must be the same on every tab: the header's and its menu's boxes (x, y, width; rounded), the page's background
  * and the one under the header (the first opaque background of it or an ancestor: a tab on the galleries' grey again
  * would differ), the top bar's height and each of its items' box (its id or its text, x, y, width, height: the Pages
  * button's name and a bar that wraps on some tabs only moved them); and what each must have: the bar of rounds (its
  * rounds, so that a round added meanwhile by another test is seen), no sideways overflow of the page. */
async function read(page) {
  return page.evaluate(() => {
    const box = (sel) => {
      const r = document.querySelector(sel)?.getBoundingClientRect();
      return r ? { x: Math.round(r.x), y: Math.round(r.y + window.scrollY), width: Math.round(r.width) } : null;
    };
    const opaque = (el) => {
      for (let e = el; e; e = e.parentElement) {
        const c = getComputedStyle(e).backgroundColor;
        if (c !== 'transparent' && !/rgba\(.*,\s*0\)$/.test(c)) return c;
      }
      return getComputedStyle(document.documentElement).backgroundColor;
    };
    const nav = document.querySelector('body > nav.navbar');
    const bar = document.querySelector('#round-stat-rounds');
    return {
      header: box('#round-header'),
      menu: box('#round-header-menu'),
      body: getComputedStyle(document.body).backgroundColor,
      under: opaque(document.querySelector('#round-header')),
      lang: document.documentElement.lang,
      topBar: [Math.round(nav.getBoundingClientRect().height), ...[...nav.querySelectorAll('.navbar-nav > li')].map((li) => {
        const r = li.getBoundingClientRect();
        return [li.id || li.textContent.trim().slice(0, 20), Math.round(r.x), Math.round(r.y), Math.round(r.width), Math.round(r.height)];
      })],
      rounds: bar ? [...bar.querySelectorAll('.page-item[data-round]')].map((li) => li.dataset.round) : null,
      overflow: document.documentElement.scrollWidth - document.documentElement.clientWidth,
    };
  });
}

/** Reads every tab of `tabs` as `role` at `width` (in `lang`, the browser's language) and compares them. */
async function sameOnEveryTab(contextAs, role, tabs, id, width, lang) {
  const context = await contextAs(role, { viewport: { width, height: 900 },
    ...(lang ? { locale: lang, extraHTTPHeaders: { 'Accept-Language': lang } } : {}) });
  const page = await context.newPage();
  // each tab read once: no spec adds rounds to the fixture's contest (the specs that set rounds up do so in the round
  // setup contest, testing practices §10.4), so every tab's bar lists the same rounds
  const seen = {};
  for (const [tab, url] of Object.entries(tabs)) {
    await page.goto(url);
    // the statistics' counts in before the next tab is opened (lib/actions.js), and the page loaded
    await statCountsIn(page);
    seen[tab] = await read(page);
  }
  const lists = Object.values(seen).map((s) => JSON.stringify(s.rounds));
  expect(new Set(lists).size, 'the same rounds in every tab\'s bar').toBe(1);
  const [first, ...rest] = Object.entries(seen);
  // in the language asked for: in English that width was the same on every tab before the Pages button kept one box
  if (lang) for (const [tab, s] of Object.entries(seen)) expect(s.lang, `${tab}: the page in ${lang}`).toBe(lang);
  for (const [tab, s] of Object.entries(seen)) {
    expect(s.rounds, `${tab}: the bar of rounds`).not.toBeNull();
    expect(s.rounds, `${tab}: the bar lists this round`).toContain(String(id));
    expect(s.overflow, `${tab}: nothing wider than the window`).toBeLessThanOrEqual(0);
  }
  for (const [tab, s] of rest) {
    expect(s.header, `${tab}: the header where ${first[0]}'s is`).toEqual(first[1].header);
    expect(s.menu, `${tab}: the tabs where ${first[0]}'s are`).toEqual(first[1].menu);
    expect(s.body, `${tab}: the page's background`).toBe(first[1].body);
    expect(s.under, `${tab}: the background under the header`).toBe(first[1].under);
    expect(s.topBar, `${tab}: the same top bar, each item in the same box`).toEqual(first[1].topBar);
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

// In Ukrainian at 768 px, inside the band of widths where the top bar wrapped on some tabs only when the Pages button
// was as wide as the page's own name (its widest name's room is now reserved on each tab: navbar.scala.html)
test("admin: the round's four tabs are one page in Ukrainian at 768 px", { tag: '@A-43' }, async ({ contextAs, fixture }) => {
  await sameOnEveryTab(contextAs, 'admin', adminTabs(fixture.contestId, fixture.roundBinaryId), fixture.roundBinaryId, 768, 'uk');
});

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
        // the statistics' counts in before the next tab is opened (lib/actions.js), and the page loaded
        await statCountsIn(page);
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

  // R1 of the fix round: File rules' read rows (round/rules/readRows, filesRead) wrap an unbroken value inside their
  // cell: the round's name and track (an organizer's Name and track, read), its previous round, its source and its
  // category (an organizer's and an admin's Which files, read once given out); the page no wider than the window
  test("File rules' read rows wrap one long word (a name, a track, the previous round, a category): nothing wider than the window at 390 and 1366, for an organizer and an admin (its sections' own forms)",
    { tag: ['@O-12', '@A-43'] }, async ({ contextAs, fixture }) => {
      test.skip(!fixture.unbroken, 'the fixture has no contest of unbroken values (the guides\' screenshot mode)');
      const { roundId, organizer } = fixture.unbroken;
      for (const [who, role, account] of [['organizer', null, organizer], ['admin', 'root', null]]) {
        for (const width of [1366, 390]) {
          const context = await contextAs(role, { viewport: { width, height: 900 } });
          const page = await context.newPage();
          if (account) await signIn(page, account);
          await page.goto(`/admin/rounds/${roundId}/rules`);
          // an organizer reads Which files; an admin of the round given out has its own form (task B5 of
          // docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md), its long values in its fields
          if (who === 'organizer') await expect(page.locator('#round-rules-files[data-mode=read] [data-field=source]')).toBeVisible();
          else await expect(page.locator('#round-rules-files[data-mode=open] form#round-form')).toBeVisible();
          if (who === 'organizer') await expect(page.locator('#round-rules-row-name')).toContainText('Wiki_Loves_Monuments_xxx');
          await expect(page.locator('#round-rules-files')).toContainText('Previous_ppp');
          const fit = await page.evaluate(() => ({
            overflow: document.documentElement.scrollWidth - document.documentElement.clientWidth,
            // each value cell as wide as its content: an unbroken value wrapped inside it
            cells: [...document.querySelectorAll('.wlx-rules-rows dd')].filter((d) => d.scrollWidth > d.clientWidth + 1)
              .map((d) => `${d.id || d.dataset.field}: ${d.scrollWidth} > ${d.clientWidth}`),
            fields: [...document.querySelectorAll('.wlx-rules-rows dd')].map((d) => d.dataset.field),
          }));
          expect(fit.overflow, `${who} at ${width}: nothing wider than the window`).toBeLessThanOrEqual(0);
          expect(fit.cells, `${who} at ${width}: every value inside its cell`).toEqual([]);
          if (who === 'organizer') expect(fit.fields, 'the rows with the long words').toEqual(expect.arrayContaining(['name', 'track', 'source', 'category']));
          await context.close();
        }
      }
    });

  test("Matching files' place menu, open in the tools row, stays inside the window: stuck under the bar at 1366, on a phone at 320, 390 and 412",
    { tag: '@A-43' }, async ({ contextAs, fixture }) => {
      for (const viewport of [{ width: 1366, height: 600 }, { width: 320, height: 844 }, { width: 390, height: 844 }, { width: 412, height: 844 }]) {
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
        // and not clipped by the row (a .navbar clips sideways below 576 px): wholly inside the row's box, which is as
        // wide as the window; the row's first control with room for its 3 px focus ring, its text at the frame's start
        // edge, where the help line's starts
        const fit = await page.evaluate(() => {
          const row = document.querySelector('#round-tools');
          const menu = row.querySelector('.region-menu > .dropdown-menu');
          const [r, m] = [row.getBoundingClientRect(), menu.getBoundingClientRect()];
          const first = row.querySelector('[data-bs-toggle="dropdown"]');
          const f = first.getBoundingClientRect();
          const cs = getComputedStyle(menu);
          return { inRow: m.left >= r.left - 0.5 && m.right <= r.right + 0.5, ring: f.left - r.left,
            text: f.left + parseFloat(getComputedStyle(first).paddingLeft),
            help: document.querySelector('#round-tab-help').getBoundingClientRect().left,
            // what the failure message says (CI's Chromium at 320 px, classic scrollbars)
            numbers: `menu ${m.left.toFixed(1)}..${m.right.toFixed(1)}, row ${r.left.toFixed(1)}..${r.right.toFixed(1)}, ` +
              `clientWidth ${document.documentElement.clientWidth}, innerWidth ${window.innerWidth}, ` +
              `--wlx-window-width '${getComputedStyle(document.documentElement).getPropertyValue('--wlx-window-width').trim()}', ` +
              `menu max-width ${cs.maxWidth}, min-width ${cs.minWidth}, width ${cs.width}, transform ${cs.transform}` };
        });
        expect(fit.inRow, `${viewport.width} px: the open menu not clipped by the row (${fit.numbers})`).toBe(true);
        expect(fit.ring, `${viewport.width} px: room for the first control's focus ring`).toBeGreaterThanOrEqual(3);
        expect(Math.abs(fit.text - fit.help), `${viewport.width} px: the row's content at the frame's start edge`).toBeLessThanOrEqual(1.5);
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

  test("Matching files' place menu, opened at the page's top on a desktop (the row on screen, not stuck yet), ends inside the window and scrolls inside itself",
    { tag: '@A-43' }, async ({ contextAs, fixture }) => {
      // The window's height is set from where the place menu's button really is, so that the case holds however many
      // rounds the fixture contest has (its row of rounds wraps above the tools row): the row on
      // screen at the page's top, not stuck, with 320 px under the button: more room than menu-fit.js asks before it
      // caps (12rem), less than the stylesheet's cap (70% of the window) would give the menu
      const ROOM = 320;
      const context = await contextAs('admin', { viewport: { width: 1366, height: 2000 } });
      const page = await context.newPage();
      await page.goto(`/admin/rounds/${fixture.roundBinaryId}/files`);
      await page.waitForLoadState('load');
      const place = page.locator('#round-tools .region-menu').first();
      const toggle = place.locator('> button');
      const tall = await toggle.boundingBox();
      const HEIGHT = Math.round(tall.y + tall.height) + ROOM;
      await page.setViewportSize({ width: 1366, height: HEIGHT });
      expect(await page.evaluate(() => window.scrollY), 'at the page\'s top').toBe(0);
      const at = await toggle.boundingBox();
      const room = HEIGHT - (at.y + at.height);
      const rem = await page.evaluate(() => parseFloat(getComputedStyle(document.documentElement).fontSize));
      expect(room, 'room under the button: at least what menu-fit.js asks before it caps').toBeGreaterThanOrEqual(12 * rem + 8);
      expect(room, 'less room under it than the stylesheet\'s cap').toBeLessThan(0.7 * HEIGHT);
      await toggle.click();
      const list = place.locator('> .dropdown-menu');
      await expect(list).toBeVisible();
      await expect.poll(() => list.locator('a.dropdown-item').count(), 'the places listed').toBeGreaterThan(1);
      await expect.poll(async () => {
        const b = await list.boundingBox();
        return Math.round(b.y + b.height);
      }, 'the open menu ends inside the window').toBeLessThanOrEqual(HEIGHT);
      // the deciding assertion is the bottom above; overflow-y is auto from the stylesheet too (.region-menu-list)
      expect(await list.evaluate((l) => getComputedStyle(l).overflowY), 'it scrolls inside itself').toBe('auto');
      expect(await page.evaluate(() => window.scrollY), 'the page not scrolled').toBe(0);
      await context.close();
    });

  // N1 of the re-review: the row entering from the window's bottom (the place menu's button about 60 px above it). The
  // menu never a sliver: with little room it keeps the stylesheet's size and the page can scroll to it; scrolled 300 px
  // further its cap has followed the room; once the row sticks (from 576 px) the stylesheet's cap stands
  for (const viewport of [{ width: 390, height: 844 }, { width: 1366, height: 650 }]) {
    test(`Matching files' place menu opened just above the window's bottom at ${viewport.width} × ${viewport.height}: never a sliver, its cap following the scroll`,
      { tag: '@A-43' }, async ({ contextAs, fixture }) => {
        const context = await contextAs('admin', { viewport });
        const page = await context.newPage();
        await page.goto(`/admin/rounds/${fixture.roundBinaryId}/files`);
        await page.waitForLoadState('load');
        const toggle = page.locator('#round-tools .region-menu > button');
        // the button's bottom 60 px above the window's bottom: the page scrolled down to it, or, where the fixture's bar
        // of rounds is short and the row higher than that at the page's top, a spacer above the frame standing for a
        // longer bar (a contest of many rounds, as the frame contest's 30, whose header starts 1,237 px down at 390 px)
        const placed = await toggle.evaluate((b, h) => {
          const spacer = document.createElement('div');
          // (twice: the spacer also ends the bar's top margin's collapsing, so the second pass scrolls the rest)
          for (let i = 0; i < 3; i++) {
            const gap = (h - 60) - b.getBoundingClientRect().bottom;
            if (Math.abs(gap) < 1) break;
            if (gap > 0) {
              spacer.style.blockSize = `${(parseFloat(spacer.style.blockSize) || 0) + gap}px`;
              if (!spacer.parentNode) document.querySelector('#round-frame').prepend(spacer);
            } else window.scrollBy({ top: -gap, behavior: 'instant' });
          }
          return Math.round(h - b.getBoundingClientRect().bottom);
        }, viewport.height);
        expect(Math.abs(placed - 60), `the button's bottom ${placed} px above the window's bottom`).toBeLessThanOrEqual(2);
        await toggle.click();
        const list = page.locator('#round-tools .region-menu > .dropdown-menu');
        await expect(list).toBeVisible();
        await expect.poll(() => list.locator('a.dropdown-item').count(), 'the places listed').toBeGreaterThan(1);
        const read = () => list.evaluate((l) => {
          const r = l.getBoundingClientRect();
          return { top: r.top, height: r.height, bottom: r.bottom, inline: l.style.maxHeight, max: getComputedStyle(l).maxHeight,
            scrollable: document.documentElement.scrollHeight - window.innerHeight - window.scrollY };
        });
        const MIN = 12 * 16;
        // opened: several items' height, shown or reachable by scrolling the page
        const opened = await read();
        expect(opened.height, `opened: not a sliver (${JSON.stringify(opened)})`).toBeGreaterThanOrEqual(Math.min(MIN, 150));
        if (opened.bottom > viewport.height) {
          expect(opened.inline, 'below the window: no cap of its own').toBe('');
          expect(opened.scrollable, 'the page can scroll to show it').toBeGreaterThanOrEqual(opened.bottom - viewport.height);
        }
        // 300 px further: its cap has followed the room
        await page.evaluate(() => window.scrollBy({ top: 300, behavior: 'instant' }));
        // (in a frame after the scroll's: until then the menu has the height it opened with, past the window's bottom)
        await expect.poll(async () => (await read()).bottom, 'scrolled 300 px: inside the window').toBeLessThanOrEqual(viewport.height + 1);
        const scrolled = await read();
        expect(scrolled.height, `scrolled 300 px: not a sliver (${JSON.stringify(scrolled)})`).toBeGreaterThanOrEqual(150);
        if (viewport.width >= 576) {
          // scrolled until the row sticks: the stylesheet's cap, nothing of its own
          await page.evaluate(() => window.scrollBy({ top: 2000, behavior: 'instant' }));
          await expect.poll(async () => (await read()).inline, 'stuck: no cap of its own').toBe('');
          const stuck = await read();
          expect(stuck.max, 'stuck: the stylesheet\'s cap').not.toBe('none');
          expect(stuck.bottom, 'stuck: inside the window').toBeLessThanOrEqual(viewport.height + 1);
        }
        await context.close();
      });
  }

  test("Matching files: the help line's tooltip, pointed at or focused, shows whole over the tools row, in light and dark mode",
    { tag: '@A-43' }, async ({ contextAs, fixture, baseURL }) => {
      for (const mode of ['light', 'dark']) {
        const context = await contextAs('admin', { viewport: { width: 1366, height: 700 } });
        await context.addCookies([{ name: 'theme', value: mode, url: baseURL }]);
        const page = await context.newPage();
        await page.goto(`/admin/rounds/${fixture.roundBinaryId}/files`);
        await page.waitForLoadState('load');
        const link = page.locator('#round-header + #round-tab-help a.help-link');
        // the points of the tooltip (the link's ::after) that something else covers: none
        const covered = () => link.evaluate((a) => {
          const r = a.getBoundingClientRect();
          const tip = getComputedStyle(a, '::after');
          if (tip.display !== 'block') return -1;
          let n = 0;
          for (let y = Math.ceil(r.bottom) + 1; y < r.bottom + parseFloat(tip.height) - 1; y += 2) {
            const el = document.elementFromPoint(r.left + 20, y);
            if (el !== a && !a.contains(el)) n++;
          }
          return n;
        });
        // room for the tooltip in the window: the fixture contest's bar of rounds above the header grew with the rounds
        // other specs added there (before they set their rounds up in the round setup contest, testing practices §10.4),
        // and pushed the link to the window's foot, where the tooltip's last pixels lay outside the window
        // (elementFromPoint gives null there, counted as covered: 3 points, Chromium, 2026-12-18). Scrolled up by what it
        // lacks (6 rem: the tooltip's lines and more), the link stays below the header, above the tools row
        await link.evaluate((a) => {
          const lack = a.getBoundingClientRect().bottom + 6 * 16 - window.innerHeight;
          if (lack > 0) window.scrollBy({ top: lack, behavior: 'instant' });
        });
        await link.hover();
        await expect.poll(covered, `${mode}: pointed at, the tooltip whole`).toBe(0);
        // focused by the keyboard (:focus-visible): Tab from the header's last tab
        await page.mouse.move(5, 690);
        await page.locator('#round-header-menu a').last().focus();
        for (let i = 0; i < 5 && !(await link.evaluate((a) => document.activeElement === a)); i++) await page.keyboard.press('Tab');
        await expect(link, `${mode}: the help line's link focused`).toBeFocused();
        await expect.poll(covered, `${mode}: focused, the tooltip whole`).toBe(0);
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
      // the content's first two controls (Matching files' Import and Authors buttons): the page scrolled so that the first
      // is under the bar and the tools row (a spacer after the content gives a short page the room to scroll), the second
      // focused without scrolling, then Shift+Tab to the first. (From the page's end Shift+Tab back until the page
      // scrolled found one only while a control sat under the rows at the page's end: the notice's help mark, gone with
      // part D's one help mark of docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md)
      const focusable = '#round-frame > .wlx-round-content :is(a[href], button:not([disabled]), [tabindex]:not([tabindex="-1"]))';
      const [first, second] = [page.locator(focusable).first(), page.locator(focusable).nth(1)];
      await page.evaluate(() => {
        const spacer = document.createElement('div');
        spacer.style.blockSize = '2000px';
        document.querySelector('#round-frame > .wlx-round-content').append(spacer);
      });
      await first.evaluate((el) => window.scrollTo({ top: window.scrollY + el.getBoundingClientRect().top - 60, behavior: 'instant' }));
      expect(await first.evaluate((el) => el.getBoundingClientRect().top < document.querySelector('#round-tools').getBoundingClientRect().bottom),
        'the first control under the tools row before it is focused').toBe(true);
      await second.evaluate((el) => el.focus({ preventScroll: true }));
      await page.keyboard.press('Shift+Tab');
      await expect(first, 'Shift+Tab focused the content\'s first control').toBeFocused();
      await expect.poll(() => page.evaluate(() => {
        const tools = document.querySelector('#round-tools').getBoundingClientRect();
        return Math.round(document.activeElement.getBoundingClientRect().top - tools.bottom);
      }), 'the focused element starts below the tools row').toBeGreaterThanOrEqual(0);
      await context.close();
    });
});

// The round's marks in media that jsdom doesn't apply (the screen's are javascript-test/round-header-menu.test.js's):
// in forced colours, which drop the current step's filled number (its only mark there), the step underlined as the
// current tab of a round given out (main.css); in print, where main.css (linked for the screen only) does not reach,
// the Pages button's reserved names of the round's other tabs gone, so that it reads the page's own name alone
// (codex-theme.css, linked for every medium).
test.describe('the round\'s marks in forced colours and in print', () => {
  test('forced colours: the current step underlined, as the current tab of a round given out [F5]', { tag: '@A-43' },
    async ({ contextAs, fixture }) => {
      const context = await contextAs('admin');
      const page = await context.newPage();
      const underline = (sel) => page.locator(sel).evaluate((e) => {
        const s = getComputedStyle(e);
        return `${s.borderBottomWidth} ${s.borderBottomStyle}`;
      });
      const step = '#round-header-menu [aria-current="step"]';
      // a new round's form: File rules, its first step, current
      await page.goto(`/admin/rounds/new?contestId=${fixture.contestId}`);
      await expect(page.locator(step)).toHaveText('File rules');
      expect(await underline(step), 'on the screen its mark is its filled number, no underline').toBe('0px none');
      await page.emulateMedia({ forcedColors: 'active' });
      expect(await page.evaluate(() => matchMedia('(forced-colors: active)').matches), 'forced colours emulated').toBe(true);
      expect(await underline(step), 'in forced colours, underlined').toBe('2px solid');
      await page.goto(`/admin/rounds/${fixture.roundBinaryId}/rules`);
      expect(await underline('#round-header-menu [aria-current="page"]'), 'the current tab of a round given out')
        .toBe('2px solid');
      await context.close();
    });

  test('print: the Pages button reads the page\'s own name alone, its other names gone [N2]', { tag: '@A-43' },
    async ({ contextAs, fixture }) => {
      const context = await contextAs('admin');
      const page = await context.newPage();
      await page.goto(`/roundstat/${fixture.roundBinaryId}`);
      // the Pages button by its role and name ("Go to: " and the page's own name: the reserved ones are aria-hidden);
      // its names by their class, as this spec's other selectors (.page-item, .wlx-round-content): the markup gives them
      // no role, label or data- attribute
      const button = page.locator('#pages-menu').getByRole('button', { name: /^Go to: / });
      await expect(button).toHaveCount(1);
      // each name of the button: reserved (aria-hidden) or the page's own, shown (in the layout) and visible
      const names = () => button.evaluate((b) =>
        [...b.querySelectorAll('.wlx-nav-label-name')].map((n) => {
          const s = getComputedStyle(n);
          return { reserved: n.getAttribute('aria-hidden') === 'true', shown: s.display !== 'none', visible: s.visibility === 'visible' };
        }));
      const screen = await names();
      expect(screen.filter((n) => n.reserved).length, 'the button reserves the room of other names').toBeGreaterThan(0);
      expect(screen.filter((n) => !n.reserved), 'the page\'s own name, shown').toEqual([{ reserved: false, shown: true, visible: true }]);
      expect(screen.filter((n) => n.reserved).every((n) => n.shown && !n.visible), 'on the screen the other names keep their room, unseen')
        .toBe(true);
      await page.emulateMedia({ media: 'print' });
      const print = await names();
      expect(print.filter((n) => !n.reserved), 'in print, the page\'s own name shown').toEqual([{ reserved: false, shown: true, visible: true }]);
      expect(print.filter((n) => n.reserved && n.shown), 'in print, no other name takes room').toEqual([]);
      await context.close();
    });
});
