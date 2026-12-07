/**
 * @jest-environment jsdom
 */
"use strict";

const { pluralForm, tickedFiles, label, update } = require("../public/javascripts/coi-people");

/** The people table and the form as round/files/disqualified.scala.html renders them for an admin: every box ticked,
  * the button's text for the total. */
function page(lang = "en", files = [1500, 1000, 2]) {
    const uk = lang === "uk";
    const rows = files.map((n, i) => `
        <tr data-coi-person="${i + 1}"><td><input type="checkbox" name="person[]" value="${i + 1}" checked
            form="coi-disqualify" id="coi-person-${i + 1}" data-coi-files="${n}"></td>
            <th scope="row"><label for="coi-person-${i + 1}">Person ${i + 1}</label></th><td>Juror</td><td>${n}</td></tr>`).join("");
    document.body.innerHTML = `
        <table id="coi-people"><tbody>${rows}</tbody></table>
        <form id="coi-disqualify" method="post" action="/admin/rounds/7/conflicts/disqualify">
            <button type="submit" id="coi-disqualify-submit" data-lang="${lang}"
                data-label-one="${uk ? "Дискваліфікувати файли позначених людей ({0} файл)" : "Disqualify the files of the ticked people ({0} file)"}"
                data-label-few="${uk ? "Дискваліфікувати файли позначених людей ({0} файли)" : "Disqualify the files of the ticked people ({0} files)"}"
                data-label-many="${uk ? "Дискваліфікувати файли позначених людей ({0} файлів)" : "Disqualify the files of the ticked people ({0} files)"}"
                data-label-other="${uk ? "Дискваліфікувати файли позначених людей ({0} файлу)" : "Disqualify the files of the ticked people ({0} files)"}"
                >Disqualify the files of the ticked people (2,502 files)</button>
        </form>`;
    return document.getElementById("coi-disqualify-submit");
}

function untick(id) {
    const box = document.getElementById(id);
    box.checked = false;
    box.dispatchEvent(new Event("change", { bubbles: true }));
}

describe("coi-people", () => {
    test("the plural forms are the app's", () => {
        expect([1, 2, 5, 11, 21, 22].map(n => pluralForm(n, "uk"))).toEqual(["one", "few", "many", "many", "one", "few"]);
        expect([0, 1, 2].map(n => pluralForm(n, "fr"))).toEqual(["one", "one", "other"]);
        expect([0, 1, 2].map(n => pluralForm(n, "en"))).toEqual(["other", "one", "other"]);
    });

    test("counts the files of the ticked people only", () => {
        page();
        expect(tickedFiles(document)).toBe(2502);
        document.getElementById("coi-person-2").checked = false;
        expect(tickedFiles(document)).toBe(1502);
    });

    test("says the files of the people as they are ticked, in the page's language and plural form", () => {
        const button = page();
        update(document);
        expect(button.textContent).toBe("Disqualify the files of the ticked people (2,502 files)");
        untick("coi-person-1");
        expect(button.textContent).toBe("Disqualify the files of the ticked people (1,002 files)");
        untick("coi-person-2");
        expect(button.textContent).toBe("Disqualify the files of the ticked people (2 files)");
        untick("coi-person-3");
        expect(button.textContent).toBe("Disqualify the files of the ticked people (0 files)");
    });

    test("takes the Ukrainian form for 21 and 22", () => {
        const button = page("uk", [21, 1]);
        update(document);
        expect(button.textContent).toBe("Дискваліфікувати файли позначених людей (22 файли)");
        untick("coi-person-2");
        expect(button.textContent).toBe("Дискваліфікувати файли позначених людей (21 файл)");
    });

    test("leaves the text as it is without a template, a template's $ as it is", () => {
        const button = page();
        button.removeAttribute("data-label-other");
        update(document);
        expect(button.textContent).toBe("Disqualify the files of the ticked people (2,502 files)");
        button.setAttribute("data-label-other", "$& {0}");
        expect(label(button, 3)).toBe("$& 3");
    });

    test("counts the boxes again when the page is shown again (Back, a reload that restores the boxes)", () => {
        const button = page();
        // the browser restored a box unticked, without a change event
        document.getElementById("coi-person-1").checked = false;
        window.dispatchEvent(new Event("pageshow"));
        expect(button.textContent).toBe("Disqualify the files of the ticked people (1,002 files)");
    });

    test("ignores other checkboxes, and a page without the button", () => {
        const button = page();
        document.body.insertAdjacentHTML("beforeend",
            `<input type="checkbox" id="other" name="pageId[]" form="coi-requalify" data-coi-files="9" checked>`);
        expect(tickedFiles(document)).toBe(2502);
        untick("other");
        expect(button.textContent).toBe("Disqualify the files of the ticked people (2,502 files)");
        document.body.innerHTML = "";
        expect(() => update(document)).not.toThrow();
    });
});
