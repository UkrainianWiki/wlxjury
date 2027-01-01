package services.distribution

import db.scalikejdbc._
import play.api.Logging
import play.api.libs.json._
import scalikejdbc._
import services.RoundLineage
import services.imports.FirstUploadBackfillHandler
import services.jobs._

import java.lang.{Long => JLong}
import javax.inject.{Inject, Singleton}
import scala.collection.concurrent.TrieMap
import scala.collection.mutable.Buffer

/** What R4's apply of a source edit did to the round's files (`job.state.counts`, and the change log's).
  *
  * @param unvoted         files that left with no work recorded (their open tasks set aside)
  * @param voted           voted files that left (`voted = disqualify`), their votes set aside
  * @param keptVoted       voted files kept `in` (`voted = keep`), not counting [[votedAfterCheck]]'s
  * @param votedAfterCheck files with no work recorded at the commit's recheck that had some under a "remove"
  *                        window's votes' lock (their first vote landed since: while the round was open again after
  *                        a failure, before a Retry): kept `in`, whatever the voted choice (decision Q1 of
  *                        2026-11-30), listed in the job's result ([[MembershipState.votedAfter]])
  * @param keptUnchecked   failing files whose first upload is still not checked: kept ("upload time not checked")
  * @param votesAside      vote rows (cast votes and open tasks) set aside with the files that left
  */
final case class MembershipCounts(unvoted: Long = 0L, voted: Long = 0L, keptVoted: Long = 0L,
    votedAfterCheck: Long = 0L, keptUnchecked: Long = 0L, votesAside: Long = 0L) {
  def left: Long = unvoted + voted
}

object MembershipCounts {
  implicit val format: OFormat[MembershipCounts] = Json.using[Json.WithDefaultValues].format[MembershipCounts]
}

/** The round as it was before the apply saved the change (its first `pause`): what a later undo needs
  * (docs/plans/2026-11-30-round-membership-apply.md §8, planned): the filters as stored
  * ([[SourcePreview.filtersJson]]), "Leave out conflicts of interest", and the source version and mode.
  */
final case class MembershipBefore(filters: JsObject, excludeCoi: Boolean, sourceVersion: Option[Long],
    sourceMode: Option[String])

object MembershipBefore {
  implicit val format: OFormat[MembershipBefore] = Json.using[Json.WithDefaultValues].format[MembershipBefore]
}

/** The resume cursor of a `round_membership` job (`job.state`).
  *
  * @param phase         [[RoundMembershipHandler.Phase]]
  * @param cursor        "uploads", "remove": the last page id a committed step read
  * @param frozen        the rounds this job holds frozen: the round and the previous rounds it reads
  * @param checks        the invariants' baseline of the first "pause" ([[VerifyChecks]])
  * @param inBefore      the round's `in` files at the latest "pause"
  * @param before        the round's settings and source before the change (the first "pause"; for a later undo)
  * @param recheck       the preview's steps run again while the round is frozen (rank, members); its ranking
  *                      is kept for "remove"
  * @param committed     "commit" saved the change: no Cancel since; a Retry resumes "remove"
  * @param sourceVersion the round's source version the change wrote (or promoted)
  * @param counts        what "remove" did
  * @param seen          rows read (the progress)
  * @param removals      the recheck's removals (its `unvoted` and `voted` files, every one): "remove" acts only on
  *                      these, so a run after a Retry or a lease takeover, which reads the categories, the conflicts
  *                      of interest and the previous rounds' votes again, never removes a file the recheck kept
  * @param abandonedBy   root abandoned the job, failed after "commit" with no Retry possible
  *                      ([[RoundMembershipService.abandon]]): the change left partly applied
  * @param retriesAfterCommit the Retries of the job after "commit": a crash is a last resort for Abandon only once a
  *                      Retry has crashed too ([[RoundMembershipHandler.lastResort]])
  * @param outOfDate     the job ended out of date (the maintainer's decision of 2026-11-30): the round changed since the
  *                      preview, found at "pause" or "commit" before anything was saved; nothing changed, the round
  *                      released as it was, the job Done (no Retry, no half-applied change). What changed, as
  *                      [[SourcePreview.Stale]] keys (never empty)
  * @param unvotedAtCommit the removals with no work recorded at "commit" (the recheck's unvoted ones, which the
  *                      commit matched): a file of these with work under a "remove" window's lock got its first vote
  *                      since, and stays whatever the voted choice (decision Q1). No fallback for a job committed
  *                      without it: R4 is first released in 26.11.18, with this field
  * @param votedAfter    the files [[MembershipCounts.votedAfterCheck]] counts: kept, listed in the job's result
  */
final case class MembershipState(
    phase: String = RoundMembershipHandler.Phase.Uploads,
    cursor: Long = 0L,
    frozen: Seq[Long] = Nil,
    checks: VerifyChecks = VerifyChecks(),
    inBefore: Option[Long] = None,
    before: Option[MembershipBefore] = None,
    recheck: SourcePreview.State = SourcePreview.State(SourcePreview.Phase.Rank),
    committed: Boolean = false,
    sourceVersion: Option[Long] = None,
    counts: MembershipCounts = MembershipCounts(),
    seen: Long = 0L,
    removals: Removals = Removals(),
    abandonedBy: Option[Long] = None,
    retriesAfterCommit: Int = 0,
    outOfDate: Option[Seq[String]] = None,
    unvotedAtCommit: Removals = Removals(),
    votedAfter: Removals = Removals()
)

/** A set of page ids added in ascending order, compactly: each id's difference from the one before, in base 36,
  * separated by commas (some tens of thousands of files take a few hundred KB of the job's JSON `state`, far
  * below `max_allowed_packet`).
  *
  * @param last  the last id added (the next difference's base)
  * @param count how many
  */
final case class Removals(deltas: String = "", last: Long = 0L, count: Long = 0L) {

  /** With `ids` (ascending, each above [[last]]) added. */
  def add(ids: Seq[Long]): Removals =
    if (ids.isEmpty) this
    else {
      require(ids.head > last && ids.zip(ids.tail).forall { case (a, b) => b > a }, "ids not ascending")
      val parts = (last +: ids).zip(ids).map { case (a, b) => JLong.toString(b - a, 36) }
      Removals(if (deltas.isEmpty) parts.mkString(",") else deltas + "," + parts.mkString(","), ids.last,
        count + ids.size)
    }

  /** Every id, ascending. */
  def ids: Seq[Long] =
    if (deltas.isEmpty) Nil
    else deltas.split(',').iterator.map(JLong.parseLong(_, 36)).scanLeft(0L)(_ + _).drop(1).toSeq

  /** Those of `pageIds` in the set. */
  def keep(pageIds: Seq[Long]): Seq[Long] = {
    val set = ids.toSet
    pageIds.filter(set.contains)
  }
}

