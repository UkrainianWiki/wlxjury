#!/usr/bin/env node
// The own gallery plan's browser measurements (docs/plans/2026-11-19-own-gallery-tiles.md, step G-0; repeated after
// G-1b, G-3 and G-5, §6 "Performance"). Not a test: it prints numbers, as JSON lines, for the plan's "Measured"
// section. Runs against the fixture server (docs/performance/practices.md §1.7, target/ui-shots/server.json) started
// with live thumbnails (no -Dui.images) and a writable cache (-Dwlxjury.thumbs.local-path), so that a page's
// thumbnails go through the image proxy to Wikimedia as in production. docs/performance/practices.md §1.8.
//
//   node measure/gallery.mjs pages     [--engines chromium,firefox] [--first-page N] [--pages binary,byrate,files]   (a)-(d)
//   node measure/gallery.mjs burst     [--sizes 24,80] [--first-page N]                (c), a cold fast scroll
//   node measure/gallery.mjs srcset    [--engines chromium,firefox]                    (e), each engine's choice
//   node measure/gallery.mjs bytes     [--files 24] [--page N]                         (e), bytes per width
//   node measure/gallery.mjs cap       [--engines chromium,firefox] [--sizes 100,250,500,1000,2000]   (g)
//
// Wikimedia: the fixture's proxy fetches anonymously, at the cache's own pace; `bytes` asks upload.wikimedia.org for
// a few dozen standard-width thumbnails itself, one at a time, with a generic User-Agent. Each command uses its own
// pages of the fixture's lists (--first-page), so a "cold" run meets files no earlier run has cached.

import { chromium, firefox, webkit } from '@playwright/test';
import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..', '..');
const SERVER_FILE = path.join(ROOT, 'target', 'ui-shots', 'server.json');
// `srcset` needs no server, so it also runs where none is started (WebKit in the CI browser job's container)
const SERVER = fs.existsSync(SERVER_FILE) ? JSON.parse(fs.readFileSync(SERVER_FILE, 'utf8')) : null;
const ENGINES = { chromium, firefox, webkit };
const THUMB = /\/wikipedia\/commons\/thumb\/.*\/(?:(?:lossy-)?page\d+-)?(\d+)px-[^/]*$/;

const args = process.argv.slice(2);
const command = args[0];
function opt(name, fallback) {
  const i = args.indexOf('--' + name);
  return i >= 0 ? args[i + 1] : fallback;
}
const list = (name, fallback) => opt(name, fallback).split(',').map((s) => s.trim()).filter(Boolean);
const out = (record) => console.log(JSON.stringify(record));

/** The screens of the plan's G-0: a laptop at DPR 1 and 2, a phone at DPR 3 (isMobile only in Chromium). */
const PROFILES = {
  'desktop-1x': { viewport: { width: 1440, height: 900 }, deviceScaleFactor: 1 },
  'desktop-2x': { viewport: { width: 1440, height: 900 }, deviceScaleFactor: 2 },
  'phone-3x': { viewport: { width: 390, height: 844 }, deviceScaleFactor: 3, mobile: true },
  'laptop-1x': { viewport: { width: 1366, height: 768 }, deviceScaleFactor: 1, cpuThrottle: 4 },
};

async function context(browser, engine, profile) {
  const p = PROFILES[profile];
  const options = { baseURL: SERVER.baseUrl, viewport: p.viewport, deviceScaleFactor: p.deviceScaleFactor };
  if (p.mobile && engine === 'chromium') Object.assign(options, { isMobile: true, hasTouch: true });
  return browser.newContext(options);
}

async function signIn(page, account) {
  await page.goto('/auth');
  await page.getByLabel('Your login').fill(account.login);
  await page.getByLabel('Your password').fill(account.password);
  await page.getByLabel('Your password').press('Enter');
  await page.waitForURL((u) => !/\/auth(\?|$)/.test(u.pathname + u.search));
}

