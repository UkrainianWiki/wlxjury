(function () {
  'use strict';

  var prefix = 'wlxjury:round-draft:';
  var keyPattern = /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/;
  // The editable controls only. In particular, no request tokens, hidden flags or context ids.
  var editable = [
    'name', 'trackLabel', 'directions', 'coordinatorNote', 'deadline', 'sourceMode', 'sourceFileList', 'previousRound', 'excludeRounds', 'minJurors', 'rejectionFilter',
    'topBinaryOrder', 'mediaType', 'categoryCombine', 'source', 'excludeCategory', 'regions',
    'monumentIds', 'minMpx', 'minSize', 'specialNomination', 'excludeCoi', 'fileList', 'jurors',
    'distribution', 'voteType', 'maxRate', 'averageRule', 'worstMark', 'criteria', 'newImages', 'topUpWaiting',
    // R6a: "Also add these files to the contest's files" beside File list and Add extra files, and the CSV
    // file: choosing one marks the form changed, but a file can't be restored (only its name is kept, and
    // the restored form shows its data-round-draft-file-again hint: choose the file again)
    'listToContest', 'extrasToContest', 'sourceFile',
    // R6b's box beside Commons category; and V123's "Yes, add them" under each box: its tick warns, but is never
    // restored (neverRestored): a restored draft asks for the confirmation again
    'categoryToContest', 'listToContestConfirmed', 'categoryToContestConfirmed', 'extrasToContestConfirmed',
    // R3a: the upload period (no rule, the contest's dates, or custom days) and, after a refused top N,
    // "Save anyway": its tick warns, but is never restored (neverRestored): it is shown only on a refused
    // page, which echoes it itself, and a later page must not carry the override over unasked
    'uploadRule', 'uploadFirstDay', 'uploadLastDay', 'uploadSaveAnyway'
  ];
  // Fields not sent while disabled (round-form.js disables the highest rate for a vote type other than
  // Rating): no change of theirs counts then, so going back from Rating drops a value typed there.
  var ignoredWhileDisabled = ['maxRate'];
  var neverRestored = ['uploadSaveAnyway', 'listToContestConfirmed', 'categoryToContestConfirmed', 'extrasToContestConfirmed'];
  var cutFields = ['topImages', 'minAvgRate', 'cutKeep', 'cutHeldRate'];
  // A form's Reset form, which reloads the page: its other forms (data-round-draft-home) keep their drafts through it
  var stayEvent = 'wlx-round-draft-stay';

  function nameOf(field) {
    return (field.name || '').replace(/\[\d*\]$/, '');
  }

  function controls(form) {
    var groups = Object.create(null);
    Array.from(form.elements).forEach(function (el) {
      var name = nameOf(el);
      if (!editable.includes(name) || el.disabled || el.readOnly || el.type === 'hidden') return;
      if (!groups[name]) groups[name] = [];
      groups[name].push(el);
    });
    return groups;
  }

  function valuesOf(fields) {
    var first = fields[0];
    if (first.type === 'file')
      return fields.flatMap(function (el) { return Array.from(el.files || [], function (f) { return f.name; }); });
    if (first.type === 'radio' || first.type === 'checkbox')
      return fields.filter(function (el) { return el.checked; }).map(function (el) { return el.value; });
    if (first.multiple)
      return Array.from(first.selectedOptions, function (opt) { return opt.value; });
    return fields.map(function (el) { return el.value; });
  }

  function restoreFields(fields, values) {
    // A saved choice whose radio is now disabled or gone (the contest's upload period removed, say) is not
    // restored: the group keeps the page's choice rather than none.
    if (fields[0].type === 'radio' && values.length &&
        !fields.some(function (el) { return values.includes(el.value); })) return;
    fields.forEach(function (el, i) {
      // a browser never lets a page choose a file: the draft keeps its name only
      if (el.type === 'file') return;
      if (el.type === 'radio' || el.type === 'checkbox') {
        var was = el.checked;
        el.checked = values.includes(el.value);
        // a restored box tells the page's other scripts, as a click would (the "Also add these files to the contest's
        // files" confirmation, to-contest-confirm.js); the draft's own listener is added only after the restore
        if (el.type === 'checkbox' && el.checked !== was) {
          el.dispatchEvent(new el.ownerDocument.defaultView.Event('change', { bubbles: true }));
        }
      } else if (el.multiple) {
        Array.from(el.options).forEach(function (opt) { opt.selected = values.includes(opt.value); });
      } else if (i < values.length) {
        var value = values[i];
        if (el.tagName === 'SELECT' && !Array.from(el.options).some(function (opt) { return opt.value === value; })) {
          // These choices are populated by the preview. It will supply their labels or mark a held value.
          var pending = (el.name === 'minJurors' && /^[1-9]\d*$/.test(value)) ||
            (el.name === 'rejectionFilter' && /^(exclude|only):[1-9]\d*$/.test(value));
          if (!pending) return;
          var option = el.ownerDocument.createElement('option');
          option.value = value;
          option.textContent = value;
          el.add(option);
        }
        el.value = value;
      }
    });
  }

  /** A cut starts as hidden fields and is redrawn by the preview. Read what that preview will post. */
  function cutValues(form) {
    var data = new form.ownerDocument.defaultView.FormData(form);
    var values = cutFields.map(function (name) { return data.get(name) || ''; });
    values[2] = values[0] ? values[2] || 'top' : '';
    return values;
  }

  function restoreCut(box, values) {
    cutFields.forEach(function (name, i) {
      box.querySelectorAll('[name="' + name + '"]').forEach(function (field) { field.remove(); });
      if (!values[i]) return;
      var field = box.ownerDocument.createElement('input');
      field.type = 'hidden';
      field.name = name;
      field.value = values[i];
      box.appendChild(field);
    });
  }

  function stringArray(value) {
    return Array.isArray(value) && value.every(function (part) { return typeof part === 'string'; });
  }

  function read(win, key) {
    try {
      var record = JSON.parse(win.sessionStorage.getItem(prefix + key));
      return record && record.version === 1 && record.changes ? record.changes : null;
    } catch (e) {
      return null;
    }
  }

  function write(win, key, changes) {
    try {
      if (changes && Object.keys(changes).length)
        win.sessionStorage.setItem(prefix + key, JSON.stringify({ version: 1, changes: changes }));
      else win.sessionStorage.removeItem(prefix + key);
      return true;
    } catch (e) {
      // A tab without storage can still warn about its unsaved edits.
      return false;
    }
  }

  function init(doc) {
    var win = doc.defaultView;
    var receipt = doc.querySelector('[data-round-draft-saved]');
    if (receipt && keyPattern.test(receipt.dataset.roundDraftSaved))
      write(win, receipt.dataset.roundDraftSaved, null);
    // Every form that names its own key, each guarded with a draft of its own: the round form; the texts' form of
    // "Jurors and voting" (controllers.RoundFormDraft.textsKey); each section's form of File rules of a round given out
    // (controllers.RoundFormDraft.sectionKey).
    Array.from(doc.querySelectorAll('form[data-round-draft-key]')).forEach(function (form) { guard(doc, form); });
  }

  function guard(doc, form) {
    var win = doc.defaultView;
    var key = form.getAttribute('data-round-draft-key');
    if (!key || !keyPattern.test(key)) return;

    var groups = controls(form);
    var cutBox = form.querySelector('#top-n #top-n-box');
    var original = Object.create(null);
    var changes = Object.create(null);
    // The file names a restored draft had, per file input, until a file is chosen again
    var fileWanted = Object.create(null);
    var refused = !!form.querySelector('#round-form-errors, [data-round-draft-refused]');
    var reset = form.querySelector('#round-form-reset, [data-round-draft-reset]');
    // A form whose page the admin leaves and comes back to (Pause/Resume and the previews of "Jurors and voting")
    // keeps its draft past the browser's question; the round form drops it (pagehide, below). Its value names the
    // element whose forms all come back to this page (`home`: no question for them, below). A form of several on a page
    // whose other forms come back to it (File rules' sections of a round given out) names that element by
    // data-round-draft-home: no question and the draft kept for them, while any other way off the page asks and drops it,
    // as the round form's.
    var keep = form.hasAttribute('data-round-draft-keep');
    var home = doc.getElementById((keep ? form.getAttribute('data-round-draft-keep') : form.getAttribute('data-round-draft-home')) || '');
    var prior = read(win, key);
    var warning = false;
    var skipUnload = false;
    var savedLocally = false;
    var submitted = false;
    var discarded = false;
    // a form of the page (`home`) is sent: this page comes back, this form's draft with it (not dropped at pagehide,
    // whatever the question's skip, which the browser's beforeunload consumes first)
    var staying = false;

    Object.keys(groups).forEach(function (name) { original[name] = valuesOf(groups[name]); });
    if (cutBox) original.cut = cutValues(form);

    function collect(name) {
      if (ignoredWhileDisabled.includes(name) && groups[name].every(function (el) { return el.disabled; })) {
        delete changes[name];
        return;
      }
      var before = original[name];
      var after = name === 'cut' ? cutValues(form) : valuesOf(groups[name]);
      // A file the draft had stays in it, with its hint, until one is chosen again (or Reset or Cancel).
      if (fileWanted[name]) {
        if (after.length) delete fileWanted[name];
        else after = fileWanted[name];
      }
      if (before.length === after.length && before.every(function (part, i) { return part === after[i]; }))
        delete changes[name];
      else changes[name] = { before: before, after: after };
    }

    /** A file input's "choose the file again" hint: shown, and describing the input, after a draft had a file. */
    function fileAgain(name, show) {
      var hint = form.querySelector('[data-round-draft-file-again="' + name + '"]');
      if (!hint || !hint.id) return;
      hint.hidden = !show;
      groups[name].forEach(function (el) {
        var ids = (el.getAttribute('aria-describedby') || '').split(/\s+/)
          .filter(function (id) { return id && id !== hint.id; });
        if (show) ids.push(hint.id);
        if (ids.length) el.setAttribute('aria-describedby', ids.join(' '));
        else el.removeAttribute('aria-describedby');
      });
    }

    function isFile(name) {
      return name !== 'cut' && groups[name][0].type === 'file';
    }

    function beforeUnload(event) {
      if (skipUnload) {
        skipUnload = false;
        return;
      }
      event.preventDefault();
      event.returnValue = true;
    }

    function updateWarning() {
      var dirty = Object.keys(changes).length > 0;
      if (reset) reset.disabled = discarded || (!dirty && !refused);
      if (dirty === warning) return;
      warning = dirty;
      if (warning) win.addEventListener('beforeunload', beforeUnload);
      else win.removeEventListener('beforeunload', beforeUnload);
    }

    function persist() {
      savedLocally = write(win, key, changes);
      updateWarning();
    }

    function discard() {
      discarded = true;
      changes = Object.create(null);
      fileWanted = Object.create(null);
      persist();
    }

    if (prior) {
      Object.keys(prior).forEach(function (name) {
        var entry = prior[name];
        if (!original[name] || !entry || !stringArray(entry.before) || !stringArray(entry.after)) return;
        if (refused) {
          // The server has echoed the posted values. Keep its corrections and errors on that page.
          original[name] = entry.before;
        } else if (name === 'cut') restoreCut(cutBox, entry.after);
        else if (neverRestored.includes(name)) return;
        else if (isFile(name)) {
          // A browser never lets a page choose a file, so the draft can't bring one back: say so instead.
          if (entry.after.length) {
            fileWanted[name] = entry.after;
            fileAgain(name, true);
          }
        } else restoreFields(groups[name], entry.after);
        collect(name);
      });
      if (!refused && Object.keys(changes).length) {
        form.setAttribute('data-round-draft-restored', '');
        var notice = form.querySelector('#round-draft-restored, [data-round-draft-notice]');
        if (notice) notice.hidden = false;
      }
      persist();
    }

    // Until the admin touches the form (a pointer, a key, or a change of their own in it), a change a script announces
    // (the cut list loaded in place, a Tom Select starting, a suggestion's field normalised) is the page settling, not
    // an edit: the field's value as it now stands becomes its original, so an untouched form never asks before leaving
    // (the maintainer, 2026-12-02). After that, a script's change counts as the admin's (a source left clears its category).
    var touched = false;
    // any pointer or key in the form (no script of the page makes these)
    function touch() { touched = true; }
    form.addEventListener('pointerdown', touch, true);
    form.addEventListener('keydown', touch, true);

    function changed(event) {
      var name = nameOf(event.target);
      if (cutFields.includes(name)) name = 'cut';
      if (!original[name]) return;
      if (event.isTrusted) touched = true;
      else if (!touched) {
        original[name] = name === 'cut' ? cutValues(form) : valuesOf(groups[name]);
        return;
      }
      skipUnload = false;
      staying = false;
      collect(name);
      if (isFile(name) && valuesOf(groups[name]).length) fileAgain(name, false);
      // Changing the jurors can change the distribution select at the same time.
      if (name === 'jurors' && original.distribution) collect('distribution');
      // Changing the vote type can disable or enable the highest rate.
      if (name === 'voteType' && original.maxRate) collect('maxRate');
      persist();
    }
    form.addEventListener('input', changed);
    form.addEventListener('change', changed);

    // At document level, after the form's preview hold and confirmation handlers.
    doc.addEventListener('submit', function (event) {
      if (event.target !== form || event.defaultPrevented || !warning) return;
      submitted = true;
      skipUnload = true;
    });

    // Where the draft is kept, the page's own way out and back needs no question: a form inside `home` (a preview,
    // a confirm, Pause/Resume), or a link to this page's own address (another preview, Cancel), opens this page again
    // with the typed text restored, so "changes may not be saved" would be untrue (part 2's fix wave). A link
    // elsewhere, a reload, Back, closing the tab and a form outside `home` (sign-out) still ask. On the window, after
    // the document's handlers (submit-once.js, preview-confirm.js): a submit one of them cancelled leaves nothing.
    // The draft is stored again first, and the question skipped only if that worked: a sign-out the admin didn't
    // follow ("Stay") has removed it (sign-out-drafts.js), and a tab whose storage refuses it keeps the question.
    if (home) {
      win.addEventListener('submit', function (event) {
        if (event.defaultPrevented || event.target === form || !home.contains(event.target) || !warning) return;
        if (!write(win, key, changes)) return;
        skipUnload = true;
        staying = true;
      });
      // another form's Reset form of the page (it reloads this page, with this form's draft restored)
      win.addEventListener(stayEvent, function () {
        if (!warning || !write(win, key, changes)) return;
        skipUnload = true;
        staying = true;
      });
    }
    if (keep) {
      win.addEventListener('click', function (event) {
        if (event.defaultPrevented || event.button !== 0 || event.ctrlKey || event.metaKey || event.shiftKey || event.altKey) return;
        var link = event.target.closest && event.target.closest('a[href]');
        if (!link || !warning || (link.target && link.target !== '_self') || link.hasAttribute('download')) return;
        var to = new win.URL(link.href, win.location.href);
        var here = win.location;
        // the same page with only another #fragment is no navigation: no question to skip
        if (to.origin !== here.origin || to.pathname !== here.pathname ||
            (to.search === here.search && to.hash !== '')) return;
        if (!write(win, key, changes)) return;
        skipUnload = true;
      });
    }

    var cancel = form.querySelector('#round-form-cancel');
    if (cancel) cancel.addEventListener('click', function (event) {
      if (event.defaultPrevented || event.button !== 0 || event.ctrlKey || event.metaKey || event.shiftKey || event.altKey) return;
      discard();
    });

    if (reset) {
      updateWarning();
      reset.hidden = false;
      reset.addEventListener('click', function () {
        if (!win.confirm(reset.getAttribute('data-reset-confirm'))) return;
        discard();
        // the page's other forms keep their drafts through the reload (`home`, above)
        if (home) win.dispatchEvent(new win.CustomEvent(stayEvent));
        // Fetch the starting values and rebuild the controls, also after a refused POST.
        win.location.replace(reset.getAttribute('data-reset-url'));
      });
    }

    // Leaving with unsaved edits, past the browser's "Leave site?" (a reload, a link, the address bar): the admin chose
    // to leave them, so the stored draft goes too, as the question says (the maintainer, 2026-12-02: the edits came back
    // after "Leave"), and the form opened again starts from its saved values. Not for a save under way (its receipt
    // clears the draft). A page the browser keeps in its back/forward cache still has the edits in its fields: coming
    // back to it with Back saves them as the draft again (pageshow, below). Not for a form that keeps its draft.
    win.addEventListener('pagehide', function () {
      if (keep || submitted || skipUnload || staying || !warning) return;
      write(win, key, null);
    });

    win.addEventListener('pageshow', function (event) {
      if (!event.persisted) return;
      skipUnload = false;
      staying = false;
      var resolves = form.hasAttribute('data-resolve-url');
      if (discarded || (submitted && savedLocally && !read(win, key))) {
        changes = Object.create(null);
        updateWarning();
        // The token handler reloads the canonical GET itself when this form has one to resolve.
        if (!resolves) win.location.reload();
      } else if (resolves && savedLocally) {
        skipUnload = true;
      } else if (!submitted && Object.keys(changes).length) {
        // back from the cache after leaving with edits (pagehide dropped the stored draft): the fields still have them
        persist();
      }
    });
  }

  if (typeof module !== 'undefined') {
    module.exports = { init: init };
  } else if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', function () { init(document); });
  } else {
    init(document);
  }
})();
