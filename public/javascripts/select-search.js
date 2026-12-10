// Searchable single selects: each select[data-select-search] (the contest files page's timezone, of
// over 600 options; Jurors and voting's "Juror to add"; the series page's "Add a series admin"
// account; the source contest of "Add people from another of your contests": lists too long for
// Chrome's native list, which opened upward over the field and picked an option with the release of
// the click that opened it) becomes a single-choice Tom Select once the page is parsed, searched by typing
// any part of an option's text (a city, an offset "+02", an abbreviation "EEST" in
// "Europe/Kyiv (UTC+02:00, EET/EEST)"). The native <select> stays the form's field: Tom Select keeps
// it in step and fires its change; without scripts or Tom Select it is used as it is.
// - every option listed (no limit), in the page's order, also while searching; the list opens below
//   the field, as wide as it (Tom Select's own list in its wrapper, no dropdownParent), with its own
//   height and scroll (Tom Select's CSS);
// - a first option with an empty value ("Choose a timezone") is the control's placeholder, not a
//   choice, and stays the native select's first option, so its `required` still asks for one;
// - once chosen, the control is never emptied (Backspace keeps the choice), as a native select;
// - the select's aria-describedby (its help, the refused save's errors), aria-invalid and required
//   carried to the control typed in (its label names it: Tom Select points it there); its classes
//   (is-invalid, wlx-field-narrow, wlx-field-fixed) are Tom Select's wrapper's too;
// - the native select, hidden by Tom Select and out of the tab order, keeps its name: the label's
//   `for` now points at the control, so the select is named by the label's id (aria-labelledby; an
//   unnamed select is axe's select-name, critical), and given back as it was when Tom Select goes
//   (select-labels.js's tomLabel, as for the form's other Tom Selects);
// - Enter on the closed list opens it rather than sending the form (a native select's Enter never
//   sends it); arrows, Escape and typing are Tom Select's;
// - the attribute's value is the page's texts, JSON (views.JsTexts.selectSearch): { noResults }.
(function () {
  'use strict';

  /** The texts in `select`'s data-select-search; {} if there are none or they aren't JSON. */
  function textsOf(select) {
    try {
      var texts = JSON.parse(select.getAttribute('data-select-search') || '{}');
      return texts && typeof texts === 'object' ? texts : {};
    } catch (e) {
      return {};
    }
  }

  /**
    * Makes `select` a searchable single-choice Tom Select; returns it, or null (no Tom Select on the
    * page, not a single select, or one already made). `texts`: { noResults }.
    */
  function selectSearch(select, texts) {
    var TomSelect = typeof window !== 'undefined' ? window.TomSelect : null;
    if (!TomSelect || !select || select.tagName !== 'SELECT' || select.multiple || select.tomselect) return null;
    texts = texts || {};
    var ts = new TomSelect(select, {
      maxOptions: null,
      sortField: [{ field: '$order' }, { field: '$score' }],
      onDelete: function () { return false; },
      render: {
        no_results: function (data, escape) {
          return texts.noResults ? '<div class="no-results">' + escape(texts.noResults) + '</div>' : null;
        }
      },
      onInitialize: function () {
        var node = this.focus_node;
        this.wrapper.classList.add('wlx-select-search');
        ['aria-describedby', 'aria-invalid'].forEach(function (name) {
          var value = select.getAttribute(name);
          if (value) node.setAttribute(name, value);
        });
        if (select.required) node.setAttribute('aria-required', 'true');
      }
    });
    ts.focus_node.addEventListener('keydown', function (e) {
      if (e.key === 'Enter' && !ts.isOpen && !e.isComposing) {
        e.preventDefault();
        ts.open();
      }
    });
    if (window.wlxSelectLabels) window.wlxSelectLabels.tomLabel(ts);
    return ts;
  }

  /** Starts each `select[data-select-search]` in `doc`; returns their Tom Selects. */
  function initAll(doc) {
    var started = [];
    Array.prototype.forEach.call(doc.querySelectorAll('select[data-select-search]'), function (select) {
      var ts = selectSearch(select, textsOf(select));
      if (ts) started.push(ts);
    });
    return started;
  }

  if (typeof module !== 'undefined') {
    module.exports = { selectSearch: selectSearch, initAll: initAll, textsOf: textsOf };
  } else if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', function () { initAll(document); });
  } else {
    initAll(document);
  }
})();
