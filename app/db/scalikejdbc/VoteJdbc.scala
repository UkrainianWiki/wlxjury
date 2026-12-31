package db.scalikejdbc

import scalikejdbc._
import scalikejdbc.orm.CRUDMapper
import ua.org.wikimedia.wlx.jury.Vote

import java.math.{BigDecimal => JBigDecimal}
import java.time.{ZoneOffset, ZonedDateTime}

object VoteJdbc extends CRUDMapper[Vote] {

  override val tableName = "vote"

  val s = VoteJdbc.syntax("s")
  val u = User.u

  private def isNotDeleted = sqls.isNull(s.deletedAt)

  override lazy val defaultAlias = createAlias("s")

  /** The vote's time (`voted_at`, V97) as seconds since the epoch, exact to the millisecond, as
    * the extra column `<its result name>_ms`: a TIMESTAMP read as a JDBC timestamp is the
    * session time zone's wall time taken in the JVM's zone, wrong by their difference (2 h on a
    * UTC database session read by a Kyiv JVM); UNIX_TIMESTAMP of a TIMESTAMP column is its
    * stored instant whatever either zone. Every query a vote is read from selects it
    * ([[resultAll]], [[singleSelectQuery]] for the finders), as [[votedAt]] reads it.
    */
  def votedAtEpoch(p: QuerySQLSyntaxProvider[SQLSyntaxSupport[Vote], Vote]): SQLSyntax =
    sqls"UNIX_TIMESTAMP(${p.votedAt}) AS ${p.resultName.votedAt}_ms"

  /** A vote's columns, and its time as [[votedAtEpoch]]: what [[apply]] and [[extract]] read. */
  def resultAll(p: QuerySQLSyntaxProvider[SQLSyntaxSupport[Vote], Vote]): SQLSyntax =
    sqls"${p.result.*}, ${votedAtEpoch(p)}"

  // the finders' select: the vote's columns and its time ([[resultAll]])
  override def singleSelectQuery: SelectSQLBuilder[Vote] =
    select(resultAll(defaultAlias)).from(as(defaultAlias))

  /** The vote's time from [[votedAtEpoch]]'s column, an instant (in UTC) whatever the zones. */
  private def votedAt(rs: WrappedResultSet, c: ResultName[Vote]): Option[ZonedDateTime] =
    rs.bigDecimalOpt(c.votedAt.value + "_ms").map(seconds => DbTime.fromEpochSeconds(seconds).atZone(ZoneOffset.UTC))

  override def extract(rs: WrappedResultSet, c: ResultName[Vote]): Vote = Vote(
    pageId = rs.long(c.pageId),
    juryId = rs.long(c.juryId),
    roundId = rs.long(c.roundId),
    rate = rs.int(c.rate),
    id = rs.longOpt(c.id),
    createdAt = rs.timestampOpt(c.createdAt).map(_.toZonedDateTime),
    deletedAt = rs.timestampOpt(c.deletedAt).map(_.toZonedDateTime),
    monumentId = rs.stringOpt(c.monumentId),
    votedAt = votedAt(rs, c)
  )

  def apply(c: ResultName[Vote])(rs: WrappedResultSet): Vote =
    Vote(
      pageId = rs.long(c.pageId),
      juryId = rs.long(c.juryId),
      roundId = rs.long(c.roundId),
      rate = rs.int(c.rate),
      id = rs.longOpt(c.id),
      createdAt = rs.timestampOpt(c.createdAt).map(_.toZonedDateTime),
      deletedAt = rs.timestampOpt(c.deletedAt).map(_.toZonedDateTime),
      monumentId = rs.stringOpt(c.monumentId),
      votedAt = votedAt(rs, c)
    )

  def create(
      pageId: Long,
      rate: Int,
      juryId: Long,
      roundId: Long,
      createdAt: Option[ZonedDateTime] = None,
      monumentId: Option[String] = None
  )(implicit session: DBSession): Vote = {
    // the vote and its file's row in the round commit together (RoundImageJdbc.addVoted);
    // the round first, for update: a structural write (RoundWrites)
    val id = RoundImageJdbc.inTransaction(session) { implicit session =>
      RoundWrites.lock(Seq(roundId))
      val id = withSQL {
        insert
          .into(VoteJdbc)
          .namedValues(
            column.pageId -> pageId,
            column.rate -> rate,
            column.juryId -> juryId,
            column.roundId -> roundId,
            column.monumentId -> monumentId,
            // a vote inserted rated was rated now (V97); an unrated one has no time
            column.votedAt -> (if (Vote.isVoted(rate)) sqls"NOW(3)" else sqls"NULL")
          )
      }.updateAndReturnGeneratedKey()
      RoundImageJdbc.addVoted(Seq(roundId -> pageId), RoundImageJdbc.Origin.Manual)
      id
    }

    Vote(
      pageId = pageId,
      juryId = juryId,
      roundId = roundId,
      rate = rate,
      id = Some(id),
      createdAt = createdAt,
      monumentId = monumentId
    )
  }

