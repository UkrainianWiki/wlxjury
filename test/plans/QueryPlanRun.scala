package plans

import plans.PlanCheck.{Ids, Named, Plan, Rules}
import plans.PlanSeed.{Corner, Timings}
import plans.StatementCapture.Shape
import plans.StatsSnapshot.Injected

import java.sql.Connection
import scala.collection.mutable
import scala.util.Using

/** One QueryPlanSpec run (docs/plans/2026-11-13-query-plan-checks.md, §5 P1), in order:
  *  1. its own container, every migration, the seed; ANALYZE;
  *  2. the snapshot injected and read back; the juror scenarios captured, and the organizer's
  *     round statistics (PlanScenarios.organizer);
  *  3. the snapshot injected again, every captured vote shape EXPLAINed rebound to the corner: R1, R3;
  *  4. the canary: V100's four indexes back, ANALYZE, the named shapes EXPLAINed with the real
  *     statistics (recorded: the seed size's measure), the snapshot injected and read back, the
  *     shapes EXPLAINed again: the canary groups must show the intersection;
  *  5. V100 itself run again, ANALYZE, the snapshot injected;
  *  6. the distribution captured, injected again, its vote shapes EXPLAINed: R1;
  *  7. last, the vote moves on a fixture of their own (PlanSeed.moves), each statement EXPLAINed with the values it
  *     ran with: with the tables' own statistics, then with the snapshot injected.
  */
final class QueryPlanRun(val rules: Rules, val server: String) {

  val seconds: mutable.LinkedHashMap[String, Double] = mutable.LinkedHashMap.empty
  var serverVersion = ""
  var optimizerSwitch = ""
  var corner: Corner = _
  var timings: Timings = _
  var snapshot: StatsSnapshot = _
  val injections: mutable.ArrayBuffer[(String, Injected)] = mutable.ArrayBuffer.empty
  var scenarios: Seq[String] = Nil

  /** The vote moves' scenarios run (PlanScenarios.voteMoves). */
  var moveScenarios: Seq[String] = Nil

  /** Shape id -> its plan, per stage: "v100", "canary-real", "canary", "distribution", "moves-real", "moves". */
  val plans: mutable.Map[String, mutable.LinkedHashMap[String, Plan]] = mutable.LinkedHashMap.empty
  var shapes: Seq[Shape] = Nil
  var voteIndexes: Set[String] = Set.empty

  def ids: Ids = corner.ids

  private def timed[T](what: String)(body: => T): T = {
    val t0 = System.nanoTime()
    try body
    finally seconds(what) = (System.nanoTime() - t0) / 1e9
  }

  def named: Seq[Named] = rules.named

  /** Shapes on vote (or round_image) with a sample to EXPLAIN. */
  def voteShapes(filter: Shape => Boolean = _ => true): Seq[Shape] =
    StatementCapture.all.filter(s => PlanCheck.onVote(s.template) && PlanCheck.explainable(s.template) && filter(s))

  private def explainAll(stage: String, of: Seq[Shape]): Unit = {
    val stagePlans = plans.getOrElseUpdate(stage, mutable.LinkedHashMap.empty)
    of.filter(_.sample.isDefined).foreach(s => stagePlans(s.id) = PlanCheck.explain(s, ids))
  }

  /** Every EXPLAIN batch's preparation, the same each time: purge done (the
    * `innodb_max_purge_lag_wait = 0` wait), ANALYZE, the snapshot injected, read back.
    *
    * Without the purge wait, the batch right after the vote scenario got other plans than the
    * same batch 5 s later, with the same injected statistics (P1, the schema with V100's
    * indexes: 4 shapes with the intersection, then 16), most likely as a range's row estimate
    * dives into index pages that still held the votes' delete-marked entries.
    */
  private def inject(c: Connection, stage: String): Injected = {
    PlanDb.purged(c)
    PlanSeed.analyze(c)
    val injected = StatsSnapshot.inject(c, snapshot)
    injections += stage -> injected
    require(injected.ok,
      s"the statistics read back differ from the snapshot ($stage):\n" + injected.readBack.mkString("\n"))
    injected
  }

