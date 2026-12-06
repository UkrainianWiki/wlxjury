package db.scalikejdbc

import db.scalikejdbc.RoundImageJdbc.{DqCode, DqRow, Status}
import play.api.Logger
import scalikejdbc._

/** Conflicts of interest in a round ([[CoiMembers]]), disqualified and requalified
  * (docs/plans/2026-11-02-round-images-two-step.md, §7 and P1b; D7, D8):
  *
  *  - **Disqualify** ("Leave out conflicts of interest" saved ticked on an existing round, or
  *    Matching files' Disqualified tab): the files' votes move aside (`vote_aside`) with their ids,
  *    so their rates and `criteria_rate` rows are kept, and their `round_image` rows become
  *    `dq` (`dq_code = coi`, the matched account and role as `dq_detail`, who, when). The files
  *    leave the jurors' lists and the round's counts; a restore on Commons leaves their votes
  *    aside; "Distribute new files" never adds them again (its anti-join reads every row).
  *  - **Requalify** (a mistaken match or an ended conflict, an admin's action with a reason
  *    code): each file back to its status before the disqualify (`round_image_event`, V88):
  *    the votes back exactly, the rows `in` again; a file that was `deleted` (deleted on Commons
  *    while the round was open) and still is stays `deleted`, its votes aside. A file deleted on
  *    Commons after it was disqualified is `in`, as any deleted file of a round that is not
  *    open: its votes move aside when the round opens ([[Round.setActiveGuarded]]). Two rare
  *    residual cases are listed at [[requalify]].
  *
  * Each file disqualified or requalified is recorded in `round_image_event`
  * ([[RoundImageEventJdbc]]) in the action's transaction, after its row: the round's history on
  * Matching files' Disqualified tab.
  *
  * Both are structural writes (W2): the round is locked for update first, in the action's own
  * transaction, and they are allowed only while the round is not open to its jurors (W7 of
  * docs/plans/2026-11-03-write-path-simplification.md): stopped, not being created, not frozen
  * by a next round's distribution, with no distribution of it queued or running. The status
  * is read under that lock. A juror's vote already in flight can still land: it is row-level
  * (its vote row locked by primary key), so a disqualify waits for it and moves the voted row,
  * or the vote finds its row gone and changes nothing.
  *
  * Each action is a log line on the `coi` logger, written at INFO (`conf/logback.xml` and
  * production's `conf/logback-production.xml`), with ids, codes and counts only: no file list (the round's history,
  * `round_image_event`, has the files).
  */
object RoundConflicts {

  val logger: Logger = Logger("coi")

  /** Why a file is requalified (D8): a code, not free text, so the log line carries no
    * request text.
    */
  object RequalifyReason {
    val MistakenMatch = "mistaken_match"
    val ConflictEnded = "conflict_ended"
    val All: Seq[String] = Seq(MistakenMatch, ConflictEnded)
  }

  /** What an action did, or why it did nothing. */
  sealed trait Outcome
  object Outcome {

    /** The files disqualified: page id, title and the person each is by. */
    final case class Disqualified(files: Seq[(Long, String, CoiMembers.Member)]) extends Outcome

    /** The files requalified. */
    final case class Requalified(pageIds: Seq[Long]) extends Outcome

    /** The round is open to its jurors (W7): it must be stopped first. */
    case object Open extends Outcome

    /** A next round's distribution reads the round's votes (it is frozen). */
    case object Frozen extends Outcome

    /** The round is being created, or a distribution of it is queued or running: it may
      * have read the round before the action, and add the files back.
      */
    case object Distributing extends Outcome

    /** A change of the round's files or jurors per file is half applied (R4, R5; decision Q2): its Retry would undo a
      * requalify or a disqualify of its files. `key`: [[services.distribution.RoundJobGate.keyOf]] the job.
      */
    final case class HalfApplied(key: String) extends Outcome

    case object NotFound extends Outcome
  }

