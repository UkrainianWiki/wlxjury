package services

import controllers.RoundStat
import db.RoundRepo
import db.scalikejdbc.Round.RoundStatRow
import db.scalikejdbc.{
  AccountJoinJdbc,
  ContestChangeJdbc,
  ImageJdbc,
  PoolTxRunner,
  Round,
  RoundChanges,
  RoundImageCounts,
  RoundImageJdbc,
  RoundUser,
  TxRunner,
  User,
  VoteJdbc,
  WriteTx
}
import db.scalikejdbc.{CriterionJdbc, Rates, RoundCriterion}
import play.api.Logging
import play.api.i18n.Messages
import play.api.libs.json.{JsNull, JsObject, JsString, JsValue, Json}
import scalikejdbc._
import scalikejdbc.{DB, DBSession}
import services.distribution.{DistributionSource, RoundDistributionHandler, RoundJobGate, RoundSourceSnapshot}
import services.jobs.JobHandler
import services.jobs.{Job, JobError, JobJdbc, JobScheduler, NewJob, Progress}
import ua.org.wikimedia.wlx.jury.cmd.DistributeImages
import ua.org.wikimedia.wlx.jury.{AverageRule, Criterion, RejectedMode}
import views.JobTitleText

import java.sql.SQLIntegrityConstraintViolationException
import java.time.LocalDate
import javax.inject.Inject

