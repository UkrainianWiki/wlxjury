// Every page of the tour opens with one h1 and, as every page in these tests, without CSP
// violations, console errors or failed requests (lib/fixtures.js). In Chromium each page also
// gets an accessibility scan (axe-core, from node_modules, injected by @axe-core/playwright: no
// CDN); its findings are written to target/browser-test/a11y/ as a report. A serious or critical
// finding fails the test unless KNOWN has its rule for that page: a triaged one (UI practices §9),
// so the same rule failing on another page fails. An entry whose rule no longer fails on its page
// fails too (a stale entry would hide a regression), as does one naming no page of the tour
// (lib/a11y-triage.js; its unit check, npm run check:a11y-triage).
import fs from 'node:fs';
import path from 'node:path';
import AxeBuilder from '@axe-core/playwright';
import { test, expect } from '../lib/fixtures.js';
import { galleryPath, largePath } from '../lib/actions.js';
import { OUT, readServer } from '../lib/server.js';
import { triage, unknownPages } from '../lib/a11y-triage.js';

// page -> rule -> its triage entry (UI practices §9), e.g. `login: { 'color-contrast': 'U19: contrast
// below 4.5:1' }`: a serious or critical finding of that rule there is reported, not failed. Only
// a finding that shows on every run is triaged; an intermittent one is fixed, or its entry would
// be stale on some runs. Empty since the re-check of 2026-12-10: every entry of 2026-11-04's scans
// (U19, U20) passed on its page in the tour's Chromium scan, and once in Firefox too.
const KNOWN = {};

const A11Y_DIR = path.join(OUT, 'a11y');

/** (name, role, path[, menu[, follow[, shows]]]) of the tour: role null is signed out; path from the
  * fixture (null: the fixture has none, skipped); menu, a navbar menu opened before the scan (its
  * expanded items scanned too); follow, a link followed first if the page has one (a comment author's funnel: the list filtered by them,
  * its funnel filled; without a comment yet, voting.spec.js writes it, the page as it is); shows, what
  * must be on the page before the scan (a selector, or several). */
