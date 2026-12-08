package services.distribution

import db.scalikejdbc._
import play.api.libs.json._
import play.api.{Configuration, Logger, Logging}
import scalikejdbc._
import services.jobs._

import javax.inject.{Inject, Singleton}
import scala.collection.concurrent.TrieMap

/** The resume cursor of a `round_conflicts` job (`job.state`).
  *
  * @param phase       [[RoundConflictsHandler.Phase]]
  * @param cursor      "apply": the last page id of the job's files a committed window handled
  * @param frozen      the round, while this job holds it ([[Round.freeze]])
  * @param checks      the invariants' baseline of the first "pause" ([[VerifyChecks]], kept on Retry)
  * @param done        files the job disqualified (or requalified)
  * @param already     files found disqualified already (a requalify: found not disqualified)
  * @param skipped     files left as they were: no longer a conflict of interest, or no longer in the round
  * @param votesAside  vote rows (cast votes and open tasks) a disqualify moved aside
  * @param started     the first "pause" wrote the round's change log entry (once: a Retry writes none)
  * @param followUpRefused the round form's distribution asked with the job ([[NewFilesAsk]]) was refused at its end
  *                    ([[RoundDistributionHandler.newFilesRefusal]]): the refusal's key and arguments, which the Disqualified
  *                    tab shows until a distribution of the round is queued (refix V1)
  * @param verified    with the round form's distribution asked ([[NewFilesAsk]]): "verify" ran the invariants in a step of
  *                    its own, under the round's lock only; the next step takes the follow-up's rounds, releases the round
  *                    and queues the follow-up (refix V4). A Retry starts again from "pause", not verified
  */
final case class ConflictsState(
    phase: String = RoundConflictsHandler.Phase.Pause,
    cursor: Long = 0L,
    frozen: Seq[Long] = Nil,
    checks: VerifyChecks = VerifyChecks(),
    done: Long = 0L,
    already: Long = 0L,
    skipped: Long = 0L,
    votesAside: Long = 0L,
    started: Boolean = false,
    followUpRefused: Option[RefusedFollowUp] = None,
    verified: Boolean = false
) {

  /** The job's files handled so far: the progress. */
  def handled: Long = done + already + skipped
}

/** A refusal of a conflicts job's follow-up distribution ([[ConflictsState.followUpRefused]]): a message key and its
  * arguments.
  */
final case class RefusedFollowUp(key: String, args: Seq[String] = Nil)

object RefusedFollowUp {
  implicit val format: OFormat[RefusedFollowUp] = Json.using[Json.WithDefaultValues].format[RefusedFollowUp]
}

object ConflictsState {
  implicit val format: OFormat[ConflictsState] = Json.using[Json.WithDefaultValues].format[ConflictsState]
}

/** What the round form asked to distribute with its "Leave out conflicts of interest" tick (`params.then` of a
  * `round_conflicts` job): queued as the job's follow-up once it is done and the round's key is free
  * ([[RoundDistributionHandler.newFilesFollowUp]]). A failed or cancelled job queues none: the files asked for are then not
  * distributed, which its end entry and its note say; a Retry that finishes queues it.
  *
  * @param newFiles        "Distribute new files"
  * @param titles          "Add files": the pasted list
  * @param topUpWaiting    "Also give out the waiting files"
  * @param extrasToContest "Also add these files to the contest's files", for the pasted list
  */
final case class NewFilesAsk(newFiles: Boolean, titles: Seq[String], topUpWaiting: Boolean, extrasToContest: Boolean) {

  /** "Also give out the waiting files" alone: a distribute, no fill. */
  def topUpOnly: Boolean = topUpWaiting && !newFiles && titles.isEmpty

  /** The pasted list alone: its files looked up, no new matching files. */
  def listOnly: Boolean = titles.nonEmpty && !newFiles
}

object NewFilesAsk {
  implicit val format: OFormat[NewFilesAsk] = Json.using[Json.WithDefaultValues].format[NewFilesAsk]

  /** A failed distribution of the round waits for its Retry: the follow-up isn't queued. */
  val FailedKey: String = "job.error.coi.then.failed"

  /** The round's jurors can't take the files (no juror, more jurors per file than jurors): not queued. */
  val JuryKey: String = "job.error.coi.then.jury"

  /** "Also give out the waiting files" alone on a round with no such files (not a distributed round of N > 0 jurors
    * per file): not queued.
    */
  val TopUpKey: String = "job.error.coi.then.topup"

  /** The round's previous rounds can't be read (missing, or of mixed rating): not queued. */
  val PreviousKey: String = "job.error.coi.then.previous"
}