/** The pages measured: a binary round's gallery and a rated round's by rate (the juror's own), the contest's files. */
function pages(n) {
  const juror = SERVER.juror.id;
  return {
    binary: { account: SERVER.juror, url: `/gallery/round/${SERVER.roundBinaryId}/user/${juror}/page/${n}` },
    byrate: { account: SERVER.juror, url: `/byrate/round/${SERVER.roundRatingId}/user/${juror}/page/${n}` },
    files: { account: SERVER.organizer, url: `/contest/${SERVER.contestId}/files?page=${n}` },
  };
}

/** Collects the page's image requests: where they went, their size and when they ended. */
function recorder(page, t0) {
  const requests = [];
  page.on('requestfinished', async (request) => {
    if (request.resourceType() !== 'image') return;
    const response = await request.response();
    let bytes = 0;
    try { bytes = (await request.sizes()).responseBodySize; } catch { /* engine without sizes */ }
    requests.push({
      url: request.url(), status: response ? response.status() : 0, bytes,
      redirectedFrom: request.redirectedFrom() ? request.redirectedFrom().url() : null,
      end: Date.now() - t0(),
    });
  });
  page.on('requestfailed', (request) => {
    if (request.resourceType() === 'image') requests.push({ url: request.url(), failed: true, end: Date.now() - t0() });
  });
  return requests;
}

/** In the page: the time (ms since navigation start) the first tile and all the window's tiles were shown. */
const SHOWN = `(() => {
  const start = performance.now();
  window.__shown = { first: null, all: null, tiles: 0 };
  function visible(el) {
    const r = el.getBoundingClientRect();
    return r.bottom > 0 && r.top < innerHeight && r.width > 0;
  }
  function tick() {
    // a build before G-3, where a binary round's gallery was unitegallery's (kept so one copy of this tool measures
    // before and after): a tile is shown once its wrapper is opaque and its image loaded; the shared tile's (every
    // gallery from G-3 on): the image loaded
    const ug = [...document.querySelectorAll('.ug-thumb-wrapper.ug-tile')];
    const boxes = ug.length ? ug : [...document.querySelectorAll('li.gallerybox, .wlx-tile')];
    const inView = boxes.filter(visible);
    const shown = inView.filter((b) => {
      const img = b.querySelector('img');
      const opaque = !ug.length || parseFloat(getComputedStyle(b).opacity) > 0.99;
      // a failed thumbnail (a file deleted on Commons: the grey box) counts as settled
      return opaque && img && img.complete;
    });
    window.__shown.tiles = inView.length;
    if (shown.length && window.__shown.first === null) window.__shown.first = performance.now();
    if (inView.length && shown.length === inView.length) { window.__shown.all = performance.now(); return; }
    if (performance.now() - start < 120000) requestAnimationFrame(tick);
  }
  requestAnimationFrame(tick);
})()`;

