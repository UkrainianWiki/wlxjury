package controllers

import db.scalikejdbc.{PlayTestDb, Round, RoundImageJdbc, TestDb, User, UserContestJdbc}
import org.apache.pekko.util.ByteString
import org.intracer.wmua.Image
import org.jsoup.Jsoup
import org.scalawiki.dto.Page
import play.api.Application
import play.api.i18n.{Lang, MessagesApi}
import play.api.inject.bind
import play.api.test.CSRFTokenHelper._
import play.api.test.{FakeRequest, PlaySpecification}
import scalikejdbc._
import security.ProductionFilters
import services.RoundService
import services.distribution.{DistributionSource, RoundDistributionHandler}
import services.imports.{CommonsSource, FakeCommonsSource, FakeFile}
import services.jobs.{JobScheduler, JobStatus}

import scala.jdk.CollectionConverters._

/** A round whose files come from a pasted list (R1; the maintainer's decisions of 2026-11-29): saved
  * with the round form's one button, its lines looked up on Commons by the round's fill job, its files
  * the eligible ones a line names, never the contest's; its lines browsable, read only, in step 2.
  */
class RoundSourceCheckSpec extends PlaySpecification with PlayTestDb {
  sequential

  "a list round" should {

    "be saved with the one button and take exactly its 12 listed files of a contest of 340 [A-31]" in {
      val contestFiles = (1L to 340L).map(id => Image(id, s"File:Contest $id.jpg", None, None, 1000, 800))
      val listed = (1 to 12).map(i => contestFiles(i * 27))
      testDbAppWith(bind[CommonsSource].toInstance(new FakeCommonsSource(contestFiles.map(FakeFile(_))))) { implicit app =>
        val (contest, admin) = contestWithFiles(contestFiles)
        val saved = postAs(app, Some(admin.email), "/admin/rounds/save", listFields(contest.getId, listed.map(_.title).mkString("\n")))
        val savedStatus = status(saved)
        val rounds = Round.findByContest(contest.getId)
        (savedStatus === SEE_OTHER) and (redirectLocation(saved) must beSome(contain("/review"))) and
          (rounds.size === 1) and (inRound(rounds.head.getId) === listed.map(_.pageId).toSet) and
          (rounds.head.inReview must beTrue) and (outcomes(rounds.head).map(_._1).distinct === Seq("found"))
      }
    }

    "record each line's outcome, taking only files a line names, renamed ones by Commons redirects [S1]" in {
      val files = Seq(FakeFile(Image(101L, "File:One.jpg", None, None, 1000, 800)),
        FakeFile(Image(102L, "File:New two.jpg", None, None, 1000, 800)),
        FakeFile(Image(103L, "File:New three.jpg", None, None, 1000, 800)))
      val commons = new FakeCommonsSource(files, renamed = Map("File:Old two.jpg" -> "File:New two.jpg",
        "File:Old three.jpg" -> "File:New three.jpg"))
      testDbAppWith(bind[CommonsSource].toInstance(commons)) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        val list = Seq("File:One.jpg", "File:One.jpg", "https://example.org/x", "File:Old two.jpg", "File:Old three.jpg",
          "File:New two.jpg", "File:Missing.jpg").mkString("\n")
        status(postAs(app, Some(admin.email), "/admin/rounds/save", listFields(contest.getId, list))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        (outcomes(round) === Seq("found" -> Some(101L), "duplicate" -> None, "unreadable" -> None,
          "renamed" -> Some(102L), "renamed" -> Some(103L), "duplicate" -> Some(102L), "missing" -> None)) and
          (inRound(round.getId) === Set(101L, 102L, 103L))
      }
    }

    "record the first uploads Commons answered, on the files and in the list's version, the others unchecked [R3]" in {
      val at = java.time.Instant.parse("2020-05-01T12:00:00Z")
      val files = Seq(
        FakeFile(Image(101L, "File:One.jpg", None, None, 1000, 800), firstUpload = Some(CommonsSource.FirstUpload(Some(at), Some("Uploader")))),
        // Commons answers no upload history for it
        FakeFile(Image(102L, "File:Two.jpg", None, None, 1000, 800)))
      testDbAppWith(bind[CommonsSource].toInstance(new FakeCommonsSource(files))) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        status(postAs(app, Some(admin.email), "/admin/rounds/save",
          listFields(contest.getId, Seq("File:One.jpg", "File:Two.jpg").mkString("\n")))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        val sourceId = DistributionSource.currentList(round.getId).get
        val version = DB.readOnly(implicit s => sql"""SELECT page_id, first_upload_ms, original_uploader, first_upload_checked
          FROM round_source_file WHERE source_id = $sourceId ORDER BY page_id"""
          .map(rs => (rs.long(1), rs.longOpt(2), rs.stringOpt(3), rs.boolean(4))).list())
        (version === Seq((101L, Some(at.toEpochMilli), Some("Uploader"), true), (102L, None, None, false))) and
          (db.scalikejdbc.FirstUploadJdbc.find(Seq(101L, 102L)) ===
            Map(101L -> db.scalikejdbc.FirstUploadJdbc.Checked(Some(at), Some("Uploader")))) and
          (inRound(round.getId) === Set(101L, 102L))
      }
    }

    "leave out a file Commons gives that no line names [S1]" in {
      val commons = new FakeCommonsSource(Seq(FakeFile(Image(102L, "File:Something else.jpg", None, None, 1000, 800))),
        renamed = Map("File:Asked.jpg" -> "File:Something else.jpg")) {
        // Commons gives a file without saying which title it answers
        override def titleTargets(titles: Seq[String]): Map[String, String] = Map.empty
      }
      testDbAppWith(bind[CommonsSource].toInstance(commons)) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        status(postAs(app, Some(admin.email), "/admin/rounds/save", listFields(contest.getId, "File:Asked.jpg"))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        (outcomes(round) === Seq("unresolved" -> None)) and (inRound(round.getId) must beEmpty) and
          (DB.readOnly(implicit s => sql"SELECT COUNT(*) FROM images".map(_.int(1)).single()) must beSome(0))
      }
    }

    "look the list up in the job, not on the save: Commons down fails the fill, and its Retry finishes it" in {
      val commons = new FlakyCommons(Seq(FakeFile(Image(101L, "File:One.jpg", None, None, 1000, 800))))
      testDbAppWith(bind[CommonsSource].toInstance(commons)) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        commons.down = true
        val saved = status(postAs(app, Some(admin.email), "/admin/rounds/save", listFields(contest.getId, "File:One.jpg")))
        val round = Round.findByContest(contest.getId).head
        val job = app.injector.instanceOf[RoundService].distributionJob(round.getId).get
        val failed = (job.status, outcomes(round))
        commons.down = false
        val retried = app.injector.instanceOf[JobScheduler].retry(job.id)
        (saved === SEE_OTHER) and (failed === (JobStatus.Failed -> Seq("pending" -> None))) and (retried must beRight) and
          (inRound(round.getId) === Set(101L)) and (Round.findById(round.getId).get.inReview must beTrue)
      }
    }

