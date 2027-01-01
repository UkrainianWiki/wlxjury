package controllers
package gallery.comments

import db.scalikejdbc._
import org.jsoup.Jsoup
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc.scalikejdbcSQLInterpolationImplicitDef
import testkit.LogCapture
import testkit.ScopedAppDbSpec
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury._

import scala.concurrent.Future

/** A comment on a file of a round, as its large view shows them: for those who may view
  * the round and the file in it, checked in the round's contest, without switching the
  * session's contest.
  */
class CommentAuthorizationSpec extends ScopedAppDbSpec {

  private case class Fixture(
      a: ContestJury,
      b: ContestJury,
      round: Round,
      image: Image,
      juror: User,
      member: User,
      both: User,
      jurorB: User,
      organizer: User,
      admin: User,
      root: User
  )

  /** Contest A's round with a file voted on by its juror and by `both`, a juror of A and B;
    * a member of A not in the round; B's juror; A's organizer and admin; and root.
    */
  private def fixture(): Fixture = {
    val a = TestData.insertContest("WLE", 2024, "Ukraine")
    val b = TestData.insertContest("WLM", 2024, "Poland")
    val round = TestData.insertRound(Round(None, 1, Some("A round"), contestId = a.getId, active = true))
    def user(name: String, role: String, contest: ContestJury) =
      TestData.createAccount(
        User(name, Unique.email(name.toLowerCase.replace(" ", "")), None, Set(role), contestId = contest.id))
    val juror = user("Juror", "jury", a)
    val member = user("Member", "jury", a)
    val both = user("Both", "jury", b)
    TestData.addMembership(both.getId, a.getId, "jury")
    val jurorB = user("Juror B", "jury", b)
    val organizer = user("Org", "organizer", a)
    val admin = user("Admin", "admin", a)
    val root =
      TestData.createAccount(User("Root", Unique.email("root"), roles = Set(User.ROOT_ROLE), password = Some("hash")))
    val pageId = Unique.pageIds(1).head
    val image = Image(pageId, s"File:Image$pageId.jpg", None, None, 640, 480, Some("12-345-1"))
    TestData.insertImages(Seq(image))
    TestData.addRoundUsers(round, Seq(juror, both).map(j => RoundUser(round.getId, j.getId, "jury", active = true)))
    TestData.insertVotes(Seq(juror, both).map(j => Vote(image, j, round)))
    Fixture(a, b, round, image, juror, member, both, jurorB, organizer, admin, root)
  }

  private def comment(app: Application, as: User, f: Fixture, sessionContest: Option[Long] = None,
      script: Boolean = false): Future[Result] = {
    val url = routes.ImageDiscussionController
      .addComment(f.image.pageId, "all", Some(f.round.getId), None).url
    route(app,
      FakeRequest(POST, url)
        .withSession(Seq(Secured.UserName -> as.email) ++ sessionContest.map(Secured.CurrentContestId -> _.toString): _*)
        .withHeaders((if (script) Seq("X-Requested-With" -> "XMLHttpRequest") else Nil): _*)
        .withFormUrlEncodedBody("id" -> "0", "text" -> s"by ${as.fullname}")
        .withCSRFToken)
      .get
  }

  private def stop(f: Fixture): Fixture = {
    TestData.setRoundActive(f.round.getId, active = false)
    f.copy(round = Round.findById(f.round.getId).get)
  }

  /** Whether `as` has a comment, in any round: read by the account, as another spec's comment may have no round,
    * which the mapper can't read (testing practices §2.1a).
    */
  private def commented(as: User): Boolean =
    sql"SELECT COUNT(*) FROM comment WHERE user_id = ${as.getId}".map(_.long(1)).single().exists(_ > 0)

