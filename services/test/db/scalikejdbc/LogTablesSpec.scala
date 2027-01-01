package db.scalikejdbc

import scalikejdbc._
import testkit.ScopedDbSpec

import scala.util.Try

/** The change logs' and the join requests' own guards, which their writers rely on: `account_change` takes the fields
  * the app writes ([[AccountChangeJdbc.Fields]]) and no other, byte for byte (V96's check, widened by V106, V107, V112
  * and V125); `contest_change` takes the kinds the app writes ([[ContestChangeJdbc.Kinds]]) and no other, a JSON
  * detail or none, and a row about a contest or a series (V109, widened by V112, V114 and V115); `account_join_request`
  * takes a pair of accounts in order, kept apart once, in the states and with the proofs listed (V106). The last two
  * checks compare without `BINARY`: the case counts, a trailing space doesn't (the collation pads). They were the
  * migrations' examples in `db.migrations.FlywayUpgradeSpec`, which go once production has run a later release (db
  * practices §8.8).
  */
class LogTablesSpec extends ScopedDbSpec {

  private def refused(statement: SQL[Nothing, NoExtractor]): Boolean = Try(statement.update.apply()).isFailure

  "account_change" should {
    "take every field the app writes, and no other value, byte for byte" in {
      val Seq(user, actor) = newJurorIds(2)
      def refusedField(field: String) =
        refused(sql"INSERT INTO account_change (user_id, actor_id, field) VALUES ($user, $actor, $field)")
      (AccountChangeJdbc.Fields must not(beEmpty)) and (AccountChangeJdbc.Fields.filter(refusedField) must beEmpty) and
        (Seq("Email", "email ", "membership", "").filterNot(refusedField) must beEmpty)
    }
  }

  "contest_change" should {
    "take every kind the app writes, and no other value, the case counting" in {
      val contest = newContest().getId
      val Seq(actor) = newJurorIds(1)
      def refusedKind(kind: String) = refused(
        sql"""INSERT INTO contest_change (contest_id, actor_id, kind, detail)
              VALUES ($contest, $actor, $kind, '{"round":1}')"""
      )
      (ContestChangeJdbc.Kinds must not(beEmpty)) and (ContestChangeJdbc.Kinds.filter(refusedKind) must beEmpty) and
        (Seq("Created", "Round_changed", "round_renamed", "").filterNot(refusedKind) must beEmpty)
    }

    "take a JSON detail or none, on a row about a contest or a series" in {
      val contest = newContest().getId
      val Seq(actor) = newJurorIds(1)
      val kind = ContestChangeJdbc.Created
      (refused(sql"INSERT INTO contest_change (contest_id, actor_id, kind) VALUES ($contest, $actor, $kind)") must
        beFalse) and
        (refused(sql"""INSERT INTO contest_change (contest_id, actor_id, kind, detail)
                       VALUES ($contest, $actor, $kind, 'not json')""") must beTrue) and
        (refused(sql"INSERT INTO contest_change (actor_id, kind) VALUES ($actor, $kind)") must beTrue)
    }
  }

  "account_join_request" should {
    "keep a pair apart once, in order, in the states and with the proofs listed, the case counting" in {
      val Seq(a, b, c) = newJurorIds(3).sorted
      def insert(first: Long, second: Long, state: String) =
        sql"""INSERT INTO account_join_request (first_account_id, second_account_id, state, requested_by)
              VALUES ($first, $second, $state, $a)"""
      val pending = insert(a, b, AccountJoinRequestJdbc.Pending).updateAndReturnGeneratedKey.apply()
      def refusedProof(column: String, proof: String) =
        refused(SQL(s"UPDATE account_join_request SET $column = ? WHERE id = ?").bind(proof, pending))
      val proofs = Seq("password", "mail_link", "session")
      (refused(insert(a, b, AccountJoinRequestJdbc.KeptApart)) must beFalse) and
        // once a pair is kept apart, it is kept apart once; requests of other states may repeat
        (refused(insert(a, b, AccountJoinRequestJdbc.KeptApart)) must beTrue) and
        (refused(insert(a, b, AccountJoinRequestJdbc.Cancelled)) must beFalse) and
        (refused(insert(a, c, AccountJoinRequestJdbc.KeptApart)) must beFalse) and
        // the lower id first, two accounts that exist
        (refused(insert(b, a, AccountJoinRequestJdbc.Pending)) must beTrue) and
        (refused(insert(a, a, AccountJoinRequestJdbc.Pending)) must beTrue) and
        // no such account: an id below the database's first (testing practices §1.9a)
        (refused(insert(999L, a, AccountJoinRequestJdbc.Pending)) must beTrue) and
        // and above every id, so that the pair's order holds and only the second account's key refuses it
        (refused(insert(a, Long.MaxValue, AccountJoinRequestJdbc.Pending)) must beTrue) and
        (AccountJoinRequestJdbc.States.filter(s => refused(insert(b, c, s))) must beEmpty) and
        (Seq("Kept_apart", "merged", "Pending", "").filterNot(s => refused(insert(b, c, s))) must beEmpty) and
        (Seq("first_proof", "second_proof").flatMap(col => proofs.filter(refusedProof(col, _))) must beEmpty) and
        (Seq("first_proof", "second_proof").flatMap(col =>
          Seq("mail", "Session", "Password", "").filterNot(refusedProof(col, _))) must beEmpty)
    }
  }
}
