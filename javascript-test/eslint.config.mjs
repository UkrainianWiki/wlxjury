// The compatibility lint of our page scripts (docs/ui/practices.md §6.1a; testing §10): every
// browser API they use must exist in the supported browsers, the repository's .browserslistrc
// (eslint-plugin-compat, from MDN's browser-compat-data); and their syntax must parse as ES2022,
// what Chrome 109 and Firefox 115 run. Beside it, the CSP's rule for scripts (UI practices §2.1,
// secure-coding §5): no style attribute or <style> element set by a script, and no jQuery
// .toggle()/.show()/.hide() (they write display, which loses to Bootstrap's [hidden]); CSSOM writes
// (el.style.x, style.setProperty, jQuery's .css()) stay allowed, as the policy doesn't restrict
// them. Not a style guide. Run from the repository's root: npm --prefix javascript-test run lint.
import compat from 'eslint-plugin-compat';
import globals from 'globals';

const STYLE_HOW = 'a class, or the hidden attribute (el.hidden, .prop(\'hidden\', …)): UI practices §2.1';

/** The style writes the CSP's style-src without 'unsafe-inline' blocks, and jQuery's display
  * toggles; classList.toggle is a class, not a style. */
const noInlineStyle = [
  {
    selector: "CallExpression[callee.property.name=/^(setAttribute|attr)$/][arguments.0.value=/^style$/i]",
    message: `A style attribute set by a script: the CSP blocks it; use ${STYLE_HOW}.`,
  },
  {
    selector: "CallExpression[callee.property.name='createElement'][arguments.0.value=/^style$/i]",
    message: 'A <style> element made by a script: the CSP blocks it; put the rule in a stylesheet.',
  },
  {
    selector: "CallExpression[callee.property.name=/^(show|hide|toggle)$/]" +
      ":not([callee.object.property.name='classList'])",
    message: `jQuery's .show()/.hide()/.toggle() write display, which loses to Bootstrap's [hidden]; use ${STYLE_HOW}.`,
  },
];

export default [
  {
    // the vendored, patched gallery and jQuery plugins (UI practices §7): upstream code we don't
    // rewrite; the browser tests run them in all three engines
    ignores: [
      'public/javascripts/unitegallery.js',
      'public/javascripts/ug-theme-tiles.js',
      'public/javascripts/jquery.hotkeys.js',
      'public/javascripts/jquery.raty.js',
    ],
  },
  {
    // our scripts, and the lint's own self-test fixture (lint-selftest/, npm run lint:selftest)
    files: ['public/javascripts/**/*.js', 'javascript-test/lint-selftest/**/*.js'],
    plugins: { compat },
    languageOptions: {
      ecmaVersion: 2022,
      sourceType: 'script',
      globals: { ...globals.browser, module: 'readonly' },
    },
    linterOptions: { reportUnusedDisableDirectives: 'error' },
    rules: {
      'compat/compat': 'error',
      'no-restricted-syntax': ['error', ...noInlineStyle],
    },
  },
];
