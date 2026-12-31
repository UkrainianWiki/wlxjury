package services
package distribution

import db.scalikejdbc._
import play.api.Configuration
import services.jobs._
import testkit.ScopedDbSpec
import testkit.TestData.{addToContestCategory, newFiles}
import ua.org.wikimedia.wlx.jury.{ContestJury, ScreenProfile, ThumbSizes}

import java.util.concurrent.ConcurrentLinkedQueue
import scala.jdk.CollectionConverters._

/** The jobs that give jurors files queue the paced prefetch of their round's thumbnails ([[ThumbPrefetchHandler]]) as
  * they end, when one of the jurors given files has a screen profile, in a contest at the standard sizes only: a
  * round's distribution (`round_distribution`), a juror's add (also one that counts no file given, as after a Retry
  * that gave again from the start), a reassign and a raise of the jurors per file (`round_rebalance`). Run inline, with
  * a handler of the prefetch's kind that records the jobs it runs.
  */
class ThumbPrefetchHooksSpec extends ScopedDbSpec {

  /** A handler of the prefetch's kind that records the jobs it runs. */
  private class Recording extends JobHandler {
    val kind: String = ThumbPrefetchHandler.Kind
    val ran = new ConcurrentLinkedQueue[ThumbPrefetchParams]()
    def step(job: Job, ctx: StepContext): StepResult = {
      ThumbPrefetchHandler.paramsOf(job).foreach(ran.add)
      StepResult.Done(job.state, Progress())
    }
    def all: Seq[ThumbPrefetchParams] = ran.asScala.toSeq
  }

  /** A contest at `sizes` with `files` files and `jurors` jurors, those of `profiled` (indexes) with a profile, one more
    * juror (`y`, with a profile) outside the round, its admin, and the round created with the jurors, `perFile` jurors
    * a file: distributed inline, the prefetch recorded.
    */
  private def setUp(sizes: ThumbSizes, profiled: Set[Int], perFile: Int = 0, jurors: Int = 3, files: Int = 6)
      : (Round, Seq[User], User, User, Recording, RoundRebalanceService) = {
    implicit val contest: ContestJury = newContest()
    ContestJuryJdbc.setThumbSizes(contest.getId, sizes)
    if (files > 0) addToContestCategory(contest.getId, newFiles(files)(i => s"12-345-$i"))
    val js = createUsers("jury", 1 to jurors).sortBy(_.getId)
    val y = createUsers("jury", 100).head
    val admin = createUsers("admin", 200).head
    (profiled.toSeq.map(js) :+ y).foreach(u => ScreenProfileJdbc.save(u.getId, ScreenProfile(2, "laptop")))
    val recording = new Recording
    val distribution = TestRoundServices.handler()
    val rounds = new RoundService(Round,
      TestRoundServices.inlineScheduler(distribution, recording), distribution, PoolTxRunner)
    val round = rounds.createNewRound(
      Round(None, 0, Some("R"), contest.getId, distribution = perFile, active = true), js.map(_.getId))
    val rebalance = new RoundRebalanceService(
      TestRoundServices.inlineScheduler(new RoundRebalanceHandler(Configuration()), recording)
    )
    (Round.findById(round.getId).get, js, y, admin, recording, rebalance)
  }

  private def queued(outcome: RoundRebalanceService.Outcome): Job = outcome match {
    case RoundRebalanceService.Queued(job) => JobJdbc.findById(job.id).get
    case other                             => throw new IllegalStateException(s"not queued: $other")
  }

  private def signature(service: RoundRebalanceService, round: Round): String = service.preview(round, 0L).signature

  "a round's distribution" should {

    "queue the prefetch of the round when a juror of it has a profile" in {
      val (round, _, _, _, recording, _) = setUp(ThumbSizes.Standard, profiled = Set(0, 2))
      recording.all === Seq(ThumbPrefetchParams(Seq(round.getId)))
    }

    "queue none in a contest at the legacy sizes, nor when no juror has a profile" in {
      val (_, _, _, _, legacy, _) = setUp(ThumbSizes.Legacy, profiled = Set(0, 1, 2))
      val (_, _, _, _, unprofiled, _) = setUp(ThumbSizes.Standard, profiled = Set.empty)
      (legacy.all must beEmpty) and (unprofiled.all must beEmpty)
    }
  }

  "a round_rebalance" should {

    "queue it for an added juror" in {
      val (round, _, y, admin, recording, service) = setUp(ThumbSizes.Standard, profiled = Set.empty)
      val job = queued(service.add(round, y.getId, admin, signature(service, round)))
      (job.status === JobStatus.Done) and (recording.all === Seq(ThumbPrefetchParams(Seq(round.getId))))
    }

    "queue it for an added juror given no file, as after a Retry that gave again from the start" in {
      val (round, _, y, admin, recording, service) = setUp(ThumbSizes.Standard, profiled = Set.empty, files = 0)
      val job = queued(service.add(round, y.getId, admin, signature(service, round)))
      (job.status === JobStatus.Done) and (recording.all === Seq(ThumbPrefetchParams(Seq(round.getId))))
    }

    "queue it for a reassign's receivers" in {
      val (round, js, _, admin, recording, service) = setUp(ThumbSizes.Standard, profiled = Set(1), perFile = 1)
      val before = recording.all
      val job = queued(service.reassign(round, js.head.getId, admin, signature(service, round), Seq(js(1).getId)))
      (job.status === JobStatus.Done) and
        (recording.all.drop(before.size) === Seq(ThumbPrefetchParams(Seq(round.getId))))
    }

    "queue it for the jurors of a round whose jurors per file go up" in {
      val (round, js, _, admin, recording, service) = setUp(ThumbSizes.Standard, profiled = Set(0), perFile = 1)
      val before = recording.all
      val preview = RoundQuorum.preview(round, Some(2))
      val job = queued(service.quorum(round, 1, 2, admin, preview.signature, preview.plan.fold("-")(_.outcome)))
      (job.status === JobStatus.Done) and
        (recording.all.drop(before.size) === Seq(ThumbPrefetchParams(Seq(round.getId))))
    }
  }
}
