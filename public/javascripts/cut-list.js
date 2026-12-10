// The round form's cut list, loaded in place (round/edit/topN; regional winners plan §10.4, decided
// 2026-11-26: no "Choose N" button, no page reload, no fallback without scripts):
// - the form is posted (fetch, its fields as the body, the Csrf-Token header from the
//   form's data-csrf-token, X-Requested-With so the server answers as to a script) to #top-n's data-cut-url
//   (RoundController.cutList), which answers with the cut box (round/edit/topNBox, an HTML fragment
//   rendered and translated by the server), put in #top-n-box (only a 2xx text/html answer);
// - when: as the form opens with a previous round chosen (editing, a re-apply, a form shown again),
//   unless the page came with the control (data-cut-loaded: a save that refused its cut); and, after
//   a short pause, when a field that ranks the files changes (RANKING_FIELDS: the previous rounds and
//   the filters of the rounds' files, the same fields the server's ranking reads). A form without a
//   previous round isn't posted while the box has no list to clear;
// - while loading, "Updating the cuts…" (data-cut-updating) in the polite live region #top-n-status;
//   then what the box says (its data-cut-announce: the number of cuts, or why there are none); focus is
//   never moved, except back to the same control when it was in the box being replaced;
// - only the latest request counts: an older one is aborted, and a response that arrives after a newer
//   request started is ignored (a sequence number), so a slow answer never overwrites a newer one;
// - a failure says so in the live region with the page's texts (signed out, an expired CSRF token, a
//   round whose filters can't change any more: the server's translated message; else a generic line),
//   never the response's raw text;
// - the cut's link to the previous round's rating view (#top-n-cut-link) follows the chosen cut (its
//   option's data-cut-href), hidden when none is chosen.
// - the cut's control (often hundreds of cuts) is a single-choice Tom Select (enhanceCut below), made
//   again for each box put in (the old one destroyed first): its list always opens below the field,
//   with its own height and scroll, and is searched by typing. A tall native popup opened upward
//   near the window's bottom, over the pointer, whose mouseup picked a cut at once (2026-12-02).
//   The native <select> stays the form's field (Tom Select keeps it in step and fires its change);
//   without Tom Select it is used as it is.
// - while the box says the form's errors keep the list from loading, any field's change reloads;
// - until the admin picks a cut, a refresh posts the cut the page held (its hidden top N and threshold,
//   or a refused save's control), so a held threshold or a legacy round's two cuts are held again
//   (preselected or explained), never turned into the count they took before; a cut picked while a
//   list loads is put back into the new list, or asked for again if the list doesn't have it;
// - while a list is loading, the form's submit buttons are disabled; a submit during the pause after a
//   change asks for the list at once if the form needs one; a submit while the list loads is held
//   ("Saving once the cuts are updated…") and sent with its button once the list is in or has failed,
//   never lost; the save checks the cut again anyway.
(function () {
  'use strict';

  /** The form fields whose change changes the ranking, by name (a multiple select's "[]" ignored). */
  var RANKING_FIELDS = ['previousRound', 'regions', 'source', 'excludeCategory', 'categoryCombine',
    'categoryClause', 'mediaType', 'minSize', 'minMpx', 'excludeRounds', 'excludeCoi', 'minJurors',
    'rejectionFilter', 'rejectedBy', 'rejectedMode', 'topBinaryOrder', 'monumentIds', 'specialNomination'];

  /** The pause after a choice (a select, a box) and after typing, before the list is asked for. */
  var CHANGE_DELAY = 150;
  var TYPING_DELAY = 500;

  /** The cut's own fields: its control, a held threshold, and what the round keeps. */
  var CUT_FIELDS = ['topImages', 'minAvgRate', 'cutKeep'];

  /** The cut's fields of the form as the page came, by name. */
  function heldFields(form) {
    var held = {};
    CUT_FIELDS.forEach(function (name) { held[name] = []; });
    new FormData(form).forEach(function (value, key) {
      if (CUT_FIELDS.indexOf(key) >= 0 && typeof value === 'string') held[key].push(value);
    });
    return held;
  }

  /** A field's name without its "[]" or "[0]". */
  function baseName(name) {
    return String(name || '').replace(/\[\d*\]$/, '');
  }

  /** Whether a change of `el` changes the ranking. */
  function ranks(el) {
    return !!el && RANKING_FIELDS.indexOf(baseName(el.name)) >= 0;
  }

  /** Whether `el` is typed into (its `input` events are the typing; selects and boxes have `change`). */
  function typed(el) {
    return el.tagName === 'TEXTAREA' || (el.tagName === 'INPUT' && !/^(checkbox|radio|hidden)$/i.test(el.type));
  }

  /** The form's fields as a URL-encoded body. */
  function body(form) {
    var params = new URLSearchParams();
    new FormData(form).forEach(function (value, key) {
      if (typeof value === 'string') params.append(key, value);
    });
    return params.toString();
  }

  /** Whether the body names a previous round. */
  function hasPrevious(encoded) {
    var found = false;
    new URLSearchParams(encoded).forEach(function (value, key) {
      if (baseName(key) === 'previousRound' && value.trim() !== '') found = true;
    });
    return found;
  }

  /** The cut's link follows the chosen cut: its option's data-cut-href, hidden without one. */
  function updateCutLink(doc) {
    var select = doc.getElementById('topImages');
    var link = doc.getElementById('top-n-cut-link');
    if (!select || !link || select.tagName !== 'SELECT') return;
    var option = select.options[select.selectedIndex];
    var href = option ? option.getAttribute('data-cut-href') : null;
    link.setAttribute('href', href || '#');
    link.hidden = !href;
  }

  /**
    * Makes the cut's control `select` a single-choice Tom Select (as the form's other enhanced
    * selects); returns it, or null (no Tom Select on the page, no select, or one already made):
    * - every cut listed (no limit), in the server's order, also while searching (the typed text
    *   matched in the option texts, "top 88 · score ≥ 8.0") at each key typed, so a pick or an
    *   Enter right after typing takes the cut typed and the list stays closed;
    * - "No top N" (an empty value) a choice like any other (allowEmptyOption), never Tom Select's
    *   placeholder; the control is never left without a choice: emptied (Backspace), it shows
    *   "No top N" again, which the native select then holds;
    * - a pick needed for a held threshold (the select `required`, its selected first option the
    *   "Choose…" placeholder, posting nothing as "No top N" does): that option is the control's
    *   placeholder, not one of its choices, as Tom Select keys its options by value and would drop
    *   "No top N"; the native select keeps it first and selected until a cut is chosen, so the
    *   browser's `required` still asks for one. A held N's placeholder posts the N: a choice;
    * - the native select's aria-describedby (its help, the refused save's errors), aria-invalid and
    *   required carried to the control typed in (its label names it: Tom Select points it there),
    *   its classes (is-invalid) to Tom Select's wrapper; the hidden native select named by the
    *   label's id (select-labels.js's tomLabel);
    * - Enter on the closed list opens it rather than sending the form (a native select's Enter
    *   never sends it); Enter on the open list picks the highlighted cut and closes it; arrows,
    *   Escape and typing are Tom Select's.
    */
  function enhanceCut(select) {
    var TomSelect = typeof window !== 'undefined' ? window.TomSelect : null;
    if (!TomSelect || !select || select.tagName !== 'SELECT' || select.multiple || select.tomselect) return null;
    var first = select.options[0];
    var placeholder = select.required && first && first.value === '' && first.selected ? first : null;
    if (placeholder) placeholder.remove();
    var settings = {
      allowEmptyOption: true,
      maxOptions: null,
      // the list closed by the pick itself (a single select also closes once full)
      closeAfterSelect: true,
      // searched as each key is typed, not after Tom Select's 300 ms pause (refreshThrottle): a search still
      // pending at a pick ran after it and opened the list again, over "Show this cut in the ratings"
      // (cut-picker.spec.js on CI, 2026-12-05), and an Enter within the pause picked the option
      // highlighted before the search, not the cut typed. A few hundred cuts are searched at once without it
      refreshThrottle: 0,
      sortField: [{ field: '$order' }, { field: '$score' }],
      onInitialize: function () {
        var node = this.focus_node;
        this.wrapper.classList.add('wlx-cut-select');
        ['aria-describedby', 'aria-invalid'].forEach(function (name) {
          var value = select.getAttribute(name);
          if (value) node.setAttribute(name, value);
        });
        if (select.required) node.setAttribute('aria-required', 'true');
      }
    };
    // the choice the native select shows (Tom Select would take every option marked selected)
    settings.items = placeholder ? [] : [select.value];
    if (placeholder) settings.placeholder = placeholder.textContent;
    var ts = new TomSelect(select, settings);
    if (placeholder) {
      select.insertBefore(placeholder, select.firstChild);
      placeholder.selected = true;
      ts.revertSettings.innerHTML = select.innerHTML;
    } else {
      ts.on('change', function () {
        if (!ts.items.length && ts.options['']) ts.addItem('', true);
      });
    }
    // after Tom Select's own keydown: an Enter that picked a cut on the open list (Tom Select closed it and
    // prevented the default) is left alone, not taken for an Enter on a closed list and opened again
    ts.focus_node.addEventListener('keydown', function (e) {
      if (e.key === 'Enter' && !e.defaultPrevented && !ts.isOpen && !e.isComposing) {
        e.preventDefault();
        ts.open();
      }
    });
    if (window.wlxSelectLabels) window.wlxSelectLabels.tomLabel(ts);
    return ts;
  }

  /**
    * The cut list of the page's form: loads it as described above. `opts.fetch` (window.fetch by
    * default) and the delays may be given for tests. Returns { load, schedule } or null without a
    * cut box to fill.
    */
  function create(doc, opts) {
    opts = opts || {};
    var wrap = doc.getElementById('top-n');
    var box = doc.getElementById('top-n-box');
    var status = doc.getElementById('top-n-status');
    var form = wrap && wrap.closest ? wrap.closest('form') : null;
    var url = wrap && wrap.getAttribute('data-cut-url');
    var fetchFn = opts.fetch || (typeof window !== 'undefined' && window.fetch ? window.fetch.bind(window) : null);
    if (!wrap || !box || !status || !form || !url || !fetchFn) return null;
    var changeDelay = opts.changeDelay != null ? opts.changeDelay : CHANGE_DELAY;
    var typingDelay = opts.typingDelay != null ? opts.typingDelay : TYPING_DELAY;
    var seq = 0;
    var controller = null;
    var timer = null;
    var lastBody = null;
    var loading = false;
    // the cut as the page held it (its hidden fields, or a refused save's control): posted again by an
    // automatic refresh until the admin picks a cut, so a held threshold or a legacy round's two cuts
    // are held again (preselected or explained), never turned into the count they took before
    var held = heldFields(form);
    var touched = false;
    // a cut picked while a list was loading: put back into the list that answer brings
    var pendingPick = null;
    // a save held while a list loads (its submit button, if any): sent once the list is in or failed
    var heldSubmit = null;

    function text(name) {
      return wrap.getAttribute('data-cut-' + name) || '';
    }

    function csrfToken() {
      var token = form.getAttribute('data-csrf-token');
      if (token) return token;
      var field = form.querySelector('input[name="csrfToken"]');
      return field ? field.value : '';
    }

    function say(message, failed) {
      status.textContent = message;
      status.classList.toggle('text-danger', !!failed);
    }

    /** The form's submit buttons, disabled while a list is loading (the cut shown is about to change);
      * only those this script disabled are enabled again. */
    function guardSave(on) {
      Array.prototype.forEach.call(form.querySelectorAll('button[type="submit"], input[type="submit"]'), function (b) {
        if (on && !b.disabled) {
          b.disabled = true;
          b.setAttribute('data-cut-busy', '');
        } else if (!on && b.hasAttribute('data-cut-busy')) {
          b.disabled = false;
          b.removeAttribute('data-cut-busy');
        }
      });
    }

    /** The form's body; until the admin picks a cut, with the cut the page held. */
    function requestBody(overrides) {
      var params = new URLSearchParams(body(form));
      var replace = overrides || (touched ? null : held);
      if (replace) {
        CUT_FIELDS.forEach(function (name) { params.delete(name); });
        CUT_FIELDS.forEach(function (name) {
          (replace[name] || []).forEach(function (value) { params.append(name, value); });
        });
      }
      return params.toString();
    }

    /** The cut chosen in the box now: its control's value and what the round keeps. */
    function currentPick() {
      var select = box.querySelector('select#topImages');
      var keep = box.querySelector('input[name="cutKeep"]:checked');
      return { topImages: select ? [select.value] : [], minAvgRate: [], cutKeep: keep ? [keep.value] : [] };
    }

    /** Puts a cut picked during the load into the new list, if it has it; true if it did. */
    function reapply(pick) {
      var select = box.querySelector('select#topImages');
      var value = pick.topImages[0];
      if (!select || value === undefined) return false;
      var found = Array.prototype.some.call(select.options, function (o) { return o.value === value; });
      if (!found) return false;
      select.value = value;
      var keepValue = pick.cutKeep[0];
      Array.prototype.forEach.call(box.querySelectorAll('input[name="cutKeep"]'), function (r) {
        if (keepValue !== undefined) r.checked = r.value === keepValue;
      });
      return true;
    }

    /** Copy the latest vote choices into the two existing selects without changing their selection. */
    function updateVoteChoices() {
      ['minJurors', 'rejectionFilter'].forEach(function (id) {
        var source = box.querySelector('template[data-vote-filter="' + id + '"]');
        var field = doc.getElementById(id);
        if (!source || !field || field.tagName !== 'SELECT' || !form.contains(field) || field.disabled) return;
        var selected = field.value;
        var oldOption = field.options[field.selectedIndex];
        var options = source.content.cloneNode(true);
        var held = options.querySelector('[data-vote-held]');
        if (held && held.value !== selected) held.remove();
        field.replaceChildren(options);
        // A change during the debounce can be newer than this response.
        if (selected && oldOption && !Array.prototype.some.call(field.options, function (opt) {
          return opt.value === selected;
        })) field.add(oldOption);
        field.value = selected;
      });
    }

    /** The box's cut control made a Tom Select (enhanceCut). */
    function enhanceBox() {
      return enhanceCut(box.querySelector('select#topImages'));
    }

    /** The box's Tom Select destroyed before the box is replaced: its page and label listeners go
      * with it. */
    function dropCutControl() {
      var old = box.querySelector('select#topImages');
      if (old && old.tomselect) old.tomselect.destroy();
    }

    /** Focus back on the control `id` named in the box before: Tom Select's without opening its
      * list (a native select's focus doesn't open it either). */
    function refocus(id) {
      var again = doc.getElementById(id);
      if (!again || !box.contains(again)) return;
      var select = box.querySelector('select#topImages');
      var ts = select && select.tomselect;
      if (!ts || (again !== select && again !== ts.focus_node)) {
        again.focus();
        return;
      }
      var openOnFocus = ts.settings.openOnFocus;
      ts.settings.openOnFocus = false;
      ts.focus_node.focus();
      ts.settings.openOnFocus = openOnFocus;
    }

    function render(html, sentBody) {
      var active = doc.activeElement;
      var focusId = active && active.id && box.contains(active) ? active.id : null;
      dropCutControl();
      box.innerHTML = html;
      updateVoteChoices();
      var pick = pendingPick;
      pendingPick = null;
      // a pick is put back into the native select before Tom Select reads it
      var kept = !pick || reapply(pick);
      enhanceBox();
      if (!kept) {
        // the new list doesn't have it: asked again with it, so the server explains (or refuses) it
        load(pick);
        return;
      }
      loading = false;
      box.removeAttribute('aria-busy');
      guardSave(false);
      var root = box.firstElementChild;
      say(root ? root.getAttribute('data-cut-announce') || '' : '', false);
      updateCutLink(doc);
      lastBody = sentBody;
      if (focusId) refocus(focusId);
      releaseSubmit();
    }

    /** Sends the save held while the list loaded, with the button that sent it: never lost, also after
      * a failure (the save checks the cut itself). */
    function releaseSubmit() {
      if (!heldSubmit) return;
      var submitter = heldSubmit.submitter;
      heldSubmit = null;
      if (submitter && (!form.contains(submitter) || submitter.disabled)) submitter = null;
      if (typeof form.requestSubmit === 'function') {
        if (submitter) form.requestSubmit(submitter);
        else form.requestSubmit();
      } else if (submitter) {
        submitter.click();
      } else {
        form.submit();
      }
    }

    function fail(httpStatus, json) {
      loading = false;
      pendingPick = null;
      box.removeAttribute('aria-busy');
      guardSave(false);
      lastBody = null; // the same form may be asked for again
      var message;
      if (httpStatus === 401) message = text('signed-out');
      else if (json && json.error === 'csrf') message = text('csrf');
      else if (httpStatus === 409 && json && typeof json.message === 'string') message = json.message;
      else message = text('failed');
      say(message, true);
      releaseSubmit();
    }

    /** Asks for the list of the form as it is now (the cut's fields from `overrides`, if given); the
      * answer to an older request is dropped. */
    function load(overrides) {
      if (timer) {
        clearTimeout(timer);
        timer = null;
      }
      var encoded = requestBody(overrides);
      lastBody = encoded;
      seq += 1;
      var mine = seq;
      if (controller) controller.abort();
      controller = typeof AbortController !== 'undefined' ? new AbortController() : null;
      loading = true;
      guardSave(true);
      say(text('updating'), false);
      box.setAttribute('aria-busy', 'true');
      var init = {
        method: 'POST',
        body: encoded,
        credentials: 'same-origin',
        headers: {
          'Content-Type': 'application/x-www-form-urlencoded;charset=UTF-8',
          'Csrf-Token': csrfToken(),
          'X-Requested-With': 'XMLHttpRequest',
          Accept: 'text/html'
        }
      };
      if (controller) init.signal = controller.signal;
      var request;
      try {
        request = Promise.resolve(fetchFn(url, init));
      } catch (e) {
        request = Promise.reject(e);
      }
      return request
        .then(function (response) {
          if (mine !== seq) return null;
          var type = (response.headers && response.headers.get && response.headers.get('Content-Type')) || '';
          if (response.ok && /^text\/html/i.test(type)) {
            return response.text().then(function (html) { if (mine === seq) render(html, encoded); });
          }
          return response.json().catch(function () { return {}; })
            .then(function (json) { if (mine === seq) fail(response.status, json); });
        })
        .catch(function (e) {
          if (mine !== seq || (e && e.name === 'AbortError')) return;
          fail(0, null);
        });
    }

    /** Whether the box has nothing to clear: no list, no error or explanation (its announcement is
      * empty), and no failure said. */
    function plainBox() {
      var root = box.firstElementChild;
      return !box.querySelector('select#topImages') && !(root && root.getAttribute('data-cut-announce')) &&
        !status.classList.contains('text-danger');
    }

    /** Whether the form needs a new list: not as last asked for, and a previous round chosen or something
      * in the box to clear. */
    function needsLoad() {
      var encoded = requestBody();
      return encoded !== lastBody && (hasPrevious(encoded) || !plainBox());
    }

    /** Loads after `delay`, once the changes stop, if the form needs a new list. Save stays enabled
      * during the pause: a field left by a click on Save changes as the click starts. */
    function schedule(delay) {
      if (timer) clearTimeout(timer);
      timer = setTimeout(function () {
        timer = null;
        if (needsLoad()) load();
      }, delay);
    }

    /** While the box says the form's errors keep the list from loading, any field outside it counts. */
    function formInvalid() {
      return !!box.querySelector('#top-n-form-invalid');
    }

    form.addEventListener('change', function (e) {
      var t = e.target;
      if (t && box.contains(t)) {
        if (t.id === 'topImages') updateCutLink(doc);
        if (t.id === 'topImages' || t.name === 'cutKeep') {
          touched = true;
          if (loading) pendingPick = currentPick();
        }
        return;
      }
      if (ranks(t) || formInvalid()) schedule(changeDelay);
    });
    form.addEventListener('input', function (e) {
      var t = e.target;
      if (t && box.contains(t)) return;
      if ((ranks(t) || formInvalid()) && typed(t)) schedule(typingDelay);
    });
    // a save during a pause: the list asked for now if the form needs one (else the save goes); a save
    // while the list is loading: held, saying "Saving once the cuts are updated…", and sent with its
    // button once the list is in or has failed (never lost). The save itself checks the cut again
    form.addEventListener('submit', function (e) {
      if (timer) {
        clearTimeout(timer);
        timer = null;
        if (needsLoad()) load();
      }
      if (!loading) return;
      e.preventDefault();
      e.stopImmediatePropagation();
      heldSubmit = { submitter: e.submitter || null };
      say(text('saving'), false);
    }, true);

    // a page restored from the back/forward cache: no load of it is running, so its Save is never left
    // disabled (the list it shows is the one it had)
    var view = doc.defaultView;
    if (view) {
      view.addEventListener('pageshow', function (e) {
        if (!e.persisted) return;
        if (timer) clearTimeout(timer);
        timer = null;
        loading = false;
        heldSubmit = null;
        box.removeAttribute('aria-busy');
        guardSave(false);
      });
    }

    updateCutLink(doc);
    updateVoteChoices();
    enhanceBox();
    if (!wrap.hasAttribute('data-cut-loaded') && hasPrevious(body(form))) load();
    else lastBody = requestBody();

    return { load: load, schedule: schedule };
  }

  if (typeof module !== 'undefined') {
    module.exports = { create: create, ranks: ranks, baseName: baseName, hasPrevious: hasPrevious,
      updateCutLink: updateCutLink, enhanceCut: enhanceCut, RANKING_FIELDS: RANKING_FIELDS };
  } else if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', function () { create(document); });
  } else {
    create(document);
  }
})();
