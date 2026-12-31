package services.imports

import db.scalikejdbc._
import scalikejdbc._
import testkit.ScopedDbSpec
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury.{ContestJury, Image}

/** Files deleted on Commons and restored: their votes in the open rounds moved aside, and
  * all of them back; the other rounds' votes moved aside when they open.
  */
class DeletedFilesSpec extends ScopedDbSpec {

  private def image(id: Long) = Image(id, s"File:Image$id.jpg", None, None, 640, 480, Some(s"07-101-000$id"))

  /** Images 1 and 2, each voted on by two jurors in two active rounds. Returns the round ids, the jurors' ids, the
    * page ids of images 1, 2 and 3 (an example's own, [[Unique.pageIds]]; image 3 not inserted) and the contest.
    */
  private def setUp(): (Seq[Long], Seq[Long], Seq[Long], ContestJury) = {
    implicit val contest: ContestJury = newContest()
    val rounds = (1 to 2).map(n =>
      TestData.insertRound(Round(None, n, None, contest.getId, createdAt = now, active = true)).getId)
    val jurors = createUsers("jury", 1, 2).map(_.getId)
    val pages @ Seq(p1, p2, _) = Unique.pageIds(3)
    val images = Seq(image(p1), image(p2))
    TestData.insertImages(images)
    for (img <- images; r <- rounds; j <- jurors)
      TestData.insertVote(img.pageId, rate = 1, juryId = j, roundId = r, monumentId = img.monumentId)
    (rounds, jurors, pages, contest)
  }

  private def setRound(roundId: Long, set: SQLSyntax): Unit =
    sql"UPDATE round SET $set WHERE id = $roundId".update()

  private def rows(table: String, pageId: Long, roundId: Long): Seq[Int] =
    SQL(s"SELECT rate FROM $table WHERE page_id = ? AND round_id = ? ORDER BY jury_id")
      .bind(pageId, roundId).map(_.int(1)).list()

  private def monumentIds(table: String, pageId: Long): Seq[Option[String]] =
    SQL(s"SELECT monument_id FROM $table WHERE page_id = ?").bind(pageId).map(_.stringOpt(1)).list()

  private def deletedAt(pageId: Long) =
    sql"SELECT deleted_at FROM images WHERE page_id = $pageId".map(_.timestampOpt(1)).single().flatten

  "markDeleted" should {

    "move aside the votes in the open rounds only" in {
      val (Seq(r1, r2), _, Seq(p1, p2, p3), _) = setUp()
      setRound(r2, sqls"active = 0") // finished, or not started yet

      DB.localTx(implicit s => DeletedFiles.markDeleted(Seq(p1))) === Seq(r1)

      deletedAt(p1) must beSome
      rows("vote", p1, r1) must beEmpty
      rows("vote_aside", p1, r1) === Seq(1, 1)
      rows("vote", p1, r2) === Seq(1, 1)
      rows("vote", p2, r1) === Seq(1, 1)
    }

    "count a round being created, or frozen while active, as open" in {
      val (Seq(r1, r2), _, Seq(p1, p2, p3), _) = setUp()
      setRound(r1, sqls"active = 0, distributing = 1")
      setRound(r2, sqls"active = 0, freeze_count = 1, active_before_freeze = 1")

      DB.localTx(implicit s => DeletedFiles.markDeleted(Seq(p1))).toSet === Set(r1, r2)
      rows("vote", p1, r1) must beEmpty
      rows("vote", p1, r2) must beEmpty
    }

    "keep the current votes of a file deleted again, not those moved aside before" in {
      val (Seq(r1, r2), jurors, Seq(p1, p2, p3), _) = setUp()
      DB.localTx(implicit s => DeletedFiles.markDeleted(Seq(p1)))
      DB.localTx(implicit s => DeletedFiles.restore(Seq(p1)))
      jurors.foreach(j => TestData.rateVote(p1, j, r2, 5))

      DB.localTx(implicit s => DeletedFiles.markDeleted(Seq(p1))).toSet === Set(r1, r2)

      rows("vote", p1, r2) must beEmpty
      rows("vote_aside", p1, r2) === Seq(5, 5)
      rows("vote_aside", p1, r1) === Seq(1, 1)
    }

    "keep the monument id of the votes moved aside in step with the image" in {
      val (_, _, Seq(p1, _, _), _) = setUp()
      DB.localTx(implicit s => DeletedFiles.markDeleted(Seq(p1)))
      ImageJdbc.updateMonumentId(p1, "07-101-0099")

      monumentIds("vote_aside", p1).distinct === Seq(Some("07-101-0099"))
      DB.localTx(implicit s => DeletedFiles.restore(Seq(p1)))
      monumentIds("vote", p1).distinct === Seq(Some("07-101-0099"))
    }
  }

