#!/usr/bin/env node
// Starts and stops the browser tests' server: gatling.setup.UiShotsServer, the Gatling fixture
// (a MariaDB testcontainer restored from data/cache/, built from the CSVs the first time) and the
// app with the production filters, the production content security policy (-Dui.csp=production)
// and CSRF checked on POSTs (-Dui.csrf=on); its image proxy fetches from a placeholder stub,
// never from Commons (-Dui.images=stub; -Dui.images=docs for the guides' screenshots, below).
// A session's last_seen is refreshed once a day, not every 5 minutes (-Dwlxjury.session.touchMinutes,
// lib/server.js SESSION_TOUCH_MINUTES), so a run's saved sessions never get a new cookie. A page
// polls a job it shows every 500 ms, not every 3 s (-Djobs.statusPollInterval, JOB_POLL), so a test
// that waits for a page's own reload after a job waits less (testing practices §10.4).
// docs/testing/practices.md §10.
//
//   node fixture-server.mjs start   # compiles, starts it in the background, waits for server.json
//   node fixture-server.mjs stop    # asks it to stop (target/ui-shots/server.stop) and waits
//
// The server's output goes to target/ui-shots/server-browser-test.log. The run is anonymous on
// Wikimedia: the Commons and scalawiki credentials are removed from the server's environment
// (CLAUDE.md, Testing). sbt: `java -jar $SBT_LAUNCHER` if set or at the Windows installer's
// path, else `sbt` on the PATH (CI).
//
// Outside CI the server takes an ordinary slot of the shared sbt lock through
// scripts/agent-check.py --lock, counted as a run of 8 GB (--run-gb 8; workflow practices §4.2):
// sbt runs of other worktrees go beside it when memory allows. The slot is held until the server
// stops; agent-check's own lines (a wait for a slot, LOCK BUSY) go to
// target/ui-shots/server-lock.log, and its owner is $AGENT_CHECK_OWNER, else
// fixture-server@<this checkout's folder name>. FIXTURE_TIMEOUT (seconds, default 7200) stops a
// server left running. Python 3: $PYTHON, else python3 (python on Windows). On CI (CI set, and
// not 0, false, no or off) each job is alone on its runner and sbt starts without the lock.
//
// agent-check is stopped through its stop file (target/ui-shots/server-lock.stop, --stop-file),
// never by a kill: a kill (TerminateProcess on Windows) runs none of its cleanup and leaves its
// slot until a later run finds nothing of it left (workflow §4.2). That is how `start` stops it
// when the server isn't ready in time or `start` itself gets SIGINT or SIGTERM (on POSIX also a SIGTERM to it), and how `stop`
// stops a server whose start was cut short (server.pid names a live process, no server.json):
// signals only to a process whose command line shows it is this checkout's start (Linux's /proc),
// the stop file alone where that can't be read, and nothing to any other process.
import { spawn } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { docsScreenshotsOn, SESSION_TOUCH_MINUTES } from './lib/server.js';

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const SHOTS = path.join(ROOT, 'target', 'ui-shots');
const SERVER_JSON = path.join(SHOTS, 'server.json');
const STOP_FILE = path.join(SHOTS, 'server.stop');
// the id of the process `start` spawned (sbt, or agent-check.py, which ends after sbt and then
// gives its slot of the lock back), which `stop` waits for: the server removes server.json before
// it shuts down (the app, its database container, sbt's own exit writing and removing files under
// target/)
const PID_FILE = path.join(SHOTS, 'server.pid');
const LOG = path.join(SHOTS, 'server-browser-test.log');
const LOCK_LOG = path.join(SHOTS, 'server-lock.log');
// agent-check's --stop-file: it stops the server and gives its slot back when this file appears
const AGENT_STOP = path.join(SHOTS, 'server-lock.stop');
const AGENT_CHECK = path.join(ROOT, 'scripts', 'agent-check.py');
// the fixture's database is larger than a test run's: counted as 8 GB, not the default 5
const RUN_GB = '8';
const LOCK_WAIT_S = 30 * 60;
/** Whether this is a CI job: CI set to anything but empty, 0, false, no or off. */
function ciOn(env = process.env) {
  return !['', '0', 'false', 'no', 'off'].includes((env.CI ?? '').trim().toLowerCase());
}
const LOCKED = !ciOn();
const OWNER = process.env.AGENT_CHECK_OWNER || `fixture-server@${path.basename(ROOT)}`;
const FIXTURE_TIMEOUT_S = Number(process.env.FIXTURE_TIMEOUT || 7200);
if (!Number.isInteger(FIXTURE_TIMEOUT_S) || FIXTURE_TIMEOUT_S <= 0) {
  throw new Error(`FIXTURE_TIMEOUT=${process.env.FIXTURE_TIMEOUT}: seconds, a whole number above 0`);
}
const WINDOWS_LAUNCHER = 'C:/Program Files (x86)/sbt/bin/sbt-launch.jar';
// a cold compile plus building the fixture from the CSVs; a cached fixture takes a few minutes;
// outside CI also the wait for a slot of the lock
const START_TIMEOUT_MS = 40 * 60 * 1000 + (LOCKED ? LOCK_WAIT_S * 1000 : 0);
const STOP_TIMEOUT_MS = 3 * 60 * 1000;
// how long agent-check gets to stop the server and give its slot back (it looks every 2 s, then
// gives the server's process group 10 s)
const AGENT_STOP_MS = 60 * 1000;
const CREDENTIALS = ['COMMONS_USER', 'COMMONS_PASSWORD', 'SCALAWIKI_LOGIN', 'SCALAWIKI_PASSWORD'];

