package services.distribution

import db.scalikejdbc._
import play.api.libs.json._
import scalikejdbc._
import services.jobs.{JobError, JobJdbc}

/** The resume cursor of a `round_rebalance` job that changes the round's jurors per file (`params.action =
  * "quorum"`, docs/plans/2026-11-30-round-quorum.md §2).
  *
  * @param phase        "stop" (lock, check, pause the round, save the new N: the commit), "trim" (files with more
  *                     vote rows than N: their unrated rows removed, keyset windows), "fill" (files with fewer:
  *                     their missing jurors given), "verify" (the rescan, then the round released)
  * @param cursor       "trim" and "fill": the last page id a committed window read
  * @param frozen       the round, while this job holds it paused ([[Round.freeze]])
  * @param committed    "stop" saved the new N: from then on no Cancel, and a Retry resumes at the cursor
  * @param checks       "verify"'s invariant baseline ([[VerifyChecks]]), read by the first "stop"
  * @param ratedBefore  the round's rated rows (vote and vote_aside; rated: [[RoundReassign.unrated]] false) when
  *                     the first "stop" counted: "verify" expects at least as many. A Retry after the commit moves it
  *                     by what the jurors changed while the failure had the round released (`ratedAtEnd`)
  * @param ratedAtEnd   the round's rated rows when a failure after the commit released the round: a Retry's
  *                     `ratedBefore` moves by the change since (a juror clearing a rating), then it is cleared
  * @param added        vote rows the job gave (fill)
  * @param removed      unrated vote rows the job removed (trim)
  * @param above        files left with more rows than N, every row above N rated (counted by the last trim pass, then
  *                     by "verify" as it ends)
  * @param short        files left with fewer rows than N (counted by the last fill pass, then by "verify" as it ends)
  * @param shortReasons `short` by reason ([[RoundQuorum.Reason]])
  * @param rescanned    "verify" sent the job back for one more pass
  * @param verifyFailed "verify" failed: a Retry runs the passes again from the start
  * @param abandonedBy  root's account, when root abandoned the job after a failure past its commit
  *                     ([[RoundMembershipService.abandon]])
  * @param retriesAfterCommit the Retries of the job after its commit: a crash is a last resort for Abandon only once
  *                     a Retry has crashed too ([[RoundRebalanceHandler.quorumLastResort]])
  */
final case class QuorumState(
    phase: String = RoundRebalanceHandler.Phase.Stop,
    cursor: Long = 0L,
    frozen: Seq[Long] = Nil,
    committed: Boolean = false,
    checks: VerifyChecks = VerifyChecks(),
    ratedBefore: Option[Long] = None,
    ratedAtEnd: Option[Long] = None,
    added: Long = 0L,
    removed: Long = 0L,
    above: Long = 0L,
    short: Long = 0L,
    shortReasons: Map[String, Long] = Map.empty,
    rescanned: Boolean = false,
    verifyFailed: Boolean = false,
    abandonedBy: Option[Long] = None,
    retriesAfterCommit: Int = 0
) {
  def shortBy(reason: String): Long = shortReasons.getOrElse(reason, 0L)
}

object QuorumState {
  implicit val format: OFormat[QuorumState] = Json.using[Json.WithDefaultValues].format[QuorumState]
}

/** Changing a running or a stopped round's jurors per file (N, `round.distribution`; R5 PR 1,
  * docs/plans/2026-11-30-round-quorum.md): the preview's figures ([[preview]]: one aggregate query, [[plan]] a pure
  * function of it), the per-file rule the job applies ([[perFile]]), who may take a file ([[eligibleJurors]], never
  * its author: D2), and the refusals the page, the POST and the job's "stop" share ([[refusal]]).
  *
  * N = 0 means "every file to every eligible juror". Rated rows never go (Q1: a departing juror's cast votes are
  * kept): a file with more rated rows than N keeps them all and counts as above N.
  */
object RoundQuorum {

  /** Why a file can't reach N. */
  object Reason {

    /** Every eligible juror without a row of it is its author (D2). */
    val Author = "author"

