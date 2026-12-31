package controllers

import controllers.EditRound.{editRoundForm, jurorsMapping}
import db.scalikejdbc._
import flow.{Availability, MenuTab, Phase, RoundActions, RoundMenuRule, TabState, Viewer}
import modules.BlockingExecutionContext
import org.scalawiki.wlx.dto.SpecialNomination
import play.api.Logging
import play.api.data.Form
import play.api.data.Forms._
import play.api.i18n.{I18nSupport, Messages}
import play.api.libs.json.JsNull
import play.api.libs.json.{JsObject, Json}
import play.api.mvc.Results
import play.api.mvc.{
  AnyContent,
  AnyContentAsFormUrlEncoded,
  ControllerComponents,
  EssentialAction,
  Request,
  RequestHeader,
  Result
}
import play.twirl.api.Html
import scalikejdbc.DBSession
import services.distribution.RoundStartBlock
import services.distribution.SourcePreview
import services.distribution.{DistributionSource, RoundConflictsHandler, RoundConflictsService}
import services.distribution.{
  RoundDistributionHandler,
  RoundImageCheckHandler,
  RoundJobGate,
  RoundListCsv,
  RoundMembershipHandler,
  RoundReassign,
  RoundRebalanceService,
  RoundSourceSnapshot
}
import services.imports.{AuthorNormalizeHandler, FileTitles, FirstUploadBackfillHandler, ImportSource, WikiTitle}
import services.jobs.{Job, JobError, JobJdbc}
import services.{CriteriaSwitch, RatingEdit, TopNCandidates}
import services.{CutPicker, GalleryService, ImageService, RoundLineage, RoundService}
import ua.org.wikimedia.wlx.jury.{AverageRule, BinaryOrder, ContestJury}
import ua.org.wikimedia.wlx.jury.{CommentJdbc, UploadWindow}
import views.{RoundChangeText, RoundLabel}

import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.{ConcurrentHashMap, Executors}
import javax.inject.Inject
import scala.concurrent.{ExecutionContext, Future}
import scala.util.control.NoStackTrace
import scala.util.control.NonFatal
import scala.util.hashing.MurmurHash3

/** Controller for displaying pages related to contest rounds
  * @param contestsController
  */
