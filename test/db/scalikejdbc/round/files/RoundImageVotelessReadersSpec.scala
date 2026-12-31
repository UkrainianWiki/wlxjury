package db.scalikejdbc
package round
package files

import controllers.{GalleryView, RoundList}
import db.scalikejdbc.rewrite.ImageDbNew.SelectionQuery
import db.scalikejdbc.rewrite.RoundImageQuery
import scalikejdbc._
import services.counts.RoundCountsRecompute
import services.distribution.DistributionSource
import services.distribution.RoundDistributionHandler.PrevVotes
import testkit.ScopedDbSpec
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury.{ContestJury, Image, Vote}

import scala.annotation.tailrec
import scala.concurrent.duration._

/** The readers of `round_image` as a round's file list, with a file `in` the round and no votes
  * (P3-1, invariant 8 ended: a file filled and not distributed yet), each as the round-editing
  * plan's §6.1 table says: the votes' and the counts' lists leave it out; the counts of the
  * round's files, its files and the per-author and conflict-of-interest reads include it; a next
  * round takes it unfiltered only; a re-fill never adds it again; the recompute gives it zero
  * counts. Service-level reads: committed, each example on its own rows (testing practices §2.1a), not AutoRollback.
  */
class RoundImageVotelessReadersSpec extends ScopedDbSpec {

  private def exec(statement: SQLSyntax): Unit = sql"$statement".update(): Unit

  /** Files 1-3 by "Author1".."Author3"; files 1 and 2 voted by two jurors (1 rated yes), file 3
    * `in` with no votes, as a fill leaves it: the round and the page ids of files 1 to 4 ([[Unique.pageIds]],
    * ascending), file 4 not inserted.
    */
  private def setUp(): (Round, Seq[Long]) = {
    implicit val contest: ContestJury = newContest()
    val round = TestData.insertRound(Round(None, 1, None, contest.getId, active = true))
    val r = round.getId
    val jurors = createUsers("jury", 1, 2).map(_.getId)
    val files = Unique.pageIds(4)
    val Seq(p1, p2, p3, _) = files
    TestData.insertImages(Seq(p1, p2, p3).zip(1 to 3).map { case (id, i) =>
      Image(id, s"File:Image$i.jpg", None, None, 640, 480, Some(s"07-101-000$i"), author = Some(s"Author$i"))
    })
    TestData.insertVotes(for (p <- Seq(p1, p2); j <- jurors) yield Vote(p, j, r, if (p == p1) 1 else 0))
    exec(sqls"""INSERT INTO round_image (round_id, page_id, status, added_how, monument_id)
                SELECT $r, page_id, 'in', 'fill', monument_id FROM images WHERE page_id = $p3""")
    // this round's recount only, so a spec beside this one that reads a round it just made dirty still sees it dirty;
    // a pass leaves a round another transaction holds (busy) for a later tick, as the background job's next one
    // recounts it, so a pass that met it busy repeats, as those ticks would, until it is clean; one that didn't must
    // have cleaned it
    val recompute = new RoundCountsRecompute(RoundCountsRecompute.Settings(background = false))
    val deadline = 10.seconds.fromNow
    @tailrec def recount(): Unit = {
      val summary = recompute.untilClean(r)
      if (!RoundCounts.isClean(r)) {
        if (summary.busy == 0)
          throw new IllegalStateException(s"round $r not clean after a pass that met no busy round: $summary")
        if (deadline.isOverdue())
          throw new IllegalStateException(s"round $r still busy after ${10.seconds}: $summary")
        Thread.sleep(50)
        recount()
      }
    }
    recount()
    (round, files)
  }

  "a file in a round with no votes" should {

    "be left out of the counts path's lists, the vote source and the CSV's votes" in {
      val (round, Seq(p1, p2, p3, _)) = setUp()
      val r = round.getId
      val list = RoundList(round, 0, view = GalleryView.FileList)
      val counted = RoundImageQuery.of(list.query, binary = true, list.rankKey.columns.map(_._1)).get
      (counted.pageIds() === Seq(p1, p2).filter(counted.pageIds().contains)) and
        (counted.pageIds() must not(contain(p3))) and (counted.count() === 2) and
        (SelectionQuery(roundId = Some(r)).list().map(_.pageId).distinct must not(contain(p3))) and
        (VoteJdbc.byRound(r).map(_.pageId).distinct.sorted === Seq(p1, p2))
    }

    "be counted and listed among the round's files, per author and for conflicts of interest" in {
      val (round, Seq(p1, p2, p3, _)) = setUp()
      val r = round.getId
      val authors = AuthorStats.ofRound(round).map(row => row.author -> row.files).toMap
      (RoundImageJdbc.countIn(r) === 3L) and (RoundImageJdbc.countsIn(Seq(r)) === Map(r -> 3)) and
        (ImageJdbc.imageCountByRounds(Seq(r)) === Map(r -> 3)) and
        (ImageJdbc.byRound(r).map(_.pageId) === List(p1, p2, p3)) and
        (authors.get(Some("Author3")) === Some(1)) and
        (CoiMembers.roundFiles(r, Map("Author3" -> CoiMembers.Member(1L, "Author3", "jury"))).map(_._1) === Seq(p3))
    }

    "not pass to a next round, unfiltered or by a rate filter, and never be filled again" in {
      val (round, files) = setUp()
      val r = round.getId
      val filled = (DistributionSource.previousCount(Seq(r), PrevVotes(), Nil),
        DistributionSource.previousCount(Seq(r), PrevVotes(rated = true), Nil))
      TestData.insertImages(Seq(Image(files(3), "File:Image4.jpg", None, None, 640, 480, Some("07-101-0004"))))
      val category = sql"INSERT INTO category (title) VALUES (${Unique.name("Images of the contest")})"
        .updateAndReturnGeneratedKey()
      files.foreach(p => exec(sqls"INSERT INTO category_members (category_id, page_id) VALUES ($category, $p)"))
      // given to no juror there: not one of its files for a next round (the candidates read votes)
      (filled === ((2L, 1L))) and
        (DistributionSource.previousWindow(Seq(r), PrevVotes(), 0L, 10, Nil).size === 2) and
        // a fill of the round adds only file 4; a round leaving this one out leaves out file 3 too
        (DistributionSource.categoryCandidates(category, 0L, files(3), r, Nil).map(_.pageId) ===
          Seq(files(3))) and
        (DistributionSource.categoryCount(category, Seq(r)) === 1L)
    }

    "get zero counts from the recompute, keeping invariant 5" in {
      val (round, Seq(_, _, p3, _)) = setUp()
      val r = round.getId
      (RoundCounts.of(r, p3) === Some(RoundCounts.Counts.Zero)) and (RoundCounts.isClean(r) must beTrue) and
        (RoundImageInvariants.violations(r) must beEmpty)
    }
  }
}
