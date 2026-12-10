/**
 * @jest-environment jsdom
 */
"use strict";

// cut-list.js: the round form's cut list, loaded in place: when it is posted (on open with a previous
// round, after a ranking field's change, debounced, never for the cut's own control), what it sends
// (the form's fields, the Csrf-Token header, X-Requested-With), how a newer request wins over an
// older one, what the box and the live region show, and the cut's link.

const { create, ranks, baseName, hasPrevious, RANKING_FIELDS } = require("../public/javascripts/cut-list");

const BOX = (count, extra = "") => `<div data-cut-announce="Cuts available: ${count}" data-cut-count="${count}">
  <select id="topImages" name="topImages">
    <option value="">No top N</option>
    <option value="4" data-cut-href="/byrate/round/2/user/0/page/1?sort=rate&amp;cut=4#cut">top 4 · score ≥ 8</option>
    <option value="9">top 9 · score ≥ 7</option>
  </select>
  <a id="top-n-cut-link" href="#" hidden>Show this cut in the ratings</a>${extra}
</div>`;

const KEEP = `<input type="radio" name="cutKeep" id="cutKeep_threshold" value="threshold" checked>
  <input type="radio" name="cutKeep" id="cutKeep_top" value="top">`;

function page({ prev = "", loaded = false, box = '<div data-cut-announce=""><p id="topImages">No top N</p></div>',
    disabledButton = false } = {}) {
    document.body.innerHTML = `
      <form id="round-form" data-csrf-token="tok-1">
        <input type="hidden" name="csrfToken" value="tok-field">
        <input type="hidden" name="contest" value="7">
        <input type="text" id="name" name="name" value="">
        <select id="previousRound" name="previousRound[]" multiple>
          <option value="1"${prev === "1" ? " selected" : ""}>Round 1</option>
          <option value="2"${prev === "2" ? " selected" : ""}>Round 2</option>
        </select>
        <input type="text" id="source" name="source" value="">
        <input type="checkbox" id="excludeCoi" name="excludeCoi" value="true" checked>
        <select id="minJurors" name="minJurors"><option value="">No filter</option></select>
        <select id="rejectionFilter" name="rejectionFilter"><option value="none">No filter</option></select>
        <select id="jurors" name="jurors[]" multiple><option value="11">Ann</option></select>
        <button type="submit" id="save">Save</button>
        <button type="submit" id="other"${disabledButton ? " disabled" : ""}>Other</button>
        <div id="top-n" data-cut-url="/admin/rounds/cut-list"${loaded ? " data-cut-loaded" : ""}
             data-cut-updating="Updating the cuts…" data-cut-saving="Saving once the cuts are updated…" data-cut-failed="The cuts could not be loaded."
             data-cut-signed-out="You have been signed out." data-cut-csrf="This page has expired.">
          <div id="top-n-box">${box}</div>
          <p id="top-n-status" role="status" aria-live="polite"></p>
        </div>
      </form>`;
}

/** A fetch whose answers the test gives, one per call, in any order. */
function deferredFetch() {
    const calls = [];
    const fetch = jest.fn((url, init) => new Promise((resolve, reject) => {
        calls.push({ url, init, resolve, reject });
    }));
    return { fetch, calls };
}

function html(text, status = 200) {
    return { ok: status >= 200 && status < 300, status, headers: new Map([["Content-Type", "text/html; charset=utf-8"]]),
        text: () => Promise.resolve(text), json: () => Promise.resolve(JSON.parse(text)) };
}

function json(obj, status) {
    return { ok: false, status, text: () => Promise.resolve(JSON.stringify(obj)), json: () => Promise.resolve(obj) };
}

const flush = () => new Promise((r) => setTimeout(r, 0));

/** A submit by `button` (the event's submitter), cancelable as a browser's. */
function submitBy(button) {
    const e = new Event("submit", { cancelable: true });
    Object.defineProperty(e, "submitter", { value: button });
    document.getElementById("round-form").dispatchEvent(e);
    return e;
}
const status = () => document.getElementById("top-n-status").textContent;
const select = (id, value) => {
    const el = document.getElementById(id);
    for (const o of el.options) o.selected = o.value === value;
    el.dispatchEvent(new Event("change", { bubbles: true }));
};

afterEach(() => jest.useRealTimers());