    /** Too few eligible jurors without a row of it in `vote` or `vote_aside`. */
    val Jurors = "jurors"
    val All: Seq[String] = Seq(Jurors, Author)
  }

  // ── refusals: the page's, the POST's and the job's "stop" (JobError.RefusalKeys: shown as stored) ───────────
  /** Finalized or cancelled (or not distributed): N doesn't change. */
  val NotEditableKey = "round.quorum.refused.not.editable"

  /** Held in review: its jurors form sets N. */
  val InReviewKey = "round.quorum.refused.review"

  /** The new N is the round's N. */
  val SameKey = "round.quorum.refused.same"

  /** More jurors per file than eligible jurors, none of the round's paused jurors able to take files once resumed
    * ([[resumableJurors]]): add a juror first.
    */
  val TooManyKey = "round.quorum.refused.too.many"

  /** [[TooManyKey]] where a paused juror could take files once resumed: resume one, or add a juror. */
  val TooManyPausedKey = "round.quorum.refused.too.many.paused"

  /** No juror of the round can take files ([[eligibleJurors]]), whatever the number: the page offers none and says
    * this instead (flow.RoundActions, `takers`); a paused juror could take files once resumed ([[resumableJurors]]).
    */
  val NoneActivePausedKey = "round.quorum.refused.none.active.paused"

  /** [[NoneActivePausedKey]] with no paused juror who could take files once resumed: add a juror. */
  val NoneActiveAddKey = "round.quorum.refused.none.active.add"

  /** The round's N changed since the page showed it. */
  val ChangedKey = "round.quorum.refused.changed"

  /** The outcome the admin confirmed changed between the POST and the job's "stop" (votes cast meanwhile): nothing
    * saved, the figures shown again first.
    */
  val OutcomeChangedKey = "round.quorum.refused.outcome"

  /** A job of the round runs. */
  val BusyKey = "round.quorum.refused.busy"

  /** A negative or missing N. */
  val InvalidKey = "round.quorum.refused.invalid"

  /** Its latest quorum change failed after saving the new N: retried first ([[RoundJobGate]]). */
  val HalfAppliedKey = "round.quorum.half.applied"

  /** Cancel refused: the new N is saved; the job can only finish. */
  val CommittedKey = "round.quorum.cancel.committed"

  /** Retry refused: the round is no longer editable, or its N is no longer the job's. */
  val RetryChangedKey = "round.quorum.retry.changed"

  /** The figures the page showed changed before the POST: the page again. */
  val StaleKey = "round.quorum.stale"
  // root's Abandon ([[RoundMembershipService.abandon]])
  val AbandonRetryKey = "round.quorum.abandon.retry.possible"
  val AbandonedKey = "round.quorum.abandoned"
  // the job's own failures
  val VerifyKey = "job.error.quorum.verify"
  val RatedKey = "job.error.quorum.rated"

  val RefusalKeys: Set[String] = Set(NotEditableKey, InReviewKey, SameKey, TooManyKey, TooManyPausedKey,
    NoneActivePausedKey, NoneActiveAddKey, ChangedKey, HalfAppliedKey,
    OutcomeChangedKey)

  // ── who may take a file ────────────────────────────────────────────────────

  /** The round's jurors who get new tasks: active in the round (`round_user.active`), an active jury membership of
    * the contest ([[RoundRebalanceHandler.eligibleJuror]]'s rule), the account not deleted nor in an account join
    * (J-2). By id. Plain reads.
    */
  def eligibleJurors(round: Round)(implicit session: DBSession = AutoSession): Seq[User] =
    takersAmong(round,
      sql"SELECT user_id FROM round_user WHERE round_id = ${round.getId} AND active = TRUE"
        .map(_.long(1)).list())

  /** The round's paused jurors (`round_user.active` false or unset, as [[RoundRebalanceService.juryOf]] reads it) who
    * would take files once resumed: [[eligibleJurors]]' other rules. By id. Plain reads.
    */
  def resumableJurors(round: Round)(implicit session: DBSession = AutoSession): Seq[User] =
    takersAmong(round,
      sql"SELECT user_id FROM round_user WHERE round_id = ${round.getId} AND COALESCE(active, FALSE) = FALSE"
        .map(_.long(1)).list())

