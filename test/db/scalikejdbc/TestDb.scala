package db.scalikejdbc

import org.intracer.wmua.{ContestJury, Image}
import scalikejdbc.{AutoSession, DBSession, scalikejdbcSQLInterpolationImplicitDef}
import testkit.{TestData, Unique}

import java.time.ZonedDateTime

/** The session of a helper that takes numeric varargs: the caller's implicit DBSession, else AutoSession.
  * Not a default argument (`(implicit session: DBSession = AutoSession)`): Scala 2.13.18 miscompiles a
  * single Int literal passed to `Long*` when a later list's default is used, so `createContests(10)`
  * would hold a boxed Integer and throw ClassCastException (dependencies practices §1.2b).
  */
final class SessionOrAuto(val session: DBSession) extends AnyVal

object SessionOrAuto extends SessionOrAutoFallback {
  implicit def inScope(implicit session: DBSession): SessionOrAuto = new SessionOrAuto(session)
}

trait SessionOrAutoFallback {
  implicit val auto: SessionOrAuto = new SessionOrAuto(AutoSession)
}

/** Shared DAO accessors and test-data helpers.
  *  DB lifecycle is handled by AutoRollbackDb / AutoRollbackMunitDb
  *  (which call SharedTestDb.init() before tests run).
  *
  *  Helpers accept implicit DBSession (default: AutoSession) so that
  *  when called inside a transaction context (AutoRollback test) all
  *  inserts participate in the transaction and are rolled back.
  */
trait TestDb {

  val contestDao: ContestJuryJdbc.type = ContestJuryJdbc
  val imageDao: ImageJdbc.type = ImageJdbc
  val monumentDao: MonumentJdbc.type = MonumentJdbc
  val roundDao: Round.type = Round
  val selectionDao: VoteJdbc.type = VoteJdbc
  val userDao: User.type = User
  val userContestDao: UserContestJdbc.type = UserContestJdbc

  def now: ZonedDateTime = TestDb.now

  /** Inserts a minimal image for each page id that has none yet: a vote row needs
    * its image (foreign key vote_page_id_fk), so a test inserting vote rows of
    * its own inserts their images first.
    */
  def insertImagesFor(pageIds: Long*)(implicit in: SessionOrAuto): Unit = {
    implicit val session: DBSession = in.session
    val ids = pageIds.distinct
    val existing =
      if (ids.isEmpty) Set.empty[Long]
      else sql"SELECT page_id FROM images WHERE page_id IN ($ids)".map(_.long(1)).list().toSet
    val missing = ids.filterNot(existing.contains)
    if (missing.nonEmpty)
      TestData.insertImages(missing.map(id => Image(id, s"File:Image$id.jpg", None, None, 640, 480, None)))
  }

  /** A contest of one country with its source and own category, as [[createContests]] makes them, with the id the
    * database assigns: named `contest-<n>` ([[testkit.Unique]]), of 2026 (testing practices §1.9a).
    */
  def newContest()(implicit in: SessionOrAuto): ContestJury = newContests(1).head

  /** `count` contests as [[newContest]] makes them, in order. */
  def newContests(count: Int)(implicit in: SessionOrAuto): Seq[ContestJury] = {
    implicit val session: DBSession = in.session
    (1 to count).map { _ =>
      val contest = TestData.insertContest(None, s"contest${Unique.tag()}", 2026, TestDb.Country)
      TestDb.setSource(contest.getId, Some(s"Images from ${contest.name}"))
      contest
    }
  }

  /** Contests of the ids given, each `contest<id>` of the year 2000 + id: the fixed ids the specs not yet moved to
    * [[newContests]] pass (contest 10, 20); a new fixture takes [[newContests]] (testing practices §1.9a).
    */
  def createContests(contestIds: Long*)(implicit in: SessionOrAuto): Seq[ContestJury] = {
    implicit val session: DBSession = in.session
    contestIds.map { id =>
      // a contest of one country (a real one without regions in scalawiki, so its regions are named
      // by their ids): "country10" would make every test contest international
      // (services.places.PlaceScheme.byCountries), with countries for places
      val contest = TestData.insertContest(Some(id), s"contest$id", 2000 + id.toInt, TestDb.Country)
      TestDb.setSource(id, Some(s"Images from ${contest.name}"))
      contest
    }
  }

  /** An account of the contest named `fullname<i>`, its email `email<i>-<n>` ([[testkit.Unique]]): one no other
    * example has (`users.email` is unique, testing practices §1.9a).
    */
  def contestUser(i: Long, role: String = "jury")(implicit contest: ContestJury): User =
    User(
      s"fullname$i", s"email$i${Unique.tag()}", None, Set(role),
      Some("password hash"), contest.id, Some("en"),
      Some(TestDb.now)
    )

  def createUsers(userIndexes: Seq[Int])(
      implicit
      contest: ContestJury,
      session: DBSession,
      d: DummyImplicit
  ): Seq[User] = createUsers(userIndexes: _*)

  def createUsers(userIndexes: Int*)(
      implicit
      contest: ContestJury,
      session: DBSession
  ): Seq[User] = createUsers("jury", userIndexes: _*)

  def createUsers(role: String, userIndexes: Seq[Int])(
      implicit
      contest: ContestJury,
      session: DBSession,
      d: DummyImplicit
  ): Seq[User] = createUsers(role, userIndexes: _*)

  def createUsers(role: String, userIndexes: Int*)(
      implicit
      contest: ContestJury,
      session: DBSession = AutoSession
  ): Seq[User] =
    userIndexes.map(i => contestUser(i, role)).map(TestData.createAccountIn(_))
}

object TestDb {
  def now: ZonedDateTime = ZonedDateTime.now.withNano(0)

  /** The test contests' country ([[TestDb.createContests]]): one real country, without regions in scalawiki. */
  val Country = "Andorra"

  /** Sets the contest's source and gives it its own category, as its first import does (the test
    * contests' files are in their category; setImagesSource sets the source's text only).
    * @return the category's id
    */
  def setSource(contestId: Long, source: Option[String])(implicit session: DBSession = AutoSession): Long = {
    TestData.setContestSource(contestId, source)
    val categoryId = TestData.findOrInsertCategory(_root_.services.ImageService.ownCategory(contestId))
    TestData.setContestCategory(contestId, categoryId)
    categoryId
  }
}
