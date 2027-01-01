package db.scalikejdbc

import scalikejdbc._

import java.sql.Connection

/** What the vote moves' statements are built from ([[ImageJdbc]]'s `moveVotesAside` and `moveVotesBack`,
  * [[RoundImageJdbc]]'s sync, [[VoteJdbc.votedByCriteria]]; db practices §7.3a): the indexes they name (`FORCE INDEX`)
  * and their files as a table to join from ([[files]]). The jobs that move or remove votes by their ids
  * (`RoundRebalanceHandler`, `RoundImageCheckHandler`) build their locking statements from the same
  * ([[VoteJdbc.lockInRound]], [[VoteJdbc.lockInRoundByIds]], [[VoteJdbc.deleteInRound]], [[VoteJdbc.deleteRates]],
  * [[ImageJdbc.lockShared]]), with their votes' ids as a table too ([[ids]]).
  *
  * The one list of the indexes' names: the statements take them from here, and so does the check that the schema has
  * them ([[missing]]). Without one of them every statement that names it fails (error 1176: rolled back, no vote
  * lost), so the application looks at its start and in its readiness, not at the first import, round start or
  * disqualify. Only indexes every schema has under one name (V82's, V83's, V66's, and the primary keys of `images`
  * and of `round_image`, which both schema paths have): never the `PRIMARY` of `vote` or `vote_aside`, which
  * production's tables have as `UNIQUE KEY id`. A migration that renames or drops one changes it here in the same
  * PR.
  */
object VoteMoveIndexes {

  /** An index of `table`, as a statement names it (`sql`), and the columns the statements rely on, in order: an
    * index of that name with other columns would not fail a statement, it would make it read other rows (the round's
    * index without the file: every row of the round).
    */
  final case class Named(table: String, sql: SQLSyntax, columns: Seq[String]) {
    def name: String = sql.value
    def qualified: String = s"$table.$name"
  }

  /** `vote (round_id, page_id, rate)`: a move by round and file reads only its rounds' entries through it. */
  val VoteByRound: Named = Named("vote", sqls"vote_round_page_rate_idx", Seq("round_id", "page_id", "rate"))

  /** `vote (page_id, jury_id, round_id)`, unique: one vote with its three columns bound; the restore's files. The
    * count of a juror's files of a monument names it too ([[ImageJdbc.roundMonumentFileCount]]), so the check covers
    * that statement.
    */
  val VoteByFile: Named = Named("vote", sqls"vote_page_jury_round_uidx", Seq("page_id", "jury_id", "round_id"))

  /** `vote_aside (round_id, page_id, rate)`. */
  val AsideByRound: Named = Named("vote_aside", sqls"vote_aside_round_page_rate_idx", Seq("round_id", "page_id", "rate"))

  /** `vote_aside (page_id, jury_id, round_id)`, unique. */
  val AsideByFile: Named =
    Named("vote_aside", sqls"vote_aside_page_jury_round_uidx", Seq("page_id", "jury_id", "round_id"))

  /** `criteria_rate (vote_id, criterion_id)`, unique: a vote's rates by its id. */
  val RatesByVote: Named = Named("criteria_rate", sqls"criteria_rate_vote_criterion_uidx", Seq("vote_id", "criterion_id"))

  /** `images`' primary key `(page_id)`: V5 creates the table with it, and production's schema has it too (its dump at
    * V53). A file's row by its page id, in a join from the files ([[ImageJdbc.lockShared]]): locked by primary key
    * (db practices §7.3), the row itself and no index entry before it. Through `images_page_monument_idx` the read
    * took the entry, then the row, and deadlocked with a writer that held the row by primary key and then changed
    * the monument id (`ImageJdbc.lockFiles`, then `updateIn`: the row, then the entry).
    */
  val ImagesByPage: Named = Named("images", sqls"PRIMARY", Seq("page_id"))

  /** `images (page_id, monument_id)` (V66): no lock is taken through it. [[ImageJdbc]]'s category lists take its name
    * from here (`categoryMembers`), so the check covers them; `rewrite.ImageDbNew` names it itself.
    */
  val ImagesPageMonument: Named = Named("images", sqls"images_page_monument_idx", Seq("page_id", "monument_id"))

  /** `round_image`'s primary key `(round_id, page_id)`: V84 creates the table with it, on every schema. A file's row of
    * a round, in a join from the files ([[RoundImageJdbc]]'s sync).
    */
  val RoundImageByRound: Named = Named("round_image", sqls"PRIMARY", Seq("round_id", "page_id"))

