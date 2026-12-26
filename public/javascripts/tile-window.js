// The windowing trial (controllers.FeatureFlag.Windowing, root only; the own-gallery plan's G-5b, decided 2026-12-26:
// the spike's own windowing, #643, in the app behind a flag, to try on real rounds): a continuous list's tiles
// (snippets/tileMore's data-window) kept on the page only near the window. Loaded only for a viewer with the trial on
// (snippets/tileScripts); tile-loader.js drives it, and asks it for the tiles taken out too (the cap, the pager's range,
// the files already shown), so that it counts them as the list's.
//
// The tiles stay in the one flex container of justified rows (main.css .wlx-tiles). Whole rows far above or below the
// window (two windows away) are taken off the page and kept, and a spacer as wide as the list (a flex line of its own,
// main.css .wlx-tile-spacer) and as high as the rows taken out stands in for them, so the rows left break as before
// (a flex line starts where a row started) and nothing moves. A row comes back as the window nears the spacer (at half
// that distance: no back and forth). A row with the focus stays, and so do the rows between it and the window. Tab from
// the last row shown (Shift+Tab from the first) brings the next row back before the focus moves; Tab into the list
// from before it (Shift+Tab from after it) brings back every row on that side and goes to the list's first (last) file,
// not to the first one shown. On a change of the list's width (a resize, a zoom) every row comes back and the window
// is taken again, as the rows break anew, the file at the window's top kept where it was (measured before and put back
// after: WebKit has no CSS scroll anchoring). Before tile-loader.js changes the list (a batch added at its end, the
// earlier files above it, a drop over the cap) it brings the rows on that side back (restoreBelow, restoreAll), so
// every change is made on the list as it is without windowing.
//
// The list is a list (role=list) and each tile an item of it (role=listitem) with its number in the whole list
// (aria-posinset: the page's first file's number, data-first, plus its place among the tiles loaded) and the list's
// size (aria-setsize: its count, data-count), so that a screen reader can say where a file is although the rows taken
// out are not in the accessibility tree; the cut's line (by-rate lists) is an item without a number. What stays lost
// while a row is out: find in page does not find its files, and a screen reader's list of links or its reading of the
// page does not reach them. No style attribute is written (the CSP): the spacers' heights through the CSSOM, their
// display by the hidden attribute.
(function () {
  'use strict';

  var TILE = '.wlx-tile[data-page-id]';
  var FOCUSABLE = 'a[href], button:not([disabled]), input:not([disabled]), select:not([disabled]), ' +
    'textarea:not([disabled]), [tabindex]:not([tabindex="-1"])';

  /** The rows of `nodes`, in the list's order, as CSS broke them: { nodes, top, bottom, outerTop, outerBottom }, in
    * the window's coordinates (an element on the line of the one before it is of its row); outerTop and outerBottom
    * with the margins (the cut's line has some, main.css .wlx-cut-divider; a tile none), read through `win`'s
    * getComputedStyle when given, for what a row takes of the list's height. */
  function rowsOf(nodes, win) {
    var rows = [];
    nodes.forEach(function (el) {
      var r = el.getBoundingClientRect();
      var style = win && !el.matches(TILE) ? win.getComputedStyle(el) : null;
      var mt = style ? parseFloat(style.marginTop) || 0 : 0;
      var mb = style ? parseFloat(style.marginBottom) || 0 : 0;
      var last = rows[rows.length - 1];
      if (last && Math.abs(r.top - last.top) < 1) {
        last.nodes.push(el);
        last.bottom = Math.max(last.bottom, r.bottom);
        last.outerTop = Math.min(last.outerTop, r.top - mt);
        last.outerBottom = Math.max(last.outerBottom, r.bottom + mb);
      } else {
        rows.push({ nodes: [el], top: r.top, bottom: r.bottom, outerTop: r.top - mt, outerBottom: r.bottom + mb });
      }
    });
    return rows;
  }

  /** The windowing of `list` in window `win`. `options`: `first`, the list's number of the page's first file; `count`,
    * the list's files; `margin`, the windows kept on each side (2). */
  function TileWindow(win, list, options) {
    var doc = win.document;
    var opts = options || {};
    var margin = opts.margin || 2;
    var first = opts.first || 1;
    var count = opts.count || 0;
    var gap = parseFloat(win.getComputedStyle(list).rowGap) || 0;
    // the rows taken out above and below, each a group { nodes, h } (h: its height and the gap after it), the nearest
    // to the window last
    var above = [];
    var below = [];
    var aboveH = 0;
    var belowH = 0;
    var top = spacer();
    var bottom = spacer();
    var width = list.clientWidth;
    var pending = false;
    // the file at the window's top as the last frame found it, and where: kept there on a change of width
    var lastTop = null;
    // the direction of a Tab just pressed (until the next task): the focus coming into the list from outside it
    var tabbing = null;
    var self = this;
    list.insertBefore(top, list.firstChild);
    list.appendChild(bottom);
    list.setAttribute('role', 'list');

    function spacer() {
      var s = doc.createElement('div');
      s.className = 'wlx-tile-spacer';
      s.setAttribute('aria-hidden', 'true');
      s.hidden = true;
      return s;
    }

    // a spacer's line and the gap after the top one (before the bottom one) make up the rows' height; the bottom one
    // less another gap, for the line the list's ::after (main.css: the last row kept short) then takes after it, where
    // it was on the last row's
    function setSpacer(s, h) {
      s.hidden = !(h > 0);
      s.style.height = Math.max(0, h - (s === bottom ? 2 : 1) * gap) + 'px';
    }

    /** The list's elements shown (tiles, the cut's line), between the spacers. */
    function shown() {
      var out = [];
      for (var el = top.nextElementSibling; el && el !== bottom; el = el.nextElementSibling) out.push(el);
      return out;
    }

    /** Every element of the list in its order, shown or taken out. */
    function items() {
      var out = [];
      above.forEach(function (g) { out.push.apply(out, g.nodes); });
      out.push.apply(out, shown());
      for (var i = below.length - 1; i >= 0; i--) out.push.apply(out, below[i].nodes);
      return out;
    }

    function hasFocus(nodes) {
      var a = doc.activeElement;
      return !!a && nodes.some(function (n) { return n.contains(a); });
    }

    function set(el, name, value) {
      if (el.getAttribute(name) !== value) el.setAttribute(name, value);
    }

    /** Each element an item of the list, a tile with its number in the list and the list's size. */
    function number() {
      var n = 0;
      var size = count > 0 ? String(count) : '-1';
      items().forEach(function (el) {
        set(el, 'role', 'listitem');
        if (!el.matches(TILE)) return;
        set(el, 'aria-posinset', String(first + n));
        set(el, 'aria-setsize', size);
        n++;
      });
    }

    // a thumbnail that failed while its row was off the page fired its error there, which gallery-tiles.js's listener
    // on the document never saw: marked as it comes back
    function marked(nodes) {
      if (win.wlxGalleryTiles) nodes.forEach(function (n) { win.wlxGalleryTiles.markFailed(n); });
    }

    function insertAbove(nodes) {
      var frag = doc.createDocumentFragment();
      nodes.forEach(function (n) { frag.appendChild(n); });
      list.insertBefore(frag, top.nextSibling);
      marked(nodes);
    }

    function insertBelow(nodes) {
      var frag = doc.createDocumentFragment();
      nodes.forEach(function (n) { frag.appendChild(n); });
      list.insertBefore(frag, bottom);
      marked(nodes);
    }

    /** Every row above back on the page, its spacer gone. */
    function restoreAbove() {
      var nodes = [];
      above.forEach(function (g) { nodes.push.apply(nodes, g.nodes); });
      if (nodes.length) insertAbove(nodes);
      above = [];
      aboveH = 0;
      setSpacer(top, 0);
    }

    /** Every row below back on the page, its spacer gone. */
    function restoreBelow() {
      var nodes = [];
      for (var i = below.length - 1; i >= 0; i--) nodes.push.apply(nodes, below[i].nodes);
      if (nodes.length) insertBelow(nodes);
      below = [];
      belowH = 0;
      setSpacer(bottom, 0);
    }

    /** The room above a file put at the window's top: the sticky bar's scroll padding. */
    function room() {
      return parseFloat(win.getComputedStyle(doc.documentElement).scrollPaddingTop) || 0;
    }

    /** The file at the window's top (below the sticky bar) and where it is, from the rows shown, or null: the top row's
      * first file, or the one kept before while it is still in the top row (after a change of width the rows break anew,
      * and the file the reader had stays the one kept, not the first of its new row). */
    function topOf(rows, before) {
      var line = room();
      for (var i = 0; i < rows.length; i++) {
        if (rows[i].bottom <= line) continue;
        var files = rows[i].nodes.filter(function (el) { return el.matches(TILE); });
        if (!files.length) continue;
        var tile = before && files.indexOf(before.el) >= 0 ? before.el : files[0];
        return { el: tile, top: tile.getBoundingClientRect().top, room: line };
      }
      return null;
    }

    /** The window scrolled by what `place`'s file moved, at once, so that it is where it was below the sticky bar,
      * whose height may have changed with the width (taking rows out and putting them back moves nothing, so its place
      * stays right till the next frame). */
    function keep(place) {
      if (!place) return;
      var moved = place.el.getBoundingClientRect().top - (place.top - place.room + room());
      if (Math.abs(moved) >= 0.5) {
        win.scrollTo({ top: win.scrollY + moved, left: win.scrollX || 0, behavior: 'instant' });
      }
    }

    /** The rows far from the window taken out, those near it put back. */
    function update() {
      pending = false;
      if (!list.isConnected) return;
      if (list.clientWidth !== width) {
        // the rows broke anew: every row back, and the file that was at the window's top before put back there (the
        // browser's own scroll anchoring may have kept it, WebKit's does not exist)
        width = list.clientWidth;
        restoreAbove();
        restoreBelow();
        if (lastTop && lastTop.el.isConnected) keep(lastTop);
      }
      var vh = win.innerHeight;
      var m = margin * vh;
      var rows = rowsOf(shown(), win);
      lastTop = topOf(rows, lastTop);
      // a row's share of the list's height is from its outer top (its margin's) to the next row's: the top of the row
      // after the last one shown is the bottom spacer's, or the last row's outer end and the gap (before any change)
      var nextTop = rows.length ? (belowH > 0 ? bottom.getBoundingClientRect().top : rows[rows.length - 1].outerBottom + gap) : 0;
      var firstTop = rows.length ? rows[0].outerTop : 0;
      // above: whole rows taken out while the next one is still beyond the margin; none with the focus, nor past it
      while (rows.length > 1 && rows[1].top < -m && !hasFocus(rows[0].nodes)) {
        var h = rows[1].outerTop - rows[0].outerTop;
        rows[0].nodes.forEach(function (n) { n.remove(); });
        above.push({ nodes: rows[0].nodes, h: h });
        aboveH += h;
        rows.shift();
      }
      // below, likewise
      while (rows.length > 1 && rows[rows.length - 1].top > vh + m && !hasFocus(rows[rows.length - 1].nodes)) {
        var last = rows.pop();
        var hb = nextTop - last.outerTop;
        nextTop = last.outerTop;
        last.nodes.forEach(function (n) { n.remove(); });
        below.push({ nodes: last.nodes, h: hb });
        belowH += hb;
      }
      setSpacer(top, aboveH);
      setSpacer(bottom, belowH);
      // back as the window nears a spacer: its edges known from the heights taken out, no layout between inserts
      var restored = false;
      var topEdge = rows.length ? rows[0].outerTop : firstTop;
      while (above.length && topEdge > -m / 2) {
        var g = above.pop();
        insertAbove(g.nodes);
        aboveH -= g.h;
        topEdge -= g.h;
        restored = true;
      }
      var bottomEdge = belowH > 0 ? bottom.getBoundingClientRect().top : Infinity;
      while (below.length && bottomEdge < vh + m / 2) {
        var gb = below.pop();
        insertBelow(gb.nodes);
        belowH -= gb.h;
        bottomEdge += gb.h;
        restored = true;
      }
      setSpacer(top, aboveH);
      setSpacer(bottom, belowH);
      // rows brought back by a jump (Home, End, a fragment) may leave others beyond the margin: once more next frame
      if (restored) schedule();
    }

    function schedule() {
      if (pending) return;
      pending = true;
      win.requestAnimationFrame(update);
    }

    /** The focus to the list's first element that can take it (`last`: its last one). */
    function focusEnd(last) {
      var all = items();
      if (last) all.reverse();
      for (var i = 0; i < all.length; i++) {
        var targets = all[i].querySelectorAll(FOCUSABLE);
        if (targets.length) {
          targets[last ? targets.length - 1 : 0].focus();
          return;
        }
      }
    }

    function focusable(nodes) {
      return nodes.some(function (n) { return n.matches(FOCUSABLE) || !!n.querySelector(FOCUSABLE); });
    }

    // Tab from the last row shown (Shift+Tab from the first): the next rows back first, up to one the focus can go to
    // (the cut's line has nothing to focus), so the focus goes on into it
    list.addEventListener('keydown', function (e) {
      if (e.key !== 'Tab') return;
      var rows = rowsOf(shown());
      if (!rows.length) return;
      var g;
      if (!e.shiftKey && below.length && hasFocus(rows[rows.length - 1].nodes)) {
        do {
          g = below.pop();
          insertBelow(g.nodes);
          belowH -= g.h;
        } while (below.length && !focusable(g.nodes));
        setSpacer(bottom, belowH);
      } else if (e.shiftKey && above.length && hasFocus(rows[0].nodes)) {
        do {
          g = above.pop();
          insertAbove(g.nodes);
          aboveH -= g.h;
        } while (above.length && !focusable(g.nodes));
        setSpacer(top, aboveH);
      }
    });

    // Tab into the list from before it (Shift+Tab from after it), which the browser takes to the first (last) file
    // shown: every row on that side back, and the focus to the list's first (last) file
    doc.addEventListener('keydown', function (e) {
      if (e.key !== 'Tab') return;
      tabbing = e.shiftKey ? 'back' : 'forward';
      win.setTimeout(function () { tabbing = null; }, 0);
    }, true);
    // The browser's starting point for Tab is where the last click was, also on something in the list that takes no
    // focus (a caption, the gap between tiles; a button in Safari, which a click does not focus): Tab from there comes
    // with no relatedTarget too, and is a Tab inside the list, never corrected.
    var pointedIn = false;
    doc.addEventListener('pointerdown', function (e) {
      pointedIn = !!e.target && list.contains(e.target);
    }, true);
    /** Whether `el` is where Tab from outside the list lands: the first element shown that takes the focus (`last`:
      * the last one). */
    function atEdge(el, last) {
      var nodes = shown();
      if (last) nodes.reverse();
      for (var i = 0; i < nodes.length; i++) {
        var targets = nodes[i].matches(FOCUSABLE) ? [nodes[i]] : nodes[i].querySelectorAll(FOCUSABLE);
        if (targets.length) return targets[last ? targets.length - 1 : 0] === el;
      }
      return false;
    }
    list.addEventListener('focusin', function (e) {
      var from = e.relatedTarget;
      if (!tabbing || (from && list.contains(from))) return;
      if (!from && pointedIn) return;
      if (!atEdge(e.target, tabbing === 'back')) return;
      if (tabbing === 'forward' && above.length) {
        restoreAbove();
        focusEnd(false);
        schedule();
      } else if (tabbing === 'back' && below.length) {
        restoreBelow();
        focusEnd(true);
        schedule();
      }
    });

    win.addEventListener('scroll', schedule, { passive: true });
    win.addEventListener('resize', schedule);

    /** Every tile of the list in its order, shown or taken out. */
    this.tiles = function () {
      return items().filter(function (el) { return el.matches(TILE); });
    };
    /** Where tiles added at the list's end go (before it), once the rows below are back ([[restoreBelow]]). */
    this.end = function () { return bottom; };
    this.restoreBelow = restoreBelow;
    /** Every row back on the page, the spacers gone. */
    this.restoreAll = function () {
      restoreAbove();
      restoreBelow();
    };
    /** After a change of the list: its first file's number `firstNumber`, the items numbered again, the window taken
      * again next frame. */
    this.changed = function (firstNumber) {
      if (typeof firstNumber === 'number') first = firstNumber;
      number();
      schedule();
    };
    /** The rows taken out above and below, as counts of rows (for the tests). */
    this.out = function () { return { above: above.length, below: below.length }; };
    this.update = update;

    number();
    schedule();
    return self;
  }

  var api = {
    rowsOf: rowsOf,
    TileWindow: TileWindow,
    /** The windowing of `list`, or null where the window has no requestAnimationFrame. */
    create: function (win, list, options) {
      return typeof win.requestAnimationFrame === 'function' ? new TileWindow(win, list, options) : null;
    }
  };
  window.wlxTileWindow = api;
  if (typeof module !== 'undefined') module.exports = api;
})();
