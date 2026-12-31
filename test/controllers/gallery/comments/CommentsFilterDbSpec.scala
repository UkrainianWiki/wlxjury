package controllers
package gallery.comments

import db.scalikejdbc._
import scalikejdbc._
import testkit.ScopedDbSpec
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury._

/** The list of only the files with comments ([[RoundList.comments]], `comments=1`) on the database:
  * its files, counts, places and orders, and the page's comment badges' counts. Its URLs, and the toggle a request
  * reads, are [[controllers.round.files.list.RoundListUrlsUnitSpec]]'s; the pages that show them, through the app, [[CommentsFilterSpec]]'s.
  */
class CommentsFilterDbSpec extends ScopedDbSpec {

  import CommentsFilterFixture.{fixture, list}

  private def pageIds(l: RoundList): Seq[Long] = l.files(Pager(1, 0)).map(_.pageId)

  "the list of only the files with comments" should {

    "have a juror's own commented files, never another juror's or another contest's" in {
      val f = fixture()
      val own = list(f, f.juror1.getId)
      pageIds(own) === f.ps(1, 3, 5)
      own.count() === 3
      // file 7 (juror 2's only) and 2 (commented in another contest) are in no view of juror 1's
      pageIds(list(f, f.juror2.getId)) === f.ps(5, 7)
    }

    "combine with each tab, counted within it" in {
      val f = fixture()
      def of(filter: VoteFilter) = list(f, f.juror1.getId, filter)
      (pageIds(of(VoteFilter.Rate(1))), pageIds(of(VoteFilter.Unrated)), pageIds(of(VoteFilter.Rate(-1)))) ===
        ((f.ps(1), f.ps(3), f.ps(5)))
      // the toggle's number, on or off: the tab's files with comments, from the juror's counts
      forall(Seq(VoteFilter.All -> 3, VoteFilter.Rate(1) -> 1, VoteFilter.Unrated -> 1, VoteFilter.Rate(-1) -> 1)) {
        case (filter, n) =>
          of(filter).commentedCount() === n
          of(filter).withComments(false).commentedCount() === n
          of(filter).jurorCounts().map(_.total(filter, None)) === Some(n)
      }
      // the tabs' own counts, without the toggle, are unchanged
      list(f, f.juror1.getId).withComments(false).jurorCounts().map(_.rates) ===
        Some(Map(1 -> 2, 0 -> 2, -1 -> 2))
    }

    "count the region nav's files with comments, every region kept" in {
      val f = fixture()
      list(f, f.juror1.getId).jurorCounts().map(_.regions(VoteFilter.All)) === Some(Map("12" -> 3))
      list(f, f.juror1.getId, VoteFilter.Rate(1)).jurorCounts().map(_.regions(VoteFilter.Rate(1))) === Some(
        Map("12" -> 1))
      list(f, 0).regionCounts() === Map("12" -> 4)
      list(f, 0, VoteFilter.Rate(1)).regionCounts() === Map("12" -> 3)
    }

    "have all the jurors' commented files together, by any juror's matching vote, for the organisers' views" in {
      val f = fixture()
      val all = list(f, 0, order = ListOrder.Binary(BinaryOrder.Default))
      pageIds(all).sorted === f.ps(1, 3, 5, 7)
      all.count() === 4
      all.commentedCount() === 4
      // selected by a juror: 1, 2 (juror 1), 5, 7 (juror 2); of those commented: 1, 5, 7
      pageIds(list(f, 0, VoteFilter.Rate(1))).sorted === f.ps(1, 5, 7)
      list(f, 0, VoteFilter.Rate(1)).withComments(false).commentedCount() === 3
      // never from round_image's counts, which have no comments
      all.withCountsRead(true).countsQuery must beNone
    }

    "rank the by-rate view and a file list among the commented files only" in {
      val f = fixture()
      val byRate = list(f, 0, view = GalleryView.ByRate)
      byRate.rankCounts().map(_._2).sum === 4
      val fileList = list(f, 0, view = GalleryView.FileList)
      fileList.count() === 4
      pageIds(fileList).sorted === f.ps(1, 3, 5, 7)
      // a juror's own by-rate view
      pageIds(list(f, f.juror1.getId, order = ListOrder.ByRate, view = GalleryView.ByRate)) === f.ps(1, 3, 5)
    }

    "keep a juror's order by vote time, among the commented files" in {
      val f = fixture()
      TestData.rateVote(pageId = f.p(5), juryId = f.juror1.getId, roundId = f.round.getId, rate = 1)
      TestData.rateVote(pageId = f.p(1), juryId = f.juror1.getId, roundId = f.round.getId, rate = -1)
      // 5's vote a minute earlier than 1's, rather than waiting for the clock
      sql"""UPDATE vote SET voted_at = voted_at - INTERVAL 1 MINUTE
              WHERE page_id = ${f.p(5)} AND jury_id = ${f.juror1.getId} AND round_id = ${f.round.getId}""".update() === 1
      // the latest vote first, the unrated (3) last; 2, 4, 6 never
      pageIds(list(f, f.juror1.getId, order = ListOrder.LatestVote)) === f.ps(1, 5, 3)
      pageIds(list(f, f.juror1.getId, order = ListOrder.OldestVote)) === f.ps(5, 1, 3)
    }

    "move the large view among the commented files, a file without comments shown in its place" in {
      val f = fixture()
      val own = list(f, f.juror1.getId)
      val hood = own.around(f.p(3)).get
      hood.files.map(_.pageId) === f.ps(1, 3, 5)
      hood.file.pageId === f.p(3)
      hood.next.map(_.pageId) === Some(f.p(5))
      // a file without comments opened with the toggle on (a typed URL): itself among them
      own.around(f.p(2)).map(h => (h.files.map(_.pageId), h.file.pageId)) === Some((f.ps(1, 2, 3, 5), f.p(2)))
      // all the jurors' (by rank, at an offset)
      list(f, 0, order = ListOrder.Binary(BinaryOrder.Default)).around(f.p(5)).map(_.files.map(_.pageId).sorted) ===
        Some(f.ps(1, 3, 5, 7))
      // all the jurors' list at a file without comments: itself among them too
      list(f, 0, order = ListOrder.Binary(BinaryOrder.Default)).around(f.p(2)).map(_.files.map(_.pageId).sorted) ===
        Some(f.ps(1, 2, 3, 5, 7))
      // another juror's file is not in juror 1's list
      own.around(f.p(7)) must beNone
    }

    "tell a vote that moves its file, or takes it out of the tab, with the toggle on" in {
      val f = fixture()
      // by rate: 1 (selected), 3 (unrated), 5 (rejected); 5 selected moves before 3
      val byRate = list(f, f.juror1.getId, order = ListOrder.ByRate)
      val before = byRate.around(f.p(5)).get.position
      before === 2
      TestData.rateVote(pageId = f.p(5), juryId = f.juror1.getId, roundId = f.round.getId, rate = 1)
      byRate.voteMoved(f.p(5), before, 1) === Some(MovedVote(f.p(5), out = false, 1))
      // the selected with comments: 1 and now 5; 1 rejected leaves the tab
      val selected = list(f, f.juror1.getId, VoteFilter.Rate(1))
      val at = selected.around(f.p(1)).get.position
      TestData.rateVote(pageId = f.p(1), juryId = f.juror1.getId, roundId = f.round.getId, rate = -1)
      selected.voteMoved(f.p(1), at, -1) === Some(MovedVote(f.p(1), out = true, -1))
    }
  }

