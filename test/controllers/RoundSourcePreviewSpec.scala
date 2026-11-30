package controllers

import controllers.CsrfTestApp.{token, withCsrfApp}
import db.scalikejdbc._
import org.intracer.wmua.Image
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.{FakeRequest, PlaySpecification}
import scalikejdbc._
import services.TestRoundServices
import services.distribution.{RoundDistributionHandler, SourcePreview}
import services.jobs.{JobJdbc, JobStatus}

import scala.concurrent.Future

/** A distributed round's source preview through the router (R2b plan §6, [[RoundSourcePreviewController]]):
  * the form and the POST for the round's contest's admins and root, the page for them and its organizers
  * (read only); a juror refused everywhere, an organizer 403 on the form and the POST, another contest's
  * admin 404 (also with a mismatched round and job, or a distribution job's id), an inactive membership
  * refused, a series admin below their start year refused on the form, signed out sent to sign in; the
  * POST refused for a list, for a round in review, and without its CSRF token, with nothing written; the
  * GETs write nothing; no page links to it (decision 2).
  */
class RoundSourcePreviewSpec extends PlaySpecification with PlayTestDb {

  sequential

  private val contestId = 10L

  private def member(email: String, role: String, contest: Long = contestId): User =
    User.create(User(email, email, None, Set(role), Some(services.PasswordHasher.default.hash("secret")), Some(contest)))

  /** Contest 10: files 1-2 small, 3-6 large; a distributed round and a round in review; its juror,
    * organizer, admin and an inactive member; contest 20's admin and round; root.
    */
  private def setUp(): (Round, Round, Round) = {
    val contests = createContests(contestId, 20)
    val imgs = (1L to 6L).map(i => Image(i, s"File:Image$i.jpg", None, None, if (i <= 2) 1000 else 3000,
      if (i <= 2) 800 else 2000, Some(s"14-101-$i")))
    imageDao.batchInsert(imgs)
    CategoryLinkJdbc.addToCategory(contestDao.findById(contestId).get.categoryId.get, imgs)
    val juror = member("juror@example.com", "jury")
    member("organizer@example.com", "organizer")
    member("admin@example.com", "admin")
    member("inactive@example.com", User.NO_ROLE)
    member("other-admin@example.com", "admin", contest = 20)
    User.create(User("root@example.com", "root@example.com", None, Set(User.ROOT_ROLE), Some("hash"), isRoot = true))
    val service = TestRoundServices.roundService()
    val open = service.createNewRound(Round(None, 0, Some("Open"), contestId, active = true), Seq(juror.getId))
    val review = service.submit(Round(None, 0, Some("Review"), contestId, active = true), Seq(juror.getId), None,
      review = true).round
    val other = roundDao.create(Round(None, 1, Some("O"), contests(1).getId, active = false))
    (open, review, other)
  }

  private def request(method: String, email: Option[String], path: String, body: Seq[(String, String)]) = {
    val r = FakeRequest(method, path).withFormUrlEncodedBody(body: _*)
    val contest = if (email.exists(_.startsWith("other-"))) 20L else contestId
    email.fold(r)(e => r.withSession(Secured.UserName -> e, Secured.CurrentContestId -> contest.toString)).withCSRFToken
  }

  private def get(app: Application, email: Option[String], path: String): Future[Result] =
    route(app, request(GET, email, path, Nil)).get

  private def post(app: Application, email: Option[String], path: String, body: (String, String)*): Future[Result] =
    route(app, request(POST, email, path, body)).get

  private def edit(r: Long) = s"/admin/rounds/$r/source/edit"
  private def submit(r: Long) = s"/admin/rounds/$r/source/preview"
  private def page(r: Long, job: Long, show: String = "unvoted") = s"/admin/rounds/$r/source/preview/$job?show=$show"

  /** The form's filters as a browser posts them: all contest files, at least 1 Mpx. */
  private val narrowed = Seq("sourceMode" -> "all", "sourceControlsShown" -> "true", "minMpx" -> "1", "minSize" -> "No",
    "mediaType" -> MediaType.All, "sourcePreview" -> "true")

  private def previews(r: Long): Seq[(Long, String)] = DB.readOnly(implicit s =>
    sql"SELECT id, status FROM job WHERE kind = ${SourcePreview.Kind} AND subject_id = $r ORDER BY id"
      .map(rs => rs.long(1) -> rs.string(2)).list())

  private def jobCount: Long = DB.readOnly(implicit s => sql"SELECT COUNT(*) FROM job".map(_.long(1)).single().get)