  def run(db: PlanDb, snapshotResource: String): Unit = Using.resource(db.root()) { c =>
    try runIn(c, snapshotResource)
    finally {
      StatementCapture.uninstall()
      shapes = StatementCapture.all
    }
  }

  private def runIn(c: Connection, snapshotResource: String): Unit = {
    serverVersion = PlanDb.string(c, "SELECT VERSION()")
    optimizerSwitch = PlanDb.string(c, "SELECT @@optimizer_switch")
    val (seeded, t) = timed("seed (total)")(PlanSeed.seed(c))
    corner = seeded
    timings = t
    snapshot = StatsSnapshot.read(snapshotResource)
    voteIndexes = PlanSeed.voteIndexes(c)

    timed("scenarios") {
      inject(c, "before the scenarios")
      StatementCapture.reset()
      StatementCapture.install()
      scenarios = PlanScenarios.juror(corner) ++ PlanScenarios.organizer(corner)
    }
    val jurorShapes = voteShapes()
    timed("explain (V100)") {
      inject(c, "before the EXPLAINs")
      explainAll("v100", jurorShapes)
    }
    timed("canary") {
      PlanSeed.addCanaryIndexes(c)
      PlanSeed.analyze(c)
      voteIndexes = PlanSeed.voteIndexes(c)
      explainAll("canary-real", jurorShapes)
      inject(c, "canary")
      explainAll("canary", jurorShapes)
      PlanSeed.runV100(c)
      PlanSeed.analyze(c)
      voteIndexes = PlanSeed.voteIndexes(c)
      inject(c, "after the canary (V100 again)")
    }
    timed("distribution") {
      val before = StatementCapture.all.map(_.id).toSet
      PlanScenarios.distribution(corner)
      inject(c, "after the distribution")
      explainAll("distribution", voteShapes(s => !before(s.id) || s.contexts.contains(PlanScenarios.DistributionScenario)))
    }
    timed("vote moves") {
      val fixture = StatementCapture.pausedFor(PlanSeed.moves())
      // the three tables' own statistics, as production's recalculation would have them (it is off in this container)
      def analyze(): Unit = { PlanDb.rows(c, "ANALYZE TABLE vote, vote_aside, criteria_rate")(_ => ()); () }
      // the moves by round, EXPLAINed on the small vote_aside; then the restore's files archived, and the restore
      val byRound = PlanScenarios.voteMovesByRound(fixture)
      moveScenarios = byRound
      handlerScenarios = PlanScenarios.handlerLocks(fixture)
      prefetchScenarios = PlanScenarios.prefetchFiles(fixture)
      analyze()
      explainMoves(MovesReal, byRound)
      explainHandlers(MovesReal)
      explainPrefetch(MovesReal)
      StatementCapture.pausedFor(PlanSeed.movesRestore(fixture))
      val restore = PlanScenarios.voteMoveRestore(fixture)
      moveScenarios = byRound ++ restore
      analyze()
      explainMoves(MovesReal, restore)
      inject(c, "vote moves")
      explainMoves(MovesInjected, moveScenarios)
      explainHandlers(MovesInjected)
      explainPrefetch(MovesInjected)
    }
  }

  /** The vote moves' statements: captured in a scenario of theirs, inside the two functions. */
  def moveShapes: Seq[Shape] =
    StatementCapture.all.filter(s => VoteMoveGroups(s.group) && moveScenarios.exists(s.contexts.contains))

  /** The vote moves' plans, per stage and scenario: shape id -> the plan of the statement as it ran in that scenario
    * (`Shape.samples`: a shape that several scenarios run, such as the move aside of a window and of an archive, or the
    * sync, has a plan for each, with that scenario's own files).
    */
  val movePlansBy: mutable.Map[(String, String), mutable.LinkedHashMap[String, Plan]] = mutable.LinkedHashMap.empty

  private def explainMoves(stage: String, scenarios: Seq[String]): Unit = {
    val stagePlans = plans.getOrElseUpdate(stage, mutable.LinkedHashMap.empty)
    for (scenario <- scenarios; shape <- moveShapes; (sql, values) <- shape.samples.get(scenario)) {
      val plan = PlanCheck.explainAsRun(shape, sql, values)
      movePlansBy.getOrElseUpdate((stage, scenario), mutable.LinkedHashMap.empty)(shape.id) = plan
      // the catalog's one plan per shape and stage: the last scenario's
      stagePlans(shape.id) = plan
    }
  }

