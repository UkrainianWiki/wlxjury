package services.distribution

import db.scalikejdbc._
import org.intracer.wmua.cmd.DistributeImages
import org.intracer.wmua.{ContestJury, Image}
import org.specs2.mutable.Specification
import org.specs2.specification.{BeforeAll, BeforeEach}
import scalikejdbc._
import services.jobs.{Job, JobError, JobJdbc, JobScheduler, JobStatus, StepContext, StepResult}
import services.{RoundService, TestRoundServices}

/** The distribute's end check (phase "complete": no file of the round is left without votes) and a writer that
  * leaves a file of the round without votes between two of the job's steps. Each step is a transaction of its own
  * under the round's lock, so such a writer is never inside a step, but it may commit between two.
  *
  * The check goes over the round once more for a file found after its windows (a file restored on Commons below
  * the cursor), and fails `job.error.distribute.left` (the round, the files left) when one is left after that
  * pass too. Its top-up ("Also give out the files waiting for a juror") ends the same way, with
  * `job.error.distribute.waiting`. No production writer takes a file's votes and leaves its row `in` beside a running distribution (the
  * jobs that may leave a file without votes hold the round's dedupe key, as a distribution does); the test-only ones
  * do ([[TestVoteWrites]]), and the stress harness runs them beside the distributions
  * (`db.stress.WritePathStress`: its `distribute_new` and `distribute_list` failures on the round of `set_round`
  * and `remove_unrated`).
  */
class DistributeEndCheckSpec extends Specification with TestDb with BeforeAll with BeforeEach {

  sequential

  override def beforeAll(): Unit = SharedTestDb.init()
  override protected def before: Any = SharedTestDb.truncateAll()

  /** A handler whose end checks can be preceded by another writer's transaction. */
  private class Between extends RoundDistributionHandler(new DistributeImages(ImageJdbc), TestRoundServices.config(4),
        TestRoundServices.emptyCommons) {

    /** Run in order, one before each step in phase "complete", before the step takes the round's lock: each commits
      * on its own connection, as a writer between two steps does.
      */
    @volatile var beforeEndCheck: List[() => Unit] = Nil
    val endChecks = new java.util.concurrent.atomic.AtomicInteger()

    /** Run before the n-th step in phase "topup" (from 1), as [[beforeEndCheck]]. */
    @volatile var beforeTopUp: Map[Int, () => Unit] = Map.empty
    val topUps = new java.util.concurrent.atomic.AtomicInteger()

    override def step(job: Job, ctx: StepContext): StepResult = {
      val phase = RoundDistributionHandler.stateOf(job).phase
      if (phase == RoundDistributionHandler.Phase.Complete) {
        endChecks.incrementAndGet()
        beforeEndCheck match {
          case first :: rest => beforeEndCheck = rest; first()
          case Nil           => ()
        }
      }
      if (phase == RoundDistributionHandler.Phase.TopUp) beforeTopUp.get(topUps.incrementAndGet()).foreach(_())
      super.step(job, ctx)
    }
  }

  /** Images 1..6 in the contest's category, three jurors, a round with two jurors per file, given out. */
  private def distributed(): (Between, JobScheduler, RoundService, Long) = {
    implicit val contest: ContestJury = createContests(10).head
    val imgs = (1L to 6L).map(i => Image(i, s"File:Image$i.jpg", None, None, 1000, 800, Some(s"14-101-$i")))
    imageDao.batchInsert(imgs)
    CategoryLinkJdbc.addToCategory(contestDao.findById(contest.getId).get.categoryId.get, imgs)
    val jurors = createUsers("jury", 1, 2, 3).sortBy(_.getId)
    val h = new Between
    val scheduler = TestRoundServices.inlineScheduler(h)
    val service = new RoundService(Round, scheduler, h)
    val r = service.createNewRound(Round(None, 0, Some("R"), contest.getId, distribution = 2, active = true),
      jurors.map(_.getId)).getId
    h.endChecks.set(0) // the creation's own
    (h, scheduler, service, r)
  }

  private def job(roundId: Long): Job =
    JobJdbc.latestBySubjects(RoundDistributionHandler.Kind, RoundDistributionHandler.SubjectType, Seq(roundId)).get(roundId).get

  private def votesOf(roundId: Long, pageId: Long): Int = VoteJdbc.byRound(roundId).count(_.pageId == pageId)

  /** Takes one of the file's two vote rows, as a writer of the round does (its lock, then its row's sync): the
    * file waits for a juror.
    */
  private def makeWaiting(roundId: Long, pageId: Long): Unit = DB.localTx { implicit s =>
    RoundWrites.lock(Seq(roundId))
    val newest = sql"SELECT MAX(id) FROM vote WHERE round_id = $roundId AND page_id = $pageId".map(_.long(1)).single()
    sql"DELETE FROM vote WHERE id = $newest".update()
    RoundImageJdbc.syncPairs(Seq(roundId -> pageId))
  }

