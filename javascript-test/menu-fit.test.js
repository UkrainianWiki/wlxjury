/**
 * @jest-environment jsdom
 */
"use strict";

// menu-fit.js: an open top-bar menu in a narrow window is moved left (or right) to stay inside it,
// fitted again as it or the window changes size, and put back when it closes; a wide window and
// a menu outside the navbar are left alone.

const menuFit = require("../public/javascripts/menu-fit");

const WIDTH = 390;

/** A fake window over jsdom's document: its media query, resize listeners and ResizeObserver. */
function fakeWindow(narrow) {
    const listeners = {};
    const observed = [];
    function ResizeObserver(callback) {
        this.callback = callback;
        this.disconnected = false;
        observed.push(this);
    }
    ResizeObserver.prototype.observe = function () {};
    ResizeObserver.prototype.disconnect = function () { this.disconnected = true; };
    return {
        document,
        narrow,
        observed,
        matchMedia(query) {
            return { matches: query === menuFit.NARROW && this.narrow };
        },
        addEventListener(type, fn) { listeners[type] = fn; },
        removeEventListener(type, fn) { if (listeners[type] === fn) delete listeners[type]; },
        listening(type) { return typeof listeners[type] === "function"; },
        fire(type) { listeners[type](); },
        ResizeObserver,
    };
}

/** The bar with one menu; `box` gives the menu's position as Bootstrap left it (no transform). */
function setUp(box, inBar = true, bar = { left: 0, right: WIDTH }) {
    const item =
        '<li class="nav-item dropdown"><button id="toggle" class="nav-link dropdown-toggle">Comments</button>' +
        '<ul class="dropdown-menu" id="menu"><li><a class="dropdown-item" href="#">All files</a></li></ul></li>';
    document.body.innerHTML = inBar ? `<nav class="navbar"><ul class="navbar-nav">${item}</ul></nav>` : `<ul>${item}</ul>`;
    Object.defineProperty(document.documentElement, "clientWidth", { configurable: true, value: WIDTH });
    const menu = document.getElementById("menu");
    menu.getBoundingClientRect = () => ({ left: box.left, right: box.right, top: 0, bottom: 100 });
    const nav = document.querySelector("nav");
    if (nav) nav.getBoundingClientRect = () => ({ left: bar.left, right: bar.right, top: 0, bottom: 50 });
    return { toggle: document.getElementById("toggle"), menu };
}

function open(toggle, menu) {
    menu.classList.add("show");
    toggle.dispatchEvent(new Event("shown.bs.dropdown", { bubbles: true }));
}

function close(toggle, menu) {
    menu.classList.remove("show");
    toggle.dispatchEvent(new Event("hidden.bs.dropdown", { bubbles: true }));
}

let removers = [];
function startOn(win) {
    const state = menuFit.start(win);
    removers.push(() => {
        document.removeEventListener("shown.bs.dropdown", state.onShown);
        document.removeEventListener("hidden.bs.dropdown", state.onHidden);
    });
    return state;
}
afterEach(() => {
    removers.forEach((r) => r());
    removers = [];
});

test("the shift keeps a box inside the window with the gutter, the left edge first", () => {
    expect(menuFit.shift(211, 420, WIDTH)).toBe(-38);
    expect(menuFit.shift(8, 300, WIDTH)).toBe(0);
    expect(menuFit.shift(140, 543, WIDTH)).toBe(-132); // 403 px wide: its left edge at the gutter
    expect(menuFit.shift(2, 200, WIDTH)).toBe(6);
    expect(menuFit.shift(100, 382, WIDTH)).toBe(0);
    // within from..to: a bar whose edges are inside the window
    expect(menuFit.shift(181, 390, 360, 0)).toBe(-38);
    expect(menuFit.shift(10, 200, WIDTH, 20)).toBe(18);
});

test("keeps the menu inside the bar too, on a page scrolled sideways (main.css clips the bar)", () => {
    // the page 30 px wider than the window, scrolled to its right: the bar spans -30..360
    const { toggle, menu } = setUp({ left: 181, right: 390 }, true, { left: -30, right: 360 });
    startOn(fakeWindow(true));
    open(toggle, menu);
    expect(menu.style.transform).toBe("translateX(-38px)");
});