  "the source edit form" should {

    "be shown to the round's contest's admin and root, the File source and Filters, writing nothing" in {
      testDbApp { app =>
        val (open, _, _) = setUp()
        val before = jobCount
        val admin = get(app, Some("admin@example.com"), edit(open.getId))
        val root = get(app, Some("root@example.com"), edit(open.getId))
        (status(admin) === OK) and (contentAsString(admin) must contain("id=\"round-source-preview-submit\"")) and
          (contentAsString(admin) must contain("name=\"sourceMode\"")) and
          (contentAsString(admin) must contain(submit(open.getId))) and
          (contentAsString(admin) must contain("name=\"sourcePreview\" value=\"true\"")) and
          (status(root) === OK) and (jobCount === before)
      }
    }

    "be refused to an organizer (403), a juror, an inactive member, another contest's admin (404); sign-in when signed out" in {
      testDbApp { app =>
        val (open, _, _) = setUp()
        val r = open.getId
        (status(get(app, Some("organizer@example.com"), edit(r))) === FORBIDDEN) and
          (status(get(app, Some("juror@example.com"), edit(r))) === FORBIDDEN) and
          (status(get(app, Some("inactive@example.com"), edit(r))) === FORBIDDEN) and
          (status(get(app, Some("other-admin@example.com"), edit(r))) === NOT_FOUND) and
          (status(get(app, Some("admin@example.com"), edit(99999L))) === NOT_FOUND) and
          (status(get(app, None, edit(r))) === SEE_OTHER)
      }
    }

    "be refused for a round in review" in {
      testDbApp { app =>
        val (_, review, _) = setUp()
        status(get(app, Some("admin@example.com"), edit(review.getId))) === CONFLICT
      }
    }

    "never be linked from the round's pages (R2b, decision 2)" in {
      testDbApp { app =>
        val (open, _, _) = setUp()
        val pages = Seq(s"/admin/rounds/${open.getId}/review", s"/admin/rounds/edit?contestId=$contestId&id=${open.getId}",
          s"/roundstat/${open.getId}", s"/admin/rounds?contestId=$contestId")
        pages.map(p => contentAsString(get(app, Some("admin@example.com"), p)) must not(contain("/source/edit")))
          .reduce(_ and _)
      }
    }
  }

