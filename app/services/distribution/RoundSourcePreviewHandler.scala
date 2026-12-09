package services.distribution

import db.scalikejdbc.{CoiMembers, ImageJdbc, Round, RoundImageJdbc, VoteJdbc}
import play.api.Logging
import play.api.libs.json.{JsObject, Json}
import scalikejdbc._
import services.jobs._

import javax.inject.{Inject, Singleton}
import scala.collection.concurrent.TrieMap

/** The source preview of a distributed round (R2b, docs/plans/2026-11-30-round-source-preview.md), a
  * [[Job]] of kind [[SourcePreview.Kind]] whose subject is the round, with its own dedupe key
  * ([[SourcePreview.dedupeKey]]). It evaluates the proposed settings with the fill's own evaluator
  * (RoundDistributionHandler's `contextFor`, `nextWindow`, `candidates`, `eligibleFilter` (the per-image filters
  * and the upload-date rule, V121) and ranking, opened to this
  * package) as a re-apply's fill does (D17), and classifies the round's `round_image` rows. It never
  * writes `round_image`, `vote`, the round's settings or status, and freezes no round: every step but a
  * list's `resolve` and `uploads` reads plainly, in its short transaction, with only its own job row locked. A
  * `resolve` step (below) locks the round, the files whose first upload it records (`images`), and writes the
  * version's `round_source_file` and `round_source_input` rows, a new eligible file's shared `images` row and
  * first uploads.
  *
  * Phases, each step one window in one transaction: `resolve` (a list only: its proposed version's lines
  * looked up on Commons, a chunk per step, with the fill's own code), `uploads` (a round with an upload-date rule:
  * the first uploads not checked yet of the candidates and the round's own files, looked up in [[prepare]] and
  * recorded as the fill's `uploads` step records them, the round locked, then the files: facts about Commons
  * files, not membership; R4's apply does the same first, so both judge by the same facts), `rank` (a top-N only:
  * its rankings; with an upload-date rule its cut checked first, as the round form checks it, [[cutRefusal]]), `added` (pass A: the files a fill would add now), `members` (pass B: the round's rows by page id, each
  * classified, [[SourcePreview.Category]]); then done, with the fingerprint (§5). The contexts are
  * built in [[prepare]], outside any transaction, with the category files read fresh from Commons, and so
  * are a list's next lines.
  *
  * A list preview (R2b PR 2, V120) evaluates the proposed version its POST wrote with the job
  * ([[RoundSourceSnapshot.proposedOf]]): `resolve` decides its files' dispositions by the proposed context and,
  * like a fill's lookup, inserts a shared `images` row only for a new eligible file, under the round's lock
  * (job, round, images, `round_source_file`, `round_source_input`), changing no membership. A Cancel deletes
  * the version; a failure keeps it for Retry. A version deleted while its preview runs (a rollback's `DELETE`, a
  * hand's) fails the run with [[SourcePreview.ListGoneKey]], checked at each step and again before Done: its
  * lookup would otherwise find no line pending and its passes classify the round against an empty list.
  */
@Singleton
class RoundSourcePreviewHandler @Inject() (distribution: RoundDistributionHandler) extends JobHandler with Logging {

  import RoundSourcePreviewHandler._
  import SourcePreview.{Category, Phase, State}

  val kind: String = SourcePreview.Kind

  private val prepared = TrieMap.empty[Long, Either[JobError, Prepared]]

  /** A list preview's next lines of its proposed version and their files on Commons, for its next `resolve` step. */
  private val resolveChunks = TrieMap.empty[Long, RoundDistributionHandler.ResolveChunk]

  /** A Commons category preview's files listed on Commons (R6b), for its intake step (the first of `resolve`). */
  private val intakeChunks = TrieMap.empty[Long, RoundDistributionHandler.IntakeChunk]

  /** The next `uploads` step's lookup, per job. */
  private val uploadChunks = TrieMap.empty[Long, RoundDistributionHandler.UploadChunk]

  override def title(job: Job): String = s"Previewing a change of round ${job.subjectId.getOrElse("?")}'s files"

  override def details(job: Job): JsObject = {
    val st = SourcePreview.stateOf(job)
    Json.obj("roundId" -> SourcePreview.roundIdOf(job), "phase" -> st.phase, "before" -> st.before,
      "added" -> st.diff.count(Category.Added), "unvoted" -> st.diff.count(Category.Unvoted),
      "voted" -> st.diff.count(Category.Voted), "outside" -> st.diff.count(Category.Outside),
      "outsideVoted" -> st.diff.count(Category.OutsideVoted))
  }

