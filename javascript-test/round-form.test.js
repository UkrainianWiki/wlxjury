"use strict";

// round-form.js: the round form's behaviour that mainAdmin.scala.html and editRound.scala.html
// held inline: the multiple selects, the previous rounds' filters, the distribution's choices,
// the conflicts of interest's confirmation and "Count new files" (the jurors' table is on "Jurors and voting").

const $ = require("jquery");
window.jQuery = $;
window.TomSelect = require("tom-select/dist/js/tom-select.complete.js");
window.wlxMultiSelect = require("../public/javascripts/multi-select").multiSelect;
const { init, texts } = require("../public/javascripts/round-form");

const TEXTS = {
    multiSelect: { selectAll: "Select all", none: "None selected", n: "selected", all: "All selected" },
    distribution: { all: "Each file to all jurors", some: "Each file to $X juror(s)" }
};

function page({ coiFiles = 0, texts = TEXTS, extra = "" } = {}) {
    document.body.innerHTML = `
      <script type="application/json" id="round-form-texts">${JSON.stringify(texts)}</script>
      <form id="round-form">
        <select id="previousRound" name="previousRound[]" multiple>
          <option value="1">Round 1 (binary)</option><option value="2">Round 2 (rated)</option>
        </select>
        <div id="prevRoundFilters" hidden>
          <div id="selectFilters" class="round1">select</div>
        </div>
        <select id="excludeRounds" name="excludeRounds[]" multiple>
          <option value="1">Round 1 (binary)</option><option value="2">Round 2 (rated)</option>
        </select>
        <select id="regions" name="regions[]" multiple><option value="07">Volyn</option></select>
        <select id="jurors" name="jurors[]" multiple>
          <option value="11">Ann</option><option value="12">Bob</option><option value="13">Cid</option>
        </select>
        <select id="distribution" name="distribution" disabled><option value="0">Each file to all jurors</option></select>
        <input type="checkbox" id="excludeCoi" name="excludeCoi" data-coi-round-files="${coiFiles}" data-coi-confirm="Take 2 out?">
        <button type="button" id="count-new-files" data-src="/admin/rounds/5/new-files-count">Count new files</button>
        <span id="new-files-count"></span>
        ${extra}
      </form>`;
    init(document);
}

// the hidden attribute, as the template renders it (no style attribute: the CSP's style-src)
const shown = id => !document.getElementById(id).hidden;
const options = () => Array.from(document.getElementById("distribution").options, o => [o.value, o.text]);

afterEach(() => {
    jest.restoreAllMocks();
    $(document).off();
});

describe("texts", () => {
    test("are read from the JSON data block, and are empty without one", () => {
        page();
        expect(texts(document)).toEqual(TEXTS);
        document.body.innerHTML = "";
        expect(texts(document)).toEqual({});
    });
});

