// A round's header and menu (design D, step 3; docs/user/rounds.md "A round's header and menu", round-create.md "The
// setup's steps"): the round's pages, File rules (the round form), Matching files (the review page), Jurors and voting
// and Statistics, share one header (the round's name as the page's one h1, its state, Start or Stop) and a menu of
// four tabs; the pages of a tab (Edit source and filters, a preview) show the same
// header with their tab marked and a link back to the tab's page. An admin sets a round up through the three numbered
// tabs, the header saying where the round is at each, distributes it, and starts and stops it from the header, each
// press landing on the page it was made on (also on File rules); a round whose filters match no file keeps Jurors and
// voting as text with its reason; an organizer gets three tabs, File rules read (design D,
// step 5: one address), and no Start or Stop,
// and goes from Matching files' Disqualified tab back to its first tab. Review Focus 5 of the plan: a round named with
// 200 characters without a space fits a 390 px wide window on each of the four tabs' pages, Matching
// files' Disqualified tab, Edit source and filters and a preview, with one h1, and a 1366 px one; the header's screenshots at both
// widths are attached to the report for review. In Chromium the header is scanned for accessibility on each of these
// pages (the page tour, pages.spec.js, has the four pages of a round given out and the new-round form, but the
// fixture has no round being set up outside the guides' screenshot mode).
//
// It writes to the shared fixture: three rounds of its own per engine, named after it, in the fixture's contest: one
// given out to two of the contest's jurors that no other test signs in as (as review.spec.js does) and left stopped,
// one that matches no file (it leaves out the files of the fixture's two rounds, which hold every file of the
// contest), one with the long name, given out to the same two jurors, with a preview of a change that changes nothing,
// and left stopped. They are listed in the contest's bar of
// rounds and on its Rounds page; none is on a track of its own that groups the bar (no category, nomination, region
// or nomination's monument filter), and no other test's votes change. The no-files round stays on the fixture's two
// rounds as a round that leaves them out: their source previews name it among the rounds "excluding" them, and one
// such round more is left at each run (the tool has no way to delete or cancel a round once its
// search has ended, and none is added for a test). While its search runs, a change applied to a fixture round could
// be refused: the test waits for its search to end before anything else. The search for files, the distribution and
// the preview are background jobs: a page is reloaded until its state says they are done, and a page is read only
// after them.
import AxeBuilder from '@axe-core/playwright';
import { test, expect } from '../lib/fixtures.js';
import { readServer } from '../lib/server.js';

// one monument of the fixture's contest (data/wlm-UA-images-2025.csv)
const ONE = '73-250-0001';

const SETTING_UP_3 = 'Setting up – step 3 of 3: choose jurors';
const SETTING_UP_2 = 'Setting up – step 2 of 3: check the files';
const NOT_YET = 'Open once the round’s files are found and checked';

/** The new-round form with the name, and the monuments or the rounds whose files it leaves out, saved with "Save and
  * find matching files": the round's id, from its review page (step 2), where the save lands. */
async function createRound(page, contestId, name, { monuments, leaveOut } = {}) {
  await page.goto(`/admin/rounds/new?contestId=${contestId}`);
  await page.getByLabel('Round name (optional)').fill(name);
  await page.getByRole('radio', { name: /^All contest files/ }).check();
  const filters = page.getByRole('button', { name: 'Filters', exact: true });
  if ((await filters.getAttribute('aria-expanded')) !== 'true') await filters.click();
  if (monuments) await page.locator('#monumentIds').fill(monuments);
  if (leaveOut) {
    // "Leave out files in rounds", a Tom Select over the original select (multi-select.js), as if picked from its list
    const chosen = await page.evaluate((ids) => {
      const select = document.getElementById('excludeRounds');
      if (!select) return false;
      if (select.tomselect) select.tomselect.setValue(ids);
      else [...select.options].forEach((o) => { o.selected = ids.includes(o.value); });
      return [...select.selectedOptions].map((o) => o.value);
    }, leaveOut.map(String));
    expect(chosen, 'the rounds to leave out are chosen').toEqual(leaveOut.map(String));
  }
  await page.getByRole('button', { name: 'Save and find matching files' }).click();
  await expect(page).toHaveURL((url) => /^\/admin\/rounds\/\d+\/files$/.test(url.pathname));
  return /^\/admin\/rounds\/(\d+)\/files$/.exec(new URL(page.url()).pathname)[1];
}

