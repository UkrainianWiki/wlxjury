// The guards are not vacuous (testing §4.2): the fixture sends the production CSP and its
// report-only companion (style-src without 'unsafe-inline', the own-gallery plan's G-7), a
// violation of either and a request to another host are reported, and Commons images are stubbed.
import { test, expect } from '../lib/fixtures.js';
import { isProxyError } from '../lib/proxy-errors.js';
import { PLACEHOLDER_PNG } from '../lib/placeholder.js';

test.describe('the guards', { tag: '@S-03' }, () => {
  test('the fixture sends the production content security policy', async ({ page }) => {
    const response = await page.goto('/auth');
    const csp = response.headers()['content-security-policy'];
    expect(csp, 'start the fixture with node fixture-server.mjs (-Dui.csp=production)').toBeTruthy();
    expect(csp).toMatch(/script-src [^;]*'self'/);
    expect(csp).not.toMatch(/script-src [^;]*'unsafe-inline'/);
  });

  test('the fixture sends the report-only policy: the same, its style-src without \'unsafe-inline\'', async ({ page }) => {
    const response = await page.goto('/auth');
    const directives = (header) => Object.fromEntries((header ?? '').split(';').map((d) => d.trim().split(/\s+/))
      .filter((d) => d[0]).map(([name, ...values]) => [name, values.join(' ')]));
    const enforced = directives(response.headers()['content-security-policy']);
    const reported = directives(response.headers()['content-security-policy-report-only']);
    expect(enforced['style-src']).toBe("'self' 'unsafe-inline'");
    // this host's style sheets, and Swagger UI's logo <style> by its hash (the test below)
    expect(reported['style-src']).toMatch(/^'self'( 'sha256-[A-Za-z0-9+/]{43}=')*$/);
    expect(reported).toEqual({ ...enforced, 'style-src': reported['style-src'] });
  });

  test('a violation of the report-only policy is reported, and nothing blocked', async ({ page, diagnostics, browserName }) => {
    await page.goto('/auth');
    // a style attribute set by a script: the enforced policy allows it, the report-only one reports it
    const color = await page.evaluate(() => {
      const p = document.createElement('p');
      p.textContent = 'styled';
      p.setAttribute('style', 'color: rgb(255, 0, 0)');
      document.body.append(p);
      return getComputedStyle(p).color;
    });
    expect(color).toBe('rgb(255, 0, 0)');
    await expect.poll(() => diagnostics.problems.filter((p) => p.startsWith('CSP violation: ')).length).toBe(1);
    expect(diagnostics.take('CSP violation')).toEqual([expect.stringMatching(/^CSP violation: style-src(-attr)? \(report only\) blocked /)]);
    // Firefox also logs it as a console error, at times after the event: waited for, then taken
    // alone. Chromium logs it as info, which isn't reported; WebKit's line is allowed in every
    // WebKit test (WEBKIT_REPORT_ONLY in lib/fixtures.js).
    if (browserName === 'firefox') {
      const consoleErrors = () => diagnostics.problems.filter((p) => p.startsWith('console error: '));
      await expect.poll(() => consoleErrors().length).toBeGreaterThan(0);
      expect(diagnostics.take('console error')).toEqual([expect.stringMatching(
        /^console error: \[JavaScript Error: "Content-Security-Policy: \(Report-Only policy\) The page’s settings would block an inline style \(style-src-attr\) /)]);
    }
  });

  // its top bar's logo is an SVG with a <style>, which the report-only policy allows by its hash
  test('Swagger UI renders without a violation of either policy', async ({ page }) => {
    await page.goto('/api/docs');
    await expect(page.locator('.swagger-ui .opblock').first()).toBeVisible();
  });

  test('a CSP violation is reported', async ({ page, diagnostics }) => {
    await page.goto('/auth');
    await page.evaluate(() => {
      const s = document.createElement('script');
      s.textContent = 'window.wlxInjected = true;';
      document.head.append(s);
    });
    // once by the enforced policy, which blocks it, and once by the report-only one, which has the same script-src
    await expect.poll(() => diagnostics.problems.filter((p) => p.startsWith('CSP violation: ')).length).toBe(2);
    expect(await page.evaluate(() => window.wlxInjected === true)).toBe(false);
    const violations = diagnostics.take('CSP violation');
    expect(violations.filter((v) => !v.includes('(report only)'))).toEqual([expect.stringMatching(/^CSP violation: script-src/)]);
    expect(violations.filter((v) => v.includes('(report only)'))).toEqual([expect.stringMatching(/^CSP violation: script-src/)]);
    // the engines also log it as console errors (Chromium the enforced policy's, Firefox each
    // policy's), so far always by the time both events are in (200 runs in Firefox, 2026-12-26)
    diagnostics.take('console error');
  });

  // images: the CSP's img-src allows https:, so only the guard stops them (WebKit fires no error
  // event on a refused image, so the test waits for the guard instead)
  for (const host of ['example.org', 'upload.wikimedia.org.example.org', 'commons.wikimedia.org']) {
    test(`an image from ${host} is refused and reported`, async ({ page, diagnostics }) => {
      // Chromium logs the refused load on the console, whenever it arrives
      diagnostics.allow(/^console error: Failed to load resource: net::ERR_BLOCKED_BY_CLIENT/);
      await page.goto('/auth');
      await page.evaluate((src) => {
        const img = document.createElement('img');
        img.id = 'other-host';
        img.src = src;
        document.body.append(img);
      }, `https://${host}/wikipedia/commons/a/ab/Example.jpg`);
      await expect.poll(() => diagnostics.otherHosts).toContain(host);
      expect(await page.evaluate(() => document.getElementById('other-host').naturalWidth)).toBe(0);
      expect(diagnostics.take('other host')).toEqual([expect.stringContaining(`https://${host} refused`)]);
    });
  }

  test('a request to Commons\' API is refused and reported', async ({ page, diagnostics }) => {
    diagnostics.allow(/^console error: .*(ERR_BLOCKED_BY_CLIENT|api\.php)/);
    await page.goto('/auth');
    // the CSP's connect-src allows commons.wikimedia.org (the category suggestions)
    const result = await page.evaluate(() => fetch('https://commons.wikimedia.org/w/api.php?action=query&format=json')
      .then(() => 'loaded', () => 'refused'));
    expect(result).toBe('refused');
    expect(diagnostics.take('other host')).toEqual([expect.stringContaining('https://commons.wikimedia.org refused (fetch)')]);
  });

  test('images from Commons\' upload host and the image proxy get the placeholder', async ({ page }) => {
    await page.goto('/auth');
    const sizes = await page.evaluate((srcs) => Promise.all(srcs.map((src) => new Promise((resolve) => {
      const img = new Image();
      img.onload = () => resolve([img.naturalWidth, img.naturalHeight]);
      img.onerror = () => resolve(null);
      img.src = src;
    }))), ['/wikipedia/commons/thumb/a/ab/Example.jpg/320px-Example.jpg',
      'https://upload.wikimedia.org/wikipedia/commons/thumb/a/ab/Example.jpg/320px-Example.jpg']);
    expect(sizes).toEqual([[640, 480], [640, 480]]);
  });

  // Firefox's line for an image whose data stopped short (lib/fixtures.js FIREFOX_IMAGE_CUT) is accepted only for the
  // placeholder, on a page that began leaving around it. Firefox writes none for a body the server cut short or
  // garbled (it shows what came, or fires error), only for a load the browser cut off: the page writes the line here.
  test('Firefox\'s line for a cut-short image is accepted only for the placeholder on a page being left', async ({ page, contextAs, diagnostics, browserName }) => {
    test.skip(browserName !== 'firefox', 'Firefox\'s console line');
    // the guard's placeholder, and this test's own route's image (before the guard's: the same bytes, not its answer)
    const thumb = (name) => `/wikipedia/commons/thumb/a/ab/${name}.jpg/320px-${name}.jpg`;
    await page.route('**/a/ab/Own.jpg/**', (route) => route.fulfill({ status: 200, contentType: 'image/png', body: PLACEHOLDER_PNG }));
    const load = (names, on = page) => on.evaluate((srcs) => Promise.all(srcs.map((src) => new Promise((resolve) => {
      const img = new Image();
      img.onload = () => resolve(img.src);
      img.src = src;
    }))), names.map(thumb));
    const cut = (urls, on = page) => on.evaluate((us) => us.forEach((u) => console.error(`[JavaScript Error: "Image corrupt or truncated." {file: "${u}" line: 0}]`)), urls);
    const reported = () => {
      diagnostics.checkImagesCut();
      return diagnostics.take('console error').map((line) => /\/320px-(\w+)\.jpg"/.exec(line)?.[1]);
    };
    await page.goto('/auth');
    // the page not left: reported
    const [first] = await load(['Example']);
    await cut([first]);
    await expect.poll(() => diagnostics.imagesCut.length).toBe(1);
    expect(reported()).toEqual(['Example']);
    // the page left only after LEAVING_WINDOW_MS (0.5 s): reported
    await cut([first]);
    await expect.poll(() => diagnostics.imagesCut.length).toBe(1);
    await page.waitForTimeout(1000);
    await page.goto('/auth');
    expect(reported()).toEqual(['Example']);
    // the page left well before the line, after the request (the image cache may serve the next document with no
    // request): reported
    const [early] = await load(['Early']);
    await page.goto('/auth');
    await page.waitForTimeout(1000);
    await cut([early]);
    await expect.poll(() => diagnostics.imagesCut.length).toBe(1);
    expect(reported()).toEqual(['Early']);
    // the image asked for only after the navigation, by the next document, and cut there at once (within the
    // window, but its page didn't leave it): reported
    await page.goto('/auth');
    await cut(await load(['Fresh']));
    await expect.poll(() => diagnostics.imagesCut.length).toBe(1);
    expect(reported()).toEqual(['Fresh']);
    // the page left at once: the placeholder's accepted, the other image's reported
    await cut(await load(['Example_next', 'Own']));
    await expect.poll(() => diagnostics.imagesCut.length).toBe(2);
    await page.goto('/auth');
    expect(reported()).toEqual(['Own']);
    // the latest request is the one checked: a URL the guard answered, then this test's own route on the next
    // document (asked again, not from the image cache), cut there: reported
    await load(['Latest']);
    await page.route('**/a/ab/Latest.jpg/**', (route) => route.fulfill({ status: 200, contentType: 'image/png', body: PLACEHOLDER_PNG }));
    await page.goto('/auth');
    const askedAgain = page.waitForRequest((r) => r.url().includes('/Latest.jpg/'), { timeout: 5000 });
    const [latest] = await load(['Latest']);
    await askedAgain;
    await cut([latest]);
    await expect.poll(() => diagnostics.imagesCut.length).toBe(1);
    await page.goto('/auth');
    expect(reported()).toEqual(['Latest']);
    // a URL the guard answered in this context, answered by another context's own route there: reported, beside
    // that context's own placeholder, accepted (the page left in time)
    await load(['Shared']);
    const other = await (await contextAs(null)).newPage();
    await other.route('**/a/ab/Shared.jpg/**', (route) => route.fulfill({ status: 200, contentType: 'image/png', body: PLACEHOLDER_PNG }));
    await other.goto('/auth');
    await cut(await load(['Shared', 'Other_placeholder'], other), other);
    await expect.poll(() => diagnostics.imagesCut.length).toBe(2);
    await other.goto('/auth');
    expect(reported()).toEqual(['Shared']);
    expect(diagnostics.problems).toEqual([]);
  });

  test('the routeless browser sends other hosts to the dead proxy, which refuses them', async ({ routelessAs, diagnostics, browserName }) => {
    // the refusals' own reports, whenever they arrive: the failed requests and the engines' console
    // lines for them
    diagnostics.allow(/^request failed: https:\/\/example\.org\//);
    diagnostics.allow(/^console error: .*(example\.org|proxy|Could not connect|Couldn't connect)/i);
    const failures = [];
    const context = await routelessAs(null);
    context.on('requestfailed', (r) => failures.push([new URL(r.url()).origin, r.failure()?.errorText]));
    const page = await context.newPage();
    await page.goto('/auth');
    // an image (the CSP's img-src allows https:), and from a page without a CSP an https fetch
    // and a wss:// WebSocket
    await page.evaluate(() => {
      const img = document.createElement('img');
      img.src = 'https://example.org/x.png';
      document.body.append(img);
    });
    await expect.poll(() => failures.length).toBeGreaterThan(0);
    const blank = await context.newPage();
    const results = await blank.evaluate(() => Promise.all([
      fetch('https://example.org/api').then(() => 'loaded', () => 'refused'),
      new Promise((resolve) => {
        const ws = new WebSocket('wss://example.org/socket');
        ws.onopen = () => { ws.close(); resolve('open'); };
        ws.onerror = () => resolve('refused');
      }),
    ]));
    expect(results).toEqual(['refused', 'refused']);
    await expect.poll(() => failures.length).toBeGreaterThanOrEqual(2);
    for (const [origin, error] of failures) {
      expect(origin).toBe('https://example.org');
      expect(isProxyError(browserName, error), `${browserName}'s error for the dead proxy: ${error}`).toBe(true);
    }
    // each reported as another host, and each failure
    expect(diagnostics.take('other host')).toEqual(expect.arrayContaining([
      expect.stringContaining('https://example.org refused'),
    ]));
    expect(diagnostics.otherHosts.filter((h) => h === 'example.org').length).toBeGreaterThanOrEqual(2);
  });
});
