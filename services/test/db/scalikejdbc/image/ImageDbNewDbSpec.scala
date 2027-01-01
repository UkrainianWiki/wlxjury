package db.scalikejdbc
package image

import db.scalikejdbc.rewrite.ImageDbNew.{Limit, SelectionQuery}
import scalikejdbc.DBSession
import testkit.ScopedRollbackDbSpec
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury.{Image, Vote}

import scala.util.chaining._

class ImageDbNewDbSpec extends ScopedRollbackDbSpec {

  /** The files of an example of `filesByVotes`, A, B and C, and their round. */
  private case class Files(round: Long, a: Long, b: Long, c: Long)

  /** An example's juror and round. */
  private case class Ids(userId: Long, roundId: Long)

  /** A juror and a round of the example's own: an account and a round of a new contest, with the ids the database
    * assigns (testing practices §1.9a).
    */
  private def newIds()(implicit session: DBSession): Ids =
    Ids(TestData.createAccountIn(User("Juror", Unique.email("juror"), None, Set("jury"))).getId, newRound())

  private def newRound()(implicit session: DBSession): Long =
    TestData.insertRound(Round(None, 1, None, newContest().getId)).getId

  /** The ids of the examples that only build a query's text, without a database. */
  private val textOnly = Ids(9001L, 9002L)

  private def img(pageId: Long, monumentId: String): Image =
    Image(pageId, s"File:Image$pageId.jpg", None, None, 640, 480, Some(monumentId))

  private def sel(pageId: Long, rate: Int, monumentId: String)(implicit ids: Ids): Vote =
    Vote(pageId = pageId, juryId = ids.userId, roundId = ids.roundId, rate = rate,
      monumentId = Some(monumentId))

  // "rate" (unqualified): in grouped queries refers to the sum(s.rate) alias;
  // in per-juror queries it unambiguously refers to s.rate.
  private val galleryOrder = Seq("rate" -> -1, "s.monument_id" -> 1, "s.page_id" -> 1)

  "SelectionQuery.list" should {

    // Images:      A(pageId=1, monument=13-001, rate=1)
    //              B(pageId=2, monument=13-002, rate=1)
    //              C(pageId=3, monument=01-001, rate=0)
    // ORDER BY rate DESC, monument_id ASC, page_id ASC:
    //   rate=1, mon=13-001 → pageId=1  (A)
    //   rate=1, mon=13-002 → pageId=2  (B)
    //   rate=0, mon=01-001 → pageId=3  (C)
    "return images in rate DESC, monument_id ASC, page_id ASC order" in AutoRollbackDb { implicit session =>
      implicit val ids: Ids = newIds()
      import ids._
      val Seq(p1, p2, p3) = Unique.pageIds(3)
      TestData.insertImages(Seq(img(p1, "13-001"), img(p2, "13-002"), img(p3, "01-001")))
      TestData.insertVotes(Seq(sel(p1, 1, "13-001"), sel(p2, 1, "13-002"), sel(p3, 0, "01-001")))

      val result = SelectionQuery(userId = Some(userId), roundId = Some(roundId),
        order = galleryOrder).list()

      result.map(_.image.pageId) === Seq(p1, p2, p3)
    }

    // Two images with rate=1; C (mon=01-001) < A (mon=13-001) alphabetically
    // so C must appear first when sorted monument_id ASC
    "sort by monument_id ASC when rates are equal" in AutoRollbackDb { implicit session =>
      implicit val ids: Ids = newIds()
      import ids._
      val Seq(p1, p2) = Unique.pageIds(2)
      TestData.insertImages(Seq(img(p1, "13-001"), img(p2, "01-001")))
      TestData.insertVotes(Seq(sel(p1, 1, "13-001"), sel(p2, 1, "01-001")))

      val result = SelectionQuery(userId = Some(userId), roundId = Some(roundId),
        order = galleryOrder).list()

      result.map(_.image.pageId) === Seq(p2, p1)
    }

    // Two images same rate and monument_id → tie-break by page_id ASC
    "sort by page_id ASC as tie-breaker within same rate and monument" in AutoRollbackDb { implicit session =>
      implicit val ids: Ids = newIds()
      import ids._
      val Seq(p1, p2) = Unique.pageIds(2)
      TestData.insertImages(Seq(img(p1, "13-001"), img(p2, "13-001")))
      TestData.insertVotes(Seq(sel(p1, 1, "13-001"), sel(p2, 1, "13-001")))

      val result = SelectionQuery(userId = Some(userId), roundId = Some(roundId),
        order = galleryOrder).list()

      result.map(_.image.pageId) === Seq(p1, p2)
    }

    "respect LIMIT and OFFSET" in AutoRollbackDb { implicit session =>
      implicit val ids: Ids = newIds()
      import ids._
      val images = Unique.pageIds(5).zip(30 to 34).map { case (id, n) => img(id, s"13-0$n") }
      TestData.insertImages(images)
      TestData.insertVotes(images.map(i => sel(i.pageId, 1, i.monumentId.get)))

      val result = SelectionQuery(
        userId = Some(userId),
        roundId = Some(roundId),
        order = Seq("s.page_id" -> 1),
        limit = Some(Limit(pageSize = Some(3), offset = Some(0)))
      ).list()

      result.map(_.image.pageId) === images.take(3).map(_.pageId)
    }

    "return empty list when no selections exist for the round" in AutoRollbackDb { implicit session =>
      implicit val ids: Ids = newIds()
      import ids._
      // no such round: an id below the database's first, 1,000,000
      val result = SelectionQuery(userId = Some(userId), roundId = Some(99999L)).list()
      result === Nil
    }
  }

