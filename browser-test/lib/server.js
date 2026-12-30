// The fixture's accounts and ids, from target/ui-shots/server.json (gatling.setup.UiShotsServer),
// and which of them each engine uses, so that the three engines can share one server: each votes
// as its own juror and signs in and out as another.
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

export const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..', '..');
export const SERVER_JSON = path.join(ROOT, 'target', 'ui-shots', 'server.json');
export const OUT = path.join(ROOT, 'target', 'browser-test');

/** The fixture's `wlxjury.session.touchMinutes` (fixture-server.mjs; the app's default is 5): how
  * old a session's `last_seen` gets before a response refreshes it, a Set-Cookie of the HttpOnly
  * session cookie. A day is longer than any run, so a saved session (auth.setup.js) is never
  * refreshed during one: such a refresh between a large view's load and Back keeps Chromium from
  * restoring the page (voting.spec.js, U23), as when a vote's POST came exactly 5 minutes after the
  * sign-in. global-setup.js refuses a server with a shorter one. */
export const SESSION_TOUCH_MINUTES = 1440;

export function readServer() {
  if (!fs.existsSync(SERVER_JSON)) {
    throw new Error(`${SERVER_JSON} is missing: start the fixture first (node fixture-server.mjs start)`);
  }
  return JSON.parse(fs.readFileSync(SERVER_JSON, 'utf8'));
}

/** Whether DOCS_SCREENSHOTS asks for the user guides' screenshots: 1, true, yes or on; unset,
  * empty, 0, false, no or off is off; any other value is an error, not a guess. */
export function docsScreenshotsOn(env = process.env) {
  const value = (env.DOCS_SCREENSHOTS ?? '').trim().toLowerCase();
  if (['1', 'true', 'yes', 'on'].includes(value)) return true;
  if (['', '0', 'false', 'no', 'off'].includes(value)) return false;
  throw new Error(`DOCS_SCREENSHOTS=${env.DOCS_SCREENSHOTS}: use 1 (on) or 0 (off)`);
}

const ENGINE_INDEX = { chromium: 0, firefox: 1, webkit: 2 };

