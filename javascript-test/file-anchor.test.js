"use strict";

// file-anchor.js: a list's page opened at #file-<pageId> (Back or Esc from the large view)
// scrolls to the file's element only when it is not wholly in view, and marks it last viewed
// (the own-gallery plan §3.7, Q26): by a link, Back or Esc ('navigate'), by Back/Forward only where the page set
// history.scrollRestoration = 'manual', never on a reload.

const anchor = require("../public/javascripts/file-anchor");

/** A window over jsdom's document: the element's box, the window's size, how it was opened. */
function fakeWindow(hash, rect, opts) {
    opts = opts || {};
    const doc = opts.doc || document;
    doc.querySelectorAll("[data-file-anchor]").forEach((el) => {
        el.getBoundingClientRect = () => rect;
        el.scrollIntoView = jest.fn();
    });
    return {
        document: doc,
        location: { hash },
        innerHeight: 900,
        innerWidth: 1366,
        scrollY: 0,
        history: {
            scrollRestoration: opts.restoration || "auto",
            state: opts.state === undefined ? null : opts.state,
            replaceState(state) { this.state = state; },
        },
        getComputedStyle: () => ({ scrollMarginTop: opts.margin || "0px" }),
        performance: { getEntriesByType: () => [{ type: opts.type || "navigate" }] },
        addEventListener: opts.addEventListener || (() => {}),
    };
}

beforeEach(() => {
    document.body.innerHTML = '<ul><li id="7" data-file-anchor="7">a</li><li data-file-anchor="8">b</li></ul>';
});

test("finds the fragment's file by data-file-anchor, not by a #<pageId> id", () => {
    expect(anchor.target(document, "#file-8").textContent).toBe("b");
    expect(anchor.target(document, "#7")).toBeNull();
    expect(anchor.target(document, "#file-9")).toBeNull();
    expect(anchor.target(document, "#comments")).toBeNull();
    expect(anchor.target(document, "")).toBeNull();
});

test("finds a rating view's cut divider by #cut (the round form's ratings link)", () => {
    document.body.innerHTML = '<ul><li data-file-anchor="7">a</li><li data-file-anchor="cut">Cut</li></ul>';
    expect(anchor.target(document, "#cut").textContent).toBe("Cut");
    expect(anchor.target(document, "#cuts")).toBeNull();
    expect(anchor.target(document, "#file-cut")).toBeNull();
});

test("leaves the page at its top when the file is wholly in view", () => {
    const win = fakeWindow("#file-7", { top: 120, bottom: 300, left: 10, right: 200 });
    expect(anchor.reveal(win)).toBe(false);
    expect(document.getElementById("7").scrollIntoView).not.toHaveBeenCalled();
});

test("scrolls a file below the window, or cut by its edge, to the middle, at once (not the root's smooth scroll)", () => {
    let win = fakeWindow("#file-7", { top: 1500, bottom: 1700, left: 10, right: 200 });
    expect(anchor.reveal(win)).toBe(true);
    expect(document.getElementById("7").scrollIntoView).toHaveBeenCalledWith({ block: "center", behavior: "instant" });
    win = fakeWindow("#file-7", { top: 800, bottom: 1000, left: 10, right: 200 });
    expect(anchor.reveal(win)).toBe(true);
});

test("counts the room kept above the file (scroll-margin-top) as out of view", () => {
    const rect = { top: 20, bottom: 200, left: 10, right: 200 };
    expect(anchor.inView(fakeWindow("#file-7", rect), document.getElementById("7"))).toBe(true);
    expect(anchor.inView(fakeWindow("#file-7", rect, { margin: "56px" }), document.getElementById("7"))).toBe(false);
});

test("does nothing on a reload, nor on Back/Forward where the browser restores the position", () => {
    for (const [type, restoration] of [["reload", "auto"], ["reload", "manual"], ["back_forward", "auto"], ["prerender", "manual"]]) {
        const win = fakeWindow("#file-7", { top: 1500, bottom: 1700, left: 10, right: 200 }, { type, restoration });
        expect(anchor.reveal(win)).toBe(false);
        expect(document.getElementById("7").scrollIntoView).not.toHaveBeenCalled();
        expect(document.querySelector(".wlx-last-viewed")).toBeNull();
    }
});

