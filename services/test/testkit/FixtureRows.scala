package testkit

import ua.org.wikimedia.wlx.jury.Criterion

/** A [[ReadOnlyFixtureSpec]]'s own rows (testing practices §2.1b): what its write check reads beside other specs, and
  * what its build again removes, instead of every table's rows. The spec names the roots ([[Roots]]: its contests, and
  * the accounts that are a member of none, as root); the rest follows from them in the database ([[keys]]): the
  * contests' rounds, members, files, series, categories, monuments (by their contest), votes, sources and criteria.
  * Each table is read by its keys ([[Predicates]]), or not at all ([[Unscoped]]): a table the schema has that is in
  * neither fails the read, so a new table is a decision.
  *
  * What a scoped read cannot see: a row of no fixture's key written in an example (a new account that is a member of
  * nothing, a file of no fixture's round, a category, a job or a change log row of no fixture's contest or account),
  * a row of another spec's, and the [[Unscoped]] tables' rows. A spec alone in its JVM (one spec in flight: CI) keeps
  * the whole server's check, and checks its roots against its build ([[requireComplete]]).
  *
  * Read and written on [[DbWrites]]' own connection as root, outside the pools.
  */
object FixtureRows {

  /** What a fixture names as its own: its contests, the rounds and files of none of them, and the accounts (by id or
    * email) that are a member of none of them (root, an account of no contest).
    */
  final case class Roots(contests: Set[Long] = Set.empty, accounts: Set[Long] = Set.empty,
      emails: Set[String] = Set.empty, rounds: Set[Long] = Set.empty, pageIds: Set[Long] = Set.empty) {
    def ++(o: Roots): Roots = Roots(contests ++ o.contests, accounts ++ o.accounts, emails ++ o.emails,
      rounds ++ o.rounds, pageIds ++ o.pageIds)
  }

  /** The fixture's keys, as the database has them: the [[Roots]] and what follows from them. */
  final case class Keys(contests: Set[Long], rounds: Set[Long], accounts: Set[Long], pageIds: Set[Long],
      series: Set[Long], categories: Set[Long], votes: Set[Long], sources: Set[Long], criteria: Set[Long]) {
    def ++(o: Keys): Keys = Keys(contests ++ o.contests, rounds ++ o.rounds, accounts ++ o.accounts,
      pageIds ++ o.pageIds, series ++ o.series, categories ++ o.categories, votes ++ o.votes, sources ++ o.sources,
      criteria ++ o.criteria)
  }

  private def in(ids: Set[Long]): String =
    if (ids.isEmpty) "(NULL)" else ids.toSeq.sorted.mkString("(", ", ", ")")

  private def inText(values: Set[String]): String =
    if (values.isEmpty) "(NULL)"
    else values.toSeq.sorted.map(v => "'" + v.replace("\\", "\\\\").replace("'", "''") + "'").mkString("(", ", ", ")")

  private def longs(sql: String): Set[Long] = DbWrites.rows(sql)(_.getLong(1)).toSet

