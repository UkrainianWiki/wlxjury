package services.jobs

import db.scalikejdbc.DbTime
import play.api.libs.json.{JsObject, Json}
import scalikejdbc._

import java.sql.SQLIntegrityConstraintViolationException
import java.time.Instant

/** A background job (table `job`, V60): long work done off the HTTP request threads in
  * small steps, each its own short transaction, by [[JobScheduler]]. Generic over kinds;
  * a [[JobHandler]] per kind does the work.
  *
  * @param params kind-specific inputs, fixed when the job is created
  * @param state  kind-specific resume cursor, written with each step's work
  */
final case class Job(
    id: Long,
    kind: String,
    contestId: Option[Long],
    subjectType: Option[String],
    subjectId: Option[Long],
    dedupeKey: Option[String],
    status: String,
    params: JsObject,
    state: JsObject,
    progressDone: Option[Long],
    progressTotal: Option[Long],
    progressUnit: Option[String],
    error: Option[String],
    attempts: Int,
    createdBy: Option[Long],
    owner: Option[String],
    createdAt: Instant,
    startedAt: Option[Instant],
    updatedAt: Option[Instant],
    finishedAt: Option[Instant],
    heartbeatAt: Option[Instant]
) {
  def isActive: Boolean = JobStatus.active.contains(status)
  def isFailed: Boolean = status == JobStatus.Failed
  def isDone: Boolean = status == JobStatus.Done

  /** Why it failed (`error`): a message key and a log reference, never an exception's text. */
  def failure: Option[JobError] = error.map(JobError.decode)
}

object JobStatus {
  val Queued = "queued"
  val Running = "running"
  val Failed = "failed"
  val Done = "done"
  val Cancelled = "cancelled"

  /** The statuses in which a job holds its subject (the unique active_dedupe_key). */
  val active: Set[String] = Set(Queued, Running)
}

/** What a step reports about the job's progress, e.g. 40,000 of 115,101 images. */
final case class Progress(done: Option[Long] = None, total: Option[Long] = None, unit: Option[String] = None)

/** A job to create: see [[JobScheduler.enqueue]]. */
final case class NewJob(
    kind: String,
    contestId: Option[Long] = None,
    subjectType: Option[String] = None,
    subjectId: Option[Long] = None,
    dedupeKey: Option[String] = None,
    params: JsObject = Json.obj(),
    state: JsObject = Json.obj(),
    progress: Progress = Progress(),
    createdBy: Option[Long] = None
)

/** The `job` table. Timestamps compared with the lease come from the database clock
  * (NOW(3)), so app instances with skewed clocks agree on whether a lease has expired.
  */
object JobJdbc {

  private val columns =
    sqls"""id, kind, contest_id, subject_type, subject_id, dedupe_key, status, params, state,
           progress_done, progress_total, progress_unit, error, attempts, created_by, owner,
           ${DbTime.epoch("created_at")}, ${DbTime.epoch("started_at")}, ${DbTime.epoch("updated_at")},
           ${DbTime.epoch("finished_at")}, ${DbTime.epoch("heartbeat_at")}"""

  // the database clock's instants whatever the JVM's and the session's zones (DbTime)
  private def instant(rs: WrappedResultSet, col: String): Option[Instant] = DbTime.instantOpt(rs, col)

  def extract(rs: WrappedResultSet): Job =
    Job(
      id = rs.long("id"),
      kind = rs.string("kind"),
      contestId = rs.longOpt("contest_id"),
      subjectType = rs.stringOpt("subject_type"),
      subjectId = rs.longOpt("subject_id"),
      dedupeKey = rs.stringOpt("dedupe_key"),
      status = rs.string("status"),
      params = Json.parse(rs.string("params")).as[JsObject],
      state = Json.parse(rs.string("state")).as[JsObject],
      progressDone = rs.longOpt("progress_done"),
      progressTotal = rs.longOpt("progress_total"),
      progressUnit = rs.stringOpt("progress_unit"),
      error = rs.stringOpt("error"),
      attempts = rs.int("attempts"),
      createdBy = rs.longOpt("created_by"),
      owner = rs.stringOpt("owner"),
      createdAt = DbTime.instant(rs, "created_at"),
      startedAt = instant(rs, "started_at"),
      updatedAt = instant(rs, "updated_at"),
      finishedAt = instant(rs, "finished_at"),
      heartbeatAt = instant(rs, "heartbeat_at")
    )

