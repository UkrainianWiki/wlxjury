package db.scalikejdbc
package round
package files

import db.scalikejdbc.RoundImageEventJdbc.{Action, Change}
import db.scalikejdbc.RoundImageJdbc.DqCode
import scalikejdbc._
import testkit.ScopedDbSpec
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury.{ContestJury, Image}

import java.sql.SQLException

/** `round_image_event` (V88, docs/plans/2026-11-02-round-images-two-step.md §15): the table's
  * refusals and its rows going with their round, and its rows written only in the action's own
  * transaction, after the `round_image` rows, with the round locked first: a failure rolls the
  * rows, the moved votes and the event back together.
  */
class RoundImageEventSpec extends ScopedDbSpec {

  /** A round with a juror's votes on files 1 and 2: the round, the juror and the files' page ids ([[Unique.pageIds]],
    * ascending).
    */
  private def setUp(): (Long, Long, Long, Long) = {
    implicit val contest: ContestJury = newContest()
    val Seq(juror) = createUsers("jury", 1)
    val round = TestData.insertRound(Round(None, 1, None, contest.getId, active = false)).getId
    val Seq(p1, p2) = Unique.pageIds(2)
    TestData.insertImages(Seq(p1, p2).zip(1 to 2).map { case (id, i) =>
      Image(id, s"File:Image$i.jpg", None, None, 640, 480, Some(s"07-101-000$i"))
    })
    Seq(p1, p2).foreach(p => TestData.insertVote(p, rate = 1, juryId = juror.getId, roundId = round))
    (round, juror.getId, p1, p2)
  }

  private def voted(round: Long): Set[Long] = VoteJdbc.byRound(round).map(_.pageId).toSet

  private def status(round: Long, pageId: Long): Option[String] = RoundImageJdbc.find(round, pageId).map(_.status)

  "the round_image_event table (V88)" should {

    "refuse an unknown action, status or code" in {
      val (round, _, p1, p2) = setUp()
      def insert(action: String, prior: String, now: String) =
        sql"""INSERT INTO round_image_event (round_id, page_id, action, code, prior_status, new_status)
              VALUES ($round, $p1, $action, 'coi', $prior, $now)""".update()
      (insert("removed", "in", "dq") must throwA[SQLException]) and
        // BINARY: the CHECKs are case-sensitive, under the table's case-insensitive collation
        (insert("Disqualify", "in", "dq") must throwA[SQLException]) and
        (insert("disqualify", "IN", "dq") must throwA[SQLException]) and
        (insert("disqualify", "in", "DQ") must throwA[SQLException]) and
        // the lower-case values pass
        (insert("disqualify", "in", "dq") === 1) and
        (insert("disqualify", "out", "dq") must throwA[SQLException]) and
        (insert("disqualify", "in", "gone") must throwA[SQLException]) and
        (DB.localTx { implicit s =>
          RoundWrites.lock(Seq(round))
          RoundImageEventJdbc.record(round, Action.Disqualify, "x" * 17, None, Seq(Change(p1, "in", Some("dq"))))
        } must throwA[IllegalArgumentException]) and
        (RoundImageEventJdbc.byRound(round).map(e => (e.action, e.priorStatus, e.newStatus)) ===
          Seq(("disqualify", "in", Some("dq"))))
    }

    "go with its round" in {
      val (round, _, p1, p2) = setUp()
      DB.localTx { implicit s =>
        RoundWrites.lock(Seq(round))
        RoundImageEventJdbc.record(round, Action.Disqualify, DqCode.Coi, None, Seq(Change(p1, "in", Some("dq"))))
      }
      val before = RoundImageEventJdbc.byRound(round).size
      sql"DELETE FROM round WHERE id = $round".update()
      (before === 1) and (RoundImageEventJdbc.byRound(round) must beEmpty)
    }
  }

