#!/usr/bin/env node
// Mock-ups of bigger Yes/No vote areas on a binary round's tiles (the own-gallery plan's Q17, step G-3): not shipped,
// nothing decided beyond them. Each variant is a stylesheet laid over the gallery as G-3 built it (snippets/
// tileOverlay, main.css .wlx-tile-over), put in the page by this script only; the shots are for the maintainer to
// compare. Runs against the fixture server (target/ui-shots/server.json; docs mode, UI_IMAGES=docs, gives photos
// instead of the grey stub: docs/user/images/README.md), signed in as its juror, in Chromium:
//
//   node mockups/vote-areas.mjs [--out <folder>] [--variants as-built,big,halves,bar,sides]
//
// Writes <variant>-desktop.png (1280 px wide at DPR 2, the first row's first three tiles, the first pointed at over
// its ✓) and <variant>-phone.png (390 px at DPR 3, a touch screen: every tile's buttons shown; its first four tiles) to the folder
// (default target/mockups/vote-areas). It votes on nothing.

import { chromium } from '@playwright/test';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..', '..');
const SERVER = JSON.parse(fs.readFileSync(path.join(ROOT, 'target', 'ui-shots', 'server.json'), 'utf8'));
const args = process.argv.slice(2);
const opt = (name, fallback) => { const i = args.indexOf('--' + name); return i >= 0 ? args[i + 1] : fallback; };
const OUT = path.resolve(opt('out', path.join(ROOT, 'target', 'mockups', 'vote-areas')));

/** The variants, each a stylesheet under html[data-mockup="<name>"]. */
const VARIANTS = {
  // G-3 as built: the large view's buttons side by side, a quarter of the way down
  'as-built': '',
  // the same place, each button a 44 px touch target (WCAG 2.5.5) with a larger glyph
  big: `
    .wlx-tile-votes > .wlx-vote-btn { min-width: 44px; min-height: 44px; font-size: 1.375rem; padding: 0 .5rem; }`,
  // the image's lower half split in two: its left half ✓, its right half ✗, tinted with the vote's colour
  halves: `
    .wlx-tile-votes { grid-template-rows: 1fr 1fr; grid-template-columns: 1fr 1fr; column-gap: 0; }
    .wlx-tile-votes > .wlx-vote-btn {
      display: flex; align-items: center; justify-content: center; width: 100%; height: 100%;
      border-radius: 0; border-width: 0; font-size: 2rem; box-shadow: none;
      --wlx-btn-bg: rgba(var(--bs-body-bg-rgb), .35);
    }`,
  // a bar along the image's lower edge, always shown: ✓ its left half, ✗ its right; the chips above it
  bar: `
    .wlx-tile-votes { grid-template-rows: 1fr auto; grid-template-columns: 1fr 1fr; column-gap: 0; opacity: 1; }
    .wlx-tile-votes > .wlx-vote-btn {
      display: flex; align-items: center; justify-content: center; width: 100%; min-height: 40px;
      border-radius: 0; font-size: 1.25rem; --wlx-btn-bg: rgba(var(--bs-body-bg-rgb), .85);
    }
    .wlx-tile-over > .wlx-tile-foot { margin-bottom: 40px; }`,
  // the image's left quarter ✓ and its right quarter ✗, the whole height
  sides: `
    .wlx-tile-votes { grid-template-rows: 1fr; grid-template-columns: 1fr 2fr 1fr; column-gap: 0; }
    .wlx-tile-votes > .wlx-vote-btn {
      grid-row: 1; display: flex; align-items: center; justify-content: center; width: 100%; height: 100%;
      border-radius: 0; border-width: 0; font-size: 1.75rem; box-shadow: none;
      --wlx-btn-bg: rgba(var(--bs-body-bg-rgb), .35);
    }
    .wlx-tile-votes > .wlx-vote-btn-reject { grid-column: 3; }`,
};
const names = opt('variants', Object.keys(VARIANTS).join(',')).split(',').map((s) => s.trim()).filter(Boolean);
for (const n of names) if (!(n in VARIANTS)) throw new Error(`--variants: no variant ${n} (${Object.keys(VARIANTS)})`);
const STYLE = Object.entries(VARIANTS).map(([name, css]) =>
  css.replace(/(^|\})\s*([^{}]+)\{/g, (m, end, sel) =>
    `${end}\n${sel.split(',').map((s) => `html[data-mockup="${name}"] ${s.trim()}`).join(', ')} {`)).join('\n');

async function signIn(page) {
  await page.goto('/auth');
  await page.getByLabel('Your login').fill(SERVER.juror.login);
  await page.getByLabel('Your password').fill(SERVER.juror.password);
  await page.getByLabel('Your password').press('Enter');
  await page.waitForURL((u) => !/\/auth(\?|$)/.test(u.pathname + u.search));
}

async function open(browser, options) {
  const context = await browser.newContext({ baseURL: SERVER.baseUrl, colorScheme: 'dark', locale: 'en-US', ...options });
  const page = await context.newPage();
  await signIn(page);
  await page.goto(`/gallery/round/${SERVER.roundBinaryId}/user/${SERVER.juror.id}/page/1`);
  await page.addStyleTag({ content: STYLE });
  await page.evaluate(() => window.scrollTo(0, document.documentElement.scrollHeight));
  await page.waitForFunction(() => [...document.images].every((i) => i.complete));
  await page.evaluate(() => window.scrollTo(0, 0));
  return { context, page };
}

/** The union of the first `n` tiles' boxes, with a margin. */
const clipOf = (page, n) => page.evaluate((count) => {
  const boxes = [...document.querySelectorAll('#gallery-tiles > .wlx-tile')].slice(0, count)
    .map((t) => t.getBoundingClientRect());
  const left = Math.min(...boxes.map((b) => b.left)) - 4, top = Math.min(...boxes.map((b) => b.top)) - 4;
  const right = Math.max(...boxes.map((b) => b.right)) + 4, bottom = Math.max(...boxes.map((b) => b.bottom)) + 4;
  return { x: Math.max(0, left), y: Math.max(0, top + window.scrollY), width: right - left, height: bottom - top };
}, n);

fs.mkdirSync(OUT, { recursive: true });
const browser = await chromium.launch();
const desktop = await open(browser, { viewport: { width: 1280, height: 800 }, deviceScaleFactor: 2 });
// tall enough for its four tiles without a full-page shot, which in Chromium's touch emulation drew the page as if
// it could hover (the buttons hidden)
const phone = await open(browser, { viewport: { width: 390, height: 2200 }, deviceScaleFactor: 3, isMobile: true, hasTouch: true });
for (const name of names) {
  for (const [label, { page }, tiles] of [['desktop', desktop, 3], ['phone', phone, 4]]) {
    await page.evaluate((v) => document.documentElement.setAttribute('data-mockup', v), name);
    if (label === 'desktop') {
      const select = page.locator('#gallery-tiles > .wlx-tile').first().locator('button[data-vote="1"]');
      await page.locator('#gallery-tiles > .wlx-tile').first().hover();
      await select.hover();
    }
    await page.waitForTimeout(300);
    const file = path.join(OUT, `${name}-${label}.png`);
    await page.screenshot({ path: file, clip: await clipOf(page, tiles) });
    console.log(file);
  }
}
await browser.close();
