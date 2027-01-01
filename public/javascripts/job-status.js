/**
 * Background job status (services.jobs): any element
 *   <div class="job-status" data-src="/admin/jobs/ID" data-status="running">
 * rendered by web/app/views/snippets/jobStatus.scala.html is refreshed from its JSON
 * endpoint while the job is queued or running.
 *
 * formatJobStatus(p, opts) – pure: the text for a status object (GET /admin/jobs/:id). With
 *                      opts.labelled (the element shows its label above the text: the
 *                      partial's data-labelled), the text carries only the progress, not the
 *                      job's title, so the label isn't said twice. opts.counts: the page's
 *                      labels of the counts that have message keys (data-count-texts).
 * nextPollDelay(p, fallback) – pure: the delay before the next poll of a job still active: the
 *                      answer's pollMs (the server's jobs.statusPollInterval) if it is a number from
 *                      MIN_POLL_MS to MAX_POLL_MS, else `fallback` (the page's own interval, 3 s).
 *                      The upper bound matters: setTimeout runs a delay of 2^31 ms or more at once.
 * pollJobStatus(el)  – the fetch/poll loop for one element; shows the Retry button of a
 *                      failed job and the Cancel button of an active or failed one, and
 *                      reloads the page when a job finishes (data-reload-on-done), so its
 *                      results (image counts, the round's state) show; a page rendered by a
 *                      POST (a refused form) is opened at its GET URL instead
 *                      (data-reload-url, reloadTarget), never posted again; a page that
 *                      names where to go when the job is done goes there instead
 *                      (data-done-url, doneTarget: a round's distribute, to its statistics);
 *                      a failed or cancelled job stays on the page, but on a page that asks
 *                      for a reload when a job it saw active fails (data-reload-on-failed: a
 *                      notice the server renders beside a failed job), which is opened again
 *                      once, at its own address (reloadTarget, never data-done-url). On 401 or 403
 *                      (signed out, or no access to the job) it stops and shows the
 *                      element's data-denied-text; on other failures it retries, slower.
 * reloadTarget(el)   – pure: the element's data-reload-url if it is a path of this site
 *                      ("/…", not "//…"), else null (a plain reload).
 * doneTarget(el)     – pure: the element's data-done-url if it is a path of this site, else
 *                      reloadTarget(el).
 * initJobStatuses()  – starts pollJobStatus for every .job-status element.
 */

function localPath(url) {
    return typeof url === "string" && url.charAt(0) === "/" && url.charAt(1) !== "/" && url.charAt(1) !== "\\" ? url : null;
}

function reloadTarget(el) {
    return localPath(el.getAttribute("data-reload-url"));
}

function doneTarget(el) {
    return localPath(el.getAttribute("data-done-url")) || reloadTarget(el);
}

function formatCount(n) {
    return Number(n).toLocaleString("en-US");
}

function formatJobProgress(p) {
    var unit = p.progressUnit ? " " + p.progressUnit : "";
    if (p.progressDone != null && p.progressTotal != null && p.progressTotal > 0) {
        var pct = Math.min(100, Math.floor(100 * p.progressDone / p.progressTotal));
        return formatCount(p.progressDone) + " / " + formatCount(p.progressTotal) + unit + " (" + pct + "%)";
    }
    if (p.progressDone != null && p.progressDone > 0) {
        return formatCount(p.progressDone) + unit;
    }
    return "";
}

/* The counts in a job's details, by kind: a distribution's images added (always), an
   import's files and monuments, an added juror's files (when there are any). These labels are
   still English (ui practices §9, U24); a newer count's label comes from the page instead
   (formatJobCounts' texts: the partial's data-count-texts). */
var JOB_COUNTS = [
    ["inserted", "new"],
    ["linked", "linked"],
    ["updated", "updated"],
    ["monumentIdsChanged", "monument ids changed"],
    ["monuments", "monuments"],
    ["missing", "not found"],
    ["notInCountries", "left out as in no country category"],
    ["coiLeftOut", "left out as conflicts of interest"],
    // a list round's checked files a fill left out (deleted, no longer eligible, in a round left out)
    ["listLeftOut", "listed files left out"],
    // a juror added to a round (round_rebalance)
    ["filesGiven", "files given to the new juror"]
];

/* `texts`: the page's labels of the counts that have message keys, by the count's key in the
   details, each with {0} for the count (views.JsTexts.jobCounts: an import's first uploads not
   checked, the first upload check's files recorded and not answered). A count without a label
   is not shown. */
function formatJobCounts(details, texts) {
    var d = details || {};
    var parts = [];
    if (d.imagesAdded != null) parts.push(formatCount(d.imagesAdded) + " added");
    JOB_COUNTS.forEach(function (c) {
        if (d[c[0]] > 0) parts.push(formatCount(d[c[0]]) + " " + c[1]);
    });
    var labels = texts || {};
    Object.keys(labels).forEach(function (key) {
        if (d[key] > 0) parts.push(String(labels[key]).replace("{0}", formatCount(d[key])));
    });
    // a page import that found no file in a country category imports all its files
    if (d.byCountry === false) parts.push("no file in a country category: none left out");
    return parts.length > 0 ? ", " + parts.join(", ") : "";
}

