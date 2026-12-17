package testkit

import db.scalikejdbc.{Round, SharedTestDb}
import org.intracer.wmua.Image
import org.intracer.wmua.cmd.DistributeImages
import play.api.Application
import services.RoundService
import services.imports.{CommonsFileCheck, CommonsSource, FakeCommonsSource, FakeFile, FakeMonumentListSource, FileCheck,
  MonumentListSource, MwCommonsSource, MwMonumentListSource}
import testkit.SharedWikimedia.Fakes

import scala.concurrent.Await
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._

/** The shared app's Commons as each example sets it (testing practices §2.6): the shared app's sources
  * are [[SharedWikimedia]]'s, the app's services answer from the example's fakes, and the cleanup before
  * each example resets them and the app's caches of their answers.
  */
class SharedWikimediaSpec extends AppDbSpec {

  /** A Commons file, as stored. */
  private val file = Image(501L, "File:Wired.jpg", Some("https://upload.wikimedia.org/wikipedia/commons/a/ab/Wired.jpg"),
    None, 1000, 800)

  /** Another Commons file, as stored. */
  private val other = Image(502L, "File:Other.jpg", Some("https://upload.wikimedia.org/wikipedia/commons/c/cd/Other.jpg"),
    None, 1000, 800)

  private val category = "Category:Wired"

  private def commonsOf(app: Application) = app.injector.instanceOf[CommonsSource]

  /** The swappable source's delegate now, as an instance of the app's or a fake. */
  private def commonsDelegate(app: Application) = commonsOf(app) match {
    case s: SwappableCommonsSource => Some(s.delegate)
    case _                         => None
  }

  private def listsDelegate(app: Application) = app.injector.instanceOf[MonumentListSource] match {
    case s: SwappableMonumentListSource => Some(s.delegate)
    case _                              => None
  }

  /** What Commons says of `file` through the app's file check. */
  private def fileCheck(app: Application): FileCheck =
    Await.result(app.injector.instanceOf[CommonsFileCheck].check(file, 10.seconds), 15.seconds)

  /** "Count new files" of a round whose category rule is [[category]], over the contest's files 501-503. */
  private def newFilesInCategory(app: Application): Long = {
    val contest = TestData.createContest()
    TestData.addToContestCategory(contest.getId, TestData.createFiles(Seq(501L, 502L, 503L))(_ => "01-101-0001"))
    val round = Round.create(Round(None, 1, Some("Wired"), contest.getId, category = Some(category), active = true))
    app.injector.instanceOf[RoundService].newFilesCount(round.getId)
  }

  private def categoryFiles(ids: Long*): Option[String] => Iterable[Long] = {
    case Some(`category`) => ids
    case _                => Nil
  }

