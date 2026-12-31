package controllers
package round.files.list

import db.scalikejdbc._
import scalikejdbc._
import testkit.TestData
import testkit.{ScopedDbSpec, Unique}
import ua.org.wikimedia.wlx.jury._

/** A file's place in a juror's own list and the files around it ([[RoundList.position]],
  * [[RoundList.around]], read from the file's row and a count of the rows ordered before it), and
  * how a vote moves it ([[RoundList.voteMoved]]): fixed places on a few files for each rule the
  * order, the region, the filter and the juror's own votes give. All the jurors' lists are
  * [[GroupedListSpec]]'s; a juror's list's pages, its plain neighbours and the vote moves of an
  * unfiltered rated list are [[RoundListDbSpec]]'s, its orders by vote time [[VoteTimeOrderDbSpec]]'s.
  */
class JurorListPlacesSpec extends ScopedDbSpec {

  /** A round, its jurors and its files' numbering: file `n` (a number below [[MaxFile]], as the examples name them) is
    * at page id `base + n`, from page ids [[Unique]] allocated for the example (so in the same order).
    */
  private case class Fixture(round: Round, jurors: Seq[User], base: Long) {
    def juror: User = jurors.head

    /** The page id of file `n`. */
    def p(n: Long): Long = base + n

    /** The file number of a page id. */
    def n(pageId: Long): Long = pageId - base

    /** File `n`, `File:Image<page id>.jpg`. */
    def image(n: Long, monumentId: Option[String]): Image =
      Image(p(n), s"File:Image${p(n)}.jpg", None, None, 640, 480, monumentId)
  }

  private val MaxFile = 100

  /** A rated round's files (page id, monument id) with the juror's rates, and another juror's votes
    * on two of them and on page 60, which the juror hasn't:
    *
    *   - 50 `07-101-0002` 5
    *   - 90 none 3, 80 empty 3, 12 and 31 `07-101-0001` 3, 20 `14-101-0001` 3 (the other juror's 5 on 12)
    *   - 40 `07-102-0001` 1
    *   - 10 `14-101-0002` 0 (the other juror's 4)
    *   - 60 `07-101-0003`: the other juror's 4 only
    */
  private def ratedFiles(): Fixture = {
    val f = roundOf(Round.ratesById(5), 2)
    val (round, juror, other) = (f.round, f.juror, f.jurors(1))
    val files = Seq(
      (50L, Some("07-101-0002"), 5), (90L, None, 3), (80L, Some(""), 3), (12L, Some("07-101-0001"), 3),
      (31L, Some("07-101-0001"), 3), (20L, Some("14-101-0001"), 3), (40L, Some("07-102-0001"), 1),
      (10L, Some("14-101-0002"), 0))
    val images = (files.map { case (id, m, _) => id -> m } :+ (60L -> Some("07-101-0003"))).map { case (id, m) =>
      id -> f.image(id, m)
    }
    TestData.insertImages(images.map(_._2))
    val byId = images.toMap
    TestData.insertVotes(files.map { case (id, _, rate) => Vote(byId(id), juror, round, rate) } ++
      Seq(12L -> 5, 10L -> 4, 60L -> 4).map { case (id, rate) => Vote(byId(id), other, round, rate) })
    f
  }

  private def roundOf(rates: Rates, jurors: Int): Fixture = {
    val contest = TestData.insertContest("WLM", 2026, "Ukraine")
    val round = TestData.insertRound(Round(None, 1, contestId = contest.getId, rates = rates, active = true))
    Fixture(round,
      (1 to jurors).map(n =>
        TestData.createAccount(User(s"Juror $n", Unique.email(s"juror$n", "example.org"), None, Set("jury"),
          contestId = contest.id))),
      Unique.pageIds(MaxFile).head - 1)
  }

  private def list(f: Fixture, order: ListOrder = ListOrder.ByRate, filter: VoteFilter = VoteFilter.All,
      region: Option[String] = None) = RoundList(f.round, f.juror.getId, region, filter, order)

  /** Each file's place: the list's files in order (by number) are at 0, 1, 2, ... */
  private def places(l: RoundList, ordered: Seq[Long])(implicit f: Fixture) =
    ordered.map(n => l.position(f.p(n))) must_== ordered.indices.map(Some(_))