object Removals {
  implicit val format: OFormat[Removals] = Json.using[Json.WithDefaultValues].format[Removals]
}

object MembershipState {
  implicit val format: OFormat[MembershipState] = Json.using[Json.WithDefaultValues].format[MembershipState]
}

/** Applies a previewed source or filter change to a distributed round (R4 PR A1,
  * docs/plans/2026-11-30-round-membership-apply.md), as a [[Job]] of kind [[RoundMembershipHandler.Kind]] whose
  * subject is the round. It shares the round's dedupe key ([[RoundDistributionHandler.dedupeKey]]) as a rebalance
  * does: it never runs beside a fill, distribute, rebalance or reassign of the round, and its excluders' and later
  * rounds' fills see the round busy. Queued by [[RoundMembershipService.applySourceEdit]].
  *
  * Phases, each step one window in one short transaction, the job's row locked first, then the round(s) by id:
  *  1. "uploads": the first uploads not checked yet of the candidates and the round's own files (a round with an
  *     upload-date rule), looked up in [[prepare]], as the preview did; the round is not paused yet;
  *  2. "pause": the refusals checked again under the round's lock; the round and the previous rounds the proposed
  *     settings read frozen ([[Round.freeze]]: jurors of an open round get the paused page and `round_paused`,
  *     [[Round.pausedCond]]); the invariants' baseline, the `in` count and the settings before;
  *  3. "rank", "members": the preview's own steps run again while frozen ([[RoundSourcePreviewHandler.advance]],
  *     its pass A skipped);
  *  4. "commit": the recheck's fingerprint must match the preview's ([[SourcePreview.matches]]), else the job ends
  *     out of date ([[outOfDate]]), nothing changed; then the filters, the source version (a
  *     list's promoted, any other written; retention deferred to Done), the change log entry
  *     (`round_filters_reapplied`, path `source_edit`, with the counts and the reason), and the first "remove"
  *     window, in one transaction;
  *  5. "remove": a window of the round's rows classified by the saved settings
  *     ([[RoundSourcePreviewHandler.classifyWindow]]); each failing `in` file (not an exception, a conflict of
  *     interest, nor one whose first upload is still unknown) has its `vote` rows locked and its work read again
  *     under the lock: with none it leaves, with some it stays (`voted = keep`) or leaves (`disqualify`); a file
  *     without work at "commit" that has some now (its first vote since, decision Q1) stays either way. Leaving is
  *     [[RoundConflicts.disqualifyLocked]]'s sequence: its votes and open tasks set aside, its row `dq` with code
  *     `source` and detail "job <id>", an event (no row deleted, D16a);
  *  6. "verify": the rows this job disqualified counted, the invariants 1-3 checked, the source's old versions
  *     pruned, the rounds released, and "Distribute new files" queued (a fill pinned to the new version that
  *     distributes after it, ranking with the round's disqualified files skipped).
  *
  * Out of date (the maintainer's decision of 2026-11-30): when "pause" finds the preview out of date
  * ([[SourcePreview.staleness]], votes since the preview included) or "commit" finds the recheck no longer matching
  * it, before either writes anything, the job ends Done with `state.outOfDate` (what changed), not failed: the
  * rounds released as they were, a change log entry (path `source_edit_out_of_date`), no Retry and no half-applied
  * change; the preview page offers "Preview again".
  *
  * The round returns to active or stopped as it was ([[Round.release]]) on success, failure and Cancel; a start or
  * stop made meanwhile wins. Cancel is allowed only before "commit" (decided 2026-11-30: a full undo is planned for
  * later); a committed job can only finish, or be retried from "remove" at its cursor.
  */
