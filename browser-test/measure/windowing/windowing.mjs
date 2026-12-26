#!/usr/bin/env node
// The own-gallery plan's G-5b spike (docs/plans/2026-11-19-own-gallery-tiles.md): Continuous as built against
// `content-visibility: auto` on the tiles, our own windowing (own-window.js) and a library's (lib-window.mjs, TanStack
// Virtual's core), on the fixture's real pages: a juror's list in Continuous, its batches loaded until it holds N
// tiles. Not a test: it prints JSON lines for the plan. The fixture server is the browser tests' (node
// fixture-server.mjs start: placeholder thumbnails, nothing fetched from Wikimedia). The prototypes and the page's
// raised cap are injected by Playwright (a context with bypassCSP), never served by the app.
//
//   node measure/windowing/windowing.mjs cost   [--engines chromium,firefox] [--modes plain,cv,own,lib] [--sizes 24,240,480,960] [--list binary|byrate]
//   node measure/windowing/windowing.mjs checks [--engines chromium,firefox] [--modes plain,cv,own,lib] [--size 480] [--list binary|byrate]
//   node measure/windowing/windowing.mjs find   [--engines chromium,firefox] [--modes plain,cv,own,lib] [--size 480]
//
// cost: the page's elements, the JS heap and the browser's resident memory, a scroll down and back up (frame
// intervals, long tasks), five votes (Event Timing's duration of each click, its time to the vote stored and shown,
// and how far the tile moved). checks: the place kept (the top file at the list's middle against Continuous as
// built), the address following the top file, a resize and back, a reload, Back from a file's large view, Tab and
// Shift+Tab walks across the list, the accessibility tree (Chromium). find: window.find of a far file's own text.
import { chromium, firefox } from '@playwright/test';
import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = path.dirname(fileURLToPath(import.meta.url));
const ROOT = path.resolve(HERE, '..', '..', '..');
const SERVER = JSON.parse(fs.readFileSync(path.join(ROOT, 'target', 'ui-shots', 'server.json'), 'utf8'));
const ENGINES = { chromium, firefox };
const CORE = path.join(HERE, 'node_modules', '@tanstack', 'virtual-core', 'dist', 'esm');
const VIEWPORT = { width: 1366, height: 768 };
const BATCH = 24;

const args = process.argv.slice(2);
const command = args[0];
const opt = (name, fallback) => { const i = args.indexOf('--' + name); return i >= 0 ? args[i + 1] : fallback; };
const list = (name, fallback) => opt(name, fallback).split(',').map((s) => s.trim()).filter(Boolean);
const out = (record) => console.log(JSON.stringify(record));

const CV_CSS = '.wlx-tile { content-visibility: auto; contain-intrinsic-size: auto none auto 200px; }';

/** The page's own observers, before its scripts: long tasks (Chromium) and Event Timing's entries. */
const OBSERVERS = `(() => {
  window.__long = []; window.__events = [];
  try { new PerformanceObserver((l) => l.getEntries().forEach((e) => window.__long.push(e.duration)))
    .observe({ type: 'longtask', buffered: true }); } catch (e) {}
  try { new PerformanceObserver((l) => l.getEntries().forEach((e) => window.__events.push(
      { name: e.name, duration: e.duration, id: e.interactionId || 0, start: e.startTime })))
    .observe({ type: 'event', durationThreshold: 16, buffered: true }); } catch (e) {}
})()`;

function modeScript(mode) {
  const list = `document.querySelector('.wlx-tile-more') ? document.querySelector('.wlx-tile-more').parentNode.querySelector('.wlx-tiles') : null`;
  if (mode === 'cv') {
    return `document.addEventListener('DOMContentLoaded', () => { const s = document.createElement('style');
      s.textContent = ${JSON.stringify(CV_CSS)}; document.head.appendChild(s); });`;
  }
  if (mode === 'own') {
    return fs.readFileSync(path.join(HERE, 'own-window.js'), 'utf8') +
      `\ndocument.addEventListener('DOMContentLoaded', () => { const l = ${list}; if (l) window.__spike = wlxSpikeOwnWindow(window, l); });`;
  }
  if (mode === 'lib') {
    return `document.addEventListener('DOMContentLoaded', () => { const l = ${list}; if (l)
      import('/__spike/lib-window.mjs').then((m) => { window.__spike = m.start(window, l); }); });`;
  }
  return '';
}

