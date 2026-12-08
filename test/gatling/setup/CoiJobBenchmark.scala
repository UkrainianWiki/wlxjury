package gatling.setup

import db.scalikejdbc.{Round, RoundImageJdbc, User, WriteTx}
import play.api.Configuration
import scalikejdbc._
import services.distribution.{RoundConflictsHandler, RoundConflictsService, RoundDistributionHandler}
import services.jobs.{Job, JobJdbc, JobScheduler, StepContext, StepResult}

import java.io.{File, PrintWriter}
import java.lang.management.ManagementFactory
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import scala.collection.mutable.ListBuffer

/** The `round_conflicts` job's steps on the Gatling fixture (docs/plans/2026-12-06-disqualify-open-round.md, part 3,
  * task 10): the fixture's author with the most files made a juror of the contest (a conflict of interest of each of
  * their files), the binary round OPEN; for each window size (`bench.windows`, default 500,1000,2000) a disqualify of
  * their files and the requalify that brings them back, each step timed (its transaction, the scheduler's step), with
  * the vote rows it moved (the round's `vote_aside` rows before and after, read in the step's transaction, outside the
  * time) and the heap: the most after a GC during the step ([[HeapWatcher]]: none if no GC ran) and after a GC forced
  * at the step's end (`System.gc()`, outside the time: the live heap the step left).
  *
  * {{{
  * sbt 'set Test / javaOptions ++= Seq("-Xmx1g", "-Dfile.encoding=UTF-8",
  *        "-Dscalikejdbc.global.loggingSQLAndTime.enabled=false")' \
  *     'Test/runMain gatling.setup.CoiJobBenchmark'
  * }}}
  * Results to `bench.out` (target/gatling/coi-job-bench-<stamp>/summary.txt). Not a spec. Never with coverage on
  * (performance practices §2.3).
  */
object CoiJobBenchmark {
  private def prop(key: String, default: String) = sys.props.getOrElse(s"bench.$key", default)
  private val windows = prop("windows", "500,1000,2000").split(",").map(_.trim.toInt).toSeq
  private val stamp = LocalDateTime.now.format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
  private val outDir = new File(prop("out", s"target/gatling/coi-job-bench-$stamp"))

  implicit private val session: DBSession = AutoSession

  def main(args: Array[String]): Unit = {
    val status = try { body(); 0 } catch { case e: Throwable => e.printStackTrace(); 1 }
    sys.exit(status)
  }

  /** One step as measured. */
  private final case class StepRun(action: String, phase: String, files: Long, rows: Long, ms: Double,
      maxAfterGcMb: Option[Long], liveMb: Long)

  /** The handler, timing each step and reading what it moved. */
  private final class Timed(config: Configuration, distribution: RoundDistributionHandler)
      extends RoundConflictsHandler(config, distribution) {
    val runs = ListBuffer.empty[StepRun]
    override def step(job: Job, ctx: StepContext): StepResult = {
      val roundId = RoundConflictsHandler.roundIdOf(job)
      val before = RoundConflictsHandler.stateOf(job)
      def aside = sql"SELECT COUNT(*) FROM vote_aside WHERE round_id = $roundId".map(_.long(1)).single()(ctx.session,
        scalikejdbc.NoConnectionPoolContext, implicitly).get
      val asideBefore = aside
      HeapWatcher.start(s"${RoundConflictsHandler.actionOf(job)} ${before.phase}")
      val t0 = System.nanoTime()
      val result = super.step(job, ctx)
      val ms = (System.nanoTime() - t0) / 1e6
      val heap = HeapWatcher.end()
      val moved = math.abs(aside - asideBefore)
      val after = result match {
        case StepResult.Continue(st, _) => st.validate[services.distribution.ConflictsState].asOpt
        case d: StepResult.Done         => d.state.validate[services.distribution.ConflictsState].asOpt
        case _                          => None
      }
      System.gc()
      val mem = ManagementFactory.getMemoryMXBean.getHeapMemoryUsage.getUsed / 1024 / 1024
      runs += StepRun(RoundConflictsHandler.actionOf(job), before.phase,
        after.fold(0L)(_.handled - before.handled), moved, ms, heap.flatMap(_.maxAfterGcMb), mem)
      result
    }
  }

  private def median(xs: Seq[Double]): Double = {
    val s = xs.sorted
    if (s.isEmpty) 0 else if (s.size % 2 == 1) s(s.size / 2) else (s(s.size / 2 - 1) + s(s.size / 2)) / 2
  }

  private def f1(x: Double) = f"$x%.1f"