  "a round that opens" should {

    "move aside the votes of the files deleted while it was closed" in {
      val (Seq(r1, r2), _, Seq(p1, p2, p3), _) = setUp()
      setRound(r2, sqls"active = 0")
      DB.localTx(implicit s => DeletedFiles.markDeleted(Seq(p1)))

      Round.setActiveGuarded(r2, active = true) must beTrue

      rows("vote", p1, r2) must beEmpty
      rows("vote_aside", p1, r2) === Seq(1, 1)
      rows("vote", p2, r2) === Seq(1, 1)
      RoundImageCounts.get(Seq(r2))(ImageJdbc.imageCountByRounds)(r2) === 1
      rows("vote_aside", p1, r1) === Seq(1, 1)
    }

    "count as opening when it is frozen, to be active when unfrozen" in {
      val (Seq(_, r2), _, Seq(p1, p2, p3), _) = setUp()
      setRound(r2, sqls"active = 0, freeze_count = 1, active_before_freeze = 0")
      DB.localTx(implicit s => DeletedFiles.markDeleted(Seq(p1)))
      rows("vote", p1, r2) === Seq(1, 1)

      Round.setActiveGuarded(r2, active = true)
      rows("vote", p1, r2) must beEmpty
    }
  }

  "votes moved into an open round" should {

    "be moved aside there when a deleted file's are set to it from a finished round" in {
      val (Seq(_, r2), _, Seq(p1, p2, p3), created) = setUp()
      setRound(r2, sqls"active = 0")
      DB.localTx(implicit s => DeletedFiles.markDeleted(Seq(p1)))
      implicit val contest: ContestJury = created
      val r3 = TestData.insertRound(Round(None, 3, None, contest.getId, createdAt = now, active = true)).getId

      TestVoteWrites.setRound(p1, r2, r3)
      rows("vote", p1, r3) must beEmpty
      rows("vote_aside", p1, r3) === Seq(1, 1)
    }

    "stay in a round that isn't open" in {
      val (Seq(r1, r2), _, Seq(p1, p2, p3), _) = setUp()
      setRound(r2, sqls"active = 0")
      DB.localTx(implicit s => DeletedFiles.markDeleted(Seq(p1)))
      setRound(r1, sqls"active = 0")
      DB.localTx(implicit s => DeletedFiles.restore(Seq(p1)))
      DB.localTx(implicit s => DeletedFiles.markDeleted(Seq(p1))) must beEmpty

      TestVoteWrites.setRound(p1, r2, r1)
      rows("vote", p1, r1) === Seq(1, 1) // r1's own votes win over r2's
      rows("vote", p1, r2) must beEmpty
    }

    "keep a juror's vote in the target round over the moved one, also those moved aside" in {
      val (Seq(r1, r2), Seq(j1, _), Seq(p1, p2, p3), _) = setUp()
      TestData.rateVote(p1, j1, r2, 5)
      DB.localTx(implicit s => DeletedFiles.markDeleted(Seq(p1))) // both rounds open: all aside

      TestVoteWrites.setRound(p1, r1, r2)
      rows("vote_aside", p1, r2) === Seq(5, 1)
      rows("vote_aside", p1, r1) must beEmpty
    }

    "be moved aside by settle when moved after markDeleted read the rounds" in {
      val (Seq(r1, r2), _, Seq(p1, p2, p3), _) = setUp()
      setRound(r2, sqls"active = 0")
      DB.localTx(implicit s => DeletedFiles.markDeleted(Seq(p1)))
      // Moved into the open r1 by a transaction that committed before markDeleted did
      DB.localTx { implicit s =>
        RoundWrites.lock(Seq(r1, r2))
        sql"DELETE FROM vote_aside WHERE page_id = $p1".update()
        sql"UPDATE vote SET round_id = $r1 WHERE page_id = $p1 AND round_id = $r2".update()
        // with the file's rows, as TestVoteWrites.setRound keeps them (round_image, V84)
        RoundImageJdbc.syncPairs(Seq(r1 -> p1, r2 -> p1))
      }

      DeletedFiles.settle(Seq(p1)) === Seq(r1)
      rows("vote", p1, r1) must beEmpty
      rows("vote_aside", p1, r1) === Seq(1, 1)
    }

    "not be moved aside by settle when the file was restored meanwhile" in {
      val (Seq(r1, _), _, Seq(p1, p2, p3), _) = setUp()
      DB.localTx(implicit s => DeletedFiles.markDeleted(Seq(p1)))
      DB.localTx(implicit s => DeletedFiles.restore(Seq(p1)))

      DeletedFiles.settle(Seq(p1)) must beEmpty
      rows("vote", p1, r1) === Seq(1, 1)
    }
  }

