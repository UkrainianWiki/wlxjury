package services

import db.scalikejdbc.{ContestJuryJdbc, ImageJdbc, PoolTxRunner, Round, ScreenProfileJdbc, User}
import org.intracer.wmua.{Image, ScreenProfile, ThumbSizes}
import org.specs2.specification.AfterAll
import play.api.Configuration
import play.api.libs.json.Json
import services.jobs._
import testkit.{ScopedDbSpec, TestData, Unique}

import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.Await
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._

/** The paced prefetch of jurors' thumbnails ([[ThumbPrefetchHandler]]) over a local Wikimedia ([[FakeWikimedia]]): the
  * widths a density class needs; a job that fills, of the round's files given to its jurors, the widths of the
  * classes of those who have them, and nothing of a file deleted on Commons, of one given only to a juror without a
  * profile or not in the job, nor of a contest at the legacy sizes; and the queue of a juror's first profile, once
  * per round and density class, only in a contest at the standard sizes.
  *
  * The files are 1600 × 1200: their 1x and 1.5x widths 250, 330 and 500, their 2x ones 330 and 960.
  */
class ThumbPrefetchHandlerSpec extends ScopedDbSpec with FakeWikimedia with AfterAll {

  override def afterAll(): Unit = stopWikimedia()

  private def image(id: Long, name: String, width: Int = 1600, height: Int = 1200): Image =
    commonsImage(id, name).copy(width = width, height = height)

  /** A contest at `sizes` with a round of the files named `names` (each the example's own), open, and its jurors. */
  private def roundOf(sizes: ThumbSizes, names: Seq[String], jurors: Int): (Round, Seq[Image], Seq[User]) = {
    val contest = TestData.insertContest("Wiki Loves Earth", 2026, s"Ukraine ${Unique.tag()}")
    PoolTxRunner.localTx(implicit s => ContestJuryJdbc.setThumbSizes(contest.getId, sizes))
    val tag = Unique.tag()
    val images = Unique.pageIds(names.size).zip(names).map { case (id, name) => image(id, s"${name}_$tag") }
    TestData.addContestFiles(contest.getId, images)
    val round = TestData.createRound(contest, 1, "R")
    val users = (1 to jurors).map(n => TestData.createUser(s"Juror $n", "jury", contest.id))
    TestData.addJurors(round, users: _*)
    (round, images, users)
  }

  /** The juror's files in the round: a vote row of each. */
  private def give(round: Round, juror: User, images: Image*): Unit =
    TestData.insertVotes(TestData.votes(round, juror, images, images.map(_ => 0): _*))

  /** The prefetch of the round for `jurors` run to its end by a scheduler of its own, inline, two files a step. */
  private def prefetched(cache: LocalImageCacheService, round: Round, jurors: Seq[User]): Option[Job] = {
    val scheduler = new JobScheduler(Seq(new ThumbPrefetchHandler(cache, 2, 30.seconds)),
      JobScheduler.Settings(mode = JobScheduler.Mode.Inline))
    PoolTxRunner.localTx { implicit s =>
      ThumbPrefetchHandler.newJob(round.getId, round.contestId, jurors.map(_.getId), s"spec${Unique.tag()}", None)
        .map(scheduler.enqueue(_).toOption.get)
    }.map { job =>
      scheduler.started(job.id)
      scheduler.current(job)
    }
  }

  /** The thumbnail widths Wikimedia was asked for `image`'s file at. */
  private def askedAt(image: Image): Seq[Int] =
    wikimediaRequests.asScala.toSeq.filter(_.contains(image.title.stripPrefix("File:").replace(' ', '_')))
      .flatMap(FakeWikimedia.thumbnailWidth).sorted

  "the widths a density class needs" should {

    "be the standard set at 1x, with 960 at 2x and 3x; 1280 for a panorama; only those narrower than the file" in {
      val photo = image(1L, "Photo")
      val panorama = image(2L, "Panorama", 5000, 1000)
      val small = image(3L, "Small", 400, 300)
      (ThumbPrefetchHandler.widths(photo, 1) === Seq(250, 330, 500)) and
        (ThumbPrefetchHandler.widths(photo, 2) === Seq(250, 330, 500, 960)) and
        (ThumbPrefetchHandler.widths(photo, 3) === Seq(250, 330, 500, 960)) and
        (ThumbPrefetchHandler.widths(panorama, 1) === Seq(250, 330, 500, 1280)) and
        (ThumbPrefetchHandler.widths(small, 2) === Seq(250, 330)) and
        (ThumbPrefetchHandler.widths(photo.copy(width = 0, height = 0), 2) must beEmpty) and
        (ThumbPrefetchHandler.widthsOf(photo, Set(1, 2)) === Seq(250, 330, 500, 960))
    }
  }

