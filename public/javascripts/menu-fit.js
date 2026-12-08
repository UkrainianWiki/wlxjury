// Keeps an open top-bar menu inside a narrow window (below 576 px: phones; the maintainer's
// decision of 2026-11-20). Bootstrap shows a navbar's menus under their toggle without Popper,
// from the toggle's left edge (or its right edge, dropdown-menu-end), so a menu opened near the
// bar's right edge (the Comments and Region menus) ran past the window's and the page scrolled
// sideways. An open menu that would end past the right edge is moved left by as much, never past
// the left edge (main.css caps its width at the window's less 1 rem there, wrapping long items),
// and fitted again while it is open as its size changes (the region menu fills itself after
// opening) or the window's does; closing it clears that. In a wider window nothing changes.
// It also keeps the window's layout width (the root's box: without the scrollbar, and without the scrollbar's kept
// room on a round's tabs) in --wlx-window-width on the root, which main.css caps the bars' menus by: 100vw counts the
// scrollbar's room in some engines (a menu so capped was wider than a round's tab's layout and clipped by its bar).
// A round's tab's tools row (round/tools) sticks under the top bar from 576 px, where main.css caps its menus' height by
// the window less both bars; not stuck (at the page's top, under the round's header, or on a phone), an open menu of it
// is capped by the room under its own top instead, and scrolls inside itself, where that room is useful (at least
// MIN_ROOM_REM, about six items) and never taller than the stylesheet's own cap; with less room, or its top above the
// window, it opens at the stylesheet's size and the page scrolls to it. While
// it is open the cap follows the page's scroll (a passive listener, once a frame), growing with the room, and goes once
// the row is stuck; closed, nothing is left.
(function () {
  'use strict';

  /** main.css's narrow-window query (Bootstrap's sm breakpoint). */
  var NARROW = '(max-width: 575.98px)';
  /** The room kept between a moved menu and the window's edges, in px (main.css's 1 rem / 2). */
  var GUTTER = 8;
  /** The least room under a tools row's menu worth a cap of its own, in rem: about six items of 2rem (a dropdown item's
    * line and padding), enough to see the list and scroll it; less, and the menu keeps the stylesheet's size. */
  var MIN_ROOM_REM = 12;

  /** The horizontal move (px; negative: to the left) that brings a box spanning left..right inside
    * from..to (window coordinates; from 0 if not given) with GUTTER at each side; the left edge
    * wins for a box too wide. */
  function shift(left, right, to, from) {
    var start = (from || 0) + GUTTER;
    var end = to - GUTTER;
    var dx = 0;
    if (right > end) dx = end - right;
    if (left + dx < start) dx = Math.max(dx, start - left);
    return Math.round(dx);
  }

  /** The toggle's menu: the dropdown-menu next to it in its item. */
  function menuOf(toggle) {
    var item = toggle && toggle.parentElement;
    if (!item) return null;
    for (var el = item.firstElementChild; el; el = el.nextElementSibling) {
      if (el.classList.contains('dropdown-menu')) return el;
    }
    return null;
  }

  function create(win) {
    var doc = win.document;
    var observers = typeof win.ResizeObserver === 'function' ? new Map() : null;
    // the open tools row menus' scroll listeners, removed when they close
    var followers = new Map();

    function narrow() {
      return typeof win.matchMedia === 'function' && win.matchMedia(NARROW).matches;
    }

    /** Whether a tools row is stuck under the top bar (main.css: from 576 px, on a page whose bar sticks). */
    function stuck(row) {
      if (narrow() || !doc.body || !doc.body.classList.contains('wlx-topbar-sticky')) return false;
      var bar = parseFloat(doc.documentElement.style.getPropertyValue('--wlx-topbar-height')) || 0;
      return row.getBoundingClientRect().top <= bar + 1;
    }

    /** Caps an open menu of a tools row that is not stuck by the room under its own top; else leaves main.css's cap. */
    function capHeight(menu) {
      menu.style.maxHeight = '';
      menu.style.overflowY = '';
      var row = menu.closest && menu.closest('.wlx-round-tools');
      if (!row || !menu.classList.contains('show') || stuck(row)) return;
      var height = win.innerHeight || doc.documentElement.clientHeight;
      var top = menu.getBoundingClientRect().top;
      var room = Math.floor(height - top - GUTTER);
      // its top above the window (scrolled past on a phone), or too little room: the stylesheet's size
      if (top < 0 || room < minRoom()) return;
      // never taller than the stylesheet's own cap (.region-menu-list's 70vh), read with no cap of ours set
      var own = typeof win.getComputedStyle === 'function' ? parseFloat(win.getComputedStyle(menu).maxHeight) : NaN;
      menu.style.maxHeight = (own > 0 ? Math.min(room, Math.floor(own)) : room) + 'px';
      menu.style.overflowY = 'auto';
    }

    /** MIN_ROOM_REM in px, by the root's font size. */
    function minRoom() {
      var size = typeof win.getComputedStyle === 'function' ? parseFloat(win.getComputedStyle(doc.documentElement).fontSize) : NaN;
      return MIN_ROOM_REM * (size > 0 ? size : 16);
    }

    /** While a tools row's menu is open, its cap follows the page's scroll, once a frame. */
    function follow(menu) {
      if (followers.has(menu) || !(menu.closest && menu.closest('.wlx-round-tools'))) return;
      var queued = false;
      var frame = typeof win.requestAnimationFrame === 'function' ? function (f) { win.requestAnimationFrame(f); } : function (f) { f(); };
      var listener = function () {
        if (queued) return;
        queued = true;
        frame(function () { queued = false; capHeight(menu); });
      };
      win.addEventListener('scroll', listener, { passive: true });
      followers.set(menu, listener);
    }

    function unfollow(menu) {
      if (!followers.has(menu)) return;
      if (typeof win.removeEventListener === 'function') win.removeEventListener('scroll', followers.get(menu), { passive: true });
      followers.delete(menu);
    }

    /** Moves an open menu inside the window, or back where Bootstrap put it; a tools row's capped in height. */
    function fit(menu) {
      menu.style.transform = '';
      capHeight(menu);
      if (!narrow() || !menu.classList.contains('show')) return;
      var box = menu.getBoundingClientRect();
      // inside the window and the bar both: main.css clips the bar sideways, and on a page
      // scrolled sideways (wider than the window) the bar's edge may be inside the window
      var bar = menu.closest('.navbar');
      var barBox = bar ? bar.getBoundingClientRect() : { left: 0, right: Infinity };
      var dx = shift(box.left, box.right, Math.min(layoutWidth(), barBox.right), Math.max(0, barBox.left));
      if (dx !== 0) menu.style.transform = 'translateX(' + dx + 'px)';
    }

    function inBar(toggle) {
      return !!(toggle && toggle.closest && toggle.closest('.navbar'));
    }

    /** The window's layout width: the root's own box, which leaves out the scrollbar and its kept room (Chromium's
      * clientWidth counts the room scrollbar-gutter keeps where no scrollbar shows: 320 for a 305 px layout), else
      * clientWidth (a document not laid out). */
    function layoutWidth() {
      var root = doc.documentElement;
      var box = root.getBoundingClientRect().width;
      return box > 0 ? Math.floor(Math.min(box, root.clientWidth || box)) : root.clientWidth;
    }

    /** Sets --wlx-window-width to the window's layout width. */
    function measure() {
      doc.documentElement.style.setProperty('--wlx-window-width', layoutWidth() + 'px');
    }

    function onShown(event) {
      if (!inBar(event.target)) return;
      measure();
      var menu = menuOf(event.target);
      if (!menu) return;
      fit(menu);
      follow(menu);
      if (observers && !observers.has(menu)) {
        var observer = new win.ResizeObserver(function () { fit(menu); });
        observer.observe(menu);
        observers.set(menu, observer);
      }
    }

    function onHidden(event) {
      if (!inBar(event.target)) return;
      var menu = menuOf(event.target);
      if (!menu) return;
      menu.style.transform = '';
      menu.style.maxHeight = '';
      menu.style.overflowY = '';
      unfollow(menu);
      if (observers && observers.has(menu)) {
        observers.get(menu).disconnect();
        observers.delete(menu);
      }
    }

    function onResize() {
      measure();
      Array.prototype.forEach.call(doc.querySelectorAll('.navbar .dropdown-menu.show'), fit);
    }

    return { fit: fit, onShown: onShown, onHidden: onHidden, onResize: onResize, measure: measure };
  }

  /** Listens on the page: Bootstrap 5 dispatches shown/hidden.bs.dropdown on the toggle; they bubble. */
  function start(win) {
    var state = create(win);
    state.measure();
    win.document.addEventListener('shown.bs.dropdown', state.onShown);
    win.document.addEventListener('hidden.bs.dropdown', state.onHidden);
    win.addEventListener('resize', state.onResize);
    return state;
  }

  window.wlxMenuFit = { shift: shift, menuOf: menuOf, create: create, start: start, NARROW: NARROW, GUTTER: GUTTER,
    MIN_ROOM_REM: MIN_ROOM_REM };

  if (typeof module !== 'undefined') {
    module.exports = window.wlxMenuFit;
  } else {
    start(window);
  }
})();
