package controllers
package round.source

import db.scalikejdbc._
import org.jsoup.Jsoup
import play.api.Application
import play.api.i18n.{Lang, MessagesApi}
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import services.TestRoundServices
import services.TopNCandidates
import services.distribution.SourcePreview
import services.imports.{CommonsSource, FakeCommonsSource, FakeFile}
import services.jobs.Job
import services.jobs.{JobJdbc, JobStatus}
import testkit.SharedWikimedia.Fakes
import testkit.TestData
import testkit.TestData.{addContestFiles, member}
import testkit.{ScopedAppDbSpec, Unique}
import ua.org.wikimedia.wlx.jury.{ContestJury, Image, UploadWindow}

import java.time.{Instant, LocalDate, ZoneId}
import scala.concurrent.Future

/** The cut of a top N, or the threshold, of a round given out whose source preview sets upload dates while files it
  * ranks are not checked yet (docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md, "As built: part B3", its fix
  * rounds): the POST queues the preview, the job looks the files up and then checks a top N's cut as the round form does,
  * failing with the form's message (no candidates, above all, inside a tie) shown on the preview's page and in the job's
  * status, with a way back to File rules; a threshold stays a threshold.
  */
class RoundSourcePreviewCutSpec extends ScopedAppDbSpec {

  private val kyiv = ZoneId.of("Europe/Kyiv")
  private val may =
    UploadWindow.of(UploadWindow.Custom, LocalDate.of(2026, 5, 1), LocalDate.of(2026, 5, 31), kyiv)
  private val inMay = Instant.parse("2026-05-10T12:00:00Z")
  private val inJune = Instant.parse("2026-06-10T12:00:00Z")

  /** The n-th file (from 1) of the page id given. */
  private def image(id: Long, n: Int) = Image(id, s"File:Image$id.jpg", None, None, 3000, 2000, Some(s"80-361-000$n"))

  /** What [[setUp]] built: the contest, its stopped rated round, its jurors, its admin and its files' page ids. */
  private case class Built(contest: ContestJury, prev: Round, jurors: Seq[User], admin: User, files: Seq[Long]) {
    def parts: (ContestJury, Round, Seq[User]) = (contest, prev, jurors)

    /** The n-th file's page id. */
    def p(n: Int): Long = files(n - 1)
  }

  /** A contest with files 1-8 (the page ids `files`: allocated before the app, whose fake Commons lists them), an
    * admin and three jurors at emails of the example's own (testing practices §1.9a), and a stopped rated 1-10 round
    * whose averages are 9, 8, 8, 8, 7, 6, 6, 5. Made here, not by `phaseContest`, whose page ids come from the contest's
    * id, known only after the app's Commons is.
    */
  private def setUp(files: Seq[Long]): Built = {
    val contest = TestData.insertContest("WLM", 2026, "Ukraine")
    TestDb.setSource(contest.getId, Some("Category:WLM images"))
    addContestFiles(contest.getId, files.zipWithIndex.map { case (id, i) => image(id, i + 1) })
    val jurors = (1 to 3).map(i => member(Unique.email(s"juror$i"), "jury", contest.getId))
    val admin = member(Unique.email("admin"), "admin", contest.getId)
    val prev =
      TestData.insertRound(Round(None, 1, Some("Rated"), contest.getId, rates = Round.ratesById(10), active = false))
    TestData.addRoundUsers(prev, jurors.map(u => RoundUser(prev.getId, u.getId, "jury", active = true)))
    for ((page, rate) <- files.zip(Seq(9, 8, 8, 8, 7, 6, 6, 5)); j <- jurors)
      TestData.insertVote(page, rate, j.getId, prev.getId)
    Built(contestDao.findById(contest.getId).get, roundDao.findById(prev.getId).get, jurors, admin, files)
  }

  /** Every file's first upload recorded in May but `unchecked`'s, not checked yet. */
  private def uploads(unchecked: Set[Long])(implicit b: Built): Unit = {
    sql"""UPDATE images SET first_upload_ms = ${inMay.toEpochMilli}, first_upload_checked = TRUE
      WHERE page_id IN (${b.files})""".update()
    if (unchecked.nonEmpty)
      sql"UPDATE images SET first_upload_ms = NULL, first_upload_checked = FALSE WHERE page_id IN ($unchecked)".update()
    ()
  }

