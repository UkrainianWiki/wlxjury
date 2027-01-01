package controllers

import db.scalikejdbc.{PasswordUse, TxRunner, User, UserIdentityJdbc}
import modules.BlockingExecutionContext
import play.api.Logger
import play.api.i18n.I18nSupport
import play.api.mvc._
import scalikejdbc.DBSession
import services.AccountTokenService
import services.oauth._
import services.{LoginNames, SendMail}

import javax.inject.Inject
import scala.concurrent.Future
import scala.util.control.NonFatal

/** Sign-in with a Google or Wikimedia account (docs/oauth.md), linking one to the signed-in
  * user's own account, and accepting an invitation or a password link with one. Ported from the
  * oauth-login branch onto S2/S3 (docs/plans/2026-11-03-oauth-login-port.md).
  *
  * Between leaving for the provider and its callback, the sign-in's state, PKCE verifier and
  * nonce wait in the (signed) session; the callback always drops them. A sign-in only signs in to
  * an existing account by S2's rules ([[IdentityLinker]]): never an uninvited person, never an
  * account someone else may hold. It makes the same session as the password's
  * ([[LoginResults.signedIn]]: account id, auth version, S3's times), so that "sign out
  * everywhere", a password or email change and root's "end sessions" end it too.
  *
  * The starts are GET links (a navigation to the provider: the CSP's `form-action 'self'` stays);
  * they change only the session's flow keys. The callback is a GET from the provider, accepted
  * only with the state of a flow this browser started. Provider calls block: they run on the
  * blocking dispatcher, at most [[OAuthSettings.maxConcurrent]] at once.
  */