  /** Besides the job controller's own rule (a real Admin row or account reach, which already sees the round's
    * organiser info): not a juror of the open round, who sees only their own votes there
    * ([[services.GalleryService.ownVotesOnlyRounds]], the juror half of `othersVotesVisible`, which the page,
    * the form and the POST check), since the job's details count the voted files (CLAUDE.md "own votes"). By the
    * account alone: the poll's user has no derived roles (no opt-in), which `canViewOrgInfo` would need.
    */
  override def mayManage(job: Job, user: db.scalikejdbc.User): Boolean =
    job.subjectId.flatMap(Round.findById(_)).exists(round =>
      !services.GalleryService.ownVotesOnlyRounds(user, Seq(round)).contains(round.getId))

  override def prepare(job: Job): Unit = {
    val st = SourcePreview.stateOf(job)
    // a Commons category's proposed version still to list (R6b): its file counts asked before `build` reads any
    // category; refused (over the limit, Commons failing): nothing else prepared, the step fails the job
    val counted = st.phase == Phase.Resolve && countIntake(job)
    if (!intakeChunks.get(job.id).exists(c => c.over || c.unavailable)) {
      if (!prepared.contains(job.id)) prepared.put(job.id, build(job))
      // a list's next lines, looked up on Commons here, outside any transaction
      if (st.phase == Phase.Resolve) prepared.get(job.id).foreach {
        case Right(p) => p.c.listSource.foreach { sourceId =>
          // a Commons category's files first (R6b), listed as the proposed version's lines
          distribution.nextIntakeChunk(p.c.round, sourceId, intakeChunks.get(job.id), counted)
            .foreach(intakeChunks.put(job.id, _))
          distribution.nextResolveChunk(p.c.round, sourceId, resolveChunks.get(job.id)).foreach(resolveChunks.put(job.id, _))
        }
        case Left(_) => ()
      }
      // the first uploads not checked yet, likewise
      if (st.phase == Phase.Uploads) prepared.get(job.id).foreach {
        case Right(p) if p.c.upload.isDefined && !uploadChunks.get(job.id).exists(_.cursor == st.cursor) =>
          uploadChunks.put(job.id, distribution.uploadChunk(p.c, st.cursor, members = Some(p.roundId)))
        case _ => ()
      }
    }
  }

  /** A Commons category preview's proposed version still to list (R6b), counted on Commons
    * ([[RoundDistributionHandler.intakeCount]]; a refusal kept as its intake chunk): whether it was.
    */
  private def countIntake(job: Job): Boolean =
    SourcePreview.sourceModeOf(job).contains(RoundSourceSnapshot.CommonsCategory) &&
      RoundSourceSnapshot.proposedOf(job.id).exists { sourceId =>
        Round.findById(SourcePreview.roundIdOf(job)).exists { stored =>
          val pending = !intakeChunks.get(job.id).exists(_.sourceId == sourceId) &&
            DB.readOnly(implicit s => DistributionSource.needsIntake(sourceId))
          if (pending)
            distribution.intakeCount(SourcePreview.proposedOf(job, stored), sourceId, None).foreach(intakeChunks.put(job.id, _))
          pending
        }
      }

  override def forget(jobId: Long): Unit = {
    prepared.remove(jobId)
    resolveChunks.remove(jobId)
    intakeChunks.remove(jobId)
    uploadChunks.remove(jobId)
  }

  /** The job's contexts, or the refusal of its rounds to leave out (a job's failure with its key); a list
    * preview's whose proposed version is no longer kept fails with [[SourcePreview.ListGoneKey]].
    */
  private def build(job: Job): Either[JobError, Prepared] = {
    val roundId = SourcePreview.roundIdOf(job)
    val stored = Round.findById(roundId).getOrElse(throw new NoSuchElementException(s"Round $roundId not found"))
    val list = SourcePreview.sourceModeOf(job).exists(RoundSourceSnapshot.Checked)
    val source = if (list) RoundSourceSnapshot.proposedOf(job.id) else None
    if (list && source.isEmpty) {
      logger.warn(s"Job ${job.id} (${job.kind}): round $roundId's proposed list version is no longer kept")
      Left(JobError(SourcePreview.ListGoneKey))
    } else
      try Right(prepare(stored, SourcePreview.proposedOf(job, stored),
        Some(RoundDistributionHandler.jobAverageRules(job)), Some(RoundDistributionHandler.jobRejectedMode(job)), source))
      catch {
        case refused: RoundDistributionHandler.ExcludeRoundsRefused =>
          logger.warn(s"Job ${job.id} (${job.kind}): round $roundId's preview refused: ${refused.text}")
          Left(JobError(refused.refusal.key, refused.refusal.args))
      }
  }

