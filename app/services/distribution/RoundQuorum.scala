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
  *                     the first "stop" counted: "verify" expects at least as many
  * @param added        vote rows the job gave (fill)
  * @param removed      unrated vote rows the job removed (trim)
  * @param above        files left with more rows than N, every row above N rated (counted by the last trim pass)
  * @param short        files left with fewer rows than N (counted by the last fill pass)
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
  /** More jurors per file than eligible active jurors (or none eligible): add a juror first. */
  val TooManyKey = "round.quorum.refused.too.many"
  /** The round's N changed since the page showed it. */
  val ChangedKey = "round.quorum.refused.changed"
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

  val RefusalKeys: Set[String] = Set(NotEditableKey, InReviewKey, SameKey, TooManyKey, ChangedKey, HalfAppliedKey)

  // ── who may take a file ────────────────────────────────────────────────────

  /** The round's jurors who get new tasks: active in the round (`round_user.active`), an active jury membership of
    * the contest ([[RoundRebalanceHandler.eligibleJuror]]'s rule), the account not deleted nor in an account join
    * (J-2). By id. Plain reads.
    */
  def eligibleJurors(round: Round)(implicit session: DBSession = AutoSession): Seq[User] = {
    val active = sql"SELECT user_id FROM round_user WHERE round_id = ${round.getId} AND active = TRUE"
      .map(_.long(1)).list()
    if (active.isEmpty) Nil
    else {
      val members = User.contestMembers(round.contestId, roles = Some(Seq(User.JURY_ROLE)), ids = Some(active))
        .filter(_.deletedAt.isEmpty)
      val joining = AccountJoinJdbc.joining(members.map(_.getId))
      members.filterNot(m => joining.contains(m.getId)).sortBy(_.getId)
    }
  }

  /** The jurors as [[CoiMembers]] people, by normalized wiki account: a file's author ([[CoiMembers.matchOf]]) gets
    * no task of it (D2). A juror without a wiki account authors nothing.
    */
  def authors(jurors: Seq[User]): Map[String, CoiMembers.Member] =
    jurors.sortBy(_.getId).flatMap { j =>
      j.wikiAccount.map(_.trim).filter(a => CoiMembers.normalize(a).nonEmpty)
        .map(a => CoiMembers.normalize(a) -> CoiMembers.Member(j.getId, a, User.JURY_ROLE))
    }.foldLeft(Map.empty[String, CoiMembers.Member]) { case (acc, (k, m)) => if (acc.contains(k)) acc else acc + (k -> m) }

  /** The juror who authored the file (stored author), if one of `members`. */
  def authorOf(members: Map[String, CoiMembers.Member])(author: Option[String]): Option[Long] =
    CoiMembers.matchOf(members)(author).map(_.userId)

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
    * @param blocked      its author is an eligible juror without a row of it (D2: one taker fewer)
    */
  final case class FileFacts(rows: Int, rated: Int, positive: Int, partly: Int, openDeparted: Int, held: Int,
      blocked: Boolean) {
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
    * nothing is removed.
    */
  def perFile(f: FileFacts, to: Int, eligible: Int): FilePlan = {
    val free = math.max(0, eligible - f.held - (if (f.blocked) 1 else 0))
    if (to <= 0) FilePlan(added = free)
    else if (f.rows > to) {
      val removed = math.min(f.rows - to, math.max(0, f.open))
      FilePlan(removed = removed, removedDeparted = math.min(removed, f.openDeparted), above = f.rows - removed > to)
    } else if (f.rows < to) {
      val need = to - f.rows
      val added = math.min(need, free)
      // the author's block is the reason only if one more taker would have been enough
      val short = Option.when(added < need)(if (f.blocked && free + 1 >= need) Reason.Author else Reason.Jurors)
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
    */
  final case class Plan(from: Int, to: Int, eligible: Int, files: Long, before: Map[Int, Long], after: Map[Int, Long],
      added: Long, removed: Long, removedDeparted: Long, above: Map[Int, Long], short: Map[String, Long],
      openDeparted: Long, trimmedScored: Long, filledScored: Long, partlyKept: Long) {
    def aboveFiles: Long = above.values.sum
    def shortFiles: Long = short.values.sum
    def shortBy(reason: String): Long = short.getOrElse(reason, 0L)
    /** Files whose number of jurors differs from the others' (Sum and yes/no rounds: uneven coverage). */
    def uneven: Long = aboveFiles + shortFiles
    def changes: Boolean = added + removed > 0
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
          partlyKept = p.partlyKept + (if (f.partly > 0) n else 0L))
    }
  }

  /** `ri`, a round file the change acts on: `in`, not deleted on Commons. */
  def actedOn(roundId: Long): SQLSyntax =
    sqls"""ri.round_id = $roundId AND ri.status = ${RoundImageJdbc.Status.In}
           AND NOT EXISTS (SELECT 1 FROM images i WHERE i.page_id = ri.page_id AND i.deleted_at IS NOT NULL)"""

  /** The round's files whose author is an eligible juror without a row of them (D2): one taker fewer. Their few
    * pages: [[CoiMembers.roundFiles]] of the jurors' accounts, less those the author holds.
    */
  def blockedPages(roundId: Long, eligible: Seq[User])(implicit session: DBSession): Set[Long] = {
    val authored = CoiMembers.roundFiles(roundId, authors(eligible), Seq(RoundImageJdbc.Status.In))
      .map { case (page, _, member) => page -> member.userId }
    if (authored.isEmpty) Set.empty
    else {
      val holders = RoundReassign.holders(roundId, authored.map(_._1), authored.map(_._2).distinct)
      authored.collect { case (page, juror) if !holders.getOrElse(page, Set.empty).contains(juror) => page }.toSet
    }
  }

  /** The round's acted-on files ([[actedOn]]) grouped by their [[FileFacts]]: one aggregate query, a few dozen
    * buckets for a round of any size.
    */
  def buckets(roundId: Long, eligible: Seq[User])(implicit session: DBSession): Seq[Bucket] = {
    val ids = eligible.map(_.getId)
    val blocked = blockedPages(roundId, eligible).toSeq.sorted
    val departed = if (ids.isEmpty) sqls"TRUE" else sqls"v.jury_id NOT IN ($ids)"
    val held =
      if (ids.isEmpty) sqls"0"
      else sqls"""(SELECT COUNT(*) FROM users u WHERE u.id IN ($ids) AND (
                     EXISTS (SELECT 1 FROM vote y WHERE y.round_id = $roundId AND y.page_id = ri.page_id AND y.jury_id = u.id)
                     OR EXISTS (SELECT 1 FROM vote_aside a WHERE a.round_id = $roundId AND a.page_id = ri.page_id
                                AND a.jury_id = u.id)))"""
    val isBlocked = if (blocked.isEmpty) sqls"0" else sqls"(ri.page_id IN ($blocked))"
    val criterion = sqls"EXISTS (SELECT 1 FROM criteria_rate cr WHERE cr.vote_id = v.id AND cr.rate > 0)"
    sql"""SELECT t.n, t.rated, t.positive, t.partly, t.departed, t.held, t.blocked, COUNT(*) FROM (
            SELECT ri.page_id, COUNT(v.id) n,
                   COALESCE(SUM(v.rate <> 0), 0) rated,
                   COALESCE(SUM(v.rate > 0), 0) positive,
                   COALESCE(SUM(v.rate = 0 AND $criterion), 0) partly,
                   COALESCE(SUM(v.rate = 0 AND NOT $criterion AND $departed), 0) departed,
                   $held held, $isBlocked blocked
            FROM round_image ri LEFT JOIN vote v ON v.round_id = $roundId AND v.page_id = ri.page_id
            WHERE ${actedOn(roundId)}
            GROUP BY ri.page_id) t
          GROUP BY t.n, t.rated, t.positive, t.partly, t.departed, t.held, t.blocked"""
      .map(rs => Bucket(FileFacts(rs.int(1), rs.int(2), rs.int(3), rs.int(4), rs.int(5), rs.int(6), rs.int(7) != 0),
        rs.long(8)))
      .list()
  }

  /** The round's vote rows and rated rows (`rate <> 0`): the page's digest, checked again by the POST under the
    * round's lock (a vote or a task changed since: the page again with fresh figures).
    */
  def digest(roundId: Long)(implicit session: DBSession): String =
    sql"SELECT COUNT(*), COALESCE(SUM(rate <> 0), 0) FROM vote WHERE round_id = $roundId"
      .map(rs => s"${rs.long(1)}:${rs.long(2)}").single().getOrElse("0:0")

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
    * (finalized or cancelled); held in review (its jurors form sets N); `to` the round's N; more than the eligible
    * jurors (none eligible: refused too). Checked by the page, by the POST and by the job's "stop", each under the
    * round's lock but the page.
    */
  def refusal(round: Round, run: RoundRebalanceHandler.RoundRun, frozenByUs: Boolean, to: Int, eligible: Int)(implicit
      session: DBSession): Option[JobError] = {
    val n = round.number.toString
    RoundRebalanceHandler.roundRefusal(round, run, frozenByUs)
      .orElse(Option.when(!RoundMembershipHandler.editable(round))(JobError(NotEditableKey, Seq(n))))
      .orElse(Option.when(round.inReview)(JobError(InReviewKey, Seq(n))))
      .orElse(Option.when(to < 0)(JobError(InvalidKey)))
      .orElse(Option.when(to == round.distribution)(JobError(SameKey, Seq(n, to.toString))))
      .orElse(Option.when(eligible == 0 || to > eligible)(JobError(TooManyKey, Seq(n, to.toString, eligible.toString))))
  }

  /** What the page shows: the plan (None when refused before any figure), the refusal, and what the POST carries
    * back (`signature`, `digest`).
    *
    * @param next   the rounds created from this one ([[services.RoundLineage]]): a later Sum round's cut picker scales
    *               by this round's N
    * @param aside  files with rows set aside: untouched
    */
  final case class Preview(round: Round, to: Option[Int], eligible: Seq[User], plan: Option[Plan], refusal: Option[JobError],
      signature: String, digest: String, aside: Long, next: Seq[Round])

  /** The page's figures for `to` (None: the form only), from plain reads. */
  def preview(round: Round, to: Option[Int]): Preview = DB.readOnly { implicit session =>
    val eligible = eligibleJurors(round)
    val run = RoundRebalanceHandler.RoundRun(round.active, round.distributing, round.freezeCount, activeBeforeFreeze = false)
    val busy = JobJdbc.activeByDedupeKey(RoundDistributionHandler.dedupeKey(round.getId))
      .map(_ => JobError(BusyKey, Seq(round.number.toString)))
    val refused = busy.orElse(RoundJobGate.refusal(round))
      .orElse(to.flatMap(n => refusal(round, run, frozenByUs = false, n, eligible.size)))
    val plan = to.filter(_ => refused.isEmpty)
      .map(n => RoundQuorum.plan(buckets(round.getId, eligible), round.distribution, n, eligible.size))
    val sig = RoundRebalanceService.signature(RoundRebalanceService.juryOf(round).jurors)
    Preview(round, to, eligible, plan, refused, sig, digest(round.getId), asideFiles(round.getId),
      services.RoundLineage.links(round, Round.findByContest(round.contestId)).next)
  }

  /** Whether the statistics offer "Change…" beside the round's jurors per file: running or stopped, distributed, not
    * held in review nor by a job, editable (plain reads, as [[RoundRebalanceHandler.addOffered]]).
    */
  def offered(round: Round)(implicit session: DBSession = AutoSession): Boolean =
    !round.inReview && RoundRebalanceHandler.addOffered(round) && RoundMembershipHandler.editable(round)
}