describe("the round form", () => {
    test("makes its four multiple selects Tom Select dropdowns, with the texts", () => {
        page();
        expect(document.querySelectorAll(".wlx-multi")).toHaveLength(4);
        expect(document.querySelector("#jurors").tomselect).toBeDefined();
        // the rounds to leave out (V95): a dropdown with "Select all", sending its choice as the select's
        const exclude = document.querySelector("#excludeRounds").tomselect;
        expect(exclude).toBeDefined();
        expect(exclude.dropdown.querySelector(".wlx-select-all .form-check-label").textContent).toBe("Select all");
        exclude.addItem("2");
        expect($("#excludeRounds").val()).toEqual(["2"]);
        // choosing rounds to leave out shows none of the previous rounds' filters
        expect(shown("prevRoundFilters")).toBe(false);
        expect(document.querySelector(".wlx-multi-summary").textContent).toBe("None selected");
    });

    test("leaves a locked multiple select as rendered: no Tom Select, still hidden and disabled", () => {
        document.body.innerHTML = `
          <form id="round-form">
            <select id="previousRound" name="previousRound[]" multiple disabled hidden data-wlx-locked>
              <option value="1" selected>Round 1 (binary)</option><option value="2">Round 2 (rated)</option>
            </select>
            <div id="previousRound_locked" class="form-control wlx-locked wlx-locked-values"><ul class="wlx-locked-list"><li>Round 1 (binary)</li></ul></div>
            <select id="regions" name="regions[]" multiple disabled hidden data-wlx-locked><option value="07">Volyn</option></select>
          </form>`;
        init(document);
        const prev = document.getElementById("previousRound");
        expect(document.querySelectorAll(".wlx-multi")).toHaveLength(0);
        expect(prev.tomselect).toBeUndefined();
        expect([prev.hidden, prev.disabled]).toEqual([true, true]);
        expect($("#previousRound").val()).toEqual(["1"]);
    });

    test("shows a binary previous round's selection filters, a rated one's none (its threshold is the cut control's)", () => {
        page();
        const prev = document.getElementById("previousRound").tomselect;
        prev.addItem("1");
        expect([shown("prevRoundFilters"), shown("selectFilters")]).toEqual([true, true]);
        prev.removeItem("1");
        prev.addItem("2");
        expect([shown("prevRoundFilters"), shown("selectFilters")]).toEqual([true, false]);
        prev.clear();
        expect(shown("prevRoundFilters")).toBe(false);
    });

    test("offers one distribution per number of jurors a file goes to, and keeps a choice that still fits", () => {
        page();
        const jurors = document.getElementById("jurors").tomselect;
        jurors.addItem("11");
        jurors.addItem("12");
        jurors.addItem("13");
        expect(document.getElementById("distribution").disabled).toBe(false);
        expect(options()).toEqual([["0", "Each file to all jurors"], ["1", "Each file to 1 juror(s)"], ["2", "Each file to 2 juror(s)"]]);
        $("#distribution").val("2");
        jurors.removeItem("13");
        expect(options()).toEqual([["0", "Each file to all jurors"], ["1", "Each file to 1 juror(s)"]]);
        $("#distribution").val("1");
        jurors.removeItem("12");
        expect(options()).toEqual([["0", "Each file to all jurors"]]);
        jurors.clear();
        expect(document.getElementById("distribution").disabled).toBe(true);
        expect(options()).toEqual([["0", "Each file to all jurors"]]);
    });

    test("asks before a save that takes conflicts of interest out of the round, and stops it on Cancel", () => {
        page({ coiFiles: 2 });
        const confirm = jest.spyOn(window, "confirm").mockReturnValue(false);
        const form = document.getElementById("round-form");
        document.getElementById("excludeCoi").checked = true;
        const submit = new Event("submit", { cancelable: true });
        form.dispatchEvent(submit);
        expect(confirm).toHaveBeenCalledWith("Take 2 out?");
        expect(submit.defaultPrevented).toBe(true);

        confirm.mockReturnValue(true);
        const again = new Event("submit", { cancelable: true });
        form.dispatchEvent(again);
        expect(again.defaultPrevented).toBe(false);
    });

    test("doesn't ask with the box unticked, or with no file to take out", () => {
        page({ coiFiles: 0 });
        const confirm = jest.spyOn(window, "confirm").mockReturnValue(false);
        document.getElementById("excludeCoi").checked = true;
        const submit = new Event("submit", { cancelable: true });
        document.getElementById("round-form").dispatchEvent(submit);
        expect(confirm).not.toHaveBeenCalled();
        expect(submit.defaultPrevented).toBe(false);
    });

    /** $.get's answer: done with `html`, or failed with `status`. */
    function answer({ html, status }) {
        const d = $.Deferred();
        if (status) d.reject({ status }); else d.resolve(html);
        return d.promise();
    }

    test("loads no jurors' table when a panel opens: the round form has none, they are on Jurors and voting", () => {
        // the panel of an older page, as the form had it
        page({ extra: '<div id="collapseJurors"><div id="round-stat-table" data-src="/roundstat/5/table">…</div></div>' });
        const get = jest.spyOn($, "get").mockImplementation(() => answer({ html: "<table></table>" }));
        $("#collapseJurors").trigger("show.bs.collapse");
        expect(get).not.toHaveBeenCalled();
        expect($("#round-stat-table").text()).toBe("…");
    });

    test("counts new files on request", () => {
        page();
        let result;
        jest.spyOn($, "getJSON").mockImplementation(url => {
            const d = $.Deferred();
            result = d;
            expect(url).toBe("/admin/rounds/5/new-files-count");
            return d.promise();
        });
        $("#count-new-files").trigger("click");
        expect($("#count-new-files").prop("disabled")).toBe(true);
        expect($("#new-files-count").text()).toBe("…");
        result.resolve({ count: 42 });
        expect($("#new-files-count").text()).toBe("42");
        expect($("#count-new-files").prop("disabled")).toBe(false);
    });

    test("shows the server's note beside the count (candidates with no recorded upload time yet)", () => {
        page();
        jest.spyOn($, "getJSON").mockImplementation(() => $.Deferred().resolve({ count: 3, note: "(and 2 more)" }).promise());
        $("#count-new-files").trigger("click");
        expect($("#new-files-count").text()).toBe("3 (and 2 more)");
    });
});