  /** The contexts of `proposed` (the round with the proposed filters): the fill's, read only
    * (`countOnly`: no busy or jury checks; `jobSource`: no fallback to the current list, a list preview's
    * source its proposed version `proposedSource`), and, with conflicts of interest left out and some in the
    * contest, the same without leaving them out. The category files are read once, fresh, here, outside any
    * transaction.
    */
  private[distribution] def prepare(stored: Round, proposed: Round,
      averageRules: Option[Long => org.intracer.wmua.AverageRule],
      rejectedMode: Option[org.intracer.wmua.RejectedMode], proposedSource: Option[Long] = None): Prepared = {
    val categoryIds = distribution.freshCategoryIds(proposed, proposedSource)
    def context(round: Round) = distribution.contextFor(round, averageRules, rejectedMode, countOnly = true,
      distribute = false, checkPrevious = true, checkJurors = false, categoryIds = Some(categoryIds),
      sourceId = proposedSource, jobSource = true)
    val c = context(proposed)
    val noCoi = Option.when(proposed.excludeCoi && c.coi.nonEmpty)(context(proposed.copy(excludeCoi = false)))
    Prepared(stored, c, noCoi)
  }

  def step(job: Job, ctx: StepContext): StepResult = {
    implicit val session: DBSession = ctx.session
    val st = SourcePreview.stateOf(job)
    // a Commons category refused by its count (R6b): nothing else was prepared
    val countRefused =
      if (st.phase == Phase.Resolve) distribution.countRefusal(intakeChunks.get(job.id))(session) else None
    (countRefused, prepared.get(job.id)) match {
      case (Some(error), _) =>
        logger.warn(s"Job ${job.id} (${job.kind}): round ${SourcePreview.roundIdOf(job)}'s category source refused: ${error.key}")
        StepResult.Failed(error, job.state, progress(st))
      case (None, ready) => stepPrepared(job, st, ready)
    }
  }

  private def stepPrepared(job: Job, st: SourcePreview.State, ready: Option[Either[JobError, Prepared]])(implicit
      session: DBSession): StepResult = {
    ready match {
      // prepared for no run of ours (forgotten meanwhile): the next turn prepares it
      case None => StepResult.Continue(job.state, progress(st))
      case Some(Left(error)) => StepResult.Failed(error, job.state, progress(st))
      // a list's proposed version no longer kept: before the step, so neither the lookup nor a pass runs on it
      case Some(Right(p)) if listGone(job, p) => gone(job, p, st)
      // a Commons category's files (R6b), listed as the proposed version's lines before its lookup: with the
      // fill's code, refused as a fill's is
      case Some(Right(p)) if st.phase == Phase.Resolve && p.c.listSource.exists(DistributionSource.needsIntake(_)(session)) =>
        distribution.intakeStep(p.roundId, p.c.listSource.get, intakeChunks.get(job.id)) match {
          case RoundDistributionHandler.IntakeStep.Refused(error) =>
            logger.warn(s"Job ${job.id} (${job.kind}): round ${p.roundId}'s category source refused: ${error.key}")
            StepResult.Failed(error, job.state, progress(st))
          case RoundDistributionHandler.IntakeStep.Listed(_) =>
            intakeChunks.remove(job.id)
            StepResult.Continue(job.state, progress(st))
          case _ => StepResult.Continue(job.state, progress(st))
        }
      // Commons answered none of the lookup's requests: failed at its cursor, as a fill's (Retry starts again)
      case Some(Right(_)) if st.phase == Phase.Uploads && uploadChunks.get(job.id).exists(c => c.cursor == st.cursor &&
          c.uploads.allFailed) =>
        val chunk = uploadChunks(job.id)
        StepResult.Failed(JobError(services.imports.FirstUploadBackfillHandler.FailedKey, Nil, chunk.uploads.reference),
          job.state, progress(st))
      case Some(Right(p)) =>
        // a dated top N's cut, checked once its lookup has asked Commons (the POST could not check it while files it
        // ranks were not checked yet): refused, the preview fails with the round form's message, nothing proposed
        val refused = if (st.phase == Phase.Rank) cutRefusal(p) else None
        lazy val next = advance(p, st, resolveChunks.get(job.id), uploadChunks.get(job.id))
        if (refused.isDefined) {
          logger.info(s"Round ${p.roundId}: source preview ${job.id}: its top ${p.c.topN.getOrElse(0)} refused after the " +
            s"lookup of first uploads (${refused.get.key})")
          StepResult.Failed(refused.get, job.state, progress(st))
        }
        else if (next.phase != Phase.Done) StepResult.Continue(Json.toJsObject(next), progress(next))
        // and once more before Done (read in the step's transaction)
        else if (listGone(job, p)) gone(job, p, st)
        else {
          val base = SourcePreview.baseOf(job)
          // a list's: its proposed version (V120)
          val fingerprint = SourcePreview.Fingerprint(p.roundId, Some(job.id), base.flatMap(_.sourceVersion),
            p.c.listSource, base.map(_.settingsHash).getOrElse(""), SourcePreview.proposedHashOf(job).getOrElse(""),
            next.diff.digests)
          // the rankings were the steps' only: the done state keeps the result
          val done = next.copy(fingerprint = Some(fingerprint)).withoutRankings
          // ids and counts only (R2b plan §7)
          logger.info(s"Round ${p.roundId}: source preview ${job.id} by user ${job.createdBy.getOrElse("-")}: " +
            s"before ${done.before}, added ${done.diff.count(Category.Added)} " +
            s"(${done.diff.count(Category.AddedReplacing)} replacing disqualified files), " +
            s"unvoted removals ${done.diff.count(Category.Unvoted)}, voted removals ${done.diff.count(Category.Voted)}, " +
            s"outside the upload dates ${done.diff.count(Category.Outside)} (${done.diff.count(Category.OutsideVoted)} voted), " +
            s"conflicts of interest ${done.diff.count(Category.Coi)}")
          StepResult.Done(Json.toJsObject(done), progress(done))
        }
    }
  }

