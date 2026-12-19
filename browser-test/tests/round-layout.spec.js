// The round pages' layout made consistent (docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md, part D "Visual
// consistency"): the frame's rows one gap apart on the four tabs (`--wlx-round-frame-gap`, main.css), the content at the
// frame's start edge, the current tab's name on the line of the others; one help mark for Matching files once the round
// is given out (the help line's); the heading outline (axe's heading-order); nothing wider than a 320 px window on the
// four tabs and the Rounds page in the four languages; the Rounds table's short columns each on one line, the table
// scrolling in its own box, never the page.
import AxeBuilder from '@axe-core/playwright';
import { test, expect } from '../lib/fixtures.js';
import { heldPollsIn, holdJobPolls } from '../lib/actions.js';

const LANGS = ['en', 'fr', 'ru', 'uk'];

/** The four tabs of the round `id`, by their addresses. */
const tabs = (id) => ({
  rules: `/admin/rounds/${id}/rules`,
  files: `/admin/rounds/${id}/files`,
  jurors: `/admin/rounds/${id}/jurors`,
  stat: `/roundstat/${id}`,
});

/** The frame's rows (the bar of rounds, the header, the help line, the tools row, the content): each one's top and
  * bottom, the gap after the row before it; the frame's gap; the content's and the header's start edges; the header's
  * tabs: each one's row (its top) and its name's text top. */
const readFrame = (page) => page.evaluate(() => {
  const frame = document.querySelector('#round-frame');
  const rows = [...frame.children].filter((e) => e.getBoundingClientRect().height > 0).map((e) => {
    const r = e.getBoundingClientRect();
    return { id: e.id || e.className, top: r.top, bottom: r.bottom };
  });
  const gap = parseFloat(getComputedStyle(frame).getPropertyValue('--wlx-round-frame-gap')) *
    parseFloat(getComputedStyle(document.documentElement).fontSize);
  const textTop = (el) => {
    const range = document.createRange();
    range.selectNodeContents(el);
    return range.getClientRects()[0]?.top;
  };
  const items = [...document.querySelectorAll('#round-header-menu .wlx-round-header-menu-item')].map((li) => ({
    tab: li.dataset.tab, row: Math.round(li.getBoundingClientRect().top),
    text: textTop(li.querySelector('.wlx-round-header-menu-link, .wlx-round-header-menu-text')) }));
  return {
    gaps: rows.slice(1).map((r, i) => [`${rows[i].id} → ${r.id}`, Math.round((r.top - rows[i].bottom) * 10) / 10]),
    gap,
    start: document.querySelector('#round-header-name').getBoundingClientRect().left,
    items,
  };
});