/** Disqualifies a round's conflicts of interest, or requalifies its disqualified files, as a [[Job]] of kind
  * [[RoundConflictsHandler.Kind]] whose subject is the round (docs/plans/2026-12-06-disqualify-open-round.md, part 1,
  * task 2): what [[RoundConflicts.disqualifyLocked]] and [[RoundConflicts.requalifyLocked]] do, a window of the job's
  * files a step, any number of files. It shares the round's dedupe key ([[RoundDistributionHandler.dedupeKey]]): it
  * never runs beside a fill, distribution, juror's add, reassign, change of the jurors per file or source edit of the
  * round, and a second request finds it. It is one of the kinds that hold a round
  * ([[RoundRebalanceHandler.PausingKinds]]): an open round is held open, paused for its jurors (the paused page,
  * `round_paused`), and opens again at the end; a stopped one stays stopped; a Start or Stop pressed meanwhile is saved
  * for the end and wins (part 3 of the plan).
  *
  * The job's files (`params.pages`, [[Removals]]) were fixed when the admin asked; each window checks each file again.
  *
  * Phases, each step one short transaction, the job's row locked first, then the round
  * ([[RoundRebalanceHandler.lockRun]]), the refusals checked again ([[RoundConflictsHandler.refusal]]):
  *  1. "pause": the round frozen ([[Round.freeze]], once; a Retry freezes it again), the invariants' baseline (the
  *     first time), the round's change log entry (path `coi_disqualify` or `coi_requalify`, once). A requalify's reason
  *     code is checked here: an unknown one fails the job, nothing written;
  *  2. "apply": the next `jobs.roundConflicts.chunkFiles` of the job's files after the cursor (500 by default). A
  *     disqualify: those still conflicts of interest now and `in` or `deleted` ([[RoundConflicts.disqualifyLocked]]
  *     with the window as `only`): `job` → `round` → `vote` → `vote_aside` → `criteria_rate` → `round_image` →
  *     `round_image_event`. A requalify: those `dq` now ([[RoundConflicts.requalifyLocked]], `openNow` read from the
  *     round as locked, [[Round.openCond]]: a round held open, or one a Start saved while the job holds it opens at the
  *     release, keeps a file deleted on Commons `deleted`, its votes aside): `job` → `round` → `images` (page order) → `vote` →
  *     `vote_aside` → `criteria_rate` → `round_image` → `round_image_event`. The writes and the new cursor commit
  *     together; a file already in the target state is skipped, so a window run again writes nothing twice. **Each
  *     window checks itself** in its transaction, after its writes (the review of tasks 1 and 2, X1; final review Y4,
  *     Z1; refix V3), by file, not by count: its files' statuses read again, each file it disqualified `dq` and each
  *     other file of the window as it was; none of those it disqualified has a `vote` row left, and each of their
  *     `vote` rows from before the window is in `vote_aside` now, by id. A requalify's files are each in the status it
  *     gave them ([[RoundConflicts.Requalified]]: `in`, or `deleted` with its votes aside, also a file with no row at
  *     all); one back `in` has what the move leaves (each juror's row aside back, merged with a juror's row already in
  *     `vote`) and none aside; one kept `deleted` has its rows aside and in `vote` as they were. A mismatch is thrown
  *     ([[JobScheduler.StepCheckFailed]]): the window's writes and its cursor roll back together, and the job fails with
  *     [[RoundConflictsHandler.VerifyKey]] (a status) or [[RoundConflictsHandler.VerifyVotesKey]] (the rows) and the
  *     reference of the logged line. So every file is checked in the window that wrote it, whatever Retry follows;
  *  3. "verify": the invariants against the first "pause"'s baseline ([[RoundRebalanceHandler.invariantsFailure]]: kept
  *     on Retry, so a Retry after a failed check fails again until the round is repaired), the round released
  *     ([[Round.release]]: open or stopped as it was, or as a Start or Stop saved meanwhile says), the end entry, Done.
  *     With the round form's distribution asked ([[NewFilesAsk]], final review Y1), the invariants run in a step of their
  *     own, and the next step locks the follow-up's rounds, releases the round and queues the follow-up, or keeps why
  *     it is refused ([[ConflictsState.followUpRefused]], refix V1).
  *
  * Never half applied: each window leaves the round consistent, a file wholly done or untouched. A failure and a
  * Cancel (at any time) release the round, with the end entry (failed with the error's reference, or cancelled by
  * who pressed it, with the counts); a Retry resumes from "pause" at the cursor, refused at once (nothing written)
  * where "pause" would refuse it. No Abandon. A job whose state does not read fails at once and touches nothing: a
  * round it held stays frozen, flagged as left frozen for root's Release ([[RoundFreezes]]).
  *
  * Logged on the `coi` logger by ids and counts only, at its end (`coi_job_done`, `coi_job_failed`,
  * `coi_job_cancelled`), and, for a disqualify, each window's files with the member each matched (`coi_matched`, ids
  * and role codes: the event records no member, and the row's detail goes with a requalify).
  */
