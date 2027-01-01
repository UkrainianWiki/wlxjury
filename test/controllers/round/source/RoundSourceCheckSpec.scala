package controllers
package round.source

import db.scalikejdbc.{FirstUploadJdbc, HeldRoundLock}
import db.scalikejdbc.{Round, RoundImageJdbc, TestDb, User, UserContestJdbc}
import org.apache.pekko.util.ByteString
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
import testkit.CleanTablesEachExample
import testkit.SharedWikimedia.Fakes
import testkit.TestData.addContestFiles
import testkit.{AppDbSpec, AuthzCast, CsrfTestApp, Unique}
import testkit.{SerialGroup, TestData}
import ua.org.wikimedia.wlx.jury.Image

import java.net.URLEncoder
import java.time.Instant
import scala.jdk.CollectionConverters._

/** A round whose files come from a pasted list (R1; the maintainer's decisions of 2026-11-29): saved
  * with the round form's one button, its lines looked up on Commons by the round's fill job, its files
  * the eligible ones a line names, never the contest's; its lines browsable, read only, in step 2. Each
  * line's outcome as a value: [[services.distribution.source.ListLineOutcomesUnitSpec]]; here, that they
  * reach the version and the round.
  */
class RoundSourceCheckSpec extends AppDbSpec with SerialGroup with CleanTablesEachExample {
  override protected def serialReason: String =
    "builds and stops a Play app of its own and runs its work on threads of its own"

  override protected def cleanTablesReason: String =
    "its files have fixed Commons titles (File:One.jpg), which a list source finds among every stored file; " +
      "it counts every round_source row and every stored file"

  /** An example's page ids: `pg(n)` the n-th (up to 340) of a block no other example has ([[Unique.pageIds]]), so its
    * files' keys are its own (testing practices §1.9a).
    */
  private final class Pages {
    private val first = Unique.pageIds(341).head
    def apply(n: Long): Long = first + n
  }