  "the shared app's Wikimedia" should {

    "be the swappable sources, the app's own when no example set fakes" in testDbApp { implicit app =>
      (commonsOf(app) must beAnInstanceOf[SwappableCommonsSource]) and
        (commonsDelegate(app) must beSome(beAnInstanceOf[MwCommonsSource])) and
        (listsDelegate(app) must beSome(beAnInstanceOf[MwMonumentListSource])) and
        (app.injector.instanceOf[DistributeImages] must beAnInstanceOf[SwappableDistributeImages]) and
        (SharedWikimedia.fakes === Fakes())
    }

    "answer the app's services from the example's fakes" in {
      val commons = new FakeCommonsSource(Seq(FakeFile(file)))
      val lists = new FakeMonumentListSource()
      testDbAppFaking(Fakes.commons(commons).withMonumentLists(lists).withCategoryFiles(categoryFiles(501L, 502L))) {
        implicit app =>
          (fileCheck(app) === FileCheck.Unchanged) and (commons.detailCalls.get === 1) and
            (newFilesInCategory(app) === 2L) and
            (commonsDelegate(app) must beSome(be_==(commons: CommonsSource))) and
            (listsDelegate(app) must beSome(be_==(lists: MonumentListSource)))
      }
    }

    "be reset by the cleanup to the app's own" in {
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(Nil)).withMonumentLists(new FakeMonumentListSource())
          .withCategoryFiles(categoryFiles(501L))) { implicit app =>
        SharedTestDb.truncateAll()
        (SharedWikimedia.fakes === Fakes()) and (commonsDelegate(app) must beSome(beAnInstanceOf[MwCommonsSource])) and
          (listsDelegate(app) must beSome(beAnInstanceOf[MwMonumentListSource]))
      }
    }

    "have the file checks' answers forgotten by the cleanup" in {
      val before = new FakeCommonsSource(Seq(FakeFile(file)))
      // Commons has the file at another size now
      val after = new FakeCommonsSource(Seq(FakeFile(file.copy(width = 2000, height = 1600))))
      testDbAppFaking(Fakes.commons(before)) { implicit app =>
        val first = fileCheck(app)
        SharedTestDb.truncateAll()
        SharedWikimedia.set(Fakes.commons(after))
        // a kept answer would be the first one, Unchanged, without asking
        (first === FileCheck.Unchanged) and (fileCheck(app) must beAnInstanceOf[FileCheck.Changed]) and
          (after.detailCalls.get === 1)
      }
    }

    "have a file check still waiting for its batch dropped by the cleanup, never asking the next fake" in {
      val before = new FakeCommonsSource(Seq(FakeFile(file)))
      val asked = new java.util.concurrent.ConcurrentLinkedQueue[Long]()
      // Commons has 501 at another size now: a check of it would store that size
      val after = new FakeCommonsSource(Seq(FakeFile(file.copy(width = 2000, height = 1600)), FakeFile(other))) {
        override def files(pageIds: Seq[Long], info: Boolean, text: Boolean): Seq[org.scalawiki.dto.Page] = {
          pageIds.foreach(asked.add)
          super.files(pageIds, info, text)
        }
      }
      testDbAppFaking(Fakes.commons(before)) { implicit app =>
        val checks = app.injector.instanceOf[CommonsFileCheck]
        // Unknown at once; the check itself waits for the batch window (200 ms)
        val left = Await.result(checks.check(file, 1.milli), 5.seconds)
        SharedTestDb.truncateAll()
        SharedWikimedia.set(Fakes.commons(after))
        TestData.createFiles(Seq(501L))(_ => "01-101-0001")
        // the next example's check, in the next batch: one that kept 501 would ask for it too and store its size
        val next = Await.result(checks.check(other, 10.seconds), 15.seconds)
        (left === FileCheck.Unknown) and (next === FileCheck.Unchanged) and
          (asked.asScala.toSeq === Seq(other.pageId)) and
          (imageDao.findByPageIds(Seq(501L)).get(501L).map(_.width) must beSome(640))
      }
    }

    "have the category files of Count new files forgotten by the cleanup" in {
      testDbAppFaking(Fakes.offline.withCategoryFiles(categoryFiles(501L, 502L))) { implicit app =>
        val first = newFilesInCategory(app)
        SharedTestDb.truncateAll()
        SharedWikimedia.set(Fakes.offline.withCategoryFiles(categoryFiles(503L)))
        // kept files would count 2 again
        (first === 2L) and (newFilesInCategory(app) === 1L)
      }
    }

    "leave no fake of one example to the next" in {
      testDbAppFaking(Fakes.offline) { implicit app =>
        commonsDelegate(app) must beSome(beAnInstanceOf[FakeCommonsSource])
      }
    }

    "be the app's own in the next example" in testDbApp { implicit app =>
      (SharedWikimedia.fakes === Fakes()) and (commonsDelegate(app) must beSome(beAnInstanceOf[MwCommonsSource])) and
        (listsDelegate(app) must beSome(beAnInstanceOf[MwMonumentListSource]))
    }

    "not reach the apps of their own, which keep the app's binding or their override" in {
      val fake = new FakeCommonsSource(Nil)
      testDbAppWith(play.api.inject.bind[CommonsSource].toInstance(fake)) { implicit app =>
        commonsOf(app) must be(fake)
      } and testDbAppWith() { implicit app =>
        commonsOf(app) must beAnInstanceOf[MwCommonsSource]
      }
    }
  }
}
