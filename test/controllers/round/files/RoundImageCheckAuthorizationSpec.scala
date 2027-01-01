package controllers
package round.files

import db.scalikejdbc._
import org.jsoup.Jsoup
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import services.distribution.RoundImageCheckHandler
import services.jobs.JobJdbc
import testkit.CleanTablesEachExample
import testkit.CsrfTestApp.{token, withCsrfApp}
import testkit.SignIn._
import testkit.TestData
import testkit.{AppDbSpec, AuthzCast, LogCapture, SerialGroup, Unique}
import ua.org.wikimedia.wlx.jury.Image

import scala.concurrent.Future

/** Queuing round_image_check jobs, the repair of a round's file list: a round's and every round's by root only (the
  * maintainer's decision of 2026-12-02); refused to the round's contest's own admin, another contest's admin, an
  * organizer, a juror, an inactive membership, the signed out, and without the CSRF token, each refusal logged on
  * `security.authz`. Nothing is queued when refused. The round's job's status and controls are root's too; the button
  * is on Matching files' first tab for root only (design D, step 4, task 7; on Round info before), never on the round
  * form nor on Round info.
  */
class RoundImageCheckAuthorizationSpec extends AppDbSpec with SerialGroup with CleanTablesEachExample {
  override protected def serialReason: String =
    "queues the round-images check of every round as root and reads every job of its kind"

  override protected def cleanTablesReason: String =
    "it runs the all-rounds repair, one root-wide job (one dedupe key, no contest) over every round of the " +
      "database, and counts every repair job"

  /** The example's contests, cast and rounds: the round of [[cast]]'s contest, and the other contest's. */
  private final case class Fx(cast: AuthzCast, round: Round, other: Round) {
    def contestId: Long = cast.contest
    def email(name: String): String = cast.email(name)
  }

  /** A contest with a round of two files, its juror, organizer, admin and an inactive member (role "no"); another
    * contest with its own admin and round; root.
    */
  private def setUp(): Fx = {
    val Seq(contest, otherContest) = newContests(2)
    val contestId = contest.getId
    val cast = AuthzCast(contestId, other = otherContest.getId, inactive = AuthzCast.Inactive.NoRole(),
      tag = Unique.tag())
    val files = TestData.newFiles(2)(i => s"12-345-$i")
    val juror = cast.create().juror
    val round = TestData.insertRound(Round(None, 1, Some("R"), contestId, active = true))
    val other = TestData.insertRound(Round(None, 1, Some("O"), otherContest.getId, active = true))
    files.foreach(f => TestData.insertVote(f.pageId, 0, juror.getId, round.getId))
    Fx(cast, round, other)
  }

  private def jobs(): Seq[(Option[Long], Option[Long])] =
    sql"SELECT contest_id, subject_id FROM job WHERE kind = ${RoundImageCheckHandler.Kind} ORDER BY id"
      .map(rs => rs.longOpt(1) -> rs.longOpt(2)).list()

  /** A signed-in POST, in the user's own contest (another contest's admin's in theirs). */
  private def post(app: Application, email: Option[String], path: String)(implicit fx: Fx): Future[Result] = {
    val request = FakeRequest(POST, path).withFormUrlEncodedBody("returnTo" -> "/admin/rounds")
    route(app, request.signedInTo(fx.cast, email).withCSRFToken).get
  }

  private def jobIds(): Seq[Long] =
    sql"SELECT id FROM job WHERE kind = ${RoundImageCheckHandler.Kind} ORDER BY id".map(_.long(1)).list()

  private def checkRound(round: Long) = s"/admin/rounds/$round/check-images"
  private val checkAll = "/admin/round-images/check"

