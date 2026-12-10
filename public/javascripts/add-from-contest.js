// "Add people from another of your contests" (addFromContest.scala.html): "Tick all shown" ticks
// every person the list shows that can be ticked (not those disabled: members of the contest
// already, or invited into it; nor those whose role here is "No role", an add that gives them
// nothing, until a role is chosen for them), and unticks every box, those ticked by hand with No
// role too. It follows the boxes: ticked when all it ticks are, mixed when some box is ticked
// (one with No role included), unticked when none is; disabled while it has nothing to tick.
// While some person shown has No role here, the hint under it (#add-from-all-help) says why they
// are left out, and describes the box. Without scripts the box stays hidden and each person is
// ticked by hand. A row whose role here is Admin is bold, as the page draws it, also when its
// select changes.
(function () {
  'use strict';

  /** The row's role here: its select's value, if it has one. */
  function roleOf(box) {
    var row = box.closest ? box.closest('tr') : null;
    var select = row ? row.querySelector('select.add-from-role') : null;
    return select ? select.value : null;
  }

  /** The people's boxes that can be ticked at all (not disabled). */
  function enabled(root) {
    return Array.prototype.slice.call(root.querySelectorAll('input.add-from-pick')).filter(function (b) {
      return !b.disabled;
    });
  }

  /** The boxes that "Tick all shown" ticks: those that can be ticked, with a role here other than
   * "No role". */
  function picks(root) {
    return enabled(root).filter(function (b) { return roleOf(b) !== 'no'; });
  }

  /** "Tick all shown" as the boxes are; the box shown while anyone can be ticked, disabled while
   * nobody it ticks is shown; the No role hint shown, and describing it, while someone has it. */
  function sync(all, root) {
    var doc = root.ownerDocument;
    var any = enabled(root);
    var boxes = picks(root);
    var box = doc.getElementById('add-from-all-box');
    if (box) box.hidden = any.length === 0;
    all.disabled = boxes.length === 0;
    var help = doc.getElementById('add-from-all-help');
    if (help) {
      help.hidden = any.length === boxes.length;
      if (help.hidden) all.removeAttribute('aria-describedby');
      else all.setAttribute('aria-describedby', help.id);
    }
    var allTicked = boxes.length > 0 && boxes.every(function (b) { return b.checked; });
    all.checked = allTicked;
    all.indeterminate = !allTicked && any.some(function (b) { return b.checked; });
  }

  /** Ticks every box "Tick all shown" ticks, or unticks every box that can be ticked. */
  function tickAll(root, checked) {
    (checked ? picks(root) : enabled(root)).forEach(function (b) { b.checked = checked; });
  }

  /** Makes the select's row bold while its role is Admin. */
  function markAdmin(select) {
    var row = select.closest ? select.closest('tr') : null;
    if (row) row.classList.toggle('fw-bold', select.value === 'admin');
  }

  /** Shows "Tick all shown" (if anyone can be ticked) and wires it to the form's boxes. */
  function init(doc) {
    var all = doc.getElementById('add-from-all');
    var form = doc.getElementById('add-from-form');
    if (!all || !form) return;
    all.addEventListener('change', function () {
      tickAll(form, all.checked);
      sync(all, form);
    });
    form.addEventListener('change', function (e) {
      var t = e.target;
      if (!t || !t.classList) return;
      if (t.classList.contains('add-from-pick')) sync(all, form);
      else if (t.classList.contains('add-from-role')) {
        markAdmin(t);
        sync(all, form);
      }
    });
    sync(all, form);
  }

  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', function () { init(document); });
  else init(document);

  if (typeof module !== 'undefined') module.exports = { init: init, markAdmin: markAdmin, picks: picks, sync: sync, tickAll: tickAll };
})();
