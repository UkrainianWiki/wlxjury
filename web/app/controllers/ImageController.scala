package controllers

import db.scalikejdbc.{ContestJuryJdbc, ImageJdbc, Round, TxRunner, User}
import modules.BlockingExecutionContext
import play.api.Configuration
import play.api.Logger
import play.api.data.Forms._
import play.api.data.{Form, FormError}
import play.api.i18n.I18nSupport
import play.api.i18n.Messages
import play.api.libs.json.Json
import play.api.mvc.{AnyContent, ControllerComponents, EssentialAction, Request, RequestHeader, Result}
import services.diagnostics.ContestHealth
import services.diagnostics.ContestIdentity
import services.imports.WikiTitle
import services.imports.{CommonsSource, FileTitles, ImportSource, NameProbe, SourceName}
import services.jobs.Job
import services.{ImageService, LocalImageCacheService, ThumbSwitchService}
import ua.org.wikimedia.wlx.jury.{ContestJury, ThumbSizes}

import java.time.LocalDate
import javax.inject.Inject
import scala.concurrent.ExecutionContext
import scala.concurrent.duration._
import scala.util.{Failure, Success, Try}

class ImageController @Inject() (
    commonsSource: CommonsSource,
    cc: ControllerComponents,
    imageService: ImageService,
    localImageCacheService: LocalImageCacheService,
    blocking: BlockingExecutionContext,
    config: Configuration,
    tx: TxRunner,
    thumbSwitch: ThumbSwitchService
)(implicit ec: ExecutionContext)
    extends SecuredController(cc)
    with I18nSupport {

  /** The time both requests of a source name's check may take together (DG11). */
  private val sourceCheckTimeout: FiniteDuration =
    config.getOptional[FiniteDuration]("diagnostics.sourceCheckTimeout").getOrElse(5.seconds)

  /** Shows contest images view
    */
  def images(contestId: Long): EssentialAction =
    withAuth(contestPermission(User.ADMIN_ROLES, Some(contestId), derived = true)) { user => implicit request =>
      withContest(user, contestId) { contest =>
        val sourceImageNum = getNumberOfImages(contest)
        // the contest's stored files, whether a job is on it and its latest import jobs, in one read (after the source's
        // count on Commons)
        val (dbImagesNum, busy, jobs, thumbs) = pageReads(contest)

        val filledForm =
          importImagesForm.fill((contest.images.getOrElse(""), "", ""))
        Ok(
          views.html
            .contest_images(filledForm, contest, user, sourceImageNum, dbImagesNum, jobs,
              identityWarning = ContestHealth.sourceWarning(contest, contest.images.getOrElse("")),
              busy = busy, thumbs = thumbs)
        )
      }
    }

  /** The typed import source's warning (support diagnostics plan, DG10), asked by the files page's
    * script as the admin types: the same check as the health page's H1 ([[ContestHealth.sourceWarning]]),
    * before anything is queued; a warning only, never a refusal. `{"warning": text}` or
    * `{"warning": null}`; no Commons call.
    */
  def sourceIdentity(contestId: Long, source: String): EssentialAction =
    withAuthJson(contestPermission(User.ADMIN_ROLES, Some(contestId), derived = true)) { user => implicit request =>
      ContestJuryJdbc.findById(contestId).fold[Result](Secured.jsonError(NOT_FOUND, "not_found", Some(user))) {
        contest =>
          val warning = ContestHealth.sourceWarning(contest, source.take(ImageController.MaxSourceLength))
            .map(check => ImageController.identityWarningText(contest, check)(messagesApi.preferred(request)))
          Ok(Json.obj("warning" -> warning)).withHeaders(CACHE_CONTROL -> "no-store")
      }
    }

  /** `f` of the contest, or the error page if there is none (root may ask for any id). */
  private def withContest(user: User, contestId: Long)(f: ContestJury => Result)(implicit
      request: RequestHeader
  ): Result =
    ContestJuryJdbc.findById(contestId).fold[Result](
      NotFound(views.html.errorPage(Some(user), "error.title", "error.contest.not.found"))
    )(f)

  /** The files page's reads, in one read: the contest's stored files, whether a job is on it ([[ImageService.busy]]),
    * its latest import jobs, each with what it does, and its thumbnails' scheme with its latest switch
    * ([[ThumbSwitchService.status]]).
    */
  private def pageReads(contest: ContestJury)(
      implicit messages: Messages): (Long, ImageService.Busy, Seq[(Job, String)], ThumbSwitchService.Status) =
    tx.read { implicit s =>
      (ImageJdbc.countByContest(contest), imageService.busy(contest),
        imageService.latestJobs(contest.getId).map(j => j -> imageService.title(j)), thumbSwitch.status(contest.getId))
    }

  /** The number of files in the contest's source, if it is a category. */
  def getNumberOfImages(contest: ContestJury): Long =
    contest.images.flatMap(commonsSource.categoryFileCount).getOrElse(0L)

  /** Starts an import ("Import files") or the monuments' update ("Update monuments") from the
    * form's source, or "Import files" from its pasted list.
    *
    * A source name without a namespace prefix ([[SourceName]]) is checked on Commons first, for
    * both actions, before any job is queued (support diagnostics plan, DG11): the page or the
    * category `Category:<name>`, whichever exists; when both do, the form shows the choice with
    * both file counts, the category chosen; when neither does, it says so. When Commons can't be
    * reached within `diagnostics.sourceCheckTimeout` it says so too, keeping the name, and queues
    * nothing: the import needs Commons anyway (the maintainer's decision of 2026-11-18), so the
    * admin tries again later or adds `Category:` themselves. A prefixed source and a pasted list
    * are read as before, without a check. On the blocking pool: the check waits for Commons.
    *
    * While a job holds what a button starts ([[ImageService.busy]]) the page shows that button
    * disabled with its reason; a send all the same (a second tab, a page left open) is refused
    * here as before, with what is running, and starts nothing.
    *
    * A send whose `action` is neither button's (`import.files`, `update.monuments`), or that has none, is
    * refused with `import.action.unknown` before anything is checked or queued ([[ImageController.UnknownAction]]),
    * the sent value never shown.
    */
  def importImages(contestId: Long): EssentialAction =
    withAuthOn(blocking)(contestPermission(User.ADMIN_ROLES, Some(contestId), derived = true)) {
      user => implicit request =>
        withContest(user, contestId) { contest =>
          // the typed source's identity warning (DG10): shown again with the form, never a refusal
          def page(form: Form[(String, String, String)], check: Option[ImageController.SourceCheck] = None) = {
            val (stored, busy, jobs, thumbs) = pageReads(contest)
            views.html.contest_images(form, contest, user, 0, stored, jobs,
              check, form("source").value.flatMap(ContestHealth.sourceWarning(contest, _)), busy = busy,
              thumbs = thumbs)
          }
          importImagesForm
            .bindFromRequest()
            .fold(
              formWithErrors => BadRequest(page(formWithErrors)),
              { case (source, list, action) =>
                // lines of the list that name no file are shown, not dropped
                val unreadable = if (action == "import.files") FileTitles.unreadable(list) else Nil
                val filled = importImagesForm.fill((source, list, action))
                if (unreadable.nonEmpty)
                  BadRequest(page(
                    filled.withGlobalError("files.list.unreadable", unreadable.size, unreadable.take(5).mkString(" · "))))
                else
                  checkedSource(contest, source, list, action) match {
                    case ImageController.Checked(checked) => startImport(contest, checked, list, action, user)
                    case ImageController.NoSuchName(name) =>
                      BadRequest(page(filled.withGlobalError("import.source.check.neither", name)))
                    // a forged choice: refused by its key, the sent value never shown
                    case ImageController.UnknownChoice(_) =>
                      BadRequest(page(filled.withGlobalError("import.source.check.choice")))
                    // a forged action: refused by its key, the sent value never shown
                    case ImageController.UnknownAction =>
                      BadRequest(page(filled.withGlobalError("import.action.unknown")))
                    // a question for the admin: which one, or send again (not a 503, which the
                    // proxy's maintenance page and monitoring read as the app's own outage)
                    case check: ImageController.SourceCheck => Ok(page(filled, Some(check)))
                  }
              }
            )
        }
    }

  /** The source an import or update starts from ([[importImages]], DG11): [[ImageController.sourceOutcome]] of
    * the form's fields and its choice, Commons asked within `diagnostics.sourceCheckTimeout`; a failed check
    * logged with the name quoted, never Commons' text.
    */
  private def checkedSource(contest: ContestJury, source: String, list: String, action: String)(implicit
      request: Request[AnyContent]): ImageController.SourceOutcome = {
    val (sourceAs, sourceFor) = sourceChoiceForm.bindFromRequest().value.getOrElse((None, None))
    ImageController.sourceOutcome(source, list, action, sourceAs, sourceFor) { (name, countPageFiles) =>
      val found = Try(commonsSource.probeName(name, sourceCheckTimeout, countPageFiles))
      found.failed.foreach { e =>
        // the name is the admin's, quoted; the exception's text is Commons', not logged
        ImageController.logger.warn(s"import_source_check_failed contestId=${contest.getId} " +
          s"source=${Secured.logValue(name)} error=${e.getClass.getSimpleName}")
      }
      found
    }
  }

  /** Queues the import or the update, as the form's action says, from `source`. */
  private def startImport(contest: ContestJury, source: String, list: String, action: String, user: User)(implicit
      request: RequestHeader): Result = {
    // the import runs in the background: the files page shows its progress
    val (jobs, listCopy) =
      if (action == "import.files") {
        val (job, copy) = imageService.importFilesWithList(contest, source, list, user.id)
        (Seq(job), copy)
      } else if (action == "update.monuments")
        (imageService.updateMonuments(contest, source, user.id), ImageService.ListCopy.Own)
      // another action never comes here: refused before ([[ImageController.UnknownAction]])
      else (Nil, ImageService.ListCopy.Own)
    // the source's identity warning (DG10) with the queued job: also for a send without the script
    val warning = Option.when(list.trim.isEmpty || action == "update.monuments")(source)
      .flatMap(s => ContestHealth.sourceWarning(contest, s.take(ImageController.MaxSourceLength)))
      .map(ImageController.identityWarningText(contest, _)(messagesApi.preferred(request)))
    val back = Redirect(routes.ImageController.images(contest.getId))
    jobs.collect { case Left(running) => running } match {
      case Nil =>
        // the old list was blank-titled or another contest's too: not copied, as the import decided
        val notCopied =
          Option.when(listCopy == ImageService.ListCopy.NotCopied)(ImageController.ListNotCopiedFlash -> "1")
        val pairs = (warning.map(ImageController.SourceWarningFlash -> _) ++ notCopied).toSeq
        if (pairs.isEmpty) back else back.flashing(pairs: _*)
      case running =>
        back.flashing("error" ->
          running.map { j =>
            val messages = messagesApi.preferred(request)
            messages("import.already.running", imageService.title(j)(messages))
          }.mkString(" "))
    }
  }

  /** Starts downloading the contest's images to the local cache. The form posted by script
    * (async-form.js) gets 204 and the page polls the status in place; posted without script, back
    * to the files page at its cache section ([[ImageController.ImageCacheSection]]).
    */
  def startImageCache(contestId: Long): EssentialAction =
    withAuthForm(contestPermission(User.ADMIN_ROLES, Some(contestId), derived = true)) { _ => implicit request =>
      localImageCacheService.startDownload(contestId)
      if (Secured.isScriptRequest(request)) NoContent
      else Redirect(routes.ImageController.images(contestId).url + "#" + ImageController.ImageCacheSection)
    }

  /** "Switch to standard sizes", asked from the files page's cache section: what it costs
    * ([[ThumbSwitchService.cost]]) and its button. A contest already standard, or switching, goes back to that
    * section, where its state is. On the blocking pool: it counts every file of the contest against the cache.
    */
  def thumbSwitch(contestId: Long): EssentialAction =
    withAuthOn(blocking)(contestPermission(User.ADMIN_ROLES, Some(contestId), derived = true)) {
      user => implicit request =>
        withContest(user, contestId) { contest =>
          val (status, cost) = tx.read { implicit s =>
            val status = thumbSwitch.status(contestId)
            (status,
              if (status.sizes == ThumbSizes.Legacy && status.running.isEmpty) thumbSwitch.cost(contest) else None)
          }
          if (status.sizes != ThumbSizes.Legacy || status.running.nonEmpty)
            Redirect(ImageController.cacheSection(contestId))
          else Ok(views.html.thumbSwitch(user, contest, cost, localImageCacheService.downloadsPerSecond))
        }
    }

  /** Queues the contest's switch to the standard sizes ([[services.ThumbSwitchHandler]]), and goes back to the files
    * page's cache section, where its progress is: refused, saying so, for a contest already standard or switching.
    */
  def startThumbSwitch(contestId: Long): EssentialAction =
    withAuthForm(contestPermission(User.ADMIN_ROLES, Some(contestId), derived = true)) { user => implicit request =>
      withContest(user, contestId) { _ =>
        val back = Redirect(ImageController.cacheSection(contestId))
        thumbSwitch.start(contestId, user.getId) match {
          case Right(_)  => back
          case Left(why) =>
            back.flashing(ImageController.ThumbsRefusedFlash -> Messages(ThumbSwitchService.messageKey(why)))
        }
      }
    }

  /** Switches the contest's thumbnails back to the legacy sizes ([[ThumbSwitchService.switchBack]]), and goes back to
    * the files page's cache section: refused, saying so, for a contest already legacy or switching.
    */
  def switchThumbsBack(contestId: Long): EssentialAction =
    withAuthForm(contestPermission(User.ADMIN_ROLES, Some(contestId), derived = true)) { user => implicit request =>
      withContest(user, contestId) { _ =>
        val back = Redirect(ImageController.cacheSection(contestId))
        thumbSwitch.switchBack(contestId, user.getId) match {
          case Right(_)  => back.flashing(ImageController.ThumbsLegacyFlash -> "1")
          case Left(why) =>
            back.flashing(ImageController.ThumbsRefusedFlash -> Messages(ThumbSwitchService.messageKey(why)))
        }
      }
    }

  def imageCacheStatus(contestId: Long): EssentialAction =
    withAuthJson(contestPermission(User.ADMIN_ROLES, Some(contestId), derived = true)) { _ => _ =>
      Ok(Json.toJson(localImageCacheService.progress(contestId)))
    }

  /** The permission is the contest's, so the round must be one of its: never another's. */
  private def inContest(contestId: Long, roundId: Long): Boolean =
    Round.findById(roundId).exists(_.contestId == contestId)

  /** [[startImageCache]] for a round's images, from its round form. */
  def startRoundImageCache(id: Long, rid: Long): EssentialAction =
    withAuthForm(contestPermission(User.ADMIN_ROLES, Some(id), derived = true)) { user => implicit request =>
      val script = Secured.isScriptRequest(request)
      if (!inContest(id, rid))
        if (script) Secured.jsonError(NOT_FOUND, "round_not_found", Some(user))
        else NotFound(views.html.errorPage(Some(user), "error.title", "error.round.not.found"))
      else {
        localImageCacheService.startDownloadForRound(id, rid)
        if (script) NoContent
        // back to the round's File rules with the Rounds page's filter (the form action's query, round flow plan D3),
        // at the cache's section; File rules takes no origin
        else Redirect(RoundOrigin.filterOf(request).addTo(routes.RoundController.rules(rid).url) + "#" +
          ImageController.RoundImageCacheSection)
      }
    }

  def roundImageCacheStatus(id: Long, rid: Long): EssentialAction =
    withAuthJson(contestPermission(User.ADMIN_ROLES, Some(id), derived = true)) { user => implicit request =>
      if (!inContest(id, rid)) Secured.jsonError(NOT_FOUND, "round_not_found", Some(user))
      else Ok(Json.toJson(localImageCacheService.progressForRound(rid)))
    }

  /** The contest's eligible upload period and timezone (V121, round editing parity R3a), set on its files
    * page by those who set its files source: its admins and root (derived: series admins where they
    * administer it). Both days or neither (none), the first not after the last, each from
    * [[ua.org.wikimedia.wlx.jury.UploadWindow.MinDay]] to `MaxDay`; the timezone an IANA region id. A round keeps
    * the window it saved: the change applies to new rounds and to a re-apply in review. Back to the page's
    * section with a notice; a refusal shows the page again with the values and the errors at their fields.
    */
  def saveUploadPeriod(contestId: Long): EssentialAction =
    withAuthOn(blocking)(contestPermission(User.ADMIN_ROLES, Some(contestId), derived = true)) {
      user => implicit request =>
        withContest(user, contestId) { contest =>
          val bound = ImageController.uploadPeriodForm.bindFromRequest()
          ImageController.checkedPeriod(bound) match {
            case Left(refused) =>
              val (stored, busy, jobs, thumbs) = pageReads(contest)
              BadRequest(views.html.contest_images(importImagesForm.fill((contest.images.getOrElse(""), "", "")),
                contest, user, 0, stored, jobs, periodForm = Some(refused), busy = busy, thumbs = thumbs))
            case Right((first, last, zone)) =>
              val changed = tx.autoCommit(implicit s => ContestJuryJdbc.setUploadPeriod(contestId, first, last, zone))
              // ids only, never a name (secure coding §13)
              if (changed)
                ImageController.periodLogger.info(s"contest_upload_period contestId=$contestId by=${user.getId} " +
                  s"period=${first.fold("none")(f => s"$f..${last.get}")} zone=$zone")
              Redirect(routes.ImageController.images(contestId).url + "#" + ImageController.UploadPeriodSection)
                // with no days the contest has no upload period: only its timezone is saved, and the note says so (the
                // maintainer, 2026-12-02: "the upload period is saved" read as if a period were set)
                .flashing(ImageController.UploadPeriodFlash ->
                  (if (!changed) "unchanged" else if (first.isEmpty) "saved.none" else "saved"))
          }
        }
    }

  val importImagesForm = Form(
    tuple(
      "source" -> WikiTitle.mapping,
      "list" -> text,
      // none sent: refused as an action the form doesn't offer (UnknownAction), by its message
      "action" -> default(text, "")
    )
  )

  /** The answer to a source name's check (DG11): how to read the name (`sourceAs`: page or
    * category), and the name it was given for (`sourceFor`), so that an edited name is checked
    * again.
    */
  private val sourceChoiceForm = Form(
    tuple(
      "sourceAs" -> optional(text),
      "sourceFor" -> optional(text)
    )
  )
}

