package services.distribution

import db.scalikejdbc.{Round, RoundImageJdbc, VoteJdbc}
import org.intracer.wmua.{BinaryOrder, RejectedMode}
import play.api.libs.json._
import scalikejdbc.{AutoSession, DBSession}
import services.jobs.{Job, JobJdbc}

/** The preview of a source or filter change on a distributed round (R2b,
  * docs/plans/2026-11-30-round-source-preview.md): what the round's files would be under the
  * proposed settings, by category, with counts, digests and capped id lists. Generating it changes no
  * membership, setting or task; the job row of kind [[Kind]] is the preview
  * ([[RoundSourcePreviewHandler]]).
  *
  * This object holds its pure parts: the categories (§4), the order-independent [[Digest]], the
  * [[Diff]] accumulator that R4's apply reuses, the [[Fingerprint]] and [[matches]] (§5), the job's
  * params and state, and the "out of date" signals the page shows.
  */
object SourcePreview {

  val Kind = "round_source_preview"
  val SubjectType = "round"

  /** One active preview per round: its own key, never the round's distribution key (§1), so that a
    * preview neither marks the round busy for its excluders nor is taken for a fill.
    */
  def dedupeKey(roundId: Long): String = s"$Kind:$SubjectType:$roundId"

  /** A Retry refused: a newer preview of the round exists (§3, Gate). */
  val SupersededKey = "round.source.preview.retry.superseded"

  /** A list preview's proposed version is no longer kept (§3, Gate): its Retry refused, its run failed. */
  val ListGoneKey = "round.source.preview.list.gone"

  /** The ids kept per category (the first, ascending); counts stay exact. */
  val MaxIds = 2000

  /** Pass B's rows per step (a keyset window of `round_image`). */
  val MembersWindow = 5000

  /** Tiles per page of a category on the preview page. */
  val PageSize = 30

  /** The categories of §4, each file in the first that matches, and the sub-counts. */
  object Category {
    val Added = "added"
    val Unchanged = "unchanged"
    val Unvoted = "unvoted"
    val Voted = "voted"
    val Coi = "coi"
    val Exceptions = "exceptions"
    val Dq = "dq"
    val Deleted = "deleted"

    /** An `in` file failing the proposed rules whose first upload the round's date rule can't decide yet (not
      * checked, even after the job's lookup): never removed (R4), "upload time not checked: kept".
      */
    val Unchecked = "unchecked"

    /** An `in` file that fails only the proposed upload-date rule (first uploaded before or after the new window, or
      * with no upload time on Commons; every other rule passed), where the preview changes the round's window: a
      * removal of its own, apart from the files a filter removes, with no work recorded.
      */
    val Outside = "outside"

    /** The same, with work recorded: it leaves only if the voted files are disqualified, as [[Voted]]. */
    val OutsideVoted = "outside_voted"

    /** Sub-counts: added files that take the places of the round's disqualified files in a top-N (D17);
      * disqualified files that pass the new rules; manually added exceptions no longer matching.
      */
    val AddedReplacing = "added_replacing"
    val DqPassing = "dq_passing"
    val ExceptionsNotMatching = "exceptions_not_matching"

    /** The page's tabs, in order. [[Outside]]'s tab lists its files and [[OutsideVoted]]'s ([[tabIds]]). */
    val Tabs: Seq[String] = Seq(Added, Unvoted, Voted, Outside, Coi, Unchecked, Exceptions, Dq, Deleted, Unchanged)

    /** The categories whose digests [[matches]] compares: the removals, the filters' and the upload dates'. */
    val Removals: Seq[String] = Seq(Unvoted, Voted, Outside, OutsideVoted)

    /** The removals with no work recorded: they leave whatever the voted choice. */
    val UnvotedRemovals: Seq[String] = Seq(Unvoted, Outside)

    /** The removals with work recorded: they leave only if the voted files are disqualified. */
    val VotedRemovals: Seq[String] = Seq(Voted, OutsideVoted)

    /** The tabs whose files are removals: each tile shows its open tasks and cast votes. */
    val RemovalTabs: Seq[String] = Seq(Unvoted, Voted, Outside)

    /** Categories that keep only their count and digest, no ids: the page lists none of their files
      * (the sub-counts are counts on their category's tab).
      */
    val CountOnly: Set[String] = Set(Unchanged, AddedReplacing, DqPassing, ExceptionsNotMatching)

