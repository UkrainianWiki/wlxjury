/* "Also add these files to the contest's files" (V123, the round editing workflow review's Q9): its "Yes, add them"
   (round/edit/toContestConfirm.scala.html, an element with data-to-contest-confirm naming the box's id) is shown and
   required only while the box is ticked, so a save of the ticked box asks for it before it is posted. Without this
   script it stays shown, never required, and the server refuses a save that turns the setting on without it
   (round.to.contest.confirm.required), the form coming back with the error under it. A confirmation inside a source
   panel that round-source.js disabled is not checked by the browser (a disabled field never is). The extra files'
   confirmation asks only what the server asks: not while the setting's box (data-to-contest-unless, its ids; ticked
   and enabled) adds them anyway, nor while their list (data-to-contest-list, its id) is empty. */
function initToContestConfirm(doc) {
    var updates = [];
    Array.prototype.forEach.call(doc.querySelectorAll('[data-to-contest-confirm]'), function (wrap) {
        var box = doc.getElementById(wrap.getAttribute('data-to-contest-confirm'));
        var input = wrap.querySelector('input[type="checkbox"]');
        // once each (the page may load this script under several boxes)
        if (!box || !input || wrap.hasAttribute('data-to-contest-ready')) return;
        wrap.setAttribute('data-to-contest-ready', '');
        box.setAttribute('aria-controls', wrap.id);
        var unless = (wrap.getAttribute('data-to-contest-unless') || '').split(' ').filter(Boolean);
        var listId = wrap.getAttribute('data-to-contest-list');
        function asked() {
            if (!box.checked) return false;
            var covered = unless.some(function (id) {
                var other = doc.getElementById(id);
                return !!other && other.checked && !other.disabled;
            });
            var list = listId ? doc.getElementById(listId) : null;
            return !covered && !(list && list.value.trim() === '');
        }
        function update() {
            var ask = asked();
            // a confirmation the server asked for (its error shown) stays shown with it
            wrap.hidden = !ask && !wrap.hasAttribute('data-to-contest-error');
            input.required = ask;
        }
        updates.push(update);
        update();
    });
    if (updates.length === 0) return;
    // any box, source choice (round-source.js disables a panel's box) or list may change what is asked
    function updateAll() { updates.forEach(function (u) { u(); }); }
    doc.addEventListener('change', updateAll);
    doc.addEventListener('input', updateAll);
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
