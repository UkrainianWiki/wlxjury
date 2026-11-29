package db.scalikejdbc

import org.intracer.wmua.{ContestJury, Image}
import org.specs2.mutable.Specification
import org.specs2.specification.{BeforeAll, BeforeEach}
import play.api.libs.json.Json
import scalikejdbc._
import services.{RoundService, TestRoundServices}
import services.distribution.RoundSourceSnapshot

import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}

/** A round created from a checked list takes its locks in the order of db practices §7.1: users,
  * then rounds, then images. While it waits for an account or a round, it holds none of the list's
  * images, so a writer that holds that row may go on to them.
  */
class RoundSourceLockSpec extends Specification with TestDb with BeforeAll with BeforeEach {

  sequential

  override def beforeAll(): Unit = SharedTestDb.init()
  override protected def before: Any = SharedTestDb.truncateAll()

  /** As RoundImageLockSpec's: "LOCK WAIT" once a transaction waits for a lock, 20 s at most. */
  private def lockWait(waiter: Future[_]): String = {
    val url = DB.readOnly(implicit s => s.connection.getMetaData.getURL).takeWhile(_ != '?')
    val root = java.sql.DriverManager.getConnection(url, "root", SharedTestDb.password)
    try {
      def transactions = {
        val rs = root.createStatement().executeQuery(
          "SELECT trx_mysql_thread_id, trx_state, trx_query FROM information_schema.INNODB_TRX")
        Iterator.continually(rs).takeWhile(_.next()).map(r => s"${r.getLong(1)} ${r.getString(2)} ${r.getString(3)}").toList
      }
      val deadline = 20.seconds.fromNow
      var outcome = Option.empty[String]
      while (outcome.isEmpty) {
        val now = transactions
        if (now.exists(_.contains(" LOCK WAIT "))) outcome = Some("LOCK WAIT")
        else if (waiter.isCompleted) outcome = Some(s"done without waiting: ${waiter.value}")
        else if (deadline.isOverdue()) outcome = Some(s"no lock wait in 20 s: $now")
        else Thread.sleep(200)
      }
      outcome.get
    } finally root.close()
  }

  /** Holds `lock`'s rows, starts the creation, and, once it waits, takes the list's images without
    * waiting; then releases. True if the images were free.
    */
  private def imagesFreeWhile(lock: DBSession => Unit, create: () => Unit, ids: Seq[Long]): (String, Boolean, Boolean) = {
    val pool = Executors.newFixedThreadPool(2)
    implicit val ec: ExecutionContext = ExecutionContext.fromExecutor(pool)
    try {
      val held = new CountDownLatch(1)
      val go = new CountDownLatch(1)
      val holder = Future(DB.localTx { implicit s =>
        lock(s)
        held.countDown()
        go.await(60, TimeUnit.SECONDS)
        scala.util.Try(sql"SELECT page_id FROM images WHERE page_id IN ($ids) FOR UPDATE NOWAIT".map(_.long(1)).list())
          .isSuccess
      })
      held.await(30, TimeUnit.SECONDS)
      val creating = Future(create())
      val waited = lockWait(creating)
      go.countDown()
      val free = Await.result(holder, 30.seconds)
      Await.ready(creating, 60.seconds)
      (waited, free, creating.value.exists(_.isSuccess))
    } finally pool.shutdownNow(): Unit
  }

  private def setUp(): (ContestJury, Seq[User], Seq[Long], Round) = {
    implicit val contest: ContestJury = createContests(10).head
    val jurors = createUsers("jury", 1, 2)
    val images = Seq(1L, 2L).map(i => Image(i, s"File:Image$i.jpg", None, None, 640, 480))
    imageDao.batchInsert(images)
    val excluded = roundDao.create(Round(None, 1, Some("Excluded"), contest.getId))
    (contest, jurors, images.map(_.pageId), excluded)
  }

  /** A checked draft of the stored files, as the check writes it. */
  private def draft(round: Round, by: User, ids: Seq[Long]): RoundService.CheckedSource = {
    val settings = Json.stringify(RoundSourceSnapshot.filters(round))
    val stored = ImageJdbc.findByPageIds(ids)
    val id = DB.autoCommit { implicit s =>
      val source = sql"""INSERT INTO round_source (contest_id, checked_by, mode, settings_json)
          VALUES (${round.contestId}, ${by.getId}, 'list', $settings)""".updateAndReturnGeneratedKey()
      ids.foreach { pageId =>
        val info = Json.stringify(Json.toJson(stored(pageId))(RoundSourceSnapshot.imageFormat))
        sql"""INSERT INTO round_source_file (source_id, page_id, checked_info, local_info, disposition)
            VALUES ($source, $pageId, $info, $info, 'eligible')""".update()
      }
      source
    }
    RoundService.CheckedSource(id, settings)
  }

  "creating a round from a checked list" should {

    "not hold the list's images while it waits for a round it leaves out [S3]" in {
      val (contest, jurors, ids, excluded) = setUp()
      val round = Round(None, 0, Some("List"), contest.getId, excludeRounds = Seq(excluded.getId), active = true)
      val source = draft(round, jurors.head, ids)
      val service = TestRoundServices.roundService()
      val (waited, free, created) = imagesFreeWhile(
        implicit s => sql"SELECT id FROM round WHERE id = ${excluded.getId} FOR UPDATE".map(_.long(1)).single(): Unit,
        () => service.submit(round, Nil, createdBy = Some(jurors.head.getId), review = true,
          checkedSource = Some(source), explicitSource = Some("list")): Unit,
        ids)
      (waited === "LOCK WAIT") and (free must beTrue) and (created must beTrue)
    }

    "not hold the list's images while it waits for a juror's account [S3]" in {
      val (contest, jurors, ids, _) = setUp()
      val round = Round(None, 0, Some("List"), contest.getId, active = true)
      val source = draft(round, jurors.head, ids)
      val service = TestRoundServices.roundService()
      val (waited, free, created) = imagesFreeWhile(
        implicit s => sql"SELECT id FROM users WHERE id = ${jurors.last.getId} FOR UPDATE".map(_.long(1)).single(): Unit,
        () => service.submit(round, jurors.map(_.getId), createdBy = Some(jurors.head.getId), review = true,
          checkedSource = Some(source), explicitSource = Some("list")): Unit,
        ids)
      (waited === "LOCK WAIT") and (free must beTrue) and (created must beTrue)
    }
  }
}
