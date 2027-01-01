// Criteria controls on the Jurors step: rating-dependent visibility, keyboard interaction,
// the catalogue link and the form without JavaScript; the vote type and the highest rate's box (2026-12-01). Each test creates a round held in review,
// in the round setup contest (UiShotsServer's roundSetup, as its admin), not the fixture's, so that no round job of its
// own reloads the fixture contest's pages (testing practices §10.4).
// Criteria are turned off in production (rounds.criteria.enabled = false, services.CriteriaSwitch);
// the server here runs the tests' configuration, which turns them on, so these test the feature
// as it works once turned back on (the off state: controllers.round.edit.form.CriteriaOffSpec).
import { test, expect } from '../lib/fixtures.js';
import { openCollapse, signIn } from '../lib/actions.js';

test.describe(() => {
  test.use({ role: 'roundSetupAdmin' });
  test.skip(({ fixture }) => !fixture.roundSetup, 'no round setup contest in the guides\' screenshot mode');
  test.setTimeout(180_000);

  const formPath = (f) => `/admin/rounds/new?contestId=${f.roundSetup.contestId}`;

  /** Create a round, wait for its files, and open its Jurors step. `scripts`: false where the page runs none. */
  async function openJurors(page, fixture, scripts = true) {
    await page.goto(formPath(fixture));
    await page.getByLabel('Round name (optional)').fill(`Criteria ${Date.now()} ${Math.random()}`);
    await page.getByRole('radio', { name: /^All contest files/ }).check();
    await page.locator('#round-form-save-find').click();
    await expect(page).toHaveURL((url) => /^\/admin\/rounds\/\d+\/files$/.test(url.pathname));
    const roundId = new URL(page.url()).pathname.split('/')[3];
    const jurorsPath = `/admin/rounds/${roundId}/jurors`;
    if (scripts) {
      // its files found (a background job): the page the save lands on reloads itself as the job ends (job-status.js)
      // and then says how many match; no page is opened meanwhile (testing practices §10.4)
      await expect(page.locator('#round-review-match')).toBeVisible({ timeout: 90_000 });
      await page.goto(jurorsPath);
      await expect(page.locator('select#voteType')).toBeVisible();
    } else {
      // without script nothing on the page reloads it: the test opens the jurors form again until it is there
      await expect(async () => {
        await page.goto(jurorsPath);
        await expect(page.locator('select#voteType')).toBeVisible({ timeout: 1_000 });
      }).toPass({ timeout: 90_000, intervals: [500, 1000, 2000] });
    }
  }

  async function openCriteria(page, fixture) {
    await openJurors(page, fixture);
    await page.getByLabel('Vote type').selectOption('rated');
    await page.getByLabel('Highest rate').fill('10');
    await openCollapse(page.locator('#headingCriteria a.wlx-card-toggle'));
  }

  test('opening the criteria catalogue keeps the chosen rating and criterion', { tag: '@A-01' }, async ({ page, fixture }) => {
    await openCriteria(page, fixture);
    await page.getByRole('button', { name: 'Add criteria' }).click();
    await page.locator('#criteria_0').selectOption({ index: 1 });
    const criterion = await page.locator('#criteria_0').inputValue();

    const [catalogue] = await Promise.all([
      page.context().waitForEvent('page'),
      page.getByRole('link', { name: /^Criteria catalogue/ }).click(),
    ]);
    await expect(catalogue).toHaveURL((url) => url.pathname === '/admin/criteria');
    await catalogue.close();
    await expect(page).toHaveURL((url) => /\/jurors$/.test(url.pathname));
    await expect(page.locator('#criteria_0')).toHaveValue(criterion);
    await expect(page.locator('#voteType')).toHaveValue('rated');
    await expect(page.locator('#maxRate')).toHaveValue('10');
  });

  test('start with "Add criteria" only; add, choose and remove criteria, the focus following', { tag: '@A-01' }, async ({ page, fixture }) => {
    await openCriteria(page, fixture);
    const selects = page.locator('#round-criteria-selects select');
    await expect(selects).toHaveCount(10);
    await expect(page.locator('#round-criteria-selects select:visible')).toHaveCount(0);
    const add = page.getByRole('button', { name: 'Add criteria' });
    await expect(add).toBeVisible();

    await add.click();
    await expect(page.locator('#criteria_0')).toBeVisible();
    await expect(page.locator('#criteria_0')).toBeFocused();
    const another = page.getByRole('button', { name: 'Add another criterion' });
    await expect(another).toBeVisible();
    await page.locator('#criteria_0').selectOption({ index: 1 });
    const first = await page.locator('#criteria_0').inputValue();
    // a criteria round has no worst mark
    await expect(page.locator('#round-worst-mark')).toBeHidden();

    await another.click();
    await expect(page.locator('#criteria_1')).toBeFocused();
    await page.locator('#criteria_1').selectOption({ index: 2 });
    const second = await page.locator('#criteria_1').inputValue();
    await expect(page.locator('#round-criteria-selects select:visible')).toHaveCount(2);

    // the first removed: the second moves up into its place, which gets the focus
    await page.getByRole('button', { name: 'Remove criterion 1', exact: true }).click();
    await expect(page.locator('#round-criteria-selects select:visible')).toHaveCount(1);
    await expect(page.locator('#criteria_0')).toHaveValue(second);
    await expect(page.locator('#criteria_0')).toBeFocused();
    expect(second).not.toBe(first);

    // the last removed: back to "Add criteria", focused, and the worst mark back
    await page.getByRole('button', { name: 'Remove criterion 1', exact: true }).click();
    await expect(page.locator('#round-criteria-selects select:visible')).toHaveCount(0);
    await expect(add).toBeFocused();
    await expect(page.locator('#round-worst-mark')).toBeVisible();
  });

  test('add up to ten criteria by keyboard: Tab past each remove button to the add button, Enter', { tag: '@A-01' }, async ({ page, fixture }) => {
    await openCriteria(page, fixture);
    await page.getByRole('button', { name: 'Add criteria' }).focus();
    await page.keyboard.press('Enter');
    for (let i = 1; i < 10; i++) {
      await expect(page.locator(`#criteria_${i - 1}`)).toBeFocused();
      await page.keyboard.press('Tab');
      await expect(page.getByRole('button', { name: `Remove criterion ${i}`, exact: true })).toBeFocused();
      await page.keyboard.press('Tab');
      await expect(page.getByRole('button', { name: 'Add another criterion' })).toBeFocused();
      await page.keyboard.press('Enter');
    }
    await expect(page.locator('#criteria_9')).toBeFocused();
    await expect(page.locator('#round-criteria-selects select:visible')).toHaveCount(10);
    await expect(page.locator('#criteria-add-row')).toBeHidden();
  });

  test('the highest rate shows for Rating only, with the criteria and the worst mark, and is sent', { tag: '@A-01' }, async ({ page, fixture }) => {
    await openJurors(page, fixture);
    const voteType = page.getByLabel('Vote type');
    const max = page.getByRole('spinbutton', { name: 'Highest rate' });
    // a new round is yes/no: no box, no criteria, no worst mark
    await expect(voteType).toHaveValue('binary');
    await expect(max).toBeHidden();
    await expect(page.locator('#round-criteria')).toBeHidden();
    await expect(page.locator('#round-worst-mark')).toBeHidden();
    await voteType.selectOption('rated');
    await expect(max).toBeVisible();
    await expect(max).toHaveAttribute('min', '3');
    await expect(max).toHaveAttribute('max', '20');
    await expect(max).toHaveAccessibleDescription('Rates go from 1 to this number (3–20).');
    // the steppers sit at the box's end: the browsers draw them inside the padding, so the end padding is small
    // (main.css .wlx-max-rate; Bootstrap's .75rem left a gap, the maintainer's test of 2026-12-01)
    expect(await max.evaluate((el) => parseFloat(getComputedStyle(el).paddingInlineEnd))).toBeLessThanOrEqual(4);
    await expect(page.locator('#round-criteria')).toBeVisible();
    await expect(page.locator('#round-worst-mark')).toBeVisible();
    // prefilled with 5 (no rated previous round; the maintainer's decision of 2026-12-01); the browser's stepper
    await expect(max).toHaveValue('5');
    await max.focus();
    await page.keyboard.press('ArrowUp');
    await expect(max).toHaveValue('6');
    await page.keyboard.press('ArrowDown');
    await page.keyboard.press('ArrowDown');
    await expect(max).toHaveValue('4');
    await voteType.selectOption('comments');
    await expect(max).toBeHidden();
    await expect(page.locator('#round-criteria')).toBeHidden();
    await voteType.selectOption('rated');
    // outside 3 to 20: the browser's own check (the server refuses it too, RatingChoice)
    await max.fill('21');
    expect(await max.evaluate((el) => el.validity.rangeOverflow)).toBe(true);
    await max.fill('12');
    expect(await max.evaluate((el) => el.validity.valid)).toBe(true);
    // what Distribute posts (not sent here: it would give the contest's jurors a round)
    const sent = () => page.locator('#round-jurors-form').evaluate((form) => {
      const data = new FormData(form);
      return [data.getAll('voteType'), data.getAll('maxRate')];
    });
    expect(await sent()).toEqual([['rated'], ['12']]);
    await voteType.selectOption('binary');
    expect(await sent()).toEqual([['binary'], []]);
  });

  test.describe('without script', () => {
    test.use({ javaScriptEnabled: false });

    test("show the highest rate's box for every vote type, with its help", { tag: '@A-01' }, async ({ page, fixture }) => {
      await openJurors(page, fixture, false);
      await expect(page.getByLabel('Vote type')).toHaveValue('binary');
      const max = page.getByRole('spinbutton', { name: 'Highest rate' });
      await expect(max).toBeVisible();
      await expect(max).toHaveAccessibleDescription('Rates go from 1 to this number (3–20).');
    });

    test('show all ten selects and no add button', { tag: '@A-01' }, async ({ page, fixture }) => {
      await openJurors(page, fixture, false);
      // without script the collapsed section can't open: its selects are in the page, not shown
      const selects = page.locator('#round-criteria-selects select');
      await expect(selects).toHaveCount(10);
      await expect(page.locator('#round-criteria-selects [hidden]')).toHaveCount(0);
      await expect(page.locator('#criteria-add-row')).toHaveAttribute('hidden', '');
      await expect(page.locator('.wlx-criterion-remove')).toHaveCount(0);
    });
  });
});