class RoundController @Inject() (
    cc: ControllerComponents,
    val contestsController: ContestController,
    roundsService: RoundService,
    blocking: BlockingExecutionContext,
    formFiles: FormFileParser,
    criteriaSwitch: CriteriaSwitch,
    conflicts: RoundConflictsService,
    tx: TxRunner
) extends Secured(cc)
    with I18nSupport
    with Logging {

  /** Shows list of rounds in a contest
    * @param contestIdParam
    * @return
    */
  def rounds(contestIdParam: Option[Long] = None): EssentialAction =
    withAuthOn(blocking)(contestPermission(User.ADMIN_ROLES, contestIdParam, derived = true)) {
      user => implicit request =>
        // the page's reads in one read: the contest and its rounds, then each round's state and row
        val roundsView = contestIdParam.orElse(user.currentContest).flatMap(contestId =>
          tx.read { implicit s =>
            ContestJuryJdbc.findById(contestId).map { contest =>
              val rounds = Round.findByContest(contestId)
              // the rounds' tracks (round lineage slice A): the Track chips and menu, a missing previous round's line
              val lineage = RoundLineage.of(rounds, contest)
              val filter = RoundsFilter.fromRequest(request).withLineage(lineage)
              (contest, rounds, lineage, filter, {
                  // each round's phase as its own pages read it, with what it was read from, one read of each kind
                  // for all the rounds (RoundPhases.readings): the latest of each round's distribution and juror-add
                  // jobs, the rounds held by a job of their own (F11: their state in place of Start and Stop), those
                  // left frozen with no job holding them (flagged, root may release them) and the matching files of
                  // the rounds whose setup step or phase needs them
                  val read = RoundPhases.readings(rounds)
                  (read,
                    RoundController.setupSteps(rounds, read.distributions, read.filesIn),
                    // root's own jobs (the all-rounds check, the author normalization, the first-uploads backfill); not
                    // shown to a contest's admins
                    Option.when(user.isRoot)(
                      (JobJdbc.latestByDedupeKey(RoundImageCheckHandler.AllDedupeKey),
                        JobJdbc.latestByDedupeKey(AuthorNormalizeHandler.DedupeKey),
                        JobJdbc.latestByDedupeKey(FirstUploadBackfillHandler.Kind))),
                    RoundImageCounts.get(rounds.flatMap(_.id))(ImageJdbc.imageCountByRounds),
                    // open rounds nobody can vote in (no active juror): a warning icon (DG10)
                    RoundUser.openWithoutActiveJuror(rounds),
                    // "Find the matching files again" (#194), from each round's latest distribution job (as the POST
                    // reads it); the jurors read only for a cancelled or unfinished setup meant for review
                    RoundStartBlock.mayFindFilesAgainOf(rounds, read.distributions),
                    RoundController.rows(user, rounds, read.byRound, filter))
                })
            }
          }).map {
          case (contest, rounds, lineage, filter,
                (read, steps, rootJobs, fileCounts, noActiveJuror, findAgain,
                  rows)) =>
            val jobs = read.jobs
            // each round's latest distribution job (`jobs` has juror adds too): its state, setup step and phase,
            // as Distribute's refusal reads it (RoundStartBlock.of)
            val distributions = read.distributions
            val leftFrozen = read.leftFrozen
            val holds = read.holds
            Ok(
              views.html.rounds(
                user,
                rounds,
                fileCounts,
                jobs,
                contest,
                // root's all-rounds check and author normalization
                rootJobs.flatMap(_._1),
                rootJobs.flatMap(_._2),
                leftFrozen,
                // the Status, Type, Track and Order menus' choices (unknown values: the default)
                filter,
                noActiveJuror,
                Some(lineage),
                findAgain,
                RoundController.startStates(rounds, distributions, steps),
                // each job's title: its status's label (snippets/jobStatus)
                jobs.values.map(j => j.id -> roundsService.jobTitle(j, rounds)).toMap,
                RoundSourceSnapshot.summariesFor(rounds),
                rootJobs.flatMap(_._3),
                holds,
                rows,
                // the jobs whose status line, Cancel and Retry the user may use: the job's endpoints' own rule
                // (JobController.mayManage), Secured.realAdminOf asked once for the contest (a series admin's reach is a
                // read) and the handler once a job (none of these kinds reads anything)
                JobController.managed(user, jobs.values, roundsService.jobHandler)
              )
            )
        }
        roundsView.getOrElse(Redirect(routes.LoginController.index)) // TODO message
    }

  /** File rules, the round's tab at `…/rounds/{id}/rules` (design D, step 5; task B2 of
    * docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md): for everyone who opened Round info, its builder and its
    * check (the round's contest's admins and organizers, root, a series grant's derived role: `canViewOrgInfo` as the
    * user in the round's contest, [[Secured.inContest]]); the round form for those who administer the round, as the
    * round form's own permission admitted them (its contest's admins, root, a series admin: [[Secured.administersRound]]),
    * and every section read for the others (an organizer: [[RoundRulesPage.forReader]], task B3). A juror, an
    * inactive membership and another contest's member get the 403 page (logged on `security.authz`), a missing round
    * the 404 page. A page GET: it switches the session to the round's contest. No origin and no Cancel: it is a tab
    * (question B7); its Save and the header's buttons land back on it with the Rounds page's filter.
    */
  def rules(id: Long): EssentialAction =
    withAuthOn(blocking)(rolePermission(RoundReviewController.ViewRoles, derived = true)) {
      sessionUser => implicit request =>
        // the round and its checks; the reader's page in the same read, the round form's after its reads of their own
        // (RoundController.formReadsBefore), in its page's read
        tx.read { implicit s =>
          Round.findById(id).map { round =>
            // a round of another of the user's contests opens in that contest
            val user = Secured.inContest(sessionUser, round.contestId)
            if (!user.canViewOrgInfo(round))
              Left(() =>
                onUnAuthorized(user, request, Secured.Denial.round(round, User.ADMIN_ROLES ++ User.ORG_COM_ROLES)))
            else if (Secured.administersRound(sessionUser, round)) Right((user, round))
            else {
              val read = rulesRead(sessionUser, user, round)
              Left(() => Secured.switchingContest(sessionUser, user)(read()))
            }
          }
        } match {
          case None                       => roundNotFound(sessionUser)
          case Some(Left(page))           => page()
          case Some(Right((user, round))) =>
            val before = formReadsBefore(user, Some(round.getId), round.contestId, None)
            Secured.switchingContest(sessionUser, user)(
              tx.read(implicit s =>
                roundForm(user, Some(round.getId), round.contestId, None, RoundController.newSubmitToken(), before))())
        }
    }

  /** File rules read, for one who sees the round's organizer info but does not administer it (an organizer): every
    * section read ([[RoundRulesPage.forReader]]), in the round's frame as on its other tabs. `sessionUser`: the user as
    * the action's builder passes them (a series grant's derived role: the header), `user` the same in the round's
    * contest.
    */
  private def rulesRead(sessionUser: User, user: User, round: Round)(implicit request: Request[AnyContent],
      session: DBSession): () => Result = {
    val rounds = Round.findByContest(round.contestId)
    val contest = ContestJuryJdbc.findById(round.contestId)
    val lineage = contest.map(RoundLineage.of(rounds, _))
    val filter = lineage.fold(RoundsFilter.fromRequest(request))(RoundsFilter.fromRequest(request).withLineage(_))
    val counts = RoundImageJdbc.statusCounts(round.getId)
    val reading = RoundPhases.readingWith(round, counts.getOrElse(RoundImageJdbc.Status.In, 0))
    val page = RoundRulesPage.forReader(round, rounds, reading, counts)
    // the round's header, File rules its own tab; its buttons where shown (an organizer is offered none), from the facts
    // the contest gives
    val frame = RoundViewers.of(sessionUser, round).flatMap { v =>
      RoundHeader.of(round, v, reading,
        Option.when(RoundHeader.factsNeeded(v, reading.phase))(contest.fold(
          RoundActionFacts.forHeader(round, reading.latestJob)
        )(RoundActionFacts.forHeader(_, reading.latestJob))),
        MenuTab.Rules, Some(RoundOrigin.Rules), filter)
    }.map(h =>
      RoundFrame.of(h, user, round, rounds, lineage, filter, Some(RoundFrame.Help.rulesRead),
        RoundFrame.Width.Form))
    () => Ok(views.html.round.rules.read(user, page, frame, filter))
  }

  /** Add round at `…/rounds/new` (design D, step 5): the new-round form of the contest, for its admins and root (the
    * round form's own permission). `submitToken`: the form's one-time token in the page's history entry
    * (round-form-token.js): once the form saved a round, Back or a reload lands on that round's File rules, never on the
    * stale form (UI-path plan §5 Q6); not saved yet, the form again with the same token; a token of another format, or
    * one no round of this contest holds but another round does, a fresh one. `topImages`: the new round's top N.
    */
  def newRound(contestId: Long, topImages: Option[Int], submitToken: Option[String] = None): EssentialAction =
    withAuthOn(blocking)(contestPermission(User.ADMIN_ROLES, Some(contestId), derived = true)) {
      user => implicit request =>
        val token = RoundController.validToken(submitToken)
        val before = formReadsBefore(user, None, contestId, None)
        // the token's round, then the form, in the page's read
        tx.read { implicit s =>
          token.flatMap(Round.findBySubmitToken).filter(_.contestId == contestId) match {
            case Some(saved) => () =>
                RoundController.toSavedRound(saved, messagesApi.preferred(request),
                  RoundFormDraft.saved(user.getId, contestId, None, token): _*)
            // a token no round holds (a deleted one's or another contest's: a fresh one)
            case None => roundForm(user, None, contestId, topImages,
                token.filterNot(Round.submitTokenTaken).getOrElse(RoundController.newSubmitToken()), before)
          }
        }()
    }

  /** The round form's page of GET [[rules]] (a round's) and [[newRound]] (a new round's with its token), in the page's
    * read, with [[formReadsBefore]]'s answers `before`: its render to run after the read.
    */
  private def roundForm(user: User, roundId: Option[Long], contestId: Long, topImages: Option[Int], token: String,
      before: (Option[String], Boolean))(implicit request: Request[AnyContent], session: DBSession): () => Result = {
    val rounds = Round.findByContest(contestId)

    // From the permission-checked contest's rounds: a round of another contest gets
    // the new-round form, not its settings.
    val round: Round = roundId
      .flatMap(id => rounds.find(_.id.contains(id)))
      .getOrElse(
        // a new round leaves out conflicts of interest unless unticked, and picks a top-N by
        // the default order unless another is chosen
        new Round(id = None, contestId = contestId, number = rounds.size + 1, excludeCoi = true,
          topBinaryOrder = Some(BinaryOrder.Default))
      )

    // a round's criteria; a new round's are those of the contest's latest round, if it has
    // some (U3), with its rating and half stars, unless criteria are turned off (CriteriaSwitch)
    val withCriteria = round.id match {
      case Some(id)                        => round.copy(criterionIds = RoundCriterion.idsOf(id))
      case None if !criteriaSwitch.enabled => round
      case None                            =>
        rounds.lastOption.filter(_.hasCriteria).fold(round) { previous =>
          round.copy(criterionIds = RoundCriterion.idsOf(previous.getId), rates = previous.rates,
            halfStar = previous.halfStar)
        }
    }
    // a top-N of 0 (a legacy round's stored 0, or ?topImages=0) is none: the form's field takes
    // at least 1, so the round's edit form would not save with it
    val withTopImages = withCriteria.copy(topImages = topImages.orElse(withCriteria.topImages).filter(_ > 0))

    // the form filled from the round as stored, and its jurors
    val html = roundFormRead(user, withTopImages, None, before._1, before._2, Some(rounds), None,
      submitToken = Option.when(withTopImages.id.isEmpty)(token),
      storedCriteria = withTopImages.id.map(_ => withTopImages.criterionIds))
    () => RoundController.formPage(Ok(html()))
  }

  /** The round form filled from `round` as stored (its GET's), with `jurors`: its recorded source, a round from before
    * sources were recorded the one its settings establish (previous rounds, an including category, else all contest
    * files: RoundSourceSnapshot.legacyMode); a saved list too long to post back (R6a, 100,000 lines) kept on the server,
    * not shown; its stored "Also add these files to the contest's files" (V123) shown ticked. `sourceList`: the saved
    * list's text ([[RoundSourceSnapshot.inputOf]], which reads in a read of its own), read by the caller before its read.
    */
  private def filledForm(round: Round, jurors: Seq[User], sourceList: Option[String])(implicit
      session: DBSession): Form[EditRound] = {
    val sourceMode = round.id.flatMap(id => DistributionSource.currentSource(id)).map(_._2)
      .orElse(round.id.flatMap(_ => RoundSourceSnapshot.legacyMode(round)))
    RoundController.withSavedList(
      editRoundForm.fill(EditRound(round, jurors.flatMap(_.id),
        None, sourceMode = sourceMode, sourceFileList = sourceList,
        toContest = RoundService.ToContest(list = round.alsoToContest))),
      sourceList)
  }

  /** The form a refused POST of File rules of a round given out shows ([[RoundRulesPage.Posted]], task B5): the round
    * as stored in every section, but the section that posted it, which shows what was posted with its errors (a stale
    * post, every section's posted fields); `form` itself otherwise.
    */
  private def shownForm(stored: Round, jurors: Seq[User], form: Form[EditRound], sourceList: Option[String])(
      implicit request: RequestHeader, session: DBSession): Form[EditRound] =
    request.attrs.get(RoundRulesPage.Posted).filter(_ => RoundEditState.givenOut(stored)).fold(form) { section =>
      val keep = RoundRulesPage.shownFields(section)
      val base = filledForm(stored.copy(topImages = stored.topImages.filter(_ > 0)), jurors, sourceList)
      def kept(k: String) = keep(k) || keep(k.takeWhile(_ != '['))
      base.copy(data = base.data.filterNot { case (k, _) => kept(k) } ++ form.data.filter { case (k, _) => kept(k) },
        errors = form.errors)
    }

  /** Renders the create/edit round page for `round` with the given (possibly
    * error-carrying) form. Shared by the GET handler and the failure paths of
    * [[saveRound]] so a failed create/redistribute comes back as the same form with
    * the entered values intact, not a redirect that drops them.
    *
    * The page does no expensive work: the number of new files is loaded on demand ([[newFilesCount]]); the jurors
    * are on "Jurors and voting" (RoundReviewController.jurors). `posted` None: the form filled from `round` as stored
    * (its GET's, [[filledForm]]).
    */
  private def roundFormView(
      user: User,
      round: Round,
      posted: Option[Form[EditRound]],
      knownRounds: Option[Seq[Round]] = None,
      knownJurors: Option[Seq[User]] = None,
      submitToken: Option[String] = None,
      storedCriteria: Option[Seq[Long]] = None,
      summaryHeading: Option[String] = None,
      waitKey: Option[String] = None,
      cutPicker: Option[CutPicker] = None
  )(implicit request: RequestHeader): Html = {
    val (sourceList, sourceAdmin) = formReadsBefore(user, round.id, round.contestId, posted)
    tx.read(implicit s =>
      roundFormRead(user, round, posted, sourceList, sourceAdmin, knownRounds, knownJurors, submitToken, storedCriteria,
        summaryHeading, waitKey, cutPicker))()
  }

  /** The round form's reads of their own, before the page's read: the saved list's text, for a form filled as stored
    * (its GET's, or a refused File rules section's others; [[RoundSourceSnapshot.inputOf]]), and whether the user may
    * edit the contest's rounds' sources ([[RoundSourcePreviewController.mayEditSourceIn]]: a series admin's check).
    */
  private def formReadsBefore(user: User, roundId: Option[Long], contestId: Long, posted: Option[Form[EditRound]])(
      implicit request: RequestHeader): (Option[String], Boolean) =
    (
      if (posted.isEmpty || request.attrs.get(RoundRulesPage.Posted).isDefined)
        roundId.flatMap(RoundSourceSnapshot.inputOf)
      else None,
      RoundSourcePreviewController.mayEditSourceIn(user, contestId))

  /** [[roundFormView]] in the page's read, with [[formReadsBefore]]'s answers: the page's reads, and its render to run
    * after the read.
    */
  private def roundFormRead(user: User, round: Round, posted: Option[Form[EditRound]], sourceList: Option[String],
      sourceAdmin: Boolean, knownRounds: Option[Seq[Round]] = None, knownJurors: Option[Seq[User]] = None,
      submitToken: Option[String] = None, storedCriteria: Option[Seq[Long]] = None,
      summaryHeading: Option[String] = None, waitKey: Option[String] = None, cutPicker: Option[CutPicker] = None)(
      implicit request: RequestHeader, session: DBSession): () => Html = {
    val contestId = round.contestId
    val (rounds, stored, edit, jurors, counts, reading, job, contest, form, waiting, waitFor, contestFileCount,
      linkPlan, coi, frame, rules) = {
      val rounds = knownRounds.getOrElse(Round.findByContest(contestId))
      // the round as saved (a refused save's `round` is the posted one)
      val stored = round.id.flatMap(id => rounds.find(_.id.contains(id)).orElse(Round.findById(id)))
      // which settings can change now, and why not: the one computation the Round info page reads too
      // (RoundEditState)
      val edit = stored.fold(RoundEditState(isNew = round.id.isEmpty, criteriaOff = !criteriaSwitch.enabled))(st =>
        RoundEditState.load(st, rounds, storedCriteria, criteriaEnabled = criteriaSwitch.enabled,
          sourceNote = SourcePreview.editable(st) && sourceAdmin))
      val jurors =
        knownJurors.getOrElse(round.id.fold(User.loadJurors(contestId))(User.findRoundJurors(_)).sorted)
      // its files by status, read once: the phase's matching files and the conflicts' section's disqualified ones
      val counts = stored.map(r => RoundImageJdbc.statusCounts(r.getId))
      // the stored round's phase, read once: the header's, and its latest distribution job the form's (the same read
      // as RoundService.distributionJob); a round whose stored row is gone, its job read alone
      val reading =
        for (st <- stored; c <- counts) yield RoundPhases.readingWith(st, c.getOrElse(RoundImageJdbc.Status.In, 0))
      val contest = ContestJuryJdbc.findById(contestId)
      val filled = posted.getOrElse(filledForm(round, jurors, sourceList))
      // a refused POST of File rules of a round given out: the section that posted it with what it posted, the others
      // as stored (task B5); a new round's form as its GET fills it: its upload-date rule at the contest's upload dates
      // where the contest has them, else at no date rule (design D §9, 11: the form's first value only; a form shown
      // again keeps what was posted, a saved round its own rule)
      val form = stored.fold(
        if (round.id.isEmpty && request.method == "GET" && contest.exists(_.uploadWindow.isDefined))
          filled.copy(data = filled.data.updated("uploadRule", UploadWindow.Contest))
        else filled
      )(shownForm(_, jurors, filled, sourceList))
      // the round's frame: its header and menu (round/menu, design D step 3), File rules current, read for the user
      // the action's builder passes (a series grant's derived role: RoundHeader.load), with the Rounds page's filter
      // the form keeps
      val frame = RoundController.formHeader(round, stored, user, RoundOrigin.filterOf(request), reading, contest)
      // File rules' sections, open or read by flow.RoundActions for the viewer (the user the action's builder
      // passes), from the facts the form read already
      val rules = for (st <- stored; r <- reading; v <- RoundViewers.of(user, st)) yield {
        RoundRulesPage.forForm(st, rounds, v, edit, RoundRulesPage.retired(contest, st), r, None,
          Option.when(r.phase != Phase.Matching)(counts.flatMap(_.get(RoundImageJdbc.Status.Dq)).getOrElse(0)),
          hasJurors = jurors.nonEmpty)
      }
      (rounds, stored, edit, jurors, counts, reading,
        reading.fold(round.id.flatMap(roundsService.distributionJob(_)))(_.latestDistribution),
        contest, form,
        // its files waiting for a juror (round-editing plan §7): "Also give out the N waiting files"; not those only
        // their author among the active jurors lacks, which the top-up skips (the workflow review's Q6)
        stored.flatMap(r => RoundReassign.waitingSplit(r)).map(_.waiting).filter(_ > 0),
        // refused to wait for another round's job (Q7): that job's live progress at the top
        RoundFormWait.of(form, contestId, waitKey),
        contest.map(c => ImageJdbc.countByContest(c)),
        ImageService.linkPlan(contestId),
        coiCounts(contestId, round.id),
        frame, rules)
    }
    () => {
      // New forms keep their token in the URL. A refused edit also needs a GET URL for reload. Both keep the Rounds
      // page's filter; neither takes an origin (File rules is a tab, Add round's Cancel goes to the Rounds page)
      val filter = RoundOrigin.filterOf(request)
      val resolveUrl = round.id match {
        case None => submitToken.map(t =>
            filter.addTo(
              routes.RoundController.newRound(contestId, RoundFormDraft.initialTopImages(request), Some(t)).url))
        case Some(id) if request.method == "POST" => Some(filter.addTo(routes.RoundController.rules(id).url))
        case _                                    => None
      }
      views.html.editRound(
        user,
        RoundFormErrors.placed(form),
        round.id.isEmpty,
        rounds,
        Some(contestId),
        jurors,
        jurorsMapping,
        contestsController.regions(contestId),
        contestSpecialNominations(contestId),
        submitToken,
        job,
        Some(coi),
        RoundFormState(
          edit = edit,
          waiting = waiting,
          // the round's frame, read above: the bar of rounds, each its File rules, from the contest's rounds and the
          // contest read above; the tab's help line. A new round's: its three steps, no bar
          frame = frame.map { h =>
            val help = Some(RoundFrame.Help.rules(newRound = round.id.isEmpty))
            stored.fold(RoundFrame.withoutBar(h, help, RoundFrame.Width.Form))(s =>
              RoundFrame.of(h, user, s, rounds, contest.map(RoundLineage.of(rounds, _)), filter, help,
                RoundFrame.Width.Form))
          },
          resolveUrl = resolveUrl,
          waitFor = waitFor,
          summaryHeading = summaryHeading,
          cutPicker = cutPicker,
          contestFileCount = contestFileCount,
          contest = contest,
          storedUpload = stored.flatMap(_.uploadWindow),
          // File rules' sections, read above; a read section's source line read only then (the source's summary reads in a
          // read of its own)
          rules = rules.map(page =>
            if (page.open(RoundRulesPage.Files)) page
            else page.copy(source = RoundSourceSnapshot.summariesFor(Seq(page.round)).get(page.round.getId))),
          posted = request.attrs.get(RoundRulesPage.Posted),
          // "Also add these files to the contest's files": what it would do to the contest's files (Q9), and whether the
          // round has it on already (no confirmation asked then)
          toContest = Some(RoundController.ToContestView(linkPlan, stored.exists(_.alsoToContest))))
      )
    }
  }

  /** A refused save's page: the round form again through [[roundFormView]] (its mode, menus and
    * jurors as on its GET), answered 400, logged as `form_refused` ([[FormRefusal]]).
    */
  private[controllers] def refusedForm(user: User, round: Round, form: Form[EditRound], submitToken: Option[String],
      cutPicker: Option[CutPicker] = None)(implicit
      request: RequestHeader): Result = {
    val placed = RoundFormErrors.placed(RoundController.labelErrors(form, round)(messagesApi.preferred(request)))
    RoundController.formPage(FormRefusal.badRequest(RoundController.FormId, user, Some(round.contestId), round.id,
      placed)(roundFormView(user, round, Some(placed), submitToken = submitToken, cutPicker = cutPicker)))
  }

  /** The round form's cut list (regional winners plan §10.4, place 1; one control, decided 2026-11-26; loaded
    * in place, decided 2026-11-26: no "Choose N" button, no page without scripts): the form, posted here by
    * round-form's cut-list.js when a previous round is chosen, when the form opens with one, and when a
    * filter that ranks the files changes, gets back the cut box (round/edit/topNBox, an HTML fragment) with
    * the control listing every valid cut of its previous rounds' files ("N / score"), the candidate cuts
    * labelled, and the cut it holds (a top N, a threshold, or a legacy round's both) preselected or
    * explained ([[services.CutPicker.holding]]). Saves nothing (the form's Save does, checking the cut
    * again). The posted contest's admins (and root) only; an existing round only while its filters are
    * edited (held in review for a re-apply). Checked as the user in the contest the request is about, as the save
    * ([[RoundController.contestOfSave]]: an existing round's own contest as stored, a new round's posted one), so an
    * admin of two contests whose session is in the other one gets the cut box as from the round's contest; a posted
    * contest other than an existing round's is refused. A script's endpoint ([[withAuthJsonOn]]): signed out a JSON
    * 401, a denial a JSON 403 (logged for the session's user), a missing round a JSON 404, a round whose filters
    * aren't edited a JSON 409 with its message; never switches the session's contest. On the blocking pool.
    */
  def cutList(): EssentialAction =
    withAuthJsonOn(blocking, Some(RoundSourceController.MaxFormBytes))(rolePermission(User.ADMIN_ROLES, derived = true)) {
      sessionUser => implicit request =>
        val bound = editRoundForm.bindFromRequest()
        val contestId = bound.data.get("contest").flatMap(_.toLongOption)
        val roundId = bound.data.get("id").flatMap(_.toLongOption)
        val data = bound.data.map { case (k, v) => k -> Seq(v) }
        val user = RoundController.contestOfSave(data).fold(sessionUser)(Secured.inContest(sessionUser, _))
        RoundController.roundOfOtherContest(data) match {
          // a stored round posted with another contest: the round's own denial first, as the save's
          case Some(stored) =>
            onUnAuthorizedJson(sessionUser, request,
              Secured.Denial.round(stored, User.ADMIN_ROLES).copy(reason = Some("round_in_other_contest")))
          case None if !contestPermission(User.ADMIN_ROLES, contestId)(user) =>
            onUnAuthorizedJson(sessionUser, request, Secured.Denial.contest(contestId, User.ADMIN_ROLES))
          case None => (contestId, roundId) match {
              case (None, _)         => Secured.jsonError(BAD_REQUEST, "invalid", Some(user))
              case (Some(cid), None) =>
                val number = bound.data.get("number").flatMap(_.toLongOption).getOrElse(0L)
                // the cut ranks the previous rounds' files whatever this round's rating: one the form would refuse (Rating
                // with the box empty or out of range) taken as yes/no, so the picker stays
                cutBox(user, new Round(id = None, contestId = cid, number = number),
                  EditRound.withRating(bound, Round.binaryRound.id), skipDqOf = None)
              case (Some(cid), Some(id)) =>
                // the round, and for its admins in its contest whether it is being set up, in one read before the
                // ranking (which may read Commons)
                tx.read { implicit s =>
                  Round.findById(id).map(stored =>
                    (stored, adminOfRound(user, stored) && stored.contestId == cid && RoundService.reapplyable(stored)))
                } match {
                  case None => Secured.jsonError(NOT_FOUND, "round_not_found", Some(user))
                  case Some((stored, _)) if !adminOfRound(user, stored) =>
                    onUnAuthorizedJson(sessionUser, request, Secured.Denial.round(stored, User.ADMIN_ROLES))
                  case Some((stored, _)) if stored.contestId != cid =>
                    onUnAuthorizedJson(sessionUser, request,
                      Secured.Denial.round(stored, User.ADMIN_ROLES).copy(reason = Some("round_in_other_contest")))
                  // its filters aren't edited (started, voted, or with a job): no N to choose. A distributed round's
                  // are, on its source edit page (R2b, RoundSourcePreviewController), for its real admins (the
                  // page's rule, Secured.realAdminOf) while it is distributed
                  case Some((stored, reapplyable))
                      if !reapplyable &&
                        !(RoundController.sourcePreviewPosted(request) && SourcePreview.editable(
                          stored) &&
                          Secured.realAdminOf(user, Some(stored.contestId))) =>
                    Conflict(Json.obj("error" -> "not_editable",
                      "message" -> messagesApi.preferred(request)("top.n.not.editable",
                        RoundLabel.of(stored)(messagesApi.preferred(request)))))
                  // a re-apply's ranking skips the round's disqualified files, as its fill does (D17)
                  // (a rating the form would refuse taken as the stored one, as for a new round)
                  case Some((stored, _)) =>
                    cutBox(user, stored, EditRound.withRating(bound, stored.rates.id), skipDqOf = Some(id))
                }
            }
        }
    }

  /** [[cutList]]'s fragment: the cut box of the posted form, with its picker, or with why there is none
    * (no previous round; the form's own errors, which a save shows; a refusal), never raw text.
    */
  private def cutBox(user: User, shown: Round, bound: Form[EditRound], skipDqOf: Option[Long])(implicit
      request: Request[AnyContent]): Result = {
    val (form, picker) = cutPickerOf(user, shown, bound, skipDqOf)
    RoundController.formPage(Ok(views.html.round.edit.topNBox(form, picker,
      formInvalid = bound.hasErrors)))
  }

  /** The posted form's picker, with the cut it holds preselected or explained, or the form with the error
    * that says why there is none: the form's own errors (no picker); no previous round (`top.n.no.previous`);
    * the rounds to leave out refused; Commons not answering for a category filter; another refusal.
    */
  private def cutPickerOf(user: User, shown: Round, bound: Form[EditRound], skipDqOf: Option[Long])(implicit
      request: Request[AnyContent]): (Form[EditRound], Option[CutPicker]) =
    bound.value match {
      // the form's own errors, as a save would show them: fixed first
      case None => (bound, None)
      // no previous round: nothing to rank (no query); the box says to choose one
      case Some(edit) if edit.round.previousIds.isEmpty => (bound, None)
      case Some(edit)                                   =>
        // without a top N the form binds no order: the order chosen in the form ranks a yes/no source
        // ranked by the posted upload-date rule (V121), as the save's check and the fill rank; one the save
        // would refuse ranks without it (the save shows why)
        val round = edit.round.copy(id = shown.id,
          topBinaryOrder = BinaryOrder.ofForm(bound.data.get("topBinaryOrder")),
          uploadWindow = if (edit.uploadShown)
            EditRound.uploadWindowOf(edit.uploadChoice, ContestJuryJdbc.findById(shown.contestId)).toOption.flatten
          else shown.uploadWindow)
        try {
          roundsService.cutPicker(round, None, skipDqOf, includeVoteChoices = true) match {
            case None        => (bound.withError("topImages", "top.n.no.previous"), None)
            case Some(found) =>
              // the cut the form holds: preselected, or explained with a pick required
              val held = found.copy(heldThreshold = RoundController.CutParams.heldRate(request))
                .holding(round.topImages, round.prevMinAvgRate, RoundController.CutParams.keep(request))
              // after the ranking (which may read Commons), one read: an existing round's N chosen before, warned if
              // its previous rounds' votes changed since (the latest entry that has it, however many entries of the
              // jury's changes followed it), and the previous round whose rating view the cuts may link to, by the
              // settings and the viewer, with the data the links need
              val (basis, linked) = tx.read { implicit s =>
                (shown.id.flatMap(id => ContestChangeJdbc.latestTopImagesBasis(shown.contestId, id)),
                  cutLinkable(user, round, held).filter(_ => roundsService.cutViewable(round, held, skipDqOf)))
              }
              val picker = held.copy(changedSince = basis.exists(held.differsFrom))
              (bound, Some(linked.fold(picker)(withCutLinks(picker, _, TileBatch.of(request, user)))))
          }
        } catch {
          // the rounds to leave out refused (V95): their message, in the page's language, as a save shows it
          case refused: RoundDistributionHandler.ExcludeRoundsRefused =>
            logger.warn(s"Round form: no candidate cuts: ${refused.text}")
            (
              bound.withError("topImages", refused.refusal.key,
                RoundLabel.relabel(refused.refusal.key,
                  refused.refusal.args, RoundController.labelRoundsAfter(shown))(messagesApi.preferred(request)): _*),
              None)
          // Commons didn't give the category filter's files
          case unavailable: RoundDistributionHandler.CategoryFilesUnavailable =>
            logger.warn(s"Round form: no candidate cuts: ${unavailable.getMessage}")
            (bound.withError("topImages", RoundController.CommonsUnavailableKey), None)
          case NonFatal(e) =>
            RoundController.refusal(e) match {
              case Some(text) =>
                logger.warn(s"Round form: no candidate cuts: $text")
                (bound.withError("topImages", "top.n.failed", text), None)
              case None =>
                val reference = Secured.newReference()
                logger.error(s"Round form: no candidate cuts ref=$reference", e)
                (bound.withError("topImages", "top.n.failed.reference", reference), None)
            }
        }
    }

  /** The previous round whose rating view the picker's cuts may link to, before the data: the settings first
    * ([[services.CutPicker.viewable]]), then the viewer, who must see other jurors' votes there: not a juror of that
    * round while it is open (the conflict-of-interest rule, GalleryService.othersVotesVisible). The links need the data
    * too: that view shows the same cut between the same files ([[services.RoundService.cutViewable]], a count over the
    * round's votes), read by the caller. The picker's own scores are aggregates, shown to every admin of the round; the
    * rating view shows each juror's votes.
    */
  private def cutLinkable(user: User, round: Round, picker: CutPicker)(implicit session: DBSession): Option[Round] =
    picker.ranking.prevRounds match {
      case Seq(prev)
          if prev.id.isDefined && CutPicker.viewable(round, picker.ranking) &&
            GalleryService.othersVotesVisible(Secured.inContest(user, prev.contestId), prev) =>
        Some(prev)
      case _ => None
    }

  /** The picker with each cut's link to `prev`'s rating view ([[cutLinkable]], its data read). */
  private def withCutLinks(picker: CutPicker, prev: Round, batch: Option[Int]): CutPicker =
    picker.copy(links =
      picker.options.map(n => n -> CutPickerLinks.viewUrl(prev.getId, picker.ranking.order, n, batch)).toMap)

  /** The picker with its cuts' links where the viewer may follow them ([[cutLinkable]]), the rule and their data
    * read in a read of its own (a refused save's form, after its ranking).
    */
  private def linkedPicker(user: User, round: Round, picker: CutPicker, skipDqOf: Option[Long])(implicit
      request: RequestHeader): CutPicker =
    tx.read(implicit s => cutLinkable(user, round, picker).filter(_ => roundsService.cutViewable(round, picker, skipDqOf)))
      .fold(picker)(withCutLinks(picker, _, TileBatch.of(request, user)))

  /** [[RoundController.checkCut]] with this controller's service. */
  private def checkCut(round: Round, skipDqOf: Option[Long], uploadSaveAnyway: Boolean = false)(implicit
      request: Request[AnyContent]): (Round, Option[JsObject]) =
    RoundController.checkCut(roundsService, round, skipDqOf, uploadSaveAnyway)

  /** "Give out the files" of a round given out that resumed its failed distribution waiting for its Retry instead of
    * what it listed (task B5's second fix round, G2): a distribution started by the press, so 200, File rules again with
    * New and extra files headed "Round N: its failed distribution was resumed instead:" and why each asked part wasn't
    * applied (`form`'s errors), its list kept in the form to send again.
    */
  private def distributionResumedForm(user: User, round: Round, form: Form[EditRound])(
      implicit request: RequestHeader): Result =
    RoundController.formPage(Ok(roundFormView(user, round, Some(form),
      summaryHeading = Some(messagesApi.preferred(request)("round.new.files.resumed",
        RoundLabel.of(round)(messagesApi.preferred(request)))))))

  /** The form after a saved edit whose "Distribute new files" (or list, or top-up) was refused: the
    * round form again, headed "Round N is saved. Its new files weren't distributed:", not "Nothing
    * was saved"; answered 400, logged as `distribution_refused` (not `form_refused`: the settings
    * were saved), the result marked as recorded. `waitKey`: a wait for another round's job, whose
    * progress the form shows (Q7).
    */
  private def distributionRefusedForm(user: User, round: Round, form: Form[EditRound], waitKey: Option[String])(implicit
      request: RequestHeader): Result = {
    val messages = messagesApi.preferred(request)
    RoundController.formPage(FormRefusal.refused(RoundController.FormId, user, Some(round.contestId), round.id,
      form.errors.map(FormRefusal.messageKey) ++ waitKey, event = FormRefusal.DistributionRefused)(
      BadRequest(roundFormView(user, round, Some(form),
        // "Give out the files" of a round given out saved nothing else (task B5): its own heading
        summaryHeading = Some(messages(
          if (request.attrs.get(RoundRulesPage.Posted).contains(RoundRulesPage.NewFiles))
            "round.new.files.not.given"
          else "round.saved.not.distributed",
          RoundLabel.of(round)(messages))), waitKey = waitKey))))
  }

  /** The round form's conflicts of interest: the contest's files that are, the round's too
    * for an existing round, and the contest's files without a stored author.
    */
  private def coiCounts(contestId: Long, roundId: Option[Long])(implicit session: DBSession): CoiCounts = {
    // the contest's people and their files
    val members = CoiMembers.forContest(contestId)
    ContestJuryJdbc.findById(contestId).flatMap(_.categoryId).fold(CoiCounts(0, None, 0L)) { categoryId =>
      val round = roundId.flatMap(Round.findById(_))
      CoiCounts(CoiMembers.files(categoryId, members).size, roundId.map(CoiMembers.roundFiles(_, members).size),
        CoiMembers.filesWithoutAuthor(categoryId), excluded = round.exists(_.excludeCoi),
        refused = round.exists(r => r.distributing || r.freezeCount > 0))
    }
  }

  /** The round form's "Leave out conflicts of interest" saved for an existing round. Ticked on a round that didn't leave
    * them out: queues a `round_conflicts` job of its conflict-of-interest files as they are now
    * ([[services.distribution.RoundConflictsService.queueIn]]: on a round open or stopped, not being set up, held or
    * frozen, nothing half applied), which disqualifies them a window at a time, keeping their votes aside, an open round
    * paused for its jurors meanwhile (part 3 of docs/plans/2026-12-06-disqualify-open-round.md), and leaves them out of
    * its later distributions (the flag). On a round frozen for another round's job only the flag is set, for any admin;
    * with a job on its key, or being set up, nothing (the flag neither). An admin or root who judges the open round is
    * answered as one who does not (the maintainer, 2026-12-10).
    * Ticked on a round that already leaves them out: nothing, so a file
    * requalified on the round's Disqualified tab of Matching files stays (review finding 2); later matches are
    * disqualified there. Unticked: stops leaving them out; files disqualified stay so, later distributions may add the
    * others.
    *
    * Its writes, in the edit's transaction under the round's lock, decided by the round's flag as read there: the job
    * queued, or why not (in the tab's words), if it was asked ([[leaveOutConflictsDone]] after the commit).
    */
  private def leaveOutConflictsIn(stored: Round, exclude: Boolean, user: User)(implicit
      session: DBSession
  ): Option[Either[JobError, Job]] = {
    val roundId = stored.getId
    val excluding = Round.findById(roundId).exists(_.excludeCoi)
    if (!exclude) {
      if (excluding) Round.writeExcludeCoi(roundId, excludeCoi = false)
      None
    } else if (excluding) None
    else {
      // the job, and the flag under the round's lock unless a job holds its key or it is being set up
      Some(conflicts.leaveOutIn(user, stored))
    }
  }

  /** After the commit of [[leaveOutConflictsIn]]: the job started, and the flash messages to show. */
  private def leaveOutConflictsDone(stored: Round, outcome: Option[Either[JobError, Job]])(
      implicit
      messages: Messages
  ): Seq[(String, String)] = {
    val roundId = stored.getId
    // the round's conflicts, read only where a message counts them (the files weren't disqualified): after the commit
    def inRound = tx.read(implicit s => CoiMembers.roundFiles(roundId, CoiMembers.forContest(stored.contestId)))
    outcome match {
      case None             => Nil
      case Some(Right(job)) =>
        conflicts.started(job)
        Seq("success" -> (messages("coi.disqualified", RoundConflictsHandler.askedOf(job),
          RoundLabel.of(stored)(messages)) +
          RoundConflictsService.pausedNote(stored)(messages)))
      // refused before the flag was set: said whether or not the round has conflicts
      case Some(Left(e)) if e.key == "coi.action.busy" || e.key == "coi.action.setup" =>
        Seq("error" -> messages("coi.remove.distributing", RoundLabel.of(stored)(messages)))
      // the flag is set, and a later save changes nothing: the Disqualified tab of the round's Matching files disqualifies
      // them once the other round's job has finished; the Rounds page follows the message with its link to the tab
      // (`coiRound`), the round's other pages (where a save may land) with nothing: their header has its Matching files tab
      case Some(Left(e)) if e.key == "coi.disqualify.frozen" =>
        if (inRound.isEmpty) Nil
        else Seq("error" -> messages("coi.disqualify.frozen", RoundLabel.of(stored)(messages)),
          "coiRound" -> roundId.toString)
      // no conflict in the round: the flag set, nothing to say
      case Some(Left(_)) => Nil
    }
  }

  /** The number of files "Distribute new files" would add to the round, as JSON
    * `{"count": n}`: the distribution's own windows and filters, read only (which may
    * query Commons), so it runs only when the organizer asks for it. Off the request
    * threads: on one thread of its own ([[RoundController.countContext]]), so a few
    * counts at once queue there instead of holding the blocking dispatcher. Errors are
    * JSON too (Commons not giving a category filter's files: 503 with the page's message), and the
    * request never switches the session's contest.
    */
  def newFilesCount(id: Long): EssentialAction =
    Action.async { request =>
      implicit val ec: ExecutionContext = blocking
      Future(userFromRequest(request)).flatMap {
        case None       => Future.successful(Unauthorized(Json.obj("error" -> "unauthenticated")))
        case Some(user) =>
          Future(Round.findById(id)).flatMap {
            case None => Future.successful(Secured.jsonError(NOT_FOUND, "round_not_found", Some(user))(request))
            case Some(round) if !adminOfRound(user, round) =>
              Future.successful(onUnAuthorizedJson(user, request, Secured.Denial.round(round, User.ADMIN_ROLES)))
            case Some(round) =>
              Future {
                val found = roundsService.newFilesDetail(round.getId)
                val m = messagesApi.preferred(request)
                // candidates with no recorded upload time yet (V121): the fill looks them up first, so it may
                // take some of them; a Commons category's count is of its last reading, not of Commons now
                // (R6b, review F52): each said beside the count
                val notes = Seq(
                  Option.when(found.unchecked > 0)(m(RoundController.UploadUncheckedCountKey, found.unchecked)),
                  RoundSourceSnapshot.categoryCountBasis(round.getId).map {
                    case Right(Some(at)) =>
                      m(RoundController.CategoryReadCountKey, RoundController.ReadAtFormat.format(at))
                    case Right(None) => m(RoundController.CategoryReadCountKey + ".untimed")
                    case Left(RoundSourceSnapshot.Reading.Underway) =>
                      m(RoundController.CategoryReadCountKey + ".reading")
                    case Left(_: RoundSourceSnapshot.Reading.Failed) =>
                      m(RoundController.CategoryReadCountKey + ".failed")
                    case Left(_) => m(RoundController.CategoryReadCountKey + ".unread")
                  }).flatten
                Ok(Json.obj("count" -> found.count) ++
                  (if (notes.isEmpty) Json.obj() else Json.obj("note" -> notes.mkString(" "))))
              }(RoundController.countContext)
                .recover {
                  // Commons didn't give the category filter's files: said, in the page's language
                  // (the line's path names the round; the failure is logged with it)
                  case unavailable: RoundDistributionHandler.CategoryFilesUnavailable =>
                    Secured.jsonError(SERVICE_UNAVAILABLE, "commons", Some(Secured.inContest(user, round.contestId)),
                      Json.obj("message" -> messagesApi.preferred(request)(RoundController.CountCommonsUnavailableKey)),
                      Some(unavailable))(request)
                }
          }
      }
    }

  /** Runs `f` with the round if `user` administers its contest: the round is loaded
    * once, for the permission check and the action. Checked in the round's contest, which
    * may be another of the user's than the session's; the session stays as it is.
    */
  private def withAdminRound(
      user: User,
      roundId: Long,
      notFound: => Result,
      request: RequestHeader
  )(f: Round => Result): Result =
    Round.findById(roundId) match {
      case None                                     => notFound
      case Some(round) if adminOfRound(user, round) => f(round)
      case Some(round) => onUnAuthorized(user, request, Secured.Denial.round(round, User.ADMIN_ROLES))
    }

  private def roundNotFound(user: User)(implicit request: Request[AnyContent]): Result =
    NotFound(views.html.errorPage(Some(user), "error.title", "error.round.not.found"))

  /** Whether `user` administers the round's contest, as an active member of it
    * ([[Secured.administersRound]], which the statistics page's pause button shows by too).
    */
  private def adminOfRound(user: User, round: Round): Boolean = Secured.administersRound(user, round)

  /** The Main track's name in each of the app's languages: typed as a track label, it is "Main"
    * (round lineage decision 4), as the pages show it in the viewer's language.
    */
  private lazy val trackMainNames: Seq[String] =
    controllerComponents.langs.availables.map(lang => messagesApi("round.track.main")(lang)).distinct

  def contestSpecialNominations(contestId: Long): Seq[SpecialNomination] = RoundController.specialNominations(contestId)

  /** The round form's save. A new-round form's token that already saved a round is checked first,
    * before the form is validated (UI-path plan §5 Q6): its round's Edit page, never a second round
    * nor a refusal of the stale form ([[savedAgain]]). A refused save comes back as the same form
    * ([[refusedForm]]: its mode, menus and jurors as on its GET, every error listed at the top and
    * at its field, the sections with an error open), logged as `form_refused`.
    */
  def saveRound(): EssentialAction =
    withAuthOn(blocking,
      parser = Some(formFiles(RoundSourceController.MaxFormBytes, onUnAuthenticated,
        RoundController.uploadedFields)))(
      rolePermission(User.ADMIN_ROLES, derived = true)) { user => implicit request =>
      // a form only (FormFileParser gives a url-encoded or a multipart form as url-encoded fields): any other body
      // (JSON, text, none) refused before anything of it is read, so that every reader of the save (its section and
      // round, the binding, the token, re-apply, the filter) reads the one map
      if (!FormFileParser.isForm(request)) RoundController.notAForm(user, request)
      else {
        // an uploaded CSV file (R6a): its rows as the list box's text, or its refusal at the list; a round's saved list read
        // for those who administer it, checked in its own contest (the session's may be another of theirs)
        def withList = RoundController.withUploadedList(request,
          id =>
            Round.findById(id).filter(adminOfRound(user, _))
              .flatMap(r => RoundSourceSnapshot.inputOf(r.getId)))
        // the token's round first, before anything is bound (a read of its own: the save's own reads follow the binding)
        tx.read(implicit s =>
          RoundController.submitToken(request).flatMap(t => Round.findBySubmitToken(t).map(t -> _))) match {
          // hashed as its save hashed it: an uploaded file's rows as the list box's text
          case Some((token, saved)) => savedAgain(user, token, saved)(withList._1)
          case None                 =>
            val (listed, refusal) = withList
            // a long list parsed once by the form's checks, the service's and the save (R6a)
            RoundSourceSnapshot.withParseMemo(sectionOrSave(user, refusal)(listed))
        }
      }
    }

  /** A POST of File rules: of a round given out, one of its sections' forms (`section`: [[RoundRulesPage.SavedFields]];
    * task B5 of docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md), which changes that section's fields only, every
    * other setting as stored, whatever else it posts; without a known section (an old tab of the one form, the setup's
    * form posted after the round was given out), File rules again with the reason, nothing saved ([[stalePost]]). A
    * round being set up or created: its one form, as before ([[bindAndSave]]), a posted section ignored. The save's
    * permission first in each: the round's contest's admins and root, checked as the user in the round's contest
    * ([[Secured.administersRound]], [[Secured.inContest]]: an admin of two contests whose session is in the other one
    * saves as from the round's contest), the session's contest never switched (a POST). A section naming no round: the
    * 404 page.
    */
  private def sectionOrSave(user: User, listRefusal: Option[RoundListCsv.Refused])(implicit
      request: Request[AnyContent]): Result = {
    val data = request.body.asFormUrlEncoded.getOrElse(Map.empty[String, Seq[String]])
    val section = RoundRulesPage.postedSection(data)
    val found = data.get("id").flatMap(_.headOption).flatMap(_.trim.toLongOption).flatMap(Round.findById(_))
    // `f` with the user in the round's contest, as its File rules' GET has them
    def administered(stored: Round)(f: (User, Round) => Result): Result =
      if (!adminOfRound(user, stored))
        onUnAuthorized(user, request, Secured.Denial.contest(Some(stored.contestId), User.ADMIN_ROLES))
      else withAdminRound(user, stored.getId, roundNotFound(user), request)(r =>
        f(Secured.inContest(user, r.contestId), r))
    (found.filter(RoundEditState.givenOut), section) match {
      case (Some(stored), Some(s))          => administered(stored)(saveSection(_, _, s, data, listRefusal))
      case (Some(stored), None)             => administered(stored)(stalePost(_, _, data))
      case (None, Some(_)) if found.isEmpty => roundNotFound(user)
      case _                                => bindAndSave(user, listRefusal)
    }
  }

  /** One section of File rules of a round given out saved ([[sectionOrSave]]): refused first where flow.RoundActions
    * refuses the section's action for the user (RoundRulesPage, the page's own answer: File rules again, 400, the reason
    * in the section, nothing saved); else the round form's save ([[bindAndSave]]) of the round as stored, but this
    * section's posted fields (an unticked box, which posts nothing, unticked), with its own checks under the round's lock.
    */
  private def saveSection(user: User, stored: Round, section: String, data: Map[String, Seq[String]],
      listRefusal: Option[RoundListCsv.Refused])(implicit request: Request[AnyContent]): Result = {
    val posted = request.addAttr(RoundRulesPage.Posted, section)
    val fields = RoundRulesPage.SavedFields(section)
    val own = data.collect { case (k, v +: _) if fields(k) => k -> v }
    val bound = editRoundForm.bind(RoundController.storedFields(stored).filterNot { case (k, _) => fields(k) } ++ own)
    rulesPage(user, stored).flatMap(_.sections.get(section)) match {
      case Some(Availability.Offered) => bindAndSave(user, listRefusal, Some(section), Some(bound))(posted)
      case answer                     =>
        val key = answer.collect { case Availability.Refused(k) => k }.getOrElse("error.invalid")
        RoundController.formPage(
          FormRefusal.refused(RoundController.FormId, user, Some(stored.contestId), stored.id, Seq(key))(
            BadRequest(roundFormView(user, stored, Some(bound))(posted))))
    }
  }

  /** A POST of File rules of a round given out that names none of its sections ([[sectionOrSave]]): File rules again,
    * 400, logged as `form_refused`, with the reason ([[RoundRulesPage.Stale]], `round.rules.stale`), nothing saved, what was
    * posted shown in the sections it belongs to.
    */
  private def stalePost(user: User, stored: Round, data: Map[String, Seq[String]])(
      implicit request: Request[AnyContent]): Result = {
    val posted = editRoundForm.bindFromRequest()
    RoundController.formPage(FormRefusal.refused(RoundController.FormId, user, Some(stored.contestId), stored.id,
      Seq(RoundRulesPage.StaleKey))(
      BadRequest(roundFormView(user, stored, Some(editRoundForm.copy(data = posted.data, errors = Nil)))(
        request.addAttr(RoundRulesPage.Posted, RoundRulesPage.Stale)))))
  }

  /** File rules of a round given out again after its Which files' "Preview the change" was refused
    * (RoundSourcePreviewController.preview; task B5): the section with what was posted and its errors (`form`, the
    * preview's binding), the cut's picker where a top N was refused; every other section as stored.
    */
  private[controllers] def filesRefused(user: User, stored: Round, form: Form[EditRound],
      cutPicker: Option[CutPicker])(
      implicit request: RequestHeader): Html =
    roundFormView(user, stored, Some(form), cutPicker = cutPicker)(
      request.addAttr(RoundRulesPage.Posted, RoundRulesPage.Files))

  /** File rules' sections of `stored` for `user` as its GET reads them (the facts each section's action looks at). */
  private def rulesPage(user: User, stored: Round): Option[RoundRulesPage] = {
    // whether the user edits the round's source, before the read: a series admin's check reads on its own
    val sourceNote = RoundSourcePreviewController.editsSource(user, stored)
    // the facts in one read: the contest's rounds, the round's state, its phase, the viewer and whether it has jurors
    tx.read { implicit s =>
      val rounds = Round.findByContest(stored.contestId)
      val edit =
        RoundEditState.load(stored, rounds, criteriaEnabled = criteriaSwitch.enabled, sourceNote = sourceNote)
      val reading = RoundPhases.reading(stored)
      RoundViewers.of(user, stored).map(v =>
        RoundRulesPage.forForm(stored, rounds, v, edit,
          RoundRulesPage.retired(None, stored), reading, None, None,
          hasJurors = User.findRoundJurors(stored.getId).nonEmpty))
    }
  }

  /** A new-round form posted again after it saved a round (Back and Save, a double click): no second
    * round, and the posted changes not applied; to that round's Edit page with "Round N is saved. You
    * can change its settings here." A failed distribution of it is resumed, as before. Logged as
    * `resubmit_dropped`, with whether the posted form was the one saved (`same`, a double click) or
    * not (`changed`: edits dropped), from [[RoundController.SavedForms]].
    */
  private def savedAgain(user: User, token: String, saved: Round)(implicit request: Request[AnyContent]): Result =
    if (!adminOfRound(user, saved)) onUnAuthorized(user, request, Secured.Denial.round(saved, User.ADMIN_ROLES))
    else {
      val messages = messagesApi.preferred(request)
      // a resumed distribution refused (a round leaving out its files is being filled): said on the page
      val again: Either[String, RoundService.Resubmitted] =
        try Right(roundsService.resubmit(saved))
        catch {
          case e: IllegalArgumentException if RoundController.refusal(e).isDefined =>
            Left(RoundController.refusal(e).get)
        }
      val distribution = again.fold(_ => "refused",
        r =>
          if (r.resumed) "resumed"
          else if (r.givenUp) "given_up" else if (r.job.exists(_.isActive)) "running" else "none")
      val same = RoundController.SavedForms.same(token, RoundController.postedHash(request))
      FormRefusal.logger.warn(FormRefusal.resubmitLine(Secured.newReference(), RoundController.FormId, user,
        saved.contestId, saved.getId, if (same) "same" else "changed", distribution))
      val problem = again.fold(text => Some(text),
        r =>
          Option.when(r.givenUp)(messages("round.distribute.attempts", RoundLabel.of(saved)(messages), r.reference)))
      val receipt =
        if (same && problem.isEmpty) RoundFormDraft.saved(user.getId, saved.contestId, None, Some(token)) else Nil
      RoundController.toSavedRound(saved, messages, (problem.map("error" -> _).toSeq ++ receipt): _*)
    }

  /** The round form's save of a round set up or created, or of a section ([[sectionOrSave]]). Every check and write
    * runs as the user in the contest the save is about ([[RoundController.contestOfSave]]: an existing round's own
    * contest as stored, a new round's posted one), as the round's GET has them, whatever the session's current contest:
    * an admin of two contests whose session is in the other one saves as from the round's contest, the session's
    * contest never switched (a POST). A stored round posted with another contest is refused first, with the round's
    * own denial (`round_in_other_contest`, [[RoundController.roundOfOtherContest]]); the posted contest is then checked.
    * Denials are logged for `caller`: on the one form's path the session's user (the line's current contest the
    * session's); on a section's path ([[saveSection]]) the user already in the round's contest, whose posted contest is
    * the stored round's, so its line's current contest is the round's.
    */
  private def bindAndSave(caller: User, listRefusal: Option[RoundListCsv.Refused] = None, section: Option[String] = None,
      sectionForm: Option[Form[EditRound]] = None)(implicit
      request: Request[AnyContent]): Result = {
    val data = sectionForm.fold(request.body.asFormUrlEncoded.getOrElse(Map.empty[String, Seq[String]]))(
      _.data.map { case (k, v) => k -> Seq(v) })
    RoundController.roundOfOtherContest(data) match {
      case Some(stored) =>
        onUnAuthorized(caller, request,
          Secured.Denial.round(stored, User.ADMIN_ROLES).copy(reason = Some("round_in_other_contest")))
      case None =>
        saveAs(caller, RoundController.contestOfSave(data).fold(caller)(Secured.inContest(caller, _)), listRefusal,
          section, sectionForm)
    }
  }

  /** [[bindAndSave]]'s save, every check and write as `user` (in the save's contest), denials logged for `sessionUser`
    * (its `caller`).
    */
  private def saveAs(sessionUser: User, user: User, listRefusal: Option[RoundListCsv.Refused], section: Option[String],
      sectionForm: Option[Form[EditRound]])(implicit request: Request[AnyContent]): Result = {
    // a round given out: its posted texts and rating dropped, never saved (no page posts them for it); a section of
    // File rules of a round given out (task B5): the round as stored with its section's posted fields ([[saveSection]])
    val bound = RoundController.withoutGivenOutRating(RoundController.withoutGivenOutTexts(
      RoundController.withoutCriteria(sectionForm.getOrElse(editRoundForm.bindFromRequest()), criteriaSwitch.enabled)))
    listRefusal
      .foldLeft(bound)((form, r) => form.withError("sourceFileList", r.key, r.args: _*))
      .fold(
        formWithErrors => {
          val contestId: Option[Long] = formWithErrors.data.get("contest").flatMap(_.toLongOption)
          val roundId = formWithErrors.data.get("id").flatMap(_.toLongOption)
          // the form lists the contest's rounds and jurors: only for its own admins
          if (!contestPermission(User.ADMIN_ROLES, contestId)(user))
            onUnAuthorized(sessionUser, request, Secured.Denial.contest(contestId, User.ADMIN_ROLES))
          else contestId match {
            // no contest posted: no form to show again
            case None =>
              FormRefusal.badRequest(RoundController.FormId, user, None, roundId, formWithErrors)(
                views.html.errorPage(Some(user), "error.title", "error.invalid"))
            case Some(cid) => roundId match {
                // keep the form's token: nothing was saved from this submission
                case None =>
                  refusedForm(user,
                    new Round(id = None, contestId = cid,
                      number = formWithErrors.data.get("number").flatMap(_.toLongOption).getOrElse(0L)),
                    formWithErrors, RoundController.formToken(RoundController.submitToken(request)))
                case Some(id) =>
                  withAdminRound(sessionUser, id, roundNotFound(user), request) {
                    case stored if stored.contestId != cid =>
                      onUnAuthorized(sessionUser, request,
                        Secured.Denial.round(stored, User.ADMIN_ROLES).copy(reason = Some("round_in_other_contest")))
                    case stored => refusedForm(user, stored, formWithErrors, None)
                  }
              }
          }
        },
        editForm => {
          // a new round starts once distributed; an edit leaves it started or stopped
          // (setRound starts and stops it)
          val round = editForm.round
          val contestId = round.contestId
          // a plain save of an existing round: back to its File rules with its message, as the Rounds page was
          // filtered (the form action's query); a posted `from` is ignored: File rules is a tab, it takes no origin
          // (question B7 of docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md)
          val toOrigin =
            Redirect(RoundOrigin.url(RoundOrigin.Rules, contestId, round.id, RoundOrigin.filterOf(request)))
          // "Add files": added by the round's distribution job, after the files its filters choose
          val titles = ImportSource.titles(editForm.fileList.getOrElse(""))
          // the form's token, unless another (a deleted) round holds it: then no dedupe, as without one
          // (a read of its own, before the save's transaction)
          val liveToken = tx.read(implicit s => RoundController.submitToken(request).filterNot(Round.submitTokenTaken))
          val draftReceipt = section.fold(RoundFormDraft.saved(user.getId, contestId, round.id, liveToken))(s =>
            round.id.toSeq.map(id => RoundFormDraft.Saved -> RoundFormDraft.sectionKey(user.getId, contestId, id, s)))

          // Re-render the same create/edit form with the entered values kept and the
          // failure shown as a global form error, so the admin can fix and resubmit
          // instead of losing the page.
          // a refusal's rounds named as the page names them: this round and its contest's others by their labels
          def reRender(r: Round, message: String, args: Any*): Result =
            refusedForm(user, r,
              filledWith(r, message,
                RoundLabel.relabel(message, args, RoundController.labelRoundsAfter(r))(messagesApi.preferred(request))),
              Option.when(r.id.isEmpty)(RoundController.formToken(liveToken)).flatten)

          // a top N the files it would take don't allow (inside a tie, above them): the form again, the
          // refusal next to the N list, which the picker loaded offers valid values only (§10.4)
          def topNRefused(r: Round, picker: CutPicker, refusal: TopNCandidates.Msg): Result =
            refusedForm(user, r,
              refilled(r).withError("topImages", refusal.key, refusal.args: _*),
              Option.when(r.id.isEmpty)(RoundController.formToken(liveToken)).flatten,
              cutPicker = Some(linkedPicker(user, r, picker, r.id)))

          // the form as bound, for `r`; its saved list still kept on the server if it was (R6a)
          def refilled(r: Round): Form[EditRound] =
            RoundController.keptAgain(editRoundForm.fill(editForm.copy(round = r)), request)

          def filledWith(r: Round, message: String, args: Seq[Any]): Form[EditRound] =
            refilled(r).withGlobalError(message, args: _*)

          // the upload-date rule (V121, R3a) the form chose, as a window in the contest's timezone: a new
          // round's and a re-apply's (the form had the choice); a refusal: its field, key and arguments
          lazy val uploadResolved = EditRound.uploadWindowOf(editForm.uploadChoice, ContestJuryJdbc.findById(contestId))
          def uploadRefused(r: Round): Result = uploadResolved.left.toOption.fold(reRender(r, "error.invalid")) {
            case (field, key, args) =>
              refusedForm(user, r, refilled(r).withError(field, key, args: _*),
                Option.when(r.id.isEmpty)(RoundController.formToken(liveToken)).flatten)
          }

          // the edit saved, "Distribute new files" (or the list, or the top-up) refused: the form again,
          // headed "Round N is saved. Its new files weren't distributed:", logged as
          // `distribution_refused`; `waitKey`, a wait for another round's job (Q7), shows its box
          def notDistributed(r: Round, waitKey: Option[String], message: String, args: Any*): Result =
            distributionRefusedForm(user, r, filledWith(r, message, args), waitKey)

          // Our own checks' refusal of the settings is shown as it is; any other failure,
          // whose text may be the database's, only as a logged reference.
          // `saved`: the edit was saved before this failed (Distribute new files): notDistributed
          def failed(r: Round, key: String, referenceKey: String, e: Throwable, what: String,
              saved: Boolean = false): Result = {
            def render(waitKey: Option[String], message: String, args: Any*): Result =
              if (saved) notDistributed(r, waitKey, message, args: _*) else reRender(r, message, args: _*)
            e match {
              // the rounds to leave out refused (V95): their message, in the page's language
              // a wait for another round's job (Q7): its own key, so the form shows that job's progress
              // (after a saved edit, inside the failure's wrapper, the wait named apart)
              case refused: RoundDistributionHandler.ExcludeRoundsRefused
                  if RoundFormWait.Keys(refused.refusal.key) && !saved =>
                logger.warn(s"$what: ${refused.text}")
                reRender(r, refused.refusal.key, refused.refusal.args: _*)
              case refused: RoundDistributionHandler.ExcludeRoundsRefused =>
                logger.warn(s"$what: ${refused.text}")
                render(Some(refused.refusal.key).filter(RoundFormWait.Keys), key, {
                    val m = messagesApi.preferred(request)
                    m(refused.refusal.key,
                      RoundLabel.relabel(refused.refusal.key, refused.refusal.args,
                        RoundController.labelRoundsAfter(r))(m): _*)
                  })
              case _ =>
                RoundController.refusal(e) match {
                  case Some(text) =>
                    logger.warn(s"$what: $text")
                    render(None, key, text)
                  case None =>
                    val reference = Secured.newReference()
                    logger.error(s"$what ref=$reference", e)
                    render(None, referenceKey, reference)
                }
            }
          }

          // a file list pasted while another source is chosen (R1): refused, never ignored. The round's
          // saved list is not one: a re-apply form shows it in the list box, and switching the round to
          // another source posts it back (with or without a script). Lazy: the saved list is read only for
          // a round the checks below found in the user's contest
          lazy val listNotChosen = !editForm.sourceMode.contains("list") && editForm.sourceFileList.exists { posted =>
            posted.trim.nonEmpty && !round.id.flatMap(RoundSourceSnapshot.inputOf)
              .exists(RoundSourceSnapshot.sameLines(_, posted))
          }

          // "Also add these files to the contest's files" (V123, the workflow review's Q9): turning the round's setting
          // on (a new round, a re-apply with the source choice), or ticking it for extra files while the setting is off,
          // asks "Yes, add them" first, unless the contest's files are a shared category (nothing is added then, as the
          // box's note and the review page say). The field of the confirmation missing, if any
          // `sourcePosted`: the save writes the posted source and with it the setting, exactly when the service does
          // (a new round; a re-apply with a source mode posted, RoundService.reapplyFilters' `explicitSource`)
          lazy val toContestPlan = tx.read(implicit s => ImageService.linkPlan(contestId))
          // `storedOn`: the stored round's setting as its source has it (RoundDistributionHandler.alsoToContestOn), read
          // in the save's read
          def toContestUnconfirmed(stored: Option[Round], sourcePosted: Boolean, storedOn: Boolean = false)
              : Option[String] = {
            val settingOn =
              if (sourcePosted) RoundService.alsoToContest(editForm.toContest, editForm.sourceMode)
              else storedOn
            val turnedOn = sourcePosted && settingOn && !stored.exists(_.alsoToContest)
            // the extra files' confirmation as the form shows it (ToContestView.asks): not for a round whose setting
            // is on as stored (its box asks nothing), nor when the setting is on after this save
            val extras = editForm.toContest.extras && titles.nonEmpty && !settingOn && !stored.exists(_.alsoToContest)
            if (!turnedOn && !extras) None
            else if (toContestPlan == ImageService.LinkPlan.Shared) None
            else if (turnedOn && !editForm.toContestConfirmed)
              Some(if (editForm.commonsCategory) "categoryToContestConfirmed" else "listToContestConfirmed")
            else if (extras && !editForm.extrasToContestConfirmed) Some("extrasToContestConfirmed")
            else None
          }
          def toContestRefused(r: Round, field: String): Result =
            refusedForm(user, r, refilled(r).withError(field, RoundController.ToContestConfirmKey),
              Option.when(r.id.isEmpty)(RoundController.formToken(liveToken)).flatten)

          // "Add files": lines that name no file are shown, not dropped
          val unreadable = FileTitles.unreadable(editForm.fileList.getOrElse(""))
          def unreadableLines: Result =
            reRender(round, "files.list.unreadable", unreadable.size, unreadable.take(5).mkString(" · "))

          // #184: the rating type posted, for a round not given out that the rule lets change (in review or a list
          // round whose creation's fill failed; no cast vote, no later round taking its files, no job:
          // RoundEditState.ratesEditable): `r` with it, a worst mark dropped if it isn't a rated one; else `r` with
          // the stored one (its select read only: as before, a posted other one is ignored). A round given out
          // changes its rating on Jurors and voting, never by this form's save
          // With criteria turned off, a rated round with criteria keeps Rating (RoundEditState.voteTypeHeld): another
          // vote type posted is ignored, a highest rate taken
          // `ratesEditable`: RoundEditState.ratesEditable(stored), read in the save's read before its transaction
          def withRating(stored: Round, r: Round, ratesEditable: Boolean): Round =
            if (round.rates == stored.rates ||
                !ratesEditable ||
                (RoundEditState.voteTypeHeld(stored, criteriaSwitch.enabled) && !round.isRated))
              r.copy(rates = stored.rates)
            else r.copy(rates = round.rates, worstMark = r.worstMark && round.isRated)

          // #184: the posted rating replaces the stored one (the round is being set up)
          def ratingChanged(stored: Round, ratesEditable: Boolean): Boolean =
            withRating(stored, stored, ratesEditable).rates != stored.rates

          // the criteria the save writes, if any: none for a round set up as yes/no or comments only
          // (#184: its stored criteria cleared, whatever the form posted: a script hides their
          // selects, an older page may post them unchanged); else the posted ones, if the form had them
          def criteriaToWrite(stored: Round, edited: Round): Option[Seq[Long]] =
            if (edited.rates != stored.rates && !edited.isRated) Some(Nil)
            else Option.when(editForm.criteriaShown)(round.criterionIds)

          // what the save writes of the criteria and the worst mark, read under the round's lock (held by the
          // caller, `s`) before the criteria are written: the criteria (criteriaToWrite), whether they change the
          // stored ones, and the worst mark. One not posted (no page posts an existing round's): kept as stored by a
          // save that changes neither the rating nor the criteria, as every value the form doesn't show (R3); a save
          // that changes them (an older or hand-made page's) keeps it only where the round could have it and can
          // after the save, else clears it (RatingEdit.storedWorstMarkKept, Distribute's and the Rating section's
          // rule; the maintainer, 2026-12-18). Whether the post changes the rating is the post's own (its rating
          // against the one its page read); the stored mark, and the rating where the post doesn't change it, as the
          // row has them under the lock, so that a save committed in between is kept (review of #480)
          final case class RatingWrites(criteria: Option[Seq[Long]], criteriaChanged: Boolean, worstMark: Boolean)
          def ratingWrites(stored: Round, edited: Round)(implicit s: DBSession): RatingWrites = {
            val now = Round.findById(stored.getId).getOrElse(stored)
            val storedIds = RoundCriterion.idsOf(stored.getId)
            val criteria = criteriaToWrite(stored, edited)
            val after = criteria.getOrElse(storedIds)
            val criteriaChanged = after != storedIds
            val ratingPosted = edited.rates != stored.rates
            RatingWrites(criteria, criteriaChanged,
              if (editForm.worstMarkShown) edited.worstMark
              else if (!ratingPosted && !criteriaChanged) now.worstMark
              else RatingEdit.storedWorstMarkKept(now, storedIds,
                if (ratingPosted) edited.isRated else now.isRated, after))
          }

          // the rating of `edited` written, if changed (#184), under the round's lock (held by the caller, `s`),
          // by the rule the form and the check before the transaction read, read again here
          // (RoundService.ratingChangeRefusal): refused with its reason (round.rates.locked: "{0} Nothing was
          // saved."); a round given out by now, which the rule would let change, with the reason that its rating
          // changes on Jurors and voting (this save never changes a given-out round's rating). The criteria change
          // with the rating: a change of them alone (`criteriaChanged`, only from an older or hand-made post) is
          // refused by the same rule, as on Distribute and the Rating section (the maintainer, 2026-12-18)
          def writeRating(stored: Round, edited: Round, criteriaChanged: Boolean)(implicit
              s: DBSession): Unit = {
            val ratesChanged = edited.rates != stored.rates
            if (ratesChanged || criteriaChanged) {
              val fresh = Round.findById(stored.getId).getOrElse(stored)
              RoundService.ratingChangeRefusal(fresh).map(e => e.key -> e.args)
                .orElse(Option.when(RoundEditState.givenOut(fresh))(RoundEditState.RatesElsewhereKey -> Nil))
                .foreach { case (key, args) =>
                  throw RoundController.CriteriaRefused(RoundController.RatesLockedKey,
                    Seq(RoundEditState.refusalText(key, args, RoundController.labelRounds(fresh))(
                      messagesApi.preferred(request))))
                }
            }
            if (ratesChanged) Round.updateRates(stored.getId, edited.rates)
          }

          // "Re-apply filters" (P3-5): a round held in review, with no vote and no job, gets the
          // posted filters and a re-apply fill; to its review page, which shows the result. The form's
          // other settings (name, score rule, worst mark, criteria, "Leave out conflicts of interest":
          // newly ticked, the round's conflicts disqualified as on a stopped round) are written with
          // the filters, under the round's lock, only if the re-apply is queued: a refusal saves
          // nothing and shows the form again, its input (the pasted list included) kept
          // `previous`: the posted previous rounds, read in the save's read
          def reapplyFilters(stored: Round, ratesEditable: Boolean, previous: Seq[Round]): Result = {
            val roundId = stored.getId
            // with the Rounds page's filter the form carried (its action's query, or its fields)
            val toReview = Redirect(RoundOrigin.filterOf(request).addTo(routes.RoundReviewController.files(roundId).url))
            // the upload-date rule: computed again from the form's choice (`contest`: the contest's dates
            // as they are now); a client without the choice keeps the round's window
            val uploadWindow = if (editForm.uploadShown) uploadResolved else Right(stored.uploadWindow)
            val messages = messagesApi.preferred(request)
            val edited = withRating(stored,
              round.copy(
                averageRule = if (editForm.averageRuleShown) round.averageRule else stored.averageRule,
                worstMark = if (editForm.worstMarkShown) round.worstMark else stored.worstMark),
              ratesEditable)
            // "rejected by at least N" needs a previous round whose votes may reject, as for a new round
            if (!EditRound.rejectedByHasSource(round.copy(id = None), previous))
              reRender(round, EditRound.RejectedByNoSource)
            else if (uploadWindow.isLeft) uploadRefused(round)
            else
              try {
                // a top N inside a tie refused, its picker shown (§10.4); ranked without the round's
                // disqualified files, as its re-apply ranks; the cut stored as kept (never both)
                val (cutRound, basis) = checkCut(round.copy(uploadWindow = uploadWindow.toOption.flatten), Some(roundId),
                  editForm.uploadSaveAnyway)
                var disqualified = Seq.empty[(Long, String, CoiMembers.Member)]
                roundsService.reapplyFilters(cutRound, user.id, titles, topImagesBasis = basis,
                  explicitSource = editForm.sourceMode,
                  sourceList = editForm.sourceFileList.filter(_ => editForm.sourceMode.contains("list")),
                  toContest = editForm.toContest,
                  alsoWrite = { s =>
                    // a started round's criteria are not changed (running or voted): a re-apply's round
                    // is neither, but a refusal rolls everything back
                    val writes = ratingWrites(stored, edited)(s)
                    // #184: its rating type, and the criteria with it, checked again under the lock by the rule
                    // (writeRating), before the criteria's own lock, as Distribute and the Rating section check them
                    writeRating(stored, edited, writes.criteriaChanged)(s)
                    writes.criteria.foreach(ids =>
                      RoundCriterion.updateIn(roundId, ids)(s).left.foreach(r =>
                        throw RoundController.CriteriaRefused(r.messageKey)))
                    // its score rule, read by a round taking its files (decision Q2): refused while a change to that
                    // round is half applied. A plain read: those rounds aren't locked here (the re-apply's lock order
                    // is RoundService's); a round being set up is seldom one another round takes files from
                    if (edited.averageRule != stored.averageRule)
                      RoundJobGate.scoreRuleRefusal(stored, Round.findByContestIn(stored.contestId)(s))(s).foreach {
                        e =>
                          throw RoundDistributionHandler.ExcludeRoundsRefused(
                            RoundDistributionHandler.ExcludeRoundsRefusal(e.key, e.args),
                            s"round $roundId: its score rule, while a round taking its files is half applied")
                      }
                    Round.updateRound(roundId, edited.copy(worstMark = writes.worstMark))(s)
                    if (editForm.trackShown) Round.setTrack(roundId, round.track, trackMainNames)(s)
                    // the directions, the coordinator note and the deadline (V119); a client without them keeps them
                    if (editForm.detailsShown)
                      Round.setDetails(roundId, round.directions, round.coordinatorNote, round.deadline)(s)
                    // newly ticked: the conflicts disqualified (dq, code coi, their events) under the held
                    // lock, before the job; the fill leaves out later ones by the flag
                    if (round.excludeCoi && !stored.excludeCoi)
                      disqualified =
                        RoundConflicts.disqualifyLocked(roundId, stored.contestId, user.getId, excludeCoi = true)(s)
                    else Round.writeExcludeCoi(roundId, round.excludeCoi)(s)
                  }) match {
                  case RoundService.ReviewDistribution.Started(_) =>
                    RoundConflicts.logDisqualified(roundId, user.getId, disqualified)
                    // named as saved: the re-apply wrote the posted name (review of #373)
                    val label = RoundLabel.of(stored.copy(name = edited.name))(messages)
                    val coi = if (disqualified.isEmpty) ""
                    else " " + messages("coi.disqualified.reapply", disqualified.size, label)
                    toReview.flashing((Seq("success" -> (messages("round.reapply.started", label) + coi)) ++
                      draftReceipt): _*)
                  case RoundService.ReviewDistribution.Running(_) =>
                    reRender(round, "round.distribute.running",
                      RoundLabel.of(stored)(messagesApi.preferred(request)))
                  case RoundService.ReviewDistribution.NotInReview =>
                    reRender(round, "round.reapply.not.in.review",
                      RoundLabel.of(stored)(messagesApi.preferred(request)))
                  case RoundService.ReviewDistribution.Refused(key, args) =>
                    reRender(round, key,
                      RoundEditState.refusalArgs(key, args, RoundController.labelRoundsAfter(stored))(
                        messagesApi.preferred(request)): _*)
                }
              } catch {
                case RoundController.CriteriaRefused(key, args)   => reRender(round, key, args: _*)
                case RoundController.TopNRefused(picker, refusal) => topNRefused(round, picker, refusal)
                // its top N not checked: Commons didn't give the category filter's files
                case _: RoundDistributionHandler.CategoryFilesUnavailable =>
                  reRender(round, RoundController.CommonsUnavailableKey)
                case NonFatal(e) =>
                  failed(round, "round.reapply.failed", "round.reapply.failed.reference", e,
                    s"Round $roundId: could not re-apply its filters")
              }
          }

          // the edit of an existing round: one transaction under the round's lock. First its
          // criteria: a started round's (running or voted) are not changed, and a refused change
          // saves nothing of the form (shown again, its criteria read only); a plain save, whose
          // filters aren't changed. Then its name, score rule and worst mark, and "Leave out
          // conflicts of interest", with the entry of what changed in the round's settings log (RoundChanges). Ticked on
          // a round that didn't leave them out, it queues a round_conflicts job (RoundConflictsService.leaveOutIn), which
          // holds the round's key. "Distribute new files", "Add files" or "Also give out the waiting files" are queued
          // after the save's commit (distributeAfterEdit), and read the round's flag
          def saveEdit(stored: Round, ratesEditable: Boolean): Result = {
            val roundId = stored.getId
            // the score rule and the worst mark as posted; a client without the select (the
            // checkbox) keeps the stored one
            val edited = withRating(stored,
              round.copy(
                averageRule = if (editForm.averageRuleShown) round.averageRule else stored.averageRule,
                worstMark = if (editForm.worstMarkShown) round.worstMark else stored.worstMark),
              ratesEditable)
            val saved =
              try Right(WriteTx.write { implicit s =>
                  // a changed score rule is read by the rounds taking this round's files (their settings hash,
                  // RoundService.distributionSettings): locked too, in id order, to read their half-applied changes
                  val ruleChanged = edited.averageRule != stored.averageRule
                  lazy val rounds = Round.findByContest(stored.contestId)
                  val takers = if (!ruleChanged) Nil else RoundJobGate.scoreRuleReaders(stored, rounds)
                  Round.lock((roundId +: takers).distinct.sorted)
                  // a round given out (read again under its lock): its score rule and worst mark are its Rating section's
                  // on "Jurors and voting" (part 3), which this form neither shows nor posts. Written as they are now, not as
                  // read before the lock: a section's save that committed in between is kept
                  val locked = Round.findById(roundId)
                  val given = locked.filter(RoundEditState.givenOut)
                  // the one form (no section) of a round given out under the lock: given out by someone else after the
                  // POST's check (this save gives out nothing before its commit), answered as a stale post, nothing saved
                  // (task B5's second fix round, G1)
                  if (section.isEmpty && given.isDefined) throw RoundController.GivenOutMeanwhile
                  // a section of File rules of a round given out (task B5's fix round, F3) writes its own columns only:
                  // every other value as the row has it under the lock, so that two sections saved at once each keep
                  // the other's (Name and track its name; the conflicts' and the new files' sections the name as the row
                  // has it; only the conflicts' section the box)
                  val nameFromRow = section.exists(_ != RoundRulesPage.Name)
                  val writes = ratingWrites(stored, edited)
                  val toWrite = given.fold(edited.copy(worstMark = writes.worstMark))(now =>
                    edited.copy(averageRule = now.averageRule, worstMark = now.worstMark,
                      name = if (nameFromRow) now.name else edited.name))
                  val writesCoi = section.forall(_ == RoundRulesPage.Coi)
                  // while a change of files or jurors per file is half applied (R4, R5): only the settings its Retry
                  // reads are refused, so that it can finish it (decision Q2 of 2026-11-30), and the whole save with
                  // them. Of this save's: "Leave out conflicts of interest" (in the round's settings hash), and the
                  // score rule (in the hash of a round taking its files); the name, rating, track, directions, note
                  // and deadline save normally (read under the rounds' locks)
                  if (writesCoi && locked.exists(_.excludeCoi) != round.excludeCoi)
                    RoundJobGate.halfApplied(roundId).foreach(_ =>
                      throw RoundDistributionHandler.ExcludeRoundsRefused(
                        RoundDistributionHandler.ExcludeRoundsRefusal(RoundJobGate.CoiKey,
                          Seq(stored.number.toString)),
                        s"round $roundId: its conflicts setting, while half applied"))
                  if (ruleChanged) RoundJobGate.scoreRuleRefusal(stored, rounds).foreach { e =>
                    throw RoundDistributionHandler.ExcludeRoundsRefused(
                      RoundDistributionHandler.ExcludeRoundsRefusal(e.key,
                        e.args),
                      s"round $roundId: its score rule, while a round taking its files is half applied")
                  }
                  RoundChanges.logged(roundId, user.id, ContestChangeJdbc.RoundChanged, RoundChanges.Path.Edit) {
                    // #184: its rating type, only for a round not given out, and the criteria with it, checked under
                    // the lock by the rule the form and the check before this transaction read (writeRating), before
                    // the criteria's own lock, as Distribute and the Rating section check them
                    writeRating(stored, edited, writes.criteriaChanged)
                    writes.criteria.foreach(ids =>
                      RoundCriterion.updateIn(roundId, ids).left.foreach(r =>
                        throw RoundController.CriteriaRefused(r.messageKey)))
                    Round.updateRound(roundId, toWrite)
                    // the track label (round lineage decision 4), by its own setter; a client without
                    // the field keeps it
                    if (editForm.trackShown) Round.setTrack(roundId, round.track, trackMainNames)
                    // the directions for jurors, the coordinator note and the informational deadline (V119,
                    // round editing parity plan R2); a client without the fields keeps them. A round given out (read
                    // again under its lock) has them on "Jurors and voting" (RoundReviewController.saveTexts), not on
                    // its form: a stale or crafted form's are left as stored, so neither written nor logged (no page posts
                    // them for a round given out: a section has none, the one form's post is stale)
                    if (editForm.detailsShown && !Round.findById(roundId).exists(RoundEditState.givenOut))
                      Round.setDetails(roundId, round.directions, round.coordinatorNote, round.deadline)
                    // the box: the one form's and the conflicts' own section's only (task B5's fix round, F3). Any new
                    // files asked are distributed after the commit, never with the conflicts job: the combined save (the
                    // job's follow-up) was removed on 2026-12-09 (D1 of the frame-and-file-rules plan)
                    if (writesCoi) leaveOutConflictsIn(stored, round.excludeCoi, user)
                    else None
                  }
                })
              catch {
                case RoundController.CriteriaRefused(key, args)             => Left(key -> args)
                case refused: RoundDistributionHandler.ExcludeRoundsRefused =>
                  Left(refused.refusal.key -> refused.refusal.args)
                case RoundController.GivenOutMeanwhile => Left(RoundRulesPage.StaleKey -> Nil)
              }
            // the conflicts' own section whose tick was refused under the lock (a job took the round, or the
            // viewer now judges it open, after the section's check): answered as that check refuses, File rules again
            // with the reason in the section, no "saved" (the flag not set, nothing else of the section written;
            // task B5's fix round, F4). A frozen round's flag is set: its own message, a success
            val coiRefused = section.filter(_ == RoundRulesPage.Coi).flatMap(_ => saved.toOption.flatten)
              .flatMap(_.left.toOption).filter(e => RoundConflictsService.FlagUnset(e.key))
            if (section.isEmpty && saved.left.toOption.exists(_._1 == RoundRulesPage.StaleKey))
              stalePost(user, Round.findById(roundId).getOrElse(stored),
                request.body.asFormUrlEncoded.getOrElse(Map.empty))
            else coiRefused match {
              case Some(e) if e.key == "coi.action.busy" || e.key == "coi.action.setup" =>
                reRender(round, "coi.remove.distributing", RoundLabel.of(stored)(messagesApi.preferred(request)))
              case Some(e) => reRender(round, e.key, e.args: _*)
              case None    =>
                saved.fold({ case (key, args) => reRender(round, key, args: _*) },
                  { outcome =>
                    distributeAfterEdit(stored, leaveOutConflictsDone(stored, outcome)(request.messages))
                  })
            }
          }

          // the edit saved: "Distribute new files", "Add files" and "Also give out the waiting
          // files", if asked for; `coi`: the conflicts' messages
          def distributeAfterEdit(stored: Round, coi: Seq[(String, String)]): Result = {
            val roundId = stored.getId
            // one message per kind: an error of the distribution wins over the removal's; the
            // round saved said first ("Round N (name) is saved.", "Round N is saved." unnamed)
            // named as committed: a section other than Name and track writes the name the row has under the lock,
            // which a save committed after this request read the round may have changed (review of #373)
            val label = RoundLabel.of(stored.number, Round.findById(roundId).fold(round.name)(_.name))(
              messagesApi.preferred(request))
            val savedLine =
              if (section.contains(RoundRulesPage.NewFiles))
                messagesApi.preferred(request)("round.new.files.started", label)
              else messagesApi.preferred(request)("round.saved", label)
            def flashing(errors: (String, String)*) = {
              val all = (coi ++ errors).toMap
              val success = (savedLine +: all.get("success").toSeq).mkString(" ")
              val receipt = if (all.contains("error")) Nil else draftReceipt
              toOrigin.flashing((all.updated("success", success).toSeq ++ receipt): _*)
            }
            // the distribution refused after the commit: "Give out the files" of a round given out saved nothing else, so
            // File rules again, "The files of round N weren't given out:" and why, no "saved" (task B5's fix round,
            // F4); the one form's save, saved, says so beside the refusal
            def refused(message: String): Result =
              if (section.contains(RoundRulesPage.NewFiles))
                notDistributed(Round.findById(roundId).getOrElse(round), None, "round.distribute.failed", message)
              else flashing("error" -> message)
            // "Also give out the waiting files" (round-editing plan §7) on its own: the top-up only, no new
            // files; only a distributed round of N > 0 jurors per file has such files (the form shows the tick)
            val topUp = editForm.topUpWaiting && stored.distribution > 0 && !stored.distributing
            if (!editForm.newImages && !topUp && titles.isEmpty) flashing()
            else
              try {
                roundsService.distributeNewFiles(roundId, user.id, titles, newFiles = editForm.newImages,
                  topUpWaiting = topUp, extrasToContest = editForm.toContest.extras) match {
                  case RoundService.AlreadyRunning(_) =>
                    refused(messagesApi.preferred(request)(
                      if (titles.nonEmpty) "round.distribute.running.files" else "round.distribute.running",
                      RoundLabel.of(stored)(messagesApi.preferred(request))))
                  // "Give out the files" that resumed a failed distribution instead: said as what happened, the list
                  // kept to send again (G2)
                  case RoundService.Resumed(_)
                      if (titles.nonEmpty || topUp) && section.contains(RoundRulesPage.NewFiles) =>
                    val now = Round.findById(roundId).getOrElse(round)
                    distributionResumedForm(user, now,
                      Seq(
                        Option.when(titles.nonEmpty)("round.new.files.resumed.kept"),
                        Option.when(topUp)("round.waiting.topup.resumed")).flatten
                        .foldLeft(refilled(now))((form, key) =>
                          form.withGlobalError(key, RoundLabel.of(stored)(messagesApi.preferred(request)))))
                  // a failed distribution resumed instead: the list and the tick weren't applied, said
                  case RoundService.Resumed(_) if titles.nonEmpty || topUp =>
                    val m = messagesApi.preferred(request)
                    refused(Seq(
                      Option.when(titles.nonEmpty)(m("round.distribute.resumed.files", RoundLabel.of(stored)(m))),
                      Option.when(topUp)(m("round.waiting.topup.resumed",
                        RoundLabel.of(stored)(m))))
                      .flatten.mkString(" "))
                  case givenUp: RoundService.GivenUp =>
                    refused(messagesApi.preferred(request)("round.distribute.attempts",
                      RoundLabel.of(stored)(messagesApi.preferred(request)),
                      givenUp.reference))
                  case _ => flashing()
                }
              } catch {
                // a change of its files or jurors per file half applied (decision Q2) among them: the edit saved,
                // the form again, its list kept, headed "Round N is saved. Its new files weren't distributed:"
                case NonFatal(e) =>
                  failed(Round.findById(roundId).getOrElse(round), "round.distribute.failed",
                    "round.distribute.failed.reference", e, s"Round $roundId: could not start distributing new files",
                    saved = true)
              }
          }

          // the submitted contest must be one the user administers, checked as the user in the save's contest (an
          // edited round's own: another posted contest is refused here); an edited round must belong to it (below)
          if (!contestPermission(User.ADMIN_ROLES, Some(contestId))(user))
            onUnAuthorized(sessionUser, request, Secured.Denial.contest(Some(contestId), User.ADMIN_ROLES))
          else round.id match {
            // a new round's source is chosen on the form (R1): never saved without one
            case None if editForm.sourceMode.isEmpty => reRender(round, RoundService.SourceRefusedKey)
            case None if listNotChosen               => reRender(round, RoundController.ListNotChosenKey)
            case None if unreadable.nonEmpty         => unreadableLines
            // no new round in a retired contest (contest series plan §3.1; root alone opens one)
            case None if ContestJuryJdbc.findById(contestId).exists(_.retired) => reRender(round, "round.create.retired")
            // "rejected by at least N" (V93) from no previous round whose votes may reject: it
            // would leave out nothing, or keep nothing; refused, with the form kept
            case None
                if !EditRound.rejectedByHasSource(round,
                  // the check's read of its own, before the round's transaction
                  if (round.previousIds.isEmpty) Nil
                  else tx.read(implicit s => Round.findByIds(contestId, round.previousIds))) =>
              reRender(round, EditRound.RejectedByNoSource)
            // the upload-date rule (V121): a custom range's days, or the contest's period, refused here
            case None if uploadResolved.isLeft => uploadRefused(round)
            // "Also add these files to the contest's files" ticked without "Yes, add them" (Q9): nothing saved
            case None if toContestUnconfirmed(None, sourcePosted = true).isDefined =>
              toContestRefused(round, toContestUnconfirmed(None, sourcePosted = true).get)
            case None =>
              try {
                // a top N inside a tie (or above the candidates) refused, its picker shown (§10.4); the
                // cut stored as kept (never both); ranked by its upload-date rule, saved with it
                val (cutRound, basis) = checkCut(round.copy(uploadWindow = uploadResolved.toOption.flatten), None,
                  editForm.uploadSaveAnyway)
                // a new round's images are selected and it waits in review, without jurors (the
                // maintainer's decision of 2026-11-16, superseding D4's "Distribute as soon as the
                // images are ready"): its jurors are chosen on its jurors form, which distributes it
                roundsService.submit(cutRound.copy(active = true, track = Round.trackLabel(round.track, trackMainNames)),
                  Nil, liveToken, user.id, titles, review = true, topImagesBasis = basis,
                  explicitSource = editForm.sourceMode,
                  sourceList = editForm.sourceFileList.filter(_ => editForm.sourceMode.contains("list")),
                  toContest = editForm.toContest) match {
                  // "Save and find matching files" (step 1 of its setup, UI-path plan §4 step 1): its
                  // review page, step 2, which shows the matching's progress; saved, said there (never
                  // "created" or "ready": it has no jurors yet). A `next` posted by a form from before
                  // the one button lands there too
                  case created: RoundService.Created =>
                    liveToken.foreach(t => RoundController.SavedForms.remember(t, RoundController.postedHash(request)))
                    Redirect(RoundOrigin.filterOf(request).addTo(
                      routes.RoundReviewController.files(created.round.getId).url))
                      .flashing(
                        (Seq("success" -> messagesApi.preferred(request)("round.saved.matching",
                          RoundLabel.of(created.round)(messagesApi.preferred(request)))) ++
                          draftReceipt): _*)
                  // the same token saved a round meanwhile (two submits at once; a later one is
                  // answered by savedAgain before the form is validated): that round's Edit page
                  case resubmitted: RoundService.Resubmitted =>
                    liveToken.fold(
                      RoundController.toSavedRound(resubmitted.round,
                        messagesApi.preferred(request))
                    )(t =>
                      savedAgain(user, t, resubmitted.round))
                }
              } catch {
                case _: RoundService.SourceRefused                => reRender(round, RoundService.SourceRefusedKey)
                case RoundController.TopNRefused(picker, refusal) => topNRefused(round, picker, refusal)
                // its top N not checked: Commons didn't give the category filter's files
                case _: RoundDistributionHandler.CategoryFilesUnavailable =>
                  reRender(round, RoundController.CommonsUnavailableKey)
                // Rejected before anything was created (bad input): keep the form.
                case NonFatal(e) =>
                  failed(round, "round.creation.failed", "round.creation.failed.reference", e,
                    s"Rejected round creation for contest $contestId")
              }

            case Some(roundId) =>
              // the round, and for its admins in its contest the save's checks' facts, in one read before its
              // transaction: whether its rating may change (RoundEditState.ratesEditable), its stored criteria and its
              // "Also add these files to the contest's files" as its source has it
              tx.read { implicit s =>
                Round.findById(roundId).map(stored =>
                  (stored,
                    Option.when(adminOfRound(sessionUser, stored) && stored.contestId == contestId)(
                      (RoundEditState.ratesEditable(stored), RoundCriterion.idsOf(roundId),
                        RoundDistributionHandler.alsoToContestOn(stored),
                        if (round.previousIds.isEmpty) Nil else Round.findByIds(contestId, round.previousIds)))))
              } match {
                case None                                                    => roundNotFound(user)
                case Some((stored, _)) if !adminOfRound(sessionUser, stored) =>
                  onUnAuthorized(sessionUser, request, Secured.Denial.round(stored, User.ADMIN_ROLES))
                case Some((stored, None)) =>
                  onUnAuthorized(sessionUser, request,
                    Secured.Denial.round(stored, User.ADMIN_ROLES).copy(reason = Some("round_in_other_contest")))
                case Some((found, Some((ratesEditable, storedCriteria, storedOn, previous)))) => found match {
                    case _ if unreadable.nonEmpty => unreadableLines
                    // the stored round's rating decides (the form's is not editable; #184: a round being
                    // set up, the posted one), for criteria changed, removed ones too: those posted as
                    // stored stay, whatever they are (legacy rounds). Before the re-apply case, which
                    // writes them too
                    // A rating changed to yes/no or comments only clears them instead (criteriaToWrite)
                    case stored
                        if editForm.criteriaShown && !withRating(stored, stored, ratesEditable).isRated &&
                          !ratingChanged(stored, ratesEditable) && round.criterionIds != storedCriteria =>
                      reRender(round, "error.criteria.rated.only")
                    // the worst mark only in a rated round without criteria, by the stored rating and
                    // the criteria the round has after the edit (a client without the selects keeps them);
                    // a rating changed to an unrated one drops it (withRating)
                    case stored
                        if editForm.worstMarkShown && round.worstMark &&
                          ((!withRating(stored, stored, ratesEditable).isRated && !ratingChanged(stored,
                            ratesEditable)) ||
                            (withRating(stored, stored, ratesEditable).isRated &&
                              (if (editForm.criteriaShown) round.criterionIds else storedCriteria).nonEmpty)) =>
                      reRender(round, EditRound.WorstMarkRatedOnly)
                    // the form in its re-apply state (posted `reapply`): checked under the round's lock,
                    // refused with a message if the round left review or got a vote or a job since; its
                    // criteria are written in the re-apply's transaction
                    // a pasted list with another source chosen is not dropped silently
                    // "Give out the files" with nothing asked (task B5): refused, nothing written
                    case _
                        if section.contains(RoundRulesPage.NewFiles) && !editForm.newImages && !editForm.topUpWaiting &&
                          titles.isEmpty =>
                      reRender(round, RoundRulesPage.NothingKey)
                    case _ if section.isEmpty && RoundController.reapplyPosted(request) && listNotChosen =>
                      reRender(round, RoundController.ListNotChosenKey)
                    // "Also add these files to the contest's files" ticked without "Yes, add them" (Q9): nothing saved
                    case stored
                        if toContestUnconfirmed(Some(stored),
                          section.isEmpty && RoundController.reapplyPosted(
                            request) && editForm.sourceMode.isDefined,
                          storedOn)
                          .isDefined =>
                      toContestRefused(round,
                        toContestUnconfirmed(Some(stored),
                          section.isEmpty && RoundController.reapplyPosted(request) && editForm.sourceMode.isDefined,
                          storedOn).get)
                    case stored if section.isEmpty && RoundController.reapplyPosted(request) =>
                      reapplyFilters(stored, ratesEditable, previous)
                    // its criteria first, in the edit's transaction (saveEdit)
                    case stored => saveEdit(stored, ratesEditable)
                  }
              }
          }
        }
      )
  }

  /** Starts or stops a round of a contest the user administers: back to the rounds list, or, with an origin (`from`,
    * [[RoundOrigin]]: the round header's form, round/menu), back to that page of the round, as filtered, on Matching
    * files the tab it was pressed on ([[RoundOrigin.landing]]), done or refused. While a job of the round's own holds it, the start or
    * stop is saved for the job's end, with a message saying so ([[services.distribution.RoundJobHold]], F11).
    */
  def setRound(): EssentialAction = withAuth(rolePermission(User.ADMIN_ROLES, derived = true)) {
    user => implicit request =>
      selectRoundForm
        .bindFromRequest()
        .fold(
          _ => BadRequest,
          selectRound =>
            selectRound.roundId.toLongOption.fold[Result](BadRequest) { id =>
              withAdminRound(user, id, roundNotFound(user), request) { round =>
                val messages = messagesApi.preferred(request)
                val back =
                  RoundOrigin.of(request) match {
                    // the round header's Start or Stop (round/menu): back to the page it was pressed on, as filtered, on
                    // Matching files the tab it was pressed on (RoundOrigin.landing), done or refused
                    case Some(origin) => Redirect(RoundOrigin.landing(origin, round, request))
                    // back to the list as it was filtered (the form's hidden fields)
                    case None => Redirect(
                        RoundsFilter.fromForm(request).addTo(routes.RoundController.rounds(Some(round.contestId)).url))
                  }
                // a blocked start's message key, from the round's latest distribution job and whether it has jurors,
                // read with its block
                def blockedKey(block: RoundStartBlock, latest: Option[Job], hasJurors: Boolean) =
                  RoundStartBlock.refusedKey(block, hasJurors, RoundStartBlock.reviewFirst(latest))
                // the round's block, its latest distribution job and (a blocked one) whether it has jurors, in the
                // caller's read
                def blockOf(r: Round)(implicit s: DBSession) = {
                  val latest = roundsService.distributionJob(r.getId)
                  RoundStartBlock.of(r, latest).map(b => (b, latest, User.findRoundJurors(r.getId).nonEmpty))
                }
                // started with no active juror (DG10: warned, never refused): nobody can vote in it, now or, saved for
                // a job's end, then
                def noJuror(r: Round)(implicit s: DBSession) =
                  Option.when(selectRound.active && RoundUser.openWithoutActiveJuror(Seq(r)).nonEmpty)(
                    RoundController.WarningFlash -> messages("round.warning.nojurors.act",
                      RoundLabel.of(r)(messages)))
                // a round not yet distributed isn't started: its own reason, before any change (a crafted
                // POST too; the Rounds page shows no Start for it); the read before the change
                val blocked = Option.when(selectRound.active)(tx.read(implicit s => blockOf(round))).flatten
                blocked match {
                  case Some((block, latest, hasJurors)) =>
                    back.flashing(
                      "error" -> messages(blockedKey(block, latest, hasJurors), RoundLabel.of(round)(messages)))
                  case None =>
                    // each outcome's reads in one read after the change's transaction
                    roundsService.startOrStop(round.getId, selectRound.active, user.id) match {
                      // refused under the round's lock: its contest retired, or not distributed (meanwhile); neither
                      // any more (a race): to try again
                      case Round.StartStop.Refused =>
                        val (r, retired, block) = tx.read { implicit s =>
                          val r = Round.findById(round.getId).getOrElse(round)
                          (r, ContestJuryJdbc.findById(r.contestId).exists(_.retired), blockOf(r))
                        }
                        back.flashing("error" ->
                          (if (retired) messages("round.start.refused.retired", RoundLabel.of(r)(messages))
                           else
                             messages(
                               block.fold("round.start.refused.changed") { case (b, latest, hasJurors) =>
                                 blockedKey(b, latest, hasJurors)
                               },
                               RoundLabel.of(r)(messages))))
                      // held by a job of its own (F11): saved for the job's end, said so, with what the job does (its
                      // job read again: in general if it has ended since)
                      case Round.StartStop.SavedForJob =>
                        import services.distribution.RoundJobHold
                        val (what, warning) = tx.read { implicit s =>
                          (RoundJobHold.of(round).fold(RoundJobHold.OtherKey)(_.whatKey), noJuror(round))
                        }
                        back.flashing(("success" -> messages(RoundJobHold.savedKey(selectRound.active),
                          RoundLabel.of(round)(messages),
                          messages(what))) +: warning.toSeq: _*)
                      case Round.StartStop.Done =>
                        import services.distribution.RoundJobHold
                        // stopped while a reassign of it is queued, not yet holding it: stopped now, and the reassign,
                        // which needs a running round, is refused when it runs; said so (F11)
                        val (warning, queuedJob) = tx.read { implicit s =>
                          (noJuror(round),
                            Option.when(!selectRound.active)(RoundJobHold.queuedNeedingRunning(round)).flatten)
                        }
                        val queued = queuedJob.map(j =>
                          RoundController.WarningFlash -> messages(RoundJobHold.QueuedKey,
                            RoundLabel.of(round)(messages), messages(RoundJobHold.whatKey(j))))
                        val flashed = warning.toSeq ++ queued
                        if (flashed.isEmpty) back else back.flashing(flashed: _*)
                    }
                }
              }
            }
        )
  }

  /** "Find the matching files again" (issue #194): a round whose setup was cancelled or didn't finish,
    * meant to be held in review, with no jurors ([[RoundStartBlock.mayFindFilesAgain]], read again here:
    * the Rounds page offers it exactly then) is filled again by the reinstating path
    * ([[RoundService.distributeNewFiles]]: a fill held in review, which needs no jurors) and goes back to
    * review. The round's contest's admins and root; back to the Rounds page as it was filtered.
    */
  def findFilesAgain(id: Long): EssentialAction =
    withAuthOn(blocking)(rolePermission(User.ADMIN_ROLES, derived = true)) { user => implicit request =>
      withAdminRound(user, id, roundNotFound(user), request) { round =>
        val messages = messagesApi.preferred(request)
        // back to the round's row (its anchor) on the Rounds page as it was filtered
        val back =
          Redirect(RoundsFilter.fromForm(request).addTo(routes.RoundController.rounds(Some(round.contestId)).url) +
            s"#round-${round.getId}")
        def said(key: String, args: Any*) = messages(key, (RoundLabel.of(round)(messages) +: args): _*)
        // a job of the round queued or running (a second press while its fill runs), and its latest distribution job,
        // in one read before the fill is queued
        // and, none running, whether the round may find its files again (its jurors read only if it asks them)
        val (running, mayFindAgain) = tx.read { implicit s =>
          val running = JobJdbc.activeByDedupeKey(RoundDistributionHandler.dedupeKey(round.getId)).isDefined
          (running,
            !running && RoundStartBlock.mayFindFilesAgain(round, roundsService.distributionJob(round.getId),
              User.findRoundJurors(round.getId).nonEmpty))
        }
        // a running job said so, not refused
        if (running) back.flashing("error" -> said("round.find.again.running"))
        else if (!mayFindAgain)
          back.flashing("error" -> said("round.find.again.refused"))
        else
          try
            roundsService.distributeNewFiles(round.getId, user.id) match {
              case RoundService.Started(_) | RoundService.Resumed(_) =>
                back.flashing("success" -> said("round.find.again.started"))
              case RoundService.AlreadyRunning(_) => back.flashing("error" -> said("round.find.again.running"))
              // not reached: given up only a failed job, which isn't offered (its Retry is in its row)
              case givenUp: RoundService.GivenUp =>
                back.flashing("error" -> messages("round.distribute.attempts", RoundLabel.of(round)(messages),
                  givenUp.reference))
            }
          catch {
            // the rounds it leaves out, or its previous rounds, refused it: their message
            case refused: RoundDistributionHandler.ExcludeRoundsRefused =>
              logger.warn(s"Round ${round.getId}: matching files not found again: ${refused.text}")
              back.flashing("error" -> said("round.find.again.failed",
                messages(refused.refusal.key,
                  RoundLabel.relabel(refused.refusal.key, refused.refusal.args, RoundController.labelRoundsAfter(round))(
                    messages): _*)))
            case NonFatal(e) =>
              RoundController.refusal(e) match {
                case Some(text) =>
                  logger.warn(s"Round ${round.getId}: matching files not found again: $text")
                  back.flashing("error" -> said("round.find.again.failed", text))
                case None =>
                  val reference = Secured.newReference()
                  logger.error(s"Round ${round.getId}: could not find its matching files again ref=$reference", e)
                  back.flashing("error" -> said("round.find.again.failed.reference", reference))
              }
          }
      }
    }

  /** Activates or deactivates a juror in a round of a contest the user administers.
    * Only that round's round_user row changes, under the round's lock; refused while a job holds
    * the round (a distribution, or a juror being added). Done, with a warning (DG10, never a
    * refusal): a juror started in a round that is stopped (they can't vote until it is started),
    * or the last active juror of an open round stopped (nobody can vote in it).
    */
  def setRoundUser(): EssentialAction =
    withAuth(rolePermission(User.ADMIN_ROLES, derived = true)) { user => implicit request =>
      setRoundUserForm
        .bindFromRequest()
        .fold(
          _ => BadRequest,
          setRoundUser =>
            (setRoundUser.roundId.toLongOption, setRoundUser.userId.toLongOption) match {
              case (Some(roundId), Some(userId)) =>
                withAdminRound(user, roundId, roundNotFound(user), request) { round =>
                  // under the round's lock, refused while a job holds the round (its jurors as read);
                  // back to the page the table was on (the form's hidden fields: `from=jurors`, "Jurors and voting";
                  // else the statistics), as filtered (RoundOrigin, round flow plan finding 1)
                  val back = Redirect(RoundOrigin.landingOf(request, round, RoundOrigin.Stat))
                  // a change of the juror's state in the round's settings log, by this account (the juror by their id)
                  if (RoundRebalanceService.setJurorActive(roundId, userId, setRoundUser.active, by = user.id)) {
                    val messages = messagesApi.preferred(request)
                    // read after the change's transaction, as it left the round
                    val warning = tx.read { implicit s =>
                      if (setRoundUser.active)
                        // stopped: not open to jurors, nor only frozen while open (a job reads it)
                        Option.when(!round.openToJurors && !Round.isFrozenOpen(roundId))(
                          messages("round.warning.stopped.juror", RoundLabel.of(round)(messages)))
                      else
                        Option.when(RoundUser.openWithoutActiveJuror(Seq(round)).nonEmpty)(
                          messages("round.warning.nojurors.act", RoundLabel.of(round)(messages)))
                    }
                    warning.fold(back)(w => back.flashing(RoundController.WarningFlash -> w))
                  } else
                    back
                      .flashing("error" -> messagesApi.preferred(request)("round.juror.busy",
                        RoundLabel.of(round)(messagesApi.preferred(request))))
                }
              case _ => BadRequest
            }
        )
    }

  /** Sets the images source of `contestIdParam`, else of the user's current contest. */
  def setImages(contestIdParam: Option[Long] = None): EssentialAction =
    withAuth(rolePermission(User.ADMIN_ROLES, derived = true)) { user => implicit request =>
      contestIdParam.orElse(user.currentContest) match {
        case None => Redirect(routes.ContestController.list())
        case contestId if !contestPermission(User.ADMIN_ROLES, contestId)(user) =>
          onUnAuthorized(user, request, Secured.Denial.contest(contestId, User.ADMIN_ROLES))
        case contestId =>
          imagesForm.bindFromRequest().fold(
            // a source that is no title is refused, not saved (nor a 500)
            _ =>
              Redirect(routes.RoundController.rounds(contestId))
                .flashing("error" -> messagesApi.preferred(request)(WikiTitle.InvalidKey)),
            imagesSource => {
              for (contest <- contestId.flatMap(ContestJuryJdbc.findById)) {
                // the source only: the contest's files stay those of its imports (its own category)
                tx.autoCommit(implicit s => ContestJuryJdbc.setImagesSource(contest.getId, imagesSource))
              }
              Redirect(routes.RoundController.rounds(contestId))
            }
          )
      }
    }

  // the round statistics are organizer views (User.canViewOrgInfo): never a juror's, who gets
  // the 403 page naming the roles at once
  def currentRoundStat(contestId: Option[Long] = None): EssentialAction =
    withAuth(rolePermission(Set(User.ADMIN_ROLE, "root") ++ User.ORG_COM_ROLES, derived = true)) {
      sessionUser => implicit request =>
        // the asked-for contest's rounds are checked as a member of it, if an active one
        val user = contestId.fold(sessionUser)(Secured.inContest(sessionUser, _))
        val currentContestId = contestId.orElse(user.currentContest)
        // the contest's statistics refused at once (the 403 page, logged) to whoever may not see
        // them there: staff of another contest, a juror of it, a deactivated member. The page
        // saying there is no round yet is only for those who may see them
        val refused = currentContestId.filterNot(user.canViewContestStats)
        if (refused.nonEmpty)
          onUnAuthorized(user, request,
            Secured.Denial.contest(refused, User.ADMIN_ROLES ++ User.ORG_COM_ROLES))
        else {
          // the action's read: the round it opens; the redirect (or the page saying there is no round) after it
          val shown = tx.read { implicit s =>
            // the contest's rounds the user may see the statistics of, read once (the last of them
            // the fallback round; the filter's choice among them), only if needed, in this read
            def visibleIn(c: Long) = Round.findByContest(c).filter(r => user.canViewOrgInfo(r))
            lazy val visible: Seq[Round] = currentContestId.fold(Seq.empty[Round])(visibleIn)
            // the user's own open round only if they may see its statistics (a juror there may not:
            // an admin elsewhere would be sent to a round that refuses them)
            val activeRound = Round
              .activeRounds(user)
              .filter(r => user.canViewOrgInfo(r))
              .headOption
              .orElse {
                currentContestId.flatMap { contestId =>
                  Round
                    .activeRounds(contestId)
                    .filter(r => user.canViewOrgInfo(r))
                    .lastOption
                }
              }
              .orElse(visible.lastOption)

            activeRound
              .map[() => Result] { round =>
                // the Rounds page's filter kept (the navbar's Statistics link), and the round it
                // opens chosen as the statistics page's own menus choose (RoundsFilter.statRound,
                // the maintainer's decision of 2026-11-19): this round if the filter keeps it,
                // else the first of the contest's rounds the user may see that it keeps, in order
                val requested = RoundsFilter.fromRequest(request)
                // a Track choice: the contest's tracks, from all its rounds (round lineage slice A); a
                // track the contest doesn't have is none, and left out of the redirect
                val filter = if (requested.track.isEmpty) requested
                else ContestJuryJdbc.findById(round.contestId)
                  .fold(requested.withTrack(None))(c =>
                    requested.withLineage(RoundLineage.of(Round.findByContest(c.getId), c)))
                val target =
                  if (filter.isDefault) round
                  else filter.statRound(round,
                    if (currentContestId.contains(round.contestId)) visible else visibleIn(round.contestId))
                () => Redirect(filter.addTo(routes.RoundController.roundStat(target.getId).url))
              }
              .getOrElse {
                // a state, not an error, as for a juror ([[LoginController.index]]): no link back
                // to the start page, which would come here again
                JurorContests.noRoundPageOf(user)
              }
          }
          Secured.switchingContest(sessionUser, user)(shown())
        }
    }

  /** A round's statistics. `distributed`: the distribute job that has just opened the round (its review page's
    * job status, or Distribute itself, comes here when it ends): its notice of the files given out, shown only
    * for a done distribute of this round ([[RoundReviewController.distributedNotice]]); any other id is ignored.
    */
  def roundStat(roundId: Long, distributed: Option[Long] = None): EssentialAction =
    withAuthOn(blocking)(rolePermission(Set(User.ADMIN_ROLE, "root") ++ User.ORG_COM_ROLES, derived = true)) {
      sessionUser => implicit request =>
        // the action's read: the round, its check, then the page's reads; the page rendered after it
        tx.read { implicit s =>
          Round
            .findById(roundId)
            .map[() => Result] { round =>
              // a round of another of the user's contests opens in that contest
              val user = Secured.inContest(sessionUser, round.contestId)
              if (!user.canViewOrgInfo(round)) {
                () => onUnAuthorized(user, request, Secured.Denial.round(round, User.ADMIN_ROLES ++ User.ORG_COM_ROLES))
              } else {
                val stat = roundsService.getRoundStat(roundId, round, withDeletedFiles = true)
                val (comments, noActiveJuror, contest, reading, notice, chosen, others, changeLog, viewer) = {
                  // the link to the comments report, with its header's numbers (one statement, inline)
                  val comments = CommentJdbc.roundCounts(round.contestId, round.getId)
                  // open, but nobody can vote in it: a notice (DG10)
                  val noActiveJuror = RoundUser.openWithoutActiveJuror(Seq(round)).nonEmpty
                  val contest = ContestJuryJdbc.findById(round.contestId)
                  val reading = RoundPhases.reading(round)
                  val notice = distributed.flatMap(RoundReviewController.distributedNotice(round, _))
                  val chosen = RoundController.jurorsChosen(user, round)
                  // whether the viewer sees the other jurors' votes, read once, after the counts it guards (the table's
                  // and the comments link's, read above): the jurors' table's and the comments link's answer
                  val others = GalleryService.othersVotesVisible(user, round)
                  // the round stopped, started again or closed by a juror of it (RoundJurorChanges), and
                  // its settings saved (RoundChanges), with who: for those who see the organiser view and the other
                  // jurors' votes, and for those who administer the round, also while they judge it open (the
                  // maintainer's decision of 2026-12-10: its entries say what changed, files and counts, not how anyone
                  // voted). Two lists, each with its own limit: many settings entries never push a juror's out.
                  // The accounts an entry names besides its actor (a jury's change: its juror, donors, receivers) by
                  // the same names, for the same viewers: those who may see the round's jurors (its jurors' table).
                  // Read only for the viewers the check lets see them
                  val changeLog =
                    if (!(others || Secured.administersRound(user, round))) None
                    else {
                      val changes =
                        Seq(ContestChangeJdbc.RoundJurorKinds, ContestChangeJdbc.RoundSettingKinds).flatMap(kinds =>
                          ContestChangeJdbc.findByRound(round.contestId, round.getId, RoundController.JurorChangesShown,
                            kinds))
                      Some(changes -> User.findByIds(
                        (changes.map(_.actorId) ++ changes.flatMap(RoundChangeText.accountIds)).distinct))
                    }
                  // the round's header and menu (round/menu, design D step 3) and the jurors' Pause/Resume, from one
                  // reading of the viewer, the phase and the facts, for the user the action's builder passes (a series
                  // grant's derived role: RoundHeader.of), as RoundHeader.load and RoundJurorsPage.availability read
                  // them
                  val viewer = RoundViewers.of(sessionUser, round)
                  (comments, noActiveJuror, contest, reading, notice, chosen, others, changeLog, viewer)
                }
                val (roundChanges, changeNames) = changeLog match {
                  case None                   => (Nil, Map.empty[Long, String])
                  case Some((changes, users)) =>
                    val names = users.map(u => u.getId -> u.fullname).toMap
                    (changes.map(c => c -> names.getOrElse(c.actorId, s"#${c.actorId}")),
                      RoundChangeText.accountNames(users))
                }

                // the contest's tracks (round lineage slice A): the rounds' Track chips and the Track menu
                val lineage = contest.map(RoundLineage.of(stat.rounds, _))
                val filter =
                  lineage.fold(RoundsFilter.fromRequest(request))(RoundsFilter.fromRequest(request).withLineage(_))

                // the facts only where the header can show a button (RoundHeader.factsNeeded: those who administer the
                // round, once it is given out), which is also where Pause/Resume can be shown
                val facts = viewer.filter(RoundHeader.factsNeeded(_, reading.phase)).map(_ =>
                  RoundActionFacts.read(sessionUser, round, reading.latestJob, reading.latestDistribution))
                val rating = Option.when(viewer.exists(RoundController.readsRatingOnStat(_, reading.phase)))(
                  RoundController.ratingLine(round)).getOrElse(Nil)
                val header = viewer.flatMap(
                  RoundHeader.of(round, _, reading, facts, MenuTab.Statistics, Some(RoundOrigin.Stat), filter))
                // the jurors' Pause/Resume as flow.RoundActions has it for the viewer, as on "Jurors and voting"
                // (docs/plans/2026-12-04-jurors-and-voting.md, part 2): Hidden for an organizer, and where the facts
                // are not read (flow.RoundActions hides it outside a round given out); read only for a round with the
                // jurors' table (not being set up or created)
                val pause =
                  if (round.distributing) Availability.Hidden
                  else (for (v <- viewer.filter(RoundJurorsPage.Viewers); f <- facts)
                    yield RoundActions.of(reading.phase, v, f).getOrElse(RoundJurorsPage.Pause,
                      Availability.Hidden))
                    .getOrElse(Availability.Hidden)

                // the frame of the round's tabs (part A of docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md): the
                // bar of rounds from the contest's rounds the statistics read, with its lineage, and the tab's help line
                val frame = header.map(h =>
                  RoundFrame.of(h, user, round, stat.rounds, lineage, filter,
                    Some(RoundFrame.Help.statistics), RoundFrame.Width.Full))

                () =>
                  Secured.switchingContest(sessionUser, user)(
                    Ok(views.html.roundStat(user, round, stat, comments, others, filter, noActiveJuror,
                      roundChanges, lineage, frame, pause,
                      distributed = notice,
                      rating = rating,
                      names = changeNames,
                      jurorsChosen = chosen)))
              }
            }
            .getOrElse {
              () => NotFound(views.html.errorPage(Some(sessionUser), "error.title", "error.round.not.found"))
            }
        }()
    }

  /** The counts of the round statistics page's links to the round's authors and its conflicts
    * of interest ([[RoundStatLinks.counts]]), as JSON for the page's script (roundstat-counts.js):
    * numbers only. Its JDBC (a grouped pass over the round's files, 0.1-0.6 s on 22-29k files)
    * runs on the blocking pool; sent by script, it never switches the session's contest. The
    * round is checked in its own contest ([[Secured.inContest]]), for each of the three links: a
    * refusal of any refuses the whole request (JSON 403, logged), never a partial answer. No
    * round: JSON 404.
    */
  def roundStatCounts(roundId: Long): EssentialAction =
    withAuthJsonOn(blocking)(rolePermission(Secured.ViewerRoles, derived = true)) { sessionUser => implicit request =>
      // the round, its check, then the counts, in one read
      tx.read { implicit s =>
        Round.findById(roundId).map { round =>
          val user = Secured.inContest(sessionUser, round.contestId)
          if (!RoundStatLinks.mayView(user, round)) Left((user, round)) else Right(RoundStatLinks.counts(round))
        }
      } match {
        case None                      => Secured.jsonError(NOT_FOUND, "round_not_found", Some(sessionUser))
        case Some(Left((user, round))) =>
          onUnAuthorizedJson(user, request, Secured.Denial.round(round, User.ADMIN_ROLES ++ User.ORG_COM_ROLES))
        case Some(Right(counts)) =>
          Ok(
            Json.obj(
              "authors" -> counts.authors,
              "withoutAuthor" -> counts.withoutAuthor,
              "conflicts" -> counts.conflicts,
              "disqualified" -> counts.disqualified
            ) ++ counts.history.fold(Json.obj())(n => Json.obj("history" -> n))
          )
      }
    }

  //  def byRate(roundId: Int) = withAuth({
  //    user =>
  //      implicit request =>
  //        val round: Round = Round.find(roundId.toLong).get
  //        val rounds = Round.findByContest(user.contest)
  //
  //        val images = Image.byRoundMerged(round.id.toInt)
  //
  ////        val byUserCount = selection.groupBy(_.juryId).mapValues(_.size)
  ////        val byUserRateCount = selection.groupBy(_.juryId).mapValues(_.groupBy(_.rate).mapValues(_.size))
  ////
  ////        val totalCount = selection.map(_.pageId).toSet.size
  ////        val totalByRateCount = selection.groupBy(_.rate).mapValues(_.map(_.pageId).toSet.size)
  //
  //        val imagesByRate = images.sortBy(-_.totalRate)
  //
  ////        Ok(views.html.galleryByRate(user, round, imagesByRate))
  //  })

  val imagesForm = Form("images" -> WikiTitle.optionalMapping)

  val selectRoundForm = Form(
    mapping(
      "currentId" -> text,
      "setActive" -> boolean
    )(SelectRound.apply)(SelectRound.unapply)
  )

  val setRoundUserForm = Form(
    mapping(
      "parentId" -> text,
      "currentId" -> text,
      "setActive" -> boolean
    )(SetRoundUser.apply)(SetRoundUser.unapply)
  )

}

