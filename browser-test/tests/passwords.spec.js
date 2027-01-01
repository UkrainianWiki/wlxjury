// A contest's passwords switched off and on again (docs/plans/2026-12-30-password-switches-plan.md), on the host
// where the fixture offers Google sign-in (providerUrl; UiShotsServer's "UI passwords" contest of this engine): the
// admin's page, and what its people then see. No test leaves for Google: a button's address is checked, not followed.
// PASSWORDS_SHOTS=<dir>: screenshots, in light and dark mode, in Chromium.
import fs from 'node:fs';
import path from 'node:path';
import AxeBuilder from '@axe-core/playwright';
import { test, expect } from '../lib/fixtures.js';
import { one, signIn } from '../lib/actions.js';

const SHOTS = process.env.PASSWORDS_SHOTS;

/** An axe scan in Chromium: no serious or critical finding (as rounds-filter.spec.js's). */
async function axe(page, name) {
  const results = await new AxeBuilder({ page }).withTags(['wcag2a', 'wcag2aa', 'wcag21a', 'wcag21aa']).analyze();
  const serious = results.violations.filter((v) => ['serious', 'critical'].includes(v.impact))
    .map((v) => ({ rule: v.id, nodes: v.nodes.map((n) => n.target.join(' ')) }));
  expect.soft(serious, `${name}: serious or critical accessibility findings`).toEqual([]);
}

/** Looks at `page` as it is: the axe scan, and the screenshots if asked for (each a reload in the mode). */
async function look(page, name, browserName) {
  if (browserName !== 'chromium') return;
  await axe(page, name);
  if (!SHOTS) return;
  fs.mkdirSync(SHOTS, { recursive: true });
  for (const colorScheme of ['light', 'dark']) {
    await page.emulateMedia({ colorScheme });
    await page.evaluate((mode) => document.documentElement.setAttribute('data-bs-theme', mode), colorScheme);
    await page.screenshot({ path: path.join(SHOTS, `${name}-${colorScheme}.png`), fullPage: true, animations: 'disabled' });
  }
}

/** The address of a provider's button on `page`: its path, with the page's nonce. */
const startOf = async (link) => new URL(await link.getAttribute('href'), 'http://localhost');

