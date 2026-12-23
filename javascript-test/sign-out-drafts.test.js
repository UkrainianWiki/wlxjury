/** @jest-environment <rootDir>/javascript-test/node-jsdom-environment.js */
"use strict";

// jsdom's JSDOM, given by the environment (node-jsdom-environment.js says why)
const { JSDOM } = globalThis;
const { init } = require("../public/javascripts/sign-out-drafts");

// Signing out in a tab forgets its round drafts (round-form-draft.js's wlxjury:round-draft:<key>), nothing else of
// the tab's storage (part 2 of docs/plans/2026-12-04-jurors-and-voting.md, its fix wave).
describe("signing out forgets the tab's round drafts", () => {
    const drafts = ["wlxjury:round-draft:0d8a5f39-2c1e-3f0b-9a51-6f1d2b7e4c90", "wlxjury:round-draft:b6a3881e-71e8-36df-8d1b-4af0801b6ae2"];
    const html = `
      <form method="post" action="/logout" id="sign-out"><button type="submit">Sign out</button></form>
      <form method="post" action="/logout/everywhere" id="everywhere"><button type="submit">Sign out everywhere</button></form>
      <form method="post" action="/round/setrounduser" id="pause"><button type="submit">Pause</button></form>
      <form method="post" action="https://elsewhere.example/logout" id="other-host"><button type="submit">Out</button></form>`;

    function boot(paths = ["/logout", "/logout/everywhere"]) {
        const { window: win } = new JSDOM(html, { url: "https://jury.example/admin/rounds/7/jurors" });
        drafts.forEach(key => win.sessionStorage.setItem(key, "{}"));
        win.sessionStorage.setItem("other", "kept");
        init(win, paths);
        const submit = (selector, prevented = false) => {
            const form = win.document.querySelector(selector);
            if (prevented) form.addEventListener("submit", e => e.preventDefault(), { once: true });
            // jsdom doesn't send a form: the submit event alone
            form.dispatchEvent(new win.Event("submit", { bubbles: true, cancelable: true }));
        };
        const keys = () => Array.from({ length: win.sessionStorage.length }, (_, i) => win.sessionStorage.key(i)).sort();
        return { win, submit, keys };
    }

    test.each(["#sign-out", "#everywhere"])("a sign-out form's submit (%s) removes every draft and only the drafts", selector => {
        const page = boot();
        page.submit(selector);
        expect(page.keys()).toEqual(["other"]);
    });

    test("another form, a sign-out address of another host, a cancelled submit and no addresses remove nothing", () => {
        const page = boot();
        page.submit("#pause");
        page.submit("#other-host");
        page.submit("#sign-out", true);
        expect(page.keys()).toEqual([...drafts, "other"].sort());
        const none = boot([]);
        none.submit("#sign-out");
        expect(none.keys()).toEqual([...drafts, "other"].sort());
    });

    test("a tab whose storage throws still signs out", () => {
        const { window: win } = new JSDOM(html, { url: "https://jury.example/" });
        Object.defineProperty(win, "sessionStorage", { get: () => { throw new Error("denied"); } });
        init(win, ["/logout"]);
        const event = new win.Event("submit", { bubbles: true, cancelable: true });
        expect(() => win.document.getElementById("sign-out").dispatchEvent(event)).not.toThrow();
        expect(event.defaultPrevented).toBe(false);
    });
});