  /** The [[Roots]]' keys now: their contests' rounds, members and the rest. */
  def keys(roots: Roots): Keys = {
    val contests = roots.contests ++
      longs(s"SELECT contest_id FROM round WHERE id IN ${in(roots.rounds)} AND contest_id IS NOT NULL")
    val c = in(contests)
    val rounds = roots.rounds ++ longs(s"SELECT id FROM round WHERE contest_id IN $c")
    val r = in(rounds)
    val contestSeries = longs(s"SELECT series_id FROM contest_jury WHERE id IN $c AND series_id IS NOT NULL") ++
      longs(s"SELECT live_series_id FROM contest_jury WHERE id IN $c AND live_series_id IS NOT NULL")
    val accounts = roots.accounts ++ longs(s"SELECT id FROM users WHERE email IN ${inText(roots.emails)}") ++
      longs(s"SELECT user_id FROM user_contest WHERE contest_id IN $c") ++
      longs(s"SELECT user_id FROM round_user WHERE round_id IN $r") ++
      longs(s"SELECT user_id FROM series_admin WHERE series_id IN ${in(contestSeries)}")
    val sources = longs(s"SELECT id FROM round_source WHERE round_id IN $r OR contest_id IN $c")
    // a contest's files are in its category (its import's, `addToContestCategory`), and some carry its id
    val contestCategories = longs(s"SELECT category_id FROM contest_jury WHERE id IN $c AND category_id IS NOT NULL")
    val pageIds = roots.pageIds ++ longs(s"SELECT page_id FROM images WHERE contest IN $c") ++
      longs(s"SELECT page_id FROM category_members WHERE category_id IN ${in(contestCategories)}") ++
      longs(s"SELECT page_id FROM round_image WHERE round_id IN $r") ++
      longs(s"SELECT page_id FROM vote WHERE round_id IN $r AND page_id IS NOT NULL") ++
      longs(s"SELECT page_id FROM vote_aside WHERE round_id IN $r AND page_id IS NOT NULL") ++
      longs(s"SELECT page_id FROM round_source_file WHERE source_id IN ${in(sources)}")
    val p = in(pageIds)
    val u = in(accounts)
    val series = contestSeries ++ longs(s"SELECT id FROM series WHERE created_by IN $u")
    val categories = contestCategories ++ longs(s"SELECT category_id FROM category_members WHERE page_id IN $p")
    val votes = longs(s"SELECT id FROM vote WHERE round_id IN $r") ++
      longs(s"SELECT id FROM vote_aside WHERE round_id IN $r")
    // the shipped criteria are every contest's: never the fixture's own
    val criteria = (longs(s"SELECT criterion_id FROM round_criterion WHERE round_id IN $r") ++
      longs(s"SELECT id FROM criterion WHERE created_by IN $u")).filter(_ > Criterion.Shipped.size)
    Keys(contests, rounds, accounts, pageIds, series, categories, votes, sources, criteria)
  }

  /** Each table's rows of the fixture, by its keys: a `WHERE` condition. */
  val Predicates: Map[String, Keys => String] = {
    def c(k: Keys) = in(k.contests)
    def r(k: Keys) = in(k.rounds)
    def u(k: Keys) = in(k.accounts)
    def p(k: Keys) = in(k.pageIds)
    def votes(k: Keys) = s"round_id IN ${r(k)} OR jury_id IN ${u(k)} OR page_id IN ${p(k)}"
    def members(k: Keys) = s"category_id IN ${in(k.categories)} OR page_id IN ${p(k)}"
    def ofRound(k: Keys) = s"round_id IN ${r(k)} OR page_id IN ${p(k)}"
    Map[String, Keys => String](
      "account_change" -> (k => s"user_id IN ${u(k)} OR actor_id IN ${u(k)} OR contest_id IN ${c(k)}"),
      "account_join_request" -> (k =>
        s"first_account_id IN ${u(k)} OR second_account_id IN ${u(k)} OR requested_by IN ${u(k)} OR " +
          s"decided_by IN ${u(k)} OR contest_id IN ${c(k)}"),
      "account_token" -> (k => s"user_id IN ${u(k)} OR created_by IN ${u(k)} OR contest_id IN ${c(k)}"),
      "api_token" -> (k => s"user_id IN ${u(k)}"),
      "category" -> (k => s"id IN ${in(k.categories)}"),
      "category_members" -> members,
      "category_members_orphans" -> members,
      "comment" -> (k => s"round_id IN ${r(k)} OR contest_id IN ${c(k)} OR user_id IN ${u(k)}"),
      "contest_change" -> (k => s"contest_id IN ${c(k)} OR actor_id IN ${u(k)} OR series_id IN ${in(k.series)}"),
      "contest_jury" -> (k => s"id IN ${c(k)}"),
      "criteria" -> (k => s"round IN ${r(k)} OR contest IN ${c(k)}"),
      "criteria_rate" -> (k => s"vote_id IN ${in(k.votes)}"),
      "criteria_rate_orphan" -> (k => s"vote_id IN ${in(k.votes)}"),
      "criterion" -> (k => s"id IN ${in(k.criteria)} OR created_by IN ${u(k)}"),
      "images" -> (k => s"page_id IN ${p(k)} OR contest IN ${c(k)}"),
      "image_renames" -> (k => s"page_id IN ${p(k)}"),
      "job" -> (k => s"contest_id IN ${c(k)} OR created_by IN ${u(k)}"),
      "legacy_password_retired" -> (k => s"user_id IN ${u(k)}"),
      // by its contest alone: a file names monuments of the lists (phaseContest's `80-361-000n`), not the fixture's
      "monument" -> (k => s"contest IN ${c(k)}"),
      "round" -> (k => s"id IN ${r(k)} OR contest_id IN ${c(k)}"),
      "round_criterion" -> (k => s"round_id IN ${r(k)}"),
      "round_image" -> ofRound,
      "round_image_dirty" -> ofRound,
      "round_image_event" -> ofRound,
      "round_source" -> (k => s"id IN ${in(k.sources)} OR round_id IN ${r(k)} OR contest_id IN ${c(k)}"),
      "round_source_file" -> (k => s"source_id IN ${in(k.sources)}"),
      "round_source_input" -> (k => s"source_id IN ${in(k.sources)}"),
      "round_user" -> (k => s"round_id IN ${r(k)} OR user_id IN ${u(k)}"),
      "screen_profile" -> (k => s"user_id IN ${u(k)}"),
      "series" -> (k => s"id IN ${in(k.series)} OR created_by IN ${u(k)}"),
      "series_admin" -> (k => s"series_id IN ${in(k.series)} OR user_id IN ${u(k)}"),
      "user_contest" -> (k => s"contest_id IN ${c(k)} OR user_id IN ${u(k)}"),
      "user_identity" -> (k => s"user_id IN ${u(k)}"),
      "users" -> (k => s"id IN ${u(k)}"),
      "v62_rounds_turned_off" -> (k => s"round_id IN ${r(k)}"),
      "vote" -> votes,
      "vote_aside" -> votes,
      "vote_orphan" -> votes
    )
  }

