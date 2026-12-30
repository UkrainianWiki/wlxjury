// Back after saving a new round (UI-path plan §5 Q6, the maintainer's decision of 2026-11-25): the
// stale new-round form is never shown again. The form's page puts its URL with the form's one-time
// token in its history entry (round-form-token.js) and is sent `Cache-Control: no-store`; Back asks
// the server for that URL, which opens the saved round's File rules (`…/rounds/{id}/rules`) with "Round N is saved.
// You can change its settings here." A browser that restores the page from its back/forward cache reloads
// it (`pageshow` with `persisted`), with the same result. So no second round is created and nothing
// is refused (the 11 refused saves of 2026-11-25 began with Back and Save).
//
// In the routeless browser (lib/fixtures.js routelessAs): Playwright's routes turn the HTTP cache
// off and its Chromium runs without the back/forward cache, so a routed page would pass without
// either mechanism (testing practices §10.3).
//
// It writes to the round setup contest (UiShotsServer's roundSetup, as its admin), not the fixture's: one round per
// engine, named after it, in review and hidden from every juror (as review.spec.js's), its filter one monument so its
// fill is small; no round job of its own reloads the fixture contest's pages (testing practices §10.4).
import { openCollapse } from '../lib/actions.js';
import { test, expect } from '../lib/fixtures.js';

const MONUMENT = '73-250-0001';

/** The new-round form filled with `name` and one monument. */
async function newRound(page, contestId, name) {
  await page.goto(`/admin/rounds/new?contestId=${contestId}`);
  await page.getByLabel('Round name (optional)').fill(name);
  await page.getByRole('radio', { name: /^All contest files/ }).check();
  // the Filters panel's opening ended before the form is filled and saved (testing §10.7)
  await openCollapse(page.getByRole('button', { name: 'Filters', exact: true }));
  await page.locator('#monumentIds').fill(MONUMENT);
}

// the form's one button (UI-path plan §4 step 1), landing on the round's review page (step 2)
for (const [button, landing] of [['Save and find matching files', /^\/admin\/rounds\/\d+\/files$/]]) {
  test(`Back after "${button}" opens the saved round's File rules, not the stale form`, { tag: ['@A-15', '@A-21'] },
    async ({ routelessAs, fixture, browserName }) => {
      test.skip(!fixture.roundSetup, 'no round setup contest in the guides\' screenshot mode');
      test.setTimeout(120_000);
      const context = await routelessAs('roundSetupAdmin');
      const page = await context.newPage();
      const name = `Back ${button.split(' ')[0]} ${browserName} ${Date.now()}`;
      await newRound(page, fixture.roundSetup.contestId, name);
      // the form's history entry already carries its token
      await expect.poll(() => new URL(page.url()).searchParams.get('submitToken')).toMatch(/^[0-9a-f-]{36}$/);

      // saved: the landing page says so, as served (its job status script may reload it)
      const [landed] = await Promise.all([
        page.waitForResponse((r) => r.request().method() === 'GET' && landing.test(new URL(r.url()).pathname)),
        page.getByRole('button', { name: button }).click(),
      ]);
      expect(await landed.text()).toMatch(/id="flash-success"[^>]*>\s*Round “[^”]+” is saved\. Step 2 of 3: its matching files are being found\./);
      await page.waitForURL((url) => landing.test(url.pathname));
      // The matching job reloads the review page when it completes. Wait for that reload before
      // navigating back, so it cannot cancel Back's navigation in WebKit.
      await expect(page.locator('#round-header-name')).toBeVisible();
      await expect(page.locator('.job-status[data-reload-on-done]')).toHaveCount(0, { timeout: 60_000 });

      // Back: the saved round's File rules with its line (in the page as served: the job status script
      // reloads it, without the line, when the round's matching ends), never the filled new-round form
      const isEdit = (url) => /^\/admin\/rounds\/\d+\/rules$/.test(url.pathname);
      const [edit] = await Promise.all([
        page.waitForResponse((r) => r.request().method() === 'GET' && isEdit(new URL(r.url()))),
        page.goBack({ waitUntil: 'commit' }),
      ]);
      expect(await edit.text()).toMatch(/id="flash-success"[^>]*>\s*Round “[^”]+” is saved\. You can change its settings here\.\s*</);
      await expect(page).toHaveURL(isEdit);
      // the round's header (design D, step 3): the round as the h1, File rules the current tab
      await expect(page.getByRole('heading', { level: 1, name: `Round “${name}”` })).toBeVisible();
      await expect(page.locator('#round-header-menu [aria-current]')).toHaveText('File rules');
      await expect(page.getByLabel('Round name (optional)')).toHaveValue(name);
      await expect(page.locator('input[name="submitToken"]')).toHaveCount(0);
      await context.close();
    });
}
