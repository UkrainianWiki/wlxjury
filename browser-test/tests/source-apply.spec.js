// A running round's source and filters changed (R2b's preview, R4's apply; docs/user/round-files-running.md, "Changing
// the files of a running round"), as the contest's admin: a round of two monuments set up and distributed to
// two jurors no other test signs in as; from its review page the header's File rules tab, its Which files
// form, one monument kept, "Preview the change" lands on the preview page; once the preview's job ends, the
// apply form (the counts, the reason) applies it, the apply's job runs and the page shows what it did; the
// review page shows fewer files and the latest change, whose link the organizer opens read only (no apply
// form). In Chromium an axe-core scan of the preview page with its apply form, and after the apply. A second round's
// upload dates changed in File rules' Which files (docs/user/round-files-running.md, "Upload dates"): the custom
// choice shows its days, Enter in a day posts that form to the preview, the files outside the dates have their tab
// and counts, the apply takes them out, and File rules shows the new dates; the fixture records every file's first
// upload (UiShotsServer), so that nothing asks Commons.
//
// It writes to the round setup contest (UiShotsServer's roundSetup, as its admin), not the fixture's: two rounds per
// engine, named after it, distributed to that contest's two jurors, whom no spec signs in as (as review.spec.js), its
// files then changed; no other test's rounds, menus or votes change, and no round job of its own reloads the fixture
// contest's pages (testing practices §10.4). The fill, the distribute, the preview and the apply are background jobs:
// the page that shows one running polls it and, when it ends, reloads itself (the distribute's goes on to the round's
// statistics); the test waits for that page and opens none itself meanwhile.
import AxeBuilder from '@axe-core/playwright';
import { chooseJurors, signIn } from '../lib/actions.js';
import { test, expect } from '../lib/fixtures.js';

// two monuments of the round setup contest (the fixture's files of them, data/wlm-UA-images-2025.csv), then one of them
const BOTH = '73-250-0001, 21-104-0001';
const ONE = '73-250-0001';

/** The serious or critical axe-core findings of the page (WCAG 2.1 A and AA). */
async function serious(page) {
  const results = await new AxeBuilder({ page }).withTags(['wcag2a', 'wcag2aa', 'wcag21a', 'wcag21aa']).analyze();
  return results.violations.filter((v) => ['serious', 'critical'].includes(v.impact)).map((v) => v.id);
}

/** Waits until `locator` is visible on the page as it is: a page that shows a background job running polls it and
  * reloads itself when the job ends (job-status.js), and then shows the result. The test opens no page meanwhile: a
  * page.goto while the page's own reload is in flight cancels that reload, which Firefox may report as a failed
  * request (`<unknown error>`, not NS_BINDING_ABORTED, when the response had begun). */
async function afterJob(page, locator, timeout = 120_000) {
  await expect(locator).toBeVisible({ timeout });
}

/** Clicks a form's submit button and waits until its POST (path matching `postPath`) has answered 303 and the page
  * it redirects to has loaded: only then may the test open a page itself. A navigation started while the POST or its
  * redirect is in flight cancels it, and WebKit sends a form's POST later than the other engines (the apply, or the
  * distribute, then never ran). The page's own `load` event marks the new document, also when the redirect
  * lands on the URL already shown (the apply's preview page). */
async function postAndLand(page, button, postPath) {
  const answered = page.waitForResponse((r) => r.request().method() === 'POST' && postPath.test(new URL(r.url()).pathname));
  const loaded = page.waitForEvent('load');
  await button.click();
  expect((await answered).status()).toBe(303);
  await loaded;
}

/** The Filters panel opened (a collapsible). */
async function openFiltering(page) {
  const toggle = page.getByRole('button', { name: 'Filters', exact: true });
  if ((await toggle.getAttribute('aria-expanded')) !== 'true') await toggle.click();
  await expect(page.locator('#monumentIds')).toBeVisible();
}

/** A round of both monuments named `name`, its files found, distributed to the round setup contest's two jurors, whom no
  * test signs in as: its id, its review page's path and the number of its files. */
