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
        // before the row's name and menu, counted by this example on the page as it was (6b4e101b): 23 and 30, the rounds in
        // review reading their matching files (RoundController.setupSteps) and the held ones their job's saved stop
        (sizes === Seq(15, 30)) and (counts(0) must be_<=(23)) and (counts(1) must be_<=(30)) and
          (counts(1) - counts(0) must be_<=(30 - 23))
      }
    }
  }
}
