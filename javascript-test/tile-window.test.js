"use strict";

// tile-window.js, the windowing trial (controllers.FeatureFlag.Windowing, root only), and tile-loader.js driving it
// (snippets/tileMore's data-window): whole rows far from the window taken off the page, a spacer of their height in
// their place, so the rows shown stay where they were; put back as the window nears them; a row with the focus kept;
// Tab across a gap; a change of width; each tile numbered in the whole list; and the loader counting the tiles taken
// out (the cap, the pager's range, the files already shown), adding batches and earlier files on the whole list.
// jsdom has no layout: a small one stands in for main.css's flex rows (tiles of one size, `perRow` to a row, a
// spacer a line of its own), so the expectations are rows and places worked out by hand, not read from the script.

const loader = require("../public/javascripts/tile-loader");
const tileWindow = require("../public/javascripts/tile-window");

const ROW = 100; // a tile's height
const GAP = 5; // main.css .wlx-tiles' gap
const PITCH = ROW + GAP;
const TILE_W = 100;
const CUT_H = 30; // the cut's line's height
const CUT_M = 8; // its margin above and below (main.css .wlx-cut-divider: .5rem 0)

const tile = (id) =>
    `<div class="wlx-tile" data-page-id="${id}" data-file-anchor="${id}">` +
    `<a class="wlx-tile-link" href="/large/${id}"><img alt="" src="/t/${id}.jpg"></a></div>`;
const range = (from, to) => Array.from({ length: to - from + 1 }, (_, i) => from + i);

/** The window: its scroll, its frames run by hand (`frame()`), its listeners. */
function fakeWindow(answers = []) {
    const frames = [];
    const timers = [];
    const listeners = {};
    const win = {
        document,
        DOMParser: window.DOMParser,
        Event: window.Event,
        wlxTileWindow: tileWindow,
        fetch: jest.fn(() => {
            const next = answers.shift();
            return next instanceof Error ? Promise.reject(next) : Promise.resolve(next);
        }),
        IntersectionObserver: function () {
            this.observe = () => {};
            this.unobserve = () => {};
            this.disconnect = () => {};
        },
        history: { state: null, replaceState: (s) => { win.history.state = s; } },
        scrollY: 0,
        scrollX: 0,
        scrollTo: jest.fn(({ top }) => { win.scrollY = top; }),
        location: { pathname: "/gallery/page/1", search: "", hash: "", protocol: "http:" },
        innerWidth: 400,
        innerHeight: 100,
        performance: { getEntriesByType: () => [{ type: "navigate" }] },
        getComputedStyle: (el) => {
            const cut = !!el && !!el.classList && el.classList.contains("wlx-cut-divider");
            return { rowGap: GAP + "px", scrollPaddingTop: "0px", scrollMarginTop: "0px",
                marginTop: (cut ? CUT_M : 0) + "px", marginBottom: (cut ? CUT_M : 0) + "px" };
        },
        addEventListener: (type, f) => { (listeners[type] = listeners[type] || []).push(f); },
        requestAnimationFrame: (f) => frames.push(f),
        // a task later (the Tab's direction kept till then, the scroll's following): run by hand, never here
        setTimeout: (f) => { timers.push(f); return timers.length; },
        clearTimeout: () => {},
    };
    /** The frames asked for, run until none is asked for again. */
    const frame = () => {
        for (let i = 0; i < 20 && frames.length; i++) frames.splice(0).forEach((f) => f());
    };
    const scroll = (y) => { win.scrollY = y; (listeners.scroll || []).forEach((f) => f()); frame(); };
    return { win, frame, scroll, listeners };
}

/** The list's places as main.css would lay it out at `perRow` tiles a row, in the document: each element's top. */
function layout(list) {
    const perRow = Math.max(1, Math.floor(list.clientWidth / TILE_W));
    const places = new Map();
    let y = 0;
    let col = 0;
    let lineTop = 0;
    for (const el of list.children) {
        if (el.hidden) continue;
        const line = el.classList.contains("wlx-tile-spacer") || el.classList.contains("wlx-cut-divider");
        if (line) {
            if (col > 0) { y = lineTop + PITCH; col = 0; }
            const cut = el.classList.contains("wlx-cut-divider");
            const h = cut ? CUT_H : parseFloat(el.style.height) || 0;
            // the cut's line with its margins around it, the spacer with none
            if (cut) y += CUT_M;
            places.set(el, { top: y, height: h, left: 0, width: list.clientWidth });
            y += h + (cut ? CUT_M : 0) + GAP;
            continue;
        }
        if (col === 0) lineTop = y;
        places.set(el, { top: lineTop, height: ROW, left: col * TILE_W, width: TILE_W });
        col += 1;
        if (col === perRow) { col = 0; y = lineTop + PITCH; }
    }
    const end = col > 0 ? lineTop + ROW : y - GAP;
    return { places, end };
}