// Docs mode (the user guides' screenshots, docs/user/images/README.md): the photos that
// docs-photos.py cached instead of the grey stub, with DOCS_SCREENSHOTS=1 or UI_IMAGES=docs;
// UI_IMAGES unset or stub keeps the stub, any other value is an error, and so is
// DOCS_SCREENSHOTS=1 with UI_IMAGES=stub (one of them is a mistake)
const UI_IMAGES = (process.env.UI_IMAGES ?? '').trim();
if (!['', 'stub', 'docs'].includes(UI_IMAGES)) throw new Error(`UI_IMAGES=${UI_IMAGES}: use docs or stub`);
if (docsScreenshotsOn() && UI_IMAGES === 'stub') {
  throw new Error('DOCS_SCREENSHOTS=1 needs the docs photos, not UI_IMAGES=stub: unset one of them');
}
const IMAGES = docsScreenshotsOn() || UI_IMAGES === 'docs' ? 'docs' : 'stub';
// DOCS_PHOTOS: the photo lists of docs mode (wlm-ua, wlm-intl, wle-ua, wle-intl, comma separated; default wlm-ua,wlm-intl)
const PHOTOS = (process.env.DOCS_PHOTOS || 'wlm-ua,wlm-intl').split(',').map((n) => n.trim()).filter(Boolean);
// how often a page polls a job it shows (jobs.statusPollInterval; conf/application.conf: 3 seconds)
const JOB_POLL = '500ms';
for (const name of PHOTOS) {
  if (!/^[a-z]+(-[a-z]+)*$/.test(name)) throw new Error(`DOCS_PHOTOS: '${name}' is not a list name (wlm-ua, wlm-intl, wle-ua, wle-intl)`);
}
const SBT_COMMANDS = [
  `set Test / javaOptions ++= Seq("-Xmx1g", "-Dfile.encoding=UTF-8", "-Dui.csp=production", "-Dui.csrf=on", "-Dui.images=${IMAGES}", "-Dui.photos=${PHOTOS.join(',')}", "-Dwlxjury.session.touchMinutes=${SESSION_TOUCH_MINUTES}", "-Djobs.statusPollInterval=${JOB_POLL}")`,
  // Play's Assets serves public/ from the classpath, which the test classpath lacks
  'set Test / unmanagedClasspath += Attributed.blank((Assets / packageBin).value)',
  'Test/runMain gatling.setup.UiShotsServer',
];

function sbtCommand() {
  const launcher = process.env.SBT_LAUNCHER || (fs.existsSync(WINDOWS_LAUNCHER) ? WINDOWS_LAUNCHER : null);
  // sbt's own JVM: 3g, as the sbt script below; a cold worktree's first compile of the tests ran
  // out of heap with 1g, and with 2g on CI (2026-11-30)
  if (launcher) return ['java', ['-Xmx3g', '-Dfile.encoding=UTF-8', '-jar', launcher, ...SBT_COMMANDS]];
  // through agent-check (no shell) Windows needs the batch file's own name
  const sbt = LOCKED && process.platform === 'win32' ? 'sbt.bat' : 'sbt';
  return [sbt, ['-J-Xmx3g', '-J-Dfile.encoding=UTF-8', ...SBT_COMMANDS]];
}

/** sbt itself on CI; elsewhere agent-check.py running it in a slot of the shared lock, with the
  * server's output in LOG (agent-check writes it: --log takes a new file). */