test.describe("a contest's passwords", () => {
  test('are switched off by its admin, who sees who is left out, and on again', { tag: ['@A-46', '@J-42'] },
    async ({ contextAs, fixture, diagnostics, browserName }) => {
      const contest = fixture.passwordContest;
      test.skip(!contest, "the fixture has no password contests (the guides' screenshot mode)");
      const open = async () => (await contextAs(null, { baseURL: fixture.providerUrl })).newPage();
      const signedIn = async (account) => {
        const page = await open();
        await signIn(page, account);
        return page;
      };
      const [admin, juror, linked] = [await signedIn(contest.admin), await signedIn(contest.juror),
        await signedIn(contest.linked)];
      const profile = (account) => `/users/edit/${account.id}`;

      // a password still in use: the own profile asks for it, and the linked account isn't the only way in
      await linked.goto(profile(contest.linked));
      await expect(linked.getByLabel('Current password')).toBeVisible();
      await expect(linked.getByText('This is your only way to sign in.')).toHaveCount(0);

      // the page, from the users page: who has no other way, told apart, the admin's own row marked
      await admin.goto(`/admin/users?contestId=${contest.contestId}`);
      await admin.getByRole('link', { name: 'Passwords in this contest' }).click();
      await expect(admin.getByRole('heading', { level: 1 })).toContainText('Passwords in this contest');
      await expect(admin.getByText('Passwords are switched on in this contest.')).toBeVisible();
      const list = admin.getByRole('list', { name: 'Active members with no way to sign in without a password: 3' });
      await expect(list.getByRole('listitem')).toHaveCount(3);
      await expect(list.getByRole('listitem').filter({ hasText: contest.admin.name })).toContainText('you');
      await expect(list.getByRole('listitem').filter({ hasText: contest.juror.name })).toContainText('has only a password');
      await expect(list.getByRole('listitem').filter({ hasText: contest.newcomer.name })).toContainText('has no sign-in yet');
      await expect(list).not.toContainText(contest.linked.name);
      await look(admin, 'contest-on', browserName);

      await admin.getByRole('button', { name: 'Switch passwords off' }).click();
      try {
        await expect(admin.getByText('Passwords are now switched off in this contest.')).toBeVisible();
        await expect(list.getByRole('listitem')).toHaveCount(3);
        await look(admin, 'contest-off', browserName);

        // nobody is signed out; the holder of a linked account confirms with it, and is warned before unlinking it
        await linked.reload();
        await expect(linked.getByLabel('Current password')).toHaveCount(0);
        const confirm = await one(linked.getByRole('link', { name: 'Confirm with Google' }));
        const start = await startOf(confirm);
        expect(start.pathname).toBe('/oauth/google/confirm');
        expect(start.searchParams.get('n')).toBeTruthy();
        await expect(linked.getByRole('button', { name: 'Unlink' }))
          .toHaveAccessibleDescription(/^This is your only way to sign in\./);
        await look(linked, 'profile-confirm', browserName);
        // without a linked account: link one first
        await juror.goto(profile(contest.juror));
        await expect(juror.getByText('Link a Google or Wikimedia account under “Linked accounts” first')).toBeVisible();
        await expect(juror.getByRole('link', { name: 'Confirm with Google' })).toHaveCount(0);
        expect((await startOf(juror.locator('#link-google'))).pathname).toBe('/oauth/google/link');
        await look(juror, 'profile-link-first', browserName);

        // the invitation's page: the button, no password
        const invited = await open();
        await invited.goto(contest.invitation);
        await expect(invited.getByRole('link', { name: 'Sign in with Google' })).toBeVisible();
        await expect(invited.locator('input[type=password]')).toHaveCount(0);
        expect((await startOf(invited.getByRole('link', { name: 'Sign in with Google' }))).pathname).toBe('/oauth/google/accept');
        await look(invited, 'invitation', browserName);

        // the right password is refused as a wrong one, the other way named
        diagnostics.expectStatus(400);
        const refused = await open();
        await refused.goto('/auth');
        await refused.getByLabel('Your login').fill(contest.juror.login);
        await refused.getByLabel('Your password').fill(contest.juror.password);
        await refused.getByLabel('Your password').press('Enter');
        await expect(refused.getByText('Invalid user or password')).toBeVisible();
        await expect(refused.getByText('You can also sign in with one of the buttons above.')).toBeVisible();
        await look(refused, 'sign-in-refused', browserName);
      } finally {
        // also after a failure, so that a rerun on this server starts from passwords on
        await admin.goto(`/admin/contests/${contest.contestId}/sign-in`);
        await admin.getByRole('button', { name: 'Switch passwords on' }).click();
        await expect(admin.getByText('Passwords are now switched on in this contest.')).toBeVisible();
      }
      // the password that was there works again
      await signedIn(contest.juror);
    });

  test("root sees the installation's state and each contest's", { tag: '@R-07' },
    async ({ contextAs, fixture, browserName }) => {
      const contest = fixture.passwordContest;
      test.skip(!contest, "the fixture has no password contests (the guides' screenshot mode)");
      const page = await (await contextAs(null, { baseURL: fixture.providerUrl })).newPage();
      await signIn(page, fixture.accounts.root);
      await page.goto('/contests');
      await page.locator('#menu-passwords').evaluate((item) => item.closest('.dropdown').querySelector('button, a').click());
      await page.locator('#menu-passwords').click();
      await expect(page).toHaveURL((url) => url.pathname === '/admin/sign-in');
      await expect(page.getByText('Passwords are switched on for the installation')).toBeVisible();
      await expect(page.locator('#installation-left-out')).toHaveText(/: [1-9]\d*$/);
      const row = page.getByRole('row').filter({ has: page.locator(`a[href="/admin/contests/${contest.contestId}/sign-in"]`) });
      await expect(row).toHaveCount(1);
      await expect(row.getByRole('cell')).toHaveText([/^(On|Off)$/, '3']);
      await look(page, 'installation', browserName);
    });
});
