package controllers
package account.own

import controllers.account.signin.FakeOAuth
import db.scalikejdbc.{AccountTokenJdbc, PasswordUse, PoolTxRunner, User, UserIdentityJdbc}
import modules.SignInExecutionContext
import org.intracer.wmua.ContestJury
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.specs2.matcher.MatchResult
import play.api.mvc.{ControllerComponents, Result, Session}
import play.api.test.CSRFTokenHelper._
import play.api.test._
import play.api.{Application, Configuration}
import services.AccountTokenService
import services.oauth.OAuthSettings
import testkit.Fixtures.verifiedRoot
import testkit.{RecordingMail, ScopedAppDbSpec, SequentialExamples, TestData, Unique}

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** The page of an invitation or a password link: its Google and Wikimedia buttons beside the password form, which
  * leave for `/oauth/<provider>/accept` with the nonce the page put in the session. What the start and the callback
  * refuse is `controllers.account.signin.OAuthAcceptSpec`'s.
  */
class LinkPageProvidersSpec extends ScopedAppDbSpec with FakeOAuth with SequentialExamples {
  sequential

  override protected def sequentialReason: String =
    "its examples share the fake providers and the tag of their names, each set before its sign-in"

  private val OrPassword = "or set a password"
  private val ReplacesPassword =
    "Signing in with Google or Wikimedia here removes this account's password and signs out its other sessions."

  private def login(implicit app: Application): LoginController = loginWith(settings)

  private def loginWith(offered: OAuthSettings)(implicit app: Application): LoginController =
    new LoginController(userService(new RecordingMail), app.injector.instanceOf[ControllerComponents],
      app.injector.instanceOf[SignInExecutionContext], ThemeCookies.default, offered, passwords = PasswordUse.On,
      tx = PoolTxRunner)

  /** An account and a mailed link of it, an invitation into the contest if one is given. */
  private def withLink(contest: Option[ContestJury] = None, password: Option[String] = None): (User, String) = {
    val user = TestData.createAccount(User(Unique.name("Ivy"), Unique.email("ivy"), password = password.map(hash)))
    val purpose = if (contest.isEmpty) AccountTokenJdbc.PasswordReset else AccountTokenJdbc.Invitation
    val (_, token) = TestData.createLink(user.getId, purpose, user.email, contest.flatMap(_.id),
      contest.map(_ => "jury"), Some(verifiedRoot().getId))
    (user, token)
  }

  private def open(token: String, from: Session = Session(), host: String = Host)(implicit
      app: Application): Future[Result] =
    call(login.invitation(token), get(s"/invitation/$token", host, from).withCSRFToken)

  private def post(token: String, password: String, repeat: String, from: Session)(implicit
      app: Application): Future[Result] =
    call(login.acceptInvitation(),
      FakeRequest(POST, "/invitation").withHeaders(HOST -> Host).withSession(from.data.toSeq: _*)
        .withFormUrlEncodedBody("token" -> token, "password" -> password, "repeat.password" -> repeat).withCSRFToken)

  /** The session cookie the browser has after `result`: the one it sent (`before`), unless `result` sets one. */
  private def after(result: Future[Result], before: Session = Session()): Session =
    await(result).newSession.getOrElse(before)

  private def parsed(result: Future[Result]): Document = Jsoup.parse(contentAsString(result))

  /** The provider buttons' addresses, by the button's text. */
  private def buttons(page: Document): Map[String, String] =
    page.select("a[href*=/oauth/]").asScala.map(a => a.text -> a.attr("href")).toMap

  private def nonceOf(address: String): String = address.split("[?&]n=")(1)

  private val PageKeys = Seq(OAuthController.OfferedLink, OAuthController.AcceptNonceKey)

  /** Both buttons, above the password form, with the one nonce the session has beside the link's hash. */
  private def offersBoth(result: Future[Result], token: String): MatchResult[Any] = {
    val page = parsed(result)
    val session = after(result)
    val nonce = session.get(OAuthController.AcceptNonceKey).getOrElse("")
    (nonce must not(beEmpty)) and
      (session.get(OAuthController.OfferedLink) === Some(AccountTokenService.hash(token))) and
      (buttons(page) === Map(
        "Sign in with Google" -> s"/oauth/google/accept?n=$nonce",
        "Sign in with Wikimedia" -> s"/oauth/wikimedia/accept?n=$nonce")) and
      (page.select("div:has(a[href*=/oauth/]) ~ form input[name=password]").size === 1) and
      (page.text must contain(OrPassword)) and
      // the page's address holds the token: never sent on, and never in a button's address
      (header("Referrer-Policy", result) === Some("no-referrer")) and
      (header(CACHE_CONTROL, result) === Some("no-store")) and
      (page.select(s"a[href*=$token]").size === 0) and
      (session.data.values.filter(_.contains(token)) must beEmpty)
  }

  private def offersNone(result: Future[Result]): MatchResult[Any] = {
    val page = parsed(result)
    (buttons(page) must beEmpty) and
      (page.text must not(contain(OrPassword))) and
      (page.text must not(contain(ReplacesPassword))) and
      (await(result).newSession must beNone)
  }