  /** Of the accounts `ids`, those who can take the round's files: an active jury membership of the contest
    * ([[RoundRebalanceHandler.eligibleJuror]]'s rule), the account not deleted nor in an account join (J-2). By id.
    */
  private def takersAmong(round: Round, ids: Seq[Long])(implicit session: DBSession): Seq[User] =
    if (ids.isEmpty) Nil
    else {
      val members = User.contestMembers(round.contestId, roles = Some(Seq(User.JURY_ROLE)), ids = Some(ids))
        .filter(_.deletedAt.isEmpty)
      val joining = AccountJoinJdbc.joining(members.map(_.getId))
      members.filterNot(m => joining.contains(m.getId)).sortBy(_.getId)
    }

  /** The jurors by normalized wiki account (as [[CoiMembers]] keys a contest's people), every juror of each: a
    * file's author gets no task of it (D2), under any of their juror accounts (one person with several juror accounts
    * is normal, and `users.wiki_account` isn't unique). A juror without a wiki account authors nothing.
    */
  def authors(jurors: Seq[User]): Map[String, Set[Long]] =
    jurors.flatMap { j =>
      j.wikiAccount.map(a => CoiMembers.normalize(a)).filter(_.nonEmpty).map(_ -> j.getId)
    }.groupMap(_._1)(_._2).view.mapValues(_.toSet).toMap

  /** The jurors who authored the file (its stored author, normalized by the import, as [[CoiMembers.matchOf]] reads
    * it): none if no juror's account.
    */
  def authorOf(authors: Map[String, Set[Long]])(author: Option[String]): Set[Long] =
    author.flatMap(authors.get).getOrElse(Set.empty)

  /** The jurors as [[CoiMembers]] people (one per account), for [[CoiMembers.roundFiles]]. */
  private def members(authors: Map[String, Set[Long]]): Map[String, CoiMembers.Member] =
    authors.map { case (account, ids) => account -> CoiMembers.Member(ids.min, account, User.JURY_ROLE) }

  // ── the preview ────────────────────────────────────────────────────────────

  /** One file as the plan reads it.
    *
    * @param rows         its vote rows
    * @param rated        of them, rated (`rate <> 0`: stars, yes, no, ✗): the Rated rule's denominator
    * @param positive     of them, `rate > 0`: the file's sum of grades is above 0
    * @param partly       of them, a criteria vote with a criterion rated but not all (`rate = 0`): kept, a row under
    *                     Assigned, not rated under Rated
    * @param openDeparted of the unrated rows, those of jurors not eligible ([[eligibleJurors]]: stopped, no active
    *                     jury membership): removed first, counted toward coverage
    * @param held         eligible jurors with a row of it in `vote` or `vote_aside`
    * @param blocked      eligible jurors without a row of it who are its author (D2: takers fewer by as many)
    * @param aside        of `held`, those whose row of it is only in `vote_aside` (a file restored with a juror's row
    *                     still set aside, [[asideHeld]]): no row in `vote`, and no new one either
    */
  final case class FileFacts(rows: Int, rated: Int, positive: Int, partly: Int, openDeparted: Int, held: Int,
      blocked: Int, aside: Int = 0) {

    /** Rows a trim may remove: neither rated nor partly rated. */
    def open: Int = rows - rated - partly

    /** Rows a trim never removes. */
    def kept: Int = rated + partly
  }

  /** What the change does to one file: rows removed (of them, `removedDeparted` departed jurors'), rows added, and
    * whether it ends above N or short of it (with the reason).
    */
  final case class FilePlan(removed: Int = 0, removedDeparted: Int = 0, added: Int = 0, above: Boolean = false,
      short: Option[String] = None) {
    def after(f: FileFacts): Int = f.rows - removed + added
  }