object ImageController {

  /** The id of the files page's "Upload period" heading (V121): where its form comes back to. */
  val UploadPeriodSection = "upload-period"

  /** The flash key of the upload period's notice: `saved` or `unchanged`. */
  val UploadPeriodFlash = "uploadPeriod"

  /** The upload period's form (V121): two days as an `<input type="date">` posts them, and the timezone. */
  val uploadPeriodForm: Form[(Option[String], Option[String], String)] = Form(
    tuple(
      "uploadFirstDay" -> optional(text(maxLength = 10)),
      "uploadLastDay" -> optional(text(maxLength = 10)),
      "timezone" -> text(maxLength = 64)
    )
  )

  /** The contest's upload period form filled with its stored values. */
  def periodFormOf(contest: ContestJury): Form[(Option[String], Option[String], String)] =
    uploadPeriodForm.fill(
      (contest.uploadFirstDay.map(_.toString), contest.uploadLastDay.map(_.toString), contest.timezone))

  val PeriodDaysBothKey = "contest.upload.days.both"
  val PeriodDayInvalidKey = "contest.upload.day.invalid"
  val PeriodDaysOrderKey = "contest.upload.days.order"
  val PeriodZoneInvalidKey = "contest.upload.timezone.invalid"

  /** The posted period checked: its days (both or none) and its timezone; else the form with its errors. */
  def checkedPeriod(
      bound: Form[(Option[String], Option[String], String)]): Either[Form[(Option[String], Option[String], String)],
    (Option[LocalDate], Option[LocalDate], String)] = {
    import ua.org.wikimedia.wlx.jury.UploadWindow
    bound.value match {
      case None                                  => Left(bound)
      case Some((firstText, lastText, zoneText)) =>
        val first = firstText.map(_.trim).filter(_.nonEmpty)
        val last = lastText.map(_.trim).filter(_.nonEmpty)
        val range = Seq(UploadWindow.MinDay.toString, UploadWindow.MaxDay.toString)
        val zone = UploadWindow.zoneOf(zoneText)
        val dayErrors: Seq[FormError] = (first, last) match {
          case (None, None)       => Nil
          case (Some(_), None)    => Seq(FormError("uploadLastDay", PeriodDaysBothKey))
          case (None, Some(_))    => Seq(FormError("uploadFirstDay", PeriodDaysBothKey))
          case (Some(f), Some(l)) =>
            val bad = Seq("uploadFirstDay" -> f, "uploadLastDay" -> l).collect {
              case (field, t) if UploadWindow.day(t).isEmpty => FormError(field, PeriodDayInvalidKey, range)
            }
            if (bad.nonEmpty) bad
            else if (UploadWindow.day(f).get.isAfter(UploadWindow.day(l).get))
              Seq(FormError("uploadLastDay", PeriodDaysOrderKey))
            else Nil
        }
        val errors = dayErrors ++ zone.fold(Seq(FormError("timezone", PeriodZoneInvalidKey)))(_ => Nil)
        if (errors.nonEmpty) Left(errors.foldLeft(bound)(_.withError(_)))
        else Right((first.flatMap(UploadWindow.day), last.flatMap(UploadWindow.day), zone.get.getId))
    }
  }

