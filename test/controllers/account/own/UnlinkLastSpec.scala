package controllers
package account.own

import db.scalikejdbc.StoredPassword
import db.scalikejdbc.User
import org.jsoup.nodes.{Document, Element}
import org.specs2.matcher.MatchResult
import play.api.Application
import play.api.mvc.{Result, Session}
import play.api.test._
import services.PasswordHasher
import services.oauth.{OAuthProvider, OAuthProviders, OAuthSettings}
import testkit.{ScopedAppDbSpec, TestData, Unique}

import java.time.ZonedDateTime
import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** Unlinking the account's last way to sign in: the profile's card warns at its button, and only a form that showed the
  * warning unlinks it ([[LinkedAccountsCard.lastWayIn]]).
  */
class UnlinkLastSpec extends ScopedAppDbSpec with OwnProfileRequests {

  import OAuthProviders.{Google, Wikimedia}

  private val Warning =
    "This is your only way to sign in. If you unlink it, you will need a new invitation from your contest admin."

  private val RootOnly =
    "This is your only way to sign in, so it can't be unlinked. Link another account first."

  /** A root account with the stored hash; no contest's switch concerns it. */
  private def rootWith(hash: Option[String]): User =
    stored(TestData.createAccount(User("Root", Unique.email("root"), password = hash, isRoot = true,
      emailVerifiedAt = Some(ZonedDateTime.now))))

  private def unlinkForm(page: Document, subject: String): Element =
    page.select("form[action$=/unlink]").asScala.find(_.select("input[name=subject]").attr("value") == subject).get

  /** Whether the card warns at the identity's button, whose form then says that it did. */
  private def warned(page: Document, subject: String): Boolean = {
    val form = unlinkForm(page, subject)
    val described = form.select("button").attr("aria-describedby")
    val warning = Option.when(described.nonEmpty)(page.getElementById(described)).fold("")(_.text)
    val says = form.select("input[name=last]").attr("value") == "true"
    if (says != (warning == Warning)) throw new IllegalStateException(s"last=$says, but the warning is '$warning'")
    says
  }

  /** Posts the card's form of the identity as `page` has it. */
  private def press(user: User, page: Document, provider: String, subject: String, offered: OAuthSettings = settings)(
      implicit app: Application): Future[Result] = {
    val fields = unlinkForm(page, subject).select("input[name]").asScala.map(i => i.attr("name") -> i.attr("value"))
      .filter(_._1 != "csrfToken").toSeq
    post(user, provider, offered, fields: _*)
  }

  private def post(user: User, provider: String, offered: OAuthSettings, fields: (String, String)*)(implicit
      app: Application): Future[Result] =
    call(controllerWith(new OAuthProviders(Seq.empty[OAuthProvider]), offered).unlink(provider),
      FakeRequest(POST, s"/oauth/$provider/unlink").withHeaders(HOST -> Host)
        .withSession(signedInAs(user).data.toSeq: _*).withFormUrlEncodedBody(fields: _*))

  private def card(user: User, offered: OAuthSettings = settings)(implicit app: Application): Document =
    pageOf(open(user, signedInAs(user), offered))

  private def done(result: Future[Result], provider: String, subject: String): MatchResult[Any] =
    (flash(result).get(OAuthController.FlashSuccess) === Some("oauth.unlinked")) and
      (linked(provider, subject) must beFalse)

  private def refused(result: Future[Result], user: User, provider: String, subject: String,
      key: String = "oauth.unlink.last"): MatchResult[Any] =
    (redirectLocation(result) === Some(routes.UserController.editUser(user.getId).url)) and
      (flash(result).get(OAuthController.FlashError) === Some(key)) and
      (linked(provider, subject) must beTrue) and (stored(user).authVersion === user.authVersion) and
      (await(result).newSession.getOrElse(Session()).get(Secured.AuthVersion) must beNone)

