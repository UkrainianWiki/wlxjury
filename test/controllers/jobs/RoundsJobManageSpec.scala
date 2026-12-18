package controllers
package jobs

import db.scalikejdbc._
import flow.Phase
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import play.api.Application
import play.api.libs.json.{JsObject, Json}
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import services.distribution.{
  RoundConflictsHandler,
  RoundDistributionHandler,
  RoundMembershipHandler,
  RoundRebalanceHandler
}
import services.jobs.{JobJdbc, JobStatus}
import services.series.{ContestSeries, SeriesAdmins}
import testkit.SignIn._
import testkit.TestData
import testkit.{AppDbSpec, RoundPhaseFixtures}

import scala.concurrent.Future

/** The Rounds page's job column (`rounds.scala.html`) against the job's own endpoints (`JobController`: its status, Cancel
  * and Retry, one rule, `JobController.mayManage`): for every viewer who opens the page, every kind of job the column
  * shows, and a round of every phase (`RoundPhaseFixtures`), the line's buttons and its poll are offered exactly where
  * the job's status, Cancel and Retry answer the viewer. Since the maintainer's decision of 2026-12-10 an admin or root
  * who judges an open round manages its jobs, so every viewer of the page is offered every line; a line the endpoints
  * refused would be drawn not at all. The jobs are rows, failed (so that Cancel and Retry are both drawn), never run.
  */
class RoundsJobManageSpec extends AppDbSpec with RoundPhaseFixtures {

  private final case class Who(name: String, user: User, current: Long)

  /** A kind of job the column shows: its name in the table, its `kind`, its params. */
  private final case class Kind(name: String, kind: String, params: (PhaseContest, Round) => JsObject)

  private val Distribution = Kind("distribution", RoundDistributionHandler.Kind,
    (_, r) =>
      Json.obj("roundId" -> r.getId,
        "mode" -> RoundDistributionHandler.Mode.Fill, "fromReview" -> true, "reapply" -> true))
  private val JurorAdd = Kind("juror add", RoundRebalanceHandler.Kind, (c, _) => Json.obj("add" -> c.jurors.head.getId))
  private val Reassign = Kind("reassign", RoundRebalanceHandler.Kind,
    (c, _) =>
      Json.obj("from" -> c.jurors.head.getId,
        "receivers" -> Seq(c.jurors(1).getId)))
  private val Quorum = Kind("jurors per file", RoundRebalanceHandler.Kind,
    (_, _) =>
      Json.obj(
        "action" -> RoundRebalanceHandler.Action.Quorum, "from" -> 0, "to" -> 2))
  private val SourceEdit = Kind("source edit", RoundMembershipHandler.Kind,
    (_, r) =>
      Json.obj("roundId" -> r.getId,
        "previewJobId" -> 0, "action" -> "source_edit", "voted" -> "keep", "reason" -> "Why"))
  private val Conflicts = Kind("conflicts", RoundConflictsHandler.Kind,
    (_, r) =>
      Json.obj("roundId" -> r.getId,
        "action" -> RoundConflictsHandler.Action.Disqualify, "asked" -> 1))

  private val Kinds = Seq(Distribution, JurorAdd, Reassign, Quorum, SourceEdit, Conflicts)

