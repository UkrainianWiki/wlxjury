package testkit

import controllers.Global
import db.scalikejdbc.{OwnDbApp, Round, SharedTestDb}
import org.scalawiki.MwBot
import org.scalawiki.dto.cmd.Action
import org.scalawiki.dto.cmd.query.prop.{CategoryInfo, Prop}
import org.scalawiki.dto.cmd.query.{Query, TitlesParam}
import org.scalawiki.dto.{MwException, Namespace}
import org.scalawiki.wlx.dto.Contest
import org.specs2.specification.core.Fragment
import play.api.Application
import play.api.inject.bind
import services.imports.{
  AnonymousBots,
  CommonsFileCheck,
  CommonsSource,
  FakeCommonsSource,
  FakeFile,
  FakeMonumentListSource,
  FileCheck,
  MonumentListSource,
  MwCommonsSource,
  MwMonumentListSource
}
import services.{LocalImageCacheService, NoLiveThumbnails, RoundService}
import testkit.SharedWikimedia.Fakes
import ua.org.wikimedia.wlx.jury.Image
import ua.org.wikimedia.wlx.jury.cmd.DistributeImages

import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.util.Try

/** The test apps' Commons as each example sets it (testing practices §2.6, §5.3): the sources are
  * [[SharedWikimedia]]'s, the app's services answer the example's keys from its fakes until its scope ends, with
  * what the app keeps of their answers, and no cleanup resets them. A key no example owns is refused
  * ([[LiveWikimedia]]), on the shared app and on the apps of their own (`testDbAppWith`,
  * [[db.scalikejdbc.OwnDbApp]]), which keep a source they override; so do the test JVM's scalawiki bots.
  * Under a live flag the sources are the app's own. The keys' rules on threads: [[FakesRegistrySpec]].
  */
class SharedWikimediaSpec extends AppDbSpec with SerialGroup {
  override protected def serialReason: String =
    "builds and stops a Play app of its own and empties the tables inside an example or a fixture"

  // the refusals are the default; a flagged run (integration, docker.tests) allows the live Wikimedia JVM-wide
  skipAllIf(LiveWikimedia.allowed)

  /** A Commons file, as stored: no example owns it (the refusals' examples). */
  private val file = Image(501L, "File:Wired.jpg", Some("https://upload.wikimedia.org/wikipedia/commons/a/ab/Wired.jpg"),
    None, 1000, 800)

  /** A file of the example's own ([[Unique.pageIds]]), as stored. */
  private def ownFile(): Image = {
    val id = Unique.pageIds(1).head
    Image(id, s"File:Wired $id.jpg", Some(s"https://upload.wikimedia.org/wikipedia/commons/a/ab/Wired_$id.jpg"),
      None, 1000, 800)
  }

  private val category = "Category:Wired"

  /** A category of the example's own. */
  private def ownCategory(): String = Unique.name("Category:Wired")

  private def commonsOf(app: Application) = app.injector.instanceOf[CommonsSource]

  /** What Commons says of `file` through the app's file check. */
  private def fileCheck(app: Application, file: Image): FileCheck =
    Await.result(app.injector.instanceOf[CommonsFileCheck].check(file, 10.seconds), 15.seconds)

  /** Three page ids of the example's own ([[Unique.pageIds]]): the files of [[newFilesInCategory]]'s contest, which
    * the example's category fakes name.
    */
  private def ownPages(): Seq[Long] = Unique.pageIds(3)

  /** A round whose category rule is `category`, over a contest of the files of `pages`: its id. */
  private def roundInCategory(category: String, pages: Seq[Long]): Long = {
    val contest = TestData.createContest()
    val files = pages.map(id => Image(id, s"File:Image$id.jpg", None, None, 640, 480, Some("01-101-0001")))
    TestData.addContestFiles(contest.getId, files)
    TestData.insertRound(Round(None, 1, Some("Wired"), contest.getId, category = Some(category), active = true)).getId
  }

  /** "Count new files" of the round. */
  private def newFiles(app: Application, roundId: Long): Long =
    app.injector.instanceOf[RoundService].newFilesCount(roundId)

