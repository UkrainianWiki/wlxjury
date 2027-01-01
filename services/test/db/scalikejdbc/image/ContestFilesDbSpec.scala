package db.scalikejdbc
package image

import db.scalikejdbc.ImageJdbc.FileList
import scalikejdbc._
import testkit.ScopedRollbackDbSpec
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury.ContestJury
import ua.org.wikimedia.wlx.jury.Image

/** The contest files page's lists ([[ImageJdbc.FileList]]): a category's files, all or
  * deleted on Commons, and a round's deleted ones; in a region, and their regions' counts;
  * and a file's place in a list, which its large view pages from.
  */
class ContestFilesDbSpec extends ScopedRollbackDbSpec {

  private def image(id: Long, monumentId: Option[String]) =
    Image(id, s"File:Image$id.jpg", Some(s"https://upload.wikimedia.org/wikipedia/commons/a/ab/Image$id.jpg"), None,
      800, 600, monumentId)

  /** What [[categoryFixture]] made: its category's id and the files' page ids, ascending ([[Unique.pageIds]]). */
  private case class Fixture(categoryId: Long, pageIds: Seq[Long]) {

    /** The page id of file `n`, from 1. */
    def p(n: Int): Long = pageIds(n - 1)
  }

  /** Files 1 to 12 in a category: in region 07 the odd ones but 11, in 14 the even ones but
    * 12, in 123 (its prefix's first three characters) 11, and 12 without a monument id; and
    * file 13 of region 07 in another category. Deleted on Commons: 2 (14) and 3 (07) a day
    * apart, 3 the later, and 5 (07) with 3; 13 too. The categories' titles and the files' page ids are the example's
    * own ([[Unique]]).
    */
  private def categoryFixture()(implicit session: DBSession): Fixture = {
    def region(n: Int) =
      if (n == 11) Some("123-456-0001")
      else if (n == 12) None
      else Some(f"${if (n % 2 == 1) "07" else "14"}-101-$n%04d")
    val pageIds = Unique.pageIds(13)
    val f = Fixture(0L, pageIds)
    TestData.insertImages((1 to 12).map(n => image(f.p(n), region(n))) :+ image(f.p(13), Some("07-101-0013")))
    val categoryId =
      sql"INSERT INTO category (title) VALUES (${Unique.name("Category:Files")})".updateAndReturnGeneratedKey()
    val other = sql"INSERT INTO category (title) VALUES (${Unique.name("Category:Other")})".updateAndReturnGeneratedKey()
    (1 to 12).foreach(n =>
      sql"INSERT INTO category_members (category_id, page_id) VALUES ($categoryId, ${f.p(n)})".update())
    sql"INSERT INTO category_members (category_id, page_id) VALUES ($other, ${f.p(13)})".update()
    sql"UPDATE images SET deleted_at = '2026-10-01 10:00:00' WHERE page_id = ${f.p(2)}".update()
    sql"UPDATE images SET deleted_at = '2026-10-02 10:00:00' WHERE page_id IN (${Seq(3, 5, 13).map(f.p)})".update()
    f.copy(categoryId = categoryId)
  }

  private def ids(files: Seq[ImageJdbc.StoredFile]): Seq[Long] = files.map(_.image.pageId)

