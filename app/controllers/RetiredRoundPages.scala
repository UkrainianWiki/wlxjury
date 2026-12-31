package controllers

import db.scalikejdbc.RoundImageJdbc
import db.scalikejdbc.{Round, TxRunner, User}
import modules.BlockingExecutionContext
import play.api.Logger
import play.api.i18n.I18nSupport
import play.api.mvc.{AnyContent, ControllerComponents, EssentialAction, Request, RequestHeader, Result}
import services.distribution.RoundSourceSnapshot

import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import javax.inject.Inject

/** The retired addresses of a round's pages (design D, docs/plans/2026-12-04-round-pages-d.md): each a GET that only
  * redirects (303) an address a round's page no longer has to where its content lives now. Nothing else belongs here:
  * no page, no state change, no POST (a form's POST stays with its page's controller). The steps of design D that
  * retire a page add its redirect here (the Disqualified files page, here since step 4's part 2; a list's lines, since
  * its part 3; the round form and Round info, since step 5; the source edit page, since its part 2), never in the page's
  * own controller.
  *
  * Each action keeps the builder, the permission and the round check of the page it was (or of its old controller):
  * one who may not open the target gets the page's refusal (403, 404, the sign-in page), never a redirect that then
  * refuses, so that a redirect tells nothing about a round. The target is built by the reverse router from parsed
  * values, never a URL taken from the request. Each redirect writes one INFO line on `round.retired` with the fixed
  * name of its address and the account's, the round's and the contest's ids ([[RetiredRoundPages.used]]), so that their
  * use can be checked before they go.
  *
  * When the set goes (question C5 of docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md, decided 2026-12-08): the
  * maintainer reads the `round.retired` log four weeks after the release that has design D's step 6 (the Rounds row and
  * the clean-up), and says when. No date is set before then.
  *
  * Removing the set, once the log shows the addresses unused, deletes together (the one list; `conf/routes` and
  * docs/ui/practices.md §3.7 point here):
  *  - this class (with its helpers `choiceUrl` and `movedTo`) and the block "RETIRED ROUND PAGES" of `conf/routes`;
  *  - `controllers.round.header.RetiredRoundPagesSpec`, which holds the block and the class to each other;
  *  - the retired-address examples of `controllers.round.edit.steps.RoundRulesPageSpec` ("the retired address …/edit", "… …/info",
  *    "… …/source/edit");
  *  - the `round.retired` logger lines of `conf/logback.xml` and `conf/logback-production.xml`, and its sentence in
  *    docs/operations/practices.md §1.3;
  *  - this file's entry in `security.access.SeriesReachGuardSpec`'s derived opt-ins;
  *  - the old-address examples of `controllers.round.files.RoundFilesPageSpec` ("the review page's old addresses"),
  *    `RoundFilesDisqualifiedSpec` ("the retired page's address, …/conflicts", and its old address in two examples),
  *    `RoundFilesLinesSpec` ("the old address of a list's lines"), `RoundFilesStatementsSpec` (the old address in its
  *    lines example), `RoundJurorsAuthorizationSpec`, `RoundReassignAuthorizationSpec` and
  *    `RoundQuorumAuthorizationSpec` (their GETs of `…/add-juror`, `…/reassign-juror`, `…/quorum`).
  */
