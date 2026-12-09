package services.distribution

import db.scalikejdbc._
import org.intracer.wmua.cmd.{DistributeImages, FilterReason}
import org.intracer.wmua.{AverageRule, BinaryOrder, CategoryRule, Image, ImageWithRating, RejectedMode, UploadWindow,
  Vote}
import play.api.libs.json._
import play.api.{Configuration, Logging}
import scalikejdbc._
import services.ImageService
import services.imports.{CommonsSource, FirstUploadIntake, ImageText, ImportSource}
import services.jobs._
import services.regions.ContestKind

import javax.inject.{Inject, Singleton}
import scala.collection.concurrent.TrieMap
import scala.collection.mutable
import scala.util.control.NonFatal

/** The resume cursor of a round distribution (`job.state`).
  *
  * @param phase          "uploads" (a round with an upload-date rule, V121: the candidates' unknown
  *                       first uploads looked up, the first step), "resolve" (a list source's lines),
  *                       "rank" (top-N: rank the previous rounds' images),
  *                       "distribute" (chunks), "list" (chunks of the pasted list's files),
  *                       "link" (V123: chunks of the round's files from outside the contest, linked into
  *                       the contest's files; `cursor` its last page id),
  *                       "verify" (the fill's count check, and a one-pass job's end); a job of
  *                       mode `distribute` (P3): "assign" (chunks of the round's files with no
  *                       votes yet, given to the jurors), "complete" (none left, the end)
  * @param cursor         the keyset cursor: the last candidate page_id a committed chunk read
  *                       (of the phase's candidates)
  * @param position       images assigned so far: the juror rotation continues from it
  * @param candidatesSeen candidates read (the progress)
  * @param imagesBefore   the round's images this job didn't add (for the count check): counted
  *                       by the job's first step, and moved by [[othersBefore]]'s change at the
  *                       first step after each Retry
  * @param othersBefore   the round's `round_image` rows not added by this job (`added_by_job_id`)
  *                       when `imagesBefore` was last counted: the first step after a Retry adds
  *                       their change since to `imagesBefore`, so files others added or removed in
  *                       between (while it ran, while it was failed, while it waited in the queue)
  *                       don't fail its count check. None in a state written before it existed:
  *                       `imagesBefore` is then kept
  * @param ownBefore      the round's rows added by this job (`added_by_job_id`) before the
  *                       accounting of `imagesAdded` began (0, or after a rescan the rows of its
  *                       earlier passes): the count check also requires exactly `ownBefore +
  *                       imagesAdded` of them, so its own files that went missing fail it even
  *                       when others' changes make the total come out right
  * @param rebase         a Retry resumed the job from its cursor: its next step rebaselines
  * @param total          the number of candidates, for the progress
  * @param ranked         top-N: the chosen images, ascending
  * @param frozen         the previous rounds this job holds frozen
  * @param verifyFailed   the count check, or a distribute's end check (files left without jurors, or waiting
  *                       files a juror could still take), failed: a retry rescans with fresh accounting
  * @param listIndex      the next title of the pasted list (phase "list")
  * @param missing        titles of the pasted list that neither the database nor Commons
  *                       has a file of
  * @param missingTitles  the first [[RoundDistributionHandler.MaxMissingTitles]] of them
  * @param coiLeftOut     files of the pasted list left out as conflicts of interest
  *                       ([[Round.excludeCoi]])
  * @param coiTitles      the first [[RoundDistributionHandler.MaxMissingTitles]] of them, each
  *                       with the person it is by and their role
  * @param passes         a distribute's second passes and its top-up ([[Passes]]); `rescanned`
  *                       stood alone before (read into it, [[DistributionState.format]])
  * @param pruned         a re-apply's files removed ([[Pruned]])
  * @param prevFingerprint a fill's end: the previous rounds' votes as it read them
  *                       ([[RoundDistributionHandler.prevFingerprint]]); the review page warns when
  *                       they changed since (D18)
  */
final case class DistributionState(
    phase: String,
    cursor: Long = 0L,
    position: Long = 0L,
    candidatesSeen: Long = 0L,
    imagesAdded: Long = 0L,
    rowsAdded: Long = 0L,
    imagesBefore: Option[Long] = None,
    othersBefore: Option[Long] = None,
    ownBefore: Option[Long] = None,
    rebase: Boolean = false,
    total: Option[Long] = None,
    ranked: Seq[Long] = Nil,
    frozen: Seq[Long] = Nil,
    verifyFailed: Boolean = false,
    listIndex: Int = 0,
    missing: Long = 0L,
    missingTitles: Seq[String] = Nil,
    coiLeftOut: Long = 0L,
    coiTitles: Seq[String] = Nil,
    passes: Passes = Passes(),
    pruned: Pruned = Pruned(),
    prevFingerprint: Option[String] = None
) {
  /** [[Passes.rescanned]]. */
  def rescanned: Boolean = passes.rescanned

  /** [[Pruned.count]]: the count check's. */
  def removed: Long = pruned.count

  /** [[Pruned.total]]: the review page's. */
  def removedTotal: Long = pruned.total

  /** [[Pruned.titles]]. */
  def removedTitles: Seq[String] = pruned.titles
}

/** A re-apply's files removed (P3-5): the round's `fill` and `new_files` rows from before it that no
  * longer pass the filters, deleted by its "scan" phase (D16).
  *
  * @param count  since `imagesBefore` was last counted (the count check subtracts them; a Retry after a
  *               failed count check starts it again)
  * @param titles the first [[RoundDistributionHandler.MaxMissingTitles]] of them: the review page's
  *               re-apply diff
  * @param total  all of them, across Retries: the review page's
  * @param leftOut a list round's checked files a fill left out (decided 2026-11-29: skip and report): deleted on
  *               Commons, no longer passing the round's rules, or in a round it leaves out since the list was
  *               checked; never replaced by other files
  * @param leftOutTitles the first [[RoundDistributionHandler.MaxMissingTitles]] of them
  * @param uploads the files the round's upload-date rule left out ([[UploadTally]], V121)
  */
final case class Pruned(count: Long = 0L, titles: Seq[String] = Nil, total: Long = 0L, leftOut: Long = 0L,
    leftOutTitles: Seq[String] = Nil, uploads: UploadTally = UploadTally())

/** The files a fill left out by the round's upload-date rule (V121, round editing parity R3a), each
  * file once, of those its other rules took: first uploaded before the window (`early`), at or after its
  * end (`late`), with a first upload not checked yet (`unknown`: not counted as late; the next fill of the
  * round's source looks it up again), or one Commons answered with no upload time (`noTime`: never asked
  * again).
  *
  * @param unknownTitles the first [[RoundDistributionHandler.MaxMissingTitles]] of the unknown ones
  */
final case class UploadTally(early: Long = 0L, late: Long = 0L, unknown: Long = 0L, unknownTitles: Seq[String] = Nil,
    noTime: Long = 0L) {
  def isEmpty: Boolean = early == 0 && late == 0 && unknown == 0 && noTime == 0

  def +(o: UploadTally): UploadTally =
    UploadTally(early + o.early, late + o.late, unknown + o.unknown,
      (unknownTitles ++ o.unknownTitles).take(RoundDistributionHandler.MaxMissingTitles), noTime + o.noTime)
}

object UploadTally {
  implicit val format: OFormat[UploadTally] = Json.using[Json.WithDefaultValues].format[UploadTally]

  /** The tally of `files` (title, decision) the rule left out, each file once. */
  def of(decided: Seq[(Long, String, UploadWindow.Decision)]): UploadTally = {
    val once = decided.distinctBy(_._1)
    UploadTally(
      early = once.count(_._3 == UploadWindow.Early).toLong,
      late = once.count(_._3 == UploadWindow.Late).toLong,
      unknown = once.count(_._3 == UploadWindow.Unknown).toLong,
      unknownTitles = once.collect { case (_, title, UploadWindow.Unknown) => title }
        .take(RoundDistributionHandler.MaxMissingTitles),
      noTime = once.count(_._3 == UploadWindow.NoTime).toLong)
  }
}

/** A distribute's second passes, and its top-up of the files waiting for a juror (round-editing plan §7,
  * "Also give out the waiting files"): nested so that the state stays within a case class's 22 fields.
  *
  * @param rescanned      a distribute found files still to give at its end (a file restored on
  *                       Commons below its cursor) and went over the round once more
  * @param topUpRescanned the top-up found a waiting file an active juror could take at its end and went
  *                       over the waiting files once more
  * @param toppedUp       waiting files the top-up gave jurors to
  * @param topUpRows      the vote rows it gave (counted apart from `rowsAdded`)
  * @param toContest      files it also linked into the contest's files (R6a, "Also add these files to the
  *                       contest's files": the round's files from outside the contest if its setting is on, V123,
  *                       or the extra files, if ticked), newly; kept here, beside the other counts, so that the
  *                       state stays within 22 fields
  * @param toContestShared that box was ticked, but the contest's files are a category shared with another
  *                       contest: nothing linked ([[services.ImageService.ContestLink.Shared]])
  * @param toContestSwitched the contest's files switched to its own file list for them (the workflow review's Q9),
  *                       `toContestCopied` files of its previous category (`toContestFrom`, its title; None: it had
  *                       none) copied into it
  * @param toContestLogged the files of `toContest` its `link` step has written in the round's change log already, and
  *                       `ownListLogged` the switch: a Retry after a failed "verify" logs only what is new
  * @param recounted      a Retry after a failed count check started `imagesAdded` again (the rescan skips the files
  *                       given before): the distribution's end in the round's change log leaves the files out
  */
final case class Passes(rescanned: Boolean = false, topUpRescanned: Boolean = false, toppedUp: Long = 0L,
    topUpRows: Long = 0L, toContest: Long = 0L, toContestShared: Boolean = false, toContestSwitched: Boolean = false,
    toContestCopied: Long = 0L, toContestFrom: Option[String] = None, toContestLogged: Long = 0L,
    ownListLogged: Boolean = false, recounted: Boolean = false) {

  /** The switch to the contest's own file list, if this job made it: the category it copied (None: none), and how many
    * files.
    */
  def ownList: Option[(Option[String], Long)] = Option.when(toContestSwitched)((toContestFrom, toContestCopied))
}

object Passes {
  implicit val format: OFormat[Passes] = Json.using[Json.WithDefaultValues].format[Passes]
}

object Pruned {
  implicit val format: OFormat[Pruned] = Json.using[Json.WithDefaultValues].format[Pruned]
}

object DistributionState {
  private val base: OFormat[DistributionState] = Json.using[Json.WithDefaultValues].format[DistributionState]

  /** The state's JSON; a job's state written before [[Passes]] has `rescanned` at its top, read into
    * `passes`.
    */
  implicit val format: OFormat[DistributionState] = OFormat(
    Reads {
      case o: JsObject if !o.keys.contains("passes") && o.keys.contains("rescanned") =>
        val rescanned: Boolean = (o \ "rescanned").asOpt[Boolean].getOrElse(false)
        base.reads(o - "rescanned" + ("passes" -> Json.obj("rescanned" -> rescanned)))
      case js => base.reads(js)
    },
    base)
}

/** Distributes a round's images in the background, as a [[Job]] of kind
  * `round_distribution` whose subject is the round. The single fill path for a new
  * round, a resubmitted or retried creation and "Distribute new files"
  * ([[services.RoundService]]).
  *
  * Each step is one chunk, in one short transaction, with the job's state:
  *  1. read the next keyset window of candidates by page_id: the contest category's
  *     images for a first round; the previous rounds' selections, grouped per image in
  *     SQL, otherwise; for top-N the ranked images (ranked once, by the first step);
  *  2. leave out the images already in the round (`NOT EXISTS`): a resumed or repeated
  *     job never adds an image twice, nor one whose votes of the round were moved aside
  *     (`vote_aside`); and those deleted on Commons (`images.deleted_at`, V63, set
  *     by [[services.imports.CommonsFileCheck]]); and the files of the rounds the round leaves out
  *     ([[Round.excludeRounds]], V95: any row in their `round_image`), in every candidate query
  *     (windows, counts, candidates, the top-N's ranking);
  *     the round's files are its `round_image` rows (V84), written with the chunk's votes
  *     ([[RoundImageJdbc.addVoted]], `added_how` `fill`, `list` or `new_files`, the job's id);
  *  3. apply the round's per-image filters ([[DistributeImages.perImageFilters]], the
  *     same chain as the in-memory path);
  *  4. assign jurors from the job's running position ([[DistributeImages.assign]]) and
  *     insert the vote rows (a criteria round's rates are written by its votes).
  *
  * A job may carry a pasted list of files (`params.titles`, from the round form's "Add
  * files"): after the filtered candidates (or instead of them, with `params.listOnly`) its
  * "list" phase adds the listed files to the round, whatever the round's filters but one:
  * those in the round already or deleted on Commons are left out, and, if the round leaves
  * out conflicts of interest ([[Round.excludeCoi]]), those (reported in the job's details). Each step takes the next titles,
  * as many as one Commons request of their details takes, looked up in [[prepare]], outside
  * any transaction: by title among the stored images (usually the contest's), and on
  * Commons only those not stored; these are inserted, but not put in any category (they are
  * the round's, not the contest's).
  *
  * The last step checks the round's distinct-image count against the images added
  * (exact, as `distributeAndVerify` did) and, for a creation, shows the round to its
  * jurors. The count includes the round's votes moved aside (`vote_aside`), so files
  * deleted or restored on Commons meanwhile ([[services.imports.DeletedFiles]]) don't
  * change it. The previous rounds stay frozen ([[Round.freeze]]) from the job's creation
  * until it ends; a creation then closes them, anything else restores them.
  *
  * Two steps (P3 of docs/plans/2026-11-02-round-images-two-step.md, §6 "Job"), by `params.mode`:
  *  - `fill`: the chunks add the files to the round (`round_image`, no votes) and the count check
  *    ends the job; a round being created is then `paused`, held in review, still hidden from its
  *    jurors, and its previous rounds are released (D18: not frozen during the review). With
  *    `distributeAfter` ("Distribute as soon as ready", D4; "Distribute new files" on a round
  *    already distributed) it queues the `distribute` job as it ends ([[StepResult.Done.followUp]]);
  *  - `distribute` (the review page's Distribute): its windows are the round's `in` files with no
  *    votes yet whose image isn't deleted ([[RoundImageJdbc.undistributedWindow]]), given to the
  *    jurors from the running position; when none is left the round opens, as a creation did;
  *  - a job without a mode (queued before P3): one pass, the files given to the jurors as they are
  *    added, as before.
  *
  * Held in memory per job: at most one window of candidates (the chunk) or one chunk of the
  * pasted list's files, the jurors and the Commons category file ids of the round's
  * category filters (fetched once per job run, in [[prepare]], outside any transaction).
  */
