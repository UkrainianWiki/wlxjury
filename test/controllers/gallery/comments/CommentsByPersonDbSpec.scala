package controllers
package gallery.comments

import db.scalikejdbc._
import org.intracer.wmua._
import play.api.test.FakeRequest
import play.api.test.Helpers.GET
import testkit.DbSpec
import testkit.TestData._

/** The comments report's filter by author ([[RoundList.commenter]], `commenter=<user id>`) as a list on the
  * database: its files in the scope, counted and ordered by the author's latest comment, combined with the list's
  * juror, tab and region, its large view's moves, its URLs and the authors' counts. The report's pages, menus,
  * CSV and access, through the app, are [[CommentsByPersonSpec]]'s.
  */
class CommentsByPersonDbSpec extends DbSpec {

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
      pageIds(report(f, None)) === Seq(5L, 7L, 6L, 4L, 1L)
      pageIds(report(f, j1)) === Seq(7L, 1L, 5L)
      report(f, j1).count() === 3
      report(f, j1).commentCount() === 3
      pageIds(report(f, j1, order = ListOrder.FileOrder)) === Seq(1L, 5L, 7L)
      // the pre-screener's: none in Round 2, files 3 and 5 in all the contest's rounds
      pageIds(report(f, Some(f.prescreener.getId))) === Nil
      pageIds(report(f, Some(f.prescreener.getId), scope = CommentScope.AllRounds)) === Seq(5L, 3L)
      report(f, Some(f.prescreener.getId), scope = CommentScope.AllRounds).commentCount() === 2
      // juror 1's comment in contest B is never here
      pageIds(report(f, j1, scope = CommentScope.AllRounds)) === Seq(7L, 1L, 5L)
      // an account without comments: none
      pageIds(report(f, Some(f.organizer.getId + 1000))) === Nil
    }

    "combine with a juror's list, a tab and a region" in {
      val f = fixture()
      val j1 = Some(f.juror1.getId)
      // juror 2's files 5-8 with juror 1's comments: 7, 5
      pageIds(report(f, j1, f.juror2.getId)) === Seq(7L, 5L)
      pageIds(report(f, j1, f.juror2.getId, filter = VoteFilter.Rate(1))) === Seq(7L, 5L)
      pageIds(report(f, j1, f.juror2.getId, filter = VoteFilter.Unrated)) === Nil
      pageIds(report(f, j1, region = Some("80"))) === Seq(7L)
      report(f, j1).regionCounts() === Map("12" -> 2, "80" -> 1)
      // juror 1's own list (keyed): its tabs counted by the filter
      report(f, j1, f.juror1.getId).jurorCounts().get.total(VoteFilter.All, None) === 2
      pageIds(report(f, j1, f.juror1.getId)) === Seq(1L, 5L)
    }

    "move a large view among its files, by rank for all the jurors and by keyset for one" in {
      val f = fixture()
      val all = report(f, Some(f.juror1.getId))
      all.around(1).map(h => (h.files.map(_.pageId), h.position, h.next.map(_.pageId))) ===
        Some((Seq(7L, 1L, 5L), 1, Some(5L)))
      all.position(5) === Some(2)
      val juror2 = report(f, Some(f.juror1.getId), f.juror2.getId)
      juror2.query.keyed must beTrue
      juror2.around(5).map(h => (h.files.map(_.pageId), h.position)) === Some((Seq(7L, 5L), 1))
      // a file without their comment (a typed URL): itself, last
      juror2.around(6).map(h => (h.files.map(_.pageId), h.position)) === Some((Seq(7L, 5L, 6L), 2))
    }
  }

  "the filter's URLs" should {

    "be kept by every link of the list, in the report only, and read from a request" in {
      val f = fixture()
      val l = report(f, Some(f.juror1.getId), scope = CommentScope.AllRounds, filter = VoteFilter.Rate(1))
      forall(Seq(l.pageUrl(2), l.largeUrl(1), l.atUrl(1), l.regionsUrl, l.commentUrl(1), l.voteQuery(),
        l.withView(GalleryView.CommentsCsv).pageUrl(1), l.withOrder(ListOrder.FileOrder).pageUrl(1),
        l.withScope(CommentScope.ThisRound).pageUrl(1), l.withRegion("80").pageUrl(1), l.withViewer(f.juror2.getId).pageUrl(1))) { url =>
        url must contain(s"commenter=${f.juror1.getId}")
      }
      val removed = l.withCommenter(None).pageUrl(1)
      removed must not(contain("commenter="))
      forall(Seq("scope=contest", "filter=selected", "sort=latest-comment"))(removed must contain(_))
      // out of the report: no filter by author
      l.withView(GalleryView.ByRate).pageUrl(1) must not(contain("commenter="))
      l.withView(GalleryView.ByRate).query.commentsBy must beNone

      def of(query: String, viewer: User = f.organizer, view: GalleryView = GalleryView.Comments, asUserId: Long = 0) =
        RoundList.of(f.round, viewer, asUserId, "all", view)(FakeRequest(GET, "/x" + query))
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
        report(f, None, scope = CommentScope.AllRounds, filter = VoteFilter.Rate(1)), report(f, None, filter = VoteFilter.Rate(-1)),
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
      organizer: User
  )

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
    val images = createFiles(1L to 8L)(id => s"${if (id == 4 || id == 7) "80" else "12"}-345-$id")
    addJurors(round, juror1, juror2)
    addJurors(earlier, prescreener)
    saveVotes(votes(round, juror1, images.take(6), 1, 1, 0, 0, -1, -1), votes(round, juror2, images.drop(4), 1, 0, 1, 0),
      votes(earlier, prescreener, images, Seq.fill(8)(1): _*), Seq(Vote(images(1), juror1, roundB, 0)))
    addComment(juror1, round, 5, "j1 on five")
    addComment(prescreener, earlier, 3, "pre on three")
    addComment(juror1, round, 1, "j1 on one")
    addComment(juror2, round, 7, "j2 on seven")
    addComment(organizer, round, 1, "org on one")
    addComment(juror1, roundB, 2, "another contest")
    addComment(prescreener, earlier, 5, "pre on five")
    addComment(juror2, round, 4, "j2 on four", name = Some(EvilName))
    CommentJdbc.create(0, "Legacy", round.getId, Some(a.getId), 6, "legacy on six") // by no account
    addComment(juror1, round, 7, "j1 on seven")
    addComment(organizer, round, 5, "org on five")
    Fixture(a, earlier, round, roundB, juror1, juror2, prescreener, organizer)
  }
}
