package db.scalikejdbc
package image

import db.scalikejdbc.rewrite.ImageDbNew.SelectionQuery
import scalikejdbc._
import testkit.ScopedRollbackDbSpec
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury.{Image, Vote}

/** A round gallery's region counts ([[SelectionQuery.regionCounts]]): a juror's, and the
  * whole round's, for each rate filter.
  */
class RegionCountsSpec extends ScopedRollbackDbSpec {

  /** An example's round and its juror 1, whose counts [[juror]] reads. */
  private case class Votes(round: Long, juror1: Long)

  /** Files 1-5 of a round of the example's own (their page ids [[Unique.pageIds]]): 1 and 2 in 07, 3 in 14, 4 in the
    * nomination prefix 99, 5 without a monument id. Juror 1 rates 1: 1, 2: -1, 3: 1, 4: 0, 5: 1; juror 2 rates 1: 1,
    * 3: -1. The jurors' accounts are the example's own ([[TestDb.newJurorIds]]).
    */
  private def votes()(implicit session: DBSession): Votes = {
    val round = TestData.insertRound(Round(None, 1, None, newContest().getId)).getId
    val Seq(juror1, juror2) = newJurorIds(2)
    val Seq(p1, p2, p3, p4, p5) = Unique.pageIds(5)
    val ids = Map(p1 -> Some("07-101-0001"), p2 -> Some("07-101-0002"), p3 -> Some("14-101-0003"),
      p4 -> Some("99-141-2306"), p5 -> None)
    TestData.insertImages(ids.toSeq.sortBy(_._1).map { case (id, m) =>
      Image(id, s"File:Image$id.jpg", None, None, 640, 480, m)
    })
    def vote(page: Long, juror: Long, rate: Int) = Vote(page, juror, round, rate, monumentId = ids(page))
    TestData.insertVotes(Seq(vote(p1, juror1, 1), vote(p2, juror1, -1), vote(p3, juror1, 1), vote(p4, juror1, 0),
      vote(p5, juror1, 1), vote(p1, juror2, 1), vote(p3, juror2, -1)))
    Votes(round, juror1)
  }

  private def juror(votes: Votes, rate: Option[Int] = None, rated: Option[Boolean] = None)(
      implicit session: DBSession) =
    SelectionQuery(userId = Some(votes.juror1), roundId = Some(votes.round), rate = rate, rated = rated).regionCounts()

  private def wholeRound(round: Long, rate: Option[Int] = None, rated: Option[Boolean] = None)(
      implicit session: DBSession) =
    SelectionQuery(roundId = Some(round), rate = rate, rated = rated).regionCounts()

  "a juror's region counts" should {

    "count the juror's files per region, without those without a monument id" in AutoRollbackDb { implicit session =>
      val v = votes()
      juror(v) === Map("07" -> 2, "14" -> 1, "99" -> 1)
    }

    "count a rate filter's files, every region kept" in AutoRollbackDb { implicit session =>
      val v = votes()
      juror(v, rate = Some(1)) === Map("07" -> 1, "14" -> 1, "99" -> 0)
      juror(v, rate = Some(-1)) === Map("07" -> 1, "14" -> 0, "99" -> 0)
      juror(v, rate = Some(0)) === Map("07" -> 0, "14" -> 0, "99" -> 1)
      juror(v, rated = Some(true)) === Map("07" -> 1, "14" -> 1, "99" -> 0)
      juror(v, rated = Some(false)) === Map("07" -> 0, "14" -> 0, "99" -> 1)
    }

    "apply rate and rated together just as the gallery does" in AutoRollbackDb { implicit session =>
      val v = votes()
      juror(v, rate = Some(-1), rated = Some(true)) === Map("07" -> 0, "14" -> 0, "99" -> 0)
      juror(v, rate = Some(1), rated = Some(true)) === Map("07" -> 1, "14" -> 1, "99" -> 0)
    }

    "be read from the juror's index alone" in AutoRollbackDb { implicit session =>
      val v = votes()
      val plan = sql"""EXPLAIN SELECT LEFT(SUBSTRING_INDEX(s.monument_id, '-', 1), 3) AS region, SUM(s.rate = 1)
                       FROM vote s WHERE s.jury_id = ${v.juror1} AND s.round_id = ${v.round}
                       GROUP BY region ORDER BY NULL"""
        .map(rs => (rs.stringOpt("key"), rs.stringOpt("Extra").getOrElse(""))).list()
      plan.map(_._1) === Seq(Some(SharedTestDb.voteGalleryIndex))
      plan.head._2 must contain("Using index")
    }
  }

  "a whole round's region counts" should {

    "count a file voted on by several jurors once" in AutoRollbackDb { implicit session =>
      val round = votes().round
      wholeRound(round) === Map("07" -> 2, "14" -> 1, "99" -> 1)
    }

    "apply combined rate filters to the same vote" in AutoRollbackDb { implicit session =>
      val round = votes().round
      wholeRound(round, rate = Some(-1), rated = Some(true)) === Map("07" -> 0, "14" -> 0, "99" -> 0)
    }

    "count the files a rate filter lists: those with such a vote" in AutoRollbackDb { implicit session =>
      val round = votes().round
      wholeRound(round, rate = Some(1)) === Map("07" -> 1, "14" -> 1, "99" -> 0)
      wholeRound(round, rate = Some(-1)) === Map("07" -> 1, "14" -> 1, "99" -> 0)
      wholeRound(round, rated = Some(true)) === Map("07" -> 1, "14" -> 1, "99" -> 0)
    }
  }
}