  /** "Count new files" of a round whose category rule is `category`, over a contest of the files of `pages`. */
  private def newFilesInCategory(app: Application, category: String, pages: Seq[Long]): Long =
    newFiles(app, roundInCategory(category, pages))

  "the shared app's Wikimedia" should {

    "be the keyed sources, refusing a key when no example set fakes" in testDbApp { implicit app =>
      (commonsOf(app) must beAnInstanceOf[SwappableCommonsSource]) and
        (app.injector.instanceOf[MonumentListSource] must beAnInstanceOf[SwappableMonumentListSource]) and
        (app.injector.instanceOf[DistributeImages] must beAnInstanceOf[SwappableDistributeImages]) and
        (SharedWikimedia.fakingHere must beFalse) and
        (SharedWikimedia.registry.ownerOfPage(file.pageId) must beNone)
    }

    "refuse each source's call without a fake, naming the source and the call" in testDbApp { implicit app =>
      val distribute = app.injector.instanceOf[DistributeImages]
      val lists = app.injector.instanceOf[MonumentListSource]
      // the example's own refusals, expected here: taken in their own scope, so that it ends as an example that set
      // its fakes
      val (refusals, recorded) = LiveWikimedia.expecting(Seq(
        Try(commonsOf(app).files(Seq(501L), info = true, text = false)),
        Try(lists.monuments(Contest.WLMUkraine(2024), Seq("List"), None)),
        Try(distribute.categoryFileIds(Some(category)))
      ).map(_.failed.toOption.map(_.getMessage)))
      (refusals === Seq(
        Some(LiveWikimedia.message("Commons", "files")),
        Some(LiveWikimedia.message("MonumentLists", "monuments")),
        Some(LiveWikimedia.message("CategoryFiles", "categoryFileIds")))) and
        (recorded === Seq("Commons.files", "MonumentLists.monuments", "CategoryFiles.categoryFileIds")) and
        // no category asks nothing
        (distribute.categoryFileIds(None) must beEmpty) and
        (refusals.head must beSome(
          startWith("live Wikimedia reached without a fake: Commons.files: set SharedWikimedia fakes")))
    }

    "fail an example whose code caught a refusal" in {
      testDbApp { implicit app =>
        Try(commonsOf(app).missingFiles(Seq(501L)))
        "returned"
      } must throwA[IllegalStateException](message = "1 calls refused and caught: Commons.missingFiles")
    }

    "fail an example that caught a refusal and then truncated" in {
      testDbApp { implicit app =>
        Try(commonsOf(app).missingFiles(Seq(501L)))
        // a cleanup inside the body keeps the refusals recorded
        SharedTestDb.truncateAll()
        "returned"
      } must throwA[IllegalStateException](message = "1 calls refused and caught: Commons.missingFiles")
    }

    "fail an example on a refusal on a thread outside any scope, saying a concurrent example may have caused it" in {
      testDbApp { implicit app =>
        // a thread of no example's scope, as Play's dispatchers or a job's executor
        Await.ready(Future(Try(commonsOf(app).missingFiles(Seq(501L))))(ExecutionContext.global), 5.seconds)
        "returned"
      } must throwA[IllegalStateException](message =
        "1 calls refused and caught: Commons.missingFiles; 1 of them on a thread outside any example's scope")
    }

    "start an example of its own config without the refusals of an earlier one" in {
      // a refusal outside any example's scope, as one a spec without testDbApp caught: recorded before the scope
      // opens, which sees only what comes after
      val before = LiveWikimedia.recorded
      Try(LiveWikimedia.RefusingCommonsSource.files(Seq(501L), info = true, text = false))
      val recorded = LiveWikimedia.recorded - before
      implicit val config: Map[String, String] = Map("gallery.regionCounts" -> "off")
      (recorded === 1L) and
        (testDbApp(app => app.configuration.getOptional[String]("gallery.regionCounts")) must beSome("off"))
    }

    "be the refusing scalawiki bots, the app's and scalawiki's own" in testDbApp { _ =>
      val commonsBot = LiveWikimedia.refusingBots(MwBot.commons)
      (Global.commons must be(commonsBot)) and (AnonymousBots.bot(MwBot.commons) must be(commonsBot)) and
        (AnonymousBots.bot(MwBot.ukWiki) must be(LiveWikimedia.refusingBots(MwBot.ukWiki)))
    }

    // scalawiki's DslQuery retries a failed request for about two minutes: the refusal is an answer, at once
    Fragment.foreach(Seq[(String, () => Future[Any])](
      "a query of Global.commons.run" ->
        (() => Global.commons.run(Action(Query(TitlesParam(Seq(category)), Prop(CategoryInfo))))),
      "a page query" -> (() => Global.commons.page(category).categoryMembers(Set(Namespace.FILE))),
      "a GET" -> (() => Global.commons.get(Map("action" -> "query")))
    )) { case (what, request) =>
      s"refuse $what through a bot at once, recorded once, never retried" in testDbApp { _ =>
        val started = System.nanoTime()
        val (answer, recorded) = LiveWikimedia.expecting(Try(Await.result(request(), 10.seconds)))
        val took = (System.nanoTime() - started).nanos
        (took must be_<(1.second)) and (recorded === Seq(
          s"${MwBot.commons}.${if (what == "a GET") "get" else "post"}")) and
          // a query fails with the API's error; a GET answers its body, the error, unparsed
          ((answer.failed.toOption must beSome(beLike[Throwable] { case e: MwException =>
            e.code === LiveWikimedia.RefusedCode
          })) or (answer.toOption.map(_.toString) must beSome(contain(LiveWikimedia.RefusedCode))))
      }
    }

    "refuse a test app's thumbnail download from Wikimedia" in testDbApp { implicit app =>
      val cache = app.injector.instanceOf[LocalImageCacheService]
      val (download, recorded) = cache match {
        case c: NoLiveThumbnails => LiveWikimedia.expecting(Try(Await.result(c.download(file.url.get), 5.seconds)))
        case other               => throw new IllegalStateException(s"not the tests' image cache: $other")
      }
      (download.failed.toOption.map(_.getMessage) must beSome(LiveWikimedia.message("Thumbnails", "download"))) and
        (recorded === Seq("Thumbnails.download")) and
        (NoLiveThumbnails.wikimedia("http://127.0.0.1:8080/wikipedia/commons/a/ab/Wired.jpg") must beFalse)
    }

    "allow the live Wikimedia only under integration or docker.tests" in {
      (LiveWikimedia.allowedBy(Map("integration" -> "true").get) must beTrue) and
        (LiveWikimedia.allowedBy(Map("docker.tests" -> "true").get) must beTrue) and
        (LiveWikimedia.allowedBy(Map("import.scale" -> "true").get) must beFalse) and
        (LiveWikimedia.allowedBy(Map("integration" -> "false").get) must beFalse)
    }

    "take the keys no example owns to the app's own sources when a live flag is set, without asking them anything" in
      testDbApp { implicit app =>
        val commons = commonsOf(app) match {
          case s: SwappableCommonsSource => s
          case other                     => throw new IllegalStateException(s"not swappable: $other")
        }
        val lists = app.injector.instanceOf[MonumentListSource] match {
          case s: SwappableMonumentListSource => s
          case other                          => throw new IllegalStateException(s"not swappable: $other")
        }
        val distribute = app.injector.instanceOf[DistributeImages] match {
          case d: SwappableDistributeImages => d
          case other                        => throw new IllegalStateException(s"not swappable: $other")
        }
        (commons.unownedWhen(liveAllowed = true) must beAnInstanceOf[MwCommonsSource]) and
          (lists.unownedWhen(liveAllowed = true) must beAnInstanceOf[MwMonumentListSource]) and
          (distribute.unownedWhen(liveAllowed = true) must not(be(LiveWikimedia.refusingCategoryFiles))) and
          (distribute.unownedWhen(liveAllowed = false) must be(LiveWikimedia.refusingCategoryFiles)) and
          (lists.unownedWhen(liveAllowed = false) must be(
            LiveWikimedia.RefusingMonumentListSource: MonumentListSource)) and
          (commons.unownedWhen(liveAllowed = false) must be(LiveWikimedia.RefusingCommonsSource: CommonsSource))
      }

    "answer the app's services from the example's fakes, for its keys" in {
      val own = ownFile()
      val commons = new FakeCommonsSource(Seq(FakeFile(own)))
      val lists = new FakeMonumentListSource()
      val pages = ownPages()
      val wired = ownCategory()
      testDbAppFaking(Fakes.commons(commons).withMonumentLists(lists).withCategoryFiles(Map(wired -> pages.take(2)))) {
        implicit app =>
          (fileCheck(app, own) === FileCheck.Unchanged) and (commons.detailCalls.get === 1) and
            (newFilesInCategory(app, wired, pages) === 2L) and
            (SharedWikimedia.registry.ownerOfPage(own.pageId).flatMap(_.fakes.commons) must beSome(be(
              commons: CommonsSource))) and
            (SharedWikimedia.registry.ownerOf(wired) must beSome) and SharedWikimedia.fakingHere
      }
    }

    "keep the example's fakes through a cleanup inside its body" in {
      val own = ownFile()
      val commons = new FakeCommonsSource(Seq(FakeFile(own)))
      testDbAppFaking(Fakes.commons(commons)) { implicit app =>
        SharedTestDb.truncateAll()
        (fileCheck(app, own) === FileCheck.Unchanged) and (commons.detailCalls.get === 1)
      }
    }

    "forget the file checks' answers of an example's keys as its fakes end" in {
      val own = ownFile()
      val before = new FakeCommonsSource(Seq(FakeFile(own)))
      // Commons has the file at another size now
      val after = new FakeCommonsSource(Seq(FakeFile(own.copy(width = 2000, height = 1600))))
      val first = testDbAppFaking(Fakes.commons(before))(app => fileCheck(app, own))
      // a kept answer would be the first one, Unchanged, without asking
      (first === FileCheck.Unchanged) and
        (testDbAppFaking(Fakes.commons(after))(app => fileCheck(app, own)) must beAnInstanceOf[FileCheck.Changed]) and
        (after.detailCalls.get === 1)
    }

    "forget the category files of Count new files of an example's keys as its fakes end" in {
      val pages = ownPages()
      val wired = ownCategory()
      val round = roundInCategory(wired, pages)
      val first = testDbAppFaking(Fakes.offline.withCategoryFiles(Map(wired -> pages.take(2))))(newFiles(_, round))
      // kept files would count 2 again
      (first === 2L) and
        (testDbAppFaking(Fakes.offline.withCategoryFiles(Map(wired -> Seq(pages(2)))))(newFiles(_, round)) === 1L)
    }

    "leave no key of an example's fakes once it ends" in {
      val own = ownFile()
      val owned = testDbAppFaking(Fakes.offline.owningPages(Seq(own.pageId))) { _ =>
        SharedWikimedia.registry.ownerOfPage(own.pageId) must beSome
      }
      owned and (SharedWikimedia.registry.ownerOfPage(own.pageId) must beNone) and
        (SharedWikimedia.fakingHere must beFalse)
    }

    "refuse on the apps of their own too, which keep their override" in {
      val fake = new FakeCommonsSource(Nil)
      testDbAppWith(bind[CommonsSource].toInstance(fake)) { implicit app =>
        (commonsOf(app) must be(fake)) and
          (app.injector.instanceOf[MonumentListSource] must beAnInstanceOf[SwappableMonumentListSource])
      } and testDbAppWith() { implicit app =>
        commonsOf(app) must beAnInstanceOf[SwappableCommonsSource]
      }
    }

    "not reach a spec's own app of a config, which its calls share, the rows kept between them, until stopped" in {
      val own = new OwnDbApp(Map("gallery.regionCounts" -> "off"))
      val (first, checked) =
        try {
          val (first, contest) = own(app => (app, TestData.createContest()))
          (first,
            own { app =>
              // the cleanup runs once per JVM (testing practices §2.1a): the first call's rows are there
              (app must be(first)) and (contestDao.findById(contest.getId) must beSome) and
                (app.configuration.getOptional[String]("gallery.regionCounts") must beSome("off")) and
                (commonsOf(app) must beAnInstanceOf[SwappableCommonsSource])
            })
        } finally own.stop()
      checked and (first.actorSystem.whenTerminated.isCompleted must beTrue)
    }
  }
}
