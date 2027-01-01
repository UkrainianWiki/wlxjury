package controllers

import db.scalikejdbc.{PoolTxRunner, Round, User}
import modules.BlockingExecutionContext
import play.api.data.Form
import play.api.data.Forms.{boolean, longNumber, nonEmptyText, seq, tuple}
import play.api.i18n.{I18nSupport, Messages}
import play.api.mvc.{AnyContent, ControllerComponents, EssentialAction, Request, Result}
import services.CriteriaSwitch
import services.RoundService
import services.distribution.{RoundFreezes, RoundRebalanceHandler, RoundRebalanceService}
import services.jobs.JobError
import views.RoundLabel

import javax.inject.Inject

/** Adding a juror to a running or a stopped round (docs/plans/2026-11-16-round-editing.md, §5; D3 revised
  * 2026-11-25), which queues a [[RoundRebalanceHandler]] job; reassigning a juror's unrated files (§7), the same way;
  * and root's Release of a round left frozen with no job ([[RoundFreezes]]).
  *
  * The add and the reassign are previewed in place on "Jurors and voting" (docs/plans/2026-12-04-jurors-and-voting.md,
  * part 2: [[RoundReviewController.jurors]], `?add=`, `?reassign=`), whose confirms post here: done, back to the page
  * at the section, with the message there; refused (the jury changed since the preview, a job on the round's key, the
  * service's refusal, a form error), the page again with the section's preview computed again and the reason there,
  * nothing changed. The old pages' addresses (GET) send to the page's section with the choice: retired addresses, in
  * [[RetiredRoundPages]] since design D's step 4.
  *
  * The round's contest's admins and root, the round checked in its own contest
  * ([[Secured.inContest]], never switching the session's contest on the POST); organizers and
  * jurors get the 403 page, a missing round the 404 page. POSTs carry the CSRF token.
  */