  /** Commons giving `answers` (by the file's number, from 1) their first upload (None: no answer for the file). */
  private def commons(files: Seq[Long], answers: Map[Int, Instant]) =
    new FakeCommonsSource(files.zipWithIndex.map { case (id, i) =>
      FakeFile(image(id, i + 1),
        firstUpload = answers.get(i + 1).map(at => CommonsSource.FirstUpload(Some(at), Some("Uploader"))))
    })

  private def post(app: Application, path: String, body: (String, String)*)(implicit b: Built): Future[Result] =
    route(app,
      FakeRequest(POST, path).withFormUrlEncodedBody(body: _*).withHeaders(ACCEPT_LANGUAGE -> "en")
        .withSession(Secured.UserName -> b.admin.email).withCSRFToken)
      .get
  private def get(app: Application, path: String)(implicit b: Built): Future[Result] =
    route(app,
      FakeRequest(GET, path).withHeaders(ACCEPT_LANGUAGE -> "en")
        .withSession(Secured.UserName -> b.admin.email).withCSRFToken)
      .get

  private def latest(r: Long): Option[Job] =
    sql"SELECT id FROM job WHERE kind = ${SourcePreview.Kind} AND subject_id = $r ORDER BY id DESC LIMIT 1"
      .map(_.long(1)).single().flatMap(JobJdbc.findById(_))
  private def page(app: Application, r: Long, job: Long)(implicit b: Built) =
    Jsoup.parse(contentAsString(get(app, s"/admin/rounds/$r/source/preview/$job")))
  private def messages(app: Application) =
    app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))

  /** Which files' fields of a round from `prev` with the window May (the round's own here), and the cut as posted. */
  private def body(contest: ContestJury, r: Long, prev: Round, cut: (String, String)*): Seq[(String, String)] =
    Seq("sourceMode" -> "previous", "sourceControlsShown" -> "true", "previousRound[0]" -> prev.getId.toString,
      "minMpx" -> "No", "minSize" -> "No", "mediaType" -> "all", "sourcePreview" -> "true", "id" -> r.toString,
      "contest" -> contest.getId.toString, "number" -> "2", "roles" -> "jury",
      "uploadRuleShown" -> "true", "uploadRule" -> "custom", "uploadFirstDay" -> "2026-05-01",
      "uploadLastDay" -> "2026-05-31") ++ cut

  /** A round given out of the files scoring at least 7.5 in `prev`, with the window May. */
  private def thresholdRound(contest: ContestJury, prev: Round, jurors: Seq[User]): Long =
    TestRoundServices.roundService().createNewRound(
      Round(None, 0, Some("Final"), contest.getId, active = true,
        rates = Round.ratesById(10), previous = Some(prev.getId.toString), prevMinAvgRate = Some(BigDecimal("7.5")),
        uploadWindow = Some(may)),
      jurors.take(1).map(_.getId)).getId

  /** A top 4 round given out from `prev`, with no date rule. */
  private def topFour(contest: ContestJury, prev: Round, jurors: Seq[User]): Long =
    TestRoundServices.roundService().createNewRound(
      Round(None, 0, Some("Final"), contest.getId, active = true,
        rates = Round.ratesById(10), previous = Some(prev.getId.toString), topImages = Some(4)),
      jurors.take(1).map(_.getId)).getId

  "a top N's cut checked by the preview's job after its lookup" should {

    "end the preview with the round form's text of each refusal, on its page and in the job's status: " +
      "no file, fewer files than N, N inside a tie" in {

        /** The failed preview of round `r`'s posted top N, its message and where it is shown. */
        def refused(app: Application, r: Long, contest: ContestJury, prev: Round, n: Int, key: String, args: Any*)(
            implicit b: Built) = {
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
        val noneFiles = Unique.pageIds(8)
        val none = testDbAppFaking(Fakes.commons(commons(noneFiles, (1 to 8).map(_ -> inJune).toMap))) { app =>
          implicit val b: Built = setUp(noneFiles)
          val (contest, prev, jurors) = b.parts
          refused(app, topFour(contest, prev, jurors), contest, prev, 4, TopNCandidates.NoCandidatesKey)
        }
        // only files 1-3 in May: fewer than 4
        val aboveFiles = Unique.pageIds(8)
        val above = testDbAppFaking(
          Fakes.commons(commons(aboveFiles, (1 to 8).map(i => i -> (if (i <= 3) inMay else inJune)).toMap))) {
          app =>
            implicit val b: Built = setUp(aboveFiles)
            val (contest, prev, jurors) = b.parts
            refused(app, topFour(contest, prev, jurors), contest, prev, 4, TopNCandidates.AboveAllKey, "4", "3")
        }
        // file 4 (8) not checked when posted, dated in May by the lookup: a top 3 falls inside the tie of 8 (places 2-4)
        val tieFiles = Unique.pageIds(8)
        val tie = testDbAppFaking(Fakes.commons(commons(tieFiles, Map(4 -> inMay)))) { app =>
          implicit val b: Built = setUp(tieFiles)
          val (contest, prev, jurors) = b.parts
          uploads(unchecked = Set(b.p(4)))
          val r = TestRoundServices.roundService().createNewRound(
            Round(None, 0, Some("Final"), contest.getId, active = true,
              rates = Round.ratesById(10), previous = Some(prev.getId.toString), topImages = Some(3),
              uploadWindow = Some(may)),
            jurors.take(1).map(_.getId)).getId
          refused(app, r, contest, prev, 3, TopNCandidates.InTieKey, "3", "2", "4", "1", "4")
        }
        none and above and tie
      }

    "offer on the failed preview's page the way back to File rules' Which files, before its Retry" in {
      val files = Unique.pageIds(8)
      testDbAppFaking(Fakes.commons(commons(files, (1 to 8).map(_ -> inJune).toMap))) { app =>
        implicit val b: Built = setUp(files)
        val (contest, prev, jurors) = b.parts
        val r = topFour(contest, prev, jurors)
        require(status(post(app, s"/admin/rounds/$r/source/preview" + "?status=active",
          body(contest, r, prev, "topImages" -> "4", "cutKeep" -> "top"): _*)) == SEE_OTHER)
        val job = latest(r).get
        val shown = Jsoup.parse(contentAsString(get(app, s"/admin/rounds/$r/source/preview/${job.id}?status=active")))
        val box = shown.select("#round-source-preview-cut-refused")
        val link = box.select("a#round-source-preview-edit-cut")
        (job.status === JobStatus.Failed) and
          (box.text must contain(messages(app)(TopNCandidates.NoCandidatesKey))) and
          (link.attr("href") must startWith(s"/admin/rounds/$r/rules")) and
          (link.attr("href") must contain("status=active")) and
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
        val files = Unique.pageIds(8)
        testDbAppFaking(Fakes.commons(commons(files, Map.empty))) { app =>
          implicit val b: Built = setUp(files)
          val (contest, prev, jurors) = b.parts
          uploads(unchecked = Set(b.p(8)))
          val r = thresholdRound(contest, prev, jurors)
          def previewed(cut: (String, String)*) = {
            require(
              status(post(app, s"/admin/rounds/$r/source/preview", body(contest, r, prev, cut: _*): _*)) == SEE_OTHER)
            val job = latest(r).get
            val proposed = SourcePreview.proposedOf(job, Round.findById(r).get)
            (job.status === JobStatus.Done) and (proposed.topImages must beNone) and
              (proposed.prevMinAvgRate.map(_.toDouble) must beSome(7.5)) and
              (page(app, r, job.id).select("#round-source-preview-nothing").size === 1)
          }
          previewed("topImages" -> "4", "cutKeep" -> "threshold", "cutHeldRate" -> "7.5") and previewed(
            "minAvgRate" -> "7.5")
        }
      }

    "stay a threshold, never checked as a top N inside a tie, when Commons dates the file at the cut's score" in {
      val files = Unique.pageIds(8)
      testDbAppFaking(Fakes.commons(commons(files, Map(4 -> inMay)))) { app =>
        implicit val b: Built = setUp(files)
        val (contest, prev, jurors) = b.parts
        uploads(unchecked = Set(b.p(4)))
        val r = thresholdRound(contest, prev, jurors)
        require(status(post(app, s"/admin/rounds/$r/source/preview",
          body(contest, r, prev, "topImages" -> "3", "cutKeep" -> "threshold",
            "cutHeldRate" -> "7.5"): _*)) == SEE_OTHER)
        val job = latest(r).get
        val proposed = SourcePreview.proposedOf(job, Round.findById(r).get)
        (job.status === JobStatus.Done) and (proposed.topImages must beNone) and
          (proposed.prevMinAvgRate.map(_.toDouble) must beSome(7.5)) and
          // file 4 (8 ≥ 7.5) now dated in May: added, as the threshold takes it
          (SourcePreview.stateOf(job).diff.ids(SourcePreview.Category.Added) === Seq(b.p(4)))
      }
    }
  }
}
