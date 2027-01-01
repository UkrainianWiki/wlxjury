"use strict";

// The stars on a rated round's gallery tiles (tile-votes.js, raty as the pages load it): drawn
// from the file's stored rate, a click voting by script (the vote URL, the rate in stored
// units, the CSRF header) and showing the new stars at once; a failed vote showing the
// last stored stars again and explained (vote-errors.js); a click while a vote is pending
// sending nothing; a click on them their own. Which lists get stars at all: views.gallery.GalleryByRateViewSpec.
// A binary round's tiles as the server draws them (fixtures/chips.html, views.gallery.ChipFixturesSpec): one listener
// for their ✓ and ✗, the vote sent with the CSRF header, the buttons pressed and the vote chip drawn once it is stored,
// a failed one changing nothing. The juror's own by-rate list: the same stars per file in place of the static
// ones, a vote updating the rate text in place and marking the file changed (its place and
// rank kept until a reload), the hint above the list shown from the first change on.

const $ = require("jquery");
window.jQuery = window.$ = $;
require("../public/javascripts/jquery.raty.js");
require("../public/javascripts/large-rate.js");
const { voteErrorMessage, voteErrorTexts } = require("../public/javascripts/vote-errors.js");
window.voteErrorMessage = voteErrorMessage;
window.voteErrorTexts = voteErrorTexts;
const { addStars, addListStars, voteUrl } = require("../public/javascripts/tile-votes.js");

let requests; // the votes sent: { options, answer (a Deferred) }

// the gallery page's chip templates (snippets.chipTemplates), which the tiles' chips are cloned
// from, as the server renders them (views.gallery.ChipFixturesSpec writes the fixture)
const FIXTURE = require("fs").readFileSync(require("path").join(__dirname, "fixtures", "chips.html"), "utf8");
const TEMPLATES = (FIXTURE.match(/<template[\s\S]*?<\/template>/g) || []).join("");

beforeEach(() => {
    document.body.innerHTML =
        '<div data-csrf-token="token-1" data-vote-closed="Closed.">' + TEMPLATES +
        '<div class="wlx-tile" data-rate="0"></div></div>';
    requests = [];
    jest.spyOn($, "ajax").mockImplementation(options => {
        const answer = $.Deferred();
        requests.push({ options, answer });
        return answer;
    });
    jest.spyOn(window, "alert").mockImplementation(() => {});
});

afterEach(() => jest.restoreAllMocks());

const tile = () => document.querySelector(".wlx-tile");

/** The tile's stars for a file stored with `rate`, as the theme adds them. */
function stars(rate, options = { number: 5, half: false }) {
    const item = { roundId: "2", pageId: "101", rate: String(rate) };
    tile().setAttribute("data-rate", String(rate));
    const el = addStars(tile(), item, options);
    return { el, item };
}

/** The stars drawn: "*" full, "/" half, "." empty. */
function drawn(el) {
    return Array.from(el.querySelectorAll("i.wlx-star")).map(s =>
        s.classList.contains("bi-star-fill") ? "*" : s.classList.contains("bi-star-half") ? "/" : ".").join("");
}

const star = (el, n) => $(el).find("i.wlx-star").eq(n - 1);

/** A half-star round's click on star `n`, in its left or right half (raty finds it by the
 * pointer's offset in the 1em-wide star: jsdom lays nothing out, so the font size is set). */
function clickHalf(el, n, half) {
    star(el, 1)[0].style.fontSize = "16px";
    star(el, n).trigger($.Event("mousemove", { pageX: half === "left" ? 1 : 10 }));
    star(el, n).trigger("click");
}