  "a prefetch" should {

    "fill the jurors' files at their classes' widths; skip a file deleted on Commons, or given only to others" in {
      val cache = new LocalImageCacheService(thumbsConfig(), system)
      val (round, Seq(sharp, soft, gone, unprofiled, outside), Seq(twoX, oneX, none, other)) =
        roundOf(ThumbSizes.Standard, Seq("New_sharp", "New_soft", "New_gone", "New_unprofiled", "New_outside"), 4)
      ScreenProfileJdbc.save(twoX.getId, ScreenProfile(2, "laptop"))
      ScreenProfileJdbc.save(oneX.getId, ScreenProfile(1, "large"))
      ScreenProfileJdbc.save(other.getId, ScreenProfile(2, "phone"))
      give(round, twoX, sharp, gone)
      give(round, oneX, soft)
      give(round, none, unprofiled)
      give(round, other, outside)
      PoolTxRunner.localTx(implicit s => ImageJdbc.setDeleted(Seq(gone.pageId)))
      val job = prefetched(cache, round, Seq(twoX, oneX, none))
      val state = job.map(ThumbPrefetchHandler.stateOf)
      (job.map(_.status) must beSome(JobStatus.Done)) and
        (job.flatMap(ThumbPrefetchHandler.paramsOf).map(_.jurors) must beSome(Seq(twoX, oneX).map(_.getId).sorted)) and
        (state.map(s => (s.done, s.downloaded, s.failed)) must beSome((2L, 2L, 0L))) and
        (askedAt(sharp) === Seq(960)) and (askedAt(soft) === Seq(500)) and
        (cache.allCached(sharp, Seq(250, 330, 500, 960)) must beTrue) and
        (cache.allCached(soft, Seq(250, 330, 500)) must beTrue) and (cache.allCached(soft, Seq(960)) must beFalse) and
        (askedAt(gone) must beEmpty) and (askedAt(unprofiled) must beEmpty) and (askedAt(outside) must beEmpty)
    }

    "fill nothing once its contest is at the legacy sizes, and queue none for one there" in {
      val cache = new LocalImageCacheService(thumbsConfig(), system)
      val (round, Seq(file), Seq(juror)) = roundOf(ThumbSizes.Standard, Seq("New_switched"), 1)
      ScreenProfileJdbc.save(juror.getId, ScreenProfile(2, "laptop"))
      give(round, juror, file)
      val queued = PoolTxRunner.localTx { implicit s =>
        ThumbPrefetchHandler.newJob(round.getId, round.contestId, Seq(juror.getId), "spec", None)
      }
      PoolTxRunner.localTx(implicit s => ContestJuryJdbc.setThumbSizes(round.contestId, ThumbSizes.Legacy))
      val handler = new ThumbPrefetchHandler(cache, 2, 30.seconds)
      val chunk = handler.fetch(Job(0L, ThumbPrefetchHandler.Kind, Some(round.contestId), None, None, None,
        JobStatus.Running, queued.get.params, queued.get.state, None, None, None, None, 0, None, None,
        Instant.now(), None, None, None, None))
      val none = PoolTxRunner.localTx { implicit s =>
        ThumbPrefetchHandler.newJob(round.getId, round.contestId, Seq(juror.getId), "spec", None)
      }
      (queued must beSome) and (chunk.last must beTrue) and (chunk.files === 0) and (askedAt(file) must beEmpty) and
        (none must beNone)
    }
  }