  "a list round" should {

    "be saved with the one button and take exactly its 12 listed files of a contest of 340 [A-31]" in {
      val pg = new Pages
      val contestFiles = (pg(1) to pg(340)).map(id => Image(id, s"File:Contest $id.jpg", None, None, 1000, 800))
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
      val pg = new Pages
      val files = Seq(FakeFile(Image(pg(101), "File:One.jpg", None, None, 1000, 800)),
        FakeFile(Image(pg(102), "File:New two.jpg", None, None, 1000, 800)),
        FakeFile(Image(pg(103), "File:New three.jpg", None, None, 1000, 800)),
        FakeFile(Image(pg(104), "File:Something else.jpg", None, None, 1000, 800)))
      // two titles a request: the fill looks the lines up in three chunks, the duplicate of line 6 named in another
      val commons = new FakeCommonsSource(files, maxIdsPerRequest = 2,
        renamed = Map("File:Old two.jpg" -> "File:New two.jpg",
          "File:Old three.jpg" -> "File:New three.jpg", "File:Asked.jpg" -> "File:Something else.jpg")) {
        // Commons gives file 104 for "File:Asked.jpg" without saying which title it answers: no line names it
        override def titleTargets(titles: Seq[String]): Map[String, String] =
          super.titleTargets(titles) - "File:Asked.jpg"
      }
      // the example's own title Commons doesn't know
      val missing = s"File:Missing ${pg(101)}.jpg"
      testDbAppFaking(Fakes.commons(commons).owning(missing)) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        val list = Seq("File:One.jpg", "File:One.jpg", "https://example.org/x", "File:Old two.jpg", "File:Old three.jpg",
          "File:New two.jpg", missing, "File:Asked.jpg").mkString("\n")
        status(postAs(app, Some(admin.email), "/admin/rounds/save", listFields(contest.getId, list))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        (outcomes(round) === Seq("found" -> Some(pg(101)), "duplicate" -> None, "unreadable" -> None,
          "renamed" -> Some(pg(102)), "renamed" -> Some(pg(103)), "duplicate" -> Some(pg(102)), "missing" -> None,
          "unresolved" -> None)) and
          (inRound(round.getId) === Set(pg(101), pg(102), pg(103))) and
          (sql"SELECT page_id FROM images ORDER BY page_id".map(_.long(1)).list() ===
            List(pg(101), pg(102), pg(103)))
      }
    }

    "record the first uploads Commons answered, on the files and in the list's version, the others unchecked [R3]" in {
      val pg = new Pages
      val at = Instant.parse("2020-05-01T12:00:00Z")
      val small = Instant.parse("2019-03-04T05:06:07Z")
      val files = Seq(
        FakeFile(Image(pg(101), "File:One.jpg", None, None, 2000, 1500),
          firstUpload = Some(CommonsSource.FirstUpload(Some(at), Some("Uploader")))),
        // Commons answers no upload history for it
        FakeFile(Image(pg(102), "File:Two.jpg", None, None, 2000, 1500)),
        // not eligible (under 2 Mpx): no shared row, its facts kept in the version only
        FakeFile(Image(pg(103), "File:Small.jpg", None, None, 500, 400),
          firstUpload = Some(CommonsSource.FirstUpload(Some(small), None))))
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(files))) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        val fields = listFields(contest.getId, files.map(_.image.title).mkString("\n")).map {
          case ("minMpx", _) => "minMpx" -> "2"; case p => p
        }
        status(postAs(app, Some(admin.email), "/admin/rounds/save", fields)) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        val sourceId = DistributionSource.currentList(round.getId).get
        val version = sql"""SELECT page_id, disposition, first_upload_ms, original_uploader, first_upload_checked
          FROM round_source_file WHERE source_id = $sourceId ORDER BY page_id"""
          .map(rs => (rs.long(1), rs.string(2), rs.longOpt(3), rs.stringOpt(4), rs.boolean(5))).list()
        (version === Seq((pg(101), "eligible", Some(at.toEpochMilli), Some("Uploader"), true),
          (pg(102), "eligible", None, None, false), (pg(103), "ineligible", Some(small.toEpochMilli), None, true))) and
          (FirstUploadJdbc.find(Seq(pg(101), pg(102), pg(103))) ===
            Map(pg(101) -> FirstUploadJdbc.Checked(Some(at), Some("Uploader")))) and
          (inRound(round.getId) === Set(pg(101), pg(102)))
      }
    }

    "record a listed stored file's first upload without locking the rounds it is in, another contest's too [R3]" in {
      val pg = new Pages
      import scala.concurrent.Await
      import scala.concurrent.duration._
      val at = Instant.parse("2020-05-01T12:00:00Z")
      val image = Image(pg(101), "File:One.jpg", None, None, 2000, 1500)
      val commons =
        new FakeCommonsSource(Seq(FakeFile(image, firstUpload = Some(CommonsSource.FirstUpload(Some(at), Some("Uploader"))))))
      testDbAppFaking(Fakes.commons(commons)) { implicit app =>
        // 101 stored with the contest's files, and in a round of another contest
        val (contest, admin) = contestWithFiles(Seq(image))
        val other = TestData.insertContest("WLM", 2025, "Armenia")
        val otherRound = TestData.insertRound(Round(None, 1, Some("O"), other.getId, active = true))
        sql"INSERT INTO round_image (round_id, page_id, status) VALUES (${otherRound.getId}, ${pg(101)}, 'in')".update()
        // another transaction holds that round for update while the list's fill runs
        val saved = HeldRoundLock.whileHeld(otherRound.getId) {
          Await.result(postAs(app, Some(admin.email), "/admin/rounds/save", listFields(contest.getId, image.title)),
            2.minutes).header.status
        }
        val round = Round.findByContest(contest.getId).headOption
        (saved must beSuccessfulTry(SEE_OTHER)) and (round.map(r => inRound(r.getId)) === Some(Set(pg(101)))) and
          (FirstUploadJdbc.find(Seq(pg(101))) ===
            Map(pg(101) -> FirstUploadJdbc.Checked(Some(at), Some("Uploader"))))
      }
    }

    "look the list up in the job, not on the save: Commons down fails the fill, and its Retry finishes it" in {
      val pg = new Pages
      val commons = new FlakyCommons(Seq(FakeFile(Image(pg(101), "File:One.jpg", None, None, 1000, 800))))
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
          (inRound(round.getId) === Set(pg(101))) and (Round.findById(round.getId).get.inReview must beTrue)
      }
    }

    "take a new list on a re-apply after its creation's fill failed [S2]" in {
      val pg = new Pages
      val commons = new FlakyCommons(Seq(FakeFile(Image(pg(101), "File:One.jpg", None, None, 1000, 800)),
        FakeFile(Image(pg(102), "File:Two.jpg", None, None, 1000, 800))))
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
          (reapplied === SEE_OTHER) and (inRound(round.getId) === Set(pg(101), pg(102)))
      }
    }

    "check an edited list again on a re-apply in review, reconsidering the files it took as not eligible" in {
      val pg = new Pages
      val files = Seq(FakeFile(Image(pg(101), "File:One.jpg", None, None, 1000, 800)),
        FakeFile(Image(pg(102), "File:Two.jpg", None, None, 1200, 900)))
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
        (initially === Set(pg(102))) and (widened === SEE_OTHER) and (inRound(round.getId) === Set(pg(101),
          pg(102))) and
          (DistributionSource.currentList(round.getId) must not(beEqualTo(first)))
      }
    }

    "show its lines in step 2 on Matching files' lines tab, eligible, not eligible and not found, to the contest's admins and organizers only [S7]" in {
      val pg = new Pages
      val files = Seq(
        FakeFile(Image(pg(101), "File:One.jpg", Some("https://upload.wikimedia.org/wikipedia/commons/a/ab/One.jpg"),
          None, 2000, 1600)),
        FakeFile(Image(pg(102), "File:Small.jpg", None, None, 100, 80)))
      // the example's own title Commons doesn't know
      val missingTitle = s"File:Missing ${pg(101)}.jpg"
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(files)).owning(missingTitle)) { implicit app =>
        val (contest, other) = twoContests()
        TestDb.setSource(contest.getId, Some("Category:Contest"))
        // the inactive member: an admin of the other contest, with no role here
        val cast = AuthzCast(contest.getId, other.getId, inactive = AuthzCast.Inactive.NoRoleHere(User.ADMIN_ROLE),
          root = false, tag = Unique.tag()).create()
        val (admin, organizer, juror) = (cast.admin.get, cast.organizer, cast.juror)
        val (outsider, inactive) = (cast.otherAdmin, cast.inactive.get)
        val fields = listFields(contest.getId, s"File:One.jpg\nFile:Small.jpg\n$missingTitle").map {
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
        // 999999: a source version id the database never assigns (testing practices §2.1a)
        val missing = status(browse(Some(admin), contest.getId, s"$link&version=999999"))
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
      // the example's own title Commons doesn't know
      val missing = s"File:Missing ${Unique.next()}.jpg"
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(Nil)).owning(missing)) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        val juror = TestData.createAccount(User("Jury", Unique.email("jury"), None, Set("jury"), contestId = contest.id))
        status(postAs(app, Some(admin.email), "/admin/rounds/save",
          listFields(contest.getId, missing))) must_== SEE_OTHER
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
      val pg = new Pages
      val images = (pg(1) to pg(6)).map(id =>
        Image(id, s"File:F$id.jpg", None, None,
          if (id <= pg(4)) 2000 else 500, if (id <= pg(4)) 1500 else 400))
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(images.map(FakeFile(_))))) { implicit app =>
        val (contest, admin) = contestWithFiles(images)
        val fields = listFields(contest.getId, images.map(_.title).mkString("\n")).map {
          case ("minMpx", _) => "minMpx" -> "2"; case p => p
        }
        status(postAs(app, Some(admin.email), "/admin/rounds/save", fields)) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        val sourceId = DistributionSource.currentList(round.getId).get
        val eligible = sql"""SELECT page_id FROM round_source_file
          WHERE source_id = $sourceId AND disposition = 'eligible'""".map(_.long(1)).list().toSet
        val filled = inRound(round.getId)
        val handler = app.injector.instanceOf[RoundDistributionHandler]
        val nothingNew = handler.countNew(round.getId)
        sql"DELETE FROM round_image WHERE round_id = ${round.getId} AND page_id = ${pg(1)}".update()
        val oneNew = handler.countNew(round.getId)
        (eligible === Set(pg(1), pg(2), pg(3), pg(4))) and (filled === Set(pg(1), pg(2), pg(3), pg(4))) and
          (nothingNew === 0L) and (oneNew === 1L)
      }
    }

    "make one round and no second assignment when submitted twice [R1]" in {
      val pg = new Pages
      val images = (pg(1) to pg(4)).map(id => Image(id, s"File:F$id.jpg", None, None, 1000, 800))
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(images.map(FakeFile(_))))) { implicit app =>
        val (contest, admin) = contestWithFiles(images)
        val fields = listFields(contest.getId, images.map(_.title).mkString("\n")) :+
          ("submitToken" -> "0b9a1a52-4bd4-4d5e-9a57-1f1f4f7d2a10")
        val first = status(postAs(app, Some(admin.email), "/admin/rounds/save", fields))
        val second = status(postAs(app, Some(admin.email), "/admin/rounds/save", fields))
        val rounds = Round.findByContest(contest.getId)
        val rows = sql"SELECT COUNT(*) FROM round_image WHERE round_id = ${rounds.head.getId}"
          .map(_.int(1)).single().get
        val versions = sql"SELECT COUNT(*) FROM round_source".map(_.int(1)).single().get
        (first === SEE_OTHER) and (second === SEE_OTHER) and (rounds.size === 1) and (rows === 4) and (versions === 1)
      }
    }

    "leave out and list the checked files deleted on Commons since, on Distribute new files" in {
      val pg = new Pages
      val images = (pg(1) to pg(3)).map(id => Image(id, s"File:F$id.jpg", None, None, 1000, 800))
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(images.map(FakeFile(_))))) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        status(postAs(app, Some(admin.email), "/admin/rounds/save",
          listFields(contest.getId, images.map(_.title).mkString("\n")))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        sql"DELETE FROM round_image WHERE round_id = ${round.getId} AND page_id IN (${pg(2)}, ${pg(3)})".update()
        sql"UPDATE images SET deleted_at = NOW(3) WHERE page_id = ${pg(2)}".update()
        app.injector.instanceOf[RoundService].distributeNewFiles(round.getId, admin.id)
        val review = Jsoup.parse(contentAsString(getAs(app, admin, s"/admin/rounds/${round.getId}/files")))
        (inRound(round.getId) === Set(pg(1), pg(3))) and
          (review.select("#round-review-left-out-list li").asScala.map(_.text) === Seq(s"File:F${pg(2)}.jpg"))
      }
    }

    "show its source on the review and rounds pages and its list in the form" in {
      val pg = new Pages
      val commons = new FakeCommonsSource(Seq(FakeFile(Image(pg(101), "File:One.jpg", None, None, 1000, 800))))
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
        // no juror; the inactive member: an admin of the other contest, with no role here
        val cast = AuthzCast(contest.getId, other.getId, jurors = Nil,
          inactive = AuthzCast.Inactive.NoRoleHere(User.ADMIN_ROLE), root = false, tag = Unique.tag()).create()
        val (admin, organizer) = (cast.admin.get, cast.organizer)
        val (outsider, inactive) = (cast.otherAdmin, cast.inactive.get)
        val foreign = TestData.insertRound(Round(None, 1, Some("Other"), other.getId))
        val fields = listFields(contest.getId, "File:One.jpg")
        val denied = Seq(organizer -> contest, outsider -> other, inactive -> other).map { case (u, current) =>
          status(
            postAs(app, Some(u.email), "/admin/rounds/save", fields, Secured.CurrentContestId -> current.getId.toString))
        }
        val onForeign =
          status(postAs(app, Some(admin.email), "/admin/rounds/save", reapplyFields(foreign, "File:One.jpg")))
        val versions = sql"SELECT COUNT(*) FROM round_source".map(_.int(1)).single().get
        (denied === Seq.fill(3)(FORBIDDEN)) and (onForeign === FORBIDDEN) and
          (Round.findByContest(contest.getId) must beEmpty) and (versions === 0)
      }
    }

    "not drop a pasted list when another source is chosen, on a new round or a re-apply" in {
      val pg = new Pages
      val files = Seq(FakeFile(Image(pg(101), "File:One.jpg", None, None, 1000, 800)))
      val images = (pg(1) to pg(3)).map(id => Image(id, s"File:F$id.jpg", None, None, 1000, 800))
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
          reapplyFields(round, s"File:One.jpg\nFile:F${pg(1)}.jpg").map {
            case ("sourceMode", _) => "sourceMode" -> "all"; case p => p
          })
        (newRefused === ((BAD_REQUEST, true, 0))) and (status(reapply) === BAD_REQUEST) and
          (Jsoup.parse(contentAsString(reapply)).text must contain(message)) and (inRound(round.getId) === Set(pg(101)))
      }
    }

    "take another source on a re-apply of a list round, its saved list posted back as the form shows it" in {
      val pg = new Pages
      val files = Seq(FakeFile(Image(pg(101), "File:One.jpg", None, None, 1000, 800)),
        FakeFile(Image(pg(102), "File:Two.jpg", None, None, 1000, 800)))
      val images = (pg(1) to pg(3)).map(id => Image(id, s"File:F$id.jpg", None, None, 1000, 800))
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
          (inRound(round.getId) === Set(pg(1), pg(2), pg(3)))
      }
    }

    "not save a new round with no source chosen, nor all contest files with a category it takes files from" in {
      val pg = new Pages
      val images = (pg(1) to pg(3)).map(id => Image(id, s"File:F$id.jpg", None, None, 1000, 800))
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
      val pg = new Pages
      val images = (pg(1) to pg(3)).map(id => Image(id, s"File:F$id.jpg", None, None, 1000, 800))
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(Nil))) { implicit app =>
        val (contest, admin) = contestWithFiles(images)
        val earlier = TestData.insertRound(Round(None, 1, Some("Earlier"), contest.getId, active = true))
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
          (shown("list", s"File:F${pg(1)}.jpg") === ((BAD_REQUEST, 1, true))) and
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
      val pg = new Pages
      val images = (pg(1) to pg(3)).map(id => Image(id, s"File:F$id.jpg", None, None, 1000, 800))
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(images.map(FakeFile(_))))) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        val juror = TestData.createAccount(User("Jury", Unique.email("jury"), None, Set("jury"), contestId = contest.id))
        status(postAs(app, Some(admin.email), "/admin/rounds/save",
          listFields(contest.getId, images.map(_.title).mkString("\n")))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        // file 3 never reaches the jurors: taken out before the distribution, then deleted on Commons
        sql"DELETE FROM round_image WHERE round_id = ${round.getId} AND page_id = ${pg(3)}".update()
        sql"UPDATE images SET deleted_at = NOW(3) WHERE page_id = ${pg(3)}".update()
        val service = app.injector.instanceOf[RoundService]
        service.distributeReviewed(round.getId, admin.id, jurors = Some(Seq(juror.getId)), distribution = Some(1))
        service.distributeNewFiles(round.getId, admin.id)
        val latest = service.distributionJob(round.getId).get
        val review = Jsoup.parse(contentAsString(getAs(app, admin, s"/admin/rounds/${round.getId}/files")))
        // then an "Add files" fill with nothing new: it reads no source, and hides nothing
        service.distributeNewFiles(round.getId, admin.id, titles = Seq(s"File:F${pg(1)}.jpg"), newFiles = false)
        val afterAddFiles = Jsoup.parse(contentAsString(getAs(app, admin, s"/admin/rounds/${round.getId}/files")))
        (Round.findById(round.getId).get.distributing must beFalse) and
          (RoundDistributionHandler.distributeMode(latest) must beTrue) and
          (review.select("#round-review-left-out-list li").asScala.map(_.text) === Seq(s"File:F${pg(3)}.jpg")) and
          (afterAddFiles.select("#round-review-left-out-list li").asScala.map(_.text) === Seq(s"File:F${pg(3)}.jpg"))
      }
    }

    "show an older round's source as its settings establish it: previous rounds, else all contest files" in {
      val pg = new Pages
      val images = (pg(1) to pg(3)).map(id => Image(id, s"File:F$id.jpg", None, None, 1000, 800))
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
          (sql"SELECT COUNT(*) FROM round_source".map(_.int(1)).single() must beSome(0))
      }
    }

    "mark a listed file the tool holds as deleted on Commons, so that count and fill agree" in {
      val pg = new Pages
      val one = Image(pg(101), "File:One.jpg", None, None, 1000, 800)
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(Seq(FakeFile(one))))) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        TestData.insertImages(Seq(one))
        sql"UPDATE images SET deleted_at = NOW(3) WHERE page_id = ${pg(101)}".update()
        status(postAs(app, Some(admin.email), "/admin/rounds/save",
          listFields(contest.getId, "File:One.jpg"))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        val sourceId = DistributionSource.currentList(round.getId).get
        val page = Jsoup.parse(
          contentAsString(getAs(app, admin, s"/admin/rounds/${round.getId}/files?tab=lines&version=$sourceId")))
        val label = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))("round.source.status.deleted")
        (dispositions(sourceId) === Seq(pg(101) -> "deleted")) and (inRound(round.getId) must beEmpty) and
          (app.injector.instanceOf[RoundDistributionHandler].countNew(round.getId) === 0L) and
          (page.select("#round-source-lines tbody td").asScala.map(_.text).toSeq must contain(label))
      }
    }

    "store no shared file row for a listed file that is not eligible" in {
      val pg = new Pages
      val files = Seq(FakeFile(Image(pg(101), "File:Big.jpg", None, None, 2000, 1600)),
        FakeFile(Image(pg(102), "File:Small.jpg", None, None, 100, 80)))
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(files))) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        val fields = listFields(contest.getId, "File:Big.jpg\nFile:Small.jpg").map {
          case ("minMpx", _) => "minMpx" -> "1"; case p => p
        }
        status(postAs(app, Some(admin.email), "/admin/rounds/save", fields)) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        val stored = sql"SELECT page_id FROM images ORDER BY page_id".map(_.long(1)).list()
        (dispositions(DistributionSource.currentList(round.getId).get) === Seq(pg(101) -> "eligible",
          pg(102) -> "ineligible")) and
          (stored === Seq(pg(101)))
      }
    }

    "keep only a round's latest source versions when it is re-applied again and again" in {
      val pg = new Pages
      val files = Seq(FakeFile(Image(pg(101), "File:One.jpg", None, None, 1000, 800)))
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(files))) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        status(postAs(app, Some(admin.email), "/admin/rounds/save",
          listFields(contest.getId, "File:One.jpg"))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        val reapplied = (1 to 4).map(_ =>
          status(postAs(app, Some(admin.email), "/admin/rounds/save", reapplyFields(round, "File:One.jpg"))))
        val versions = sql"SELECT id FROM round_source WHERE round_id = ${round.getId} ORDER BY id"
          .map(_.long(1)).list()
        (reapplied === Seq.fill(4)(SEE_OTHER)) and (versions.size === 3) and
          (DistributionSource.currentList(round.getId) === versions.lastOption) and (inRound(round.getId) === Set(pg(101)))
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
      val pg = new Pages
      val titles = (1 to 1000).map(i => s"File:Церква Святого Миколая Чудотворця в селі Нижній Березів $i.jpg")
      val commons = new FakeCommonsSource(Seq(FakeFile(Image(pg(101), titles.head, None, None, 1000, 800))), 500)
      ProductionFilters.withAppWith(Map.empty, bind[CommonsSource].toInstance(commons)) { app =>
        val (contest, admin) = contestWithFiles(Nil)
        val token = CsrfTestApp.token(app)
        val saved = status(browserPost(app, admin, "/admin/rounds/save", token,
          ("csrfToken" -> token) +: listFields(contest.getId, titles.mkString("\r\n"))))
        val round = Round.findByContest(contest.getId).headOption
        (saved === SEE_OTHER) and (round.map(r => inRound(r.getId)) === Some(Set(pg(101)))) and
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
    (TestData.insertContest("WLE", 2026, "Nepal"), TestData.insertContest("WLM", 2026, "Nepal"))

  /** A contest with `images` in its category, and its admin. */
  private def contestWithFiles(images: Seq[Image]) = {
    val contest = TestData.insertContest("WLE", 2026, "Nepal")
    TestDb.setSource(contest.getId, Some("Category:Contest"))
    if (images.nonEmpty) {
      addContestFiles(contest.getId, images)
    }
    (contest, TestData.createAccount(User("Admin", Unique.email("admin"), None, Set("admin"), contestId = contest.id)))
  }

  /** The round's list lines: their outcomes and the files they name. */
  private def outcomes(round: Round): Seq[(String, Option[Long])] = {
    val id = DistributionSource.currentList(round.getId).get
    sql"SELECT outcome, page_id FROM round_source_input WHERE source_id = $id ORDER BY line_number"
      .map(rs => rs.string(1) -> rs.longOpt(2)).list()
  }

  private def dispositions(sourceId: Long): Seq[(Long, String)] =
    sql"SELECT page_id, disposition FROM round_source_file WHERE source_id = $sourceId ORDER BY page_id"
      .map(rs => rs.long(1) -> rs.string(2)).list()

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
    def enc(text: String) = URLEncoder.encode(text, "UTF-8")
    val body = ByteString(fields.map { case (k, v) => s"${enc(k)}=${enc(v)}" }.mkString("&"))
    route(app,
      FakeRequest(POST, path)
        .withHeaders(CONTENT_TYPE -> "application/x-www-form-urlencoded", HOST -> "localhost")
        .withSession(Secured.UserName -> user.email, "csrfToken" -> token),
      body).get
  }
}