describe("a new round's criteria", () => {
    function criteriaPage(ratesDisabled = false) {
        document.body.innerHTML = `
          <form id="round-form">
            <select id="voteType" name="voteType"${ratesDisabled ? " disabled" : ""}>
              <option value="comments">Comments only</option><option value="binary">Yes/No</option><option value="rated">Rating</option>
            </select>
            <div id="round-criteria">
              <select name="criteria[0]"><option value=""></option><option value="6" selected>Technical quality</option></select>
              <select name="criteria[1]"><option value=""></option><option value="7" selected>Usefulness</option></select>
            </div>
          </form>`;
    }
    const box = () => document.getElementById("round-criteria");
    const disabled = () => Array.from(box().querySelectorAll("select"), s => s.disabled);
    const choose = value => {
        const voteType = document.getElementById("voteType");
        voteType.value = value;
        voteType.dispatchEvent(new Event("change"));
    };

    test("are shown and sent for a rated rating only", () => {
        criteriaPage();
        document.getElementById("voteType").value = "binary";
        init(document);
        expect([box().hidden, disabled()]).toEqual([true, [true, true]]);
        choose("rated");
        expect([box().hidden, disabled()]).toEqual([false, [false, false]]);
        expect(new FormData(document.getElementById("round-form")).getAll("criteria[0]")).toEqual(["6"]);
        choose("comments");
        expect([box().hidden, disabled()]).toEqual([true, [true, true]]);
        expect(new FormData(document.getElementById("round-form")).has("criteria[0]")).toBe(false);
    });

    test("stay as they are in an existing round, whose rating is fixed", () => {
        criteriaPage(true);
        document.getElementById("voteType").value = "binary";
        init(document);
        expect([box().hidden, disabled()]).toEqual([false, [false, false]]);
    });
});

