package services
package distribution
package jurors

import db.scalikejdbc._
import play.api.Configuration
import scalikejdbc._
import services.jobs._
import services.{RoundService, TestRoundServices}
import testkit.CleanTablesEachExample
import testkit.TestData
import testkit.TestData.{addToContestCategory, newFiles}
import testkit.Unique
import testkit.{DbSpec, SerialGroup}
import ua.org.wikimedia.wlx.jury.{ContestJury, CriteriaRate, Image}

import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}

/** The steps of `RoundRebalanceHandler` (a reassign, a change of the jurors per file, an added juror) and of
  * `RoundImageCheckHandler` (the criteria rates of no vote) read and lock the rows of their own round and files only
  * (db practices §7.3a): while a step is held open in its transaction, a writer of another round's rows, or of
  * another file's `images` row, is not blocked; and a step does not wait for a row of another round that another
  * writer holds. Each example ends with `done without waiting` ([[LockWaits.blockedBy]]: no transaction waited for a
  * lock the held transaction holds), as `VoteMovesLockSpec`'s.
  *
  * The other round is of another contest with files of its own, so that nothing of it belongs to the step. The sizes
  * are those at which the statements these steps ran before (a list of ids or of files in the `WHERE`) read more than
  * their rows on MariaDB 10.6: a list that is a large share of a small table (a scan: every row asked for, a locked
  * one waited for), and 1,000 values and more (the list becomes a subquery, and the table is read whole and stays
  * locked).
  */
class HandlerLocksSpec extends DbSpec with SerialGroup with CleanTablesEachExample {
  override protected def serialReason: String =
    "waits on another transaction's locks, seen as root and runs its work on threads of its own"

  override protected def cleanTablesReason: String =
    "the round-images check of every round (one root-wide job) archives every rate of no vote: the examples count the archive whole, on made-up vote ids"

  private val NotBlocked = "done without waiting"

  private val roundService: RoundService = TestRoundServices.roundService()

  private def withPool[A](body: ExecutionContext => A): A = {
    val pool = Executors.newFixedThreadPool(2)
    try body(ExecutionContext.fromExecutor(pool))
    finally pool.shutdownNow(): Unit
  }

  /** A contest with `n` files of its own and a round of `jurors` jurors, each file given to `perFile` of them (0: to
    * every juror), open; the round, its jurors, one more juror of the contest outside it, the contest's admin, and the
    * files' page ids, ascending.
    */
  private def own(n: Int, perFile: Int, jurors: Int): (Round, Seq[User], User, User, Seq[Long]) = {
    implicit val contest: ContestJury = newContest()
    val images = newFiles(n)(i => s"12-345-$i")
    addToContestCategory(contest.getId, images)
    val js = createUsers("jury", 1 to jurors).sortBy(_.getId)
    val outside = createUsers("jury", 100).head
    val admin = createUsers("admin", 200).head
    val round = roundService.createNewRound(
      Round(None, 0, Some("R"), contest.getId, distribution = perFile, active = true), js.map(_.getId))
    (Round.findById(round.getId).get, js, outside, admin, images.map(_.pageId))
  }

  /** What is another round's: a round of another contest with three files of its own, two criteria and one juror, whose
    * first vote has a rate of the first criterion (`file`: the first file); and one more file (`freeFile`) in no round.
    */
  private final case class Other(round: Long, juror: Long, votes: Seq[Long], rate: Long, file: Long, freeFile: Long)

  private def other(): Other = {
    implicit val contest: ContestJury = newContest()
    val Seq(first, second, third, free) = Unique.pageIds(4)
    val images = Seq(first, second, third).zip(9001 to 9003).map { case (id, i) =>
      Image(id, s"File:Other$id.jpg", None, None, 640, 480, monumentId = Some(s"46-101-$i"))
    }
    TestData.insertImages(images :+ Image(free, s"File:Other$free.jpg", None, None, 640, 480, None))
    addToContestCategory(contest.getId, images)
    val juror = createUsers("jury", 50).head
    val round = roundService.createNewRound(
      Round(None, 0, Some("Other"), contest.getId, distribution = 0, rates = Round.ratesById(10), active = true,
        criterionIds = Seq(1L, 2L)),
      Seq(juror.getId))
    val votes = sql"SELECT id FROM vote WHERE round_id = ${round.getId} ORDER BY page_id".map(_.long(1)).list()
    require(votes.size == 3 && CriteriaRate.updateRate(votes.head, 1L, 7), "the other round's votes and its first rate")
    val rate = sql"SELECT id FROM criteria_rate WHERE vote_id = ${votes.head}".map(_.long(1)).single().get
    Other(round.getId, juror.getId, votes, rate, first, free)
  }

