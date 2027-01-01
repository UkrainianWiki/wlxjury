"use strict";

// job-wait.js: buttons the page disabled while a background job runs (snippets/jobWait.scala.html:
// the files page's "Import files" and "Update monuments", the reuse report's "Scan every contest").
const { init, INTERVAL, MAX_DELAY, UNSURE_AFTER, MIN_POLL_MS, MAX_POLL_MS, nextPoll } =
    require("../public/javascripts/job-wait");
const pollDelays = require("./fixtures/poll-delays");

/** The files page's buttons as the server renders them while the contest's import runs (`files`)
    and while its monument lists are updated (`lists`); each a status, or null for no such job. */
function page({ files = null, lists = null, reload = false } = {}) {
    const importWhy = files ? ' disabled aria-describedby="import-busy-files"' : "";
    const monumentIds = [files && "import-busy-files", lists && "import-busy-lists"].filter(Boolean);
    const monumentsWhy = monumentIds.length ? ` disabled aria-describedby="${monumentIds.join(" ")}"` : "";
    const wait = (id, job, status, buttons, text) => `
        <div id="${id}" role="status" data-job-wait data-src="/admin/jobs/${job}" data-status="${status}"
             data-buttons="${buttons}"${reload ? ' data-reload="true"' : ""}>
          <span data-job-wait-reason>${text}</span>
          <span data-job-wait-unknown hidden>Reload the page to see whether it has finished.</span>
        </div>`;
    document.body.innerHTML = `
      <form id="import-images">
        <textarea name="list">File:Kept as typed.jpg</textarea>
        <button type="submit" id="import-btn"${importWhy}>Import files</button>
        <button type="submit" id="update-monuments-btn"${monumentsWhy}>Update monuments</button>
        ${files ? wait("import-busy-files", 7, files, "import-btn update-monuments-btn", "An import of this contest is running.") : ""}
        ${lists ? wait("import-busy-lists", 8, lists, "update-monuments-btn", "The monument lists are being updated.") : ""}
      </form>
      <form id="upload-period-form"><button type="submit" id="upload-period-save">Save</button></form>`;
}

const el = (id) => document.getElementById(id);
const reasonShown = (id) => !el(id).hidden && !el(id).querySelector("[data-job-wait-reason]").hidden;
const unknownShown = (id) => !el(id).hidden && !el(id).querySelector("[data-job-wait-unknown]").hidden;

/** Answers the polls, in order, each with a job's status JSON or an HTTP status. */
function respond(...bodies) {
    global.fetch = jest.fn();
    bodies.forEach((b) => global.fetch.mockResolvedValueOnce(
        b.httpStatus ? { ok: false, status: b.httpStatus } : { ok: true, status: 200, json: () => Promise.resolve(b) }));
}

/** Runs the poll that is due, and lets its promises settle. */
async function tick(ms = INTERVAL) {
    jest.advanceTimersByTime(ms);
    for (let i = 0; i < 5; i++) await Promise.resolve();
}

// what a test's init() adds to the window (its pageshow listener), taken off again after the test:
// a listener left behind would still hold an earlier test's buttons
let added;
beforeEach(() => {
    jest.useFakeTimers();
    added = [];
    const add = window.addEventListener.bind(window);
    jest.spyOn(window, "addEventListener").mockImplementation((type, listener, options) => {
        added.push([type, listener, options]);
        add(type, listener, options);
    });
});
afterEach(() => {
    added.forEach(([type, listener, options]) => window.removeEventListener(type, listener, options));
    jest.restoreAllMocks();
    jest.useRealTimers();
    delete global.fetch;
});