test("scrolls on Back/Forward where the page restores its own position (scrollRestoration = 'manual'), to the file opened", () => {
    const win = fakeWindow("#file-7", { top: 1500, bottom: 1700, left: 10, right: 200 },
        { type: "back_forward", restoration: "manual", state: { wlxOpened: "7" } });
    expect(anchor.reveal(win)).toBe(true);
    expect(document.getElementById("7").scrollIntoView).toHaveBeenCalledWith({ block: "center", behavior: "instant" });
    expect(document.getElementById("7").classList).toContain("wlx-last-viewed");
});

test("Back/Forward where the page put back its place to a fragment of a file not opened from the entry: nothing", () => {
    for (const state of [{ wlxScrollY: 640 }, { wlxScrollY: 0, wlxOpened: "8" }]) {
        const win = fakeWindow("#file-7", { top: 1500, bottom: 1700, left: 10, right: 200 },
            { type: "back_forward", restoration: "manual", state });
        expect(anchor.reveal(win)).toBe(false);
        expect(document.getElementById("7").scrollIntoView).not.toHaveBeenCalled();
        expect(document.querySelector(".wlx-last-viewed")).toBeNull();
    }
    // Continuous's address at the file at the top (#top-) names nothing; its #file- after the /pageid/ redirect (no
    // state kept) is the file opened, marked
    const top = fakeWindow("#top-7", { top: 1500, bottom: 1700, left: 10, right: 200 },
        { type: "back_forward", restoration: "manual" });
    expect(anchor.reveal(top)).toBe(false);
    expect(document.querySelector(".wlx-last-viewed")).toBeNull();
    const opened = fakeWindow("#file-7", { top: 1500, bottom: 1700, left: 10, right: 200 },
        { type: "back_forward", restoration: "manual" });
    expect(anchor.reveal(opened)).toBe(true);
    expect(document.getElementById("7").classList).toContain("wlx-last-viewed");
    // nor the cut, whose place the page puts back
    document.body.innerHTML = '<div data-file-anchor="cut">cut</div>';
    const cut = fakeWindow("#cut", { top: 1500, bottom: 1700, left: 10, right: 200 },
        { type: "back_forward", restoration: "manual", state: { wlxOpened: "cut" } });
    expect(anchor.reveal(cut)).toBe(false);
});

test("Back/Forward where the page put back its scroll position (Pages): the file opened marked where it is", () => {
    tiles(document);
    const link = tile(103).querySelector(".wlx-tile-link");
    link.focus = jest.fn();
    // out of view: marked, not scrolled to, the focus not taken there
    const away = fakeWindow("#file-103", { top: 1500, bottom: 1700, left: 10, right: 200 },
        { type: "back_forward", restoration: "manual", state: { wlxOpened: "103", wlxScrollY: 0 } });
    expect(anchor.reveal(away)).toBe(false);
    expect(tile(103).classList).toContain("wlx-last-viewed");
    expect(tile(103).scrollIntoView).not.toHaveBeenCalled();
    expect(link.focus).not.toHaveBeenCalled();
    // in view: its link takes the focus
    anchor.unmark(document);
    const here = fakeWindow("#file-103", { top: 120, bottom: 300, left: 10, right: 200 },
        { type: "back_forward", restoration: "manual", state: { wlxOpened: "103", wlxScrollY: 900 } });
    anchor.reveal(here);
    expect(link.focus).toHaveBeenCalledWith({ preventScroll: true });
});

test("records the file a link opened the page at, and a click's, in the history entry's state, beside its other keys", () => {
    const win = fakeWindow("#file-7", { top: 120, bottom: 300, left: 10, right: 200 }, { state: { wlxScrollY: 40 } });
    anchor.reveal(win);
    expect(win.history.state).toEqual({ wlxScrollY: 40, wlxOpened: "7" });
    tiles(document);
    window.history.replaceState({ other: 1 }, "");
    anchor.opened(document, { target: tile(102).querySelector(".wlx-tile-link img") });
    expect(window.history.state).toEqual({ other: 1, wlxOpened: "102" });
    // a link that opens no large view records nothing
    anchor.opened(document, { target: tile(101).querySelector('a.wlx-chip[href*="region"]') });
    expect(window.history.state.wlxOpened).toBe("102");
});

