/**
 * @jest-environment jsdom
 */
"use strict";

// Searchable single selects (select-search.js) on Tom Select, the build the pages load
// (tom-select.complete): the contest files page's timezone, its options' texts as views.Timezones
// writes them. The native <select> stays the form's field.

const TEXTS = { noResults: "No matches" };
const ZONES = [
    ["America/Chicago", "America/Chicago (UTC-06:00, CST/CDT)"],
    ["Asia/Shanghai", "Asia/Shanghai (UTC+08:00, CST)"],
    ["Europe/Kyiv", "Europe/Kyiv (UTC+02:00, EET/EEST)"],
    ["Europe/London", "Europe/London (UTC+00:00, GMT/BST)"],
    ["Europe/Warsaw", "Europe/Warsaw (UTC+01:00, CET/CEST)"],
    ["Africa/Cairo", "Africa/Cairo (UTC+02:00, EET/EEST)"],
    ["UTC", "UTC (UTC+00:00)"]
];

let selectSearch, initAll, textsOf;

beforeAll(() => {
    window.wlxSelectLabels = require("../public/javascripts/select-labels");
    window.TomSelect = require("tom-select/dist/js/tom-select.complete.js");
    ({ selectSearch, initAll, textsOf } = require("../public/javascripts/select-search"));
});

afterAll(() => {
    delete window.TomSelect;
    delete window.wlxSelectLabels;
});

/** The upload period form's timezone field as bs.select renders it. */
function page({ value = "Europe/Kyiv", choose = false, invalid = false, texts = JSON.stringify(TEXTS) } = {}) {
    const options = ZONES.map(([id, text]) =>
        `<option value="${id}"${id === value ? " selected" : ""}>${text}</option>`).join("");
    const describedBy = "timezone_help" + (invalid ? " timezone_error_0" : "");
    document.body.innerHTML = `<form id="upload-period-form">
      <div class="mb-3" id="timezone_field">
        <label class="form-label wlx-field-label" for="timezone"><span>Timezone</span></label>
        <select id="timezone" name="timezone" class="form-select wlx-field-narrow${invalid ? " is-invalid" : ""}"
                aria-describedby="${describedBy}"${invalid ? ' aria-invalid="true"' : ""} required
                data-select-search='${texts}'>
          ${choose ? '<option class="blank" value="">Choose a timezone</option>' : ""}${options}
        </select>
        <div class="form-text" id="timezone_help">Type a city or an offset.</div>
        ${invalid ? '<div class="invalid-feedback" id="timezone_error_0">Choose a timezone from the list.</div>' : ""}
      </div>
      <button type="submit">Save</button>
    </form>`;
    return document.getElementById("timezone");
}

const posted = () => new FormData(document.getElementById("upload-period-form")).getAll("timezone");

/** Types `text` in the control and refreshes its list at once (Tom Select waits for a pause). */
function type(ts, text) {
    ts.focus_node.focus();
    ts.setTextboxValue(text);
    ts.refreshOptions(true);
}

const shown = ts => Array.from(ts.dropdown_content.querySelectorAll(".option")).map(o => o.getAttribute("data-value"));

function key(node, name, keyCode) {
    const event = new KeyboardEvent("keydown", { key: name, keyCode, bubbles: true, cancelable: true });
    node.dispatchEvent(event);
    return event;
}

