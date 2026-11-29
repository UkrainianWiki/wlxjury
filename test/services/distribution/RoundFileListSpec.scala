package services.distribution

import db.scalikejdbc._
import org.intracer.wmua.{ContestJury, Image}
import org.specs2.mutable.Specification
import org.specs2.specification.{BeforeAll, BeforeEach}
import play.api.libs.json.Json
import scalikejdbc._
import services.imports.{DeletedFiles, FakeCommonsSource, FakeFile, ImportSource}
import services.jobs.{JobJdbc, JobStatus}
import services.{RoundService, TestRoundServices}

/** "Add files": a pasted list of files added to a round by its distribution job, whatever
  * the round's filters: the stored files by title, the others from Commons.
  */
class RoundFileListSpec extends Specification with TestDb with BeforeAll with BeforeEach {

  sequential

  override def beforeAll(): Unit = SharedTestDb.init()
  override protected def before: Any = SharedTestDb.truncateAll()

  private def image(id: Long) =
    Image(id, s"File:Image $id.jpg", Some(s"url$id"), Some(s"pageUrl$id"), 640, 480, Some(s"12-345-$id"))

  private def cached(id: Long): String = Json.stringify(Json.toJson(image(id))(RoundSourceSnapshot.imageFormat))

  /** On Commons only: not stored yet. */
  private val onCommons = image(100)

  private def service: RoundService =
    TestRoundServices.roundService(TestRoundServices.handler(commons = new FakeCommonsSource(Seq(FakeFile(onCommons)))))

  /** The contest's 10 stored images, in its category, and 2 jurors. */
  private def setUp(): (ContestJury, Seq[User]) = {
    implicit val contest: ContestJury = createContests(10).head
    val images = (1L to 10L).map(image)
    imageDao.batchInsert(images)
    CategoryLinkJdbc.addToCategory(contestDao.findById(contest.getId).get.categoryId.get, images)
    (contest, createUsers("jury", 1, 2))
  }

  /** A round whose filters choose none of the contest's images (none has 100 Mpx), or all. */
  private def newRound(contest: ContestJury, filtered: Boolean = true) =
    Round(None, 0, Some("R"), contest.getId, distribution = 0, active = true,
      minMpx = if (filtered) Some(100) else None)

  private def pageIds(roundId: Long): Set[Long] = VoteJdbc.byRound(roundId).map(_.pageId).toSet

  /** The round's latest fill (P3: the job that adds files; the distribute it queues adds none). */
  private def jobOf(roundId: Long) =
    DB.readOnly(implicit s => sql"SELECT id FROM job WHERE subject_type = 'round' AND subject_id = $roundId ORDER BY id DESC"
      .map(_.long(1)).list()).flatMap(JobJdbc.findById(_)).find(j => !RoundDistributionHandler.distributeMode(j)).get

  private val list = Seq(
    "File:Image_3.jpg",                                        // stored
    "https://commons.wikimedia.org/wiki/File:Image_4.jpg",     // stored
    "Файл:Image 100.jpg",                                      // on Commons only
    "File:Missing.jpg"                                         // nowhere
  ).mkString("\n")