/** One page in a new context (the browser's cache empty): requests, bytes, times to the first and to all tiles. */
async function measurePage(browser, engine, profile, name, target, state) {
  const ctx = await context(browser, engine, profile);
  const page = await ctx.newPage();
  await signIn(page, target.account);
  let navStart = Date.now();
  const requests = recorder(page, () => navStart);
  await page.addInitScript(SHOWN);
  navStart = Date.now();
  await page.goto(target.url, { waitUntil: 'load', timeout: 180000 });
  await page.waitForFunction(() => window.__shown && window.__shown.all !== null, null, { timeout: 120000 })
    .catch(() => {});
  await page.waitForTimeout(1500);
  const shown = await page.evaluate(() => window.__shown);
  const facts = await page.evaluate(() => {
    const gallery = document.getElementById('gallery');
    const imgs = [...document.querySelectorAll(gallery ? '#gallery img, .ug-thumb-wrapper img' : 'li.gallerybox img, .wlx-tile img')];
    return { files: gallery ? document.querySelectorAll('.ug-thumb-wrapper.ug-tile').length : imgs.length };
  });
  await ctx.close();
  const thumbs = requests.filter((r) => THUMB.test(new URL(r.url).pathname) && new URL(r.url).origin === SERVER.baseUrl);
  const direct = requests.filter((r) => new URL(r.url).hostname === 'upload.wikimedia.org');
  const viaRedirect = direct.filter((r) => r.redirectedFrom);
  // (b): per file, the proxy widths fetched (a file's thumbnails share its directory)
  const byFile = new Map();
  for (const r of thumbs) {
    const p = new URL(r.url).pathname;
    const dir = p.slice(0, p.lastIndexOf('/'));
    if (!byFile.has(dir)) byFile.set(dir, new Set());
    byFile.get(dir).add(Number(THUMB.exec(p)[1]));
  }
  out({
    measure: 'page', engine, profile, page: name, url: target.url, state, files: facts.files,
    firstTileMs: shown.first && Math.round(shown.first), allTilesMs: shown.all && Math.round(shown.all),
    tilesInWindow: shown.tiles,
    imageRequests: requests.length, proxyThumbs: thumbs.length,
    proxyBytes: thumbs.reduce((s, r) => s + (r.bytes || 0), 0),
    proxyRedirects: thumbs.filter((r) => r.status >= 300 && r.status < 400).length,
    failed: requests.filter((r) => r.failed || r.status >= 400).length,
    wikimediaDirect: direct.length - viaRedirect.length, wikimediaViaProxyRedirect: viaRedirect.length,
    wikimediaBytes: direct.reduce((s, r) => s + (r.bytes || 0), 0),
    wikimediaDirectWidths: direct.filter((r) => !r.redirectedFrom)
      .map((r) => { const m = THUMB.exec(new URL(r.url).pathname); return m ? Number(m[1]) : 'file'; }),
    filesWithTwoWidths: [...byFile.values()].filter((s) => s.size > 1).length,
    widths: [...new Set(thumbs.map((r) => Number(THUMB.exec(new URL(r.url).pathname)[1])))].sort((a, b) => a - b),
    lastImageMs: requests.reduce((m, r) => Math.max(m, r.end), 0),
  });
}

async function commandPages() {
  const engines = list('engines', 'chromium,firefox');
  const profiles = list('profiles', 'desktop-1x,desktop-2x,phone-3x');
  const only = list('pages', 'binary,byrate,files');
  let n = Number(opt('first-page', '20'));
  for (const engine of engines) {
    const browser = await ENGINES[engine].launch();
    for (const profile of profiles) {
      // a page of each list no run has opened: cold for the proxy's cache, then warm in a new context
      for (const [name, target] of Object.entries(pages(n)).filter(([name]) => only.includes(name))) {
        await measurePage(browser, engine, profile, name, target, 'cold');
        await measurePage(browser, engine, profile, name, target, 'warm');
      }
      n += 1;
    }
    await browser.close();
  }
}

/** The proxy URLs of files on the contest files pages from `first`, as the page lists them (no image loaded), and
  * their sizes: Unite's `#gallery img` (a binary round's gallery before G-3) gave the file's (`data-width`,
  * `data-height`); the shared tile (the contest files from G-2, every gallery from G-3) gives none, so its own
  * lists are read instead of rebuilt from a rounded box: `current`, the thumbnail widths its
  * `srcset` lists (the contest's scheme: the fixture's is the legacy one), and `sizes`; the box gives only the
  * ratio, and the width is the file's own where the tile lists the file itself as a candidate
  * (`Global.ownCandidate`), else 4000 (`assumedWidth`: the fixture's photos are wider than any width the
  * candidates take), for the standard widths' cut. The file itself is a proxy URL at its own width since
  * own-file-cache: in the legacy scheme, the widest candidate when it is narrower than the file's 500 px high
  * width capped at 3840, which a thumbnail there always is (within the box's rounding). */
