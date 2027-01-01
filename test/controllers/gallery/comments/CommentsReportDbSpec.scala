package controllers
package gallery.comments

import db.scalikejdbc._
import play.api.test.FakeRequest
import play.api.test.Helpers.GET
import testkit.ScopedDbSpec
import testkit.TestData
import testkit.TestData._
import testkit.Unique
import ua.org.wikimedia.wlx.jury._

/** The organisers' comments report ([[GalleryView.Comments]]) as a list on the database: its files in a scope
  * ([[CommentScope]]) with their comments, combined with the list's juror, tab and region, ordered by the latest
  * comment, paged, its large view's moves, what a request reads and its default order. Its URLs are
  * [[controllers.round.files.list.RoundListUrlsUnitSpec]]'s; the report's pages, CSV and access, through the app, [[CommentsReportSpec]]'s.
  */
class CommentsReportDbSpec extends ScopedDbSpec {

  import CommentsReportFixture.{EvilBody, Fixture, fixture}

  private def report(f: Fixture, asUserId: Long = 0, scope: CommentScope = CommentScope.ThisRound,
      order: ListOrder = ListOrder.FileOrder, filter: VoteFilter = VoteFilter.All,
      region: Option[String] = None) =
    RoundList(f.round, asUserId, region = region, filter = filter, order = order, view = GalleryView.Comments,
      commentScope = scope)

  private def pageIds(l: RoundList): Seq[Long] = l.files(Pager(1, 0)).map(_.pageId)

