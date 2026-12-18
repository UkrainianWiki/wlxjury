"use strict";

// The cases every copy of the poll rule is tested with: job-status.js's nextPollDelay and the
// nextPoll of job-wait.js and round-form-wait.js. An answer's pollMs is used from MIN_POLL_MS
// (250) to MAX_POLL_MS (60000); anything else leaves the script at its own 3 s. 2592000000 ms
// (30 days) is past setTimeout's 2^31 - 1 ms, which would run at once.
module.exports = {
    used: [250, 500, 3000, 60000],
    ignored: [undefined, null, "500", NaN, Infinity, -Infinity, 249, 0, -1, 60001, 2592000000],

    /** Runs the cases on `delay(answer)`, whose own interval is `fallback`. */
    check(delay, fallback) {
        this.used.forEach((ms) => expect([ms, delay({ status: "running", pollMs: ms })]).toEqual([ms, ms]));
        this.ignored.forEach((ms) => expect([ms, delay({ status: "running", pollMs: ms })]).toEqual([ms, fallback]));
        expect(delay({ status: "running" })).toBe(fallback);
        expect(delay(null)).toBe(fallback);
    }
};
