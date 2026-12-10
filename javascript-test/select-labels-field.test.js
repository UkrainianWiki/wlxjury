/** @jest-environment jsdom */
"use strict";
const labels = require("../public/javascripts/select-labels");

// A Tom Select hides the field it keeps as the form's (the native select or input). A failed submit is reported at
// its control (focus_node), not at that field, where arrow keys would change what is posted while the control
// shows nothing; a change of that field by any means is shown by the control (tomLabel, the helper every Tom
// Select of the pages passes through).
describe("the field a Tom Select hides", () => {
    const flush = () => new Promise((r) => setTimeout(r, 0));

    beforeAll(() => {
        window.TomSelect = require("tom-select/dist/js/tom-select.complete.js");
    });
    afterAll(() => {
        delete window.TomSelect;
    });

    /**
      * A form with the select `attrs` (a "Choose" placeholder first when `choose`), a text field before and after;
      * its Tom Select made and passed through tomLabel. `serverInvalid`: the control marked invalid first, as
      * select-search.js and cut-list.js copy a refused save's aria-invalid.
      */
    function page({ attrs = "required", choose = true, chosen = "", before = "", after = "", serverInvalid = false } = {}) {
        const option = (value, text) => `<option value="${value}"${value && value === chosen ? " selected" : ""}>${text}</option>`;
        document.body.innerHTML = `<form id="f">
          <input id="before" name="before" ${before}>
          <label for="cut"><span>Cut</span></label>
          <select id="cut" name="cut" ${attrs}>${choose ? option("", "Choose") : ""}${option("10", "top 10")}${option("20", "top 20")}</select>
          <input id="after" name="after" ${after}>
          <button id="save">Save</button>
        </form>`;
        const select = document.getElementById("cut");
        const ts = new window.TomSelect(select, {});
        if (serverInvalid) ts.focus_node.setAttribute("aria-invalid", "true");
        labels.tomLabel(ts);
        return { form: document.getElementById("f"), select, ts };
    }

    /**
      * The browser's interactive validation of `form` (HTML, "interactively validate the constraints"): every
      * invalid field gets an `invalid` event; the first whose event isn't cancelled is focused and reported.
      */
    function report(form) {
        const events = [];
        const record = (e) => events.push(e);
        form.addEventListener("invalid", record, true);
        const valid = form.reportValidity();
        form.removeEventListener("invalid", record, true);
        const first = events.find((e) => !e.defaultPrevented);
        return { valid, at: first ? first.target : null };
    }

    test("a failed submit is reported at the control, with the field's message, not at the field it hides", () => {
        const { form, select, ts } = page({});
        const { valid, at } = report(form);
        expect(valid).toBe(false);
        expect(at).toBe(ts.focus_node);
        expect(ts.focus_node.validationMessage).toBe(select.validationMessage);
        expect(select.validationMessage).not.toBe("");
    });

    test("an invalid field before it is reported first; one after it comes after it", () => {
        let { form, ts } = page({ before: "required" });
        expect(report(form).at).toBe(document.getElementById("before"));
        ({ form, ts } = page({ after: "required" }));
        expect(report(form).at).toBe(ts.focus_node);
    });

    test("once a value is chosen the form is valid; emptied, it is invalid again", () => {
        const { form, ts } = page({});
        ts.setValue("10");
        expect(report(form)).toEqual({ valid: true, at: null });
        expect(ts.focus_node.validationMessage).toBe("");
        ts.clear();
        expect(report(form).at).toBe(ts.focus_node);
    });

    test("the focus the failed submit moves to the control doesn't open its list; a later focus does", async () => {
        const { form, ts } = page({});
        report(form).at.focus();
        expect(document.activeElement).toBe(ts.focus_node);
        expect(ts.isOpen).toBe(false);
        ts.blur();
        await flush();
        ts.focus_node.focus();
        expect(ts.isOpen).toBe(true);
    });

    test("the control is marked invalid once reported, and not from page load; valid again, no longer", () => {
        const { form, ts } = page({});
        expect(ts.focus_node.getAttribute("aria-invalid")).toBe("false");
        report(form);
        expect(ts.focus_node.getAttribute("aria-invalid")).toBe("true");
        ts.setValue("20");
        expect(ts.focus_node.getAttribute("aria-invalid")).toBe("false");
    });

    test("a field the server marked invalid stays marked when a value is chosen", () => {
        const { form, ts } = page({ serverInvalid: true });
        report(form);
        expect(ts.focus_node.getAttribute("aria-invalid")).toBe("true");
        ts.setValue("20");
        expect(ts.focus_node.getAttribute("aria-invalid")).toBe("true");
    });

    test("a valid or optional select is left as it was", () => {
        for (const opts of [{ attrs: "" }, { attrs: "required", chosen: "10" }, { attrs: "", choose: false }]) {
            const { form, ts } = page(opts);
            expect(report(form)).toEqual({ valid: true, at: null });
            expect(ts.focus_node.hasAttribute("aria-invalid")).toBe(false);
            expect(ts.focus_node.validationMessage).toBe("");
        }
    });

    test("a change of the hidden field (keyboard, script) is shown by the control, and its validity follows", () => {
        const { form, select, ts } = page({});
        select.value = "10";
        select.dispatchEvent(new Event("change", { bubbles: true }));
        expect(ts.items).toEqual(["10"]);
        expect(report(form)).toEqual({ valid: true, at: null });
        select.value = "";
        select.dispatchEvent(new Event("change", { bubbles: true }));
        expect(ts.items).toEqual([]);
        expect(report(form).at).toBe(ts.focus_node);
    });

    test("an option a script adds and chooses is shown too; Tom Select's own change isn't synced again", () => {
        const { select, ts } = page({ attrs: "" });
        const changes = jest.fn();
        select.addEventListener("change", changes);
        ts.setValue("20");
        expect(changes).toHaveBeenCalledTimes(1);
        expect(Object.keys(ts.options).sort()).toEqual(["10", "20"]);
        select.add(new Option("top 30", "30", true, true));
        select.dispatchEvent(new Event("change", { bubbles: true }));
        expect(ts.items).toEqual(["30"]);
        expect(ts.options["30"].text).toBe("top 30");
    });

    test("a multiple select's options chosen by script are shown", () => {
        const { select, ts } = page({ attrs: "multiple", choose: false });
        for (const o of select.options) o.selected = true;
        select.dispatchEvent(new Event("change", { bubbles: true }));
        expect([...ts.items].sort()).toEqual(["10", "20"]);
    });

    test("`required` added to the field later makes the control carry its error; removed, the error goes", async () => {
        let { form, select, ts } = page({ attrs: "" });
        select.setAttribute("required", "");
        await flush();
        expect(report(form).at).toBe(ts.focus_node);
        ({ form, select, ts } = page({}));
        select.removeAttribute("required");
        await flush();
        expect(report(form)).toEqual({ valid: true, at: null });
        expect(ts.focus_node.validationMessage).toBe("");
    });

    test("the field disabled (out of the form's check) leaves the control without its error", async () => {
        const { form, select, ts } = page({});
        select.disabled = true;
        await flush();
        expect(report(form)).toEqual({ valid: true, at: null });
        expect(ts.focus_node.validationMessage).toBe("");
    });

    test("a form reset: the control follows the field's reset value, and its error with it", async () => {
        let { form, ts } = page({ chosen: "10" });
        ts.setValue("20");
        form.reset();
        await flush();
        expect(ts.items).toEqual(["10"]);
        ({ form, ts } = page({}));
        ts.setValue("10");
        expect(report(form).valid).toBe(true);
        form.reset();
        await flush();
        expect(ts.items).toEqual([]);
        expect(report(form).at).toBe(ts.focus_node);
    });

    test("a control out of the form's check (read only) leaves the report to the field, never to no one", () => {
        const { form, select, ts } = page({});
        ts.setReadOnly(true);
        expect(ts.focus_node.willValidate).toBe(false);
        const { valid, at } = report(form);
        expect(valid).toBe(false);
        expect(at === select).toBe(true);
    });

    test("an option a script adds is added to the list alone, the Choose placeholder never one", () => {
        const { select, ts } = page({});
        const thirty = new Option("top 30", "30", true, true);
        select.add(thirty);
        select.dispatchEvent(new Event("change", { bubbles: true }));
        expect(ts.items).toEqual(["30"]);
        expect(Array.from(select.options).map((o) => o.value)).toEqual(["", "10", "20", "30"]);
        expect(thirty.selected).toBe(true);
        expect(Object.keys(ts.options).sort()).toEqual(["10", "20", "30"]);
        select.selectedIndex = 0;
        select.dispatchEvent(new Event("change", { bubbles: true }));
        expect(ts.items).toEqual([]);
        expect(Object.keys(ts.options).sort()).toEqual(["10", "20", "30"]);
    });

    test("destroyed, the field is given back without the listeners", () => {
        const { select, ts } = page({});
        ts.destroy();
        select.value = "10";
        expect(() => select.dispatchEvent(new Event("change", { bubbles: true }))).not.toThrow();
        expect(select.reportValidity()).toBe(true);
    });

});
