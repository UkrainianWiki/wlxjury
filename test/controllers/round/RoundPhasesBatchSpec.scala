package controllers
package round

import db.scalikejdbc._
import flow.Phase
import play.api.Application
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import services.distribution.RoundDistributionHandler
import testkit.{AppDbSpec, RoundPhaseFixtures, SerialGroup}

import scala.collection.mutable.ListBuffer

/** The phases of many rounds read together ([[RoundPhases.readings]]): each round's reading is the one of that round
  * alone ([[RoundPhases.reading]] and its two forms with what the caller read), in a fixed number of statements however
  * many rounds; the Rounds page reads them so. The readings' values, on the database alone, are [[RoundPhasesSpec]]'s;
  * here, their statements and the pages that read them.
  */
class RoundPhasesBatchSpec extends AppDbSpec with RoundPhaseFixtures with SerialGroup {

  override protected def serialReason: String =
    "counts the statements of requests to the app, run on its threads, by ScalikeJDBC's JVM-wide listener"

  import RoundPhasesBatchFixture.twentyRounds

  /** The statements `run` sends, each with its parameters. */
  private def statements(run: => Any): Seq[(String, Seq[Any])] = {
    val seen = ListBuffer.empty[(String, Seq[Any])]
    val previous = GlobalSettings.queryCompletionListener
    GlobalSettings.queryCompletionListener = (sql, params, ms) => {
      seen.synchronized(seen += (sql -> params.toSeq)); previous(sql, params, ms)
    }
    try run
    finally GlobalSettings.queryCompletionListener = previous
    seen.synchronized(seen.toList)
  }

  /** The statements of one GET of `path` for `who`, after a first GET that fills the caches. */
  private def pageStatements(app: Application, who: User, path: String): Seq[(String, Seq[Any])] = {
    def get() = status(route(app,
      FakeRequest(GET, path)
        .withSession(Secured.signedInSession(who, who.email, keep = false): _*).withCSRFToken)
      .get) === OK
    get()
    statements(get())
  }

  "the rounds' readings" should {

    "be read in a fixed number of statements, the Rounds page of 20 rounds as of 15 in the same phases, none per round" in {
      testDbApp { app =>
        val (c, rounds, _) = twentyRounds()
        val few = phaseContest("WLE", "Nepal")
        // a round of each phase: the page's reads that only some phases ask for (a held round's stop saved during its
        // job, the jobs holding freezes, the jurors of a creation that may find its files again) made for both
        Phase.all.foreach(roundIn(few, _))
        val page = pageStatements(app, c.admin, s"/admin/rounds?contestId=${c.id}")
        val pageFew = pageStatements(app, few.admin, s"/admin/rounds?contestId=${few.id}")
        val batch = statements(RoundPhases.readings(rounds))
        val batchFew = statements(RoundPhases.readings(Round.findByContest(few.id)))
        // the Rounds page: as many statements for 20 rounds as for 15 (its count is RoundsRowSpec's)
        (rounds.size === 20) and (page.size === pageFew.size) and
          // the readings: at most one statement of each of their six kinds, whatever the rounds (the latest jobs of
          // each kind, the matching files, the held rounds, the jobs holding a held round's key, the stops saved during
          // the jobs of one contest, the jobs holding freezes), some only where a round asks for them
          (batch.size must be_<=(6)) and (batchFew.size must be_<=(6))
      }
    }

    "read the round's latest distribution job once on File rules, for the form and the header [review note]" in {
      testDbApp { app =>
        val c = phaseContest()
        val r = roundIn(c, Phase.Ready)
        val jobs = pageStatements(app, c.admin, s"/admin/rounds/${r.getId}/rules").filter { case (sql, params) =>
          sql.contains("FROM job") &&
            params.flatMap { case xs: Iterable[_] => xs; case x => Seq(x) }.contains(RoundDistributionHandler.Kind)
        }
        jobs.size === 1
      }
    }
  }
}
