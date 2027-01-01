package controllers
package jobs

import db.scalikejdbc.Round
import db.scalikejdbc.{PoolTxRunner, User}
import modules.BlockingExecutionContext
import org.apache.pekko.stream.Materializer
import play.api.Application
import play.api.i18n.MessagesApi
import play.api.libs.json.{JsNull, JsObject, JsString}
import play.api.mvc.ControllerComponents
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc.DB
import services.TestRoundServices
import services.distribution.RoundDistributionHandler
import services.imports.ImageImportHandler
import services.jobs._
import testkit.LogCapture
import testkit.ScopedAppDbSpec
import testkit.TestData
import testkit.Unique

import java.sql.SQLException

/** A failed job's status (N9): its JSON and the status line show a message key's text and a
  * logged reference, never the exception's text, which goes only to the log.
  */
class JobControllerSpec extends ScopedAppDbSpec {

  private val Secret = "Duplicate entry 'juror@example.com' for key 'users_email' at db-internal.example:3306"

  /** A job kind whose step crashes with a driver-like message. */
  private object Crashing extends JobHandler {
    val kind = "crashing"
    def step(job: Job, ctx: StepContext): StepResult = throw new SQLException(Secret)
  }

  private def setup(app: Application) = {
    val contest = TestData.insertContest("WLE", 2024, "Ukraine")
    val admin = TestData.createAccount(User("Admin", Unique.email("admin"), None, Set("admin"), contestId = contest.id))
    val scheduler = TestRoundServices.inlineScheduler(Crashing)
    val controller = new JobController(
      app.injector.instanceOf[ControllerComponents], scheduler, new BlockingExecutionContext(app.actorSystem),
      PoolTxRunner)
    (contest, admin, scheduler, controller)
  }

  private def statusRequest(jobId: Long, admin: User) =
    FakeRequest(GET, s"/admin/jobs/$jobId")
      .withSession(Secured.UserName -> admin.email, Secured.CurrentContestId -> admin.contestId.get.toString)
      .withHeaders("X-Requested-With" -> "XMLHttpRequest")
      .withCSRFToken

  "a failed job's status [A-06]" should {
    "show a message key and a logged reference, never the exception's text" in {
      testDbApp { app =>
        implicit val materializer: Materializer = app.materializer
        val (contest, admin, scheduler, controller) = setup(app)
        val (failed, logged) = LogCapture.ids(contests = contest.id).events(classOf[JobScheduler].getName) {
          val job = DB.localTx { implicit s =>
            scheduler.enqueue(NewJob(Crashing.kind, contestId = contest.id)).toOption.get
          }
          scheduler.started(job.id)
          scheduler.await(job.id)
        }
        val reference = failed.failure.flatMap(_.reference).getOrElse("")

        val result = runChecked(controller.status(failed.id))(statusRequest(failed.id, admin))
        val json = contentAsJson(result)
        val view = contentAsString(views.html.snippets.jobStatus(failed, "/admin/rounds")(
          app.injector.instanceOf[MessagesApi].preferred(Seq.empty), FakeRequest().withCSRFToken))
        val line = logged.find(_.getFormattedMessage.startsWith("job_crashed ")).get

        (failed.status === JobStatus.Failed) and (reference must not(beEmpty[String])) and
          (failed.error must beSome(not(contain("example")))) and
          (status(result) === OK) and
          ((json \ "status").as[String] === "failed") and
          ((json \ "errorKey").as[String] === JobError.CrashedKey) and
          ((json \ "errorReference").as[String] === reference) and
          ((json \ "error").as[String] must contain(reference)) and
          (contentAsString(result) must not(contain("example"))) and
          (view must contain(reference)) and (view must not(contain("example"))) and
          (line.getFormattedMessage must contain(s"ref=$reference")) and
          (line.getFormattedMessage must contain(
            s"job=${failed.id} kind=${Crashing.kind} contestId=${contest.getId} ")) and
          (line.getThrowableProxy.getMessage === Secret)
      }
    }

    "not show an older row's stored exception text" in {
      val legacy = JobError.decode(Secret)
      val json = JobError.decode("""{"key":"not.ours","args":["x"]}""")
      (legacy === JobError(JobError.UnknownKey)) and (json === JobError(JobError.UnknownKey)) and
        (JobError.decode(JobError.crashed("ab12cd34").encode) === JobError.crashed("ab12cd34"))
    }
  }

  "a job's status JSON" should {

    "carry the title of a job that names no round (an import), and none for a round's job, whose page labels it (#381)" in {
      testDbApp { app =>
        import play.api.libs.json.Json
        import scalikejdbc._
        val contest = TestData.insertContest("WLE", 2024, "Ukraine")
        val admin =
          TestData.createAccount(User("Admin", Unique.email("admin"), None, Set("admin"), contestId = contest.id))
        val round = TestData.insertRound(Round(None, 3, Some("Final"), contest.getId))
        def job(kind: String, subject: Option[Long], params: JsObject): Long = DB.localTx {
          implicit s =>
            sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, status, params, state, created_by)
                VALUES ($kind, ${contest.id}, ${subject.map(_ => "round")}, $subject, ${JobStatus.Failed},
                  ${Json.stringify(params)}, '{}', ${admin.getId})""".updateAndReturnGeneratedKey()
        }
        val imported = job(ImageImportHandler.Kind, None,
          Json.obj("contestId" -> contest.getId,
            "mode" -> ImageImportHandler.Mode.Import, "source" -> "Category:WLE 2024 images"))
        val distributed =
          job(RoundDistributionHandler.Kind, round.id, Json.obj("roundId" -> round.getId))
        def title(id: Long) = {
          val result = route(app, statusRequest(id, admin)).get
          (status(result), (contentAsJson(result) \ "title").toOption)
        }
        (title(imported) === (OK,
          Some(JsString("Importing files from Category:WLE 2024 images")))) and
          (title(distributed) === (OK, Some(JsNull)))
      }
    }
  }
}
