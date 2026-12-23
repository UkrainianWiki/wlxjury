/** @jest-environment <rootDir>/javascript-test/node-jsdom-environment.js */
"use strict";

// jsdom's JSDOM, given by the environment (node-jsdom-environment.js says why)
const { JSDOM } = globalThis;
const { init } = require("../public/javascripts/round-form-draft");

const key = "b6a3881e-71e8-36df-8d1b-4af0801b6ae2";
const slot = "wlxjury:round-draft:" + key;
const otherKey = "ab5cd8a1-81b4-3d98-8ae1-69ecaf747089";
const form = (fields, refused = false) => `
  <form id="round-form" data-round-draft-key="${key}">
    <div id="round-draft-restored" hidden></div>
    ${refused ? '<div id="round-form-errors"></div>' : ""}
    <input name="csrfToken" type="hidden" value="csrf-fresh">
    <input name="submitToken" type="hidden" value="submit-fresh">
    ${fields}
    <button id="round-form-reset" type="button" data-reset-url="#reset-target" data-reset-confirm="Discard draft?" hidden>Reset form</button>
    <a id="round-form-cancel" href="#rounds">Cancel</a>
  </form>`;

function boot(html, data = new Map(), url = "https://jury.example/admin/rounds/edit") {
    const { window: win } = new JSDOM(html, { url });
    Object.defineProperty(win, "sessionStorage", {
        value: {
            getItem: key => data.get(key) ?? null,
            setItem: (key, value) => data.set(key, value),
            removeItem: key => data.delete(key)
        }
    });
    init(win.document);
    const el = selector => win.document.querySelector(selector);
    // as a person: a press on the field first (the draft counts a script's change before any as the page settling)
    const event = (target, type) => {
        target.dispatchEvent(new win.Event('pointerdown', { bubbles: true }));
        return target.dispatchEvent(new win.Event(type, { bubbles: true, cancelable: true }));
    };
    const change = (selector, value) => {
        el(selector).value = value;
        event(el(selector), "change");
    };
    return { win, el, event, change, warn: () => !event(win, "beforeunload"), data };
}

test("warns only when the editable values differ and clears the warning on a revert", () => {
    const page = boot(form('<input name="name" value="Original"><input readonly name="trackLabel" value="Main">'));
    expect(page.warn()).toBe(false);
    page.change('[name="trackLabel"]', "Read only");
    expect(page.warn()).toBe(false);
    page.change('[name="name"]', "Draft");
    expect(page.warn()).toBe(true);
    expect(page.data.get(slot)).toContain("Draft");
    expect(page.data.get(slot)).not.toMatch(/csrf-fresh|submit-fresh|Read only/);
    page.change('[name="name"]', "Original");
    expect(page.warn()).toBe(false);
    expect(page.data.has(slot)).toBe(false);
});

test("reset asks before discarding the restored draft and clears only that form", () => {
    const fields = '<input name="name" value="Original">';
    const otherSlot = "wlxjury:round-draft:" + otherKey;
    const data = new Map([[otherSlot, "Other draft"]]);
    const original = boot(form(fields), data);
    expect(original.el("#round-form-reset").disabled).toBe(true);
    original.change('[name="name"]', "Unsaved");
    const page = boot(form(fields), data);
    const reset = page.el("#round-form-reset");
    expect(reset.hidden).toBe(false);
    expect(reset.disabled).toBe(false);
    page.win.confirm = jest.fn().mockReturnValueOnce(false).mockReturnValueOnce(true);
    reset.click();
    expect(page.win.confirm).toHaveBeenCalledWith("Discard draft?");
    expect(page.win.location.hash).toBe("");
    expect(page.warn()).toBe(true);
    expect(data.get(slot)).toContain("Unsaved");
    reset.click();
    expect(page.win.location.hash).toBe("#reset-target");
    expect(page.warn()).toBe(false);
    expect(data.has(slot)).toBe(false);
    expect(data.get(otherSlot)).toBe("Other draft");
    const reopened = boot(form(fields), data);
    expect(reopened.el('[name="name"]').value).toBe("Original");
    expect(reopened.el("#round-form-reset").disabled).toBe(true);
});

test("a refused form offers reset even without a local draft", () => {
    const page = boot(form('<input name="name" value="Refused">', true));
    const reset = page.el("#round-form-reset");
    expect(reset.hidden).toBe(false);
    expect(reset.disabled).toBe(false);
});

test("restores the sources, dynamic thresholds and cut before the preview loads", () => {
    const previous = '<select name="previousRound[]" multiple><option value="11">Earlier</option></select>';
    const initialCut = '<div id="top-n"><div id="top-n-box"></div></div>';
    const liveCut = `<div id="top-n"><div id="top-n-box">
       <select name="topImages"><option value="">All</option><option value="4">Top 4</option></select>
       <input type="radio" name="cutKeep" value="threshold" checked></div></div>`;
    const options = '<select name="rejectionFilter"><option value="none">No filter</option>';
    const data = new Map();
    const first = boot(form(previous + options + '<option value="only:2">Only 2</option></select>' + liveCut), data);
    first.change('[name="previousRound[]"]', "11");
    first.change('[name="rejectionFilter"]', "only:2");
    first.change('[name="topImages"]', "4");
    const reload = boot(form(previous + options + '</select>' + initialCut), data);
    const posted = new reload.win.FormData(reload.el("form"));
    expect(posted.getAll("previousRound[]")).toEqual(["11"]);
    expect(posted.get("rejectionFilter")).toBe("only:2");
    expect(posted.get("topImages")).toBe("4");
    expect(posted.get("cutKeep")).toBe("threshold");
    expect(reload.el("#round-draft-restored").hidden).toBe(false);
    expect(reload.warn()).toBe(true);
});

test("restores the source choice and the list", () => {
    const fields = '<input type="radio" name="sourceMode" value="all">' +
        '<input type="radio" name="sourceMode" value="list">' +
        '<textarea name="sourceFileList"></textarea>';
    const data = new Map();
    const first = boot(form(fields), data);
    first.el('[name="sourceMode"][value="list"]').checked = true;
    first.event(first.el('[name="sourceMode"][value="list"]'), "change");
    first.change('[name="sourceFileList"]', "File:One.jpg");
    const reload = boot(form(fields), data);
    expect(reload.el('[name="sourceMode"][value="list"]').checked).toBe(true);
    expect(reload.el('[name="sourceFileList"]').value).toBe("File:One.jpg");
});

