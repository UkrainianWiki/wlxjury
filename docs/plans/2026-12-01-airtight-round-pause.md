# An airtight round pause: votes share-lock the round

**Status:** decided by the maintainer on 2026-12-01 (option A). Built on `fix/airtight-round-pause`.

## The problem

A job that changes a round's files or tasks (R4's apply of a source change, R5's change of the jurors per file, an
add or a reassign of a juror) pauses the round: its "stop" step locks the round row `FOR UPDATE` and freezes it, and
the jurors get the "paused" page and the vote error `round_paused` until the job releases it.

The votes' check of that pause was a plain read before the write (`GalleryController.selectWS`,
`LargeViewController.rateByPageId`): `Round.isPaused`, `openToJurors`. The write itself (`VoteJdbc.rate`,
`CriteriaRate.rateCriterion`) locked only the vote row, never the round. So a vote or a rating clear that passed the
check just before the freeze could commit after it, while the job was already counting the round's votes. CodeRabbit
found one consequence on #261 (thread `PRRT_kwDOV2b6B869wUk2`): a rating cleared after the quorum job recorded its rated
rows made its final check fail on every Retry.

## The decision (A)

Make the pause airtight at the root, for every round-change job: a juror's vote or rating clear reads its round row
first in its own transaction, `LOCK IN SHARE MODE`, and is written only if the round is open to jurors as committed
now. The freeze's `FOR UPDATE` then waits for the votes in progress, and a vote that starts after it waits for the
step's commit and finds the round paused. The pause window is unchanged: only while a job runs.

## As built

