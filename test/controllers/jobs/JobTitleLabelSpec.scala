package controllers
package jobs

import db.scalikejdbc._
import flow.Phase
import org.jsoup.Jsoup
import play.api.Application
import play.api.i18n.{Lang, MessagesApi, MessagesImpl}
import play.api.libs.json.{JsObject, Json}
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import services.distribution.{
  RoundConflictsHandler,
  RoundDistributionHandler,
  RoundImageCheckHandler,
  RoundMembershipHandler,
  RoundRebalanceHandler,
  SourcePreview
}
import services.jobs.{JobJdbc, JobScheduler, JobStatus, JobTitle}
import testkit.SignIn._
import testkit.{RoundPhaseFixtures, ScopedAppDbSpec}
import views.JobTitleText

import scala.concurrent.Future

/** A job's title names its round as the round's heading does (`views.JobTitleText`, `views.RoundLabel`): "round 3" for
  * a round with no name, "round “Final”" for a named one, never by its id; in the job's line on the Rounds page
  * (`.job-status-label`), for every kind of job a round's line shows, and as a page labels the round's other jobs (a
  * source preview, a file list repair). Its status JSON has no title for a round's job (its page labels it). The round's
  * number is set far from its id, so that the one is never read for the other.
  */
class JobTitleLabelSpec extends ScopedAppDbSpec with RoundPhaseFixtures {

  /** A kind of job a round's line shows: its name, its `kind`, its params, and its title with the round's label. */
  private final case class Kind(name: String, kind: String, params: (PhaseContest, Round) => JsObject,
      title: (PhaseContest, String) => String)

  private val Kinds = Seq(
    Kind("review fill", RoundDistributionHandler.Kind,
      (_, r) =>
        Json.obj("roundId" -> r.getId,
          "mode" -> RoundDistributionHandler.Mode.Fill, "fromReview" -> true, "reapply" -> true),
      (_, l) => s"Selecting the images of round $l for review"),
    Kind("distribution", RoundDistributionHandler.Kind, (_, r) => Json.obj("roundId" -> r.getId),
      (_, l) => s"Distributing images to round $l"),
    Kind("juror add", RoundRebalanceHandler.Kind, (c, _) => Json.obj("add" -> c.jurors.head.getId),
      (c, l) => s"Adding juror #${c.jurors.head.getId} to round $l"),
    Kind("reassign", RoundRebalanceHandler.Kind,
      (c, _) =>
        Json.obj("from" -> c.jurors.head.getId,
          "receivers" -> Seq(c.jurors(1).getId)),
      (c, l) => s"Reassigning juror #${c.jurors.head.getId}'s unrated files in round $l"),
    Kind("jurors per file", RoundRebalanceHandler.Kind,
      (_, _) =>
        Json.obj(
          "action" -> RoundRebalanceHandler.Action.Quorum, "from" -> 0, "to" -> 2),
      (_, l) => s"Changing the jurors per file of round $l from 0 to 2"),
    Kind("source edit", RoundMembershipHandler.Kind,
      (_, r) =>
        Json.obj("roundId" -> r.getId,
          "previewJobId" -> 0, "action" -> "source_edit", "voted" -> "keep", "reason" -> "Why"),
      (_, l) => s"Applying a change of the files of round $l"),
    Kind("conflicts", RoundConflictsHandler.Kind,
      (_, r) =>
        Json.obj("roundId" -> r.getId,
          "action" -> RoundConflictsHandler.Action.Disqualify, "asked" -> 1),
      (_, l) => s"Disqualifying conflicts of interest in round $l")
  )

  /** Kinds a round's other pages show (the source preview's page, Matching files' repair), not its line. */
  private val OtherKinds = Seq(
    Kind("source preview", SourcePreview.Kind, (_, r) => Json.obj("roundId" -> r.getId),
      (_, l) => s"Previewing a change of the files of round $l"),
    Kind("file list repair", RoundImageCheckHandler.Kind, (_, r) => Json.obj("roundId" -> r.getId),
      (_, l) => s"Repairing the file list of round $l"))

