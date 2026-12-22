package controllers
package round.jurors

import db.scalikejdbc._
import org.intracer.wmua.Image
import org.jsoup.Jsoup
import play.api.Application
import play.api.libs.json.Json
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import services.distribution.{RoundDistributionHandler, RoundRebalanceHandler}
import services.jobs.{JobJdbc, NewJob}
import testkit.CsrfTestApp.{token, withCsrfApp}
import testkit.SignIn._
import testkit.{AppDbSpec, AuthzCast, Unique}
import testkit.{SerialGroup, TestData}

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** Adding a juror to a running or a stopped round ([[RoundJurorsController]]) and the pause its job holds,
  * through the router (jobs run inline): the add's preview on "Jurors and voting" (`?add=`, part 2 of
  * docs/plans/2026-12-04-jurors-and-voting.md), the old page's address and the POST for the round's contest's admins
  * and root only, checked in the round's contest, with the CSRF token; refusals queue nothing; the POST lands on the
  * page; the paused round's page and vote error for its jurors; Start/Stop refused while a job holds
  * the round; root's Release of a round left frozen.
  */
class RoundJurorsAuthorizationSpec extends AppDbSpec with SerialGroup {
  override protected def serialReason: String =
    "empties the tables inside an example or a fixture"

  /** The example's contests and files: the cast on the contests the database assigns (another contest's admin and
    * juror among them), and six page ids, files 1-6 (`files(0)`: file 1).
    */
  private final case class Ctx(cast: AuthzCast, files: Seq[Long]) {
    def contestId: Long = cast.contest
    def email(name: String): String = cast.email(name)
  }

  private def newCtx(): Ctx = {
    val Seq(contest, other) = newContests(2).map(_.getId)
    Ctx(
      AuthzCast(contest, other, jurors = Seq("juror", "juror2", "newjuror"), inactive = AuthzCast.Inactive.NoRole(),
        others = Seq("admin", "jury"), tag = Unique.tag()),
      Unique.pageIds(6))
  }

  /** The contest: 3 files in an open round of every file to every juror (two jurors), a contest
    * juror outside it (newjuror), an inactive member, its organizer and admin; the other contest with
    * its admin, a juror and a round; root.
    */
  private def setUp()(implicit ctx: Ctx): (Round, Round, Map[String, User]) = {
    val contestId = ctx.contestId
    TestData.insertImages(
      ctx.files.take(3).map(i => Image(i, s"File:Image$i.jpg", None, None, 640, 480, Some(s"12-345-$i"))))
    val users = ctx.cast.create().byName
    val round = TestData.insertRound(Round(None, 1, Some("R"), contestId, distribution = 0, active = true))
    TestData.addRoundUsers(round,
      Seq("juror", "juror2").map(k => RoundUser(round.getId, users(k).getId, "jury", active = true)))
    for (p <- ctx.files.take(3); k <- Seq("juror", "juror2")) TestData.insertVote(p, 0, users(k).getId, round.getId)
    val other = TestData.insertRound(Round(None, 1, Some("O"), ctx.cast.other, distribution = 0, active = true))
    TestData.addRoundUsers(other, Seq(RoundUser(other.getId, users("other-juror").getId, "jury", active = true)))
    (round, other, users)
  }

  private def request(method: String, email: Option[String], path: String, body: Seq[(String, String)])(implicit
      ctx: Ctx) =
    FakeRequest(method, path).withFormUrlEncodedBody(body: _*).signedInTo(ctx.cast, email).withCSRFToken

  private def post(app: Application, email: Option[String], path: String, body: (String, String)*)(implicit
      ctx: Ctx): Future[Result] =
    route(app, request(POST, email, path, body)).get

  private def get(app: Application, email: Option[String], path: String)(implicit ctx: Ctx): Future[Result] =
    route(app, request(GET, email, path, Nil)).get

  /** "Jurors and voting", where the add is previewed (`?add=`); the POST's address, also the old page's. */
  private def page(r: Long) = s"/admin/rounds/$r/jurors"
  private def addAt(r: Long) = s"/admin/rounds/$r/add-juror"

  private def jury(r: Long): String = {
    val rows = RoundUser.byRoundId(r)
    rows.filter(_.active).map(_.userId).sorted.mkString(",") + "|" + rows.filterNot(_.active).map(
      _.userId).sorted.mkString(",")
  }