  /** Locks the round for update (recorded, [[RoundWrites]]) and decides from what it reads
    * under that lock whether an action may run: the contest id, or why not.
    *
    * @param distributionKey the dedupe key of the round's distribution jobs. Creating or
    *                        retrying one locks the round first too, so either the job sees the
    *                        action's rows, or the action sees the job.
    */
  private def gate(roundId: Long, distributionKey: String)(implicit session: DBSession): Either[Outcome, Long] =
    sql"""SELECT contest_id, distributing, freeze_count, ${Round.openCond(sqls"round")}
          FROM round WHERE id = $roundId FOR UPDATE"""
      .map(rs => (rs.long(1), rs.booleanOpt(2).getOrElse(false), rs.int(3), rs.booleanOpt(4).getOrElse(false)))
      .single() match {
      case None => Left(Outcome.NotFound)
      case Some((contestId, distributing, frozen, open)) =>
        RoundWrites.recordRounds(Seq(roundId))
        // a plain read under the round's lock (READ COMMITTED: the latest committed job)
        def jobActive = sql"SELECT 1 FROM job WHERE active_dedupe_key = $distributionKey".map(_ => ()).single().isDefined
        // a change of its files or jurors per file half applied (its failure recorded under the round's lock)
        def halfApplied = services.distribution.RoundJobGate.halfApplied(roundId)
        if (distributing || jobActive) Left(Outcome.Distributing)
        else if (halfApplied.isDefined) Left(Outcome.HalfApplied(services.distribution.RoundJobGate.keyOf(halfApplied.get)))
        else if (frozen > 0) Left(Outcome.Frozen)
        else if (open) Left(Outcome.Open)
        else Right(contestId)
    }

  /** Disqualifies the round's conflict-of-interest files that aren't yet, in one transaction
    * with the round locked first, while the round is not open ([[gate]]).
    *
    * @param by              the admin who asked: `dq_by` and the log line
    * @param distributionKey the dedupe key of the round's distribution jobs ([[gate]])
    * @param only            only these of them (the Disqualified tab's selection), if given:
    *                        a file no longer a conflict is never disqualified
    * @param excludeCoi      also set the round's [[Round.excludeCoi]] (the round form), also
    *                        when the round is open or frozen (refused, but no distribution of
    *                        it is active)
    */
  def disqualify(
      roundId: Long,
      by: User,
      distributionKey: String,
      only: Option[Set[Long]] = None,
      excludeCoi: Boolean = false
  ): Outcome = {
    val outcome = WriteTx.write(implicit session => disqualifyIn(roundId, by, distributionKey, only, excludeCoi))
    outcome match {
      case Outcome.Disqualified(files) => logDisqualified(roundId, by.getId, files)
      case _ =>
    }
    outcome
  }

  /** [[disqualify]] in the caller's transaction (the round form's edit: with its other settings
    * and their change log entry); the caller logs a [[Outcome.Disqualified]] after its commit
    * ([[logDisqualified]]).
    */
  def disqualifyIn(
      roundId: Long,
      by: User,
      distributionKey: String,
      only: Option[Set[Long]] = None,
      excludeCoi: Boolean = false
  )(implicit session: DBSession): Outcome = {
    def setFlag(): Unit =
      if (excludeCoi) sql"UPDATE round SET exclude_coi = TRUE, created_at = created_at WHERE id = $roundId".update(): Unit
    gate(roundId, distributionKey) match {
      // no distribution of it is active: the flag, set under the round's lock, applies to
      // its later ones (review finding 4)
      case Left(refused @ (Outcome.Open | Outcome.Frozen)) =>
        setFlag()
        refused
      case Left(refused) => refused
      case Right(contestId) => Outcome.Disqualified(disqualifyLocked(roundId, contestId, by.getId, only.map(_.toSeq), excludeCoi))
    }
  }

