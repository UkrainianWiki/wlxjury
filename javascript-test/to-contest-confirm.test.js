/** @jest-environment jsdom */
const initToContestConfirm = require('../public/javascripts/to-contest-confirm');

/** The box and its "Yes, add them" as round/edit/toContestConfirm renders them. */
function render({ ticked = false, error = false } = {}) {
    document.body.innerHTML = `
        <form>
            <input type="checkbox" id="listToContest" name="listToContest" value="true"${ticked ? ' checked' : ''}>
            <label for="listToContest">Also add these files to the contest's files</label>
            <div class="form-check" id="listToContestConfirmed_field" data-to-contest-confirm="listToContest"${error ? ' data-to-contest-error' : ''}>
                <input type="checkbox" class="form-check-input" id="listToContestConfirmed" name="listToContestConfirmed" value="true">
                <label class="form-check-label" for="listToContestConfirmed">Yes, add them</label>
            </div>
        </form>`;
}

const el = (id) => document.getElementById(id);
const tick = (on) => {
    el('listToContest').checked = on;
    el('listToContest').dispatchEvent(new Event('change'));
};

test('unticked, the confirmation is hidden and not required', () => {
    render();
    initToContestConfirm(document);
    expect(el('listToContestConfirmed_field').hidden).toBe(true);
    expect(el('listToContestConfirmed').required).toBe(false);
    expect(el('listToContest').getAttribute('aria-controls')).toBe('listToContestConfirmed_field');
});

test('ticking the box shows the confirmation and requires it; unticking hides it again', () => {
    render();
    initToContestConfirm(document);
    tick(true);
    expect(el('listToContestConfirmed_field').hidden).toBe(false);
    expect(el('listToContestConfirmed').required).toBe(true);
    expect(document.querySelector('form').checkValidity()).toBe(false);
    el('listToContestConfirmed').checked = true;
    expect(document.querySelector('form').checkValidity()).toBe(true);
    tick(false);
    expect(el('listToContestConfirmed_field').hidden).toBe(true);
    expect(el('listToContestConfirmed').required).toBe(false);
});

test('a box ticked when the page opens (a refused form) shows its confirmation', () => {
    render({ ticked: true });
    initToContestConfirm(document);
    expect(el('listToContestConfirmed_field').hidden).toBe(false);
});

test('a confirmation the server asked for stays shown with its error', () => {
    render({ error: true });
    initToContestConfirm(document);
    expect(el('listToContestConfirmed_field').hidden).toBe(false);
});

test('a second load of the script binds each box once', () => {
    render();
    initToContestConfirm(document);
    const box = el('listToContest');
    const spy = jest.spyOn(box, 'addEventListener');
    initToContestConfirm(document);
    expect(spy).not.toHaveBeenCalled();
});

test('a confirmation without its box is left as rendered', () => {
    document.body.innerHTML = '<div id="x_field" data-to-contest-confirm="missing"><input type="checkbox" id="x"></div>';
    initToContestConfirm(document);
    expect(el('x_field').hidden).toBe(false);
});