object RoundController {

  /** The statistics page's latest entries of each list: the round stopped, started again or closed
    * by a juror of it; its settings saved.
    */
  val JurorChangesShown = 20

  /** The flash key of a warning after a done action (DG10: warned, never refused): a juror started in a stopped round,
    * an open round left with no active juror. Shown on the rounds list, the round statistics, File rules, Matching files
    * (any of its tabs, the Disqualified tab among them) and Jurors and voting.
    */
  val WarningFlash = "warning"

  /** The round form's header, picked by the round's id, never by whether its stored row was found: a new round (no
    * id), its three steps ([[RoundHeader.forNewRound]]); an existing one, its header as stored ([[RoundHeader.load]],
    * with the phase's reading the form made, `reading`), File rules current. None where the stored row is gone (a
    * refused save shown again as the round is deleted) or the user gets no menu: the form's own h1 then, never a new
    * round's header over an edit form.
    */
  def formHeader(round: Round, stored: Option[Round], user: User, filter: RoundsFilter,
      reading: Option[RoundPhases.Reading], contest: Option[ContestJury] = None)(implicit
      session: DBSession): Option[RoundHeader] =
    round.id match {
      case None    => Some(RoundHeader.forNewRound(filter))
      case Some(_) =>
        for {
          s <- stored
          header <- reading.fold(RoundHeader.load(s, user, MenuTab.Rules, Some(RoundOrigin.Rules), filter))(r =>
            RoundViewers.of(user, s).flatMap(v =>
              RoundHeader.of(s, v, r,
                // the facts of the header's buttons, from the contest the form read (no statement), where shown
                Option.when(RoundHeader.factsNeeded(v, r.phase))(contest.fold(
                  RoundActionFacts.forHeader(s, r.latestJob)
                )(RoundActionFacts.forHeader(_, r.latestJob))),
                MenuTab.Rules, Some(RoundOrigin.Rules), filter)))
        } yield header
    }