  /** The per-file rule the job applies: to N > 0, a file above N loses up to `rows − N` unrated rows (departed
    * jurors' first; rated and partly rated ones never), one below N gets up to `N − rows` eligible jurors without a
    * row of it, never its author; to N = 0, each eligible juror without a row of it (not its author) gets it, and
    * nothing is removed. A short file's reason is "author" only if its author's accounts would have been enough.
    */
  def perFile(f: FileFacts, to: Int, eligible: Int): FilePlan = {
    val free = math.max(0, eligible - f.held - f.blocked)
    if (to <= 0) FilePlan(added = free)
    else if (f.rows > to) {
      val removed = math.min(f.rows - to, math.max(0, f.open))
      FilePlan(removed = removed, removedDeparted = math.min(removed, f.openDeparted), above = f.rows - removed > to)
    } else if (f.rows < to) {
      val need = to - f.rows
      val added = math.min(need, free)
      val short =
        Option.when(added < need)(if (f.blocked > 0 && free + f.blocked >= need) Reason.Author else Reason.Jurors)
      FilePlan(added = added, short = short)
    } else FilePlan()
  }

  /** A group of files with the same facts, and how many. */
  final case class Bucket(facts: FileFacts, files: Long)

  /** The preview's figures ([[plan]]).
    *
    * @param before       files by vote rows now
    * @param after        files by vote rows afterwards
    * @param added        tasks given
    * @param removed      tasks removed (of them, `removedDeparted` stopped jurors')
    * @param above        files left above N, by their kept (rated and partly rated) rows
    * @param short        files left short of N, by reason
    * @param openDeparted stopped jurors' open tasks: they stay (and count toward coverage) unless a trim removes them
    * @param trimmedScored trimmed files with a grade above 0: their Assigned average rises
    * @param filledScored  filled files with a grade above 0: their Assigned average falls until the new jurors rate
    * @param partlyKept   files with a partly rated criteria vote (kept)
    * @param heldAside    files an eligible juror holds only in `vote_aside` ([[FileFacts.aside]]): to every juror (0),
    *                     these don't go to that juror, so the summary says so (review of #295)
    */
  final case class Plan(from: Int, to: Int, eligible: Int, files: Long, before: Map[Int, Long], after: Map[Int, Long],
      added: Long, removed: Long, removedDeparted: Long, above: Map[Int, Long], short: Map[String, Long],
      openDeparted: Long, trimmedScored: Long, filledScored: Long, partlyKept: Long, heldAside: Long = 0L) {
    def aboveFiles: Long = above.values.sum
    def shortFiles: Long = short.values.sum
    def shortBy(reason: String): Long = short.getOrElse(reason, 0L)

    /** Files whose number of jurors differs from the others' (Sum and yes/no rounds: uneven coverage): to N > 0, those
      * left above or short of N; to every juror (0), whose files have no target, those outside the most common number
      * of jurors afterwards (a file its author couldn't take ends with one fewer; review of #261), 0 when all match.
      */
    def uneven: Long =
      if (to > 0) aboveFiles + shortFiles
      else if (after.isEmpty) 0L
      else files - after.values.max
    def changes: Boolean = added + removed > 0

    /** Files with exactly N jurors afterwards (none to every juror, 0, where files have no target). */
    def atTarget: Long = if (to > 0) after.getOrElse(to, 0L) else 0L

    /** The fewest and the most jurors of the files left above N. A file above N keeps only its rated and partly rated
      * rows (each of its unrated rows goes), so these are its jurors afterwards too: the preview's "after" column
      * above N shows the same files, and the summary names this range instead of a second table.
      */
    def aboveRange: Option[(Int, Int)] = Option.when(above.nonEmpty)((above.keys.min, above.keys.max))

    /** What the admin confirms: the tasks added and removed, the files above N, the files short by reason. The POST
      * carries it back and is refused (the page again) only if the plan as it is now differs: a vote that changes none
      * of these passes.
      */
    def outcome: String =
      Seq(added, removed, aboveFiles, shortBy(Reason.Jurors), shortBy(Reason.Author)).mkString(":")
  }

