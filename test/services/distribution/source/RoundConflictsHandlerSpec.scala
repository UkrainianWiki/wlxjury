package services
package distribution
package source

import db.scalikejdbc._
import org.intracer.wmua.{ContestJury, Image}
import org.specs2.specification.AfterEach
import play.api.Configuration
import play.api.libs.json.{JsObject, Json}
import scalikejdbc._
import services.imports.DeletedFiles
import services.jobs._
import services.{RoundService, TestRoundServices}
import testkit.DbSpec

import java.util.concurrent.atomic.AtomicInteger
import scala.collection.mutable

/** The `round_conflicts` job (docs/plans/2026-12-06-disqualify-open-round.md, part 1, task 2): a stopped round's
  * conflicts of interest disqualified, or its disqualified files requalified, in windows of the job's files, one short
  * transaction each, the round held by the job meanwhile; its verify, its change log entries and log lines; a crash in
  * a window and its Retry, a Cancel part-way, a Start saved while it holds a stopped round, its refusals, and a file
  * that stopped being a conflict before its window. The round's invariants after each scenario (testing §3.2). Jobs
  * run inline; truncation.
  */
class RoundConflictsHandlerSpec extends DbSpec with AfterEach {

  /** The rating a vote's page showed, which every vote names: its round's, a yes/no round here (`Round`'s default). */
  private val PageRates = Round.binaryRound.id

  private val schedulers = mutable.Buffer.empty[JobScheduler]
  override protected def after: Any = { schedulers.foreach(_.stop()); schedulers.clear() }

  import RoundConflictsHandler.Action

  /** The handler with hooks: a window that crashes once, code run after the commit of a given window, and the round's
    * flags as each window read them in its transaction.
    */
  private class TestConflicts(config: Configuration)
      extends RoundConflictsHandler(config) {
    val windows = new AtomicInteger()
    @volatile var crashAtWindow: Option[Int] = None
    val afterWindows: mutable.Map[Int, () => Unit] = mutable.Map.empty
    val during: mutable.Buffer[(Boolean, Int)] = mutable.Buffer.empty

    /** Code run inside a window's transaction after its writes, before its own check (a writer that ignores the hold). */
    val tamperAtWindow: mutable.Map[Int, (Long, Seq[Long], DBSession) => Unit] = mutable.Map.empty

    /** A step of this phase crashes once. */
    @volatile var crashAtPhase: Option[String] = None

    override protected def afterWindow(roundId: Long, pageIds: Seq[Long])(implicit session: DBSession): Unit = {
      val n = windows.incrementAndGet()
      during.synchronized(during += sql"SELECT active, freeze_count FROM round WHERE id = $roundId"
        .map(rs => (rs.boolean(1), rs.int(2))).single().get)
      tamperAtWindow.remove(n).foreach(_(roundId, pageIds, session))
      if (crashAtWindow.contains(n)) { crashAtWindow = None; throw new RuntimeException(s"simulated crash in window $n") }
    }

    override def step(job: Job, ctx: StepContext): StepResult = {
      if (crashAtPhase.contains(RoundConflictsHandler.stateOf(job).phase)) {
        crashAtPhase = None; throw new RuntimeException("simulated crash")
      }
      val before = windows.get
      val result = super.step(job, ctx)
      val now = windows.get
      if (now > before) afterWindows.remove(now).foreach(f => ctx.afterCommit(f()))
      result
    }
  }

  /** A contest whose files 1 to `others` are by nobody in it and 1001 on (`conflicts` of them) by its board member; a
    * yes/no round of every file to two jurors, created, rated by the first juror, with criteria rates, and stopped.
    */
  private final class Fixture(conflicts: Int, others: Int = 4, window: Int = 500) {
    val distribution: RoundDistributionHandler = TestRoundServices.handler()
    val handler = new TestConflicts(Configuration("jobs.roundConflicts.chunkFiles" -> window))
    val scheduler: JobScheduler = TestRoundServices.inlineScheduler(distribution, handler)
    schedulers += scheduler
    val rounds = new RoundService(Round, scheduler, distribution)

    implicit val contest: ContestJury = createContests(10).head
    val conflictIds: Seq[Long] = (1L to conflicts.toLong).map(1000L + _)
    val otherIds: Seq[Long] = (1L to others.toLong)
    private val images = (otherIds ++ conflictIds).map(i =>
      Image(i, s"File:Image$i.jpg", Some(s"url$i"), None, 640, 480, Some(s"12-345-$i"),
        author = Option.when(i > 1000)("Board member")))
    imageDao.batchInsert(images)
    CategoryLinkJdbc.addToCategory(contestDao.findById(contest.getId).get.categoryId.get, images)
    val jurors: Seq[User] = Seq(
      User.create(User("Juror", "juror@example.com", None, Set("jury"), Some("h"), contest.id)),
      User.create(User("Juror 2", "juror2@example.com", None, Set("jury"), Some("h"), contest.id)))
    val admin: User = User.create(User("Admin", "admin@example.com", None, Set("admin"), Some("h"), contest.id))
    val board: User = User.create(User("Board", "", None, Set(User.BOARD_ROLE), Some("h"), contest.id,
      wikiAccount = Some("Board member")))
    val r: Long = rounds.createNewRound(Round(None, 1, Some("R"), contest.getId, distribution = 0, active = true),
      jurors.map(_.getId)).getId
    DB.autoCommit { implicit s =>
      sql"UPDATE vote SET rate = IF(id % 2 = 0, 1, -1) WHERE round_id = $r AND jury_id = ${jurors.head.getId}".update()
      sql"""INSERT INTO criteria_rate (vote_id, criterion_id, rate)
            SELECT s.id, 1, 1 + s.id % 5 FROM vote s WHERE s.round_id = $r""".update()
    }
    require(Round.setActiveGuarded(r, active = false))

    def round: Round = Round.findById(r).get

    /** Queues the job (in its own transaction) and runs it inline to its end: the job as it ended. */
    def run(action: String, pages: Seq[Long], reason: Option[String] = None): Job = {
      val queued = DB.localTx(implicit s =>
        scheduler.enqueue(RoundConflictsHandler.newJob(round, action, pages, reason, RoundConflictsHandler.Source.Tab,
          admin.getId)))
        .toOption.get
      scheduler.started(queued.id)
      JobJdbc.findById(queued.id).get
    }
  }

  // ── reads ──────────────────────────────────────────────────────────────────

  private def votes(table: SQLSyntax, r: Long): Set[(Long, Long, Long, Int)] = DB.readOnly { implicit s =>
    sql"SELECT id, page_id, jury_id, rate FROM $table WHERE round_id = $r".map(rs =>
      (rs.long(1), rs.long(2), rs.long(3), rs.int(4))).list().toSet
  }

  private def criteriaRates(r: Long): Set[(Long, Long, Int)] = DB.readOnly { implicit s =>
    sql"""SELECT c.vote_id, c.criterion_id, c.rate FROM criteria_rate c
          WHERE c.vote_id IN (SELECT id FROM vote WHERE round_id = $r UNION SELECT id FROM vote_aside WHERE round_id = $r)"""
      .map(rs => (rs.long(1), rs.long(2), rs.int(3))).list().toSet
  }

  private def statuses(r: Long): Map[Long, String] = RoundImageJdbc.byRound(r).map(x => x.pageId -> x.status).toMap

  private def withStatus(r: Long, status: String): Set[Long] = statuses(r).collect { case (p, `status`) => p }.toSet

  /** The round's events (V88): (action, page), every one. */
  private def events(r: Long): Seq[(String, Long)] = DB.readOnly { implicit s =>
    sql"SELECT action, page_id FROM round_image_event WHERE round_id = $r ORDER BY id".map(rs =>
      (rs.string(1), rs.long(2))).list()
  }

  /** The round's change log entries: path and detail. */
  private def changes(r: Long): Seq[(String, JsObject)] = DB.readOnly { implicit s =>
    sql"""SELECT detail FROM contest_change WHERE JSON_EXTRACT(detail, '$$.round') = $r ORDER BY id"""
      .map(rs => Json.parse(rs.string(1)).as[JsObject]).list()
      .map(d => (d \ "path").as[String] -> d)
  }

  /** The round's active flag, freeze count and saved flag. */
  private def roundState(r: Long): (Boolean, Int, Option[Boolean]) = DB.readOnly { implicit s =>
    sql"SELECT active, freeze_count, active_before_freeze FROM round WHERE id = $r"
      .map(rs => (rs.boolean(1), rs.int(2), rs.booleanOpt(3))).single().get
  }

  private val Stopped = (false, 0, None)
  private val Open = (true, 0, None)

  /** `f`'s result and the lines logged on the `coi` logger meanwhile, at INFO and above. */
  private def coiLog[T](f: => T): (T, Seq[String]) = {
    val logger = org.slf4j.LoggerFactory.getLogger("coi").asInstanceOf[ch.qos.logback.classic.Logger]
    val appender = new ch.qos.logback.core.read.ListAppender[ch.qos.logback.classic.spi.ILoggingEvent]
    appender.start()
    logger.addAppender(appender)
    try {
      val result = f
      import scala.jdk.CollectionConverters._
      (result,
        appender.list.asScala.toSeq.filter(_.getLevel.isGreaterOrEqual(ch.qos.logback.classic.Level.INFO))
          .map(_.getFormattedMessage))
    } finally logger.detachAppender(appender)
  }

  /** A log line of ids, codes and counts only: an event name, then `key=value` fields of digits or codes. */
  private val IdsAndCounts = """[a-z_]+( [a-zA-Z]+=[0-9a-z_.\-]+)+""".r

  /** What a job's details may carry: files and counts, never a vote or a rate. */
  private val DetailKeys =
    Set("roundId", "action", "reason", "phase", "asked", "done", "already", "skipped", "cancellable")

  private def details(f: Fixture, job: Job): JsObject = f.handler.details(JobJdbc.findById(job.id).get)

  // ── the scenarios ──────────────────────────────────────────────────────────

