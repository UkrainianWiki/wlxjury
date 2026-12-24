// A juror's own gallery reports the account's coarse screen profile (screen-profile.js, the own-gallery plan §3.5): the
// screen's pixel ratio as a class and its width as a bucket, posted with the CSRF header only when they differ from the
// stored ones the page carries. As the engine's juror (lib/server.js), on the binary round's gallery and the rated
// round's by-rate list. Other specs open this juror's pages at the default screen at the same time, and each such page
// stores its own profile (1x laptop), so every visit here checks the rule against the values its own page was served
// with: one post when they differ from its screen's, none when they are the same. A 2x laptop screen comes first, so
// the 1x large screen after it always posts (no other spec has a large screen); its next pages send none unless another
// spec's page stored its own in between.
import { test, expect } from '../lib/fixtures.js';
import { galleryPath } from '../lib/actions.js';

test.describe('the screen profile', () => {
  test('a juror\'s gallery posts the screen\'s profile when it differs from the stored one, else sends none', async ({ contextAs, fixture }) => {
    const juror = fixture.accounts.juror;
    const gallery = galleryPath(fixture.roundBinaryId, juror.id);
    const byRate = `/byrate/round/${fixture.roundRatingId}/user/${juror.id}/page/1`;

    /** The page `path` in a context of the screen given (its profile `values`, density and width): the values the page
      * was served with, and the profile posts it sent (their bodies and answers) once its holder carries `values`
      * (served so, or posted). */
    async function visit(path, { scale, width }, values) {
      const context = await contextAs('juror', { deviceScaleFactor: scale, screen: { width, height: 900 } });
      const page = await context.newPage();
      const posts = [];
      page.on('request', (r) => {
        if (r.method() === 'POST' && new URL(r.url()).pathname === '/screen-profile') {
          posts.push({ body: r.postData(), csrf: r.headers()['csrf-token'] || '', answer: r.response() });
        }
      });
      const response = await page.goto(path);
      const html = await response.text();
      const served = ['data-screen-density', 'data-screen-width']
        .map((name) => (html.match(new RegExp(`${name}="([^"]*)"`)) || [])[1]);
      const holder = page.locator('#screen-profile');
      await expect(holder).toHaveCount(1);
      await expect(holder).toHaveAttribute('data-screen-density', values[0]);
      await expect(holder).toHaveAttribute('data-screen-width', values[1]);
      const answers = await Promise.all(posts.map(async (p) => (await p.answer)?.status()));
      await context.close();
      return { served, posts: posts.map((p, i) => ({ body: p.body, csrf: p.csrf !== '', status: answers[i] })) };
    }

    /** What a page of the screen `values` posts, served with `served`: its profile once if they differ, else nothing. */
    const expected = (served, values) => (served.join() === values.join() ? [] :
      [{ body: `density=${values[0]}&width=${values[1]}`, csrf: true, status: 204 }]);

    const laptop = await visit(gallery, { scale: 2, width: 1440 }, ['2', 'laptop']);
    expect(laptop.posts).toEqual(expected(laptop.served, ['2', 'laptop']));

    const large = await visit(gallery, { scale: 1, width: 1920 }, ['1', 'large']);
    expect(large.served, 'served another profile than the large screen\'s').not.toEqual(['1', 'large']);
    expect(large.posts).toEqual([{ body: 'density=1&width=large', csrf: true, status: 204 }]);

    // stored: the next pages carry it and send nothing, the by-rate list too, unless another spec's page stored its own
    for (const path of [gallery, byRate]) {
      const again = await visit(path, { scale: 1, width: 1920 }, ['1', 'large']);
      expect(again.served, path).toHaveLength(2);
      expect(again.posts, path).toEqual(expected(again.served, ['1', 'large']));
    }
  });
});
