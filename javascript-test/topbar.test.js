/**
 * @jest-environment jsdom
 */
"use strict";

// topbar.js: the sticky top bar's script only keeps --wlx-topbar-height (the root's
// scroll-padding-top, main.css) at the bar's height, on a page that opts in.

const topbar = require("../public/javascripts/topbar");

function setUp(bodyClass, height) {
    document.documentElement.removeAttribute("style");
    document.body.className = bodyClass;
    document.body.innerHTML = '<nav class="navbar"></nav><main></main>';
    const bar = document.querySelector("nav");
    Object.defineProperty(bar, "offsetHeight", { configurable: true, writable: true, value: height });
    return bar;
}

const prop = () => document.documentElement.style.getPropertyValue("--wlx-topbar-height");

test("finds the navbar only on a page that opts in", () => {
    const bar = setUp("wlx-topbar-sticky", 50);
    expect(topbar.find(document)).toBe(bar);
    setUp("gallery", 50);
    expect(topbar.find(document)).toBeNull();
    document.body.innerHTML = "<main></main>";
    document.body.className = "wlx-topbar-sticky";
    expect(topbar.find(document)).toBeNull();
});

test("sets --wlx-topbar-height to the bar's height", () => {
    const bar = setUp("wlx-topbar-sticky", 50);
    expect(topbar.measure(document, bar)).toBe(50);
    expect(prop()).toBe("50px");
});

test("start measures now and again on a resize or when the bar's size changes", () => {
    const bar = setUp("wlx-topbar-sticky", 50);
    const listeners = {};
    let observe;
    const win = {
        document,
        addEventListener: (type, fn) => { listeners[type] = fn; },
        ResizeObserver: function (fn) { observe = fn; this.observe = jest.fn(); },
    };
    expect(topbar.start(win)).toBe(bar);
    expect(prop()).toBe("50px");
    bar.offsetHeight = 205;
    listeners.resize();
    expect(prop()).toBe("205px");
    bar.offsetHeight = 60;
    observe();
    expect(prop()).toBe("60px");
});

test("start does nothing on a page that doesn't opt in", () => {
    setUp("gallery", 50);
    expect(topbar.start({ document, addEventListener: jest.fn() })).toBeNull();
    expect(prop()).toBe("");
});

// A round's tab with its tools row (round/tools, under the round's tabs: Matching files' place menu and pager; part A
// of docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md, task A3): it sticks under the bar, so the root's
// scroll-padding-top is --wlx-sticky-height, the bar and the row together; --wlx-topbar-height stays the bar's alone
// (the row's top).
function setUpTools(barHeight, toolsHeight) {
    const bar = setUp("wlx-topbar-sticky", barHeight);
    document.body.insertAdjacentHTML("beforeend",
        '<div id="round-frame"><nav class="navbar wlx-round-tools" id="round-tools"></nav></div>');
    const tools = document.querySelector(".wlx-round-tools");
    Object.defineProperty(tools, "offsetHeight", { configurable: true, writable: true, value: toolsHeight });
    return { bar, tools };
}

const sticky = () => document.documentElement.style.getPropertyValue("--wlx-sticky-height");

test("finds a page's tools row only on a page that opts in", () => {
    const { tools } = setUpTools(50, 40);
    expect(topbar.tools(document)).toBe(tools);
    document.body.className = "";
    expect(topbar.tools(document)).toBeNull();
    setUp("wlx-topbar-sticky", 50);
    expect(topbar.tools(document)).toBeNull();
});

test("sets --wlx-sticky-height to the bar's height and the tools row's; --wlx-topbar-height to the bar's", () => {
    const { bar } = setUpTools(50, 40);
    expect(topbar.measure(document, bar)).toBe(50);
    expect(prop()).toBe("50px");
    expect(sticky()).toBe("90px");
});

test("without a tools row --wlx-sticky-height is the bar's height", () => {
    const bar = setUp("wlx-topbar-sticky", 50);
    topbar.measure(document, bar);
    expect(sticky()).toBe("50px");
});

test("start measures again when the tools row's size changes", () => {
    const { bar, tools } = setUpTools(50, 40);
    const observed = [];
    let observe;
    const win = {
        document,
        addEventListener: jest.fn(),
        ResizeObserver: function (fn) { observe = fn; this.observe = (el) => observed.push(el); },
    };
    expect(topbar.start(win)).toBe(bar);
    expect(observed).toEqual([bar, tools]);
    expect(sticky()).toBe("90px");
    tools.offsetHeight = 120; // the row wrapped
    observe();
    expect(sticky()).toBe("170px");
    expect(prop()).toBe("50px");
});
