// The user guides' screenshots (docs/user/*.md, images in docs/user/images/). Opt-in: skipped
// unless DOCS_SCREENSHOTS=1, and only in Chromium, so CI and normal runs are unaffected.
//
//   cd browser-test && DOCS_SCREENSHOTS=1 npx playwright test docs-screenshots --project=chromium
//
// Fixed settings: the dark theme (the tool's default, set by the theme cookie so that a fixture
// account's stored choice can't change it), English, a 1280x800 viewport, the UiShotsServer
// fixture's data.
// Every image is a Playwright `page.screenshot` or `locator.screenshot`: the page only, with no
// browser or operating-system window around it. Never capture the screen or a headed window.
//
// PLATFORM: fonts and text rendering depend on the operating system. The images in
// docs/user/images/ must all come from one platform and be regenerated together; the platform
// that produced the current set is recorded in docs/user/images/README.md (update it with them).
//
// The fixture's images are the CC0 photos of browser-test/docs-photos.py (UI_IMAGES=docs, see
// docs/user/images/README.md), never fetched by the run itself, and its accounts are
// generated: no real name, address or secret appears. The users page shot first invites one
// address at example.org (a pending invitation); a second run reuses it.
//
// Run them on a freshly started server: voting.spec.js writes a comment on the fixture's
// commentFile (lib/server.js), which the organisers' views of all the jurors then count.
//
// Stories walked: none (the shots open pages, they test nothing; the page tour tests them).
import fs from 'node:fs';
import path from 'node:path';
import { test, expect } from '../lib/fixtures.js';
import { galleryPath, largePath } from '../lib/actions.js';
import { docsScreenshotsOn, readServer, ROOT } from '../lib/server.js';

const OUT_DIR = path.join(ROOT, 'docs', 'user', 'images');
const VIEWPORT = { width: 1280, height: 800 };

