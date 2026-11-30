package controllers

import controllers.EditRound.editRoundForm
import db.scalikejdbc._
import modules.BlockingExecutionContext
import play.api.Logging
import play.api.data.Form
import play.api.i18n.Messages
import play.api.mvc.{AnyContent, ControllerComponents, EssentialAction, Request, Result}
import services.RoundService
import services.distribution.{DistributionSource, RoundDistributionHandler, RoundSourceSnapshot, SourcePreview,
  SourcePreviewService}
import services.imports.FileTitles
import services.jobs.{Job, JobJdbc, JobScheduler}

import javax.inject.Inject
import scala.util.control.NonFatal

/** The source preview of a distributed round (R2b, docs/plans/2026-11-30-round-source-preview.md):
  * its source and filters edited ([[edit]]), the preview queued ([[preview]]) as a job
  * ([[services.distribution.RoundSourcePreviewHandler]]), and its result ([[page]]). Generating a
  * preview changes no membership, setting or task.
  *
  * Decision 2 (user, 2026-11-30): no page links here until R4 can apply the change; the routes exist
  * and the specs reach them directly (the places the link goes say so).
  *
  * Authorization (§6): the form and the POST for the round's contest's admins by a real Admin row or
  * account reach and root ([[Secured.realAdminOf]], the rule of the job's poll, Cancel and Retry); an
  * organizer of the contest gets 403, anyone else the round's 404. The page for the review page's
  * [[RoundReviewController.ViewRoles]] (organizers read only, without the job's buttons) who see other jurors'
  * votes ([[services.GalleryService.othersVotesVisible]]: not a juror of the open round; its voted and unvoted
  * files are others' votes), 404 otherwise, and unless the job is a preview of this round in the round's contest. The POST carries the CSRF token and never
  * switches the session's contest; the GETs write nothing.
  */