describe("the directions, coordinator note and deadline", () => {
    const fields = '<textarea name="directions">Look for the light</textarea>' +
        '<textarea name="coordinatorNote"></textarea>' +
        '<input type="date" name="deadline" min="2000-01-01" max="2099-12-31" value="2026-12-01">' +
        '<input type="hidden" name="detailsShown" value="true">';
    const edits = [
        ["directions", "Look for the light\nand the people"],
        ["coordinatorNote", "Ask the board first"],
        ["deadline", "2026-12-15"]
    ];

    test.each(edits)("an edit of %s alone warns, and its revert does not", (name, value) => {
        const page = boot(form(fields));
        const original = page.el(`[name="${name}"]`).value;
        expect(page.warn()).toBe(false);
        page.el(`[name="${name}"]`).value = value;
        page.event(page.el(`[name="${name}"]`), "input");
        expect(page.warn()).toBe(true);
        expect(JSON.parse(page.data.get(slot)).changes[name]).toEqual({ before: [original], after: [value] });
        page.change(`[name="${name}"]`, original);
        expect(page.warn()).toBe(false);
        expect(page.data.has(slot)).toBe(false);
    });

    test("a draft restores them and a submit clears its warning", () => {
        const data = new Map();
        const first = boot(form(fields), data);
        edits.forEach(([name, value]) => first.change(`[name="${name}"]`, value));
        const reload = boot(form(fields), data);
        edits.forEach(([name, value]) => expect(reload.el(`[name="${name}"]`).value).toBe(value));
        expect(reload.el("#round-draft-restored").hidden).toBe(false);
        expect(reload.warn()).toBe(true);
        expect(data.get(slot)).not.toContain("detailsShown");
        reload.event(reload.el("form"), "submit");
        expect(reload.warn()).toBe(false);
        boot('<span hidden data-round-draft-saved="' + key + '"></span>', data);
        expect(data.has(slot)).toBe(false);
        const saved = boot(form(fields), data);
        expect(saved.el('[name="deadline"]').value).toBe("2026-12-01");
        expect(saved.warn()).toBe(false);
    });

    // a round being set up's form is step 1's (the setup steps plan D1): no texts for the jurors. A draft saved
    // with them (a form of before, another tab) restores what the form has and leaves the rest
    test("a draft with them restores on a form without them, the form's own fields only", () => {
        const data = new Map();
        const both = '<input name="name" value="Semi">' + fields;
        const first = boot(form(both), data);
        first.change('[name="name"]', "Semi renamed");
        first.change('[name="directions"]', "Look for the light\nand the people");
        const step1 = boot(form('<input name="name" value="Semi">'), data);
        expect(step1.el('[name="name"]').value).toBe("Semi renamed");
        expect(step1.el('[name="directions"]')).toBeNull();
        expect(step1.el("#round-draft-restored").hidden).toBe(false);
        expect(step1.warn()).toBe(true);
    });

    test("an empty deadline restores as empty", () => {
        const data = new Map();
        const first = boot(form(fields), data);
        first.change('[name="deadline"]', "");
        const reload = boot(form(fields), data);
        expect(reload.el('[name="deadline"]').value).toBe("");
        expect(reload.warn()).toBe(true);
    });
});

describe("the vote type and the highest rate (2026-12-01)", () => {
    const fields = '<select id="voteType" name="voteType"><option value="comments">Comments only</option>' +
        '<option value="binary" selected>Yes/No</option><option value="rated">Rating</option></select>' +
        '<input type="number" id="maxRate" name="maxRate" min="3" max="20" step="1">';

    test("a draft restores both, and a revert of both clears it", () => {
        const data = new Map();
        const first = boot(form(fields), data);
        first.change('[name="voteType"]', "rated");
        first.el('[name="maxRate"]').value = "7";
        first.event(first.el('[name="maxRate"]'), "input");
        expect(JSON.parse(data.get(slot)).changes).toEqual({
            voteType: { before: ["binary"], after: ["rated"] },
            maxRate: { before: [""], after: ["7"] }
        });
        const reload = boot(form(fields), data);
        expect([reload.el('[name="voteType"]').value, reload.el('[name="maxRate"]').value]).toEqual(["rated", "7"]);
        expect(reload.el("#round-draft-restored").hidden).toBe(false);
        reload.change('[name="voteType"]', "binary");
        reload.change('[name="maxRate"]', "");
        expect(reload.warn()).toBe(false);
        expect(data.has(slot)).toBe(false);
    });

    test("a locked rating (the select disabled with its hidden value, the box read only) is not drafted", () => {
        const locked = '<select id="voteType" name="voteType" disabled><option value="rated" selected>Rating</option></select>' +
            '<input type="hidden" name="voteType" value="rated">' +
            '<input type="number" id="maxRate" name="maxRate" min="3" max="20" step="1" readonly value="5">';
        const data = new Map([[slot, JSON.stringify({ version: 1, changes: {
            voteType: { before: ["rated"], after: ["binary"] }, maxRate: { before: ["5"], after: ["9"] } } })]]);
        const page = boot(form(locked), data);
        expect(page.el('input[type="hidden"][name="voteType"]').value).toBe("rated");
        expect(page.el('[name="maxRate"]').value).toBe("5");
        expect(page.warn()).toBe(false);
    });

    test("going back from Rating drops a maximum typed there: the disabled box is no change (review, 2026-12-01)", () => {
        const prefilled = '<select id="voteType" name="voteType"><option value="binary" selected>Yes/No</option>' +
            '<option value="rated">Rating</option></select>' +
            '<input type="number" id="maxRate" name="maxRate" min="3" max="20" step="1" value="5">';
        const data = new Map();
        const page = boot(form(prefilled), data);
        const box = page.el('[name="maxRate"]');
        // round-form.js's part, by hand: the box enabled for Rating, disabled for another vote type, before the
        // form's own listener (the draft's) sees the change
        page.el('[name="voteType"]').addEventListener('change', (e) => { box.disabled = e.target.value !== 'rated'; });
        page.change('[name="voteType"]', "rated");
        box.value = "12";
        page.event(box, "input");
        expect(page.warn()).toBe(true);
        page.change('[name="voteType"]', "binary");
        expect(box.disabled).toBe(true);
        expect(page.warn()).toBe(false);
        expect(data.has(slot)).toBe(false);
    });

    test("an older draft holding rates (before the two controls) restores nothing and warns of nothing", () => {
        const data = new Map([[slot, JSON.stringify({ version: 1, changes: { rates: { before: ["1"], after: ["7"] } } })]]);
        const page = boot(form(fields), data);
        expect([page.el('[name="voteType"]').value, page.el('[name="maxRate"]').value]).toEqual(["binary", ""]);
        expect(page.el("#round-draft-restored").hidden).toBe(true);
        expect(page.warn()).toBe(false);
        expect(JSON.parse(data.get(slot) || '{"changes":{}}').changes.rates).toBeUndefined();
    });
});

test("leaves the posted values on a refused save and keeps the draft through reload", () => {
    const stored = '<input name="name" value="Saved name">';
    const page = boot(form(stored));
    page.change('[name="name"]', "Draft with trailing space ");
    page.event(page.el("form"), "submit");
    expect(page.warn()).toBe(false);
    expect(page.data.has(slot)).toBe(true);
    const refused = boot(form('<input name="name" value="Draft with trailing space">', true), page.data);
    expect(refused.el('[name="name"]').value).toBe("Draft with trailing space");
    expect(refused.warn()).toBe(true);
    const reload = boot(form(stored), page.data);
    expect(reload.el('[name="name"]').value).toBe("Draft with trailing space");
});

test("a preview-delayed or cancelled submit still warns", () => {
    const page = boot(form('<input name="name">'));
    page.change('[name="name"]', "Draft");
    page.el("form").addEventListener("submit", e => e.preventDefault());
    page.event(page.el("form"), "submit");
    expect(page.warn()).toBe(true);
});

