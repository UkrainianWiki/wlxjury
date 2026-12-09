// A distributed round's source preview (R2b, docs/plans/2026-11-30-round-source-preview.md), reached by
// its routes (the review page's "Edit source and filters…" and the apply: source-apply.spec.js). As the contest's admin: the
// source edit form (the round form's File source and Filters, with the File list's CSV file and "Also add these files to
// the contest's files"), "Preview the change" queues a preview
// job and lands on its page, which shows its progress, then the counts before and after, the settings
// and the categories' tabs (links, aria-current on the one shown); the organizer sees the same page
// read only, without the job's buttons. In Chromium an axe-core scan of both pages.
//
// It writes one job per run to the shared fixture (a preview, which changes no round, file or vote);
// engines running at once on the same round share the preview queued first.
import AxeBuilder from '@axe-core/playwright';
import { test, expect } from '../lib/fixtures.js';

/** The serious or critical axe-core findings of the page (WCAG 2.1 A and AA). */
async function serious(page) {
  const results = await new AxeBuilder({ page }).withTags(['wcag2a', 'wcag2aa', 'wcag21a', 'wcag21aa']).analyze();
  return results.violations.filter((v) => ['serious', 'critical'].includes(v.impact)).map((v) => v.id);
}

test.describe('an admin', () => {
  test.use({ role: 'admin' });

  test('previews a distributed round\'s source from its routes: counts and tabs; the organizer reads it',
    async ({ page, fixture, contextAs, browserName }) => {
      test.setTimeout(180_000);
      const roundId = fixture.roundBinaryId;
      const previewPath = new RegExp(`^/admin/rounds/${roundId}/source/preview/(\\d+)$`);

      // the form: File rules' Which files (task B5 of docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md), the old
      // source edit page's address its redirect there; the File source and the Filters, the source chosen as the round
      // has it (or All contest files)
      await page.goto(`/admin/rounds/${roundId}/source/edit?from=review`);
      await expect(page).toHaveURL((url) => url.pathname === `/admin/rounds/${roundId}/rules` && url.hash === '#round-rules-files');
      // File rules, its own tab: the round its h1, the section its h2, named by it as the section's own form
      await expect(page.getByRole('heading', { level: 1 })).toHaveText(/^Round /);
      await expect(page.getByRole('heading', { level: 2, name: 'Which files' })).toBeVisible();
      await expect(page.locator('span#round-header-tab-rules')).toHaveAttribute('aria-current', 'page');
      await expect(page.getByRole('form', { name: 'Which files' })).toHaveAttribute('action', new RegExp(`/admin/rounds/${roundId}/source/preview`));
      if (browserName === 'chromium') expect(await serious(page)).toEqual([]);
      // as on the round form (2026-12-02): a multipart form, the File list's CSV file and "Also add these files to the
      // contest's files" in its panel (shown once File list is chosen)
      await expect(page.locator('#round-form')).toHaveAttribute('enctype', 'multipart/form-data');
      await expect(page.locator('#source-panel-list input[type="file"][name="sourceFile"]')).toHaveCount(1);
      await expect(page.locator('#source-panel-list input[type="checkbox"][name="listToContest"]')).toHaveCount(1);
      const all = page.getByRole('radio', { name: /^All contest files/ });
      if (!(await page.locator('input[name="sourceMode"]:checked').count())) await all.check();
      await page.getByRole('button', { name: 'Preview the change' }).click();
      await expect(page).toHaveURL((url) => previewPath.test(url.pathname));
      const url = new URL(page.url()).pathname;

      // the job in the background: the page reloads as it ends (job-status.js); reloaded here until done
      const counts = page.locator('#round-source-preview-counts');
      await expect(async () => {
        await page.goto(url);
        await expect(counts).toBeVisible({ timeout: 1_000 });
      }).toPass({ timeout: 120_000, intervals: [500, 1_000, 2_000] });
      await expect(page.locator('#round-source-preview-before')).toHaveText(/^\d+$/);
      await expect(page.locator('#round-source-preview-settings')).toBeVisible();

      // the tabs are links: the one shown is the current page's
      const unchanged = page.getByRole('link', { name: /^Unchanged/ });
      await unchanged.click();
      await expect(page).toHaveURL((u) => u.searchParams.get('show') === 'unchanged');
      await expect(page.getByRole('link', { name: /^Unchanged/ })).toHaveAttribute('aria-current', 'page');
      await expect(page.locator('#round-source-preview-unlisted')).toBeVisible();
      if (browserName === 'chromium') expect(await serious(page)).toEqual([]);

      // the organizer: the same page, read only
      const organizer = await (await contextAs('organizer')).newPage();
      const response = await organizer.goto(url);
      expect(response.status()).toBe(200);
      await expect(organizer.locator('#round-source-preview-counts')).toBeVisible();
      await expect(organizer.locator('form[action*="/admin/jobs/"]')).toHaveCount(0);
    });
});