describe("job-wait", () => {

    // "done" too, as far as this script goes: on the files page job-status.js then loads the page
    // again to show the import's counts, and what was typed goes with it
    test.each(["failed", "cancelled", "done"])(
        "keeps the button disabled while the job runs and gives it back when the job ends %s, the form as typed",
        async (ended) => {
            page({ files: "queued" });
            respond({ status: "running" }, { status: ended });
            init();
            expect(el("import-btn").disabled).toBe(true);
            expect(reasonShown("import-busy-files")).toBe(true);

            await tick();
            expect(global.fetch).toHaveBeenCalledWith("/admin/jobs/7",
                { credentials: "same-origin", headers: { "X-Requested-With": "XMLHttpRequest" } });
            expect(el("import-busy-files").getAttribute("data-status")).toBe("running");
            expect(el("import-btn").disabled).toBe(true);
            expect(el("update-monuments-btn").disabled).toBe(true);

            await tick();
            expect(el("import-btn").disabled).toBe(false);
            expect(el("update-monuments-btn").disabled).toBe(false);
            // the reason is gone, also for a screen reader: a hidden element still describes
            expect(el("import-busy-files").hidden).toBe(true);
            expect(el("import-btn").hasAttribute("aria-describedby")).toBe(false);
            expect(el("update-monuments-btn").hasAttribute("aria-describedby")).toBe(false);
            // nothing reloaded, nothing typed lost, and no more polls
            expect(document.querySelector("textarea[name=list]").value).toBe("File:Kept as typed.jpg");
            await tick();
            expect(global.fetch).toHaveBeenCalledTimes(2);
        });

    test("a button two jobs hold comes back only when both have ended; the other's as soon as its own has", async () => {
        page({ files: "running", lists: "running" });
        global.fetch = jest.fn((url) => Promise.resolve({ ok: true, status: 200,
            json: () => Promise.resolve({ status: url === "/admin/jobs/7" ? "cancelled" : "running" }) }));
        init();
        await tick();
        expect(el("import-btn").disabled).toBe(false);
        expect(el("update-monuments-btn").disabled).toBe(true);
        expect(el("update-monuments-btn").getAttribute("aria-describedby")).toBe("import-busy-lists");
        expect(reasonShown("import-busy-lists")).toBe(true);

        global.fetch = jest.fn(() => Promise.resolve({ ok: true, status: 200, json: () => Promise.resolve({ status: "done" }) }));
        await tick();
        expect(global.fetch).toHaveBeenCalledTimes(1); // the ended job is not asked again
        expect(global.fetch).toHaveBeenCalledWith("/admin/jobs/8", expect.anything());
        expect(el("update-monuments-btn").disabled).toBe(false);
        expect(el("update-monuments-btn").hasAttribute("aria-describedby")).toBe(false);
    });

    test("leaves the buttons its job doesn't hold alone", () => {
        page({ lists: "queued" });
        global.fetch = jest.fn();
        init();
        expect(el("import-btn").disabled).toBe(false);
        expect(el("upload-period-save").disabled).toBe(false);
        expect(el("update-monuments-btn").disabled).toBe(true);
    });

    test("does nothing on a page without a waiting job", async () => {
        page();
        global.fetch = jest.fn();
        init();
        await tick();
        expect(el("import-btn").disabled).toBe(false);
        expect(global.fetch).not.toHaveBeenCalled();
    });

    test.each([401, 403, 404])(
        "a job it can't read (HTTP %i) keeps the button disabled, says to reload the page, and is not asked again",
        async (httpStatus) => {
            page({ lists: "running" });
            respond({ httpStatus });
            init();
            await tick();
            expect(el("update-monuments-btn").disabled).toBe(true);
            // the reason stays, with what to do
            expect(reasonShown("import-busy-lists")).toBe(true);
            expect(unknownShown("import-busy-lists")).toBe(true);
            expect(el("update-monuments-btn").getAttribute("aria-describedby")).toBe("import-busy-lists");
            await tick(MAX_DELAY);
            expect(global.fetch).toHaveBeenCalledTimes(1);
        });

    test("a job the page was told it can't read (no data-src) holds its button and is never asked", async () => {
        page({ lists: "running" });
        el("import-busy-lists").removeAttribute("data-src");
        el("import-busy-lists").querySelector("[data-job-wait-unknown]").hidden = false;
        global.fetch = jest.fn();
        init();
        await tick(MAX_DELAY);
        expect(global.fetch).not.toHaveBeenCalled();
        expect(el("update-monuments-btn").disabled).toBe(true);
        expect(unknownShown("import-busy-lists")).toBe(true);
        expect(el("import-btn").disabled).toBe(false);
    });

    test("a failing network is tried again, slower, up to 30 s apart, the button disabled until an answer comes", async () => {
        page({ files: "running" });
        global.fetch = jest.fn().mockRejectedValue(new Error("offline"));
        init();
        await tick();
        expect(global.fetch).toHaveBeenCalledTimes(1);
        await tick(INTERVAL); // the second try is later than the usual interval
        expect(global.fetch).toHaveBeenCalledTimes(1);
        for (let i = 0; i < 12; i++) await tick(MAX_DELAY);
        expect(global.fetch).toHaveBeenCalledTimes(13);
        expect(el("import-btn").disabled).toBe(true);
        expect(reasonShown("import-busy-files")).toBe(true);

        global.fetch = jest.fn(() => Promise.resolve({ ok: true, status: 200, json: () => Promise.resolve({ status: "failed" }) }));
        await tick(MAX_DELAY);
        expect(el("import-btn").disabled).toBe(false);
    });

    test("a long outage says to reload the page after a few failed polls in a row, still retrying; an answer takes it back", async () => {
        page({ files: "running" });
        const answers = [];
        global.fetch = jest.fn(() => answers.length ? answers.shift()() : Promise.reject(new Error("offline")));
        init();
        await tick();
        for (let i = 1; i < UNSURE_AFTER; i++) {
            // a short failure says nothing
            expect(unknownShown("import-busy-files")).toBe(false);
            await tick(MAX_DELAY);
        }
        expect(global.fetch).toHaveBeenCalledTimes(UNSURE_AFTER);
        expect(unknownShown("import-busy-files")).toBe(true);
        expect(reasonShown("import-busy-files")).toBe(true);
        expect(el("import-btn").disabled).toBe(true);

        // a server error counts as the network's, and it keeps trying
        answers.push(() => Promise.resolve({ ok: false, status: 502 }));
        await tick(MAX_DELAY);
        expect(global.fetch).toHaveBeenCalledTimes(UNSURE_AFTER + 1);
        expect(unknownShown("import-busy-files")).toBe(true);

        // an answer: the job still runs, the page can tell again
        answers.push(() => Promise.resolve({ ok: true, status: 200, json: () => Promise.resolve({ status: "running" }) }));
        await tick(MAX_DELAY);
        expect(unknownShown("import-busy-files")).toBe(false);
        expect(el("import-btn").disabled).toBe(true);

        // the count starts again: one more failure says nothing
        await tick();
        expect(unknownShown("import-busy-files")).toBe(false);
    });

    test("a server error is tried again like a failing network, not read as the job's end", async () => {
        page({ files: "running" });
        respond({ httpStatus: 503 }, { status: "cancelled" });
        init();
        await tick();
        expect(el("import-btn").disabled).toBe(true);
        expect(unknownShown("import-busy-files")).toBe(false);
        await tick(MAX_DELAY);
        expect(el("import-btn").disabled).toBe(false);
    });

    test("a page that asks for it (data-reload) is loaded again when the job ends, whatever its end", async () => {
        for (const ended of ["done", "failed", "cancelled"]) {
            page({ files: "running", reload: true });
            respond({ status: "running" }, { status: ended });
            const reload = jest.fn();
            init({ reload });
            await tick();
            expect(reload).not.toHaveBeenCalled();
            await tick();
            expect(reload).toHaveBeenCalledTimes(1);
        }
    });

    test("a page restored by Back keeps the button disabled while its job still runs (after submit-once gave it back)", async () => {
        page({ files: "running" });
        respond({ status: "running" });
        init();
        // submit-once.js's reset on pageshow: every submit button of its forms enabled
        el("import-btn").disabled = false;
        window.dispatchEvent(Object.assign(new Event("pageshow"), { persisted: true }));
        jest.advanceTimersByTime(0);
        expect(el("import-btn").disabled).toBe(true);
    });
});