@Singleton
class RoundMembershipHandler @Inject() (distribution: RoundDistributionHandler, preview: RoundSourcePreviewHandler)
    extends JobHandler with Logging {

  import RoundMembershipHandler._

  val kind: String = Kind

  override def priority: Boolean = true

  private val prepared = TrieMap.empty[Long, Either[JobError, RoundSourcePreviewHandler.Prepared]]
  private val uploadChunks = TrieMap.empty[Long, RoundDistributionHandler.UploadChunk]

  /** Each job's removal set decoded once (keyed by its count, which only the recheck grows). */
  private val removalSets = TrieMap.empty[Long, (Long, Set[Long])]

  private def removalSet(jobId: Long, removals: Removals): Set[Long] =
    removalSets.get(jobId).filter(_._1 == removals.count).map(_._2).getOrElse {
      val set = removals.ids.toSet
      removalSets.put(jobId, removals.count -> set)
      set
    }

  /** Each job's [[MembershipState.unvotedAtCommit]] decoded once (written once, by "commit"). */
  private val unvotedSets = TrieMap.empty[Long, (Long, Set[Long])]

  private def unvotedSet(jobId: Long, unvoted: Removals): Set[Long] =
    unvotedSets.get(jobId).filter(_._1 == unvoted.count).map(_._2).getOrElse {
      val set = unvoted.ids.toSet
      unvotedSets.put(jobId, unvoted.count -> set)
      set
    }

  override def title(job: Job): JobTitle = JobTitle.OfRound("job.title.round.membership", job.subjectId)

  override def details(job: Job): JsObject = {
    val st = stateOf(job)
    Json.obj("roundId" -> roundIdOf(job), "phase" -> st.phase, "cancellable" -> !st.committed,
      "abandoned" -> st.abandonedBy.isDefined, "outOfDate" -> st.outOfDate.isDefined,
      "left" -> st.counts.left, "unvoted" -> st.counts.unvoted, "voted" -> st.counts.voted,
      "keptVoted" -> st.counts.keptVoted, "votedAfterCheck" -> st.counts.votedAfterCheck,
      "keptUnchecked" -> st.counts.keptUnchecked)
  }

  // ── hooks for tests ────────────────────────────────────────────────────────

  /** Runs in a "remove" step's transaction before the votes' lock: the window's removals. */
  protected def beforeLock(roundId: Long, pageIds: Seq[Long])(implicit session: DBSession): Unit = ()

  /** Runs in a "remove" step's transaction, its votes locked, before its writes: the files that leave. */
  protected def beforeRemove(roundId: Long, pageIds: Seq[Long])(implicit session: DBSession): Unit = ()

  // ── preparing ──────────────────────────────────────────────────────────────

  override def prepare(job: Job): Unit = {
    if (!prepared.contains(job.id)) prepared.put(job.id, build(job))
    val st = stateOf(job)
    if (st.phase == Phase.Uploads) prepared.get(job.id).foreach {
      case Right(p) if p.c.upload.isDefined && !uploadChunks.get(job.id).exists(_.cursor == st.cursor) =>
        uploadChunks.put(job.id, distribution.uploadChunk(p.c, st.cursor, members = Some(p.roundId)))
      case _ => ()
    }
  }

  override def forget(jobId: Long): Unit = {
    prepared.remove(jobId)
    uploadChunks.remove(jobId)
    removalSets.remove(jobId)
    unvotedSets.remove(jobId)
  }

  /** The proposed settings' contexts, as the preview built them: the stored round with the preview's filters (after
    * "commit", the stored round's own: the same), the preview's rated previous rounds' rules and rejected-by mode,
    * a list's version (the preview's proposed one, promoted at "commit": the same id).
    */
  private def build(job: Job): Either[JobError, RoundSourcePreviewHandler.Prepared] = {
    val roundId = roundIdOf(job)
    val st = stateOf(job)
    // the round, the preview and its version in one read, closed before `prepare` (which may read Commons)
    PoolTxRunner.read { implicit s =>
      (Round.findById(roundId), JobJdbc.findById(previewIdOf(job))) match {
        case (Some(stored), Some(pv)) =>
          // a list's version, or a Commons category's (R6b): the preview's proposed one, the same id once promoted
          val listSource =
            if (!SourcePreview.sourceModeOf(pv).exists(RoundSourceSnapshot.Checked)) None
            else if (st.committed) st.sourceVersion
            else RoundSourceSnapshot.proposedOf(pv.id)
          Some((stored, pv, listSource))
        case _ => None
      }
    } match {
      case Some((stored, pv, listSource)) =>
        try Right(preview.prepare(stored, SourcePreview.proposedOf(pv, stored),
            Some(RoundDistributionHandler.jobAverageRules(pv)), Some(RoundDistributionHandler.jobRejectedMode(pv)),
            listSource))
        catch {
          case refused: RoundDistributionHandler.ExcludeRoundsRefused =>
            logger.warn(s"Job ${job.id} ($Kind): round $roundId refused: ${refused.text}")
            Left(JobError(refused.refusal.key, refused.refusal.args))
        }
      case _ => Left(JobError(MissingKey, Seq(roundId.toString)))
    }
  }

  // ── steps ──────────────────────────────────────────────────────────────────

  def step(job: Job, ctx: StepContext): StepResult = {
    implicit val session: DBSession = ctx.session
    val st = stateOf(job)
    prepared.get(job.id) match {
      // prepared for no run of ours (forgotten meanwhile): the next turn prepares it
      case None              => continue(st)
      case Some(Left(error)) => failed(job, st, error)
      case Some(Right(p))    =>
        st.phase match {
          case Phase.Uploads              => uploads(job, st, p)
          case Phase.Pause                => pause(job, ctx, st, p)
          case Phase.Rank | Phase.Members => recheck(job, ctx, st, p)
          case Phase.Commit               => commit(job, ctx, st, p)
          case Phase.Remove               => lockRounds(st.frozen :+ p.roundId); remove(job, ctx, st, p)
          case Phase.Verify               => verify(job, ctx, st, p)
          case other                      => throw new IllegalStateException(s"Job ${job.id}: unknown phase $other")
        }
    }
  }

  /** "uploads": a chunk of first uploads looked up by [[prepare]], recorded as the fill records them; then "pause". */
  private def uploads(job: Job, st: MembershipState, p: RoundSourcePreviewHandler.Prepared)(implicit
      session: DBSession): StepResult = {
    def next = continue(st.copy(phase = Phase.Pause, cursor = 0L))
    if (p.c.upload.isEmpty) next
    else uploadChunks.get(job.id).filter(_.cursor == st.cursor) match {
      case None                             => continue(st)
      case Some(chunk) if chunk.ids.isEmpty => next
      // Commons answered none of the chunk's requests: failed at this cursor (Retry looks them up again)
      case Some(chunk) if chunk.uploads.allFailed =>
        failed(job, st, JobError(FirstUploadBackfillHandler.FailedKey, Nil, chunk.uploads.reference))
      case Some(chunk) =>
        distribution.writeUploads(p.roundId, chunk, p.c)
        continue(st.copy(cursor = chunk.ids.max))
    }
  }

  /** "pause": the refusals checked again under the locks, the rounds frozen, the baselines. */
  private def pause(job: Job, ctx: StepContext, st: MembershipState, p: RoundSourcePreviewHandler.Prepared)(implicit
      session: DBSession): StepResult = {
    val roundId = p.roundId
    val ids = (p.c.prevRounds.flatMap(_.id) :+ roundId).distinct.sorted
    lockRounds(st.frozen ++ ids)
    val round = Round.findById(roundId) match {
      case Some(round) => round
      case None        => return failed(job, st, JobError(MissingKey, Seq(roundId.toString)))
    }
    val pv = JobJdbc.findById(previewIdOf(job)) match {
      case Some(pv) => pv
      case None     => return failed(job, st, JobError(PreviewKey))
    }
    refusal(round, pv, SourcePreview.proposedOf(pv, round), stale = true, self = Some(job.id)) match {
      // the round changed since the preview (nothing frozen yet, nothing saved): out of date, not a failure
      case Some(error) if error.key == StaleKey =>
        return endOutOfDate(job, ctx, st, round, pv, SourcePreview.staleness(pv, round))
      case Some(error) => return failed(job, st, error)
      case None        =>
    }
    val frozen = if (st.frozen.nonEmpty) st.frozen else { Round.freeze(ids); ids }
    ctx.afterCommit(RoundImageCounts.invalidate(roundId))
    val currentSource = DistributionSource.currentSource(roundId)
    val before = st.before.getOrElse(MembershipBefore(SourcePreview.filtersJson(round), round.excludeCoi,
      currentSource.map(_._1), currentSource.map(_._2).orElse(RoundSourceSnapshot.legacyMode(round))))
    continue(st.copy(phase = Phase.Rank, cursor = 0L, frozen = frozen,
      checks = RoundRebalanceHandler.baseline(roundId, st.checks), inBefore = Some(RoundImageJdbc.countIn(roundId)),
      before = Some(before), recheck = SourcePreview.State(SourcePreview.Phase.Rank), removals = Removals()))
  }

  /** "rank", "members": the preview's steps again, the round frozen; its pass A skipped. Then "commit". A top N with
    * an upload-date rule whose cut its lookup made one the round form refuses (no file ranked, fewer than N, inside a
    * tie: [[RoundSourcePreviewHandler.cutRefusal]]): out of date ([[SourcePreview.Stale.Cut]]), nothing saved; a new
    * preview says why.
    */
  private def recheck(job: Job, ctx: StepContext, st: MembershipState, p: RoundSourcePreviewHandler.Prepared)(implicit
      session: DBSession): StepResult = {
    if (st.recheck.phase == SourcePreview.Phase.Rank && preview.cutRefusal(p).isDefined) {
      val round = Round.findById(p.roundId) match {
        case Some(round) => round
        case None        => return failed(job, st, JobError(MissingKey, Seq(p.roundId.toString)))
      }
      val pv = JobJdbc.findById(previewIdOf(job)) match {
        case Some(pv) => pv
        case None     => return failed(job, st, JobError(PreviewKey))
      }
      return endOutOfDate(job, ctx, st, round, pv, Seq(SourcePreview.Stale.Cut))
    }
    // the window's removals (its `unvoted` and `voted` files), every one: kept for "remove"
    val failing = Buffer.empty[Long]
    val next = preview.advance(p, st.recheck, collect = Some(failing))
    val removals = st.removals.add(failing.toSeq.sorted)
    next.phase match {
      case SourcePreview.Phase.Added =>
        continue(st.copy(phase = Phase.Members, recheck = next.copy(phase = Phase.Members, cursor = 0L)))
      case SourcePreview.Phase.Done =>
        continue(st.copy(phase = Phase.Commit, recheck = next, seen = next.seen, removals = removals))
      case other => continue(st.copy(phase = other, recheck = next, seen = next.seen, removals = removals))
    }
  }

  /** "commit": the recheck against the preview, then the change saved and the first "remove" window, in one
    * transaction. Lock order: `job`, the round(s) by id, `round_source`, `contest_change`, then the window's
    * (`images` shared, `vote`, `criteria_rate`, `vote_aside`, `round_image`, `round_image_event`).
    */
  private def commit(job: Job, ctx: StepContext, st: MembershipState, p: RoundSourcePreviewHandler.Prepared)(implicit
      session: DBSession): StepResult = {
    val roundId = p.roundId
    lockRounds(st.frozen :+ roundId)
    val round = Round.findById(roundId) match {
      case Some(round) => round
      case None        => return failed(job, st, JobError(MissingKey, Seq(roundId.toString)))
    }
    // finalized, cancelled or its contest retired since "pause" (the round's lock held now): nothing changed
    if (!editable(round)) return failed(job, st, JobError(NotEditableKey, Seq(round.number.toString)))
    val pv = JobJdbc.findById(previewIdOf(job)) match {
      case Some(pv) => pv
      case None     => return failed(job, st, JobError(PreviewKey))
    }
    val pvState = SourcePreview.stateOf(pv)
    val now = SourcePreview.Fingerprint(roundId, Some(pv.id), DistributionSource.currentSource(roundId).map(_._1),
      p.c.listSource, SourcePreview.settingsHashOf(round), SourcePreview.proposedHashOf(pv).getOrElse(""),
      st.recheck.diff.digests)
    // checked before this step writes anything: out of date, not a failure (nothing saved, the round released). While
    // the job holds the round frozen no juror's vote is written: a vote reads the round's gate under a share lock in
    // its own transaction ([[Round.voteGate]], #272), so "pause"'s freeze waits for the votes in flight and later ones
    // see the round paused. The removals' work is read again here, on every commit, as a safety net (a vote written
    // by another path). A vote can land on a removal only while the round is open again after a failure, before a
    // Retry: a "remove" window counts it as voted after the check (§3) and keeps the file, whatever the voted choice
    // (decision Q1), by the removals without work now ([[MembershipState.unvotedAtCommit]])
    val (sinceRecheck, unvotedNow) = changedSinceRecheck(roundId, st, p.stored.hasCriteria)
    val votedSince = sinceRecheck.contains(SourcePreview.Stale.Votes) ||
      VoteJdbc.workRecorded(roundId, pvState.diff.unvotedRemovalIds, p.stored.hasCriteria).nonEmpty
    if (votedSince || sinceRecheck.isDefined || !pvState.fingerprint.exists(SourcePreview.matches(_, now))) {
      val changed = pvState.fingerprint.fold(Seq.empty[String])(SourcePreview.changes(_, now)) ++
        Option.when(votedSince)(SourcePreview.Stale.Votes) ++ sinceRecheck
      return endOutOfDate(job, ctx, st, round, pv, changed)
    }
    val proposed = SourcePreview.proposedOf(pv, round)
    val by = job.createdBy.getOrElse(throw new IllegalStateException(s"Job ${job.id}: no account"))
    val mode = SourcePreview.sourceModeOf(pv).getOrElse("all")
    val inBefore: Long = st.inBefore.getOrElse(0L)
    val counts: JsObject = JsObject(Seq(
      "before" -> JsNumber(inBefore),
      "unvoted" -> JsNumber(st.recheck.diff.count(SourcePreview.Category.Unvoted)),
      "voted" -> JsNumber(st.recheck.diff.count(SourcePreview.Category.Voted)),
      // the files outside the new upload dates (design D, step 5, part 3), without and with votes
      "outside" -> JsNumber(st.recheck.diff.count(SourcePreview.Category.Outside)),
      "outsideVoted" -> JsNumber(st.recheck.diff.count(SourcePreview.Category.OutsideVoted)),
      // the files kept because their first upload is still not checked after the lookup (the maintainer's decision of
      // 2026-12-09: kept), on record with the change
      "keptUnchecked" -> JsNumber(st.recheck.diff.count(SourcePreview.Category.Unchecked)),
      "votedChoice" -> JsString(votedOf(job)),
      "addedPreviewed" -> JsNumber(pvState.diff.count(SourcePreview.Category.Added)),
      "votedCast" -> JsNumber(st.recheck.votedCast)))
    val extra: JsObject = JsObject(Seq("job" -> JsNumber(job.id), "preview" -> JsNumber(pv.id), "counts" -> counts))
    RoundChanges.logged(roundId, Some(by), ContestChangeJdbc.RoundFiltersReapplied, RoundChanges.Path.SourceEdit,
      extra = extra, comment = Some(reasonOf(job))) {
      Round.updateFilters(roundId, proposed)
      Round.writeExcludeCoi(roundId, proposed.excludeCoi)
      // "Also add these files to the contest's files" (V123) as the apply form posted it; absent: kept
      alsoToContestOf(job).foreach(Round.setAlsoToContest(roundId, _))
      // the source: a list's proposed version promoted, a Commons category's too (R6b: its files as the preview
      // listed them, never listed again), any other written; the old versions kept until Done
      if (RoundSourceSnapshot.Checked(mode)) {
        val version = RoundSourceSnapshot.proposedOf(pv.id)
          .getOrElse(throw new IllegalStateException(s"Job ${job.id}: preview ${pv.id}'s list is gone"))
        RoundSourceSnapshot.promote(pv.id)
        // the shared rows its fills need that the preview kept in its version only (files of unknown first upload)
        RoundSourceSnapshot.insertSharedRows(version)
      } else RoundSourceSnapshot.write(roundId, round.contestId, by, mode, None, retain = false)
    }
    val version = DistributionSource.currentSource(roundId).map(_._1)
    logger.info(s"Round $roundId: source edit job ${job.id} saved the change of preview ${pv.id} by user $by " +
      s"(source version ${version.getOrElse("-")})")
    remove(job, ctx,
      st.copy(phase = Phase.Remove, cursor = 0L, committed = true, sourceVersion = version,
        unvotedAtCommit = Removals().add(unvotedNow)),
      p)
  }

  /** Whether the recheck's removals' work changed since it read them, and how: the removals (every one, its unvoted
    * and voted files, the filters' and the upload dates') without work now, as a digest, against its unvoted removals'
    * digest. Fewer without work: a file
    * it removes as unvoted got a vote ([[SourcePreview.Stale.Votes]]); more: a voted removal lost its work (a vote
    * cleared or moved), said neutrally ([[SourcePreview.Stale.Files]]); as many but other files: votes. None: as
    * read. In windows of the removals, under the caller's locks. With the removals without work now, ascending.
    */
  private def changedSinceRecheck(roundId: Long, st: MembershipState, criteria: Boolean)(implicit
      session: DBSession): (Option[String], Seq[Long]) = {
    val removals = st.removals.ids
    val worked =
      removals.grouped(SourcePreview.MembersWindow).flatMap(VoteJdbc.workRecorded(roundId, _, criteria)).toSet
    val unvoted = removals.filterNot(worked)
    val now = SourcePreview.Digest.of(unvoted)
    val then = st.recheck.diff.unvotedRemovalDigest
    val changed =
      if (now == then) None
      else if (now.count > then.count) Some(SourcePreview.Stale.Files)
      else Some(SourcePreview.Stale.Votes)
    (changed, unvoted)
  }

  /** "remove": one window of the round's rows by the saved settings; its failing files leave or stay. */
  private def remove(job: Job, ctx: StepContext, st: MembershipState, p: RoundSourcePreviewHandler.Prepared)(implicit
      session: DBSession): StepResult = {
    val roundId = p.roundId
    val rows = RoundImageJdbc.previewWindow(roundId, st.cursor, math.min(SourcePreview.MembersWindow, p.c.windowSize))
    if (rows.isEmpty) continue(st.copy(phase = Phase.Verify))
    else {
      // its failing files and those kept as not checked: which of them are outside the new dates is the recheck's
      // (its counts), not needed here
      val cl = preview.classifyWindow(p, st.recheck.ranked, st.recheck.rankedNoCoi, rows, st.cursor,
        st.recheck.rankedUnknownPass, withOutside = false)
      // only the recheck's removals: what the admin previewed and the commit matched, whatever is read again now
      val set = removalSet(job.id, st.removals)
      val failing = cl.failing.filter(set.contains)
      val criteria = p.stored.hasCriteria
      beforeLock(roundId, failing)
      // the files in share mode, then their vote rows for update, by page and id (round → images → vote): a vote
      // landing now waits for this step; its work is read again under the lock
      val votes =
        if (failing.isEmpty) Map.empty[Long, Int]
        else {
          sql"SELECT page_id FROM images WHERE page_id IN ($failing) ORDER BY page_id LOCK IN SHARE MODE"
            .map(_.long(1)).list()
          sql"SELECT page_id, id FROM vote WHERE round_id = $roundId AND page_id IN ($failing) ORDER BY page_id, id FOR UPDATE"
            .map(rs => rs.long(1)).list().groupMapReduce(identity)(_ => 1)(_ + _)
        }
      val worked = VoteJdbc.workRecorded(roundId, failing, criteria)
      val disqualifyVoted = votedOf(job) == Voted.Disqualify
      // first voted since the commit's recheck (decision Q1): it stays, whatever the voted choice. No fallback for a
      // job committed without `unvotedAtCommit`: R4 is first released in 26.11.18, with it
      val unvotedThen = unvotedSet(job.id, st.unvotedAtCommit)
      val votedAfter = failing.filter(f => worked(f) && unvotedThen(f)).toSet
      val leave = failing.filter(f => !worked(f) || (disqualifyVoted && !votedAfter.contains(f)))
      beforeRemove(roundId, leave)
      if (leave.nonEmpty) {
        // their statuses before the move (`in`), for the events; then votes aside, rows `dq`, events, last
        val prior = RoundImageJdbc.statuses(roundId, leave)
        ImageJdbc.moveVotesAsideInRound(roundId, leave)
        RoundImageJdbc.disqualify(roundId, leave.map(_ -> detailOf(job)).toMap, RoundImageJdbc.DqCode.Source,
          job.createdBy, prior)
        ctx.afterCommit(RoundImageCounts.invalidate(roundId))
      }
      val c = st.counts
      continue(st.copy(cursor = rows.map(_.pageId).max, seen = st.seen + rows.size,
        votedAfter = st.votedAfter.add(votedAfter.toSeq.sorted.filter(_ > st.votedAfter.last)),
        counts = c.copy(
          unvoted = c.unvoted + leave.count(!worked(_)),
          voted = c.voted + leave.count(worked),
          keptVoted = c.keptVoted + failing.count(f => worked(f) && !disqualifyVoted && !votedAfter.contains(f)),
          votedAfterCheck = c.votedAfterCheck + votedAfter.size,
          keptUnchecked = c.keptUnchecked + cl.unchecked.size,
          votesAside = c.votesAside + leave.map(votes.getOrElse(_, 0)).sum)))
    }
  }

  /** "verify": the rows this job disqualified, the invariants; then the old source versions pruned, the rounds
    * released, and "Distribute new files" queued.
    */
  private def verify(job: Job, ctx: StepContext, st: MembershipState, p: RoundSourcePreviewHandler.Prepared)(implicit
      session: DBSession): StepResult = {
    val roundId = p.roundId
    lockRounds(st.frozen :+ roundId)
    val round = Round.findById(roundId) match {
      case Some(round) => round
      case None        => return failed(job, st, JobError(MissingKey, Seq(roundId.toString)))
    }
    val own = sql"""SELECT COUNT(*) FROM round_image WHERE round_id = $roundId
                    AND dq_code = ${RoundImageJdbc.DqCode.Source} AND dq_detail = ${detailOf(job)}"""
      .map(_.long(1)).single().getOrElse(0L)
    if (own != st.counts.left)
      return failed(job, st, JobError(VerifyKey, Seq(round.number.toString, own.toString, st.counts.left.toString)))
    RoundRebalanceHandler.invariantsFailure(round, st.checks) match {
      case Some(error) => return failed(job, st, error)
      case None        =>
    }
    RoundSourceSnapshot.retain(roundId)
    Round.release(st.frozen, close = false)
    ctx.afterCommit(RoundImageCounts.invalidate(roundId))
    // "Distribute new files" when the preview added files or left some out as not checked yet (the lookup may
    // have taken them since): its jurors were checked when the job was queued; or when the change turned "Also add these
    // files to the contest's files" on (V123): its search links the round's files already in it (Q7b)
    val pv = JobJdbc.findById(previewIdOf(job)).map(SourcePreview.stateOf)
    val adds = pv.exists(s => s.diff.count(SourcePreview.Category.Added) > 0 || s.unchecked > 0) ||
      (alsoToContestTurnedOn(job) && round.alsoToContest)
    val followUp = Option.when(adds)(distribution.sourceEditFollowUp(round, job.createdBy))
    logger.info(s"Round $roundId: source edit job ${job.id} done: before ${st.inBefore.getOrElse(0L)}, left " +
      s"${st.counts.left} (${st.counts.unvoted} unvoted, ${st.counts.voted} voted), kept ${st.counts.keptVoted} voted and " +
      s"${st.counts.keptUnchecked} not checked, ${st.counts.votedAfterCheck} voted after the check" +
      (if (followUp.isDefined) "; distributing new files next" else ""))
    val done = st.copy(phase = Phase.Done, frozen = Nil, recheck = st.recheck.withoutRankings,
      removals = Removals(count = st.removals.count),
      unvotedAtCommit = Removals(count = st.unvotedAtCommit.count))
    StepResult.Done(Json.toJsObject(done), progress(done), followUp.map(_._1),
      onFollowUpQueued = (_, s) => followUp.foreach(f => Round.freeze(f._2)(s)))
  }

  /** Ends the job out of date (the maintainer's decision of 2026-11-30), from "pause" or "commit" before either wrote
    * anything: the rounds it froze released as they were, a change log entry (path `source_edit_out_of_date`, the
    * job, the preview and what changed, the admin's reason as its comment), and Done with `state.outOfDate` (what
    * changed, [[SourcePreview.Stale]] keys; the files', when nothing else is known), no follow-up. The caller holds
    * the round's lock.
    */
  private def endOutOfDate(job: Job, ctx: StepContext, st: MembershipState, round: Round, pv: Job, changed: Seq[String])(
      implicit session: DBSession): StepResult = {
    val roundId = round.getId
    val reasons = Some(SourcePreview.Stale.All.filter(changed.contains)).filter(_.nonEmpty)
      .getOrElse(Seq(SourcePreview.Stale.Files))
    lockRounds(st.frozen :+ roundId)
    Round.release(st.frozen, close = false)
    if (st.frozen.nonEmpty) ctx.afterCommit(RoundImageCounts.invalidate(roundId))
    val extra = Json.obj("job" -> job.id, "preview" -> pv.id, "outOfDate" -> reasons)
    RoundChanges.logged(roundId, job.createdBy, ContestChangeJdbc.RoundFiltersReapplied,
      RoundChanges.Path.SourceEditOutOfDate,
      extra = extra, comment = Some(reasonOf(job)).filter(_.nonEmpty))(())
    logger.info(s"Round $roundId: source edit job ${job.id} ended out of date (preview ${pv.id}: " +
      s"${reasons.map(_.stripPrefix("round.source.preview.stale.")).mkString(", ")}); nothing changed")
    val ended = st.copy(phase = Phase.Done, frozen = Nil, outOfDate = Some(reasons),
      recheck = st.recheck.withoutRankings,
      removals = Removals(count = st.removals.count))
    StepResult.Done(Json.toJsObject(ended), progress(ended))
  }

  // ── refusals, failure, cancel, retry ──────────────────────────────────────

  override def onFailed(job: Job, ctx: StepContext): JsObject = end(job, ctx, cancelled = false)

  /** Before "commit" the round is released as it was; after it, refused: the change is saved and can only finish. */
  override def onCancelled(job: Job, ctx: StepContext): JsObject = {
    if (stateOf(job).committed) throw JobScheduler.CancelRefusal(CommittedKey)
    end(job, ctx, cancelled = true)
  }

  /** Releases what the job holds frozen: the round back to active or stopped as it was. */
  private def end(job: Job, ctx: StepContext, cancelled: Boolean): JsObject = {
    implicit val session: DBSession = ctx.session
    val st = stateOf(job)
    val roundId = roundIdOf(job)
    lockRounds(st.frozen :+ roundId)
    Round.release(st.frozen, close = false)
    if (st.frozen.nonEmpty) ctx.afterCommit(RoundImageCounts.invalidate(roundId))
    // a Cancel (before "commit") ends the job: its removal list goes, as at Done (a failure keeps it for Retry)
    Json.toJsObject(st.copy(frozen = Nil, removals = if (cancelled) Removals(count = st.removals.count) else st.removals))
  }

  /** Before "commit": from "pause" with a full recheck (the "uploads" phase resumed at its cursor if it failed
    * there), refused once a newer preview of the round exists or the round can't be edited. After it: from
    * "remove" at its cursor, the round and its previous rounds frozen again.
    */
  override def onRetry(job: Job, ctx: StepContext): JsObject = {
    implicit val session: DBSession = ctx.session
    forget(job.id)
    val st = stateOf(job)
    val roundId = roundIdOf(job)
    val round = Round.findById(roundId).getOrElse(throw JobScheduler.RetryRefusal(MissingKey, Seq(roundId.toString)))
    val ids = (round.previousIds :+ roundId).distinct.sorted
    lockRounds(st.frozen ++ ids)
    Round.release(st.frozen, close = false) // nothing, normally: a failure released them
    if (!st.committed) {
      if (SourcePreview.latestPreview(roundId).exists(_.id > previewIdOf(job)))
        throw JobScheduler.RetryRefusal(SupersededKey)
      if (!editable(round)) throw JobScheduler.RetryRefusal(NotEditableKey, Seq(round.number.toString))
      Json.toJsObject(st.copy(phase = if (st.phase == Phase.Uploads) Phase.Uploads else Phase.Pause, frozen = Nil,
        recheck = SourcePreview.State(SourcePreview.Phase.Rank)))
    } else {
      // the change as saved, still: the round editable, its source the version this job wrote, its settings the
      // preview's (a failed job frees the round's key: a new apply or a fill may have run meanwhile)
      if (!retryPossible(job, round)) throw JobScheduler.RetryRefusal(ChangedKey, Seq(round.number.toString))
      Round.freeze(ids)
      Json.toJsObject(st.copy(phase = Phase.Remove, frozen = ids, retriesAfterCommit = st.retriesAfterCommit + 1))
    }
  }

  private def lockRounds(ids: Seq[Long])(implicit session: DBSession): Unit = Round.lock(ids.distinct.sorted)

  private def failed(job: Job, st: MembershipState, error: JobError): StepResult = {
    logger.warn(s"Job ${job.id} ($Kind): round ${roundIdOf(job)} refused: ${error.describe}")
    StepResult.Failed(error, Json.toJsObject(st), progress(st))
  }

  private def continue(st: MembershipState) = StepResult.Continue(Json.toJsObject(st), progress(st))

  private def progress(st: MembershipState) = Progress(done = Some(st.seen), unit = Some("images"))
}