  /** Inserts the vote rows, and adds their files to their rounds ([[RoundImageJdbc.addVoted]],
    * as `origin` added them), in one transaction: the caller's, or one of its own. A rated row's
    * `voted_at` (V97) is its [[Vote.votedAt]] if it has one (a vote copied with its time), else
    * the database's NOW(3); an unrated row's is NULL, whatever its `votedAt`. Their
    * rounds are locked for update first ([[RoundWrites.lock]]): an insert is a structural
    * write, and round_image's foreign key would otherwise lock them after the votes.
    */
  def batchInsert(selections: Iterable[Vote], origin: RoundImageJdbc.Origin = RoundImageJdbc.Origin.Manual)(implicit
      session: DBSession
  ): Unit = if (selections.nonEmpty) RoundImageJdbc.inTransaction(session) { implicit session =>
    RoundWrites.lock(selections.map(_.roundId).toSeq)
    val column = VoteJdbc.column
    val batchParams: Seq[Seq[Any]] =
      selections.map { i =>
        Seq(i.pageId, i.rate, i.juryId, i.roundId, i.monumentId.orNull,
          i.rate, i.votedAt.map(t => JBigDecimal.valueOf(t.toInstant.toEpochMilli, 3)).orNull)
      }.toSeq
    withSQL {
      insert
        .into(VoteJdbc)
        .namedValues(
          column.pageId -> sqls.?,
          column.rate -> sqls.?,
          column.juryId -> sqls.?,
          column.roundId -> sqls.?,
          column.monumentId -> sqls.?,
          // a given time as seconds since the epoch, not a JDBC timestamp (zone-dependent:
          // votedAtEpoch)
          column.votedAt -> sqls"IF(? <> 0, COALESCE(FROM_UNIXTIME(?), NOW(3)), NULL)"
        )
    }.batch(batchParams: _*).apply()
    RoundImageJdbc.addVoted(selections.map(v => v.roundId -> v.pageId), origin)
  }

  def byRound(roundId: Long)(implicit session: DBSession): Seq[Vote] =
    where("roundId" -> roundId).apply()

  def byRoundSelected(roundId: Long)(implicit session: DBSession): Seq[Vote] =
    where("roundId" -> roundId)
      .where(VoteSql.voted(s.rate))
      .apply()

  def byUser(user: User, roundId: Long)(implicit session: DBSession): Seq[Vote] =
    where("juryId" -> user.id, "roundId" -> roundId).apply()

  def byUserSelected(user: User, roundId: Long)(implicit session: DBSession): Seq[Vote] =
    where("juryId" -> user.id, "roundId" -> roundId)
      .where(VoteSql.voted(s.rate))
      .apply()

  def byUserNotSelected(user: User, roundId: Long)(implicit session: DBSession): Seq[Vote] =
    where("juryId" -> user.id, "roundId" -> roundId, "rate" -> Vote.Unrated).apply()

  /** Every juror's vote on the file in the round, with the juror, for the organisers' large
    * view: the highest rates first (a binary round's approvals), then the rejections, then the
    * jurors yet to vote; jurors of a rate by name. One query.
    */
  def byRoundAndImageWithJury(roundId: Long, imageId: Long)(implicit session: DBSession): Seq[(Vote, User)] =
    withSQL {
      select(sqls"${resultAll(s)}, ${u.result.*}")
        .from(VoteJdbc as s)
        .innerJoin(User as u)
        .on(u.id, s.juryId)
        .where
        .eq(s.roundId, roundId)
        .and
        .eq(s.pageId, imageId)
        .and
        .append(isNotDeleted)
    }.map(rs => (VoteJdbc(s)(rs), User(u)(rs))).list()
      .sortBy { case (vote, juror) =>
        (if (vote.isPositive) 0 else if (vote.isRejected) 1 else 2, -vote.rate, juror.fullname, juror.getId)
      }