  /** The id of the files page's "Local image cache" heading: where the form posted without script
    * comes back to ([[ImageController.startImageCache]]).
    */
  val ImageCacheSection = "image-cache"

  /** The files page at its cache section ([[ImageCacheSection]]). */
  def cacheSection(contestId: Long): String = routes.ImageController.images(contestId).url + "#" + ImageCacheSection

  /** The id of the round form's "Local image cache" heading ([[ImageController.startRoundImageCache]]). */
  val RoundImageCacheSection: String = RoundRulesPage.anchor(RoundRulesPage.Cache)

  /** The flash key of the identity warning shown with a queued import (DG10). */
  val SourceWarningFlash = "sourceWarning"

  /** The flash key of the notice that an import left the contest's previous list of files behind
    * ([[services.ImageService.ListCopy.NotCopied]]).
    */
  val ListNotCopiedFlash = "listNotCopied"

  /** The flash key of the notice that the contest's thumbnails are back at the legacy sizes, shown in the cache
    * section ([[switchThumbsBack]]).
    */
  val ThumbsLegacyFlash = "thumbsLegacy"

  /** The flash key of the reason a switch of the contest's thumbnails, to the standard sizes or back, was refused,
    * shown in the cache section ([[startThumbSwitch]], [[switchThumbsBack]]).
    */
  val ThumbsRefusedFlash = "thumbsRefused"

