"use strict";

// round-form-wait.js: a round form refused to wait for another round's job (UI-path plan Q7).
const { init, INTERVAL, MAX_DELAY, MAX_ERRORS, MIN_POLL_MS, MAX_POLL_MS, nextPoll } =
    require("../public/javascripts/round-form-wait");
const pollDelays = require("./fixtures/poll-delays");

function page(status) {
    document.body.innerHTML = `
      <div class="alert alert-warning" id="round-form-wait" data-src="/admin/jobs/7" data-status="${status}"
           data-progress-text="{0} of {1} {2}">
        <p id="round-form-wait-running">Round 3 is being distributed: <span id="round-form-wait-progress"></span></p>
        <p id="round-form-wait-done" hidden>Round 3 has finished. You can save now.</p>
        <p id="round-form-wait-ended" hidden>Round 3's job stopped before it finished.</p>
        <p id="round-form-wait-unknown" hidden>Its progress can't be shown here.</p>
      </div>
      <form id="round-form">
        <input name="name" value="Kept as entered">
        <button type="submit" id="round-form-save-find">Save and find matching files</button>
      </form>`;
}

const buttons = () => Array.from(document.querySelectorAll("#round-form button"));
const shown = (id) => !document.getElementById(id).hidden;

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

beforeEach(() => jest.useFakeTimers());
afterEach(() => { jest.useRealTimers(); delete global.fetch; });

describe("round-form-wait", () => {

    test("disables Save while the job runs, shows its progress, then says it has finished and enables Save", async () => {
        page("running");
        respond({ status: "running", progressDone: 1200, progressTotal: 1800, progressUnit: "files" },
            { status: "done", progressDone: 1800, progressTotal: 1800, progressUnit: "files" });
        init();
        expect(buttons().every((b) => b.disabled)).toBe(true);
        expect(shown("round-form-wait-running")).toBe(true);

        await tick();
        expect(global.fetch).toHaveBeenCalledWith("/admin/jobs/7",
            { credentials: "same-origin", headers: { "X-Requested-With": "XMLHttpRequest" } });
        expect(document.getElementById("round-form-wait-progress").textContent).toBe("1,200 of 1,800 files");
        expect(buttons().every((b) => b.disabled)).toBe(true);

        await tick();
        expect(shown("round-form-wait-done")).toBe(true);
        expect(shown("round-form-wait-running")).toBe(false);
        expect(buttons().every((b) => !b.disabled)).toBe(true);
        expect(document.getElementById("round-form-wait").classList.contains("alert-success")).toBe(true);
        // the form as entered: nothing reloaded
        expect(document.querySelector("input[name=name]").value).toBe("Kept as entered");
        await tick();
        expect(global.fetch).toHaveBeenCalledTimes(2);
    });

    test("says a failed job stopped, Save enabled, and stops polling", async () => {
        page("queued");
        respond({ status: "failed" });
        init();
        await tick();
        expect(shown("round-form-wait-ended")).toBe(true);
        expect(shown("round-form-wait-done")).toBe(false);
        expect(buttons().every((b) => !b.disabled)).toBe(true);
        await tick();
        expect(global.fetch).toHaveBeenCalledTimes(1);
    });

    test("says the progress can't be shown, enables Save and stops when the job can't be read (signed out, no access)", async () => {
        page("running");
        respond({ httpStatus: 404 });
        init();
        await tick();
        expect(buttons().every((b) => !b.disabled)).toBe(true);
        expect(shown("round-form-wait-unknown")).toBe(true);
        expect(shown("round-form-wait-running")).toBe(false);
        await tick();
        expect(global.fetch).toHaveBeenCalledTimes(1);
    });

    test("retries a failing network slower, up to 30 s apart, then gives up saying so", async () => {
        page("running");
        global.fetch = jest.fn().mockRejectedValue(new Error("offline"));
        init();
        await tick();
        let delays = 0;
        for (let i = 1; i < MAX_ERRORS; i++) {
            expect(shown("round-form-wait-unknown")).toBe(false);
            await tick(MAX_DELAY);
            delays++;
        }
        expect(global.fetch).toHaveBeenCalledTimes(MAX_ERRORS);
        expect(delays).toBe(MAX_ERRORS - 1);
        expect(shown("round-form-wait-unknown")).toBe(true);
        expect(buttons().every((b) => !b.disabled)).toBe(true);
        await tick(MAX_DELAY);
        expect(global.fetch).toHaveBeenCalledTimes(MAX_ERRORS);
    });

    test("does nothing on a page without the box", () => {
        document.body.innerHTML = '<form id="round-form"><button type="submit">Save</button></form>';
        global.fetch = jest.fn();
        init();
        expect(document.querySelector("button").disabled).toBe(false);
        expect(global.fetch).not.toHaveBeenCalled();
    });
});

describe("round-form-wait's poll interval", () => {
    test("asks first 250 ms after the page's load, not after its own 3 s, then at the answer's pollMs", async () => {
        page("running");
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
        expect(shown("round-form-wait-done")).toBe(true);
    });

    test("polls again after the server's pollMs of at least 250 ms, else after its own interval", async () => {
        page("running");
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
        expect(shown("round-form-wait-done")).toBe(true);
    });

    test("polls again after its own interval when an answer's pollMs is above 60 s, which setTimeout could overflow", async () => {
        page("running");
        respond({ status: "running", pollMs: 2592000000 }, { status: "done" });
        init();
        await tick(INTERVAL);
        expect(global.fetch).toHaveBeenCalledTimes(1);
        await tick(INTERVAL - 1);
        expect(global.fetch).toHaveBeenCalledTimes(1);
        await tick(1);
        expect(global.fetch).toHaveBeenCalledTimes(2);
        expect(shown("round-form-wait-done")).toBe(true);
    });

    test("nextPoll keeps the same rule as job-status.js's nextPollDelay: pollMs from 250 ms to 60 s, else INTERVAL", () => {
        pollDelays.check(nextPoll, INTERVAL);
        expect([MIN_POLL_MS, MAX_POLL_MS]).toEqual([250, 60000]);
    });
});