  /** What `LockWaits.blockedBy` answered, and for a wait, what waits for which lock, read while it still waits
    * (`information_schema.INNODB_LOCK_WAITS`, as root; the rows of the wait's last read, if it was under 100 ms ago):
    * a failing example says which statement waited for which record.
    */
  private def withRecord(waited: String): String =
    if (!waited.startsWith("LOCK WAIT")) waited
    else LockWaits.asRoot(fresh = false) { root =>
      val rows = root.createStatement().executeQuery(
        """SELECT CONCAT(rl.lock_mode, ' on ', rl.lock_table, ' ', rl.lock_index, ' (', rl.lock_data, '), held as ', bl.lock_mode,
          |         ', by: ', LEFT(REPLACE(COALESCE(r.trx_query, '?'), '\n', ' '), 160))
          |FROM information_schema.INNODB_LOCK_WAITS w
          |JOIN information_schema.INNODB_TRX r ON r.trx_id = w.requesting_trx_id
          |JOIN information_schema.INNODB_LOCKS rl ON rl.lock_id = w.requested_lock_id
          |JOIN information_schema.INNODB_LOCKS bl ON bl.lock_id = w.blocking_lock_id""".stripMargin)
      val records = Iterator.continually(rows).takeWhile(_.next()).map(_.getString(1)).toList
      (waited +: records).mkString(": ", "; ", "").drop(2)
    }

  /** `job` (a job run inline: queued and run to its end by the call) while another writer holds the rows `lock`
    * selects, in a transaction of its own: whether a transaction had to wait for a lock before the job was done.
    */
  private def whileHeld[A](lock: SQLSyntax)(job: => A)(implicit ec: ExecutionContext): (String, A) = {
    val ready = new CountDownLatch(1)
    val go = new CountDownLatch(1)
    val held = new LockWaits.Connection
    val holder = Future(DB.localTx { implicit s =>
      try { held.record(); sql"SELECT id FROM $lock FOR UPDATE".map(_.long(1)).list() }
      finally ready.countDown()
      go.await(60, TimeUnit.SECONDS)
    })
    try {
      ready.await(30, TimeUnit.SECONDS)
      val waiter = Future(job)
      val waited = withRecord(LockWaits.blockedBy(held, waiter))
      go.countDown()
      Await.result(holder, 60.seconds)
      (waited, Await.result(waiter, 120.seconds))
    } finally go.countDown()
  }

  /** `writer` while `step` (a job run inline, whose handler counts `ready` down and waits for `go` inside a step's
    * transaction) is held open: whether a transaction had to wait for a lock before `writer` was done.
    */
  private def beside[A, B](ready: CountDownLatch, go: CountDownLatch, held: LockWaits.Connection)(step: => A)(
      writer: => B)(implicit
      ec: ExecutionContext): (String, A, B) = {
    val holder = Future(step)
    try {
      require(ready.await(120, TimeUnit.SECONDS), "the step did not reach its hold")
      val waiter = Future(writer)
      val waited = withRecord(LockWaits.blockedBy(held, waiter))
      go.countDown()
      (waited, Await.result(holder, 120.seconds), Await.result(waiter, 60.seconds))
    } finally go.countDown()
  }

