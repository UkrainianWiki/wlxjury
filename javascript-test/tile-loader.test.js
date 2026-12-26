"use strict";

// tile-loader.js: continuous loading of a round's gallery and list by rate (snippets/tileMore). Only a marked batch
// (X-Wlx-Chunk, HTML, one section.wlx-tile-batch) is added; a file already shown is not added twice; the link goes on
// to the next batch, or the list ends, each batch announced; a refusal or failure stops the loading and leaves the
// link; the cap leaves the link to a page of its own; the address follows the file at the top and a tile's click; with
// pages, a tile's click writes its file into the fragment; the scroll restoration is off on every page of tiles.

const loader = require("../public/javascripts/tile-loader");

const tile = (id) =>
    `<div class="wlx-tile" data-page-id="${id}" data-file-anchor="${id}">` +
    `<a class="wlx-tile-link" href="/large/${id}"><img alt="" src="/t/${id}.jpg"></a></div>`;

/** A gallery's page in continuous loading: tiles 1 and 2, the link to the next batch, the status line, the pager. */
function page({ cap = 480, next = true } = {}) {
    document.body.innerHTML =
        '<ul id="pagenav"><li><button class="pager-range">1–2 of 6</button></li></ul>' +
        '<div class="wlx-gallery"><div class="wlx-tiles" id="gallery-tiles">' + tile(1) + tile(2) + "</div>" +
        `<div class="wlx-tile-more" data-at-url="/gallery/round/7/user/12/region/all/pageid/{file}?n=10#file-{file}"` +
        ` data-cap="${cap}" data-first="1" data-count="6" data-text-range="{first}–{last} of 6"` +
        ' data-batch-tile-width="280" data-batch-row-height="230" data-batch-min="10" data-batch-max="80"' +
        ' data-text-loading="Loading" data-text-loaded="{0} more" data-text-end="All shown"' +
        ' data-text-failed="Could not load" data-text-continue="Continue">' +
        (next ? '<a class="wlx-tile-next" href="/gallery/page/2" data-chunk="/tiles/2">Next files</a>' : "") +
        '<p class="wlx-tile-status" role="status"></p></div><span id="tile-list-end" tabindex="-1"></span></div>';
}

/** A response as fetch gives it. */
function response(body, { status = 200, type = "text/html; charset=utf-8", marked = true } = {}) {
    const headers = { "content-type": type };
    if (marked) headers["x-wlx-chunk"] = "1";
    return {
        ok: status >= 200 && status < 300,
        status,
        headers: { get: (name) => headers[name.toLowerCase()] || null },
        text: () => Promise.resolve(body),
    };
}

const section = (ids, next) =>
    '<section class="wlx-tile-batch"' +
    (next ? ` data-next-url="/gallery/page/${next}" data-next-chunk="/tiles/${next}"` : "") + ">" +
    ids.map(tile).join("") + "</section>";

const ids = () => [...document.querySelectorAll("#gallery-tiles .wlx-tile")].map((t) => t.dataset.pageId);
const link = () => document.querySelector("a.wlx-tile-next");
const status = () => document.querySelector(".wlx-tile-status").textContent;