@Singleton
class RoundConflictsHandler @Inject() (config: Configuration, distribution: RoundDistributionHandler)
    extends JobHandler with Logging {

  import RoundConflictsHandler._

  val kind: String = Kind

  override def priority: Boolean = true

  /** Files per "apply" step (`jobs.roundConflicts.chunkFiles`), from 1 to [[RoundImageJdbc.Chunk]] (a window's files are
    * one `IN` list); a value outside is taken as the nearest bound, with a WARN line.
    */
  val chunkFiles: Int = {
    val asked = config.getOptional[Int]("jobs.roundConflicts.chunkFiles").getOrElse(DefaultChunkFiles)
    val taken = math.min(RoundImageJdbc.Chunk, math.max(1, asked))
    if (taken != asked) logger.warn(s"config_clamped key=jobs.roundConflicts.chunkFiles asked=$asked taken=$taken")
    taken
  }

  /** Each job's files decoded once (keyed by their count: they never change). */
  private val pageSets = TrieMap.empty[Long, (Long, Vector[Long])]

  private def pagesOf(job: Job): Vector[Long] = {
    val pages = pagesParam(job)
    pageSets.get(job.id).filter(_._1 == pages.count).map(_._2).getOrElse {
      val ids = pages.ids.toVector
      pageSets.put(job.id, pages.count -> ids)
      ids
    }
  }

  override def forget(jobId: Long): Unit = { pageSets.remove(jobId); () }

  override def title(job: Job): String = actionOf(job) match {
    case Action.Requalify => s"Requalifying files in round ${job.subjectId.getOrElse("?")}"
    case _                => s"Disqualifying conflicts of interest in round ${job.subjectId.getOrElse("?")}"
  }

  /** The job's files and counts, never a vote or a rate. */
  override def details(job: Job): JsObject = {
    val st = stateOf(job)
    Json.obj("roundId" -> roundIdOf(job), "action" -> actionOf(job), "phase" -> st.phase, "asked" -> askedOf(job),
      "done" -> st.done, "already" -> st.already, "skipped" -> st.skipped, "cancellable" -> true) ++
      reasonOf(job).fold(Json.obj())(r => Json.obj("reason" -> r))
  }

  /** As the source edit's ([[RoundMembershipHandler.mayManage]]): not a juror of the open round, who sees only their
    * own votes there.
    */
  override def mayManage(job: Job, user: User): Boolean = RoundConflictsHandler.ownVotesAllowed(job, user)

  // ── hooks for tests ────────────────────────────────────────────────────────

  /** Runs in an "apply" step's transaction after the window's writes, before its state is returned. */
  protected def afterWindow(roundId: Long, pageIds: Seq[Long])(implicit session: DBSession): Unit = ()

  // ── steps ──────────────────────────────────────────────────────────────────

  def step(job: Job, ctx: StepContext): StepResult = readState(job) match {
    // a state this binary can't read: failed at once, nothing touched (a round it held stays frozen, left frozen)
    case None =>
      // its progress kept as it was (final review Y10)
      StepResult.Failed(JobError(StateKey, Seq(roundNumber(job)(ctx.session))), job.state,
        Progress(job.progressDone, job.progressTotal, job.progressUnit))
    case Some(st) => stepOf(job, ctx, st)
  }

  private def stepOf(job: Job, ctx: StepContext, st: ConflictsState): StepResult = {
    implicit val session: DBSession = ctx.session
    val roundId = roundIdOf(job)
    // the last step queues the form's distribution as its follow-up: the rounds that follow-up locks are locked first,
    // the round's own among them, in id order (db practices §7.1); only once the invariants have passed in a step of
    // their own (`verified`), so those rounds are held only for the release and the queueing (refix V4)
    if (st.phase == Phase.Verify && thenOf(job).isDefined && st.verified)
      Round.findById(roundId).foreach(r => Round.lock(distribution.followUpRounds(r)))
    // the round locked first; the job's round, of its contest (a crafted or stale job is refused, nothing written)
    val held = for {
      run   <- RoundRebalanceHandler.lockRun(roundId)
      round <- Round.findById(roundId) if job.subjectId.contains(roundId) && job.contestId.contains(round.contestId)
    } yield (run, round)
    held match {
      case None => failed(job, st, JobError(MissingKey, Seq(roundId.toString)))
      case Some((run, round)) =>
        refusal(round, run, frozenByUs = st.frozen.contains(roundId), self = Some(job.id), by = job.createdBy) match {
          case Some(error) => failed(job, st, error)
          case None =>
            st.phase match {
              case Phase.Pause  => pause(job, ctx, st, round)
              case Phase.Apply  => applyWindow(job, ctx, st, round, run)
              case Phase.Verify => verify(job, ctx, st, round)
              case other        => throw new IllegalStateException(s"Job ${job.id}: unknown phase $other")
            }
        }
    }
  }

  /** "pause": a requalify's reason checked, the round frozen, the baseline, the change log's start entry (once). */
  private def pause(job: Job, ctx: StepContext, st: ConflictsState, round: Round)(implicit session: DBSession): StepResult = {
    val roundId = round.getId
    val action = actionOf(job)
    if (!Action.All.contains(action)) return failed(job, st, JobError(ActionKey, Seq(round.number.toString)))
    if (action == Action.Requalify && !reasonOf(job).exists(RoundConflicts.RequalifyReason.All.contains))
      return failed(job, st, JobError(ReasonKey, Seq(round.number.toString)))
    val by = byOf(job)
    val frozen = if (st.frozen.contains(roundId)) st.frozen else { Round.freeze(Seq(roundId)); Seq(roundId) }
    ctx.afterCommit(RoundImageCounts.invalidate(roundId))
    // the start in the round's change log, once (a Retry's "pause" writes none), after the round's lock
    if (!st.started)
      RoundChanges.event(round, Some(by), startPath(action), RoundChanges.job(job.id) ++
        RoundChanges.coi(askedOf(job), sourceOf(job), reasonOf(job).filter(_ => action == Action.Requalify)))
    continue(job, st.copy(phase = Phase.Apply, frozen = frozen, started = true,
      checks = RoundRebalanceHandler.baseline(roundId, st.checks)))
  }

  /** "apply": the next window of the job's files after the cursor, each checked again and written, then the window
    * checked ([[checkWindow]]); "verify" after the last.
    */
  private def applyWindow(job: Job, ctx: StepContext, st: ConflictsState, round: Round,
      run: RoundRebalanceHandler.RoundRun)(implicit session: DBSession): StepResult = {
    val roundId = round.getId
    val pages = pagesOf(job)
    val window = pages.iterator.dropWhile(_ <= st.cursor).take(chunkFiles).toSeq
    if (window.isEmpty) continue(job, st.copy(phase = Phase.Verify))
    else {
      val by = byOf(job)
      // the window's statuses and rows before its writes, under the round's lock (every writer of its rows holds it;
      // while the job holds the round no vote is written: the round's gate, Round.voteGate)
      val before = RoundImageJdbc.statuses(roundId, window)
      val votesBefore = rowsPerPage(sqls"vote", roundId, window)
      // what a file not changed by the window keeps: its status before
      def othersChanged(changed: Set[Long], statuses: Map[Long, String]): Seq[Long] =
        window.filterNot(changed).filter(p => statuses.get(p) != before.get(p))
      val next = actionOf(job) match {
        case Action.Requalify =>
          val asideBefore = rowsPerPage(sqls"vote_aside", roundId, window)
          // what the move must leave in `vote` of each file, by the rows as they are now (expectedBack)
          val expected = expectedBack(votesBefore, asideBefore)
          val decided = RoundConflicts.requalifyDecided(roundId, window, reasonOf(job).getOrElse(""), by, openNow = openNow(run))
          val back = decided.files
          afterWindow(roundId, window)
          checkWindow(job, round, window, (statuses, votes, aside) => {
            // each of its files in the status it was given (`in`, or `deleted` with its votes aside: also one with no row
            // at all, refix V3), the window's other files as they were
            val wrongStatus = back.filterNot(p => statuses.get(p).contains(decided.statusOf(p))) ++
              othersChanged(back.toSet, statuses)
            // a file back `in`: the rows the move leaves (ImageJdbc.moveVotesBack: each juror's row aside back, merged
            // with a juror's row already there, as on a round broken before the job), each by its id, its juror and its
            // rate (the same jurors with another row of the two is a vote lost: CodeRabbit C2), none left aside; a file
            // kept `deleted`: its rows aside and in `vote` as they were
            val wrongRows = back.filterNot(wrongStatus.contains).filter { p =>
              if (statuses.get(p).contains(RoundImageJdbc.Status.In))
                votes.getOrElse(p, Set.empty) != expected.getOrElse(p, Set.empty) || aside.getOrElse(p, Set.empty).nonEmpty
              else aside.getOrElse(p, Set.empty) != asideBefore.getOrElse(p, Set.empty) ||
                votes.getOrElse(p, Set.empty) != votesBefore.getOrElse(p, Set.empty)
            }
            if (wrongStatus.nonEmpty) Some((VerifyKey, wrongStatus.distinct.size, s"status=${wrongStatus.distinct.size}"))
            else Option.when(wrongRows.nonEmpty)((VerifyVotesKey, wrongRows.size, s"rows=${wrongRows.size}"))
          })
          val inRound = window.count(before.contains)
          st.copy(done = st.done + back.size, already = st.already + (inRound - back.size),
            skipped = st.skipped + (window.size - inRound))
        case _ =>
          // the window's vote rows by id: each must reach `vote_aside` (refix V3)
          val voteIdsBefore = votesBefore.view.mapValues(_.map(_.id)).toMap
          val disqualified = RoundConflicts.disqualifyLocked(roundId, round.contestId, by, only = Some(window))
          val files = disqualified.map(_._1)
          val dqBefore = window.count(p => before.get(p).contains(RoundImageJdbc.Status.Dq))
          afterWindow(roundId, window)
          checkWindow(job, round, window, (statuses, votes, aside) => {
            // each file it disqualified `dq` now, each other file of the window as it was (by file, not by count:
            // CodeRabbit Z1); then no `vote` row left for those it disqualified
            val wrongStatus = files.filterNot(p => statuses.get(p).contains(RoundImageJdbc.Status.Dq)) ++
              othersChanged(files.toSet, statuses)
            // and each of their rows aside now, by id (one deleted without arriving aside is a row lost)
            val votesLeft = files.filter(p => votes.getOrElse(p, Set.empty).nonEmpty ||
              !voteIdsBefore.getOrElse(p, Set.empty).subsetOf(aside.getOrElse(p, Set.empty).map(_.id)))
            if (wrongStatus.nonEmpty) Some((VerifyKey, wrongStatus.distinct.size, s"status=${wrongStatus.distinct.size}"))
            else Option.when(votesLeft.nonEmpty)((VerifyVotesKey, votesLeft.size, s"rowsNotAside=${votesLeft.size}"))
          })
          // who each file matched (the event records no member, and the row's detail goes with a requalify): one line
          // per window, ids and role codes only, after the commit
          if (disqualified.nonEmpty) ctx.afterCommit(coiLog.info(RoundConflicts.matchedLine(roundId, Some(job.id), disqualified)))
          st.copy(done = st.done + files.size, already = st.already + dqBefore,
            skipped = st.skipped + (window.size - files.size - dqBefore),
            votesAside = st.votesAside + files.map(votesBefore.getOrElse(_, Set.empty).size.toLong).sum)
      }
      if (next.done > st.done) ctx.afterCommit(RoundImageCounts.invalidate(roundId))
      continue(job, next.copy(cursor = window.last, phase = if (window.last == pages.last) Phase.Verify else Phase.Apply))
    }
  }

  /** The window's own check, in its transaction after its writes: its statuses and rows (each file's rows in `vote` and
    * in `vote_aside`: [[VoteRow]]) read again and given to `mismatch`, which answers the failure's key ([[VerifyKey]]:
    * files not in the status written; [[VerifyVotesKey]]: files without the rows left them), how many files, and what
    * for the log, when they are not as written. A mismatch is thrown, so that the window's writes and its cursor roll
    * back together, and the job fails with that key, the round's number, the files and the window's size.
    */
  private def checkWindow(job: Job, round: Round, window: Seq[Long],
      mismatch: (Map[Long, String], Map[Long, Set[VoteRow]], Map[Long, Set[VoteRow]]) => Option[(String, Int, String)])(implicit
      session: DBSession): Unit = {
    val roundId = round.getId
    mismatch(RoundImageJdbc.statuses(roundId, window), rowsPerPage(sqls"vote", roundId, window),
      rowsPerPage(sqls"vote_aside", roundId, window)).foreach { case (key, wrong, what) =>
      throw JobScheduler.StepCheckFailed(JobError(key, Seq(round.number.toString, wrong.toString, window.size.toString)),
        s"roundId=$roundId jobId=${job.id} window=${window.head}-${window.last} files=${window.size} $what")
    }
  }

  /** Each of the round's files `pages`' rows in `table` (`vote` or `vote_aside`). */
  private def rowsPerPage(table: SQLSyntax, roundId: Long, pages: Seq[Long])(implicit session: DBSession): Map[Long, Set[VoteRow]] =
    sql"""SELECT page_id, id, jury_id, rate FROM $table WHERE round_id = $roundId AND page_id IN ($pages)"""
      .map(rs => rs.long(1) -> VoteRow(rs.long(2), rs.long(3), rs.int(4))).list().groupMap(_._1)(_._2).view.mapValues(_.toSet).toMap

  /** What a move back must leave in `vote` of each file that has a row before it (`votes`: in `vote`; `aside`: in
    * `vote_aside`), by the move's rule, stated here a second time and from the rows before the move, so that the
    * window's check does not ask the move what it should have done ([[db.scalikejdbc.ImageJdbc.moveVotesBackInRound]]):
    * a juror's row aside goes back; where the juror has a row in `vote` too (the file given to the juror again
    * meanwhile), the rated one of the two stays, the row in `vote` when both are rated or neither is. Rated is a rate
    * other than 0, or a criterion rated (a partly rated criteria vote's rate is 0). The rates by criteria are read
    * only for the jurors with a row in both tables: none on a round as the job expects it.
    */
  private def expectedBack(votes: Map[Long, Set[VoteRow]], aside: Map[Long, Set[VoteRow]])(implicit
      session: DBSession): Map[Long, Set[VoteRow]] = {
    // each juror's (row in vote, row aside) of a file, where the juror has both
    val both = aside.toSeq.flatMap { case (page, rows) =>
      val inVote = votes.getOrElse(page, Set.empty).map(v => v.juror -> v).toMap
      rows.toSeq.flatMap(a => inVote.get(a.juror).map(v => (page, v, a)))
    }
    val byCriteria = ratedByCriteria(both.flatMap { case (_, v, a) => Seq(v.id, a.id) }.distinct)
    def rated(row: VoteRow): Boolean = row.rate != 0 || byCriteria(row.id)
    val replaced = both.collect { case (page, v, a) if !rated(v) && rated(a) => page -> v }.toSet
    val dropped = both.collect { case (page, v, a) if rated(v) || !rated(a) => page -> a }.toSet
    (votes.keySet ++ aside.keySet).map { page =>
      page -> (votes.getOrElse(page, Set.empty).filterNot(v => replaced(page -> v)) ++
        aside.getOrElse(page, Set.empty).filterNot(a => dropped(page -> a)))
    }.toMap
  }

  /** Those of the votes `ids` with a criterion rated, read plainly (the round is held: no juror writes a rate). */
  private def ratedByCriteria(ids: Seq[Long])(implicit session: DBSession): Set[Long] =
    ids.grouped(RatesChunk).flatMap { chunk =>
      sql"""SELECT DISTINCT vote_id FROM criteria_rate FORCE INDEX (${VoteMoveIndexes.RatesByVote.sql})
            WHERE vote_id IN ($chunk) AND rate > 0""".map(_.long(1)).list()
    }.toSet

  /** "verify": the invariants against the baseline (each window checked its own files); then the round released, the
    * end entry, Done; with the round form's distribution asked ([[NewFilesAsk]]), that distribution as the job's
    * follow-up ([[RoundDistributionHandler.newFilesFollowUp]]: queued once the job is done, its start in the round's change
    * log then), or why it can't be, in the end entry (`newFiles`: `queued`, or `not_distributed` with its reason).
    */
  private def verify(job: Job, ctx: StepContext, st: ConflictsState, round: Round)(implicit session: DBSession): StepResult = {
    val roundId = round.getId
    // with a follow-up asked, the invariants in a step of their own, under the round's lock only (refix V4): the step
    // after takes the follow-up's rounds (the round held by the job meanwhile, as between two windows)
    val invariants = if (st.verified) None else RoundRebalanceHandler.invariantsFailure(round, st.checks)
    invariants match {
      case Some(error) => failed(job, st, error)
      case None if thenOf(job).isDefined && !st.verified => continue(job, st.copy(verified = true))
      case None =>
        Round.release(st.frozen, close = false)
        ctx.afterCommit(RoundImageCounts.invalidate(roundId))
        val followUp = thenOf(job).map(ask => distribution.newFilesFollowUp(Round.findById(roundId).getOrElse(round),
          job.createdBy, ask))
        // refused: why, with its arguments (the round it names), in the end entry and in the state the tab reads
        val refused = followUp.flatMap(_.left.toOption).map(e => RefusedFollowUp(e.key, e.args))
        val newFiles = followUp.fold(Json.obj()) {
          case Right(_) => Json.obj("newFiles" -> "queued")
          case Left(error) =>
            Json.obj("newFiles" -> "not_distributed", "newFilesReason" -> error.key, "newFilesArgs" -> error.args)
        }
        RoundChanges.event(round, Some(byOf(job)), endPath(actionOf(job)), RoundChanges.job(job.id) ++
          RoundChanges.ended(RoundChanges.Outcome.Finished, counts(st) ++ newFiles))
        val ended = st.copy(phase = Phase.Done, frozen = Nil, followUpRefused = refused)
        ctx.afterCommit(coiLog.info(line("coi_job_done", job, ended) +
          followUp.fold("")(f => s" newFiles=${f.fold(e => s"not_distributed reason=${e.key}", _ => "queued")}")))
        followUp.collect { case Right(f) => f } match {
          case Some((next, freeze, asked)) =>
            StepResult.Done(Json.toJsObject(ended), progress(job, ended), Some(next), onFollowUpQueued = (queued, s) => {
              // its previous rounds frozen and its start in the round's change log, only now that it is queued
              Round.freeze(freeze)(s)
              Round.findById(roundId)(s).foreach { r =>
                RoundChanges.event(r, job.createdBy, RoundChanges.Path.NewFiles, RoundChanges.job(queued.id) ++
                  Json.obj(RoundChanges.NewFilesAsked -> asked))(s)
                val toContest = services.RoundService.ToContest.logged(queued)
                if (toContest.nonEmpty) RoundChanges.snapshot(roundId)(s).foreach { case (now, snap) =>
                  RoundChanges.record(ContestChangeJdbc.RoundChanged, Some(snap), now, snap, job.createdBy,
                    RoundChanges.Path.Edit, actions = toContest)(s)
                }
              }
            })
          case None => StepResult.Done(Json.toJsObject(ended), progress(job, ended))
        }
    }
  }

  // ── failure, cancel, retry ─────────────────────────────────────────────────

  override def onFailed(job: Job, ctx: StepContext): JsObject = end(job, ctx, cancelled = false)

  /** At any time: it ends between two windows, the files done so far done, the others as they were. */
  override def onCancelled(job: Job, ctx: StepContext): JsObject = end(job, ctx, cancelled = true)

  /** Releases the round if the job froze it; the end entry once its start is there; the log line. */
  private def end(job: Job, ctx: StepContext, cancelled: Boolean): JsObject = readState(job) match {
    // a state that doesn't read: nothing released (a round it held stays frozen, flagged as left frozen for root)
    case None => job.state
    case Some(st) => endOf(job, ctx, st, cancelled)
  }

  private def endOf(job: Job, ctx: StepContext, st: ConflictsState, cancelled: Boolean): JsObject = {
    implicit val session: DBSession = ctx.session
    val roundId = roundIdOf(job)
    RoundRebalanceHandler.lockRun(roundId)
    Round.release(st.frozen, close = false)
    if (st.frozen.nonEmpty) ctx.afterCommit(RoundImageCounts.invalidate(roundId))
    // the round form's distribution asked with it is not queued: said, so that it is not lost silently (a Retry that
    // finishes queues it)
    val newFiles = if (thenOf(job).isDefined) Json.obj("newFiles" -> "not_distributed") else Json.obj()
    if (st.started) Round.findById(roundId).foreach { round =>
      if (cancelled)
        RoundChanges.event(round, ctx.by, endPath(actionOf(job)), RoundChanges.job(job.id) ++
          RoundChanges.ended(RoundChanges.Outcome.Cancelled, counts(st) ++ newFiles))
      else
        RoundChanges.event(round, job.createdBy, endPath(actionOf(job)), RoundChanges.job(job.id) ++
          RoundChanges.ended(RoundChanges.Outcome.Failed,
            counts(st) ++ newFiles ++ job.failure.flatMap(_.reference).fold(Json.obj())(r => Json.obj("reference" -> r))))
    }
    val ended = st.copy(frozen = Nil)
    val event =
      if (cancelled) line("coi_job_cancelled", job, ended) + ctx.by.fold("")(b => s" byAccountId=$b")
      else line("coi_job_failed", job, ended) + job.failure.fold("")(f => s" error=${f.key}")
    ctx.afterCommit(coiLog.info(event))
    Json.toJsObject(ended)
  }

  /** How many of the files were handled when the job was cancelled, and that the others are as they were. */
  override def cancelledNote(job: Job): Option[JobError] = {
    val st = stateOf(job)
    val key =
      if (actionOf(job) == Action.Requalify) CancelledRequalifyKey
      else if (thenOf(job).isDefined) CancelledDisqualifyThenKey else CancelledDisqualifyKey
    if (st.started) Some(JobError(key, Seq(st.handled.toString, askedOf(job).toString)))
    // cancelled before it started: only the distribution asked with it needs saying
    else Option.when(thenOf(job).isDefined)(JobError(CancelledThenKey, Nil))
  }

  /** From "pause" at the cursor: the round frozen again, each file checked again. Refused at once, nothing written,
    * where "pause" would refuse it (the refusals under the round's lock, as an add's Retry), and for a state that does
    * not read.
    */
  override def onRetry(job: Job, ctx: StepContext): JsObject = {
    implicit val session: DBSession = ctx.session
    forget(job.id)
    val roundId = roundIdOf(job)
    val st = readState(job).getOrElse(throw JobScheduler.RetryRefusal(StateKey, Seq(roundNumber(job))))
    // a job failed for an action or a reason this binary doesn't know is refused, not queued again (final review Y10)
    if (!Action.All.contains(actionOf(job))) throw JobScheduler.RetryRefusal(ActionKey, Seq(roundNumber(job)))
    if (actionOf(job) == Action.Requalify && !reasonOf(job).exists(RoundConflicts.RequalifyReason.All.contains))
      throw JobScheduler.RetryRefusal(ReasonKey, Seq(roundNumber(job)))
    val run = RoundRebalanceHandler.lockRun(roundId)
    val round = Round.findById(roundId)
    (run, round) match {
      case (Some(r), Some(found)) if job.contestId.contains(found.contestId) =>
        refusal(found, r, frozenByUs = st.frozen.contains(roundId), by = job.createdBy)
          .foreach(e => throw JobScheduler.RetryRefusal(e.key, e.args))
      case _ => throw JobScheduler.RetryRefusal(MissingKey, Seq(roundId.toString))
    }
    Round.release(st.frozen, close = false) // nothing, normally: a failure released it
    Json.toJsObject(st.copy(phase = Phase.Pause, frozen = Nil, verified = false))
  }

  // ── helpers ────────────────────────────────────────────────────────────────

  /** A refusal found by a step: the job fails with it, and its cleanup releases the round. */
  private def failed(job: Job, st: ConflictsState, error: JobError): StepResult = {
    logger.warn(s"Job ${job.id} ($Kind): round ${roundIdOf(job)} refused: ${error.describe}")
    StepResult.Failed(error, Json.toJsObject(st), progress(job, st))
  }

  private def continue(job: Job, st: ConflictsState): StepResult =
    StepResult.Continue(Json.toJsObject(st), progress(job, st))

  private def progress(job: Job, st: ConflictsState): Progress =
    Progress(done = Some(st.handled), total = Some(askedOf(job)), unit = Some("files"))
}