test.describe('the guides\' screenshots', () => {
  test.skip(!docsScreenshotsOn(), 'opt-in: set DOCS_SCREENSHOTS=1');
  test.skip(({ browserName }) => browserName !== 'chromium', 'Chromium only');
  // 2x: a 1280-wide page is a 2560-pixel PNG, shown in the guides at its CSS size (width="1280")
  test.use({ viewport: VIEWPORT, locale: 'en-US', colorScheme: 'dark', deviceScaleFactor: 2 });

  test.beforeAll(() => {
    // the photos, never the grey stub: a server started without docs mode fails the run
    expect(readServer().images, 'the fixture serves the docs photos: start it with DOCS_SCREENSHOTS=1 ' +
      '(node fixture-server.mjs stop, then start)').toBe('docs');
    fs.mkdirSync(OUT_DIR, { recursive: true });
  });

  // the app's theme cookie (controllers.Theme.CookieName), on every context before its first page
  let baseUrl;
  test.beforeEach(({ fixture }) => { baseUrl = fixture.baseUrl; });

  /** Opens `target` as `role` (null: signed out), waits for the page, and saves `name`.png. */
  // `contextAs` contexts use the project's viewport, not test.use's: set it on each page
  const sized = async (context) => {
    const page = await context.newPage();
    await page.setViewportSize(VIEWPORT);
    return page;
  };
  // The fixture's files are real Commons files, with their real authors' user names and file
  // names: the guides show neither. File names and an "Author" column become numbered examples.
  // One file keeps one number wherever the page names it (a file list's line and the file it found).
  const anonymize = (page) => page.evaluate(() => {
    const numbers = new Map();
    const example = (text) => {
      const key = text.trim().replace(/^File:/, '').replace(/_/g, ' ');
      if (!numbers.has(key)) numbers.set(key, numbers.size + 1);
      return `File:Example photo ${numbers.get(key)}.jpg`;
    };
    for (const a of document.querySelectorAll('a')) {
      if (/^File:/.test(a.textContent.trim())) a.textContent = example(a.textContent);
    }
    // a file name as plain text in a table cell (on the Disqualified tab, a history row's file no longer in the round;
    // a file list's lines)
    for (const td of document.querySelectorAll('td')) {
      if (td.children.length === 0 && /^File:/.test(td.textContent.trim())) td.textContent = example(td.textContent);
    }
    for (const table of document.querySelectorAll('table')) {
      const headers = [...table.querySelectorAll('thead th')].map((th) => th.textContent.trim());
      const column = headers.indexOf('Author');
      if (column < 0) continue;
      table.querySelectorAll('tbody tr').forEach((row, i) => {
        const cell = row.children[column];
        if (cell) cell.textContent = `Author ${i + 1}`;
      });
    }
  });
  // The yes/no large view shows the controls column and the top of the photo (the guide explains the
  // column); the rated, worst-mark and criteria shots show the controls column only (D5 of
  // docs/plans/2026-11-30-release-26-11-18-docs.md); the comment box has its own shot
  const LARGE_TOP = { height: 330, width: 820 };
  /** The large view's controls column only (no photo), down to `height` CSS pixels. */
  const sideOnly = async (page, file, height) => {
    const side = await page.locator('.large-side').first().boundingBox();
    expect(side, 'the large view\'s controls column is shown').not.toBeNull();
    await page.screenshot({ path: file, fullPage: true,
      clip: { x: 0, y: 0, width: Math.ceil(side.x + side.width) + 8, height } });
  };
  /** The selector of a bs field's row (its `<id>_field` wrapper). */
  const fieldRow = (id) => `#${id}_field`;
  /** Opens a collapsible section of the round form by its collapse's id, its animation done. */
  const openCollapse = async (page, id) => {
    const toggle = page.locator(`[aria-controls="${id}"]`).first();
    if ((await toggle.getAttribute('aria-expanded')) !== 'true') await toggle.click();
    await expect(page.locator(`#${id}.collapse.show`)).toHaveCount(1);
    await expect(page.locator('.collapsing')).toHaveCount(0);
  };
  /** Chooses `values` in the Tom Select on `selector` (a category field's suggestions, a multiple select), as if picked
    * from its list: the fixture has no Commons to suggest from, and filling the original input leaves the control empty. */
  const chooseInTomSelect = async (page, selector, values) => {
    const list = [values].flat().map(String);
    const done = await page.evaluate(({ sel, vals }) => {
      const ts = document.querySelector(sel)?.tomselect;
      if (!ts) return false;
      for (const value of vals) if (!ts.options[value]) ts.addOption({ value, text: value });
      ts.setValue(ts.settings.maxItems === 1 ? vals[0] : vals);
      return true;
    }, { sel: selector, vals: list });
    expect(done, `${selector} is a Tom Select`).toBe(true);
  };
  // `height`: only the top of the viewport (the rest of such a page is empty)
  const top = (page, file, height, width = VIEWPORT.width) =>
    page.screenshot({ path: file, fullPage: true, clip: { x: 0, y: 0, width, height } });

  /** The page height that ends below the `n`th row of the gallery's tiles (with a margin), so
    * that no crop cuts through a photo. */
  const belowRows = async (page, n) => {
    const height = await measureRows(page, n);
    expect(height, 'the page shows gallery tiles (.ug-tile or .gallerybox)').not.toBeNull();
    return height;
  };
  const measureRows = (page, n) => page.evaluate((rows) => {
    // the gallery's tiles (.ug-tile) or the results' (.gallerybox), in rows: tiles in a row are
    // centred on each other, so a tile starts a new row when it begins below the row's bottom
    const boxes = [...document.querySelectorAll('.ug-tile, .gallerybox')]
      .map((tile) => tile.getBoundingClientRect())
      .filter((r) => r.height > 0)
      .map((r) => ({ top: r.top + window.scrollY, bottom: r.bottom + window.scrollY }))
      .sort((a, b) => a.top - b.top);
    const rowList = [];
    for (const box of boxes) {
      const last = rowList[rowList.length - 1];
      if (last && box.top < last.bottom - 4) last.bottom = Math.max(last.bottom, box.bottom);
      else rowList.push({ top: box.top, bottom: box.bottom });
    }
    if (rowList.length === 0) return null;
    const row = rowList[Math.min(rows, rowList.length) - 1];
    const next = rowList[rows]; // the margin never reaches the next row's photos
    return Math.floor(next ? Math.min(row.bottom + 12, next.top - 2) : row.bottom + 12);
  }, n);

  /** The page height that ends below the `n`th body row of the page's first table, so that no
    * crop cuts through a row. */
  const belowTableRow = async (page, n) => {
    const height = await measureTableRow(page, n);
    expect(height, 'the page shows a table with body rows').not.toBeNull();
    return height;
  };
  const measureTableRow = (page, n) => page.evaluate((count) => {
    const rows = [...document.querySelectorAll('table tbody tr')].filter((r) => r.getBoundingClientRect().height > 0);
    if (rows.length === 0) return null;
    const row = rows[Math.min(count, rows.length) - 1].getBoundingClientRect();
    return Math.ceil(row.bottom + window.scrollY) + 2;
  }, n);

  async function shot(contextAs, role, target, name, { full = false, prepare, crop, cropText = [], cropTop, margin = 12, height, width, rows, tableRows } = {}) {
    const context = await contextAs(role);
    await context.addCookies([{ name: 'theme', value: 'dark', url: baseUrl }]);
    const page = await sized(context);
    await page.goto(target);
    await expect(page.locator('h1').first()).toBeAttached();
    if (prepare) await prepare(page);
    await page.waitForLoadState('networkidle');
    await anonymize(page);
    // no text caret or selection from a typed field on the shot; the page at its top, where the sticky navbar's
    // place in the page is its place on the screen (the crop below keeps out of it)
    await page.evaluate(() => {
      // (not an open Tom Select's input: blurring closes its list)
      if (document.activeElement?.matches('input, textarea') && !document.activeElement.closest('.ts-wrapper')) document.activeElement.blur();
      window.scrollTo({ top: 0, left: 0, behavior: 'instant' }); // not animated, whatever the page's scroll-behavior
    });
    const file = path.join(OUT_DIR, `${name}.png`);
    // `crop` (CSS selectors): the relevant part of the page only, the boxes of the selectors'
    // first elements together, else the viewport or the page. `cropText` (more selectors): only
    // the text of each one's first element, not its box (a heading that spans the page's width)
    if (crop) {
      // the selectors' boxes together, in the viewport
      const measure = async () => {
        const boxes = [];
        for (const selector of [crop].flat()) {
          const box = await page.locator(selector).first().boundingBox();
          expect(box, `${selector} is shown`).not.toBeNull();
          boxes.push(box);
        }
        for (const selector of [cropText].flat()) {
          const box = await page.locator(selector).first().evaluate((el) => {
            const range = document.createRange();
            range.selectNodeContents(el);
            const r = range.getBoundingClientRect();
            return r.width > 0 ? { x: r.x, y: r.y, width: r.width, height: r.height } : null;
          });
          expect(box, `${selector}'s text is shown`).not.toBeNull();
          boxes.push(box);
        }
        return {
          left: Math.min(...boxes.map((b) => b.x)), top: Math.min(...boxes.map((b) => b.y)),
          right: Math.max(...boxes.map((b) => b.x + b.width)), bottom: Math.max(...boxes.map((b) => b.y + b.height)),
        };
      };
      // with a margin, so that nothing at the edge is cut, but never up into the navbar: its
      // bottom border would show as a grey line along the top of the crop
      // (the large view has no navbar; the page is at its top here). A menu of the navbar is
      // cropped with its button there, from the top of the page.
      let inNavbar = false;
      for (const selector of [crop].flat()) {
        if (await page.locator(selector).first().evaluate((el) => !!el.closest('nav.navbar'))) inNavbar = true;
      }
      const navBox = !inNavbar && await page.locator('nav.navbar').count() ? await page.locator('nav.navbar').first().boundingBox() : null;
      // a round's tab's tools row (Matching files: round/tools) sticks under the bar: a crop of what is below the row (at
      // the page's top, where the boxes are measured first) is kept below it too, as below the bar
      const firstTop = (await measure()).top;
      const toolsHeight = !inNavbar ? await page.evaluate((top) => {
        const row = document.querySelector('#round-tools');
        return row && getComputedStyle(row).position === 'sticky' && top >= row.getBoundingClientRect().bottom ? row.offsetHeight : 0;
      }, firstTop) : 0;
      const navBottom = navBox ? Math.ceil(navBox.y + navBox.height + toolsHeight) + 1 : 0;
      // (`cropTop`: a smaller margin above where the photo's edge is close, as in the comment box)
      const above = cropTop ?? margin;
      // (`margin`: 0 where the margin would show what is around, as a modal's page or the next column)
      const clipOf = (m, minY) => {
        const x = Math.max(0, m.left - margin);
        const y = Math.max(minY, m.top - above);
        return { x, y, width: Math.min(VIEWPORT.width - x, m.right - x + margin), height: m.bottom - y + margin };
      };
      let m = await measure();
      if (m.bottom - m.top + above + margin <= VIEWPORT.height - navBottom) {
        // a crop that fits the window is taken from the window, scrolled to it: a full-page capture lays the page
        // out again in a window as tall as the page, which moves some pages' parts away from the boxes measured
        await page.evaluate((dy) => window.scrollBy({ top: dy, left: 0, behavior: 'instant' }), m.top - above - navBottom);
        m = await measure();
        const clip = clipOf(m, navBottom);
        await page.screenshot({ path: file, clip: { ...clip, height: Math.min(clip.height, VIEWPORT.height - clip.y) } });
      } else {
        // a taller one from the whole page, at its top (the boxes are in the viewport, the clip in the page)
        const scrollY = await page.evaluate(() => window.scrollY);
        const clip = clipOf({ ...m, top: m.top + scrollY, bottom: m.bottom + scrollY }, navBottom + scrollY);
        await page.screenshot({ path: file, fullPage: true, clip });
      }
    } else if (rows) await top(page, file, await belowRows(page, rows), width);
    else if (tableRows) await top(page, file, await belowTableRow(page, tableRows), width);
    else if (height) await top(page, file, height, width);
    else {
      // a whole page ends with a margin, so that its last button isn't cut at the edge
      if (full) await page.addStyleTag({ content: 'body { padding-bottom: 24px; }' });
      await page.screenshot({ path: file, fullPage: full });
    }
    await context.close();
  }

  /** The docs mode's own states (UiShotsServer.docsStates: F2, F3, F6, F7); a server without them fails the run. */
  const docsStates = (fixture) => {
    const docs = readServer().docs;
    expect(docs, 'the docs-mode server has the guides\' states (F2, F3, F6, F7): restart it').toBeTruthy();
    expect(fixture.docsCriteria, 'the docs-mode server has a round with criteria: restart it').not.toBeNull();
    return docs;
  };

  test('sign-in and juror pages', async ({ contextAs, fixture }) => {
    const { juror } = fixture.accounts;
    // the form's column only (signing-in.md): its heading and fields, not the wordmark above it, which spans the page
    await shot(contextAs, null, '/auth', 'juror-sign-in', { crop: 'fieldset.col-md-6' });
    // two tiles, the first hovered so its select and reject buttons show (juror-gallery.md)
    const twoTiles = async (page) => {
      await page.locator('.ug-tile').first().hover();
    };
    await shot(contextAs, 'juror', galleryPath(fixture.roundBinaryId, juror.id), 'juror-gallery-yes-no',
      { crop: ['.ug-tile >> nth=0', '.ug-tile >> nth=1'], prepare: twoTiles, margin: 4 }); // not into the next row or tile
    // the rated gallery's tiles are a list (.gallerybox), not the yes/no gallery's
    await shot(contextAs, 'juror', galleryPath(fixture.roundRatingId, juror.id), 'juror-gallery-rated',
      { crop: ['.gallerybox >> nth=0', '.gallerybox >> nth=1'], margin: 4 });
    await shot(contextAs, 'juror', galleryPath(fixture.roundBinaryId, juror.id), 'juror-gallery-top-bar', { height: 56 });
    // the votes and order menus open (juror-gallery.md #j-votes-menu, #j-sorting)
    await shot(contextAs, 'juror', galleryPath(fixture.roundBinaryId, juror.id), 'juror-votes-menu', {
      crop: ['#votes-menu', '#votes-menu .dropdown-menu'],
      margin: 6, // the menu and its button in the bar, little of the photos beside it
      prepare: async (page) => {
        await page.locator('#votes-menu .dropdown-toggle').first().click();
        await expect(page.locator('#votes-menu .dropdown-menu')).toBeVisible();
      },
    });
    // the rated round's gallery: a yes/no round's has one order only, no menu
    await shot(contextAs, 'juror', galleryPath(fixture.roundRatingId, juror.id), 'juror-order-menu', {
      crop: ['#gallery-order-menu', '#gallery-order-menu .dropdown-menu'],
      margin: 6, // the menu and its button in the bar, little of the photos beside it
      prepare: async (page) => {
        await page.locator('#gallery-order-menu > .dropdown-toggle').first().click();
        await expect(page.locator('#gallery-order-menu .dropdown-menu')).toBeVisible();
      },
    });
    // the round menu open: the juror's rounds with their type icons (juror-rounds.md)
    await shot(contextAs, 'juror', galleryPath(fixture.roundBinaryId, juror.id), 'juror-round-menu', {
      crop: ['#round-menu', '#round-menu .dropdown-menu'],
      margin: 6, // the menu and its button in the bar, little of the photos beside it
      prepare: async (page) => {
        await page.locator('#round-menu .dropdown-toggle').first().click();
        await expect(page.locator('#round-menu .dropdown-menu')).toBeVisible();
      },
    });
    const docs = docsStates(fixture);
    // F1: the docs criteria round's directions and deadline, in the window the top bar's Directions
    // button opens (juror-gallery.md #j-round-directions)
    await shot(contextAs, 'juror', galleryPath(fixture.docsCriteria.roundId, juror.id), 'juror-gallery-directions', {
      crop: '#round-directions-dialog',
      margin: 0, // the dialog only, not the dimmed page around it
      prepare: async (page) => {
        await page.getByRole('button', { name: /^Directions/ }).click();
        await expect(page.locator('#round-directions-dialog')).toBeVisible();
      },
    });
    // F6: a round paused for its jurors (juror-rounds.md)
    await shot(contextAs, 'juror', galleryPath(docs.pausedRoundId, juror.id), 'juror-round-paused', { crop: '#round-paused' });
    // F9: the notice at the top of the juror's gallery of a round whose rating changed after it was given out, until
    // their first vote in it (juror-rounds.md #j-rating-changed): yes/no made a 1-5 rating
    await shot(contextAs, 'juror', galleryPath(docs.ratingRoundId, juror.id), 'juror-gallery-rating-changed', {
      crop: '#rating-changed-notice',
      prepare: async (page) => {
        await expect(page.locator('#rating-changed-notice'), 'the juror has not voted in F9\'s round')
          .toContainText('it is now 1-5 rating, it was Yes/No');
      },
    });
    // F7: the juror's Comments menu open, with its counts (comments.md)
    await shot(contextAs, 'juror', galleryPath(fixture.roundBinaryId, juror.id), 'juror-comments-menu', {
      crop: ['#comments-menu', '#comments-menu .dropdown-menu'],
      margin: 6, // the menu and its button in the bar, little of the photos beside it
      prepare: async (page) => {
        await page.locator('#comments-menu .dropdown-toggle').first().click();
        await expect(page.locator('#comments-menu .dropdown-menu')).toBeVisible();
      },
    });
    // settings.md: the Appearance menu open, its Brightness and Colours groups (the fixture contest is WLM: As the
    // contest names Autumn)
    await shot(contextAs, 'juror', galleryPath(fixture.roundBinaryId, juror.id), 'juror-appearance-menu', {
      crop: ['#theme-menu', '#theme-menu + .dropdown-menu'],
      margin: 6, // the menu and its button in the bar
      prepare: async (page) => {
        await page.locator('#theme-menu').click();
        await expect(page.locator('#theme-menu + .dropdown-menu')).toBeVisible();
      },
    });
    await shot(contextAs, 'juror', largePath(fixture.roundBinaryId, juror.id, juror.pageId), 'juror-large-view-yes-no', LARGE_TOP);
    // the comment box, under the photo
    await shot(contextAs, 'juror', largePath(fixture.roundBinaryId, juror.id, juror.pageId), 'juror-large-view-comments', { crop: '.large-comments', cropTop: 2 });
    // the rated round's controls column only (D5): a plain star rate in a round without the worst mark, as the
    // guide describes. The worst-mark test undoes its vote, so this holds on a rerun too; a safety net if that
    // undo failed: start the docs-mode server afresh
    await shot(contextAs, 'juror', largePath(fixture.roundRatingId, juror.id, juror.ratedPageId), 'juror-large-view-rated', {
      // the buttons, the rate above the stars, the stars and the vote's time (not a part of the lines around the stars)
      crop: ['.large-side .large-nav', '.large-side .wlx-large-vote-time'],
      prepare: async (page) => {
        await expect(page.locator('.bi-x-lg'), 'no worst-mark icon on the rated shot: restart the docs-mode server').toHaveCount(0);
      },
    });
    // a round with criteria (docs mode's own round, UiShotsServer): the criteria's stars and numbers, the
    // controls column only (D5)
    await shot(contextAs, 'juror', largePath(fixture.docsCriteria.roundId, juror.id, fixture.docsCriteria.pageId), 'juror-large-view-criteria', {
      // from the first criterion's name to the third's stars, not into the vote's time under them
      crop: ['.large-side .wlx-criterion-name >> nth=0', '.large-side .large-stars >> nth=2'],
      margin: 6,
      prepare: async (page) => {
        await expect(page.locator('.large-stars'), 'a star row for each of the three criteria').toHaveCount(3);
      },
    });
    // the side column's File details with the monument line, and F1's Directions button at the end of the row of
    // buttons, with its dot: a new context has opened no directions yet (juror-large-view.md)
    await shot(contextAs, 'juror', largePath(fixture.roundBinaryId, juror.id, juror.pageId), 'juror-large-view-monument',
      { crop: ['[aria-controls="large-info"]', '#large-info'] });
    await shot(contextAs, 'juror', largePath(fixture.docsCriteria.roundId, juror.id, fixture.docsCriteria.pageId),
      'juror-large-view-directions', {
        crop: '.large-side .large-nav',
        prepare: async (page) => {
          await expect(page.locator('#round-directions-button [data-directions-unread]'), 'the Directions button with its dot').toBeVisible();
        },
      });
    // signing-in.md: Sessions under "Signing out"; settings.md: the language and Appearance
    await shot(contextAs, 'juror', `/users/edit/${juror.id}`, 'juror-profile', { crop: '#sessions' });
    await shot(contextAs, 'juror', `/users/edit/${juror.id}`, 'juror-profile-theme',
      { crop: [fieldRow('lang'), '#appearance'] });
  });

  test('organizer pages', async ({ contextAs, fixture }) => {
    // an organizer sees each juror's voting as text (Active or Paused), not the admins' pause buttons
    await shot(contextAs, 'organizer', `/roundstat/${fixture.roundBinaryId}`, 'organizer-round-statistics', {
      // the bar, the round tabs and three rows (statistics.md)
      tableRows: 3,
      prepare: async (page) => {
        await expect(page.getByRole('columnheader', { name: 'Voting', exact: true })).toBeVisible();
        await expect(page.locator('td.juror-voting').first()).toBeVisible();
        // the jurors per file as text: the change is on Jurors and voting (statistics.md)
        await expect(page.locator('#round-quorum-line')).toBeVisible();
        await expect(page.locator('#round-quorum-line a')).toHaveCount(0);
      },
    });
    await shot(contextAs, 'organizer', `/byrate/round/${fixture.roundRatingId}/user/0/page/1`, 'organizer-results-by-rate', { rows: 1 });
    // the heading, the table's columns to the sixth juror's and three rows (results.md); the other jurors' columns
    // would be cut at the window's edge
    await shot(contextAs, 'organizer', `/filelist/round/${fixture.roundRatingId}/user/0/page/1`, 'organizer-results-file-list', {
      crop: ['table thead th >> nth=10', 'table tbody tr >> nth=2 >> td >> nth=10'],
      cropText: 'h2.h5 >> nth=0', // the heading's text: the heading spans the page
      margin: 4, // not into the seventh juror's column or the fourth row
      prepare: async (page) => {
        await expect(page.locator('table thead th').nth(10)).toHaveText(/Juror\s*6/);
      },
    });
    // Disqualified files, Matching files' Disqualified tab (design D, step 4, part 2): its three parts, from the first
    // part's heading (not the round's header, the page's head and its tabs): the person whose file is a conflict (the
    // table of people, part 2 of docs/plans/2026-12-06-disqualify-open-round.md) and the file under it, no disqualified
    // file, no history (conflicts.md)
    await shot(contextAs, 'organizer', `/admin/rounds/${fixture.roundBinaryId}/files?tab=dq`, 'organizer-conflicts',
      { crop: ['#coi', '#coi-people', '#coi-matches', '#coi-disqualified-none, #coi-disqualified', '#coi-history-none, #coi-history'] });
    // the contest's files as an organizer sees them: no Import and cache button (admins only)
    await shot(contextAs, 'organizer', `/contest/${fixture.contestId}/files`, 'organizer-contest-files', {
      rows: 1,
      prepare: async (page) => {
        await expect(page.locator('#import-files'), 'an organizer has no import button').toHaveCount(0);
      },
    });
    // the organizer's way to that page: the link under the statistics table (the last rows and it)
    const context = await contextAs('organizer');
    await context.addCookies([{ name: 'theme', value: 'dark', url: baseUrl }]);
    const stat = await sized(context);
    await stat.goto(`/roundstat/${fixture.roundBinaryId}`);
    await expect(stat.locator('#round-conflicts-link a')).toBeVisible();
    await stat.waitForLoadState('networkidle');
    // the docs fixture's conflict (UiShotsServer): the counts keep it a link, as the guide says
    await expect(stat.locator('#round-conflicts-link a[href] .wlx-count'), 'the link to the Disqualified tab, with its count').toBeVisible();
    const lastRow = await stat.locator('table tbody tr').last().boundingBox();
    const link = await stat.locator('#round-conflicts-link').boundingBox();
    expect(lastRow && link, 'the statistics table\'s last row and the link to the Disqualified tab are shown').toBeTruthy();
    await stat.screenshot({ path: path.join(OUT_DIR, 'organizer-round-statistics-link.png'), fullPage: true,
      clip: { x: 0, y: lastRow.y - 2, width: VIEWPORT.width, height: link.y + link.height - lastRow.y + 22 } });
    await context.close();

    docsStates(fixture); // F1, F7 and F8 below
    // under the table: from the Total row to the last link (statistics.md, "Under the table")
    await shot(contextAs, 'organizer', `/roundstat/${fixture.roundBinaryId}`, 'organizer-stat-under-table', {
      crop: ['table.wlx-stat-table tfoot', '#round-conflicts-link', '#round-authors-link'],
      cropTop: 1, // the Total row's border, not the last juror's row above it
    });
    // F1: the directions, coordinator note and deadline at the top of the statistics
    // (a small margin above: the round's header is just above the block)
    await shot(contextAs, 'organizer', `/roundstat/${fixture.docsCriteria.roundId}`, 'organizer-round-details',
      { crop: '#round-details', cropTop: 4 });
    // F8: the round tabs grouped by track (statistics.md #o-start; tracks.md)
    expect(fixture.tracksContest, 'the docs-mode server has the tracks contest (F8): restart it').toBeTruthy();
    await shot(contextAs, 'root', `/roundstat/${fixture.tracksContest.roundIds[3]}`, 'organizer-round-tabs',
      { crop: '#round-stat-rounds', margin: 4 }); // not into the buttons under the tabs
    // the authors list's round tabs and first rows (monuments-authors.md)
    await shot(contextAs, 'organizer', `/contest/${fixture.contestId}/authors?round=${fixture.roundBinaryId}`,
      'organizer-authors-list', { crop: ['#authors-rounds', '#authors-table tbody tr >> nth=2'], margin: 4 }); // not into the fourth row
    // F7: the comments report's first file with its two comments (comments.md)
    await shot(contextAs, 'organizer', `/comments/round/${fixture.roundBinaryId}/user/0/page/1`, 'organizer-comments-report', {
      // the first file shown, with its comments (not the next file's title)
      crop: ['h1', '#comments-report-scope', 'article.wlx-comments-row >> nth=0'],
    });
  });

  test('admin pages', async ({ contextAs, fixture }) => {
    const contest = fixture.contestId;
    // the bar, the heading and the first four rounds, whole rows (the fourth is F2's, at step 3)
    await shot(contextAs, 'admin', `/admin/rounds?contestId=${contest}`, 'admin-rounds-list', { tableRows: 4 });
    // the rounds list's Number, Name and Active columns of its first round with the menu of its tabs open (rounds.md
    // #a-rounds-list; design D, step 6: the name a link, the menu beside it, the Actions column gone)
    const roundsTable = 'table.wlx-rounds-table';
    await shot(contextAs, 'admin', `/admin/rounds?contestId=${contest}`, 'admin-rounds-actions', {
      crop: [`${roundsTable} thead th >> nth=0`, `${roundsTable} thead th >> nth=2`,
        `${roundsTable} tbody tr >> nth=0 >> td >> nth=2`, `${roundsTable} tbody tr >> nth=0 >> .round-tabs-menu > .dropdown-menu`],
      margin: 4, // the open menu's shadow
      prepare: async (page) => {
        await expect(page.locator(`${roundsTable} thead th`).nth(2)).toHaveText(/^Active/);
        // the first two rows are the fixture's yes/no and rated rounds (oldest first, the default order), both given
        // out: the name to Statistics, the menu's four tabs links
        const firstTwo = await page.locator('tbody tr.round-row').evaluateAll((trs) => trs.slice(0, 2).map((tr) => Number(tr.dataset.round)));
        expect([...firstTwo].sort(), 'the first two rows are the rounds given out').toEqual([fixture.roundBinaryId, fixture.roundRatingId].sort());
        for (const id of firstTwo) {
          const menu = page.locator(`.round-tabs-menu[data-round="${id}"]`);
          await expect(menu.locator('a.dropdown-item')).toHaveCount(4);
          await expect(menu.locator('li[data-tab="rules"] > a')).toHaveAttribute('href', new RegExp(`^/admin/rounds/${id}/rules(\\?|$)`));
          await expect(page.locator(`tr[data-round="${id}"] a.round-name-link`)).toHaveAttribute('href', new RegExp(`^/roundstat/${id}(\\?|$)`));
        }
        const first = page.locator(`.round-tabs-menu[data-round="${firstTwo[0]}"]`);
        await first.locator('> button').click();
        await expect(first.locator('.dropdown-menu')).toBeVisible();
      },
    });
    // the contest's files page as three crops, each under its section (contest-files.md)
    await shot(contextAs, 'admin', `/contest/${contest}/images`, 'admin-import-files', {
      crop: [fieldRow('source'), '#import-btn'],
      // the contest's own category (another year's would add the identity warning), chosen in the field's Tom Select
      // as if picked from its suggestions (the fixture has no Commons to suggest from)
      prepare: async (page) => {
        await chooseInTomSelect(page, '#source', 'Category:Images from Wiki Loves Monuments 2025 in Ukraine');
      },
    });
    await shot(contextAs, 'admin', `/contest/${contest}/images`, 'admin-upload-period',
      { crop: ['h2#upload-period', '#upload-period-save'] }); // from the section's heading
    await shot(contextAs, 'admin', `/contest/${contest}/images`, 'admin-image-cache', { crop: '#image-cache-section' });
    // as an admin sees it (the guide's text is an admin's), with the role's help
    const editUserPath = `/users/edit/${fixture.accounts.juror.id}?contestId=${contest}`;
    await shot(contextAs, 'admin', editUserPath, 'admin-user-edit', {
      crop: '#edit-user',
      prepare: async (page) => {
        await expect(page.getByLabel('Root (every contest)'), 'an admin has no Root checkbox').toHaveCount(0);
        await expect(page.getByText('Board, Audit committee and Staff give no access')).toBeVisible();
      },
    });
    // root's own field on the same page: the Root checkbox, with the role and its help under it
    await shot(contextAs, 'root', editUserPath, 'admin-user-edit-root', {
      crop: ['#root_field', '#roles_field'],
      prepare: async (page) => {
        await expect(page.getByLabel('Root (every contest)'), 'root sees the Root checkbox').toBeVisible();
        await expect(page.getByText('Board, Audit committee and Staff give no access')).toBeVisible();
      },
    });

    // a pending invitation: invite one address (once; a second run finds it)
    const context = await contextAs('admin');
    await context.addCookies([{ name: 'theme', value: 'dark', url: baseUrl }]);
    const page = await sized(context);
    await page.goto(`/admin/users?contestId=${contest}`);
    if (await page.getByRole('cell', { name: 'invitee@example.org' }).count() === 0) {
      // a form can't wrap a table row, so the browser leaves the inputs outside it: by id
      await page.locator('#fullname').fill('Sample Invitee');
      await page.locator('#email').fill('invitee@example.org');
      await page.locator('#roles').selectOption({ label: 'Juror' });
      // mailing is a choice, unticked by default: tick it, so that the invitations list has the
      // invitation (the fixture's mailer only logs it)
      await page.locator('#add-user-send-invitation').check();
      await page.locator('#add-user-button').click();
      await page.waitForLoadState('networkidle');
    }
    // the invitee's live invitation (one with its share-link button): an earlier run may have
    // added the address without one, or left one expired or revoked; then send it again from
    // the member's row
    const liveInvitation = page.locator('table.pending-invitations tr', { hasText: 'invitee@example.org' })
      .filter({ has: page.locator('button.share-link') });
    if (await liveInvitation.count() === 0) {
      await page.getByRole('row', { name: /invitee@example\.org/ }).first()
        .getByRole('button', { name: 'Send the invitation again' }).click();
      await page.waitForLoadState('networkidle');
    }
    // the page afresh, whichever way it came: no message of the add or the resend above it
    await page.goto(`/admin/users?contestId=${contest}`);
    await page.waitForLoadState('networkidle');
    await expect(liveInvitation).toHaveCount(1);
    // the top of the table (the fixture has 30 members)
    await top(page, path.join(OUT_DIR, 'admin-users.png'), await belowTableRow(page, 4));
    // the add row at the bottom of the table (with the last member's row above it), the
    // roles' help under the table and the "Send an invitation email" choice with its help
    const users = page.locator('table', { has: page.locator('#add-user-button') });
    const addRow = users.locator('tr', { has: page.locator('#add-user-button') });
    const lastMember = await users.locator('tbody tr', { hasNot: page.locator('#add-user-button') }).last().boundingBox();
    const roleHelp = await page.locator('#add-user-role-help').boundingBox();
    const sendHelp = await page.locator('#add-user-send-invitation_help').boundingBox();
    expect(lastMember && await addRow.boundingBox() && roleHelp && sendHelp,
      "the add row, the roles' help and the mail choice's help are shown").toBeTruthy();
    const addScrollY = await page.evaluate(() => window.scrollY);
    await page.screenshot({ path: path.join(OUT_DIR, 'admin-add-person.png'), fullPage: true,
      clip: { x: 0, y: lastMember.y + addScrollY - 2, width: VIEWPORT.width,
        height: sendHelp.y + sendHelp.height - lastMember.y + 14 } });
    // the heading over the invitations' table, named Invitations and password links (its name ends
    // with the help link's hidden text, #243)
    const heading = await page.getByRole('heading', { name: /^Invitations/ })
      .and(page.locator('h2:has(+ .table-responsive table.pending-invitations)')).boundingBox();
    const table = await page.locator('table.pending-invitations').boundingBox();
    expect(heading && table, 'the Invitations heading and its table are shown').toBeTruthy();
    await page.screenshot({ path: path.join(OUT_DIR, 'admin-invitations.png'), fullPage: true,
      clip: { x: 0, y: heading.y - 10, width: VIEWPORT.width, height: table.y + table.height - heading.y + 20 } });

    // the link to share for that invitation, shown once. Creating it revokes the invitation's
    // earlier unused links (a later use of the mailed one is not part of any test).
    await page.locator('table.pending-invitations tr', { hasText: 'invitee@example.org' })
      .locator('button.share-link').click();
    await expect(page.getByRole('heading', { level: 1 })).toContainText('A link to set the password');
    await page.waitForLoadState('networkidle');
    // the page that link opens (shot below, signed out: nothing is accepted by looking at it)
    const invitationPath = new URL(await page.locator('input[value*="/invitation/"]').inputValue()).pathname;
    // the link's host is the fixture's configured one: show a neutral host instead
    await page.locator('input[value*="/invitation/"]').evaluateAll((inputs) => inputs.forEach((input) => {
      input.value = input.value.replace(/^https?:\/\/[^/]+/, 'https://jury.example.org');
    }));
    // the centred section only, from its heading down to the end of the warning (the button
    // after it isn't shown, so nothing is cut)
    const section = await page.locator('#share-link').boundingBox();
    const warning = await page.locator('#share-link .alert').last().boundingBox();
    expect(section && warning, 'the section and its warning are shown').toBeTruthy();
    // as the other crops: full-page coordinates, never up into the navbar, inside the viewport
    const scrollY = await page.evaluate(() => window.scrollY);
    const navBox = await page.locator('nav.navbar').count() ? await page.locator('nav.navbar').first().boundingBox() : null;
    const navBottom = navBox ? Math.ceil(navBox.y + navBox.height + scrollY) + 1 : 0;
    const shareX = Math.max(0, section.x - 12);
    const shareY = Math.max(navBottom, section.y + scrollY - 12);
    await page.screenshot({ path: path.join(OUT_DIR, 'admin-share-link.png'), fullPage: true,
      clip: { x: shareX, y: shareY, width: Math.min(VIEWPORT.width - shareX, section.width + 24),
        height: Math.ceil(warning.y + warning.height + scrollY) + 16 - shareY } });
    await context.close();
    await shot(contextAs, null, invitationPath, 'juror-set-password', { crop: 'fieldset.col-md-6' });
  });

  // a juror opening an organizer's page: the 403 page, with its reference
  test('the access-denied page', async ({ contextAs, fixture, diagnostics }) => {
    diagnostics.expectStatus(403);
    const context = await contextAs('juror');
    await context.addCookies([{ name: 'theme', value: 'dark', url: baseUrl }]);
    const page = await sized(context);
    const response = await page.goto(`/roundstat/${fixture.roundBinaryId}`);
    expect(response.status()).toBe(403);
    await expect(page.getByRole('heading', { level: 1, name: 'Access denied' })).toBeVisible();
    await page.waitForLoadState('networkidle');
    await top(page, path.join(OUT_DIR, 'juror-access-denied.png'), 470);
    await context.close();
  });

  // The rated round's Rating section on Jurors and voting (a round given out: its file score is there, not on the round
  // form) with another score rule picked, which shows the warning (not saved).
  test('the score rule warning', async ({ contextAs, fixture }) => {
    const context = await contextAs('admin');
    await context.addCookies([{ name: 'theme', value: 'dark', url: baseUrl }]);
    const page = await sized(context);
    await page.goto(`/admin/rounds/${fixture.roundRatingId}/jurors`);
    const select = page.locator('#round-jurors-rating #averageRule');
    const current = await select.inputValue();
    const other = await select.locator('option').evaluateAll((options, c) => options.map((o) => o.value).find((v) => v !== c), current);
    await select.selectOption(other);
    // the fixture's rated round has rated votes, so the page has the warning: without it the
    // shot would show no warning, a failure, not a skip
    await expect(page.locator('#averageRule_warning_row'), 'the rated round has rated votes').toHaveCount(1);
    await expect(page.locator('#averageRule_warning')).toBeVisible();
    await page.waitForLoadState('networkidle');
    // from the file score's row to its warning (scoring.md)
    const fieldRow = (selector) => page.locator(selector).locator('xpath=ancestor::div[contains(concat(" ", normalize-space(@class), " "), " row ")][1]');
    const from = await fieldRow('#round-jurors-rating #averageRule').boundingBox();
    const to = await page.locator('#averageRule_warning_row').boundingBox();
    expect(from && to, 'the file score and its warning are shown').toBeTruthy();
    // the boxes are in the viewport, the full-page clip in the page: selecting scrolled to the select
    const scrollY = await page.evaluate(() => window.scrollY);
    const y = Math.max(0, from.y + scrollY - 12);
    await page.screenshot({ path: path.join(OUT_DIR, 'admin-score-rule-warning.png'), fullPage: true,
      // the centred form's width (the rows span it), with a margin
      clip: { x: Math.max(0, from.x - 12), y, width: Math.min(VIEWPORT.width - Math.max(0, from.x - 12), from.width + 24),
        height: to.y + scrollY + to.height + 12 - y } });
    await context.close(); // not saved
  });

  // The rated round with the worst mark on, for the large view's worst-mark controls: the option
  // is turned on in the round's Rating section on Jurors and voting (a round given out: the round
  // form has no rating) and off again at the end, so other specs see the round as the fixture made it.
  test('the worst mark in the large view', async ({ contextAs, fixture }) => {
    const jurorsPage = `/admin/rounds/${fixture.roundRatingId}/jurors`;
    const admin = await contextAs('admin');
    const page = await sized(admin);
    await page.goto(jurorsPage);
    // the section's own form: the page has another Save (the texts')
    const ratingForm = page.locator('#round-jurors-rating').getByRole('form', { name: 'Rating' });
    const box = ratingForm.getByLabel('Worst mark', { exact: true });
    // the fixture's rated round takes the option (not a criteria round): without it, a failure
    await expect(box, 'the rated round offers the worst mark').toBeVisible();
    const was = await box.isChecked();
    const setOption = async (on) => {
      await page.goto(jurorsPage);
      await ratingForm.getByLabel('Worst mark', { exact: true }).setChecked(on);
      await ratingForm.getByRole('button', { name: 'Save' }).click();
      await expect(page).toHaveURL((url) => url.pathname === jurorsPage && url.hash === '#round-jurors-rating');
      await expect(page.locator('#round-jurors-rating #flash-success')).toContainText('is saved.');
    };
    const { juror } = fixture.accounts;
    const filePath = largePath(fixture.roundRatingId, juror.id, juror.ratedPageId);
    const context = await contextAs('juror');
    await context.addCookies([{ name: 'theme', value: 'dark', url: baseUrl }]);
    const view = await sized(context);
    let rateBefore = 0; // the file's own rate in stars, to give back
    let voted = false;
    try {
      if (!was) await setOption(true);
      await view.goto(filePath);
      await expect(view.getByRole('button', { name: /Worst mark/ }).first()).toBeVisible();
      // the shot shows a file that has the worst mark, as the guide says: give it one, then
      // open the file again, as the large view moves on after a vote. The vote is undone in
      // the finally below, so that a rerun on the same server still shows plain stars.
      rateBefore = Number(await view.locator('.large-stars').first().getAttribute('data-score')) || 0;
      voted = true;
      await view.getByRole('button', { name: /Worst mark/ }).first().click();
      await view.waitForLoadState('networkidle');
      await view.goto(filePath);
      await expect(view.getByRole('button', { name: /Clear the vote/ }).first()).toBeVisible();
      await view.waitForLoadState('networkidle');
      await sideOnly(view, path.join(OUT_DIR, 'juror-large-view-worst-mark.png'), LARGE_TOP.height);
    } finally {
      try {
        if (voted) {
          // clear the vote, and give the file its earlier whole-star rate back (a click on that
          // star); a half-star rate (3.5) is not restored, as a click gives whole stars
          await view.goto(filePath);
          const clear = view.getByRole('button', { name: /Clear the vote/ }).first();
          if (await clear.count()) {
            await clear.click();
            await view.waitForLoadState('networkidle');
          }
          if (rateBefore > 0 && Number.isInteger(rateBefore)) {
            await view.goto(filePath);
            await view.locator('.large-stars .wlx-star').nth(rateBefore - 1).click();
            await view.waitForLoadState('networkidle');
          }
        }
      } finally {
        await context.close();
        if (!was) await setOption(false);
      }
    }
    await admin.close();
  });

  // The round's setup pages (round-create.md, round-files.md, round-review.md, round-jurors.md, rounds.md,
  // tracks.md): nothing saved
  test('the round pages of 26.11.18', async ({ contextAs, fixture }) => {
    const contest = fixture.contestId;
    const docs = docsStates(fixture);
    const newForm = `/admin/rounds/new?contestId=${contest}`;
    const editForm = (id) => `/admin/rounds/${id}/rules`;
    // round-create.md: the new-round form's header (design D, step 3): Add round and the menu's three steps, File rules
    // current, none a link (step 1, its files' settings only)
    await shot(contextAs, 'admin', newForm, 'admin-round-steps', {
      crop: '#round-header',
      prepare: async (page) => {
        await expect(page.locator('#round-header-menu li[data-step]')).toHaveCount(3);
      },
    });
    // an existing distributed round (round-create.md #a-edit-round): its File rules' Which files section, its own form
    // posting to the preview (design D, step 5, task B5: the source edit page's form)
    await shot(contextAs, 'admin', editForm(fixture.roundBinaryId), 'admin-round-edit-locked', {
      crop: '#round-rules-files',
      prepare: async (page) => {
        await expect(page.locator('#round-rules-files').getByRole('button', { name: 'Preview the change' })).toBeVisible();
      },
    });
    // round-files.md: the File source with File list chosen and three lines typed
    await shot(contextAs, 'admin', newForm, 'admin-round-source', {
      crop: '#sourceMode_field',
      prepare: async (page) => {
        await page.locator('#source-mode-list').check();
        await page.locator('#sourceFileList').fill('File:Example photo 1.jpg\nFile:Example photo 2.jpg\nFile:Example photo 3.jpg');
      },
    });
    await shot(contextAs, 'admin', newForm, 'admin-round-file-list-csv', {
      crop: '#sourceFile_field',
      prepare: async (page) => {
        await page.locator('#source-mode-list').check();
        await page.locator('#sourceFile').setInputFiles({ name: 'regional-shortlist.csv', mimeType: 'text/csv',
          buffer: Buffer.from('filename\nExample photo 1.jpg\n') });
      },
    });
    // the Previous round(s) source with the rated round chosen and the cut's list open below its field (a Tom Select,
    // as cut-picker.spec.js drives it)
    await shot(contextAs, 'admin', newForm, 'admin-round-previous', {
      crop: ['#source-panel-previous', '#topImages-ts-dropdown'],
      prepare: async (page) => {
        await page.locator('#source-mode-previous').check();
        // (its Tom Select keeps the native select in step, and shows the round chosen)
        await chooseInTomSelect(page, 'select#previousRound', fixture.roundRatingId);
        await expect(page.locator('#top-n-status')).toHaveText(/^Cuts available: [\d,]+$/);
        await expect(page.locator('#topImages-ts-control')).toHaveAccessibleName('Number of top files from the previous rounds');
        // the field, not its one-character input, which the chosen item can push out of view
        await page.locator('#topImages_field .ts-control').click();
        await expect(page.locator('#topImages-ts-dropdown [role="option"]').nth(1)).toBeVisible();
      },
    });
    // the Commons category source (round-files.md #a-commons-category): its category typed in its panel
    await shot(contextAs, 'admin', newForm, 'admin-round-commons-category', {
      crop: '#sourceMode_field',
      prepare: async (page) => {
        await page.locator('#source-mode-commons_category').check();
        await expect(page.locator('#source-panel-commons_category #category-first'), 'the category box moved into the source\'s panel').toBeVisible();
        await chooseInTomSelect(page, '#source', 'Category:Castles in Ukraine');
      },
    });
    // the Filters section with a category typed and More category options open
    await shot(contextAs, 'admin', newForm, 'admin-round-filters', {
      // with the section's header (a part of it shows above the section otherwise)
      crop: ['.card:has(#collapseImageFiltering) > .card-header', '#collapseImageFiltering'],
      prepare: async (page) => {
        await openCollapse(page, 'collapseImageFiltering');
        await chooseInTomSelect(page, '#source', 'Category:Castles in Ukraine');
        await page.locator('#category-more summary').click();
      },
    });
    // F2: the upload dates with the contest's period shown and a custom range set
    await shot(contextAs, 'admin', newForm, 'admin-round-upload-dates', {
      crop: '#uploadRule_field',
      prepare: async (page) => {
        await page.locator('#upload-rule-custom').check();
        await page.locator('#uploadFirstDay').fill('2026-09-01');
        await page.locator('#uploadLastDay').fill('2026-09-15');
      },
    });
    // Add extra files with two lines and its "Also add…" box
    await shot(contextAs, 'admin', newForm, 'admin-round-add-files', {
      crop: ['.card:has(#collapseAddFiles) > .card-header', '#collapseAddFiles'],
      prepare: async (page) => {
        await openCollapse(page, 'collapseAddFiles');
        await page.locator('#fileList').fill('File:Example photo 4.jpg\nFile:Example photo 5.jpg');
      },
    });
    // an existing round's "Distribute N new files" with Count pressed
    await shot(contextAs, 'admin', editForm(fixture.roundBinaryId), 'admin-round-new-files', {
      // the box, and Count new files under it with its count (round-files-running.md)
      crop: [fieldRow('newImages'), '#count-new-files', '#new-files-count'],
      prepare: async (page) => {
        await page.locator('#count-new-files').click();
        await expect(page.locator('#new-files-count')).not.toBeEmpty();
      },
    });
    // F3: a file list's lines by status, Matching files' lines tab (design D, step 4, part 3; round-files.md, step 2)
    // cropped from the page's row of tabs, List lines marked, to the lines: the head between the header and that row
    // is the page's, not the list's
    await shot(contextAs, 'admin', `/admin/rounds/${docs.listRoundId}/files?tab=lines`, 'admin-round-file-list-lines',
      { crop: ['#round-review-tabs', '#round-source-tabs', '#round-source-lines'] });
    // round-review.md: F2's round at step 2, its heading to its Distribute button
    await shot(contextAs, 'admin', `/admin/rounds/${docs.setUpRoundId}/files`, 'admin-review-head', {
      // a round being set up: its header (design D, step 3) down to its next step's box (Next: jurors and voting); from
      // the header's top (2 px above it), not into the bar of rounds 4 px above it (the round's frame)
      crop: ['#round-header', '#round-next-step'], cropTop: 2,
      prepare: async (page) => {
        await expect(page.locator('#round-review-match'), 'the set-up round\'s files were found (its fill job ended)').toBeVisible({ timeout: 60_000 });
      },
    });
    // rounds.md #a-round-menu: the header and menu of F2's round being set up, on Matching files: step 3 of 3, File
    // rules ticked, Matching files marked, Jurors and voting a link, Statistics without a number
    await shot(contextAs, 'admin', `/admin/rounds/${docs.setUpRoundId}/files`, 'admin-round-menu-setup', {
      crop: '#round-header', cropTop: 2, // not into the bar of rounds above the header
      prepare: async (page) => {
        await expect(page.locator('#round-review-match'), 'the set-up round\'s files were found (its fill job ended)').toBeVisible({ timeout: 60_000 });
        await expect(page.locator('#round-header-state')).toHaveText('Setting up – step 3 of 3: choose jurors');
      },
    });
    // rounds.md #a-round-menu: the header and menu of an open round for an admin, on its statistics: Active, the stop
    // button, the four tabs with Statistics marked
    await shot(contextAs, 'admin', `/roundstat/${fixture.roundBinaryId}`, 'admin-round-menu-open', {
      crop: '#round-header', cropTop: 2, // not into the bar of rounds above the header
      prepare: async (page) => {
        // open: no docs state stops it or holds it with a job (F4 rewrites its files' added_how only; the source
        // previews of F5 come later and hold nothing), but a job of a test run before on the same server could hold it
        // a while: the page is read again until it says Active
        await expect(async () => {
          await page.reload();
          await expect(page.locator('#round-header-state')).toHaveText('Active', { timeout: 1_000 });
        }).toPass({ timeout: 60_000, intervals: [1_000, 2_000] });
        await expect(page.locator('#round-header-start-stop button')).toBeVisible();
        await expect(page.locator('#round-header-menu [id^="round-header-tab-"]')).toHaveCount(4);
      },
    });
    // round-jurors.md: step 3, the jurors form of F2's round, from its file count to the rating with Rating chosen
    // (Highest rate and the worst mark shown); nothing distributed
    const jurorsForm = `/admin/rounds/${docs.setUpRoundId}/jurors`;
    await shot(contextAs, 'admin', jurorsForm, 'admin-jurors-form', {
      // the jurors to the worst mark (the files' places, a long list, are above them)
      crop: [fieldRow('jurors'), '#round-worst-mark'],
      prepare: async (page) => {
        await page.locator('#voteType').selectOption('rated');
        await expect(page.locator('#maxRate')).toBeVisible();
        await expect(page.locator('#round-worst-mark')).toBeVisible();
      },
    });
    // the same form's texts for the jurors, filled (round-jurors.md #a-jurors-form-details; round-create.md
    // #a-round-details)
    await shot(contextAs, 'admin', jurorsForm, 'admin-jurors-form-texts', {
      crop: [fieldRow('directions'), fieldRow('deadline')],
      prepare: async (page) => {
        await page.locator('#directions').fill('Select the photos you would show at the national exhibition.\nOne in ten at most.');
        await page.locator('#coordinatorNote').fill('Second stage, after the regional juries.');
        await page.locator('#deadline').fill('2026-12-15');
      },
    });
    // round-jurors.md #a-jurors-per-file: the yes/no round's jurors per file preview on Jurors and voting, a number
    // other than its own chosen and previewed (a GET of the page: nothing changes)
    await shot(contextAs, 'admin', `/admin/rounds/${fixture.roundBinaryId}/jurors`, 'admin-jurors-per-file', {
      crop: ['#round-quorum-summary-heading', '#round-quorum-files'],
      // a small margin: the buttons above and the next heading below are close (the list's bullets hang out of
      // the page's column, at the window's edge, and are left out)
      margin: 8,
      prepare: async (page) => {
        const current = Number(await page.locator('#round-quorum-line').getAttribute('data-distribution'));
        // the select's numbers: every file to all (0), then 1 up to the jurors who can take files (and the number now)
        const most = Math.max(...await page.locator('#round-quorum-to option').evaluateAll((options) => options.map((o) => Number(o.value))));
        // fewer jurors per file than now (all jurors: 0), so that unrated tasks are removed
        const to = current === 0 || current > 2 ? Math.min(2, most) : current + 1;
        await page.locator('#round-quorum-to').selectOption(String(to));
        await page.locator('#round-quorum-choose').getByRole('button', { name: 'Change…' }).click();
        await expect(page.locator('#round-quorum-files')).toBeVisible();
      },
    });
    // rounds.md #o-round-info: the docs criteria round's File rules read, as an organizer (design D, step 5, task B3):
    // the round's header with File rules marked, the help line and its three sections
    await shot(contextAs, 'organizer', `/admin/rounds/${fixture.docsCriteria.roundId}/rules`, 'organizer-round-rules',
      { crop: ['#round-header', '#round-rules-coi'], cropTop: 4 });
    // Jurors and voting of the yes/no round, given out (round-jurors.md #a-jurors-and-voting): its Pause/Resume column
    // with the jurors' names, the header and two rows (#a-pause-juror; Add juror… is under the table, with its own
    // paragraph); the statistics show the same table
    const jurorsPage = `/admin/rounds/${fixture.roundBinaryId}/jurors`;
    await shot(contextAs, 'admin', jurorsPage, 'admin-pause-juror', {
      crop: ['#round-jurors-jurors table.wlx-stat-table thead th >> nth=0',
        '#round-jurors-jurors table.wlx-stat-table tbody tr >> nth=1 >> td >> nth=3'],
      margin: 0, // the cells only: a margin shows the buttons above, the next column and the next row
      prepare: async (page) => {
        await expect(page.locator('#round-jurors-jurors table.wlx-stat-table thead th').nth(3)).toHaveText(/Pause\/Resume/);
      },
    });
    // its Jurors per file, with the list of numbers and Change… (the change previewed in place, part 2 of the jurors and
    // voting plan), and Files for each juror, under their headings (#a-files-for-each-juror)
    await shot(contextAs, 'admin', jurorsPage, 'admin-jurors-page-share', {
      crop: ['#round-jurors-per-file', '#round-jurors-share'],
      prepare: async (page) => {
        await expect(page.locator('#round-quorum-choose #round-quorum-to')).toBeVisible();
        await expect(page.locator('#round-jurors-share-line')).toBeVisible();
      },
    });
    // the Rating section of F9's round, given out with no vote cast (round-jurors.md #a-rating-type): its fields open
    // and its Save, under its heading (a GET of the page: nothing changes)
    await shot(contextAs, 'admin', `/admin/rounds/${docs.ratingRoundId}/jurors`, 'admin-jurors-page-rating', {
      crop: '#round-jurors-rating',
      prepare: async (page) => {
        const form = page.locator('#round-jurors-rating').getByRole('form', { name: 'Rating' });
        // (a locked select is rendered disabled, bs.select)
        await expect(form.locator('select#voteType'), 'no vote is cast in F9\'s round').toBeEnabled();
        await expect(form.locator('select#voteType')).toHaveValue('rated');
        await expect(form.locator('input#maxRate')).toHaveValue('5');
        await expect(form.getByRole('button', { name: 'Save' })).toBeVisible();
      },
    });
    // rounds.md: the rounds list (F2's step 2 round, recorded sources, a deadline); its Type menu open
    await shot(contextAs, 'admin', `/admin/rounds?contestId=${contest}`, 'admin-rounds-type-menu', {
      crop: ['#rounds-type-menu', '#rounds-type-menu .dropdown-menu'],
      margin: 6, // the menu and its button, little of the bar's next menu and the heading under it
      prepare: async (page) => {
        await page.locator('#rounds-type-menu .dropdown-toggle').first().click();
        await expect(page.locator('#rounds-type-menu .dropdown-menu')).toBeVisible();
      },
    });
    // tracks.md (F8): the rounds list's track chips and the Track menu open; the round form's Track label
    await shot(contextAs, 'root', `/admin/rounds?contestId=${fixture.tracksContest.contestId}`, 'admin-track-chips', {
      // the Track menu with its button, and the rounds' table from its left edge down to the first chip
      crop: ['#rounds-track-menu', '#rounds-track-menu .dropdown-menu', 'table.wlx-rounds-table thead th >> nth=0', '.wlx-track >> nth=0'],
      margin: 4, // not into the heading's help icon beside the menu
      prepare: async (page) => {
        await page.locator('#rounds-track-menu .dropdown-toggle').first().click();
        await expect(page.locator('#rounds-track-menu .dropdown-menu')).toBeVisible();
      },
    });
    await shot(contextAs, 'admin', newForm, 'admin-track-label', { crop: fieldRow('trackLabel') });
  });

  // The shots that write, last (docs plan §3.3): the image check runs once (inline on the fixture); F4/F5's preview
  // of a change of the yes/no round's files, not applied; a saved change for the change log
  test('the writing shots of 26.11.18', async ({ contextAs, fixture }) => {
    const contest = fixture.contestId;
    // round-create.md #a-image-check: root's Repair the round's file list on Matching files' first tab (design D, step 4,
    // task 7; Round info before), with its result line (the job runs inline on the fixture)
    await shot(contextAs, 'root', `/admin/rounds/${fixture.roundBinaryId}/files`, 'admin-round-image-check', {
      crop: '#round-files-repair',
      prepare: async (page) => {
        if (await page.locator('#round-files-repair .image-check-status').count() === 0) {
          await page.getByRole('button', { name: 'Repair the round\'s file list' }).click();
          await page.waitForLoadState('networkidle');
        }
        // a check still running: the page reloads itself as it ends (job-status.js); no reload of the test's meanwhile
        // (testing practices §10.4)
        await expect(page.locator('#round-files-repair .image-check-summary')).toBeVisible({ timeout: 60_000 });
      },
    });
    // F4: a preview of a change that removes files (a minimum resolution), F5: its apply form, not applied
    const admin = await contextAs('admin');
    await admin.addCookies([{ name: 'theme', value: 'dark', url: baseUrl }]);
    const page = await sized(admin);
    // File rules' Which files (task B5 of docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md)
    await page.goto(`/admin/rounds/${fixture.roundBinaryId}/rules`);
    // a round from before recorded sources has none chosen: All contest files, as it is
    if (!(await page.locator('input[name="sourceMode"]:checked').count())) await page.locator('#source-mode-all').check();
    await openCollapse(page, 'collapseImageFiltering');
    const mpx = page.locator('#minMpx');
    const options = await mpx.locator('option').evaluateAll((os) => os.map((o) => o.value).filter((v) => /^\d+$/.test(v)));
    await mpx.selectOption(options[Math.min(2, options.length - 1)]);
    await page.locator('#round-rules-files').getByRole('button', { name: 'Preview the change' }).click();
    await expect(page).toHaveURL(/\/source\/preview\/\d+/);
    const previewUrl = new URL(page.url()).pathname;
    // its job ended: the preview reloads itself (job-status.js); no page is opened meanwhile (testing practices §10.4)
    await expect(page.locator('#round-source-preview-counts')).toBeVisible({ timeout: 120_000 });
    await admin.close();
    // the counts before and after and the settings before and after (the apply form follows them, then the tabs)
    await shot(contextAs, 'admin', previewUrl, 'admin-source-preview', { crop: ['#round-source-preview-counts', '#round-source-preview-settings'] });
    await shot(contextAs, 'admin', previewUrl, 'admin-source-apply', { crop: ['#round-source-apply-heading', '#round-source-apply-submit'],
      margin: 24 }); // a list's bullet is left of the form's box
    // the review page's latest change line and the round's files as CSV
    await shot(contextAs, 'admin', `/admin/rounds/${fixture.roundBinaryId}/files`, 'admin-review-latest-change',
      { crop: ['#round-review-source-change', '#round-review-entries'] });
  });

  test('root pages', async ({ contextAs }) => {
    await shot(contextAs, 'root', '/contests', 'admin-contests');
  });

  // Review pictures, not guide images: the round's four tabs as one page (the round's frame,
  // docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md, part A), looked at side by side in the PR. Written to
  // docs/user/images/review/ (git-ignored, uploaded with the run's artifact in its own folder, not shrunk, never
  // copied into the guide's set, which is the folder's own *.png): for one round given out, an admin's four tabs at
  // 1366 and 390 px wide and an organizer's three at 1366, each the top of the page: the top bar, the bar of rounds, the
  // header, the tabs, the help line, the tools row where the tab has one and the start of the content; Matching files'
  // Disqualified and List lines tabs at 1366; Matching files and Jurors and voting at 1366 scrolled down (the sticky
  // rows); the four tabs in Ukrainian at 768; Matching files' place menu open at 390 and its help line's tooltip at 1366.
  test('the round\'s tabs as one page, for review', async ({ contextAs, fixture, diagnostics }) => {
    // the held round's conflicts' Save refused, File rules again (task B5): a 400 page on purpose
    diagnostics.expectStatus(400);
    const reviewDir = path.join(OUT_DIR, 'review');
    fs.mkdirSync(reviewDir, { recursive: true });
    const id = fixture.roundBinaryId;
    const tabs = {
      rules: `/admin/rounds/${id}/rules`,
      files: `/admin/rounds/${id}/files`,
      jurors: `/admin/rounds/${id}/jurors`,
      stat: `/roundstat/${id}`,
    };
    // the organizer's File rules: read, no form (design D, step 5, task B3)
    const organizerTabs = { rules: tabs.rules, files: tabs.files, stat: tabs.stat };
    const frameTop = async (role, target, name, width, lang) => {
      const context = await contextAs(role, { viewport: { width, height: 900 }, deviceScaleFactor: 1,
        ...(lang ? { locale: lang, extraHTTPHeaders: { 'Accept-Language': lang } } : {}) });
      await context.addCookies([{ name: 'theme', value: 'dark', url: baseUrl }]);
      const page = await context.newPage();
      await page.goto(target);
      await expect(page.locator('#round-header')).toBeVisible();
      await page.waitForLoadState('networkidle');
      await anonymize(page);
      await page.evaluate(() => window.scrollTo({ top: 0, left: 0, behavior: 'instant' }));
      // down to the tools row or the help line (else the header) and 240 px of the content under it
      const bottom = await page.evaluate(() => {
        const last = document.querySelector('#round-tools') ?? document.querySelector('#round-tab-help') ?? document.querySelector('#round-header');
        return Math.ceil(last.getBoundingClientRect().bottom + window.scrollY) + 240;
      });
      await page.screenshot({ path: path.join(reviewDir, `${name}.png`), fullPage: true,
        clip: { x: 0, y: 0, width, height: bottom } });
      await context.close();
    };
    for (const width of [1366, 390]) {
      for (const [tab, target] of Object.entries(tabs)) await frameTop('admin', target, `frame-${tab}-${width}`, width);
    }
    for (const [tab, target] of Object.entries(organizerTabs)) {
      await frameTop('organizer', target, `frame-organizer-${tab}-1366`, 1366);
    }
    // File rules whole (design D, step 5, task B3), at 1366 and 390 px: an admin's while the round is set up (its
    // sections open, one form), given out (each section its own form, Which files open: task B5) and held by a job of its
    // own (F6, its sections read where refused); an organizer's given out (every section read); Add round; and the held
    // round's conflicts' Save refused (its tick posted as the section's form posts it: File rules again, 400, the
    // reason in the section, task B5)
    const docs = docsStates(fixture);
    const wholePage = async (role, target, name, width) => {
      const context = await contextAs(role, { viewport: { width, height: 900 }, deviceScaleFactor: 1 });
      await context.addCookies([{ name: 'theme', value: 'dark', url: baseUrl }]);
      const page = await context.newPage();
      await page.goto(target);
      await expect(page.locator('#round-header')).toBeVisible();
      await page.waitForLoadState('networkidle');
      await anonymize(page);
      await page.screenshot({ path: path.join(reviewDir, `${name}.png`), fullPage: true });
      await context.close();
    };
    for (const width of [1366, 390]) {
      await wholePage('admin', `/admin/rounds/${docs.setUpRoundId}/rules`, `rules-admin-setup-${width}`, width);
      await wholePage('admin', tabs.rules, `rules-admin-given-out-${width}`, width);
      await wholePage('admin', `/admin/rounds/${docs.pausedRoundId}/rules`, `rules-admin-held-${width}`, width);
      await wholePage('organizer', tabs.rules, `rules-organizer-given-out-${width}`, width);
      await wholePage('admin', `/admin/rounds/new?contestId=${fixture.contestId}`, `add-round-${width}`, width);
      const context = await contextAs('admin', { viewport: { width, height: 900 }, deviceScaleFactor: 1 });
      await context.addCookies([{ name: 'theme', value: 'dark', url: baseUrl }]);
      const page = await context.newPage();
      await page.goto(`/admin/rounds/${docs.pausedRoundId}/rules`);
      await expect(page.locator('#round-rules-coi[data-mode=read]')).toBeVisible();
      await Promise.all([page.waitForURL((url) => url.pathname === '/admin/rounds/save'), page.evaluate((round) => {
        const form = document.createElement('form');
        form.method = 'post';
        form.action = '/admin/rounds/save';
        const fields = { csrfToken: document.querySelector('#round-rules-name form input[name=csrfToken]').value, id: round,
          section: 'coi', excludeCoi: 'true' };
        for (const [name, value] of Object.entries(fields)) {
          const input = document.createElement('input');
          input.type = 'hidden';
          input.name = name;
          input.value = value;
          form.append(input);
        }
        document.body.append(form);
        form.submit();
      }, String(docs.pausedRoundId))]);
      await expect(page.locator('#round-rules-coi .wlx-rules-reason[role=alert]')).toBeVisible();
      await page.waitForLoadState('networkidle');
      await anonymize(page);
      await page.screenshot({ path: path.join(reviewDir, `rules-admin-coi-refused-${width}.png`), fullPage: true });
      await context.close();
    }
    // Matching files' tabs without tools (Disqualified) and with only a pager (List lines: the docs state's file-list
    // round), at 1366 (task A3: the tools row)
    await frameTop('admin', `${tabs.files}?tab=dq`, 'frame-files-dq-1366', 1366);
    await frameTop('admin', `/admin/rounds/${docsStates(fixture).listRoundId}/files?tab=lines`, 'frame-files-lines-1366', 1366);
    // scrolled down at 1366: the top bar, and on Matching files its tools row under it, in place over the content
    for (const [tab, target] of [['files', tabs.files], ['jurors', tabs.jurors]]) {
      const context = await contextAs('admin', { viewport: { width: 1366, height: 900 }, deviceScaleFactor: 1 });
      await context.addCookies([{ name: 'theme', value: 'dark', url: baseUrl }]);
      const page = await context.newPage();
      await page.goto(target);
      await expect(page.locator('#round-header')).toBeVisible();
      await page.waitForLoadState('networkidle');
      await anonymize(page);
      await page.evaluate(() => window.scrollTo({ top: 700, left: 0, behavior: 'instant' }));
      await page.screenshot({ path: path.join(reviewDir, `frame-${tab}-scrolled-1366.png`) });
      await context.close();
    }
    // the four tabs in Ukrainian at 768 px (a width where the top bar wrapped on some tabs only before the Pages button
    // kept one box on each)
    for (const [tab, target] of Object.entries(tabs)) await frameTop('admin', target, `frame-uk-${tab}-768`, 768, 'uk');
    // Matching files: the place menu open in the tools row on a phone (390 px), the window's top down to the open menu;
    // the help line's tooltip shown at 1366 px (pointed at), over the tools row
    {
      const context = await contextAs('admin', { viewport: { width: 390, height: 844 }, deviceScaleFactor: 1 });
      await context.addCookies([{ name: 'theme', value: 'dark', url: baseUrl }]);
      const page = await context.newPage();
      await page.goto(tabs.files);
      await expect(page.locator('#round-tools')).toBeVisible();
      await page.waitForLoadState('networkidle');
      await anonymize(page);
      const place = page.locator('#round-tools .region-menu').first();
      await place.locator('> button').click();
      const list = place.locator('> .dropdown-menu');
      await expect(list).toBeVisible();
      await expect.poll(() => list.locator('a.dropdown-item').count()).toBeGreaterThan(1);
      await page.screenshot({ path: path.join(reviewDir, 'frame-files-place-menu-390.png') });
      await context.close();
    }
    {
      const context = await contextAs('admin', { viewport: { width: 1366, height: 900 }, deviceScaleFactor: 1 });
      await context.addCookies([{ name: 'theme', value: 'dark', url: baseUrl }]);
      const page = await context.newPage();
      await page.goto(tabs.files);
      await expect(page.locator('#round-tab-help a.help-link')).toBeVisible();
      await page.waitForLoadState('networkidle');
      await anonymize(page);
      await page.locator('#round-tab-help a.help-link').hover();
      const bottom = await page.evaluate(() => Math.ceil(document.querySelector('#round-tools').getBoundingClientRect().bottom) + 120);
      await page.screenshot({ path: path.join(reviewDir, 'frame-files-help-tooltip-1366.png'), clip: { x: 0, y: 0, width: 1366, height: bottom } });
      await context.close();
    }
  });
});