class RetiredRoundPages @Inject() (
    cc: ControllerComponents,
    blocking: BlockingExecutionContext,
    tx: TxRunner
) extends SecuredController(cc)
    with I18nSupport {

  import RetiredRoundPages._
  import RoundJurorsPage.Section

  /** The old add page's address: to the page's add section, the juror chosen (`add`), the donors ticked kept. */
  def addJuror(id: Long, juror: Option[Long]): EssentialAction =
    withAuthOn(blocking)(rolePermission(User.ADMIN_ROLES, derived = true)) { sessionUser => implicit request =>
      withAdminRound(sessionUser, id) { (user, round) =>
        used(AddJuror, user, round)
        SeeOther(choiceUrl(round, juror.map("add" -> _.toString), Some("donor"), request, Section.Add.anchor))
      }
    }

  /** The old reassign page's address: to the page's reassign of the juror (`reassign`), the receivers ticked kept; with
    * no juror, the page's jurors.
    */
  def reassignJuror(id: Long, juror: Option[Long]): EssentialAction =
    withAuthOn(blocking)(rolePermission(User.ADMIN_ROLES, derived = true)) { sessionUser => implicit request =>
      withAdminRound(sessionUser, id) { (user, round) =>
        used(ReassignJuror, user, round)
        SeeOther(choiceUrl(round, juror.map("reassign" -> _.toString), Some("receiver"), request,
          if (juror.isDefined) Section.ReassignPreviewAnchor else Section.Reassign.anchor))
      }
    }

  /** The old jurors-per-file preview's address: to the page's jurors per file, the number chosen (`to`) as `perFile`,
    * for everyone its builder admits (the page says the rest; decided in part 2's fix wave of the jurors page).
    */
  def quorum(id: Long, to: Option[Int]): EssentialAction =
    withAuthOn(blocking)(rolePermission(RoundReviewController.ViewRoles, derived = true)) {
      sessionUser => implicit request =>
        withViewRound(sessionUser, id, RoundReviewController.ViewRoles) { (user, round) =>
          used(Quorum, user, round)
          SeeOther(choiceUrl(round, to.map("perFile" -> _.toString), None, request, Section.PerFile.anchor))
        }
    }

  /** The review page's old address, `…/review` (before design D's step 4): to its place on Matching files
    * ([[RetiredRoundPages.movedTo]]), with the review page's own check first.
    */
  def review(id: Long, status: Option[String], page: Int, region: String, country: Option[String]): EssentialAction =
    withAuthOn(blocking)(rolePermission(RoundReviewController.ViewRoles, derived = true)) {
      sessionUser => implicit request =>
        withReviewRound(sessionUser, id) { (user, round) =>
          used(Review, user, round)
          Redirect(movedTo(request, status)(
            routes.RoundReviewController.files(round.getId, _, page, region, country).url))
        }
    }

  /** A file's large view at the review page's old address, `…/review/file/{pageId}`: to its new one, as [[review]]. */
  def reviewFile(id: Long, pageId: Long, status: Option[String], region: String, country: Option[String])
      : EssentialAction =
    withAuthOn(blocking)(rolePermission(RoundReviewController.ViewRoles, derived = true)) {
      sessionUser => implicit request =>
        withReviewRound(sessionUser, id) { (user, round) =>
          used(ReviewFile, user, round)
          Redirect(movedTo(request, status)(
            routes.RoundReviewController.file(round.getId, pageId, _, region, country).url))
        }
    }

  /** The Disqualified files page's old address, `…/conflicts` (before design D's step 4, part 2): to Matching files'
    * Disqualified tab (`…/files?tab=dq`), with the Rounds page's filter of the request; `from` and anything else dropped.
    * The old page's own builder, permission and round check first ([[User.canViewRoundConflicts]]: the round's
    * contest's admins and organizers, root, a series grant's derived role), so a refusal is the old page's. A link's
    * fragment (`#coi`, the conflicts' section, which the tab has) is the browser's: it survives the redirect.
    */
  def conflicts(id: Long): EssentialAction =
    withAuthOn(blocking)(rolePermission(User.RoundConflictsRoles, derived = true)) { sessionUser => implicit request =>
      Round.findById(id) match {
        case None =>
          NotFound(views.html.errorPage(Some(sessionUser), "error.title", "error.round.not.found")(
            messagesApi.preferred(request), request))
        case Some(round) =>
          val user = Secured.inContest(sessionUser, round.contestId)
          if (!user.canViewRoundConflicts(round.contestId))
            onUnAuthorized(sessionUser, request, Secured.Denial.round(round, User.RoundConflictsRoles))
          else {
            used(Conflicts, user, round)
            Redirect(RoundsFilter.fromRequest(request).addTo(
              routes.RoundReviewController.files(round.getId, RoundImageJdbc.Status.Dq).url))
          }
      }
    }

  /** A list's lines' old address, `/admin/rounds/source/{id}` (a page of its own before design D's step 4, part 3): to
    * Matching files' lines tab with the version (`…/files?tab=lines&version={id}`), its `show` (one of
    * `RoundSourceSnapshot.Show.Values`, else none: all), its `page` as the route parses it (the tab clamps it) and the
    * Rounds page's filter of the request; `from` and anything else dropped. The old page's own builder (any member of a
    * contest, so that the check below answers everyone else alike) and check first
    * ([[RoundSourceController.visibleList]]): the 404 page for everyone it refuses (a version of no list, or of a round
    * whose review page the user may not open, logged as a denial as before; a proposed version as any other since the
    * maintainer's decision of 2026-12-08), never a 403 but the builder's.
    * Not stored (`noStore`), as the page was.
    */
  def sourceLines(id: Long, page: Int, show: String): EssentialAction = noStore(
    withAuthOn(blocking)(rolePermission(Secured.ViewerRoles, derived = true)) { sessionUser => implicit request =>
      RoundSourceController.visibleList(sessionUser, id) match {
        case None =>
          NotFound(views.html.errorPage(Some(sessionUser), "error.title", "error.not.found")(
            messagesApi.preferred(request), request))
        case Some((round, _, _)) =>
          used(SourceLines, sessionUser, round)
          val shown = RoundSourceSnapshot.Show.Values.find(_ == show)
            .getOrElse(RoundSourceSnapshot.Show.All)
          Redirect(RoundsFilter.fromRequest(request).addTo(routes.RoundReviewController.files(round.getId,
            RoundReviewController.LinesTab, page, version = Some(id), show = shown).url))
      }
    })

  /** The round form's old address, `…/edit` (before design D's step 5): with the id of a round of the contest it names,
    * to that round's File rules (`…/{id}/rules`), with `section=files` if it named that section (the filters opened);
    * `section=rating` to Jurors and voting's Rating section instead, where the rating is since task B3 (question B3);
    * another section none ([[RoundRulesPage.OldSections]]). Its `topImages` is not carried to an existing round: no
    * page built such an address (the old form's own Reset address carried a request's back), and File rules takes none; without an id, or with a round of another contest or none (where the old page
    * showed the contest's new-round form), to Add round (`…/new`) with `topImages` as the route parses it (a number) and
    * the token if it has its own format ([[RoundController.validToken]]), but a token a saved round of the contest holds:
    * that round's File rules with its message, as the old page answered Back to a saved new round's address, in one
    * redirect. The Rounds page's filter of the request in each; `from` and anything else dropped. The old page's own
    * builder and permission first (the contest's admins and root, a series grant's derived role, in the contest the
    * address names), so a refusal is the old page's.
    */
  def editRound(id: Option[Long], contestId: Long, topImages: Option[Int], submitToken: Option[String])
      : EssentialAction =
    withAuthOn(blocking)(contestPermission(User.ADMIN_ROLES, Some(contestId), derived = true)) {
      user => implicit request =>
        val filter = RoundsFilter.fromRequest(request)
        val token = if (id.isDefined) None else RoundController.validToken(submitToken)
        // one read: the round asked for, else the round of the contest the token saved
        val (asked, saved) = tx.read { implicit s =>
          val asked = id.flatMap(Round.findById(_)).filter(_.contestId == contestId)
          (asked,
            if (asked.isDefined) None
            else token.flatMap(Round.findBySubmitToken(_)).filter(_.contestId == contestId))
        }
        used(EditRound, user, contestId, asked.orElse(saved).map(_.getId))
        asked match {
          case Some(round) =>
            request.getQueryString("section").filter(RoundRulesPage.OldSections) match {
              case Some("rating") =>
                Redirect(filter.addTo(
                  routes.RoundReviewController.jurors(round.getId).url) + "#" + RoundJurorsPage.RatingAnchor)
              case section =>
                Redirect(filter.addTo(routes.RoundController.rules(round.getId).url + section.fold("")("?section=" + _)))
            }
          case None =>
            saved match {
              case Some(saved) => RoundController.toSavedRound(saved, messagesApi.preferred(request),
                  RoundFormDraft.saved(user.getId, contestId, None, token): _*)
              case None => Redirect(filter.addTo(routes.RoundController.newRound(contestId, topImages, token).url))
            }
        }
    }

  /** Round info's old address, `…/info` (before design D's step 5): to File rules (`…/{id}/rules`), where an organizer
    * reads its settings (every section read, task B3; its other parts on the round's other tabs), with the Rounds page's
    * filter of the request; `from` and anything else
    * dropped. Round info's own builder and check first (the round's contest's admins and organizers, root, a series
    * grant's derived role: [[User.canViewOrgInfo]] as the user in the round's contest), so a refusal is the old page's:
    * 403 (logged), the 404 page for no round.
    */
  def info(id: Long): EssentialAction =
    withAuthOn(blocking)(rolePermission(RoundReviewController.ViewRoles, derived = true)) {
      sessionUser => implicit request =>
        Round.findById(id) match {
          case None =>
            NotFound(views.html.errorPage(Some(sessionUser), "error.title", "error.round.not.found")(
              messagesApi.preferred(request), request))
          case Some(round) =>
            val user = Secured.inContest(sessionUser, round.contestId)
            if (!user.canViewOrgInfo(round))
              onUnAuthorized(user, request, Secured.Denial.round(round, User.ADMIN_ROLES ++ User.ORG_COM_ROLES))
            else {
              used(RoundInfoPage, user, round)
              Redirect(RoundsFilter.fromRequest(request).addTo(routes.RoundController.rules(round.getId).url))
            }
        }
    }

  /** The source edit page's old address, `…/source/edit` (before design D's step 5, part 2): to File rules' Which files
    * (`…/{id}/rules#round-rules-files`), the page's form there, with the Rounds page's filter of the request; `from` and
    * anything else dropped. The old page's own builder and check first ([[RoundSourcePreviewController.mayEditSource]]:
    * the round's contest's admins by a real row or account reach and root, who see the other jurors' votes in it): an
    * organizer of its contest the 403 page, anyone else (another contest's admin, an admin who judges the open round)
    * and a missing round the 404 page. A round its form could not change is redirected too: File rules reads its
    * Which files, saying why for a retired contest (the old page's `round.source.preview.retired`,
    * [[RoundRulesPage.reason]]) and for a round still set up; a finalized or cancelled round's rules read.
    */
  def sourceEdit(id: Long): EssentialAction =
    withAuthOn(blocking)(rolePermission(User.ADMIN_ROLES, derived = true)) { sessionUser => implicit request =>
      def notFound = NotFound(views.html.errorPage(Some(sessionUser), "error.title", "error.not.found")(
        messagesApi.preferred(request), request))
      Round.findById(id) match {
        case None        => notFound
        case Some(round) =>
          val user = Secured.inContest(sessionUser, round.contestId)
          if (RoundSourcePreviewController.mayEditSource(sessionUser, round)) {
            used(SourceEdit, user, round)
            SeeOther(RoundsFilter.fromRequest(request).addTo(routes.RoundController.rules(round.getId).url) + "#" +
              RoundRulesPage.anchor(RoundRulesPage.Files))
          } else if (!Secured.realAdminOf(sessionUser, Some(round.contestId)) &&
              contestPermission(RoundReviewController.ViewRoles, Some(round.contestId))(user))
            onUnAuthorized(sessionUser, request, Secured.Denial.round(round, User.ADMIN_ROLES))
          else {
            Secured.logDenial(sessionUser, request, Secured.Denial.round(round, User.ADMIN_ROLES))
            notFound
          }
      }
    }

  /** The round, if `user` administers it ([[Secured.administersRound]]): `f` with the user in its contest; the 404
    * page for no round, the 403 page (logged) otherwise. As `RoundJurorsController`'s, whose old pages these were.
    */
  private def withAdminRound(user: User, id: Long)(f: (User, Round) => Result)(implicit
      request: Request[AnyContent]
  ): Result =
    Round.findById(id) match {
      case None =>
        NotFound(views.html.errorPage(Some(user), "error.title", "error.round.not.found")(messagesApi.preferred(request),
          request))
      case Some(round) =>
        if (Secured.administersRound(user, round)) f(Secured.inContest(user, round.contestId), round)
        else onUnAuthorized(user, request, Secured.Denial.round(round, User.ADMIN_ROLES))
    }

  /** The round, if `sessionUser` has one of `roles` in its own contest: `f` with the user in that contest; the 404 page
    * for no round, the 403 page (logged) otherwise. As `RoundQuorumController`'s for its old preview.
    */
  private def withViewRound(sessionUser: User, id: Long, roles: Set[String])(f: (User, Round) => Result)(
      implicit request: Request[AnyContent]): Result =
    Round.findById(id) match {
      case None =>
        NotFound(views.html.errorPage(Some(sessionUser), "error.title", "error.round.not.found")(
          messagesApi.preferred(request), request))
      case Some(round) =>
        val user = Secured.inContest(sessionUser, round.contestId)
        if (!contestPermission(roles, Some(round.contestId))(user))
          onUnAuthorized(sessionUser, request, Secured.Denial.round(round, roles))
        else f(user, round)
    }

  /** The round, if `user` may open Matching files ([[RoundReviewController.mayOpen]]): `f` with the user in its contest;
    * the 404 page for no round, the 403 page (logged) otherwise. As the page's own check.
    */
  private def withReviewRound(user: User, id: Long)(f: (User, Round) => Result)(
      implicit request: Request[AnyContent]): Result =
    Round.findById(id) match {
      case None        => NotFound(views.html.errorPage(Some(user), "error.title", "error.round.not.found"))
      case Some(round) =>
        val inRound = Secured.inContest(user, round.contestId)
        if (RoundReviewController.mayOpen(inRound, round)) f(inRound, round)
        else onUnAuthorized(user, request, Secured.Denial.round(round, RoundReviewController.ViewRoles))
    }
}

