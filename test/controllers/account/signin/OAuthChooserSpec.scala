package controllers
package account.signin

import db.scalikejdbc.{AccountTokenJdbc, PoolTxRunner}
import db.scalikejdbc.{PasswordUse, User, UserContestJdbc, UserIdentityJdbc}
import modules.BlockingExecutionContext
import org.apache.pekko.stream.Materializer
import play.api.mvc._
import play.api.test.CSRFTokenHelper._
import play.api.test._
import play.api.{Application, Configuration}
import scalikejdbc.scalikejdbcSQLInterpolationImplicitDef
import services.PasswordHasher
import services.oauth._
import testkit.TestData
import testkit.Unique
import testkit.{AccountTestSupport, LogCapture, RecordingMail, RecordingMailOff, ScopedAppDbSpec}
import ua.org.wikimedia.wlx.jury.ContestJury

import java.net.URI
import scala.concurrent.Future

/** The account chooser (OAuthChooserController): a Wikimedia sign-in whose username several
  * accounts have. A fake provider; no call leaves the JVM.
  */
class OAuthChooserSpec extends ScopedAppDbSpec with Results with AccountTestSupport {

  private implicit def materializer(implicit app: Application): Materializer = app.materializer

  private val Host = "jury.example.org"

  /** A Wikimedia that signs in as `profile`: one for each sign-in, as examples at once sign in as accounts of their
    * own.
    */
  private final class FakeWikimedia(profile: ExternalProfile) extends OAuthProvider {
    val id: String = OAuthProviders.Wikimedia
    def authorizationUri(client: OAuthClient, redirectUri: URI, flow: OAuthFlow): URI =
      URI.create(s"https://wikimedia.example/authorize?state=${flow.state.getValue}")
    def exchange(client: OAuthClient, redirectUri: URI, code: String, flow: OAuthFlow): ExternalProfile = profile
  }

  private val settings = new OAuthSettings(Configuration.from(Map(
    "oauth.wikimedia.clients" -> Seq(Map("host" -> Host, "clientId" -> "wm-client", "clientSecret" -> "wm-secret"))
  )))

  private def oauth(profile: ExternalProfile)(implicit app: Application) =
    new OAuthController(settings, new OAuthProviders(Seq(new FakeWikimedia(profile))),
      app.injector.instanceOf[BlockingExecutionContext],
      app.injector.instanceOf[ControllerComponents], ThemeCookies.default, PasswordUse.On, tx = PoolTxRunner,
      mail = new RecordingMail)

  private def chooser(mail: RecordingMail)(implicit app: Application) =
    new OAuthChooserController(app.injector.instanceOf[BlockingExecutionContext],
      app.injector.instanceOf[ControllerComponents], ThemeCookies.default, userService(mail), PasswordUse.On,
      PoolTxRunner, hasher = PasswordHasher.default)

  private def get(path: String, session: Session = Session()) =
    FakeRequest(GET, path).withHeaders(HOST -> Host).withSession(session.data.toSeq: _*)

  private def post(path: String, session: Session, form: (String, String)*) =
    FakeRequest(POST, path).withHeaders(HOST -> Host).withSession(session.data.toSeq: _*).withFormUrlEncodedBody(
      form: _*)

  /** Signs in with Wikimedia as `username`: the callback's result. */
  private def signIn(username: String, subject: String)(implicit app: Application): Future[Result] = {
    val wikimedia = oauth(ExternalProfile(OAuthProviders.Wikimedia, subject, username = Some(username)))
    val started = applyChecked(wikimedia.login("wikimedia"))(get("/oauth/wikimedia/login"))
    val ps = session(started)
    applyChecked(wikimedia.callback("wikimedia"))(
      get(s"/oauth/wikimedia/callback?code=c&state=${ps.get(OAuthController.StateKey).get}", ps))
  }

  private def flowOf(result: Future[Result]): String = session(result).get(OAuthChooserController.Flow).get

  /** The session's option token of the account. */
  private def optionOf(s: Session, user: User): String =
    s.get(OAuthChooserController.Options).get.split(",").map(_.split(":")).collectFirst {
      case Array(o, id) if id == user.getId.toString => o
    }.get

  private def actsAs(
      s: Session): Option[Long] = Secured.sessionUserOf(FakeRequest().withSession(s.data.toSeq: _*)).flatMap(_.id)

  /** What [[twins]] built: the two accounts, their contest, their shared wiki account ("Twin Name <n>") and the
    * Wikimedia subject the example signs in with (`wm-<n>`).
    */
  private final case class Twins(placeholder: User, juror: User, wiki: String, subject: String, contest: ContestJury)

