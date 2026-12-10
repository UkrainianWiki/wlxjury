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
    tomField(ts);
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

  /**
    * The field a Tom Select hides (`ts.input`: the native select or input it keeps as the form's field) and the
    * control typed in (`ts.focus_node`) kept as one; tomLabel calls it for every Tom Select, labelled or not.
    * - A failed submit is reported at the control: the control carries the field's validity (setCustomValidity with
    *   the field's own message) and the field's `invalid` event is cancelled, so the browser focuses the control and
    *   shows the message there, in the form's order. Without it the browser focused the hidden field, whose arrow
    *   keys changed what is posted while the control showed nothing (Tom Select 2.6.2 keeps `required` on the field;
    *   orchidjs/tom-select#1099). The focus of that report doesn't open the list, as a native select's doesn't.
    * - The control is aria-invalid="false" while the field is invalid but not yet reported (Firefox exposes an
    *   untouched invalid field as invalid), "true" once reported, "false" again once valid; a server's "true" (the
    *   callers copy the field's) is left as it is.
    * - A change of the field by other means (keyboard, a script with a `change` event) is shown by the control.
    * A valid field is left as it was. A control that isn't a form field (no typed input) keeps the field's report.
    */
  function tomField(ts) {
    var field = ts.input;
    var node = ts.focus_node;
    if (!field || !node) return;
    var reports = typeof node.setCustomValidity === 'function' && !!field.validity;
    // aria-invalid on the control set here (not the server's)
    var marked = false;

    function refresh() {
      if (!reports) return;
      var message = field.validity.valid ? '' : field.validationMessage;
      node.setCustomValidity(message);
      if (marked && !message) node.setAttribute('aria-invalid', 'false');
    }

    /** The field's chosen values as Tom Select keeps them: a "Choose…" placeholder chosen is none. */
    function chosen() {
      var options = Array.prototype.filter.call(field.options, function (o) { return o.selected; });
      var first = field.options[0];
      if (!field.multiple && options[0] === first && first.value === '' && (field.required || !ts.options[''])) {
        return [];
      }
      return options.map(function (o) { return o.value; })
        .filter(function (value) { return value !== '' || ts.options[''] !== undefined; });
    }

    function sameItems(values) {
      var a = values.slice().sort();
      var b = ts.items.slice().sort();
      return a.length === b.length && a.every(function (v, i) { return v === b[i]; });
    }

    var onChange = function () {
      if (field.tagName !== 'SELECT') {
        if (ts.getValue() !== field.value) ts.sync();
      } else {
        var values = chosen();
        if (!sameItems(values)) {
          var known = values.every(function (value) { return ts.options[value] !== undefined; });
          if (known) ts.setValue(values, true);
          else ts.sync();
        }
      }
      refresh();
    };
    var onFieldInvalid = function (event) {
      // reported at the control if it carried the field's error as the form was checked
      var carried = reports && node.validity.customError;
      refresh();
      if (carried) event.preventDefault();
    };
    var onNodeInvalid = function () {
      if (marked || !node.hasAttribute('aria-invalid')) {
        node.setAttribute('aria-invalid', 'true');
        marked = true;
      }
      var openOnFocus = ts.settings.openOnFocus;
      if (openOnFocus) {
        ts.settings.openOnFocus = false;
        setTimeout(function () { ts.settings.openOnFocus = openOnFocus; }, 0);
      }
    };

    if (reports && !field.validity.valid && !node.hasAttribute('aria-invalid')) {
      node.setAttribute('aria-invalid', 'false');
      marked = true;
    }
    refresh();
    ts.hook('after', 'updateOriginalInput', refresh);
    field.addEventListener('change', onChange);
    field.addEventListener('invalid', onFieldInvalid);
    if (reports) node.addEventListener('invalid', onNodeInvalid);
    ts.on('destroy', function () {
      field.removeEventListener('change', onChange);
      field.removeEventListener('invalid', onFieldInvalid);
      node.removeEventListener('invalid', onNodeInvalid);
    });
  }

  window.wlxSelectLabels = { init: init, tomLabel: tomLabel };
  if (typeof module !== 'undefined') module.exports = window.wlxSelectLabels;
  else init(document);
})();
