package gatling.setup

import com.sun.management.GarbageCollectionNotificationInfo
import db.scalikejdbc.RoundConflicts
import db.scalikejdbc.{Round, RoundImageJdbc, User, WriteTx}
import play.api.Configuration
import scalikejdbc._
import services.distribution.ConflictsState
import services.distribution.{RoundConflictsHandler, RoundConflictsService, RoundDistributionHandler}
import services.jobs.{Job, JobJdbc, JobScheduler, StepContext, StepResult}
import testkit.TestData

import java.io.{File, PrintWriter}
import java.lang.management.{ManagementFactory, MemoryType}
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentLinkedQueue
import javax.management.openmbean.CompositeData
import javax.management.{Notification, NotificationEmitter, NotificationListener}
import scala.collection.mutable.ListBuffer
import scala.jdk.CollectionConverters._

/** The `round_conflicts` job's steps on the Gatling fixture (docs/plans/2026-12-06-disqualify-open-round.md, part 3,
  * task 10): the fixture's author with the most files made a juror of the contest (a conflict of interest of each of
  * their files), the binary round OPEN; for each window size (`bench.windows`, default 500,1000,2000) a disqualify of
  * their files and the requalify that brings them back. Each step's **handler time** is timed: `RoundConflictsHandler.step`
  * in its transaction, without the job row's update and the commit, which the scheduler does after it
  * (`JobScheduler.runStep`, private to `services.jobs`: no seam for the benchmark without a change of `app/`); each job's
  * **total** (from the press to Done, every step's transaction with its update and commit) is timed too. With each step:
  * the vote rows it moved (the round's `vote_aside` rows before and after, read in the step's transaction, outside the
  * time), and the heap: the most after a GC that started during the step (the JVM's GC notifications, matched to the
  * step by the GC's own start time, not by when its notification arrived, and the forced collections left out: none if
  * no GC ran), and after a GC forced at the step's end (`System.gc()`, outside the time: the live heap the step left).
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
    val status = try { body(); 0 }
    catch { case e: Throwable => e.printStackTrace(); 1 }
    sys.exit(status)
  }

  /** One step as measured; `from` and `to` its JVM uptime in ms, for the GCs that started in it. */
  private final case class StepRun(action: String, phase: String, files: Long, rows: Long, ms: Double, from: Long,
      to: Long,
      liveMb: Long)

  /** A GC: its start and end (JVM uptime, ms), its cause, and the heap after it (MB). */
  private final case class Gc(start: Long, end: Long, cause: String, afterMb: Long)

  private val gcs = new ConcurrentLinkedQueue[Gc]()

  private val heapPools: Set[String] =
    ManagementFactory.getMemoryPoolMXBeans.asScala.filter(_.getType == MemoryType.HEAP).map(_.getName).toSet

  ManagementFactory.getGarbageCollectorMXBeans.asScala.foreach {
    case e: NotificationEmitter => e.addNotificationListener(
        new NotificationListener {
          override def handleNotification(n: Notification, handback: Any): Unit =
            if (n.getType == GarbageCollectionNotificationInfo.GARBAGE_COLLECTION_NOTIFICATION) {
              val info = GarbageCollectionNotificationInfo.from(n.getUserData.asInstanceOf[CompositeData])
              val after = info.getGcInfo.getMemoryUsageAfterGc.asScala.collect {
                case (pool, usage) if heapPools.contains(pool) => usage.getUsed
              }.sum
              gcs.add(Gc(info.getGcInfo.getStartTime, info.getGcInfo.getEndTime, info.getGcCause, after / 1024 / 1024))
            }
        },
        null, null)
    case _ => ()
  }

  private def uptime: Long = ManagementFactory.getRuntimeMXBean.getUptime

  /** The most heap after a GC that started in `[from, to]`, the forced ones left out. */
  private def maxAfterGc(from: Long, to: Long): Option[Long] =
    gcs.asScala.filter(g => g.start >= from && g.start <= to && g.cause != "System.gc()").map(_.afterMb).maxOption

  /** The handler, timing each step and reading what it moved. */
  private final class Timed(config: Configuration)
      extends RoundConflictsHandler(config) {
    val runs = ListBuffer.empty[StepRun]
    override def step(job: Job, ctx: StepContext): StepResult = {
      val roundId = RoundConflictsHandler.roundIdOf(job)
      val before = RoundConflictsHandler.stateOf(job)
      def aside = sql"SELECT COUNT(*) FROM vote_aside WHERE round_id = $roundId".map(_.long(1)).single()(ctx.session,
        NoConnectionPoolContext, implicitly).get
      val asideBefore = aside
      val from = uptime
      val t0 = System.nanoTime()
      val result = super.step(job, ctx)
      val ms = (System.nanoTime() - t0) / 1e6
      val to = uptime
      val moved = math.abs(aside - asideBefore)
      val after = result match {
        case StepResult.Continue(st, _) => st.validate[ConflictsState].asOpt
        case d: StepResult.Done         => d.state.validate[ConflictsState].asOpt
        case _                          => None
      }
      System.gc()
      val mem = ManagementFactory.getMemoryMXBean.getHeapMemoryUsage.getUsed / 1024 / 1024
      runs += StepRun(RoundConflictsHandler.actionOf(job), before.phase,
        after.fold(0L)(_.handled - before.handled), moved, ms, from, to, mem)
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
      val juror = User.findByEmail("coi-bench-juror@gatling.test").headOption.getOrElse(
        TestData.createAccountIn(User("Bench juror",
          "coi-bench-juror@gatling.test", None, Set(User.JURY_ROLE), Some("hash"), Some(f.contestId),
          wikiAccount = Some(author))))
      val admin = User.findById(f.organizer._1).flatMap(u => User.findInContest(u.getId, f.contestId)).get
      val round = Round.findById(roundId).get
      val votes = sql"SELECT COUNT(*) FROM vote WHERE round_id = $roundId".map(_.long(1)).single().get
      val version = sql"SELECT VERSION()".map(_.string(1)).single().get
      val commit = try scala.sys.process.Process(Seq("git", "rev-parse", "--short", "HEAD")).!!.trim
      catch { case _: Exception => "unknown" }
      say(
        s"CoiJobBenchmark $stamp at commit $commit: MariaDB $version, round $roundId (binary, open: ${round.active}), $votes vote rows; " +
          s"the conflicts: $files files of one author (account ${juror.getId}); windows ${windows.mkString(", ")} " +
          s"(clamped to 1..${RoundImageJdbc.Chunk}); heap max ${Runtime.getRuntime.maxMemory / 1024 / 1024} MB; SQL logging off; " +
          "a step's time is the handler's (without the job row's update and the commit), a job's total from the press to Done")
      require(round.active && round.freezeCount == 0, "the binary round open")
      val distribution = app.injector.instanceOf[RoundDistributionHandler]
      say("window (taken) | action | phase | steps | files per step | vote rows per step | handler ms median (min-max) | max heap after a GC started in a step MB | live heap after a step MB (max)")
      windows.foreach { window =>
        val handler = new Timed(Configuration("jobs.roundConflicts.chunkFiles" -> window))
        val scheduler =
          new JobScheduler(Seq(handler, distribution), JobScheduler.Settings(mode = JobScheduler.Mode.Inline))
        val service = new RoundConflictsService(scheduler)
        // the press, then the job run inline to its end: every step's transaction with its update and commit
        def run(action: String, selection: RoundConflictsService.Selection, reason: Option[String]): (Job, Double) = {
          val t0 = System.nanoTime()
          val queued = service.queue(admin, Round.findById(roundId).get, action, selection, reason,
            RoundConflictsHandler.Source.Tab)
          val total = (System.nanoTime() - t0) / 1e6
          val job = JobJdbc.findById(queued.toOption.getOrElse(sys.error(s"refused: $queued")).id).get
          require(job.isDone, s"job ${job.id} ${job.status}: ${job.failure}")
          job -> total
        }
        val (dq, dqTotal) =
          run(RoundConflictsHandler.Action.Disqualify, RoundConflictsService.Selection.People(Seq(juror.getId)), None)
        val dqFlags = Round.findById(roundId).map(r => (r.active, r.freezeCount)).get
        val (rq, rqTotal) = run(RoundConflictsHandler.Action.Requalify, RoundConflictsService.Selection.All,
          Some(RoundConflicts.RequalifyReason.MistakenMatch))
        val rqFlags = Round.findById(roundId).map(r => (r.active, r.freezeCount)).get
        // the GC notifications come asynchronously: let the last ones arrive before they are matched to the steps
        Thread.sleep(1000)
        say(
          s"window $window (taken ${handler.chunkFiles}): disqualify job ${dq.id} asked ${RoundConflictsHandler.askedOf(dq)}, " +
            s"done ${RoundConflictsHandler.stateOf(dq).done}, total ${f1(dqTotal)} ms, round after $dqFlags; requalify job " +
            s"${rq.id} done ${RoundConflictsHandler.stateOf(rq).done}, total ${f1(rqTotal)} ms, round after $rqFlags")
        handler.runs.toSeq.groupBy(r => (r.action, r.phase)).toSeq.sortBy { case ((a, p), _) =>
          (a != RoundConflictsHandler.Action.Disqualify, Seq("pause", "apply", "verify").indexOf(p))
        }.foreach { case ((a, p), rs) =>
          val ms = rs.map(_.ms).toSeq
          say(s"$window (${handler.chunkFiles}) | $a | $p | ${rs.size} | ${median(rs.map(_.files.toDouble)).toLong} | " +
            s"${median(rs.map(_.rows.toDouble)).toLong} (max ${rs.map(_.rows).max}) | ${f1(median(ms))} (${f1(ms.min)}-${f1(ms.max)}) | " +
            s"${rs.flatMap(r => maxAfterGc(r.from, r.to)).maxOption.fold("no GC")(_.toString)} | ${rs.map(_.liveMb).max}")
        }
      }
    } finally log.close()
  }
}
