package db.scalikejdbc
package round
package files

import db.scalikejdbc.RoundImageJdbc.{Origin, Status, SyncResult}
import db.scalikejdbc.rewrite.ImageDbNew
import scalikejdbc._
import services.imports.DeletedFiles
import testkit.ScopedDbSpec
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury.{ContestJury, Image, Vote}

import scala.util.Try

/** round_image (V84) kept in step with the votes by every writer of vote and vote_aside
  * (docs/plans/2026-11-02-round-images-two-step.md, §5, P1), and [[RoundImageInvariants]]
  * finding each kind of drift. Service-level writers use auto-commit sessions: committed, each
  * example on its own rows (testing practices §2.1a), not AutoRollback.
  */
class RoundImageJdbcSpec extends ScopedDbSpec {

  /** `n` new page ids, ascending, as file 1..n of an example. */
  private def files(n: Int): Int => Long = {
    val ids = Unique.pageIds(n)
    i => ids(i - 1)
  }

  /** File `n` of `f`, its monument id from `n`. */
  private def image(f: Int => Long, n: Int) =
    Image(f(n), s"File:Image${f(n)}.jpg", None, None, 640, 480, Some(s"07-101-000$n"))

  /** Images 1-3 (of six page ids); two open rounds; two jurors; every image to both jurors in
    * round 1, images 1 and 2 to juror 1 in round 2.
    */
  private def setUp(): (Long, Long, Seq[Long], Int => Long) = {
    implicit val contest: ContestJury = newContest()
    val f = files(6)
    val r1 = TestData.insertRound(Round(None, 1, None, contest.getId, active = true)).getId
    val r2 = TestData.insertRound(Round(None, 2, None, contest.getId, active = true)).getId
    val jurors = createUsers("jury", 1, 2).map(_.getId)
    val images = (1 to 3).map(image(f, _))
    TestData.insertImages(images)
    for (img <- images; j <- jurors)
      TestData.insertVote(img.pageId, rate = 0, juryId = j, roundId = r1, monumentId = img.monumentId)
    for (p <- Seq(f(1), f(2))) TestData.insertVote(p, rate = 0, juryId = jurors.head, roundId = r2)
    (r1, r2, jurors, f)
  }

  private def statuses(
      roundId: Long): Seq[(Long, String)] = RoundImageJdbc.byRound(roundId).map(r => r.pageId -> r.status)

  private def clean(rounds: Long*) = forall(rounds)(r => RoundImageInvariants.violations(r) must beEmpty)

  private def exec(statement: SQLSyntax): Unit = sql"$statement".update(): Unit

  "a vote insert" should {

    "add its file to the round, 'in', with the image's monument id, in the vote's transaction" in {
      val (r1, r2, _, f) = setUp()
      val row = RoundImageJdbc.find(r2, f(1)).get
      (statuses(r1) === Seq(f(1) -> "in", f(2) -> "in", f(3) -> "in")) and
        (statuses(r2) === Seq(f(1) -> "in", f(2) -> "in")) and
        ((row.addedHow, row.addedByJobId, row.monumentId, row.region) === (("manual", None, Some("07-101-0001"),
          Some("07")))) and
        (sql"SELECT COUNT(*) FROM round_image WHERE added_at IS NULL AND round_id IN ($r1, $r2)".map(
          _.int(1)).single() ===
          Some(0)) and
        clean(r1, r2)
    }

    "add nothing when its transaction rolls back, and record a batch's origin" in {
      val (r1, _, jurors, f) = setUp()
      TestData.insertImages(Seq(image(f, 4)))
      DB.localTx { implicit s =>
        TestData.insertVotes(Seq(Vote(f(4), jurors.head, r1, 0)), Origin(RoundImageJdbc.AddedHow.Fill, Some(77L)))
        s.connection.rollback()
      }
      val rolledBack = RoundImageJdbc.find(r1, f(4))
      TestData.insertVotes(Seq(Vote(f(4), jurors.head, r1, 0), Vote(f(4), jurors(1), r1, 0)),
        Origin(RoundImageJdbc.AddedHow.NewFiles, Some(78L)))
      (rolledBack must beNone) and
        (RoundImageJdbc.find(r1, f(4)).map(r => (r.status, r.addedHow, r.addedByJobId)) === Some(
          ("in", "new_files", Some(78L)))) and
        clean(r1)
    }
  }