describe("a rated round's tile stars", () => {

    test("show the stored rate, with the large view's icons and no tooltips", () => {
        const { el } = stars(3);
        expect(drawn(el)).toBe("***..");
        expect(el.querySelector("i.raty-cancel").className).toBe("raty-cancel bi bi-x-circle");
        el.querySelectorAll("i").forEach(i => expect(i.title).toBe(""));
        expect(el.style.getPropertyValue("--wlx-tile-stars")).toBe("6");
    });

    test("show a half-star round's stored rate in half stars: 7 as 3.5 of 5", () => {
        expect(drawn(stars(7, { number: 5, half: true }).el)).toBe("***/.");
        expect(drawn(stars(0, { number: 5, half: true }).el)).toBe(".....");
    });

    test("vote the clicked star by script, with the page's CSRF token, and show it at once", () => {
        const { el, item } = stars(2);
        star(el, 4).trigger("click");

        expect(requests).toHaveLength(1);
        expect(requests[0].options).toEqual({
            type: "POST", url: "/rate/round/2/pageid/101/select/4", headers: { "Csrf-Token": "token-1" }
        });
        expect(drawn(el)).toBe("****.");

        requests[0].answer.resolve("success");
        expect(item.rate).toBe(4);
        expect(tile().getAttribute("data-rate")).toBe("4");
        expect(drawn(el)).toBe("****.");
        expect(window.alert).not.toHaveBeenCalled();
    });

    test.each([["left", 7, "***/."], ["right", 8, "****."]])(
        "vote a half star in its stored units: star 4's %s half gives %i", (half, rate, shown) => {
            const { el } = stars(0, { number: 5, half: true });
            clickHalf(el, 4, half);
            expect(requests[0].options.url).toBe("/rate/round/2/pageid/101/select/" + rate);
            $(el).trigger("mouseleave");
            expect(drawn(el)).toBe(shown);
        });

    test("unrate with the cancel icon", () => {
        const { el, item } = stars(3);
        $(el).find("i.raty-cancel").trigger("click");
        expect(requests[0].options.url).toBe("/rate/round/2/pageid/101/select/0");
        requests[0].answer.resolve("success");
        expect(item.rate).toBe(0);
        $(el).trigger("mouseleave");
        expect(drawn(el)).toBe(".....");
    });

    test("show the previous stars again if the vote fails, and say why", () => {
        const { el, item } = stars(3);
        star(el, 5).trigger("click");
        expect(drawn(el)).toBe("*****");

        requests[0].answer.reject({ status: 409, responseJSON: { error: "round_closed" } });
        expect(drawn(el)).toBe("***..");
        $(el).trigger("mouseleave");
        expect(drawn(el)).toBe("***..");
        expect(item.rate).toBe("3");
        expect(window.alert).toHaveBeenCalledWith("Closed.");
    });

    test("show no stars again if a first vote fails", () => {
        const { el } = stars(0);
        star(el, 2).trigger("click");
        requests[0].answer.reject({ status: 500 });
        $(el).trigger("mouseleave");
        expect(drawn(el)).toBe(".....");
    });

    test("ignore a second click while a vote is pending, showing the pending stars", () => {
        const { el, item } = stars(1);
        star(el, 3).trigger("click");
        expect(el.getAttribute("aria-busy")).toBe("true");
        star(el, 5).trigger("click");
        expect(requests).toHaveLength(1);
        expect(drawn(el)).toBe("***..");

        requests[0].answer.resolve("success");
        expect(el.hasAttribute("aria-busy")).toBe(false);
        expect(item.rate).toBe(3);
        star(el, 5).trigger("click");
        expect(requests).toHaveLength(2);
        expect(requests[1].options.url).toBe("/rate/round/2/pageid/101/select/5");
    });

    test("show the last stored stars again if a later vote fails, not those at load", () => {
        const { el, item } = stars(1);
        star(el, 3).trigger("click");
        requests[0].answer.resolve("success");
        star(el, 5).trigger("click");
        requests[1].answer.reject({ status: 500 });
        $(el).trigger("mouseleave");
        expect(drawn(el)).toBe("***..");
        expect(item.rate).toBe(3);
        expect(el.hasAttribute("aria-busy")).toBe(false);
    });

    test("keep their clicks to themselves", () => {
        const opened = jest.fn();
        $(document.body).on("click", ".wlx-tile", opened);
        const { el } = stars(1);
        star(el, 3).trigger("click");
        $(el).find("i.raty-cancel").trigger("click");
        $(el).trigger("click");
        expect(opened).not.toHaveBeenCalled();
        $(tile()).trigger("click");
        expect(opened).toHaveBeenCalledTimes(1);
    });
});

// A juror's own binary gallery's tiles, as the server draws them (fixtures/chips.html: the page's texts and vote chip
// template, file 101 selected with two comments, file 102 unrated)
function binaryGallery() {
    document.body.innerHTML = FIXTURE;
    return {
        selected: document.querySelector('#gallery-tiles > .wlx-tile[data-page-id="101"]'),
        unrated: document.querySelector('#gallery-tiles > .wlx-tile[data-page-id="102"]')
    };
}

const button = (t, vote) => t.querySelector('.wlx-tile-votes > button[data-vote="' + vote + '"]');
const click = el => el.dispatchEvent(new MouseEvent("click", { bubbles: true, cancelable: true }));