@Singleton
class RoundDistributionHandler @Inject() (
    distributeImages: DistributeImages,
    config: Configuration,
    commons: CommonsSource
) extends JobHandler
    with Logging {

  import RoundDistributionHandler._

  val kind: String = Kind

  /** Vote rows per chunk: the chunk's window holds rows / jurors-per-image images. */
  val chunkRows: Int =
    config.getOptional[Int]("jobs.roundDistribution.chunkRows").getOrElse(DefaultChunkRows)

  private val contexts = TrieMap.empty[Long, Context]

  /** The pasted list's files of each job's next "list" step. */
  private val listChunks = TrieMap.empty[Long, ListChunk]

  /** The list source's next lines and their files on Commons, of each job's next "resolve" step. */
  private val resolveChunks = TrieMap.empty[Long, ResolveChunk]

  /** A Commons category source's files, listed on Commons, of each job's intake step (R6b). */
  private val intakeChunks = TrieMap.empty[Long, IntakeChunk]

  /** The candidates' first uploads not known yet, looked up on Commons, of each job's next "uploads" step. */
  private val uploadChunks = TrieMap.empty[Long, UploadChunk]

  override def title(job: Job): String = {
    val round = job.subjectId.getOrElse("?")
    // "Also give out the files waiting for a juror" (round-editing plan §7), alone or after new files
    if (distributeMode(job) && topUpWaiting(job)) s"Distributing images of round $round and its files waiting for a juror"
    else if (distributeMode(job)) s"Distributing the reviewed images of round $round"
    else if (fillOnly(job)) s"Selecting the images of round $round for review"
    else titleCountOf(job) match {
      case 0                  => s"Distributing images to round $round"
      case n if listOnly(job) => s"Adding $n listed files to round $round"
      case n                  => s"Distributing images and $n listed files to round $round"
    }
  }

  override def details(job: Job): JsObject = {
    val st = stateOf(job)
    Json.obj("roundId" -> roundIdOf(job), "imagesAdded" -> st.imagesAdded, "rowsAdded" -> st.rowsAdded,
      "phase" -> st.phase, "missing" -> st.missing, "missingTitles" -> st.missingTitles,
      "coiLeftOut" -> st.coiLeftOut, "coiTitles" -> st.coiTitles, "mode" -> modeOf(job),
      "toppedUp" -> st.passes.toppedUp, "topUpRows" -> st.passes.topUpRows,
      "listLeftOut" -> st.pruned.leftOut, "listLeftOutTitles" -> st.pruned.leftOutTitles,
      "uploadsEarly" -> st.pruned.uploads.early, "uploadsLate" -> st.pruned.uploads.late,
      "uploadsUnknown" -> st.pruned.uploads.unknown, "uploadsNoTime" -> st.pruned.uploads.noTime)
  }

  override def prepare(job: Job): Unit = {
    // a Commons category version still to list (R6b): its file counts asked before the context reads any
    // category; refused (over the limit, Commons failing): nothing else prepared, the step fails the job
    val counted = stateOf(job).phase == Phase.Resolve && (job.params \ "sourceId").asOpt[Long].exists { sourceId =>
      Round.findById(roundIdOf(job)).exists { round =>
        val pending = !intakeChunks.get(job.id).exists(_.sourceId == sourceId) &&
          DB.readOnly(implicit s => DistributionSource.needsIntake(sourceId))
        if (pending) intakeCount(round, sourceId, None).foreach(intakeChunks.put(job.id, _))
        pending
      }
    }
    if (!intakeChunks.get(job.id).exists(c => c.over || c.unavailable)) prepareSteps(job, counted)
  }

  private def prepareSteps(job: Job, counted: Boolean): Unit =
    // refused: nothing to prepare, the step fails the job with the refusal
    contextOf(job).foreach { c =>
      val st = stateOf(job)
      if (st.phase == Phase.List && st.listIndex < titleCountOf(job) && !listChunks.get(job.id).exists(_.index == st.listIndex))
        listChunks.put(job.id, listChunk(c.round, st.listIndex, titlesOf(job, st.listIndex, commons.maxIdsPerRequest)))
      // the list's next lines, looked up on Commons here, outside any transaction
      if (st.phase == Phase.Resolve) c.listSource.foreach { sourceId =>
        // a Commons category's files, listed first as the version's lines (R6b)
        nextIntakeChunk(c.round, sourceId, intakeChunks.get(job.id), counted).foreach(intakeChunks.put(job.id, _))
        nextResolveChunk(c.round, sourceId, resolveChunks.get(job.id)).foreach(resolveChunks.put(job.id, _))
      }
      // the candidates' first uploads not known yet (the round's upload-date rule, V121), looked up
      // here, outside any transaction, a chunk at a time from the phase's cursor
      if (st.phase == Phase.Uploads && c.upload.isDefined && !uploadChunks.get(job.id).exists(_.cursor == st.cursor))
        uploadChunks.put(job.id, uploadChunk(c, st.cursor, members = None))
    }

  /** The next files after `cursor` whose first upload the round's rule needs and that are not checked yet,
    * looked up on Commons: outside any transaction, by a handler's `prepare`. The candidates of `c`
    * ([[DistributionSource.uploadsToCheck]]); with `members`, also that round's own `in` files not checked yet
    * (R4's apply and the source preview: a member is judged by the same facts in both).
    */
  private[distribution] def uploadChunk(c: Context, cursor: Long, members: Option[Long]): UploadChunk = {
    val ids = DB.readOnly { implicit s =>
      val candidates = DistributionSource.uploadsToCheck(c, cursor, UploadsChunk)
      val own = members.fold(Seq.empty[Long])(DistributionSource.membersToCheck(_, cursor, UploadsChunk))
      (candidates ++ own).distinct.sorted.take(UploadsChunk)
    }
    val uploads = FirstUploadIntake.fetch(commons, ids)
    if (uploads.failedBatches > 0) logUnanswered(c.round, uploads)
    UploadChunk(cursor, ids, uploads)
  }

  /** One "uploads" step's writes ([[uploadChunk]]'s answers): the round locked first (round, then images), the
    * files' first uploads recorded on their shared rows not checked yet, and a list version's `unknown` files
    * given their first upload and their disposition by the round's rule. Shared by the fill, the source preview
    * and R4's apply.
    */
  private[distribution] def writeUploads(roundId: Long, chunk: UploadChunk, c: Context)(implicit session: DBSession): Unit =
    c.upload.foreach { window =>
      RoundWrites.lock(Seq(roundId))
      val idSet = chunk.ids.toSet
      FirstUploadIntake.write(chunk.uploads.found.filter { case (id, _) => idSet(id) })
      c.listSource.foreach { sourceId =>
        // as the shared rows have them now, else as Commons answered: a source preview's version keeps a file of
        // unknown first upload with no shared row (R2b, V120), which only its answer can decide
        val answered = chunk.uploads.found.collect { case (id, u) if idSet(id) => id -> (u.at, u.uploader) }
        val known = answered ++ FirstUploadJdbc.find(chunk.ids).map { case (id, f) => id -> (f.at, f.uploader) }
        known.toSeq.sortBy(_._1).foreach { case (id, (at, uploader)) =>
          val ms = at.map(_.toEpochMilli)
          val decision = window.decide(Some(ms))
          sql"""UPDATE round_source_file SET first_upload_ms = $ms, original_uploader = $uploader,
                  first_upload_checked = TRUE, disposition = ${decision.disposition}
                WHERE source_id = $sourceId AND page_id = $id AND disposition = ${UploadWindow.Unknown.disposition}"""
            .update()
        }
      }
    }

  /** Of `ids`, the files whose first upload the round's rule (`c`'s) can't decide yet: not checked (by a list
    * version's record for a list source, else by the shared row). None without a rule. R4's apply keeps such a
    * member ("upload time not checked: kept"), and the preview counts it so.
    */
  private[distribution] def uploadUnknown(c: Context, ids: Seq[Long])(implicit session: DBSession): Set[Long] =
    c.upload.fold(Set.empty[Long]) { window =>
      if (ids.isEmpty) Set.empty
      else {
        val known = DistributionSource.firstUploadsOf(ids) ++
          c.listSource.fold(Map.empty[Long, Option[Long]])(DistributionSource.listFirstUploadsOf(_, ids))
        ids.filter(id => window.decide(known.get(id)) == UploadWindow.Unknown).toSet
      }
    }

  /** Of `ids` (the round's files after `from` up to `to` that its proposed rules remove), those that fail only the
    * upload-date rule of `c`: first uploaded before or after its window, or with no upload time on Commons, every other
    * rule passed. A list's files by the dispositions its version's lookup gave them after its other rules (`early`, `late`,
    * `no_time`); a top N's by the files of its ranking under the round's saved dates (`rankedSavedDates`: a member that would
    * have stayed with the other proposed settings and the dates as they were); any other source's by its
    * candidates and per-image filters without the date rule. A file whose first upload is not checked yet is none of
    * them (the caller's "upload time not checked"). None without a rule.
    */
  private[distribution] def outsideDates(c: Context, roundId: Long, from: Long, to: Long, ids: Seq[Long],
      rankedSavedDates: Option[Seq[Long]])(implicit session: DBSession): Set[Long] =
    c.upload.filter(_ => ids.nonEmpty).fold(Set.empty[Long]) { window =>
      def failing(files: Seq[Long]): Set[Long] = {
        val known = DistributionSource.firstUploadsOf(files)
        files.filter(id => Set[UploadWindow.Decision](UploadWindow.Early, UploadWindow.Late, UploadWindow.NoTime)(
          window.decide(known.get(id)))).toSet
      }
      c.listSource match {
        case Some(sourceId) => DistributionSource.listDatedOut(sourceId, ids)
        case None if c.topN.isDefined => failing(ids.filter(rankedSavedDates.getOrElse(Nil).toSet))
        case None => failing(c.filter(candidates(c, roundId, from, to, restrictTo = Some(ids))).map(_.pageId).distinct)
      }
    }

  /** The next pending lines of the list version `sourceId`, looked up on Commons, unless `current` already
    * holds them (None then, and when no line is pending): read outside any transaction, by a handler's
    * `prepare`. Shared by the fill's `resolve` and the source preview's ([[RoundSourcePreviewHandler]]).
    */
  private[distribution] def nextResolveChunk(round: Round, sourceId: Long, current: Option[ResolveChunk]): Option[ResolveChunk] = {
    val lines = DB.readOnly(implicit s => DistributionSource.pendingLines(sourceId, commons.maxIdsPerRequest))
    Option.when(lines.nonEmpty && !current.exists(_.firstLine == lines.head._1))(resolveChunk(round, lines))
  }

  /** A Commons category version's files (R6b), listed on Commons, if the version still needs them
    * ([[DistributionSource.needsIntake]]: no line yet) and `current` doesn't hold them: read outside any
    * transaction, by a handler's `prepare`, a request per [[IntakePage]] files. The categories are the round's
    * ([[RoundSourceSnapshot.intakeCategories]]); each one's file count is asked first ([[intakeCount]], unless
    * `counted`: the caller asked it), and none is listed when one has over [[RoundSourceSnapshot.MaxLines]] files.
    * Commons failing: a chunk refusing with [[RoundDistributionHandler.CategoryUnavailableKey]]. Shared by the
    * fill's `resolve` and the source preview's ([[RoundSourcePreviewHandler]]).
    */
  private[distribution] def nextIntakeChunk(round: Round, sourceId: Long, current: Option[IntakeChunk],
      counted: Boolean = false): Option[IntakeChunk] =
    if (current.exists(_.sourceId == sourceId) || !DB.readOnly(implicit s => DistributionSource.needsIntake(sourceId))) None
    else Some((if (counted) None else intakeCount(round, sourceId, None)).getOrElse(intakeChunk(round, sourceId)))

  /** The file counts of a Commons category version still to list (R6b), asked before anything lists a category:
    * by a handler's `prepare` before it builds its context, which reads the round's category rule
    * ([[RoundDistributionHandler.filterRuleOf]]: "in both"'s or "leave out"'s second category), so a version over
    * [[RoundSourceSnapshot.MaxLines]] files is refused without reading a whole category. Some(chunk) refusing
    * ([[intakeRefusal]]): over the limit, or Commons failing; None: within it, no intake to do, or `current`
    * already holds this version's chunk.
    */
  private[distribution] def intakeCount(round: Round, sourceId: Long, current: Option[IntakeChunk]): Option[IntakeChunk] =
    if (current.exists(_.sourceId == sourceId) || !DB.readOnly(implicit s => DistributionSource.needsIntake(sourceId))) None
    else {
      val categories = RoundSourceSnapshot.intakeCategories(round)
      // a name that is no title on Commons (the form's check, `WikiTitle.isLegalCategory`): refused before asking,
      // by its own key
      categories.find(c => !services.imports.WikiTitle.isLegalCategory(c)).map(invalid =>
        IntakeChunk(sourceId, categories, Nil, over = false, failure = Some(JobError(CategoryInvalidKey, Seq(invalid))))
      ).orElse {
        var asking: Option[String] = None
        fromCommons(round, sourceId, categories, asking) {
          // a category Commons counts over the limit: not listed (a version takes at most MaxLines files)
          val counted = categories.flatMap { c => asking = Some(c); commons.categoryFileCount(c) }.maxOption.getOrElse(0L)
          Option.when(counted > RoundSourceSnapshot.MaxLines)(IntakeChunk(sourceId, categories, Nil, over = true))
        }(chunk => Some(chunk))
      }
    }

  private def intakeChunk(round: Round, sourceId: Long): IntakeChunk = {
    val categories = RoundSourceSnapshot.intakeCategories(round)
    val max = RoundSourceSnapshot.MaxLines
    var asking: Option[String] = None
    fromCommons(round, sourceId, categories, asking) {
      // the files of each category, each once (by page id), in Commons' order; stopped past the limit
      val files = mutable.LinkedHashMap.empty[Long, String]
      categories.foreach { category =>
        asking = Some(category)
        var cursor: Option[JsObject] = Some(Json.obj())
        while (cursor.isDefined && files.size <= max) {
          val page = commons.listFileTitles(ImportSource.Category(category), cursor.get, IntakePage)
          page.files.foreach { case (id, title) => if (!files.contains(id)) files(id) = title }
          cursor = page.next
        }
      }
      IntakeChunk(sourceId, categories, files.values.toSeq.take(max), over = files.size > max)
    }(identity)
  }

  /** `read` from Commons; Commons failing (an API error, a timeout): logged with the exception and a reference, as
    * a crash is (`job_crashed`), and `failed` of a chunk refusing with [[RoundDistributionHandler.CategoryUnavailableKey]]
    * and that reference; a name Commons refuses as a title, with [[RoundDistributionHandler.CategoryInvalidKey]] and
    * that category (`asking`: the category being asked about when it failed). Retry reads again.
    */
  private def fromCommons[A](round: Round, sourceId: Long, categories: Seq[String], asking: => Option[String])(
      read: => A)(failed: IntakeChunk => A): A =
    try read
    catch {
      case NonFatal(e) =>
        val failure = e match {
          // the admin's name to correct, not Commons failing (CommonsSource.listPage refuses an illegal title)
          case mw: org.scalawiki.dto.MwException if mw.code == "invalidtitle" =>
            JobError(CategoryInvalidKey, Seq(asking.getOrElse(categories.mkString(", "))))
          case _ =>
            val reference = controllers.Secured.newReference()
            logger.error(s"commons_category_unread roundId=${round.getId} sourceId=$sourceId ref=$reference", e)
            JobError(CategoryUnavailableKey, Seq(categories.mkString(", ")), Some(reference))
        }
        failed(IntakeChunk(sourceId, categories, Nil, over = false, failure = Some(failure)))
    }

  /** The refusal of a listed or counted chunk (R6b), if it refuses: a name that is no title, Commons failing, over
    * the limit, or no file. The categories' names and their number (one, or more for "either category").
    */
  private[distribution] def intakeRefusal(chunk: IntakeChunk): Option[JobError] = {
    val names = chunk.categories.mkString(", ")
    val count = chunk.categories.size.toString
    if (chunk.failure.isDefined) chunk.failure
    else if (chunk.over) Some(JobError(CategoryTooLargeKey, Seq(names, RoundSourceSnapshot.MaxLines.toString, count)))
    else if (chunk.titles.isEmpty) Some(JobError(CategoryEmptyKey, Seq(names, count)))
    else None
  }

  /** The refusal [[intakeCount]] prepared for a job's Commons category version still to list (R6b), if any: the
    * step fails with it before building its context, so no category is read.
    */
  private[distribution] def countRefusal(chunk: Option[IntakeChunk])(implicit session: DBSession): Option[JobError] =
    chunk.filter(c => c.over || c.unavailable).filter(c => DistributionSource.needsIntake(c.sourceId)).flatMap(intakeRefusal)

  /** One step of a Commons category version's intake (R6b): the files [[nextIntakeChunk]] listed written as the
    * version's lines, `pending`, so that [[resolveStep]] looks them up as a pasted list's; under the round's lock,
    * only while the version has no line ([[DistributionSource.needsIntake]]: a repeated step writes nothing).
    * Refused with a key, nothing written ([[intakeRefusal]]): Commons failing, categories with no file, or over
    * [[RoundSourceSnapshot.MaxLines]] files. All its lines in this one step (up to 100,000 rows, as a pasted list's
    * save writes its lines in one transaction; db practices): a version has all its lines or none, which
    * [[DistributionSource.needsIntake]] reads. Lock order: the caller's `job`, `round`, `round_source_input`.
    */
  private[distribution] def intakeStep(roundId: Long, sourceId: Long, chunk: Option[IntakeChunk])(implicit
      session: DBSession): IntakeStep =
    if (!DistributionSource.needsIntake(sourceId)) IntakeStep.Unneeded
    else chunk.filter(_.sourceId == sourceId) match {
      case None => IntakeStep.NotPrepared
      case Some(listed) => intakeRefusal(listed) match {
        case Some(error) => IntakeStep.Refused(error)
        case None =>
          RoundWrites.lock(Seq(roundId))
          // read again under the round's lock
          if (!DistributionSource.needsIntake(sourceId)) IntakeStep.Unneeded
          else {
            RoundSourceSnapshot.writeLines(sourceId, listed.titles)
            IntakeStep.Listed(listed.titles.size)
          }
      }
    }

  /** The job's context, built once per run; or the refusal of the round's rounds to leave out
    * ([[excludedRounds]], [[requireNoExcluderBusy]]): a refusal of our own checks, which fails the
    * job with its message ([[refused]]) rather than as a crash.
    */
  private def contextOf(job: Job): Either[ExcludeRoundsRefused, Context] =
    contexts.get(job.id) match {
      case Some(c) => Right(c)
      case None =>
        try Right(contexts.getOrElseUpdate(job.id,
            context(roundIdOf(job), Some(jobAverageRules(job)), Some(jobRejectedMode(job)),
              distribute = distributeMode(job), checkPrevious = !listOnly(job) && !distributeMode(job),
              checkJurors = !fillOnly(job), sourceId = (job.params \ "sourceId").asOpt[Long], jobSource = true)))
        catch { case refusal: ExcludeRoundsRefused => Left(refusal) }
    }

  /** The job failed by a refusal of its round's rounds to leave out: its message key and arguments
    * (the job page shows them in the reader's language), logged at WARN, no stack trace.
    */
  private def refused(job: Job, refusal: ExcludeRoundsRefused): StepResult = {
    logger.warn(s"Job ${job.id} (${job.kind}): round ${roundIdOf(job)}'s distribution refused: ${refusal.text}")
    val st = stateOf(job)
    StepResult.Failed(JobError(refusal.refusal.key, refusal.refusal.args), Json.toJsObject(st), progress(st))
  }

  override def forget(jobId: Long): Unit = {
    contexts.remove(jobId)
    intakeChunks.remove(jobId)
    listChunks.remove(jobId)
    resolveChunks.remove(jobId)
    uploadChunks.remove(jobId)
  }

  /** Hooks for tests: run in a chunk's transaction before and after its rows are inserted. */
  protected def beforeInsert(round: Round, images: Seq[Image])(implicit session: DBSession): Unit = ()
  /** A hook for tests: run in a re-apply's scan step, after its vote check, before its rows are pruned. */
  protected def beforePrune(round: Round, pageIds: Seq[Long])(implicit session: DBSession): Unit = ()
  protected def afterInsert(round: Round, rows: Seq[Vote])(implicit session: DBSession): Unit = ()

  /** The files of `round`'s category rule (its first and second operands) as the version `sourceId` filters by
    * them ([[RoundDistributionHandler.filterRuleOf]]: a Commons category's, its second category only), read from
    * Commons now, uncached, as a fill reads them ([[contextFor]] without `categoryIds`): the source preview
    * ([[RoundSourcePreviewHandler]]) reads them once per run, outside any transaction, and builds its
    * two contexts (with and without the conflicts of interest) from the same files.
    */
  private[distribution] def freshCategoryIds(round: Round, sourceId: Option[Long]): (Iterable[Long], Iterable[Long]) = {
    round.categoryRule.requireValid()
    val rule = RoundDistributionHandler.filterRuleOf(round.categoryRule, sourceId)
    (distributeImages.categoryFileIds(rule.first), distributeImages.categoryFileIds(rule.second))
  }

  /** What the steps need. Rated previous rounds score their files by `averageRules` if given (a
    * job's, per previous round, [[jobAverageRules]]), else by their own rule ("Count new files":
    * as a job queued now); "rejected by at least N" is applied by `rejectedMode` if given (a
    * job's, [[jobRejectedMode]]), else by the round's own mode.
    */
  private def context(roundId: Long, averageRules: Option[Long => AverageRule],
      rejectedMode: Option[RejectedMode] = None, countOnly: Boolean = false, distribute: Boolean = false,
      checkPrevious: Boolean = true, checkJurors: Boolean = true,
      categoryIds: Option[(Iterable[Long], Iterable[Long])] = None, sourceId: Option[Long] = None,
      jobSource: Boolean = false): Context =
    contextFor(Round.findById(roundId).getOrElse(throw new NoSuchElementException(s"Round $roundId not found")),
      averageRules, rejectedMode, countOnly, distribute, checkPrevious, checkJurors, categoryIds,
      sourceId = sourceId, jobSource = jobSource)

  /** [[context]] of `round` as given: a stored round's, or the round form's settings as posted (the cut
    * picker's ranking of a round not saved yet: no jurors, read only). `categoryIds`: its category
    * rule's files, read by the caller before its session ([[pickerCategoryIds]]); else read here.
    */
  private[distribution] def contextFor(round: Round, averageRules: Option[Long => AverageRule],
      rejectedMode: Option[RejectedMode], countOnly: Boolean, distribute: Boolean,
      checkPrevious: Boolean, checkJurors: Boolean,
      categoryIds: Option[(Iterable[Long], Iterable[Long])] = None, includeVoteChoices: Boolean = false,
      sourceId: Option[Long] = None, jobSource: Boolean = false): Context = {
    val prevRounds = RoundDistributionHandler.previousRounds(round)
      .map(p => averageRules.filterNot(_ => p.isBinary).fold(p)(rules => p.copy(averageRule = rules(p.getId))))
    // a job's run refuses a round to leave out that is being distributed itself (its files still
    // coming); "Count new files" only reads, and counts by the files it has now
    // a distribute (P3) reads no candidates and adds no row: neither check applies to it
    val excluded = if (distribute) Nil else RoundDistributionHandler.excludedRounds(round, checkBusy = !countOnly)
    // and the reverse: a round leaving out this one's files being distributed now (its job reads
    // them as they are) refuses this run; the service checks it before queueing, this is the backstop
    if (!countOnly && !distribute) RoundDistributionHandler.requireNoExcluderBusy(round)
    // and a previous round having a juror added (its votes moving): the service checks it before
    // queueing, this is the backstop (a distribute reads no votes of them)
    if (!countOnly && checkPrevious) RoundDistributionHandler.requireNoPreviousRebalance(round)
    val jurors = round.id.fold(IndexedSeq.empty[User])(User.distributionJurors(_).sortBy(_.getId).toIndexedSeq)
    // a fill (P3) gives no file to a juror: a round held in review may have none yet (they are
    // chosen before its Distribute, which checks them); "Count new files" only counts
    if (checkJurors && !countOnly) DistributeImages.checkJury(round, jurors)
    val categoryRule = round.categoryRule
    if (!distribute) categoryRule.requireValid()
    val listSource = if (jobSource) sourceId else round.id.flatMap(DistributionSource.currentList(_))
    // a Commons category version's files are its categories' (R6b): only "in both"'s or "leave out"'s second
    // category is read
    val filterRule = RoundDistributionHandler.filterRuleOf(categoryRule, listSource)
    // from Commons: a distribute applies no filter, so it fetches none (and runs while Commons is down)
    val (firstCategoryIds, secondCategoryIds) =
      if (distribute) (Nil, Nil)
      else categoryIds.getOrElse(
        (distributeImages.categoryFileIds(filterRule.first), distributeImages.categoryFileIds(filterRule.second)))
    val prev = prevRounds.headOption
    val perImage = if (round.distribution == 0) jurors.size else round.distribution
    // read once per job run: a membership changed later applies to the next distribution
    val coi = if (round.excludeCoi) CoiMembers.forContest(round.contestId) else Map.empty[String, CoiMembers.Member]
    val votes = PrevVotes(
      rated = prev.isDefined && round.selectedByFilter.isDefined,
      // Historical worst marks still count. "Only" with a source that cannot reject keeps no files.
      rejectedBy = round.rejectedByFilter.filter(_ =>
        prevRounds.exists(_.rejects) || (prev.isDefined && jobMode(rejectedMode, round) == RejectedMode.Only)),
      rejectedMode = jobMode(rejectedMode, round),
      grades = prev.exists(!_.isBinary))
    // A legacy approval filter on a rated source changes its denominator before aggregation.
    // Keep that ranking on its existing path. The form offers approvals for yes/no sources only.
    val voteSelection = Option.when(includeVoteChoices && !(votes.grades && votes.rated))(
      VoteFilterChoices.Selection(round.selectedByFilter, votes.rejectedBy, votes.rejectedMode))
    val imageRound = if (voteSelection.isDefined) round.copy(prevSelectedBy = None) else round
    Context(
      round = round,
      prevRounds = prevRounds,
      jurors = jurors,
      perImage = perImage,
      // The preview needs every passing source row until it has applied and counted the vote filters.
      filter = distributeImages.perImageFilters(imageRound, prevRounds, firstCategoryIds, secondCategoryIds, coi.keySet,
        distinctFiles = voteSelection.isEmpty, filterRule = Some(filterRule)),
      coi = coi,
      votes = votes,
      topN = prev.flatMap(_ => round.topImages),
      // none for a round from before V72: the legacy rule, by the rate sum (ratedRows)
      topOrder = prev.filter(_.isBinary).flatMap(_ => round.topBinaryOrder),
      categoryId =
        if (prevRounds.isEmpty) ContestJuryJdbc.findById(round.contestId).flatMap(_.categoryId) else None,
      listSource = listSource,
      // a file's row of each previous round is scored by that round's ([[DistributionSource.rank]])
      denominators = prevRounds.map(p => p.getId -> denominatorOf(p)),
      excluded = excluded,
      windowSize = math.max(1, math.min(MaxWindow, chunkRows / math.max(1, perImage))),
      voteSelection = voteSelection,
      upload = round.uploadWindow
    )
  }

  /** The files of `files` the round takes: its per-image filters ([[Context.filter]]), then its
    * upload-date rule (V121, the maintainer's decision 4 of 2026-11-30), with what the rule left out
    * ([[UploadTally]]). The one evaluator of the fill, a re-apply's scan, "Distribute new files", "Count
    * new files", the top-N's ranking and the cut picker: a file gets the same decision in each. A list
    * source's candidates are decided by the first upload its version recorded (`round_source_file`), any
    * other file by its shared `images` row; unknown (not checked, or no time) is never taken.
    */
  private def eligible(c: Context, files: Seq[ImageWithRating], list: Boolean = true)(implicit
      session: DBSession): (Seq[ImageWithRating], UploadTally) = {
    val (passed, leftOut) = decided(c, files, list, unknownPasses = false)
    (passed, UploadTally.of(leftOut))
  }

  /** [[eligible]]'s files taken, and those its upload-date rule left out (page id, title, decision). `unknownPasses`:
    * a file whose first upload is not checked yet is taken too (and not left out).
    */
  private def decided(c: Context, files: Seq[ImageWithRating], list: Boolean, unknownPasses: Boolean)(implicit
      session: DBSession): (Seq[ImageWithRating], Seq[(Long, String, UploadWindow.Decision)]) = {
    val passed = c.filter(files)
    c.upload match {
      case None => (passed, Nil)
      case Some(window) =>
        val ids = passed.map(_.pageId).distinct
        val known = c.listSource.filter(_ => list).fold(DistributionSource.firstUploadsOf(ids))(
          DistributionSource.listFirstUploadsOf(_, ids))
        def takes(d: UploadWindow.Decision) = d == UploadWindow.InWindow || (unknownPasses && d == UploadWindow.Unknown)
        val each = passed.map(f => (f, window.decide(known.get(f.pageId))))
        (each.collect { case (f, d) if takes(d) => f },
          each.collect { case (f, d) if !takes(d) => (f.pageId, f.image.title, d) })
    }
  }

  /** [[eligible]] as a filter, for the top-N's ranking and the cut picker: with `tally`, the files its
    * rule left out added to it (by page id: each file once, whatever rows of it the ranking read). `unknownPasses`:
    * the date rule taken as passed by a file whose first upload is not checked yet (the source preview's and R4's
    * "upload time not checked: kept", which must pass every other rule).
    */
  private[distribution] def eligibleFilter(c: Context, tally: Option[mutable.LinkedHashMap[Long, (String, UploadWindow.Decision)]] = None,
      unknownPasses: Boolean = false)(
      implicit session: DBSession): Seq[ImageWithRating] => Seq[ImageWithRating] =
    if (c.upload.isEmpty) c.filter
    else files => {
      val (passed, leftOut) = decided(c, files, list = true, unknownPasses)
      tally.foreach(t => leftOut.foreach { case (id, title, d) => if (!t.contains(id)) t(id) = (title, d) })
      passed
    }


  /** The denominator of a file's score in previous round `p`, as [[ImageWithRating.totalRate]]
    * has it: a yes/no round's jurors; a rated round's by its rule.
    */
  private def denominatorOf(p: Round): Denominator =
    if (p.isBinary) Denominator.Const(p.numberOfAssignedJurors)
    else p.averageRule match {
      case AverageRule.Rated    => Denominator.PerImageRated
      case AverageRule.Assigned => Denominator.PerImage
      // the sum itself: the score a sum round shows
      case AverageRule.Sum      => Denominator.Const(1)
    }

  /** The files of `titles`, the pasted list's from the `index`th, as Commons has them (one
    * request, with their text; their authors as an import gets them,
    * [[ImageText.imagesWithAuthors]]): those not stored, to insert; the stored ones, usually
    * imported with the contest already, and those of them Commons now has otherwise, to
    * update as an import does ([[ImageService.withStoredText]]): a file another contest
    * stored may have an author from before authors were resolved, and the round's conflicts
    * of interest are read from it.
    */
  private def listChunk(round: Round, index: Int, titles: Seq[String]): ListChunk = {
    val contest = ContestJuryJdbc
      .findById(round.contestId)
      .getOrElse(throw new NoSuchElementException(s"Contest ${round.contestId} not found"))
    val template = ContestKind.monumentIdTemplate(contest)
    val pages = commons.filesByTitles(titles, info = true, text = true)
    val images = ImageText.imagesWithAuthors(pages, contest, template, commons)
    val found = images.map(_.pageId).toSet
    // by the listed titles and the fetched ones: a file renamed since is stored under either
    val stored = ImageJdbc.findByTitles((titles ++ images.map(_.title)).distinct).distinctBy(_.pageId)
    val storedById = stored.map(i => i.pageId -> i).toMap
    val textless = pages.filter(_.text.isEmpty).flatMap(_.id).toSet
    val refreshed = images.flatMap { i =>
      storedById.get(i.pageId).map(ImageService.withStoredText(i, _, text = !textless.contains(i.pageId), template.isDefined))
    }
    val storedTitles = stored.map(_.title).toSet
    // a missing title, or a page that isn't a file, unless stored
    val missing = pages.filterNot(_.id.exists(found.contains)).map(_.title).distinct.filterNot(storedTitles.contains)
    // a stored title is the stored file, as before, also when Commons now has another file
    // (another page id) of that name: the stored one was deleted there and a new one uploaded
    val fresh = images.filterNot(i => storedById.contains(i.pageId) || storedTitles.contains(i.title))
    // their first uploads, those not checked yet (outside any transaction, as the rest)
    val uploads = FirstUploadIntake.fetch(commons, images.map(_.pageId))
    if (uploads.failedBatches > 0) logUnanswered(round, uploads)
    ListChunk(index, titles.size, stored, fresh, ImageService.changedImages(refreshed, stored), missing, uploads)
  }

  /** The list source's `lines` (line number, as submitted) as Commons has their files: by title, and,
    * for a title Commons gives under another one, by its redirects ([[CommonsSource.titleTargets]]),
    * so that only files a line names are taken, never guessed.
    */
  private def resolveChunk(round: Round, lines: Seq[(Int, String)]): ResolveChunk = {
    val contest = ContestJuryJdbc
      .findById(round.contestId)
      .getOrElse(throw new NoSuchElementException(s"Contest ${round.contestId} not found"))
    val titles = lines.flatMap { case (_, raw) => RoundSourceSnapshot.titleOf(raw) }.distinct
    val pages = if (titles.isEmpty) Nil else commons.filesByTitles(titles, info = true, text = true)
    val usable = pages.filter(p => p.id.isDefined && p.images.headOption.exists(i => i.width.isDefined && i.height.isDefined))
    val images = ImageText.imagesWithAuthors(usable, contest, ContestKind.monumentIdTemplate(contest), commons)
      .distinctBy(_.pageId)
    val byTitle = images.map(i => i.title -> i).toMap
    val missing = pages.filter(_.missing).map(_.title).toSet
    val unmatched = titles.filterNot(t => byTitle.contains(t) || missing.contains(t))
    val targets = if (unmatched.isEmpty) Map.empty[String, String] else commons.titleTargets(unmatched)
    // the files' first uploads, those not checked yet: the resolve step records them on `images` and
    // in the list's version (round_source_file)
    val uploads = FirstUploadIntake.fetch(commons, images.map(_.pageId))
    if (uploads.failedBatches > 0) logUnanswered(round, uploads)
    ResolveChunk(lines.head._1, lines, byTitle, missing, targets, uploads)
  }

  /** A first-upload lookup of a fill whose requests failed: its files stay unchecked (root's backfill
    * asks again), and the fill goes on. Logged with the first failure's reference.
    */
  private def logUnanswered(round: Round, uploads: CommonsSource.FirstUploads): Unit =
    logger.warn(s"first_upload_unchecked roundId=${round.getId} files=${uploads.unanswered} " +
      s"failedBatches=${uploads.failedBatches} of=${uploads.batches} ref=${uploads.reference.getOrElse("-")}")

  // ── job creation, failure, cancel, retry ───────────────────────────────────

  /** The new job's state: freezes the previous rounds, in the creating transaction. A job
    * that only adds a pasted list (`listOnly`) doesn't read them: it starts with the list,
    * and freezes nothing.
    */
  def initialState(round: Round, listOnly: Boolean = false, distribute: Boolean = false,
      completingCreation: Boolean = true, reapply: Boolean = false)(implicit session: DBSession): JsObject =
    if (listOnly) Json.toJsObject(DistributionState(phase = Phase.List))
    else if (distribute) {
      // a distribute reads no votes: it freezes them only to close them at its end, as a creation
      // does (§6 "Job"); one that completes no creation leaves them as they are
      val prevIds = if (completingCreation) round.previousIds else Nil
      Round.freeze(prevIds)
      Json.toJsObject(DistributionState(phase = Phase.Assign, frozen = prevIds))
    } else {
      val prevIds = round.previousIds
      // a fill reads them
      Round.freeze(prevIds)
      Json.toJsObject(DistributionState(phase = firstFillPhase(round, reapply), frozen = prevIds))
    }

  /** A fill's first phase ([[initialState]]). */
  private def firstFillPhase(round: Round, reapply: Boolean)(implicit session: DBSession): String = {
    val topN = round.previousIds.headOption.flatMap(_ => round.topImages)
    // a re-apply (P3-5) scans the round's files first (after the top-N's ranking)
    // a list source's lines are looked up first (its version not resolved yet)
    // (a Commons category's files listed first, R6b)
    val unresolved = DistributionSource.currentList(round.getId).exists(id =>
      DistributionSource.hasPending(id) || DistributionSource.needsIntake(id))
    // with an upload-date rule (V121), the candidates' first uploads not known yet are looked up first
    // (a list being resolved looks its files up there): every fill and re-apply asks again
    val dated = Round.findById(round.getId).fold(round.uploadWindow)(_.uploadWindow).isDefined
    if (dated && !unresolved) Phase.Uploads else if (topN.isDefined) Phase.Rank
    else if (unresolved) Phase.Resolve else if (reapply) Phase.Scan else Phase.Distribute
  }

  /** "Distribute new files" after R4's source edit ([[RoundMembershipHandler]]): a fill of the distributed `round`
    * (as stored, its new settings) that distributes after it (`distributeAfter`, its files `new_files`), pinned to
    * its source version now (the one the edit wrote), ranking a top N with the round's disqualified files skipped
    * (`skipDq`, D17: the preview's "replacing disqualified files"). Queued by the scheduler as the edit's job ends
    * ([[StepResult.Done.followUp]]); its previous rounds are frozen only once it is queued: the caller's
    * `onFollowUpQueued` freezes the ids returned, as [[endFill]] hands its distribute over.
    */
  def sourceEditFollowUp(round: Round, createdBy: Option[Long])(implicit session: DBSession): (NewJob, Seq[Long]) = {
    val roundId = round.getId
    val previous = if (round.previousIds.isEmpty) Nil else Round.findByIds(round.contestId, round.previousIds)
    val sourceVersion = DistributionSource.currentSource(roundId)
    val params = Json.obj("roundId" -> roundId, "completingCreation" -> false, "mode" -> Mode.Fill,
      "distributeAfter" -> true, "skipDq" -> true, SourceEditFollowUpParam -> true,
      "settings" -> services.RoundService.distributionSettings(round, previous)) ++
      // a list's version, or a Commons category's (R6b): the fill reads its files
      sourceVersion.collect { case (id, mode) if RoundSourceSnapshot.Checked(mode) => Json.obj("sourceId" -> id) }
        .getOrElse(Json.obj()) ++
      sourceVersion.fold(Json.obj()) { case (id, _) => Json.obj("sourceVersion" -> id) }
    (NewJob(kind = Kind, contestId = Some(round.contestId), subjectType = Some(SubjectType), subjectId = Some(roundId),
      dedupeKey = Some(dedupeKey(roundId)), params = params,
      state = Json.toJsObject(DistributionState(phase = firstFillPhase(round, reapply = false), frozen = round.previousIds)),
      progress = Progress(unit = Some("images")), createdBy = createdBy), round.previousIds)
  }

  /** The rounds a `round_conflicts` job's follow-up locks (`newFilesFollowUp`), the round's own among them, for its
    * last step to lock first, in id order (plain reads: what the round and its contest name now).
    */
  def followUpRounds(round: Round)(implicit session: DBSession): Seq[Long] = {
    val excluders = services.RoundLineage.excluders(round, Round.findByContest(round.contestId)).flatMap(_.id)
    (round.previousIds ++ round.excludeRounds ++ excluders :+ round.getId).distinct.sorted
  }

  /** The round form's "Distribute new files", "Add files" or "Also give out the waiting files", asked with its
    * "Leave out conflicts of interest" tick on a stopped round: queued by the scheduler as the `round_conflicts` job's
    * follow-up once that job is done and the round's key is free ([[StepResult.Done.followUp]]), as
    * `RoundService.distributeNewFiles` would have queued it on a round with no job (the final review of part 1 of
    * docs/plans/2026-12-06-disqualify-open-round.md, Y1). In the job's last step, which holds `followUpRounds` locked: the
    * same checks, read now (a change half applied, a failed distribution waiting for its Retry, the rounds left out or
    * leaving it out being distributed, the jurors, a previous round held by a job), a Commons category source read again
    * as a new version, then the job. Its previous rounds are frozen, and its start written in the round's change log, only
    * once it is queued (the caller's `onFollowUpQueued`, with the ids and the asked object returned).
    *
    * @return the job, the rounds to freeze and what was asked (the change log's [[RoundChanges.NewFilesAsked]]); or why
    *         not, a message key: the files asked for are then not distributed, and the caller says so
    */
  def newFilesFollowUp(round: Round, createdBy: Option[Long], ask: NewFilesAsk)(implicit
      session: DBSession): Either[JobError, (NewJob, Seq[Long], JsObject)] = {
    val roundId = round.getId
    RoundDistributionHandler.newFilesRefusal(round, ask).toLeft(()).map { _ =>
      val topUpOnly = ask.topUpOnly
      val listOnly = ask.listOnly
      // a Commons category source (R6b): read again as a new version of the same source, as the save would have
      if (ask.newFiles) for (by <- createdBy; (_, m) <- DistributionSource.currentSource(roundId)
           if m == RoundSourceSnapshot.CommonsCategory)
        RoundSourceSnapshot.write(roundId, round.contestId, by, m, None)
      val previous = if (round.previousIds.isEmpty) Nil else Round.findByIds(round.contestId, round.previousIds)
      val toppingUp = ask.topUpWaiting && !topUpOnly && round.distribution > 0
      val sourceVersion = if (listOnly || topUpOnly) None else DistributionSource.currentSource(roundId)
      val (state, freeze) =
        if (listOnly) (Json.toJsObject(DistributionState(phase = Phase.List)), Nil)
        else if (topUpOnly) (Json.toJsObject(DistributionState(phase = Phase.Assign)), Nil)
        else (Json.toJsObject(DistributionState(phase = firstFillPhase(round, reapply = false), frozen = round.previousIds)),
          round.previousIds)
      val params = jobParams(round, previous, if (topUpOnly) Mode.Distribute else Mode.Fill, completingCreation = false,
        distributeAfter = true, topUpWaiting = topUpOnly || toppingUp, startLogged = createdBy.isDefined,
        sourceVersion = sourceVersion, titles = ask.titles, listOnly = listOnly, extrasToContest = ask.extrasToContest)
      val asked = (if (listOnly || topUpOnly) Json.obj() else Json.obj("files" -> true)) ++
        (if (ask.titles.nonEmpty) Json.obj("listed" -> ask.titles.size) else Json.obj()) ++
        (if (topUpOnly || toppingUp) Json.obj("waiting" -> true) else Json.obj())
      (NewJob(kind = Kind, contestId = Some(round.contestId), subjectType = Some(SubjectType), subjectId = Some(roundId),
        dedupeKey = Some(dedupeKey(roundId)), params = params, state = state, progress = Progress(unit = Some("images")),
        createdBy = createdBy), freeze, asked)
    }
  }

  /** [[end]], with what its committed `link` chunks (or `list` steps) added to the contest's files and no entry logged
    * yet written to the round's change log first (V123, as [[onCancelled]]; CodeRabbit on #275), under the round's
    * lock taken here, in [[onCancelled]]'s order; the state keeps them marked logged, so a Retry or a Cancel doesn't log
    * them again.
    */
  override def onFailed(job: Job, ctx: StepContext): JsObject = {
    implicit val session: DBSession = ctx.session
    val roundId = roundIdOf(job)
    lockRounds(stateOf(job).frozen :+ roundId)
    val logged = logToContest(job, roundId, stateOf(job))
    // its end in the round's settings log, by who queued it, with its error's reference (never an exception's text)
    logEnd(job, roundId, job.createdBy, RoundChanges.Outcome.Failed,
      job.failure.flatMap(_.reference).fold(Json.obj())(r => Json.obj("reference" -> r)))
    end(job, ctx).deepMerge(Json.obj("passes" -> Json.toJson(logged.passes)))
  }

  /** A distribution's end ([[startLogged]]) in the round's settings log ([[RoundChanges.Path.DistributionEnd]]), by
    * `actor` (none without one), with `more`. In the caller's transaction, under the round's lock (`contest_change` after
    * the round, as `to_contest`'s entry, db practices §7.1).
    */
  private def logEnd(job: Job, roundId: Long, actor: Option[Long], outcome: String, more: JsObject = Json.obj())(implicit
      session: DBSession): Unit =
    if (startLogged(job)) Round.findById(roundId).foreach { round =>
      RoundChanges.event(round, actor, RoundChanges.Path.DistributionEnd,
        RoundChanges.job(job.id) ++ RoundChanges.ended(outcome, more))
    }

  /** [[end]]; a creation that never completed (the round still `distributing`) is `cancelled`
    * (round lineage §2.6: an admin cancelled its creation job), by the admin who cancelled it.
    */
  override def onCancelled(job: Job, ctx: StepContext): JsObject = {
    implicit val session: DBSession = ctx.session
    val creating = lockRounds(stateOf(job).frozen :+ roundIdOf(job)).getOrElse(roundIdOf(job), false)
    if (!sourceIsCurrent(job)) throw JobScheduler.CancelRefusal("round.source.stale")
    val roundId = roundIdOf(job)
    // what its committed `link` chunks (or `list` steps) added to the contest's files and no entry logged yet (V123):
    // logged now, under the round's lock taken above; the state keeps it marked logged
    val logged = logToContest(job, roundId, stateOf(job))
    // its end in the round's settings log, by who pressed Cancel; not for a cancel that cancels the round's creation,
    // whose own entry below says it (one line for one event)
    if (!(creating && cancelsCreation(job))) logEnd(job, roundId, ctx.by, RoundChanges.Outcome.Cancelled)
    val ended = end(job, ctx).deepMerge(Json.obj("passes" -> Json.toJson(logged.passes)))
    // locked by end, which runs first
    val distributing = sql"SELECT distributing FROM round WHERE id = $roundId".map(_.boolean(1)).single().getOrElse(false)
    // cancelled by a person (the job page's Cancel): in the round's settings log (RoundChanges), with
    // the status from and to; a cancel without one (shutdown, a script) writes none
    if (distributing && cancelsCreation(job))
      RoundChanges.logged(roundId, ctx.by, ContestChangeJdbc.RoundChanged, RoundChanges.Path.Cancel) {
        Round.setStatus(roundId, Round.Status.Cancelled, ctx.by)
      }
    ended
  }

  /** Cancelling this job cancels its round's creation: a creation's job (or one finishing it). */
  protected def cancelsCreation(job: Job): Boolean =
    (job.params \ "completingCreation").asOpt[Boolean].getOrElse(false) && !fromReview(job) && !distributeMode(job)

  /** Stores what Commons now has of the chunk's stored files that changed, as an import
    * does, with a former title of a renamed one.
    */
  private def updateStored(chunk: ListChunk)(implicit session: DBSession): Unit = {
    val storedTitles = chunk.stored.map(i => i.pageId -> i.title).toMap
    chunk.changed.foreach { image =>
      ImageJdbc.updateIn(image)
      storedTitles.get(image.pageId).filter(_ != image.title).foreach(ImageJdbc.recordRename(_, image.pageId))
    }
  }

  /** Unfreezes the previous rounds, and moves aside the votes of deleted files that the job
    * added ([[settleFiles]]).
    */
  private def end(job: Job, ctx: StepContext): JsObject = {
    implicit val session: DBSession = ctx.session
    val st = stateOf(job)
    val roundId = roundIdOf(job)
    lockRounds(st.frozen :+ roundId)
    Round.release(st.frozen, close = false)
    if (settleFiles(roundId)) ctx.afterCommit(RoundImageCounts.invalidate(roundId))
    Json.toJsObject(st.copy(frozen = Nil))
  }

  /** Freezes the previous rounds again and resumes. After a failed count check the round is
    * rescanned from the start with fresh accounting, as "Distribute new files" would: the
    * images already in it are skipped, the missing ones added. After a distribute's failed end check
    * (or its top-up's) the Retry has the two passes of a first run again ([[Passes.rescanned]],
    * [[Passes.topUpRescanned]] reset). After any other failure it
    * resumes from its cursor, and its next step moves `imagesBefore` by the change of the
    * files others added ([[DistributionState.othersBefore]], `rebase`): the round's count may
    * have changed meanwhile (a file removed from the round, a repair), and the old baseline
    * would fail the count check once for nothing. Its own files are checked exactly
    * ([[DistributionState.ownBefore]]).
    */
  override def onRetry(job: Job, ctx: StepContext): JsObject = {
    implicit val session: DBSession = ctx.session
    forget(job.id) // the jurors and filters are read again
    val st = stateOf(job)
    val roundId = roundIdOf(job)
    // as initialState: a list-only fill reads none; a distribute that completes no creation freezes none
    val completing = (job.params \ "completingCreation").asOpt[Boolean].getOrElse(false)
    val prevIds =
      if (listOnly(job) || (distributeMode(job) && !completing)) Nil
      else Round.findById(roundId).map(_.previousIds).getOrElse(Nil)
    // the round too, as creating the job locks it (RoundConflictsService.queueIn)
    Round.lock((st.frozen ++ prevIds) :+ roundId)
    if (!sourceIsCurrent(job)) throw JobScheduler.RetryRefusal("round.source.stale")
    // a fill queued on a round in review (a re-apply, "Distribute new files" there) only while it still is:
    // distributed since, its files would go to no juror, and a re-apply would delete files of an open round
    if (fillOnly(job) && fromReview(job)) Round.findById(roundId).filterNot(_.inReview).foreach { round =>
      throw JobScheduler.RetryRefusal(ReviewGoneKey, Seq(round.number.toString))
    }
    // not while a previous round is having a juror added (its votes moving; its rebalance would fail
    // on the freeze below): refused, rolling the Retry back, the job staying failed
    if (!listOnly(job)) Round.findById(roundId).foreach { round =>
      try RoundDistributionHandler.requireNoPreviousRebalance(round)
      catch { case e: ExcludeRoundsRefused => throw JobScheduler.RetryRefusal(e.refusal.key, e.refusal.args) }
    }
    // nor while a source edit or a quorum change of the round is half applied, read under the round's lock, under which
    // they record their failure (review of #261)
    Round.findById(roundId).foreach { round =>
      try RoundJobGate.requireNotHalfApplied(round)
      catch { case e: ExcludeRoundsRefused => throw JobScheduler.RetryRefusal(e.refusal.key, e.refusal.args) }
    }
    Round.release(st.frozen, close = false) // nothing, normally: a failure released them
    Round.freeze(prevIds)
    val resumed =
      if (!st.verifyFailed) st.copy(rebase = true)
      else
        st.copy(phase = if (distributeMode(job)) Phase.Assign else if (listOnly(job)) Phase.List
            else if ((job.params \ "sourceId").asOpt[Long].exists(id =>
              DistributionSource.hasPending(id) || DistributionSource.needsIntake(id))) Phase.Resolve
            else if (reapplyMode(job)) Phase.Scan else Phase.Distribute,
          cursor = 0L, candidatesSeen = 0L,
          pruned = st.pruned.copy(count = 0L, leftOut = 0L, leftOutTitles = Nil, uploads = UploadTally()),
          imagesAdded = 0L, rowsAdded = 0L, imagesBefore = None, othersBefore = None, ownBefore = None,
          rebase = false, verifyFailed = false, listIndex = 0, missing = 0L,
          missingTitles = Nil, coiLeftOut = 0L, coiTitles = Nil,
          // a Retry gets the two passes of a first run: its end check and its top-up's go over the round once more
          // before they fail again
          passes = st.passes.copy(recounted = true, rescanned = false, topUpRescanned = false))
    Json.toJsObject(resumed.copy(frozen = prevIds))
  }

  /** `imagesBefore` moved by the change in the round's files this job didn't add. */
  private def rebaseline(st: DistributionState, roundId: Long, jobId: Long)(implicit session: DBSession) =
    (st.imagesBefore, st.othersBefore) match {
      case (Some(before), Some(others)) =>
        // the rows a re-apply pruned since the baseline aren't others' change (`removed` counts them)
        val now = RoundImageJdbc.countNotAddedBy(roundId, jobId) + st.removed
        st.copy(imagesBefore = Some(before + now - others), othersBefore = Some(now), rebase = false)
      case _ => st.copy(rebase = false)
    }

  // ── steps ──────────────────────────────────────────────────────────────────

  def step(job: Job, ctx: StepContext): StepResult = {
    implicit val session: DBSession = ctx.session
    val roundId = roundIdOf(job)
    if (!sourceIsCurrent(job))
      return refused(job, ExcludeRoundsRefused(ExcludeRoundsRefusal("round.source.stale"),
        "round source changed since job was queued"))
    // a Commons category version refused by its count (R6b): before the context, which would read a category
    val countRefused = if (stateOf(job).phase == Phase.Resolve) countRefusal(intakeChunks.get(job.id)) else None
    countRefused match {
      case Some(error) =>
        logger.warn(s"Job ${job.id} (${job.kind}): round $roundId's category source refused: ${error.key}")
        return StepResult.Failed(error, Json.toJsObject(stateOf(job)), progress(stateOf(job)))
      case None => ()
    }
    val c = contextOf(job) match {
      case Right(context) => context
      case Left(refusal)  => return refused(job, refusal)
    }
    val st = stateOf(job) match {
      case s if s.imagesBefore.isEmpty =>
        val total = imageCount(roundId)
        val own = RoundImageJdbc.countAddedBy(roundId, job.id)
        s.copy(imagesBefore = Some(total - s.imagesAdded + s.removed), othersBefore = Some(total - own + s.removed),
          ownBefore = Some(own - s.imagesAdded), rebase = false)
      // the first step after a Retry: what others changed since the baseline isn't a mismatch
      case s if s.rebase => rebaseline(s, roundId, job.id)
      case s             => s
    }

    st.phase match {
      case Phase.Resolve => resolve(job, ctx, st, c)

      case Phase.Uploads => uploads(job, ctx, st, c)

      case Phase.Rank =>
        // a re-apply ranks from scratch, the round's disqualified files skipped (D17)
        val n = c.topN.get
        // the files the upload-date rule left out while ranking the first n + 1 (each once): reported
        val leftOut = mutable.LinkedHashMap.empty[Long, (String, UploadWindow.Decision)]
        def ranked(upTo: Int, tally: Boolean = false) = DistributionSource.rankRows(c.prevRounds.flatMap(_.id), c.votes,
          c.denominators, upTo, eligibleFilter(c, Option.when(tally)(leftOut)), c.topOrder, c.excluded,
          // and R4's "Distribute new files" after a source edit (`skipDq`): its additions are the preview's
          skipDqOf = Option.when(reapplyMode(job) || skipDq(job))(roundId))
        val rows = ranked(n + 1, tally = true)
        // the backstop of the save's check (decided 2026-11-26): the votes frozen now, an N the round
        // form just checked (a new round's, a re-apply's: TopNCheckedParam) must not cut inside a tie
        // (by the score alone, RoundDistributionHandler.tieKey); else the job fails with the form's
        // message, nothing added, and N is chosen again. "Distribute new files" keeps a round's N,
        // chosen before the picker too
        val checked = (job.params \ TopNCheckedParam).asOpt[Boolean].getOrElse(false)
        (if (checked) RoundDistributionHandler.cutInTie(n, rows, ranked(_), c.topOrder, c.denominators.toMap) else None) match {
          case Some(error) => StepResult.Failed(error, Json.toJsObject(st), progress(st))
          case None =>
            val top = rows.take(n).map(_.pageId)
            val tally = UploadTally.of(leftOut.toSeq.map { case (id, (title, d)) => (id, title, d) })
            val next = st.copy(phase = if (reapplyMode(job)) Phase.Scan else Phase.Distribute, ranked = top.sorted,
              total = Some(top.size.toLong + titleCountOf(job)), cursor = 0L,
              pruned = st.pruned.copy(uploads = st.pruned.uploads + tally))
            continue(next)
        }

      case Phase.Scan =>
        // a re-apply (P3-5, D16): the round's `fill` files from before this job, a window by page id,
        // checked against the filters as they are now; those that no longer pass are deleted, only
        // while the round has no vote (read under its lock, which every vote writer takes first).
        // `list`, `new_files`, `manual` and disqualified rows, and those this job adds, stay.
        RoundWrites.lock(Seq(roundId))
        if (RoundImageJdbc.hasVotes(roundId))
          StepResult.Failed(JobError(ReapplyVotedKey, Seq(c.round.number.toString)), Json.toJsObject(st), progress(st))
        else {
          val ids = RoundImageJdbc.filledWindow(roundId, job.id, st.cursor, c.windowSize)
          if (ids.isEmpty) continue(st.copy(phase = Phase.Distribute, cursor = 0L))
          else {
            val passing: Set[Long] =
              if (c.topN.isDefined) st.ranked.toSet
              else eligible(c, candidates(c, roundId, st.cursor, ids.max, restrictTo = Some(ids)))._1.map(_.pageId).toSet
            val gone = ids.filterNot(passing.contains)
            val titles =
              if (gone.isEmpty || st.removedTitles.size >= MaxMissingTitles) Nil
              else ImageJdbc.findByPageIds(gone.take(MaxMissingTitles - st.removedTitles.size)).values.map(_.title).toSeq.sorted
            beforePrune(c.round, gone)
            val pruned = RoundImageJdbc.prune(roundId, gone)
            if (pruned > 0) ctx.afterCommit(RoundImageCounts.invalidate(roundId))
            continue(st.copy(cursor = ids.max,
              pruned = Pruned(st.removed + pruned, (st.removedTitles ++ titles).take(MaxMissingTitles),
                st.removedTotal + pruned)))
          }
        }

      case Phase.Distribute =>
        val st1 = if (st.total.isDefined) st else st.copy(total = Some(estimate(c, st) + titleCountOf(job)))
        val window = nextWindow(c, st1)
        if (window.size == 0)
          continue(st1.copy(phase = if (titleCountOf(job) > 0) Phase.List else afterAdding(job, c), cursor = 0L))
        else {
          // the round for update first (RoundWrites), so the candidates (and their anti-join on
          // the round's files) are read with every other structural writer of it held off;
          // then the files' current monument ids (h6)
          RoundWrites.lock(Seq(roundId))
          // the candidates the round's rules take, and those its upload-date rule left out (a top N's
          // ranked files passed it while ranking)
          val (read, dated): (Seq[Image], UploadTally) =
            if (c.topN.isDefined) (DistributionSource.imagesIn(window.ids, roundId), UploadTally())
            else {
              val (taken, tally) = eligible(c, candidates(c, roundId, st1.cursor, window.last))
              (taken.map(_.image), tally)
            }
          val passed = withLockedMonumentIds(read)
          // a list's checked files that no longer pass (deleted, the rules, a round left out): left out, listed
          val leftOut = c.listSource.fold(Seq.empty[String])(id =>
            DistributionSource.listLeftOut(id, roundId, window.ids, passed.map(_.pageId).toSet))
          // the round's files "also added to the contest's files" (V123): by the `link` step after the last adding
          // step, the files already in the round included (the workflow review's Q7b), not here
          // a fill for review adds the files only (no votes); one pass gives them to the jurors too
          val rows = if (fillOnly(job)) Nil else DistributeImages.assign(c.round, passed, c.jurors, st1.position)
          beforeInsert(c.round, passed)
          if (fillOnly(job)) RoundImageJdbc.addFilled(roundId, passed.map(_.pageId), origin(job, listed = false))
          else DistributeImages.insertRows(rows, origin(job, listed = false))
          afterInsert(c.round, rows)
          if (passed.nonEmpty) ctx.afterCommit(RoundImageCounts.invalidate(roundId))
          continue(
            st1.copy(
              cursor = window.last,
              position = st1.position + (if (fillOnly(job)) 0 else passed.size),
              candidatesSeen = st1.candidatesSeen + window.size,
              imagesAdded = st1.imagesAdded + passed.size,
              rowsAdded = st1.rowsAdded + rows.size,
              pruned = st1.pruned.copy(leftOut = st1.pruned.leftOut + leftOut.size,
                leftOutTitles = (st1.pruned.leftOutTitles ++ leftOut).take(MaxMissingTitles),
                uploads = st1.pruned.uploads + dated)
            )
          )
        }

      case Phase.List =>
        val st1 = if (st.total.isDefined) st else st.copy(total = Some(titleCountOf(job).toLong))
        if (st1.listIndex >= titleCountOf(job)) continue(st1.copy(phase = afterAdding(job, c), cursor = 0L))
        else
          listChunks.get(job.id).filter(_.index == st1.listIndex) match {
            // prepared for another position: the next turn prepares this one
            case None => continue(st1)
            // the params have fewer titles than they count
            case Some(chunk) if chunk.titles == 0 => continue(st1.copy(phase = afterAdding(job, c), cursor = 0L))
            case Some(chunk) =>
              // the round first (share mode), the lock order: updateStored locks the stored
              // files' images and their votes (monument ids), some in this round, before the
              // chunk's insert would lock the round; a criteria change (the round for update,
              // then its votes) deadlocked with that
              // a structural write of this round and, through the changed stored files' monument
              // ids, of every round those files are in: all those rounds for update first
              // (RoundWrites), then the changed files in page order (h2), with the files whose first
              // upload is recorded in the same set (their rounds are not locked: upload facts are
              // not round membership), then the rest
              val changedIds = chunk.changed.map(_.pageId)
              RoundWrites.lockForFiles(changedIds, Seq(roundId))
              RoundWrites.lockFiles((changedIds ++ chunk.firstUploads.found.keys).distinct)
              ImageJdbc.insertIgnore(chunk.fetched)
              FirstUploadIntake.write(chunk.firstUploads.found)
              updateStored(chunk)
              if (chunk.changed.nonEmpty) ctx.afterCommit(RegionCountCache.invalidateMonumentIds())
              val listed = withLockedMonumentIds(
                DistributionSource.imagesIn((chunk.stored ++ chunk.fetched).map(_.pageId).distinct.sorted, roundId))
              // a round that leaves out conflicts of interest leaves them out of its list too
              val conflicts = listed.flatMap(image => CoiMembers.matchOf(c.coi)(image.author).map(image -> _))
              val conflictIds = conflicts.map(_._1.pageId).toSet
              val noConflicts = listed.filterNot(i => conflictIds.contains(i.pageId))
              // and its upload-date rule (V121: a hard block, no per-file exception), by the first uploads
              // just recorded or stored before
              val (passed, dated) = c.upload.fold((noConflicts, UploadTally())) { window =>
                val known = DistributionSource.firstUploadsOf(noConflicts.map(_.pageId))
                val each = noConflicts.map(i => (i, window.decide(known.get(i.pageId))))
                (each.collect { case (i, UploadWindow.InWindow) => i },
                  UploadTally.of(each.collect { case (i, d) if d != UploadWindow.InWindow => (i.pageId, i.title, d) }))
              }
              // "Also add these files to the contest's files" (R6a), if ticked for the extra files: before the round's
              // rows (lock order: images, the contest's category, then vote and round_image, db practices §7.1)
              val linked = alsoToContest(extrasToContest(job), c.round.contestId, passed.map(_.pageId), ctx, st1)
              val rows = if (fillOnly(job)) Nil else DistributeImages.assign(c.round, passed, c.jurors, st1.position)
              beforeInsert(c.round, passed)
              if (fillOnly(job)) RoundImageJdbc.addFilled(roundId, passed.map(_.pageId), origin(job, listed = true))
              else DistributeImages.insertRows(rows, origin(job, listed = true))
              afterInsert(c.round, rows)
              if (passed.nonEmpty) ctx.afterCommit(RoundImageCounts.invalidate(roundId))
              continue(
                linked.copy(
                  listIndex = chunk.index + chunk.titles,
                  position = st1.position + (if (fillOnly(job)) 0 else passed.size),
                  candidatesSeen = st1.candidatesSeen + chunk.titles,
                  imagesAdded = st1.imagesAdded + passed.size,
                  rowsAdded = st1.rowsAdded + rows.size,
                  missing = st1.missing + chunk.missingTitles.size,
                  missingTitles = (st1.missingTitles ++ chunk.missingTitles).take(MaxMissingTitles),
                  coiLeftOut = st1.coiLeftOut + conflicts.size,
                  coiTitles = (st1.coiTitles ++ conflicts.map { case (i, m) => s"${i.title} (${m.describe})" })
                    .take(MaxMissingTitles),
                  pruned = st1.pruned.copy(uploads = st1.pruned.uploads + dated)
                )
              )
          }

      case Phase.Link => link(job, ctx, st, c)

      case Phase.Verify =>
        val count = imageCount(roundId)
        val expected = st.imagesBefore.getOrElse(0L) + st.imagesAdded - st.removed
        // its own files exactly: what it added is all there, whatever others changed
        val own = st.ownBefore.map(_ => RoundImageJdbc.countAddedBy(roundId, job.id))
        val ownExpected = st.ownBefore.map(_ + st.imagesAdded)
        val reported =
          if (count != expected) Some(expected)
          else if (own != ownExpected) Some(count - own.get + ownExpected.get) // the total its own files should give
          else None
        if (reported.isDefined)
          StepResult.Failed(
            JobError(JobError.CountMismatchKey, Seq(roundId, count, reported.get).map(_.toString)),
            Json.toJsObject(st.copy(verifyFailed = true)),
            progress(st)
          )
        else if (fillOnly(job)) endFill(job, ctx, st)
        else complete(job, ctx, st, c)

      case Phase.Assign =>
        val st1 = if (st.total.isDefined) st else st.copy(total = Some(RoundImageJdbc.undistributedCount(roundId)))
        // the round for update first (RoundWrites): its files and their votes read with every other
        // structural writer held off; then the files' current monument ids (h6)
        RoundWrites.lock(Seq(roundId))
        val ids = RoundImageJdbc.undistributedWindow(roundId, st1.cursor, c.windowSize)
        // then, if ticked, the files waiting for a juror (round-editing plan §7)
        if (ids.isEmpty)
          continue(st1.copy(phase = if (topUpWaiting(job) && c.round.distribution > 0) Phase.TopUp else Phase.Complete, cursor = 0L))
        else {
          val found = ImageJdbc.findByPageIds(ids)
          val images = withLockedMonumentIds(ids.flatMap(found.get))
          val rows = DistributeImages.assign(c.round, images, c.jurors, st1.position)
          beforeInsert(c.round, images)
          DistributeImages.insertRows(rows, origin(job, listed = false))
          afterInsert(c.round, rows)
          if (rows.nonEmpty) ctx.afterCommit(RoundImageCounts.invalidate(roundId))
          continue(st1.copy(cursor = ids.max, position = st1.position + images.size,
            candidatesSeen = st1.candidatesSeen + ids.size, imagesAdded = st1.imagesAdded + images.size,
            rowsAdded = st1.rowsAdded + rows.size))
        }

      case Phase.TopUp => topUp(job, ctx, st, c)

      case Phase.Complete =>
        // per job (§6 "Count checks"): every file this round still has to give is given now, read
        // under the round's lock (every writer of its files holds it)
        RoundWrites.lock(Seq(roundId))
        val left = RoundImageJdbc.undistributedCount(roundId)
        // a file restored on Commons below the cursor meanwhile: once more over the round
        if (left > 0 && !st.rescanned) continue(st.copy(phase = Phase.Assign, cursor = 0L, passes = st.passes.copy(rescanned = true)))
        else if (left > 0)
          // files left without jurors after the second pass: its own key, not the fill's count check's
          StepResult.Failed(
            JobError(JobError.DistributeLeftKey, Seq(c.round.number, left).map(_.toString)),
            Json.toJsObject(st.copy(verifyFailed = true)),
            progress(st)
          )
        else complete(job, ctx, st, c)

      case other => throw new IllegalStateException(s"Job ${job.id}: unknown phase $other")
    }
  }

  /** One step of a list source's lookup (phase "resolve", decided 2026-11-29: the list is checked by the
    * round's fill, not on the request): the lines [[prepare]] looked up, each with its outcome, and the
    * files they name, with the information Commons gave (`round_source_file`, apart from the shared
    * `images` row; a file not stored is inserted there, a stored one is not changed but for its first
    * upload, recorded once when Commons answered it, [[FirstUploadIntake]]) and whether the
    * round's rules take it now (eligible or not: its filters, conflicts of interest, the rounds it
    * leaves out). Then the next lines; when none is left, the fill (a re-apply's scan first).
    */
  private def resolve(job: Job, ctx: StepContext, st: DistributionState, c: Context)(implicit
      session: DBSession): StepResult = {
    val sourceId = c.listSource.getOrElse(throw new IllegalStateException(s"Job ${job.id}: no list to resolve"))
    // a Commons category's files first, written as the version's lines (R6b)
    intakeStep(roundIdOf(job), sourceId, intakeChunks.get(job.id)) match {
      case IntakeStep.Unneeded => resolveLines(job, st, c, sourceId)
      // prepared for no run of ours: the next turn prepares it
      case IntakeStep.NotPrepared => continue(st)
      // the lines counted by the next step (the progress' total)
      case IntakeStep.Listed(_) =>
        intakeChunks.remove(job.id)
        continue(st.copy(total = None))
      case IntakeStep.Refused(error) =>
        logger.warn(s"Job ${job.id} (${job.kind}): round ${roundIdOf(job)}'s category source refused: ${error.key}")
        StepResult.Failed(error, Json.toJsObject(st), progress(st))
    }
  }

  /** [[resolve]]'s lookup of the version's lines ([[resolveStep]]). */
  private def resolveLines(job: Job, st: DistributionState, c: Context, sourceId: Long)(implicit
      session: DBSession): StepResult = {
    // the job page's progress: the list's lines to look up, counted before the first chunk (a line found to name
    // a file another line named becomes a duplicate, which the count leaves out)
    val total = st.total.getOrElse(DistributionSource.lineCount(sourceId))
    resolveStep(roundIdOf(job), sourceId, resolveChunks.get(job.id), c, previewOnly = false) match {
      // the lookup's progress set aside: the fill counts its own
      case ResolveStep.Finished => continue(st.copy(phase = if (reapplyMode(job)) Phase.Scan else Phase.Distribute,
        cursor = 0L, total = None, candidatesSeen = 0L))
      // prepared for other lines: the next turn prepares these
      case ResolveStep.NotPrepared => continue(st)
      case ResolveStep.Resolved(lines, tally) =>
        continue(st.copy(total = Some(total), candidatesSeen = st.candidatesSeen + lines,
          pruned = st.pruned.copy(uploads = st.pruned.uploads + tally)))
    }
  }

  /** One step of a list version's lookup, shared by the fill's `resolve` and the source preview's
    * ([[RoundSourcePreviewHandler]], R2b: its proposed version, V120): the version's next pending lines, if
    * `chunk` holds them ([[nextResolveChunk]]), each with its outcome, and the files they name in
    * `round_source_file` with their dispositions decided by `c` (the round's context, or the preview's proposed
    * one: its filters and its upload-date rule, V121). Under the round's lock, a shared `images` row is inserted
    * only for a file the version may take: an eligible one, and for a fill (not `previewOnly`) one whose first
    * upload is unknown, which its `uploads` phase may make eligible; a preview inserts none for those, so a
    * cancelled preview leaves only eligible files' rows (R2b plan §3). No membership changes. Lock order: the
    * caller's `job`, `round`, `images` (first uploads, in page order; then the inserts), `round_source_file`,
    * `round_source_input` (db practices §7.1).
    */
  private[distribution] def resolveStep(roundId: Long, sourceId: Long, chunk: Option[ResolveChunk], c: Context,
      previewOnly: Boolean)(implicit session: DBSession): ResolveStep =
    DistributionSource.pendingLines(sourceId, 1).headOption match {
      case None => ResolveStep.Finished
      case Some((line, _)) => chunk.filter(_.firstLine == line) match {
        case None => ResolveStep.NotPrepared
        case Some(prepared) =>
          ResolveStep.Resolved(prepared.lines.size, applyResolved(roundId, sourceId, prepared, c, previewOnly))
      }
    }

  /** The lines of `chunk` resolved into the version `sourceId` ([[resolveStep]]); the files the upload-date rule
    * decided, tallied.
    */
  private def applyResolved(roundId: Long, sourceId: Long, chunk: ResolveChunk, c: Context, previewOnly: Boolean)(implicit
      session: DBSession): UploadTally = {
    // the round first (round, then images)
    RoundWrites.lock(Seq(roundId))
    val listed = DistributionSource.listedFiles(sourceId)
    def attributed(title: String): Option[Image] =
      chunk.byTitle.get(title).orElse(chunk.targets.get(title).flatMap(chunk.byTitle.get))
    val seen = scala.collection.mutable.Set.empty[Long]
    val outcomes = chunk.lines.map { case (number, raw) =>
      val title = RoundSourceSnapshot.titleOf(raw)
      val answered = title.flatMap(attributed)
      // a page id the line gives (an uploaded CSV's file_id, R6a) that isn't the page id Commons gives for its
      // name: reported, never taken; stored as `unresolved` with Commons' page id (RoundSourceSnapshot.Mismatch)
      val mismatch = answered.exists(f => RoundSourceSnapshot.givenId(raw).flatten.exists(_ != f.pageId))
      val file = answered.filterNot(_ => mismatch)
      // another line of the list named this file already (its old and its new name)
      val duplicate = file.exists(f => listed.contains(f.pageId) || seen.contains(f.pageId))
      file.foreach(f => seen.add(f.pageId))
      val outcome = if (title.isEmpty) "unreadable"
        else if (mismatch) "unresolved"
        else if (duplicate) "duplicate"
        else if (title.exists(chunk.byTitle.contains)) "found"
        else if (file.isDefined) "renamed"
        else if (title.exists(t => chunk.missing.contains(t) || chunk.targets.get(t).exists(chunk.missing.contains)))
          "missing"
        else "unresolved"
      (number, outcome, if (mismatch) answered else file)
    }
    val named = outcomes.collect { case (_, "found" | "renamed", Some(file)) => file }
    val stored = ImageJdbc.findByPageIds(named.map(_.pageId))
    val passing = c.filter(named.map(i => ImageWithRating(i, Nil))).map(_.pageId).toSet
    val ids = named.map(_.pageId)
    val inExcluded = if (ids.isEmpty || c.excluded.isEmpty) Set.empty[Long]
      else sql"""SELECT DISTINCT page_id FROM round_image WHERE round_id IN (${c.excluded})
                 AND page_id IN ($ids)""".map(_.long(1)).list().toSet
    // a stored file the tool has marked deleted on Commons (Commons gave it now: restored, not yet
    // re-checked): recorded as `deleted`, not eligible, so this version's fills never take it (a
    // version's dispositions never change but one: an `unknown` file becomes `eligible`, `early`, `late` or
    // `no_time` once a later fill learns its first upload, V121; a re-apply in review writes a new version)
    val markedDeleted = if (ids.isEmpty) Set.empty[Long]
      else sql"SELECT page_id FROM images WHERE page_id IN ($ids) AND deleted_at IS NOT NULL".map(_.long(1)).list().toSet
    // the files whose first upload Commons answered: their shared rows for update in page order, in
    // one set after the round and before any insert, as an import and the list step lock theirs
    val idSet = ids.toSet
    val fetched = chunk.firstUploads.found.filter { case (id, _) => idSet(id) }
    RoundWrites.lockFiles(fetched.keys.toSeq)
    // their first uploads, in the version: as the shared row has them, else as Commons gave them now (a
    // file with no shared row, or one not checked before)
    val uploads = fetched ++ FirstUploadJdbc.find(ids).map { case (id, f) => id -> CommonsSource.FirstUpload(f.at, f.uploader) }
    // a file the other rules take, by the round's upload-date rule (V121): `early`, `late` or `unknown`
    // (its first upload not known: a later fill looks it up again, its "uploads" phase) unless in the window
    def dated(id: Long): UploadWindow.Decision =
      c.upload.fold[UploadWindow.Decision](UploadWindow.InWindow)(_.decide(uploads.get(id).map(_.at.map(_.toEpochMilli))))
    def disposition(id: Long) =
      if (markedDeleted(id)) "deleted" else if (passing(id) && !inExcluded(id)) dated(id).disposition else "ineligible"
    // why a file is `ineligible` (V124): the first rule it fails in FilterReason.Order, the round's filters each asked
    // alone (they agree with `passing`, the chain's), and the rounds it leaves out
    def reason(image: Image): Option[String] =
      if (disposition(image.pageId) != "ineligible") None
      else FilterReason.first(c.filter.failed(ImageWithRating(image, Nil)) ++
        Option.when(inExcluded(image.pageId))(FilterReason.ExcludedRound))
    // only an eligible file needs a shared row (the fill joins it), and for a fill one whose first upload is
    // unknown (its uploads phase may make it eligible); a preview keeps that one in its version only; a stored
    // one is not changed
    val sharedRows = if (previewOnly) Set("eligible") else DistributionSource.TakeableDispositions
    ImageJdbc.insertIgnore(named.filter(i => sharedRows(disposition(i.pageId)) && !stored.contains(i.pageId)))
    // their first uploads on the shared rows not checked yet (those locked above, and those just inserted)
    FirstUploadIntake.write(fetched)
    named.foreach { image =>
      val info = Json.stringify(Json.toJson(image)(RoundSourceSnapshot.imageFormat))
      val local = stored.get(image.pageId).map(i => Json.stringify(Json.toJson(i)(RoundSourceSnapshot.imageFormat)))
      val upload = uploads.get(image.pageId)
      val uploadMs = upload.flatMap(_.at).map(_.toEpochMilli)
      sql"""INSERT INTO round_source_file (source_id, page_id, checked_title, checked_info, local_info, disposition,
              reason, first_upload_ms, original_uploader, first_upload_checked)
            VALUES ($sourceId, ${image.pageId}, ${image.title}, $info, $local, ${disposition(image.pageId)},
              ${reason(image)}, $uploadMs, ${upload.flatMap(_.uploader)}, ${upload.isDefined})""".update()
    }
    outcomes.foreach { case (number, outcome, file) =>
      sql"""UPDATE round_source_input SET outcome = $outcome, page_id = ${file.map(_.pageId)}
            WHERE source_id = $sourceId AND line_number = $number AND outcome = 'pending'""".update()
    }
    UploadTally.of(named.distinctBy(_.pageId).flatMap { i =>
      Option.when(UploadWindow.Dispositions.contains(disposition(i.pageId)))((i.pageId, i.title, dated(i.pageId)))
    })
  }

  /** One step of the candidates' first-upload lookup (phase "uploads", a round with an upload-date rule,
    * V121; the maintainer's decision 4 of 2026-11-30: a file whose first upload is unknown is looked up
    * again by every later fill and re-apply, and enters once Commons answers): the chunk [[prepare]]
    * looked up, recorded on the shared `images` rows not checked yet ([[FirstUploadIntake]]). A list
    * source's files whose first upload its version had as unknown get it recorded there too, as the shared
    * row now has it, with their disposition by the round's rule (`eligible`, `early` or `late`); those
    * still unknown stay so. Files Commons doesn't answer stay unknown, and the cursor moves past them.
    * Then the fill (the top-N's ranking first, a re-apply's scan first).
    */
  private def uploads(job: Job, ctx: StepContext, st: DistributionState, c: Context)(implicit
      session: DBSession): StepResult = {
    def next = continue(st.copy(phase = if (c.topN.isDefined && c.listSource.isEmpty) Phase.Rank
        else if (reapplyMode(job)) Phase.Scan else Phase.Distribute,
      cursor = 0L, total = None, candidatesSeen = 0L))
    c.upload match {
      case None => next
      case Some(_) =>
        uploadChunks.get(job.id).filter(_.cursor == st.cursor) match {
          // prepared for another position: the next turn prepares this one
          case None => continue(st)
          case Some(chunk) if chunk.ids.isEmpty => next
          // Commons answered none of the chunk's requests: failed at this cursor, so that Retry looks the same
          // files up again (as root's backfill fails); a partial failure goes on, its files left unknown
          case Some(chunk) if chunk.uploads.allFailed =>
            StepResult.Failed(JobError(services.imports.FirstUploadBackfillHandler.FailedKey, Nil, chunk.uploads.reference),
              Json.toJsObject(st), progress(st))
          case Some(chunk) =>
            // the round first (round, then images), as the resolve step
            writeUploads(roundIdOf(job), chunk, c)
            continue(st.copy(cursor = chunk.ids.max, candidatesSeen = st.candidatesSeen + chunk.ids.size))
        }
    }
  }

  /** One step of "Also give out the waiting files" (round-editing plan §7, opt-in): a keyset window of
    * the round's files waiting for a juror (`in`, not deleted on Commons, fewer vote rows than its
    * jurors per file), each given its missing jurors from the round's active jurors with no row of it in
    * `vote` or `vote_aside`, never the file's author (the maintainer's decision D2 of 2026-11-30), the least
    * loaded (unrated files) first ([[RoundTopUp.window]], shared with a quorum change's "fill"). The files' rows keep
    * their origin ([[RoundImageJdbc.addVoted]]); the rows given are counted apart (`toppedUp`, `topUpRows`). At the
    * end the count check: no waiting file is left that an active juror other than its author could take (one more
    * pass for a file restored meanwhile), then "complete".
    */
  private def topUp(job: Job, ctx: StepContext, st: DistributionState, c: Context)(implicit session: DBSession): StepResult = {
    val roundId = roundIdOf(job)
    val perFile = c.round.distribution
    RoundWrites.lock(Seq(roundId))
    val window = RoundTopUp.window(roundId, perFile, c.jurors, st.cursor, c.windowSize)
    if (window.pages.isEmpty) {
      val left = RoundTopUp.takeable(roundId, perFile, c.jurors)
      if (left > 0 && !st.passes.topUpRescanned) continue(st.copy(cursor = 0L, passes = st.passes.copy(topUpRescanned = true)))
      else if (left > 0)
        StepResult.Failed(JobError(JobError.DistributeWaitingKey, Seq(c.round.number, left).map(_.toString)),
          Json.toJsObject(st.copy(verifyFailed = true)), progress(st))
      else continue(st.copy(phase = Phase.Complete, cursor = 0L))
    } else {
      if (window.rows.nonEmpty) ctx.afterCommit(RoundImageCounts.invalidate(roundId))
      continue(st.copy(cursor = window.pages.max, passes = st.passes.copy(toppedUp = st.passes.toppedUp + window.filesGiven,
        topUpRows = st.passes.topUpRows + window.rows.size)))
    }
  }

  /** The end of a fill: the previous rounds released (not closed: D18), a round being created
    * `paused`, held in review, still hidden from its jurors ([[Round.inReview]]). With
    * `distributeAfter` (D4, or "Distribute new files" on a distributed round) the `distribute` job
    * is queued as this one ends, in its transaction (its previous rounds frozen again by it).
    */
  private def endFill(job: Job, ctx: StepContext, st: DistributionState)(implicit session: DBSession): StepResult = {
    val roundId = roundIdOf(job)
    // the distribute it queues freezes the previous rounds only to close them, so only for a creation
    val creating = (job.params \ "completingCreation").asOpt[Boolean].getOrElse(false)
    // a list that gave the round no file never opens it: held in review instead (it has nothing to give)
    val emptyList = creating && DistributionSource.currentList(roundId).isDefined && RoundImageJdbc.countIn(roundId) == 0
    // a source edit's follow-up that added no file (one that only turned "Also add these files to the contest's files"
    // on, V123, to link the round's files) has nothing to give out: no distribute, which a round with no juror would
    // refuse (CodeRabbit on #275). Read from the round's rows it added (`added_by_job_id`), not `imagesAdded`: a Retry
    // after a failed count check counts afresh and skips the files its first run added, which still wait for jurors
    val nothingToGive = sourceEditFollowUpOf(job) && RoundImageJdbc.countAddedBy(roundId, job.id) == 0
    val queueDistribute = distributeAfter(job) && !emptyList && !nothingToGive
    val prevIds =
      if (queueDistribute && creating) Round.findById(roundId).map(_.previousIds).getOrElse(Nil) else Nil
    val distributing = lockRounds((st.frozen ++ prevIds) :+ roundId).getOrElse(roundId, false)
    Round.release(st.frozen, close = false)
    if (distributing) Round.setStatus(roundId, Round.Status.Paused, job.createdBy)
    // a distribution's fill that queues no distribute (a creation's list that gave the round no file): its end, nothing
    // given out; one that queues it leaves the end to it
    if (distributeAfter(job) && !queueDistribute)
      logEnd(job, roundId, job.createdBy, RoundChanges.Outcome.Finished, Json.obj("files" -> 0))
    settleFiles(roundId)
    ctx.afterCommit(RoundImageCounts.invalidate(roundId))
    // the previous rounds' votes as this fill read them (they were frozen while it ran): the review
    // page warns when they change before Distribute (D18)
    // only for a round held in review (one distributed after the fill, or already open, never reads it)
    val fingerprint =
      if (!distributing || queueDistribute) None
      else prevFingerprint(Round.findById(roundId).map(_.previousIds).getOrElse(Nil))
    // its state as initialState gives it, the freeze done only once the scheduler has queued it: if
    // another job held the key, nothing is left frozen (the round stays held in review)
    val followUp = Option.when(queueDistribute)(
      NewJob(kind = Kind, contestId = job.contestId, subjectType = job.subjectType, subjectId = job.subjectId,
        dedupeKey = job.dedupeKey, params = distributeParams(job),
        state = Json.toJsObject(DistributionState(phase = Phase.Assign, frozen = prevIds)),
        progress = Progress(unit = Some("images")), createdBy = job.createdBy))
    logger.info(s"Round $roundId: selected ${st.imagesAdded} images" +
      (if (reapplyMode(job)) s" (filters re-applied: ${st.removed} no longer passing removed)" else "") +
      (if (titleCountOf(job) > 0) s", with a list of ${titleCountOf(job)} files (${st.missing} not found)" else "") +
      (if (st.pruned.uploads.isEmpty) "" else s"; left out by the upload dates: ${st.pruned.uploads.early} early, " +
        s"${st.pruned.uploads.late} late, ${st.pruned.uploads.unknown} unknown") +
      (if (followUp.isDefined) "; distributing them next" else if (distributing) "; held for review" else ""))
    StepResult.Done(Json.toJsObject(st.copy(frozen = Nil, prevFingerprint = fingerprint)), progress(st), followUp,
      onFollowUpQueued = (_, s) => Round.freeze(prevIds)(s))
  }

  /** The end of a one-pass job or of a distribute: a creation shown to its jurors (`active`), its
    * previous rounds closed; anything else restores them.
    */
  private def complete(job: Job, ctx: StepContext, st: DistributionState, c: Context)(implicit
      session: DBSession): StepResult = {
    val roundId = roundIdOf(job)
    val distributing = lockRounds(st.frozen :+ roundId).getOrElse(roundId, false)
    val creating = distributing || (job.params \ "completingCreation").asOpt[Boolean].getOrElse(false)
    // who queued it (the creator, the reviewer who distributed, a reinstating admin): the status's who
    if (distributing) Round.completeCreation(roundId, job.createdBy)
    val openBefore = if (creating) Round.openIds(st.frozen) else Set.empty[Long]
    Round.release(st.frozen, close = creating)
    // previous rounds closed by the creation of one by an account that judges them: logged
    val jurorChanges = RoundJurorChanges.record(ContestChangeJdbc.RoundJurorClosed,
      (openBefore -- Round.openIds(openBefore.toSeq)).toSeq.sorted, job.createdBy, Some(roundId))
    ctx.afterCommit(RoundJurorChanges.log(jurorChanges))
    // its end in the round's settings log, by who queued it: the files this job gave out (its state's count, no new
    // scan; left out after a Retry that counted again) and to how many jurors, and the waiting files it gave out
    logEnd(job, roundId, job.createdBy, RoundChanges.Outcome.Finished,
      (if (st.passes.recounted) Json.obj() else Json.obj("files" -> st.imagesAdded)) ++ Json.obj("jurors" -> c.jurors.size) ++
        (if (st.passes.toppedUp > 0) Json.obj("toppedUp" -> st.passes.toppedUp) else Json.obj()))
    settleFiles(roundId) // after the rounds' updates: rounds before votes, as DeletedFiles locks them
    val visible = visibleImageCount(roundId)
    ctx.afterCommit(RoundImageCounts.refresh(roundId)(visible.toInt))
    logger.info(
      s"Round $roundId: distributed ${st.imagesAdded} images (${st.rowsAdded} vote rows) " +
        (if (topUpWaiting(job)) s"and topped up ${st.passes.toppedUp} waiting files (${st.passes.topUpRows} vote rows) " else "") +
        s"to ${c.jurors.size} jurors" +
        (if (c.prevRounds.nonEmpty && !listOnly(job))
           s" from previous rounds [${c.prevRounds.flatMap(_.id).mkString(", ")}]"
         else "") +
        (if (titleCountOf(job) > 0)
           s", with a list of ${titleCountOf(job)} files (${st.missing} not found" +
             (if (st.coiLeftOut > 0) s", ${st.coiLeftOut} left out as conflicts of interest" else "") + ")"
         else "")
    )
    StepResult.Done(Json.toJsObject(st.copy(frozen = Nil)), progress(st))
  }

  /** The images with their monument ids as committed now, their rows read in share mode in
    * page id order (h6): the vote rows built from them carry the copy (`vote.monument_id`), and
    * a monument change committing after a plain read would otherwise leave the new rows with
    * the old id. Called after the round's lock (round, then images).
    */
  private def withLockedMonumentIds(images: Seq[Image])(implicit session: DBSession): Seq[Image] =
    if (images.isEmpty) images
    else {
      val ids = images.map(_.pageId).distinct.sorted
      val current = ids.grouped(2000).flatMap { chunk =>
        sql"SELECT page_id, monument_id FROM images WHERE page_id IN ($chunk) ORDER BY page_id LOCK IN SHARE MODE"
          .map(rs => rs.long(1) -> rs.stringOpt(2)).list()
      }.toMap
      images.map(i => current.get(i.pageId).fold(i)(m => i.copy(monumentId = m)))
    }

  /** Moves aside the round's votes of files deleted on Commons, if the round is open
    * ([[Round.openCond]]): a step may have read a file as a candidate just before it was
    * marked deleted ([[services.imports.DeletedFiles.markDeleted]]), and added it after its
    * votes were moved. A round that isn't open moves them when it opens.
    *
    * @return whether any votes moved
    */
  private def settleFiles(roundId: Long)(implicit session: DBSession): Boolean = {
    val deleted = if (Round.isOpen(roundId)) ImageJdbc.archiveDeletedVotesInRound(roundId) else Nil
    if (deleted.nonEmpty) logger.info(s"Round $roundId: moved aside the votes of ${deleted.size} files deleted on Commons")
    deleted.nonEmpty
  }

  /** Locks the rounds for update in id order, as DeletedFiles locks them, before any of
    * their updates.
    *
    * @return whether each is being created (`distributing`)
    */
  private def lockRounds(ids: Seq[Long])(implicit session: DBSession): Map[Long, Boolean] = {
    val locked = sql"SELECT id, distributing FROM round WHERE id IN (${ids.distinct.sorted}) ORDER BY id FOR UPDATE"
      .map(rs => rs.long(1) -> rs.boolean(2))
      .list()
      .toMap
    RoundWrites.recordRounds(ids)
    locked
  }

  private def continue(st: DistributionState) = StepResult.Continue(Json.toJsObject(st), progress(st))

  private def progress(st: DistributionState) =
    Progress(done = Some(st.candidatesSeen), total = st.total, unit = Some("images"))

  /** The round's images for the count check: also those with votes moved aside (V63), so
    * moving votes aside or back doesn't change it: its rows in round_image (V84), whatever
    * their status, one primary key range.
    */
  private def imageCount(roundId: Long)(implicit session: DBSession): Long = RoundImageJdbc.countAll(roundId)

  /** A fill can act only on the source version it was queued against, including legacy absence. */
  private def sourceIsCurrent(job: Job)(implicit session: DBSession): Boolean =
    if (listOnly(job) || distributeMode(job)) true
    else {
      val pinned = (job.params \ "sourceVersion").asOpt[Long].orElse((job.params \ "sourceId").asOpt[Long])
      pinned == DistributionSource.currentSource(roundIdOf(job)).map(_._1)
    }

  /** The round's images the galleries show: those `in` it. */
  private def visibleImageCount(roundId: Long)(implicit session: DBSession): Long = RoundImageJdbc.countIn(roundId)

  /** The files `pageIds`, also linked into the contest's files if `link` (R6a, the maintainer's decision of
    * 2026-11-30: "Also add these files to the contest's files", unticked by default; an add's extra files by the job's
    * [[ExtrasToContestParam]], which a Retry repeats, its params kept; the round's files by its stored setting, V123):
    * as an import links them ([[ImageService.linkToContest]]), in this step's transaction after the round and its
    * files (lock order: round, images, `category`, `category_members`, the contest's row, then `vote` and
    * `round_image`, db practices §7.1); the category's region and country counts dropped after commit. Counted in the
    * state ([[Passes.toContest]], and the switch to the contest's own list, [[Passes.toContestSwitched]]); a contest
    * whose files are a shared category gets none ([[Passes.toContestShared]]).
    */
  private def alsoToContest(link: Boolean, contestId: Long, pageIds: Seq[Long], ctx: StepContext,
      st: DistributionState)(implicit session: DBSession): DistributionState =
    if (pageIds.isEmpty || !link) st
    else services.ImageService.linkToContest(contestId, pageIds) match {
      case services.ImageService.ContestLink.Linked(category, n, switched, from, copied) =>
        if (n > 0 || switched) ctx.afterCommit(RegionCountCache.invalidateCategory(category))
        val p = st.passes
        st.copy(passes = p.copy(toContest = p.toContest + n, toContestSwitched = p.toContestSwitched || switched,
          toContestCopied = p.toContestCopied + copied, toContestFrom = p.toContestFrom.orElse(from)))
      case services.ImageService.ContestLink.Shared =>
        st.copy(passes = st.passes.copy(toContestShared = true))
    }

  /** An add's extra files are also linked into the contest's files (its [[ExtrasToContestParam]]). */
  private def extrasToContest(job: Job): Boolean = (job.params \ ExtrasToContestParam).asOpt[Boolean].contains(true)

  /** The phase after a fill's last adding step (`distribute`, or `list` for its extra files): `link` when the round's
    * "Also add these files to the contest's files" is on ([[alsoToContestOn]]) or its extra files were to be linked
    * ([[ExtrasToContestParam]]), so that the step links the round's files and records what was added; else `verify`.
    */
  private def afterAdding(job: Job, c: Context)(implicit session: DBSession): String =
    if (extrasToContest(job) || alsoToContestOn(c.round)) Phase.Link else Phase.Verify

  /** "link" (V123, the workflow review's Q7a and Q7b): with the round's setting on, every file in the round (`in`) that
    * isn't in the contest's files is linked into them, those already in the round before this job included, one
    * bounded chunk a step (db practices §5.5b): the next [[linkChunk]] such files after `cursor` by page id (a keyset;
    * the first chunk also switches a contest to its own file list, copying its previous category's files in that step,
    * as R6a's linking did). Its last step writes what this run added, with the extra files its `list` steps linked, and
    * the contest's switch to its own file list, in the round's change log (path `to_contest`, by the account that
    * queued it; nothing added, no entry): only what no earlier run of the job logged ([[Passes.toContestLogged]],
    * [[Passes.ownListLogged]]), so a Retry after a failed "verify" doesn't log the same files again. Lock order: `job`,
    * the round (`RoundWrites`: no structural writer of its files meanwhile; its files read plainly), `category`,
    * `category_members`, the contest's row, `contest_change` (db practices §7.1).
    */
  private def link(job: Job, ctx: StepContext, st: DistributionState, c: Context)(implicit
      session: DBSession): StepResult = {
    val roundId = roundIdOf(job)
    RoundWrites.lock(Seq(roundId))
    val round = Round.findById(roundId).getOrElse(c.round)
    val (linked, more) =
      if (!alsoToContestOn(round)) (st, false)
      else {
        val category = db.scalikejdbc.ContestJuryJdbc.findById(round.contestId).flatMap(_.categoryId)
        val chunk = RoundImageJdbc.inOutsideCategory(roundId, category, after = st.cursor, limit = linkChunk)
        val done = alsoToContest(link = true, round.contestId, chunk, ctx, st)
        // a shared category takes none: no further chunk would either
        (done.copy(cursor = chunk.lastOption.getOrElse(st.cursor)), chunk.size == linkChunk && !done.passes.toContestShared)
      }
    if (more) continue(linked)
    else {
      if (linked.passes.toContestShared) logger.info(s"Round $roundId: job ${job.id} added no file to contest " +
        s"${round.contestId}'s files: its files are a shared category")
      continue(logToContest(job, roundId, linked).copy(phase = Phase.Verify, cursor = 0L))
    }
  }

  /** What the job added to the contest's files that no earlier entry logged ([[Passes.toContestLogged]],
    * [[Passes.ownListLogged]]): an entry in the round's change log (path `to_contest`, by the account that queued it),
    * if anything; the state with it marked logged. In the caller's transaction, under the round's lock (`contest_change`
    * after the round, db practices §7.1): `link`'s last step, and a Cancel (the chunks its earlier steps committed).
    */
  private def logToContest(job: Job, roundId: Long, st: DistributionState)(implicit session: DBSession): DistributionState = {
    val p = st.passes
    val added = p.toContest - p.toContestLogged
    val ownList = p.ownList.filterNot(_ => p.ownListLogged)
    if (added > 0 || ownList.isDefined) {
      RoundChanges.snapshot(roundId).foreach { case (r, now) =>
        RoundChanges.record(ContestChangeJdbc.RoundChanged, Some(now), r, now, job.createdBy, RoundChanges.Path.ToContest,
          actions = RoundChanges.toContestResult(added, ownList))
      }
      logger.info(s"Round $roundId: job ${job.id} added $added files to its contest's files" +
        ownList.fold("")(o => s" (the contest switched to its own file list, ${o._2} files copied)"))
    }
    st.copy(passes = p.copy(toContestLogged = p.toContest, ownListLogged = p.ownListLogged || p.toContestSwitched))
  }

  /** The files a `link` step links at most ([[link]]): one bounded transaction a step. */
  val linkChunk: Int =
    math.max(1, config.getOptional[Int]("jobs.roundDistribution.linkChunk").getOrElse(DefaultLinkChunk))

  /** How this job adds files to the round ([[RoundImageJdbc.Origin]]): a creation's by its
    * filters (`fill`) or its pasted list (`list`); "Distribute new files" on a round created
    * before (`new_files`, its list `list`).
    */
  private def origin(job: Job, listed: Boolean): RoundImageJdbc.Origin = {
    // files a round in review gets from "Distribute new files" are new files (§6), not its fill
    // a re-apply's files are the round's fill (P3-5): a later re-apply checks them as such
    val creating = (job.params \ "completingCreation").asOpt[Boolean].getOrElse(false) && !fromReview(job)
    val how =
      if (listed) RoundImageJdbc.AddedHow.List
      else if (creating || reapplyMode(job)) RoundImageJdbc.AddedHow.Fill
      else RoundImageJdbc.AddedHow.NewFiles
    RoundImageJdbc.Origin(how, Some(job.id))
  }

  private def estimate(c: Context, st: DistributionState)(implicit session: DBSession): Long =
    if (c.listSource.isDefined) DistributionSource.listCount(c.listSource.get, c.excluded)
    else if (c.topN.isDefined) st.ranked.size.toLong
    else if (c.prevRounds.nonEmpty) DistributionSource.previousCount(c.prevRounds.flatMap(_.id), c.votes, c.excluded)
    else c.categoryId.fold(0L)(DistributionSource.categoryCount(_, c.excluded))

  private[distribution] def nextWindow(c: Context, st: DistributionState)(implicit session: DBSession): Window =
    if (c.listSource.isDefined) DistributionSource.listWindow(c.listSource.get, st.cursor, c.windowSize)
    else if (c.topN.isDefined) {
      val ids = st.ranked.iterator.filter(_ > st.cursor).take(c.windowSize).toSeq
      Window(ids.size, ids.lastOption.getOrElse(st.cursor), ids)
    } else if (c.prevRounds.nonEmpty)
      DistributionSource.previousWindow(c.prevRounds.flatMap(_.id), c.votes, st.cursor, c.windowSize, c.excluded)
    else c.categoryId.fold(Window.empty)(DistributionSource.categoryWindow(_, st.cursor, c.windowSize, c.excluded))

  /** The candidates in (from, to], those already in the round left out; with `restrictTo`, only those
    * files, whether in the round or not (a re-apply's scan checks the round's own files against the
    * filters).
    */
  private[distribution] def candidates(c: Context, roundId: Long, from: Long, to: Long, restrictTo: Option[Seq[Long]] = None)(implicit
      session: DBSession
  ): Seq[ImageWithRating] =
    if (c.listSource.isDefined)
      DistributionSource.listCandidates(c.listSource.get, roundId, from, to, c.excluded, restrictTo)
    else if (c.prevRounds.nonEmpty)
      DistributionSource.previousCandidates(c.prevRounds.flatMap(_.id), c.votes, from, to, roundId, c.excluded, restrictTo)
    else c.categoryId.fold(Seq.empty[ImageWithRating])(
      DistributionSource.categoryCandidates(_, from, to, roundId, c.excluded, restrictTo))

  /** Whatever a distribution of the round would add now ("Count new files"), without
    * adding it: the same windows and filters as the job, read only.
    */
  def countNew(roundId: Long): Long = countNewDetail(roundId).count

  /** [[countNew]], with the candidates its upload-date rule left out as not checked yet (V121): the fill's
    * "uploads" phase looks those up first, so the fill may take some of them.
    */
  def countNewDetail(roundId: Long): NewFiles = {
    // one read of the round: its category rule's files first, outside the session (Commons may take a
    // while), cached briefly; its filters from the same round, not one re-read meanwhile
    val round = Round.findById(roundId).getOrElse(throw new NoSuchElementException(s"Round $roundId not found"))
    countNewIn(round, pickerCategoryIds(round))
  }

  private def countNewIn(round: Round, categoryIds: (Iterable[Long], Iterable[Long])): NewFiles =
    DB.readOnly { implicit session =>
    val roundId = round.getId
    // "Count new files": as a distribution queued now would, by the previous round's rule
    val c = contextFor(round, None, None, countOnly = true, distribute = false, checkPrevious = true,
      checkJurors = true, categoryIds = Some(categoryIds))
    if (c.topN.isDefined && c.listSource.isEmpty) {
      val leftOut = mutable.LinkedHashMap.empty[Long, (String, UploadWindow.Decision)]
      val ranked = DistributionSource.rank(c.prevRounds.flatMap(_.id), c.votes, c.denominators, c.topN.get,
        eligibleFilter(c, Some(leftOut)), c.topOrder, c.excluded)
      NewFiles(ranked.grouped(MaxWindow).map(ids => DistributionSource.imagesIn(ids, roundId).size.toLong).sum,
        leftOut.values.count(_._2 == UploadWindow.Unknown).toLong)
    } else {
      var st = DistributionState(Phase.Distribute)
      var added = 0L
      var unchecked = 0L
      var window = nextWindow(c, st)
      while (window.size > 0) {
        val (taken, tally) = eligible(c, candidates(c, roundId, st.cursor, window.last))
        added += taken.size
        unchecked += tally.unknown
        st = st.copy(cursor = window.last)
        window = nextWindow(c, st)
      }
      NewFiles(added, unchecked)
    }
  }

  /** The cut picker's ranking (regional winners plan §10.4): every file a top-N of `round` (a stored
    * round, or the round form's settings as posted) would rank, as its distribution would rank them now
    * ([[DistributionSource.rankAll]]: the same previous rounds' rows, rank key and per-image filters;
    * a re-apply's round's disqualified files skipped, `skipDqOf`), read only. The first `keep` files
    * whole; of all, their rank keys and scores. None without previous rounds.
    */
  def topNRanking(round: Round, keep: Int, skipDqOf: Option[Long] = None,
      includeVoteChoices: Boolean = false): Option[TopNRanking] =
    Option.when(round.previousIds.nonEmpty) {
      // its category rule's files first, outside the session (Commons may take a while), cached briefly
      val categoryIds = pickerCategoryIds(round)
      DB.readOnly { implicit session =>
      val c = contextFor(round, None, None, countOnly = true, distribute = false, checkPrevious = false,
        checkJurors = false, categoryIds = Some(categoryIds), includeVoteChoices = includeVoteChoices)
      // a yes/no source's order: the round's, else the default, as a save stores it with a top N
      // (Round.withExplicitTopOrder: a new round and a re-apply never keep the legacy rule)
      val order = c.prevRounds.headOption.filter(_.isBinary).map(_ => round.topBinaryOrder.getOrElse(BinaryOrder.Default))
      val denominators = c.denominators.toMap
      // the files its upload-date rule left out as not checked yet: the fill looks them up before ranking
      val leftOut = mutable.LinkedHashMap.empty[Long, (String, UploadWindow.Decision)]
      val (files, summaries, listed, voteFilters) = DistributionSource.rankAll(
        c.prevRounds.flatMap(_.id), c.votes, c.denominators, eligibleFilter(c, Some(leftOut)), order, c.excluded,
        skipDqOf, keep, c.voteSelection
      ) { row =>
        val key = RoundDistributionHandler.tieKey(row, order, denominators)
        (key, if (order.isDefined) 0.0 else key.head)
      }
      val unchecked = leftOut.values.collect { case (title, UploadWindow.Unknown) => title }.toSeq
      TopNRanking(c.prevRounds, order, files, summaries.map(_._1), summaries.map(_._2), listed, voteFilters,
        unchecked = unchecked.size, uncheckedTitles = unchecked.take(UncheckedTitlesShown))
      }
    }

  /** The files of `round`'s category rule (its first and second operands) for the cut picker, the
    * save's check of its top N and "Count new files": read from Commons before their database session,
    * kept for a few minutes ([[RoundDistributionHandler.CategoryIdsTtlNanos]]), so the picker's clicks
    * and the save after them read Commons once. Commons failing:
    * [[RoundDistributionHandler.CategoryFilesUnavailable]].
    *
    * So the picker and the save's check use a category's files up to 5 minutes old, while the job's
    * fill reads them fresh, uncached. If the category changes in between, the files the job's top N
    * takes may differ slightly from those the save checked; the job's backstop ([[cutInTie]]) catches
    * only a tie at N. Accepted (maintainer, 2026-11-26).
    */
  private[distribution] def pickerCategoryIds(round: Round): (Iterable[Long], Iterable[Long]) = {
    round.categoryRule.requireValid()
    // by the rule its context filters with: its current version's ([[contextFor]] without a job's source)
    val rule = RoundDistributionHandler.filterRuleOf(round.categoryRule, round.id.flatMap(DistributionSource.currentList(_)))
    (cachedCategoryIds(rule.first), cachedCategoryIds(rule.second))
  }

  private def cachedCategoryIds(category: Option[String]): Iterable[Long] =
    category.map(_.trim).filter(_.nonEmpty).fold[Iterable[Long]](Nil) { name =>
      def fresh(at: Long, now: Long) = now - at < RoundDistributionHandler.CategoryIdsTtlNanos
      categoryIdsCache.get(name).filter { case (at, _) => fresh(at, System.nanoTime()) } match {
        case Some((_, ids)) => scala.collection.immutable.ArraySeq.unsafeWrapArray(ids)
        case None =>
          val ids =
            try distributeImages.categoryFileIds(Some(name)).iterator.toArray.distinct.sorted
            catch { case NonFatal(e) => throw RoundDistributionHandler.CategoryFilesUnavailable(name, e) }
          // its time: when the read ended (a long read is kept its full 5 minutes)
          val read = System.nanoTime()
          categoryIdsCache.synchronized {
            // bounded by entries and by ids held: the expired go, then the oldest above either limit
            categoryIdsCache.filterInPlace { case (_, (at, _)) => fresh(at, read) }
            categoryIdsCache.remove(name)
            RoundDistributionHandler.categoryIdsToEvict(
              categoryIdsCache.toSeq.map { case (k, (at, old)) => (k, at, old.length) }, ids.length)
              .foreach(categoryIdsCache.remove)
            // a category larger than the whole cap is used, not kept
            if (ids.length <= RoundDistributionHandler.CategoryIdsMaxTotal) categoryIdsCache.put(name, (read, ids))
          }
          scala.collection.immutable.ArraySeq.unsafeWrapArray(ids)
      }
    }

  /** [[pickerCategoryIds]]' cache: a category's name -> (when its read ended, its files' page ids,
    * sorted). Bounded by [[RoundDistributionHandler.CategoryIdsMax]] categories and
    * [[RoundDistributionHandler.CategoryIdsMaxTotal]] ids in all (8 bytes each: about 4 MB).
    */
  private val categoryIdsCache = TrieMap.empty[String, (Long, Array[Long])]
}