  // ---- verdicts ----------------------------------------------------------------------------

  def stage(name: String): Seq[Plan] = plans.get(name).toSeq.flatMap(_.values)

  def intersects(plan: Plan): Seq[PlanCheck.Row] =
    PlanCheck.voteRows(plan, voteIndexes ++ PlanSeed.CanaryIndexes.map(_._1)).filter(_.intersect) ++
      plan.rows.filter(r => r.intersect && r.keys.exists(_.startsWith("round_image")))

  /** The plans R1 checks: after V100, the juror scenarios' and the distribution's. */
  def r1Plans: Seq[Plan] = (stage("v100") ++ stage("distribution")).distinctBy(_.shape.id)

  /** Plans unbound with the corner's ids, EXPLAINed with their sample's. */
  def withSample: Seq[Plan] = r1Plans.filter(_.withSample)

  /** Plans unbound with the sample's ids too: R1 can't check them. */
  def unbound: Seq[Plan] = r1Plans.filter(_.unbound)

  /** R1: no intersection on vote (or round_image), after V100, juror scenarios and distribution;
    * a vote statement that can't be EXPLAINed, or whose plan stays unbound (unless allowed in
    * rules.json's `unboundAllow`), fails too: R1 can't see its plan.
    */
  def r1Failures: Seq[String] =
    r1Plans.filterNot(p => rules.r1Allow.contains(p.shape.group)).flatMap { p =>
      p.error.map(e => s"${p.shape.id}: not EXPLAINed ($e)").toSeq ++
        Option.when(p.unbound && !rules.unboundAllow.contains(p.shape.group))(
          s"${p.shape.id}: unbound with the corner's and the sample's values: ${p.summary}") ++
        intersects(p).map(r => s"${p.shape.id}: index-merge intersection: ${r.line}")
    }

  def shapesOf(group: String, stageName: String): Seq[Plan] = stage(stageName).filter(_.shape.group == group)

  /** R3: each named group is captured, bound, and its constant-bound vote access uses an
    * expected key for this server.
    */
  def r3Failures: Seq[String] = named.flatMap { n =>
    val expected = n.expect.getOrElse(server, Nil)
    val ps = shapesOf(n.group, "v100")
    if (ps.isEmpty) Seq(s"${n.group}: not captured (no scenario ran it, or its caller changed)")
    else if (expected.isEmpty) Seq(s"${n.group}: no expected key for MariaDB $server in rules.json")
    else {
      val checked = ps.filterNot(_.unbound).flatMap(p =>
        PlanCheck.voteRows(p, voteIndexes).filter(PlanCheck.constantBound(p, _)).map(p -> _))
      if (checked.isEmpty) Seq(s"${n.group}: no constant-bound single-table vote access in ${ps.size} shape(s): " +
        ps.map(_.summary).mkString("; "))
      else checked.collect {
        case (p, r) if !r.keys.forall(expected.contains) =>
          s"${p.shape.id}: key ${Option(r.key).getOrElse("none")} (${r.accessType}), expected ${expected.mkString(" or ")}"
      }
    }
  }

  /** The canary: with V100's four indexes back and the snapshot injected, each canary group has
    * a shape whose plan shows the intersection.
    */
  def canaryFailures: Seq[String] = named.filter(_.canary).flatMap { n =>
    val ps = shapesOf(n.group, "canary")
    Option.when(!ps.exists(p => intersects(p).nonEmpty))(
      s"${n.group}: no index-merge intersection with V100's indexes back (${ps.size} shape(s)): " +
        ps.map(_.summary).mkString("; "))
  }

  // ---- the vote moves ----------------------------------------------------------------------

  /** The two functions every vote move runs in (`ImageJdbc.moveVotesAside`, `moveVotesBack`), the sync of the files'
    * rows each ends with (`RoundImageJdbc.syncChunk`: it reads both tables with shared locks), and the read of the
    * votes' criteria rates in a move back (`VoteJdbc.votedByCriteria`).
    */
  val VoteMoveGroups: Set[String] =
    Set("ImageJdbc.moveVotesBack", "ImageJdbc.moveVotesAside", "RoundImageJdbc.syncChunk", "VoteJdbc.votedByCriteria")