class OAuthController @Inject() (
    oauthSettings: OAuthSettings,
    providers: OAuthProviders,
    blocking: BlockingExecutionContext,
    cc: ControllerComponents,
    val themeCookies: ThemeCookies,
    passwords: PasswordUse,
    val tx: TxRunner,
    mail: SendMail
) extends SecuredController(cc)
    with I18nSupport
    with LoginResults {

  import OAuthController._

  /** `security.account`: ids and our own codes only (named so that the guard specs scan its calls). */
  private val log = Logger("security.account")

  /** Leaves for the provider's sign-in page; back to `returnTo` (a local path only) once signed in. */
  def login(provider: String, returnTo: Option[String] = None): Action[AnyContent] = Action.async { implicit request =>
    Future(start(provider, Map(Mode -> LoginMode) ++ Secured.safeLocalPath(returnTo).map(ReturnTo -> _)))(blocking)
  }

  /** Leaves for the provider, to link the account signed in with there to the user's own: only
    * from the own profile's link (its nonce `n`, and no cross-site `Sec-Fetch-Site`: M3), and for
    * an account nobody else may hold (B1: [[User.mayTakeAccessRole]]).
    */
  def link(provider: String, n: Option[String] = None): EssentialAction = withAuthOn(blocking)(_ => true) {
    user => implicit request =>
      val flowData = Map(Mode -> LinkMode, LinkUser -> user.getId.toString)
      if (!fromPage(LinkNonceKey, n)) failure(provider, flowData, "oauth.failed", "link_not_from_profile", None)
      else
        linkRefusal(user).fold(start(provider, flowData)) { case (key, reason) =>
          failure(provider, flowData, key, reason, None)
        }
  }

  /** Leaves for the provider, to confirm that the session's user is the account's holder ([[ProviderProof]]): only from
    * the own profile, as [[link]]. The callback only adds the proof to the session ([[confirmed]]).
    */
  def confirm(provider: String, n: Option[String] = None): EssentialAction = withAuthOn(blocking)(_ => true) {
    user => implicit request =>
      val flowData = Map(Mode -> ConfirmMode, LinkUser -> user.getId.toString)
      if (fromPage(LinkNonceKey, n)) start(provider, flowData)
      else failure(provider, flowData, "oauth.failed", "confirm_not_from_profile", None)
  }

  /** Leaves for the provider, to accept an invitation or a password link with the account signed in with there: only
    * from the link's own page, the last one opened in this browser (its nonce `n`, and no cross-site
    * `Sec-Fetch-Site`), and with the link that page put in the session ([[OAuthController.offer]]), never one of the
    * request's. The link itself is checked at the callback ([[accepted]]).
    */
  def accept(provider: String, n: Option[String] = None): Action[AnyContent] = Action.async { implicit request =>
    Future {
      request.session.get(OfferedLink).filter(_ => fromPage(AcceptNonceKey, n)) match {
        case Some(link) => start(provider, Map(Mode -> AcceptMode, AcceptedLink -> link))
        case None       =>
          failure(provider, Map(Mode -> AcceptMode), "oauth.accept.page.old", "accept_not_from_page", None)
      }
    }(blocking)
  }

  /** Whether a start came from the page that put its nonce in the session at `nonceKey` (the own profile's, a link's):
    * that nonce, and a browser that, if it says, says the request is not another site's (M3).
    */
  private def fromPage(nonceKey: String, n: Option[String])(implicit request: RequestHeader): Boolean =
    n.exists(v => request.session.get(nonceKey).contains(v)) &&
      request.headers.get("Sec-Fetch-Site").forall(site => site == "same-origin" || site == "none")

  /** Where the provider sends the user back to. */
  def callback(provider: String): Action[AnyContent] = Action.async { implicit request =>
    Future(callbackPage(finish(provider)))(blocking)
  }

  /** Unlinks one of the user's own identities (a POST with the CSRF token; form field `subject`):
    * every session of the account ends but this one, which keeps the new version (B5: a session
    * signed in with the identity, perhaps in someone else's browser, ends with it). Only while the
    * account is as this session found it ([[User.lockUnchanged]]): a session ended meanwhile unlinks
    * nothing and gets no new version. The account's last way to sign in ([[LinkedAccountsCard.lastWayIn]]), decided
    * under its row's lock, goes only by a form that said so (form field `last`): with two tabs open, the second
    * unlinking may have become the last. Root's never goes ([[LinkedAccountsCard.lastKey]]).
    */
  def unlink(provider: String): EssentialAction = withAuthOn(blocking)(_ => true) { user => implicit request =>
    val form = request.body.asFormUrlEncoded.getOrElse(Map.empty)
    val subject = form.get("subject").flatMap(_.headOption)
    val warned = form.get("last").exists(_.headOption.contains("true"))
    // the unlink and the sessions' end commit together: an unlink without it couldn't be
    // repaired by a retry (the identity is no longer the user's, so a retry ends nothing)
    val unlinked: Either[String, Option[Int]] = tx.localTx { implicit s =>
      // the account's row first, as every writer of users and user_identity (db §7.1)
      User.lockUnchanged(user).toRight("account_changed").flatMap { account =>
        val identities = UserIdentityJdbc.findByUser(account.getId)
        identities.find(i => i.provider == provider && subject.contains(i.subject)).toRight("not_linked").flatMap {
          identity =>
            if ((!warned || account.isRoot) &&
                LinkedAccountsCard.lastWayIn(identity, identities, oauthSettings.providersFor(request.host),
                  User.usableHash(account, passwords).nonEmpty)) Left(if (account.isRoot) RootsLastWayIn else LastWayIn)
            else if (!UserIdentityJdbc.delete(account.getId, provider, identity.subject)) Left("not_linked")
            else Right(User.endSessionsIn(account.getId))
        }
      }
    }
    val back = Redirect(routes.UserController.editUser(user.getId))
    unlinked match {
      case Left(reason) =>
        log.info(s"oauth_unlink_refused accountId=${user.getId} reason=$reason")
        back.flashing(FlashError -> (reason match {
          case LastWayIn      => LinkedAccountsCard.lastKey(root = false)
          case RootsLastWayIn => LinkedAccountsCard.lastKey(root = true)
          case _              => "oauth.failed"
        }))
      case Right(version) =>
        log.info(s"oauth_unlinked provider=${Secured.logValue(provider)} accountId=${user.getId} sessionsEnded=true")
        val result = back.flashing(FlashSuccess -> "oauth.unlinked")
        version.fold(result)(v => result.addingToSession(Secured.AuthVersion -> v.toString))
    }
  }

  /** The confirmation page for setting the own wiki account to a linked Wikimedia account's
    * username (B4: asked, never set by the link itself): only if the account has no wiki account
    * yet. The name comes from the identity (`subject`, the user's own), never from a form.
    */
  def wikiAccountPage(subject: String): EssentialAction = withAuth(_ => true) { user => implicit request =>
    tx.read(implicit s => ownWikimediaName(user, subject)) match {
      case Some(name) if user.wikiAccount.forall(_.trim.isEmpty) =>
        noStore(Ok(views.html.oauthWikiAccount(user, subject, name)))
      case _ =>
        Redirect(routes.UserController.editUser(user.getId)).flashing(FlashError -> "oauth.wiki.ask.organizer")
    }
  }

  /** Sets the own wiki account to the linked Wikimedia account's username, verified (a POST with
    * the CSRF token, from [[wikiAccountPage]]): re-checked in one transaction, the account's row
    * locked and as this session found it ([[User.lockUnchanged]]), the identity still the user's
    * ([[User.setVerifiedWikiAccount]]: empty or the same name, and nobody else's). A changed name
    * ends the account's other sessions; this one keeps the new version.
    */
  def setWikiAccount(): EssentialAction = withAuthOn(blocking)(_ => true) { user => implicit request =>
    val subject = request.body.asFormUrlEncoded.flatMap(_.get("subject")).flatMap(_.headOption).getOrElse("")
    val back = Redirect(routes.UserController.editUser(user.getId))
    // the message and the log's reason of a refusal, or the version
    val set: Either[(String, String), Int] = tx.localTx { implicit s =>
      if (User.lockUnchanged(user).isEmpty) Left("oauth.failed" -> "account_changed")
      else ownWikimediaName(user, subject).toRight("oauth.failed" -> "not_linked").flatMap { name =>
        User.setVerifiedWikiAccount(user.getId, name).left.map(refusal => refusal.messageKey -> refusal.reason)
      }
    }
    set match {
      case Left((messageKey, reason)) =>
        log.info(s"wiki_account_set_refused accountId=${user.getId} reason=$reason")
        back.flashing(FlashError -> messageKey)
      case Right(version) =>
        log.info(s"wiki_account_set accountId=${user.getId} by=self via=oauth")
        back.flashing(FlashSuccess -> "oauth.linked.wiki.set").addingToSession(Secured.AuthVersion -> version.toString)
    }
  }

  /** The username of the user's own linked Wikimedia identity `subject`, normalised. */
  private def ownWikimediaName(user: User, subject: String)(implicit session: DBSession): Option[String] =
    UserIdentityJdbc.find(OAuthProviders.Wikimedia, subject).filter(_.userId == user.getId)
      .flatMap(_.username).flatMap(User.normalizeWikiAccount(_).toOption.flatten)

  /** The callback's answer: never cached, and its URL (with the code and state) never sent on. */
  private def callbackPage(result: Result): Result =
    result.withHeaders(CACHE_CONTROL -> "no-store", "Referrer-Policy" -> "no-referrer")

  private def configured(providerId: String, request: RequestHeader): Option[(OAuthProvider, OAuthClient)] =
    for {
      provider <- providers.get(providerId)
      client <- oauthSettings.client(providerId, request.host)
    } yield (provider, client)

  private def start(providerId: String, flowData: Map[String, String])(implicit request: RequestHeader): Result =
    configured(providerId, request) match {
      case None =>
        NotFound(views.html.errorPage(userFromRequest(request), "error.title", "error.not.found"))
      case Some((provider, client)) =>
        val flow = OAuthFlow.random()
        try {
          val uri = provider.authorizationUri(client, oauthSettings.redirectUri(providerId, request.host), flow)
          val session = request.session -- FlowKeys ++ flowData ++ Map(
            Provider -> providerId,
            StateKey -> flow.state.getValue,
            Verifier -> flow.verifier.getValue,
            NonceKey -> flow.nonce.getValue,
            StartedAt -> System.currentTimeMillis.toString
          )
          noStore(Redirect(uri.toString).withSession(session))
        } catch {
          case e: OAuthException =>
            failure(providerId, flowData, "oauth.failed", "start", Some(e))
        }
    }

  private def finish(providerId: String)(implicit request: RequestHeader): Result = {
    val session = request.session
    val flowData = FlowKeys.flatMap(k => session.get(k).map(k -> _)).toMap

    def fail(messageKey: String, reason: String, cause: Option[Throwable] = None,
        accountId: Option[Long] = None): Result =
      failure(providerId, flowData, messageKey, reason, cause, accountId)

    val started = for {
      p <- session.get(Provider) if p == providerId
      state <- session.get(StateKey)
      verifier <- session.get(Verifier)
      nonce <- session.get(NonceKey)
      at <- session.get(StartedAt).flatMap(_.toLongOption)
    } yield (OAuthFlow(state, verifier, nonce), at)

    started match {
      case None =>
        fail("oauth.failed", "no_flow")
      case Some((flow, _)) if !request.getQueryString("state").contains(flow.state.getValue) =>
        fail("oauth.failed", "state_mismatch")
      case Some((_, at)) if System.currentTimeMillis - at > oauthSettings.flowTimeout.toMillis =>
        fail("oauth.failed", "flow_timeout")
      case Some(_) if request.getQueryString("error").isDefined =>
        // the provider's error code is its text: only whether the user cancelled is used
        if (request.getQueryString("error").contains("access_denied")) fail("oauth.cancelled", "cancelled")
        else fail("oauth.failed", "provider_error")
      case Some((flow, _)) =>
        (configured(providerId, request), request.getQueryString("code")) match {
          case (None, _)                              => fail("oauth.failed", "not_offered")
          case (_, None)                              => fail("oauth.failed", "no_code")
          case (Some((provider, client)), Some(code)) =>
            val redirectUri = oauthSettings.redirectUri(providerId, request.host)
            try {
              providers.withTurn(provider.exchange(client, redirectUri, code, flow)) match {
                case None          => fail("oauth.busy", "busy")
                case Some(profile) =>
                  flowData.get(Mode) match {
                    case Some(LinkMode)    => linked(profile, flowData, fail(_, _))
                    case Some(ConfirmMode) => confirmed(profile, flowData, fail(_, _))
                    case Some(AcceptMode)  =>
                      accepted(profile, flowData, (key, reason, accountId) => fail(key, reason, accountId = accountId))
                    case _ => signedInWith(profile, flowData, fail(_, _))
                  }
              }
            } catch {
              case e: OAuthException => fail("oauth.failed", "exchange", Some(e))
              case NonFatal(e)       =>
                // a database error, say: the user still gets the message, the code leaves the address bar
                val reference = Secured.newReference()
                // the class and the reference only (L3): a driver's text could hold bound values
                log.error(s"oauth_callback_failed ref=$reference provider=${Secured.logValue(providerId)} error=${e.getClass.getName}")
                fail("oauth.failed", s"error ref=$reference")
            }
        }
    }
  }

  private def signedInWith(profile: ExternalProfile, flowData: Map[String, String], fail: (String, String) => Result)(
      implicit request: RequestHeader
  ): Result =
    IdentityLinker.resolve(profile).flatMap(user =>
      // a read of its own: after resolve's transactions (a first sign-in links the identity)
      tx.read(implicit s => LoginNames.of(user)).map(user -> _).toRight(LinkError.Ambiguous)) match {
      case Left(LinkError.Choose(accounts)) =>
        // duplicates: the user chooses (OAuthChooserController); the flow keys leave the session
        val (flow, keys) = OAuthChooserController.start(profile, accounts, flowData.get(ReturnTo))
        log.info(s"oauth_choose provider=${profile.provider} accounts=${accounts.size}")
        Redirect(routes.OAuthChooserController.page(flow))
          .withSession((request.session -- FlowKeys -- OAuthChooserController.Keys) ++ keys)
      case Right((user, name)) =>
        // a root's sign-in by a provider stands out in the log (B2)
        if (user.isRoot) log.warn(s"oauth_signin provider=${profile.provider} accountId=${user.getId} root=true")
        else log.info(s"oauth_signin provider=${profile.provider} accountId=${user.getId}")
        // no checkbox on a link: kept signed in, the sign-in form's default
        ProviderProof.ofSignIn(signedIn(user, _ => name, flowData.get(ReturnTo), keep = true), user)
      case Left(error) =>
        fail(error.messageKey, error.reason)
    }

  /** Links the identity to the signed-in user's own account. The user who asked for the link
    * must still be the session's (its version included: a sign-out everywhere meanwhile ends
    * it, also while the link is made: [[IdentityLinker.linkOwn]]), and still may link
    * ([[linkRefusal]]). A root's link is logged at WARN (B2).
    * A Wikimedia identity verifies the same wiki account, or offers to set an empty one
    * ([[wikiAccountPage]], B4); another one is the organizer's to change.
    */
  private def linked(profile: ExternalProfile, flowData: Map[String, String], fail: (String, String) => Result)(implicit
      request: RequestHeader
  ): Result =
    Secured.sessionUserOf(request).filter(u => flowData.get(LinkUser).contains(u.getId.toString)) match {
      case None       => fail("oauth.failed", "link_session_changed")
      case Some(user) =>
        linkRefusal(user) match {
          case Some((key, reason)) => fail(key, reason)
          case None                =>
            // from the own profile: an identity unlinked before may be linked again here (F2)
            IdentityLinker.linkOwn(user, profile) match {
              case Left(error)    => fail(error.messageKey, error.reason)
              case Right(account) =>
                if (user.isRoot) log.warn(s"oauth_linked provider=${profile.provider} accountId=${user.getId} root=true")
                else log.info(s"oauth_linked provider=${profile.provider} accountId=${user.getId}")
                val session = request.session -- FlowKeys
                val back = Redirect(routes.UserController.editUser(user.getId)).withSession(session)
                IdentityLinker.wikiName(profile) match {
                  // the same name: verified with the link
                  case Some(_) if IdentityLinker.sameWikiAccount(account, profile) =>
                    back.flashing(FlashSuccess -> "oauth.linked")
                  case Some(_) if account.wikiAccount.forall(_.trim.isEmpty) =>
                    Redirect(routes.OAuthController.wikiAccountPage(profile.subject))
                      .withSession(session)
                      .flashing(FlashSuccess -> "oauth.linked")
                  case Some(_) => back.flashing(FlashSuccess -> "oauth.linked.wiki.other")
                  case None    => back.flashing(FlashSuccess -> "oauth.linked")
                }
            }
        }
    }

  /** Adds the proof to the session ([[ProviderProof]]) if the identity is linked to the account of the user who asked,
    * who must still be the session's, as in [[linked]]. Nothing else changes: no sign-in, no link, whoever the identity
    * is. The account is read before its identity: one unlinked since raises the version, which ends the proof.
    */
  private def confirmed(profile: ExternalProfile, flowData: Map[String, String], fail: (String, String) => Result)(
      implicit request: RequestHeader): Result =
    Secured.sessionUserOf(request).filter(u => flowData.get(LinkUser).contains(u.getId.toString)) match {
      case None       => fail("oauth.failed", "confirm_session_changed")
      case Some(user) =>
        val own = tx.read(implicit s => UserIdentityJdbc.find(profile.provider, profile.subject))
          .exists(_.userId == user.getId)
        if (!own) fail("oauth.confirm.other", "confirm_identity_not_linked")
        else {
          log.info(s"oauth_confirmed provider=${profile.provider} accountId=${user.getId}")
          Redirect(routes.UserController.editUser(user.getId))
            .withSession(request.session -- FlowKeys + ProviderProof.stamp(user.authVersion))
            .flashing(FlashSuccess -> ProviderProof.Confirmed)
        }
    }

  /** Accepts the invitation or password link the flow left with ([[accept]]), for the link's account, whoever is
    * signed in in this browser, and signs in to it as accepting it with a password does
    * ([[LoginController.acceptInvitation]]): in the invitation's contest, a new session that keeps nothing of this
    * one. The link is checked and used, and the identity linked, in one transaction
    * ([[AccountTokenService.acceptLinkByProvider]]); a refusal changes nothing, and a refused link's
    * message never says why. A Wikimedia sign-in by the account's own wiki account then verifies that. Root's
    * acceptance is logged at WARN (B2).
    */
  private def accepted(profile: ExternalProfile, flowData: Map[String, String],
      fail: (String, String, Option[Long]) => Result)(implicit request: RequestHeader): Result =
    AccountTokenService.acceptLinkByProvider[(Long, LinkError)](flowData.getOrElse(AcceptedLink, ""),
      oauthSettings.wikimediaConfigured) { (user, session) =>
      IdentityLinker.linkAccepted(user.getId, profile)(session).left.map(user.getId -> _)
    } match {
      case Left(Left(refusal))             => fail("oauth.accept.link.invalid", refusal.reason, None)
      case Left(Right((accountId, error))) => fail(error.messageKey, error.reason, Some(accountId))
      case Right((link, account))          =>
        val line = s"oauth_link_accepted provider=${profile.provider} accountId=${account.getId}"
        if (account.isRoot) log.warn(s"$line root=true") else log.info(line)
        // the acceptance has committed: a failure here must not say that the sign-in failed. The class only (L3).
        // Only while the account is as the acceptance left it: handed over again since, it verifies nothing
        try {
          val unchanged = tx.localTx { implicit s =>
            val locked = User.lockUnchanged(account)
            locked.foreach(IdentityLinker.verifyWikiAccount(_, profile))
            locked.nonEmpty
          }
          if (!unchanged && IdentityLinker.sameWikiAccount(account, profile))
            log.info(s"wiki_account_verify_skipped accountId=${account.getId} reason=account_changed")
        } catch {
          case NonFatal(e) =>
            log.error(s"wiki_account_verify_failed accountId=${account.getId} error=${e.getClass.getName}")
        }
        ProviderProof.ofSignIn(signedInByLink(account, link), account)
    }

  /** A redirect back to the sign-in page, or to the own profile for a link or a confirmation, with the message, so
    * that the callback's code does not stay in the address bar; logs why (ids and our own codes
    * only; a provider's error text never): `accountId`, the account of the link that was not accepted.
    */
  private def failure(
      providerId: String,
      flowData: Map[String, String],
      messageKey: String,
      reason: String,
      cause: Option[Throwable],
      accountId: Option[Long] = None
  )(implicit request: RequestHeader): Result = {
    val mode = flowData.get(Mode).filter(Modes.contains).getOrElse("none")
    // an OAuthException's text is ours (a step, and the provider's error code at most); its
    // cause, a library's, only by class
    log.warn(s"oauth_refused provider=${Secured.logValue(providerId)} mode=$mode reason=${Secured.logValue(reason)}" +
      accountId.fold("")(id => s" accountId=$id") +
      cause.fold("")(e =>
        s" detail=${Secured.logValue(e.getMessage)} cause=${Option(e.getCause).fold("none")(_.getClass.getName)}"))
    val session = request.session -- FlowKeys
    val shownKey = refusalKey(messageKey, mailOn = !mail.switchedOff)
    (flowData.get(Mode), flowData.get(LinkUser).flatMap(_.toLongOption)) match {
      case (Some(LinkMode | ConfirmMode), Some(userId)) =>
        Redirect(routes.UserController.editUser(userId)).withSession(session).flashing(FlashError -> shownKey)
      case _ =>
        Redirect(routes.LoginController.login(Secured.safeLocalPath(flowData.get(ReturnTo))))
          .withSession(session)
          .flashing(FlashError -> shownKey)
    }
  }
}

