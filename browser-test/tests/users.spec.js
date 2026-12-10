// The users page's "Find an existing account" (accounts plan A-1): the search is a script's POST
// (the text never in a URL), an account outside the admin's contests shows a masked address, and
// "Add to this contest" adds it by id. The engine's own target account (UiShotsServer) has an
// unverified email and a password, so the add invites it (no membership); the test then cancels
// that invitation, so a rerun against the same server finds the account as before.
import { test, expect } from '../lib/fixtures.js';
import AxeBuilder from '@axe-core/playwright';
import { one, signIn } from '../lib/actions.js';

const isSearch = (r) => new URL(r.url()).pathname === '/admin/users/search';

test.describe('an admin', () => {
  test.use({ role: 'admin' });

  test('finds an account outside the contest by its name, masked, and adds it to the contest', { tag: '@A-22' },
    async ({ page, fixture }) => {
      const target = fixture.searchTarget;
      expect(target, 'server.json lists searchTargets: restart the fixture').toBeTruthy();
      await page.goto(`/admin/users?contestId=${fixture.contestId}`);
      const box = await one(page.getByRole('region', { name: 'Find an existing account' }));
      const text = box.getByLabel('Name, wiki account or email');

      // a part of an address outside the admin's contests finds nothing; the text goes in the body
      await text.fill(target.login.split('@')[0]);
      const refused = page.waitForResponse(isSearch);
      await box.getByRole('button', { name: 'Search' }).click();
      const response = await refused;
      expect(response.status()).toBe(200);
      expect(response.request().method()).toBe('POST');
      expect(response.url()).not.toContain('search-target');
      expect(response.request().postData()).toContain('search-target');
      await expect(box.getByRole('status')).toHaveText('No account found.');

      // its name finds it, the address masked, never in full
      await text.fill(target.name);
      const found = page.waitForResponse(isSearch);
      await box.getByRole('button', { name: 'Search' }).click();
      expect((await found).status()).toBe(200);
      const row = await one(box.getByRole('row').filter({ hasText: target.name }));
      await expect(row.getByRole('cell', { name: 's***@ui-shots.test', exact: true })).toBeVisible();
      await expect(row).not.toContainText(target.login);
      // no link to its edit page: it is not a member of this contest
      await expect(row.getByRole('link')).toHaveCount(0);

      // added as a juror: an account that hasn't proven its email gets an invitation
      await expect(row.getByLabel('Role')).toHaveValue('jury');
      await expect(row.getByLabel('Send an invitation email')).not.toBeChecked();
      // never a mail nobody chose: its owner sees a notice in the tool, mailed only if ticked
      await expect(row.getByLabel('Tell its owner by email')).not.toBeChecked();
      await row.getByRole('button', { name: 'Add to this contest' }).click();
      await expect(page).toHaveURL((url) => url.pathname === '/admin/users');
      await expect(page.getByText('Invited (role given once they accept): 1.')).toBeVisible();
      await expect(page.getByText('Its owner will see a notice in the tool when they sign in.')).toBeVisible();

      // the invitation waits, unsent, in the invitations list: cancelled here, so a rerun starts over
      const invitation = await one(page.getByRole('row').filter({ hasText: target.login })
        .filter({ has: page.getByRole('button', { name: 'Cancel', exact: true }) }));
      await expect(invitation).toContainText('Juror');
      await invitation.getByRole('button', { name: 'Cancel' }).click();
      await expect(page.getByText('The invitation has been cancelled.')).toBeVisible();
    });
});

