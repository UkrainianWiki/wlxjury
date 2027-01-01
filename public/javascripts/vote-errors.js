/**
 * What a juror is told when a vote on a gallery tile (tile-votes.js) fails, in the
 * page's language: the texts are rendered into the page as data-vote-* attributes of the
 * element with data-csrf-token (web/app/views/gallery.scala.html).
 *
 * voteErrorMessage(status, body, texts) – pure: the message for the response's status
 *   and JSON body (null if it has none). selectWS answers
 *     401 {error: "unauthenticated"}           signed out
 *     403 {error: "csrf", reference}           the CSRF filter (CsrfErrorHandler): the page's
 *                                              token is stale, or the session is gone
 *     403 {error: "forbidden", reference}      a denial (SecuredController.onUnAuthorizedJson): e.g. a
 *                                              juror made an organizer, who votes no more
 *                                              (Secured.VotePermission); with the reference
 *     409 {error: "round_closed"}              the round is not open for voting
 *     409 {error: "round_paused"}              the round is paused while a job moves its files
 *                                              (seconds for a juror added, minutes for a source change)
 *     409 {error: "round_rating_changed"}      the round's vote type or highest rate changed since the
 *                                              page was opened: nothing saved, reload
 *     400 {error: "invalid_rates", reference}  the rating the page sent is none (a broken page): reload
 *     400 {error: "invalid_rate", reference}   a rate the round doesn't take (a page from
 *                                              before the round's rates changed)
 *     404 {error: "not_found", reference}      a file the juror has no selection for in the
 *                                              round (no longer assigned to them)
 *   (a 400's or 404's reference, of its json_error line, is not shown: the text says what to do)
 *   anything else is a generic failure, with the reference if the body has one.
 * voteErrorTexts(el) – the texts from the element's data attributes.
 */

function voteErrorMessage(status, body, texts) {
    var error = body && typeof body === "object" ? body.error : undefined;
    var reference = body && typeof body === "object" && body.reference ? String(body.reference) : "";
    if (status === 401) return texts.signedOut;
    // the filter's CSRF failure, also when the body is not JSON; a denial has a reference
    if (status === 403 && error !== "forbidden") return texts.expired;
    if (status === 403) {
        return reference ? texts.forbidden + " " + texts.reference.replace("{0}", reference) : texts.forbidden;
    }
    if (status === 409 && error === "round_paused") return texts.paused;
    if (status === 409 && error === "round_rating_changed") return texts.ratingChanged;
    if (status === 409) return texts.closed;
    if (status === 400 && error === "invalid_rate") return texts.invalidRate;
    if (status === 400 && error === "invalid_rates") return texts.expired;
    if (status === 404 && error === "not_found") return texts.notFound;
    return reference ? texts.failed + " " + texts.reference.replace("{0}", reference) : texts.failed;
}

function voteErrorTexts(el) {
    function text(name, fallback) {
        var value = el && el.getAttribute("data-vote-" + name);
        return value || fallback;
    }
    return {
        signedOut: text("signed-out", "You have been signed out. Sign in again and reload the page."),
        expired: text("expired", "This page has expired. Reload it and vote again."),
        closed: text("closed", "This round is closed for voting."),
        paused: text("paused", "Files are being updated in this round; this may take a few minutes. Reload the page in a minute or two."),
        invalidRate: text("invalid-rate", "This round doesn't take that rate. Reload the page and vote again."),
        ratingChanged: text("rating-changed", "This round's rating has changed since the page was opened, so your vote wasn't saved. Reload the page and vote again."),
        notFound: text("not-found", "This file is no longer assigned to you. Reload the page."),
        forbidden: text("forbidden", "You can no longer vote in this round. Reload the page."),
        failed: text("failed", "Your vote could not be saved. Try again."),
        reference: text("reference", "Reference: {0}"),
        loginUrl: text("login-url", "")
    };
}

/* CommonJS export for Jest; ignored in the browser (no module object). */
if (typeof module !== "undefined") {
    module.exports = {
        voteErrorMessage: voteErrorMessage,
        voteErrorTexts: voteErrorTexts
    };
}