  /** The moves' stages: the tables' own statistics, and vote's injected from the snapshot. */
  val MovesReal = "moves-real"
  val MovesInjected = "moves"

  /** The index of each table that starts with the round, which a move by round and file reads it through; and the one
    * that starts with the file, which a restore (by file, in every round) reads it through and a join reaches one vote
    * by, all three columns bound.
    */
  private val RoundFirst = Map("vote" -> "vote_round_page_rate_idx", "vote_aside" -> "vote_aside_round_page_rate_idx")
  private val FileFirst = Map("vote" -> "vote_page_jury_round_uidx", "vote_aside" -> "vote_aside_page_jury_round_uidx")
  private val RateOfVote = "criteria_rate_vote_criterion_uidx"

  /** `key_len` of a read by round and file through an index that starts with the round: `round_id` (a nullable INT,
    * 5 bytes) and `page_id` (a nullable BIGINT, 9). Less is the round alone: every row of the round read, and locked.
    */
  private val RoundAndFile = 14

  /** A scenario's statements with their plans of a stage, each as it ran in that scenario. */
  private def movePlans(stageName: String, scenario: String): Seq[Plan] =
    movePlansBy.get((stageName, scenario)).toSeq.flatMap(_.values)

  /** A plan's rows on `table`: by the names the statement gives it. */
  private def rowsOn(plan: Plan, table: String): Seq[PlanCheck.Row] = {
    val names = PlanCheck.aliasesOf(plan.sql, table)
    plan.rows.filter(r => names(r.table))
  }

  /** Why a move's row on `vote` or `vote_aside` is not an access by the move's own key, if it isn't: a subquery (its
    * access is the optimizer's choice by the tables' sizes: a lookup, or the whole table read first); a scan; another
    * index than the one that starts with the round, or (in a restore, not `byRound`) with the file; the key of one vote without its three
    * columns bound; the primary key other than as a lookup of one row (an `IN` list of ids is a range or a scan by the
    * table's size); the round's index with the round alone bound (a list of 1,000 files and more becomes a subquery,
    * and the read is then the whole round's).
    */
  private def moveRowFailure(table: String, r: PlanCheck.Row, byRound: Boolean): Option[String] = {
    val scan = Set("ALL", "index", "index_merge")(r.accessType)
    val oneRow = Set("eq_ref", "const")(r.accessType)
    val bound = Option(r.ref).fold(0)(_.split(",").count(_.trim.nonEmpty))
    if (!Set("SIMPLE", "PRIMARY")(r.selectType)) Some(s"read in a subquery (${r.selectType})")
    else if (scan || r.keys.isEmpty) Some(s"a scan (${r.accessType})")
    else r.keys match {
      case Seq("PRIMARY") => Option.when(!oneRow)(s"the primary key as ${r.accessType}, not one row's lookup")
      case Seq(k) if k == FileFirst(table) && oneRow => Option.when(bound != 3)(s"$k with $bound of its 3 columns bound")
      case Seq(k) if k == FileFirst(table) && byRound =>
        Some(s"$k as ${r.accessType}: by file, through every round's entries of the files")
      case Seq(k) if k == FileFirst(table) => None
      // one round's entries of the files, also in a restore (the sync of each round's rows); not the round alone
      case Seq(k) if k == RoundFirst(table) =>
        Option.when(r.keyBytes < RoundAndFile)(
          s"$k with ${r.keyBytes} bytes of its key bound, the round alone: every row of the round")
      case other => Some(s"key ${other.mkString(",")}, not ${if (byRound) RoundFirst(table) else FileFirst(table)}")
    }
  }

  /** The two move functions, whose statements read `round_image` only for the restore's check of a disqualified
    * file's rows aside (`ImageJdbc.disqualifiedJoin`); the sync's reads of it are the handlers' check's.
    */
  private val MoveFunctions = Set("ImageJdbc.moveVotesBack", "ImageJdbc.moveVotesAside")

  /** `key_len` of `round_image`'s primary key with both its columns bound: `round_id` and `page_id`, BIGINTs NOT NULL. */
  private val RoundImagePair = 16