object RetiredRoundPages {

  /** The log of their use: one INFO line per redirect, `retired_round_page name=… accountId=… roundId=… contestId=…`. */
  val Log: Logger = Logger("round.retired")

  /** The fixed names of the retired addresses, as their log lines name them. */
  val AddJuror = "add-juror"
  val ReassignJuror = "reassign-juror"
  val Quorum = "quorum"
  val Review = "review"
  val ReviewFile = "review-file"
  val Conflicts = "conflicts"
  val SourceLines = "source-lines"
  val EditRound = "edit-round"
  val RoundInfoPage = "round-info"
  val SourceEdit = "source-edit"

  /** Writes that the retired address `name` (one of the fixed names above) was used by `user` for `round`: by ids only
    * (`accountId=`, `roundId=`, `contestId=`), never its query.
    */
  def used(name: String, user: User, round: Round): Unit = used(name, user, round.contestId, Some(round.getId))

  /** As above, for the address of `contestId` and `roundId`, a round of that contest it names or its token saved (none:
    * no round, a missing one or one of another contest, whose id is never written).
    */
  def used(name: String, user: User, contestId: Long, roundId: Option[Long]): Unit =
    Log.info(s"retired_round_page name=$name accountId=${user.getId}" + roundId.fold("")(id => s" roundId=$id") +
      s" contestId=$contestId")

