/* The round form's File source (editRound.scala.html, R1): each choice's own fields sit in its panel
   under its radio button, and a stylesheet rule hides the panels of the choices not taken, so the
   page works without this script. The script also disables those panels' fields, so that a list or
   previous rounds entered under a choice the admin then left are not posted with the form (the server
   refuses a list sent with another source, round.source.list.unused). A panel showing an error stays
   enabled, as it stays shown. */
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
                el.disabled = off;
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