async function thumbnailsOf(page, first, count) {
  const found = [];
  for (let n = first; found.length < count; n++) {
    const urls = await page.evaluate(async (url) => {
      const html = await (await fetch(url)).text();
      const doc = new DOMParser().parseFromString(html, 'text/html');
      const ug = [...doc.querySelectorAll('#gallery img')];
      if (ug.length) {
        return ug.map((img) => ({
          src: img.getAttribute('src'), width: Number(img.dataset.width), height: Number(img.dataset.height),
        }));
      }
      return [...doc.querySelectorAll('.wlx-tile .wlx-tile-link img')].map((img) => {
        const ratio = Number(img.getAttribute('width')) / Number(img.getAttribute('height'));
        const listed = (img.getAttribute('srcset') || '').split(',').map((c) => c.trim().split(/\s+/))
          .filter(([u]) => u).map(([u, w]) => ({ thumb: true, w: parseInt(w, 10) }));
        // the file itself, not a thumbnail of it: the widest, narrower than the legacy 500 px high width, capped at
        // the widest thumbnail (3840) as a panorama's is
        const last = listed[listed.length - 1];
        if (listed.length > 1 && last.w < Math.min(Math.floor(500 * ratio), 3840) - 2) last.thumb = false;
        const own = listed.find((c) => !c.thumb);
        const width = own ? own.w : 4000;
        return {
          src: img.getAttribute('src'), width, height: Math.round(width / ratio), assumedWidth: !own,
          current: listed.filter((c) => c.thumb).map((c) => c.w), sizes: parseInt(img.getAttribute('sizes'), 10) || null,
        };
      });
    }, `/contest/${SERVER.contestId}/files?page=${n}`);
    if (!urls.length) break;
    found.push(...urls.filter((u) => THUMB.test(u.src)));
  }
  return found.slice(0, count);
}

/** (c) a cold, fast scroll: a batch of uncached thumbnails asked for at once, as a chunk of Continuous would. */
async function commandBurst() {
  const browser = await chromium.launch();
  const ctx = await context(browser, 'chromium', 'desktop-1x');
  const page = await ctx.newPage();
  await signIn(page, SERVER.organizer);
  let first = Number(opt('first-page', '400'));
  for (const size of list('sizes', '24,80').map(Number)) {
    const thumbs = await thumbnailsOf(page, first, size);
    first += Math.ceil(size / 15) + 1;
    const result = await page.evaluate(async (srcs) => {
      const t0 = performance.now();
      const times = await Promise.all(srcs.map((src) => new Promise((resolve) => {
        const img = new Image();
        img.onload = () => resolve({ ms: performance.now() - t0, ok: true });
        img.onerror = () => resolve({ ms: performance.now() - t0, ok: false });
        img.src = src;
      })));
      return times;
    }, thumbs.map((t) => t.src));
    const ms = result.map((r) => r.ms).sort((a, b) => a - b);
    const q = (f) => Math.round(ms[Math.min(ms.length - 1, Math.floor(f * ms.length))]);
    out({ measure: 'burst', size, files: thumbs.length, failed: result.filter((r) => !r.ok).length,
      firstMs: q(0), medianMs: q(0.5), p90Ms: q(0.9), lastMs: q(1) });
  }
  await browser.close();
}

/** The plan's candidates (§3.4) of a `w` × `h` file: the current scheme's three widths and the standard ones. */
function candidates(w, h) {
  const resize = (y) => Math.trunc((w * y) / h);
  const sizes = Math.trunc((w * 247) / h);
  const current = [...new Set([250, 375, 500].map(resize))].filter((x) => x < w);
  const standard = [250, 330, 500, 960].concat(w / h > 1.9 ? [1280] : []).filter((x) => x < w);
  return { sizes, current, standard };
}

const RATIOS = [[4000, 3000], [3000, 2000], [3000, 4000], [3000, 3000], [1920, 1080], [4000, 2000], [10000, 2000]];

