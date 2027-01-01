package db.scalikejdbc
package image

import testkit.ScopedRollbackDbSpec
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury.Image

class ImageJdbcSpec extends ScopedRollbackDbSpec {

  "findByFilename" should {
    "return the image whose title matches File:filename" in AutoRollbackDb { implicit session =>
      val name = s"${Unique.name("Corallus")}.jpg"
      val img = Image(pageId = Unique.pageIds(1).head, title = s"File:$name",
        url = Some(s"https://upload.wikimedia.org/wikipedia/commons/a/ab/$name"),
        width = 800, height = 600)
      TestData.insertImages(Seq(img))

      val found = ImageJdbc.findByFilename(name)
      found must beSome
      found.get.title mustEqual s"File:$name"
    }

    "return None when no image with that filename exists" in AutoRollbackDb { implicit session =>
      ImageJdbc.findByFilename("nosuchfile.jpg") must beNone
    }
  }

  "deletedOnCommons" should {
    "list the files marked deleted on Commons, with their sizes, and not the others" in AutoRollbackDb {
      implicit session =>
        val Seq(gone, kept) = Unique.pageIds(2)
        def image(id: Long, base: String) = {
          val name = s"${Unique.name(base)}.jpg"
          Image(pageId = id, title = s"File:$name",
            url = Some(s"https://upload.wikimedia.org/wikipedia/commons/a/ab/$name"),
            width = 4000, height = 3000)
        }
        TestData.insertImages(Seq(image(gone, "Deleted"), image(kept, "Kept")))
        ImageJdbc.setDeleted(Seq(gone))
        val listed = ImageJdbc.deletedOnCommons().filter(i => i.pageId == gone || i.pageId == kept)
        listed.map(i => (i.pageId, i.width, i.height, i.url.isDefined)) === List((gone, 4000, 3000, true))
    }
  }

  "findForThumbnail" should {
    def image(id: Long, name: String) = Image(pageId = id, title = s"File:$name",
      url = Some(s"https://upload.wikimedia.org/wikipedia/commons/a/ab/$name"), width = 800, height = 600)

    /** The example's own file name `<base> <n>.jpg` ([[Unique.name]]): the titles and former titles are keys. */
    def named(base: String): String = s"${Unique.name(base)}.jpg"

    "find the file stored under the name first, then the one renamed from it" in AutoRollbackDb { implicit session =>
      val Seq(p1, p2) = Unique.pageIds(2)
      val (current, former) = (named("Current"), named("Former"))
      TestData.insertImages(Seq(image(p1, current), image(p2, named("Renamed"))))
      ImageJdbc.recordRename(s"File:$current", p2) // a later upload took the name over
      ImageJdbc.recordRename(s"File:$former", p2)

      ImageJdbc.findForThumbnail(current).map(f => (f.image.pageId, f.direct, f.deleted)) must beSome((p1, true, false))
      ImageJdbc.findForThumbnail(former).map(f => (f.image.pageId, f.direct, f.deleted)) must beSome((p2, false, false))
      ImageJdbc.findForThumbnail(named("Unknown")) must beNone
    }

    "find a file deleted on Commons last, for the finished rounds' cached thumbnails" in AutoRollbackDb {
      implicit session =>
        val Seq(p1, p2, p3) = Unique.pageIds(3)
        val (gone, reused) = (named("Gone"), named("Reused"))
        TestData.insertImages(Seq(image(p1, gone), image(p2, reused), image(p3, reused)))
        ImageJdbc.setDeleted(Seq(p1, p2)) // the third is a later upload under the second's name

        ImageJdbc.findByFilename(gone) must beNone
        ImageJdbc.findForThumbnail(gone).map(f => (f.image.pageId, f.direct, f.deleted)) must beSome((p1, true, true))
        ImageJdbc.findForThumbnail(reused).map(_.image.pageId) must beSome(p3)
    }

    "tell former names apart by case, as Commons does" in AutoRollbackDb { implicit session =>
      val Seq(p1, p2) = Unique.pageIds(2)
      TestData.insertImages(Seq(image(p1, named("A")), image(p2, named("B"))))
      // one name, in two cases
      val n = Unique.next()
      ImageJdbc.recordRename(s"File:Foo bar $n.jpg", p1)
      ImageJdbc.recordRename(s"File:Foo Bar $n.jpg", p2)

      ImageJdbc.findForThumbnail(s"Foo bar $n.jpg").map(_.image.pageId) must beSome(p1)
      ImageJdbc.findForThumbnail(s"Foo Bar $n.jpg").map(_.image.pageId) must beSome(p2)
    }
  }
}