/** A window over jsdom's: fetch answering `answers` in turn, an IntersectionObserver recorded, history recorded. */
function fakeWindow(answers, { type = "navigate", hash = "", state = null } = {}) {
    const fetched = [];
    const observers = [];
    const replaced = [];
    const win = {
        document,
        DOMParser: window.DOMParser,
        Event: window.Event,
        fetch: jest.fn((url, init) => {
            fetched.push({ url, init });
            const next = answers.shift();
            return next instanceof Error ? Promise.reject(next) : Promise.resolve(next);
        }),
        IntersectionObserver: function (callback) {
            this.callback = callback;
            this.observed = [];
            this.observe = (el) => this.observed.push(el);
            this.unobserve = jest.fn();
            this.disconnect = jest.fn();
            observers.push(this);
        },
        history: {
            state,
            replaceState: (s, t, url) => {
                win.history.state = s;
                if (url === undefined) return;
                replaced.push(url);
                const u = new URL(url, "http://localhost");
                Object.assign(win.location, { pathname: u.pathname, search: u.search, hash: u.hash });
            },
        },
        scrollY: 0,
        scrollTo: jest.fn(),
        location: { pathname: "/gallery/page/1", search: "", hash, protocol: "http:" },
        innerWidth: 1440,
        innerHeight: 900,
        performance: { getEntriesByType: () => [{ type }] },
        getComputedStyle: () => ({ scrollPaddingTop: "0px" }),
        addEventListener: jest.fn(),
        setTimeout: (f) => f(),
        clearTimeout: () => {},
    };
    return { win, fetched, observers, replaced };
}

beforeEach(() => page());

test("takes only a marked HTML batch of one section", () => {
    expect(loader.isBatch(response(""))).toBe(true);
    expect(loader.isBatch(response("", { marked: false }))).toBe(false);
    expect(loader.isBatch(response("", { type: "application/json" }))).toBe(false);
    expect(loader.isBatch(response("", { status: 403 }))).toBe(false);
    expect(loader.sectionOf(section([3]))).not.toBeNull();
    expect(loader.sectionOf(section([3]) + section([4]))).toBeNull();
    expect(loader.sectionOf("<div>" + tile(3) + "</div>")).toBeNull();
    expect(loader.sectionOf("<html><body><form action='/auth'></form></body></html>")).toBeNull();
});

test("adds a batch's new tiles in their order, a file already shown once only", () => {
    const list = document.getElementById("gallery-tiles");
    const added = loader.adopt(list, loader.sectionOf(section([2, 3, 4])));
    expect(added.map((t) => t.dataset.pageId)).toEqual(["3", "4"]);
    expect(ids()).toEqual(["1", "2", "3", "4"]);
});

test("reads the next batch near the window, sends it as a script, goes on to the one after", async () => {
    const { win, fetched, observers } = fakeWindow([response(section([3, 4], 3))]);
    const l = loader.start(win);
    expect(observers[0].observed).toEqual([link()]);
    observers[0].callback([{ isIntersecting: true }]);
    await l.load(false); // the observer's load is under way: this one waits for nothing
    await new Promise((r) => setTimeout(r, 0));
    expect(fetched).toHaveLength(1);
    expect(fetched[0].url).toBe("/tiles/2");
    expect(fetched[0].init.headers["X-Requested-With"]).toBe("XMLHttpRequest");
    expect(fetched[0].init.credentials).toBe("same-origin");
    expect(ids()).toEqual(["1", "2", "3", "4"]);
    expect(link().getAttribute("data-chunk")).toBe("/tiles/3");
    expect(link().getAttribute("href")).toBe("/gallery/page/3");
    expect(status()).toBe("2 more");
    expect(document.querySelector(".pager-range").textContent).toBe("1–4 of 6");
});

test("loads nothing by itself while the link has the keyboard's focus", () => {
    const { win, fetched, observers } = fakeWindow([response(section([3], 3))]);
    loader.start(win);
    link().focus();
    observers[0].callback([{ isIntersecting: true }]);
    expect(fetched).toHaveLength(0);
});

test("loads once the focus leaves the link where it is still near the window, not where it is far", () => {
    const { win, fetched } = fakeWindow([response(section([3], 3))]);
    loader.start(win);
    link().getBoundingClientRect = () => ({ top: 4000, bottom: 4030 });
    link().focus();
    link().blur();
    expect(fetched).toHaveLength(0);
    link().getBoundingClientRect = () => ({ top: 1200, bottom: 1230 });
    link().focus();
    link().blur();
    expect(fetched).toHaveLength(1);
});