/** The tile's vote as it shows it: its group's stored rate, its ✓ and ✗ pressed, its chips in order (the vote chip's
  * mark and name, the comments). */
function state(t) {
    const group = t.querySelector(".wlx-tile-votes");
    const chips = Array.from(t.querySelectorAll(".wlx-tile-chips > *")).map(c =>
        c.classList.contains("wlx-chip-vote")
            ? (c.querySelector("i.bi-check-lg.wlx-vote-selected") ? "✓" : c.querySelector("i.bi-x-lg.wlx-vote-rejected") ? "✗" : "?") +
              " " + c.querySelector(".visually-hidden").textContent
            : c.classList.contains("wlx-chip-comments") ? "comments" : c.className);
    return [group.getAttribute("data-rate"), button(t, 1).getAttribute("aria-pressed"),
        button(t, -1).getAttribute("aria-pressed"), chips];
}

describe("a binary round's tiles", () => {

    test("show the stored vote at load, as the server draws it", () => {
        const { selected, unrated } = binaryGallery();
        expect(state(selected)).toEqual(["1", "true", "false", ["✓ Selected", "comments"]]);
        expect(state(unrated)).toEqual(["0", "false", "false", []]);
    });

    test("vote by a click on ✓, with the page's CSRF token and rating, shown once stored", () => {
        const { unrated } = binaryGallery();
        click(button(unrated, 1));
        expect(requests).toHaveLength(1);
        expect(requests[0].options).toEqual({
            type: "POST", url: "/rate/round/1/pageid/102/select/1?rates=5", headers: { "Csrf-Token": "fixture-csrf-token" }
        });
        expect(unrated.querySelector(".wlx-tile-votes").getAttribute("aria-busy")).toBe("true");
        expect(state(unrated)).toEqual(["0", "false", "false", []]); // not before it is stored
        requests[0].answer.resolve("success");
        expect(unrated.querySelector(".wlx-tile-votes").hasAttribute("aria-busy")).toBe(false);
        expect(state(unrated)).toEqual(["1", "true", "false", ["✓ Selected"]]);
        expect(window.alert).not.toHaveBeenCalled();
    });

    test("vote by a click on a button's glyph, as on the button", () => {
        const { unrated } = binaryGallery();
        click(button(unrated, -1).querySelector("i"));
        expect(requests[0].options.url).toBe("/rate/round/1/pageid/102/select/-1?rates=5");
        requests[0].answer.resolve("success");
        expect(state(unrated)).toEqual(["-1", "false", "true", ["✗ Rejected"]]);
    });

    test("undo the vote by its pressed button: 0, the vote chip gone, the comments kept", () => {
        const { selected } = binaryGallery();
        click(button(selected, 1));
        expect(requests[0].options.url).toBe("/rate/round/1/pageid/101/select/0?rates=5");
        requests[0].answer.resolve("success");
        expect(state(selected)).toEqual(["0", "false", "false", ["comments"]]);
    });

    test("change a vote by the other button, its chip before the comments", () => {
        const { selected } = binaryGallery();
        click(button(selected, -1));
        expect(requests[0].options.url).toBe("/rate/round/1/pageid/101/select/-1?rates=5");
        requests[0].answer.resolve("success");
        expect(state(selected)).toEqual(["-1", "false", "true", ["✗ Rejected", "comments"]]);
        expect(selected.querySelectorAll(".wlx-tile-chips")).toHaveLength(1);
    });

    test("send no second vote while one is pending", () => {
        const { unrated } = binaryGallery();
        click(button(unrated, 1));
        click(button(unrated, -1));
        click(button(unrated, 1));
        expect(requests).toHaveLength(1);
        requests[0].answer.resolve("success");
        click(button(unrated, -1));
        expect(requests).toHaveLength(2);
        expect(requests[1].options.url).toBe("/rate/round/1/pageid/102/select/-1?rates=5");
    });

    test("show a pending vote: the group busy, its ✓ and ✗ disabled until it is stored or fails", () => {
        const { unrated, selected } = binaryGallery();
        const disabled = t => [button(t, 1), button(t, -1)].map(b => b.getAttribute("aria-disabled"));
        expect(disabled(unrated)).toEqual([null, null]);
        click(button(unrated, 1));
        expect(unrated.querySelector(".wlx-tile-votes").getAttribute("aria-busy")).toBe("true");
        expect(disabled(unrated)).toEqual(["true", "true"]);
        expect(disabled(selected)).toEqual([null, null]); // the other tiles' not
        requests[0].answer.resolve("success");
        expect(disabled(unrated)).toEqual([null, null]);
        click(button(selected, -1));
        expect(disabled(selected)).toEqual(["true", "true"]);
        requests[1].answer.reject({ status: 409, responseJSON: { error: "round_closed" } });
        expect(disabled(selected)).toEqual([null, null]);
    });

    test("vote by a pointer only if it came down on the button: a tap on the image under a hidden ✓ is none", () => {
        const { unrated } = binaryGallery();
        const down = el => el.dispatchEvent(new MouseEvent("pointerdown", { bubbles: true, cancelable: true }));
        const pointerClick = el => el.dispatchEvent(new MouseEvent("click", { bubbles: true, cancelable: true, detail: 1 }));
        down(unrated.querySelector(".wlx-tile-link img")); // the finger on the image
        pointerClick(button(unrated, 1)); // its click on the ✓ that its hover showed
        expect(requests).toHaveLength(0);
        click(button(unrated, 1)); // the keyboard's (detail 0) votes
        expect(requests).toHaveLength(1);
        requests[0].answer.resolve("success");
        down(button(unrated, -1).querySelector("i")); // down on the ✗'s glyph
        pointerClick(button(unrated, -1));
        expect(requests).toHaveLength(2);
        expect(requests[1].options.url).toBe("/rate/round/1/pageid/102/select/-1?rates=5");
    });

    test("keep the stored vote shown if a vote fails, and say why", () => {
        const { selected } = binaryGallery();
        click(button(selected, 1));
        requests[0].answer.reject({ status: 409, responseJSON: { error: "round_closed" } });
        expect(state(selected)).toEqual(["1", "true", "false", ["✓ Selected", "comments"]]);
        expect(selected.querySelector(".wlx-tile-votes").hasAttribute("aria-busy")).toBe(false);
        expect(window.alert).toHaveBeenCalledWith(document.querySelector("#holder").getAttribute("data-vote-closed"));
        click(button(selected, 1)); // and vote again
        expect(requests).toHaveLength(2);
    });

    test("vote on a tile added later, through the one listener", () => {
        const { unrated } = binaryGallery();
        const added = unrated.cloneNode(true);
        added.setAttribute("data-page-id", "150");
        added.querySelector(".wlx-tile-votes").setAttribute("data-page-id", "150");
        document.querySelector("#gallery-tiles").appendChild(added);
        click(button(added, 1));
        expect(requests[0].options.url).toBe("/rate/round/1/pageid/150/select/1?rates=5");
        requests[0].answer.resolve("success");
        expect(state(added)).toEqual(["1", "true", "false", ["✓ Selected"]]);
        expect(state(unrated)).toEqual(["0", "false", "false", []]);
    });

    test("vote nothing on a click elsewhere on the tile", () => {
        const { selected } = binaryGallery();
        [selected.querySelector(".wlx-tile-link img"), selected.querySelector(".wlx-tile-votes"),
            selected.querySelector(".wlx-tile-chips")].forEach(click);
        expect(requests).toHaveLength(0);
    });

    test("show the vote's time now in an order by vote time, one chip, the mark first", () => {
        window.wlxVoteTime = { format: (iso, lang, zone, now, year) => (year ? "25 Dec 2026, 10:00" : "10:00") };
        const { unrated } = binaryGallery();
        document.querySelector("#gallery-tiles").setAttribute("data-vote-times", "true");
        const start = Date.now();
        click(button(unrated, 1));
        requests[0].answer.resolve("success");
        const chip = unrated.querySelector(".wlx-chip-vote");
        expect(Date.parse(chip.querySelector(".wlx-chip-shown time").getAttribute("datetime"))).toBeGreaterThanOrEqual(start - 1000);
        expect(Array.from(chip.querySelector(".wlx-chip-shown").children).map(c => c.className)).toEqual(
            ["bi wlx-chip-mark bi-check-lg wlx-vote-selected", "wlx-chip-time"]);
        expect(chip.querySelector(".visually-hidden").textContent).toBe("Selected, 10:00");
        expect(chip.title).toBe("Selected, 25 Dec 2026, 10:00");
        // undone: no chip, no time
        click(button(unrated, 1));
        requests[1].answer.resolve("success");
        expect(unrated.querySelector(".wlx-chip-vote")).toBeNull();
        delete window.wlxVoteTime;
    });

    test("show the vote's time also on a tile taken off the page before the answer (the windowing trial)", () => {
        window.wlxVoteTime = { format: (iso, lang, zone, now, year) => (year ? "25 Dec 2026, 10:00" : "10:00") };
        const { unrated } = binaryGallery();
        const list = document.querySelector("#gallery-tiles");
        list.setAttribute("data-vote-times", "true");
        click(button(unrated, 1));
        // its row taken out while the vote is pending, put back after the answer
        const next = unrated.nextSibling;
        unrated.remove();
        requests[0].answer.resolve("success");
        list.insertBefore(unrated, next);
        expect(unrated.querySelector(".wlx-chip-vote .wlx-chip-time")).not.toBeNull();
        delete window.wlxVoteTime;
    });

    test("show no time in another order", () => {
        const { unrated } = binaryGallery();
        click(button(unrated, 1));
        requests[0].answer.resolve("success");
        expect(unrated.querySelector(".wlx-chip-time")).toBeNull();
    });
});

