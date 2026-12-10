// Labels focus select controls without opening their picker. A Tom Select's label (tomLabel, called by
// select-search.js, multi-select.js, category-suggest.js and cut-list.js) also keeps naming the field Tom Select
// hides (nameHidden).
(function () {
  'use strict';

  function init(doc) {
    doc.addEventListener('click', function (event) {
      var label = event.target.closest('label');
      var field = label && label.control;
      if (field && field.tagName === 'SELECT' && !field.multiple) {
        event.preventDefault();
        field.focus();
      }
    });
  }

  /**
    * The field Tom Select hides (the native select or input it keeps as the form's field, out of the tab order
    * but still in the accessibility tree) keeps its label's name: Tom Select points the label's `for` at its own
    * control, so the field is named by the label's id (aria-labelledby), as the control is; without it a screen
    * reader meets an unnamed second combo box (axe's select-name and label, critical). A field named otherwise
    * (aria-labelledby, aria-label) keeps its name; the field is given back as it was when Tom Select goes.
    */
  function nameHidden(ts, labelId) {
    var field = ts.input;
    if (!field || field.hasAttribute('aria-labelledby') || field.hasAttribute('aria-label')) return;
    field.setAttribute('aria-labelledby', labelId);
    ts.on('destroy', function () { field.removeAttribute('aria-labelledby'); });
  }

  function tomLabel(ts) {
    var label = document.getElementById(ts.focus_node.getAttribute('aria-labelledby'));
    if (!label) return;
    nameHidden(ts, label.id);
    var mouseDown = function (event) {
      event.preventDefault();
      if (ts.isOpen) event.stopPropagation();
    };
    var click = function (event) {
      event.preventDefault();
      event.stopImmediatePropagation();
      if (!ts.isDisabled && !ts.isReadOnly) {
        var openOnFocus = ts.settings.openOnFocus;
        ts.settings.openOnFocus = false;
        ts.focus_node.focus();
        ts.settings.openOnFocus = openOnFocus;
      }
    };
    label.addEventListener('mousedown', mouseDown);
    label.addEventListener('click', click, true);
    ts.on('destroy', function () {
      label.removeEventListener('mousedown', mouseDown);
      label.removeEventListener('click', click, true);
    });
  }

  window.wlxSelectLabels = { init: init, tomLabel: tomLabel };
  if (typeof module !== 'undefined') module.exports = window.wlxSelectLabels;
  else init(document);
})();