/** (e) each engine's candidate at DPR 1, 1.5, 2 and 3 (the zoom levels: a page zoom raises the DPR), both schemes. */
async function commandSrcset() {
  const engines = list('engines', 'chromium,firefox');
  for (const engine of engines) {
    const browser = await ENGINES[engine].launch();
    for (const dpr of [1, 1.5, 2, 3]) {
      const ctx = await browser.newContext({ viewport: { width: 1440, height: 900 }, deviceScaleFactor: dpr });
      // every candidate answered here with a 1 px GIF: the choice, not the bytes
      await ctx.route('https://candidates.invalid/**', (route) => route.fulfill({
        contentType: 'image/gif', body: Buffer.from('R0lGODlhAQABAAAAACw=', 'base64') }));
      const page = await ctx.newPage();
      const imgs = RATIOS.flatMap(([w, h]) => {
        const c = candidates(w, h);
        return ['current', 'standard'].map((scheme) => ({ w, h, scheme, sizes: c.sizes,
          srcset: c[scheme].map((x) => `https://candidates.invalid/${scheme}/${w}x${h}/${x}.gif ${x}w`).join(', ') }));
      });
      await page.setContent(imgs.map((i, k) =>
        `<img id="i${k}" srcset="${i.srcset}" sizes="${i.sizes}px" width="${i.sizes}" height="200">`).join(''));
      await page.waitForFunction((n) => [...document.images].length === n &&
        [...document.images].every((i) => i.complete), imgs.length);
      const chosen = await page.evaluate(() => [...document.images].map((i) => i.currentSrc));
      imgs.forEach((i, k) => {
        const width = Number(/\/(\d+)\.gif$/.exec(chosen[k])[1]);
        out({ measure: 'srcset', engine, dpr, scheme: i.scheme, ratio: `${i.w}:${i.h}`, sizes: i.sizes,
          candidates: i.srcset.split(', ').map((s) => Number(/ (\d+)w$/.exec(s)[1])), chosen: width,
          density: Math.round((width / i.sizes) * 100) / 100 });
      });
      await ctx.close();
    }
    await browser.close();
  }
}

/** (e) bytes: one by-rate page's files at each width, the current ones through the proxy, the standard ones from
  * Wikimedia (the proxy redirects a width it doesn't serve), one request at a time. */
async function commandBytes() {
  const browser = await chromium.launch();
  const ctx = await context(browser, 'chromium', 'desktop-1x');
  const page = await ctx.newPage();
  await signIn(page, SERVER.organizer);
  const files = await thumbnailsOf(page, Number(opt('page', '600')), Number(opt('files', '24')));
  for (const f of files) {
    const c = candidates(f.width, f.height);
    // a shared tile's own widths and sizes, not rebuilt from its rounded box (thumbnailsOf)
    if (f.current && f.current.length) c.current = f.current;
    if (f.sizes) c.sizes = f.sizes;
    const proxy = async (px) => {
      const url = f.src.replace(/\/(\d+)px-([^/]*)$/, `/${px}px-$2`);
      return page.evaluate(async (u) => {
        const r = await fetch(u, { redirect: 'manual' });
        return r.type === 'opaqueredirect' ? -1 : (await r.arrayBuffer()).byteLength;
      }, url);
    };
    const wikimedia = async (px) => {
      const url = 'https://upload.wikimedia.org' + new URL(f.src, SERVER.baseUrl).pathname
        .replace(/\/(\d+)px-([^/]*)$/, `/${px}px-$2`);
      const t0 = Date.now();
      const r = await fetch(url, { headers: { 'User-Agent': 'wlxjury-gallery-measure/1.0' } });
      const bytes = r.ok ? (await r.arrayBuffer()).byteLength : -r.status;
      return { bytes, ms: Date.now() - t0, cache: r.headers.get('x-cache-status') };
    };
    const current = {};
    for (const px of c.current) current[px] = await proxy(px);
    const standard = {};
    for (const px of c.standard) standard[px] = await wikimedia(px);
    out({ measure: 'bytes', width: f.width, height: f.height, assumedWidth: Boolean(f.assumedWidth), sizes: c.sizes,
      current, standard });
  }
  await browser.close();
}

