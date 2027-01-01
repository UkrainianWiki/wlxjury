package security
package data

import org.specs2.mutable.Specification

import scala.util.matching.Regex

/** A tripwire, not a proof: a source scan of `app/` (no database) for the writes that once made
  * contests share one list of files.
  *
  * A contest's files are the members of its category (`contest_jury.category_id`). From 2017 an
  * import set the contest's source by title and found or created the category of that title
  * (`category.title` is unique): every import with no source name shared the row of the empty
  * title, one row of mixed files that ten contests pointed at, and a source set by title gave a
  * contest another year's category. Since then a contest has a category of its own, `#contest N`,
  * given by its import. This spec fails when a new write path appears, so that review looks at it:
  *
  *  - `CategoryJdbc.findOrInsert` is called only with a contest's own title
  *    (`ImageService.ownCategory`); `addCountries`' country categories are their own method;
  *  - `contest_jury.category_id` is written only by `ContestJuryJdbc` (its `create`, called with
  *    none, and `setCategory`), and `setCategory` is called only by `ImageService` (the import);
  *  - rows of `category` are inserted only by `CategoryJdbc`.
  *
  * Every reference to `findOrInsert` and `setCategory` is a call (the 2017 code passed
  * `CategoryJdbc.findOrInsert` as a method value, `images.map(CategoryJdbc.findOrInsert)`). Known
  * limit: a text scan can't tell whose own title it is, so
  * `findOrInsert(ImageService.ownCategory(other.getId))` would still pass.
  *
  * Each scan is a function of its sources, so the planted samples of the self-tests (testing practices §4.2) go
  * through the same code as the scan of `app/`.
  */
class CategoryOwnershipGuardSpec extends Specification {
  sequential

  private lazy val app = SourceScan.files("app", ".scala")

  /** `contest_jury.category_id` as a named argument of the mapper's writers (`withAttributes`). */
  private val CategoryIdAttribute = """"categoryId"\s*->""".r

  /** `category_id` as a column of an insert or update built by the mapper. */
  private val CategoryIdColumn = """column\.categoryId\s*->""".r

  private val UpdateCategoryId = """(?is)UPDATE\s+contest_jury\b[^;"]{0,400}?\bcategory_id\s*=""".r
  private val InsertCategoryId = """(?is)INSERT\s+(IGNORE\s+)?INTO\s+contest_jury\b[^;"]{0,400}?\bcategory_id\b""".r
  private val InsertCategory = """(?i)INSERT\s+(IGNORE\s+)?INTO\s+category\b""".r
  private val CategoryCreate = """CategoryJdbc\s*\.\s*create""".r

  private def counts(sources: Seq[SourceScan.Source], pattern: Regex): Map[String, Int] =
    SourceScan.hits(sources, pattern).map { case (file, lines) => file -> lines.size }

  /** References to `name` other than its definition that are not calls: a method value
    * (`images.map(CategoryJdbc.findOrInsert)`), an eta-expansion; by file and line.
    */
  private def uncalled(sources: Seq[SourceScan.Source], name: String): Map[String, Seq[Int]] =
    SourceScan.hits(sources, s"""(?<!def )\\b$name\\b(?!\\s*\\()""".r)

  /** The text of each call of `name` (not its definition): the file and the call's arguments. */
  private def calls(sources: Seq[SourceScan.Source], name: String): Seq[(String, String)] =
    sources.flatMap { s =>
      s"""(?<!def )\\b$name\\s*\\(""".r.findAllMatchIn(s.text)
        .map(m => s.path -> SourceScan.callText(s.text, m.end).trim).toList
    }

  /** The calls of `findOrInsert` with another title than a contest's own. */
  private def foreignTitles(found: Seq[(String, String)]): Seq[(String, String)] =
    found.filterNot { case (_, args) => args.startsWith("ImageService.ownCategory(") }

  /** The calls of `ContestJuryJdbc.create` that pass a category. */
  private def withCategory(created: Seq[(String, String)]): Seq[(String, String)] =
    created.filter { case (_, args) => """(?s).*\bcategoryId\b.*""".r.matches(args) }

  /** One planted file per text. */
  private def planted(texts: String*): Seq[SourceScan.Source] =
    texts.zipWithIndex.map { case (t, i) => SourceScan.Source(s"app/services/T$i.scala", t) }

  private def paths(sources: Seq[SourceScan.Source]): Set[String] = sources.map(_.path).toSet

