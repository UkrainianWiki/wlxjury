/* The round form's File source (editRound.scala.html, R1): each choice's own fields sit in its panel
   under its radio button, and a stylesheet rule hides the panels of the choices not taken, so the
   page works without this script. The script also disables those panels' fields, so that previous
   rounds chosen under a choice the admin then left are not posted with the form. A list the admin
   typed is the exception: a list box that has text stays enabled when another source is chosen, so
   the list is posted and the server refuses it (round.source.list.unused, its panel shown again with
   the list) instead of the form dropping it without a word; a chosen CSV file likewise. The round's saved list, which a re-apply
   form shows in the box, is posted the same way; the server takes it as the saved list and saves the
   other source, so the rule is the server's alone, with or without this script. A panel showing an
   error stays enabled, as it stays shown. */
function initRoundSource(doc) {
    var fieldset = doc.getElementById('sourceMode_field');
    if (!fieldset) return;
    var radios = fieldset.querySelectorAll('input[type="radio"][name="sourceMode"]');
    function update() {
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