class RoundService @Inject() (
    dao: RoundRepo,
    jobs: JobScheduler,
    distribution: RoundDistributionHandler,
    tx: TxRunner
) extends Logging {

  import RoundService._

  /** A job's title, as its status partial's label (snippets/jobStatus): its round named by its label, from `rounds`
    * when there (views.JobTitleText).
    */
  def jobTitle(job: Job, rounds: Seq[Round] = Nil)(implicit messages: Messages): String =
    JobTitleText(jobs.title(job), rounds)

  /** The handler of a job's kind (its `mayManage`, for a page that shows the job's Cancel and Retry). */
  def jobHandler(kind: String): Option[JobHandler] = jobs.handler(kind)

  /** Creates the round and distributes its images, waiting for the distribution (scripts,
    * the API, tests): [[submit]], then the job's end.
    *
    * @throws RoundService.RoundDistributionFailed if the round was created but its
    *                                              distribution failed
    */
  def createNewRound(round: Round, jurorIds: Seq[Long], submitToken: Option[String] = None): Round = {
    val submitted = submit(round, jurorIds, submitToken, review = false)
    submitted.job.foreach(j => checkFinished(submitted.round.getId, awaitWithFollowUp(submitted.round.getId, j.id)))
    // a read of its own: the round as its distribution left it, after the job's end
    tx.read(implicit s => dao.findById(submitted.round.getId)).getOrElse(submitted.round)
  }

  /** Creates a round from the new-round form and starts distributing its images as a
    * background job ([[RoundDistributionHandler]]); returns at once.
    *
    * The round is created hidden from its jurors (`distributing`, inactive) with its
    * jurors and its job, and its previous rounds frozen, in one transaction. The job
    * shows the round to its jurors once its images have passed the count check.
    *
    * With a submission token (the form's hidden field, see V59), one submission creates
    * one round: a resubmit of the same form (a double click, a browser retry, Back and
    * Submit) finds that round instead, and resumes its distribution if it failed. Two
    * identical submits at once are decided by the token's unique index. Without a token
    * (scripts, the API) every call creates a round.
    *
    * Invalid settings (no jurors, previous rounds of another contest or of mixed rate
    * types, rounds to leave out that are not other rounds of its contest, more jurors per image
    * than jurors) are refused before anything is created.
    *
    * @param titles a pasted list of files ("Add files"), added to the round after the
    *               images its filters choose
    * @param review the round waits in review after its fill (the new-round form's, always: its jurors
    *               are chosen on its jurors form); without, it is distributed to `jurorIds` at once
    *               (services, tests). Required: no caller gets either by default
    */
  def submit(
      round: Round,
      jurorIds: Seq[Long],
      submitToken: Option[String] = None,
      createdBy: Option[Long] = None,
      titles: Seq[String] = Nil,
      review: Boolean,
      // how its top N was chosen (the cut picker): kept with its settings log entry
      topImagesBasis: Option[JsObject] = None,
      // the file source chosen on the form (R1), and a list source's text, checked by the round's fill
      explicitSource: Option[String] = None,
      sourceList: Option[String] = None,
      // "Also add these files to the contest's files": the round's setting (V123; a File list or Commons category
      // source only), and the extra files' (R6a)
      toContest: RoundService.ToContest = RoundService.ToContest()
  ): Submitted = {
    // the submit's one read before its transaction: the token's round and its latest distribution (checked); without
    // one, in the order of their refusals, the source, the previous rounds (checked), the rounds it leaves out (checked)
    // and its jurors
    val checked = tx.read { implicit s =>
      submitToken.flatMap(submitted(_, round.contestId)).map(e => e -> resubmitChecked(e)).toLeft {
        val canonical = round.withFixedCategories.withCanonicalCategoryRule
        if (!RoundService.validSource(explicitSource, sourceList, canonical, createdBy))
          throw RoundService.SourceRefused()
        val prevRounds = RoundDistributionHandler.previousRounds(canonical)
        RoundDistributionHandler.excludedRounds(canonical)
        (canonical, prevRounds, User.loadJurors(round.contestId, jurorIds).distinct)
      }
    }
    checked match {
      case Left((existing, latest))               => resubmittedAfter(existing, latest)
      case Right((canonical, prevRounds, jurors)) =>
        val configuredRound = canonical.withExplicitTopOrder(prevRounds.exists(_.isBinary))
          .copy(alsoToContest = RoundService.alsoToContest(toContest, explicitSource))
        // a round created for review may have no jurors yet: they are chosen on its review page,
        // before Distribute (P3, D3); distributing as soon as it is filled (D4) needs them now
        require(jurors.nonEmpty || review, "no jurors selected for the round; nothing to distribute")
        require(
          jurors.isEmpty || round.distribution <= jurors.size,
          s"${round.distribution} jurors per image, but only ${jurors.size} jurors selected"
        )
        insert(configuredRound, jurors, submitToken, createdBy, titles, review, topImagesBasis, explicitSource,
          sourceList,
          toContest) match {
          case Left(existing)        => resubmitted(existing)
          case Right((created, job)) =>
            logger.info(
              s"Round ${created.getId} created for contest ${created.contestId} with ${jurors.size} jurors; " +
                s"distributing its images (job ${job.id})"
            )
            jobs.started(job.id)
            Created(created, jobs.current(job))
        }
    }
  }

  /** The round an earlier submission of this form created, if any. */
  private def submitted(token: String, contestId: Long)(implicit session: DBSession): Option[Round] =
    Round.findBySubmitToken(token).map { round =>
      require(round.contestId == contestId, "this form was submitted for another contest")
      round
    }

  /** A new-round form posted again after it saved `existing` (its token checked before the form is
    * validated, [[controllers.RoundController.saveRound]]): no new round; [[resubmitted]]'s outcome.
    * Authorization is the caller's.
    */
  def resubmit(existing: Round): Resubmitted = resubmitted(existing)

  /** A known submission again: no new round. A failed distribution is resumed (but not one
    * given up after its attempts: that waits for the job page's Retry); a running one goes on.
    */
  private def resubmitted(existing: Round): Resubmitted =
    resubmittedAfter(existing, tx.read(implicit s => resubmitChecked(existing)))

  /** [[resubmitted]]'s read: the round's latest distribution job, checked. */
  private def resubmitChecked(existing: Round)(implicit session: DBSession): Option[Job] = {
    val latest = distributionJob(existing.getId)
    // not while a round leaving out its files is being distributed (refused: the form says so)
    if (latest.exists(retried)) RoundDistributionHandler.requireNoExcluderBusy(existing)
    latest
  }

  /** [[resubmitted]] with its read done ([[resubmitChecked]]). */
  private def resubmittedAfter(existing: Round, latest: Option[Job]): Resubmitted =
    latest match {
      case Some(j) if retried(j) =>
        jobs.retry(j.id, explicit = false) match {
          case Right(job) =>
            logger.info(s"Round ${existing.getId}: its form was submitted again; its distribution resumed")
            Resubmitted(existing, Some(job), resumed = true)
          // read after the refused retry's transaction
          case Left(_) =>
            Resubmitted(existing, tx.read(implicit s => distributionJob(existing.getId)), resumed = false)
        }
      case other => Resubmitted(existing, other, resumed = false)
    }

  /** A form posted again resumes a failed distribution, but not a failed distribute (P3): that one is retried on its job
    * page or by the review's Distribute.
    */
  private def retried(j: Job): Boolean = j.isFailed && !RoundDistributionHandler.distributeMode(j)

  /** Inserts the round (hidden until distributed), its submission token, its jurors and
    * its distribution job, and freezes its previous rounds, in one transaction; or
    * returns the round of the token if another submission of the same form won.
    */
  private def insert(
      round: Round,
      jurors: Seq[User],
      submitToken: Option[String],
      createdBy: Option[Long],
      titles: Seq[String],
      review: Boolean,
      topImagesBasis: Option[JsObject],
      explicitSource: Option[String],
      sourceList: Option[String],
      toContest: RoundService.ToContest
  ): Either[Round, (Round, Job)] = {
    try
      Right(WriteTx.write { implicit session =>
        // read in the transaction (before it, in an auto session of its own, until the rounds' area of the
        // explicit-sessions plan's `readers-no-default`): a plain read, no lock; read again if it is run again
        val number = dao.countByContest(round.contestId) + 1
        val created = dao.create(
          round.copy(number = number, submitToken = submitToken, active = false, distributing = true)
        )
        // each juror's users row share-locked and re-checked (A-4): an account retired since the
        // form was read is left out; one being retired now waits for this to commit, then sees
        // its round_user row and is refused (AccountRetirement)
        // and so is one no longer a juror of the contest (set to "No role" since the form was read: its
        // membership share-locked after the users rows, User.lockLiveJurors; a role change waits for this)
        // and an account a join retires is left out too (the join plan, J-2: round creation drops
        // the retiring account and keeps the kept one), read after the shared lock, which a join's
        // start takes exclusively: it either committed before (read here) or waits for this
        val locked = User.lockLiveJurors(round.contestId, jurors.flatMap(_.id))
        val live = locked -- AccountJoinJdbc.retiring(locked.toSeq)
        val (kept, retired) = jurors.partition(u => live.contains(u.getId))
        if (retired.nonEmpty)
          logger.info(s"Round ${created.getId}: accounts retired or no longer jurors left out of its jurors: " +
            retired.map(_.getId).mkString(","))
        created.addUsersIn(
          kept.map(u => RoundUser(created.getId, u.getId, u.contestRole.getOrElse(User.JURY_ROLE), active = true)))
        // "Create and review images" (D3): a fill that ends in review; else one pass (D4)
        // its source version (a list's lines, looked up by the fill), under the round's lock, before the job
        // that is pinned to it; no image is locked here
        val job = enqueueOrFail(created, completingCreation = true, createdBy, titles, distributeAfter = !review,
          topNChecked = topImagesBasis.isDefined, toContest = toContest,
          underLocks = { s =>
            explicitSource.foreach(mode =>
              RoundSourceSnapshot.write(created.getId, created.contestId, createdBy.get, mode, sourceList)(s))
          })
        // its settings as written (its "Also add these files to the contest's files" among them, V123), in the round's
        // settings log (RoundChanges), with the round, and the extra files also added to the contest's files (R6a) as
        // the job's params have it
        RoundChanges.recordCreated(created.getId, createdBy, topImagesBasis, RoundService.ToContest.logged(job))
        (created, job)
      })
    catch {
      // the unique index round_submit_token_uidx (rounds_submit_token_uidx before V82)
      case e: SQLIntegrityConstraintViolationException
          if submitToken.isDefined && Option(e.getMessage).exists(_.contains("submit_token_uidx")) =>
        // a read of its own: the round of the submission that won, after this transaction rolled back
        Left(tx.read(implicit s => submitToken.flatMap(submitted(_, round.contestId))).getOrElse(throw e))
    }
  }

  /** Creates the round's distribution job in the caller's transaction, freezing its
    * previous rounds; throws [[AlreadyDistributing]] (rolling the transaction back, the
    * freeze included) if the round already has an active one.
    *
    * @param titles   a pasted list of files the job adds to the round
    * @param listOnly the job adds only `titles`, not the images the round's filters choose
    * @param mode     the job's step (P3, [[RoundDistributionHandler.Mode]]): `fill` (the round's
    *                 files), or `distribute` (a round in review given to its jurors)
    * @param distributeAfter a fill queues the distribute as it ends (D4; "Distribute new files" on a
    *                 distributed round); without, a round being created ends held in review
    * @param fromReview queued on a round in review: it stays in review (`paused`)
    * @param requireInReview a distribute: refused ([[NotInReviewRefused]]) unless the round, read under the
    *                 locks below, is in review
    * @param reapply  a fill re-applying the round's filters in review (P3-5): it scans the round's
    *                 `fill` files first and deletes those no longer passing (D16)
    * @param underLocks run under the locks, after the checks above and before the job is queued: the
    *                 caller's own checks (refusing by an exception, which rolls back) and writes
    */
  private def enqueueOrFail(
      round: Round,
      completingCreation: Boolean,
      createdBy: Option[Long],
      titles: Seq[String] = Nil,
      listOnly: Boolean = false,
      mode: String = RoundDistributionHandler.Mode.Fill,
      distributeAfter: Boolean = false,
      fromReview: Boolean = false,
      requireInReview: Boolean = false,
      reapply: Boolean = false,
      topUpWaiting: Boolean = false,
      // its top N checked by the round form (the cut picker's `topImagesBasis`): the job's Rank step
      // checks it again, the votes frozen (RoundDistributionHandler.cutInTie)
      topNChecked: Boolean = false,
      // "Also add these files to the contest's files" (R6a): a param for `titles`, if any (the round's own files by its
      // stored setting, V123, which the job reads)
      toContest: RoundService.ToContest = RoundService.ToContest(),
      // the caller writes the distribution's start in the round's settings log in this transaction: its job (and the
      // distribute a fill queues) writes its end (RoundDistributionHandler.StartLoggedParam)
      startLogged: Boolean = false,
      underLocks: DBSession => Unit = _ => ()
  )(implicit session: DBSession): Job = {
    val distribute = mode == RoundDistributionHandler.Mode.Distribute
    // the round first, with the rounds it freezes: "Leave out conflicts of interest now"
    // checks for its active job under the round's lock (RoundConflictsService.queueIn). And the rounds
    // it leaves out and those leaving it out (V95), in one id order: two such rounds queued at once
    // take turns here, so the second sees the first's job (checked below)
    val excluders = RoundLineage.excluders(round, Round.findByContest(round.contestId)).flatMap(_.id)
    Round.lock(round.previousIds ++ round.excludeRounds ++ excluders :+ round.getId)
    // read under that lock: in review still, with no job (checked next)
    if (requireInReview && !Round.findById(round.getId).exists(_.inReview)) throw NotInReviewRefused
    // an active distribution of the round, read plainly under the round's lock (READ
    // COMMITTED: the latest committed; jobs of the round are queued and end under this lock):
    // refused here, before an insert whose duplicate key would lock the running job's row, which
    // its step holds before the round (break 11 of the write-path plan)
    JobJdbc.activeByDedupeKey(RoundDistributionHandler.dedupeKey(round.getId)).foreach(active =>
      throw AlreadyDistributing(active))
    // nor while a change of its files or tasks is half applied, read again under the round's lock: a source edit or a
    // quorum change records its failure under that lock (its onFailed), so one failing after the caller's own check
    // is seen here (review of #261)
    RoundJobGate.requireNotHalfApplied(round)
    underLocks(session)
    // under those locks: no round it leaves out, nor one leaving it out, being distributed now
    // (refused, rolling back; the round form shows the message). The job checks again as it runs.
    // a distribute reads no candidates and adds no row: neither applies to it
    if (!distribute) {
      RoundDistributionHandler.excludedRounds(round)
      RoundDistributionHandler.requireNoExcluderBusy(round)
    }
    // nor a previous round having a juror added (its votes moving), read under its lock: a
    // rebalance is queued and ends under it. A distribute too: it freezes and closes them
    if (!listOnly) RoundDistributionHandler.requireNoPreviousRebalance(round)
    val state = distribution.initialState(round, listOnly, distribute, completingCreation, reapply)
    // a creation's fill (or one finished by "Distribute new files") is `draft` while it runs, by
    // who queued it (round lineage §2.6); a round in review stays `paused`, its distribute too (the
    // two-step plan's §4); under the round's lock, taken above
    if (completingCreation && !distribute && !fromReview) Round.setStatus(round.getId, Round.Status.Draft, createdBy)
    // the previous rounds' rules and rating, read under their lock (RoundService.distributionSettings)
    val previous = if (round.previousIds.isEmpty) Nil else Round.findByIds(round.contestId, round.previousIds)
    val sourceVersion = if (listOnly || distribute) None else DistributionSource.currentSource(round.getId)
    jobs.enqueue(
      NewJob(
        kind = RoundDistributionHandler.Kind,
        contestId = Some(round.contestId),
        subjectType = Some(RoundDistributionHandler.SubjectType),
        subjectId = round.id,
        dedupeKey = Some(RoundDistributionHandler.dedupeKey(round.getId)),
        params = RoundDistributionHandler.jobParams(round, previous, mode, completingCreation, distributeAfter,
          fromReview = fromReview, reapply = reapply, topUpWaiting = topUpWaiting, startLogged = startLogged,
          topNChecked = topNChecked, sourceVersion = sourceVersion, titles = titles, listOnly = listOnly,
          extrasToContest = toContest.extras),
        state = state,
        progress = Progress(unit = Some("images")),
        createdBy = createdBy
      )
    ) match {
      case Right(job)   => job
      case Left(active) => throw AlreadyDistributing(active)
    }
  }

  /** The round's latest distribution job, if it ever had one. */
  def distributionJob(roundId: Long)(implicit session: DBSession): Option[Job] =
    JobJdbc.latestBySubjects(RoundDistributionHandler.Kind, RoundDistributionHandler.SubjectType, Seq(roundId))
      .get(roundId)

  /** Authorization is the caller's: only the round's contest's admins and root may call it
    * ([[controllers.RoundController.saveRound]] checks it), as it also reinstates a cancelled
    * creation.
    *
    * "Distribute new files": distributes to the round, in the background, the images that
    * qualify for it but aren't in it yet, and/or ("Add files") the files of a pasted list.
    * A failed distribution of the round is resumed instead (without the list); a running
    * one goes on. One given up after its attempts is not resumed ([[GivenUp]]): only the job
    * page's Retry does, once the cause is fixed.
    *
    * @param titles   a pasted list of files to add to the round, whatever its filters
    * @param newFiles also the images that qualify for the round; without, only the list
    *                 (but for a round still being created, which its filters must fill); a Commons category
    *                 source's category is read again, as a new version (R6b)
    * @param topUpWaiting also give out the files waiting for a juror (round-editing plan §7): the
    *                 distribute's `topup` pass after its `assign`. Alone (no new files, no list), only a
    *                 distribute is queued, on a distributed round (`distribution` > 0): no fill. Ignored
    *                 when a failed distribution is resumed instead ([[Resumed]]: the caller says so)
    */
  def distributeNewFiles(
      roundId: Long,
      createdBy: Option[Long] = None,
      titles: Seq[String] = Nil,
      newFiles: Boolean = true,
      topUpWaiting: Boolean = false,
      // "Also add these files to the contest's files" (R6a), for `titles`
      extrasToContest: Boolean = false
  ): DistributionStart = {
    // a round in review gets the new files only: distributing stays the review's action
    // (round-editing plan §6.2). A creation never completed keeps its intent: held in review
    // after its fill, or distributed after it (D4); a cancelled one is so reinstated (round
    // lineage decision 7), by `createdBy`. A distributed round gets them distributed after.
    def distributesAfter(round: Round, latest: Option[Job]) =
      if (round.inReview) false
      else if (round.distributing) RoundService.creationIntent(latest)
      else true
    // the round and the checks before queueing, in one read
    val (round, latest) = tx.read { implicit s =>
      val round = dao.findById(roundId).getOrElse(throw new NoSuchElementException(s"Round $roundId not found"))
      // not while a change of its files is half applied (R4: its source edit failed after saving it): its Retry first
      RoundJobGate.requireNotHalfApplied(round)
      val latest = distributionJob(roundId)
      latest match {
        case Some(j) if j.isActive => ()
        // a failed distribute (P3) is retried on its job page or by the review's Distribute, never
        // from here: in review "Distribute new files" only fills (round-editing plan §6.2)
        case Some(j) if retried(j) =>
          // not while a round leaving out its files is being distributed (refused: the form says so;
          // the job checks again as it runs)
          RoundDistributionHandler.requireNoExcluderBusy(round)
          // nor while a previous round is having a juror added (the job's onRetry refuses it too)
          if (!RoundDistributionHandler.listOnly(j)) RoundDistributionHandler.requireNoPreviousRebalance(round)
        case _ =>
          RoundDistributionHandler.previousRounds(round)
          RoundDistributionHandler.requireNoExcluderBusy(round)
          RoundDistributionHandler.excludedRounds(round)
          // the jurors only where the files go to them now: a fill held in review needs none yet
          if (distributesAfter(round, latest)) DistributeImages.checkJury(round, User.distributionJurors(roundId))
      }
      (round, latest)
    }
    latest match {
      case Some(j) if j.isActive => AlreadyRunning(j)
      case Some(j) if retried(j) =>
        jobs.retry(j.id, explicit = false) match {
          case Right(job)                                                             => Resumed(job)
          case Left(refused) if refused.messageKey == JobScheduler.AttemptsRefusedKey => GivenUp(j)
          // a rebalance of a previous round queued since the check above: its refusal, as the check's
          case Left(refused) if refused.messageKey == RoundDistributionHandler.PreviousRebalancing =>
            throw RoundDistributionHandler.ExcludeRoundsRefused(
              RoundDistributionHandler.ExcludeRoundsRefusal(refused.messageKey, refused.args),
              s"a previous round of round $roundId is having a juror added: distribute again when that has finished")
          // a source edit or a quorum change failed after its commit since the check above (the job's onRetry reads
          // it under the round's lock): its refusal, as the check's
          case Left(refused) if RoundJobGate.HalfAppliedKeys(refused.messageKey) =>
            throw RoundDistributionHandler.ExcludeRoundsRefused(
              RoundDistributionHandler.ExcludeRoundsRefusal(refused.messageKey, refused.args),
              s"round $roundId: a change of its files or tasks failed after saving it, retry it first")
          // read after the refused retry's transaction
          case Left(_) => AlreadyRunning(tx.read(implicit s => distributionJob(roundId)).getOrElse(j))
        }
      case _ =>
        val distributeAfter = distributesAfter(round, latest)
        // the top-up alone: a distribute (its `assign`, then `topup`), no fill reading new files
        val topUpOnly = topUpWaiting && !newFiles && titles.isEmpty
        if (topUpOnly)
          require(!round.distributing && round.distribution > 0,
            s"Round $roundId: no files to top up (not a distributed round of N > 0 jurors per file)")
        try {
          val reinstating = round.distributing && round.lifecycle == Round.Status.Cancelled
          // a distribution to the round's jurors (not a fill held in review): its start in the round's settings log, by
          // who asked, in this transaction after the round's lock (enqueueOrFail), with what was asked; its job (or the
          // distribute its fill queues) writes its end
          val logStart = createdBy.isDefined && (topUpOnly || distributeAfter)
          def started(queued: Job, asked: JsObject)(implicit session: DBSession): Job = {
            if (logStart)
              RoundChanges.event(round, createdBy, RoundChanges.Path.NewFiles,
                RoundChanges.job(queued.id) ++
                  Json.obj(RoundChanges.NewFilesAsked -> asked))
            queued
          }
          val job = WriteTx.write { implicit session =>
            if (topUpOnly)
              started(
                enqueueOrFail(round, completingCreation = false, createdBy,
                  mode = RoundDistributionHandler.Mode.Distribute,
                  topUpWaiting = true, startLogged = logStart),
                Json.obj("waiting" -> true))
            else {
              // a reinstated creation's status (cancelled to draft, by createdBy) in the round's settings
              // log (RoundChanges): read under the round's lock, before and after the queueing writes it,
              // for any creation not completed (a cancel committed after the read above included); an
              // unchanged status writes no entry
              var before: Option[RoundChanges.Snapshot] = None
              val listOnly = titles.nonEmpty && !newFiles && !round.distributing
              val toppingUp = topUpWaiting && distributeAfter && !round.distributing && round.distribution > 0
              val queued = enqueueOrFail(round, completingCreation = round.distributing, createdBy, titles,
                listOnly = listOnly,
                distributeAfter = distributeAfter, fromReview = round.inReview,
                // the waiting files are topped up by the distribute after the fill: only a distributed round's
                topUpWaiting = toppingUp, startLogged = logStart,
                // the round's own "Also add these files to the contest's files" is its stored setting (V123), which
                // the job reads: a Commons category read again keeps it
                toContest = RoundService.ToContest(extras = extrasToContest),
                underLocks = { s =>
                  before = if (round.distributing) RoundChanges.snapshot(roundId)(s).map(_._2) else None
                  // a Commons category source (R6b): its category read again, as a new version of the same source,
                  // so that its files added on Commons since are found; the fill lists and looks it up first
                  if (newFiles) for (by <- createdBy; (_, mode) <- DistributionSource.currentSource(roundId)(s)
                    if mode == RoundSourceSnapshot.CommonsCategory)
                    RoundSourceSnapshot.write(roundId, round.contestId, by, mode, None)(s)
                })
              for (b <- before; (r, after) <- RoundChanges.snapshot(roundId))
                RoundChanges.record(ContestChangeJdbc.RoundChanged, Some(b), r, after, createdBy,
                  RoundChanges.Path.Reinstate)
              // "Also add these files to the contest's files" for the extra files (R6a), as the queued job's params have
              // it: logged only with a job that does it, in its transaction (a refused or resumed distribution logs
              // nothing); what the job actually adds is logged by its `link` step (V123)
              val toContest = RoundService.ToContest.logged(queued)
              if (toContest.nonEmpty) RoundChanges.snapshot(roundId).foreach { case (r, now) =>
                RoundChanges.record(ContestChangeJdbc.RoundChanged, Some(now), r, now, createdBy, RoundChanges.Path.Edit,
                  actions = toContest)
              }
              started(queued,
                (if (listOnly) Json.obj() else Json.obj("files" -> true)) ++
                  (if (titles.nonEmpty) Json.obj("listed" -> titles.size) else Json.obj()) ++
                  (if (toppingUp) Json.obj("waiting" -> true) else Json.obj()))
            }
          }
          if (reinstating)
            logger.info(s"Round $roundId: reinstated from cancelled by user ${createdBy.orNull} (job ${job.id}, " +
              (if (distributeAfter) "distributed after its fill)" else "held for review after its fill)"))
          jobs.started(job.id)
          Started(jobs.current(job))
        } catch {
          case AlreadyDistributing(active) => AlreadyRunning(active)
        }
    }
  }

  /** The review page's Distribute (P3): the round's files given to its jurors, as a job of mode
    * `distribute`; the round opens to them when it ends. Only a round in review
    * ([[Round.inReview]], read under its lock) with no job queued or running.
    *
    * The jurors are chosen there (a round created for review may have none yet): `jurors` and
    * `distribution` (jurors per file, 0 for all), when given, replace the round's (its `round_user`
    * rows and `distribution`) under its lock, in the job's transaction; without them the round's
    * own. Refused ([[RoundService.ReviewDistribution.Refused]], nothing written) with no juror, more
    * jurors per file than jurors, a change of jurors once the round has a vote (a partial
    * distribution: Retry it instead), a change of jurors when the round's jurors are no longer those
    * the page showed (`shownJury`, [[RoundService.jurySignature]]: a juror added since would be
    * dropped), a re-apply of its filters not finished (failed or cancelled: its files half chosen),
    * or, unless `confirmPrevChanged`, previous rounds' votes changed since the fill (D18). The rating
    * posted with it (`rates`, `criteria`, `worstMark`) as [[RatingEdit]] decides it for this form
    * ([[RatingEdit.Form.Distribute]]).
    *
    * `details`: the texts for the jurors (directions, coordinator note, deadline) of the jurors form, written in the
    * same transaction after the checks; with the jurors per file and the rating, in the round's settings log
    * ([[RoundChanges.Path.Jurors]]): one entry of the distribution ([[RoundChanges.distributed]]: its jurors and jurors
    * per file), whether or not a setting changed, by `createdBy`; none when refused.
    */
  def distributeReviewed(
      roundId: Long,
      createdBy: Option[Long],
      jurors: Option[Seq[Long]] = None,
      distribution: Option[Int] = None,
      confirmPrevChanged: Boolean = false,
      shownJury: Option[String] = None,
      rates: Option[Rates] = None,
      averageRule: Option[AverageRule] = None,
      criteria: Option[Seq[Long]] = None,
      worstMark: Option[Boolean] = None,
      shownRating: Option[String] = None,
      details: Option[RoundService.Details] = None
  ): RoundService.ReviewDistribution =
    // the round and the contest's jurors among those posted, deleted accounts left out (as the picker lists them), in
    // one read before the transaction
    tx.read { implicit s =>
      dao.findById(roundId).map(round =>
        round -> jurors.map(ids =>
          User.loadJurors(round.contestId, ids).filter(_.deletedAt.isEmpty).distinct.sortBy(_.getId)))
    } match {
      case None                  => RoundService.ReviewDistribution.NotInReview
      case Some((round, chosen)) =>
        try {
          // the round as read in the transaction, its previous rounds locked with it (enqueueOrFail, id
          // order); read again under the locks: changed in between (a re-apply ending), once more
          def attempt(left: Int): Job =
            try WriteTx.write { implicit session =>
                val fresh = dao.findById(roundId).getOrElse(throw NotInReviewRefused)
                val perFile = distribution.getOrElse(fresh.distribution)
                enqueueOrFail(fresh.copy(distribution = perFile), completingCreation = true, createdBy,
                  mode = RoundDistributionHandler.Mode.Distribute, requireInReview = true,
                  // its entry below is written by an account only (RoundChanges.record)
                  startLogged = createdBy.isDefined,
                  // in the round's settings log (RoundChanges): one entry of the distribution, by who pressed Distribute,
                  // with its jurors and jurors per file, whether or not a setting changed, and the settings it changes,
                  // read before and after them in this transaction under the round's lock
                  underLocks = { s =>
                    val before = createdBy.flatMap(_ => RoundChanges.snapshot(roundId)(s)).map(_._2)
                    // the round's first distribute (its setup): this form's settings were first chosen here, so the entry
                    // reads them as chosen, not as changed from a new round's placeholders (a yes/no rating). A plain read
                    // of the round's jobs under its lock, as enqueueOrFail's of the active one: no lock taken
                    val atSetup = JobJdbc.latestOfSubjectWithMode(RoundDistributionHandler.Kind,
                      RoundDistributionHandler.SubjectType, roundId, RoundDistributionHandler.Mode.Distribute)(
                      s).isEmpty
                    val jurorCount = reviewJury(fresh, chosen, perFile, confirmPrevChanged, shownJury)(s)
                    val current = dao.findById(roundId).getOrElse(throw NotInReviewRefused)
                    val oldCriteria = RoundCriterion.idsOf(roundId)(s)
                    if (shownRating.exists(_ != RoundService.ratingSignature(current, oldCriteria)))
                      throw ReviewRefused(RoundService.RatingChangedKey, Nil)
                    // the vote type and highest rate, the criteria and the worst mark: RatingEdit's rule, as the
                    // jurors form's Distribute reads it
                    val edit = RatingEdit.plan(RatingEdit.Form.Distribute, current, oldCriteria,
                      RatingEdit.Posted(rates, criteria, worstMark))
                    // the rating, and the criteria the jurors form changes with it, refused by the rating's rule read
                    // under the round's lock (RoundService.ratingChangeRefusal: a cast vote, a later round taking its
                    // files; the rows of rate 0 of a distribution that didn't finish are no votes), with its reason:
                    // its key and arguments, which the page translates into round.rates.locked
                    // (RoundEditState.refusalText). The criteria's own lock (RoundCriterion.updateIn) follows
                    if (edit.ruleApplies) RoundService.ratingChangeRefusal(current)(s).foreach(e =>
                      throw ReviewRefused(RoundService.RatesLockedKey, e.key +: e.args))
                    if (edit.criteriaChanged) {
                      Criterion.validationError(edit.criteria, edit.rated,
                        ids => CriterionJdbc.existing(ids)(s)).foreach(key =>
                        throw ReviewRefused(key, Seq("1", Criterion.MaxPerRound.toString)))
                      RoundCriterion.updateIn(roundId, edit.criteria)(s).left.foreach(r =>
                        throw ReviewRefused(r.messageKey, Nil))
                    }
                    if (edit.worstMarkRefused) throw ReviewRefused(RoundService.WorstMarkRatedOnly, Nil)
                    if (edit.ratingChanged) Round.updateRates(roundId, edit.rates)(s)
                    // its score rule, read by a round taking its files (decision Q2): refused while a change to that
                    // round is half applied (a plain read: those rounds aren't in this distribution's locks)
                    if (averageRule.exists(_ != current.averageRule))
                      RoundJobGate.scoreRuleRefusal(current,
                        Round.findByContestIn(current.contestId)(s))(s)
                        .foreach(e => throw ReviewRefused(e.key, e.args))
                    if (averageRule.isDefined || edit.worstMark != current.worstMark)
                      Round.updateRound(roundId,
                        current.copy(averageRule = averageRule.getOrElse(current.averageRule),
                          worstMark = edit.worstMark))(
                        s)
                    // the texts for the jurors (the setup steps plan D2): saved with the distribution, in its
                    // transaction under the round's lock, after the checks that refuse it (a refusal saves none)
                    details.foreach(d => Round.setDetails(roundId, d.directions, d.coordinatorNote, d.deadline)(s))
                    // last, after every check that refuses it (a refusal, an exception, rolls all back: no entry)
                    for (b <- before; (r, after) <- RoundChanges.snapshot(roundId)(s))
                      RoundChanges.record(ContestChangeJdbc.RoundChanged, Some(b), r, after, createdBy,
                        RoundChanges.Path.Jurors,
                        extra = RoundChanges.distributed(jurorCount, r.distribution, atSetup,
                          // at the first distribute, its rating settings stated whether changed or kept
                          if (atSetup) RoundChanges.chosenAtSetup(r, after) else Nil))(
                        s)
                  })
              }
            catch {
              case StaleRound if left > 0 => attempt(left - 1)
            }
          val job = attempt(1)
          logger.info(s"Round $roundId: distributing its reviewed images (job ${job.id}), by user ${createdBy.orNull}")
          jobs.started(job.id)
          RoundService.ReviewDistribution.Started(
            jobs.current(job))
        } catch {
          case AlreadyDistributing(active) => RoundService.ReviewDistribution.Running(active)
          case NotInReviewRefused          => RoundService.ReviewDistribution.NotInReview
          case ReviewRefused(key, args)    => RoundService.ReviewDistribution.Refused(key, args)
          // read after the write transaction rolled back
          case StaleRound =>
            tx.read(implicit s => distributionJob(roundId)).fold[RoundService.ReviewDistribution](
              RoundService.ReviewDistribution.NotInReview
            )(
              RoundService.ReviewDistribution.Running(_))
          // a previous round having a juror added (its rebalance would fail on the freeze)
          case refused: RoundDistributionHandler.ExcludeRoundsRefused =>
            RoundService.ReviewDistribution.Refused(refused.refusal.key, refused.refusal.args)
        }
    }

  /** Under the round's lock, before its distribute is queued: the jurors it goes to (`chosen`, else
    * the round's), refused ([[ReviewRefused]]) as [[distributeReviewed]] says, then the chosen ones
    * and `perFile` written. Returns how many jurors it goes to (the change log's entry says it).
    */
  private def reviewJury(locked: Round, chosen: Option[Seq[User]], perFile: Int, confirmPrevChanged: Boolean,
      shownJury: Option[String])(implicit session: DBSession): Int = {
    val roundId = locked.getId
    val round = dao.findById(roundId).getOrElse(throw NotInReviewRefused)
    // what enqueueOrFail locked and freezes must be the round's now
    if (round.previousIds != locked.previousIds) throw StaleRound
    val number = round.number.toString
    // a re-apply that didn't finish (failed or cancelled) left its filters saved and its files half
    // chosen: re-apply again or Retry it first (an active one is refused as running)
    RoundService.latestJob(round).filter(j => RoundDistributionHandler.reapplyMode(j) && !j.isDone && !j.isActive)
      .foreach(_ => throw ReviewRefused(ReapplyUnfinishedKey, Seq(number)))
    val stored = User.distributionJurors(roundId).sortBy(_.getId)
    val jury = chosen.getOrElse(stored)
    if (jury.isEmpty) throw ReviewRefused(NoJurorsKey, Seq(number))
    if (perFile < 0 || perFile > jury.size)
      throw ReviewRefused(TooManyPerFileKey, Seq(perFile.toString, jury.size.toString))
    val changed = chosen.exists(_.flatMap(_.id) != stored.flatMap(_.id)) || perFile != round.distribution
    // the page showed other jurors than the round has now (a juror added since): its picker would drop them
    if (chosen.exists(_.flatMap(_.id) != stored.flatMap(_.id)) && shownJury.exists(
        _ != RoundService.jurySignature(roundId)))
      throw ReviewRefused(JurorsChangedKey, Seq(number))
    // a partial distribution (a failed or cancelled distribute) gave files to the jurors: they stay
    if (changed && RoundImageJdbc.hasVotes(roundId)) throw ReviewRefused(JurorsLockedKey, Seq(number))
    if (!confirmPrevChanged && RoundService.prevChanged(round)) throw ReviewRefused(PrevChangedKey, Seq(number))
    // every juror the distribute goes to, chosen on the page or the round's own (a page without the jurors, or
    // the same ones), their users rows share-locked and re-checked (A-4), then their memberships: one retired, or
    // no longer a juror of the contest ("No role"), since the page was read refuses the review's jury as changed
    // (shown again without them); a role change meanwhile waits for this transaction
    val juryIds = jury.flatMap(_.id)
    if (User.lockLiveJurors(round.contestId, juryIds).size != juryIds.distinct.size)
      throw ReviewRefused(JurorsChangedKey, Seq(number))
    chosen.filter(_ => changed).foreach { users =>
      val ids = users.flatMap(_.id)
      // an account in a join (J-2) is added to no round: read after the shared lock, which the
      // join's start takes exclusively
      AccountJoinJdbc.joining(ids).headOption.foreach(id => throw ReviewRefused(JoiningKey, Seq(number, id.toString)))
      sql"DELETE FROM round_user WHERE round_id = $roundId AND user_id NOT IN ($ids)".update()
      users.foreach { u =>
        sql"""INSERT INTO round_user (user_id, round_id, role, active)
              VALUES (${u.getId}, $roundId, ${u.contestRole.getOrElse(User.JURY_ROLE)}, TRUE)
              ON DUPLICATE KEY UPDATE active = TRUE""".update()
      }
    }
    if (perFile != round.distribution)
      sql"UPDATE round SET distribution = $perFile, created_at = created_at WHERE id = $roundId".update()
    if (changed)
      logger.info(s"Round $roundId: jurors set on its review to ${jury.flatMap(_.id).mkString(",")}, $perFile per file")
    jury.size
  }

  /** "Re-apply filters" (P3-5): the round held in review gets the filters of `updated` (the round
    * form's), and a `fill` job in re-apply mode: the round's `fill` files that no longer pass are
    * deleted (D16), the new matches added, a top-N ranked again from scratch (D17); the round stays
    * in review. Only the filters of `updated` are taken (the settings that choose files,
    * [[Round.updateFilters]]'s); the rest stays the stored round's. Under the round's lock (and its
    * new previous rounds', in id order):
    * refused unless it is in review with no job ([[RoundService.ReviewDistribution.NotInReview]],
    * [[RoundService.ReviewDistribution.Running]]) and no vote; previous rounds of another contest, of
    * mixed rating, the round itself or a round taking files from it are refused before anything is
    * written; so are filters that don't fit the round's source ([[RoundService.sourceRefusal]]): the posted one
    * (`explicitSource`), else the recorded one (a form without the source choice; a round with none takes them as
    * before). Authorization is the caller's: the round's contest's admins and root (D20).
    *
    * @param titles a pasted list of files ("Add files"), added after the filters' files
    * @param alsoWrite the caller's other writes of the round, under its lock: done only if the re-apply
    *                  is queued
    */
  def reapplyFilters(updated: Round, createdBy: Option[Long], titles: Seq[String] = Nil,
      alsoWrite: DBSession => Unit = _ => (), topImagesBasis: Option[JsObject] = None,
      explicitSource: Option[String] = None,
      sourceList: Option[String] = None,
      toContest: RoundService.ToContest = RoundService.ToContest()): RoundService.ReviewDistribution =
    // the round and the checks before the transaction, in one read
    tx.read { implicit s =>
      dao.findById(updated.getId).map { stored =>
        // not while a change of its files is half applied (R4): its settings must stay as that change saved them
        RoundJobGate.requireNotHalfApplied(stored)
        // a list round whose creation's fill failed: not in review, but its list may be checked and
        // applied again (its creation completes as a re-apply's fill does, held in review)
        val failedCreation = !stored.inReview && RoundService.failedListCreation(stored)
        // the upload-date rule as the re-apply's form resolved it (V121); not part of withFilters, whose callers each
        // take a window of their own (the source preview its posted one, R4's apply the preview's)
        val canonical = RoundService.withFilters(stored, updated).copy(uploadWindow = updated.uploadWindow)
          .withFixedCategories.withCanonicalCategoryRule
        // previous rounds of its contest, one rating (refused by a requirement, which the form shows)
        (stored, failedCreation, canonical, RoundDistributionHandler.previousRounds(canonical))
      }
    } match {
      case None                                                  => RoundService.ReviewDistribution.NotInReview
      case Some((stored, failedCreation, canonical, prevRounds)) =>
        val roundId = stored.getId
        // as at creation, only rounds created before it: never itself, nor a round taking files from it
        if (canonical.previousIds.exists(_ >= roundId))
          RoundService.ReviewDistribution.Refused(PreviousSelfKey, Seq(stored.number.toString))
        else {
          val configured = canonical.withExplicitTopOrder(prevRounds.exists(_.isBinary))
          try {
            val job = WriteTx.write { implicit session =>
              // the new previous rounds are locked and frozen while it runs; the old ones were released
              // at the fill's end (D18) and aren't read
              enqueueOrFail(configured,
                completingCreation = true, createdBy, titles, fromReview = !failedCreation,
                requireInReview = !failedCreation, reapply = true,
                topNChecked = topImagesBasis.isDefined, toContest = toContest,
                underLocks = { s =>
                  // read again under the round's lock
                  if (failedCreation && !Round.findById(roundId).exists(RoundService.failedListCreation(_)(s)))
                    throw NotInReviewRefused
                  // D16: no file is deleted once the round has a vote
                  if (RoundImageJdbc.hasVotes(roundId)(s))
                    throw ReviewRefused(ReapplyVotedKey, Seq(stored.number.toString))
                  // none posted (a form without the choice: an older page, a hand-made request) on a round with a recorded
                  // source: the filters checked against that source by the choice's rules (its list as recorded),
                  // refused with the key the form shows. A round without one (from before V117) takes them as before:
                  // its source is what its settings establish (RoundSourceSnapshot.legacyMode)
                  val recorded = if (explicitSource.isDefined) None else DistributionSource.currentSource(roundId)(s)
                  recorded.flatMap { case (_, mode) => RoundService.sourceRefusal(mode, configured) }
                    .foreach(key => throw ReviewRefused(key, Nil))
                  // a source chosen on the form: a new version (a list's text checked again by this fill, its
                  // held files reconsidered); none (a form without the choice): the round's own stays
                  explicitSource.foreach { mode =>
                    if (!RoundService.validSource(Some(mode), sourceList, configured, createdBy))
                      throw RoundService.SourceRefused()
                    RoundSourceSnapshot.write(roundId, configured.contestId, createdBy.get, mode, sourceList)(s)
                  }
                  // none posted on a Commons category round whose categories change (R6b, review of #263): its version
                  // lists the old ones, so the new ones are read as a new version, as the source choice would; a rule
                  // with no category to take refused, as that choice is (sourceRefusal, above, has already refused one
                  // with no category or with previous rounds: validSource below fails now only without an account)
                  if (recorded.exists(_._2 == RoundSourceSnapshot.CommonsCategory) &&
                      Round.findById(roundId)(s).exists(now =>
                        RoundSourceSnapshot.intakeCategories(now) != RoundSourceSnapshot.intakeCategories(
                          configured))) {
                    if (!RoundService.validSource(Some(RoundSourceSnapshot.CommonsCategory), None, configured, createdBy))
                      throw RoundService.SourceRefused()
                    RoundSourceSnapshot.write(roundId, configured.contestId, createdBy.get,
                      RoundSourceSnapshot.CommonsCategory,
                      None)(s)
                  }
                  // what the filters and the caller's writes change, in the round's settings log
                  // (RoundChanges), committed only with them and the job; "Also add" for the extra files as the job's
                  // params will have it
                  RoundChanges.logged(roundId, createdBy, ContestChangeJdbc.RoundFiltersReapplied,
                    RoundChanges.Path.Reapply, topImagesBasis,
                    actions = toContest.logged(extras = titles.nonEmpty)) {
                    Round.updateFilters(roundId, configured)(s)
                    // "Also add these files to the contest's files" (V123), with the source chosen on the form: on only
                    // for a File list or a Commons category; a form without the choice keeps the round's
                    explicitSource.foreach(mode =>
                      Round.setAlsoToContest(roundId, RoundService.alsoToContest(toContest, Some(mode)))(s))
                    // the caller's other changes (the form's name, score rule), committed only with the job
                    alsoWrite(s)
                  }(s)
                })
            }
            logger.info(s"Round $roundId: filters re-applied in review (job ${job.id}), by user ${createdBy.orNull}")
            jobs.started(job.id)
            RoundService.ReviewDistribution.Started(
              jobs.current(job))
          } catch {
            case AlreadyDistributing(active)   => RoundService.ReviewDistribution.Running(active)
            case NotInReviewRefused            => RoundService.ReviewDistribution.NotInReview
            case ReviewRefused(key, args)      => RoundService.ReviewDistribution.Refused(key, args)
            case _: RoundService.SourceRefused =>
              RoundService.ReviewDistribution.Refused(RoundService.SourceRefusedKey, Nil)
          }
        }
    }

  /** [[distributeNewFiles]], waiting for it (scripts, tests).
    *
    * @return the number of images this call distributed (0 if it found a distribution
    *         already running, which it waited for)
    */
  def distributeNewImages(roundId: Long): Int = {
    val start = distributeNewFiles(roundId)
    val done = jobs.await(start.job.id)
    checkFinished(roundId, awaitWithFollowUp(roundId, start.job.id))
    start match {
      case _: AlreadyRunning => 0
      case _                 => RoundDistributionHandler.imagesAdded(done).toInt
    }
  }

  /** The job, waited for, and then the distribute its fill queued as it ended (D4), if any. */
  private def awaitWithFollowUp(roundId: Long, jobId: Long): Job = {
    val done = jobs.await(jobId)
    // read after the job's end committed
    if (done.isDone && RoundDistributionHandler.distributeAfter(done))
      tx.read(implicit s => distributionJob(roundId)).filter(_.id > jobId).fold(done)(next => jobs.await(next.id))
    else done
  }

  private def checkFinished(roundId: Long, job: Job): Unit =
    if (!job.isDone)
      throw RoundDistributionFailed(roundId, job.failure.fold(s"the distribution is ${job.status}")(_.describe))

  /** "Count new files": the number of images [[distributeNewFiles]] would add now. */
  def newFilesCount(roundId: Long): Long = distribution.countNew(roundId)

  /** [[newFilesCount]] with the candidates not checked for a date rule yet (V121). */
  def newFilesDetail(roundId: Long): RoundDistributionHandler.NewFiles = distribution.countNewDetail(roundId)

  /** The round form's cut picker (regional winners plan §10.4) of `round` (a stored round, or the
    * form's settings as posted): the files its cut would take from now, ranked as its distribution
    * ranks them, with the candidate cuts of the main round's window and the form's `chosen` N. Ranked
    * without the round's score threshold (`prevMinAvgRate`): it is the cut itself (decided 2026-11-26).
    * `skipDqOf`: a re-apply's round, whose disqualified files take no place. None without previous
    * rounds. Read only; may read Commons (a category filter's files), as "Count new files" does.
    */
  def cutPicker(round: Round, chosen: Option[Int], skipDqOf: Option[Long] = None,
      includeVoteChoices: Boolean = false): Option[CutPicker] = {
    val canonical = round.copy(prevMinAvgRate = None).withFixedCategories.withCanonicalCategoryRule
    // no file kept whole: the control shows no file (decided 2026-11-26: no cut gallery)
    distribution.topNRanking(canonical, keep = 0, skipDqOf, includeVoteChoices).map { ranking =>
      // the previous rounds' criteria and jurors in one read, after the ranking (which reads in its own and may call
      // Commons)
      val (prev, ranges) = tx.read { implicit s =>
        // a criteria round's criteria: its score range and its files' scores are their sums
        val prev = ranking.prevRounds.map { p =>
          if (!p.hasCriteria) p
          else {
            val ids = RoundCriterion.idsOf(p.getId)
            p.copy(criterionIds = ids, criteriaCount = ids.size.max(1))
          }
        }
        // the jurors per file, else the round's jurors with a vote row
        (prev,
          prev.filterNot(_.isBinary).map(p =>
            CutPicker.range(p, if (p.distribution > 0) p.distribution.toLong else VoteJdbc.allJurors(p.getId))))
      }
      CutPicker.build(ranking.copy(prevRounds = prev), ranges, chosen)
    }
  }

  /** Whether the picker's cuts of `round` may be shown in its previous round's rating view, to `viewer`
    * ([[CutPicker.viewable]] and the data it can't see, [[RoundDistributionHandler.cutViewData]]): the
    * caller adds the viewer's rule (GalleryService.othersVotesVisible).
    */
  def cutViewable(round: Round, picker: CutPicker, skipDqOf: Option[Long])(implicit session: DBSession): Boolean =
    CutPicker.viewable(round, picker.ranking) &&
      picker.ranking.prevRounds.headOption.flatMap(_.id).exists(id =>
        RoundDistributionHandler.cutViewData(id, skipDqOf, picker.ranking))

  /** The round's previous rounds, in its order, looked up in the round's own contest
    * only: another contest's rounds would be frozen and their images copied. An id not
    * found there is left out, which the callers' "not all found" check rejects.
    */
  def previousRounds(round: Round)(implicit session: DBSession): Seq[Round] =
    if (round.previousIds.isEmpty) Nil
    else {
      val found = dao.findByIds(round.contestId, round.previousIds)
      round.previousIds.flatMap(id => found.find(_.id.contains(id)))
    }

  /** The round statistics page's numbers ([[RoundService.roundStat]]). */
  def getRoundStat(roundId: Long, round: Round, withDeletedFiles: Boolean = false)(implicit
      session: DBSession): RoundStat =
    RoundService.roundStat(dao, roundId, round, withDeletedFiles)

  /** Starts or stops a round (and stops `prevRoundIds`, logged for `by` like the round's own change, RoundJurorChanges). A frozen round takes the change
    * when its distribution ends; a round still being created can't be started.
    *
    * @return false if the round can't be started: it is still being distributed
    */
  def setCurrentRound(prevRoundIds: Seq[Long], round: Round, by: Option[Long] = None): Boolean = {
    logger.info(
      s"Setting current round ${if (prevRoundIds.nonEmpty) s"from ${prevRoundIds.mkString(", ")}" else ""} to ${round.getId}"
    )

    prevRoundIds.foreach(rId => Round.setActiveGuarded(rId, active = false, by))
    Round.setActiveGuarded(round.getId, active = round.active, by)
  }

  /** The Rounds page's Start or Stop of a round ([[Round.setActiveOutcome]]): done, saved for the end of the job of
    * its own that holds it (F11), or refused (being created, its contest retired).
    */
  def startOrStop(roundId: Long, active: Boolean, by: Option[Long]): Round.StartStop = {
    val outcome = Round.setActiveOutcome(roundId, active, by)
    logger.info(s"Round $roundId ${if (active) "start" else "stop"}: $outcome")
    outcome
  }
}