  "the page's comment badges" should {

    "count each file's comments in the contest, in one query" in {
      val f = fixture()
      CommentJdbc.countsByRoom(f.contest.getId, f.pages) === Map(f.p(1) -> 2, f.p(3) -> 1, f.p(5) -> 1, f.p(7) -> 1)
      CommentJdbc.countsByRoom(f.contest.getId, Nil) === Map.empty
    }
  }
}

/** Contest A's rounds, votes and comments that [[CommentsFilterSpec]] and [[CommentsFilterDbSpec]] read, and their
  * list with the toggle on.
  */
private[comments] object CommentsFilterFixture extends TestDb {
  case class Fixture(
      contest: ContestJury,
      earlier: Round,
      round: Round,
      juror1: User,
      juror2: User,
      organizer: User,
      pages: Seq[Long]
  ) {

    /** The page id of file `n` (1-8), allocated per example ([[testkit.Unique.pageIds]]). */
    def p(n: Int): Long = pages(n - 1)

    /** The page ids of files `ns`, in that order. */
    def ps(ns: Int*): Seq[Long] = ns.map(p)
  }

  /** Contest A's binary round with juror 1 on files 1-6 (1, 2 selected; 3, 4 unrated; 5, 6
    * rejected) and juror 2 on files 5-8 (5, 7 selected; 6, 8 unrated), and an earlier round of
    * A. Comments in A: two on file 1 (this round), one on 3 (the earlier round), one on 5 and one
    * on 7 (juror 2's only); one on 2 in another contest, which counts nowhere here.
    */
  def fixture(): Fixture = {
    val a = TestData.insertContest("WLM", 2026, "Ukraine")
    val b = TestData.insertContest("WLE", 2026, "Ukraine")
    val earlier =
      TestData.insertRound(Round(None, 1, Some("Pre-screening"), contestId = a.getId, rates = Round.binaryRound,
        active = false))
    val round = TestData.insertRound(Round(None, 2, Some("Round 2"), contestId = a.getId, rates = Round.binaryRound,
      active = true))
    val roundB =
      TestData.insertRound(Round(None, 1, Some("B"), contestId = b.getId, rates = Round.binaryRound, active = true))
    def user(name: String, role: String) =
      TestData.createAccount(
        User(name, Unique.email(name.toLowerCase.replace(" ", "")), None, Set(role), contestId = a.id))
    val juror1 = user("Juror 1", "jury")
    val juror2 = user("Juror 2", "jury")
    val organizer = user("Org", "organizer")
    val images = TestData.newFiles(8)(i => s"12-345-$i")
    def p(n: Int): Long = images(n - 1).pageId
    TestData.addRoundUsers(round, Seq(juror1, juror2).map(j => RoundUser(round.getId, j.getId, "jury", active = true)))
    val rates1 = Seq(1, 1, 0, 0, -1, -1)
    val rates2 = Seq(1, 0, 1, 0)
    TestData.insertVotes(
      images.take(6).zip(rates1).map { case (i, r) => Vote(i, juror1, round, r) } ++
        images.drop(4).zip(rates2).map { case (i, r) => Vote(i, juror2, round, r) })
    def comment(by: User, r: Round, pageId: Long, text: String, at: String = "2026-11-12T14:05:00+02:00") =
      TestData.insertComment(by.getId, by.fullname, r.getId, Some(r.contestId), pageId, text, at)
    comment(juror1, round, p(1), "first")
    comment(organizer, round, p(1), "second")
    comment(organizer, earlier, p(3), "from the earlier round", "2016-10-05T12:34:56+03:00[Europe/Kiev]")
    comment(juror2, round, p(5), "on five")
    comment(juror2, round, p(7), "juror 2's own")
    comment(juror1, roundB, p(2), "another contest")
    Fixture(a, earlier, round, juror1, juror2, organizer, images.map(_.pageId))
  }

  def list(f: Fixture, asUserId: Long, filter: VoteFilter = VoteFilter.All, order: ListOrder = ListOrder.FileOrder,
      view: GalleryView = GalleryView.Gallery) =
    RoundList(f.round, asUserId, filter = filter, order = order, view = view, comments = true)
}