describe("selectSearch", () => {
    test("enhanced: the stored choice shown, every option listed in order, the list in the field's wrapper", () => {
        const select = page();
        const ts = selectSearch(select, TEXTS);
        expect(select.tomselect).toBe(ts);
        expect(ts.getValue()).toBe("Europe/Kyiv");
        expect(ts.wrapper.classList.contains("wlx-select-search")).toBe(true);
        // the select's classes are the wrapper's: narrow, with the list as wide as it, under it
        expect(ts.wrapper.classList.contains("wlx-field-narrow")).toBe(true);
        expect(ts.wrapper.contains(ts.dropdown)).toBe(true);
        ts.refreshOptions(false);
        expect(shown(ts)).toEqual(ZONES.map(z => z[0]));
        expect(selectSearch(select, TEXTS)).toBeNull();
        ts.destroy();
    });

    test("the chosen zone posts, with the select's change event", () => {
        const select = page();
        const ts = selectSearch(select, TEXTS);
        const changed = jest.fn();
        select.addEventListener("change", changed);
        type(ts, "Warsaw");
        key(ts.focus_node, "Enter", 13);
        expect(ts.getValue()).toBe("Europe/Warsaw");
        expect(changed).toHaveBeenCalledTimes(1);
        expect(posted()).toEqual(["Europe/Warsaw"]);
        ts.destroy();
    });

    test("found by a city, an offset and an abbreviation; an ambiguous one lists every match", () => {
        const ts = selectSearch(page(), TEXTS);
        type(ts, "kyiv");
        expect(shown(ts)).toEqual(["Europe/Kyiv"]);
        type(ts, "+02");
        expect(shown(ts)).toEqual(["Europe/Kyiv", "Africa/Cairo"]);
        type(ts, "EEST");
        expect(shown(ts)).toEqual(["Europe/Kyiv", "Africa/Cairo"]);
        type(ts, "CST");
        expect(shown(ts)).toEqual(["America/Chicago", "Asia/Shanghai"]);
        ts.destroy();
    });

    test("nothing found says so in the page's words", () => {
        const ts = selectSearch(page(), TEXTS);
        type(ts, "Atlantis");
        expect(shown(ts)).toEqual([]);
        expect(ts.dropdown_content.querySelector(".no-results").textContent).toBe("No matches");
        ts.destroy();
    });

    test("none stored: Choose a timezone is the placeholder, the select asks until one is chosen", () => {
        const select = page({ value: "Kyiv", choose: true });
        const ts = selectSearch(select, TEXTS);
        expect(ts.items).toEqual([]);
        expect(ts.control_input.getAttribute("placeholder")).toBe("Choose a timezone");
        expect(Object.keys(ts.options)).not.toContain("");
        expect([select.selectedIndex, select.options[0].text]).toEqual([0, "Choose a timezone"]);
        expect(select.checkValidity()).toBe(false);
        ts.setValue("Europe/London");
        expect(select.checkValidity()).toBe(true);
        expect(posted()).toEqual(["Europe/London"]);
        expect(select.options[0].value).toBe("");
        ts.destroy();
    });

    test("a choice is never emptied: Backspace keeps it", () => {
        const ts = selectSearch(page(), TEXTS);
        ts.focus_node.focus();
        key(ts.focus_node, "Backspace", 8);
        ts.deleteSelection(new KeyboardEvent("keydown", { key: "Backspace", keyCode: 8 }));
        expect(ts.items).toEqual(["Europe/Kyiv"]);
        expect(posted()).toEqual(["Europe/Kyiv"]);
        ts.destroy();
    });

    test("named by its label, described, required and marked invalid as the native select", () => {
        const ts = selectSearch(page({ invalid: true }), TEXTS);
        const node = ts.focus_node;
        const label = document.querySelector('label[for="timezone-ts-control"]');
        expect(label).not.toBeNull();
        expect(node.getAttribute("role")).toBe("combobox");
        expect(node.getAttribute("aria-labelledby")).toBe(label.id);
        expect(node.getAttribute("aria-describedby")).toBe("timezone_help timezone_error_0");
        expect(node.getAttribute("aria-invalid")).toBe("true");
        expect(node.getAttribute("aria-required")).toBe("true");
        expect(ts.wrapper.classList.contains("is-invalid")).toBe(true);
        // the hidden native select keeps a name, the label's (axe's select-name), until Tom Select goes
        const select = document.getElementById("timezone");
        expect(select.getAttribute("aria-labelledby")).toBe(label.id);
        ts.destroy();
        expect(select.hasAttribute("aria-labelledby")).toBe(false);
    });

    test("Enter on the closed list opens it and doesn't send the form", () => {
        const ts = selectSearch(page(), TEXTS);
        ts.focus_node.focus();
        ts.close();
        const enter = key(ts.focus_node, "Enter", 13);
        expect(enter.defaultPrevented).toBe(true);
        expect(ts.isOpen).toBe(true);
        ts.destroy();
    });

    test("without Tom Select the native select stays", () => {
        const TomSelect = window.TomSelect;
        delete window.TomSelect;
        try {
            const select = page();
            expect(selectSearch(select, TEXTS)).toBeNull();
            expect(posted()).toEqual(["Europe/Kyiv"]);
        } finally {
            window.TomSelect = TomSelect;
        }
    });
});

describe("initAll", () => {
    test("starts each select[data-select-search] with the attribute's texts; bad JSON gives none", () => {
        page();
        const [ts] = initAll(document);
        expect(ts).toBe(document.getElementById("timezone").tomselect);
        type(ts, "Atlantis");
        expect(ts.dropdown_content.querySelector(".no-results").textContent).toBe("No matches");
        ts.destroy();

        const select = page({ texts: "{not json" });
        expect(textsOf(select)).toEqual({});
        const [plain] = initAll(document);
        type(plain, "Atlantis");
        expect(plain.dropdown_content.querySelector(".no-results")).toBeNull();
        plain.destroy();
    });

    test("texts that aren't an object, or none, are none; a select made without texts has no message", () => {
        const select = page({ texts: "null" });
        expect(textsOf(select)).toEqual({});
        select.setAttribute("data-select-search", "5");
        expect(textsOf(select)).toEqual({});
        select.removeAttribute("data-select-search");
        expect(textsOf(select)).toEqual({});
        const ts = selectSearch(select);
        type(ts, "Atlantis");
        expect(ts.dropdown_content.querySelector(".no-results")).toBeNull();
        ts.destroy();
    });
});