object RoundService {
  final case class SourceRefused() extends RuntimeException

  /** A round's texts for its jurors (V119) as a form posted them, as stored ([[Round.detailText]]): its directions,
    * coordinator note and informational deadline. The jurors form saves them with its Distribute while the round is
    * being set up ([[RoundService.distributeReviewed]], the setup steps plan D2).
    */
  final case class Details(directions: Option[String], coordinatorNote: Option[String],
      deadline: Option[LocalDate])

  /** "Also add these files to the contest's files" (R6a, the maintainer's decision of 2026-11-30), each
    * unticked by default: `list`, the round's stored setting (V123, the workflow review's Q7a: every search for its
    * files links every round file from outside the contest, [[RoundDistributionHandler.alsoToContestOn]]), for a File
    * list or a Commons category source; `extras`, an add's extra files ("Add files"), linked by the job that admits
    * them ([[RoundDistributionHandler.ExtrasToContestParam]]).
    */
  final case class ToContest(list: Boolean = false, extras: Boolean = false) {

    /** The change log's entry of the extra files' choice (R6a), if it applies: extra files given. The round's setting
      * is a setting of its own ([[RoundChanges.AlsoToContestField]]).
      */
    def logged(extras: Boolean): Seq[(String, JsValue, JsValue)] =
      if (this.extras && extras) Seq(RoundChanges.action(RoundChanges.ToContestFields(1))) else Nil
  }