- `Round.voteGate(roundId)`: `Open`, `Paused`, `Closed` or `Busy`.
  - Under the share lock it reads only the round's own columns (active, not being created).
  - Its wait is bounded: `SET STATEMENT innodb_lock_wait_timeout = 3 FOR SELECT … LOCK IN SHARE MODE`
    (`Round.VoteGateWaitSeconds`). A round held for update longer than that (an import's step, say) is `Busy`: the
    gallery answers `409 round_paused`, so the juror's script alerts the "being updated, reload shortly" text (nothing
    retries the vote by itself); the large view shows the same file again, saying the vote wasn't saved
    (`vote.busy`). Never a server error (review of #272).
  - Whether a closed round is paused (`pausedCond`, a lookup of the job's dedupe key) is a plain read after it. A
    locking read of `job` there would take `job` after `round`, against a job step's order (`job` → `round`).
- `VoteJdbc.rateIfOpen` and `CriteriaRate.rateCriterionIfOpen`: the gate, then the vote, in one transaction (retried
  on a deadlock).
  - The criterion's rate applies only to a vote of the gated round.
  - `VoteJdbc.rate` itself is unchanged: data setup and the tests call it.
- The gallery's tile vote answers `409 round_paused` or `round_closed`, as its earlier check does. The large view goes
  to the list's first page, as for a closed round. A juror stopped on the round between the check and the vote is
  answered as closed too, not "not found".
- Both vote endpoints run on their own dispatcher (`vote-dispatcher`, 4 threads, `modules.VoteExecutionContext`;
  final review of #272): a gate that waits holds neither Play's default dispatcher's few threads nor the blocking
  dispatcher's 8, which every gallery, form save and statistics page needs. The pool budget stays under Hikari's 30
  (blocking 8 + votes 4 + sign-in 4 + jobs 2 + fetch 2 = 20, db practices §5.6). The trade-off: at most 4 votes run
  at once and the others queue (a busy round's waits delay other rounds' votes, never the other pages).
- `security.JurorVoteWritesSpec`: in `app/`, only `VoteJdbc` and `CriteriaRate` themselves may name the ungated
  writers (`rate`, `rateIn`, `updateRate`, `updateRateIn`, `rateCriterion`, `rateCriterionIn`; spaces around the dot
  and an eta-expansion included) or import those objects' members; the controllers call the gated writers.
- **Lock order** (db practices §7.1, §7.2, §7.4): `round` (shared) → `vote` → `round_user`, `round_criterion`
  (shared) → `criteria_rate` → `round_image_dirty`.
  - Structural writers already take the round `FOR UPDATE` first, so they serialize on it with the votes; no deadlock
    arises.
  - Votes share the lock with each other.
- **Who holds the round `FOR UPDATE` during voting**: all one window, or one short transaction, each.
  - Job steps; the round is paused or closed then anyway.
  - The counts' full recount (`roundWindow`, `FOR UPDATE NOWAIT`): busy while a vote is in progress, it tries again
    at a later tick. The file window (`fileWindow`), the common case, now takes the round `LOCK IN SHARE MODE NOWAIT`
    beside the votes (review of #272: under steady voting the exclusive lock starved it, and when it got the lock it
    blocked every vote of the round for a whole window). It still excludes the structural writers; the votes of a
    window's files queue on their dirty entries, as before. `RoundWrites.requireRoundsShared` guards its writes.
  - Commons imports' `lockForFiles`: one Commons page a step; a vote waits `VoteGateWaitSeconds` at most.
  - Start/Stop, a juror's pause, round form saves, a conflict-of-interest disqualify.
- The jobs' own rechecks stay as a safety net: R4's `changedSinceRecheck` and its outcome at commit, R5's outcome at
  "stop" and `ratedBefore`.

## Tests

- **`VotePauseLockSpec`** (two connections, `INNODB_TRX` `LOCK WAIT`, db practices §7.6):
  - a vote started while a freeze is held waits and is refused, paused;
  - a vote in progress holds the freeze back and commits first;
  - the same holds for a criterion's rate;
  - a criterion rate of another round's vote is not found;
  - 40 votes beside a freeze, a window that locks every vote row, and the release end with no deadlock (the server's
    `Innodb_deadlocks` delta is 0), each vote written or refused whole.
  - the gate and the write are one transaction: with the vote row held by T0, a vote passes its gate and waits on the
    row, and a freeze then waits too (two lock waits); released, the vote commits before the freeze. The same for a
    criterion's rate.
  - a long `FOR UPDATE` holder: the vote answers `Busy` within the bound, writes nothing, and goes in once it is gone.
  - Without the shared lock, the race examples fail.
- **`RoundCountsVoteSpec`**: the same long holder through the routes: the gallery answers `409 round_paused` within the
  bound, the large view shows the same file again, no server error.
- **The lock specs on the production path**: `RoundCountsLockSpec` (its window waits and its 20-juror stress, which
  now also reports the recompute's windows and busy rounds and the slowest vote), `WritePathLockSpec` and
  `CoiDisqualifyLockSpec` cast the juror's vote through `rateIfOpen` / `rateCriterionIfOpen` or its gate. A full
  recount finds a round busy while a vote is in progress. A disqualify's round is closed, so the gated vote is refused
  there; the data-level race with the ungated writer stays as robustness.
- **`RoundMembershipHandlerSpec`**: a vote past its gate holds the apply's lock back and is kept. A vote after the
  apply's pause step is refused, paused.
- **`RoundQuorumJobSpec`**:
  - a vote past its gate holds the quorum change back and is counted (its rated row kept, the other juror's open row
    trimmed);
  - a vote started during a trim step waits for it and is refused, paused.

## Performance

`VotingSimulation` (20 jurors, 2,100 votes on `/rate/round/…/select/…`) ran on the fixture, coverage off, with
`-Xmx1g` and `-Dgatling.timing=true`, under the heavy-run slot. Order: B, A, A, B on the branch before the master
merge, then A, B after it. B is master, A is this branch.

| Run | Code | Gatling p50 / p95 / p99 (ms) | Server p50 / p95 / p99 (ms) |
|---|---|---|---|
| 1 | B | 16 / 49 / 91 | 14.9 / 40.9 / 80.9 |
| 2 | A | 22 / 92 / 196 | 20.4 / 76.5 / 172.8 |
| 3 | A | 21 / 105 / 205 | 20.2 / 93.4 / 185.9 |
| 4 | B | 22 / 121 / 244 | 20.5 / 106.4 / 216.6 |
| 5 | A (merged) | 24 / 135 / 251 | 23.1 / 107.2 / 218.6 |
| 6 | B (master) | 21 / 163 / 290 | 20.1 / 124.4 / 226.9 |

No vote failed in any run. The first run is faster than every later one, B included (runs 1 and 2: p50 14.9 vs 20.4):
the machine drifted over the session. The adjacent pairs show no consistent difference:
- runs 3 and 4: p50 20.2 vs 20.5;
- runs 5 and 6: p50 23.1 vs 20.1, but p95 107 vs 124.

**After the review of #272** (A at `3efbbea7`: the file window shared, the bounded gate, the blocking dispatcher; B at
`85c4440a`, master), with the counts' recompute running as in production (`-DroundCounts.mode=background`; the test
configuration's `manual` left it off in the runs above): a warm-up run, discarded, then A, B, A, B.

| Run | Code | Gatling p50 / p95 / p99 (ms) | Server p50 / p95 / p99 (ms) |
|---|---|---|---|
| warm-up | A | 20 / 121 / 199 | 19.0 / 101.3 / 178.2 |
| 7 | A | 21 / 96 / 188 | 19.7 / 75.7 / 161.0 |
| 8 | B | 20 / 98 / 172 | 19.2 / 84.4 / 154.4 |
| 9 | A | 20 / 103 / 181 | 19.1 / 87.0 / 165.2 |
| 10 | B | 20 / 100 / 185 | 19.3 / 84.8 / 163.0 |

**Conclusion: no large vote-against-vote regression detected; the contention cases are unmeasured.** A and B differ
by under 1 ms at the server's p50 and within the noise at p95 and p99. The simulation's votes meet no structural
writer: a vote waiting for an import's step, a job's freeze or a full recount is not in it (the lock specs cover
those for correctness, not for time).

**The counts' recompute** in one more pair with its log on (`round.counts` at INFO, the same settings):

| Run | Code | Ticks | Windows | Files counted | Busy skips |
|---|---|---|---|---|---|
| 11 | B (file window `FOR UPDATE NOWAIT`) | 13 | 26 | 1,380 | 0 |
| 12 | A (file window shared) | 14 | 28 | 1,441 | 0 |

At this load (20 jurors, a tick each 5 s) the exclusive lock found no vote in progress at any tick either, so the
starvation the review describes doesn't show here; `RoundCountsLockSpec`'s 20-juror stress (votes back to back)
reports the recompute's windows and busy rounds instead. The dirty backlog at the end of a run isn't measured: the
test server stops with the simulation (at most one tick's votes, about 100 files, are left for the next tick).

Limitations: one simulation on a laptop's Docker VM; three or two runs per variant per block. Results are in
`target/gatling/votingsimulation-*`, `target/gatling/timing-*.jsonl` and `target/checks/` of the branch's worktree.
