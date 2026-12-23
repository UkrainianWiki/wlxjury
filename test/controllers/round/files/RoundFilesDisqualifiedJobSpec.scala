package controllers
package round.files

import db.scalikejdbc._
import play.api.Configuration
import play.api.inject.bind
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import services.distribution.RoundConflictsHandler
import services.jobs.{Job, JobScheduler, JobStatus, StepContext, StepResult}
import testkit.{AppDbSpec, CleanTablesEachExample, RoundPhaseFixtures, SerialGroup, TestData}

import java.util.concurrent.{CountDownLatch, TimeUnit}
import javax.inject.Inject

/** Part 3 of docs/plans/2026-12-06-disqualify-open-round.md, task 8: the tab's Disqualify on an open round, with the
  * jobs in the background as in production (the POST's transaction queues the job; a worker of the scheduler takes it
  * after the commit and runs its steps, "pause" first), the worker held after the pause's commit ([[CoiPauseLatch]])
  * while the spec looks at the round. On an app of its own, whose scheduler polls the whole job table. The tab's other
  * examples are [[RoundFilesDisqualifiedSpec]]'s.
  */
class RoundFilesDisqualifiedJobSpec extends AppDbSpec with RoundPhaseFixtures with RoundFilesDisqualifiedFixture
    with SerialGroup with CleanTablesEachExample {
  override protected def serialReason: String =
    "builds and stops a Play app of its own, whose scheduler takes every queued job, and runs its work on threads of its own"

  override protected def cleanTablesReason: String =
    "its scheduler takes every queued job of the database: other examples' queued jobs would run before its own"

  "the tab's Disqualify on an open round, jobs in the background (part 3) [J-29]" should {

    "queue only in the request; once the job's pause has committed, show its juror the paused page and answer a vote round_paused, writing nothing; then open again, the files disqualified with their votes aside" in {
      CoiPauseLatch.reset()
      testDbAppWith(bind[RoundConflictsHandler].to[CoiPauseLatch]) { app =>
        implicit val fx: Fx = setUp()
        val round = fx.round
        val r = round.getId
        val juror = idOf(fx.email("juror"))
        TestData.addRoundUsers(round, Seq(RoundUser(r, juror, "jury", active = true)))
        TestData.setRoundActive(r, active = true)
        val scheduler = app.injector.instanceOf[JobScheduler]
        try {
          val result = post(app, Some(fx.email("admin")), disqualify(r), boardPerson)
          val code = status(result)
          val paused = CoiPauseLatch.paused.await(30, TimeUnit.SECONDS)
          val jobs = conflictJobs(r)
          val gallery = contentAsString(get(app, fx.email("juror"), s"/gallery/round/$r/user/$juror/page/1"))
          val vote = route(app,
            FakeRequest(POST, s"/rate/round/$r/pageid/${fx.p(3)}/select/1?rates=${round.rates.id}")
              .withSession(Secured.UserName -> fx.email("juror"), Secured.CurrentContestId -> fx.contestId.toString)
              .withHeaders("X-Requested-With" -> "XMLHttpRequest").withCSRFToken)
            .get
          val voteAnswer = (status(vote), contentAsString(vote))
          val during = (Round.isPaused(r), Round.findById(r).map(x => (x.active, x.freezeCount)), disqualified(round),
            VoteJdbc.findBy(fx.p(3), juror, r).map(_.rate))
          CoiPauseLatch.release.countDown()
          val done = jobs.map(j => scheduler.await(j.id).status)
          (code === SEE_OTHER) and (paused must beTrue) and (jobs.size === 1) and
            (gallery must contain("id=\"round-paused\"")) and
            (voteAnswer._1 === CONFLICT) and (voteAnswer._2 must contain("round_paused")) and
            (during === ((true, Some((false, 1)), Nil, Some(3)))) and
            (done === Seq(JobStatus.Done)) and
            (Round.findById(r).map(x => (x.active, x.freezeCount)) must beSome((true, 0))) and
            (disqualified(round) === Seq(fx.p(1), fx.p(2))) and (voted(round) === Set(fx.p(3))) and
            (RoundImageInvariants.violations(r) must beEmpty)
        } finally CoiPauseLatch.release.countDown()
      }(Map("jobs.mode" -> "background", "jobs.pollInterval" -> "100 milliseconds"))
    }
  }
}

/** The conflicts job with its worker held after the commit of its "pause" (jobs in the background), until the spec
  * releases it: the round as its jurors meet it while the job holds it open.
  */
class CoiPauseLatch @Inject() (config: Configuration)
    extends RoundConflictsHandler(config) {
  override def step(job: Job, ctx: StepContext): StepResult = {
    val result = super.step(job, ctx)
    if (RoundConflictsHandler.stateOf(
        job).phase == RoundConflictsHandler.Phase.Pause)
      result match {
        case _: StepResult.Continue =>
          ctx.afterCommit {
            CoiPauseLatch.paused.countDown()
            CoiPauseLatch.release.await(30, TimeUnit.SECONDS): Unit
          }
        case _ => ()
      }
    result
  }
}

object CoiPauseLatch {
  @volatile var paused = new CountDownLatch(1)
  @volatile var release = new CountDownLatch(1)
  def reset(): Unit = {
    paused = new CountDownLatch(1); release = new CountDownLatch(1)
  }
}