  "a link's page [J-01, J-04]" should {
    "offer Google and Wikimedia above the password form" in testDbApp { implicit app =>
      val (user, token) = withLink(Some(newContest()))

      val result = open(token)

      status(result) === OK
      offersBoth(result, token)
      val page = parsed(result)
      page.select("form input[name=token]").attr("value") === token
      page.text must not(contain(ReplacesPassword))
      // whose account it is, is not for the page to say
      page.text must not(contain(user.email))
      page.text must not(contain(user.fullname))
    }

    "have a nonce of its own each time, and leave somebody signed in here as they were" in testDbApp { implicit app =>
      val other = account(Unique.email("other"), None, "jury", verified = true)
      val (_, token) = withLink()
      val before = Session(signedInAs(other).data + (OAuthController.LinkNonceKey -> "profile-nonce"))

      val first = after(open(token, from = before))
      val second = after(open(token, from = first))

      (first.data -- PageKeys) === before.data
      (second.data -- PageKeys) === before.data
      actsAs(second) === Some(other.getId)
      first.get(OAuthController.AcceptNonceKey) !== second.get(OAuthController.AcceptNonceKey)
    }

    "offer none on a host without providers, the session unchanged" in testDbApp { implicit app =>
      val (_, token) = withLink(password = Some("old-password"))

      val result = open(token, host = Other)

      status(result) === OK
      offersNone(result)
      parsed(result).select("form input[name=password]").size === 1
    }

    "say that a provider's sign-in removes the account's password, if it has one" in testDbApp { implicit app =>
      val (_, token) = withLink(password = Some("old-password"))

      val result = open(token)

      offersBoth(result, token)
      val page = parsed(result)
      val warning = page.getElementById("provider-replaces-password")
      warning.text === ReplacesPassword
      // read with each button
      page.select("a[href*=/oauth/]").asScala.map(_.attr("aria-describedby")).toSet === Set(warning.id)
    }

    "name the contest of the link, and none for a link without one" in testDbApp { implicit app =>
      val contest = newContest()
      val (_, invitation) = withLink(Some(contest))
      val (_, reset) = withLink()

      val line = s"This link is for the jury of ${contest.fullName}."
      parsed(open(invitation)).text must contain(line)
      // on a host without providers too
      parsed(open(invitation, host = Other)).text must contain(line)
      parsed(post(invitation, "one-password", "another-password", Session())).text must contain(line)
      parsed(open(reset)).text must not(contain("This link is for the jury of"))
    }

    "write the contest's name as text, whatever characters it has" in testDbApp { implicit app =>
      val contest = TestData.createContest("A & <b>B</b>")
      val (_, token) = withLink(Some(contest))

      val result = open(token)

      status(result) === OK
      contentAsString(result) must contain("This link is for the jury of A &amp; &lt;b&gt;B&lt;/b&gt; ")
      val page = parsed(result)
      page.text must contain(s"This link is for the jury of ${contest.fullName}.")
      page.select("p b").size === 0
    }

    "offer Google alone where only Google is set up, to an account without an email: its wiki account is its login" in
      testDbApp { implicit app =>
        val onlyGoogle = new OAuthSettings(Configuration.from(Map(
          "oauth.google.clientId" -> "google-client",
          "oauth.google.clientSecret" -> "google-secret",
          "oauth.google.hosts" -> Seq(Host))))
        val name = wiki("Ivy")
        val user = TestData.createAccount(User(Unique.name("Ivy"), "", password = None, wikiAccount = Some(name)))
        val (_, token) = TestData.createLink(user.getId, AccountTokenJdbc.Invitation, "", newContest().id, Some("jury"),
          Some(verifiedRoot().getId), shared = true)

        val result = call(loginWith(onlyGoogle).invitation(token), get(s"/invitation/$token").withCSRFToken)

        status(result) === OK
        val page = parsed(result)
        buttons(page).keySet === Set("Sign in with Google")
        page.text must contain(s"Choose a password to sign in to WLX Jury. Your wiki account, $name, is your login.")
      }

    "say nothing of a refused link, and offer nothing for it" in testDbApp { implicit app =>
      val (_, used) = withLink(Some(newContest()))
      AccountTokenService.acceptPasswordLink(used, hash("their-password"),
        passwords = PasswordUse.On).isRight must beTrue

      forall(Seq(used, AccountTokenService.generate(), "not-a-token")) { token =>
        val result = open(token)
        (status(result) === NOT_FOUND) and
          offersNone(result) and
          (parsed(result).text must not(contain("for the jury of")))
      }
    }

    "offer them again after two different passwords, with a nonce the session has" in testDbApp { implicit app =>
      val (_, token) = withLink(Some(newContest()))
      val opened = after(open(token))

      val result = post(token, "one-password", "another-password", opened)

      status(result) === BAD_REQUEST
      offersBoth(result, token)
      after(result).get(OAuthController.AcceptNonceKey) !== opened.get(OAuthController.AcceptNonceKey)
    }

    "lead to the account signed in, without a password: the page, its button, the callback" in testDbApp {
      implicit app =>
        val contest = newContest()
        val (user, token) = withLink(Some(contest), password = Some("old-password"))
        google.profile = googleProfile(subj("g-1"), Unique.email("personal", "gmail.com"))

        val page = open(token)
        val opened = after(page)
        val button = buttons(parsed(page))("Sign in with Google")
        val start = call(controller.accept("google", Some(nonceOf(button))),
          get(button, session = opened).withHeaders("Sec-Fetch-Site" -> "same-origin"))
        status(start) === SEE_OTHER
        redirectLocation(start).get must startWith("https://google.example/authorize?")
        val away = after(start, opened)
        val back = call(controller.callback("google"),
          get(s"/oauth/google/callback?${good(away.data)}", session = away))

        status(back) === SEE_OTHER
        val signedIn = after(back, away)
        actsAs(signedIn) === Some(user.getId)
        signedIn.get(Secured.CurrentContestId) === Some(contest.getId.toString)
        User.findById(user.getId).get.password must beNone
        UserIdentityJdbc.find("google", subj("g-1")).map(_.userId) === Some(user.getId)
        // the link is used
        status(open(token)) === NOT_FOUND
    }
  }
}