  "a round's file list" should {

    "count only a persisted list source, not the rest of the contest" in {
      val (contest, jurors) = setUp()
      val round = roundDao.create(newRound(contest, filtered = false))
      DB.autoCommit { implicit s =>
        val source = sql"INSERT INTO round_source (round_id, contest_id, checked_by, mode) VALUES (${round.getId}, ${contest.getId}, ${jurors.head.getId}, 'list')".updateAndReturnGeneratedKey()
        Seq(3L, 4L).foreach { id =>
          val info = cached(id)
          sql"INSERT INTO round_source_file (source_id, page_id, checked_info, disposition) VALUES ($source, $id, $info, 'eligible')".update()
        }
      }
      TestRoundServices.handler().countNew(round.getId) === 2L
    }

    "leave a checked file deleted on Commons out of the count, without failing it" in {
      val (contest, jurors) = setUp()
      val round = roundDao.create(newRound(contest, filtered = false))
      DB.autoCommit { implicit s =>
        val source = sql"INSERT INTO round_source (round_id, contest_id, checked_by, mode) VALUES (${round.getId}, ${contest.getId}, ${jurors.head.getId}, 'list')".updateAndReturnGeneratedKey()
        val info = cached(3L)
        sql"INSERT INTO round_source_file (source_id, page_id, checked_info, disposition) VALUES ($source, 3, $info, 'eligible')".update()
        sql"UPDATE images SET deleted_at = NOW(3) WHERE page_id = 3".update()
      }
      TestRoundServices.handler().countNew(round.getId) === 0L
    }

    "hold checked candidates until they are eligible without adding them to round membership" in {
      val (contest, jurors) = setUp()
      val round = roundDao.create(newRound(contest, filtered = false))
      DB.autoCommit { implicit s =>
        val source = sql"INSERT INTO round_source (round_id, contest_id, checked_by, mode) VALUES (${round.getId}, ${contest.getId}, ${jurors.head.getId}, 'list')".updateAndReturnGeneratedKey()
        Seq(3L -> "eligible", 4L -> "ineligible").foreach { case (id, disposition) =>
          val info = cached(id)
          sql"INSERT INTO round_source_file (source_id, page_id, checked_info, disposition) VALUES ($source, $id, $info, $disposition)".update()
        }
      }
      (TestRoundServices.handler().countNew(round.getId) === 1L) and
        (RoundImageJdbc.byRound(round.getId) must beEmpty)
    }

    "store the first uploads of added files, without locking the other rounds a stored one is in" in {
      import scala.concurrent.{Await, Future}
      import scala.concurrent.ExecutionContext.Implicits.global
      import scala.concurrent.duration._
      val (contest, jurors) = setUp()
      val at = java.time.Instant.parse("2020-05-01T12:00:00Z")
      val upload = Some(services.imports.CommonsSource.FirstUpload(Some(at), Some("Uploader")))
      // 100 on Commons only; 3 stored, as Commons has it, and in a round of another contest
      val commons = new FakeCommonsSource(Seq(FakeFile(onCommons, firstUpload = upload), FakeFile(image(3), firstUpload = upload)))
      val svc = TestRoundServices.roundService(TestRoundServices.handler(commons = commons))
      val round = svc.createNewRound(newRound(contest), jurors.map(_.getId))
      val other = createContests(11).head
      val otherRound = roundDao.create(Round(None, 1, Some("O"), other.getId, active = true))
      DB.autoCommit(implicit s => sql"INSERT INTO round_image (round_id, page_id, status) VALUES (${otherRound.getId}, 3, 'in')".update())
      // another transaction holds that round for update while the files are added
      val locked = new java.util.concurrent.CountDownLatch(1)
      val release = new java.util.concurrent.CountDownLatch(1)
      val holder = Future(DB.localTx { implicit s =>
        sql"SELECT id FROM round WHERE id = ${otherRound.getId} FOR UPDATE".map(_.long(1)).single()
        locked.countDown()
        release.await(60, java.util.concurrent.TimeUnit.SECONDS)
      })
      locked.await(20, java.util.concurrent.TimeUnit.SECONDS)
      val added =
        try scala.util.Try(Await.result(Future(svc.distributeNewFiles(round.getId, titles = Seq(onCommons.title, image(3).title),
          newFiles = false)), 25.seconds))
        finally release.countDown()
      Await.result(holder, 30.seconds)
      (added must beSuccessfulTry) and (jobOf(round.getId).status === JobStatus.Done) and
        (FirstUploadJdbc.find(Seq(3L, 100L)) === Map(3L -> FirstUploadJdbc.Checked(Some(at), Some("Uploader")),
          100L -> FirstUploadJdbc.Checked(Some(at), Some("Uploader"))))
    }

    "add the listed files to an existing round, whatever its filters" in {
      val (contest, jurors) = setUp()
      val svc = service
      val round = svc.createNewRound(newRound(contest), jurors.map(_.getId))
      pageIds(round.getId) must beEmpty

      svc.distributeNewFiles(round.getId, titles = ImportSource.titles(list), newFiles = false)

      pageIds(round.getId) === Set(3L, 4L, 100L)
      VoteJdbc.byRound(round.getId).size === 6 // to both jurors
      ImageJdbc.findByTitles(Seq(onCommons.title)).map(_.pageId) === Seq(100L)
      // the round's, not the contest's
      imageDao.findByContest(contestDao.findById(contest.getId).get).map(_.pageId) must not(contain(100L))

      val job = jobOf(round.getId)
      job.status === JobStatus.Done
      val st = RoundDistributionHandler.stateOf(job)
      st.imagesAdded === 3L
      st.missing === 1L
      st.missingTitles === Seq("File:Missing.jpg")
      RoundDistributionHandler.titlesOf(job) === ImportSource.titles(list)
      RoundDistributionHandler.listOnly(job) must beTrue
    }

    // the write guard of the list's path (ImageText.imagesWithAuthors, ImageService.withStoredText)
    "store the listed files' authors as accounts, never wiki markup, a stored file's too" in {
      val (contest, jurors) = setUp()
      DB.autoCommit { implicit s => sql"UPDATE images SET author = '[[User:Old_Import|x]]' WHERE page_id = 3".update(): Unit }
      val commons = new FakeCommonsSource(Seq(
        FakeFile(image(3), text = Some("{{Information|author=[[User:Old_Import|x]]}}")),
        FakeFile(onCommons, text = Some("{{Information|author={{own}} by [[w:Museum]]}}"), uploaders = Seq("Uploader100"))))
      val svc = TestRoundServices.roundService(TestRoundServices.handler(commons = commons))
      val round = svc.createNewRound(newRound(contest), jurors.map(_.getId))
      svc.distributeNewFiles(round.getId, titles = Seq("File:Image 3.jpg", onCommons.title), newFiles = false)
      (pageIds(round.getId) === Set(3L, 100L)) and
        (ImageJdbc.findById(3L).flatMap(_.author) === Some("Old Import")) and
        (ImageJdbc.findById(100L).flatMap(_.author) === Some("Uploader100"))
    }

    "skip the listed files in the round already" in {
      val (contest, jurors) = setUp()
      val svc = service
      val round = svc.createNewRound(newRound(contest), jurors.map(_.getId))
      svc.distributeNewFiles(round.getId, titles = Seq("File:Image 3.jpg"), newFiles = false)
      svc.distributeNewFiles(round.getId, titles = ImportSource.titles(list), newFiles = false)

      pageIds(round.getId) === Set(3L, 4L, 100L)
      VoteJdbc.byRound(round.getId).size === 6
      RoundDistributionHandler.stateOf(jobOf(round.getId)).imagesAdded === 2L
    }

    "add the list after the files the filters choose, with new files" in {
      val (contest, jurors) = setUp()
      val svc = service
      val round = svc.createNewRound(newRound(contest, filtered = false), jurors.map(_.getId))
      pageIds(round.getId) === (1L to 10L).toSet

      svc.distributeNewFiles(round.getId, titles = ImportSource.titles(list), newFiles = true)
      pageIds(round.getId) === (1L to 10L).toSet + 100L
      RoundDistributionHandler.stateOf(jobOf(round.getId)).imagesAdded === 1L
    }

    "add a renamed file listed by its old title: the file it redirects to" in {
      val (contest, jurors) = setUp()
      val commons = new FakeCommonsSource(Seq(FakeFile(image(5)), FakeFile(onCommons)),
        renamed = Map("File:Old 5.jpg" -> image(5).title, "File:Old 100.jpg" -> onCommons.title))
      val svc = TestRoundServices.roundService(TestRoundServices.handler(commons = commons))
      val round = svc.createNewRound(newRound(contest), jurors.map(_.getId))

      // a stored file and one on Commons only, each by its old title
      svc.distributeNewFiles(round.getId, titles = Seq("File:Old 5.jpg", "File:Old 100.jpg"), newFiles = false)

      pageIds(round.getId) === Set(5L, 100L)
      RoundDistributionHandler.stateOf(jobOf(round.getId)).missing === 0L
      ImageJdbc.findByTitles(Seq(image(5).title)).map(_.pageId) === Seq(5L) // not stored again
    }

    "tell stored titles apart by case, as Commons does" in {
      val (contest, jurors) = setUp()
      // another file than the stored File:Image 3.jpg
      val upper = Image(200, "File:Image 3.JPG", Some("url200"), Some("pageUrl200"), 640, 480, None)
      val svc = TestRoundServices.roundService(
        TestRoundServices.handler(commons = new FakeCommonsSource(Seq(FakeFile(upper)))))
      val round = svc.createNewRound(newRound(contest), jurors.map(_.getId))

      svc.distributeNewFiles(round.getId, titles = Seq(upper.title), newFiles = false)

      pageIds(round.getId) === Set(200L)
      RoundDistributionHandler.stateOf(jobOf(round.getId)).missing === 0L
    }

    "look up on Commons the titles of files deleted there" in {
      val (contest, jurors) = setUp()
      // File:Image 4.jpg uploaded again after its deletion: another page
      val reuploaded = image(4).copy(pageId = 300)
      val svc = TestRoundServices.roundService(
        TestRoundServices.handler(commons = new FakeCommonsSource(Seq(FakeFile(reuploaded)))))
      DB.localTx(implicit s => DeletedFiles.markDeleted(Seq(3L, 4L)))
      val round = svc.createNewRound(newRound(contest), jurors.map(_.getId))

      svc.distributeNewFiles(round.getId, titles = Seq(image(3).title, image(4).title), newFiles = false)

      pageIds(round.getId) === Set(300L)
      val st = RoundDistributionHandler.stateOf(jobOf(round.getId))
      st.missing === 1L
      st.missingTitles === Seq(image(3).title)
    }

    "look the list up a Commons request per step" in {
      val (contest, jurors) = setUp()
      val onCommonsOnly = (101L to 105L).map(image)
      val commons = new FakeCommonsSource(onCommonsOnly.map(FakeFile(_)), maxIdsPerRequest = 2)
      val svc = TestRoundServices.roundService(TestRoundServices.handler(commons = commons))
      val round = svc.createNewRound(newRound(contest), jurors.map(_.getId))

      // the fake refuses a request of more than 2 files
      svc.distributeNewFiles(round.getId, titles = (image(1) +: onCommonsOnly).map(_.title), newFiles = false)

      pageIds(round.getId) === (101L to 105L).toSet + 1L
      commons.detailCalls.get === 3
      val job = jobOf(round.getId)
      job.status === JobStatus.Done
      RoundDistributionHandler.stateOf(job).imagesAdded === 6L
    }

    "fill a new round with the files its filters choose and the list" in {
      val (contest, jurors) = setUp()
      val submitted = service.submit(newRound(contest), jurors.map(_.getId), titles = ImportSource.titles(list), review = false)
      val created = Round.findById(submitted.round.getId).get

      created.distributing must beFalse
      pageIds(created.getId) === Set(3L, 4L, 100L)
      val job = jobOf(created.getId)
      job.status === JobStatus.Done
      RoundDistributionHandler.listOnly(job) must beFalse
      RoundDistributionHandler.stateOf(job).missing === 1L
    }
  }
}
