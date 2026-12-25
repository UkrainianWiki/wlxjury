// A round form refused to wait for another round's job (round/edit/waitBox.scala.html, UI-path plan
// Q7): polls that job's status (GET data-src, JobController.status: a script request, which never
// switches the session's contest) and shows its progress. While it runs, the form's Save buttons
// are disabled; when it has finished, the box says so and Save is enabled again, the form as
// entered (no reload). Failed or cancelled: the box says what to do, Save enabled (the server
// decides). Signed out or no access (no longer an admin of its contest), or
// the network failing again and again (retried slower, up to 30 s apart, MAX_ERRORS times): the box
// says its progress can't be shown, Save enabled, polling stops.
(function () {
  'use strict';

  var INTERVAL = 3000;
  var MAX_DELAY = 30000;
  var MAX_ERRORS = 10;

  // the bounds of an answer's pollMs (JobScheduler.Settings), outside which the page keeps INTERVAL:
  // never sooner than MIN_POLL_MS, and nothing setTimeout would overflow (2^31 ms or more runs at once)
  var MIN_POLL_MS = 250;
  var MAX_POLL_MS = 60000;

  // the first poll, soon after the page's load: at the floor of pollMs, as no answer has given the server's
  // interval yet (the job may have ended since the page was rendered); from the first answer on, its pollMs
  var FIRST_POLL_MS = MIN_POLL_MS;

  function active(status) {
    return status === 'queued' || status === 'running';
  }

  // the next poll after an answer: the server's pollMs (jobs.statusPollInterval) if it is a number from
  // MIN_POLL_MS to MAX_POLL_MS, else INTERVAL (job-status.js's nextPollDelay; the same cases test both,
  // javascript-test/fixtures/poll-delays.js)
  function nextPoll(p) {
    var ms = p && p.pollMs;
    return typeof ms === 'number' && ms >= MIN_POLL_MS && ms <= MAX_POLL_MS ? ms : INTERVAL;
  }

  function init() {
    var box = document.getElementById('round-form-wait');
    if (!box) return;
    // the form whose Save it holds (the round form, or a section's own form of File rules: data-form)
    var form = document.getElementById(box.getAttribute('data-form') || 'round-form');
    var buttons = form ? Array.prototype.slice.call(form.querySelectorAll('button[type=submit]')) : [];
    var running = document.getElementById('round-form-wait-running');
    var done = document.getElementById('round-form-wait-done');
    var ended = document.getElementById('round-form-wait-ended');
    var progress = document.getElementById('round-form-wait-progress');
    var unknown = document.getElementById('round-form-wait-unknown');
    var errors = 0;
    var template = box.getAttribute('data-progress-text') || '{0} / {1} {2}';
    var lang = document.documentElement.lang || undefined;

    function save(enabled) {
      buttons.forEach(function (b) { b.disabled = !enabled; });
    }

    function count(n) {
      return Number(n).toLocaleString(lang);
    }

    function show(status) {
      box.setAttribute('data-status', status);
      running.hidden = !active(status);
      done.hidden = status !== 'done';
      ended.hidden = active(status) || status === 'done';
      if (status === 'done') {
        box.classList.remove('alert-warning');
        box.classList.add('alert-success');
      }
      save(!active(status));
    }

    // its progress can't be read: said, Save enabled, no more polls
    function giveUp() {
      running.hidden = true;
      done.hidden = true;
      ended.hidden = true;
      if (unknown) unknown.hidden = false;
      save(true);
    }

    function update() {
      fetch(box.getAttribute('data-src'),
        { credentials: 'same-origin', headers: { 'X-Requested-With': 'XMLHttpRequest' } })
        .then(function (r) {
          if (!r.ok) return { denied: true };
          return r.json();
        })
        .then(function (p) {
          if (p.denied) {
            giveUp();
            return;
          }
          errors = 0;
          if (progress && p.progressDone != null && p.progressTotal > 0) {
            progress.textContent = template.replace('{0}', count(p.progressDone))
              .replace('{1}', count(p.progressTotal)).replace('{2}', p.progressUnit || '');
          }
          show(p.status);
          if (active(p.status)) setTimeout(update, nextPoll(p));
        })
        .catch(function () {
          errors += 1;
          if (errors >= MAX_ERRORS) giveUp();
          else setTimeout(update, Math.min(INTERVAL * Math.pow(2, errors), MAX_DELAY));
        });
    }

    show(box.getAttribute('data-status'));
    if (active(box.getAttribute('data-status'))) setTimeout(update, FIRST_POLL_MS);
  }

  if (typeof module !== 'undefined') {
    // Jest (javascript-test/round-form-wait.test.js): init on its own document
    module.exports = { init: init, INTERVAL: INTERVAL, MAX_DELAY: MAX_DELAY, MAX_ERRORS: MAX_ERRORS, MIN_POLL_MS: MIN_POLL_MS, MAX_POLL_MS: MAX_POLL_MS, FIRST_POLL_MS: FIRST_POLL_MS, nextPoll: nextPoll };
  } else if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', init);
  } else {
    init();
  }
})();