object RoundMembershipHandler {

  val Kind = RoundJobKinds.Membership

  object Phase {
    val Uploads = "uploads"
    val Pause = "pause"
    val Rank = SourcePreview.Phase.Rank
    val Members = SourcePreview.Phase.Members
    val Commit = "commit"
    val Remove = "remove"
    val Verify = "verify"
    val Done = "done"
  }

  /** `params.action`: a source edit (A1); `disqualify` and `requalify` come with PR B. */
  object Action {
    val SourceEdit = "source_edit"
  }

  /** `params.voted`: what happens to the voted files that leave (required when the preview has some). */
  object Voted {
    val Keep = "keep"
    val Disqualify = "disqualify"
    val All: Seq[String] = Seq(Keep, Disqualify)
  }

  // refusals: the service's, and the job's as it runs (JobError.RefusalKeys: shown as stored)
  val ReasonKey = "round.membership.refused.reason"
  val VotedChoiceKey = "round.membership.refused.voted"
  val PreviewKey = "round.membership.refused.preview"
  val NotEditableKey = "round.membership.refused.not.editable"
  val BusyKey = "round.membership.refused.busy"

  /** A round that takes this round's files or leaves them out has a job running: its number, or with
    * [[NamedSuffix]] its name, quoted as views.RoundLabel quotes it ([[roundRefusal]]).
    */
  val LinkedBusyKey = "round.membership.refused.linked.running"
  val JuryKey = "round.membership.refused.jury"