  /** The longest source the identity check reads (a Commons title is at most 255 bytes). */
  val MaxSourceLength = 512

  /** The form's identity warning (DG10): the contest and what the source names, both escaped where
    * shown (Twirl, the script's textContent).
    */
  def identityWarningText(contest: ContestJury, check: ContestIdentity.SourceCheck)(implicit
      messages: Messages): String =
    messages("import.source.identity.warn", ContestIdentity.describe(contest),
      check.identity.describe)

  /** A source name's failed check (WARN): the name quoted, never Commons' text. */
  private val logger = Logger("services.imports.SourceName")

  /** A contest's upload period changed (V121): who and what, by ids and dates only. */
  private[controllers] val periodLogger = Logger("contests.uploadPeriod")

  /** The form's `sourceAs` values, the both-exist choice's only: read the prefix-less name as
    * the page, or as its category.
    */
  val AsPage = "page"
  val AsCategory = "category"

  /** The source an import or update starts from ([[ImageController.importImages]], DG11): the typed one as
    * it is, unless it is a name without a namespace prefix that the action reads (any update; an import
    * without a pasted list), which `probe` asks Commons about (the trimmed name, and whether to count the
    * page's files: not once a choice is made, as the counts aren't shown again) on every send. The form's
    * choice (`sourceAs` for `sourceFor`, the same name) counts only when Commons still has both: a forged or
    * stale one never picks something that isn't there, and never skips the check. A choice for the name that is
    * neither [[AsPage]] nor [[AsCategory]] (a forged send: the form offers only those) is refused before Commons
    * is asked ([[UnknownChoice]]), as it would otherwise skip counting the page's files and show the choice
    * without them. A failed probe: Commons couldn't be reached ([[Unreachable]]). An `action` that is neither
    * `import.files` nor `update.monuments` (a forged send: the form's buttons send only those) is refused
    * first, Commons not asked ([[UnknownAction]]), as it would otherwise start nothing and say nothing.
    */
  def sourceOutcome(source: String, list: String, action: String, sourceAs: Option[String],
      sourceFor: Option[String])(probe: (String, Boolean) => Try[NameProbe]): SourceOutcome = {
    val name = source.trim
    val readsSource = action == "update.monuments" || (action == "import.files" && ImportSource.titles(list).isEmpty)
    if (action != "import.files" && action != "update.monuments") UnknownAction
    else if (!readsSource || !SourceName.prefixless(name)) Checked(source)
    else {
      val chosen = sourceAs.filter(_ => sourceFor.map(_.trim).contains(name))
      if (chosen.exists(c => c != AsPage && c != AsCategory)) UnknownChoice(name)
      else probe(name, chosen.isEmpty) match {
        case Failure(_)     => Unreachable(name)
        case Success(found) =>
          (found.page, found.category) match {
            case (true, false)                               => Checked(source)
            case (false, true)                               => Checked(SourceName.category(name))
            case (true, true) if chosen.contains(AsPage)     => Checked(source)
            case (true, true) if chosen.contains(AsCategory) => Checked(SourceName.category(name))
            case (true, true)                                =>
              BothExist(name, found.categoryFiles, found.pageFiles.getOrElse(0), found.pageFilesCapped)
            case (false, false) => NoSuchName(name)
          }
      }
    }
  }