  "unlinking an account [J-32]" should {

    "need no warning while another linked one is left" in testDbApp { implicit app =>
      val user = juror()
      val google = link(user, Google)
      val wikimedia = link(user, Wikimedia)
      val page = card(user)
      (warned(page, google) must beFalse) and (warned(page, wikimedia) must beFalse) and
        done(press(user, page, Google, google), Google, google)
    }

    "need none while another one of the same provider is left" in testDbApp { implicit app =>
      val user = juror()
      val google = link(user, Google)
      link(user, Google): Unit
      val page = card(user)
      (warned(page, google) must beFalse) and done(press(user, page, Google, google), Google, google)
    }

    "warn at the last one's button, with no password, a switched-off or a retired one, and do it from there" in
      testDbApp { implicit app =>
        forall(Seq(juror(), juror(Some(Secret), passwordsOn = false), retired(StoredPassword.RetiredLegacy))) { user =>
          val google = link(user, Google)
          val page = card(user)
          (warned(page, google) must beTrue) and done(press(user, page, Google, google), Google, google)
        }
      }

    "be refused when it has become the last in another tab, then done from the page that says so" in testDbApp {
      implicit app =>
        val user = juror()
        val google = link(user, Google)
        val wikimedia = link(user, Wikimedia)
        val tabs = card(user)
        val first = done(press(user, tabs, Google, google), Google, google)
        val now = stored(user)
        val again = card(now)

        first and refused(press(now, tabs, Wikimedia, wikimedia), now, Wikimedia, wikimedia) and
          (warned(again, wikimedia) must beTrue) and
          done(press(now, again, Wikimedia, wikimedia), Wikimedia, wikimedia)
    }

    "be refused for any other value of the field" in testDbApp { implicit app =>
      val user = juror()
      val google = link(user, Google)
      forall(Seq("", "false", "1")) { value =>
        refused(post(user, Google, settings, "subject" -> google, "last" -> value), user, Google, google)
      }
    }

    "not count an account of a provider this host doesn't offer" in testDbApp { implicit app =>
      val user = juror()
      val google = link(user, Google)
      val wikimedia = link(user, Wikimedia)
      val page = card(user, googleOnly)
      (warned(page, google) must beTrue) and (warned(page, wikimedia) must beFalse) and
        refused(post(user, Google, googleOnly, "subject" -> google), user, Google, google) and
        done(press(user, page, Google, google, googleOnly), Google, google)
    }

    "need no warning with a usable password that may be used" in testDbApp { implicit app =>
      val user = juror(Some(Secret))
      val google = link(user, Google)
      val page = card(user)
      (warned(page, google) must beFalse) and done(press(user, page, Google, google), Google, google)
    }

    "be refused for root's last one, which no invitation could replace, whatever the form says" in testDbApp {
      implicit app =>
        forall(Seq(rootWith(None), rootWith(Some(StoredPassword.RetiredLegacy)))) { root =>
          val google = link(root, Google)
          val shown = card(root).select("#linked-accounts")
          (shown.text must contain(RootOnly)) and (shown.text must not(contain(Warning))) and
            (shown.select("form[action$=/unlink]").size === 0) and
            forall(Seq(Seq("last" -> "true"), Nil))(last =>
              refused(post(root, Google, settings, ("subject" -> google) +: last: _*), root, Google, google,
                "oauth.unlink.last.root"))
        }
    }

    "be root's to do while another linked one is left, then refused for that one" in testDbApp { implicit app =>
      val root = rootWith(None)
      val (google, wikimedia) = (link(root, Google), link(root, Wikimedia))
      val page = card(root)
      val first = done(press(root, page, Google, google), Google, google)
      val now = stored(root)
      (warned(page, google) must beFalse) and first and
        refused(post(now, Wikimedia, settings, "subject" -> wikimedia, "last" -> "true"), now, Wikimedia, wikimedia,
          "oauth.unlink.last.root")
    }

    "be root's to do with a password that signs in" in testDbApp { implicit app =>
      val root = rootWith(Some(hash(Secret)))
      val google = link(root, Google)
      val page = card(root)
      (warned(page, google) must beFalse) and done(press(root, page, Google, google), Google, google)
    }

    "say only that it failed for another account's, the last or not" in testDbApp { implicit app =>
      val user = juror()
      val theirs = link(juror(), Google)
      val result = post(user, Google, settings, "subject" -> theirs)
      (flash(result).get(OAuthController.FlashError) === Some("oauth.failed")) and
        (linked(Google, theirs) must beTrue)
    }
  }
}
