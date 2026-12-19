// A round's review before distribution (P3, docs/user/round-review.md, round-jurors.md "Choosing
// the jurors"), as the contest's admin. The round is set up in numbered steps (UI-path plan
// §4 step 1, the maintainer's decision of 2026-11-25): the new-round form (step 1) has filters only and
// one button, "Save and find matching files", which holds the round in review and lands on its review
// page (step 2), "N files match (the contest has M)" once they are found; its "Next: jurors and voting"
// opens the round's jurors form (step 3), whose "Distribute to jurors" refuses with no juror; the header's File rules tab offers "Re-apply filters", whose narrower monument
// filter (ids separated by ", ") takes files out and the review page shows by how many; a comment in
// the review's large view; two jurors picked, one per file, Distribute opens the round and lands on its
// statistics with a notice of the files given out (the maintainer's decision of 2026-12-01); its review
// page then says its files were given out (the statistics are the header's tab) and offers no link to the round form but the tab.
//
// The Rounds page's filter is kept through the page (design D, step 4): its tabs, its pager, a file's large view and
// back, and on to Statistics by the round's menu, whose bar of rounds shows it.
//
// It writes to the shared fixture: three rounds per engine, named after it: one distributed to two of
// the contest's jurors that no other test signs in as (server.json's jurors are the voting tests'),
// two left in review (hidden from every juror), so no other test's rounds, menus or votes change. The
// fill and the distribution are background jobs: the page that shows one running reloads itself as it ends (the
// distribution's goes on to the round's statistics), and the test waits for that page, opening none meanwhile.
import { heldPollsIn, holdJobPolls } from '../lib/actions.js';
import { test, expect } from '../lib/fixtures.js';
import { readServer } from '../lib/server.js';

// two monuments of the fixture's contest (data/wlm-UA-images-2025.csv), then one of them
const BOTH = '73-250-0001, 21-104-0001';
const ONE = '73-250-0001';

/** On the review page of a round being set up (where its save or re-apply lands), waits until its matching has
  * ended: the page reloads itself as the job ends (job-status.js), and no page is opened meanwhile (testing practices
  * §10.4); returns the number of its files that match ("N files match (the contest has M)"). */
async function matched(page, roundId) {
  await expect(page).toHaveURL((url) => url.pathname === `/admin/rounds/${roundId}/files`);
  const heading = page.locator('#round-review-match');
  await expect(heading).toBeVisible({ timeout: 90_000 });
  return Number(await heading.getAttribute('data-in'));
}

/** Clicks `button` (a POST answered by a redirect to `path`) and returns the text of the page the
  * redirect loads: its flash message is checked there, as the page shows it while a job runs, since
  * the job's status script reloads the page (without the flash) as the job ends. */
async function postTo(page, path, button) {
  const [response] = await Promise.all([
    page.waitForResponse((r) => r.request().method() === 'GET' && new URL(r.url()).pathname === path),
    button.click(),
  ]);
  expect(response.status()).toBe(200);
  return response.text();
}

/** The Filters panel opened (a collapsible). */
async function openFiltering(page) {
  const toggle = page.getByRole('button', { name: 'Filters', exact: true });
  if ((await toggle.getAttribute('aria-expanded')) !== 'true') await toggle.click();
  await expect(page.locator('#monumentIds')).toBeVisible();
}

/** The new-round form with the name and the monuments: no jurors, no file distribution. */
async function newRound(page, contestId, name, monuments) {
  await page.goto(`/admin/rounds/new?contestId=${contestId}`);
  await page.getByLabel('Round name (optional)').fill(name);
  await expect(page.locator('#jurors')).toHaveCount(0);
  await expect(page.locator('#distribution')).toHaveCount(0);
  await expect(page.locator('#distributeAfter')).toHaveCount(0);
  await page.getByRole('radio', { name: /^All contest files/ }).check();
  await openFiltering(page);
  await page.locator('#monumentIds').fill(monuments);
}

