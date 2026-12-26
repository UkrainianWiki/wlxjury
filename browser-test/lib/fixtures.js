// The browser tests' `test`: every context is guarded, and every test fails on a problem seen on
// any of its pages (docs/testing/practices.md §10.2):
//   - files from upload.wikimedia.org (requests of type image or media only: a video then
//     doesn't play) and this host's image proxy
//     (/wikipedia/commons/thumb/ on this host only) get a placeholder; a request to any other host,
//     other wikimedia.org hosts and lookalikes included, is refused and reported, so no test
//     depends on the network;
//   - CSP violations (the securitypolicyviolation event, in every engine), of the enforced policy
//     and of the report-only one (Content-Security-Policy-Report-Only: style-src without
//     'unsafe-inline', the own-gallery plan's G-7, which blocks nothing but fires the event too),
//     console errors, uncaught page errors, responses of 400 or more and failed requests are reported.
// A test that opens a 403 or 404 page on purpose says so with diagnostics.expectStatus(code),
// which accepts that status for the page's own document only.
//
// `role` (test.use({ role: 'juror' })) signs the test's page in with that role's saved state
// (auth.setup.js); `contextAs(role)` opens another guarded context, for a second role or a
// fresh session; `routelessAs(role)` opens one without routes, for the Back checks (below).
//
// `storyLabels` (auto): a test's story tags ('@J-21', docs/testing/stories.md) become its Allure
// labels: epic the role, feature the guide section (else the role), story the ID and sentence; a
// tag the catalogue lacks or retired fails the test (testing practices §9.4).
import { test as base, expect } from '@playwright/test';
import * as allure from 'allure-js-commons';
import { PLACEHOLDER_PNG } from './placeholder.js';
import { isProxyConsoleLine } from './proxy-errors.js';
import { authFile, docsScreenshotsOn, fixtureFor, readServer } from './server.js';
import { catalogue, ROLES, storyIds } from './stories.js';

export { expect };

const LOCAL_HOSTS = new Set(['localhost', '127.0.0.1']);
const COMMONS_UPLOAD = 'upload.wikimedia.org';
// the user guides' screenshots (docs-screenshots.spec.js): their photos come from the proxy
const DOCS_SCREENSHOTS = docsScreenshotsOn();

/** What the guard's route answers with the placeholder: a file from Commons' upload host (a
  * video's too: it then doesn't play), or a thumbnail from this host's image proxy. */
function isStubbedImage(url, request) {
  if (LOCAL_HOSTS.has(url.hostname)) return url.pathname.startsWith('/wikipedia/commons/thumb/');
  return isCommonsUpload(url, request);
}

// a Commons file's path on its upload host, an image's or a video's
const COMMONS_FILE = /^\/wikipedia\/commons\/.+\.(jpe?g|png|gif|tiff?|svg|webp|webm|ogv|ogg|mp4|mpe?g)$/i;

/** A file from Commons' upload host, as a page loads one: an image, or a video's source (the
  * fixture has some videos). WebKit on Linux types some image loads "other" (the large view's
  * image, 2026-11-04 CI): "other" counts only for a Commons file's path, so a fetch, a script or
  * any other path there is still refused. */
function isCommonsUpload(url, request) {
  if (url.protocol !== 'https:' || url.hostname !== COMMONS_UPLOAD) return false;
  const type = request.resourceType();
  return type === 'image' || type === 'media' || (type === 'other' && COMMONS_FILE.test(decodeURI(url.pathname)));
}

const pathOf = (page) => {
  try {
    const u = new URL(page.url());
    return u.pathname + u.search;
  } catch {
    return page.url();
  }
};

const pageOf = (request) => {
  try {
    return request.frame().page();
  } catch {
    return { url: () => '(no page)' }; // a service worker's request has no frame
  }
};