/** Reloads a round's review page until its search for files has ended ("N files match"). */
async function matched(page, roundId) {
  const heading = page.locator('#round-review-match');
  await expect(async () => {
    await page.goto(`/admin/rounds/${roundId}/files`);
    await expect(heading).toBeVisible({ timeout: 1_000 });
  }).toPass({ timeout: 90_000, intervals: [500, 1_000, 2_000] });
}

// Each check below is a locator assertion, which retries: a page a job reloads as it ends is read again, never by a
// one-shot evaluate on a page being replaced.
const TAB_NAMES = { rules: 'File rules', files: 'Matching files', jurors: 'Jurors and voting', stat: 'Statistics' };

/** The menu's tabs are `tabs` (round-header-tab-<tab>), in that order, with their names. */
async function tabsAre(page, tabs) {
  const shown = page.locator('#round-header-menu [id^="round-header-tab-"]');
  await expect(shown).toHaveText(tabs.map((t) => TAB_NAMES[t]));
  for (const t of tabs) await expect(page.locator(`#round-header-tab-${t}`)).toHaveCount(1);
}

/** The current tab: `tab` marked with aria-current `as`, as text (a span), not a link. */
async function current(page, tab, as) {
  await expect(page.locator(`span#round-header-tab-${tab}`)).toHaveAttribute('aria-current', as);
  await expect(page.locator('#round-header-menu [aria-current]')).toHaveCount(1);
}

/** A tab that is a link (an `a` with an address). */
async function isLink(page, tab) {
  await expect(page.locator(`a#round-header-tab-${tab}[href]`)).toHaveCount(1);
}

/** On a page of a tab (Edit source and filters, a preview): `tab` marked
  * aria-current="true" and a link to the tab's page, the only tab marked. */
async function markedLink(page, tab) {
  await expect(page.locator(`a#round-header-tab-${tab}[href]`)).toHaveAttribute('aria-current', 'true');
  await expect(page.locator('#round-header-menu [aria-current]')).toHaveCount(1);
}

/** On the jurors form of a round whose files are found (step 3): two of the contest's jurors that no other test signs
  * in as, one per file, and Distribute, which gives the files out and lands on the round's statistics. */
async function distribute(page, roundId) {
  await page.goto(`/admin/rounds/${roundId}/jurors`);
  await expect(page.locator('#round-jurors-form')).toBeVisible();
  const signedIn = new Set(readServer().jurors.map((j) => String(j.id)));
  const ids = await page.evaluate((taken) =>
    Object.keys(document.getElementById('jurors').tomselect.options).filter((id) => !taken.includes(id)).slice(0, 2),
  [...signedIn]);
  expect(ids).toHaveLength(2);
  await page.evaluate((chosen) => {
    const ts = document.getElementById('jurors').tomselect;
    ts.clear();
    chosen.forEach((id) => ts.addItem(id));
  }, ids);
  await page.locator('#distribution').selectOption('1');
  await page.getByRole('button', { name: 'Distribute to jurors' }).click();
  await expect(page).toHaveURL((url) => url.pathname === `/roundstat/${roundId}`, { timeout: 90_000 });
}

/** The numbered steps marked done are `steps` and no other. */
async function doneSteps(page, steps) {
  await expect(page.locator('#round-header-menu li.wlx-setup-done[data-step]')).toHaveCount(steps.length);
  for (const n of steps) await expect(page.locator(`#round-header-menu li.wlx-setup-done[data-step="${n}"]`)).toHaveCount(1);
}

/** Clicks the header's Start or Stop (its words say which: `action`, "Start" or "Stop") and waits for the page it
  * lands on, `path`; the header's state there. */
