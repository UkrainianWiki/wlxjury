package controllers
package round.files

import db.scalikejdbc._
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import services.TestRoundServices
import services.distribution.RoundDistributionHandler
import testkit.CsrfTestApp.{token, withCsrfApp}
import testkit.SignIn._
import testkit.TestData
import testkit.TestData.{addToContestCategory, newFiles}
import testkit.{AuthzCast, RoundFormSource, ScopedAppDbSpec, Unique}
import ua.org.wikimedia.wlx.jury.Image

import scala.concurrent.Future

/** A round's review page and its Distribute (P3, D20; [[RoundReviewController]]): the pages for
  * the round's contest's admins, organizers (read only) and root; Distribute for its admins and
  * root, checked in the round's contest, a POST with the CSRF token, refused unless the round is in
  * review; another contest's admin refused, a missing round 404, signed out to the login page or a
  * JSON 401. Jurors never see a round in review: its gallery, large view and votes are refused, and
  * the round is in no menu of theirs. The new-round form makes one (always held in review).
  */
class RoundImagesReviewSpec extends ScopedAppDbSpec {

  /** The example's cast, its contest's round in review and the other contest's round, the juror and the files. */
  private final case class Fx(cast: AuthzCast, round: Round, other: Round, juror: User, files: Seq[Image]) {
    def contestId: Long = cast.contest
    def email(name: String): String = cast.email(name)

    /** The page id of the n-th file (from 1). */
    def p(n: Int): Long = files(n - 1).pageId
  }

  /** A contest: 4 files in its category, its juror, organizer and admin, a round in review
    * (its juror has one vote row, the first file's, as a partly distributed review leaves it); another contest with
    * its own admin and an active round; root.
    */
  private def setUp(): Fx = {
    val Seq(contest, otherContest) = newContests(2)
    val contestId = contest.getId
    val cast = AuthzCast(contestId, other = otherContest.getId, tag = Unique.tag())
    val imgs = newFiles(4)(i => s"12-345-$i")
    addToContestCategory(contestId, imgs)
    val juror = cast.create().juror
    val service = TestRoundServices.roundService()
    val round = service.submit(Round(None, 0, Some("R"), contestId, distribution = 1, active = true), Seq(juror.getId),
      None, review = true).round
    DB.localTx { implicit s =>
      RoundWrites.lock(Seq(round.getId)); TestData.insertVote(imgs.head.pageId, 0, juror.getId, round.getId)
    }
    val other = TestData.insertRound(Round(None, 1, Some("O"), otherContest.getId, active = true))
    Fx(cast, roundDao.findById(round.getId).get, other, juror, imgs)
  }

  private def request(method: String, email: Option[String], path: String, body: Seq[(String, String)] = Nil)(
      implicit fx: Fx) =
    FakeRequest(method, path).withFormUrlEncodedBody(RoundFormSource.withSource(body): _*).signedInTo(fx.cast, email)
      .withCSRFToken

  private def get(app: Application, email: String, path: String)(implicit fx: Fx): Future[Result] =
    route(app, request(GET, Some(email), path)).get
  private def post(app: Application, email: Option[String], path: String)(implicit fx: Fx): Future[Result] =
    route(app, request(POST, email, path)).get

  private def review(r: Long) = s"/admin/rounds/$r/files"
  private def distribute(r: Long) = s"/admin/rounds/$r/distribute"

  private def votes(r: Long): Int = VoteJdbc.byRound(r).size
  private def jobs(r: Long): Int =
    sql"SELECT COUNT(*) FROM job WHERE subject_type = 'round' AND subject_id = $r".map(_.int(1)).single().getOrElse(0)