class RoundSourcePreviewController @Inject() (
    cc: ControllerComponents,
    blocking: BlockingExecutionContext,
    contestsController: ContestController,
    roundsService: RoundService,
    previews: SourcePreviewService,
    jobs: JobScheduler
) extends Secured(cc)
    with play.api.i18n.I18nSupport
    with Logging {

  import RoundSourcePreviewController._

  /** The form: the round's File source and filters, filled as the round form fills them. */
  def edit(id: Long): EssentialAction =
    withAuthOn(blocking)(rolePermission(User.ADMIN_ROLES, derived = true)) { sessionUser => implicit request =>
      withAdminRound(sessionUser, id) { (user, round) =>
        refusal(round) match {
          case Some(key) => Conflict(views.html.errorPage(Some(user), "error.title", key))
          case None =>
            Secured.switchingContest(sessionUser, Secured.inContest(sessionUser, round.contestId))(
              RoundController.formPage(Ok(formPage(user, round, filled(round), None))))
        }
      }
    }

  /** The POST: validated as a re-apply validates (writing nothing), then the earlier failed preview
    * cancelled and the preview queued ([[SourcePreviewService.start]]); to its page. A refusal: the form
    * again, 400, logged as `form_refused`.
    */
  def preview(id: Long): EssentialAction =
    withAuthOn(blocking, Some(RoundSourceController.MaxFormBytes))(rolePermission(User.ADMIN_ROLES, derived = true)) {
      sessionUser => implicit request =>
        withAdminRound(sessionUser, id) { (user, stored) =>
          refusal(stored) match {
            case Some(key) => Conflict(views.html.errorPage(Some(user), "error.title", key))
            case None      => RoundSourceSnapshot.withParseMemo(validated(user, stored, bind(stored)))
          }
        }
    }

  /** The preview's page: its job's progress while it runs, then the counts, the settings and source
    * before and after, the rounds it affects, and the files of each category.
    */
  def page(id: Long, jobId: Long, show: String, page: Int): EssentialAction =
    withAuthOn(blocking)(rolePermission(RoundReviewController.ViewRoles, derived = true)) { sessionUser => implicit request =>
      val found = for {
        round <- Round.findById(id)
        job   <- JobJdbc.findById(jobId)
        if job.kind == SourcePreview.Kind && job.subjectId.contains(id) && job.contestId.contains(round.contestId)
      } yield (round, job)
      found match {
        case None => notFound(sessionUser)
        case Some((round, job)) =>
          val user = Secured.inContest(sessionUser, round.contestId)
          // the voted and unvoted files, and the tiles' tasks and votes, are other jurors' votes: only for a viewer
          // who sees them (CLAUDE.md "own votes": not a juror of the open round), else the same 404 as the galleries
          if (!contestPermission(RoundReviewController.ViewRoles, Some(round.contestId))(user) ||
              !services.GalleryService.othersVotesVisible(user, round)) {
            Secured.logDenial(sessionUser, request, Secured.Denial.round(round, RoundReviewController.ViewRoles))
            notFound(sessionUser)
          } else
            Secured.switchingContest(sessionUser, user)(
              Ok(views.html.round.sourcePreview(user, previewView(user, sessionUser, round, job, show, page))))
      }
    }

  // ── authorization and refusals ─────────────────────────────────────────────

  /** `f` with the round if `sessionUser` may edit its source ([[Secured.realAdminOf]]) and sees other jurors'
    * votes in it (not a juror of the open round: its preview's voted and unvoted files are others' votes, as
    * its page and the job's poll refuse them); an organizer of its contest (one who may see its review page)
    * gets 403, anyone else, such a juror and a missing round 404.
    */
  private def withAdminRound(sessionUser: User, id: Long)(f: (User, Round) => Result)(implicit
      request: Request[AnyContent]): Result =
    Round.findById(id) match {
      case None => notFound(sessionUser)
      case Some(round) =>
        val user = Secured.inContest(sessionUser, round.contestId)
        val admin = Secured.realAdminOf(sessionUser, Some(round.contestId))
        if (admin && services.GalleryService.othersVotesVisible(user, round)) f(user, round)
        else if (admin) {
          Secured.logDenial(sessionUser, request, Secured.Denial.round(round, User.ADMIN_ROLES))
          notFound(sessionUser)
        } else if (contestPermission(RoundReviewController.ViewRoles, Some(round.contestId))(user))
          onUnAuthorized(sessionUser, request, Secured.Denial.round(round, User.ADMIN_ROLES))
        else {
          Secured.logDenial(sessionUser, request, Secured.Denial.round(round, User.ADMIN_ROLES))
          notFound(sessionUser)
        }
    }

  private def notFound(user: User)(implicit request: Request[AnyContent]): Result =
    NotFound(views.html.errorPage(Some(user), "error.title", "error.not.found"))

  /** Why the round's source can't be previewed now: not distributed (in review, being created,
    * finalized, cancelled), or its contest retired. None: it can.
    */
  private def refusal(round: Round): Option[String] =
    if (!SourcePreview.editable(round)) Some(NotDistributedKey)
    else if (ContestJuryJdbc.findById(round.contestId).exists(_.retired)) Some(RetiredKey)
    else None

  // ── the form ───────────────────────────────────────────────────────────────

  /** The round's form, filled as the round form fills it (its recorded source, or the one its settings
    * establish; a list's text).
    */
  private def filled(round: Round): Form[EditRound] = {
    val jurors = User.findRoundJurors(round.getId).flatMap(_.id)
    val saved = RoundSourceSnapshot.inputOf(round.getId)
    // a saved list too long to post back (R6a): kept on the server, its box empty with a note
    RoundController.withSavedList(editRoundForm.fill(EditRound(round.copy(topImages = round.topImages.filter(_ > 0)),
      jurors, None, sourceMode = SourcePreview.currentMode(round), sourceFileList = saved)), saved)
  }

  /** The stored round's form data, overlaid by the posted source and filter fields (§2): only those are
    * taken from the request; a field the page did not post (a disabled one) is none.
    */
  private def bind(stored: Round)(implicit request: Request[AnyContent]): Form[EditRound] = {
    val asPosted = editRoundForm.bindFromRequest().data.filter { case (k, _) => isFilterKey(k) }
    val kept = asPosted.get(RoundController.SourceListKeptField).contains("true")
    // lines typed into the kept list's box (read only there; this page has no file field to replace it, review
    // F40, F41): refused, the saved list kept
    val typedOverKept = kept && asPosted.get("sourceFileList").exists(_.trim.nonEmpty)
    // the kept saved list (R6a: too long for the form): the round's current version's, read here
    val posted = if (kept)
      RoundSourceSnapshot.inputOf(stored.getId).fold(asPosted)(saved => asPosted.updated("sourceFileList", saved))
    else asPosted - RoundController.SourceListKeptField
    val bound = editRoundForm.bind(filled(stored).data.filterNot { case (k, _) => isFilterKey(k) } ++ posted)
    if (typedOverKept) bound.withError("sourceFileList", RoundController.KeptTypedHereKey) else bound
  }

  private def formPage(user: User, round: Round, form: Form[EditRound], cutPicker: Option[services.CutPicker])(implicit
      request: Request[AnyContent]): play.twirl.api.Html = {
    val rounds = Round.findByContest(round.contestId)
    val placed = RoundFormErrors.placed(form)
    views.html.round.sourceEdit(user, round, placed, rounds, contestsController.regions(round.contestId),
      RoundController.specialNominations(round.contestId), cutPicker,
      ContestJuryJdbc.findById(round.contestId).map(ImageJdbc.countByContest),
      hiddenFields(filled(round)))
  }

  /** The form again with `key`, 400, logged as `form_refused`. */
  private def refused(user: User, stored: Round, form: Form[EditRound], key: String, args: Any*)(implicit
      request: Request[AnyContent]): Result =
    refusedForm(user, stored, form.withGlobalError(key, args: _*), None)

  private def refusedForm(user: User, stored: Round, form: Form[EditRound], cutPicker: Option[services.CutPicker])(implicit
      request: Request[AnyContent]): Result =
    RoundController.formPage(FormRefusal.badRequest(FormId, user, Some(stored.contestId), stored.id,
      RoundFormErrors.placed(form))(formPage(user, stored, form, cutPicker)))

  /** The checks of a re-apply (RoundController's `reapplyFilters` and RoundService's), in its order, then
    * the queueing.
    */
  private def validated(user: User, stored: Round, bound: Form[EditRound])(implicit request: Request[AnyContent]): Result =
    bound.value match {
      case None => refusedForm(user, stored, bound, None)
      case Some(edit) =>
        // the round's own upload-date rule (V121): its form shows it read only, so the cut is ranked by it
        val posted = edit.round.copy(uploadWindow = stored.uploadWindow)
        val roundId = stored.getId
        lazy val listNotChosen = !edit.sourceMode.contains("list") && edit.sourceFileList.exists { list =>
          list.trim.nonEmpty && !RoundSourceSnapshot.inputOf(roundId).exists(RoundSourceSnapshot.sameLines(_, list))
        }
        val unreadable = FileTitles.unreadable(edit.fileList.getOrElse(""))
        val previous = if (posted.previousIds.isEmpty) Nil else Round.findByIds(stored.contestId, posted.previousIds)
        // a list (R2b PR 2): its text, written as the preview's proposed version (V120) with its job
        val list = edit.sourceFileList.filter(_ => edit.sourceMode.contains("list"))
        edit.sourceMode match {
          case None => refused(user, stored, bound, RoundService.SourceRefusedKey)
          case _ if listNotChosen => refused(user, stored, bound, RoundController.ListNotChosenKey)
          case _ if unreadable.nonEmpty =>
            refused(user, stored, bound, "files.list.unreadable", unreadable.size, unreadable.take(5).mkString(" · "))
          case _ if !EditRound.rejectedByHasSource(posted.copy(id = None), previous) =>
            refused(user, stored, bound, EditRound.RejectedByNoSource)
          case Some(mode) =>
            try {
              // a top N inside a tie refused, its picker shown; ranked without the round's disqualified
              // files, as a re-apply ranks (D17)
              // never refused for files with no recorded upload time (V121): the preview writes nothing, and its
              // page says how many it left out; an apply (R4) looks them up first
              val (cutRound, _) = RoundController.checkCut(roundsService, posted, Some(roundId), preview = true)
              val canonical = RoundService.withFilters(stored, cutRound).withFixedCategories.withCanonicalCategoryRule
              val prevRounds = RoundDistributionHandler.previousRounds(canonical)
              if (canonical.previousIds.exists(_ >= roundId))
                refused(user, stored, bound, RoundService.PreviousSelfKey, stored.number.toString)
              else {
                val configured = canonical.withExplicitTopOrder(prevRounds.exists(_.isBinary))
                if (!RoundService.validSource(Some(mode), list, configured, user.id))
                  refused(user, stored, bound, RoundService.SourceRefusedKey)
                else {
                  // the rounds it leaves out, checked as a re-apply's queueing checks them
                  RoundDistributionHandler.excludedRounds(configured)
                  previews.start(configured, mode, user.id, list) match {
                    case SourcePreviewService.Started(job) => Redirect(routes.RoundSourcePreviewController.page(roundId, job.id))
                    // one queued or running: shown instead
                    case SourcePreviewService.Running(job) => Redirect(routes.RoundSourcePreviewController.page(roundId, job.id))
                    case SourcePreviewService.Busy(_) => refused(user, stored, bound, BusyKey, stored.number)
                    case SourcePreviewService.NotEditable => refused(user, stored, bound, NotDistributedKey)
                  }
                }
              }
            } catch {
              case RoundController.TopNRefused(picker, msg) =>
                refusedForm(user, stored, bound.withError("topImages", msg.key, msg.args: _*), Some(picker))
              case _: RoundDistributionHandler.CategoryFilesUnavailable =>
                refused(user, stored, bound, RoundController.CommonsUnavailableKey)
              case refusedRounds: RoundDistributionHandler.ExcludeRoundsRefused =>
                logger.warn(s"Round $roundId: source preview refused: ${refusedRounds.text}")
                refused(user, stored, bound, refusedRounds.refusal.key, refusedRounds.refusal.args: _*)
              case NonFatal(e) =>
                RoundController.refusal(e) match {
                  // a requirement of the settings (previous rounds of another contest, or of several ratings): a
                  // key and the reference of the logged line, never the requirement's text (secure-coding §12)
                  case Some(text) =>
                    val reference = Secured.newReference()
                    logger.warn(s"Round $roundId: source preview refused ref=$reference: $text")
                    refused(user, stored, bound, FailedKey, reference)
                  case None =>
                    val reference = Secured.newReference()
                    logger.error(s"Round $roundId: could not start a source preview ref=$reference", e)
                    refused(user, stored, bound, FailedReferenceKey, reference)
                }
            }
        }
    }

  // ── the page ───────────────────────────────────────────────────────────────

  private def previewView(user: User, sessionUser: User, round: Round, job: Job, show: String, page: Int)(implicit
      messages: Messages): PreviewView = {
    val st = SourcePreview.stateOf(job)
    val rounds = Round.findByContest(round.contestId)
    val proposed = SourcePreview.proposedOf(job, round)
    val tab = SourcePreview.Category.Tabs.find(_ == show).getOrElse(SourcePreview.Category.Tabs.head)
    val listed = st.diff.ids(tab)
    val pager = Pager(math.max(1, math.min(page, math.max(1, (listed.size + SourcePreview.PageSize - 1) / SourcePreview.PageSize))),
      listed.size, SourcePreview.PageSize)
    val ids = if (job.isDone) listed.slice(pager.offset, pager.offset + SourcePreview.PageSize) else Nil
    val removals = SourcePreview.Category.Removals.contains(tab)
    val base = SourcePreview.baseOf(job)
    val current = RoundSourceSnapshot.summariesFor(Seq(round)).get(round.getId)
    // a list's proposed version (V120), while it is kept: its counts and a link to its lines
    val proposedList = RoundSourceSnapshot.proposedOf(job.id).flatMap(RoundSourceSnapshot.summaryOf)
    PreviewView(
      round = round,
      job = job,
      jobTitle = jobs.title(job),
      mayManage = Secured.realAdminOf(sessionUser, Some(round.contestId)),
      state = st,
      stale = if (job.isDone) SourcePreview.staleness(job, round) else Nil,
      settings = RoundChanges.diff(Some(RoundChanges.values(round, Nil)), RoundChanges.values(proposed, Nil))
        .filter { case (field, _, _) => SettingsShown.contains(field) }
        .map { case (field, from, to) =>
          (views.RoundChangeText.label(field), views.RoundChangeText.value(field, from), views.RoundChangeText.value(field, to))
        },
      sourceBefore = current.filter(s => s.id == base.flatMap(_.sourceVersion))
        .getOrElse(RoundSourceSnapshot.Summary(None, base.flatMap(_.sourceMode))),
      sourceAfter = proposedList.getOrElse(RoundSourceSnapshot.Summary(None, SourcePreview.sourceModeOf(job))),
      proposedList = proposedList,
      takingFiles = services.RoundLineage.links(round, rounds).next.filter(user.canViewOrgInfo),
      excluding = services.RoundLineage.excluders(round, rounds)
        .filterNot(services.RoundLineage.cancelled).filter(_.deletedAt.isEmpty).filter(user.canViewOrgInfo),
      tab = tab,
      pager = pager,
      files = { val found = ImageJdbc.findByPageIds(ids); ids.flatMap(found.get) },
      // every juror's tasks and votes of a file: the page is only for a viewer who sees other jurors' votes (page)
      tasks = if (removals) VoteJdbc.taskCounts(round.getId, ids) else Map.empty,
      addedHow = if (removals) RoundImageJdbc.addedHowOf(round.getId, ids) else Map.empty
    )
  }
}

