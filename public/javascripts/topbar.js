// The sticky top bar (main.css, body class wlx-topbar-sticky; the maintainer's decision of
// 2026-11-23): on the pages whose layout opts in (main/mainAdmin `stickyBar`: the galleries, the
// file list, the by-rate gallery, the comments report, the Rounds, a round's four tabs, Contests,
// Users and contest files pages; never the large views, which have no navbar) the navbar stays
// at the window's top from 576 px wide, as MediaWiki's sticky header does (CSS only).
// A round's tab with tools (its tools row under the round's tabs, round/tools: Matching files' place menu and pager)
// has that row sticky under the bar (main.css .wlx-round-tools).
// This script only keeps two custom properties on the root element up to date (CSSOM, not a style attribute: allowed
// by the content security policy): --wlx-topbar-height, the bar's height (the tools row's top, and the room for the
// bar's menus), and --wlx-sticky-height, the bar's and the tools row's together (the bar's alone on a page without the
// row), which main.css makes the root's scroll-padding-top, so that whatever the browser scrolls into view (a focused
// element, a fragment's target, a found text, a file of file-anchor.js) lands below both (WCAG 2.4.11).
(function () {
  'use strict';

  var OPT_IN = 'wlx-topbar-sticky';

  /** The page's sticky bar: the navbar of a page that opts in, or null. */
  function find(doc) {
    return doc.body && doc.body.classList.contains(OPT_IN) ? doc.querySelector('body > nav.navbar') : null;
  }

  /** The page's tools row, sticky under the bar: a round's tab's (round/tools) on a page that opts in, or null. */
  function tools(doc) {
    return doc.body && doc.body.classList.contains(OPT_IN) ? doc.querySelector('.wlx-round-tools') : null;
  }

  /** Sets --wlx-topbar-height to the bar's height and --wlx-sticky-height to it and the tools row's, if the page has
    * one; returns the bar's. */
  function measure(doc, bar) {
    var height = bar.offsetHeight;
    var row = tools(doc);
    var root = doc.documentElement.style;
    root.setProperty('--wlx-topbar-height', height + 'px');
    root.setProperty('--wlx-sticky-height', (height + (row ? row.offsetHeight : 0)) + 'px');
    return height;
  }

  /** Starts it on the page, if it opts in: now, and whenever the bar's or the tools row's size changes. */
  function start(win) {
    var doc = win.document;
    var bar = find(doc);
    if (!bar) return null;
    var row = tools(doc);
    function update() { measure(doc, bar); }
    update();
    win.addEventListener('resize', update);
    if (typeof win.ResizeObserver === 'function') {
      var observer = new win.ResizeObserver(update);
      observer.observe(bar);
      if (row) observer.observe(row);
    }
    return bar;
  }

  window.wlxTopbar = { find: find, tools: tools, measure: measure, start: start };

  if (typeof module !== 'undefined') {
    module.exports = window.wlxTopbar;
  } else if (document.readyState === 'loading') {
    // before file-anchor.js's own DOMContentLoaded handler (this script is loaded before it), so
    // that the root's scroll-padding-top has the bar's height when it scrolls
    document.addEventListener('DOMContentLoaded', function () { start(window); });
  } else {
    start(window);
  }
})();