  /** Inserts the job, `queued`, or `running` for `owner` when it is claimed at once
    * (inline mode). Fails with a duplicate-key error on job_active_dedupe_uidx when its
    * subject already has an active job: see [[isDuplicateActive]].
    */
  def insert(job: NewJob, owner: Option[String])(implicit session: DBSession): Long = {
    val status = if (owner.isDefined) JobStatus.Running else JobStatus.Queued
    sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, dedupe_key, status, params,
                           state, progress_done, progress_total, progress_unit, created_by, owner,
                           started_at, heartbeat_at, attempts, updated_at)
          VALUES (${job.kind}, ${job.contestId}, ${job.subjectType}, ${job.subjectId}, ${job.dedupeKey},
                  $status, ${Json.stringify(job.params)}, ${Json.stringify(job.state)},
                  ${job.progress.done}, ${job.progress.total}, ${job.progress.unit}, ${job.createdBy},
                  $owner, IF($owner IS NULL, NULL, NOW(3)), IF($owner IS NULL, NULL, NOW(3)),
                  ${if (owner.isDefined) 1 else 0}, NOW(3))"""
      .updateAndReturnGeneratedKey()
  }

  /** The insert or status change failed because the job's subject already has an
    * active (queued or running) job.
    */
  def isDuplicateActive(e: Throwable): Boolean =
    e.isInstanceOf[SQLIntegrityConstraintViolationException] &&
      Option(e.getMessage).exists(_.contains("job_active_dedupe_uidx"))

  def tableExists()(implicit session: DBSession): Boolean =
    sql"""SELECT COUNT(*) FROM information_schema.tables
          WHERE table_schema = DATABASE() AND table_name = 'job'""".map(_.int(1)).single().contains(1)

  def findById(id: Long)(implicit session: DBSession): Option[Job] =
    sql"SELECT $columns FROM job WHERE id = $id".map(extract).single()

  /** The job's row, locked until the end of the caller's transaction: every step, cancel
    * and retry goes through it, so they are serialized per job.
    */
  def lock(id: Long)(implicit session: DBSession): Option[Job] =
    sql"SELECT $columns FROM job WHERE id = $id FOR UPDATE".map(extract).single()

  def activeByDedupeKey(key: String)(implicit session: DBSession): Option[Job] =
    sql"SELECT $columns FROM job WHERE active_dedupe_key = $key".map(extract).single()

  /** [[activeByDedupeKey]] of each of the keys, in one statement: the keys with an active job. */
  def activeByDedupeKeys(keys: Seq[String])(implicit session: DBSession): Map[String, Job] =
    if (keys.isEmpty) Map.empty
    else
      sql"SELECT $columns FROM job WHERE active_dedupe_key IN (${keys.distinct})".map(extract).list()
        .flatMap(j => j.dedupeKey.map(_ -> j)).toMap

  /** The latest job of each subject, e.g. of each round of a contest. */
  def latestBySubjects(kind: String, subjectType: String, subjectIds: Seq[Long])(implicit
      session: DBSession
  ): Map[Long, Job] =
    if (subjectIds.isEmpty) Map.empty
    else
      sql"""SELECT $columns FROM job j WHERE j.id IN (
              SELECT MAX(id) FROM job WHERE kind = $kind AND subject_type = $subjectType
                AND subject_id IN ($subjectIds) GROUP BY subject_id)"""
        .map(extract)
        .list()
        .flatMap(j => j.subjectId.map(_ -> j))
        .toMap

  /** [[latestBySubjects]] of each of `kinds`, in one statement (the Rounds page's latest jobs, docs/db/practices.md
    * §3.6): the latest job of each kind and subject, by id; every kind a key, with no job an empty map.
    */
  def latestBySubjectsOfKinds(kinds: Seq[String], subjectType: String, subjectIds: Seq[Long])(implicit
      session: DBSession
  ): Map[String, Map[Long, Job]] = {
    val found =
      if (kinds.isEmpty || subjectIds.isEmpty) Nil
      else
        sql"""SELECT $columns FROM job j WHERE j.id IN (
                SELECT MAX(id) FROM job WHERE kind IN (${kinds.distinct}) AND subject_type = $subjectType
                  AND subject_id IN (${subjectIds.distinct}) GROUP BY kind, subject_id)"""
          .map(extract)
          .list()
    val byKind = found.groupBy(_.kind)
    kinds.map(kind => kind -> byKind.getOrElse(kind, Nil).flatMap(j => j.subjectId.map(_ -> j)).toMap).toMap
  }

  /** The subject's failed jobs of the kind, the newest first (the job subject index): few, as a failure waits for its
    * Retry or its Abandon.
    */
  def failedOfSubject(kind: String, subjectType: String, subjectId: Long)(implicit
      session: DBSession): Seq[Job] =
    sql"""SELECT $columns FROM job WHERE subject_type = $subjectType AND subject_id = $subjectId AND kind = $kind
          AND status = ${JobStatus.Failed} ORDER BY id DESC""".map(extract).list()

  /** The subject's latest job of the kind whose params have this `mode`, and this `sourceVersion` if given
    * (the job subject index).
    */
  def latestOfSubjectWithMode(kind: String, subjectType: String, subjectId: Long, mode: String,
      sourceVersion: Option[Long] = None)(implicit session: DBSession): Option[Job] = {
    val version = sourceVersion.fold(sqls"")(v => sqls"AND JSON_VALUE(params, '$$.sourceVersion') = ${v.toString}")
    sql"""SELECT $columns FROM job WHERE subject_type = $subjectType AND subject_id = $subjectId AND kind = $kind
          AND JSON_VALUE(params, '$$.mode') = $mode $version ORDER BY id DESC LIMIT 1""".map(extract).single()
  }

  /** The subject's latest job of the kind whose state's `sourceVersion` is `sourceVersion` (R4's source edit, the
    * version it saved), on the job subject index.
    */
  def latestOfSubjectWithStateVersion(kind: String, subjectType: String, subjectId: Long, sourceVersion: Long)(implicit
      session: DBSession): Option[Job] =
    sql"""SELECT $columns FROM job WHERE subject_type = $subjectType AND subject_id = $subjectId AND kind = $kind
          AND JSON_VALUE(state, '$$.sourceVersion') = ${sourceVersion.toString} ORDER BY id DESC LIMIT 1"""
      .map(extract).single()

  /** The subject's first done job of the kind whose params have this `mode` and `sourceVersion` (the job subject
    * index): a Commons category version's fill that read it (R6b, "Count new files"' time).
    */
  def firstDoneOfSubjectWithMode(kind: String, subjectType: String, subjectId: Long, mode: String,
      sourceVersion: Long)(implicit session: DBSession): Option[Job] =
    sql"""SELECT $columns FROM job WHERE subject_type = $subjectType AND subject_id = $subjectId AND kind = $kind
          AND JSON_VALUE(params, '$$.mode') = $mode AND JSON_VALUE(params, '$$.sourceVersion') = ${sourceVersion.toString}
          AND status = ${JobStatus.Done} ORDER BY id LIMIT 1""".map(extract).single()

  /** The subject's latest job of the kind whose params' `previewJobId` is `previewJobId` (a source preview's apply,
    * R4), on the job subject index.
    */
  def latestOfSubjectForPreview(kind: String, subjectType: String, subjectId: Long, previewJobId: Long)(implicit
      session: DBSession): Option[Job] =
    sql"""SELECT $columns FROM job WHERE subject_type = $subjectType AND subject_id = $subjectId AND kind = $kind
          AND JSON_VALUE(params, '$$.previewJobId') = ${previewJobId.toString} ORDER BY id DESC LIMIT 1"""
      .map(extract).single()

  /** The subject's latest job of the kind in `status` (the source preview's latest done one), on the job subject index. */
  def latestOfSubjectWithStatus(kind: String, subjectType: String, subjectId: Long, status: String)(implicit
      session: DBSession): Option[Job] =
    sql"""SELECT $columns FROM job WHERE subject_type = $subjectType AND subject_id = $subjectId AND kind = $kind
          AND status = $status ORDER BY id DESC LIMIT 1""".map(extract).single()

  /** The subject's latest job of the kind whose params' `action` is `action` (R4's `round_membership`: `source_edit`),
    * on the job subject index.
    */
  def latestOfSubjectWithAction(kind: String, subjectType: String, subjectId: Long, action: String)(implicit
      session: DBSession): Option[Job] =
    sql"""SELECT $columns FROM job WHERE subject_type = $subjectType AND subject_id = $subjectId AND kind = $kind
          AND JSON_VALUE(params, '$$.action') = $action ORDER BY id DESC LIMIT 1""".map(extract).single()

  /** Whether the subject has a job of the kind whose params' `mode` isn't `exceptMode` (none counts) that ran
    * after `sinceMillis` (epoch milliseconds, the database's clock): created after then, queued or running now
    * (a Retry clears `finished_at` and queues it again), or finished after then; with `newerThan`, also any job
    * with a higher id than that one, whatever its times. Whatever its id otherwise: an older job retried or
    * resumed since counts. One existence query on the job subject index, no limit (the source preview's "a
    * fill since", [[services.distribution.SourcePreview.staleness]]).
    */
  def ranSince(kind: String, subjectType: String, subjectId: Long, exceptMode: String, sinceMillis: Long,
      newerThan: Option[Long])(implicit session: DBSession): Boolean = {
    val at = BigDecimal(sinceMillis) / 1000
    val newer = newerThan.fold(sqls"")(id => sqls"id > $id OR")
    sql"""SELECT 1 FROM job WHERE subject_type = $subjectType AND subject_id = $subjectId AND kind = $kind
          AND NOT (JSON_VALUE(params, '$$.mode') <=> $exceptMode)
          AND ($newer created_at > FROM_UNIXTIME($at) OR status IN (${JobStatus.active.toSeq})
               OR finished_at > FROM_UNIXTIME($at)) LIMIT 1"""
      .map(_ => ()).single().isDefined
  }

  /** The latest job with the dedupe key, active or not (e.g. the latest all-rounds image check). Only for jobs of no contest: with
    * `contest_id IS NULL` the contest index narrows the scan (no index covers `dedupe_key`).
    */
  def latestByDedupeKey(key: String)(implicit session: DBSession): Option[Job] =
    sql"SELECT $columns FROM job WHERE contest_id IS NULL AND dedupe_key = $key ORDER BY id DESC LIMIT 1".map(
      extract).single()

  /** The latest finished (`done`) job with the dedupe key, of no contest (as [[latestByDedupeKey]]):
    * results a running, failed or cancelled job hasn't completed are never read from it.
    */
  def latestDoneByDedupeKey(key: String)(implicit session: DBSession): Option[Job] =
    sql"""SELECT $columns FROM job WHERE contest_id IS NULL AND dedupe_key = $key AND status = ${JobStatus.Done}
          ORDER BY id DESC LIMIT 1""".map(extract).single()

  /** The contest's jobs of these kinds, the newest first, at most `limit` (the contest index). */
  def ofContest(contestId: Long, kinds: Seq[String], limit: Int)(implicit session: DBSession): Seq[Job] =
    if (kinds.isEmpty || limit <= 0) Nil
    else
      sql"SELECT $columns FROM job WHERE contest_id = $contestId AND kind IN ($kinds) ORDER BY id DESC LIMIT $limit"
        .map(extract)
        .list()

  /** Whether a job of these kinds is queued or running in the contest (the contest index). */
  def activeInContest(contestId: Long, kinds: Seq[String])(implicit session: DBSession): Boolean =
    kinds.nonEmpty &&
      sql"""SELECT EXISTS(SELECT 1 FROM job WHERE contest_id = $contestId AND kind IN ($kinds)
              AND status IN (${JobStatus.active.toSeq}))""".map(_.boolean(1)).single().contains(true)

  /** The jobs created or finished in the last `hours`, or still queued or running, the newest
    * first, at most `limit` (support diagnostics, `RecentActivity`).
    */
  def recent(hours: Int, limit: Int)(implicit session: DBSession): Seq[Job] =
    sql"""SELECT $columns FROM job
          WHERE created_at >= NOW(3) - INTERVAL $hours HOUR OR finished_at >= NOW(3) - INTERVAL $hours HOUR
             OR status IN (${JobStatus.active.toSeq})
          ORDER BY id DESC LIMIT $limit"""
      .map(extract)
      .list()

  def activeOfKind(kind: String)(implicit session: DBSession): Seq[Job] =
    sql"SELECT $columns FROM job WHERE status IN (${JobStatus.active.toSeq}) AND kind = $kind ORDER BY id"
      .map(extract)
      .list()

  /** Jobs this instance may claim: queued ones, and running ones whose lease (heartbeat)
    * has expired, e.g. after the instance running them crashed.
    * @param contests only these contests' jobs (a spec's scheduler beside other specs); None, every job's
    */
  def claimable(kinds: Seq[String], leaseSeconds: Long, limit: Int, contests: Option[Set[Long]] = None)(implicit
      session: DBSession
  ): Seq[Long] =
    if (kinds.isEmpty || contests.exists(_.isEmpty)) Nil
    else {
      val ofContests = contests.fold(sqls"")(ids => sqls"AND contest_id IN (${ids.toSeq})")
      sql"""SELECT id FROM job WHERE kind IN ($kinds) $ofContests AND (status = ${JobStatus.Queued}
              OR (status = ${JobStatus.Running}
                  AND (heartbeat_at IS NULL OR heartbeat_at < NOW(3) - INTERVAL $leaseSeconds SECOND)))
            ORDER BY id LIMIT $limit"""
        .map(_.long(1))
        .list()
    }

  /** Takes the job for `owner` if it is still claimable: true if this call got it. A running
    * job whose lease expired is taken over only while it has had fewer than `maxAttempts`
    * claims (since its last Retry): one whose runs keep ending without an outcome (a step
    * that ends the JVM, or a crash it can't record) is given up instead, see [[lockExhausted]].
    */
  def claim(id: Long, owner: String, leaseSeconds: Long, maxAttempts: Int)(implicit session: DBSession): Boolean =
    sql"""UPDATE job SET status = ${JobStatus.Running}, owner = $owner, heartbeat_at = NOW(3),
                         started_at = COALESCE(started_at, NOW(3)), attempts = attempts + 1, updated_at = NOW(3)
          WHERE id = $id AND (status = ${JobStatus.Queued}
            OR (status = ${JobStatus.Running} AND attempts < $maxAttempts
                AND (heartbeat_at IS NULL OR heartbeat_at < NOW(3) - INTERVAL $leaseSeconds SECOND)))"""
      .update() == 1

  /** The job's row, locked, if it is running with an expired lease and has had `maxAttempts`
    * claims or more: its runs never recorded an outcome, so it is to be failed, not claimed.
    */
  def lockExhausted(id: Long, leaseSeconds: Long, maxAttempts: Int)(implicit session: DBSession): Option[Job] =
    sql"""SELECT $columns FROM job WHERE id = $id AND status = ${JobStatus.Running} AND attempts >= $maxAttempts
            AND (heartbeat_at IS NULL OR heartbeat_at < NOW(3) - INTERVAL $leaseSeconds SECOND)
          FOR UPDATE"""
      .map(extract)
      .single()

  /** Renews the lease of the jobs `owner` runs and still holds: one it dropped (after a
    * crash it couldn't record) is taken over when its lease expires.
    */
  def heartbeat(owner: String, ids: Seq[Long])(implicit session: DBSession): Int =
    if (ids.isEmpty) 0
    else
      sql"""UPDATE job SET heartbeat_at = NOW(3)
            WHERE owner = $owner AND status = ${JobStatus.Running} AND id IN ($ids)"""
        .update()

  /** Hands `owner`'s running jobs that it still holds (`heldIds`) back to the queue (a
    * graceful shutdown): another instance, or this one restarted, takes them at once instead of
    * after the lease. The claim that ends this way is taken back from `attempts`: a run handed
    * back on a deploy ended with an outcome, so it doesn't count toward `jobs.maxAttempts`. A
    * job it owns but dropped (a crash it couldn't record) is left to its lease: that claim
    * counts.
    */
  def requeueOwned(owner: String, heldIds: Seq[Long])(implicit session: DBSession): Int =
    if (heldIds.isEmpty) 0
    else
      sql"""UPDATE job SET status = ${JobStatus.Queued}, owner = NULL, updated_at = NOW(3),
                           attempts = GREATEST(attempts - 1, 0)
            WHERE owner = $owner AND status = ${JobStatus.Running} AND id IN ($heldIds)"""
        .update()

  /** Writes a step's outcome: the new state and progress, and the status.
    * @param giveBackClaim the owner recorded this outcome (a failure): its claim is taken back
    *                      from `attempts`, as only runs that ended without recording anything
    *                      count toward `jobs.maxAttempts`
    */
  def update(
      id: Long,
      status: String,
      state: JsObject,
      progress: Progress,
      error: Option[String],
      giveBackClaim: Boolean = false
  )(implicit session: DBSession): Unit = {
    val terminal = !JobStatus.active.contains(status)
    sql"""UPDATE job SET status = $status, state = ${Json.stringify(state)},
                         progress_done = ${progress.done}, progress_total = ${progress.total},
                         progress_unit = COALESCE(${progress.unit}, progress_unit),
                         error = $error, updated_at = NOW(3), heartbeat_at = NOW(3),
                         finished_at = IF($terminal, NOW(3), NULL),
                         owner = IF($terminal, NULL, owner),
                         attempts = IF($giveBackClaim, GREATEST(attempts - 1, 0), attempts)
          WHERE id = $id"""
      .update()
  }

  /** The job's state alone, its row locked by the caller: what adds to the work of an active job without a step of
    * its own (a prefetch asked again while under way, [[services.ThumbPrefetchHandler.request]]).
    */
  def updateState(id: Long, state: JsObject)(implicit session: DBSession): Unit = {
    sql"UPDATE job SET state = ${Json.stringify(state)}, updated_at = NOW(3) WHERE id = $id".update()
    ()
  }

  /** A failed job queued again (Retry): `owner` claims it at once in inline mode. With
    * `resetAttempts` (the user's explicit Retry) the claims count from zero again, so it gets
    * the whole `jobs.maxAttempts`; an implicit resume keeps the count.
    */
  def requeue(id: Long, state: JsObject, owner: Option[String], resetAttempts: Boolean)(implicit
      session: DBSession
  ): Unit = {
    val status = if (owner.isDefined) JobStatus.Running else JobStatus.Queued
    sql"""UPDATE job SET status = $status, state = ${Json.stringify(state)}, error = NULL,
                         finished_at = NULL, owner = $owner, updated_at = NOW(3),
                         heartbeat_at = IF($owner IS NULL, NULL, NOW(3)),
                         attempts = IF($resetAttempts, 0, attempts) + IF($owner IS NULL, 0, 1)
          WHERE id = $id"""
      .update()
  }

  /** How many queued jobs are ahead of this one. */
  def queuePosition(id: Long)(implicit session: DBSession): Int =
    sql"SELECT COUNT(*) FROM job WHERE status = ${JobStatus.Queued} AND id < $id"
      .map(_.int(1))
      .single()
      .getOrElse(0)
}