  object ToContest {

    /** The change log's entry of a queued job's extra files' choice, as its params have it. */
    def logged(job: Job): Seq[(String, JsValue, JsValue)] =
      ToContest(extras = (job.params \ RoundDistributionHandler.ExtrasToContestParam).asOpt[Boolean].contains(true))
        .logged(extras = true)
  }

  /** The round's stored "Also add these files to the contest's files" (V123) for the posted choice and source `mode`:
    * on only when ticked with a File list or a Commons category source ([[RoundSourceSnapshot.Checked]]).
    */
  def alsoToContest(toContest: ToContest, mode: Option[String]): Boolean =
    toContest.list && mode.exists(RoundSourceSnapshot.Checked)

  /** `stored` with the settings that choose a round's files taken from `edited` ([[Round.updateFilters]]'
    * columns), the rest kept: the merge of "Re-apply filters", of the source preview of a distributed
    * round (R2b, [[services.distribution.SourcePreview]]) and of applying such a change (R4). Not
    * "Leave out conflicts of interest", the jurors or the rating, which keep their own actions.
    */
  def withFilters(stored: Round, edited: Round): Round =
    stored.copy(previous = edited.previous, prevSelectedBy = edited.prevSelectedBy,
      prevRejectedBy = edited.prevRejectedBy, prevRejectedMode = edited.prevRejectedMode,
      prevMinAvgRate = edited.prevMinAvgRate, category = edited.category, excludeCategory = edited.excludeCategory,
      categoryClause = edited.categoryClause, regions = edited.regions, minImageSize = edited.minImageSize,
      minMpx = edited.minMpx, monuments = edited.monuments, topImages = edited.topImages,
      topBinaryOrder = edited.topBinaryOrder, specialNomination = edited.specialNomination,
      mediaType = edited.mediaType, excludeRounds = edited.excludeRounds)