  /** Why a move function's row on `round_image` is not one lookup of a row aside's pair through the primary key, if it
    * isn't: a subquery (`NOT EXISTS (SELECT 1 FROM round_image dq …)`: on a young table's statistics a materialized
    * scan of every row, share-locked in a `DELETE`, #575), a scan, another key, or the key without both columns bound.
    */
  private def dqRowFailure(r: PlanCheck.Row): Option[String] =
    if (!Set("SIMPLE", "PRIMARY")(r.selectType)) Some(s"round_image read in a subquery (${r.selectType})")
    else Option.unless(r.keys == Seq("PRIMARY") && Set("eq_ref", "const")(r.accessType) && r.keyBytes == RoundImagePair)(
      s"round_image not one row's lookup by round and file through its primary key (${r.accessType})")

  /** The vote moves' plans, each row on `vote`, `vote_aside`, `criteria_rate` and `round_image`: the report's lines. */
  def voteMovePlans: Seq[String] =
    for {
      stageName <- Seq(MovesReal, MovesInjected)
      scenario <- moveScenarios
      p <- movePlans(stageName, scenario)
    } yield s"[$stageName] $scenario: ${p.sql.take(110)}\n" + p.error.fold(
      p.rows.map("      " + _.line).mkString("\n")
    )(e => s"      error: $e")

  /** Each statement of the vote moves reads `vote` and `vote_aside` by the move's own key, never another round's rows
    * and never by a scan ([[moveRowFailure]]), `criteria_rate` by the votes' ids through its unique key, and, in the two
    * move functions, `round_image` by one lookup of its primary key ([[dqRowFailure]]); with the tables' own statistics
    * and with vote's injected. The restore must leave a plan of the move back on `round_image`: the check of a
    * disqualified file's rows aside would otherwise go unseen. A scenario that captured fewer than four statements on the two
    * tables fails too: the check would see nothing; and so does one without a plan of its own function's statements
    * (`PlanScenarios.MoveGroupOf`: the move aside for the window aside and the archive, the move back for the window
    * back and the restore), each named: the sync's plans, which every scenario has, do not stand for the move's.
    */
  def voteMoveFailures: Seq[String] =
    if (moveScenarios.isEmpty) Seq("the vote moves were not run")
    else for {
      stageName <- Seq(MovesReal, MovesInjected)
      scenario <- moveScenarios
      byRound = PlanScenarios.MoveByRound.contains(scenario)
      ps = movePlans(stageName, scenario)
      failure <- {
        val onTables = ps.count(p => Seq("vote", "vote_aside").exists(rowsOn(p, _).nonEmpty))
        // the move's own function: its plans on the two tables, apart from the sync's and the rates' read
        val ofMove = PlanScenarios.MoveGroupOf.get(scenario).filterNot(group =>
          ps.exists(p =>
            p.shape.group == group && p.error.isEmpty && Seq("vote", "vote_aside").exists(rowsOn(p, _).nonEmpty)))
        val dqUnseen = scenario == PlanScenarios.MoveRestore && !ps.exists(p =>
          p.shape.group == "ImageJdbc.moveVotesBack" && p.error.isEmpty && rowsOn(p, "round_image").nonEmpty)
        Option.when(onTables < 4)(s"only $onTables statements on vote or vote_aside captured").toSeq ++
          ofMove.map(group =>
            s"no plan of $group on vote or vote_aside: its statements were not captured, or not EXPLAINed") ++
          Option.when(dqUnseen)(
            "no plan of ImageJdbc.moveVotesBack on round_image: its statements were not captured, or not EXPLAINed") ++
          ps.flatMap { p =>
            p.error.map(e => s"not EXPLAINed ($e) [${p.sql.take(110)}]").toSeq ++
              Option.when(p.unbound)(s"no rows for its values: ${p.summary} [${p.sql.take(110)}]") ++
              Seq("vote", "vote_aside").flatMap(t =>
                rowsOn(p, t).flatMap(r => moveRowFailure(t, r, byRound).map(_ -> r))).map {
                case (why, r) => s"$why: ${r.line} [${p.sql.take(110)}]"
              } ++
              rowsOn(p, "criteria_rate").filterNot(r =>
                r.keys == Seq(RateOfVote) && Set("ref", "eq_ref", "range")(r.accessType)).map(r =>
                s"criteria_rate not by its votes' ids ($RateOfVote): ${r.line} [${p.sql.take(110)}]") ++
              (if (MoveFunctions(p.shape.group)) rowsOn(p, "round_image") else Nil).flatMap(r =>
                dqRowFailure(r).map(why => s"$why: ${r.line} [${p.sql.take(110)}]"))
          }
      }
    } yield s"[$stageName] $scenario: $failure"

