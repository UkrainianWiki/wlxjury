"use strict";

// A juror's gallery reports the account's coarse screen profile (screen-profile.js): its density class and width
// bucket, and the POST sent only when they differ from the stored ones the page carries.

const { densityOf, widthOf, profileOf, init } = require("../public/javascripts/screen-profile.js");

/** The page's holder, as snippets/screenProfile.scala.html renders it: the stored values ("" for none). */
function holder(density, width) {
    document.body.innerHTML =
        `<div id="screen-profile" hidden data-screen-profile-url="/screen-profile" data-screen-density="${density}"
              data-screen-width="${width}" data-csrf-token="tok"></div>`;
    return document.getElementById("screen-profile");
}

/** A window of a `ratio` pixel ratio and a screen `width` CSS px wide, whose fetch answers `status`. */
function win(ratio, width, status = 204) {
    return {
        devicePixelRatio: ratio,
        screen: { width },
        innerWidth: 999,
        fetch: jest.fn(() => Promise.resolve({ ok: status >= 200 && status < 300, status })),
    };
}

describe("densityOf", () => {
    test("1 up to 1.5, 2 up to 2, 3 above; an unknown ratio 1", () => {
        expect([1, 1.25, 1.5, 1.75, 2, 2.25, 3, 4].map(densityOf)).toEqual([1, 1, 1, 2, 2, 3, 3, 3]);
        expect([undefined, 0, -1, NaN, "x"].map(densityOf)).toEqual([1, 1, 1, 1, 1]);
    });
});

describe("widthOf", () => {
    test("phone under 768, laptop under 1600, large from 1600", () => {
        expect([360, 767, 768, 1440, 1599, 1600, 2560].map(widthOf))
            .toEqual(["phone", "phone", "laptop", "laptop", "laptop", "large", "large"]);
    });

    test("an unknown width is a phone", () => {
        expect(widthOf(undefined)).toBe("phone");
    });
});

describe("profileOf", () => {
    test("the screen's width, else the window's", () => {
        expect(profileOf(win(2, 1440))).toEqual({ density: 2, width: "laptop" });
        expect(profileOf({ devicePixelRatio: 1, screen: {}, innerWidth: 1700 })).toEqual({ density: 1, width: "large" });
    });
    test("a bucket that doesn't turn: a phone by its narrower side, else its wider side's bucket", () => {
        const screen = (width, height, ratio = 2) => ({ devicePixelRatio: ratio, screen: { width, height } });
        expect([screen(390, 844, 3), screen(844, 390, 3)].map(profileOf).map((p) => p.width)).toEqual(["phone", "phone"]);
        expect([screen(820, 1180), screen(1180, 820)].map(profileOf).map((p) => p.width)).toEqual(["laptop", "laptop"]);
        expect([screen(1920, 1080, 1), screen(1080, 1920, 1)].map(profileOf).map((p) => p.width)).toEqual(["large", "large"]);
    });
});

describe("init", () => {
    test("posts a profile that differs from the stored one, with the CSRF header, and keeps it on the page", async () => {
        const h = holder("1", "laptop");
        const w = win(2, 1440);
        await expect(init(document, w)).resolves.toBe(true);
        expect(w.fetch).toHaveBeenCalledTimes(1);
        const [url, options] = w.fetch.mock.calls[0];
        expect(url).toBe("/screen-profile");
        expect(options.method).toBe("POST");
        expect(options.headers["Csrf-Token"]).toBe("tok");
        expect(options.body.toString()).toBe("density=2&width=laptop");
        expect(h.getAttribute("data-screen-density")).toBe("2");
        expect(h.getAttribute("data-screen-width")).toBe("laptop");
        // the page's values now the screen's: nothing sent again
        expect(init(document, w)).toBeNull();
        expect(w.fetch).toHaveBeenCalledTimes(1);
    });

    test("posts when none is stored", async () => {
        holder("", "");
        const w = win(1, 1920);
        await init(document, w);
        expect(w.fetch.mock.calls[0][1].body.toString()).toBe("density=1&width=large");
    });

    test("sends nothing when the stored profile is the screen's", () => {
        holder("3", "phone");
        const w = win(3, 390);
        expect(init(document, w)).toBeNull();
        expect(w.fetch).not.toHaveBeenCalled();
    });

    test("a refused report leaves the page's values: a later page sends it again", async () => {
        const h = holder("", "");
        const w = win(2, 1440, 400);
        await expect(init(document, w)).resolves.toBe(false);
        expect(h.getAttribute("data-screen-density")).toBe("");
    });

    test("a failed request is no error", async () => {
        holder("", "");
        const w = win(2, 1440);
        w.fetch = jest.fn(() => Promise.reject(new TypeError("offline")));
        await expect(init(document, w)).resolves.toBe(false);
    });

    test("nothing without the page's holder", () => {
        document.body.innerHTML = "";
        const w = win(2, 1440);
        expect(init(document, w)).toBeNull();
        expect(w.fetch).not.toHaveBeenCalled();
    });
});
