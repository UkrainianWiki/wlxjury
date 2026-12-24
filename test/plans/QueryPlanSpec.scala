package plans

import org.specs2.execute.Result
import org.specs2.mutable.Specification
import org.specs2.specification.BeforeAfterAll
import testkit.SerialGroup

/** Query plans of the juror's statements, from the code that runs (docs/plans/2026-11-13-query-plan-checks.md,
  * P1, the D spec): a seeded corner of production's shape (the one that made MariaDB 10.6 choose
  * vote's round ∩ juror intersection before V100), a committed statistics snapshot scaled to
  * production's size, the juror's pages captured as they run, every vote statement EXPLAINed
  * rebound to the corner.
  *
  *  - **R1**: no index-merge intersection on vote;
  *  - **R3**: the named groups' constant-bound single-table vote access uses its expected key
  *    (test/resources/plans/rules.json);
  *  - **the canary**: with V100's four indexes back (and ANALYZE, the snapshot injected and read
  *    back) the canary groups show the intersection; so the check can see what V100 fixed;
  *  - **the vote moves** (`ImageJdbc.moveVotesAside`, `moveVotesBack`): on a fixture of files in four rounds with
  *    three jurors each and a small `vote_aside` ([[PlanSeed.moves]]), every statement of a move reads `vote` and
  *    `vote_aside` by the move's own key, and `round_image` (the restore's check of a disqualified file's rows aside)
  *    by one lookup of its primary key ([[QueryPlanRun.voteMoveFailures]]).
  *
  * In its own forked JVM (build.sbt, `Test / testGrouping`) with its own container
  * ([[PlanDb]]), thrown away with it; in any other JVM it skips, saying why. MariaDB 10.6 only
  * (decision 9 = C): on another server it skips, saying why. In package `plans`, not `db`, so
  * `testOnly db.*` doesn't run it; run it alone with `testOnly plans.QueryPlanSpec`. The report goes to `target/query-plans/` ([[QueryPlanReport]]).
  *
  * Regenerate the snapshot after changing the seed: `Test/runMain plans.QueryPlanTool snapshot`.
  */
class QueryPlanSpec extends Specification with BeforeAfterAll with SerialGroup {
  override protected def serialReason: String =
    "starts a container or a database of its own, runs DDL or locks tables, swaps the JVM's default pool, opens a connection outside the pools and runs its work on threads of its own"

  sequential

  private val skip = PlanDb.skipReason()
  private var db: Option[PlanDb] = None

  /** The run, once, in beforeAll: a failure (Docker, the seed, a read-back) is kept, never retried. */
  private var outcome: Either[Throwable, QueryPlanRun] = Left(new IllegalStateException("not run"))

  override def beforeAll(): Unit = {
    QueryPlanReport.clear()
    skip match {
      case Some(reason) => QueryPlanReport.skipped(reason)
      case None         =>
        outcome =
          try {
            val started = PlanDb.start()
            db = Some(started)
            val run = new QueryPlanRun(PlanCheck.rules(), PlanDb.SupportedServer)
            run.run(started, StatsSnapshot.resource(PlanDb.SupportedServer))
            Right(run)
          } catch { case e: Throwable => Left(e) }
    }
  }

  override def afterAll(): Unit =
    try if (skip.isEmpty) outcome.fold(QueryPlanReport.failed, QueryPlanReport.write(_, db))
    finally db.foreach(_.stop())

  private def check(failures: QueryPlanRun => Seq[String]): Result =
    skip match {
      case Some(reason) => skipped(reason)
      case None         =>
        outcome.fold(e => failure(s"the run failed: $e"),
          run => {
            val f = failures(run)
            if (f.isEmpty) success else failure(f.mkString("\n", "\n", ""))
          })
    }

  "The juror's statements on a production-shaped corner" should {

    // a read-back that differs stops the run (QueryPlanRun.inject): it fails here
    "run on a seeded database, the statistics snapshot injected and read back before each EXPLAIN batch" in
      check(_ => Nil)

    "R1: use no index-merge intersection on vote, every vote statement EXPLAINed and bound" in check(_.r1Failures)

    "R3: read vote by the expected key in the named groups" in check(_.r3Failures)

    "show the intersection with V100's four indexes back (the canary)" in check(_.canaryFailures)

    // QueryPlanRun.voteMoveFailures: the fixture's files are in four rounds with three jurors each, and vote_aside is
    // small (PlanSeed.moves)
    "read vote and vote_aside in every statement of the vote moves by the move's own key, and round_image by one lookup of its primary key: no other round's rows, no scan, no subquery" in
      check { run =>
        run.voteMovePlans.foreach(p => println(s"VOTEMOVE $p"))
        run.voteMoveFailures
      }

    // QueryPlanRun.handlerLockFailures: the same fixture, 600 files of a round (PlanScenarios.handlerLocks)
    "read images, vote, vote_aside, criteria_rate and round_image in the locking statements of the jobs that move or remove votes by their ids by one lookup of their own row: no scan, no list as the access (the bounded read of criteria rates apart), no subquery" in
      check { run =>
        run.handlerPlans.foreach(p => println(s"HANDLERLOCK $p"))
        run.handlerLockFailures
      }

    // QueryPlanRun.prefetchFailures: the same fixture, a step's 50 files of a round (PlanScenarios.prefetchFiles)
    "read round_image, images and vote in the paced prefetch's read of a round's files given to its jurors as a keyset step: the round's files from the cursor by round_image's primary key, each file's row by a lookup, the votes by the step's files, no table read whole" in
      check { run =>
        run.prefetchPlans.foreach(p => println(s"PREFETCH $p"))
        run.prefetchFailures
      }
  }
}
