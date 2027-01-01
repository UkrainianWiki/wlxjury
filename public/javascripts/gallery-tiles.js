// The shared gallery tiles (snippets/galleryTile, the own-gallery plan §3.3) and the comments report's thumbnails
// (snippets/tileImage): a thumbnail that fails to load (a file deleted or renamed on Commons, a lapsed session's 401)
// leaves its box in the page's grey with the failure's mark (main.css .wlx-thumb-failed), sized by its width and
// height, not the browser's broken-image icon. One listener on the document in the capture phase, since an image's
// error and load events don't bubble: it serves the page's thumbnails and any added later, with no inline onerror
// (which the CSP's script-src refuses). Loaded in the page's head, so it listens before the images are parsed; an image
// that failed before (or one whose event it missed) is marked once the page is parsed. A thumbnail that loads later
// (the browser retried it) loses the mark. The tiles' layout needs no script: without it a failed thumbnail shows the
// browser's own icon in its box.
(function () {
  'use strict';

  var BOX = '.wlx-tile-link, .wlx-comments-thumb';

  /** The thumbnail's box (the tile's link, the comments report's), or null for another image. */
  function boxOf(el) {
    return el && el.tagName === 'IMG' && el.closest ? el.closest(BOX) : null;
  }

  /** On an image's error or load event: its box marked failed, or no longer. */
  function settled(event) {
    var box = boxOf(event.target);
    if (box) box.classList.toggle('wlx-thumb-failed', event.type === 'error');
  }

  /** The thumbnails under `root` that have already failed (loaded, nothing to show), marked. */
  function markFailed(root) {
    Array.prototype.forEach.call(root.querySelectorAll('.wlx-tile-link img, .wlx-comments-thumb img'), function (img) {
      if (img.complete && img.naturalWidth === 0 && img.getAttribute('src')) boxOf(img).classList.add('wlx-thumb-failed');
    });
  }

  document.addEventListener('error', settled, true);
  document.addEventListener('load', settled, true);
  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', function () { markFailed(document); });
  } else {
    markFailed(document);
  }

  window.wlxGalleryTiles = { markFailed: markFailed };
  if (typeof module !== 'undefined') module.exports = window.wlxGalleryTiles;
})();