object RoundDistributionHandler {

  /** A row's score in its round, as [[DistributionSource.rank]]'s SQL computes it: the rate sum,
    * below 0 as 0, over the round's denominator.
    */
  def rowScore(row: DistributionSource.RankRow, d: Denominator): Double = {
    val sum = math.max(row.rateSum, 0L).toDouble
    d match {
      case Denominator.Const(n)      => if (n == 0) 0.0 else sum / n
      case Denominator.PerImage      => if (row.count == 0) 0.0 else sum / row.count
      case Denominator.PerImageRated => if (row.rated == 0) 0.0 else sum / row.rated
    }
  }

  /** A ranked row's key in the top N's ties (decided 2026-11-26: the score alone): two files of the same
    * key tie, and no N cuts between them. A yes/no source ranked by `order`: its level, the order's
    * values of its approvals and rejections; else (a rated source, or the legacy rule): its score
    * ([[rowScore]]) alone, not its sum, by which the fill orders files of one score. The cut picker,
    * the save's check of a top N (through it) and the job's Rank step use this one function.
    */
  def tieKey(row: DistributionSource.RankRow, order: Option[BinaryOrder], denominators: Map[Long, Denominator]): Seq[Double] =
    (order, row.tally) match {
      case (Some(o), Some((approvals, rejections))) => o.values(approvals, rejections).map(_.toDouble)
      case _ => Seq(rowScore(row, denominators.getOrElse(row.roundId, Denominator.Const(0))))
    }

