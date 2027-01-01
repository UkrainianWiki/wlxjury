package controllers
package gallery.comments

import db.scalikejdbc._
import play.api.test.FakeRequest
import play.api.test.Helpers.GET
import testkit.ScopedDbSpec
import testkit.TestData
import testkit.TestData._
import ua.org.wikimedia.wlx.jury._

/** The comments report's filter by author ([[RoundList.commenter]], `commenter=<user id>`) as a list on the
  * database: its files in the scope, counted and ordered by the author's latest comment, combined with the list's
  * juror, tab and region, its large view's moves, what a request reads and the authors' counts. Its URLs are
  * [[controllers.round.files.list.RoundListUrlsUnitSpec]]'s; the report's pages, menus, CSV and access, through the app, [[CommentsByPersonSpec]]'s.
  */
class CommentsByPersonDbSpec extends ScopedDbSpec {

  import CommentsByPersonFixture.{Fixture, fixture}

  private def report(f: Fixture, commenter: Option[Long], asUserId: Long = 0,
      scope: CommentScope = CommentScope.ThisRound, order: ListOrder = ListOrder.LatestComment,
      filter: VoteFilter = VoteFilter.All, region: Option[String] = None) =
    RoundList(f.round, asUserId, region = region, filter = filter, order = order, view = GalleryView.Comments,
      commentScope = scope, commenter = commenter)

  private def pageIds(l: RoundList): Seq[Long] = l.files(Pager(1, 0)).map(_.pageId)

  "the comments report filtered by an author" should {

    "list the files with their comments in the scope, counted and ordered by their latest" in {
      val f = fixture()
      val j1 = Some(f.juror1.getId)
      pageIds(report(f, None)) === f.ps(5, 7, 6, 4, 1)
      pageIds(report(f, j1)) === f.ps(7, 1, 5)
      report(f, j1).count() === 3
      report(f, j1).commentCount() === 3
      pageIds(report(f, j1, order = ListOrder.FileOrder)) === f.ps(1, 5, 7)
      // the pre-screener's: none in Round 2, files 3 and 5 in all the contest's rounds
      pageIds(report(f, Some(f.prescreener.getId))) === Nil
      pageIds(report(f, Some(f.prescreener.getId), scope = CommentScope.AllRounds)) === f.ps(5, 3)
      report(f, Some(f.prescreener.getId), scope = CommentScope.AllRounds).commentCount() === 2
      // juror 1's comment in contest B is never here
      pageIds(report(f, j1, scope = CommentScope.AllRounds)) === f.ps(7, 1, 5)
      // an account without comments: none (999999: no account; the database assigns ids from 1,000,000)
      pageIds(report(f, Some(999999L))) === Nil
    }

    "combine with a juror's list, a tab and a region" in {
      val f = fixture()
      val j1 = Some(f.juror1.getId)
      // juror 2's files 5-8 with juror 1's comments: 7, 5
      pageIds(report(f, j1, f.juror2.getId)) === f.ps(7, 5)
      pageIds(report(f, j1, f.juror2.getId, filter = VoteFilter.Rate(1))) === f.ps(7, 5)
      pageIds(report(f, j1, f.juror2.getId, filter = VoteFilter.Unrated)) === Nil
      pageIds(report(f, j1, region = Some("80"))) === f.ps(7)
      report(f, j1).regionCounts() === Map("12" -> 2, "80" -> 1)
      // juror 1's own list (keyed): its tabs counted by the filter
      report(f, j1, f.juror1.getId).jurorCounts().get.total(VoteFilter.All, None) === 2
      pageIds(report(f, j1, f.juror1.getId)) === f.ps(1, 5)
    }

    "move a large view among its files, by rank for all the jurors and by keyset for one" in {
      val f = fixture()
      val all = report(f, Some(f.juror1.getId))
      all.around(f.p(1)).map(h => (h.files.map(_.pageId), h.position, h.next.map(_.pageId))) ===
        Some((f.ps(7, 1, 5), 1, Some(f.p(5))))
      all.position(f.p(5)) === Some(2)
      val juror2 = report(f, Some(f.juror1.getId), f.juror2.getId)
      juror2.query.keyed must beTrue
      juror2.around(f.p(5)).map(h => (h.files.map(_.pageId), h.position)) === Some((f.ps(7, 5), 1))
      // a file without their comment (a typed URL): itself, last
      juror2.around(f.p(6)).map(h => (h.files.map(_.pageId), h.position)) === Some((f.ps(7, 5, 6), 2))
    }
  }

  "the filter's request" should {

    "be read in the report only, the organisers' only: a juror's own report ignores it" in {
      val f = fixture()

      def of(query: String, viewer: User = f.organizer, view: GalleryView = GalleryView.Comments, asUserId: Long = 0) =
        RoundList.of(f.round, viewer, asUserId, "all", view)(FakeRequest(GET, "/x" + query), s)
      of(s"?commenter=${f.juror1.getId}").commentsBy === Some(f.juror1.getId)
      forall(Seq("?commenter=x", "?commenter=0", "?commenter=-3", ""))(q => of(q).commenter must beNone)
      of(s"?commenter=${f.juror1.getId}", view = GalleryView.Gallery).commenter must beNone
      // a juror's own report (or its large view): the report, the filter ignored (decision 6 = A);
      // another juror's: their gallery, refused before it is listed
      val juror = of(s"?commenter=${f.juror2.getId}&scope=contest", f.juror1, GalleryView.Comments, f.juror1.getId)
      (juror.view, juror.commenter, juror.query.commentsIn, juror.query.commentsBy) ===
        ((GalleryView.Comments, None, Some(f.contest.getId), None))
      val other = of(s"?commenter=${f.juror2.getId}", f.juror1, GalleryView.Comments, f.juror2.getId)
      (other.view, other.commenter, other.query.commentsBy) === ((GalleryView.Gallery, None, None))
    }
  }

