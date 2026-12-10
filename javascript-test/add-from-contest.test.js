/**
 * @jest-environment jsdom
 */
"use strict";

// "Add people from another of your contests" (add-from-contest.js): "Tick all shown" is shown only
// with someone to tick, ticks and unticks every box that can be ticked (never a disabled one, nor
// one whose role here is No role), and follows the boxes ticked one by one.

const { init } = require("../public/javascripts/add-from-contest");

function page(rows) {
    document.body.innerHTML = `
        <form id="add-from-form">
            <div class="form-check" id="add-from-all-box" hidden>
                <input type="checkbox" id="add-from-all"><label for="add-from-all">Tick all shown</label>
            </div>
            <table><tbody>${rows.map((disabled, i) =>
                `<tr><td><input type="checkbox" class="add-from-pick" name="accountId" value="${i + 1}"
                    ${disabled ? "disabled" : ""}></td></tr>`).join("")}</tbody></table>
        </form>`;
    init(document);
    return {
        all: document.getElementById("add-from-all"),
        box: document.getElementById("add-from-all-box"),
        boxes: Array.from(document.querySelectorAll("input.add-from-pick")),
    };
}

function click(input) {
    input.checked = !input.checked;
    input.dispatchEvent(new Event("change", { bubbles: true }));
}

describe("Tick all shown", () => {

    test("starts unticked and shown, with nobody ticked", () => {
        const { all, box, boxes } = page([false, true, false]);
        expect(box.hidden).toBe(false);
        expect(all.checked).toBe(false);
        expect(all.indeterminate).toBe(false);
        expect(boxes.some((b) => b.checked)).toBe(false);
    });

    test("ticks and unticks every box that can be ticked, never a disabled one", () => {
        const { all, boxes } = page([false, true, false]);
        click(all);
        expect(boxes.map((b) => b.checked)).toEqual([true, false, true]);
        expect(all.checked).toBe(true);
        click(all);
        expect(boxes.map((b) => b.checked)).toEqual([false, false, false]);
        expect(all.checked).toBe(false);
    });

    test("follows the boxes ticked one by one: mixed, then all", () => {
        const { all, boxes } = page([false, false]);
        click(boxes[0]);
        expect(all.checked).toBe(false);
        expect(all.indeterminate).toBe(true);
        click(boxes[1]);
        expect(all.checked).toBe(true);
        expect(all.indeterminate).toBe(false);
    });

    test("makes a row bold while its role is Admin", () => {
        document.body.innerHTML = `
            <form id="add-from-form">
                <div id="add-from-all-box" hidden><input type="checkbox" id="add-from-all"></div>
                <table><tbody><tr><td><input type="checkbox" class="add-from-pick"></td>
                    <td><select class="add-from-role"><option value="jury" selected>Juror</option>
                        <option value="admin">Admin</option></select></td></tr></tbody></table>
            </form>`;
        init(document);
        const select = document.querySelector("select");
        const row = document.querySelector("tr");
        select.value = "admin";
        select.dispatchEvent(new Event("change", { bubbles: true }));
        expect(row.classList.contains("fw-bold")).toBe(true);
        select.value = "jury";
        select.dispatchEvent(new Event("change", { bubbles: true }));
        expect(row.classList.contains("fw-bold")).toBe(false);
    });

    function noRolePage(roles) {
        document.body.innerHTML = `
            <form id="add-from-form">
                <div id="add-from-all-box" hidden><input type="checkbox" id="add-from-all">
                    <div id="add-from-all-help" hidden>Leaves out people whose role here is No role</div></div>
                <table><tbody>${roles.map((role) =>
                    `<tr><td><input type="checkbox" class="add-from-pick"></td>
                        <td><select class="add-from-role"><option value="no" ${role === "no" ? "selected" : ""}>No role</option>
                            <option value="jury" ${role === "jury" ? "selected" : ""}>Juror</option></select></td></tr>`).join("")}
                </tbody></table>
            </form>`;
        init(document);
        return {
            all: document.getElementById("add-from-all"),
            box: document.getElementById("add-from-all-box"),
            help: document.getElementById("add-from-all-help"),
            boxes: Array.from(document.querySelectorAll("input.add-from-pick")),
            selects: Array.from(document.querySelectorAll("select")),
        };
    }

    function choose(select, value) {
        select.value = value;
        select.dispatchEvent(new Event("change", { bubbles: true }));
    }

    test("leaves out a person whose role here is No role, until another role is chosen for them", () => {
        const { all, boxes, selects } = noRolePage(["jury", "no"]);
        click(all);
        expect(boxes.map((b) => b.checked)).toEqual([true, false]);
        expect(all.checked).toBe(true);
        choose(selects[1], "jury");
        expect(all.checked).toBe(false);
        expect(all.indeterminate).toBe(true);
        click(all);
        expect(boxes.map((b) => b.checked)).toEqual([true, true]);
    });

    test("shows a person ticked by hand with No role as mixed, and unticks them with everyone else", () => {
        const { all, boxes } = noRolePage(["jury", "no"]);
        click(boxes[1]);
        expect(all.checked).toBe(false);
        expect(all.indeterminate).toBe(true);
        // mixed, then ticked: those it ticks, the hand-ticked one kept
        click(all);
        expect(boxes.map((b) => b.checked)).toEqual([true, true]);
        expect(all.checked).toBe(true);
        expect(all.indeterminate).toBe(false);
        // unticked: everyone, No role included
        click(all);
        expect(boxes.map((b) => b.checked)).toEqual([false, false]);
        expect(all.checked).toBe(false);
        expect(all.indeterminate).toBe(false);
    });

    test("shows the hint, and describes the box with it, while someone shown has No role", () => {
        const { all, help, selects } = noRolePage(["jury", "no"]);
        expect(help.hidden).toBe(false);
        expect(all.getAttribute("aria-describedby")).toBe("add-from-all-help");
        choose(selects[1], "jury");
        expect(help.hidden).toBe(true);
        expect(all.hasAttribute("aria-describedby")).toBe(false);
        choose(selects[0], "no");
        expect(help.hidden).toBe(false);
        expect(all.getAttribute("aria-describedby")).toBe("add-from-all-help");
    });

    test("keeps the box and its hint shown, the box disabled, while everyone shown has No role", () => {
        const { all, box, help, selects } = noRolePage(["no"]);
        expect(box.hidden).toBe(false);
        expect(help.hidden).toBe(false);
        expect(all.disabled).toBe(true);
        choose(selects[0], "jury");
        expect(all.disabled).toBe(false);
        expect(help.hidden).toBe(true);
    });

    test("stays hidden when nobody can be ticked, and does nothing without the form", () => {
        const { box } = page([true, true]);
        expect(box.hidden).toBe(true);
        document.body.innerHTML = "<p>nothing</p>";
        expect(() => init(document)).not.toThrow();
    });
});