async function startStop(page, action, path) {
  const button = page.locator('#round-header-start-stop button.wlx-start-stop');
  // a button with its words, beside the state line (no name of its own besides them)
  await expect(button).toHaveAccessibleName(`${action} the round`);
  await expect(page.locator('#round-header-status #round-header-start-stop')).toHaveCount(1);
  // the POST and the page its redirect loads (the same address as before, on Statistics)
  await Promise.all([page.waitForNavigation(), button.click()]);
  await expect(page).toHaveURL((url) => url.pathname === path);
  return page.locator('#round-header-state');
}

/** The page's and the window's widths, and what is past the window when the page is wider: the five innermost elements
  * whose right edge is past it (no element inside them is), as "tag#id.classes width", computed in the page. */
function pageWidths(page) {
  return page.evaluate(() => {
    const window_ = document.documentElement.clientWidth;
    const past = [...document.body.querySelectorAll('*')].filter((el) => {
      const r = el.getBoundingClientRect();
      return r.width > 0 && r.right > window_ + 1;
    });
    const innermost = past.filter((el) => !past.some((other) => other !== el && el.contains(other)));
    const name = (el) => `${el.tagName.toLowerCase()}${el.id ? `#${el.id}` : ''}` +
      `${[...el.classList].map((c) => `.${c}`).join('')} ${Math.round(el.getBoundingClientRect().width)}px`;
    return { page: document.documentElement.scrollWidth, window: window_, past: innermost.slice(0, 5).map(name) };
  });
}

/** Chromium: the header scanned for accessibility (the rules of the page tour, pages.spec.js); a serious or critical
  * finding fails the test. Its findings are attached to the report. */
async function scanHeader(page, browserName, testInfo, name) {
  if (browserName !== 'chromium') return;
  const results = await new AxeBuilder({ page }).include('#round-header')
    .withTags(['wcag2a', 'wcag2aa', 'wcag21a', 'wcag21aa']).analyze();
  const found = results.violations.map((v) => ({ rule: v.id, impact: v.impact, help: v.help,
    targets: v.nodes.slice(0, 5).map((n) => n.target.join(' ')) }));
  await testInfo.attach(`accessibility of the header: ${name}`, { body: JSON.stringify(found, null, 1), contentType: 'application/json' });
  expect(found.filter((v) => ['serious', 'critical'].includes(v.impact)), `${name}: serious or critical findings in the header`).toEqual([]);
}

