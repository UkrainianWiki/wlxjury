package services.imports

import db.scalikejdbc._
import org.scalawiki.dto.Page
import scalikejdbc._
import testkit.ScopedDbSpec
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury.{ContestJury, Image}

import java.time.ZonedDateTime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicLong
import scala.concurrent.duration._
import scala.concurrent.{Await, Future}

/** [[CommonsFileCheck]] against the test database and a fake Commons. It writes in its own
  * transactions, so the tests commit their data, each on its own rows (testing practices §2.1a).
  */
class CommonsFileCheckSpec extends ScopedDbSpec {

  /** A file of a page id of its own ([[Unique.pageIds]]), named `<name>_<page id>` ([[nameOf]]): the titles are
    * keys (a file is found by its name), the example's own beside other specs.
    */
  private def stored(name: String): Image = {
    val id = Unique.pageIds(1).head
    val file = nameOf(name, id)
    Image(id, s"File:$file.jpg", Some(s"https://upload.wikimedia.org/wikipedia/commons/a/ab/$file.jpg"), None,
      800, 600, Some(s"07-101-000$id"), Some(s"Description $id"), Some(s"Author $id"), Some(1000), Some("image/jpeg"),
      Some("BITMAP"))
  }

  /** The name of the example's file `name` of page id `id`. */
  private def nameOf(name: String, id: Long): String = s"${name}_$id"

  /** The image renamed to `name`, the example's own ([[nameOf]] of its page id). */
  private def renamedTo(image: Image, name: String) =
    image.copy(title = s"File:${nameOf(name, image.pageId)}.jpg",
      url = Some(s"https://upload.wikimedia.org/wikipedia/commons/c/cd/${nameOf(name, image.pageId)}.jpg"),
      monumentId = None, description = None, author = None)

  /** The images, each voted on by two jurors in two rounds. Returns the round ids. */
  private def setUp(images: Image*): Seq[Long] = {
    implicit val contest: ContestJury = newContest()
    val rounds = (1 to 2).map(n =>
      TestData.insertRound(Round(None, n, None, contest.getId, createdAt = now, active = true)).getId)
    val jurors = createUsers("jury", 1, 2).map(_.getId)
    TestData.insertImages(images)
    for (img <- images; r <- rounds; j <- jurors)
      TestData.insertVote(img.pageId, rate = 1, juryId = j, roundId = r, monumentId = img.monumentId)
    rounds
  }

  private def selectionRows(table: String, pageId: Long): Int =
    SQL(s"SELECT COUNT(*) FROM $table WHERE page_id = ?").bind(pageId).map(_.int(1)).single().getOrElse(0)

  private def deletedAt(pageId: Long): Option[ZonedDateTime] =
    sql"SELECT deleted_at FROM images WHERE page_id = $pageId".map(_.zonedDateTimeOpt(1)).single().flatten

  private def await[A](f: Future[A]): A = Await.result(f, 10.seconds)

  private def mkCheck(source: CommonsSource, clock: AtomicLong = new AtomicLong(0)) =
    new CommonsFileCheck(source, batchWindow = 20.millis, cooldown = 1.hour, retryAfterError = 5.minutes,
      now = () => clock.get())