  /** Each of the round's six files with its two jurors, none twice. */
  private def givenOnce(roundId: Long) = {
    val votes = VoteJdbc.byRound(roundId)
    (votes.groupBy(_.pageId).map { case (p, vs) => p -> vs.size } === (1L to 6L).map(_ -> 2).toMap) and
      (votes.map(v => v.pageId -> v.juryId).distinct.size === votes.size)
  }

  "a distribute's end check" should {

    "go over the round once more when a writer left a file without votes before it, and pass" in {
      val (h, _, service, r) = distributed()
      h.beforeEndCheck = List(() => TestVoteWrites.removeImage(1L, r))
      service.distributeNewImages(r)
      val done = job(r)
      (done.status === JobStatus.Done) and (RoundDistributionHandler.distributeMode(done) must beTrue) and
        (RoundDistributionHandler.stateOf(done).rescanned must beTrue) and (h.endChecks.get === 2) and
        givenOnce(r) and (RoundImageJdbc.undistributedCount(r) === 0L) and
        (RoundImageInvariants.violations(r) must beEmpty)
    }

    "fail its count check when a writer leaves another file without votes after that pass, between two steps; " +
      "its Retry gives the file out" in {
      val (h, scheduler, service, r) = distributed()
      // each takes the round's lock, deletes a file's votes and keeps its row `in`, and commits before the step
      // that checks takes the round's lock
      h.beforeEndCheck = List(() => TestVoteWrites.removeImage(1L, r), () => TestVoteWrites.removeImage(2L, r))
      val failure = service.distributeNewImages(r) must throwA[RoundService.RoundDistributionFailed]
      val failed = job(r)
      val checks = h.endChecks.get
      val left = (votesOf(r, 1L), votesOf(r, 2L), RoundImageJdbc.undistributedCount(r), RoundImageJdbc.countIn(r))
      val open = Round.findById(r).map(_.openToJurors)
      // nothing is lost: the file kept its row, and the Retry the message asks for gives it out
      val retried = scheduler.retry(failed.id)
      scheduler.started(failed.id)
      failure and (retried must beRight) and (failed.status === JobStatus.Failed) and (RoundDistributionHandler.distributeMode(failed) must beTrue) and
        (RoundDistributionHandler.stateOf(failed).phase === RoundDistributionHandler.Phase.Complete) and
        (failed.failure must beSome(JobError(JobError.DistributeLeftKey, Seq(r.toString, "1")))) and
        (checks === 2) and (left === ((2, 0, 1L, 6L))) and (open must beSome(true)) and
        (JobJdbc.findById(failed.id).map(_.status) === Some(JobStatus.Done)) and givenOnce(r) and
        (RoundImageJdbc.undistributedCount(r) === 0L) and (RoundImageInvariants.violations(r) must beEmpty)
    }
  }

  "a distribute's top-up" should {

    "fail its own check when a writer leaves a file waiting for a juror behind its cursor in its first pass and " +
      "again in its second; its Retry gives the file its juror" in {
      val (h, scheduler, service, r) = distributed()
      makeWaiting(r, 3L)
      // the top-up's steps: 1 gives file 3 its juror; before 2 (no window left) file 1 waits: once more over the
      // round; 3 gives file 1 its juror; before 4 (no window left after file 1) file 1 waits again
      h.beforeTopUp = Map(2 -> (() => makeWaiting(r, 1L)), 4 -> (() => makeWaiting(r, 1L)))
      service.distributeNewFiles(r, newFiles = false, topUpWaiting = true)
      val failed = job(r)
      val steps = h.topUps.get
      val left = (votesOf(r, 1L), votesOf(r, 3L), RoundReassign.waitingCount(Round.findById(r).get))
      val retried = scheduler.retry(failed.id)
      scheduler.started(failed.id)
      (failed.status === JobStatus.Failed) and (RoundDistributionHandler.topUpWaiting(failed) must beTrue) and
        (RoundDistributionHandler.stateOf(failed).phase === RoundDistributionHandler.Phase.TopUp) and
        (failed.failure must beSome(JobError(JobError.DistributeWaitingKey, Seq(r.toString, "1")))) and
        (steps === 4) and (left === ((1, 2, Some(1L)))) and (retried must beRight) and
        (JobJdbc.findById(failed.id).map(_.status) === Some(JobStatus.Done)) and givenOnce(r) and
        (RoundImageInvariants.violations(r) must beEmpty)
    }
  }
}
