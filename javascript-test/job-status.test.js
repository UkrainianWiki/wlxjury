/** @jest-environment node */
"use strict";

const { formatJobStatus, formatJobProgress, pollJobStatus, reloadTarget, doneTarget, nextPollDelay, MIN_POLL_MS,
    MAX_POLL_MS } = require("../public/javascripts/job-status");
const pollDelays = require("./fixtures/poll-delays");

// ---------------------------------------------------------------------------
// formatJobStatus – pure logic, no DOM needed
// ---------------------------------------------------------------------------

describe("formatJobStatus", () => {

    const running = {
        status: "running", title: "Distributing images to round 7",
        progressDone: 40000, progressTotal: 115101, progressUnit: "images",
        details: { imagesAdded: 12345 }
    };

    test("shows a running job's progress, percentage and images added", () => {
        expect(formatJobStatus(running)).toBe(
            "Distributing images to round 7: 40,000 / 115,101 images (34%), 12,345 added…");
    });

    test("shows 'starting' before the first step reports progress", () => {
        expect(formatJobStatus({ status: "running", title: "Distributing", details: {} }))
            .toBe("Distributing: starting…");
    });

    test("shows the queue position of a queued job", () => {
        expect(formatJobStatus({ status: "queued", queuePosition: 2 })).toBe("Queued (2 ahead)");
        expect(formatJobStatus({ status: "queued", queuePosition: 0 })).toBe("Queued");
    });

    test("shows where a failed job stopped and why", () => {
        expect(formatJobStatus(Object.assign({}, running, { status: "failed", error: "Deadlock" })))
            .toBe("Failed at 40,000 / 115,101 images (34%), 12,345 added: Deadlock");
    });

    test("shows a cancelled job's progress", () => {
        expect(formatJobStatus(Object.assign({}, running, { status: "cancelled" })))
            .toBe("Cancelled at 40,000 / 115,101 images (34%), 12,345 added");
    });

    test("shows a finished job's result", () => {
        expect(formatJobStatus({ status: "done", details: { imagesAdded: 5 } })).toBe("Done, 5 added");
    });

    test("works for a kind without details or a total", () => {
        expect(formatJobStatus({ status: "running", title: "Importing", progressDone: 3, progressUnit: "pages" }))
            .toBe("Importing: 3 pages…");
    });

    test("shows an import's counts, leaving out the zero ones", () => {
        expect(formatJobStatus({
            status: "running", title: "Importing files from Category:X",
            progressDone: 100, progressTotal: 400, progressUnit: "files",
            details: { inserted: 1200, linked: 0, updated: 3, monumentIdsChanged: 0, missingTitles: [] }
        })).toBe("Importing files from Category:X: 100 / 400 files (25%), 1,200 new, 3 updated…");
        expect(formatJobStatus({ status: "done", details: { inserted: 0, missing: 300, missingTitles: ["File:A.jpg", "File:B.jpg"] } }))
            .toBe("Done, 300 not found");
        expect(formatJobStatus({ status: "done", details: { monuments: 51234 } })).toBe("Done, 51,234 monuments");
        expect(formatJobStatus({ status: "done", details: { inserted: 0, updated: 0 } })).toBe("Done");
    });

    test("shows whether a page import left out files in no country category", () => {
        expect(formatJobStatus({ status: "done", details: { inserted: 4, notInCountries: 3, byCountry: true } }))
            .toBe("Done, 4 new, 3 left out as in no country category");
        expect(formatJobStatus({ status: "done", details: { inserted: 4, notInCountries: 0, byCountry: false } }))
            .toBe("Done, 4 new, no file in a country category: none left out");
        expect(formatJobStatus({ status: "done", details: { inserted: 4, byCountry: null } })).toBe("Done, 4 new");
    });
});

