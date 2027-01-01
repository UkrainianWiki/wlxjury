package services.jobs

import scalikejdbc._
import testkit.ScopedDbSpec

import java.util.concurrent.atomic.AtomicInteger

/** A step's follow-up job (StepResult.Done.followUp, P3: a round's distribute after its fill): queued
  * in the step's transaction once the job is done, its onFollowUpQueued run with it; when another
  * job holds its key, not queued and onFollowUpQueued not run, the job still done.
  *
  * Each example's jobs are of a contest of its own (the id the database assigns), under dedupe keys of that contest,
  * and read by it; its handlers' counts are its own.
  */
class JobFollowUpSpec extends ScopedDbSpec {

  /** The example's handlers and inline scheduler: the first job's follow-up is queued under `follow:<contest>`. */
  private class Jobs {
    val queuedCallbacks = new AtomicInteger()
    val followUpsRun = new AtomicInteger()

    private val first = new JobHandler {
      val kind = "first"
      def step(job: Job, ctx: StepContext): StepResult =
        StepResult.Done(job.state, Progress(),
          Some(NewJob(kind = "second", contestId = job.contestId, dedupeKey = job.contestId.map(c => s"follow:$c"))),
          onFollowUpQueued = (_, _) => { queuedCallbacks.incrementAndGet(); () })
    }

    private val second = new JobHandler {
      val kind = "second"
      def step(job: Job, ctx: StepContext): StepResult = {
        followUpsRun.incrementAndGet(); StepResult.Done(job.state, Progress())
      }
    }

    val scheduler = new JobScheduler(Seq(first, second), JobScheduler.Settings(mode = JobScheduler.Mode.Inline))

    /** Queues and runs the contest's first job. */
    def runFirst(contest: Long): Unit = {
      val job = DB.localTx(implicit s =>
        scheduler.enqueue(NewJob(kind = "first", contestId = Some(contest), dedupeKey = Some(s"first:$contest"))))
      scheduler.started(job.toOption.get.id)
    }
  }

  private def kinds(contest: Long): List[(String, String)] =
    sql"SELECT kind, status FROM job WHERE contest_id = $contest ORDER BY id"
      .map(rs => rs.string(1) -> rs.string(2)).list()

  "a follow-up job" should {

    "be queued as its job ends, its callback run, and run" in {
      val c = newContest().getId
      val jobs = new Jobs
      jobs.runFirst(c)
      (kinds(c) === List("first" -> JobStatus.Done, "second" -> JobStatus.Done)) and
        (jobs.queuedCallbacks.get === 1) and (jobs.followUpsRun.get === 1)
    }

    "not be queued while another job holds its key: no callback, the job still done" in {
      val c = newContest().getId
      val jobs = new Jobs
      sql"""INSERT INTO job (kind, contest_id, dedupe_key, status, params, state)
        VALUES ('second', $c, ${s"follow:$c"}, 'queued', '{}', '{}')""".update()
      jobs.runFirst(c)
      (kinds(c) === List("second" -> JobStatus.Queued, "first" -> JobStatus.Done)) and
        (jobs.queuedCallbacks.get === 0) and (jobs.followUpsRun.get === 0)
    }
  }
}