// The Edit user form's "wiki account taken" panel (accounts plan A-2): a save giving the engine's
// member (no role, no wiki account) the wiki account of its account in no contest is refused, and
// the panel shows that account, masked; "Keep them separate" puts the wiki account back in the
// form without a request, and "Add that account to this contest instead" adds it by id (an
// invitation, cancelled again so a rerun starts over). The edited account is never saved.
test.describe('an admin editing a member', () => {
  test.use({ role: 'admin' });

  test('sees the account that has the wiki account, keeps them separate, then adds that account instead',
    { tag: '@A-23' }, async ({ page, fixture, diagnostics }) => {
      // the refused save is answered 400 with the form and the panel
      diagnostics.expectStatus(400);
      const pair = fixture.wikiTaken;
      expect(pair, 'server.json lists wikiTaken: restart the fixture').toBeTruthy();
      const { edited, target } = pair;
      await page.goto(`/users/edit/${edited.id}?contestId=${fixture.contestId}`);
      const wiki = page.getByLabel('Wiki account', { exact: true });
      await expect(wiki).toHaveValue('');

      const refusedSave = async () => {
        await wiki.fill(target.wiki);
        await page.getByRole('button', { name: 'Save', exact: true }).click();
        await expect(page.getByText('Another account already has this wiki account.')).toBeVisible();
        return one(page.getByRole('region', { name: `Other accounts with the wiki account ${target.wiki}` }));
      };

      let panel = await refusedSave();
      const item = await one(panel.getByRole('listitem').filter({ hasText: target.name }));
      // outside the admin's contests: masked, none of its contests, nothing counted
      await expect(item).toContainText('t***@ui-shots.test');
      await expect(item).not.toContainText(target.login);
      await expect(item).toContainText('No votes, comments or rounds in your contests.');
      await expect(item.getByRole('link')).toHaveCount(0);

      // Keep them separate: the wiki account as stored, no request, the panel gone
      let requests = 0;
      const count = () => { requests += 1; };
      page.on('request', count);
      await panel.getByRole('link', { name: 'Keep them separate' }).click();
      await expect(panel).toBeHidden();
      await expect(wiki).toHaveValue('');
      await expect(wiki).toBeFocused();
      page.off('request', count);
      expect(requests).toBe(0);

      // again, then add that account instead, as a juror, both mails unticked
      panel = await refusedSave();
      const again = await one(panel.getByRole('listitem').filter({ hasText: target.name }));
      await expect(again.getByLabel('Send an invitation email')).not.toBeChecked();
      await expect(again.getByLabel('Tell its owner by email')).not.toBeChecked();
      await again.getByLabel('Role').selectOption({ label: 'Juror' });
      await again.getByRole('button', { name: 'Add that account to this contest instead' }).click();
      await expect(page).toHaveURL((url) => url.pathname === '/admin/users');
      await expect(page.getByText('Invited (role given once they accept): 1.')).toBeVisible();
      await expect(page.getByText('Its owner will see a notice in the tool when they sign in.')).toBeVisible();

      // the invitation waits, unsent: cancelled here, so a rerun starts over
      const invitation = await one(page.getByRole('row').filter({ hasText: target.login })
        .filter({ has: page.getByRole('button', { name: 'Cancel', exact: true }) }));
      await expect(invitation).toContainText('Juror');
      await invitation.getByRole('button', { name: 'Cancel' }).click();
      await expect(page.getByText('The invitation has been cancelled.')).toBeVisible();
    });
});