  /** The preview no longer authorizes the change (out of date, or a vote since on a file it removes): the service's
    * refusal; the job ends out of date instead ([[outOfDate]]).
    */
  val StaleKey = "round.source.apply.stale"

  /** A newer preview of the round exists: a Retry refused. */
  val SupersededKey = "round.membership.retry.superseded"

  /** A Cancel refused: the change is saved and can only finish. */
  val CommittedKey = "round.membership.cancel.committed"

  /** A Retry after "commit" refused: the round's source, settings or state changed since the change was saved. */
  val ChangedKey = "round.membership.retry.changed"
  // root's Abandon of a job failed after "commit" ([[RoundMembershipService.abandon]])
  val AbandonRootKey = "round.membership.abandon.root"
  val AbandonNotKey = "round.membership.abandon.not.failed"
  val AbandonRetryKey = "round.membership.abandon.retry.possible"
  val AbandonedKey = "round.membership.abandoned"

  /** The round's latest source edit failed after saving the change: other changes of its files wait for its Retry. */
  val HalfAppliedKey = "round.membership.half.applied"

  /** A round this round leaves out has a job running: as [[LinkedBusyKey]]. */
  val ExcludedBusyKey = "round.membership.refused.excluded.running"

  /** A refusal's key for a named round, its argument the name: stored by a job without the reader's language, so
    * the quotes are in the message, not in the argument.
    */
  val NamedSuffix = ".named"