test("Cancel discards from its own tab, and a save receipt clears just its own key", () => {
    const data = new Map([["wlxjury:round-draft:" + otherKey, "other draft"]]);
    const fields = '<input name="name" value="">';
    const page = boot(form(fields), data);
    page.change('[name="name"]', "Draft");
    page.el("#round-form-cancel").dispatchEvent(new page.win.MouseEvent("click", { bubbles: true, ctrlKey: true }));
    expect(data.has(slot)).toBe(true);
    page.el("#round-form-cancel").click();
    expect(data.has(slot)).toBe(false);
    expect(page.warn()).toBe(false);
    const another = boot(form(fields), data);
    another.change('[name="name"]', "Saved later");
    expect(data.has(slot)).toBe(true);
    boot('<span hidden data-round-draft-saved="' + key + '"></span>', data);
    expect(data.has(slot)).toBe(false);
    expect(data.has("wlxjury:round-draft:" + otherKey)).toBe(true);
});

test("R6a: the contest-files boxes are drafted, and a chosen CSV file marks the form changed without being restored", () => {
    const fields = '<input type="checkbox" name="listToContest" value="true">' +
        '<input type="checkbox" name="extrasToContest" value="true"><input type="file" name="sourceFile">';
    const data = new Map();
    const page = boot(form(fields), data);
    expect(page.warn()).toBe(false);
    Object.defineProperty(page.el('[name="sourceFile"]'), "files", { value: [{ name: "list.csv" }] });
    page.event(page.el('[name="sourceFile"]'), "change");
    expect(page.warn()).toBe(true);
    page.el('[name="listToContest"]').checked = true;
    page.event(page.el('[name="listToContest"]'), "change");
    expect(data.get(slot)).toContain("listToContest");
    const reopened = boot(form(fields), data);
    expect(reopened.el('[name="listToContest"]').checked).toBe(true);
    expect(reopened.el('[name="extrasToContest"]').checked).toBe(false);
    expect(reopened.el('[name="sourceFile"]').value).toBe("");
});

test("a restored \"Also add\" box fires change, so its confirmation is shown and required (CodeRabbit on #275)", () => {
    const initConfirm = require("../public/javascripts/to-contest-confirm");
    const fields = '<input type="checkbox" id="listToContest" name="listToContest" value="true">' +
        '<div id="listToContestConfirmed_field" data-to-contest-confirm="listToContest">' +
        '<input type="checkbox" id="listToContestConfirmed" name="listToContestConfirmed" value="true"></div>';
    const data = new Map();
    const page = boot(form(fields), data);
    page.el("#listToContest").checked = true;
    page.event(page.el("#listToContest"), "change");
    expect(data.get(slot)).toContain("listToContest");
    const { window: win } = new JSDOM(form(fields), { url: "https://jury.example/admin/rounds/edit" });
    Object.defineProperty(win, "sessionStorage", {
        value: { getItem: k => data.get(k) ?? null, setItem: (k, v) => data.set(k, v), removeItem: k => data.delete(k) }
    });
    // the confirmation's script first, as a page may run it before the draft's restore
    initConfirm(win.document);
    let changes = 0;
    win.document.addEventListener("change", () => { changes += 1; });
    init(win.document);
    const el = id => win.document.getElementById(id);
    expect(el("listToContest").checked).toBe(true);
    // one event, for the restored box only; the confirmation never restored (asked again)
    expect(changes).toBe(1);
    expect(el("listToContestConfirmed").checked).toBe(false);
    expect(el("listToContestConfirmed_field").hidden).toBe(false);
    expect(el("listToContestConfirmed").required).toBe(true);
});

describe("F32: the CSV file's hint to choose it again", () => {
    const fields = '<input type="file" id="sourceFile" name="sourceFile" aria-describedby="sourceFile-help">' +
        '<div id="sourceFile-help"></div>' +
        '<p id="sourceFile-again" data-round-draft-file-again="sourceFile" hidden>Choose the file again</p>';
    const choose = (page, files) => {
        Object.defineProperty(page.el('[name="sourceFile"]'), "files", { value: files, configurable: true });
        page.event(page.el('[name="sourceFile"]'), "change");
    };

    test("is shown with a draft that had a file, and hidden again once one is chosen", () => {
        const data = new Map();
        const first = boot(form(fields), data);
        expect(first.el("#sourceFile-again").hidden).toBe(true);
        choose(first, [{ name: "list.csv" }]);
        expect(first.el("#sourceFile-again").hidden).toBe(true);
        const reopened = boot(form(fields), data);
        const input = reopened.el('[name="sourceFile"]');
        expect(input.value).toBe("");
        expect(reopened.el("#sourceFile-again").hidden).toBe(false);
        expect(input.getAttribute("aria-describedby")).toBe("sourceFile-help sourceFile-again");
        choose(reopened, [{ name: "list.csv" }]);
        expect(reopened.el("#sourceFile-again").hidden).toBe(true);
        expect(input.getAttribute("aria-describedby")).toBe("sourceFile-help");
        expect(reopened.warn()).toBe(true);
    });

    test("stays hidden without a chosen file, and on a refused save (its rows are in the box)", () => {
        const data = new Map();
        const first = boot(form(fields), data);
        choose(first, [{ name: "list.csv" }]);
        choose(first, []);
        expect(boot(form(fields), data).el("#sourceFile-again").hidden).toBe(true);
        choose(first, [{ name: "list.csv" }]);
        expect(boot(form(fields, true), data).el("#sourceFile-again").hidden).toBe(true);
    });

    test("survives a second reload while no file is chosen, and goes with the draft once one is", () => {
        const data = new Map();
        choose(boot(form(fields), data), [{ name: "list.csv" }]);
        boot(form(fields), data);
        const again = boot(form(fields), data);
        expect(again.el("#sourceFile-again").hidden).toBe(false);
        expect(again.warn()).toBe(true);
        expect(JSON.parse(data.get(slot)).changes.sourceFile).toEqual({ before: [], after: ["list.csv"] });
        choose(again, [{ name: "other.csv" }]);
        choose(again, []);
        expect(data.has(slot)).toBe(false);
        expect(boot(form(fields), data).el("#sourceFile-again").hidden).toBe(true);
    });

    test.each([["Reset", "#round-form-reset"], ["Cancel", "#round-form-cancel"]])("%s drops the wanted file", (_, button) => {
        const data = new Map();
        choose(boot(form(fields), data), [{ name: "list.csv" }]);
        const page = boot(form(fields), data);
        page.win.confirm = () => true;
        page.el(button).click();
        expect(data.has(slot)).toBe(false);
        expect(boot(form(fields), data).el("#sourceFile-again").hidden).toBe(true);
    });

    test("an input without other descriptions loses the attribute with the hint", () => {
        const bare = fields.replace(' aria-describedby="sourceFile-help"', "");
        const data = new Map();
        choose(boot(form(bare), data), [{ name: "list.csv" }]);
        const page = boot(form(bare), data);
        expect(page.el('[name="sourceFile"]').getAttribute("aria-describedby")).toBe("sourceFile-again");
        choose(page, [{ name: "list.csv" }]);
        expect(page.el('[name="sourceFile"]').hasAttribute("aria-describedby")).toBe(false);
    });

    test("names the hint once when the input already does", () => {
        const named = fields.replace('aria-describedby="sourceFile-help"', 'aria-describedby="sourceFile-again sourceFile-help"');
        const data = new Map();
        choose(boot(form(named), data), [{ name: "list.csv" }]);
        const page = boot(form(named), data);
        expect(page.el('[name="sourceFile"]').getAttribute("aria-describedby")).toBe("sourceFile-help sourceFile-again");
    });
});