  /** The settings a distribution job records with its params (`params.settings`): for the record, and
    * the previous rounds' rules and rejected-by mode, which the job reads from here
    * ([[RoundDistributionHandler.jobAverageRules]], [[RoundDistributionHandler.jobRejectedMode]]).
    * `previous`: the round's previous rounds, read by the caller (under their lock, when queueing).
    * The top-N's order and the rejected-by filter only where they apply: from a yes/no previous
    * round, and the rejected-by from a rated one without criteria too (its ✗, whether its option is
    * on now or not): from any such previous round, as the job and the form have it.
    */
  def distributionSettings(round: Round, previous: Seq[Round]): JsObject = {
    val binaryPrevious = previous.exists(_.isBinary)
    val rejectingPrevious = previous.exists(_.rejects)
    // the rule a rated previous round scores its files by (V90): the distribution ranks and filters by
    // this one, whatever the round's rule is changed to later
    val prevAverageRule = round.previousIds.headOption.flatMap(id => previous.find(_.id.contains(id)))
      .filterNot(_.isBinary).map(_.averageRule.param)
    // and each rated previous round's, by its id: a file of one of them is scored by that round's rule
    // (triage R196-1; RoundDistributionHandler.jobAverageRules)
    val prevAverageRules = JsObject(previous.filterNot(_.isBinary).flatMap(p =>
      p.id.map(id =>
        id.toString -> JsString(p.averageRule.param))))
    val topOrder = round.topImages.filter(_ => binaryPrevious).map(_ => round.topOrderParam)
    // "only" whatever the sources, as the job applies it (the form refuses a filter without one)
    val rejectedBy = round.rejectedByFilter.filter(_ =>
      rejectingPrevious || (previous.nonEmpty && round.prevRejectedMode == RejectedMode.Only))
    Json.obj(
      "previous" -> round.previous,
      "distribution" -> round.distribution,
      "prevSelectedBy" -> round.selectedByFilter,
      "prevRejectedBy" -> rejectedBy,
      "prevRejectedMode" -> rejectedBy.map(_ => round.prevRejectedMode.param),
      "prevMinAvgRate" -> round.prevMinAvgRate,
      "topImages" -> round.topImages,
      "topBinaryOrder" -> topOrder,
      "prevAverageRule" -> prevAverageRule,
      "prevAverageRules" -> prevAverageRules,
      "regions" -> round.regions,
      "monuments" -> round.monuments,
      "category" -> round.category,
      "excludeCategory" -> round.excludeCategory,
      "categoryClause" -> round.categoryClause,
      "minMpx" -> round.minMpx,
      "minImageSize" -> round.minImageSize,
      "mediaType" -> round.mediaType,
      "specialNomination" -> round.specialNomination,
      // "Leave out files that are in round(s)" (V95); the job reads the round's
      "excludeRounds" -> round.excludeRounds
    )
  }