  /** A top N of `n` cutting inside a tie of the ranked `rows` (the first n + 1, at least): the
    * refusal the round form gives ([[services.TopNCandidates.Result.refusal]]: "N = n is inside a tie
    * (places a–b); choose …"), the tie read to its end (`more` ranks further, doubling); None if file n
    * and file n + 1 differ in [[tieKey]] (or there is no file n + 1).
    */
  def cutInTie(n: Int, rows: Seq[DistributionSource.RankRow], more: Int => Seq[DistributionSource.RankRow],
      order: Option[BinaryOrder], denominators: Map[Long, Denominator]): Option[JobError] = {
    def key(row: DistributionSource.RankRow) = tieKey(row, order, denominators)
    if (n < 1 || rows.sizeIs <= n || key(rows(n - 1)) != key(rows(n))) None
    else {
      val tie = key(rows(n - 1))
      var read = rows
      var exhausted = false
      while (!exhausted && key(read.last) == tie) {
        val wanted = read.size * 2
        read = more(wanted)
        exhausted = read.sizeIs < wanted
      }
      val keys = read.map(key).toIndexedSeq
      services.TopNCandidates.Result(keys, keys.map(_ => 0.0), services.TopNCandidates.Window.main, Nil).refusal(n)
        .map(msg => JobError(msg.key, msg.args.map(_.toString)))
    }
  }