describe("F32: the upload period", () => {
    const fields = (saveAnyway = "") => '<input type="hidden" name="uploadRuleShown" value="true">' +
        '<input type="radio" name="uploadRule" value="none" checked>' +
        '<input type="radio" name="uploadRule" value="contest" disabled>' +
        '<input type="radio" name="uploadRule" value="custom">' +
        '<input type="date" name="uploadFirstDay" value=""><input type="date" name="uploadLastDay" value="">' +
        saveAnyway;
    const custom = page => {
        page.el('[name="uploadRule"][value="custom"]').checked = true;
        page.event(page.el('[name="uploadRule"][value="custom"]'), "change");
    };

    test("a changed rule or day warns, and its revert does not", () => {
        const page = boot(form(fields()));
        expect(page.warn()).toBe(false);
        custom(page);
        expect(page.warn()).toBe(true);
        expect(JSON.parse(page.data.get(slot)).changes.uploadRule).toEqual({ before: ["none"], after: ["custom"] });
        page.el('[name="uploadRule"][value="none"]').checked = true;
        page.event(page.el('[name="uploadRule"][value="none"]'), "change");
        expect(page.warn()).toBe(false);
        ["uploadFirstDay", "uploadLastDay"].forEach(name => {
            page.change(`[name="${name}"]`, "2026-05-01");
            expect(page.warn()).toBe(true);
            page.change(`[name="${name}"]`, "");
            expect(page.warn()).toBe(false);
        });
        expect(page.data.get(slot)).toBeUndefined();
    });

    test("a draft restores the custom range, and not the hidden flag", () => {
        const data = new Map();
        const first = boot(form(fields()), data);
        custom(first);
        first.change('[name="uploadFirstDay"]', "2026-05-01");
        first.change('[name="uploadLastDay"]', "2026-05-31");
        expect(data.get(slot)).not.toContain("uploadRuleShown");
        const reload = boot(form(fields()), data);
        expect(reload.el('[name="uploadRule"][value="custom"]').checked).toBe(true);
        expect(reload.el('[name="uploadRule"][value="none"]').checked).toBe(false);
        expect(reload.el('[name="uploadFirstDay"]').value).toBe("2026-05-01");
        expect(reload.el('[name="uploadLastDay"]').value).toBe("2026-05-31");
        expect(reload.el("#round-draft-restored").hidden).toBe(false);
        expect(reload.warn()).toBe(true);
    });

    test("Save anyway, shown after a refused top N, warns when ticked", () => {
        const box = '<input type="checkbox" name="uploadSaveAnyway" value="true">';
        const page = boot(form(fields(box), true));
        page.el('[name="uploadSaveAnyway"]').checked = true;
        page.event(page.el('[name="uploadSaveAnyway"]'), "change");
        expect(page.warn()).toBe(true);
        expect(JSON.parse(page.data.get(slot)).changes.uploadSaveAnyway).toEqual({ before: [], after: ["true"] });
    });

    test("a draft's Save anyway tick is never restored on a page that isn't refused", () => {
        const box = '<input type="checkbox" name="uploadSaveAnyway" value="true">';
        const data = new Map();
        const refused = boot(form(fields(box), true), data);
        refused.el('[name="uploadSaveAnyway"]').checked = true;
        refused.event(refused.el('[name="uploadSaveAnyway"]'), "change");
        expect(data.get(slot)).toContain("uploadSaveAnyway");
        const reload = boot(form(fields(box)), data);
        expect(reload.el('[name="uploadSaveAnyway"]').checked).toBe(false);
        expect(reload.warn()).toBe(false);
        expect(data.has(slot)).toBe(false);
    });

    test("a saved rule whose radio is now disabled is not restored, and the page's rule stays", () => {
        const enabled = fields().replace(' disabled>', ">");
        const data = new Map();
        const first = boot(form(enabled), data);
        first.el('[name="uploadRule"][value="contest"]').checked = true;
        first.event(first.el('[name="uploadRule"][value="contest"]'), "change");
        first.change('[name="uploadFirstDay"]', "2026-05-01");
        const reload = boot(form(fields()), data);
        expect(reload.el('[name="uploadRule"][value="none"]').checked).toBe(true);
        expect(reload.el('[name="uploadRule"][value="contest"]').checked).toBe(false);
        expect(reload.el('[name="uploadFirstDay"]').value).toBe("2026-05-01");
        expect(JSON.parse(data.get(slot)).changes.uploadRule).toBeUndefined();
    });
});

test("a script's change before the admin touches the form is the page settling: no warning; after a touch it counts [2026-12-02]", () => {
    const page = boot(form('<input name="name" value="Original"><select name="distribution"><option value="0" selected>All</option><option value="2">2</option></select>'));
    // a script changes a value and announces it, the form untouched (the cut list loaded in place, a Tom Select starting)
    page.el('[name="distribution"]').value = "2";
    page.el('[name="distribution"]').dispatchEvent(new page.win.Event("change", { bubbles: true }));
    expect(page.warn()).toBe(false);
    expect(page.data.has(slot)).toBe(false);
    // the admin presses a key in the form; then a script's change (as when a source left clears its category) counts
    page.el('[name="name"]').dispatchEvent(new page.win.Event("keydown", { bubbles: true }));
    page.el('[name="distribution"]').value = "0";
    page.el('[name="distribution"]').dispatchEvent(new page.win.Event("change", { bubbles: true }));
    expect(page.warn()).toBe(true);
});

test("leaving with unsaved edits past the browser's question drops the stored draft; Back to the cached page saves it again [2026-12-02]", () => {
    const page = boot(form('<input name="name" value="Original">'));
    page.change('[name="name"]', "Draft");
    expect(page.data.has(slot)).toBe(true);
    // a reload or a link, after "Leave": the stored draft goes
    page.win.dispatchEvent(new page.win.PageTransitionEvent("pagehide", { persisted: false }));
    expect(page.data.has(slot)).toBe(false);
    // the same page kept in the back/forward cache and shown again: its fields still have the edit, kept as the draft
    page.win.dispatchEvent(new page.win.PageTransitionEvent("pagehide", { persisted: true }));
    page.win.dispatchEvent(new page.win.PageTransitionEvent("pageshow", { persisted: true }));
    expect(page.data.get(slot)).toContain("Draft");
    expect(page.warn()).toBe(true);
});

test("a save under way keeps the draft when the page goes", () => {
    const page = boot(form('<input name="name" value="Original"><button type="submit">Save</button>'));
    page.change('[name="name"]', "Draft");
    page.el("form").dispatchEvent(new page.win.Event("submit", { bubbles: true, cancelable: true }));
    page.win.dispatchEvent(new page.win.PageTransitionEvent("pagehide", { persisted: false }));
    expect(page.data.get(slot)).toContain("Draft");
});