  /** The outcome of a source name's check ([[ImageController.importImages]], DG11). */
  sealed trait SourceOutcome

  /** The source to import from. */
  final case class Checked(source: String) extends SourceOutcome

  /** Neither a page nor a category of that name on Commons: refused. */
  final case class NoSuchName(name: String) extends SourceOutcome

  /** A choice of page or category that the form doesn't offer, sent for the name: refused, Commons not asked. */
  final case class UnknownChoice(name: String) extends SourceOutcome

  /** An action that the form doesn't offer (neither of its buttons, or none): refused, Commons not asked. */
  case object UnknownAction extends SourceOutcome

  /** What the files page shows with the form for a name it couldn't take as it is. */
  sealed trait SourceCheck extends SourceOutcome {
    def name: String
  }

  /** Both a page and a category of that name: the admin chooses, the category preselected
    * (the maintainer's refinement of DG11, 2026-11-18: a page may exist by coincidence, or the
    * admin may have pasted the wrong name). `pageFiles`: the files the page shows, at most
    * [[services.imports.NameProbe.PageFilesCap]] (`pageFilesCapped`: more).
    */
  final case class BothExist(name: String, categoryFiles: Long, pageFiles: Int, pageFilesCapped: Boolean)
      extends SourceCheck {
    def pageFilesText: String = if (pageFilesCapped) s"$pageFiles+" else pageFiles.toString
  }

  /** Commons couldn't be reached or timed out: nothing guessed, nothing queued; the admin tries
    * again later or adds `Category:` themselves.
    */
  final case class Unreachable(name: String) extends SourceCheck
}