  // ---- the jobs that move or remove votes by their ids ---------------------------------------

  /** The handlers' scenarios run (PlanScenarios.handlerLocks). */
  var handlerScenarios: Seq[String] = Nil

  /** The functions the locking statements of `RoundRebalanceHandler` and `RoundImageCheckHandler` are in, each with
    * the tables it must leave a plan on: a function whose statements were not captured, or not EXPLAINed, fails by
    * name.
    */
  val HandlerGroups: Seq[(String, Seq[String])] = Seq(
    "ImageJdbc.lockShared" -> Seq("images"), "VoteJdbc.lockInRound" -> Seq("vote"),
    "VoteJdbc.lockInRoundByIds" -> Seq("vote", "vote_aside"),
    "VoteJdbc.votedByCriteria" -> Seq("criteria_rate"), "VoteJdbc.lockByIds" -> Seq("vote", "vote_aside"),
    "VoteJdbc.archiveOrphanRates" -> Seq("criteria_rate"), "VoteJdbc.deleteRates" -> Seq("criteria_rate"),
    "VoteJdbc.deleteInRound" -> Seq("vote"), "RoundImageJdbc.syncChunk" -> Seq("round_image"))

  /** The functions that reach a row by its id alone, a statement for each id (`WHERE id = ?`). */
  private val ByOneId = Set("VoteJdbc.lockByIds", "VoteJdbc.archiveOrphanRates")

  /** Per stage, shape id -> the plan of the statement as it ran in the handlers' scenario. */
  val handlerPlansBy: mutable.Map[String, mutable.LinkedHashMap[String, Plan]] = mutable.LinkedHashMap.empty

  private def explainHandlers(stage: String): Unit =
    for {
      scenario <- handlerScenarios
      shape <- StatementCapture.all if HandlerGroups.exists(_._1 == shape.group)
      (sql, values) <- shape.samples.get(scenario)
    } handlerPlansBy.getOrElseUpdate(stage, mutable.LinkedHashMap.empty)(shape.id) =
      PlanCheck.explainAsRun(shape, sql, values)

  /** A statement by one id whose id has no row: the server answers from the id key alone ("Impossible WHERE noticed
    * after reading const tables"), which is the one lookup the rule asks for; its plan has no row of the table.
    */
  private def constMiss(p: Plan): Boolean =
    ByOneId(p.shape.group) && p.rows.exists(r => Option(r.extra).exists(_.contains("const table")))

  /** Whether the plan is one of `table`: a row of it, or a [[constMiss]] of a statement that reads it. */
  private def planOn(p: Plan, table: String): Boolean =
    rowsOn(p, table).nonEmpty || (constMiss(p) && PlanCheck.aliasesOf(p.sql, table).nonEmpty && p.sql.contains(
      s"FROM $table WHERE"))

