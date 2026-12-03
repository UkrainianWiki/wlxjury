// The round's Directions button and its dialog (the maintainer's decision of 2026-12-01;
// snippets/roundDirections, round-directions.js): in the juror gallery's top bar and in the large
// view's row of buttons, never a box above the files or a section of the side column. The fixture's
// rated round has a deadline, directions and a coordinator note (gatling.setup.UiShotsServer, V119).
// The button's name says "(new)" until the dialog was opened in this browser; the dialog is a native
// modal: the focus goes into it, Esc closes it and the focus comes back to the button; the large
// view's keys neither vote nor move while it is open. On a phone the button stays in the window.
import { test, expect } from '../lib/fixtures.js';
import { galleryPath, largePath } from '../lib/actions.js';

test.use({ role: 'juror' });
// longer than the config's 60 s: open() may load a page again for up to 90 s while the rated round
// is closing (below), and the test goes on after it
test.describe.configure({ timeout: 150_000 });

const unread = (page) => page.getByRole('button', { name: 'Directions (new)', exact: true });
const read = (page) => page.getByRole('button', { name: 'Directions', exact: true });
const dialog = (page) => page.getByRole('dialog', { name: 'Directions for jurors' });
/**
 * Opens `path` (the rated round's gallery or large view) and waits for round-directions.js to have
 * set the button up: the dot is hidden as rendered, so a check of it before then would pass
 * whatever the script does. Loaded again while the page has no button: in Chromium,
 * cut-picker.spec.js saves a round with the rated round as its previous round, and while that
 * round's files are found the rated round is frozen, its juror pages saying "Round closing" for a
 * few seconds (GalleryService.RoundState.Closing; CI run 46665549476 met it here).
 */
async function open(page, path) {
  await expect(async () => {
    await page.goto(path);
    await expect(page.locator('#round-directions-button[data-directions-ready]')).toHaveCount(1, { timeout: 2_000 });
  }).toPass({ timeout: 90_000, intervals: [500, 1_000, 2_000] });
}

test('a juror reads the directions from the gallery\'s top bar; the dot goes once they are read', { tag: '@J-39' },
  async ({ page, fixture }) => {
    const { juror } = fixture.accounts;
    const gallery = galleryPath(fixture.roundRatingId, juror.id);
    await open(page, gallery);
    const button = unread(page);
    await expect(button).toBeVisible();
    await expect(page.locator('nav.navbar #nav-directions')).toContainText('Directions');
    await expect(page.locator('.wlx-unread-dot')).toBeVisible();
    // nothing above the files: the details only in the closed dialog
    await expect(page.locator('#round-details')).toBeHidden();

    // by the keyboard: Enter on the focused button
    await button.focus();
    await page.keyboard.press('Enter');
    const d = dialog(page);
    await expect(d).toBeVisible();
    await expect(d.locator('#round-deadline time')).toHaveAttribute('datetime', '2026-12-15');
    await expect(d.locator('#round-deadline')).toContainText('for information');
    await expect(d.locator('#round-directions')).toContainText('Use the whole scale');
    await expect(d.locator('#round-coordinator-note')).toHaveCount(0);
    await expect(d.getByRole('button', { name: 'Close' })).toBeFocused();

    await page.keyboard.press('Escape');
    await expect(d).toBeHidden();
    await expect(read(page)).toBeVisible();
    await expect(page.locator('.wlx-unread-dot')).toBeHidden();
    await expect(read(page)).toBeFocused();

    await open(page, gallery);
    await expect(read(page)).toBeVisible();
    await expect(page.locator('.wlx-unread-dot')).toBeHidden();
    // changed directions (another version) bring the dot back; the key is the account's and the round's
    await page.evaluate(([account, round]) => localStorage.setItem(`wlx.directions.${account}.${round}`, 'an older version'),
      [juror.id, fixture.roundRatingId]);
    await open(page, gallery);
    await expect(unread(page)).toBeVisible();
    // its close button closes it too
    await unread(page).click();
    await dialog(page).getByRole('button', { name: 'Close' }).click();
    await expect(dialog(page)).toBeHidden();
    await expect(read(page)).toBeVisible();
  });

test('in the large view: the row\'s last button; keys neither vote nor move while it is open', { tag: '@J-39' },
  async ({ page, fixture }) => {
    const { juror } = fixture.accounts;
    const url = largePath(fixture.roundRatingId, juror.id, juror.ratedPageId);
    await open(page, url);
    await expect(page.locator('#large-round-details')).toHaveCount(0);
    const button = page.locator('.large-nav').getByRole('button', { name: /^Directions/ });
    await expect(button).toBeVisible();
    const posts = [];
    page.on('request', (r) => { if (r.method() === 'POST') posts.push(r.url()); });

    await button.click();
    await expect(dialog(page)).toBeVisible();
    for (const key of ['4', 'ArrowDown', 'End', 'Delete']) await page.keyboard.press(key);
    // still open: the keys were the dialog's
    await expect(dialog(page)).toBeVisible();
    await page.keyboard.press('Escape');
    await expect(dialog(page)).toBeHidden();
    // Esc closed the dialog, not the large view: still the same file, nothing voted
    expect(new URL(page.url()).pathname).toBe(url);
    expect(posts).toEqual([]);
  });

test('in the large view, Space and Enter on the focused button open the dialog and vote nothing', { tag: '@J-39' },
  async ({ page, fixture }) => {
    // the fixture's directions are the rated round's, where Space gives no vote; the button keeps
    // Space and Enter from the page's keys either way (round-directions.js keepKey)
    const { juror } = fixture.accounts;
    const url = largePath(fixture.roundRatingId, juror.id, juror.ratedPageId);
    await open(page, url);
    const button = page.locator('.large-nav').getByRole('button', { name: /^Directions/ });
    const posts = [];
    page.on('request', (r) => { if (r.method() === 'POST') posts.push(r.url()); });
    for (const key of ['Space', 'Enter']) {
      await button.focus();
      await page.keyboard.press(key);
      await expect(dialog(page), `${key} opens it`).toBeVisible();
      await page.keyboard.press('Escape');
      await expect(dialog(page)).toBeHidden();
      // opened by the keyboard, the focus comes back to the button
      await expect(button).toBeFocused();
    }
    expect(new URL(page.url()).pathname).toBe(url);
    expect(posts).toEqual([]);
  });

test('an organizer sees the coordinator note in the dialog', { tag: '@O-09' },
  async ({ contextAs, fixture }) => {
    const context = await contextAs('organizer');
    const page = await context.newPage();
    await open(page, galleryPath(fixture.roundRatingId, 0));
    await unread(page).click();
    const d = dialog(page);
    await expect(d.locator('#round-coordinator-note')).toContainText('national jury');
    await expect(d.locator('#round-coordinator-note-label')).toBeVisible();
    await context.close();
  });

test('on a phone the button stays in the window, and the dialog fits it', { tag: '@J-39' },
  async ({ contextAs, fixture }) => {
    const width = 390;
    const context = await contextAs('juror', { viewport: { width, height: 844 } });
    const page = await context.newPage();
    await open(page, galleryPath(fixture.roundRatingId, fixture.accounts.juror.id));
    const button = unread(page);
    await expect(button).toBeInViewport();
    await button.click();
    const box = await dialog(page).boundingBox();
    expect(box.x).toBeGreaterThanOrEqual(0);
    expect(box.x + box.width).toBeLessThanOrEqual(width);
    expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(width);
    await context.close();
  });
