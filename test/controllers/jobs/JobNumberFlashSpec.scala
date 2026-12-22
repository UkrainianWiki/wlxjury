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
import testkit.CleanTablesEachExample
import testkit.TestData.createRoot
import testkit.{AppDbSpec, SerialGroup}

import java.time.Instant

/** A job's number in the flash message of the actions that queue one (the image check, the
  * author normalisation, the reuse scan) is shown as the job page's address has it: "job 1234",
  * not grouped as a number ("job 1,234"). Production's job ids are past 999. So is a series
  * batch's number on root's series page (its Undo button's label, "Undone by batch").
  */
class JobNumberFlashSpec extends AppDbSpec with SerialGroup with CleanTablesEachExample {
  override protected def serialReason: String =
    "queues the round-images check and the reuse scan, each under one global dedupe key"

  override protected def cleanTablesReason: String =
    "root-wide jobs over every stored file: the author normalisation and the reuse scan read every file and contest, and other specs' files with credit templates reach the refusing Commons source"

  /** The latest job root queued: the example's (the request records its account as the job's creator). */
  private def lastJobId(root: User): Long =
    sql"SELECT MAX(id) FROM job WHERE created_by = ${root.getId}".map(_.long(1)).single().get

  private def queue(app: Application, root: User, path: String): Option[String] = {
    val result = route(app,
      FakeRequest(POST, path).withSession(Secured.UserName -> root.email)
        .withFormUrlEncodedBody().withCSRFToken)
      .get
    status(result) must_=== SEE_OTHER
    flash(result).get("success")
  }

  // the tests' job ids are past 999 already: the database assigns ids from 1,000,000 (testing practices §2.1a)
  "the flash message of a job queued past job 999" should {

    "name the image check's job by its number, ungrouped" in {
      testDbApp { app =>
        val root = createRoot()
        val shown = queue(app, root, "/admin/round-images/check")
        (lastJobId(root) must beGreaterThan(999L)) and
          (shown must beSome(s"Repair of every round's file list queued (job ${lastJobId(root)})"))
      }
    }

    "name the author normalisation's job by its number, ungrouped" in {
      testDbApp { app =>
        val root = createRoot()
        val shown = queue(app, root, "/admin/authors/normalize")
        (lastJobId(root) must beGreaterThan(999L)) and
          (shown must beSome(s"Author normalization queued (job ${lastJobId(root)})"))
      }
    }

    "name the reuse scan's job by its number, ungrouped" in {
      testDbApp { app =>
        val root = createRoot()
        val shown = queue(app, root, "/admin/contests/reuse/scan")
        (lastJobId(root) must beGreaterThan(999L)) and
          (shown must beSome(s"The scan is queued (job ${lastJobId(root)})."))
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
