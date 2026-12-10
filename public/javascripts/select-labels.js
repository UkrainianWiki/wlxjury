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

  /** Each Tom Select's refresh of its control's validity (tomField), for refreshField. */
  var refreshers = new WeakMap();

  /**
    * The field a Tom Select hides (`ts.input`: the native select or input it keeps as the form's field) and the
    * control typed in (`ts.focus_node`) kept as one; tomLabel calls it for every Tom Select, labelled or not.
    * - A failed submit is reported at the control: the control carries the field's validity (setCustomValidity with
    *   the field's own message) and the field's `invalid` event is cancelled, so the browser focuses the control and
    *   shows the message there, in the form's order. Without it the browser focused the hidden field, whose arrow
    *   keys changed what is posted while the control showed nothing (Tom Select 2.6.2 keeps `required` on the field;
    *   orchidjs/tom-select#1099). The focus of that report doesn't open the list, as a native select's doesn't. A
    *   control out of the form's check (read only) never takes the report: the field keeps it.
    * - The control's error is the field's again after every write Tom Select makes to the field, a `change` of the
    *   field, a change of its `required` or `disabled`, and a form reset (Tom Select then follows the reset value).
    *   A value can't be watched: a script that sets the field's value fires `change` on it, and a script that
    *   writes it beside Tom Select (category-suggest.js) calls refreshField.
    * - The control is aria-invalid="false" while the field is invalid but not yet reported (Firefox exposes an
    *   untouched invalid field as invalid), "true" once reported, "false" again once valid; a server's "true" (the
    *   callers copy the field's) is left as it is.
    * - A change of the field by other means (keyboard, a script with a `change` event) is shown by the control; an
    *   option Tom Select lacks is added from the field (never a "Choose…" placeholder).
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
      if (field.tagName !== 'SELECT') {
        if (field.value === '') return [];
        return ts.settings.maxItems === 1 ? [field.value] : field.value.split(ts.settings.delimiter);
      }
      var options = Array.prototype.filter.call(field.options, function (o) { return o.selected; });
      var first = field.options[0];
      if (!field.multiple && options[0] === first && first.value === '' && (field.required || !ts.options[''])) {
        return [];
      }
      return options.map(function (o) { return o.value; })
        .filter(function (value) { return value !== '' || ts.options[''] !== undefined; });
    }

    /** The field's chosen option of `value`; null for an input, which has none. */
    function nativeOption(value) {
      if (field.tagName !== 'SELECT') return null;
      return Array.prototype.filter.call(field.options, function (o) { return o.selected && o.value === value; })[0] || null;
    }

    function sameItems(values) {
      var a = values.slice().sort();
      var b = ts.items.slice().sort();
      return a.length === b.length && a.every(function (v, i) { return v === b[i]; });
    }

    var onChange = function () {
      var values = chosen();
      if (!sameItems(values)) {
        values.forEach(function (value) {
          if (ts.options[value] !== undefined) return;
          // with its own option as Tom Select reads a select's ($option), so that Tom Select chooses that one
          // rather than adding a second option of the value to the field
          var own = nativeOption(value);
          var option = {};
          option[ts.settings.valueField] = value;
          option[ts.settings.labelField] = own ? own.text : value;
          if (own) option.$option = own;
          ts.addOption(option);
        });
        ts.setValue(values, true);
      }
      refresh();
    };
    var onFieldInvalid = function (event) {
      // reported at the control if it carried the field's error as the form was checked
      var carried = reports && node.willValidate && node.validity.customError;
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
    // a reset sets the field's value after its event: followed then
    var onReset = function () { setTimeout(onChange, 0); };
    var form = field.form;
    var watch = typeof MutationObserver === 'function' ? new MutationObserver(refresh) : null;

    if (reports && !field.validity.valid && !node.hasAttribute('aria-invalid')) {
      node.setAttribute('aria-invalid', 'false');
      marked = true;
    }
    refresh();
    refreshers.set(ts, refresh);
    ts.hook('after', 'updateOriginalInput', refresh);
    field.addEventListener('change', onChange);
    field.addEventListener('invalid', onFieldInvalid);
    if (reports) node.addEventListener('invalid', onNodeInvalid);
    if (form) form.addEventListener('reset', onReset);
    if (watch) watch.observe(field, { attributes: true, attributeFilter: ['required', 'disabled'] });
    ts.on('destroy', function () {
      field.removeEventListener('change', onChange);
      field.removeEventListener('invalid', onFieldInvalid);
      node.removeEventListener('invalid', onNodeInvalid);
      if (form) form.removeEventListener('reset', onReset);
      if (watch) watch.disconnect();
      refreshers.delete(ts);
    });
  }

  /** The control of `ts` carries its field's validity again: for a script that writes the field beside Tom Select. */
  function refreshField(ts) {
    var refresh = refreshers.get(ts);
    if (refresh) refresh();
  }

  window.wlxSelectLabels = { init: init, tomLabel: tomLabel, refreshField: refreshField };
  if (typeof module !== 'undefined') module.exports = window.wlxSelectLabels;
  else init(document);
})();