  /** The settings that decide which files a round has, canonical (R2b plan §5): a distribution's
    * ([[distributionSettings]]) plus "Leave out conflicts of interest" and the file source's mode,
    * which those lack (the first changes the preview's conflict-of-interest category). Sets are kept
    * in one order (the rounds left out sorted; the regions as the fill reads them, [[Round.regionIds]]: split
    * on commas, nothing trimmed or dropped, then sorted), so the same settings always give the same text and
    * settings that filter differently never do. The source preview's job params and its fingerprint use this one
    * definition ([[services.SettingsHash.of]]).
    */
  def canonicalSettings(round: Round, previous: Seq[Round], sourceMode: Option[String]): JsObject = {
    val regions = round.regions.map(_ => round.regionIds.distinct.sorted)
    // the upload-date rule as applied (V121): its mode, window and zone, so that a changed rule or window
    // makes a preview stale
    val upload = round.uploadWindow.fold[JsValue](JsNull)(w =>
      Json.obj("mode" -> w.mode, "startMs" -> w.startMs, "endMs" -> w.endMs, "zone" -> w.zone.getId))
    SettingsHash.canonical(distributionSettings(round, previous) ++
      Json.obj("excludeRounds" -> round.excludeRounds.distinct.sorted, "regions" -> regions,
        "excludeCoi" -> round.excludeCoi, "sourceMode" -> sourceMode, "uploadWindow" -> upload))
      .as[JsObject]
  }

  /** The numbers of a round's statistics (the statistics page, the edit page's stat table, GraphQL's
    * `roundStat`): each juror's votes by rate, the round's files, a binary round's files by rate.
    *
    * @param withDeletedFiles count the round's files deleted on Commons too: only the
    *                         statistics page (and GraphQL) shows them, not the edit page's stat table
    */
  def roundStat(dao: RoundRepo, roundId: Long, round: Round, withDeletedFiles: Boolean = false)(implicit
      session: DBSession): RoundStat = {
    val rounds = dao.findByContest(round.contestId)

    val statRows: Seq[RoundStatRow] = dao.roundUserStat(roundId)

    val byJuror: Map[Long, Seq[RoundStatRow]] =
      statRows.groupBy(_.juror).filter { case (juror, rows) =>
        rows.map(_.count).sum > 0
      }

    val byUserCount = byJuror.view.mapValues(_.map(_.count).sum).toMap

    val byUserRateCount = byJuror.view.mapValues { v =>
      v.groupBy(_.rate)
        .view
        .mapValues {
          _.headOption.map(_.count).getOrElse(0)
        }
        .toMap
    }.toMap

    // a binary round's files with at least one vote of each rate: the stat table's footer
    val totalByRate =
      if (round.isBinary) dao.imageCountsByRate(roundId) else Map.empty[Int, Int]
    // the round's files and those deleted on Commons, its memberships and the contest's members
    val total = RoundImageCounts.get(Seq(roundId))(ImageJdbc.imageCountByRounds).getOrElse(roundId, 0)
    val (deletedFiles, deletedCounted) = if (withDeletedFiles) ImageJdbc.roundDeletedFileCounts(roundId) else (0, 0)
    val roundUsers = RoundUser.byRoundId(roundId).groupBy(_.userId)
    val members = User.findByContest(round.contestId)
    val jurors = members
      .filter(_.id.exists(byUserCount.contains))
      .map(u => u.copy(active = roundUsers.get(u.getId).flatMap(_.headOption.map(_.active))))

    RoundStat(jurors, round, rounds, byUserCount, byUserRateCount, total, totalByRate, deletedFiles, deletedCounted)
  }

  /** enqueueOrFail's refusal of a distribute of a round not in review (read under its locks). */
  private case object NotInReviewRefused extends RuntimeException("not in review", null, false, false)

  /** distributeReviewed's round changed between its read and its locks: read again. */
  private case object StaleRound extends RuntimeException("stale round", null, false, false)

  /** A review action refused under the round's lock: its message key and arguments. */
  private final case class ReviewRefused(key: String, args: Seq[String])
      extends RuntimeException(key, null, false, false)

  /** Distribute refused: the round has no juror (chosen, or its own). */
  val NoJurorsKey = "round.review.distribute.no.jurors"

  /** Distribute refused: more jurors per file than jurors. */
  val TooManyPerFileKey = "round.review.distribute.too.many.per.file"

  /** Distribute refused: the round's jurors changed since the page showed them (M1 of the review). */
  val JurorsChangedKey = "round.review.distribute.jurors.changed"

  /** A chosen juror's account is in an account join (J-2): no round_user row for it meanwhile. */
  val JoiningKey = "round.review.distribute.joining"

  /** Distribute refused: a re-apply of the filters failed or was cancelled. */
  val ReapplyUnfinishedKey = "round.review.distribute.reapply.unfinished"

  /** Distribute refused: the jurors changed after a partial distribution gave them files. */
  val JurorsLockedKey = "round.review.distribute.jurors.locked"

  /** Distribute refused: previous rounds' votes changed since the fill, not confirmed (D18). */
  val PrevChangedKey = "round.review.prev.changed.confirm"

  /** Re-apply refused: the round has a vote (D16). */
  val ReapplyVotedKey = "round.reapply.voted"

  /** Re-apply refused: the round itself, or one taking files from it, as a previous round. */
  val PreviousSelfKey = "round.reapply.previous.self"

  /** The round's latest distribution job, if any. */
  def latestJob(round: Round)(implicit session: DBSession): Option[Job] =
    JobJdbc.latestBySubjects(RoundDistributionHandler.Kind, RoundDistributionHandler.SubjectType, Seq(round.getId))
      .get(round.getId)

  /** A source chosen without what it needs (a list with no file name, a category or previous round
    * missing), or by no account.
    */
  val SourceRefusedKey = "round.source.mode.required"

  /** Whether the source chosen on the form fits the round: "all" and "list" without previous rounds, a
    * category with an including category rule and no previous rounds ("all" without one), "previous" with
    * them; a Commons category (R6b) as a category; a list
    * with a line naming a file, within its limits. None: a form without the choice (legacy).
    */
  def validSource(mode: Option[String], list: Option[String], round: Round, by: Option[Long]): Boolean =
    mode.forall(_ => by.isDefined) && mode.forall(m =>
      sourceRefusal(m, round).isEmpty &&
        (m != "list" || list.exists(l => RoundSourceSnapshot.readable(l) && !RoundSourceSnapshot.tooLong(l))))

