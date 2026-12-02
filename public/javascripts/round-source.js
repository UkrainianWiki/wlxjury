/* The round form's File source (editRound.scala.html, R1): each choice's own fields sit in its panel
   under its radio button, and a stylesheet rule hides the panels of the choices not taken, so the
   page works without this script. The script also disables those panels' fields, so that previous
   rounds chosen under a choice the admin then left are not posted with the form. A list the admin
   typed is the exception: a list box that has text stays enabled when another source is chosen, so
   the list is posted and the server refuses it (round.source.list.unused, its panel shown again with
   the list) instead of the form dropping it without a word; a chosen CSV file likewise. The round's saved list, which a re-apply
   form shows in the box, is posted the same way; the server takes it as the saved list and saves the
   other source, so the rule is the server's alone, with or without this script. A panel showing an
   error stays enabled, as it stays shown.
   The category's box (Filters' "Only files in category", #category-first) moves into the chosen category
   choice's panel ([data-category-slot]), labelled and helped as the slot says, and back under Filters for
   any other choice, its typed value and its suggestions kept; the panel's hint where to type it
   ([data-category-where], for a page without this script) is then hidden (the maintainer, 2026-12-02). */
function initRoundSource(doc) {
    var fieldset = doc.getElementById('sourceMode_field');
    if (!fieldset) return;
    var radios = fieldset.querySelectorAll('input[type="radio"][name="sourceMode"]');
    var box = doc.getElementById('category-first');
    var home = null, label = null, help = null, homeLabel = '', homeHelp = '';
    if (box) {
        home = doc.createComment('category-first');
        box.parentNode.insertBefore(home, box);
        label = box.querySelector('label > span');
        help = box.querySelector('.form-text');
        homeLabel = label ? label.textContent : '';
        homeHelp = help ? help.textContent : '';
    }
    function placeCategory() {
        if (!box) return;
        var slot = null;
        Array.prototype.forEach.call(radios, function (radio) {
            var panel = doc.getElementById('source-panel-' + radio.value);
            if (radio.checked && panel) slot = panel.querySelector('[data-category-slot]');
        });
        if (slot) {
            if (box.parentNode !== slot) slot.appendChild(box);
            if (label && slot.getAttribute('data-category-label')) label.textContent = slot.getAttribute('data-category-label');
            if (help && slot.getAttribute('data-category-help')) help.textContent = slot.getAttribute('data-category-help');
        } else if (box.previousSibling !== home) {
            home.parentNode.insertBefore(box, home.nextSibling);
            if (label) label.textContent = homeLabel;
            if (help) help.textContent = homeHelp;
        }
        Array.prototype.forEach.call(fieldset.querySelectorAll('[data-category-where]'), function (hint) {
            hint.hidden = true;
        });
    }
    function update() {
        placeCategory();
        Array.prototype.forEach.call(radios, function (radio) {
            var panel = doc.getElementById('source-panel-' + radio.value);
            if (!panel) return;
            var off = !radio.checked && !panel.classList.contains('round-source-panel-error');
            Array.prototype.forEach.call(panel.querySelectorAll('input, select, textarea, button'), function (el) {
                // a field the page locked stays as it came
                if (el.hasAttribute('data-source-locked')) return;
                // a typed list, or a chosen CSV file (R6a), is posted whatever the choice: never dropped silently
                var typedList = (el.tagName === 'TEXTAREA' && el.value.trim() !== '') ||
                    (el.type === 'file' && !!el.files && el.files.length > 0);
                el.disabled = off && !typedList;
            });
        });
    }
    Array.prototype.forEach.call(radios, function (radio) {
        radio.addEventListener('change', update);
    });
    update();
}

if (typeof module !== 'undefined' && module.exports) {
    module.exports = initRoundSource;
} else {
    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', function () { initRoundSource(document); });
    } else {
        initRoundSource(document);
    }
}