  /** [[LinkedBusyKey]] and [[ExcludedBusyKey]] as jobs stored them before 2026-12-02, with the round's number and
    * Round.description: still shown as stored.
    */
  val LegacyBusyKeys: Set[String] = Set("round.membership.refused.linked.busy", "round.membership.refused.excluded.busy")
  val MissingKey = "job.error.membership.missing"
  val VerifyKey = "job.error.membership.verify"

  val RefusalKeys: Set[String] =
    Set(PreviewKey, NotEditableKey, BusyKey, LinkedBusyKey, ExcludedBusyKey, JuryKey, StaleKey) ++
      Seq(LinkedBusyKey, ExcludedBusyKey).map(_ + NamedSuffix) ++ LegacyBusyKeys

  /** `key`'s refusal naming round `r`: by its name ([[NamedSuffix]]), else by its number (views.RoundLabel's rule). */
  def roundRefusal(key: String, r: Round): JobError =
    r.name.map(_.trim).filter(_.nonEmpty).fold(JobError(key, Seq(r.number.toString)))(n =>
      JobError(key + NamedSuffix, Seq(n)))

  /** The reason's length, trimmed. */
  val ReasonMaxLength = 255

  def roundIdOf(job: Job): Long =
    (job.params \ "roundId").asOpt[Long].orElse(job.subjectId).getOrElse(
      throw new IllegalStateException(s"Job ${job.id}: no round"))