test("a file taller than the window: in view with its top in the upper half, else scrolled to its top", () => {
    const el = () => document.getElementById("7");
    // 1200 px tall in a 900 px window, its top just below the navbar: left as it is
    let win = fakeWindow("#file-7", { top: 120, bottom: 1320, height: 1200, left: 10, right: 200 });
    expect(anchor.tall(win, el())).toBe(true);
    expect(anchor.reveal(win)).toBe(false);
    // further down: to its top, its title never above the window
    win = fakeWindow("#file-7", { top: 2000, bottom: 3200, height: 1200, left: 10, right: 200 });
    expect(anchor.reveal(win)).toBe(true);
    expect(el().scrollIntoView).toHaveBeenCalledWith({ block: "start", behavior: "instant" });
    // its top above the window (scrolled past)
    win = fakeWindow("#file-7", { top: -300, bottom: 900, height: 1200, left: 10, right: 200 });
    expect(anchor.reveal(win)).toBe(true);
    // the room kept above counts: 850 px tall with 56 px kept is taller than the window's 844
    win = fakeWindow("#file-7", { top: 100, bottom: 950, height: 850, left: 10, right: 200 }, { margin: "56px" });
    expect(anchor.tall(win, el())).toBe(true);
});

test("checks again once the page has loaded, unless the user has scrolled", () => {
    const listeners = {};
    const make = (scrollY) => {
        const win = fakeWindow("#file-7", { top: 120, bottom: 300, height: 180, left: 10, right: 200 });
        win.scrollY = scrollY;
        win.addEventListener = (type, f) => { listeners[type] = f; };
        return win;
    };
    // parsed: in view, no scroll
    let win = make(0);
    anchor.start(win);
    expect(document.getElementById("7").scrollIntoView).not.toHaveBeenCalled();
    // the images loaded and pushed the file below the window: scrolled to it
    document.getElementById("7").getBoundingClientRect = () => ({ top: 1500, bottom: 1680, height: 180, left: 10, right: 200 });
    listeners.load();
    expect(document.getElementById("7").scrollIntoView).toHaveBeenCalledWith({ block: "center", behavior: "instant" });
    // the same, but the user scrolled meanwhile: left where they are
    win = make(0);
    anchor.start(win);
    document.getElementById("7").getBoundingClientRect = () => ({ top: 1500, bottom: 1680, height: 180, left: 10, right: 200 });
    win.scrollY = 400;
    listeners.load();
    expect(document.getElementById("7").scrollIntoView).not.toHaveBeenCalled();
});

test("does nothing without a matching file", () => {
    document.body.innerHTML = "<div></div>";
    expect(anchor.reveal(fakeWindow("#file-7", null))).toBe(false);
});

// --- the last-viewed mark ---

/** A list of three tiles as snippets/galleryTile draws them, in a list that names the label (data-last-viewed-text),
  * and the cut divider. */
function tiles(doc, text) {
    doc.body.innerHTML =
        '<div class="wlx-tiles"' + (text === undefined ? ' data-last-viewed-text="Last viewed"' : text) + ">" +
        [101, 102, 103].map((id) =>
            '<div class="wlx-tile" data-page-id="' + id + '" data-file-anchor="' + id + '">' +
            '<a class="wlx-tile-link" href="/large/round/5/user/9/pageid/' + id + '"><img alt="File ' + id + '"></a>' +
            '<div class="wlx-tile-foot"><a class="wlx-chip wlx-chip-comments" href="/large/round/5/user/9/pageid/' + id +
            '#comments">2</a><a class="wlx-chip" href="/gallery/round/5/user/9/page/1?region=07">07</a></div></div>'
        ).join("") +
        '<div class="wlx-cut-divider" data-file-anchor="cut">Cut</div></div>';
}

const tile = (id, doc) => (doc || document).querySelector('[data-file-anchor="' + id + '"]');
const label = (doc) => (doc || document).getElementById("wlx-last-viewed-label");