const TOUR = [
  ['login', null, () => '/auth'],
  ['gallery, binary', 'juror', (f) => galleryPath(f.roundBinaryId, f.accounts.juror.id)],
  ['gallery, rated', 'juror', (f) => galleryPath(f.roundRatingId, f.accounts.juror.id)],
  ['file list', 'juror', (f) => `/filelist/round/${f.roundBinaryId}/user/${f.accounts.juror.id}/page/1`],
  ['comments list, juror', 'juror', (f) => `/comments/round/${f.roundBinaryId}/user/${f.accounts.juror.id}/page/1`],
  // all the contest's comments (the one voting.spec.js writes, commentFile, and its row's chip once
  // it has), its Comments menu open with the "Comments by" section
  ['comments list, all jurors, Comments menu open', 'organizer', (f) => `/comments/round/${f.roundBinaryId}/user/0/page/1?scope=contest`, '#comments-menu'],
  ['comments list, filtered by an author', 'organizer', (f) => `/comments/round/${f.roundBinaryId}/user/0/page/1?scope=contest`, null, 'a.wlx-comment-filter-link'],
  ['gallery, Votes menu open', 'juror', (f) => galleryPath(f.roundBinaryId, f.accounts.juror.id), '#votes-menu'],
  ['gallery, Comments menu open', 'juror', (f) => galleryPath(f.roundBinaryId, f.accounts.juror.id), '#comments-menu'],
  ["one juror's gallery, Votes menu open", 'organizer', (f) => galleryPath(f.roundBinaryId, f.accounts.juror.id), '#votes-menu'],
  ['large view, binary', 'juror', (f) => largePath(f.roundBinaryId, f.accounts.juror.id, f.accounts.juror.pageId)],
  ['large view, rated', 'juror', (f) => largePath(f.roundRatingId, f.accounts.juror.id, f.accounts.juror.ratedPageId)],
  ['own profile', 'juror', (f) => `/users/edit/${f.accounts.juror.id}`],
  ['round statistics', 'organizer', (f) => `/roundstat/${f.roundBinaryId}`],
  // a round's info (round info plan, I2): an organizer's File rules, the values only (design D, step 5: an admin's File
  // rules is the round form, below)
  ['round info', 'organizer', (f) => `/admin/rounds/${f.roundBinaryId}/rules`],
  // Disqualified files, Matching files' Disqualified tab (design D, step 4, part 2): its tables under the page's header
  ['round disqualified files', 'organizer', (f) => `/admin/rounds/${f.roundBinaryId}/files?tab=dq`],
  // its table of people whose files are conflicts of interest (part 2 of docs/plans/2026-12-06-disqualify-open-round.md),
  // with their checkboxes and Disqualify, the disqualified file with Requalify and the history's event: the conflicts
  // round's, a stopped round of a contest of its own (UiShotsServer: the fixture's main contest has no conflict, which
  // would take the round form's cut its link), as root
  ['round disqualified files, people', 'root',
    (f) => (f.conflictsRoundId ? `/admin/rounds/${f.conflictsRoundId}/files?tab=dq` : null), null, null,
    ['#coi-people tbody tr[data-coi-person] input[name="person[]"]', '#coi-disqualified tbody tr[data-dq] input[name="pageId[]"]',
      '#coi-history tbody tr[data-event-action="disqualify"]']],
  ['by rate, all jurors', 'organizer', (f) => `/byrate/round/${f.roundRatingId}/user/0/page/1`],
  ['contest files', 'admin', (f) => `/contest/${f.contestId}/files`],
  ['contest file', 'admin', (f) => `/contest/${f.contestId}/files/${f.accounts.juror.pageId}`],
  ['rounds', 'admin', (f) => `/admin/rounds?contestId=${f.contestId}`],
  // the first round's menu of its tabs open (design D, step 6: a Bootstrap dropdown of links, its items scanned too)
  ['rounds, a row\'s menu of tabs open', 'admin', (f) => `/admin/rounds?contestId=${f.contestId}`, 'tbody tr.round-row:first-child .round-tabs-menu'],
  ['round form', 'admin', (f) => `/admin/rounds/${f.roundBinaryId}/rules`],
  ['new round form', 'admin', (f) => `/admin/rounds/new?contestId=${f.contestId}`],
  // a round's review page (P3): the organizer's read-only view, and a file's large view there
  ['round review', 'organizer', (f) => `/admin/rounds/${f.roundBinaryId}/files`],
  // root's: the first tab with the repair of the round's file list under its files (design D, step 4, task 7; Round
  // info's before)
  ['round review, root', 'root', (f) => `/admin/rounds/${f.roundBinaryId}/files`],
  ['round review, a file', 'admin', (f) => `/admin/rounds/${f.roundBinaryId}/files/file/${f.accounts.juror.pageId}`],
  // Jurors and voting of a round given out (the fixture's): its jury, jurors per file, rating and texts
  ['round jurors and voting', 'admin', (f) => `/admin/rounds/${f.roundBinaryId}/jurors`],
  // its three previews in place (part 2), one each: adding a juror (the fixture's juror, already one of the round's:
  // the select with no one chosen and the refusal), reassigning a juror's unrated files (the fixture's juror, the
  // round's other jurors as receivers), the jurors per file (one per file: the figures, or why not)
  ['jurors and voting, add juror', 'admin', (f) => `/admin/rounds/${f.roundBinaryId}/jurors?add=${f.accounts.juror.id}`],
  ['jurors and voting, reassign juror', 'admin', (f) => `/admin/rounds/${f.roundBinaryId}/jurors?reassign=${f.accounts.juror.id}`],
  ['jurors and voting, jurors per file', 'admin', (f) => `/admin/rounds/${f.roundBinaryId}/jurors?perFile=1`],
  ['users', 'admin', (f) => `/admin/users?contestId=${f.contestId}`],
  // its picker without a contest to pick (the fixture's admin has one contest; users.spec.js opens a list)
  ['add people from another contest', 'admin', (f) => `/admin/users/add-from?contestId=${f.contestId}`],
  // the duplicates report (the account join plan's J-1): the contest's, and root's of every account
  ['duplicates report', 'admin', (f) => `/admin/duplicates?contestId=${f.contestId}`],
  ['duplicates report, all', 'root', () => '/admin/duplicates/all'],
  // joining two accounts (J-2): the preview of the engine's last join pair, its kept account chosen
  // (read-only: the join itself is duplicates.spec.js's); root's report where the fixture has none
  ['account join preview', 'root', (f) => {
    const p = f.joinPairs[f.joinPairs.length - 1];
    return p ? `/admin/accounts/join?contestId=${p.contestId}&account=${p.kept.id}&account=${p.joined.id}&kept=${p.kept.id}`
      : '/admin/duplicates/all';
  }],
  ['contest images', 'admin', (f) => `/contest/${f.contestId}/images`],
  ['contests', 'root', () => '/contests'],
  // the passwords' switches (A-46, R-07), read only here: without a provider on this host, no button
  ["a contest's passwords", 'admin', (f) => `/admin/contests/${f.contestId}/sign-in`],
  ['passwords in the installation', 'root', () => '/admin/sign-in'],
];

