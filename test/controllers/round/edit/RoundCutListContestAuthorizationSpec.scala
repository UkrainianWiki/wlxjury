package controllers
package round.edit

import db.scalikejdbc._
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import services.TestRoundServices
import services.series.ContestSeries
import services.series.SeriesAdmins
import testkit.CsrfTestApp.{token, withCsrfApp}
import testkit.TestData
import testkit.TestPasswords
import testkit.{LogCapture, RoundFormSource, RoundPhaseFixtures, ScopedAppDbSpec, Unique}

import java.time.Year
import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** The round form's cut list (`POST /admin/rounds/cut-list`, [[RoundController.cutList]], posted by cut-list.js with the
  * Csrf-Token header) of an account that is in two contests, whose session is in the other one: checked as the user in
  * the contest the request names, an existing round's own contest as stored (never a posted one), a new round's posted
  * contest, as the round form's save ([[RoundSaveContestAuthorizationSpec]]); the session's contest not switched. An
  * admin of contest A gets the same cut box with the session in contest B (admin, organizer or juror there) as in A, for
  * a new round and a round held for a re-apply. Nobody gains: an organizer, a juror and an inactive membership of A (each
  * an admin of B), B's admin only and a series admin whose series does not reach A get the JSON 403 with the session in
  * A and in their other contest; the signed out a JSON 401; a post without the Csrf-Token header the JSON 403. An admin
  * who judges the open previous round gets the cuts without the link to the rating view, whatever the session's contest.
  */
class RoundCutListContestAuthorizationSpec extends ScopedAppDbSpec with RoundPhaseFixtures {

  /** The invariants of the rounds of the example's contests (and their other contests): other examples' rounds stay
    * (testing practices §2.1a).
    */
  private def invariants(cs: PhaseContest*): Seq[RoundImageInvariants.Violation] =
    cs.flatMap(c => c.id +: c.otherContest.map(_.getId).toSeq).distinct.flatMap(Round.findByContest(_))
      .flatMap(r => RoundImageInvariants.violations(r.getId))

  private val CutList = "/admin/rounds/cut-list"
  private val Valid = Seq("1", "4", "5", "7", "8")

  /** A stopped rated 1–10 previous round of A's two jurors: averages 9, 8, 8, 8, 7, 6, 6, 5 (valid cuts 1, 4, 5, 7, 8). */
  private def previous(a: PhaseContest): Round = {
    val prev = TestData.insertRound(Round(None, 1, Some("Rated"), a.id, rates = Round.ratesById(10), active = false))
    TestData.addRoundUsers(prev, a.jurors.map(u => RoundUser(prev.getId, u.getId, "jury", active = true)))
    for ((i, rate) <- Seq(1L -> 9, 2L -> 8, 3L -> 8, 4L -> 8, 5L -> 7, 6L -> 6, 7L -> 6, 8L -> 5); j <- a.jurors)
      TestData.insertVote(1000L * a.id + i, rate, j.getId, prev.getId)
    roundDao.findById(prev.getId).get
  }

  private def newRound(a: PhaseContest, prev: Round): Seq[(String, String)] =
    RoundFormSource.withSource(Seq("number" -> "0", "name" -> "Final", "contest" -> a.id.toString, "roles" -> "jury",
      "rates" -> "1", "minMpx" -> "No", "minSize" -> "No", "mediaType" -> "all", "topImages" -> "4", "cutKeep" -> "top",
      "previousRound[0]" -> prev.getId.toString))

  /** A round of A held in review for a re-apply, its previous round `prev`, and the form's re-apply fields. */
  private def held(a: PhaseContest, prev: Round): (Round, Seq[(String, String)]) = {
    val r = TestRoundServices.roundService().submit(
      Round(None, 0, Some("Semi"), a.id, active = true,
        rates = Round.ratesById(10), previous = Some(prev.getId.toString), topImages = Some(4)),
      Nil, None, review = true).round
    r -> RoundFormSource.withSource(Seq("id" -> r.getId.toString, "number" -> r.number.toString, "name" -> "Semi",
      "contest" -> a.id.toString, "roles" -> "jury", "distribution" -> "0", "rates" -> "10", "minMpx" -> "No",
      "minSize" -> "No", "mediaType" -> "all", "reapply" -> "true", "topImages" -> "4",
      "previousRound[0]" -> prev.getId.toString))
  }

  private def cutList(app: Application, email: Option[String], current: Option[Long], body: Seq[(String, String)])
      : Future[Result] =
    route(app,
      email.fold(FakeRequest(POST, CutList))(e =>
        FakeRequest(POST, CutList).withSession((Seq(Secured.UserName -> e) ++
          current.map(Secured.CurrentContestId -> _.toString)): _*))
        .withHeaders("X-Requested-With" -> "XMLHttpRequest", ACCEPT_LANGUAGE -> "en")
        .withFormUrlEncodedBody(body: _*).withCSRFToken)
      .get

