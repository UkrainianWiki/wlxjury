package controllers

import controllers.EditRound.editRoundForm
import db.scalikejdbc._
import modules.BlockingExecutionContext
import play.api.Logging
import play.api.data.Form
import play.api.data.Forms.{optional, single, text}
import play.api.i18n.I18nSupport
import play.api.i18n.Messages
import play.api.mvc.{AnyContent, ControllerComponents, EssentialAction, Request, RequestHeader, Result}
import scalikejdbc.DBSession
import services.distribution.{
  DistributionSource,
  RoundDistributionHandler,
  RoundJobGate,
  RoundMembershipHandler,
  RoundMembershipService,
  RoundSourceSnapshot,
  SourcePreview,
  SourcePreviewService
}
import services.imports.FileTitles
import services.jobs.{Job, JobJdbc, JobScheduler, JobStatus}
import services.{CutPicker, RoundLineage}
import services.{GalleryService, ImageService, RoundService}
import ua.org.wikimedia.wlx.jury.Image
import views.{JobTitleText, RoundChangeText, RoundLabel, UploadDates}

import java.time.Instant
import javax.inject.Inject
import scala.util.control.NonFatal

/** The source preview of a distributed round (R2b, docs/plans/2026-11-30-round-source-preview.md):
  * its source and filters edited in File rules' Which files (its own form since task B5 of
  * docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md: the source edit page is retired,
  * `RetiredRoundPages.sourceEdit`), the preview queued ([[preview]]) as a job
  * ([[services.distribution.RoundSourcePreviewHandler]]), and its result ([[page]]). Generating a
  * preview changes no membership, setting or task.
  *
  * Decision 2 (user, 2026-11-30): linked once R4 can apply the change (A2, [[applyChange]]): File rules' Which files is
  * the way in, the round's tab (Matching files' own "Edit source and filters…" went with design D's step 6, D2); the
  * review page's "latest change of source and filters" line links a preview, read only for its organizers.
  *
  * Authorization (§6): the POST for the round's contest's admins by a real Admin row or
  * account reach and root ([[Secured.realAdminOf]], the rule of the job's poll, Cancel and Retry); an
  * organizer of the contest gets 403, anyone else the round's 404. An admin or root who judges the open round edits
  * its source as one who does not (the maintainer's decision of 2026-12-10: its voted and unvoted files are voting
  * activity, not how anyone voted). The page for the review page's [[RoundReviewController.ViewRoles]] (organizers
  * read only, without the job's buttons) who may open it ([[mayOpenPreview]]: who edits the source, or sees other
  * jurors' votes in the round, so not an organizer who judges the open round), 404 otherwise, and unless the job is a
  * preview of this round in the round's contest. The POST carries the CSRF token and never
  * switches the session's contest; the GETs write nothing.
  */
