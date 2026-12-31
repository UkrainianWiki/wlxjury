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
import testkit.TestData.member
import testkit.TestData.{addToContestCategory, member}
import testkit.{AuthzCast, RoundFormSource, ScopedAppDbSpec, Unique}
import ua.org.wikimedia.wlx.jury.Image

import scala.concurrent.Future

/** The worst mark (✗, V92): offered with its help, off by default, on the jurors form of a round being set up; saved
  * on a rated round given out, on and off, in the Rating section of "Jurors and voting" (part 3 of
  * docs/plans/2026-12-04-jurors-and-voting.md: the round form of a round given out has no rating); kept by a client
  * without the checkbox; refused with its reason for a criteria round, unchanged (the save's wiring: a round that is
  * not rated, and the other cases of the rule, are `services.round.RatingEditSpec`'s); refused, unchanged, to a juror,
  * an organizer and another contest's admin. The round form's rejected-by checks, beside it.
  */
class RoundWorstMarkFormSpec extends ScopedAppDbSpec {

  /** The example's round, its contest's id, its cast and its file. */
  private final case class F(round: Round, contestId: Long, cast: AuthzCast, file: Image) {
    def admin: String = cast.email("admin")
  }

  private def setUp(rates: Rates = Round.ratesById(5)): F = {
    val Seq(contest, other) = newContests(2)
    val file = TestData.newFiles(1)(i => s"12-345-$i").head
    val cast = AuthzCast(contest.getId, other = other.getId, root = false, tag = Unique.tag())
    val juror = cast.create().juror
    val round = TestData.insertRound(Round(None, 1, Some("R"), contest.getId, rates = rates, active = true))
    TestData.addRoundUsers(round, Seq(RoundUser(round.getId, juror.getId, "jury", active = true)))
    TestData.insertVote(file.pageId, 0, juror.getId, round.getId)
    F(round, contest.getId, cast, file)
  }

  /** The form as the page posts it: `worst` the checkbox (None: unchecked), `shown` the hidden
    * field the page has with the checkbox.
    */
  private def form(round: Round, worst: Boolean, shown: Boolean = true, extra: Seq[(String, String)]) =
    Seq("id" -> round.getId.toString, "number" -> round.number.toString, "name" -> "R",
      "contest" -> round.contestId.toString, "roles" -> "jury", "distributeAfter" -> "true", "distribution" -> "0",
      "rates" -> round.rates.id.toString, "minMpx" -> "", "minSize" -> "", "mediaType" -> "all") ++
      User.findRoundJurors(round.getId).zipWithIndex.map { case (u, i) => s"jurors[$i]" -> u.getId.toString } ++
      Option.when(worst)("worstMark" -> "true").toSeq ++ Option.when(shown)("worstMarkShown" -> "true").toSeq ++ extra

  private def save(app: Application, contestId: Long, email: String, body: Seq[(String, String)]): Future[Result] =
    route(app,
      FakeRequest(POST, "/admin/rounds/save")
        .withSession(Secured.UserName -> email, Secured.CurrentContestId -> contestId.toString)
        .withFormUrlEncodedBody(RoundFormSource.withSource(body): _*)
        .withCSRFToken)
      .get

  /** The Rating section's fields as its page posts them: the rating as stored, `worst` the checkbox, `shown` the hidden
    * field the section has with it.
    */
  private def rating(round: Round, worst: Boolean, shown: Boolean = true, extra: Seq[(String, String)] = Nil) =
    RatingChoice.fields(round.rates.id).toSeq ++ Option.when(worst)("worstMark" -> "true").toSeq ++
      Option.when(shown)("worstMarkShown" -> "true").toSeq ++ extra

  /** The Rating section's save of a round given out. */
  private def saveRating(app: Application, contestId: Long, email: String, round: Round,
      body: Seq[(String, String)]): Future[Result] =
    route(app,
      FakeRequest(POST, s"/admin/rounds/${round.getId}/jurors/rating")
        .withSession(Secured.UserName -> email, Secured.CurrentContestId -> contestId.toString)
        .withFormUrlEncodedBody(body: _*)
        .withCSRFToken)
      .get

  private def page(app: Application, contestId: Long, email: String, path: String): Future[Result] =
    route(app,
      FakeRequest(GET, path)
        .withSession(Secured.UserName -> email, Secured.CurrentContestId -> contestId.toString)
        .withCSRFToken)
      .get

  private def stored(round: Round): Boolean = Round.findById(round.getId).get.worstMark

