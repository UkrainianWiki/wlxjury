package controllers
package round.jurors

import db.scalikejdbc._
import flow.Phase
import scalikejdbc._
import testkit.{AppDbSpec, RoundPhaseFixtures, SerialGroup}

import scala.collection.mutable.ListBuffer

/** "Jurors and voting"'s statements (fix round 1, K3): a refused texts' save reads the viewer, the phase and the
  * facts no more often than twice the page's GET. Counted on ScalikeJDBC's JVM-wide statement listener, every
  * thread's: the page's other examples are [[RoundJurorsPageSpec]]'s.
  */
class RoundJurorsStatementsSpec extends AppDbSpec with RoundPhaseFixtures with RoundJurorsRequests with SerialGroup {
  override protected def serialReason: String =
    "sets ScalikeJDBC's JVM-wide statement listener: another spec's statements would be counted"

  "Jurors and voting" should {

    "read the viewer, the phase and the facts on a refused texts' save once for its check and once for the page shown again (read after the jurors' table's counts, the GET's once), its header included [fix round 1; K3]" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        val r = roundDao.findById(round.getId).get
        val user = Secured.withDerivedRoles(sessionOf(c.admin, c.id))
        def statements(run: => Any): Seq[String] = {
          val seen = ListBuffer.empty[String]
          val previous = GlobalSettings.queryCompletionListener
          GlobalSettings.queryCompletionListener = (sql, params, ms) => {
            seen.synchronized(seen += (sql + " " + params.mkString("[", ", ", "]"))); previous(sql, params, ms)
          }
          try run
          finally GlobalSettings.queryCompletionListener = previous
          seen.synchronized(seen.toList)
        }
        // what reading the viewer, the phase and the facts runs
        val reads = statements {
          RoundViewers.of(user, r); val rd = RoundPhases.reading(r)
          RoundActionFacts.read(user, r, rd.latestJob, rd.latestDistribution)(AutoSession)
        }.toSet
        def counted(all: Seq[String]) = all.filter(reads).groupBy(identity).map { case (sql, n) => sql -> n.size }
        val get = counted(statements(contentAsString(get_(app, c.admin, round))))
        val refused = counted(statements(contentAsString(post(app, Some(c.admin), round, texts("x" * 2001, "", "")))))
        // each such statement no more often than twice the page's GET, which reads them once for its sections and header:
        // the Save's own check, and the page's own reading at its render
        val more = refused.collect {
          case (sql, n) if n > 2 * get.getOrElse(sql, 0) => s"${n}x (GET ${get.getOrElse(sql, 0)}x) $sql"
        }
        (reads.size must beGreaterThan(5)) and (get.nonEmpty must beTrue) and (more must beEmpty)
      }
    }
  }
}
