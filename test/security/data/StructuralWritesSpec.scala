package security
package data

import org.specs2.mutable.Specification

/** The tripwire beside the round-first rule's run-time guard
  * (docs/plans/2026-11-03-write-path-simplification.md, W2): raw SQL that writes `vote`,
  * `vote_aside`, `criteria_rate`, `round_image`, `round_image_event` (V88), `round_image_dirty`
  * (V89), `round_criterion` or a monument id copy is written only in these methods. Each either `require`s its round (or file) locks at run time
  * ([[db.scalikejdbc.RoundWrites]]) or is listed with the lock it takes itself. A new raw write
  * elsewhere fails here until it is routed through a guarded writer or listed with its reason.
  * Writes through CRUDMapper or QueryDSL (`updateById`, `insert.into`) are guarded at run time
  * where they touch the tables (`ImageJdbc.updateIn`'s monument id), not scanned.
  */
class StructuralWritesSpec extends Specification {
  sequential

  /** file#method (an object's member) -> its lock rule. */
  private val Allowed: Map[String, String] = Map(
    // guarded at run time (RoundWrites.requireRounds / requireFiles)
    "app/db/scalikejdbc/VoteJdbc.scala#deleteVotes" -> "requireRounds after locking the votes",
    "app/db/scalikejdbc/ImageJdbc.scala#moveVotesAside" -> "requireRounds",
    "app/db/scalikejdbc/ImageJdbc.scala#moveVotesBack" -> "requireRounds",
    "app/db/scalikejdbc/ImageJdbc.scala#syncSelectionMonumentId" -> "its callers updateIn / updateMonumentIdIn requireFiles",
    "app/db/scalikejdbc/RoundImageJdbc.scala#addVoted" -> "requireRounds",
    "app/db/scalikejdbc/RoundImageJdbc.scala#disqualify" -> "requireRounds (RoundConflicts.disqualifyLocked's callers lock the round first: a round_conflicts job's step, the re-apply)",
    "app/db/scalikejdbc/RoundImageJdbc.scala#syncChunk" -> "its caller sync requireRounds",
    "app/db/scalikejdbc/RoundImageJdbc.scala#syncMonumentId" -> "requireFiles",
    "app/db/scalikejdbc/RoundImageJdbc.scala#addFilled" -> "requireRounds (the fill's chunk locks the round first)",
    "app/db/scalikejdbc/RoundImageJdbc.scala#prune" ->
      "requireRounds (a re-apply's scan step locks the round first, checks it has no vote, P3-5)",
    "app/db/scalikejdbc/RoundImageJdbc.scala#setStatus" -> "its callers markVotelessDeleted / restoreVoteless requireRounds",
    "app/db/scalikejdbc/RoundCounts.scala#writeCounts" ->
      ("requireRoundsShared for a file window (the round shared first), requireRounds for a full recount (the round FOR " +
        "UPDATE first); then its rows, then their dirty entries"),
    "app/db/scalikejdbc/RoundImageEventJdbc.scala#record" ->
      "requireRounds (its callers RoundImageJdbc.disqualify / requalifyRows, after the rows: last)",
    "app/db/scalikejdbc/AccountJoinJdbc.scala#moveRound" ->
      ("requireRounds (an account join's round step and sweep: both users rows, then the round FOR UPDATE, then " +
        "its rows), or rows of a round that no longer exists (none to lock: no foreign key on vote.round_id)"),
    "app/db/scalikejdbc/VoteJdbc.scala#deleteInRound" ->
      ("requireRounds (RoundRebalanceHandler's move, reassign and trim: the round FOR UPDATE first, lockRun, then images " +
        "shared, then the vote rows, then criteria_rate)"),
    "app/db/scalikejdbc/VoteJdbc.scala#deleteRates" ->
      "requireRounds (the rates of the round's votes its caller holds locked: RoundRebalanceHandler's move, reassign, aside and trim)",
    "app/services/distribution/RoundRebalanceHandler.scala#reassignStep" ->
      ("requireRounds (a reassign's aside step: the round FOR UPDATE first, lockRun, then images shared, then the " +
        "vote_aside rows by id, then criteria_rate)"),
    // their own round lock, recorded
    "app/db/scalikejdbc/CriterionJdbc.scala#updateIn" -> "the round FOR UPDATE first, then its votes (RoundCriterion.update)",
    "app/db/scalikejdbc/CriterionJdbc.scala#insert" -> "a new round's criteria, in its creating transaction (the inserted round row)",
    "app/db/scalikejdbc/RoundCounts.scala#clear" ->
      ("the recompute's window: its own round lock (lockRound, recorded: shared for a file window, FOR UPDATE for a " +
        "full recount), the entries it locked FOR UPDATE"),
    "app/db/scalikejdbc/RoundCounts.scala#fileWindow" ->
      "entries of a round that no longer exists (none to lock); else the round shared first (lockRound)",
    "app/services/distribution/RoundImageCheckHandler.scala#monumentStep" ->
      "the repair job's monument fix: the round FOR UPDATE (lockRound), then images in share mode, then round_image by key",
    // its own guard: no round has a rate of no vote
    "app/db/scalikejdbc/VoteJdbc.scala#archiveOrphanRates" ->
      ("criteria rates of no vote: it looks their votes up itself FOR UPDATE first, in vote and in vote_aside, and " +
        "leaves a rate whose vote it finds; one caller, RoundImageCheckHandler's orphans step"),
    // a juror's own vote: row-level by design (never the round for update; rateIfOpen / rateCriterionIfOpen share it
    // first, the airtight pause, and only they are called from app/: JurorVoteWritesSpec)
    "app/db/scalikejdbc/VoteJdbc.scala#rateIn" -> "the juror's vote row by primary key, then round_user and round_criterion shared",
    "app/ua/org/wikimedia/wlx/jury/CriteriaRate.scala#rateCriterionIn" ->
      "the juror's vote row FOR UPDATE, then round_criterion shared, then criteria_rate (updateRateIn delegates to it)",
    "app/db/scalikejdbc/RoundCounts.scala#markFile" ->
      "a juror's vote marks its own file, last in its transaction (its callers rateIn / rateCriterionIn): no round lock by design"
  )