    "take a new list on a re-apply after its creation's fill failed [S2]" in {
      val commons = new FlakyCommons(Seq(FakeFile(Image(101L, "File:One.jpg", None, None, 1000, 800)),
        FakeFile(Image(102L, "File:Two.jpg", None, None, 1000, 800))))
      testDbAppWith(bind[CommonsSource].toInstance(commons)) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        commons.down = true
        status(postAs(app, Some(admin.email), "/admin/rounds/save", listFields(contest.getId, "File:One.jpg"))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        commons.down = false
        val edit = Jsoup.parse(contentAsString(getAs(app, admin, s"/admin/rounds/edit?id=${round.getId}&contestId=${contest.getId}")))
        val reapplied = status(postAs(app, Some(admin.email), "/admin/rounds/save", reapplyFields(round, "File:One.jpg\nFile:Two.jpg")))
        (Round.findById(round.getId).get.inReview must beTrue) and (edit.select("input[name=reapply]").size === 1) and
          (reapplied === SEE_OTHER) and (inRound(round.getId) === Set(101L, 102L))
      }
    }

    "check an edited list again on a re-apply in review, reconsidering the files it took as not eligible" in {
      val files = Seq(FakeFile(Image(101L, "File:One.jpg", None, None, 1000, 800)),
        FakeFile(Image(102L, "File:Two.jpg", None, None, 1200, 900)))
      testDbAppWith(bind[CommonsSource].toInstance(new FakeCommonsSource(files))) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        val strict = listFields(contest.getId, "File:One.jpg\r\nFile:Two.jpg").map {
          case ("minMpx", _) => "minMpx" -> "1"; case p => p
        }
        status(postAs(app, Some(admin.email), "/admin/rounds/save", strict)) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        val first = DistributionSource.currentList(round.getId)
        val initially = inRound(round.getId)
        val widened = status(postAs(app, Some(admin.email), "/admin/rounds/save", reapplyFields(round, "File:One.jpg\r\nFile:Two.jpg")))
        (initially === Set(102L)) and (widened === SEE_OTHER) and (inRound(round.getId) === Set(101L, 102L)) and
          (DistributionSource.currentList(round.getId) must not(beEqualTo(first)))
      }
    }

    "show its lines in step 2, eligible, not eligible and not found, to the contest's admins and organizers only [S7]" in {
      val files = Seq(FakeFile(Image(101L, "File:One.jpg", Some("https://upload.wikimedia.org/wikipedia/commons/a/ab/One.jpg"),
        None, 2000, 1600)), FakeFile(Image(102L, "File:Small.jpg", None, None, 100, 80)))
      testDbAppWith(bind[CommonsSource].toInstance(new FakeCommonsSource(files))) { implicit app =>
        val (contest, other) = twoContests()
        TestDb.setSource(contest.getId, Some("Category:Contest"))
        val admin = userDao.create(User("Admin", "admin@example.com", None, Set("admin"), contestId = contest.id))
        val organizer = userDao.create(User("Org", "org@example.com", None, Set("organizer"), contestId = contest.id))
        val juror = userDao.create(User("Jury", "jury@example.com", None, Set("jury"), contestId = contest.id))
        val outsider = userDao.create(User("Other", "other@example.com", None, Set("admin"), contestId = other.id))
        val inactive = inactiveMember(contest.getId, other.getId)
        val fields = listFields(contest.getId, "File:One.jpg\nFile:Small.jpg\nFile:Missing.jpg").map {
          case ("minMpx", _) => "minMpx" -> "1"; case p => p
        }
        status(postAs(app, Some(admin.email), "/admin/rounds/save", fields)) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        val sourceId = DistributionSource.currentList(round.getId).get
        val link = s"/admin/rounds/source/$sourceId"
        val review = Jsoup.parse(contentAsString(getAs(app, organizer, s"/admin/rounds/${round.getId}/review")))
        def lines(show: String) = Jsoup.parse(contentAsString(getAs(app, organizer, s"$link?show=$show")))
          .select("#round-source-lines tbody tr").asScala.map(_.attr("data-outcome")).toSeq
        val page = Jsoup.parse(contentAsString(getAs(app, admin, link)))
        def browse(user: Option[User], current: Long) = {
          val request = FakeRequest(GET, link)
          status(route(app, user.fold(request)(u => request.withSession(Secured.UserName -> u.email,
            Secured.CurrentContestId -> current.toString))).get)
        }
        (review.select(s"a[href^='$link']").size must be_>=(1)) and
          (lines("all") === Seq("found", "found", "missing")) and (lines("eligible") === Seq("found")) and
          (lines("ineligible") === Seq("found")) and (lines("notfound") === Seq("missing")) and
          (page.select("img.source-thumbnail").size === 1) and
          (browse(Some(juror), contest.getId) === FORBIDDEN) and (browse(Some(outsider), other.getId) === FORBIDDEN) and
          (browse(Some(inactive), other.getId) === FORBIDDEN) and (browse(None, contest.getId) must not(beEqualTo(OK)))
      }
    }

    "not be saved empty, with no file name, or over its limits [S5]" in {
      testDbAppWith(bind[CommonsSource].toInstance(new FakeCommonsSource(Nil))) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        def save(list: String) = postAs(app, Some(admin.email), "/admin/rounds/save", listFields(contest.getId, list))
        val tooLong = save((1 to 1001).map(i => s"File:$i.jpg").mkString("\n"))
        val message = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))("round.source.list.too.long", 1000, 200000)
        (status(save("")) === BAD_REQUEST) and (status(save("https://example.org/x")) === BAD_REQUEST) and
          (status(tooLong) === BAD_REQUEST) and (Jsoup.parse(contentAsString(tooLong)).text must contain(message)) and
          (status(save("File:" + "a" * 200001 + ".jpg")) === BAD_REQUEST) and (Round.findByContest(contest.getId) must beEmpty)
      }
    }

    "stay in review with no file when no line names a file, and not be distributed" in {
      testDbAppWith(bind[CommonsSource].toInstance(new FakeCommonsSource(Nil))) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        val juror = userDao.create(User("Jury", "jury@example.com", None, Set("jury"), contestId = contest.id))
        status(postAs(app, Some(admin.email), "/admin/rounds/save", listFields(contest.getId, "File:Missing.jpg"))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        val distributed = postAs(app, Some(admin.email), s"/admin/rounds/${round.getId}/distribute",
          Seq("jurorsShown" -> "true", "distribution" -> "1", "jurors[0]" -> juror.getId.toString))
        (Round.findById(round.getId).get.inReview must beTrue) and (inRound(round.getId) must beEmpty) and
          (flash(distributed).get("error") must beSome) and (Round.findById(round.getId).get.inReview must beTrue)
      }
    }

    "count, fill and its eligible lines agree for a filtered list [R1]" in {
      val images = (1L to 6L).map(id => Image(id, s"File:F$id.jpg", None, None,
        if (id <= 4) 2000 else 500, if (id <= 4) 1500 else 400))
      testDbAppWith(bind[CommonsSource].toInstance(new FakeCommonsSource(images.map(FakeFile(_))))) { implicit app =>
        val (contest, admin) = contestWithFiles(images)
        val fields = listFields(contest.getId, images.map(_.title).mkString("\n")).map {
          case ("minMpx", _) => "minMpx" -> "2"; case p => p
        }
        status(postAs(app, Some(admin.email), "/admin/rounds/save", fields)) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        val sourceId = DistributionSource.currentList(round.getId).get
        val eligible = DB.readOnly(implicit s => sql"""SELECT page_id FROM round_source_file
          WHERE source_id = $sourceId AND disposition = 'eligible'""".map(_.long(1)).list().toSet)
        val filled = inRound(round.getId)
        val handler = app.injector.instanceOf[RoundDistributionHandler]
        val nothingNew = handler.countNew(round.getId)
        DB.autoCommit(implicit s => sql"DELETE FROM round_image WHERE round_id = ${round.getId} AND page_id = 1".update())
        val oneNew = handler.countNew(round.getId)
        (eligible === Set(1L, 2L, 3L, 4L)) and (filled === Set(1L, 2L, 3L, 4L)) and
          (nothingNew === 0L) and (oneNew === 1L)
      }
    }

    "make one round and no second assignment when submitted twice [R1]" in {
      val images = (1L to 4L).map(id => Image(id, s"File:F$id.jpg", None, None, 1000, 800))
      testDbAppWith(bind[CommonsSource].toInstance(new FakeCommonsSource(images.map(FakeFile(_))))) { implicit app =>
        val (contest, admin) = contestWithFiles(images)
        val fields = listFields(contest.getId, images.map(_.title).mkString("\n")) :+
          ("submitToken" -> "0b9a1a52-4bd4-4d5e-9a57-1f1f4f7d2a10")
        val first = status(postAs(app, Some(admin.email), "/admin/rounds/save", fields))
        val second = status(postAs(app, Some(admin.email), "/admin/rounds/save", fields))
        val rounds = Round.findByContest(contest.getId)
        val rows = DB.readOnly(implicit s => sql"SELECT COUNT(*) FROM round_image WHERE round_id = ${rounds.head.getId}"
          .map(_.int(1)).single().get)
        val versions = DB.readOnly(implicit s => sql"SELECT COUNT(*) FROM round_source".map(_.int(1)).single().get)
        (first === SEE_OTHER) and (second === SEE_OTHER) and (rounds.size === 1) and (rows === 4) and (versions === 1)
      }
    }

    "leave out and list the checked files deleted on Commons since, on Distribute new files" in {
      val images = (1L to 3L).map(id => Image(id, s"File:F$id.jpg", None, None, 1000, 800))
      testDbAppWith(bind[CommonsSource].toInstance(new FakeCommonsSource(images.map(FakeFile(_))))) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        status(postAs(app, Some(admin.email), "/admin/rounds/save",
          listFields(contest.getId, images.map(_.title).mkString("\n")))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        DB.autoCommit { implicit s =>
          sql"DELETE FROM round_image WHERE round_id = ${round.getId} AND page_id IN (2, 3)".update()
          sql"UPDATE images SET deleted_at = NOW(3) WHERE page_id = 2".update()
        }
        app.injector.instanceOf[RoundService].distributeNewFiles(round.getId, admin.id)
        val review = Jsoup.parse(contentAsString(getAs(app, admin, s"/admin/rounds/${round.getId}/review")))
        (inRound(round.getId) === Set(1L, 3L)) and (review.select("#round-review-left-out-list li").asScala.map(_.text) === Seq("File:F2.jpg"))
      }
    }

    "show its source on the review and rounds pages and its list in the form" in {
      val commons = new FakeCommonsSource(Seq(FakeFile(Image(101L, "File:One.jpg", None, None, 1000, 800))))
      testDbAppWith(bind[CommonsSource].toInstance(commons)) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        status(postAs(app, Some(admin.email), "/admin/rounds/save", listFields(contest.getId, "File:One.jpg\n\nhttps://example.org/x"))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        val link = s"/admin/rounds/source/${DistributionSource.currentList(round.getId).get}"
        val rounds = Jsoup.parse(contentAsString(getAs(app, admin, s"/admin/rounds?contestId=${contest.getId}")))
        val edit = Jsoup.parse(contentAsString(getAs(app, admin, s"/admin/rounds/edit?id=${round.getId}&contestId=${contest.getId}")))
        (rounds.select(s"a[href^='$link']").size must be_>=(1)) and
          (edit.select("textarea[name=sourceFileList]").`val`() === "File:One.jpg\nhttps://example.org/x") and
          (edit.select("input[name=sourceMode][value=list][checked]").size === 1) and
          (edit.select("button[name=sourceCheckUi]").size === 0)
      }
    }

    "not be saved by an organizer, another contest's admin or an inactive member, nor on another contest's round [S7]" in {
      testDbAppWith(bind[CommonsSource].toInstance(new FakeCommonsSource(Nil))) { implicit app =>
        val (contest, other) = twoContests()
        val organizer = userDao.create(User("Org", "org@example.com", None, Set("organizer"), contestId = contest.id))
        val outsider = userDao.create(User("Other", "other@example.com", None, Set("admin"), contestId = other.id))
        val inactive = inactiveMember(contest.getId, other.getId)
        val admin = userDao.create(User("Admin", "admin@example.com", None, Set("admin"), contestId = contest.id))
        val foreign = roundDao.create(Round(None, 1, Some("Other"), other.getId))
        val fields = listFields(contest.getId, "File:One.jpg")
        val denied = Seq(organizer -> contest, outsider -> other, inactive -> other).map { case (u, current) =>
          status(postAs(app, Some(u.email), "/admin/rounds/save", fields, Secured.CurrentContestId -> current.getId.toString))
        }
        val onForeign = status(postAs(app, Some(admin.email), "/admin/rounds/save", reapplyFields(foreign, "File:One.jpg")))
        val versions = DB.readOnly(implicit s => sql"SELECT COUNT(*) FROM round_source".map(_.int(1)).single().get)
        (denied === Seq.fill(3)(FORBIDDEN)) and (onForeign must not(beEqualTo(SEE_OTHER))) and
          (Round.findByContest(contest.getId) must beEmpty) and (versions === 0)
      }
    }

    "need the CSRF token to be saved [S7]" in {
      ProductionFilters.withAppWith(Map.empty, bind[CommonsSource].toInstance(new FakeCommonsSource(Nil))) { app =>
        val (contest, admin) = contestWithFiles(Nil)
        val token = CsrfTestApp.token(app)
        val refused = status(browserPost(app, admin, "/admin/rounds/save", token, listFields(contest.getId, "File:One.jpg")))
        (refused === FORBIDDEN) and (Round.findByContest(contest.getId) must beEmpty)
      }
    }

    "take 1,000 long Cyrillic file names through the browser's form [S5]" in {
      val titles = (1 to 1000).map(i => s"File:Церква Святого Миколая Чудотворця в селі Нижній Березів $i.jpg")
      val commons = new FakeCommonsSource(Seq(FakeFile(Image(101L, titles.head, None, None, 1000, 800))), 500)
      ProductionFilters.withAppWith(Map.empty, bind[CommonsSource].toInstance(commons)) { app =>
        val (contest, admin) = contestWithFiles(Nil)
        val token = CsrfTestApp.token(app)
        val saved = status(browserPost(app, admin, "/admin/rounds/save", token,
          ("csrfToken" -> token) +: listFields(contest.getId, titles.mkString("\r\n"))))
        val round = Round.findByContest(contest.getId).headOption
        (saved === SEE_OTHER) and (round.map(r => inRound(r.getId)) === Some(Set(101L))) and
          (round.map(r => outcomes(r).size) === Some(1000))
      }
    }
  }

  /** Commons that fails its lookups while `down`. */
  private class FlakyCommons(files: Seq[FakeFile]) extends FakeCommonsSource(files) {
    @volatile var down = false
    override def filesByTitles(titles: Seq[String], info: Boolean, text: Boolean): Seq[Page] =
      if (down) throw new RuntimeException("Commons is down") else super.filesByTitles(titles, info, text)
  }

  private def twoContests()(implicit app: Application) =
    (contestDao.create(None, "WLE", 2026, "Nepal"), contestDao.create(None, "WLM", 2026, "Nepal"))

  /** An admin of `elsewhere` whose membership of `contestId` gives no role. */
  private def inactiveMember(contestId: Long, elsewhere: Long): User = {
    val user = userDao.create(User("Former", "former@example.com", None, Set("admin"), contestId = Some(elsewhere)))
    UserContestJdbc.createMembership(user.getId, contestId, User.NO_ROLE)
    user
  }

  /** A contest with `images` in its category, and its admin. */
  private def contestWithFiles(images: Seq[Image]) = {
    val contest = contestDao.create(None, "WLE", 2026, "Nepal")
    TestDb.setSource(contest.getId, Some("Category:Contest"))
    if (images.nonEmpty) {
      imageDao.batchInsert(images)
      db.scalikejdbc.CategoryLinkJdbc.addToCategory(contestDao.findById(contest.getId).get.categoryId.get, images)
    }
    (contest, userDao.create(User("Admin", "admin@example.com", None, Set("admin"), contestId = contest.id)))
  }

  /** The round's list lines: their outcomes and the files they name. */
  private def outcomes(round: Round): Seq[(String, Option[Long])] = DB.readOnly { implicit s =>
    val id = DistributionSource.currentList(round.getId).get
    sql"SELECT outcome, page_id FROM round_source_input WHERE source_id = $id ORDER BY line_number"
      .map(rs => rs.string(1) -> rs.longOpt(2)).list()
  }

  private def inRound(roundId: Long): Set[Long] = RoundImageJdbc.byRound(roundId).map(_.pageId).toSet

  private def listFields(contestId: Long, list: String): Seq[(String, String)] =
    Seq("number" -> "0", "name" -> "Final", "contest" -> contestId.toString, "roles" -> "jury", "rates" -> "1",
      "minMpx" -> "No", "minSize" -> "No", "mediaType" -> "all", "sourceMode" -> "list",
      "sourceControlsShown" -> "true", "sourceFileList" -> list)

  private def reapplyFields(round: Round, list: String): Seq[(String, String)] =
    listFields(round.contestId, list).filterNot(_._1 == "number") ++
      Seq("id" -> round.getId.toString, "number" -> round.number.toString, "reapply" -> "true")

  private def getAs(app: Application, user: User, path: String) =
    route(app, FakeRequest(GET, path).withSession(Secured.UserName -> user.email)).get

  private def postAs(app: Application, email: Option[String], path: String, fields: Seq[(String, String)],
      session: (String, String)*) = {
    val request = FakeRequest(POST, path).withFormUrlEncodedBody(fields: _*)
    route(app, email.fold(request)(e => request.withSession(((Secured.UserName -> e) +: session): _*)).withCSRFToken).get
  }

  /** A browser's urlencoded form post, its fields in order, with the session's CSRF token. */
  private def browserPost(app: Application, user: User, path: String, token: String, fields: Seq[(String, String)]) = {
    def enc(text: String) = java.net.URLEncoder.encode(text, "UTF-8")
    val body = ByteString(fields.map { case (k, v) => s"${enc(k)}=${enc(v)}" }.mkString("&"))
    route(app, FakeRequest(POST, path)
      .withHeaders(CONTENT_TYPE -> "application/x-www-form-urlencoded", HOST -> "localhost")
      .withSession(Secured.UserName -> user.email, "csrfToken" -> token), body).get
  }
}