let current = null;

/** A page: the list's tiles `ids` (and the cut's line after `cutAfter`), the next files' link, `more`'s data. */
function page(ids, { windowed = true, cap = 480, first = 1, count = 100, perRowWidth = 400, earlier = false, cutAfter = null } = {}) {
    document.body.innerHTML =
        '<ul id="pagenav"><li><button class="pager-range"></button></li></ul>' +
        (earlier ? '<p class="wlx-tile-earlier"><a class="wlx-tile-prev" href="/p/0" data-chunk="/tiles/0">Show earlier files</a></p>' : "") +
        '<div class="wlx-tiles" id="gallery-tiles">' +
        ids.map((id) => tile(id) + (id === cutAfter ? '<div class="wlx-cut-divider" data-file-anchor="cut">Cut</div>' : "")).join("") +
        "</div>" +
        `<div class="wlx-tile-more" data-at-url="" data-cap="${cap}" data-first="${first}" data-count="${count}"` +
        (windowed ? ' data-window="true"' : "") +
        ' data-text-range="{first}–{last}" data-text-loading="Loading" data-text-loaded="{0} more"' +
        ' data-text-end="All shown" data-text-failed="Could not load" data-text-continue="Continue"' +
        ' data-text-earlier-loaded="{0} earlier" data-text-earlier-failed="Could not load the earlier">' +
        '<a class="wlx-tile-next" href="/p/2" data-chunk="/tiles/2">Next files</a>' +
        '<p class="wlx-tile-status" role="status"></p></div>';
    const list = document.getElementById("gallery-tiles");
    let width = perRowWidth;
    Object.defineProperty(list, "clientWidth", { configurable: true, get: () => width });
    current = { list, setWidth: (w) => { width = w; } };
    return current;
}

// every element's box from the layout, in the window (the document's place less the scroll)
let scrollOf = () => 0;
beforeAll(() => {
    jest.spyOn(Element.prototype, "getBoundingClientRect").mockImplementation(function () {
        const zero = { top: 0, bottom: 0, left: 0, right: 0, width: 0, height: 0 };
        if (!current || !this.isConnected) return zero;
        const { places, end } = layout(current.list);
        const y = scrollOf();
        const item = this.closest("#gallery-tiles > *");
        let box = item && places.get(item);
        if (!box && this.closest(".wlx-tile-more")) box = { top: end + GAP, height: 30, left: 0, width: 400 };
        if (!box && this.closest(".wlx-tile-earlier")) box = { top: -40, height: 30, left: 0, width: 400 };
        if (!box) return zero;
        const top = box.top - y;
        return { top, bottom: top + box.height, left: box.left, right: box.left + box.width, width: box.width, height: box.height };
    });
});
afterAll(() => jest.restoreAllMocks());

/** The window over `list`, its window object's scroll the layout's. */
function windowOver(list, options) {
    const w = fakeWindow();
    scrollOf = () => w.win.scrollY;
    const tw = tileWindow.create(w.win, list, options);
    w.frame();
    return { tw, ...w };
}

const shownIds = (list) => [...list.querySelectorAll(".wlx-tile")].map((t) => t.dataset.pageId);
const docTop = (list, id, y) => list.querySelector(`[data-page-id="${id}"]`).getBoundingClientRect().top + y;

test("takes the rows far below out at once, a spacer of their height in their place, and counts them as the list's", () => {
    // 10 rows of 4, 105 px apart; a window of 100 px, two windows kept: rows starting below 300 px go
    const { list } = page(range(1, 40));
    const { tw } = windowOver(list, { first: 1, count: 40 });
    expect(shownIds(list)).toEqual(range(1, 12).map(String));
    expect(tw.out()).toEqual({ above: 0, below: 7 });
    expect(tw.tiles().map((t) => t.dataset.pageId)).toEqual(range(1, 40).map(String));
    const spacer = list.querySelector(".wlx-tile-spacer:last-child");
    // rows 4 to 10, 7 × 105, less the gap before it and the one the list's ::after takes after it
    expect(spacer.hidden).toBe(false);
    expect(spacer.style.height).toBe(7 * PITCH - 2 * GAP + "px");
    expect(spacer.getAttribute("aria-hidden")).toBe("true");
    expect(list.querySelector(".wlx-tile-spacer").hidden).toBe(true);
});

