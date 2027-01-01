package services
package distribution
package jurors

import db.scalikejdbc._
import org.specs2.specification.AfterEach
import scalikejdbc._
import services.GalleryService
import services.jobs._
import testkit.TestData
import testkit.{AnotherRequest, DbSpec, SerialGroup}

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.{CountDownLatch, TimeUnit}
import scala.collection.mutable
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.util.Random

/** Adding a juror's examples with another transaction at once ([[RoundRebalanceJobSpec]] has the others): the
  * pause read by the jurors while a give or a move runs, as another request on a thread of its own; a schema before
  * V108 (`round_user.active` nullable, by DDL); votes cast on threads of their own while a started scheduler's worker
  * gives or moves the files; a row rated before a move's locks and a donor's vote waiting on a moved row, seen as root;
  * and a file's author changed between a move's read and its locks.
  */
class RoundRebalanceJobLockSpec extends DbSpec with RoundRebalanceJobFixture with AfterEach with SerialGroup {
  override protected def serialReason: String =
    "runs DDL or locks tables, waits on another transaction's locks, seen as root, runs another request on a thread of its own, runs its work on threads of its own and starts a job scheduler, which polls every job"

  private val schedulers = mutable.Buffer.empty[JobScheduler]
  override protected def after: Any = { schedulers.foreach(_.stop()); schedulers.clear() }

  /** [[TestRebalance]] whose n-th give runs code in its transaction, as another request on a thread of its own, and
    * whose steps wait for a gate first.
    */
  private class LockRebalance(chunkRows: Int) extends TestRebalance(chunkRows) {
    @volatile var atGive: Option[(Int, () => Unit)] = None

    /** Awaited before each step, without a lock (10 s at most): the voters' first votes. */
    @volatile var gate = new CountDownLatch(0)

    override protected def onGive(n: Int): Unit = atGive.filter(_._1 == n).foreach(g => AnotherRequest(g._2()))
    override protected def beforeEachStep(): Unit = { gate.await(10, TimeUnit.SECONDS); () }
  }

  /** [[MoveHooks]] that run code before a move's locks or with its rows locked (once each), as another request on a
    * thread of its own.
    */
  private class LockMoveHooks(chunkRows: Int) extends MoveHooks(chunkRows) {
    @volatile var preLock: Option[Seq[Long] => Unit] = None
    @volatile var locked: Option[Seq[Long] => Unit] = None
    override protected def beforeLocks(voteIds: Seq[Long]): Unit =
      preLock.foreach { f => preLock = None; AnotherRequest(f(voteIds)) }
    override protected def whileLocked(voteIds: Seq[Long]): Unit =
      locked.foreach { f => locked = None; AnotherRequest(f(voteIds)) }
  }

  /** `f` with `round_user.active` nullable, as before V108 (production until it runs), then the column
    * as it was: NULLs become FALSE (as V108 does) before NOT NULL comes back. DDL commits on its own.
    */
  private def withNullableActive[T](f: => T): T = {
    val nullable = sql"""SELECT IS_NULLABLE FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE()
                         AND TABLE_NAME = 'round_user' AND COLUMN_NAME = 'active'""".map(_.string(1)).single()
    if (nullable.contains("NO")) sql"ALTER TABLE round_user MODIFY active BOOLEAN NULL DEFAULT TRUE".execute()
    try f
    finally if (nullable.contains("NO")) {
        sql"UPDATE round_user SET active = FALSE WHERE active IS NULL".update()
        sql"ALTER TABLE round_user MODIFY active BOOLEAN NOT NULL DEFAULT TRUE".execute()
      }
  }

  /** The round as committed, and as its juror sees it, read on other connections. */
  private def jurorsView(r: Long, juror: User) = AnotherRequest {
    val fresh = Round.findById(r).get
    (roundState(r), fresh.openToJurors, Round.isPaused(r), new GalleryService().pausedFor(juror, fresh),
      Round.activeRounds(juror).exists(_.id.contains(r)))
  }

  // ── the add ────────────────────────────────────────────────────────────────