class RoundSourcePreviewController @Inject() (
    cc: ControllerComponents,
    blocking: BlockingExecutionContext,
    contestsController: ContestController,
    roundsService: RoundService,
    previews: SourcePreviewService,
    memberships: RoundMembershipService,
    jobs: JobScheduler,
    formFiles: FormFileParser,
    rounds: RoundController,
    tx: TxRunner
) extends SecuredController(cc)
    with I18nSupport
    with Logging {

  import RoundSourcePreviewController._

  /** The POST: validated as a re-apply validates (writing nothing), then the earlier failed preview
    * cancelled and the preview queued ([[SourcePreviewService.start]]); to its page. A refusal: File rules
    * again, its Which files with what was posted and the errors (RoundController.filesRefused), 400, logged as
    * `form_refused`; so is a preview of the round queued or running by another account
    * ([[OtherRunningKey]]), while the viewer's own is shown instead. Multipart, as the round form's save (the
    * maintainer's decision of 2026-12-02): a File list's CSV file read by the same parser, limits and refusals
    * ([[FormFileParser]], [[RoundController.withUploadedList]]: the round's own saved list only), its rows the
    * proposed list; "Also add these files to the contest's files" and its "Yes, add them" (V123, Q9: required to
    * turn it on, unless the contest's files are a shared category) carried with the preview ([[toContestPosted]]).
    * "Preview again" posts here too; for a list preview it names the preview ([[AgainPreviewField]]: its lines are read here, never posted back), and a refusal
    * shows that preview's page again with its message and its "Preview again" ([[Again]]), not the form, which
    * couldn't carry a long list back; [[AgainReplacedKey]] when a newer preview replaced its list.
    */
  def preview(id: Long): EssentialAction =
    withAuthOn(blocking,
      parser = Some(formFiles(RoundSourceController.MaxFormBytes, onUnAuthenticated,
        RoundController.uploadedFields)))(
      rolePermission(User.ADMIN_ROLES, derived = true)) {
      sessionUser => posted =>
        // a form only, as the round form's save (RoundController.notAForm)
        if (!FormFileParser.isForm(posted)) RoundController.notAForm(sessionUser, posted)(messagesApi.preferred(posted))
        else
          // the request as posted for the round's checks; the list's request (`listed`) for the rest
          withAdminRound(sessionUser, id) { (user, stored) =>
            // an uploaded CSV file (R6a): its rows as the list box's text, or its refusal at the list; the saved list
            // of this round only. Without a file, the request as posted ([[bind]] keeps a kept saved list)
            val (listed, csvRefused) =
              if (!posted.body.asFormUrlEncoded.exists(d =>
                  d.contains(RoundController.UploadedListKey) ||
                    d.contains(RoundController.UploadedRefusalKey))) (posted, None)
              else RoundController.withUploadedList(posted,
                rid =>
                  Option.when(rid == stored.getId)(rid).flatMap(RoundSourceSnapshot.inputOf(_)))
            implicit val request: Request[AnyContent] = listed
            // the "Preview again" preview's number, taken before the read (the round form's constraints, which
            // binding it would run, read on connections of their own)
            val againId = againPreviewId
            // the action's read: why the round can't be previewed, the "Preview again" preview, its proposed list
            // version and its apply, the round's source mode and its jurors (the form's, filled as stored)
            val read = tx.read { implicit s =>
              refusal(stored).toLeft {
                val againJob = againPreviewOf(stored, againId)
                val againVersion = againJob.flatMap(j => RoundSourceSnapshot.proposedOf(j.id))
                val applied = againJob.filter(_ => againVersion.isEmpty).flatMap(j =>
                  JobJdbc.latestOfSubjectForPreview(RoundMembershipHandler.Kind,
                    RoundDistributionHandler.SubjectType, stored.getId, j.id)).exists(
                  RoundMembershipHandler.stateOf(_).committed
                )
                (againJob, againVersion, applied, SourcePreview.currentMode(stored),
                  User.findRoundJurors(stored.getId).flatMap(_.id))
              }
            }
            read match {
              case Left(key) =>
                Conflict(views.html.errorPage(Some(user), "error.title", key))
              case Right((againJob, againVersion, applied, currentMode, jurors)) =>
                implicit val again: Again = Again(sessionUser, againJob)
                again.job match {
                  // its list gone: promoted by an apply of it that saved its change (the round's source now), or
                  // replaced by a newer preview (also after an apply of it that ended out of date, which saved nothing)
                  case Some(_) if againVersion.isEmpty =>
                    refused(user, stored, editRoundForm, if (applied) AgainAppliedKey else AgainReplacedKey)
                  case _ =>
                    val bound = bind(stored, againVersion, currentMode, jurors)
                    csvRefused match {
                      case Some(r) =>
                        refusedForm(user, stored, bound.withError("sourceFileList", r.key, r.args: _*), None)
                      case None => RoundSourceSnapshot.withParseMemo(validated(user, stored, bound))
                    }
                }
            }
          }(posted)
    }

  /** The preview's page: its job's progress while it runs, then the counts, the settings and source
    * before and after, the rounds it affects, and the files of each category; to those who may apply it
    * ([[mayEditSource]]), the apply form (R4 A2) while it is done and current, else "Preview again"; once applied,
    * the apply's job and its result.
    */
  def page(id: Long, jobId: Long, show: String, page: Int): EssentialAction =
    withAuthOn(blocking)(rolePermission(RoundReviewController.ViewRoles, derived = true)) {
      sessionUser => implicit request =>
        withPreview(sessionUser, id, jobId) { (user, round, job) =>
          Secured.switchingContest(sessionUser, user)(
            Ok(views.html.round.sourcePreview(user,
              previewView(user, sessionUser, round, job, show, page, ApplyForm.empty, request))))
        }
    }

  /** The apply (R4 A2, docs/plans/2026-11-30-round-membership-apply.md §2): the preview `jobId`'s change applied to
    * round `id` by a `round_membership` job ([[RoundMembershipService.applySourceEdit]], which checks every refusal
    * again under the round's lock), then to the preview's page, which shows the job and its result. For those who
    * may edit the round's source ([[withAdminRound]]: an organizer 403, a juror of the open round and anyone else
    * 404); the job must be a preview of the round in its contest (404). Fields: `voted` (`keep` or `disqualify`,
    * required when the preview has voted removals) and `reason` (1 to 255 characters, trimmed; the change log's
    * comment, never logged). The round's "Also add these files to the contest's files" (V123) is the preview's
    * ([[SourcePreview.toContestOf]], chosen on the edit page with its "Yes, add them"): a File list or Commons
    * category takes the carried value, kept as the round has it for a preview without one (an older page or job);
    * another source turns it off. Carried on without "Yes, add them" for a round that has it off now (it was on when
    * previewed) is refused (Q9), unless the contest's files are a shared category. A refusal: the page again with its message,
    * 400 for a field, 409 otherwise, logged as `form_refused` with its key only; nothing written. A POST with the CSRF
    * token; no contest switch.
    */
  def applyChange(id: Long, jobId: Long): EssentialAction =
    withAuthOn(blocking)(rolePermission(User.ADMIN_ROLES, derived = true)) { sessionUser => implicit request =>
      withAdminRound(sessionUser, id) { (user, round) =>
        // the action's read: the job, if it is a preview of the round, then its proposed list version and whether
        // "Also add" lacks its "Yes, add them" (the contest's files' link plan read only when that could matter)
        tx.read { implicit s =>
          JobJdbc.findById(jobId).filter(job => isPreviewOf(job, round)).map(job =>
            (job, RoundSourceSnapshot.proposedOf(job.id), applyToContestUnconfirmed(job, round)))
        } match {
          case None                                      => notFound(sessionUser)
          case Some((job, proposedVersion, unconfirmed)) =>
            val form = request.body.asFormUrlEncoded.getOrElse(Map.empty)
            def field(name: String) = form.get(name).flatMap(_.headOption)
            val posted = ApplyForm(voted = field("voted").filter(_.nonEmpty), reason = field("reason").getOrElse(""))
            val alsoToContest = applyAlsoToContest(job)
            val votedRemovals = SourcePreview.stateOf(job).diff.votedRemovals
            val reason = posted.reason.trim
            val fieldRefusal =
              if (reason.isEmpty || reason.length > RoundMembershipHandler.ReasonMaxLength)
                Some(RoundMembershipHandler.ReasonKey -> "reason")
              else if (posted.voted.exists(v => !RoundMembershipHandler.Voted.All.contains(v)) ||
                  (votedRemovals > 0 && posted.voted.isEmpty))
                Some(RoundMembershipHandler.VotedChoiceKey -> "voted")
              else None
            fieldRefusal match {
              // nothing to apply: the preview changes neither the source, the filters, the "Also add" setting nor a
              // file (the maintainer, 2026-12-02: an empty change could still be applied); refused before any field
              case _ if changesNothing(job, round, proposedVersion) =>
                applyRefused(user, sessionUser, round, job,
                  posted.refused(RoundSourcePreviewController.NothingKey, Nil, None),
                  Conflict)
              case Some((key, name)) =>
                applyRefused(user, sessionUser, round, job, posted.refused(key, Nil, Some(name)), BadRequest)
              case None if unconfirmed =>
                applyRefused(user, sessionUser, round, job,
                  posted.refused(RoundController.ToContestConfirmKey, Nil, None),
                  Conflict)
              case None =>
                memberships.applySourceEdit(user, round.getId, job.id, posted.voted, reason, alsoToContest) match {
                  case RoundMembershipService.Started(_) =>
                    Redirect(
                      RoundOrigin.back(request).addTo(routes.RoundSourcePreviewController.page(round.getId, job.id).url))
                  case RoundMembershipService.Refused(key, args) =>
                    val fieldOf =
                      Map(RoundMembershipHandler.ReasonKey -> "reason", RoundMembershipHandler.VotedChoiceKey -> "voted")
                    applyRefused(user, sessionUser, round, job, posted.refused(key, args, fieldOf.get(key)),
                      if (fieldOf.contains(key)) BadRequest else Conflict)
                }
            }
        }
      }
    }

  /** A done preview that changes nothing: the same source (no new list version: `proposedVersion`, the preview's
    * [[RoundSourceSnapshot.proposedOf]]), no shown setting changed, the same
    * "Also add these files to the contest's files", and no file added, removed (voted or not) or left out as a conflict
    * of interest; the files only reported (deleted, disqualified, upload time not checked, exceptions) change nothing.
    */
  private def changesNothing(job: Job, round: Round, proposedVersion: Option[Long]): Boolean = job.isDone && {
    val st = SourcePreview.stateOf(job)
    val proposed = SourcePreview.proposedOf(job, round)
    val base = SourcePreview.baseRoundOf(job, round).getOrElse(round)
    val settingsSame = RoundChanges.diff(Some(RoundChanges.values(base, Nil)), RoundChanges.values(proposed, Nil))
      .forall { case (field, _, _) => !SettingsShown.contains(field) }
    // the same source; a round from before sources were recorded matches the proposed one (its files and filters
    // decide, below); a new list version is a change
    val baseMode = SourcePreview.baseOf(job).flatMap(_.sourceMode)
    val sourceSame = (baseMode.isEmpty || baseMode == SourcePreview.sourceModeOf(job)) && proposedVersion.isEmpty
    val before = SourcePreview.baseToContestOf(job).getOrElse(round.alsoToContest)
    val after = if (toContestOffered(job)) SourcePreview.toContestOf(job).fold(before)(_.on) else false
    val filesSame = RoundSourcePreviewController.FileChanges.forall(c => st.diff.count(c) == 0)
    settingsSame && sourceSame && before == after && filesSame
  }

  // ── authorization and refusals ─────────────────────────────────────────────

  /** `f` with the round and its preview job if `sessionUser` may see the preview page: the review page's
    * [[RoundReviewController.ViewRoles]] in the round's contest and [[mayOpenPreview]], else the same 404 as the
    * galleries; 404 unless the job is a preview of the round in its contest.
    */
  private def withPreview(sessionUser: User, id: Long, jobId: Long)(f: (User, Round, Job) => Result)(implicit
      request: Request[AnyContent]): Result = {
    val found = tx.read { implicit s =>
      for {
        round <- Round.findById(id)
        job <- JobJdbc.findById(jobId)
        if isPreviewOf(job, round)
      } yield (round, job)
    }
    found match {
      case None               => notFound(sessionUser)
      case Some((round, job)) =>
        val user = Secured.inContest(sessionUser, round.contestId)
        if (!contestPermission(RoundReviewController.ViewRoles, Some(round.contestId))(user) || !mayOpenPreview(
            sessionUser, round)) {
          Secured.logDenial(sessionUser, request, Secured.Denial.round(round, RoundReviewController.ViewRoles))
          notFound(sessionUser)
        } else f(user, round, job)
    }
  }

  /** The number "Preview again" posts ([[AgainPreviewField]]), as the round form's data has it, read without the
    * round form's constraints ([[AgainPreviewForm]]).
    */
  private def againPreviewId(implicit request: Request[AnyContent]): Option[Long] =
    AgainPreviewForm.bindFromRequest().data.get(AgainPreviewField).flatMap(_.trim.toLongOption)

  /** The list preview "Preview again" names (`id`, [[againPreviewId]]), if it is a list preview of this round in its
    * contest; None for anything else (another round's or contest's job, another kind, no number): its lines are
    * then never read.
    */
  private def againPreviewOf(stored: Round, id: Option[Long])(implicit session: DBSession): Option[Job] =
    id.flatMap(JobJdbc.findById(_))
      .filter(j => isPreviewOf(j, stored) && SourcePreview.sourceModeOf(j).contains("list"))

  /** "Also add these files to the contest's files" (V123) as the apply saves it: the preview's, for a proposed File list
    * or Commons category (None: kept); another source turns it off.
    */
  private def applyAlsoToContest(job: Job): Option[Boolean] =
    if (toContestOffered(job)) SourcePreview.toContestOf(job).map(_.on) else Some(false)

  /** The apply's "Also add" carried on without "Yes, add them" (Q9) for a round that has it off now, unless nothing
    * would be added (the contest's files a shared category: [[ImageService.linkPlan]], read only when the rest holds).
    */
  private def applyToContestUnconfirmed(job: Job, round: Round)(implicit session: DBSession): Boolean =
    applyAlsoToContest(job).contains(true) && !round.alsoToContest &&
      !SourcePreview.toContestOf(job).exists(_.confirmed) &&
      ImageService.linkPlan(round.contestId) != ImageService.LinkPlan.Shared

  private def isPreviewOf(job: Job, round: Round): Boolean =
    job.kind == SourcePreview.Kind && round.id.exists(job.subjectId.contains) && job.contestId.contains(round.contestId)

  /** The apply form has "Also add these files to the contest's files" (V123): the preview's proposed source is a File
    * list or a Commons category.
    */
  private def toContestOffered(job: Job): Boolean = SourcePreview.sourceModeOf(job).exists(RoundSourceSnapshot.Checked)

  /** The preview's page again with the apply form's refusal, logged as `form_refused` (its key and field, never
    * the reason).
    */
  private def applyRefused(user: User, sessionUser: User, round: Round, job: Job, form: ApplyForm,
      status: Status)(implicit request: Request[AnyContent]): Result = {
    FormRefusal.refused(ApplyFormId, user, Some(round.contestId), round.id, form.error.map(_._1).toSeq, form.field.toSeq)(
      status(views.html.round.sourcePreview(user,
        previewView(user, sessionUser, round, job, SourcePreview.Category.Tabs.head, 1, form, request))))
  }

  /** `f` with the round if `sessionUser` may edit its source ([[mayEditSource]]: [[Secured.realAdminOf]]); an organizer
    * of its contest (one who may see its review page) gets 403, anyone else and a missing round 404.
    */
  private def withAdminRound(sessionUser: User, id: Long)(f: (User, Round) => Result)(implicit
      request: Request[AnyContent]): Result =
    Round.findById(id) match {
      case None        => notFound(sessionUser)
      case Some(round) =>
        val user = Secured.inContest(sessionUser, round.contestId)
        if (mayEditSource(sessionUser, round)) f(user, round)
        else if (contestPermission(RoundReviewController.ViewRoles, Some(round.contestId))(user))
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
  private def refusal(round: Round)(implicit session: DBSession): Option[String] =
    if (!SourcePreview.editable(round)) Some(NotDistributedKey)
    else if (ContestJuryJdbc.findById(round.contestId).exists(_.retired)) Some(RetiredKey)
    else None

  // ── the form ───────────────────────────────────────────────────────────────

  /** The round's form, filled as the round form fills it (its recorded source, or the one its settings
    * establish ([[SourcePreview.currentMode]], `currentMode`); a list's text), with its `jurors`, read in the action's
    * read.
    */
  private def filled(round: Round, currentMode: Option[String], jurors: Seq[Long]): Form[EditRound] = {
    val saved = RoundSourceSnapshot.inputOf(round.getId)
    // a saved list too long to post back (R6a): kept on the server, its box empty with a note
    // its "Also add these files to the contest's files" (V123) shown ticked when the round has it on
    RoundController.withSavedList(
      editRoundForm.fill(EditRound(round.copy(topImages = round.topImages.filter(_ > 0)),
        jurors, None, sourceMode = currentMode, sourceFileList = saved,
        toContest = RoundService.ToContest(list = round.alsoToContest))),
      saved)
  }

  /** The stored round's form data, overlaid by the posted source and filter fields (§2): only those are
    * taken from the request; a field the page did not post (a disabled one) is none.
    */
  private def bind(stored: Round, againVersion: Option[Long], currentMode: Option[String], jurors: Seq[Long])(implicit
      request: Request[AnyContent]): Form[EditRound] = {
    val all = editRoundForm.bindFromRequest().data
    val asPosted = all.filter { case (k, _) => isFilterKey(k) }
    val noList = !asPosted.get("sourceFileList").exists(_.trim.nonEmpty)
    val kept = asPosted.get(RoundController.SourceListKeptField).contains("true")
    // lines typed into the kept list's box (read only there, review F40; a CSV file replaces it, which
    // RoundController.withUploadedList has read before): refused, the saved list kept
    val typedOverKept = kept && !noList
    // "Preview again" of a list preview ([[againPreviewOf]]: of this round in its contest only): its lines from that
    // preview's stored proposed version, never posted back (a list may be longer than the form may be)
    lazy val againList = againVersion.map(RoundSourceSnapshot.versionInput)
    // the kept saved list (R6a: too long for the form): the round's current version's, read here
    val posted = if (kept)
      RoundSourceSnapshot.inputOf(stored.getId).fold(asPosted)(saved => asPosted.updated("sourceFileList", saved))
    else if (asPosted.get("sourceMode").contains("list") && noList && all.contains(AgainPreviewField))
      againList.fold(asPosted - RoundController.SourceListKeptField)(lines =>
        (asPosted - RoundController.SourceListKeptField).updated("sourceFileList", lines))
    else asPosted - RoundController.SourceListKeptField
    val bound = editRoundForm.bind(filled(stored, currentMode, jurors).data.filterNot { case (k, _) =>
      isFilterKey(k)
    } ++ posted)
    if (typedOverKept) bound.withError("sourceFileList", RoundController.KeptTypedKey) else bound
  }

  /** The preview's own source and filters as the form posts them (its proposed settings, its source mode), for
    * "Preview again" on an out-of-date preview: the POST takes these, as it takes the form's ([[bind]]). A list's lines
    * are not among them: the preview's id ([[AgainPreviewField]]) names its proposed version (V120), whose lines
    * [[bind]] reads on the server, so a list longer than the form may be previews again too. None for a list whose
    * proposed version is gone (a newer preview replaced it): "Edit source and filters…" then.
    */
  private def againFields(round: Round, job: Job, proposedVersion: Option[Long]): Option[Seq[(String, String)]] = {
    val proposed = SourcePreview.proposedOf(job, round)
    val mode = SourcePreview.sourceModeOf(job)
    val list = mode.contains("list")
    Option.when(!list || proposedVersion.isDefined) {
      // its "Also add these files to the contest's files" as carried (V123); a preview without it, without the box
      val toContest = SourcePreview.toContestOf(job)
      val form = editRoundForm.fill(EditRound(proposed.copy(topImages = proposed.topImages.filter(_ > 0)), Nil, None,
        sourceMode = mode, sourceFileList = None, toContest = RoundService.ToContest(list = toContest.exists(_.on)),
        toContestConfirmed = toContest.exists(_.confirmed)))
      // its upload-date rule as chosen (a preview from before it was kept: none, the round's own then)
      val carriesRule = SourcePreview.windowParam(job, "uploadWindow").isDefined
      (form.data.toSeq.filter { case (k, _) =>
        isFilterKey(k) && !ToContestKeys(k) && k != "sourceControlsShown" &&
          k != "sourceFileList" && !UploadKeys(k)
      } ++
        Seq("sourceControlsShown" -> "true", "sourcePreview" -> "true") ++
        (if (carriesRule) form.data.toSeq.filter { case (k, _) => UploadKeys(k) && k != UploadShownField } :+
           (UploadShownField -> "true")
         else Nil) ++
        toContest.toSeq.flatMap(_ =>
          form.data.toSeq.filter { case (k, _) => ToContestKeys(k) } :+ (ToContestShownField -> "true")) ++
        Option.when(list)(AgainPreviewField -> job.id.toString)).sortBy(_._1)
    }
  }

  /** The form again with `key`, 400, logged as `form_refused`. */
  private def refused(user: User, stored: Round, form: Form[EditRound], key: String, args: Any*)(
      implicit
      request: Request[AnyContent],
      again: Again): Result =
    refusedForm(user, stored,
      form.withGlobalError(key,
        RoundLabel.relabel(key, args, RoundController.labelRoundsAfter(stored))(messagesApi.preferred(request)): _*),
      None)

  /** The form again with its errors, 400, logged as `form_refused`; for "Preview again" of a list preview, that
    * preview's page with the first error's message and its own "Preview again" instead (its list is never in a form).
    */
  private def refusedForm(user: User, stored: Round, posted: Form[EditRound], cutPicker: Option[CutPicker])(
      implicit
      request: Request[AnyContent],
      again: Again): Result = {
    val form = RoundController.labelErrors(posted, stored)(messagesApi.preferred(request))
    again.job match {
      case Some(job) =>
        val placed = RoundFormErrors.placed(form)
        val (key, args) = (placed.globalErrors ++ placed.errors).headOption
          .map(e => (e.message, e.args.map(_.toString))).getOrElse((RoundService.SourceRefusedKey, Nil))
        val view = previewView(user, again.sessionUser, stored, job, SourcePreview.Category.Tabs.head, 1,
          ApplyForm.empty.refused(key, args, None), request)
        // "Edit source and filters…" beside the refusal always; "Preview again" only for a refusal that passes by
        // itself (another preview, a job of the round, Commons), never one that would repeat (a cut inside a tie, the
        // settings or the source refused)
        FormRefusal.refused(FormId, user, Some(stored.contestId), stored.id, Seq(key))(
          BadRequest(views.html.round.sourcePreview(user,
            view.copy(apply = None,
              again = view.again.filter(_ => AgainRetryKeys(key)), editAgain = false, againRefused = true))))
      // File rules again, its Which files with what was posted and the errors (task B5 of
      // docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md: the source edit page is retired)
      case None =>
        RoundController.formPage(FormRefusal.badRequest(FormId, user, Some(stored.contestId), stored.id,
          RoundFormErrors.placed(form))(rounds.filesRefused(again.sessionUser, stored, form, cutPicker)))
    }
  }

  /** The checks of a re-apply (RoundController's `reapplyFilters` and RoundService's), in its order, then
    * the queueing.
    */
  private def validated(user: User, stored: Round, bound: Form[EditRound])(implicit request: Request[AnyContent],
      again: Again): Result =
    bound.value match {
      case None       => refusedForm(user, stored, bound, None)
      case Some(edit) =>
        // the upload-date rule as posted (design D, step 5, part 3: Which files' fields), its window computed now in the
        // contest's timezone, as a re-apply computes it (EditRound.uploadWindowOf: the contest's dates as they are now);
        // a form without the choice (an older page, "Preview again" of a preview from before it was kept): the round's own
        // the checks' read, before the cut's ranking (which reads in its own and may ask Commons): the contest's dates
        // and the posted previous rounds
        val (window, previous) = tx.read { implicit s =>
          val window =
            if (edit.uploadShown) EditRound.uploadWindowOf(edit.uploadChoice, ContestJuryJdbc.findById(stored.contestId))
            else Right(stored.uploadWindow)
          val ids = edit.round.previousIds
          (window, if (ids.isEmpty) Nil else Round.findByIds(stored.contestId, ids))
        }
        val posted = edit.round.copy(uploadWindow = window.toOption.flatten)
        val roundId = stored.getId
        lazy val listNotChosen = !edit.sourceMode.contains("list") && edit.sourceFileList.exists { list =>
          list.trim.nonEmpty && !RoundSourceSnapshot.inputOf(roundId).exists(RoundSourceSnapshot.sameLines(_, list))
        }
        val unreadable = FileTitles.unreadable(edit.fileList.getOrElse(""))
        // a list (R2b PR 2): its text, written as the preview's proposed version (V120) with its job
        val list = edit.sourceFileList.filter(_ => edit.sourceMode.contains("list"))
        edit.sourceMode match {
          case None => refused(user, stored, bound, RoundService.SourceRefusedKey)
          // a custom range's days, or the contest's dates where it has none: at its field, as the round form says it
          case _ if window.isLeft =>
            val (field, key, args) = window.left.toOption.get
            refusedForm(user, stored, bound.withError(field, key, args: _*), None)
          case _ if listNotChosen       => refused(user, stored, bound, RoundController.ListNotChosenKey)
          case _ if unreadable.nonEmpty =>
            refused(user, stored, bound, "files.list.unreadable", unreadable.size, unreadable.take(5).mkString(" · "))
          case _ if !EditRound.rejectedByHasSource(posted.copy(id = None), previous) =>
            refused(user, stored, bound, EditRound.RejectedByNoSource)
          case Some(mode) =>
            try {
              // a top N inside a tie refused, its picker shown; ranked without the round's disqualified
              // files, as a re-apply ranks (D17)
              // never refused for files with no recorded upload time (V121): the preview writes nothing, and its
              // page says how many it left out; an apply (R4) looks them up first. Ranked by the posted rule
              val (cutRound, _) = RoundController.checkCut(roundsService, posted, Some(roundId), preview = true)
              val canonical = RoundService.withFilters(stored, cutRound).copy(uploadWindow = posted.uploadWindow)
                .withFixedCategories.withCanonicalCategoryRule
              val toContest = toContestPosted(edit, mode, bound)
              // a read of its own after the cut's ranking, which may ask Commons: the checks in their order, the previous
              // rounds (checked), whether they are the round itself or later, the source, then the rounds it leaves out,
              // checked as a re-apply's queueing checks them, and the "Yes, add them" the box needs. Left: a refusal's key
              val checked: Either[String, (Round, Option[String])] = tx.read { implicit s =>
                val prevRounds = RoundDistributionHandler.previousRounds(canonical)
                if (canonical.previousIds.exists(_ >= roundId)) Left(RoundService.PreviousSelfKey)
                else {
                  val configured = canonical.withExplicitTopOrder(prevRounds.exists(_.isBinary))
                  if (!RoundService.validSource(Some(mode), list, configured, user.id))
                    Left(RoundService.SourceRefusedKey)
                  else {
                    RoundDistributionHandler.excludedRounds(configured)
                    Right(configured -> toContestUnconfirmed(stored, edit, toContest))
                  }
                }
              }
              checked match {
                case Left(RoundService.PreviousSelfKey) =>
                  refused(user, stored, bound, RoundService.PreviousSelfKey,
                    RoundLabel.of(stored)(messagesApi.preferred(request)))
                case Left(key)                        => refused(user, stored, bound, key)
                case Right((configured, unconfirmed)) =>
                  unconfirmed match {
                    case Some(field) =>
                      refusedForm(user, stored, bound.withError(field, RoundController.ToContestConfirmKey), None)
                    case None =>
                      previews.start(configured, mode, user.id, list, toContest) match {
                        case SourcePreviewService.Started(job) => Redirect(RoundOrigin.back(request).addTo(
                            routes.RoundSourcePreviewController.page(roundId, job.id).url))
                        // one of the viewer's own queued or running (a second press): shown instead; another admin's: the
                        // form again, saying so, never their change shown as this one (F22)
                        case SourcePreviewService.Running(job) if job.createdBy.exists(user.id.contains) =>
                          Redirect(RoundOrigin.back(request).addTo(
                            routes.RoundSourcePreviewController.page(roundId, job.id).url))
                        case SourcePreviewService.Running(_) => refused(user, stored, bound, OtherRunningKey,
                            RoundLabel.of(stored)(messagesApi.preferred(request)))
                        case SourcePreviewService.Busy(_) => refused(user, stored, bound, BusyKey,
                            RoundLabel.of(stored)(messagesApi.preferred(request)))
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

  /** "Also add these files to the contest's files" as posted with a File list or Commons category (V123): the box
    * and its "Yes, add them"; None for another source, or a form posted without the box ([[ToContestShownField]]:
    * an older page), whose apply keeps the round's setting.
    */
  private def toContestPosted(edit: EditRound, mode: String, bound: Form[EditRound]): Option[SourcePreview.ToContest] =
    Option.when(RoundSourceSnapshot.Checked(mode) && bound.data.get(ToContestShownField).contains("true"))(
      SourcePreview.ToContest(RoundService.alsoToContest(edit.toContest, Some(mode)), edit.toContestConfirmed))

  /** The box turned on (the round has it off) without "Yes, add them" (Q9), unless the contest's files are a shared
    * category (nothing would be added): the confirmation's field, where the form shows the refusal.
    */
  private def toContestUnconfirmed(stored: Round, edit: EditRound, toContest: Option[SourcePreview.ToContest])(implicit
      session: DBSession): Option[String] =
    Option.when(toContest.exists(t => t.on && !t.confirmed) && !stored.alsoToContest &&
      ImageService.linkPlan(stored.contestId) != ImageService.LinkPlan.Shared)(
      if (edit.commonsCategory) "categoryToContestConfirmed" else "listToContestConfirmed")

  // ── the page ───────────────────────────────────────────────────────────────

  private def previewView(user: User, sessionUser: User, round: Round, job: Job, show: String, page: Int,
      applyForm: ApplyForm, request: RequestHeader)(implicit messages: Messages): PreviewView = {
    val st = SourcePreview.stateOf(job)
    val roundId = round.getId
    val mayApply = mayEditSource(sessionUser, round)
    val proposed = SourcePreview.proposedOf(job, round)
    // the preview sets upload dates other than the round's (not the rule removed): its files outside the new dates have
    // a tab, a row of the summary and one of the apply form; elsewhere the tab's address shows the first tab
    val newDates = proposed.uploadWindow.isDefined &&
      proposed.uploadWindow != SourcePreview.baseRoundOf(job, round).getOrElse(round).uploadWindow
    val tabs = SourcePreview.Category.Tabs.filter(t => newDates || t != SourcePreview.Category.Outside)
    val tab = tabs.find(_ == show).getOrElse(tabs.head)
    val listed = st.diff.tabIds(tab)
    val pager =
      Pager(math.max(1, math.min(page, math.max(1, (listed.size + SourcePreview.PageSize - 1) / SourcePreview.PageSize))),
        listed.size, SourcePreview.PageSize)
    val ids = if (job.isDone) listed.slice(pager.offset, pager.offset + SourcePreview.PageSize) else Nil
    val removals = SourcePreview.Category.RemovalTabs.contains(tab)
    // the page's read: the round's header (design D, step 3, part 2: a page of the tab that opened it, its origin:
    // Matching files from the review page, else File rules, that tab marked; no button, as no origin names this page;
    // for the user the action's builder passes) and the contest's rounds, then what the preview shows
    val (header, rounds, read) = tx.read { implicit s =>
      val header = RoundHeader.load(round, sessionUser, RoundHeader.tabOf(RoundOrigin.of(request)), None,
        RoundOrigin.filterOf(request))
      val rounds = Round.findByContest(round.contestId)
      // the apply of this preview: the round's latest `round_membership` job of this preview (by its params, so that
      // a later action of that kind, PR B's, never hides it)
      val applyJob = JobJdbc.latestOfSubjectForPreview(RoundMembershipHandler.Kind,
        RoundDistributionHandler.SubjectType, roundId, job.id)
      // the apply ended out of date (the round changed since the preview, nothing changed): what it found, then what
      // the preview's own signals say now; only "Preview again" is offered
      val applyOutOfDate = applyJob.flatMap(RoundMembershipHandler.outOfDate)
      // its "Distribute new files": the round's distribution job queued after it (a fill, then its distribute)
      val followUp = applyJob.filter(a => a.isDone && applyOutOfDate.isEmpty).flatMap(a =>
        JobJdbc.latestBySubjects(RoundDistributionHandler.Kind, RoundDistributionHandler.SubjectType, Seq(roundId))
          .get(roundId).filter(_.id > a.id))
      val changeable = SourcePreview.editable(round) && !ContestJuryJdbc.findById(round.contestId).exists(_.retired)
      // an apply cancelled before it saved anything leaves the preview to apply again, and one that ended out of date
      // to preview again (it is stale); one root abandoned, partly applied, doesn't
      val applyHolds = applyJob.exists(a =>
        (a.status != JobStatus.Cancelled ||
          RoundMembershipHandler.stateOf(a).abandonedBy.isDefined) && applyOutOfDate.isEmpty)
      // out of date: only while no apply of it holds (an applied preview's own change wrote the round's new source
      // and settings, and its "Distribute new files" added files: its job says what it did, never "out of date"); an
      // apply that ended out of date gives what it found first
      val stale = if (!job.isDone || applyHolds) Nil
      else (applyOutOfDate.getOrElse(Nil) ++ SourcePreview.staleness(job, round)).distinct
      // the round's latest source edit, or a change of its jurors per file (R5), failed after saving its change: its
      // Retry (or root's Abandon) first (RoundJobGate, as the preview's and the apply's POSTs refuse)
      val halfApplied = Option.when(mayApply && job.isDone && changeable && !applyHolds)(
        RoundJobGate.halfApplied(roundId)).flatten.map(SourceEditState.HalfApplied(_))
      // a list's proposed version (V120), while it is kept
      val proposedVersion = RoundSourceSnapshot.proposedOf(job.id)
      // the done apply's files first voted after its check, kept (decision Q1): the first few
      val votedAfter = applyJob.filter(_.isDone).map(a =>
        RoundMembershipHandler.stateOf(a).votedAfter.ids.take(RoundSourcePreviewController.VotedAfterShown))
        .getOrElse(Nil)
      val found = ImageJdbc.findByPageIds(ids ++ votedAfter)
      (header, rounds,
        PreviewRead(
          applyJob = applyJob,
          applyOutOfDate = applyOutOfDate,
          followUp = followUp,
          offered = mayApply && job.isDone && changeable && !applyHolds && halfApplied.isEmpty,
          stale = stale,
          halfApplied = halfApplied,
          proposedVersion = proposedVersion,
          files = ids.flatMap(found.get),
          // each file's open tasks and cast votes over every juror: cast or not, never a vote's value, so also to an
          // admin or root who judges the open round (the maintainer's decision of 2026-12-10)
          tasks = if (removals) VoteJdbc.taskCounts(roundId, ids) else Map.empty,
          addedHow = if (removals) RoundImageJdbc.addedHowOf(roundId, ids) else Map.empty,
          votedAfter = votedAfter.flatMap(found.get)
        ))
    }
    import read.{applyJob, applyOutOfDate, followUp, offered, stale, halfApplied}
    val again = Option.when(offered && stale.nonEmpty)(againFields(round, job, read.proposedVersion)).flatten
    val nothing = changesNothing(job, round, read.proposedVersion)
    val base = SourcePreview.baseOf(job)
    val current = RoundSourceSnapshot.summariesFor(Seq(round)).get(round.getId)
    // a list's proposed version (V120), while it is kept: its counts and a link to its lines
    val proposedList = read.proposedVersion.flatMap(RoundSourceSnapshot.summaryOf(_))
    PreviewView(
      round = round,
      header = header,
      job = job,
      jobTitle = JobTitleText(jobs.title(job), Seq(round)),
      mayManage = mayApply,
      state = st,
      stale = stale,
      apply = Option.when(offered && stale.isEmpty && !nothing)(applyForm),
      nothingChanges = nothing && applyJob.isEmpty,
      refusal = applyForm.error,
      halfApplied = halfApplied,
      again = again,
      editAgain = offered && stale.nonEmpty && again.isEmpty,
      applyJob = applyJob,
      applyOutOfDate = applyOutOfDate.isDefined,
      applyJobTitle = applyJob.fold("")(j => JobTitleText(jobs.title(j), Seq(round))),
      followUp = followUp,
      followUpTitle = followUp.fold("")(j => JobTitleText(jobs.title(j), Seq(round))),
      // what the preview proposed, from the round as it found it (kept with the job): the same after an apply of it
      // or a later edit, which change the live round; a preview from before that: the live round
      settings = RoundChanges.diff(Some(RoundChanges.values(SourcePreview.baseRoundOf(job, round).getOrElse(round), Nil)),
        RoundChanges.values(proposed, Nil))
        .filter { case (field, _, _) => SettingsShown.contains(field) }
        .map {
          // the upload-date rule as File rules says it (its days in the reader's language), not as the log stores it
          case (field @ UploadDatesField, _, _) => (RoundChangeText.label(field),
              UploadDates.rule(SourcePreview.baseRoundOf(job, round).getOrElse(round).uploadWindow),
              UploadDates.rule(proposed.uploadWindow))
          case (field, from, to) =>
            (RoundChangeText.label(field), RoundChangeText.value(field, from),
              RoundChangeText.value(field, to))
        },
      sourceBefore = current.filter(s => s.id == base.flatMap(_.sourceVersion))
        .getOrElse(RoundSourceSnapshot.Summary(None, base.flatMap(_.sourceMode))),
      sourceAfter = proposedList.getOrElse(RoundSourceSnapshot.Summary(None, SourcePreview.sourceModeOf(job))),
      proposedList = proposedList,
      takingFiles = RoundLineage.links(round, rounds).next.filter(user.canViewOrgInfo),
      excluding = RoundLineage.excluders(round, rounds)
        .filterNot(RoundLineage.cancelled).filter(_.deletedAt.isEmpty).filter(user.canViewOrgInfo),
      tab = tab,
      pager = pager,
      files = read.files,
      tasks = read.tasks,
      addedHow = read.addedHow,
      toContest = {
        // "Also add these files to the contest's files" (V123): the round's when previewed (the live one for a
        // preview from before that was kept), and what the apply saves: the carried value for a File list or Commons
        // category (kept for a preview without it), off for another source; shown when either is on, or offered
        val before = SourcePreview.baseToContestOf(job).getOrElse(round.alsoToContest)
        val after = if (toContestOffered(job)) SourcePreview.toContestOf(job).fold(before)(_.on) else false
        Option.when(toContestOffered(job) || before)(before -> after)
      },
      newDates = newDates,
      tabs = tabs,
      // the done apply's files first voted after its check, kept (decision Q1): their titles, the first few
      votedAfter = read.votedAfter
    )
  }
}

object RoundSourcePreviewController {

  /** The apply refused: the preview changes nothing ([[changesNothing]]). */
  val NothingKey = "round.source.apply.nothing"

  /** The preview's categories that change the round's files: added, removed (voted or not, by a filter or by the upload
    * dates), left out as conflicts.
    */
  val FileChanges: Seq[String] = Seq(SourcePreview.Category.Added, SourcePreview.Category.Unvoted,
    SourcePreview.Category.Voted, SourcePreview.Category.Outside, SourcePreview.Category.OutsideVoted,
    SourcePreview.Category.Coi)

  /** The form's id in `form_refused` lines. */
  val FormId = "round_source"

  /** How many of a done apply's files first voted after its check its result lists (all are counted). */
  val VotedAfterShown = 50

  /** The upload-date choice's fields (`round/edit/uploadDates`), Which files' of a round given out since design D's step
    * 5, part 3: the hidden field saying the form had them, the choice and a custom range's days.
    */
  val UploadShownField = "uploadRuleShown"
  lazy val UploadKeys: Set[String] = Set(UploadShownField, "uploadRule", "uploadFirstDay", "uploadLastDay")

  /** The round form's fields of the File source, the filters and the upload dates: the only ones the POST takes from the
    * request.
    */
  lazy val FilterKeys: Set[String] = Set("previousRound", "minJurors", "minAvgRate", "source", "excludeCategory",
    "categoryCombine", "categoryClause", "regions", "minSize", "minMpx", "monumentIds", "topImages", "specialNomination",
    "mediaType", "topBinaryOrder", "rejectedBy", "rejectedMode", "rejectionFilter", "excludeRounds", "sourceMode",
    "sourceFileList", "sourceControlsShown", RoundController.SourceListKeptField,
    ToContestShownField) ++ ToContestKeys ++
    UploadKeys

  def isFilterKey(key: String): Boolean = FilterKeys.exists(f => key == f || key.startsWith(f + "["))

  /** The round form's fields File rules' Which files carries hidden besides its source and filters: what the cut list
    * (RoundController.cutList, posted the whole form by cut-list.js) binds to find the round. The preview takes none of
    * them ([[bind]]: the stored round's).
    */
  val CutListFields: Seq[String] = Seq("id", "contest", "number", "roles")

  /** The upload-date rule among the settings ([[db.scalikejdbc.RoundChanges.Fields]]'). */
  final val UploadDatesField = "uploadDates"

  /** The settings the page's diff shows: those that choose the files ([[RoundService.withFilters]]'), "Leave out
    * conflicts of interest" and the upload-date rule.
    */
  val SettingsShown: Set[String] = Set("previous", "prevSelectedBy", "prevRejectedBy", "prevRejectedMode",
    "prevMinAvgRate",
    "topImages", "topBinaryOrder", "category", "excludeCategory", "categoryClause", "regions", "monuments",
    "minImageSize",
    "minMpx", "mediaType", "specialNomination", "excludeRounds", "excludeCoi", UploadDatesField)

  /** "Preview again" of a list preview: the preview whose proposed version's lines are previewed again (read on the
    * server, never posted back).
    */
  val AgainPreviewField = "againPreview"

  /** [[AgainPreviewField]] alone, without the round form's constraints, which read the database. */
  private val AgainPreviewForm = Form(single(AgainPreviewField -> optional(text)))

  /** "Preview again" of a list preview whose proposed version a newer preview replaced: its list is gone. */
  val AgainReplacedKey = "round.source.preview.again.replaced"

  /** "Preview again" of a list preview that was applied: its list is the round's source now. */
  val AgainAppliedKey = "round.source.preview.again.applied"

  /** (lazy: the keys it names are defined further down this object) A refused "Preview again" that passes by itself (another preview running, a job of the round or of a round it
    * reads, Commons unavailable, an unexpected error, a half-applied change retried): its "Preview again" stays.
    */
  lazy val AgainRetryKeys: Set[String] = Set(OtherRunningKey, BusyKey, FailedReferenceKey,
    RoundController.CommonsUnavailableKey,
    RoundDistributionHandler.ExcludeRoundsBusy, RoundDistributionHandler.PreviousRebalancing) ++
    RoundJobGate.HalfAppliedKeys

  /** A preview POST's "Preview again" of a list preview ([[AgainPreviewField]]), if it is one: its refusals show that
    * preview's page (`sessionUser` decides what it offers, as on its GET).
    */
  final case class Again(sessionUser: User, job: Option[Job])

  /** The apply form's id in `form_refused` lines. */
  val ApplyFormId = "round_source_apply"

  /** The edit page had "Also add these files to the contest's files" (V123): without it (an older page), the
    * preview carries no value and its apply keeps the round's setting.
    */
  val ToContestShownField = "toContestShown"

  /** The box and its "Yes, add them" in the File list and Commons category panels, as the round form names them. */
  val ToContestKeys: Set[String] = Set("listToContest", "categoryToContest", "listToContestConfirmed",
    "categoryToContestConfirmed")

  /** Whether `sessionUser` may edit the round's source and apply a preview (R2b plan §6, R4): an admin of its contest
    * by a real Admin row or account reach, or root ([[Secured.realAdminOf]]: not a series-derived role without
    * reach, nor an organizer), also one who judges the open round (the maintainer's decision of 2026-12-10: a
    * preview's voted and unvoted files are voting activity, not how anyone voted).
    */
  def mayEditSource(sessionUser: User, round: Round): Boolean = mayEditSourceIn(sessionUser, round.contestId)

  /** [[mayEditSource]] of the rounds of the contest `contestId`, before a round is read: [[Secured.realAdminOf]] the
    * contest, its admins by a real Admin row or account reach, and root.
    */
  def mayEditSourceIn(sessionUser: User, contestId: Long): Boolean = Secured.realAdminOf(sessionUser, Some(contestId))

  /** Whether `sessionUser` may open the round's preview pages, its review page's line linking them and the lines tab's
    * "Back to the preview" (the caller checks the review page's roles): who edits its source ([[mayEditSource]]), or
    * sees other jurors' votes in it ([[othersVotesSeen]]: an organizer, read only, but not one who judges the open round,
    * who administers nothing of it and keeps the own-votes rule for which files are voted there).
    */
  def mayOpenPreview(sessionUser: User, round: Round): Boolean =
    mayEditSource(sessionUser, round) || othersVotesSeen(Secured.inContest(sessionUser, round.contestId), round)

  /** Whether `user` (in the round's contest) sees other jurors' votes in the round
    * ([[services.GalleryService.othersVotesVisible]]): of those who don't edit its source, who may open a preview's page
    * and the review page's line linking it ([[mayOpenPreview]]).
    */
  def othersVotesSeen(user: User, round: Round): Boolean =
    // a read of its own: asked after its callers' reads (the preview pages', the review page's, the lines tab's), beside
    // mayEditSource, a permission whose account reach reads on a connection of its own (Secured.realAdminOf)
    PoolTxRunner.read(implicit s => GalleryService.othersVotesVisible(user, round))

  /** The round's latest change of source and filters, as the review page links it: its latest apply (its preview),
    * with its latest done preview if that is newer than the apply's (F24: a change previewed since, not applied, is
    * reached from there too); else its latest done preview. In the caller's read; the caller shows it only to a viewer
    * who may open it ([[mayOpenPreview]], asked after the read).
    */
  def latestChangeOf(round: Round)(implicit session: DBSession): Option[SourceChange] = {
    val roundId = round.getId
    // the latest done preview, whatever newer one runs or failed
    val previewed = SourcePreview.latestDonePreview(roundId).map(p => SourceChange(p.id, None, p.finishedAt))
    // its latest source edit (by its action, so that a later action of the kind, PR B's, never hides it)
    JobJdbc.latestOfSubjectWithAction(RoundMembershipHandler.Kind, RoundDistributionHandler.SubjectType, roundId,
      RoundMembershipHandler.Action.SourceEdit)
      .flatMap(a => (a.params \ "previewJobId").asOpt[Long].map(SourceChange(_, Some(a))))
      .map(c => c.copy(newer = previewed.filter(_.previewJobId > c.previewJobId)))
      .orElse(previewed)
  }

  /** What the round form and the review page say `sessionUser` beside a distributed round's source (its contest not
    * retired; round/sourceEditNote): for those who may edit it ([[mayEditSource]]) nothing (`Offered`: File rules' Which
    * files is the way), unless the round's latest source edit or change of its jurors per file is half applied (F23,
    * R5: its form would be refused), when that is said, with the job and its reference (Q4), also to an admin who
    * judges the open round (the maintainer, 2026-12-10). None: nothing.
    */
  def sourceEditState(sessionUser: User, round: Round): Option[SourceEditState] =
    if (!editsSource(sessionUser, round)) None
    // a read of its own, for one asking it alone (the specs' oracle): the pages read it in their reads
    // (sourceEditStateIn, RoundEditState.load's `sourceNote`)
    else PoolTxRunner.read(implicit s => sourceEditStateIn(round, edits = true))

  /** Whether `sessionUser` may edit the round's source now, but for its contest being retired: [[sourceEditState]]'s
    * check, asked before a caller's read ([[sourceEditStateIn]]).
    */
  def editsSource(sessionUser: User, round: Round): Boolean =
    SourcePreview.editable(round) && mayEditSource(sessionUser, round)

  /** [[sourceEditState]] in the caller's read, with [[editsSource]]'s answer `edits` asked before it: a half-applied
    * source edit or change of the jurors per file (RoundJobGate), whose form would be refused.
    */
  def sourceEditStateIn(round: Round, edits: Boolean)(implicit session: DBSession): Option[SourceEditState] =
    if (!edits || ContestJuryJdbc.findById(round.contestId).exists(_.retired)) None
    else Some(RoundJobGate.halfApplied(round.getId).fold[SourceEditState](SourceEditState.Offered)(
      SourceEditState.HalfApplied(_)))

  val NotDistributedKey = "round.source.preview.not.distributed"
  val RetiredKey = "round.source.preview.retired"
  val BusyKey = "round.source.preview.busy"

  /** Another account's preview of the round is queued or running: this one not started (F22). */
  val OtherRunningKey = "round.source.preview.other.running"
  val FailedKey = "round.source.preview.failed"
  val FailedReferenceKey = "round.source.preview.failed.reference"
}

/** What the round form and the review page show beside a distributed round's source
  * ([[RoundSourcePreviewController.sourceEditState]]).
  */
sealed trait SourceEditState

object SourceEditState {

  /** May change its source: nothing beside it (File rules' Which files is the way). */
  case object Offered extends SourceEditState

  /** The round's latest source edit, or a change of its jurors per file (R5, [[services.distribution.RoundJobGate]]),
    * failed after saving its change: said, with its job and reference, in place of the link (F23, Q4: if a Retry
    * can't finish it, the tool's administrators, root, can abandon it). Each kind its own text.
    */
  final case class HalfApplied(job: Job) extends SourceEditState {

    /** The job's failure's logged reference, if it has one. */
    def reference: Option[String] = job.failure.flatMap(_.reference)

    /** The message key and arguments: the round (views.RoundLabel), the job's number as digits (no grouping: it is
      * passed on to root as it reads), and the reference when there is one.
      */
    def message(round: String): (String, Seq[Any]) = HalfApplied.message(
      if (job.kind == RoundMembershipHandler.Kind) "round.membership.half.applied.state"
      else "round.quorum.half.applied.state",
      round, job)
  }

  object HalfApplied {

    /** `key` (with the job and its reference) or `key.noref` (with the job only): the job's number as digits. */
    def message(key: String, round: String, job: Job): (String, Seq[Any]) =
      job.failure.flatMap(_.reference) match {
        case Some(ref) => (key, Seq(round, job.id.toString, ref))
        case None      => (key + ".noref", Seq(round, job.id.toString))
      }
  }
}

/** A round's latest change of source and filters (the review page's line): the preview it links, and its apply if it
  * was applied; `at` when the apply ended, else when the preview did; `newer`, a done preview of the round newer than
  * the applied one's (not applied), linked on a line of its own (F24).
  */
final case class SourceChange(previewJobId: Long, apply: Option[Job], previewedAt: Option[Instant] = None,
    newer: Option[SourceChange] = None) {
  def at: Option[Instant] = apply.fold(previewedAt)(a => a.finishedAt.orElse(Some(a.createdAt)))
}

/** The apply form as posted (R4 A2): the voted files' choice, the reason, and a refusal's message key with its
  * arguments and the field it is about.
  */
final case class ApplyForm(voted: Option[String] = None, reason: String = "",
    error: Option[(String, Seq[String])] = None,
    field: Option[String] = None) {
  def refused(key: String, args: Seq[String], field: Option[String]): ApplyForm =
    copy(error = Some(key -> args), field = field)
}

object ApplyForm {
  val empty: ApplyForm = ApplyForm()
}

/** What the preview page reads in its one read ([[PreviewView]]'s figures of the same names); `offered`: the apply or
  * "Preview again" is offered (the viewer may apply, the preview is done, the round changeable, no apply of it holds,
  * no source edit half applied); `proposedVersion`: the preview's proposed list version, while it is kept.
  */
private[controllers] final case class PreviewRead(
    applyJob: Option[Job],
    applyOutOfDate: Option[Seq[String]],
    followUp: Option[Job],
    offered: Boolean,
    stale: Seq[String],
    halfApplied: Option[SourceEditState.HalfApplied],
    proposedVersion: Option[Long],
    files: Seq[Image],
    tasks: Map[Long, (Int, Int)],
    addedHow: Map[Long, String],
    votedAfter: Seq[Image])

/** The preview page's figures ([[RoundSourcePreviewController.page]]).
  *
  * @param mayManage the viewer may poll, cancel and retry the job, and apply the preview
  *                  ([[RoundSourcePreviewController.mayEditSource]]; organizers see its state only)
  * @param stale     the "out of date" reasons, message keys: an apply's that ended out of date, then
  *                  [[SourcePreview.staleness]]'s; none while an apply of the preview holds (running, failed, done,
  *                  abandoned): its job says what it did
  * @param apply     the apply form, when offered: the viewer may apply, the preview is done and current, and no
  *                  apply of it holds (one cancelled before saving anything doesn't)
  * @param halfApplied the form held back: the round's latest source edit (another preview's) failed after saving its
  *                  change (its Retry, or root's Abandon, first); said in its place, with that job and its reference
  * @param refusal   an apply refused: its message key and arguments (shown in the form, or above when the page
  *                  offers none: an out-of-date preview, one not done)
  * @param again     an out-of-date preview the viewer may apply: its own filters, posted again by "Preview again"
  * @param editAgain an out-of-date preview the viewer may apply whose own filters can't be posted again (a list whose
  *                  proposed version a newer preview replaced): "Edit source and filters…" instead
  * @param applyJob  this preview's apply (the round's latest `round_membership` job, if it is this preview's)
  * @param applyOutOfDate the apply ended out of date (the round changed since the preview): nothing changed; its
  *                  reasons are in [[stale]], and "Preview again" is offered, never Retry
  * @param followUp  after the apply, its "Distribute new files" (the round's distribution job queued after it)
  * @param settings  the settings changed: label, before, after
  * @param proposedList a list preview's proposed version (V120) while it is kept: its counts, and its lines on
  *                     Matching files' lines tab ([[RoundReviewController.linesTabView]])
  * @param tasks     a removal tab's files: (open tasks, cast votes)
  * @param addedHow  a removal tab's files: how each was added (older rows marked)
  * @param againRefused the page shows a refused "Preview again" (of a list preview): its refusal with "Edit source and
  *                  filters…" beside it
  * @param toContest "Also add these files to the contest's files" (V123) as the change sets it: the round's when
  *                  previewed and what the apply saves (the edit page's box, carried by the preview), for a proposed
  *                  File list or Commons category, or a round that had it on
  * @param votedAfter the done apply's files first voted after its check, kept whatever the voted choice (decision Q1):
  *                  the first [[RoundSourcePreviewController.VotedAfterShown]]
  */
final case class PreviewView(
    round: Round,
    header: Option[RoundHeader],
    job: Job,
    jobTitle: String,
    mayManage: Boolean,
    state: SourcePreview.State,
    stale: Seq[String],
    apply: Option[ApplyForm],
    refusal: Option[(String, Seq[String])],
    halfApplied: Option[SourceEditState.HalfApplied],
    again: Option[Seq[(String, String)]],
    editAgain: Boolean,
    applyJob: Option[Job],
    applyOutOfDate: Boolean,
    applyJobTitle: String,
    followUp: Option[Job],
    followUpTitle: String,
    settings: Seq[(String, String, String)],
    sourceBefore: RoundSourceSnapshot.Summary,
    sourceAfter: RoundSourceSnapshot.Summary,
    proposedList: Option[RoundSourceSnapshot.Summary],
    takingFiles: Seq[Round],
    excluding: Seq[Round],
    tab: String,
    pager: Pager,
    files: Seq[Image],
    tasks: Map[Long, (Int, Int)],
    addedHow: Map[Long, String],
    againRefused: Boolean = false,
    /** The preview changes nothing (its source, filters, "Also add" setting and files as the round has them):
      * no apply, a line saying so ([[RoundSourcePreviewController.changesNothing]]).
      */
    nothingChanges: Boolean = false,
    toContest: Option[(Boolean, Boolean)] = None,
    votedAfter: Seq[Image] = Nil,
    /** The preview sets upload dates other than the round had (not the rule removed): its files outside the new dates
      * are counted, on a tab of their own.
      */
    newDates: Boolean = false,
    /** The page's tabs, in order: [[SourcePreview.Category.Tabs]], the files outside the dates' only with [[newDates]]. */
    tabs: Seq[String] = SourcePreview.Category.Tabs.filterNot(_ == SourcePreview.Category.Outside)
) {

  /** The round's frame without the bar of rounds (a page of a tab: question A7 of
    * docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md): its header and menu at the frame's start edge and width,
    * the tab that opened it marked; no help line (the page's own heading has its help).
    */
  def frame: Option[RoundFrame] = header.map(RoundFrame.withoutBar(_, None, RoundFrame.Width.Full))
}
