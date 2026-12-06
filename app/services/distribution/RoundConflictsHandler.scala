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
  * @param holdCursor  the cursor at the latest "pause": "verify" checks the files after it, which the job handled while
  *                    it held the round without a break (between a failure and its Retry the round is released, and
  *                    another action may change files the job had handled)
  * @param holdDone    [[done]] at the latest "pause"
  * @param holdAlready [[already]] at the latest "pause"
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
    holdCursor: Long = 0L,
    holdDone: Long = 0L,
    holdAlready: Long = 0L
) {

  /** The job's files handled so far: the progress. */
  def handled: Long = done + already + skipped
}

object ConflictsState {
  implicit val format: OFormat[ConflictsState] = Json.using[Json.WithDefaultValues].format[ConflictsState]
}

/** Disqualifies a round's conflicts of interest, or requalifies its disqualified files, as a [[Job]] of kind
  * [[RoundConflictsHandler.Kind]] whose subject is the round (docs/plans/2026-12-06-disqualify-open-round.md, part 1,
  * task 2): what [[RoundConflicts.disqualifyLocked]] and [[RoundConflicts.requalifyLocked]] do, a window of the job's
  * files a step, any number of files. It shares the round's dedupe key ([[RoundDistributionHandler.dedupeKey]]): it
  * never runs beside a fill, distribution, juror's add, reassign, change of the jurors per file or source edit of the
  * round, and a second request finds it. It is one of the kinds that hold a round
  * ([[RoundRebalanceHandler.PausingKinds]]).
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
  *     round as locked, [[Round.openCond]]: a Start saved while the job holds the round opens it at the release, so a
  *     window after it keeps a file deleted on Commons `deleted`): `job` → `round` → `images` (page order) → `vote` →
  *     `vote_aside` → `criteria_rate` → `round_image` → `round_image_event`. The writes and the new cursor commit
  *     together; a file already in the target state is skipped, so a window run again writes nothing twice;
  *  3. "verify": under the round's lock, the job's files after the latest "pause"'s cursor read again in chunks of
  *     2,000: for a disqualify, those `dq` now are those found `dq` already plus those the job disqualified; for a
  *     requalify, those not `dq` now (in the round) are those found so plus those it requalified. Exact: while the job
  *     holds the round's key and its freeze, nothing else writes the round's rows. Then the invariants against the
  *     baseline ([[RoundRebalanceHandler.invariantsFailure]]), the round released ([[Round.release]]: open or stopped
  *     as it was, or as a Start or Stop saved meanwhile says), the end entry, Done.
  *
  * Never half applied: each window leaves the round consistent, a file wholly done or untouched. A failure and a
  * Cancel (at any time) release the round, with the end entry (failed with the error's reference, or cancelled by
  * who pressed it, with the counts); a Retry resumes from "pause" at the cursor. No Abandon.
  *
  * Logged on the `coi` logger by ids and counts only, at its end (`coi_job_done`, `coi_job_failed`,
  * `coi_job_cancelled`): no file list, the round's history (`round_image_event`) has the files.
  */
@Singleton
class RoundConflictsHandler @Inject() (config: Configuration) extends JobHandler with Logging {

  import RoundConflictsHandler._

  val kind: String = Kind

  override def priority: Boolean = true

  /** Files per "apply" step (`jobs.roundConflicts.chunkFiles`); below 1 taken as 1. */
  val chunkFiles: Int = math.max(1, config.getOptional[Int]("jobs.roundConflicts.chunkFiles").getOrElse(DefaultChunkFiles))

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