/** The by-rate list as galleryByRate renders it for the juror: files rated `rates`, ranked in
 * that order, each with its thumbnail (a link to its large view), its static stars, and the
 * hidden hint above the list. In an order by vote time (`times`: each file's vote time, "" for a
 * rated file without one), the list's data-vote-times and a rated file's vote chip on its
 * thumbnail (thumbChips: snippets.voteChip, its time alone), from the page's chip templates;
 * `comments` (index: count) a file's comment chip after it, a link to its large view's comments. */
function byRateList(rates, options = { number: 5, half: false }, times = null, comments = {}) {
    const voteChip = (rate, i) => {
        if (!times || !rate) return "";
        const at = times[i];
        const words = at || "Time not recorded";
        return '<span class="badge wlx-chip wlx-chip-vote" title="' + words + '"><span class="wlx-chip-shown" aria-hidden="true">' +
            (at ? '<span class="wlx-chip-time"><time class="wlx-vote-time" datetime="' + at + '">' + at + '</time></span>'
                : '<span class="wlx-chip-time wlx-vote-time-none">Time not recorded</span>') +
            '</span><span class="visually-hidden">' + words + '</span></span>';
    };
    const commentChip = i => !comments[i] ? "" :
        '<a class="badge wlx-chip wlx-chip-comments" href="/large/round/2/user/1/pageid/' + (201 + i) + '?sort=latest-vote#comments"' +
        ' title="' + comments[i] + ' comments: open the comments"><i class="bi bi-chat-left-text-fill" aria-hidden="true"></i>' +
        '<span class="wlx-chip-shown" aria-hidden="true">' + comments[i] + '</span><span class="visually-hidden">' +
        comments[i] + ' comments: open the comments</span></a>';
    const chips = (rate, i) => {
        const inner = voteChip(rate, i) + commentChip(i);
        // whitespace between the chips, as Twirl leaves it
        return inner ? '<div class="wlx-tile-foot"><div class="wlx-tile-chips">\n' + voteChip(rate, i) + '\n' + commentChip(i) +
            '\n</div></div>' : "";
    };
    const files = rates.map((rate, i) =>
        '<div class="wlx-tile wlx-r-130 wlx-cap-5" data-page-id="' + (201 + i) + '" data-file-anchor="' + (201 + i) + '">' +
        '<a class="wlx-tile-link" href="/large/round/2/user/1/pageid/' + (201 + i) +
        '"><img alt="File:Image ' + (201 + i) + '.jpg"></a>' +
        '<div class="rank-line wlx-byrate-line"><b>' + (i + 1) + '.</b>' +
        '<span class="rate-stars"><span class="wlx-byrate-stars" data-round-id="2" data-page-id="' + (201 + i) +
        '" data-rate="' + rate + '"><i class="bi bi-star wlx-star"></i></span>' +
        '<span class="wlx-rate-text">' + rate + '</span></span>' + chips(rate, i) + '</div></div>').join("");
    document.body.innerHTML =
        (times ? TEMPLATES : '') +
        '<p class="wlx-byrate-hint" hidden>Changed rates are re-sorted when the page is reloaded</p>' +
        '<div class="row" data-csrf-token="token-1" data-vote-closed="Closed." data-stars-number="' + options.number +
        '" data-stars-half="' + options.half + '" data-changed-title="Rate changed"' +
        (options.criterion ? ' data-stars-criterion="' + options.criterion + '"' : '') +
        (times ? ' data-vote-times="true"' : '') + '>' +
        '<div class="wlx-tiles">' + files + '</div></div>';
    addListStars(document.querySelector("[data-stars-number]"));
    return Array.from(document.querySelectorAll(".wlx-tile"));
}