  "adding a juror to a round of every file to every juror" should {

    "pause the round for its jurors while it runs: in their menus, the paused page, no vote" in {
      val (_, round, js, y, admin, _) = setUp(6)
      val r = round.getId
      val h = new LockRebalance(chunkRows = 2)
      TestData.setRoundUserActive(r, js(2).getId, active = false)
      val seen = mutable.Buffer.empty[(Boolean, Boolean, Boolean, Boolean)]
      val juror = User.findInContest(js.head.getId, round.contestId).get
      val stopped = User.findInContest(js(2).getId, round.contestId).get
      h.atGive = Some(2 -> (() => {
        // read on other connections: the pause committed with the "stop" step
        val fresh = Round.findById(r).get
        seen += ((Round.isPaused(r), Round.activeRounds(juror).exists(_.id.contains(r)),
          new GalleryService().pausedFor(juror, fresh), Round.activeRounds(stopped).exists(_.id.contains(r))))
      }))
      implicit val (service, _) = `inline`(h)
      queued(service.add(round, y.getId, admin, signature(round)))
      (seen.toSeq === Seq((true, true, true, false))) and (flags(r) === (true -> 0)) and
        (Round.activeRounds(juror).exists(_.id.contains(r)) must beTrue) and
        (Round.activeRounds(stopped).exists(_.id.contains(r)) must beFalse)
    }
  }

  "the refusals" should {

    "take a NULL round_user.active (a schema before V108) as stopped on the page and in the add" in {
      val (_, round, js, _, admin, _) = setUp(3)
      val r = round.getId
      val nullJuror = js.head
      implicit val (service, _) = `inline`(new LockRebalance(chunkRows = 10))
      withNullableActive {
        sql"UPDATE round_user SET active = NULL WHERE round_id = $r AND user_id = ${nullJuror.getId}".update()
        val jury = service.jury(round)
        val preview = service.preview(round, nullJuror.getId)
        val noRestart = refusedKey(service.add(round, nullJuror.getId, admin, signature(round)))
        val jobsBefore = rebalanceJobs(round.contestId).size
        val restarted = queued(service.add(round, nullJuror.getId, admin, signature(round), restart = true))
        (jury.jurors.find(_.user.id == nullJuror.id).map(_.active) must beSome(false)) and
          (jury.candidates.map(_.getId) must not(contain(nullJuror.getId))) and
          (preview.restart must beTrue) and (preview.refusal must beNone) and
          (noRestart must beSome(RoundRebalanceHandler.StoppedJurorKey)) and (jobsBefore === 0) and
          (JobJdbc.findById(restarted.id).map(_.status) must beSome(JobStatus.Done)) and
          (roundUser(r, nullJuror.getId) must beSome(true)) and (RoundImageInvariants.violations(r) must beEmpty)
      }
    }
  }

  "votes cast while the job runs" should {

    "all be kept with their juror, none duplicated, no deadlock" in {
      val (_, round, js, y, admin, file) = setUp(40)
      val r = round.getId
      val h = new LockRebalance(chunkRows = 4)
      h.sleepMs = 30
      h.gate = new CountDownLatch(js.size + 1) // each voter's first vote
      val sch = new JobScheduler(Seq(h),
        JobScheduler.Settings(workers = 1, pollInterval = 20.millis,
          heartbeatInterval = 200.millis, lease = 60.seconds))
      schedulers += sch
      sch.start()
      val service = new RoundRebalanceService(sch)
      val job = queued(service.add(round, y.getId, admin, service.preview(round, 0L).signature))
      val cast = mutable.Map.empty[(Long, Long), Int]
      // the jurors vote from before the job's first step (each has voted once: the gate) until it is done
      val finished = new AtomicBoolean(false)
      val voters = (js :+ y).map { juror =>
        new Thread(() => {
          val rnd = new Random(juror.getId)
          var first = true
          while (first || !finished.get) {
            val page = file(1 + rnd.nextInt(40))
            val rate = rnd.nextInt(3) - 1
            if (TestData.rateVote(page, juror.getId, r, rate) == 1) cast.synchronized(cast((page, juror.getId)) = rate)
            if (first) { first = false; h.gate.countDown() }
          }
        })
      }
      voters.foreach(_.start())
      val done = try sch.await(job.id, 60.seconds)
      finally finished.set(true)
      voters.foreach(_.join())
      val stored = allVotes(r).map { case (p, j, rate) => (p, j) -> rate }
      (done.status === JobStatus.Done) and (cast must not(beEmpty)) and
        (stored.map(_._1).distinct.size === stored.size) and
        (stored.count(_._1._2 == y.getId) === 40) and
        (cast.toSeq.forall { case (k, rate) => stored.toMap.get(k).contains(rate) } must beTrue) and
        (flags(r) === (true -> 0)) and (RoundImageInvariants.violations(r) must beEmpty)
    }
  }

