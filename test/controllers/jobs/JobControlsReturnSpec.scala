package controllers
package jobs

import db.scalikejdbc._
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import services.TestRoundServices
import services.distribution.RoundDistributionHandler
import services.imports.ImageImportHandler
import services.jobs.{JobJdbc, JobStatus}
import testkit.ScopedAppDbSpec
import testkit.SharedWikimedia
import testkit.SharedWikimedia.Fakes
import testkit.TestData
import testkit.TestData.{addToContestCategory, newFiles}
import testkit.TestPasswords
import testkit.Unique

import scala.concurrent.Future

/** A job's Retry and Cancel on a page rendered by a refused POST (the round form's save, the contest's import and
  * upload period) return to that page's GET URL, never to the POST's path, which answers no GET
  * ([[views.ReturnTo]]); on the GET itself, to the page as it was opened. When the job ends there, job-status.js
  * opens that GET URL (`data-reload-url`) instead of reloading, which would post the form again.
  */
class JobControlsReturnSpec extends ScopedAppDbSpec {

  /** The example's contest (the id the database assigns), its admin's unique email and its distributed round. */
  private final case class World(contestId: Long, admin: String, round: Round)

  /** A contest: its files, a juror, its admin; a distributed round of the juror. */
  private def setUp(): World = {
    val contestId = newContest().getId
    val imgs = newFiles(4, 3000, 2000)(i => s"14-101-$i")
    addToContestCategory(contestId, imgs)
    def member(email: String, role: String) =
      TestData.createAccount(User(email, email, None, Set(role), Some(TestPasswords.secretHash), Some(contestId)))
    val juror = member(Unique.email("juror"), "jury")
    val admin = member(Unique.email("admin"), "admin")
    World(contestId, admin.email,
      TestRoundServices.roundService().createNewRound(Round(None, 0, Some("Open"), contestId, active = true),
        Seq(juror.getId)))
  }

  private def request(w: World, method: String, path: String, body: Seq[(String, String)]) =
    FakeRequest(method, path).withFormUrlEncodedBody(body: _*)
      .withSession(Secured.UserName -> w.admin,
        Secured.CurrentContestId -> w.contestId.toString).withCSRFToken

  private def get(app: Application, w: World, path: String): Future[Result] = route(app, request(w, GET, path, Nil)).get

  private def post(app: Application, w: World, path: String, body: (String, String)*): Future[Result] =
    route(app, request(w, POST, path, body)).get