class RoundJurorsController @Inject() (
    cc: ControllerComponents,
    rebalance: RoundRebalanceService,
    roundsService: RoundService,
    criteriaSwitch: CriteriaSwitch,
    blocking: BlockingExecutionContext
) extends SecuredController(cc)
    with I18nSupport {

  import RoundJurorsController.{sharesChanged, sharesWillChange}
  import RoundJurorsPage.{Choice, Notice, Section}
  import RoundRebalanceService._

  /** Queues the add of the posted juror (`juror`) if the round's jury is still the one the preview showed (`jury`,
    * [[RoundRebalanceService.signature]]); otherwise the page again, its add's preview with fresh figures. Done: the
    * page at the add, with its message there (and, when files were given, that each juror's share changed; queued,
    * that it may change); added to a round held in review (its jurors form): that page, saying so.
    */
  def add(id: Long): EssentialAction =
    withAuthOn(blocking)(rolePermission(User.ADMIN_ROLES, derived = true)) { sessionUser => implicit request =>
      withAdminRound(sessionUser, id) { (user, round) =>
        val messages = messagesApi.preferred(request)
        val filter = RoundOrigin.filterOf(request)
        def again(status: Status, choice: Option[Choice], text: String): Result =
          page(status, user, sessionUser, round, choice, Notice(Section.Add, text))
        addForm.bindFromRequest().fold(
          errors =>
            again(BadRequest, errors.data.get("juror").flatMap(_.toLongOption).map(Choice.Add(_)),
              messages("error.invalid")),
          { case (jurorId, shownJury, donors, restart) =>
            val choice = Some(Choice.Add(jurorId, Some(donors)))
            rebalance.add(round, jurorId, user, shownJury, donors, restart) match {
              case Queued(job) =>
                val name = User.findById(jurorId).map(_.fullname).getOrElse(jurorId.toString)
                val text =
                  if (job.isDone) {
                    val `given` = RoundRebalanceHandler.filesGiven(job)
                    messages("round.juror.add.done", name, RoundLabel.of(round)(messages), `given`) + sharesChanged(
                      `given` > 0
                    )(messages)
                  } else messages("round.juror.add.queued", name,
                    RoundLabel.of(round)(messages)) + sharesWillChange(messages)
                Redirect(RoundJurorsPage.at(round, filter, Section.Add)).flashing(
                  RoundJurorsPage.succeeded(Section.Add.anchor, text): _*)
              case AddedToReview =>
                val name = User.findById(jurorId).map(_.fullname).getOrElse(jurorId.toString)
                Redirect(filter.addTo(routes.RoundReviewController.jurors(round.getId).url))
                  .flashing("success" -> messages("round.juror.add.review", name, RoundLabel.of(round)(messages)))
              case JuryChanged => again(Conflict, choice, messages("round.juror.add.jury.changed"))
              case Busy(_)     =>
                again(Conflict, choice,
                  JobError(RoundRebalanceHandler.BusyKey, Seq(RoundLabel.of(round)(messages))).message(messages))
              case Refused(error) => again(Conflict, choice, RoundLabel.message(error, Seq(round))(messages))
            }
          }
        )
      }
    }

  /** Queues the reassign of the posted juror's (`juror`) unrated files to the ticked receivers, if the round's jury is
    * still the one the preview showed (`jury`); otherwise the page again, its reassign's preview with fresh figures.
    * Done: the page at the jurors' table, with its message. A juror who isn't in the round: the 404 page.
    */
  def reassign(id: Long): EssentialAction =
    withAuthOn(blocking)(rolePermission(User.ADMIN_ROLES, derived = true)) { sessionUser => implicit request =>
      withAdminRound(sessionUser, id) { (user, round) =>
        val messages = messagesApi.preferred(request)
        // the posted juror's check, after the form's binding, before the reassign's transaction (a read of its own)
        def isJuror(juror: Long) = PoolTxRunner.read(implicit s => RoundRebalanceHandler.isRoundJuror(round.getId, juror))
        def again(status: Status, choice: Option[Choice], text: String): Result =
          page(status, user, sessionUser, round, choice, Notice(Section.Reassign, text))
        reassignForm.bindFromRequest().fold(
          errors =>
            again(BadRequest, errors.data.get("juror").flatMap(_.toLongOption).filter(isJuror).map(Choice.Reassign(_)),
              messages("error.invalid")),
          { case (from, shownJury, receivers) =>
            if (!isJuror(from)) jurorNotFound(user)
            else {
              val choice = Some(Choice.Reassign(from, Some(receivers)))
              rebalance.reassign(round, from, user, shownJury, receivers) match {
                case Queued(job) =>
                  val name = User.findById(from).map(_.fullname).getOrElse(from.toString)
                  val text =
                    if (job.isDone) {
                      val st = RoundRebalanceHandler.reassignStateOf(job)
                      // every file to every juror: nothing given, the juror's unrated rows removed
                      // (files no other active juror has stay with the juror, Q6)
                      if (round.distribution == 0)
                        messages("round.juror.reassign.done.all", name, RoundLabel.of(round)(messages),
                          st.removed + st.asideRemoved) +
                          (if (st.kept > 0) " " + messages("round.juror.reassign.done.kept", st.kept) else "") +
                          sharesChanged(st.removed + st.asideRemoved > 0)(messages)
                      else messages("round.juror.reassign.done", name, RoundLabel.of(round)(messages),
                        st.moved + st.asideMoved, st.waiting) +
                        sharesChanged(st.moved + st.asideMoved + st.waiting > 0)(messages)
                    } else messages("round.juror.reassign.queued", name,
                      RoundLabel.of(round)(messages)) + sharesWillChange(messages)
                  Redirect(RoundJurorsPage.at(round, RoundOrigin.filterOf(request), Section.Reassign))
                    .flashing(RoundJurorsPage.succeeded(Section.Reassign.anchor, text): _*)
                case JuryChanged => again(Conflict, choice, messages("round.juror.add.jury.changed"))
                case Busy(_)     =>
                  again(Conflict, choice,
                    JobError(RoundRebalanceHandler.BusyKey, Seq(RoundLabel.of(round)(messages))).message(messages))
                case Refused(error) => again(Conflict, choice, RoundLabel.message(error, Seq(round))(messages))
                case AddedToReview  => again(Conflict, choice, messages("error.invalid"))
              }
            }
          }
        )
      }
    }

  /** Root's Release of a round left frozen with no job holding it ([[RoundFreezes.release]]):
    * logged; back to the page it was pressed on (the round header's: its origin, `from`, as filtered), else the
    * rounds list.
    */
  def releaseFreeze(id: Long): EssentialAction =
    withAuthOn(blocking)(rolePermission(Set(User.ROOT_ROLE))) { user => implicit request =>
      // the round, before the release's transaction (a read of its own)
      PoolTxRunner.read(implicit s => Round.findById(id)) match {
        case None        => NotFound(views.html.errorPage(Some(user), "error.title", "error.round.not.found"))
        case Some(round) =>
          val messages = messagesApi.preferred(request)
          val released = RoundFreezes.release(round.getId)
          RoundRebalanceHandler.adminLog.info(
            s"action=freeze_release accountId=${user.getId} contestId=${round.contestId} " +
              s"roundId=${round.getId} released=$released")
          val back = RoundOrigin.of(request).fold(routes.RoundController.rounds(Some(round.contestId)).url)(origin =>
            RoundOrigin.landing(origin, round, request))
          Redirect(back).flashing(
            if (released > 0) "success" -> messages("round.freeze.released", RoundLabel.of(round)(messages))
            else "error" -> messages("round.freeze.none", RoundLabel.of(round)(messages)))
      }
    }

  /** "Jurors and voting" again with `status`, `choice`'s section previewed and the refusal's `notice` there, as `user`
    * in the round's contest (never switching the session's).
    */
  private def page(status: Status, user: User, sessionUser: User, round: Round, choice: Option[Choice], notice: Notice)(
      implicit request: Request[AnyContent]): Result =
    // a read of its own, on a refusal's path: after the form's binding, or the change's transaction
    RoundReviewController.jurorsPage(user, sessionUser, round, roundsService, rebalance, criteriaSwitch.enabled, choice,
      Some(notice))(request, messagesApi.preferred(request))
      .fold[Result](NotFound(views.html.errorPage(Some(user), "error.title", "error.contest.not.found")(
        messagesApi.preferred(request), request)))(
        status(_))

  private def jurorNotFound(user: User)(implicit request: Request[AnyContent]): Result =
    NotFound(
      views.html.errorPage(Some(user), "error.title", "error.juror.not.found")(messagesApi.preferred(request), request))

  /** The round, if `user` administers its contest in it (root needs no membership): `f` with the
    * user in that contest; the 404 page for no round, the 403 page (logged) otherwise.
    */
  private def withAdminRound(user: User, id: Long)(f: (User, Round) => Result)(implicit
      request: Request[AnyContent]
  ): Result =
    // the POST's round, for its check, before the form is bound (a read of its own)
    PoolTxRunner.read(implicit s => Round.findById(id)) match {
      case None =>
        NotFound(views.html.errorPage(Some(user), "error.title", "error.round.not.found")(messagesApi.preferred(request),
          request))
      case Some(round) =>
        if (Secured.administersRound(user, round)) f(Secured.inContest(user, round.contestId), round)
        else onUnAuthorized(user, request, Secured.Denial.round(round, User.ADMIN_ROLES))
    }

  private val reassignForm: Form[(Long, String, Seq[Long])] = Form(tuple(
    "juror" -> longNumber,
    "jury" -> nonEmptyText(maxLength = 20000),
    "receiver" -> seq(longNumber).verifying("error.invalid", _.size <= 1000)
  ))

  /** `restart`: sent by the preview whose subject is a paused juror of the round (its jurors' table's "Resume and give
    * a fair share…"); a paused juror without it is refused.
    */
  private val addForm: Form[(Long, String, Seq[Long], Boolean)] = Form(tuple(
    "juror" -> longNumber,
    "jury" -> nonEmptyText(maxLength = 20000),
    "donor" -> seq(longNumber).verifying("error.invalid", _.size <= 1000),
    "restart" -> boolean
  ))
}

object RoundJurorsController {

  /** The sentence after a change of the jury that changed the jurors' shares (decided 2026-12-04). */
  val SharesChangedKey = "round.jurors.shares.changed"

  /** The same after such a change queued, not yet done (the controller's decision, task 5's review). */
  val SharesWillChangeKey = "round.jurors.shares.will.change"

  /** A success message's last sentence, where the change (an add, a reassign, the jurors per file) moved, gave or
    * removed files, as its job's outcome says: each juror's share changed, and the texts may need a look.
    */
  def sharesChanged(changed: Boolean)(messages: Messages): String =
    if (changed) " " + messages(SharesChangedKey) else ""

  /** The same for a change queued and not yet done: it is taken to move files, its outcome not known yet. */
  def sharesWillChange(messages: Messages): String = " " + messages(SharesWillChangeKey)
}