  "restore" should {

    "clear the mark and move the votes back in every round, also those no longer open" in {
      val (Seq(r1, r2), _, Seq(p1, p2, p3), _) = setUp()
      DB.localTx(implicit s => DeletedFiles.markDeleted(Seq(p1)))
      Round.setActiveGuarded(r2, active = false)

      DB.localTx(implicit s => DeletedFiles.restore(Seq(p1, p2))).toSet === Set(r1, r2)

      deletedAt(p1) must beNone
      rows("vote", p1, r1) === Seq(1, 1)
      rows("vote", p1, r2) === Seq(1, 1)
      DB.localTx(implicit s => ImageJdbc.deletedOrArchived(Seq(p1))) must beEmpty
    }

    "bring back the votes in the round an image was moved to" in {
      val (Seq(r1, r2), _, Seq(p1, p2, p3), created) = setUp()
      implicit val contest: ContestJury = created
      val r3 = TestData.insertRound(Round(None, 3, None, contest.getId, createdAt = now, active = true)).getId
      DB.localTx(implicit s => DeletedFiles.markDeleted(Seq(p1)))
      TestVoteWrites.setRound(p1, r1, r3)

      DB.localTx(implicit s => DeletedFiles.restore(Seq(p1)))
      rows("vote", p1, r1) must beEmpty
      rows("vote", p1, r3) === Seq(1, 1)
      rows("vote", p1, r2) === Seq(1, 1)
    }

    "not bring back the votes an admin removed meanwhile" in {
      val (Seq(r1, r2), Seq(j1, _), Seq(p1, p2, p3), _) = setUp()
      sql"UPDATE vote SET rate = 0 WHERE page_id = $p1 AND round_id = $r2 AND jury_id = $j1".update()
      DB.localTx(implicit s => DeletedFiles.markDeleted(Seq(p1)))
      TestVoteWrites.removeImage(p1, r1)
      TestVoteWrites.removeUnrated(r2)

      DB.localTx(implicit s => DeletedFiles.restore(Seq(p1)))
      rows("vote", p1, r1) must beEmpty
      rows("vote", p1, r2) === Seq(1)
      rows("vote_aside", p1, r2) must beEmpty
    }

    "bring the votes of a file moved to another round back into that round" in {
      val (Seq(r1, r2), _, Seq(p1, p2, p3), created) = setUp()
      implicit val contest: ContestJury = created
      val j3 = createUsers("jury", 3).head.getId
      TestData.insertVote(p1, rate = 3, juryId = j3, roundId = r2)
      DB.localTx(implicit s => DeletedFiles.markDeleted(Seq(p1)))
      TestVoteWrites.setRound(p1, r2, r1)

      DB.localTx(implicit s => DeletedFiles.restore(Seq(p1)))
      rows("vote", p1, r1) === Seq(1, 1, 3) // j1 and j2 of r1 win over theirs of r2
      rows("vote", p1, r2) must beEmpty
      rows("vote_aside", p1, r1) must beEmpty
      rows("vote_aside", p1, r2) must beEmpty
    }

    "drop the votes of a round deleted meanwhile" in {
      val (Seq(r1, r2), _, Seq(p1, p2, p3), _) = setUp()
      DB.localTx(implicit s => DeletedFiles.markDeleted(Seq(p1)))
      sql"DELETE FROM round WHERE id = $r2".update()

      DB.localTx(implicit s => DeletedFiles.restore(Seq(p1)))
      rows("vote", p1, r1) === Seq(1, 1)
      rows("vote", p1, r2) must beEmpty
      rows("vote_aside", p1, r2) must beEmpty
    }

    "let the juror's vote win over the rows distributed meanwhile, and keep nothing aside" in {
      val (Seq(r1, _), Seq(j1, j2), Seq(p1, p2, p3), _) = setUp()
      DB.localTx(implicit s => DeletedFiles.markDeleted(Seq(p1)))
      // Distributed again meanwhile: j1 hasn't voted yet, j2 has
      TestData.insertVote(p1, rate = 0, juryId = j1, roundId = r1)
      TestData.insertVote(p1, rate = -1, juryId = j2, roundId = r1)

      DB.localTx(implicit s => DeletedFiles.restore(Seq(p1))) must contain(r1)

      rows("vote", p1, r1) === Seq(1, -1)
      rows("vote_aside", p1, r1) must beEmpty
      DB.localTx(implicit s => ImageJdbc.deletedOrArchived(Seq(p1))) must beEmpty
    }

    "change nothing for files never deleted" in {
      val (Seq(r1, _), _, Seq(p1, p2, p3), _) = setUp()
      DB.localTx(implicit s => DeletedFiles.restore(Seq(p1, p2))) must beEmpty
      rows("vote", p1, r1) === Seq(1, 1)
    }
  }

