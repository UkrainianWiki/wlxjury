package services.imports

import db.scalikejdbc.ImageJdbc
import scalikejdbc._
import services.ImageService
import services.TestImportServices
import testkit.ScopedDbSpec
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury.{ContestJury, Image}

/** The author an import stores (`images.author`), as scalawiki determines it: the user the
  * page's author links to, else its text without markup, else the original uploader (not a
  * bot); nobody for an unknown author. For every contest: its page text is fetched whether
  * or not the contest has a monument id template.
  */
class FileAuthorSpec extends ScopedDbSpec {

  private val category = "Category:Images from Wiki Loves Earth 2026"

  private def info(author: String) = s"{{Information|description=d|author=$author}}"

  /** The example's files: `count` page ids of its own ([[Unique.pageIds]]), named by their number from 1. */
  private final class Files(count: Int) {
    private val ids = Unique.pageIds(count)
    private val numbers = ids.zipWithIndex.map { case (id, i) => id -> (i + 1L) }.toMap

    /** The page id of file `n`. */
    def apply(n: Int): Long = ids(n - 1)

    def image(n: Int): Image = { val id = apply(n); Image(id, s"File:Image $id.jpg", Some(s"url$id"), None, 640, 480) }

    def file(n: Int, text: String, uploaders: String*): FakeFile =
      FakeFile(image(n), text = Some(text), uploaders = uploaders)

    /** The files' stored authors, by their numbers: read by their page ids, as another spec's file may have no width,
      * which the mapper can't read (testing practices §2.1a).
      */
    def authors: Map[Long, Option[String]] =
      ImageJdbc.findAllBy(sqls.in(ImageJdbc.defaultAlias.pageId, ids)).map(i => numbers(i.pageId) -> i.author).toMap

    /** The files' authors stored as wikitext, as an older import left them. */
    def storeAsWikitext(): Unit =
      sql"UPDATE images SET author = CONCAT('[[User:', page_id, '|x]]') WHERE page_id IN ($ids)".update(): Unit
  }

  /** A contest without a monument id template (Wiki Loves Earth). */
  private def contest(): ContestJury = TestData.insertContest("Wiki Loves Earth", 2026, "Nowhere",
    images = Some(category))

  private def importFiles(c: ContestJury, commons: FakeCommonsSource): Unit =
    new TestImportServices(commons).imageService.importFiles(c, category, "")