// A round of one criterion is rated as a rated round (the maintainer's decisions of 2026-11-20):
// its juror's gallery names the criterion once, in the top bar, and has stars under each file,
// which rate the criterion; the large view shows the stored rate on the criterion's stars. This
// engine's juror of the fixture's round of its own (UiShotsServer oneCriterion): a vote of a
// rate other than the file's current one, so a rerun on the same server changes it too.
test.describe('a round of one criterion', () => {
  test('the gallery names the criterion once, its stars rate it, the large view shows it', { tag: '@J-23' }, async ({ contextAs, fixture }) => {
    test.skip(!fixture.oneCriterion, 'no round of one criterion in the guides\' screenshot mode');
    const { roundId, juror } = fixture.oneCriterion;
    const context = await contextAs(null);
    const page = await context.newPage();
    await signIn(page, juror);
    await page.goto(`/byrate/round/${roundId}/user/${juror.id}/page/1`);
    // named once, in the top bar beside the round's name (the own-gallery plan's §3.1)
    await expect(page.locator('nav .wlx-round-criterion')).toHaveText('Rate: Scientific value');
    await expect(page.getByText('Scientific value')).toHaveCount(1);
    const first = page.locator('.wlx-tile').first();
    const stars = first.locator('.rank-line .wlx-tile-stars');
    await expect(stars).toBeVisible();
    await expect(page.locator('.wlx-tile .wlx-tile-stars')).toHaveCount(3);
    const pageId = await first.getAttribute('data-page-id');
    const current = await stars.evaluate((el) => Number(window.jQuery(el).raty('score')) || 0);
    const rate = current === 7 ? 6 : 7;
    const response = page.waitForResponse((r) => r.request().method() === 'POST' && r.url().includes('/rate/round/'));
    await stars.locator(`[data-alt="${rate}"]`).click();
    const answer = await response;
    expect(answer.status()).toBe(200);
    expect(answer.url()).toContain('?criteria=1');
    await expect(first.locator('.wlx-rate-text')).toHaveText(String(rate));

    // stored: the vote's rate in the gallery after a reload, the criterion's in the large view
    await page.reload();
    await expect(page.locator(`.wlx-tile[data-page-id="${pageId}"] .wlx-rate-text`)).toHaveText(String(rate));
    await page.goto(`/large/round/${roundId}/user/${juror.id}/pageid/${pageId}`);
    await expect(page.locator('.wlx-criterion-name')).toHaveText('Scientific value');
    await expect(page.locator('#rate-number1')).toHaveText(String(rate));
    await context.close(); // also closed by the fixture
  });

  // A catalogue name may be 255 characters long (CriterionJdbc): on a phone it is cut with an
  // ellipsis, whole in its title, and stays within the bar, clear of the account menus. The
  // fixture's name is short, so the page gets a long one in place of it.
  test('a long criterion name is cut on a phone, whole in its title, clear of the account menus', { tag: '@J-23' }, async ({ contextAs, fixture }) => {
    test.skip(!fixture.oneCriterion, 'no round of one criterion in the guides\' screenshot mode');
    const { roundId, juror } = fixture.oneCriterion;
    const context = await contextAs(null, { viewport: { width: 390, height: 844 } });
    const page = await context.newPage();
    await signIn(page, juror);
    await page.goto(`/byrate/round/${roundId}/user/${juror.id}/page/1`);
    const named = page.locator('nav .wlx-round-criterion');
    await expect(named).toHaveAttribute('title', 'Rate: Scientific value');
    const long = "Rate: Історична та архітектурна цінність пам'ятки";
    await named.evaluate((el, text) => {
      el.title = text;
      (el.querySelector('.wlx-truncate') ?? el).textContent = text;
    }, long);
    await expect(named).toHaveAttribute('title', long);
    // within the window and clear of the account menus
    const box = await named.boundingBox();
    const width = await page.evaluate(() => document.documentElement.clientWidth);
    expect(box.x + box.width, 'within the window').toBeLessThanOrEqual(width);
    const account = await page.locator('nav .container-fluid > .navbar-nav').last().boundingBox();
    const apart = box.x + box.width <= account.x || box.y + box.height <= account.y || account.y + account.height <= box.y;
    expect(apart, `the name ${JSON.stringify(box)} clear of the account menus ${JSON.stringify(account)}`).toBe(true);
    // cut with an ellipsis
    const text = named.locator('.wlx-truncate');
    const cut = await text.evaluate((el) => ({ overflow: el.scrollWidth > el.clientWidth, ellipsis: getComputedStyle(el).textOverflow }));
    expect(cut).toEqual({ overflow: true, ellipsis: 'ellipsis' });
    await context.close(); // also closed by the fixture
  });
});