  /** Whether the file is in the round: `in` it ([[RoundImageJdbc.isIn]]: it has vote rows
    * there), or with `juryId`, has that juror's vote row in it. As the galleries and large
    * view list a round's files, rows with vote's legacy `deleted_at` set count too.
    */
  def inRound(roundId: Long, pageId: Long, juryId: Option[Long])(implicit session: DBSession): Boolean =
    juryId match {
      case None     => RoundImageJdbc.isIn(roundId, pageId)
      case Some(id) =>
        sql"""SELECT EXISTS(SELECT 1 FROM vote WHERE round_id = $roundId AND page_id = $pageId AND jury_id = $id)"""
          .map(_.boolean(1)).single().getOrElse(false)
    }

  def findBy(pageId: Long, juryId: Long, roundId: Long)(implicit session: DBSession): Option[Vote] =
    where("pageId" -> pageId, "juryId" -> juryId, "roundId" -> roundId)
      .apply()
      .headOption

  /** A juror's vote on the file in the round (W1/h4 of
    * docs/plans/2026-11-03-write-path-simplification.md): the number of votes rated, 0 or 1.
    * In the caller's transaction (the specs' `testkit.TestData.rateVote` opens one, retried on a deadlock, for
    * an `AutoSession`; the app's votes go through [[rateIfOpen]]): the vote's id by a plain read, then its row
    * locked by its primary key (so the juror locks the clustered row first, as every delete or
    * move of it does, not its unique secondary entry first: one row, two indexes, deadlocked);
    * then, read with a lock, whether the juror is stopped on the round (an inactive round_user
    * row, P6: also when the stop races the vote) and whether the round has criteria (a criteria
    * round's votes are per criterion, [[ua.org.wikimedia.wlx.jury.CriteriaRate.updateRate]]; a change
    * of its criteria locks the round's votes first, [[RoundCriterion.update]], so a vote waiting
    * for it reads the committed criteria); then the rate. A juror's vote never locks the round for update: it is
    * row-level, not a structural write ([[RoundWrites]]). The gallery's and the large view's votes go through
    * [[rateIfOpen]], which share-locks the round first (the airtight pause); this method alone checks no round.
    *
    * A vote row replaced while the juror waited for its lock (a restore moves a rated vote back
    * over the juror's unrated new one, [[ImageJdbc]]'s `moveVotesBack`: deleted, and the
    * restored row inserted with its own id) is found again by a second plain read, which at
    * READ COMMITTED sees the restore's commit, and that row is rated: by its id, as before.
    */
  def rate(pageId: Long, juryId: Long, roundId: Long, rate: Int = 1)(implicit session: DBSession): Int =
    rateFound(pageId, juryId, roundId, rate)(session)

  /** A juror's vote from the gallery or the large view: [[rate]] in one transaction that first reads the round
    * share-locked ([[Round.voteGate]], the airtight pause): written only while the round is open to its jurors as
    * committed now, so that a job's freeze waits for it and it never lands in a frozen round. Left: not written,
    * the round paused or closed. Lock order: `round` (shared) → `vote` → `round_user`, `round_criterion` (shared)
    * → `round_image_dirty` (db practices §7.1). Retried on a deadlock ([[WriteTx]]). `shown`: the rates id the vote's
    * page showed, always named (a request without it is refused before: the maintainer's decision of 2026-12-05),
    * checked by the gate under its lock (not written if it differs: [[Round.VoteGate.RatingChanged]]).
    */
  def rateIfOpen(pageId: Long, juryId: Long, roundId: Long, rate: Int, shown: Int): Either[Round.VoteGate, Int] =
    WriteTx.write { tx =>
      Round.voteGate(roundId, shown)(tx) match {
        case Round.VoteGate.Open => Right(rateFound(pageId, juryId, roundId, rate)(tx))
        case closed              => Left(closed)
      }
    }

  /** The vote's id read on the transaction's own connection, before the locks (a plain read), then [[rateIn]]. */
  private def rateFound(pageId: Long, juryId: Long, roundId: Long, rate: Int)(s: DBSession): Int =
    voteId(pageId, juryId, roundId)(s).fold(0) { id =>
      rateIn(id, juryId, roundId, rate)(s).getOrElse {
        voteId(pageId, juryId, roundId)(s).filter(_ != id).flatMap(rateIn(_, juryId, roundId, rate)(s)).getOrElse(0)
      }
    }

  private def voteId(pageId: Long, juryId: Long, roundId: Long)(implicit session: DBSession): Option[Long] =
    sql"SELECT id FROM vote WHERE page_id = $pageId AND jury_id = $juryId AND round_id = $roundId".map(_.long(1)).single()