  "the bulk writers" should {

    "keep a file's row, with no votes, when its votes go (removeImage, P3-1), and only its round's" in {
      val (r1, r2, _, f) = setUp()
      TestVoteWrites.removeImage(f(1), r1)
      (statuses(r1) === Seq(f(1) -> "in", f(2) -> "in", f(3) -> "in")) and (VoteJdbc.byRound(r1).map(
        _.pageId).toSet === Set(
        f(2), f(3))) and (statuses(r2) === Seq(f(1) -> "in", f(2) -> "in")) and clean(r1, r2)
    }

    "keep the files with a rated vote left when the unrated votes go (removeUnrated)" in {
      val (r1, _, jurors, f) = setUp()
      TestData.rateVote(f(2), jurors.head, r1, 1)
      TestVoteWrites.removeUnrated(r1)
      // the others keep their rows with no votes (P3-1)
      (statuses(r1) === Seq(f(1) -> "in", f(2) -> "in", f(3) -> "in")) and
        (VoteJdbc.byRound(r1).map(_.pageId).toSet === Set(f(2))) and
        clean(r1)
    }

    "move a file's votes from one round to the other (setRound): its row kept in one (P3-1), added in the other" in {
      val (r1, r2, _, f) = setUp()
      TestVoteWrites.setRound(f(3), r1, r2)
      val moved = RoundImageJdbc.find(r2, f(3))
      (statuses(r1) === Seq(f(1) -> "in", f(2) -> "in", f(3) -> "in")) and
        (statuses(r2) === Seq(f(1) -> "in", f(2) -> "in", f(3) -> "in")) and
        (moved.map(_.addedHow) === Some("manual")) and (moved.flatMap(_.monumentId) === Some("07-101-0003")) and
        {
          TestVoteWrites.setRound(f(1), r1, r2) // into a round that has the file: stays in
          (statuses(r1).map(_._1) === Seq(f(1), f(2), f(3))) and (statuses(r2).map(_._1) === Seq(f(1), f(2),
            f(3))) and clean(r1, r2)
        }
    }

    "mark a file deleted on Commons 'deleted' in the open rounds only, and 'in' again when restored" in {
      val (r1, r2, _, f) = setUp()
      exec(sqls"UPDATE round SET active = 0 WHERE id = $r2")
      DB.localTx(implicit s => DeletedFiles.markDeleted(Seq(f(1))))
      val deleted = (statuses(r1), statuses(r2))
      DB.localTx(implicit s => DeletedFiles.restore(Seq(f(1))))
      (deleted === ((Seq(f(1) -> "deleted", f(2) -> "in", f(3) -> "in"), Seq(f(1) -> "in", f(2) -> "in")))) and
        (statuses(r1) === Seq(f(1) -> "in", f(2) -> "in", f(3) -> "in")) and clean(r1, r2)
    }

    "mark it 'deleted' when a round that kept its votes opens" in {
      val (r1, r2, _, f) = setUp()
      exec(sqls"UPDATE round SET active = 0 WHERE id = $r2")
      DB.localTx(implicit s => DeletedFiles.markDeleted(Seq(f(2))))
      Round.setActiveGuarded(r2, active = true)
      (statuses(r2) === Seq(f(1) -> "in", f(2) -> "deleted")) and clean(r1, r2)
    }

    "drop the rows of a round deleted while a file's votes were aside, on restore" in {
      val (r1, r2, _, f) = setUp()
      DB.localTx(implicit s => DeletedFiles.markDeleted(Seq(f(1))))
      exec(sqls"DELETE FROM round WHERE id = $r2")
      DB.localTx(implicit s => DeletedFiles.restore(Seq(f(1))))
      (statuses(r2) must beEmpty) and (statuses(r1).map(_._2).distinct === Seq("in")) and clean(r1)
    }

    "follow a monument id change" in {
      val (r1, r2, _, f) = setUp()
      ImageJdbc.updateMonumentId(f(1), "46-101-0042")
      (RoundImageJdbc.find(r1, f(1)).map(r => (r.monumentId, r.region)) === Some((Some("46-101-0042"), Some("46")))) and
        (RoundImageJdbc.find(r2, f(1)).flatMap(_.region) === Some("46")) and clean(r1, r2)
    }

    "go with a deleted round or image (the foreign keys)" in {
      val (r1, r2, _, f) = setUp()
      exec(sqls"DELETE FROM round WHERE id = $r2")
      exec(sqls"DELETE FROM images WHERE page_id = ${f(3)}")
      (statuses(r2) must beEmpty) and (statuses(r1) === Seq(f(1) -> "in", f(2) -> "in")) and clean(r1)
    }
  }