test.describe('the round pages\' layout', () => {
  for (const width of [1280, 390]) {
    test(`the frame's rows one gap apart, the same on the four tabs, the current tab on the others' line, at ${width} px`,
      { tag: '@A-43' }, async ({ contextAs, fixture }) => {
        const context = await contextAs('admin', { viewport: { width, height: 900 } });
        const page = await context.newPage();
        for (const [tab, url] of Object.entries(tabs(fixture.roundBinaryId))) {
          await page.goto(url);
          await page.waitForLoadState('load');
          const f = await readFrame(page);
          expect(f.gap, `${tab}: the frame's gap`).toBeGreaterThan(0);
          for (const [between, gap] of f.gaps) expect(gap, `${tab}: ${between}`).toBeCloseTo(f.gap, 0);
          // the current tab's name on the line of the other names of its row (its mark adds no height of its own)
          const rows = [...new Set(f.items.map((i) => i.row))];
          for (const row of rows) {
            const tops = f.items.filter((i) => i.row === row).map((i) => i.text);
            expect(Math.max(...tops) - Math.min(...tops), `${tab}: the tabs' names of one row on one line ${JSON.stringify(f.items)}`)
              .toBeLessThan(0.5);
          }
          // the content's first row at the frame's start edge: Matching files' Import and Authors buttons too
          if (tab === 'files') {
            const first = await page.locator('#round-review-contest-links > :first-child').boundingBox();
            expect(Math.abs(first.x - f.start), 'files: the first button at the frame\'s start edge').toBeLessThanOrEqual(1);
          }
        }
        await context.close();
      });
  }

  test('Matching files of a round given out: one help mark for the tab, the help line\'s', { tag: '@A-43' },
    async ({ contextAs, fixture }) => {
      const context = await contextAs('admin');
      const page = await context.newPage();
      await page.goto(`/admin/rounds/${fixture.roundBinaryId}/files`);
      await expect(page.locator('#round-review-distributed'), 'the notice that the files were given out').toBeVisible();
      const topic = await page.locator('#round-tab-help a.help-link').getAttribute('data-help-topic');
      await expect(page.locator(`#round-frame a.help-link[data-help-topic="${topic}"]`), 'one mark of the tab\'s topic')
        .toHaveCount(1);
      await context.close();
    });

  test('the four tabs\' headings in order: one h1, the sections h2, their parts h3, no level skipped (axe heading-order)',
    { tag: '@A-43' }, async ({ contextAs, fixture, browserName }) => {
      test.skip(browserName !== 'chromium', 'axe runs in Chromium (testing §10.5)');
      const context = await contextAs('admin');
      const page = await context.newPage();
      for (const [tab, url] of Object.entries(tabs(fixture.roundBinaryId))) {
        await page.goto(url);
        await page.waitForLoadState('load');
        const results = await new AxeBuilder({ page }).withRules(['heading-order', 'page-has-heading-one']).analyze();
        expect(results.violations.map((v) => `${v.id}: ${v.nodes.map((n) => n.target).join(', ')}`), tab).toEqual([]);
      }
      await context.close();
    });

  for (const lang of LANGS) {
    test(`nothing wider than a 320 px window in ${lang}: the four tabs and the Rounds page`, { tag: ['@A-43', '@A-28'] },
      async ({ contextAs, fixture }) => {
        test.skip(!fixture.frameContest, 'the fixture has no frame contest (the guides\' screenshot mode)');
        const context = await contextAs('admin', { viewport: { width: 320, height: 800 }, locale: lang,
          extraHTTPHeaders: { 'Accept-Language': lang } });
        // the fixture contest's Rounds page reloads itself when a round job of another worker's spec there ends
        // (job-status.js): a reload between the load and the reads below destroyed page.evaluate's context (CI, fr and
        // ru, Chromium). Its jobs' polls answered as still running keep each page as loaded (testing §10.4); the table's
        // own measures are the frame contest's below, as root
        await holdJobPolls(context);
        const page = await context.newPage();
        const pages = { ...tabs(fixture.roundBinaryId), rounds: `/admin/rounds?contestId=${fixture.contestId}` };
        for (const [name, url] of Object.entries(pages)) {
          await page.goto(url);
          // loaded, and its job polls answered before the next page is opened (WebKit, heldPollsIn)
          await heldPollsIn(page);
          expect(await page.evaluate(() => document.documentElement.lang), `${name}: in ${lang}`).toBe(lang);
          expect(await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth),
            `${name}: no sideways scroll`).toBeLessThanOrEqual(0);
        }
        await context.close();
      });
  }

  for (const lang of LANGS) {
    test(`the Rounds table in ${lang}: its short columns on one line, the table scrolling in its own box, never the page`,
      { tag: '@A-28' }, async ({ contextAs, fixture }) => {
        test.skip(!fixture.frameContest, 'the fixture has no frame contest (the guides\' screenshot mode)');
        for (const width of [320, 390, 768, 1280]) {
          const context = await contextAs('root', { viewport: { width, height: 800 }, locale: lang,
            extraHTTPHeaders: { 'Accept-Language': lang } });
          const page = await context.newPage();
          await page.goto(`/admin/rounds?contestId=${fixture.frameContest.contestId}`);
          await page.waitForLoadState('load');
          const t = await page.evaluate(() => {
            const table = document.querySelector('.wlx-rounds-table');
            // the height of a cell's text (a cell is as tall as its row)
            const textHeight = (el) => {
              const range = document.createRange();
              range.selectNodeContents(el);
              return range.getBoundingClientRect().height;
            };
            // the Number, Jurors per file, Rating type and Files cells of every row: more than one line of text
            const wrapped = [...table.querySelectorAll('tbody > tr')].flatMap((tr) => [1, 4, 5, 6].map((n) => tr.children[n - 1])
              .filter((td) => td.textContent.trim() && textHeight(td) > 1.5 * parseFloat(getComputedStyle(td).lineHeight))
              .map((td) => `${tr.dataset.round}/${[...tr.children].indexOf(td) + 1}: ${td.textContent.trim()}`))
              .filter((s, i, all) => all.indexOf(s) === i);
            const files = table.querySelector('tbody > tr > :nth-child(6)');
            const name = table.querySelector('tbody > tr > :nth-child(2)');
            return {
              page: document.documentElement.scrollWidth - document.documentElement.clientWidth,
              box: getComputedStyle(table.parentElement).overflowX,
              wrapped: wrapped.slice(0, 5),
              files: getComputedStyle(files).textAlign,
              nameMin: name.getBoundingClientRect().width,
              rem: parseFloat(getComputedStyle(document.documentElement).fontSize),
              window: document.documentElement.clientWidth,
            };
          });
          const where = `${lang} at ${width} px`;
          expect(t.page, `${where}: the page does not scroll sideways`).toBeLessThanOrEqual(0);
          expect(t.box, `${where}: the table's box scrolls`).toBe('auto');
          expect(t.wrapped, `${where}: the short columns each on one line`).toEqual([]);
          expect(['end', 'right'], `${where}: the files' counts at the column's end`).toContain(t.files);
          // the name's rule of #362: at least min(17rem, the window less 6rem)
          expect(t.nameMin, `${where}: the name's cell`).toBeGreaterThanOrEqual(Math.min(17 * t.rem, width - 6 * t.rem) - 1);
          await context.close();
        }
      });
  }
});