async function givenOut(page, fixture, name) {
  await page.goto(`/admin/rounds/new?contestId=${fixture.roundSetup.contestId}`);
  await page.getByLabel('Round name (optional)').fill(name);
  await page.getByRole('radio', { name: /^All contest files/ }).check();
  await openFiltering(page);
  await page.locator('#monumentIds').fill(BOTH);
  await page.getByRole('button', { name: 'Save and find matching files' }).click();
  await expect(page).toHaveURL((url) => /^\/admin\/rounds\/\d+\/files$/.test(url.pathname));
  const roundId = /^\/admin\/rounds\/(\d+)\/files$/.exec(new URL(page.url()).pathname)[1];
  const reviewPath = `/admin/rounds/${roundId}/files`;
  const matchHeading = page.locator('#round-review-match');
  await afterJob(page, matchHeading, 90_000);
  const before = Number(await matchHeading.getAttribute('data-in'));
  expect(before).toBeGreaterThan(1);

  await page.goto(`/admin/rounds/${roundId}/jurors`);
  await chooseJurors(page, fixture.roundSetup.jurors);
  await page.locator('#distribution').selectOption('1');
  // Distribute lands on the round's statistics once its job has ended: straight away, or from the review page (its
  // job status, or the page itself if the job ended first), as in review.spec.js; only then is the review page
  // opened again (a page.goto while the job status goes on to the statistics cancels that navigation)
  await page.getByRole('button', { name: 'Distribute to jurors' }).click();
  await expect(page).toHaveURL((url) => url.pathname === `/roundstat/${roundId}` &&
    /^\d+$/.test(url.searchParams.get('distributed') || ''), { timeout: 90_000 });
  await page.goto(reviewPath);
  await expect(page.locator('#round-review-state')).toContainText('have been given out');
  return { roundId, reviewPath, before };
}