function formatJobStatus(p, opts) {
    var progress = formatJobProgress(p);
    var added = formatJobCounts(p.details, opts && opts.counts);
    var labelled = !!(opts && opts.labelled);
    switch (p.status) {
        case "queued":
            return "Queued" + (p.queuePosition > 0 ? " (" + p.queuePosition + " ahead)" : "");
        case "running":
            if (labelled) return (progress || "Starting") + added + "…";
            return (p.title || "Running") + ": " + (progress || "starting") + added + "…";
        case "failed":
            return "Failed" + (progress ? " at " + progress : "") + added + ": " + (p.error || "unknown error");
        case "cancelled":
            return "Cancelled" + (progress ? " at " + progress : "") + added;
        case "done":
            return "Done" + added;
        default:
            return p.status;
    }
}

// the bounds of an answer's pollMs (JobScheduler.Settings), outside which the page keeps its own
// interval: never sooner than MIN_POLL_MS, and nothing setTimeout would overflow (2^31 ms or more
// runs at once); job-wait.js and round-form-wait.js keep the same rule
var MIN_POLL_MS = 250;
var MAX_POLL_MS = 60000;

function nextPollDelay(p, fallback) {
    var ms = p && p.pollMs;
    return typeof ms === "number" && ms >= MIN_POLL_MS && ms <= MAX_POLL_MS ? ms : fallback;
}

function isActiveJob(p) {
    return p.status === "queued" || p.status === "running";
}

function pollJobStatus(el, options) {
    var opts = options || {};
    var interval = opts.interval || 3000;
    // a page a POST rendered: its GET URL, the history entry replaced (a reload would post the form again);
    // a page that names where to go when the job is done: there (doneTarget)
    function goTo(target) {
        if (target) window.location.replace(target);
        else window.location.reload();
    }
    var reload = opts.reload || function () { goTo(doneTarget(el)); };
    // a job that failed: the page itself again, not where a done job leads
    var reloadFailed = opts.reloadFailed || function () { goTo(reloadTarget(el)); };
    var wasActive = el.getAttribute("data-status") === "queued" || el.getAttribute("data-status") === "running";
    // the partial shows a label (the job's title, or the page's name for it) above the text
    var labelled = el.getAttribute("data-labelled") === "true";
    // the labels of the counts that have message keys (views.JsTexts.jobCounts)
    var counts = {};
    try { counts = JSON.parse(el.getAttribute("data-count-texts") || "{}"); } catch (e) { counts = {}; }

    // the hidden attribute, as the partial renders it (no style attribute: the CSP's style-src)
    function show(selector, visible) {
        var node = el.querySelector(selector);
        if (node) node.hidden = !visible;
    }

    function update() {
        // X-Requested-With: a poll, which must not switch the session's contest
        return fetch(el.getAttribute("data-src"),
                { credentials: "same-origin", headers: { "X-Requested-With": "XMLHttpRequest" } })
            .then(function (r) {
                if (r.status === 401 || r.status === 403) return { denied: true };
                return r.json();
            })
            .then(function (p) {
                if (p.denied) {
                    var deniedText = el.querySelector(".job-status-text");
                    if (deniedText) deniedText.textContent = el.getAttribute("data-denied-text") || "";
                    show(".job-retry", false);
                    show(".job-cancel", false);
                    return p;
                }
                var text = el.querySelector(".job-status-text");
                if (text) text.textContent = formatJobStatus(p, { labelled: labelled, counts: counts });
                el.setAttribute("data-status", p.status);
                show(".job-retry", p.status === "failed");
                // a job past the point of no return says so (an account join after its first round)
                var cancellable = !(p.details && p.details.cancellable === false);
                show(".job-cancel", (isActiveJob(p) || p.status === "failed") && cancellable);
                if (isActiveJob(p)) {
                    wasActive = true;
                    setTimeout(update, nextPollDelay(p, interval));
                } else if (wasActive && p.status === "done" && el.getAttribute("data-reload-on-done") === "true") {
                    reload();
                } else if (wasActive && p.status === "failed" && el.getAttribute("data-reload-on-failed") === "true") {
                    // once: the page then renders the job failed, which this script does not see as active
                    reloadFailed();
                }
                return p;
            })
            .catch(function () { setTimeout(update, interval * 2); });
    }
    return update();
}

function initJobStatuses() {
    var els = document.querySelectorAll(".job-status[data-src]");
    for (var i = 0; i < els.length; i++) {
        // a page may include this script more than once: poll each element once
        if (els[i].getAttribute("data-polling") === "true") continue;
        els[i].setAttribute("data-polling", "true");
        pollJobStatus(els[i]);
    }
}

if (typeof document !== "undefined" && typeof module === "undefined") {
    if (document.readyState === "loading") document.addEventListener("DOMContentLoaded", initJobStatuses);
    else initJobStatuses();
}

/* CommonJS export for Jest; ignored in the browser (no module object). */
if (typeof module !== "undefined") {
    module.exports = {
        formatJobStatus: formatJobStatus,
        formatJobProgress: formatJobProgress,
        formatJobCounts: formatJobCounts,
        pollJobStatus: pollJobStatus,
        nextPollDelay: nextPollDelay,
        MIN_POLL_MS: MIN_POLL_MS,
        MAX_POLL_MS: MAX_POLL_MS,
        reloadTarget: reloadTarget,
        doneTarget: doneTarget,
        initJobStatuses: initJobStatuses
    };
}