  "a category's files" should {

    "be paged in page id order, all or in a region" in AutoRollbackDb { implicit session =>
      val f = categoryFixture()
      val category = FileList.Category(f.categoryId, deletedOnly = false)

      ids(ImageJdbc.listFiles(category, None, 5, 0)) === Seq(f.p(1), f.p(2), f.p(3), f.p(4), f.p(5))
      ids(ImageJdbc.listFiles(category, None, 5, 10)) === Seq(f.p(11), f.p(12))
      ids(ImageJdbc.listFiles(category, Some("07"), 3, 0)) === Seq(f.p(1), f.p(3), f.p(5))
      ids(ImageJdbc.listFiles(category, Some("07"), 3, 3)) === Seq(f.p(7), f.p(9))
      ids(ImageJdbc.listFiles(category, Some("14"), 10, 0)) === Seq(f.p(2), f.p(4), f.p(6), f.p(8), f.p(10))
      ids(ImageJdbc.listFiles(category, Some("123"), 10, 0)) === Seq(f.p(11))
      ids(ImageJdbc.listFiles(category, Some("12"), 10, 0)) must beEmpty
      // deleted ones marked
      ImageJdbc.listFiles(category, Some("07"), 2, 0).map(_.deletedAt.isDefined) === Seq(false, true)
    }

    "count their regions, those without a monument id left out" in AutoRollbackDb { implicit session =>
      val f = categoryFixture()
      val categoryId = f.categoryId

      ImageJdbc.regionCounts(FileList.Category(categoryId, deletedOnly = false)) ===
        Map("07" -> 5, "14" -> 5, "123" -> 1)
      ImageJdbc.regionCounts(FileList.Category(categoryId, deletedOnly = true)) === Map("07" -> 2, "14" -> 1)
    }

    "count all their regions with those without a monument id, as many as the category's files" in AutoRollbackDb {
      implicit session =>
        val f = categoryFixture()
        val categoryId = f.categoryId

        val counts = ImageJdbc.categoryRegionCounts(categoryId)
        counts === RegionCountCache.Counts(Map("07" -> 5, "14" -> 5, "123" -> 1), noRegion = 1)
        counts.total === 12
        ImageJdbc.categoryDeletedCount(categoryId) === 3
    }

    "be only those deleted on Commons, the latest deleted first, all or in a region" in AutoRollbackDb {
      implicit session =>
        val f = categoryFixture()
        val deleted = FileList.Category(f.categoryId, deletedOnly = true)

        ids(ImageJdbc.listFiles(deleted, None, 10, 0)) === Seq(f.p(3), f.p(5), f.p(2))
        ids(ImageJdbc.listFiles(deleted, None, 2, 1)) === Seq(f.p(5), f.p(2))
        ids(ImageJdbc.listFiles(deleted, Some("07"), 10, 0)) === Seq(f.p(3), f.p(5))
        ids(ImageJdbc.listFiles(deleted, Some("14"), 10, 0)) === Seq(f.p(2))
        ImageJdbc.listFiles(deleted, None, 10, 0).forall(_.deletedAt.isDefined) must beTrue
    }

    "place a file in the list, as it is paged" in AutoRollbackDb { implicit session =>
      val f = categoryFixture()
      val categoryId = f.categoryId
      val all = FileList.Category(categoryId, deletedOnly = false)
      val deleted = FileList.Category(categoryId, deletedOnly = true)

      ImageJdbc.fileRank(all, None, f.p(1)) === 0
      ImageJdbc.fileRank(all, None, f.p(9)) === 8
      ImageJdbc.fileRank(all, Some("07"), f.p(9)) === 4
      ImageJdbc.fileRank(all, Some("14"), f.p(10)) === 4
      ImageJdbc.fileRank(deleted, None, f.p(3)) === 0
      ImageJdbc.fileRank(deleted, None, f.p(5)) === 1
      ImageJdbc.fileRank(deleted, None, f.p(2)) === 2
      ImageJdbc.fileRank(deleted, Some("07"), f.p(5)) === 1
      ImageJdbc.fileRank(deleted, Some("14"), f.p(2)) === 0
    }

    "be paged, counted and placed of a country: in its country category too" in AutoRollbackDb { implicit session =>
      val f = categoryFixture()
      val categoryId = f.categoryId
      val prefix = "Category:Images from Wiki Loves Earth 2026 in "
      // the country categories' titles are keys (category.title): the example's own
      val (armeniaName, beninName) = (Unique.name("Armenia"), Unique.name("Bénin"))
      CategoryLinkJdbc.addCountries((1 to 6).map(n => f.p(n) -> (prefix + (if (n <= 4) armeniaName else beninName))))
      // file 13, of another category, in Armenia's too: not counted
      CategoryLinkJdbc.addCountries(Seq(f.p(13) -> (prefix + armeniaName)))
      val links = ImageJdbc.categoryCountryLinks(categoryId, Seq(prefix))
      val armenia = FileList.Category(categoryId, deletedOnly = false,
        Some(ImageJdbc.CountryFilter(Seq(f.p(1), f.p(2), f.p(3), f.p(4)))))

      links.map { case (pageId, _, title) => pageId -> title.stripPrefix(prefix) }.sorted ===
        (1 to 6).map(n => f.p(n) -> (if (n <= 4) armeniaName else beninName))
      ImageJdbc.categoryCountryLinks(categoryId, Seq("Category:Images from Wiki Loves Earth 2025 in ")) must beEmpty
      ids(ImageJdbc.listFiles(armenia, None, 3, 1)) === Seq(f.p(2), f.p(3), f.p(4))
      ids(ImageJdbc.listFiles(armenia, Some("07"), 10, 0)) === Seq(f.p(1), f.p(3))
      ImageJdbc.regionCounts(armenia) === Map("07" -> 2, "14" -> 2)
      ImageJdbc.fileRank(armenia, None, f.p(4)) === 3
      ids(ImageJdbc.listFiles(armenia.copy(deletedOnly = true), None, 10, 0)) === Seq(f.p(3), f.p(2))
      ImageJdbc.categoryDeletedCount(categoryId, Some(ImageJdbc.CountryFilter(Seq(f.p(5), f.p(6))))) === 1
      ImageJdbc.listFiles(armenia.copy(country = Some(ImageJdbc.CountryFilter(Nil))), None, 10, 0) must beEmpty
      ImageJdbc.categoryDeletedCount(categoryId) === 3
    }

    "list a file's links to the country categories of both prefixes, never taking it out of one" in AutoRollbackDb {
      implicit session =>
        val f = categoryFixture()
        val categoryId = f.categoryId
        val prefixes = Seq("Category:Images from Wiki Loves Earth 2026 in ", "Category:Wiki Loves Earth 2026 in ")
        // a Serbian contest's source category, named after the country's
        val detailTitle = Unique.name(prefixes.head + "Serbia - detail")
        val detail = sql"INSERT INTO category (title) VALUES ($detailTitle)".updateAndReturnGeneratedKey()
        sql"INSERT INTO category_members (category_id, page_id) VALUES ($detail, ${f.p(1)}), ($detail, ${f.p(2)})".update()
        // the country categories' titles are keys (category.title): the example's own
        val (serbia, tanzania) = (prefixes.head + Unique.name("Serbia"), prefixes(1) + Unique.name("Tanzania"))
        CategoryLinkJdbc.addCountries(Seq(f.p(1) -> serbia, f.p(3) -> tanzania))

        ImageJdbc.categoryCountryLinks(categoryId, prefixes).map { case (pageId, _, title) =>
          pageId -> title
        }.sorted ===
          Seq(f.p(1) -> serbia, f.p(1) -> detailTitle, f.p(2) -> detailTitle, f.p(3) -> tanzania).sorted
        // the Serbian contest keeps its files
        sql"SELECT COUNT(*) FROM category_members WHERE category_id = $detail".map(_.int(1)).single() === Some(2)
        sql"SELECT COUNT(*) FROM category_members WHERE category_id = $categoryId".map(_.int(1)).single() === Some(12)
    }

    "be read from the indexes alone in a region: the category's and images' (page_id, monument_id)" in
      AutoRollbackDb { implicit session =>
        val f = categoryFixture()
        val categoryId = f.categoryId
        // the plan of the region page's and counts' member scan (ImageJdbc.categoryMembers)
        val plan = sql"""EXPLAIN SELECT m.page_id FROM category_members m
                           STRAIGHT_JOIN images r FORCE INDEX (images_page_monument_idx) ON r.page_id = m.page_id
                         WHERE m.category_id = $categoryId AND r.monument_id LIKE '07%'
                         ORDER BY m.page_id LIMIT 5 OFFSET 2"""
          .map(rs => (rs.string("table"), rs.stringOpt("key"), rs.stringOpt("Extra").getOrElse("")))
          .list()

        plan.map(_._2) === Seq(Some("cm_category_page"), Some("images_page_monument_idx"))
        plan.forall(_._3.contains("Using index")) must beTrue
        plan.exists(_._3.contains("filesort")) must beFalse
      }
  }