  "the comments report page" should {

    "count all the report's comments as its authors' together, and one author's as theirs" in {
      val f = fixture()
      val lists = Seq(report(f, None), report(f, None, scope = CommentScope.AllRounds),
        report(f, None, scope = CommentScope.AllRounds, filter = VoteFilter.Rate(1)),
        report(f, None, filter = VoteFilter.Rate(-1)),
        report(f, None, asUserId = f.juror2.getId), report(f, None, scope = CommentScope.AllRounds, region = Some("80")))
      forall(lists) { l =>
        val authors = l.commentAuthors()
        (authors.map(_._2).sum aka s"${l.query}" must_== l.commentCount()) and
          forall(authors.filter(_._1 > 0)) { case (id, n, _) => l.withCommenter(Some(id)).commentCount() must_== n }
      }
    }
  }
}

/** The contests, rounds, votes and comments that [[CommentsByPersonSpec]] and [[CommentsByPersonDbSpec]] read. */
private[comments] object CommentsByPersonFixture extends TestDb {
  case class Fixture(
      contest: ContestJury,
      earlier: Round,
      round: Round,
      roundB: Round,
      juror1: User,
      juror2: User,
      prescreener: User,
      organizer: User,
      pages: Seq[Long]
  ) {

    /** The page id of file `n` (1-8), allocated per example ([[testkit.Unique.pageIds]]). */
    def p(n: Int): Long = pages(n - 1)

    /** The page ids of files `ns`, in that order. */
    def ps(ns: Int*): Seq[Long] = ns.map(p)
  }

  /** A name with HTML and quotes: juror 2's latest comment is signed with it. */
  val EvilName = "Ev\"il <b>x</b> 'q'"

  /** Contest A's binary Round 2 with juror 1 on files 1-6 (1, 2 selected; 3, 4 unrated; 5, 6
    * rejected) and juror 2 on files 5-8 (5, 7 selected; 6, 8 unrated); its earlier round
    * Pre-screening with the pre-screener on files 1-8 (no juror of Round 2); contest B's round with
    * juror 1 on file 2. Files 4 and 7 in region 80, the others in 12. Comments, in the order written:
    *   1. juror 1 on 5 (Round 2)            2. pre-screener on 3 (Pre-screening)
    *   3. juror 1 on 1 (Round 2)            4. juror 2 on 7 (Round 2)
    *   5. organizer on 1 (Round 2)          6. juror 1 on 2 (contest B: never here)
    *   7. pre-screener on 5 (Pre-screening) 8. juror 2, signed [[EvilName]], on 4 (Round 2)
    *   9. no account (user_id 0) on 6       10. juror 1 on 7 (Round 2)
    *   11. organizer on 5 (Round 2)
    * Round 2's: files 1, 4, 5, 6, 7; by the latest first 5, 7, 6, 4, 1. Juror 1's there: 1 (3),
    * 5 (1), 7 (10); by their latest first 7, 1, 5.
    */
  def fixture(): Fixture = {
    val a = createContest()
    val b = createContest("WLE")
    val earlier = createRound(a, 1, "Pre-screening", active = false)
    val round = createRound(a, 2, "Round 2")
    val roundB = createRound(b, 1, "B")
    val juror1 = createUser("Juror 1", "jury", a.id)
    val juror2 = createUser("Juror 2", "jury", a.id)
    val prescreener = createUser("Pre", "jury", a.id)
    val organizer = createUser("Org", "organizer", a.id)
    val images = newFiles(8)(i => s"${if (i == 4 || i == 7) "80" else "12"}-345-$i")
    def p(n: Int): Long = images(n - 1).pageId
    addJurors(round, juror1, juror2)
    addJurors(earlier, prescreener)
    saveVotes(votes(round, juror1, images.take(6), 1, 1, 0, 0, -1, -1), votes(round, juror2, images.drop(4), 1, 0, 1, 0),
      votes(earlier, prescreener, images, Seq.fill(8)(1): _*), Seq(Vote(images(1), juror1, roundB, 0)))
    addComment(juror1, round, p(5), "j1 on five")
    addComment(prescreener, earlier, p(3), "pre on three")
    addComment(juror1, round, p(1), "j1 on one")
    addComment(juror2, round, p(7), "j2 on seven")
    addComment(organizer, round, p(1), "org on one")
    addComment(juror1, roundB, p(2), "another contest")
    addComment(prescreener, earlier, p(5), "pre on five")
    addComment(juror2, round, p(4), "j2 on four", name = Some(EvilName))
    TestData.insertComment(0, "Legacy", round.getId, Some(a.getId), p(6), "legacy on six") // by no account
    addComment(juror1, round, p(7), "j1 on seven")
    addComment(organizer, round, p(5), "org on five")
    Fixture(a, earlier, round, roundB, juror1, juror2, prescreener, organizer, images.map(_.pageId))
  }
}