test("on a scroll, takes rows out above and puts rows back below, the rows shown staying where they were", () => {
    const { list } = page(range(1, 40));
    const { tw, scroll } = windowOver(list, { first: 1, count: 40 });
    scroll(600);
    // the window at 600–700: rows starting above 600 − 200 + 105 go above, rows to 700 + 200 come back below
    expect(shownIds(list)).toEqual(range(13, 32).map(String));
    expect(tw.out()).toEqual({ above: 3, below: 2 });
    // each file shown where it was in the whole list: row 4 at 315, row 8 at 735
    expect(docTop(list, "13", 600)).toBe(3 * PITCH);
    expect(docTop(list, "29", 600)).toBe(7 * PITCH);
    expect(list.querySelector(".wlx-tile-spacer").style.height).toBe(3 * PITCH - GAP + "px");
    scroll(0);
    expect(shownIds(list)).toEqual(range(1, 12).map(String));
    expect(tw.out()).toEqual({ above: 0, below: 7 });
    expect(docTop(list, "1", 0)).toBe(0);
    expect(docTop(list, "12", 0)).toBe(2 * PITCH);
});

test("numbers each tile in the whole list, those taken out too, and makes the list a list", () => {
    const { list } = page(range(41, 80), { cutAfter: 44 });
    const { tw } = windowOver(list, { first: 41, count: 300 });
    expect(list.getAttribute("role")).toBe("list");
    const all = tw.tiles();
    expect(all[0].getAttribute("role")).toBe("listitem");
    expect(all[0].getAttribute("aria-posinset")).toBe("41");
    // a tile taken out keeps its number
    expect(all[39].isConnected).toBe(false);
    expect(all[39].getAttribute("aria-posinset")).toBe("80");
    expect(all[39].getAttribute("aria-setsize")).toBe("300");
    // the cut's line an item without a number, the files after it numbered on
    const cut = list.querySelector(".wlx-cut-divider");
    expect(cut.getAttribute("role")).toBe("listitem");
    expect(cut.hasAttribute("aria-posinset")).toBe(false);
    expect(all[4].getAttribute("aria-posinset")).toBe("45");
});

test("takes the cut's line out and back with its margins: every element shown stays where it is in the whole list", () => {
    const { list } = page(range(41, 80), { cutAfter: 44 });
    // where each element is with every row on the page
    const whole = layout(list).places;
    const { tw, scroll, win } = windowOver(list, { first: 41, count: 40 });
    const moved = [];
    let cutFirst = false;
    const ys = [...range(0, 70).map((i) => i * 15), ...range(0, 70).map((i) => (70 - i) * 15)];
    for (const y of ys) {
        scroll(y);
        const shown = [...list.children].filter((el) => !el.classList.contains("wlx-tile-spacer"));
        if (shown[0].classList.contains("wlx-cut-divider") && tw.out().above > 0) cutFirst = true;
        for (const el of shown) {
            const at = el.getBoundingClientRect().top + win.scrollY;
            if (at !== whole.get(el).top) moved.push(`${el.dataset.fileAnchor} at ${at}, not ${whole.get(el).top}, scrolled to ${y}`);
        }
    }
    // the cut's line was the first row shown, with the row before it out
    expect(cutFirst).toBe(true);
    expect(moved).toEqual([]);
});

test("a cut's line taken out last stands in the spacer with its margins", () => {
    // rows of 41–60 at 0 to 420, the cut's line after them at 525 + 8; the rows from 315 on out at once
    const { list } = page(range(41, 60), { cutAfter: 60 });
    const { tw, scroll } = windowOver(list, { first: 41, count: 20 });
    expect(tw.out()).toEqual({ above: 0, below: 3 });
    // two rows and the line with its margins and its gap, less the gap before the spacer and the ::after's
    expect(list.querySelector(".wlx-tile-spacer:last-child").style.height)
        .toBe(2 * PITCH + CUT_M + CUT_H + CUT_M + GAP - 2 * GAP + "px");
    // at 250 the two rows come back (the spacer's top within 250 + 200), the line not: the spacer is the line's alone
    scroll(250);
    expect(tw.out()).toEqual({ above: 0, below: 1 });
    expect(list.querySelector(".wlx-tile-spacer:last-child").style.height)
        .toBe(CUT_M + CUT_H + CUT_M + GAP - 2 * GAP + "px");
});