  /** A rebalance handler that holds one step open: a reassign's move with its rows locked and its reads done, before
    * its writes ([[beforeReassign]]); an added juror's first window of files, their images read ([[beforeGive]]).
    */
  private class Held(chunkRows: Int = RoundRebalanceHandler.DefaultChunkRows)
      extends RoundRebalanceHandler(Configuration("jobs.roundRebalance.chunkRows" -> chunkRows)) {
    val ready = new CountDownLatch(1)
    val go = new CountDownLatch(1)
    val held = new LockWaits.Connection
    private def hold(session: DBSession): Unit =
      if (ready.getCount > 0) { held.record()(session); ready.countDown(); go.await(60, TimeUnit.SECONDS); () }
    override protected def beforeReassign(roundId: Long, voteIds: Seq[Long])(implicit session: DBSession): Unit =
      hold(session)
    override protected def beforeGive(roundId: Long, pageIds: Seq[Long])(implicit session: DBSession): Unit =
      hold(session)
  }

  private def plain = new RoundRebalanceHandler(Configuration())

  private def service(h: RoundRebalanceHandler): RoundRebalanceService =
    new RoundRebalanceService(TestRoundServices.inlineScheduler(h))

  private def queued(outcome: RoundRebalanceService.Outcome): Job = outcome match {
    case RoundRebalanceService.Queued(job) => JobJdbc.findById(job.id).get
    case refused                           => throw new IllegalStateException(s"not queued: $refused")
  }

  /** The juror's unrated files of the round given to the others (with every file to every juror: removed). */
  private def reassign(s: RoundRebalanceService, round: Round, from: User, others: Seq[User], admin: User): Job =
    queued(s.reassign(round, from.getId, admin, s.preview(round, 0L)(this.s).signature, others.map(_.getId)))

  private def rows(round: Long, juror: Long): Int =
    sql"SELECT COUNT(*) FROM vote WHERE round_id = $round AND jury_id = $juror".map(_.int(1)).single().get

  private def lockFile(page: Long): Option[Long] =
    DB.localTx(implicit s =>
      sql"SELECT page_id FROM images WHERE page_id = $page FOR UPDATE".map(_.long(1)).single())

  "a reassign's move of 1,100 files, held open with its rows locked" should {

    "not block a juror's criteria vote in another round" in withPool { implicit ec =>
      val (round, js, _, admin, _) = own(1100, perFile = 0, jurors = 2)
      val o = other()
      val h = new Held
      val (waited, job, voted) = beside(h.ready, h.go, h.held)(reassign(service(h), round, js.head, js.tail, admin))(
        CriteriaRate.updateRate(o.votes.head, 1L, 9)
      )
      (waited must startWith(NotBlocked)) and (voted must beTrue) and (job.status === JobStatus.Done) and
        (rows(round.getId, js.head.getId) === 0) and (rows(round.getId, js(1).getId) === 1100)
    }

    "not block a writer of another file's row of images (a requalify in another round, an import)" in withPool {
      implicit ec =>
        val (round, js, _, admin, _) = own(1100, perFile = 0, jurors = 2)
        val o = other()
        val h = new Held
        val (waited, job, locked) =
          beside(h.ready, h.go, h.held)(reassign(service(h), round, js.head, js.tail, admin))(lockFile(o.file))
        (waited must startWith(NotBlocked)) and (locked must beSome(o.file)) and (job.status === JobStatus.Done) and
          (rows(round.getId, js.head.getId) === 0)
    }
  }

  "a reassign in a small round" should {

    "not wait for a vote of another round that another writer holds (a juror's vote there, a conflicts window)" in
      withPool { implicit ec =>
        val (round, js, _, admin, _) = own(20, perFile = 0, jurors = 2)
        val o = other()
        val (waited, job) = whileHeld(sqls"vote WHERE id = ${o.votes.last}")(
          reassign(service(plain), round, js.head, js.tail, admin)
        )
        (waited must startWith(NotBlocked)) and (job.status === JobStatus.Done) and
          (rows(round.getId, js.head.getId) === 0) and
          (rows(round.getId, js(1).getId) === 20)
      }

    "not wait for a criteria rate of another round's vote that another writer holds" in withPool { implicit ec =>
      val (round, js, _, admin, _) = own(20, perFile = 0, jurors = 2)
      val o = other()
      val (waited, job) = whileHeld(sqls"criteria_rate WHERE id = ${o.rate}")(
        reassign(service(plain), round, js.head, js.tail, admin)
      )
      (waited must startWith(NotBlocked)) and (job.status === JobStatus.Done) and
        (rows(round.getId, js.head.getId) === 0)
    }
  }

