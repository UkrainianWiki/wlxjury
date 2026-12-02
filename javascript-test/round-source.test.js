/** @jest-environment jsdom */
const initRoundSource = require('../public/javascripts/round-source');

/** The round form's File source as editRound.scala.html renders it, `checked` chosen. */
function render(checked, { listError = false, list = 'File:One.jpg' } = {}) {
    const choice = (mode, panel) => `
        <div class="form-check round-source-choice">
            <input class="form-check-input" type="radio" name="sourceMode" id="source-mode-${mode}" value="${mode}"${mode === checked ? ' checked' : ''}>
            <label class="form-check-label" for="source-mode-${mode}">${mode}</label>
            ${panel}
        </div>`;
    document.body.innerHTML = `
        <fieldset id="sourceMode_field">
            <legend>File source</legend>
            ${choice('all', '')}
            ${choice('category', '<div class="round-source-panel" id="source-panel-category">Enter the category under Filters.</div>')}
            ${choice('previous', `<div class="round-source-panel" id="source-panel-previous">
                <select name="previousRound[]" id="previousRound" multiple><option value="3">Round 3</option></select>
                <select name="minJurors" id="minJurors"><option value="">No filter</option></select></div>`)}
            ${choice('list', `<div class="round-source-panel${listError ? ' round-source-panel-error' : ''}" id="source-panel-list">
                <textarea name="sourceFileList" id="sourceFileList">${list}</textarea></div>`)}
        </fieldset>`;
}

const el = (id) => document.getElementById(id);
const choose = (mode) => {
    el(`source-mode-${mode}`).checked = true;
    el(`source-mode-${mode}`).dispatchEvent(new Event('change'));
};

test('only the chosen source posts its fields: the others are disabled', () => {
    render('list');
    initRoundSource(document);
    expect(el('sourceFileList').disabled).toBe(false);
    expect(el('previousRound').disabled).toBe(true);
    expect(el('minJurors').disabled).toBe(true);
});

test('switching the source moves which fields are posted', () => {
    render('list', { list: '' });
    initRoundSource(document);
    choose('all');
    expect(el('sourceFileList').disabled).toBe(true);
    choose('previous');
    expect(el('previousRound').disabled).toBe(false);
    expect(el('sourceFileList').disabled).toBe(true);
    choose('list');
    expect(el('sourceFileList').disabled).toBe(false);
});

test('a list with text is still posted when another source is chosen, typed before the switch or after: never dropped', () => {
    render('list');
    initRoundSource(document);
    choose('all');
    expect(el('sourceFileList').disabled).toBe(false);
    expect(el('previousRound').disabled).toBe(true);
    // typed after leaving the choice (the box is hidden then): posted too at the next change
    render('previous', { list: '' });
    initRoundSource(document);
    el('sourceFileList').value = 'File:Two.jpg';
    choose('all');
    expect(el('sourceFileList').disabled).toBe(false);
});

test('the round\'s saved list, shown on a re-apply form, is posted too when another source is chosen', () => {
    // the server takes it as the saved list, not a typed one, and saves the other source
    render('list', { list: 'File:One.jpg\nFile:Two.jpg' });
    initRoundSource(document);
    choose('all');
    expect(el('sourceFileList').disabled).toBe(false);
    expect(el('sourceFileList').value).toBe('File:One.jpg\nFile:Two.jpg');
});

test('with no source chosen yet, no panel posts anything but a typed list', () => {
    render(null, { list: '' });
    initRoundSource(document);
    expect(el('sourceFileList').disabled).toBe(true);
    expect(el('previousRound').disabled).toBe(true);
});

test('a panel showing an error stays enabled, so the admin sees and can fix what was refused', () => {
    render('all', { listError: true });
    initRoundSource(document);
    expect(el('sourceFileList').disabled).toBe(false);
});

test('a page without the source choice is left alone', () => {
    document.body.innerHTML = '<textarea name="sourceFileList" id="sourceFileList"></textarea>';
    initRoundSource(document);
    expect(el('sourceFileList').disabled).toBe(false);
});

test('a chosen CSV file (R6a) stays posted when another source is chosen, as a typed list does', () => {
    render('list', { list: '' });
    el('source-panel-list').insertAdjacentHTML('beforeend', '<input type="file" name="sourceFile" id="sourceFile">');
    initRoundSource(document);
    Object.defineProperty(el('sourceFile'), 'files', { value: [new File(['filename\nA.jpg'], 'list.csv')] });
    choose('all');
    expect(el('sourceFile').disabled).toBe(false);
    expect(el('sourceFileList').disabled).toBe(true);
});

test('a file field with no file chosen is disabled with its panel', () => {
    render('list', { list: '' });
    el('source-panel-list').insertAdjacentHTML('beforeend', '<input type="file" name="sourceFile" id="sourceFile">');
    initRoundSource(document);
    choose('all');
    expect(el('sourceFile').disabled).toBe(true);
});