  "CommonsFileCheck" should {

    "store a new version of a file under the same name" in {
      val old = stored("File")
      setUp(old)
      val check = mkCheck(new FakeCommonsSource(Seq(FakeFile(old.copy(width = 1600, height = 1200, size = Some(2000))))))

      await(check.check(old)) must beLike { case FileCheck.Changed(image) => image.width === 1600 }
      check.stop()
      ImageJdbc.findById(old.pageId).map(i => (i.width, i.size)) must beSome((1600, Some(2000)))
    }

    "not ask about a file that isn't on Commons" in {
      val local = stored("Local").copy(url = Some("https://upload.wikimedia.org/wikipedia/uk/a/ab/Local.jpg"))
      setUp(local)
      val source = new FakeCommonsSource(Nil)
      val check = mkCheck(source)

      await(check.check(local)) === FileCheck.Unknown
      check.stop()
      source.detailCalls.get === 0
      deletedAt(local.pageId) must beNone
    }

    "answer Unknown when Commons is slow, and the answer once it comes" in {
      val same = stored("Same")
      setUp(same)
      val release = new CountDownLatch(1)
      val slow = new FakeCommonsSource(Seq(FakeFile(same))) {
        override def files(pageIds: Seq[Long], info: Boolean, text: Boolean): Seq[Page] = {
          release.await()
          super.files(pageIds, info, text)
        }
      }
      val check = mkCheck(slow)

      await(check.check(same, within = 100.millis)) === FileCheck.Unknown
      release.countDown()
      await(check.check(same, within = 10.seconds)) === FileCheck.Unchanged
      check.stop()
      slow.detailCalls.get === 1
    }

    "answer Unknown to the checks still waiting when it stops" in {
      val same = stored("Same")
      setUp(same)
      val started = new CountDownLatch(1)
      val blocked = new FakeCommonsSource(Seq(FakeFile(same))) {
        override def files(pageIds: Seq[Long], info: Boolean, text: Boolean): Seq[Page] = {
          started.countDown()
          Thread.sleep(60000) // interrupted by stop
          super.files(pageIds, info, text)
        }
      }
      val check = mkCheck(blocked)
      val waiting = check.check(same, within = 1.minute)
      // stopped whatever fails here: it interrupts the blocked request
      try started.await(10, SECONDS) must beTrue // the request has started
      finally check.stop()
      await(waiting) === FileCheck.Unknown
      await(check.check(same)) === FileCheck.Unknown
    }

    "answer the checks still waiting for their batch Unknown, unasked, when it forgets its answers" in {
      val one = stored("One")
      setUp(one)
      // Commons has it at another size: a check that asked would store that
      val source = new FakeCommonsSource(Seq(FakeFile(one.copy(width = 2000))))
      // a batch window no example outlasts: the check stays queued until forget, whatever the pauses
      val check = new CommonsFileCheck(source, batchWindow = 1.hour)
      try {
        val waiting = check.check(one, within = 1.minute)
        val queued = check.pendingCount
        check.forget()
        (queued === 1) and (check.pendingCount === 0) and (await(waiting) === FileCheck.Unknown) and
          (source.detailCalls.get === 0) and (check.answerCount === 0)
      } finally check.stop()
    }

    "keep no more answers than its limit" in {
      val images = (1 to 3).map(n => stored(s"File$n"))
      setUp(images: _*)
      val check = new CommonsFileCheck(new FakeCommonsSource(images.map(FakeFile(_))), batchWindow = 20.millis,
        maxAnswers = 2)

      images.foreach(i => await(check.check(i)))
      check.stop()
      check.answerCount must beLessThanOrEqualTo(2)
    }

    "store a renamed file's new title and url, keeping what came from its page text" in {
      val old = stored("Old_name")
      setUp(old)
      val check = mkCheck(new FakeCommonsSource(Seq(FakeFile(renamedTo(old, "New_name")))))

      val result = await(check.check(old))
      check.stop()

      val (oldName, newName) = (s"Old_name_${old.pageId}", s"New_name_${old.pageId}")
      result must beLike { case FileCheck.Renamed(image) => image.title === s"File:$newName.jpg" }
      val now = ImageJdbc.findById(old.pageId).get
      (now.title, now.url) === (s"File:$newName.jpg",
        Some(s"https://upload.wikimedia.org/wikipedia/commons/c/cd/$newName.jpg"))
      (now.monumentId, now.description, now.author) === (old.monumentId, old.description, old.author)
      ImageJdbc.findByFilename(s"$oldName.jpg") must beNone
      ImageJdbc.findByFilename(s"$newName.jpg").map(_.pageId) must beSome(old.pageId)
      ImageJdbc.findRenamed(s"$oldName.jpg").map(_.title) must beSome(s"File:$newName.jpg")
      selectionRows("vote", old.pageId) === 4
    }

    "mark a file Commons no longer has deleted, and move its votes aside" in {
      val gone = stored("Deleted")
      val kept = stored("Kept")
      val rounds = setUp(gone, kept)
      val check = mkCheck(new FakeCommonsSource(Seq(FakeFile(kept))))

      await(check.check(gone)) === FileCheck.Deleted
      check.stop()

      deletedAt(gone.pageId) must beSome
      selectionRows("vote", gone.pageId) === 0
      selectionRows("vote_aside", gone.pageId) === 4
      deletedAt(kept.pageId) must beNone
      selectionRows("vote", kept.pageId) === 4
      ImageJdbc.findByFilename(s"Deleted_${gone.pageId}.jpg") must beNone
      ImageJdbc.imageCountByRounds(rounds) === rounds.map(_ -> 1).toMap
    }

    "change nothing for a file left out of the answer that Commons doesn't say is missing" in {
      val file = stored("File")
      setUp(file)
      val source = new FakeCommonsSource(Seq(FakeFile(file)))
      source.unparsed = Set(file.pageId)
      val check = mkCheck(source)

      await(check.check(file)) === FileCheck.Unknown
      check.stop()

      deletedAt(file.pageId) must beNone
      selectionRows("vote", file.pageId) === 4
      selectionRows("vote_aside", file.pageId) === 0
    }

    "change nothing for a file Commons has as stored" in {
      val same = stored("Same")
      setUp(same)
      val check = mkCheck(new FakeCommonsSource(Seq(FakeFile(same))))

      await(check.check(same)) === FileCheck.Unchanged
      check.stop()

      ImageJdbc.findById(same.pageId).map(_.title) must beSome(s"File:Same_${same.pageId}.jpg")
      deletedAt(same.pageId) must beNone
      selectionRows("vote", same.pageId) === 4
    }

    "change nothing for a file whose url Commons now gives with tracking parameters" in {
      val same = stored("Same")
      setUp(same)
      val tracked = same.copy(url = same.url.map(_ + "?utm_source=commons.wikimedia.org&utm_campaign=index"))
      val check = mkCheck(new FakeCommonsSource(Seq(FakeFile(tracked))))

      await(check.check(same)) === FileCheck.Unchanged
      check.stop()
      ImageJdbc.findById(same.pageId).flatMap(_.url) === same.url
    }

    "ask about the files checked together in one request" in {
      val first = stored("First")
      val images = (1 to 3).map(n => stored(s"File$n"))
      setUp(first +: images: _*)
      val started = new CountDownLatch(1)
      val release = new CountDownLatch(1)
      val source = new FakeCommonsSource((first +: images).map(FakeFile(_))) {
        override def files(pageIds: Seq[Long], info: Boolean, text: Boolean): Seq[Page] = {
          started.countDown()
          release.await()
          super.files(pageIds, info, text)
        }
      }
      val check = mkCheck(source)

      import scala.concurrent.ExecutionContext.Implicits.global
      // the three wait together while the first file's request is held, however long it takes to ask for them: the
      // batch window alone (20 ms) can end between two of them on a busy computer
      try {
        val before = check.check(first, within = 1.minute)
        started.await(10, SECONDS) must beTrue
        val together = images.map(check.check(_, within = 1.minute))
        check.pendingCount === 3
        release.countDown()
        await(before) === FileCheck.Unchanged
        await(Future.sequence(together)) === Seq.fill(3)(FileCheck.Unchanged)
        source.detailCalls.get === 2
      } finally check.stop()
    }

    "give the last answer within the cooldown, and ask again after it" in {
      val same = stored("Same")
      setUp(same)
      val source = new FakeCommonsSource(Seq(FakeFile(same)))
      val clock = new AtomicLong(0)
      val check = mkCheck(source, clock)

      await(check.check(same)) === FileCheck.Unchanged
      clock.set(59.minutes.toMillis)
      await(check.check(same)) === FileCheck.Unchanged
      source.detailCalls.get === 1

      clock.set(61.minutes.toMillis)
      await(check.check(same)) === FileCheck.Unchanged
      check.stop()
      source.detailCalls.get === 2
    }

    "ask again about a deleted file an import has restored since, within the cooldown" in {
      val gone = stored("Deleted")
      setUp(gone)
      val source = new FakeCommonsSource(Nil)
      val check = mkCheck(source)

      await(check.check(gone)) === FileCheck.Deleted
      await(check.check(gone)) === FileCheck.Deleted // a request that read it before the mark
      source.detailCalls.get === 2 // its info, then whether it is missing

      DB.localTx { implicit s => DeletedFiles.restore(Seq(gone.pageId)) }
      await(check.check(gone)) === FileCheck.Deleted // asked again: Commons still hasn't it
      check.stop()
      source.detailCalls.get === 4
    }

    "answer Unchanged for a rename it stored, and the rename to a request that read the file before" in {
      val old = stored("Old_name")
      setUp(old)
      val source = new FakeCommonsSource(Seq(FakeFile(renamedTo(old, "New_name"))))
      val check = mkCheck(source)

      val current = await(check.check(old)) match {
        case FileCheck.Renamed(image) => image
        case other                    => sys.error(s"not renamed: $other")
      }
      await(check.check(ImageJdbc.findById(old.pageId).get)) === FileCheck.Unchanged
      await(check.check(old)) === FileCheck.Renamed(current)
      check.stop()
      source.detailCalls.get === 1
    }

    "ask again about a file stored otherwise since, within the cooldown" in {
      val same = stored("Same")
      setUp(same)
      val source = new FakeCommonsSource(Seq(FakeFile(same)))
      val check = mkCheck(source)

      await(check.check(same)) === FileCheck.Unchanged
      await(check.check(same.copy(width = 1600, height = 1200))) must beLike { case FileCheck.Changed(_) => ok }
      check.stop()
      source.detailCalls.get === 2
    }

    "change nothing when Commons can't be asked, and ask again after a while" in {
      val file = stored("File")
      setUp(file)
      val calls = new AtomicLong(0)
      val failing = new FakeCommonsSource(Nil) {
        override def files(pageIds: Seq[Long], info: Boolean, text: Boolean): Seq[Page] = {
          calls.incrementAndGet()
          throw new RuntimeException("Commons is down")
        }
      }
      val clock = new AtomicLong(0)
      val check = mkCheck(failing, clock)

      await(check.check(file)) === FileCheck.Unknown
      deletedAt(file.pageId) must beNone
      selectionRows("vote", file.pageId) === 4

      await(check.check(file)) === FileCheck.Unknown
      calls.get === 1
      clock.set(6.minutes.toMillis)
      await(check.check(file)) === FileCheck.Unknown
      check.stop()
      calls.get === 2
    }
  }
}