  "an import" should {

    "store the author each page credits, as scalawiki reads it" in {
      val f = new Files(7)
      val files = Seq(
        f.file(1, info("[[User:Example Author|Example]]")),
        f.file(2, info("{{U|Some_user}}")),
        f.file(3, "{{Зображення|Опис=d|Автор=[[Користувач:Петро|Петро]]}}"),
        f.file(4, info("Taras Shevchenko")),
        f.file(5, info("[[:uk:Користувач:Ольга|Ольга]], [https://example.com site]")),
        f.file(6, info("{{Yuriy Kvach}}")),
        f.file(7, info("lowercase_name"))
      )
      val commons = new FakeCommonsSource(files,
        templates = Map("Yuriy Kvach" -> "Photo by [[User:Kvachyuriy|Yuriy Kvach]]"))
      importFiles(contest(), commons)

      f.authors === Map(
        1L -> Some("Example Author"),
        2L -> Some("Some user"),
        3L -> Some("Петро"),
        4L -> Some("Taras Shevchenko"),
        5L -> Some("Ольга"),
        6L -> Some("Kvachyuriy"),
        7L -> Some("Lowercase name")
      )
    }

    "credit a file without an author, or by \"me\", to its original uploader, never a bot" in {
      val f = new Files(5)
      val files = Seq(
        f.file(1, "{{Information|description=d}}", "Retoucher", "Original"),
        f.file(2, "{{Зображення|Опис=d|Автор=Я}}", "Petro"),
        f.file(3, "no template at all", "UploadBot"),
        f.file(4, info("{{unknown|author}}"), "Uploader4"),
        // a credit template that links to nobody: its uploader
        f.file(5, info("{{Somebody}}"), "Uploader5")
      )
      val commons = new FakeCommonsSource(files, templates = Map("Somebody" -> "A photographer"))
      importFiles(contest(), commons)

      f.authors === Map(1L -> Some("Original"), 2L -> Some("Petro"), 3L -> None, 4L -> None, 5L -> Some("Uploader5"))
    }

    "ask Commons nothing more for authors that link to users" in {
      val f = new Files(2)
      val commons = new FakeCommonsSource(Seq(f.file(1, info("[[User:A|A]]")), f.file(2, info("[[User:B|B]]"))))
      importFiles(contest(), commons)
      commons.authorCalls.get === 0
    }

    "fill the author of a stored file when imported again, and keep it when no text comes" in {
      val f = new Files(2)
      val c = contest()
      // imported before authors were resolved: the raw wikitext, or none
      importFiles(c, new FakeCommonsSource(Seq(FakeFile(f.image(1)), FakeFile(f.image(2)))))
      f.authors === Map(1L -> None, 2L -> None)

      importFiles(c, new FakeCommonsSource(Seq(f.file(1, info("[[User:Example|Example]]")), f.file(2, info("Plain")))))
      f.authors === Map(1L -> Some("Example"), 2L -> Some("Plain"))

      // a page that comes back without its text keeps what is stored
      importFiles(c, new FakeCommonsSource(Seq(FakeFile(f.image(1)), f.file(2, info("Other")))))
      f.authors === Map(1L -> Some("Example"), 2L -> Some("Other"))
    }

    "keep the monument id another contest's import set, in a contest without a template" in {
      val f = new Files(1)
      val c = contest()
      // a file of the contest's that another contest's import stored with its monument id
      val shared = f.image(1).copy(monumentId = Some("12-345-0001"), description = Some("old"))
      TestData.insertImages(Seq(shared))
      // in the contest's own category, not yet its files' one (not TestData.addToContestCategory): the import makes it so
      TestData.addToCategory(
        TestData.findOrInsertCategory(ImageService.ownCategory(c.getId)), Seq(shared))
      importFiles(c, new FakeCommonsSource(Seq(f.file(1, info("[[User:Example|Example]]")))))
      val stored = ImageJdbc.findById(f(1)).get
      stored.monumentId === Some("12-345-0001")
      stored.author === Some("Example")
      stored.description === Some("d")
    }

    "resolve the stale author of a file another contest stored, on this contest's first import" in {
      val f = new Files(2)
      val other = TestData.insertContest("Wiki Loves Earth", 2026, "Elsewhere", images = Some(category))
      // stored by the other contest's import before authors were resolved
      val shared = Seq(f.image(1).copy(author = Some("[[User:Example|Example]]")), f.image(2).copy(author = Some("Kept")))
      TestData.insertImages(shared)
      // in the other contest's own category, its source left as given (not TestData.addToContestCategory)
      TestData.addToCategory(
        TestData.findOrInsertCategory(ImageService.ownCategory(other.getId)), shared)

      // file 2 comes back without its text: it keeps what is stored
      importFiles(contest(), new FakeCommonsSource(Seq(f.file(1, info("[[User:Example|Example]]")), FakeFile(f.image(2)))))
      f.authors === Map(1L -> Some("Example"), 2L -> Some("Kept"))
    }

    // the write guard: no import or refresh stores wiki markup (StoredAuthors.hasMarkup)
    "never store wiki markup as an author, on an import or a refresh with the page's text" in {
      val f = new Files(7)
      val c = contest()
      val pages = Seq(
        f.file(1, info("[[User:Петро_Грушко|Петро]]")),
        f.file(2, info("{{SergiyBobokPhotos}}")),
        f.file(3, info("{{MO}}"), "Original"),
        f.file(4, info("{{own}} by [[w:Museum]]"), "Uploader4"),
        f.file(5, info("[https://example.com Some Site]")),
        f.file(6, info("{{lang|en|Some Name}}")),
        f.file(7, info("{{unknown|author}}"), "Uploader7")
      )
      val commons = new FakeCommonsSource(pages,
        templates = Map("SergiyBobokPhotos" -> "[[User:Sergiy Bobok|Sergiy Bobok]]", "MO" -> "A museum"))
      val expected = Map(1L -> Some("Петро Грушко"), 2L -> Some("Sergiy Bobok"), 3L -> Some("Original"),
        4L -> Some("Uploader4"), 5L -> Some("Some Site"), 6L -> Some("Some Name"), 7L -> None)
      importFiles(c, commons)
      val imported = f.authors
      // stored by an older import as wikitext, then refreshed with the page's text
      f.storeAsWikitext()
      importFiles(c, commons)
      (imported === expected) and (f.authors === expected) and
        (f.authors.values.flatten.filter(StoredAuthors.hasMarkup) must beEmpty)
    }

    "keep at most 255 characters of an author" in {
      val f = new Files(1)
      importFiles(contest(), new FakeCommonsSource(Seq(f.file(1, info("x" * 300)))))
      ImageJdbc.findById(f(1)).flatMap(_.author).map(_.length) === Some(255)
    }
  }
}