test("ends the list after the last batch: no link, the end said", async () => {
    const { win } = fakeWindow([response(section([3]))]);
    await loader.start(win).load(false);
    expect(link()).toBeNull();
    expect(status()).toBe("All shown");
    expect(document.activeElement).toBe(document.body); // the focus was elsewhere: left alone
});

test("the focus on the link as the last batch comes moves to the status line, not lost with the link", async () => {
    const { win } = fakeWindow([response(section([3]))]);
    const l = loader.start(win);
    link().focus();
    await l.load(false);
    expect(link()).toBeNull();
    const line = document.querySelector(".wlx-tile-status");
    expect(document.activeElement).toBe(line);
    expect(line.getAttribute("tabindex")).toBe("-1");
});

test("keeps the round form's cut in the address it follows", () => {
    const { win, replaced } = fakeWindow([]);
    win.location.search = "?n=10&cut=7&sort=rate";
    const l = loader.start(win);
    l.mark("2", true);
    l.mark("1");
    expect(replaced).toEqual([
        "/gallery/round/7/user/12/region/all/pageid/2?n=10&cut=7&top=1#top-2",
        "/gallery/round/7/user/12/region/all/pageid/1?n=10&cut=7#file-1",
    ]);
});

test("on the link's click, loads instead of leaving, the first new file taking the focus", async () => {
    const { win } = fakeWindow([response(section([3], 3))]);
    const l = loader.start(win);
    const spy = jest.spyOn(l, "load");
    const click = new MouseEvent("click", { bubbles: true, cancelable: true, button: 0 });
    link().dispatchEvent(click);
    expect(click.defaultPrevented).toBe(true);
    await new Promise((r) => setTimeout(r, 0));
    expect(document.activeElement).toBe(document.querySelector('[data-page-id="3"] .wlx-tile-link'));
    spy.mockRestore();
});

test.each([
    ["a JSON refusal", response('{"error":"forbidden"}', { status: 403, type: "application/json", marked: false })],
    ["an unmarked page (a sign-in form)", response("<form></form>", { marked: false })],
    ["two sections", response(section([3]) + section([4]))],
    ["a network failure", new Error("offline")],
])("stops on %s, leaving the link as a link", async (_, answer) => {
    const { win, observers } = fakeWindow([answer]);
    const l = loader.start(win);
    await l.load(false);
    expect(ids()).toEqual(["1", "2"]);
    expect(status()).toBe("Could not load");
    expect(observers[0].disconnect).toHaveBeenCalled();
    const click = new MouseEvent("click", { bubbles: true, cancelable: true, button: 0 });
    link().dispatchEvent(click);
    expect(click.defaultPrevented).toBe(false);
});

test("stops by itself at the cap, its link opening the next files as a page, said in the status line", async () => {
    page({ cap: 3 });
    const { win, fetched } = fakeWindow([response(section([3], 3)), response(section([4], 4))]);
    const l = loader.start(win);
    await l.load(false);
    expect(link().textContent).toBe("Continue");
    expect(status()).toBe("Continue");
    await l.load(false);
    expect(fetched).toHaveLength(1);
});

test("keeps the address at the file a tile's click opens, and at the file at the top", () => {
    const { win, replaced } = fakeWindow([]);
    const l = loader.start(win);
    document.querySelector('[data-page-id="2"] .wlx-tile-link')
        .dispatchEvent(new MouseEvent("click", { bubbles: true, cancelable: true, button: 0 }));
    expect(replaced).toEqual(["/gallery/round/7/user/12/region/all/pageid/2?n=10#file-2"]);
    const tiles = document.querySelectorAll(".wlx-tile");
    tiles[0].getBoundingClientRect = () => ({ bottom: -5 });
    tiles[1].getBoundingClientRect = () => ({ bottom: 200 });
    l.follow();
    expect(replaced[1]).toBe("/gallery/round/7/user/12/region/all/pageid/2?n=10&top=1#top-2");
    l.follow();
    expect(replaced).toHaveLength(2); // the address already there
    tiles[1].getBoundingClientRect = () => ({ bottom: -1 });
    expect(loader.firstBelow(tiles, 0)).toBe(-1);
});