  /** The answer: the status; for a 200 the cuts listed, whether the rating view's link is there; else the JSON error. */
  private def answer(result: Future[Result]): String = status(result) match {
    case OK =>
      val page: Document = Jsoup.parse(contentAsString(result))
      val cuts =
        page.select("select#topImages option").asScala.toSeq.map(_.attr("value")).filter(_.nonEmpty).sortBy(_.toInt)
      s"200 cuts=${cuts.mkString(",")} link=${!page.select("a#top-n-cut-link").isEmpty}"
    case code => s"$code ${(contentAsJson(result) \ "error").asOpt[String].getOrElse("")}"
  }

  private def switchedTo(result: Future[Result], to: Long): Boolean =
    session(result).get(Secured.CurrentContestId).contains(to.toString)

  private val hash = TestPasswords.secretHash

  private def account(email: String, role: String, contest: Long): User =
    TestData.createAccount(User(email, email, None, Set(role), Some(hash), Some(contest)))

  "the cut list of a round of contest A for an admin of A whose session is in another of their contests" should {

    "answer as with the session in A (a new round, a round held for a re-apply), not switching the session" in {
      testDbApp { app =>
        val a = phaseContest()
        val b = phaseContest("WLE", "Nepal")
        val prev = previous(a)
        val (_, reapply) = held(a, prev)
        val seen = for (role <- Seq(User.ADMIN_ROLE, "organizer", "jury")) yield {
          val u = account(Unique.email(s"two-$role"), User.ADMIN_ROLE, a.id)
          TestData.addMembership(u.getId, b.id, role) must beTrue
          def run(current: Long) =
            Seq(newRound(a, prev), reapply).map(body => cutList(app, Some(u.email), Some(current), body))
          val (inA, inB) = (run(a.id), run(b.id))
          (role, inA.map(answer), inB.map(answer), inB.exists(switchedTo(_, a.id)))
        }
        forall(seen) { case (role, inA, inB, switched) =>
          ((role -> inB) === (role -> inA)) and (inA === Seq.fill(2)(s"200 cuts=${Valid.mkString(",")} link=true")) and
            ((role -> switched) === (role -> false))
        } and (invariants(a, b) must beEmpty)
      }
    }

    "answer an admin who judges the open previous round as before: the cuts without the rating view's link, in A and in B" in {
      testDbApp { app =>
        val a = phaseContest()
        val b = phaseContest("WLE", "Nepal")
        val prev = previous(a)
        TestData.addRoundUsers(prev, Seq(RoundUser(prev.getId, a.adminJuror.getId, "jury", active = true)))
        TestData.setRoundActive(prev.getId, active = true)
        TestData.addMembership(a.adminJuror.getId, b.id, User.ADMIN_ROLE) must beTrue
        val (_, reapply) = held(a, prev)
        val answers = for {
          current <- Seq(a.id, b.id)
          body <- Seq(newRound(a, prev), reapply)
        } yield answer(cutList(app, Some(a.adminJuror.email), Some(current), body))
        val plainAdmin = answer(cutList(app, Some(a.admin.email), Some(a.id), newRound(a, prev)))
        (answers === Seq.fill(4)(s"200 cuts=${Valid.mkString(",")} link=false")) and
          (plainAdmin === s"200 cuts=${Valid.mkString(",")} link=true") and (invariants(a, b) must beEmpty)
      }
    }
  }

