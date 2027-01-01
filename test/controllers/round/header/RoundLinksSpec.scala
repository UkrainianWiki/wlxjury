package controllers
package round.header

import db.scalikejdbc._
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import testkit.TestData
import testkit.TestData.member
import testkit.{RoundFormSource, ScopedAppDbSpec, Unique}
import ua.org.wikimedia.wlx.jury.ContestJury

import scala.concurrent.Future

/** A round's edges on its own pages (round statistics, review, Edit round; [[services.RoundLineage.links]]):
  * "Created from" (its previous rounds) and "Rounds created from it", linked, cancelled creations left out;
  * nothing for a round with neither; its admins and organizers see them (Edit round is the admins'), a
  * juror gets no organiser page.
  */
class RoundLinksSpec extends ScopedAppDbSpec {

  /** The contest, its rounds and its accounts by name ("admin", "organizer", "juror"). */
  private final case class Fx(contest: ContestJury, rounds: Seq[Round], users: Map[String, User]) {
    def contestId: Long = contest.getId
    def email(name: String): String = users(name).email
  }

  /** Rounds 1 "First" → 2 "Second" → 3 "Third" (and 4, cancelled, from 2), 5 with no edge; its admin,
    * organizer and a juror of round 2.
    */
  private def setUp(): Fx = {
    val contest = newContest()
    val contestId = contest.getId
    val users = Map("admin" -> member(Unique.email("admin"), "admin", contestId),
      "organizer" -> member(Unique.email("organizer"), "organizer", contestId),
      "juror" -> member(Unique.email("juror"), "jury", contestId))
    val first = TestData.insertRound(Round(None, 1, Some("First"), contestId, distribution = 0))
    val second =
      TestData.insertRound(
        Round(None, 2, Some("Second"), contestId, distribution = 0, previous = Some(first.getId.toString)))
    val third =
      TestData.insertRound(
        Round(None, 3, Some("Third"), contestId, distribution = 0, previous = Some(second.getId.toString)))
    val cancelled =
      TestData.insertRound(
        Round(None, 4, Some("Gone"), contestId, distribution = 0, previous = Some(second.getId.toString)))
    sql"UPDATE round SET status = ${Round.Status.Cancelled}, distributing = 1 WHERE id = ${cancelled.getId}".update()
    val lone = TestData.insertRound(Round(None, 5, None, contestId, distribution = 0))
    TestData.addRoundUsers(second, Seq(RoundUser(second.getId, users("juror").getId, "jury", active = true)))
    Fx(contest, Seq(first, second, third, cancelled, lone), users)
  }

  private def get(app: Application, email: String, path: String)(implicit fx: Fx): Future[Result] =
    getIn(app, email, path, fx.contestId)

  private def getIn(app: Application, email: String, path: String, contest: Long): Future[Result] =
    route(app,
      FakeRequest(GET, path)
        .withSession(Secured.UserName -> email, Secured.CurrentContestId -> contest.toString).withCSRFToken)
      .get

  private def post(app: Application, email: String, path: String, body: (String, String)*)(implicit
      fx: Fx): Future[Result] =
    route(app,
      FakeRequest(POST, path).withFormUrlEncodedBody(RoundFormSource.withSource(body): _*)
        .withSession(Secured.UserName -> email, Secured.CurrentContestId -> fx.contestId.toString).withCSRFToken)
      .get

  private def link(r: Round, label: String) =
    s"""<a href="/roundstat/${r.getId}" data-round="${r.getId}">$label</a>"""

  private def stat(r: Round) = s"/roundstat/${r.getId}"
  private def review(r: Round) = s"/admin/rounds/${r.getId}/files"
  private def edit(r: Round) = s"/admin/rounds/${r.getId}/rules"

  /** The links block of a page: from its start to its end. */
  private def block(body: String): String = {
    val start = body.indexOf("id=\"round-links\"")
    if (start < 0) "" else body.substring(start, body.indexOf("</ul>", start))
  }