test.describe('an admin', () => {
  test.use({ role: 'roundSetupAdmin' });
  test.skip(({ fixture }) => !fixture.roundSetup, 'no round setup contest in the guides\' screenshot mode');

  test('edits a running round\'s source and filters: previews the change, applies it, the files change; the organizer reads it',
    { tag: ['@A-37', '@O-11'] }, async ({ page, fixture, contextAs, browserName }) => {
      test.setTimeout(300_000);
      const name = `Source apply ${browserName} ${Date.now()}`;

      // a round of both monuments, its files found, distributed to the contest's two jurors no test signs in as
      const { roundId, reviewPath, before } = await givenOut(page, fixture, name);

      // the header's File rules tab: its Which files, its form (task B5 of
      // docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md; Matching files' own "Edit source and filters…" went
      // with D2), one monument kept
      await expect(page.getByRole('link', { name: 'Edit source and filters…' })).toHaveCount(0);
      await page.locator('#round-header-tab-rules').click();
      await expect(page).toHaveURL((url) => url.pathname === `/admin/rounds/${roundId}/rules`);
      await expect(page.getByRole('heading', { level: 2, name: 'Which files' })).toBeVisible();
      const all = page.getByRole('radio', { name: /^All contest files/ });
      if (!(await page.locator('input[name="sourceMode"]:checked').count())) await all.check();
      await openFiltering(page);
      await page.locator('#monumentIds').fill(ONE);
      await page.getByRole('button', { name: 'Preview the change' }).click();
      const previewPath = new RegExp(`^/admin/rounds/${roundId}/source/preview/(\\d+)$`);
      await expect(page).toHaveURL((url) => previewPath.test(url.pathname));
      const previewUrl = new URL(page.url()).pathname;

      // the preview's job ends: the apply form, with its counts; nothing voted, so no choice for voted files
      const applyForm = page.locator('#round-source-apply-form');
      await afterJob(page, applyForm);
      const leaving = Number(await page.locator('#round-source-apply-unvoted').textContent());
      expect(leaving).toBeGreaterThan(0);
      expect(leaving).toBeLessThan(before);
      await expect(page.locator('input[name="voted"]')).toHaveCount(0);
      if (browserName === 'chromium') expect(await serious(page)).toEqual([]);

      // the reason is required: without it the browser keeps the form (nothing posted, no apply's job)
      const apply = page.getByRole('button', { name: 'Apply the change' });
      const reason = page.getByLabel('Reason for the change');
      await apply.click();
      expect(await reason.evaluate((el) => el.validity.valueMissing)).toBe(true);
      await expect(page.locator('#round-source-apply-job')).toHaveCount(0);
      await expect(applyForm).toBeVisible();
      await reason.fill(`Only one monument (${browserName})`);
      // its redirect lands on the URL already shown: the URL alone doesn't tell that the POST went through
      await postAndLand(page, apply, /\/source\/apply\//);
      await expect(page).toHaveURL((url) => url.pathname === previewUrl);

      // the apply's job runs; the page shows what it did once it ends
      const done = page.locator('#round-source-apply-done');
      await afterJob(page, done);
      await expect(done).toHaveAttribute('data-unvoted', String(leaving));
      await expect(applyForm).toHaveCount(0);
      if (browserName === 'chromium') expect(await serious(page)).toEqual([]);

      // the review page: the files that left are out; the latest change, applied, links the preview
      await page.goto(reviewPath);
      // the tab's name, then its count, exactly (not a number that merely ends with it)
      await expect(page.locator('#round-review-tab-in')).toHaveText(new RegExp(`[^0-9]${before - leaving}$`));
      const change = page.locator('#round-review-source-change');
      await expect(change).toContainText('applied');
      await expect(change).not.toContainText('not applied');

      // the contest's organizer, in a session of their own: the review page's line opens the preview read only,
      // without the apply form or the link
      const organizer = await (await contextAs(null)).newPage();
      await signIn(organizer, fixture.roundSetup.organizer);
      expect((await organizer.goto(reviewPath)).status()).toBe(200);
      await expect(organizer.getByRole('link', { name: 'Edit source and filters…' })).toHaveCount(0);
      await organizer.locator('#round-review-source-change').getByRole('link', { name: 'View the preview' }).click();
      await expect(organizer).toHaveURL((url) => url.pathname === previewUrl);
      await expect(organizer.locator('#round-source-apply-done')).toBeVisible();
      await expect(organizer.locator('#round-source-apply-form')).toHaveCount(0);
    });
  test('changes a running round\'s upload dates: the custom days, Enter posts Which files only, the files outside the ' +
    'dates on a tab of their own, applied, File rules shows the new dates', { tag: ['@A-37'] }, async ({ page, fixture, browserName }) => {
    test.setTimeout(300_000);
    // the fixture records every file's first upload: an even page id's in September 2025, an odd one's in August
    const { roundId, reviewPath, before } = await givenOut(page, fixture, `Upload dates ${browserName} ${Date.now()}`);

    // File rules' Which files: the round has no date rule; the custom choice shows its days
    await page.goto(`/admin/rounds/${roundId}/rules#round-rules-files`);
    const which = page.locator('#round-rules-files form#round-form');
    await expect(which.getByRole('radio', { name: 'No date rule' })).toBeChecked();
    const first = which.locator('#uploadFirstDay');
    await expect(first).toBeHidden();
    await which.getByRole('radio', { name: 'Custom upload range' }).check();
    await expect(first).toBeVisible();
    await first.fill('2025-09-01');
    const last = which.locator('#uploadLastDay');
    await last.fill('2025-09-30');
    // Enter in a day's field posts this section's form: the preview, nothing saved
    const previewPath = new RegExp(`^/admin/rounds/${roundId}/source/preview/(\\d+)$`);
    const answered = page.waitForResponse((r) => r.request().method() === 'POST' &&
      new URL(r.url()).pathname === `/admin/rounds/${roundId}/source/preview`);
    await last.press('Enter');
    expect((await answered).status()).toBe(303);
    await expect(page).toHaveURL((url) => previewPath.test(url.pathname));
    const previewUrl = new URL(page.url()).pathname;

    // the preview's job ends: the files outside the dates on their tab, counted in the summary and the apply form
    const applyForm = page.locator('#round-source-apply-form');
    await afterJob(page, applyForm);
    const outside = Number(await page.locator('#round-source-preview-outside').textContent());
    expect(outside).toBeGreaterThan(0);
    expect(outside).toBeLessThan(before);
    await page.locator('#round-source-preview-tab-outside').click();
    await expect(page.locator('#round-source-preview-tab-outside')).toHaveAttribute('aria-current', 'page');
    await expect(page.locator('#round-source-preview-tab-outside')).toContainText(String(outside));
    await expect(page.locator('#round-source-preview-files li')).toHaveCount(Math.min(outside, 30));
    await expect(page.locator('#round-source-apply-outside')).toContainText(String(outside));

    // applied with a reason; the page shows what it did once the apply's job ends
    await page.getByLabel('Reason for the change').fill(`September only (${browserName})`);
    await postAndLand(page, page.getByRole('button', { name: 'Apply the change' }), /\/source\/apply\//);
    const done = page.locator('#round-source-apply-done');
    await afterJob(page, done);
    await expect(done).toHaveAttribute('data-unvoted', String(outside));

    // the round's files: those outside the dates left; File rules shows the new dates
    await page.goto(reviewPath);
    await expect(page.locator('#round-review-tab-in')).toHaveText(new RegExp(`[^0-9]${before - outside}$`));
    await page.goto(`/admin/rounds/${roundId}/rules#round-rules-files`);
    await expect(which.getByRole('radio', { name: 'Custom upload range' })).toBeChecked();
    await expect(first).toHaveValue('2025-09-01');
    await expect(last).toHaveValue('2025-09-30');
  });
});