// The round's header as round/menu renders it (design D, step 3): a section named by its h1, its state line with Start's form
// (the CSRF field, the round, this page as its origin) and the menu's tabs, the current one text (aria-current), the
// others links to the round's other pages. `from`: the page it is on; `current`: that page's tab.
const roundHeader = ({ from, current }) => {
    const tab = (id, label, href) => id === current
        ? `<li class="wlx-setup-step wlx-round-header-menu-item wlx-setup-current" data-tab="${id}"><span id="round-header-tab-${id}" class="wlx-round-header-menu-text" aria-current="page">${label}</span></li>`
        : `<li class="wlx-setup-step wlx-round-header-menu-item" data-tab="${id}"><a href="${href}" id="round-header-tab-${id}" class="wlx-round-header-menu-link">${label}</a></li>`;
    return `
      <section class="wlx-round-header mb-3" id="round-header" aria-labelledby="round-header-name">
        <div class="mb-1 fs-3 lh-sm wlx-round-header-heading"><h1 class="h3 mb-0 d-inline wlx-round-header-name" id="round-header-name">Round 7</h1></div>
        <div class="wlx-round-header-status" id="round-header-status">
          <p class="mb-0 wlx-round-header-state-line"><span id="round-header-state">Inactive</span></p>
          <div class="wlx-round-header-actions">
            <div id="round-header-start-stop"><form method="post" action="/admin/setround" id="round-header-set-active-form-7">
              <input type="hidden" name="csrfToken" value="csrf-header">
              <input type="hidden" name="currentId" value="7"><input type="hidden" name="parentId" value="1">
              <input type="hidden" name="setActive" value="true"><input type="hidden" name="from" value="${from}">
              <button type="submit">Start the round</button></form></div>
            <form method="post" action="/admin/rounds/7/release-freeze" id="round-header-release" class="d-inline">
              <input type="hidden" name="csrfToken" value="csrf-header"><input type="hidden" name="from" value="${from}">
              <button type="submit" aria-describedby="round-header-state">Release</button></form>
          </div>
        </div>
        <nav class="wlx-round-header-menu" id="round-header-menu" aria-label="The round's pages" data-setup="false">
          <ul class="wlx-setup-steps wlx-round-header-menu-list">
            ${tab("rules", "File rules", "/admin/rounds/edit?id=7&amp;contestId=1&amp;from=" + from)}
            ${tab("files", "Matching files", "/admin/rounds/7/files")}
            ${tab("jurors", "Jurors and voting", "/admin/rounds/7/jurors?type=binary")}
            ${tab("stat", "Statistics", "/roundstat/7?type=binary")}
          </ul>
        </nav>
      </section>`;
};

/** The submits and left clicks that reached the window of `page` without being cancelled: the action was sent, past
  * every handler of the page, and not swallowed (an "asks" whose action never happened would prove nothing).
  */
const sentActions = page => {
    const sent = [];
    page.win.addEventListener("submit", e => { if (!e.defaultPrevented) sent.push("submit " + e.target.id); });
    page.win.addEventListener("click", e => {
        const link = e.target.closest && e.target.closest("a[href]");
        if (link && !e.defaultPrevented) sent.push("click " + link.id);
    });
    return sent;
};

// The round form under the round's header: its Start or Stop (and root's release and abandon) post outside the round
// form and land back on it (from=form); its tabs are links to the round's other pages, as the form's Round info and Round
// files links were; its own tab, File rules, is text. The round form keeps no draft past the browser's question (no
// data-round-draft-keep): with unsaved edits both ask, as any other way off the page; "Leave" drops the draft.
describe("the round form under the round's header", () => {
    const headed = fields => roundHeader({ from: "form", current: "rules" }) + form(fields);
    const url = "https://jury.example/admin/rounds/edit?id=7&contestId=1";
    const leave = page => page.win.dispatchEvent(new page.win.PageTransitionEvent("pagehide", { persisted: false }));
    // a click as a person makes it, its navigation stopped after the draft's handlers (and sentActions) have seen it
    // (jsdom would only log it)
    const click = (page, selector) => {
        page.win.addEventListener("click", e => e.preventDefault(), { once: true });
        page.el(selector).dispatchEvent(new page.win.MouseEvent("click", { bubbles: true, cancelable: true, button: 0 }));
    };
    // edited, the actions that reach the window recorded: the guard has no handler that lets a form outside the round
    // form, or a link, go without the question, so an "asks" here is the question the edit raised, standing through an
    // action that was sent (not swallowed by a handler of the page) and that set no skip (a skip would answer `false`)
    const edited = () => {
        const page = boot(headed('<input name="name" value="Original">'), new Map(), url);
        page.change('[name="name"]', "Draft");
        return { page, sent: sentActions(page) };
    };

    test("is the header round/menu renders: outside the round form, its own tab text, no link", () => {
        const page = boot(headed('<input name="name" value="Original">'), new Map(), url);
        expect(page.el("#round-form #round-header")).toBeNull();
        expect(page.el("#round-header-tab-rules").tagName).toBe("SPAN");
        expect(page.el("#round-header-tab-rules").getAttribute("aria-current")).toBe("page");
        expect(page.el("#round-header-set-active-form-7 [name=csrfToken]")).not.toBeNull();
    });

    test.each([
        ["Start", "#round-header-set-active-form-7"],
        ["root's release", "#round-header-release"]
    ])("a header button (%s) pressed with unsaved edits asks, and after Leave the form opens again with its saved values", (_, selector) => {
        const { page, sent } = edited();
        page.event(page.el(selector), "submit");
        expect(sent).toEqual(["submit " + page.el(selector).id]);
        expect(page.warn()).toBe(true);
        leave(page);
        expect(page.data.has(slot)).toBe(false);
        const landed = boot(headed('<input name="name" value="Original">'), page.data, url);
        expect(landed.el('[name="name"]').value).toBe("Original");
        expect(landed.el("#round-draft-restored").hidden).toBe(true);
    });

    test.each([
        ["Matching files", "#round-header-tab-files"],
        ["Statistics", "#round-header-tab-stat"]
    ])("a tab followed with unsaved edits asks (%s), as the form's other links", (_, selector) => {
        const { page, sent } = edited();
        click(page, selector);
        expect(sent).toEqual(["click " + page.el(selector).id]);
        expect(page.warn()).toBe(true);
        leave(page);
        expect(page.data.has(slot)).toBe(false);
    });

    test("without edits, neither a header button nor a tab asks", () => {
        const page = boot(headed('<input name="name" value="Original">'), new Map(), url);
        const sent = sentActions(page);
        page.event(page.el("#round-header-set-active-form-7"), "submit");
        click(page, "#round-header-tab-files");
        expect(sent).toEqual(["submit round-header-set-active-form-7", "click round-header-tab-files"]);
        expect(page.warn()).toBe(false);
    });
});