function serverCommand() {
  const [command, args] = sbtCommand();
  if (!LOCKED) return [command, args];
  return [python(), [AGENT_CHECK, '--lock', '--run-gb', RUN_GB, '--lock-wait', String(LOCK_WAIT_S),
    '--timeout', String(FIXTURE_TIMEOUT_S), '--owner', OWNER, '--stop-file', AGENT_STOP,
    '--log', LOG, '--', command, ...args]];
}

function python() {
  return process.env.PYTHON || (process.platform === 'win32' ? 'python' : 'python3');
}

async function answers(baseUrl) {
  try {
    const response = await fetch(new URL('/health/ready', baseUrl), { signal: AbortSignal.timeout(5000) });
    return response.ok;
  } catch {
    return false;
  }
}

function readServerJson() {
  try {
    return JSON.parse(fs.readFileSync(SERVER_JSON, 'utf8'));
  } catch {
    return null;
  }
}

async function start() {
  const running = readServerJson();
  if (running && (await answers(running.baseUrl))) {
    // a server of the other image mode would serve the wrong images: never reuse it
    if (running.images !== IMAGES) {
      throw new Error(`already serving ${running.baseUrl} with images '${running.images ?? 'unknown'}', ` +
        `not '${IMAGES}': stop it first (node fixture-server.mjs stop)`);
    }
    // a server refreshing sessions every few minutes changes the session cookie during a run
    // (voting.spec.js, U23): never reuse it
    if (running.sessionTouchMinutes !== SESSION_TOUCH_MINUTES) {
      throw new Error(`already serving ${running.baseUrl} with sessionTouchMinutes ${running.sessionTouchMinutes ?? 'unknown'}, ` +
        `not ${SESSION_TOUCH_MINUTES}: stop it first (node fixture-server.mjs stop)`);
    }
    console.log(`[fixture-server] already serving ${running.baseUrl} (images: ${IMAGES})`);
    return;
  }
  // a start cut short (killed while it waited for a slot or compiled) may still run: a second one
  // would run beside it, and its record would be lost
  const pending = readPid();
  if (pending > 0 && alive(pending) && spawnedByStart(pending) !== false) {
    throw new Error(`an earlier start (pid ${pending}, server.pid) still runs without a ready server: ` +
      'stop it first (node fixture-server.mjs stop)');
  }
  fs.mkdirSync(SHOTS, { recursive: true });
  for (const f of [SERVER_JSON, STOP_FILE, AGENT_STOP, PID_FILE]) fs.rmSync(f, { force: true });
  const env = { ...process.env };
  for (const name of CREDENTIALS) delete env[name];
  // agent-check's wait for a slot shows in LOCK_LOG as it happens
  if (LOCKED) env.PYTHONUNBUFFERED = '1';
  const [command, args] = serverCommand();
  fs.rmSync(LOG, { force: true });
  const log = fs.openSync(LOCKED ? LOCK_LOG : LOG, 'w');
  console.log(`[fixture-server] starting ${LOCKED ? 'agent-check --lock --run-gb ' + RUN_GB + ' … sbt' : command} … ` +
    `${SBT_COMMANDS.at(-1)}; log: ${path.relative(ROOT, LOG)}` + (LOCKED ? `, lock: ${path.relative(ROOT, LOCK_LOG)}` : ''));
  const started = Date.now();
  const child = spawn(command, args, {
    cwd: ROOT, env, detached: true, windowsHide: true, stdio: ['ignore', log, log],
    shell: process.platform === 'win32' && command === 'sbt',
  });
  let exited = null;
  let failed = null;
  child.on('exit', (code) => { exited = code ?? 'signal'; });
  child.on('error', (error) => {
    failed = error.code === 'ENOENT'
      ? `${command} was not found: ` + (LOCKED ? 'start needs Python 3 (set PYTHON to its path)' : 'sbt must be on the PATH')
      : `${command} could not be started: ${error.message}`;
  });
  // undefined when the command can't be spawned (the error event follows)
  if (child.pid) fs.writeFileSync(PID_FILE, String(child.pid));
  const see = `see ${LOG}` + (LOCKED ? ` and ${LOCK_LOG}` : '');
  // Ctrl+C or a SIGTERM to this script before the server is ready: the server and its slot go too
  let interrupted = null;
  const onSignal = (signal) => { interrupted ??= signal; };
  process.on('SIGINT', onSignal);
  process.on('SIGTERM', onSignal);
  try {
    while (true) {
      if (failed !== null) {
        fs.rmSync(PID_FILE, { force: true });
        throw new Error(failed);
      }
      if (exited !== null) {
        fs.rmSync(PID_FILE, { force: true });
        throw new Error(`the server exited (${exited}) before it was ready; ${see}`);
      }
      if (interrupted !== null) {
        await stopStarted(child.pid, () => exited !== null);
        console.error(`[fixture-server] ${interrupted} before the server was ready: stopped it`);
        process.exit(interrupted === 'SIGINT' ? 130 : 143);
      }
      if (Date.now() - started > START_TIMEOUT_MS) {
        await stopStarted(child.pid, () => exited !== null);
        throw new Error(`the server wasn't ready in ${START_TIMEOUT_MS / 60000} minutes; ${see}`);
      }
      const ready = readServerJson();
      if (ready && (await answers(ready.baseUrl))) {
        // a signal that came while the request was out stops it all the same
        if (interrupted !== null) continue;
        console.log(`[fixture-server] serving ${ready.baseUrl} after ${Math.round((Date.now() - started) / 1000)} s`);
        break;
      }
      await new Promise((resolve) => setTimeout(resolve, 2000));
    }
  } finally {
    process.off('SIGINT', onSignal);
    process.off('SIGTERM', onSignal);
  }
  child.unref();
}