test("moves an open menu that ends past the right edge left by as much, and back on close", () => {
    const { toggle, menu } = setUp({ left: 211, right: 420 });
    startOn(fakeWindow(true));
    open(toggle, menu);
    expect(menu.style.transform).toBe("translateX(-38px)");
    close(toggle, menu);
    expect(menu.style.transform).toBe("");
});

test("leaves a menu that fits, a wide window's and one outside the navbar alone", () => {
    let { toggle, menu } = setUp({ left: 8, right: 300 });
    startOn(fakeWindow(true));
    open(toggle, menu);
    expect(menu.style.transform).toBe("");
    removers.forEach((r) => r());
    removers = [];

    ({ toggle, menu } = setUp({ left: 211, right: 420 }));
    startOn(fakeWindow(false));
    open(toggle, menu);
    expect(menu.style.transform).toBe("");
    removers.forEach((r) => r());
    removers = [];

    ({ toggle, menu } = setUp({ left: 211, right: 420 }, false));
    startOn(fakeWindow(true));
    open(toggle, menu);
    expect(menu.style.transform).toBe("");
});

test("fits the menu again when its size changes while open (the region menu fills itself)", () => {
    const box = { left: 100, right: 300 };
    const { toggle, menu } = setUp(box);
    const win = fakeWindow(true);
    startOn(win);
    open(toggle, menu);
    expect(menu.style.transform).toBe("");
    expect(win.observed).toHaveLength(1);
    box.right = 399;
    win.observed[0].callback();
    expect(menu.style.transform).toBe("translateX(-17px)");
    close(toggle, menu);
    expect(win.observed[0].disconnected).toBe(true);
});

test("fits open menus again when the window is resized, and clears the move in a wide one", () => {
    const { toggle, menu } = setUp({ left: 211, right: 420 });
    const win = fakeWindow(true);
    startOn(win);
    open(toggle, menu);
    expect(menu.style.transform).toBe("translateX(-38px)");
    win.narrow = false;
    win.fire("resize");
    expect(menu.style.transform).toBe("");
    win.narrow = true;
    win.fire("resize");
    expect(menu.style.transform).toBe("translateX(-38px)");
});

test("without ResizeObserver or matchMedia it still works or does nothing", () => {
    const { toggle, menu } = setUp({ left: 211, right: 420 });
    const win = fakeWindow(true);
    delete win.ResizeObserver;
    startOn(win);
    open(toggle, menu);
    expect(menu.style.transform).toBe("translateX(-38px)");
    close(toggle, menu);
    removers.forEach((r) => r());
    removers = [];
    const bare = fakeWindow(true);
    delete bare.matchMedia;
    startOn(bare);
    open(toggle, menu);
    expect(menu.style.transform).toBe("");
});

test("finds a toggle's menu among its siblings, none without one", () => {
    const { toggle, menu } = setUp({ left: 0, right: 0 });
    expect(menuFit.menuOf(toggle)).toBe(menu);
    expect(menuFit.menuOf(null)).toBeNull();
    menu.remove();
    expect(menuFit.menuOf(toggle)).toBeNull();
});