  "a contest's category" should {

    "be found or added only by a contest's own title" in {
      uncalled(app, "findOrInsert") must beEmpty
      val found = calls(app, "findOrInsert")
      found.map(_._1) === Seq("app/services/ImageService.scala")
      foreignTitles(found) must beEmpty
    }

    "be flagged when found or added by another title or passed as a method value (it is not vacuous)" in {
      val values = planted("images.map(CategoryJdbc.findOrInsert)", "val f = CategoryJdbc.findOrInsert _")
      val foreign = planted("CategoryJdbc.findOrInsert(source)", "CategoryJdbc.findOrInsert(\"\")",
        "CategoryJdbc . findOrInsert (contest.name)")
      val own = planted("CategoryJdbc.findOrInsert(ImageService.ownCategory(contestId))",
        "def findOrInsert(title: String)(implicit session: DBSession): Long = 1L")
      (uncalled(values, "findOrInsert").keySet === paths(values)) and
        (foreignTitles(calls(foreign, "findOrInsert")).map(_._1).toSet === paths(foreign)) and
        (uncalled(own, "findOrInsert") must beEmpty) and
        (calls(own, "findOrInsert").map(_._1) === Seq("app/services/T0.scala")) and
        (foreignTitles(calls(own, "findOrInsert")) must beEmpty)
    }

    "be written to contest_jury only by ContestJuryJdbc, and set only by the import" in {
      counts(app, CategoryIdAttribute) === Map("app/db/scalikejdbc/ContestJuryJdbc.scala" -> 1)
      // ContestJuryJdbc.create's column; CategoryJdbc's is category_members' own
      counts(app, CategoryIdColumn) ===
        Map("app/db/scalikejdbc/ContestJuryJdbc.scala" -> 1, "app/db/scalikejdbc/CategoryJdbc.scala" -> 1)
      counts(app, UpdateCategoryId) must beEmpty
      counts(app, InsertCategoryId) must beEmpty
      uncalled(app, "setCategory") must beEmpty
      calls(app, "setCategory").map(_._1) === Seq("app/services/ImageService.scala")
    }

    "be flagged when written to contest_jury in each form, or set by a method value (it is not vacuous)" in {
      val updates = planted("sql\"UPDATE contest_jury SET category_id = $c WHERE id = $id\"",
        "sql\"\"\"update contest_jury\n  set name = $n,\n  category_id = $c\n  where id = $id\"\"\"")
      val inserts = planted("sql\"INSERT INTO contest_jury (name, category_id) VALUES ($n, $c)\"",
        "sql\"insert ignore into contest_jury (category_id) values ($c)\"")
      val values = planted("pairs.foreach(Function.tupled(ContestJuryJdbc.setCategory))",
        "val f = ContestJuryJdbc.setCategory _")
      val others = planted("sql\"UPDATE contest_jury SET name = $n WHERE id = $id\"",
        "sql\"INSERT INTO contest_jury (name) VALUES ($n)\"", "sql\"UPDATE category_members SET category_id = $c\"",
        "def setCategory(id: Long, categoryId: Long)(implicit session: DBSession): Int = 0")
      (counts(planted("updateById(id).withAttributes(\"categoryId\" -> categoryId)"), CategoryIdAttribute) ===
        Map("app/services/T0.scala" -> 1)) and
        (counts(planted("column.categoryId -> categoryId"), CategoryIdColumn) === Map("app/services/T0.scala" -> 1)) and
        (counts(updates, UpdateCategoryId).keySet === paths(updates)) and
        (counts(inserts, InsertCategoryId).keySet === paths(inserts)) and
        (uncalled(values, "setCategory").keySet === paths(values)) and
        (counts(others, UpdateCategoryId) must beEmpty) and
        (counts(others, InsertCategoryId) must beEmpty) and
        (uncalled(others, "setCategory") must beEmpty)
    }

    "be added to contests with none: a new contest's category comes from its first import" in {
      val created = calls(app, "ContestJuryJdbc\\.create")
      created.map(_._1) === Seq("app/services/ContestService.scala")
      withCategory(created) must beEmpty
    }

    "be flagged when a contest is created with a category (it is not vacuous)" in {
      val `given` = planted("ContestJuryJdbc.create(id, name, year, country, images, categoryId, template, campaign)",
        "ContestJuryJdbc.create(\n  name = n,\n  categoryId = Some(c)\n)")
      val none = planted("ContestJuryJdbc.create(id, name, year, country, images, None, template, campaign)")
      (withCategory(calls(`given`, "ContestJuryJdbc\\.create")).map(_._1).toSet === paths(`given`)) and
        (calls(none, "ContestJuryJdbc\\.create").map(_._1) === Seq("app/services/T0.scala")) and
        (withCategory(calls(none, "ContestJuryJdbc\\.create")) must beEmpty)
    }
  }

  "category rows" should {

    "be inserted only by CategoryJdbc" in {
      counts(app, InsertCategory).keySet === Set("app/db/scalikejdbc/CategoryJdbc.scala")
      counts(app, CategoryCreate) must beEmpty
    }

    "be flagged when inserted in each form, and not in another table (it is not vacuous)" in {
      val inserts = planted("sql\"INSERT IGNORE INTO category (title) VALUES ($title)\"",
        "sql\"insert into category (title) values ($title)\"")
      // the mapper's name put in, so that SessionDefaultsSpec's scan of test/ doesn't read the createWithAttributes
      // sample as a call of an inherited writer
      val dao = "CategoryJdbc"
      val creates = planted(s"$dao.create(title)", s"$dao . create(title)", s"$dao.createWithAttributes(t -> title)")
      (counts(inserts, InsertCategory).keySet === paths(inserts)) and
        (counts(creates, CategoryCreate).keySet === paths(creates)) and
        (counts(planted("sql\"INSERT INTO category_members (category_id, page_id) VALUES ($c, $p)\""),
          InsertCategory) must beEmpty)
    }
  }
}
