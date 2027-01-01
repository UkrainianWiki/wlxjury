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
/** Clicks a gallery tile's ✓ or ✗ (`button`) as a mouse does, pointing at its tile first (near its corner, away from
  * the buttons and chips), which shows them: hidden ones take no clicks (main.css .wlx-tile-votes). */
export async function clickOnTile(button) {
  await button.locator('xpath=ancestor::*[contains(concat(" ", @class, " "), " wlx-tile ")][1]')
    .hover({ position: { x: 4, y: 4 } });
  await button.click();
}

export const galleryPath = (round, juror, page = 1) => `/gallery/round/${round}/user/${juror}/page/${page}`;

/** On a round's jurors form: the jurors chosen are `ids` and no others, each of them one the form lists (the contest's
  * jurors, in the Tom Select over the #jurors select, multi-select.js), as if picked from its list. */
export async function chooseJurors(page, ids) {
  const chosen = ids.map(String);
  const listed = await page.evaluate(() => Object.keys(document.getElementById('jurors').tomselect.options));
  expect(listed, 'the jurors to choose are listed by the form').toEqual(expect.arrayContaining(chosen));
  await page.evaluate((wanted) => {
    const ts = document.getElementById('jurors').tomselect;
    ts.clear();
    wanted.forEach((id) => ts.addItem(id));
  }, chosen);
}

// A held page's next poll: the longest pollMs the scripts take (job-status.js's MAX_POLL_MS,
// JobScheduler.Settings.MaxStatusPoll), so a held page polls once after its load and then not within a test
const HELD_POLL_MS = 60_000;
const JOB_POLL = /\/admin\/jobs\/\d+$/;
// the job polls of each held page that are in flight (heldPollsIn)
const heldPolls = new WeakMap();

function trackHeldPolls(page) {
  if (heldPolls.has(page)) return;
  const inFlight = new Set();
  heldPolls.set(page, inFlight);
  page.on('request', (r) => {
    if (r.method() === 'GET' && JOB_POLL.test(r.url())) inFlight.add(r);
    // a new document: the polls of the one left end with it (a held poll cut off so gets neither event below)
    else if (r.isNavigationRequest() && r.frame() === page.mainFrame()) inFlight.clear();
  });
  page.on('requestfinished', (r) => inFlight.delete(r));
  page.on('requestfailed', (r) => inFlight.delete(r));
}

/** Keeps the pages of `target` (a page or a context) as loaded while a background job they show ends (testing §10.4).
  * job-status.js reloads a page, or goes on to the page it names, when a job it saw queued or running ends, and the
  * specs that add rounds to the fixture contest run such jobs in other workers: a reload in the middle of a test
  * destroyed page.evaluate's context ("Execution context was destroyed") or closed an open menu. The status polls get
  * the server's answer with an ended job still running, never refused (the fixture fails a test on a failed request);
  * a refusal (401, 403) as it is. The answer asks for the next poll in 60 s, so a held page polls once after its load;
  * a test waits for that poll before it leaves the page (heldPollsIn). For a test that reads a page as loaded
  * (measures, scans, menus), never for one that waits for a job to end. */
export async function holdJobPolls(target) {
  if (typeof target.pages === 'function') {
    target.pages().forEach(trackHeldPolls);
    target.on('page', trackHeldPolls);
  } else {
    trackHeldPolls(target);
  }
  await target.route(JOB_POLL, async (route) => {
    if (route.request().method() !== 'GET') return route.fallback();
    const response = await route.fetch();
    if (!response.ok()) return route.fulfill({ response });
    const job = await response.json();
    return route.fulfill({ response, json: {
      ...job, status: job.status === 'queued' ? 'queued' : 'running', pollMs: HELD_POLL_MS } });
  });
}

/** Waits for the page's load and for its job polls, held by holdJobPolls, before a test leaves the page (testing
  * §10.4). WebKit reports a fetch that a page drops by leaving it as "Fetch API cannot load … due to access control
  * checks", a console error that Playwright's WebKit driver raises as a page error (every console error of source
  * "javascript" is one there): rounds-filter.spec.js's Rounds pages, CI, 2026-12-19. A held page polls once after its
  * load and asks for its next poll in a minute, so after this wait none of its polls is in flight. */
export async function heldPollsIn(page) {
  await page.waitForLoadState('load');
  const inFlight = heldPolls.get(page);
  if (!inFlight) throw new Error('heldPollsIn: the page\'s job polls are not held (holdJobPolls)');
  await expect.poll(() => inFlight.size, { message: 'the page\'s held job polls (job-status.js)' }).toBe(0);
}

/** Switches the trial named `name` (controllers.FeatureFlag, root only: "Show earlier files", "Windowing far files")
  * on or off from the File display menu of the page shown, a tile gallery's, as root posts it (the menu's form, its
  * CSRF token); back on the page, the switch saying so. */
export async function switchTrial(page, name, on) {
  const button = () => page.getByRole('group', { name: 'Trials (root only)' }).getByRole('button', { name, exact: true });
  await page.locator('#tile-loading-toggle').click();
  await expect(button()).toBeVisible();
  if ((await button().getAttribute('aria-pressed')) === String(on)) {
    await page.keyboard.press('Escape');
    return;
  }
  // the page the POST's redirect comes back to, loaded
  await Promise.all([page.waitForResponse((r) => {
    const from = r.request().redirectedFrom();
    return !!from && new URL(from.url()).pathname === '/feature-flag';
  }), button().click()]);
  await page.waitForLoadState('load');
  await page.locator('#tile-loading-toggle').click();
  await expect(button()).toHaveAttribute('aria-pressed', String(on));
  await page.keyboard.press('Escape');
}

/** Switches the trial "Show earlier files" on or off ([[switchTrial]]). */
export async function switchShowEarlier(page, on) {
  await switchTrial(page, 'Show earlier files', on);
}