/** Stops the process `start` spawned before its server was ready, so that agent-check gives its
  * slot back: its stop file (every platform; agent-check looks every 2 s), on POSIX also a SIGTERM
  * to its process group (agent-check forwards it to sbt's); on CI, where sbt runs without
  * agent-check, the SIGTERM (POSIX) or a kill (Windows). A kill is the last resort after
  * AGENT_STOP_MS: it leaves the slot until a later run finds nothing of it left (workflow §4.2).
  * With `signals` false (a pid that can't be verified as this checkout's start) only the stop
  * file is written: no signal or kill goes to a process that may be someone else's. `stopFile`:
  * the one the process watches (ui-shots.py's start names its own). Throws, keeping server.pid,
  * if the process still runs after it all. */
async function stopStarted(pid, ended = () => !alive(pid), signals = true, stopFile = AGENT_STOP) {
  if (!pid) return;
  if (LOCKED) fs.writeFileSync(stopFile, '');
  if (!signals) {
    // agent-check, if it is ours, stops itself on the stop file
  } else if (process.platform !== 'win32') {
    try {
      process.kill(-pid, 'SIGTERM');
    } catch {
      try { process.kill(pid, 'SIGTERM'); } catch { /* gone */ }
    }
  } else if (!LOCKED) {
    try { process.kill(pid); } catch { /* gone */ }
  }
  const deadline = Date.now() + AGENT_STOP_MS;
  while (!ended() && Date.now() < deadline) await new Promise((resolve) => setTimeout(resolve, 500));
  if (!ended() && !signals) {
    fs.rmSync(stopFile, { force: true });
    throw new Error(`pid ${pid} (server.pid) still runs after the stop file; it could not be verified as this ` +
      'checkout\'s start, so it was not signalled: check it by hand (workflow practices §4.6)');
  }
  if (!ended()) {
    console.error(`[fixture-server] pid ${pid} did not stop in ${AGENT_STOP_MS / 1000} s: killed; a slot it held ` +
      'is left until a later run finds nothing of it left (workflow practices §4.2)');
    try { process.kill(pid, 'SIGKILL'); } catch { /* gone */ }
    const killed = Date.now() + 10 * 1000;
    while (!ended() && Date.now() < killed) await new Promise((resolve) => setTimeout(resolve, 200));
    if (!ended()) {
      fs.rmSync(stopFile, { force: true });
      throw new Error(`pid ${pid} still runs after SIGKILL; server.pid is kept: check it by hand (workflow practices §4.6)`);
    }
  }
  // its server, if it got as far as server.json, is gone with it
  for (const f of [PID_FILE, stopFile, SERVER_JSON]) fs.rmSync(f, { force: true });
}