  /** The data half of whether the cut picker's cuts show in previous round `prevId`'s rating view
    * (services.CutPicker.viewable has the settings half): the view lists every file with votes there;
    * the picker's `ranked` files are some of them, without the deleted files (`images.deleted_at`: their
    * votes are moved aside when the round opens, but a file deleted later keeps them until then), a
    * re-apply's disqualified files (`skipDqOf`) and the files of the round's conflicts of interest (on by
    * default for a new round, `exclude_coi`). Both list the same files when the picker leaves none out:
    * its per-image filters kept every file it read (`ranking.listed`, counted while ranking), no file
    * with votes there is deleted (an indexed read from the few deleted files, V64's index), and no
    * file of the re-apply's round is disqualified (an indexed read).
    */
  def cutViewData(prevId: Long, skipDqOf: Option[Long], ranking: TopNRanking)(implicit
      session: DBSession = AutoSession): Boolean = {
    // the picker's files before its per-image filters (with votes there and an image not deleted) all ranked
    val unfiltered = ranking.listed == ranking.keys.size
    lazy val deleted = sql"""SELECT 1 FROM images i JOIN vote s ON s.page_id = i.page_id
                             WHERE i.deleted_at IS NOT NULL AND s.round_id = $prevId LIMIT 1"""
      .map(_.int(1)).single().isDefined
    lazy val disqualified = skipDqOf.exists(id =>
      sql"SELECT 1 FROM round_image WHERE round_id = $id AND status = ${RoundImageJdbc.Status.Dq} LIMIT 1"
        .map(_.int(1)).single().isDefined)
    unfiltered && !deleted && !disqualified
  }

