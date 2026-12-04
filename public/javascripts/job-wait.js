// Buttons the page disabled while a background job runs (snippets/jobWait.scala.html: the files
// page's "Import files" and "Update monuments", the reuse report's "Scan every contest"). Each
// [data-job-wait] element is one active job and the reason shown beside the buttons it holds
// (data-buttons: their ids; the buttons' aria-describedby names the element). As the round form's
// wait box does (round-form-wait.js), it polls that job's status (GET data-src,
// JobController.status: a script request, which never switches the session's contest).
//
// When the job ends in any way (done, failed, cancelled) its reason goes and its buttons are
// enabled again, the form as typed (no reload); a button two jobs hold comes back when both have
// ended. A page with data-reload (one with no form to lose, whose content the job changes) is
// loaded again instead. Unlike the round form's Save, whose refusal shows the form again as
// entered, a refused start here loses what was typed, so a button is never given back while its
// job may still run: a job that can't be read (signed out, gone) keeps it disabled, the element
// says to reload the page, and polling stops; one the server knows the user can't read (another
// contest's: no data-src, the same text shown from the start) is never asked; a failing network
// or server is tried again, slower, up to 30 s apart, for as long as the page is open.
(function () {
  'use strict';

  var INTERVAL = 3000;
  var MAX_DELAY = 30000;

  function active(status) {
    return status === 'queued' || status === 'running';
  }

  function init(options) {
    var reload = (options && options.reload) || function () { window.location.reload(); };
    var waits = Array.prototype.slice.call(document.querySelectorAll('[data-job-wait]'))
      .filter(function (el) { return el.getAttribute('data-polling') !== 'true'; })
      .map(function (el) {
        el.setAttribute('data-polling', 'true');
        var buttons = (el.getAttribute('data-buttons') || '').split(/\s+/)
          .map(function (id) { return id ? document.getElementById(id) : null; })
          .filter(Boolean);
        return { el: el, buttons: buttons, ended: false };
      });
    if (!waits.length) return;

    // a button is disabled while a job that holds it has not ended
    function apply() {
      var held = [];
      waits.forEach(function (w) {
        if (!w.ended) w.buttons.forEach(function (b) { if (held.indexOf(b) < 0) held.push(b); });
      });
      waits.forEach(function (w) {
        w.buttons.forEach(function (b) { b.disabled = held.indexOf(b) >= 0; });
      });
    }

    // the job has ended: its reason goes, for a screen reader too (a hidden element still describes)
    function release(w) {
      w.ended = true;
      w.el.hidden = true;
      w.buttons.forEach(function (b) {
        var rest = (b.getAttribute('aria-describedby') || '').split(/\s+/)
          .filter(function (id) { return id && id !== w.el.id; });
        if (rest.length) b.setAttribute('aria-describedby', rest.join(' '));
        else b.removeAttribute('aria-describedby');
      });
      apply();
    }

    function poll(w) {
      var errors = 0;

      function update() {
        fetch(w.el.getAttribute('data-src'),
          { credentials: 'same-origin', headers: { 'X-Requested-With': 'XMLHttpRequest' } })
          .then(function (r) {
            if (r.status === 401 || r.status === 403 || r.status === 404) return { unreadable: true };
            if (!r.ok) throw new Error('job status ' + r.status);
            return r.json();
          })
          .then(function (p) {
            if (p.unreadable) {
              // still held: said, with what to do, and no more polls
              var unknown = w.el.querySelector('[data-job-wait-unknown]');
              if (unknown) unknown.hidden = false;
              return;
            }
            if (typeof p.status !== 'string') throw new Error('job status missing');
            errors = 0;
            w.el.setAttribute('data-status', p.status);
            if (active(p.status)) setTimeout(update, INTERVAL);
            else if (w.el.getAttribute('data-reload') === 'true') reload();
            else release(w);
          })
          .catch(function () {
            errors += 1;
            setTimeout(update, Math.min(INTERVAL * Math.pow(2, errors), MAX_DELAY));
          });
      }

      setTimeout(update, INTERVAL);
    }

    apply();
    // without data-src: a job the server knows this user can't read; held, said, never asked
    waits.forEach(function (w) { if (w.el.getAttribute('data-src')) poll(w); });
    // a page restored by Back: submit-once.js gives its forms' buttons back (its pageshow
    // handler); after it, those a job still holds are disabled again
    window.addEventListener('pageshow', function (e) { if (e.persisted) setTimeout(apply, 0); });
  }

  if (typeof module !== 'undefined') {
    // Jest (javascript-test/job-wait.test.js): init on its own document
    module.exports = { init: init, INTERVAL: INTERVAL, MAX_DELAY: MAX_DELAY };
  } else if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', init);
  } else {
    init();
  }
})();