  /** "Count new files" runs here, one at a time: a full read of the round's candidates. */
  private[controllers] lazy val countContext: ExecutionContext =
    ExecutionContext.fromExecutor(Executors.newSingleThreadExecutor { (r: Runnable) =>
      val t = new Thread(r, "count-new-files")
      t.setDaemon(true)
      t
    })

  /** The round form as bound, without its criteria while criteria are turned off ([[services.CriteriaSwitch]]): the
    * criteria selects and `criteriaShown` a page or a hand-made POST sent are ignored, bound again without them, so a
    * new round gets none and an existing round keeps its stored ones (as a form without the selects does).
    */
  def withoutCriteria(bound: Form[EditRound], criteriaEnabled: Boolean): Form[EditRound] =
    if (criteriaEnabled || !bound.data.keys.exists(isCriteriaField)) bound
    else EditRound.editRoundForm.bind(bound.data.filterNot { case (k, _) => isCriteriaField(k) })

  /** `bound` without the texts for the jurors (directions, coordinator note, deadline, and the marker that the form had
    * them) when it posts a round given out ([[RoundEditState.givenOut]]): its texts are on "Jurors and voting"
    * (RoundReviewController.saveTexts), and a stale or crafted round form's are neither checked nor saved, so an
    * over-long text or a bad date never refuses the form for a field it does not show. A new round, or one being set
    * up or created, keeps them (its form's own check). saveEdit checks again under the round's lock.
    */
  def withoutGivenOutTexts(bound: Form[EditRound]): Form[EditRound] = {
    def isTextField(key: String) = EditRound.DetailFields(key) || key == "detailsShown"
    lazy val givenOut = bound.data.get("id").flatMap(_.toLongOption).flatMap(Round.findById(_))
      .exists(RoundEditState.givenOut)
    if (bound.data.keys.exists(isTextField) && givenOut)
      EditRound.editRoundForm.bind(bound.data.filterNot { case (k, _) => isTextField(k) })
    else bound
  }