/** (g) the Continuous cap: `n` tiles of the plan's markup (§3.1) and layout (§3.2) on a gallery page, every image
  * answered with one cached thumbnail; memory, scroll smoothness, a vote's response and a chunk's insertion. */
const TILE_CSS = `
.wlx-tiles { display: flex; flex-wrap: wrap; gap: 5px; }
.wlx-tiles::after { content: ""; flex-grow: 1000000; }
.wlx-tile { flex: var(--r) 1 calc(var(--r) * 200px); max-width: calc(var(--r) * 247px); position: relative; }
.wlx-tile-link img { display: block; aspect-ratio: var(--r); object-fit: cover; height: auto; width: 100%; }
.wlx-tile-votes { position: absolute; top: 4px; right: 4px; display: flex; gap: 4px; }
.wlx-tile-votes button[aria-pressed="true"] { outline: 2px solid green; }
.wlx-tile-foot { position: absolute; left: 4px; bottom: 4px; }
.wlx-r-130 { --r: 1.30; } .wlx-r-150 { --r: 1.50; } .wlx-r-075 { --r: 0.75; } .wlx-r-100 { --r: 1.00; }`;

function tilesHtml(from, count) {
  const ratios = ['130', '150', '075', '130', '100', '130'];
  let html = '';
  for (let i = from; i < from + count; i++) {
    const r = ratios[i % ratios.length];
    const w = Math.round((Number(r) / 100) * 200);
    html += `<div class="wlx-tile wlx-r-${r}" data-page-id="${i}" data-file-anchor="${i}">` +
      `<a class="wlx-tile-link" href="#f${i}"><img src="https://tiles.invalid/${i}.jpg" width="${w}" height="200" ` +
      `loading="lazy" decoding="async" alt="File ${i}"></a><span class="visually-hidden" id="tt-${i}">File ${i}</span>` +
      `<div class="wlx-tile-votes"><button type="button" aria-pressed="false" aria-describedby="tt-${i}">✓</button>` +
      `<button type="button" aria-pressed="false" aria-describedby="tt-${i}">✗</button></div>` +
      `<div class="wlx-tile-foot"><div class="wlx-tile-chips"><span class="badge">1</span>` +
      `<span class="badge">2</span></div></div></div>`;
  }
  return html;
}