object OAuthController {

  /** Why the user may not link an identity to their account now, if they may not (B1): the message's key and the log's
    * reason.
    */
  def linkRefusal(user: User): Option[(String, String)] =
    if (!user.mayTakeAccessRole) Some("oauth.link.unverified" -> "link_account_unverified")
    else None

  /** The message of a refusal: one that names a mailed invitation has another while no mail is sent
    * ([[services.UserService.mailOn]]).
    */
  def refusalKey(messageKey: String, mailOn: Boolean): String =
    if (mailOn) messageKey
    else messageKey match {
      case "oauth.unverified"             => "oauth.unverified.mail.off"
      case "oauth.link.unverified"        => "oauth.link.unverified.mail.off"
      case "oauth.google.email.not.proof" => "oauth.google.email.not.proof.mail.off"
      case "oauth.choose.proof.needed"    => "oauth.choose.proof.needed.mail.off"
      case other                          => other
    }

  /** The log's reason of an unlinking refused because the form didn't say that it was the last way in. */
  private val LastWayIn = "last_way_in"
  private val RootsLastWayIn = "last_way_in_of_root"

  val Provider = "oauth.provider"
  val StateKey = "oauth.state"
  val Verifier = "oauth.verifier"
  val NonceKey = "oauth.nonce"
  val StartedAt = "oauth.at"
  val Mode = "oauth.mode"
  val LinkUser = "oauth.uid"
  val ReturnTo = "oauth.returnTo"