  "a round_conflicts job" should {

    "disqualify a stopped round's 1,200 conflicts in three windows, every vote aside with its criteria rates, held meanwhile" in {
      val f = new Fixture(conflicts = 1200)
      val r = f.r
      val before = votes(sqls"vote", r)
      val rates = criteriaRates(r)
      val (job, log) = coiLog(f.run(Action.Disqualify, f.conflictIds))
      val st = RoundConflictsHandler.stateOf(job)
      val d = details(f, job)
      (job.status === JobStatus.Done) and (f.handler.windows.get === 3) and
        // held by the job in every window: frozen, inactive; stopped after
        (f.handler.during.toSeq === Seq.fill(3)((false, 1))) and (roundState(r) === Stopped) and
        (withStatus(r, "dq") === f.conflictIds.toSet) and (withStatus(r, "in") === f.otherIds.toSet) and
        (votes(sqls"vote_aside", r) === before.filter(_._2 > 1000)) and
        (votes(sqls"vote", r) === before.filter(_._2 < 1000)) and (criteriaRates(r) === rates) and
        // one event per file, by the admin who asked
        (events(r).map(_._2).sorted === f.conflictIds) and (events(r).map(_._1).toSet === Set("disqualify")) and
        (RoundImageJdbc.disqualified(r).map(_.by).toSet === Set(f.admin.id)) and
        (st.done === 1200L) and (st.already === 0L) and (st.skipped === 0L) and (st.votesAside === 2400L) and
        (st.frozen must beEmpty) and (st.phase === RoundConflictsHandler.Phase.Done) and
        (job.progressDone === Some(1200L)) and (job.progressTotal === Some(1200L)) and
        // the change log: its start, with what was asked, and its end, with what it did
        (changes(r).map(_._1).takeRight(2) === Seq(RoundChanges.Path.CoiDisqualify,
          RoundChanges.Path.CoiDisqualifyEnd)) and
        ((changes(r).takeRight(2).head._2 \ "coi" \ "asked").as[Long] === 1200L) and
        ((changes(r).last._2 \ "ended" \ "outcome").as[String] === "finished") and
        ((changes(r).last._2 \ "ended" \ "done").as[Long] === 1200L) and
        ((changes(r).last._2 \ "job").as[Long] === job.id) and
        // details: files and counts only
        (d.keys.toSet.diff(DetailKeys) must beEmpty) and ((d \ "done").as[Long] === 1200L) and
        // logged by ids and counts: its end
        (log.map(_.takeWhile(_ != ' ')) === Seq("coi_matched", "coi_matched", "coi_matched", "coi_job_done")) and
        (log.last must startWith(s"coi_job_done roundId=$r jobId=${job.id} action=disqualify")) and
        // who each file matched, a line per window: page id, account id, role code
        (log.head must startWith(s"coi_matched roundId=$r jobId=${job.id} files=1001:${f.board.getId}:board,1002:")) and
        (log.filter(_.startsWith("coi_matched")).map(_.split(",").length) === Seq(500, 500, 200)) and
        (log.filterNot(_.startsWith("coi_matched")).forall(IdsAndCounts.matches) must beTrue) and
        (RoundImageInvariants.violations(r) must beEmpty)
    }

    "requalify them in three windows, the votes and criteria rates back exactly, the round stopped after" in {
      val f = new Fixture(conflicts = 1200)
      val r = f.r
      val before = votes(sqls"vote", r)
      val rows = RoundImageJdbc.byRound(r)
      val rates = criteriaRates(r)
      f.run(Action.Disqualify, f.conflictIds).status === JobStatus.Done
      f.handler.windows.set(0)
      f.handler.during.clear()
      val (job, log) = coiLog(f.run(Action.Requalify, f.conflictIds, Some(RoundConflicts.RequalifyReason.ConflictEnded)))
      val st = RoundConflictsHandler.stateOf(job)
      (job.status === JobStatus.Done) and (f.handler.windows.get === 3) and
        (f.handler.during.toSeq === Seq.fill(3)((false, 1))) and (roundState(r) === Stopped) and
        (votes(sqls"vote", r) === before) and (votes(sqls"vote_aside", r) must beEmpty) and
        (criteriaRates(r) === rates) and (RoundImageJdbc.byRound(r) === rows) and
        (events(r).count(_._1 == "requalify") === 1200) and
        (events(r).filter(_._1 == "requalify").map(_._2).distinct.size === 1200) and
        (st.done === 1200L) and
        (changes(r).map(_._1).takeRight(2) === Seq(RoundChanges.Path.CoiRequalify,
          RoundChanges.Path.CoiRequalifyEnd)) and
        ((changes(r).takeRight(2).head._2 \ "coi" \ "reason").as[String] === "conflict_ended") and
        (log.map(_.takeWhile(_ != ' ')) === Seq("coi_job_done")) and (log.forall(IdsAndCounts.matches) must beTrue) and
        (RoundImageInvariants.violations(r) must beEmpty)
    }

    "roll a crashed window back with its cursor; a vote while released; Retry finishes with no event doubled" in {
      val f = new Fixture(conflicts = 1200)
      val r = f.r
      val votesBefore = votes(sqls"vote", r)
      val ratesBefore = criteriaRates(r)
      f.handler.crashAtWindow = Some(2)
      val (failed, failLog) = coiLog(f.run(Action.Disqualify, f.conflictIds))
      // after the crash: the first window's files aside, the others' votes as they were
      val firstFiles = f.conflictIds.take(500).toSet
      val atCrash = (votes(sqls"vote", r) === votesBefore.filterNot(v => firstFiles(v._2))) and
        (votes(sqls"vote_aside", r) === votesBefore.filter(v => firstFiles(v._2))) and (criteriaRates(r) === ratesBefore)
      val st = RoundConflictsHandler.stateOf(failed)
      val firstWindow = f.conflictIds.take(500)
      // the first window's writes and cursor committed, the second's rolled back; the round released, stopped
      val afterCrash =
        (failed.status, failed.failure.map(_.key), st.cursor, st.done, withStatus(r, "dq"), events(r).size,
          roundState(r), st.frozen)
      // released: the round started, a juror votes on a file of the third window, the round stopped again
      val voted = f.conflictIds(1100)
      require(Round.setActiveGuarded(r, active = true))
      val vote = VoteJdbc.rateIfOpen(voted, f.jurors(1).getId, r, 1, PageRates)
      require(Round.setActiveGuarded(r, active = false))
      val retried = f.scheduler.retry(failed.id, by = Some(f.admin.getId))
      val done = JobJdbc.findById(failed.id).get
      val votedRow = votesBefore.find(v => v._2 == voted && v._3 == f.jurors(1).getId).get
      atCrash and
        (afterCrash === ((JobStatus.Failed, Some(JobError.CrashedKey), firstWindow.last, 500L, firstWindow.toSet, 500,
          Stopped, Nil))) and
        // after the Retry: every vote aside with its id, the one cast while released with its new rate; no criteria rate lost
        (votes(sqls"vote", r) === votesBefore.filter(_._2 < 1000)) and
        (votes(sqls"vote_aside", r) === (votesBefore.filter(_._2 > 1000) - votedRow + votedRow.copy(_4 = 1))) and
        (criteriaRates(r) === ratesBefore) and
        (failLog.map(_.takeWhile(_ != ' ')) === Seq("coi_matched", "coi_job_failed")) and
        (failLog.filterNot(_.startsWith("coi_matched")).forall(IdsAndCounts.matches) must beTrue) and
        (vote must beRight(1)) and (retried must beRight) and (done.status === JobStatus.Done) and
        (withStatus(r, "dq") === f.conflictIds.toSet) and
        // one event per file: the rolled-back window's none, its files' once, after the Retry
        (events(r).map(_._2).sorted === f.conflictIds) and
        // the vote cast while released, moved aside with its file
        (votes(sqls"vote_aside", r).find(v => v._2 == voted && v._3 == f.jurors(1).getId).map(_._4) must beSome(1)) and
        (RoundConflictsHandler.stateOf(done).done === 1200L) and (roundState(r) === Stopped) and
        // its start once, its failure (with the crash's reference) and its end
        (changes(r).map(_._1).filter(_.startsWith("coi")) === Seq(RoundChanges.Path.CoiDisqualify,
          RoundChanges.Path.CoiDisqualifyEnd, RoundChanges.Path.CoiDisqualifyEnd)) and
        (changes(r).filter(_._1 == RoundChanges.Path.CoiDisqualifyEnd).map(c =>
          (c._2 \ "ended" \ "outcome").as[String]) ===
          Seq("failed", "finished")) and
        ((changes(r).filter(_._1 == RoundChanges.Path.CoiDisqualifyEnd).head._2 \ "ended" \ "reference").asOpt[
          String] ===
          failed.failure.flatMap(_.reference)) and
        (RoundImageInvariants.violations(r) must beEmpty)
    }

    "end on Cancel after its first window: the round released, 500 files done, the rest as they were, a note" in {
      val f = new Fixture(conflicts = 1200)
      val r = f.r
      val before = votes(sqls"vote", r)
      val jobId = new java.util.concurrent.atomic.AtomicLong()
      f.handler.afterWindows(1) = () => f.scheduler.cancel(jobId.get, by = Some(f.admin.getId)): Unit
      val queued = DB.localTx(implicit s =>
        f.scheduler.enqueue(RoundConflictsHandler.newJob(f.round, Action.Disqualify,
          f.conflictIds, None, RoundConflictsHandler.Source.Tab, f.admin.getId)))
        .toOption.get
      jobId.set(queued.id)
      val (_, log) = coiLog(f.scheduler.started(queued.id))
      val job = JobJdbc.findById(queued.id).get
      val firstWindow = f.conflictIds.take(500)
      (job.status === JobStatus.Cancelled) and (f.handler.windows.get === 1) and (roundState(r) === Stopped) and
        (withStatus(r, "dq") === firstWindow.toSet) and
        (votes(sqls"vote", r) === before.filterNot(v => firstWindow.contains(v._2))) and
        (f.handler.cancelledNote(job) must beSome(
          JobError(RoundConflictsHandler.CancelledDisqualifyKey, Seq("500", "1200")))) and
        (changes(r).map(_._1).filter(_.startsWith("coi")) === Seq(RoundChanges.Path.CoiDisqualify,
          RoundChanges.Path.CoiDisqualifyEnd)) and
        ((changes(r).last._2 \ "ended" \ "outcome").as[String] === "cancelled") and
        ((changes(r).last._2 \ "ended" \ "done").as[Long] === 500L) and
        (log.map(_.takeWhile(_ != ' ')) === Seq("coi_matched", "coi_job_cancelled")) and
        (log.filterNot(_.startsWith("coi_matched")).forall(IdsAndCounts.matches) must beTrue) and
        (RoundImageInvariants.violations(r) must beEmpty)
    }

    "keep a deleted file deleted in a requalify window after a Start saved while it holds a stopped round" in {
      val f = new Fixture(conflicts = 6, window = 2)
      val r = f.r
      val Seq(c1, _, _, _, c5, _) = f.conflictIds
      val before = votes(sqls"vote", r)
      f.run(Action.Disqualify, f.conflictIds).status === JobStatus.Done
      // deleted on Commons while disqualified, the round stopped: c1 (first window), c5 (third)
      DB.localTx(implicit s => DeletedFiles.markDeleted(Seq(c1, c5)))
      f.handler.windows.set(0)
      val started = new java.util.concurrent.atomic.AtomicReference[Round.StartStop]()
      // after the first window: a Start, saved for the job's end (F11); c1, requalified `in` while the round was not
      // open, has its votes moved aside at once
      f.handler.afterWindows(1) = () => started.set(Round.setActiveOutcome(r, active = true, by = Some(f.admin.getId)))
      val job = f.run(Action.Requalify, f.conflictIds, Some(RoundConflicts.RequalifyReason.MistakenMatch))
      (job.status === JobStatus.Done) and (started.get === Round.StartStop.SavedForJob) and
        (f.handler.windows.get === 3) and (roundState(r) === Open) and
        (statuses(r).get(c1) === Some("deleted")) and (statuses(r).get(c5) === Some("deleted")) and
        (votes(sqls"vote_aside", r).map(_._2) === Set(c1, c5)) and
        (votes(sqls"vote_aside", r) === before.filter(v => Set(c1, c5).contains(v._2))) and
        (withStatus(r, "in") === (f.otherIds ++ f.conflictIds).toSet -- Set(c1, c5)) and
        (RoundImageInvariants.violations(r) must beEmpty)
    }

    "skip a file that stopped being a conflict before its window, and pass its verify" in {
      val f = new Fixture(conflicts = 6, window = 2)
      val r = f.r
      val changed = f.conflictIds(4)
      val votesBefore = votes(sqls"vote", r)
      f.handler.afterWindows(1) = () =>
        DB.autoCommit(implicit s => sql"UPDATE images SET author = 'Somebody' WHERE page_id = $changed".update(): Unit)
      val job = f.run(Action.Disqualify, f.conflictIds)
      val st = RoundConflictsHandler.stateOf(job)
      (job.status === JobStatus.Done) and (st.done === 5L) and (st.skipped === 1L) and
        (withStatus(r, "dq") === f.conflictIds.toSet - changed) and (statuses(r).get(changed) === Some("in")) and
        (votes(sqls"vote", r).filter(_._2 == changed) === votesBefore.filter(_._2 == changed)) and
        ((changes(r).last._2 \ "ended" \ "skipped").as[Long] === 1L) and
        (RoundImageInvariants.violations(r) must beEmpty)
    }

    "check each window in its own transaction: one whose check fails is undone with its cursor, the job failed with its key, nothing half written [review X1]" in {
      val f = new Fixture(conflicts = 6, window = 2)
      val r = f.r
      val votesBefore = votes(sqls"vote", r)
      // a writer that ignores the hold (none of the app's: a hand edit) puts a file of the second window back, inside it
      f.handler.tamperAtWindow(2) = (round, pages, session) =>
        sql"UPDATE round_image SET status = 'in' WHERE round_id = $round AND page_id = ${pages.head}".update()(
          session): Unit
      val job = f.run(Action.Disqualify, f.conflictIds)
      val st = RoundConflictsHandler.stateOf(job)
      val first = f.conflictIds.take(2)
      (job.status === JobStatus.Failed) and (job.failure.map(_.key) must beSome(RoundConflictsHandler.VerifyKey)) and
        (job.failure.flatMap(_.reference) must beSome) and (job.failure.map(_.args) must beSome(Seq("1", "1", "2"))) and
        (st.cursor === first.last) and (st.done === 2L) and (withStatus(r, "dq") === first.toSet) and
        (events(r).map(_._2).sorted === first) and
        (votes(sqls"vote", r) === votesBefore.filterNot(v => first.contains(v._2))) and
        (roundState(r) === Stopped) and (RoundImageInvariants.violations(r) must beEmpty)
    }

    "fail a window whose disqualified files swapped status with another of its files (identity changed, count unchanged), undone [CodeRabbit Z1]" in {
      val f = new Fixture(conflicts = 3, others = 2, window = 5)
      val r = f.r
      // one window of five: files 1 and 2 (no conflict) and 1001-1003; inside it, 1001 put back and 1 marked dq
      f.handler.tamperAtWindow(1) = (round, _, session) => {
        sql"UPDATE round_image SET status = 'in' WHERE round_id = $round AND page_id = 1001".update()(session)
        sql"UPDATE round_image SET status = 'dq' WHERE round_id = $round AND page_id = 1".update()(session): Unit
      }
      val job = f.run(Action.Disqualify, f.otherIds.take(2) ++ f.conflictIds)
      (job.status === JobStatus.Failed) and (job.failure.map(_.key) must beSome(RoundConflictsHandler.VerifyKey)) and
        (job.failure.map(_.args) must beSome(Seq("1", "2", "5"))) and (withStatus(r, "dq") must beEmpty) and
        (RoundImageInvariants.violations(r) must beEmpty)
    }

    "fail a disqualify window that left a vote row of a file it disqualified, saying so, undone [final review Y4]" in {
      val f = new Fixture(conflicts = 2, window = 2)
      val r = f.r
      f.handler.tamperAtWindow(1) = (round, pages, session) =>
        sql"""INSERT INTO vote (page_id, jury_id, round_id, rate) VALUES (${pages.head}, ${f.jurors.head.getId}, $round, 0)"""
          .update()(session): Unit
      val job = f.run(Action.Disqualify, f.conflictIds)
      (job.status === JobStatus.Failed) and
        (job.failure.map(_.key) must beSome(RoundConflictsHandler.VerifyVotesKey)) and
        (job.failure.map(_.args) must beSome(Seq("1", "1", "2"))) and (withStatus(r, "dq") must beEmpty) and
        (RoundImageInvariants.violations(r) must beEmpty)
    }

    "fail a requalify window whose file stayed dq, one back in without its rows, or a deleted one whose rows changed, each undone [final review Y4]" in {

      /** The requalify's failure (key, arguments), whether its files are all still `dq`, and its invariants: read before
        * the next case empties the tables.
        */
      def requalifyWith(tamper: (Long, Seq[Long], DBSession) => Unit, deleted: Boolean = false)
          : (Option[(String, Seq[String])], Boolean, Boolean) = {
        SharedTestDb.truncateAll()
        val f = new Fixture(conflicts = 2, window = 2)
        if (deleted) {
          // the first file deleted on Commons while the round was open (its votes aside, `deleted`), then stopped: a
          // requalify keeps it `deleted`, its rows aside
          require(Round.setActiveGuarded(f.r, active = true))
          DB.localTx(implicit s => DeletedFiles.markDeleted(Seq(f.conflictIds.head)))
          require(Round.setActiveGuarded(f.r, active = false))
        }
        f.run(Action.Disqualify, f.conflictIds).status must_== JobStatus.Done
        f.handler.windows.set(0)
        f.handler.tamperAtWindow(1) = tamper
        val job = f.run(Action.Requalify, f.conflictIds, Some(RoundConflicts.RequalifyReason.MistakenMatch))
        (job.failure.map(e => (e.key, e.args)), withStatus(f.r, "dq") == f.conflictIds.toSet,
          RoundImageInvariants.violations(f.r).isEmpty)
      }
      val stillDq = requalifyWith((round, pages, session) =>
        sql"UPDATE round_image SET status = 'dq' WHERE round_id = $round AND page_id = ${pages.head}".update()(
          session): Unit)
      val rowsLost = requalifyWith((round, pages, session) =>
        sql"DELETE FROM vote WHERE round_id = $round AND page_id = ${pages.head} LIMIT 1".update()(session): Unit)
      val asideLost = requalifyWith(
        (round, pages, session) =>
          sql"DELETE FROM vote_aside WHERE round_id = $round AND page_id = ${pages.head} LIMIT 1".update()(
            session): Unit,
        deleted = true)
      // each undone: every file still `dq`, the invariants clean
      (stillDq === ((Some((RoundConflictsHandler.VerifyKey, Seq("1", "1", "2"))), true, true))) and
        (rowsLost === ((Some((RoundConflictsHandler.VerifyVotesKey, Seq("1", "1", "2"))), true, true))) and
        (asideLost === ((Some((RoundConflictsHandler.VerifyVotesKey, Seq("1", "1", "2"))), true, true)))
    }

    "fail a disqualify window whose vote row was deleted without arriving aside, undone [refix V3]" in {
      val f = new Fixture(conflicts = 2, window = 2)
      val r = f.r
      val before = votes(sqls"vote", r)
      // inside the window, after its writes: one of the rows it moved aside deleted (no `vote` row left, the file `dq`)
      f.handler.tamperAtWindow(1) = (round, pages, session) =>
        sql"DELETE FROM vote_aside WHERE round_id = $round AND page_id = ${pages.head} LIMIT 1".update()(session): Unit
      val job = f.run(Action.Disqualify, f.conflictIds)
      (job.status === JobStatus.Failed) and
        (job.failure.map(_.key) must beSome(RoundConflictsHandler.VerifyVotesKey)) and
        (job.failure.map(_.args) must beSome(Seq("1", "1", "2"))) and (withStatus(r, "dq") must beEmpty) and
        (votes(sqls"vote", r) === before) and (votes(sqls"vote_aside", r) must beEmpty) and
        (RoundImageInvariants.violations(r) must beEmpty)
    }

    "fail a requalify window that gave a file with no row at all another status than it decided, undone [refix V3]" in {
      val f = new Fixture(conflicts = 2, window = 2)
      val r = f.r
      f.run(Action.Disqualify, f.conflictIds).status must_== JobStatus.Done
      // the first file without any row (in `vote` or aside): a requalify gives it back `in`
      DB.autoCommit { implicit s =>
        sql"""DELETE FROM criteria_rate WHERE vote_id IN (SELECT id FROM vote_aside WHERE round_id = $r
              AND page_id = ${f.conflictIds.head})""".update()
        sql"DELETE FROM vote_aside WHERE round_id = $r AND page_id = ${f.conflictIds.head}".update()
      }
      f.handler.windows.set(0)
      f.handler.tamperAtWindow(1) = (round, pages, session) =>
        sql"UPDATE round_image SET status = 'deleted' WHERE round_id = $round AND page_id = ${pages.head}".update()(
          session): Unit
      val job = f.run(Action.Requalify, f.conflictIds, Some(RoundConflicts.RequalifyReason.MistakenMatch))
      (job.status === JobStatus.Failed) and (job.failure.map(_.key) must beSome(RoundConflictsHandler.VerifyKey)) and
        (job.failure.map(_.args) must beSome(Seq("1", "1", "2"))) and (withStatus(r, "dq") === f.conflictIds.toSet)
    }

    "fail a requalify window that left a juror the wrong one of two rows: the new unrated vote where the rated row aside wins, undone" in {
      val f = new Fixture(conflicts = 2, window = 2)
      val r = f.r
      f.run(Action.Disqualify, f.conflictIds).status must_== JobStatus.Done
      val page = f.conflictIds.head
      // a juror's row aside rated, and an unrated vote of that juror in `vote` again (written around the app): the
      // move's rule gives the rated row aside back and drops the new one
      val (asideId, _, juror, _) = votes(sqls"vote_aside", r).filter(_._2 == page).minBy(_._1)
      DB.autoCommit { implicit s =>
        sql"UPDATE vote_aside SET rate = 5 WHERE id = $asideId".update()
        sql"INSERT INTO vote (page_id, jury_id, round_id, rate) VALUES ($page, $juror, $r, 0)".update()
      }
      val newVote = votes(sqls"vote", r).filter(v => v._2 == page && v._3 == juror)
      f.handler.windows.set(0)
      // inside the window, after its writes: the winner swapped (the juror still has one row, an unrated one)
      f.handler.tamperAtWindow(1) = (round, _, session) => {
        sql"DELETE FROM vote WHERE id = $asideId".update()(session)
        sql"INSERT INTO vote (page_id, jury_id, round_id, rate) VALUES ($page, $juror, $round, 0)".update()(
          session): Unit
      }
      val job = f.run(Action.Requalify, f.conflictIds, Some(RoundConflicts.RequalifyReason.MistakenMatch))
      (job.status === JobStatus.Failed) and
        (job.failure.map(_.key) must beSome(RoundConflictsHandler.VerifyVotesKey)) and
        (job.failure.map(_.args) must beSome(Seq("1", "1", "2"))) and (withStatus(r, "dq") === f.conflictIds.toSet) and
        (votes(sqls"vote", r).filter(v => v._2 == page && v._3 == juror) === newVote) and
        (votes(sqls"vote_aside", r).filter(_._1 == asideId).map(_._4) === Set(5))
    }

    "requalify a dq file that already had vote rows (a broken round) by what the move leaves, not as a failure [final review Y4]" in {
      val f = new Fixture(conflicts = 2, window = 2)
      val r = f.r
      f.run(Action.Disqualify, f.conflictIds).status === JobStatus.Done
      // a vote row written around the app for a dq file, of a third juror
      val third = User.create(User("Juror 3", "juror3@example.com", None, Set("jury"), Some("h"), f.contest.id))
      DB.autoCommit(implicit s => sql"""INSERT INTO vote (page_id, jury_id, round_id, rate)
        VALUES (${f.conflictIds.head}, ${third.getId}, $r, 0)""".update())
      val job = f.run(Action.Requalify, f.conflictIds, Some(RoundConflicts.RequalifyReason.MistakenMatch))
      (job.status === JobStatus.Done) and (withStatus(r, "in") must contain(allOf(f.conflictIds: _*))) and
        (votes(sqls"vote", r).count(_._2 == f.conflictIds.head) === 3) and
        (RoundImageInvariants.violations(r) must beEmpty)
    }

    "disqualify in a window after a Start saved during the hold: a file deleted on Commons, moved aside by the Start, disqualified as deleted [final review Y5]" in {
      val f = new Fixture(conflicts = 4, window = 2)
      val r = f.r
      val late = f.conflictIds.last
      DB.localTx(implicit s => DeletedFiles.markDeleted(Seq(late)))
      f.handler.afterWindows(1) = () => Round.setActiveOutcome(r, active = true, by = Some(f.admin.getId)): Unit
      val job = f.run(Action.Disqualify, f.conflictIds)
      val event = RoundImageEventJdbc.ofFile(r, late).map(e => (e.action, e.priorStatus, e.newStatus))
      (job.status === JobStatus.Done) and (roundState(r) === Open) and (withStatus(r, "dq") === f.conflictIds.toSet) and
        (event === Seq(("disqualify", "deleted", Some("dq")))) and (RoundImageInvariants.violations(r) must beEmpty)
    }

    "end on Cancel after its last window, before verify: the round released, every file done, no end entry finished [final review Y5]" in {
      val f = new Fixture(conflicts = 4, window = 2)
      val r = f.r
      val jobId = new java.util.concurrent.atomic.AtomicLong()
      f.handler.afterWindows(2) = () => f.scheduler.cancel(jobId.get, by = Some(f.admin.getId)): Unit
      val queued = DB.localTx(implicit s =>
        f.scheduler.enqueue(RoundConflictsHandler.newJob(f.round, Action.Disqualify,
          f.conflictIds, None, RoundConflictsHandler.Source.Tab, f.admin.getId)))
        .toOption.get
      jobId.set(queued.id)
      f.scheduler.started(queued.id)
      val job = JobJdbc.findById(queued.id).get
      (job.status === JobStatus.Cancelled) and (RoundConflictsHandler.stateOf(
        job).phase === RoundConflictsHandler.Phase.Verify) and
        (withStatus(r, "dq") === f.conflictIds.toSet) and (roundState(r) === Stopped) and
        (changes(r).filter(_._1 == RoundChanges.Path.CoiDisqualifyEnd).map(c =>
          (c._2 \ "ended" \ "outcome").as[String]) ===
          Seq("cancelled")) and (RoundImageInvariants.violations(r) must beEmpty)
    }

    "resume a job handed back with its round frozen without freezing it again [final review Y5]" in {
      val f = new Fixture(conflicts = 4, window = 2)
      val r = f.r
      val queued = DB.localTx(implicit s =>
        f.scheduler.enqueue(RoundConflictsHandler.newJob(f.round, Action.Disqualify,
          f.conflictIds, None, RoundConflictsHandler.Source.Tab, f.admin.getId)))
        .toOption.get
      // as a run whose "pause" froze the round and committed, then was handed back to the queue with its phase still
      // "pause" (its state written before the freeze's commit was known): "pause" runs a second time with the freeze held
      // (refix V5: the guard in "pause" itself, not a state faked at "apply")
      val startEntries = changes(r).count(_._1 == RoundChanges.Path.CoiDisqualify)
      DB.localTx { implicit s =>
        Round.lock(Seq(r)); Round.freeze(Seq(r))
        sql"""UPDATE job SET state = ${s"""{"phase": "pause", "frozen": [$r], "started": true}"""} WHERE id = ${queued.id}""".update()
      }
      f.scheduler.started(queued.id)
      val job = JobJdbc.findById(queued.id).get
      // the freeze taken once (each window saw a count of 1), no second start entry, the round released once at the end
      (job.status === JobStatus.Done) and (f.handler.during.toSeq.map(_._2).distinct === Seq(1)) and
        (changes(r).count(_._1 == RoundChanges.Path.CoiDisqualify) === startEntries) and
        (roundState(r) === Stopped) and (withStatus(r, "dq") === f.conflictIds.toSet)
    }

    "fail at pause for a round being set up, a job of another kind holding its key and an unknown action, nothing written [final review Y5]" in {
      val f = new Fixture(conflicts = 2, window = 2)
      val r = f.r
      def runCrafted(job: NewJob): Job = {
        val queued = DB.localTx(implicit s => f.scheduler.enqueue(job)).toOption.get
        f.scheduler.started(queued.id)
        JobJdbc.findById(queued.id).get
      }
      val base =
        RoundConflictsHandler.newJob(f.round, Action.Disqualify, f.conflictIds, None, RoundConflictsHandler.Source.Tab,
          f.admin.getId)
      val unknown = runCrafted(base.copy(params = base.params ++ Json.obj("action" -> "explode")))
      // a distribution holds the round's key; a crafted job under another key meets it
      DB.autoCommit(implicit s =>
        JobJdbc.insert(
          NewJob(RoundDistributionHandler.Kind, f.contest.id,
            Some(RoundDistributionHandler.SubjectType), Some(r), Some(RoundDistributionHandler.dedupeKey(r))),
          owner = None))
      val busy = runCrafted(base.copy(dedupeKey = Some(s"crafted:$r")))
      DB.autoCommit(implicit s =>
        sql"DELETE FROM job WHERE kind = ${RoundDistributionHandler.Kind} AND status = 'queued'".update())
      DB.autoCommit(implicit s => sql"UPDATE round SET distributing = 1 WHERE id = $r".update())
      val setup = runCrafted(base)
      (Seq(unknown, busy, setup).map(_.failure.map(_.key)) === Seq(Some(RoundConflictsHandler.ActionKey),
        Some(RoundConflictsHandler.BusyKey), Some(RoundConflictsHandler.SetupKey))) and
        (withStatus(r, "dq") must beEmpty) and (events(r) must beEmpty)
    }

    "finish a Retry after a failure in its verify, every window checked when it ran [review X1]" in {
      val f = new Fixture(conflicts = 1200)
      val r = f.r
      f.handler.crashAtPhase = Some(RoundConflictsHandler.Phase.Verify)
      val failed = f.run(Action.Disqualify, f.conflictIds)
      val atFailure =
        (failed.status, RoundConflictsHandler.stateOf(failed).phase, withStatus(r, "dq").size, roundState(r))
      val retried = f.scheduler.retry(failed.id, by = Some(f.admin.getId))
      val done = JobJdbc.findById(failed.id).get
      (atFailure === ((JobStatus.Failed, RoundConflictsHandler.Phase.Verify, 1200,
        Stopped))) and (retried must beRight) and
        (done.status === JobStatus.Done) and (RoundConflictsHandler.stateOf(done).done === 1200L) and
        // the windows ran once each, before the failure: the Retry wrote nothing more
        (f.handler.windows.get === 3) and (events(r).size === 1200) and
        ((changes(r).last._2 \ "ended" \ "outcome").as[String] === "finished") and
        (RoundImageInvariants.violations(r) must beEmpty)
    }

    "refuse a Retry bound to fail, nothing written: a change of it half applied [review X2; the round started meanwhile is taken since part 3]" in {
      val f = new Fixture(conflicts = 6, window = 2)
      val r = f.r
      f.handler.crashAtWindow = Some(2)
      val failed = f.run(Action.Disqualify, f.conflictIds)
      val entries2 = changes(r).size
      DB.autoCommit(implicit s =>
        sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, status, params, state)
        VALUES (${RoundMembershipHandler.Kind}, ${f.contest.getId}, 'round', $r, 'failed',
          ${s"""{"roundId": $r, "previewJobId": 0, "action": "source_edit", "voted": "keep", "reason": "Why"}"""},
          '{"phase": "remove", "committed": true}')""".update())
      val half = f.scheduler.retry(failed.id, by = Some(f.admin.getId))
      (half.left.map(_.messageKey) must beLeft(RoundMembershipHandler.HalfAppliedKey)) and
        (changes(r).size === entries2) and (roundState(r) === Stopped) and
        (JobJdbc.findById(failed.id).get.status === JobStatus.Failed)
    }

    "count the files found disqualified already, and skip a file of another round" in {
      val f = new Fixture(conflicts = 6, window = 4)
      val r = f.r
      f.run(Action.Disqualify, f.conflictIds.take(2)).status === JobStatus.Done
      val job = f.run(Action.Disqualify, f.conflictIds :+ 99999L)
      val st = RoundConflictsHandler.stateOf(job)
      (job.status === JobStatus.Done) and (st.done === 4L) and (st.already === 2L) and (st.skipped === 1L) and
        (withStatus(r, "dq") === f.conflictIds.toSet) and (events(r).size === 6) and
        (RoundImageInvariants.violations(r) must beEmpty)
    }

    "fail at pause, the round as it was and nothing written, when another round's distribution holds it frozen" in {
      val f = new Fixture(conflicts = 6, window = 2)
      val r = f.r
      DB.autoCommit(implicit s => sql"UPDATE round SET freeze_count = 1, active_before_freeze = 0 WHERE id = $r".update())
      val job = f.run(Action.Disqualify, f.conflictIds)
      (job.status === JobStatus.Failed) and (job.failure.map(_.key) must beSome(RoundConflictsHandler.FrozenKey)) and
        (roundState(r) === ((false, 1, Some(false)))) and (withStatus(r, "dq") must beEmpty) and
        (events(r) must beEmpty) and (changes(r).map(_._1).filter(_.startsWith("coi")) must beEmpty) and
        (f.handler.windows.get === 0) and (RoundImageInvariants.violations(r) must beEmpty)
    }

    "disqualify an open round's conflicts, held open meanwhile: paused for its jurors, a vote round_paused and nothing written; open again after, a vote on a disqualified file finding no vote of theirs [part 3]" in {
      val f = new Fixture(conflicts = 6, window = 2)
      val r = f.r
      require(Round.setActiveGuarded(r, active = true))
      val before = votes(sqls"vote", r)
      val juror = User.findInContest(f.jurors(1).getId, f.contest.getId).get
      val other = f.otherIds.head
      // after the first window: the round as its jurors meet it (the paused page's rule, a vote's gate)
      val seen = mutable.Buffer.empty[(Boolean, Boolean, Either[Round.VoteGate, Int])]
      f.handler.afterWindows(1) = () =>
        seen += ((Round.isPaused(r), new services.GalleryService().pausedFor(juror, f.round),
          VoteJdbc.rateIfOpen(other, juror.getId, r, 1, PageRates)))
      val job = f.run(Action.Disqualify, f.conflictIds)
      val otherAfter = votes(sqls"vote", r).filter(_._2 == other)
      // after: a vote on a disqualified file finds no row (the controller's 404 not_found), one on another file is taken
      val onDisqualified = VoteJdbc.rateIfOpen(f.conflictIds.head, juror.getId, r, 1, PageRates)
      val onOther = VoteJdbc.rateIfOpen(other, juror.getId, r, 1, PageRates)
      (job.status === JobStatus.Done) and (f.handler.windows.get === 3) and
        // held by the job in every window: frozen, inactive; open after, as it was
        (f.handler.during.toSeq === Seq.fill(3)((false, 1))) and (roundState(r) === Open) and
        (seen.toSeq === Seq((true, true, Left(Round.VoteGate.Paused)))) and
        // the vote refused while paused wrote nothing
        (otherAfter === before.filter(_._2 == other)) and
        (withStatus(r, "dq") === f.conflictIds.toSet) and
        (votes(sqls"vote_aside", r) === before.filter(_._2 > 1000)) and
        (onDisqualified must beRight(0)) and (onOther must beRight(1)) and
        (changes(r).map(_._1).filter(_.startsWith("coi")) === Seq(RoundChanges.Path.CoiDisqualify,
          RoundChanges.Path.CoiDisqualifyEnd)) and
        (RoundImageInvariants.violations(r) must beEmpty)
    }

    "requalify on an open round, held open meanwhile: the votes back exactly, the tasks open to their jurors again, the round open after [part 3]" in {
      val f = new Fixture(conflicts = 6, window = 2)
      val r = f.r
      val before = votes(sqls"vote", r)
      val rates = criteriaRates(r)
      f.run(Action.Disqualify, f.conflictIds).status === JobStatus.Done
      require(Round.setActiveGuarded(r, active = true))
      f.handler.windows.set(0)
      f.handler.during.clear()
      val paused = mutable.Buffer.empty[Boolean]
      f.handler.afterWindows(1) = () => paused += Round.isPaused(r)
      val job = f.run(Action.Requalify, f.conflictIds, Some(RoundConflicts.RequalifyReason.MistakenMatch))
      val after = votes(sqls"vote", r)
      // the second juror's task of a requalified file (rate 0): open to them again
      val task = before.find(v => v._2 == f.conflictIds.head && v._3 == f.jurors(1).getId).get
      val vote = VoteJdbc.rateIfOpen(task._2, task._3, r, 1, PageRates)
      (job.status === JobStatus.Done) and (f.handler.during.toSeq === Seq.fill(3)((false, 1))) and
        (paused.toSeq === Seq(true)) and (roundState(r) === Open) and
        (after === before) and (votes(sqls"vote_aside", r) must beEmpty) and (criteriaRates(r) === rates) and
        (withStatus(r, "dq") must beEmpty) and (task._4 === 0) and (vote must beRight(1)) and
        (RoundImageInvariants.violations(r) must beEmpty)
    }

    "end stopped when a Stop is saved while it holds an open round [part 3, Review Focus 1]" in {
      val f = new Fixture(conflicts = 6, window = 2)
      val r = f.r
      require(Round.setActiveGuarded(r, active = true))
      val stopped = new java.util.concurrent.atomic.AtomicReference[Round.StartStop]()
      f.handler.afterWindows(1) = () => stopped.set(Round.setActiveOutcome(r, active = false, by = Some(f.admin.getId)))
      val job = f.run(Action.Disqualify, f.conflictIds)
      (job.status === JobStatus.Done) and (stopped.get === Round.StartStop.SavedForJob) and
        (f.handler.during.toSeq === Seq.fill(3)((false, 1))) and (roundState(r) === Stopped) and
        (withStatus(r, "dq") === f.conflictIds.toSet) and (RoundImageInvariants.violations(r) must beEmpty)
    }

    "keep a file deleted on Commons since its disqualify deleted, its votes aside, when requalified on an open round, whatever its status before [part 3, question 7]" in {
      val f = new Fixture(conflicts = 4, window = 2)
      val r = f.r
      val Seq(c1, c2, _, _) = f.conflictIds
      val before = votes(sqls"vote", r)
      f.run(Action.Disqualify, f.conflictIds).status === JobStatus.Done
      // c1 disqualified as `in`, deleted on Commons while disqualified; the round opened
      DB.localTx(implicit s => DeletedFiles.markDeleted(Seq(c1)))
      require(Round.setActiveGuarded(r, active = true))
      val job = f.run(Action.Requalify, Seq(c1, c2), Some(RoundConflicts.RequalifyReason.MistakenMatch))
      (job.status === JobStatus.Done) and (roundState(r) === Open) and
        (statuses(r).get(c1) === Some("deleted")) and (statuses(r).get(c2) === Some("in")) and
        (votes(sqls"vote_aside", r).filter(_._2 == c1) === before.filter(_._2 == c1)) and
        (votes(sqls"vote", r).filter(_._2 == c2) === before.filter(_._2 == c2)) and
        (RoundImageInvariants.violations(r) must beEmpty)
    }

    "reopen an open round after a failed window: its jurors vote on the files not done; Retry pauses it again and finishes [part 3, Review Focus 3]" in {
      val f = new Fixture(conflicts = 6, window = 2)
      val r = f.r
      require(Round.setActiveGuarded(r, active = true))
      val before = votes(sqls"vote", r)
      f.handler.crashAtWindow = Some(2)
      val failed = f.run(Action.Disqualify, f.conflictIds)
      val atFailure = (failed.status, roundState(r), withStatus(r, "dq"))
      // released, open: the second juror votes on a file of the third window
      val voted = f.conflictIds(5)
      val vote = VoteJdbc.rateIfOpen(voted, f.jurors(1).getId, r, 1, PageRates)
      f.handler.during.clear()
      val retried = f.scheduler.retry(failed.id, by = Some(f.admin.getId))
      val done = JobJdbc.findById(failed.id).get
      val votedRow = before.find(v => v._2 == voted && v._3 == f.jurors(1).getId).get
      (atFailure === ((JobStatus.Failed, Open, f.conflictIds.take(2).toSet))) and (vote must beRight(1)) and
        (retried must beRight) and (done.status === JobStatus.Done) and
        // held again by the Retry's windows, open after
        (f.handler.during.toSeq.distinct === Seq((false, 1))) and (roundState(r) === Open) and
        (withStatus(r, "dq") === f.conflictIds.toSet) and
        (votes(sqls"vote_aside", r) === (before.filter(_._2 > 1000) - votedRow + votedRow.copy(_4 = 1))) and
        (RoundImageInvariants.violations(r) must beEmpty)
    }

    "finish the job of an admin who judges the round, asked on the stopped round, when a Start is saved while it holds it: the round open after (F11; the refusal is not asked of a round the job holds) [part 3 fix round, H3]" in {
      val f = new Fixture(conflicts = 6, window = 2)
      val r = f.r
      f.round.addUsers(Seq(RoundUser(r, f.admin.getId, "jury", active = true)))
      val started = new java.util.concurrent.atomic.AtomicReference[Round.StartStop]()
      f.handler.afterWindows(1) = () => started.set(Round.setActiveOutcome(r, active = true, by = Some(f.admin.getId)))
      val job = f.run(Action.Disqualify, f.conflictIds)
      (job.failure.map(_.key) must beNone) and (job.status === JobStatus.Done) and
        (started.get === Round.StartStop.SavedForJob) and (f.handler.windows.get === 3) and
        (roundState(r) === Open) and (withStatus(r, "dq") === f.conflictIds.toSet) and
        (RoundImageInvariants.violations(r) must beEmpty)
    }

    "take the job of an admin who judges the open round as any admin's, the round open after, its job theirs to manage; Retry a job an earlier version failed with job.error.coi.own.votes (the maintainer, 2026-12-10; was refused, part 3, question 4 (5))" in {
      val f = new Fixture(conflicts = 4, window = 2)
      val r = f.r
      f.round.addUsers(Seq(RoundUser(r, f.admin.getId, "jury", active = true)))
      require(Round.setActiveGuarded(r, active = true))
      val job = f.run(Action.Disqualify, f.conflictIds)
      val admin = User.findInContest(f.admin.getId, f.contest.getId).get
      val atDone = (job.status, job.failure.map(_.key), roundState(r), withStatus(r, "dq"))
      // a stored row of an earlier version: refused at its pause, nothing written, the round open; its Retry now done
      val stored = DB.localTx(implicit s =>
        f.scheduler.enqueue(RoundConflictsHandler.newJob(f.round, Action.Requalify,
          f.conflictIds, Some(RoundConflicts.RequalifyReason.MistakenMatch), RoundConflictsHandler.Source.Tab,
          f.admin.getId)))
        .toOption.get
      DB.autoCommit(implicit s => sql"""UPDATE job SET status = ${JobStatus.Failed},
        error = ${JobError(RoundConflictsHandler.OwnVotesKey, Seq(r.toString)).encode} WHERE id = ${stored.id}""".update())
      val retried = f.scheduler.retry(stored.id, by = Some(f.admin.getId))
      (atDone === ((JobStatus.Done, None, Open, f.conflictIds.toSet))) and
        (f.handler.mayManage(job, admin) must beTrue) and
        (retried must beRight) and (JobJdbc.findById(stored.id).get.status === JobStatus.Done) and
        (withStatus(r, "dq") must beEmpty) and (roundState(r) === Open) and
        (RoundImageInvariants.violations(r) must beEmpty)
    }

    "refuse a job whose round is of another contest than its own, nothing written" in {
      val f = new Fixture(conflicts = 6, window = 2)
      val r = f.r
      val other = createContests(20).head
      val queued = DB.localTx(implicit s =>
        f.scheduler.enqueue(RoundConflictsHandler.newJob(f.round, Action.Disqualify,
          f.conflictIds, None, RoundConflictsHandler.Source.Tab, f.admin.getId).copy(contestId = other.id)))
        .toOption.get
      f.scheduler.started(queued.id)
      val job = JobJdbc.findById(queued.id).get
      (job.status === JobStatus.Failed) and (job.failure.map(_.key) must beSome(RoundConflictsHandler.MissingKey)) and
        (roundState(r) === Stopped) and (withStatus(r, "dq") must beEmpty) and (events(r) must beEmpty) and
        (changes(r).map(_._1).filter(_.startsWith("coi")) must beEmpty)
    }

    "fail a requalify with an unknown reason code by its key, nothing written" in {
      val f = new Fixture(conflicts = 6, window = 2)
      val r = f.r
      f.run(Action.Disqualify, f.conflictIds).status === JobStatus.Done
      val eventsBefore = events(r)
      val job = f.run(Action.Requalify, f.conflictIds, Some("because"))
      (job.status === JobStatus.Failed) and (job.failure.map(_.key) must beSome(RoundConflictsHandler.ReasonKey)) and
        (roundState(r) === Stopped) and (withStatus(r, "dq") === f.conflictIds.toSet) and
        (events(r) === eventsBefore) and
        (changes(r).map(_._1).filter(_.startsWith("coi_requalify")) must beEmpty) and
        (RoundImageInvariants.violations(r) must beEmpty)
    }

    "take its window size from the config, at least 1 and at most RoundImageJdbc.Chunk [review X4]" in {
      def size(v: Int) = new RoundConflictsHandler(Configuration("jobs.roundConflicts.chunkFiles" -> v)).chunkFiles
      (size(0) === 1) and (size(-5) === 1) and (size(500) === 500) and (size(5000) === RoundImageJdbc.Chunk) and
        (new RoundConflictsHandler(Configuration.empty).chunkFiles ===
          RoundConflictsHandler.DefaultChunkFiles)
    }

    "requalify after a crash in a window and a Retry: votes and criteria rates back exactly, one event per file; its counters [review X9]" in {
      val f = new Fixture(conflicts = 6, window = 2)
      val r = f.r
      val votesBefore = votes(sqls"vote", r)
      val ratesBefore = criteriaRates(r)
      f.run(Action.Disqualify, f.conflictIds.take(5)).status === JobStatus.Done
      f.handler.windows.set(0)
      f.handler.crashAtWindow = Some(2)
      // the five disqualified, the sixth found not disqualified, a page of no round
      val failed = f.run(Action.Requalify, f.conflictIds :+ 99999L, Some(RoundConflicts.RequalifyReason.MistakenMatch))
      val retried = f.scheduler.retry(failed.id, by = Some(f.admin.getId))
      val done = JobJdbc.findById(failed.id).get
      val st = RoundConflictsHandler.stateOf(done)
      (failed.status === JobStatus.Failed) and (retried must beRight) and (done.status === JobStatus.Done) and
        (votes(sqls"vote", r) === votesBefore) and (votes(sqls"vote_aside", r) must beEmpty) and
        (criteriaRates(r) === ratesBefore) and
        (events(r).filter(_._1 == "requalify").map(_._2).sorted === f.conflictIds.take(5)) and
        (st.done === 5L) and (st.already === 1L) and (st.skipped === 1L) and
        (RoundImageInvariants.violations(r) must beEmpty)
    }

    "end a queued job's Cancel with nothing to release and no entry; a failed job's with one cancelled entry and no second release [review X9]" in {
      val f = new Fixture(conflicts = 4, window = 2)
      val r = f.r
      val queued = DB.localTx(implicit s =>
        f.scheduler.enqueue(RoundConflictsHandler.newJob(f.round, Action.Disqualify,
          f.conflictIds, None, RoundConflictsHandler.Source.Tab, f.admin.getId)))
        .toOption.get
      val entries = changes(r).size
      f.scheduler.cancel(queued.id, by = Some(f.admin.getId))
      val queuedEnd = (JobJdbc.findById(queued.id).get.status, changes(r).size, roundState(r))
      f.handler.crashAtWindow = Some(2)
      val failed = f.run(Action.Disqualify, f.conflictIds)
      val atFailure = roundState(r)
      // another round's distribution freezes it meanwhile: the Cancel releases nothing of its
      DB.autoCommit(implicit s => sql"UPDATE round SET freeze_count = 1, active_before_freeze = 0 WHERE id = $r".update())
      f.scheduler.cancel(failed.id, by = Some(f.admin.getId))
      val ends =
        changes(r).filter(_._1 == RoundChanges.Path.CoiDisqualifyEnd).map(c => (c._2 \ "ended" \ "outcome").as[String])
      (queuedEnd === ((JobStatus.Cancelled, entries, Stopped))) and (atFailure === Stopped) and
        (JobJdbc.findById(failed.id).get.status === JobStatus.Cancelled) and (ends === Seq("failed", "cancelled")) and
        (roundState(r) === ((false, 1, Some(false)))) and
        (f.handler.cancelledNote(JobJdbc.findById(failed.id).get) must beSome(
          JobError(RoundConflictsHandler.CancelledDisqualifyKey,
            Seq("2", "4"))))
    }

    "refuse a job whose params.roundId is not its subject, nothing written [review X9]" in {
      val f = new Fixture(conflicts = 2, window = 2)
      val r = f.r
      val other = f.rounds.createNewRound(Round(None, 2, Some("R2"), f.contest.getId, distribution = 0, active = false),
        f.jurors.map(_.getId)).getId
      val queued = DB.localTx(implicit s =>
        f.scheduler.enqueue(RoundConflictsHandler.newJob(f.round, Action.Disqualify,
          f.conflictIds, None, RoundConflictsHandler.Source.Tab, f.admin.getId).copy(subjectId = Some(other),
          dedupeKey = Some(RoundDistributionHandler.dedupeKey(other)))))
        .toOption.get
      f.scheduler.started(queued.id)
      val job = JobJdbc.findById(queued.id).get
      (job.status === JobStatus.Failed) and (job.failure.map(_.key) must beSome(RoundConflictsHandler.MissingKey)) and
        (withStatus(r, "dq") must beEmpty) and (withStatus(other, "dq") must beEmpty) and
        (roundState(r) === Stopped) and
        (events(r) must beEmpty)
    }

    "fail a job whose state does not read at once, touching nothing: a round it held stays frozen, left frozen for root; no Retry [review X3]" in {
      val f = new Fixture(conflicts = 2, window = 2)
      val r = f.r
      val queued = DB.localTx(implicit s =>
        f.scheduler.enqueue(RoundConflictsHandler.newJob(f.round, Action.Disqualify,
          f.conflictIds, None, RoundConflictsHandler.Source.Tab, f.admin.getId)))
        .toOption.get
      // as a job that froze the round and whose state a later or damaged build wrote
      DB.localTx { implicit s =>
        Round.lock(Seq(r)); Round.freeze(Seq(r))
        sql"""UPDATE job SET state = '{"phase": "apply", "frozen": "not a list", "done": "x"}' WHERE id = ${queued.id}""".update()
      }
      f.scheduler.started(queued.id)
      val job = JobJdbc.findById(queued.id).get
      val retry = f.scheduler.retry(queued.id, by = Some(f.admin.getId))
      (job.status === JobStatus.Failed) and (job.failure.map(_.key) must beSome(RoundConflictsHandler.StateKey)) and
        (roundState(r) === ((false, 1, Some(false)))) and (RoundFreezes.leftFrozen(Seq(f.round)) must not(beEmpty)) and
        (withStatus(r, "dq") must beEmpty) and (changes(r).map(_._1).filter(_.startsWith("coi")) must beEmpty) and
        (retry.left.map(_.messageKey) must beLeft(RoundConflictsHandler.StateKey))
    }

    /** File 5001 new in the contest's files, 5002 a stored file outside them (a pasted list's), not in the round. */
    def newFiles(f: Fixture): Unit = {
      val imgs =
        Seq(5001L, 5002L).map(i => Image(i, s"File:Image$i.jpg", Some(s"url$i"), None, 640, 480, Some(s"12-345-$i")))
      imageDao.batchInsert(imgs)
      CategoryLinkJdbc.addToCategory(contestDao.findById(f.contest.getId).get.categoryId.get, imgs.take(1))
    }

    /** A job as an older build stored it when the round form's tick was saved with "Distribute new files" and a pasted
      * list (`params.then`, the combined save removed on 2026-12-09, D1 of
      * docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md).
      */
    def withThen(job: NewJob): NewJob = job.copy(params = job.params ++ Json.obj("then" -> Json.obj("newFiles" -> true,
      "titles" -> Seq("File:Image5002.jpg"), "topUpWaiting" -> false, "extrasToContest" -> false)))

    def followUps(r: Long, after: Long): Seq[Job] = DB.readOnly(implicit s =>
      sql"""SELECT id FROM job WHERE kind = ${RoundDistributionHandler.Kind} AND subject_id = $r AND id > $after
            ORDER BY id""".map(_.long(1)).list()).flatMap(JobJdbc.findById(_))

    def perPage(r: Long): Map[Long, Int] = votes(sqls"vote", r).groupBy(_._2).map { case (p, v) => p -> v.size }

    /** The end entry's words about the new files asked with a job of an older build: not distributed, and why (the tool
      * gives out no files after a conflicts job since 2026-12-09: "Give out the files" does), naming the round.
      */
    def saysNotGiven(entry: JsObject, round: Long) =
      ((entry \ "ended" \ "newFiles").asOpt[String] must beSome("not_distributed")) and
        ((entry \ "ended" \ "newFilesReason").asOpt[String] must beSome(RoundConflictsHandler.ThenNotGivenKey)) and
        ((entry \ "ended" \ "newFilesArgs").asOpt[Seq[String]] must beSome(Seq(round.toString)))

    def ends(r: Long): Seq[JsObject] = changes(r).filter(_._1 == RoundChanges.Path.CoiDisqualifyEnd).map(_._2)

    "finish a job an older build stored queued with the round form's distribution asked (params.then, its state {}) as a plain conflicts job: no distribution queued, its end entry saying those files were not given out and why [D1, 2026-12-09; fix round G2]" in {
      val f = new Fixture(conflicts = 4, window = 2)
      val r = f.r
      newFiles(f)
      val queued = DB.localTx(implicit s =>
        f.scheduler.enqueue(withThen(RoundConflictsHandler.newJob(f.round,
          Action.Disqualify, f.conflictIds, None, RoundConflictsHandler.Source.Form, f.admin.getId))))
        .toOption.get
      // as the older build queued it: no state yet
      DB.autoCommit(implicit s => sql"UPDATE job SET state = '{}' WHERE id = ${queued.id}".update())
      f.scheduler.started(queued.id)
      val job = JobJdbc.findById(queued.id).get
      val end = ends(r).last
      (job.status === JobStatus.Done) and (followUps(r, job.id) must beEmpty) and
        (perPage(r).get(5001L) must beNone) and
        (changes(r).count(_._1 == RoundChanges.Path.NewFiles) === 0) and
        ((end \ "ended" \ "outcome").as[String] === "finished") and saysNotGiven(end, f.round.number) and
        (withStatus(r, "dq") === f.conflictIds.toSet) and (roundState(r) === Stopped) and
        (RoundImageInvariants.violations(r) must beEmpty)
    }

    "read and finish on Retry a job an older build stored failed between its two verify steps (verified, params.then) as a plain conflicts job, its failed and finished end entries saying those files were not given out; cancelled before it started, no note [D1, 2026-12-09; fix round G2]" in {
      val f = new Fixture(conflicts = 4, window = 2)
      val r = f.r
      newFiles(f)
      f.handler.crashAtPhase = Some(RoundConflictsHandler.Phase.Verify)
      val queued = DB.localTx(implicit s =>
        f.scheduler.enqueue(withThen(RoundConflictsHandler.newJob(f.round,
          Action.Disqualify, f.conflictIds, None, RoundConflictsHandler.Source.Form, f.admin.getId))))
        .toOption.get
      f.scheduler.started(queued.id)
      // the state as the older build's first verify step left it (failed after it: the base's own shape)
      DB.autoCommit(implicit s =>
        sql"""UPDATE job SET state = JSON_SET(state, '$$.verified', true) WHERE id = ${queued.id}""".update())
      val failed = JobJdbc.findById(queued.id).get
      val read = RoundConflictsHandler.readState(failed)
      val failedEnd = ends(r).last
      val retried = f.scheduler.retry(failed.id, by = Some(f.admin.getId))
      val done = JobJdbc.findById(failed.id).get
      // queued by an older build with the ask and cancelled before its first step: nothing to say, no end entry
      val other = DB.localTx(implicit s =>
        f.scheduler.enqueue(withThen(RoundConflictsHandler.newJob(f.round,
          Action.Requalify, f.conflictIds, Some(RoundConflicts.RequalifyReason.MistakenMatch),
          RoundConflictsHandler.Source.Tab,
          f.admin.getId))))
        .toOption.get
      val cancelled = f.scheduler.cancel(other.id, by = Some(f.admin.getId)).get
      (failed.status === JobStatus.Failed) and (read.map(_.phase) must beSome(RoundConflictsHandler.Phase.Verify)) and
        ((failedEnd \ "ended" \ "outcome").as[String] === "failed") and saysNotGiven(failedEnd, f.round.number) and
        (retried must beRight) and (done.status === JobStatus.Done) and (followUps(r, done.id) must beEmpty) and
        (perPage(r).get(5001L) must beNone) and (RoundConflictsHandler.readState(done).map(_.done) must beSome(4L)) and
        saysNotGiven(ends(r).last, f.round.number) and
        (cancelled.status === JobStatus.Cancelled) and (f.handler.cancelledNote(cancelled) must beNone) and
        (changes(r).count(_._1 == RoundChanges.Path.CoiRequalifyEnd) === 0) and
        (roundState(r) === Stopped) and (RoundImageInvariants.violations(r) must beEmpty)
    }

    "end a job an older build stored with the round form's distribution asked, cancelled after its first window, with its cancelled entry saying those files were not given out; a plain job's entries say nothing of new files [D1, 2026-12-09; fix round G2]" in {
      val f = new Fixture(conflicts = 4, window = 2)
      val r = f.r
      newFiles(f)
      val jobId = new java.util.concurrent.atomic.AtomicLong()
      f.handler.afterWindows(1) = () => f.scheduler.cancel(jobId.get, by = Some(f.admin.getId)): Unit
      val queued = DB.localTx(implicit s =>
        f.scheduler.enqueue(withThen(RoundConflictsHandler.newJob(f.round,
          Action.Disqualify, f.conflictIds, None, RoundConflictsHandler.Source.Form, f.admin.getId))))
        .toOption.get
      jobId.set(queued.id)
      f.scheduler.started(queued.id)
      val job = JobJdbc.findById(queued.id).get
      val cancelledEnd = ends(r).last
      // a plain job (this build's) on the rest: no word of new files
      val plain = f.run(Action.Disqualify, f.conflictIds)
      (job.status === JobStatus.Cancelled) and ((cancelledEnd \ "ended" \ "outcome").as[String] === "cancelled") and
        saysNotGiven(cancelledEnd, f.round.number) and (followUps(r, job.id) must beEmpty) and
        (plain.status === JobStatus.Done) and ((ends(r).last \ "ended" \ "newFiles").toOption must beNone) and
        (roundState(r) === Stopped) and (RoundImageInvariants.violations(r) must beEmpty)
    }

    "render the end entry an older build wrote for such a job, the files asked for not distributed with why, as before [D1, 2026-12-09]" in {
      val f = new Fixture(conflicts = 2, window = 2)
      val r = f.r
      // the end entry of a job whose follow-up was refused at its end, as the older build wrote it
      DB.localTx(implicit s =>
        RoundChanges.event(f.round, Some(f.admin.getId), RoundChanges.Path.CoiDisqualifyEnd,
          RoundChanges.job(1L) ++ RoundChanges.ended(RoundChanges.Outcome.Finished,
            Json.obj("done" -> 2, "already" -> 0,
              "skipped" -> 0, "newFiles" -> "not_distributed", "newFilesReason" -> "job.error.coi.then.jury",
              "newFilesArgs" -> Seq("1")))))
      val entry = DB.readOnly(implicit s => ContestChangeJdbc.findByRound(f.contest.getId, r, 50)).find(c =>
        (c.detail \ "path").asOpt[String].contains(RoundChanges.Path.CoiDisqualifyEnd))
      implicit val messages: play.api.i18n.Messages = play.api.test.Helpers.stubMessagesApi(Map("en" -> Map(
        "job.error.coi.then.jury" -> "round {0}''s jurors can''t take the files",
        "round.change.coi.newfiles.not_distributed" -> "not distributed")))
        .preferred(Seq(play.api.i18n.Lang("en")))
      // and the keys stay listed for the messages files' check (MessagesCompletenessSpec reads RoundChangeText.Keys)
      (entry.toSeq.flatMap(views.RoundChangeText.items(_)).filter(_.field == "coiNewFiles").map(_.to) ===
        Seq("not distributed: round 1's jurors can't take the files")) and
        (views.RoundChangeText.Keys must containAllOf(Seq("round.change.coi.newfiles.queued",
          "round.change.coi.newfiles.not_distributed", "job.error.coi.then.failed", "job.error.coi.then.jury",
          "job.error.coi.then.topup", "job.error.coi.then.previous")))
    }

    "hold its round as a pausing kind: the round's key, the hold's words, priority" in {
      val f = new Fixture(conflicts = 2, window = 2)
      val job = DB.localTx(implicit s =>
        f.scheduler.enqueue(RoundConflictsHandler.newJob(f.round, Action.Requalify,
          f.conflictIds, Some(RoundConflicts.RequalifyReason.MistakenMatch), RoundConflictsHandler.Source.Form,
          f.admin.getId)))
        .toOption.get
      (RoundRebalanceHandler.PausingKinds must contain(RoundConflictsHandler.Kind)) and
        (job.dedupeKey must beSome(RoundDistributionHandler.dedupeKey(f.r))) and (f.handler.priority must beTrue) and
        (RoundJobHold.whatKey(job) === RoundJobHold.CoiRequalifyKey) and
        (RoundJobHold.whatKey(job.copy(params = job.params ++ Json.obj("action" -> Action.Disqualify))) ===
          RoundJobHold.CoiDisqualifyKey) and
        ((job.params \ "pages" \ "count").as[Long] === 2L) and ((job.params \ "asked").as[Long] === 2L) and
        ((job.params \ "source").as[String] === "form")
    }
  }

  "RoundConflictsService.queueIn [part 1, task 3]" should {

    def queue(f: Fixture, action: String, selection: RoundConflictsService.Selection, reason: Option[String] = None) =
      DB.localTx(implicit s =>
        new RoundConflictsService(f.scheduler).queueIn(f.admin, f.round, action, selection, reason,
          RoundConflictsHandler.Source.Tab))

    "fix the files of each selection under the round's lock: every conflict, a person's, the pages ticked that are conflicts" in {
      val f = new Fixture(conflicts = 4, window = 2)
      // file 1003 and 1004 by another member of the contest (a juror's account)
      val other = User.create(User("Staff", "staff@example.com", None, Set("staff"), Some("h"), f.contest.id,
        wikiAccount = Some("Staffer")))
      DB.autoCommit(implicit s => sql"UPDATE images SET author = 'Staffer' WHERE page_id IN (1003, 1004)".update())
      def pages(e: Either[JobError, Job]) = e.map(RoundConflictsHandler.pagesParam(_).ids)
      val all = queue(f, Action.Disqualify, RoundConflictsService.Selection.All)
      DB.autoCommit(implicit s =>
        sql"UPDATE job SET status = 'cancelled' WHERE kind = ${RoundConflictsHandler.Kind}".update())
      val board = queue(f, Action.Disqualify, RoundConflictsService.Selection.People(Seq(f.board.getId)))
      DB.autoCommit(implicit s =>
        sql"UPDATE job SET status = 'cancelled' WHERE kind = ${RoundConflictsHandler.Kind}".update())
      val staff = queue(f, Action.Disqualify, RoundConflictsService.Selection.People(Seq(other.getId, 999999L)))
      DB.autoCommit(implicit s =>
        sql"UPDATE job SET status = 'cancelled' WHERE kind = ${RoundConflictsHandler.Kind}".update())
      val ticked = queue(f, Action.Disqualify, RoundConflictsService.Selection.Pages(Seq(1L, 1002L, 1004L, 99999L)))
      DB.autoCommit(implicit s =>
        sql"UPDATE job SET status = 'cancelled' WHERE kind = ${RoundConflictsHandler.Kind}".update())
      val nobody = queue(f, Action.Disqualify, RoundConflictsService.Selection.People(Seq(f.jurors.head.getId)))
      val peopleRequalify = queue(f, Action.Requalify, RoundConflictsService.Selection.People(Seq(f.board.getId)),
        Some(RoundConflicts.RequalifyReason.MistakenMatch))
      (pages(all) must beRight(Seq(1001L, 1002L, 1003L, 1004L))) and (pages(board) must beRight(Seq(1001L, 1002L))) and
        (pages(staff) must beRight(Seq(1003L, 1004L))) and (pages(ticked) must beRight(Seq(1002L, 1004L))) and
        (nobody.left.map(_.key) must beLeft("coi.disqualify.people.stale")) and
        (peopleRequalify.left.map(_.key) must beLeft("error.invalid")) and
        // queued only, nothing written yet
        (withStatus(f.r, "dq") must beEmpty)
    }

    "fix a requalify of the files whose conflict has ended: disqualified as conflicts, no one's now; none for a disqualify [part 2, task 6]" in {
      val f = new Fixture(conflicts = 4, window = 2)
      // all four disqualified as conflicts (the job, run inline), then 1003 and 1004 by an account of no one now, and
      // file 1 disqualified for another reason, by no one's account either
      f.run(Action.Disqualify, f.conflictIds)
      DB.autoCommit { implicit s =>
        sql"UPDATE images SET author = 'Former member' WHERE page_id IN (1, 1003, 1004)".update()
        sql"""UPDATE round_image SET status = 'dq', dq_code = 'source', dq_detail = 'job 1', dq_at = NOW(3)
              WHERE round_id = ${f.r} AND page_id = 1""".update() // read only: never requalified here
      }
      def pages(e: Either[JobError, Job]) = e.map(RoundConflictsHandler.pagesParam(_).ids)
      val asDisqualify = queue(f, Action.Disqualify, RoundConflictsService.Selection.Ended)
      val ended = queue(f, Action.Requalify, RoundConflictsService.Selection.Ended,
        Some(RoundConflicts.RequalifyReason.ConflictEnded))
      val counted = DB.readOnly(implicit s => RoundConflicts.endedCount(f.r, CoiMembers.forContest(f.contest.getId)))
      DB.autoCommit(implicit s =>
        sql"UPDATE job SET status = 'cancelled' WHERE kind = ${RoundConflictsHandler.Kind}".update())
      DB.autoCommit(implicit s => sql"UPDATE images SET author = 'Board member' WHERE page_id IN (1003, 1004)".update())
      val none = queue(f, Action.Requalify, RoundConflictsService.Selection.Ended,
        Some(RoundConflicts.RequalifyReason.ConflictEnded))
      (asDisqualify.left.map(_.key) must beLeft("error.invalid")) and
        (pages(ended) must beRight(Seq(1003L, 1004L))) and (counted === 2) and
        (none.left.map(e => (e.key, e.args)) must beLeft(("coi.requalify.ended.stale", Seq("1"))))
    }

    "refuse in the tab's words, and find the first job on a second press" in {
      val f = new Fixture(conflicts = 2, window = 2)
      val first = queue(f, Action.Disqualify, RoundConflictsService.Selection.All)
      val second = queue(f, Action.Disqualify, RoundConflictsService.Selection.All)
      val noReason = queue(f, Action.Requalify, RoundConflictsService.Selection.All)
      DB.autoCommit(implicit s =>
        sql"UPDATE job SET status = 'cancelled' WHERE kind = ${RoundConflictsHandler.Kind}".update())
      require(Round.setActiveGuarded(f.r, active = true))
      // an open round: queued (part 3)
      val open = queue(f, Action.Disqualify, RoundConflictsService.Selection.All)
      DB.autoCommit(implicit s =>
        sql"UPDATE job SET status = 'cancelled' WHERE kind = ${RoundConflictsHandler.Kind}".update())
      // its juror, an admin too: queued on the open round as for any admin (the maintainer, 2026-12-10)
      val judging = DB.localTx(implicit s =>
        new RoundConflictsService(f.scheduler).queueIn(f.jurors.head, f.round,
          Action.Disqualify, RoundConflictsService.Selection.All, None, RoundConflictsHandler.Source.Tab))
      DB.autoCommit(implicit s =>
        sql"UPDATE job SET status = 'cancelled' WHERE kind = ${RoundConflictsHandler.Kind}".update())
      require(Round.setActiveGuarded(f.r, active = false))
      val judgingStopped = DB.localTx(implicit s =>
        new RoundConflictsService(f.scheduler).queueIn(f.jurors.head, f.round,
          Action.Disqualify, RoundConflictsService.Selection.All, None, RoundConflictsHandler.Source.Tab))
      (first must beRight) and (second.left.map(_.key) must beLeft("coi.action.busy")) and
        (noReason.left.map(_.key) must beLeft("coi.requalify.reason.missing")) and
        (open must beRight) and
        (judging must beRight) and
        (judgingStopped must beRight) and (withStatus(f.r, "dq") must beEmpty)
    }
  }
}