const hint = () => document.querySelector(".wlx-byrate-hint");
const listStars = box => box.querySelector(".wlx-tile-stars");
const rateText = box => box.querySelector(".wlx-rate-text").textContent;
const order = () => Array.from(document.querySelectorAll(".wlx-tile"))
    .map(b => b.dataset.pageId + ":" + b.querySelector(".rank-line b").textContent);

describe("the juror's by-rate list", () => {

    test("puts stars from each file's stored rate in place of the static ones", () => {
        const boxes = byRateList([5, 3, 0]);
        expect(boxes.map(b => drawn(listStars(b)))).toEqual(["*****", "***..", "....."]);
        boxes.forEach(b => expect(b.querySelectorAll(".wlx-byrate-stars > i.wlx-star")).toHaveLength(0));
        expect(hint().hidden).toBe(true);
        boxes.forEach(b => expect(b.classList.contains("wlx-rate-changed")).toBe(false));
    });

    test("shows a stored vote in the rate text and marks the file changed, keeping its place and rank", () => {
        const boxes = byRateList([5, 3, 1]);
        star(listStars(boxes[2]), 4).trigger("click");
        expect(requests[0].options).toEqual({
            type: "POST", url: "/rate/round/2/pageid/203/select/4", headers: { "Csrf-Token": "token-1" }
        });
        // shown at once in the stars, the text and the mark only once stored
        expect(drawn(listStars(boxes[2]))).toBe("****.");
        expect(rateText(boxes[2])).toBe("1");
        expect(hint().hidden).toBe(true);

        requests[0].answer.resolve("success");
        expect(rateText(boxes[2])).toBe("4");
        expect(boxes[2].classList.contains("wlx-rate-changed")).toBe(true);
        expect(boxes[2].getAttribute("title")).toBe("Rate changed");
        expect(hint().hidden).toBe(false);
        expect(order()).toEqual(["201:1.", "202:2.", "203:3."]);
        [boxes[0], boxes[1]].forEach(b => {
            expect(b.classList.contains("wlx-rate-changed")).toBe(false);
            expect(b.hasAttribute("title")).toBe(false);
        });
    });

    test("rates a round of one criterion's criterion (data-stars-criterion), as a rated round's rate", () => {
        const boxes = byRateList([0, 2], { number: 10, half: false, criterion: 6 });
        star(listStars(boxes[0]), 7).trigger("click");
        expect(requests[0].options.url).toBe("/rate/round/2/pageid/201/select/7?criteria=6");
        requests[0].answer.resolve("success");
        expect(rateText(boxes[0])).toBe("7");
        $(listStars(boxes[1])).find("i.raty-cancel").trigger("click");
        expect(requests[1].options.url).toBe("/rate/round/2/pageid/202/select/0?criteria=6");
    });

    test("unrates with the cancel icon: the text 0", () => {
        const boxes = byRateList([3]);
        $(listStars(boxes[0])).find("i.raty-cancel").trigger("click");
        expect(requests[0].options.url).toBe("/rate/round/2/pageid/201/select/0");
        requests[0].answer.resolve("success");
        expect(rateText(boxes[0])).toBe("0");
        expect(boxes[0].classList.contains("wlx-rate-changed")).toBe(true);
    });

    test("shows a half-star round's rate text in stored units: star 4's left half gives 7", () => {
        const boxes = byRateList([10], { number: 5, half: true });
        expect(drawn(listStars(boxes[0]))).toBe("*****");
        clickHalf(listStars(boxes[0]), 4, "left");
        requests[0].answer.resolve("success");
        expect(rateText(boxes[0])).toBe("7");
    });

    test("drops the mark when the file is back at its rate at load, keeping the hint", () => {
        const boxes = byRateList([3]);
        star(listStars(boxes[0]), 5).trigger("click");
        requests[0].answer.resolve("success");
        star(listStars(boxes[0]), 3).trigger("click");
        requests[1].answer.resolve("success");
        expect(rateText(boxes[0])).toBe("3");
        expect(boxes[0].classList.contains("wlx-rate-changed")).toBe(false);
        expect(boxes[0].hasAttribute("title")).toBe(false);
        expect(hint().hidden).toBe(false);
    });

    test("updates the text once per stored vote, a click while one is pending sending nothing", () => {
        const boxes = byRateList([3]);
        const el = listStars(boxes[0]);
        star(el, 5).trigger("click");
        star(el, 1).trigger("click");
        expect(requests).toHaveLength(1);
        requests[0].answer.resolve("success");
        expect(rateText(boxes[0])).toBe("5");
        star(el, 1).trigger("click");
        requests[1].answer.reject({ status: 500 });
        $(el).trigger("mouseleave");
        expect(rateText(boxes[0])).toBe("5");
        expect(drawn(el)).toBe("*****");
        expect(boxes[0].classList.contains("wlx-rate-changed")).toBe(true);
    });

    test("keeps the text, the mark and the stars if a vote fails, and says why", () => {
        const boxes = byRateList([3]);
        star(listStars(boxes[0]), 5).trigger("click");
        requests[0].answer.reject({ status: 409, responseJSON: { error: "round_closed" } });
        $(listStars(boxes[0])).trigger("mouseleave");
        expect(drawn(listStars(boxes[0]))).toBe("***..");
        expect(rateText(boxes[0])).toBe("3");
        expect(boxes[0].classList.contains("wlx-rate-changed")).toBe(false);
        expect(hint().hidden).toBe(true);
        expect(window.alert).toHaveBeenCalledWith("Closed.");
    });
});

