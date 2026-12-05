// A round's vote type changed on its Jurors and voting page after it was given out, before its first vote (part 3 of
// docs/plans/2026-12-04-jurors-and-voting.md, docs/user/round-jurors.md): the Rating section's form and its Save, the
// message in the section (with the sentence that jurors with the round open must reload its page), and the new
// vote type on a juror's gallery.
//
// It writes to the shared fixture: a round of its own per engine, named after it, set up as review.spec.js sets one up
// (one monument's files), given out to this engine's fresh juror (who signs in and out in its own session and votes in
// no other test) and to one juror no test signs in as, so no other test's rounds or votes change. Its files are
// found and given out by background jobs: a page is reloaded until its state says they are done.
import { test, expect } from '../lib/fixtures.js';
import { galleryPath, signIn } from '../lib/actions.js';
import { readServer } from '../lib/server.js';

// one monument of the fixture's contest (data/wlm-UA-images-2025.csv)
const MONUMENT = '73-250-0001';

test.describe('an admin', () => {
  test.use({ role: 'admin' });

  test('changes a given-out round\'s vote type on Jurors and voting before its first vote; the juror\'s gallery then rates',
    { tag: '@A-41' }, async ({ page, fixture, contextAs, browserName }) => {
      test.setTimeout(240_000);
      const juror = fixture.freshJuror;

      // a round of its own: one monument's files, held in review until they are found
      await page.goto(`/admin/rounds/edit?contestId=${fixture.contestId}`);
      await page.getByLabel('Round name (optional)').fill(`Rating ${browserName} ${Date.now()}`);
      await page.getByRole('radio', { name: /^All contest files/ }).check();
      const filters = page.getByRole('button', { name: 'Filters', exact: true });
      if ((await filters.getAttribute('aria-expanded')) !== 'true') await filters.click();
      await page.locator('#monumentIds').fill(MONUMENT);
      await page.getByRole('button', { name: 'Save and find matching files' }).click();
      await expect(page).toHaveURL((url) => /^\/admin\/rounds\/\d+\/review$/.test(url.pathname));
      const roundId = /^\/admin\/rounds\/(\d+)\/review$/.exec(new URL(page.url()).pathname)[1];
      const jurorsPath = `/admin/rounds/${roundId}/jurors`;
      await expect(async () => {
        await page.goto(`/admin/rounds/${roundId}/review`);
        await expect(page.locator('#round-review-match')).toBeVisible({ timeout: 1_000 });
      }).toPass({ timeout: 90_000, intervals: [500, 1_000, 2_000] });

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
      await expect(message).toContainText('Jurors who have the round open must reload its page');
      await expect(page.locator('#flash-success')).toHaveCount(1);
      await expect(voteType).toHaveValue('rated');

      // the juror's gallery of the round, in a session of its own: stars on its files (a rated round's), no ✓ and ✗
      const other = await contextAs(null);
      const jurorPage = await other.newPage();
      await signIn(jurorPage, juror);
      await jurorPage.goto(galleryPath(roundId, juror.id));
      await expect(jurorPage.locator('li.gallerybox').first().locator('.wlx-tile-stars')).toBeVisible();
    });
});