  /** The tables of no fixture's rows, each with why: their writes are seen only by the whole server's check. */
  val Unscoped: Map[String, String] = Map(
    "flyway_schema_history" -> "the migrations' record",
    "legacy_password_retirement" -> "V81's one row, the server's grace period, which only serial specs move",
    "session_upgrade_window" -> "V80's one row, the server's window, which only serial specs set"
  )

  /** The schema's base tables, each with its columns in order. */
  private def columns(): Map[String, Seq[String]] = DbWrites.rows(
    """SELECT c.TABLE_NAME, c.COLUMN_NAME FROM information_schema.COLUMNS c
      |JOIN information_schema.TABLES t ON t.TABLE_SCHEMA = c.TABLE_SCHEMA AND t.TABLE_NAME = c.TABLE_NAME
      |WHERE c.TABLE_SCHEMA = DATABASE() AND t.TABLE_TYPE = 'BASE TABLE'
      |ORDER BY c.TABLE_NAME, c.ORDINAL_POSITION""".stripMargin
  )(r => r.getString(1) -> r.getString(2))
    .groupMap(_._1)(_._2)

  @volatile private var known: Map[String, Seq[String]] = _

  /** The tables read by their keys, with their columns; a table in neither list fails it. Read once a JVM. */
  private def scoped(): Map[String, Seq[String]] = {
    if (known == null) {
      val cols = columns()
      val unlisted = cols.keySet -- Predicates.keySet -- Unscoped.keySet
      require(unlisted.isEmpty,
        s"tables neither read by a fixture's keys nor unscoped (FixtureRows): " +
          unlisted.toSeq.sorted.mkString(", "))
      known = cols.filter { case (t, _) => Predicates.contains(t) }
    }
    known
  }

  /** Each scoped table's checksum over the fixture's rows (their count and the sum of their MD5s, as
    * [[DbWrites.state]]'s for a table with a generated column), in one statement.
    */
  def sums(k: Keys): Map[String, String] = {
    val tables = scoped().toSeq.sortBy(_._1)
    val sql = tables.map { case (t, cs) =>
      val row = cs.map(c => s"IFNULL(HEX(`$c`), '-')").mkString("CONCAT_WS('|', ", ", ", ")")
      s"SELECT '$t', CONCAT(COUNT(*), ':', IFNULL(SUM(CAST(CONV(LEFT(MD5($row), 15), 16, 10) AS UNSIGNED)), 0)) " +
        s"FROM `$t` WHERE ${Predicates(t)(k)}"
    }.mkString(" UNION ALL ")
    DbWrites.rows(sql)(r => r.getString(1) -> r.getString(2)).toMap
  }