describe("the vote type and the highest rate (2026-12-01)", () => {
    // as round/edit/ratingChoice renders them (bs.select, bs.inputType): the box's row is #maxRate_field
    function ratingPage({ voteType = "binary", max = "", locked = false, criteria = true } = {}) {
        const option = (value, text) => `<option value="${value}"${value === voteType ? " selected" : ""}>${text}</option>`;
        document.body.innerHTML = `
          <form id="round-form">
            <div class="row mb-3" id="voteType_field">
              <select id="voteType" name="voteType"${locked ? " disabled" : ""}>
                ${option("comments", "Comments only")}${option("binary", "Yes/No")}${option("rated", "Rating")}
              </select>
              ${locked ? `<input type="hidden" name="voteType" value="${voteType}">` : ""}
            </div>
            <div class="row mb-3" id="maxRate_field">
              <input type="number" id="maxRate" name="maxRate" min="3" max="20" step="1" value="${max}"${locked ? " readonly" : ""}
                aria-describedby="maxRate_help">
              <div class="form-text" id="maxRate_help">Rates go from 1 to this number (3–20).</div>
            </div>
            ${criteria ? `<div id="round-criteria"><select name="criteria[0]"><option value=""></option><option value="6">Technical quality</option></select></div>
            <div id="round-worst-mark"><input type="hidden" name="worstMarkShown" value="true">
              <input type="checkbox" id="worstMark" name="worstMark" value="true"></div>` : ""}
          </form>`;
        init(document);
    }
    const row = () => document.getElementById("maxRate_field");
    const max = () => document.getElementById("maxRate");
    const sent = () => new FormData(document.getElementById("round-form"));
    const choose = value => {
        const voteType = document.getElementById("voteType");
        voteType.value = value;
        voteType.dispatchEvent(new Event("change"));
    };
    const hiddenParts = () => ["round-criteria", "round-worst-mark"].map(id => document.getElementById(id).hidden);

    test.each([["comments"], ["binary"]])("the box is hidden and not sent for %s, with the criteria and the worst mark", voteType => {
        ratingPage({ voteType, max: "7" });
        expect([row().hidden, max().disabled, sent().has("maxRate")]).toEqual([true, true, false]);
        expect(hiddenParts()).toEqual([true, true]);
    });

    test("the box is shown and sent for Rating, with the criteria and the worst mark", () => {
        ratingPage({ voteType: "rated", max: "7" });
        expect([row().hidden, max().disabled, sent().get("maxRate"), sent().get("voteType")]).toEqual([false, false, "7", "rated"]);
        expect(hiddenParts()).toEqual([false, false]);
    });

    test("follows the vote type as it changes, keeping the typed maximum", () => {
        ratingPage();
        choose("rated");
        max().value = "12";
        expect([row().hidden, sent().get("maxRate")]).toEqual([false, "12"]);
        expect(hiddenParts()).toEqual([false, false]);
        choose("comments");
        expect([row().hidden, sent().has("maxRate"), max().value]).toEqual([true, false, "12"]);
        expect(hiddenParts()).toEqual([true, true]);
        choose("rated");
        expect([row().hidden, sent().get("maxRate")]).toEqual([false, "12"]);
    });

    // the box as the server renders it with its prefill (round/edit/ratingChoice): on the round form with the previous
    // rounds' select and the contest's rated rounds' highest rates (1: a 1-10 round, 2: a 1-3 round; 3 is yes/no)
    function prefillPage({ voteType = "binary", value = "5", prefilled = true, prefill = "5", previous = [], jurorsForm = false,
        refused = false } = {}) {
        const option = (v, text) => `<option value="${v}"${v === voteType ? " selected" : ""}>${text}</option>`;
        const prev = (id) => `<option value="${id}"${previous.includes(id) ? " selected" : ""}>Round ${id}</option>`;
        document.body.innerHTML = `
          <form id="round-form">
            ${jurorsForm ? "" : `<select id="previousRound" name="previousRound[]" multiple>${prev("1")}${prev("2")}${prev("3")}</select>`}
            <select id="voteType" name="voteType">${option("comments", "Comments only")}${option("binary", "Yes/No")}${option("rated", "Rating")}</select>
            <div class="row mb-3" id="maxRate_field">
              <input type="number" id="maxRate" name="maxRate" min="3" max="20" step="1" value="${value}"
                ${prefilled ? "data-prefilled" : ""} ${refused ? 'aria-invalid="true"' : `data-prefill="${prefill}"`} data-default-max="5"
                ${jurorsForm ? "" : `data-previous-max='{"1":10,"2":3}'`}>
            </div>
          </form>`;
        init(document);
    }
    const choosePrevious = (ids) => {
        const select = document.getElementById("previousRound");
        Array.from(select.options).forEach(o => { o.selected = ids.includes(o.value); });
        select.dispatchEvent(new Event("change"));
    };
    const type = (value) => {
        max().value = value;
        max().dispatchEvent(new Event("input", { bubbles: true }));
    };

    test("prefill: an untouched prefill follows the previous rounds: a 1-10 one gives 10, a 1-3 or yes/no one 5", () => {
        prefillPage();
        choose("rated");
        expect(max().value).toBe("5");
        choosePrevious(["1"]);
        expect(max().value).toBe("10");
        choosePrevious(["2"]);
        expect(max().value).toBe("5");
        choosePrevious(["3"]);
        expect(max().value).toBe("5");
        choosePrevious(["2", "3", "1"]);
        expect(max().value).toBe("10");
        choosePrevious([]);
        expect(max().value).toBe("5");
        // also while another vote type hides the box: shown again with the current prefill
        choose("binary");
        choosePrevious(["1"]);
        choose("rated");
        expect([row().hidden, max().value, sent().get("maxRate")]).toEqual([false, "10", "10"]);
    });

    test("prefill: a typed value is never replaced, by the previous rounds or by choosing Rating again", () => {
        prefillPage({ voteType: "rated" });
        type("7");
        choosePrevious(["1"]);
        expect(max().value).toBe("7");
        choose("binary");
        choose("rated");
        expect(max().value).toBe("7");
    });

    test("prefill: an empty box gets it when Rating is chosen; a stored or restored value is no prefill", () => {
        prefillPage({ value: "", prefilled: false, prefill: "10", previous: ["1"] });
        choose("rated");
        expect(max().value).toBe("10");
        // a rated round's own maximum (no data-prefilled), or a value a draft restored: kept
        prefillPage({ voteType: "rated", value: "12", prefilled: false });
        choosePrevious(["1"]);
        expect(max().value).toBe("12");
        prefillPage({ voteType: "rated", value: "8", prefilled: true, prefill: "5" });
        choosePrevious(["1"]);
        expect(max().value).toBe("8");
    });

    // a refused save's box, as the server renders it: aria-invalid, no data-prefill (review, 2026-12-01)
    test.each([
        ["refused empty (no maximum posted)", ""],
        ["refused invalid (\"abc\", which the browser blanks)", "abc"]
    ])("prefill: never into a box refused %s, on the round form or the jurors form", (_, posted) => {
        for (const jurorsForm of [false, true]) {
            prefillPage({ voteType: "rated", value: posted, prefilled: false, refused: true, previous: ["1"], jurorsForm });
            expect(max().value).toBe("");
            choose("binary");
            choose("rated");
            expect(max().value).toBe("");
            if (!jurorsForm) {
                choosePrevious(["2"]);
                expect(max().value).toBe("");
            }
            expect([row().hidden, sent().get("maxRate")]).toEqual([false, ""]);
        }
    });

    test("prefill: after a draft restored other previous rounds, an untouched prefill follows them (CodeRabbit on #286)", () => {
        // the server's prefill for no previous round (5); the draft restored round 1 (1-10) before this script ran
        prefillPage({ voteType: "rated", value: "5", prefilled: true, prefill: "5", previous: ["1"] });
        expect(max().value).toBe("10");
        // a restored or typed box (not the page's prefill) is kept
        prefillPage({ voteType: "rated", value: "8", prefilled: true, prefill: "5", previous: ["1"] });
        expect(max().value).toBe("8");
        // and so is a stored rating's (no data-prefilled)
        prefillPage({ voteType: "rated", value: "12", prefilled: false, prefill: "5", previous: ["1"] });
        expect(max().value).toBe("12");
    });

    test("prefill: the jurors form (no previous rounds' select) keeps the page's own prefill", () => {
        prefillPage({ value: "", prefilled: false, prefill: "10", jurorsForm: true });
        choose("rated");
        expect(max().value).toBe("10");
    });

    test("a locked rating posts its stored values; its box is hidden for another vote type, never disabled", () => {
        ratingPage({ voteType: "rated", max: "5", locked: true });
        expect([row().hidden, sent().getAll("voteType"), sent().get("maxRate")]).toEqual([false, ["rated"], "5"]);
        ratingPage({ voteType: "binary", locked: true, criteria: false });
        expect([row().hidden, max().disabled, sent().getAll("voteType")]).toEqual([true, false, ["binary"]]);
    });

    test("a new round's hidden vote type (no box on the page) leaves the page alone", () => {
        document.body.innerHTML = `<form id="round-form"><input type="hidden" id="voteType" name="voteType" value="binary"></form>`;
        expect(() => init(document)).not.toThrow();
        expect(new FormData(document.getElementById("round-form")).get("voteType")).toBe("binary");
    });
});

