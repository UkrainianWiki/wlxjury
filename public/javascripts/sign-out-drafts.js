// Signing out forgets the tab's round drafts (round-form-draft.js keeps what was typed in a round's forms in the
// tab's sessionStorage, under wlxjury:round-draft:<key>; the texts of "Jurors and voting" even past leaving the page):
// the submit of a form posting to a sign-out address removes every such key of the tab, so that the next account in
// the tab never gets them back. The addresses are this script's tag's data-sign-out (space-separated paths, from the
// router: layout.scala.html, which loads it on every page). On the window, after the document's handlers: a submit
// one of them cancelled removes nothing.
(function () {
  'use strict';

  var prefix = 'wlxjury:round-draft:';

  /** Removes every round draft of `storage`. */
  function forget(storage) {
    try {
      var keys = [];
      for (var i = 0; i < storage.length; i++) {
        var key = storage.key(i);
        if (key && key.indexOf(prefix) === 0) keys.push(key);
      }
      keys.forEach(function (key) { storage.removeItem(key); });
    } catch (e) {
      // a tab without storage has no draft to forget
    }
  }

  /** Forgets the drafts on the submit of a form whose action's path is one of `paths`. */
  function init(win, paths) {
    win.addEventListener('submit', function (event) {
      var form = event.target;
      if (event.defaultPrevented || !form || form.tagName !== 'FORM' || !paths.length) return;
      var to = new win.URL(form.getAttribute('action') || '', win.location.href);
      if (to.origin !== win.location.origin || paths.indexOf(to.pathname) < 0) return;
      try {
        forget(win.sessionStorage);
      } catch (e) {
        // no storage: nothing to forget
      }
    });
  }

  if (typeof module !== 'undefined') {
    module.exports = { init: init, forget: forget };
  } else {
    var tag = document.currentScript;
    init(window, ((tag && tag.getAttribute('data-sign-out')) || '').split(/\s+/).filter(Boolean));
  }
})();
