/**
 * @jest-environment jsdom
 */
"use strict";

// The round's Directions button (round-directions.js, snippets/roundDirections): its unread dot
// shows until the viewer has opened this version of the dialog in this browser (localStorage, per
// round), comes back when the version changes, and shows whenever storage fails; the button opens
// the dialog by showModal where the browser has no invoker commands (jsdom has none), and leaves
// it to the button's `command` where it has them; Space and Enter on it don't reach the page's keys.

const { PREFIX, init } = require("../public/javascripts/round-directions.js");

/** The button and its dialog as the template renders them (the unread mark hidden). */
function render(round = 7, version = "0123456789abcdef", account = 42) {
    document.body.innerHTML =
        `<button type="button" class="nav-link wlx-directions-button" id="round-directions-button" command="show-modal"` +
        ` commandfor="round-directions-dialog" aria-haspopup="dialog" data-directions-account="${account}" data-directions-round="${round}"` +
        ` data-directions-version="${version}"><i class="bi bi-info-circle" aria-hidden="true"></i> Directions` +
        `<span class="wlx-directions-unread" data-directions-unread hidden><span class="wlx-unread-dot" aria-hidden="true">` +
        `</span><span class="visually-hidden"> (new)</span></span></button>` +
        `<dialog class="wlx-directions-dialog" id="round-directions-dialog" aria-labelledby="round-directions-title">` +
        `<h2 id="round-directions-title">Directions for jurors</h2>` +
        `<form method="dialog"><button type="submit" class="btn-close" aria-label="Close" autofocus></button></form>` +
        `<div id="round-directions">Look closely.</div></dialog>`;
    const button = document.getElementById("round-directions-button");
    const dialog = document.getElementById("round-directions-dialog");
    // jsdom has no modal dialogs: showModal opens it, close closes it and fires "close"
    dialog.showModal = jest.fn(function () { this.setAttribute("open", ""); });
    dialog.close = function () { this.removeAttribute("open"); this.dispatchEvent(new Event("close")); };
    return { button, dialog };
}

const dotShown = button => !button.querySelector("[data-directions-unread]").hidden;

/** The button's text as a screen reader gets it: hidden parts left out. */
function accessibleText(button) {
    const copy = button.cloneNode(true);
    copy.querySelectorAll("[hidden], [aria-hidden=true]").forEach(e => e.remove());
    return copy.textContent.replace(/\s+/g, " ").trim();
}

beforeEach(() => {
    localStorage.clear();
});

afterEach(() => {
    jest.restoreAllMocks();
    delete HTMLButtonElement.prototype.commandForElement;
});