  /** Why the proposed top N of a round with an upload-date rule can't be kept, ranked as its `rank` phase ranks (the
    * round's disqualified files skipped, D17) once the `uploads` phase has looked up what Commons gives: no file ranked,
    * fewer files than N, or N inside a tie (by the score alone, as the round form and the fill's backstop check it,
    * [[RoundDistributionHandler.cutInTie]]); with the round form's message. None for any other round.
    */
  private[distribution] def cutRefusal(p: Prepared)(implicit session: DBSession): Option[JobError] =
    (p.c.topN, p.c.upload) match {
      case (Some(n), Some(_)) =>
        val c = p.c
        def rows(upTo: Int) = DistributionSource.rankRows(c.prevRounds.flatMap(_.id), c.votes, c.denominators, upTo,
          distribution.eligibleFilter(c), c.topOrder, c.excluded, skipDqOf = Some(p.roundId))
        val first = rows(n + 1)
        if (first.isEmpty) Some(JobError(services.TopNCandidates.NoCandidatesKey))
        else if (first.sizeIs < n) Some(JobError(services.TopNCandidates.AboveAllKey, Seq(n.toString, first.size.toString)))
        else RoundDistributionHandler.cutInTie(n, first, rows(_), c.topOrder, c.denominators.toMap)
      case _ => None
    }

  /** A list preview whose proposed version is no longer its own (deleted, so none): the version its run was
    * prepared with.
    */
  private def listGone(job: Job, p: Prepared)(implicit session: DBSession): Boolean =
    p.c.listSource.isDefined && RoundSourceSnapshot.proposedOf(job.id) != p.c.listSource

  private def gone(job: Job, p: Prepared, st: State): StepResult = {
    logger.warn(s"Job ${job.id} (${job.kind}): round ${p.roundId}'s proposed list version is no longer kept")
    StepResult.Failed(JobError(SourcePreview.ListGoneKey), job.state, progress(st))
  }

  /** A Retry starts the preview again from the start (its contexts read again, so no part of it mixes two
    * reads of the category or the votes; a list's proposed version looked up again,
    * [[RoundSourceSnapshot.resetLookup]], under the round's lock: `job`, `round`, `round_source_file`,
    * `round_source_input`); refused when a newer preview of the round exists, or a list's proposed version is no
    * longer kept.
    */
  override def onRetry(job: Job, ctx: StepContext): JsObject = {
    implicit val session: DBSession = ctx.session
    forget(job.id)
    val roundId = SourcePreview.roundIdOf(job)
    if (SourcePreview.latestPreview(roundId).exists(_.id > job.id)) throw JobScheduler.RetryRefusal(SourcePreview.SupersededKey)
    if (SourcePreview.sourceModeOf(job).exists(RoundSourceSnapshot.Checked)) {
      Round.lock(Seq(roundId))
      RoundSourceSnapshot.proposedOf(job.id) match {
        case None         => throw JobScheduler.RetryRefusal(SourcePreview.ListGoneKey)
        case Some(source) => RoundSourceSnapshot.resetLookup(source)
      }
    }
    // when this run starts, by the database's clock: a fill finished before it is in its result
    val now = sql"SELECT UNIX_TIMESTAMP(NOW(3))".map(rs => db.scalikejdbc.DbTime.instantOpt(rs, 1)).single().flatten
    Json.toJsObject(initialState.copy(attemptStart = now.map(_.toEpochMilli)))
  }