  def previewIdOf(job: Job): Long =
    (job.params \ "previewJobId").asOpt[Long].getOrElse(throw new IllegalStateException(s"Job ${job.id}: no preview"))

  def votedOf(job: Job): String = (job.params \ "voted").asOpt[String].getOrElse(Voted.Keep)

  def reasonOf(job: Job): String = (job.params \ "reason").asOpt[String].getOrElse("")

  /** `params.alsoToContest` (V123, the workflow review's Q7a): the round's "Also add these files to the contest's files"
    * as the apply form posted it, saved with the change by "commit"; absent (an older job, a client without the box):
    * kept. `params.alsoToContestOn`: it was off and is turned on, so "verify" queues the follow-up's search, which links
    * the round's files already in it (Q7b), also when the change adds no file.
    */
  val AlsoToContestParam = "alsoToContest"
  val AlsoToContestOnParam = "alsoToContestOn"

  def alsoToContestOf(job: Job): Option[Boolean] = (job.params \ AlsoToContestParam).asOpt[Boolean]

  def alsoToContestTurnedOn(job: Job): Boolean = (job.params \ AlsoToContestOnParam).asOpt[Boolean].contains(true)

  /** `dq_detail` of the files the job disqualified. */
  def detailOf(job: Job): String = s"job ${job.id}"

