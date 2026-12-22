package plans

import org.specs2.mutable.Specification
import plans.PlanCheck.{Plan, Row}
import plans.StatementCapture.Shape

import scala.collection.mutable

/** The plan checks' own rules on made-up plans (no database): what [[QueryPlanSpec]] would say of a plan it has not
  * met yet. In the default test group, as any spec.
  */
class PlanCheckSpec extends Specification {
  sequential

  private def shape(group: String, sql: String, scenario: String): Shape = {
    val s = new Shape(group, StatementCapture.shortHash(sql), sql, StatementCapture.normalize(sql))
    s.contexts.update(scenario, 1)
    s
  }

  private def row(table: String, access: String, key: String, keyLen: String = null, ref: String = null): Row =
    Row("1", "SIMPLE", table, access, null, key, ref, "100", "Using where", keyLen)

  "the rows of a plan on vote" should {

    "include a vote alias joined by STRAIGHT_JOIN that is read by a scan with no key" in {
      val sql = "SELECT s.id FROM vote_aside d STRAIGHT_JOIN vote s ON s.page_id = d.page_id WHERE d.round_id = ?"
      val plan = Plan(shape("ImageJdbc.moveVotesBack", sql, "a scenario"), sql,
        Seq(row("d", "ref", "vote_aside_round_page_rate_idx"), row("s", "ALL", null)), None)
      PlanCheck.voteRows(plan, Set("vote_page_jury_round_uidx")).map(r => r.table -> r.accessType) === Seq("s" -> "ALL")
    }
  }

  "the vote moves' check" should {

    val syncVote =
      "SELECT DISTINCT f.page_id FROM JSON_TABLE(?, '$[*]' COLUMNS (page_id BIGINT PATH '$')) f STRAIGHT_JOIN vote s " +
        "FORCE INDEX (vote_round_page_rate_idx) ON s.round_id = ? AND s.page_id = f.page_id LOCK IN SHARE MODE"
    val syncAside = syncVote.replace("vote s FORCE INDEX (vote_round_page_rate_idx)",
      "vote_aside s FORCE INDEX (vote_aside_round_page_rate_idx)")
    val move = "DELETE s FROM JSON_TABLE(?, '$[*]' COLUMNS (page_id BIGINT PATH '$')) f STRAIGHT_JOIN vote s " +
      "FORCE INDEX (vote_round_page_rate_idx) ON s.round_id = ? AND s.page_id = f.page_id"

    /** A run whose scenarios each have these (group, statement, row on its table) plans, in both stages. */
    def runWith(plansOf: Map[String, Seq[(String, String, Row)]]): QueryPlanRun = {
      val run = new QueryPlanRun(PlanCheck.Rules(Nil, Map.empty), "10.6")
      run.moveScenarios = plansOf.keys.toSeq
      for (stage <- Seq(run.MovesReal, run.MovesInjected); (scenario, ps) <- plansOf) {
        val byShape = mutable.LinkedHashMap.empty[String, Plan]
        ps.foreach { case (group, sql, r) =>
          val s = shape(group, sql, scenario); byShape(s.id) = Plan(s, sql, Seq(r), None)
        }
        run.movePlansBy((stage, scenario)) = byShape
      }
      run
    }

    val byRound = row("s", "ref", "vote_round_page_rate_idx", "14", "const,f.page_id")
    val asideByRound = row("s", "ref", "vote_aside_round_page_rate_idx", "14", "const,f.page_id")
    // four statements on the two tables, so that the scenario is not short of statements
    def sync = Seq.tabulate(2)(i => ("RoundImageJdbc.syncChunk", syncVote + " " * i, byRound)) ++
      Seq.tabulate(2)(i => ("RoundImageJdbc.syncChunk", syncAside + " " * i, asideByRound))

    "name a scenario in which the move's own function left no plan, though the sync's are there" in {
      val failures = runWith(Map(
        PlanScenarios.MoveAsideInRound -> (sync :+ (("ImageJdbc.moveVotesAside", move, byRound))),
        PlanScenarios.MoveArchive -> sync))
        .voteMoveFailures
      val ofArchive = failures.filter(_.contains(PlanScenarios.MoveArchive))
      (failures.filter(_.contains(PlanScenarios.MoveAsideInRound)) must beEmpty) and (ofArchive.size === 2) and
        (ofArchive.forall(_.contains("no plan of ImageJdbc.moveVotesAside")) must beTrue)
    }

    "refuse the round's index with the round alone bound, and accept it with round and file" in {
      val alone = row("s", "ref", "vote_round_page_rate_idx", "5", "const")
      val failures = runWith(Map(
        PlanScenarios.MoveAsideInRound -> (sync :+ (("ImageJdbc.moveVotesAside", move, alone)))))
        .voteMoveFailures
      (failures.size === 2) and (failures.forall(_.contains("the round alone")) must beTrue)
    }
  }
}