object RoundSourcePreviewController {

  /** The form's id in `form_refused` lines. */
  val FormId = "round_source"

  /** The round form's fields of the File source and the filters: the only ones the POST takes from the request. */
  val FilterKeys: Set[String] = Set("previousRound", "minJurors", "minAvgRate", "source", "excludeCategory",
    "categoryCombine", "categoryClause", "regions", "minSize", "minMpx", "monumentIds", "topImages", "specialNomination",
    "mediaType", "topBinaryOrder", "rejectedBy", "rejectedMode", "rejectionFilter", "excludeRounds", "sourceMode",
    "sourceFileList", "sourceControlsShown", RoundController.SourceListKeptField)

  def isFilterKey(key: String): Boolean = FilterKeys.exists(f => key == f || key.startsWith(f + "["))

  /** The stored round's other fields, as the page carries them hidden: the cut list (RoundController.cutList)
    * binds the whole round form.
    */
  def hiddenFields(form: Form[EditRound]): Seq[(String, String)] =
    form.data.toSeq.filterNot { case (k, _) => isFilterKey(k) }.sortBy(_._1)

  /** The settings the page's diff shows: those that choose the files ([[RoundService.withFilters]]'), and
    * "Leave out conflicts of interest".
    */
  val SettingsShown: Set[String] = Set("previous", "prevSelectedBy", "prevRejectedBy", "prevRejectedMode", "prevMinAvgRate",
    "topImages", "topBinaryOrder", "category", "excludeCategory", "categoryClause", "regions", "monuments", "minImageSize",
    "minMpx", "mediaType", "specialNomination", "excludeRounds", "excludeCoi")