  "an event" should {

    "be refused without the round's lock (RoundWrites), writing nothing" in {
      val (round, _, p1, p2) = setUp()
      (DB.localTx { implicit s =>
        RoundImageEventJdbc.record(round, Action.Requalify, "mistaken_match", None, Seq(Change(p1, "dq", Some("in"))))
      } must throwA[IllegalStateException]) and
        (RoundImageEventJdbc.record(round, Action.Requalify, "mistaken_match", None,
          Seq(Change(p1, "dq", Some("in"))))(AutoSession) must throwA[IllegalStateException](
          "outside a transaction")) and
        (RoundImageEventJdbc.byRound(round) must beEmpty)
    }

    "fail with the disqualify it records: the rows and the moved votes roll back with it" in {
      val (round, _, p1, p2) = setUp()
      // an event the table refuses (its CHECK on the prior status), after the votes moved aside
      // and the rows marked `dq`, in the same transaction
      (DB.localTx { implicit s =>
        RoundWrites.lock(Seq(round))
        ImageJdbc.moveVotesAsideInRound(round, Seq(p1, p2))
        RoundImageJdbc.disqualify(round, Map(p1 -> "x", p2 -> "y"), DqCode.Coi, None,
          prior = Map(p1 -> "in", p2 -> "bogus"))
      } must throwA[SQLException]) and
        (voted(round) === Set(p1, p2)) and (status(round, p1) === Some("in")) and (status(round, p2) === Some("in")) and
        (RoundImageJdbc.disqualified(round) must beEmpty) and (RoundImageEventJdbc.byRound(round) must beEmpty) and
        (RoundImageInvariants.violations(round) must beEmpty)
    }

    "be refused, before anything is written, for a row to mark whose prior status isn't given" in {
      val (round, _, p1, p2) = setUp()
      (DB.localTx { implicit s =>
        RoundWrites.lock(Seq(round))
        val prior = RoundImageJdbc.statuses(round, Seq(p1))
        ImageJdbc.moveVotesAsideInRound(round, Seq(p1, p2))
        // file 2's prior status missing: never guessed from the moved row's `deleted`
        RoundImageJdbc.disqualify(round, Map(p1 -> "x", p2 -> "y"), DqCode.Coi, None, prior)
      } must throwA[IllegalArgumentException](s"no prior status for pages $p2 ")) and
        (voted(round) === Set(p1, p2)) and (RoundImageJdbc.disqualified(round) must beEmpty) and
        (RoundImageEventJdbc.byRound(round) must beEmpty)
    }

    "roll back with its action when the transaction fails after it" in {
      val (round, _, p1, p2) = setUp()
      // the events the transaction saw before it failed, read after it
      var inside = Seq.empty[(Long, String, Option[String])]
      (DB.localTx[Unit] { implicit s =>
        RoundWrites.lock(Seq(round))
        val prior = RoundImageJdbc.statuses(round, Seq(p1))
        ImageJdbc.moveVotesAsideInRound(round, Seq(p1))
        RoundImageJdbc.disqualify(round, Map(p1 -> "x"), DqCode.Coi, None, prior)
        inside = RoundImageEventJdbc.byRound(round).map(e => (e.pageId, e.priorStatus, e.newStatus))
        throw new IllegalStateException("after the event")
      } must throwA[IllegalStateException]("after the event")) and
        (inside === Seq((p1, "in", Some("dq")))) and
        (voted(round) === Set(p1, p2)) and (status(round, p1) === Some("in")) and
        (RoundImageEventJdbc.byRound(round) must beEmpty)
    }

    "be committed with a requalify, which records only the rows that left dq" in {
      val (round, juror, p1, p2) = setUp()
      val marked = DB.localTx { implicit s =>
        RoundWrites.lock(Seq(round))
        val prior = RoundImageJdbc.statuses(round, Seq(p1))
        ImageJdbc.moveVotesAsideInRound(round, Seq(p1))
        RoundImageJdbc.disqualify(round, Map(p1 -> "x"), DqCode.Coi, Some(juror), prior)
      }
      DB.localTx { implicit s =>
        RoundWrites.lock(Seq(round))
        ImageJdbc.moveVotesBackInRound(round, Seq(p1))
        // file 2 isn't disqualified: no event for it; a second lift of file 1 finds nothing
        RoundImageJdbc.requalifyRows(round, Seq(p1, p2), "conflict_ended", Some(juror))
        RoundImageJdbc.requalifyRows(round, Seq(p1), "conflict_ended", Some(juror))
      }
      (marked === 1) and (status(round, p1) === Some("in")) and (voted(round) === Set(p1, p2)) and
        (RoundImageEventJdbc.ofFile(round, p1).map(e => (e.action, e.code, e.priorStatus, e.newStatus, e.by)) === Seq(
          ("disqualify", "coi", "in", Some("dq"), Some(juror)),
          ("requalify", "conflict_ended", "dq", Some("in"), Some(juror)))) and
        (RoundImageEventJdbc.ofFile(round, p2) must beEmpty) and
        (RoundImageEventJdbc.latestDisqualify(round, Seq(p1, p2))(AutoSession) must beEmpty) and
        (RoundImageInvariants.violations(round) must beEmpty)
    }

    "record a disqualified file with no votes left, requalified, as in the round again (P3-1: its row kept)" in {
      val (round, _, p1, p2) = setUp()
      DB.localTx { implicit s =>
        RoundWrites.lock(Seq(round))
        ImageJdbc.moveVotesAsideInRound(round, Seq(p1))
        RoundImageJdbc.disqualify(round, Map(p1 -> "x"), DqCode.Coi, None, Map(p1 -> "in"))
      }
      // its votes gone (a hand edit): the row is kept `dq`, and a requalify makes it `in` (no row is
      // removed since P3-1)
      sql"DELETE FROM vote_aside WHERE round_id = $round AND page_id = $p1".update()
      DB.localTx { implicit s =>
        RoundWrites.lock(Seq(round))
        RoundImageJdbc.requalifyRows(round, Seq(p1), "mistaken_match", None)
      }
      (RoundImageJdbc.find(round, p1).map(_.status) === Some("in")) and
        (RoundImageEventJdbc.ofFile(round, p1).map(e => (e.action, e.newStatus)) ===
          Seq(("disqualify", Some("dq")), ("requalify", Some("in"))))
    }
  }
}
