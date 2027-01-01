package controllers
package round.jurors

import db.scalikejdbc._
import org.jsoup.Jsoup
import play.api.Application
import play.api.libs.json.Json
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import services.distribution.{ReassignState, RoundDistributionHandler}
import services.distribution.{RoundReassign, RoundRebalanceHandler}
import services.jobs.{JobError, JobJdbc, JobStatus, NewJob, Progress}
import testkit.CsrfTestApp.{token, withCsrfApp}
import testkit.SignIn._
import testkit.TestData
import testkit.TestData.member
import testkit.{AuthzCast, ScopedAppDbSpec, Unique}
import ua.org.wikimedia.wlx.jury.Image

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** Reassigning a juror's unrated files (its preview on "Jurors and voting", `?reassign=`, part 2 of
  * docs/plans/2026-12-04-jurors-and-voting.md; [[RetiredRoundPages.reassignJuror]], the old page's address, and
  * [[RoundJurorsController.reassign]], round-editing plan §7 and §9), through the router (jobs run
  * inline): the round's contest's admins and root only, checked in the round's contest without
  * switching it, a juror not in the round 404, receivers validated with nothing queued, a round not
  * running refused, the CSRF token; the POST lands on the page; the jurors' table's link on the page (never on the
  * round's statistics, which show the waiting count), the round form's tick.
  */
class RoundReassignAuthorizationSpec extends ScopedAppDbSpec {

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

  /** The contest: an open round of one juror per file: files 1-3 the juror's, 4-6 juror2's; an inactive
    * member in the round with no files; a contest juror outside it; its organizer and admin. The other contest
    * with its admin, a juror and a round of theirs. Root.
    */
  private def setUp()(implicit ctx: Ctx): (Round, Round, Map[String, User]) = {
    val contestId = ctx.contestId
    TestData.insertImages(ctx.files.map(i => Image(i, s"File:Image$i.jpg", None, None, 640, 480, Some(s"12-345-$i"))))
    val users = ctx.cast.create().byName
    val round = TestData.insertRound(Round(None, 1, Some("R"), contestId, distribution = 1, active = true))
    TestData.addRoundUsers(round,
      Seq("juror", "juror2", "inactive").map(k => RoundUser(round.getId, users(k).getId, "jury", active = true)))
    ctx.files.take(3).foreach(p => TestData.insertVote(p, 0, users("juror").getId, round.getId))
    ctx.files.drop(3).foreach(p => TestData.insertVote(p, 0, users("juror2").getId, round.getId))
    val other = TestData.insertRound(Round(None, 1, Some("O"), ctx.cast.other, distribution = 1, active = true))
    TestData.addRoundUsers(other, Seq(RoundUser(other.getId, users("other-juror").getId, "jury", active = true)))
    TestData.insertVote(ctx.files.head, 0, users("other-juror").getId, other.getId)
    (round, other, users)
  }

  private def request(method: String, email: Option[String], path: String, body: Seq[(String, String)],
      contest: Option[Long] = None)(implicit ctx: Ctx) =
    FakeRequest(method, path).withFormUrlEncodedBody(body: _*).signedInTo(ctx.cast, email, contest).withCSRFToken

  private def post(app: Application, email: Option[String], path: String, body: (String, String)*)(implicit
      ctx: Ctx): Future[Result] =
    route(app, request(POST, email, path, body)).get

  private def get(app: Application, email: Option[String], path: String)(implicit ctx: Ctx): Future[Result] =
    route(app, request(GET, email, path, Nil)).get

  /** The POST's address, also the old page's. */
  private def path(r: Long) = s"/admin/rounds/$r/reassign-juror"

  /** "Jurors and voting" with the juror's reassign previewed. */
  private def jurorsPage(r: Long) = s"/admin/rounds/$r/jurors"
  private def page(r: Long, juror: User) = s"${jurorsPage(r)}?reassign=${juror.getId}"

  private def jury(r: Long): String = {
    val rows = RoundUser.byRoundId(r)
    rows.filter(_.active).map(_.userId).sorted.mkString(",") + "|" + rows.filterNot(_.active).map(
      _.userId).sorted.mkString(",")
  }

  /** The rebalance jobs of the example's contests: other examples' jobs stay (testing practices §2.1a). */
  private def rebalanceJobs()(implicit ctx: Ctx): Int =
    sql"""SELECT COUNT(*) FROM job WHERE kind = ${RoundRebalanceHandler.Kind}
          AND contest_id IN (${ctx.contestId}, ${ctx.cast.other})""".map(_.int(1)).single().getOrElse(0)

  private def files(r: Long, u: User): Int =
    sql"SELECT COUNT(*) FROM vote WHERE round_id = $r AND jury_id = ${u.getId}".map(_.int(1)).single().getOrElse(0)

  private def active(r: Long, u: User): Option[Boolean] = RoundUser.byRoundId(r).find(_.userId == u.getId).map(_.active)

  /** A running round `number` of the contest with each file to `distribution` jurors (0: every juror): the
    * juror, active with unrated files 1 and 2, and `others` (key -> active) with no file.
    */
  private def lone(users: Map[String, User], number: Int, distribution: Int, others: (String, Boolean)*)(implicit
      ctx: Ctx): Long = {
    val rd =
      TestData.insertRound(
        Round(None, number, Some(s"R$number"), ctx.contestId, distribution = distribution, active = true))
    TestData.addRoundUsers(rd,
      RoundUser(rd.getId, users("juror").getId, "jury", active = true) +:
        others.map { case (k, on) => RoundUser(rd.getId, users(k).getId, "jury", active = on) })
    ctx.files.take(2).foreach(p => TestData.insertVote(p, 0, users("juror").getId, rd.getId))
    rd.getId
  }

  "the reassign page" should {

    "show its contest's admin and root the juror's files, the receivers ticked, the figures and the form" in {
      testDbApp { app =>
        implicit val ctx: Ctx = newCtx()
        val (round, _, users) = setUp()
        val r = round.getId
        val juryBefore = jury(r)
        val admin = get(app, Some(ctx.email("admin")), page(r, users("juror")))
        val body = contentAsString(admin)
        val root = get(app, Some(ctx.email("root")), page(r, users("juror")))
        // answered before the jobs and the jury are read below
        val rootBody = contentAsString(root)
        // a preview with other ticks (picked): still only a page
        val picked = contentAsString(get(app, Some(ctx.email("admin")),
          s"${page(r, users("juror"))}&picked=1&receiver=${users("inactive").getId}"))
        // the GETs queue nothing and change no juror's state or file
        (rebalanceJobs() === 0) and (jury(r) === juryBefore) and (files(r, users("juror")) === 3) and
          (files(r, users("juror2")) === 3) and (picked must contain("round-juror-reassign-refused")) and
          // the receivers' labels hold their state, the help is the fieldset's description, the inactive
          // member is marked; the confirm is guarded by preview-confirm.js
          (body must contain("""<fieldset aria-describedby="round-juror-reassign-receivers-help">""")) and
          (body must contain("round-juror-no-membership")) and (body must contain("preview-confirm.js")) and
          (body must contain("""data-preview-form="round-juror-reassign-choose"""")) and
          (status(admin) === OK) and (body must contain("round-juror-reassign-form")) and
          (body must contain("data-unrated=\"3\"")) and (body must contain("data-moved=\"3\"")) and
          (body must contain(s"""name="receiver" value="${users("juror2").getId}" checked""")) and
          (body must contain("name=\"receiver[]\"")) and
          (status(root) === OK) and (rootBody must contain("round-juror-reassign-form"))
      }
    }

    "be refused to its organizer, a juror, an inactive membership, another contest's admin (also for another contest's round); 404s; login when signed out (the page and the old address)" in {
      testDbApp { app =>
        implicit val ctx: Ctx = newCtx()
        val (round, other, users) = setUp()
        val r = round.getId
        // a member of the contest with no role: in the round, a juror's row; refused the page
        val noRole = member(ctx.email("norole"), User.NO_ROLE, ctx.contestId)
        Seq((r: Long, u: User) => page(r, u), (r: Long, u: User) => s"${path(r)}?juror=${u.getId}").map { at =>
          val signedOut = route(app,
            FakeRequest(GET, at(r, users("juror")))
              .withHeaders("X-Requested-With" -> "XMLHttpRequest"))
            .get
          (status(get(app, Some(ctx.email("organizer")), at(r, users("juror")))) === FORBIDDEN) and
            (status(get(app, Some(ctx.email("juror")), at(r, users("juror")))) === FORBIDDEN) and
            (status(get(app, Some(noRole.email), at(r, users("juror")))) === FORBIDDEN) and
            (status(get(app, Some(ctx.email("other-admin")), at(r, users("juror")))) === FORBIDDEN) and
            (status(get(app, Some(ctx.email("admin")), at(other.getId, users("other-juror")))) === FORBIDDEN) and
            // 99999: a round id the database never assigns (generated ids start at 1,000,000, testing practices §2.1a)
            (status(get(app, Some(ctx.email("admin")), at(99999L, users("juror")))) === NOT_FOUND) and
            (status(get(app, None, at(r, users("juror")))) === SEE_OTHER) and (status(signedOut) === UNAUTHORIZED)
        }.reduce(_ and _) and
          // a juror id not in the round: the page's 404, also after the old address's redirect
          (status(get(app, Some(ctx.email("admin")), page(r, users("newjuror")))) === NOT_FOUND) and
          (status(get(app, Some(ctx.email("admin")), page(r, users("other-juror")))) === NOT_FOUND) and
          (redirectLocation(get(app, Some(ctx.email("admin")), s"${path(r)}?juror=${users("newjuror").getId}")) must
            beSome(page(r, users("newjuror")) + "#round-jurors-reassign"))
      }
    }

    "say there is nothing to reassign, with no receivers and no form, for a juror with no unrated file" in {
      testDbApp { app =>
        implicit val ctx: Ctx = newCtx()
        val (round, _, users) = setUp()
        val r = round.getId
        // juror2: files 4 and 5 rated, file 6 deleted on Commons (an unrated vote the Unrated column counts,
        // but a reassign doesn't move)
        sql"UPDATE vote SET rate = 1 WHERE round_id = $r AND page_id IN (${ctx.files(3)}, ${ctx.files(4)})".update()
        sql"UPDATE images SET deleted_at = NOW() WHERE page_id = ${ctx.files(5)}".update()
        val result = get(app, Some(ctx.email("admin")), page(r, users("juror2")))
        val body = contentAsString(result)
        (status(result) === OK) and (body must contain("round-juror-reassign-refused")) and
          (body must contain("nothing to reassign")) and (body must contain("data-unrated=\"0\"")) and
          (body must not(contain("round-juror-reassign-form"))) and
          (body must not(contain("round-juror-reassign-choose"))) and
          (rebalanceJobs() === 0)
      }
    }

    "say there is nobody to reassign to, with no receivers and no form, when too few other jurors could take the files" in {
      testDbApp { app =>
        implicit val ctx: Ctx = newCtx()
        val (_, _, users) = setUp()
        // N = 1 and N = 0, the juror alone; N = 1, the other juror without an active jury membership (inactive:
        // no role in the contest) or with a deleted account; N = 0, the only other juror stopped or deleted; N = 2,
        // one other juror
        val rounds = Seq(
          lone(users, 2, 1) -> "no other juror of the round has an active jury membership",
          lone(users, 3, 0) -> "every file goes to every juror, and no other juror",
          lone(users, 4, 1, "inactive" -> true) -> "no other juror of the round has an active jury membership",
          lone(users, 5, 1, "newjuror" -> true) -> "no other juror of the round has an active jury membership",
          lone(users, 6, 0, "juror2" -> false) -> "every file goes to every juror, and no other juror",
          lone(users, 7, 0, "newjuror" -> true) -> "every file goes to every juror, and no other juror",
          lone(users, 8, 2, "juror2" -> true) -> "each file goes to 2 jurors, and fewer than 2 other jurors")
        sql"UPDATE users SET deleted_at = NOW() WHERE id = ${users("newjuror").getId}".update()
        rounds.map { case (r, why) =>
          val result = get(app, Some(ctx.email("admin")), page(r, users("juror")))
          val body = contentAsString(result)
          val table = contentAsString(get(app, Some(ctx.email("admin")), jurorsPage(r)))
          (status(result) aka s"round $r" must_=== OK) and (body must contain("round-juror-reassign-refused")) and
            (body must contain("be reassigned: " + why)) and (body must contain("data-unrated=\"2\"")) and
            (body must not(contain("round-juror-reassign-form"))) and
            (body must not(contain("round-juror-reassign-choose"))) and
            // no Reassign files… in the page's jurors' table, though the juror has unrated files
            (table must contain(users("juror").email)) and (table must not(contain("?reassign="))) and
            (RoundReassign.reassignableJurors(Round.findById(r).get) must beEmpty) and (rebalanceJobs() === 0)
        }.reduce(_ and _)
      }
    }

    "link Reassign files… when enough other jurors could take the files: N = 1 a stopped one, N = 2 two" in {
      testDbApp { app =>
        implicit val ctx: Ctx = newCtx()
        val (_, _, users) = setUp()
        val stoppedOther = lone(users, 2, 1, "juror2" -> false)
        val two = lone(users, 3, 2, "juror2" -> true, "newjuror" -> false)
        Seq(stoppedOther, two).map { r =>
          val table = contentAsString(get(app, Some(ctx.email("admin")), jurorsPage(r)))
          val stat = contentAsString(get(app, Some(ctx.email("admin")), s"/roundstat/$r"))
          val body = contentAsString(get(app, Some(ctx.email("admin")), page(r, users("juror"))))
          (table aka s"round $r" must contain(s"""href="${page(r, users("juror"))}#round-jurors-reassign"""")) and
            // the statistics no longer link the jury's changes (part 2, task 6)
            (stat must contain(users("juror").email)) and (stat must not(contain("?reassign="))) and
            (RoundReassign.reassignableJurors(Round.findById(r).get) === Set(users("juror").getId)) and
            (body must contain("round-juror-reassign-choose")) and (body must not(contain("be reassigned:")))
        }.reduce(_ and _)
      }
    }

    "say the round must be started first, with no form, when it isn't running" in {
      testDbApp { app =>
        implicit val ctx: Ctx = newCtx()
        val (round, _, users) = setUp()
        TestData.setRoundActive(round.getId, active = false)
        val result = get(app, Some(ctx.email("admin")), page(round.getId, users("juror")))
        val d = Jsoup.parse(contentAsString(result))
        (status(result) === OK) and
          (d.select("#round-jurors-reassign #round-juror-reassign-locked").text must contain("start it first")) and
          (d.select("#round-juror-reassign-form, #round-juror-reassign-choose").size === 0)
      }
    }
  }

  "reassigning (POST)" should {

    "move the juror's unrated files to the receivers and stop the juror, without switching the session's contest" in {
      testDbApp { app =>
        implicit val ctx: Ctx = newCtx()
        val (round, _, users) = setUp()
        val r = round.getId
        val result = route(app,
          request(POST, Some(ctx.email("root")), path(r),
            Seq("juror" -> users("juror").getId.toString,
              "jury" -> jury(r), "receiver[]" -> users("juror2").getId.toString),
            contest = Some(ctx.cast.other)))
          .get
        (status(result) === SEE_OTHER) and (redirectLocation(result) must beSome(
          s"${jurorsPage(r)}#round-jurors-jurors")) and
          (flash(result).get("success") must beSome(contain("3"))) and
          (session(result).get(Secured.CurrentContestId) must not(beSome(ctx.contestId.toString))) and
          (files(r, users("juror")) === 0) and (files(r, users("juror2")) === 6) and
          (active(r, users("juror")) must beSome(false)) and
          (Round.findById(r).map(r => r.active -> r.freezeCount) must beSome(true -> 0)) and
          (RoundImageInvariants.violations(r) must beEmpty)
      }
    }

    "land on the page's jurors whatever origin is posted, keeping the filter; its preview's forms keep the filter, no origin" in {
      testDbApp { app =>
        implicit val ctx: Ctx = newCtx()
        val (round, _, users) = setUp()
        val r = round.getId
        val opened = Jsoup.parse(contentAsString(get(app, Some(ctx.email("admin")),
          page(r, users("juror")) + "&from=form&type=binary")))
        val choose = opened.select("#round-juror-reassign-choose input[type=hidden]").asScala
          .map(i => i.attr("name") -> i.attr("value")).toSet
        val result = post(app, Some(ctx.email("admin")), path(r), "juror" -> users("juror").getId.toString,
          "jury" -> jury(r), "receiver[]" -> users("juror2").getId.toString, "from" -> "form", "type" -> "binary")
        (opened.getElementById("round-juror-reassign-cancel").attr(
          "href") === s"${jurorsPage(r)}?type=binary#round-jurors-jurors") and
          (opened.getElementById("round-juror-reassign-form").attr("action") === s"${path(r)}?type=binary") and
          (opened.select("#round-juror-reassign-form input[name=from]").size === 0) and
          (choose === Set("reassign" -> users("juror").getId.toString, "picked" -> "1", "type" -> "binary")) and
          (redirectLocation(result) must beSome(s"${jurorsPage(r)}?type=binary#round-jurors-jurors")) and
          (flash(result).get("success") must beSome(contain("3")))
      }
    }

    "refuse a juror with no unrated file, queueing nothing and leaving the juror running" in {
      testDbApp { app =>
        implicit val ctx: Ctx = newCtx()
        val (round, _, users) = setUp()
        val r = round.getId
        sql"UPDATE vote SET rate = 1 WHERE round_id = $r AND jury_id = ${users("juror2").getId}".update()
        val result = post(app, Some(ctx.email("admin")), path(r), "juror" -> users("juror2").getId.toString,
          "jury" -> jury(r), "receiver[]" -> users("juror").getId.toString)
        (status(result) === CONFLICT) and (contentAsString(result) must contain("nothing to reassign")) and
          (contentAsString(result) must not(contain("round-juror-reassign-form"))) and
          (rebalanceJobs() === 0) and (active(r, users("juror2")) must beSome(true)) and
          (files(r, users("juror2")) === 3) and (files(r, users("juror")) === 3) and
          (Round.findById(r).map(r => r.active -> r.freezeCount) must beSome(true -> 0))
      }
    }

    "refuse a juror too few other jurors could take files from, queueing nothing and leaving the juror running" in {
      testDbApp { app =>
        implicit val ctx: Ctx = newCtx()
        val (_, _, users) = setUp()
        // each file to every juror (nothing is given: the juror's unrated rows would only be removed), alone
        // or with the only other juror stopped; one juror per file, alone
        val refused = Seq(lone(users, 2, 0), lone(users, 3, 0, "juror2" -> false), lone(users, 4, 1)).map { r =>
          val result =
            post(app, Some(ctx.email("admin")), path(r), "juror" -> users("juror").getId.toString, "jury" -> jury(r),
              "receiver[]" -> users("juror2").getId.toString)
          (status(result) aka s"round $r" must_=== CONFLICT) and
            (contentAsString(result) must contain("be reassigned: ")) and
            (contentAsString(result) must not(contain("round-juror-reassign-form"))) and
            (active(r, users("juror")) must beSome(true)) and (files(r, users("juror")) === 2) and
            (Round.findById(r).map(r => r.active -> r.freezeCount) must beSome(true -> 0))
        }.reduce(_ and _)
        refused and (rebalanceJobs() === 0)
      }
    }

    "be refused to its organizer, a juror, another contest's admin, with nothing queued; a juror not in the round 404" in {
      testDbApp { app =>
        implicit val ctx: Ctx = newCtx()
        val (round, other, users) = setUp()
        val r = round.getId
        val body = Seq("juror" -> users("juror").getId.toString, "jury" -> jury(r),
          "receiver[]" -> users("juror2").getId.toString)
        val denied = Seq(ctx.email("organizer"), ctx.email("juror"), ctx.email("other-admin")).map { e =>
          status(post(app, Some(e), path(r), body: _*)) === FORBIDDEN
        }.reduce(_ and _)
        val otherRound =
          post(app, Some(ctx.email("admin")), path(other.getId), "juror" -> users("other-juror").getId.toString,
            "jury" -> jury(other.getId))
        val notInRound = post(app, Some(ctx.email("admin")), path(r), "juror" -> users("newjuror").getId.toString,
          "jury" -> jury(r), "receiver[]" -> users("juror2").getId.toString)
        denied and (status(otherRound) === FORBIDDEN) and (status(notInRound) === NOT_FOUND) and
          (rebalanceJobs() === 0) and (files(r, users("juror")) === 3)
      }
    }

    "refuse a receiver of another contest, a non-member, an inactive member, none ticked, a round not running, a changed jury" in {
      testDbApp { app =>
        implicit val ctx: Ctx = newCtx()
        val (round, _, users) = setUp()
        val r = round.getId
        def send(receivers: String*) = post(app, Some(ctx.email("admin")), path(r),
          (Seq("juror" -> users("juror").getId.toString, "jury" -> jury(r)) ++ receivers.map("receiver[]" -> _)): _*)
        val refused = Seq(users("other-juror"), users("organizer"), users("inactive")).map { u =>
          val result = send(users("juror2").getId.toString, u.getId.toString)
          (status(result) === CONFLICT) and (contentAsString(result) must contain("round-juror-reassign-notice"))
        }.reduce(_ and _)
        val none = send()
        val stale =
          post(app, Some(ctx.email("admin")), path(r), "juror" -> users("juror").getId.toString, "jury" -> "1|",
            "receiver[]" -> users("juror2").getId.toString)
        // both refused for their own reasons before the round is stopped below
        status(none)
        status(stale)
        TestData.setRoundActive(r, active = false)
        val stopped = send(users("juror2").getId.toString)
        // signed out, a script's POST (the CSRF filter is off in this app): JSON 401
        val signedOut = route(app,
          FakeRequest(POST, path(r)).withHeaders("X-Requested-With" -> "XMLHttpRequest")
            .withFormUrlEncodedBody("juror" -> users("juror").getId.toString,
              "jury" -> jury(r)))
          .get
        refused and (status(none) === CONFLICT) and (status(stale) === CONFLICT) and (status(stopped) === CONFLICT) and
          (status(signedOut) === UNAUTHORIZED) and
          (rebalanceJobs() === 0) and (files(r, users("juror")) === 3) and (active(r, users("juror")) must beSome(true))
      }
    }

    "need the CSRF token; JSON 401 or the login page signed out" in {
      withCsrfApp { app =>
        implicit val ctx: Ctx = newCtx()
        val (round, _, users) = setUp()
        val r = round.getId
        val sessionToken = token(app)
        def send(body: (String, String)*) =
          route(app,
            FakeRequest(POST, path(r))
              .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", ACCEPT -> "text/html")
              .withSession(Secured.UserName -> ctx.email("admin"), Secured.CurrentContestId -> ctx.contestId.toString,
                "csrfToken" -> sessionToken)
              .withFormUrlEncodedBody(body: _*))
            .get
        val body = Seq("juror" -> users("juror").getId.toString, "jury" -> jury(r),
          "receiver[]" -> users("juror2").getId.toString)
        val signedOut = route(app,
          FakeRequest(POST, path(r)).withHeaders("X-Requested-With" -> "XMLHttpRequest")
            .withFormUrlEncodedBody(body: _*))
          .get
        (status(send(body: _*)) === FORBIDDEN) and (status(
          send(body :+ ("csrfToken" -> "forged"): _*)) === FORBIDDEN) and
          // with the CSRF filter on, a signed-out POST without a token is refused by it first: the CSRF JSON
          (status(signedOut) === FORBIDDEN) and (contentAsString(signedOut) must contain("\"csrf\"")) and
          (rebalanceJobs() === 0) and
          (status(send(body :+ ("csrfToken" -> sessionToken): _*)) === SEE_OTHER) and (files(r, users("juror2")) === 6)
      }
    }
  }

  "the reassign's flashes" should {

    "say what was removed in a round where every file goes to every juror" in {
      testDbApp { app =>
        implicit val ctx: Ctx = newCtx()
        val (_, _, users) = setUp()
        val all = TestData.insertRound(Round(None, 2, Some("All"), ctx.contestId, distribution = 0, active = true))
        TestData.addRoundUsers(all,
          Seq("juror", "juror2").map(k => RoundUser(all.getId, users(k).getId, "jury", active = true)))
        Seq("juror", "juror2").foreach(k =>
          ctx.files.take(2).foreach(p => TestData.insertVote(p, 0, users(k).getId, all.getId)))
        val result = post(app, Some(ctx.email("admin")), path(all.getId), "juror" -> users("juror").getId.toString,
          "jury" -> jury(all.getId))
        (status(result) === SEE_OTHER) and (flash(result).get("success") must beSome(
          contain("2 unrated files were removed"))) and
          (flash(result).get("success") must beSome(not(contain("waiting")))) and
          (files(all.getId, users("juror")) === 0) and
          (files(all.getId, users("juror2")) === 2)
      }
    }

    "on Cancel of a reassign stopped part-way, say to run it again for the rest" in {
      testDbApp { app =>
        implicit val ctx: Ctx = newCtx()
        val (round, _, users) = setUp()
        val r = round.getId
        val st = ReassignState(phase = "move", stopped = true, movedAny = true,
          `given` = Map(users("juror2").getId.toString -> 2L))
        val id = JobJdbc.insert(
          NewJob(RoundRebalanceHandler.Kind, Some(ctx.contestId), Some("round"),
            Some(r), Some(RoundDistributionHandler.dedupeKey(r)),
            params = Json.obj("roundId" -> r, "from" -> users("juror").getId,
              "receivers" -> Seq(users("juror2").getId), "by" -> users("admin").getId),
            state = Json.toJsObject(st)),
          owner = None)
        JobJdbc.update(id, JobStatus.Failed, Json.toJsObject(st),
          Progress(), Some(JobError("job.error.reference", reference = Some("ref")).encode))
        val result = post(app, Some(ctx.email("admin")), s"/admin/jobs/$id/cancel")
        (status(result) === SEE_OTHER) and
          (flash(result).get("success") must beSome(contain("Run “Reassign files…” again to move the rest"))) and
          (flash(result).get("success") must beSome(
            contain("after 2 of the juror's unrated files had been moved or left waiting"))) and
          (JobJdbc.findById(id).map(_.status) must beSome(JobStatus.Cancelled))
      }
    }
  }

  "the page's jurors' table, the round's statistics and form" should {

    "link Reassign files… only for a juror with unrated files a reassign moves (in, not deleted; or set aside)" in {
      testDbApp { app =>
        implicit val ctx: Ctx = newCtx()
        val (round, _, users) = setUp()
        val r = round.getId
        val table = jurorsPage(r)
        def link(u: User) = s"""href="${page(r, u)}#round-jurors-reassign""""
        // juror2: files 4 and 5 rated, file 6 deleted on Commons (still in the Unrated column)
        sql"UPDATE vote SET rate = 1 WHERE round_id = $r AND page_id IN (${ctx.files(3)}, ${ctx.files(4)})".update()
        sql"UPDATE images SET deleted_at = NOW() WHERE page_id = ${ctx.files(5)}".update()
        val before = contentAsString(get(app, Some(ctx.email("admin")), table))
        val jurorsBefore = RoundReassign.reassignableJurors(Round.findById(r).get)
        // an unrated row of juror2's set aside: a reassign hands it on too
        TestData.insertAside(ctx.files(5), users("juror2").getId, r)
        val aside = contentAsString(get(app, Some(ctx.email("admin")), table))
        val stat = contentAsString(get(app, Some(ctx.email("admin")), s"/roundstat/$r"))
        (before must contain(link(users("juror")))) and (stat must not(contain("?reassign="))) and
          (before must not(contain(link(users("juror2"))))) and
          (before must contain(users("juror2").email)) and
          (jurorsBefore === Set(users("juror").getId)) and
          (aside must contain(link(users("juror2")))) and
          (RoundReassign.reassignableJurors(Round.findById(r).get) === Set(users("juror").getId, users("juror2").getId))
      }
    }

    "link Reassign files… on the page only, while the round runs; show the waiting files on the statistics, to its organizer too" in {
      testDbApp { app =>
        implicit val ctx: Ctx = newCtx()
        val (round, _, users) = setUp()
        val r = round.getId
        val stat = s"/roundstat/$r"
        val link = "?reassign="
        val admin = contentAsString(get(app, Some(ctx.email("admin")), jurorsPage(r)))
        val adminStat = contentAsString(get(app, Some(ctx.email("admin")), stat))
        val organizer = contentAsString(get(app, Some(ctx.email("organizer")), stat))
        // a file waiting: juror2's row of file 6 removed
        sql"DELETE FROM vote WHERE round_id = $r AND page_id = ${ctx.files(5)}".update()
        val waiting = contentAsString(get(app, Some(ctx.email("organizer")), stat))
        val form = contentAsString(get(app, Some(ctx.email("admin")), s"/admin/rounds/$r/rules"))
        TestData.setRoundActive(r, active = false)
        val stopped = contentAsString(get(app, Some(ctx.email("admin")), stat))
        val stoppedPage = contentAsString(get(app, Some(ctx.email("admin")), jurorsPage(r)))
        (stopped must not(contain("round-waiting"))) and
          (admin must contain(link)) and (adminStat must not(contain(link))) and (organizer must not(contain(link))) and
          (adminStat must not(contain("round-waiting"))) and
          (waiting must contain("data-waiting=\"1\"")) and
          (RoundReassign.waitingCount(Round.findById(r).get) must beSome(1L)) and
          (form must contain("name=\"topUpWaiting\"")) and (form must not(contain("name=\"topUpWaiting\" checked"))) and
          (stopped must not(contain(link))) and (stoppedPage must not(contain(link)))
      }
    }
  }
}