  /** The link an `accept` flow accepts: the hash of its value ([[AccountTokenService.hash]]), never the value. */
  val AcceptedLink = "oauth.accepted"

  val FlowKeys: Seq[String] =
    Seq(Provider, StateKey, Verifier, NonceKey, StartedAt, Mode, LinkUser, ReturnTo, AcceptedLink)

  /** The own profile's nonce for its Link and "Confirm with ..." buttons (M3), set by each rendering of the profile. */
  val LinkNonceKey = "oauth.link.nonce"

  /** The link whose page was opened last in this browser, by its value's hash, and that page's nonce for its Google
    * and Wikimedia buttons: set together by each rendering of the page ([[offer]]).
    */
  val OfferedLink = "oauth.accept.link"
  val AcceptNonceKey = "oauth.accept.nonce"

  /** The session entries of the page of the link `token`, whose buttons carry `nonce` ([[OAuthController.accept]]). */
  def offer(token: String, nonce: String): Seq[(String, String)] =
    Seq(OfferedLink -> AccountTokenService.hash(token), AcceptNonceKey -> nonce)

  val LoginMode = "login"
  val LinkMode = "link"
  val ConfirmMode = "confirm"
  val AcceptMode = "accept"

  private val Modes = Set(LoginMode, LinkMode, ConfirmMode, AcceptMode)