// Not problems in any test: Firefox logs a font whose download the next navigation cancelled
// (NS_BINDING_ABORTED, 0x804B0002 = 2152398850) as a console error.
const ALWAYS_ALLOWED = [
  /^console error: .*downloadable font: download failed .* status=2152398850 /,
];

// WebKit and the report-only policy (style-src without 'unsafe-inline', the own-gallery plan's G-7),
// in Playwright's WebKit build: it reports each <select>'s own inner styles as a style attribute
// the page set (a <select> of the page, "in <select…>", and those jQuery's feature tests create
// when it loads, at jquery.min.js), though the select looks the same with the policy enforced
// (checked 2026-12-26); it logs each report-only style violation on the console too (the event is
// the check), and says on every page that a report-only policy without report-to has no effect
// (isReportOnlyNotice), though it fires the events; and it reports the <style> that Playwright puts
// in the page for its screenshot at each test's end (which hides the caret), with no source file.
// Chromium and Firefox report none of these, so a style attribute jQuery or a select really set,
// or a <style> a script inserts, is still caught there.
const WEBKIT_REPORT_ONLY = [
  /^CSP violation: style-src-elem \(report only\) blocked inline at :\d+$/,
  /^CSP violation: style-src-attr \(report only\) blocked inline at [^ ]*:\d+ in <select(#[^>]*)?>$/,
  /^CSP violation: style-src-attr \(report only\) blocked inline at http:\/\/(localhost|127\.0\.0\.1):\d+\/webjars\/jquery\/[\d.]+\/jquery\.min\.js:\d+$/,
  /^console error: \[Report Only\] Refused to apply a stylesheet because its hash, its nonce, or 'unsafe-inline' does not appear in the style-src directive/,
];

/** WebKit's console line for a report-only policy without report-to, read whole (the line is
  * cut at 300 characters before it is reported, and the policy comes first). */
const isReportOnlyNotice = (browserName, text) => browserName === 'webkit'
  && /^The Content Security Policy '.*' was delivered in report-only mode, but does not specify a 'report-(to|uri)'; the policy will have no effect\./s.test(text);

// A request the page dropped by leaving it or replacing it, not a failure of the request
const CANCELLED = /^(net::ERR_ABORTED|NS_BINDING_ABORTED|cancelled|Load request cancelled)/i;

// Firefox's line for an image whose data stopped short: its decoder's error, whatever cut the data off. For the
// placeholder (a valid PNG, the same bytes for every image) it means the page was left while the image arrived:
// a test that leaves a gallery with thumbnails arriving (files-loading.spec's continuous lists, on CI now and then;
// 2026-12-26, the browser on one CPU: 11 lines in 320 runs, each image requested 110-180 ms before its line and
// the navigation's request 125 ms before it to 15 ms after it). Firefox writes none for a request the page
// leaves before any data, nor for a body the server cut short or garbled. Accepted after the test only for an
// image the guard's route answered with the placeholder, on a page whose top frame began a navigation after the
// image's latest request and within LEAVING_WINDOW_MS of the line, before or after it (its loads stop as the
// navigation starts, so the navigation's request may come after the line; Diagnostics.checkImagesCut); else it
// is a console error, as is one the page itself cut off (a script that drops or replaces an image while it loads,
// also one the image cache served it after an earlier navigation).
const LEAVING_WINDOW_MS = 500;
const FIREFOX_IMAGE_CUT = /^\[JavaScript Error: "Image corrupt or truncated\." \{file: "([^"]+)" line: 0\}\]$/;

export class Diagnostics {
  constructor(browserName) {
    this.browserName = browserName;
    this.proxied = [];
    // the requests the guard's route answered with the placeholder (each one, not its URL: another context of
    // the test may answer the same URL otherwise), and Firefox's cut-short images, checked after the test
    // (FIREFOX_IMAGE_CUT)
    this.placeholders = new WeakSet();
    this.imagesCut = [];
    this.problems = [];
    this.allowed = [...ALWAYS_ALLOWED, ...(browserName === 'webkit' ? WEBKIT_REPORT_ONLY : [])];
    this.otherHosts = [];
    this.refused = new WeakSet();
  }

  /** Accepts problems whose text matches `pattern` in this test (a page it expects to fail). */
  allow(pattern) {
    this.allowed.push(pattern);
  }

  /** The test opens a page answered with `status`: that response of the page's own document,
    * and Chromium's console line for it. */
  expectStatus(status) {
    this.allow(new RegExp(`^HTTP ${status} document: `));
    this.allow(new RegExp(`^console error: Failed to load resource: the server responded with a status of ${status}\\b`));
  }

  add(kind, page, text) {
    const line = `${kind}: ${text}`;
    if (this.allowed.some((p) => p.test(line))) return;
    this.problems.push(`${line} (on ${pathOf(page)})`);
  }

  /** Firefox's cut-short images, after the test: each one a console error unless the image's latest request on
    * its page was answered with the placeholder and the page's top frame began a navigation after that request and
    * within LEAVING_WINDOW_MS of the line (FIREFOX_IMAGE_CUT). */
  checkImagesCut() {
    for (const { page, text, at, requested, navigations } of this.imagesCut) {
      const left = requested !== undefined
        && navigations.some((t) => t > requested.at && Math.abs(t - at) <= LEAVING_WINDOW_MS);
      if (!(left && this.placeholders.has(requested.request))) this.add('console error', page, text);
    }
    this.imagesCut = [];
  }

  /** Removes and returns the problems of `kind` (the guards' own tests). */
  take(kind) {
    const taken = this.problems.filter((p) => p.startsWith(`${kind}: `));
    this.problems = this.problems.filter((p) => !p.startsWith(`${kind}: `));
    return taken;
  }
}

/** WebKit on Windows (local runs only: CI's Linux WebKit plays media with GStreamer, whose loads
  * go through WebKit's network stack and the route; not checked on CI): its media player,
  * Media Foundation, fetches a video's source itself (user agent "NSPlayer/12.00
  * WMFSDK/12.00"), past the guard's route and the routeless
  * browser's proxy, from Commons' real upload host. With a webm it receives, Playwright's build
  * never reaches HAVE_CURRENT_DATA, so the video delays the page's load event for good and
  * `goto` times out (the large view's "next files" strip in voting.spec's gallery ✓ test,
  * 2026-11-14/15); a 429 or a slow answer from Commons lets the page load, hence the flake. So
  * there the pages' video and audio sources are removed before the media element's task reads
  * them (a MutationObserver's callback is a microtask, run first): they don't play, as the
  * route's placeholder leaves them elsewhere. The source is kept in `data-wlx-src`. */
function noMediaSources() {
  const MEDIA = 'video, audio, source';
  const strip = (el) => {
    if (!el.matches(MEDIA) || !el.hasAttribute('src')) return;
    el.setAttribute('data-wlx-src', el.getAttribute('src'));
    el.removeAttribute('src');
  };
  const visit = (node) => {
    if (node.nodeType !== Node.ELEMENT_NODE) return;
    strip(node);
    node.querySelectorAll(MEDIA).forEach(strip);
  };
  new MutationObserver((records) => records.forEach((r) => {
    if (r.type === 'attributes') strip(r.target);
    else r.addedNodes.forEach(visit);
  })).observe(document, { childList: true, subtree: true, attributes: true, attributeFilter: ['src'] });
}

/** The CSP probe and the listeners of every page of `context`; `routed`: whether the guard's
  * route answers the requests (else the routeless context's proxy refuses other hosts). */
async function watchPages(context, diagnostics, { routed }) {
  await context.exposeBinding('__wlxCspViolation', ({ page }, v) => {
    // "(report only)": the report-only policy's, which the page went on with
    const reported = v.disposition === 'report' ? ' (report only)' : '';
    diagnostics.add('CSP violation', page,
      `${v.directive}${reported} blocked ${v.blocked || '(inline)'} at ${v.source}:${v.line}${v.element ? ` in ${v.element}` : ''}`);
  });
  await context.addInitScript(() => {
    document.addEventListener('securitypolicyviolation', (e) => {
      // the element whose attribute or content was refused (<select#roles>), where the event names one
      const el = e.target instanceof Element ? e.target : null;
      const element = el ? `<${el.localName}${el.id ? `#${el.id}` : ''}>` : '';
      // eslint-disable-next-line no-underscore-dangle
      if (window.__wlxCspViolation) {
        window.__wlxCspViolation({
          directive: e.violatedDirective, disposition: e.disposition, blocked: e.blockedURI, source: e.sourceFile,
          line: e.lineNumber, element,
        });
      }
    });
  });
  if (diagnostics.browserName === 'webkit' && process.platform === 'win32') await context.addInitScript(noMediaSources);
  const watch = (page) => {
    // the routeless browser: this page's refused uploads, and its dead-proxy console lines
    // without a location to tie them to one (WebKit's)
    const proxied = { uploadsRefused: 0, lines: [] };
    if (!routed) diagnostics.proxied.push({ page, proxied });
    // the page's latest request of each URL and when it came, and its top frame's navigations (FIREFOX_IMAGE_CUT)
    const requests = { last: new Map(), navigations: [] };
    if (routed && diagnostics.browserName === 'firefox') {
      page.on('request', (r) => {
        const now = performance.now();
        if (r.isNavigationRequest() && r.frame() === page.mainFrame()) requests.navigations.push(now);
        else requests.last.set(r.url(), { at: now, request: r });
      });
    }
    page.on('console', (m) => {
      if (m.type() !== 'error') return;
      if (isReportOnlyNotice(diagnostics.browserName, m.text())) return;
      const cut = routed && diagnostics.browserName === 'firefox' ? FIREFOX_IMAGE_CUT.exec(m.text()) : null;
      if (cut) {
        // the image's latest request until now (the next page may ask for it again), the page's navigations
        // until the test's end
        diagnostics.imagesCut.push({ page, text: m.text().slice(0, 300), at: performance.now(),
          requested: requests.last.get(cut[1]), navigations: requests.navigations });
        return;
      }
      // the routeless browser: the engine's line for an upload the dead proxy refused, tied to
      // that upload by the failed resource's URL (the message's location), or, where the line
      // carries none, to a refused upload of the same page (checked after the test), never
      // allowed by its text alone
      if (!routed && isProxyConsoleLine(diagnostics.browserName, m.text())) {
        const location = m.location()?.url;
        if (isUploadUrl(location)) return;
        if (!location || location === page.url()) {
          proxied.lines.push(m.text().slice(0, 300));
          return;
        }
      }
      diagnostics.add('console error', page, m.text().slice(0, 300));
    });
    // a WebSocket: the guard's route doesn't see one (that takes routeWebSocket); the app opens none
    page.on('websocket', (ws) => {
      const url = new URL(ws.url());
      if (LOCAL_HOSTS.has(url.hostname)) return;
      diagnostics.otherHosts.push(url.hostname);
      diagnostics.add('other host', page, `${url.origin} (WebSocket)`);
    });
    // with the top of its stack: where it was thrown
    page.on('pageerror', (e) => diagnostics.add('page error', page,
      `${String(e).slice(0, 200)} at ${(e.stack ?? '').split('\n').slice(1, 3).join(' < ').slice(0, 300)}`));
    page.on('response', (r) => {
      if (r.status() < 400) return;
      const document = r.request().isNavigationRequest() && r.frame() === page.mainFrame();
      diagnostics.add(`HTTP ${r.status()}${document ? ' document' : ''}`, page, new URL(r.url()).pathname);
    });
    page.on('requestfailed', (r) => {
      const failure = r.failure()?.errorText ?? '';
      if (diagnostics.refused.has(r) || CANCELLED.test(failure)) return;
      const url = new URL(r.url());
      // the routeless browser: the dead proxy refuses upload.wikimedia.org's files (the large
      // image, which falls back to this host's)
      if (!routed && isCommonsUpload(url, r)) {
        proxied.uploadsRefused++;
        return;
      }
      diagnostics.add('request failed', page, `${url.origin}${url.pathname} (${failure})`);
    });
    if (!routed) {
      page.on('request', (r) => {
        const url = new URL(r.url());
        if (LOCAL_HOSTS.has(url.hostname)) return;
        if (isCommonsUpload(url, r)) return; // refused by the dead proxy
        diagnostics.otherHosts.push(url.hostname);
        diagnostics.add('other host', page, `${url.origin} refused`);
      });
    }
  };
  context.pages().forEach(watch);
  context.on('page', watch);
}

/** Routes, the CSP probe and the listeners of every page of `context`. */
export async function guard(context, diagnostics) {
  await context.route('**/*', (route) => {
    const request = route.request();
    const url = new URL(request.url());
    // The user guides' screenshots (DOCS_SCREENSHOTS=1, with the server's -Dui.images=docs): the
    // proxy's photos are not replaced by the grey placeholder, and an image of the upload host
    // is fetched from this host's proxy instead (a thumbnail by its own path, an original as a
    // 1280 px thumbnail); anything else of the upload host (a video) keeps the placeholder
    if (DOCS_SCREENSHOTS && isStubbedImage(url, request) && /\.(jpe?g|png)$/i.test(url.pathname)) {
      if (LOCAL_HOSTS.has(url.hostname)) return route.continue();
      const m = url.pathname.match(/^\/wikipedia\/commons\/(?:thumb\/)?(\w\/\w\w\/[^/]+?)(?:\/[^/]+)?$/);
      const name = m ? m[1] : null;
      const local = url.pathname.startsWith('/wikipedia/commons/thumb/') ? url.pathname
        : name ? `/wikipedia/commons/thumb/${name}/1280px-${name.split('/')[2]}` : null;
      if (local) {
        // the server's own address (any engine's: they share one server)
        return route.fetch({ url: new URL(local, readServer().baseUrl).href })
          .then((response) => route.fulfill({ response }))
          .catch((error) => {
            // a page that was closed or left meanwhile cancels its loads: not a problem
            const page = pageOf(request);
            if (!(typeof page.isClosed === 'function' && page.isClosed())) {
              diagnostics.add('docs photo', page, `${url.pathname} not fetched from the proxy: ${error.message}`);
            }
            return route.abort('failed').catch(() => {});
          });
      }
    }
    if (isStubbedImage(url, request)) {
      diagnostics.placeholders.add(request);
      return route.fulfill({ status: 200, contentType: 'image/png', body: PLACEHOLDER_PNG });
    }
    if (LOCAL_HOSTS.has(url.hostname)) return route.continue();
    diagnostics.otherHosts.push(url.hostname);
    diagnostics.refused.add(request);
    diagnostics.add('other host', pageOf(request), `${url.origin} refused (${request.resourceType()})`);
    return route.abort('blockedbyclient');
  });
  await watchPages(context, diagnostics, { routed: true });
}

const CONTEXT_DEFAULTS = {
  viewport: { width: 1366, height: 900 },
  locale: 'en-US',
  colorScheme: 'light',
};

// The Back checks' browser. Any route turns the browser's HTTP cache off (Playwright, in all
// three engines), and Playwright starts Chromium with --disable-back-forward-cache: with them a
// page Back brings back is always loaded again, so a page without no-store would pass. This
// browser has neither: other hosts go to a proxy that isn't there (port 9, refused), this host
// bypasses it, and the fixture's image proxy fetches from its stub (-Dui.images=stub). The
// large image from upload.wikimedia.org fails through the proxy and falls back to this host's.
const DEAD_PROXY = { server: 'http://127.0.0.1:9', bypass: 'localhost,127.0.0.1' };

function routelessLaunch(browserName) {
  if (browserName === 'chromium') {
    // the full Chromium (not the headless shell), with its back/forward cache unless
    // WLX_CHROMIUM_BFCACHE=off (to tell the back/forward cache from the HTTP cache)
    return {
      channel: 'chromium',
      proxy: DEAD_PROXY,
      ignoreDefaultArgs: process.env.WLX_CHROMIUM_BFCACHE === 'off' ? [] : ['--disable-back-forward-cache'],
    };
  }
  return { proxy: DEAD_PROXY };
}

// the engine's console line for a resource the dead proxy refused: lib/proxy-errors.js, per
// engine and platform; accepted only for a file of upload.wikimedia.org (isUploadUrl), or a
// refused upload of the same page
function isUploadUrl(u) {
  try {
    const url = new URL(u);
    return url.protocol === 'https:' && url.hostname === COMMONS_UPLOAD;
  } catch {
    return false;
  }
}

export const test = base.extend({
  fixture: async ({ browserName }, use) => use(fixtureFor(browserName)),
  baseURL: async ({ fixture }, use) => use(fixture.baseUrl),
  role: [null, { option: true }],
  storageState: async ({ role, browserName, storageState }, use) => use(role ? authFile(browserName, role) : storageState),
  diagnostics: async ({ browserName }, use) => use(new Diagnostics(browserName)),
  context: async ({ context, diagnostics }, use) => {
    await guard(context, diagnostics);
    await use(context);
  },
  contextAs: async ({ browser, browserName, fixture, diagnostics }, use) => {
    const opened = [];
    await use(async (role, options = {}) => {
      const context = await browser.newContext({
        ...CONTEXT_DEFAULTS,
        baseURL: fixture.baseUrl,
        storageState: role ? authFile(browserName, role) : undefined,
        ...options,
      });
      await guard(context, diagnostics);
      opened.push(context);
      return context;
    });
    await Promise.all(opened.map((c) => c.close()));
  },
  routelessBrowser: [async ({ playwright, browserName }, use) => {
    const browser = await playwright[browserName].launch(routelessLaunch(browserName));
    await use(browser);
    await browser.close();
  }, { scope: 'worker' }],
  routelessAs: async ({ routelessBrowser, browserName, fixture, diagnostics }, use) => {
    const opened = [];
    await use(async (role) => {
      const context = await routelessBrowser.newContext({
        ...CONTEXT_DEFAULTS,
        baseURL: fixture.baseUrl,
        storageState: role ? authFile(browserName, role) : undefined,
      });
      await watchPages(context, diagnostics, { routed: false });
      opened.push(context);
      return context;
    });
    await Promise.all(opened.map((c) => c.close()));
  },
  storyLabels: [async ({}, use, testInfo) => {
    const ids = storyIds(testInfo.tags);
    const stories = catalogue();
    const epics = new Set(ids.map((id) => ROLES[id[0]]));
    const features = new Set(ids.map((id) => stories[id].section ?? ROLES[id[0]]));
    for (const epic of epics) await allure.epic(epic);
    for (const feature of features) await allure.feature(feature);
    for (const id of ids) await allure.story(`${id} ${stories[id].text}`);
    await use();
  }, { auto: true }],
  // after each test: nothing went wrong on any page it opened
  noPageProblems: [async ({ diagnostics }, use) => {
    await use();
    diagnostics.checkImagesCut();
    // a routeless page's dead-proxy console lines without a location: only with a refused upload
    for (const { page, proxied } of diagnostics.proxied) {
      if (proxied.uploadsRefused === 0) proxied.lines.forEach((line) => diagnostics.add('console error', page, line));
    }
    expect(diagnostics.problems, 'CSP violations, console errors, failed requests or other hosts').toEqual([]);
  }, { auto: true }],
});