  val All: Seq[Named] = Seq(VoteByRound, VoteByFile, AsideByRound, AsideByFile, RatesByVote, ImagesByPage,
    ImagesPageMonument, RoundImageByRound)

  /** The files of a statement as a table `f (page_id)`, to join `vote` or `vote_aside` from (`STRAIGHT_JOIN … ON
    * x.page_id = f.page_id`, with the round bound beside it for a move in a round). Each file is then one lookup in the
    * named index, `ref` by round and file (or by file), whatever the tables' sizes and statistics. The same files as
    * an `IN (…)` list leave the access to the optimizer also under a named index: with 500 files of a round of 1,300
    * votes it read the round alone (every vote of the round locked), with 200 files of 1,200 rows aside it read the
    * whole index (every row aside of every round locked), and from 1,000 values it turns the list into a subquery
    * (`in_predicate_conversion_threshold`). One bound value, a JSON array of the ids (`JSON_TABLE`, MariaDB 10.6).
    *
    * Each file once, whatever the list repeats: a file twice in the table is joined twice, and a move back would
    * insert its vote twice (a duplicate key: the move rolled back). The ids are numbers by their type: a value that is
    * not one (which `JSON_TABLE` would turn into 0 or NULL with a warning) cannot reach the array.
    */
  def files(pageIds: Seq[Long]): SQLSyntax =
    sqls"JSON_TABLE(${pageIds.distinct.mkString("[", ",", "]")}, '$$[*]' COLUMNS (page_id BIGINT PATH '$$')) f"

  /** Vote ids as a table `v (id)`, to join `criteria_rate` from by its votes' ids through its named key
    * (`STRAIGHT_JOIN criteria_rate cr FORCE INDEX (…) ON cr.vote_id = v.id`): one lookup for each id, as [[files]] for
    * the files. The same ids as an `IN (…)` list were, by the table's size, a scan: a delete of criteria rates by a
    * list of vote ids read the whole table, with its index named too. Each id once; numbers by their type. Not for a
    * row by its own id: that key has no name to give (see above), and with none the join read a small table whole
    * ([[VoteJdbc.archiveOrphanRates]]).
    */
  def ids(ids: Seq[Long]): SQLSyntax =
    sqls"JSON_TABLE(${ids.distinct.mkString("[", ",", "]")}, '$$[*]' COLUMNS (id BIGINT UNSIGNED PATH '$$')) v"

  /** Those of [[All]] the connection's schema lacks, as `table.index`, or has under that name with other columns, as
    * `table.index (has a, b; expected a, b, c)`; one read of `information_schema`.
    */
  def missing(connection: Connection): Seq[String] = {
    val statement = connection.createStatement()
    try {
      statement.setQueryTimeout(3)
      val tables = All.map(_.table).distinct.map(t => s"'$t'").mkString(", ")
      val rows = statement.executeQuery(
        "SELECT TABLE_NAME, INDEX_NAME, COLUMN_NAME FROM information_schema.STATISTICS " +
          s"WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME IN ($tables) ORDER BY TABLE_NAME, INDEX_NAME, SEQ_IN_INDEX")
      try {
        // each index's columns, in the index's order
        val present = Iterator.continually(rows).takeWhile(_.next())
          .map(r => ((r.getString(1).toLowerCase, r.getString(2).toLowerCase), r.getString(3).toLowerCase)).toSeq
          .groupMap(_._1)(_._2)
        All.flatMap { i =>
          present.get((i.table, i.name.toLowerCase)) match {
            case None                          => Some(i.qualified)
            case Some(has) if has != i.columns =>
              Some(s"${i.qualified} (has ${has.mkString(", ")}; expected ${i.columns.mkString(", ")})")
            case _ => None
          }
        }
      } finally rows.close()
    } finally statement.close()
  }

  /** What a log line says of [[missing]]'s answer: the names, and what goes wrong without them. */
  def missingText(missing: Seq[String]): String =
    s"the schema lacks, or has with other columns, ${missing.mkString(", ")}: the vote moves and the jobs that remove votes name " +
      s"${if (missing.size == 1) "this index" else "these indexes"} in their statements, which fail without one " +
      "(error 1176) and read other rows through one of other columns (docs/db/practices.md §7.3a)"
}
