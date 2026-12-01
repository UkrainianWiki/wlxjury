/* "Also add these files to the contest's files" (V123, the round editing workflow review's Q9): its "Yes, add them"
   (round/edit/toContestConfirm.scala.html, an element with data-to-contest-confirm naming the box's id) is shown and
   required only while the box is ticked, so a save of the ticked box asks for it before it is posted. Without this
   script it stays shown, never required, and the server refuses a save that turns the setting on without it
   (round.to.contest.confirm.required), the form coming back with the error under it. A confirmation inside a source
   panel that round-source.js disabled is not checked by the browser (a disabled field never is). */
function initToContestConfirm(doc) {
    Array.prototype.forEach.call(doc.querySelectorAll('[data-to-contest-confirm]'), function (wrap) {
        var box = doc.getElementById(wrap.getAttribute('data-to-contest-confirm'));
        var input = wrap.querySelector('input[type="checkbox"]');
        // once each (the page may load this script under several boxes)
        if (!box || !input || wrap.hasAttribute('data-to-contest-ready')) return;
        wrap.setAttribute('data-to-contest-ready', '');
        box.setAttribute('aria-controls', wrap.id);
        function update() {
            // a confirmation the server asked for (its error shown) stays shown with it
            wrap.hidden = !box.checked && !wrap.hasAttribute('data-to-contest-error');
            input.required = box.checked;
        }
        box.addEventListener('change', update);
        update();
    });
}

if (typeof module !== 'undefined' && module.exports) {
    module.exports = initToContestConfirm;
} else {
    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', function () { initToContestConfirm(document); });
    } else {
        initToContestConfirm(document);
    }
}