  "sync" should {

    "set each pair's row from its votes: in, deleted (dq kept); keep a vote-less one as it is (P3-1); add a missing one as its origin" in {
      val (r1, _, jurors, f) = setUp()
      TestData.insertImages(Seq(image(f, 4), image(f, 5)))
      exec(sqls"INSERT INTO vote_aside SELECT * FROM vote WHERE round_id = $r1 AND page_id = ${f(1)}")
      exec(sqls"DELETE FROM vote WHERE round_id = $r1 AND page_id IN (${f(1)}, ${f(2)})")
      // 4 and 5 aside as the app sets votes aside, with their votes' ids (TestData.insertAside)
      Seq(f(4), f(5)).foreach(p => TestData.insertAside(p, jurors.head, r1))
      exec(sqls"INSERT INTO round_image (round_id, page_id, status) VALUES ($r1, ${f(5)}, 'dq')")
      val result = DB.localTx { implicit s =>
        RoundWrites.lock(Seq(r1))
        RoundImageJdbc.sync(r1, Seq(f(1), f(2), f(3), f(4), f(5), f(6)), Origin(RoundImageJdbc.AddedHow.Repair, Some(5L)))
      }
      (result === SyncResult(added = 1, statusChanged = 1)) and
        (statuses(r1) === Seq(f(1) -> "deleted", f(2) -> "in", f(3) -> "in", f(4) -> "deleted", f(5) -> "dq")) and
        (RoundImageJdbc.find(r1, f(4)).map(r => (r.addedHow, r.addedByJobId)) === Some(("repair", Some(5L)))) and
        (DB.localTx { implicit s =>
          RoundWrites.lock(Seq(r1)); RoundImageJdbc.sync(r1, Seq(f(1), f(2), f(3), f(4), f(5)))
        } === SyncResult())
    }

    "add no row in a round that doesn't exist" in {
      val (r1, _, _, f) = setUp()
      // round 999: no such round (below the test database's ids)
      exec(sqls"INSERT INTO vote (page_id, jury_id, round_id, rate) VALUES (${f(1)}, 1, 999, 0)")
      DB.localTx { implicit s => RoundWrites.lock(Seq(999L)); RoundImageJdbc.sync(999L, Seq(f(1))) } === SyncResult()
    }
  }

  "the reads" should {
    "count the files in, and all of them" in {
      val (r1, r2, _, f) = setUp()
      DB.localTx(implicit s => DeletedFiles.markDeleted(Seq(f(1))))
      (RoundImageJdbc.countsIn(Seq(r1, r2, 999L)) === Map(r1 -> 2, r2 -> 1)) and
        (RoundImageJdbc.countAll(r1) === 3L) and (RoundImageJdbc.countIn(r1) === 2L) and
        (RoundImageJdbc.isIn(r1, f(1)) must beFalse) and (RoundImageJdbc.isIn(r1, f(2)) must beTrue) and
        (ImageJdbc.imageCountByRounds(Seq(r1, r2)) === Map(r1 -> 2, r2 -> 1))
    }
  }