describe("formatJobStatus under a label (data-labelled)", () => {
    const monumentIds = {
        status: "running", title: "Updating the monument ids of the files from Category:Images from WLM 2025",
        progressDone: 1034, progressTotal: 38248, progressUnit: "files",
        details: { inserted: 0, monumentIdsChanged: 33 }
    };

    test("carries only the progress, not the title the label already shows", () => {
        const text = formatJobStatus(monumentIds, { labelled: true });
        expect(text).toBe("1,034 / 38,248 files (2%), 33 monument ids changed…");
        expect(text).not.toContain("Updating");
    });

    test("shows a monument list update's pages and monuments without a total", () => {
        expect(formatJobStatus({ status: "running", title: "Updating the monument lists of WLM 2025",
            progressDone: 260, progressUnit: "list pages", details: { monuments: 15839 } }, { labelled: true }))
            .toBe("260 list pages, 15,839 monuments…");
    });

    test("says Starting before the first step reports progress", () => {
        expect(formatJobStatus({ status: "running", title: "Distributing", details: {} }, { labelled: true }))
            .toBe("Starting…");
    });

    test("leaves the other states as they are", () => {
        expect(formatJobStatus(Object.assign({}, monumentIds, { status: "failed", error: "Deadlock" }), { labelled: true }))
            .toBe("Failed at 1,034 / 38,248 files (2%), 33 monument ids changed: Deadlock");
        expect(formatJobStatus({ status: "queued", queuePosition: 1 }, { labelled: true })).toBe("Queued (1 ahead)");
    });
});

describe("formatJobStatus with the page's count labels (data-count-texts)", () => {
    const texts = { firstUploadsRecorded: "записано: {0}", firstUploadsUnanswered: "без ответа: {0}" };

    test("labels a count by the page's text, its count in place of {0}", () => {
        expect(formatJobStatus({ status: "done", details: { firstUploadsRecorded: 1200, firstUploadsUnanswered: 3 } },
            { counts: texts })).toBe("Done, записано: 1,200, без ответа: 3");
    });

    test("leaves out a zero count, and a count the page gives no label for", () => {
        expect(formatJobStatus({ status: "done", details: { firstUploadsRecorded: 0, firstUploadsUnanswered: 2 } },
            { counts: texts })).toBe("Done, без ответа: 2");
        expect(formatJobStatus({ status: "done", details: { firstUploadsRecorded: 5 } })).toBe("Done");
    });

    test("doesn't label another job's generic count as a first upload", () => {
        expect(formatJobStatus({ status: "done", details: { checked: 7, unanswered: 2 } }, { counts: texts })).toBe("Done");
    });
});

describe("formatJobProgress", () => {
    test("caps the percentage at 100 and leaves out an empty total", () => {
        expect(formatJobProgress({ progressDone: 12, progressTotal: 10 })).toBe("12 / 10 (100%)");
        expect(formatJobProgress({ progressDone: 0, progressTotal: 0 })).toBe("");
    });
});

// ---------------------------------------------------------------------------
// pollJobStatus – with a fake element and fetch
// ---------------------------------------------------------------------------

function fakeElement(status, extraAttrs) {
    const attrs = Object.assign({ "data-src": "/admin/jobs/1", "data-status": status, "data-reload-on-done": "true",
        "data-denied-text": "No access" }, extraAttrs || {});
    const parts = {
        ".job-status-text": { textContent: "" },
        // the hidden attribute, as the partial renders it (no style object: a style write fails the test)
        ".job-retry": { hidden: true },
        ".job-cancel": { hidden: false }
    };
    return {
        getAttribute: (k) => attrs[k],
        setAttribute: (k, v) => { attrs[k] = v; },
        querySelector: (sel) => parts[sel],
        parts: parts
    };
}

function respond(...bodies) {
    let i = 0;
    global.fetch = jest.fn(() => Promise.resolve({ json: () => Promise.resolve(bodies[Math.min(i++, bodies.length - 1)]) }));
}