describe("the score rule's warning", () => {
    function rulePage(stored = "rated") {
        document.body.innerHTML = `
          <form id="round-form">
            <select id="averageRule" name="averageRule" aria-describedby="averageRule_help averageRule_warning">
              <option value="rated"${stored === "rated" ? " selected" : ""}>Rated</option>
              <option value="assigned"${stored === "assigned" ? " selected" : ""}>Assigned</option>
              <option value="sum">Sum</option>
            </select>
            <div id="averageRule_warning_row" data-stored-rule="${stored}">
              <div id="averageRule_warning">Changing the score rule re-scores this round.</div>
            </div>
          </form>`;
    }
    const row = () => document.getElementById("averageRule_warning_row");
    const choose = value => {
        const select = document.getElementById("averageRule");
        select.value = value;
        select.dispatchEvent(new Event("change"));
    };

    test("is hidden while the select shows the saved rule, and shown once it differs", () => {
        rulePage("assigned");
        init(document);
        expect(row().hidden).toBe(true);
        choose("sum");
        expect(row().hidden).toBe(false);
        choose("rated");
        expect(row().hidden).toBe(false);
        choose("assigned");
        expect(row().hidden).toBe(true);
    });

    test("leaves a page without the warning alone", () => {
        document.body.innerHTML = `<select id="averageRule"><option value="rated">Rated</option></select>`;
        expect(() => init(document)).not.toThrow();
    });
});