  "a comment on a round's file [J-25]" should {

    "be added by a juror of the round" in {
      testDbApp { app =>
        val f = fixture()
        val result = comment(app, f.juror, f)
        status(result) === SEE_OTHER
        commented(f.juror) must beTrue
      }
    }

    "be refused to a juror of the contest who is not in the round" in {
      testDbApp { app =>
        val f = fixture()
        status(comment(app, f.member, f)) === FORBIDDEN
        commented(f.member) must beFalse
      }
    }

    "be added by a juror of the round whose session is in another of their contests, not switching it" in {
      testDbApp { app =>
        val f = fixture()
        val result = comment(app, f.both, f, sessionContest = f.b.id)
        status(result) === SEE_OTHER
        commented(f.both) must beTrue
        // not switched to the round's contest: the session's stays (the session filter may write it back)
        session(result).get(Secured.CurrentContestId) must beNone.or(beSome(f.b.getId.toString))
      }
    }

    "be refused to a juror of another contest" in {
      testDbApp { app =>
        val f = fixture()
        status(comment(app, f.jurorB, f)) === FORBIDDEN
        commented(f.jurorB) must beFalse
      }
    }

    "be refused on a stopped round to its staff, with the denial's page and reference, and as JSON" in {
      testDbApp { app =>
        val f = stop(fixture())
        f.round.active must beFalse
        forall(Seq(f.organizer, f.admin, f.root)) { viewer =>
          val page = comment(app, viewer, f)
          status(page) === FORBIDDEN
          val doc = Jsoup.parse(contentAsString(page))
          doc.text must contain("This round is stopped")
          doc.text must contain("Your comment was not saved")
          // no account to switch or admin to ask: the way back to the file
          doc.select(".alert-danger form").size === 0
          doc.selectFirst(".alert-danger a.btn-primary").attr("href") must
            startWith(s"/large/round/${f.round.getId}/user/${viewer.getId}/pageid/${f.image.pageId}")
          val (json, log) = LogCapture.ids(accounts = viewer.id).lines("security.authz") {
            val result = comment(app, viewer, f, script = true)
            status(result)
            result
          }
          status(json) === FORBIDDEN
          (contentAsJson(json) \ "error").as[String] === "forbidden"
          val reference = (contentAsJson(json) \ "reference").as[String]
          reference must not(beEmpty[String])
          // logged with the round, the reason and the reference the user sees
          log.count(line =>
            line.contains("round_stopped") && line.contains(reference) &&
              line.contains(s"round:${f.round.getId}")) === 1
          commented(viewer) must beFalse
        }
      }
    }

    "be refused on a stopped round to its juror: the round's state page, not a 403 (DG7)" in {
      testDbApp { app =>
        val f = stop(fixture())
        val refused = comment(app, f.juror, f)
        status(refused) === OK
        contentAsString(refused) must contain("data-reason=\"round_stopped\"")
        commented(f.juror) must beFalse
        // a juror of the contest who is not one of the round: a 403, not the round's state
        status(comment(app, f.member, f)) === FORBIDDEN
        commented(f.member) must beFalse
      }
    }

    "still be added on an open round, by its juror and staff alike" in {
      testDbApp { app =>
        val f = fixture()
        f.round.active must beTrue
        forall(Seq(f.juror, f.organizer)) { viewer =>
          status(comment(app, viewer, f)) === SEE_OTHER
          commented(viewer) must beTrue
        }
      }
    }

    "be added by the contest's organizer and admin, and root" in {
      testDbApp { app =>
        val f = fixture()
        forall(Seq(f.organizer, f.admin, f.root)) { viewer =>
          status(comment(app, viewer, f)) === SEE_OTHER
          commented(viewer) must beTrue
        }
      }
    }
  }

  "a comment on a file of a round in review" should {

    "be added by its staff on a file of the round only: refused on a file not in it, and to its juror" in {
      testDbApp { app =>
        val f = fixture()
        val review = TestData.insertRound(
          Round(None, 2, Some("In review"), contestId = f.a.getId, active = false, distributing = true))
        val outsideId = Unique.pageIds(1).head
        val outside = Image(outsideId, s"File:Image$outsideId.jpg", None, None, 640, 480, Some("12-345-2"))
        TestData.insertImages(Seq(outside))
        TestData.insertVotes(Seq(Vote(f.image, f.juror, review)))
        val inReview = f.copy(round = review)

        status(comment(app, f.admin, inReview.copy(image = outside))) === FORBIDDEN
        commented(f.admin) must beFalse
        status(comment(app, f.juror, inReview)) === FORBIDDEN
        commented(f.juror) must beFalse
        status(comment(app, f.admin, inReview)) === SEE_OTHER
        commented(f.admin) must beTrue
      }
    }
  }
}
