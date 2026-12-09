// File rules of a round given out (task B5 of docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md, Review Focus 2):
// each section its own form, named by its heading, its own button inside it, its typed text a draft of its own
// (round-form-draft.js, controllers.RoundFormDraft.sectionKey). As the contest's admin on the fixture's binary round
// (open, given out): text typed in New and extra files stays when Name and track's Save is pressed (no browser question;
// File rules comes back with the text and says so); a reload asks; the section's own Reset form discards it.
//
// It writes nothing to the fixture: Name and track is saved as it is (its name unchanged), and the typed list is never
// given out.
import { test, expect } from '../lib/fixtures.js';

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
      await newFiles.getByRole('button', { name: 'Add extra files' }).click();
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

      // a reload: the browser asks; accepted, "Leave" drops the draft as the one form's does
      await page.reload();
      expect(asked()).toBe(1);
      await expect(list).toHaveValue('');
      await expect(page.locator('#round-rules-new-files-draft-restored')).toBeHidden();
    });
});
