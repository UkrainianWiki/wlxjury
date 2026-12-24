// A juror's own gallery reports the account's coarse screen profile (screen-profile.js, the own-gallery plan §3.5): the
// screen's pixel ratio as a class and its width as a bucket, posted with the CSRF header only when they differ from the
// stored ones the page carries. As the engine's juror (lib/server.js), on the binary round's gallery and the rated
// round's by-rate list. The first page leaves 2x laptop stored (posted, or stored by an earlier run); a 1x large screen
// then posts its own, which the next page carries and sends no more; so every run posts at least once and ends with
// 1x large, which a rerun's first page posts over.
import { test, expect } from '../lib/fixtures.js';
import { galleryPath } from '../lib/actions.js';

test.describe('the screen profile', () => {
  test('a juror\'s gallery posts the screen\'s profile when it differs from the stored one, then sends none', async ({ contextAs, fixture }) => {
    const juror = fixture.accounts.juror;
    const gallery = galleryPath(fixture.roundBinaryId, juror.id);
    const byRate = `/byrate/round/${fixture.roundRatingId}/user/${juror.id}/page/1`;

    /** The page `path` in a context of the screen given: the profile posts it sent (their bodies and answers) once the
      * page has loaded and its report, if any, has been answered; the holder's values become `values` (the stored
      * ones, or those just posted). */
    async function visit(path, { scale, width }, values) {
      const context = await contextAs('juror', { deviceScaleFactor: scale, screen: { width, height: 900 } });
      const page = await context.newPage();
      const posts = [];
      page.on('request', (r) => {
        if (r.method() === 'POST' && new URL(r.url()).pathname === '/screen-profile') {
          posts.push({ body: r.postData(), csrf: r.headers()['csrf-token'] || '', answer: r.response() });
        }
      });
      await page.goto(path);
      const holder = page.locator('#screen-profile');
      await expect(holder).toHaveCount(1);
      const answers = await Promise.all(posts.map(async (p) => (await p.answer)?.status()));
      await expect(holder).toHaveAttribute('data-screen-density', values[0]);
      await expect(holder).toHaveAttribute('data-screen-width', values[1]);
      await context.close();
      return posts.map((p, i) => ({ body: p.body, csrf: p.csrf !== '', status: answers[i] }));
    }

    const laptop = await visit(gallery, { scale: 2, width: 1440 }, ['2', 'laptop']);
    expect(laptop.length, 'at most one post').toBeLessThanOrEqual(1);
    for (const p of laptop) expect(p).toEqual({ body: 'density=2&width=laptop', csrf: true, status: 204 });

    const large = await visit(gallery, { scale: 1, width: 1920 }, ['1', 'large']);
    expect(large).toEqual([{ body: 'density=1&width=large', csrf: true, status: 204 }]);

    // stored: the next page carries it and sends nothing, the by-rate list too
    for (const path of [gallery, byRate]) {
      expect(await visit(path, { scale: 1, width: 1920 }, ['1', 'large']), path).toEqual([]);
    }
  });
});