  /** A Cancel (of a queued, running or failed preview) deletes a list's proposed version, under the round's
    * lock: `job` (locked by the scheduler), `round`, `round_source` (its lines and files with it, by their keys).
    */
  override def onCancelled(job: Job, ctx: StepContext): JsObject = {
    implicit val session: DBSession = ctx.session
    if (SourcePreview.sourceModeOf(job).exists(RoundSourceSnapshot.Checked)) {
      Round.lock(Seq(SourcePreview.roundIdOf(job)))
      RoundSourceSnapshot.deleteProposedOf(job.id)
    }
    job.state
  }

  private def progress(st: State) = Progress(done = Some(st.seen), total = st.total,
    unit = Some(if (st.phase == Phase.Resolve) "lines" else "images"))

  /** One step: the next window of the state's phase, or the move to the next phase. `chunk`: a list's next
    * lines as [[prepare]] looked them up (the `resolve` phase); `uploads`: the lookup [[prepare]] made for the
    * `uploads` phase. `collect`: given every removal (`unvoted` and `voted`) of a `members` window (R4's recheck
    * keeps them all; the state's lists stop at [[SourcePreview.MaxIds]]).
    */
  private[distribution] def advance(p: Prepared, st: State, chunk: Option[RoundDistributionHandler.ResolveChunk] = None,
      uploads: Option[RoundDistributionHandler.UploadChunk] = None,
      collect: Option[scala.collection.mutable.Buffer[Long]] = None)(implicit session: DBSession): State = {
    val c = p.c
    val roundId = p.roundId
    st.phase match {
      // a list's proposed version, a chunk of its lines per step, with the fill's code; the lookup's progress set
      // aside after it (the passes count their own)
      case Phase.Resolve => c.listSource match {
        case None => st.copy(phase = Phase.Uploads, cursor = 0L)
        case Some(sourceId) =>
          // the lines to look up, counted before the first chunk (a line found to name a file another line named
          // becomes a duplicate, which the count leaves out: the progress never passes its total)
          val total = st.total.orElse(Some(DistributionSource.lineCount(sourceId)))
          distribution.resolveStep(roundId, sourceId, chunk, c, previewOnly = true) match {
            case RoundDistributionHandler.ResolveStep.Finished =>
              st.copy(phase = Phase.Uploads, cursor = 0L, seen = 0L, total = None)
            // prepared for other lines: the next turn prepares these
            case RoundDistributionHandler.ResolveStep.NotPrepared => st
            case RoundDistributionHandler.ResolveStep.Resolved(lines, _) => st.copy(seen = st.seen + lines, total = total)
          }
      }

      // the first uploads not checked yet (a round with an upload-date rule), a chunk per step; then the passes
      case Phase.Uploads if c.upload.isEmpty => afterUploads(p, st)
      case Phase.Uploads =>
        uploads.filter(_.cursor == st.cursor) match {
          // prepared for another position: the next turn prepares this one
          case None => st
          case Some(chunk) if chunk.ids.isEmpty => afterUploads(p, st)
          case Some(chunk) =>
            distribution.writeUploads(roundId, chunk, c)
            st.copy(cursor = chunk.ids.max)
        }

      // not a top-N: nothing to rank
      case Phase.Rank if c.topN.isEmpty => st.copy(phase = Phase.Added, cursor = 0L)

      case Phase.Rank =>
        val n = c.topN.getOrElse(0)
        // the files its upload-date rule left out as not checked yet, in the ranking the preview shows
        val leftOut = scala.collection.mutable.LinkedHashMap.empty[Long, (String, org.intracer.wmua.UploadWindow.Decision)]
        def rank(cc: RoundDistributionHandler.Context, skipDq: Boolean,
            tally: Option[scala.collection.mutable.LinkedHashMap[Long, (String, org.intracer.wmua.UploadWindow.Decision)]] = None,
            unknownPasses: Boolean = false) =
          DistributionSource.rankRows(cc.prevRounds.flatMap(_.id), cc.votes, cc.denominators, n,
            distribution.eligibleFilter(cc, tally, unknownPasses), cc.topOrder, cc.excluded, skipDqOf = Option.when(skipDq)(roundId))
            .map(_.pageId).sorted
        val ranked = rank(c, skipDq = true, Some(leftOut))
        st.copy(phase = Phase.Added, cursor = 0L, ranked = ranked, rankedPlain = rank(c, skipDq = false),
          // a file not checked yet counts as passing the date rule here: its conflict of interest is what fails it
          rankedNoCoi = p.noCoi.map(rank(_, skipDq = true, unknownPasses = true)),
          rankedUnknownPass = Option.when(c.upload.isDefined)(rank(c, skipDq = true, unknownPasses = true)),
          // where the change sets other dates: ranked by the round's saved dates (none: without a rule), the files outside
          // the new dates' category (a member that would have stayed with the dates as they were)
          rankedSavedDates = Option.when(c.upload.isDefined && p.datesChanged)(
            rank(c.copy(upload = p.stored.uploadWindow), skipDq = true)),
          unchecked = leftOut.values.count(_._2 == org.intracer.wmua.UploadWindow.Unknown).toLong)

      case Phase.Added if c.topN.isDefined =>
        // the ranked files a re-apply's fill would add (the anti-join on the round's rows), a window of them
        val ids = st.ranked.iterator.filter(_ > st.cursor).take(c.windowSize).toSeq
        if (ids.isEmpty) st.copy(phase = Phase.Members, cursor = 0L)
        else {
          val added = DistributionSource.imagesIn(ids, roundId).map(_.pageId)
          val plain = st.rankedPlain.toSet
          st.copy(cursor = ids.last, seen = st.seen + ids.size,
            diff = st.diff.add(Category.Added, added).add(Category.AddedReplacing, added.filterNot(plain.contains)))
        }

      case Phase.Added =>
        val window = distribution.nextWindow(c, DistributionState(RoundDistributionHandler.Phase.Distribute, cursor = st.cursor))
        if (window.size == 0) st.copy(phase = Phase.Members, cursor = 0L)
        else {
          // and the candidates its upload-date rule left out as not checked yet (V121), as "Count new files"
          val leftOut = scala.collection.mutable.LinkedHashMap.empty[Long, (String, org.intracer.wmua.UploadWindow.Decision)]
          val added = distribution.eligibleFilter(c, Some(leftOut))
            .apply(distribution.candidates(c, roundId, st.cursor, window.last)).map(_.pageId).distinct
          st.copy(cursor = window.last, seen = st.seen + window.size, diff = st.diff.add(Category.Added, added),
            unchecked = st.unchecked + leftOut.values.count(_._2 == org.intracer.wmua.UploadWindow.Unknown))
        }

      case Phase.Members =>
        val total = st.total.orElse(Some(RoundImageJdbc.countAll(roundId)))
        val rows = RoundImageJdbc.previewWindow(roundId, st.cursor, math.min(SourcePreview.MembersWindow, c.windowSize))
        if (rows.isEmpty) st.copy(phase = Phase.Done, total = total)
        else {
          val to = rows.map(_.pageId).max
          val cl = classifyWindow(p, st.ranked, st.rankedNoCoi, rows, st.cursor, st.rankedUnknownPass, st.rankedSavedDates)
          collect.foreach(_ ++= cl.failing)
          val worked = VoteJdbc.workRecorded(roundId, cl.failing, criteria = p.stored.hasCriteria)
          val outside = cl.outside.toSet
          val (voted, unvoted) = cl.failing.partition(worked.contains)
          st.copy(cursor = to, seen = st.seen + rows.size, total = total, inRows = st.inRows + cl.in,
            diff = cl.addTo(st.diff).add(Category.Unvoted, unvoted.filterNot(outside)).add(Category.Voted, voted.filterNot(outside))
              .add(Category.Outside, unvoted.filter(outside)).add(Category.OutsideVoted, voted.filter(outside)),
            votedCast = st.votedCast + VoteJdbc.castCount(roundId, voted))
        }

      case other => throw new IllegalStateException(s"source preview: unknown phase $other")
    }
  }