test("marks the fragment's tile: its class, the list's label in its corner, hidden, describing its link", () => {
    tiles(document);
    const link = tile(102).querySelector(".wlx-tile-link");
    link.focus = jest.fn();
    expect(anchor.reveal(fakeWindow("#file-102", { top: 120, bottom: 300, left: 10, right: 200 }))).toBe(false);
    expect(document.querySelectorAll(".wlx-last-viewed")).toHaveLength(1);
    expect(tile(102).classList).toContain("wlx-last-viewed");
    expect(tile(102).firstChild).toBe(label());
    expect(label().textContent).toBe("Last viewed");
    expect(label().getAttribute("aria-hidden")).toBe("true");
    expect(link.getAttribute("aria-describedby")).toBe("wlx-last-viewed-label");
    // the focus to its link, without a scroll of its own (the tile in view: none at all)
    expect(link.focus).toHaveBeenCalledWith({ preventScroll: true });
    expect(tile(102).scrollIntoView).not.toHaveBeenCalled();
});

test("marks a tile out of view after scrolling to it, and marks it once (the check at the load)", () => {
    tiles(document);
    const link = tile(103).querySelector(".wlx-tile-link");
    link.focus = jest.fn();
    const win = fakeWindow("#file-103", { top: 1500, bottom: 1700, left: 10, right: 200 });
    expect(anchor.reveal(win)).toBe(true);
    expect(anchor.reveal(win)).toBe(true);
    expect(document.querySelectorAll("#wlx-last-viewed-label")).toHaveLength(1);
    expect(link.focus).toHaveBeenCalledTimes(1);
});

test("keeps a link's own description beside the label's, and gives it back when the mark moves", () => {
    tiles(document);
    tile(101).querySelector(".wlx-tile-link").setAttribute("aria-describedby", "title-101");
    anchor.mark(document, tile(101));
    expect(tile(101).querySelector(".wlx-tile-link").getAttribute("aria-describedby")).toBe("title-101 wlx-last-viewed-label");
    anchor.mark(document, tile(102));
    expect(tile(101).querySelector(".wlx-tile-link").getAttribute("aria-describedby")).toBe("title-101");
    expect(tile(101).classList).not.toContain("wlx-last-viewed");
    expect(tile(102).querySelector(".wlx-tile-link").getAttribute("aria-describedby")).toBe("wlx-last-viewed-label");
    expect(document.querySelectorAll("#wlx-last-viewed-label")).toHaveLength(1);
});

test("takes the mark off a tile the windowing trial took off the page, when the mark moves; put back, it is unmarked", () => {
    tiles(document);
    tile(101).querySelector(".wlx-tile-link").setAttribute("aria-describedby", "title-101");
    anchor.mark(document, tile(101));
    // tile-window.js takes its row out (kept, detached), and another file's link is clicked
    const out = tile(101);
    const next = out.nextSibling;
    out.remove();
    anchor.mark(document, tile(102));
    expect(out.classList).not.toContain("wlx-last-viewed");
    expect(out.querySelector(".wlx-last-viewed-label")).toBeNull();
    expect(out.querySelector(".wlx-tile-link").getAttribute("aria-describedby")).toBe("title-101");
    next.parentNode.insertBefore(out, next);
    expect(document.querySelectorAll(".wlx-last-viewed")).toHaveLength(1);
    expect(document.querySelectorAll(".wlx-last-viewed-label")).toHaveLength(1);
});

test("leaves the focus where something else already has it", () => {
    tiles(document);
    const other = document.createElement("button");
    document.body.appendChild(other);
    other.focus();
    const link = tile(102).querySelector(".wlx-tile-link");
    link.focus = jest.fn();
    anchor.reveal(fakeWindow("#file-102", { top: 120, bottom: 300, left: 10, right: 200 }));
    expect(tile(102).classList).toContain("wlx-last-viewed");
    expect(link.focus).not.toHaveBeenCalled();
});

