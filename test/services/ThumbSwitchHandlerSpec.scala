package services

import db.scalikejdbc.{ContestJuryJdbc, User}
import org.intracer.wmua.{Image, ThumbSizes}
import org.specs2.specification.AfterAll
import play.api.libs.json.Json
import scalikejdbc._
import services.LocalImageCacheService.{FillCounts, SwitchCost}
import services.jobs._
import testkit.{ScopedDbSpec, TestData, Unique}

import java.time.Instant
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._

/** The job of "Switch to standard sizes" ([[ThumbSwitchHandler]]) over a local Wikimedia ([[FakeWikimedia]]), run by
  * a scheduler of its own, inline: each file's standard set filled, scaled from a cached width wide enough else
  * downloaded, a file's failure counted, and the contest flipped once its last files are done, its cached scheme
  * dropped after the commit; nothing flipped before, nor for a contest gone. And what it costs, told before.
  *
  * The files are 800 × 600: their standard set 250, 330 and 500 px wide ([[LocalImageCacheService.filledWidths]]),
  * 187, 247 and 375 high; their legacy widths include 666, wide enough to scale it from.
  */
class ThumbSwitchHandlerSpec extends ScopedDbSpec with FakeWikimedia with AfterAll {

  override def afterAll(): Unit = stopWikimedia()

  private val standard = Seq(250, 330, 500)

  /** A contest of the files named `names` (`New_…` served, `Error_…` failing), each name the example's own, with
    * its admin.
    */
  private def contestOf(names: String*): (Long, User, Seq[Image]) = {
    val contest = TestData.insertContest("Wiki Loves Earth", 2026, s"Ukraine ${Unique.tag()}")
    val tag = Unique.tag()
    val images = Unique.pageIds(names.size).zip(names).map { case (id, name) => commonsImage(id, s"${name}_$tag") }
    TestData.addContestFiles(contest.getId, images)
    val admin = TestData.createAccount(User("Admin", Unique.email("admin"), None, Set(User.ADMIN_ROLE),
      contestId = contest.id))
    (contest.getId, admin, images)
  }

  /** The contest's switch run to its end by a scheduler of its own, inline, two files a step: the job as it ended. */
  private def switched(cache: LocalImageCacheService, contestId: Long, by: User): Job = {
    val scheduler = new JobScheduler(Seq(new ThumbSwitchHandler(cache, 2, 30.seconds)),
      JobScheduler.Settings(mode = JobScheduler.Mode.Inline))
    val job = scheduler.enqueue(ThumbSwitchHandler.newJob(contestId, by.getId)).toOption.get
    scheduler.started(job.id)
    scheduler.current(job)
  }

  private def stored(contestId: Long) =
    sql"SELECT thumb_sizes FROM contest_jury WHERE id = $contestId".map(_.string(1)).single()

  /** The requests for `image`'s file: its name in a path has underscores where its title has spaces. */
  private def asked(image: Image) =
    wikimediaRequests.asScala.count(_.contains(image.title.stripPrefix("File:").replace(' ', '_')))

  "a switch to the standard sizes" should {

    "fill each file's standard set, scaled from a cached width wide enough else downloaded, then flip the contest" in {
      val cache = new LocalImageCacheService(thumbsConfig(), system)
      val (contestId, admin, Seq(cached, first, second)) = contestOf("New_cached", "New_first", "New_second")
      FakeWikimedia.placeCached(cache, cached, 666)
      // read, and so kept, before the switch: the flip drops it once committed
      val before = ContestJuryJdbc.thumbSizes(contestId)
      val job = switched(cache, contestId, admin)
      val state = ThumbSwitchHandler.stateOf(job)
      (before === ThumbSizes.Legacy) and (job.isDone must beTrue) and
        ((state.done, state.total, state.scaled, state.downloaded, state.failed) === ((3L, Some(3L), 1L, 2L, 0L))) and
        (ContestJuryJdbc.thumbSizes(contestId) === ThumbSizes.Standard) and
        (Seq(cached, first, second).map(cache.allSizesCached(_, ThumbSizes.Standard)) === Seq(true, true, true)) and
        (asked(cached) === 0) and (asked(first) must beGreaterThan(0))
    }

    "count a file it can't fill, and flip the contest all the same" in {
      val cache = new LocalImageCacheService(thumbsConfig(), system)
      val (contestId, admin, Seq(_, failing)) = contestOf("New_served", "Error_failing")
      val job = switched(cache, contestId, admin)
      val state = ThumbSwitchHandler.stateOf(job)
      (job.isDone must beTrue) and ((state.downloaded, state.failed) === ((1L, 1L))) and
        (cache.allSizesCached(failing, ThumbSizes.Standard) must beFalse) and (stored(contestId) must beSome("standard"))
    }

    "flip nothing before its last files, nor for a contest that is gone" in {
      val cache = new LocalImageCacheService(thumbsConfig(), system)
      val handler = new ThumbSwitchHandler(cache, 2, 30.seconds)
      val (contestId, _, _) = contestOf("New_one")
      def job(contest: Option[Long]) = Job(0L, ThumbSwitchHandler.Kind, contest, None, None, None, JobStatus.Running,
        Json.obj(), Json.toJsObject(ThumbSwitchState()), None, None, None, None, 0, None, None, Instant.now(), None,
        None, None, None)
      def write(contest: Option[Long], chunk: ThumbSwitchChunk) =
        DB.localTx(tx => handler.write(job(contest), chunk, new StepContext(tx)))
      val more = write(Some(contestId), ThumbSwitchChunk(2, FillCounts(scaled = 2), 10L, last = false, Some(4L)))
      val gone = write(Some(contestId), ThumbSwitchChunk(0, FillCounts(), 0L, last = true, None, found = false))
      (more must beAnInstanceOf[StepResult.Continue]) and
        (ThumbSwitchHandler.stateOf(job(Some(contestId)).copy(state = more.state)).cursor === 10L) and
        (gone must beAnInstanceOf[StepResult.Failed]) and (stored(contestId) must beSome("legacy"))
    }

    "tell what it costs before it starts: the files to fill, those downloaded, and the bytes they add" in {
      val cache = new LocalImageCacheService(thumbsConfig(), system)
      val (_, _, images @ Seq(scaled, _, filled)) = contestOf("New_scaled", "New_downloaded", "New_filled")
      FakeWikimedia.placeCached(cache, scaled, 666)
      standard.foreach(FakeWikimedia.placeCached(cache, filled, _))
      // two files' standard sets, 250 × 187 + 330 × 247 + 500 × 375 = 315,760 px each, at a quarter byte a pixel
      cache.switchCost(images) must beSome(SwitchCost(files = 2, downloads = 1, bytes = 157880L))
    }
  }

}
