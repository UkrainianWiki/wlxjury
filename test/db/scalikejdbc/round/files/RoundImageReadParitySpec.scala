package db.scalikejdbc
package round
package files

import db.scalikejdbc.rewrite.ImageDbNew.SelectionQuery
import org.intracer.wmua.{Image, Vote}
import org.scalawiki.wlx.dto.Monument
import scalikejdbc._
import services.distribution.DistributionSource
import services.distribution.RoundDistributionHandler.PrevVotes
import services.imports.DeletedFiles
import testkit.DbSpec
import testkit.TestData
import testkit.Unique

import scala.util.Random

/** The "which images" reads P1 moved from grouping the votes to round_image (V84), against the
  * queries they replaced, kept here as the reference, on the same data: random votes in four
  * rounds written through the app's writers (distribution inserts, files deleted on Commons in
  * open rounds and restored, a file moved between rounds, a file and the unrated votes removed),
  * plus votes without a page id and of a round that doesn't exist, which no read lists.
  */
class RoundImageReadParitySpec extends DbSpec {
  private def q[A](statement: SQLSyntax)(
      f: WrappedResultSet => A): List[A] = sql"$statement".map(f).list()

  // ── the replaced queries ────────────────────────────────────────────────

  private object Old {
    def imageCountByRounds(roundIds: Seq[Long]): Map[Long, Int] =
      q(sqls"SELECT s.round_id, COUNT(DISTINCT s.page_id) FROM vote s WHERE s.round_id IN ($roundIds) GROUP BY s.round_id")(
        rs =>
          rs.long(1) -> rs.int(2)).toMap

    def byRound(roundId: Long): Set[Long] =
      q(sqls"SELECT DISTINCT i.page_id FROM images i JOIN vote s ON i.page_id = s.page_id WHERE s.round_id = $roundId")(
        _.long(1)).toSet

    def regions(roundId: Long, sub: Boolean): Set[String] =
      if (sub) q(sqls"""SELECT DISTINCT m.adm1 FROM vote s JOIN monument m ON m.id = s.monument_id
                        WHERE m.adm1 IS NOT NULL AND s.round_id = $roundId""")(_.string(1)).toSet
      else q(sqls"""SELECT DISTINCT r FROM (SELECT NULLIF(LEFT(SUBSTRING_INDEX(s.monument_id, '-', 1), 3), '') r
                    FROM vote s WHERE s.round_id = $roundId) x WHERE r IS NOT NULL""")(_.string(1)).toSet

    def coiFiles(roundId: Long, authors: Seq[String]): Seq[Long] =
      q(sqls"""SELECT i.page_id FROM (
                 SELECT page_id FROM vote WHERE round_id = $roundId
                 UNION SELECT page_id FROM vote_aside WHERE round_id = $roundId) p
               JOIN images i ON i.page_id = p.page_id
               WHERE i.author IN ($authors) ORDER BY i.page_id""")(_.long(1))

    private def hasVotes(table: SQLSyntax, roundId: Long) =
      sqls"EXISTS (SELECT 1 FROM $table v WHERE v.round_id = $roundId AND v.page_id = i.page_id)"

    def deletedFileCounts(roundId: Long): (Int, Int) =
      q(sqls"""SELECT COUNT(*), COALESCE(SUM(${hasVotes(sqls"vote", roundId)}), 0) FROM images i
               WHERE i.deleted_at IS NOT NULL
                 AND (${hasVotes(sqls"vote", roundId)} OR ${hasVotes(sqls"vote_aside", roundId)})""")(rs =>
        rs.int(1) -> rs.int(2)).head

    def roundsOf(pageIds: Seq[Long]): Set[Long] =
      q(sqls"SELECT DISTINCT round_id FROM vote WHERE page_id IN ($pageIds)")(_.long(1)).toSet

    def inRound(roundId: Long, pageId: Long): Boolean =
      q(sqls"SELECT EXISTS(SELECT 1 FROM vote WHERE round_id = $roundId AND page_id = $pageId)")(_.boolean(1)).head

