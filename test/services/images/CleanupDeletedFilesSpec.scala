package services
package images

import com.typesafe.config.ConfigFactory
import db.scalikejdbc.ImageJdbc
import org.apache.pekko.actor.ActorSystem
import org.intracer.wmua.Image
import org.specs2.specification.AfterAll
import play.api.Configuration
import testkit.{ScopedDbSpec, TestData, Unique}

import java.nio.file.Files
import scala.concurrent.Await
import scala.concurrent.duration._

/** The image cache's cleanup reads the files deleted on Commons from the database ([[ImageJdbc.deletedOnCommons]]),
  * whose directories it never touches: the read [[LocalImageCacheCleanupSpec]] gives each example instead.
  */
class CleanupDeletedFilesSpec extends ScopedDbSpec with AfterAll {

  private implicit val system: ActorSystem = ActorSystem("CleanupDeletedFilesSpec")

  override def afterAll(): Unit = { val _ = Await.result(system.terminate(), 10.seconds) }

  "the cleanup's files deleted on Commons" should {

    "be those marked deleted in the database, not the others" in {
      val dir = Files.createTempDirectory("cleanup-deleted").toFile
      dir.deleteOnExit()
      val svc = new LocalImageCacheService(
        Configuration(ConfigFactory.parseString(
          s"""wlxjury.thumbs.local-path = "${dir.getAbsolutePath.replace("\\", "/")}"
             |wlxjury.thumbs.wiki-base-url = "http://127.0.0.1:1"
             |""".stripMargin)),
        system)(system.dispatcher)
      val Seq(gone, kept) = Unique.pageIds(2)
      TestData.insertImages(Seq(gone, kept).map(id =>
        Image(id, s"File:Cleanup deleted $id.jpg", Some(s"https://upload.wikimedia.org/wikipedia/commons/a/ab/C$id.jpg"),
          None, 1600, 1200)))
      ImageJdbc.setDeleted(Seq(gone))
      svc.deletedFiles().map(_.pageId).filter(Set(gone, kept)) === Seq(gone)
    }
  }
}
