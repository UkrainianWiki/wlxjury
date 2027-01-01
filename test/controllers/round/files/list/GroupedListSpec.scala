package controllers
package round.files.list

import db.scalikejdbc._
import db.scalikejdbc.rewrite.RoundImageQuery
import org.scalawiki.wlx.dto.Monument
import org.specs2.matcher.MatchResult
import scalikejdbc._
import services.counts.RoundCountsRecompute
import testkit.TestData
import testkit.{ScopedDbSpec, Unique}
import ua.org.wikimedia.wlx.jury._

/** All the jurors' lists of a round (the by-rate gallery, the file list, the large view's files
  * around one; [[RoundList]] with no viewer), read from the votes and from `round_image`'s counts
  * (`roundImage.read`, docs/plans/2026-11-02-round-images-two-step.md P2b): fixed orders,
  * aggregates, ranks and places on a few files for each rule the round's score rule, a binary
  * order, the vote filter, the region and the counts' freshness give. The counts' marks and
  * recompute are [[RoundCountsSpec]]'s; a juror's own list is [[JurorListPlacesSpec]]'s.
  */
class GroupedListSpec extends ScopedDbSpec {

  private val recompute = new RoundCountsRecompute(RoundCountsRecompute.Settings(background = false))

  /** A seeded round and its jurors. Its files are numbered as the tables below number them; file `n`'s page id is
    * `base + n`, from page ids [[Unique]] allocated for the example (so in the same order), and the examples read the
    * lists' page ids back as those numbers ([[n]]). The monument ids the examples write (`07-101-0002`) are moved into
    * the example's block of the spec's range ([[Unique.monuments]], [[monuments]]): their regions, sub-regions and
    * order stay, and the monument rows are the example's own.
    */
  private final case class Seeded(round: Round, jurors: Seq[User], base: Long, monuments: Unique.MonumentBlock) {

    /** The page id of file `n`. */
    def p(n: Long): Long = base + n

    /** The file number of a page id. */
    def n(pageId: Long): Long = pageId - base
  }

  /** The most files a seeded round numbers. */
  private val MaxFile = 9

  /** A rated round (5 stars, the worst mark on) and three jurors' votes on seven files, recounted:
    *
    * | file | monument id   | votes     | grades | rated votes | jurors | by the rated, assigned average |
    * |------|---------------|-----------|--------|-------------|--------|--------------------------------|
    * | 1    | `07-101-0002` | 4, 4, 0   | 8      | 2           | 3      | 4, 2.67                        |
    * | 2    | `07-101-0001` | 4, 0      | 4      | 1           | 2      | 4, 2                           |
    * | 4    | `14-101-0001` | 3, 3, 0   | 6      | 2           | 3      | 3, 2                           |
    * | 5    | `07-101-0001` | 5, ✗, 0   | 5      | 2           | 3      | 2.5, 1.67                      |
    * | 6    | `14-101-0001` | 3, 3, 0   | 6      | 2           | 3      | 3, 2                           |
    * | 7    | `80-102-0007` | ✗, 0      | 0      | 1           | 2      | 0, 0                           |
    * | 9    | none          | 2, 2, 2   | 6      | 3           | 3      | 2, 2                           |
    *
    * It shows the score rules' order and ties, the aggregates, ranks, places, file order and the
    * counts' freshness, which need files of every kind together; a filter's, a region's and a
    * sub-region's rules have rows of their own ([[rated]]).
    */
  private def ratedRound(): Seeded = rated(
    3, (1L, Some("07-101-0002"), Seq(4, 4, 0)), (2L, Some("07-101-0001"), Seq(4, 0)),
    (4L, Some("14-101-0001"), Seq(3, 3, 0)), (5L, Some("07-101-0001"), Seq(5, -1, 0)),
    (6L, Some("14-101-0001"), Seq(3, 3, 0)), (7L, Some("80-102-0007"), Seq(-1, 0)), (9L, None, Seq(2, 2, 2)))

  /** A rated round (5 stars) with these files, monument ids and jurors' votes, recounted. */
  private def rated(jurors: Int, votes: (Long, Option[String], Seq[Int])*): Seeded = {
    val result = seeded(Round.ratesById(5), jurors, votes)
    recompute.untilClean(result.round.getId)
    result
  }