  "the cut list of a round of contest A" should {

    "be refused (JSON 403), with the session in A and in the account's other contest, to an organizer, a juror and an inactive membership of A (each an admin of B), B's admin only and a series admin whose series does not reach A; the signed out a JSON 401" in {
      testDbApp { app =>
        val a = phaseContest()
        val b = phaseContest("WLE", "Nepal")
        val prev = previous(a)
        val (_, reapply) = held(a, prev)
        Seq(a.organizer, a.jurors.head).foreach(u =>
          TestData.addMembership(u.getId, b.id, User.ADMIN_ROLE) must beTrue)
        val inactive = account(Unique.email("inactive"), User.ADMIN_ROLE, a.id)
        TestData.setRole(inactive.getId, a.id, User.NO_ROLE)
        TestData.addMembership(inactive.getId, b.id, User.ADMIN_ROLE) must beTrue
        val root = User.findById(a.root.getId).get
        val seriesId =
          ContestSeries.createSeriesTx(Unique.name("Nepal"), Some("wlm"), Some("Nepal"), None, root.getId)
            .toOption.get
        val nepal = TestData.insertContest("Wiki Loves Monuments", Year.now().getValue, "Nepal")
        ContestSeries.setSeries(nepal.getId, Some(seriesId), root.getId, None) must beRight
        val series = account(Unique.email("series"), "organizer", nepal.getId)
        SeriesAdmins.grant(root, seriesId, series.getId, None, None) must beRight
        TestData.removeMembership(series.getId, nepal.getId)

        val bodies = Seq("new round" -> newRound(a, prev), "re-apply" -> reapply)
        val accounts = Seq(("organizer", a.organizer.email, b.id), ("juror", a.jurors.head.email, b.id),
          ("inactive", inactive.email, b.id), ("other admin", b.admin.email, b.id),
          ("series admin", series.email, nepal.getId))
        val answers = for {
          (who, email, other) <- accounts
          current <- Seq(a.id, other)
          (what, body) <- bodies
        } yield (who, current == a.id, what, answer(cutList(app, Some(email), Some(current), body)))
        val signedOut = bodies.map { case (what, body) => what -> answer(cutList(app, None, None, body)) }
        (answers.filterNot(_._4 == "403 forbidden") must beEmpty) and
          (signedOut.filterNot(_._2.startsWith("401")) must beEmpty) and (invariants(a, b) must beEmpty)
      }
    }

    "be decided by the round's own contest, never a posted one: a held round of A posted as of B is refused (JSON 403)" in {
      testDbApp { app =>
        val a = phaseContest()
        val b = phaseContest("WLE", "Nepal")
        val prev = previous(a)
        val (_, reapply) = held(a, prev)
        val both = account(Unique.email("both"), User.ADMIN_ROLE, a.id)
        TestData.addMembership(both.getId, b.id, User.ADMIN_ROLE) must beTrue
        val crafted = reapply.filterNot(_._1 == "contest") :+ ("contest" -> b.id.toString)
        val answers = for {
          email <- Seq(both.email, b.admin.email)
          current <- Seq(a.id, b.id)
        } yield answer(cutList(app, Some(email), Some(current), crafted))
        (answers === Seq.fill(4)("403 forbidden")) and (invariants(a, b) must beEmpty)
      }
    }

    "log a held round of A posted as of contest B with the round's denial (round_in_other_contest, its contest A), the account by id only" in {
      testDbApp { app =>
        val a = phaseContest()
        val b = phaseContest("WLE", "Nepal")
        val prev = previous(a)
        val (stored, reapply) = held(a, prev)
        val both = account(Unique.email("both"), User.ADMIN_ROLE, a.id)
        TestData.addMembership(both.getId, b.id, User.ADMIN_ROLE) must beTrue
        val crafted = reapply.filterNot(_._1 == "contest") :+ ("contest" -> b.id.toString)
        val (answers, lines) = LogCapture.ids(accounts = both.id).lines("security.authz")(
          Seq(a.id, b.id).map(current => answer(cutList(app, Some(both.email), Some(current), crafted)))
        )
        (answers === Seq.fill(2)("403 forbidden")) and (lines must haveSize(2)) and
          forall(lines)(l =>
            (l must contain(s"accountId=${both.getId} ")) and (l must not(contain("@"))) and
              (l must contain(s"targetContestId=${a.id} ")) and
              (l must contain(s"resource=\"round:${stored.getId}\"")) and
              (l must contain("reason=round_in_other_contest"))) and
          (invariants(a, b) must beEmpty)
      }
    }

    "need the Csrf-Token header, with the session in the other contest too" in {
      withCsrfApp { app =>
        val a = phaseContest()
        val b = phaseContest("WLE", "Nepal")
        val prev = previous(a)
        val both = account(Unique.email("both"), User.ADMIN_ROLE, a.id)
        TestData.addMembership(both.getId, b.id, User.ADMIN_ROLE) must beTrue
        val sessionToken = token(app)
        def post(header: Option[String]) = route(app,
          FakeRequest(POST, CutList)
            .withHeaders(Seq(COOKIE -> "PLAY_SESSION=x", "X-Requested-With" -> "XMLHttpRequest") ++ header.map(
              "Csrf-Token" -> _): _*)
            .withSession(Secured.UserName -> both.email, Secured.CurrentContestId -> b.id.toString,
              "csrfToken" -> sessionToken)
            .withFormUrlEncodedBody(newRound(a, prev): _*))
          .get
        val refused = post(None)
        val accepted = post(Some(sessionToken))
        (status(refused) === FORBIDDEN) and ((contentAsJson(refused) \ "error").as[String] === "csrf") and
          (status(accepted) === OK) and (invariants(a, b) must beEmpty)
      }
    }
  }
}