  "repairing a round's file list [A-11]" should {

    "be queued for root only, in the round's contest, and run; back to the page it was pressed on (Matching files by default) with the filter" in {
      testDbApp { app =>
        implicit val fx: Fx = setUp()
        val (round, other) = (fx.round, fx.other)
        val r = round.getId
        val fromInfo = route(app,
          FakeRequest(POST, checkRound(r))
            .withFormUrlEncodedBody("from" -> "rules", "status" -> "active")
            .withSession(Secured.UserName -> fx.email("root"), Secured.CurrentContestId -> fx.contestId.toString)
            .withCSRFToken)
          .get
        (status(fromInfo) === SEE_OTHER) and
          // an origin still named (a page left open across the deploy): back there
          (redirectLocation(fromInfo) must beSome(s"/admin/rounds/$r/rules?status=active")) and
          (flash(fromInfo).get("success") must beSome(
            s"Repair of the round's file list queued (job ${jobIds().last})")) and
          (status(post(app, Some(fx.email("root")), checkRound(other.getId))) === SEE_OTHER) and
          (jobs() === Seq(Some(fx.contestId) -> Some(r), Some(fx.cast.other) -> Some(other.getId))) and
          (sql"SELECT DISTINCT status FROM job".map(_.string(1)).list() === List("done")) and
          // from Matching files, where the button is (design D, step 4, task 7): back there with the filter
          (redirectLocation(route(app,
            FakeRequest(POST, checkRound(r)).withFormUrlEncodedBody("from" -> "review", "type" -> "rated")
              .withSession(Secured.UserName -> fx.email("root"), Secured.CurrentContestId -> fx.contestId.toString)
              .withCSRFToken)
            .get) must beSome(s"/admin/rounds/$r/files?type=rated"))
      }
    }

    "be refused, logged, to the contest's own admin, another contest's admin, an organizer, a juror and an inactive membership" in {
      testDbApp { app =>
        implicit val fx: Fx = setUp()
        val (round, other) = (fx.round, fx.other)
        val r = round.getId
        val refused = Seq(fx.email("admin"), fx.email("other-admin"), fx.email("organizer"), fx.email("juror"),
          fx.email("inactive"))
        val (statuses, log) =
          LogCapture.everyThread.lines("security.authz")(
            refused.map(e => e -> status(post(app, Some(e), checkRound(r)))) ++
              Seq(fx.email("other-admin") -> status(post(app, Some(fx.email("other-admin")), checkRound(other.getId)))))
        forall(statuses) { case (e, s) => s aka e must_== FORBIDDEN } and
          (log.count(_.contains(s"/admin/rounds/$r/check-images")) === refused.size) and
          (jobs() must beEmpty)
      }
    }

    "answer root 404 for a missing round, and refuse anyone else before the lookup" in {
      testDbApp { app =>
        implicit val fx: Fx = setUp()
        // 99999: a round id the database never assigns (generated ids start at 1,000,000, testing practices §2.1a)
        (status(post(app, Some(fx.email("root")), checkRound(99999L))) === NOT_FOUND) and
          (status(post(app, Some(fx.email("admin")), checkRound(99999L))) === FORBIDDEN) and
          (jobs() must beEmpty)
      }
    }

    "be refused when signed out" in {
      testDbApp { app =>
        implicit val fx: Fx = setUp()
        val round = fx.round
        (status(post(app, None, checkRound(round.getId))) must not(beEqualTo(OK))) and
          (status(post(app, None, checkAll)) must not(beEqualTo(OK))) and (jobs() must beEmpty)
      }
    }

    "keep its job's status, Cancel and Retry root's: the round's contest's admin gets the 404" in {
      testDbApp { app =>
        implicit val fx: Fx = setUp()
        val round = fx.round
        val root = User.findByEmail(fx.email("root")).head
        val id = DB.localTx(implicit s =>
          JobJdbc.insert(RoundImageCheckHandler.roundJob(round.getId, fx.contestId, root), None))
        def as(email: String, method: String, path: String) = route(app,
          FakeRequest(method, path)
            .withSession(Secured.UserName -> email, Secured.CurrentContestId -> fx.contestId.toString).withCSRFToken)
          .get
        (status(as(fx.email("admin"), GET, s"/admin/jobs/$id")) === NOT_FOUND) and
          (status(as(fx.email("admin"), POST, s"/admin/jobs/$id/cancel")) === NOT_FOUND) and
          (status(as(fx.email("root"), GET, s"/admin/jobs/$id")) === OK) and
          (sql"SELECT status FROM job WHERE id = $id".map(_.string(1)).single() must beSome(
            "queued"))
      }
    }
  }