// "Jurors and voting" of a round given out (docs/plans/2026-12-04-jurors-and-voting.md, part 2): its texts' form, one
// form of several on the page, guarded by the same script under its own key (controllers.RoundFormDraft.textsKey). Its
// draft is kept when the page is left past the browser's question (data-round-draft-keep): Pause/Resume and the
// sections' previews come back to this page, which restores the typed texts, so they don't ask (part 2's fix wave).
describe("the texts' form of Jurors and voting", () => {
    const textsKey = "0d8a5f39-2c1e-3f0b-9a51-6f1d2b7e4c90";
    const textsSlot = "wlxjury:round-draft:" + textsKey;
    const pageUrl = "https://jury.example/admin/rounds/7/jurors?type=binary";
    const texts = ({ directions = "Stored directions", note = "", deadline = "2026-12-01", refused = false } = {}) => `
      <nav><form method="post" action="/logout" id="sign-out"><button type="submit">Sign out</button></form>
        <a id="elsewhere" href="/admin/rounds/7/files">Round files</a></nav>
      <div id="round-frame"><div class="wlx-round-content"><div id="round-jurors">
      <a id="reassign" href="/admin/rounds/7/jurors?type=binary&amp;reassign=11#round-jurors-reassign">⇄</a>
      <a id="cancel" href="/admin/rounds/7/jurors?type=binary#round-jurors-add">Cancel</a>
      <a id="anchor" href="#round-jurors-texts">Texts</a>
      <a id="new-tab" href="/admin/rounds/7/jurors?add=12" target="_blank">Add</a>
      <form method="get" action="/admin/rounds/7/jurors#round-jurors-add" id="round-juror-add-choose"><button type="submit">Add juror…</button></form>
      <form method="post" action="/admin/rounds/7/add-juror" id="round-juror-add-form"><button type="submit">Confirm</button></form>
      <form method="post" action="/admin/rounds/7/jurors/texts" id="round-texts-save" data-round-draft-key="${textsKey}" data-round-draft-keep="round-frame">
        <input type="hidden" name="csrfToken" value="csrf-fresh">
        <div id="round-draft-restored" role="status" hidden>Restored your unsaved changes from this tab.</div>
        ${refused ? '<div id="round-texts-errors" data-round-draft-refused></div>' : ""}
        <textarea name="directions">${directions}</textarea>
        <textarea name="coordinatorNote">${note}</textarea>
        <input type="date" name="deadline" min="2000-01-01" max="2099-12-31" value="${deadline}">
        <button type="submit">Save</button>
        <button type="button" id="round-texts-reset" data-round-draft-reset data-reset-url="#texts-reset" data-reset-confirm="Discard draft?" hidden>Reset form</button>
      </form>
      <form method="post" action="/round/setrounduser" id="set-active-form-11"><input type="hidden" name="currentId" value="11"><button type="submit">Pause</button></form>
      </div></div></div>`;
    const leave = page => page.win.dispatchEvent(new page.win.PageTransitionEvent("pagehide", { persisted: false }));
    const bootPage = (html, data = new Map()) => boot(html, data, pageUrl);
    // a click as a person makes it (`prevented`: a handler of the page cancels it); its navigation stopped after the
    // draft's handler has seen it (jsdom would only log it)
    const click = (page, selector, { prevented = false, ...init } = {}) => {
        const link = page.el(selector);
        if (prevented) link.addEventListener("click", e => e.preventDefault(), { once: true });
        page.win.addEventListener("click", e => e.preventDefault(), { once: true });
        link.dispatchEvent(new page.win.MouseEvent("click", { bubbles: true, cancelable: true, button: 0, ...init }));
    };
    const typed = (url = pageUrl) => {
        const page = boot(texts(), new Map(), url);
        page.change('[name="directions"]', "Typed directions");
        return page;
    };

    test("keeps the typed texts under its own key, never the token, and asks before the page is left", () => {
        const page = bootPage(texts());
        expect(page.warn()).toBe(false);
        page.change('[name="directions"]', "Typed directions");
        page.change('[name="deadline"]', "2026-12-24");
        expect(page.warn()).toBe(true);
        const stored = page.data.get(textsSlot);
        expect(stored).toContain("Typed directions");
        expect(stored).toContain("2026-12-24");
        expect(stored).not.toContain("csrf-fresh");
        expect(page.data.has(slot)).toBe(false);
        // a reload, Back, closing the tab: the browser asks, each time
        expect(page.warn()).toBe(true);
    });

    test.each([
        ["Pause/Resume", "#set-active-form-11"],
        ["a preview's GET form", "#round-juror-add-choose"],
        ["a confirm", "#round-juror-add-form"]
    ])("does not ask when the page's own form is sent (%s), and keeps the draft", (_, selector) => {
        const page = typed();
        page.event(page.el(selector), "submit");
        expect(page.warn()).toBe(false);
        leave(page);
        expect(page.data.get(textsSlot)).toContain("Typed directions");
        const again = bootPage(texts(), page.data);
        expect(again.el('[name="directions"]').value).toBe("Typed directions");
        // the question is back for the page shown again
        expect(again.warn()).toBe(true);
    });

    test.each([
        ["Reassign files…", "#reassign"],
        ["Cancel", "#cancel"]
    ])("does not ask when a link to the page's own address is followed (%s), and keeps the draft", (_, selector) => {
        // the page with a preview open (Cancel's address differs from it by its query)
        const page = typed(pageUrl + "&add=12");
        click(page, selector);
        expect(page.warn()).toBe(false);
        leave(page);
        expect(page.data.get(textsSlot)).toContain("Typed directions");
    });

    test("still asks for a link elsewhere, a sign-out form, a link only to a #fragment, a new tab, or a cancelled submit", () => {
        const page = typed();
        click(page, "#elsewhere");
        expect(page.warn()).toBe(true);
        page.event(page.el("#sign-out"), "submit");
        expect(page.warn()).toBe(true);
        // no navigation: a skipped question would be skipped for the next real departure
        click(page, "#anchor");
        expect(page.warn()).toBe(true);
        click(page, "#new-tab");
        expect(page.warn()).toBe(true);
        click(page, "#reassign", { ctrlKey: true });
        expect(page.warn()).toBe(true);
        click(page, "#cancel", { prevented: true });
        expect(page.warn()).toBe(true);
        // a repeat submit-once.js (or the preview's hold) cancels
        const confirm = page.el("#round-juror-add-form");
        confirm.addEventListener("submit", e => e.preventDefault(), { once: true });
        page.event(confirm, "submit");
        expect(page.warn()).toBe(true);
    });

    test("stores the draft again before skipping: after a sign-out that was not followed (Stay), Pause keeps the text", () => {
        const page = typed();
        // the sign-out's submit forgot the tab's drafts (sign-out-drafts.js); the browser asked, the admin stayed
        page.event(page.el("#sign-out"), "submit");
        page.data.delete(textsSlot);
        expect(page.warn()).toBe(true);
        page.event(page.el("#set-active-form-11"), "submit");
        expect(page.data.get(textsSlot)).toContain("Typed directions");
        expect(page.warn()).toBe(false);
        leave(page);
        expect(bootPage(texts(), page.data).el('[name="directions"]').value).toBe("Typed directions");
    });

    test("still asks for the page's own forms and links in a tab whose storage refuses the draft", () => {
        const data = new Map();
        const page = boot(texts(), data, pageUrl + "&add=12");
        Object.defineProperty(page.win, "sessionStorage", {
            value: { getItem: () => null, setItem: () => { throw new Error("quota"); }, removeItem: () => {} }
        });
        page.change('[name="directions"]', "Typed directions");
        page.event(page.el("#set-active-form-11"), "submit");
        expect(page.warn()).toBe(true);
        click(page, "#cancel");
        expect(page.warn()).toBe(true);
    });

    test("asks for the page's own forms and links where nothing is typed: no question at all", () => {
        const page = bootPage(texts());
        page.event(page.el("#set-active-form-11"), "submit");
        click(page, "#reassign");
        expect(page.warn()).toBe(false);
    });

    test("left past the browser's question (a link elsewhere, a reload), the page shown again has the typed texts and says so", () => {
        const page = bootPage(texts());
        page.change('[name="directions"]', "Typed directions");
        page.change('[name="coordinatorNote"]', "Typed note");
        click(page, "#elsewhere");
        expect(page.warn()).toBe(true);
        leave(page);
        expect(page.data.get(textsSlot)).toContain("Typed directions");
        const again = bootPage(texts(), page.data);
        expect(again.el('[name="directions"]').value).toBe("Typed directions");
        expect(again.el('[name="coordinatorNote"]').value).toBe("Typed note");
        expect(again.el('[name="deadline"]').value).toBe("2026-12-01");
        expect(again.el("#round-draft-restored").hidden).toBe(false);
        expect(again.el("#round-texts-save").hasAttribute("data-round-draft-restored")).toBe(true);
        expect(again.warn()).toBe(true);
        expect(again.el("#round-texts-reset").hidden).toBe(false);
        expect(again.el("#round-texts-reset").disabled).toBe(false);
    });

    test("its Reset discards the draft and loads the stored texts", () => {
        const data = new Map();
        boot(texts(), data).change('[name="directions"]', "Typed directions");
        const page = boot(texts(), data);
        expect(page.el('[name="directions"]').value).toBe("Typed directions");
        page.win.confirm = jest.fn().mockReturnValue(true);
        page.el("#round-texts-reset").click();
        expect(page.win.confirm).toHaveBeenCalledWith("Discard draft?");
        expect(page.win.location.hash).toBe("#texts-reset");
        expect(data.has(textsSlot)).toBe(false);
        expect(page.warn()).toBe(false);
        const reopened = boot(texts(), data);
        expect(reopened.el('[name="directions"]').value).toBe("Stored directions");
        expect(reopened.el("#round-draft-restored").hidden).toBe(true);
    });

    test("Save keeps the draft until the receipt of its own key clears it; the saved page has no note", () => {
        const data = new Map([[slot, "the round form's draft"]]);
        const page = boot(texts(), data);
        page.change('[name="directions"]', "Typed directions");
        page.el("#round-texts-save").dispatchEvent(new page.win.Event("submit", { bubbles: true, cancelable: true }));
        expect(page.warn()).toBe(false);
        leave(page);
        expect(data.get(textsSlot)).toContain("Typed directions");
        const saved = boot('<span hidden data-round-draft-saved="' + textsKey + '"></span>' +
            texts({ directions: "Typed directions" }), data);
        expect(data.has(textsSlot)).toBe(false);
        expect(data.get(slot)).toBe("the round form's draft");
        expect(saved.el('[name="directions"]').value).toBe("Typed directions");
        expect(saved.el("#round-draft-restored").hidden).toBe(true);
        expect(saved.warn()).toBe(false);
    });

    test("a refused save shows the values the server echoed, without the note, and keeps the draft", () => {
        const page = boot(texts());
        page.change('[name="directions"]', "x".repeat(2001));
        page.el("#round-texts-save").dispatchEvent(new page.win.Event("submit", { bubbles: true, cancelable: true }));
        leave(page);
        const refused = boot(texts({ directions: "x".repeat(2001), refused: true }), page.data);
        expect(refused.el('[name="directions"]').value).toBe("x".repeat(2001));
        expect(refused.el("#round-draft-restored").hidden).toBe(true);
        expect(refused.warn()).toBe(true);
        expect(refused.el("#round-texts-reset").disabled).toBe(false);
        expect(page.data.get(textsSlot)).toContain("x".repeat(2001));
    });

    test("another key's draft (another round, another account) is not restored here", () => {
        const data = new Map();
        const other = texts().replace(textsKey, otherKey);
        boot(other, data).change('[name="directions"]', "Another round's directions");
        const page = boot(texts(), data);
        expect(page.el('[name="directions"]').value).toBe("Stored directions");
        expect(page.el("#round-draft-restored").hidden).toBe(true);
        expect(page.warn()).toBe(false);
    });
});