object RoundConflictsHandler {

  /** A constant (inlined where read: `RoundRebalanceHandler.PausingKinds` reads it while its object starts). */
  final val Kind = "round_conflicts"

  /** Files per "apply" step when `jobs.roundConflicts.chunkFiles` isn't set: at 20 jurors, at most 10,000 vote rows,
    * under the distribution's 15,000 (db practices §5.5).
    */
  val DefaultChunkFiles: Int = 500

  object Phase {
    val Pause: String = "pause"
    val Apply: String = "apply"
    val Verify: String = "verify"
    val Done: String = "done"
  }

  /** `params.action`. */
  object Action {
    val Disqualify: String = "disqualify"
    val Requalify: String = "requalify"
    val All: Seq[String] = Seq(Disqualify, Requalify)
  }

  /** `params.source`: where the admin asked (the round form's "Leave out conflicts of interest", or the
    * Disqualified tab of Matching files).
    */
  object Source {
    val Form: String = "form"
    val Tab: String = "tab"
    val All: Seq[String] = Seq(Form, Tab)
  }

  /** The audit lines (ids and counts only): the `coi` logger, as [[RoundConflicts.logger]]. */
  private lazy val coiLog: Logger = RoundConflicts.logger

  // refusals and failures: job error keys (job.error.*, shown by the job's status)
  /** The round no longer exists, or the job's round is not of its contest. */
  val MissingKey: String = "job.error.coi.missing"
  /** Being set up (`distributing`: being created, in review, its creation failed or was cancelled). */
  val SetupKey: String = "job.error.coi.setup"
  /** Another job holds the round's key. */
  val BusyKey: String = "job.error.coi.busy"
  /** Frozen for another round's job (a next round's distribution reading its votes), or left frozen. */
  val FrozenKey: String = "job.error.coi.frozen"
  /** The account that asked judges the round while it is open (sees only their own votes in it): another admin, or
    * root, disqualifies or requalifies its files (part 3, question 4 (5); the tab says [[RoundConflictsService.TabKeys]]'s
    * `round.own.votes.changes`).
    */
  val OwnVotesKey: String = "job.error.coi.own.votes"
  /** A requalify's reason not one of [[RoundConflicts.RequalifyReason.All]]. */
  val ReasonKey: String = "job.error.coi.reason"
  /** An action this binary doesn't know (a later one's job). */
  val ActionKey: String = "job.error.coi.action"
  /** An "apply" window's own check found its files not as it wrote them: the window undone, with the reference. */
  val VerifyKey: String = "job.error.coi.verify"
  /** An "apply" window's own check found files of it without the vote rows it left them: the window undone. */
  val VerifyVotesKey: String = "job.error.coi.verify.votes"
  /** The job's state doesn't read (a later binary's, or damaged): failed, nothing touched. */
  val StateKey: String = "job.error.coi.state"