/** The resident memory of the browser's processes, in MB (Linux: the processes under the browser's root). */
function browserRssMb(rootPid) {
  if (!rootPid) return null;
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

async function commandCap() {
  const engines = list('engines', 'chromium,firefox');
  const sizes = list('sizes', '100,250,500,1000,2000').map(Number);
  const profiles = list('profiles', 'laptop-1x,phone-3x');
  const thumb = fs.readFileSync(opt('thumb', path.join(ROOT, 'target', 'g0-sample.jpg')));
  for (const engine of engines) {
    for (const profile of profiles) {
      for (const n of sizes) {
        // a browser per size: its memory is this page's alone
        const server = await ENGINES[engine].launchServer();
        const browser = await ENGINES[engine].connect(server.wsEndpoint());
        const ctx = await context(browser, engine, profile);
        await ctx.route('https://tiles.invalid/**', (route) => route.fulfill({ contentType: 'image/jpeg', body: thumb }));
        await ctx.route('**/__vote', (route) => route.fulfill({ contentType: 'application/json', body: '{}' }));
        const page = await ctx.newPage();
        await signIn(page, SERVER.juror);
        let cdp = null;
        if (engine === 'chromium') {
          cdp = await ctx.newCDPSession(page);
          await cdp.send('Performance.enable');
          if (PROFILES[profile].cpuThrottle) await cdp.send('Emulation.setCPUThrottlingRate', { rate: PROFILES[profile].cpuThrottle });
        }
        await page.goto(`/byrate/round/${SERVER.roundRatingId}/user/${SERVER.juror.id}/page/1`);
        await page.evaluate(({ css, html }) => {
          const style = document.createElement('style');
          style.textContent = css;
          document.head.appendChild(style);
          const holder = document.querySelector('.wlx-byrate-list') || document.querySelector('main') || document.body;
          const tiles = document.createElement('div');
          tiles.className = 'wlx-tiles';
          tiles.id = 'tiles';
          tiles.innerHTML = html;
          holder.replaceChildren(tiles);
          tiles.addEventListener('click', (e) => {
            const b = e.target.closest('button[aria-pressed]');
            if (!b) return;
            e.preventDefault();
            fetch('/__vote', { method: 'POST' }).then(() => b.setAttribute('aria-pressed', String(b.getAttribute('aria-pressed') !== 'true')));
          });
        }, { css: TILE_CSS, html: tilesHtml(0, n) });
        // scroll to the end and back at a reader's fast pace, every frame's interval recorded
        const frames = await page.evaluate(async () => {
          const intervals = [];
          let last = performance.now();
          let running = true;
          (function frame(t) { intervals.push(t - last); last = t; if (running) requestAnimationFrame(frame); })(last);
          const end = document.documentElement.scrollHeight;
          for (let y = 0; y < end; y += Math.round(innerHeight * 0.8)) {
            window.scrollTo(0, y);
            await new Promise((r) => setTimeout(r, 50));
          }
          await new Promise((r) => setTimeout(r, 1000));
          running = false;
          return intervals.slice(2);
        });
        frames.sort((a, b) => a - b);
        const pct = (f) => Math.round(frames[Math.min(frames.length - 1, Math.floor(f * frames.length))]);
        // a vote on a tile in view: click to the button's new state, painted
        await page.evaluate(() => window.scrollTo(0, document.documentElement.scrollHeight / 2));
        await page.waitForTimeout(500);
        const vote = await page.evaluate(async () => {
          const button = [...document.querySelectorAll('#tiles button')].find((b) => {
            const r = b.getBoundingClientRect();
            return r.top > 0 && r.bottom < innerHeight;
          });
          const t0 = performance.now();
          button.click();
          await new Promise((resolve) => {
            const check = () => (button.getAttribute('aria-pressed') === 'true'
              ? requestAnimationFrame(() => resolve()) : requestAnimationFrame(check));
            check();
          });
          return performance.now() - t0;
        });
        // one more chunk of 24 tiles at the end: insertion to the next frame
        const insert = await page.evaluate(async (html) => {
          const t0 = performance.now();
          document.getElementById('tiles').insertAdjacentHTML('beforeend', html);
          await new Promise((r) => requestAnimationFrame(() => requestAnimationFrame(r)));
          return performance.now() - t0;
        }, tilesHtml(n, 24));
        await page.waitForTimeout(1000);
        let heapMb = null;
        let nodes = await page.evaluate(() => document.getElementsByTagName('*').length);
        if (cdp) {
          const m = Object.fromEntries((await cdp.send('Performance.getMetrics')).metrics.map((x) => [x.name, x.value]));
          heapMb = Math.round(m.JSHeapUsedSize / 1048576);
          nodes = m.Nodes;
        }
        const rssMb = browserRssMb(server.process().pid);
        out({ measure: 'cap', engine, profile, tiles: n, nodes, heapMb, rssMb, frames: frames.length,
          frameP50Ms: pct(0.5), frameP95Ms: pct(0.95), framesOver50Ms: frames.filter((f) => f > 50).length,
          voteMs: Math.round(vote), insertChunkMs: Math.round(insert) });
        await browser.close();
        await server.close();
      }
    }
  }
}

const commands = { pages: commandPages, burst: commandBurst, srcset: commandSrcset, bytes: commandBytes, cap: commandCap };
if (!commands[command]) {
  console.error(`usage: node measure/gallery.mjs ${Object.keys(commands).join('|')} [options]`);
  process.exit(2);
}
if (!SERVER && command !== 'srcset') {
  console.error(`no ${SERVER_FILE}: start the fixture server first (docs/performance/practices.md §1.8)`);
  process.exit(2);
}
await commands[command]();