// "Jurors and voting" in the round's frame (round/frame; part A of docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md):
// the bar of rounds, the round's header (design D, step 3) and the tab's help line, then the tab's content
// (#round-jurors); #round-frame is the element whose forms come back to this page (data-round-draft-keep). The header's
// Start or Stop and root's release land back here (from=jurors), so with typed texts they ask nothing and keep the
// draft, as Pause/Resume does; its own tab is text, nothing to follow; a tab to another page, and another round's
// Jurors and voting in the bar of rounds, are real departures and ask, the draft kept past the question as for any way
// off this page.
describe("Jurors and voting in the round's frame", () => {
    const textsKey = "0d8a5f39-2c1e-3f0b-9a51-6f1d2b7e4c90";
    const textsSlot = "wlxjury:round-draft:" + textsKey;
    const pageUrl = "https://jury.example/admin/rounds/7/jurors?type=binary";
    const headed = () => `
      <div id="round-frame" class="wlx-round-frame" data-tab="jurors">
      <nav id="round-stat-rounds" class="wlx-round-tabs"><ul class="pagination">
        <li class="page-item active" data-round="7"><a class="page-link" href="/admin/rounds/7/jurors?type=binary" aria-current="page">Round 7</a></li>
        <li class="page-item" data-round="8"><a class="page-link" id="bar-round-8" href="/admin/rounds/8/jurors?type=binary">Round 8</a></li>
      </ul></nav>
      ${roundHeader({ from: "jurors", current: "jurors" })}
      <p id="round-tab-help"></p>
      <div class="wlx-round-content"><div id="round-jurors">
      <form method="post" action="/admin/rounds/7/jurors/texts" id="round-texts-save" data-round-draft-key="${textsKey}" data-round-draft-keep="round-frame">
        <input type="hidden" name="csrfToken" value="csrf-fresh">
        <div id="round-draft-restored" role="status" hidden>Restored your unsaved changes from this tab.</div>
        <textarea name="directions">Stored directions</textarea>
        <button type="submit">Save</button>
      </form>
      </div></div>
      </div>`;
    const leave = page => page.win.dispatchEvent(new page.win.PageTransitionEvent("pagehide", { persisted: false }));
    const click = (page, selector) => {
        page.win.addEventListener("click", e => e.preventDefault(), { once: true });
        page.el(selector).dispatchEvent(new page.win.MouseEvent("click", { bubbles: true, cancelable: true, button: 0 }));
    };
    const typed = () => {
        const page = boot(headed(), new Map(), pageUrl);
        page.change('[name="directions"]', "Typed directions");
        expect(page.warn()).toBe(true);
        return { page, sent: sentActions(page) };
    };

    test.each([
        ["Start", "#round-header-set-active-form-7"],
        ["root's release", "#round-header-release"]
    ])("a header button (%s) lands back here: it asks nothing, and the page shown again has the typed texts", (_, selector) => {
        const { page, sent } = typed();
        page.event(page.el(selector), "submit");
        expect(sent).toEqual(["submit " + page.el(selector).id]);
        // the guard ran for this action and skipped the question: a question was there before it
        expect(page.warn()).toBe(false);
        leave(page);
        expect(page.data.get(textsSlot)).toContain("Typed directions");
        const again = boot(headed(), page.data, pageUrl);
        expect(again.el('[name="directions"]').value).toBe("Typed directions");
        expect(again.el("#round-draft-restored").hidden).toBe(false);
    });

    test("its own tab is text: nothing to follow", () => {
        const page = boot(headed(), new Map(), pageUrl);
        expect(page.el("#round-header-tab-jurors").tagName).toBe("SPAN");
        expect(page.el("#round-header-tab-jurors").getAttribute("aria-current")).toBe("page");
        expect(page.el("#round-header-tab-jurors").closest("a")).toBeNull();
    });

    test.each([
        ["File rules", "#round-header-tab-rules"],
        ["Matching files", "#round-header-tab-files"],
        ["Statistics", "#round-header-tab-stat"],
        ["the bar's another round", "#bar-round-8"]
    ])("a tab to another page (%s) asks, and the draft is kept past the question", (_, selector) => {
        const { page, sent } = typed();
        click(page, selector);
        expect(sent).toEqual(["click " + page.el(selector).id]);
        expect(page.warn()).toBe(true);
        leave(page);
        expect(page.data.get(textsSlot)).toContain("Typed directions");
    });

    test("without typed texts, neither a header button nor a tab asks", () => {
        const page = boot(headed(), new Map(), pageUrl);
        page.event(page.el("#round-header-set-active-form-7"), "submit");
        click(page, "#round-header-tab-files");
        expect(page.warn()).toBe(false);
    });
});

