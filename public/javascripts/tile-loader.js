// The tile galleries' place in the list (the own-gallery plan §3.6): the browser's scroll restoration off, so that
// Back from a file's large view does not put back an offset of a page whose tiles have changed since; and a plain
// click on a tile writes its file into the address first, so that Back opens the list there (file-anchor.js marks it,
// as the file opened, which it records in the history entry's state). With Pages that is the page's address with
// #file-<pageId>; with Continuous the list at that file (RoundList.atUrl, the /pageid/ route, which redirects to the
// file's page now, also after votes). The place itself, on a reload or Back/Forward: with Pages the window's scroll
// position, kept in the entry's state (wlxScrollY: on a scroll, throttled, and when the page is left) and put back at
// once, so that a reload or Back from any page opens the list where the person was; with Continuous, whose address
// follows the file at the top, that file at the window's top again (the page at it is another document of the list).
//
// Continuous loading of a round's gallery and list by rate (snippets/tileMore): the page is the list's first batch,
// about a window of tiles (TileBatch); its link to the next files is a page of them without script. Here, as the link
// comes within a window of the screen (IntersectionObserver), or on its click, the next batch's tiles are read (its
// data-chunk: GalleryController.listTiles / byRateTiles) and added to the list, and the link goes on to the batch
// after, until the list ends. Only a response marked as a batch (the X-Wlx-Chunk header, HTML, one
// section.wlx-tile-batch) is taken: a refusal (JSON), a sign-in page or an error stops the loading and leaves the
// link, which then opens the page as any link does. A file already in the list (one a vote moved on) is not added
// twice. After TileChunk.Cap tiles the script stops by itself: the link, "Continue with the next files", opens them as
// a page of their own, so that a long session does not slow the browser down. Each batch added is announced on the
// document (the `wlx-files-added` event), so that file-anchor.js can scroll to the address's file once it is there.
//
// The status line (role=status) says what was added, or that the list ends or could not go on; a batch added by the
// link's click (or Enter) takes the keyboard's focus to its first file, and while the link has the focus nothing
// loads by itself, so that Tab can pass it. The pager's range in the navbar follows the files
// added. The address follows the file at the top of the window. The window's batch size is stored for the next pages
// (the wlx-tiles cookie, TileBatch.CookieName).
(function () {
  'use strict';

  var HEADER = 'X-Wlx-Chunk';

  /** The batch's section in a response's HTML `text`, or null if it is not exactly one section.wlx-tile-batch. */
  function sectionOf(text, win) {
    var doc = new (win || window).DOMParser().parseFromString(text, 'text/html');
    var children = doc.body ? doc.body.children : [];
    if (children.length !== 1) return null;
    var section = children[0];
    return section.tagName === 'SECTION' && section.classList.contains('wlx-tile-batch') ? section : null;
  }

  /** Whether a response is a batch's: answered, marked, HTML. */
  function isBatch(response) {
    var type = response.headers.get('Content-Type') || '';
    return response.ok && response.headers.get(HEADER) === '1' && /^text\/html\b/i.test(type);
  }

  /** The section's tiles not yet in `list`, moved into it, in their order; returns them. */
  function adopt(list, section) {
    var seen = {};
    Array.prototype.forEach.call(list.querySelectorAll('.wlx-tile[data-page-id]'), function (tile) {
      seen[tile.getAttribute('data-page-id')] = true;
    });
    var added = [];
    Array.prototype.forEach.call(section.querySelectorAll('.wlx-tile[data-page-id]'), function (tile) {
      var id = tile.getAttribute('data-page-id');
      if (seen[id]) return;
      seen[id] = true;
      list.appendChild(list.ownerDocument.adoptNode(tile));
      added.push(tile);
    });
    return added;
  }

  /** The batch of a window `width` × `height`, as TileBatch.ofViewport counts it (the sizes from the page). */
  function batchOf(width, height, sizes) {
    var columns = Math.max(1, Math.floor(width / sizes.tileWidth));
    var rows = Math.ceil(Math.max(0, height) / sizes.rowHeight) + 1;
    return Math.min(sizes.max, Math.max(sizes.min, columns * rows));
  }

  /** The window's batch size stored for the next pages, if it changed. */
  function storeBatch(win, more) {
    var sizes = {
      tileWidth: +more.getAttribute('data-batch-tile-width'),
      rowHeight: +more.getAttribute('data-batch-row-height'),
      min: +more.getAttribute('data-batch-min'),
      max: +more.getAttribute('data-batch-max')
    };
    if (!sizes.tileWidth || !sizes.rowHeight || !sizes.min || !sizes.max) return null;
    var n = batchOf(win.innerWidth, win.innerHeight, sizes);
    var cookie = 'wlx-tiles=' + n;
    if ((win.document.cookie || '').split(/;\s*/).indexOf(cookie) < 0) {
      win.document.cookie = cookie + '; Path=/; Max-Age=31536000; SameSite=Lax' +
        (win.location.protocol === 'https:' ? '; Secure' : '');
    }
    return n;
  }

  /** The index of the first of `tiles` (in the list's order, rows going down) whose lower edge is below `top`. */
  function firstBelow(tiles, top) {
    var lo = 0;
    var hi = tiles.length;
    while (lo < hi) {
      var mid = (lo + hi) >> 1;
      if (tiles[mid].getBoundingClientRect().bottom > top) hi = mid;
      else lo = mid + 1;
    }
    return lo < tiles.length ? lo : -1;
  }

  /** The loading of the list before `more` (snippets/tileMore) in window `win`. */
  function Loader(win, more, list) {
    var doc = win.document;
    var self = this;
    var link = more.querySelector('a.wlx-tile-next');
    var status = more.querySelector('.wlx-tile-status');
    var cap = +more.getAttribute('data-cap') || 480;
    var first = +more.getAttribute('data-first') || 1;
    var count = +more.getAttribute('data-count') || 0;
    var atUrl = more.getAttribute('data-at-url') || '';
    var stars = list.closest('[data-stars-number]');
    var busy = false;
    var stopped = false;
    var observer = null;

    function text(name) { return more.getAttribute('data-text-' + name) || ''; }
    function say(message) { if (status) status.textContent = message; }
    function tiles() { return list.querySelectorAll('.wlx-tile[data-page-id]'); }

    /** The navbar pager's range, from the page's first file to the last one added. */
    function followPager() {
      var range = doc.querySelector('#pagenav .pager-range');
      var template = text('range');
      if (!range || !template) return;
      var last = Math.min(count || Infinity, first + tiles().length - 1);
      range.textContent = template.replace('{first}', String(first)).replace('{last}', String(last));
    }

    /** Whether the link is where the observer loads: in the window or a window below it (its rootMargin). */
    function near() {
      var r = link.getBoundingClientRect();
      return r.bottom > 0 && r.top < 2 * win.innerHeight;
    }

    /** No more loading by itself: the link, if any, opens its page as a link does. */
    function stop(message) {
      stopped = true;
      if (observer) observer.disconnect();
      if (message) say(message);
    }

    /** After a batch: the link to the one after, or the list's end. */
    function goOn(section) {
      var next = section.getAttribute('data-next-chunk');
      if (next && link) {
        link.setAttribute('data-chunk', next);
        link.setAttribute('href', section.getAttribute('data-next-url') || link.getAttribute('href'));
      } else {
        // the focus on the link it removes (Tab reached it while the batch loaded): to the status line, which says
        // the list's end, not lost to the page's body
        if (link && doc.activeElement === link && status) {
          status.setAttribute('tabindex', '-1');
          status.focus({ preventScroll: true });
        }
        if (link) link.remove();
        link = null;
        stop(text('end'));
        return;
      }
      if (tiles().length >= cap) {
        // said in the status line too, which a screen reader reads out, not only on the link
        link.textContent = text('continue');
        stop(text('continue'));
      } else if (observer) {
        // the link may still be near the window after a short batch: observed anew, it is reported again
        observer.unobserve(link);
        observer.observe(link);
      }
    }

    /** The next batch read and added; `focus`: its first file takes the keyboard's focus (the link's click). */
    this.load = function (focus) {
      if (busy || stopped || !link) return Promise.resolve(null);
      busy = true;
      say(text('loading'));
      link.setAttribute('aria-disabled', 'true');
      var url = link.getAttribute('data-chunk');
      return win.fetch(url, {
        credentials: 'same-origin',
        headers: { 'X-Requested-With': 'XMLHttpRequest', Accept: 'text/html' }
      }).then(function (response) {
        if (!isBatch(response)) return null;
        return response.text().then(function (body) { return sectionOf(body, win); });
      }).then(function (section) {
        busy = false;
        if (link) link.removeAttribute('aria-disabled');
        if (!section) {
          stop(text('failed'));
          return null;
        }
        var added = adopt(list, section);
        added.forEach(function (tile) {
          if (win.wlxGalleryTiles) win.wlxGalleryTiles.markFailed(tile);
          if (stars && win.wlxTileVotes && win.jQuery && win.jQuery.fn.raty) win.wlxTileVotes.addListStars(stars, tile);
        });
        followPager();
        // for file-anchor.js: the address's file may be here now
        doc.dispatchEvent(new win.Event('wlx-files-added'));
        say(text('loaded').replace('{0}', String(added.length)));
        goOn(section);
        if (focus && added.length) {
          var target = added[0].querySelector('.wlx-tile-link');
          if (target) target.focus();
        }
        return added;
      }, function () {
        busy = false;
        if (link) link.removeAttribute('aria-disabled');
        stop(text('failed'));
        return null;
      });
    };

    /** The address at the file at the top of the window (below the sticky bar), once the page has been scrolled. */
    this.follow = function () {
      if (!atUrl) return;
      var all = tiles();
      if (!all.length) return;
      // the line a file is put back at (toTop: the bar's scroll padding and the tile's scroll margin), so that the
      // row above a file put back there, its bottom in the gap between the two, is not taken for the top file
      var i = firstBelow(all, room(win, all[0]));
      if (i < 0) return;
      self.mark(all[i].getAttribute('data-page-id'), true);
    };

    /** The browser's address set to the list at file `pageId`, its history entry replaced; `top`: the file at the
      * window's top, which the scroll follows, with the `top` parameter (RoundList.TopParam), whose page the server
      * opens at #top-<pageId>, a fragment file-anchor.js marks nothing at (a file only seen, never opened). */
    this.mark = function (pageId, top) {
      var url = atUrl.replace(/\{file\}/g, pageId);
      var hashAt = url.indexOf('#');
      var path = hashAt < 0 ? url : url.slice(0, hashAt);
      var hash = hashAt < 0 ? '' : url.slice(hashAt);
      // the round form's cut (CutPicker.CutParam) kept, as the pager keeps it, so that a reload shows it again
      var extra = [];
      var cut = /[?&]cut=(\d{1,9})(?=&|$)/.exec(win.location.search || '');
      if (cut) extra.push('cut=' + cut[1]);
      if (top) extra.push('top=1');
      if (extra.length) path += (path.indexOf('?') < 0 ? '?' : '&') + extra.join('&');
      url = path + (top ? '#top-' + pageId : hash);
      if (win.location.pathname + win.location.search + win.location.hash !== url) {
        win.history.replaceState(win.history.state, '', url);
      }
    };

    if (link) {
      link.addEventListener('click', function (e) {
        if (stopped || e.button !== 0 || e.metaKey || e.ctrlKey || e.shiftKey || e.altKey) return;
        e.preventDefault();
        self.load(true);
      });
      if ('IntersectionObserver' in win) {
        // not while the link has the keyboard's focus (Tab reached it, which scrolls it into view): Enter loads, and
        // Tab goes on past it, to the footer
        observer = new win.IntersectionObserver(function (entries) {
          if (doc.activeElement === link) return;
          if (entries.some(function (entry) { return entry.isIntersecting; })) self.load(false);
        }, { rootMargin: '0px 0px 100% 0px' });
        observer.observe(link);
        // the focus gone from the link where it is still near: what the observer left, loaded now (the observer
        // reports a change only)
        link.addEventListener('blur', function () {
          if (!stopped && !busy && link && near()) self.load(false);
        });
      }
    }

    // a tile's large view opened by a plain click: the address at its file first, for Back, and kept there, the
    // following of the scroll held (a scroll's pending follow would put the top file back) until the page is shown
    // again from the browser's cache
    var pending = null;
    var held = false;
    onTileClick(list, function (pageId) {
      held = true;
      if (pending !== null) win.clearTimeout(pending);
      pending = null;
      self.mark(pageId);
    });
    win.addEventListener('pageshow', function (e) { if (e.persisted) held = false; });

    win.addEventListener('scroll', function () {
      if (held || pending !== null) return;
      pending = win.setTimeout(function () {
        pending = null;
        self.follow();
      }, 200);
    }, { passive: true });
  }

  /** A tile's plain click on `list` (not a modified or middle one): `mark` with its file's page id. */
  function onTileClick(list, mark) {
    list.addEventListener('click', function (e) {
      var tileLink = e.target && e.target.closest ? e.target.closest('.wlx-tile-link') : null;
      if (!tileLink || e.button !== 0 || e.metaKey || e.ctrlKey || e.shiftKey || e.altKey) return;
      var tile = tileLink.closest('.wlx-tile[data-page-id]');
      if (tile) mark(tile.getAttribute('data-page-id'));
    });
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

  /** The history entry's state with `patch`: this script's and file-anchor.js's keys, beside any other's. */
  function stateWith(win, patch) {
    var state = win.history.state;
    var next = {};
    if (state && typeof state === 'object') Object.keys(state).forEach(function (k) { next[k] = state[k]; });
    Object.keys(patch).forEach(function (k) { next[k] = patch[k]; });
    return next;
  }

  /** The address's fragment: `#file-<pageId>` (a file opened, file-anchor.js's), `#top-<pageId>` (the file at the
    * window's top, Continuous) or `#cut`, as { kind, name }; else null. */
  function fragmentOf(hash) {
    var m = /^#(?:(file|top)-(\d{1,18})|(cut))$/.exec(hash || '');
    if (!m) return null;
    return m[3] ? { kind: 'cut', name: 'cut' } : { kind: m[1], name: m[2] };
  }

  /** Calls `f` once the person scrolls by hand, presses a key or the pointer (not the page's own scrolls). */
  function onPersonMoving(win, f) {
    ['wheel', 'touchstart', 'keydown', 'pointerdown'].forEach(function (type) {
      win.addEventListener(type, f, { passive: true, once: true });
    });
  }

  /** The room above `el` scrolled to the window's top: the sticky bar's scroll padding and its own scroll margin. */
  function room(win, el) {
    return (parseFloat(win.getComputedStyle(el).scrollMarginTop) || 0) +
      (parseFloat(win.getComputedStyle(win.document.documentElement).scrollPaddingTop) || 0);
  }

  /** The element at the window's top (below the sticky bar: its scroll-margin-top and the root's scroll-padding-top),
    * at once; again when the page has loaded (the sticky bar's room is set then, topbar.js) and after each batch added
    * while the page was too short to bring it up there (a page that loads its next batches by itself), until the
    * person moves the page. */
  function toTop(win, el) {
    var doc = win.document;
    var moved = false;
    onPersonMoving(win, function () { moved = true; });
    function place() {
      el.scrollIntoView({ block: 'start', behavior: 'instant' });
      return el.getBoundingClientRect().top <= room(win, el) + 1;
    }
    place();
    win.addEventListener('load', function () { if (!moved) place(); });
    doc.addEventListener('wlx-files-added', function again() {
      if (moved || place()) doc.removeEventListener('wlx-files-added', again);
    });
  }

  /** The place in the list put back on a reload or Back/Forward, at once: with Pages the scroll position the entry
    * keeps (wlxScrollY); with Continuous the address's file at the window's top (its page is another document of the
    * list: the /pageid/ route's redirect), unless Back comes to a file opened from here (#file-), which file-anchor.js
    * marks and puts in view. */
  function restorePlace(win, continuous) {
    var type = navigationType(win);
    if (type !== 'reload' && type !== 'back_forward') return;
    var state = win.history.state && typeof win.history.state === 'object' ? win.history.state : {};
    if (!continuous) {
      if (typeof state.wlxScrollY !== 'number') return;
      var y = state.wlxScrollY;
      var moved = false;
      var put = function () { win.scrollTo({ top: y, left: 0, behavior: 'instant' }); };
      put();
      // once more when the page has loaded (what loads late above the tiles may have moved them), unless the person
      // has scrolled, pressed a key or the pointer since
      onPersonMoving(win, function () { moved = true; });
      win.addEventListener('load', function () { if (!moved) put(); });
      return;
    }
    var f = fragmentOf(win.location.hash);
    if (!f || (type === 'back_forward' && f.kind === 'file')) return;
    var el = win.document.querySelector('[data-file-anchor="' + f.name + '"]');
    if (el) toTop(win, el);
  }

  /** With Pages: the window's scroll position kept in the history entry's state, on a scroll (at most every 200 ms)
    * and when the page is left (beforeunload, pagehide), for [[restorePlace]]. */
  function keepPlace(win) {
    var pending = null;
    function save() {
      pending = null;
      win.history.replaceState(stateWith(win, { wlxScrollY: Math.round(win.scrollY) }), '');
    }
    win.addEventListener('scroll', function () {
      if (pending === null) pending = win.setTimeout(save, 200);
    }, { passive: true });
    // when the page is left: beforeunload for a reload (a state replaced on pagehide is lost then, Chromium and
    // Firefox), pagehide for the rest (also where beforeunload doesn't come, the back/forward cache)
    function leave() {
      if (pending !== null) win.clearTimeout(pending);
      save();
    }
    win.addEventListener('beforeunload', leave);
    win.addEventListener('pagehide', leave);
  }

  /** On a page of tiles: the scroll restoration off, the place put back, and the loader if it loads continuously
    * (snippets/tileMore), else a tile's click writes its file into the address's fragment and the scroll position is
    * kept; null on a page without tiles. */
  function start(win) {
    var doc = win.document;
    var more = doc.querySelector('.wlx-tile-more');
    var list = more && more.parentNode ? more.parentNode.querySelector('.wlx-tiles') : doc.querySelector('.wlx-tiles');
    if (!list) return null;
    if ('scrollRestoration' in win.history) win.history.scrollRestoration = 'manual';
    restorePlace(win, !!more);
    if (!more) {
      keepPlace(win);
      onTileClick(list, function (pageId) {
        win.history.replaceState(win.history.state, '', win.location.pathname + win.location.search + '#file-' + pageId);
      });
      return null;
    }
    storeBatch(win, more);
    return new Loader(win, more, list);
  }

  var api = {
    sectionOf: sectionOf, isBatch: isBatch, adopt: adopt, batchOf: batchOf, storeBatch: storeBatch,
    firstBelow: firstBelow, start: start, Loader: Loader, stateWith: stateWith
  };
  window.wlxTileLoader = api;

  if (typeof module !== 'undefined') {
    module.exports = api;
  } else if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', function () { start(window); });
  } else {
    start(window);
  }
})();