  /** The files around file `n` (by number), its index among them, its place and the strip's files after it. */
  private def around(l: RoundList, n: Long)(implicit f: Fixture) =
    l.around(f.p(n)).map(a => (a.files.map(x => f.n(x.pageId)), a.index, a.position, a.following.map(x => f.n(x.pageId))))

  "a file's place in a juror's list" should {

    "follow the rate, equal rates in file order: no monument id first, an empty one next, one monument's files by page id" in {
      implicit val f: Fixture = ratedFiles()
      val byRate = list(f)
      // the other juror's 5 on 12 leaves it among the juror's 3s
      places(byRate, Seq(50L, 90L, 80L, 12L, 31L, 20L, 40L, 10L)) and
        (around(byRate, 12L) must beSome((Seq(90L, 80L, 12L, 31L, 20L), 2, 3, Seq(31L, 20L, 40L, 10L)))) and
        (around(byRate, 31L) must beSome((Seq(80L, 12L, 31L, 20L, 40L), 2, 4, Seq(20L, 40L, 10L))))
    }

    "follow file order: by monument id, none first, then page id; a vote never moves a file" in {
      implicit val f: Fixture = ratedFiles()
      val fileOrder = list(f, ListOrder.FileOrder)
      places(fileOrder, Seq(90L, 80L, 12L, 31L, 50L, 40L, 20L, 10L)) and
        (around(fileOrder, 90L) must beSome((Seq(90L, 80L, 12L, 31L, 50L), 0, 0, Seq(80L, 12L, 31L, 50L, 40L)))) and
        (around(fileOrder, 10L) must beSome((Seq(40L, 20L, 10L), 2, 7, Nil)))
    }

    "be by rate in a binary order or by the latest comment, which are not a juror's orders" in {
      implicit val f: Fixture = ratedFiles()
      forall(Seq(ListOrder.Binary(BinaryOrder.Difference), ListOrder.LatestComment)) { order =>
        places(list(f, order), Seq(50L, 90L, 80L, 12L, 31L, 20L, 40L, 10L))
      }
    }

    "be among the region's files, none for a file of another region or without one" in {
      implicit val f: Fixture = ratedFiles()
      val r07 = list(f, region = Some("07"))
      val r14 = list(f, ListOrder.FileOrder, region = Some("14"))
      places(r07, Seq(50L, 12L, 31L, 40L)) and
        (around(r07, 31L) must beSome((Seq(50L, 12L, 31L, 40L), 2, 2, Seq(40L)))) and
        (Seq(20L, 90L, 80L).map(n => r07.position(f.p(n))) must_== Seq(None, None, None)) and
        (r07.around(f.p(20)) must beNone) and
        places(r14, Seq(20L, 10L)) and (r14.position(f.p(50)) must beNone)
    }

    "be where it would be for a file of the juror's that the filter leaves out" in {
      implicit val f: Fixture = ratedFiles()
      val threes = list(f, filter = VoteFilter.Rate(3))
      val threesIn07 = list(f, filter = VoteFilter.Rate(3), region = Some("07"))
      places(threes, Seq(90L, 80L, 12L, 31L, 20L)) and
        (Seq(50L, 40L, 10L).map(n => threes.position(f.p(n))) must_== Seq(Some(0), Some(5), Some(5))) and
        // the large view keeps it in that place, among the list's files
        (around(threes, 40L) must beSome((Seq(31L, 20L, 40L), 2, 5, Nil))) and
        (Seq(50L, 12L, 31L, 40L).map(n => threesIn07.position(f.p(n))) must_== Seq(Some(0), Some(0), Some(1),
          Some(2))) and
        // the rated: any vote; the unrated: the one file without
        places(list(f, filter = VoteFilter.Rated), Seq(50L, 90L, 80L, 12L, 31L, 20L, 40L)) and
        (list(f, filter = VoteFilter.Rated).position(f.p(10)) must beSome(7)) and
        places(list(f, filter = VoteFilter.Unrated), Seq(10L)) and
        (list(f, filter = VoteFilter.Unrated).position(f.p(50)) must beSome(0))
    }

    "be none for another juror's file, in any order, region or filter: the juror's own votes only" in {
      implicit val f: Fixture = ratedFiles()
      val lists = Seq(list(f), list(f, ListOrder.FileOrder), list(f, region = Some("07")),
        list(f, filter = VoteFilter.Rated), list(f, ListOrder.LatestVote))
      forall(lists) { l =>
        (l.position(f.p(60)) must beNone) and (l.around(f.p(60)) must beNone) and (l.position(99999L) must beNone)
      }
    }

    "follow vote times a millisecond apart, the untimed after the timed, the unrated last" in {
      implicit val f: Fixture = roundOf(Round.ratesById(5), 1)
      val (round, juror) = (f.round, f.juror)
      val images = (1 to 5).map(i => f.image(i.toLong, Some(s"07-101-000$i")))
      TestData.insertImages(images)
      TestData.insertVotes(images.zip(Seq(3, 3, 3, 2, 0)).map { case (image, rate) =>
        Vote(image, juror, round, rate)
      })
      // 1 at 10:00:00.000, 3 at .001, 2 at .002; 4 rated before vote times were kept (V97), 5 unrated
      sql"""UPDATE vote SET voted_at = IF(page_id > ${f.p(3)}, NULL, TIMESTAMP '2026-11-01 10:00:00' +
                INTERVAL (CASE page_id WHEN ${f.p(1)} THEN 0 WHEN ${f.p(3)} THEN 1000 ELSE 2000 END) MICROSECOND)
              WHERE round_id = ${round.getId}""".update()
      val latest = RoundList(round, juror.getId, order = ListOrder.LatestVote)
      val oldest = RoundList(round, juror.getId, order = ListOrder.OldestVote)
      places(latest, Seq(2L, 3L, 1L, 4L, 5L)) and
        (around(latest, 3L) must beSome((Seq(2L, 3L, 1L, 4L, 5L), 1, 1, Seq(1L, 4L, 5L)))) and
        places(oldest, Seq(4L, 1L, 3L, 2L, 5L)) and
        (around(oldest, 3L) must beSome((Seq(4L, 1L, 3L, 2L, 5L), 2, 2, Seq(2L, 5L))))
    }
  }