  /** The figures from the buckets: a pure function. */
  def plan(buckets: Seq[Bucket], from: Int, to: Int, eligible: Int): Plan = {
    def add[K](m: Map[K, Long], k: K, n: Long) = if (n == 0) m else m.updated(k, m.getOrElse(k, 0L) + n)
    buckets.foldLeft(Plan(from, to, eligible, 0L, Map.empty, Map.empty, 0L, 0L, 0L, Map.empty, Map.empty, 0L, 0L, 0L, 0L)) {
      case (p, Bucket(f, n)) =>
        val fp = perFile(f, to, eligible)
        p.copy(
          files = p.files + n,
          before = add(p.before, f.rows, n),
          after = add(p.after, fp.after(f), n),
          added = p.added + fp.added * n,
          removed = p.removed + fp.removed * n,
          removedDeparted = p.removedDeparted + fp.removedDeparted * n,
          above = if (fp.above) add(p.above, f.kept, n) else p.above,
          short = fp.short.fold(p.short)(r => add(p.short, r, n)),
          openDeparted = p.openDeparted + f.openDeparted.toLong * n,
          trimmedScored = p.trimmedScored + (if (fp.removed > 0 && f.positive > 0) n else 0L),
          filledScored = p.filledScored + (if (fp.added > 0 && f.positive > 0) n else 0L),
          partlyKept = p.partlyKept + (if (f.partly > 0) n else 0L),
          heldAside = p.heldAside + (if (f.aside > 0) n else 0L))
    }
  }

  /** A trim window from `files` (page id, vote rows now, by page id): the longest prefix whose rows sum to at most
    * `budget`, one file at least so that the cursor moves (a window locks every row of its files; review of #261).
    */
  def trimWindow(files: Seq[(Long, Int)], budget: Int): Seq[Long] = {
    val within = files.scanLeft(0L)(_ + _._2).tail.count(_ <= budget)
    files.take(math.max(1, within)).map(_._1)
  }

  /** `ri`, a round file the change acts on: `in`, not deleted on Commons. */
  def actedOn(roundId: Long): SQLSyntax =
    sqls"""ri.round_id = $roundId AND ri.status = ${RoundImageJdbc.Status.In}
           AND NOT EXISTS (SELECT 1 FROM images i WHERE i.page_id = ri.page_id AND i.deleted_at IS NOT NULL)"""

  /** Per round file whose author is an eligible juror, how many of the author's juror accounts have no row of it
    * (D2: takers fewer by as many). Few files: [[CoiMembers.roundFiles]] of the jurors' accounts.
    */
  def blockedCounts(roundId: Long, eligible: Seq[User])(implicit session: DBSession): Map[Long, Int] = {
    val byAccount = authors(eligible)
    val authored = CoiMembers.roundFiles(roundId, members(byAccount), Seq(RoundImageJdbc.Status.In))
      .map { case (page, _, member) => page -> byAccount.getOrElse(CoiMembers.normalize(member.account), Set.empty) }
    if (authored.isEmpty) Map.empty
    else {
      val holders = RoundReassign.holders(roundId, authored.map(_._1), authored.flatMap(_._2).distinct)
      authored.map { case (page, ids) => page -> ids.count(j => !holders.getOrElse(page, Set.empty).contains(j)) }
        .filter(_._2 > 0).toMap
    }
  }

  /** Per acted-on round file ([[actedOn]]) with eligible jurors' rows only in `vote_aside` (a file restored with a
    * juror's row still set aside: rare), how many such jurors. Files the change doesn't act on (disqualified, deleted)
    * are left out: their aside rows are many in a large round, and the buckets read only acted-on files.
    */
  private[distribution] def asideHeld(roundId: Long, ids: Seq[Long])(implicit session: DBSession): Map[Long, Int] =
    if (ids.isEmpty) Map.empty
    else
      sql"""SELECT a.page_id, COUNT(DISTINCT a.jury_id) FROM vote_aside a
            JOIN round_image ri ON ri.round_id = a.round_id AND ri.page_id = a.page_id
            WHERE a.round_id = $roundId AND a.jury_id IN ($ids) AND ${actedOn(roundId)}
              AND NOT EXISTS (SELECT 1 FROM vote v WHERE v.round_id = $roundId AND v.page_id = a.page_id
                              AND v.jury_id = a.jury_id)
            GROUP BY a.page_id""".map(rs => rs.long(1) -> rs.int(2)).list().toMap