  /** A failed `kind` job of the round as stored, the newest of its key (no dedupe key). */
  private def failedJob(c: PhaseContest, r: Round, kind: Kind): Long = DB.localTx { implicit s =>
    sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, status, params, state, created_by)
          VALUES (${kind.kind}, ${c.id}, ${RoundDistributionHandler.SubjectType}, ${r.getId}, ${JobStatus.Failed},
            ${Json.stringify(kind.params(c, r))}, '{}', ${c.admin.getId})""".updateAndReturnGeneratedKey()
  }

  private def signed[A](c: PhaseContest, r: FakeRequest[A]) =
    r.signedInAs(c.admin, Some(c.id)).withCSRFToken

  private def get(app: Application, c: PhaseContest, path: String): Future[Result] =
    route(app, signed(c, FakeRequest(GET, path))).get

  /** The job's label on the Rounds page, and the title in its status JSON (none for a round's job). */
  private def shown(app: Application, c: PhaseContest, id: Long): (String, Option[String]) = {
    val page = Jsoup.parse(contentAsString(get(app, c, s"/admin/rounds?contestId=${c.id}")))
    val json = route(app,
      signed(c, FakeRequest(GET, s"/admin/jobs/$id").withHeaders("X-Requested-With" -> "XMLHttpRequest"))).get
    (page.select(s"#job-status-label-$id").text, (contentAsJson(json) \ "title").asOpt[String])
  }

  /** Each of [[OtherKinds]]' titles as a page makes it ([[views.JobTitleText]], the round read): (its name, the text). */
  private def others(app: Application, c: PhaseContest, r: Round): Seq[(String, String)] = {
    val jobs = app.injector.instanceOf[JobScheduler]
    val messages = MessagesImpl(Lang("en"), app.injector.instanceOf[MessagesApi])
    OtherKinds.map(k => k.name -> JobTitleText(jobs.title(JobJdbc.findById(failedJob(c, r, k)).get))(messages))
  }

  /** An open round whose number is far from its id, with `name`. */
  private def openRound(c: PhaseContest, name: Option[String]): Round = {
    val r = roundIn(c, Phase.Open)
    sql"UPDATE round SET number = ${r.getId + 40}, name = $name WHERE id = ${r.getId}".update()
    Round.findById(r.getId).get
  }

  "a job's title" should {

    "name a round with no name by its number, never by its id, on the Rounds page and in the job's status" in {
      testDbApp { app =>
        val c = phaseContest()
        val r = openRound(c, None)
        val found = Kinds.map { kind =>
          val id = failedJob(c, r, kind)
          (kind.name, shown(app, c, id))
        }
        val other = others(app, c, r)
        val want = Kinds.map(k => (k.name, (k.title(c, r.number.toString), None)))
        (found === want) and (other === OtherKinds.map(k => k.name -> k.title(c, r.number.toString))) and
          ((found.map(_._2._1) ++ other.map(_._2)).filter(_.contains(s"round ${r.getId}")) aka "by its id" must beEmpty)
      }
    }

    "name a named round by its name in quotes" in {
      testDbApp { app =>
        val c = phaseContest()
        val r = openRound(c, Some("Final"))
        val found = Kinds.map(kind => (kind.name, shown(app, c, failedJob(c, r, kind))))
        (found === Kinds.map(k => (k.name, (k.title(c, "“Final”"), None)))) and
          (others(app, c, r) === OtherKinds.map(k => k.name -> k.title(c, "“Final”")))
      }
    }

    "say \"?\" for a round that no longer exists, never its id, in the reader's language" in {
      testDbApp { app =>
        val api = app.injector.instanceOf[MessagesApi]
        // a fixed id below the database's 1,000,000 (testing practices §2.1a): no round has it
        val gone = JobTitle.OfRound("job.title.round.distribute", Some(987654L))
        (JobTitleText(gone)(MessagesImpl(Lang("en"), api)) === "Distributing images to round ?") and
          (JobTitleText(gone)(MessagesImpl(Lang("uk"), api)) === "Розподіл зображень у раунд ?") and
          (JobTitleText(JobTitle.OfRound("job.title.round.distribute", None))(MessagesImpl(Lang("en"), api)) ===
            "Distributing images to round ?")
      }
    }
  }
}