    def previousPages(prevIds: Seq[Long]): Seq[Long] =
      // the windows' `page_id > cursor` left out a vote without a page id
      q(sqls"SELECT DISTINCT s.page_id FROM vote s WHERE s.round_id IN ($prevIds) AND s.page_id > 0 ORDER BY s.page_id")(
        _.long(1))

    /** The distribution's count check: the round's files with votes, and those only aside. */
    def imageCount(roundId: Long): Long =
      q(sqls"SELECT COUNT(DISTINCT page_id) FROM vote WHERE round_id = $roundId")(_.long(1)).head +
        q(sqls"""SELECT COUNT(DISTINCT d.page_id) FROM vote_aside d WHERE d.round_id = $roundId
                 AND NOT EXISTS (SELECT 1 FROM vote s WHERE s.round_id = $roundId AND s.page_id = d.page_id)""")(
          _.long(1)).head
  }

  // ── the data ───────────────────────────────────────────────────────────

  private val authors = Seq("Alice", "Bob")

  /** The spec's range of monument numbers ([[Unique.monuments]]): 60 blocks, six an example. */
  private val MonumentRange = 4700 to 5299

  /** 60 files in regions 07 (07-101, 07-102) and 14, every 9th without a monument id, every
    * 5th by Alice or Bob; rounds 1-4 (4 closed), 5 jurors, each round a random subset of the
    * files to 1-3 jurors with random rates; then the app's bulk writers. The rounds and the files' page ids
    * ([[Unique.pageIds]], ascending: file `n`'s is `pages(n - 1)`); the monuments' numbers the example's own, six
    * blocks of [[Unique.monuments]] (file `n`'s in block `(n - 1) / 10`).
    */
  private def setUp(seed: Int): (Seq[Long], Seq[Long]) = {
    val pages = Unique.pageIds(60)
    val blocks = Seq.fill(6)(Unique.monuments(MonumentRange))
    def monumentOf(prefix: String, n: Int) = blocks((n - 1) / 10)(f"$prefix${(n - 1) % 10}%04d")
    val contest = TestData.insertContest("WLM", 2026, "Ukraine")
    val rounds = (1 to 4).map(n =>
      TestData.insertRound(Round(None, n, contestId = contest.getId, active = n != 4)).getId)
    val jurors = (1 to 5).map(n =>
      TestData.createAccount(User(s"Juror $n", Unique.email(s"juror$n"), None, Set("jury"), contestId = contest.id)))
    val images = (1 to 60).map { n =>
      val monument = n match {
        case _ if n % 9 == 0 => None
        case _ if n % 3 == 0 => Some(monumentOf("14-101-", n))
        case _ if n % 3 == 1 => Some(monumentOf("07-101-", n))
        case _               => Some(monumentOf("07-102-", n))
      }
      Image(pages(n - 1), s"File:Image$n.jpg", None, None, 640, 480, monument,
        author = if (n % 5 == 0) Some(authors(n % 2)) else None)
    }
    TestData.insertImages(images)
    val monuments = images.flatMap(_.monumentId)
    TestData.insertMonuments(monuments.map(id => new Monument(id = id, name = s"M $id", page = "T")))
    sql"UPDATE monument SET adm1 = SUBSTR(id, 1, 6) WHERE id IN ($monuments)".update()
    val random = new Random(seed)
    rounds.foreach { roundId =>
      val round = roundDao.findById(roundId).get
      val votes = images.filter(_ => random.nextInt(4) > 0).flatMap { image =>
        random.shuffle(jurors).take(1 + random.nextInt(3)).map(j => Vote(image, j, round, random.nextInt(3) - 1))
      }
      TestData.insertVotes(votes)
    }
    // votes no read lists: without a page id, and of a round that doesn't exist
    sql"INSERT INTO vote (page_id, rate, jury_id, round_id, monument_id) VALUES (NULL, 1, 1, ${rounds.head}, '07-101-9999')".update()
    // (999: below the database's first id, 1,000,000)
    sql"INSERT INTO vote (page_id, rate, jury_id, round_id, monument_id) VALUES (${pages.head}, 1, 1, 999, '07-101-0001')"
      .update()
    // files deleted on Commons: aside in the open rounds; some restored
    val deleted = (1 to 60).filter(_ => random.nextInt(6) == 0)
    DB.localTx(implicit s => DeletedFiles.markDeleted(deleted.map(n => pages(n - 1))))
    DB.localTx(implicit s => DeletedFiles.restore(deleted.filter(_ % 2 == 0).map(n => pages(n - 1))))
    // a file moved, one removed, the unrated votes of round 3
    TestVoteWrites.setRound(pages(6), rounds(0), rounds(1))
    TestVoteWrites.removeImage(pages(10), rounds(1))
    TestVoteWrites.removeUnrated(rounds(2))
    // the reference queries read the votes, where a file with no votes left is in no round; since
    // P3-1 its row stays (a file filled and not distributed yet), which RoundImageVotelessReadersSpec
    // checks reader by reader: left out here, so the two models compare (the example's rounds only: that spec's
    // rows are committed beside it)
    sql"""DELETE ri FROM round_image ri WHERE ri.round_id IN ($rounds) AND ri.status <> 'dq'
             AND NOT EXISTS (SELECT 1 FROM vote v WHERE v.round_id = ri.round_id AND v.page_id = ri.page_id)
             AND NOT EXISTS (SELECT 1 FROM vote_aside d WHERE d.round_id = ri.round_id AND d.page_id = ri.page_id)"""
      .update()
    (rounds, pages)
  }