  /** The cancel's flash: how many of the files were handled, of how many. */
  val CancelledDisqualifyKey: String = "round.conflicts.cancelled.disqualify"
  val CancelledRequalifyKey: String = "round.conflicts.cancelled.requalify"
  /** A disqualify asked with the round form's distribution, cancelled: those files were not distributed. */
  val CancelledDisqualifyThenKey: String = "round.conflicts.cancelled.disqualify.then"
  /** Cancelled before it started, with the round form's distribution: not distributed. */
  val CancelledThenKey: String = "round.conflicts.cancelled.then"
  /** The distribution asked with a Done job was refused at its end ([[followUpRefused]]): why, and what to do. */
  val ThenRefusedKey: String = "coi.then.refused"

  /** The tab, beside a failed job asked with the round form's distribution: not distributed until a Retry finishes it. */
  val ThenWaitingKey: String = "round.conflicts.then.waiting"

  /** The job's title as a page names it (its status's label): the round's number. */
  val TitleDisqualifyKey: String = "round.conflicts.job.disqualify"
  val TitleRequalifyKey: String = "round.conflicts.job.requalify"

  /** The follow-up distribution refused at the end of a Done job ([[ConflictsState.followUpRefused]]), if it was. */
  def followUpRefused(job: Job): Option[RefusedFollowUp] =
    if (job.isDone) job.state.validate[ConflictsState].asOpt.flatMap(_.followUpRefused) else None