  /** [[rate]] of the vote `id` in the caller's transaction. A rate that changes sets the vote's
    * `voted_at` to now, or clears it with the rate back to unrated ([[VoteSql.votedAt]]); the
    * same rate again keeps it. A rate that changes marks the
    * file's counts in the round dirty, last ([[RoundCounts.markFile]], P2a): no count delta and
    * no lock on its `round_image` row; the round itself only shared, by [[rateIfOpen]]'s gate.
    *
    * A ✗ (-1) is checked against the round's worst mark by the caller (`Round.acceptsRate`, on the
    * round read before), not here: the rate isn't checked again under the gate's shared lock on the round row, so a ✗
    * racing the option's turn-off is taken, as a ✗ given just before it is (both stay, counted as 0; round images §18).
    *
    * @return the number of votes rated (0 or 1), or None if the row `id` is gone
    */
  private[scalikejdbc] def rateIn(id: Long, juryId: Long, roundId: Long, rate: Int)(implicit
      session: DBSession
  ): Option[Int] = {
    // the vote's file and its rate before, read as it is locked
    val locked =
      sql"SELECT page_id, rate FROM vote WHERE id = $id AND jury_id = $juryId AND round_id = $roundId FOR UPDATE"
        .map(rs => rs.long(1) -> rs.int(2)).single()
    def stopped = sql"""SELECT 1 FROM round_user WHERE round_id = $roundId AND user_id = $juryId AND active = FALSE
                        LOCK IN SHARE MODE""".map(_ => ()).single().isDefined
    def criteria = sql"SELECT 1 FROM round_criterion WHERE round_id = $roundId LIMIT 1 LOCK IN SHARE MODE"
      .map(_ => ()).single().isDefined
    locked.map {
      case (pageId, before) if !stopped && !criteria =>
        val updated =
          sql"UPDATE vote SET rate = $rate, voted_at = ${VoteSql.votedAt(before, rate)} WHERE id = $id".update()
        if (rate != before) RoundCounts.markFile(roundId, pageId)
        updated
      case _ => 0
    }
  }

  def allJurors(roundId: Long)(implicit session: DBSession): Long =
    where("roundId" -> roundId)
      .distinctCount("juryId")

  /** Whether a juror has given a file of the round stars (a rate above 0, of a vote not
    * deleted): until then every file scores 0 under each score rule, a worst mark (-1) counting
    * as 0 in all of them. One read of the (round_id, rate) index; the round form's score rule
    * warning, which a round with only worst marks therefore doesn't show.
    */
  def hasStarVote(roundId: Long)(implicit session: DBSession): Boolean =
    sql"""SELECT 1 FROM vote WHERE round_id = $roundId AND ${VoteSql.positive(VoteSql.bare)} AND deleted_at IS NULL LIMIT 1"""
      .map(_.int(1)).single().isDefined

  /** Of `pageIds`, the round's files with work recorded (R2b plan §4): a cast vote (`rate <> 0`, in
    * `vote` or aside in `vote_aside`), or, `criteria`, a criteria mark above 0 on a vote whose own rate
    * is 0 (partly rated: voted). A row of rate 0 without marks is an open task, not work. Plain reads,
    * each by the `(round_id, page_id, rate)` indexes; the caller gives at most one window of files.
    */
  def workRecorded(roundId: Long, pageIds: Seq[Long], criteria: Boolean)(implicit session: DBSession): Set[Long] =
    if (pageIds.isEmpty) Set.empty
    else {
      val cast =
        sql"""SELECT DISTINCT page_id FROM vote WHERE round_id = $roundId AND page_id IN ($pageIds) AND rate <> 0"""
          .map(_.long(1)).list()
      val aside =
        sql"""SELECT DISTINCT page_id FROM vote_aside WHERE round_id = $roundId AND page_id IN ($pageIds) AND rate <> 0"""
          .map(_.long(1)).list()
      val marked = if (!criteria) Nil
      else sql"""SELECT DISTINCT v.page_id FROM vote v STRAIGHT_JOIN criteria_rate cr ON cr.vote_id = v.id
                   WHERE v.round_id = $roundId AND v.page_id IN ($pageIds) AND v.rate = 0 AND cr.rate > 0"""
        .map(_.long(1)).list()
      (cast ++ aside ++ marked).toSet
    }