// The window's layout width (its clientWidth: without the scrollbar, and without its kept room on a round's tabs,
// scrollbar-gutter) is --wlx-window-width on the root, the menus' width cap in main.css: 100vw counts the scrollbar's
// room in some engines, and a menu capped by it was wider than the window's layout and clipped by its bar
// (round-frame.spec.js, Chromium at 320 px). Set at the start, on a resize, and before an opened menu is fitted.
describe("the window's layout width", () => {
    const prop = () => document.documentElement.style.getPropertyValue("--wlx-window-width");

    test("is set at the start and again on a resize", () => {
        setUp({ left: 20, right: 300 });
        Object.defineProperty(document.documentElement, "clientWidth", { configurable: true, value: 305 });
        const win = fakeWindow(true);
        startOn(win);
        expect(prop()).toBe("305px");
        Object.defineProperty(document.documentElement, "clientWidth", { configurable: true, value: 375 });
        win.fire("resize");
        expect(prop()).toBe("375px");
    });

    test("is the root's own box where clientWidth counts the scrollbar's kept room (Chromium, scrollbar-gutter: stable)", () => {
        // Playwright's Chromium at a 320 px window with the gutter kept: clientWidth 320, the root's box 305
        const { toggle, menu } = setUp({ left: 8, right: 312 }, true, { left: 0, right: 305 });
        Object.defineProperty(document.documentElement, "clientWidth", { configurable: true, value: 320 });
        const root = document.documentElement.getBoundingClientRect;
        document.documentElement.getBoundingClientRect = () => ({ left: 0, right: 305, width: 305, top: 0, bottom: 800 });
        try {
            startOn(fakeWindow(true));
            expect(prop()).toBe("305px");
            open(toggle, menu);
            expect(prop()).toBe("305px");
        } finally {
            document.documentElement.getBoundingClientRect = root;
        }
    });

    test("is measured again when a menu opens", () => {
        const { toggle, menu } = setUp({ left: 20, right: 300 });
        const win = fakeWindow(true);
        startOn(win);
        Object.defineProperty(document.documentElement, "clientWidth", { configurable: true, value: 290 });
        open(toggle, menu);
        expect(prop()).toBe("290px");
    });
});