  /** [[disqualify]]'s writes, for a caller that holds the round's lock and has checked what [[gate]]
    * checks or its equivalent (a re-apply of a round held in review: no job, no vote, P3-5; a `round_conflicts` job's
    * window, [[services.distribution.RoundConflictsHandler]]): the flag (`excludeCoi`), the conflicts' votes moved
    * aside, their rows `dq` (code `coi`) with their events. The caller logs and invalidates the counts after its commit
    * ([[logDisqualified]]).
    *
    * @param by   the account that asked: `dq_by` and the events' `created_by`
    * @param only only these files (a job's window, the tab's selection), if given: the conflicts are read among them
    *             alone ([[CoiMembers.roundFiles]]'s `only`), so a window reads and writes its own files only; a file
    *             no longer a conflict, already disqualified or no longer in the round is not disqualified
    * @return the files disqualified: page id, title, the member they match
    */
  def disqualifyLocked(roundId: Long, contestId: Long, by: Long, only: Option[Seq[Long]] = None,
      excludeCoi: Boolean = false)(implicit session: DBSession): Seq[(Long, String, CoiMembers.Member)] = {
    RoundWrites.lock(Seq(roundId)) // held already: recorded for the writes below
    if (excludeCoi) sql"UPDATE round SET exclude_coi = TRUE, created_at = created_at WHERE id = $roundId".update()
    val conflicts = CoiMembers.roundFiles(roundId, CoiMembers.forContest(contestId), only = only)
    val pageIds = conflicts.map(_._1)
    // their statuses before (`in`, or `deleted` with the votes aside already), for the
    // events: read under the round's lock, before the move makes them `deleted`
    val prior = RoundImageJdbc.statuses(roundId, pageIds)
    // the round (above), then the files' votes moved aside (vote, vote_aside,
    // criteria_rate, their rows `deleted` for now), then the rows marked `dq`, then their
    // events: round_image, then round_image_event, last
    ImageJdbc.moveVotesAsideInRound(roundId, pageIds)
    RoundImageJdbc.disqualify(roundId, conflicts.map { case (p, _, m) => p -> m.describe }.toMap, DqCode.Coi,
      Some(by), prior)
    conflicts
  }

  /** After a disqualify's commit: the round's counts invalidated and the action logged, by counts and ids (no file
    * list: the round's history, `round_image_event`, has the files).
    */
  def logDisqualified(roundId: Long, by: Long, files: Seq[(Long, String, CoiMembers.Member)]): Unit =
    if (files.nonEmpty) {
      RoundImageCounts.invalidate(roundId)
      logger.info(s"coi_disqualified roundId=$roundId accountId=$by files=${files.size}")
    }

  /** Requalifies the round's disqualified files among `pageIds` (D8), in one transaction with
    * the round locked first, while the round is not open ([[gate]]): each back to its status
    * before the disqualify, as its latest `round_image_event` (V88) records it, and the action
    * recorded (`requalify`, the reason code, who).
    *
    *  - Was `in`: its votes back with their exact rates and criteria rates, the row `in`. A file
    *    deleted on Commons meanwhile too: a round that is not open keeps a deleted file's votes
    *    until it opens ([[services.imports.DeletedFiles]]), so it is `in` as it was (review
    *    finding 1).
    *  - Was `deleted` (deleted on Commons while the round was open, its votes aside) and still
    *    deleted: `deleted`, its votes left aside (the case of §14's known limitation, fixed by
    *    V88). Restored on Commons meanwhile: `in` with its votes, as a restore would have done.
    *  - Disqualified before V88 (no event): `in` with its votes, as before V88.
    *
    * Residual limitations (plan §15): the events record the status at the disqualify, not what
    * happened to the file while it was disqualified, nor whether the round was open then.
    *  - A: disqualified on a stopped round (`in`), the round opened, the file deleted on Commons
    *    (its votes already aside), the round stopped, then requalified: `in` with its votes,
    *    where a file not disqualified would be `deleted`. The round's next opening moves them
    *    aside.
    *  - B: was `deleted`, restored on Commons while disqualified, deleted again while the round
    *    is stopped, then requalified: `deleted`, its votes aside, where review finding 1's rule
    *    for a file deleted while the round is stopped gives `in` with its votes. A restore on
    *    Commons brings them back.
    * Both keep the invariants; telling them apart needs the round's open/closed history.
    *
    * A requalified file is offered again by a later re-check while its author still matches (no
    * overrides yet, plan §7).
    *
    * @param reason one of [[RequalifyReason.All]]
    */
  def requalify(roundId: Long, pageIds: Seq[Long], reason: String, by: User, distributionKey: String): Outcome = {
    require(RequalifyReason.All.contains(reason), s"unknown requalify reason $reason")
    val outcome = WriteTx.write { implicit session =>
      gate(roundId, distributionKey) match {
        case Left(refused) => refused
        // the gate admits no open round
        case Right(_) => Outcome.Requalified(requalifyLocked(roundId, pageIds, reason, by.getId, openNow = false))
      }
    }
    outcome match {
      case Outcome.Requalified(files) if files.nonEmpty =>
        RoundImageCounts.invalidate(roundId)
        logger.info(s"coi_requalified roundId=$roundId accountId=${by.getId} files=${files.size} reason=$reason")
      case _ =>
    }
    outcome
  }