  def stateOf(job: Job): MembershipState = job.state.validate[MembershipState].getOrElse(MembershipState())

  /** What changed since the preview when the source edit `job` ended out of date ([[MembershipState.outOfDate]]):
    * Done, nothing changed, no Retry; the preview page offers "Preview again". None for any other job.
    */
  def outOfDate(job: Job): Option[Seq[String]] =
    Option.when(job.kind == Kind && job.isDone)(stateOf(job).outOfDate).flatten

  /** Whether the job's status may offer Cancel: not once it saved the change (the Rounds page's, and the status
    * JSON's `details.cancellable`); any other kind's job: yes.
    */
  def cancellable(job: Job): Boolean = job.kind != Kind || !stateOf(job).committed

  /** Whether root may be offered Abandon for the job: a source edit failed after "commit" (the POST checks that no
    * Retry is possible). From the job's own row: no query.
    */
  def abandonOffered(job: Job): Boolean = job.kind == Kind && job.isFailed && stateOf(job).committed

  /** Whether a job failed after "commit" can be retried: the change as saved, still (the round editable, its source
    * the version the job wrote, its settings the preview's): a failed job frees the round's key, so a new apply or a
    * fill may have run meanwhile. Plain reads under the caller's locks. Else root may abandon it
    * ([[RoundMembershipService.abandon]]).
    */
  def retryPossible(job: Job, round: Round)(implicit session: DBSession): Boolean = {
    val st = stateOf(job)
    editable(round) && DistributionSource.currentSource(round.getId).map(_._1) == st.sourceVersion &&
      JobJdbc.findById(previewIdOf(job)).flatMap(SourcePreview.proposedHashOf).contains(
        SourcePreview.settingsHashOf(round))
  }

  /** Whether root may abandon the failed job whatever a Retry would find (the last resort of the maintainer's
    * decision of 2026-11-30): its failure would repeat. It failed in its final check ("verify": its own rows'
    * count, or the invariants), it was given up after its attempts ([[JobError.AttemptsKey]]), or a step crashed
    * ([[JobError.CrashedKey]]) again after a Retry following "commit" (a single crash, a one-off database or
    * Commons error, is usually finished by a Retry, and the files an Abandon leaves out come back only on request).
    */
  def lastResort(job: Job): Boolean = {
    val st = stateOf(job)
    // by the failure's key, never by the phase it stopped in: a first crash in "verify" is a crash, not a failed
    // final check (as the quorum job's `verifyFailed`, review of #261)
    job.failure.exists { f =>
      Set(VerifyKey, RoundRebalanceHandler.InvariantsKey, RoundRebalanceHandler.InvariantsCountKey, JobError.AttemptsKey)
        .contains(f.key) || (f.key == JobError.CrashedKey && st.retriesAfterCommit >= 1)
    }
  }

  /** The round's newest source edit that failed after saving the change ("half applied"), also when a newer job of
    * its kind exists (one that failed or was cancelled before its commit must not hide it, as
    * [[RoundJobGate.quorumHalfApplied]] reads quorum jobs; review of #261): until its Retry finishes it, a new
    * preview, apply or "Distribute new files" of the round is refused ([[HalfAppliedKey]]).
    */
  def halfApplied(roundId: Long)(implicit session: DBSession): Option[Job] =
    JobJdbc.failedOfSubject(Kind, RoundDistributionHandler.SubjectType, roundId).find(j => stateOf(j).committed)

  /** [[halfApplied]] as a distribution's refusal (the round form and the preview's POST show its key). */
  def requireNotHalfApplied(round: Round)(implicit session: DBSession): Unit =
    halfApplied(round.getId).foreach { j =>
      throw RoundDistributionHandler.ExcludeRoundsRefused(
        RoundDistributionHandler.ExcludeRoundsRefusal(HalfAppliedKey, Seq(round.number.toString)),
        s"round ${round.getId}: source edit job ${j.id} failed after saving its change, retry it first")
    }

  /** Distributed (active or paused, not being created), not finalized nor cancelled, its contest not retired. */
  def editable(round: Round)(implicit session: DBSession): Boolean =
    SourcePreview.editable(round) && !RoundRebalanceHandler.contestRetired(round.contestId)

  /** Why the change of the preview `pv` (the round `proposed` as it proposes it) can't be applied to `round` now, if it
    * can't, in this order: not a done preview of the round in its contest; the round not editable; a newer preview,
    * or (`stale`) one out of date ([[SourcePreview.staleness]]); a job of the round's key active; a round taking
    * its files or leaving them out with one; a round it leaves out (now or as proposed) being distributed
    * ([[RoundDistributionHandler.distributingNow]], as `excludedRoundsError` checks); a previous round of the proposed settings with a juror's add or a
    * source edit active. Plain reads under the caller's locks. `self`: the job checking (its own key is no refusal).
    */
  def refusal(round: Round, pv: Job, proposed: Round, stale: Boolean, self: Option[Long] = None)(implicit
      session: DBSession): Option[JobError] = {
    val roundId = round.getId
    val n = round.number.toString
    lazy val rounds = Round.findByContest(round.contestId)
    lazy val linked = (RoundLineage.links(round, rounds).next ++ RoundLineage.excluders(round, rounds))
      .distinctBy(_.getId).sortBy(_.getId)
    if (pv.kind != SourcePreview.Kind || !pv.subjectId.contains(roundId) || !pv.contestId.contains(round.contestId) ||
        pv.status != JobStatus.Done)
      Some(JobError(PreviewKey))
    else if (!editable(round)) Some(JobError(NotEditableKey, Seq(n)))
    else if (stale && SourcePreview.staleness(pv, round).nonEmpty) Some(JobError(StaleKey))
    else if (JobJdbc.activeByDedupeKey(RoundDistributionHandler.dedupeKey(roundId)).exists(j => !self.contains(j.id)))
      Some(JobError(BusyKey, Seq(n)))
    else linked.find(r => JobJdbc.activeByDedupeKey(RoundDistributionHandler.dedupeKey(r.getId)).isDefined)
      .map(roundRefusal(LinkedBusyKey, _))
      // the rounds it leaves out, now and as proposed: their files coming or going while the recheck reads them
      .orElse(rounds.filter(r => (round.excludeRounds ++ proposed.excludeRounds).contains(r.getId)).sortBy(_.getId)
        .find(RoundDistributionHandler.distributingNow).map(roundRefusal(ExcludedBusyKey, _)))
      .orElse(
        try { RoundDistributionHandler.requireNoPreviousRebalance(proposed); None }
        catch { case e: RoundDistributionHandler.ExcludeRoundsRefused => Some(JobError(e.refusal.key, e.refusal.args)) })
  }
}