  /** `bound` without the rating (the vote type and the highest rate, as stored instead, also when the form posts none,
    * as its page has none; the file score rule, the worst mark and the criteria, with the fields saying the form had
    * them) when it posts a round given out
    * ([[RoundEditState.givenOut]]): its rating is on "Jurors and voting" (RoundReviewController.saveRating, under the
    * round's lock, until its first cast vote), and a stale or crafted round form's is neither checked nor saved, as its
    * texts ([[withoutGivenOutTexts]]). The form's save then keeps the stored ones (`writeRating` keeps its check under
    * the round's lock for a round given out after this read).
    */
  def withoutGivenOutRating(bound: Form[EditRound]): Form[EditRound] =
    bound.data.get("id").flatMap(_.toLongOption).flatMap(Round.findById(_)).filter(RoundEditState.givenOut)
      .fold(bound)(stored =>
        EditRound.editRoundForm.bind(RatingChoice.replaced(bound.data.filterNot { case (k, _) => isRatingField(k) },
          stored.rates.id)))

  private def isRatingField(key: String): Boolean =
    key == RatingChoice.VoteTypeField || key == RatingChoice.MaxRateField || key == RatingChoice.LegacyField ||
      key == "averageRule" || key == "worstMark" || key == "worstMarkShown" || isCriteriaField(key)

