package controllers
package round.edit

import controllers.SettingLock.Editable
import db.scalikejdbc.RoundUser
import db.scalikejdbc.{Round, TestDb, User}
import org.jsoup.Jsoup
import org.scalawiki.dto.Page
import play.api.Application
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import services.RoundService
import services.imports.{FakeCommonsSource, FakeFile}
import testkit.ScopedAppDbSpec
import testkit.SharedWikimedia.Fakes
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury.Image

/** [[RoundEditState.load]] on the database: the facts it reads and the locks they give, and the rating type's rules
  * (RoundEditState.rates: the form's, also under the save's lock since I2, and the jurors form's), so that a change of
  * them is deliberate. The examples without the Play app are in [[RoundEditStateLoadDbSpec]].
  */
class RoundEditStateLoadSpec extends ScopedAppDbSpec {

  "\"Leave out conflicts of interest\" for an admin who judges the round (the maintainer, 2026-12-10)" should {

    "be on the form while the round is open, on File rules as it renders it, as for another admin and once the round is stopped" in {
      testDbApp { implicit app =>
        val contest = TestData.insertContest("Wiki Loves Earth", 2026, "Nepal")
        val c = contest.getId
        def admin(
            email: String) = TestData.createAccount(User(email, email, None, Set(User.ADMIN_ROLE), Some("hash"), Some(c)))
        val judge = admin(Unique.email("judge"))
        val other = admin(Unique.email("admin"))
        val round = TestData.insertRound(Round(None, 1, Some("R"), c, active = true, status = Some(Round.Status.Active)))
        TestData.addRoundUsers(round, Seq(RoundUser(round.getId, judge.getId, "jury", active = true)))
        def state(u: User) = {
          val stored = Round.findById(round.getId).get
          RoundEditState.load(stored, Round.findByContest(c), criteriaEnabled = true,
            sourceNote = RoundSourcePreviewController.editsSource(Secured.withSeries(u, Some(c.toString)), stored))
        }
        def box(u: User) = Jsoup.parse(contentAsString(route(app,
          FakeRequest(GET, s"/admin/rounds/${round.getId}/rules")
            .withSession(Secured.UserName -> u.email, Secured.CurrentContestId -> c.toString).withCSRFToken)
          .get))
        val open = (state(judge).excludeCoi, state(other).excludeCoi)
        val openBox = box(judge)
        val otherBox = box(other)
        TestData.setRoundActive(round.getId, active = false)
        val stopped = state(judge).excludeCoi
        val stoppedBox = box(judge)
        (open === ((Editable, Editable))) and (stopped === Editable) and
          // was locked for the judge with round.own.votes.changes (part 3 of docs/plans/2026-12-06-disqualify-open-round.md)
          (openBox.select("input[name=excludeCoi][type=checkbox]").size === 1) and
          (openBox.select("input[name=excludeCoi][type=checkbox]").hasAttr("disabled") must beFalse) and
          (otherBox.select("input[name=excludeCoi][type=checkbox]").size === 1) and
          (otherBox.select("input[name=excludeCoi][type=checkbox]").hasAttr("disabled") must beFalse) and
          (stoppedBox.select("input[name=excludeCoi][type=checkbox]").hasAttr("disabled") must beFalse)
      }
    }
  }

