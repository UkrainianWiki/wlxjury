package services

import db.scalikejdbc.{CategoryJdbc, CategoryLinkJdbc, ContestJuryJdbc, ImageJdbc, RegionCountCache, TxRunner}
import play.api.Logging
import play.api.i18n.Messages
import scalikejdbc.DBSession
import services.imports.ImageImportHandler.Mode
import services.imports.{ImageImportHandler, ImportParams, ImportSource, MonumentListImportHandler}
import services.jobs.{Job, JobJdbc, JobScheduler}
import services.regions.ContestKind
import ua.org.wikimedia.wlx.jury.{ContestJury, Image}
import views.JobTitleText

import java.sql.SQLIntegrityConstraintViolationException
import javax.inject.Inject
import scala.util.control.NoStackTrace

/** Imports a contest's files from Commons, and updates their monument ids and the
  * monument lists: as background jobs ([[ImageImportHandler]],
  * [[MonumentListImportHandler]]), started here.
  */
class ImageService @Inject() (
    jobs: JobScheduler,
    imageImport: ImageImportHandler,
    monumentLists: MonumentListImportHandler,
    tx: TxRunner
) extends Logging {

  /** Starts adding to the contest's files those of `source` (a category, a template or a
    * page), which becomes the contest's source; or, with a pasted `titles` list, the listed
    * files instead, and the contest's source stays as it was.
    *
    * Imports only add: the contest's files are those of all its imports, in a category of
    * its own ([[ImageService.ownCategory]]), so its rounds all choose from one set of files.
    * Another contest with the same source, or a list, never adds to it.
    * @return the new job (Right), or the contest's import that is running already (Left)
    */
  def importFiles(contest: ContestJury, source: String, titles: String, createdBy: Option[Long] = None)
      : Either[Job, Job] =
    importFilesWithList(contest, source, titles, createdBy)._1

  /** [[importFiles]], and what became of the contest's previous list of files, as decided in the
    * import's transaction ([[ImageService.ListCopy]]): the files page says when it was not copied.
    */
  def importFilesWithList(contest: ContestJury, source: String, titles: String,
      createdBy: Option[Long] = None): (Either[Job, Job], ImageService.ListCopy) = {
    val listed = ImportSource.titles(titles)
    var list: ImageService.ListCopy = ImageService.ListCopy.Own
    val started = start { implicit session =>
      val categoryId = ImageService.ownCategoryId(contest.getId)
      val params =
        ImportParams(contest.getId, Mode.Import, source, Some(categoryId), listed,
          ContestKind.monumentIdTemplate(contest))
      val job = jobs.enqueue(imageImport.newJob(params, createdBy))
      if (job.isRight) {
        val current = ContestJuryJdbc.findById(contest.getId)
        // A contest that has none yet starts its own with the files it has: those of its
        // previous category, unless that is blank-titled or another contest's too (its files
        // are not all this contest's; CategoryLinkJdbc.mayCopyFrom): then its own list starts
        // empty, and holds what this import adds.
        current.flatMap(_.categoryId).filter(_ != categoryId).foreach { from =>
          if (CategoryLinkJdbc.copyIgnore(from, categoryId, contest.getId))
            list = ImageService.ListCopy.Copied(categoryId)
          else {
            list = ImageService.ListCopy.NotCopied
            logger.warn(s"import_list_not_copied contestId=${contest.getId} fromCategoryId=$from")
          }
        }
        val images = if (listed.isEmpty) Some(source) else current.flatMap(_.images)
        ContestJuryJdbc.setImagesSource(contest.getId, images)
        ImageService.setOwnCategory(contest.getId, categoryId)
      }
      job
    }
    list match { // its files changed, now committed
      case ImageService.ListCopy.Copied(to) => RegionCountCache.invalidateCategory(to)
      case _                                =>
    }
    (started, if (started.isRight) list else ImageService.ListCopy.Own)
  }

  /** Starts, for a contest with a monument id template (its own or its campaign's,
    * [[ContestKind.monumentIdTemplate]]), setting the monument ids of the
    * source's files from their text and, for a Ukrainian contest, updating its monument
    * lists: two jobs, independent of each other (a file's monument id is the id in its
    * text; the galleries look the monument up by it).
    *
    * Both or neither: when either's key is held already (an import of the contest, of either
    * mode; an update of the same monument lists, also another contest's), neither is queued, so
    * the page never says "already running" while it started the other half. Both are queued in
    * one transaction, and the unique active key decides ([[JobScheduler.enqueue]]): a refused
    * one rolls the transaction back, so the half that was inserted goes, whenever the other's key
    * was taken (a duplicate key fails its statement only, so the second insert still answers).
    * @return the new jobs (Right), or every job that is running already (Left) with nothing
    *         started; none without a monument id template
    */
  def updateMonuments(contest: ContestJury, source: String, createdBy: Option[Long] = None): Seq[Either[Job, Job]] =
    ContestKind.monumentIdTemplate(contest).toSeq.flatMap { template =>
      val params = ImportParams(contest.getId, Mode.MonumentIds, source, monumentIdTemplate = Some(template))
      val created: Seq[Either[Job, Job]] =
        try tx.localTx { implicit session =>
            val queued = (monumentLists.newJob(contest, createdBy).toSeq :+ imageImport.newJob(params, createdBy))
              .map(jobs.enqueue)
            val running = queued.collect { case Left(job) => job }
            if (running.nonEmpty) throw new ImageService.AlreadyRunning(running)
            queued
          }
        catch {
          case refused: ImageService.AlreadyRunning => refused.running.map(Left(_))
        }
      created.foreach(_.foreach(j => jobs.started(j.id)))
      created
    }

  /** The queued or running jobs that hold what the files page's buttons start, by their dedupe keys
    * (not [[latestJobs]]: an update of the same monument lists may be another contest's).
    */
  def busy(contest: ContestJury)(implicit session: DBSession): ImageService.Busy =
    ImageService.Busy(
      files = JobJdbc.activeByDedupeKey(ImageImportHandler.dedupeKey(contest.getId)),
      lists = MonumentListImportHandler.dedupeKeyOf(contest).flatMap(JobJdbc.activeByDedupeKey(_))
    )

  /** The contest's latest job of each import kind, the newest first; read in the caller's read. */
  def latestJobs(contestId: Long)(implicit session: DBSession): Seq[Job] =
    Seq(ImageImportHandler.Kind, MonumentListImportHandler.Kind)
      .flatMap(kind => JobJdbc.latestBySubjects(kind, ImageImportHandler.SubjectType, Seq(contestId)).get(contestId))
      .sortBy(-_.id)

  /** What the job does, for messages, e.g. "Importing files from Category:…". */
  def title(job: Job)(implicit messages: Messages): String = JobTitleText(jobs.title(job))

  /** Creates the job in a transaction, and starts it once that has committed. */
  private def start(create: DBSession => Either[Job, Job]): Either[Job, Job] = {
    val job = tx.localTx(create)
    job.foreach(j => jobs.started(j.id))
    job
  }
}

