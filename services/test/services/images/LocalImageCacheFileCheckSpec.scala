package services
package images

import db.scalikejdbc._
import org.specs2.specification.AfterAll
import scalikejdbc._
import services.imports.{CommonsFileCheck, DeletedFiles, FakeCommonsSource, FakeFile}
import testkit.{ScopedDbSpec, TestData, Unique}

import java.nio.file.Files
import javax.imageio.ImageIO
import scala.concurrent.Await
import scala.concurrent.duration._
import scala.util.Try

/** The thumbnail download job asks Commons ([[CommonsFileCheck]]) about the files whose
  * thumbnails Wikimedia doesn't have. Wikimedia is a local server ([[FakeWikimedia]]);
  * Commons is a fake.
  */
class LocalImageCacheFileCheckSpec
    extends ScopedDbSpec with FakeWikimedia with AfterAll {

  override def afterAll(): Unit = stopWikimedia()

  "the thumbnail download job" should {

    "download a renamed file under its new name, a re-uploaded one for its new size, and count deleted files apart from the errors" in {
      val Seq(p1, p2, p3, p4, p5) = Unique.pageIds(5)
      // the renamed file's names its own (`<name>_<n>`): a rename keeps the former title (image_renames' key)
      val n = Unique.next()
      val old = commonsImage(p1, s"Old_name_$n")
      val deleted = commonsImage(p2, "Gone")
      val failing = commonsImage(p3, "Same")
      val broken = commonsImage(p4, "Error_file")
      val again = commonsImage(p5, "Reuploaded_file")
      TestData.insertImages(Seq(old, deleted, failing, broken, again))
      val source = new FakeCommonsSource(Seq(renamed(old, s"New_name_$n"), failing, reuploaded(again)).map(FakeFile(_)))
      val check = new CommonsFileCheck(source, batchWindow = 20.millis)
      val cache = new LocalImageCacheService(thumbsConfig(), system, Some(check))

      Await.result(cache.runDownload(1L, Seq(old, deleted, failing, broken, again)), 30.seconds)
      check.stop()

      val progress = cache.progress(1L)
      (progress.done, progress.renamed, progress.deleted, progress.errors, progress.running) === (5, 1, 1, 2, false)
      ImageJdbc.findById(old.pageId).map(_.title) must beSome(s"File:New name $n.jpg")
      ImageJdbc.findById(again.pageId).map(_.width) must beSome(8000)
      val written = Seq(old, deleted, failing, broken, again).map(_.pageId)
      sql"SELECT page_id FROM images WHERE deleted_at IS NOT NULL AND page_id IN ($written)".map(_.long(1)).list() ===
        List(deleted.pageId)
      // the four 404s, one at a time, and whether the absent one is missing; not the 500
      source.detailCalls.get === 5
    }

    "replace the cached sizes of a file uploaded again under its name, not keep the old version's" in {
      val old = commonsImage(Unique.pageIds(1).head, "Reuploaded_cached")
      TestData.insertImages(Seq(old))
      val check = new CommonsFileCheck(new FakeCommonsSource(Seq(FakeFile(reuploaded(old)))), batchWindow = 20.millis)
      val cache = new LocalImageCacheService(thumbsConfig(), system, Some(check))
      Await.result(cache.unusedSizesCleanedUp, 10.seconds)
      val stale = cache.localFile(old, 333) // a size of the new version too
      stale.getParentFile.mkdirs()
      Files.write(stale.toPath, "the old version".getBytes)
      Await.result(cache.initRegistry(), 10.seconds)

      Await.result(cache.runDownload(1L, Seq(old)), 30.seconds)
      check.stop()

      val deadline = System.currentTimeMillis() + 5000
      def decodes = Try(ImageIO.read(stale)).toOption.exists(_ != null)
      while (!decodes && System.currentTimeMillis() < deadline) Thread.sleep(20)
      decodes must beTrue
    }
  }

  "the contest's images" should {
    "leave out the files deleted on Commons, in the list and the count" in {
      val contest = newContest()
      val Seq(kept, gone) = Unique.pageIds(2)
      val images = Seq(commonsImage(kept, "Kept"), commonsImage(gone, "Gone"))
      TestData.addContestFiles(contest.getId, images)
      DB.localTx(implicit s => DeletedFiles.markDeleted(Seq(gone)))
      ImageJdbc.findByContestId(contest.getId).map(_.pageId) === List(kept)
      ImageJdbc.countByContest(contestDao.findById(contest.getId).get) === 1L
    }
  }
}