  /** A failed job of `kind` on the subject: its Retry and Cancel shown. */
  private def failedJob(w: World, kind: String, subjectType: String, subjectId: Long, params: String): Long =
    DB.localTx(implicit s => sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, status, params, state)
      VALUES ($kind, ${w.contestId}, $subjectType, $subjectId, 'failed', $params, '{}')""".updateAndReturnGeneratedKey())

  private def returnTos(doc: Document, job: Long): Seq[String] = {
    val status = doc.select(s".job-status[data-src='/admin/jobs/$job']")
    Seq(status.select(".job-retry input[name=returnTo]").attr("value"),
      status.select(".job-cancel input[name=returnTo]").attr("value"))
  }

  /** Where job-status.js opens the page when the job ends: the job's status element's data-reload-url (a page a POST
    * rendered: its GET URL, never the form posted again by a reload), "" for a plain reload.
    */
  private def reloadUrl(doc: Document, job: Long): String =
    doc.select(s".job-status[data-src='/admin/jobs/$job']").attr("data-reload-url")

  /** Cancel with the page's return target: where it lands, and that page's status. */
  private def cancelled(app: Application, w: World, job: Long, returnTo: String): (Option[String], Int) = {
    val result = post(app, w, s"/admin/jobs/$job/cancel", "returnTo" -> returnTo)
    val back = redirectLocation(result)
    (back, back.fold(0)(b => status(get(app, w, b))))
  }

  "the round form refused by its save" should {

    "send its distribution job's Retry and Cancel back to the form's GET URL" in {
      testDbApp { app =>
        val w = setUp()
        val round = w.round
        val r = round.getId
        val fill =
          failedJob(w, RoundDistributionHandler.Kind, RoundDistributionHandler.SubjectType, r, """{"mode": "fill"}""")
        val formUrl = s"/admin/rounds/$r/rules"
        // a refused save: an invalid number (a distributed round's form ignores the texts for its jurors, which are on
        // Jurors and voting, so an invalid deadline no longer refuses it)
        val refused = post(app, w, "/admin/rounds/save", "id" -> r.toString, "number" -> "not a number",
          "name" -> "Open", "contest" -> w.contestId.toString, "roles" -> "jury", "distribution" -> "0",
          "rates" -> round.rates.id.toString, "minMpx" -> "No", "minSize" -> "No", "mediaType" -> "all")
        val doc = Jsoup.parse(contentAsString(refused))
        val opened = Jsoup.parse(contentAsString(get(app, w, formUrl)))
        val (back, backStatus) = cancelled(app, w, fill, returnTos(doc, fill).last)
        (status(refused) === BAD_REQUEST) and
          (returnTos(doc, fill).distinct.map(_.takeWhile(_ != '&')) === Seq(formUrl)) and
          (returnTos(doc, fill) must not(contain(beEqualTo("/admin/rounds/save")))) and
          // on the GET, the page as opened
          (returnTos(opened, fill).distinct === Seq(formUrl)) and
          // the job's end opens the form's GET URL, not a reload of the POST; a GET page reloads as it is
          (reloadUrl(doc, fill) must startWith(formUrl)) and (reloadUrl(opened, fill) === "") and
          (back.exists(_.startsWith(formUrl)) must beTrue) and (backStatus === OK) and
          (JobJdbc.findById(fill).map(_.status) must beSome(JobStatus.Cancelled))
      }
    }
  }

  "the contest's files page refused by a POST" should {

    "send an import's Retry and Cancel back to the page's GET URL, after a refused upload period and import" in {
      // the import page counts the contest's category on Commons: none here
      testDbAppFaking(Fakes.offline) { app =>
        val w = setUp()
        val contestId = w.contestId
        // the contest's source, its own (named after the contest), which the offline Commons answers
        SharedWikimedia.own(ContestJuryJdbc.findById(contestId).flatMap(_.images).toSeq: _*)
        val job = failedJob(w, ImageImportHandler.Kind, ImageImportHandler.SubjectType, contestId,
          s"""{"contestId": $contestId, "mode": "${ImageImportHandler.Mode.Import}", "source": "Category:Some files"}""")
        val page = s"/contest/$contestId/images"
        val period = post(app, w, s"/contest/$contestId/upload-period", "uploadFirstDay" -> "2026-13-45",
          "uploadLastDay" -> "", "timezone" -> "Nowhere/Nothing")
        val periodDoc = Jsoup.parse(contentAsString(period))
        // a pasted list with a line that names no file: refused before anything is checked or queued
        val imported =
          post(app, w, s"/contest/$contestId/importimages", "source" -> "Category:Some files", "list" -> "[[]]",
            "action" -> "import.files")
        val importDoc = Jsoup.parse(contentAsString(imported))
        val (back, backStatus) = cancelled(app, w, job, returnTos(periodDoc, job).last)
        (status(period) === BAD_REQUEST) and (returnTos(periodDoc, job).distinct === Seq(page)) and
          (status(imported) === BAD_REQUEST) and (returnTos(importDoc, job).distinct === Seq(page)) and
          (reloadUrl(periodDoc, job) === page) and (reloadUrl(importDoc, job) === page) and
          (back must beSome(page)) and (backStatus === OK) and
          (JobJdbc.findById(job).map(_.status) must beSome(JobStatus.Cancelled))
      }
    }
  }
}