  "the reads backed by round_image" should {

    "give what the vote-based queries gave, over random data" in {
      forall(Seq(1, 2, 3)) { seed =>
        val (rounds, pages) = setUp(seed)
        // its vote without a page id goes after the reads: a whole-table reader of another spec in this fork
        // (SelectionSpec's findAll) can't read a vote without one
        try {
          val members = authors.zipWithIndex.map { case (a, i) =>
            a -> CoiMembers.Member(i.toLong + 1, a, "board")
          }.toMap
          (forall(rounds)(r => RoundImageInvariants.violations(r) must beEmpty)) and
            (ImageJdbc.imageCountByRounds(rounds) === Old.imageCountByRounds(rounds)) and
            forall(rounds) { r =>
              (ImageJdbc.byRound(r).map(_.pageId).toSet === Old.byRound(r)) and
                (SelectionQuery(roundId = Some(r)).byRegionStat().keySet === Old.regions(r, sub = false)) and
                (SelectionQuery(roundId = Some(r), subRegions = true).byRegionStat().keySet === Old.regions(r,
                  sub = true)) and
                (CoiMembers.roundFiles(r, members).map(_._1) === Old.coiFiles(r, authors)) and
                (ImageJdbc.roundDeletedFileCounts(r) === Old.deletedFileCounts(r)) and
                (pages.filter(p => VoteJdbc.inRound(r, p, None)) === pages.filter(p => Old.inRound(r, p))) and
                (RoundImageJdbc.countAll(r) === Old.imageCount(r))
            } and
            forall(Seq(rounds.take(1), rounds.take(2), rounds.drop(2))) { prev =>
              val all = Old.previousPages(prev)
              val votes = PrevVotes()
              val windows = Iterator.iterate(DistributionSource.previousWindow(prev, votes, 0L, 7, Nil))(w =>
                DistributionSource.previousWindow(prev, votes, w.last, 7, Nil)).takeWhile(_.size > 0).toSeq
              (DistributionSource.previousCount(prev, votes, Nil) === all.size.toLong) and
                (windows.map(_.size).sum === all.size) and
                (windows.map(_.last) === all.grouped(7).map(_.last).toSeq)
            } and
            {
              val open = DB.localTx(implicit s => ImageJdbc.lockOpenRoundsOf(pages))
              val openRounds = rounds.filter(r => roundDao.findById(r).exists(_.active)).toSet
              open === (Old.roundsOf(pages) intersect openRounds)
            }
        } finally sql"DELETE FROM vote WHERE page_id IS NULL AND round_id IN ($rounds)".update()
      }
    }
  }
}