  private val statement =
    ("""(?i)(INSERT( IGNORE)? INTO|REPLACE INTO|UPDATE|DELETE( \w+)? FROM)\s+""" +
      """(vote|vote_aside|criteria_rate|round_image|round_image_event|round_image_dirty|round_criterion)\b""" +
      // a multi-table delete names its tables in an interpolated join (the vote moves, the deletes by round and file)
      """|UPDATE \$table|DELETE \w+ FROM \$\{?\w+|UPDATE images SET monument_id""").r

  /** An object's or class's member def: two spaces in, so a local def inside it doesn't count. */
  private val member = """(?m)^  (?:(?:private|protected)(?:\[\w+\])? |override |final )*def\s+(\w+)""".r

  /** The writes of `statement` in `sources`, each as its file and its enclosing member (`file#method`). */
  private def writers(sources: Seq[SourceScan.Source]): Set[String] =
    sources.flatMap { source =>
      statement.findAllMatchIn(source.text).map { m =>
        val enclosing =
          member.findAllMatchIn(source.text.substring(0, m.start)).toSeq.lastOption.map(_.group(1)).getOrElse("?")
        s"${source.path}#$enclosing"
      }
    }.toSet

  private lazy val app = writers(SourceScan.files("app", ".scala"))

  /** One planted file per statement, each in a member `write` of an object, with a local def before it. */
  private def planted(statements: Seq[String]): Seq[SourceScan.Source] =
    statements.zipWithIndex.map { case (q, i) =>
      SourceScan.Source(s"app/db/scalikejdbc/T$i.scala",
        s"object T$i {\n  def write(id: Long): Int = {\n    def local = id\n    run(" + "\"" + q + "\")\n  }\n}\n")
    }

  "the round's structural writes in raw SQL" should {
    "be only in the guarded writers and the listed ones" in {
      (app -- Allowed.keySet) must beEmpty
    }
    "list no writer that no longer writes" in {
      (Allowed.keySet -- app) must beEmpty
    }
    "be flagged in each form, on each table, in the member that writes them (it is not vacuous)" in {
      val writes = planted(Seq(
        "INSERT INTO vote (page_id, jury_id, round_id) VALUES ($p, $j, $r)",
        "insert ignore into round_image (round_id, page_id) values ($r, $p)",
        "REPLACE INTO round_image_dirty (round_id, page_id) VALUES ($r, $p)",
        "UPDATE criteria_rate SET rate = $rate WHERE vote_id = $v",
        "DELETE FROM vote_aside WHERE round_id = $r",
        "DELETE e FROM round_image_event e WHERE e.round_id = $r",
        "INSERT INTO round_criterion (round_id, criterion_id) VALUES ($r, $c)",
        "UPDATE $table SET round_id = $to WHERE round_id = $from",
        "DELETE v FROM $table v WHERE v.round_id = $r",
        "DELETE v FROM ${table} v WHERE v.round_id = $r",
        "UPDATE images SET monument_id = $m WHERE page_id = $p"
      ))
      val others = planted(Seq("SELECT * FROM vote WHERE round_id = $r", "INSERT INTO votes_log (id) VALUES ($id)",
        "UPDATE images SET width = $w WHERE page_id = $p", "DELETE FROM category_members WHERE category_id = $c"))
      (writers(writes) === writes.map(_.path + "#write").toSet) and (writers(others) must beEmpty)
    }
  }
}