describe("cut-list", () => {
    test("refreshes native vote options with the cut and keeps the live selection", async () => {
        page({ prev: "2" });
        const { fetch, calls } = deferredFetch();
        create(document, { fetch });
        const approval = document.getElementById("minJurors");
        approval.add(new Option("2", "2", true, true));
        const rejection = document.getElementById("rejectionFilter");
        rejection.add(new Option("Only 2", "only:2", true, true));
        const choices = `<template data-vote-filter="minJurors">
          <option value="">No filter (4 files)</option>
          <option value="1">1 (2 files)</option>
          <option value="2">2 (1 file)</option>
        </template>
        <template data-vote-filter="rejectionFilter">
          <option value="none">No filter (4 files)</option>
          <option value="only:2">Only 2 (1 file)</option>
          <option value="only:4" data-vote-held>Only 4 (0 files)</option>
        </template>`;
        calls[0].resolve(html(BOX(2, choices)));
        await flush();
        await flush();
        expect(approval.value).toBe("2");
        expect(rejection.value).toBe("only:2");
        expect(Array.from(approval.options).map(o => o.text)).toEqual(["No filter (4 files)", "1 (2 files)", "2 (1 file)"]);
        expect(Array.from(rejection.options).map(o => o.text)).toEqual(["No filter (4 files)", "Only 2 (1 file)"]);
    });

    test("names the ranking fields, a multiple select's [] ignored, and not the cut's own control", () => {
        expect(baseName("previousRound[]")).toBe("previousRound");
        expect(baseName("regions[0]")).toBe("regions");
        for (const name of ["previousRound[]", "regions[]", "source", "excludeCategory", "categoryCombine", "mediaType",
            "minSize", "minMpx", "excludeRounds[]", "excludeCoi", "minJurors", "rejectionFilter", "rejectedBy", "rejectedMode",
            "topBinaryOrder", "monumentIds", "specialNomination"]) expect(ranks({ name })).toBe(true);
        for (const name of ["topImages", "cutKeep", "name", "jurors[]", "distribution", "rates", "voteType", "maxRate", "trackLabel"])
            expect(ranks({ name })).toBe(false);
        expect(RANKING_FIELDS).not.toContain("topImages");
        expect(hasPrevious("previousRound%5B%5D=3&a=1")).toBe(true);
        expect(hasPrevious("a=1&previousRound%5B%5D=")).toBe(false);
    });

    test("loads as the form opens with a previous round: the form's fields, the CSRF header, a script request", async () => {
        page({ prev: "2" });
        const { fetch, calls } = deferredFetch();
        create(document, { fetch });
        expect(fetch).toHaveBeenCalledTimes(1);
        const { url, init } = calls[0];
        expect(url).toBe("/admin/rounds/cut-list");
        expect(init.method).toBe("POST");
        expect(init.headers["Csrf-Token"]).toBe("tok-1");
        expect(init.headers["X-Requested-With"]).toBe("XMLHttpRequest");
        const sent = new URLSearchParams(init.body);
        expect(sent.getAll("previousRound[]")).toEqual(["2"]);
        expect(sent.get("contest")).toBe("7");
        expect(sent.get("excludeCoi")).toBe("true");
        expect(sent.get("csrfToken")).toBe("tok-field");
        // updating, said politely, and the box busy
        expect(status()).toBe("Updating the cuts…");
        expect(document.getElementById("top-n-box").getAttribute("aria-busy")).toBe("true");

        calls[0].resolve(html(BOX(2)));
        await flush();
        await flush();
        expect(document.querySelector("#top-n-box select#topImages")).not.toBeNull();
        expect(document.getElementById("top-n-box").hasAttribute("aria-busy")).toBe(false);
        expect(status()).toBe("Cuts available: 2");
    });

    test("doesn't load on open without a previous round, nor when the page came with the control", () => {
        page();
        const a = deferredFetch();
        create(document, { fetch: a.fetch });
        expect(a.fetch).not.toHaveBeenCalled();

        const choices = '<template data-vote-filter="minJurors"><option value="">No filter (2 files kept)</option>' +
            '<option value="1">1 (2 files kept)</option></template>';
        page({ prev: "1", loaded: true, box: BOX(2, choices) });
        const b = deferredFetch();
        create(document, { fetch: b.fetch });
        expect(b.fetch).not.toHaveBeenCalled();
        expect(document.getElementById("minJurors").options[1].text).toBe("1 (2 files kept)");
    });

    test("a previous round chosen loads after a short pause; changes in a row load once", () => {
        jest.useFakeTimers();
        page();
        const { fetch } = deferredFetch();
        create(document, { fetch });
        select("previousRound", "1");
        select("previousRound", "2");
        expect(fetch).not.toHaveBeenCalled();
        jest.advanceTimersByTime(150);
        expect(fetch).toHaveBeenCalledTimes(1);
        expect(new URLSearchParams(fetch.mock.calls[0][1].body).getAll("previousRound[]")).toEqual(["2"]);
    });

    test("typing in a filter loads once the typing stops; its change on leaving the box doesn't load again", () => {
        jest.useFakeTimers();
        page({ prev: "1", loaded: true, box: BOX(2) });
        const { fetch } = deferredFetch();
        create(document, { fetch });
        const source = document.getElementById("source");
        source.value = "Cat";
        source.dispatchEvent(new Event("input", { bubbles: true }));
        jest.advanceTimersByTime(300);
        source.value = "Cats";
        source.dispatchEvent(new Event("input", { bubbles: true }));
        jest.advanceTimersByTime(499);
        expect(fetch).not.toHaveBeenCalled();
        jest.advanceTimersByTime(1);
        expect(fetch).toHaveBeenCalledTimes(1);
        source.dispatchEvent(new Event("change", { bubbles: true }));
        jest.advanceTimersByTime(500);
        expect(fetch).toHaveBeenCalledTimes(1);
    });

    test("the cut's own control, and fields that don't rank, never load", () => {
        jest.useFakeTimers();
        page({ prev: "1", loaded: true, box: BOX(2) });
        const { fetch } = deferredFetch();
        create(document, { fetch });
        select("topImages", "4");
        select("jurors", "11");
        const name = document.getElementById("name");
        name.value = "Final";
        name.dispatchEvent(new Event("input", { bubbles: true }));
        jest.advanceTimersByTime(1000);
        expect(fetch).not.toHaveBeenCalled();
    });

    test("a box ticked loads; without a previous round and no list shown, nothing is asked", () => {
        jest.useFakeTimers();
        page();
        const { fetch } = deferredFetch();
        create(document, { fetch });
        const coi = document.getElementById("excludeCoi");
        coi.checked = false;
        coi.dispatchEvent(new Event("change", { bubbles: true }));
        jest.advanceTimersByTime(200);
        expect(fetch).not.toHaveBeenCalled();

        page({ prev: "1", loaded: true, box: BOX(2) });
        const b = deferredFetch();
        create(document, { fetch: b.fetch });
        const coi2 = document.getElementById("excludeCoi");
        coi2.checked = false;
        coi2.dispatchEvent(new Event("change", { bubbles: true }));
        jest.advanceTimersByTime(150);
        expect(b.fetch).toHaveBeenCalledTimes(1);
        expect(new URLSearchParams(b.fetch.mock.calls[0][1].body).has("excludeCoi")).toBe(false);
    });

    test("the previous rounds cleared after a list: one more load clears the box", () => {
        jest.useFakeTimers();
        page({ prev: "1", loaded: true, box: BOX(2) });
        const { fetch } = deferredFetch();
        create(document, { fetch });
        select("previousRound", "none");
        jest.advanceTimersByTime(150);
        expect(fetch).toHaveBeenCalledTimes(1);
    });

    test("a response during the debounce still refreshes the newly selected source round", async () => {
        jest.useFakeTimers();
        page({ prev: "1" });
        const { fetch, calls } = deferredFetch();
        create(document, { fetch });

        select("previousRound", "2");
        calls[0].resolve(html(BOX(2)));
        await jest.advanceTimersByTimeAsync(0);
        expect(status()).toBe("Cuts available: 2");

        await jest.advanceTimersByTimeAsync(150);
        expect(calls).toHaveLength(2);
        expect(new URLSearchParams(calls[1].init.body).getAll("previousRound[]")).toEqual(["2"]);
    });

    test("a slower older answer never overwrites a newer one; the older request is aborted", async () => {
        page({ prev: "1" });
        const { fetch, calls } = deferredFetch();
        const list = create(document, { fetch });
        select("previousRound", "2");
        list.load();
        expect(calls).toHaveLength(2);
        expect(calls[0].init.signal.aborted).toBe(true);
        calls[1].resolve(html(BOX(5)));
        await flush();
        await flush();
        expect(status()).toBe("Cuts available: 5");
        calls[0].resolve(html(BOX(1, '<span id="old"></span>')));
        await flush();
        await flush();
        expect(document.getElementById("old")).toBeNull();
        expect(status()).toBe("Cuts available: 5");
        // an aborted request's rejection says nothing either
        const abort = new Error("aborted");
        abort.name = "AbortError";
        calls[0].reject(abort);
        await flush();
        expect(status()).toBe("Cuts available: 5");
    });

    test("a failure says so with the page's texts, never the response's text", async () => {
        const cases = [
            // a 2xx that isn't the box (a proxy's page, JSON): not put in the page
            [{ ok: true, status: 200, headers: new Map([["Content-Type", "application/json"]]), json: () => Promise.resolve({}),
                text: () => Promise.resolve("<b>x</b>") }, "The cuts could not be loaded."],
            [json({ error: "unauthenticated" }, 401), "You have been signed out."],
            [json({ error: "csrf", reference: "abc" }, 403), "This page has expired."],
            [json({ error: "forbidden", reference: "abc" }, 403), "The cuts could not be loaded."],
            [json({ error: "not_editable", message: "Round 3's files are chosen: its cut can't change." }, 409),
                "Round 3's files are chosen: its cut can't change."],
            [{ ok: false, status: 500, json: () => Promise.reject(new Error("not json")), text: () => Promise.resolve("<pre>stack</pre>") },
                "The cuts could not be loaded."],
        ];
        for (const [response, expected] of cases) {
            page({ prev: "1" });
            const { fetch, calls } = deferredFetch();
            create(document, { fetch });
            calls[0].resolve(response);
            await flush();
            await flush();
            await flush();
            expect(status()).toBe(expected);
            expect(document.getElementById("top-n-status").classList.contains("text-danger")).toBe(true);
            expect(document.getElementById("top-n-box").hasAttribute("aria-busy")).toBe(false);
        }
        page({ prev: "1" });
        const { fetch, calls } = deferredFetch();
        create(document, { fetch });
        calls[0].reject(new TypeError("Failed to fetch"));
        await flush();
        await flush();
        expect(status()).toBe("The cuts could not be loaded.");
    });

    test("an error in the box is announced; focus isn't moved, except back to the control it was on", async () => {
        page({ prev: "1", loaded: true, box: BOX(2) });
        const { fetch, calls } = deferredFetch();
        const list = create(document, { fetch });
        const name = document.getElementById("name");
        name.focus();
        list.load();
        calls[0].resolve(html('<div data-cut-announce="Commons could not be reached."><p id="topImages" class="is-invalid">No top N</p></div>'));
        await flush();
        await flush();
        expect(status()).toBe("Commons could not be reached.");
        expect(document.getElementById("top-n-status").classList.contains("text-danger")).toBe(false);
        expect(document.activeElement).toBe(name);

        page({ prev: "1", loaded: true, box: BOX(2) });
        const b = deferredFetch();
        const again = create(document, { fetch: b.fetch });
        document.getElementById("topImages").focus();
        again.load();
        b.calls[0].resolve(html(BOX(3)));
        await flush();
        await flush();
        expect(document.activeElement.id).toBe("topImages");
        expect(document.getElementById("top-n-box").contains(document.activeElement)).toBe(true);
    });

    test("the cut's link follows the chosen cut, also in a box loaded later; hidden without one", async () => {
        page({ prev: "1" });
        const { fetch, calls } = deferredFetch();
        create(document, { fetch });
        calls[0].resolve(html(BOX(2)));
        await flush();
        await flush();
        const link = document.getElementById("top-n-cut-link");
        expect(link.hidden).toBe(true);
        select("topImages", "4");
        expect([link.hidden, link.getAttribute("href")]).toEqual([false, "/byrate/round/2/user/0/page/1?sort=rate&cut=4#cut"]);
        select("topImages", "9");
        expect([link.hidden, link.getAttribute("href")]).toEqual([true, "#"]);
    });

    test("a cut picked while a list loads is put back into the new list that has it", async () => {
        page({ prev: "1", loaded: true, box: BOX(2, KEEP) });
        const { fetch, calls } = deferredFetch();
        const list = create(document, { fetch });
        list.load();
        select("topImages", "9");
        const top = document.getElementById("cutKeep_top");
        top.checked = true;
        top.dispatchEvent(new Event("change", { bubbles: true }));
        // the answer was built from the form before the pick: it chooses "No top N" and the threshold
        calls[0].resolve(html(BOX(3, KEEP)));
        await flush();
        await flush();
        expect(document.getElementById("topImages").value).toBe("9");
        expect(document.getElementById("cutKeep_top").checked).toBe(true);
        expect(fetch).toHaveBeenCalledTimes(1);
        expect(status()).toBe("Cuts available: 3");
    });

    test("a cut picked while a list loads that the new list lacks is asked for again, then left to the server", async () => {
        page({ prev: "1", loaded: true, box: BOX(2) });
        const { fetch, calls } = deferredFetch();
        const list = create(document, { fetch });
        list.load();
        select("topImages", "9");
        const without9 = `<div data-cut-announce="Cuts available: 1"><select id="topImages" name="topImages">
          <option value="">No top N</option><option value="4">top 4</option></select></div>`;
        calls[0].resolve(html(without9));
        await flush();
        await flush();
        expect(fetch).toHaveBeenCalledTimes(2);
        expect(new URLSearchParams(calls[1].init.body).getAll("topImages")).toEqual(["9"]);
        expect(document.getElementById("top-n-box").getAttribute("aria-busy")).toBe("true");
        const explained = `<div data-cut-announce="Cuts available: 1"><div id="top-n-held">N = 9 is inside a tie</div>
          <select id="topImages" name="topImages"><option value="9" selected>Choose N from the list</option>
          <option value="">No top N</option><option value="4">top 4</option></select></div>`;
        calls[1].resolve(html(explained));
        await flush();
        await flush();
        expect(fetch).toHaveBeenCalledTimes(2);
        expect(document.getElementById("top-n-held")).not.toBeNull();
        expect(document.getElementById("topImages").value).toBe("9");
    });

    test("while the box says the form's errors keep the list from loading, any field's change reloads", () => {
        jest.useFakeTimers();
        const invalid = '<div data-cut-announce="The cuts are listed once the form’s errors are corrected.">' +
            '<p id="topImages">No top N</p><div id="top-n-form-invalid">x</div></div>';
        page({ prev: "1", loaded: true, box: invalid });
        const { fetch } = deferredFetch();
        create(document, { fetch });
        const name = document.getElementById("name");
        name.value = "Final";
        name.dispatchEvent(new Event("input", { bubbles: true }));
        jest.advanceTimersByTime(500);
        expect(fetch).toHaveBeenCalledTimes(1);
    });

    test("the previous rounds cleared while the box shows an error: the box is asked for again, not left stale", () => {
        jest.useFakeTimers();
        const error = '<div data-cut-announce="Commons could not be reached."><p id="topImages" class="is-invalid">No top N</p></div>';
        page({ prev: "1", loaded: true, box: error });
        const { fetch } = deferredFetch();
        create(document, { fetch });
        select("previousRound", "none");
        jest.advanceTimersByTime(150);
        expect(fetch).toHaveBeenCalledTimes(1);
    });

    test("Save is disabled while a list loads; a save then is held and sent with its button once the list is in", async () => {
        jest.useFakeTimers();
        page({ prev: "1", loaded: true, box: BOX(2), disabledButton: true });
        const { fetch, calls } = deferredFetch();
        create(document, { fetch });
        const form = document.getElementById("round-form");
        form.requestSubmit = jest.fn();
        const save = document.getElementById("save");
        const other = document.getElementById("other");
        select("previousRound", "2");
        // the pause: Save stays enabled (a field left by a click on Save changes as the click starts)
        expect(save.disabled).toBe(false);
        jest.advanceTimersByTime(150);
        expect(fetch).toHaveBeenCalledTimes(1);
        expect(save.disabled).toBe(true); // loading
        // Enter in a field, or a click as the load starts: held, said
        const held = submitBy(save);
        expect(held.defaultPrevented).toBe(true);
        expect(status()).toBe("Saving once the cuts are updated…");
        expect(form.requestSubmit).not.toHaveBeenCalled();
        jest.useRealTimers();
        calls[0].resolve(html(BOX(2)));
        await flush();
        await flush();
        expect(save.disabled).toBe(false);
        expect(other.disabled).toBe(true); // disabled by the page: left so
        expect(form.requestSubmit).toHaveBeenCalledTimes(1);
        expect(form.requestSubmit).toHaveBeenCalledWith(save);
        // the save sent again goes through
        expect(submitBy(save).defaultPrevented).toBe(false);
    });

    test("a save held while a list loads is sent after a failure too, without a button if it had none", async () => {
        page({ prev: "1" });
        const { fetch, calls } = deferredFetch();
        create(document, { fetch });
        const form = document.getElementById("round-form");
        form.requestSubmit = jest.fn();
        expect(submitBy(undefined).defaultPrevented).toBe(true);
        calls[0].resolve(json({ error: "forbidden" }, 403));
        await flush();
        await flush();
        await flush();
        expect(status()).toBe("The cuts could not be loaded.");
        expect(form.requestSubmit).toHaveBeenCalledTimes(1);
        expect(form.requestSubmit.mock.calls[0]).toEqual([]);
        expect(document.getElementById("save").disabled).toBe(false);
    });

    test("a save held while a list loads waits for the list asked again for a cut picked meanwhile", async () => {
        page({ prev: "1", loaded: true, box: BOX(2) });
        const { fetch, calls } = deferredFetch();
        const list = create(document, { fetch });
        const form = document.getElementById("round-form");
        form.requestSubmit = jest.fn();
        list.load();
        select("topImages", "9");
        submitBy(document.getElementById("save"));
        calls[0].resolve(html(`<div data-cut-announce="Cuts available: 1"><select id="topImages" name="topImages">
          <option value="">No top N</option><option value="4">top 4</option></select></div>`));
        await flush();
        await flush();
        expect(fetch).toHaveBeenCalledTimes(2);
        expect(form.requestSubmit).not.toHaveBeenCalled();
        calls[1].resolve(html(`<div data-cut-announce="Cuts available: 1"><select id="topImages" name="topImages">
          <option value="9" selected>Choose N from the list</option><option value="">No top N</option></select></div>`));
        await flush();
        await flush();
        expect(form.requestSubmit).toHaveBeenCalledWith(document.getElementById("save"));
    });

    test("a submit during the pause asks for the list at once and is held; with nothing to ask it goes", () => {
        jest.useFakeTimers();
        page({ prev: "1", loaded: true, box: BOX(2) });
        const { fetch } = deferredFetch();
        create(document, { fetch });
        const form = document.getElementById("round-form");
        // a change and its undo: the form as last asked for, so the save goes
        const coi = document.getElementById("excludeCoi");
        coi.checked = false;
        coi.dispatchEvent(new Event("change", { bubbles: true }));
        coi.checked = true;
        coi.dispatchEvent(new Event("change", { bubbles: true }));
        const plain = new Event("submit", { cancelable: true });
        form.dispatchEvent(plain);
        expect(plain.defaultPrevented).toBe(false);
        expect(fetch).not.toHaveBeenCalled();
        jest.advanceTimersByTime(500);
        expect(fetch).not.toHaveBeenCalled(); // the pause ended with the submit
        // a filter typed, then Save: the list asked for now, the save held
        const source = document.getElementById("source");
        source.value = "Cats";
        source.dispatchEvent(new Event("input", { bubbles: true }));
        form.requestSubmit = jest.fn();
        const held = submitBy(document.getElementById("save"));
        expect(held.defaultPrevented).toBe(true);
        expect(status()).toBe("Saving once the cuts are updated…");
        expect(fetch).toHaveBeenCalledTimes(1);
        expect(new URLSearchParams(fetch.mock.calls[0][1].body).get("source")).toBe("Cats");
        expect(document.getElementById("save").disabled).toBe(true);
    });

    test("a new round without a previous round saves at once after typing a filter", () => {
        jest.useFakeTimers();
        page();
        const { fetch } = deferredFetch();
        create(document, { fetch });
        const source = document.getElementById("source");
        source.value = "Cats";
        source.dispatchEvent(new Event("input", { bubbles: true }));
        source.dispatchEvent(new Event("change", { bubbles: true }));
        expect(document.getElementById("save").disabled).toBe(false);
        const submit = new Event("submit", { cancelable: true });
        document.getElementById("round-form").dispatchEvent(submit);
        expect(submit.defaultPrevented).toBe(false);
        expect(fetch).not.toHaveBeenCalled();
    });

    test("Save is enabled again after a failure", async () => {
        jest.useFakeTimers();
        page({ prev: "1", loaded: true, box: BOX(2) });
        const { fetch, calls } = deferredFetch();
        create(document, { fetch });
        const save = document.getElementById("save");
        select("previousRound", "2");
        jest.advanceTimersByTime(150);
        expect(save.disabled).toBe(true);
        jest.useRealTimers();
        calls[0].resolve(json({ error: "forbidden" }, 403));
        await flush();
        await flush();
        await flush();
        expect(save.disabled).toBe(false);
    });

    test("until a cut is picked, a refresh posts the held threshold again, not the count it took", async () => {
        page({ prev: "1", box: '<div data-cut-announce=""><input type="hidden" name="minAvgRate" value="7.5"><p id="topImages">files scoring at least 7.5</p></div>' });
        const { fetch, calls } = deferredFetch();
        create(document, { fetch });
        expect(new URLSearchParams(calls[0].init.body).getAll("minAvgRate")).toEqual(["7.5"]);
        // the list: the cut the threshold keeps (4) preselected, kept as the threshold
        calls[0].resolve(html(BOX(2, KEEP).replace('<option value="4"', '<option value="4" selected')));
        await flush();
        await flush();
        expect(document.getElementById("topImages").value).toBe("4");
        jest.useFakeTimers();
        const coi = document.getElementById("excludeCoi");
        coi.checked = false;
        coi.dispatchEvent(new Event("change", { bubbles: true }));
        jest.advanceTimersByTime(150);
        const refresh = new URLSearchParams(calls[1].init.body);
        expect(refresh.getAll("minAvgRate")).toEqual(["7.5"]);
        expect(refresh.getAll("topImages")).toEqual([]);
        expect(refresh.getAll("cutKeep")).toEqual([]);
        // picked: the pick is posted, the held threshold no more
        select("topImages", "9");
        coi.checked = true;
        coi.dispatchEvent(new Event("change", { bubbles: true }));
        jest.advanceTimersByTime(150);
        const picked = new URLSearchParams(calls[2].init.body);
        expect(picked.getAll("topImages")).toEqual(["9"]);
        expect(picked.getAll("minAvgRate")).toEqual([]);
        expect(picked.getAll("cutKeep")).toEqual(["threshold"]);
    });

    test("a page restored from the back/forward cache never keeps Save disabled", () => {
        page({ prev: "1" });
        const { fetch } = deferredFetch();
        create(document, { fetch });
        const save = document.getElementById("save");
        expect(save.disabled).toBe(true); // loading as it opened
        const notRestored = new Event("pageshow");
        notRestored.persisted = false;
        window.dispatchEvent(notRestored);
        expect(save.disabled).toBe(true);
        const restored = new Event("pageshow");
        restored.persisted = true;
        window.dispatchEvent(restored);
        expect(save.disabled).toBe(false);
        expect(document.getElementById("top-n-box").hasAttribute("aria-busy")).toBe(false);
        const submit = new Event("submit", { cancelable: true });
        document.getElementById("round-form").dispatchEvent(submit);
        expect(submit.defaultPrevented).toBe(false);
    });

    test("a page without a cut box, or without its URL, is left alone", () => {
        document.body.innerHTML = '<form><p id="topImages">No top N</p></form>';
        expect(create(document, { fetch: jest.fn() })).toBeNull();
        page({ prev: "1" });
        document.getElementById("top-n").removeAttribute("data-cut-url");
        const fetch = jest.fn();
        expect(create(document, { fetch })).toBeNull();
        expect(fetch).not.toHaveBeenCalled();
    });
});

