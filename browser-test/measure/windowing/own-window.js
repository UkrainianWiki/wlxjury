// The own-gallery plan's G-5b spike (docs/plans/2026-11-19-own-gallery-tiles.md): our own windowing of a tile list
// in Continuous, a prototype the measuring script (measure/gallery.mjs windowing) injects into the fixture's page.
// Never served by the app. The tiles stay in the one flex container of justified rows (main.css .wlx-tiles); whole
// rows far above or below the window (`margin` windows away) are taken out and kept, detached, and a spacer as wide as
// the list (a flex line of its own) and as high as the rows taken out stands in for them, so that the rows left lay out
// as before (a flex line starts where a row started) and nothing moves. A row comes back as the window nears the
// spacer (half the margin: no back and forth). A row with the focus stays; Tab from the last row shown (Shift+Tab
// from the first) brings the next row back before the focus moves. On a change of the list's width (a resize, a
// zoom) every row comes back and the window is taken again, as the rows break anew. Each tile is a list item with its
// place in the list (aria-posinset) and the list's size (aria-setsize: the files loaded).
(function () {
  'use strict';

  function OwnWindow(win, list, options) {
    var doc = win.document;
    var margin = (options && options.margin) || 2;
    var gap = parseFloat(win.getComputedStyle(list).rowGap) || 0;
    var above = []; // groups of rows taken out above, the nearest last: { nodes, h }
    var below = []; // the same below, the nearest last
    var aboveH = 0;
    var belowH = 0;
    var top = spacer();
    var bottom = spacer();
    var count = 0;
    var width = list.clientWidth;
    var pending = false;
    list.insertBefore(top, list.firstChild);
    list.appendChild(bottom);
    list.setAttribute('role', 'list');

    function spacer() {
      var s = doc.createElement('div');
      s.className = 'wlx-spike-spacer';
      s.setAttribute('aria-hidden', 'true');
      s.style.cssText = 'flex: 0 0 100%; display: none;';
      return s;
    }

    // a spacer's line and the gap before it make up the rows' height; the bottom one less another gap, for the line the
    // list's ::after (main.css: the last row kept short) then takes after it, where it was on the last row's
    function setSpacer(s, h) {
      s.style.display = h > 0 ? 'block' : 'none';
      s.style.height = Math.max(0, h - (s === bottom ? 2 : 1) * gap) + 'px';
    }

    /** The list's items shown (tiles, the cut's line), between the spacers. */
    function shown() {
      var out = [];
      for (var el = top.nextElementSibling; el && el !== bottom; el = el.nextElementSibling) out.push(el);
      return out;
    }

    /** The rows of `nodes`, in order: { nodes, top (in the window), bottom }. */
    function rowsOf(nodes) {
      var rows = [];
      nodes.forEach(function (el) {
        var r = el.getBoundingClientRect();
        var last = rows[rows.length - 1];
        if (last && Math.abs(r.top - last.top) < 1) {
          last.nodes.push(el);
          last.bottom = Math.max(last.bottom, r.bottom);
        } else {
          rows.push({ nodes: [el], top: r.top, bottom: r.bottom });
        }
      });
      return rows;
    }

    function hasFocus(nodes) {
      var a = doc.activeElement;
      return !!a && nodes.some(function (n) { return n.contains(a); });
    }

    function number() {
      var all = items();
      count = all.length;
      all.forEach(function (el, i) {
        el.setAttribute('role', 'listitem');
        el.setAttribute('aria-posinset', String(i + 1));
        el.setAttribute('aria-setsize', String(count));
      });
    }

    /** Every item in the list's order, shown or not. */
    function items() {
      var out = [];
      above.forEach(function (g) { out.push.apply(out, g.nodes); });
      out.push.apply(out, shown());
      for (var i = below.length - 1; i >= 0; i--) out.push.apply(out, below[i].nodes);
      return out;
    }

    /** Every row back, the spacers gone (the rows break anew on another width). */
    function restoreAll() {
      var frag = doc.createDocumentFragment();
      above.forEach(function (g) { g.nodes.forEach(function (n) { frag.appendChild(n); }); });
      list.insertBefore(frag, top.nextSibling);
      for (var i = below.length - 1; i >= 0; i--) below[i].nodes.forEach(function (n) { list.insertBefore(n, bottom); });
      above = [];
      below = [];
      aboveH = belowH = 0;
      setSpacer(top, 0);
      setSpacer(bottom, 0);
    }

    function update() {
      pending = false;
      if (list.clientWidth !== width) {
        width = list.clientWidth;
        restoreAll();
      }
      var vh = win.innerHeight;
      var m = margin * vh;
      var rows = rowsOf(shown());
      // the top of the row after the last one shown: the bottom spacer's, or the last row's end (before any change)
      var nextTop = rows.length ? (belowH > 0 ? bottom.getBoundingClientRect().top : rows[rows.length - 1].bottom + gap) : 0;
      var firstTop = rows.length ? rows[0].top : 0;
      // above: whole rows taken out while the next one is still beyond the margin
      while (rows.length > 1 && rows[1].top < -m && !hasFocus(rows[0].nodes)) {
        var h = rows[1].top - rows[0].top;
        rows[0].nodes.forEach(function (n) { n.remove(); });
        above.push({ nodes: rows[0].nodes, h: h });
        aboveH += h;
        rows.shift();
      }
      // below
      while (rows.length > 1 && rows[rows.length - 1].top > vh + m && !hasFocus(rows[rows.length - 1].nodes)) {
        var last = rows.pop();
        var hb = nextTop - last.top;
        nextTop = last.top;
        last.nodes.forEach(function (n) { n.remove(); });
        below.push({ nodes: last.nodes, h: hb });
        belowH += hb;
      }
      setSpacer(top, aboveH);
      setSpacer(bottom, belowH);
      // back as the window nears a spacer: its edges known from the sizes taken out, no layout between inserts
      var restored = false;
      var topEdge = rows.length ? rows[0].top : firstTop;
      while (above.length && topEdge > -m / 2) {
        var g = above.pop();
        var frag = doc.createDocumentFragment();
        g.nodes.forEach(function (n) { frag.appendChild(n); });
        list.insertBefore(frag, top.nextSibling);
        aboveH -= g.h;
        topEdge -= g.h;
        restored = true;
      }
      var bottomEdge = belowH > 0 ? bottom.getBoundingClientRect().top : Infinity;
      while (below.length && bottomEdge < vh + m / 2) {
        var gb = below.pop();
        gb.nodes.forEach(function (n) { list.insertBefore(n, bottom); });
        belowH -= gb.h;
        bottomEdge += gb.h;
        restored = true;
      }
      setSpacer(top, aboveH);
      setSpacer(bottom, belowH);
      // rows brought back (a jump: Home, End, a fragment) may leave others beyond the margin: once more next frame
      if (restored) schedule();
    }

    function schedule() {
      if (pending) return;
      pending = true;
      win.requestAnimationFrame(update);
    }

    // a batch added (tile-loader.js appends to the list): after the bottom spacer, put before it, or, where rows
    // below are out, kept with them
    new win.MutationObserver(function () {
      var added = [];
      for (var el = bottom.nextElementSibling; el; el = el.nextElementSibling) added.push(el);
      if (!added.length) return;
      if (below.length) {
        below[0].nodes.push.apply(below[0].nodes, added);
        added.forEach(function (n) { n.remove(); });
      } else {
        list.appendChild(bottom);
      }
      number();
      schedule();
    }).observe(list, { childList: true });

    // Tab from the last row shown (Shift+Tab from the first): the next row back first, so the focus goes on into it
    list.addEventListener('keydown', function (e) {
      if (e.key !== 'Tab') return;
      var rows = rowsOf(shown());
      if (!rows.length) return;
      if (!e.shiftKey && below.length && hasFocus(rows[rows.length - 1].nodes)) {
        var g = below.pop();
        g.nodes.forEach(function (n) { list.insertBefore(n, bottom); });
        belowH -= g.h;
        setSpacer(bottom, belowH);
      } else if (e.shiftKey && above.length && hasFocus(rows[0].nodes)) {
        var ga = above.pop();
        var frag = doc.createDocumentFragment();
        ga.nodes.forEach(function (n) { frag.appendChild(n); });
        list.insertBefore(frag, top.nextSibling);
        aboveH -= ga.h;
        setSpacer(top, aboveH);
      }
    });

    win.addEventListener('scroll', schedule, { passive: true });
    win.addEventListener('resize', schedule);
    number();
    schedule();

    return { count: function () { return count; }, node: function (id) {
      return items().filter(function (n) { return n.getAttribute('data-page-id') === id; })[0] || null;
    }, ids: function () {
      return items().filter(function (n) { return n.hasAttribute('data-page-id'); })
        .map(function (n) { return n.getAttribute('data-page-id'); });
    } };
  }

  window.wlxSpikeOwnWindow = OwnWindow;
})();