const summarize = (violations) => violations.map((v) => ({
  rule: v.id,
  impact: v.impact,
  help: v.help,
  nodes: v.nodes.length,
  targets: v.nodes.slice(0, 5).map((n) => n.target.join(' ')),
}));

/** Opens one page of the tour and, in Chromium, scans it with axe. `set`: null for the tour as it
  * is (each page's own set: the fixture contest's, Autumn, signed in, Wikimedia Codex signed out;
  * the default mode; every rule of the tags), else { style, mode, rules }: the fixture's colour set
  * cookie (gatling.setup.FixtureStyleFilter, which fixes the set on any page) and the theme cookie,
  * the root checked to name them, and axe limited to `rules`, with KNOWN's entries of those rules
  * only. */
async function tourPage({ contextAs, fixture, browserName, baseURL }, testInfo, [name, role, pathOf, menu, follow, shows], set) {
  const target = pathOf(fixture);
  // a page the fixture has only outside the guides' screenshot mode: skipped there, a failure in any other run (its id
  // not passed on by fixtureFor skipped the conflicts round's tab in every run until 2026-12-30)
  test.skip(!target && readServer().images === 'docs', "the fixture has no such page (the guides' screenshot mode)");
  expect(target, 'the fixture has this page (UiShotsServer, lib/server.js fixtureFor)').toBeTruthy();
  const context = await contextAs(role);
  if (set) {
    await context.addCookies([{ name: 'wlx-fixture-style', value: set.style, url: baseURL },
      { name: 'theme', value: set.mode, url: baseURL }]);
  }
  const page = await context.newPage();
  const response = await page.goto(target);
  expect(response.status()).toBe(200);
  if (set) {
    if (set.style === 'codex') await expect(page.locator('html')).not.toHaveAttribute('data-wlx-style', /.*/);
    else await expect(page.locator('html')).toHaveAttribute('data-wlx-style', set.style);
    await expect(page.locator('html')).toHaveAttribute('data-bs-theme', set.mode);
  }
  await expect(page.locator('h1'), 'one h1 (UI §4.2)').toHaveCount(1);
  for (const shown of [shows ?? []].flat()) await expect(page.locator(shown).first(), `the page shows ${shown}`).toBeVisible();
  if (follow && await page.locator(follow).count() > 0) {
    await Promise.all([page.waitForNavigation(), page.locator(follow).first().click()]);
    await expect(page.locator('a.wlx-comment-filter-link.active[aria-current="true"]').first()).toBeVisible();
  }
  if (menu) {
    await page.locator(`${menu} > button`).click();
    await expect(page.locator(`${menu} .dropdown-menu`)).toBeVisible();
  }

  if (browserName !== 'chromium') return;
  const builder = new AxeBuilder({ page }).withTags(['wcag2a', 'wcag2aa', 'wcag21a', 'wcag21aa']);
  if (set) builder.withRules(set.rules);
  const results = await builder.analyze();
  const found = summarize(results.violations);
  fs.mkdirSync(A11Y_DIR, { recursive: true });
  const suffix = set ? `-${set.style}-${set.mode}` : '';
  const file = path.join(A11Y_DIR, `${name.replace(/[^a-z0-9]+/gi, '-')}${suffix}.json`);
  fs.writeFileSync(file, JSON.stringify({ name, role, path: target, ...(set ?? {}), violations: found }, null, 1));
  await testInfo.attach('accessibility', { path: file, contentType: 'application/json' });
  const known = set && KNOWN[name]
    ? Object.fromEntries(Object.entries(KNOWN[name]).filter(([rule]) => set.rules.includes(rule)))
    : KNOWN[name];
  const { failing, stale } = triage(found, known);
  expect(failing, 'serious or critical accessibility findings not triaged for this page').toEqual([]);
  expect(stale, "KNOWN's rules that no longer fail on this page: remove them (UI practices §9)").toEqual([]);
}

