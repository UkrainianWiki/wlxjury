// File rules of a round given out (task B5 of docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md, Review Focus 2):
// each section its own form, named by its heading, its own button inside it, its typed text a draft of its own
// (round-form-draft.js, controllers.RoundFormDraft.sectionKey). As the contest's admin on the fixture's binary round
// (open, given out): text typed in New and extra files stays when Name and track's Save is pressed (no browser question;
// File rules comes back with the text and says so); Name and track's Reset form discards Name and track's typed text
// only, New and extra files' staying; a reload asks. Then each of the four forms submitted once: it lands where it should
// and posts its section and its own fields, none of another form's (the request's body read here).
//
// It writes nothing to the fixture but a preview job (as source-preview.spec.js does): Name and track and the conflicts
// are saved as they are, "Give out the files" is pressed with nothing ticked (refused), and the typed list is never
// given out.
import { test, expect } from '../lib/fixtures.js';

/** Opens New and extra files' "Add extra files" and waits for its opening to end (Bootstrap's `show`, the transition
  * done): while it opens the panel clips its content and Playwright scrolls inside it, so the panel's growth moves a box
  * between the press and the release, and a `check()` then fails with "did not change its state" (A-42's flake). */
const openExtraFiles = async (newFiles) => {
  await newFiles.getByRole('button', { name: 'Add extra files' }).click();
  await expect(newFiles.locator('#collapseAddFiles')).toHaveClass(/\bshow\b/);
};