  /** Whether a Done job's refused follow-up ([[followUpRefused]]) is still to be said on the tab: no distribution of
    * the round was queued since the job ended. By time, not by id: a Retry keeps the job's id, so a distribution queued
    * and done between its failure and the Retry that finished it has a larger id and yet ran before the refusal. A job
    * with no end time recorded is compared by id.
    *
    * @param latestDistribution the round's latest distribution job, if any
    */
  def refusalStands(job: Job, latestDistribution: Option[Job]): Boolean =
    followUpRefused(job).isDefined && latestDistribution.forall { d =>
      job.finishedAt.orElse(job.updatedAt).fold(d.id < job.id)(end => d.createdAt.isBefore(end))
    }

  /** A row of `vote` or `vote_aside` as a window's check compares it: its id, its juror and its rate (0 for none). */
  private final case class VoteRow(id: Long, juror: Long, rate: Int)

  /** Vote ids per read of their criteria rates: below the 1,000 from which an `IN` list becomes a subquery. */
  private val RatesChunk = 500

  /** `action`'s title key ([[TitleDisqualifyKey]], [[TitleRequalifyKey]]). */
  def titleKey(job: Job): String = if (actionOf(job) == Action.Requalify) TitleRequalifyKey else TitleDisqualifyKey

  /** Keys of the refusals that are not `job.error.*` (shown as stored, [[JobError.RefusalKeys]]): a change half applied. */
  lazy val RefusalKeys: Set[String] = RoundJobGate.HalfAppliedKeys