  /** [[requalify]]'s writes, for a caller that holds the round's lock and has checked what [[gate]] checks or its
    * equivalent (a `round_conflicts` job's window, [[services.distribution.RoundConflictsHandler]]): of `pageIds`, those
    * `dq` now, their files locked, their votes moved back, their rows lifted with their events. The caller logs and
    * invalidates the counts after its commit.
    *
    * @param by      the account that asked: the events' `created_by`
    * @param openNow the round is open now ([[Round.openCond]], read by the caller under the round's lock: active, or
    *                held by a job while open or started since): every file whose image is deleted on Commons now stays
    *                `deleted`, its votes aside, whatever its status before the disqualify (plan of 2026-12-06,
    *                question 7: an open round never gets a deleted file's votes back; the residual cases A and B then
    *                come out as for a file never disqualified). Not open: [[requalify]]'s rule above
    * @return the files requalified
    */
  def requalifyLocked(roundId: Long, pageIds: Seq[Long], reason: String, by: Long, openNow: Boolean)(implicit
      session: DBSession): Seq[Long] = {
    require(RequalifyReason.All.contains(reason), s"unknown requalify reason $reason")
    RoundWrites.lock(Seq(roundId)) // held already: recorded for the writes below
    val requested = pageIds.distinct.sorted
    // under the round's lock, which every writer of its rows holds: read plainly
    val dq =
      if (requested.isEmpty) Nil
      else
        sql"""SELECT page_id FROM round_image WHERE round_id = $roundId AND page_id IN ($requested)
              AND status = ${Status.Dq} ORDER BY page_id""".map(_.long(1)).list()
    // the files next, in page order, before their votes (round → images → vote …): the
    // votes moved back check their image's foreign key, which a restore from Commons
    // holds for update while it locks the files' votes
    ImageJdbc.lockFiles(dq)
    // the files to give back as `deleted`, their votes left aside: on a round open now, every one deleted on Commons
    // now; else those deleted on Commons while the round was open before they were disqualified (their latest event's
    // prior status, V88), and still deleted (read under their lock). Any other, and one disqualified before V88 (no
    // event), comes back `in` with its votes.
    val keepAside = {
      val wasDeleted =
        if (openNow) dq
        else RoundImageEventJdbc.latestDisqualify(roundId, dq).collect { case (pageId, Status.Deleted) => pageId }.toSeq.sorted
      if (wasDeleted.isEmpty) Set.empty[Long]
      else
        sql"SELECT page_id FROM images WHERE page_id IN ($wasDeleted) AND deleted_at IS NOT NULL"
          .map(_.long(1)).list().toSet
    }
    ImageJdbc.moveVotesBackInRound(roundId, dq.filterNot(keepAside))
    // every one of them follows its votes now (`in`; `deleted` with its votes aside; one
    // with none stays in the round, P3-1: `deleted` by the same rule, else `in`), then
    // the events, last
    RoundImageJdbc.requalifyRows(roundId, dq, reason, Some(by), deleted = keepAside)
    dq
  }