  "a file of no votes in a round (P3-1: filled, not distributed yet)" should {

    /** Image 3 (page id `p3`) in both rounds with no votes, as a fill leaves it (`in`, added `fill`). */
    def voteless(rounds: Seq[Long], p3: Long): Unit = {
      TestData.insertImages(Seq(image(p3)))
      rounds.foreach { r =>
        sql"""INSERT INTO round_image (round_id, page_id, status, added_how, monument_id)
                 SELECT $r, page_id, 'in', 'fill', monument_id FROM images WHERE page_id = $p3""".update()
      }
    }

    def status(roundId: Long, pageId: Long) = RoundImageJdbc.find(roundId, pageId).map(_.status)

    "be marked deleted in the open rounds when deleted on Commons, and in again on a restore" in {
      val (Seq(r1, r2), _, Seq(p1, p2, p3), _) = setUp()
      voteless(Seq(r1, r2), p3)
      setRound(r1, sqls"active = 0, distributing = 1") // a round in review is open (openCond)
      setRound(r2, sqls"active = 0") // finished, or not started yet

      (DB.localTx(implicit s => DeletedFiles.markDeleted(Seq(p3))) === Seq(r1)) and
        (status(r1, p3) === Some("deleted")) and (status(r2, p3) === Some("in")) and
        (DB.localTx(implicit s => DeletedFiles.restore(Seq(p3))) === Seq(r1)) and
        (status(r1, p3) === Some("in")) and (status(r2, p3) === Some("in")) and
        (RoundImageInvariants.violations(r1) must beEmpty) and (RoundImageInvariants.violations(r2) must beEmpty)
    }

    "be marked deleted by settle, and when its round opens" in {
      val (Seq(r1, r2), _, Seq(p1, p2, p3), _) = setUp()
      voteless(Seq(r1, r2), p3)
      setRound(r2, sqls"active = 0")
      ImageJdbc.setDeleted(Seq(p3))

      (DeletedFiles.settle(Seq(p3)) === Seq(r1)) and (status(r1, p3) === Some("deleted")) and
        (status(r2, p3) === Some("in")) and
        (Round.setActiveGuarded(r2, active = true) must beTrue) and (status(r2, p3) === Some("deleted")) and
        (RoundImageInvariants.violations(r2) must beEmpty)
    }

    "keep a voted file's votes aside and a disqualified row as it is" in {
      val (Seq(r1, _), _, Seq(p1, p2, p3), _) = setUp()
      voteless(Seq(r1), p3)
      sql"UPDATE round_image SET status = 'dq', dq_code = 'manual', dq_at = NOW(3) WHERE round_id = $r1 AND page_id = $p3".update()
      DB.localTx(implicit s => DeletedFiles.markDeleted(Seq(p1, p3)))
      (status(r1, p1) === Some("deleted")) and (status(r1, p3) === Some("dq")) and
        (rows("vote_aside", p1, r1) === Seq(1, 1)) and
        { DB.localTx(implicit s => DeletedFiles.restore(Seq(p1, p3))); status(r1, p3) === Some("dq") } and
        (status(r1, p1) === Some("in"))
    }
  }
}