// The criteria selects start small (the maintainer's decisions of 2026-11-19): the server renders
// them all (a page without scripts), the script shows only the chosen ones, each with a remove
// button, and "Add criteria" / "Add another criterion" up to the selects' number.
describe("the criteria selects", () => {
    const OPTIONS = ["", "1", "2", "3", "4", "5", "6", "7", "8", "9", "10", "11"];

    /** The form's criteria section: `values` by position, `count` selects (10, or a legacy round's
      * more). */
    function slotsPage(values = [], { count = 10 } = {}) {
        const selects = Array.from({ length: count }, (_, i) => `
              <div class="row mb-3" id="criteria_${i}_field">
                <label class="col-md-4 col-form-label" for="criteria_${i}">Criterion ${i + 1}</label>
                <div class="col-md-8">
                  <select id="criteria_${i}" name="criteria[${i}]" class="form-select">
                    ${OPTIONS.map(v => `<option value="${v}"${(values[i] || "") === v ? " selected" : ""}>${v}</option>`).join("")}
                  </select>
                </div>
              </div>`).join("");
        document.body.innerHTML = `
          <form id="round-form">
            <select id="voteType" name="voteType"><option value="binary">Yes/No</option><option value="rated" selected>Rating</option></select>
            <div id="round-worst-mark"><input type="checkbox" id="worstMark" name="worstMark" value="true"></div>
            <div id="round-criteria">
              <div id="round-criteria-selects" data-remove-label="Remove criterion $X">${selects}</div>
              <div class="row mb-3" id="criteria-add-row" hidden>
                <div class="offset-md-4 col-md-8">
                  <button type="button" class="btn btn-outline-secondary btn-sm" id="criteria-add"
                    data-text-first="Add criteria" data-text-more="Add another criterion">Add criteria</button>
                </div>
              </div>
            </div>
          </form>`;
        init(document);
    }

    const add = () => document.getElementById("criteria-add");
    const addShown = () => !document.getElementById("criteria-add-row").hidden;
    const selects = () => Array.from(document.querySelectorAll("#round-criteria-selects select"));
    const shownCount = () => selects().filter(s => !document.getElementById(`${s.id}_field`).hidden).length;
    const values = () => selects().map(s => s.value);
    const removeButton = i => document.querySelector(`#criteria_${i}_field .wlx-criterion-remove`);
    const sent = () => new FormData(document.getElementById("round-form"));

    test("with none chosen show only \"Add criteria\", which shows one select and focuses it", () => {
        slotsPage();
        expect(shownCount()).toBe(0);
        expect([addShown(), add().textContent]).toEqual([true, "Add criteria"]);
        add().click();
        expect(shownCount()).toBe(1);
        expect(document.activeElement).toBe(selects()[0]);
        expect(add().textContent).toBe("Add another criterion");
        // the worst mark stays for a round without criteria until one is chosen
        expect(document.getElementById("round-worst-mark").hidden).toBe(false);
    });

    test("with some chosen show those, each with a labelled remove button, and \"Add another criterion\"", () => {
        slotsPage(["6", "7"]);
        expect(shownCount()).toBe(2);
        expect([addShown(), add().textContent]).toEqual([true, "Add another criterion"]);
        const button = removeButton(1);
        expect(button.tagName).toBe("BUTTON");
        expect(button.type).toBe("button");
        expect(button.getAttribute("aria-label")).toBe("Remove criterion 2");
        expect(button.querySelector("[aria-hidden=true]").textContent).toBe("\u00d7");
        // the remove button beside its select
        expect(button.parentNode).toBe(selects()[1].parentNode);
        expect(document.querySelectorAll(".wlx-criterion-remove")).toHaveLength(10);
        expect(document.getElementById("round-worst-mark").hidden).toBe(true);
        // all ten still sent (enabled), the hidden ones empty (jsdom's FormData lists every option
        // of a select whose selected option is empty, so the values are read)
        expect(selects().every(s => !s.disabled)).toBe(true);
        expect(values().slice(0, 3)).toEqual(["6", "7", ""]);
    });

    test("add selects up to the ten, then hide the add button", () => {
        slotsPage(["1"]);
        for (let i = 2; i <= 10; i++) {
            add().click();
            expect(shownCount()).toBe(i);
            expect(document.activeElement).toBe(selects()[i - 1]);
        }
        expect(addShown()).toBe(false);
        add().click(); // a stray click past the last does nothing
        expect(shownCount()).toBe(10);
    });

    test("a legacy round's eleven criteria are all shown, nothing to add", () => {
        slotsPage(OPTIONS.slice(1), { count: 11 });
        expect(shownCount()).toBe(11);
        expect(addShown()).toBe(false);
    });

    test("a removal moves the next criteria up, focusing the select now in its place, else the one before", () => {
        slotsPage(["6", "7", "8"]);
        removeButton(1).click();
        expect(values().slice(0, 4)).toEqual(["6", "8", "", ""]);
        expect(shownCount()).toBe(2);
        expect(document.activeElement).toBe(selects()[1]);
        expect(addShown()).toBe(true);
        // the last shown: the one before gets the focus
        removeButton(1).click();
        expect(values().slice(0, 2)).toEqual(["6", ""]);
        expect(shownCount()).toBe(1);
        expect(document.activeElement).toBe(selects()[0]);
    });

    test("removing the last one returns to \"Add criteria\", focused, and the worst mark comes back", () => {
        slotsPage(["6"]);
        expect(document.getElementById("round-worst-mark").hidden).toBe(true);
        removeButton(0).click();
        expect(shownCount()).toBe(0);
        expect([addShown(), add().textContent]).toEqual([true, "Add criteria"]);
        expect(document.activeElement).toBe(add());
        expect(document.getElementById("round-worst-mark").hidden).toBe(false);
        expect(values()[0]).toBe("");
    });

    test("a page shown again shows the posted selects up to the last chosen one, gaps kept", () => {
        slotsPage(["6", "", "8"]);
        expect(shownCount()).toBe(3);
        expect(values().slice(0, 3)).toEqual(["6", "", "8"]);
    });

    test("a yes/no rating still hides and disables the whole section", () => {
        slotsPage(["6"]);
        const voteType = document.getElementById("voteType");
        voteType.value = "binary";
        voteType.dispatchEvent(new Event("change"));
        expect(document.getElementById("round-criteria").hidden).toBe(true);
        expect(sent().has("criteria[0]")).toBe(false);
    });
});

