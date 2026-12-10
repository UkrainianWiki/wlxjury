package controllers

import db.scalikejdbc._
import flow.Phase
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import play.api.Application
import play.api.libs.json.{JsObject, Json}
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.{FakeRequest, PlaySpecification}
import scalikejdbc._
import services.distribution.{RoundConflictsHandler, RoundDistributionHandler, RoundMembershipHandler, RoundRebalanceHandler}
import services.jobs.{JobJdbc, JobStatus}
import services.series.{ContestSeries, SeriesAdmins}

import scala.concurrent.Future

/** The Rounds page's job column (`rounds.scala.html`) against the job's own endpoints (`JobController`: its status, Cancel
  * and Retry, one rule, `JobController.mayManage`): for every viewer who opens the page, every kind of job the column
  * shows, and a round of every phase (`RoundPhaseFixtures`), the line's buttons and its poll are offered exactly where
  * the job's status answers the viewer; elsewhere the job's label and its state as text, as Matching files' Disqualified
  * tab shows its conflicts job to one who may not manage it. The jobs are rows, failed (so that Cancel and Retry are
  * both drawn), never run.
  */
class RoundsJobManageSpec extends PlaySpecification with PlayTestDb with RoundPhaseFixtures {

  sequential

  private final case class Who(name: String, user: User, current: Long)

  /** A kind of job the column shows: its name in the table, its `kind`, its params. */
  private final case class Kind(name: String, kind: String, params: (PhaseContest, Round) => JsObject)

  private val Distribution = Kind("distribution", RoundDistributionHandler.Kind, (_, r) => Json.obj("roundId" -> r.getId,
    "mode" -> RoundDistributionHandler.Mode.Fill, "fromReview" -> true, "reapply" -> true))
  private val JurorAdd = Kind("juror add", RoundRebalanceHandler.Kind, (c, _) => Json.obj("add" -> c.jurors.head.getId))
  private val Reassign = Kind("reassign", RoundRebalanceHandler.Kind, (c, _) => Json.obj("from" -> c.jurors.head.getId,
    "receivers" -> Seq(c.jurors(1).getId)))
  private val Quorum = Kind("jurors per file", RoundRebalanceHandler.Kind, (_, _) => Json.obj(
    "action" -> RoundRebalanceHandler.Action.Quorum, "from" -> 0, "to" -> 2))
  private val SourceEdit = Kind("source edit", RoundMembershipHandler.Kind, (_, r) => Json.obj("roundId" -> r.getId,
    "previewJobId" -> 0, "action" -> "source_edit", "voted" -> "keep", "reason" -> "Why"))
  private val Conflicts = Kind("conflicts", RoundConflictsHandler.Kind, (_, r) => Json.obj("roundId" -> r.getId,
    "action" -> RoundConflictsHandler.Action.Disqualify, "asked" -> 1))

  private val Kinds = Seq(Distribution, JurorAdd, Reassign, Quorum, SourceEdit, Conflicts)