  "SelectionQuery.count" should {

    "return the number of matching selections" in AutoRollbackDb { implicit session =>
      implicit val ids: Ids = newIds()
      import ids._
      val Seq(p1, p2, p3) = Unique.pageIds(3)
      TestData.insertImages(Seq(img(p1, "13-001"), img(p2, "13-002"), img(p3, "07-001")))
      TestData.insertVotes(Seq(sel(p1, 1, "13-001"), sel(p2, 0, "13-002"), sel(p3, 1, "07-001")))

      SelectionQuery(userId = Some(userId), roundId = Some(roundId)).count() === 3
    }

    "agree with list().size" in AutoRollbackDb { implicit session =>
      implicit val ids: Ids = newIds()
      import ids._
      val Seq(p1, p2) = Unique.pageIds(2)
      TestData.insertImages(Seq(img(p1, "13-001"), img(p2, "07-001")))
      TestData.insertVotes(Seq(sel(p1, 1, "13-001"), sel(p2, 1, "07-001")))

      val q = SelectionQuery(userId = Some(userId), roundId = Some(roundId))
      q.count() === q.list().size
    }

    "return 0 when no selections exist" in AutoRollbackDb { implicit session =>
      implicit val ids: Ids = newIds()
      import ids._
      // no such round: an id below the database's first, 1,000,000
      SelectionQuery(userId = Some(userId), roundId = Some(99998L)).count() === 0
    }
  }

  "SelectionQuery.list with region filter" should {

    // Single short region → LIKE branch: i.monument_id like '07%'
    "return only images whose monument_id starts with the given region prefix" in AutoRollbackDb { implicit session =>
      implicit val ids: Ids = newIds()
      import ids._
      val Seq(p1, p2, p3) = Unique.pageIds(3)
      TestData.insertImages(Seq(img(p1, "07-001"), img(p2, "07-002"), img(p3, "08-001")))
      TestData.insertVotes(Seq(sel(p1, 1, "07-001"), sel(p2, 1, "07-002"), sel(p3, 1, "08-001")))

      val result = SelectionQuery(
        userId = Some(userId), roundId = Some(roundId),
        regions = Set("07"),
        order = Seq("s.page_id" -> 1)
      ).list()

      result.map(_.image.pageId) === Seq(p1, p2)
    }

    "return no images when region matches nothing" in AutoRollbackDb { implicit session =>
      implicit val ids: Ids = newIds()
      import ids._
      val Seq(p1) = Unique.pageIds(1)
      TestData.insertImages(Seq(img(p1, "07-001")))
      TestData.insertVotes(Seq(sel(p1, 1, "07-001")))

      SelectionQuery(
        userId = Some(userId), roundId = Some(roundId),
        regions = Set("99")
      ).list() === Nil
    }
  }