  /** Why source `mode` doesn't fit the round's settings, as the message key the round form shows for it; None if it
    * fits ([[validSource]]'s rules): "all", "category", a Commons category and "list" take no previous rounds; "all"
    * no category the round only takes files from, "category" and a Commons category (R6b: the categories whose files
    * the fill lists on Commons, `Round.withFixedCategories` names them as such) need one; "previous" needs previous
    * rounds. A list's text isn't read here: [[validSource]] checks a posted one, a recorded one was checked when it
    * was written. An unknown mode is refused.
    */
  def sourceRefusal(mode: String, round: Round): Option[String] = {
    val previous = round.previousIds.nonEmpty
    val category = RoundSourceSnapshot.includesCategory(round)
    mode match {
      case "all" | "category" | "list" | RoundSourceSnapshot.CommonsCategory if previous => Some(PreviousUnusedKey)
      case "all"                               => Option.when(category)(AllCategoryKey)
      case "category"                          => Option.when(!category)(SourceRefusedKey)
      case RoundSourceSnapshot.CommonsCategory => Option.when(!category)(CommonsCategoryRequiredKey)
      case "previous"                          => Option.when(!previous)(SourceRefusedKey)
      case "list"                              => None
      case _                                   => Some(SourceRefusedKey)
    }
  }

  /** A source refused: previous rounds chosen with a source that takes no files from them (the round form's key). */
  val PreviousUnusedKey = "round.source.previous.unused"

  /** A source refused: all contest files with a category the round only takes files from (the round form's key). */
  val AllCategoryKey = "round.source.all.category"

  /** A source refused: a Commons category with no category the round takes its files from (the round form's key). */
  val CommonsCategoryRequiredKey = "round.source.commons_category.category.required"

  /** Whether the round can have its filters re-applied now (P3-5): in review (or a list round whose creation's fill
    * failed, [[failedListCreation]]), no vote in it, no job of it queued or running. Plain reads:
    * [[RoundService.reapplyFilters]] checks again under the round's lock.
    */
  def reapplyable(round: Round)(implicit session: DBSession): Boolean =
    (round.inReview || failedListCreation(round)) && !RoundImageJdbc.hasVotes(round.getId) &&
      JobJdbc.activeByDedupeKey(RoundDistributionHandler.dedupeKey(round.getId)).isEmpty

  /** Why a round's vote type and highest rate can't change ([[ratingChangeRefusal]]): one key a state, the first that
    * holds. `RatingTakenKey` takes the taking round's number.
    */
  val RatingVotedKey = "round.rates.locked.voted"
  val RatingTakenKey = "round.rates.locked.taken"
  val RatingJobKey = "round.rates.locked.job"
  val RatingHalfAppliedKey = "round.rates.locked.half.applied"
  val RatingFrozenKey = "round.rates.locked.frozen"
  val RatingSetupKey = "round.rates.locked.setup"
  val RatingKeys: Seq[String] =
    Seq(RatingVotedKey, RatingTakenKey, RatingJobKey, RatingHalfAppliedKey, RatingFrozenKey, RatingSetupKey)

  /** Whether a vote was cast in the round: a rate other than 0, or a criterion's mark, in `vote` or `vote_aside`
    * ([[VoteJdbc.castIn]]); the rows of rate 0 a distribution adds are no votes.
    */
  def votesCast(round: Round)(implicit session: DBSession): Boolean = VoteJdbc.castIn(round.getId, round.hasCriteria)

  /** The lowest number of a round of `rounds` other than `roundId` that takes its files (a previous round of it). */
  def takenBy(roundId: Long, rounds: Seq[Round]): Option[Long] =
    rounds.filter(r => !r.id.contains(roundId) && r.deletedAt.isEmpty && r.previousIds.contains(roundId)).map(
      _.number).minOption

  /** Whether a later round of its contest takes the round's files ([[takenBy]]). */
  def takenByLaterRound(round: Round)(implicit session: DBSession): Boolean =
    takenBy(round.getId, Round.findByContestIn(round.contestId)).isDefined

  /** Why the vote type and the highest rate of `round` can't change now, or None if they can: the application's one
    * statement of the rule (the maintainer's decisions of 2026-12-01, 2026-12-03 and 2026-12-04,
    * docs/plans/2026-12-01-rating-lock-new-rounds.md; `flow.RoundActions`' `round-rating-save`, held equal to this by
    * `RoundActionsParitySpec`). They change until the first cast vote ([[votesCast]]), also while the round is open.
    * The first that holds, the lasting reasons first:
    *  1. a vote was cast;
    *  1. a later round takes its files (that round's number, the lowest of them);
    *  1. a job of the round is queued or running (its files found or given out, a juror added, a change of its files);
    *  1. given out: a change of its files or of its jurors per file half applied ([[distribution.RoundJobGate.halfApplied]]);
    *     frozen with no job of its own (for another round's job, or left so);
    *  1. not given out: none while it is held in review or is a list round whose creation's fill failed (the round
    *     form's re-apply takes it); else its files are not found yet (a creation that failed, was cancelled or did
    *     not finish).
    * It answers for the round alone: who may change it (the round's admins and root, and not one who judges it while
    * it is open) is the caller's. Plain reads in `session`: a save reads it under the round's lock (`FOR UPDATE`, read
    * again there), the pages on their own connections.
    */
  def ratingChangeRefusal(round: Round)(implicit session: DBSession): Option[JobError] = {
    val id = round.getId
    def refused(key: String, args: String*) = Some(JobError(key, args))
    if (votesCast(round)) refused(RatingVotedKey)
    else takenBy(id, Round.findByContestIn(round.contestId)) match {
      case Some(number) => refused(RatingTakenKey, number.toString)
      case None if JobJdbc.activeByDedupeKey(RoundDistributionHandler.dedupeKey(id)).isDefined => refused(RatingJobKey)
      case None if !round.distributing                                                         =>
        if (RoundJobGate.halfApplied(id).isDefined) refused(RatingHalfAppliedKey)
        else if (round.freezeCount > 0) refused(RatingFrozenKey)
        else None
      case None if round.inReview || failedListCreation(round) => None
      case None                                                => refused(RatingSetupKey)
    }
  }

  /** What "Jurors and voting"'s Rating section posts for a round given out ([[saveRating]]): each None keeps the stored
    * value (a field the section showed read only, or a client without it).
    *
    * @param rates       the vote type and the highest rate
    * @param averageRule the file score rule
    * @param worstMark   the worst mark (✗, rate -1)
    * @param criteria    a rated round's criteria, by position
    * @param shown       the rating the section's page showed ([[ratingSectionSignature]]): another one now refuses the
    *                    save (`round.rating.stale`), so that a stale page reverts nothing; None: not checked
    */
  final case class RatingChange(
      rates: Option[Rates] = None,
      averageRule: Option[AverageRule] = None,
      worstMark: Option[Boolean] = None,
      criteria: Option[Seq[Long]] = None,
      shown: Option[String] = None
  )

  /** What [[saveRating]] did. */
  sealed trait RatingSaved
  object RatingSaved {

    /** Saved (`ratingChanged`: its vote type or highest rate among what changed). */
    final case class Saved(ratingChanged: Boolean) extends RatingSaved

    /** Nothing changed: why (a message key and its arguments; the rating's own reason as
      * `round.rates.locked`'s argument, [[controllers.RoundEditState.refusalText]]).
      */
    final case class Refused(key: String, args: Seq[String]) extends RatingSaved

    /** Nothing changed: the round is not given out (its rating is saved with its jurors form's Distribute). */
    case object NotGivenOut extends RatingSaved
  }

  /** The Rating section's save refused in its transaction (rolled back). */
  private final case class RatingRefused(key: String, args: Seq[String])
      extends RuntimeException(key, null, false, false)

  /** "Jurors and voting"'s Rating section of a round given out (docs/plans/2026-12-04-jurors-and-voting.md, part 3):
    * its vote type and highest rate, its file score rule, worst mark and criteria, saved together or not at all, in the
    * round's change log by `by` (the path [[RoundChanges.Path.Rating]]; a change of the vote type or the highest rate
    * is its entry's `changed.rates`).
    *
    * One transaction, under the round's `FOR UPDATE` (with the rounds that take its files when its score rule changes,
    * in id order, as the round form's save takes them): the airtight pause (db practices §7.1). The lock waits for the
    * votes in progress, which hold the round shared ([[Round.voteGate]]) until they commit; a vote that comes while it
    * is held or asked for (InnoDB queues a new shared request behind the waiting exclusive one) waits at the gate (at
    * most [[Round.VoteGateWait]], then "reload shortly") and writes nothing before the commit. So "no cast vote" ([[ratingChangeRefusal]]), read again under the lock, is true when the rating is
    * written, and stays true until the commit. The round is not frozen and its Start or Stop is not touched: a failure
    * rolls everything back and leaves the round as it was.
    *
    * Each field under the rule the round form's save applied to it ([[controllers.RoundController]]'s `saveEdit`), the
    * vote type, the criteria and the worst mark as [[RatingEdit]] decides them for this section
    * ([[RatingEdit.Form.Section]]):
    *  - the vote type and the highest rate: [[ratingChangeRefusal]] (refused as `round.rates.locked` with its reason),
    *    for an admin or root who judges the open round as for one who does not (the maintainer, 2026-12-10);
    *  - changed to yes/no or comments only: the worst mark dropped, the criteria cleared ([[RoundCriterion.updateIn]],
    *    refused once the round runs or has a vote), as the round form's #184 rule;
    *  - the criteria: with the rating, under [[ratingChangeRefusal]] when they change (the maintainer, 2026-12-18), then
    *    [[RoundCriterion.updateIn]] (refused once the round runs or has a vote), only for a rated round
    *    (`error.criteria.rated.only`), checked by [[ua.org.wikimedia.wlx.jury.Criterion.validationError]] when they change;
    *  - the worst mark only for a rated round without criteria ([[RoundService.WorstMarkRatedOnly]], refused
    *    only when posted on; a stored one the round can't have is cleared, the maintainer, 2026-12-18);
    *  - the file score rule: refused while a change to a round taking its files is half applied
    *    ([[distribution.RoundJobGate.scoreRuleRefusal]]).
    * Before all of these, the rating the page showed (`change.shown`), compared with the round's under the lock:
    * another one (a save from another tab or another admin since the page) is refused as `round.rating.stale`.
    */
  def saveRating(roundId: Long, by: Option[Long], change: RatingChange): RatingSaved =
    Round.findById(roundId) match {
      case None         => RatingSaved.NotGivenOut
      case Some(stored) =>
        try WriteTx.write { implicit s =>
            // the rounds reading its score rule, locked with it when the rule changes (chosen before the lock, §5.4)
            val ruleChanged = change.averageRule.exists(_ != stored.averageRule)
            val takers = if (!ruleChanged) Nil
            else distribution.RoundJobGate.scoreRuleReaders(stored, Round.findByContestIn(stored.contestId))
            Round.lock((roundId +: takers).distinct.sorted)
            Round.findById(roundId) match {
              case Some(fresh) if !fresh.distributing => RatingSaved.Saved(saveRatingLocked(fresh, by, change))
              case _                                  => RatingSaved.NotGivenOut
            }
          }
        catch {
          case RatingRefused(key, args) => RatingSaved.Refused(key, args)
        }
    }