    val All: Set[String] = Tabs.toSet ++ Set(AddedReplacing, DqPassing, ExceptionsNotMatching, Outside, OutsideVoted)
  }

  /** A category's digest (§5): its count, and two 64-bit hashes of each file id summed modulo 2⁶⁴.
    * Order- and window-independent: the same files give the same digest however they were read.
    */
  final case class Digest(count: Long = 0L, h1: Long = 0L, h2: Long = 0L) {
    def add(id: Long): Digest = Digest(count + 1, h1 + Digest.h1(id), h2 + Digest.h2(id))

    /** The digest of both digests' files together (the sums are order-independent). */
    def plus(other: Digest): Digest = Digest(count + other.count, h1 + other.h1, h2 + other.h2)
  }

  object Digest {
    val empty: Digest = Digest()

    /** SplitMix64's finalizer of the id offset by the golden ratio. */
    def h1(id: Long): Long = {
      var z = id + 0x9e3779b97f4a7c15L
      z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L
      z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL
      z ^ (z >>> 31)
    }

    /** MurmurHash3's 64-bit finalizer of the id mixed with another constant: independent of [[h1]]. */
    def h2(id: Long): Long = {
      var k = id ^ 0x5deece66dL
      k ^= k >>> 33
      k *= 0xff51afd7ed558ccdL
      k ^= k >>> 33
      k *= 0xc4ceb9fe1a85ec53L
      k ^ (k >>> 33)
    }

    def of(ids: Iterable[Long]): Digest = ids.foldLeft(empty)(_ add _)

    implicit val format: OFormat[Digest] = Json.using[Json.WithDefaultValues].format[Digest]
  }

  /** A category's files so far: their digest and the first [[MaxIds]] ids, ascending. */
  final case class Acc(digest: Digest = Digest.empty, ids: Seq[Long] = Nil) {
    def count: Long = digest.count
  }

  object Acc {
    implicit val format: OFormat[Acc] = Json.using[Json.WithDefaultValues].format[Acc]
  }

  /** The classification so far, a pure accumulator (§5): each category's [[Acc]]. A file added twice to
    * one category counts twice: the caller gives each file once ([[RoundSourcePreviewHandler]] reads
    * each file once per pass).
    */
  final case class Diff(categories: Map[String, Acc] = Map.empty) {
    import Category._

    def add(category: String, ids: Iterable[Long]): Diff =
      if (ids.isEmpty) this
      else {
        require(Category.All.contains(category), s"unknown category $category")
        val acc = categories.getOrElse(category, Acc())
        val kept =
          if (Category.CountOnly.contains(category)) Nil
          else (acc.ids ++ ids).distinct.sorted.take(MaxIds)
        copy(categories = categories.updated(category, Acc(ids.foldLeft(acc.digest)(_ add _), kept)))
      }

    def count(category: String): Long = categories.get(category).fold(0L)(_.count)
    def ids(category: String): Seq[Long] = categories.get(category).fold(Seq.empty[Long])(_.ids)
    def digest(category: String): Digest = categories.get(category).fold(Digest.empty)(_.digest)
    def digests: Map[String, Digest] = categories.map { case (c, a) => c -> a.digest }

    /** A tab's count: the files outside the upload dates with and without votes on [[Outside]]'s tab. */
    def tabCount(tab: String): Long = if (tab == Outside) count(Outside) + count(OutsideVoted) else count(tab)

    /** A tab's files (their first [[MaxIds]] ids of each category it lists, ascending). */
    def tabIds(tab: String): Seq[Long] = if (tab == Outside) (ids(Outside) ++ ids(OutsideVoted)).sorted else ids(tab)

    /** The removals with work recorded ([[Category.VotedRemovals]]): what the apply's voted choice decides. */
    def votedRemovals: Long = VotedRemovals.map(count).sum

    /** The removals with no work recorded ([[Category.UnvotedRemovals]]). */
    def unvotedRemovals: Long = UnvotedRemovals.map(count).sum

    /** The kept ids of the removals with no work recorded, ascending. */
    def unvotedRemovalIds: Seq[Long] = UnvotedRemovals.flatMap(ids).sorted

    /** The digest of the removals with no work recorded, both categories together. */
    def unvotedRemovalDigest: Digest = UnvotedRemovals.map(digest).foldLeft(Digest.empty)(_ plus _)
  }

  object Diff {
    val empty: Diff = Diff()
    implicit val format: OFormat[Diff] = Json.using[Json.WithDefaultValues].format[Diff]
  }