// File rules of a round given out (task B5 of docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md): four sections,
// each its own form under its own key (controllers.RoundFormDraft.sectionKey), each guarded by the same script. A form
// of the page (inside #round-frame, data-round-draft-home: another section's Save, a header button, Reset form) comes
// back to File rules, so the other sections' typed text is kept as their drafts and restored there, with no question;
// leaving the page otherwise (a link elsewhere, a reload) asks, and "Leave" drops the drafts, as the one form does.
describe("File rules of a round given out: one draft per section's form", () => {
    const nameKey = "1b6a3881-71e8-36df-8d1b-4af0801b6ae2";
    const coiKey = "2b6a3881-71e8-36df-8d1b-4af0801b6ae2";
    const newKey = "3b6a3881-71e8-36df-8d1b-4af0801b6ae2";
    const slotOf = k => "wlxjury:round-draft:" + k;
    const pageUrl = "https://jury.example/admin/rounds/7/rules?type=binary";
    const section = (id, key, fields, { refused = false } = {}) => `
      <section id="round-rules-${id}"><h2 id="round-rules-${id}-heading">${id}</h2>
      <form method="post" action="/admin/rounds/save?type=binary" id="round-rules-${id}-form" aria-labelledby="round-rules-${id}-heading"
            data-round-draft-key="${key}" data-round-draft-home="round-frame" autocomplete="off">
        <input type="hidden" name="csrfToken" value="csrf-fresh"><input type="hidden" name="section" value="${id}">
        <div role="status" id="round-rules-${id}-draft-restored" data-round-draft-notice hidden>Restored</div>
        ${refused ? '<div id="round-form-errors"></div>' : ""}
        ${fields}
        <button type="submit" id="round-rules-${id}-save">Save</button>
        <button type="button" id="round-rules-${id}-reset" data-round-draft-reset data-reset-url="#reset-${id}"
                data-reset-confirm="Discard draft?" hidden>Reset form</button>
      </form></section>`;
    const rules = ({ name = "Stored", refused = false, receipt = null } = {}) => `
      ${receipt ? `<span hidden data-round-draft-saved="${receipt}"></span>` : ""}
      <nav><a id="elsewhere" href="/admin/rounds?contestId=1">Rounds</a></nav>
      <div id="round-frame">
        <form method="post" action="/admin/setround" id="round-header-set-active-form-7"><button type="submit">Stop</button></form>
        ${section("name", nameKey, `<input name="name" value="${name}">`, { refused })}
        ${section("coi", coiKey, '<input type="checkbox" name="excludeCoi" value="true">')}
        ${section("new-files", newKey, '<textarea name="fileList"></textarea>')}
      </div>`;
    const leave = page => page.win.dispatchEvent(new page.win.PageTransitionEvent("pagehide", { persisted: false }));
    const click = (page, selector) => {
        page.win.addEventListener("click", e => e.preventDefault(), { once: true });
        page.el(selector).dispatchEvent(new page.win.MouseEvent("click", { bubbles: true, cancelable: true, button: 0 }));
    };
    const typed = () => {
        const page = boot(rules(), new Map(), pageUrl);
        page.change('[name="name"]', "Typed name");
        page.change('[name="fileList"]', "File:Typed.jpg");
        return page;
    };

    test("keeps each section's typed text under its own key, and asks before the page is left", () => {
        const page = typed();
        expect(page.data.get(slotOf(nameKey))).toContain("Typed name");
        expect(page.data.get(slotOf(nameKey))).not.toContain("File:Typed.jpg");
        expect(page.data.get(slotOf(newKey))).toContain("File:Typed.jpg");
        expect(page.data.has(slotOf(coiKey))).toBe(false);
        expect(page.warn()).toBe(true);
    });

    test("a section's own Save asks nothing; the other section's text is kept and restored on File rules again, the saved one cleared by its receipt", () => {
        const page = typed();
        page.event(page.el("#round-rules-name-form"), "submit");
        expect(page.warn()).toBe(false);
        leave(page);
        expect(page.data.get(slotOf(newKey))).toContain("File:Typed.jpg");
        const landed = boot(rules({ name: "Typed name", receipt: nameKey }), page.data, pageUrl);
        expect(page.data.has(slotOf(nameKey))).toBe(false);
        expect(landed.el('[name="fileList"]').value).toBe("File:Typed.jpg");
        expect(landed.el("#round-rules-new-files-draft-restored").hidden).toBe(false);
        expect(landed.el("#round-rules-name-draft-restored").hidden).toBe(true);
        expect(landed.el('[name="name"]').value).toBe("Typed name");
        expect(landed.warn()).toBe(true);
    });

    test("a refused section's Save shows what the server echoed with its errors, and the other section's draft comes back", () => {
        const page = typed();
        page.event(page.el("#round-rules-name-form"), "submit");
        leave(page);
        const refused = boot(rules({ name: "Typed name", refused: true }), page.data, pageUrl);
        expect(refused.el('[name="name"]').value).toBe("Typed name");
        expect(refused.el("#round-rules-name-draft-restored").hidden).toBe(true);
        expect(refused.el('[name="fileList"]').value).toBe("File:Typed.jpg");
        expect(page.data.get(slotOf(nameKey))).toContain("Typed name");
    });

    test("a header button of the page asks nothing and keeps both drafts", () => {
        const page = typed();
        page.event(page.el("#round-header-set-active-form-7"), "submit");
        expect(page.warn()).toBe(false);
        leave(page);
        const again = boot(rules(), page.data, pageUrl);
        expect(again.el('[name="name"]').value).toBe("Typed name");
        expect(again.el('[name="fileList"]').value).toBe("File:Typed.jpg");
    });

    test("a section's Reset form discards its own draft only, and the reload keeps the other's without a question", () => {
        const page = typed();
        page.win.confirm = jest.fn().mockReturnValue(true);
        page.el("#round-rules-name-reset").click();
        expect(page.win.location.hash).toBe("#reset-name");
        expect(page.data.has(slotOf(nameKey))).toBe(false);
        expect(page.warn()).toBe(false);
        leave(page);
        const again = boot(rules(), page.data, pageUrl);
        expect(again.el('[name="name"]').value).toBe("Stored");
        expect(again.el('[name="fileList"]').value).toBe("File:Typed.jpg");
    });

    test("a link elsewhere asks, and \"Leave\" drops every section's draft, as the one form's", () => {
        const page = typed();
        click(page, "#elsewhere");
        expect(page.warn()).toBe(true);
        leave(page);
        expect(page.data.has(slotOf(nameKey))).toBe(false);
        expect(page.data.has(slotOf(newKey))).toBe(false);
    });

    test("without typed text nothing asks", () => {
        const page = boot(rules(), new Map(), pageUrl);
        page.event(page.el("#round-rules-coi-form"), "submit");
        expect(page.warn()).toBe(false);
    });
});