/** The resident memory of the browser's processes, in MB (Linux: the processes under the browser's root). */
function browserRssMb(rootPid) {
  const ps = execFileSync('ps', ['-e', '-o', 'pid=,ppid=,rss='], { encoding: 'utf8' }).trim().split('\n')
    .map((l) => l.trim().split(/\s+/).map(Number));
  const children = new Map();
  for (const [pid, ppid] of ps) children.set(ppid, [...(children.get(ppid) || []), pid]);
  const rss = new Map(ps.map(([pid, , kb]) => [pid, kb]));
  let total = 0;
  const stack = [rootPid];
  while (stack.length) {
    const pid = stack.pop();
    total += rss.get(pid) || 0;
    stack.push(...(children.get(pid) || []));
  }
  return Math.round(total / 1024);
}

async function signIn(page, account) {
  await page.goto('/auth');
  await page.getByLabel('Your login').fill(account.login);
  await page.getByLabel('Your password').fill(account.password);
  await page.getByLabel('Your password').press('Enter');
  await page.waitForURL((u) => !/\/auth(\?|$)/.test(u.pathname + u.search));
}

/** The juror's choice in the Loading files menu, on the page shown. */
async function choose(page, label) {
  await page.locator('#tile-loading-toggle').click();
  await page.getByRole('group', { name: 'Loading files' }).getByRole('button', { name: label }).click();
  await page.waitForFunction((l) => document.querySelector('#tile-loading-toggle')?.title === `Loading files: ${l}`, label);
}

function listUrl(kind, juror) {
  return kind === 'byrate'
    ? `/byrate/round/${SERVER.roundRatingId}/user/${juror.id}/page/1?n=${BATCH}`
    : `/gallery/round/${SERVER.roundBinaryId}/user/${juror.id}/page/1?n=${BATCH}`;
}

/** Each tile with a text of its own that find can look for (`spike<pageId>`, over its image: no tile has a visible
  * text of its own, its title is its image's alt text, which find does not search). */
const mark = (html) => html.replace(/(<div class="wlx-tile [^"]*" data-page-id="(\d+)"[^>]*>)/g,
  '$1<span style="position: absolute; top: 2px; left: 2px; z-index: 9; background: white; color: black; font-size: 11px">spike$2</span>');

/** A browser of its own (its memory is this page's alone), a context with the prototype of `mode`, the page's cap
  * raised and its batches stopped at `size` tiles, the juror signed in on Continuous. */