  /** The fixture's rows counted, table by table (those with any). */
  def counts(k: Keys): Map[String, Long] =
    sums(k).map { case (t, s) => t -> s.takeWhile(_ != ':').toLong }.filter(_._2 > 0)

  /** Deletes the fixture's rows (a build again: the old build's), each table's by its keys now and by `earlier` (the
    * keys at its baseline: an example may have cut a row off the roots, a membership deleted), then checks that none
    * is left. Foreign keys aren't checked for the deletes: they are the fixture's rows only, and every table's of them
    * goes.
    */
  def remove(roots: Roots, earlier: Option[Keys] = None): Unit = {
    val k = earlier.fold(keys(roots))(keys(roots) ++ _)
    scoped().keys.toSeq.sorted.foreach { t =>
      DbWrites.update(s"SET STATEMENT foreign_key_checks = 0 FOR DELETE FROM `$t` WHERE ${Predicates(t)(k)}")
    }
    val left = counts(k)
    if (left.nonEmpty) throw new IllegalStateException(
      "the fixture's rows are still there after their delete: " + left.map { case (t, n) => s"$t: $n" }.mkString(", "))
  }

  /** The tables' rows before a build: each table's generated id column and its next value (for a table with one),
    * and its row count.
    */
  final case class Census(nextIds: Map[String, (String, Long)], rows: Map[String, Long])

  def census(): Census = {
    val tables = scoped().keys.toSeq.sorted
    val nextIds = DbWrites.rows(
      """SELECT t.TABLE_NAME, c.COLUMN_NAME, t.AUTO_INCREMENT FROM information_schema.TABLES t
        |JOIN information_schema.COLUMNS c ON c.TABLE_SCHEMA = t.TABLE_SCHEMA AND c.TABLE_NAME = t.TABLE_NAME
        |  AND c.EXTRA LIKE '%auto_increment%'
        |WHERE t.TABLE_SCHEMA = DATABASE() AND t.AUTO_INCREMENT IS NOT NULL""".stripMargin
    )(r => r.getString(1) -> (r.getString(2) -> r.getLong(3))).toMap.filter { case (t, _) => tables.contains(t) }
    val rows = DbWrites.rows(tables.map(t => s"SELECT '$t', COUNT(*) FROM `$t`").mkString(" UNION ALL "))(r =>
      r.getString(1) -> r.getLong(2)).toMap
    Census(nextIds, rows)
  }

  /** The rows a build made outside its keys, table by table: in a table with generated ids those at or above the id
    * it had next before the build that are not the fixture's; in another, the rows the build added less the
    * fixture's. Exact only when nothing else wrote beside the build (one spec in flight), and in a table without
    * generated ids only a net count: a row of an earlier spec's that the fixture's keys already reached (a file of a
    * page id the fixture reuses) counts as the fixture's, and can hide a row the roots miss.
    */
  def outside(before: Census, k: Keys): Map[String, Long] = {
    val after = census()
    val own = counts(k)
    scoped().keys.toSeq.sorted.flatMap { t =>
      val n = before.nextIds.get(t) match {
        case Some((column, next)) =>
          DbWrites.rows(s"SELECT COUNT(*) FROM `$t` WHERE `$column` >= $next AND (${Predicates(t)(k)}) IS NOT TRUE")(
            _.getLong(1)).head
        case None => after.rows(t) - before.rows(t) - own.getOrElse(t, 0L)
      }
      Option.when(n > 0)(t -> n)
    }.toMap
  }

  /** Fails when the build made rows outside its keys: its [[Roots]] miss an account or a contest. */
  def requireComplete(before: Census, k: Keys): Unit = {
    val out = outside(before, k)
    if (out.nonEmpty) throw new IllegalStateException(
      "the fixture's build made rows its roots don't reach (FixtureRows.Roots: an account of no contest, a contest " +
        s"not named): ${out.toSeq.sorted.map { case (t, n) => s"$t: $n" }.mkString(", ")}")
  }
}
