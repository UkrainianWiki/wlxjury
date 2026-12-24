// A juror's own gallery reports the account's coarse screen profile (snippets/screenProfile.scala.html, the own-gallery
// plan §3.5): two values only, not a fingerprint, no exact sizes: the screen's pixel ratio as a class (1, 2 or 3) and
// its width as a bucket (phone, laptop or large). Sent (POST /screen-profile, the Csrf-Token header, at low priority)
// only when it differs from the stored one the page carries (data-screen-density, data-screen-width); the server
// prefetches the thumbnail sizes it needs. Nothing shown, nothing waited for: a failed report is sent again by a later
// page.
(function () {
  'use strict';

  /** The density class of a pixel ratio: 1 up to 1.5, 2 up to 2, 3 above (the srcset candidate a browser takes is
    * the smallest density at least the ratio). An unknown or odd ratio is 1. */
  function densityOf(ratio) {
    var r = Number(ratio);
    if (!(r > 0)) return 1;
    if (r <= 1.5 + 1e-6) return 1;
    if (r <= 2 + 1e-6) return 2;
    return 3;
  }

  /** The width bucket of a screen `width` CSS px wide: phone under 768, laptop under 1600, large from 1600. */
  function widthOf(width) {
    var w = Number(width) || 0;
    if (w < 768) return 'phone';
    if (w < 1600) return 'laptop';
    return 'large';
  }

  /** The profile of the window `win`'s screen: {density, width}. Its width bucket doesn't turn with the screen: a
   * phone by its narrower side, under 768, else the bucket of its wider side, so that a phone or tablet held sideways
   * keeps its bucket and a 1920 x 1080 screen is large. Without the screen's sides, the window's width.
   */
  function profileOf(win) {
    var s = win.screen || {};
    var sides = [Number(s.width) || 0, Number(s.height) || 0].filter(function (side) { return side > 0; });
    var narrow = sides.length ? Math.min.apply(null, sides) : win.innerWidth;
    var wide = sides.length ? Math.max.apply(null, sides) : win.innerWidth;
    return { density: densityOf(win.devicePixelRatio), width: widthOf(narrow) === 'phone' ? 'phone' : widthOf(wide) };
  }

  /** Whether `profile` differs from the one stored, as the holder's attributes give it (empty: none stored). */
  function differs(holder, profile) {
    return holder.getAttribute('data-screen-density') !== String(profile.density) ||
      holder.getAttribute('data-screen-width') !== profile.width;
  }

  /** Reports the screen's profile from the page's #screen-profile, if the page has it and the profile differs:
    * returns the request's promise, else null. */
  function init(doc, win) {
    var holder = doc.getElementById('screen-profile');
    var url = holder && holder.getAttribute('data-screen-profile-url');
    if (!url || typeof win.fetch !== 'function') return null;
    var profile = profileOf(win);
    if (!differs(holder, profile)) return null;
    var body = new URLSearchParams();
    body.set('density', String(profile.density));
    body.set('width', profile.width);
    return win.fetch(url, {
      method: 'POST',
      credentials: 'same-origin',
      headers: {
        'Csrf-Token': holder.getAttribute('data-csrf-token') || '',
        'X-Requested-With': 'XMLHttpRequest'
      },
      body: body,
      // not needed for the page: after its own requests
      priority: 'low'
    }).then(function (response) {
      // stored: the page's values follow, so that nothing is sent twice from it
      if (response.ok) {
        holder.setAttribute('data-screen-density', String(profile.density));
        holder.setAttribute('data-screen-width', profile.width);
      }
      return response.ok;
    }, function () { return false; });
  }

  init(document, window);

  if (typeof module !== 'undefined') module.exports = { densityOf: densityOf, widthOf: widthOf, profileOf: profileOf, differs: differs, init: init };
})();