test("Tab across a cut's line taken out brings it back with the row after it, which the focus can go to", () => {
    // the cut's line after file 32 (at 840 + 8), out below, as the rows after it, with the window at 600
    const { list } = page(range(1, 40), { cutAfter: 32 });
    const { tw, scroll } = windowOver(list, { first: 1, count: 40 });
    scroll(600);
    expect(list.querySelector(".wlx-cut-divider")).toBeNull();
    const lastShown = list.querySelector('[data-page-id="32"] .wlx-tile-link');
    lastShown.focus();
    lastShown.dispatchEvent(new KeyboardEvent("keydown", { key: "Tab", bubbles: true }));
    const cut = lastShown.closest(".wlx-tile").nextElementSibling;
    expect(cut.classList.contains("wlx-cut-divider")).toBe(true);
    expect(cut.nextElementSibling.dataset.pageId).toBe("33");
    expect(tw.out().below).toBe(1);
    expect(docTop(list, "33", 600)).toBe(8 * PITCH + CUT_M + CUT_H + CUT_M + GAP);
});

test("Shift+Tab across a cut's line taken out brings it back with the row before it", () => {
    // the cut's line after file 12 (at 315 + 8), out above with the rows before it, with the window at 600
    const { list } = page(range(1, 40), { cutAfter: 12 });
    const { tw, scroll } = windowOver(list, { first: 1, count: 40 });
    scroll(600);
    expect(list.querySelector(".wlx-cut-divider")).toBeNull();
    const firstShown = list.querySelector('[data-page-id="13"] .wlx-tile-link');
    firstShown.focus();
    firstShown.dispatchEvent(new KeyboardEvent("keydown", { key: "Tab", shiftKey: true, bubbles: true }));
    const cut = firstShown.closest(".wlx-tile").previousElementSibling;
    expect(cut.classList.contains("wlx-cut-divider")).toBe(true);
    expect(cut.previousElementSibling.dataset.pageId).toBe("12");
    expect(tw.out().above).toBe(2);
    expect(docTop(list, "12", 600)).toBe(2 * PITCH);
    expect(docTop(list, "13", 600)).toBe(3 * PITCH + CUT_M + CUT_H + CUT_M + GAP);
});

test("keeps a row with the focus, and the rows between it and the window", () => {
    const { list } = page(range(1, 40));
    const { tw, scroll } = windowOver(list, { first: 1, count: 40 });
    list.querySelector('[data-page-id="1"] .wlx-tile-link').focus();
    scroll(600);
    expect(shownIds(list)[0]).toBe("1");
    expect(tw.out().above).toBe(0);
    document.activeElement.blur();
    scroll(601);
    expect(tw.out().above).toBe(3);
});

test("Tab from the last row shown brings the next row back first; Shift+Tab from the first, the row before", () => {
    const { list } = page(range(1, 40));
    const { tw, scroll } = windowOver(list, { first: 1, count: 40 });
    scroll(600);
    const lastShown = list.querySelector('[data-page-id="32"] .wlx-tile-link');
    lastShown.focus();
    lastShown.dispatchEvent(new KeyboardEvent("keydown", { key: "Tab", bubbles: true }));
    // the file after it on the page now, where the focus goes on to
    expect(lastShown.closest(".wlx-tile").nextElementSibling.dataset.pageId).toBe("33");
    expect(tw.out().below).toBe(1);
    const firstShown = list.querySelector('[data-page-id="13"] .wlx-tile-link');
    firstShown.focus();
    firstShown.dispatchEvent(new KeyboardEvent("keydown", { key: "Tab", shiftKey: true, bubbles: true }));
    expect(firstShown.closest(".wlx-tile").previousElementSibling.dataset.pageId).toBe("12");
    expect(tw.out().above).toBe(2);
    // the files' places unchanged by either
    expect(docTop(list, "13", 600)).toBe(3 * PITCH);
    expect(docTop(list, "33", 600)).toBe(8 * PITCH);
});

