/**
 * Matching files' Disqualified tab (round/files/disqualified.scala.html): the people whose files are conflicts of
 * interest, each a checkbox of the form #coi-disqualify (data-coi-files: their number of files), all ticked as the
 * page renders them. "Disqualify the files of the ticked people (N files)" (#coi-disqualify-submit) says N for the
 * boxes as rendered; this script says it again as boxes are ticked and unticked. Progressive enhancement: without
 * it the button says the total of every person, which is what the page renders ticked, and the server takes the
 * people posted whatever the label says.
 *
 * The button carries its label's templates by plural form (data-label-one, -few, -many, -other: `{0}` for the
 * number, views.Plural's forms) and data-lang.
 *
 * pluralForm(n, lang) – the app's plural forms (views.Plural): uk/ru one, few, many; fr one for 0 and 1; others one
 *   for 1; other for the rest.
 * tickedFiles(doc) – the files of the ticked people.
 * label(button, n) – the button's text for n files, or null without its template.
 * update(doc) – sets the button's text from the boxes.
 */
(function () {
    'use strict';

    function pluralForm(n, lang) {
        var abs = Math.abs(n);
        if (lang === "uk" || lang === "ru") {
            var mod10 = abs % 10, mod100 = abs % 100;
            if (mod10 === 1 && mod100 !== 11) return "one";
            if (mod10 >= 2 && mod10 <= 4 && !(mod100 >= 12 && mod100 <= 14)) return "few";
            return "many";
        }
        if (lang === "fr") return abs <= 1 ? "one" : "other";
        return abs === 1 ? "one" : "other";
    }

    function formatNumber(n, lang) {
        try {
            return Number(n).toLocaleString(lang || undefined);
        } catch (e) {
            return String(n);
        }
    }

    function boxes(doc) {
        return doc.querySelectorAll('input[type=checkbox][form="coi-disqualify"][data-coi-files]');
    }

    function tickedFiles(doc) {
        var sum = 0;
        boxes(doc).forEach(function (box) {
            var n = parseInt(box.getAttribute('data-coi-files'), 10);
            if (box.checked && !isNaN(n)) sum += n;
        });
        return sum;
    }

    function label(button, n) {
        var lang = button.getAttribute('data-lang') || "";
        var template = button.getAttribute('data-label-' + pluralForm(n, lang));
        if (!template) return null;
        // a function, so that `$&` or `$1` in a translation is never a replacement pattern
        return template.replace("{0}", function () { return formatNumber(n, lang); });
    }

    function update(doc) {
        var button = doc.getElementById('coi-disqualify-submit');
        if (!button) return;
        var text = label(button, tickedFiles(doc));
        if (text !== null) button.textContent = text;
    }

    if (typeof document !== 'undefined') {
        document.addEventListener('change', function (e) {
            var target = e.target;
            if (target && target.matches && target.matches('input[type=checkbox][form="coi-disqualify"][data-coi-files]')) {
                update(document);
            }
        });
        // the label as the boxes are when the page is shown: at once, and again on `pageshow`, for boxes the browser
        // restored on Back or a reload without a change event (a form keeps its state)
        update(document);
        window.addEventListener('pageshow', function () { update(document); });
    }

    if (typeof module !== 'undefined') {
        module.exports = { pluralForm: pluralForm, tickedFiles: tickedFiles, label: label, update: update };
    }
})();