  /** The flash keys the sign-in and profile pages show the outcome of a sign-in or link with. */
  val FlashSuccess = "oauth-success"
  val FlashError = "oauth-error"

  /** The messages those flashes may hold; the pages show no other ([[ProviderProof.Confirmed]] is shown where the
    * profile asked for it).
    */
  val MessageKeys: Set[String] = Set(
    "oauth.failed", "oauth.cancelled", "oauth.busy", "oauth.no.account", "oauth.ambiguous", "oauth.unverified",
    "oauth.linked.other", "oauth.linked", "oauth.linked.wiki.set", "oauth.linked.wiki.taken", "oauth.unlinked",
    "oauth.link.unverified", "oauth.google.email.not.proof",
    "oauth.unverified.mail.off", "oauth.link.unverified.mail.off", "oauth.google.email.not.proof.mail.off",
    "oauth.choose.proof.needed.mail.off",
    "oauth.wiki.other.identity", "oauth.wiki.ask.organizer", "oauth.linked.wiki.other",
    "oauth.choose.expired", "oauth.choose.password.wrong", "oauth.choose.mail.sent", "oauth.choose.mail.not.sent",
    "oauth.choose.proof.needed", "oauth.choose.link.invalid", "oauth.unlinked.before", "oauth.choose.ask.organizer",
    "oauth.choose.too.many", "oauth.accept.link.invalid", "oauth.accept.page.old",
    "oauth.confirm.other", "oauth.unlink.last", "oauth.unlink.last.root"
  )
}
