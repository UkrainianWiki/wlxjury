package controllers
package round.source

import db.scalikejdbc.{Round, RoundImageJdbc, TestDb, User, UserContestJdbc}
import org.apache.pekko.util.ByteString
import org.intracer.wmua.Image
import org.jsoup.Jsoup
import org.scalawiki.dto.Page
import play.api.Application
import play.api.i18n.{Lang, MessagesApi}
import play.api.inject.bind
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import security.ProductionFilters
import services.RoundService
import services.distribution.{DistributionSource, RoundDistributionHandler, RoundSourceSnapshot}
import services.imports.{CommonsSource, FakeCommonsSource, FakeFile}
import services.jobs.{JobScheduler, JobStatus}
import testkit.SharedWikimedia.Fakes
import testkit.TestData
import testkit.{AppDbSpec, CsrfTestApp}

import scala.jdk.CollectionConverters._

/** A round whose files come from a pasted list (R1; the maintainer's decisions of 2026-11-29): saved
  * with the round form's one button, its lines looked up on Commons by the round's fill job, its files
  * the eligible ones a line names, never the contest's; its lines browsable, read only, in step 2. Each
  * line's outcome as a value: [[services.distribution.source.ListLineOutcomesUnitSpec]]; here, that they
  * reach the version and the round.
  */
class RoundSourceCheckSpec extends AppDbSpec {

