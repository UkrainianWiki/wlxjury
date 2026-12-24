package services

import db.scalikejdbc.{ContestJuryJdbc, PoolTxRunner, User}
import org.intracer.wmua.{Image, ThumbSizes}
import org.specs2.specification.AfterAll
import play.api.Configuration
import play.api.libs.json.Json
import scalikejdbc._
import services.LocalImageCacheService.{FillCounts, SwitchCost}
import services.imports.{CommonsFileCheck, FakeCommonsSource, FakeFile}
import services.jobs._
import testkit.{ScopedDbSpec, TestData, Unique}

import java.time.Instant
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._

/** The job of "Switch to standard sizes" ([[ThumbSwitchHandler]]) over a local Wikimedia ([[FakeWikimedia]]), run by
  * a scheduler of its own, inline: each file's standard set filled, scaled from a cached width wide enough else
  * downloaded, a file renamed or deleted on Commons handled as the download job does, another failure counted, and
  * the contest flipped once its last files are done, its cached scheme dropped after the commit; nothing flipped
  * before, nor for a contest gone or a switch cancelled; a fill that outlasts its step stopped. And what it costs,
  * told before.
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

  /** A running job of the switch of `contest`, as the scheduler hands it to a step. */
  private def runningJob(contest: Option[Long]) = Job(0L, ThumbSwitchHandler.Kind, contest, None, None, None,
    JobStatus.Running, Json.obj(), Json.toJsObject(ThumbSwitchState()), None, None, None, None, 0, None, None,
    Instant.now(), None, None, None, None)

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

    "count a file it can't fill, and flip the contest all the same; leave a file of another wiki as it is" in {
      val cache = new LocalImageCacheService(thumbsConfig(), system)
      val (contestId, admin, Seq(_, failing)) = contestOf("New_served", "Error_failing")
      // uploaded to another wiki, not to Commons: not filled, as its cost doesn't count it
      val local = commonsImage(Unique.pageIds(1).head, s"New_local_${Unique.tag()}")
      val other = local.copy(url = local.url.map(_.replace("/commons/", "/uk/")))
      TestData.addContestFiles(contestId, Seq(other))
      val job = switched(cache, contestId, admin)
      val state = ThumbSwitchHandler.stateOf(job)
      (job.isDone must beTrue) and ((state.downloaded, state.failed, state.cached) === ((1L, 1L, 1L))) and
        (asked(other) === 0) and
        (cache.allSizesCached(failing, ThumbSizes.Standard) must beFalse) and (stored(contestId) must beSome("standard"))
    }

    "fill a file renamed or re-uploaded on Commons as it is now and count one deleted there, as the download job does" in {
      // uploaded again 300 px wide: Wikimedia has no 500 px thumbnail of it any more, only its 250 px one
      val (contestId, admin, Seq(old, gone, shrunk)) = contestOf("Old", "Gone", "Shrunk")
      val source = new FakeCommonsSource(Seq(FakeFile(renamed(old, s"New_${Unique.tag()}")),
        FakeFile(shrunk.copy(width = 300, height = 225, size = Some(30000)))))
      val check = new CommonsFileCheck(source, batchWindow = 20.millis)
      val cache = new LocalImageCacheService(thumbsConfig(), system, Some(check))
      val job = try switched(cache, contestId, admin)
      finally check.stop()
      val state = ThumbSwitchHandler.stateOf(job)
      (job.isDone must beTrue) and
        ((state.renamed, state.deleted, state.failed, state.downloaded) === ((1L, 1L, 0L, 1L))) and
        (asked(gone) must beGreaterThan(0))
    }

    "stop its fill when a step outlasts its time, asking Wikimedia nothing more" in {
      // two downloads a second: the 20 files would take 10 s
      val cache = new LocalImageCacheService(
        Configuration("wlxjury.thumbs.rate-per-second" -> 2).withFallback(thumbsConfig()), system)
      val (contestId, _, images) = contestOf((1 to 20).map(n => s"New_slow$n"): _*)
      val handler = new ThumbSwitchHandler(cache, 50, 300.millis)
      def requests = images.map(asked).sum
      val timedOut = handler.fetch(runningJob(Some(contestId))) must throwA[TimeoutException]
      Thread.sleep(200) // a download in flight at the stop lands
      val atStop = requests
      Thread.sleep(1500) // three more downloads, were the fill not stopped
      timedOut and (atStop must beLessThan(images.size)) and (requests === atStop)
    }

    "keep a stopped fill's waiting retry from asking Wikimedia again" in {
      // Wikimedia answers 429, retry in 1 s; the step gives up at 300 ms
      val cache = new LocalImageCacheService(
        Configuration("wlxjury.thumbs.max-attempts" -> 3).withFallback(thumbsConfig()), system)
      val (contestId, _, Seq(busy)) = contestOf("Busy")
      val handler = new ThumbSwitchHandler(cache, 50, 300.millis)
      val timedOut = handler.fetch(runningJob(Some(contestId))) must throwA[TimeoutException]
      Thread.sleep(1500) // past the retry's time
      timedOut and (asked(busy) === 1)
    }

    "leave the contest at the legacy sizes when cancelled while it runs, the files filled so far kept" in {
      val cache = new LocalImageCacheService(thumbsConfig(), system)
      val (contestId, admin, _) = contestOf("New_a", "New_b")
      // the scheduler is made with the handler: its Cancel during the second step's fetch, as a user's would come
      val scheduler = new AtomicReference[JobScheduler]()
      val cancelling = new ThumbSwitchHandler(cache, 1, 30.seconds) {
        override def fetch(job: Job): ThumbSwitchChunk = {
          val chunk = super.fetch(job)
          if (ThumbSwitchHandler.stateOf(job).done >= 1) Option(scheduler.get).foreach(_.cancel(job.id))
          chunk
        }
      }
      val sched = new JobScheduler(Seq(cancelling), JobScheduler.Settings(mode = JobScheduler.Mode.Inline))
      scheduler.set(sched)
      val queued = sched.enqueue(ThumbSwitchHandler.newJob(contestId, admin.getId)).toOption.get
      sched.started(queued.id)
      val job = sched.current(queued)
      (job.status === JobStatus.Cancelled) and (ThumbSwitchHandler.stateOf(job).done === 1L) and
        (stored(contestId) must beSome("legacy"))
    }

    "flip nothing before its last files, nor for a contest that is gone" in {
      val cache = new LocalImageCacheService(thumbsConfig(), system)
      val handler = new ThumbSwitchHandler(cache, 2, 30.seconds)
      val (contestId, _, _) = contestOf("New_one")
      def job(contest: Option[Long]) = runningJob(contest)
      def write(contest: Option[Long], chunk: ThumbSwitchChunk) =
        PoolTxRunner.localTx(tx => handler.write(job(contest), chunk, new StepContext(tx)))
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