  "the comments report's files" should {

    "be the list's files with a comment in this round by default, or in any round of the contest" in {
      val f = fixture()
      report(f).commentScope === CommentScope.ThisRound
      pageIds(report(f)) === f.ps(1, 5, 4, 7)
      report(f).count() === 4
      pageIds(report(f, scope = CommentScope.AllRounds)) === f.ps(1, 3, 5, 4, 7)
      // their comments in the scope, each file's in the order written
      val files = report(f).files(Pager(1, 0))
      report(f).commentsOf(files).view.mapValues(_.map(_.body)).toMap ===
        Map(f.p(1) -> Seq("one, first", "one, second"), f.p(4) -> Seq(EvilBody), f.p(5) -> Seq("five, this round"),
          f.p(7) -> Seq("seven"))
      report(f, scope = CommentScope.AllRounds).commentsOf(files).apply(f.p(5)).map(_.body) ===
        Seq("five, this round", "five, earlier")
      // the totals of all the pages
      report(f).commentCount() === 5
      report(f, scope = CommentScope.AllRounds).commentCount() === 7
    }

    "combine with a juror, a tab and a region" in {
      val f = fixture()
      pageIds(report(f, f.juror1.getId)) === f.ps(1, 5, 4)
      pageIds(report(f, f.juror2.getId)) === f.ps(5, 7)
      pageIds(report(f, f.juror2.getId, CommentScope.AllRounds)) === f.ps(5, 7)
      // selected by any juror: 1, 2, 5, 7; with this round's comments 1, 5, 7
      pageIds(report(f, filter = VoteFilter.Rate(1))) === f.ps(1, 5, 7)
      pageIds(report(f, f.juror1.getId, filter = VoteFilter.Unrated)) === f.ps(4)
      pageIds(report(f, f.juror1.getId, CommentScope.AllRounds, filter = VoteFilter.Unrated)) === f.ps(3, 4)
      pageIds(report(f, region = Some("80"))) === f.ps(4, 7)
      report(f, region = Some("80")).commentCount() === 2
      // the juror's counts (pager, tabs, region nav) in the scope
      report(f, f.juror1.getId).jurorCounts().map(_.total(VoteFilter.All, None)) === Some(3)
      report(f, f.juror1.getId, CommentScope.AllRounds).jurorCounts().map(_.total(VoteFilter.All, None)) === Some(4)
      report(f).regionCounts() === Map("12" -> 2, "80" -> 2)
    }

    "be ordered by the latest comment in the scope, then in file order" in {
      val f = fixture()
      pageIds(report(f, order = ListOrder.LatestComment)) === f.ps(4, 1, 7, 5)
      // file 5's latest comment is the earlier round's: later than file 1's in all the rounds
      pageIds(report(f, scope = CommentScope.AllRounds, order = ListOrder.LatestComment)) === f.ps(4, 5, 1, 7, 3)
      pageIds(report(f, f.juror1.getId, order = ListOrder.LatestComment)) === f.ps(4, 1, 5)
      // pages of 2 at an offset: the same order
      val l = report(f, scope = CommentScope.AllRounds, order = ListOrder.LatestComment)
      (l.files(Pager(1, 5, 2)) ++ l.files(Pager(2, 5, 2)) ++ l.files(Pager(3, 5, 2))).map(_.pageId) ===
        f.ps(4, 5, 1, 7, 3)
    }

    "move a large view among them by the latest comment, by keyset for a juror and by rank for all" in {
      val f = fixture()
      // juror 1's in all the rounds: 4 (8), 5 (7), 1 (5), 3 (2); the files before 1 read by keyset
      val juror = report(f, f.juror1.getId, CommentScope.AllRounds, ListOrder.LatestComment)
      juror.query.keyed must beTrue
      val hood = juror.around(f.p(1)).get
      (hood.files.map(_.pageId), hood.position, hood.next.map(_.pageId)) === ((f.ps(4, 5, 1, 3), 2, Some(f.p(3))))
      juror.position(f.p(3)) === Some(3)
      // a file without a comment in this round (a typed URL): itself, last (its latest is 0)
      val own = report(f, f.juror1.getId, order = ListOrder.LatestComment)
      own.around(f.p(3)).map(h => (h.files.map(_.pageId), h.file.pageId, h.position)) === Some((f.ps(1, 5, 3), f.p(3), 3))
      own.around(f.p(2)).map(_.files.map(_.pageId)) === Some(f.ps(1, 5, 2))
      // all the jurors' by rank
      val all = report(f, order = ListOrder.LatestComment)
      all.around(f.p(7)).map(h => (h.files.map(_.pageId), h.position)) === Some((f.ps(4, 1, 7, 5), 2))
      all.position(f.p(5)) === Some(3)
    }

    "be paged by 20 files, every comment of a file on its page" in {
      val f = fixture()
      // 22 more files of juror 2 with a comment each in this round: 26 in all
      val more = Unique.pageIds(22).map(id => Image(id, s"File:More$id.jpg", None, None, 640, 480, Some(s"12-999-$id")))
      TestData.insertImages(more)
      TestData.insertVotes(more.map(i => Vote(i, f.juror2, f.round, 0)))
      more.foreach(i =>
        TestData.insertComment(1, "Juror 2", f.round.getId, Some(f.contest.getId), i.pageId, s"on ${i.pageId}"))
      val l = report(f)
      l.pageSize === 20
      val pager = Pager(2, l.count(), l.pageSize)
      (pager.count, pager.pages) === ((26, 2))
      l.files(Pager(1, 26, 20)).size === 20
      // file order: 1, 5, the 22 (12-999-…), then region 80's 4 and 7
      l.files(pager).map(_.pageId) === more.takeRight(4).map(_.pageId) ++ f.ps(4, 7)
      l.commentCount() === 27
    }
  }

  "the comments report's request" should {

    "give its scope and order, a juror their own report with all the contest's comments, another's list their gallery" in {
      val f = fixture()

      def of(query: String, viewer: User = f.organizer, view: GalleryView = GalleryView.Comments) =
        RoundList.of(f.round, viewer, 0, "all", view)(FakeRequest(GET, "/x" + query), s)
      of("?scope=contest&sort=latest-comment").commentScope === CommentScope.AllRounds
      of("?sort=latest-comment").order === ListOrder.LatestComment
      of("?scope=other").commentScope === CommentScope.ThisRound
      // by the latest comment only in the report; a large view of it (module) for the organisers only
      of("?sort=latest-comment", view = GalleryView.ByRate).order must not(be_==(ListOrder.LatestComment))
      GalleryView.of(FakeRequest(GET, "/?module=comments")) === GalleryView.Comments
      GalleryView.of(FakeRequest(GET, "/?module=comments-csv")) === GalleryView.Gallery
      // a juror's own report: all the contest's comments whatever the scope asked, never a filter
      // by person (the round filters proposal v4 §2.2); another's list, or the CSV, their gallery
      val juror = RoundList.of(f.round, f.juror1, f.juror1.getId, "all", GalleryView.Comments)(
        FakeRequest(GET, s"/x?sort=latest-comment&scope=round&commenter=${f.organizer.getId}"), s
      )
      (juror.view, juror.query.commentsIn, juror.commentsRound, juror.commentsBy, juror.order) ===
        ((GalleryView.Comments, Some(f.contest.getId), None, None, ListOrder.LatestComment))
      // (refused before it is listed: GalleryController; by rate, as any list not the viewer's own gallery)
      val other = RoundList.of(f.round, f.juror1, f.juror2.getId, "all", GalleryView.Comments)(
        FakeRequest(GET, "/x?sort=latest-comment&scope=round"), s
      )
      (other.view, other.query.commentsIn, other.order) === ((GalleryView.Gallery, None, ListOrder.ByRate))
      val csv =
        RoundList.of(f.round, f.juror1, f.juror1.getId, "all", GalleryView.CommentsCsv)(FakeRequest(GET, "/x"), s)
      csv.view === GalleryView.Gallery
    }
  }