  /** A yes/no round and four jurors' votes on five files, recounted:
    *
    * | file | monument id   | votes        | approvals, rejections |
    * |------|---------------|--------------|-----------------------|
    * | 1    | `07-101-0002` | 1, 1, -1, -1 | 2, 2                  |
    * | 2    | `07-101-0001` | 1, 0, 0, 0   | 1, 0                  |
    * | 3    | `14-101-0001` | 1, 1, 0, 0   | 2, 0                  |
    * | 4    | none          | -1, -1, 0, 0 | 0, 2                  |
    * | 5    | `07-101-0001` | 1, 0, -1, 0  | 1, 1                  |
    */
  private def binaryRound(): Seeded = {
    val votes = Seq(
      (1L, Some("07-101-0002"), Seq(1, 1, -1, -1)), (2L, Some("07-101-0001"), Seq(1, 0, 0, 0)),
      (3L, Some("14-101-0001"), Seq(1, 1, 0, 0)), (4L, None, Seq(-1, -1, 0, 0)),
      (5L, Some("07-101-0001"), Seq(1, 0, -1, 0)))
    val result = seeded(Round.binaryRound, 4, votes)
    recompute.untilClean(result.round.getId)
    result
  }

  /** The files (by number, up to [[MaxFile]]) with their monuments and the jurors' votes, in the jurors' order. */
  private def seeded(rates: Rates, jurors: Int, votes: Seq[(Long, Option[String], Seq[Int])],
      specialNomination: Option[String] = None, criteria: Boolean = false): Seeded = {
    require(votes.forall(_._1 <= MaxFile), s"files up to $MaxFile")
    val base = Unique.pageIds(MaxFile).head - 1
    val block = Unique.monuments(1000 to 2999)
    val contest = TestData.insertContest("WLM", 2026, "Ukraine")
    val round = TestData.insertRound(Round(None, 1, contestId = contest.getId, rates = rates, active = true,
      worstMark = rates != Round.binaryRound, specialNomination = specialNomination,
      criterionIds = if (criteria) Seq(1L, 2L) else Nil))
    val users = (1 to jurors).map(n =>
      TestData.createAccount(User(s"Juror $n", Unique.email(s"juror$n", "example.org"), None, Set("jury"),
        contestId = contest.id)))
    val images = votes.map { case (n, monument, _) =>
      Image(base + n, s"File:Image${base + n}.jpg", None, None, 640, 480, monument.map(block(_)))
    }
    TestData.insertImages(images)
    val monuments = images.flatMap(_.monumentId).distinct
    TestData.insertMonuments(monuments.map(id => new Monument(id = id, name = id, page = "Test")))
    // the example's monuments: the other rows of the table stay (testing practices §2.1a)
    if (monuments.nonEmpty) sql"UPDATE monument SET adm1 = SUBSTR(id, 1, 6) WHERE id IN ($monuments)".update()
    TestData.insertVotes(images.zip(votes).flatMap { case (image, (_, _, rates)) =>
      users.zip(rates).map { case (j, r) => Vote(image, j, round, r) }
    })
    Seeded(round, users, base, block)
  }

  /** The check on the list read from the votes and from the counts (a request of its own), and
    * whether the counts' request read the counts throughout (`countsUsed`). On each source the
    * list's count, its files and its rank counts' sum agree.
    */
  private def bothSources(list: RoundList, countsUsed: Boolean = true)(check: RoundList => MatchResult[Any]) = {
    val counted = list.copy(countsRead = true, countsSession = new CountsSession)
    forall(Seq("votes" -> list, "counts" -> counted)) { case (source, l) =>
      val n = l.count()
      (check(l) and (l.files(Pager(1, n, 1000)).size must_== n) and (l.rankCounts().map(_._2).sum must_== n))
        .updateMessage(source + ": " + _)
    } and (counted.countsUsed must_== countsUsed)
  }

  /** The list's files by number, read a page of 3 at a time, and the page after the last empty; as many as
    * its count.
    */
  private def ids(l: RoundList)(implicit seed: Seeded): Seq[Long] = {
    val n = l.count()
    val pages = (1 to (n + 2) / 3 + 1).map(p => l.files(Pager(p, n, 3)).map(f => seed.n(f.pageId)))
    require(pages.last.isEmpty, s"a page past the end: ${pages.last}")
    require(pages.flatten[Long].size == n, s"${pages.flatten[Long].size} files, counted $n")
    pages.flatten[Long]
  }

  private def byRate(round: Round, region: Option[String] = None, filter: VoteFilter = VoteFilter.All,
      order: ListOrder = ListOrder.ByRate, view: GalleryView = GalleryView.ByRate) =
    RoundList(round, 0, region, filter, order, view)

