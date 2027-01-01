package controllers
package site

import db.scalikejdbc.{ContestJuryJdbc, Round, User, UserContestJdbc}
import org.jsoup.Jsoup
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import testkit.LogCapture
import testkit.ScopedAppDbSpec
import testkit.TestData
import testkit.TestData.memberOf
import testkit.Unique

import scala.concurrent.Future

/** The admin pages whose `contestId` is optional (rounds, users, import, greeting): without
  * it, the session's current contest, checked as if the page named it.
  */
class AdminPagesCurrentContestSpec extends ScopedAppDbSpec {

  private val pages = Seq("/admin/rounds", "/admin/users", "/admin/importusers", "/admin/greeting")

  /** What [[fixture]] built: Ann's and Bob's contests, a third contest of neither, and their admins. */
  private final case class Fixture(ten: Long, twenty: Long, thirty: Long, ann: User, bob: User)

  /** Two contests, each with a named round and its admin (Ann of the first, Bob of the second), and a third. */
  private def fixture(): Fixture = {
    val Seq(ten, twenty, thirty) = newContests(3).map(_.getId)
    TestData.insertRound(Round(None, 1, Some("Round of ten"), ten, active = true))
    TestData.insertRound(Round(None, 1, Some("Round of twenty"), twenty, active = true))
    Fixture(ten, twenty, thirty, memberOf(Unique.email("ann"), ten -> "admin"),
      memberOf(Unique.email("bob"), twenty -> "admin"))
  }

  private def get(path: String, user: User, currentContest: Option[Long], headers: (String, String)*)(implicit
      app: Application
  ): Future[Result] =
    route(app,
      FakeRequest(GET, path)
        .withSession(
          Seq(Secured.UserName -> user.email) ++ currentContest.map(Secured.CurrentContestId -> _.toString): _*)
        .withHeaders(headers: _*)
        .withCSRFToken
    ).get

  /** The log lines with all of `parts`. */
  private def lines(log: Seq[String], parts: String*): Int = log.count(line => parts.forall(line.contains))

  /** Each page without `contestId` is denied, logged with the session's contest as the target. */
  private def deniedInCurrentContest(user: User, currentContest: Long, reason: String)(implicit app: Application) =
    pages.foreach { path =>
      val (result, log) = LogCapture.ids(accounts = user.id).lines("security.authz") {
        val result = get(path, user, Some(currentContest))
        status(result)
        result
      }
      status(result) aka path mustEqual FORBIDDEN
      // not switched: the session's contest stays (a page response may write the session back,
      // upgraded or refreshed by modules.SessionLifetimeFilter, with the same contest)
      session(result).get(Secured.CurrentContestId) aka path must beNone.or(beSome(currentContest.toString))
      lines(log,
        s"currentContestId=$currentContest targetContestId=$currentContest resource=\"contest:$currentContest\"",
        s"reason=$reason") aka path mustEqual 1
    }