  "the comments report's default order" should {

    "be the latest comment first when the URL names none: all the jurors' and one juror's, both scopes, the CSV too" in {
      val f = fixture()
      def of(asUserId: Long, query: String, view: GalleryView = GalleryView.Comments) =
        RoundList.of(f.round, f.organizer, asUserId, "all", view)(FakeRequest(GET, "/x" + query), s)
      forall(for (who <- Seq(0L, f.juror1.getId); q <- Seq("", "?scope=round", "?scope=contest");
        v <- Seq(GalleryView.Comments, GalleryView.CommentsCsv)) yield (who, q, v)) { case (who, q, v) =>
        (who, q, v, of(who, q, v).order) === ((who, q, v, ListOrder.LatestComment))
      } and
        // an explicit order stays; the other views keep theirs
        (of(0, "?sort=file").order === ListOrder.FileOrder) and
        (of(0, "?sort=approvals-only").order === ListOrder.Binary(BinaryOrder.ApprovalsOnly)) and
        (of(f.juror1.getId, "?sort=oldest-vote").order === ListOrder.OldestVote) and
        (of(0, "", GalleryView.ByRate).order must not(be_==(ListOrder.LatestComment))) and
        // the large view opened from the report, and its neighbours: by the latest comment
        (GalleryView.of(FakeRequest(GET, "/?module=comments")) === GalleryView.Comments) and
        (of(0, "?module=comments").around(f.p(4)).map(h => (h.files.map(_.pageId), h.position)) ===
          Some((f.ps(4, 1, 7, 5), 0)))
    }

    "be offered first in the order menu; an order it hasn't shows as the list's own first, not as it" in {
      val f = fixture()
      (report(f).commentOrderChoices.head === ListOrder.LatestComment) and
        (report(f, f.juror1.getId).commentOrderChoices.head === ListOrder.LatestComment) and
        (report(f, order = ListOrder.LatestComment).shownCommentOrder === ListOrder.LatestComment) and
        // all the jurors' votes on a yes/no round: a juror's order by vote time is none of theirs
        (report(f, order = ListOrder.OldestVote).shownCommentOrder === ListOrder.Binary(BinaryOrder.all.head)) and
        (report(f, order = ListOrder.FileOrder).shownCommentOrder === ListOrder.FileOrder)
    }

    "stay when the round menu opens all the jurors' votes in a round the juror is not a juror of" in {
      val f = fixture()
      val juror = report(f, f.juror1.getId, order = ListOrder.OldestVote)
      val other = juror.inRound(f.earlier, f.organizer.getId, jurorOfRound = false)
      val gallery = juror.withView(GalleryView.Gallery).withOrder(ListOrder.OldestVote)
        .inRound(f.earlier, f.organizer.getId, jurorOfRound = false)
      ((other.asUserId, other.view, other.order) === ((0L, GalleryView.Comments, ListOrder.LatestComment))) and
        (other.pageUrl(1) must endWith("sort=latest-comment")) and
        ((gallery.asUserId, gallery.view, gallery.order) === ((0L, GalleryView.Gallery, ListOrder.ByRate))) and
        // a juror of the round, or all the jurors' votes: the order stays
        (juror.inRound(f.earlier, f.organizer.getId, jurorOfRound = true).order === ListOrder.OldestVote) and
        (report(f, order = ListOrder.FileOrder).inRound(f.earlier, f.organizer.getId, jurorOfRound = false).order ===
          ListOrder.FileOrder)
    }
  }
}