  /** A job's param: its round's top N was checked by the round form (a new round's, a re-apply's), so
    * its Rank step checks it again ([[cutInTie]]).
    */
  val TopNCheckedParam = "topNChecked"

  /** A job's param (R6a, the maintainer's decision of 2026-11-30): its extra files ("Add files") are also linked into
    * the contest's files (`RoundDistributionHandler.alsoToContest`); absent: round only, as before.
    */
  val ExtrasToContestParam = "extrasToContest"

  /** Why the round form's distribution asked with its "Leave out conflicts of interest" tick can't be queued now
    * ([[NewFilesAsk]]), if it can't: the checks `RoundService.distributeNewFiles` makes, plain reads under the caller's
    * locks, nothing written. The one function the save's dry run (under the round's lock, before the conflicts job is
    * queued with the ask) and the conflicts job's last step (`newFilesFollowUp`) both ask (refix V1). In this order: a
    * change half applied; a failed fill waiting for its Retry ("Distribute new files" would resume it, which a follow-up
    * can't); "Also give out the waiting files" alone on a round that has no such files; the previous rounds unreadable
    * (missing, or of mixed rating); a round it leaves out, or one leaving it out, being distributed; its jurors unable
    * to take the files ([[DistributeImages.checkJury]]); a previous round held by a job of its own.
    */
  def newFilesRefusal(round: Round, ask: NewFilesAsk)(implicit session: DBSession): Option[JobError] = {
    val roundId = round.getId
    val n = round.number.toString
    try {
      RoundJobGate.requireNotHalfApplied(round)
      val latest = JobJdbc.latestBySubjects(Kind, SubjectType, Seq(roundId)).get(roundId)
      if (latest.exists(j => j.isFailed && !distributeMode(j))) Some(JobError(NewFilesAsk.FailedKey, Seq(n)))
      else if (ask.topUpOnly && (round.distributing || round.distribution <= 0)) Some(JobError(NewFilesAsk.TopUpKey, Seq(n)))
      else {
        try previousRounds(round)
        catch { case _: IllegalArgumentException => throw ExcludeRoundsRefused(ExcludeRoundsRefusal(NewFilesAsk.PreviousKey, Seq(n)),
          s"round $roundId: its previous rounds can't be read") }
        requireNoExcluderBusy(round)
        excludedRounds(round)
        // the jurors can't take the files: this check only (a require of its own)
        val jury =
          try { DistributeImages.checkJury(round, User.distributionJurors(roundId)); None }
          catch { case _: IllegalArgumentException => Some(JobError(NewFilesAsk.JuryKey, Seq(n))) }
        jury.orElse { if (!ask.listOnly) requireNoPreviousRebalance(round); None }
      }
    } catch {
      case refused: ExcludeRoundsRefused => Some(JobError(refused.refusal.key, refused.refusal.args))
    }
  }

  /** A distribution job's params (`RoundService.enqueueOrFail`'s, and a `round_conflicts` job's follow-up,
    * [[RoundDistributionHandler.newFilesFollowUp]]): the round, the mode, what to do after a fill, "Also give out the
    * waiting files", whether its start is in the round's change log, the previous rounds' rules as read now, its source
    * version (a list's or a Commons category's lines looked up), a pasted list (`titles`) and its "Also add these files to
    * the contest's files".
    */
  def jobParams(round: Round, previous: Seq[Round], mode: String, completingCreation: Boolean, distributeAfter: Boolean,
      fromReview: Boolean = false, reapply: Boolean = false, topUpWaiting: Boolean = false, startLogged: Boolean = false,
      topNChecked: Boolean = false, sourceVersion: Option[(Long, String)] = None, titles: Seq[String] = Nil,
      listOnly: Boolean = false, extrasToContest: Boolean = false): JsObject = {
    val distribute = mode == Mode.Distribute
    // a list's version, or a Commons category's (R6b): the job looks its lines up
    val sourceId = sourceVersion.collect { case (id, m) if RoundSourceSnapshot.Checked(m) => id }
    Json.obj("roundId" -> round.getId, "completingCreation" -> completingCreation, "mode" -> mode) ++
      (if (distribute) Json.obj() else Json.obj("distributeAfter" -> distributeAfter)) ++
      (if (fromReview) Json.obj("fromReview" -> true) else Json.obj()) ++
      (if (reapply) Json.obj("reapply" -> true) else Json.obj()) ++
      // "Also give out the waiting files" (round-editing plan §7): kept by the distribute it queues
      (if (topUpWaiting) Json.obj("topUpWaiting" -> true) else Json.obj()) ++
      (if (startLogged) Json.obj(StartLoggedParam -> true) else Json.obj()) ++
      (if (topNChecked && round.topImages.isDefined) Json.obj(TopNCheckedParam -> true) else Json.obj()) ++
      // for the record: the job reads the round, whose settings don't change once created; but prevAverageRule(s) and
      // prevRejectedMode, which the job reads from here (RoundDistributionHandler.context)
      Json.obj("settings" -> services.RoundService.distributionSettings(round, previous)) ++
      sourceId.fold(Json.obj())(id => Json.obj("sourceId" -> id)) ++
      sourceVersion.fold(Json.obj()) { case (id, _) => Json.obj("sourceVersion" -> id) } ++
      (if (titles.isEmpty) Json.obj() else Json.obj("titles" -> titles, "titleCount" -> titles.size, "listOnly" -> listOnly)) ++
      (if (extrasToContest && titles.nonEmpty) Json.obj(ExtrasToContestParam -> true) else Json.obj())
  }

  /** A job's param: it is "Distribute new files" after R4's source edit ([[RoundDistributionHandler.sourceEditFollowUp]]);
    * its end queues no distribute when it added no file.
    */
  val SourceEditFollowUpParam = "sourceEditFollowUp"

  def sourceEditFollowUpOf(job: Job): Boolean = (job.params \ SourceEditFollowUpParam).asOpt[Boolean].contains(true)

  /** A `link` step's files at most (`jobs.roundDistribution.linkChunk`): 5 multi-row inserts of
    * [[db.scalikejdbc.CategoryLinkJdbc.LinkRows]].
    */
  val DefaultLinkChunk = 5000

  /** R6a's and R6b's param for a list or Commons category source's files, replaced by the round's stored setting
    * (V123, [[Round.alsoToContest]]): no job writes it now; V123 read it once, and a distribute a fill queues drops it.
    */
  val ListToContestParam = "listToContest"

  /** Whether `round`'s "Also add these files to the contest's files" (V123) applies: its setting on and its current
    * source a File list or a Commons category ([[RoundSourceSnapshot.Checked]]), the only sources the setting is
    * offered for.
    */
  def alsoToContestOn(round: Round)(implicit session: DBSession): Boolean =
    round.alsoToContest && round.id.exists(id =>
      DistributionSource.currentSource(id).exists(s => RoundSourceSnapshot.Checked(s._2)))

  /** How long the cut picker's category files are kept ([[RoundDistributionHandler.pickerCategoryIds]]). */
  val CategoryIdsTtlNanos: Long = 5L * 60 * 1000 * 1000 * 1000

  /** The categories kept at most. */
  val CategoryIdsMax = 20

  /** The category files' ids kept at most, in all: the oldest categories go first. */
  val CategoryIdsMaxTotal = 500000

  /** The cached categories (name, when read, ids held) to drop, oldest first, for a new one of
    * `incoming` ids: until fewer than `maxEntries` remain and their ids plus `incoming` are at most
    * `maxTotal`.
    */
  def categoryIdsToEvict(cached: Seq[(String, Long, Int)], incoming: Int, maxEntries: Int = CategoryIdsMax,
      maxTotal: Long = CategoryIdsMaxTotal): Seq[String] = {
    var held = cached.map(_._3.toLong).sum
    var entries = cached.size
    cached.sortBy(_._2).takeWhile { case (_, _, n) =>
      val drop = entries >= maxEntries || held + incoming > maxTotal
      if (drop) { held -= n; entries -= 1 }
      drop
    }.map(_._1)
  }

  /** Commons didn't give a category filter's files (down, slow, refused): the cut picker and the save's
    * check of a top N say so, not a server error.
    */
  final case class CategoryFilesUnavailable(category: String, cause: Throwable)
      extends RuntimeException(s"Commons didn't give the files of $category: ${cause.getClass.getSimpleName}", cause)

  /** The cut picker's ranking ([[RoundDistributionHandler.topNRanking]]): the previous rounds, the
    * order of yes/no ones (None: rated, or the legacy rule), the first files whole, and every file's
    * key ([[tieKey]]: equal keys tie) and score (a rated row's; 0 for a yes/no order's).
    */
  final case class TopNRanking(prevRounds: Seq[Round], order: Option[BinaryOrder],
      files: Seq[DistributionSource.RankedFile], keys: IndexedSeq[Seq[Double]], scores: IndexedSeq[Double],
      listed: Int = -1, voteFilters: Option[VoteFilterChoices] = None, unchecked: Int = 0,
      uncheckedTitles: Seq[String] = Nil)

  /** The unchecked files a top N's refusal names (V121): the first of them, by rank. */
  val UncheckedTitlesShown = 10

  /** "Count new files": the files a distribution would add now, and the candidates its upload-date rule
    * left out as not checked yet (V121), which the fill looks up first.
    */
  final case class NewFiles(count: Long, unchecked: Long = 0L)


  val Kind = "round_distribution"
  val SubjectType = "round"

  /** One active distribution per round (see V60). */
  def dedupeKey(roundId: Long): String = s"$Kind:$SubjectType:$roundId"

  /** Rows per chunk when `jobs.roundDistribution.chunkRows` isn't set: see the plan's
    * 13.7 measurements.
    */
  val DefaultChunkRows = 15000

  /** At most this many candidate images per window, whatever the jurors per image. */
  val MaxWindow = 20000

  val MaxMissingTitles = 100

  /** Which votes of the previous rounds pick their files, each round's on its own (a file
    * qualifies in any of its rounds): with `rated` ("selected by at least" set) only approvals (a
    * rated round's: any vote) are read; with `rejectedBy` ("exclude files rejected by at least
    * N") no file's round with N or more rejections in it (a yes/no round's "no", a rated round's
    * ✗). `grades`: the previous rounds are rated, their sums of
    * grades (a ✗ as 0) and their rated votes any vote, as the in-memory path reads them
    * (`SelectionQuery.grades`).
    */
  final case class PrevVotes(rated: Boolean = false, rejectedBy: Option[Int] = None, grades: Boolean = false,
      rejectedMode: RejectedMode = RejectedMode.Default)

  /** What the steps of one job need besides its state: built by `prepare`. */
  final case class Context(
      round: Round,
      prevRounds: Seq[Round],
      jurors: IndexedSeq[User],
      perImage: Int,
      // the per-image filters' chain, each filter named (why a list's file is not eligible, V124)
      filter: DistributeImages.PerImageFilters,
      coi: Map[String, CoiMembers.Member],
      votes: PrevVotes,
      topN: Option[Int],
      topOrder: Option[BinaryOrder],
      categoryId: Option[Long],
      listSource: Option[Long],
      // each previous round's: a file's row of a round is scored in it
      denominators: Seq[(Long, Denominator)],
      // "Leave out files that are in round(s)" (V95): their files are no candidates, in every query
      excluded: Seq[Long],
      windowSize: Int,
      voteSelection: Option[VoteFilterChoices.Selection] = None,
      // the round's upload-date rule as applied (V121), if it has one
      upload: Option[UploadWindow] = None
  )

  /** The candidates' first uploads looked up in [[prepare]] from the "uploads" phase's `cursor`: the files
    * not known yet (`ids`, in page order) and what Commons answered.
    */
  final case class UploadChunk(cursor: Long, ids: Seq[Long], uploads: CommonsSource.FirstUploads)

  /** The files whose first upload an "uploads" step looks up: at most 10 Commons requests of 50. */
  val UploadsChunk = 500

  /** The files of `titles` titles of a job's pasted list, from the `index`th: those stored,
    * those fetched from Commons (to insert), those stored that Commons has otherwise now (to
    * update), and the titles found nowhere.
    */
  final case class ListChunk(
      index: Int,
      titles: Int,
      stored: Seq[Image],
      fetched: Seq[Image],
      changed: Seq[Image],
      missingTitles: Seq[String],
      firstUploads: CommonsSource.FirstUploads = CommonsSource.FirstUploads.empty
  )

  /** A list source's lines (number, as submitted) from `firstLine`, and their files on Commons: by title,
    * the titles Commons has no file of, and where it redirects the others ([[CommonsSource.titleTargets]]).
    */
  final case class ResolveChunk(
      firstLine: Int,
      lines: Seq[(Int, String)],
      byTitle: Map[String, Image],
      missing: Set[String],
      targets: Map[String, String],
      firstUploads: CommonsSource.FirstUploads = CommonsSource.FirstUploads.empty
  )

  /** A Commons category version's files as [[RoundDistributionHandler.nextIntakeChunk]] listed them (R6b): the
    * categories, the files' titles in Commons' order (each file once), and whether they have more than
    * [[RoundSourceSnapshot.MaxLines]] files (`over`: then not all are listed).
    */
  final case class IntakeChunk(sourceId: Long, categories: Seq[String], titles: Seq[String], over: Boolean,
      failure: Option[JobError] = None) {

    /** Not read: Commons failing, or a name that is no title (`failure`, its refusal with its reference). */
    def unavailable: Boolean = failure.isDefined
  }

  /** Files per request of a Commons category's listing (the API's limit without `apihighlimits`). */
  val IntakePage = 500

  /** A Commons category source whose categories have no file (R6b): the job fails, nothing written. */
  val CategoryEmptyKey = "round.source.commons.category.empty"

  /** A Commons category source over the files a version takes (R6b): the job fails, nothing written. */
  val CategoryTooLargeKey = "round.source.commons.category.too.large"

  /** A Commons category source Commons failed to count or list (an API error, a timeout; R6b): the job fails,
    * nothing written; Retry reads it again.
    */
  val CategoryUnavailableKey = "round.source.commons.category.unavailable"

  /** A Commons category source whose category's name is no title on Commons (R6b): the job fails, nothing written. */
  val CategoryInvalidKey = "round.source.commons.category.invalid"

  /** The category rule that filters the files of the version `sourceId` ([[RoundSourceSnapshot.filterRule]]; none:
    * the round's rule).
    */
  def filterRuleOf(rule: CategoryRule, sourceId: Option[Long]): CategoryRule =
    RoundSourceSnapshot.filterRule(rule, sourceId.flatMap(DistributionSource.sourceMode(_)))

  /** What one step of a Commons category version's intake did ([[RoundDistributionHandler.intakeStep]]): the
    * version needs none (it has its lines), the listed files were not prepared, they were written as that many
    * lines, or the intake was refused.
    */
  sealed trait IntakeStep
  object IntakeStep {
    case object Unneeded extends IntakeStep
    case object NotPrepared extends IntakeStep
    final case class Listed(lines: Int) extends IntakeStep
    final case class Refused(error: JobError) extends IntakeStep
  }

  /** What one step of a list version's lookup did ([[RoundDistributionHandler.resolveStep]]): no line was
    * pending (the lookup is finished), the prepared lines were not the next ones (the next turn prepares them),
    * or that many lines were resolved.
    */
  sealed trait ResolveStep
  object ResolveStep {
    case object Finished extends ResolveStep
    case object NotPrepared extends ResolveStep
    final case class Resolved(lines: Int, uploads: UploadTally) extends ResolveStep
  }

  object Phase {
    /** A list source's lines looked up on Commons (decided 2026-11-29), before the fill. */
    val Resolve = "resolve"
    /** A round with an upload-date rule (V121): its candidates' unknown first uploads looked up, before the fill. */
    val Uploads = "uploads"
    val Rank = "rank"
    val Distribute = "distribute"
    val List = "list"
    /** V123: the round's files linked into the contest's files ("Also add these files to the contest's files"), after
      * its last adding step, before "verify".
      */
    val Link = "link"
    val Verify = "verify"
    val Assign = "assign"
    val Complete = "complete"
    /** A re-apply (P3-5): the round's own `fill` files checked against the filters, before the fill. */
    val Scan = "scan"
    /** A distribute's "Also give out the waiting files" (round-editing plan §7): after "assign". */
    val TopUp = "topup"
  }

  /** "Also give out the files waiting for a juror" was ticked with "Distribute new files" (§7). */
  def topUpWaiting(job: Job): Boolean = (job.params \ "topUpWaiting").asOpt[Boolean].getOrElse(false)

  /** The job's pasted list of files to add to the round (`params.titles`), if it has one. */
  def titlesOf(job: Job): Seq[String] = (job.params \ "titles").asOpt[Seq[String]].getOrElse(Nil)

  /** At most `n` of the pasted titles, from the `from`th. */
  def titlesOf(job: Job, from: Int, n: Int): Seq[String] =
    (job.params \ "titles").asOpt[JsArray].fold(Seq.empty[String])(_.value.slice(from, from + n).map(_.as[String]).toSeq)

  def titleCountOf(job: Job): Int = (job.params \ "titleCount").asOpt[Int].getOrElse(0)

  /** The rule the job's rated previous round scored its files by when it was queued
    * (`params.settings.prevAverageRule`, RoundService): None for a job queued before V90.
    */
  def averageRuleOf(job: Job): Option[AverageRule] =
    (job.params \ "settings" \ "prevAverageRule").asOpt[String].flatMap(AverageRule.parse)

  /** The rule a job's rated previous rounds score their files by: the one it recorded, else, for
    * a job queued before V90 (resumed across the deploy), [[AverageRule.Assigned]], the rule its
    * distribution applied before V90 (the rate sum over each file's vote rows). Not the round's
    * own rule, which V90 sets to `rated`: a job resumed across the deploy would apply two rules.
    * (A former `optional_rate` source's rule, the sum over its active jurors, isn't reproduced:
    * such a distribution finishes before the deploy, round images §17's deploy note.)
    */
  def jobAverageRule(job: Job): AverageRule = averageRuleOf(job).getOrElse(AverageRule.Assigned)

  /** The rule each of a job's rated previous rounds scores its files by: the one recorded for it
    * (`params.settings.prevAverageRules`, by round id, RoundService), else [[jobAverageRule]] (a
    * job queued before the rules were recorded per round, triage R196-1: its one rule for all).
    */
  def jobAverageRules(job: Job): Long => AverageRule = {
    val perRound = (job.params \ "settings" \ "prevAverageRules").asOpt[Map[String, String]].getOrElse(Map.empty)
    val fallback = jobAverageRule(job)
    roundId => perRound.get(roundId.toString).flatMap(AverageRule.parse).getOrElse(fallback)
  }

  /** How the job applies "rejected by at least N" (`params.settings.prevRejectedMode`, recorded by
    * RoundService when queued, V93): a job queued before V93 excludes those files, the filter's
    * meaning then.
    */
  def jobRejectedMode(job: Job): RejectedMode =
    RejectedMode.fromStored((job.params \ "settings" \ "prevRejectedMode").asOpt[String])

  /** The mode a context applies: the job's recorded one, else ("Count new files") the round's. */
  private def jobMode(recorded: Option[RejectedMode], round: Round): RejectedMode =
    recorded.getOrElse(round.prevRejectedMode)

  /** The job only adds its list: the round's filters choose nothing. */
  def listOnly(job: Job): Boolean = (job.params \ "listOnly").asOpt[Boolean].getOrElse(false)

  /** A job's step of the two (P3): `params.mode`, None for a job queued before P3 (one pass). */
  object Mode {
    val Fill = "fill"
    val Distribute = "distribute"
  }

  def modeOf(job: Job): Option[String] = (job.params \ "mode").asOpt[String]

  /** A fill (P3): it adds the files with no votes; a distribute gives them out after it. */
  def fillOnly(job: Job): Boolean = modeOf(job).contains(Mode.Fill)

  /** A fill that queues the distribute as it ends ("Distribute as soon as ready", D4). */
  def distributeAfter(job: Job): Boolean = (job.params \ "distributeAfter").asOpt[Boolean].getOrElse(false)

  /** The distribute job a fill queues: its params, mode `distribute`, without the fill's list, and
    * without its source version: the distribute gives out the files the fill admitted and checks
    * no list again.
    */
  def distributeParams(job: Job): JsObject =
    (job.params - "distributeAfter" - "titles" - "titleCount" - "listOnly" - "fromReview" - "reapply" -
      "sourceId" - "sourceVersion" - ListToContestParam - ExtrasToContestParam - SourceEditFollowUpParam) ++
      Json.obj("mode" -> Mode.Distribute)

  /** The review's Distribute: mode `distribute`. */
  def distributeMode(job: Job): Boolean = modeOf(job).contains(Mode.Distribute)

  /** The job's distribution to the round's jurors has its start in the round's settings log (the jurors form's
    * Distribute, "Distribute new files": [[RoundChanges.Path.Jurors]], [[RoundChanges.Path.NewFiles]]): the job writes
    * its end ([[RoundChanges.Path.DistributionEnd]]). Kept by the distribute a fill queues ([[distributeParams]]): the
    * fill's end then writes none, the distribute's does.
    */
  val StartLoggedParam = "startLogged"

  def startLogged(job: Job): Boolean = (job.params \ StartLoggedParam).asOpt[Boolean].contains(true)

  /** Queued on a round in review ("Distribute new files" there): its end leaves it in review. */
  def fromReview(job: Job): Boolean = (job.params \ "fromReview").asOpt[Boolean].getOrElse(false)

  /** A fill re-applying the round's filters in review (P3-5): it scans the round's `fill` files
    * first and deletes those that no longer pass (D16).
    */
  def reapplyMode(job: Job): Boolean = (job.params \ "reapply").asOpt[Boolean].getOrElse(false)

  /** A top N ranked with the round's disqualified files skipped, as a re-apply ranks (D17): R4's "Distribute new
    * files" after a source edit ([[RoundDistributionHandler.sourceEditFollowUp]]).
    */
  def skipDq(job: Job): Boolean = (job.params \ "skipDq").asOpt[Boolean].getOrElse(false)

  /** A Retry refused: the review fill's round is no longer in review. */
  val ReviewGoneKey = "job.error.review.not.in.review"

  /** A re-apply refused at its scan: the round has a vote now (D16: no file is deleted then). */
  val ReapplyVotedKey = "job.error.reapply.voted"

  /** The previous rounds' votes as a short text (their count, rate sum and a checksum of each
    * vote's file, juror, round and rate), None without previous rounds: a fill records it as it
    * ends, the review page compares it with the current one (D18). One read of their votes.
    */
  def prevFingerprint(prevIds: Seq[Long])(implicit session: DBSession = AutoSession): Option[String] =
    if (prevIds.isEmpty) None
    else
      sql"""SELECT COUNT(*), COALESCE(SUM(rate), 0),
                   COALESCE(BIT_XOR(CRC32(CONCAT_WS(':', page_id, jury_id, round_id, COALESCE(rate, 0)))), 0)
            FROM vote WHERE round_id IN (${prevIds.distinct.sorted})"""
        .map(rs => s"${rs.long(1)}:${rs.long(2)}:${rs.long(3)}").single()