  "a vote's move in a juror's list" should {

    "be a move among the region's files" in {
      implicit val f: Fixture = ratedFiles()
      val r07 = list(f, region = Some("07"))
      val before = r07.position(f.p(40))
      TestData.rateVote(f.p(40), f.juror.getId, f.round.getId, 5)
      // 40's 5 ties with 50, whose monument id comes first: from the last of four to the second
      (before must beSome(3)) and (r07.voteMoved(f.p(40), 3, 5) must beSome(MovedVote(f.p(40), out = false, 5))) and
        (r07.position(f.p(40)) must beSome(1))
    }

    "in a yes/no round, be by rate: yes, unrated, no; a no takes a file out of the selected" in {
      implicit val f: Fixture = roundOf(Round.binaryRound, 1)
      val (round, juror) = (f.round, f.juror)
      val images = (1 to 4).map(i => f.image(i.toLong, Some(s"07-101-000$i")))
      TestData.insertImages(images)
      TestData.insertVotes(images.zip(Seq(1, -1, 0, 1)).map { case (image, rate) =>
        Vote(image, juror, round, rate)
      })
      val byRate = RoundList(round, juror.getId)
      val selected = RoundList(round, juror.getId, filter = VoteFilter.Rate(1), order = ListOrder.FileOrder)
      val placesBefore = places(byRate, Seq(1L, 4L, 3L, 2L)) and places(selected, Seq(1L, 4L))
      TestData.rateVote(f.p(4), juror.getId, round.getId, -1)
      placesBefore and
        (selected.voteMoved(f.p(4), 1, -1) must beSome(MovedVote(f.p(4), out = true, -1))) and
        (byRate.voteMoved(f.p(4), 1, -1) must beSome(MovedVote(f.p(4), out = false, -1))) and
        places(byRate, Seq(1L, 3L, 2L, 4L))
    }
  }
}
