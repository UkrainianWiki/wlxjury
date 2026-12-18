package controllers.jobs

import controllers.JobController
import org.specs2.mutable.Specification
import play.api.Configuration
import play.api.i18n.{DefaultMessagesApi, Lang, MessagesImpl}
import play.api.libs.json.JsObject
import services.jobs.{Job, JobScheduler, JobStatus}

import java.time.Instant
import scala.concurrent.duration._

/** How often a page polls a job it shows (`jobs.statusPollInterval`): read at start, refused below 250 ms, and given to
  * the page's script with each answer of `GET /admin/jobs/:id` (`pollMs`; job-status.js, job-wait.js,
  * round-form-wait.js). Values only: no app, no database.
  */
class JobStatusPollSpec extends Specification {

  private def settings(entries: (String, Any)*) = JobScheduler.Settings.from(Configuration(entries: _*))

  private val messages = MessagesImpl(Lang("en"), new DefaultMessagesApi())

  private def running(kind: String) = Job(id = 1L, kind = kind, contestId = None, subjectType = None, subjectId = None,
    dedupeKey = None, status = JobStatus.Running, params = JsObject.empty, state = JsObject.empty, progressDone = None,
    progressTotal = None, progressUnit = None, error = None, attempts = 0, createdBy = None, owner = None,
    createdAt = Instant.EPOCH, startedAt = None, updatedAt = None, finishedAt = None, heartbeatAt = None)

  "jobs.statusPollInterval" should {
    "be 3 seconds by default" in {
      settings().statusPollInterval === 3.seconds
    }

    "be read as a duration" in {
      (settings("jobs.statusPollInterval" -> "500ms").statusPollInterval === 500.millis) and
        (settings("jobs.statusPollInterval" -> "250 milliseconds").statusPollInterval === 250.millis)
    }

    "refuse a value below 250 ms, zero or a negative one, so that the app doesn't start with it" in {
      Seq("249ms", "0s", "-1s").map(v =>
        settings("jobs.statusPollInterval" -> v) must throwA[IllegalArgumentException](
          "jobs.statusPollInterval must be at least 250 ms")).reduce(_ and _)
    }
  }

  "A job's status answer" should {
    "tell the page when to ask again: pollMs, the setting in milliseconds" in {
      def pollMs(s: JobScheduler.Settings) =
        (JobController.json(running("some_kind"), new JobScheduler(Nil, s))(messages) \ "pollMs").as[Long]
      (pollMs(JobScheduler.Settings()) === 3000L) and
        (pollMs(JobScheduler.Settings(statusPollInterval = 500.millis)) === 500L)
    }
  }
}
