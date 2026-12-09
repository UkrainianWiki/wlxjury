package controllers

import db.scalikejdbc._
import org.intracer.wmua.{ContestJury, Image, UploadWindow}
import org.jsoup.Jsoup
import play.api.Application
import play.api.inject.bind
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.{FakeRequest, PlaySpecification}
import scalikejdbc._
import services.TestRoundServices
import services.distribution.SourcePreview
import services.imports.{CommonsSource, FakeCommonsSource, FakeFile}
import services.jobs.{JobJdbc, JobStatus}

import scala.concurrent.Future

/** The cut of a top N, or the threshold, of a round given out whose source preview sets upload dates while files it
  * ranks are not checked yet (docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md, "As built: part B3", its fix
  * rounds): the POST queues the preview, the job looks the files up and then checks a top N's cut as the round form does,
  * failing with the form's message (no candidates, above all, inside a tie) shown on the preview's page and in the job's
  * status, with a way back to File rules; a threshold stays a threshold.
  */
class RoundSourcePreviewCutSpec extends PlaySpecification with PlayTestDb {
  sequential

  private val kyiv = java.time.ZoneId.of("Europe/Kyiv")
  private val may = UploadWindow.of(UploadWindow.Custom, java.time.LocalDate.of(2026, 5, 1), java.time.LocalDate.of(2026, 5, 31), kyiv)
  private val inMay = java.time.Instant.parse("2026-05-10T12:00:00Z")
  private val inJune = java.time.Instant.parse("2026-06-10T12:00:00Z")

  private def image(i: Long) = Image(i, s"File:Image$i.jpg", None, None, 3000, 2000, Some(s"80-361-000$i"))

  /** A contest with files 1-8, an admin, and a stopped rated 1-10 round whose averages are 9, 8, 8, 8, 7, 6, 6, 5. */
  private def setUp(): (ContestJury, Round, Seq[User]) = {
    val contest = contestDao.create(None, "WLM", 2026, "Ukraine")
    TestDb.setSource(contest.getId, Some("Category:WLM images"))
    val imgs = (1L to 8L).map(image)
    imageDao.batchInsert(imgs)
    CategoryLinkJdbc.addToCategory(contestDao.findById(contest.getId).get.categoryId.get, imgs)
    def member(email: String, role: String) =
      User.create(User(email, email, None, Set(role), Some(services.PasswordHasher.default.hash("secret")), contest.id))
    val jurors = Seq("juror1", "juror2", "juror3").map(j => member(s"$j@example.com", "jury"))
    member("admin@example.com", "admin")
    val prev = roundDao.create(Round(None, 1, Some("Rated"), contest.getId, rates = Round.ratesById(10), active = false))
    prev.addUsers(jurors.map(u => RoundUser(prev.getId, u.getId, "jury", active = true)))
    for ((page, rate) <- Seq(1L -> 9, 2L -> 8, 3L -> 8, 4L -> 8, 5L -> 7, 6L -> 6, 7L -> 6, 8L -> 5); j <- jurors)
      VoteJdbc.create(page, rate, j.getId, prev.getId)
    (contestDao.findById(contest.getId).get, roundDao.findById(prev.getId).get, jurors)
  }

  /** Every file's first upload recorded in May but `unchecked`'s, not checked yet. */
  private def uploads(unchecked: Set[Long]): Unit = DB.autoCommit { implicit s =>
    sql"UPDATE images SET first_upload_ms = ${inMay.toEpochMilli}, first_upload_checked = TRUE".update()
    if (unchecked.nonEmpty)
      sql"UPDATE images SET first_upload_ms = NULL, first_upload_checked = FALSE WHERE page_id IN ($unchecked)".update()
    ()
  }

  /** Commons giving `answers` their first upload (None: no answer for the file). */
  private def commons(answers: Map[Long, java.time.Instant]) = new FakeCommonsSource((1L to 8L).map { i =>
    FakeFile(image(i), firstUpload = answers.get(i).map(at => CommonsSource.FirstUpload(Some(at), Some("Uploader"))))
  })

  private def post(app: Application, path: String, body: (String, String)*): Future[Result] =
    route(app, FakeRequest(POST, path).withFormUrlEncodedBody(body: _*).withHeaders(ACCEPT_LANGUAGE -> "en")
      .withSession(Secured.UserName -> "admin@example.com").withCSRFToken).get
  private def get(app: Application, path: String): Future[Result] =
    route(app, FakeRequest(GET, path).withHeaders(ACCEPT_LANGUAGE -> "en")
      .withSession(Secured.UserName -> "admin@example.com").withCSRFToken).get

