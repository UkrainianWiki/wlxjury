package controllers

import db.scalikejdbc.{ContestChangeJdbc, ContestJuryJdbc, PasswordUse, TxRunner, User}
import modules.BlockingExecutionContext
import play.api.Logger
import play.api.i18n.I18nSupport
import play.api.libs.json.Json
import play.api.mvc.{ControllerComponents, EssentialAction, Request, Result}
import services.SignInWays
import services.oauth.OAuthSettings
import ua.org.wikimedia.wlx.jury.ContestJury

import javax.inject.Inject

/** The password switches' pages: root's of the installation ([[installation]]), and a contest's, to switch its passwords
  * off and on (modularization P2, docs/plans/2026-12-30-password-switches-plan.md): a page with
  * the members who would be left without a way to sign in ([[SignInWays]]), and its form. For the contest's admins
  * and root, as its other settings; organizers, jurors, inactive members and other contests' admins are denied (403,
  * logged on `security.authz`); signed out, the login page. The page GET switches the session's contest as every admin
  * page does; the POST never does.
  */
class SignInSwitchController @Inject() (cc: ControllerComponents, blocking: BlockingExecutionContext,
    oauthSettings: OAuthSettings, passwords: PasswordUse, tx: TxRunner)
    extends SecuredController(cc)
    with I18nSupport {

  private val accountLogger = Logger("security.account")

  def contest(id: Long): EssentialAction =
    withAuthOn(blocking)(contestPermission(User.ADMIN_ROLES, Some(id), derived = true)) { user => implicit request =>
      page(id, user, Ok)
    }

  /** The form: `passwords`, `on` or `off`; anything else is a 400. Off is refused (409, the page with the reason) on a
    * host that offers no provider, where the admin would switch off the only way in, unless they are off
    * already; on is always allowed. The column and its change-log entry are one transaction, with none for the state
    * the contest already has.
    */
  def saveContest(id: Long): EssentialAction =
    withAuthOn(blocking)(contestPermission(User.ADMIN_ROLES, Some(id), derived = true)) { user => implicit request =>
      val sent = request.body.asFormUrlEncoded.flatMap(_.get("passwords")).flatMap(_.headOption)
      SignInSwitchController.Values.get(sent.getOrElse("")) match {
        case None => BadRequest(views.html.errorPage(Some(user), "error.title", "error.bad.request"))
        case Some(false) if oauthSettings.providersFor(request.host).isEmpty =>
          tx.read(implicit s => ContestJuryJdbc.passwordsOn(id))
            .fold(notFound(user))(on => if (on) page(id, user, Conflict) else done(id, on = false))
        case Some(on) =>
          val changed = tx.write { implicit s =>
            // the update locks the row and changes it only from the other value: that is the "from". The contest is read
            // after it, so its series is the one it has as this commits
            val changed = ContestJuryJdbc.setPasswordsOn(id, on)
            ContestJuryJdbc.findById(id).map { contest =>
              if (changed)
                ContestChangeJdbc.create(Some(id), contest.seriesId, user.getId, ContestChangeJdbc.Passwords,
                  detail = Json.obj("from" -> !on, "to" -> on)): Unit
              changed
            }
          }
          if (changed.contains(true))
            accountLogger.info(s"contest_passwords contestId=$id by=${user.getId} on=$on")
          changed.fold(notFound(user))(_ => done(id, on))
      }
    }

  /** Root's page of the installation's switch (`wlxjury.auth.passwords`, changed in the configuration only): its state,
    * how many accounts depend on a password, and each contest's state and count, with a link to its page. Read only.
    */
  def installation(): EssentialAction =
    withAuthOn(blocking)(rolePermission(Set(User.ROOT_ROLE))) { user => implicit request =>
      val offered = oauthSettings.providersFor(request.host)
      val (accounts, contests) = tx.read { implicit s =>
        val all = ContestJuryJdbc.findAll().sortBy(c => (-c.year, c.fullName, c.getId))
        val off = ContestJuryJdbc.passwordsOff()
        val counts = SignInWays.leftOutCounts(all.map(_.getId), offered, passwords)
        (SignInWays.leftOutOfInstallation(offered),
          all.map(c => SignInSwitchController.ContestState(c, on = !off(c.getId), leftOut = counts(c.getId))))
      }
      Ok(views.html.installationSignIn(user, passwords.installation, accounts, contests,
        providerOffered = offered.nonEmpty))
        .withHeaders(CACHE_CONTROL -> "no-store")
    }

  private def done(contestId: Long, on: Boolean): Result =
    Redirect(routes.SignInSwitchController.contest(contestId))
      .flashing(SignInSwitchController.DoneFlash -> (if (on) "on" else "off"))

  private def page(contestId: Long, user: User, status: Status)(implicit request: Request[_]): Result = {
    val offered = oauthSettings.providersFor(request.host)
    // the contest, its switch and the members left out in one read, then the page
    tx.read { implicit s =>
      for (contest <- ContestJuryJdbc.findById(contestId); on <- ContestJuryJdbc.passwordsOn(contestId))
        yield (contest, on, SignInWays.leftOut(contestId, offered, passwords))
    }.fold(notFound(user)) { case (contest, on, leftOut) =>
      status(views.html.contestSignIn(user, contest, contestId, on, installationOn = passwords.installation,
        providerOffered = offered.nonEmpty, leftOut))
        .withHeaders(CACHE_CONTROL -> "no-store")
    }
  }

  private def notFound(user: User)(implicit request: Request[_]): Result =
    NotFound(views.html.errorPage(Some(user), "error.title", "error.contest.not.found"))
}

object SignInSwitchController {

  /** A contest on root's page: whether its passwords are on, and how many [[SignInWays.leftOut]] would list. */
  final case class ContestState(contest: ContestJury, on: Boolean, leftOut: Int)

  /** What the form's `passwords` may say. */
  private val Values = Map("on" -> true, "off" -> false)

  /** The flash of what was switched: `on` or `off`, in the notice's message key. */
  val DoneFlash = "contest-passwords"
}
