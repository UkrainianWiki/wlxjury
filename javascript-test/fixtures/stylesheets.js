"use strict";

// The stylesheets of the app's pages in the order web/app/views/layout.scala.html links them, with their media, so that
// a test that reads a computed style resolves ties as the pages do: Bootstrap (the WebJar's 5.3.8, here the npm
// package of the same version, package.json), Codex's tokens, codex-theme.css, theme.css, then main.css (screen
// only). Bootstrap Icons' font is left out: it styles only the icons. A change of the layout's links changes this list.

const fs = require("fs");
const path = require("path");

const root = path.join(__dirname, "../..");
const SHEETS = [
    ["javascript-test/node_modules/bootstrap/dist/css/bootstrap.min.css", ""],
    ["public/stylesheets/vendor/codex/codex-tokens.css", ""],
    ["public/stylesheets/codex-theme.css", ""],
    ["public/stylesheets/theme.css", ""],
    ["public/stylesheets/main.css", "screen"],
];

const texts = SHEETS.map(([file, media]) => [fs.readFileSync(path.join(root, file), "utf8"), media]);

module.exports = {
    /** Puts the layout's stylesheets in the document's head, in its order (replacing what the head had). */
    loadLayoutSheets(doc = document) {
        doc.head.innerHTML = texts.map(([css, media]) => `<style${media ? ` media="${media}"` : ""}>${css}</style>`).join("");
    },

    /** Empties the document's head. */
    unloadSheets(doc = document) {
        doc.head.innerHTML = "";
    },
};
