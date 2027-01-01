// A list's page opened at a file, by Back or Esc from the file's large view (RoundList.atUrl; the contest's files and
// Matching files: ContestFilesView.backUrl): its URL ends in #file-<pageId> (RoundList.fileFragment), which matches no
// element id, so the browser does not jump the file to the top edge and take the navbar out of view. Here, once the
// page is parsed, the file's element (data-file-anchor="<pageId>": a gallery's tile, snippets/galleryTile, in every
// gallery; the comments report's row) is scrolled to the middle of the window only if it is not wholly in view
// already; one in view (the first files) leaves the page at its top, the navbar shown.
// The last-viewed mark (the own-gallery plan §3.7, Q26 and Q19): the same element gets the class wlx-last-viewed (an
// outline, main.css) and a "Last viewed" label in its top-left corner, the text the server put on its list
// (data-last-viewed-text, translated). The label is hidden from screen readers, which hear it as the description of
// the element's link, where the focus is put (without a scroll of its own), so that the keyboard goes on from the file
// just seen; not once the user has pressed a key or the pointer on the page (a file shown late, below). The mark stays
// until another file of the list is opened: a click or a middle-click on a link to another file's large view moves it
// there, which matters mostly for a file opened in a new tab, this page staying open beside it (a right-click, to copy
// the link, opens nothing and moves nothing).
// Only when the page was opened at the fragment: by a link, Back or Esc ('navigate'), or by Back/Forward to a page that
// set history.scrollRestoration = 'manual', where the browser puts nothing back: every tile gallery (tile-loader.js,
// the own-gallery plan's G-5), which keeps the file in the URL itself, on a tile's click. On Back/Forward only to the
// file opened: where the page put back its scroll position (Pages, wlxScrollY) only the one this script recorded in
// the history entry's state (wlxOpened: a click on the file's link, or the page opened at it by a link), marked where
// it is, not scrolled to, its link taking the focus only if it is in view; any other fragment there (an old tile
// click's) marks, focuses and scrolls nothing. Continuous writes #top-<pageId> for the file at the top it follows,
// which matches nothing here (tile-loader.js puts it back at the top). Never on a reload,
// nor on Back/Forward to any other page, where the browser puts back where the user was and the fragment may name a file
// opened before others.
// Without script the page opens at its top, unmarked.
// A file not yet on the page (a continuous gallery's later files, tile-loader.js): waited for until a script that adds files
// dispatches `wlx-files-added` on the document, then scrolled to and marked once; given up once the user scrolls.
// A rating view opened from the round form's cut control (`?cut=N#cut`) scrolls the same way to the
// cut's divider (data-file-anchor="cut", snippets/galleryTiles.scala.html), unmarked.
// The element's scroll-margin-top (main.css --wlx-file-anchor-offset) and the root's
// scroll-padding-top are the room kept above it: on a page with the sticky top bar (topbar.js,
// from 576 px wide) the bar's height and a little more, so that the file lands below the bar.
// The scroll is at once, never animated, so it needs no reduced-motion variant.
(function () {
  'use strict';

  /** `#file-<pageId>` (digits only) or `#cut`; any other fragment names nothing. */
  var FRAGMENT = /^#(?:file-(\d{1,18})|(cut))$/;
  var MARK = 'wlx-last-viewed';
  var LABEL = 'wlx-last-viewed-label';
  /** The event a script that adds files to a list dispatches on the document. */
  var ADDED = 'wlx-files-added';

  /** The fragment's file's page id, or 'cut', or null. */
  function anchorOf(hash) {
    var m = FRAGMENT.exec(hash || '');
    return m ? (m[1] || m[2]) : null;
  }

  /** The element of the file (or the cut) the URL's fragment names, or null. The name is digits or "cut" (FRAGMENT),
    * so it is safe in the selector. */
  function target(doc, hash) {
    var name = anchorOf(hash);
    return name ? doc.querySelector('[data-file-anchor="' + name + '"]') : null;
  }

  /** The room kept above the element (its scroll-margin-top and the root's scroll-padding-top,
    * the sticky top bar's height) and the window's size. */
  function frame(win, el) {
    return {
      top: (parseFloat(win.getComputedStyle(el).scrollMarginTop) || 0) +
        (parseFloat(win.getComputedStyle(win.document.documentElement).scrollPaddingTop) || 0),
      height: win.innerHeight || win.document.documentElement.clientHeight,
      width: win.innerWidth || win.document.documentElement.clientWidth
    };
  }

  /** Whether the element is taller than the window below the room kept above it. */
  function tall(win, el) {
    var f = frame(win, el);
    return el.getBoundingClientRect().height > f.height - f.top;
  }

  /** Whether the element is wholly in the window, below the room kept above it; a tall one
    * whether its top is in the window's upper half. */
  function inView(win, el) {
    var r = el.getBoundingClientRect();
    var f = frame(win, el);
    if (r.left < 0 || r.right > f.width) return false;
    if (tall(win, el)) return r.top >= f.top && r.top <= f.height / 2;
    return r.top >= f.top && r.bottom <= f.height;
  }

  /** How the page was opened: 'navigate', 'reload', 'back_forward' (Navigation Timing). */
  function navigationType(win) {
    try {
      var entries = win.performance.getEntriesByType('navigation');
      return entries && entries[0] ? entries[0].type : 'navigate';
    } catch (e) {
      return 'navigate';
    }
  }

  /** Whether the page puts back its own scroll position (history.scrollRestoration = 'manual'). */
  function manualRestoration(win) {
    try {
      return !!win.history && win.history.scrollRestoration === 'manual';
    } catch (e) {
      return false;
    }
  }

  /** Whether the page was opened at its fragment: by a link, Back or Esc; by Back/Forward only where the page puts
    * back its own position; never by a reload. */
  function openedAtFragment(win) {
    var type = navigationType(win);
    return type === 'navigate' || (type === 'back_forward' && manualRestoration(win));
  }

  /** The history entry's state, an object (none: empty). */
  function stateOf(win) {
    var state = win.history ? win.history.state : null;
    return state && typeof state === 'object' ? state : {};
  }

  /** The file `name` recorded in the history entry's state as the one opened from this page (wlxOpened), beside the
    * state's other keys (tile-loader.js's scroll position): Back to this entry marks it, and no other. */
  function record(win, name) {
    if (!win || !win.history || typeof win.history.replaceState !== 'function') return;
    var state = stateOf(win);
    var next = {};
    Object.keys(state).forEach(function (k) { next[k] = state[k]; });
    next.wlxOpened = name;
    try {
      win.history.replaceState(next, '');
    } catch (e) {
      // a browser that refuses (too many calls): the mark only, not kept for Back
    }
  }

  /** The element's link that takes the focus: its first in the tab order (the tile's; the comments report row's
    * title, its thumbnail's being out of the tab order). */
  function focusLink(el) {
    return el.querySelector('a[href]:not([tabindex="-1"])');
  }

  /** The address of the file the element shows (its first link's, without a fragment), or null. */
  function fileUrl(el) {
    var a = el.querySelector('a[href]');
    return a ? a.href.split('#')[0] : null;
  }

  /** The element marked last, also once it is off the page (the windowing trial, tile-window.js, takes far rows out
    * and puts them back): its mark is taken away with the page's. */
  var marked = null;

  /** Takes the mark away within `root` (the document, or an element): the class, the label and the link's description. */
  function clear(root) {
    if (root.classList) root.classList.remove(MARK);
    Array.prototype.forEach.call(root.querySelectorAll('.' + MARK), function (el) { el.classList.remove(MARK); });
    Array.prototype.forEach.call(root.querySelectorAll('[aria-describedby~="' + LABEL + '"]'), function (a) {
      var rest = a.getAttribute('aria-describedby').split(/\s+/).filter(function (id) { return id && id !== LABEL; });
      if (rest.length) a.setAttribute('aria-describedby', rest.join(' '));
      else a.removeAttribute('aria-describedby');
    });
    Array.prototype.forEach.call(root.querySelectorAll('.' + LABEL), function (label) { label.remove(); });
  }

  /** Takes the page's mark away: the class, the label and the link's description; also on the element marked last
    * where it is off the page. */
  function unmark(doc) {
    clear(doc);
    if (marked && marked.ownerDocument === doc) clear(marked);
    marked = null;
  }

  /** Marks the file's element as the last viewed, the page's only one; returns its link (described by the label), or
    * null. The label's text is the list's (data-last-viewed-text), set as text, never as markup; without it, the
    * outline alone. */
  function mark(doc, el) {
    unmark(doc);
    marked = el;
    el.classList.add(MARK);
    var list = el.closest('[data-last-viewed-text]');
    var text = list ? list.getAttribute('data-last-viewed-text') : '';
    var link = focusLink(el);
    if (text) {
      var label = doc.createElement('span');
      label.id = LABEL;
      label.className = LABEL;
      label.setAttribute('aria-hidden', 'true');
      label.textContent = text;
      el.insertBefore(label, el.firstChild);
      if (link) {
        var ids = (link.getAttribute('aria-describedby') || '').split(/\s+/).filter(Boolean);
        ids.push(LABEL);
        link.setAttribute('aria-describedby', ids.join(' '));
      }
    }
    return link;
  }

  /** Scrolls to the fragment's file if it is out of view, and marks it (not the cut) the first time; returns whether it
    * scrolled. At once (behavior 'instant', as a fragment's jump), not with the root's smooth scroll-behavior
    * (Bootstrap's reboot): the page opens at the file, and [[start]]'s check at load reads where this scroll left the
    * page, not a point of its animation, which it took for the user's scroll and so never corrected a file the page's
    * layout had moved since (WebKit, CI, 2026-12-19). The focus moves to the newly marked file's link while nothing
    * else has it, without a scroll of its own (preventScroll), unless `keepFocus` (the user has pressed a key or the
    * pointer on the page since it opened: a focus moved then would take them from where they are). */
  function reveal(win, keepFocus) {
    if (!openedAtFragment(win)) return false;
    var doc = win.document;
    var el = target(doc, win.location.hash);
    if (!el) return false;
    var name = anchorOf(win.location.hash);
    var back = navigationType(win) === 'back_forward';
    var state = stateOf(win);
    // where the page put back its own scroll position (tile-loader.js with Pages, wlxScrollY), it stays there
    var placed = back && typeof state.wlxScrollY === 'number';
    // Back/Forward: there, only to the file opened from this entry (wlxOpened, [[record]]): the fragment a tile's
    // click wrote may be an old one; nor to the cut, whose place the page puts back: nothing marked, focused or
    // scrolled here. (Continuous keeps no state across its /pageid/ redirect and writes #top-, not #file-, for the
    // file it follows: a #file- there is the file opened.)
    if (back && (name === 'cut' || (placed && String(state.wlxOpened) !== name))) return false;
    var link = name !== 'cut' && !el.classList.contains(MARK) ? mark(doc, el) : null;
    // opened at the file by a link (Back or Esc from its large view): kept as the file opened, for Back to this entry
    if (!back && name !== 'cut') record(win, name);
    var scrolled = false;
    if (!placed && !inView(win, el)) {
      el.scrollIntoView({ block: tall(win, el) ? 'start' : 'center', behavior: 'instant' });
      scrolled = true;
    }
    if (link && !keepFocus && (!doc.activeElement || doc.activeElement === doc.body) && (!placed || inView(win, el))) {
      link.focus({ preventScroll: true });
    }
    return scrolled;
  }

  /** A click on a file's link to its large view (the tile's, the row's title, a chip to its comments; also one that
    * opens it in a new tab, a middle-click among them) moves the mark to that file. Not the element's other links
    * (Commons, a chip's filter). */
  function opened(doc, event) {
    var a = event.target && event.target.closest ? event.target.closest('a[href]') : null;
    var el = a ? a.closest('[data-file-anchor]') : null;
    if (!el || el.getAttribute('data-file-anchor') === 'cut' || a.href.split('#')[0] !== fileUrl(el)) return;
    record(doc.defaultView, el.getAttribute('data-file-anchor'));
    if (!el.classList.contains(MARK)) mark(doc, el);
  }

  /** [[reveal]] once the page is parsed, and again when it has loaded if the page is still where
    * the first one left it (the user hasn't scrolled); a file not yet on the page, once a script has added it
    * (`wlx-files-added`) while the user hasn't scrolled, the focus kept where it is once the user has pressed a key or
    * the pointer. A file's link clicked: [[opened]]. */
  function start(win) {
    var doc = win.document;
    var at = null;
    var waiting = false;
    var interacted = false;
    function touched() { interacted = true; }
    doc.addEventListener('pointerdown', touched, true);
    doc.addEventListener('keydown', touched, true);
    function first() {
      reveal(win, interacted);
      at = win.scrollY;
      waiting = anchorOf(win.location.hash) !== null && openedAtFragment(win) && !target(doc, win.location.hash);
    }
    if (doc.readyState === 'loading') doc.addEventListener('DOMContentLoaded', first);
    else first();
    win.addEventListener('load', function () {
      if (at !== null && win.scrollY === at) reveal(win, interacted);
    });
    doc.addEventListener(ADDED, function () {
      if (!waiting) return;
      if (win.scrollY !== at) {
        waiting = false;
      } else if (target(doc, win.location.hash)) {
        waiting = false;
        reveal(win, interacted);
        at = win.scrollY;
      }
    });
    doc.addEventListener('click', function (event) { opened(doc, event); });
    // auxclick: the middle button only, never the right one (Chromium and Firefox fire it for both)
    doc.addEventListener('auxclick', function (event) { if (event.button === 1) opened(doc, event); });
  }

  window.wlxFileAnchor = {
    target: target, inView: inView, tall: tall, reveal: reveal, start: start, mark: mark, unmark: unmark,
    opened: opened, record: record, ADDED: ADDED
  };

  if (typeof module !== 'undefined') {
    module.exports = window.wlxFileAnchor;
  } else {
    start(window);
  }
})();