  private def binary(round: Round, order: BinaryOrder = BinaryOrder.Default, filter: VoteFilter = VoteFilter.All,
      view: GalleryView = GalleryView.ByRate) = byRate(round, None, filter, ListOrder.Binary(order), view)

  "all the jurors' lists of a rated round" should {

    "follow the round's score rule, equal scores by the sum, then file order: no monument id first" in {
      implicit val seed: Seeded = ratedRound()
      val round = seed.round
      val expected = Map[AverageRule, Seq[Long]](
        // 1 and 2 average 4, 1 has the larger sum; 4 and 6 tie, one monument, by page id
        AverageRule.Rated -> Seq[Long](1, 2, 4, 6, 5, 9, 7),
        // 9, 4, 6 and 2 average 2: the sums 6, 6, 6, 4; 9 without a monument id first
        AverageRule.Assigned -> Seq[Long](1, 9, 4, 6, 2, 5, 7),
        AverageRule.Sum -> Seq[Long](1, 9, 4, 6, 5, 2, 7)
      )
      (expected.keySet must_== AverageRule.all.toSet) and forall(AverageRule.all) { rule =>
        val ruled = round.copy(averageRule = rule)
        forall(Seq(GalleryView.ByRate, GalleryView.FileList)) { view =>
          bothSources(byRate(ruled, view = view))(l => ids(l) must_== expected(rule))
        }
      }
    }

    "give each file its sum of grades (a ✗ as 0), its jurors, its rated votes (a ✗ one) and its worst marks" in {
      implicit val seed: Seeded = ratedRound()
      val round = seed.round
      bothSources(byRate(round))(_.files(Pager(1, 7)).map(f =>
        (seed.n(f.pageId), f.votes.map(_.rate).sum, f.countFromDb, f.ratedVotes, f.worstMarks)) must_== Seq(
        (1L, 8, 3, 2L, 0), (2L, 4, 2, 1L, 0), (4L, 6, 3, 2L, 0), (6L, 6, 3, 2L, 0), (5L, 5, 3, 2L, 1),
        (9L, 6, 3, 3L, 0), (7L, 0, 2, 1L, 1))) and
        // the file list: each file with all its votes
        bothSources(byRate(round, view = GalleryView.FileList))(_.files(Pager(1, 7, 1000)).map(f =>
          seed.n(f.pageId) -> f.votes.map(_.rate).sorted) must_== Seq(
          1L -> Seq(0, 4, 4), 2L -> Seq(0, 4), 4L -> Seq(0, 3, 3), 6L -> Seq(0, 3, 3), 5L -> Seq(-1, 0, 5),
          9L -> Seq(2, 2, 2), 7L -> Seq(-1, 0)))
    }

    "rank a file list's files among all of them, a tie sharing its rank across pages" in {
      implicit val seed: Seeded = ratedRound()
      val round = seed.round
      bothSources(byRate(round, view = GalleryView.FileList)) { l =>
        val counts = l.rankCounts()
        val pages = (1 to 3).map(p => l.files(Pager(p, 7, 3)))
        (pages.map(_.map(f => seed.n(f.pageId))) must_== Seq(Seq(1L, 2L, 4L), Seq(6L, 5L, 9L), Seq(7L))) and
          (pages.map(l.ranks(_, counts)) must_== Seq(Seq("1", "2", "3-4"), Seq("3-4", "5", "6"), Seq("7"))) and
          (counts.map(_._2).sum must_== 7)
      }
    }

    "place a file and the files around it as the list has them" in {
      implicit val seed: Seeded = ratedRound()
      val round = seed.round
      val order = Seq(1L, 2L, 4L, 6L, 5L, 9L, 7L)
      bothSources(byRate(round)) { l =>
        (order.map(id => l.position(seed.p(id))) must_== order.indices.map(Some(_))) and
          (Seq(1L, 6L, 7L).map(id =>
            l.around(seed.p(id)).map(n => (n.files.map(f => seed.n(f.pageId)), n.index, n.position))) must_== Seq(
            Some((Seq(1L, 2L, 4L, 6L, 5L), 0, 0)), Some((Seq(2L, 4L, 6L, 5L, 9L), 2, 3)),
            Some((Seq(5L, 9L, 7L), 2, 6)))) and
          (l.position(99999L) must beNone)
      }
    }

    "list the files with a matching vote: the rated any vote (a ✗ too), the unrated one yet to come" in {
      // 1 only a ✗ and a vote to come, 2 rated, 3 no vote yet, 4 a 2 and a 3
      implicit val seed: Seeded = rated(2, (1L, Some("07-101-0001"), Seq(-1, 0)), (2L, Some("07-101-0002"), Seq(4, 4)),
        (3L, Some("07-101-0003"), Seq(0, 0)), (4L, Some("07-101-0004"), Seq(2, 3)))
      val round = seed.round
      bothSources(byRate(round))(ids(_) must_== Seq(2L, 4L, 1L, 3L)) and
        bothSources(byRate(round, filter = VoteFilter.Rated))(ids(_) must_== Seq(2L, 4L, 1L)) and
        bothSources(byRate(round, filter = VoteFilter.Unrated))(ids(_) must_== Seq(1L, 3L)) and
        // one rate: the counts can't tell it, the votes are read
        bothSources(byRate(round, filter = VoteFilter.Rate(2)), countsUsed = false)(ids(_) must_== Seq(4L))
    }

    "list, count and rank a filtered file list's files only, each with all its votes" in {
      // 1 averages 5, 3 and 4 3 (a tie), 2 4 with no vote to come: the unrated are 1, 3 and 4
      implicit val seed: Seeded = rated(2, (1L, Some("07-101-0001"), Seq(5, 0)), (2L, Some("07-101-0002"), Seq(4, 4)),
        (3L, Some("07-101-0003"), Seq(3, 0)), (4L, Some("07-101-0004"), Seq(3, 0)))
      val round = seed.round
      bothSources(byRate(round, filter = VoteFilter.Unrated, view = GalleryView.FileList)) { l =>
        val counts = l.rankCounts()
        val pages = (1 to 2).map(p => l.files(Pager(p, 3, 2)))
        (pages.map(_.map(f => seed.n(f.pageId) -> f.votes.map(_.rate).sorted)) must_==
          Seq(Seq(1L -> Seq(0, 5), 3L -> Seq(0, 3)), Seq(4L -> Seq(0, 3)))) and
          (pages.map(l.ranks(_, counts)) must_== Seq(Seq("1", "2-3"), Seq("2-3"))) and
          (l.count() must_== 3)
      }
    }

    "list a region's files, none without a monument id or of a region that starts the same, no vote without a file" in {
      implicit val seed: Seeded = rated(2, (1L, Some("07-101-0001"), Seq(3, 3)), (2L, Some("07-102-0002"), Seq(4, 4)),
        (3L, Some("14-101-0003"), Seq(5, 5)), (4L, None, Seq(2, 2)), (5L, Some("071-01-0005"), Seq(1, 1)))
      val round = seed.round
      val jurors = seed.jurors
      // two votes without a file (`vote.page_id` is nullable) in region 07, which no list has
      jurors.foreach { j =>
        sql"""INSERT INTO vote (page_id, rate, jury_id, round_id, monument_id)
                VALUES (NULL, 5, ${j.getId}, ${round.getId}, '07-101-9999')""".update()
      }
      def inRegion(region: String) = byRate(round, region = Some(region))
      bothSources(inRegion("07"))(l => (ids(l) must_== Seq(2L, 1L)) and (l.position(seed.p(1)) must beSome(1))) and
        bothSources(inRegion("14"))(ids(_) must_== Seq(3L)) and
        bothSources(inRegion("071"))(ids(_) must_== Seq(5L)) and
        bothSources(inRegion("99"))(l => (l.count() must_== 0) and (l.rankCounts() must beEmpty)) and
        bothSources(byRate(round))(ids(_) must_== Seq(3L, 2L, 1L, 4L, 5L))
    }

    "list the files in file order: by monument id, none first, then page id" in {
      implicit val seed: Seeded = ratedRound()
      val round = seed.round
      bothSources(byRate(round, order = ListOrder.FileOrder))(ids(_) must_== Seq(9L, 2L, 5L, 1L, 4L, 6L, 7L))
    }

    "list the files of several regions through the monument table" in {
      implicit val seed: Seeded = ratedRound()
      val round = seed.round
      val list = byRate(round)
      val q = list.query.copy(regions = Set("07", "14"))
      val counted = RoundImageQuery.of(q, binary = false, list.rankKey.columns.map(_._1))
      // files of region 80 and without a monument id left out
      (q.list().map(f => seed.n(f.pageId)) must_== Seq(1L, 2L, 4L, 6L, 5L)) and
        (counted.map(_.list().map(f => seed.n(f.pageId))) must beSome(Seq(1L, 2L, 4L, 6L, 5L))) and
        (counted.map(_.count()) must beSome(5))
    }

    "list a Віа Регіа sub-region's files through the monument table, not its sibling's" in {
      // 07-101: 1 averaging 3, 3 averaging 4; 07-102, the sibling: 2; 14-101: 4
      implicit val seed: Seeded = seeded(Round.ratesById(5), 2,
        Seq((1L, Some("07-101-0001"), Seq(3, 3)), (2L, Some("07-102-0002"), Seq(5, 5)),
          (3L, Some("07-101-0003"), Seq(4, 0)), (4L, Some("14-101-0004"), Seq(1, 1))),
        specialNomination = Some("Віа Регіа"))
      val round = seed.round
      recompute.untilClean(round.getId)
      val sub = byRate(round, region = Some("07-101"))
      (sub.query.subRegions must beTrue) and
        bothSources(sub)(ids(_) must_== Seq(3L, 1L)) and
        bothSources(byRate(round, region = Some("07-102")))(ids(_) must_== Seq(2L))
    }

    "read the counts with the files later votes mark, a ✗ given and cleared" in {
      implicit val seed: Seeded = ratedRound()
      val round = seed.round
      val jurors = seed.jurors
      val (second, third) = (jurors(1), jurors(2))
      // 2 rated 4 and 5 (average 4.5); 1 given a ✗ (4, 4, ✗: 8 over 3)
      TestData.rateVote(seed.p(2), second.getId, round.getId, 5)
      TestData.rateVote(seed.p(1), third.getId, round.getId, -1)
      val marked = RoundCounts.state(round.getId).map(_.dirtyFiles)
      val withMark = bothSources(byRate(round))(l =>
        l.files(Pager(1, 7)).map(f => (seed.n(f.pageId), f.worstMarks)) must_==
          Seq(2L -> 0, 4L -> 0, 6L -> 0, 1L -> 1, 5L -> 1, 9L -> 0, 7L -> 1))
      TestData.rateVote(seed.p(1), third.getId, round.getId, 0)
      (marked must beSome(2L)) and withMark and
        bothSources(byRate(round))(ids(_) must_== Seq(2L, 1L, 4L, 6L, 5L, 9L, 7L))
    }

    "read the votes while a recount is pending" in {
      implicit val seed: Seeded = ratedRound()
      val round = seed.round
      // a bulk write's mark: the round is read from its votes until recounted
      sql"UPDATE round SET counts_gen = counts_gen + 1 WHERE id = ${round.getId}".update()
      bothSources(byRate(round), countsUsed = false)(ids(_) must_== Seq(1L, 2L, 4L, 6L, 5L, 9L, 7L))
    }

    "read the votes when a bulk write commits between the generation check and the counts statement" in {
      implicit val seed: Seeded = ratedRound()
      val round = seed.round
      val newcomer =
        TestData.createAccount(User("Juror 4", Unique.email("juror4", "example.org"), None, Set("jury"),
          contestId = Some(round.contestId)))
      // a fourth juror's 5 on 7, inserted as a distribution chunk does: it bumps the round's
      // generation and marks no file. 7 then averages 2.5 with the sum 5, as 5 does: after it
      val withNewVote = Seq(1L, 2L, 4L, 6L, 5L, 7L, 9L)
      val first = byRate(round).withCountsRead(true)
      first.countsSession.beforeRead = () => {
        first.countsSession.beforeRead = () => ()
        TestData.insertVotes(
          Seq(Vote(seed.p(7), newcomer.getId, round.getId, 5, monumentId = Some(seed.monuments("80-102-0007")))))
      }
      val firstIds = ids(first)
      // a list after it, until the recount
      val second = byRate(round, view = GalleryView.FileList).withCountsRead(true)
      val secondIds = ids(second)
      recompute.untilClean(round.getId)
      val third = byRate(round).withCountsRead(true)
      (firstIds must_== withNewVote) and (first.countsUsed must beFalse) and
        (secondIds must_== withNewVote) and (second.countsUsed must beFalse) and
        (ids(third) must_== withNewVote) and (third.countsUsed must beTrue)
    }
  }

