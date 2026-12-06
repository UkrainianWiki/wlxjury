package controllers

import controllers.CsrfTestApp.{token, withCsrfApp}
import db.scalikejdbc._
import org.intracer.wmua.Image
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.{FakeRequest, PlaySpecification}
import scalikejdbc._
import services.distribution.RoundImageCheckHandler

import scala.concurrent.Future

/** Queuing round_image_check jobs, the repair of a round's file list: a round's and every round's by root only (the
  * maintainer's decision of 2026-12-02); refused to the round's contest's own admin, another contest's admin, an
  * organizer, a juror, an inactive membership, the signed out, and without the CSRF token, each refusal logged on
  * `security.authz`. Nothing is queued when refused. The round's job's status and controls are root's too; the button
  * is on Matching files' first tab for root only (design D, step 4, task 7; on Round info before), never on the round
  * form nor on Round info.
  */
class RoundImageCheckAuthorizationSpec extends PlaySpecification with PlayTestDb {

  sequential

  private val contestId = 10L

  private def member(email: String, role: String, contest: Long = contestId): User =
    User.create(User(email, email, None, Set(role), Some(services.PasswordHasher.default.hash("secret")), Some(contest)))

  /** Contest 10 with a round of two files, its juror, organizer, admin and an inactive member (role "no"); contest 20
    * with its own admin and round; root.
    */
  private def setUp(): (Round, Round) = {
    createContests(contestId, 20)
    imageDao.batchInsert(Seq(1L, 2L).map(i => Image(i, s"File:Image$i.jpg", None, None, 640, 480, Some(s"12-345-$i"))))
    val juror = member("juror@example.com", "jury")
    member("organizer@example.com", "organizer")
    member("admin@example.com", "admin")
    member("inactive@example.com", "no")
    member("other-admin@example.com", "admin", contest = 20)
    User.create(User("root@example.com", "root@example.com", None, Set(User.ROOT_ROLE), Some("hash")))
    val round = roundDao.create(Round(None, 1, Some("R"), contestId, active = true))
    val other = roundDao.create(Round(None, 1, Some("O"), 20, active = true))
    Seq(1L, 2L).foreach(p => VoteJdbc.create(p, 0, juror.getId, round.getId))
    (round, other)
  }

  private def jobs(): Seq[(Option[Long], Option[Long])] = DB.readOnly { implicit s =>
    sql"SELECT contest_id, subject_id FROM job WHERE kind = ${RoundImageCheckHandler.Kind} ORDER BY id"
      .map(rs => rs.longOpt(1) -> rs.longOpt(2)).list()
  }

  /** A signed-in POST, in the user's own contest (another contest's admin's is 20). */
  private def post(app: Application, email: Option[String], path: String): Future[Result] = {
    val request = FakeRequest(POST, path).withFormUrlEncodedBody("returnTo" -> "/admin/rounds")
    val contest = if (email.exists(_.startsWith("other-"))) 20L else contestId
    route(app, email.fold(request)(e => request.withSession(Secured.UserName -> e, Secured.CurrentContestId -> contest.toString))
      .withCSRFToken).get
  }

  private def jobIds(): Seq[Long] = DB.readOnly { implicit s =>
    sql"SELECT id FROM job WHERE kind = ${RoundImageCheckHandler.Kind} ORDER BY id".map(_.long(1)).list()
  }

  private def checkRound(round: Long) = s"/admin/rounds/$round/check-images"
  private val checkAll = "/admin/round-images/check"

  /** `f`'s result and the denials logged on security.authz meanwhile. */
  private def withAuthzLog[T](f: => T): (T, Seq[String]) = {
    val logger = org.slf4j.LoggerFactory.getLogger("security.authz").asInstanceOf[ch.qos.logback.classic.Logger]
    val appender = new ch.qos.logback.core.read.ListAppender[ch.qos.logback.classic.spi.ILoggingEvent]
    appender.start()
    logger.addAppender(appender)
    try {
      val result = f
      import scala.jdk.CollectionConverters._
      (result, appender.list.asScala.toSeq.map(_.getFormattedMessage))
    } finally logger.detachAppender(appender)
  }