test.describe('an admin', () => {
  test.use({ role: 'admin' });

  test('sets up a round with "Save and find matching files", re-applies its filters, comments, then distributes from its jurors form',
    { tag: ['@A-21', '@A-01'] }, async ({ page, fixture, browserName }) => {
      test.setTimeout(240_000);
      const name = `Review ${browserName} ${Date.now()}`;

      // 1. the new round form (step 1): filters only, one button
      await newRound(page, fixture.contestId, name, BOTH);
      await page.getByRole('button', { name: 'Save and find matching files' }).click();
      await expect(page).toHaveURL((url) => /^\/admin\/rounds\/\d+\/files$/.test(url.pathname));
      const roundId = /^\/admin\/rounds\/(\d+)\/files$/.exec(new URL(page.url()).pathname)[1];
      const reviewPath = `/admin/rounds/${roundId}/files`;
      const jurorsPath = `/admin/rounds/${roundId}/jurors`;

      // 2. held in review (step 2): the files of both monuments (the ids' spaces trimmed)
      const before = await matched(page, roundId);
      expect(before).toBeGreaterThan(0);
      // the round's header (design D, step 3): Matching files its step 2, current
      await expect(page.locator('#round-header-menu li[data-step="2"] [aria-current="step"]')).toHaveText('Matching files');
      await expect(page).toHaveTitle(/^Matching files: round /);

      // 3. "Next: jurors and voting" opens the jurors form: the contest's jurors chosen; with none its Distribute refuses
      // and says so
      await expect(page.locator('#round-review-distribute-link')).toHaveText('Next: jurors and voting');
      await page.locator('#round-review-distribute-link').click();
      await expect(page).toHaveURL((url) => url.pathname === jurorsPath);
      await expect(page.locator('#round-jurors-images')).toContainText(String(before));
      expect(await page.evaluate(() => document.getElementById('jurors').tomselect.items.length)).toBeGreaterThan(1);
      await page.evaluate(() => document.getElementById('jurors').tomselect.clear());
      await expect(page.locator('#distribution')).toBeDisabled();
      await page.getByRole('button', { name: 'Distribute to jurors' }).click();
      await expect(page).toHaveURL((url) => url.pathname === jurorsPath);
      await expect(page.locator('#flash-error')).toContainText('has no jurors');

      // 4. the header's File rules tab (step 1, the page's one link to the form): "Re-apply filters" with one monument
      await page.goto(reviewPath);
      await expect(page.locator('#round-header-tab-rules')).toHaveText('File rules');
      await page.locator('#round-header-tab-rules').click();
      // the round form under the round's header (design D, step 3): File rules, the current step
      await expect(page.locator('#round-header-menu [aria-current="step"]')).toHaveText('File rules');
      const reapply = page.getByRole('button', { name: 'Re-apply filters' });
      await expect(reapply).toBeVisible();
      await openFiltering(page);
      await expect(page.locator('#monumentIds')).toBeEditable();
      await page.locator('#monumentIds').fill(ONE);
      expect(await postTo(page, reviewPath, reapply)).toMatch(/id="flash-success"[^>]*>[^<]*its filters are being re-applied/);
      const after = await matched(page, roundId);
      expect(after).toBeGreaterThan(0);
      expect(after).toBeLessThan(before);
      await expect(page.locator('#round-review-reapplied')).toContainText(`${before - after} removed`);

      // 5. a comment in the review's large view: an ordinary round comment, shown there
      const note = `Review note ${browserName}`;
      // a tile's large view, as the page serves its first tile's link (data-largeUrl, which the
      // gallery script opens on a click)
      const html = await (await page.request.get(reviewPath)).text();
      const largeUrl = /data-largeUrl="([^"]+)"/.exec(html)?.[1]?.replace(/&amp;/g, '&');
      expect(largeUrl).toContain(`/admin/rounds/${roundId}/files/file/`);
      await page.goto(largeUrl);
      await page.locator('#addComment textarea').fill(note);
      await page.locator('#saySomething').click();
      await expect(page.locator('.large-comments')).toContainText(note);

      // 6. two jurors no other test signs in as, one per file: Distribute opens the round
      await page.goto(jurorsPath);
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
      await expect(page.locator('#distribution option')).toHaveText(['All jurors', '1 juror(s)']);
      await page.locator('#distribution').selectOption('1');
      // Distribute lands on the round's statistics once its job has ended: straight away, or from the review
      // page (its job status, or the page itself if the job ended first), with the notice of the files given out
      await page.getByRole('button', { name: 'Distribute to jurors' }).click();
      await expect(page).toHaveURL((url) => url.pathname === `/roundstat/${roundId}` &&
        /^\d+$/.test(url.searchParams.get('distributed') || ''), { timeout: 90_000 });
      // the round by its name in quotes, as its heading names it (views.RoundLabel)
      await expect(page.locator('#round-distributed-notice')).toHaveText(new RegExp(`^Round “${name}”: ${after} files? given out to 2 jurors\\.$`));

      // its review page now: its files given out, the statistics the header's tab; no link of its own to File rules,
      // "Edit source and filters…" included (D2 of docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md): the
      // header's File rules tab is the one
      await page.goto(reviewPath);
      await expect(page.locator('#round-header-name')).toHaveText(/^Round /);
      await expect(page.locator('#round-review-state')).toContainText('have been given out');
      await expect(page.getByRole('link', { name: 'Edit source and filters…' })).toHaveCount(0);
      await expect(page.locator('#round-review a[href*="/rules"]:not(#round-header-tab-rules)')).toHaveCount(0);
      await page.locator('#round-header-tab-stat').click();
      await expect(page).toHaveURL((url) => url.pathname === `/roundstat/${roundId}` && !url.search);
      await expect(page.locator('#round-distributed-notice')).toHaveCount(0);

      // reassigning a juror's files in this round of one juror per file (round_rebalance), read only: Jurors and
      // voting's ⇄ opens its reassign (the statistics have none); the other juror, active, is ticked; changing the ticks
      // disables the confirm, with a hint, until the figures are shown for them (it posts the receivers they were
      // shown for)
      await expect(page.locator('a.round-juror-reassign')).toHaveCount(0);
      await page.goto(`/admin/rounds/${roundId}/jurors`);
      await page.locator('a.round-juror-reassign').first().click();
      await expect(page).toHaveURL((url) => url.pathname === `/admin/rounds/${roundId}/jurors`
        && url.searchParams.has('reassign') && url.hash === '#round-jurors-reassign');
      const receivers = page.locator('#round-juror-reassign-receivers input[name="receiver"]');
      await expect(receivers).toHaveCount(1);
      await expect(receivers.first()).toBeChecked();
      const confirm = page.locator('#round-juror-reassign-form button[type="submit"]');
      const stale = page.locator('#round-juror-reassign-stale');
      // the hint is a status, always in the page: empty, then filled in (announced)
      await expect(confirm).toBeEnabled();
      await expect(stale).toHaveText('');
      await receivers.first().uncheck();
      await expect(confirm).toBeDisabled();
      await expect(stale).toContainText('Preview the change');
      await expect(confirm).toHaveAttribute('aria-describedby', 'round-juror-reassign-stale');
      await receivers.first().check();
      await expect(confirm).toBeEnabled();
      await expect(stale).toHaveText('');
      await expect(confirm).not.toHaveAttribute('aria-describedby');

      // with directions typed, the confirm (this test's own round) goes through with no browser question: the page's
      // own form, back on the page with the draft (part 2's fix wave); it lands at the jurors with its message in view,
      // and the typed directions are back
      const dialogs = [];
      page.on('dialog', (dialog) => { dialogs.push(dialog.type()); dialog.accept(); });
      const directions = page.locator('#directions');
      const typed = `Look at the light (${browserName})`;
      await directions.click();
      await directions.fill(typed);
      await confirm.click();
      await expect(page).toHaveURL((url) => url.pathname === `/admin/rounds/${roundId}/jurors`
        && !url.searchParams.has('reassign') && url.hash === '#round-jurors-jurors');
      const message = page.locator('#round-jurors-jurors #flash-success');
      await expect(message).toHaveText(/files in round “[^”]+” reassigned|files in round “[^”]+”: queued/);
      await expect(page.locator('#flash-success')).toHaveCount(1);
      await expect(message).toBeInViewport();
      expect(dialogs).toEqual([]);
      await expect(directions).toHaveValue(typed);
      await expect(page.locator('#round-draft-restored')).toBeVisible();
    });

  test('sets up a round: step 3 (its jurors form) once its files are found, the round still hidden from jurors',
    { tag: ['@A-21'] }, async ({ page, fixture, browserName }) => {
      test.setTimeout(150_000);
      const name = `Jurors next ${browserName} ${Date.now()}`;

      await newRound(page, fixture.contestId, name, ONE);
      await page.getByRole('button', { name: 'Save and find matching files' }).click();
      await expect(page).toHaveURL((url) => /^\/admin\/rounds\/\d+\/files$/.test(url.pathname));
      const roundId = /^\/admin\/rounds\/(\d+)\/files$/.exec(new URL(page.url()).pathname)[1];
      const images = await matched(page, roundId);
      expect(images).toBeGreaterThan(0);

      // step 3 from the header's numbered tabs: its jurors form, under the header with its own tab current
      await page.locator('#round-header-menu li[data-step="3"] a').click();
      await expect(page).toHaveURL((url) => url.pathname === `/admin/rounds/${roundId}/jurors`);
      await expect(page.locator('#round-header-menu [aria-current="step"]')).toHaveText('Jurors and voting');
      await expect(page).toHaveTitle(/^Jurors and voting: round /);
      await expect(page.locator('#round-jurors-form')).toBeVisible();
      expect(Number((await page.locator('#round-jurors-images .wlx-count').textContent()).replace(/\D/g, ''))).toBe(images);
      // nothing distributed: the round waits in review, hidden from the jurors, at step 3 on the Rounds page
      // Rounds (the top bar's Pages menu: the page links it no other way)
      await page.goto(`/admin/rounds?contestId=${fixture.contestId}`);
      await expect(page.locator(`#round-${roundId} .wlx-round-start-state`)).toHaveText('Step 3 of 3: choose jurors');
      // its button to the jurors form is the next step; its name leads there too, and its menu's step 3 is a link
      // (design D, step 6)
      await expect(page.locator(`#round-${roundId} a.round-start-distribute`)).toHaveText('Next: jurors and voting');
      await expect(page.locator(`#round-${roundId} a.round-name-link`)).toHaveAttribute('href', `/admin/rounds/${roundId}/jurors`);
      await expect(page.locator(`#round-${roundId} .round-tabs-menu li[data-tab="jurors"] > a`)).toHaveAttribute('href', `/admin/rounds/${roundId}/jurors`);
      // the state wraps in its cell, its button on a line of its own under it (the maintainer, 2026-12-02)
      const cell = await page.locator(`#round-${roundId} > td`).nth(2).evaluate((td) => ({
        wrap: getComputedStyle(td).whiteSpace,
        state: td.querySelector('.wlx-round-start-state').getBoundingClientRect().bottom,
        button: td.querySelector('a.round-start-distribute').getBoundingClientRect().top }));
      expect(cell.wrap).toBe('normal');
      expect(cell.button, 'Next under the state').toBeGreaterThanOrEqual(cell.state);
    });
  test('keeps the Rounds page\'s filter through Matching files: its tabs, its pager, a file and back, and on to Statistics',
    { tag: ['@A-28'] }, async ({ page, fixture, browserName }) => {
      test.setTimeout(180_000);
      const name = `Filter through files ${browserName} ${Date.now()}`;
      // a round held in review is not active (it opens when given out): the filter that lists it
      const filter = 'status=inactive&order=newest';
      /** Whether `url` carries the filter's two values (and only once each). */
      const carries = (url) => {
        const q = new URL(url, 'http://x').searchParams;
        return q.getAll('status').join() === 'inactive' && q.getAll('order').join() === 'newest';
      };

      await newRound(page, fixture.contestId, name, BOTH);
      await page.getByRole('button', { name: 'Save and find matching files' }).click();
      await expect(page).toHaveURL((url) => /^\/admin\/rounds\/\d+\/files$/.test(url.pathname));
      const roundId = /^\/admin\/rounds\/(\d+)\/files$/.exec(new URL(page.url()).pathname)[1];
      expect(await matched(page, roundId)).toBeGreaterThan(0);

      // the Rounds page with a filter that lists the round (held in review, not active): Matching files in its row's
      // menu of tabs (the Job column's count is text: one way to each page). A round job of another worker's spec would
      // reload the fixture contest's Rounds page under the click (testing practices §10.4, T9): its job polls are held
      // (this test's own job has ended), so the page stays as loaded
      await holdJobPolls(page);
      await page.goto(`/admin/rounds?contestId=${fixture.contestId}&${filter}`);
      // its job polls answered before the menu's link leaves it (WebKit, heldPollsIn)
      await heldPollsIn(page);
      await page.locator(`#round-${roundId} .round-tabs-menu > button`).click();
      await page.locator(`#round-${roundId} .round-tabs-menu li[data-tab="files"] > a`).click();
      await expect(page).toHaveURL((url) => url.pathname === `/admin/rounds/${roundId}/files` && carries(url.href));
      await expect(page.locator('#round-review-tab-in')).toHaveAttribute('aria-current', 'page');

      // its Deleted tab, then back to the files in the round, and their second page if there is one
      await page.locator('#round-review-tab-deleted').click();
      await expect(page).toHaveURL((url) => url.searchParams.get('tab') === 'deleted' && carries(url.href));
      await page.locator('#round-review-tab-in').click();
      await expect(page).toHaveURL((url) => !url.searchParams.has('tab') && carries(url.href));
      const second = page.locator('a[href*="page=2"]').first();
      if (await second.count()) {
        await second.click();
        await expect(page).toHaveURL((url) => url.searchParams.get('page') === '2' && carries(url.href));
      }

      // a file's large view (a tile's link, data-largeUrl, which the gallery script opens) and back to the list: read
      // from the page as served at the address the test is on (the gallery script rebuilds the tiles without the
      // attribute: gallery-back.spec.js), as step 5 of the first test reads it
      const served = await (await page.request.get(page.url())).text();
      const largeUrl = /data-largeUrl="([^"]+)"/.exec(served)?.[1]?.replace(/&amp;/g, '&');
      expect(largeUrl).toContain(`/admin/rounds/${roundId}/files/file/`);
      expect(carries(largeUrl)).toBe(true);
      await page.goto(largeUrl);
      await page.locator('a[data-nav="gallery"]').click();
      await expect(page).toHaveURL((url) => url.pathname === `/admin/rounds/${roundId}/files` && carries(url.href));

      // Statistics by the round's menu: the bar of rounds shows the same filter
      await page.locator('#round-header-tab-stat').click();
      await expect(page).toHaveURL((url) => url.pathname === `/roundstat/${roundId}` && carries(url.href));
      await expect(page.locator('#rounds-status-menu > button')).toHaveAccessibleName('Status: Not active');
      await expect(page.locator('#rounds-order-menu > button')).toHaveAccessibleName('Order: Newest first');
    });
});