object ImageService {

  /** [[ImageService.updateMonuments]] found these jobs running: thrown inside its transaction to
    * roll back what it had queued, and caught around it.
    */
  private final class AlreadyRunning(val running: Seq[Job]) extends RuntimeException
      with NoStackTrace

  /** What holds the files page's buttons ([[ImageService.busy]]): `files`, the contest's import
    * (of either mode: adding files, or setting their monument ids), which holds "Import files" and
    * "Update monuments"; `lists`, the update of its monument lists (this contest's or another's
    * with the same lists), which holds "Update monuments".
    */
  final case class Busy(files: Option[Job] = None, lists: Option[Job] = None) {
    def importFiles: Seq[Job] = files.toSeq
    def updateMonuments: Seq[Job] = files.toSeq ++ lists
  }

  /** What an import did with the contest's previous list of files ([[ImageService.importFilesWithList]]). */
  sealed trait ListCopy

  object ListCopy {

    /** Nothing to copy: the contest had its own list, or none (or no import was started). */
    case object Own extends ListCopy

    /** Copied into its own category `to`. */
    final case class Copied(to: Long) extends ListCopy

    /** Not copied: the previous category was blank-titled or also another contest's
      * (CategoryLinkJdbc.mayCopyFrom); its own list holds only what it imports from then on.
      */
    case object NotCopied extends ListCopy
  }

