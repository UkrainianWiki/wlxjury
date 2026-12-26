// The tile galleries' place in the list (the own-gallery plan §3.6): the browser's scroll restoration off, so that
// Back from a file's large view does not put back an offset of a page whose tiles have changed since; and a plain
// click on a tile writes its file into the address first, so that Back opens the list there (file-anchor.js scrolls
// to it and marks it). With Pages that is the page's address with #file-<pageId>; with Continuous the list at that
// file (RoundList.atUrl, the /pageid/ route, which redirects to the file's page now, also after votes).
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
        if (link) link.remove();
        link = null;
        stop(text('end'));
        return;
      }
      if (tiles().length >= cap) {
        link.textContent = text('continue');
        stop(null);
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
      var top = parseFloat(win.getComputedStyle(doc.documentElement).scrollPaddingTop) || 0;
      var i = firstBelow(all, top);
      if (i < 0) return;
      self.mark(all[i].getAttribute('data-page-id'));
    };

    /** The browser's address set to the list at file `pageId`, its history entry replaced. */
    this.mark = function (pageId) {
      var url = atUrl.replace(/\{file\}/g, pageId);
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

  /** On a page of tiles: the scroll restoration off, and the loader if it loads continuously (snippets/tileMore),
    * else a tile's click writes its file into the address's fragment; null on a page without tiles. */
  function start(win) {
    var doc = win.document;
    var more = doc.querySelector('.wlx-tile-more');
    var list = more && more.parentNode ? more.parentNode.querySelector('.wlx-tiles') : doc.querySelector('.wlx-tiles');
    if (!list) return null;
    if ('scrollRestoration' in win.history) win.history.scrollRestoration = 'manual';
    if (!more) {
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
    firstBelow: firstBelow, start: start, Loader: Loader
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