  "repairing every round's file list [A-11]" should {

    "be queued for root only, with no contest" in {
      testDbApp { app =>
        implicit val fx: Fx = setUp()
        (status(post(app, Some(fx.email("admin")), checkAll)) === FORBIDDEN) and
          (status(post(app, Some(fx.email("organizer")), checkAll)) === FORBIDDEN) and
          (status(post(app, Some(fx.email("inactive")), checkAll)) === FORBIDDEN) and
          (jobs() must beEmpty) and
          (status(post(app, Some(fx.email("root")), checkAll)) === SEE_OTHER) and
          (jobs() === Seq(None -> None))
      }
    }
  }

  "the forms [A-11]" should {

    "need the CSRF token" in {
      withCsrfApp { app =>
        implicit val fx: Fx = setUp()
        val round = fx.round
        val sessionToken = token(app)
        def send(path: String, email: String, body: (String, String)*) =
          route(app,
            FakeRequest(POST, path)
              .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", ACCEPT -> "text/html")
              .withSession(Secured.UserName -> email, Secured.CurrentContestId -> fx.contestId.toString,
                "csrfToken" -> sessionToken)
              .withFormUrlEncodedBody(body: _*))
            .get
        (status(send(checkRound(round.getId), fx.email("root"))) === FORBIDDEN) and
          (status(send(checkRound(round.getId), fx.email("root"), "csrfToken" -> "forged")) === FORBIDDEN) and
          (status(send(checkAll, fx.email("root"))) === FORBIDDEN) and
          (jobs() must beEmpty) and
          (status(send(checkRound(round.getId), fx.email("root"), "csrfToken" -> sessionToken)) === SEE_OTHER) and
          (jobs().size === 1)
      }
    }

    "show the buttons to root only: a round's on its Matching files' first tab, never on the round form nor on Round info; every round's on the rounds page" in {
      testDbApp { app =>
        implicit val fx: Fx = setUp()
        val round = fx.round
        def page(email: String, path: String) = contentAsString(route(app,
          FakeRequest(GET, path)
            .withSession(Secured.UserName -> email, Secured.CurrentContestId -> fx.contestId.toString).withCSRFToken)
          .get)
        val form = s"/admin/rounds/${round.getId}/rules"
        val info = s"/admin/rounds/${round.getId}/files?tab=dq"
        val files = s"/admin/rounds/${round.getId}/files"
        (page(fx.email("admin"), form) must not(contain(checkRound(round.getId)))) and
          (page(fx.email("root"), form) must not(contain(checkRound(round.getId)))) and
          (page(fx.email("root"), form) must not(contain("round-files-repair"))) and
          (page(fx.email("root"), info) must not(contain(checkRound(round.getId)))) and
          (page(fx.email("root"), files) must contain(s"""action="${checkRound(round.getId)}"""")) and
          (Jsoup.parse(page(fx.email("root"), files)).select("#round-files-repair-button").text() ===
            "Repair the round's file list") and
          (page(fx.email("admin"), files) must not(contain(checkRound(round.getId)))) and
          (page(fx.email("organizer"), files) must not(contain(checkRound(round.getId)))) and
          (page(fx.email("admin"), s"/admin/rounds?contestId=${fx.contestId}") must not(contain(checkAll))) and
          (page(fx.email("root"), s"/admin/rounds?contestId=${fx.contestId}") must contain(checkAll))
      }
    }
  }
}