  /** Whether the round has a cast vote (the maintainer's decision of 2026-12-01, docs/plans/2026-12-01-rating-lock-new-rounds.md):
    * a rate other than 0, in `vote` or aside in `vote_aside`, or, `criteria` (a round with criteria), a criterion's mark
    * (a criteria rate above 0) on a vote whose own rate is 0 (partly rated). The rows of rate 0 a distribution adds are
    * tasks, no votes ([[RoundImageJdbc.hasVotes]] counts them). A round without criteria has no marks: its criteria
    * can't change once one is cast (`RoundCriterion.update`). Plain reads, each `LIMIT 1`: by the round's rates in its
    * index, and for the marks the round's rate-0 rows probing `criteria_rate` by their vote. Read under the round's lock
    * (`FOR UPDATE`) it sees every vote committed: the gallery's and the large view's votes hold the round shared while
    * they write (`Round.voteGate`).
    */
  def castIn(roundId: Long, criteria: Boolean)(implicit session: DBSession): Boolean =
    Seq(sqls"vote", sqls"vote_aside").exists { table =>
      sql"SELECT 1 FROM $table WHERE round_id = $roundId AND rate <> 0 LIMIT 1".map(_.int(1)).single().isDefined ||
        criteria && sql"""SELECT 1 FROM $table v STRAIGHT_JOIN criteria_rate cr ON cr.vote_id = v.id
                          WHERE v.round_id = $roundId AND v.rate = 0 AND cr.rate > 0 LIMIT 1""".map(
          _.int(1)).single().isDefined
    }

  /** Whether the juror has a cast vote in the round, as [[castIn]] means it (a rate other than 0 in `vote` or
    * `vote_aside`, or a criterion's mark on a partly rated vote), for this juror only: the jurors' notice of a rating
    * change, shown until the juror's first vote (task 8b). Plain reads, each `LIMIT 1`, stopping at the first found: by
    * the `(jury_id, round_id, rate …)` prefix of the juror gallery's index (`vote_jury_round_rate_mon_page_idx` on
    * MariaDB 10.6, `vote_jury_round_ratedesc_mon_page_idx` on 10.8+, V85/V99) and of `vote_aside`'s copy
    * (`vote_aside_jury_round_rate_mon_page_idx`); for the marks, the juror's rate-0 rows probing `criteria_rate` by
    * their vote.
    */
  def castBy(roundId: Long, juryId: Long, criteria: Boolean)(implicit session: DBSession): Boolean =
    Seq(sqls"vote", sqls"vote_aside").exists { table =>
      sql"SELECT 1 FROM $table WHERE jury_id = $juryId AND round_id = $roundId AND rate <> 0 LIMIT 1"
        .map(_.int(1)).single().isDefined ||
        criteria && sql"""SELECT 1 FROM $table v STRAIGHT_JOIN criteria_rate cr ON cr.vote_id = v.id
                          WHERE v.jury_id = $juryId AND v.round_id = $roundId AND v.rate = 0 AND cr.rate > 0 LIMIT 1"""
          .map(_.int(1)).single().isDefined
    }

  /** How many cast votes (`rate <> 0`, in `vote`) the round's files `pageIds` have together: a source preview's
    * "votes on the voted removals" (R4's effect on the round's results). A count over all jurors, never per juror.
    */
  def castCount(roundId: Long, pageIds: Seq[Long])(implicit session: DBSession): Long =
    if (pageIds.isEmpty) 0L
    else sql"SELECT COUNT(*) FROM vote WHERE round_id = $roundId AND page_id IN ($pageIds) AND rate <> 0"
      .map(_.long(1)).single().getOrElse(0L)

  /** The round's vote rows of `pageIds`, by file: (open tasks, rate 0; cast votes, rate other than 0).
    * The source preview's lists of removals show them (R2b plan §4).
    */
  def taskCounts(roundId: Long, pageIds: Seq[Long])(implicit session: DBSession): Map[Long, (Int, Int)] =
    if (pageIds.isEmpty) Map.empty
    else
      sql"""SELECT page_id, SUM(rate = 0), SUM(rate <> 0) FROM vote WHERE round_id = $roundId AND page_id IN ($pageIds)
               GROUP BY page_id"""
        .map(rs => rs.long(1) -> (rs.int(2), rs.int(3))).list().toMap

  /** Whether the round has a vote below 0 (a yes/no round's no, a rated round's ✗): one read of
    * the (round_id, rate) index. The CSV's legend of a rated round whose option was turned off.
    */
  def hasRejected(roundId: Long)(implicit session: DBSession): Boolean =
    sql"""SELECT 1 FROM vote WHERE round_id = $roundId AND ${VoteSql.rejected(VoteSql.bare)} LIMIT 1"""
      .map(_.int(1)).single().isDefined