  def step(job: Job, ctx: StepContext): StepResult = {
    implicit val session: DBSession = ctx.session
    val st = stateOf(job)
    val roundId = roundIdOf(job)
    // the round locked first; the job's round, of its contest (a crafted or stale job is refused, nothing written)
    val held = for {
      run   <- RoundRebalanceHandler.lockRun(roundId)
      round <- Round.findById(roundId) if job.subjectId.contains(roundId) && job.contestId.contains(round.contestId)
    } yield (run, round)
    held match {
      case None => failed(job, st, JobError(MissingKey, Seq(roundId.toString)))
      case Some((run, round)) =>
        refusal(round, run, frozenByUs = st.frozen.contains(roundId), self = Some(job.id)) match {
          case Some(error) => failed(job, st, error)
          case None =>
            st.phase match {
              case Phase.Pause  => pause(job, ctx, st, round)
              case Phase.Apply  => apply(job, ctx, st, round, run)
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
      checks = RoundRebalanceHandler.baseline(roundId, st.checks),
      holdCursor = st.cursor, holdDone = st.done, holdAlready = st.already))
  }

  /** "apply": the next window of the job's files after the cursor, each checked again and written; "verify" after the
    * last.
    */
  private def apply(job: Job, ctx: StepContext, st: ConflictsState, round: Round, run: RoundRebalanceHandler.RoundRun)(
      implicit session: DBSession): StepResult = {
    val roundId = round.getId
    val pages = pagesOf(job)
    val window = pages.iterator.dropWhile(_ <= st.cursor).take(chunkFiles).toSeq
    if (window.isEmpty) continue(job, st.copy(phase = Phase.Verify))
    else {
      val by = byOf(job)
      // the window's statuses before its writes, under the round's lock (every writer of its rows holds it)
      val before = RoundImageJdbc.statuses(roundId, window)
      val next = actionOf(job) match {
        case Action.Requalify =>
          val back = RoundConflicts.requalifyLocked(roundId, window, reasonOf(job).getOrElse(""), by, openNow = openNow(run))
          val inRound = window.count(before.contains)
          st.copy(done = st.done + back.size, already = st.already + (inRound - back.size),
            skipped = st.skipped + (window.size - inRound))
        case _ =>
          // the vote rows of the window's files, read before the move: while the job holds the round no vote is
          // written (the round's gate, Round.voteGate), so these are the rows the move sets aside
          val rows = sql"""SELECT page_id, COUNT(*) FROM vote WHERE round_id = $roundId AND page_id IN ($window)
                           GROUP BY page_id""".map(rs => rs.long(1) -> rs.long(2)).list().toMap
          val files = RoundConflicts.disqualifyLocked(roundId, round.contestId, by, only = Some(window)).map(_._1)
          val dqBefore = window.count(p => before.get(p).contains(RoundImageJdbc.Status.Dq))
          st.copy(done = st.done + files.size, already = st.already + dqBefore,
            skipped = st.skipped + (window.size - files.size - dqBefore),
            votesAside = st.votesAside + files.map(rows.getOrElse(_, 0L)).sum)
      }
      if (next.done > st.done) ctx.afterCommit(RoundImageCounts.invalidate(roundId))
      afterWindow(roundId, window)
      continue(job, next.copy(cursor = window.last, phase = if (window.last == pages.last) Phase.Verify else Phase.Apply))
    }
  }

  /** "verify": the job's files since the latest "pause" as counted, the invariants; then the round released, the end
    * entry, Done.
    */
  private def verify(job: Job, ctx: StepContext, st: ConflictsState, round: Round)(implicit session: DBSession): StepResult = {
    val roundId = round.getId
    val requalify = actionOf(job) == Action.Requalify
    val since = pagesOf(job).filter(_ > st.holdCursor)
    val found = since.grouped(VerifyChunk).map { chunk =>
      RoundImageJdbc.statuses(roundId, chunk).values.count(s => if (requalify) s != RoundImageJdbc.Status.Dq else s == RoundImageJdbc.Status.Dq)
    }.sum.toLong
    val expected = (st.done - st.holdDone) + (st.already - st.holdAlready)
    if (found != expected)
      return failed(job, st, JobError(VerifyKey, Seq(round.number.toString, found.toString, expected.toString)))
    RoundRebalanceHandler.invariantsFailure(round, st.checks) match {
      case Some(error) => return failed(job, st, error)
      case None        =>
    }
    Round.release(st.frozen, close = false)
    ctx.afterCommit(RoundImageCounts.invalidate(roundId))
    RoundChanges.event(round, Some(byOf(job)), endPath(actionOf(job)), RoundChanges.job(job.id) ++
      RoundChanges.ended(RoundChanges.Outcome.Finished, counts(st)))
    val ended = st.copy(phase = Phase.Done, frozen = Nil)
    ctx.afterCommit(coiLog.info(line("coi_job_done", job, ended)))
    StepResult.Done(Json.toJsObject(ended), progress(job, ended))
  }

  // ── failure, cancel, retry ─────────────────────────────────────────────────

  override def onFailed(job: Job, ctx: StepContext): JsObject = end(job, ctx, cancelled = false)

  /** At any time: it ends between two windows, the files done so far done, the others as they were. */
  override def onCancelled(job: Job, ctx: StepContext): JsObject = end(job, ctx, cancelled = true)

  /** Releases the round if the job froze it; the end entry once its start is there; the log line. */
  private def end(job: Job, ctx: StepContext, cancelled: Boolean): JsObject = {
    implicit val session: DBSession = ctx.session
    val st = stateOf(job)
    val roundId = roundIdOf(job)
    RoundRebalanceHandler.lockRun(roundId)
    Round.release(st.frozen, close = false)
    if (st.frozen.nonEmpty) ctx.afterCommit(RoundImageCounts.invalidate(roundId))
    if (st.started) Round.findById(roundId).foreach { round =>
      if (cancelled)
        RoundChanges.event(round, ctx.by, endPath(actionOf(job)), RoundChanges.job(job.id) ++
          RoundChanges.ended(RoundChanges.Outcome.Cancelled, counts(st)))
      else
        RoundChanges.event(round, job.createdBy, endPath(actionOf(job)), RoundChanges.job(job.id) ++
          RoundChanges.ended(RoundChanges.Outcome.Failed,
            counts(st) ++ job.failure.flatMap(_.reference).fold(Json.obj())(r => Json.obj("reference" -> r))))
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
    Option.when(st.started)(JobError(if (actionOf(job) == Action.Requalify) CancelledRequalifyKey else CancelledDisqualifyKey,
      Seq(st.handled.toString, askedOf(job).toString)))
  }

  /** From "pause" at the cursor: the refusals checked again, the round frozen again, each file checked again. */
  override def onRetry(job: Job, ctx: StepContext): JsObject = {
    implicit val session: DBSession = ctx.session
    forget(job.id)
    val st = stateOf(job)
    RoundRebalanceHandler.lockRun(roundIdOf(job))
    Round.release(st.frozen, close = false) // nothing, normally: a failure released it
    Json.toJsObject(st.copy(phase = Phase.Pause, frozen = Nil))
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
  val DefaultChunkFiles = 500

  /** Files whose statuses "verify" reads per statement. */
  val VerifyChunk = 2000

  object Phase {
    val Pause = "pause"
    val Apply = "apply"
    val Verify = "verify"
    val Done = "done"
  }

  /** `params.action`. */
  object Action {
    val Disqualify = "disqualify"
    val Requalify = "requalify"
    val All: Seq[String] = Seq(Disqualify, Requalify)
  }

  /** `params.source`: where the admin asked (the round form's "Leave out conflicts of interest", or the
    * Disqualified tab of Matching files).
    */
  object Source {
    val Form = "form"
    val Tab = "tab"
  }

  /** The audit lines (ids and counts only): the `coi` logger, as [[RoundConflicts.logger]]. */
  private lazy val coiLog: Logger = RoundConflicts.logger

  // refusals and failures: job error keys (job.error.*, shown by the job's status)
  /** The round no longer exists, or the job's round is not of its contest. */
  val MissingKey = "job.error.coi.missing"
  /** Being set up (`distributing`: being created, in review, its creation failed or was cancelled). */
  val SetupKey = "job.error.coi.setup"
  /** Another job holds the round's key. */
  val BusyKey = "job.error.coi.busy"
  /** Frozen for another round's job (a next round's distribution reading its votes), or left frozen. */
  val FrozenKey = "job.error.coi.frozen"
  /** Open to its jurors (part 1: only a stopped round). */
  val OpenKey = "job.error.coi.open"
  /** A requalify's reason not one of [[RoundConflicts.RequalifyReason.All]]. */
  val ReasonKey = "job.error.coi.reason"
  /** An action this binary doesn't know (a later one's job). */
  val ActionKey = "job.error.coi.action"
  /** "verify": the job's files not as counted. */
  val VerifyKey = "job.error.coi.verify"

  /** The cancel's flash: how many of the files were handled, of how many. */
  val CancelledDisqualifyKey = "round.conflicts.cancelled.disqualify"
  val CancelledRequalifyKey = "round.conflicts.cancelled.requalify"

  /** The job's title as a page names it (its status's label): the round's number. */
  val TitleDisqualifyKey = "round.conflicts.job.disqualify"
  val TitleRequalifyKey = "round.conflicts.job.requalify"

  /** `action`'s title key ([[TitleDisqualifyKey]], [[TitleRequalifyKey]]). */
  def titleKey(job: Job): String = if (actionOf(job) == Action.Requalify) TitleRequalifyKey else TitleDisqualifyKey

  /** Keys of the refusals that are not `job.error.*` (shown as stored, [[JobError.RefusalKeys]]): a change half applied. */
  lazy val RefusalKeys: Set[String] = RoundJobGate.HalfAppliedKeys

  /** Every key the job is shown with (the messages files' completeness check). */
  val Keys: Seq[String] = Seq(MissingKey, SetupKey, BusyKey, FrozenKey, OpenKey, ReasonKey, ActionKey, VerifyKey,
    CancelledDisqualifyKey, CancelledRequalifyKey, TitleDisqualifyKey, TitleRequalifyKey)

  /** The job of `action` on `round`'s files `pageIds` (the round's dedupe key; its files compactly, [[Removals]]), asked
    * by account `by` from `source`, with a requalify's `reason`. Its caller checks the refusals and fixes the files
    * under the round's lock, and queues it ([[JobScheduler.enqueue]]).
    */
  def newJob(round: Round, action: String, pageIds: Seq[Long], reason: Option[String], source: String, by: Long): NewJob = {
    val pages = Removals().add(pageIds.distinct.sorted)
    NewJob(Kind, Some(round.contestId), Some(RoundDistributionHandler.SubjectType), round.id,
      Some(RoundDistributionHandler.dedupeKey(round.getId)),
      params = Json.obj("roundId" -> round.getId, "action" -> action, "pages" -> pages, "asked" -> pages.count,
        "source" -> source) ++ reason.fold(Json.obj())(r => Json.obj("reason" -> r)),
      progress = Progress(Some(0L), Some(pages.count), Some("files")), createdBy = Some(by))
  }

  /** Why the job can't hold the round now, if it can't (the plan's question 4), in this order: being set up
    * ([[SetupKey]]); another job on the round's key ([[BusyKey]]); a change of its files or jurors per file half applied
    * (its own key, [[RoundJobGate]]: its Retry would undo the job's files); frozen for another round's job, or left
    * frozen ([[FrozenKey]]); open to its jurors ([[OpenKey]], part 1: a round the job froze while stopped and that was
    * started since goes on to its end, F11). A retired contest is not refused (its rounds can't be started: stopped).
    * Plain reads under the caller's round lock.
    *
    * @param frozenByUs the job holds the round frozen (its own pause)
    * @param self       the job checking: its own key is no refusal
    */
  def refusal(round: Round, run: RoundRebalanceHandler.RoundRun, frozenByUs: Boolean, self: Option[Long] = None)(implicit
      session: DBSession): Option[JobError] = {
    val n = round.number.toString
    if (run.distributing) Some(JobError(SetupKey, Seq(n)))
    else if (services.jobs.JobJdbc.activeByDedupeKey(RoundDistributionHandler.dedupeKey(round.getId)).exists(j => !self.contains(j.id)))
      Some(JobError(BusyKey, Seq(n)))
    else RoundJobGate.refusal(round).orElse(
      if (run.frozenByOther(frozenByUs)) Some(JobError(FrozenKey, Seq(n)))
      else if (!frozenByUs && run.running) Some(JobError(OpenKey, Seq(n)))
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
    s"$event roundId=${roundIdOf(job)} jobId=${job.id} action=${actionOf(job)} accountId=${job.createdBy.getOrElse(0L)} " +
      s"asked=${askedOf(job)} done=${st.done} already=${st.already} skipped=${st.skipped} votesAside=${st.votesAside}"

  def roundIdOf(job: Job): Long =
    (job.params \ "roundId").asOpt[Long].orElse(job.subjectId).getOrElse(throw new IllegalStateException(s"Job ${job.id}: no round"))

  def actionOf(job: Job): String = (job.params \ "action").asOpt[String].getOrElse("")

  def reasonOf(job: Job): Option[String] = (job.params \ "reason").asOpt[String]

  def sourceOf(job: Job): String = (job.params \ "source").asOpt[String].getOrElse(Source.Tab)

  def pagesParam(job: Job): Removals = (job.params \ "pages").asOpt[Removals].getOrElse(Removals())

  def askedOf(job: Job): Long = (job.params \ "asked").asOpt[Long].getOrElse(pagesParam(job).count)

  /** Who asked: `dq_by`, the events' and the change log's actor. */
  def byOf(job: Job): Long = job.createdBy.getOrElse(throw new IllegalStateException(s"Job ${job.id}: no account"))

  def stateOf(job: Job): ConflictsState = job.state.validate[ConflictsState].getOrElse(ConflictsState())

  /** Not a juror of the open round, who sees only their own votes there (the handler's [[RoundConflictsHandler.mayManage]]). */
  def ownVotesAllowed(job: Job, user: User): Boolean =
    job.subjectId.flatMap(Round.findById(_)).exists(round =>
      !services.GalleryService.ownVotesOnlyRounds(user, Seq(round)).contains(round.getId))

  /** Whether `user` may see the job's status poll, Cancel and Retry ([[controllers.JobController]]'s rule): a real admin of
    * its contest ([[controllers.Secured.realAdminOf]]), not one who sees only their own votes in its round.
    */
  def mayManage(job: Job, user: User): Boolean =
    controllers.Secured.realAdminOf(user, job.contestId) && ownVotesAllowed(job, user)
}