async function stop() {
  const pid = readPid();
  if (!fs.existsSync(SERVER_JSON)) {
    // a start cut short (killed before its server was ready): what it spawned may still run,
    // holding a slot of the lock
    const ours = pid > 0 && alive(pid) ? spawnedByStart(pid) : false;
    if (ours === null ? LOCKED : ours !== false) {
      console.log(`[fixture-server] no server.json, but pid ${pid} from start still runs: stopping it` +
        (ours === null ? ' through its stop file only (its command line can\'t be read here)' : ''));
      await stopStarted(pid, undefined, ours !== null, typeof ours === 'string' ? ours : AGENT_STOP);
      console.log(`[fixture-server] stopped pid ${pid}`);
      return;
    }
    if (pid > 0 && alive(pid)) {
      console.log(`[fixture-server] server.pid names pid ${pid}, which is not this checkout's start: left alone`);
    }
    fs.rmSync(PID_FILE, { force: true });
    console.log('[fixture-server] not running (no server.json)');
    return;
  }
  // a server killed without its own shutdown (FIXTURE_TIMEOUT, a terminate) leaves server.json:
  // with its process gone and nothing answering, the files are removed
  if (pid > 0 && !alive(pid) && !(await answers(readServerJson()?.baseUrl))) {
    removeStale();
    return;
  }
  fs.writeFileSync(STOP_FILE, '');
  const started = Date.now();
  while (fs.existsSync(SERVER_JSON)) {
    if (Date.now() - started > STOP_TIMEOUT_MS) throw new Error('the server did not stop in 3 minutes');
    await new Promise((resolve) => setTimeout(resolve, 1000));
    // the server removes server.json before its process ends: still there with the process gone
    // is a server that was killed meanwhile
    if (pid > 0 && !alive(pid) && fs.existsSync(SERVER_JSON)) {
      removeStale();
      return;
    }
  }
  // then sbt's exit (and agent-check's, which then gives the slot back): until it is gone it
  // still writes and removes files in the checkout (a CI step hashing the checkout right after
  // failed on a file gone under it), and a new sbt in the same directory is refused ("server
  // already booting")
  while (pid > 0 && alive(pid)) {
    if (Date.now() - started > STOP_TIMEOUT_MS) throw new Error(`the server's process (pid ${pid}) did not exit in 3 minutes`);
    await new Promise((resolve) => setTimeout(resolve, 500));
  }
  fs.rmSync(PID_FILE, { force: true });
  console.log(`[fixture-server] stopped after ${Math.round((Date.now() - started) / 1000)} s`);
}

function readPid() {
  try {
    const pid = Number(fs.readFileSync(PID_FILE, 'utf8').trim());
    return Number.isInteger(pid) && pid > 0 ? pid : 0;
  } catch {
    return 0;
  }
}

function removeStale() {
  for (const f of [SERVER_JSON, STOP_FILE, AGENT_STOP, PID_FILE]) fs.rmSync(f, { force: true });
  console.log('[fixture-server] not running: its process is gone and its URL doesn\'t answer; removed the stale server.json');
}

/** Whether `pid` is verifiably a fixture start of this checkout, from its command line in /proc
  * (Linux): agent-check at this checkout's path with a stop file of this checkout's
  * target/ui-shots (server-lock.stop of `start`, server-<label>-lock.stop of ui-shots.py), whose
  * path is returned; on CI, sbt running UiShotsServer in this checkout's folder (true). false
  * otherwise; null where /proc can't be read (macOS, Windows): then nothing but the stop file is
  * used. A pid reused by another worktree's sbt or agent-check is never this checkout's. */
function spawnedByStart(pid) {
  let args;
  try {
    args = fs.readFileSync(`/proc/${pid}/cmdline`, 'utf8').split('\0');
  } catch {
    return null;
  }
  if (LOCKED) {
    const stopAt = args.indexOf('--stop-file');
    const stopFile = stopAt >= 0 ? args[stopAt + 1] ?? '' : '';
    const ours = args.includes(AGENT_CHECK) && path.dirname(stopFile) === SHOTS &&
      /^server(-.+)?-lock\.stop$/.test(path.basename(stopFile));
    return ours ? stopFile : false;
  }
  let cwd;
  try {
    cwd = fs.realpathSync(`/proc/${pid}/cwd`);
  } catch {
    return false;
  }
  return cwd === fs.realpathSync(ROOT) && args.includes('Test/runMain gatling.setup.UiShotsServer');
}

/** Whether the process `pid` still runs (signal 0 only checks; EPERM: it runs as another user). */
function alive(pid) {
  try {
    process.kill(pid, 0);
    return true;
  } catch (error) {
    return error.code === 'EPERM';
  }
}

const action = process.argv[2];
const actions = { start, stop };
if (!actions[action]) {
  console.error('usage: node fixture-server.mjs start|stop');
  process.exit(2);
}
actions[action]().catch((error) => {
  console.error(`[fixture-server] ${error.message}`);
  process.exit(1);
});
