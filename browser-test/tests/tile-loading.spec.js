// The galleries' Loading files menu (snippets/tileLoadingMenu, the own-gallery plan §3.6, Q20): Pages or Continuous,
// before the pager, posted with the CSRF token, kept in the account and shown again on its next pages. As the engine's
// fresh juror (lib/server.js), who signs in in its own session; the choice is put back to Pages at the end, so that
// the other specs of that juror see the pages they expect.
import { test, expect } from '../lib/fixtures.js';
import { allowFirefoxLeavingGallery, galleryPath, signIn } from '../lib/actions.js';

test.describe('the Loading files menu', () => {
  test('posts the choice, which the next pages show, the gallery\'s and the by-rate list\'s', { tag: '@J-41' }, async ({ page, fixture, diagnostics, browserName }) => {
    allowFirefoxLeavingGallery(diagnostics, browserName); // U22: the menu's POST leaves a gallery
    const juror = fixture.freshJuror;
    await signIn(page, juror);
    const gallery = galleryPath(fixture.roundBinaryId, juror.id);
    const byRate = `/byrate/round/${fixture.roundRatingId}/user/${juror.id}/page/1`;

    /** Chooses `label` in the menu of the page shown: the form it posts, then the page it comes back to. */
    async function choose(label) {
      await page.locator('#tile-loading-toggle').click();
      const group = page.getByRole('group', { name: 'Loading files' });
      await expect(group).toBeVisible();
      const posted = page.waitForRequest((r) => r.method() === 'POST' && new URL(r.url()).pathname === '/tile-loading');
      await group.getByRole('button', { name: label }).click();
      return new URLSearchParams((await posted).postData() ?? '');
    }

    try {
      await page.goto(gallery);
      // in the pager's group, before the pager
      await expect(page.locator('ul.wlx-nav-pager > #tile-loading-menu')).toHaveCount(1);
      await expect(page.locator('#tile-loading-toggle')).toHaveAttribute('title', 'Loading files: Pages');
      const form = await choose('Continuous');
      expect(form.get('loading')).toBe('continuous');
      expect(form.get('csrfToken'), 'the menu sends its CSRF token').toBeTruthy();

      // back on the same page, the menu saying so, and on the by-rate list too
      await expect(page).toHaveURL(new RegExp(`${gallery}$`));
      await expect(page.locator('#tile-loading-toggle')).toHaveAttribute('title', 'Loading files: Continuous');
      await page.locator('#tile-loading-toggle').click();
      await expect(page.getByRole('group', { name: 'Loading files' }).getByRole('button', { name: 'Continuous' }))
        .toHaveAttribute('aria-current', 'true');
      await page.goto(byRate);
      await expect(page.locator('#tile-loading-toggle')).toHaveAttribute('title', 'Loading files: Continuous');
    } finally {
      // Pages again for the next run and the other specs of this juror
      await page.goto(gallery);
      if ((await page.locator('#tile-loading-toggle').getAttribute('title')) !== 'Loading files: Pages') {
        await choose('Pages');
        await expect(page.locator('#tile-loading-toggle')).toHaveAttribute('title', 'Loading files: Pages');
      }
    }
  });
});
