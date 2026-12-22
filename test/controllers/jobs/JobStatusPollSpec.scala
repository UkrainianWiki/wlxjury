package controllers.jobs

import com.google.inject.spi.{Elements, Message}
import controllers.JobController
import modules.AppModule
import org.specs2.mutable.Specification
import play.api.i18n.{DefaultMessagesApi, Lang, MessagesImpl}
import play.api.libs.json.JsObject
import play.api.{Configuration, Environment}
import services.jobs.{Job, JobScheduler, JobStatus}

import java.time.Instant
import scala.concurrent.duration._

/** How often a page polls a job it shows (`jobs.statusPollInterval`): read at start, refused outside 250 ms to 60 s, and given to
  * the page's script with each answer of `GET /admin/jobs/:id` (`pollMs`; job-status.js, job-wait.js,
  * round-form-wait.js). No app and no database: the start's check is read from AppModule's bindings as Guice records
  * them, without an injector.
  */
class JobStatusPollSpec extends Specification {
  sequential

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
        (settings("jobs.statusPollInterval" -> "250 milliseconds").statusPollInterval === 250.millis) and
        (settings("jobs.statusPollInterval" -> "1 minute").statusPollInterval === 60.seconds)
    }

    "refuse a value below 250 ms, zero or a negative one, so that the app doesn't start with it" in {
      Seq("249ms", "0s", "-1s").map(v =>
        settings("jobs.statusPollInterval" -> v) must throwA[IllegalArgumentException](
          "jobs.statusPollInterval must be from 250 ms to 60000 ms")).reduce(_ and _)
    }

    "refuse a value above 60 s, which a page's setTimeout could overflow into a poll without a pause" in {
      Seq("60001ms", "30 days").map(v =>
        settings("jobs.statusPollInterval" -> v) must throwA[IllegalArgumentException](
          "jobs.statusPollInterval must be from 250 ms to 60000 ms")).reduce(_ and _)
    }
  }

  "The app's start" should {
    "refuse a bad jobs.statusPollInterval in AppModule, before the migrations (an eager binding) run" in {
      def errors(poll: String) = {
        val env = Environment.simple()
        Elements.getElements(new AppModule(env, Configuration.load(env, Map("jobs.statusPollInterval" -> poll))))
          .toArray.toSeq.collect { case m: Message => m.getMessage }
      }
      (errors("500ms") must beEmpty) and
        (errors("30 days") must contain(contain("jobs.statusPollInterval must be from 250 ms to 60000 ms")).atLeastOnce)
    }
  }

  "A job's status answer" should {
    "tell the page when to ask again: pollMs, the setting in milliseconds" in {
      def pollMs(s: JobScheduler.Settings) =
        (JobController.json(running("some_kind"), None, new JobScheduler(Nil, s))(messages) \ "pollMs").as[Long]
      (pollMs(JobScheduler.Settings()) === 3000L) and
        (pollMs(JobScheduler.Settings(statusPollInterval = 500.millis)) === 500L)
    }
  }
}
