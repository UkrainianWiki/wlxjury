// The organizers' pages: a round's results for the organizer role, and the round form for the
// contest's admin, opened, changed and reset (Montage's edit-then-cancel flows; File rules, a tab, has no Cancel since
// design D's step 5), so no round is saved and no distribution job starts.
import { test, expect } from '../lib/fixtures.js';
import { heldPollsIn, holdJobPolls } from '../lib/actions.js';

test.describe('an organizer', () => {
  test.use({ role: 'organizer' });

  test('opens a round\'s statistics, with a row per juror', { tag: '@O-01' }, async ({ page, fixture }) => {
    await page.goto(`/roundstat/${fixture.roundBinaryId}`);
    // the round's header (design D, step 3): the round as the page's one h1, Statistics its current tab and the title's
    await expect(page.getByRole('heading', { level: 1, name: 'Round “Yes/No Round”' })).toBeVisible();
    await expect(page).toHaveTitle('Statistics: round “Yes/No Round”');
    await expect(page.locator('#round-header-tab-stat')).toHaveAttribute('aria-current', 'page');
    await expect(page.getByRole('columnheader', { name: 'Selected' })).toBeVisible();
    await expect(page.getByRole('cell', { name: fixture.accounts.juror.login, exact: true })).toBeVisible();
    // the rounds' links: the current one marked
    await expect(page.getByRole('link', { name: /Yes\/No Round/ })).toHaveAttribute('aria-current', 'page');
  });

  test('opens the rated round\'s files by rate, of all the jurors', { tag: '@O-02' }, async ({ page, fixture }) => {
    await page.goto(`/byrate/round/${fixture.roundRatingId}/user/0/page/1`);
    await expect(page.getByRole('heading', { level: 1, name: 'By rate' })).toBeAttached();
    // a file per row, each its image linking to its large view; read-only: no vote buttons
    const files = page.getByRole('link').filter({ has: page.getByRole('img') })
      .and(page.locator(`[href*="/large/round/${fixture.roundRatingId}/user/0/"]`));
    await expect(files.first().getByRole('img')).toBeVisible();
    expect(await files.count()).toBeGreaterThan(1);
    await expect(page.getByRole('button', { name: /^Select image/ })).toHaveCount(0);
  });
});