// The cut's control as a single-choice Tom Select (the build the pages load, tom-select.complete): made
// after the first load and after each reload, the old one destroyed; its list in its own wrapper, below
// the field, every cut listed; the native select kept as the form's field.
describe("cut-list: the cut's control as a Tom Select", () => {
    const LABELLED = (count, opts = {}) => {
        const many = opts.many ? Array.from({ length: opts.many }, (_, i) =>
            `<option value="${i + 20}">top ${i + 20} · score ≥ ${(5 - i / 100).toFixed(2)}</option>`).join("") : "";
        return `<div data-cut-announce="Cuts available: ${count}" data-cut-count="${count}">
          <label for="topImages"><span>Number of top files from the previous rounds</span></label>
          <select class="form-select${opts.invalid ? " is-invalid" : ""}" id="topImages" name="topImages"${opts.required ? " required" : ""}
            aria-describedby="topImages_help${opts.invalid ? " topImages_error_0" : ""}"${opts.invalid ? ' aria-invalid="true"' : ""}>
            ${opts.placeholder !== undefined ? `<option value="${opts.placeholder}" selected>Choose N from the list</option>` : ""}
            <option value="">No top N</option>
            <option value="4" data-cut-href="/byrate/round/2/user/0/page/1?sort=rate&amp;cut=4#cut">top 4 · score ≥ 8</option>
            ${opts.placeholder === "9" ? "" : '<option value="9">top 9 · score ≥ 7</option>'}${many}
          </select>
          <div id="topImages_help">The cuts that don't split a tie.</div>
          ${opts.invalid ? '<div class="invalid-feedback" id="topImages_error_0">Choose a cut from the list.</div>' : ""}
          <a id="top-n-cut-link" href="#" hidden>Show this cut in the ratings</a>
          ${opts.extra || ""}
        </div>`;
    };
    const ts = () => document.getElementById("topImages").tomselect;
    const posted = () => new FormData(document.getElementById("round-form")).getAll("topImages");

    beforeAll(() => {
        window.wlxSelectLabels = require("../public/javascripts/select-labels");
        window.TomSelect = require("tom-select/dist/js/tom-select.complete.js");
    });
    afterAll(() => {
        delete window.TomSelect;
        delete window.wlxSelectLabels;
    });

    test("made after the first load and again after a reload, the old one destroyed; every cut listed in order", async () => {
        page({ prev: "1" });
        const { fetch, calls } = deferredFetch();
        const list = create(document, { fetch });
        calls[0].resolve(html(LABELLED(2)));
        await flush();
        await flush();
        const first = ts();
        expect(first).toBeTruthy();
        expect(first.wrapper.classList.contains("wlx-cut-select")).toBe(true);
        // the list hangs in the field's own wrapper (opens below it), not from the page's body
        expect(first.wrapper.contains(first.dropdown)).toBe(true);
        expect(first.getValue()).toBe("");
        const destroyed = jest.fn();
        first.on("destroy", destroyed);

        list.load();
        calls[1].resolve(html(LABELLED(103, { many: 100 })));
        await flush();
        await flush();
        expect(destroyed).toHaveBeenCalledTimes(1);
        expect(ts()).not.toBe(first);
        expect(document.querySelectorAll(".ts-wrapper")).toHaveLength(1);
        ts().refreshOptions(false);
        const shown = Array.from(ts().dropdown_content.querySelectorAll(".option")).map(o => o.getAttribute("data-value"));
        expect(shown).toHaveLength(103);
        expect(shown.slice(0, 4)).toEqual(["", "4", "9", "20"]);
        // searched by typing, in the server's order
        expect(ts().search("score ≥ 4.9").items.map(i => i.id)).toEqual(Array.from({ length: 10 }, (_, i) => String(i + 21)));
        expect(status()).toBe("Cuts available: 103");
    });

    test("a page that came with the control has it made as the script starts", () => {
        page({ prev: "1", loaded: true, box: LABELLED(2) });
        create(document, { fetch: jest.fn() });
        expect(ts()).toBeTruthy();
    });

    test("the chosen cut posts, the link follows it; emptied, the control shows No top N again", async () => {
        page({ prev: "1" });
        const { fetch, calls } = deferredFetch();
        create(document, { fetch });
        calls[0].resolve(html(LABELLED(2)));
        await flush();
        await flush();
        const link = document.getElementById("top-n-cut-link");
        const changed = jest.fn();
        document.getElementById("round-form").addEventListener("change", e => changed(e.target.id));
        ts().setValue("4");
        expect(changed).toHaveBeenCalledWith("topImages");
        expect(posted()).toEqual(["4"]);
        expect([link.hidden, link.getAttribute("href")]).toEqual([false, "/byrate/round/2/user/0/page/1?sort=rate&cut=4#cut"]);
        ts().setValue("9");
        expect(posted()).toEqual(["9"]);
        expect(link.hidden).toBe(true);
        ts().clear();
        expect(ts().items).toEqual([""]);
        expect(posted()).toEqual([""]);
    });

    test("a cut picked in the control while a list loads is put back into the new list's control", async () => {
        page({ prev: "1", loaded: true, box: LABELLED(2) });
        const { fetch, calls } = deferredFetch();
        const list = create(document, { fetch });
        list.load();
        ts().setValue("9");
        calls[0].resolve(html(LABELLED(3)));
        await flush();
        await flush();
        expect(fetch).toHaveBeenCalledTimes(1);
        expect(ts().getValue()).toBe("9");
        expect(posted()).toEqual(["9"]);
    });

    test("a cut the new list lacks: asked again, the control made meanwhile and after", async () => {
        page({ prev: "1", loaded: true, box: LABELLED(2) });
        const { fetch, calls } = deferredFetch();
        const list = create(document, { fetch });
        list.load();
        ts().setValue("9");
        const without9 = `<div data-cut-announce="Cuts available: 1"><select id="topImages" name="topImages">
          <option value="">No top N</option><option value="4">top 4</option></select></div>`;
        calls[0].resolve(html(without9));
        await flush();
        await flush();
        expect(fetch).toHaveBeenCalledTimes(2);
        expect(ts()).toBeTruthy();
        calls[1].resolve(html(LABELLED(2, { placeholder: "9" })));
        await flush();
        await flush();
        // a held N's placeholder posts the N: the control's choice until another is picked
        expect(ts().getValue()).toBe("9");
        expect(ts().options["9"].text).toBe("Choose N from the list");
        expect(ts().options[""].text).toBe("No top N");
        expect(posted()).toEqual(["9"]);
    });

    test("a pick needed (required): Choose… is the placeholder, No top N a choice, the select asks until one is chosen", async () => {
        page({ prev: "1", loaded: true, box: LABELLED(2, { placeholder: "", required: true }) });
        create(document, { fetch: jest.fn() });
        const select = document.getElementById("topImages");
        expect(ts().items).toEqual([]);
        expect(ts().control_input.getAttribute("placeholder")).toBe("Choose N from the list");
        expect(ts().focus_node.getAttribute("aria-required")).toBe("true");
        expect(Object.keys(ts().options).sort()).toEqual(["", "4", "9"]);
        expect(ts().options[""].text).toBe("No top N");
        expect([select.selectedIndex, select.options[0].text]).toEqual([0, "Choose N from the list"]);
        expect(select.checkValidity()).toBe(false);

        ts().setValue("");
        expect(select.options[select.selectedIndex].text).toBe("No top N");
        expect(select.checkValidity()).toBe(true);
        expect(posted()).toEqual([""]);
        ts().setValue("4");
        expect(select.checkValidity()).toBe(true);
        expect(posted()).toEqual(["4"]);
        ts().clear();
        expect([select.selectedIndex, select.checkValidity()]).toEqual([0, false]);
        expect(ts().items).toEqual([]);
    });

    test("a pick needed: a save without one is reported at the control; a change of the hidden select is shown", () => {
        page({ prev: "1", loaded: true, box: LABELLED(2, { placeholder: "", required: true }) });
        create(document, { fetch: jest.fn() });
        const select = document.getElementById("topImages");
        const form = document.getElementById("round-form");
        // the browser's check of a submit: the first invalid field whose invalid event isn't cancelled is reported
        const reported = () => {
            const events = [];
            const record = (e) => events.push(e);
            form.addEventListener("invalid", record, true);
            form.reportValidity();
            form.removeEventListener("invalid", record, true);
            const first = events.find((e) => !e.defaultPrevented);
            return first ? first.target : null;
        };
        expect(reported()).toBe(ts().focus_node);
        expect(ts().focus_node.validationMessage).toBe(select.validationMessage);

        // "No top N" (the second empty value) chosen on the select itself: the control shows it, the form is valid
        const choose = (text) => {
            for (const o of select.options) o.selected = o.text === text;
            select.dispatchEvent(new Event("change", { bubbles: true }));
        };
        choose("No top N");
        expect(ts().items).toEqual([""]);
        expect(reported()).toBeNull();
        choose("top 4 · score ≥ 8");
        expect(ts().items).toEqual(["4"]);
        // the placeholder isn't made an option of the list
        expect(Object.keys(ts().options).sort()).toEqual(["", "4", "9"]);
        choose("Choose N from the list");
        expect(ts().items).toEqual([]);
        expect(reported()).toBe(ts().focus_node);
        // a cut a script adds and chooses: added to the list alone, "No top N" still the empty value's text
        const seven = new Option("top 7", "7", true, true);
        select.add(seven);
        select.dispatchEvent(new Event("change", { bubbles: true }));
        expect(ts().items).toEqual(["7"]);
        // the script's own option, chosen and alone: Tom Select made no second one
        expect(Array.from(select.options).filter((o) => o.value === "7")).toEqual([seven]);
        expect(seven.selected).toBe(true);
        expect(Object.keys(ts().options).sort()).toEqual(["", "4", "7", "9"]);
        expect(ts().options[""].text).toBe("No top N");
        choose("Choose N from the list");
        expect(ts().items).toEqual([]);
        expect(ts().options[""].text).toBe("No top N");
    });

    test("named by its label, described and marked invalid as the native select; focus back without opening", async () => {
        page({ prev: "1", loaded: true, box: LABELLED(2, { invalid: true }) });
        const { fetch, calls } = deferredFetch();
        const list = create(document, { fetch });
        const node = ts().focus_node;
        const label = document.querySelector('label[for="topImages-ts-control"]');
        expect(label).not.toBeNull();
        expect(node.id).toBe("topImages-ts-control");
        expect(node.getAttribute("role")).toBe("combobox");
        expect(node.getAttribute("aria-labelledby")).toBe(label.id);
        expect(node.getAttribute("aria-describedby")).toBe("topImages_help topImages_error_0");
        expect(node.getAttribute("aria-invalid")).toBe("true");
        expect(ts().wrapper.classList.contains("is-invalid")).toBe(true);
        // the hidden native select keeps the label's name (axe's select-name), until Tom Select goes
        const select = document.getElementById("topImages");
        expect(select.getAttribute("aria-labelledby")).toBe(label.id);
        const first = ts();

        node.focus();
        ts().close();
        list.load();
        calls[0].resolve(html(LABELLED(3)));
        await flush();
        await flush();
        expect(document.activeElement).toBe(ts().focus_node);
        expect(ts().isOpen).toBe(false);
        expect(ts().focus_node.hasAttribute("aria-invalid")).toBe(false);
        // the old control's select given back as it was; the new box's select named by its own label
        expect(first.input.hasAttribute("aria-labelledby")).toBe(false);
        const again = document.querySelector('label[for="topImages-ts-control"]');
        expect(document.getElementById("topImages").getAttribute("aria-labelledby")).toBe(again.id);
    });

    test("Enter on the closed list opens it and doesn't send the form", () => {
        page({ prev: "1", loaded: true, box: LABELLED(2) });
        create(document, { fetch: jest.fn() });
        const node = ts().focus_node;
        node.focus();
        ts().close();
        const enter = new KeyboardEvent("keydown", { key: "Enter", keyCode: 13, bubbles: true, cancelable: true });
        node.dispatchEvent(enter);
        expect(enter.defaultPrevented).toBe(true);
        expect(ts().isOpen).toBe(true);
    });

    test("Enter on the open list picks the highlighted cut and closes the list (not opened again)", () => {
        jest.useFakeTimers();
        try {
            page({ prev: "1", loaded: true, box: LABELLED(2) });
            create(document, { fetch: jest.fn() });
            ts().refreshOptions(true);
            jest.advanceTimersByTime(0);
            ts().setActiveOption(ts().getOption("4"));
            const enter = new KeyboardEvent("keydown", { key: "Enter", keyCode: 13, bubbles: true, cancelable: true });
            ts().focus_node.dispatchEvent(enter);
            expect(enter.defaultPrevented).toBe(true);
            expect(ts().getValue()).toBe("4");
            expect(ts().isOpen).toBe(false);
            jest.advanceTimersByTime(1000);
            expect(ts().isOpen).toBe(false);
        } finally {
            jest.useRealTimers();
        }
    });

    // Typing searches the list at once, not after Tom Select's pause (refreshThrottle, 300 ms by default): a search
    // still pending when a cut was picked reopened the list after the pick, over "Show this cut in the ratings"
    // (cut-picker.spec.js on CI, 2026-12-05), and an Enter typed within the pause picked the option highlighted
    // before the search, not the cut typed.
    describe("typing then picking at once", () => {
        const type = (text) => {
            const input = ts().control_input;
            input.value = text;
            input.dispatchEvent(new Event("input", { bubbles: true }));
        };
        // opened as a click opens it, its focus settled (Tom Select's focus ends in a timer)
        const open = () => {
            ts().refreshOptions(true);
            jest.advanceTimersByTime(0);
        };
        beforeEach(() => jest.useFakeTimers());
        afterEach(() => jest.useRealTimers());

        test("the list is searched as it is typed", () => {
            page({ prev: "1", loaded: true, box: LABELLED(2) });
            create(document, { fetch: jest.fn() });
            open();
            type("9");
            const shown = Array.from(ts().dropdown_content.querySelectorAll(".option")).map(o => o.getAttribute("data-value"));
            expect(shown).toEqual(["9"]);
        });

        test("a cut clicked right after typing: the list stays closed", () => {
            page({ prev: "1", loaded: true, box: LABELLED(2) });
            create(document, { fetch: jest.fn() });
            open();
            expect(ts().isOpen).toBe(true);
            type("4");
            ts().dropdown_content.querySelector('[data-value="4"]').click();
            expect(ts().getValue()).toBe("4");
            expect(ts().isOpen).toBe(false);
            jest.advanceTimersByTime(1000);
            expect(ts().isOpen).toBe(false);
            expect(ts().dropdown.style.display).toBe("none");
            expect(document.getElementById("top-n-cut-link").hidden).toBe(false);
        });

        test("Enter right after typing picks the cut typed", () => {
            page({ prev: "1", loaded: true, box: LABELLED(2) });
            create(document, { fetch: jest.fn() });
            open();
            type("9");
            const enter = new KeyboardEvent("keydown", { key: "Enter", keyCode: 13, bubbles: true, cancelable: true });
            ts().focus_node.dispatchEvent(enter);
            expect(ts().getValue()).toBe("9");
            expect(posted()).toEqual(["9"]);
            jest.advanceTimersByTime(1000);
            expect(ts().isOpen).toBe(false);
        });
    });
});
