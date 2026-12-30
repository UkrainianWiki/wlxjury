// The round form's cut control (docs/user/round-files.md "The top files (the cut)"; regional winners
// plan §10.4, one control decided 2026-11-26, loaded in place decided 2026-11-26): choosing the round setup contest's
// rated round as the previous round lists every valid cut as "top N · score ≥ X", in order, without leaving the page (cut-list.js posts the form to the cut list and fills the box); a
// filter changed refreshes the list; picking a cut shows "Show this cut in the ratings", which opens the
// rated round's rating view in a new tab at the cut's page, its divider between file N and N + 1
// scrolled into view. "Save and find matching files" then holds the round in review with the cut, and
// its Edit page (a re-apply) has the list again as it opens, the saved cut chosen.
//
// It writes to the round setup contest (UiShotsServer's roundSetup, as its admin, its rated round the previous round:
// every file of the contest, scored by its two jurors), not the fixture's: one round per run, named after the engine
// and the time, left in review (hidden from every juror), as review.spec.js's, so no other test's rounds, menus or
// votes change, and no round job of its own reloads the fixture contest's pages (testing practices §10.4).
// Chromium only: the control is server-rendered, the script is one engine's fetch, the divider
// file-anchor.js's scroll, which the other engines' runs of gallery-back.spec.js cover. The control is
// a Tom Select over the native select (cut-list.js, 2026-12-02): its list opens below the field and is
// searched by typing; the native select, hidden, stays the form's field and is read for the values.
import { test, expect } from '../lib/fixtures.js';

const CUT_LIST = '/admin/rounds/cut-list';

/** The cut list's next answer (a POST to it). */
const cutListAnswer = (page) => page.waitForResponse((r) =>
  r.request().method() === 'POST' && new URL(r.url()).pathname === CUT_LIST, { timeout: 60_000 });