test("keeps the address at the file clicked, the scroll's following held", () => {
    const { win, replaced } = fakeWindow([]);
    const l = loader.start(win);
    const tiles = document.querySelectorAll(".wlx-tile");
    tiles[0].getBoundingClientRect = () => ({ bottom: 100 });
    tiles[1].getBoundingClientRect = () => ({ bottom: 200 });
    document.querySelector('[data-page-id="2"] .wlx-tile-link')
        .dispatchEvent(new MouseEvent("click", { bubbles: true, cancelable: true, button: 0 }));
    const scroll = win.addEventListener.mock.calls.find(([type]) => type === "scroll")[1];
    scroll();
    expect(replaced).toEqual(["/gallery/round/7/user/12/region/all/pageid/2?n=10#file-2"]);
    l.follow(); // called by itself it still follows: the hold is the scroll listener's
    expect(replaced).toHaveLength(2);
});

test("announces each batch added, for file-anchor.js", async () => {
    const { win } = fakeWindow([response(section([3], 3))]);
    const heard = jest.fn();
    document.addEventListener("wlx-files-added", heard);
    await loader.start(win).load(false);
    document.removeEventListener("wlx-files-added", heard);
    expect(heard).toHaveBeenCalledTimes(1);
});

test("with pages: the scroll restoration off, a tile's plain click writing its file into the fragment", () => {
    document.body.innerHTML = '<div class="wlx-tiles">' + tile(1) + tile(2) + "</div>";
    const { win, replaced } = fakeWindow([]);
    win.history.scrollRestoration = "auto";
    win.location.search = "?sort=file";
    expect(loader.start(win)).toBeNull();
    expect(win.history.scrollRestoration).toBe("manual");
    document.querySelector('[data-page-id="2"] .wlx-tile-link')
        .dispatchEvent(new MouseEvent("click", { bubbles: true, cancelable: true, button: 0, ctrlKey: true }));
    expect(replaced).toEqual([]);
    document.querySelector('[data-page-id="2"] .wlx-tile-link')
        .dispatchEvent(new MouseEvent("click", { bubbles: true, cancelable: true, button: 0 }));
    expect(replaced).toEqual(["/gallery/page/1?sort=file#file-2"]);
});

test("with pages: keeps the scroll position in the history entry's state, and puts it back on a reload or Back", () => {
    document.body.innerHTML = '<div class="wlx-tiles">' + tile(1) + tile(2) + "</div>";
    const { win } = fakeWindow([], { state: { other: 1 } });
    loader.start(win);
    const on = (type) => win.addEventListener.mock.calls.find(([t]) => t === type)[1];
    win.scrollY = 640.4;
    on("scroll")();
    expect(win.history.state).toEqual({ other: 1, wlxScrollY: 640 });
    win.scrollY = 1200;
    on("pagehide")();
    expect(win.history.state).toEqual({ other: 1, wlxScrollY: 1200 });
    expect(win.scrollTo).not.toHaveBeenCalled(); // opened by a link: at its top
    for (const type of ["reload", "back_forward"]) {
        const again = fakeWindow([], { type, state: { wlxScrollY: 1200, wlxOpened: "2" }, hash: "#file-2" });
        loader.start(again.win);
        expect(again.win.scrollTo).toHaveBeenCalledWith({ top: 1200, left: 0, behavior: "instant" });
    }
    const none = fakeWindow([], { type: "reload" });
    loader.start(none.win);
    expect(none.win.scrollTo).not.toHaveBeenCalled();
});