  def roundIdOf(job: Job): Long =
    (job.params \ "roundId").asOpt[Long].orElse(job.subjectId).getOrElse(
      throw new IllegalStateException(s"Job ${job.id}: no round"))

  def stateOf(job: Job): DistributionState =
    job.state.validate[DistributionState].getOrElse(DistributionState(Phase.Distribute))

  def imagesAdded(job: Job): Long = stateOf(job).imagesAdded

  /** The round's previous rounds, in its order, from its own contest only (another
    * contest's rounds would be frozen and their images copied), all of one rating, the same
    * scale ([[Round.sameRateType]]).
    */
  def previousRounds(round: Round): Seq[Round] = {
    val ids = round.previousIds
    val found = if (ids.isEmpty) Nil else Round.findByIds(round.contestId, ids)
    val prevRounds = ids.flatMap(id => found.find(_.id.contains(id)))
    require(
      Round.sameRateType(prevRounds),
      s"previous rounds [${prevRounds.flatMap(_.id).mkString(", ")}] must all have the same rating (one scale, as many criteria)"
    )
    require(
      ids.size == prevRounds.size,
      s"previous rounds [${ids.mkString(", ")}] not all found: got [${prevRounds.flatMap(_.id).mkString(", ")}]"
    )
    prevRounds
  }

  /** The rounds whose files the round leaves out ([[Round.excludeRounds]], V95), checked as the round
    * form checks them ([[excludedRoundsError]]). A round deleted since its creation fails the
    * distribution rather than leaving its files in. `checkBusy`: also refuse one being distributed
    * now (all but "Count new files").
    */
  def excludedRounds(round: Round, checkBusy: Boolean = true): Seq[Long] = {
    val ids = round.excludeRounds
    // a stored round's ids may name a round deleted since (by SQL): said so; a new one's are as posted
    excludedRoundsError(round, Round.findByIdsInAnyContest, if (checkBusy) distributingNow else _ => false,
      tellMissing = round.id.isDefined)
      .foreach { refusal =>
        val text = refusal.key match {
          case ExcludeRoundsSelf     => s"round ${round.id.orNull} can't leave out its own files"
          case ExcludeRoundsPrevious =>
            s"rounds to leave out [${ids.mkString(", ")}] include one of its previous rounds [${round.previousIds.mkString(", ")}]"
          case ExcludeRoundsBusy     =>
            s"round ${refusal.args.mkString} to leave out is being distributed, or its creation failed: " +
              "finish or retry its distribution first"
          case ExcludeRoundsMissing  =>
            s"round ${refusal.args.mkString}, left out by round ${round.id.orNull}, no longer exists: a database admin " +
              "must remove it from the round's exclude_rounds"
          case _ => s"rounds to leave out [${ids.mkString(", ")}] must be other rounds of contest ${round.contestId}"
        }
        // a refusal of our own checks: the round form shows its message (RoundController.failed)
        throw ExcludeRoundsRefused(refusal, text)
      }
    ids
  }

  /** A refusal of a round's rounds to leave out: a message key and its arguments. */
  final case class ExcludeRoundsRefusal(key: String, args: Seq[String] = Nil)

  /** [[excludedRounds]]' refusal, a `require`'s (its text after "requirement failed: ", as
    * [[controllers.RoundController.refusal]] reads one), with the message the form shows.
    */
  final case class ExcludeRoundsRefused(refusal: ExcludeRoundsRefusal, text: String)
      extends IllegalArgumentException("requirement failed: " + text)

  /** The refusal of `round`'s rounds to leave out, if any, in this order, each checked before the
    * lookups the next ones need: the round itself; a value that is no round id, or more than the
    * column holds (no lookup); with `tellMissing` (a stored round's setting: the service and the
    * job), one that no longer exists (deleted by SQL; `lookup` finds rounds by id in any contest),
    * with its id; one not among its contest's rounds (another contest's, or, without `tellMissing`,
    * none: the form doesn't tell which, so a posted id says nothing of other contests); a previous
    * round of the round (its files would all be left out: an empty round); one being distributed
    * now (`busy`: [[distributingNow]], or nothing for "Count new files"), whose files still coming
    * would end up in both rounds, with its description.
    */
  def excludedRoundsError(round: Round, lookup: Seq[Long] => Seq[Round], busy: Round => Boolean,
      tellMissing: Boolean = false): Option[ExcludeRoundsRefusal] = {
    val ids = round.excludeRounds
    if (ids.isEmpty) None
    else if (round.id.exists(ids.contains)) Some(ExcludeRoundsRefusal(ExcludeRoundsSelf))
    else if (ids.exists(_ <= 0) || round.excludeRoundsStored.exists(_.length > ExcludeRoundsMaxLength))
      Some(ExcludeRoundsRefusal(ExcludeRoundsOther))
    else {
      val found = lookup(ids)
      val ofContest = found.filter(_.contestId == round.contestId)
      val missing = ids.filterNot(id => found.exists(_.id.contains(id)))
      if (tellMissing && missing.nonEmpty) Some(ExcludeRoundsRefusal(ExcludeRoundsMissing, Seq(missing.head.toString)))
      else if (!ids.forall(id => ofContest.exists(_.id.contains(id)))) Some(ExcludeRoundsRefusal(ExcludeRoundsOther))
      else if (ids.exists(round.previousIds.contains)) Some(ExcludeRoundsRefusal(ExcludeRoundsPrevious))
      else
        ofContest.find(busy)
          .map(r => ExcludeRoundsRefusal(ExcludeRoundsBusy, Seq(r.description)))
    }
  }

  /** The round is being distributed: being created (`distributing`), or with an active distribution
    * job, queued or running (V60's `active_dedupe_key`). `distributing` also holds for a round whose
    * creation failed (no active job, until its Retry or resubmit): it is refused too, since it is
    * only partly filled and its Retry adds the rest, files the round leaving it out could take.
    * A round in review ([[Round.inReview]], P3) isn't busy: its files change only by a job, which
    * holds the key this checks (round-editing plan §6.2); otherwise a round leaving it out would be
    * blocked for the whole review.
    */
  def distributingNow(round: Round): Boolean =
    (round.distributing && !round.inReview) || hasActiveJob(round)

  private def hasActiveJob(round: Round): Boolean =
    round.id.exists(id => JobJdbc.activeByDedupeKey(dedupeKey(id)).isDefined)

  /** The reverse of [[excludedRounds]]' busy check: another round of `round`'s contest that leaves
    * out `round`'s files ([[Round.excludeRounds]]) and has an active distribution job, queued or
    * running. That job reads `round`'s files as they are when each of its windows runs, so files a
    * distribution of `round` added now could end up in both rounds. Only an active job counts, not
    * the `distributing` flag: a round leaving out `round` whose creation failed checks `round`
    * again when it is retried ([[excludedRounds]]).
    */
  def excluderBusy(round: Round): Option[Round] =
    round.id.flatMap(_ => services.RoundLineage.excluders(round, Round.findByContest(round.contestId)).find(hasActiveJob))

  /** Refuses ([[ExcludeRoundsRefused]], [[ExcludeRoundsExcluderBusy]]) a distribution of `round`
    * while a round leaving out its files is being distributed ([[excluderBusy]]).
    */
  def requireNoExcluderBusy(round: Round): Unit =
    excluderBusy(round).foreach { r =>
      throw ExcludeRoundsRefused(
        ExcludeRoundsRefusal(ExcludeRoundsExcluderBusy, Seq(r.description)),
        s"round ${r.getId}, which leaves out round ${round.getId}'s files, is being distributed: " +
          s"distribute round ${round.getId} again when it has finished")
    }

  /** Refuses ([[ExcludeRoundsRefused]], [[PreviousRebalancing]]) a distribution of `round` while
    * one of its previous rounds has a `round_rebalance` job queued or running (a juror being added:
    * its votes move while the distribution would read them; docs/plans/2026-11-16-round-editing.md,
    * §5 "Refusals"), or a `round_membership` job (R4: its files leaving, their votes set aside). The rounds it leaves out need no such check: a rebalance adds no file to its
    * round, and any active job of theirs already counts as busy ([[distributingNow]]).
    */
  def requireNoPreviousRebalance(round: Round)(implicit session: DBSession = AutoSession): Unit =
    round.previousIds.foreach { id =>
      JobJdbc.activeByDedupeKey(dedupeKey(id)).filter(j => RoundRebalanceHandler.PausingKinds.contains(j.kind)).foreach { _ =>
        val number = Round.findById(id).map(_.description).getOrElse(id.toString)
        throw ExcludeRoundsRefused(ExcludeRoundsRefusal(PreviousRebalancing, Seq(number)),
          s"previous round $id is held by a job that moves or changes its files: distribute again when that has finished")
      }
    }

  /** A previous round is held by a job of the pausing kinds (a juror's add or reassign, a change of its files or jurors
    * per file, a disqualify or requalify of its conflicts of interest: [[requireNoPreviousRebalance]]).
    */
  val PreviousRebalancing = "error.previous.round.rebalancing"

  val ExcludeRoundsSelf = "error.exclude.rounds.self"
  val ExcludeRoundsOther = "error.exclude.rounds.other"
  val ExcludeRoundsPrevious = "error.exclude.rounds.previous"
  val ExcludeRoundsBusy = "error.exclude.rounds.busy"
  val ExcludeRoundsMissing = "error.exclude.rounds.missing"
  val ExcludeRoundsExcluderBusy = "error.exclude.rounds.excluder.busy"

  /** Every refusal key above: a job failed by one stores it ([[services.jobs.JobError.decode]]). */
  val ExcludeRoundsKeys: Set[String] = Set(ExcludeRoundsSelf, ExcludeRoundsOther, ExcludeRoundsPrevious,
    ExcludeRoundsBusy, ExcludeRoundsMissing, ExcludeRoundsExcluderBusy, PreviousRebalancing)

  /** `round.exclude_rounds` is a VARCHAR(255) (V95). */
  val ExcludeRoundsMaxLength = 255

  /** The denominator of an image's score in a previous round ([[ImageWithRating.totalRate]] of
    * a grouped image), by the round's [[AverageRule]]: a constant for a binary round (its
    * jurors) and a sum round (1: the sum), else the image's rows (`PerImage`, assigned) or its
    * rated rows (`PerImageRated`).
    */
  sealed trait Denominator
  object Denominator {
    final case class Const(n: Long) extends Denominator
    case object PerImage extends Denominator
    case object PerImageRated extends Denominator
  }
}

/** A keyset window of candidates: `size` page ids after the cursor, up to `last`. */
final case class Window(size: Int, last: Long, ids: Seq[Long] = Nil)

object Window {
  val empty: Window = Window(0, 0L)
}

/** The streamed candidate queries of [[RoundDistributionHandler]]. */
object DistributionSource {

  import RoundDistributionHandler.{Denominator, PrevVotes}

  private val i = ImageJdbc.syntax("i")

  /** With "selected by at least" set, only approvals (rated votes) are read; with "rejected by at
    * least N", no vote row `s` of a round where its file was rejected N times or more (`Exclude`),
    * or only those (`Only`, V93): each round on its own (a juror has one vote of a file in a
    * round), so a file passes if it passes in one of its rounds (triage R196-1). The rejection
    * check is correlated to the row's round and page id: NULL-safe (unlike `NOT IN`, where one
    * NULL page id in the subquery would drop every row) and read from the `(round_id, page_id,
    * rate)` index alone, rather than counting every previous-round rejection again in each window.
    */
  private def votesCond(votes: PrevVotes): SQLSyntax = {
    val rated = if (votes.rated) sqls"AND ${ratedVote(votes)}" else sqls""
    val rejected = votes.rejectedBy.fold(sqls"") { n =>
      val atLeast = sqls"""EXISTS (SELECT 1 FROM vote r
             WHERE r.round_id = s.round_id AND r.page_id = s.page_id AND ${VoteSql.rejected(VoteSql.r)}
             HAVING COUNT(*) >= $n)"""
      votes.rejectedMode match {
        case RejectedMode.Exclude => sqls"AND NOT $atLeast"
        case RejectedMode.Only    => sqls"AND $atLeast"
      }
    }
    sqls"$rated $rejected"
  }

  /** A rated vote of the previous rounds: a yes/no round's yes, a rated round's any vote. */
  private def ratedVote(votes: PrevVotes): SQLSyntax =
    if (votes.grades) VoteSql.voted() else VoteSql.positive()

  /** A file's aggregates in one previous round, over its vote rows `s` read: the rate sum `rs`
    * (a rated round's of grades, a ✗ as 0), the rows `c` and the rated rows `v`.
    */
  private def roundAggregates(votes: PrevVotes): SQLSyntax =
    if (votes.grades) sqls"SUM(${VoteSql.grade()}) rs, COUNT(*) c, SUM(${VoteSql.voted()}) v"
    else sqls"SUM(s.rate) rs, COUNT(*) c, SUM(${VoteSql.positive()}) v"

  /** Images of the round never come back: the anti-join that makes a resume idempotent.
    * Nor do those with votes of the round moved aside (V63): they are in the round's count
    * already, and get their votes back if the file is restored. A file with a row in the
    * round (round_image, V84), whatever its status, is in it; the vote and vote_aside checks
    * stay until the round_image_check job has shown no drift on production (plan §6, P1).
    */
  private def notInRound(roundId: Long, pageId: SQLSyntax): SQLSyntax =
    sqls"""NOT EXISTS (SELECT 1 FROM round_image xr WHERE xr.round_id = $roundId AND xr.page_id = $pageId)
           AND NOT EXISTS (SELECT 1 FROM vote x WHERE x.round_id = $roundId AND x.page_id = $pageId)
           AND NOT EXISTS (SELECT 1 FROM vote_aside xd WHERE xd.round_id = $roundId AND xd.page_id = $pageId)"""

  /** Not a file of the rounds the round leaves out ([[Round.excludeRounds]], V95): no row of the file
    * in their round_image, whatever its status (in, deleted, dq) or votes; nothing without them. A
    * correlated anti-join on round_image's primary key (round_id, page_id), as [[notInRound]]'s.
    */
  private def notInExcluded(excluded: Seq[Long], pageId: SQLSyntax): SQLSyntax =
    if (excluded.isEmpty) sqls""
    else sqls"AND NOT EXISTS (SELECT 1 FROM round_image xe WHERE xe.round_id IN ($excluded) AND xe.page_id = $pageId)"

  /** A candidate query's files: those not in the round ([[notInRound]]), or, `restrictTo`, only those
    * files, in the round or not (a re-apply's scan window).
    */
  private def inWindow(roundId: Long, restrictTo: Option[Seq[Long]], pageId: SQLSyntax): SQLSyntax =
    restrictTo.fold(notInRound(roundId, pageId)) { ids =>
      if (ids.isEmpty) sqls"FALSE" else sqls"$pageId IN ($ids)"
    }

  /** Not a disqualified file of `roundId` (a re-apply's top-N, D17); nothing without it. */
  private def notDqIn(roundId: Option[Long], pageId: SQLSyntax): SQLSyntax =
    roundId.fold(sqls"")(id =>
      sqls"""AND NOT EXISTS (SELECT 1 FROM round_image xq
                             WHERE xq.round_id = $id AND xq.page_id = $pageId AND xq.status = ${RoundImageJdbc.Status.Dq})""")

  /** No vote filter: the previous rounds' files are those `in` them (round_image), read
    * one row per file instead of per vote.
    */
  private def unfiltered(votes: PrevVotes): Boolean = !votes.rated && votes.rejectedBy.isEmpty

  /** The round's source: its latest applied version. A missing source row is legacy, including jobs created by
    * older versions. A source preview's proposed version (`preview_job_id` set, V120) is never current: fills,
    * "Distribute new files", `sourceIsCurrent`, `latestFillJob`, `inputOf` and `failedListCreation` ignore it.
    */
  def currentSource(roundId: Long)(implicit session: DBSession = AutoSession): Option[(Long, String)] =
    sql"SELECT id, mode FROM round_source WHERE round_id = $roundId AND preview_job_id IS NULL ORDER BY id DESC LIMIT 1"
      .map(rs => rs.long(1) -> rs.string(2)).single()

  /** The mode of the version `sourceId` (any: applied or proposed). */
  def sourceMode(sourceId: Long)(implicit session: DBSession = AutoSession): Option[String] =
    sql"SELECT mode FROM round_source WHERE id = $sourceId".map(_.string(1)).single()

  /** The round's current version if it has lines and checked files: a pasted or uploaded list, or a Commons
    * category's files (R6b, [[RoundSourceSnapshot.Checked]]).
    */
  def currentList(roundId: Long)(implicit session: DBSession = AutoSession): Option[Long] =
    currentSource(roundId).collect { case (id, mode) if RoundSourceSnapshot.Checked(mode) => id }

  /** A Commons category version whose files are not listed yet (R6b): it has no line. A category with no file
    * gets none, and its intake is refused ([[RoundDistributionHandler.CategoryEmptyKey]]), so it never passes
    * as listed.
    */
  def needsIntake(sourceId: Long)(implicit session: DBSession = AutoSession): Boolean =
    sql"""SELECT 1 FROM round_source s WHERE s.id = $sourceId AND s.mode = ${RoundSourceSnapshot.CommonsCategory}
          AND NOT EXISTS (SELECT 1 FROM round_source_input i WHERE i.source_id = s.id)""".map(_ => true).single().isDefined

  /** A list version's next lines still to look up: (line number, as submitted), in order. */
  def pendingLines(sourceId: Long, limit: Int)(implicit session: DBSession): Seq[(Int, String)] =
    sql"""SELECT line_number, submitted FROM round_source_input WHERE source_id = $sourceId AND outcome = 'pending'
          ORDER BY line_number LIMIT $limit""".map(rs => rs.int(1) -> rs.string(2)).list()

  /** A list version's lines still to look up when its lookup began (those looked up and those left). */
  def lineCount(sourceId: Long)(implicit session: DBSession): Long =
    sql"SELECT COUNT(*) FROM round_source_input WHERE source_id = $sourceId AND outcome NOT IN ('unreadable', 'duplicate')"
      .map(_.long(1)).single().getOrElse(0L)

  def hasPending(sourceId: Long)(implicit session: DBSession = AutoSession): Boolean =
    pendingLines(sourceId, 1).nonEmpty

  /** The files a list version's lines named so far. */
  def listedFiles(sourceId: Long)(implicit session: DBSession): Set[Long] =
    sql"SELECT page_id FROM round_source_file WHERE source_id = $sourceId".map(_.long(1)).list().toSet

  /** A list's dispositions whose files have a shared `images` row: those its fills may take (`unknown`: once a
    * later fill learns its first upload in the window, [[RoundDistributionHandler]]'s "uploads" phase).
    */
  val TakeableDispositions: Set[String] = Set("eligible", UploadWindow.Unknown.disposition)

  /** The first uploads of `ids` as their shared `images` rows have them (V118), of the checked ones only: the
    * time, or None if Commons gave none ([[UploadWindow.NoTime]]); a file not checked yet is not in the map
    * ([[UploadWindow.Unknown]]).
    */
  def firstUploadsOf(ids: Seq[Long])(implicit session: DBSession): Map[Long, Option[Long]] =
    ids.distinct.grouped(1000).flatMap { chunk =>
      sql"""SELECT page_id, first_upload_ms FROM images WHERE page_id IN ($chunk) AND first_upload_checked = TRUE"""
        .map(rs => rs.long(1) -> rs.longOpt(2)).list()
    }.toMap

  /** The first uploads of a list version's files `ids` as the version recorded them (`round_source_file`, V118),
    * as [[firstUploadsOf]]: the checked ones only.
    */
  def listFirstUploadsOf(sourceId: Long, ids: Seq[Long])(implicit session: DBSession): Map[Long, Option[Long]] =
    ids.distinct.grouped(1000).flatMap { chunk =>
      sql"""SELECT page_id, first_upload_ms FROM round_source_file
            WHERE source_id = $sourceId AND page_id IN ($chunk) AND first_upload_checked = TRUE"""
        .map(rs => rs.long(1) -> rs.longOpt(2)).list()
    }.toMap

  /** Of `ids`, the list version `sourceId`'s files its upload-date rule left out (`early`, `late`, `no_time`: decided
    * after the version's other rules), by the version's primary key (`source_id`, `page_id`).
    */
  def listDatedOut(sourceId: Long, ids: Seq[Long])(implicit session: DBSession): Set[Long] =
    ids.distinct.grouped(1000).flatMap { chunk =>
      sql"""SELECT page_id FROM round_source_file WHERE source_id = $sourceId AND page_id IN ($chunk)
            AND disposition IN (${Seq(UploadWindow.Early, UploadWindow.Late, UploadWindow.NoTime).map(_.disposition)})"""
        .map(_.long(1)).list()
    }.toSet

  /** The round's own `in` files after `cursor`, at most `limit`, in page order, not deleted on Commons, whose
    * first upload is not checked yet: R4's apply and the source preview look them up with the candidates
    * ([[RoundDistributionHandler.uploadChunk]]), by the `round_image` primary key.
    */
  def membersToCheck(roundId: Long, cursor: Long, limit: Int)(implicit session: DBSession): Seq[Long] =
    sql"""SELECT ri.page_id FROM round_image ri JOIN images i ON i.page_id = ri.page_id
          WHERE ri.round_id = $roundId AND ri.status = ${RoundImageJdbc.Status.In} AND ri.page_id > $cursor
            AND i.first_upload_checked = FALSE AND i.deleted_at IS NULL
          ORDER BY ri.page_id LIMIT $limit""".map(_.long(1)).list()

  /** The next files after `cursor`, at most `limit`, in page order, whose first upload the round's fill
    * looks up (its "uploads" phase, V121): a list version's files recorded as `unknown`; else the
    * candidates' files (the contest's category, or the previous rounds' files) not deleted on Commons whose
    * shared row is not checked yet. A superset of the fill's candidates: their other rules apply later.
    */
  def uploadsToCheck(c: RoundDistributionHandler.Context, cursor: Long, limit: Int)(implicit session: DBSession): Seq[Long] =
    if (c.listSource.isDefined)
      sql"""SELECT page_id FROM round_source_file WHERE source_id = ${c.listSource.get}
            AND disposition = ${UploadWindow.Unknown.disposition} AND page_id > $cursor ORDER BY page_id LIMIT $limit"""
        .map(_.long(1)).list()
    else if (c.prevRounds.nonEmpty)
      sql"""SELECT DISTINCT ri.page_id FROM round_image ri JOIN images i ON i.page_id = ri.page_id
            WHERE ri.round_id IN (${c.prevRounds.flatMap(_.id)}) AND ri.page_id > $cursor
              AND i.first_upload_checked = FALSE AND i.deleted_at IS NULL
            ORDER BY ri.page_id LIMIT $limit""".map(_.long(1)).list()
    else c.categoryId.fold(Seq.empty[Long]) { categoryId =>
      sql"""SELECT cm.page_id FROM category_members cm JOIN images i ON i.page_id = cm.page_id
            WHERE cm.category_id = $categoryId AND cm.page_id > $cursor
              AND i.first_upload_checked = FALSE AND i.deleted_at IS NULL
            ORDER BY cm.page_id LIMIT $limit""".map(_.long(1)).list()
    }

  /** Of the window's eligible files of the list (`ids`), the titles of those the round doesn't have and
    * the fill doesn't add (`passed`): left out.
    */
  def listLeftOut(sourceId: Long, roundId: Long, ids: Seq[Long], passed: Set[Long])(implicit session: DBSession): Seq[String] =
    if (ids.isEmpty) Nil
    else sql"""SELECT sf.page_id, sf.checked_title FROM round_source_file sf
              WHERE sf.source_id = $sourceId AND sf.page_id IN ($ids) AND ${notInRound(roundId, sqls"sf.page_id")}
              ORDER BY sf.page_id""".map(rs => rs.long(1) -> rs.stringOpt(2)).list()
      .collect { case (id, title) if !passed(id) => title.getOrElse(s"#$id") }

  def listCount(sourceId: Long, excluded: Seq[Long])(implicit session: DBSession): Long =
    sql"""SELECT COUNT(*) FROM round_source_file sf WHERE sf.source_id = $sourceId AND sf.disposition = 'eligible'
          ${notInExcluded(excluded, sqls"sf.page_id")}""".map(_.long(1)).single().getOrElse(0L)

  /** The next window of a list's eligible files, with their ids: the rounds left out are applied by
    * [[listCandidates]], so that the files they take are reported as left out ([[listLeftOut]]).
    */
  def listWindow(sourceId: Long, cursor: Long, size: Int)(implicit session: DBSession): Window = {
    val ids = sql"""SELECT sf.page_id FROM round_source_file sf WHERE sf.source_id = $sourceId
          AND sf.disposition = 'eligible' AND sf.page_id > $cursor ORDER BY sf.page_id LIMIT $size"""
      .map(_.long(1)).list()
    Window(ids.size, ids.lastOption.getOrElse(cursor), ids)
  }

