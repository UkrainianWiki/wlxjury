package controllers

import db.scalikejdbc._
import flow.Phase
import play.api.Application
import play.api.test.CSRFTokenHelper._
import play.api.test.{FakeRequest, PlaySpecification}
import scalikejdbc.GlobalSettings

/** The Rounds page's row as design D's step 6 builds it (docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md, task
  * C1): what a GET of the page reads. Each round's phase and its menu of tabs come from what the page read before the
  * menu (the rounds' latest jobs, holds, freezes and setup steps): no statement per round more.
  */
class RoundsRowSpec extends PlaySpecification with PlayTestDb with RoundPhaseFixtures {

  sequential

  /** The statements of one GET of `path` for `who`, after a first GET that fills the caches. */
  private def statements(app: Application, who: User, path: String): Int = {
    def get() = status(route(app, FakeRequest(GET, path).withSession(Secured.UserName -> who.email).withCSRFToken).get)
    get()
    var seen = 0
    val previous = GlobalSettings.queryCompletionListener
    GlobalSettings.queryCompletionListener = (sql, params, ms) => { synchronized(seen += 1); previous(sql, params, ms) }
    try get()
    finally GlobalSettings.queryCompletionListener = previous
    synchronized(seen)
  }

  "a GET of the Rounds page" should {

    "read no more statements with each round's name and menu than before, for a contest of 15 rounds and of 30 [design D, step 6]" in {
      testDbApp { app =>
        // a round of each phase (15 rounds: a frozen one's next round is one more), then the same twice (30)
        val fifteen = phaseContest("WLE", "Nepal")
        Phase.all.foreach(roundIn(fifteen, _))
        val thirty = phaseContest()
        Seq(1, 2).foreach(_ => Phase.all.foreach(roundIn(thirty, _)))
        val sizes  = Seq(fifteen, thirty).map(c => Round.findByContest(c.id).size)
        val counts = Seq(fifteen, thirty).map(c => statements(app, c.admin, s"/admin/rounds?contestId=${c.id}"))
        println(s"RoundsRowSpec statements per GET of Rounds (an admin; ${sizes.mkString(" and ")} rounds): ${counts.mkString(" and ")}")
        // before the row's name and menu, counted by this example on the page as it was (6b4e101b): 23 and 30, before and
        // after. The seven more for fifteen more rounds are the page's reads per round of before: the matching files of
        // the ready and the no-files rounds (RoundController.setupSteps, one each), the saved stop of the held-stopped
        // round (RoundJobHold.of, one) and the jurors of the cancelled and the unfinished creation (User.findRoundJurors
        // for RoundStartBlock.mayFindFilesAgain, two each). The row's phase and tabs read nothing here: every round in
        // review has its setup step (the next example has one without)
        (sizes === Seq(15, 30)) and (counts(0) must be_<=(23)) and (counts(1) must be_<=(30)) and
          (counts(1) - counts(0) must be_<=(30 - 23))
      }
    }

    "give a round in review whose latest job is not its distribution's the phase its own pages give it, its matching files read for it (RoundController.rows' fallback) [design D, step 6]" in {
      testDbApp { app =>
        val c = phaseContest()
        // a re-apply that failed (its setup step: unfinished), then a newer job of another kind on the round's key, its
        // row written here (no action is known to queue one for a round in review): the round's latest job is that
        // one, so its phase is read as its own pages read it (in review, nothing running: ready, its files matched),
        // and the setup step says nothing of its matching files
        val r = roundIn(c, Phase.Unfinished)
        val path = s"/admin/rounds?contestId=${c.id}"
        val without = statements(app, c.admin, path)
        job(c, r, services.distribution.RoundRebalanceHandler.Kind, Some("done"), "add" -> c.jurors.head.getId)
        val withJob = statements(app, c.admin, path)
        val doc = org.jsoup.Jsoup.parse(contentAsString(route(app,
          FakeRequest(GET, path).withSession(Secured.UserName -> c.admin.email).withCSRFToken).get))
        val row = doc.selectFirst(s"tbody tr.round-row[data-round=${r.getId}]")
        val phase = RoundPhases.read(roundDao.findById(r.getId).get)
        println(s"RoundsRowSpec statements per GET of Rounds, a round in review without its setup step's count: $without, then $withJob")
        (phase === Phase.Ready) and (row.attr("data-phase") === phase.id) and
          (row.selectFirst("a.round-name-link").attr("href") === s"/admin/rounds/${r.getId}/jurors") and
          (row.select(".round-tabs-menu li[data-tab=jurors] > a").size === 1) and
          // the fallback's read (RoundNextStep.inCount) among the statements the new job's row adds
          (withJob must be_>(without))
      }
    }

    "read at most three statements more per job whose handler asks the own-votes rule, for the job column's buttons (JobController.mayManage, once per job), for the contest's admin and the admin who judges its rounds [fix/rounds-job-manage]" in {
      testDbApp { app =>
        val c = phaseContest()
        Phase.all.foreach(roundIn(c, _))
        val rounds = Round.findByContest(c.id)
        // a failed source edit (round_membership) as each round's latest job: its handler reads the round, whether it is
        // open and whether the viewer judges it
        rounds.foreach(r => scalikejdbc.DB.localTx { implicit s =>
          scalikejdbc.SQL("""INSERT INTO job (kind, contest_id, subject_type, subject_id, status, params, state)
              VALUES (?, ?, ?, ?, 'failed', ?, '{}')""").bind(services.distribution.RoundMembershipHandler.Kind, c.id,
            services.distribution.RoundDistributionHandler.SubjectType, r.getId, s"""{"roundId": ${r.getId}}""").update.apply()
        })
        val counts = Seq(c.admin, c.adminJuror).map(statements(app, _, s"/admin/rounds?contestId=${c.id}"))
        println(s"RoundsRowSpec statements per GET of Rounds, ${rounds.size} rounds each with a failed source edit " +
          s"(its admin, the admin who judges): ${counts.mkString(" and ")}")
        counts must contain(be_<=(SourceEditsBefore + 3 * rounds.size)).forall
      }
    }
  }

  /** The statements of the example above on the page before the job column asked `mayManage` (the most of the two
    * viewers, counted on master at 34fe92ec).
    */
  private val SourceEditsBefore = 28
}