/** The contests, rounds, votes and comments that [[CommentsReportSpec]] and [[CommentsReportDbSpec]] read. */
private[comments] object CommentsReportFixture extends TestDb {
  case class Fixture(
      contest: ContestJury,
      earlier: Round,
      round: Round,
      roundB: Round,
      juror1: User,
      juror2: User,
      organizer: User,
      admin: User,
      pages: Seq[Long]
  ) {

    /** The page id of file `n` (1-8), allocated per example ([[testkit.Unique.pageIds]]). */
    def p(n: Int): Long = pages(n - 1)

    /** The page ids of files `ns`, in that order. */
    def ps(ns: Int*): Seq[Long] = ns.map(p)
  }

  /** Text a comment's author and body may carry: HTML, a formula, quotes and a line break. */
  val EvilName = "@evil \"<b>name</b>\""
  val EvilBody = "=HYPERLINK(\"http://x\",\"a\")\n<img src=x onerror=alert(1)> \"quoted\", too"

  /** Contest A's binary round (Round 2) with juror 1 on files 1-6 (1, 2 selected; 3, 4 unrated;
    * 5, 6 rejected) and juror 2 on files 5-8 (5, 7 selected; 6, 8 unrated), an earlier round of A
    * (Pre-screening), and contest B's round. Files 4 and 7 are in region 80, the others in 12.
    * Comments, in the order written (so by id):
    *   1. juror 1 on 5 (this round)          2. organizer on 3 (the earlier round)
    *   3. juror 1 on 1 (this round)          4. juror 2 on 7 (this round)
    *   5. organizer on 1 (this round)        6. juror 1 on 2 (contest B: never here)
    *   7. organizer on 5 (the earlier round) 8. [[EvilName]] on 4 (this round): [[EvilBody]]
    * This round's: files 1 (2), 4, 5, 7 (1 each); by the latest first 4, 1, 7, 5. All the
    * contest's: 1, 3, 4, 5 (2), 7; by the latest first 4, 5, 1, 7, 3. In file order (by monument
    * id) region 12's files come before region 80's: 1, 2, 3, 5, 6, 8, 4, 7.
    */
  def fixture(): Fixture = {
    val a = createContest()
    val b = createContest("WLE")
    val earlier = createRound(a, 1, "Pre-screening", active = false)
    val round = createRound(a, 2, "Round 2")
    val roundB = createRound(b, 1, "B")
    val juror1 = createUser("Juror 1", "jury", a.id)
    val juror2 = createUser("Juror 2", "jury", a.id)
    val organizer = createUser("Org", "organizer", a.id)
    val admin = createUser("Adm", "admin", a.id)
    val images = newFiles(8)(i => s"${if (i == 4 || i == 7) "80" else "12"}-345-$i")
    def p(n: Int): Long = images(n - 1).pageId
    addJurors(round, juror1, juror2)
    saveVotes(votes(round, juror1, images.take(6), 1, 1, 0, 0, -1, -1), votes(round, juror2, images.drop(4), 1, 0, 1, 0))
    // comments under a shown name only, by account 1, as an older client wrote them
    def comment(by: String, r: Round, pageId: Long, text: String, at: String = "2026-11-12T14:05:00+02:00") =
      TestData.insertComment(1, by, r.getId, Some(r.contestId), pageId, text, at)
    comment("Juror 1", round, p(5), "five, this round")
    comment("Org", earlier, p(3), "three, earlier", "2016-10-05T12:34:56+03:00[Europe/Kiev]")
    comment("Juror 1", round, p(1), "one, first")
    comment("Juror 2", round, p(7), "seven")
    comment("Org", round, p(1), "one, second")
    comment("Juror 1", roundB, p(2), "another contest")
    comment("Org", earlier, p(5), "five, earlier")
    comment(EvilName, round, p(4), EvilBody, "not a time")
    Fixture(a, earlier, round, roundB, juror1, juror2, organizer, admin, images.map(_.pageId))
  }
}