describe("job-wait's poll interval", () => {
    test("asks first 250 ms after the page's load, not after its own 3 s, then at the answer's pollMs", async () => {
        page({ files: "running" });
        respond({ status: "running", pollMs: 500 }, { status: "done" });
        init();
        await tick(249);
        expect(global.fetch).not.toHaveBeenCalled();
        await tick(1);
        expect(global.fetch).toHaveBeenCalledTimes(1);
        await tick(499);
        expect(global.fetch).toHaveBeenCalledTimes(1);
        await tick(1);
        expect(global.fetch).toHaveBeenCalledTimes(2);
        expect(el("import-btn").disabled).toBe(false);
    });

    test("polls again after the server's pollMs of at least 250 ms, else after its own interval", async () => {
        page({ files: "running" });
        respond({ status: "running", pollMs: 500 }, { status: "running", pollMs: 10 }, { status: "done" });
        init();
        await tick(INTERVAL);
        expect(global.fetch).toHaveBeenCalledTimes(1);
        await tick(499);
        expect(global.fetch).toHaveBeenCalledTimes(1);
        await tick(1);
        expect(global.fetch).toHaveBeenCalledTimes(2);
        // an answer's 10 ms is below MIN_POLL_MS: its own interval again
        await tick(INTERVAL - 1);
        expect(global.fetch).toHaveBeenCalledTimes(2);
        await tick(1);
        expect(global.fetch).toHaveBeenCalledTimes(3);
        expect(el("import-btn").disabled).toBe(false);
    });

    test("polls again after its own interval when an answer's pollMs is above 60 s, which setTimeout could overflow", async () => {
        page({ files: "running" });
        respond({ status: "running", pollMs: 2592000000 }, { status: "done" });
        init();
        await tick(INTERVAL);
        expect(global.fetch).toHaveBeenCalledTimes(1);
        await tick(INTERVAL - 1);
        expect(global.fetch).toHaveBeenCalledTimes(1);
        await tick(1);
        expect(global.fetch).toHaveBeenCalledTimes(2);
        expect(el("import-btn").disabled).toBe(false);
    });

    test("nextPoll keeps the same rule as job-status.js's nextPollDelay: pollMs from 250 ms to 60 s, else INTERVAL", () => {
        pollDelays.check(nextPoll, INTERVAL);
        expect([MIN_POLL_MS, MAX_POLL_MS]).toEqual([250, 60000]);
    });
});