  "all the jurors' lists of a yes/no round" should {

    "follow each binary order, ties by page id, whatever the round's score rule" in {
      implicit val seed: Seeded = binaryRound()
      val round = seed.round
      val expected = Map[BinaryOrder, Seq[Long]](
        // 3 (2, 0), 1 (2, 2), 2 (1, 0), 5 (1, 1), 4 (0, 2)
        BinaryOrder.ApprovalsThenRejections -> Seq[Long](3, 1, 2, 5, 4),
        // 3 2, 2 1, 1 and 5 0, 4 -2
        BinaryOrder.Difference -> Seq[Long](3, 2, 1, 5, 4),
        // 1 and 3 2, 2 and 5 1, 4 0
        BinaryOrder.ApprovalsOnly -> Seq[Long](1, 3, 2, 5, 4)
      )
      (expected.keySet must_== BinaryOrder.all.toSet) and forall(BinaryOrder.all) { order =>
        forall(Seq(GalleryView.ByRate, GalleryView.FileList)) { view =>
          bothSources(binary(round, order, view = view))(ids(_) must_== expected(order))
        }
      } and forall(AverageRule.all) { rule =>
        bothSources(binary(round.copy(averageRule = rule)))(ids(_) must_== expected(BinaryOrder.Default))
      }
    }

    "give each file its approvals and rejections, and rank a file list's ties across pages" in {
      implicit val seed: Seeded = binaryRound()
      val round = seed.round
      bothSources(binary(round))(_.files(Pager(1, 5)).map(f => (seed.n(f.pageId), f.approvals, f.rejections)) must_==
        Seq((3L, 2, 0), (1L, 2, 2), (2L, 1, 0), (5L, 1, 1), (4L, 0, 2))) and
        bothSources(binary(round, BinaryOrder.ApprovalsOnly, view = GalleryView.FileList)) { l =>
          val counts = l.rankCounts()
          (1 to 2).map(p => l.ranks(l.files(Pager(p, 5, 3)), counts)) must_==
            Seq(Seq("1-2", "1-2", "3-4"), Seq("3-4", "5"))
        }
    }

    "list the files with a matching vote, in a region, or in file order" in {
      implicit val seed: Seeded = binaryRound()
      val round = seed.round
      bothSources(binary(round, filter = VoteFilter.Rate(1)))(ids(_) must_== Seq(3L, 1L, 2L, 5L)) and
        bothSources(binary(round, filter = VoteFilter.Rate(-1)))(ids(_) must_== Seq(1L, 5L, 4L)) and
        bothSources(binary(round, filter = VoteFilter.Unrated))(ids(_) must_== Seq(3L, 2L, 5L, 4L)) and
        bothSources(binary(round).copy(region = Some("07")))(ids(_) must_== Seq(1L, 2L, 5L)) and
        bothSources(binary(round).copy(region = Some("99")))(_.count() must_== 0) and
        bothSources(byRate(round, order = ListOrder.FileOrder))(ids(_) must_== Seq(4L, 2L, 5L, 1L, 3L))
    }

    "keep the large view's file the filter leaves out in its place among all the files" in {
      implicit val seed: Seeded = binaryRound()
      val round = seed.round
      bothSources(binary(round, filter = VoteFilter.Rate(-1))) { l =>
        Seq(3L, 2L).map(id => l.around(seed.p(id)).map(n => (n.files.map(f => seed.n(f.pageId)), n.index))) must_==
          Seq(Some((Seq(3L, 1L, 5L, 4L), 0)), Some((Seq(1L, 2L, 5L, 4L), 1)))
      }
    }

    "read the counts with the files later votes mark" in {
      implicit val seed: Seeded = binaryRound()
      val round = seed.round
      val jurors = seed.jurors
      // 4 approved by the two jurors who hadn't voted: (2, 2), after 1 by page id
      jurors.drop(2).foreach(j => TestData.rateVote(seed.p(4), j.getId, round.getId, 1))
      bothSources(binary(round))(ids(_) must_== Seq(3L, 1L, 4L, 2L, 5L)) and
        bothSources(binary(round, filter = VoteFilter.Unrated))(ids(_) must_== Seq(3L, 2L, 5L))
    }
  }

  "all the jurors' lists of a criteria round" should {

    "follow its votes' rates, sums of the criteria" in {
      val votes = Seq((1L, Some("07-101-0001"), Seq(7, 3)), (2L, Some("07-101-0002"), Seq(10, 0)),
        (3L, Some("14-101-0003"), Seq(4, 4)))
      implicit val seed: Seeded = seeded(Round.ratesById(5), 2, votes, criteria = true)
      val round = seed.round
      recompute.untilClean(round.getId)
      // averages over the rated: 5, 10, 4
      bothSources(byRate(round))(ids(_) must_== Seq(2L, 1L, 3L)) and
        bothSources(byRate(round, filter = VoteFilter.Rated, region = Some("14")))(ids(_) must_== Seq(3L))
    }
  }
}