  /** A failed `kind` job of the round as stored, the newest of its key; no dedupe key (the round may hold a queued job). */
  private def failedJob(c: PhaseContest, r: Round, kind: Kind, state: JsObject = Json.obj()): Long =
    DB.localTx { implicit s =>
      sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, status, params, state, created_by)
            VALUES (${kind.kind}, ${c.id}, ${RoundDistributionHandler.SubjectType}, ${r.getId}, ${JobStatus.Failed},
              ${Json.stringify(kind.params(c, r))}, ${Json.stringify(state)}, ${c.admin.getId})""".updateAndReturnGeneratedKey()
    }

  /** The viewers who open the page (root, its admin, the admin who judges the rounds given out, a series admin whose
    * series reaches the contest), and those it refuses (an organizer, another contest's admin).
    */
  private def accounts(c: PhaseContest): (Seq[Who], Seq[Who]) = {
    val other  = phaseContest("WLE", "Nepal")
    val series = ContestSeries.createSeriesTx("Ukraine", Some("wlm"), Some("Ukraine"), None, c.root.getId).toOption.get
    require(ContestSeries.setSeries(c.id, Some(series), c.root.getId, None).isRight, "the contest in the series")
    val sa = User.create(User("series-admin@example.com", "series-admin@example.com", None, Set(User.ORG_COM_ROLES.head),
      Some("hash"), c.contest.id))
    require(SeriesAdmins.grant(c.root, series, sa.getId, Some(c.contest.year), None).isRight, "the grant")
    UserContestJdbc.delete(sa.getId, c.id)
    (Seq(Who("root", c.root, c.id), Who("admin", c.admin, c.id), Who("admin who judges", c.adminJuror, c.id),
      Who("series admin", sa, c.id)),
      Seq(Who("organizer", c.organizer, c.id), Who("other contest's admin", other.admin, other.id)))
  }

  private def signed[A](who: Who, r: FakeRequest[A]) =
    r.withSession(Secured.UserName -> who.user.email, Secured.CurrentContestId -> who.current.toString).withCSRFToken

  private def get(app: Application, who: Who, path: String): Future[Result] = route(app, signed(who, FakeRequest(GET, path))).get

  /** The job's status as the line's poll asks it (`JobController.status`): 200, or the 404 of a job not the viewer's. */
  private def poll(app: Application, who: Who, id: Long): Int =
    status(route(app, signed(who, FakeRequest(GET, s"/admin/jobs/$id").withHeaders("X-Requested-With" -> "XMLHttpRequest"))).get)

  private def post(app: Application, who: Who, path: String): Future[Result] =
    route(app, signed(who, FakeRequest(POST, path).withFormUrlEncodedBody("returnTo" -> "/admin/rounds"))).get

  private def rounds(c: PhaseContest) = s"/admin/rounds?contestId=${c.id}"

  private def row(app: Application, who: Who, c: PhaseContest, r: Round): Element =
    Jsoup.parse(contentAsString(get(app, who, rounds(c)))).selectFirst(s"tbody tr.round-row[data-round=${r.getId}]")

  /** What of the job's line the row offers: its poll (`.job-status`), its Cancel or Retry form. */
  private def offered(row: Element, id: Long): Boolean =
    row.select(s""".job-status[data-src="/admin/jobs/$id"], form[action="/admin/jobs/$id/cancel"], """ +
      s"""form[action="/admin/jobs/$id/retry"]""").size > 0

  /** One cell of the table: a viewer, a kind of job, a round's phase; what the page offered and what the endpoint said. */
  private final case class Cell(who: String, kind: String, phase: String, offered: Boolean, allowed: Boolean,
      label: String, text: String)

  /** The phases where the admin who judges the rounds given out is a juror of an open round (`Round.openCond`). */
  private val JudgedOpen = Seq(Phase.Open, Phase.HeldOpen, Phase.FrozenForOther, Phase.LeftFrozen).map(_.id)

  "the Rounds page's job column" should {

    "offer a job's Cancel, Retry and poll exactly where its status answers the viewer, for every viewer of the page, every kind of job the column shows and a round of every phase; elsewhere its label and state as text [point 1, point 3]" in {
      testDbApp { app =>
        val c = phaseContest()
        val (viewers, refusedPage) = accounts(c)
        val named = Phase.all.map(p => roundIn(c, p).getId -> p.id).toMap
        // a frozen-for-other round's next round, being created, is one more
        val all = Round.findByContest(c.id).map(r => named.getOrElse(r.getId, "next of frozen-for-other") -> r)
        val pages = viewers.map(w => w.name -> status(get(app, w, rounds(c))))
        val cells = Kinds.flatMap { kind =>
          val jobs = all.map { case (phase, r) => (phase, r, failedJob(c, r, kind)) }
          viewers.flatMap { who =>
            val d = Jsoup.parse(contentAsString(get(app, who, rounds(c))))
            jobs.map { case (phase, r, id) =>
              val tr = d.selectFirst(s"tbody tr.round-row[data-round=${r.getId}]")
              Cell(who.name, kind.name, phase, offered(tr, id), poll(app, who, id) == OK,
                tr.select(s".round-job-label[data-job=$id]").text, tr.select(s".round-job-text[data-job=$id]").text)
            }
          }
        }
        val refused = cells.filterNot(_.allowed)
        // the table of point 3: who is refused which kind in which phases
        refused.groupBy(c => (c.who, c.kind)).toSeq.sortBy(_._1).foreach { case ((who, kind), cs) =>
          println(s"RoundsJobManageSpec refused: $who, $kind: ${cs.map(_.phase).sorted.mkString(", ")}")
        }
        val expected = (for (k <- Seq(Quorum, SourceEdit, Conflicts); p <- JudgedOpen) yield ("admin who judges", k.name, p)).toSet
        (pages.filterNot(_._2 == OK) must beEmpty) and
          (refusedPage.map(w => w.name -> status(get(app, w, rounds(c)))) === refusedPage.map(_.name -> FORBIDDEN)) and
          (cells.size === Kinds.size * viewers.size * all.size) and
          // offered where it works, never where it answers 404
          (cells.filter(c => c.offered != c.allowed).map(c => (c.who, c.kind, c.phase, c.offered)) must beEmpty) and
          // only the admin who judges an open round, and only for the jobs whose handler asks the own-votes rule
          (refused.map(c => (c.who, c.kind, c.phase)).toSet === expected) and
          // to whom it refuses: the job's title and its state, as text
          (refused.filterNot(c => c.label.nonEmpty && c.text.startsWith("Failed")) must beEmpty) and
          (cells.filter(c => c.allowed && (c.label.nonEmpty || c.text.nonEmpty)) must beEmpty)
      }
    }

    "not draw Cancel for the admin who judges the open round, whose POST to JobController.cancel answers 404 and changes nothing; the round's admin who does not judge it keeps Cancel, and it cancels [point 1]" in {
      testDbApp { app =>
        val c = phaseContest()
        val r = roundIn(c, Phase.Open)
        val id = failedJob(c, r, SourceEdit)
        val judging = Who("admin who judges", c.adminJuror, c.id)
        val admin = Who("admin", c.admin, c.id)
        val judgingRow = row(app, judging, c, r)
        val refused = status(post(app, judging, s"/admin/jobs/$id/cancel"))
        val after = JobJdbc.findById(id).map(_.status)
        val adminRow = row(app, admin, c, r)
        val cancelled = status(post(app, admin, s"/admin/jobs/$id/cancel"))
        // the Cancel drawn, and its POST's answer, side by side
        ((judgingRow.select(s"""form.job-cancel[action="/admin/jobs/$id/cancel"]""").size, refused) === ((0, NOT_FOUND))) and
          (judgingRow.select(".job-status").size === 0) and (after must beSome(JobStatus.Failed)) and
          (adminRow.select(s"""form.job-cancel[action="/admin/jobs/$id/cancel"]""").size === 1) and
          (cancelled === SEE_OTHER) and (JobJdbc.findById(id).map(_.status) must beSome(JobStatus.Cancelled))
      }
    }

    "keep root's Abandon of a source edit failed after saving its change, root's alone, also for root who judges the open round; the admin never [point 2]" in {
      testDbApp { app =>
        val c = phaseContest()
        val r = roundIn(c, Phase.Open)
        val id = failedJob(c, r, SourceEdit, Json.obj("phase" -> "remove", "committed" -> true, "sourceVersion" -> 999999))
        val root = Who("root", c.root, c.id)
        val abandon = s"""form.round-membership-abandon[data-job=$id]"""
        val notJudging = row(app, root, c, r)
        r.addUsers(Seq(RoundUser(r.getId, c.root.getId, "jury", active = true)))
        val judging = row(app, root, c, r)
        val admin = row(app, Who("admin", c.admin, c.id), c, r)
        (notJudging.select(abandon).size === 1) and (offered(notJudging, id) must beTrue) and
          // judging it: the line as text (the handler's rule), Abandon still offered (its POST asks root alone)
          (judging.select(abandon).size === 1) and (offered(judging, id) must beFalse) and
          (judging.select(s".round-job-text[data-job=$id]").text must startWith("Failed")) and
          (admin.select(abandon).size === 0) and (offered(admin, id) must beTrue)
      }
    }
  }
}