describe("the unread dot", () => {

    test("shows, with \"(new)\" in the button's name, before the dialog was ever opened", () => {
        const { button } = render();
        init(document);
        expect(dotShown(button)).toBe(true);
        expect(accessibleText(button)).toBe("Directions (new)");
    });

    test("goes once the dialog is opened, and stays gone on the next page with the same version", () => {
        let { button, dialog } = render();
        init(document);
        button.click();
        expect(dialog.showModal).toHaveBeenCalledTimes(1);
        expect(dialog.hasAttribute("open")).toBe(true);
        expect(dotShown(button)).toBe(false);
        expect(accessibleText(button)).toBe("Directions");
        expect(localStorage.getItem(PREFIX + "42.7")).toBe("0123456789abcdef");

        ({ button } = render());
        init(document);
        expect(dotShown(button)).toBe(false);
    });

    test("comes back when the directions change (another version)", () => {
        localStorage.setItem(PREFIX + "42.7", "0123456789abcdef");
        const { button } = render(7, "fedcba9876543210");
        init(document);
        expect(dotShown(button)).toBe(true);
    });

    test("is kept per round: another round's opened version doesn't hide it", () => {
        localStorage.setItem(PREFIX + "42.8", "0123456789abcdef");
        const { button } = render(7);
        init(document);
        expect(dotShown(button)).toBe(true);
    });

    test("is kept per account: another account's opened version in this browser doesn't hide it", () => {
        localStorage.setItem(PREFIX + "43.7", "0123456789abcdef");
        const { button } = render(7, "0123456789abcdef", 42);
        init(document);
        expect(dotShown(button)).toBe(true);
        button.click();
        expect(localStorage.getItem(PREFIX + "42.7")).toBe("0123456789abcdef");
        expect(localStorage.getItem(PREFIX + "43.7")).toBe("0123456789abcdef");
    });

    test("shows without storage, and goes on this page once the dialog is opened", () => {
        jest.spyOn(Storage.prototype, "getItem").mockImplementation(() => { throw new Error("blocked"); });
        jest.spyOn(Storage.prototype, "setItem").mockImplementation(() => { throw new Error("blocked"); });
        const { button, dialog } = render();
        expect(() => init(document)).not.toThrow();
        expect(dotShown(button)).toBe(true);
        expect(() => button.click()).not.toThrow();
        expect(dialog.showModal).toHaveBeenCalledTimes(1);
        expect(dotShown(button)).toBe(false);
    });

    test("is set up once, however often init runs", () => {
        const { button, dialog } = render();
        init(document);
        init(document);
        button.click();
        expect(dialog.showModal).toHaveBeenCalledTimes(1);
    });
});

describe("opening the dialog", () => {

    test("is left to the button's command where the browser has invoker commands", () => {
        Object.defineProperty(HTMLButtonElement.prototype, "commandForElement", { configurable: true, get: () => null });
        const { button, dialog } = render();
        init(document);
        button.click();
        expect(dialog.showModal).not.toHaveBeenCalled();
        // still marked as read: the click opened it
        expect(dotShown(button)).toBe(false);
        expect(localStorage.getItem(PREFIX + "42.7")).toBe("0123456789abcdef");
    });

    test("doesn't open it twice", () => {
        const { button, dialog } = render();
        init(document);
        dialog.setAttribute("open", "");
        button.click();
        expect(dialog.showModal).not.toHaveBeenCalled();
    });
});

describe("the button's keys", () => {

    test("Space and Enter on it don't reach the page's keys (the large view votes by Space); others do", () => {
        const { button } = render();
        init(document);
        const reached = [];
        document.addEventListener("keydown", e => reached.push(e.key));
        ["Enter", " ", "ArrowDown", "Delete"].forEach(key =>
            button.dispatchEvent(new KeyboardEvent("keydown", { key, bubbles: true, cancelable: true })));
        expect(reached).toEqual(["ArrowDown", "Delete"]);
    });

    test("in the large view, opened with the mouse, it gives up its focus when the dialog closes, so that Space votes again", () => {
        const { button, dialog } = render();
        document.body.insertAdjacentHTML("beforeend", '<div id="large-keys" hidden></div>');
        init(document);
        button.focus();
        button.dispatchEvent(new MouseEvent("click", { bubbles: true, detail: 1 }));
        button.focus(); // the browser gives the focus back to the button as the dialog closes
        dialog.close();
        expect(document.activeElement).not.toBe(button);
    });

    test("opened by the keyboard, it keeps the focus the browser gives back", () => {
        const { button, dialog } = render();
        document.body.insertAdjacentHTML("beforeend", '<div id="large-keys" hidden></div>');
        init(document);
        button.focus();
        button.click(); // detail 0: a key press
        button.focus();
        dialog.close();
        expect(document.activeElement).toBe(button);
    });

    test("in a gallery (no large view's keys), opened with the mouse, it keeps the focus the browser gives back", () => {
        const { button, dialog } = render();
        init(document);
        button.focus();
        button.dispatchEvent(new MouseEvent("click", { bubbles: true, detail: 1 }));
        button.focus();
        dialog.close();
        expect(document.activeElement).toBe(button);
    });
});