  "repairing a round's file list [A-11]" should {

    "be queued for root only, in the round's contest, and run; back to the page it was pressed on (Matching files by default) with the filter" in {
      testDbApp { app =>
        val (round, other) = setUp()
        val r = round.getId
        val fromInfo = route(app, FakeRequest(POST, checkRound(r))
          .withFormUrlEncodedBody("from" -> "info", "status" -> "active")
          .withSession(Secured.UserName -> "root@example.com", Secured.CurrentContestId -> contestId.toString)
          .withCSRFToken).get
        (status(fromInfo) === SEE_OTHER) and
          // an origin still named (a page left open across the deploy): back there
          (redirectLocation(fromInfo) must beSome(s"/admin/rounds/$r/info?status=active")) and
          (flash(fromInfo).get("success") must beSome(s"Repair of the round's file list queued (job ${jobIds().last})")) and
          (status(post(app, Some("root@example.com"), checkRound(other.getId))) === SEE_OTHER) and
          (jobs() === Seq(Some(contestId) -> Some(r), Some(20L) -> Some(other.getId))) and
          (DB.readOnly(implicit s => sql"SELECT DISTINCT status FROM job".map(_.string(1)).list()) === List("done")) and
          // from Matching files, where the button is (design D, step 4, task 7): back there with the filter
          (redirectLocation(route(app, FakeRequest(POST, checkRound(r)).withFormUrlEncodedBody("from" -> "review", "type" -> "rated")
            .withSession(Secured.UserName -> "root@example.com", Secured.CurrentContestId -> contestId.toString)
            .withCSRFToken).get) must beSome(s"/admin/rounds/$r/files?type=rated"))
      }
    }

    "be refused, logged, to the contest's own admin, another contest's admin, an organizer, a juror and an inactive membership" in {
      testDbApp { app =>
        val (round, other) = setUp()
        val r = round.getId
        val refused = Seq("admin@example.com", "other-admin@example.com", "organizer@example.com", "juror@example.com",
          "inactive@example.com")
        val (statuses, log) = withAuthzLog(refused.map(e => e -> status(post(app, Some(e), checkRound(r)))) ++
          Seq("other-admin@example.com" -> status(post(app, Some("other-admin@example.com"), checkRound(other.getId)))))
        forall(statuses) { case (e, s) => s aka e must_== FORBIDDEN } and
          (log.count(_.contains(s"/admin/rounds/$r/check-images")) === refused.size) and
          (jobs() must beEmpty)
      }
    }

    "answer root 404 for a missing round, and refuse anyone else before the lookup" in {
      testDbApp { app =>
        setUp()
        (status(post(app, Some("root@example.com"), checkRound(99999L))) === NOT_FOUND) and
          (status(post(app, Some("admin@example.com"), checkRound(99999L))) === FORBIDDEN) and
          (jobs() must beEmpty)
      }
    }

    "be refused when signed out" in {
      testDbApp { app =>
        val (round, _) = setUp()
        (status(post(app, None, checkRound(round.getId))) must not(beEqualTo(OK))) and
          (status(post(app, None, checkAll)) must not(beEqualTo(OK))) and (jobs() must beEmpty)
      }
    }

    "keep its job's status, Cancel and Retry root's: the round's contest's admin gets the 404" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val root = User.findByEmail("root@example.com").head
        val id = DB.localTx(implicit s => services.jobs.JobJdbc.insert(RoundImageCheckHandler.roundJob(round.getId, contestId, root), None))
        def as(email: String, method: String, path: String) = route(app, FakeRequest(method, path)
          .withSession(Secured.UserName -> email, Secured.CurrentContestId -> contestId.toString).withCSRFToken).get
        (status(as("admin@example.com", GET, s"/admin/jobs/$id")) === NOT_FOUND) and
          (status(as("admin@example.com", POST, s"/admin/jobs/$id/cancel")) === NOT_FOUND) and
          (status(as("root@example.com", GET, s"/admin/jobs/$id")) === OK) and
          (DB.readOnly(implicit s => sql"SELECT status FROM job WHERE id = $id".map(_.string(1)).single()) must beSome("queued"))
      }
    }
  }

  "repairing every round's file list [A-11]" should {

    "be queued for root only, with no contest" in {
      testDbApp { app =>
        setUp()
        (status(post(app, Some("admin@example.com"), checkAll)) === FORBIDDEN) and
          (status(post(app, Some("organizer@example.com"), checkAll)) === FORBIDDEN) and
          (status(post(app, Some("inactive@example.com"), checkAll)) === FORBIDDEN) and
          (jobs() must beEmpty) and
          (status(post(app, Some("root@example.com"), checkAll)) === SEE_OTHER) and
          (jobs() === Seq(None -> None))
      }
    }
  }

  "the forms [A-11]" should {

    "need the CSRF token" in {
      withCsrfApp { app =>
        val (round, _) = setUp()
        val sessionToken = token(app)
        def send(path: String, email: String, body: (String, String)*) =
          route(app, FakeRequest(POST, path)
            .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", ACCEPT -> "text/html")
            .withSession(Secured.UserName -> email, Secured.CurrentContestId -> contestId.toString, "csrfToken" -> sessionToken)
            .withFormUrlEncodedBody(body: _*)).get
        (status(send(checkRound(round.getId), "root@example.com")) === FORBIDDEN) and
          (status(send(checkRound(round.getId), "root@example.com", "csrfToken" -> "forged")) === FORBIDDEN) and
          (status(send(checkAll, "root@example.com")) === FORBIDDEN) and
          (jobs() must beEmpty) and
          (status(send(checkRound(round.getId), "root@example.com", "csrfToken" -> sessionToken)) === SEE_OTHER) and
          (jobs().size === 1)
      }
    }

    "show the buttons to root only: a round's on its Matching files' first tab, never on the round form nor on Round info; every round's on the rounds page" in {
      testDbApp { app =>
        val (round, _) = setUp()
        def page(email: String, path: String) = contentAsString(route(app, FakeRequest(GET, path)
          .withSession(Secured.UserName -> email, Secured.CurrentContestId -> contestId.toString).withCSRFToken).get)
        val form = s"/admin/rounds/edit?contestId=$contestId&id=${round.getId}"
        val info = s"/admin/rounds/${round.getId}/info"
        val files = s"/admin/rounds/${round.getId}/files"
        (page("admin@example.com", form) must not(contain(checkRound(round.getId)))) and
          (page("root@example.com", form) must not(contain(checkRound(round.getId)))) and
          (page("root@example.com", form) must not(contain("round-files-repair"))) and
          (page("root@example.com", info) must not(contain(checkRound(round.getId)))) and
          (page("root@example.com", files) must contain(s"""action="${checkRound(round.getId)}"""")) and
          (org.jsoup.Jsoup.parse(page("root@example.com", files)).select("#round-files-repair-button").text() ===
            "Repair the round's file list") and
          (page("admin@example.com", files) must not(contain(checkRound(round.getId)))) and
          (page("organizer@example.com", files) must not(contain(checkRound(round.getId)))) and
          (page("admin@example.com", s"/admin/rounds?contestId=$contestId") must not(contain(checkAll))) and
          (page("root@example.com", s"/admin/rounds?contestId=$contestId") must contain(checkAll))
      }
    }
  }
}