async function open(engine, mode, size, kind, marks = false) {
  const server = await ENGINES[engine].launchServer();
  const browser = await ENGINES[engine].connect(server.wsEndpoint());
  const ctx = await browser.newContext({ baseURL: SERVER.baseUrl, viewport: VIEWPORT, deviceScaleFactor: 1, bypassCSP: true });
  let batches = 0;
  const allowed = Math.max(0, Math.ceil(size / BATCH) - 1);
  await ctx.route(/\/(gallery|byrate)\/round\/\d+\/user\/\d+\/(region\/[^/]+\/)?page\/\d+/, async (route) => {
    const request = route.request();
    if (new URL(request.url()).pathname.endsWith('/tiles')) {
      if (batches >= allowed) return route.fulfill({ status: 404, contentType: 'application/json', body: '{"error":"spike"}' });
      batches += 1;
      if (!marks) return route.continue();
      const batch = await route.fetch();
      return route.fulfill({ response: batch, body: mark(await batch.text()) });
    }
    if (request.resourceType() !== 'document') return route.continue();
    const response = await route.fetch();
    const body = (await response.text()).replace(/data-cap="\d+"/, 'data-cap="100000"');
    return route.fulfill({ response, body: marks ? mark(body) : body });
  });
  await ctx.route(`${SERVER.baseUrl}/__spike/**`, (route) => {
    const p = new URL(route.request().url()).pathname.replace(/^\/__spike\//, '');
    const file = p === 'lib-window.mjs' ? path.join(HERE, 'lib-window.mjs')
      : p.startsWith('virtual-core/') ? path.join(CORE, path.basename(p)) : null;
    if (!file) return route.fulfill({ status: 404 });
    // the library's files expect a bundler's define of process.env.NODE_ENV
    return route.fulfill({ contentType: 'text/javascript',
      body: fs.readFileSync(file, 'utf8').replaceAll('process.env.NODE_ENV', '"production"') });
  });
  const page = await ctx.newPage();
  await signIn(page, SERVER.juror);
  await page.goto(listUrl(kind, SERVER.juror));
  if (!(await page.locator('#tile-loading-toggle').getAttribute('title')).endsWith('Continuous')) await choose(page, 'Continuous');
  await page.addInitScript(OBSERVERS);
  await page.addInitScript(modeScript(mode));
  let cdp = null;
  if (engine === 'chromium') {
    cdp = await ctx.newCDPSession(page);
    await cdp.send('Performance.enable');
  }
  const reset = () => { batches = 0; };
  return { server, browser, ctx, page, cdp, reset };
}

async function close(o) {
  try { await o.page.goto(listUrl('binary', SERVER.juror)); await choose(o.page, 'Pages'); } catch { /* left as is */ }
  await o.browser.close();
  await o.server.close();
}

/** In the page: the tiles loaded, shown or not. */
const COUNT = () => (window.__spike ? window.__spike.count() : document.querySelectorAll('.wlx-tiles .wlx-tile[data-page-id]').length);
/** In the page: the tiles' page ids, in the list's order. */
const IDS = () => (window.__spike ? window.__spike.ids()
  : [...document.querySelectorAll('.wlx-tiles .wlx-tile[data-page-id]')].map((t) => t.dataset.pageId));

/** The list opened and its batches loaded to `size` tiles (scrolled to its end until the loader stops). */
async function loadTo(o, kind, size) {
  const { page } = o;
  o.reset();
  await page.goto(listUrl(kind, SERVER.juror));
  await page.waitForFunction(() => document.readyState === 'complete');
  await page.waitForTimeout(500);
  for (let i = 0; i < 200; i++) {
    const c = await page.evaluate(COUNT);
    if (c >= size) break;
    const stopped = await page.evaluate(() => /could not|end|Continue/i.test(document.querySelector('.wlx-tile-status')?.textContent || '')
      && !document.querySelector('.wlx-tile-status').textContent.includes('more files shown'));
    if (stopped) break;
    await page.evaluate(() => window.scrollTo({ top: document.documentElement.scrollHeight, behavior: 'instant' }));
    await page.waitForFunction((n) => (window.__spike ? window.__spike.count()
      : document.querySelectorAll('.wlx-tiles .wlx-tile[data-page-id]').length) > n, c, { timeout: 15000 }).catch(() => {});
  }
  await page.evaluate(() => window.scrollTo({ top: 0, behavior: 'instant' }));
  await page.waitForTimeout(800);
  return page.evaluate(COUNT);
}

/** In the page: a scroll to the end and back at a reader's fast pace, every frame's interval recorded. */
const SCROLL = async () => {
  window.__long.length = 0;
  const intervals = [];
  let last = performance.now();
  let running = true;
  (function frame(t) { intervals.push(t - last); last = t; if (running) requestAnimationFrame(frame); })(last);
  const step = Math.round(innerHeight * 0.8);
  for (let y = 0; y < document.documentElement.scrollHeight; y += step) {
    window.scrollTo({ top: y, behavior: 'instant' });
    await new Promise((r) => setTimeout(r, 50));
  }
  for (let y = document.documentElement.scrollHeight; y >= 0; y -= step) {
    window.scrollTo({ top: y, behavior: 'instant' });
    await new Promise((r) => setTimeout(r, 50));
  }
  await new Promise((r) => setTimeout(r, 500));
  running = false;
  return { intervals: intervals.slice(2), long: window.__long.slice() };
};

/** In the page: the tile at the line a file is put back at (the bar's room), and where it is. */
const TOP = () => {
  const room = parseFloat(getComputedStyle(document.documentElement).scrollPaddingTop) || 0;
  const l = document.querySelector('.wlx-tile-more').parentNode;
  const x = l.getBoundingClientRect().left + 20;
  for (let y = room + 2; y < innerHeight; y += 4) {
    const t = document.elementFromPoint(x, y)?.closest('.wlx-tile[data-page-id]');
    if (t) {
      return { id: t.dataset.pageId, top: Math.round((t.getBoundingClientRect().top - room) * 10) / 10,
        docHeight: document.documentElement.scrollHeight, y: Math.round(scrollY) };
    }
  }
  return null;
};

async function middle(page) {
  const y = await page.evaluate(() => Math.round(document.documentElement.scrollHeight / 2));
  await page.evaluate((top) => window.scrollTo({ top, behavior: 'instant' }), y);
  await page.waitForTimeout(600);
  return y;
}

async function votes(page) {
  const results = [];
  for (let k = 0; k < 5; k++) {
    // the ✓ of a tile wholly in view (a pressed one is undone: either way the vote is sent and its state flips)
    const box = await page.evaluate((k) => {
      const room = parseFloat(getComputedStyle(document.documentElement).scrollPaddingTop) || 0;
      const b = [...document.querySelectorAll('.wlx-vote-btn-select')].filter((x) => {
        const r = x.closest('.wlx-tile').getBoundingClientRect();
        return r.top > room && r.bottom < innerHeight;
      })[k];
      if (!b) return null;
      b.setAttribute('data-spike-vote', String(k));
      const t = b.closest('.wlx-tile');
      const r = b.getBoundingClientRect();
      return { x: r.left + r.width / 2, y: r.top + r.height / 2, id: t.dataset.pageId, top: t.getBoundingClientRect().top,
        pressed: b.getAttribute('aria-pressed') };
    }, k);
    if (!box) break;
    await page.evaluate(() => { window.__events.length = 0; });
    await page.mouse.move(box.x, box.y);
    await page.waitForTimeout(100);
    const t0 = Date.now();
    await page.mouse.click(box.x, box.y);
    await page.waitForFunction(([k, was]) => {
      const b = document.querySelector(`[data-spike-vote="${k}"]`);
      return b && b.getAttribute('aria-pressed') !== was && !b.closest('[aria-busy="true"]');
    }, [k, box.pressed], { timeout: 10000 });
    const stored = Date.now() - t0;
    await page.evaluate(() => new Promise((r) => requestAnimationFrame(() => requestAnimationFrame(r))));
    await page.waitForTimeout(300);
    const after = await page.evaluate((k) => document.querySelector(`[data-spike-vote="${k}"]`).closest('.wlx-tile').getBoundingClientRect().top, k);
    const events = await page.evaluate(() => window.__events.filter((e) => ['pointerdown', 'pointerup', 'click', 'mousedown', 'mouseup'].includes(e.name)));
    results.push({ eventMs: events.length ? Math.max(...events.map((e) => e.duration)) : 0, storedMs: stored,
      movedPx: Math.round(Math.abs(after - box.top) * 10) / 10 });
  }
  return results;
}

async function memory(o) {
  const elements = await o.page.evaluate(() => document.getElementsByTagName('*').length);
  const uasm = await o.page.evaluate(async () => (self.crossOriginIsolated && performance.measureUserAgentSpecificMemory
    ? Math.round((await performance.measureUserAgentSpecificMemory()).bytes / 1048576) : null));
  let heapMb = null;
  let domNodes = null;
  if (o.cdp) {
    await o.cdp.send('HeapProfiler.collectGarbage');
    const m = Object.fromEntries((await o.cdp.send('Performance.getMetrics')).metrics.map((x) => [x.name, x.value]));
    heapMb = Math.round(m.JSHeapUsedSize / 1048576 * 10) / 10;
    // every node the page holds, also those taken out and kept by a prototype
    domNodes = (await o.cdp.send('Memory.getDOMCounters')).nodes;
  }
  return { elements, domNodes, heapMb, uasmMb: uasm, rssMb: browserRssMb(o.server.process().pid) };
}

const pct = (xs, f) => { const s = [...xs].sort((a, b) => a - b); return s.length ? Math.round(s[Math.min(s.length - 1, Math.floor(f * s.length))]) : null; };

async function commandCost() {
  const kind = opt('list', 'binary');
  for (const engine of list('engines', 'chromium,firefox')) {
    for (const size of list('sizes', '24,240,480,960').map(Number)) {
      for (const mode of list('modes', 'plain,cv,own,lib')) {
        const o = await open(engine, mode, size, kind);
        const tiles = await loadTo(o, kind, size);
        if (o.cdp) await o.cdp.send('Emulation.setCPUThrottlingRate', { rate: 4 });
        const mem = await memory(o);
        const frames = await o.page.evaluate(SCROLL);
        await middle(o.page);
        const v = kind === 'binary' ? await votes(o.page) : [];
        out({ measure: 'cost', engine, list: kind, mode, size, tiles, ...mem,
          frames: frames.intervals.length, frameP50Ms: pct(frames.intervals, 0.5), frameP95Ms: pct(frames.intervals, 0.95),
          framesOver50: frames.intervals.filter((f) => f > 50).length,
          longTasks: frames.long.length, longTaskMs: Math.round(frames.long.reduce((a, b) => a + b, 0)),
          voteEventMs: v.map((x) => Math.round(x.eventMs)), voteStoredMs: v.map((x) => x.storedMs), voteMovedPx: v.map((x) => x.movedPx),
          cpuThrottle: o.cdp ? 4 : null });
        await close(o);
      }
    }
  }
}

/** A walk of `presses` Tabs (Shift+Tab when `back`) from the top tile's link, at a held key's pace: the files the focus
  * went through, against the list's order. */
async function walk(page, ids, back, presses) {
  await middle(page);
  const start = await page.evaluate(TOP);
  await page.evaluate((id) => document.querySelector(`.wlx-tile[data-page-id="${id}"] .wlx-tile-link`).focus(), start.id);
  const seen = [];
  for (let i = 0; i < presses; i++) {
    await page.keyboard.press(back ? 'Shift+Tab' : 'Tab');
    await page.waitForTimeout(35);
    seen.push(await page.evaluate(() => document.activeElement?.closest('.wlx-tile[data-page-id]')?.dataset.pageId
      || (document.activeElement === document.body ? 'body' : document.activeElement?.tagName.toLowerCase())));
  }
  const index = new Map(ids.map((id, i) => [id, i]));
  let jumps = 0;
  let outside = 0;
  const where = new Set();
  let prev = index.get(start.id);
  const files = new Set();
  for (const s of seen) {
    if (!index.has(s)) { outside += 1; where.add(s); continue; }
    const i = index.get(s);
    files.add(s);
    if (Math.abs(i - prev) > 1 || (back ? i > prev : i < prev)) jumps += 1;
    prev = i;
  }
  return { files: files.size, jumps, outside, where: [...where], last: seen[seen.length - 1] };
}

async function a11y(o) {
  if (!o.cdp) return null;
  const { nodes } = await o.cdp.send('Accessibility.getFullAXTree');
  const live = nodes.filter((n) => !n.ignored);
  const prop = (n, name) => (n.properties || []).find((p) => p.name === name)?.value?.value;
  const items = live.filter((n) => n.role?.value === 'listitem' && prop(n, 'setSize') !== undefined);
  // CDP gives no aria-setsize or aria-posinset: the list items are counted, not their numbers
  return { links: live.filter((n) => n.role?.value === 'link').length,
    linksIgnored: nodes.filter((n) => n.ignored && n.role?.value === 'link').length,
    listItems: live.filter((n) => n.role?.value === 'listitem').length, setSizeExposed: items.length > 0 };
}

async function find(page, ids) {
  // the text of a file near the list's end (open(…, marks)), searched from the list's top
  const target = ids[ids.length - 5];
  const text = `spike${target}`;
  await page.evaluate(() => { window.scrollTo({ top: 0, behavior: 'instant' }); getSelection().removeAllRanges(); });
  await page.waitForTimeout(300);
  return page.evaluate(([t, id]) => {
    const found = window.find(t, true, false, false, false, false, false);
    const tile = getSelection().anchorNode?.parentElement?.closest('.wlx-tile[data-page-id]');
    return { text: t, found, inTarget: tile?.dataset.pageId === id, foundIn: tile?.dataset.pageId || null };
  }, [text, target]);
}

async function commandChecks() {
  const kind = opt('list', 'binary');
  const size = Number(opt('size', '480'));
  for (const engine of list('engines', 'chromium,firefox')) {
    for (const mode of list('modes', 'plain,cv,own,lib')) {
      const o = await open(engine, mode, size, kind);
      const { page } = o;
      const tiles = await loadTo(o, kind, size);
      const ids = await page.evaluate(IDS);
      const docHeight = await page.evaluate(() => document.documentElement.scrollHeight);
      // the list's middle: which file is at the top, and the address following it
      await page.evaluate(SCROLL);
      await middle(page);
      const top = await page.evaluate(TOP);
      // a look at the rows there, against Continuous as built (target/windowing/)
      fs.mkdirSync(path.join(ROOT, 'target', 'windowing'), { recursive: true });
      await page.screenshot({ path: path.join(ROOT, 'target', 'windowing', `${engine}-${kind}-${mode}.png`) });
      await page.waitForTimeout(500);
      const address = await page.evaluate(() => {
        const m = /^#top-(\d+)$/.exec(location.hash);
        const t = m && document.querySelector(`.wlx-tile[data-page-id="${m[1]}"]`);
        const r = t && t.getBoundingClientRect();
        return { id: m && m[1], inView: !!r && r.bottom > 0 && r.top < innerHeight };
      });
      // a resize to 1000 px and back: the top file kept, and the time it took
      await page.evaluate(() => { window.__long.length = 0; });
      await page.setViewportSize({ width: 1000, height: VIEWPORT.height });
      await page.waitForTimeout(800);
      const narrow = await page.evaluate(TOP);
      await page.setViewportSize(VIEWPORT);
      await page.waitForTimeout(800);
      const back = await page.evaluate(TOP);
      const resizeLong = await page.evaluate(() => window.__long.slice());
      const access = await a11y(o);
      const tab = await walk(page, ids, false, 300);
      const shiftTab = await walk(page, ids, true, 300);
      // a reload at the middle: the address's file at the top again
      await middle(page);
      await page.waitForTimeout(500);
      const before = await page.evaluate(TOP);
      const hashBefore = await page.evaluate(() => location.hash);
      o.reset();
      await page.reload();
      await page.waitForFunction(() => document.readyState === 'complete');
      await page.waitForTimeout(1200);
      const reloaded = await page.evaluate(TOP);
      const hashId = (/^#top-(\d+)$/.exec(hashBefore) || [])[1];
      const reloadAt = hashId ? await page.evaluate((id) => {
        const room = parseFloat(getComputedStyle(document.documentElement).scrollPaddingTop) || 0;
        const t = document.querySelector(`.wlx-tile[data-page-id="${id}"]`);
        return t ? Math.round((t.getBoundingClientRect().top - room) * 10) / 10 : null;
      }, hashId) : null;
      // Back from the large view of the top file: marked, in view
      const clicked = reloaded && reloaded.id;
      let backMark = null;
      if (clicked) {
        await page.locator(`.wlx-tile[data-page-id="${clicked}"] .wlx-tile-link`).click();
        await page.waitForLoadState('load');
        await page.goBack();
        await page.waitForFunction(() => document.readyState === 'complete');
        await page.waitForTimeout(1500);
        backMark = await page.evaluate((id) => {
          const t = document.querySelector('.wlx-last-viewed');
          const r = t && t.getBoundingClientRect();
          return { marked: t?.closest('.wlx-tile')?.dataset.pageId === id || t?.dataset.pageId === id, inView: !!r && r.bottom > 0 && r.top < innerHeight };
        }, clicked);
      }
      out({ measure: 'checks', engine, list: kind, mode, size, tiles, docHeight, top, address,
        resize: { narrow, back, sameFile: !!back && !!top && back.id === top.id, longTaskMs: Math.round(resizeLong.reduce((a, b) => a + b, 0)) },
        a11y: access, tab, shiftTab,
        reload: { before, hashBefore, after: reloaded, addressFileTopPx: reloadAt }, back: backMark });
      await close(o);
    }
  }
}

/** Find (window.find, the closest a script comes to the browser's find in page) of a file near the list's end from its
  * top, after a scroll through the list and without. */
async function commandFind() {
  const kind = opt('list', 'binary');
  const size = Number(opt('size', '480'));
  for (const engine of list('engines', 'chromium,firefox')) {
    for (const mode of list('modes', 'plain,cv,own,lib')) {
      const o = await open(engine, mode, size, kind, true);
      const tiles = await loadTo(o, kind, size);
      const ids = await o.page.evaluate(IDS);
      const before = await find(o.page, ids);
      await o.page.evaluate(SCROLL);
      const after = await find(o.page, ids);
      out({ measure: 'find', engine, list: kind, mode, size, tiles, unscrolled: before, scrolled: after });
      await close(o);
    }
  }
}

const commands = { cost: commandCost, checks: commandChecks, find: commandFind };
if (!commands[command]) {
  console.error(`usage: node measure/windowing/windowing.mjs ${Object.keys(commands).join('|')} [options]`);
  process.exit(2);
}
await commands[command]();