  /** A wiki account name and a Wikimedia subject no other example has. */
  private def wikiAndSubject(): (String, String) = (Unique.wikiName("Twin Name"), s"wm${Unique.tag()}")

  /** Two accounts with the same wiki account ("Twin Name <n>"), as S2 stores both: a placeholder (no
    * password, no email) and a juror who signs in with a password and has a verified email.
    */
  private def twins(): Twins = {
    val contest = newContest()
    val (wiki, subject) = wikiAndSubject()
    val placeholder = TestData.createAccount(User("Placeholder", "", password = None, wikiAccount = Some(wiki)))
    TestData.addMembership(placeholder.getId, contest.getId, "board")
    val juror = account(Unique.email("juror"), contest.id, "jury", verified = true, wikiAccount = Some(wiki))
    Twins(placeholder, juror, wiki, subject, contest)
  }

  "a Wikimedia sign-in matching several accounts [J-05]" should {
    "list them by option tokens, with masked emails, and contests only for one chosen directly" in testDbApp {
      implicit app =>
        val Twins(placeholder, juror, wiki, subject, contest) = twins()

        val result = signIn(wiki, subject)

        redirectLocation(result).get must startWith("/oauth/choose?flow=")
        val ps = session(result)
        ps.get(Secured.AccountId) must beNone
        val page =
          contentAsString(
            applyChecked(chooser(new RecordingMail).page(flowOf(result)))(get("/oauth/choose", ps).withCSRFToken))
        page must contain("j***@e***.com")
        page must not(contain(juror.email))
        page must not(contain("example.com"))
        // F3: the account that needs a proof shows no contests or roles
        page must not(contain(contest.name))
        // the placeholder can't be chosen (F1): no form names its option
        page must not(contain(optionOf(ps, placeholder)))
        page must contain(optionOf(ps, juror))
        page must not(contain(s"""value="${juror.getId}""""))
        UserIdentityJdbc.find("wikimedia", subject) must beNone
    }

    "not link an account without a login name of its own, nor list it as choosable (F1)" in testDbApp { implicit app =>
      val Twins(placeholder, _, wiki, subject, _) = twins()
      val ps = session(signIn(wiki, subject))
      val flow = ps.get(OAuthChooserController.Flow).get

      // the placeholder's only name is the shared wiki account: no session could name it
      val page =
        contentAsString(applyChecked(chooser(new RecordingMail).page(flow))(get("/oauth/choose", ps).withCSRFToken))
      page must contain("This account cannot be chosen here")
      val chosen = applyChecked(chooser(new RecordingMail).choose())(post("/oauth/choose", ps, "flow" -> flow,
        "option" -> optionOf(ps, placeholder), "proof" -> "direct"))

      flash(chosen).get(OAuthController.FlashError) === Some("oauth.choose.ask.organizer")
      UserIdentityJdbc.find("wikimedia", subject) must beNone
      User.findById(placeholder.getId).get.wikiAccountVerified must beFalse
      session(chosen).get(Secured.AccountId) must beNone
    }

    "offer no password proof for a password with an unverified email (F4)" in testDbApp { implicit app =>
      val contest = newContest()
      val (wiki, subject) = wikiAndSubject()
      account(Unique.email("one"), contest.id, "jury", verified = true, wikiAccount = Some(wiki))
      val claimed = account(Unique.email("claimed"), contest.id, "jury", verified = false, wikiAccount = Some(wiki))
      val ps = session(signIn(wiki, subject))

      val tried =
        applyChecked(chooser(new RecordingMail).choose())(
          post("/oauth/choose", ps, "flow" -> ps.get(OAuthChooserController.Flow).get,
            "option" -> optionOf(ps, claimed), "proof" -> "password", "password" -> "secret"))

      flash(tried).get(OAuthController.FlashError) === Some("oauth.choose.proof.needed")
      UserIdentityJdbc.find("wikimedia", subject) must beNone
    }

    "stop password proofs after five wrong ones in a choice (F4)" in testDbApp { implicit app =>
      val Twins(_, juror, wiki, subject, _) = twins()
      val ps = session(signIn(wiki, s"$subject-cap"))
      val flow = ps.get(OAuthChooserController.Flow).get
      def wrong() = flash(applyChecked(chooser(new RecordingMail).choose())(post("/oauth/choose", ps, "flow" -> flow,
        "option" -> optionOf(ps, juror), "proof" -> "password", "password" -> "not-it")))
        .get(OAuthController.FlashError)

      forall(1 to OAuthChooserController.MaxPasswordFailures)(_ => wrong() === Some("oauth.choose.password.wrong"))
      wrong() === Some("oauth.choose.too.many")
      val right = applyChecked(chooser(new RecordingMail).choose())(post("/oauth/choose", ps, "flow" -> flow,
        "option" -> optionOf(ps, juror), "proof" -> "password", "password" -> "secret"))
      flash(right).get(OAuthController.FlashError) === Some("oauth.choose.too.many")
      UserIdentityJdbc.find("wikimedia", s"$subject-cap") must beNone
    }

    "need the password of an account one can sign in to; a wrong one links nothing" in testDbApp { implicit app =>
      val Twins(_, juror, wiki, subject, _) = twins()
      val ps = session(signIn(wiki, subject))
      val flow = ps.get(OAuthChooserController.Flow).get
      def choose(form: (String, String)*) =
        applyChecked(chooser(new RecordingMail).choose())(post("/oauth/choose", ps, form: _*))

      val direct = choose("flow" -> flow, "option" -> optionOf(ps, juror), "proof" -> "direct")
      flash(direct).get(OAuthController.FlashError) === Some("oauth.choose.proof.needed")

      val notIt = s"not-it${Unique.tag()}" // the example's own wrong password: no other spec's line can name it
      val ((wrong, named), lines) = LogCapture.ids(accounts = Seq(juror.getId)).lines("security.auth")(
        LogCapture.byValues.lines("security.auth")(await(choose("flow" -> flow, "option" -> optionOf(ps, juror),
          "proof" -> "password", "password" -> notIt))))
      flash(Future.successful(wrong)).get(OAuthController.FlashError) === Some("oauth.choose.password.wrong")
      lines.exists(_.startsWith(s"oauth_choose_proof_failed accountId=${juror.getId} proof=password ip=")) must beTrue
      // the whole line, and any other of any thread, names the account by its id only: no email, wiki name or password
      named.naming(juror.email, wiki, wiki.replace(' ', '_'), notIt) must beEmpty
      UserIdentityJdbc.find("wikimedia", subject) must beNone
      session(Future.successful(wrong)).get(Secured.AccountId) must beNone

      val right = choose("flow" -> flow, "option" -> optionOf(ps, juror), "proof" -> "password", "password" -> "secret")
      actsAs(session(right)) === Some(juror.getId)
      UserIdentityJdbc.find("wikimedia", subject).map(_.userId) === Some(juror.getId)
      User.findById(juror.getId).get.wikiAccountVerified must beTrue
      // the next sign-in goes straight to it, by its subject
      actsAs(session(signIn(wiki, subject))) === Some(juror.getId)
    }

    "prove an account by a link mailed to its verified address, opened in the same browser" in testDbApp {
      implicit app =>
        val Twins(_, juror, wiki, subject, _) = twins()
        val mail = new RecordingMail
        val ps = session(signIn(wiki, subject))
        val flow = ps.get(OAuthChooserController.Flow).get

        val sent = applyChecked(chooser(mail).choose())(
          post("/oauth/choose", ps, "flow" -> flow, "option" -> optionOf(ps, juror), "proof" -> "mail"))
        flash(sent).get(OAuthController.FlashSuccess) === Some("oauth.choose.mail.sent")
        mail.recipients === Seq(juror.email)
        mail.sent.last._4 must contain(wiki)
        UserIdentityJdbc.find("wikimedia", subject) must beNone
        val token = """/oauth/choose/confirm/([A-Za-z0-9_-]{43})""".r.findFirstMatchIn(mail.sent.last._4).get.group(1)

        // another browser (no choice in its session) gets nothing
        val elsewhere = applyChecked(chooser(mail).confirm())(post("/oauth/choose/confirm", Session(), "token" -> token))
        flash(elsewhere).get(OAuthController.FlashError) === Some("oauth.choose.expired")

        val confirmed = applyChecked(chooser(mail).confirm())(post("/oauth/choose/confirm", ps, "token" -> token))
        actsAs(session(confirmed)) === Some(juror.getId)
        UserIdentityJdbc.find("wikimedia", subject).map(_.userId) === Some(juror.getId)
        // single use
        val again = applyChecked(chooser(mail).confirm())(post("/oauth/choose/confirm", ps, "token" -> token))
        session(again).get(Secured.AccountId) must beNone
    }

    "offer no mailed link while the installation sends no mail, and make none that is asked for" in testDbApp {
      implicit app =>
        val Twins(_, juror, wiki, subject, _) = twins()
        val mail = new RecordingMailOff
        val ps = session(signIn(wiki, subject))
        val flow = ps.get(OAuthChooserController.Flow).get
        def page(mail: RecordingMail) =
          contentAsString(applyChecked(chooser(mail).page(flow))(get("/oauth/choose", ps).withCSRFToken))
        val (on, off) = (page(new RecordingMail), page(mail))
        val asked = applyChecked(chooser(mail).choose())(
          post("/oauth/choose", ps, "flow" -> flow, "option" -> optionOf(ps, juror), "proof" -> "mail")
        )

        (on must contain("value=\"mail\"")) and (off must not(contain("value=\"mail\""))) and
          (off must contain("value=\"password\"")) and (off must contain("or ask your contest admin.")) and
          (flash(asked).get(OAuthController.FlashError) === Some("oauth.choose.proof.needed.mail.off")) and
          (OAuthController.MessageKeys must contain("oauth.choose.proof.needed.mail.off")) and
          (AccountTokenJdbc.findByUser(juror.getId) must beEmpty) and (mail.sent must beEmpty)
    }

    "refuse a mailed link's account that became root after it was sent: as not this choice, nothing linked" in
      testDbApp { implicit app =>
        val Twins(_, juror, wiki, subject, _) = twins()
        val mail = new RecordingMail
        val ps = session(signIn(wiki, subject))
        val flow = ps.get(OAuthChooserController.Flow).get
        val sent = applyChecked(chooser(mail).choose())(
          post("/oauth/choose", ps, "flow" -> flow, "option" -> optionOf(ps, juror), "proof" -> "mail"))
        flash(sent).get(OAuthController.FlashSuccess) === Some("oauth.choose.mail.sent")
        val token = """/oauth/choose/confirm/([A-Za-z0-9_-]{43})""".r.findFirstMatchIn(mail.sent.last._4).get.group(1)
        sql"UPDATE users SET is_root = 1 WHERE id = ${juror.getId}".update.apply()

        val confirmed = applyChecked(chooser(mail).confirm())(post("/oauth/choose/confirm", ps, "token" -> token))
        flash(confirmed).get(OAuthController.FlashError) === Some("oauth.choose.expired")
        session(confirmed).get(Secured.AccountId) must beNone
        UserIdentityJdbc.find("wikimedia", subject) must beNone
      }

    "refuse a tampered or expired flow, and an option not of the session's choice" in testDbApp { implicit app =>
      val Twins(_, placeholder, wiki, subject, _) = twins()
      val ps = session(signIn(wiki, subject))
      val flow = ps.get(OAuthChooserController.Flow).get
      val c = chooser(new RecordingMail)

      flash(applyChecked(c.page("forged"))(get("/oauth/choose", ps))).get(OAuthController.FlashError) === Some(
        "oauth.choose.expired")
      val forgedFlow = applyChecked(c.choose())(
        post("/oauth/choose", ps, "flow" -> "forged", "option" -> optionOf(ps, placeholder), "proof" -> "direct"))
      flash(forgedFlow).get(OAuthController.FlashError) === Some("oauth.choose.expired")
      val forgedOption =
        applyChecked(c.choose())(
          post("/oauth/choose", ps, "flow" -> flow, "option" -> placeholder.getId.toString, "proof" -> "direct"))
      flash(forgedOption).get(OAuthController.FlashError) === Some("oauth.choose.expired")
      val old =
        ps + (OAuthChooserController.At -> (System.currentTimeMillis - OAuthChooserController.ValidMillis - 1000).toString)
      val expired = applyChecked(c.choose())(
        post("/oauth/choose", old, "flow" -> flow, "option" -> optionOf(ps, placeholder), "proof" -> "password",
          "password" -> "secret"))
      flash(expired).get(OAuthController.FlashError) === Some("oauth.choose.expired")
      UserIdentityJdbc.find("wikimedia", subject) must beNone
    }

    "never list a root account" in testDbApp { implicit app =>
      val Twins(placeholder, juror, wiki, subject, contest) = twins()
      val root =
        account(Unique.email("root"), None, "jury", verified = true, root = true, wikiAccount = Some(wiki))
      val ps = session(signIn(wiki, subject))

      ps.get(OAuthChooserController.Options).get.split(",").map(_.split(":")(1)).toSet ===
        Set(placeholder.getId.toString, juror.getId.toString)
      val page = contentAsString(
        applyChecked(chooser(new RecordingMail).page(ps.get(OAuthChooserController.Flow).get))(
          get("/oauth/choose", ps).withCSRFToken))
      page must not(contain("r***@e***.com"))
      root.id must beSome
    }
  }

}