test.describe('an admin', () => {
  test.use({ role: 'admin' });

  test('sets a round up through the menu\'s three numbered steps, the header saying where it is, distributes it, and starts and stops it from the header',
    { tag: ['@A-42'] }, async ({ page, fixture, browserName }) => {
      test.setTimeout(240_000);
      const name = `Menu ${browserName} ${Date.now()}`;
      const heading = `Round “${name}”`;
      const state = page.locator('#round-header-state');

      // the new-round form: "Add round", the three steps with File rules current and none a link, no state, no button
      await page.goto(`/admin/rounds/new?contestId=${fixture.contestId}`);
      await expect(page.locator('h1')).toHaveCount(1);
      await expect(page.locator('h1#round-header-name')).toHaveText('Add round');
      await expect(state).toHaveCount(0);
      await expect(page.locator('#round-header-menu li[data-step]')).toHaveCount(3);
      await current(page, 'rules', 'step');
      await expect(page.locator('#round-header-menu a:not(.help-link)')).toHaveCount(0);
      await doneSteps(page, []);
      await expect(page.locator('#round-header form')).toHaveCount(0);
      // the header's help: the menu's after the name, the setup's steps' after the steps
      await expect(page.locator('#round-header-name ~ a.help-link')).toHaveAttribute('data-help-topic', 'round-menu');
      await expect(page.locator('#round-header-menu a.help-link')).toHaveAttribute('data-help-topic', 'setup-steps');

      // saved: Matching files (step 2), once its files are found the round waits at step 3
      const roundId = await createRound(page, fixture.contestId, name, { monuments: ONE });
      const paths = { rules: `/admin/rounds/${roundId}/rules`, files: `/admin/rounds/${roundId}/files`,
        jurors: `/admin/rounds/${roundId}/jurors`, stat: `/roundstat/${roundId}` };
      await matched(page, roundId);
      await expect(page.locator('h1')).toHaveCount(1);
      await expect(page.locator('h1#round-header-name')).toHaveText(heading);
      await expect(page).toHaveTitle(`Matching files: round “${name}”`);
      await expect(state).toHaveText(SETTING_UP_3);
      await current(page, 'files', 'step');
      await tabsAre(page, ['rules', 'files', 'jurors', 'stat']);
      await expect(page.locator('#round-header-menu li.wlx-setup-done[data-step="1"]')).toHaveCount(1);
      await expect(page.locator('#round-header-menu li.wlx-setup-done[data-step="3"]')).toHaveCount(0);
      // Statistics: a fourth tab without a number
      await expect(page.locator('#round-header-menu li[data-tab="stat"]')).not.toHaveAttribute('data-step', /.*/);
      await isLink(page, 'jurors');
      // no Start before the round is given out; the setup's steps' help on the state line, the menu's after the name
      await expect(page.locator('#round-header form')).toHaveCount(0);
      await expect(page.locator('#round-header-name ~ a.help-link')).toHaveAttribute('data-help-topic', 'round-menu');
      await expect(page.locator('#round-header-state ~ a.help-link')).toHaveAttribute('data-help-topic', 'setup-steps');

      // 1 File rules, by its numbered tab: the round form
      await page.locator('#round-header-menu li[data-step="1"] a').click();
      await expect(page).toHaveURL((url) => url.pathname === `/admin/rounds/${roundId}/rules`);
      await expect(page.locator('h1#round-header-name')).toHaveText(heading);
      await expect(page).toHaveTitle(`File rules: round “${name}”`);
      await expect(state).toHaveText(SETTING_UP_3);
      await current(page, 'rules', 'step');
      await isLink(page, 'files');
      await isLink(page, 'jurors');

      // 2 Matching files, by its numbered tab
      await page.locator('#round-header-menu li[data-step="2"] a').click();
      await expect(page).toHaveURL((url) => url.pathname === paths.files);
      await expect(state).toHaveText(SETTING_UP_3);
      await current(page, 'files', 'step');

      // 3 Jurors and voting, by its numbered tab: the jurors form
      await page.locator('#round-header-menu li[data-step="3"] a').click();
      await expect(page).toHaveURL((url) => url.pathname === paths.jurors);
      await expect(page.locator('h1#round-header-name')).toHaveText(heading);
      await expect(page).toHaveTitle(`Jurors and voting: round “${name}”`);
      await expect(state).toHaveText(SETTING_UP_3);
      await current(page, 'jurors', 'step');
      await expect(page.locator('#round-header-menu li.wlx-setup-done[data-step="1"]')).toHaveCount(1);
      await expect(page.locator('#round-header-menu li.wlx-setup-done[data-step="2"]')).toHaveCount(1);
      await expect(page.locator('#round-jurors-form')).toBeVisible();

      // two jurors no other test signs in as, one per file: Distribute gives the files out and lands on Statistics
      await distribute(page, roundId);

      // given out: the tabs no longer numbered, Statistics current, the round Active with its Stop in the header
      await expect(page.locator('h1#round-header-name')).toHaveText(heading);
      await expect(state).toHaveText('Active');
      await expect(page.locator('#round-header-menu li[data-step]')).toHaveCount(0);
      await current(page, 'stat', 'page');
      await tabsAre(page, ['rules', 'files', 'jurors', 'stat']);
      for (const tab of ['rules', 'files', 'jurors']) await isLink(page, tab);
      await expect(page.locator('#round-header-state ~ a.help-link')).toHaveCount(0);
      await expect(page.locator('#round-header-name ~ a.help-link')).toHaveAttribute('data-help-topic', 'round-menu');

      // Stop and Start from the header on Statistics: each lands on Statistics, with the round's new state
      await expect(await startStop(page, 'Stop', paths.stat)).toHaveText('Inactive');
      await current(page, 'stat', 'page');
      await expect(await startStop(page, 'Start', paths.stat)).toHaveText('Active');
      await current(page, 'stat', 'page');

      // Stop from the header on Matching files (its tab): lands there, the round stopped (as this test leaves it)
      await page.locator('#round-header-tab-files').click();
      await expect(page).toHaveURL((url) => url.pathname === paths.files);
      await current(page, 'files', 'page');
      await expect(await startStop(page, 'Stop', paths.files)).toHaveText('Inactive');
      await current(page, 'files', 'page');
      await expect(page).toHaveTitle(`Matching files: round “${name}”`);
    });

  test('keeps Jurors and voting as text, with its reason, while no file matches the round', { tag: ['@A-42'] },
    async ({ page, fixture, browserName }) => {
      test.setTimeout(120_000);
      const name = `Menu none ${browserName} ${Date.now()}`;
      // no file: it leaves out the files of the fixture's two rounds, which hold every file of the contest (a filter
      // that gives the round no track of its own)
      const roundId = await createRound(page, fixture.contestId, name, { leaveOut: [fixture.roundBinaryId, fixture.roundRatingId] });
      // read once its search has ended (no job of its own reloads its pages then): step 2, Jurors and voting not a link
      await matched(page, roundId);
      await expect(page.locator('#round-review-match')).toHaveAttribute('data-in', '0');
      for (const path of [`/admin/rounds/${roundId}/files`, `/admin/rounds/${roundId}/rules`, `/roundstat/${roundId}`]) {
        await page.goto(path);
        await expect(page.locator('#round-header-state'), path).toHaveText(SETTING_UP_2);
        const jurors = page.locator('span#round-header-tab-jurors');
        await expect(jurors, path).toHaveCount(1);
        // its reason read once, by a screen reader (no title to read it twice)
        await expect(jurors).not.toHaveAttribute('title');
        await expect(page.locator('#round-header-menu .wlx-round-header-menu-why')).toHaveText(`(${NOT_YET})`);
        await expect(jurors).not.toHaveAttribute('aria-current');
        await expect(page.locator('#round-header-menu a[href*="/jurors"]')).toHaveCount(0);
      }
    });

  // Review Focus 5: the name wraps, the tabs wrap inside their bar, nothing widens the page. The four tabs' pages, Round
  // info and Matching files' Disqualified tab while the round is set up; then, given out, File rules with its Stop, Edit source and
  // filters and a preview of a change (both open only once a round is given out). Matching files' List lines tab is not
  // here: the fixture has no file list outside the guides' screenshot mode, and a list (also a preview's proposed one)
  // is looked up on Commons. Round
  // info's Stop (File rules' since design D, step 5) lands back on File rules, and the round is left stopped, as the first test leaves its own
  test('fits a round named with 200 characters without a space into a 390 px and a 1366 px window on each of its pages, and stops it from File rules\' header',
    { tag: ['@A-42'] }, async ({ page, fixture, browserName }, testInfo) => {
      test.setTimeout(420_000);
      const start = `Long${browserName}${Date.now()}`;
      const name = start + 'x'.repeat(200 - start.length);
      expect(name).toHaveLength(200);
      const roundId = await createRound(page, fixture.contestId, name, { monuments: ONE });
      await matched(page, roundId);
      const rules = `/admin/rounds/${roundId}/rules`;
      /** Each page at 390 and 1366 px: one h1, the round's; nothing past the window; the header scanned at 1366 px. */
      async function fits(pages, state) {
        for (const width of [390, 1366]) {
          await page.setViewportSize({ width, height: 900 });
          for (const [tab, path] of pages) {
            const where = `${tab} at ${width} px`;
            // (no job of the round's own runs: none reloads its pages, testing practices §10.4)
            await page.goto(path);
            await expect(page.locator('h1'), `${where}: one h1`).toHaveCount(1);
            await expect(page.locator('h1#round-header-name'), where).toHaveText(`Round “${name}”`);
            const widths = await pageWidths(page);
            expect(widths.page, `${where}: nothing scrolls sideways; past the window: ${widths.past.join('; ') || 'none found'}`)
              .toBeLessThanOrEqual(widths.window);
            // the header and the menu inside the window
            const box = await page.locator('#round-header').boundingBox();
            expect(box.x + box.width, `${where}: the header inside the window`).toBeLessThanOrEqual(widths.window + 1);
            await testInfo.attach(`the header, ${where}`, { body: await page.locator('#round-header').screenshot(), contentType: 'image/png' });
            if (width === 1366) await scanHeader(page, browserName, testInfo, `${tab}, ${state}`);
          }
        }
      }
      await fits([
        ['File rules', rules],
        ['Matching files', `/admin/rounds/${roundId}/files`],
        ['Jurors and voting', `/admin/rounds/${roundId}/jurors`],
        ['Statistics', `/roundstat/${roundId}`],
        ['Matching files, Disqualified tab', `/admin/rounds/${roundId}/files?tab=dq`],
      ], 'a round being set up');

      // given out to two jurors no other test signs in as; a preview of a change that changes nothing (its source as
      // it is), from File rules' Which files (the source edit page's form since task B5 of
      // docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md), read once its job has ended
      await distribute(page, roundId);
      await page.goto(rules);
      await page.getByRole('button', { name: 'Preview the change' }).click();
      await expect(page).toHaveURL((url) => /\/source\/preview\/\d+$/.test(url.pathname));
      const preview = new URL(page.url()).pathname;
      await expect(async () => {
        await page.goto(preview);
        await expect(page.locator('#round-source-preview-counts')).toBeVisible({ timeout: 1_000 });
      }).toPass({ timeout: 120_000, intervals: [500, 1_000, 2_000] });
      await fits([
        ['File rules', rules],
        ['the preview', preview],
      ], 'a round given out');
      // the preview, reloaded by its path alone (no origin): Matching files marked, a link, where its Back goes without
      // an origin; no button in its header
      await markedLink(page, 'files');
      await expect(page.locator('#round-header form')).toHaveCount(0);

      // File rules (Round info's page went with design D, step 5): its own tab as text; Stop from its header lands back on it
      await page.goto(rules);
      await current(page, 'rules', 'page');
      await expect(page.locator('#round-header-state')).toHaveText('Active');
      await expect(await startStop(page, 'Stop', rules)).toHaveText('Inactive');
      await current(page, 'rules', 'page');
      // given out: each section its own form, Which files the one with the round form's id (task B5)
      await expect(page.locator('form#round-form')).toHaveCount(1);
      await expect(page.locator('form#round-rules-name-form')).toHaveCount(1);
    });
});