describe("\"Jurors and voting\"'s Rating section (part 3 of docs/plans/2026-12-04-jurors-and-voting.md)", () => {
    // the page as round/jurorsForm renders it for a round given out: the texts' form (round/jurors/texts), then the Rating
    // section's form (round/jurors/rating with round/edit/ratingChoice and round/edit/criteriaFields); no previous
    // rounds, no jurors' picker, no distribution, no new files: round-form.js loaded for the rating alone
    function jurorsPage({ voteType = "binary", rated = false, locked = false } = {}) {
        const option = (value, text) => `<option value="${value}"${value === voteType ? " selected" : ""}>${text}</option>`;
        document.body.innerHTML = `
          <div id="round-frame"><div class="wlx-round-content"><div id="round-jurors">
            <form method="post" id="round-texts-save" data-round-draft-keep="round-frame">
              <textarea id="directions" name="directions">Look at the light</textarea>
              <input type="date" id="deadline" name="deadline" value="2026-12-15">
              <button type="submit">Save</button>
            </form>
            <section id="round-jurors-rating">
              <form method="post" id="round-rating-save" aria-labelledby="round-jurors-rating-title">
                <div class="row mb-3" id="voteType_field">
                  <select id="voteType" name="voteType"${locked ? " disabled" : ""}>
                    ${option("comments", "Comments only")}${option("binary", "Yes/No")}${option("rated", "Rating")}
                  </select>
                  ${locked ? `<input type="hidden" name="voteType" value="${voteType}">` : ""}
                </div>
                <div class="row mb-3" id="maxRate_field">
                  <input type="number" id="maxRate" name="maxRate" min="3" max="20" value="5"
                    data-prefill="5" data-prefilled="true" data-default-max="5"${locked ? " readonly" : ""}>
                </div>
                ${rated ? `<select id="averageRule" name="averageRule"><option value="rated" selected>Rated</option><option value="sum">Sum</option></select>
                <div id="round-worst-mark"><input type="hidden" name="worstMarkShown" value="true">
                  <input type="checkbox" id="worstMark" name="worstMark" value="true"></div>
                <input type="hidden" name="criteriaShown" value="true">
                <div id="round-criteria">
                  <div id="round-criteria-selects" data-remove-label="Remove criterion $X">
                    <div id="criteria_0_field"><select id="criteria_0" name="criteria[0]"><option value=""></option><option value="6">Technical quality</option></select></div>
                    <div id="criteria_1_field"><select id="criteria_1" name="criteria[1]"><option value=""></option><option value="7">Usefulness</option></select></div>
                  </div>
                  <div class="row mb-3" id="criteria-add-row" hidden><button type="button" id="criteria-add"
                    data-text-first="Add criteria" data-text-more="Add another criterion">Add criteria</button></div>
                </div>` : ""}
                <button type="submit" id="round-rating-save-button">Save</button>
              </form>
            </section>
          </div></div></div>`;
        init(document);
    }
    const sent = () => new FormData(document.getElementById("round-rating-save"));
    const choose = value => {
        const voteType = document.getElementById("voteType");
        voteType.value = value;
        voteType.dispatchEvent(new Event("change"));
    };
    const texts = () => {
        const form = document.getElementById("round-texts-save");
        return [form.elements.directions.value, form.elements.directions.disabled, form.elements.deadline.value,
            form.elements.deadline.disabled, form.hidden];
    };

    test("a yes/no round's section: the highest rate hidden and not sent until Rating is chosen; the texts' form untouched", () => {
        jurorsPage();
        expect([document.getElementById("maxRate_field").hidden, sent().has("maxRate")]).toEqual([true, false]);
        choose("rated");
        expect([document.getElementById("maxRate_field").hidden, sent().get("maxRate"), sent().get("voteType")])
            .toEqual([false, "5", "rated"]);
        expect(texts()).toEqual(["Look at the light", false, "2026-12-15", false, false]);
    });

    test("a rated round's section: its criteria start small, and yes/no hides and stops sending them and the worst mark", () => {
        jurorsPage({ voteType: "rated", rated: true });
        expect([document.getElementById("criteria_0_field").hidden, document.getElementById("criteria-add-row").hidden,
            document.getElementById("round-worst-mark").hidden]).toEqual([true, false, false]);
        choose("binary");
        expect([document.getElementById("round-criteria").hidden, document.getElementById("round-worst-mark").hidden,
            sent().has("criteria[0]"), sent().has("worstMarkShown"), sent().has("maxRate")]).toEqual([true, true, false, false, false]);
        // the score rule and the marker that the section had the criteria are still sent
        expect([sent().get("averageRule"), sent().get("criteriaShown")]).toEqual(["rated", "true"]);
        expect(texts()).toEqual(["Look at the light", false, "2026-12-15", false, false]);
    });

    test("a locked vote type: its value posted from the hidden field, the read-only box sent as it is", () => {
        jurorsPage({ voteType: "rated", rated: true, locked: true });
        expect([sent().get("voteType"), sent().get("maxRate"), document.getElementById("maxRate_field").hidden])
            .toEqual(["rated", "5", false]);
        expect(document.getElementById("round-criteria").hidden).toBe(false);
    });
});
