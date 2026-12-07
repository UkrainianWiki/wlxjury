package db.scalikejdbc

import db.scalikejdbc.RoundImageJdbc.{DqCode, DqRow, Status}
import play.api.Logger
import scalikejdbc._

/** Conflicts of interest in a round ([[CoiMembers]]), disqualified and requalified
  * (docs/plans/2026-11-02-round-images-two-step.md, §7 and P1b; D7, D8):
  *
  *  - **Disqualify** ("Leave out conflicts of interest" saved ticked on an existing round, or
  *    Matching files' Disqualified tab; a `round_conflicts` job since docs/plans/2026-12-06-disqualify-open-round.md,
  *    [[services.distribution.RoundConflictsHandler]], a window of files a step): the files' votes move aside (`vote_aside`) with their ids,
  *    so their rates and `criteria_rate` rows are kept, and their `round_image` rows become
  *    `dq` (`dq_code = coi`, the matched account and role as `dq_detail`, who, when). The files
  *    leave the jurors' lists and the round's counts; a restore on Commons leaves their votes
  *    aside; "Distribute new files" never adds them again (its anti-join reads every row).
  *  - **Requalify** (a mistaken match or an ended conflict, an admin's action with a reason
  *    code): each file back to its status before the disqualify (`round_image_event`, V88):
  *    the votes back exactly, the rows `in` again; a file that was `deleted` (deleted on Commons
  *    while the round was open) and still is stays `deleted`, its votes aside. A file deleted on
  *    Commons after it was disqualified is `in`, as any deleted file of a round that is not
  *    open: its votes move aside when the round opens ([[Round.setActiveGuarded]]); on a round open now, every file
  *    deleted on Commons now stays `deleted`. Two rare residual cases are listed at [[requalifyLocked]].
  *
  * Each file disqualified or requalified is recorded in `round_image_event`
  * ([[RoundImageEventJdbc]]) in the action's transaction, after its row: the round's history on
  * Matching files' Disqualified tab.
  *
  * Both are structural writes (W2): the round is locked for update first, in the caller's transaction: a
  * `round_conflicts` job's window, which holds the round frozen (no juror's vote passes its gate meanwhile), or the
  * re-apply of a round held in review (no votes). Who may ask, and when, is [[services.distribution.RoundConflictsService]]'s
  * (the refusals) and the job's.
  *
  * Each action is a log line on the `coi` logger, written at INFO (`conf/logback.xml` and
  * production's `conf/logback-production.xml`), with ids, codes and counts only (the round's history,
  * `round_image_event`, has the files and their titles), and each disqualify's files with the member each matched, as
  * page id, account id and role code (`coi_matched`, [[matchedLine]]), in lines of at most `RoundImageJdbc.Chunk` files.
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

  /** A disqualify's writes, for a caller that holds the round's lock and has checked the refusals
    * ([[services.distribution.RoundConflictsHandler.refusal]]) or their equivalent (a re-apply of a round held in review:
    * no job, no vote, P3-5; a `round_conflicts` job's window, [[services.distribution.RoundConflictsHandler]]): the flag (`excludeCoi`), the conflicts' votes moved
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

  /** After a disqualify's commit: the round's counts invalidated and the action logged, by counts and ids: a line of
    * the count (`coi_disqualified`), then the files with the member each matched ([[matchedLine]]: page ids, account
    * ids and role codes, never a name or a title), in lines of at most `RoundImageJdbc.Chunk` files.
    */
  def logDisqualified(roundId: Long, by: Long, files: Seq[(Long, String, CoiMembers.Member)]): Unit =
    if (files.nonEmpty) {
      RoundImageCounts.invalidate(roundId)
      logger.info(s"coi_disqualified roundId=$roundId accountId=$by files=${files.size}")
      // who each file matched, in lines of at most a chunk of files, as a job's windows are (a round in review may have
      // thousands of conflicts)
      files.grouped(RoundImageJdbc.Chunk).foreach(chunk => logger.info(matchedLine(roundId, None, chunk)))
    }

  /** Who each disqualified file matched, as a log line (`coi_matched roundId= jobId= files=pageId:userId:role,…`): ids
    * and role codes only, never a name or a title. The record of it: `round_image_event` holds no member, and the row's
    * `dq_detail` goes with a requalify. Bounded by its callers: a job's window and the re-apply's lines are at most
    * `RoundImageJdbc.Chunk` files each.
    */
  def matchedLine(roundId: Long, jobId: Option[Long], files: Seq[(Long, String, CoiMembers.Member)]): String =
    s"coi_matched roundId=$roundId jobId=${jobId.fold("-")(_.toString)} files=" +
      files.map { case (pageId, _, m) => s"$pageId:${m.userId}:${m.role}" }.mkString(",")

  /** A requalify's writes (D8), for a caller that holds the round's lock and has checked the refusals (a
    * `round_conflicts` job's window, [[services.distribution.RoundConflictsHandler]]): of `pageIds`, those `dq` now,
    * their files locked, their votes moved back, their rows lifted with their events, each file back to its status
    * before the disqualify, as its latest `round_image_event` (V88) records it. The caller logs and invalidates the
    * counts after its commit. A round not open (`openNow` false):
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
    *
    * @param by      the account that asked: the events' `created_by`
    * @param openNow the round is open now ([[Round.openCond]], read by the caller under the round's lock: active, or
    *                held by a job while open or started since): every file whose image is deleted on Commons now stays
    *                `deleted`, its votes aside, whatever its status before the disqualify (plan of 2026-12-06,
    *                question 7: an open round never gets a deleted file's votes back; the residual cases A and B then
    *                come out as for a file never disqualified). Not open: the rule above
    * @return the files requalified
    */
  def requalifyLocked(roundId: Long, pageIds: Seq[Long], reason: String, by: Long, openNow: Boolean)(implicit
      session: DBSession): Seq[Long] =
    requalifyDecided(roundId, pageIds, reason, by, openNow).files

  /** What [[requalifyLocked]] did: the files it requalified, and which of them it gave back `deleted` (their votes left
    * aside); the others are `in` (the `round_conflicts` job's window compares each file's status with this, refix V3).
    */
  final case class Requalified(files: Seq[Long], deleted: Set[Long]) {

    /** The status `requalifyLocked` gave the file. */
    def statusOf(pageId: Long): String = if (deleted(pageId)) Status.Deleted else Status.In
  }

  /** [[requalifyLocked]], with which of its files came back `deleted`. */
  def requalifyDecided(roundId: Long, pageIds: Seq[Long], reason: String, by: Long, openNow: Boolean)(implicit
      session: DBSession): Requalified = {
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
    Requalified(dq, keepAside)
  }

  /** A disqualified file on the Disqualified tab: its row, title, and whether its author is a
    * conflict of interest now (the re-check: a match that ended is offered for requalifying).
    */
  final case class DisqualifiedFile(row: DqRow, title: String, matchNow: Option[CoiMembers.Member])

  /** The round's conflicts (Matching files' Disqualified tab; the re-check, plan §7), a page of each table at a time
    * (docs/plans/2026-12-06-disqualify-open-round.md, part 2): the people whose files are conflicts of interest now and
    * not disqualified, with how many each ([[CoiMembers.roundPeople]], every page's), a page of those files
    * ([[CoiMembers.roundFilesPage]]), a page of the disqualified files with whether they still match, how many are
    * disqualified in all and how many of those disqualified as conflicts no longer match ([[endedCount]]); its history;
    * each shown file's status in the round now. Read only; nothing is automatic.
    *
    * @param coiPage           the page of the conflicts shown, from 1, within their pages
    * @param dqPage            the page of the disqualified files shown, from 1, within their pages
    * @param disqualifiedTotal the round's disqualified files, every page's
    * @param ended             of them, those disqualified as conflicts of interest whose author no longer matches anyone
    *                          (counted only where asked: [[review]]'s `withEnded`)
    */
  final case class Review(
      matches: Seq[(Long, String, CoiMembers.Member)],
      disqualified: Seq[DisqualifiedFile],
      history: Seq[HistoryEntry] = Nil,
      statuses: Map[Long, String] = Map.empty,
      people: Seq[CoiMembers.RoundPerson] = Nil,
      coiPage: Int = 1,
      dqPage: Int = 1,
      disqualifiedTotal: Int = 0,
      ended: Int = 0
  ) {

    /** The round's conflicts of interest, every page's: the sum of the people's files. */
    def matchesTotal: Int = people.map(_.files).sum

    /** The file's status in the round now (`round_image`, read with the tables: [[RoundImageJdbc.Status]]), if it is in
      * the round; None for one no longer in it (a history's file since taken out of the round).
      */
    def statusOf(pageId: Long): Option[String] = statuses.get(pageId)
  }

  /** The page `page` asks for, within the pages of `total` items ([[PageSize]] a page): one past the last is the last,
    * anything below 1 the first.
    */
  def pageWithin(page: Int, total: Int): Int = math.min(math.max(page, 1), math.max(1, (total + PageSize - 1) / PageSize))

  /** How many of the round's files disqualified as conflicts of interest (`dq_code = coi`) no longer match anyone of
    * `members` ([[CoiMembers.matchOf]]: their author is no one's account now): those "Requalify the files whose conflict
    * has ended" takes. One grouped read of the round's disqualified rows by their exact author.
    */
  def endedCount(roundId: Long, members: Map[String, CoiMembers.Member])(implicit session: DBSession): Int =
    sql"""SELECT MIN(i.author), COUNT(*) FROM round_image rd STRAIGHT_JOIN images i ON i.page_id = rd.page_id
          WHERE rd.round_id = $roundId AND rd.status = ${Status.Dq} AND rd.dq_code = ${DqCode.Coi}
          GROUP BY BINARY i.author"""
      .map(rs => rs.stringOpt(1) -> rs.int(2)).list()
      .collect { case (author, n) if CoiMembers.matchOf(members)(author).isEmpty => n }.sum

  /** The files [[endedCount]] counts, in page order: for a requalify of them, under the round's lock. */
  def endedFiles(roundId: Long, members: Map[String, CoiMembers.Member])(implicit session: DBSession): Seq[Long] =
    sql"""SELECT rd.page_id, i.author FROM round_image rd STRAIGHT_JOIN images i ON i.page_id = rd.page_id
          WHERE rd.round_id = $roundId AND rd.status = ${Status.Dq} AND rd.dq_code = ${DqCode.Coi}
          ORDER BY rd.page_id"""
      .map(rs => rs.long(1) -> rs.stringOpt(2)).list()
      .collect { case (pageId, author) if CoiMembers.matchOf(members)(author).isEmpty => pageId }

  /** An event of the round's history (`round_image_event`): the file's title (`#pageId` for an
    * image no longer stored) and the name of who did it, if their account is still there and
    * not deleted (the page shows `#id` otherwise).
    */
  final case class HistoryEntry(event: RoundImageEventJdbc.Event, title: String, byName: Option[String])

  /** Events shown on the Disqualified tab, newest first. */
  val HistoryLimit = 500

  /** Files a page of each of the Disqualified tab's two tables (its conflicts, its disqualified files), and the most
    * files a requalify posts: a page's (docs/plans/2026-12-06-disqualify-open-round.md, part 2).
    */
  val PageSize = 100

  /** The Disqualified tab's tables ([[Review]]): the people with their counts in one grouped read, a page of their
    * files, a page of the disqualified files, how many of those ended, the history (the latest [[HistoryLimit]]) with
    * the files' titles and who did it, and the statuses of the history's files; never every conflict or every
    * disqualified file of the round.
    *
    * @param dqTotal   the round's disqualified files, if the caller read them already (the page's status counts)
    * @param withEnded whether to count the files whose conflict has ended ([[endedCount]]): for a viewer offered their
    *                  button only (Requalify offered); 0 otherwise
    */
  def review(round: Round, coiPage: Int = 1, dqPage: Int = 1, dqTotal: Option[Int] = None, withEnded: Boolean = true)(
      implicit session: DBSession = AutoSession): Review = {
    val roundId = round.getId
    val members = CoiMembers.forContest(round.contestId)
    val people  = CoiMembers.roundPeople(roundId, members)
    val coiAt   = pageWithin(coiPage, people.map(_.files).sum)
    val matches =
      if (people.isEmpty) Nil else CoiMembers.roundFilesPage(roundId, members, (coiAt - 1) * PageSize, PageSize)
    val dqCount = dqTotal.getOrElse(RoundImageJdbc.statusCounts(roundId).getOrElse(Status.Dq, 0))
    val dqAt    = pageWithin(dqPage, dqCount)
    val rows    = if (dqCount == 0) Nil else RoundImageJdbc.disqualifiedPage(roundId, (dqAt - 1) * PageSize, PageSize)
    val ended   = if (dqCount == 0 || !withEnded) 0 else endedCount(roundId, members)
    val events  = RoundImageEventJdbc.byRound(roundId, HistoryLimit)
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
    // each shown file's status in the round now, for the tables' links to its large view: the pages' from their own
    // reads, the history's other files in one read (chunked)
    val known    = matches.map { case (p, _, _, st) => p -> st }.toMap ++ rows.map(_.pageId -> Status.Dq)
    val statuses = known ++ RoundImageJdbc.statuses(roundId, events.map(_.pageId).distinct.filterNot(known.contains))
    Review(
      matches.map { case (p, t, m, _) => (p, t, m) },
      rows.map { row =>
        val (title, author) = files.getOrElse(row.pageId, (s"#${row.pageId}", None))
        DisqualifiedFile(row, title, CoiMembers.matchOf(members)(author))
      },
      events.map(e => HistoryEntry(e, title(e.pageId), e.by.flatMap(names.get).map(_.trim).filter(_.nonEmpty))),
      statuses,
      people,
      coiAt,
      dqAt,
      dqCount,
      ended
    )
  }
}
