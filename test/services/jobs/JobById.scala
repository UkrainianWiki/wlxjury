package services.jobs

import db.scalikejdbc.PoolTxRunner

/** Runs one job, by its id, on the caller's thread: a spec's own job through the scheduler's real code (the claim of
  * its poll, then each step as a worker runs it: the handler's preparation or fetch, the step's transaction under the
  * job's row lock, its transient retries, a follow-up queued, the after-commit actions), without the poll that reads
  * every job of the `job` table (testing practices §2.7). For a scheduler in the background mode that is never started
  * (`JobScheduler.Settings()`, no `start()`): its `enqueue` leaves the job queued, with no owner, and its `started` only
  * wakes a poll that doesn't run, so nothing but this runs the job. An inline scheduler runs its jobs in `started`
  * already; a started one would hold no heartbeat for a job claimed here (it isn't one of its held jobs), and its poll
  * would take the job over once the lease ran out. Both are refused.
  *
  * A follow-up a step queues (a distribution's fill queues its distribute) stays queued too: nothing wakes a poll, so
  * the spec runs it by its id itself.
  *
  * In the scheduler's package for its `runStep`, `giveUpIfExhausted` and `isStarted` (package-private; `isStarted`
  * is there for this alone): production never runs a job this way.
  */
object JobById {

  /** Claims the job for `scheduler` as its poll claims it ([[JobJdbc.claim]]): a queued job of a kind it has a handler
    * for, or a running one whose lease expired (its instance died) and that has had fewer than `maxAttempts` claims.
    * A job of a kind it has no handler for is left as it is, as its poll leaves it.
    * @return whether it was claimed; one not claimable because of its attempts is failed, as the poll fails it
    */
  def claim(scheduler: JobScheduler, jobId: Long): Boolean = {
    val settings = scheduler.settings
    require(settings.mode == JobScheduler.Mode.Background, "an inline scheduler runs its jobs when they are started")
    require(!scheduler.isStarted, "a started scheduler's poll would take over a job claimed here once its lease ran out")
    val (handled, claimed) = PoolTxRunner.autoCommit { implicit s =>
      val handled = JobJdbc.findById(jobId).exists(j => scheduler.handler(j.kind).isDefined)
      handled -> (handled && JobJdbc.claim(jobId, scheduler.instanceId, settings.lease.toSeconds, settings.maxAttempts))
    }
    if (handled && !claimed) scheduler.giveUpIfExhausted(jobId)
    claimed
  }

  /** One step of a job `scheduler` has claimed, as one of its workers runs it.
    * @return whether the job has more steps
    */
  def step(scheduler: JobScheduler, jobId: Long): Boolean = scheduler.runStep(jobId)

  /** Claims the job and runs its steps to its end (done, failed, or no longer this scheduler's, as a cancel leaves it).
    * @return the job afterwards
    */
  def run(scheduler: JobScheduler, jobId: Long): Job = {
    if (claim(scheduler, jobId)) while (step(scheduler, jobId)) ()
    PoolTxRunner.read(implicit s => JobJdbc.findById(jobId)).getOrElse(
      throw new NoSuchElementException(s"Job $jobId not found"))
  }
}