  private def isCriteriaField(key: String): Boolean =
    key == "criteria" || key.startsWith("criteria[") || key == "criteriaShown"

  /** A re-apply's criteria refused in its transaction (rolled back): the message key. */
  final case class CriteriaRefused(messageKey: String, args: Seq[String] = Nil)
      extends RuntimeException(messageKey, null, false, false)

  /** The one form's save (no section) that finds its round given out under the round's lock: rolled back, answered as a
    * stale post (task B5's second fix round, G1).
    */
  case object GivenOutMeanwhile extends RuntimeException("the round was given out while its save waited for its lock")
      with NoStackTrace

  /** A posted top N refused by the files it would take (inside a tie, above them, none): the save is
    * shown again with this picker and the refusal (RoundController.checkCut).
    */
  final case class TopNRefused(picker: CutPicker, refusal: TopNCandidates.Msg)
      extends RuntimeException("top N refused", null, false, false)

  /** A top N not checked, nor its candidate cuts found: Commons didn't give the category filter's files. */
  val CommonsUnavailableKey = "top.n.commons.unavailable"

  /** "Count new files" not counted: Commons didn't give the category filter's files. */
  val CountCommonsUnavailableKey = "count.new.files.commons.unavailable"

  /** The cut control's own fields of the round form, outside its mapping: what a rated source's round
    * keeps of the cut (`cutKeep`, [[services.CutPicker.Keep]]; none from a form that didn't load the
    * control, which keeps a top N as it was), and a legacy round's held threshold, kept if it still takes
    * the cut's files (`cutHeldRate`, [[services.CutPicker.stored]]). Anything else is none.
    */
  object CutParams {
    private def field(request: Request[AnyContent], name: String): Option[String] =
      request.body.asFormUrlEncoded.flatMap(_.get(name)).flatMap(_.headOption).map(_.trim).filter(_.nonEmpty)