describe("pollJobStatus", () => {
    beforeEach(() => jest.useFakeTimers());
    afterEach(() => { jest.useRealTimers(); delete global.fetch; });

    test("shows Retry and Cancel for a failed job and stops polling", async () => {
        respond({ status: "failed", error: "boom" });
        const el = fakeElement("running");
        await pollJobStatus(el, { reload: jest.fn() });
        expect(el.parts[".job-status-text"].textContent).toBe("Failed: boom");
        expect(el.parts[".job-retry"].hidden).toBe(false);
        expect(el.parts[".job-cancel"].hidden).toBe(false);
        expect(global.fetch).toHaveBeenCalledTimes(1);
    });

    test("under a label, each poll shows only the progress; without one, the title too", async () => {
        const body = { status: "running", title: "Updating the monument lists of WLM 2025",
            progressDone: 260, progressUnit: "list pages", details: { monuments: 15839 } };
        respond(body);
        const labelled = fakeElement("running", { "data-labelled": "true" });
        await pollJobStatus(labelled, { reload: jest.fn() });
        expect(labelled.parts[".job-status-text"].textContent).toBe("260 list pages, 15,839 monuments…");
        respond(body);
        const plain = fakeElement("running");
        await pollJobStatus(plain, { reload: jest.fn() });
        expect(plain.parts[".job-status-text"].textContent)
            .toBe("Updating the monument lists of WLM 2025: 260 list pages, 15,839 monuments…");
    });

    test("labels the counts with the element's data-count-texts", async () => {
        respond({ status: "done", details: { firstUploadsUnchecked: 4 } });
        const el = fakeElement("done", { "data-count-texts": JSON.stringify({ firstUploadsUnchecked: "{0} non vérifiés" }) });
        await pollJobStatus(el, { reload: jest.fn() });
        expect(el.parts[".job-status-text"].textContent).toBe("Done, 4 non vérifiés");
        respond({ status: "done", details: { firstUploadsUnchecked: 4 } });
        const broken = fakeElement("done", { "data-count-texts": "{not json" });
        await pollJobStatus(broken, { reload: jest.fn() });
        expect(broken.parts[".job-status-text"].textContent).toBe("Done");
    });

    test("shows Retry but not Cancel for a failed job its handler won't cancel (an account join)", async () => {
        respond({ status: "failed", error: "boom", details: { cancellable: false } });
        const el = fakeElement("running");
        await pollJobStatus(el, { reload: jest.fn() });
        expect(el.parts[".job-retry"].hidden).toBe(false);
        expect(el.parts[".job-cancel"].hidden).toBe(true);
    });

    test("polls while the job runs and reloads the page when it is done", async () => {
        respond({ status: "running", title: "Distributing", progressDone: 1, progressTotal: 2 }, { status: "done" });
        const reload = jest.fn();
        const el = fakeElement("queued");
        await pollJobStatus(el, { reload: reload, interval: 1000 });
        expect(el.parts[".job-retry"].hidden).toBe(true);
        expect(reload).not.toHaveBeenCalled();
        await jest.advanceTimersByTimeAsync(1000);
        for (let i = 0; i < 10; i++) await Promise.resolve();
        expect(global.fetch).toHaveBeenCalledTimes(2);
        expect(reload).toHaveBeenCalledTimes(1);
        expect(el.parts[".job-cancel"].hidden).toBe(true);
    });

    test("opens a page a POST rendered at its GET URL when the job is done, never posting the form again", async () => {
        respond({ status: "running", title: "Importing" }, { status: "done" });
        const location = { reload: jest.fn(), replace: jest.fn() };
        global.window = { location: location };
        try {
            const posted = fakeElement("running", { "data-reload-url": "/contest/7/images" });
            await pollJobStatus(posted, { interval: 1000 });
            await jest.advanceTimersByTimeAsync(1000);
            for (let i = 0; i < 10; i++) await Promise.resolve();
            expect(location.replace).toHaveBeenCalledWith("/contest/7/images");
            expect(location.reload).not.toHaveBeenCalled();
        } finally {
            delete global.window;
        }
    });

    test("reloads a page opened by a GET (no data-reload-url) as before", async () => {
        respond({ status: "running", title: "Importing" }, { status: "done" });
        const location = { reload: jest.fn(), replace: jest.fn() };
        global.window = { location: location };
        try {
            await pollJobStatus(fakeElement("running"), { interval: 1000 });
            await jest.advanceTimersByTimeAsync(1000);
            for (let i = 0; i < 10; i++) await Promise.resolve();
            expect(location.reload).toHaveBeenCalledTimes(1);
            expect(location.replace).not.toHaveBeenCalled();
        } finally {
            delete global.window;
        }
    });

    test("goes to the page's data-done-url when the job is done (a round's distribute: its statistics)", async () => {
        respond({ status: "running", title: "Distributing" }, { status: "done" });
        const location = { reload: jest.fn(), replace: jest.fn() };
        global.window = { location: location };
        try {
            const review = fakeElement("running", { "data-done-url": "/roundstat/5?distributed=9" });
            await pollJobStatus(review, { interval: 1000 });
            await jest.advanceTimersByTimeAsync(1000);
            for (let i = 0; i < 10; i++) await Promise.resolve();
            expect(location.replace).toHaveBeenCalledWith("/roundstat/5?distributed=9");
            expect(location.reload).not.toHaveBeenCalled();
        } finally {
            delete global.window;
        }
    });

    test("stays on a page with a data-done-url when the job fails or is cancelled", async () => {
        for (const ended of [{ status: "failed", error: "boom" }, { status: "cancelled" }]) {
            respond({ status: "running", title: "Distributing" }, ended);
            const location = { reload: jest.fn(), replace: jest.fn() };
            global.window = { location: location };
            try {
                const review = fakeElement("running", { "data-done-url": "/roundstat/5?distributed=9" });
                await pollJobStatus(review, { interval: 1000 });
                await jest.advanceTimersByTimeAsync(1000);
                for (let i = 0; i < 10; i++) await Promise.resolve();
                expect(location.replace).not.toHaveBeenCalled();
                expect(location.reload).not.toHaveBeenCalled();
            } finally {
                delete global.window;
            }
        }
    });

    test("reloads a page that asks for it (data-reload-on-failed) once when a job it saw running fails, never to the done URL", async () => {
        respond({ status: "running", title: "Disqualifying" }, { status: "failed", error: "boom" });
        const location = { reload: jest.fn(), replace: jest.fn() };
        global.window = { location: location };
        try {
            const tab = fakeElement("running", { "data-reload-on-failed": "true", "data-done-url": "/rounds/5/files?tab=dq" });
            await pollJobStatus(tab, { interval: 1000 });
            expect(location.reload).not.toHaveBeenCalled();
            await jest.advanceTimersByTimeAsync(1000);
            for (let i = 0; i < 10; i++) await Promise.resolve();
            expect(location.reload).toHaveBeenCalledTimes(1);
            expect(location.replace).not.toHaveBeenCalled();
            // the poll has stopped: nothing asks again, nothing reloads again
            await jest.advanceTimersByTimeAsync(5000);
            expect(global.fetch).toHaveBeenCalledTimes(2);
            expect(location.reload).toHaveBeenCalledTimes(1);
        } finally {
            delete global.window;
        }
    });

    test("opens a page a POST rendered at its GET URL when a job fails on a page with data-reload-on-failed", async () => {
        respond({ status: "running", title: "Disqualifying" }, { status: "failed", error: "boom" });
        const location = { reload: jest.fn(), replace: jest.fn() };
        global.window = { location: location };
        try {
            const posted = fakeElement("queued", { "data-reload-on-failed": "true", "data-reload-url": "/rounds/5/files?tab=dq" });
            await pollJobStatus(posted, { interval: 1000 });
            await jest.advanceTimersByTimeAsync(1000);
            for (let i = 0; i < 10; i++) await Promise.resolve();
            expect(location.replace).toHaveBeenCalledWith("/rounds/5/files?tab=dq");
            expect(location.reload).not.toHaveBeenCalled();
        } finally {
            delete global.window;
        }
    });

    test("with data-reload-on-failed, doesn't reload a page that showed an already failed job, nor for a cancelled one", async () => {
        const reloadFailed = jest.fn();
        respond({ status: "failed", error: "boom" });
        await pollJobStatus(fakeElement("failed", { "data-reload-on-failed": "true" }), { reload: jest.fn(), reloadFailed: reloadFailed });
        respond({ status: "running", title: "Disqualifying" }, { status: "cancelled" });
        await pollJobStatus(fakeElement("running", { "data-reload-on-failed": "true" }),
            { reload: jest.fn(), reloadFailed: reloadFailed, interval: 1000 });
        await jest.advanceTimersByTimeAsync(1000);
        for (let i = 0; i < 10; i++) await Promise.resolve();
        expect(reloadFailed).not.toHaveBeenCalled();
    });

    test("doesn't reload a page that showed an already finished job", async () => {
        respond({ status: "done" });
        const reload = jest.fn();
        await pollJobStatus(fakeElement("done"), { reload: reload });
        expect(reload).not.toHaveBeenCalled();
    });

    test("stops polling and says so when access to the job is denied", async () => {
        for (const code of [401, 403]) {
            global.fetch = jest.fn(() => Promise.resolve({ status: code, json: () => Promise.reject(new Error("html")) }));
            const el = fakeElement("running");
            await pollJobStatus(el, { reload: jest.fn(), interval: 1000 });
            await jest.advanceTimersByTimeAsync(10000);
            expect(global.fetch).toHaveBeenCalledTimes(1);
            expect(el.parts[".job-status-text"].textContent).toBe("No access");
            expect(el.parts[".job-cancel"].hidden).toBe(true);
        }
    });

    test("keeps retrying, slower, after another failure", async () => {
        global.fetch = jest.fn(() => Promise.resolve({ status: 500, json: () => Promise.reject(new Error("html")) }));
        await pollJobStatus(fakeElement("running"), { reload: jest.fn(), interval: 1000 });
        await jest.advanceTimersByTimeAsync(2000);
        expect(global.fetch).toHaveBeenCalledTimes(2);
    });
});

