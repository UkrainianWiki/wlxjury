package controllers
package round.files

import db.scalikejdbc._
import flow.Phase
import scalikejdbc._
import testkit.RoundPhaseFixtures.Who
import testkit.{AppDbSpec, RoundPhaseFixtures, SerialGroup}

import scala.collection.mutable.ListBuffer

/** The Disqualified tab's statements per GET, counted on ScalikeJDBC's JVM-wide statement listener (every thread's):
  * each tab reads its own data, and the tab reads the people in one grouped read and one page of each table, never
  * every conflict or disqualified file. The tab's other examples are [[RoundFilesDisqualifiedSpec]]'s.
  */
class RoundFilesDisqualifiedStatementsSpec extends AppDbSpec with RoundPhaseFixtures
    with RoundFilesDisqualifiedFixture with SerialGroup {
  override protected def serialReason: String =
    "sets ScalikeJDBC's JVM-wide statement listener: another spec's statements would be counted"

  "the Disqualified tab's reads [each tab reads its own data]" should {

    "read the tables only for its own tab, and no gallery for it; the statements per GET printed for the report [each tab reads its own data]" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = viewers(c)
        val round = roundIn(c, Phase.Open)
        conflictsIn(c, Seq(round))
        val r = round.getId
        def statements(who: Who, path: String): Seq[String] = {
          status(getAs(app, who, path)) // the first request warms what is cached
          val seen = ListBuffer.empty[String]
          val previous = GlobalSettings.queryCompletionListener
          GlobalSettings.queryCompletionListener = (sql, params, ms) => {
            seen.synchronized(seen += (sql + " " + params.mkString("[", ", ", "]"))); previous(sql, params, ms)
          }
          try status(getAs(app, who, path))
          finally GlobalSettings.queryCompletionListener = previous
          seen.synchronized(seen.toList)
        }
        val inAdmin = statements(a.admin, files(r))
        val inOrg = statements(a.organizer, files(r))
        val dqAdmin = statements(a.admin, tab(r))
        val dqOrg = statements(a.organizer, tab(r))
        val oldAdmin = statements(a.admin, old(r))
        val oldOrg = statements(a.organizer, old(r))
        println(
          s"statements per GET: tab=in admin ${inAdmin.size}, organizer ${inOrg.size}; tab=dq admin ${dqAdmin.size}, " +
            s"organizer ${dqOrg.size}; …/conflicts admin ${oldAdmin.size}, organizer ${oldOrg.size}")
        def events(s: Seq[String]) = s.count(_.contains("FROM round_image_event"))
        def gallery(s: Seq[String]) = s.count(q => q.contains("ri.status = ?") && q.contains("[" + r))
        (events(inAdmin) === 0) and (events(inOrg) === 0) and (events(dqAdmin) === 1) and (events(dqOrg) === 1) and
          (gallery(dqAdmin) === 0) and (gallery(dqOrg) === 0) and (gallery(inAdmin) must beGreaterThan(0))
      }
    }
  }

  "the people's and the tables' reads (part 2)" should {

    "read the people in one grouped read and one page of each table, never every conflict or disqualified file: 3,000 conflicts of three people and 1,500 disqualified; the statements per GET printed for the report" in {
      testDbApp { app =>
        implicit val fx: Fx = setUp()
        val round = fx.round
        val r = round.getId
        crowd(round, byBoard = 1500, byJuror = 1000, byOrganizer = 500, ended = 500, still = 1000)
        def statements(email: String, path: String): Seq[(String, Seq[Any])] = {
          status(get(app, email, path)) // the first request warms what is cached
          val seen = ListBuffer.empty[(String, Seq[Any])]
          val previous = GlobalSettings.queryCompletionListener
          GlobalSettings.queryCompletionListener = (sql, params, ms) => {
            seen.synchronized(seen += (sql -> params.toSeq)); previous(sql, params, ms)
          }
          try status(get(app, email, path))
          finally GlobalSettings.queryCompletionListener = previous
          seen.synchronized(seen.toList)
        }
        val admin = statements(fx.email("admin"), tab(r))
        val organizer = statements(fx.email("organizer"), tab(r))
        val d = doc(app, fx.email("admin"), tab(r))
        println(
          s"statements per GET of the Disqualified tab (3,002 conflicts, 1,500 disqualified): admin ${admin.size}, " +
            s"organizer ${organizer.size}; the most parameters of one ${(admin ++ organizer).map(_._2.size).max}")
        // the tab's reads of the round's rows (the people, a page of each table, the ended count), each EXPLAINed in this
        // database: round_image by its primary key, the round's rows only; images by its primary key, never scanned
        // each by a fragment of its own: the people, the conflicts' page, the disqualified files' page, the ended count
        val fragments = Seq("SELECT MIN(i.author), COUNT(*) FROM round_image ri", "AND BINARY i.author IN",
          "UNIX_TIMESTAMP(dq_at) FROM round_image", "rd.dq_code = ?")
        val tabReads = fragments.flatMap(f => admin.find(_._1.replaceAll("\\s+", " ").contains(f)))
        val plans = tabReads.map { case (sql, params) =>
          sql.replaceAll("\\s+", " ").take(120) -> SQL("EXPLAIN " + sql).bind(params: _*)
            .map(rs =>
              (rs.string("table"), rs.string("type"), rs.stringOpt("key"), rs.stringOpt("ref"), rs.long("rows"),
                rs.stringOpt("Extra"))).list()
        }
        plans.foreach { case (sql, rows) => println(s"EXPLAIN $sql\n  " + rows.mkString("\n  ")) }
        (d.select("#coi-people tbody tr").size === 3) and
          (d.select(
            "form#coi-disqualify button[type=submit]").text === "Disqualify the files of the ticked people (3,002 files)") and
          (d.select(
            "form#coi-requalify-ended button[type=submit]").text === "Requalify the 500 files whose conflict has ended") and
          (d.select("#coi-matches tbody tr").size === 100) and (d.select("#coi-disqualified tbody tr").size === 100) and
          // no list of a table's every file reaches SQL: at most a page of ids, and the history's (none here)
          ((admin ++ organizer).map(_._2.size).max must beLessThan(150)) and
          (plans.size === 4) and (tabReads.distinct.size === 4) and
          // the ended count only for a viewer offered its button: not for the organizer
          (organizer.exists(_._1.contains("rd.dq_code")) must beFalse) and
          forall(plans.flatMap(_._2)) { case (table, access, key, _, _, _) =>
            (key must beSome("PRIMARY")) and (access must not(beEqualTo("ALL"))) and
              (if (table == "i") access === "eq_ref" else access must beOneOf("ref", "range"))
          }
      }
    }
  }
}