  /** The title of the contest's own category: the files of all its imports, its only category
    * (security.data.CategoryOwnershipGuardSpec). A `#` can't be in a page title, so no Commons source
    * (whose category is by its title) has it.
    */
  def ownCategory(contestId: Long): String = s"#contest $contestId"

  /** The id of the contest's own category, added if it has none yet (the one call that adds a contest's
    * category: security.data.CategoryOwnershipGuardSpec).
    */
  private def ownCategoryId(contestId: Long, attempts: Int = 2)(implicit session: DBSession): Long =
    try CategoryJdbc.findOrInsert(ImageService.ownCategory(contestId))
    catch {
      // two transactions adding it at once (two rounds' fills linking files, R6a; an import): the second's
      // insert waits for the first and fails on the unique title; the row is there now, read again
      case _: SQLIntegrityConstraintViolationException if attempts > 1 => ownCategoryId(contestId, attempts - 1)
    }

  /** Makes the contest's own category `categoryId` its list of files (the one call that sets it). */
  private def setOwnCategory(contestId: Long, categoryId: Long)(implicit session: DBSession): Unit =
    ContestJuryJdbc.setCategory(contestId, categoryId)

  /** What [[linkToContest]] did: the contest's category and the files it newly linked; or, refused, nothing. */
  sealed trait ContestLink
  object ContestLink {

    /** Linked `linked` files into its own category `categoryId`; `switched`: the contest's files were switched to that
      * category first, its previous category's (`copiedFrom`, its title, None for a contest that had none) `copied`
      * files copied into it (the workflow review's Q9: "the contest now uses its own file list").
      */
    final case class Linked(categoryId: Long, linked: Int, switched: Boolean, copiedFrom: Option[String] = None,
        copied: Long = 0L) extends ContestLink

    /** Not linked: the contest's files are a category it may not make its own (blank-titled or another
      * contest's too, [[CategoryLinkJdbc.mayCopyFrom]]): switching would drop its other files.
      */
    case object Shared extends ContestLink
  }

  /** Links the files `pageIds` (each with an `images` row) into contest `contestId`'s files, as an import
    * links the files it writes (R6a, the maintainer's decision of 2026-11-30: a round's "Also add these
    * files to the contest's files"): into its own category ([[ownCategory]]); a contest with none yet is
    * switched to its own first, as an import switches it ([[ImageService.importFilesWithList]]: the files
    * of its previous category copied), unless that copy is refused ([[ContestLink.Shared]]: the contest
    * would lose its other files, so nothing is linked). In the caller's transaction: a round's fill step,
    * after the round and the files and before the round's `vote` and `round_image` rows; here `category` (its
    * own, added if missing), `category_members` (the copy), the contest's row, `category_members` (the links)
    * (db practices §7.1). The caller invalidates the region and country counts of the category after commit
    * ([[RegionCountCache.invalidateCategory]]). Unlike an import, the files' country categories are not added
    * (an import reads them from Commons with the files; these come from a round's lookup without them), so a
    * linked file joins the contest's country counts and filters only once an import of the contest reads it.
    */
  def linkToContest(contestId: Long, pageIds: Seq[Long])(implicit session: DBSession): ContestLink =
    if (pageIds.isEmpty) ContestLink.Linked(0L, 0, switched = false)
    else {
      val current = ContestJuryJdbc.findById(contestId).flatMap(_.categoryId)
      val isOwn = current.exists(id => CategoryJdbc.titleOf(id).contains(ImageService.ownCategory(contestId)))
      // a category it may not take as its own: nothing written (not even its own category's row)
      if (!isOwn && current.exists(from => !CategoryLinkJdbc.mayCopyFrom(from, contestId))) ContestLink.Shared
      else {
        val own = if (isOwn) current.get else ownCategoryId(contestId)
        val switch = !current.contains(own)
        // the files of its previous category (all now in its own, whether linked there before or not)
        val copied = current.filter(_ => switch).map(from =>
          CategoryJdbc.titleOf(from) ->
            (if (CategoryLinkJdbc.copyIgnore(from, own, contestId)) CategoryLinkJdbc.memberCount(from) else 0L))
        // two rounds' searches linking at once (their `link` steps, each under its own round's lock) may both read the
        // previous category and both switch: the second's copy and update find the first's done (INSERT IGNORE, the same
        // own category), so the contest ends the same; both report the switch, an accepted duplicate in the change log
        // (the workflow review of #275)
        if (switch) setOwnCategory(contestId, own)
        // the links this transaction added, as its inserts count them (another fill's concurrent links not)
        ContestLink.Linked(own, CategoryLinkJdbc.linkCounted(own, pageIds), switch, copied.flatMap(_._1),
          copied.fold(0L)(_._2))
      }
    }

