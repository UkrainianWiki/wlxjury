// A round's vote type changed on its Jurors and voting page after it was given out, before its first vote (part 3 of
// docs/plans/2026-12-04-jurors-and-voting.md, docs/user/round-jurors.md): the Rating section's form and its Save, the
// message in the section (with the sentence that jurors will see a notice and that a page left open asks them to
// reload), and the new vote type on a juror's gallery. The juror's gallery, opened before the change and left open:
// its vote is refused with the reload message and nothing is stored (task 8b); after a reload the notice says what
// changed, a vote is stored, and the notice is gone after it.
//
// It writes to the shared fixture: a round of its own per engine, named after it, set up as review.spec.js sets one up
// (one monument's files), given out to this engine's fresh juror (who signs in and out in its own session and votes in
// no other test) and to one juror no test signs in as, so no other test's rounds or votes change. Its files are
// found and given out by background jobs: a page is reloaded until its state says they are done.
import { test, expect } from '../lib/fixtures.js';
import { clickOnTile, galleryPath, signIn } from '../lib/actions.js';
import { readServer } from '../lib/server.js';

// one monument of the fixture's contest (data/wlm-UA-images-2025.csv)
const MONUMENT = '73-250-0001';

test.describe('an admin', () => {
  test.use({ role: 'admin' });

  test('changes a given-out round\'s vote type on Jurors and voting before its first vote; the juror\'s open gallery is refused, then told, then rates',
    { tag: ['@A-41', '@J-40'] }, async ({ page, fixture, contextAs, browserName, diagnostics }) => {
      test.setTimeout(240_000);
      // the vote from the gallery left open across the change is refused on purpose: its 409, and
      // Chromium's console line for it, are what this test is about
      diagnostics.allow(/^HTTP 409: \/rate\/round\/\d+\/pageid\/\d+\/select\//);
      diagnostics.allow(/^console error: Failed to load resource: the server responded with a status of 409\b/);
      const juror = fixture.freshJuror;

      // a round of its own: one monument's files, held in review until they are found
      await page.goto(`/admin/rounds/new?contestId=${fixture.contestId}`);
      await page.getByLabel('Round name (optional)').fill(`Rating ${browserName} ${Date.now()}`);
      await page.getByRole('radio', { name: /^All contest files/ }).check();
      const filters = page.getByRole('button', { name: 'Filters', exact: true });
      if ((await filters.getAttribute('aria-expanded')) !== 'true') await filters.click();
      await page.locator('#monumentIds').fill(MONUMENT);
      await page.getByRole('button', { name: 'Save and find matching files' }).click();
      await expect(page).toHaveURL((url) => /^\/admin\/rounds\/\d+\/files$/.test(url.pathname));
      const roundId = /^\/admin\/rounds\/(\d+)\/files$/.exec(new URL(page.url()).pathname)[1];
      const jurorsPath = `/admin/rounds/${roundId}/jurors`;
      // its files found (a background job): the review page reloads itself as the job ends (job-status.js) and then
      // says how many match; no page is opened meanwhile (testing practices §10.4)
      await expect(page.locator('#round-review-match')).toBeVisible({ timeout: 90_000 });

      // given out, yes/no (the new round's rating), to the fresh juror and one juror no test signs in as, every file to each
      await page.goto(jurorsPath);
      const signedIn = readServer().jurors.map((j) => String(j.id));
      const ids = await page.evaluate(([own, taken]) => {
        const other = Object.keys(document.getElementById('jurors').tomselect.options).find((id) => id !== own && !taken.includes(id));
        return [own, other];
      }, [String(juror.id), signedIn]);
      expect(ids[1]).toBeTruthy();
      await page.evaluate((chosen) => {
        const ts = document.getElementById('jurors').tomselect;
        ts.clear();
        chosen.forEach((id) => ts.addItem(id));
      }, ids);
      await page.locator('#distribution').selectOption('0');
      await page.getByRole('button', { name: 'Distribute to jurors' }).click();
      await expect(page).toHaveURL((url) => url.pathname === `/roundstat/${roundId}`, { timeout: 90_000 });

      // the juror's gallery of the round, yes/no, opened in a session of its own and left open across the change
      const other = await contextAs(null);
      const jurorPage = await other.newPage();
      await signIn(jurorPage, juror);
      await jurorPage.goto(galleryPath(roundId, juror.id));
      const staleSelect = jurorPage.getByRole('button', { name: 'Selected' }).first();
      await expect(staleSelect).toBeVisible();
      await expect(jurorPage.locator('#rating-changed-notice')).toHaveCount(0);

      // the Rating section: its own form, the vote type open (no vote cast yet); Rating with a highest rate of 5
      await page.goto(jurorsPath);
      const section = page.locator('#round-jurors-rating');
      const form = section.getByRole('form', { name: 'Rating' });
      await expect(form).toBeVisible();
      // by id: the fields' labels carry their help links
      const voteType = form.locator('select#voteType');
      const maxRate = form.locator('input#maxRate');
      await expect(voteType).toBeEnabled();
      await expect(voteType).toHaveValue('binary');
      // round-form.js: the highest rate for Rating only
      await expect(maxRate).toBeHidden();
      await voteType.selectOption('rated');
      await expect(maxRate).toBeVisible();
      await maxRate.fill('5');
      await form.getByRole('button', { name: 'Save' }).click();
      await expect(page).toHaveURL((url) => url.pathname === jurorsPath && url.hash === '#round-jurors-rating');
      const message = section.locator('#flash-success');
      await expect(message).toContainText('is saved.');
      await expect(message).toContainText('will see a notice of the change on its gallery');
      await expect(message).toContainText('a page left open will ask them to reload it');
      await expect(page.locator('#flash-success')).toHaveCount(1);
      await expect(voteType).toHaveValue('rated');

      // the page left open: its ✓ is refused (409 round_rating_changed), the alert says to reload, nothing stored
      const dialogs = [];
      jurorPage.on('dialog', (dialog) => { dialogs.push(dialog.message()); dialog.accept(); });
      const refused = jurorPage.waitForResponse((r) => r.request().method() === 'POST' && /\/select\/1\?rates=1$/.test(r.url()));
      await clickOnTile(staleSelect);
      expect((await refused).status()).toBe(409);
      await expect.poll(() => dialogs.length).toBe(1);
      expect(dialogs[0]).toContain('rating has changed');

      // reloaded: stars on its files (a rated round's), no ✓ and ✗, and the notice: now 1-5, before yes/no
      await jurorPage.goto(galleryPath(roundId, juror.id));
      const notice = jurorPage.locator('#rating-changed-notice');
      await expect(notice).toHaveAttribute('role', 'status');
      await expect(notice).toContainText('1-5 rating');
      await expect(notice).toContainText('Yes/No');
      const stars = jurorPage.locator('.wlx-tile').first().locator('.wlx-tile-stars');
      await expect(stars).toBeVisible();
      await expect(jurorPage.getByRole('button', { name: 'Selected' })).toHaveCount(0);

      // a vote of the new rating is stored; the notice is gone after it
      const stored = jurorPage.waitForResponse((r) => r.request().method() === 'POST' && /\/select\/3\?rates=5$/.test(r.url()));
      await stars.locator('i.wlx-star').nth(2).click();
      expect((await stored).status()).toBe(200);
      await jurorPage.goto(galleryPath(roundId, juror.id));
      await expect(jurorPage.locator('.wlx-tile').first().locator('.wlx-tile-stars')).toBeVisible();
      await expect(jurorPage.locator('#rating-changed-notice')).toHaveCount(0);
      expect(dialogs).toHaveLength(1);
    });
});