  "SQL injection via regions parameter" should {

    "treat injection payload as literal data, return empty result (not an exception)" in AutoRollbackDb {
      implicit session =>
        implicit val ids: Ids = newIds()
        import ids._
        // Before fix: WHERE i.monument_id like 'uk'%' → SQL syntax error (exception)
        // After fix:  WHERE i.monument_id like ?      bind: ["uk'%"] → 0 results, no error
        SelectionQuery(
          userId = Some(userId),
          roundId = Some(roundId),
          regions = Set("uk'")
        ).list() === Nil
    }

    "multi-region injection payload is treated as data, not executed SQL" in AutoRollbackDb { implicit session =>
      implicit val ids: Ids = newIds()
      import ids._
      val payload = "uk' UNION SELECT 1,2,3,4,5,6,7,8,9,10,11,12,13,14--"
      SelectionQuery(
        userId = Some(userId),
        roundId = Some(roundId),
        regions = Set(payload, "de")
      ).list() === Nil
    }
  }

  "a juror's gallery page (deferred join)" should {

    // rates and monuments chosen so every ORDER BY column decides some pair: files 0 to 7, by their index
    val rows = Seq(
      (0, 1, "13-002"), (1, 0, "01-001"), (2, 1, "13-001"), (3, -1, "07-001"),
      (4, 1, "13-001"), (5, 0, "07-002"), (6, 1, "07-003"), (7, -1, "01-002")
    )
    // rate DESC, monument_id ASC, page_id ASC
    val expectedOrder = Seq(6, 2, 4, 0, 1, 5, 7, 3)

    /** The example's files of [[rows]], their page ids ascending in index order ([[Unique.pageIds]]). */
    def insertRows()(implicit session: DBSession, ids: Ids): Seq[Long] = {
      val pageIds = Unique.pageIds(rows.size)
      TestData.insertImages(rows.map { case (i, _, m) => img(pageIds(i), m) })
      TestData.insertVotes(rows.map { case (i, r, m) => sel(pageIds(i), r, m) })
      pageIds
    }

    def page(size: Int, offset: Int, regions: Set[String] = Set.empty)(implicit ids: Ids) = SelectionQuery(
      userId = Some(ids.userId), roundId = Some(ids.roundId), regions = regions,
      order = galleryOrder, limit = Some(Limit(pageSize = Some(size), offset = Some(offset)))
    )

    "page ids through the vote rows alone, then join the page's rows" in {
      implicit val ids: Ids = textOnly
      val sql = page(3, 0).query().value
      sql must contain("from (select s.id, rate as o0, s.monument_id as o1, s.page_id as o2 from vote s")
      sql must contain("STRAIGHT_JOIN images i")
      sql must endWith("order by k.o0 desc, k.o1 asc, k.o2 asc")
    }

    "keep the gallery order across pages" in AutoRollbackDb { implicit session =>
      implicit val ids: Ids = newIds()
      val order = insertRows().pipe(p => expectedOrder.map(p))
      val pages = (0 until 3).map(n => page(3, n * 3).list().map(_.image.pageId))
      pages.flatten[Long] === order
      pages.map(_.size) === Seq(3, 3, 2)
    }

    "return the same images and selections as the unpaged query" in AutoRollbackDb { implicit session =>
      implicit val ids: Ids = newIds()
      val order = insertRows().pipe(p => expectedOrder.map(p))
      val all = SelectionQuery(userId = Some(ids.userId), roundId = Some(ids.roundId), order = galleryOrder).list()
      page(8, 0).list() === all
      all.map(_.image.pageId) === order
    }

    "filter a region by vote's monument id" in AutoRollbackDb { implicit session =>
      implicit val ids: Ids = newIds()
      val order = insertRows().pipe(p => expectedOrder.map(p))
      page(2, 0, Set("13")).list().map(_.image.pageId) === Seq(order(1), order(2))
      page(2, 2, Set("13")).list().map(_.image.pageId) === Seq(order(3))
      page(2, 0, Set("13")).count() === 3
    }

    "agree with the count and the image rank" in AutoRollbackDb { implicit session =>
      implicit val ids: Ids = newIds()
      val order = insertRows().pipe(p => expectedOrder.map(p))
      val pages = (0 until 3).map(n => page(3, n * 3).list().map(_.image.pageId))
      pages.flatten[Long] === order
      page(3, 0).count() === order.size
      // imageRank (the large view's navigation) agrees with the pages' positions
      order.zipWithIndex.forall { case (p, i) => page(3, 0).imageRank(p) == i + 1 } must beTrue
    }

    // Ordering the joined rows by s.* columns made MariaDB copy them, images' TEXT
    // columns included, into an on-disk temporary table for every gallery page.
    "sort the page's rows without a temporary table" in AutoRollbackDb { implicit session =>
      import _root_.scalikejdbc._
      implicit val ids: Ids = newIds()
      val order = insertRows().pipe(p => expectedOrder.map(p))
      val query = page(3, 3)
      val extra = sql"EXPLAIN ${query.query()}".map(_.stringOpt("Extra").getOrElse("")).list()
      extra.mkString("; ") must not(contain("Using temporary"))
      query.list().map(_.image.pageId) === order.slice(3, 6)
    }

    "page selection ids without reading images" in {
      implicit val ids: Ids = textOnly
      val inner = page(3, 0).query().value.split(" k ").head
      inner must not(contain("images"))
    }

    "not apply to the organizer's grouped view" in {
      val sql = SelectionQuery(roundId = Some(textOnly.roundId), grouped = true, order = galleryOrder,
        limit = Some(Limit(pageSize = Some(3), offset = Some(0)))).query().value
      sql must not(contain("select s.id from vote s"))
    }
  }

