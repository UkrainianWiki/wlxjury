"use strict";

// The round's menu (round/menu.scala.html) under the app's stylesheets: the current tab is told by its underline and
// aria-current (and, while the round is set up, its filled number), never by a bolder weight, which would widen it
// and move the tabs after it from tab to tab. Its marks in forced colours and in print, media that jsdom doesn't
// apply, are browser tests (browser-test/tests/round-frame.spec.js).

const fs = require("fs");
const path = require("path");

const sheets = ["main.css", "theme.css", "codex-theme.css"]
    .map((name) => fs.readFileSync(path.join(__dirname, "../public/stylesheets", name), "utf8"));

/** A tab of the menu as the template draws it: its item, its number while set up, its name (text or a link). */
function tab(id, { step, current, link }) {
    const num = step ? `<span class="wlx-setup-num" aria-hidden="true">${step}</span>` : "";
    const marked = current ? ` aria-current="${link ? "true" : step ? "step" : "page"}"` : "";
    const name = link
        ? `<a href="/admin/rounds/1/${id}" id="round-header-tab-${id}" class="wlx-round-header-menu-link"${marked}>${id}</a>`
        : `<span id="round-header-tab-${id}" class="wlx-round-header-menu-text"${marked}>${id}</span>`;
    return `<li class="wlx-setup-step wlx-round-header-menu-item${current ? " wlx-setup-current" : ""}" data-tab="${id}"` +
        `${step ? ` data-step="${step}"` : ""}>${num}${name}</li>`;
}

/** The menu of a round set up (numbered steps) or given out, with `current` the current tab, `link` if it is a link. */
function menu(setup, current, link = false) {
    const tabs = ["rules", "files", "jurors"].map((id, i) =>
        tab(id, { step: setup ? i + 1 : undefined, current: id === current, link: id === current && link }));
    const list = setup ? "ol" : "ul";
    document.body.innerHTML = `<section id="round-header"><nav class="wlx-round-header-menu" id="round-header-menu" ` +
        `data-setup="${setup}"><${list} class="wlx-setup-steps wlx-round-header-menu-list">${tabs.join("")}` +
        `</${list}></nav></section>`;
}

/** The font weight of each element of a tab's item (the item, its number, its name), by its place in the item. */
function weights(id) {
    const li = document.querySelector(`li[data-tab="${id}"]`);
    return [li, ...li.querySelectorAll("*")].map((e) => getComputedStyle(e).fontWeight);
}

beforeAll(() => {
    document.head.innerHTML = sheets.map((css) => `<style>${css}</style>`).join("");
});

afterAll(() => {
    document.head.innerHTML = "";
});

describe("the round menu's current tab", () => {
    const cases = [
        ["a step of a round set up, on its page", true, false],
        ["a step of a round set up, a link from a page of its tab", true, true],
        ["a tab of a round given out, on its page", false, false],
        ["a tab of a round given out, a link from a page of its tab", false, true],
    ];

    test.each(cases)("is no bolder than the others: %s", (_, setup, link) => {
        menu(setup, "files", link);
        expect(weights("files")).toEqual(weights("rules"));
        expect(weights("files")).toEqual(weights("jurors"));
    });

    test("is marked by its underline once the round is given out (the stylesheets reach the menu)", () => {
        menu(false, "files");
        const border = (id) => getComputedStyle(document.getElementById(`round-header-tab-${id}`))
            .getPropertyValue("border-block-end");
        expect(border("files")).toBe("2px solid currentcolor");
        expect(border("rules")).toBe("");
    });
});