test("focuses the comments report row's title link, not its thumbnail's, out of the tab order", () => {
    document.body.innerHTML =
        '<div class="wlx-comments-report" data-last-viewed-text="Last viewed">' +
        '<article class="wlx-comments-row" data-page-id="7" data-file-anchor="7">' +
        '<a class="wlx-comments-thumb" href="/large/7" tabindex="-1" aria-hidden="true"><img alt=""></a>' +
        '<div class="wlx-comments-main"><h2><a href="/large/7">File 7</a></h2></div></article></div>';
    const title = document.querySelector("h2 a");
    title.focus = jest.fn();
    anchor.reveal(fakeWindow("#file-7", { top: 120, bottom: 300, left: 10, right: 200 }));
    expect(title.focus).toHaveBeenCalledWith({ preventScroll: true });
    expect(title.getAttribute("aria-describedby")).toBe("wlx-last-viewed-label");
    expect(document.querySelector(".wlx-comments-thumb").hasAttribute("aria-describedby")).toBe(false);
});

test("sets the label as text, never as markup, and only the outline where the list names no label", () => {
    tiles(document, ' data-last-viewed-text="<img src=x onerror=alert(1)>"');
    anchor.mark(document, tile(101));
    expect(label().textContent).toBe("<img src=x onerror=alert(1)>");
    expect(label().children).toHaveLength(0);
    tiles(document, "");
    anchor.mark(document, tile(101));
    expect(tile(101).classList).toContain("wlx-last-viewed");
    expect(label()).toBeNull();
    expect(tile(101).querySelector(".wlx-tile-link").hasAttribute("aria-describedby")).toBe(false);
});

test("never marks the cut divider", () => {
    tiles(document);
    const win = fakeWindow("#cut", { top: 1500, bottom: 1700, left: 10, right: 200 });
    expect(anchor.reveal(win)).toBe(true);
    expect(tile("cut").scrollIntoView).toHaveBeenCalled();
    expect(document.querySelector(".wlx-last-viewed")).toBeNull();
    expect(label()).toBeNull();
});

test("a missing file, or a malformed fragment, marks and scrolls nothing", () => {
    tiles(document);
    for (const hash of ["#file-104", "#file-", "#file-10x", '#file-101"]', "#file-101 ", "#file-1234567890123456789",
        "#FILE-101", "#101", "#file-101#cut", "#file-%31%30%31"]) {
        expect(anchor.reveal(fakeWindow(hash, { top: 1500, bottom: 1700, left: 10, right: 200 }))).toBe(false);
        [101, 102, 103].forEach((id) => expect(tile(id).scrollIntoView).not.toHaveBeenCalled());
        expect(document.querySelector(".wlx-last-viewed")).toBeNull();
    }
});

test("a click on another file's link to its large view moves the mark there; its other links don't", () => {
    tiles(document);
    anchor.mark(document, tile(101));
    const click = (el) => anchor.opened(document, { target: el });
    click(tile(102).querySelector('a.wlx-chip[href*="region"]'));
    expect(tile(101).classList).toContain("wlx-last-viewed");
    click(tile(102).querySelector(".wlx-tile-link img"));
    expect(tile(102).classList).toContain("wlx-last-viewed");
    expect(tile(101).classList).not.toContain("wlx-last-viewed");
    click(tile(103).querySelector(".wlx-chip-comments"));
    expect(tile(103).classList).toContain("wlx-last-viewed");
    expect(document.querySelectorAll(".wlx-last-viewed")).toHaveLength(1);
    click(tile("cut"));
    expect(tile(103).classList).toContain("wlx-last-viewed");
});

test("start: the clicks of the page's links, the left and the middle button", () => {
    const doc = document.implementation.createHTMLDocument("list");
    tiles(doc);
    anchor.start(fakeWindow("", null, { doc }));
    tile(102, doc).querySelector(".wlx-tile-link").dispatchEvent(new MouseEvent("auxclick", { bubbles: true, button: 1 }));
    expect(tile(102, doc).classList).toContain("wlx-last-viewed");
    tile(101, doc).querySelector(".wlx-tile-link").dispatchEvent(new MouseEvent("click", { bubbles: true }));
    expect(tile(101, doc).classList).toContain("wlx-last-viewed");
    expect(doc.querySelectorAll(".wlx-last-viewed")).toHaveLength(1);
});