test("Tab into the list from before it goes to its first file, not the first one shown; Shift+Tab from after, its last", () => {
    const { list } = page(range(1, 40), { earlier: true });
    const { tw, scroll } = windowOver(list, { first: 1, count: 40 });
    scroll(600);
    const before = document.querySelector("a.wlx-tile-prev");
    before.focus();
    document.dispatchEvent(new KeyboardEvent("keydown", { key: "Tab", bubbles: true }));
    // the browser's move to the first tile shown, which the window corrects
    list.querySelector('[data-page-id="13"] .wlx-tile-link').focus();
    expect(document.activeElement).toBe(list.querySelector('[data-page-id="1"] .wlx-tile-link'));
    expect(tw.out().above).toBe(0);
    scroll(600);
    expect(tw.out().above).toBe(0); // the row with the focus stays, and those to the window
    document.activeElement.blur();
    scroll(601);
    const after = document.querySelector("a.wlx-tile-next");
    after.focus();
    document.dispatchEvent(new KeyboardEvent("keydown", { key: "Tab", shiftKey: true, bubbles: true }));
    list.querySelector('[data-page-id="32"] .wlx-tile-link').focus();
    expect(document.activeElement).toBe(list.querySelector('[data-page-id="40"] .wlx-tile-link'));
    expect(tw.out().below).toBe(0);
});

test("Tab after a click inside the list goes on from there: focus coming with no relatedTarget is not taken to the list's first file", () => {
    const { list } = page(range(1, 40));
    const { tw, scroll } = windowOver(list, { first: 1, count: 40 });
    scroll(600);
    expect(tw.out().above).toBe(3);
    // a click on a spot of file 20 that takes no focus (its tile's own box): the focus on the body, Tab's start there
    document.activeElement.blur();
    list.querySelector('[data-page-id="20"]').dispatchEvent(new Event("pointerdown", { bubbles: true }));
    document.dispatchEvent(new KeyboardEvent("keydown", { key: "Tab", bubbles: true }));
    const next = list.querySelector('[data-page-id="21"] .wlx-tile-link');
    next.focus(); // the browser's move, its relatedTarget null (from the body)
    expect(document.activeElement).toBe(next);
    expect(tw.out().above).toBe(3);
    // likewise Shift+Tab after a click on file 22: to file 21, not the list's last
    document.activeElement.blur();
    list.querySelector('[data-page-id="22"]').dispatchEvent(new Event("pointerdown", { bubbles: true }));
    document.dispatchEvent(new KeyboardEvent("keydown", { key: "Tab", shiftKey: true, bubbles: true }));
    next.focus();
    expect(document.activeElement).toBe(next);
    expect(tw.out().below).toBeGreaterThan(0);
    // and a click on the gap before the first file shown, then Tab to it: there too, not to the list's first
    document.activeElement.blur();
    list.dispatchEvent(new Event("pointerdown", { bubbles: true }));
    document.dispatchEvent(new KeyboardEvent("keydown", { key: "Tab", bubbles: true }));
    const firstShown = list.querySelector('[data-page-id="13"] .wlx-tile-link');
    firstShown.focus();
    expect(document.activeElement).toBe(firstShown);
    expect(tw.out().above).toBe(3);
});

test("focus with no relatedTarget is corrected only where Tab from outside the list lands, the first file shown", () => {
    const { list } = page(range(1, 40));
    const { tw, scroll } = windowOver(list, { first: 1, count: 40 });
    scroll(600);
    // no click in the list (the focus from the page's start or the browser's own bar), on a file in the middle: left
    document.activeElement.blur();
    document.body.dispatchEvent(new Event("pointerdown", { bubbles: true }));
    document.dispatchEvent(new KeyboardEvent("keydown", { key: "Tab", bubbles: true }));
    const middle = list.querySelector('[data-page-id="21"] .wlx-tile-link');
    middle.focus();
    expect(document.activeElement).toBe(middle);
    expect(tw.out().above).toBe(3);
    // on the first file shown (13): the list's first file
    middle.blur();
    document.dispatchEvent(new KeyboardEvent("keydown", { key: "Tab", bubbles: true }));
    list.querySelector('[data-page-id="13"] .wlx-tile-link').focus();
    expect(document.activeElement).toBe(list.querySelector('[data-page-id="1"] .wlx-tile-link'));
    expect(tw.out().above).toBe(0);
});

