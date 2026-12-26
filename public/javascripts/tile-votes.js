// The votes on the juror's own tiles, sent by script to GalleryController.selectWS with the page's CSRF token; a
// failed one explained by vote-errors.js. A binary round's gallery (gallery.scala.html, snippets/tileOverlay): each
// tile's ✓ and ✗ are buttons the server draws, pressed for the file's stored vote (its group's data-rate); one
// listener on the document serves them all (and tiles added later), a click on the pressed one undoing the vote. Once
// stored, the buttons show it and so does the tile's vote chip at its lower left (snippets.tileChips: "✓", with the
// vote's time in an order by it, "✓ 14:32"), cloned from the page's template (snippets.chipTemplates), none for an
// unrated file. While a tile's vote is pending (its group aria-busy, the buttons aria-disabled, dimmed: main.css) its
// further clicks are ignored, so the votes on a file are sent one at a time and stored in the order shown. A click by
// a pointer votes only if that pointer came down on the button: a tap on the image where a hidden ✓ or ✗ sits is
// never a vote, though the tap's emulated hover shows them before its click lands. The tile stays where it is, also in a gallery ordered by vote:
// only a reload orders it again. The juror's own by-rate list (galleryByRate.scala.html) gets stars per file (raty,
// as the large view's, large-stars.js), drawn from the stored rate; a click votes, the stars showing the new rate at
// once and the last stored one again if the vote fails, the rate text following the vote and the file marked
// changed, as its rank and place are stale. A round of one criterion's list (data-stars-criterion) rates that
// criterion with its stars.
(function () {
  'use strict';

  /** The vote URL of the tile's file (`item`: its round and page ids, from the tile's data-round-id and
    * data-page-id), of its criterion if it has one (`item.criterion`: a round of one criterion's by-rate list),
    * naming the rating the page shows (`rates`, pageRates), which the server compares with the
    * round's: a vote from a page of an old rating is refused (round_rating_changed). */
  function voteUrl(item, rate) {
    var query = [];
    if (item.criterion) query.push('criteria=' + encodeURIComponent(item.criterion));
    var rates = pageRates();
    if (rates) query.push('rates=' + encodeURIComponent(rates));
    return '/rate/round/' + item.roundId + '/pageid/' + item.pageId + '/select/' + rate +
      (query.length ? '?' + query.join('&') : '');
  }

  /** The rating the page shows: the round's rates id (voteTexts' data-vote-rates); none on a page without it. */
  function pageRates() {
    var holder = document.querySelector('[data-vote-rates]');
    return holder ? holder.getAttribute('data-vote-rates') : '';
  }

  /** The session's CSRF token, which the gallery page renders (data-csrf-token). */
  function csrfToken() {
    var holder = document.querySelector('[data-csrf-token]');
    return holder ? holder.getAttribute('data-csrf-token') : '';
  }

  /** Sends the vote: a POST with the token in Play's header (play.filters.csrf.header.name). */
  function send(item, rate) {
    return window.jQuery.ajax({
      type: 'POST',
      url: voteUrl(item, rate),
      headers: { 'Csrf-Token': csrfToken() }
    });
  }

  /** Why a vote failed, in the page's language (vote-errors.js); signed out, on to the login page. */
  function explain(jqXHR) {
    var texts = voteErrorTexts(document.querySelector('[data-csrf-token]'));
    window.alert(voteErrorMessage(jqXHR.status, jqXHR.responseJSON || null, texts));
    if (jqXHR.status === 401 && texts.loginUrl) window.location.href = texts.loginUrl;
  }

  /** The tile's foot: a column at its bottom edge with the chips' row ([[chips]]); the server draws it where the tile
    * has chips (snippets.tileChips), a vote adds it where it has none. A by-rate list's rank line under the thumbnail
    * has its own, beside its stars. It takes no clicks itself (main.css .wlx-tile-foot). */
  function foot(tile) {
    for (var i = 0; i < tile.children.length; i++) {
      if (tile.children[i].classList.contains('wlx-tile-foot')) return tile.children[i];
    }
    var el = document.createElement('div');
    el.className = 'wlx-tile-foot';
    tile.appendChild(el);
    return el;
  }

  /** The tile's chips, in one row (the maintainer's decisions of 2026-11-15): first the vote ([[voteChip]]: "✓ 14:32")
    * or all the jurors' tally, then the comments, a link to the large view's comments. The vote and the tally take no
    * clicks (main.css). */
  function chips(tile) {
    var f = foot(tile);
    var row = f.querySelector('.wlx-tile-chips');
    if (!row) {
      row = document.createElement('div');
      row.className = 'wlx-tile-chips';
      f.insertBefore(row, f.firstChild);
    }
    return row;
  }

  /** Removes the tile's vote chip, and the chips' row if that leaves it empty. */
  function unplaceVote(tile) {
    var old = tile.querySelector('.wlx-tile-chips > .wlx-chip-vote');
    if (!old) return;
    var row = old.parentNode;
    row.removeChild(old);
    if (!row.firstElementChild) row.parentNode.removeChild(row); // the server's row has whitespace between its chips
  }

  /** A copy of the page's vote chip (snippets.chipTemplates: the <template id="wlx-chip-vote-template"> the server
    * renders with snippets.voteChip), for a tile to set its mark, time and words in (text and attributes only, no
    * markup from data); null without it (a page where nobody votes). */
  function chipFrom(name) {
    var template = document.getElementById('wlx-chip-' + name + '-template');
    var chip = template && template.content && template.content.firstElementChild;
    return chip ? chip.cloneNode(true) : null;
  }

  /** The tile's vote chip, drawn again, first in its chips: a binary round's ✓ or ✗ in the vote's colour (`rate` 1
    * or -1), then the vote's `time` ({iso}: ISO 8601 in UTC; {none: the page's text that none was recorded}), muted
    * ("✓ 14:32"); the mark alone without a time, or for a vote whose time wasn't recorded; in a rated round (`rate`
    * 0: its stars are its mark) the time alone, or the text saying none was recorded. One name for screen readers
    * and as its title: the vote's (data-vote-selected / -rejected) and the time, "Selected, 12 Nov, 14:05" (the
    * title's time with its year). None, and no chip, for neither. Returns the chip, or null. */
  function voteChip(tile, rate, time) {
    unplaceVote(tile);
    if (time && time.none && rate) time = null; // the mark alone
    if (!rate && !time) return null;
    var chip = chipFrom('vote');
    if (!chip) return null;
    var holder = document.querySelector('[data-csrf-token]');
    var shown = chip.querySelector('.wlx-chip-shown');
    var icon = shown.querySelector('.wlx-chip-mark');
    var part = shown.querySelector('.wlx-chip-time');
    var said = [];
    var titled = [];
    if (rate) {
      var name = (holder && holder.getAttribute(rate > 0 ? 'data-vote-selected' : 'data-vote-rejected')) || '';
      icon.setAttribute('class', 'bi wlx-chip-mark ' + (rate > 0 ? 'bi-check-lg wlx-vote-selected' : 'bi-x-lg wlx-vote-rejected'));
      said.push(name);
      titled.push(name);
    } else {
      shown.removeChild(icon);
    }
    if (time) {
      part.textContent = '';
      if (time.iso) {
        part.classList.remove('wlx-vote-time-none');
        var el = timeElement(time.iso);
        part.appendChild(el);
        said.push(timeElement(time.iso)); // its own <time>, as snippets.voteChip's words have
        titled.push(el.title || el.textContent);
      } else {
        part.textContent = time.none;
        said.push(time.none);
        titled.push(time.none);
      }
    } else {
      shown.removeChild(part);
    }
    var hidden = chip.querySelector('.visually-hidden');
    hidden.textContent = '';
    said.filter(Boolean).forEach(function (part, i) {
      if (i) hidden.appendChild(document.createTextNode(', '));
      hidden.appendChild(typeof part === 'string' ? document.createTextNode(part) : part);
    });
    hidden.normalize(); // "Selected, " one text, as the server writes it
    chip.setAttribute('title', titled.filter(Boolean).join(', '));
    var row = chips(tile);
    row.insertBefore(chip, row.firstChild);
    return chip;
  }

  /** Marks `el` busy while its vote is pending, or not; a tile's ✓ and ✗ in it disabled meanwhile (aria-disabled,
    * so they keep the focus). */
  function busy(el, on) {
    if (on) el.setAttribute('aria-busy', 'true');
    else el.removeAttribute('aria-busy');
    Array.prototype.forEach.call(el.querySelectorAll('[data-vote]'), function (b) {
      if (on) b.setAttribute('aria-disabled', 'true');
      else b.removeAttribute('aria-disabled');
    });
  }

  function isBusy(el) {
    return el.getAttribute('aria-busy') === 'true';
  }

  /** A binary round's vote by the tile's ✓ or ✗ `button` (data-vote 1 or -1, in its group .wlx-tile-votes with the
    * file's data-round-id, data-page-id and stored data-rate): that vote, or 0 (undone) by the button of the file's
    * vote. Once stored: the group's data-rate, the buttons pressed (aria-pressed) and the tile's vote chip
    * ([[voteChip]]), with the vote's time now in an order by vote time (the list's data-vote-times: the browser's
    * clock; the server's time is a moment earlier, and the next load shows it), none once undone. A failed one is
    * explained and changes nothing; none is sent while one on the tile is pending (null then). */
  function vote(button) {
    var group = button.closest('.wlx-tile-votes');
    if (!group || isBusy(group)) return null;
    var tile = group.closest('.wlx-tile') || group.parentNode;
    var given = +button.getAttribute('data-vote');
    var before = +group.getAttribute('data-rate') || 0;
    var rate = before === given ? 0 : given;
    var item = { roundId: group.getAttribute('data-round-id'), pageId: group.getAttribute('data-page-id') };
    // read now: the tile may be off the page when the answer comes (the windowing trial, tile-window.js)
    var times = !!tile.closest('[data-vote-times="true"]');
    busy(group, true);
    return send(item, rate).done(function () {
      busy(group, false);
      group.setAttribute('data-rate', String(rate));
      Array.prototype.forEach.call(group.querySelectorAll('[data-vote]'), function (b) {
        b.setAttribute('aria-pressed', String(rate !== 0 && +b.getAttribute('data-vote') === rate));
      });
      voteChip(tile, rate, times && rate ? { iso: new Date().toISOString() } : null);
    }).fail(function (jqXHR) {
      // a lost response (a timeout: the vote perhaps stored) keeps the old state shown; its next click at worst sends
      // the same vote again or undoes it
      busy(group, false);
      explain(jqXHR);
    });
  }

  /** Draws `stars` (0: none) on raty's element `el`. */
  function show(el, stars) {
    if (stars > 0) window.jQuery(el).raty('score', stars);
    else window.jQuery(el).raty('cancel', false);
  }

  /**
   * Adds stars to `tile` (a by-rate list's file's holder, [[addListStars]]), for `options.number` stars, in half stars if `options.half` (a
   * half star stored as 1), with raty's cancel icon to unrate. The same icons as the large
   * view's, without tooltips; each star 1em wide (main.css .wlx-tile-stars), the width raty
   * finds the half by. A click on them is their own, never another listener's.
   * `voted`, if given, is called with the rate once it is stored. While a vote is pending the
   * stars show its rate and ignore clicks; a failed one shows the last stored rate again.
   * With `options.worst` (a round with the worst mark), a worst-mark button (bi-x-lg) after them
   * gives the file the worst mark (rate -1, its stars empty, the button pressed), and the cancel
   * icon is an eraser that clears the vote, shown only once the file has one: giving the worst
   * mark and clearing stay apart.
   */
  function addStars(tile, item, options, voted) {
    var $ = window.jQuery;
    var units = options.half ? 2 : 1;
    // the stars of a rate: none for unrated or the worst mark (-1)
    function starsOf(rate) { return Math.max(rate, 0) / units; }
    var currentRate = +item.rate || 0;
    var storedRate = currentRate; // the rate the server last confirmed
    var el = $('<div class="wlx-tile-stars"></div>')
      .css('--wlx-tile-stars', options.number + (options.worst ? 2 : 1))
      .on('click', function (e) { e.stopPropagation(); })
      .appendTo(tile)[0];
    var worst = null;

    /** Draws `rate`: its stars, the worst-mark button pressed for a worst mark, the clear (raty's cancel icon, in a
      * round with the worst mark an eraser) only once the file has a vote. */
    function draw(rate) {
      show(el, starsOf(rate));
      if (!options.worst) return;
      worst.setAttribute('aria-pressed', String(rate === -1));
      worst.classList.toggle('wlx-tile-worst-on', rate === -1);
      var clear = el.querySelector('.raty-cancel');
      if (clear) clear.hidden = rate === 0;
    }

    /** Votes `rate`: shown at once, the last stored one again if it fails; none while one is
      * pending. */
    function rateTo(rate) {
      if (isBusy(el)) {
        draw(currentRate); // the pending vote's
        return;
      }
      currentRate = rate;
      draw(rate);
      busy(el, true);
      send(item, rate).done(function () {
        busy(el, false);
        storedRate = rate;
        item.rate = rate;
        tile.setAttribute('data-rate', rate);
        if (voted) voted(rate);
      }).fail(function (jqXHR) {
        busy(el, false);
        currentRate = storedRate;
        draw(storedRate);
        explain(jqXHR);
      });
    }

    var holder = document.querySelector('[data-csrf-token]');
    $(el).raty({
      starType: 'i',
      starOn: 'bi bi-star-fill wlx-star',
      starHalf: 'bi bi-star-half wlx-star',
      starOff: 'bi bi-star wlx-star',
      // in a round with the worst mark, the cancel icon clears and looks it: the worst mark is its own button
      cancelOn: options.worst ? 'bi bi-eraser-fill' : 'bi bi-x-circle-fill',
      cancelOff: options.worst ? 'bi bi-eraser' : 'bi bi-x-circle',
      cancel: true,
      cancelHint: options.worst ? (holder && holder.getAttribute('data-vote-clear')) || '' : '',
      noRatedMsg: '',
      hints: Array(options.number).fill(''),
      number: options.number,
      half: options.half,
      precision: false,
      space: false,
      score: starsOf(currentRate),
      click: function (score) {
        // the stars drawn under the pointer, as the large view gives them (large-rate.js)
        rateTo(Math.round(window.wlxLargeRate.clicked(score, options.half) * units));
        return false; // drawn above, not by raty's own rounding
      }
    });
    if (options.worst) {
      // the worst mark's toggle button, showing whether the file has it; a click gives it, never
      // clears it (the clear is apart), Enter or Space as a click
      var label = (holder && holder.getAttribute('data-vote-worst')) || '';
      worst = document.createElement('i');
      worst.className = 'bi bi-x-lg wlx-tile-worst';
      worst.setAttribute('role', 'button');
      worst.setAttribute('tabindex', '0');
      worst.setAttribute('aria-label', label);
      worst.title = label;
      worst.addEventListener('click', function (e) { e.stopPropagation(); rateTo(-1); });
      worst.addEventListener('keydown', function (e) {
        if (e.key !== 'Enter' && e.key !== ' ') return;
        e.preventDefault();
        e.stopPropagation();
        rateTo(-1);
      });
      el.appendChild(worst);
      draw(currentRate);
    }
    return el;
  }

  /**
   * The stars of the juror's own by-rate list (`list`: its data-stars-number / -half, and
   * -criterion in a round of one criterion, which they rate), in
   * place of each file's static ones (.wlx-byrate-stars, with its data-round-id / -page-id /
   * -rate), each in its file's tile (.wlx-tile, snippets/galleryTile). A stored vote shows the new
   * rate in the text after the stars (.wlx-rate-text: the juror's rate in stored units, as
   * ImageWithRating.rateString) and leaves the file where it is, with its rank: the tile marked changed (.wlx-rate-changed, titled with the list's
   * data-changed-title) unless back at its rate at load, and the hint above the list
   * (.wlx-byrate-hint) shown from the first change on. In an order by vote time (the list's
   * data-vote-times), the file's vote time follows it in the vote chip in its rank line, as on
   * the gallery's tiles ([[listVoteTimeAfter]]). `scope`, if given, is the part of the list whose holders get their
   * stars (a batch of tiles that continuous loading added, tile-loader.js), the list's other tiles having theirs.
   */
  function addListStars(list, scope) {
    var options = {
      number: +list.getAttribute('data-stars-number'),
      half: list.getAttribute('data-stars-half') === 'true',
      worst: list.getAttribute('data-stars-worst') === 'true'
    };
    var hint = document.querySelector('.wlx-byrate-hint');
    var title = list.getAttribute('data-changed-title') || '';
    var voteTimes = list.getAttribute('data-vote-times') === 'true';
    var criterion = list.getAttribute('data-stars-criterion') || '';
    Array.prototype.forEach.call((scope || list).querySelectorAll('.wlx-byrate-stars'), function (holder) {
      var box = holder.closest('.wlx-tile') || holder;
      var text = box.querySelector('.wlx-rate-text');
      var item = {
        roundId: holder.getAttribute('data-round-id'),
        pageId: holder.getAttribute('data-page-id'),
        rate: holder.getAttribute('data-rate'),
        criterion: criterion
      };
      var atLoad = +item.rate || 0;
      var stored = atLoad;
      holder.textContent = '';
      addStars(holder, item, options, function (rate) {
        var changed = rate !== atLoad;
        if (voteTimes) listVoteTimeAfter(box, stored, rate);
        stored = rate;
        // a worst mark as its icon, as snippets/galleryTile.scala.html renders it
        if (text) {
          text.textContent = rate < 0 ? '' : String(rate);
          if (rate < 0) {
            var icon = document.createElement('i');
            icon.className = 'bi bi-x-lg wlx-worst-mark';
            icon.setAttribute('aria-hidden', 'true');
            text.appendChild(icon);
          }
        }
        box.classList.toggle('wlx-rate-changed', changed);
        if (changed) box.setAttribute('title', title);
        else box.removeAttribute('title');
        if (hint) hint.hidden = false;
      });
    });
  }

  /** After a stored vote from `before` to `rate` in the by-rate list (in an order by vote time),
    * the vote chip in the file's rank line under its thumbnail (`box`'s .rank-line, its chips as
    * snippets/tileChips draws them, after the rank and the stars, before the comments; the chip from the page's
    * template, as a binary tile's: [[voteChip]]): a changed vote's time is now (the browser's clock, as [[vote]]),
    * the chip added if the file had none; a cleared vote has none; the same vote again keeps it, as the server does
    * (VoteSql.votedAt). A rated round's: the time alone, its stars being its mark. */
  function listVoteTimeAfter(box, before, rate) {
    if (rate === before) return;
    var line = box.querySelector('.rank-line') || box;
    voteChip(line, 0, rate === 0 ? null : { iso: new Date().toISOString() });
  }

  /** A vote's time `iso` (ISO 8601 in UTC) as snippets/voteTime.scala.html renders it, a
    * <time class="wlx-vote-time"> with it as its datetime, formatted in the viewer's time zone and
    * the page's language (vote-time.js), with the year in its tooltip; the UTC value as its text
    * without the formatter. */
  function timeElement(iso) {
    var time = document.createElement('time');
    time.className = 'wlx-vote-time';
    time.setAttribute('datetime', iso);
    var lang = document.documentElement.getAttribute('lang') || undefined;
    var format = window.wlxVoteTime ? window.wlxVoteTime.format : function () { return null; };
    time.textContent = format(iso, lang) || iso;
    // the tooltip: the same with the year, none without the formatter (no raw UTC value)
    var full = format(iso, lang, undefined, undefined, true);
    if (full) time.title = full;
    return time;
  }

  window.wlxTileVotes = {
    voteUrl: voteUrl, send: send, explain: explain, vote: vote, voteChip: voteChip, addStars: addStars,
    addListStars: addListStars
  };

  // where the last pointer came down (a mouse, a finger, a pen): a click by a pointer (detail 1 or more) votes only if
  // that was on the button. A touch's down lands where it is, on the image under a hidden ✓ (main.css: no clicks
  // until shown); the browser then emulates a hover, which shows the buttons, and sends the click to what is there
  // by then. Keyboard clicks (detail 0) vote as they are.
  var downOn = null;
  document.addEventListener('pointerdown', function (e) { downOn = e.target; }, true);

  // a binary round's ✓ and ✗ on the page's tiles, and on any added later: one listener for them all (Enter and Space
  // click a button as a pointer does)
  document.addEventListener('click', function (e) {
    var button = e.target && e.target.closest ? e.target.closest('.wlx-tile-votes [data-vote]') : null;
    if (!button) return;
    if (e.detail > 0 && downOn && !button.contains(downOn)) return;
    vote(button);
  });

  // the by-rate list's stars, once the page is there (raty loaded only where it has them)
  document.addEventListener('DOMContentLoaded', function () {
    var list = document.querySelector('[data-stars-number]');
    if (list && window.jQuery && window.jQuery.fn.raty) addListStars(list);
  });

  if (typeof module !== 'undefined') module.exports = window.wlxTileVotes;
})();