    def keep(request: Request[AnyContent]): Option[CutPicker.Keep] =
      field(request, CutPicker.KeepField).flatMap(CutPicker.Keep.parse)

    def heldRate(request: Request[AnyContent]): Option[BigDecimal] =
      field(request, CutPicker.HeldThresholdField).flatMap(EditRound.threshold)
  }

  /** Each round's row on the Rounds page (design D §9, 1; task C1 of
    * docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md): its phase, the menu of its tabs and where its name leads
    * ([[RoundHeader.row]]), for `user` as the page's `Secured` builder passes them, from the rounds' readings the page
    * read for all of them at once (`readings`, [[RoundPhases.readings]]: each round's as its own pages read it); in the
    * caller's session only the viewers' ([[RoundViewers.of]]: whether one judges a round).
    */
  def rows(user: User, rounds: Seq[Round], readings: Map[Long, RoundPhases.Reading],
      filter: RoundsFilter)(implicit session: DBSession): Map[Long, RoundHeader.Row] =
    rounds.flatMap(r =>
      r.id.flatMap(id =>
        readings.get(id).flatMap(reading =>
          RoundViewers.of(user, r).flatMap(RoundHeader.row(r, reading.phase, _, filter))).map(id -> _))).toMap

  /** The Rounds page's rounds being set up (UI-path plan §4 step 1, replacing #192's interim "Not
    * started – waiting for distribution"): each with its setup step from its latest distribution job,
    * derived from its [[RoundStartBlock]] as on its other pages ([[RoundNextStep.of]]), its matching files
    * read only for a round waiting in review. A round being distributed, or whose creation failed, was
    * cancelled or didn't finish, has none: its block's own state.
    *
    * @param distributions each round's latest distribution job
    * @param filesIn       the rounds' matching files as [[RoundPhases.readings]] read them (a round it lacks would read
    *                      its own; the page passes none)
    */
  def setupSteps(rounds: Seq[Round], distributions: Map[Long, Job], filesIn: Map[Long, Int])(implicit
      session: DBSession): Map[Long, RoundNextStep] =
    rounds.flatMap(r =>
      RoundNextStep.of(r, distributions.get(r.getId), filesIn.getOrElse(r.getId, RoundNextStep.inCount(r)))
        .map(r.getId -> _)).toMap

  /** A round's state in the Rounds page's Active column: its start block and, being set up, its setup step. */
  final case class StartState(block: RoundStartBlock, step: Option[RoundNextStep])

  /** Each round's [[StartState]], from its latest distribution job (`distributions`), as its phase ([[rows]]) and
    * Distribute's refusal read it; `steps`, [[setupSteps]] of the same jobs. A round that may be started has none.
    */
  def startStates(rounds: Seq[Round], distributions: Map[Long, Job], steps: Map[Long, RoundNextStep])
      : Map[Long, StartState] =
    rounds.flatMap(r =>
      steps.get(r.getId).map(_.block).orElse(RoundStartBlock.of(r, distributions.get(r.getId)))
        .map(b => r.getId -> StartState(b, steps.get(r.getId)))).toMap

  /** The round form's check of a posted cut ([[RoundController]]'s save, a re-apply, the source preview's
    * POST): a posted cut checked against the files it would take now (§10.4; one control, decided 2026-11-26),
    * and what the round stores of it (never both): a top N inside a tie, above the candidates or of none
    * is refused ([[RoundController.TopNRefused]], with the picker to choose again), and so is a legacy
    * round's two cuts posted as they were (a round keeps one now, chosen in the control); a valid N is
    * kept as posted (`cutKeep`): the top N, or a rated source's threshold ([[services.CutPicker.stored]]).
    * A threshold alone is kept as it is: any threshold is a cut (it can't fall inside a tie). With how a
    * cut was chosen, for the round's settings log; nothing without a top N.
    */
  def checkCut(roundsService: RoundService, round: Round, skipDqOf: Option[Long], uploadSaveAnyway: Boolean = false,
      preview: Boolean = false)(implicit request: Request[AnyContent]): (Round, Option[JsObject]) =
    round.topImages match {
      case Some(n) if round.previousIds.nonEmpty =>
        val keep = RoundController.CutParams.keep(request)
        roundsService.cutPicker(round, Some(n), skipDqOf, includeVoteChoices = true)
          .fold((round.copy(prevMinAvgRate = None), Option.empty[JsObject])) { found =>
            val picker = found.copy(heldThreshold = RoundController.CutParams.heldRate(request))
            // a legacy round's top N and threshold posted as stored (the control not loaded): one is chosen
            if (round.prevMinAvgRate.isDefined && keep.isEmpty && !picker.levels) {
              val held = picker.holding(Some(n), round.prevMinAvgRate, None)
              throw RoundController.TopNRefused(held,
                held.pick.map(_.msg).getOrElse(
                  TopNCandidates.Msg(TopNCandidates.NoCandidatesKey)))
            }
            // the source preview (`preview`) of an upload-date rule while files it ranks are not checked yet: what
            // their lookup may change (no file ranked, fewer than N, N inside a tie) is checked by the preview's job
            // once it has looked them up (RoundSourcePreviewHandler's cut check of a top N), which ends with the same
            // message; only an N below 1 is refused here. A cut kept as a threshold stays one (it can't fall inside a
            // tie), as without the deferral
            val afterLookup = preview && round.uploadWindow.isDefined && picker.ranking.unchecked > 0
            picker.result.refusal(n).filterNot(_ => afterLookup && n >= 1).foreach(msg =>
              throw RoundController.TopNRefused(picker.holding(Some(n), None, keep), msg))
            // with an upload-date rule (V121), a top N is checked only once all its ranked files' first uploads
            // are known: the fill looks the others up before ranking, which could change the cut. Refused, naming
            // the first of them, unless "Save anyway" was ticked (files Commons never answers stay unchecked, so
            // the refusal alone could block the round for good): then the fill decides, and its Rank step's
            // backstop (TopNCheckedParam) stops it with the tie's message if the cut then falls inside a tie. Not
            // for the source preview (`preview`), which writes nothing: its page says how many it left out
            if (round.uploadWindow.isDefined && picker.ranking.unchecked > 0 && !uploadSaveAnyway && !preview)
              throw RoundController.TopNRefused(picker.holding(Some(n), None, keep),
                TopNCandidates.Msg(RoundController.UploadUncheckedTopNKey,
                  Seq(picker.ranking.unchecked, picker.ranking.uncheckedTitles.mkString(" · "))))
            val kept = picker.copy(keep = keep.getOrElse(CutPicker.Keep.Top))
            val (top, threshold) = kept.stored(n)
            (round.copy(topImages = top, prevMinAvgRate = threshold), Some(kept.basis(n, threshold)))
          }
      // no previous rounds: no cut to keep
      case Some(_) => (round.copy(prevMinAvgRate = None), None)
      // a threshold alone: kept only from a rated head previous round, the one the fill applies it to
      // (DistributeImages.perImageFilters); none from a yes/no one or without previous rounds, where
      // it would be shown (the locked form, the contest's health) but never applied
      case None =>
        // (a read of its own: the cut's check may read Commons, so no read is held across it)
        val applies = round.prevMinAvgRate.isDefined &&
          PoolTxRunner.read(implicit s => roundsService.previousRounds(round)).headOption.exists(p => !p.isBinary)
        (if (applies) round else round.copy(prevMinAvgRate = None), None)
    }

  /** The special nominations the round form offers in the contest: Wiki Loves Monuments in Ukraine's of its year. */
  def specialNominations(contestId: Long): Seq[SpecialNomination] =
    ContestJuryJdbc
      .findById(contestId)
      .map { contest =>
        if (contest.name == "Wiki Loves Monuments" && contest.country == "Ukraine")
          SpecialNomination.nominations
            .filter(_.years.contains(contest.year))
            .sortBy(_.name)
        else Nil
      }
      .getOrElse(Nil)

  /** A file list pasted while another source is chosen: refused (the list would be ignored). */
  val ListNotChosenKey = "round.source.list.unused"

  /** "Also add these files to the contest's files" ticked without "Yes, add them" (V123, the workflow review's Q9). */
  val ToContestConfirmKey = "round.to.contest.confirm.required"

  /** "Also add these files to the contest's files" as the round form and a source edit's apply page show it: what it
    * would do to the contest's files ([[services.ImageService.linkPlan]]), and whether the round has it on already
    * (then no confirmation is asked: the files join as each search takes them).
    */
  final case class ToContestView(plan: ImageService.LinkPlan, storedOn: Boolean) {

    /** "Yes, add them" is asked: the setting off, and something would be added. */
    def asks: Boolean = !storedOn && plan != ImageService.LinkPlan.Shared

    /** The confirmation's text: the files join the contest's files for good, and the switch to its own file list. */
    def confirmText(implicit messages: Messages): String = plan match {
      case ImageService.LinkPlan.Switch(Some(from), files) =>
        messages("round.to.contest.confirm.switch", files, from)
      case ImageService.LinkPlan.Switch(None, _) => messages("round.to.contest.confirm.new")
      case _                                     => messages("round.to.contest.confirm")
    }

    /** Nothing can be added (the contest's files are a category another contest uses too): said under the box. */
    def shared: Boolean = plan == ImageService.LinkPlan.Shared
  }

  /** The round form's CSV file field (R6a, File list). */
  val SourceFileField = "sourceFile"

  /** A CSV file and a typed list both posted: refused, neither dropped silently. */
  val ListAndFileKey = "round.source.csv.both"

  /** The round form's flag (R6a): its saved list is too long to show in the list box
    * ([[RoundSourceSnapshot.InlineChars]]) and is kept, unless a file or a typed list replaces it.
    */
  val SourceListKeptField = "sourceListKept"

  /** Lines typed into the box of a kept saved list ([[SourceListKeptField]], review F40): they would replace the
    * whole list, so they are refused; a CSV file replaces it (the round form and the source edit page).
    */
  val KeptTypedKey = "round.source.list.kept.typed"

  /** The fields the round form's body parser makes of its CSV file ([[uploadedFields]]): the list's text, or
    * the refusal's key and arguments.
    */
  val UploadedListKey = FormFileParser.ConvertedPrefix + SourceFileField + ":list"
  val UploadedRefusalKey = FormFileParser.ConvertedPrefix + SourceFileField + ":refused"

  /** The round form's CSV file ([[SourceFileField]], R6a) as its list's text ([[RoundListCsv.toList]]: one line
    * per row, a row's `file_id` kept), or its refusal: converted in the body parser ([[FormFileParser]]), once,
    * under its permit, so that the file's bytes never reach the action. Another file field gives nothing.
    */
  def uploadedFields(field: String, bytes: Array[Byte]): Map[String, Seq[String]] =
    if (field != SourceFileField) Map.empty
    else RoundListCsv.toList(bytes) match {
      case Right(list)   => Map(UploadedListKey -> Seq(list))
      case Left(refused) => Map(UploadedRefusalKey -> (refused.key +: refused.args.map(_.toString)))
    }

  /** The round form's request with its uploaded CSV file's list ([[uploadedFields]]) as the list box's text, or
    * the request and the file's refusal, shown at the list. The box may be empty or hold the round's saved list
    * (a re-apply form shows it there): its text is replaced; another typed list is refused ([[ListAndFileKey]]).
    * A file replaces a kept saved list ([[SourceListKeptField]] dropped: a refused form then asks for the file
    * again, never shows the saved list as kept). `savedList`: the saved list of a round the user administers
    * (another round's is never read). Without a file: a kept saved list and an empty box, the saved list (the
    * flag kept); a typed list, refused ([[KeptTypedKey]]), the saved list and the flag kept; else the request as
    * it is.
    */
  def withUploadedList(request: Request[AnyContent], savedList: Long => Option[String])
      : (Request[AnyContent], Option[RoundListCsv.Refused]) = {
    def withFields(f: Map[String, Seq[String]]) = request.withBody[AnyContent](AnyContentAsFormUrlEncoded(f))
    request.body.asFormUrlEncoded match {
      case Some(data) if data.contains(UploadedListKey) || data.contains(UploadedRefusalKey) =>
        val fields = data -- Seq(UploadedListKey, UploadedRefusalKey, SourceListKeptField)
        val typed = fields.get("sourceFileList").flatMap(_.headOption).filter(_.trim.nonEmpty)
        lazy val saved = fields.get("id").flatMap(_.headOption).flatMap(_.trim.toLongOption).flatMap(savedList)
        if (typed.exists(t => !saved.exists(RoundSourceSnapshot.sameLines(_, t))))
          (withFields(fields), Some(RoundListCsv.Refused(ListAndFileKey)))
        else data.get(UploadedRefusalKey).flatMap(_.headOption) match {
          case Some(key) =>
            val args = data(UploadedRefusalKey).tail.map(a => a.toLongOption.getOrElse(a))
            (withFields(fields), Some(RoundListCsv.Refused(key, args)))
          case None => (withFields(fields.updated("sourceFileList", data(UploadedListKey).take(1))), None)
        }
      case Some(data) if data.get(SourceListKeptField).exists(_.contains("true")) =>
        val saved = data.get("id").flatMap(_.headOption).flatMap(_.trim.toLongOption).flatMap(savedList)
        // lines typed into the kept list's box (read only there, review F40) would replace the whole list: refused,
        // the saved list kept
        if (data.get("sourceFileList").exists(_.exists(_.trim.nonEmpty)))
          (withFields(saved.fold(data - "sourceFileList")(s => data.updated("sourceFileList", Seq(s)))),
            Some(RoundListCsv.Refused(KeptTypedKey)))
        // the saved list kept, not shown (too long to post back), and nothing typed: the saved list
        else saved.fold((request, None: Option[RoundListCsv.Refused]))(saved =>
          (withFields(data.updated("sourceFileList", Seq(saved))), None))
      case _ => (request, None)
    }
  }