  "SelectionQuery.count of a juror's images" should {

    "count rows without DISTINCT, the juror having one row per image" in {
      import textOnly._
      SelectionQuery(userId = Some(userId), roundId = Some(roundId)).query(count = true).value must
        contain("COUNT(*)")
      SelectionQuery(roundId = Some(roundId)).query(count = true).value must
        contain("COUNT(DISTINCT s.page_id)")
    }

    "count distinct images when the round isn't fixed" in AutoRollbackDb { implicit session =>
      implicit val ids: Ids = newIds()
      import ids._
      val Seq(p1, p2) = Unique.pageIds(2)
      TestData.insertImages(Seq(img(p1, "07-001"), img(p2, "07-002")))
      // the juror has the first image in two rounds
      TestData.insertVotes(Seq(sel(p1, 1, "07-001"), sel(p2, 0, "07-002"),
        sel(p1, 0, "07-001").copy(roundId = newRound())))
      val q = SelectionQuery(userId = Some(userId))
      q.query(count = true).value must contain("COUNT(DISTINCT s.page_id)")
      q.count() === 2
      SelectionQuery(userId = Some(userId), regions = Set("07")).count() === 3 // row count, as before
    }

    "count a region on vote alone, matching the list" in AutoRollbackDb { implicit session =>
      implicit val ids: Ids = newIds()
      import ids._
      val Seq(p1, p2, p3) = Unique.pageIds(3)
      TestData.insertImages(Seq(img(p1, "07-001"), img(p2, "07-002"), img(p3, "08-001")))
      TestData.insertVotes(Seq(sel(p1, 1, "07-001"), sel(p2, 0, "07-002"), sel(p3, 1, "08-001")))
      val q = SelectionQuery(userId = Some(userId), roundId = Some(roundId), regions = Set("07"))
      q.query(count = true).value must not(contain("images"))
      q.count() === 2
      q.count() === q.list().size
    }
  }

