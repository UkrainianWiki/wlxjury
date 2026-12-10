// A unit check of the tour's accessibility triage (node lib/a11y-triage.check.mjs): pages.spec.js's
// KNOWN is empty, so the tour alone would never show that a stale entry or an unknown page fails.
import assert from 'node:assert/strict';
import { triage, unknownPages } from './a11y-triage.js';

const contrast = { rule: 'color-contrast', impact: 'serious' };
const name = { rule: 'button-name', impact: 'critical' };
const minor = { rule: 'region', impact: 'moderate' };

// an untriaged serious or critical finding fails; a moderate one doesn't
assert.deepEqual(triage([contrast, name, minor]), { failing: [contrast, name], stale: [] });
// a triaged one doesn't fail, and its entry isn't stale
assert.deepEqual(triage([contrast, minor], { 'color-contrast': 'U19' }), { failing: [], stale: [] });
// an entry whose rule finds nothing is stale, beside the page's own failure
assert.deepEqual(triage([name], { 'color-contrast': 'U19' }), { failing: [name], stale: ['color-contrast'] });
// an entry whose rule finds only something moderate is stale too: it no longer exempts anything
assert.deepEqual(triage([{ rule: 'color-contrast', impact: 'moderate' }], { 'color-contrast': 'U19' }),
  { failing: [], stale: ['color-contrast'] });
// no findings, no entries
assert.deepEqual(triage([]), { failing: [], stale: [] });

// a page KNOWN names that the tour doesn't open is reported; the tour's own aren't
assert.deepEqual(unknownPages({ login: { 'color-contrast': 'U19' }, 'round info, admin': { 'link-name': 'U20' } },
  ['login', 'round info']), ['round info, admin']);
assert.deepEqual(unknownPages({}, ['login']), []);

console.log('[a11y-triage] untriaged findings fail; a stale entry and an unknown page are reported');