test.describe('an admin', () => {
  test.use({ role: 'admin' });

  test('opens a round\'s File rules from the rounds list, its jurors on Jurors and voting by the header\'s tab', { tag: '@A-02' }, async ({ page, fixture }) => {
    // the rounds list kept as loaded while another worker's round job there ends: its row's menu stays open (holdJobPolls)
    await holdJobPolls(page);
    await page.goto(`/admin/rounds?contestId=${fixture.contestId}`);
    // its job polls answered before a link leaves it (WebKit, heldPollsIn)
    await heldPollsIn(page);
    await expect(page.getByRole('heading', { level: 1 })).toContainText('Contest');
    // the row's menu of the round's tabs, its button named for the round by its name in quotes (views.RoundLabel,
    // 2026-12-02; design D, step 6), then its File rules
    const row = page.getByRole('row', { name: /Yes\/No Round/ });
    await row.getByRole('button', { name: 'Tabs of round “Yes/No Round”', exact: true }).click();
    await row.getByRole('link', { name: 'File rules', exact: true }).click();
    // the round's header (design D, step 3): the round as the h1, File rules the current tab, and the browser's title
    await expect(page.getByRole('heading', { level: 1, name: 'Round “Yes/No Round”', exact: true })).toBeVisible();
    await expect(page.locator('#round-header-menu [aria-current]')).toHaveText('File rules');
    await expect(page).toHaveTitle(/^File rules: round “Yes\/No Round”/);
    await expect(page.getByLabel('Round name (optional)')).toHaveValue('Yes/No Round');

    // no Jurors panel and no line about the texts for the jurors (question B3 of
    // docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md): they are "Jurors and voting"'s, the header's tab
    await expect(page.getByRole('button', { name: 'Jurors', exact: true })).toHaveCount(0);
    await expect(page.locator('#round-form-jurors-texts')).toHaveCount(0);
    // File rules' own job polls answered before its tab leaves it (WebKit, heldPollsIn)
    await heldPollsIn(page);
    await page.locator('#round-header-tab-jurors').click();
    await expect(page).toHaveURL((url) => url.pathname === `/admin/rounds/${fixture.roundBinaryId}/jurors`);
    await expect(page.getByRole('cell', { name: fixture.accounts.juror.login, exact: true })).toBeVisible();
    // its jurors' pause and resume post back to that page (from=jurors)
    const pause = page.locator('#round-jurors-jurors form[id^="set-active-form-"]').first();
    await expect(pause).toHaveAttribute('action', '/round/setrounduser');
    await expect(pause.locator('input[name="from"]')).toHaveValue('jurors');
  });

  // the texts' draft on Jurors and voting (round-form-draft.js under the texts' own key; docs/plans/
  // 2026-12-04-jurors-and-voting.md, Review Focus 2): typed directions survive a reload and another section's button.
  // The browser asks before a reload; not before the page's own forms (Pause/Resume, the previews, the confirms), which
  // come back to the page with the draft (part 2's fix wave).
  // What it changes on the shared binary round, and puts back: this engine's pause juror (fixture.pauseJuror, whom no
  // spec signs in as or reads, one for each engine) is paused and resumed; the directions are saved as this engine's
  // text, then as the round's own again
  test("keeps the directions typed on Jurors and voting through a reload and a juror's Pause and Resume, until Save", { tag: '@A-32' },
    async ({ page, fixture, browserName }) => {
      expect(fixture.pauseJuror, 'server.json lists a juror to pause: restart the fixture').toBeTruthy();
      await page.goto(`/admin/rounds/${fixture.roundBinaryId}/jurors`);
      const directions = page.locator('#directions');
      const restored = page.locator('#round-draft-restored');
      const save = page.locator('#round-texts-save-button');
      const before = await directions.inputValue();
      const typed = `Look at the light, not the monument (${browserName})`;
      const dialogs = [];
      const asked = () => dialogs.filter((type) => type === 'beforeunload').length;
      page.on('dialog', (dialog) => { dialogs.push(dialog.type()); dialog.accept(); });
      await expect(restored).toBeHidden();
      await directions.click();
      await directions.fill(typed);

      // a reload: the browser asks; accepted, the page has the typed directions from the draft, says so, and asks again
      // before it is left (the form's autocomplete="off": no browser puts the text back as the form's own)
      await page.reload();
      expect(asked()).toBe(1);
      await expect(directions).toHaveValue(typed);
      await expect(restored).toBeVisible();
      await expect(restored).toHaveText('Restored your unsaved changes from this tab.');

      // Pause: the page's own form, no question; the page comes back with the typed directions
      const row = page.getByRole('row').filter({ has: page.getByRole('cell', { name: fixture.pauseJuror.login, exact: true }) });
      await row.getByRole('button', { name: "Pause the juror's voting" }).click();
      await expect(row.getByRole('button', { name: "Resume the juror's voting" })).toBeVisible();
      expect(asked()).toBe(1);
      await expect(directions).toHaveValue(typed);
      await expect(restored).toBeVisible();

      // Resume (the fixture's state again): no question, still kept
      await row.getByRole('button', { name: "Resume the juror's voting" }).click();
      await expect(row.getByRole('button', { name: "Pause the juror's voting" })).toBeVisible();
      expect(asked()).toBe(1);
      await expect(directions).toHaveValue(typed);
      await expect(restored).toBeVisible();

      // Save: no question, the draft gone, the value stored, its message at the texts (where the save lands)
      await save.click();
      await expect(page.locator('#round-jurors-texts #flash-success')).toContainText('are saved');
      await expect(page.locator('#flash-success')).toBeInViewport();
      expect(asked()).toBe(1);
      await expect(restored).toBeHidden();
      await expect(directions).toHaveValue(typed);
      await page.reload();
      expect(asked()).toBe(1);
      await expect(directions).toHaveValue(typed);
      await expect(restored).toBeHidden();

      // the round's own directions back
      await directions.fill(before);
      await save.click();
      await expect(page.locator('#round-jurors-texts #flash-success')).toContainText('are saved');
      await expect(directions).toHaveValue(before);
    });

  test('changes a round\'s name on File rules, resets the form, and the round keeps its name', { tag: '@A-02' }, async ({ page, fixture }) => {
    const form = `/admin/rounds/${fixture.roundBinaryId}/rules`;
    await page.goto(form);
    const name = page.getByLabel('Round name (optional)');
    await expect(name).toHaveValue('Yes/No Round');
    // a tab: no Cancel (design D, step 5, question B7)
    await expect(page.getByRole('link', { name: 'Cancel' })).toHaveCount(0);
    await name.fill('Renamed and cancelled');
    const posts = [];
    page.on('request', (r) => { if (r.method() === 'POST') posts.push(r.url()); });
    // Reset form asks first, then reloads the stored values
    page.once('dialog', (dialog) => dialog.accept());
    // given out: Name and track's own form and its own Reset form (task B5 of the frame-and-file-rules plan)
    await Promise.all([page.waitForURL((url) => url.pathname === form),
      page.getByRole('form', { name: 'Name and track' }).getByRole('button', { name: 'Reset form' }).click()]);
    await expect(page.getByLabel('Round name (optional)')).toHaveValue('Yes/No Round');
    expect(posts, 'Reset saves nothing').toEqual([]);
    await page.goto(form);
    await expect(page.getByLabel('Round name (optional)')).toHaveValue('Yes/No Round');
  });

  // adding a juror (round_rebalance): on Jurors and voting only, read only here (a POST would change the round the
  // other tests vote in). The statistics are a page to read: no Add juror…, no Change…, only the header's tab to the page;
  // there, under the round's jurors, the select of the contest's jurors outside the round, or the line that there is
  // none left
  test("adds a juror on Jurors and voting, opened from the statistics, which have no Add juror…", { tag: '@A-04' },
    async ({ page, fixture }) => {
      await page.goto(`/roundstat/${fixture.roundBinaryId}`);
      await expect(page.getByRole('link', { name: 'Add juror…' })).toHaveCount(0);
      await expect(page.locator('#round-quorum-line')).toBeVisible();
      await expect(page.locator('#round-quorum-line a')).toHaveCount(0);
      await page.locator('#round-header-tab-jurors').click();
      await expect(page).toHaveURL((url) => url.pathname === `/admin/rounds/${fixture.roundBinaryId}/jurors`);
      await expect(page.locator('#round-jurors-jurors table.wlx-stat-table tbody tr').first()).toBeVisible();
      await expect(page.locator('#round-jurors-add')).toBeVisible();
      await expect(page.locator('#round-juror-add-choose, #round-juror-add-none').first()).toBeVisible();
    });

  // reassigning a juror's unrated files (round_rebalance), read only here (a POST would change the round the
  // other tests vote in). Every vote in the fixture's binary round is rated (±1), none unrated: no
  // juror gets "Reassign files…" on Jurors and voting (the statistics have none at all), and its reassign opened by
  // its address says there is nothing to reassign, with no receivers and no confirm. Juror 20 (no test signs in as them) keeps it so whatever the voting
  // tests do.
  // The ticks of a round of one juror per file with unrated files: review.spec.js
  test("shows Reassign files… only for jurors with unrated files; the reassign says when there is nothing to reassign",
    { tag: '@A-04' }, async ({ page, fixture }) => {
      await page.goto(`/roundstat/${fixture.roundBinaryId}`);
      await expect(page.locator('a.round-juror-reassign')).toHaveCount(0);
      await page.goto(`/admin/rounds/${fixture.roundBinaryId}/jurors`);
      const row = page.locator('#round-jurors-jurors').getByRole('row')
        .filter({ has: page.getByRole('cell', { name: 'juror20@gatling.test', exact: true }) });
      await expect(row).toHaveCount(1);
      await expect(row.locator('a.round-juror-reassign')).toHaveCount(0);
      const href = await row.locator('a[href*="/user/"]').first().getAttribute('href');
      const jurorId = href.match(/\/user\/(\d+)\//)[1];
      await page.goto(`/admin/rounds/${fixture.roundBinaryId}/jurors?reassign=${jurorId}`);
      await expect(page.locator('#round-juror-reassign-heading')).toContainText('unrated files in round');
      await expect(page.locator('#round-juror-reassign-files')).toHaveAttribute('data-unrated', '0');
      await expect(page.locator('#round-juror-reassign-refused')).toContainText('there is nothing to reassign');
      await expect(page.locator('#round-juror-reassign-form')).toHaveCount(0);
      await expect(page.locator('#round-juror-reassign-receivers')).toHaveCount(0);
      await expect(page.locator('#round-juror-reassign-cancel')).toBeVisible();
    });

  test('opens the new round form, whose fields follow the choices', { tag: '@A-01' }, async ({ page, fixture }) => {
    await page.goto(`/admin/rounds/new?contestId=${fixture.contestId}`);
    // the round's header (design D, step 3): "Add round", and the three steps, the first current, none a link
    await expect(page.getByRole('heading', { level: 1, name: 'Add round' })).toBeVisible();
    await expect(page.locator('#round-header-menu li[data-step]')).toHaveCount(3);
    // (its one link is the setup's steps' help, to the guide)
    await expect(page.locator('#round-header-menu a:not(.help-link)')).toHaveCount(0);
    await expect(page.getByLabel('Round name (optional)')).toHaveValue('');
    await expect(page.getByLabel('Vote type')).toHaveCount(0);
    await expect(page.getByLabel('Highest rate')).toHaveCount(0);
    await expect(page.getByLabel('File score')).toHaveCount(0);
  });

  // At a phone's width the users and rounds tables scroll inside their .table-responsive box
  // (position-relative, so their visually hidden labels don't widen the page): the page itself
  // has no horizontal scroll. The contests page's own check is in root's suggestion test.
  test('keeps the users and rounds pages within a phone\'s width, their tables scrolling in their boxes', { tag: ['@A-07', '@A-03'] },
    async ({ page, fixture }) => {
      await page.setViewportSize({ width: 390, height: 800 });
      // the rounds page kept as loaded while another worker's round job there ends (holdJobPolls)
      await holdJobPolls(page);
      for (const path of [`/admin/users?contestId=${fixture.contestId}`, `/admin/rounds?contestId=${fixture.contestId}`]) {
        await page.goto(path);
        await expect(page.locator('.table-responsive table').first()).toBeVisible();
        const widths = await page.evaluate(() => ({
          page: document.documentElement.scrollWidth, window: document.documentElement.clientWidth }));
        expect(widths.page, `${path}: no horizontal scroll of the page`).toBeLessThanOrEqual(widths.window);
      }
    });
});

test.describe('root', () => {
  test.use({ role: 'root' });

  // a round of one juror (the maintainer's note of 2026-11-19), read only: the juror has unrated files,
  // but nobody else in the round could receive them, so no "Reassign files…" on Jurors and voting; its reassign
  // opened by its address refuses, with no receivers and no confirm
  test("shows no Reassign files… in a round of one juror; the reassign says there is nobody to reassign to",
    { tag: '@A-04' }, async ({ page, fixture }) => {
      test.skip(!fixture.aloneRound, "no one-juror round in the guides' screenshot mode");
      const { roundId, jurorId } = fixture.aloneRound;
      await page.goto(`/admin/rounds/${roundId}/jurors`);
      const row = page.locator('#round-jurors-jurors').getByRole('row')
        .filter({ has: page.getByRole('cell', { name: 'one-juror@ui-shots.test', exact: true }) });
      await expect(row).toHaveCount(1);
      await expect(page.locator('a.round-juror-reassign')).toHaveCount(0);
      await page.goto(`/admin/rounds/${roundId}/jurors?reassign=${jurorId}`);
      await expect(page.locator('#round-juror-reassign-heading')).toContainText('unrated files in round');
      await expect(page.locator('#round-juror-reassign-files')).toHaveAttribute('data-unrated', '3');
      await expect(page.locator('#round-juror-reassign-refused')).toContainText('be reassigned: no other juror of the round has an active jury membership');
      await expect(page.locator('#round-juror-reassign-form')).toHaveCount(0);
      await expect(page.locator('#round-juror-reassign-receivers')).toHaveCount(0);
      await expect(page.locator('#round-juror-reassign-cancel')).toBeVisible();
    });

  // "Juror to add" with more jurors than room above and below the field (the maintainer, 2026-12-10): Chrome opened
  // the native select's long list (with its own scrollbar) upward, clamped at the top of the page area and so over the
  // field, and the release of the click that opened it picked the juror under the pointer. Playwright's input reaches
  // the page, never Chrome's popup, so a native select passes a press here: the test asks for what prevents it, a
  // searchable list (select-search.js), the page's own, under the field. A press held as a person holds it opens the
  // list, picks no one and sends no change. Read only.
  test('opens "Juror to add" under its field with a press, picking no one, however little room is above it',
    { tag: '@A-04' }, async ({ page, fixture }) => {
      test.skip(!fixture.addJurorRoundId, "no add-juror round in the guides' screenshot mode");
      await page.setViewportSize({ width: 1366, height: 420 });
      await page.goto(`/admin/rounds/${fixture.addJurorRoundId}/jurors`);
      const select = page.locator('#round-juror-add-select');
      await expect(select.locator('option')).toHaveCount(50);
      // Tom Select's combo box (the select it hides is a second one of the name: ui practices §4.1), and the box
      // around it that a person clicks
      const combo = page.locator('#round-juror-add-select-ts-control');
      await expect(combo).toHaveAccessibleName('Juror to add');
      const field = combo.locator('..');
      await expect(field).toBeVisible();
      const chosen = await select.inputValue();
      await select.evaluate((s) => {
        window.wlxChanges = 0;
        s.addEventListener('change', () => { window.wlxChanges += 1; });
      });
      // the field 180 px from the window's top: less room above it than the list of fifty needs, and less below
      await field.evaluate((f) => window.scrollBy({ top: f.getBoundingClientRect().top - 180, behavior: 'instant' }));
      const box = await field.boundingBox();
      await page.mouse.move(box.x + box.width / 2, box.y + box.height / 2);
      await page.mouse.down();
      // the press's length, as a person holds it (Chrome's native list picked on this release): not a wait for a state
      await page.waitForTimeout(150);
      await page.mouse.up();
      const list = page.getByRole('listbox');
      await expect(list).toBeVisible();
      await expect(list.getByRole('option')).toHaveCount(50);
      const at = await field.boundingBox();
      expect((await list.boundingBox()).y, 'the list under the field').toBeGreaterThanOrEqual(at.y + at.height - 1);
      expect(await select.inputValue()).toBe(chosen);
      expect(await page.evaluate(() => window.wlxChanges)).toBe(0);
      // Escape closes it, the choice as it was
      await page.keyboard.press('Escape');
      await expect(list).toBeHidden();
      expect(await select.inputValue()).toBe(chosen);
      // a juror found by typing, then "Add juror…": its preview (a GET; nothing is added). The field keeps its width
      // as it is left, so the button stays under the press
      await page.setViewportSize({ width: 1366, height: 900 });
      const add = page.getByRole('button', { name: 'Add juror…', exact: true });
      const left = await add.boundingBox();
      await field.click();
      await page.keyboard.type('Add Juror 37');
      // the typed text filters the list (once Tom Select has read it: an option clicked before, in Firefox, was
      // chosen and then the list opened again for the text)
      await expect(list.getByRole('option')).toHaveCount(1);
      expect(await add.boundingBox(), 'the button where it was while the field is focused').toEqual(left);
      await list.getByRole('option', { name: 'Add Juror 37 (add-juror-37@ui-shots.test)', exact: true }).click();
      await expect(list).toBeHidden();
      const picked = await select.inputValue();
      expect(picked).not.toBe(chosen);
      await add.click();
      await expect(page).toHaveURL((url) => url.searchParams.get('add') === picked);
      await expect(page.locator('#round-juror-add-select-ts-control')).toHaveAccessibleName('Juror to add');
      expect(await select.inputValue()).toBe(picked);
    });

  test('opens the contests page', { tag: '@R-01' }, async ({ page }) => {
    await page.goto('/contests');
    await expect(page.getByRole('heading', { level: 1, name: 'Contests' })).toBeAttached();
    // the latest year of the contests by default (2026); the fixture's 2025 contest in All years
    await page.goto('/contests?year=all');
    await expect(page.getByRole('cell', { name: /Wiki Loves Monuments/ }).first()).toBeVisible();
  });

  // The add row's source field is in the table's .table-responsive box, which would clip its
  // suggestions: they hang from the body (data-category-suggest-dropdown-parent), under the
  // field, moving with the page, in the page's colours. Commons' answer comes from this test's
  // route (a page's route goes before the guard's): nothing reaches Commons.
  test('suggests a new contest\'s source under its field, outside the table\'s box, in the dark theme', { tag: '@R-01' },
    async ({ page, baseURL }) => {
      const titles = Array.from({ length: 10 }, (_, i) => `Category:Wiki Loves Earth ${2016 + i}`);
      await page.route('https://commons.wikimedia.org/w/api.php**', (route) => route.fulfill({
        status: 200, contentType: 'application/json', headers: { 'access-control-allow-origin': '*' },
        body: JSON.stringify({ batchcomplete: true, query: { prefixsearch: titles.map((title, i) => ({ ns: 14, title, pageid: i + 1 })) } }),
      }));
      await page.context().addCookies([{ name: 'theme', value: 'dark', url: baseURL }]);
      await page.goto('/contests');
      const control = page.locator('#images-ts-control');
      await control.fill('Category:Wiki');
      const dropdown = page.locator('body > .ts-dropdown');
      await expect(dropdown).toBeVisible();
      await expect(dropdown.locator('.option')).toHaveCount(titles.length);
      expect(await page.locator('.table-responsive .ts-dropdown').count()).toBe(0);
      // under the field, at its left edge, and still there after the page scrolls (null if the
      // list or its field has no box)
      const place = async () => {
        const [c, d] = [await control.locator('xpath=ancestor::div[contains(@class,"ts-control")][1]').boundingBox(),
          await dropdown.boundingBox()];
        return c && d ? { below: d.y - (c.y + c.height), left: d.x - c.x } : null;
      };
      const before = await place();
      expect(before, 'the open list and its field have boxes').not.toBeNull();
      expect(before.below).toBeGreaterThanOrEqual(0);
      expect(before.below).toBeLessThan(12);
      expect(Math.abs(before.left)).toBeLessThan(2);
      await page.evaluate(() => window.scrollBy(0, 40));
      // Tom Select repositions the list in a scroll handler from the field's fractional box and
      // rounds it, so after the scroll it may sit a pixel off (WebKit): wait for it to settle
      // within 1px of where it was, not for exact equality.
      await expect.poll(async () => {
        const after = await place();
        return after ? Math.max(Math.abs(after.below - before.below), Math.abs(after.left - before.left)) : Infinity;
      }).toBeLessThanOrEqual(1);
      // the page's colours (data-bs-theme on <html>), not the light defaults
      const colours = await page.evaluate(() => {
        const d = getComputedStyle(document.querySelector('body > .ts-dropdown'));
        const b = getComputedStyle(document.body);
        return { dropdown: [d.backgroundColor, d.color], body: [b.backgroundColor, b.color] };
      });
      expect(colours.dropdown).toEqual(colours.body);
      // the keys still choose a suggestion
      await control.press('ArrowDown');
      await control.press('Enter');
      await expect(page.locator('#images')).toHaveValue(titles[0]);

      // a phone's width: the table scrolls sideways in its box (the page doesn't); when the box
      // scrolls, an open list follows the field while the field is wholly in the box's view and
      // closes once it isn't (category-suggest.js; no window event then), so it never widens
      // the page, whichever way the box scrolls
      await page.setViewportSize({ width: 390, height: 800 });
      await page.goto('/contests');
      // the page itself doesn't scroll sideways: the box (position-relative) contains the hidden
      // label and Tom Select's hidden input, and the open list fits under the field
      const pageFits = () => page.evaluate(() => document.documentElement.scrollWidth <= document.documentElement.clientWidth);
      const box = page.locator('.table-responsive').filter({ has: page.locator('#images') });
      // the box, the field (Tom Select's wrapper, which category-suggest.js measures), its
      // control and the list (null when closed), read in one turn of the page's script, so that
      // nothing moves or closes between the reads
      const boxState = () => box.evaluate((el) => {
        const rect = (e) => {
          const b = e.getBoundingClientRect();
          return { left: b.left, right: b.right, top: b.top, bottom: b.bottom };
        };
        const wrapper = el.querySelector('#images-ts-control').closest('.ts-wrapper');
        const list = document.querySelector('body > .ts-dropdown');
        const open = !!list && getComputedStyle(list).display !== 'none' && list.getBoundingClientRect().height > 0;
        return { visible: rect(el), field: rect(wrapper), control: rect(wrapper.querySelector('.ts-control')),
          list: open ? rect(list) : null };
      });
      // category-suggest.js's rule: the whole field in the box's view (a pixel's slack), or the
      // left edge of a field wider than the box
      const fieldInView = ({ visible, field }) => {
        const leftIn = field.left >= visible.left - 1 && field.left <= visible.right;
        if (field.right - field.left > visible.right - visible.left) return leftIn;
        return field.left >= visible.left - 1 && field.right <= visible.right + 1;
      };
      // what the list should do after a box scroll, and what it does
      const followState = (s) => {
        if (!fieldInView(s)) return s.list === null ? 'closed' : 'open, its field out of view';
        if (s.list === null) return 'closed, its field in view';
        return Math.abs(s.list.left - s.control.left) < 3 ? 'under the field' : 'not under the field';
      };
      for (const by of [60, -60, 200, -200]) {
        await control.fill('Category:Wiki'); // scrolls the box to the field, and opens the list
        await expect(dropdown).toBeVisible();
        await expect(dropdown.locator('.option')).toHaveCount(titles.length);
        expect(await pageFits(), 'open, before the box scrolls').toBe(true);
        const moved = await box.evaluate((el, delta) => {
          const start = el.scrollLeft;
          el.scrollLeft = start + delta;
          return el.scrollLeft - start;
        }, by);
        if (moved === 0) continue; // already at that end of the box
        // under the field at its left edge while the field is in view, closed once it isn't (the
        // box's scroll event, and so the list's move, can come a frame after the scroll: polled)
        await expect.poll(async () => {
          const state = followState(await boxState());
          return state === 'closed' || state === 'under the field' ? 'as expected' : state;
        }, `after the box scrolled by ${moved}`).toBe('as expected');
        const after = await boxState();
        if (after.list) expect(after.list.top - after.control.bottom).toBeGreaterThanOrEqual(0);
        expect(await pageFits(), `after the box scrolled by ${moved}`).toBe(true);
        await control.press('Escape');
      }
    });
});