// ---------------------------------------------------------------------------
// reloadTarget – pure: a path of this site only
// ---------------------------------------------------------------------------

describe("the poll interval", () => {
    beforeEach(() => jest.useFakeTimers());
    afterEach(() => { jest.useRealTimers(); delete global.fetch; });

    test("nextPollDelay takes the answer's pollMs from 250 ms to 60 s, else the page's own interval", () => {
        pollDelays.check((p) => nextPollDelay(p, 3000), 3000);
        expect([MIN_POLL_MS, MAX_POLL_MS]).toEqual([250, 60000]);
    });

    test("polls again after the server's pollMs, not the page's interval", async () => {
        respond({ status: "running", pollMs: 500 }, { status: "running", pollMs: 500 }, { status: "done" });
        const reload = jest.fn();
        await pollJobStatus(fakeElement("running"), { reload: reload, interval: 3000 });
        expect(global.fetch).toHaveBeenCalledTimes(1);
        await jest.advanceTimersByTimeAsync(499);
        expect(global.fetch).toHaveBeenCalledTimes(1);
        await jest.advanceTimersByTimeAsync(1);
        expect(global.fetch).toHaveBeenCalledTimes(2);
        await jest.advanceTimersByTimeAsync(500);
        for (let i = 0; i < 10; i++) await Promise.resolve();
        expect(global.fetch).toHaveBeenCalledTimes(3);
        expect(reload).toHaveBeenCalledTimes(1);
    });

    test("keeps the page's interval when an answer's pollMs is below 250 ms", async () => {
        respond({ status: "running", pollMs: 10 }, { status: "done" });
        await pollJobStatus(fakeElement("running"), { reload: jest.fn(), interval: 3000 });
        await jest.advanceTimersByTimeAsync(2999);
        expect(global.fetch).toHaveBeenCalledTimes(1);
        await jest.advanceTimersByTimeAsync(1);
        expect(global.fetch).toHaveBeenCalledTimes(2);
    });

    test("keeps the page's interval when an answer's pollMs is above 60 s, which setTimeout could overflow", async () => {
        respond({ status: "running", pollMs: 2592000000 }, { status: "done" });
        await pollJobStatus(fakeElement("running"), { reload: jest.fn(), interval: 3000 });
        await jest.advanceTimersByTimeAsync(2999);
        expect(global.fetch).toHaveBeenCalledTimes(1);
        await jest.advanceTimersByTimeAsync(1);
        expect(global.fetch).toHaveBeenCalledTimes(2);
    });
});