/** The two category choices with their slots, and Filters' category box, as sourceChoice and imageFiltering render them. */
function renderWithCategory(checked) {
    const slot = (help, topic) => `<p class="form-text" data-category-where>Enter the category in Only files in category, under Filters.</p>
        <div data-category-slot data-category-label="Category" data-category-help="${help}"><template data-category-help-link><a class="help-link" data-help-topic="${topic}" href="/guide#${topic}">?</a></template></div>`;
    const choice = (mode, panel) => `
        <div class="form-check round-source-choice">
            <input class="form-check-input" type="radio" name="sourceMode" id="source-mode-${mode}" value="${mode}"${mode === checked ? ' checked' : ''}>
            <label class="form-check-label" for="source-mode-${mode}">${mode}</label>
            ${panel}
        </div>`;
    document.body.innerHTML = `
        <fieldset id="sourceMode_field">
            ${choice('all', '')}
            ${choice('category', `<div class="round-source-panel" id="source-panel-category">${slot('Contest files in it.', 'file-source')}</div>`)}
            ${choice('commons_category', `<div class="round-source-panel" id="source-panel-commons_category">${slot('Its files on Commons.', 'commons-category')}</div>`)}
        </fieldset>
        <section id="filters">
            <div id="before-category"></div>
            <div id="category-first"><div class="row mb-3" id="source_field">
                <div><label for="source"><span>Only files in category</span></label><a class="help-link" data-help-topic="categories" href="/guide#categories">?</a></div>
                <input type="text" id="source" name="source" data-category-suggest="category">
                <div class="form-text" id="source_help">Files of the contest that are directly in this category.</div>
            </div></div>
            <div id="category-second"><input type="text" id="excludeCategory" name="excludeCategory"></div>
            <div id="category-more_field">
                <input type="radio" name="categoryCombine" id="categoryCombine-minus" value="minus" checked>
                <input type="radio" name="categoryCombine" id="categoryCombine-or" value="or">
            </div>
            <div id="after-category"></div>
        </section>`;
}

test('the category box moves into the chosen category panel as "Category", and back under Filters, its value kept', () => {
    renderWithCategory('category');
    initRoundSource(document);
    const box = el('category-first');
    expect(el('source-panel-category').contains(box)).toBe(true);
    expect(box.querySelector('label > span').textContent).toBe('Category');
    expect(el('source_help').textContent).toBe('Contest files in it.');
    // the hints for a page without the script are hidden
    document.querySelectorAll('[data-category-where]').forEach((hint) => expect(hint.hidden).toBe(true));
    el('source').value = 'Castles';
    choose('commons_category');
    expect(el('source-panel-commons_category').contains(box)).toBe(true);
    expect(el('source_help').textContent).toBe('Its files on Commons.');
    expect(el('source').value).toBe('Castles');
    expect(el('source').disabled).toBe(false);
    // another source: back in its place under Filters, between its neighbours, with its own label and help
    choose('all');
    expect(el('filters').contains(box)).toBe(true);
    expect(box.previousElementSibling.id).toBe('before-category');
    expect(box.nextElementSibling.id).toBe('category-second');
    expect(el('category-more_field').nextElementSibling.id).toBe('after-category');
    expect(box.querySelector('label > span').textContent).toBe('Only files in category');
    expect(el('source_help').textContent).toBe('Files of the contest that are directly in this category.');
    // the source's category doesn't stay behind as a filter of the other source
    expect(el('source').value).toBe('');
    expect(el('source').disabled).toBe(false);
});

test('the second category and "More category options" go with the category box, in order', () => {
    renderWithCategory('category');
    initRoundSource(document);
    const slot = el('source-panel-category').querySelector('[data-category-slot]');
    expect([...slot.children].filter((c) => c.id).map((c) => c.id)).toEqual(['category-first', 'category-second', 'category-more_field']);
});

test('leaving a category source puts its category, second category and combination aside; coming back gives them back', () => {
    renderWithCategory('category');
    initRoundSource(document);
    el('source').value = 'Castles';
    el('excludeCategory').value = 'Ruins';
    el('categoryCombine-or').checked = true;
    choose('all');
    expect(el('source').value).toBe('');
    expect(el('excludeCategory').value).toBe('');
    expect(el('categoryCombine-minus').checked).toBe(true);
    choose('commons_category');
    expect(el('source').value).toBe('Castles');
    expect(el('excludeCategory').value).toBe('Ruins');
    expect(el('categoryCombine-or').checked).toBe(true);
});

test("a category filter the page came with, under another source, is kept: only a switch clears", () => {
    renderWithCategory('all');
    el('source').value = 'Castles';
    initRoundSource(document);
    expect(el('filters').contains(el('category-first'))).toBe(true);
    expect(el('source').value).toBe('Castles');
    // into a category source and back: the value moves with it, then is put aside
    choose('category');
    expect(el('source').value).toBe('Castles');
    choose('all');
    expect(el('source').value).toBe('');
});

test('with no category choice taken, the category box stays under Filters', () => {
    renderWithCategory('all');
    initRoundSource(document);
    expect(el('filters').contains(el('category-first'))).toBe(true);
    expect(el('category-first').querySelector('label > span').textContent).toBe('Only files in category');
});

test("the category box's help link opens the source's section while in its panel, and its own under Filters", () => {
    renderWithCategory('category');
    initRoundSource(document);
    const topic = () => el('category-first').querySelector('.help-link').getAttribute('data-help-topic');
    expect(topic()).toBe('file-source');
    choose('commons_category');
    expect(topic()).toBe('commons-category');
    choose('all');
    expect(topic()).toBe('categories');
    expect(el('category-first').querySelectorAll('.help-link').length).toBe(1);
});
