package db.scalikejdbc
package image

import org.intracer.wmua.Image
import testkit.RollbackDbSpec
import testkit.TestData
import testkit.Unique

class ImageJdbcSpec extends RollbackDbSpec {

  "findByFilename" should {
    "return the image whose title matches File:filename" in new AutoRollbackDb {
      val img = Image(pageId = Unique.pageIds(1).head, title = "File:Corallus.jpg",
        url = Some("https://upload.wikimedia.org/wikipedia/commons/a/ab/Corallus.jpg"),
        width = 800, height = 600)
      TestData.insertImages(Seq(img))

      val found = ImageJdbc.findByFilename("Corallus.jpg")
      found must beSome
      found.get.title mustEqual "File:Corallus.jpg"
    }

    "return None when no image with that filename exists" in new AutoRollbackDb {
      ImageJdbc.findByFilename("nosuchfile.jpg") must beNone
    }
  }

  "findForThumbnail" should {
    def image(id: Long, name: String) = Image(pageId = id, title = s"File:$name",
      url = Some(s"https://upload.wikimedia.org/wikipedia/commons/a/ab/$name"), width = 800, height = 600)

    "find the file stored under the name first, then the one renamed from it" in new AutoRollbackDb {
      val Seq(p1, p2) = Unique.pageIds(2)
      TestData.insertImages(Seq(image(p1, "Current.jpg"), image(p2, "Renamed.jpg")))
      ImageJdbc.recordRename("File:Current.jpg", p2) // a later upload took the name over
      ImageJdbc.recordRename("File:Former.jpg", p2)

      ImageJdbc.findForThumbnail("Current.jpg").map { case (i, direct) => (i.pageId, direct) } must beSome((p1, true))
      ImageJdbc.findForThumbnail("Former.jpg").map { case (i, direct) => (i.pageId, direct) } must beSome((p2, false))
      ImageJdbc.findForThumbnail("Unknown.jpg") must beNone
    }

    "find a file deleted on Commons last, for the finished rounds' cached thumbnails" in new AutoRollbackDb {
      val Seq(p1, p2, p3) = Unique.pageIds(3)
      TestData.insertImages(Seq(image(p1, "Gone.jpg"), image(p2, "Reused.jpg"), image(p3, "Reused.jpg")))
      ImageJdbc.setDeleted(Seq(p1, p2)) // the third is a later upload under the second's name

      ImageJdbc.findByFilename("Gone.jpg") must beNone
      ImageJdbc.findForThumbnail("Gone.jpg").map { case (i, direct) => (i.pageId, direct) } must beSome((p1, true))
      ImageJdbc.findForThumbnail("Reused.jpg").map(_._1.pageId) must beSome(p3)
    }

    "tell former names apart by case, as Commons does" in new AutoRollbackDb {
      val Seq(p1, p2) = Unique.pageIds(2)
      TestData.insertImages(Seq(image(p1, "A.jpg"), image(p2, "B.jpg")))
      ImageJdbc.recordRename("File:Foo bar.jpg", p1)
      ImageJdbc.recordRename("File:Foo Bar.jpg", p2)

      ImageJdbc.findForThumbnail("Foo bar.jpg").map(_._1.pageId) must beSome(p1)
      ImageJdbc.findForThumbnail("Foo Bar.jpg").map(_._1.pageId) must beSome(p2)
    }
  }
}
