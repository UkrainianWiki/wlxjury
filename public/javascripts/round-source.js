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
   The category's group (Filters' "Only files in category" #category-first, the second category
   #category-second and "More category options" #category-more_field) moves into the chosen category
   choice's panel ([data-category-slot]), its box labelled and helped as the slot says, and back under
   Filters for any other choice; the panel's hint where to type it ([data-category-where], for a page
   without this script) is then hidden, and its help link opens the source's section of the guide. Leaving a category source for another clears the group's values
   (kept aside, given back on coming back), so the source's category never stays behind as a filter
   (the maintainer, 2026-12-02). */
function initRoundSource(doc) {
    var fieldset = doc.getElementById('sourceMode_field');
    if (!fieldset) return;
    var radios = fieldset.querySelectorAll('input[type="radio"][name="sourceMode"]');
    // The category's group, moved together: its box, the second category and "More category options" (the second
    // category and how it combines apply to a category source too: with "Either category" both are taken)
    var group = ['category-first', 'category-second', 'category-more_field']
        .map(function (id) { return doc.getElementById(id); }).filter(Boolean);
    var box = doc.getElementById('category-first');
    var homes = [], label = null, help = null, homeLabel = '', homeHelp = '';
    group.forEach(function (el) {
        var home = doc.createComment(el.id);
        el.parentNode.insertBefore(home, el);
        homes.push(home);
    });
    // the box's help link (?): in a source's panel, the one the slot carries (its <template data-category-help-link>,
    // the source's section of the guide), the box's own back under Filters
    var homeHelpLink = null;
    if (box) {
        homeHelpLink = box.querySelector('.help-link');
        label = box.querySelector('label > span');
        help = box.querySelector('.form-text');
        homeLabel = label ? label.textContent : '';
        homeHelp = help ? help.textContent : '';
    }
    // The group's values put aside when the admin leaves a category source for another, so that the category they
    // gave as the source doesn't stay behind as a filter of the other source; given back if they choose a category
    // source again (the maintainer, 2026-12-02). A filter the page came with is never touched: only a switch clears.
    var stash = null;
    function categoryInputs() {
        return ['source', 'excludeCategory'].map(function (id) { return doc.getElementById(id); }).filter(Boolean);
    }
    function combineRadios() {
        return Array.prototype.slice.call(doc.querySelectorAll('input[type="radio"][name="categoryCombine"]'));
    }
    function setText(el, value) {
        var ts = el.tomselect;
        if (ts) {
            if (value) {
                var option = {};
                option[ts.settings.valueField] = value;
                option[ts.settings.labelField] = value;
                ts.addOption(option);
                ts.setValue(value);
            } else ts.clear();
        } else {
            el.value = value;
            el.dispatchEvent(new Event('change', { bubbles: true }));
        }
    }
    function check(radio) {
        if (!radio || radio.checked) return;
        radio.checked = true;
        radio.dispatchEvent(new Event('change', { bubbles: true }));
    }
    function putAside() {
        var inputs = categoryInputs();
        if (!inputs.some(function (el) { return el.value.trim() !== ''; })) return;
        var combine = combineRadios().filter(function (r) { return r.checked; })[0];
        stash = { values: inputs.map(function (el) { return [el.id, el.value]; }), combine: combine ? combine.id : null };
        inputs.forEach(function (el) { if (!el.readOnly) setText(el, ''); });
        check(combineRadios()[0]);
    }
    function giveBack() {
        if (!stash) return;
        var empty = categoryInputs().every(function (el) { return el.value.trim() === ''; });
        if (empty) {
            stash.values.forEach(function (pair) {
                var el = doc.getElementById(pair[0]);
                if (el && !el.readOnly) setText(el, pair[1]);
            });
            check(stash.combine && doc.getElementById(stash.combine));
        }
        stash = null;
    }
    var inSlot = null;
    function helpLinkTo(link) {
        var current = box && box.querySelector('.help-link');
        if (current && link && current !== link) current.parentNode.replaceChild(link, current);
    }
    function placeCategory() {
        if (!box) return;
        var slot = null;
        Array.prototype.forEach.call(radios, function (radio) {
            var panel = doc.getElementById('source-panel-' + radio.value);
            if (radio.checked && panel) slot = panel.querySelector('[data-category-slot]');
        });
        var wasInSlot = inSlot;
        if (slot) {
            group.forEach(function (el) { if (el.parentNode !== slot) slot.appendChild(el); });
            if (label && slot.getAttribute('data-category-label')) label.textContent = slot.getAttribute('data-category-label');
            if (help && slot.getAttribute('data-category-help')) help.textContent = slot.getAttribute('data-category-help');
            var template = slot.querySelector('template[data-category-help-link]');
            var link = template && template.content && template.content.querySelector('.help-link');
            if (link) helpLinkTo(link.cloneNode(true));
            inSlot = true;
            if (wasInSlot === false) giveBack();
        } else {
            group.forEach(function (el, i) {
                if (el.previousSibling !== homes[i]) homes[i].parentNode.insertBefore(el, homes[i].nextSibling);
            });
            if (label) label.textContent = homeLabel;
            if (help) help.textContent = homeHelp;
            helpLinkTo(homeHelpLink);
            inSlot = false;
            if (wasInSlot === true) putAside();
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