  private[scalikejdbc] val DeleteChunk = 5000

  /** Vote ids per read of their criteria rates ([[votedByCriteria]]): below 1,000, see there. */
  private val RatesChunk = 500

  /** Those of the votes `ids` with a criterion rated (a rate above 0), read with a shared
    * lock: votes whose rate is 0 but that hold a juror's work, in a criteria round (U5). The
    * caller has locked the votes (their rates are written only then). Through the rates' key by vote, named, and in
    * lists shorter than the server's `in_predicate_conversion_threshold` (1,000: from there an `IN` list becomes a
    * subquery, and the named index no longer decides the access): with 5,000 ids the optimizer read the whole table
    * and share-locked every vote's rates (the stress run of 2026-12-06; a move back calls this, [[ImageJdbc]]'s
    * `moveVotesBack`, db practices §7.3a). The jobs that move a juror's unrated votes ask the same way
    * (`RoundRebalanceHandler`: its own read, a list of up to 2,000 ids with no index named, read the whole table from
    * 1,000 ids where the table was small beside the list, and share-locked the rates of every round's votes). The
    * rows are selected and made distinct here, not by `SELECT DISTINCT` (§7.3a).
    */
  def votedByCriteria(ids: Seq[Long])(implicit session: DBSession): Set[Long] =
    ids.grouped(RatesChunk).flatMap { chunk =>
      sql"""SELECT vote_id FROM criteria_rate FORCE INDEX (${VoteMoveIndexes.RatesByVote.sql})
            WHERE vote_id IN ($chunk) AND rate > 0 LOCK IN SHARE MODE"""
        .map(_.long(1)).list()
    }.toSet

  /** Every vote of the files `pageIds` in the round, locked for update: (id, page id, juror, rate), by id. Joined
    * from the files ([[VoteMoveIndexes.files]]) through the index that starts with the round, named: one lookup by
    * round and file for each file, 500 files at a time (db practices §7.3a). As a list of files in the `WHERE` the
    * read was, by the tables' sizes, the whole round, or from 1,000 files the whole table (a row of another round
    * that another writer held was waited for).
    */
  def lockInRound(roundId: Long, pageIds: Seq[Long])(implicit session: DBSession): Seq[(Long, Long, Long, Int)] =
    pageIds.distinct.sorted.grouped(RatesChunk).flatMap { chunk =>
      sql"""SELECT s.id, s.page_id, s.jury_id, s.rate FROM ${VoteMoveIndexes.files(chunk)}
            STRAIGHT_JOIN vote s FORCE INDEX (${VoteMoveIndexes.VoteByRound.sql})
              ON s.round_id = $roundId AND s.page_id = f.page_id
            FOR UPDATE""".map(rs => (rs.long(1), rs.long(2), rs.long(3), rs.int(4))).list()
    }.toSeq.sortBy(_._1)

  /** The round's votes `votes` (id -> page id, as a plain read of the round found them) locked for update, in `vote`
    * or (`aside`) in `vote_aside`: those still there, as (id, page id, juror, rate, monument id), by id. Joined from
    * their files through the table's index that starts with the round, named, the ids beside it, 500 votes at a time,
    * as [[deleteInRound]]: the rows of these ids are locked, and of the same files' other votes in the round the
    * entries of that index; no row of another round or file is read.
    *
    * By a list of ids alone (`… WHERE id IN (…) ORDER BY id FOR UPDATE`, up to 2,000 ids) the read was a range of the
    * id key under 1,000 ids; from 1,000, where the ids were more than about half of the table, it read the table whole
    * through that key and kept every row locked, and waited for a row of another round that another writer held (the
    * review of 2026-12-08, K1; the same where the id key is `UNIQUE KEY id`).
    */
  def lockInRoundByIds(roundId: Long, votes: Seq[(Long, Long)], aside: Boolean = false)(implicit
      session: DBSession): Seq[(Long, Long, Long, Int, Option[String])] = {
    val (table, byRound) =
      if (aside) (sqls"vote_aside", VoteMoveIndexes.AsideByRound) else (sqls"vote", VoteMoveIndexes.VoteByRound)
    votes.distinct.sortBy { case (id, pageId) => (pageId, id) }.grouped(RatesChunk).flatMap { chunk =>
      sql"""SELECT s.id, s.page_id, s.jury_id, s.rate, s.monument_id FROM ${VoteMoveIndexes.files(chunk.map(_._2))}
            STRAIGHT_JOIN $table s FORCE INDEX (${byRound.sql})
              ON s.round_id = $roundId AND s.page_id = f.page_id
            WHERE s.id IN (${chunk.map(_._1)})
            FOR UPDATE""".map(rs => (rs.long(1), rs.long(2), rs.long(3), rs.int(4), rs.stringOpt(5))).list()
    }.toSeq.sortBy(_._1)
  }