test("start: a right-click (an auxclick of button 2, to copy the link) opens nothing and leaves the mark where it is", () => {
    const doc = document.implementation.createHTMLDocument("list");
    tiles(doc);
    anchor.start(fakeWindow("", null, { doc }));
    anchor.mark(doc, tile(101, doc));
    tile(102, doc).querySelector(".wlx-tile-link").dispatchEvent(new MouseEvent("auxclick", { bubbles: true, button: 2 }));
    expect(tile(101, doc).classList).toContain("wlx-last-viewed");
    expect(tile(102, doc).classList).not.toContain("wlx-last-viewed");
});

test("a file shown late (wlx-files-added): marked and scrolled to, the focus left alone once the user pressed a key or the pointer", () => {
    for (const type of ["keydown", "pointerdown"]) {
        const doc = document.implementation.createHTMLDocument("list");
        tiles(doc);
        const win = fakeWindow("#file-250", { top: 120, bottom: 300, left: 10, right: 200 }, { doc });
        anchor.start(win);
        doc.body.dispatchEvent(new Event(type, { bubbles: true }));
        const el = doc.createElement("div");
        el.className = "wlx-tile";
        el.setAttribute("data-file-anchor", "250");
        el.innerHTML = '<a class="wlx-tile-link" href="/large/250"></a>';
        el.getBoundingClientRect = () => ({ top: 2500, bottom: 2700, left: 10, right: 200 });
        el.scrollIntoView = jest.fn();
        doc.querySelector(".wlx-tiles").appendChild(el);
        const link = el.querySelector("a");
        link.focus = jest.fn();
        doc.dispatchEvent(new Event(anchor.ADDED));
        expect(el.classList).toContain("wlx-last-viewed");
        expect(el.scrollIntoView).toHaveBeenCalledTimes(1);
        expect(link.focus).not.toHaveBeenCalled();
    }
});

test("a file not yet on the page: scrolled to and marked once a script has added it, unless the user scrolled first", () => {
    const added = (doc) => doc.dispatchEvent(new Event(anchor.ADDED));
    const later = (doc) => {
        const el = doc.createElement("div");
        el.className = "wlx-tile";
        el.setAttribute("data-file-anchor", "250");
        el.innerHTML = '<a class="wlx-tile-link" href="/large/250"></a>';
        el.getBoundingClientRect = () => ({ top: 2500, bottom: 2700, left: 10, right: 200 });
        el.scrollIntoView = jest.fn();
        el.querySelector("a").focus = jest.fn();
        doc.querySelector(".wlx-tiles").appendChild(el);
        return el;
    };
    // added while the user hasn't scrolled: scrolled to and marked, once
    let doc = document.implementation.createHTMLDocument("list");
    tiles(doc);
    let win = fakeWindow("#file-250", { top: 120, bottom: 300, left: 10, right: 200 }, { doc });
    anchor.start(win);
    added(doc);
    let el = later(doc);
    added(doc);
    expect(el.scrollIntoView).toHaveBeenCalledTimes(1);
    expect(el.classList).toContain("wlx-last-viewed");
    // nothing pressed on the page meanwhile: the focus to its link
    expect(el.querySelector("a").focus).toHaveBeenCalledWith({ preventScroll: true });
    added(doc);
    expect(el.scrollIntoView).toHaveBeenCalledTimes(1);
    // the user scrolled before it came: left alone
    doc = document.implementation.createHTMLDocument("list");
    tiles(doc);
    win = fakeWindow("#file-250", { top: 120, bottom: 300, left: 10, right: 200 }, { doc });
    anchor.start(win);
    win.scrollY = 300;
    added(doc);
    win.scrollY = 0;
    el = later(doc);
    added(doc);
    expect(el.scrollIntoView).not.toHaveBeenCalled();
    expect(el.classList).not.toContain("wlx-last-viewed");
    // on a reload: never waited for
    doc = document.implementation.createHTMLDocument("list");
    tiles(doc);
    win = fakeWindow("#file-250", { top: 120, bottom: 300, left: 10, right: 200 }, { doc, type: "reload" });
    anchor.start(win);
    el = later(doc);
    added(doc);
    expect(el.scrollIntoView).not.toHaveBeenCalled();
});