  // from 1,000 ids that are most of the table, the server read the table whole for a list of ids (the review of
  // 2026-12-08, K1): the juror's 1,100 rows are every row of the table but the other round's three
  "a reassign of a juror's 1,100 files that are nearly the whole table" should {

    /** A round of 1,100 files, each with one juror; the second juror's files given to the first, who then has them all. */
    def allWithOne(): (Round, Seq[User], User, Seq[Long]) = {
      val (round, js, _, admin, pages) = own(1100, perFile = 1, jurors = 2)
      reassign(service(plain), round, js(1), Seq(js.head), admin)
      require(rows(round.getId, js.head.getId) == 1100, "the first juror has every file")
      (Round.findById(round.getId).get, js, admin, pages)
    }

    "not wait for a vote of another round that another writer holds" in withPool { implicit ec =>
      val (round, js, admin, _) = allWithOne()
      val o = other()
      val (waited, job) = whileHeld(sqls"vote WHERE id = ${o.votes.last}")(
        reassign(service(plain), round, js.head, Seq(js(1)), admin)
      )
      (waited must startWith(NotBlocked)) and (job.status === JobStatus.Done) and
        (rows(round.getId, js.head.getId) === 0) and
        (rows(round.getId, js(1).getId) === 1100)
    }

    "not wait, for its rows set aside, for a row aside of another round that another writer holds" in withPool {
      implicit ec =>
        val (round, js, admin, pages) = allWithOne()
        val o = other()
        // every file's vote aside in the round, and a file's votes aside in the other round
        DB.localTx { implicit s =>
          RoundWrites.lock(Seq(round.getId, o.round))
          ImageJdbc.moveVotesAsideInRound(round.getId, pages)
          ImageJdbc.moveVotesAsideInRound(o.round, Seq(o.file))
        }
        val held =
          sql"SELECT id FROM vote_aside WHERE round_id = ${o.round} ORDER BY id LIMIT 1".map(_.long(1)).single().get
        def aside(juror: User): Int =
          sql"SELECT COUNT(*) FROM vote_aside WHERE round_id = ${round.getId} AND jury_id = ${juror.getId}".map(
            _.int(1)).single().get
        val (waited, job) = whileHeld(sqls"vote_aside WHERE id = $held")(
          reassign(service(plain), round, js.head, Seq(js(1)), admin)
        )
        (waited must startWith(NotBlocked)) and (job.status === JobStatus.Done) and (aside(js.head) === 0) and
          (aside(js(1)) === 1100)
    }
  }

  "a change of the jurors per file from 2 to 1, its trim of 1,000 files" should {

    "not wait for a vote of another round that another writer holds" in withPool { implicit ec =>
      val (round, js, _, admin, _) = own(1000, perFile = 2, jurors = 2)
      val o = other()
      val s = service(plain)
      val preview = RoundQuorum.preview(round, Some(1))(this.s)
      val (waited, job) = whileHeld(sqls"vote WHERE id = ${o.votes.last}")(
        queued(s.quorum(round, 2, 1, admin, preview.signature, preview.plan.fold("-")(_.outcome)))
      )
      (waited must startWith(NotBlocked)) and (job.status === JobStatus.Done) and
        (rows(round.getId, js.head.getId) + rows(round.getId, js(1).getId) === 1000)
    }
  }

  "an added juror's window of 300 files of a round of 1,300, held open with their images read" should {

    "not block the marking of another file as deleted on Commons" in withPool { implicit ec =>
      val (round, js, outside, admin, _) = own(1300, perFile = 0, jurors = 1)
      val o = other()
      val h = new Held(chunkRows = 300)
      val s = service(h)
      val (waited, job, marked) =
        beside(h.ready, h.go, h.held)(queued(s.add(round, outside.getId, admin, s.preview(round, 0L)(this.s).signature)))(
          DB.localTx(implicit s =>
            sql"UPDATE images SET deleted_at = NOW(3) WHERE page_id = ${o.freeFile}".update())
        )
      (waited must startWith(NotBlocked)) and (marked === 1) and (job.status === JobStatus.Done) and
        (rows(round.getId, outside.getId) === 1300) and (rows(round.getId, js.head.getId) === 1300)
    }
  }