  "the worst mark" should {

    "be offered unchecked for a new round, with its help and the hidden field" in {
      testDbApp { app =>
        val f = setUp()
        addToContestCategory(f.contestId, Seq(f.file))
        val round = TestRoundServices.roundService()
          .submit(Round(None, 2, Some("New"), f.contestId, active = true), Nil, None, review = true).round
        val doc = Jsoup.parse(contentAsString(page(app, f.contestId, f.admin,
          s"/admin/rounds/${round.getId}/jurors")))
        val box = doc.getElementById("worstMark")
        (box must not(beNull)) and (box.hasAttr("checked") must beFalse) and
          (doc.select("#round-worst-mark input[type=hidden][name=worstMarkShown]").size === 1) and
          (doc.getElementById("round-worst-mark").text must contain("Worst mark")) and
          // words only: the ✗ glyph is in no font the page uses (the icon is bi-x-lg)
          (doc.getElementById("round-worst-mark").text must not(contain("✗")))
      }
    }

    "be saved on and off on a rated round, kept by a client without the checkbox, shown checked" in {
      testDbApp { app =>
        val f = setUp()
        val round = f.round
        (status(saveRating(app, f.contestId, f.admin, round, rating(round, worst = true))) === SEE_OTHER) and
          (stored(round) must beTrue) and
          (Jsoup.parse(contentAsString(page(app, f.contestId, f.admin,
            s"/admin/rounds/${round.getId}/jurors")))
            .getElementById("worstMark")
            .hasAttr("checked") must beTrue) and
          (status(
            saveRating(app, f.contestId, f.admin, round,
              rating(round, worst = false, shown = false))) === SEE_OTHER) and
          (stored(round) must beTrue) and
          (status(saveRating(app, f.contestId, f.admin, round, rating(round, worst = false))) === SEE_OTHER) and
          (stored(round) must beFalse)
      }
    }

    "be refused for a criteria round, posted with its criteria or by a client without the selects, unchanged" in {
      testDbApp { app =>
        val Seq(contest, _) = newContests(2)
        val contestId = contest.getId
        val admin = member(Unique.email("admin"), "admin", contestId).email
        val juror = member(Unique.email("juror"), "jury", contestId)
        val criteria = CriterionJdbc.all().take(2).map(_.id)
        val round = TestData.insertRound(Round(None, 1, Some("R"), contestId, rates = Round.ratesById(10), active = true,
          criterionIds = criteria))
        TestData.addRoundUsers(round, Seq(RoundUser(round.getId, juror.getId, "jury", active = true)))
        val withSelects = saveRating(app, contestId, admin, round,
          rating(round, worst = true,
            extra = Seq("criteriaShown" -> "true") ++ criteria.zipWithIndex.map { case (id, i) =>
              s"criteria[$i]" -> id.toString
            }))
        val withoutSelects = saveRating(app, contestId, admin, round, rating(round, worst = true))
        (criteria.size === 2) and (status(withSelects) === CONFLICT) and (status(withoutSelects) === CONFLICT) and
          (contentAsString(withoutSelects) must contain("only for a rated round without criteria")) and
          (stored(round) must beFalse)
      }
    }

    "refuse a new round's rejected-by without a previous round that may reject, \"only\" included, by its message" in {
      testDbApp { app =>
        val f = setUp()
        val (rated, contestId) = (f.round, f.contestId)
        val criteriaRound = TestData.insertRound(Round(None, 2, Some("C"), contestId, rates = Round.ratesById(10),
          criterionIds = CriterionJdbc.all().take(2).map(_.id)))
        val juror = User.findRoundJurors(rated.getId).head
        TestData.rateVote(f.file.pageId, juror.getId, rated.getId, -1) // the file's ✗, which "only" keeps
        def newRound(previous: Seq[Round], mode: String) =
          Seq("number" -> "3", "name" -> "Next", "contest" -> contestId.toString, "roles" -> "jury",
            "distributeAfter" -> "true", "distribution" -> "0", "rates" -> "5", "minMpx" -> "", "minSize" -> "",
            "mediaType" -> "all",
            "jurors[0]" -> juror.getId.toString, "rejectedMode" -> mode, "rejectedBy" -> "1") ++
            previous.zipWithIndex.map { case (r, i) => s"previousRound[$i]" -> r.getId.toString }
        // counted before the saves are sent: a route's result is a Future
        val before = Round.findByContest(contestId).size
        val fromCriteria = save(app, contestId, f.admin, newRound(Seq(criteriaRound), "only"))
        val fromNone = save(app, contestId, f.admin, newRound(Nil, "exclude"))
        (status(fromCriteria) === BAD_REQUEST) and
          (contentAsString(fromCriteria) must contain("needs a previous round with rejections")) and
          (status(fromNone) === BAD_REQUEST) and (Round.findByContest(contestId).size === before) and
          // a rated round without criteria may reject (its ✗): taken
          (status(save(app, contestId, f.admin, newRound(Seq(rated), "only"))) === SEE_OTHER)
      }
    }

    "ignore an unknown rejected-by mode posted with Name and track of a round given out, a field of Which files (task B5: a section's POST changes its own fields; the preview and a round being set up refuse it, V93)" in {
      testDbApp { app =>
        val f = setUp()
        val round = f.round
        (status(save(app, f.contestId, f.admin,
          form(round, worst = false,
            extra = Seq("rejectedBy" -> "1", "rejectedMode" -> "everything")))) === SEE_OTHER) and
          (roundDao.findById(round.getId).flatMap(_.prevRejectedBy) must beNone)
      }
    }

    "refuse a juror, an organizer and another contest's admin, the option unchanged" in {
      testDbApp { app =>
        val f = setUp()
        val round = f.round
        (Seq("juror", "organizer", "other-admin").map(f.cast.email).map(email =>
          status(saveRating(app, f.contestId, email, round, rating(round, worst = true)))) === Seq(FORBIDDEN, FORBIDDEN,
          FORBIDDEN)) and
          (stored(round) must beFalse)
      }
    }
  }
}