  /** Every key the job is shown with (the messages files' completeness check). */
  val Keys: Seq[String] = Seq(MissingKey, SetupKey, BusyKey, FrozenKey, OwnVotesKey, ReasonKey, ActionKey, VerifyKey, VerifyVotesKey, StateKey,
    CancelledDisqualifyKey, CancelledRequalifyKey, CancelledDisqualifyThenKey, CancelledThenKey, ThenWaitingKey, ThenRefusedKey,
    TitleDisqualifyKey, TitleRequalifyKey, NewFilesAsk.FailedKey, NewFilesAsk.JuryKey,
    NewFilesAsk.TopUpKey, NewFilesAsk.PreviousKey)

  /** The job of `action` on `round`'s files `pageIds` (the round's dedupe key; its files compactly, [[Removals]]), asked
    * by account `by` from `source`, with a requalify's `reason`. Its caller checks the refusals and fixes the files
    * under the round's lock, and queues it ([[JobScheduler.enqueue]]).
    */
  def newJob(round: Round, action: String, pageIds: Seq[Long], reason: Option[String], source: String, by: Long,
      ask: Option[NewFilesAsk] = None): NewJob = {
    val pages = Removals().add(pageIds.distinct.sorted)
    NewJob(Kind, Some(round.contestId), Some(RoundDistributionHandler.SubjectType), round.id,
      Some(RoundDistributionHandler.dedupeKey(round.getId)),
      params = Json.obj("roundId" -> round.getId, "action" -> action, "pages" -> pages, "asked" -> pages.count,
        "source" -> source) ++ reason.fold(Json.obj())(r => Json.obj("reason" -> r)) ++
        ask.fold(Json.obj())(t => Json.obj(ThenParam -> t)),
      progress = Progress(Some(0L), Some(pages.count), Some("files")), createdBy = Some(by))
  }