  /** The form's list box for a saved list (R6a): the list if it fits ([[RoundSourceSnapshot.InlineChars]]), else
    * none and the kept flag ([[SourceListKeptField]]), the list staying on the server (too long to post back
    * within the form's 2 MB). For the round form and the source edit page (R2b).
    */
  def withSavedList(form: Form[EditRound], saved: Option[String]): Form[EditRound] =
    if (saved.exists(_.length > RoundSourceSnapshot.InlineChars)) kept(form) else form

  private def kept(form: Form[EditRound]): Form[EditRound] =
    form.copy(data = form.data - "sourceFileList" + (SourceListKeptField -> "true"))

  /** A refused save's form filled again from what it bound (`Form.fill`, which has no [[SourceListKeptField]]):
    * kept as the request ([[withUploadedList]]'s) had it, so that a saved list kept on the server stays kept, not
    * shown and not asked for again. The request keeps the flag only when the list was not replaced (no file, an
    * empty box): the bound list is then the saved one.
    */
  def keptAgain(form: Form[EditRound], request: Request[AnyContent]): Form[EditRound] =
    if (request.body.asFormUrlEncoded.flatMap(_.get(SourceListKeptField)).exists(_.contains("true"))) kept(form)
    else form

  /** The form was posted from a distributed round's source edit page (its hidden `sourcePreview` field, R2b). */
  def sourcePreviewPosted(request: Request[AnyContent]): Boolean =
    request.body.asFormUrlEncoded.flatMap(_.get("sourcePreview")).exists(_.contains("true"))

  /** The contest a POST of the round form is about ([[RoundController.saveRound]]'s and [[RoundController.cutList]]'s
    * checks run as the user there): an existing round's (`id`, read as the form binds it) own contest as stored,
    * whatever `contest` names; a new round's posted `contest`; None for a round id that names no round (the save's 404)
    * and a form naming neither.
    */
  def contestOfSave(data: Map[String, Seq[String]]): Option[Long] =
    formLong(data, "id").fold(formLong(data, "contest"))(id => Round.findById(id).map(_.contestId))

  /** The stored round a POST of the round form names (`id`) when it posts another `contest` than the round's own:
    * refused with the round's own denial (`round_in_other_contest`) before the posted contest is checked, so the log
    * names the round and its contest. None when they agree, either is missing, or the id names no round.
    */
  def roundOfOtherContest(data: Map[String, Seq[String]]): Option[Round] =
    for {
      id <- formLong(data, "id")
      posted <- formLong(data, "contest")
      stored <- Round.findById(id) if stored.contestId != posted
    } yield stored

  private def formLong(data: Map[String, Seq[String]], name: String): Option[Long] =
    data.get(name).flatMap(_.headOption).flatMap(_.toLongOption)

  /** The round form was posted in its re-apply state (its hidden `reapply` field, P3-5). */
  def reapplyPosted(request: Request[AnyContent]): Boolean =
    request.body.asFormUrlEncoded.flatMap(_.get("reapply")).exists(_.contains("true"))

  /** The text of a refusal by our own checks of a round's settings (`require`, in
    * [[RoundService]] and the distribution), without its prefix; None for any other failure.
    */
  def refusal(e: Throwable): Option[String] = e match {
    case e: IllegalArgumentException =>
      Option(e.getMessage).filter(_.startsWith(RequirementFailed)).map(_.stripPrefix(RequirementFailed).take(500))
    case _ => None
  }

  private val RequirementFailed = "requirement failed: "

  /** The round form's note beside the score rule of a rated round with a vote of stars: saving
    * another rule re-scores and re-orders its results on every page at once (reads compute the
    * score from the rule-independent votes and counts; nothing runs in the background), a
    * distribution already queued keeps the rule it was queued with, and `laterRounds` took files
    * by its scores (a top-N or a minimum score) when they were distributed.
    *
    * @param storedRule the round's saved rule, which the page's script compares the select with
    */
  final case class ScoreRuleWarning(storedRule: AverageRule, laterRounds: Seq[Round]) {

    /** The later rounds as the note names them (views.RoundLabel): one, by its label after the note's "Round"; more,
      * listed after the note's colon, each as "Round “Top”" or "Round 3" (review I4: no plural "Rounds" before a
      * mix of names and numbers).
      */
    def laterRoundsText(implicit messages: Messages): String = laterRounds match {
      case Seq(one) => RoundLabel.of(one)
      case many     => many.map(r => messages("round") + " " + RoundLabel.of(r)).mkString(", ")
    }
  }

  object ScoreRuleWarning {

    /** The warning for round `roundId` of the contest's `rounds`, if a rated round with a vote of
      * stars: with none (no vote, or worst marks only) every file scores 0 under every rule. Read in the caller's read.
      */
    def of(roundId: Long, rounds: Seq[Round])(implicit session: DBSession): Option[ScoreRuleWarning] =
      rounds.find(_.id.contains(roundId)).filter(_.isRated).filter(_ => VoteJdbc.hasStarVote(roundId)).map { round =>
        ScoreRuleWarning(round.averageRule, laterRounds(roundId, rounds))
      }

    /** The rounds that took a top-N or a minimum score from round `roundId`, by number. */
    def laterRounds(roundId: Long, rounds: Seq[Round]): Seq[Round] =
      rounds
        .filter(r =>
          r.deletedAt.isEmpty && r.previousIds.contains(roundId) &&
            (r.topImages.exists(_ > 0) || r.prevMinAvgRate.isDefined))
        .sortBy(_.number)
  }

  private[controllers] val TokenPattern = "[0-9a-fA-F-]{36}".r

  /** Whether "Jurors and voting" shows the round's rating in `phase`, to one who opens it: the jurors form's at step 3
    * (Ready, round/jurorsForm), the Rating section once the round is given out or held ([[RoundJurorsPage.Phases]]).
    * Before its files are checked the page has the step's "not yet" content, while it is created its state only.
    */
  private def jurorsPageRates(phase: Phase): Boolean = phase == Phase.Ready || RoundJurorsPage.Phases(phase)

  /** Whether `viewer` reads the round's rating on its statistics (question B5; the fix round's R5): wherever "Jurors and
    * voting" does not give it to them through a link, asked of the menu's own state (flow.RoundMenuRule): an organizer,
    * whose tab is text or hidden; those who administer the round where their tab is not a link ("not yet": its files
    * being matched, none matched, a re-apply unfinished) or its page has no rating ([[jurorsPageRates]]: while the round
    * is created).
    */
  def readsRatingOnStat(viewer: Viewer, phase: Phase): Boolean = {
    val jurorsLink = RoundMenuRule.of(phase, viewer).exists(_.contains(MenuTab.Jurors -> TabState.Open))
    viewer != Viewer.Juror && !(jurorsLink && jurorsPageRates(phase))
  }

  /** The number of jurors chosen for a round not yet given out (its `round_user` rows: the creation's, or the review's
    * Distribute, queued, failed, cancelled or unfinished), for the statistics' jurors line (the fix round's R5: Round
    * info said it in every phase); None once given out (the jurors table lists them), with no juror chosen, or for a
    * viewer without the organisation info.
    */
  def jurorsChosen(user: User, round: Round)(implicit session: DBSession): Option[Int] =
    Option.when(round.distributing && user.canViewOrgInfo(round))(
      RoundUser.byRoundId(round.getId).map(_.userId).distinct.size).filter(_ > 0)

  /** The statistics' rating line: the vote type and highest rate; a rated round's worst mark and criteria, by name. */
  def ratingLine(round: Round)(implicit messages: Messages, session: DBSession): Seq[(String, String)] = {
    val names = if (round.isRated) RoundCriterion.ofRound(round.getId).map(_.name) else Nil
    val snap = RoundChanges.values(round, names)
    def value(f: String) = RoundChangeText.value(f, snap.getOrElse(f, JsNull))
    Seq("rates" -> value("rates")) ++
      Option.when(round.isRated)("worstMark" -> value("worstMark")) ++ Option.when(names.nonEmpty)(
        "criteria" -> value("criteria"))
  }

  /** The fields of the round form a round given out posts as stored (task B5: the base of a section's save): its id,
    * contest, number and the jurors' role, the filters the form requires as stored (the save of a round given out
    * writes no filter), its name and its "Leave out conflicts of interest". Its rating, texts, jurors per file, criteria
    * and source are not posted, so the save keeps them (their `…Shown` fields absent).
    */
  def storedFields(stored: Round): Map[String, String] = Map(
    "id" -> stored.getId.toString, "contest" -> stored.contestId.toString, "number" -> stored.number.toString,
    "roles" -> "jury", "minMpx" -> stored.minMpx.fold("No")(_.toString),
    "minSize" -> stored.minImageSize.fold("No")(_.toString),
    "mediaType" -> stored.mediaType.getOrElse(MediaType.All), "name" -> stored.name.getOrElse(""),
    "excludeCoi" -> stored.excludeCoi.toString)

  /** A POST of the round form (the save, the source preview) whose body is not a form (JSON, text, none): the 400 page,
    * logged as `form_refused` with `error.invalid`, nothing read of it, nothing saved (task B5's fix round, F1).
    */
  def notAForm(user: User, request: Request[AnyContent])(implicit messages: Messages): Result = {
    implicit val header: RequestHeader = request
    FormRefusal.refused(FormId, user, None, None, Seq("error.invalid"))(
      Results.BadRequest(views.html.errorPage(Some(user), "error.title", "error.invalid")(messages, request)))
  }

  /** The round form's id in `form_refused` and `resubmit_dropped` lines. */
  val FormId = "round"

  /** A rating type change refused: the round left its setup meanwhile (#184). */
  val RatesLockedKey = "round.rates.locked"

  /** A round form's page: never stored by the browser, so Back asks the server again (the
    * new-round form's history entry then resolves its token, [[RoundController.newRound]]).
    */
  /** "Count new files": candidates with no recorded upload time yet, which the fill looks up first (V121). */
  val UploadUncheckedCountKey = "round.upload.count.unchecked"

  /** "Count new files" of a Commons category round (R6b, review F52, G3): counted from the category's last
    * reading, at the time its fill finished (`.untimed` without one); not read yet: `.reading`, `.failed` or
    * `.unread` instead. "Distribute new files" reads it again.
    */
  val CategoryReadCountKey = "count.new.files.commons.category"

  /** The time of a Commons category's last reading beside "Count new files", in UTC. */
  val ReadAtFormat: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'").withZone(ZoneOffset.UTC)

  /** A top N with a date rule refused while its ranked files include some with no recorded upload time (V121). */
  val UploadUncheckedTopNKey = "round.upload.topn.unchecked"

  def formPage(result: Result): Result = result.withHeaders("Cache-Control" -> "no-store")

  /** A round saved from a new-round form whose token was posted or opened again: its File rules,
    * saying so ("Round N is saved. You can change its settings here."), with `more` flashed too, and the request's
    * Rounds page's filter (File rules takes no origin).
    */
  def toSavedRound(saved: Round, messages: Messages, more: (String, String)*)(implicit request: RequestHeader): Result =
    Results.Redirect(RoundOrigin.url(RoundOrigin.Rules, saved, RoundOrigin.filterOf(request)))
      .flashing((("success" -> messages("round.saved.edit.here", RoundLabel.of(saved)(messages))) +: more): _*)

  /** A new-round form's token as its address carries it: trimmed, in its own format (a UUID's), else none. */
  def validToken(given: Option[String]): Option[String] = given.map(_.trim).filter(TokenPattern.matches)

  /** The rounds a refusal shown now may name ([[views.RoundLabel.relabel]]): `round` first, then its contest's others
    * (a later round that takes its files, a round to leave out); a new round's form, its contest's.
    */
  def labelRounds(round: Round)(implicit session: DBSession): Seq[Round] = round +: Round.findByContest(round.contestId)

  /** [[labelRounds]] for a refusal (of a form, of a write or of a job's queueing, its transaction ended): a read of its
    * own, after it, on the refusal's path only, never inside another read or transaction.
    */
  def labelRoundsAfter(round: Round): Seq[Round] = PoolTxRunner.read(implicit s => labelRounds(round))

  /** `form`'s errors as the page names its rounds ([[views.RoundLabel.relabel]] by [[labelRounds]] of `round`): a
    * check of the form's own (a round to leave out still being distributed) names a round by its number. The
    * contest's rounds are read only for an error whose message names one ([[labelRoundsAfter]]: the form refused).
    */
  def labelErrors[T](form: Form[T], round: Round)(messages: Messages): Form[T] = {
    lazy val rounds = labelRoundsAfter(round)
    form.copy(errors = form.errors.map { e =>
      if (RoundLabel.roundArgs(e.message)(messages).isEmpty) e
      else e.copy(args = RoundLabel.relabel(e.message, e.args, rounds)(messages))
    })
  }

  /** Whether a round of `rounds` other than `roundId` takes files from it (a previous round of it). */
  def takenFrom(roundId: Long, rounds: Seq[Round]): Boolean =
    rounds.exists(r => !r.id.contains(roundId) && r.deletedAt.isEmpty && r.previousIds.contains(roundId))

  /** The posted settings of a round form, as a hash: its fields without the CSRF and submission
    * tokens and the button pressed, each field's values in order, the "Add files" list's lines
    * trimmed and sorted. Compared, never stored or logged ([[SavedForms]]).
    */
  def postedHash(request: Request[AnyContent]): String = {
    val data = request.body.asFormUrlEncoded.getOrElse(Map.empty) -- Seq("csrfToken", "submitToken", "next")
    val fields = data.toSeq.map { case (key, values) =>
      key -> (if (key == "fileList") values.flatMap(_.split("\r?\n")).map(_.trim).filter(_.nonEmpty).sorted
              else values.sorted)
    }.sortBy(_._1)
    val text = fields.map { case (key, values) => key + "\u0001" + values.mkString("\u0002") }.mkString("\u0000")
    // an in-memory equality check, not a secret: two MurmurHash3 seeds and the length (no
    // MessageDigest outside the password hasher and API tokens, RawSqlSpec)
    val h1 = MurmurHash3.stringHash(text)
    val h2 = MurmurHash3.stringHash(text, 0x5f3759df)
    f"$h1%08x$h2%08x-${text.length}"
  }

  /** The hash of the form each token saved a round from ([[postedHash]]), in memory only, for an
    * hour, at most [[MaxEntries]]: a repost of the token is a double click (`same`) or edits that
    * are not applied (`changed`; after a restart, always `changed`, the safe side). Never stored or
    * logged (problem-monitoring plan §2.3).
    */
  object SavedForms {
    val MaxAgeMillis: Long = 60L * 60 * 1000
    val MaxEntries = 10000
    private val hashes = new ConcurrentHashMap[String, (String, Long)]()

    def remember(token: String, hash: String, now: Long = System.currentTimeMillis()): Unit = {
      hashes.entrySet().removeIf(e => now - e.getValue._2 > MaxAgeMillis)
      if (hashes.size >= MaxEntries) {
        import scala.jdk.CollectionConverters._
        hashes.entrySet().asScala.toSeq.sortBy(_.getValue._2).take(hashes.size - MaxEntries + 1)
          .foreach(e => hashes.remove(e.getKey))
      }
      hashes.put(token, (hash, now))
    }

    def same(token: String, hash: String, now: Long = System.currentTimeMillis()): Boolean =
      Option(hashes.get(token)).exists { case (saved, at) => saved == hash && now - at <= MaxAgeMillis }

    def size: Int = hashes.size
  }

  /** The token a refused new-round form comes back with: the posted one, unless a round (a deleted
    * one) holds it; then a fresh one, so the form keeps its double-submit and Back protection.
    */
  def formToken(posted: Option[String]): Option[String] =
    // a read of its own, on the refusal's path
    PoolTxRunner.read(implicit s => posted.filterNot(Round.submitTokenTaken)).orElse(Some(newSubmitToken()))

  /** A one-time token for a new-round form (see RoundService.submit). */
  def newSubmitToken(): String = UUID.randomUUID().toString

  /** The submission token the new-round form sent, if it is one. */
  def submitToken(request: Request[AnyContent]): Option[String] =
    request.body.asFormUrlEncoded
      .flatMap(_.get("submitToken"))
      .flatMap(_.headOption)
      .map(_.trim)
      .filter(TokenPattern.matches)
}

/** The round form's state beyond its form and lists ([[RoundController]], editRound.scala.html).
  *
  * @param edit           which settings can change now, and why not ([[RoundEditState]], shared with the Round info
  *                       page): the re-apply state, the rating type, the criteria, the jurors per file, "Edit source
  *                       and filters…" beside a distributed round's source, "Leave out conflicts of interest" held
  *                       while a change is half applied
  * @param waiting        its files waiting for a juror: "Also give out the N waiting files"
  * @param frame          the round's frame (round/frame; part A of docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md):
  *                       the bar of rounds, the round's header and menu (round/menu; design D, step 3) with File rules
  *                       current, the tab's help line; a new round's: its three steps, no bar; None for a viewer without
  *                       a menu (none opens the form) or a round whose stored row is gone
  * @param resolveUrl     a new round's form: its URL with its token, for the page's history entry
  * @param waitFor        a save refused to wait for another round's job: that job (Q7)
  * @param summaryHeading the error summary's heading, if not "Nothing was saved" (a saved edit's refused distribution)
  * @param cutPicker      the cut control, rendered with the page after a save refused its cut (§10.4); otherwise cut-list.js loads it in place
  * @param rules          File rules' sections (design D, step 5; task B3): each open or read by flow.RoundActions, the
  *                       read rows' values; None for a new round (every section open)
  */
final case class RoundFormState(
    edit: RoundEditState = RoundEditState.NewRound,
    waiting: Option[Long] = None,
    frame: Option[RoundFrame] = None,
    resolveUrl: Option[String] = None,
    waitFor: Option[RoundFormWait] = None,
    summaryHeading: Option[String] = None,
    cutPicker: Option[CutPicker] = None,
    contestFileCount: Option[Long] = None,
    // the contest (its upload dates and timezone, V121) and the round's saved upload window
    contest: Option[ContestJury] = None,
    storedUpload: Option[UploadWindow] = None,
    rules: Option[RoundRulesPage] = None,
    // "Also add these files to the contest's files" (V123): its confirmation and note (Q9)
    toContest: Option[RoundController.ToContestView] = None,
    // a refused POST of File rules of a round given out: the section that posted it, or a stale post
    // (RoundRulesPage.Posted; task B5)
    posted: Option[String] = None
) {

  /** The round's header and menu, the frame's. */
  def header: Option[RoundHeader] = frame.map(_.header)

  /** The form re-applies the round's filters: it posts `reapply`, names its button Re-apply, and has the filters, the
    * source and the upload dates to change. One value for all of them: the round form's own state ([[RoundEditState]]:
    * held in review with no vote and no job) and File rules' Which files open (flow.RoundActions, from the phase's
    * reading), so that a job read by one and not the other never gives a form that posts `reapply` without the filters,
    * or the filters without `reapply`.
    */
  def reapply: Boolean = edit.reapply && rules.forall(_.open(RoundRulesPage.Files))

  /** The form has the round's source, filters and upload dates to change: a new round's, and a re-apply's ([[reapply]]). */
  def filtersPosted: Boolean = edit.isNew || reapply
}

/** The round form's conflicts of interest ([[RoundController]]): the contest's, the round's,
  * those without an author; whether the round leaves them out already (saving it ticked then
  * changes nothing, so nothing is confirmed), and whether a save would not disqualify them (`refused`: being set up or
  * frozen, where it sets the flag at most). An open round is asked as a stopped
  * one: the question says it is paused for its jurors meanwhile.
  */
final case class CoiCounts(conflicts: Int, inRound: Option[Int], withoutAuthor: Long, excluded: Boolean = false,
    refused: Boolean = false) {

  /** The files a save of the ticked box would disqualify, for the browser's confirm. */
  def toConfirm: Int = if (excluded || refused) 0 else inRound.getOrElse(0)

  def describe(implicit messages: Messages): String =
    inRound.fold(messages("coi.count", conflicts))(n =>
      messages("coi.count.round", n, conflicts) + " " +
        messages("coi.exclude.edit")) +
      (if (withoutAuthor > 0) " " + messages("coi.without.author", withoutAuthor) else "")
}

case class SelectRound(roundId: String, active: Boolean)

case class SetRoundUser(roundId: String, userId: String, active: Boolean)

case class RoundStat(
    jurors: Seq[User],
    round: Round,
    rounds: Seq[Round],
    byUserCount: Map[Long, Int],
    byUserRateCount: Map[Long, Map[Int, Int]],
    total: Int,
    totalByRate: Map[Int, Int],
    deletedFiles: Int = 0,
    deletedCounted: Int = 0
)
// deletedFiles: the round's files deleted on Commons (ImageJdbc.roundDeletedFiles);
// deletedCounted: those of them still in its galleries and results