  /** Why a row of a handler's statement is not one lookup of its own row, if it isn't. `vote` and `vote_aside` as a
    * vote move's by round and file ([[moveRowFailure]]: the round's index with round and file bound, or one row by the
    * id key), and only as a lookup (`ref`, `eq_ref`, `const`): a range of the round's index with round and file bound
    * is the files as a list in the `WHERE` again (the review's K4: master's trim read passed the vote moves' rule so).
    * `criteria_rate` by its votes' ids through its named key (a lookup for each id; the read of
    * [[db.scalikejdbc.VoteJdbc.votedByCriteria]] alone as a range over a list of at most 500), or one row by its id.
    * `images` one row by its primary key. `round_image` in a locking read by round and file, one row.
    */
  private def handlerRowFailure(group: String, table: String, r: PlanCheck.Row, locking: Boolean): Option[String] = {
    val lookup = Set("ref", "eq_ref", "const")(r.accessType)
    val oneRow = Set("eq_ref", "const")(r.accessType)
    def not(what: String) = Some(s"$table not $what")
    if (!Set("SIMPLE", "PRIMARY")(r.selectType)) Some(s"read in a subquery (${r.selectType})")
    else table match {
      case "vote" | "vote_aside" =>
        moveRowFailure(table, r, byRound = true).orElse(
          Option.when(!lookup)(s"$table as ${r.accessType}, not a lookup for each file or id: a list as the access"))
      case "criteria_rate" => r.keys match {
          case Seq(RateOfVote) if lookup || (r.accessType == "range" && group == "VoteJdbc.votedByCriteria") => None
          // a statement by one id: `const`, and a single-table delete's `range` of one row
          case Seq("PRIMARY")
              if oneRow || (r.accessType == "range" && r.rows == "1" && group == "VoteJdbc.archiveOrphanRates") => None
          case _ => not(s"by its votes' ids ($RateOfVote, a lookup for each) or one row by its id")
        }
      case "images" =>
        if (r.keys == Seq("PRIMARY") && oneRow && r.keyBytes == 8) None else not("one file's row by its primary key")
      case "round_image" =>
        if (!locking || (r.keys == Seq("PRIMARY") && oneRow && r.keyBytes == 16)) None
        else not("one row's lookup by round and file through its primary key")
      case _ => None
    }
  }

  /** The handlers' plans, each row on the tables they lock: the report's lines. */
  def handlerPlans: Seq[String] =
    for {
      stageName <- Seq(MovesReal, MovesInjected)
      p <- handlerPlansBy.get(stageName).toSeq.flatMap(_.values)
    } yield s"[$stageName] ${p.shape.group}: ${p.sql.take(110)}\n" + p.error.fold(
      p.rows.map("      " + _.line).mkString("\n")
    )(e => s"      error: $e")

  /** Each locking statement of the jobs that move or remove votes by their ids reads `images`, `vote`, `vote_aside`,
    * `criteria_rate` and `round_image` by one lookup of its own row ([[handlerRowFailure]]): no scan, no list of ids
    * or of files as the access, no subquery; with the tables' own statistics and with vote's injected. Every function
    * of [[HandlerGroups]] must have left a plan on each of its tables.
    */
  def handlerLockFailures: Seq[String] =
    if (handlerScenarios.isEmpty) Seq("the handlers' statements were not run")
    else for {
      stageName <- Seq(MovesReal, MovesInjected)
      ps = handlerPlansBy.get(stageName).toSeq.flatMap(_.values)
      tables = Seq("images", "vote", "vote_aside", "criteria_rate", "round_image")
      failure <- HandlerGroups.flatMap { case (group, on) =>
        on.filterNot(t => ps.exists(p => p.shape.group == group && p.error.isEmpty && planOn(p, t)))
          .map(t => s"no plan of $group on $t: its statements were not captured, or not EXPLAINed")
      } ++ ps.flatMap { p =>
        val locking = p.sql.contains("FOR UPDATE") || p.sql.contains("LOCK IN SHARE MODE")
        p.error.map(e => s"not EXPLAINed ($e) [${p.sql.take(110)}]").toSeq ++
          Option.when(p.unbound && !constMiss(p))(s"no rows for its values: ${p.summary} [${p.sql.take(110)}]") ++
          tables.flatMap(t =>
            rowsOn(p, t).flatMap(r => handlerRowFailure(p.shape.group, t, r, locking).map(_ -> r))).map {
            case (why, r) => s"${p.shape.group}: $why: ${r.line} [${p.sql.take(110)}]"
          }
      }
    } yield s"[$stageName] $failure"

  // ---- the paced prefetch's read of a round's files ---------------------------------------------

  /** The prefetch's scenarios run (PlanScenarios.prefetchFiles). */
  var prefetchScenarios: Seq[String] = Nil

  private val PrefetchGroup = "ThumbPrefetchJdbc.jurorFiles"