  /** What a preview was computed against and found (§5): the round, the job (None for
    * [[RoundSourcePreviewHandler.computeAll]]), the base and proposed source versions (the proposed
    * one only for a list, R2b PR 2), the base and proposed settings hashes
    * ([[services.SettingsHash.of]]) and each category's digest.
    */
  final case class Fingerprint(roundId: Long, jobId: Option[Long], baseSource: Option[Long], proposedSource: Option[Long],
      baseSettings: String, proposedSettings: String, digests: Map[String, Digest])

  object Fingerprint {
    implicit val format: OFormat[Fingerprint] = Json.using[Json.WithDefaultValues].format[Fingerprint]
  }

  /** Whether a fingerprint taken now still authorizes what `preview` would remove (§5): the same round,
    * source versions and settings hashes, and equal digests of the removals. Nothing else: added files
    * are recomputed at apply, and a vote on an unchanged file changes nothing that is removed.
    */
  def matches(preview: Fingerprint, now: Fingerprint): Boolean =
    preview.roundId == now.roundId && preview.baseSource == now.baseSource &&
      preview.proposedSource == now.proposedSource && preview.baseSettings == now.baseSettings &&
      preview.proposedSettings == now.proposedSettings &&
      Category.Removals.forall(c => preview.digests.getOrElse(c, Digest.empty) == now.digests.getOrElse(c, Digest.empty))

  /** What differs between a preview's fingerprint and one taken now ([[matches]] false), as [[Stale]] keys, in this
    * order: the source (either version), the settings (either hash), the votes (the removals' files the same
    * together, moved between "no votes" and "voted"), the files (the removals' files not the same). Empty when they
    * match. R4's apply records them when it ends out of date (it adds [[Stale.Votes]] from the votes themselves).
    */
  def changes(preview: Fingerprint, now: Fingerprint): Seq[String] = {
    def removals(fp: Fingerprint) = Category.Removals.map(c => fp.digests.getOrElse(c, Digest.empty))
    val together = Seq(preview, now).map(fp => removals(fp).foldLeft(Digest.empty)(_ plus _))
    Seq(
      Option.when(preview.roundId != now.roundId || preview.baseSource != now.baseSource ||
        preview.proposedSource != now.proposedSource)(
        Stale.Source),
      Option.when(preview.baseSettings != now.baseSettings || preview.proposedSettings != now.proposedSettings)(
        Stale.Settings),
      Option.when(together.head == together(1) && removals(preview) != removals(now))(Stale.Votes),
      Option.when(together.head != together(1))(Stale.Files)
    ).flatten
  }

  object Phase {

    /** A list's proposed version looked up on Commons (R2b PR 2, V120); any other source moves on at once. */
    val Resolve = "resolve"

    /** The first uploads not checked yet of the candidates and the round's own files, looked up on Commons (a
      * round with an upload-date rule, V121; as the fill's and R4's apply's `uploads`): the preview and the
      * apply judge by the same facts.
      */
    val Uploads = "uploads"

    /** A top-N's rankings (with and without the round's disqualified files, and without the conflicts of interest). */
    val Rank = "rank"

    /** Pass A: the files the proposed settings would add. */
    val Added = "added"

    /** Pass B: the round's rows, each classified. */
    val Members = "members"
    val Done = "done"
  }