  "adding a juror to a round of N jurors per file" should {

    "keep every vote cast while it moves: a donor's on a moved file is refused, none lost or duplicated" in {
      val (round, js, y, admin, file) = setUpN(60, 2, jurors = 3)
      val r = round.getId
      val h = new LockRebalance(chunkRows = 3)
      h.sleepMs = 0
      h.gate = new CountDownLatch(js.size + 1) // each voter's first vote
      val sch = new JobScheduler(Seq(h),
        JobScheduler.Settings(workers = 1, pollInterval = 20.millis,
          heartbeatInterval = 200.millis, lease = 60.seconds))
      schedulers += sch
      sch.start()
      val service = new RoundRebalanceService(sch)
      val job = queued(service.add(round, y.getId, admin, service.preview(round, 0L).signature, js.map(_.getId)))
      val cast = mutable.Map.empty[(Long, Long), Int]
      // the jurors vote from before the job's first step (each has voted once: the gate) until it is done
      val finished = new AtomicBoolean(false)
      val voters = (js :+ y).map { juror =>
        new Thread(() => {
          val rnd = new Random(juror.getId)
          var first = true
          while (first || !finished.get) {
            val page = file(1 + rnd.nextInt(60))
            val rate = rnd.nextInt(3) - 1
            if (TestData.rateVote(page, juror.getId, r, rate) == 1) cast.synchronized(cast((page, juror.getId)) = rate)
            if (first) { first = false; h.gate.countDown() }
          }
        })
      }
      voters.foreach(_.start())
      val done = try sch.await(job.id, 60.seconds)
      finally finished.set(true)
      voters.foreach(_.join())
      val stored = allVotes(r).map { case (p, j, rate) => (p, j) -> rate }.toMap
      (done.status === JobStatus.Done) and (cast must not(beEmpty)) and pairsUnique(r) and
        (perPage(r).values.forall(_ == 2) must beTrue) and
        (cast.toSeq.filter(_._2 != 0).forall { case (k, rate) => stored.get(k).contains(rate) } must beTrue) and
        (flags(r) === (true -> 0)) and (RoundImageInvariants.violations(r) must beEmpty)
    }
  }

  "adding a juror to a round of N jurors per file, after review" should {

    "skip a row rated just before its lock, and refuse a donor's vote waiting on a moved row" in {
      val (round, js, y, admin, _) = setUpN(10, 1, jurors = 2)
      val r = round.getId
      val Seq(a, b) = js
      val h = new LockMoveHooks(chunkRows = 100)
      // before the locks: a's first candidate rated (committed, on its own connection)
      var ratedId = 0L
      h.preLock = Some(ids => {
        val id = ids.head
        val (page, juror, _) = voteRow(id).get
        require(TestData.rateVote(page, juror, r, 1) == 1)
        ratedId = id
      })
      // with the rows locked: b votes on one of them from another thread, waiting for the lock
      var waiting: Option[(Long, Future[Int])] = None
      var waited = ""
      h.locked = Some(ids => {
        val id = ids.reverse.find(i => voteRow(i).exists(_._2 == b.getId)).get
        val (page, _, _) = voteRow(id).get
        val vote = Future(TestData.rateVote(page, b.getId, r, 1))(ExecutionContext.global)
        waiting = Some(page -> vote)
        waited = LockWaits.lockWait(vote) // it is blocked on the row's lock
      })
      implicit val (service, _) = `inline`(h)
      queued(service.add(round, y.getId, admin, signature(round), js.map(_.getId)))
      val (page, vote) = waiting.get
      val (ratedPage, ratedJuror, _) = voteRow(ratedId).get
      (waited === "LOCK WAIT") and (Await.result(vote, 30.seconds) === 0) and
        (VoteJdbc.findBy(page, y.getId, r).map(_.rate) must beSome(0)) and
        (VoteJdbc.findBy(page, b.getId, r) must beNone) and
        (voteRow(ratedId).map(_._3) must beSome(1)) and (ratedJuror === a.getId) and
        (VoteJdbc.findBy(ratedPage, y.getId, r) must beNone) and (RoundImageInvariants.violations(r) must beEmpty)
    }
  }