  /** A disqualified file on the Disqualified tab: its row, title, and whether its author is a
    * conflict of interest now (the re-check: a match that ended is offered for requalifying).
    */
  final case class DisqualifiedFile(row: DqRow, title: String, matchNow: Option[CoiMembers.Member])

  /** The round's conflicts (Matching files' Disqualified tab; the re-check, plan §7): the files in it that are
    * conflicts of interest now and not disqualified, and the disqualified ones, with whether they still match; its
    * history; each file's status in the round now. Read only; nothing is automatic.
    */
  final case class Review(
      matches: Seq[(Long, String, CoiMembers.Member)],
      disqualified: Seq[DisqualifiedFile],
      history: Seq[HistoryEntry] = Nil,
      statuses: Map[Long, String] = Map.empty
  ) {
    def ended: Seq[DisqualifiedFile] = disqualified.filter(_.matchNow.isEmpty)

    /** The file's status in the round now (`round_image`, read with the tables: [[RoundImageJdbc.Status]]), if it is in
      * the round; None for one no longer in it (a history's file since taken out of the round).
      */
    def statusOf(pageId: Long): Option[String] = statuses.get(pageId)
  }

  /** An event of the round's history (`round_image_event`): the file's title (`#pageId` for an
    * image no longer stored) and the name of who did it, if their account is still there and
    * not deleted (the page shows `#id` otherwise).
    */
  final case class HistoryEntry(event: RoundImageEventJdbc.Event, title: String, byName: Option[String])

  /** Events shown on the Disqualified tab, newest first. */
  val HistoryLimit = 500

  def review(round: Round)(implicit session: DBSession = AutoSession): Review = {
    val members = CoiMembers.forContest(round.contestId)
    val rows = RoundImageJdbc.disqualified(round.getId)
    val events = RoundImageEventJdbc.byRound(round.getId, HistoryLimit)
    val pageIds = (rows.map(_.pageId) ++ events.map(_.pageId)).distinct
    val files =
      if (pageIds.isEmpty) Map.empty[Long, (String, Option[String])]
      else
        pageIds.grouped(RoundImageJdbc.Chunk).flatMap { chunk =>
          sql"SELECT page_id, title, author FROM images WHERE page_id IN ($chunk)"
            .map(rs => rs.long(1) -> (rs.string(2), rs.stringOpt(3))).list()
        }.toMap
    val userIds = events.flatMap(_.by).distinct
    val names =
      if (userIds.isEmpty) Map.empty[Long, String]
      else
        // a soft-deleted account (`deleted_at`) is shown as `#id`
        sql"SELECT id, fullname FROM users WHERE id IN ($userIds) AND deleted_at IS NULL"
          .map(rs => rs.long(1) -> rs.stringOpt(2).getOrElse("")).list().toMap
    def title(pageId: Long) = files.get(pageId).map(_._1).getOrElse(s"#$pageId")
    val matches = CoiMembers.roundFiles(round.getId, members)
    // each file's status in the round now, in one read (chunked), for the tables' links to its large view
    val statuses = RoundImageJdbc.statuses(round.getId, (matches.map(_._1) ++ pageIds).distinct)
    Review(
      matches,
      rows.map { row =>
        val (title, author) = files.getOrElse(row.pageId, (s"#${row.pageId}", None))
        DisqualifiedFile(row, title, CoiMembers.matchOf(members)(author))
      },
      events.map(e => HistoryEntry(e, title(e.pageId), e.by.flatMap(names.get).map(_.trim).filter(_.nonEmpty))),
      statuses
    )
  }
}