  /** The job's resume cursor and result (`job.state`).
    *
    * @param ranked      a top-N's files, ranked as a re-apply ranks (the round's disqualified files skipped, D17), ascending
    * @param rankedPlain the same top-N ranked without skipping them, as "Count new files" ranks: the replacements' sub-count
    * @param rankedNoCoi the top-N ranked without leaving out the conflicts of interest (only with some): the COI category
    * @param rankedUnknownPass a dated top-N ranked with the date rule passed by files not checked yet: the `unchecked` category
    * @param rankedSavedDates a top-N ranked by the round's saved upload-date rule (none: without one), where the preview
    *                    sets other dates: the `outside` categories (a member in it that fails only the new dates)
    * @param seen        rows and candidates read (the progress)
    * @param total       pass B's rows, for the progress
    * @param inRows      the round's rows `in` it: "before"
    * @param attemptStart when its latest Retry started it again (the database's clock, epoch millis): a fill
    *                    finished before then is in this run's result ([[staleness]]); None: since the POST
    * @param votedCast   the cast votes (`vote.rate <> 0`) of the voted removals: the effect on the round's results
    *                    of disqualifying them (R4)
    */
  final case class State(
      phase: String,
      cursor: Long = 0L,
      ranked: Seq[Long] = Nil,
      rankedPlain: Seq[Long] = Nil,
      rankedNoCoi: Option[Seq[Long]] = None,
      // a top N with an upload-date rule ranked with that rule taken as passed by a file not checked yet: the
      // members "upload time not checked: kept" must be in it (they pass every other rule)
      rankedUnknownPass: Option[Seq[Long]] = None,
      rankedSavedDates: Option[Seq[Long]] = None,
      seen: Long = 0L,
      total: Option[Long] = None,
      inRows: Long = 0L,
      diff: Diff = Diff.empty,
      fingerprint: Option[Fingerprint] = None,
      attemptStart: Option[Long] = None,
      // the candidates the round's upload-date rule (V121) left out as not checked yet: a top N's ranked ones, or
      // the files Added read; an apply (R4) looks them up first, so it may take some of them
      unchecked: Long = 0L,
      votedCast: Long = 0L
  ) {
    def before: Long = inRows

    /** After, the voted removals kept: before − unvoted removals (the filters' and the upload dates') + added. */
    def afterKept: Long = inRows - diff.unvotedRemovals + diff.count(Category.Added)

    /** After, the voted removals disqualified too. */
    def afterDisqualified: Long = afterKept - diff.votedRemovals

    /** The state without the rankings, which only the steps read. */
    def withoutRankings: State = copy(ranked = Nil, rankedPlain = Nil, rankedNoCoi = None, rankedUnknownPass = None,
      rankedSavedDates = None)
  }

  object State {
    implicit val format: OFormat[State] = Json.using[Json.WithDefaultValues].format[State]
  }

  def stateOf(job: Job): State = job.state.validate[State].getOrElse(State(Phase.Rank))

  // ── params ────────────────────────────────────────────────────────────────

  /** The filters of `round` ([[services.RoundService.withFilters]]' fields), as the job's params keep
    * them: the proposed settings are evaluated from these, never from a round read later.
    */
  def filtersJson(round: Round): JsObject = Json.obj(
    "previous" -> round.previous,
    "prevSelectedBy" -> round.prevSelectedBy,
    "prevRejectedBy" -> round.prevRejectedBy,
    "prevRejectedMode" -> round.prevRejectedMode.param,
    "prevMinAvgRate" -> round.prevMinAvgRate,
    "category" -> round.category,
    "excludeCategory" -> round.excludeCategory,
    "categoryClause" -> round.categoryClause,
    "regions" -> round.regions,
    "minImageSize" -> round.minImageSize,
    "minMpx" -> round.minMpx,
    "monuments" -> round.monuments,
    "topImages" -> round.topImages,
    "topBinaryOrder" -> round.topBinaryOrder.map(_.param),
    "specialNomination" -> round.specialNomination,
    "mediaType" -> round.mediaType,
    "excludeRounds" -> round.excludeRounds
  )

  /** `stored` with the filters of [[filtersJson]] and "Leave out conflicts of interest" as `excludeCoi`. */
  def withFiltersJson(stored: Round, js: JsObject, excludeCoi: Boolean): Round = {
    def str(k: String) = (js \ k).asOpt[String]
    def int(k: String) = (js \ k).asOpt[Int]
    stored.copy(previous = str("previous"), prevSelectedBy = int("prevSelectedBy"),
      prevRejectedBy = int("prevRejectedBy"),
      prevRejectedMode = RejectedMode.fromStored(str("prevRejectedMode")),
      prevMinAvgRate = (js \ "prevMinAvgRate").asOpt[BigDecimal], category = str("category"),
      excludeCategory = str("excludeCategory"), categoryClause = str("categoryClause"), regions = str("regions"),
      minImageSize = int("minImageSize"), minMpx = int("minMpx"), monuments = str("monuments"),
      topImages = int("topImages"),
      topBinaryOrder = str("topBinaryOrder").flatMap(BinaryOrder.parse), specialNomination = str("specialNomination"),
      mediaType = str("mediaType"), excludeRounds = (js \ "excludeRounds").asOpt[Seq[Long]].getOrElse(Nil),
      excludeCoi = excludeCoi)
  }

  /** What a preview was built on (`params.base`): the round's source version (None: none recorded),
    * its mode, and its settings hash.
    */
  final case class Base(sourceVersion: Option[Long], sourceMode: Option[String], settingsHash: String)

  object Base {
    implicit val format: OFormat[Base] = Json.format[Base]
  }