  /** Why the job can't hold the round now, if it can't (the plan's question 4), in this order: being set up
    * ([[SetupKey]]); another job on the round's key ([[BusyKey]]); a change of its files or jurors per file half applied
    * (its own key, [[RoundJobGate]]: its Retry would undo the job's files); frozen for another round's job, or left
    * frozen ([[FrozenKey]]); the account `by` judges the round while it is open ([[OwnVotesKey]]: a juror of it, who sees
    * only their own votes there, [[services.GalleryService.ownVotesOnlyIn]]; as a source change refuses them). An open
    * round and a stopped one are both taken (part 3): the job freezes it at "pause" and releases it as it was, or as a
    * Start or Stop saved meanwhile says (F11). A retired contest is not refused (its rounds can't be started: stopped).
    * Plain reads under the caller's round lock.
    *
    * @param frozenByUs the job holds the round frozen (its own pause): "open" is then what it will be at the release,
    *                   not a refusal (a Start saved meanwhile does not stop the job)
    * @param self       the job checking: its own key is no refusal
    * @param by         the account that asks (the press's, or the job's creator: the job runs as them); no default, so
    *                   that no caller leaves the own-votes clause out by omission
    */
  def refusal(round: Round, run: RoundRebalanceHandler.RoundRun, frozenByUs: Boolean, self: Option[Long] = None,
      by: Option[Long])(implicit session: DBSession): Option[JobError] = {
    val n = round.number.toString
    if (run.distributing) Some(JobError(SetupKey, Seq(n)))
    else if (services.jobs.JobJdbc.activeByDedupeKey(RoundDistributionHandler.dedupeKey(round.getId)).exists(j => !self.contains(j.id)))
      Some(JobError(BusyKey, Seq(n)))
    else RoundJobGate.refusal(round).orElse(
      if (run.frozenByOther(frozenByUs)) Some(JobError(FrozenKey, Seq(n)))
      else if (!frozenByUs && by.exists(services.GalleryService.ownVotesOnlyIn(_, round.getId, open = run.running)))
        Some(JobError(OwnVotesKey, Seq(n)))
      else None)
  }

  /** The round is open now as [[Round.openCond]] says, from its flags as locked: active, being created, or frozen while
    * open (held by a job while open, or started since).
    */
  def openNow(run: RoundRebalanceHandler.RoundRun): Boolean =
    run.active || run.distributing || (run.freezeCount > 0 && run.activeBeforeFreeze)

  private def startPath(action: String): String =
    if (action == Action.Requalify) RoundChanges.Path.CoiRequalify else RoundChanges.Path.CoiDisqualify

  private def endPath(action: String): String =
    if (action == Action.Requalify) RoundChanges.Path.CoiRequalifyEnd else RoundChanges.Path.CoiDisqualifyEnd

  /** An end entry's counts ([[RoundChanges.ended]]'s `more`). */
  private def counts(st: ConflictsState): JsObject =
    Json.obj("done" -> st.done, "already" -> st.already, "skipped" -> st.skipped)

  /** A log line of the job's end: ids, codes and counts. */
  private def line(event: String, job: Job, st: ConflictsState): String =
    s"$event roundId=${roundIdOf(job)} jobId=${job.id} action=${loggedAction(job)} accountId=${job.createdBy.getOrElse(0L)} " +
      s"asked=${askedOf(job)} done=${st.done} already=${st.already} skipped=${st.skipped} votesAside=${st.votesAside}"

  /** The job's round's number as the messages name it, or its id if it is gone. */
  def roundNumber(job: Job)(implicit session: DBSession): String =
    Round.findById(roundIdOf(job)).fold(roundIdOf(job).toString)(_.number.toString)

  def roundIdOf(job: Job): Long =
    (job.params \ "roundId").asOpt[Long].orElse(job.subjectId).getOrElse(throw new IllegalStateException(s"Job ${job.id}: no round"))

  def actionOf(job: Job): String = (job.params \ "action").asOpt[String].getOrElse("")

  /** The action as a log line carries it: one of [[Action.All]], else `unknown` (never a raw parameter). */
  def loggedAction(job: Job): String = Action.All.find(_ == actionOf(job)).getOrElse("unknown")

  def reasonOf(job: Job): Option[String] = (job.params \ "reason").asOpt[String]

  /** `params.then`: the round form's distribution asked with the tick ([[NewFilesAsk]]). */
  val ThenParam: String = "then"

  def thenOf(job: Job): Option[NewFilesAsk] = (job.params \ ThenParam).asOpt[NewFilesAsk]

  def sourceOf(job: Job): String = (job.params \ "source").asOpt[String].getOrElse(Source.Tab)

  /** The source as a log line carries it: one of [[Source.All]], else `unknown` (never a raw parameter). */
  def loggedSource(job: Job): String = Source.All.find(_ == sourceOf(job)).getOrElse("unknown")

  def pagesParam(job: Job): Removals = (job.params \ "pages").asOpt[Removals].getOrElse(Removals())

  def askedOf(job: Job): Long = (job.params \ "asked").asOpt[Long].getOrElse(pagesParam(job).count)

  /** Who asked: `dq_by`, the events' and the change log's actor. */
  def byOf(job: Job): Long = job.createdBy.getOrElse(throw new IllegalStateException(s"Job ${job.id}: no account"))

  private val stateLog = Logger("services.distribution.RoundConflictsHandler")

  /** The job's state, or None with a WARN line if it doesn't read (never silently: as a default it would run the job
    * from "pause" again, freezing the round a second time).
    */
  def readState(job: Job): Option[ConflictsState] = job.state.validate[ConflictsState] match {
    case JsSuccess(st, _) => Some(st)
    case error: JsError =>
      stateLog.warn(s"Job ${job.id} ($Kind): its state doesn't read (${JsError.toJson(error)}): failed, nothing touched")
      None
  }

  /** The job's state, the default if it doesn't read ([[readState]]): for the pages and the counts only. */
  def stateOf(job: Job): ConflictsState = readState(job).getOrElse(ConflictsState())

  /** Not a juror of the open round, who sees only their own votes there (the handler's [[RoundConflictsHandler.mayManage]]). */
  def ownVotesAllowed(job: Job, user: User): Boolean =
    job.subjectId.flatMap(Round.findById(_)).exists(round =>
      !services.GalleryService.ownVotesOnlyRounds(user, Seq(round)).contains(round.getId))

}