  private def body(): Unit = {
    require(!GatlingConfig.external, "Use the disposable fixture, never an external target")
    val f = GatlingTestFixture
    val app = f.application
    GlobalSettings.loggingSQLAndTime = LoggingSQLAndTimeSettings(enabled = false)
    outDir.mkdirs()
    val log = new PrintWriter(new File(outDir, "summary.txt"), "UTF-8")
    def say(line: String): Unit = { println(s"[coi-job] $line"); log.println(line); log.flush() }
    try {
      val roundId = f.roundBinaryId
      val (author, files) = sql"""SELECT i.author, COUNT(*) FROM round_image ri JOIN images i ON i.page_id = ri.page_id
                                  WHERE ri.round_id = $roundId AND ri.status = 'in' AND i.author IS NOT NULL
                                  GROUP BY i.author ORDER BY COUNT(*) DESC LIMIT 1"""
        .map(rs => rs.string(1) -> rs.long(2)).single().get
      // the author's account, a juror of the contest: each of their files a conflict of interest
      val juror = User.findByEmail("coi-bench-juror@gatling.test").headOption.getOrElse(User.create(User("Bench juror",
        "coi-bench-juror@gatling.test", None, Set(User.JURY_ROLE), Some("hash"), Some(f.contestId), wikiAccount = Some(author))))
      val admin = User.findById(f.organizer._1).flatMap(u => User.findInContest(u.getId, f.contestId)).get
      val round = Round.findById(roundId).get
      val votes = sql"SELECT COUNT(*) FROM vote WHERE round_id = $roundId".map(_.long(1)).single().get
      val version = sql"SELECT VERSION()".map(_.string(1)).single().get
      say(s"CoiJobBenchmark $stamp: MariaDB $version, round $roundId (binary, open: ${round.active}), $votes vote rows; " +
        s"the conflicts: $files files of one author (account ${juror.getId}); windows ${windows.mkString(", ")} " +
        s"(clamped to 1..${RoundImageJdbc.Chunk}); heap max ${HeapWatcher.maxHeapMb} MB; SQL logging off")
      require(round.active && round.freezeCount == 0, "the binary round open")
      val distribution = app.injector.instanceOf[RoundDistributionHandler]
      say("window (taken) | action | phase | steps | files per step | vote rows per step | ms median (min-max) | max heap after GC in a step MB | live heap after a step MB (max)")
      windows.foreach { window =>
        val handler = new Timed(Configuration("jobs.roundConflicts.chunkFiles" -> window), distribution)
        val scheduler = new JobScheduler(Seq(handler, distribution), JobScheduler.Settings(mode = JobScheduler.Mode.Inline))
        val service = new RoundConflictsService(scheduler)
        def run(action: String, selection: RoundConflictsService.Selection, reason: Option[String]): Job = {
          val queued = service.queue(admin, Round.findById(roundId).get, action, selection, reason, RoundConflictsHandler.Source.Tab)
          val job = JobJdbc.findById(queued.toOption.getOrElse(sys.error(s"refused: $queued")).id).get
          require(job.isDone, s"job ${job.id} ${job.status}: ${job.failure}")
          job
        }
        val dq = run(RoundConflictsHandler.Action.Disqualify, RoundConflictsService.Selection.People(Seq(juror.getId)), None)
        val dqFlags = Round.findById(roundId).map(r => (r.active, r.freezeCount)).get
        val rq = run(RoundConflictsHandler.Action.Requalify, RoundConflictsService.Selection.All,
          Some(db.scalikejdbc.RoundConflicts.RequalifyReason.MistakenMatch))
        val rqFlags = Round.findById(roundId).map(r => (r.active, r.freezeCount)).get
        say(s"window $window (taken ${handler.chunkFiles}): disqualify job ${dq.id} asked ${RoundConflictsHandler.askedOf(dq)}, " +
          s"done ${RoundConflictsHandler.stateOf(dq).done}, round after $dqFlags; requalify job ${rq.id} done " +
          s"${RoundConflictsHandler.stateOf(rq).done}, round after $rqFlags")
        handler.runs.toSeq.groupBy(r => (r.action, r.phase)).toSeq.sortBy { case ((a, p), _) =>
          (a != RoundConflictsHandler.Action.Disqualify, Seq("pause", "apply", "verify").indexOf(p)) }.foreach { case ((a, p), rs) =>
          val ms = rs.map(_.ms).toSeq
          say(s"$window (${handler.chunkFiles}) | $a | $p | ${rs.size} | ${median(rs.map(_.files.toDouble)).toLong} | " +
            s"${median(rs.map(_.rows.toDouble)).toLong} (max ${rs.map(_.rows).max}) | ${f1(median(ms))} (${f1(ms.min)}-${f1(ms.max)}) | " +
            s"${rs.flatMap(_.maxAfterGcMb).maxOption.fold("no GC")(_.toString)} | ${rs.map(_.liveMb).max}")
        }
      }
    } finally log.close()
  }
}