  "a list round" should {

    "be saved with the one button and take exactly its 12 listed files of a contest of 340 [A-31]" in {
      val contestFiles = (1L to 340L).map(id => Image(id, s"File:Contest $id.jpg", None, None, 1000, 800))
      val listed = (1 to 12).map(i => contestFiles(i * 27))
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(contestFiles.map(FakeFile(_))))) { implicit app =>
        val (contest, admin) = contestWithFiles(contestFiles)
        val saved = postAs(app, Some(admin.email), "/admin/rounds/save",
          listFields(contest.getId, listed.map(_.title).mkString("\n")))
        val savedStatus = status(saved)
        val rounds = Round.findByContest(contest.getId)
        (savedStatus === SEE_OTHER) and (redirectLocation(saved) must beSome(contain("/files"))) and
          (rounds.size === 1) and (inRound(rounds.head.getId) === listed.map(_.pageId).toSet) and
          (rounds.head.inReview must beTrue) and (outcomes(rounds.head).map(_._1).distinct === Seq("found"))
      }
    }

    "record each line's outcome, taking only files a line names, renamed ones by Commons redirects [S1]" in {
      val files = Seq(FakeFile(Image(101L, "File:One.jpg", None, None, 1000, 800)),
        FakeFile(Image(102L, "File:New two.jpg", None, None, 1000, 800)),
        FakeFile(Image(103L, "File:New three.jpg", None, None, 1000, 800)),
        FakeFile(Image(104L, "File:Something else.jpg", None, None, 1000, 800)))
      // two titles a request: the fill looks the lines up in three chunks, the duplicate of line 6 named in another
      val commons = new FakeCommonsSource(files, maxIdsPerRequest = 2,
        renamed = Map("File:Old two.jpg" -> "File:New two.jpg",
          "File:Old three.jpg" -> "File:New three.jpg", "File:Asked.jpg" -> "File:Something else.jpg")) {
        // Commons gives file 104 for "File:Asked.jpg" without saying which title it answers: no line names it
        override def titleTargets(titles: Seq[String]): Map[String, String] =
          super.titleTargets(titles) - "File:Asked.jpg"
      }
      testDbAppFaking(Fakes.commons(commons)) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        val list = Seq("File:One.jpg", "File:One.jpg", "https://example.org/x", "File:Old two.jpg", "File:Old three.jpg",
          "File:New two.jpg", "File:Missing.jpg", "File:Asked.jpg").mkString("\n")
        status(postAs(app, Some(admin.email), "/admin/rounds/save", listFields(contest.getId, list))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        (outcomes(round) === Seq("found" -> Some(101L), "duplicate" -> None, "unreadable" -> None,
          "renamed" -> Some(102L), "renamed" -> Some(103L), "duplicate" -> Some(102L), "missing" -> None,
          "unresolved" -> None)) and
          (inRound(round.getId) === Set(101L, 102L, 103L)) and
          (DB.readOnly(implicit s => sql"SELECT page_id FROM images ORDER BY page_id".map(_.long(1)).list()) ===
            List(101L, 102L, 103L))
      }
    }

    "record the first uploads Commons answered, on the files and in the list's version, the others unchecked [R3]" in {
      val at = java.time.Instant.parse("2020-05-01T12:00:00Z")
      val small = java.time.Instant.parse("2019-03-04T05:06:07Z")
      val files = Seq(
        FakeFile(Image(101L, "File:One.jpg", None, None, 2000, 1500),
          firstUpload = Some(CommonsSource.FirstUpload(Some(at), Some("Uploader")))),
        // Commons answers no upload history for it
        FakeFile(Image(102L, "File:Two.jpg", None, None, 2000, 1500)),
        // not eligible (under 2 Mpx): no shared row, its facts kept in the version only
        FakeFile(Image(103L, "File:Small.jpg", None, None, 500, 400),
          firstUpload = Some(CommonsSource.FirstUpload(Some(small), None))))
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(files))) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        val fields = listFields(contest.getId, files.map(_.image.title).mkString("\n")).map {
          case ("minMpx", _) => "minMpx" -> "2"; case p => p
        }
        status(postAs(app, Some(admin.email), "/admin/rounds/save", fields)) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        val sourceId = DistributionSource.currentList(round.getId).get
        val version = DB.readOnly(implicit s =>
          sql"""SELECT page_id, disposition, first_upload_ms, original_uploader, first_upload_checked
          FROM round_source_file WHERE source_id = $sourceId ORDER BY page_id"""
            .map(rs => (rs.long(1), rs.string(2), rs.longOpt(3), rs.stringOpt(4), rs.boolean(5))).list())
        (version === Seq((101L, "eligible", Some(at.toEpochMilli), Some("Uploader"), true),
          (102L, "eligible", None, None, false), (103L, "ineligible", Some(small.toEpochMilli), None, true))) and
          (db.scalikejdbc.FirstUploadJdbc.find(Seq(101L, 102L, 103L)) ===
            Map(101L -> db.scalikejdbc.FirstUploadJdbc.Checked(Some(at), Some("Uploader")))) and
          (inRound(round.getId) === Set(101L, 102L))
      }
    }

    "record a listed stored file's first upload without locking the rounds it is in, another contest's too [R3]" in {
      import scala.concurrent.Await
      import scala.concurrent.duration._
      val at = java.time.Instant.parse("2020-05-01T12:00:00Z")
      val image = Image(101L, "File:One.jpg", None, None, 2000, 1500)
      val commons =
        new FakeCommonsSource(Seq(FakeFile(image, firstUpload = Some(CommonsSource.FirstUpload(Some(at), Some("Uploader"))))))
      testDbAppFaking(Fakes.commons(commons)) { implicit app =>
        // 101 stored with the contest's files, and in a round of another contest
        val (contest, admin) = contestWithFiles(Seq(image))
        val other = contestDao.create(None, "WLM", 2025, "Armenia")
        val otherRound = roundDao.create(Round(None, 1, Some("O"), other.getId, active = true))
        DB.autoCommit(implicit s =>
          sql"INSERT INTO round_image (round_id, page_id, status) VALUES (${otherRound.getId}, 101, 'in')".update())
        // another transaction holds that round for update while the list's fill runs
        val saved = db.scalikejdbc.HeldRoundLock.whileHeld(otherRound.getId) {
          Await.result(postAs(app, Some(admin.email), "/admin/rounds/save", listFields(contest.getId, image.title)),
            2.minutes).header.status
        }
        val round = Round.findByContest(contest.getId).headOption
        (saved must beSuccessfulTry(SEE_OTHER)) and (round.map(r => inRound(r.getId)) === Some(Set(101L))) and
          (db.scalikejdbc.FirstUploadJdbc.find(Seq(101L)) ===
            Map(101L -> db.scalikejdbc.FirstUploadJdbc.Checked(Some(at), Some("Uploader"))))
      }
    }

    "look the list up in the job, not on the save: Commons down fails the fill, and its Retry finishes it" in {
      val commons = new FlakyCommons(Seq(FakeFile(Image(101L, "File:One.jpg", None, None, 1000, 800))))
      testDbAppFaking(Fakes.commons(commons)) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        commons.down = true
        val saved = status(postAs(app, Some(admin.email), "/admin/rounds/save", listFields(contest.getId, "File:One.jpg")))
        val round = Round.findByContest(contest.getId).head
        val job = app.injector.instanceOf[RoundService].distributionJob(round.getId).get
        val failed = (job.status, outcomes(round))
        commons.down = false
        val retried = app.injector.instanceOf[JobScheduler].retry(job.id)
        (saved === SEE_OTHER) and (failed === (JobStatus.Failed -> Seq(
          "pending" -> None))) and (retried must beRight) and
          (inRound(round.getId) === Set(101L)) and (Round.findById(round.getId).get.inReview must beTrue)
      }
    }

    "take a new list on a re-apply after its creation's fill failed [S2]" in {
      val commons = new FlakyCommons(Seq(FakeFile(Image(101L, "File:One.jpg", None, None, 1000, 800)),
        FakeFile(Image(102L, "File:Two.jpg", None, None, 1000, 800))))
      testDbAppFaking(Fakes.commons(commons)) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        commons.down = true
        status(postAs(app, Some(admin.email), "/admin/rounds/save",
          listFields(contest.getId, "File:One.jpg"))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        commons.down = false
        val edit = Jsoup.parse(contentAsString(getAs(app, admin, s"/admin/rounds/${round.getId}/rules")))
        val reapplied =
          status(postAs(app, Some(admin.email), "/admin/rounds/save", reapplyFields(round, "File:One.jpg\nFile:Two.jpg")))
        (Round.findById(round.getId).get.inReview must beTrue) and (edit.select("input[name=reapply]").size === 1) and
          (reapplied === SEE_OTHER) and (inRound(round.getId) === Set(101L, 102L))
      }
    }

    "check an edited list again on a re-apply in review, reconsidering the files it took as not eligible" in {
      val files = Seq(FakeFile(Image(101L, "File:One.jpg", None, None, 1000, 800)),
        FakeFile(Image(102L, "File:Two.jpg", None, None, 1200, 900)))
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(files))) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        val strict = listFields(contest.getId, "File:One.jpg\r\nFile:Two.jpg").map {
          case ("minMpx", _) => "minMpx" -> "1"; case p => p
        }
        status(postAs(app, Some(admin.email), "/admin/rounds/save", strict)) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        val first = DistributionSource.currentList(round.getId)
        val initially = inRound(round.getId)
        val widened = status(
          postAs(app, Some(admin.email), "/admin/rounds/save", reapplyFields(round, "File:One.jpg\r\nFile:Two.jpg"))
        )
        (initially === Set(102L)) and (widened === SEE_OTHER) and (inRound(round.getId) === Set(101L, 102L)) and
          (DistributionSource.currentList(round.getId) must not(beEqualTo(first)))
      }
    }

    "show its lines in step 2 on Matching files' lines tab, eligible, not eligible and not found, to the contest's admins and organizers only [S7]" in {
      val files = Seq(
        FakeFile(Image(101L, "File:One.jpg", Some("https://upload.wikimedia.org/wikipedia/commons/a/ab/One.jpg"),
          None, 2000, 1600)),
        FakeFile(Image(102L, "File:Small.jpg", None, None, 100, 80)))
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(files))) { implicit app =>
        val (contest, other) = twoContests()
        TestDb.setSource(contest.getId, Some("Category:Contest"))
        val admin = TestData.createAccount(User("Admin", "admin@example.com", None, Set("admin"), contestId = contest.id))
        val organizer =
          TestData.createAccount(User("Org", "org@example.com", None, Set("organizer"), contestId = contest.id))
        val juror = TestData.createAccount(User("Jury", "jury@example.com", None, Set("jury"), contestId = contest.id))
        val outsider =
          TestData.createAccount(User("Other", "other@example.com", None, Set("admin"), contestId = other.id))
        val inactive = inactiveMember(contest.getId, other.getId)
        val fields = listFields(contest.getId, "File:One.jpg\nFile:Small.jpg\nFile:Missing.jpg").map {
          case ("minMpx", _) => "minMpx" -> "1"; case p => p
        }
        status(postAs(app, Some(admin.email), "/admin/rounds/save", fields)) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        val sourceId = DistributionSource.currentList(round.getId).get
        // Matching files' lines tab (design D, step 4, part 3; the page /admin/rounds/source/{id} before, now a redirect:
        // its answers to each account are RoundFilesLinesSpec's), the round's current version
        val link = s"/admin/rounds/${round.getId}/files?tab=lines"
        val review = Jsoup.parse(contentAsString(getAs(app, organizer, s"/admin/rounds/${round.getId}/files")))
        def lines(show: String) = Jsoup.parse(contentAsString(getAs(app, organizer, s"$link&show=$show")))
          .select("#round-source-lines tbody tr").asScala.map(_.attr("data-outcome")).toSeq
        val page = Jsoup.parse(contentAsString(getAs(app, admin, link)))
        def browse(user: Option[User], current: Long, path: String = link) = {
          val request = FakeRequest(GET, path)
          route(app,
            user.fold(request)(u =>
              request.withSession(Secured.UserName -> u.email,
                Secured.CurrentContestId -> current.toString)))
            .get
        }
        val missing = status(browse(Some(admin), contest.getId, s"$link&version=${sourceId + 1000}"))
        val signedOut = browse(None, contest.getId)
        (review.select(s"a[href^='$link']").size must be_>=(1)) and
          (lines("all") === Seq("found", "found", "missing")) and (lines("eligible") === Seq("found")) and
          // All lines with its count too, also beside another tab, and what Line counts said (2026-12-02)
          (page.select("#round-source-tab-all").text must endWith("3")) and
          (Jsoup.parse(contentAsString(getAs(app, organizer, s"$link&show=eligible"))).select(
            "#round-source-tab-all").text must endWith("3")) and
          (page.select("#round-source-line-help").size === 1) and
          // its top bar sticky, the pager in it, as on the other paged pages
          (page.select("body.wlx-topbar-sticky").size === 1) and
          (lines("ineligible") === Seq("found")) and (lines("notfound") === Seq("missing")) and
          (page.select("img.source-thumbnail").size === 1) and
          // a version that doesn't exist: the 404 page; anyone else gets the page's refusal, as on its other tabs
          (missing === NOT_FOUND) and (status(browse(Some(juror), contest.getId)) === FORBIDDEN) and
          (status(browse(Some(outsider), other.getId)) === FORBIDDEN) and
          (status(browse(Some(inactive), other.getId)) === FORBIDDEN) and
          (status(signedOut) === SEE_OTHER) and (redirectLocation(signedOut) must beSome(startWith("/auth")))
      }
    }

    "not be saved empty, with no file name, or over its limits [S5]" in {
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(Nil))) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        def save(list: String) = postAs(app, Some(admin.email), "/admin/rounds/save", listFields(contest.getId, list))
        val messages = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))
        def refusedWith(list: String, key: String, args: Any*) = {
          val response = save(list)
          (status(response) === BAD_REQUEST) and
            (Jsoup.parse(contentAsString(response)).text must contain(messages(key, args: _*)))
        }
        refusedWith("", "round.source.list.required") and
          refusedWith("https://example.org/x", "round.source.list.required") and
          refusedWith((1 to RoundSourceSnapshot.MaxLines + 1).map(i => s"File:$i.jpg").mkString("\n"),
            "round.source.list.too.long",
            RoundSourceSnapshot.MaxLines, RoundSourceSnapshot.MaxChars) and
          // over its characters (only an uploaded file's text can be: a form's body is 2 MB)
          (RoundSourceSnapshot.tooLong("File:" + "a" * (RoundSourceSnapshot.MaxChars + 1) + ".jpg") must beTrue) and
          (RoundSourceSnapshot.MaxLines === 100000) and
          (Round.findByContest(contest.getId) must beEmpty)
      }
    }

    "stay in review with no file when no line names a file, and not be distributed" in {
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(Nil))) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        val juror = TestData.createAccount(User("Jury", "jury@example.com", None, Set("jury"), contestId = contest.id))
        status(postAs(app, Some(admin.email), "/admin/rounds/save",
          listFields(contest.getId, "File:Missing.jpg"))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        val distributed = postAs(app, Some(admin.email), s"/admin/rounds/${round.getId}/distribute",
          Seq("jurorsShown" -> "true", "distribution" -> "1", "jurors[0]" -> juror.getId.toString, "rates" -> "1",
            "jury" -> RoundService.jurySignature(round.getId),
            "ratingSignature" -> RoundService.ratingSignature(round, Nil)))
        status(distributed) // refused before the round is read
        val noFiles = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))("round.next.no.files")
        (Round.findById(round.getId).get.inReview must beTrue) and (inRound(round.getId) must beEmpty) and
          (flash(distributed).get("error") must beSome(noFiles))
      }
    }

    "count, fill and its eligible lines agree for a filtered list [R1]" in {
      val images = (1L to 6L).map(id =>
        Image(id, s"File:F$id.jpg", None, None,
          if (id <= 4) 2000 else 500, if (id <= 4) 1500 else 400))
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(images.map(FakeFile(_))))) { implicit app =>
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
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(images.map(FakeFile(_))))) { implicit app =>
        val (contest, admin) = contestWithFiles(images)
        val fields = listFields(contest.getId, images.map(_.title).mkString("\n")) :+
          ("submitToken" -> "0b9a1a52-4bd4-4d5e-9a57-1f1f4f7d2a10")
        val first = status(postAs(app, Some(admin.email), "/admin/rounds/save", fields))
        val second = status(postAs(app, Some(admin.email), "/admin/rounds/save", fields))
        val rounds = Round.findByContest(contest.getId)
        val rows = DB.readOnly(implicit s =>
          sql"SELECT COUNT(*) FROM round_image WHERE round_id = ${rounds.head.getId}"
            .map(_.int(1)).single().get)
        val versions = DB.readOnly(implicit s => sql"SELECT COUNT(*) FROM round_source".map(_.int(1)).single().get)
        (first === SEE_OTHER) and (second === SEE_OTHER) and (rounds.size === 1) and (rows === 4) and (versions === 1)
      }
    }

    "leave out and list the checked files deleted on Commons since, on Distribute new files" in {
      val images = (1L to 3L).map(id => Image(id, s"File:F$id.jpg", None, None, 1000, 800))
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(images.map(FakeFile(_))))) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        status(postAs(app, Some(admin.email), "/admin/rounds/save",
          listFields(contest.getId, images.map(_.title).mkString("\n")))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        DB.autoCommit { implicit s =>
          sql"DELETE FROM round_image WHERE round_id = ${round.getId} AND page_id IN (2, 3)".update()
          sql"UPDATE images SET deleted_at = NOW(3) WHERE page_id = 2".update()
        }
        app.injector.instanceOf[RoundService].distributeNewFiles(round.getId, admin.id)
        val review = Jsoup.parse(contentAsString(getAs(app, admin, s"/admin/rounds/${round.getId}/files")))
        (inRound(round.getId) === Set(1L, 3L)) and
          (review.select("#round-review-left-out-list li").asScala.map(_.text) === Seq("File:F2.jpg"))
      }
    }

    "show its source on the review and rounds pages and its list in the form" in {
      val commons = new FakeCommonsSource(Seq(FakeFile(Image(101L, "File:One.jpg", None, None, 1000, 800))))
      testDbAppFaking(Fakes.commons(commons)) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        status(postAs(app, Some(admin.email), "/admin/rounds/save",
          listFields(contest.getId, "File:One.jpg\n\nhttps://example.org/x"))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        // its source line links Matching files' lines tab (design D, step 4, part 3)
        val link = s"/admin/rounds/${round.getId}/files?tab=lines"
        val rounds = Jsoup.parse(contentAsString(getAs(app, admin, s"/admin/rounds?contestId=${contest.getId}")))
        val edit = Jsoup.parse(contentAsString(getAs(app, admin, s"/admin/rounds/${round.getId}/rules")))
        (rounds.select(s"a[href^='$link']").size must be_>=(1)) and
          (edit.select("textarea[name=sourceFileList]").`val`() === "File:One.jpg\nhttps://example.org/x") and
          (edit.select("input[name=sourceMode][value=list][checked]").size === 1) and
          (edit.select("button[name=sourceCheckUi]").size === 0)
      }
    }

    "not be saved by an organizer, another contest's admin or an inactive member, nor on another contest's round [S7]" in {
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(Nil))) { implicit app =>
        val (contest, other) = twoContests()
        val organizer =
          TestData.createAccount(User("Org", "org@example.com", None, Set("organizer"), contestId = contest.id))
        val outsider =
          TestData.createAccount(User("Other", "other@example.com", None, Set("admin"), contestId = other.id))
        val inactive = inactiveMember(contest.getId, other.getId)
        val admin = TestData.createAccount(User("Admin", "admin@example.com", None, Set("admin"), contestId = contest.id))
        val foreign = roundDao.create(Round(None, 1, Some("Other"), other.getId))
        val fields = listFields(contest.getId, "File:One.jpg")
        val denied = Seq(organizer -> contest, outsider -> other, inactive -> other).map { case (u, current) =>
          status(
            postAs(app, Some(u.email), "/admin/rounds/save", fields, Secured.CurrentContestId -> current.getId.toString))
        }
        val onForeign =
          status(postAs(app, Some(admin.email), "/admin/rounds/save", reapplyFields(foreign, "File:One.jpg")))
        val versions = DB.readOnly(implicit s => sql"SELECT COUNT(*) FROM round_source".map(_.int(1)).single().get)
        (denied === Seq.fill(3)(FORBIDDEN)) and (onForeign === FORBIDDEN) and
          (Round.findByContest(contest.getId) must beEmpty) and (versions === 0)
      }
    }

    "not drop a pasted list when another source is chosen, on a new round or a re-apply" in {
      val files = Seq(FakeFile(Image(101L, "File:One.jpg", None, None, 1000, 800)))
      val images = (1L to 3L).map(id => Image(id, s"File:F$id.jpg", None, None, 1000, 800))
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(files))) { implicit app =>
        val (contest, admin) = contestWithFiles(images)
        val message = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))("round.source.list.unused")
        val allWithList = postAs(app, Some(admin.email), "/admin/rounds/save",
          listFields(contest.getId, "File:One.jpg").map { case ("sourceMode", _) => "sourceMode" -> "all"; case p => p })
        val newRefused = (status(allWithList), Jsoup.parse(contentAsString(allWithList)).text.contains(message),
          Round.findByContest(contest.getId).size)
        status(postAs(app, Some(admin.email), "/admin/rounds/save",
          listFields(contest.getId, "File:One.jpg"))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        // a list other than the round's saved one
        val reapply = postAs(app, Some(admin.email), "/admin/rounds/save",
          reapplyFields(round, "File:One.jpg\nFile:F1.jpg").map {
            case ("sourceMode", _) => "sourceMode" -> "all"; case p => p
          })
        (newRefused === ((BAD_REQUEST, true, 0))) and (status(reapply) === BAD_REQUEST) and
          (Jsoup.parse(contentAsString(reapply)).text must contain(message)) and (inRound(round.getId) === Set(101L))
      }
    }

    "take another source on a re-apply of a list round, its saved list posted back as the form shows it" in {
      val files = Seq(FakeFile(Image(101L, "File:One.jpg", None, None, 1000, 800)),
        FakeFile(Image(102L, "File:Two.jpg", None, None, 1000, 800)))
      val images = (1L to 3L).map(id => Image(id, s"File:F$id.jpg", None, None, 1000, 800))
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(files))) { implicit app =>
        val (contest, admin) = contestWithFiles(images)
        status(postAs(app, Some(admin.email), "/admin/rounds/save",
          listFields(contest.getId, "File:One.jpg\n\n  File:Two.jpg"))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        val edit = Jsoup.parse(contentAsString(getAs(app, admin, s"/admin/rounds/${round.getId}/rules")))
        // the hidden list box is posted (without a script, or by one that keeps a list with text), as a browser
        // posts a textarea: CRLF line endings
        val shown = edit.select("textarea[name=sourceFileList]").text
        val posted = edit.select("textarea[name=sourceFileList]").first.wholeText.replace("\n", "\r\n")
        val reapplied = postAs(app, Some(admin.email), "/admin/rounds/save",
          reapplyFields(round, posted).map { case ("sourceMode", _) => "sourceMode" -> "all"; case p => p })
        (shown must contain("File:Two.jpg")) and (status(reapplied) === SEE_OTHER) and
          (DistributionSource.currentSource(round.getId).map(_._2) must beSome("all")) and
          (inRound(round.getId) === Set(1L, 2L, 3L))
      }
    }

    "not save a new round with no source chosen, nor all contest files with a category it takes files from" in {
      val images = (1L to 3L).map(id => Image(id, s"File:F$id.jpg", None, None, 1000, 800))
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(Nil))) { implicit app =>
        val (contest, admin) = contestWithFiles(images)
        val messages = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))
        val plain =
          listFields(contest.getId, "").filterNot(p => Set("sourceMode", "sourceControlsShown", "sourceFileList")(p._1))
        val none = postAs(app, Some(admin.email), "/admin/rounds/save", plain)
        val allInCategory = postAs(app, Some(admin.email), "/admin/rounds/save",
          plain ++ Seq("sourceControlsShown" -> "true", "sourceMode" -> "all", "source" -> "Category:Some"))
        (status(none) === BAD_REQUEST) and
          (Jsoup.parse(contentAsString(none)).text must contain(messages("round.source.mode.required"))) and
          (status(allInCategory) === BAD_REQUEST) and
          (Jsoup.parse(contentAsString(allInCategory)).text must contain(messages("round.source.all.category"))) and
          (Round.findByContest(contest.getId) must beEmpty)
      }
    }

    "say at the previous rounds that they don't go with another source, and show them" in {
      val images = (1L to 3L).map(id => Image(id, s"File:F$id.jpg", None, None, 1000, 800))
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(Nil))) { implicit app =>
        val (contest, admin) = contestWithFiles(images)
        val earlier = roundDao.create(Round(None, 1, Some("Earlier"), contest.getId, active = true))
        val message = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))("round.source.previous.unused")
        // posted as a page without its script posts them: the previous rounds left in their hidden panel
        def save(mode: String, list: String) = postAs(app, Some(admin.email), "/admin/rounds/save",
          listFields(contest.getId, list).map { case ("sourceMode", _) => "sourceMode" -> mode; case p => p } :+
            ("previousRound[0]" -> earlier.getId.toString))
        def shown(mode: String, list: String) = {
          val response = save(mode, list)
          val page = Jsoup.parse(contentAsString(response))
          (status(response), page.select("#source-panel-previous.round-source-panel-error").size,
            page.select("#source-panel-previous").text.contains(message))
        }
        // the category source with no category the round takes files from: both refusals at once
        val required = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))("round.source.mode.required")
        val category = save("category", "")
        val categoryPage = Jsoup.parse(contentAsString(category))
        (shown("all", "") === ((BAD_REQUEST, 1, true))) and
          (shown("list", "File:F1.jpg") === ((BAD_REQUEST, 1, true))) and
          (shown("category", "") === ((BAD_REQUEST, 1, true))) and
          (categoryPage.select("#sourceMode_field").text must contain(required)) and
          (Round.findByContest(contest.getId).map(_.getId) === Seq(earlier.getId))
      }
    }

    "mark the source's radio buttons invalid, and describe the group by its error" in {
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(Nil))) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        val fields = listFields(contest.getId, "").filterNot(p => Set("sourceMode", "sourceFileList")(p._1))
        val page = Jsoup.parse(contentAsString(postAs(app, Some(admin.email), "/admin/rounds/save", fields)))
        val group = page.select("fieldset#sourceMode_field")
        (group.attr("aria-invalid") === "") and (group.attr("aria-describedby") === "sourceMode-error-0") and
          (page.select("#sourceMode-error-0").size === 1) and
          // all, category, Commons category (R6b), previous, list
          (page.select("input[name=sourceMode][aria-invalid=true]").size === 5)
      }
    }

    "keep the files left out by a distributed round's Distribute new files on its review page" in {
      val images = (1L to 3L).map(id => Image(id, s"File:F$id.jpg", None, None, 1000, 800))
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(images.map(FakeFile(_))))) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        val juror = TestData.createAccount(User("Jury", "jury@example.com", None, Set("jury"), contestId = contest.id))
        status(postAs(app, Some(admin.email), "/admin/rounds/save",
          listFields(contest.getId, images.map(_.title).mkString("\n")))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        // file 3 never reaches the jurors: taken out before the distribution, then deleted on Commons
        DB.autoCommit { implicit s =>
          sql"DELETE FROM round_image WHERE round_id = ${round.getId} AND page_id = 3".update()
          sql"UPDATE images SET deleted_at = NOW(3) WHERE page_id = 3".update()
        }
        val service = app.injector.instanceOf[RoundService]
        service.distributeReviewed(round.getId, admin.id, jurors = Some(Seq(juror.getId)), distribution = Some(1))
        service.distributeNewFiles(round.getId, admin.id)
        val latest = service.distributionJob(round.getId).get
        val review = Jsoup.parse(contentAsString(getAs(app, admin, s"/admin/rounds/${round.getId}/files")))
        // then an "Add files" fill with nothing new: it reads no source, and hides nothing
        service.distributeNewFiles(round.getId, admin.id, titles = Seq("File:F1.jpg"), newFiles = false)
        val afterAddFiles = Jsoup.parse(contentAsString(getAs(app, admin, s"/admin/rounds/${round.getId}/files")))
        (Round.findById(round.getId).get.distributing must beFalse) and
          (RoundDistributionHandler.distributeMode(latest) must beTrue) and
          (review.select("#round-review-left-out-list li").asScala.map(_.text) === Seq("File:F3.jpg")) and
          (afterAddFiles.select("#round-review-left-out-list li").asScala.map(_.text) === Seq("File:F3.jpg"))
      }
    }

    "show an older round's source as its settings establish it: previous rounds, else all contest files" in {
      val images = (1L to 3L).map(id => Image(id, s"File:F$id.jpg", None, None, 1000, 800))
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(Nil))) { implicit app =>
        val (contest, admin) = contestWithFiles(images)
        val service = app.injector.instanceOf[RoundService]
        val first =
          service.submit(Round(None, 0, Some("Old one"), contest.getId, active = true), Nil, review = true).round
        val second = service.submit(
          Round(None, 0, Some("Old two"), contest.getId, active = true,
            previous = Some(first.getId.toString)),
          Nil, review = true).round
        val messages = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))
        val rounds = Jsoup.parse(contentAsString(getAs(app, admin, s"/admin/rounds?contestId=${contest.getId}")))
        def summary(r: Round) = rounds.select(s"#round-${r.getId} .round-source-summary").text
        val edit = Jsoup.parse(contentAsString(getAs(app, admin, s"/admin/rounds/${second.getId}/rules")))
        val editFirst = Jsoup.parse(contentAsString(getAs(app, admin, s"/admin/rounds/${first.getId}/rules")))
        (summary(first) === messages("round.source.summary.all")) and
          (editFirst.select("input[name=sourceMode][value=all][checked]").size === 1) and
          (summary(second) === messages("round.source.summary.previous")) and
          (edit.select("input[name=sourceMode][value=previous][checked]").size === 1) and
          (DB.readOnly(implicit s => sql"SELECT COUNT(*) FROM round_source".map(_.int(1)).single()) must beSome(0))
      }
    }

    "mark a listed file the tool holds as deleted on Commons, so that count and fill agree" in {
      val one = Image(101L, "File:One.jpg", None, None, 1000, 800)
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(Seq(FakeFile(one))))) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        imageDao.batchInsert(Seq(one))
        DB.autoCommit(implicit s => sql"UPDATE images SET deleted_at = NOW(3) WHERE page_id = 101".update())
        status(postAs(app, Some(admin.email), "/admin/rounds/save",
          listFields(contest.getId, "File:One.jpg"))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        val sourceId = DistributionSource.currentList(round.getId).get
        val page = Jsoup.parse(
          contentAsString(getAs(app, admin, s"/admin/rounds/${round.getId}/files?tab=lines&version=$sourceId")))
        val label = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))("round.source.status.deleted")
        (dispositions(sourceId) === Seq(101L -> "deleted")) and (inRound(round.getId) must beEmpty) and
          (app.injector.instanceOf[RoundDistributionHandler].countNew(round.getId) === 0L) and
          (page.select("#round-source-lines tbody td").asScala.map(_.text).toSeq must contain(label))
      }
    }

    "store no shared file row for a listed file that is not eligible" in {
      val files = Seq(FakeFile(Image(101L, "File:Big.jpg", None, None, 2000, 1600)),
        FakeFile(Image(102L, "File:Small.jpg", None, None, 100, 80)))
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(files))) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        val fields = listFields(contest.getId, "File:Big.jpg\nFile:Small.jpg").map {
          case ("minMpx", _) => "minMpx" -> "1"; case p => p
        }
        status(postAs(app, Some(admin.email), "/admin/rounds/save", fields)) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        val stored = DB.readOnly(implicit s => sql"SELECT page_id FROM images ORDER BY page_id".map(_.long(1)).list())
        (dispositions(DistributionSource.currentList(round.getId).get) === Seq(101L -> "eligible",
          102L -> "ineligible")) and
          (stored === Seq(101L))
      }
    }

    "keep only a round's latest source versions when it is re-applied again and again" in {
      val files = Seq(FakeFile(Image(101L, "File:One.jpg", None, None, 1000, 800)))
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(files))) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        status(postAs(app, Some(admin.email), "/admin/rounds/save",
          listFields(contest.getId, "File:One.jpg"))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        val reapplied = (1 to 4).map(_ =>
          status(postAs(app, Some(admin.email), "/admin/rounds/save", reapplyFields(round, "File:One.jpg"))))
        val versions = DB.readOnly(implicit s =>
          sql"SELECT id FROM round_source WHERE round_id = ${round.getId} ORDER BY id"
            .map(_.long(1)).list())
        (reapplied === Seq.fill(4)(SEE_OTHER)) and (versions.size === 3) and
          (DistributionSource.currentList(round.getId) === versions.lastOption) and (inRound(round.getId) === Set(101L))
      }
    }

    "need the CSRF token to be saved [S7]" in {
      ProductionFilters.withAppWith(Map.empty, bind[CommonsSource].toInstance(new FakeCommonsSource(Nil))) { app =>
        val (contest, admin) = contestWithFiles(Nil)
        val token = CsrfTestApp.token(app)
        val refused =
          status(browserPost(app, admin, "/admin/rounds/save", token, listFields(contest.getId, "File:One.jpg")))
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
    val user =
      TestData.createAccount(User("Former", "former@example.com", None, Set("admin"), contestId = Some(elsewhere)))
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
    (contest, TestData.createAccount(User("Admin", "admin@example.com", None, Set("admin"), contestId = contest.id)))
  }

  /** The round's list lines: their outcomes and the files they name. */
  private def outcomes(round: Round): Seq[(String, Option[Long])] = DB.readOnly { implicit s =>
    val id = DistributionSource.currentList(round.getId).get
    sql"SELECT outcome, page_id FROM round_source_input WHERE source_id = $id ORDER BY line_number"
      .map(rs => rs.string(1) -> rs.longOpt(2)).list()
  }

  private def dispositions(sourceId: Long): Seq[(Long, String)] = DB.readOnly(implicit s =>
    sql"SELECT page_id, disposition FROM round_source_file WHERE source_id = $sourceId ORDER BY page_id"
      .map(rs => rs.long(1) -> rs.string(2)).list())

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
    route(app,
      email.fold(request)(e => request.withSession(((Secured.UserName -> e) +: session): _*)).withCSRFToken).get
  }

  /** A browser's urlencoded form post, its fields in order, with the session's CSRF token. */
  private def browserPost(app: Application, user: User, path: String, token: String, fields: Seq[(String, String)]) = {
    def enc(text: String) = java.net.URLEncoder.encode(text, "UTF-8")
    val body = ByteString(fields.map { case (k, v) => s"${enc(k)}=${enc(v)}" }.mkString("&"))
    route(app,
      FakeRequest(POST, path)
        .withHeaders(CONTENT_TYPE -> "application/x-www-form-urlencoded", HOST -> "localhost")
        .withSession(Secured.UserName -> user.email, "csrfToken" -> token),
      body).get
  }
}
