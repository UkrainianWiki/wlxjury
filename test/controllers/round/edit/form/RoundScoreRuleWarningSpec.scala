package controllers
package round.edit.form

import db.scalikejdbc._
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.Application
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import testkit.TestData
import testkit.TestData.member
import testkit.{ScopedAppDbSpec, Unique}
import ua.org.wikimedia.wlx.jury.{AverageRule, Image}

/** The warning beside the score rule ([[RoundController.ScoreRuleWarning]]), in the Rating section of "Jurors and
  * voting" for a round given out (part 3 of docs/plans/2026-12-04-jurors-and-voting.md; before it the round form's): in
  * the page, without scripts, for a rated round with a vote of stars, described by the select;
  * naming the later rounds that took a top-N or a minimum score from it, in the singular or the
  * plural; not on a new round's form, nor on a round whose votes are all unrated or worst marks
  * (every file scores 0 under every rule), nor on a yes/no round. The texts are checked by short
  * fragments and the ids, so a rewording of the messages doesn't break them.
  */
class RoundScoreRuleWarningSpec extends ScopedAppDbSpec {

  /** The example's round, its contest's id, its admin's email, its juror and its file. */
  private final case class F(round: Round, contestId: Long, admin: String, juror: User, file: Image)

  /** A round of the contest with one juror and one vote of `rate` on its file. */
  private def setUp(rate: Int, rates: Int = 5, rule: AverageRule = AverageRule.Rated): F = {
    val contestId = newContest().getId
    val file = TestData.newFiles(1)(i => s"12-345-$i").head
    val juror = member(Unique.email("juror"), "jury", contestId)
    val admin = member(Unique.email("admin"), "admin", contestId)
    val round = TestData.insertRound(Round(None, 1, Some("R"), contestId, rates = Round.ratesById(rates), active = true,
      averageRule = rule))
    TestData.addRoundUsers(round, Seq(RoundUser(round.getId, juror.getId, "jury", active = true)))
    TestData.insertVote(file.pageId, rate, juror.getId, round.getId)
    F(round, contestId, admin.email, juror, file)
  }

  private def page(app: Application, f: F, path: String): Document =
    Jsoup.parse(contentAsString(route(app,
      FakeRequest(GET, path)
        .withSession(Secured.UserName -> f.admin, Secured.CurrentContestId -> f.contestId.toString)
        .withCSRFToken)
      .get))

  /** Where a given-out round's score rule is changed: "Jurors and voting". */
  private def editPage(app: Application, f: F, round: Round): Document =
    page(app, f, s"/admin/rounds/${round.getId}/jurors")

  "the score rule's warning" should {

    "be in the page for a rated round with a rated vote, described by the select, with the saved rule" in {
      testDbApp { app =>
        val f = setUp(rate = 4, rule = AverageRule.Assigned)
        val doc = editPage(app, f, f.round)
        val warning = doc.getElementById("averageRule_warning")
        (warning must not(beNull)) and
          (warning.text must startWith("Saving a different score rule")) and
          (warning.text must contain("background")) and
          (doc.getElementById("averageRule").attr("aria-describedby").split(" ").toSeq must
            contain("averageRule_help", "averageRule_warning")) and
          (doc.getElementById("averageRule_warning_row").attr("data-stored-rule") === "assigned") and
          // shown without scripts: no hidden attribute, no class hiding it
          (doc.getElementById("averageRule_warning_row").hasAttr("hidden") must beFalse) and
          (doc.getElementById("averageRule_warning_later") must beNull)
      }
    }

    "name the later rounds that took their top-N or minimum score from it" in {
      testDbApp { app =>
        val f = setUp(rate = 4)
        val (round, contestId) = (f.round, f.contestId)
        val prev = Some(round.getId.toString)
        TestData.insertRound(Round(None, 2, Some("Top"), contestId, rates = Round.ratesById(5), previous = prev,
          topImages = Some(10)))
        TestData.insertRound(Round(None, 3, None, contestId, rates = Round.ratesById(5), previous = prev,
          prevMinAvgRate = Some(BigDecimal(3))))
        // from it, but with neither: not named
        TestData.insertRound(Round(None, 4, Some("All"), contestId, rates = Round.ratesById(5), previous = prev))
        val later = editPage(app, f, round).getElementById("averageRule_warning_later")
        (later must not(beNull)) and
          (later.text must startWith(
            "These rounds took their files by the scores of this round: Round “Top”, Round 3. ")) and
          (later.text must contain("the new rule"))
      }
    }

    "name a single later round in the singular" in {
      testDbApp { app =>
        val f = setUp(rate = 4)
        val round = f.round
        TestData.insertRound(
          Round(None, 2, None, f.contestId, rates = Round.ratesById(5), previous = Some(round.getId.toString),
            prevMinAvgRate = Some(BigDecimal(3))))
        editPage(app, f, round).getElementById("averageRule_warning_later").text must startWith("Round 2 took its files")
      }
    }

    "not be on a new round's form, a round whose votes are unrated or worst marks, or a yes/no round" in {
      testDbApp { app =>
        val f = setUp(rate = 0)
        val (unrated, contestId) = (f.round, f.contestId)
        val worstOnly =
          TestData.insertRound(Round(None, 3, Some("W"), contestId, rates = Round.ratesById(5), active = true,
            worstMark = true))
        TestData.insertVote(f.file.pageId, -1, f.juror.getId, worstOnly.getId)
        val newForm = page(app, f, s"/admin/rounds/new?contestId=$contestId")
        val binary = TestData.insertRound(Round(None, 2, Some("B"), contestId, rates = Round.binaryRound, active = true))
        TestData.insertVote(f.file.pageId, 1, f.juror.getId, binary.getId)
        val absent = (doc: Document) =>
          (doc.getElementById("averageRule") must not(beNull)) and
            (doc.getElementById("averageRule_warning_row") must beNull) and
            (doc.getElementById("averageRule").attr("aria-describedby").split(" ").toSeq must
              not(contain(beEqualTo("averageRule_warning"))))
        (newForm.select("select#averageRule, #averageRule_warning_row").size === 0) and
          absent(editPage(app, f, unrated)) and absent(editPage(app, f, worstOnly)) and
          // a yes/no round has no score rule
          (editPage(app, f, binary).select("#averageRule, #averageRule_warning_row").size === 0)
      }
    }
  }
}
