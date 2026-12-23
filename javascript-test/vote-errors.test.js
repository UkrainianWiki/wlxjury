/** @jest-environment node */
"use strict";

const { voteErrorMessage, voteErrorTexts } = require("../public/javascripts/vote-errors");

const texts = {
    signedOut: "SIGNED OUT",
    expired: "EXPIRED",
    closed: "CLOSED",
    paused: "PAUSED",
    invalidRate: "INVALID RATE",
    ratingChanged: "RATING CHANGED",
    notFound: "NOT FOUND",
    forbidden: "FORBIDDEN",
    failed: "FAILED",
    reference: "Ref {0}",
    loginUrl: "/login?returnTo=%2Fgallery"
};

describe("voteErrorMessage", () => {

    test("tells a signed-out juror to sign in again", () => {
        expect(voteErrorMessage(401, { error: "unauthenticated" }, texts)).toBe("SIGNED OUT");
    });

    test("tells the juror to reload a page whose CSRF token was refused", () => {
        expect(voteErrorMessage(403, { error: "csrf", reference: "0a1b2c3d" }, texts)).toBe("EXPIRED");
        // the filter's answer without the app's handler: not JSON
        expect(voteErrorMessage(403, null, texts)).toBe("EXPIRED");
    });

    test("says a denied juror can no longer vote, with the denial's reference", () => {
        // e.g. a juror made an organizer (Secured.VotePermission)
        expect(voteErrorMessage(403, { error: "forbidden", reference: "0a1b2c3d" }, texts)).toBe("FORBIDDEN Ref 0a1b2c3d");
        expect(voteErrorMessage(403, { error: "forbidden" }, texts)).toBe("FORBIDDEN");
    });

    test("says the round is closed", () => {
        expect(voteErrorMessage(409, { error: "round_closed" }, texts)).toBe("CLOSED");
    });

    test("says the round is paused while its files are being updated", () => {
        expect(voteErrorMessage(409, { error: "round_paused" }, texts)).toBe("PAUSED");
        // another conflict: closed
        expect(voteErrorMessage(409, null, texts)).toBe("CLOSED");
    });

    test("says the round's rating changed since the page, to reload: nothing saved", () => {
        expect(voteErrorMessage(409, { error: "round_rating_changed" }, texts)).toBe("RATING CHANGED");
    });

    test("tells the juror to reload a page that sent no rating", () => {
        expect(voteErrorMessage(400, { error: "invalid_rates" }, texts)).toBe("EXPIRED");
    });

    test("says the round doesn't take the rate", () => {
        expect(voteErrorMessage(400, { error: "invalid_rate" }, texts)).toBe("INVALID RATE");
        // another bad request: generic
        expect(voteErrorMessage(400, null, texts)).toBe("FAILED");
    });

    test("says the file is no longer the juror's", () => {
        expect(voteErrorMessage(404, { error: "not_found" }, texts)).toBe("NOT FOUND");
        expect(voteErrorMessage(404, null, texts)).toBe("FAILED");
    });

    test("is generic for any other failure, with the reference if the body has one", () => {
        expect(voteErrorMessage(500, null, texts)).toBe("FAILED");
        expect(voteErrorMessage(0, undefined, texts)).toBe("FAILED");
        expect(voteErrorMessage(500, { reference: "deadbeef" }, texts)).toBe("FAILED Ref deadbeef");
        expect(voteErrorMessage(500, "<html>", texts)).toBe("FAILED");
    });
});

describe("voteErrorTexts", () => {

    function element(attributes) {
        return { getAttribute: name => (name in attributes ? attributes[name] : null) };
    }

    test("reads the page's texts from its data-vote-* attributes", () => {
        const read = voteErrorTexts(element({
            "data-vote-signed-out": "Déconnecté",
            "data-vote-expired": "Expirée",
            "data-vote-closed": "Fermé",
            "data-vote-paused": "En pause",
            "data-vote-invalid-rate": "Note refusée",
            "data-vote-rating-changed": "Notation changée",
            "data-vote-not-found": "Plus attribué",
            "data-vote-forbidden": "Plus de vote",
            "data-vote-failed": "Échec",
            "data-vote-reference": "Référence : {0}",
            "data-vote-login-url": "/login"
        }));
        expect(read).toEqual({
            signedOut: "Déconnecté", expired: "Expirée", closed: "Fermé", paused: "En pause", invalidRate: "Note refusée", ratingChanged: "Notation changée", notFound: "Plus attribué",
            forbidden: "Plus de vote", failed: "Échec",
            reference: "Référence : {0}", loginUrl: "/login"
        });
        expect(voteErrorMessage(403, { error: "forbidden", reference: "0a1b2c3d" }, read))
            .toBe("Plus de vote Référence : 0a1b2c3d");
        expect(voteErrorMessage(500, { reference: "0a1b2c3d" }, read)).toBe("Échec Référence : 0a1b2c3d");
    });

    test("falls back to English without the attributes, and to no login page", () => {
        const read = voteErrorTexts(null);
        expect(read.expired).toBe("This page has expired. Reload it and vote again.");
        expect(read.forbidden).toBe("You can no longer vote in this round. Reload the page.");
        expect(read.ratingChanged).toBe("This round's rating has changed since the page was opened, so your vote wasn't saved. Reload the page and vote again.");
        expect(read.loginUrl).toBe("");
    });
});