  "adding a juror, their own files (Q6)" should {

    "keep with its donor a file whose author became the new juror between the move's read and its locks" in {
      val (round, js, y, admin, _) = setUpN(10, 1, jurors = 2)
      val r = round.getId
      val name = authoredBy(y, "Juror Y", Nil)
      val h = new LockMoveHooks(chunkRows = 100)
      // after the candidates' plain read, before the step's locks: the first candidate's file is now y's own
      // (committed on its own connection)
      var raced: Option[(Long, Long)] = None
      h.preLock = Some(ids => {
        val (page, donor, _) = voteRow(ids.head).get
        sql"UPDATE images SET author = $name WHERE page_id = $page".update()
        raced = Some(page -> donor)
      })
      implicit val (service, _) = `inline`(h)
      val job = queued(service.add(round, y.getId, admin, signature(round), js.map(_.getId)))
      val (page, donor) = raced.get
      (JobJdbc.findById(job.id).get.status === JobStatus.Done) and (rows(r, y.getId) must not(beEmpty)) and
        (rows(r, y.getId).map(_._1) must not(contain(page))) and (rows(r, donor).map(_._1) must contain(page)) and
        (perPage(r).values.forall(_ == 1) must beTrue) and pairsUnique(r) and (flags(r) === (true -> 0)) and
        (RoundImageInvariants.violations(r) must beEmpty)
    }
  }

  "adding a juror to a stopped round" should {

    "move only unrated files fairly, keep the round stopped and its jurors on round_closed; started, every juror has a fair share" in {
      val (round0, js, y, admin, _) = setUpN(24, 2, jurors = 4)
      val r = round0.getId
      // some rated votes, which never move
      val rated =
        js.flatMap(j =>
          rows(r, j.getId).take(2).map { case (p, _) => TestData.rateVote(p, j.getId, r, 1); (p, j.getId) })
      val round = stop(r)
      val pagesBefore = perPage(r)
      val juror = User.findInContest(js.head.getId, round.contestId).get
      val seen = mutable.Buffer.empty[((Boolean, Int, Option[Boolean], String), Boolean, Boolean, Boolean, Boolean)]
      val h: LockRebalance = new LockRebalance(chunkRows = 3) {
        // read on other connections while a step moves rows: the round frozen, still stopped
        override protected def afterMove(roundId: Long, pageIds: Seq[Long])(implicit session: DBSession): Unit =
          if (seen.isEmpty) seen += jurorsView(r, juror)
      }
      implicit val (service, _) = `inline`(h)
      val preview = service.preview(round, y.getId, Some(js.map(_.getId)))
      val job = queued(service.add(round, y.getId, admin, signature(round), js.map(_.getId)))
      val done = JobJdbc.findById(job.id).get
      val ids = js.map(_.getId) :+ y.getId
      def levels = { val u = unrated(r, ids); ids.map(u.getOrElse(_, 0L)) }
      val stoppedLevels = levels
      val stoppedAfter = roundState(r)
      require(Round.setActiveGuarded(r, active = true))
      (preview.refusal must beNone) and (preview.files must be_>(0L)) and
        (done.status === JobStatus.Done) and (RoundRebalanceHandler.filesGiven(done) === preview.files) and
        (seen.toSeq === Seq((FrozenStopped, false, false, false, false))) and
        (stoppedAfter === StoppedState) and (roundUser(r, y.getId) must beSome(true)) and
        (rows(r, y.getId).forall(_._2 == 0) must beTrue) and
        (rated.forall { case (p, j) => VoteJdbc.findBy(p, j, r).exists(_.rate == 1) } must beTrue) and
        (perPage(r) === pagesBefore) and pairsUnique(r) and
        (stoppedLevels.max - stoppedLevels.min must be_<=(1L)) and
        // started later: every juror has their fair share, the new one too
        (roundState(r)._1 must beTrue) and (levels === stoppedLevels) and
        (RoundImageInvariants.violations(r) must beEmpty)
    }
  }
}
