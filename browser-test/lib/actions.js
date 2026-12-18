// Steps the tests share, by role and accessible name (testing §6.1).
import { expect } from './fixtures.js';

/** Signs in through the login form; the page ends on the account's start page. */
export async function signIn(page, account) {
  await page.goto('/auth');
  await page.getByLabel('Your login').fill(account.login);
  await page.getByLabel('Your password').fill(account.password);
  await expect(page.getByRole('button', { name: 'Sign in' })).toBeVisible();
  // Enter in the password field, as a user signs in: WebKit on Windows, with other engines
  // running, at times never reports the button "stable" for a click
  await page.getByLabel('Your password').press('Enter');
  await expect(page).not.toHaveURL(/\/auth(\?|$)/);
  // an organizer lands on a round's statistics, which asks for its links' counts after it loads
  await statCountsIn(page);
}

/** On a round's statistics page, waits until roundstat-counts.js has put its links' counts in: the page asks for them
  * (GET /roundstat/:round/counts) once it has loaded, and a test that opens another page before the answer cancels
  * that request, which Firefox may report as a failed request (testing practices §10.4). The script marks each link
  * it fills from the answer: its count after the name (span.wlx-count), the link disabled (aria-disabled), or another
  * name (no author stored, but files without one); the links of a page are filled from one answer at once. Nothing
  * to wait for on another page, or where the page asks for no counts. */
export async function statCountsIn(page) {
  await page.waitForLoadState('load');
  const links = page.locator('a[data-roundstat-counts]');
  if (await links.count() === 0) return;
  await expect.poll(() => links.evaluateAll((all) => all.some((a) => a.querySelector('.wlx-count') !== null ||
    a.getAttribute('aria-disabled') === 'true' || a.textContent !== a.getAttribute('data-label-count'))),
  { message: 'the statistics page\'s counts (roundstat-counts.js)' }).toBe(true);
}

/** U22 (UI practices §9, open): in Firefox, leaving a gallery by a form POST at times raises this
  * page error on the page being left. Accepted only in the tests that leave a gallery so, and
  * only in Firefox. */
export function allowFirefoxLeavingGallery(diagnostics, browserName) {
  if (browserName === 'firefox') {
    diagnostics.allow(/^page error: TypeError: can't access property "hasAttribute", document\.body is null/);
  }
}

/** Exactly one element matches (testing §6.2), then returns it. */
export async function one(locator) {
  await expect(locator).toHaveCount(1);
  return locator;
}

/** Opens the collapsible that `toggle` controls (its `aria-controls`), unless it is open, and waits for its opening to
  * end (Bootstrap's `show` on the panel, the transition done). While it opens, the panel clips its content and Playwright
  * scrolls inside it to reach an element, so the panel's growth moves that element between the press and the release: a
  * click lands elsewhere, a `check()` fails with "did not change its state" (A-42's flake, testing §10.7). Returns the
  * panel. */
export async function openCollapse(toggle) {
  const panel = toggle.page().locator(`#${await toggle.getAttribute('aria-controls')}`);
  if ((await toggle.getAttribute('aria-expanded')) !== 'true') await toggle.click();
  await expect(panel).toHaveClass(/\bshow\b/);
  return panel;
}

/** The juror's large view of a file in a round. */
export const largePath = (round, juror, pageId) => `/large/round/${round}/user/${juror}/pageid/${pageId}`;
export const galleryPath = (round, juror, page = 1) => `/gallery/round/${round}/user/${juror}/page/${page}`;

/** Keeps the pages of `target` (a page or a context) as loaded while a background job they show ends (testing §10.4).
  * job-status.js reloads a page, or goes on to the page it names, when a job it saw queued or running ends, and the
  * specs that add rounds to the fixture contest run such jobs in other workers: a reload in the middle of a test
  * destroyed page.evaluate's context ("Execution context was destroyed") or closed an open menu. The status polls get
  * the server's answer with an ended job still running, never refused (the fixture fails a test on a failed request);
  * a refusal (401, 403) as it is. For a test that reads a page as loaded (measures, scans, menus), never for one that
  * waits for a job to end. */
export async function holdJobPolls(target) {
  await target.route(/\/admin\/jobs\/\d+$/, async (route) => {
    if (route.request().method() !== 'GET') return route.fallback();
    const response = await route.fetch();
    if (!response.ok()) return route.fulfill({ response });
    const job = await response.json();
    return route.fulfill({ response, json: { ...job, status: job.status === 'queued' ? 'queued' : 'running' } });
  });
}