/** The fixture's ids and the accounts of `browserName`'s run. */
export function fixtureFor(browserName) {
  const s = readServer();
  const i = ENGINE_INDEX[browserName];
  if (i === undefined) throw new Error(`unknown engine ${browserName}`);
  if (!s.jurors || s.jurors.length < 7) {
    throw new Error('server.json lists fewer than 7 jurors with files in both rounds: restart the fixture');
  }
  return {
    baseUrl: s.baseUrl,
    contestId: s.contestId,
    roundBinaryId: s.roundBinaryId,
    roundRatingId: s.roundRatingId,
    accounts: {
      juror: s.jurors[i], // votes
      admin: { ...s.organizer, id: null }, // the fixture's organizer is the contest's admin
      organizer: s.organizerRole,
      root: s.root,
      // the round setup contest's admin (roundSetup below); null in the guides' screenshot mode
      roundSetupAdmin: s.roundSetup ? s.roundSetup.admin : null,
    },
    // signs in and out, and switches the theme, in its own session
    freshJuror: s.jurors[3 + i],
    // a juror whose votes the other jurors must not see
    otherJuror: s.jurors[6],
    // this engine's root accounts for the trials (controllers.FeatureFlag, root only), each choosing Continuous and
    // switching a trial on in a session of its own: tile-loading.spec.js's, files-loading.spec.js's and
    // tile-window.spec.js's; null from a server that lists none (window: null from one that lists only six)
    trialRoots: s.trialRoots ? { tiles: s.trialRoots[i], files: s.trialRoots[3 + i], window: s.trialRoots[6 + i] || null }
      : null,
    // a juror of both rounds whom only screen-profile.spec.js signs in as (its stored screen profile no other spec's
    // page can change); null from a server that lists none
    screenJuror: (s.screenJurors || [])[i] || null,
    // a binary round's file none of the listed jurors has, and its juror (id): where a test may
    // write a comment without giving the jurors above one (UiShotsServer)
    commentFile: s.commentFile,
    // this engine's juror of the binary round whom no spec signs in as, paused and resumed by organizer.spec.js's
    // typed-text test on Jurors and voting (UiShotsServer)
    pauseJuror: (s.pauseJurors || [])[i] || null,
    // a yes/no round of one juror and six files in a contest of its own, where gallery-back.spec.js
    // writes its own comments for the comments report's Back checks; null in the guides'
    // screenshot mode
    anchorRound: s.anchorRound || null,
    // a contest of its own whose files are deleted on Commons (a photo, a narrow portrait, a video) and one a conflict
    // of interest, by a board member (gallery-tiles.spec.js); null in the guides' screenshot mode
    marksContest: s.marksContest || null,
    // a stopped yes/no round in a contest of its own whose files are conflicts of interest, by a juror and an
    // organizer of it, the organizer's disqualified (pages.spec.js's tour of its Disqualified tab); null in the guides'
    // screenshot mode (the server writes 0)
    conflictsRoundId: s.conflictsRoundId || null,
    // a contest of its own with more files than the Continuous cap, a running round with all of them on Matching files'
    // In tab, and this engine's admin of it, who chooses Continuous in a session of their own (files-loading.spec.js);
    // null in the guides' screenshot mode
    filesBatches: s.filesBatches
      ? { contestId: s.filesBatches.contestId, roundId: s.filesBatches.roundId, admin: s.filesBatches.admins[i] }
      : null,
    // an account in no contest, this engine's, for the users page's search (users.spec.js)
    searchTarget: (s.searchTargets || [])[i],
    // this engine's pair for the Edit user form's "wiki account taken" panel (users.spec.js): a
    // member with no role and no wiki account, and an account in no contest with the wiki account
    wikiTaken: (s.wikiTaken || [])[i],
    // this engine's two accounts in no contest with one wiki account nobody verified, for the add
    // row's confirmation (users.spec.js, A-3)
    wikiConfirm: (s.wikiConfirm || [])[i],
    // "Add people from another of your contests" (users.spec.js): its source and target contests,
    // their admin, an account known only by an unverified wiki account, and this engine's three
    // jurors in the source; null in the guides' screenshot mode
    addFrom: s.addFrom ? { ...s.addFrom, targets: (s.addFrom.targets || [])[i] || [] } : null,
    // this engine's groups of possible duplicates (their shared wiki accounts), for the
    // duplicates report (duplicates.spec.js); none in the guides' screenshot mode
    duplicateGroups: (s.duplicateGroups || [])[i] || [],
    // this engine's pairs for retiring an account from that panel as root (users.spec.js, A-4), in
    // a contest of their own: an empty member without a role, with a wiki account, and an account
    // in no contest with another one; none in the guides' screenshot mode
    retireTargets: (s.retireTargets || [])[i] || [],
    // this engine's pairs of accounts to join as root (duplicates.spec.js, J-2), in a contest of
    // their own: two members without a role sharing a wiki account written two ways; none in the
    // guides' screenshot mode
    joinPairs: (s.joinPairs || [])[i] || [],
    // the contest health page's Nepal case (health.spec.js): an old WLE 2020 contest of its own,
    // reused for WLM 2026 in Nepal; 0 in the guides' screenshot mode
    healthContestId: s.healthContestId || 0,
    // the rounds' type icons (rounds-filter.spec.js): a contest of its own with 30 rounds of every
    // type, active and not, names of very different lengths; 0 in the guides' screenshot mode
    roundsContestId: s.roundsContestId || 0,
    // the round tabs grouped by track (round-tabs.spec.js): a contest of its own whose 5 rounds
    // are on Quality, Quantity, Main and a nomination's track, their ids in order; null in the
    // guides' screenshot mode
    tracksContest: s.tracksContest || null,
    // the round's four tabs under stress (round-frame.spec.js): a contest of its own with 30 rounds on four tracks, one
    // named with 200 characters (its id, longRoundId); null in the guides' screenshot mode
    frameContest: s.frameContest || null,
    // File rules' read rows with unbroken values (round-frame.spec.js): a contest of its own whose second round's name,
    // track, previous round and category are each one long word, given out, and its own organizer's sign-in; null in the
    // guides' screenshot mode
    unbroken: s.unbroken || null,
    // the guides' screenshots only: a running round with criteria in the fixture's contest, with
    // the juror above, and the juror's file rated on every criterion; null in other runs
    docsCriteria: s.docsCriteria || null,
    // a running round of one criterion in a contest of its own, and this engine's juror of it, with
    // three files (criteria-form.spec.js); null in the guides' screenshot mode
    oneCriterion: s.oneCriterion
      ? { contestId: s.oneCriterion.contestId, roundId: s.oneCriterion.roundId, juror: s.oneCriterion.jurors[i] }
      : null,
    // this engine's juror whose only round is stopped, in a contest of its own (sign-in.spec.js);
    // none in the guides' screenshot mode
    closedRoundJuror: (s.closedRoundJurors || [])[i] || null,
    // this engine's contest whose passwords passwords.spec.js switches off and on again, its people's sign-ins and the
    // path of an unused invitation into it; the provider it needs is offered on providerUrl's host only. None in the
    // guides' screenshot mode
    passwordContest: (s.passwordContests || [])[i] || null,
    providerUrl: s.baseUrl.replace('//localhost:', '//127.0.0.1:'),
    // a running round of one juror per file whose one juror has unrated files, in a contest of its
    // own (organizer.spec.js: no "Reassign files…"); null in the guides' screenshot mode
    aloneRound: s.aloneRound || null,
    // a running round of one juror in a contest of its own, whose fifty other jurors can be added (organizer.spec.js:
    // "Juror to add"); null in the guides' screenshot mode
    addJurorRoundId: s.addJurorRoundId || null,
    // the contest where the specs that set rounds up do so (review, round-form-back, round-menu, source-apply, rating,
    // criteria-form and cut-picker), so that no round job of theirs reloads the fixture contest's pages (testing
    // practices §10.4): its id, its rated round of every file (scored by its two jurors), those two jurors' ids (whom
    // no spec signs in as: the specs give their rounds to them), its organizer's sign-in and this engine's rater, a
    // juror who signs in to vote in a round of their own (rating.spec.js); its admin is the role roundSetupAdmin. Null
    // in the guides' screenshot mode
    roundSetup: s.roundSetup
      ? { contestId: s.roundSetup.contestId, ratedRoundId: s.roundSetup.ratedRoundId, jurors: s.roundSetup.jurors,
        organizer: s.roundSetup.organizer, rater: s.roundSetup.raters[i] }
      : null,
  };
}

// roundSetupAdmin: the admin of the round setup contest (fixtureFor's roundSetup), whom the specs that set rounds up take
export const ROLES = ['juror', 'organizer', 'admin', 'root', 'roundSetupAdmin'];

export function authFile(browserName, role) {
  return path.join(OUT, 'auth', `${browserName}-${role}.json`);
}