describe("reloadTarget", () => {
    const el = (url) => ({ getAttribute: (k) => (k === "data-reload-url" ? url : undefined) });

    test("gives a path of this site", () => {
        expect(reloadTarget(el("/contest/7/images"))).toBe("/contest/7/images");
        expect(reloadTarget(el("/admin/rounds/edit?id=3&contestId=7"))).toBe("/admin/rounds/edit?id=3&contestId=7");
    });

    test("gives none for anything else: no attribute, another host, a relative path", () => {
        for (const url of [undefined, null, "", "//other.example/x", "/\\other.example/x", "https://other.example/x", "contest/7"]) {
            expect(reloadTarget(el(url))).toBeNull();
        }
    });
});

// ---------------------------------------------------------------------------
// doneTarget – pure: data-done-url if a path of this site, else reloadTarget
// ---------------------------------------------------------------------------

describe("doneTarget", () => {
    const el = (attrs) => ({ getAttribute: (k) => attrs[k] });

    test("gives the done URL if it is a path of this site", () => {
        expect(doneTarget(el({ "data-done-url": "/roundstat/5?distributed=9", "data-reload-url": "/x" })))
            .toBe("/roundstat/5?distributed=9");
    });

    test("falls back to the reload URL, or none, for anything else", () => {
        for (const url of [undefined, null, "", "//other.example/x", "/\\other.example/x", "https://other.example/x", "roundstat/5"]) {
            expect(doneTarget(el({ "data-done-url": url, "data-reload-url": "/contest/7/images" }))).toBe("/contest/7/images");
            expect(doneTarget(el({ "data-done-url": url }))).toBeNull();
        }
    });
});