test.describe('an organizer', () => {
  test.use({ role: 'organizer' });

  // The bar of rounds' wrapping rule (main.css .wlx-round-tabs): only a tab wider than the bar wraps its name; an
  // ordinary tab keeps its width, its name on one line, never squeezed and broken mid-word. The fixture contest's
  // statistics at 1366 px, its tabs with names of up to 40 characters (the long names other tests leave are wider than
  // the bar and may wrap). And the text the round pages wrap inside its element (lineage links, change lists,
  // flashes) is never wider than that element.
  test('keeps every ordinary tab of the bar of rounds on one line at 1366 px, its name not wider than its tab', { tag: ['@O-07'] },
    async ({ page, fixture }) => {
      await page.setViewportSize({ width: 1366, height: 900 });
      await page.goto(`/roundstat/${fixture.roundBinaryId}`);
      await expect(page.locator('#round-stat-rounds .page-item[data-round] .wlx-round-tab-name').first()).toBeVisible();
      const tabs = await page.locator('#round-stat-rounds .page-item[data-round] > .page-link').evaluateAll((links) =>
        links.map((a) => {
          const name = a.querySelector('.wlx-round-tab-name');
          const range = document.createRange();
          range.selectNodeContents(name);
          const lines = new Set([...range.getClientRects()].filter((r) => r.width > 0).map((r) => Math.round(r.top))).size;
          return { name: name.textContent, lines, height: a.getBoundingClientRect().height,
            text: range.getBoundingClientRect().width, box: name.getBoundingClientRect().width + 0.5 };
        }));
      const ordinary = tabs.filter((t) => t.name.length <= 40);
      expect(ordinary.length, 'the fixture\'s rounds have tabs').toBeGreaterThan(1);
      const oneLine = Math.min(...ordinary.map((t) => t.height));
      for (const t of ordinary) {
        expect(t.lines, `"${t.name}": its name on one line`).toBe(1);
        expect(Math.abs(t.height - oneLine), `"${t.name}": as high as a one-line tab`).toBeLessThanOrEqual(1);
        expect(t.text, `"${t.name}": its text not wider than its box`).toBeLessThanOrEqual(t.box);
      }
      const wrapped = await page.locator('#round-links > li, .round-juror-change, .round-setting-change').evaluateAll((els) =>
        els.map((el) => ({ id: el.id || el.className, over: el.scrollWidth - el.clientWidth })));
      for (const w of wrapped) expect(w.over, `${w.id}: its text inside it`).toBeLessThanOrEqual(1);
    });

  test('moves between a round\'s Statistics, Matching files and File rules (read only) by the menu, and from Matching files\' Disqualified tab back to its first tab, with no Jurors and voting tab and no Start or Stop',
    { tag: ['@O-13'] }, async ({ page, fixture }) => {
      const id = fixture.roundBinaryId;
      await page.goto(`/roundstat/${id}`);
      await tabsAre(page, ['rules', 'files', 'stat']);
      await current(page, 'stat', 'page');
      await expect(page.locator('#round-header-tab-jurors')).toHaveCount(0);
      await expect(page.locator('#round-header form, #round-header-start-stop, #round-header-release, #round-header-abandon')).toHaveCount(0);

      // Matching files, by its tab
      await page.locator('#round-header-tab-files').click();
      await expect(page).toHaveURL((url) => url.pathname === `/admin/rounds/${id}/files`);
      await expect(page).toHaveTitle(/^Matching files: round /);
      await current(page, 'files', 'page');
      await tabsAre(page, ['rules', 'files', 'stat']);
      await expect(page.locator('#round-header form, #round-header-start-stop')).toHaveCount(0);

      // File rules, read: its sections without a form (design D, step 5)
      await page.locator('#round-header-tab-rules').click();
      await expect(page).toHaveURL((url) => url.pathname === `/admin/rounds/${id}/rules`);
      await expect(page.locator('h1')).toHaveCount(1);
      // under the round's header (design D, step 3, part 2): File rules is this page for an organizer, as text
      await current(page, 'rules', 'page');
      await tabsAre(page, ['rules', 'files', 'stat']);
      await expect(page.locator('h2#round-rules-name-heading')).toHaveText('Name and track');
      await expect(page.locator('#round-frame form')).toHaveCount(0);
      await expect(page.getByRole('link', { name: 'Edit', exact: true })).toHaveCount(0);
      await expect(page.locator('#round-header form, #round-header-start-stop, #round-header-release, #round-header-abandon')).toHaveCount(0);

      // Disqualified files, now Matching files' Disqualified tab (design D, step 4, part 2): its three tabs, Matching files
      // current as text (the page's own), no button in the header, its first section's heading under the page's tabs;
      // back to the first tab of files by the page's own tabs
      await page.goto(`/admin/rounds/${id}/files?tab=dq`);
      await expect(page.locator('h1')).toHaveCount(1);
      await tabsAre(page, ['rules', 'files', 'stat']);
      await current(page, 'files', 'page');
      await expect(page.locator('#round-header form, #round-header-start-stop')).toHaveCount(0);
      await expect(page.locator('#round-review-tab-dq')).toHaveAttribute('aria-current', 'page');
      await expect(page.locator('h2#coi')).toHaveText(/^Conflicts of interest in the round/); // then its help link's hidden words
      await page.locator('#round-review-tab-in').click();
      await expect(page).toHaveURL((url) => url.pathname === `/admin/rounds/${id}/files` && !url.search.includes('tab='));
      await current(page, 'files', 'page');

      // and back to Statistics by its tab
      await page.goto(`/admin/rounds/${id}/files`);
      await page.locator('#round-header-tab-stat').click();
      await expect(page).toHaveURL((url) => url.pathname === `/roundstat/${id}`);
      await current(page, 'stat', 'page');
    });
});