  "the rating type of a list round whose creation's fill failed (the form's rule, also under the save's lock; I2)" should {

    "be editable on the round form, taken by its re-apply and by a save without `reapply`, not offered by the jurors form" in {
      val oneId = Unique.pageIds(1).head
      val one = s"File:One $oneId.jpg"
      val commons = new FlakyCommons(Seq(FakeFile(Image(oneId, one, None, None, 1000, 800))))
      testDbAppFaking(Fakes.commons(commons)) { implicit app =>
        val contest = TestData.insertContest("Wiki Loves Earth", 2026, "Nepal")
        TestDb.setSource(contest.getId, Some("Category:Contest"))
        val admin =
          TestData.createAccount(User("Admin", Unique.email("admin"), None, Set("admin"), contestId = contest.id))
        commons.down = true
        status(postAs(app, admin, listFields(contest.getId, one))) must_== SEE_OTHER
        commons.down = false
        val round = Round.findByContest(contest.getId).head
        val failedCreation = RoundService.failedListCreation(round)
        val state = RoundEditState.load(round, Round.findByContest(contest.getId), criteriaEnabled = true,
          sourceNote = RoundSourcePreviewController.editsSource(admin, round))
        val rates = state.rates
        val form = Jsoup.parse(contentAsString(getAs(app, admin, s"/admin/rounds/${round.getId}/rules")))
        val jurors = getAs(app, admin, s"/admin/rounds/${round.getId}/jurors")
        val jurorsStatus = status(jurors)
        val jurorsPage = Jsoup.parse(contentAsString(jurors))
        // not in review: no form there, so no rating type, the creation's state said instead
        val jurorsRates = jurorsPage.select("select#voteType, input#maxRate").size
        val jurorsSaid = jurorsPage.select("#round-jurors-state, #round-jurors-not-in-review").size
        // the form posted without its `reapply` field (saveEdit): taken under the round's lock by the same rule as the
        // form's (RoundService.ratingChangeRefusal), no longer refused there by a rule of its own
        val plain = postAs(app, admin, editFields(round, one, "5"))
        val plainStatus = status(plain)
        val plainText = Jsoup.parse(contentAsString(plain)).text
        val ratesAfterPlain = Round.findById(round.getId).get.rates.id
        val stillSetUp = RoundService.failedListCreation(Round.findById(round.getId).get)
        // the form's own save, a re-apply: taken
        val reapplied = status(postAs(app, admin, editFields(round, one, "1") :+ ("reapply" -> "true")))
        // any of the rating's refusals (round.rates.locked with its reason)
        val refusedText = "The vote type and the highest rate can’t change"
        (failedCreation must beTrue) and (state.reapply must beTrue) and
          (rates must_== Editable) and
          (form.select("select#voteType[disabled], input#maxRate[readonly]").size === 0) and
          (form.select("input[name=reapply]").size === 1) and
          (jurorsStatus === OK) and (jurorsRates === 0) and (jurorsSaid === 1) and
          (plainStatus === SEE_OTHER) and (plainText must not(contain(refusedText))) and (ratesAfterPlain === 5) and
          (stillSetUp must beTrue) and
          (reapplied === SEE_OTHER) and (Round.findById(round.getId).get.rates.id === 1)
      }
    }
  }

  /** Commons that fails its lookups while `down`. */
  private class FlakyCommons(files: Seq[FakeFile]) extends FakeCommonsSource(files) {
    @volatile var down = false
    override def filesByTitles(titles: Seq[String], info: Boolean, text: Boolean): Seq[Page] =
      if (down) throw new RuntimeException("Commons is down") else super.filesByTitles(titles, info, text)
  }

  private def listFields(contestId: Long, list: String): Seq[(String, String)] =
    Seq("number" -> "0", "name" -> "Final", "contest" -> contestId.toString, "roles" -> "jury", "rates" -> "1",
      "minMpx" -> "No", "minSize" -> "No", "mediaType" -> "all", "sourceMode" -> "list",
      "sourceControlsShown" -> "true", "sourceFileList" -> list)

  /** The round's form posted with its list `list` and the rating type `rates`, without `reapply`. */
  private def editFields(round: Round, list: String, rates: String): Seq[(String, String)] =
    listFields(round.contestId, list).filterNot(f => f._1 == "number" || f._1 == "rates") ++
      Seq("id" -> round.getId.toString, "number" -> round.number.toString, "rates" -> rates)

  private def getAs(app: Application, user: User, path: String) =
    route(app, FakeRequest(GET, path).withSession(Secured.UserName -> user.email)).get

  private def postAs(app: Application, user: User, fields: Seq[(String, String)]) =
    route(app,
      FakeRequest(POST, "/admin/rounds/save").withFormUrlEncodedBody(fields: _*)
        .withSession(Secured.UserName -> user.email).withCSRFToken)
      .get
}
