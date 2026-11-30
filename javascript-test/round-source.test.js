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