// Adding by a wiki account nobody verified (accounts plan A-3, decision A2): the add row given only
// the wiki account of the engine's two accounts in no contest adds nothing and asks which account
// is meant, by name only, none preselected; the confirmation is a form POST, and the account
// picked (an unverified email with a password) gets an invitation, which the test cancels so a
// rerun starts over.
test.describe('an admin adding by a wiki account nobody verified', () => {
  test.use({ role: 'admin' });

  test('picks the account they mean, confirms it, and it is added as the search adds it', { tag: '@A-27' },
    async ({ page, fixture, browserName }) => {
      const pair = fixture.wikiConfirm;
      expect(pair, 'server.json lists wikiConfirm: restart the fixture').toBeTruthy();
      await page.goto(`/admin/users?contestId=${fixture.contestId}`);
      // the add row needs a name; an existing account keeps its own
      await page.getByPlaceholder('Full name', { exact: true }).fill('Typed name');
      await page.getByPlaceholder('Wiki account', { exact: true }).fill(pair.wiki);
      await page.locator('#add-user-button').click();

      await expect(page.getByRole('heading', { name: `Confirm the account with the wiki account ${pair.wiki}` }))
        .toBeVisible();
      const accounts = await one(page.getByRole('group', { name: `Accounts with the wiki account ${pair.wiki}` }));
      const target = accounts.getByRole('radio', { name: pair.target.name });
      const other = accounts.getByRole('radio', { name: pair.other.name });
      await expect(target).not.toBeChecked();
      await expect(other).not.toBeChecked();
      // by name only: no address, not even masked
      await expect(page.locator('#wiki-confirm')).not.toContainText('@ui-shots.test');
      const check = page.getByLabel('This is the person I mean');
      await expect(check).not.toBeChecked();
      await expect(page.getByLabel('Send an invitation email')).not.toBeChecked();
      await expect(page.getByLabel('Tell its owner by email')).not.toBeChecked();
      if (browserName === 'chromium') {
        const results = await new AxeBuilder({ page })
          .withTags(['wcag2a', 'wcag2aa', 'wcag21a', 'wcag21aa']).analyze();
        expect(results.violations.map((v) => v.id), 'the confirmation page: no accessibility findings').toEqual([]);
      }

      // nothing picked: the browser keeps the page (the server refuses it too, WikiConfirmSpec)
      await page.getByRole('button', { name: 'Add to this contest' }).click();
      await expect(page).toHaveURL((url) => url.pathname === '/users/save');

      await target.check();
      await check.check();
      await page.getByRole('button', { name: 'Add to this contest' }).click();
      await expect(page).toHaveURL((url) => url.pathname === '/admin/users');
      await expect(page.getByText('Invited (role given once they accept): 1.')).toBeVisible();
      await expect(page.getByText(`The account you confirmed for the wiki account ${pair.wiki}: ` +
        `${pair.target.name}, c***@ui-shots.test.`)).toBeVisible();

      // the invitation waits, unsent: cancelled here, so a rerun starts over
      const invitation = await one(page.getByRole('row').filter({ hasText: pair.target.login })
        .filter({ has: page.getByRole('button', { name: 'Cancel', exact: true }) }));
      await expect(invitation).toContainText('Juror');
      await invitation.getByRole('button', { name: 'Cancel' }).click();
      await expect(page.getByText('The invitation has been cancelled.')).toBeVisible();
    });
});