  /** `ri.page_id`'s value in `values` (pages by value), 0 for any other: a CASE over a few short lists. */
  private def caseOf(values: Map[Long, Int]): SQLSyntax =
    if (values.isEmpty) sqls"0"
    else {
      val whens = values.toSeq.groupMap(_._2)(_._1).toSeq.sortBy(_._1).map { case (n, pages) =>
        sqls"WHEN ri.page_id IN (${pages.sorted}) THEN $n"
      }
      sqls"CASE ${sqls.join(whens, sqls" ")} ELSE 0 END"
    }

  /** The round's acted-on files ([[actedOn]]) grouped by their [[FileFacts]]: one aggregate query over the files and
    * their vote rows, a few dozen buckets for a round of any size. The eligible jurors holding a row are counted from
    * the joined rows, those holding one only aside and the blocked authors from two small lookups.
    */
  def buckets(roundId: Long, eligible: Seq[User])(implicit session: DBSession): Seq[Bucket] = {
    val ids = eligible.map(_.getId)
    val blocked = caseOf(blockedCounts(roundId, eligible))
    val aside = caseOf(asideHeld(roundId, ids))
    val departed = if (ids.isEmpty) sqls"TRUE" else sqls"v.jury_id NOT IN ($ids)"
    val heldVote = if (ids.isEmpty) sqls"0" else sqls"COUNT(DISTINCT IF(v.jury_id IN ($ids), v.jury_id, NULL))"
    val criterion = sqls"EXISTS (SELECT 1 FROM criteria_rate cr WHERE cr.vote_id = v.id AND cr.rate > 0)"
    sql"""SELECT t.n, t.rated, t.positive, t.partly, t.departed, t.held, t.blocked, t.aside, COUNT(*) FROM (
            SELECT ri.page_id, COUNT(v.id) n,
                   COALESCE(SUM(v.rate <> 0), 0) rated,
                   COALESCE(SUM(v.rate > 0), 0) positive,
                   COALESCE(SUM(v.rate = 0 AND $criterion), 0) partly,
                   COALESCE(SUM(v.rate = 0 AND NOT $criterion AND $departed), 0) departed,
                   $heldVote + $aside held, $blocked blocked, $aside aside
            FROM round_image ri LEFT JOIN vote v ON v.round_id = $roundId AND v.page_id = ri.page_id
            WHERE ${actedOn(roundId)}
            GROUP BY ri.page_id) t
          GROUP BY t.n, t.rated, t.positive, t.partly, t.departed, t.held, t.blocked, t.aside"""
      .map(rs =>
        Bucket(
          FileFacts(rs.int(1), rs.int(2), rs.int(3), rs.int(4), rs.int(5), rs.int(6), rs.int(7),
            rs.int(8)),
          rs.long(9)))
      .list()
  }

  /** The round's rated rows, in vote and vote_aside ([[RoundReassign.unrated]] false): "verify" expects no fewer. */
  def ratedRows(roundId: Long)(implicit session: DBSession): Long =
    Seq(sqls"vote", sqls"vote_aside").map { table =>
      sql"SELECT COUNT(*) FROM $table v WHERE v.round_id = $roundId AND NOT (${RoundReassign.unrated(sqls"v")})"
        .map(_.long(1)).single().getOrElse(0L)
    }.sum

  /** Files with rows set aside (deleted on Commons or disqualified): the change leaves them as they are. */
  def asideFiles(roundId: Long)(implicit session: DBSession): Long =
    sql"SELECT COUNT(DISTINCT page_id) FROM vote_aside WHERE round_id = $roundId".map(_.long(1)).single().getOrElse(0L)