  /** Where an old page's address (`…/add-juror`, `…/reassign-juror`, `…/quorum`) sends: the page with the choice
    * (`choice`, the page's parameter and its value), the old page's ticks for its preview (`picked` and each value of
    * the parameter `ticks` names, as numbers, with a choice only; None: an old page with no ticks), the Rounds page's filter, at `anchor`. Never the origin (`from`): the page
    * takes none.
    */
  def choiceUrl(round: Round, choice: Option[(String, String)], ticks: Option[String], request: RequestHeader,
      anchor: String): String = {
    val query = request.queryString
    val params = choice.toSeq ++ choice.toSeq.flatMap(_ =>
      query.get("picked").flatMap(_.headOption).map("picked" -> _).toSeq ++
        ticks.toSeq.flatMap(name => query.getOrElse(name, Nil).filter(_.toLongOption.isDefined).map(name -> _)))
    val path = routes.RoundReviewController.jurors(round.getId).url
    val url = if (params.isEmpty) path
    else path + "?" + params.map { case (k, v) => k + "=" + URLEncoder.encode(v, StandardCharsets.UTF_8) }.mkString("&")
    RoundOrigin.filterOf(request).addTo(url) + "#" + anchor
  }

  /** Where an old address of the review page goes ([[RetiredRoundPages.review]], [[RetiredRoundPages.reviewFile]]): `at` of the tab its `status` names
    * if it names one (`in`, `deleted`, `dq`), else of the first tab, with the Rounds page's filter of the request
    * (`status`, `type`, `track`, `order`, `group`, parsed to known values: a `status` that is a tab or unknown is the
    * filter's default). Nothing else of the old address is copied: the target is built by the reverse router and the
    * filter's own encoding from parsed values, never a URL taken from the request.
    */
  def movedTo(request: RequestHeader, status: Option[String])(at: String => String): String =
    RoundsFilter.fromRequest(request).addTo(
      at(status.filter(RoundReviewController.Tabs.contains).getOrElse(RoundImageJdbc.Status.In)))
}