  /** [[saveRating]]'s writes and checks, the round `fresh` read under its lock: whether its rating changed. */
  private def saveRatingLocked(fresh: Round, by: Option[Long], change: RatingChange)(implicit
      session: DBSession): Boolean = {
    import db.scalikejdbc.RoundCriterion
    val roundId = fresh.getId
    def refuse(key: String, args: String*): Nothing = throw RatingRefused(key, args)
    val storedCriteria = RoundCriterion.idsOf(roundId)
    // the page showed another rating than the round's now (read under the lock): a stale page would revert it
    if (change.shown.exists(_ != ratingSectionSignature(fresh, storedCriteria))) refuse(RatingStaleKey)
    // the vote type and highest rate, the criteria and the worst mark: RatingEdit's rule, as the Rating section
    // reads it
    val edit = RatingEdit.plan(RatingEdit.Form.Section, fresh, storedCriteria,
      RatingEdit.Posted(change.rates, change.criteria, change.worstMark))
    // the rule (the rating or the criteria changed), read again under the lock: a vote cast since the page was shown
    // refuses it here
    if (edit.ruleApplies) ratingChangeRefusal(fresh).foreach(e =>
      refuse(RoundService.RatesLockedKey, e.key +: e.args: _*))
    if (edit.criteriaChanged) {
      // other criteria posted for a yes/no or comments-only round (the round form's error.criteria.rated.only)
      if (edit.criteriaRatedOnly) refuse(Criterion.RatedOnly)
      Criterion.validationError(edit.criteria, edit.rated,
        ids => CriterionJdbc.existing(ids)).foreach(key =>
        refuse(key, Criterion.MinPerRound.toString, Criterion.MaxPerRound.toString))
    }
    if (edit.worstMarkRefused) refuse(RoundService.WorstMarkRatedOnly)
    val averageRule = change.averageRule.getOrElse(fresh.averageRule)
    if (averageRule != fresh.averageRule)
      distribution.RoundJobGate.scoreRuleRefusal(fresh, Round.findByContestIn(fresh.contestId)).foreach(e =>
        refuse(e.key, e.args: _*))
    RoundChanges.logged(roundId, by, ContestChangeJdbc.RoundChanged, RoundChanges.Path.Rating) {
      if (edit.criteriaChanged)
        RoundCriterion.updateIn(roundId, edit.criteria).left.foreach(r => refuse(r.messageKey))
      if (edit.ratingChanged) Round.updateRates(roundId, edit.rates)
      if (averageRule != fresh.averageRule || edit.worstMark != fresh.worstMark)
        Round.updateRound(roundId, fresh.copy(averageRule = averageRule, worstMark = edit.worstMark))
    }
    edit.ratingChanged
  }

  /** A list round whose creation's fill failed: still being created (`draft`), its latest distribution
    * job a failed fill of the creation. Its list can be checked and applied again
    * ([[RoundService.reapplyable]]), else the only way out would be deleting the round.
    */
  def failedListCreation(round: Round)(implicit session: DBSession): Boolean =
    round.distributing && round.lifecycle == Round.Status.Draft &&
      DistributionSource.currentList(round.getId).isDefined &&
      JobJdbc.latestBySubjects(RoundDistributionHandler.Kind, RoundDistributionHandler.SubjectType, Seq(round.getId))
        .get(round.getId).exists(j =>
          j.isFailed && RoundDistributionHandler.fillOnly(j) &&
            !RoundDistributionHandler.fromReview(j))

  /** The round's latest fill, if its latest distribution job is one, done: what the review shows of
    * it (the re-apply diff, the previous rounds' fingerprint).
    */
  def latestFill(round: Round)(implicit session: DBSession): Option[Job] =
    latestJob(round).filter(j => j.isDone && RoundDistributionHandler.fillOnly(j))

  /** The round's latest fill of its current source version, whatever came after it (the distribute it
    * queued, a top-up, an "Add files" fill, which reads no source): the one whose left-out files the
    * review page lists. A round without a recorded source: its latest fill.
    */
  def latestFillJob(round: Round)(implicit session: DBSession): Option[Job] =
    JobJdbc.latestOfSubjectWithMode(RoundDistributionHandler.Kind, RoundDistributionHandler.SubjectType, round.getId,
      RoundDistributionHandler.Mode.Fill, DistributionSource.currentSource(round.getId).map(_._1))

  /** The round's latest fill of any kind (of its source, or of extra files alone, which pins no version), done
    * or not: the job whose "Also add these files to the contest's files" (R6a) the review page reports; the
    * distribute a fill queues links nothing ([[RoundDistributionHandler.distributeParams]] drops the choice).
    */
  def latestAnyFill(round: Round)(implicit session: DBSession): Option[Job] =
    JobJdbc.latestOfSubjectWithMode(RoundDistributionHandler.Kind, RoundDistributionHandler.SubjectType, round.getId,
      RoundDistributionHandler.Mode.Fill)

  /** The round's jurors as the review page shows them, active and stopped ids
    * ([[services.distribution.RoundRebalanceService.signature]]'s form): its Distribute posts it back.
    */
  def jurySignature(roundId: Long)(implicit session: DBSession): String = {
    val (active, stopped) = RoundUser.byRoundId(roundId).partition(_.active)
    active.map(_.userId).distinct.sorted.mkString(",") + "|" + stopped.map(_.userId).distinct.sorted.mkString(",")
  }

  /** Rating settings shown on the jurors form, compared again under the round lock. */
  def ratingSignature(round: Round, criteria: Seq[Long]): String =
    s"${round.rates.id}|${round.averageRule.param}|${round.worstMark}|${criteria.mkString(",")}"

  /** [[ratingSignature]] as "Jurors and voting"'s Rating section shows the round: the criteria only of a rated round. */
  def ratingSectionSignature(round: Round, criteria: Seq[Long]): String =
    ratingSignature(round, if (round.isRated) criteria else Nil)

  /** The rating settings changed since the page: the jurors form's Distribute's refusal. */
  val RatingChangedKey = "round.review.rating.changed"

  /** The Rating section's settings changed since its page: its Save's refusal, the section shown as they are now. */
  val RatingStaleKey = "round.rating.stale"

  /** A rating type change refused: the round left its setup meanwhile (#184). */
  val RatesLockedKey = "round.rates.locked"

  /** The worst mark set where a round has none: only a rated round without criteria does. */
  val WorstMarkRatedOnly = "error.worst.mark.rated.only"

  /** D18: the round is in review and its previous rounds' votes changed since its latest fill read
    * them ([[RoundDistributionHandler.prevFingerprint]]). False without previous rounds, or for a
    * fill from before the fingerprint was recorded.
    */
  def prevChanged(round: Round)(implicit session: DBSession): Boolean =
    round.inReview && round.previousIds.nonEmpty &&
      latestFill(round).flatMap(j => RoundDistributionHandler.stateOf(j).prevFingerprint).exists(recorded =>
        !RoundDistributionHandler.prevFingerprint(round.previousIds).contains(recorded))

  /** What a creation never completed wanted after its fill, by its latest job (`latest`): held in
    * review (D3), or distributed after it (D4); a job from before P3 (no mode) distributed in one
    * pass, so after; none known, held in review (the form's default).
    */
  def creationIntent(latest: Option[Job]): Boolean =
    latest.exists(j =>
      (j.params \ "distributeAfter").asOpt[Boolean].getOrElse(RoundDistributionHandler.modeOf(j).isEmpty))

  /** What the review page's Distribute did ([[RoundService.distributeReviewed]]). */
  sealed trait ReviewDistribution
  object ReviewDistribution {
    final case class Started(job: Job) extends ReviewDistribution
    final case class Running(job: Job) extends ReviewDistribution
    case object NotInReview extends ReviewDistribution
    final case class Refused(messageKey: String, args: Seq[Any]) extends ReviewDistribution
  }

  /** The outcome of a round form submission. */
  sealed trait Submitted {
    def round: Round

    /** The round's distribution job, if it has one. */
    def job: Option[Job]

    /** Images distributed so far by the job this submission started or resumed. */
    def imagesAdded: Int
  }

  /** A new round, created; its distribution started. */
  final case class Created(round: Round, createdJob: Job) extends Submitted {
    def job: Option[Job] = Some(createdJob)
    def imagesAdded: Int = RoundDistributionHandler.imagesAdded(createdJob).toInt
  }

  /** The form was submitted before: no new round. A failed distribution was resumed. */
  final case class Resubmitted(round: Round, job: Option[Job], resumed: Boolean) extends Submitted {
    def imagesAdded: Int = if (resumed) job.fold(0)(RoundDistributionHandler.imagesAdded(_).toInt) else 0

    /** Its distribution was given up after its attempts: not resumed, it waits for a Retry. */
    def givenUp: Boolean = !resumed && job.exists(_.failure.exists(_.key == JobError.AttemptsKey))

    /** The given-up job's logged reference, for the message. */
    def reference: String = job.flatMap(_.failure).flatMap(_.reference).getOrElse("")

    def message: String =
      s"Round ${round.name.map(_.trim).filter(_.nonEmpty).fold(round.number.toString)(n => s"“$n”")} was already created from this form; " +
        "not creating it a second time" +
        (if (resumed) ". Its distribution was resumed."
         else if (job.exists(_.isActive)) ". Its images are still being distributed."
         else if (givenUp) s". Its distribution was stopped after repeated crashes (ref=$reference), not resumed."
         else ".")

    /** [[message]] for the admin, with the round (views.RoundLabel: its quoted name, or its number) and the given-up
      * job's reference as arguments.
      */
    def messageKey: String =
      if (resumed) "round.resubmitted.resumed"
      else if (job.exists(_.isActive)) "round.resubmitted.distributing"
      else if (givenUp) "round.resubmitted.attempts"
      else "round.resubmitted"
  }

  /** What "Distribute new files" did. */
  sealed trait DistributionStart { def job: Job }
  final case class Started(job: Job) extends DistributionStart
  final case class Resumed(job: Job) extends DistributionStart
  final case class AlreadyRunning(job: Job) extends DistributionStart

  /** The round's distribution was given up after its attempts: not resumed. */
  final case class GivenUp(job: Job) extends DistributionStart {
    def reference: String = job.failure.flatMap(_.reference).getOrElse("")
  }

  private final case class AlreadyDistributing(active: Job) extends RuntimeException(s"job ${active.id} is active")

  /** The round row was created but distributing its images failed (or was cancelled).
    * The round stays, hidden if it was being created, for a Retry or "Distribute new
    * files" to finish.
    */
  final case class RoundDistributionFailed(roundId: Long, reason: String)
      extends RuntimeException(
        s"Round $roundId was created but distributing its images failed: $reason. " +
          "Retry it on the rounds page, or with \"Distribute new files\"."
      )
}