  private def latest(r: Long): Option[services.jobs.Job] = DB.readOnly(implicit s =>
    sql"SELECT id FROM job WHERE kind = ${SourcePreview.Kind} AND subject_id = $r ORDER BY id DESC LIMIT 1"
      .map(_.long(1)).single()).flatMap(JobJdbc.findById(_))
  private def page(app: Application, r: Long, job: Long) =
    Jsoup.parse(contentAsString(get(app, s"/admin/rounds/$r/source/preview/$job")))
  private def messages(app: Application) =
    app.injector.instanceOf[play.api.i18n.MessagesApi].preferred(Seq(play.api.i18n.Lang("en")))

  /** Which files' fields of a round from `prev` with the window May (the round's own here), and the cut as posted. */
  private def body(contest: ContestJury, r: Long, prev: Round, cut: (String, String)*): Seq[(String, String)] =
    Seq("sourceMode" -> "previous", "sourceControlsShown" -> "true", "previousRound[0]" -> prev.getId.toString,
      "minMpx" -> "No", "minSize" -> "No", "mediaType" -> "all", "sourcePreview" -> "true", "id" -> r.toString,
      "contest" -> contest.getId.toString, "number" -> "2", "roles" -> "jury",
      "uploadRuleShown" -> "true", "uploadRule" -> "custom", "uploadFirstDay" -> "2026-05-01", "uploadLastDay" -> "2026-05-31") ++ cut

  /** A round given out of the files scoring at least 7.5 in `prev`, with the window May. */
  private def thresholdRound(contest: ContestJury, prev: Round, jurors: Seq[User]): Long =
    TestRoundServices.roundService().createNewRound(Round(None, 0, Some("Final"), contest.getId, active = true,
      rates = Round.ratesById(10), previous = Some(prev.getId.toString), prevMinAvgRate = Some(BigDecimal("7.5")),
      uploadWindow = Some(may)), jurors.take(1).map(_.getId)).getId

  /** A top 4 round given out from `prev`, with no date rule. */
  private def topFour(contest: ContestJury, prev: Round, jurors: Seq[User]): Long =
    TestRoundServices.roundService().createNewRound(Round(None, 0, Some("Final"), contest.getId, active = true,
      rates = Round.ratesById(10), previous = Some(prev.getId.toString), topImages = Some(4)), jurors.take(1).map(_.getId)).getId