  "the invariants" should {

    def found(roundId: Long) = RoundImageInvariants.violations(roundId).map(v => v.invariant -> v.pageId)

    "find a file with votes and no 'in' row (1)" in {
      val (r1, _, _, f) = setUp()
      exec(sqls"DELETE FROM round_image WHERE round_id = $r1 AND page_id = ${f(2)}")
      found(r1) === Seq(1 -> f(2))
    }

    "find a pair aside with no 'deleted' or 'dq' row (2), and a 'deleted' row with votes (3)" in {
      val (r1, _, _, f) = setUp()
      exec(sqls"INSERT INTO vote_aside SELECT * FROM vote WHERE round_id = $r1 AND page_id = ${f(1)}")
      exec(sqls"DELETE FROM vote WHERE round_id = $r1 AND page_id = ${f(1)}")
      exec(sqls"UPDATE round_image SET status = 'deleted' WHERE round_id = $r1 AND page_id = ${f(2)}")
      exec(sqls"UPDATE images SET deleted_at = NOW(3) WHERE page_id = ${f(2)}")
      // 2 has votes and no 'in' row (1); 1 is 'in' with no votes and 2 'deleted' with none aside:
      // no longer a violation (invariant 8 ended, P3-1)
      found(r1) === Seq(1 -> f(2), 2 -> f(1), 3 -> f(2))
    }

    "find a 'deleted' row of a file not marked deleted (4) and a wrong monument id (6)" in {
      val (r1, _, _, f) = setUp()
      exec(sqls"INSERT INTO vote_aside SELECT * FROM vote WHERE round_id = $r1 AND page_id = ${f(1)}")
      exec(sqls"DELETE FROM vote WHERE round_id = $r1 AND page_id = ${f(1)}")
      exec(sqls"UPDATE round_image SET status = 'deleted' WHERE round_id = $r1 AND page_id = ${f(1)}")
      exec(sqls"UPDATE round_image SET monument_id = NULL WHERE round_id = $r1 AND page_id = ${f(3)}")
      found(r1) === Seq(4 -> f(1), 6 -> f(3))
    }

    "find a criteria rate of no vote (7), and no longer a row with no votes (8 ended, P3-1)" in {
      val (r1, r2, _, f) = setUp()
      // the rate of a vote deleted here: an id the database gave, which no vote has now
      val gone = sql"SELECT MIN(id) FROM vote WHERE round_id = $r1 AND page_id = ${f(3)}".map(_.long(1)).single().get
      exec(sqls"DELETE FROM vote WHERE round_id = $r1 AND page_id = ${f(3)}")
      val orphan = sql"INSERT INTO criteria_rate (vote_id, criterion_id, rate) VALUES ($gone, 6, 1)"
        .updateAndReturnGeneratedKey()
      // the example's rounds and its rate: other examples' rows stay (testing practices §2.1a)
      val violations = Seq(r1, r2).flatMap(RoundImageInvariants.violations(_)).map(_.invariant) ++
        RoundImageInvariants.criteriaOrphans().filter(_ == orphan).map(_ => 7)
      (found(r1) must beEmpty) and (violations === Seq(7))
    }

    "ignore the votes of a round that doesn't exist" in {
      val (r1, _, _, f) = setUp()
      exec(sqls"INSERT INTO vote (page_id, jury_id, round_id, rate) VALUES (${f(1)}, 1, 999, 0)")
      (RoundImageInvariants.violations(999L) must beEmpty) and clean(r1)
    }
  }

  /** The table's own guards (V84), behind the writers: raw statements, as a DB browser or a bug
    * past the DAO would write them.
    */
  "the round_image table" should {

    /** A round, and file 1 of four page ids in the images. */
    def oneRound(): (Long, Int => Long) = {
      implicit val contest: ContestJury = newContest()
      val f = files(4)
      TestData.insertImages(Seq(image(f, 1)))
      (TestData.insertRound(Round(None, 1, None, contest.getId)).getId, f)
    }

    def put(r: Long, pageId: Long, column: String, value: String): Try[Unit] = Try(exec(
      sqls"REPLACE INTO round_image (round_id, page_id, ${SQLSyntax.createUnsafely(column)}) VALUES ($r, $pageId, $value)"))

    "take the statuses and the ways in the app writes, nothing else, byte for byte" in {
      val (r, f) = oneRound()
      val p = f(1)
      (forall(Status.All)(st => put(r, p, "status", st) must beSuccessfulTry)) and
        (forall(RoundImageJdbc.AddedHow.All)(how => put(r, p, "added_how", how) must beSuccessfulTry)) and
        (forall(Seq("IN", "gone"))(st => put(r, p, "status", st) must beFailedTry)) and
        (put(r, p, "added_how", "other") must beFailedTry)
    }

    "refuse a row of no round or no image (its foreign keys; their cascades: \"go with a deleted round or image\")" in {
      val (r, f) = oneRound()
      // round 999999 and file 404: no such round or file (below the test database's ids)
      (Try(
        exec(sqls"INSERT INTO round_image (round_id, page_id) VALUES (999999, ${f(1)})")) must beFailedTry) and
        (Try(exec(sqls"INSERT INTO round_image (round_id, page_id) VALUES ($r, 404)")) must beFailedTry) and
        (RoundImageJdbc.byRound(r) must beEmpty)
    }

    "store the region the galleries compute (ImageDbNew.regionOf), for long and odd monument ids" in {
      val (r, f) = oneRound()
      TestData.insertImages((2 to 4).map(image(f, _)))
      val ids = Seq(f(1) -> "x" * 190, f(2) -> "UA-12", f(3) -> "-", f(4) -> "1234-5")
      ids.foreach { case (p, m) =>
        exec(sqls"INSERT INTO round_image (round_id, page_id, monument_id) VALUES ($r, $p, $m)")
      }
      val regionOf = SQLSyntax.createUnsafely(ImageDbNew.regionOf("ri.monument_id"))
      sql"SELECT ri.region <=> $regionOf, ri.region FROM round_image ri WHERE ri.round_id = $r ORDER BY ri.page_id"
        .map(rs => rs.boolean(1) -> rs.stringOpt(2)).list() === List(true -> Some("xxx"), true -> Some("UA"),
        true -> None, true -> Some("123"))
    }
  }
}