  /** The values of the add page's juror select, in order. */
  private def options(body: String): Seq[String] = {
    val start = body.indexOf("id=\"round-juror-add-select\"")
    if (start < 0) Nil
    else """<option value="(\d*)"""".r.findAllMatchIn(body.substring(start, body.indexOf("</select>", start))).map(
      _.group(1)).toSeq
  }

  /** The rebalance jobs of the example's contests: other examples' jobs stay (testing practices §2.1a). */
  private def rebalanceJobs()(implicit ctx: Ctx): Int =
    sql"""SELECT COUNT(*) FROM job WHERE kind = ${RoundRebalanceHandler.Kind}
          AND contest_id IN (${ctx.contestId}, ${ctx.cast.other})""".map(_.int(1)).single().getOrElse(0)

  private def files(r: Long, u: User): Int =
    sql"SELECT COUNT(*) FROM vote WHERE round_id = $r AND jury_id = ${u.getId}".map(_.int(1)).single().getOrElse(0)

  /** The round paused by a rebalance as its "stop" step leaves it: frozen, the job holding its key. */
  private def pause(round: Round, by: User): Long = {
    DB.localTx { s => Round.freeze(Seq(round.getId))(s) }
    JobJdbc.insert(
      NewJob(RoundRebalanceHandler.Kind, Some(round.contestId), Some("round"), round.id,
        Some(RoundDistributionHandler.dedupeKey(round.getId)),
        params = Json.obj("roundId" -> round.getId, "add" -> by.getId),
        state = Json.obj("frozen" -> Seq(round.getId))),
      owner = None)(AutoSession)
  }

  "the add juror page" should {

    "show its contest's admin and root the contest's jurors outside the round, then the figures and the form" in {
      testDbApp { app =>
        implicit val ctx: Ctx = newCtx()
        val (round, _, users) = setUp()
        val r = round.getId
        val admin = get(app, Some(ctx.email("admin")), page(r))
        val chosen = get(app, Some(ctx.email("admin")), page(r) + s"?add=${users("newjuror").getId}")
        val root = get(app, Some(ctx.email("root")), page(r))
        (status(admin) === OK) and (contentAsString(admin) must contain(ctx.email("newjuror"))) and
          (contentAsString(admin) must not(contain(ctx.email("other-juror")))) and
          (contentAsString(admin) must not(contain("round-juror-add-form"))) and
          (status(chosen) === OK) and (contentAsString(chosen) must contain("data-files=\"3\"")) and
          (contentAsString(chosen) must contain("round-juror-add-form")) and
          (status(root) === OK)
      }
    }

    "be refused to its organizer, a juror, an inactive membership and another contest's admin; 404 for a missing round; login when signed out (the page and the old address)" in {
      testDbApp { app =>
        implicit val ctx: Ctx = newCtx()
        val (round, other, users) = setUp()
        val r = round.getId
        Seq((r: Long) => page(r) + s"?add=${users("newjuror").getId}", (r: Long) => addAt(r)).map { at =>
          (status(get(app, Some(ctx.email("organizer")), at(r))) === FORBIDDEN) and
            (status(get(app, Some(ctx.email("juror")), at(r))) === FORBIDDEN) and
            (status(get(app, Some(ctx.email("inactive")), at(r))) === FORBIDDEN) and
            (status(get(app, Some(ctx.email("other-admin")), at(r))) === FORBIDDEN) and
            // another contest's round under one's own contest
            (status(get(app, Some(ctx.email("admin")), at(other.getId))) === FORBIDDEN) and
            // 99999: a round id the database never assigns (generated ids start at 1,000,000, testing practices §2.1a)
            (status(get(app, Some(ctx.email("admin")), at(99999L))) === NOT_FOUND) and
            (status(get(app, None, at(r))) must beOneOf(SEE_OTHER, UNAUTHORIZED))
        }.reduce(_ and _)
      }
    }

    "say why a juror of another contest, a non-member, an inactive member or an active juror of the round can't be added" in {
      testDbApp { app =>
        implicit val ctx: Ctx = newCtx()
        val (round, _, users) = setUp()
        val r = round.getId
        val active = get(app, Some(ctx.email("admin")), page(r) + s"?add=${users("juror").getId}")
        (status(active) === OK) and (contentAsString(active) must contain("round-juror-add-refused")) and
          (contentAsString(active) must contain("is already an active juror of round “R”")) and
          (contentAsString(active) must not(contain("round-juror-add-form"))) and
          Seq("other-juror", "organizer", "inactive").map { k =>
            val result = get(app, Some(ctx.email("admin")), page(r) + s"?add=${users(k).getId}")
            (status(result) === OK) and (contentAsString(result) must contain("round-juror-add-refused")) and
              (contentAsString(result) must not(contain("round-juror-add-form")))
          }.reduce(_ and _)
      }
    }

    "offer only the contest's jurors outside the round, never an active or a stopped juror of the round" in {
      testDbApp { app =>
        implicit val ctx: Ctx = newCtx()
        val (round, _, users) = setUp()
        val r = round.getId
        TestData.setRoundUserActive(r, users("juror2").getId, active = false)
        val body = contentAsString(get(app, Some(ctx.email("admin")), page(r)))
        // the round's jurors are listed in its table, not offered
        (options(body) === Seq(users("newjuror").getId.toString)) and
          (body must contain(users("juror").email)) and (body must contain(users("juror2").email))
      }
    }

    "say who an active juror asked for is, with no one chosen in the select" in {
      testDbApp { app =>
        implicit val ctx: Ctx = newCtx()
        val (round, _, users) = setUp()
        val body =
          contentAsString(get(app, Some(ctx.email("admin")), page(round.getId) + s"?add=${users("juror").getId}"))
        // the placeholder chosen, not the first juror outside the round
        (options(body) === Seq("", users("newjuror").getId.toString)) and
          (body must contain("<option value=\"\" selected disabled>")) and
          (body must not(contain(s"<option value=\"${users("newjuror").getId}\" selected"))) and
          (body must contain(s"${ctx.email("juror")} is already an active juror of round “R”"))
      }
    }

    "be on Jurors and voting only: the statistics' header has its tab for its admin, and its add for nobody" in {
      testDbApp { app =>
        implicit val ctx: Ctx = newCtx()
        val (round, _, _) = setUp()
        val stat = s"/roundstat/${round.getId}"
        val admin = contentAsString(get(app, Some(ctx.email("admin")), stat))
        val organizer = contentAsString(get(app, Some(ctx.email("organizer")), stat))
        (admin must contain(s"""href="${page(round.getId)}" id="round-header-tab-jurors"""")) and
          (Seq(admin, organizer).map(_ must not(contain("round-stat-jurors"))).reduce(_ and _)) and
          (Seq(admin, organizer).map(_ must not(contain("#round-jurors-add"))).reduce(_ and _)) and
          (organizer must not(contain("round-header-tab-jurors"))) and
          (contentAsString(get(app, Some(ctx.email("admin")), page(round.getId))) must contain(
            "id=\"round-juror-add-choose\""))
      }
    }
  }

  "adding a juror (POST)" should {

    "give its contest's admin's juror the round's files, back to the page's add, and show the job in the rounds list" in {
      testDbApp { app =>
        implicit val ctx: Ctx = newCtx()
        val (round, _, users) = setUp()
        val r = round.getId
        val y = users("newjuror")
        val result = post(app, Some(ctx.email("admin")), addAt(r), "juror" -> y.getId.toString, "jury" -> jury(r))
        (status(result) === SEE_OTHER) and (redirectLocation(result) must beSome(page(r) + "#round-jurors-add")) and
          (flash(result).get("success") must beSome(contain("3"))) and (files(r, y) === 3) and
          (Round.findById(r).map(r => r.active -> r.freezeCount) must beSome(true -> 0)) and
          (RoundImageInvariants.violations(r) must beEmpty) and
          (contentAsString(get(app, Some(ctx.email("admin")), s"/admin/rounds?contestId=${ctx.contestId}")) must
            contain(s"/admin/jobs/"))
      }
    }

    "land on the page's add whatever origin is posted, keeping the Rounds page's filter, its message shown there" in {
      testDbApp { app =>
        implicit val ctx: Ctx = newCtx()
        val (round, _, users) = setUp()
        val r = round.getId
        val result = post(app, Some(ctx.email("admin")), addAt(r), "juror" -> users("newjuror").getId.toString,
          "jury" -> jury(r), "from" -> "form", "status" -> "active")
        val text = flash(result).get("success")
        val shown = route(app,
          FakeRequest(GET, page(r) + "?status=active")
            .withSession(Secured.UserName -> ctx.email("admin"), Secured.CurrentContestId -> ctx.contestId.toString)
            .withFlash("success" -> text.getOrElse("")).withCSRFToken)
          .get
        (redirectLocation(result) must beSome(page(r) + "?status=active#round-jurors-add")) and
          (text must beSome(contain("3"))) and
          (Jsoup.parse(contentAsString(shown)).select("#flash-success").text must contain("3"))
      }
    }

    "keep the filter in the preview's forms, and no origin" in {
      testDbApp { app =>
        implicit val ctx: Ctx = newCtx()
        val (round, _, users) = setUp()
        val r = round.getId
        val opened = Jsoup.parse(contentAsString(get(app, Some(ctx.email("admin")),
          page(r) + s"?add=${users("newjuror").getId}&from=form&status=active")))
        val fields = opened.select("#round-juror-add-choose input[type=hidden]").asScala.map(i =>
          i.attr("name") -> i.attr("value")).toSet
        (fields === Set("status" -> "active")) and
          (opened.getElementById("round-juror-add-form").attr("action") === addAt(r) + "?status=active") and
          (opened.select("#round-juror-add-form input[name=from]").size === 0) and
          (opened.getElementById("round-juror-add-cancel").attr("href") === page(r) + "?status=active#round-jurors-add")
      }
    }

    "be refused to its organizer, a juror, another contest's admin, with nothing queued" in {
      testDbApp { app =>
        implicit val ctx: Ctx = newCtx()
        val (round, _, users) = setUp()
        val r = round.getId
        val body = Seq("juror" -> users("newjuror").getId.toString, "jury" -> jury(r))
        Seq(ctx.email("organizer"), ctx.email("juror"), ctx.email("other-admin")).map { e =>
          status(post(app, Some(e), addAt(r), body: _*)) === FORBIDDEN
        }.reduce(_ and _) and (rebalanceJobs() === 0) and (files(r, users("newjuror")) === 0)
      }
    }

    "refuse a juror of another contest, a non-member, an inactive member, a round being set up, a changed jury" in {
      testDbApp { app =>
        implicit val ctx: Ctx = newCtx()
        val (round, _, users) = setUp()
        val r = round.getId
        val refused = Seq("other-juror", "organizer", "inactive").map { k =>
          val result =
            post(app, Some(ctx.email("admin")), addAt(r), "juror" -> users(k).getId.toString, "jury" -> jury(r))
          (status(result) === CONFLICT) and (contentAsString(result) must contain("round-juror-add-notice"))
        }.reduce(_ and _)
        val stale =
          post(app, Some(ctx.email("admin")), addAt(r), "juror" -> users("newjuror").getId.toString, "jury" -> "1|")
        status(stale) // refused for its jury before the round is set up below
        sql"UPDATE round SET distributing = 1, active = 0, status = 'draft' WHERE id = $r".update()
        val settingUp =
          post(app, Some(ctx.email("admin")), addAt(r), "juror" -> users("newjuror").getId.toString, "jury" -> jury(r))
        refused and (status(stale) === CONFLICT) and (status(settingUp) === CONFLICT) and
          (contentAsString(settingUp) must contain("is still being set up")) and (rebalanceJobs() === 0) and
          (files(r, users("newjuror")) === 0)
      }
    }

    "refuse an active juror of the round with the message, writing nothing and queueing no job" in {
      testDbApp { app =>
        implicit val ctx: Ctx = newCtx()
        val (round, _, users) = setUp()
        val r = round.getId
        val juror = users("juror")
        val shown = jury(r)
        val result = post(app, Some(ctx.email("admin")), addAt(r), "juror" -> juror.getId.toString, "jury" -> shown)
        (status(result) === CONFLICT) and (contentAsString(result) must contain("round-juror-add-notice")) and
          (contentAsString(result) must contain(s"${juror.fullname} is already an active juror of round “R”")) and
          (rebalanceJobs() === 0) and (files(r, juror) === 3) and (jury(r) === shown) and
          (Round.findById(r).map(r => r.active -> r.freezeCount) must beSome(true -> 0))
      }
    }

    "need the CSRF token" in {
      withCsrfApp { app =>
        implicit val ctx: Ctx = newCtx()
        val (round, _, users) = setUp()
        val r = round.getId
        val sessionToken = token(app)
        def send(body: (String, String)*) =
          route(app,
            FakeRequest(POST, addAt(r))
              .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", ACCEPT -> "text/html")
              .withSession(Secured.UserName -> ctx.email("admin"), Secured.CurrentContestId -> ctx.contestId.toString,
                "csrfToken" -> sessionToken)
              .withFormUrlEncodedBody(body: _*))
            .get
        val body = Seq("juror" -> users("newjuror").getId.toString, "jury" -> jury(r))
        (status(send(body: _*)) === FORBIDDEN) and (status(
          send(body :+ ("csrfToken" -> "forged"): _*)) === FORBIDDEN) and
          (rebalanceJobs() === 0) and
          (status(send(body :+ ("csrfToken" -> sessionToken): _*)) === SEE_OTHER) and (files(r, users("newjuror")) === 3)
      }
    }
  }

  "a round paused by a rebalance" should {

    "show its juror the paused page and refuse a vote with round_paused; its organizer the gallery" in {
      testDbApp { app =>
        implicit val ctx: Ctx = newCtx()
        val (round, _, users) = setUp()
        val r = round.getId
        val juror = users("juror")
        pause(round, users("newjuror"))
        val gallery = get(app, Some(ctx.email("juror")), s"/gallery/round/$r/user/${juror.getId}/page/1")
        val large = get(app, Some(ctx.email("juror")), s"/large/round/$r/user/${juror.getId}/pageid/${ctx.files.head}")
        val vote = route(app,
          FakeRequest(POST, s"/rate/round/$r/pageid/${ctx.files.head}/select/1?rates=${round.rates.id}")
            .withSession(Secured.UserName -> ctx.email("juror"), Secured.CurrentContestId -> ctx.contestId.toString)
            .withHeaders("X-Requested-With" -> "XMLHttpRequest").withCSRFToken)
          .get
        val largeJson = route(app,
          FakeRequest(GET, s"/large/round/$r/user/${juror.getId}/pageid/${ctx.files.head}")
            .withSession(Secured.UserName -> ctx.email("juror"), Secured.CurrentContestId -> ctx.contestId.toString)
            .withHeaders(ACCEPT -> "application/json", "X-Requested-With" -> "XMLHttpRequest").withCSRFToken)
          .get
        val organizer = get(app, Some(ctx.email("organizer")), s"/gallery/round/$r/user/0/page/1")
        (status(gallery) === OK) and (contentAsString(gallery) must contain("id=\"round-paused\"")) and
          (status(large) === OK) and (contentAsString(large) must contain("id=\"round-paused\"")) and
          (status(vote) === CONFLICT) and (contentAsString(vote) must contain("round_paused")) and
          (status(largeJson) === CONFLICT) and (contentAsString(largeJson) must contain("round_paused")) and
          (status(organizer) === OK) and (contentAsString(organizer) must not(contain("id=\"round-paused\""))) and
          (VoteJdbc.findBy(ctx.files.head, juror.getId, r).map(_.rate) must beSome(0))
      }
    }

    "keep the closed round's answers for a stopped juror" in {
      testDbApp { app =>
        implicit val ctx: Ctx = newCtx()
        val (round, _, users) = setUp()
        val r = round.getId
        TestData.setRoundUserActive(r, users("juror2").getId, active = false)
        pause(round, users("newjuror"))
        val vote = route(app,
          FakeRequest(POST, s"/rate/round/$r/pageid/${ctx.files.head}/select/1?rates=${round.rates.id}")
            .withSession(Secured.UserName -> ctx.email("juror2"), Secured.CurrentContestId -> ctx.contestId.toString)
            .withHeaders("X-Requested-With" -> "XMLHttpRequest").withCSRFToken)
          .get
        val gallery = get(app, Some(ctx.email("juror2")), s"/gallery/round/$r/user/${users("juror2").getId}/page/1")
        // the gallery: the juror's state page (DG7 of the support diagnostics plan), not a 403
        (status(vote) === CONFLICT) and (contentAsString(vote) must contain("round_closed")) and
          (status(gallery) === OK) and (contentAsString(gallery) must contain("data-reason=\"juror_stopped\""))
      }
    }

    "refuse Pause/Resume of its jurors while the job holds the round" in {
      testDbApp { app =>
        implicit val ctx: Ctx = newCtx()
        val (round, _, users) = setUp()
        val r = round.getId
        pause(round, users("newjuror"))
        val result = post(app, Some(ctx.email("admin")), "/round/setrounduser",
          "currentId" -> users("juror").getId.toString, "parentId" -> r.toString, "setActive" -> "false")
        (status(result) === SEE_OTHER) and (flash(result).get("error") must beSome) and
          (RoundUser.byRoundId(r).find(_.userId == users("juror").getId).map(_.active) must beSome(true))
      }
    }
  }

  "a round left frozen with no job" should {

    "be flagged on the rounds list, and released by root only, back to active" in {
      testDbApp { app =>
        implicit val ctx: Ctx = newCtx()
        val (round, _, _) = setUp()
        val r = round.getId
        DB.localTx { s => Round.freeze(Seq(r))(s) }
        val list = contentAsString(get(app, Some(ctx.email("root")), s"/admin/rounds?contestId=${ctx.contestId}"))
        val byAdmin = post(app, Some(ctx.email("admin")), s"/admin/rounds/$r/release-freeze")
        status(byAdmin) // the refusal answered before the round is read
        val stillFrozen = Round.findById(r).map(_.freezeCount)
        val byRoot = post(app, Some(ctx.email("root")), s"/admin/rounds/$r/release-freeze")
        (list must contain("round-left-frozen")) and (list must contain(s"/admin/rounds/$r/release-freeze")) and
          (status(byAdmin) === FORBIDDEN) and (stillFrozen must beSome(1)) and
          (status(byRoot) === SEE_OTHER) and
          (Round.findById(r).map(r => r.active -> r.freezeCount) must beSome(true -> 0))
      }
    }
  }

  /** A round of one juror per file (N = 1) in contest 10: files 1-3 the juror's, 4-6 juror2's
    * (the files of [[setUp]], three more).
    */
  private def roundOfOne(users: Map[String, User])(implicit ctx: Ctx): Round = {
    TestData.insertImages(
      ctx.files.drop(3).map(i => Image(i, s"File:Image$i.jpg", None, None, 640, 480, Some(s"12-345-$i"))))
    val round = TestData.insertRound(Round(None, 2, Some("N1"), ctx.contestId, distribution = 1, active = true))
    TestData.addRoundUsers(round,
      Seq("juror", "juror2").map(k => RoundUser(round.getId, users(k).getId, "jury", active = true)))
    ctx.files.take(3).foreach(p => TestData.insertVote(p, 0, users("juror").getId, round.getId))
    ctx.files.drop(3).foreach(p => TestData.insertVote(p, 0, users("juror2").getId, round.getId))
    round
  }

  "adding a juror to a round of N jurors per file" should {

    "show the donors ticked and the shares, and move the ticked donors' unrated files" in {
      testDbApp { app =>
        implicit val ctx: Ctx = newCtx()
        val (_, _, users) = setUp()
        val round = roundOfOne(users)
        val r = round.getId
        val y = users("newjuror")
        val shown = get(app, Some(ctx.email("admin")), page(r) + s"?add=${y.getId}")
        val body = contentAsString(shown)
        val result = post(app, Some(ctx.email("admin")), addAt(r), "juror" -> y.getId.toString, "jury" -> jury(r),
          "donor[]" -> users("juror").getId.toString, "donor[]" -> users("juror2").getId.toString)
        (status(shown) === OK) and (body must contain("name=\"donor\"")) and (body must contain("data-files=\"2\"")) and
          (body must contain("name=\"donor[]\"")) and
          (status(result) === SEE_OTHER) and (files(r, y) === 2) and (files(r, users("juror")) === 2) and
          (files(r, users("juror2")) === 2) and (RoundImageInvariants.violations(r) must beEmpty)
      }
    }

    "refuse a ticked donor who isn't a juror of the round, with nothing queued" in {
      testDbApp { app =>
        implicit val ctx: Ctx = newCtx()
        val (_, _, users) = setUp()
        val round = roundOfOne(users)
        val r = round.getId
        val result = post(app, Some(ctx.email("admin")), addAt(r), "juror" -> users("newjuror").getId.toString,
          "jury" -> jury(r), "donor[]" -> users("organizer").getId.toString)
        (status(result) === CONFLICT) and (rebalanceJobs() === 0)
      }
    }

    "offer a paused juror's Resume with a fair share to the round's admin only, on Jurors and voting" in {
      testDbApp { app =>
        implicit val ctx: Ctx = newCtx()
        val (round, _, users) = setUp()
        val r = round.getId
        TestData.setRoundUserActive(r, users("juror2").getId, active = false)
        val link = page(r) + s"?add=${users("juror2").getId}"
        val stat = s"/roundstat/$r"
        // on Jurors and voting, the page its admin opens; never on the statistics
        (contentAsString(get(app, Some(ctx.email("admin")), page(r))) must contain(link)) and
          (contentAsString(get(app, Some(ctx.email("admin")), stat)) must not(contain(link))) and
          (contentAsString(get(app, Some(ctx.email("organizer")), stat)) must not(contain(link))) and
          (status(get(app, Some(ctx.email("organizer")), page(r))) === FORBIDDEN) and
          (contentAsString(get(app, Some(ctx.email("admin")), link)) must contain("round-juror-add-restart"))
      }
    }

    "show the paused juror of the table's link as the page's subject, and resume them with restart" in {
      testDbApp { app =>
        implicit val ctx: Ctx = newCtx()
        val (round, _, users) = setUp()
        val r = round.getId
        val stopped = users("juror2")
        TestData.setRoundUserActive(r, stopped.getId, active = false)
        // juror2 lacks file 3: the restart gives it
        sql"DELETE FROM vote WHERE round_id = $r AND jury_id = ${stopped.getId} AND page_id = ${ctx.files(2)}".update()
        val body = contentAsString(get(app, Some(ctx.email("admin")), page(r) + s"?add=${stopped.getId}"))
        val tampered =
          post(app, Some(ctx.email("admin")), addAt(r), "juror" -> stopped.getId.toString, "jury" -> jury(r))
        val tamperedBody = contentAsString(tampered)
        val jobsAfterTamper = rebalanceJobs()
        val restarted =
          post(app, Some(ctx.email("admin")), addAt(r), "juror" -> stopped.getId.toString, "jury" -> jury(r),
            "restart" -> "true")
        (body must contain(s"id=\"round-juror-add-subject\" data-juror=\"${stopped.getId}\"")) and
          (body must not(contain("id=\"round-juror-add-select\""))) and
          (body must contain("name=\"restart\" value=\"true\"")) and (body must contain("round-juror-add-form")) and
          (status(tampered) === CONFLICT) and (tamperedBody must contain(
            s"${ctx.email("juror2")} is paused in round “R”")) and
          (jobsAfterTamper === 0) and
          (status(restarted) === SEE_OTHER) and (files(r, stopped) === 3) and
          (RoundUser.byRoundId(r).find(_.userId == stopped.getId).map(_.active) must beSome(true))
      }
    }
  }

  // ── offered == allowed (D3 revised 2026-11-25: running and stopped rounds) ───

  /** A state of the round the statistics are shown for, set on the fixture's round (`legacy`: another
    * round, with votes and no round_user rows), and who acts on it.
    */
  /** `actor`: the cast's account of that name. */
  private case class Case(name: String, offered: Boolean, pageAllows: Boolean, actor: String = "admin",
      legacy: Boolean = false)(val set: (Round, Map[String, User]) => Unit)

  private def freeze(r: Long): Unit = DB.localTx { s => Round.freeze(Seq(r))(s) }

  private val cases = Seq(
    Case("running", offered = true, pageAllows = true)((_, _) => ()),
    Case("stopped", offered = true, pageAllows = true)((r, _) => TestData.setRoundActive(r.getId, active = false)),
    Case("being created", offered = false, pageAllows = false)((r, _) =>
      sql"UPDATE round SET distributing = 1, active = 0, status = 'draft' WHERE id = ${r.getId}".update()),
    // the plan's allowed exception: the page and the POST add the round_user row only; not linked (its
    // jurors are chosen on the jurors form)
    Case("held in review", offered = false, pageAllows = true)((r, _) =>
      sql"UPDATE round SET distributing = 1, active = 0, status = 'paused' WHERE id = ${r.getId}".update()),
    Case("running, frozen by another job", offered = false, pageAllows = false)((r, _) => freeze(r.getId)),
    Case("stopped, frozen by another job", offered = false, pageAllows = false)((r, _) => {
      TestData.setRoundActive(r.getId, active = false); freeze(r.getId)
    }),
    Case("holding a queued job's key", offered = false, pageAllows = false)((r, _) =>
      JobJdbc.insert(
        NewJob(RoundDistributionHandler.Kind, Some(r.contestId), Some("round"), r.id,
          Some(RoundDistributionHandler.dedupeKey(r.getId))),
        owner = None)(AutoSession)),
    Case("legacy", offered = false, pageAllows = false, legacy = true)((_, _) => ()),
    // root reaches a retired contest's round; its admins get the 403 page
    Case("a retired contest's, stopped", offered = false, pageAllows = false, actor = "root")((r, _) => {
      TestData.setRoundActive(r.getId, active = false)
      sql"UPDATE contest_jury SET retired_at = NOW(3) WHERE id = ${r.contestId}".update()
    })
  )

  "Add juror… and Resume and give a fair share…" should {

    "be offered on Jurors and voting exactly when the page and its POST take the juror (but the review exception), alike, and never on the statistics" in {
      testDbApp { app =>
        cases.map { c =>
          SharedPlayApp.truncateAll()
          implicit val ctx: Ctx = newCtx()
          val (fixture, _, users) = setUp()
          val round =
            if (!c.legacy) fixture
            else {
              val legacy =
                TestData.insertRound(Round(None, 2, Some("Legacy"), ctx.contestId, distribution = 0, active = true))
              TestData.insertVote(ctx.files.head, 0, users("juror").getId, legacy.getId)
              legacy
            }
          val r = round.getId
          // a paused juror of the round, whose row offers "Resume and give a fair share…"
          if (!c.legacy) TestData.setRoundUserActive(r, users("juror2").getId, active = false)
          c.set(round, users)
          val actor = Some(ctx.email(c.actor))
          val stat = get(app, actor, s"/roundstat/$r")
          val statBody = contentAsString(stat)
          // the page as opened, no choice: Add juror… under the table, a paused juror's Resume and give a fair share…
          val plainPage = contentAsString(get(app, actor, page(r)))
          val addPage = contentAsString(get(app, actor, page(r) + s"?add=${users("newjuror").getId}"))
          // the page of a round held in review is its jurors form: no add there (RoundActions: hidden), the POST takes it
          val pageShows = c.pageAllows && !c.name.contains("review")
          val restartPage = contentAsString(get(app, actor, page(r) + s"?add=${users("juror2").getId}"))
          val activeBefore = Round.findById(r).map(_.active)
          val result = post(app, actor, addAt(r), "juror" -> users("newjuror").getId.toString, "jury" -> jury(r))
          val allowedByPost = status(result) == SEE_OTHER
          def allowedByPage(body: String) =
            body.contains("round-juror-add-form") && !body.contains("round-juror-add-refused")
          (status(stat) aka s"${c.name}: statistics" must_== OK) and
            (plainPage.contains(
              "id=\"round-juror-add-choose\"") aka s"${c.name}: Add juror… offered" must_== c.offered) and
            (plainPage.contains("round-juror-share") aka s"${c.name}: Resume and give a fair share… offered" must_==
              (c.offered && !c.legacy)) and
            // the statistics link neither (part 2 of docs/plans/2026-12-04-jurors-and-voting.md)
            (statBody.contains("round-juror-add-link") aka s"${c.name}: Add juror… on the statistics" must beFalse) and
            (statBody.contains(
              "round-juror-share") aka s"${c.name}: Resume and give a fair share… on the statistics" must beFalse) and
            (allowedByPage(addPage) aka s"${c.name}: the page's add takes the juror" must_== pageShows) and
            (allowedByPost aka s"${c.name}: the POST takes the juror (${status(result)})" must_== c.pageAllows) and
            (status(result) aka s"${c.name}: a refused POST" must beOneOf(SEE_OTHER, CONFLICT)) and
            // the stopped juror's own page: the same answer (none in a legacy round)
            ((c.legacy || allowedByPage(
              restartPage) == pageShows) aka s"${c.name}: the restart's preview" must beTrue) and
            // added to a round held in review: back on its page, its jurors form
            ((!c.name.contains("review") || redirectLocation(result).contains(
              page(r))) aka s"${c.name}: lands on the page" must beTrue) and
            // the round's own state is left as it was: a stopped round stays stopped, a running one running
            (Round.findById(r).map(_.active) aka s"${c.name}: the round's active flag" must_== activeBefore) and
            (rebalanceJobs() aka s"${c.name}: jobs queued" must_== (if (allowedByPost && !c.name.contains("review")) 1
                                                                    else 0))
        }.reduce(_ and _)
      }
    }

    "name the rounds created from it, linked, as information; none for a round with none or only a cancelled one" in {
      testDbApp { app =>
        implicit val ctx: Ctx = newCtx()
        val (round, _, users) = setUp()
        val r = round.getId
        TestData.setRoundUserActive(r, users("juror2").getId, active = false)
        def pages() = Seq(page(r) + s"?add=${users("newjuror").getId}", page(r) + s"?add=${users("juror2").getId}")
          .map(p => contentAsString(get(app, Some(ctx.email("admin")), p)))
        // a cancelled creation from it doesn't count
        val cancelled = TestData.insertRound(Round(None, 2, Some("Gone"), ctx.contestId, previous = Some(r.toString)))
        sql"UPDATE round SET status = ${Round.Status.Cancelled}, distributing = 1 WHERE id = ${cancelled.getId}".update()
        val none = pages()
        val semi = TestData.insertRound(Round(None, 3, Some("Semi-final"), ctx.contestId, previous = Some(r.toString)))
        val other = TestData.insertRound(Round(None, 4, None, ctx.contestId, previous = Some(s"${r},${semi.getId}")))
        val two = pages()
        // a juror's row in round 3, so that its add is offered (no rows: a legacy round, refused)
        TestData.addRoundUsers(semi, Seq(RoundUser(semi.getId, users("juror").getId, "jury", active = true)))
        val semiPages =
          Seq(contentAsString(get(app, Some(ctx.email("admin")), page(semi.getId) + s"?add=${users("newjuror").getId}")))
        none.map(b => b must not(contain("round-juror-add-next"))).reduce(_ and _) and
          two.map { b =>
            (b must contain("id=\"round-juror-add-next\"")) and (b must contain("Created from this round:")) and
              (b must contain(
                s"""href="/roundstat/${semi.getId}" data-round="${semi.getId}">Round “Semi-final”</a>""")) and
              (b must contain(s"""href="/roundstat/${other.getId}" data-round="${other.getId}">Round 4</a>""")) and
              (b must not(contain(s"""/roundstat/${cancelled.getId}""""))) and
              (b must contain("files are distributed again")) and
              (b must contain("<p class=\"text-muted\" id=\"round-juror-add-next\">"))
          }.reduce(_ and _) and
          // round 3 has round 4 created from it too (in the line itself: the round's frame's bar of rounds lists every
          // round of the contest)
          {
            val next = Jsoup.parse(semiPages.head).select("#round-juror-add-next [data-round]").asScala.map(
              _.attr("data-round")).toSeq
            (next must contain(other.getId.toString)) and (next must not(contain(semi.getId.toString)))
          }
      }
    }

    "keep a stopped round closed for its jurors while a juror is added: round_closed, never round_paused" in {
      testDbApp { app =>
        implicit val ctx: Ctx = newCtx()
        val (round, _, users) = setUp()
        val r = round.getId
        val juror = users("juror")
        TestData.setRoundActive(r, active = false)
        pause(round, users("newjuror"))
        val vote = route(app,
          FakeRequest(POST, s"/rate/round/$r/pageid/${ctx.files.head}/select/1?rates=${round.rates.id}")
            .withSession(Secured.UserName -> ctx.email("juror"), Secured.CurrentContestId -> ctx.contestId.toString)
            .withHeaders("X-Requested-With" -> "XMLHttpRequest").withCSRFToken)
          .get
        val largeJson = route(app,
          FakeRequest(GET, s"/large/round/$r/user/${juror.getId}/pageid/${ctx.files.head}")
            .withSession(Secured.UserName -> ctx.email("juror"), Secured.CurrentContestId -> ctx.contestId.toString)
            .withHeaders(ACCEPT -> "application/json", "X-Requested-With" -> "XMLHttpRequest").withCSRFToken)
          .get
        val gallery = get(app, Some(ctx.email("juror")), s"/gallery/round/$r/user/${juror.getId}/page/1")
        (status(vote) === CONFLICT) and (contentAsString(vote) must contain("round_closed")) and
          (contentAsString(vote) must not(contain("round_paused"))) and
          (contentAsString(largeJson) must not(contain("round_paused"))) and
          (status(gallery) === OK) and (contentAsString(gallery) must contain("data-reason=\"round_stopped\"")) and
          (contentAsString(gallery) must not(contain("id=\"round-paused\""))) and
          (VoteJdbc.findBy(ctx.files.head, juror.getId, r).map(_.rate) must beSome(0))
      }
    }

    "add a juror to a stopped round through the POST, the round staying stopped, with no warning" in {
      testDbApp { app =>
        implicit val ctx: Ctx = newCtx()
        val (round, _, users) = setUp()
        val r = round.getId
        val y = users("newjuror")
        TestData.setRoundActive(r, active = false)
        val shown = contentAsString(get(app, Some(ctx.email("admin")), page(r) + s"?add=${y.getId}"))
        val result = post(app, Some(ctx.email("admin")), addAt(r), "juror" -> y.getId.toString, "jury" -> jury(r))
        (shown must contain("id=\"round-juror-add-stopped\"")) and (shown must not(
          contain("id=\"round-juror-add-pause\""))) and
          (status(result) === SEE_OTHER) and (flash(result).get("success") must beSome(contain("3"))) and
          (flash(result).get(RoundController.WarningFlash) must beNone) and (files(r, y) === 3) and
          (Round.findById(r).map(r => (r.active, r.freezeCount)) must beSome((false, 0))) and
          (RoundUser.byRoundId(r).find(_.userId == y.getId).map(_.active) must beSome(true)) and
          (RoundImageInvariants.violations(r) must beEmpty)
      }
    }

    "be refused on a stopped round to its organizer, a juror and another contest's admin, with nothing queued or linked" in {
      testDbApp { app =>
        implicit val ctx: Ctx = newCtx()
        val (round, _, users) = setUp()
        val r = round.getId
        TestData.setRoundActive(r, active = false)
        TestData.setRoundUserActive(r, users("juror2").getId, active = false)
        val body = Seq("juror" -> users("newjuror").getId.toString, "jury" -> jury(r))
        Seq(ctx.email("organizer"), ctx.email("juror"), ctx.email("other-admin")).map { e =>
          (status(get(app, Some(e), page(r))) aka s"$e: page" must_== FORBIDDEN) and
            (status(
              get(app, Some(e),
                page(r) + s"?add=${users("juror2").getId}")) aka s"$e: restart page" must_== FORBIDDEN) and
            (status(post(app, Some(e), addAt(r), body: _*)) aka s"$e: POST" must_== FORBIDDEN)
        }.reduce(_ and _) and
          (contentAsString(get(app, Some(ctx.email("organizer")), s"/roundstat/$r")) must not(
            contain("#round-jurors-add"))) and
          (rebalanceJobs() === 0) and (files(r, users("newjuror")) === 0) and
          (Round.findById(r).map(_.active) must beSome(false))
      }
    }
  }
}