  "a vote filter of all the jurors' votes (filesByVotes)" should {

    /** Three jurors' votes in a round of the example's own: A 2 approvals and a rejection, B an approval and 2
      * unrated, C 3 unrated, the files' page ids ascending A, B, C ([[Unique.pageIds]]), the jurors' accounts the example's own
      * ([[TestDb.newJurorIds]]). In the example's session: outside it, the spec's auto session would commit them on a
      * second connection (testing practices §2.4a).
      */
    def votes()(implicit session: DBSession): Files = {
      val round = newRound()
      val Seq(a, b, c) = Unique.pageIds(3)
      TestData.insertImages(Seq(img(a, "13-001"), img(b, "13-002"), img(c, "13-003")))
      val rates = Map(a -> Seq(1, 1, -1), b -> Seq(0, 0, 1), c -> Seq(0, 0, 0))
      val jurors = newJurorIds(3)
      TestData.insertVotes(rates.toSeq.flatMap { case (pageId, rs) =>
        rs.zip(jurors).map { case (rate, juror) =>
          Vote(pageId = pageId, juryId = juror, roundId = round, rate = rate)
        }
      })
      Files(round, a, b, c)
    }

    def query(rate: Option[Int] = None, rated: Option[Boolean] = None)(implicit f: Files) =
      SelectionQuery(roundId = Some(f.round), rate = rate, rated = rated, grouped = true, filesByVotes = true,
        tally = true,
        order = Seq("sum(s.rate > 0)" -> -1, "sum(s.rate < 0)" -> 1, "s.page_id" -> 1))

    "list the files with a matching vote, counted by all their votes" in AutoRollbackDb { implicit session =>
      implicit val f: Files = votes()
      def listed(q: SelectionQuery) = q.list().map(f => (f.pageId, f.approvals, f.rejections, f.countFromDb))
      (listed(query(rate = Some(-1))) === Seq((f.a, 2, 1, 3))) and
        (listed(query(rate = Some(0))) === Seq((f.b, 1, 0, 3), (f.c, 0, 0, 3))) and
        (listed(query(rated = Some(true))) === Seq((f.a, 2, 1, 3), (f.b, 1, 0, 3))) and
        (query(rate = Some(-1)).count() === 1) and
        (query(rate = Some(0)).count() === 2) and
        // a file the filter leaves out, listed for the large view, in its place
        (query(rate = Some(-1)).copy(withPageId = Some(f.b)).list().map(_.pageId) === Seq(f.a, f.b))
    }

    "rank and position the listed files among themselves" in AutoRollbackDb { implicit session =>
      implicit val f: Files = votes()
      (query(rate = Some(0)).keyCounts(Seq("sum(s.rate > 0)" -> -1)) === Seq((Seq(1), 1), (Seq(0), 1))) and
        (query(rate = Some(0)).copy(withPageId = Some(f.c)).imageRank(f.c) === 2)
    }

    "give a file list's files all their votes" in AutoRollbackDb { implicit session =>
      implicit val f: Files = votes()
      val files = query(rate = Some(-1)).copy(grouped = false, groupWithDetails = true).list()
      (files.map(_.pageId) === Seq(f.a)) and (files.head.votes.map(_.rate).sorted === Seq(-1, 1, 1))
    }

    "count the approvals and rejections only with tally (a yes/no round's), the sum and count always" in AutoRollbackDb {
      implicit session =>
        implicit val f: Files = votes()
        val untallied = query().copy(tally = false).list()
        (untallied.map(f => (f.pageId, f.rate, f.countFromDb)) === Seq((f.a, 1, 3), (f.b, 1, 3), (f.c, 0, 3))) and
          (untallied.map(f => (f.approvalsFromDb, f.rejectionsFromDb)).distinct === Seq((None, None))) and
          (query().list().map(f => (f.approvalsFromDb, f.rejectionsFromDb)) ===
            Seq((Some(2), Some(1)), (Some(1), Some(0)), (Some(0), Some(0))))
    }

    "pick vote rows without it, as a distribution reads the votes (byRoundMerged)" in AutoRollbackDb {
      implicit session =>
        implicit val f: Files = votes()
        query(rate = Some(-1)).copy(filesByVotes = false).list().map(f => (f.pageId, f.approvals, f.rejections)) ===
          Seq((f.a, 0, 1))
    }
  }
}