  "a round's files deleted on Commons" should {

    "be listed, counted by region and placed, in a region or all" in AutoRollbackDb { implicit session =>
      val f = categoryFixture()
      implicit val contest: ContestJury = newContest()
      val juror = TestData.createAccountIn(contestUser(1))
      val roundId = TestData.insertRound(Round(None, 1, None, contest.getId, createdAt = now, active = false)).getId
      // 2 and 3 voted on, 3's votes moved aside; 5 not in the round; 4 not deleted
      Seq(f.p(2), f.p(3), f.p(4)).foreach(id =>
        TestData.insertVote(id, rate = 1, juryId = juror.getId, roundId = roundId))
      ImageJdbc.archiveVotes(Seq(f.p(3)), Set(roundId))
      val round = FileList.RoundDeleted(roundId)

      ids(ImageJdbc.listFiles(round, None, 10, 0)) === Seq(f.p(3), f.p(2))
      ids(ImageJdbc.listFiles(round, Some("14"), 10, 0)) === Seq(f.p(2))
      ids(ImageJdbc.listFiles(round, Some("07"), 10, 0)) === Seq(f.p(3))
      ImageJdbc.regionCounts(round) === Map("07" -> 1, "14" -> 1)
      ImageJdbc.fileRank(round, None, f.p(2)) === 1
      ImageJdbc.fileRank(round, Some("14"), f.p(2)) === 0
    }
  }
}