  "the preview POST" should {

    "queue the preview for the admin and show its page, changing nothing of the round" in {
      testDbApp { app =>
        val (open, _, _) = setUp()
        val r = open.getId
        val rowsBefore = RoundImageJdbc.byRound(r)
        val votesBefore = VoteJdbc.byRound(r).map(v => (v.pageId, v.juryId, v.rate)).sorted
        val result = post(app, Some("admin@example.com"), submit(r), narrowed: _*)
        val code = status(result)
        val queued = previews(r)
        val job = JobJdbc.findById(queued.head._1).get
        val shown = get(app, Some("admin@example.com"), page(r, job.id))
        val organizer = get(app, Some("organizer@example.com"), page(r, job.id))
        (code === SEE_OTHER) and (redirectLocation(result) must beSome(s"/admin/rounds/$r/source/preview/${job.id}")) and
          (queued.map(_._2) === Seq(JobStatus.Done)) and (RoundImageJdbc.byRound(r) === rowsBefore) and
          (VoteJdbc.byRound(r).map(v => (v.pageId, v.juryId, v.rate)).sorted === votesBefore) and
          (Round.findById(r).flatMap(_.minMpx) must beNone) and
          (SourcePreview.stateOf(job).diff.ids(SourcePreview.Category.Unvoted) === Seq(1L, 2L)) and
          (status(shown) === OK) and (contentAsString(shown) must contain("data-page-id=\"1\"")) and
          (contentAsString(shown) must contain("id=\"round-source-preview-before\">6<")) and
          (status(organizer) === OK) and (contentAsString(organizer) must contain("data-page-id=\"2\""))
      }
    }

    "be refused to an organizer (403), a juror, another contest's admin (404), with nothing queued" in {
      testDbApp { app =>
        val (open, _, _) = setUp()
        val r = open.getId
        (status(post(app, Some("organizer@example.com"), submit(r), narrowed: _*)) === FORBIDDEN) and
          (status(post(app, Some("juror@example.com"), submit(r), narrowed: _*)) === FORBIDDEN) and
          (status(post(app, Some("other-admin@example.com"), submit(r), narrowed: _*)) === NOT_FOUND) and
          (status(post(app, None, submit(r), narrowed: _*)) === SEE_OTHER) and (previews(r) must beEmpty)
      }
    }

    "refuse a file list (a later PR), and a round in review, with nothing queued" in {
      testDbApp { app =>
        val (open, review, _) = setUp()
        val list = post(app, Some("admin@example.com"), submit(open.getId),
          (narrowed.filterNot(_._1 == "sourceMode") ++ Seq("sourceMode" -> "list", "sourceFileList" -> "File:Image3.jpg")): _*)
        val listCode = status(list)
        val inReview = post(app, Some("admin@example.com"), submit(review.getId), narrowed: _*)
        val inReviewCode = status(inReview)
        (listCode === BAD_REQUEST) and
          (contentAsString(list) must contain("Previewing a changed file list comes later")) and
          (inReviewCode === CONFLICT) and (previews(open.getId) must beEmpty) and (previews(review.getId) must beEmpty)
      }
    }

    "refuse while the round has a distribution job queued" in {
      testDbApp { app =>
        val (open, _, _) = setUp()
        val r = open.getId
        DB.localTx(implicit s => sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, dedupe_key, status, params, state)
          VALUES (${RoundDistributionHandler.Kind}, $contestId, 'round', $r, ${RoundDistributionHandler.dedupeKey(r)},
            'queued', '{"mode": "fill"}', '{}')""".update())
        val code = status(post(app, Some("admin@example.com"), submit(r), narrowed: _*))
        (code === BAD_REQUEST) and (previews(r) must beEmpty)
      }
    }

    "be refused without its CSRF token" in {
      withCsrfApp { app =>
        val (open, _, _) = setUp()
        val r = open.getId
        val sessionToken = token(app)
        def send(body: Seq[(String, String)]) =
          route(app, FakeRequest(POST, submit(r))
            .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", ACCEPT -> "text/html")
            .withSession(Secured.UserName -> "admin@example.com", Secured.CurrentContestId -> contestId.toString,
              "csrfToken" -> sessionToken)
            .withFormUrlEncodedBody(body: _*)).get
        (status(send(narrowed)) === FORBIDDEN) and (previews(r) must beEmpty) and
          (status(send(narrowed :+ ("csrfToken" -> sessionToken))) === SEE_OTHER) and (previews(r).size === 1)
      }
    }
  }

  "the preview page" should {

    "be 404 for another contest's admin, a mismatched round and job, and a distribution job; refused to a juror; writing nothing" in {
      testDbApp { app =>
        val (open, review, other) = setUp()
        val r = open.getId
        await(post(app, Some("admin@example.com"), submit(r), narrowed: _*))
        val job = previews(r).head._1
        val fill = JobJdbc.latestBySubjects(RoundDistributionHandler.Kind, RoundDistributionHandler.SubjectType, Seq(r)).get(r).get.id
        val before = jobCount
        (status(get(app, Some("other-admin@example.com"), page(r, job))) === NOT_FOUND) and
          (status(get(app, Some("admin@example.com"), page(review.getId, job))) === NOT_FOUND) and
          (status(get(app, Some("other-admin@example.com"), page(other.getId, job))) === NOT_FOUND) and
          (status(get(app, Some("admin@example.com"), page(r, fill))) === NOT_FOUND) and
          (status(get(app, Some("juror@example.com"), page(r, job))) === FORBIDDEN) and
          (status(get(app, Some("root@example.com"), page(r, job))) === OK) and
          (jobCount === before)
      }
    }
  }

  "series admins" should {

    "edit in a contest of their series from their start year, and be refused below it (no account reach)" in {
      testDbApp { app =>
        val thisYear = java.time.Year.now().getValue
        val root = User.create(User("Root", "root@example.com", None, Set(User.ROOT_ROLE), isRoot = true))
        val seriesId = services.series.ContestSeries.createSeriesTx("Nepal", Some("wlm"), Some("Nepal"), None, root.getId)
          .toOption.get
        val Seq(old, now) = Seq(2019, thisYear).map { y =>
          val c = ContestJuryJdbc.create(None, "Wiki Loves Monuments", y, "Nepal")
          services.series.ContestSeries.setSeries(c.getId, Some(seriesId), root.getId, None)
          val category = TestDb.setSource(c.getId, Some(s"Images from ${c.name} $y"))
          val imgs = Seq(Image(c.getId * 100 + 1, s"File:C${c.getId}.jpg", None, None, 3000, 2000, Some("12-345-1")))
          imageDao.batchInsert(imgs)
          CategoryLinkJdbc.addToCategory(category, imgs)
          c.getId
        }
        val sa = member("series@example.com", "organizer", contest = now)
        services.series.SeriesAdmins.grant(root, seriesId, sa.getId, None, None) must beRight
        UserContestJdbc.delete(sa.getId, now)
        val juror = member("j@example.com", "jury", contest = now)
        member("j@example.com-old", "jury", contest = old)
        val service = TestRoundServices.roundService()
        def openRound(c: Long) = service.createNewRound(Round(None, 0, Some("Open"), c, active = true),
          User.findByContest(c).filter(_.hasRole("jury")).flatMap(_.id)).getId
        val (rNow, rOld) = (openRound(now), openRound(old))
        def as(c: Long, path: String) = route(app, FakeRequest(GET, path).withSession(Secured.UserName -> sa.email,
          Secured.CurrentContestId -> c.toString).withCSRFToken).get
        (juror.id must beSome) and (status(as(now, edit(rNow))) === OK) and
          (status(as(old, edit(rOld))) === FORBIDDEN)
      }
    }
  }
}