test.describe('the cut control', () => {
  test.use({ role: 'roundSetupAdmin' });
  test.skip(({ fixture }) => !fixture.roundSetup, 'no round setup contest in the guides\' screenshot mode');

  test('lists the cuts in place, refreshes them, shows one in the ratings, saves it, and lists them again on Edit',
    { tag: ['@A-16', '@A-01'] }, async ({ page, fixture, browserName, context }) => {
      test.skip(browserName !== 'chromium', 'one engine: a server-rendered control and one fetch');
      test.setTimeout(240_000);
      const name = `Cut list ${browserName} ${Date.now()}`;
      await page.goto(`/admin/rounds/new?contestId=${fixture.roundSetup.contestId}`);
      await page.getByLabel('Round name (optional)').fill(name);
      // the previous rounds and the cut are the Previous round(s) source's own fields (R1)
      await page.getByRole('radio', { name: 'Previous round(s)' }).check();
      // no previous round: no list, no "Choose N", nothing asked for
      await expect(page.locator('#topImages-choose')).toHaveCount(0);
      await expect(page.locator('#topImages_help')).toHaveText('Choose the previous rounds first.');
      // a marker that a navigation would lose
      await page.evaluate(() => { window.cutListMarker = 1; });

      // the rated round as the previous round (its Tom Select keeps the native select in step)
      const first = cutListAnswer(page);
      await page.evaluate((prev) => {
        const select = document.querySelector('select#previousRound');
        for (const o of select.options) o.selected = (o.value === String(prev));
        select.dispatchEvent(new Event('change', { bubbles: true }));
      }, fixture.roundSetup.ratedRoundId);
      expect((await first).status()).toBe(200);

      const control = page.locator('select#topImages');
      // the enhanced control, named by the field's label; by its id, as the native select it hides is a
      // combo box of that name too (select-labels.js names it for screen readers)
      const combo = page.locator('#topImages-ts-control');
      await expect(combo).toBeVisible();
      await expect(combo).toHaveRole('combobox');
      await expect(combo).toHaveAccessibleName('Number of top files from the previous rounds');
      await expect(control).toHaveAccessibleName('Number of top files from the previous rounds');
      expect(await page.evaluate(() => window.cutListMarker)).toBe(1);
      const status = page.locator('#top-n-status');
      await expect(status).toHaveAttribute('aria-live', 'polite');
      await expect(status).toHaveText(/^Cuts available: [\d,]+$/);
      // "No top N" first and chosen; every other option a cut "top N · score ≥ X"
      await expect(control).toHaveValue('');
      await expect(control.locator('option').first()).toHaveText('No top N: all matching files');
      const texts = await control.locator('option[value]:not([value=""])').allTextContents();
      expect(texts.length).toBeGreaterThan(1);
      for (const text of texts) expect(text).toMatch(/^top [\d,]+ · score ≥ \d+(\.\d+)?$/);
      await expect(control.locator('optgroup')).toHaveCount(0);
      // the round keeps the files scoring at least the cut's score, by default
      await expect(page.getByRole('radio', { name: 'the files scoring at least the cut’s score' })).toBeChecked();

      // a filter changed (conflicts of interest kept in): the list asked for again, still in place
      const refreshed = cutListAnswer(page);
      await page.locator('#excludeCoi').uncheck();
      expect((await refreshed).status()).toBe(200);
      await expect(combo).toBeVisible();
      await expect(status).toHaveText(/^Cuts available: [\d,]+$/);
      expect(await page.evaluate(() => window.cutListMarker)).toBe(1);
      const back = cutListAnswer(page);
      await page.locator('#excludeCoi').check();
      await back;
      await expect(status).toHaveText(/^Cuts available: [\d,]+$/);

      // no cut chosen: no link; a cut chosen: the link to the rated round's rating view
      const link = page.locator('#top-n-cut-link');
      await expect(link).toBeHidden();
      const cut = control.locator('option[value]:not([value=""])').first();
      const n = Number(await cut.getAttribute('value'));
      const cutText = await cut.textContent();
      // chosen in the enhanced control: its list opens below the field, the cut found by typing its N
      // the field clicked, not its input: Tom Select moves a single select's input off-screen while it
      // holds a choice and isn't focused (input-hidden), so a click on the input never lands
      await page.locator('#topImages_field .ts-control').click();
      const listbox = page.locator('#topImages-ts-dropdown');
      await expect(listbox).toBeVisible();
      const field = await page.locator('#topImages_field .ts-control').boundingBox();
      const list = await listbox.boundingBox();
      expect(list.y).toBeGreaterThanOrEqual(field.y + field.height - 1);
      await combo.pressSequentially(String(n));
      await listbox.locator(`[role="option"][data-value="${n}"]`).click();
      // the pick closes the list for good: a search still pending from the typing opened it again over the
      // link (CI, 2026-12-05), and the link's click below then landed on the list
      await expect(listbox).toBeHidden();
      await expect(control).toHaveValue(String(n));
      await expect(page.locator('#topImages_field .ts-control .item')).toHaveText(cutText);
      await expect(link).toBeVisible();
      await expect(link).toHaveAttribute('target', '_blank');
      await expect(link).toHaveAttribute('href',
        new RegExp(`^/byrate/round/${fixture.roundSetup.ratedRoundId}/user/0/page/${Math.floor((n - 1) / 15) + 1}\\?sort=rate&cut=${n}#cut$`));

      const [ratings] = await Promise.all([context.waitForEvent('page'), link.click()]);
      await ratings.waitForLoadState('load');
      const divider = ratings.locator('div.wlx-cut-divider');
      await expect(divider).toHaveCount(1);
      await expect(divider).toHaveText(new RegExp(`^Cut: top ${n.toLocaleString('en-US')} · score ≥ \\d+(\\.\\d+)?$`));
      await expect(divider).toBeInViewport();
      // between file N and N + 1 of the page: after (N - 1) % 15 + 1 tiles
      const before = await divider.evaluate((d) => {
        let count = 0;
        for (let e = d.previousElementSibling; e; e = e.previousElementSibling) if (e.matches('.wlx-tile')) count += 1;
        return count;
      });
      expect(before).toBe(((n - 1) % 15) + 1);
      await ratings.close();

      // saved with the cut: held in review
      await page.getByRole('button', { name: 'Save and find matching files' }).click();
      await expect(page).toHaveURL((url) => /^\/admin\/rounds\/\d+\/files$/.test(url.pathname), { timeout: 60_000 });
      const roundId = /^\/admin\/rounds\/(\d+)\/files$/.exec(new URL(page.url()).pathname)[1];
      // its files found (a background job): the review page reloads itself as the job ends (job-status.js) and then
      // says how many match; no page is opened meanwhile (testing practices §10.4)
      await expect(page.locator('#round-review-match')).toBeVisible({ timeout: 90_000 });

      // its Edit page (a re-apply): the list asked for as it opens, the saved cut chosen
      const onOpen = cutListAnswer(page);
      await page.goto(`/admin/rounds/${roundId}/rules`);
      expect((await onOpen).status()).toBe(200);
      await expect(page.getByRole('button', { name: 'Re-apply filters' })).toBeVisible();
      await expect(page.locator('select#topImages')).toHaveValue(String(n));
      await expect(page.locator('#top-n-status')).toHaveText(/^Cuts available: [\d,]+$/);
    });

  // A held threshold no file reaches (as a legacy round's form posts it, minAvgRate) needs a pick: the select is
  // `required`, its placeholder chosen. A save without one is stopped by the browser and reported at the Tom
  // Select's control (select-labels.js tomField), not at the native select it hides, where arrow keys changed the
  // posted cut while the control showed none. Both engines: the report is each browser's own. Nothing is saved.
  test('a pick needed: a save without one is reported at the control, nothing is posted',
    { tag: ['@A-16'] }, async ({ page, fixture, browserName }) => {
      test.skip(browserName === 'webkit', 'Chromium and Firefox, the engines the fault was seen in');
      // the cut list asked with a held threshold above every score
      await page.route(`**${CUT_LIST}`, (route) => route.continue({ postData: `${route.request().postData()}&minAvgRate=999` }));
      await page.goto(`/admin/rounds/new?contestId=${fixture.roundSetup.contestId}`);
      await page.getByRole('radio', { name: 'Previous round(s)' }).check();
      const listed = cutListAnswer(page);
      await page.evaluate((prev) => {
        const select = document.querySelector('select#previousRound');
        for (const o of select.options) o.selected = (o.value === String(prev));
        select.dispatchEvent(new Event('change', { bubbles: true }));
      }, fixture.roundSetup.ratedRoundId);
      expect((await listed).status()).toBe(200);
      const control = page.locator('select#topImages');
      const combo = page.locator('#topImages-ts-control');
      await expect(combo).toBeVisible();
      await expect(page.locator('#top-n-held')).toBeVisible();
      await expect(control).toHaveJSProperty('required', true);
      await expect(page.locator('#topImages_field .ts-control .item')).toHaveCount(0);

      const posts = [];
      page.on('request', (r) => {
        if (r.method() === 'POST' && new URL(r.url()).pathname !== CUT_LIST) posts.push(r.url());
      });
      await page.getByRole('button', { name: 'Save and find matching files' }).click();
      // focus on the control, the browser's own message there, the list closed (the message not covered)
      await expect(combo).toBeFocused();
      const message = await control.evaluate((s) => s.validationMessage);
      expect(message).not.toBe('');
      await expect(combo).toHaveJSProperty('validationMessage', message);
      await expect(combo).toHaveAttribute('aria-invalid', 'true');
      await expect(page.locator('#topImages-ts-dropdown')).toBeHidden();
      // a key there is Tom Select's: the native select keeps no cut the control doesn't show
      await page.keyboard.press('ArrowDown');
      await expect(page.locator('#topImages_field .ts-control .item')).toHaveCount(0);
      await expect(control).toHaveJSProperty('selectedIndex', 0);
      await page.keyboard.press('Escape');
      await expect(page).toHaveURL((url) => url.pathname === '/admin/rounds/new');
      expect(posts).toEqual([]);
    });
});