// The juror's by-rate list in an order by vote time (data-vote-times): a stored vote's time follows
// it in the vote chip in the file's rank line under its thumbnail (galleryByRate rankChips), as on the gallery's tiles, without a reload
// (listVoteTimeAfter): now for a changed vote, a chip added for a file unrated at load, first in
// its chips, gone when cleared, kept for the same vote and on a failed one; nothing in another
// order. The comment chip stays after it.
describe("the juror's by-rate list's vote times", () => {
    afterEach(() => { delete window.wlxVoteTime; });

    const row = box => box.querySelector(".rank-line > .wlx-tile-foot > .wlx-tile-chips");
    const chip = box => box.querySelector(".rank-line .wlx-chip-vote");
    const timeOf = box => chip(box) && chip(box).querySelector(".wlx-chip-time > time.wlx-vote-time");

    test("show now after a changed vote, formatted, in place of the time at load", () => {
        window.wlxVoteTime = { format: (iso, lang, zone, now, year) => `formatted ${iso}${year ? " year" : ""}` };
        const boxes = byRateList([3, 2], undefined, ["2026-01-02T03:04:05.678Z", "2026-01-03T03:04:05.678Z"]);
        const start = Date.now();
        star(listStars(boxes[0]), 5).trigger("click");
        // not before it is stored
        expect(timeOf(boxes[0]).getAttribute("datetime")).toBe("2026-01-02T03:04:05.678Z");
        requests[0].answer.resolve("success");
        const iso = timeOf(boxes[0]).getAttribute("datetime");
        expect(Date.parse(iso)).toBeGreaterThanOrEqual(start - 1000);
        expect(timeOf(boxes[0]).textContent).toBe("formatted " + iso);
        expect(timeOf(boxes[0]).title).toBe("formatted " + iso + " year");
        // the chip's words: the time, and with its year as its title (a rated round: no mark)
        expect(chip(boxes[0]).querySelector(".visually-hidden").textContent).toBe("formatted " + iso);
        expect(chip(boxes[0]).title).toBe("formatted " + iso + " year");
        expect(chip(boxes[0]).querySelector(".wlx-chip-mark")).toBeNull();
        expect(boxes[0].querySelectorAll(".wlx-chip-vote")).toHaveLength(1);
        expect(boxes[0].querySelectorAll(".wlx-tile-foot")).toHaveLength(1);
        // the other file's stays
        expect(timeOf(boxes[1]).getAttribute("datetime")).toBe("2026-01-03T03:04:05.678Z");
    });

    test("add the chip for a file unrated at load, before its comments, and replace 'not recorded'", () => {
        const boxes = byRateList([0, 4], undefined, ["", ""], { 0: 2 });
        expect(chip(boxes[0])).toBeNull();
        star(listStars(boxes[0]), 2).trigger("click");
        requests[0].answer.resolve("success");
        expect(timeOf(boxes[0])).not.toBeNull();
        expect(row(boxes[0]).firstElementChild).toBe(chip(boxes[0]));
        expect(row(boxes[0]).lastElementChild.classList.contains("wlx-chip-comments")).toBe(true);
        expect(row(boxes[0]).lastElementChild.getAttribute("href")).toBe("/large/round/2/user/1/pageid/201?sort=latest-vote#comments");
        // not in the thumbnail's link, nor on the thumbnail: after the stars in the rank line
        expect(chip(boxes[0]).closest("a")).toBeNull();
        expect(boxes[0].querySelector(".thumb .wlx-chip")).toBeNull();
        expect(row(boxes[0]).parentNode.previousElementSibling.classList.contains("rate-stars")).toBe(true);

        expect(chip(boxes[1]).querySelector(".wlx-chip-shown").textContent).toBe("Time not recorded");
        star(listStars(boxes[1]), 1).trigger("click");
        requests[1].answer.resolve("success");
        expect(timeOf(boxes[1])).not.toBeNull();
        expect(chip(boxes[1]).querySelector(".wlx-vote-time-none")).toBeNull();
    });

    test("go when the vote is cleared, the comments staying, and come back with the next vote", () => {
        const boxes = byRateList([3, 3], undefined, ["2026-01-02T03:04:05.678Z", "2026-01-02T03:04:05.678Z"], { 1: 1 });
        $(listStars(boxes[0])).find("i.raty-cancel").trigger("click");
        requests[0].answer.resolve("success");
        expect(chip(boxes[0])).toBeNull();
        expect(row(boxes[0])).toBeNull(); // no chips left: no row
        star(listStars(boxes[0]), 4).trigger("click");
        requests[1].answer.resolve("success");
        expect(timeOf(boxes[0])).not.toBeNull();
        expect(boxes[0].querySelectorAll(".wlx-tile-foot")).toHaveLength(1);

        $(listStars(boxes[1])).find("i.raty-cancel").trigger("click");
        requests[2].answer.resolve("success");
        expect(chip(boxes[1])).toBeNull();
        expect(Array.from(row(boxes[1]).children).map(c => c.className)).toEqual(["badge wlx-chip wlx-chip-comments"]);
    });

    test("stay for the same vote stored again, and on a failed vote", () => {
        const boxes = byRateList([3], undefined, ["2026-01-02T03:04:05.678Z"]);
        star(listStars(boxes[0]), 3).trigger("click");
        requests[0].answer.resolve("success");
        expect(timeOf(boxes[0]).getAttribute("datetime")).toBe("2026-01-02T03:04:05.678Z");
        star(listStars(boxes[0]), 5).trigger("click");
        requests[1].answer.reject({ status: 409, responseJSON: { error: "round_closed" } });
        expect(timeOf(boxes[0]).getAttribute("datetime")).toBe("2026-01-02T03:04:05.678Z");
    });

    test("are not shown in another order", () => {
        const boxes = byRateList([0, 3]);
        star(listStars(boxes[0]), 2).trigger("click");
        requests[0].answer.resolve("success");
        star(listStars(boxes[1]), 5).trigger("click");
        requests[1].answer.resolve("success");
        boxes.forEach(b => expect(chip(b)).toBeNull());
    });
});