  /** Why changing the round's N to `to` is refused now, if it is: the round's own refusals
    * ([[RoundRebalanceHandler.roundRefusal]]: frozen by another job, being set up, retired, legacy); not editable
    * (finalized or cancelled); held in review (its jurors form sets N); no eligible juror, whatever `to` ([[noneActive]]);
    * `to` the round's N; more than the eligible jurors (resuming a paused juror named where one could take files).
    * Checked by the page, by the POST and by the job's "stop", each under the round's lock but the page.
    */
  def refusal(round: Round, run: RoundRebalanceHandler.RoundRun, frozenByUs: Boolean, to: Int, eligible: Int)(implicit
      session: DBSession): Option[JobError] = {
    val n = round.number.toString
    lazy val resumable = resumableJurors(round).nonEmpty
    RoundRebalanceHandler.roundRefusal(round, run, frozenByUs)
      .orElse(Option.when(!RoundMembershipHandler.editable(round))(JobError(NotEditableKey, Seq(n))))
      .orElse(Option.when(round.inReview)(JobError(InReviewKey, Seq(n))))
      .orElse(Option.when(to < 0)(JobError(InvalidKey)))
      .orElse(noneActive(round, eligible, resumable))
      .orElse(Option.when(to == round.distribution)(JobError(SameKey, Seq(n, to.toString))))
      .orElse(Option.when(to > eligible)(
        JobError(if (resumable) TooManyPausedKey else TooManyKey, Seq(n, to.toString, eligible.toString))))
  }

  /** No juror can take files (`eligible` none): refused whatever the number, in the words of what would change that
    * (`resumable`: a paused juror who could take files once resumed, [[resumableJurors]]).
    */
  def noneActive(round: Round, eligible: Int, resumable: => Boolean): Option[JobError] =
    Option.when(eligible == 0)(
      JobError(if (resumable) NoneActivePausedKey else NoneActiveAddKey, Seq(round.number.toString)))

  /** What the page shows: the plan (None when refused before any figure), the refusal, and what the POST carries
    * back (`signature`, and the plan's [[Plan.outcome]]).
    *
    * @param jurors the round's jurors (its `round_user` rows: active and paused), of whom `eligible` can take files
    * @param paused of `jurors`, those paused who would take files once resumed ([[resumableJurors]])
    * @param next   the rounds created from this one ([[services.RoundLineage]]): a later Sum round's cut picker scales
    *               by this round's N
    * @param aside  files with rows set aside: untouched
    */
  final case class Preview(round: Round, to: Option[Int], jurors: Int, eligible: Seq[User], plan: Option[Plan],
      refusal: Option[JobError], signature: String, aside: Long, next: Seq[Round], paused: Int = 0)

  /** The page's figures for `to` (None: the form only, refused only for a job, a change half applied or no juror who
    * can take files, [[noneActive]]), from plain reads.
    */
  def preview(round: Round, to: Option[Int]): Preview = DB.readOnly { implicit session =>
    val eligible = eligibleJurors(round)
    val run =
      RoundRebalanceHandler.RoundRun(round.active, round.distributing, round.freezeCount, activeBeforeFreeze = false)
    val busy = JobJdbc.activeByDedupeKey(RoundDistributionHandler.dedupeKey(round.getId))
      .map(_ => JobError(BusyKey, Seq(round.number.toString)))
    val resumable = resumableJurors(round)
    val refused = busy.orElse(RoundJobGate.refusal(round))
      .orElse(to.fold(noneActive(round, eligible.size, resumable.nonEmpty))(n =>
        refusal(round, run, frozenByUs = false, n, eligible.size)))
    val plan = to.filter(_ => refused.isEmpty)
      .map(n => RoundQuorum.plan(buckets(round.getId, eligible), round.distribution, n, eligible.size))
    val jury = RoundRebalanceService.juryOf(round).jurors
    Preview(round, to, jury.size, eligible, plan, refused, RoundRebalanceService.signature(jury), asideFiles(round.getId),
      services.RoundLineage.links(round, Round.findByContest(round.contestId)).next, resumable.size)
  }

  /** Whether the round's jurors per file are changed on "Jurors and voting" (the round form says so in their place):
    * running or stopped, distributed, not held in review nor by a job, editable (plain reads, as
    * [[RoundRebalanceHandler.addOffered]]). Whether a number would pass is that page's: with no juror who can take
    * files it says why not ([[noneActive]]).
    */
  def offered(round: Round)(implicit session: DBSession = AutoSession): Boolean =
    !round.inReview && RoundRebalanceHandler.addOffered(round) && RoundMembershipHandler.editable(round)
}
