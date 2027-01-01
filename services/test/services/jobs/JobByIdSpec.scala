package services.jobs

import play.api.libs.json.Json
import scalikejdbc._
import testkit.{ScopedDbSpec, Unique}

import java.util.concurrent.CopyOnWriteArrayList
import scala.jdk.CollectionConverters._

/** [[JobById]]: a spec's own job run by its id through a scheduler that is never started, the claim and steps of the
  * scheduler's own code, and no other job touched (testing practices §2.7). Each example's jobs are of a kind of its
  * own, so no other spec's job is one of them.
  */
class JobByIdSpec extends ScopedDbSpec {

  /** Counts to `params.steps`, one per step; records the jobs whose steps ran. */
  private class Steps(val kind: String) extends JobHandler {
    val ran = new CopyOnWriteArrayList[Long]()
    def step(job: Job, ctx: StepContext): StepResult = {
      ran.add(job.id)
      val done = (job.state \ "done").asOpt[Int].getOrElse(0) + 1
      val steps = (job.params \ "steps").as[Int]
      val progress = Progress(Some(done.toLong), Some(steps.toLong), Some("steps"))
      if (done >= steps) StepResult.Done(Json.obj("done" -> done), progress)
      else StepResult.Continue(Json.obj("done" -> done), progress)
    }
  }

  private def kind() = s"by-id${Unique.tag()}"

  /** A scheduler in the background mode, never started. */
  private def idle(h: JobHandler) = new JobScheduler(Seq(h), JobScheduler.Settings())

  private def enqueue(scheduler: JobScheduler, h: Steps, steps: Int): Job =
    DB.localTx(implicit s => scheduler.enqueue(NewJob(h.kind, params = Json.obj("steps" -> steps))))
      .fold(identity, identity)

  private def job(id: Long) = JobJdbc.findById(id).get

  "a job run by its id" should {

    "be claimed and run to its end, the other queued job of its kind left queued, with no owner" in {
      val h = new Steps(kind())
      val scheduler = idle(h)
      val (mine, other) = (enqueue(scheduler, h, steps = 3), enqueue(scheduler, h, steps = 2))
      (mine.status === JobStatus.Queued) and (mine.owner must beNone) and {
        val done = JobById.run(scheduler, mine.id)
        (done.status === JobStatus.Done) and (done.progressDone === Some(3L)) and (done.attempts === 1) and
          (h.ran.asScala.toSeq === Seq(mine.id, mine.id, mine.id)) and
          (job(other.id).status === JobStatus.Queued) and (job(other.id).owner must beNone)
      }
    }

    "stop between its steps when cancelled: no step after the cancel" in {
      val h = new Steps(kind())
      val scheduler = idle(h)
      val queued = enqueue(scheduler, h, steps = 5)
      (JobById.claim(scheduler, queued.id) must beTrue) and (JobById.step(scheduler, queued.id) must beTrue) and
        (scheduler.cancel(queued.id).map(_.status) must beSome(JobStatus.Cancelled)) and
        (JobById.step(scheduler, queued.id) must beFalse) and
        (h.ran.size === 1) and (job(queued.id).progressDone === Some(1L))
    }

    "take over a running job whose lease expired, but not a live one" in {
      val h = new Steps(kind())
      val scheduler = idle(h)
      val (stale, live) = (enqueue(scheduler, h, steps = 1), enqueue(scheduler, h, steps = 1))
      // both claimed by an instance that is gone; only the first one's heartbeat is older than the lease
      Seq(stale, live).foreach(j => JobJdbc.claim(j.id, "gone", 60, 5))
      sql"UPDATE job SET heartbeat_at = NOW(3) - INTERVAL 5 MINUTE WHERE id = ${stale.id}".update()
      val taken = JobById.run(scheduler, stale.id)
      (taken.status === JobStatus.Done) and (taken.attempts === 2) and
        (JobById.claim(scheduler, live.id) must beFalse) and
        (job(live.id).owner must beSome("gone")) and (h.ran.asScala.toSeq === Seq(stale.id))
    }

    "leave a job of a kind it has no handler for as it is, as its poll leaves it" in {
      val (mine, others) = (new Steps(kind()), new Steps(kind()))
      val queued = enqueue(idle(others), others, steps = 1)
      (JobById.claim(idle(mine), queued.id) must beFalse) and (job(queued.id).status === JobStatus.Queued) and
        (job(queued.id).owner must beNone) and (others.ran.isEmpty must beTrue)
    }

    "be refused for an inline scheduler, which runs its jobs when they are started" in {
      // a started one is refused too: JobSchedulerSpec's, which may start a scheduler (the serial group)
      val h = new Steps(kind())
      val `inline` = new JobScheduler(Seq(h), JobScheduler.Settings(mode = JobScheduler.Mode.Inline))
      JobById.claim(`inline`, Unique.next()) must throwA[IllegalArgumentException]
    }
  }
}