  /** One window of the round's rows (`rows`, read after `from` by [[RoundImageJdbc.previewWindow]]) classified by
    * the proposed rules of `p` (§4), each row in the first category that matches: disqualified, deleted (status or
    * image), a manual or list exception, unchanged (passes), a conflict of interest (fails only by the
    * conflict-of-interest filter), upload time not checked (fails only because its first upload is unknown under
    * the date rule: passes every other rule, the date rule taken as passed, `rankedUnknownPass` for a top N; kept),
    * else failing: a removal, voted or not by its recorded work, which the caller reads (the preview
    * plainly, R4's apply under the votes' locks). A top N passes by `ranked` (ranked with the round's disqualified
    * files skipped, D17), its conflicts of interest by `rankedNoCoi`. Of the failing files, where the change sets
    * another upload-date window ([[RoundSourcePreviewHandler.Prepared.datesChanged]]), those that fail only the new dates
    * are `outside` (a removal of its own on the preview's page; a top N's by `rankedSavedDates`, its ranking under the round's
    * saved dates); a file a filter removes as well is the filter's removal, as one failing a filter and a conflict of
    * interest, or a filter and an unchecked upload, is. `withOutside` false: `outside` not computed (R4's `remove`,
    * which takes out the recheck's removals whatever their category). Shared by the preview's `members`, R4's recheck
    * and R4's `remove` ([[RoundMembershipHandler]]).
    */
  private[distribution] def classifyWindow(p: Prepared, ranked: Seq[Long], rankedNoCoi: Option[Seq[Long]],
      rows: Seq[RoundImageJdbc.PreviewRow], from: Long, rankedUnknownPass: Option[Seq[Long]] = None,
      rankedSavedDates: Option[Seq[Long]] = None, withOutside: Boolean = true)(implicit
      session: DBSession): Classified = {
    val c = p.c
    val roundId = p.roundId
    val ids = rows.map(_.pageId)
    val to = if (ids.isEmpty) from else ids.max
    val passing: Set[Long] =
      if (ids.isEmpty) Set.empty
      else if (c.topN.isDefined) ranked.toSet
      else distribution.eligibleFilter(c).apply(distribution.candidates(c, roundId, from, to, restrictTo = Some(ids))).map(_.pageId).toSet
    val in = RoundImageJdbc.Status.In
    val dq = rows.filter(_.status == RoundImageJdbc.Status.Dq).map(_.pageId)
    val deleted = rows.filter(r => r.status != RoundImageJdbc.Status.Dq && (r.status != in || r.imageDeleted)).map(_.pageId)
    val live = rows.filter(r => r.status == in && !r.imageDeleted)
    val exceptions = live.filter(r => Exceptions.contains(r.addedHow)).map(_.pageId)
    val checked = live.filterNot(r => Exceptions.contains(r.addedHow)).map(_.pageId)
    val (unchanged, failing) = checked.partition(passing.contains)
    val coi = conflictsOfInterest(p, rankedNoCoi, roundId, from, to, failing)
    val notCoi = failing.filterNot(coi.contains)
    // not checked yet, and passing every other rule (the date rule taken as passed); one failing another is a removal
    val unknown = distribution.uploadUnknown(c, notCoi).toSeq.sorted
    val unchecked: Set[Long] =
      if (unknown.isEmpty) Set.empty
      else if (c.topN.isDefined) rankedUnknownPass.getOrElse(Nil).toSet.intersect(unknown.toSet)
      else distribution.eligibleFilter(c, unknownPasses = true).apply(c.listSource match {
        // a list's member its version left `unknown` (it passed the other rules, its first upload not known): not
        // among the fill's candidates, which are its `eligible` files only
        case Some(sourceId) => DistributionSource.listCandidates(sourceId, roundId, from, to, c.excluded, Some(unknown),
          unknownToo = true)
        case None => distribution.candidates(c, roundId, from, to, restrictTo = Some(unknown))
      }).map(_.pageId).toSet
    val failingNow = notCoi.filterNot(unchecked.contains)
    Classified(
      in = rows.count(_.status == in),
      dq = dq,
      // a top-N's ranking skips the round's disqualified files: none passes it (always 0)
      dqPassing = if (c.topN.isDefined) Nil else dq.filter(passing.contains),
      deleted = deleted,
      exceptions = exceptions,
      exceptionsNotMatching = exceptions.filterNot(passing.contains),
      unchanged = unchanged,
      coi = coi.toSeq.sorted,
      unchecked = notCoi.filter(unchecked.contains),
      failing = failingNow,
      outside = if (!p.datesChanged || !withOutside) Nil
        else distribution.outsideDates(c, roundId, from, to, failingNow, rankedSavedDates).toSeq.sorted)
  }

