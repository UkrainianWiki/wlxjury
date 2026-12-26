// A juror's own gallery reports the account's coarse screen profile (screen-profile.js, the own-gallery plan §3.5): the
// screen's pixel ratio as a class and its width as a bucket, posted with the CSRF header only when they differ from the
// stored ones the page carries. On the binary round's gallery and the rated round's by-rate list, as this engine's
// screen juror (lib/server.js screenJuror), whom no other spec signs in as: the profile is the account's, and every
// other juror's page stores its own screen's (the projects' 1920 x 1080 screen, 1x large: playwright.config.js's
// desktop devices), which reached the engine's juror's pages here between their visits (pages.spec.js's colour-set
// tour of the juror's gallery, beside this spec on CI). Signed in at a 2x laptop screen, waiting for its landing page's
// report, so the profile stored is 2x laptop: the 2x laptop page then sends none, the 1x large one posts once, and its
// next pages, the by-rate list too, send none.
import { test, expect } from '../lib/fixtures.js';
import { galleryPath, signIn } from '../lib/actions.js';

test.describe('the screen profile', () => {
  test('a juror\'s gallery posts the screen\'s profile when it differs from the stored one, else sends none', async ({ contextAs, fixture }) => {
    const juror = fixture.screenJuror;
    expect(juror, 'the server lists a screen juror for this engine: restart the fixture').toBeTruthy();
    const gallery = galleryPath(fixture.roundBinaryId, juror.id);
    const byRate = `/byrate/round/${fixture.roundRatingId}/user/${juror.id}/page/1`;
    const laptop2x = { scale: 2, width: 1440 };
    const large1x = { scale: 1, width: 1920 };
    const screen = ({ scale, width }) => ({ deviceScaleFactor: scale, screen: { width, height: 900 } });

    // signed in at the 2x laptop screen; its landing page's report (if any) answered before the visits
    const signing = await contextAs(null, screen(laptop2x));
    const landing = await signing.newPage();
    await signIn(landing, juror);
    await landing.waitForLoadState('networkidle');
    const storageState = await signing.storageState();
    await signing.close();

    /** The page `path` in a context of the screen given (its profile `values`, density and width): the values the page
      * was served with, and the profile posts it sent (their bodies and answers) once its holder carries `values`
      * (served so, or posted). */
    async function visit(path, size, values) {
      const context = await contextAs(null, { ...screen(size), storageState });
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

    const laptop = await visit(gallery, laptop2x, ['2', 'laptop']);
    expect(laptop.served, 'stored at the sign-in').toEqual(['2', 'laptop']);
    expect(laptop.posts, 'the same profile: none sent').toEqual([]);

    const large = await visit(gallery, large1x, ['1', 'large']);
    expect(large.served, 'the 2x laptop profile stored').toEqual(['2', 'laptop']);
    expect(large.posts).toEqual([{ body: 'density=1&width=large', csrf: true, status: 204 }]);

    // stored: the next pages carry it and send nothing, the by-rate list too
    for (const path of [gallery, byRate]) {
      const again = await visit(path, large1x, ['1', 'large']);
      expect(again.served, path).toEqual(['1', 'large']);
      expect(again.posts, path).toEqual([]);
    }
  });
});