  /** Deletes the round's votes `votes` (id -> page id; rows the caller holds locked): joined from their files through
    * the index that starts with the round, named, the ids beside it, 500 votes at a time. By a list of ids alone
    * the delete read the whole table where the list was a quarter of it and more, and waited for a row of another
    * round that another writer held. A structural write: the caller has locked
    * the round first ([[RoundWrites]]; checked). The votes' criteria rates go first ([[deleteRates]]).
    *
    * @return the votes deleted
    */
  def deleteInRound(roundId: Long, votes: Seq[(Long, Long)])(implicit session: DBSession): Int =
    if (votes.isEmpty) 0
    else {
      RoundWrites.requireRounds(Seq(roundId))
      votes.distinct.sortBy { case (id, pageId) => (pageId, id) }.grouped(RatesChunk).map { chunk =>
        sql"""DELETE s FROM ${VoteMoveIndexes.files(chunk.map(_._2))}
              STRAIGHT_JOIN vote s FORCE INDEX (${VoteMoveIndexes.VoteByRound.sql})
                ON s.round_id = $roundId AND s.page_id = f.page_id
              WHERE s.id IN (${chunk.map(_._1)})""".update()
      }.sum
    }

  /** Deletes the criteria rates of the round's votes `voteIds` (rows of `vote` or `vote_aside` the caller holds
    * locked: a rate is written only while its vote is). Joined from the ids ([[VoteMoveIndexes.ids]]) through the
    * rates' key by vote, named, 500 votes at a time: a delete by a list of vote ids read the whole table where it was
    * small beside the list (with the index named too), and waited for a rate of another round's vote that a juror's
    * criteria vote held. A structural write: the caller has locked the round first ([[RoundWrites]]; checked).
    *
    * @return the rates deleted
    */
  def deleteRates(roundId: Long, voteIds: Seq[Long])(implicit session: DBSession): Int =
    if (voteIds.isEmpty) 0
    else {
      RoundWrites.requireRounds(Seq(roundId))
      voteIds.distinct.sorted.grouped(RatesChunk).map { chunk =>
        sql"""DELETE cr FROM ${VoteMoveIndexes.ids(chunk)}
              STRAIGHT_JOIN criteria_rate cr FORCE INDEX (${VoteMoveIndexes.RatesByVote.sql}) ON cr.vote_id = v.id"""
          .update()
      }.sum
    }

  /** Of the vote ids `ids`, those that have a row in `table` (`vote` or `vote_aside`), each locked for update, in id
    * order. One statement for each id: a row by its id alone is one lookup of the table's id key at any size (`const`),
    * and that key can't be named in a join (production has it as `UNIQUE KEY id` on an older table,
    * [[VoteMoveIndexes]]). By a list of ids in one statement the read was a whole index of the table where the table
    * was small beside the list (`vote_aside` from 1,000 ids of 3,200 rows, `vote` in a test): every row of every
    * round locked, none of them the list's; and a join from the ids with no index named read a table of one row
    * whole. Its one caller bounds the ids ([[archiveOrphanRates]]).
    */
  private def lockByIds(table: SQLSyntax, ids: Seq[Long])(implicit session: DBSession): Seq[Long] =
    ids.distinct.sorted.flatMap(id => sql"SELECT id FROM $table WHERE id = $id FOR UPDATE".map(_.long(1)).single())