  /** Of the window's failing `in` files, those that fail only because of the conflict-of-interest filter
    * (§3): they pass the same filter without the author exclusion (a top-N: they are in the ranking done
    * without it) and are a conflict-of-interest account's files.
    */
  private def conflictsOfInterest(p: Prepared, rankedNoCoi: Option[Seq[Long]], roundId: Long, from: Long, to: Long,
      failing: Seq[Long])(implicit session: DBSession): Set[Long] =
    p.noCoi.filter(_ => failing.nonEmpty).fold(Set.empty[Long]) { noCoi =>
      def stored(ids: Iterable[Long]) = if (ids.isEmpty) Nil else ImageJdbc.findByPageIds(ids.toSeq).values.toSeq
      // the files passing without the author exclusion, each with the author the filter judged; a file not checked
      // yet counts as passing the date rule here: its conflict of interest is what fails it
      val passing: Seq[org.intracer.wmua.Image] =
        if (p.c.topN.isDefined) stored(rankedNoCoi.getOrElse(Nil).toSet.intersect(failing.toSet))
        else noCoi.listSource match {
          // a list's files not eligible too: its lookup decided them with the conflicts of interest left out, by
          // the author Commons gave then (the version's checked file, which may differ from the shared row's)
          case Some(sourceId) => distribution.eligibleFilter(noCoi, unknownPasses = true).apply(
            DistributionSource.listCandidates(sourceId, roundId, from, to, noCoi.excluded, Some(failing), anyChecked = true))
            .map(_.image)
          case None => stored(distribution.eligibleFilter(noCoi, unknownPasses = true).apply(
            distribution.candidates(noCoi, roundId, from, to, restrictTo = Some(failing))).map(_.pageId).distinct)
        }
      passing.filter(image => CoiMembers.matchOf(p.c.coi)(image.author).isDefined).map(_.pageId).toSet
    }