test.describe('an admin', () => {
  test.use({ role: 'admin' });

  test('keeps a section\'s typed text when another section\'s button is pressed, and asks before the page is left',
    { tag: ['@A-42'] }, async ({ page, fixture }) => {
      const rules = `/admin/rounds/${fixture.roundBinaryId}/rules`;
      await page.goto(rules);
      const nameForm = page.getByRole('form', { name: 'Name and track' });
      const newFiles = page.getByRole('form', { name: 'New and extra files' });
      await expect(nameForm.getByRole('button', { name: 'Save' })).toBeVisible();
      await expect(newFiles.getByRole('button', { name: 'Give out the files' })).toBeVisible();
      await expect(page.getByRole('form', { name: 'Which files' }).getByRole('button', { name: 'Preview the change' })).toBeVisible();
      const dialogs = [];
      const asked = () => dialogs.filter((type) => type === 'beforeunload').length;
      page.on('dialog', (dialog) => { dialogs.push(dialog.type()); dialog.accept(); });

      // typed in New and extra files (its list opened first)
      await openExtraFiles(newFiles);
      const list = newFiles.locator('textarea[name="fileList"]');
      await list.click();
      await list.fill('File:Typed for the draft.jpg');

      // Name and track's Save, its name as it is: no question; File rules again with its message, the typed list back
      await nameForm.getByRole('button', { name: 'Save' }).click();
      await expect(page.locator('#flash-success')).toContainText('is saved');
      expect(asked()).toBe(0);
      await expect(list).toHaveValue('File:Typed for the draft.jpg');
      await expect(page.locator('#round-rules-new-files-draft-restored')).toBeVisible();
      await expect(page.locator('#round-rules-name-draft-restored')).toBeHidden();

      // Name and track's Reset form (its confirm accepted): its typed name gone, New and extra files' typed list kept,
      // no question about leaving the page
      const name = nameForm.locator('input[name="name"]');
      const storedName = await name.inputValue();
      await name.fill(`${storedName} typed`);
      const reset = nameForm.getByRole('button', { name: 'Reset form' });
      await expect(reset).toBeVisible();
      await reset.click();
      await expect(name).toHaveValue(storedName);
      await expect(list).toHaveValue('File:Typed for the draft.jpg');
      expect(dialogs).toContain('confirm');
      expect(asked()).toBe(0);

      // a reload: the browser asks; accepted, "Leave" drops the draft as the one form's does
      await page.reload();
      expect(asked()).toBe(1);
      await expect(list).toHaveValue('');
      await expect(page.locator('#round-rules-new-files-draft-restored')).toBeHidden();
    });

  test('submits each of the four forms to its own action: its section and its own fields only, landing where it should',
    { tag: ['@A-42'] }, async ({ page, fixture, diagnostics }) => {
      test.setTimeout(120_000);
      // "Give out the files" with nothing ticked: its refusal is the 400 page
      diagnostics.expectStatus(400);
      const roundId = fixture.roundBinaryId;
      const rules = `/admin/rounds/${roundId}/rules`;
      // the posted field names of a request (url-encoded, or multipart as Which files posts)
      const fields = (request) => {
        const body = request.postData() ?? '';
        const type = request.headers()['content-type'] ?? '';
        if (type.startsWith('multipart/form-data')) {
          return [...body.matchAll(/name="([^"]+)"/g)].map((m) => m[1])
            .reduce((map, n) => map.set(n, [...(map.get(n) ?? []), '']), new Map());
        }
        return [...new URLSearchParams(body)].reduce((map, [k, v]) => map.set(k, [...(map.get(k) ?? []), v]), new Map());
      };
      const sectionOf = (request) => new URLSearchParams(request.postData() ?? '').getAll('section');
      // presses `button` of `form`, returns the POST it sent
      const submit = async (button) => {
        const posted = page.waitForRequest((r) => r.method() === 'POST');
        await button.click();
        return posted;
      };
      const others = { name: ['name', 'trackLabel'], coi: ['excludeCoi'], 'new-files': ['newImages', 'fileList', 'topUpWaiting'],
        files: ['sourceMode', 'sourcePreview', 'minMpx'] };
      const foreign = (own, posted) => Object.entries(others).filter(([s]) => s !== own).flatMap(([, f]) => f)
        .filter((f) => posted.has(f));

      // Name and track's Save, as it is: back on File rules, saved
      await page.goto(rules);
      let request = await submit(page.getByRole('form', { name: 'Name and track' }).getByRole('button', { name: 'Save' }));
      expect(new URL(request.url()).pathname).toBe('/admin/rounds/save');
      expect(sectionOf(request)).toEqual(['name']);
      expect(fields(request).has('name')).toBe(true);
      expect(foreign('name', fields(request))).toEqual([]);
      await expect(page).toHaveURL((url) => url.pathname === rules);
      await expect(page.locator('#flash-success')).toContainText('is saved');

      // the conflicts' Save, the box as it is: back on File rules
      await page.goto(rules);
      request = await submit(page.getByRole('form', { name: 'Conflicts of interest' }).getByRole('button', { name: 'Save' }));
      expect(new URL(request.url()).pathname).toBe('/admin/rounds/save');
      expect(sectionOf(request)).toEqual(['coi']);
      expect(foreign('coi', fields(request))).toEqual([]);
      await expect(page).toHaveURL((url) => url.pathname === rules);

      // "Give out the files" with nothing ticked: refused in its own section, nothing given out
      await page.goto(rules);
      const newFiles = page.getByRole('form', { name: 'New and extra files' });
      for (const box of await newFiles.locator('input[type="checkbox"]:checked').all()) await box.uncheck();
      request = await submit(newFiles.getByRole('button', { name: 'Give out the files' }));
      expect(new URL(request.url()).pathname).toBe('/admin/rounds/save');
      expect(sectionOf(request)).toEqual(['new-files']);
      expect(foreign('new-files', fields(request))).toEqual([]);
      await expect(page.locator('#round-rules-new-files #round-form-errors')).toBeVisible();
      await expect(page.locator('#flash-success')).toHaveCount(0);

      // Which files' Preview the change: the preview's own action, no section; on the preview's page
      await page.goto(rules);
      const files = page.getByRole('form', { name: 'Which files' });
      if (!(await files.locator('input[name="sourceMode"]:checked').count())) {
        await files.getByRole('radio', { name: /^All contest files/ }).check();
      }
      request = await submit(files.getByRole('button', { name: 'Preview the change' }));
      expect(new URL(request.url()).pathname).toBe(`/admin/rounds/${roundId}/source/preview`);
      expect(fields(request).has('section')).toBe(false);
      expect(fields(request).has('sourceMode')).toBe(true);
      expect(foreign('files', fields(request))).toEqual([]);
      await expect(page).toHaveURL((url) => new RegExp(`^/admin/rounds/${roundId}/source/preview/\\d+$`).test(url.pathname));
    });

  test('asks New and extra files\' "Yes, add them" whatever is ticked in Which files, whose form it doesn\'t send',
    { tag: ['@A-42'] }, async ({ page, fixture }) => {
      await page.goto(`/admin/rounds/${fixture.roundBinaryId}/rules`);
      const newFiles = page.getByRole('form', { name: 'New and extra files' });
      const confirm = newFiles.locator('[data-to-contest-confirm="extrasToContest"]');
      test.skip(await confirm.count() === 0, 'the fixture round adds its extra files to the contest\'s files anyway');
      // Which files: File list, its own "Also add these files to the contest's files" ticked (not sent)
      const files = page.getByRole('form', { name: 'Which files' });
      await files.getByRole('radio', { name: /^File list/ }).check();
      await files.locator('input[name="listToContest"]').check();
      // New and extra files: a list and its own box ticked: its confirmation shown and required
      await openExtraFiles(newFiles);
      await newFiles.locator('textarea[name="fileList"]').fill('File:Typed for the confirmation.jpg');
      await newFiles.locator('input[name="extrasToContest"]').check();
      await expect(confirm).toBeVisible();
      await expect(confirm.locator('input[type="checkbox"]')).toHaveJSProperty('required', true);
    });
});