  "the review page" should {

    "show the round's files to its admin with Distribute, and to its organizer without it" in {
      testDbApp { app =>
        implicit val fx: Fx = setUp()
        val round = fx.round
        val r = round.getId
        val admin = get(app, fx.email("admin"), review(r))
        val organizer = get(app, fx.email("organizer"), review(r))
        (status(admin) === OK) and (contentAsString(admin) must contain("id=\"round-review-distribute\"")) and
          (contentAsString(admin) must contain(s"data-page-id=\"${fx.p(2)}\"")) and
          (contentAsString(admin) must contain(s"/admin/rounds/$r/files/file/${fx.p(3)}")) and
          // each tab's count after its name as the bar's (snippets/count), without brackets
          {
            val tabs = contentAsString(admin).split("id=\"round-review-tabs\"")(1).split("</ul>")(0)
            ("""<a [^>]*id="round-review-tab-[a-z]+"[^>]*>[^<(]+<span class="wlx-count"> \d+</span></a>""".r
              .findAllIn(tabs).size === RoundReviewController.Tabs.size) and (tabs must not(contain("(")))
          } and
          (status(organizer) === OK) and (contentAsString(organizer) must contain(s"data-page-id=\"${fx.p(4)}\"")) and
          (contentAsString(organizer) must not(contain(distribute(r)))) and
          (status(get(app, fx.email("organizer"), s"/admin/rounds/$r/files/file/${fx.p(2)}")) === OK) and
          (status(get(app, fx.email("organizer"), s"/admin/rounds/$r/files/regions")) === OK) and
          (status(get(app, fx.email("root"), review(r))) === OK)
      }
    }

    "be refused to a juror and another contest's admin; 404 for a missing round; signed out to the login page" in {
      testDbApp { app =>
        implicit val fx: Fx = setUp()
        val (round, other) = (fx.round, fx.other)
        val r = round.getId
        val signedOut = route(app, FakeRequest(GET, review(r))).get
        val signedOutScript = route(app,
          FakeRequest(GET, s"/admin/rounds/$r/files/regions")
            .withHeaders("X-Requested-With" -> "XMLHttpRequest"))
          .get
        (status(get(app, fx.email("juror"), review(r))) === FORBIDDEN) and
          (status(get(app, fx.email("juror"), s"/admin/rounds/$r/files/file/${fx.p(2)}")) === FORBIDDEN) and
          (status(get(app, fx.email("other-admin"), review(r))) === FORBIDDEN) and
          // another contest's round under one's own contest; 99999: a round id the database never assigns (ids start
          // at 1,000,000, testing practices §2.1a)
          (status(get(app, fx.email("admin"), review(other.getId))) === FORBIDDEN) and
          (status(get(app, fx.email("admin"), review(99999L))) === NOT_FOUND) and
          (status(get(app, fx.email("admin"), review(r) + "?tab=nope")) === NOT_FOUND) and
          (status(signedOut) === SEE_OTHER) and
          (redirectLocation(signedOut) must beSome[String].which(_.contains("returnTo"))) and
          (status(signedOutScript) === UNAUTHORIZED)
      }
    }

    "show its admin a failed job with Retry, and its organizer only that it failed (no job buttons, no poll)" in {
      testDbApp { app =>
        implicit val fx: Fx = setUp()
        val round = fx.round
        val r = round.getId
        sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, dedupe_key, status, params, state)
          VALUES ('round_distribution', ${fx.contestId}, 'round', $r, ${RoundDistributionHandler.dedupeKey(r)},
            'failed', '{"mode": "distribute"}', '{}')""".update()
        val admin = contentAsString(get(app, fx.email("admin"), review(r)))
        val organizer = contentAsString(get(app, fx.email("organizer"), review(r)))
        (admin must contain("class=\"job-status\"")) and
          (organizer must not(contain("job-status"))) and (organizer must not(contain("/jobs/"))) and
          (organizer must contain("id=\"round-review-job-failed\""))
      }
    }

    "refuse its regions and a file's large view to a juror and another contest's admin" in {
      testDbApp { app =>
        implicit val fx: Fx = setUp()
        val round = fx.round
        val r = round.getId
        def script(email: String, path: String) =
          route(app,
            FakeRequest(GET, path).withHeaders("X-Requested-With" -> "XMLHttpRequest").signedInTo(fx.cast,
              Some(email)))
            .get
        (status(script(fx.email("juror"), s"/admin/rounds/$r/files/regions")) === FORBIDDEN) and
          (status(script(fx.email("other-admin"), s"/admin/rounds/$r/files/regions")) === FORBIDDEN) and
          (status(script(fx.email("admin"), "/admin/rounds/99999/files/regions")) === NOT_FOUND) and
          (status(get(app, fx.email("other-admin"), s"/admin/rounds/$r/files/file/${fx.p(2)}")) === FORBIDDEN) and
          (status(get(app, fx.email("admin"), s"/admin/rounds/99999/files/file/${fx.p(2)}")) === NOT_FOUND) and
          (status(get(app, fx.email("admin"), s"/admin/rounds/$r/files/regions")) === OK)
      }
    }

    "be linked from the rounds list with Distribute (its jurors form), the round form and the round's statistics" in {
      testDbApp { app =>
        implicit val fx: Fx = setUp()
        val round = fx.round
        val r = round.getId
        val list = contentAsString(get(app, fx.email("admin"), s"/admin/rounds?contestId=${fx.contestId}"))
        (list must contain(s"id=\"round-review-$r\"")) and (list must contain(s"/admin/rounds/$r/jurors")) and
          (list must not(contain(distribute(r)))) and
          // a round being set up: from its form's header, Matching files, its one link to the review page (round flow
          // plan D2; design D, step 3)
          (contentAsString(get(app, fx.email("admin"), s"/admin/rounds/$r/rules")) must
            contain(s"""href="${review(r)}" id="round-header-tab-files"""")) and
          (contentAsString(get(app, fx.email("organizer"), s"/roundstat/$r")) must contain(review(r)))
      }
    }
  }

  "Distribute" should {

    "be refused to its organizer, a juror, another contest's admin, and signed out; nothing queued" in {
      testDbApp { app =>
        implicit val fx: Fx = setUp()
        val round = fx.round
        val r = round.getId
        val jobsBefore = jobs(r)
        val signedOut = route(app,
          FakeRequest(POST, distribute(r)).withHeaders("X-Requested-With" -> "XMLHttpRequest").withCSRFToken).get
        (status(post(app, Some(fx.email("organizer")), distribute(r))) === FORBIDDEN) and
          (status(post(app, Some(fx.email("juror")), distribute(r))) === FORBIDDEN) and
          (status(post(app, Some(fx.email("other-admin")), distribute(r))) === FORBIDDEN) and
          (status(signedOut) === UNAUTHORIZED) and
          (jobs(r) === jobsBefore) and (votes(r) === 1) and (Round.findById(r).get.inReview must beTrue)
      }
    }

    "distribute for its admin, open the round, and then be refused as not in review" in {
      testDbApp { app =>
        implicit val fx: Fx = setUp()
        val round = fx.round
        val r = round.getId
        // one after the other: two POSTs sent at once race for the round's lock, and either may be first
        val done = post(app, Some(fx.email("admin")), distribute(r))
        val doneStatus = status(done)
        val again = post(app, Some(fx.email("admin")), distribute(r))
        // its job ran inline: on to the round's statistics, with the notice (the maintainer's decision of 2026-12-01)
        (doneStatus === SEE_OTHER) and (redirectLocation(done) must beSome(
          beMatching(s"/roundstat/$r[?]distributed=[0-9]+"))) and
          (Round.findById(r).get.openToJurors must beTrue) and (votes(r) === 4) and
          (status(again) === SEE_OTHER) and (flash(again).get("error") must beSome)
      }
    }

    "be allowed to root, and refused for an active round with nothing queued" in {
      testDbApp { app =>
        implicit val fx: Fx = setUp()
        val (round, other) = (fx.round, fx.other)
        val otherJobs = jobs(other.getId)
        (status(post(app, Some(fx.email("root")), distribute(round.getId))) === SEE_OTHER) and
          (Round.findById(round.getId).get.openToJurors must beTrue) and
          {
            // answered before the jobs are counted: a refusal that queued one is seen
            val refused = post(app, Some(fx.email("root")), distribute(other.getId))
            (status(refused) === SEE_OTHER) and (flash(refused).get("error") must beSome) and
              (jobs(other.getId) === otherJobs)
          }
      }
    }

    "need the CSRF token" in {
      withCsrfApp { app =>
        implicit val fx: Fx = setUp()
        val round = fx.round
        val r = round.getId
        val sessionToken = token(app)
        def send(body: (String, String)*) =
          route(app,
            FakeRequest(POST, distribute(r))
              .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", ACCEPT -> "text/html")
              .withSession(Secured.UserName -> fx.email("admin"), Secured.CurrentContestId -> fx.contestId.toString,
                "csrfToken" -> sessionToken)
              .withFormUrlEncodedBody(RoundFormSource.withSource(body): _*))
            .get
        (status(send()) === FORBIDDEN) and (Round.findById(r).get.inReview must beTrue) and
          (status(send("csrfToken" -> "forged")) === FORBIDDEN) and (Round.findById(r).get.inReview must beTrue) and
          (status(send("csrfToken" -> sessionToken)) === SEE_OTHER) and (Round.findById(r).get.openToJurors must beTrue)
      }
    }
  }

  "a juror of a round in review" should {

    "not see it: its gallery, large view and votes refused, in no menu of theirs" in {
      testDbApp { app =>
        implicit val fx: Fx = setUp()
        val (round, juror) = (fx.round, fx.juror)
        val r = round.getId
        val j = juror.getId
        val gallery = get(app, fx.email("juror"), s"/gallery/round/$r/user/$j/page/1")
        val large = get(app, fx.email("juror"), s"/large/round/$r/user/$j/pageid/${fx.p(1)}")
        // each naming the page's rating, the round's (every vote names it)
        val vote = route(app,
          request(POST, Some(fx.email("juror")),
            s"/rate/round/$r/pageid/${fx.p(1)}/select/1?rate=0&rates=${round.rates.id}"))
          .get
        val largeVote = route(app,
          request(POST, Some(fx.email("juror")), s"/large/round/$r/pageid/${fx.p(1)}/select/1",
            Seq(LargeViewController.RatesField -> round.rates.id.toString)))
          .get
        // its juror gets the round's state page, without its files (DG7 of the support diagnostics plan)
        (status(gallery) === OK) and
          (contentAsString(gallery) must contain("data-reason=\"round_distributing\"")) and
          (contentAsString(gallery) must not(contain(s"data-page-id=\"${fx.p(1)}\""))) and
          (status(large) === OK) and (contentAsString(large) must contain("data-reason=\"round_distributing\"")) and
          (status(vote) must beOneOf(CONFLICT, FORBIDDEN)) and
          (status(largeVote) must beOneOf(CONFLICT, FORBIDDEN, SEE_OTHER)) and
          (VoteJdbc.findBy(fx.p(1), j, r).map(_.rate) === Some(0)) and
          (Round.activeRounds(juror).map(_.getId) must not(contain(r))) and
          (Round.contestsWithOpenRound(j, Seq(fx.contestId)) must beEmpty)
      }
    }
  }

  "\"Distribute new files\" on a cancelled creation (a Reinstate)" should {

    "be refused to its organizer, and done for its admin, recorded, held in review again" in {
      testDbApp { app =>
        implicit val fx: Fx = setUp()
        val (round, juror) = (fx.round, fx.juror)
        val r = round.getId
        sql"UPDATE round SET status = 'cancelled' WHERE id = $r".update()
        def edit(email: String) = route(app,
          request(POST, Some(email), "/admin/rounds/save",
            Seq("id" -> r.toString, "number" -> round.number.toString, "name" -> "R", "contest" -> fx.contestId.toString,
              "roles" -> "jury", "distribution" -> "1", "rates" -> "1", "minMpx" -> "No", "minSize" -> "No",
              "mediaType" -> "all", "jurors[0]" -> juror.getId.toString, "newImages" -> "true")))
          .get
        val refused = edit(fx.email("organizer"))
        val refusedStatus = (status(refused), Round.findById(r).flatMap(_.status))
        val done = edit(fx.email("admin"))
        val doneStatus = status(done) // waited for, before reading what it wrote
        val admin = User.findByEmail(fx.email("admin")).head.getId
        val by = sql"SELECT status_changed_by FROM round WHERE id = $r".map(_.longOpt(1)).single().flatten
        (refusedStatus === ((FORBIDDEN, Some("cancelled")))) and (doneStatus === SEE_OTHER) and
          (Round.findById(r).get.inReview must beTrue) and (by === Some(admin))
      }
    }
  }

  "the round form" should {

    "create a round for review, an older page's \"Distribute as soon as the images are ready\" ignored" in {
      testDbApp { app =>
        implicit val fx: Fx = setUp()
        val juror = fx.juror
        def create(name: String, extra: (String, String)*) = route(app,
          request(POST, Some(fx.email("admin")),
            "/admin/rounds/save",
            Seq("number" -> "2", "name" -> name, "contest" -> fx.contestId.toString, "roles" -> "jury",
              "distribution" -> "1", "rates" -> "1", "minMpx" -> "No", "minSize" -> "No", "mediaType" -> "all",
              "jurors[0]" -> juror.getId.toString) ++ extra))
          .get
        val form = contentAsString(get(app, fx.email("admin"), s"/admin/rounds/new?contestId=${fx.contestId}"))
        val reviewed = create("Reviewed")
        val atOnce = create("At once", "distributeAfter" -> "true")
        def named(n: String) = Round.findByContest(fx.contestId).find(_.name.contains(n)).get
        (form must not(contain("name=\"distributeAfter\""))) and (form must contain("Save and find matching files")) and
          (status(reviewed) === SEE_OTHER) and (named("Reviewed").inReview must beTrue) and
          (votes(named("Reviewed").getId) === 0) and
          (status(atOnce) === SEE_OTHER) and (named("At once").inReview must beTrue) and
          (votes(named("At once").getId) === 0)
      }
    }
  }
}
