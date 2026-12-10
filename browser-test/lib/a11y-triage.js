// The tour's accessibility triage (pages.spec.js KNOWN; UI practices §9): which of a page's axe
// findings fail, and which triage entries are stale. Pure, so lib/a11y-triage.check.mjs tests it
// while KNOWN is empty.

/** The impacts that fail a page unless triaged. */
export const FAILING_IMPACTS = ['serious', 'critical'];

/** A page's findings (`{ rule, impact }`, axe's violations summarized) checked against its triage
  * entries (`known`: rule -> entry): `failing`, the serious or critical findings no entry covers;
  * `stale`, the entries whose rule has no serious or critical finding on the page. */
export function triage(found, known = {}) {
  const serious = found.filter((v) => FAILING_IMPACTS.includes(v.impact));
  return {
    failing: serious.filter((v) => !Object.hasOwn(known, v.rule)),
    stale: Object.keys(known).filter((rule) => !serious.some((v) => v.rule === rule)),
  };
}

/** The pages of `knownByPage` (page -> rule -> entry) that `pages` (the tour's names) lacks. */
export function unknownPages(knownByPage, pages) {
  const names = new Set(pages);
  return Object.keys(knownByPage).filter((name) => !names.has(name));
}
