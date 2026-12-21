package controllers
package jobs

import db.scalikejdbc.{ContestChangeJdbc, User}
import play.api.Application
import play.api.i18n.{Messages, MessagesApi}
import play.api.mvc.Flash
import play.api.mvc.RequestHeader
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import testkit.AppDbSpec
import testkit.TestData.createRoot

import java.time.Instant

/** A job's number in the flash message of the actions that queue one (the image check, the
  * author normalisation, the reuse scan) is shown as the job page's address has it: "job 1234",
  * not grouped as a number ("job 1,234"). Production's job ids are past 999. So is a series
  * batch's number on root's series page (its Undo button's label, "Undone by batch").
  */
class JobNumberFlashSpec extends AppDbSpec {

  /** A finished job before the one queued, which is past 999: its id the database's, as the tests' ids start at
    * 1,000,000 (testing practices §2.1a), not a fixed one another example could hold.
    */
  private def pastJob999(): Unit =
    sql"""INSERT INTO job (kind, status, params, state) VALUES ('job_number_flash_spec', 'done', '{}', '{}')"""
      .update()

  private def lastJobId(): Long = sql"SELECT MAX(id) FROM job".map(_.long(1)).single().get

  private def queue(app: Application, root: User, path: String): Option[String] = {
    val result = route(app,
      FakeRequest(POST, path).withSession(Secured.UserName -> root.email)
        .withFormUrlEncodedBody().withCSRFToken)
      .get
    status(result) must_=== SEE_OTHER
    flash(result).get("success")
  }

  "the flash message of a job queued past job 999" should {

    "name the image check's job by its number, ungrouped" in {
      testDbApp { app =>
        val root = createRoot()
        pastJob999()
        val shown = queue(app, root, "/admin/round-images/check")
        (lastJobId() must beGreaterThan(999L)) and
          (shown must beSome(s"Repair of every round's file list queued (job ${lastJobId()})"))
      }
    }

    "name the author normalisation's job by its number, ungrouped" in {
      testDbApp { app =>
        val root = createRoot()
        pastJob999()
        val shown = queue(app, root, "/admin/authors/normalize")
        (lastJobId() must beGreaterThan(999L)) and
          (shown must beSome(s"Author normalization queued (job ${lastJobId()})"))
      }
    }

    "name the reuse scan's job by its number, ungrouped" in {
      testDbApp { app =>
        val root = createRoot()
        pastJob999()
        val shown = queue(app, root, "/admin/contests/reuse/scan")
        (lastJobId() must beGreaterThan(999L)) and
          (shown must beSome(s"The scan is queued (job ${lastJobId()})."))
      }
    }

    "name a series batch by its number, ungrouped, on root's series page" in {
      testDbApp { app =>
        val root = createRoot()
        implicit val request: RequestHeader = FakeRequest(GET, "/admin/series").withCSRFToken
        implicit val messages: Messages = app.injector.instanceOf[MessagesApi].preferred(request)
        implicit val flash: Flash = Flash()
        val now = Instant.now()
        val batches = Seq(ContestChangeJdbc.Batch(1234L, root.getId, now, 2, None),
          ContestChangeJdbc.Batch(1233L, root.getId, now, 1, Some(1234L)))
        val page = views.html.series.adminSeries(root, Nil, Map.empty, batches, Map.empty, Nil, 0, Map.empty, Nil).body
        (page must contain("Undo batch #1234")) and (page must contain("Undone by batch #1234")) and
          (page must not(contain("1,234")))
      }
    }
  }
}