// Retiring an empty account from the same panel (accounts plan A-4, decision A3), as root, in the
// pairs' own contest (UiShotsServer: no rounds there, so no other test's round job refuses it): the
// engine's first pair whose edited member is still listed. The panel offers "Retire the account
// being edited" unticked, with what changes in the conflict-of-interest filter; ticked, the add
// adds the other account and retires the edited one: it is gone from the contest's members. A
// retirement can't be undone, so a rerun takes the next pair.
test.describe('root editing an empty member', () => {
  test.use({ role: 'root' });

  test('retires it with the add of the account that has the wiki account', { tag: '@A-25' },
    async ({ page, fixture, diagnostics }) => {
      test.skip(fixture.retireTargets.length === 0, 'the fixture has no retire pairs (the guides\' screenshot mode)');
      diagnostics.expectStatus(400);
      const contestId = fixture.retireTargets[0].contestId;
      const members = () => page.goto(`/admin/users?contestId=${contestId}`);
      await members();
      let pair;
      for (const p of fixture.retireTargets) {
        if (await page.getByRole('row').filter({ hasText: p.edited.name }).count() > 0) { pair = p; break; }
      }
      expect(pair, 'every pair of this engine is retired already: restart the fixture').toBeTruthy();
      const { edited, target } = pair;

      await page.goto(`/users/edit/${edited.id}?contestId=${contestId}`);
      const wiki = page.getByLabel('Wiki account', { exact: true });
      await expect(wiki).toHaveValue(edited.wiki);
      await wiki.fill(target.wiki);
      await page.getByRole('button', { name: 'Save', exact: true }).click();
      await expect(page.getByText('Another account already has this wiki account.')).toBeVisible();
      const panel = await one(page.getByRole('region', { name: `Other accounts with the wiki account ${target.wiki}` }));
      const item = await one(panel.getByRole('listitem').filter({ hasText: target.name }));

      // unticked, what it does and the conflict-of-interest change shown before the add
      const retire = item.getByRole('checkbox', { name: `Retire the account being edited (${edited.name})` });
      await expect(retire).not.toBeChecked();
      await expect(item).toContainText('frees its email address and ends its sessions');
      await expect(item).toContainText(`The conflict-of-interest filter then no longer checks its wiki account ${edited.wiki}, ` +
        `and checks ${target.wiki} once that account is added.`);
      await expect(item.getByLabel('Send an invitation email')).not.toBeChecked();
      await expect(item.getByLabel('Tell its owner by email')).not.toBeChecked();

      await retire.check();
      await item.getByRole('button', { name: 'Add that account to this contest instead' }).click();
      await expect(page).toHaveURL((url) => url.pathname === '/admin/users');
      await expect(page.getByText(`Account ${edited.name} was retired.`)).toBeVisible();
      // the added account is a member; the retired one is listed no more, also after a reload
      await expect(page.getByRole('row').filter({ hasText: target.name }).first()).toBeVisible();
      await members();
      await expect(page.getByRole('row').filter({ hasText: edited.name })).toHaveCount(0);
    });
});

// "Add people from another of your contests" (asked for on 2026-11-18): the engine's admin of two
// contests of their own (UiShotsServer) opens it from the target's users page, picks the source,
// and sees its members with nobody ticked and "Send an invitation email" unticked; the admin
// (already a member) can't be ticked, the account known only by an unverified wiki account can. It
// ticks the first of its engine's jurors not yet added, who joins at once (a verified email). A rerun
// takes the next; none left: skipped.
test.describe('an admin of two contests', () => {
  test('adds a person from their other contest, nobody ticked at first', { tag: '@A-30' },
    async ({ page, fixture, browserName }) => {
      const data = fixture.addFrom;
      test.skip(!data, 'the fixture has no add-from contests (the guides\' screenshot mode)');
      await signIn(page, data.admin);
      await page.goto(`/admin/users?contestId=${data.targetId}`);
      await page.getByRole('link', { name: 'Add people from another of your contests' }).click();
      await expect(page.getByRole('heading', { level: 1 })).toContainText('Add people from another of your contests');
      // the source contest: a searchable list (select-search.js), found by typing part of its name
      const source = page.locator('#add-from-select-ts-control');
      await expect(source).toHaveAccessibleName('Contest to add people from');
      // the box around the combo box, which a person clicks
      await source.locator('..').click();
      await page.keyboard.type('add-from source');
      const sources = page.getByRole('listbox', { name: 'Contest to add people from' });
      await expect(sources.getByRole('option')).toHaveCount(1);
      await sources.getByRole('option', { name: 'UI add-from source 2025 in Ukraine', exact: true }).click();
      await expect(page.locator('#add-from-select option:checked')).toHaveText('UI add-from source 2025 in Ukraine');
      await page.getByRole('button', { name: 'Show its people' }).click();
      await expect(page.getByRole('heading', { name: 'People of UI add-from source 2025 in Ukraine' })).toBeVisible();

      const form = page.locator('#add-from-form');
      await expect(form.locator('input[type=checkbox]:checked')).toHaveCount(0);
      await expect(page.getByLabel('Send an invitation email')).not.toBeChecked();
      await expect(page.getByLabel('Add-from Admin', { exact: true })).toBeDisabled();
      await expect(page.getByLabel(data.wikiOnly, { exact: true })).not.toBeChecked();
      await expect(page.getByLabel('Tick all shown')).toBeVisible();
      if (browserName === 'chromium') {
        const results = await new AxeBuilder({ page })
          .withTags(['wcag2a', 'wcag2aa', 'wcag21a', 'wcag21aa']).analyze();
        expect(results.violations.map((v) => v.id), 'the add-from page: no accessibility findings').toEqual([]);
      }

      // the engine's first juror not yet in the target contest
      let target = null;
      for (const t of data.targets) {
        if (await page.getByLabel(t.name, { exact: true }).isEnabled()) { target = t; break; }
      }
      test.skip(!target, 'this engine\'s jurors were all added by earlier runs: restart the fixture');
      await expect(page.getByLabel(`Role in this contest for ${target.name}`)).toHaveValue('jury');
      await page.getByLabel(target.name, { exact: true }).check();
      await page.getByRole('button', { name: 'Add the ticked people' }).click();
      await expect(page).toHaveURL((url) => url.pathname === '/admin/users');
      await expect(page.getByText(
        "Joined the contest: 1. Invited, as their email address isn't verified yet (the role is given once they accept the invitation): 0. Skipped: 0."))
        .toBeVisible();
      await expect(page.getByRole('cell', { name: target.name, exact: true })).toBeVisible();
    });
});