  def roundIdOf(job: Job): Long =
    (job.params \ "roundId").asOpt[Long].orElse(job.subjectId)
      .getOrElse(throw new IllegalStateException(s"Job ${job.id}: no round"))

  def baseOf(job: Job): Option[Base] = (job.params \ "base").asOpt[Base]
  def proposedHashOf(job: Job): Option[String] = (job.params \ "settingsHash").asOpt[String]
  def sourceModeOf(job: Job): Option[String] = (job.params \ "sourceMode").asOpt[String]
  def excludeCoiOf(job: Job): Boolean = (job.params \ "excludeCoi").asOpt[Boolean].getOrElse(false)
  def filtersOf(job: Job): JsObject = (job.params \ "filters").asOpt[JsObject].getOrElse(Json.obj())

  /** The edit page's "Also add these files to the contest's files" carried with the proposed change (V123, the
    * maintainer's decision of 2026-12-02: the box is on the edit page, as on the round form): `on`, and `confirmed`,
    * its "Yes, add them" ticked.
    */
  final case class ToContest(on: Boolean, confirmed: Boolean)

  /** The box as the preview carries it; None for a preview posted without it (an older page or job, or another
    * source than a File list or Commons category): its apply keeps the round's setting (another source turns it off).
    */
  def toContestOf(job: Job): Option[ToContest] =
    (job.params \ "alsoToContest").asOpt[Boolean].map(on =>
      ToContest(on, (job.params \ "alsoToContestConfirmed").asOpt[Boolean].getOrElse(false)))

  /** The round's "Also add these files to the contest's files" when previewed; None for a preview from before it was
    * kept.
    */
  def baseToContestOf(job: Job): Option[Boolean] = (job.params \ "baseAlsoToContest").asOpt[Boolean]

  /** The round as the preview found it: `stored` with the filters and conflict-of-interest choice it was previewed
    * against (`params.baseFilters`); None for a preview from before they were kept.
    */
  def baseRoundOf(job: Job, stored: Round): Option[Round] =
    (job.params \ "baseFilters").asOpt[JsObject].map(f =>
      withFiltersJson(stored, f, (job.params \ "baseExcludeCoi").asOpt[Boolean].getOrElse(stored.excludeCoi))
        .copy(uploadWindow = windowParam(job, "baseUploadWindow").getOrElse(stored.uploadWindow)))

  /** The round the job previews: `stored` with the job's filters, conflict-of-interest choice and upload-date rule
    * (`params.uploadWindow`; a preview from before it was kept: the round's own), canonical.
    */
  def proposedOf(job: Job, stored: Round): Round =
    withFiltersJson(stored, filtersOf(job), excludeCoiOf(job)).copy(uploadWindow = windowParam(job, "uploadWindow")
      .getOrElse(stored.uploadWindow))

  /** An upload-date rule as a job's params keep it: its mode, window and zone; null for no rule. */
  def windowJson(window: Option[org.intracer.wmua.UploadWindow]): JsValue =
    window.fold[JsValue](JsNull)(w =>
      Json.obj("mode" -> w.mode, "startMs" -> w.startMs, "endMs" -> w.endMs,
        "zone" -> w.zone.getId))

  /** The rule `key` of the job's params: None when the params don't have it (a preview from before it was kept),
    * Some(None) for no rule.
    */
  def windowParam(job: Job, key: String): Option[Option[org.intracer.wmua.UploadWindow]] =
    (job.params \ key).toOption.map {
      case JsNull => None
      case js     => org.intracer.wmua.UploadWindow.stored((js \ "mode").asOpt[String], (js \ "startMs").asOpt[Long],
          (js \ "endMs").asOpt[Long], (js \ "zone").asOpt[String])
    }

  // ── the round ─────────────────────────────────────────────────────────────

  /** A round whose source and filters may be previewed: distributed (not being created, nor in review),
    * `active` or `paused`; not finalized, cancelled or deleted. Its contest not retired: the caller's.
    */
  def editable(round: Round): Boolean =
    round.id.isDefined && round.deletedAt.isEmpty && !round.distributing &&
      Set(Round.Status.Active, Round.Status.Paused).contains(round.lifecycle)

  /** The round's source mode: its recorded version's, else what its settings establish. */
  def currentMode(round: Round)(implicit session: DBSession = AutoSession): Option[String] =
    DistributionSource.currentSource(round.getId).map(_._2).orElse(RoundSourceSnapshot.legacyMode(round))