  /** A failed `kind` job of the round as stored, the newest of its key; no dedupe key (the round may hold a queued job). */
  private def failedJob(c: PhaseContest, r: Round, kind: Kind, state: JsObject = Json.obj()): Long =
    DB.localTx { implicit s =>
      sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, status, params, state, created_by)
            VALUES (${kind.kind}, ${c.id}, ${RoundDistributionHandler.SubjectType}, ${r.getId}, ${JobStatus.Failed},
              ${Json.stringify(kind.params(c, r))}, ${Json.stringify(state)}, ${c.admin.getId})""".updateAndReturnGeneratedKey()
    }

  /** The viewers who open the page (root, its admin, the admin who judges the rounds given out, root who judges them
    * too, the admin who judges them whose session is in another contest they administer, a series admin whose series
    * reaches the contest), and those it refuses (an organizer, another contest's admin).
    */
  private def accounts(c: PhaseContest): (Seq[Who], Seq[Who]) = {
    val other = phaseContest("WLE", "Nepal")
    val series = ContestSeries.createSeriesTx("Ukraine", Some("wlm"), Some("Ukraine"), None, c.root.getId).toOption.get
    require(ContestSeries.setSeries(c.id, Some(series), c.root.getId, None).isRight, "the contest in the series")
    val sa = TestData.createAccount(
      User("series-admin@example.com", "series-admin@example.com", None, Set(User.ORG_COM_ROLES.head),
        Some("hash"), c.contest.id))
    require(SeriesAdmins.grant(c.root, series, sa.getId, Some(c.contest.year), None).isRight, "the grant")
    UserContestJdbc.delete(sa.getId, c.id)
    UserContestJdbc.createMembership(c.adminJuror.getId, other.id, User.ADMIN_ROLE)
    (
      Seq(Who("root", c.root, c.id), Who("admin", c.admin, c.id), Who("admin who judges", c.adminJuror, c.id),
        Who("root who judges", c.root, c.id), Who("admin who judges, session in another contest", c.adminJuror, other.id),
        Who("series admin", sa, c.id)),
      Seq(Who("organizer", c.organizer, c.id), Who("other contest's admin", other.admin, other.id)))
  }

  /** Root a juror of every round the admin who judges is a juror of, with a juror's membership of the contest. */
  private def rootJudges(c: PhaseContest): Unit = {
    UserContestJdbc.createMembership(c.root.getId, c.id, User.JURY_ROLE)
    DB.autoCommit(implicit s => sql"""INSERT INTO round_user (user_id, round_id, role, active)
        SELECT ${c.root.getId}, round_id, role, active FROM round_user WHERE user_id = ${c.adminJuror.getId}""".update())
  }

  private def signed[A](who: Who, r: FakeRequest[A]) =
    r.signedInAs(who.user, Some(who.current)).withCSRFToken

  private def get(app: Application, who: Who, path: String): Future[Result] =
    route(app, signed(who, FakeRequest(GET, path))).get

  /** The job's status as the line's poll asks it (`JobController.status`): 200, or the 404 of a job not the viewer's. */
  private def poll(app: Application, who: Who, id: Long): Int =
    status(route(app,
      signed(who, FakeRequest(GET, s"/admin/jobs/$id").withHeaders("X-Requested-With" -> "XMLHttpRequest"))).get)

  private def post(app: Application, who: Who, path: String): Future[Result] =
    route(app, signed(who, FakeRequest(POST, path).withFormUrlEncodedBody("returnTo" -> "/admin/rounds"))).get

  private def rounds(c: PhaseContest) = s"/admin/rounds?contestId=${c.id}"

  private def row(app: Application, who: Who, c: PhaseContest, r: Round): Element =
    Jsoup.parse(contentAsString(get(app, who, rounds(c)))).selectFirst(s"tbody tr.round-row[data-round=${r.getId}]")

  /** What of the job's line the row offers: its poll (`.job-status`), its Cancel or Retry form. */
  private def offered(row: Element, id: Long): Boolean =
    row.select(s""".job-status[data-src="/admin/jobs/$id"], form[action="/admin/jobs/$id/cancel"], """ +
      s"""form[action="/admin/jobs/$id/retry"]""")
      .size > 0

  /** Cancel's and Retry's answers to `who` for the job `id` as drawn, made done for the two POSTs so that they act on
    * nothing (a done job is neither cancelled nor retried: refused after the job's own rule, with the page again), then
    * failed again: the 404 of a job not the viewer's, or the 303 back.
    */
  private def acts(app: Application, who: Who, id: Long): (Int, Int) = {
    DB.autoCommit(implicit s => sql"UPDATE job SET status = ${JobStatus.Done} WHERE id = $id".update())
    try (status(post(app, who, s"/admin/jobs/$id/cancel")), status(post(app, who, s"/admin/jobs/$id/retry")))
    finally DB.autoCommit(implicit s => sql"UPDATE job SET status = ${JobStatus.Failed} WHERE id = $id".update())
  }

  /** One cell of the table: a viewer, a kind of job, a round's phase; what the page offered and what the endpoints said. */
  private final case class Cell(who: String, kind: String, phase: String, offered: Boolean, poll: Int, cancel: Int,
      retry: Int) {
    def allowed: Boolean = poll == OK

    /** The three endpoints agree: all answer the viewer, or none. */
    def agrees: Boolean = (poll == OK) == (cancel == SEE_OTHER) && (poll == OK) == (retry == SEE_OTHER)
  }

  "the Rounds page's job column" should {

    "offer a job's Cancel, Retry and poll exactly where its status, Cancel and Retry answer the viewer, for every viewer of the page, every kind of job the column shows and a round of every phase: every viewer, the admin and root who judge an open round included [point 1, point 4, 2026-12-10]" in {
      testDbApp { app =>
        val c = phaseContest()
        val (viewers, refusedPage) = accounts(c)
        val named = Phase.all.map(p => roundIn(c, p).getId -> p.id).toMap
        rootJudges(c)
        // a frozen-for-other round's next round, being created, is one more
        val all = Round.findByContest(c.id).map(r => named.getOrElse(r.getId, "next of frozen-for-other") -> r)
        val pages = viewers.map(w => w.name -> status(get(app, w, rounds(c))))
        val cells = Kinds.flatMap { kind =>
          val jobs = all.map { case (phase, r) => (phase, r, failedJob(c, r, kind)) }
          viewers.flatMap { who =>
            val d = Jsoup.parse(contentAsString(get(app, who, rounds(c))))
            jobs.map { case (phase, r, id) =>
              val tr = d.selectFirst(s"tbody tr.round-row[data-round=${r.getId}]")
              val (cancel, retry) = acts(app, who, id)
              Cell(who.name, kind.name, phase, offered(tr, id), poll(app, who, id), cancel, retry)
            }
          }
        }
        cells.filterNot(_.allowed).groupBy(c => (c.who, c.kind)).toSeq.sortBy(_._1).foreach { case ((who, kind), cs) =>
          println(s"RoundsJobManageSpec refused: $who, $kind: ${cs.map(_.phase).sorted.mkString(", ")}")
        }
        (pages.filterNot(_._2 == OK) must beEmpty) and
          (refusedPage.map(w => w.name -> status(get(app, w, rounds(c)))) === refusedPage.map(_.name -> FORBIDDEN)) and
          (cells.size === Kinds.size * viewers.size * all.size) and
          // the poll, Cancel and Retry answer alike, and the line is offered where they answer, never where they don't
          (cells.filterNot(_.agrees).map(c => (c.who, c.kind, c.phase, c.poll, c.cancel, c.retry)) must beEmpty) and
          (cells.filter(c => c.offered != c.allowed).map(c => (c.who, c.kind, c.phase, c.offered)) must beEmpty) and
          // nobody the page admits is refused a job of its rounds: the admin and root who judge an open round included
          (cells.filterNot(_.allowed).map(c => (c.who, c.kind, c.phase)) must beEmpty) and
          // the column draws no line of a job as text: none is left for a viewer refused its endpoints
          (contentAsString(get(app, viewers(2), rounds(c))) must not(contain("round-job-text")))
      }
    }

    "draw Cancel for the admin who judges the open round, whose POST to JobController.cancel cancels it, as for the round's admin who does not judge it [point 1, 2026-12-10]" in {
      testDbApp { app =>
        val c = phaseContest()
        // an open round each, its source edit failed
        val seen = Seq(Who("admin who judges", c.adminJuror, c.id), Who("admin", c.admin, c.id)).map { who =>
          val r = roundIn(c, Phase.Open)
          val id = failedJob(c, r, SourceEdit)
          val drawn = row(app, who, c, r).select(s"""form.job-cancel[action="/admin/jobs/$id/cancel"]""").size
          val cancelled = status(post(app, who, s"/admin/jobs/$id/cancel"))
          (drawn, cancelled, JobJdbc.findById(id).map(_.status))
        }
        seen === Seq((1, SEE_OTHER, Some(JobStatus.Cancelled)), (1, SEE_OTHER, Some(JobStatus.Cancelled)))
      }
    }

    "keep root's Abandon of a source edit failed after saving its change, root's alone, also for root who judges the open round, beside the line's buttons; the admin never [point 2]" in {
      testDbApp { app =>
        val c = phaseContest()
        val r = roundIn(c, Phase.Open)
        val id =
          failedJob(c, r, SourceEdit, Json.obj("phase" -> "remove", "committed" -> true, "sourceVersion" -> 999999))
        val root = Who("root", c.root, c.id)
        val abandon = s"""form.round-membership-abandon[data-job=$id]"""
        val notJudging = row(app, root, c, r)
        r.addUsers(Seq(RoundUser(r.getId, c.root.getId, "jury", active = true)))
        val judging = row(app, root, c, r)
        val admin = row(app, Who("admin", c.admin, c.id), c, r)
        (notJudging.select(abandon).size === 1) and (offered(notJudging, id) must beTrue) and
          // judging it: the same line, Abandon still offered (its POST asks root alone)
          (judging.select(abandon).size === 1) and (offered(judging, id) must beTrue) and
          (admin.select(abandon).size === 0) and (offered(admin, id) must beTrue)
      }
    }
  }
}
