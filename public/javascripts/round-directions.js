// The round's Directions button and its dialog (snippets/roundDirections; the maintainer's decision
// of 2026-12-01): in the navbar of a juror's galleries and in the large view's row of buttons.
// - The unread mark: the button's dot (and "(new)" in its name for screen readers) shows until the
//   viewer has opened this version of the dialog in this browser. The version
//   (data-directions-version, views.RoundDirections.version) is a hash of the deadline, the
//   directions and the note the viewer sees, kept per account and round
//   (wlx.directions.<data-directions-account>.<data-directions-round>) in localStorage when the
//   dialog opens: changed directions bring the dot back, and another account signed in in the
//   same browser has its own. Without storage
//   (blocked, a private window, full) the dot shows on every page, until the dialog is opened there.
// - Opening: the button's `command="show-modal"` opens the dialog where the browser has invoker
//   commands; elsewhere (Chrome before 135, Firefox before 144) this calls showModal. The browser
//   closes it (Esc, its close button) and gives the focus back to the button.
// - Keys: Space and Enter on the focused button press it, and don't reach the large view's keys
//   (large-keys.js, where Space votes). In the large view (#large-keys), opened with the mouse,
//   the button gives up the focus the browser gives back when the dialog closes, so that Space
//   votes again, as the side sections' toggles do; elsewhere the focus stays on the button.
// Text only from the page: nothing here writes HTML.
(function () {
  'use strict';

  var PREFIX = 'wlx.directions.';

  function key(button) {
    return PREFIX + button.getAttribute('data-directions-account') + '.' + button.getAttribute('data-directions-round');
  }

  /** The version the viewer last opened for the button's round, or null for none or no storage. */
  function read(button) {
    try {
      return window.localStorage.getItem(key(button));
    } catch (e) {
      return null;
    }
  }

  /** Keeps the button's version as opened; nothing without storage. */
  function write(button) {
    try {
      window.localStorage.setItem(key(button), button.getAttribute('data-directions-version'));
    } catch (e) {
      // not kept: the next page shows the dot again
    }
  }

  /** Whether the viewer has not opened this version of the dialog in this browser. */
  function isUnread(button) {
    return read(button) !== button.getAttribute('data-directions-version');
  }

  /** Shows or hides the button's unread mark (its dot and its words for screen readers). */
  function mark(button, unread) {
    var m = button.querySelector('[data-directions-unread]');
    if (m) m.hidden = !unread;
  }

  /** Whether the browser opens the dialog from the button's `command` itself. */
  function hasCommands(win) {
    return !!win.HTMLButtonElement && 'commandForElement' in win.HTMLButtonElement.prototype;
  }

  function keepKey(e) {
    if (e.key === ' ' || e.key === 'Enter' || e.keyCode === 32 || e.keyCode === 13) e.stopPropagation();
  }

  /** Sets up each Directions button of `doc`: its mark, its opening and its keys. */
  function init(doc) {
    var win = doc.defaultView || window;
    var native = hasCommands(win);
    var buttons = doc.querySelectorAll('[data-directions-round]');
    for (var i = 0; i < buttons.length; i++) {
      setUp(doc, buttons[i], native);
    }
  }

  function setUp(doc, button, native) {
    if (button.hasAttribute('data-directions-ready')) return;
    button.setAttribute('data-directions-ready', '');
    var dialog = doc.getElementById(button.getAttribute('commandfor'));
    var byMouse = false;
    var votesBySpace = !!doc.getElementById('large-keys');
    mark(button, isUnread(button));
    button.addEventListener('keydown', keepKey);
    button.addEventListener('click', function (e) {
      byMouse = e.detail > 0;
      if (!native && dialog && !dialog.open && typeof dialog.showModal === 'function') dialog.showModal();
      write(button);
      mark(button, false);
    });
    if (dialog) {
      dialog.addEventListener('close', function () {
        if (byMouse && votesBySpace) button.blur();
        byMouse = false;
      });
    }
  }

  window.wlxRoundDirections = { init: init };

  if (typeof module !== 'undefined') {
    module.exports = { PREFIX: PREFIX, init: init, isUnread: isUnread };
  } else if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', function () { init(document); });
  } else {
    init(document);
  }
})();