  "the check of the criteria rates of no vote (root's repair of every round), its step held open" should {

    /** A check whose step that archives rates of no vote stays open after its statements, until released. */
    class HeldCheck
        extends RoundImageCheckHandler(RoundImageCheckHandler.WindowRows, RoundImageCheckHandler.OrphanWindow) {
      val ready = new CountDownLatch(1)
      val go = new CountDownLatch(1)
      val held = new LockWaits.Connection
      override def step(job: Job, ctx: StepContext): StepResult = {
        val orphans = RoundImageCheckHandler.stateOf(job).phase == RoundImageCheckHandler.Phase.Orphans
        val result = super.step(job, ctx)
        if (orphans && ready.getCount > 0) {
          held.record()(ctx.session); ready.countDown(); go.await(60, TimeUnit.SECONDS)
        }
        result
      }
    }

    /** A round with a file's two votes aside (their first id), another round, 25 rates of votes that are in neither
      * table, and the check of every round, run inline by `run`, its orphans step held by the handler.
      */
    def fixture(): (Other, Long, HeldCheck, () => Job) = {
      val (round, _, _, _, pages) = own(12, perFile = 0, jurors = 2)
      val o = other()
      DB.localTx { implicit s =>
        RoundWrites.lock(Seq(round.getId)); ImageJdbc.moveVotesAsideInRound(round.getId, Seq(pages.head))
      }
      val aside =
        sql"SELECT id FROM vote_aside WHERE round_id = ${round.getId} ORDER BY id LIMIT 1".map(_.long(1)).single().get
      DB.localTx { implicit s =>
        (1 to 25).foreach(i =>
          sql"INSERT INTO criteria_rate (vote_id, criterion_id, rate) VALUES (${900000L + i}, 1, 3)".update())
      }
      val h = new HeldCheck
      val scheduler = TestRoundServices.inlineScheduler(h, TestRoundServices.handler())
      def run(): Job = {
        val job = DB.localTx(implicit s =>
          scheduler.enqueue(
            RoundImageCheckHandler.allJob(TestData.createRoot()))).toOption.get
        scheduler.started(job.id)
        JobJdbc.findById(job.id).get
      }
      (o, aside, h, () => run())
    }

    def archived: Option[Int] = sql"SELECT COUNT(*) FROM criteria_rate_orphan".map(_.int(1)).single()
    // the 25 made-up vote ids only: generated ids are above them (SharedTestDb.FirstId)
    def left: Option[Int] =
      sql"SELECT COUNT(*) FROM criteria_rate WHERE vote_id BETWEEN 900001 AND 900025".map(_.int(1)).single()

    "not block a juror's vote" in withPool { implicit ec =>
      val (o, _, h, run) = fixture()
      // a juror's criteria vote in the other round: its vote row for update, by id
      val (waited, job, voted) = beside(h.ready, h.go, h.held)(run())(CriteriaRate.updateRate(o.votes.last, 1L, 5))
      (waited must startWith(NotBlocked)) and (voted must beTrue) and (job.status === JobStatus.Done) and
        (archived must beSome(25)) and (left must beSome(0))
    }

    "not block a writer of a row aside" in withPool { implicit ec =>
      val (_, aside, h, run) = fixture()
      val (waited, job, locked) = beside(h.ready, h.go, h.held)(run())(
        DB.localTx(implicit s =>
          sql"SELECT id FROM vote_aside WHERE id = $aside FOR UPDATE".map(_.long(1)).single())
      )
      (waited must startWith(NotBlocked)) and (locked must beSome(aside)) and (job.status === JobStatus.Done) and
        (archived must beSome(25)) and (left must beSome(0))
    }
  }
}
