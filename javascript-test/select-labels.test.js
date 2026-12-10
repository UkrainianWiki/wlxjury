/** @jest-environment jsdom */
"use strict";
const labels = require("../public/javascripts/select-labels");
test("native select labels on any page focus without activating the picker", () => {
    document.body.innerHTML = '<form id="import-images"><label for="source">Source</label><select id="source"><option>One</option></select></form>';
    labels.init(document);
    const event = new MouseEvent("click", { bubbles: true, cancelable: true });
    document.querySelector("label").dispatchEvent(event);
    expect(event.defaultPrevented).toBe(true);
    expect(document.activeElement).toBe(document.querySelector("select"));
});

// A Tom Select's hidden field (the native select or input it keeps as the form's) keeps its label's name: Tom
// Select points the label's `for` at its own control, so the field, still in the accessibility tree, is named by
// the label's id (aria-labelledby), and given back as it was when Tom Select goes.
describe("tomLabel: the hidden field's name", () => {
    beforeAll(() => {
        window.TomSelect = require("tom-select/dist/js/tom-select.complete.js");
    });
    afterAll(() => {
        delete window.TomSelect;
    });

    const page = (attrs = "", label = '<label for="regions"><span>Regions</span></label>') => {
        document.body.innerHTML = `<form>${label}<select id="regions" name="regions[]" multiple${attrs}>` +
            '<option value="07">Volyn</option><option value="12">Dnipro</option></select></form>';
        return document.getElementById("regions");
    };

    test("named by its label's id while Tom Select is on it, as before after", () => {
        const select = page();
        const ts = new window.TomSelect(select, {});
        expect(select.hasAttribute("aria-labelledby")).toBe(false); // Tom Select's own: the label names its control only
        labels.tomLabel(ts);
        const label = document.querySelector("label");
        expect(ts.focus_node.getAttribute("aria-labelledby")).toBe(label.id);
        expect(select.getAttribute("aria-labelledby")).toBe(label.id);
        ts.destroy();
        expect(select.hasAttribute("aria-labelledby")).toBe(false);
    });

    test("a name of its own is kept, also after Tom Select goes", () => {
        const select = page(' aria-labelledby="own"');
        const ts = new window.TomSelect(select, {});
        labels.tomLabel(ts);
        expect(select.getAttribute("aria-labelledby")).toBe("own");
        ts.destroy();
        expect(select.getAttribute("aria-labelledby")).toBe("own");

        const named = page(' aria-label="Regions of the round"');
        const other = new window.TomSelect(named, {});
        labels.tomLabel(other);
        expect(named.hasAttribute("aria-labelledby")).toBe(false);
        expect(named.getAttribute("aria-label")).toBe("Regions of the round");
        other.destroy();
    });

    test("a field without a label is left as it is", () => {
        const select = page("", "");
        const ts = new window.TomSelect(select, {});
        labels.tomLabel(ts);
        expect(ts.focus_node.hasAttribute("aria-labelledby")).toBe(false);
        expect(select.hasAttribute("aria-labelledby")).toBe(false);
        ts.destroy();
    });
});