  /** The `uploads` phase done: on to `rank`, with a list's version's files whose first upload is still not checked
    * (`unknown`) that the round doesn't have, counted as "not checked yet" (a fill's `uploads` phase looks them up
    * again, so an apply may add some of them, as the Added pass counts its own).
    */
  private def afterUploads(p: Prepared, st: State)(implicit session: DBSession): State =
    st.copy(phase = Phase.Rank, cursor = 0L,
      unchecked = st.unchecked + p.c.listSource.fold(0L)(RoundSourceSnapshot.uncheckedOutside(_, p.roundId)))

  /** The whole preview of `proposed` (the round `stored` with the proposed filters, canonical) in one
    * read-only session, as "Count new files" runs: the same steps as the job, with no job. For specs and
    * for R4's apply-time check only, never a request (a large round's read belongs in a job). The
    * category files are read before the session. The rated previous rounds' rules and the rejected-by
    * mode: the rounds' own, as a job queued now records them.
    */
  def computeAll(stored: Round, proposed: Round, proposedSource: Option[Long] = None): State = {
    val p = prepare(stored, proposed, None, None, proposedSource)
    DB.readOnly { implicit session =>
      // a list's version looked up already: the lookup writes (a job's step), never this read
      require(proposedSource.forall(id => !DistributionSource.hasPending(id) && !DistributionSource.needsIntake(id)),
        "the proposed list is not looked up yet")
      // from `resolve`, as the job: with no line pending it only reads; no lookup of first uploads on Commons (the
      // first uploads as recorded: a job's `uploads` step writes), ending as the job's lookup ends
      var st = initialState
      while (st.phase != Phase.Done) st = if (st.phase == Phase.Uploads) afterUploads(p, st) else advance(p, st)
      st
    }
  }
}

object RoundSourcePreviewHandler {

  /** The keys of [[RoundSourcePreviewHandler.cutRefusal]]'s refusals, the round form's: no file ranked, fewer files than
    * N, N inside a tie (stored as they are, [[JobError.RefusalKeys]]; the preview's page offers File rules with them).
    */
  val CutRefusalKeys: Set[String] = Set(services.TopNCandidates.NoCandidatesKey, services.TopNCandidates.AboveAllKey,
    services.TopNCandidates.InTieKey, services.TopNCandidates.InTieUpperKey)

  /** The rows a preview keeps as they are when they no longer match: added from a list or by hand. */
  val Exceptions: Set[String] = Set(RoundImageJdbc.AddedHow.List, RoundImageJdbc.AddedHow.Manual)

  /** What the steps need besides the state, built by `prepare`: the round as read then, the proposed
    * settings' context, and the same without leaving out the conflicts of interest (only with some).
    */
  final case class Prepared(stored: Round, c: RoundDistributionHandler.Context, noCoi: Option[RoundDistributionHandler.Context]) {
    def roundId: Long = stored.getId

    /** The change sets another upload-date window than the round's (design D, step 5, part 3): its files that fail only
      * the new dates are a category of their own. A preview of the round's own window classifies as before.
      */
    def datesChanged: Boolean = c.upload != stored.uploadWindow
  }

  /** A new preview's state: its first phase (a list looks its lines up there, any other source moves on). */
  val initialState: SourcePreview.State = SourcePreview.State(SourcePreview.Phase.Resolve)

  /** A window's rows by category ([[RoundSourcePreviewHandler.classifyWindow]]); `failing`: the removals, voted or
    * not (the caller reads their work); `outside`: those of them that fail only the new upload dates; `in`: the rows
    * `in` the round.
    */
  final case class Classified(in: Int, dq: Seq[Long], dqPassing: Seq[Long], deleted: Seq[Long], exceptions: Seq[Long],
      exceptionsNotMatching: Seq[Long], unchanged: Seq[Long], coi: Seq[Long], unchecked: Seq[Long], failing: Seq[Long],
      outside: Seq[Long] = Nil) {
    import SourcePreview.Category

    /** `diff` with the window's categories but the removals. */
    def addTo(diff: SourcePreview.Diff): SourcePreview.Diff = diff
      .add(Category.Dq, dq)
      .add(Category.DqPassing, dqPassing)
      .add(Category.Deleted, deleted)
      .add(Category.Exceptions, exceptions)
      .add(Category.ExceptionsNotMatching, exceptionsNotMatching)
      .add(Category.Unchanged, unchanged)
      .add(Category.Coi, coi)
      .add(Category.Unchecked, unchecked)
  }
}