  "a round's own pages" should {

    "link the rounds it was created from and those created from it, leaving out a cancelled one" in {
      testDbApp { app =>
        implicit val fx: Fx = setUp()
        val Seq(first, second, third, cancelled, _) = fx.rounds
        Seq((fx.email("admin"), Seq(stat(second), review(second), edit(second))),
          (fx.email("organizer"), Seq(stat(second), review(second)))).flatMap { case (email, pages) =>
          pages.map { p =>
            val result = get(app, email, p)
            val links = block(contentAsString(result))
            (status(result) aka s"$email $p" must_== OK) and
              (links aka s"$email $p" must contain("id=\"round-links-from\"")) and
              (links must contain("Created from: " + link(first, "Round “First”"))) and
              (links must contain("Rounds created from it: " + link(third, "Round “Third”"))) and
              (links aka s"$email $p: the cancelled creation" must not(contain(s"data-round=\"${cancelled.getId}\"")))
          }
        }.reduce(_ and _)
      }
    }

    "show only the direction a round has, and nothing for a round with no edge" in {
      testDbApp { app =>
        implicit val fx: Fx = setUp()
        val Seq(first, second, third, _, lone) = fx.rounds
        val firstLinks = block(contentAsString(get(app, fx.email("admin"), stat(first))))
        val thirdLinks = block(contentAsString(get(app, fx.email("admin"), stat(third))))
        // round 2's only next round is its cancelled one: round 3 has none
        (firstLinks must not(contain("round-links-from"))) and
          (firstLinks must contain(link(second, "Round “Second”"))) and
          (thirdLinks must contain(link(second, "Round “Second”"))) and
          (thirdLinks must not(contain("round-links-next"))) and
          Seq(stat(lone), review(lone), edit(lone)).map { p =>
            contentAsString(get(app, fx.email("admin"), p)) aka p must not(contain("id=\"round-links\""))
          }.reduce(_ and _)
      }
    }

    "carry the Rounds page's filter on Statistics' links, as Matching files' and File rules' do (flow finding F1, stat)" in {
      testDbApp { app =>
        implicit val fx: Fx = setUp()
        val Seq(first, second, third, _, _) = fx.rounds
        Seq(fx.email("admin"), fx.email("organizer")).map { email =>
          val links = block(contentAsString(get(app, email, stat(second) + "?status=active")))
          (links aka email must contain(
            s"""<a href="/roundstat/${first.getId}?status=active" data-round="${first.getId}">""")) and
            (links aka email must contain(
              s"""<a href="/roundstat/${third.getId}?status=active" data-round="${third.getId}">"""))
        }.reduce(_ and _)
      }
    }

    "show a juror none of them: no organiser page, and their gallery as before" in {
      testDbApp { app =>
        implicit val fx: Fx = setUp()
        val Seq(_, second, _, _, _) = fx.rounds
        val users = fx.users
        val statPage = get(app, fx.email("juror"), stat(second))
        val reviewPage = get(app, fx.email("juror"), review(second))
        val gallery =
          get(app, fx.email("juror"), s"/gallery/round/${second.getId}/user/${users("juror").getId}/page/1")
        (status(statPage) === FORBIDDEN) and (contentAsString(statPage) must not(contain("round-links"))) and
          (status(reviewPage) === FORBIDDEN) and (contentAsString(reviewPage) must not(contain("round-links"))) and
          (contentAsString(gallery) must not(contain("round-links")))
      }
    }

    "be refused to another contest's organizer and admin, with no links; File rules to the round's organizer Round info's content (design D, step 5)" in {
      testDbApp { app =>
        implicit val fx: Fx = setUp()
        val Seq(_, second, _, _, _) = fx.rounds
        val other = newContest().getId
        val otherOrg = member(Unique.email("other-org"), "organizer", contestId = other).email
        val otherAdmin = member(Unique.email("other-admin"), "admin", contestId = other).email
        val refused = Seq(
          (otherOrg, stat(second)), (otherOrg, review(second)),
          (otherAdmin, stat(second)), (otherAdmin, review(second)),
          (otherAdmin, edit(second)))
        refused.map { case (email, p) =>
          val result = getIn(app, email, p, contest = other)
          (status(result) aka s"$email $p" must_== FORBIDDEN) and
            (contentAsString(result) aka s"$email $p" must not(contain("round-links")))
        }.reduce(_ and _)
      }
    }

    "never list a previous round of another contest" in {
      testDbApp { app =>
        implicit val fx: Fx = setUp()
        val elsewhere = TestData.insertRound(Round(None, 1, Some("Elsewhere"), newContest().getId, distribution = 0))
        val local = TestData.insertRound(
          Round(None, 6, Some("Local"), fx.contestId, distribution = 0, previous = Some(elsewhere.getId.toString)))
        Seq(stat(local), review(local), edit(local)).map { p =>
          contentAsString(get(app, fx.email("admin"), p)) aka p must not(contain(s"data-round=\"${elsewhere.getId}\""))
        }.reduce(_ and _)
      }
    }

    "show the links on Edit round shown again with an error, as on its page; none for a new round" in {
      testDbApp { app =>
        implicit val fx: Fx = setUp()
        val Seq(first, second, third, _, _) = fx.rounds
        // Name and track's own form of the round given out (task B5) with a track label over its length: it comes back
        // with its errors
        val edited = post(app, fx.email("admin"), "/admin/rounds/save", "id" -> second.getId.toString,
          "contest" -> fx.contestId.toString,
          "section" -> "name", "name" -> "Second", "trackLabel" -> "x" * 300, "trackShown" -> "true")
        val created = post(app, fx.email("admin"), "/admin/rounds/save", "id" -> "", "contest" -> fx.contestId.toString)
        val links = block(contentAsString(edited))
        (status(edited) === BAD_REQUEST) and (links must contain(link(first, "Round “First”"))) and
          (links must contain(link(third, "Round “Third”"))) and
          (block(contentAsString(get(app, fx.email("admin"), edit(second)))) === links) and
          (status(created) === BAD_REQUEST) and (contentAsString(created) must not(contain("id=\"round-links\"")))
      }
    }

    "show a cancelled round's own pages where it came from, and nothing created from it" in {
      testDbApp { app =>
        implicit val fx: Fx = setUp()
        val Seq(_, second, _, cancelled, _) = fx.rounds
        Seq(stat(cancelled), review(cancelled)).map { p =>
          val result = get(app, fx.email("admin"), p)
          val links = block(contentAsString(result))
          (status(result) aka p must_== OK) and (links aka p must contain(
            "Created from: " + link(second, "Round “Second”"))) and
            (links aka p must not(contain("round-links-next")))
        }.reduce(_ and _)
      }
    }
  }
}