  /** Of the criteria rates `rates` (rate id -> the vote id it names), archives in `criteria_rate_orphan` (with
    * `reason`, as V78 did) and deletes those of no vote. Its own guard, in place of a round's lock (a rate of no vote
    * has no round): it looks the votes up itself with locks first, in `vote`, then in `vote_aside` ([[lockByIds]]:
    * one moved or written meanwhile is found), and leaves every rate whose vote is in either. Each rate is then
    * locked for update, archived and deleted by its id alone, in id order, a statement at a time as [[lockByIds]]:
    * by a list of ids these statements read a whole index, or the whole table, where the table was small beside the
    * list. Five statements a rate at most, so the caller passes a bounded number
    * (`RoundImageCheckHandler.OrphanBatch`: the repair of every round is the one caller, for rates that should not
    * exist).
    *
    * @return the rates deleted
    */
  def archiveOrphanRates(rates: Seq[(Long, Long)], reason: String)(implicit session: DBSession): Int = {
    val voteIds = rates.map(_._2).distinct.sorted
    val found = Seq(sqls"vote", sqls"vote_aside").flatMap(table => lockByIds(table, voteIds)).toSet
    rates.collect { case (id, voteId) if !found(voteId) => id }.distinct.sorted.map { id =>
      sql"SELECT id FROM criteria_rate WHERE id = $id FOR UPDATE".map(_.long(1)).single()
      sql"""INSERT INTO criteria_rate_orphan (id, vote_id, criteria, rate, reason)
            SELECT id, vote_id, criterion_id, rate, $reason FROM criteria_rate WHERE id = $id""".update()
      sql"DELETE FROM criteria_rate WHERE id = $id".update()
    }.sum
  }

  /** Deletes the votes `where` selects (on alias `v`), in vote and in vote_aside,
    * with their criteria rates (criteria_rate.vote_id has no foreign key, and a cascade
    * would not do: moving a vote aside deletes it from vote). Per table, the votes are
    * locked first (`FOR UPDATE`: a shared lock taken by the joins below would deadlock, on
    * its upgrade, with a juror voting on one of them), then their rates and they are deleted:
    * rates are written only while their vote is locked ([[ua.org.wikimedia.wlx.jury.CriteriaRate.updateRate]]).
    * Last, their files' rows in their rounds follow what is left ([[RoundImageJdbc.sync]]: a
    * file with no votes left there keeps its row and status, P3-1). A structural
    * write: the caller has locked the votes' rounds first ([[RoundWrites]]; checked).
    *
    * @param byRoundAndFile `where` binds the round and the file (`v.round_id = … AND v.page_id …`): the statements
    *                       then name the table's index that starts with the round ([[VoteMoveIndexes]]), so the
    *                       locking read and the deletes go through the round's entries of the files, as the vote
    *                       moves do (db practices §7.3a); without it the access is the optimizer's by `where`
    * @return the votes deleted
    */
  def deleteVotes(where: SQLSyntax, byRoundAndFile: Boolean = false)(implicit session: DBSession): Int = {
    val tables: Seq[(SQLSyntax, VoteMoveIndexes.Named)] =
      Seq((sqls"vote", VoteMoveIndexes.VoteByRound), (sqls"vote_aside", VoteMoveIndexes.AsideByRound))
    val touched = tables.map { case (table, byRound) =>
      val hint = if (byRoundAndFile) sqls"FORCE INDEX (${byRound.sql})" else SQLSyntax.empty
      val pairs = lockPairs(table, hint, where)
      RoundWrites.requireRounds(pairs.map(_._1))
      // from the votes to their rates by criteria_rate_vote_criterion_uidx: from criteria_rate, the
      // statement would lock (and scan) every rate
      sql"DELETE cr FROM $table v $hint STRAIGHT_JOIN criteria_rate cr ON cr.vote_id = v.id WHERE $where".update()
      pairs -> sql"DELETE v FROM $table v $hint WHERE $where".update()
    }
    RoundImageJdbc.syncPairs(touched.flatMap(_._1).distinct)
    touched.map(_._2).sum
  }

  /** Locks the votes `where` selects (on alias `v`) in `table` for an update, as [[lockVotes]] does, through the index
    * `hint` names if any, and answers their (round id, page id) pairs. Every row is read and the pairs made distinct
    * here: `SELECT DISTINCT … FOR UPDATE` may read one entry of each pair through an index and lock that one alone
    * (db practices §7.3a; as [[ImageJdbc]]'s `moveVotesAside`).
    */
  private[scalikejdbc] def lockPairs(table: SQLSyntax, hint: SQLSyntax, where: SQLSyntax)(implicit
      session: DBSession): Seq[(Long, Long)] =
    sql"SELECT v.round_id, v.page_id FROM $table v $hint WHERE $where FOR UPDATE"
      .map(rs => rs.long(1) -> rs.long(2))
      .list().distinct

  /** Locks the votes `where` selects (on alias `v`) in `table` for an update: `COUNT(*)`
    * locks every row it reads and sends none.
    */
  private[scalikejdbc] def lockVotes(table: SQLSyntax, where: SQLSyntax)(implicit session: DBSession): Unit =
    sql"SELECT COUNT(*) FROM $table v WHERE $where FOR UPDATE".map(_.int(1)).single(): Unit

}
