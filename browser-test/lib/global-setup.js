// Before any project: the fixture answers, with the accounts the tests need.
import { readServer, SESSION_TOUCH_MINUTES } from './server.js';

export default async function globalSetup() {
  const s = readServer();
  let ok = false;
  try {
    ok = (await fetch(new URL('/health/ready', s.baseUrl), { signal: AbortSignal.timeout(10_000) })).ok;
  } catch {
    ok = false;
  }
  if (!ok) throw new Error(`the fixture at ${s.baseUrl} doesn't answer: start it (node fixture-server.mjs start)`);
  if (!s.organizerRole || !s.jurors) {
    throw new Error('server.json has no organizerRole or jurors: restart the fixture with this checkout');
  }
  // a server refreshing sessions every few minutes changes the session cookie during the run,
  // which keeps Chromium from restoring a page from its back/forward cache (voting.spec.js, U23)
  if (!(s.sessionTouchMinutes >= SESSION_TOUCH_MINUTES)) {
    throw new Error(`server.json's sessionTouchMinutes is ${s.sessionTouchMinutes ?? 'missing'}, not ${SESSION_TOUCH_MINUTES}: `
      + 'restart the fixture with this checkout (node fixture-server.mjs stop, then start)');
  }
}