  "an admin page without contestId" should {
    "show the contest's admin their session's current contest" in {
      testDbApp { implicit app =>
        val f = fixture()
        val ann = f.ann
        pages.foreach(path => status(get(path, ann, Some(f.ten))) aka path mustEqual OK)

        val rounds = contentAsString(get("/admin/rounds", ann, Some(f.ten)))
        rounds must contain("Round of ten")
        rounds must not contain "Round of twenty"
        val users = contentAsString(get("/admin/users", ann, Some(f.ten)))
        users must contain(ann.email)
        users must not contain f.bob.email
      }
    }

    "show a member of another contest that contest, never the one the cookie names" in {
      testDbApp { implicit app =>
        val f = fixture()
        val bob = f.bob
        // not a member of the first: the session user is in their own contest, the second
        val rounds = get("/admin/rounds", bob, Some(f.ten))
        status(rounds) mustEqual OK
        contentAsString(rounds) must contain("Round of twenty")
        contentAsString(rounds) must not contain "Round of ten"
        contentAsString(get("/admin/users", bob, Some(f.ten))) must not contain f.ann.email
      }
    }

    "save the greeting of the session's current contest [A-17]" in {
      testDbApp { implicit app =>
        val f = fixture()
        val ann = f.ann
        val result = route(app,
          FakeRequest(POST, "/admin/greeting")
            .withSession(Secured.UserName -> ann.email, Secured.CurrentContestId -> f.ten.toString)
            .withFormUrlEncodedBody("greetingtemplate" -> "Welcome", "use" -> "true")
            .withCSRFToken
        ).get
        status(result) mustEqual SEE_OTHER
        ContestJuryJdbc.findById(f.ten).flatMap(_.greeting.text) === Some("Welcome")
        ContestJuryJdbc.findById(f.twenty).flatMap(_.greeting.text) === None
      }
    }

    "give the greeting page unique ids, its template's label tied to the textarea, not to the form" in {
      testDbApp { implicit app =>
        import scala.jdk.CollectionConverters._
        val f = fixture()
        val ann = f.ann
        val d = Jsoup.parse(contentAsString(get("/admin/greeting", ann, Some(f.ten))))
        val ids = d.select("[id]").asScala.toSeq.map(_.id)
        val label = d.select("label[for]").asScala.find(_.text.contains("Greeting template"))
        (ids.diff(ids.distinct) must beEmpty) and
          (label.map(l => d.getElementById(l.attr("for")).tagName) must beSome("textarea"))
      }
    }

    "deny a juror and an organizer of the contest" in {
      testDbApp { implicit app =>
        val f = fixture()
        deniedInCurrentContest(memberOf(Unique.email("jury"), f.ten -> "jury"), f.ten, "missing_role")
        deniedInCurrentContest(memberOf(Unique.email("org"), f.ten -> "organizer"), f.ten, "missing_role")
        ok
      }
    }

    "deny a juror of the current contest who admins another, without switching to it" in {
      testDbApp { implicit app =>
        val f = fixture()
        deniedInCurrentContest(memberOf(Unique.email("carl"), f.ten -> "jury", f.twenty -> "admin"), f.ten,
          "missing_role")
        ok
      }
    }

    "not save the greeting for a juror [A-17]" in {
      testDbApp { implicit app =>
        val f = fixture()
        val juror = memberOf(Unique.email("jury"), f.ten -> "jury")
        val result = route(app,
          FakeRequest(POST, "/admin/greeting")
            .withSession(Secured.UserName -> juror.email, Secured.CurrentContestId -> f.ten.toString)
            .withFormUrlEncodedBody("greetingtemplate" -> "Hacked", "use" -> "true")
            .withCSRFToken
        ).get
        status(result) mustEqual FORBIDDEN
        ContestJuryJdbc.findById(f.ten).flatMap(_.greeting.text) === None
      }
    }

    "deny a user in no contest, logging no target contest" in {
      testDbApp { implicit app =>
        val f = fixture()
        val nobody = memberOf(Unique.email("nobody"))
        pages.foreach { path =>
          val (result, log) = LogCapture.ids(accounts = nobody.id).lines("security.authz") {
            val result = get(path, nobody, None)
            status(result)
            result
          }
          status(result) aka path mustEqual FORBIDDEN
          lines(log, "targetContestId=unknown", "reason=not_member") aka path mustEqual 1
        }
        ok
      }
    }

    "send root without a current contest to pick one, as before" in {
      testDbApp { implicit app =>
        val f = fixture()
        val root = TestData.createAccount(User("root", Unique.email("root"), None, Set(User.ROOT_ROLE), Some("hash")))
        pages.foreach(path => status(get(path, root, None)) aka path mustEqual SEE_OTHER)
        status(get(s"/admin/rounds?contestId=${f.twenty}", root, None)) mustEqual OK
      }
    }

    "send a signed-out page to the login page, and a script a JSON 401" in {
      testDbApp { implicit app =>
        val f = fixture()
        pages.foreach { path =>
          val page = route(app, FakeRequest(GET, path)).get
          status(page) aka path mustEqual SEE_OTHER
          redirectLocation(page) aka path must beSome(startWith("/auth"))
          status(route(app, FakeRequest(GET, path).withHeaders("X-Requested-With" -> "XMLHttpRequest")).get) aka
            path mustEqual UNAUTHORIZED
        }
        ok
      }
    }
  }

  "an admin page naming a contest the user is not in" should {
    "be denied although the session's contest is one they admin" in {
      testDbApp { implicit app =>
        val f = fixture()
        val ann = f.ann
        pages.foreach { path =>
          val (result, log) = LogCapture.ids(accounts = ann.id).lines("security.authz") {
            val result = get(s"$path?contestId=${f.thirty}", ann, Some(f.ten))
            status(result)
            result
          }
          status(result) aka path mustEqual FORBIDDEN
          // not switched to the third: the session's contest stays the first (written back by the session filter)
          session(result).get(Secured.CurrentContestId) aka path must beNone.or(beSome(f.ten.toString))
          lines(log, s"currentContestId=${f.ten} targetContestId=${f.thirty}", "reason=not_member") aka path mustEqual 1
        }
        ok
      }
    }

    "show the named contest to its admin" in {
      testDbApp { implicit app =>
        val f = fixture()
        val bob = f.bob
        contentAsString(get(s"/admin/rounds?contestId=${f.twenty}", bob, Some(f.twenty))) must contain("Round of twenty")
      }
    }
  }
}