  /** What linking files into contest `contestId`'s files would do now ([[linkToContest]]'s cases, read only), for the
    * confirmation the round form and a source edit's apply page ask before "Also add these files to the contest's
    * files" is turned on (the workflow review's Q9).
    */
  sealed trait LinkPlan
  object LinkPlan {

    /** The contest has its own file list: the files join it. */
    case object Own extends LinkPlan

    /** The contest's files switch to its own file list first: `from`'s (its category's title; None: it has none)
      * `files` copied into it.
      */
    final case class Switch(from: Option[String], files: Long) extends LinkPlan

    /** Refused: its files are a category another contest uses too (or blank-titled); nothing would be added. */
    case object Shared extends LinkPlan
  }

  def linkPlan(contestId: Long)(implicit session: DBSession): LinkPlan = {
    val current = ContestJuryJdbc.findById(contestId).flatMap(_.categoryId)
    val title = current.flatMap(CategoryJdbc.titleOf)
    if (title.contains(ImageService.ownCategory(contestId))) LinkPlan.Own
    else current match {
      case None                                                         => LinkPlan.Switch(None, 0L)
      case Some(from) if !CategoryLinkJdbc.mayCopyFrom(from, contestId) => LinkPlan.Shared
      case Some(from) => LinkPlan.Switch(title, CategoryLinkJdbc.memberCount(from))
    }
  }

  /** The fetched images that are stored already but changed: those
    * [[db.scalikejdbc.ImageJdbc.update]] has something to write for. Compared on the fields
    * it writes ([[ImageJdbc.fileInfo]], the monument id, the description and the author).
    */
  /** A fetched file as an import stores it over the stored one: as Commons has it now, but,
    * fetched without its page text, with the stored description and author; and with the
    * stored monument id unless the contest reads monument ids (`monumentIds`) from the text,
    * which came.
    */
  def withStoredText(fetched: Image, stored: Image, text: Boolean, monumentIds: Boolean): Image =
    fetched.copy(
      monumentId = if (monumentIds && text) fetched.monumentId else stored.monumentId,
      description = if (text) fetched.description else stored.description,
      author = if (text) fetched.author else stored.author
    )

  def changedImages(fetched: Seq[Image], existing: Seq[Image]): Seq[Image] = {
    def stored(i: Image) = ImageJdbc.fileInfo(i) ++
      Seq("monumentId" -> i.monumentId, "description" -> i.description, "author" -> i.author)
    val existingById = existing.map(i => i.pageId -> stored(i)).toMap
    fetched.filter(i => existingById.get(i.pageId).exists(_ != stored(i)))
  }
}