// The rating the page shows (voteTexts' data-vote-rates, the round's rates id) goes with every vote, which the server
// compares with the round's: a page of an old rating votes nothing and the juror is told to reload
describe("the page's rating", () => {

    beforeEach(() => {
        document.querySelector("[data-csrf-token]").setAttribute("data-vote-rates", "5");
        document.querySelector("[data-csrf-token]").setAttribute("data-vote-rating-changed", "Rating changed: reload.");
    });

    test("is sent with a vote, after a criterion's", () => {
        const { el } = stars(2);
        star(el, 4).trigger("click");
        expect(requests[0].options.url).toBe("/rate/round/2/pageid/101/select/4?rates=5");
        expect(voteUrl({ roundId: "2", pageId: "101", criterion: "6" }, 3)).toBe("/rate/round/2/pageid/101/select/3?criteria=6&rates=5");
    });

    test("refused as changed: the stored stars again, and the page's text saying to reload", () => {
        const { el, item } = stars(3);
        star(el, 5).trigger("click");
        requests[0].answer.reject({ status: 409, responseJSON: { error: "round_rating_changed" } });
        $(el).trigger("mouseleave");
        expect(drawn(el)).toBe("***..");
        expect(item.rate).toBe("3");
        expect(window.alert).toHaveBeenCalledWith("Rating changed: reload.");
    });
});