  val NotDistributedKey = "round.source.preview.not.distributed"
  val RetiredKey = "round.source.preview.retired"
  val BusyKey = "round.source.preview.busy"
  val FailedKey = "round.source.preview.failed"
  val FailedReferenceKey = "round.source.preview.failed.reference"
}

/** The preview page's figures ([[RoundSourcePreviewController.page]]).
  *
  * @param mayManage the viewer may poll, cancel and retry the job (organizers see its state only)
  * @param stale     the "out of date" reasons, message keys ([[SourcePreview.staleness]])
  * @param settings  the settings changed: label, before, after
  * @param proposedList a list preview's proposed version (V120) while it is kept: its counts, and its lines on
  *                     [[RoundSourceController.browse]]
  * @param tasks     a removal tab's files: (open tasks, cast votes)
  * @param addedHow  a removal tab's files: how each was added (older rows marked)
  */
final case class PreviewView(
    round: Round,
    job: Job,
    jobTitle: String,
    mayManage: Boolean,
    state: SourcePreview.State,
    stale: Seq[String],
    settings: Seq[(String, String, String)],
    sourceBefore: RoundSourceSnapshot.Summary,
    sourceAfter: RoundSourceSnapshot.Summary,
    proposedList: Option[RoundSourceSnapshot.Summary],
    takingFiles: Seq[Round],
    excluding: Seq[Round],
    tab: String,
    pager: Pager,
    files: Seq[org.intracer.wmua.Image],
    tasks: Map[Long, (Int, Int)],
    addedHow: Map[Long, String]
)
