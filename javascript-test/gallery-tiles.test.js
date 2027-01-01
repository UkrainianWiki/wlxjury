"use strict";

// The shared tiles' and the comments report's thumbnails (gallery-tiles.js): one that fails to load leaves its box
// grey with the failure's mark (wlx-thumb-failed on the tile's link, or on the report's thumbnail link), whether it
// failed before the page was parsed or after; one that loads later loses the mark; any other image is left alone.

/** A page as snippets/galleryTiles and the comments report render it: two tiles, a report row and another image. */
function page() {
    document.body.innerHTML =
        '<div class="wlx-tiles">' +
        '<div class="wlx-tile wlx-r-130" data-page-id="201"><a class="wlx-tile-link" href="/large/201">' +
        '<img id="a" alt="File:A.jpg" src="/wikipedia/commons/thumb/a/ab/A.jpg/333px-A.jpg"></a></div>' +
        '<div class="wlx-tile wlx-r-075" data-page-id="202"><a class="wlx-tile-link" href="/large/202">' +
        '<img id="b" alt="File:B.jpg" src="/wikipedia/commons/thumb/b/bc/B.jpg/187px-B.jpg"></a></div>' +
        '</div>' +
        '<article class="wlx-comments-row"><a class="wlx-comments-thumb" href="/large/203">' +
        '<img id="c" alt="" src="/wikipedia/commons/thumb/c/cd/C.jpg/300px-C.jpg"></a></article>' +
        '<a class="other" href="/x"><img id="d" alt="" src="/other.png"></a>';
}

const img = id => document.getElementById(id);
const failed = id => img(id).parentElement.classList.contains("wlx-thumb-failed");

/** The image `id` as the browser leaves it: loaded (`width` px), or broken (naturalWidth 0), or not yet loaded. */
function state(id, { complete, naturalWidth }) {
    Object.defineProperty(img(id), "complete", { configurable: true, get: () => complete });
    Object.defineProperty(img(id), "naturalWidth", { configurable: true, get: () => naturalWidth });
}

let tiles;
beforeAll(() => {
    page();
    tiles = require("../public/javascripts/gallery-tiles.js");
});
beforeEach(page);

describe("a thumbnail that fails to load", () => {
    test("marks its tile's link failed, and only that one", () => {
        img("a").dispatchEvent(new Event("error"));
        expect([failed("a"), failed("b"), failed("c")]).toEqual([true, false, false]);
    });

    test("marks the comments report's thumbnail link failed", () => {
        img("c").dispatchEvent(new Event("error"));
        expect(failed("c")).toBe(true);
    });

    test("leaves an image outside the tiles and the report alone", () => {
        img("d").dispatchEvent(new Event("error"));
        expect(document.querySelectorAll(".wlx-thumb-failed")).toHaveLength(0);
    });

    test("loses the mark once it loads after all", () => {
        img("a").dispatchEvent(new Event("error"));
        img("a").dispatchEvent(new Event("load"));
        expect(failed("a")).toBe(false);
    });
});

describe("the thumbnails that failed before the page was parsed", () => {
    test("are marked, not those loaded or still loading (a lazy one not yet asked for)", () => {
        state("a", { complete: true, naturalWidth: 0 });
        state("b", { complete: true, naturalWidth: 187 });
        state("c", { complete: false, naturalWidth: 0 });
        tiles.markFailed(document);
        expect([failed("a"), failed("b"), failed("c")]).toEqual([true, false, false]);
    });

    test("are marked once the page is parsed", () => {
        jest.isolateModules(() => {
            page();
            state("b", { complete: true, naturalWidth: 0 });
            Object.defineProperty(document, "readyState", { configurable: true, get: () => "loading" });
            require("../public/javascripts/gallery-tiles.js");
            expect(failed("b")).toBe(false);
            document.dispatchEvent(new Event("DOMContentLoaded"));
            expect(failed("b")).toBe(true);
            delete document.readyState;
        });
    });

    test("an image without a src is not a failure", () => {
        img("a").removeAttribute("src");
        state("a", { complete: true, naturalWidth: 0 });
        tiles.markFailed(document);
        expect(failed("a")).toBe(false);
    });
});