test("with Continuous: a reload or Back puts the address's file at the top, unless Back comes to the file opened", () => {
    const top = () => document.querySelector('[data-file-anchor="2"]');
    for (const [type, hash, scrolled] of [["reload", "#top-2", true], ["back_forward", "#top-2", true],
        ["reload", "#file-2", true], ["back_forward", "#file-2", false], ["navigate", "#top-2", false],
        ["back_forward", "", false]]) {
        page();
        top().scrollIntoView = jest.fn();
        top().getBoundingClientRect = () => ({ top: 0 });
        loader.start(fakeWindow([], { type, hash }).win);
        if (scrolled) expect(top().scrollIntoView).toHaveBeenCalledWith({ block: "start", behavior: "instant" });
        else expect(top().scrollIntoView).not.toHaveBeenCalled();
    }
});

test("with Continuous: the file put at the top again after a batch, while the page was too short and nobody scrolled", () => {
    const top = () => document.querySelector('[data-file-anchor="2"]');
    let at = 300;
    top().scrollIntoView = jest.fn();
    top().getBoundingClientRect = () => ({ top: at });
    const { win } = fakeWindow([], { type: "reload", hash: "#top-2" });
    loader.start(win);
    expect(top().scrollIntoView).toHaveBeenCalledTimes(1);
    document.dispatchEvent(new Event("wlx-files-added"));
    expect(top().scrollIntoView).toHaveBeenCalledTimes(2);
    at = 0;
    document.dispatchEvent(new Event("wlx-files-added"));
    document.dispatchEvent(new Event("wlx-files-added"));
    expect(top().scrollIntoView).toHaveBeenCalledTimes(3); // there: no more
});

test("follows the file at the line a file is put back at: the row above it, its bottom in the gap, is not the top file", () => {
    const { win, replaced } = fakeWindow([]);
    // the sticky bar's 92px and a tile's 8px scroll margin: a file put back at the top is at 100
    win.getComputedStyle = (el) => (el === document.documentElement
        ? { scrollPaddingTop: "92px", scrollMarginTop: "0px" }
        : { scrollPaddingTop: "0px", scrollMarginTop: "8px" });
    const l = loader.start(win);
    const tiles = document.querySelectorAll(".wlx-tile");
    tiles[0].getBoundingClientRect = () => ({ top: -100, bottom: 95 });
    tiles[1].getBoundingClientRect = () => ({ top: 100, bottom: 300 });
    l.follow();
    expect(replaced).toEqual(["/gallery/round/7/user/12/region/all/pageid/2?n=10&top=1#top-2"]);
});

test("with Continuous: the address follows the file at the top with #top- and the top parameter, a tile's click with #file-", () => {
    const { win, replaced } = fakeWindow([]);
    const l = loader.start(win);
    l.mark("2", true);
    expect(replaced).toEqual(["/gallery/round/7/user/12/region/all/pageid/2?n=10&top=1#top-2"]);
    l.mark("1");
    expect(replaced[1]).toBe("/gallery/round/7/user/12/region/all/pageid/1?n=10#file-1");
});

test("counts the window's batch as TileBatch does, and stores it", () => {
    const sizes = { tileWidth: 280, rowHeight: 230, min: 10, max: 80 };
    expect(loader.batchOf(1440, 900, sizes)).toBe(25); // 5 columns, 4 rows and one more
    expect(loader.batchOf(390, 844, sizes)).toBe(10); // capped up
    expect(loader.batchOf(3840, 2160, sizes)).toBe(80); // capped down
    const { win } = fakeWindow([]);
    let stored = "";
    Object.defineProperty(win, "document", { value: { get cookie() { return ""; }, set cookie(v) { stored = v; } } });
    expect(loader.storeBatch(win, document.querySelector(".wlx-tile-more"))).toBe(25);
    expect(stored).toMatch(/^wlx-tiles=25; Path=\/; Max-Age=31536000; SameSite=Lax$/);
});

test("leaves a page without tiles alone", () => {
    document.body.innerHTML = '<div class="wlx-comments-row"></div>';
    const { win } = fakeWindow([]);
    win.history.scrollRestoration = "auto";
    expect(loader.start(win)).toBeNull();
    expect(win.history.scrollRestoration).toBe("auto");
});