// Removing a person added by mistake (docs/plans/2026-12-10-remove-contest-member.md, step 2), as root in the retire
// pairs' contest (no rounds there, so no other test's round job refuses it): a person added in the add row by a wiki
// account alone (a new placeholder, in no other contest) has Remove… on their row; its page says what happens, that
// the account is closed too, and is axe-clean in Chromium; the removal lands on the users page with its message, the
// row gone. A new wiki account each run, so a rerun starts over.
test.describe('root removing a person added by mistake', () => {
  test.use({ role: 'root' });

  test('removes them from the contest, and their empty account is closed', { tag: '@A-45' },
    async ({ page, fixture, browserName }) => {
      test.skip(fixture.retireTargets.length === 0, 'the fixture has no retire contest (the guides\' screenshot mode)');
      const contestId = fixture.retireTargets[0].contestId;
      const name = `Removed ${browserName} ${Date.now()}`;
      // the visually hidden part is out of flow, so the browsers put a space before its colon ("Remove… : {name}")
      const removeLink = page.getByRole('link', { name: new RegExp(`^Remove…\\s*: ${name}$`) });
      await page.goto(`/admin/users?contestId=${contestId}`);
      await page.getByPlaceholder('Full name', { exact: true }).fill(name);
      await page.getByPlaceholder('Wiki account', { exact: true }).fill(name);
      await page.locator('#add-user-button').click();
      await expect(page).toHaveURL((url) => url.pathname === '/admin/users');

      // the row's link, named with the person for screen readers
      await removeLink.click();
      await expect(page).toHaveURL((url) => url.pathname.endsWith('/remove'));
      await expect(page.getByRole('heading', { name: new RegExp(`^Remove ${name} from `) })).toBeVisible();
      await expect(page.getByText('Role in this contest: Juror. Rounds: 0, votes: 0, comments: 0.')).toBeVisible();
      await expect(page.getByText('so it will be closed too')).toBeVisible();
      if (browserName === 'chromium') {
        const results = await new AxeBuilder({ page })
          .withTags(['wcag2a', 'wcag2aa', 'wcag21a', 'wcag21aa']).analyze();
        expect(results.violations.map((v) => v.id), 'the remove page: no accessibility findings').toEqual([]);
      }

      await page.getByRole('button', { name: 'Remove from this contest' }).click();
      await expect(page).toHaveURL((url) => url.pathname === '/admin/users');
      await expect(page.getByText(`${name} was removed from this contest.`)).toBeVisible();
      await expect(removeLink).toHaveCount(0);
    });
});
