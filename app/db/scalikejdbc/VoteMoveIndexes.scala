package db.scalikejdbc

import scalikejdbc._

/** What the vote moves' statements are built from ([[ImageJdbc]]'s `moveVotesAside` and `moveVotesBack`,
  * [[RoundImageJdbc]]'s sync, [[VoteJdbc.votedByCriteria]]; db practices §7.3a): the indexes they name (`FORCE INDEX`)
  * and their files as a table to join from ([[files]]).
  *
  * The one list of the indexes' names: the statements take them from here, and so does the check that the schema has
  * them ([[missing]]). Without one of them every statement that names it fails (error 1176: rolled back, no vote
  * lost), so the application looks at its start and in its readiness, not at the first import, round start or
  * disqualify. Only indexes the migrations create under one name on every schema (V82's, V83's): never `PRIMARY`,
  * which an older production table has as `UNIQUE KEY id`. A migration that renames or drops one changes it here in
  * the same PR.
  */
object VoteMoveIndexes {

  /** An index of `table`, as a statement names it (`sql`). */
  final case class Named(table: String, sql: SQLSyntax) {
    def name: String = sql.value
    def qualified: String = s"$table.$name"
  }

  /** `vote (round_id, page_id, rate)`: a move by round and file reads only its rounds' entries through it. */
  val VoteByRound: Named = Named("vote", sqls"vote_round_page_rate_idx")

  /** `vote (page_id, jury_id, round_id)`, unique: one vote with its three columns bound; the restore's files. */
  val VoteByFile: Named = Named("vote", sqls"vote_page_jury_round_uidx")

  /** `vote_aside (round_id, page_id, rate)`. */
  val AsideByRound: Named = Named("vote_aside", sqls"vote_aside_round_page_rate_idx")

  /** `vote_aside (page_id, jury_id, round_id)`, unique. */
  val AsideByFile: Named = Named("vote_aside", sqls"vote_aside_page_jury_round_uidx")

  /** `criteria_rate (vote_id, criterion_id)`, unique: a vote's rates by its id. */
  val RatesByVote: Named = Named("criteria_rate", sqls"criteria_rate_vote_criterion_uidx")

  val All: Seq[Named] = Seq(VoteByRound, VoteByFile, AsideByRound, AsideByFile, RatesByVote)

  /** The files of a statement as a table `f (page_id)`, to join `vote` or `vote_aside` from (`STRAIGHT_JOIN … ON
    * x.page_id = f.page_id`, with the round bound beside it for a move in a round). Each file is then one lookup in the
    * named index, `ref` by round and file (or by file), whatever the tables' sizes and statistics. The same files as
    * an `IN (…)` list leave the access to the optimizer also under a named index: with 500 files of a round of 1,300
    * votes it read the round alone (every vote of the round locked), with 200 files of 1,200 rows aside it read the
    * whole index (every row aside of every round locked), and from 1,000 values it turns the list into a subquery
    * (`in_predicate_conversion_threshold`). One bound value, a JSON array of the ids (`JSON_TABLE`, MariaDB 10.6).
    */
  def files(pageIds: Seq[Long]): SQLSyntax =
    sqls"JSON_TABLE(${pageIds.mkString("[", ",", "]")}, '$$[*]' COLUMNS (page_id BIGINT PATH '$$')) f"

  /** Those of [[All]] the connection's schema lacks, as `table.index`; one read of `information_schema`. */
  def missing(connection: java.sql.Connection): Seq[String] = {
    val statement = connection.createStatement()
    try {
      statement.setQueryTimeout(3)
      val tables = All.map(_.table).distinct.map(t => s"'$t'").mkString(", ")
      val rows = statement.executeQuery(
        "SELECT DISTINCT TABLE_NAME, INDEX_NAME FROM information_schema.STATISTICS " +
          s"WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME IN ($tables)")
      try {
        val present = Iterator.continually(rows).takeWhile(_.next())
          .map(r => (r.getString(1).toLowerCase, r.getString(2).toLowerCase)).toSet
        All.filterNot(i => present((i.table, i.name.toLowerCase))).map(_.qualified)
      } finally rows.close()
    } finally statement.close()
  }

  /** What a log line says of [[missing]]'s answer: the names, and what fails without them. */
  def missingText(missing: Seq[String]): String =
    s"the schema lacks ${missing.mkString(", ")}: the vote moves name ${if (missing.size == 1) "this index" else "these indexes"} " +
      "in their statements, which fail without (error 1176; docs/db/practices.md §7.3a)"
}