  "a top N's cut checked by the preview's job after its lookup" should {

    "end the preview with the round form's text of each refusal, on its page and in the job's status: " +
      "no file, fewer files than N, N inside a tie" in {
      /** The failed preview of round `r`'s posted top N, its message and where it is shown. */
      def refused(app: Application, r: Long, contest: ContestJury, prev: Round, n: Int, key: String, args: Any*) = {
        val code = status(post(app, s"/admin/rounds/$r/source/preview",
          body(contest, r, prev, "topImages" -> n.toString, "cutKeep" -> "top"): _*))
        val job = latest(r).get
        val text = messages(app)(key, args: _*)
        val json = contentAsJson(get(app, s"/admin/jobs/${job.id}"))
        (code === SEE_OTHER) and (job.status === JobStatus.Failed) and (job.failure.map(_.key) must beSome(key)) and
          (page(app, r, job.id).select("#round-source-preview-job").text must contain(text)) and
          ((json \ "error").asOpt[String] must beSome(text))
      }
      // Commons dates every file in June: no file of the previous round in May
      val none = testDbAppWith(bind[CommonsSource].toInstance(commons((1L to 8L).map(_ -> inJune).toMap))) { app =>
        val (contest, prev, jurors) = setUp()
        refused(app, topFour(contest, prev, jurors), contest, prev, 4, services.TopNCandidates.NoCandidatesKey)
      }
      // only files 1-3 in May: fewer than 4
      val above = testDbAppWith(bind[CommonsSource].toInstance(commons((1L to 8L).map(i => i -> (if (i <= 3) inMay else inJune)).toMap))) { app =>
        val (contest, prev, jurors) = setUp()
        refused(app, topFour(contest, prev, jurors), contest, prev, 4, services.TopNCandidates.AboveAllKey, "4", "3")
      }
      // file 4 (8) not checked when posted, dated in May by the lookup: a top 3 falls inside the tie of 8 (places 2-4)
      val tie = testDbAppWith(bind[CommonsSource].toInstance(commons(Map(4L -> inMay)))) { app =>
        val (contest, prev, jurors) = setUp()
        uploads(unchecked = Set(4L))
        val r = TestRoundServices.roundService().createNewRound(Round(None, 0, Some("Final"), contest.getId, active = true,
          rates = Round.ratesById(10), previous = Some(prev.getId.toString), topImages = Some(3), uploadWindow = Some(may)),
          jurors.take(1).map(_.getId)).getId
        refused(app, r, contest, prev, 3, services.TopNCandidates.InTieKey, "3", "2", "4", "1", "4")
      }
      none and above and tie
    }

    "offer on the failed preview's page the way back to File rules' Which files, before its Retry" in {
      testDbAppWith(bind[CommonsSource].toInstance(commons((1L to 8L).map(_ -> inJune).toMap))) { app =>
        val (contest, prev, jurors) = setUp()
        val r = topFour(contest, prev, jurors)
        require(status(post(app, s"/admin/rounds/$r/source/preview" + "?status=active",
          body(contest, r, prev, "topImages" -> "4", "cutKeep" -> "top"): _*)) == SEE_OTHER)
        val job = latest(r).get
        val shown = Jsoup.parse(contentAsString(get(app, s"/admin/rounds/$r/source/preview/${job.id}?status=active")))
        val box = shown.select("#round-source-preview-cut-refused")
        val link = box.select("a#round-source-preview-edit-cut")
        (job.status === JobStatus.Failed) and
          (box.text must contain(messages(app)(services.TopNCandidates.NoCandidatesKey))) and
          (link.attr("href") must startWith(s"/admin/rounds/$r/rules")) and (link.attr("href") must contain("status=active")) and
          (link.attr("href") must endWith("#round-rules-files")) and
          // the message and the way back come first, the job's Retry and Cancel after them
          (shown.select("#round-source-preview-cut-refused ~ #round-source-preview-job").size === 1) and
          // a page that showed the preview running opens again when it fails: the poll writes neither of them
          (shown.select("#round-source-preview-job .job-status").attr("data-reload-on-failed") === "true")
      }
    }
  }

  "a threshold of a round with upload dates, a ranked file not checked yet" should {

    "stay a threshold: the form left as it is changes nothing, also when Commons never answers for the file, " +
      "as the cut control posts it and as a plain post" in {
      testDbAppWith(bind[CommonsSource].toInstance(commons(Map.empty))) { app =>
        val (contest, prev, jurors) = setUp()
        uploads(unchecked = Set(8L))
        val r = thresholdRound(contest, prev, jurors)
        def previewed(cut: (String, String)*) = {
          require(status(post(app, s"/admin/rounds/$r/source/preview", body(contest, r, prev, cut: _*): _*)) == SEE_OTHER)
          val job = latest(r).get
          val proposed = SourcePreview.proposedOf(job, Round.findById(r).get)
          (job.status === JobStatus.Done) and (proposed.topImages must beNone) and
            (proposed.prevMinAvgRate.map(_.toDouble) must beSome(7.5)) and
            (page(app, r, job.id).select("#round-source-preview-nothing").size === 1)
        }
        previewed("topImages" -> "4", "cutKeep" -> "threshold", "cutHeldRate" -> "7.5") and previewed("minAvgRate" -> "7.5")
      }
    }

    "stay a threshold, never checked as a top N inside a tie, when Commons dates the file at the cut's score" in {
      testDbAppWith(bind[CommonsSource].toInstance(commons(Map(4L -> inMay)))) { app =>
        val (contest, prev, jurors) = setUp()
        uploads(unchecked = Set(4L))
        val r = thresholdRound(contest, prev, jurors)
        require(status(post(app, s"/admin/rounds/$r/source/preview",
          body(contest, r, prev, "topImages" -> "3", "cutKeep" -> "threshold", "cutHeldRate" -> "7.5"): _*)) == SEE_OTHER)
        val job = latest(r).get
        val proposed = SourcePreview.proposedOf(job, Round.findById(r).get)
        (job.status === JobStatus.Done) and (proposed.topImages must beNone) and
          (proposed.prevMinAvgRate.map(_.toDouble) must beSome(7.5)) and
          // file 4 (8 ≥ 7.5) now dated in May: added, as the threshold takes it
          (SourcePreview.stateOf(job).diff.ids(SourcePreview.Category.Added) === Seq(4L))
      }
    }
  }
}