  /** The list's eligible files in (from, to] ([[candidates]]); with `anyChecked`, also those its lookup found not
    * eligible by the round's other rules (`ineligible`; not those marked deleted, nor those its upload-date rule
    * decided): the source preview's conflict-of-interest check of a list ([[RoundSourcePreviewHandler]]), whose
    * dispositions were decided with the conflicts of interest left out. With `unknownToo` (not with `anyChecked`),
    * also those that passed the other rules but whose first upload is not known yet (`unknown`): the source preview's
    * and R4's check of a member kept as "upload time not checked"; never the fill's candidates.
    */
  def listCandidates(sourceId: Long, roundId: Long, from: Long, to: Long, excluded: Seq[Long],
      restrictTo: Option[Seq[Long]], anyChecked: Boolean = false, unknownToo: Boolean = false)(implicit
      session: DBSession): Seq[ImageWithRating] =
    sql"""SELECT ${i.result.*}, sf.checked_info FROM round_source_file sf JOIN images i ON i.page_id = sf.page_id
          WHERE sf.source_id = $sourceId
            AND ${if (anyChecked) sqls"sf.disposition IN ('eligible', 'ineligible')"
                  else if (unknownToo) sqls"sf.disposition IN ('eligible', ${UploadWindow.Unknown.disposition})"
                  else sqls"sf.disposition = 'eligible'"}
            AND sf.page_id > $from AND sf.page_id <= $to
            AND i.deleted_at IS NULL AND ${inWindow(roundId, restrictTo, sqls"sf.page_id")}
            ${notInExcluded(excluded, sqls"sf.page_id")} ORDER BY sf.page_id"""
      .map { rs =>
        val cached = rs.stringOpt("checked_info").getOrElse(throw new IllegalStateException("checked source metadata missing"))
        val image = Json.parse(cached).as[Image](RoundSourceSnapshot.imageFormat)
        if (image.pageId != ImageJdbc(i)(rs).pageId) throw new IllegalStateException("checked source identity changed")
        ImageWithRating(image, Seq.empty)
      }.list()

  def categoryCount(categoryId: Long, excluded: Seq[Long])(implicit session: DBSession): Long =
    sql"""SELECT COUNT(*) FROM category_members cm WHERE cm.category_id = $categoryId
          ${notInExcluded(excluded, sqls"cm.page_id")}""".map(_.long(1)).single().getOrElse(0L)

  def categoryWindow(categoryId: Long, cursor: Long, size: Int, excluded: Seq[Long])(implicit
      session: DBSession
  ): Window =
    sql"""SELECT COUNT(*), MAX(page_id) FROM (
            SELECT cm.page_id FROM category_members cm WHERE cm.category_id = $categoryId AND cm.page_id > $cursor
              ${notInExcluded(excluded, sqls"cm.page_id")}
            ORDER BY cm.page_id LIMIT $size) w"""
      .map(rs => Window(rs.int(1), rs.longOpt(2).getOrElse(cursor)))
      .single()
      .getOrElse(Window.empty)

  def categoryCandidates(categoryId: Long, from: Long, to: Long, roundId: Long, excluded: Seq[Long],
      restrictTo: Option[Seq[Long]] = None)(implicit
      session: DBSession
  ): Seq[ImageWithRating] =
    sql"""SELECT ${i.result.*} FROM category_members cm JOIN images i ON i.page_id = cm.page_id
          WHERE cm.category_id = $categoryId AND cm.page_id > $from AND cm.page_id <= $to
            AND i.deleted_at IS NULL AND ${inWindow(roundId, restrictTo, sqls"cm.page_id")}
            ${notInExcluded(excluded, sqls"cm.page_id")}
          ORDER BY cm.page_id"""
      .map(rs => new ImageWithRating(ImageJdbc(i)(rs), Seq.empty))
      .list()

  /** An unfiltered previous round's file (`ri`) was given to a juror there: it has a vote. A row
    * with none (P3-1: filled and not distributed, or its votes gone) isn't one of its files for a
    * next round, as the candidates, read from the votes ([[previousCandidates]]), never have it.
    */
  private val assignedThere: SQLSyntax =
    sqls"EXISTS (SELECT 1 FROM vote pv WHERE pv.round_id = ri.round_id AND pv.page_id = ri.page_id)"

  def previousCount(prevIds: Seq[Long], votes: PrevVotes, excluded: Seq[Long])(implicit session: DBSession): Long =
    (if (unfiltered(votes))
       sql"""SELECT COUNT(DISTINCT ri.page_id) FROM round_image ri
             WHERE ri.round_id IN ($prevIds) AND ri.status = ${RoundImageJdbc.Status.In} AND $assignedThere
               ${notInExcluded(excluded, sqls"ri.page_id")}"""
     else
       sql"""SELECT COUNT(DISTINCT s.page_id) FROM vote s
             WHERE s.round_id IN ($prevIds) ${votesCond(votes)} ${notInExcluded(excluded, sqls"s.page_id")}""")
      .map(_.long(1)).single().getOrElse(0L)

  def previousWindow(prevIds: Seq[Long], votes: PrevVotes, cursor: Long, size: Int, excluded: Seq[Long])(implicit
      session: DBSession
  ): Window = {
    val pages =
      if (unfiltered(votes))
        sqls"""SELECT DISTINCT ri.page_id FROM round_image ri
               WHERE ri.round_id IN ($prevIds) AND ri.status = ${RoundImageJdbc.Status.In} AND ri.page_id > $cursor
                 AND $assignedThere ${notInExcluded(excluded, sqls"ri.page_id")}
               ORDER BY ri.page_id LIMIT $size"""
      else
        sqls"""SELECT DISTINCT s.page_id FROM vote s
               WHERE s.round_id IN ($prevIds) ${votesCond(votes)} AND s.page_id > $cursor
                 ${notInExcluded(excluded, sqls"s.page_id")}
               ORDER BY s.page_id LIMIT $size"""
    sql"SELECT COUNT(*), MAX(page_id) FROM ($pages) w"
      .map(rs => Window(rs.int(1), rs.longOpt(2).getOrElse(cursor)))
      .single()
      .getOrElse(Window.empty)
  }

  /** The window's images not yet in the round, each with its ratings in each of its previous
    * rounds as the in-memory path builds them (`byRoundMerged` per round, tagged with its round):
    * one row per file and previous round, a vote of juror 0 of that round with the round's rate
    * sum, its rows and its rated rows; the per-image filters evaluate each row in its round
    * ([[org.intracer.wmua.cmd.DistributeImages.perImageFilters]]). By page id, then round id.
    */
  def previousCandidates(prevIds: Seq[Long], votes: PrevVotes, from: Long, to: Long, roundId: Long,
      excluded: Seq[Long], restrictTo: Option[Seq[Long]] = None)(implicit session: DBSession): Seq[ImageWithRating] =
    sql"""SELECT g.page_id, g.round_id, g.rs, g.c, g.v, ${i.result.*} FROM (
              SELECT s.page_id, s.round_id, ${roundAggregates(votes)} FROM vote s
              WHERE s.round_id IN ($prevIds) ${votesCond(votes)} AND s.page_id > $from AND s.page_id <= $to
                AND ${inWindow(roundId, restrictTo, sqls"s.page_id")}
                ${notInExcluded(excluded, sqls"s.page_id")}
              GROUP BY s.page_id, s.round_id) g
            JOIN images i ON i.page_id = g.page_id
            WHERE i.deleted_at IS NULL
            ORDER BY g.page_id, g.round_id"""
      .map { rs =>
        val image = ImageJdbc(i)(rs)
        val rated = rs.int("v")
        // a rated round's rated rows are its votes, a ✗ included (ImageWithRating.ratedVotes)
        ImageWithRating(image, Seq(Vote(image.pageId, juryId = 0, roundId = rs.long("round_id"), rate = rs.int("rs"))),
          rs.int("c"), approvalsFromDb = Some(rated), votedFromDb = Option.when(votes.grades)(rated))
      }
      .list()

  /** The images of `ids` not yet in the round, by page id. */
  def imagesIn(ids: Seq[Long], roundId: Long)(implicit session: DBSession): Seq[Image] =
    if (ids.isEmpty) Nil
    else
      sql"""SELECT ${i.result.*} FROM images i
            WHERE i.page_id IN ($ids) AND i.deleted_at IS NULL AND ${notInRound(roundId, sqls"i.page_id")}
            ORDER BY i.page_id"""
        .map(rs => ImageJdbc(i)(rs))
        .list()

  /** Top-N by rating over the previous rounds, ranked in SQL (only the chosen images are
    * held), with the semantics of the in-memory [[org.intracer.wmua.cmd.SelectTopByRating]]:
    * one row per file and previous round, each scored in its round (`totalRate`: the round's
    * rate sum, below 0 as 0, over its denominator), ties broken by that sum, then by the raw sum,
    * then by page id; a file ranks by its best row that passes the filters (triage R196-1).
    * Yes/no previous rounds by `binaryOrder` instead ([[binaryRows]]). The per-image filters
    * apply before ranking: the ranked rows are filtered in order until `n` files pass, each file
    * once. Pages grow (n, 2n, 4n, ...) while filters reject rows, so a selective filter costs a
    * few queries, not one per image.
    *
    * The images already in the round count in the ranking: the round's top-N doesn't
    * grow when "Distribute new files" runs again.
    */
  def rank(
      prevIds: Seq[Long],
      votes: PrevVotes,
      // each previous round's denominator: a row is scored in its round ([[ratedRows]])
      denominators: Seq[(Long, Denominator)],
      n: Int,
      filter: Seq[ImageWithRating] => Seq[ImageWithRating],
      binaryOrder: Option[BinaryOrder],
      // the rounds whose files are left out before the ranking ([[notInExcluded]]): a top-N of the rest
      excluded: Seq[Long],
      // a re-apply's round (D17): its disqualified files take no place in the top-N
      skipDqOf: Option[Long] = None
  )(implicit session: DBSession): Seq[Long] =
    rankRows(prevIds, votes, denominators, n, filter, binaryOrder, excluded, skipDqOf).map(_.pageId)

  /** [[rank]]'s files with the row each ranks by (its key: [[RoundDistributionHandler.tieKey]]). */
  def rankRows(
      prevIds: Seq[Long],
      votes: PrevVotes,
      denominators: Seq[(Long, Denominator)],
      n: Int,
      filter: Seq[ImageWithRating] => Seq[ImageWithRating],
      binaryOrder: Option[BinaryOrder],
      excluded: Seq[Long],
      skipDqOf: Option[Long] = None
  )(implicit session: DBSession): Seq[RankRow] = {
    val picked = mutable.LinkedHashMap.empty[Long, RankRow]
    var offset = 0
    var pageSize = math.max(n, 100)
    var exhausted = n <= 0
    while (!exhausted && picked.size < n) {
      val page = binaryOrder.fold(ratedRows(prevIds, votes, denominators, pageSize, offset, excluded, skipDqOf))(
        binaryRows(prevIds, votes, _, pageSize, offset, excluded, skipDqOf))
      val ids = page.map(_.pageId).distinct
      val images = if (page.isEmpty) Map.empty[Long, Image] else
        sql"SELECT ${i.result.*} FROM images i WHERE i.page_id IN ($ids) AND i.deleted_at IS NULL"
          .map(rs => ImageJdbc(i)(rs)).list().map(img => img.pageId -> img).toMap
      val byKey = page.map(row => (row.pageId, row.roundId) -> row).toMap
      val candidates = page.flatMap(row => images.get(row.pageId).map(rating(row, votes)))
      // a file picked by a better row on an earlier page is already in
      filter(candidates).iterator.filterNot(f => picked.contains(f.pageId)).take(n - picked.size)
        .foreach(f => picked(f.pageId) = byKey((f.pageId, f.votes.head.roundId)))
      exhausted = page.size < pageSize
      offset += page.size
      pageSize *= 2
    }
    picked.values.toSeq
  }


  /** A file's rating in one previous round, from its aggregate row, as [[rank]] filters it: a vote of
    * juror 0 of that round with the round's rate sum (a rated round's, below 0 as 0; a yes/no round's
    * approvals), its rows and its rated rows (or a yes/no round's approvals and rejections).
    */
  private def rating(row: RankRow, votes: PrevVotes): Image => ImageWithRating = row.tally match {
    case Some((approvals, rejections)) => (img: Image) =>
      ImageWithRating(img, Seq(Vote(row.pageId, juryId = 0, roundId = row.roundId, rate = approvals)), row.count.toInt,
        approvalsFromDb = Some(approvals), rejectionsFromDb = Some(rejections))
    case None => (img: Image) =>
      ImageWithRating(img, Seq(Vote(row.pageId, juryId = 0, roundId = row.roundId, rate = row.rateSum.toInt)),
        row.count.toInt, approvalsFromDb = Some(row.rated.toInt), votedFromDb = Option.when(votes.grades)(row.rated.toInt))
  }

  /** A page of the previous rounds' rows by average rating ([[rank]]): one per file and previous
    * round, its page id, the round and its rate sum, rows and rated rows there. Each row is scored in
    * its round, by the round's denominator (`denominators`: its rule, or a yes/no round's jurors), as
    * the in-memory path scores it ([[ImageWithRating.sourceRound]]).
    */
  private def ratedRows(prevIds: Seq[Long], votes: PrevVotes, denominators: Seq[(Long, Denominator)], pageSize: Int,
      offset: Int, excluded: Seq[Long], skipDqOf: Option[Long])(implicit session: DBSession): Seq[RankRow] = {
    sql"""${ratedQuery(prevIds, votes, denominators, excluded, skipDqOf)}
          LIMIT $pageSize OFFSET $offset"""
      .map(rs => RankRow(rs.long(1), rs.long(2), rs.long(3), rs.long(4), rs.long(5), None))
      .list()
  }

  /** [[ratedRows]]' query, in its order, without a limit; with `numbered`, in no order but each row
    * with its place in that order (`rn`, `ROW_NUMBER() OVER` the same order), for [[rowsWithImages]].
    */
  private def ratedQuery(prevIds: Seq[Long], votes: PrevVotes, denominators: Seq[(Long, Denominator)],
      excluded: Seq[Long], skipDqOf: Option[Long], numbered: Boolean = false, rejectionTally: Boolean = false): SQLSyntax = {
    // one row's score in its round (t.round_id), by that round's denominator
    def rowScore(d: Denominator): SQLSyntax = d match {
      case Denominator.Const(n)      => sqls"IF($n = 0, 0, GREATEST(t.rs, 0) * 1e0 / $n)"
      case Denominator.PerImage      => sqls"IF(t.c = 0, 0, GREATEST(t.rs, 0) * 1e0 / t.c)"
      case Denominator.PerImageRated => sqls"IF(t.v = 0, 0, GREATEST(t.rs, 0) * 1e0 / t.v)"
    }
    require(denominators.nonEmpty, "a top-N needs previous rounds")
    val cases = denominators.map { case (id, d) => sqls"WHEN $id THEN ${rowScore(d)}" }
    val score = sqls"CASE t.round_id ${sqls.join(cases, sqls" ")} END"
    val orderBy = sqls"$score DESC, GREATEST(t.rs, 0) DESC, t.rs DESC, t.page_id ASC, t.round_id ASC"
    val (number, order) = if (numbered) (sqls", ROW_NUMBER() OVER (ORDER BY $orderBy) rn", sqls"") else (sqls"", sqls"ORDER BY $orderBy")
    val tally = if (rejectionTally) sqls", SUM(${VoteSql.rejected()}) rejections" else sqls""
    val rejectionColumn = if (rejectionTally) sqls", t.rejections" else sqls""
    sqls"""SELECT t.page_id, t.round_id, GREATEST(t.rs, 0) rate_sum, t.c, t.v $number $rejectionColumn FROM (
            SELECT s.page_id, s.round_id, ${roundAggregates(votes)} $tally FROM vote s
            WHERE s.round_id IN ($prevIds) ${votesCond(votes)} ${notInExcluded(excluded, sqls"s.page_id")}
              ${notDqIn(skipDqOf, sqls"s.page_id")}
            GROUP BY s.page_id, s.round_id) t
          $order"""
  }


  /** A page of yes/no previous rounds' rows by `order` over all of a round's votes of a file
    * (one row per file and previous round, tagged with the round), ties by page id: the same
    * rule whatever "selected by at least" is (docs/history/2026-11-01-binary-aggregate-votes.md,
    * issue 2); a file ranks by its best row (triage R196-1). `votes` keeps the rows with an
    * approval ("selected by at least" set) and those with fewer rejections in their round than
    * "exclude files rejected by at least N" (or, `Only`, those with N or more). Each row's rating
    * has its approvals as its rate, so "selected by at least" compares them.
    */
  private def binaryRows(prevIds: Seq[Long], votes: PrevVotes, order: BinaryOrder, pageSize: Int,
      offset: Int, excluded: Seq[Long], skipDqOf: Option[Long])(implicit session: DBSession): Seq[RankRow] = {
    val (grouped, orderBy) = binaryGrouped(prevIds, votes, order, excluded, skipDqOf)
    sql"""$grouped
          ORDER BY $orderBy
          LIMIT $pageSize OFFSET $offset"""
      .map(binaryRow)
      .list()
  }

  /** [[binaryRows]]' grouped query (without its order) and its order. */
  private def binaryGrouped(prevIds: Seq[Long], votes: PrevVotes, order: BinaryOrder, excluded: Seq[Long],
      skipDqOf: Option[Long], extra: SQLSyntax = sqls""): (SQLSyntax, SQLSyntax) = {
    val conditions = Option.when(votes.rated)(sqls"SUM(${VoteSql.positive()}) > 0").toSeq ++
      votes.rejectedBy.map(n => votes.rejectedMode match {
        case RejectedMode.Exclude => sqls"SUM(${VoteSql.rejected()}) < $n"
        case RejectedMode.Only    => sqls"SUM(${VoteSql.rejected()}) >= $n"
      })
    val having = if (conditions.isEmpty) sqls"" else sqls"HAVING ${sqls.joinWithAnd(conditions: _*)}"
    val orderBy = SQLSyntax.createUnsafely(
      (order.columns ++ Seq("s.page_id" -> 1, "s.round_id" -> 1))
        .map { case (column, dir) => column + (if (dir < 0) " DESC" else " ASC") }
        .mkString(", "))
    (sqls"""SELECT s.page_id, s.round_id, SUM(${VoteSql.positive()}) approvals, SUM(${VoteSql.rejected()}) rejections,
            COUNT(*) cnt $extra
          FROM vote s
          WHERE s.round_id IN ($prevIds) ${notInExcluded(excluded, sqls"s.page_id")} ${notDqIn(skipDqOf, sqls"s.page_id")}
          GROUP BY s.page_id, s.round_id $having""", orderBy)
  }

  private def binaryRow(rs: WrappedResultSet): RankRow = {
    val (approvals, rejections) = (rs.int(3), rs.int(4))
    RankRow(rs.long(1), rs.long(2), approvals.toLong, rs.long(5), approvals.toLong, Some(approvals -> rejections))
  }

  /** The columns of a file's image the per-image filters read ([[org.intracer.wmua.cmd.DistributeImages.perImageFilters]]:
    * the monument (its region), the size, width and height (megapixels), the media type and title (a
    * video), the author (conflicts of interest)); the page id is the row's (a category). Not the
    * description or URLs. A filter reading another column must be added here and in [[filterImage]].
    */
  private val ImageColumns =
    sqls"i.title, i.width, i.height, i.monument_id, i.size, i.author, i.mime, i.media_type"

  /** A row's image, from its [[ImageColumns]]. */
  private def filterImage(rs: WrappedResultSet): Image =
    Image(pageId = rs.long(1), title = rs.string("title"), width = rs.int("width"), height = rs.int("height"),
      monumentId = rs.stringOpt("monument_id"), size = rs.intOpt("size"), author = rs.stringOpt("author"),
      mime = rs.stringOpt("mime"), mediaType = rs.stringOpt("media_type"))

  /** Every row of [[ratedRows]] (or, with `order`, [[binaryRows]]), in its order, each with its image's
    * [[ImageColumns]]; a row without a (not deleted) image left out, as [[rank]] skips it. One query:
    * the grouped rows numbered by that order (`ROW_NUMBER() OVER` it: sorted while they are narrow),
    * joined to their images in no order, put in order here by their numbers (a sort of the joined, wide
    * rows by the database took several times longer).
    */
  private def rowsWithImages(prevIds: Seq[Long], votes: PrevVotes, denominators: Seq[(Long, Denominator)],
      order: Option[BinaryOrder], excluded: Seq[Long], skipDqOf: Option[Long], rejectionTally: Boolean)(implicit
      session: DBSession): Seq[(RankRow, Image)] = {
    val (numbered, row): (SQLSyntax, WrappedResultSet => RankRow) = order match {
      case None =>
        (ratedQuery(prevIds, votes, denominators, excluded, skipDqOf, numbered = true, rejectionTally = rejectionTally),
          rs => RankRow(rs.long(1), rs.long(2), rs.long(3), rs.long(4), rs.long(5), None,
            if (rejectionTally) rs.int("rejections") else 0))
      case Some(o) =>
        val (_, orderBy) = binaryGrouped(prevIds, votes, o, excluded, skipDqOf)
        (binaryGrouped(prevIds, votes, o, excluded, skipDqOf, extra = sqls", ROW_NUMBER() OVER (ORDER BY $orderBy) rn")._1,
          binaryRow)
    }
    sql"""SELECT n.*, $ImageColumns
          FROM ($numbered) n JOIN images i ON i.page_id = n.page_id AND i.deleted_at IS NULL"""
      .map(rs => (rs.long(6), row(rs), filterImage(rs)))
      .list()
      .sortBy(_._1)
      .map { case (_, r, image) => r -> image }
  }

  /** A file's aggregate row of one previous round, as the top-N reads it: its rate sum (a rated round's,
    * below 0 as 0; a yes/no round's approvals), its vote rows and its rated rows (a rated round's voted,
    * or positive, rows; a yes/no round's approvals), and a yes/no round's approvals and rejections (its
    * rows ranked by a [[BinaryOrder]], [[binaryRows]]).
    */
  final case class RankRow(pageId: Long, roundId: Long, rateSum: Long, count: Long, rated: Long,
      tally: Option[(Int, Int)], ratedRejections: Int = 0) {
    def approvals: Int = tally.fold(0)(_._1)
    def rejections: Int = tally.fold(ratedRejections)(_._2)
  }

  /** A file as the cut picker ranks it: its rating as [[rank]] filters it, and the row it ranks by. */
  final case class RankedFile(file: ImageWithRating, row: RankRow)

  /** The rows filtered at once while ranking every file ([[rankAll]]). */
  val RankBatch = 1000

  /** Every file the fill's [[rank]] would take with no limit, in its order: the same rows (one
    * aggregate query, [[ratedRows]]' or [[binaryRows]]', each row with the columns of its image the
    * per-image filters read, [[rowsWithImages]]), the same per-image filters, applied to batches of
    * [[RankBatch]] rows, a file by its best row that passes, a row without a (not deleted) image
    * skipped, as [[rank]] skips it. The first `keep` files are kept whole (the cut gallery's), their
    * images read in full. Every file is kept only as
    * `summary` of its row (the rank keys the candidate cuts are found in). So a top N of the fill takes
    * exactly the first N of this list. Also the number of files read before the per-image filters.
    */
  def rankAll[K](
      prevIds: Seq[Long],
      votes: PrevVotes,
      denominators: Seq[(Long, Denominator)],
      filter: Seq[ImageWithRating] => Seq[ImageWithRating],
      binaryOrder: Option[BinaryOrder],
      excluded: Seq[Long],
      skipDqOf: Option[Long],
      keep: Int,
      voteSelection: Option[VoteFilterChoices.Selection]
  )(summary: RankRow => K)(implicit session: DBSession): (Seq[RankedFile], IndexedSeq[K], Int, Option[VoteFilterChoices]) = {
    val readVotes = if (voteSelection.isDefined) votes.copy(rated = false, rejectedBy = None) else votes
    val rows = rowsWithImages(prevIds, readVotes, denominators, binaryOrder, excluded, skipDqOf,
      rejectionTally = voteSelection.isDefined)
    val choices = voteSelection.map(new VoteFilterChoices.Counter(_))
    val picked = mutable.HashSet.empty[Long]
    val kept = mutable.ArrayBuffer.empty[RankRow]
    val summaries = IndexedSeq.newBuilder[K]
    summaries.sizeHint(rows.size)
    rows.grouped(RankBatch).foreach { batch =>
      val byKey = batch.map { case (row, _) => (row.pageId, row.roundId) -> row }.toMap
      val candidates = batch.map { case (row, image) => rating(row, votes)(image) }
      filter(candidates).foreach { file =>
        byKey.get((file.pageId, file.votes.head.roundId)).foreach { row =>
          if (choices.forall(_.add(row)) && picked.add(file.pageId)) {
            if (kept.size < keep) kept += row
            summaries += summary(row)
          }
        }
      }
    }
    // the gallery's files whole: their images in full (title, URL), rated as the filters rated them
    val full = if (kept.isEmpty) Map.empty[Long, Image] else
      sql"SELECT ${i.result.*} FROM images i WHERE i.page_id IN (${kept.map(_.pageId)}) AND i.deleted_at IS NULL"
        .map(rs => ImageJdbc(i)(rs)).list().map(img => img.pageId -> img).toMap
    // the files read, before the filters: the cut link's check (RoundDistributionHandler.cutViewData)
    val listed = rows.iterator.collect { case (row, _) if voteSelection.forall(_.reads(row)) => row.pageId }.distinct.size
    (kept.toSeq.flatMap(row => full.get(row.pageId).map(img => RankedFile(rating(row, votes)(img), row))), summaries.result(),
      listed, choices.map(_.result()))
  }

}
