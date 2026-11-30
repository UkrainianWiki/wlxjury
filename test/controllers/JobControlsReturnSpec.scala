package controllers

import db.scalikejdbc._
import org.intracer.wmua.Image
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.{FakeRequest, PlaySpecification}
import scalikejdbc._
import services.TestRoundServices
import services.distribution.{RoundDistributionHandler, RoundImageCheckHandler}
import services.imports.ImageImportHandler
import services.jobs.{JobJdbc, JobStatus}

import scala.concurrent.Future

/** A job's Retry and Cancel on a page rendered by a refused POST (the round form's save, the contest's import and
  * upload period) return to that page's GET URL, never to the POST's path, which answers no GET
  * ([[views.ReturnTo]]); on the GET itself, to the page as it was opened. When the job ends there, job-status.js
  * opens that GET URL (`data-reload-url`) instead of reloading, which would post the form again.
  */
class JobControlsReturnSpec extends PlaySpecification with PlayTestDb {

  sequential

  private val contestId = 10L

  /** Contest 10: its files, a juror, its admin; a distributed round of the juror. */
  private def setUp(): Round = {
    createContests(contestId)
    val imgs = (1L to 4L).map(i => Image(i, s"File:Image$i.jpg", None, None, 3000, 2000, Some(s"14-101-$i")))
    imageDao.batchInsert(imgs)
    CategoryLinkJdbc.addToCategory(contestDao.findById(contestId).get.categoryId.get, imgs)
    def member(email: String, role: String) =
      User.create(User(email, email, None, Set(role), Some(services.PasswordHasher.default.hash("secret")), Some(contestId)))
    val juror = member("juror@example.com", "jury")
    member("admin@example.com", "admin")
    TestRoundServices.roundService().createNewRound(Round(None, 0, Some("Open"), contestId, active = true), Seq(juror.getId))
  }

  private def request(method: String, path: String, body: Seq[(String, String)]) =
    FakeRequest(method, path).withFormUrlEncodedBody(body: _*)
      .withSession(Secured.UserName -> "admin@example.com", Secured.CurrentContestId -> contestId.toString).withCSRFToken

  private def get(app: Application, path: String): Future[Result] = route(app, request(GET, path, Nil)).get

  private def post(app: Application, path: String, body: (String, String)*): Future[Result] =
    route(app, request(POST, path, body)).get

  /** A failed job of `kind` on the subject: its Retry and Cancel shown. */
  private def failedJob(kind: String, subjectType: String, subjectId: Long, params: String = "{}"): Long =
    DB.localTx(implicit s => sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, status, params, state)
      VALUES ($kind, $contestId, $subjectType, $subjectId, 'failed', $params, '{}')""".updateAndReturnGeneratedKey())

  private def returnTos(doc: Document, job: Long): Seq[String] = {
    val status = doc.select(s".job-status[data-src='/admin/jobs/$job']")
    Seq(status.select(".job-retry input[name=returnTo]").attr("value"), status.select(".job-cancel input[name=returnTo]").attr("value"))
  }

  /** Where job-status.js opens the page when the job ends: the job's status element's data-reload-url (a page a POST
    * rendered: its GET URL, never the form posted again by a reload), "" for a plain reload.
    */
  private def reloadUrl(doc: Document, job: Long): String =
    doc.select(s".job-status[data-src='/admin/jobs/$job']").attr("data-reload-url")

  /** Cancel with the page's return target: where it lands, and that page's status. */
  private def cancelled(app: Application, job: Long, returnTo: String): (Option[String], Int) = {
    val result = post(app, s"/admin/jobs/$job/cancel", "returnTo" -> returnTo)
    val back = redirectLocation(result)
    (back, back.fold(0)(b => status(get(app, b))))
  }

  "the round form refused by its save" should {

    "send its distribution job's and its image check's Retry and Cancel back to the form's GET URL" in {
      testDbApp { app =>
        val round = setUp()
        val r = round.getId
        val fill = failedJob(RoundDistributionHandler.Kind, RoundDistributionHandler.SubjectType, r, """{"mode": "fill"}""")
        val check = failedJob(RoundImageCheckHandler.Kind, RoundImageCheckHandler.SubjectType, r)
        val formUrl = s"/admin/rounds/edit?id=$r&contestId=$contestId"
        // a refused save: an invalid deadline
        val refused = post(app, "/admin/rounds/save", "id" -> r.toString, "number" -> round.number.toString,
          "name" -> "Open", "contest" -> contestId.toString, "roles" -> "jury", "distribution" -> "0",
          "rates" -> round.rates.id.toString, "minMpx" -> "No", "minSize" -> "No", "mediaType" -> "all",
          "detailsShown" -> "true", "deadline" -> "not a date")
        val doc = Jsoup.parse(contentAsString(refused))
        val opened = Jsoup.parse(contentAsString(get(app, formUrl)))
        val (back, backStatus) = cancelled(app, check, returnTos(doc, check).last)
        (status(refused) === BAD_REQUEST) and
          (returnTos(doc, fill).distinct.map(_.takeWhile(_ != '&')) === Seq(s"/admin/rounds/edit?id=$r")) and
          (returnTos(doc, check).forall(_.startsWith(s"/admin/rounds/edit?id=$r")) must beTrue) and
          (returnTos(doc, fill) ++ returnTos(doc, check) must not(contain("/admin/rounds/save"))) and
          // on the GET, the page as opened
          (returnTos(opened, check).distinct === Seq(formUrl)) and
          // the job's end opens the form's GET URL, not a reload of the POST; a GET page reloads as it is
          (reloadUrl(doc, check) must startWith(s"/admin/rounds/edit?id=$r")) and (reloadUrl(opened, check) === "") and
          (back.exists(_.startsWith(s"/admin/rounds/edit?id=$r")) must beTrue) and (backStatus === OK) and
          (JobJdbc.findById(check).map(_.status) must beSome(JobStatus.Cancelled))
      }
    }
  }

  "the contest's files page refused by a POST" should {

    "send an import's Retry and Cancel back to the page's GET URL, after a refused upload period and import" in {
      testDbApp { app =>
        setUp()
        val job = failedJob(ImageImportHandler.Kind, ImageImportHandler.SubjectType, contestId,
          s"""{"contestId": $contestId, "mode": "${ImageImportHandler.Mode.Import}", "source": "Category:Some files"}""")
        val page = s"/contest/$contestId/images"
        val period = post(app, s"/contest/$contestId/upload-period", "uploadFirstDay" -> "2026-13-45",
          "uploadLastDay" -> "", "timezone" -> "Nowhere/Nothing")
        val periodDoc = Jsoup.parse(contentAsString(period))
        // a pasted list with a line that names no file: refused before anything is checked or queued
        val imported = post(app, s"/contest/$contestId/importimages", "source" -> "Category:Some files", "list" -> "[[]]",
          "action" -> "import.files")
        val importDoc = Jsoup.parse(contentAsString(imported))
        val (back, backStatus) = cancelled(app, job, returnTos(periodDoc, job).last)
        (status(period) === BAD_REQUEST) and (returnTos(periodDoc, job).distinct === Seq(page)) and
          (status(imported) === BAD_REQUEST) and (returnTos(importDoc, job).distinct === Seq(page)) and
          (reloadUrl(periodDoc, job) === page) and (reloadUrl(importDoc, job) === page) and
          (back must beSome(page)) and (backStatus === OK) and
          (JobJdbc.findById(job).map(_.status) must beSome(JobStatus.Cancelled))
      }
    }
  }
}