  /** Per stage, shape id -> the plan of the statement as it ran in the prefetch's scenario. */
  val prefetchPlansBy: mutable.Map[String, mutable.LinkedHashMap[String, Plan]] = mutable.LinkedHashMap.empty

  private def explainPrefetch(stage: String): Unit =
    for {
      scenario <- prefetchScenarios
      shape <- StatementCapture.all if shape.group == PrefetchGroup
      (sql, values) <- shape.samples.get(scenario)
    } prefetchPlansBy.getOrElseUpdate(stage, mutable.LinkedHashMap.empty)(shape.id) =
      PlanCheck.explainAsRun(shape, sql, values)

  /** Why a row of the prefetch's read is not a keyset step, if it isn't: `round_image` by its primary key from the
    * round and the cursor on (a range or a lookup, never a scan), `images` one file's row by a lookup, `vote` the
    * step's files' rows by `vote_page_jury_round_uidx`, the files bound (a lookup or a range of the files and jurors:
    * never the jurors' rows of the whole round, as a materialized `EXISTS` read them); no table read whole.
    */
  private def prefetchRowFailure(table: String, r: PlanCheck.Row): Option[String] = {
    val scan = Set("ALL", "index", "index_merge")(r.accessType)
    def not(what: String) = Some(s"$table not $what (${r.accessType} key=${r.keys.mkString(",")})")
    table match {
      case _ if scan     => Some(s"$table read whole (${r.accessType})")
      case "round_image" =>
        if (r.keys == Seq("PRIMARY") && Set("range", "ref")(r.accessType)) None
        else not("the round's files from the cursor by its primary key")
      // its primary key, or the covering index of `deleted_at IS NULL` and the file
      case "images" =>
        if (Set(Seq("PRIMARY"), Seq("images_deleted_at_idx"))(r.keys) && Set("eq_ref", "const")(r.accessType)) None
        else not("one file's row by its primary key or images_deleted_at_idx")
      case "vote" =>
        if (r.keys == Seq(FileFirst("vote")) && Set("ref", "eq_ref", "range")(r.accessType)) None
        else not(s"a file's rows by ${FileFirst("vote")}")
      case _ => None
    }
  }

  /** The prefetch's plans: the report's lines. */
  def prefetchPlans: Seq[String] =
    for {
      stageName <- Seq(MovesReal, MovesInjected)
      p <- prefetchPlansBy.get(stageName).toSeq.flatMap(_.values)
    } yield s"[$stageName] ${p.shape.group}: ${p.sql.take(110)}\n" + p.error.fold(
      p.rows.map("      " + _.line).mkString("\n")
    )(e => s"      error: $e")

  /** The prefetch's read of a round's files given to its jurors reads `round_image`, `images` and `vote` as a keyset
    * step ([[prefetchRowFailure]]), with the tables' own statistics and with vote's injected; each of its statements
    * EXPLAINed, on each of the three tables.
    */
  def prefetchFailures: Seq[String] =
    if (prefetchScenarios.isEmpty) Seq("the prefetch's statements were not run")
    else for {
      stageName <- Seq(MovesReal, MovesInjected)
      ps = prefetchPlansBy.get(stageName).toSeq.flatMap(_.values)
      failure <- Seq("round_image", "images", "vote")
        .filterNot(t => ps.exists(p => p.error.isEmpty && rowsOn(p, t).nonEmpty))
        .map(t => s"no plan of $PrefetchGroup on $t: its statements were not captured, or not EXPLAINed") ++
        ps.flatMap { p =>
          p.error.map(e => s"not EXPLAINed ($e) [${p.sql.take(110)}]").toSeq ++
            Option.when(p.unbound)(s"no rows for its values: ${p.summary} [${p.sql.take(110)}]") ++
            Seq("round_image", "images", "vote").flatMap(t =>
              rowsOn(p, t).flatMap(r => prefetchRowFailure(t, r).map(why => s"$why: ${r.line} [${p.sql.take(110)}]")))
        }
    } yield s"[$stageName] $failure"

  /** The canary with the real statistics (no injection): the seed size's measure (decision 2). */
  def canaryReal: Map[String, Boolean] =
    named.filter(_.canary).map(n =>
      n.group -> shapesOf(n.group, "canary-real").exists(p => intersects(p).nonEmpty)).toMap
}