// A round's tab's tools row (round/tools, a .navbar under the round's header): stuck under the top bar from 576 px
// (main.css caps its menus by the window less both bars), it is lower in the page at the page's top, where an open
// menu could run below the window. There its height is capped by the room under its own top (less a margin), and it
// scrolls inside itself; stuck, main.css's cap stands; closed, nothing stays (CodeRabbit on #358).
describe("a tools row's menu not stuck", () => {
    const HEIGHT = 600;
    function setUpRow(menuTop, rowTop, { sticky = true, topbar = 49 } = {}) {
        document.body.className = sticky ? "wlx-topbar-sticky" : "";
        document.documentElement.style.setProperty("--wlx-topbar-height", topbar + "px");
        document.body.innerHTML =
            '<nav class="navbar wlx-round-tools" id="round-tools"><ul class="navbar-nav"><li class="nav-item dropdown">' +
            '<button id="toggle" class="nav-link dropdown-toggle">Region</button>' +
            '<ul class="dropdown-menu" id="menu"><li><a class="dropdown-item" href="#">All regions</a></li></ul></li></ul></nav>';
        Object.defineProperty(document.documentElement, "clientWidth", { configurable: true, value: 1366 });
        const menu = document.getElementById("menu");
        menu.getBoundingClientRect = () => ({ left: 10, right: 300, top: menuTop, bottom: menuTop + 900 });
        document.getElementById("round-tools").getBoundingClientRect = () => ({ left: 0, right: 1366, top: rowTop, bottom: rowTop + 49 });
        return { toggle: document.getElementById("toggle"), menu };
    }
    const wide = () => Object.assign(fakeWindow(false), { innerHeight: HEIGHT });

    test("at the page's top: its height capped by the room under its top, scrolling inside itself; cleared on close", () => {
        const { toggle, menu } = setUpRow(380, 330);
        startOn(wide());
        open(toggle, menu);
        expect(menu.style.maxHeight).toBe(`${HEIGHT - 380 - 8}px`);
        expect(menu.style.overflowY).toBe("auto");
        close(toggle, menu);
        expect(menu.style.maxHeight).toBe("");
        expect(menu.style.overflowY).toBe("");
    });

    test("stuck under the top bar: main.css's cap stands, nothing set", () => {
        const { toggle, menu } = setUpRow(98, 49);
        startOn(wide());
        open(toggle, menu);
        expect(menu.style.maxHeight).toBe("");
    });

    // N1 of the re-review: a cap only where the room is useful (12rem: about six items), following the page's scroll
    // while the menu is open, and nothing left behind
    const MIN = 12 * 16;

    test("with less room under it than 12rem: no cap of its own, the stylesheet's size, the page scrolls to it", () => {
        const { toggle, menu } = setUpRow(HEIGHT - 60, HEIGHT - 110);
        startOn(wide());
        open(toggle, menu);
        expect(menu.style.maxHeight).toBe("");
        expect(menu.style.overflowY).toBe("");
    });

    test("follows the page's scroll while open: capped once the room is useful, growing with it, dropped once stuck", () => {
        const geometry = { menuTop: HEIGHT - 60, rowTop: HEIGHT - 110 };
        const { toggle, menu } = setUpRow(0, 0);
        menu.getBoundingClientRect = () => ({ left: 10, right: 300, top: geometry.menuTop, bottom: geometry.menuTop + 900 });
        document.getElementById("round-tools").getBoundingClientRect = () =>
            ({ left: 0, right: 1366, top: geometry.rowTop, bottom: geometry.rowTop + 49 });
        const win = wide();
        startOn(win);
        open(toggle, menu);
        expect(menu.style.maxHeight).toBe("");
        expect(win.listening("scroll")).toBe(true);
        // scrolled 300 px: the room under it now useful
        Object.assign(geometry, { menuTop: HEIGHT - 360, rowTop: HEIGHT - 410 });
        win.fire("scroll");
        expect(menu.style.maxHeight).toBe(`${360 - 8}px`);
        expect(menu.style.overflowY).toBe("auto");
        // further: more room, a taller cap
        Object.assign(geometry, { menuTop: 150, rowTop: 100 });
        win.fire("scroll");
        expect(menu.style.maxHeight).toBe(`${HEIGHT - 150 - 8}px`);
        // stuck under the top bar: the stylesheet's cap stands
        Object.assign(geometry, { menuTop: 98, rowTop: 49 });
        win.fire("scroll");
        expect(menu.style.maxHeight).toBe("");
        expect(menu.style.overflowY).toBe("");
        expect(MIN).toBeLessThan(360 - 8);
    });

    test("scrolled up past the window's top (a phone: the row scrolls away): no cap of its own", () => {
        const geometry = { menuTop: 380, rowTop: 330 };
        const { toggle, menu } = setUpRow(0, 0, { sticky: false });
        menu.getBoundingClientRect = () => ({ left: 10, right: 300, top: geometry.menuTop, bottom: geometry.menuTop + 900 });
        document.getElementById("round-tools").getBoundingClientRect = () =>
            ({ left: 0, right: 1366, top: geometry.rowTop, bottom: geometry.rowTop + 49 });
        const win = wide();
        startOn(win);
        open(toggle, menu);
        expect(menu.style.maxHeight).toBe(`${HEIGHT - 380 - 8}px`);
        Object.assign(geometry, { menuTop: -1500, rowTop: -1550 });
        win.fire("scroll");
        expect(menu.style.maxHeight).toBe("");
    });

    test("never taller than the stylesheet's own cap", () => {
        const { toggle, menu } = setUpRow(100, 50, { sticky: false });
        const win = Object.assign(wide(), {
            getComputedStyle: (el) => ({ maxHeight: el === menu && !el.style.maxHeight ? "420px" : "none", fontSize: "16px" })
        });
        startOn(win);
        open(toggle, menu);
        expect(menu.style.maxHeight).toBe("420px");
    });

    test("closed, nothing is left: no cap, no scroll listener", () => {
        const { toggle, menu } = setUpRow(380, 330);
        const win = wide();
        startOn(win);
        open(toggle, menu);
        expect(menu.style.maxHeight).not.toBe("");
        close(toggle, menu);
        expect(menu.style.maxHeight).toBe("");
        expect(menu.style.overflowY).toBe("");
        expect(win.listening("scroll")).toBe(false);
    });

    test("a top bar's own menu is left as it was", () => {
        const { toggle, menu } = setUp({ left: 8, right: 300 });
        menu.getBoundingClientRect = () => ({ left: 8, right: 300, top: 400, bottom: 1300 });
        startOn(Object.assign(fakeWindow(false), { innerHeight: HEIGHT }));
        open(toggle, menu);
        expect(menu.style.maxHeight).toBe("");
    });
});