  "the fills of one cache" should {

    "take turns: a fill started while another runs asks Wikimedia only once the first has ended" in {
      // two downloads a second: the first fill's four files take about 1.5 s
      val cache = new LocalImageCacheService(
        Configuration("wlxjury.thumbs.rate-per-second" -> 2).withFallback(thumbsConfig()), system)
      val tag = Unique.tag()
      val ids = Unique.pageIds(6)
      val first = ids.take(4).zipWithIndex.map { case (id, n) => image(id, s"New_lane${n}_$tag") }
      val second = ids.drop(4).zipWithIndex.map { case (id, n) => image(id, s"New_turn${n}_$tag") }
      val a = cache.fill(first, ThumbPrefetchHandler.widths(_, 1), "spec")
      val b = cache.fill(second, ThumbPrefetchHandler.widths(_, 1), "spec")
      Await.result(a.done.zip(b.done), 30.seconds)
      val order = wikimediaRequests.asScala.toSeq.filter(_.contains(tag))
      val lastOfFirst = order.lastIndexWhere(_.contains("New_lane"))
      val firstOfSecond = order.indexWhere(_.contains("New_turn"))
      (order must haveSize(6)) and (lastOfFirst must beLessThan(firstOfSecond))
    }
  }

  "a juror's first screen profile" should {

    /** A handler of the prefetch's kind that records the jobs it runs. */
    class Recording extends JobHandler {
      val kind: String = ThumbPrefetchHandler.Kind
      val ran = new ConcurrentLinkedQueue[ThumbPrefetchParams]()
      def step(job: Job, ctx: StepContext): StepResult = {
        ThumbPrefetchHandler.paramsOf(job).foreach(ran.add)
        StepResult.Done(job.state, Progress())
      }
    }

    "queue the prefetch of their files in each open round at the standard sizes, once per density class" in {
      val (round, Seq(file), Seq(juror)) = roundOf(ThumbSizes.Standard, Seq("New_first"), 1)
      val (legacyRound, Seq(legacyFile), _) = roundOf(ThumbSizes.Legacy, Seq("New_legacy"), 0)
      TestData.addJurors(legacyRound, juror)
      give(round, juror, file)
      give(legacyRound, juror, legacyFile)
      val recording = new Recording
      val profiles = new ScreenProfiles(PoolTxRunner,
        new JobScheduler(Seq(recording), JobScheduler.Settings(mode = JobScheduler.Mode.Inline)))
      def ran = recording.ran.asScala.toSeq
      val first = profiles.report(juror.getId, ScreenProfile(2, "laptop"))
      val afterFirst = ran
      // another width bucket of the same class: no other sizes
      profiles.report(juror.getId, ScreenProfile(2, "large"))
      val afterBucket = ran
      profiles.report(juror.getId, ScreenProfile(1, "large"))
      (first must beTrue) and (afterFirst === Seq(ThumbPrefetchParams(round.getId, Seq(juror.getId)))) and
        (afterBucket === afterFirst) and (ran === afterFirst ++ afterFirst)
    }

    "queue none for a juror without an open round, nor twice while one of theirs is queued there" in {
      val (round, Seq(file), Seq(juror)) = roundOf(ThumbSizes.Standard, Seq("New_queued"), 1)
      give(round, juror, file)
      // a scheduler not started: a job it queues stays queued (cancelled at the end)
      val scheduler = new JobScheduler(Seq(new Recording), JobScheduler.Settings())
      val profiles = new ScreenProfiles(PoolTxRunner, scheduler)
      val key = s"${ThumbPrefetchHandler.Kind}:${round.getId}:account${juror.getId}"
      profiles.report(juror.getId, ScreenProfile(1, "phone"))
      profiles.report(juror.getId, ScreenProfile(3, "phone"))
      val queued = PoolTxRunner.read(implicit s => JobJdbc.activeByDedupeKey(key))
      val jobs = PoolTxRunner.read(implicit s => JobJdbc.ofContest(round.contestId, Seq(ThumbPrefetchHandler.Kind), 10))
      TestData.setRoundActive(round.getId, active = false)
      val stranger = TestData.createUser("Stranger", "jury", Some(round.contestId))
      val strangers = PoolTxRunner.read(implicit s => Round.openStandardOfJuror(stranger.getId))
      queued.foreach(job => scheduler.cancel(job.id))
      (queued.map(_.params) must beSome(Json.toJsObject(ThumbPrefetchParams(round.getId, Seq(juror.getId))))) and
        (jobs.map(_.id) === queued.map(_.id).toSeq) and
        (PoolTxRunner.read(implicit s => Round.openStandardOfJuror(juror.getId)) must beEmpty) and
        (strangers must beEmpty)
    }
  }
}