test.describe('the page tour', { tag: '@S-04' }, () => {
  for (const entry of TOUR) {
    test(entry[0], async ({ contextAs, fixture, browserName, baseURL }, testInfo) =>
      tourPage({ contextAs, fixture, browserName, baseURL }, testInfo, entry, null));
  }

  test('KNOWN names pages of the tour', () => {
    expect(unknownPages(KNOWN, TOUR.map(([name]) => name)), "KNOWN's pages the tour doesn't open").toEqual([]);
  });
});

// The colour sets (docs/plans/2026-12-10-contest-themes.md): the same tour in Wikimedia Codex and
// Spring, each in light and dark mode, and in Autumn in light mode, in Chromium only (the fixture's
// cookie fixes the set: the accounts are shared, so a user's choice can't). A set changes only
// colours, so axe runs only its colour rules there (SET_RULES); the tour above is each page's own
// set, signed in the fixture contest's (WLM: Autumn), in the default mode, dark, with every rule.
// KNOWN's entries are the page's, whatever the set.
const SET_RULES = ['color-contrast', 'link-in-text-block'];
const SET_VARIANTS = [
  ...['codex', 'spring'].flatMap((style) => ['light', 'dark'].map((mode) => ({ style, mode }))),
  { style: 'autumn', mode: 'light' },
].map((set) => ({ ...set, rules: SET_RULES }));

test.describe('the page tour in the colour sets', { tag: '@S-04' }, () => {
  for (const set of SET_VARIANTS) {
    for (const entry of TOUR) {
      test(`${entry[0]} (${set.style}, ${set.mode})`, async ({ contextAs, fixture, browserName, baseURL }, testInfo) => {
        test.skip(browserName !== 'chromium', 'the colour scan runs in Chromium (practices §10.5)');
        await tourPage({ contextAs, fixture, browserName, baseURL }, testInfo, entry, set);
      });
    }
  }
});

// A page left while its head's scripts still load: Firefox fires DOMContentLoaded on the stopped
// page, before its body. Bootstrap run from <head> then read document.body there ("document.body
// is null", the review spec's reloads in CI, 2026-11-16); deferred (layout.scala.html) it starts
// only once the body is parsed, so a stopped page has nothing to throw (lib/fixtures.js fails the
// test on a page error).
test.describe('a page left while it loads', { tag: '@S-04' }, () => {
  test.use({ role: 'juror' });

  test('throws no page error', async ({ page, fixture }) => {
    test.slow(); // the held script keeps the page loading; slow engines take longer to reach it
    // a script after Bootstrap's in the gallery's <head>, held until the page is left
    let reached, release;
    const isReached = new Promise((r) => { reached = r; });
    const held = new Promise((r) => { release = r; });
    const SCRIPT = /\/javascripts\/([0-9a-f]+-)?region-menu\.js/; // versioned: a digest before the name
    await page.route(SCRIPT, async (route) => {
      reached();
      await held;
      await route.continue().catch(() => {});
    });
    const gallery = galleryPath(fixture.roundBinaryId, fixture.accounts.juror.id);
    await page.goto(gallery, { waitUntil: 'commit' });
    await isReached;
    // the head's scripts before it run (jQuery, then Bootstrap where it isn't deferred)
    // a bound well above a slow engine's load, below the test's (slow) timeout: a failure names jQuery.
    // Polled by interval, not the default per-frame: the held script keeps the first frame from
    // rendering, so a frame-driven wait can stall although jQuery has run (seen in Chromium, 2026-11-24)
    await page.waitForFunction(() => !!window.jQuery, null, { timeout: 45_000, polling: 100 });
    await page.waitForTimeout(300);
    await page.unroute(SCRIPT, { behavior: 'ignoreErrors' });
    const leaving = page.goto(gallery);
    release();
    await leaving;
    await expect(page.locator('h1')).toHaveCount(1);
  });
});