  /** The round's settings hash now ([[services.RoundService.canonicalSettings]] with its source mode). */
  def settingsHashOf(round: Round)(implicit session: DBSession = AutoSession): String = {
    val previous = if (round.previousIds.isEmpty) Nil else Round.findByIds(round.contestId, round.previousIds)
    services.SettingsHash.of(services.RoundService.canonicalSettings(round, previous, currentMode(round)))
  }

  /** The round's latest done preview, if any (a newer one running, failed or cancelled skipped). */
  def latestDonePreview(roundId: Long)(implicit session: DBSession = AutoSession): Option[Job] =
    JobJdbc.latestOfSubjectWithStatus(Kind, SubjectType, roundId, services.jobs.JobStatus.Done)

  /** The round's latest preview job, if any. */
  def latestPreview(roundId: Long)(implicit session: DBSession = AutoSession): Option[Job] =
    JobJdbc.latestBySubjects(Kind, SubjectType, Seq(roundId)).get(roundId)

  /** Why a done preview is out of date (§5), each a message key; none: current. Votes: a file the preview removes
    * as having none got one since ([[votedSince]]: its first [[MaxIds]] such files, read now; the apply's recheck
    * compares every one). A vote on a file the preview keeps, or on one it removes as voted, changes nothing it
    * removes.
    */
  def staleness(job: Job, round: Round)(implicit session: DBSession = AutoSession): Seq[String] = {
    val roundId = round.getId
    val base = baseOf(job)
    Seq(
      Option.when(latestPreview(roundId).exists(_.id > job.id))(Stale.Newer),
      Option.when(!base.exists(_.sourceVersion == DistributionSource.currentSource(roundId).map(_._1)))(Stale.Source),
      Option.when(!base.exists(_.settingsHash == settingsHashOf(round)))(Stale.Settings),
      // a fill since: a distribution job that adds files (a distribute and its top-up give out files already in
      // it) that ran after the preview's latest run started (its Retry's start, else the POST: then also any fill
      // queued after it), whatever its id: an older fill retried or resumed since counts
      Option.when(JobJdbc.ranSince(RoundDistributionHandler.Kind, RoundDistributionHandler.SubjectType, roundId,
        RoundDistributionHandler.Mode.Distribute, stateOf(job).attemptStart.getOrElse(job.createdAt.toEpochMilli),
        newerThan = Option.when(stateOf(job).attemptStart.isEmpty)(job.id)))(
        Stale.Fill),
      Option.when(votedSince(job, round))(Stale.Votes),
      // no longer distributed; a move between active and paused is not a change
      Option.when(!editable(round))(Stale.NotDistributed)
    ).flatten
  }

  /** Whether a file the preview removes as having no votes (its kept ids, the first [[MaxIds]]) has work recorded now
    * ([[VoteJdbc.workRecorded]]: a cast vote, one set aside, or a criteria mark): the apply would no longer match.
    */
  def votedSince(job: Job, round: Round)(implicit session: DBSession = AutoSession): Boolean = {
    val unvoted = stateOf(job).diff.unvotedRemovalIds
    unvoted.nonEmpty && VoteJdbc.workRecorded(round.getId, unvoted, round.hasCriteria).nonEmpty
  }

  /** The "out of date" banner's reasons. */
  object Stale {
    val Newer = "round.source.preview.stale.newer"
    val Source = "round.source.preview.stale.source"
    val Settings = "round.source.preview.stale.settings"
    val Fill = "round.source.preview.stale.fill"

    /** A file the preview removes as having no votes got one since. */
    val Votes = "round.source.preview.stale.votes"

    /** The files the preview removes are not the same now (categories, conflicts of interest, files deleted): found
      * by R4's apply's recheck only.
      */
    val Files = "round.source.preview.stale.files"

    /** A top N with an upload-date rule whose cut the apply's own lookup of first uploads made one the round form
      * refuses: found by R4's apply's recheck only.
      */
    val Cut = "round.source.preview.stale.cut"
    val NotDistributed = "round.source.preview.stale.not.distributed"
    val All: Seq[String] = Seq(Newer, Source, Settings, Fill, Votes, Files, Cut, NotDistributed)
  }

  /** The older rows of a round (from before V84, or found missing by the image check): marked in the lists. */
  def olderRow(addedHow: String): Boolean =
    addedHow == RoundImageJdbc.AddedHow.Legacy || addedHow == RoundImageJdbc.AddedHow.Repair
}
