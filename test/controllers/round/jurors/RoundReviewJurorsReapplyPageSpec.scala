package controllers
package round.jurors

import db.scalikejdbc._
import org.intracer.wmua.{ContestJury, Image}
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import services.TestRoundServices
import testkit.CsrfTestApp.{token, withCsrfApp}
import testkit.SignIn._
import testkit.TestData.member
import testkit.{AppDbSpec, AuthzCast, RoundFormSource}

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** A round held in review without jurors (P3) and its filters re-applied (P3-5), through the pages:
  * the round form creates one (an older page's "Distribute as soon as the images are ready" ignored);
  * the jurors form picks the jurors
  * (its admins only, D20), refused with none; the round form of a round in review offers "Re-apply
  * filters" to its admins, whose POST re-applies them and the review page shows the result; an
  * organizer, a juror and another contest's admin are refused, and the CSRF token is needed.
  */
class RoundReviewJurorsReapplyPageSpec extends AppDbSpec {

  private val contestId = 10L

  private val cast = AuthzCast(contestId, other = 20, jurors = Seq("juror1", "juror2"), root = false)

  /** Contest 10: files 1-4 small (0.8 Mpx), 5-8 large (6 Mpx) in its category, two jurors, an
    * organizer and an admin, and a round in review with no juror; contest 20 with its own admin.
    */
  private def setUp(): (Round, Seq[User]) = {
    createContests(contestId, 20)
    val contest: ContestJury = contestDao.findById(contestId).get
    val imgs = (1L to 8L).map(i =>
      if (i <= 4) Image(i, s"File:Image$i.jpg", None, None, 1000, 800, Some(s"12-345-$i"))
      else Image(i, s"File:Image$i.jpg", None, None, 3000, 2000, Some(s"12-345-$i")))
    imageDao.batchInsert(imgs)
    CategoryLinkJdbc.addToCategory(contest.categoryId.get, imgs)
    val jurors = cast.create().jurors
    val round = TestRoundServices.roundService()
      .submit(Round(None, 0, Some("R"), contestId, active = true), Nil, None, review = true).round
    (roundDao.findById(round.getId).get, jurors)
  }

  private def request(method: String, email: String, path: String, body: Seq[(String, String)] = Nil) =
    FakeRequest(method, path).withFormUrlEncodedBody(RoundFormSource.withSource(body): _*)
      .signedInTo(cast, Some(email)).withCSRFToken

  private def get(app: Application, email: String, path: String): Future[Result] =
    route(app, request(GET, email, path)).get
  private def post(app: Application, email: String, path: String, body: (String, String)*): Future[Result] =
    route(app, request(POST, email, path, body)).get

  private def review(r: Long) = s"/admin/rounds/$r/files"
  private def distribute(r: Long) = s"/admin/rounds/$r/distribute"
  private def roundUsers(r: Long): Seq[Long] = RoundUser.byRoundId(r).map(_.userId).sorted
  private def files(r: Long): Seq[Long] = RoundImageJdbc.byRound(r).filter(_.status == "in").map(_.pageId)

  /** The round form's fields for round `r` in review, with `extra`. */
  private def edit(r: Round, extra: (String, String)*): Seq[(String, String)] = editNamed(r, "R", extra: _*)

  private def editNamed(r: Round, name: String, extra: (String, String)*): Seq[(String, String)] =
    Seq("id" -> r.getId.toString, "number" -> r.number.toString, "name" -> name, "contest" -> contestId.toString,
      "roles" -> "jury", "distribution" -> "0", "rates" -> "1", "minSize" -> "No", "mediaType" -> "all") ++ extra

  "the round form" should {

    "create a round for review with no juror, an older page's \"Distribute as soon as ready\" ignored" in {
      testDbApp { app =>
        setUp()
        def create(name: String, extra: (String, String)*) = post(app, "admin@example.com", "/admin/rounds/save",
          // no juror chosen: the page's script disables the distribution select, which then sends nothing
          Seq("number" -> "2", "name" -> name, "contest" -> contestId.toString, "roles" -> "jury",
            "rates" -> "1", "minMpx" -> "No", "minSize" -> "No", "mediaType" -> "all") ++ extra: _*)
        val reviewed = create("No jury")
        val reviewedStatus = status(reviewed)
        val atOnce = create("At once", "distributeAfter" -> "true")
        def named(n: String) = Round.findByContest(contestId).find(_.name.contains(n))
        (reviewedStatus === SEE_OTHER) and (named("No jury").map(_.inReview) must beSome(true)) and
          (roundUsers(named("No jury").get.getId) must beEmpty) and
          (status(atOnce) === SEE_OTHER) and (named("At once").map(_.inReview) must beSome(true))
      }
    }
  }

  "the jurors form of a round without jurors" should {

    "offer its admin the jurors to pick (the contest's, chosen), and its organizer no form" in {
      testDbApp { app =>
        val (round, jurors) = setUp()
        val admin = contentAsString(get(app, "admin@example.com", s"/admin/rounds/${round.getId}/jurors"))
        val organizer = contentAsString(get(app, "organizer@example.com", review(round.getId)))
        (admin must contain("name=\"jurorsShown\"")) and (admin must contain(
          "name=\"jury\" value=\"|\"")) and (admin must contain("id=\"jurors\"")) and
          (admin must contain(s"""<option value="${jurors.head.getId}" selected>""")) and
          (admin must contain("javascripts/round-form.js")) and
          (organizer must not(contain("id=\"round-review-distribute\""))) and (organizer must not(
            contain("id=\"jurors\"")))
      }
    }

    "choose the rating and file score on the jurors step and save them with distribution" in {
      testDbAppWith() { app =>
        val (round, jurors) = setUp()
        val edit =
          org.jsoup.Jsoup.parse(contentAsString(get(app, "admin@example.com", s"/admin/rounds/new?contestId=$contestId")))
        val page =
          org.jsoup.Jsoup.parse(contentAsString(get(app, "admin@example.com", s"/admin/rounds/${round.getId}/jurors")))
        val result = post(app, "admin@example.com", distribute(round.getId), "jurorsShown" -> "true",
          "jurors[0]" -> jurors.head.getId.toString, "distribution" -> "0", "voteType" -> "rated", "maxRate" -> "5",
          "averageRule" -> "sum")
        val resultStatus = status(result)
        val saved = Round.findById(round.getId).get
        (edit.select("select#voteType, input#maxRate[type=number], select#averageRule").size === 0) and
          (page.select("#round-jurors-form select#voteType, #round-jurors-form input#maxRate[type=number], " +
            "#round-jurors-form select#averageRule")
            .size === 3) and
          // the round's yes/no rating as the form shows it: the vote type, the box's prefill (2026-12-01)
          (page.select("select#voteType option[selected]").attr("value") === "binary") and
          (page.select("input#maxRate").attr("value") === "5") and (page.select(
            "input#maxRate[data-prefilled]").size === 1) and
          (page.select("label[for=maxRate]").text === "Highest rate") and
          (resultStatus === SEE_OTHER) and (redirectLocation(result) must beSome(startWith("/roundstat/"))) and
          (saved.rates.id === 5) and (saved.averageRule.param === "sum")
      }(Map("jobs.mode" -> "inline"))
    }

    "configure criteria with the rating on the jurors step" in {
      testDbAppWith() { app =>
        val (round, jurors) = setUp()
        val page =
          org.jsoup.Jsoup.parse(contentAsString(get(app, "admin@example.com", s"/admin/rounds/${round.getId}/jurors")))
        val result = post(app, "admin@example.com", distribute(round.getId), "jurorsShown" -> "true",
          "jurors[0]" -> jurors.head.getId.toString, "rates" -> "5", "averageRule" -> "rated",
          "criteriaShown" -> "true", "criteria[0]" -> "1", "worstMarkShown" -> "true")
        (page.select("#round-criteria select").size > 0 must beTrue) and
          (status(result) === SEE_OTHER) and (redirectLocation(result) must beSome(startWith("/roundstat/"))) and
          (RoundCriterion.idsOf(round.getId) === Seq(1L))
      }(Map("jobs.mode" -> "inline"))
    }

    "clear criteria when the selected rating becomes yes or no" in {
      testDbAppWith() { app =>
        val (round, jurors) = setUp()
        DB.localTx { implicit session =>
          Round.updateRates(round.getId, Round.ratesById(5))
          RoundCriterion.updateIn(round.getId, Seq(1L))
        }
        val result = post(app, "admin@example.com", distribute(round.getId), "jurorsShown" -> "true",
          "jurors[0]" -> jurors.head.getId.toString, "rates" -> "1", "criteriaShown" -> "true")
        (status(result) === SEE_OTHER) and (redirectLocation(result) must beSome(startWith("/roundstat/"))) and
          (Round.findById(round.getId).get.rates.id === 1) and (RoundCriterion.idsOf(round.getId) must beEmpty)
      }(Map("jobs.mode" -> "inline"))
    }

    "preserve legacy criteria when an unrated type stays unchanged" in {
      testDbAppWith() { app =>
        val (round, jurors) = setUp()
        DB.localTx { implicit session => RoundCriterion.updateIn(round.getId, Seq(1L)) }
        val result = post(app, "admin@example.com", distribute(round.getId), "jurorsShown" -> "true",
          "jurors[0]" -> jurors.head.getId.toString, "rates" -> "1", "criteriaShown" -> "true")
        (status(result) === SEE_OTHER) and (redirectLocation(result) must beSome(startWith("/roundstat/"))) and
          (RoundCriterion.idsOf(round.getId) === Seq(1L))
      }(Map("jobs.mode" -> "inline"))
    }

    "allow a settings-free post for a legacy criteria round with an inert worst mark" in {
      testDbAppWith() { app =>
        val (round, jurors) = setUp()
        DB.localTx { implicit session =>
          Round.updateRates(round.getId, Round.ratesById(5))
          RoundCriterion.updateIn(round.getId, Seq(1L))
          Round.updateRound(round.getId, round.copy(worstMark = true))
        }
        val result = post(app, "admin@example.com", distribute(round.getId), "jurorsShown" -> "true",
          "jurors[0]" -> jurors.head.getId.toString)
        (status(result) === SEE_OTHER) and (redirectLocation(result) must beSome(startWith("/roundstat/"))) and
          (RoundCriterion.idsOf(round.getId) === Seq(1L)) and (Round.findById(round.getId).get.worstMark must beTrue)
      }(Map("jobs.mode" -> "inline"))
    }

    "retain an inert worst mark when unchanged criteria are submitted" in {
      testDbAppWith() { app =>
        val (round, jurors) = setUp()
        DB.localTx { implicit session =>
          Round.updateRates(round.getId, Round.ratesById(5))
          RoundCriterion.updateIn(round.getId, Seq(1L))
          Round.updateRound(round.getId, round.copy(worstMark = true))
        }
        val result = post(app, "admin@example.com", distribute(round.getId), "jurorsShown" -> "true",
          "jurors[0]" -> jurors.head.getId.toString, "rates" -> "5", "criteriaShown" -> "true", "criteria[0]" -> "1")
        (status(result) === SEE_OTHER) and (redirectLocation(result) must beSome(startWith("/roundstat/"))) and
          (Round.findById(round.getId).get.worstMark must beTrue)
      }(Map("jobs.mode" -> "inline"))
    }

    "clear a posted worst mark when switching to an unrated type" in {
      testDbAppWith() { app =>
        val (round, jurors) = setUp()
        DB.localTx { implicit session =>
          Round.updateRates(round.getId, Round.ratesById(5))
          Round.updateRound(round.getId, round.copy(worstMark = true))
        }
        val result = post(app, "admin@example.com", distribute(round.getId), "jurorsShown" -> "true",
          "jurors[0]" -> jurors.head.getId.toString, "rates" -> "1", "worstMarkShown" -> "true", "worstMark" -> "true")
        (status(result) === SEE_OTHER) and (redirectLocation(result) must beSome(startWith("/roundstat/"))) and
          (Round.findById(round.getId).get.worstMark must beFalse)
      }(Map("jobs.mode" -> "inline"))
    }

    "warn about changing the score rule after a star vote" in {
      testDbAppWith() { app =>
        val (round, jurors) = setUp()
        DB.localTx { implicit session =>
          Round.updateRates(round.getId, Round.ratesById(5))
          VoteJdbc.create(1L, 3, jurors.head.getId, round.getId)
        }
        val page =
          org.jsoup.Jsoup.parse(contentAsString(get(app, "admin@example.com", s"/admin/rounds/${round.getId}/jurors")))
        (page.select("#averageRule_warning").size === 1) and
          (page.select("#averageRule").attr("aria-describedby") must contain("averageRule_warning"))
      }(Map("jobs.mode" -> "inline"))
    }

    "refuse a stale jurors page after rating settings changed" in {
      testDbAppWith() { app =>
        val (round, jurors) = setUp()
        val signature = services.RoundService.ratingSignature(round, RoundCriterion.idsOf(round.getId))
        DB.localTx { implicit session => Round.updateRates(round.getId, Round.ratesById(5)) }
        val result = post(app, "admin@example.com", distribute(round.getId), "jurorsShown" -> "true",
          "jurors[0]" -> jurors.head.getId.toString, "rates" -> "1", "ratingSignature" -> signature)
        (status(result) === SEE_OTHER) and (flash(result).get("error") must beSome) and
          (Round.findById(round.getId).get.rates.id === 5) and (roundUsers(round.getId) must beEmpty)
      }(Map("jobs.mode" -> "inline"))
    }

    "refuse a rating without a maximum or outside 3 to 20: the form again, said at the box, the round unchanged (2026-12-01)" in {
      testDbAppWith() { app =>
        val (round, jurors) = setUp()
        forall(Seq(Seq.empty[(String, String)], Seq("maxRate" -> "21"), Seq("maxRate" -> "2"))) { max =>
          val result = post(app, "admin@example.com", distribute(round.getId),
            (Seq("jurorsShown" -> "true",
              "jurors[0]" -> jurors.head.getId.toString, "voteType" -> "rated", "averageRule" -> "sum") ++ max): _*)
          val page = org.jsoup.Jsoup.parse(contentAsString(result))
          val box = page.select("#round-jurors-form input#maxRate")
          val error = if (max.isEmpty) "Enter the highest rate of the rating, a number from 3 to 20."
          else "The highest rate must be a whole number from 3 to 20."
          val saved = Round.findById(round.getId).get
          (status(result) === BAD_REQUEST) and (page.select("#maxRate_error_0").text === error) and
            (page.select("#round-jurors-errors[role=alert] h2").text ===
              "Nothing was distributed. Correct the following, then distribute again:") and
            (page.select("#round-jurors-errors li a[href=#maxRate_field]").text === "Highest rate") and
            (page.select("#round-jurors-errors li").text must contain(error)) and
            (box.attr("aria-describedby").split(" ").toSeq must contain("maxRate_help", "maxRate_error_0")) and
            (box.attr("aria-invalid") === "true") and (box.attr("value") === max.headOption.fold("")(_._2)) and
            (box.hasAttr("data-prefill") must beFalse) and (box.hasAttr("data-prefilled") must beFalse) and
            // the posted choices kept: the vote type, the juror picked, the score rule
            (page.select("select#voteType option[selected]").attr("value") === "rated") and
            (page.select("select#jurors option[selected]").asScala.map(_.attr("value")).toSeq === Seq(
              jurors.head.getId.toString)) and
            (page.select("select#averageRule option[selected]").attr("value") === "sum") and
            (saved.rates === round.rates) and (saved.averageRule === round.averageRule) and
            (roundUsers(round.getId) must beEmpty) and (saved.inReview must beTrue)
        }
      }(Map("jobs.mode" -> "inline"))
    }

    "save each vote type and maximum on the jurors form (2026-12-01)" in {
      testDbAppWith() { app =>
        forall(Seq(Seq("voteType" -> "comments") -> 0, Seq("voteType" -> "binary", "maxRate" -> "9") -> 1,
          Seq("voteType" -> "rated", "maxRate" -> "3") -> 3, Seq("voteType" -> "rated", "maxRate" -> "20") -> 20)) {
          case (fields, rates) =>
            SharedTestDb.truncateAll()
            val (round, jurors) = setUp()
            val result = post(app, "admin@example.com", distribute(round.getId),
              (Seq("jurorsShown" -> "true", "jurors[0]" -> jurors.head.getId.toString) ++ fields): _*)
            (status(result) === SEE_OTHER) and (redirectLocation(result) must beSome(startWith("/roundstat/"))) and
              (Round.findById(round.getId).get.rates.id === rates)
        }
      }(Map("jobs.mode" -> "inline"))
    }

    "show a locked rating read only on the jurors form, its stored values posted (2026-12-01)" in {
      testDbApp { app =>
        val (round, _) = setUp()
        DB.localTx { implicit session => Round.updateRates(round.getId, Round.ratesById(7)) }
        roundDao.create(Round(None, 2, Some("Later"), contestId, previous = Some(round.getId.toString)))
        val page =
          org.jsoup.Jsoup.parse(contentAsString(get(app, "admin@example.com", s"/admin/rounds/${round.getId}/jurors")))
        val box = page.select("#round-jurors-form input#maxRate")
        (page.select("#round-jurors-form select#voteType[disabled] option[selected]").attr("value") === "rated") and
          (page.select("#round-jurors-form input[type=hidden][name=voteType]").asScala.map(
            _.attr("value")).toSeq === Seq("rated")) and
          (box.attr("value") === "7") and (box.hasAttr("readonly") must beTrue) and (box.hasAttr(
            "disabled") must beFalse) and
          (box.hasClass("wlx-locked") must beTrue) and
          (page.select(
            "#voteType_help").text === "The vote type and the highest rate can’t change: round “Later” takes this round’s files.")
      }
    }

    "prefill the box with 5, or the highest rate of a rated previous round if larger (2026-12-01)" in {
      testDbApp { app =>
        forall(Seq(Some(Round.ratesById(10)) -> "10", Some(Round.ratesById(3)) -> "5", Some(Round.binaryRound) -> "5",
          None -> "5")) { case (previous, expected) =>
          SharedTestDb.truncateAll()
          val (round, _) = setUp()
          for (rates <- previous) {
            val prev = roundDao.create(Round(None, 7, Some("Previous"), contestId, rates = rates))
            DB.localTx { implicit session =>
              Round.updateFilters(round.getId, Round.findById(round.getId).get.copy(previous = Some(prev.getId.toString)))
            }
          }
          val box =
            org.jsoup.Jsoup.parse(contentAsString(get(app, "admin@example.com", s"/admin/rounds/${round.getId}/jurors")))
              .select("#round-jurors-form input#maxRate")
          (box.attr("value") === expected) and (box.attr("data-prefill") === expected) and
            (box.hasAttr("data-prefilled") must beTrue)
        }
      }
    }

    "save a new rating with Distribute for a round in review whose only vote rows are of rate 0, logged, its criteria dropped for yes/no (2026-12-04)" in {
      testDbAppWith() { app =>
        val (round, jurors) = setUp()
        val Seq(a, b) = CriterionJdbc.all().take(2).map(_.id)
        DB.localTx { implicit s =>
          Round.updateRates(round.getId, Round.ratesById(5))
          RoundCriterion.updateIn(round.getId, Seq(a, b)) must beRight
        }
        // a file given to its juror by a distribution that didn't finish: a row of rate 0, no vote
        round.addUsers(Seq(RoundUser(round.getId, jurors.head.getId, "jury", active = true)))
        VoteJdbc.create(1L, 0, jurors.head.getId, round.getId)
        val result =
          post(app, "admin@example.com", distribute(round.getId), "voteType" -> "binary", "criteriaShown" -> "true")
        val code = status(result)
        val logged = ContestChangeJdbc.findByRound(contestId, round.getId, 50, ContestChangeJdbc.RoundSettingKinds)
          .exists(e => (e.detail \ "changed").asOpt[play.api.libs.json.JsObject].exists(_.keys.contains("rates")))
        (code === SEE_OTHER) and (flash(result).get("error") must beNone) and
          (Round.findById(round.getId).get.rates.id === 1) and (RoundCriterion.idsOf(round.getId) must beEmpty) and
          (logged must beTrue)
      }(Map("jobs.mode" -> "inline"))
    }

    "say why the rating is locked, and refuse a change with that reason: a later round, a cast vote, not rows of rate 0 (2026-12-04)" in {
      testDbAppWith() { app =>
        def page(r: Round) =
          org.jsoup.Jsoup.parse(contentAsString(get(app, "admin@example.com", s"/admin/rounds/${r.getId}/jurors")))
        def refused(r: Round, juror: User) = post(app, "admin@example.com", distribute(r.getId), "jurorsShown" -> "true",
          "jurors[0]" -> juror.getId.toString, "voteType" -> "rated", "maxRate" -> "7")
        val taken = "The vote type and the highest rate can’t change: round “Later” takes this round’s files."
        val voted =
          "The vote type and the highest rate can’t change once a vote is cast in the round. To use another " +
            "rating, set up a new round."
        // a later round takes its files
        val (round, jurors) = setUp()
        roundDao.create(Round(None, 2, Some("Later"), contestId, previous = Some(round.getId.toString)))
        val takenPage = page(round)
        val takenRefusal = refused(round, jurors.head)
        val takenFlash = flash(takenRefusal).get("error")
        val takenRates = Round.findById(round.getId).get.rates
        // in review with a vote row of rate 0 (a distribution that didn't finish): no vote, the rating free, its
        // criteria with it
        SharedTestDb.truncateAll()
        val (given, givenJurors) = setUp()
        given.addUsers(Seq(RoundUser(given.getId, givenJurors.head.getId, "jury", active = true)))
        VoteJdbc.create(1L, 0, givenJurors.head.getId, given.getId)
        val givenPage = page(given)
        // and with a cast vote: refused with that reason (the page then has no juror picker: the form posts the rating
        // alone)
        VoteJdbc.rate(1L, givenJurors.head.getId, given.getId, 1)
        val votedPage = page(given)
        val votedFlash = flash(post(app, "admin@example.com", distribute(given.getId), "voteType" -> "rated",
          "maxRate" -> "7"))
          .get("error")
        (takenPage.select("#voteType_help").text === taken) and (takenFlash must beSome(
          s"$taken Nothing was saved.")) and
          (takenRates === round.rates) and
          (givenPage.select(
            "#round-jurors-form select#voteType[disabled], #round-jurors-form input#maxRate[readonly]").size === 0) and
          (givenPage.select("#round-jurors-form #round-criteria").size === 1) and
          (votedPage.select("#voteType_help").text === voted) and (votedFlash must beSome(
            s"$voted Nothing was saved.")) and
          (Round.findById(given.getId).get.rates === given.rates)
      }(Map("jobs.mode" -> "inline"))
    }

    "refuse a bad rating with a flash, not the form again, once the rating is locked (2026-12-01)" in {
      testDbAppWith() { app =>
        val (round, jurors) = setUp()
        roundDao.create(Round(None, 2, Some("Later"), contestId, previous = Some(round.getId.toString)))
        val result = post(app, "admin@example.com", distribute(round.getId), "jurorsShown" -> "true",
          "jurors[0]" -> jurors.head.getId.toString, "voteType" -> "rated", "maxRate" -> "21")
        (status(result) === SEE_OTHER) and
          (redirectLocation(result) must beSome(startWith(s"/admin/rounds/${round.getId}/jurors"))) and
          (flash(result).get("error") must beSome) and (Round.findById(round.getId).get.rates === round.rates) and
          (roundUsers(round.getId) must beEmpty)
      }(Map("jobs.mode" -> "inline"))
    }

    "refuse a bad rating to an organizer, a juror, another contest's admin, an inactive member and the signed out first (2026-12-01)" in {
      testDbApp { app =>
        val (round, jurors) = setUp()
        // an admin whose membership of the contest is deactivated (the edit form's "no role")
        val former = member("former-admin@example.com", "admin", contestId)
        UserContestJdbc.updateRole(former.getId, contestId, User.NO_ROLE)
        val body = Seq("jurorsShown" -> "true", "jurors[0]" -> jurors.head.getId.toString, "voteType" -> "rated",
          "maxRate" -> "21")
        val signedOut = route(app,
          FakeRequest(POST, distribute(round.getId))
            .withFormUrlEncodedBody(body: _*).withCSRFToken)
          .get
        (status(post(app, "organizer@example.com", distribute(round.getId), body: _*)) === FORBIDDEN) and
          (status(post(app, "juror1@example.com", distribute(round.getId), body: _*)) === FORBIDDEN) and
          (status(post(app, "other-admin@example.com", distribute(round.getId), body: _*)) === FORBIDDEN) and
          (status(post(app, "former-admin@example.com", distribute(round.getId), body: _*)) === FORBIDDEN) and
          (status(signedOut) === SEE_OTHER) and
          (redirectLocation(signedOut) must beSome(startWith(controllers.routes.LoginController.login(None).url))) and
          (Round.findById(round.getId).get.rates === round.rates) and (roundUsers(round.getId) must beEmpty)
      }
    }

    "reject invalid rating settings and leave the round unchanged" in {
      testDbAppWith() { app =>
        val (round, jurors) = setUp()
        val result = post(app, "admin@example.com", distribute(round.getId), "jurorsShown" -> "true",
          "jurors[0]" -> jurors.head.getId.toString, "rates" -> "2", "averageRule" -> "sum")
        val resultStatus = status(result)
        val saved = Round.findById(round.getId).get
        (resultStatus === SEE_OTHER) and (flash(result).get("error") must beSome) and
          (saved.rates === round.rates) and (saved.averageRule === round.averageRule) and
          (roundUsers(round.getId) must beEmpty) and (saved.inReview must beTrue)
      }(Map("jobs.mode" -> "inline"))
    }

    "roll back the jury and rating when criteria or worst mark are invalid" in {
      testDbAppWith() { app =>
        val (round, jurors) = setUp()
        val body = Seq("jurorsShown" -> "true", "jurors[0]" -> jurors.head.getId.toString,
          "rates" -> "5", "criteriaShown" -> "true", "criteria[0]" -> "1", "criteria[1]" -> "1")
        val duplicate = post(app, "admin@example.com", distribute(round.getId), body: _*)
        val duplicateError = flash(duplicate).get("error")
        val conflict = post(app, "admin@example.com", distribute(round.getId),
          (body.filterNot(_._1 == "criteria[1]") ++ Seq("worstMarkShown" -> "true", "worstMark" -> "true")): _*)
        (duplicateError must beSome) and (flash(conflict).get("error") must beSome) and
          (Round.findById(round.getId).get.rates === round.rates) and
          (RoundCriterion.idsOf(round.getId) must beEmpty) and (roundUsers(round.getId) must beEmpty)
      }(Map("jobs.mode" -> "inline"))
    }

    "refuse Distribute with no juror picked, and distribute to those picked" in {
      testDbApp { app =>
        val (round, jurors) = setUp()
        val r = round.getId
        val none = post(app, "admin@example.com", distribute(r), "jurorsShown" -> "true", "distribution" -> "0")
        val noneFlash = (status(none), flash(none).get("error"))
        val rounds = post(app, "admin@example.com", distribute(r))
        val roundsFlash = flash(rounds).get("error")
        val stillInReview = Round.findById(r).get.inReview
        val done = post(app, "admin@example.com", distribute(r), "jurorsShown" -> "true",
          "jurors[0]" -> jurors(0).getId.toString, "jurors[1]" -> jurors(1).getId.toString, "distribution" -> "1")
        val doneStatus = status(done)
        (noneFlash._1 === SEE_OTHER) and (noneFlash._2 must beSome(contain("has no jurors"))) and
          (roundsFlash must beSome(contain("has no jurors"))) and (stillInReview must beTrue) and
          (doneStatus === SEE_OTHER) and (redirectLocation(done) must beSome(
            startWith(s"/roundstat/$r?distributed="))) and
          (Round.findById(r).get.openToJurors must beTrue) and (Round.findById(r).get.distribution === 1) and
          (roundUsers(r) === jurors.map(_.getId).sorted) and (VoteJdbc.byRound(r).size === 8)
      }
    }

    "refuse Distribute with jurors to its organizer, a juror and another contest's admin; nothing written" in {
      testDbApp { app =>
        val (round, jurors) = setUp()
        val r = round.getId
        val body = Seq("jurorsShown" -> "true", "jurors[0]" -> jurors.head.getId.toString, "distribution" -> "0",
          "rates" -> "5", "averageRule" -> "sum")
        (status(post(app, "organizer@example.com", distribute(r), body: _*)) === FORBIDDEN) and
          (status(post(app, "juror1@example.com", distribute(r), body: _*)) === FORBIDDEN) and
          (status(post(app, "other-admin@example.com", distribute(r), body: _*)) === FORBIDDEN) and
          (roundUsers(r) must beEmpty) and (Round.findById(r).get.inReview must beTrue) and
          (Round.findById(r).get.rates === round.rates) and (Round.findById(r).get.averageRule === round.averageRule)
      }
    }
  }

  "\"Re-apply filters\"" should {

    "be the round form's button for its admin, re-apply the posted filters and show the result" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        val form = contentAsString(get(app, "admin@example.com", s"/admin/rounds/$r/rules"))
        val done =
          post(app, "admin@example.com", "/admin/rounds/save", edit(round, "reapply" -> "true", "minMpx" -> "1"): _*)
        val doneStatus = status(done)
        val page = contentAsString(get(app, "admin@example.com", review(r)))
        (form must contain("name=\"reapply\"")) and (form must contain("Re-apply filters")) and
          (form must not(contain("name=\"newImages\""))) and
          (doneStatus === SEE_OTHER) and (redirectLocation(done) === Some(review(r))) and
          (Round.findById(r).get.minMpx === Some(1)) and (files(r) === (5L to 8L)) and
          (Round.findById(r).get.inReview must beTrue) and
          (page must contain("id=\"round-review-reapplied\"")) and (page must contain("File:Image3.jpg"))
      }
    }

    "be refused to its organizer and another contest's admin, and with a message once the round has a vote" in {
      testDbApp { app =>
        val (round, jurors) = setUp()
        val r = round.getId
        val organizer =
          post(app, "organizer@example.com", "/admin/rounds/save", edit(round, "reapply" -> "true", "minMpx" -> "1"): _*)
        val other = post(app, "other-admin@example.com", "/admin/rounds/save",
          edit(round, "reapply" -> "true", "minMpx" -> "1"): _*)
        val refusedStatuses = (status(organizer), status(other))
        scalikejdbc.DB.localTx { implicit s => RoundWrites.lock(Seq(r)); VoteJdbc.create(5L, 0, jurors.head.getId, r) }
        val form = contentAsString(get(app, "admin@example.com", s"/admin/rounds/$r/rules"))
        // a refused re-apply saves nothing of the form: its name neither
        val voted = post(app, "admin@example.com", "/admin/rounds/save",
          editNamed(round, "Renamed", "reapply" -> "true", "minMpx" -> "1"): _*)
        (refusedStatuses === ((FORBIDDEN, FORBIDDEN))) and
          (form must not(contain("name=\"reapply\""))) and
          (status(voted) === BAD_REQUEST) and (contentAsString(voted) must contain("has votes")) and
          (Round.findById(r).get.minMpx must beNone) and (files(r).size === 8) and
          (Round.findById(r).get.name === Some("R"))
      }
    }

    "disqualify the round's conflicts of interest when the box is newly ticked, a listed file's too" in {
      testDbApp { app =>
        val (round, jurors) = setUp()
        val r = round.getId
        scalikejdbc.DB.autoCommit { implicit s =>
          sql"UPDATE users SET wiki_account = 'Juror One' WHERE id = ${jurors.head.getId}".update()
          sql"UPDATE images SET author = 'Juror One' WHERE page_id IN (1, 6)".update()
          sql"UPDATE round_image SET added_how = 'list' WHERE round_id = $r AND page_id = 1".update()
        }
        val done = post(app, "admin@example.com", "/admin/rounds/save",
          edit(round, "reapply" -> "true", "minMpx" -> "No", "excludeCoi" -> "true"): _*)
        val doneStatus = status(done)
        def row(p: Long) = RoundImageJdbc.find(r, p).map(x => x.status)
        def code(p: Long) = scalikejdbc.DB.readOnly(implicit s =>
          sql"SELECT dq_code FROM round_image WHERE round_id = $r AND page_id = $p".map(_.stringOpt(1)).single().flatten)
        // a form shown again says why (its alert), for the failure's message
        val shownAgain = if (doneStatus == SEE_OTHER) ""
        else
          "(?s)alert-danger[^>]*>(.*?)<".r.findFirstMatchIn(contentAsString(done)).map(_.group(1).trim).getOrElse("?")
        (shownAgain === "") and (doneStatus === SEE_OTHER) and (flash(done).get("success") must beSome(
          contain("disqualified"))) and
          (row(1L) === Some("dq")) and (code(1L) === Some("coi")) and (row(6L) === Some("dq")) and (code(6L) === Some(
            "coi")) and
          (Round.findById(r).get.excludeCoi must beTrue) and (files(r) === Seq(2L, 3L, 4L, 5L, 7L, 8L)) and
          (RoundImageInvariants.violations(r) must beEmpty)
      }
    }

    "need the CSRF token" in {
      withCsrfApp { app =>
        val (round, _) = setUp()
        val sessionToken = token(app)
        def send(body: (String, String)*) =
          route(app,
            FakeRequest(POST, "/admin/rounds/save")
              .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", ACCEPT -> "text/html")
              .withSession(Secured.UserName -> "admin@example.com", Secured.CurrentContestId -> contestId.toString,
                "csrfToken" -> sessionToken)
              .withFormUrlEncodedBody(RoundFormSource.withSource(body): _*))
            .get
        (status(send(edit(round, "reapply" -> "true", "minMpx" -> "1"): _*)) === FORBIDDEN) and
          (Round.findById(round.getId).get.minMpx must beNone) and
          (status(
            send(edit(round, "reapply" -> "true", "minMpx" -> "1", "csrfToken" -> sessionToken): _*)) === SEE_OTHER) and
          (Round.findById(round.getId).get.minMpx === Some(1))
      }
    }
  }
}