test("a thumbnail that failed off the page is marked as its row comes back (gallery-tiles.js missed its error)", () => {
    const { list } = page(range(1, 40));
    const { scroll, win } = windowOver(list, { first: 1, count: 40 });
    win.wlxGalleryTiles = { markFailed: jest.fn() };
    scroll(600);
    // rows 1 to 3 out above; rows 7 and 8 brought back below on the way
    const marked = () => win.wlxGalleryTiles.markFailed.mock.calls.map(([el]) => el.dataset.pageId);
    expect(marked()).toEqual(expect.arrayContaining(range(21, 32).map(String)));
    win.wlxGalleryTiles.markFailed.mockClear();
    scroll(0);
    expect(marked()).toEqual(expect.arrayContaining(range(1, 12).map(String)));
    expect(marked()).not.toContain("13");
});

test("on a change of width, every row back and the window taken again, the file at the window's top kept there", () => {
    const { list, setWidth } = page(range(1, 40));
    const { tw, scroll, win, frame } = windowOver(list, { first: 1, count: 40 });
    scroll(600);
    // file 17 at the window's top (row 5 at 420)
    scroll(420);
    expect(docTop(list, "17", 420)).toBe(4 * PITCH);
    // two tiles a row: file 17 now on row 9, at 840
    setWidth(200);
    tw.update();
    frame();
    expect(win.scrollTo).toHaveBeenLastCalledWith({ top: 8 * PITCH, left: 0, behavior: "instant" });
    expect(list.querySelector('[data-page-id="17"]').getBoundingClientRect().top).toBe(0);
    expect(tw.tiles()).toHaveLength(40);
    expect(docTop(list, "17", win.scrollY)).toBe(8 * PITCH);
});

test("a file kept at a change of width stays the one kept while its row is at the top, though not its row's first", () => {
    const { list, setWidth } = page(range(1, 40));
    const { tw, scroll, win, frame } = windowOver(list, { first: 1, count: 40 });
    scroll(600);
    scroll(420);
    // three tiles a row: file 17 after file 16 on row 6, at 525
    setWidth(300);
    tw.update();
    frame();
    expect(win.scrollTo).toHaveBeenLastCalledWith({ top: 5 * PITCH, left: 0, behavior: "instant" });
    // four again: file 17 first on row 5, at 420 (not file 16, the first of the row before, on row 4)
    setWidth(400);
    tw.update();
    frame();
    expect(win.scrollTo).toHaveBeenLastCalledWith({ top: 4 * PITCH, left: 0, behavior: "instant" });
    expect(list.querySelector('[data-page-id="17"]').getBoundingClientRect().top).toBe(0);
});

test("leaves a list without data-window as it is: no spacer, no roles", () => {
    const { list } = page(range(1, 40), { windowed: false });
    const w = fakeWindow();
    scrollOf = () => w.win.scrollY;
    loader.start(w.win);
    w.scroll(600);
    expect(list.querySelector(".wlx-tile-spacer")).toBeNull();
    expect(list.hasAttribute("role")).toBe(false);
    expect(list.querySelector("[aria-posinset]")).toBeNull();
    expect(shownIds(list)).toHaveLength(40);
});

// the loader driving the window

const response = (body) => ({
    ok: true,
    status: 200,
    headers: { get: (name) => ({ "content-type": "text/html", "x-wlx-chunk": "1" })[name.toLowerCase()] || null },
    text: () => Promise.resolve(body),
});
const section = (ids, next, earlier) =>
    '<section class="wlx-tile-batch"' +
    (next ? ` data-next-url="/p/${next}" data-next-chunk="/tiles/${next}"` : "") +
    (earlier ? ` data-earlier-url="/p/${earlier}" data-earlier-chunk="/tiles/${earlier}"` : "") +
    ">" + ids.map(tile).join("") + "</section>";

/** The loader over the page, with the window when the page asks for it. */
function loaderOver(answers) {
    const w = fakeWindow(answers);
    scrollOf = () => w.win.scrollY;
    const l = loader.start(w.win);
    w.frame();
    return { l, ...w };
}

