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

  private def row(table: String, access: String, key: String, keyLen: String = null, ref: String = null,
      selectType: String = "SIMPLE"): Row =
    Row("1", selectType, table, access, null, key, ref, "100", "Using where", keyLen)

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
    def runWith(plansOf: Map[String, Seq[(String, String, Row)]]): QueryPlanRun =
      runWithRows(plansOf.map { case (scenario, ps) => scenario -> ps.map { case (g, sql, r) => (g, sql, Seq(r)) } })

    /** [[runWith]], each plan with these rows. */
    def runWithRows(plansOf: Map[String, Seq[(String, String, Seq[Row])]]): QueryPlanRun = {
      val run = new QueryPlanRun(PlanCheck.Rules(Nil, Map.empty), "10.6")
      run.moveScenarios = plansOf.keys.toSeq
      for (stage <- Seq(run.MovesReal, run.MovesInjected); (scenario, ps) <- plansOf) {
        val byShape = mutable.LinkedHashMap.empty[String, Plan]
        ps.foreach { case (group, sql, rows) =>
          val s = shape(group, sql, scenario); byShape(s.id) = Plan(s, sql, rows, None)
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

    // the restore's delete of the rows aside, with the check of a disqualified file's as a subquery and as a join
    val files = "JSON_TABLE(?, '$[*]' COLUMNS (page_id BIGINT PATH '$')) f STRAIGHT_JOIN vote_aside d " +
      "FORCE INDEX (vote_aside_page_jury_round_uidx) ON d.page_id = f.page_id"
    val dqSubquery = s"DELETE d FROM $files WHERE NOT EXISTS (SELECT 1 FROM round_image dq " +
      "WHERE dq.round_id = d.round_id AND dq.page_id = d.page_id AND dq.status = ?)"
    val dqJoin = s"DELETE d FROM $files LEFT JOIN round_image dq FORCE INDEX (PRIMARY) " +
      "ON dq.round_id = d.round_id AND dq.page_id = d.page_id AND dq.status = ? WHERE dq.round_id IS NULL"
    val asideByFile = row("d", "ref", "vote_aside_page_jury_round_uidx", "9", "f.page_id")
    def restore(sql: String, dq: Row*) = runWithRows(Map(PlanScenarios.MoveRestore ->
      (sync.map { case (g, q, r) => (g, q, Seq(r)) } :+ (("ImageJdbc.moveVotesBack", sql, asideByFile +: dq)))))
      .voteMoveFailures

    "refuse round_image in a move's subquery, materialized or a lookup, and accept one lookup of its primary key" in {
      val materialized = restore(dqSubquery, row("dq", "ALL", null, selectType = "MATERIALIZED"))
      val lookup = restore(dqSubquery,
        row("dq", "unique_subquery", "PRIMARY", "16", "func,func", selectType = "DEPENDENT SUBQUERY"))
      val joined = restore(dqJoin, row("dq", "eq_ref", "PRIMARY", "16", "d.round_id,f.page_id"))
      val roundAlone = restore(dqJoin, row("dq", "ref", "PRIMARY", "8", "d.round_id"))
      (materialized.size === 2) and (materialized.forall(_.contains("round_image read in a subquery (MATERIALIZED)"))
        must beTrue) and (lookup.size === 2) and
        (lookup.forall(_.contains("round_image read in a subquery (DEPENDENT SUBQUERY)")) must beTrue) and
        (joined must beEmpty) and (roundAlone.size === 2) and
        (roundAlone.forall(_.contains("round_image not one row's lookup")) must beTrue)
    }

    "name a restore whose move back left no plan on round_image" in {
      val failures = restore(dqJoin)
      (failures.size === 2) and
        (failures.forall(_.contains("no plan of ImageJdbc.moveVotesBack on round_image")) must beTrue)
    }
  }
}
