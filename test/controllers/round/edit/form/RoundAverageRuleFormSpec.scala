package controllers
package round.edit.form

import db.scalikejdbc._
import org.jsoup.Jsoup
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import services.TestRoundServices
import testkit.TestData
import testkit.TestData.addToContestCategory
import testkit.{AuthzCast, ScopedAppDbSpec, Unique}
import ua.org.wikimedia.wlx.jury.{AverageRule, Image}

import scala.concurrent.Future

/** The score option (V90, [[AverageRule]]): offered to the contest's admins with its three rules and their help, in
  * every language, on the jurors form of a round being set up and in the Rating section of "Jurors and voting" once it
  * is given out (part 3 of docs/plans/2026-12-04-jurors-and-voting.md: the round form of a round given out has no
  * rating); saved there at any time, open or stopped; kept by a client without the select; refused, unchanged, to
  * others and to an unknown value; shown on the round's statistics page.
  */
class RoundAverageRuleFormSpec extends ScopedAppDbSpec {

  /** The example's round, its contest's id, its cast and its file. */
  private final case class F(round: Round, contestId: Long, cast: AuthzCast, file: Image) {
    def admin: String = cast.email("admin")
  }

  private def setUp(): F = {
    val Seq(contest, other) = newContests(2)
    val file = TestData.newFiles(1)(i => s"12-345-$i").head
    val cast = AuthzCast(contest.getId, other = other.getId, root = false, tag = Unique.tag())
    val juror = cast.create().juror
    val round =
      TestData.insertRound(Round(None, 1, Some("R"), contest.getId, rates = Round.ratesById(5), active = true))
    TestData.addRoundUsers(round, Seq(RoundUser(round.getId, juror.getId, "jury", active = true)))
    TestData.insertVote(file.pageId, 0, juror.getId, round.getId)
    F(round, contest.getId, cast, file)
  }

  /** The Rating section's fields: its rating as stored, and the rule if posted. */
  private def form(round: Round, rule: Option[String]): Seq[(String, String)] =
    Seq("voteType" -> "rated", "maxRate" -> "5") ++ rule.map("averageRule" -> _).toSeq

  /** The Rating section's save of the example's round (it is given out). */
  private def save(app: Application, f: F, email: String, body: Seq[(String, String)]): Future[Result] =
    route(app,
      FakeRequest(POST, s"/admin/rounds/${f.round.getId}/jurors/rating")
        .withSession(Secured.UserName -> email, Secured.CurrentContestId -> f.contestId.toString)
        .withFormUrlEncodedBody(body: _*)
        .withCSRFToken)
      .get

  private def page(app: Application, f: F, email: String, path: String, lang: String = "en"): Future[Result] =
    route(app,
      FakeRequest(GET, path)
        .withSession(Secured.UserName -> email, Secured.CurrentContestId -> f.contestId.toString)
        .withHeaders(ACCEPT_LANGUAGE -> lang)
        .withCSRFToken)
      .get

  private def rule(round: Round): AverageRule = Round.findById(round.getId).get.averageRule

  "the score option" should {

    "be offered to an admin with the three rules, rated chosen for a new round, in every language" in {
      testDbApp { app =>
        val f = setUp()
        val round = f.round
        addToContestCategory(f.contestId, Seq(f.file))
        val created = TestRoundServices.roundService()
          .submit(Round(None, 2, Some("New"), f.contestId, active = true), Nil, None, review = true).round
        val html = contentAsString(page(app, f, f.admin, s"/admin/rounds/${created.getId}/jurors"))
        val doc = Jsoup.parse(html)
        val select = doc.getElementById("averageRule")
        (select must not(beNull)) and
          (select.select("option").eachAttr("value").toArray.toSeq === Seq("rated", "assigned", "sum")) and
          (select.select("option[selected]").attr("value") === "rated") and
          (html must contain("Total of the rates (a file a juror skipped adds nothing)")) and
          forall(Seq("uk" -> "Сума оцінок", "ru" -> "Сумма оценок", "fr" -> "Total des notes")) { case (lang, text) =>
            contentAsString(page(app, f, f.admin, s"/admin/rounds/${round.getId}/jurors", lang)) must contain(
              text)
          }
      }
    }

    "save the rule on an open round, and on a stopped one, keeping it for a client without the select" in {
      testDbApp { app =>
        val f = setUp()
        val round = f.round
        (status(save(app, f, f.admin, form(round, Some("sum")))) === SEE_OTHER) and
          (rule(round) === AverageRule.Sum) and {
            TestData.setRoundActive(round.getId, active = false)
            (status(save(app, f, f.admin, form(round, Some("assigned")))) === SEE_OTHER) and
              (rule(round) === AverageRule.Assigned)
          } and
          (status(save(app, f, f.admin, form(round, None))) === SEE_OTHER) and
          (rule(round) === AverageRule.Assigned) and
          // the Rating section shows the stored rule
          (Jsoup.parse(contentAsString(page(app, f, f.admin,
            s"/admin/rounds/${round.getId}/jurors")))
            .select("#averageRule option[selected]")
            .attr("value") === "assigned")
      }
    }

    "refuse an unknown value, and a juror, an organizer and another contest's admin, the rule unchanged" in {
      testDbApp { app =>
        val f = setUp()
        val round = f.round
        (status(save(app, f, f.admin, form(round, Some("active")))) === BAD_REQUEST) and
          (Seq("juror", "organizer", "other-admin").map(f.cast.email).map(email =>
            status(save(app, f, email, form(round, Some("sum"))))) === Seq(FORBIDDEN, FORBIDDEN, FORBIDDEN)) and
          (rule(round) === AverageRule.Rated)
      }
    }

    "be shown on the round's statistics" in {
      testDbApp { app =>
        val f = setUp()
        val round = f.round
        TestData.updateRound(round.getId, round.copy(averageRule = AverageRule.Sum))
        contentAsString(page(app, f, f.admin, s"/roundstat/${round.getId}")) must
          contain("File score: Total of the rates")
      }
    }
  }
}