test("counts the tiles taken out in the pager's range, and a file of them is not added twice", async () => {
    const { list } = page(range(1, 40));
    const { l, scroll } = loaderOver([response(section([5, 41, 42], 3))]);
    expect(shownIds(list)).toHaveLength(12);
    // the rows above off the page too (file 5 among them), the rows below brought back by the batch
    scroll(600);
    expect(list.querySelector('[data-page-id="5"]')).toBeNull();
    await l.load(false);
    // file 5 (on the page) not again; 41 and 42 after file 40, the rows below brought back first
    const ids = [...document.querySelectorAll(".wlx-tile")].map((t) => t.dataset.pageId);
    expect(ids).toEqual(range(13, 42).map(String));
    expect(document.querySelector(".pager-range").textContent).toBe("1–42");
    expect(list.lastElementChild.classList.contains("wlx-tile-spacer")).toBe(true);
    expect(list.querySelector('[data-page-id="42"]').getAttribute("aria-posinset")).toBe("42");
});

test("a file taken out is not added twice either, above the window or below it", async () => {
    const { list } = page(range(1, 40));
    const { l, scroll } = loaderOver([response(section([1, 40, 41], 3))]);
    scroll(600);
    // file 1 off the page above, file 40 below
    expect(list.querySelector('[data-page-id="1"]')).toBeNull();
    expect(list.querySelector('[data-page-id="40"]')).toBeNull();
    await l.load(false);
    expect(list.querySelectorAll('[data-page-id="1"], [data-page-id="40"]')).toHaveLength(1);
    expect(list.querySelector('[data-page-id="41"]').previousElementSibling.dataset.pageId).toBe("40");
    expect(document.querySelector(".pager-range").textContent).toBe("1–41");
});

test("stops at the cap counting the tiles taken out", async () => {
    page(range(1, 40), { cap: 44 });
    const { l, win, scroll } = loaderOver([response(section(range(41, 44), 3)), response(section([45], 4))]);
    // the rows above off the page: 28 of the 44 on it after the batch
    scroll(600);
    await l.load(false);
    expect(document.querySelector("a.wlx-tile-next").textContent).toBe("Continue");
    await l.load(false);
    expect(win.fetch).toHaveBeenCalledTimes(1);
});

test("adds the earlier files above the list's first file, taken out or not, numbered from the new first", async () => {
    const { list } = page(range(21, 60), { earlier: true, first: 21 });
    const { l, scroll, win } = loaderOver([response(section(range(17, 20), null, null))]);
    scroll(600);
    expect(list.querySelector('[data-page-id="21"]')).toBeNull();
    const topBefore = docTop(list, "33", 600);
    await l.loadEarlier();
    const all = [...list.querySelectorAll(".wlx-tile")].map((t) => t.dataset.pageId);
    expect(all.slice(0, 6)).toEqual(["17", "18", "19", "20", "21", "22"]);
    expect(list.querySelector('[data-page-id="17"]').getAttribute("aria-posinset")).toBe("17");
    expect(list.querySelector('[data-page-id="21"]').getAttribute("aria-posinset")).toBe("21");
    // a row added above: the file that was at the window's top kept there, the window scrolled by one row
    expect(docTop(list, "33", win.scrollY)).toBe(topBefore + PITCH);
    expect(list.firstElementChild.classList.contains("wlx-tile-spacer")).toBe(true);
});

test("over the cap after the earlier files, drops the farthest batch, though its rows were off the page", async () => {
    // the page's 40 files (21–60) and a batch below (61–64), off the page; 8 earlier files go over the cap of 46
    const { list } = page(range(21, 60), { earlier: true, first: 21, cap: 46 });
    const { l, frame } = loaderOver([
        response(section(range(61, 64), 3)),
        response(section(range(13, 20), null, null)),
    ]);
    await l.load(false);
    frame();
    expect(list.querySelector('[data-page-id="64"]')).toBeNull();
    await l.loadEarlier();
    // every row on the page till the next frame
    const all = [...list.querySelectorAll(".wlx-tile")].map((t) => t.dataset.pageId);
    // the batch 61–64 dropped from the list (not only from the page), the page's batch kept
    expect(all).toEqual(range(13, 60).map(String));
    const next = document.querySelector("a.wlx-tile-next");
    expect(next.textContent).toBe("Continue");
    // on to the batch dropped, the page's next one
    expect(next.getAttribute("data-chunk")).toBe("/tiles/2");
    expect(document.querySelector(".pager-range").textContent).toBe("13–60");
    frame();
    // and the window over the rest: rows far below taken out again
    expect(list.querySelector('[data-page-id="60"]')).toBeNull();
});
