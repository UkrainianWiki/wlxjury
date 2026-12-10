package services

import db.scalikejdbc._
import org.intracer.wmua.{ContestJury, Image}
import org.specs2.mutable.Specification
import org.specs2.specification.{BeforeAll, BeforeEach}
import scalikejdbc._

/** A new round's number is the number of its contest's rounds plus one (`RoundService.insert`,
  * `Round.countByContest`), whoever their jurors are.
  *
  * The `Round` mapper has a default has-many association, its jurors (`Round.usersRef`: `round_user` and
  * `users`), registered once that lazy value is read: the tests' set-up reads it (`SharedTestDb`), the
  * application doesn't. The ORM's `countBy` adds a registered association's joins to its `count(1)`, which
  * then counts a row per juror of each round: with it, the round after one of five jurors was numbered 6.
  */
class RoundNumberSpec extends Specification with TestDb with BeforeAll with BeforeEach {

  sequential

  override def beforeAll(): Unit = {
    SharedTestDb.init()
    // the jurors' association registered, as for any reader of `round.users`: the count must not depend on it
    Round.usersRef
  }
  override protected def before: Any = SharedTestDb.truncateAll()

  private lazy val service = TestRoundServices.roundService()

  private def contestWithFiles(id: Long): ContestJury = {
    val contest = createContests(id).head
    val images = (1 to 6).map(i => Image(id * 100 + i, s"File:Image$id-$i.jpg", None, None, 640, 480, None))
    imageDao.batchInsert(images)
    CategoryLinkJdbc.addToCategory(contestDao.findById(contest.getId).get.categoryId.get, images)
    contest
  }

  private def jurors(contest: ContestJury, indexes: Int*): Seq[Long] =
    createUsers("jury", indexes: _*)(contest, AutoSession).map(_.getId)

  private def create(contest: ContestJury, name: String, jurorIds: Seq[Long]): Round =
    service.createNewRound(Round(None, 0, Some(name), contest.getId, distribution = 1, active = true), jurorIds)

  /** The statements `body` runs, as ScalikeJDBC reports them. */
  private def statements[T](body: => T): (T, Seq[String]) = {
    val seen = scala.collection.mutable.Buffer.empty[String]
    val previous = GlobalSettings.queryCompletionListener
    GlobalSettings.queryCompletionListener = (sql, params, ms) => { seen.synchronized(seen += sql); previous(sql, params, ms) }
    try (body, seen.synchronized(seen.toList))
    finally GlobalSettings.queryCompletionListener = previous
  }

  "a new round's number" should {

    "be 1, 2 and 3 for a contest's first three rounds, the first one with five jurors" in {
      val contest = contestWithFiles(10)
      val five = jurors(contest, 1, 2, 3, 4, 5)
      val first = create(contest, "First", five)
      RoundUser.byRoundId(first.getId).size === 5
      val second = create(contest, "Second", five.take(3))
      val third = create(contest, "Third", five.take(1))
      Seq(first, second, third).map(_.number) === Seq(1L, 2L, 3L)
    }

    "count the rounds of its own contest only" in {
      val (a, b) = (contestWithFiles(10), contestWithFiles(20))
      val ofA = jurors(a, 1, 2, 3)
      val ofB = jurors(b, 4, 5)
      create(a, "A1", ofA)
      create(a, "A2", ofA)
      create(b, "B1", ofB).number === 1L
      create(a, "A3", ofA).number === 3L
      create(b, "B2", ofB).number === 2L
    }

    "not be reused: a round with deleted_at set still counts" in {
      val contest = contestWithFiles(10)
      val two = jurors(contest, 1, 2)
      create(contest, "First", two)
      val second = create(contest, "Second", two)
      DB.autoCommit(implicit s => sql"UPDATE round SET deleted_at = NOW() WHERE id = ${second.getId}".update())
      create(contest, "Third", two).number === 3L
    }
  }

  "Round.countByContest" should {

    "count the contest's rounds in one statement that joins nothing" in {
      val contest = contestWithFiles(10)
      val four = jurors(contest, 1, 2, 3, 4)
      create(contest, "First", four)
      create(contest, "Second", four)
      val (count, ran) = statements(Round.countByContest(contest.getId))
      // printed for the run's log: the statement as it is sent
      println(s"RoundNumberSpec: Round.countByContest = $count by: ${ran.mkString(" ;; ")}")
      (ran must haveSize(1)) and (ran.head.toLowerCase must not(contain("join"))) and (count === 2L)
    }

    "be 0 for a contest without rounds" in {
      val contest = contestWithFiles(10)
      Round.countByContest(contest.getId) === 0L
    }
  }
}
