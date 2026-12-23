package controllers
package round.edit.form

import db.scalikejdbc.{ContestJuryJdbc, Round, RoundImageJdbc, TestDb, User, UserContestJdbc}
import db.scalikejdbc.{FirstUploadJdbc, RoundUser}
import org.intracer.wmua.{ContestJury, Image, UploadWindow}
import org.jsoup.Jsoup
import play.api.Application
import play.api.i18n.{Lang, MessagesApi}
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import services.TopNCandidates
import services.distribution.{DistributionSource, RoundDistributionHandler}
import services.imports.FirstUploadBackfillHandler
import services.imports.{CommonsSource, FakeCommonsSource, FakeFile}
import services.jobs.{JobError, JobScheduler, JobStatus}
import services.{RoundService, TestRoundServices}
import testkit.SharedWikimedia.Fakes
import testkit.TestData
import testkit.TestData.addContestFiles
import testkit.{AppDbSpec, AuthzCast, RulesSection, SerialGroup, Unique}

import java.time.{Instant, LocalDate}

/** A round's upload-date rule (V121, round editing parity R3a; the maintainer's decision 4 of 2026-11-30):
  * chosen on the round form (none, the contest's upload dates, a custom range in the contest's timezone)
  * and saved as the window it applies; a file is taken by its first upload on Commons, the window's end
  * exclusive; files uploaded before, after or at an unknown time are counted apart, and the unknown ones
  * looked up again by every later fill, entering once Commons answers; the same decision in "Count new
  * files", the fill and a re-apply; a list's files get their dispositions; a contest's later change never
  * changes a saved round; a round without a rule is filled as before.
  */
class RoundUploadDatesSpec extends AppDbSpec with SerialGroup {

  override protected def serialReason: String =
    "counts the statements of requests to the app, run on its threads, by ScalikeJDBC's JVM-wide listener"

  // May 2026 in Kyiv is UTC+3: the custom range 1–31 May is [30 April 21:00 UTC, 31 May 21:00 UTC)
  private val periodStart = Instant.parse("2026-04-30T21:00:00Z")
  private val periodEnd = Instant.parse("2026-05-31T21:00:00Z")
  private val inside = Instant.parse("2026-05-10T12:00:00Z")

  /** The example's page ids and titles: its file `n` at `p(n)`, a page id no other example has (testing practices
    * §1.9a), titled `p.title(n)`, with that page id in it, so that no other example's fakes know it (§2.6); the
    * examples name their files by `n`.
    */
  private final class Pages {
    private val first = Unique.pageIds(200).head
    def apply(n: Long): Long = { require(n > 0 && n < 200, s"file $n"); first + n }
    def n(pageId: Long): Long = pageId - first
    def title(n: Long): String = s"File:Upload ${apply(n)}.jpg"
  }

  private def file(n: Long)(implicit p: Pages) = Image(p(n), p.title(n), None, None, 1000, 800)
  private def answer(at: Instant) = Some(CommonsSource.FirstUpload(Some(at), Some("Uploader")))

  /** Commons whose first-upload answers can change between fills: a time, or (`noTime`) a history without
    * one; `down`: every request fails.
    */
  private class Commons(files: Seq[FakeFile]) extends FakeCommonsSource(files) {
    @volatile var answers: Map[Long, Instant] =
      files.flatMap(f => f.firstUpload.flatMap(_.at).map(f.image.pageId -> _)).toMap
    @volatile var noTime: Set[Long] = Set.empty
    @volatile var down: Boolean = false
    @volatile var asked: Seq[Long] = Nil
    override def firstUploads(pageIds: Seq[Long]): CommonsSource.FirstUploads = {
      asked = asked ++ pageIds
      val distinct = pageIds.distinct
      val batches = distinct.grouped(CommonsSource.AuthorBatch).size
      if (down) CommonsSource.FirstUploads(asked = distinct.size, batches = batches, failedBatches = batches,
        reference = Some("ref1"))
      else CommonsSource.FirstUploads(
        distinct.flatMap(id =>
          answers.get(id).map(at => id -> CommonsSource.FirstUpload(Some(at), Some("Uploader")))).toMap ++
          distinct.filter(noTime).map(_ -> CommonsSource.FirstUpload(None, None)),
        asked = distinct.size, batches = batches)
    }
  }

  /** The files stored with the contest, those with a first upload recorded on their shared row. */
  private def contestWithFiles(images: Seq[Image], recorded: Map[Long, Instant])(
      implicit p: Pages): (ContestJury, User) = {
    val contest = TestData.insertContest("WLE", 2026, "Ukraine")
    TestDb.setSource(contest.getId, Some("Category:Contest"))
    if (images.nonEmpty) {
      addContestFiles(contest.getId, images)
    }
    recorded.foreach { case (n, at) =>
      sql"UPDATE images SET first_upload_ms = ${at.toEpochMilli}, first_upload_checked = TRUE WHERE page_id = ${p(n)}"
        .update()
    }
    (contest, TestData.createAccount(User("Admin", Unique.email("admin"), None, Set("admin"), contestId = contest.id)))
  }

  private def baseFields(contestId: Long, mode: String = "all"): Seq[(String, String)] =
    Seq("number" -> "0", "name" -> "Dated", "contest" -> contestId.toString, "roles" -> "jury", "rates" -> "1",
      "minMpx" -> "No", "minSize" -> "No", "mediaType" -> "all", "sourceMode" -> mode, "sourceControlsShown" -> "true")

  private def upload(rule: String, first: String = "", last: String = ""): Seq[(String, String)] =
    Seq("uploadRuleShown" -> "true", "uploadRule" -> rule, "uploadFirstDay" -> first, "uploadLastDay" -> last)

  private def reapplyFields(round: Round, extra: Seq[(String, String)]): Seq[(String, String)] =
    baseFields(round.contestId).filterNot(_._1 == "number") ++
      Seq("id" -> round.getId.toString, "number" -> round.number.toString, "reapply" -> "true") ++ extra

  private def postAs(app: Application, user: Option[User], path: String, fields: Seq[(String, String)]) = {
    val request = FakeRequest(POST, path).withFormUrlEncodedBody(fields: _*)
    route(app, user.fold(request)(u => request.withSession(Secured.UserName -> u.email)).withCSRFToken).get
  }

  private def getAs(app: Application, user: User, path: String) =
    route(app, FakeRequest(GET, path).withSession(Secured.UserName -> user.email)).get

  /** The round's files, by their numbers in the example. */
  private def inRound(roundId: Long)(implicit p: Pages): Set[Long] =
    RoundImageJdbc.byRound(roundId).map(i => p.n(i.pageId)).toSet

  private def fillState(app: Application, round: Round) =
    RoundDistributionHandler.stateOf(RoundService.latestFillJob(round).get)

  "a round with upload dates" should {

    "take only files first uploaded in its custom range, the end exclusive, counting early, late and unknown apart [A-34]" in {
      implicit val p: Pages = new Pages
      val images = (1L to 7L).map(file(_))
      val recorded = Map(1L -> periodStart, 2L -> periodStart.minusMillis(1), 3L -> periodEnd.minusMillis(1),
        4L -> periodEnd,
        // 7: overwritten after the contest; its first upload, the only one stored, is in time
        7L -> inside)
      // 5: unknown, and Commons doesn't answer; 6: unknown, Commons answers in the range
      val commons = new Commons(images.map(i => FakeFile(i, firstUpload = if (i.pageId == p(6)) answer(inside) else None)))
      testDbAppFaking(Fakes.commons(commons)) { implicit app =>
        val (contest, admin) = contestWithFiles(images, recorded)
        val saved = postAs(app, Some(admin), "/admin/rounds/save",
          baseFields(contest.getId) ++ upload("custom", "2026-05-01", "2026-05-31"))
        val savedStatus = status(saved)
        val round = Round.findByContest(contest.getId).head
        val tally = fillState(app, round).pruned.uploads
        val review = Jsoup.parse(contentAsString(getAs(app, admin, s"/admin/rounds/${round.getId}/files")))
        (savedStatus === SEE_OTHER) and
          (round.uploadWindow must beSome(UploadWindow(UploadWindow.Custom, periodStart, periodEnd, contest.zone))) and
          (inRound(round.getId) === Set(1L, 3L, 6L, 7L)) and
          (tally.early === 1) and (tally.late === 1) and (tally.unknown === 1) and
          (tally.unknownTitles === Seq(p.title(5))) and
          // only the unknown files were asked, before the fill
          (commons.asked.map(p.n).toSet === Set(5L, 6L)) and
          (review.select("#round-review-upload-rule").text must contain("Custom upload range")) and
          (review.select("#round-review-upload-rule").text must contain("Europe/Kyiv")) and
          (review.select("#round-review-upload-counts").text must
            contain(
              "1 uploaded before, 1 uploaded after, 1 with the upload time not checked yet, 0 with no upload time on Commons")) and
          (review.select("#round-review-upload-unknown li").text === p.title(5))
      }
    }

    "say on Matching files how many of the round's files have no checked upload time, which a preview looks up, while a change of its files can be previewed (P7b, P10)" in {
      implicit val p: Pages = new Pages
      val images = (1L to 3L).map(file(_))
      val commons = new Commons(images.map(FakeFile(_)))
      testDbAppFaking(Fakes.commons(commons)) { implicit app =>
        val (contest, admin) = contestWithFiles(images, (1L to 3L).map(_ -> inside).toMap)
        val juror =
          TestData.createAccount(User("Juror", Unique.email("juror"), None, Set("jury"), contestId = contest.id))
        // given out, open
        val round = TestRoundServices.roundService().createNewRound(
          Round(None, 0, Some("Dated"), contest.getId,
            active = true,
            uploadWindow = Some(UploadWindow.of(UploadWindow.Custom, LocalDate.of(2026, 5, 1),
              LocalDate.of(2026, 5, 31), contest.zone))),
          Seq(juror.getId))
        val review = s"/admin/rounds/${round.getId}/files"
        val m = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))
        val allChecked = Jsoup.parse(contentAsString(getAs(app, admin, review)))
        // files 1 and 2 kept by a change of the dates while Commons gave no upload time for them
        sql"UPDATE images SET first_upload_ms = NULL, first_upload_checked = FALSE WHERE page_id IN (${p(1)}, ${p(2)})".update()
        var seen = 0
        val previous = GlobalSettings.queryCompletionListener
        GlobalSettings.queryCompletionListener =
          (sql, params, ms) => { synchronized(seen += 1); previous(sql, params, ms) }
        val kept = try Jsoup.parse(contentAsString(getAs(app, admin, review)))
        finally GlobalSettings.queryCompletionListener = previous
        println(s"RoundUploadDatesSpec statements per GET of Matching files (a round given out with a rule, three files): $seen")
        // finalized: no change of its files can be previewed, so no line (and no statement for it)
        DB.localTx(implicit s => Round.setStatus(round.getId, Round.Status.Finalized, None))
        val finalized = Jsoup.parse(contentAsString(getAs(app, admin, review)))
        (inRound(round.getId) === Set(1L, 2L, 3L)) and (allChecked.select(
          "#round-review-upload-unchecked").size === 0) and
          (kept.select("#round-review-upload #round-review-upload-unchecked").text === m("round.review.upload.unchecked",
            2)) and
          (finalized.select("#round-review-upload-rule").size === 1) and
          (finalized.select("#round-review-upload-unchecked").size === 0)
      }
    }

    "look an unknown first upload up again on a later fill, taking the file once Commons answers in the range [A-34]" in {
      implicit val p: Pages = new Pages
      val images = (1L to 2L).map(file(_))
      val commons = new Commons(images.map(FakeFile(_)))
      testDbAppFaking(Fakes.commons(commons)) { implicit app =>
        val (contest, admin) = contestWithFiles(images, Map(1L -> inside))
        status(postAs(app, Some(admin), "/admin/rounds/save",
          baseFields(contest.getId) ++ upload("custom", "2026-05-01", "2026-05-31"))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        val first = inRound(round.getId)
        commons.answers = Map(p(2) -> inside)
        app.injector.instanceOf[RoundService].distributeNewFiles(round.getId, admin.id)
        (first === Set(1L)) and (inRound(round.getId) === Set(1L, 2L)) and
          (FirstUploadJdbc.find(Seq(p(2))).get(p(2)).flatMap(_.at) must beSome(inside))
      }
    }

    "decide each file the same in Count new files, the fill and a re-apply [A-34]" in {
      implicit val p: Pages = new Pages
      val first = (1L to 3L).map(file(_))
      val later = (11L to 15L).map(file(_))
      val recorded = Map(1L -> inside, 2L -> periodStart.minusSeconds(60), 3L -> periodEnd,
        11L -> inside, 12L -> periodStart, 13L -> periodEnd.plusSeconds(1), 14L -> periodStart.minusMillis(1))
      val commons = new Commons((first ++ later).map(FakeFile(_)))
      testDbAppFaking(Fakes.commons(commons)) { implicit app =>
        val (contest, admin) = contestWithFiles(first, recorded.filter(_._1 < 10))
        status(postAs(app, Some(admin), "/admin/rounds/save",
          baseFields(contest.getId) ++ upload("custom", "2026-05-01", "2026-05-31"))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        val filled = inRound(round.getId)
        // new contest files: two in the range, two outside it, one unknown (15)
        addContestFiles(contest.getId, later)
        recorded.filter(_._1 > 10).foreach { case (n, at) =>
          sql"UPDATE images SET first_upload_ms = ${at.toEpochMilli}, first_upload_checked = TRUE WHERE page_id = ${p(n)}"
            .update()
        }
        val counted = app.injector.instanceOf[RoundDistributionHandler].countNew(round.getId)
        val reapplied = status(postAs(app, Some(admin), "/admin/rounds/save",
          reapplyFields(round, upload("custom", "2026-05-01", "2026-05-31"))))
        val tally = fillState(app, round).pruned.uploads
        (filled === Set(1L)) and (counted === 2L) and (reapplied === SEE_OTHER) and
          (inRound(round.getId) === Set(1L, 11L, 12L)) and
          (tally.early === 2) and (tally.late === 2) and (tally.unknown === 1)
      }
    }

    "keep its saved window when the contest's dates change, a re-apply taking the new ones [A-34]" in {
      implicit val p: Pages = new Pages
      val images = (1L to 2L).map(file(_))
      val june = Instant.parse("2026-06-15T12:00:00Z")
      val commons = new Commons(images.map(FakeFile(_)))
      testDbAppFaking(Fakes.commons(commons)) { implicit app =>
        val (contest, admin) = contestWithFiles(images, Map(1L -> inside, 2L -> june))
        TestData.setUploadPeriod(contest.getId, Some(LocalDate.of(2026, 5, 1)), Some(LocalDate.of(2026, 5, 31)),
          "Europe/Kyiv")
        status(postAs(app, Some(admin), "/admin/rounds/save",
          baseFields(contest.getId) ++ upload("contest"))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        val saved = round.uploadWindow
        val before = inRound(round.getId)
        // the contest's period moves to June, in another timezone
        status(postAs(app, Some(admin), s"/contest/${contest.getId}/upload-period",
          Seq("uploadFirstDay" -> "2026-06-01", "uploadLastDay" -> "2026-06-30",
            "timezone" -> "Europe/Warsaw"))) must_== SEE_OTHER
        val kept = Round.findById(round.getId).get.uploadWindow
        val form = Jsoup.parse(contentAsString(getAs(app, admin, s"/admin/rounds/${round.getId}/rules")))
        status(
          postAs(app, Some(admin), "/admin/rounds/save", reapplyFields(round, upload("contest")))) must_== SEE_OTHER
        val reapplied = Round.findById(round.getId).get.uploadWindow
        (saved.map(_.startMs) must beSome(periodStart.toEpochMilli)) and (before === Set(1L)) and (kept === saved) and
          (form.select("#upload-contest-changed").size === 1) and
          (reapplied.map(w => (w.firstDay, w.lastDay, w.zone.getId)) must
            beSome((LocalDate.of(2026, 6, 1), LocalDate.of(2026, 6, 30), "Europe/Warsaw"))) and
          (inRound(round.getId) === Set(2L))
      }
    }

    "show a distributed round's rule in Which files' form, which posts to the preview; a section's save keeping it [A-34]" in {
      implicit val p: Pages = new Pages
      val images = (1L to 2L).map(file(_))
      testDbAppFaking(Fakes.commons(new Commons(images.map(FakeFile(_))))) { implicit app =>
        val (contest, admin) = contestWithFiles(images, Map(1L -> inside, 2L -> inside))
        val window =
          UploadWindow.of(UploadWindow.Custom, LocalDate.of(2026, 5, 1), LocalDate.of(2026, 5, 31), contest.zone)
        val round =
          TestData.insertRound(Round(None, 1, Some("Open"), contest.getId, active = true, uploadWindow = Some(window)))
        val form = Jsoup.parse(contentAsString(getAs(app, admin, s"/admin/rounds/${round.getId}/rules")))
        // a forged choice on a section's save changes nothing: only the preview binds the rule
        val saved = status(postAs(app, Some(admin), "/admin/rounds/save",
          RulesSection.withSection(
            baseFields(contest.getId).filterNot(_._1 == "number") ++ Seq("id" -> round.getId.toString,
              "number" -> "1") ++
              upload("none"))))
        // fields of Which files' own form, the saved rule chosen (design D, step 5, part 3: its change is previewed)
        val which = form.select("#round-rules-files form#round-form")
        (which.select("input[name=uploadRule][checked]").attr("value") === "custom") and
          (which.select("input[name=uploadFirstDay]").attr("value") === "2026-05-01") and
          (which.attr("action") must startWith(s"/admin/rounds/${round.getId}/source/preview")) and
          (form.select("#round-upload-saved").size === 0) and (saved === SEE_OTHER) and
          (Round.findById(round.getId).get.uploadWindow must beSome(window))
      }
    }

    "refuse the contest's dates while it has none, an incomplete or reversed custom range, saving nothing [A-34]" in {
      implicit val p: Pages = new Pages
      testDbAppFaking(Fakes.commons(new Commons(Nil))) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil, Map.empty)
        def refused(extra: Seq[(String, String)], field: String) = {
          val result = postAs(app, Some(admin), "/admin/rounds/save", baseFields(contest.getId) ++ extra)
          val doc = Jsoup.parse(contentAsString(result))
          (status(result) === BAD_REQUEST) and
            (doc.select(s"#${field}-error-0, #${field}_error_0").text must not(beEmpty))
        }
        refused(upload("contest"), "uploadRule") and
          refused(upload("custom", "2026-05-01", ""), "uploadLastDay") and
          refused(upload("custom", "2026-05-31", "2026-05-01"), "uploadLastDay") and
          refused(upload("custom", "20260-05-01", "2026-05-31"), "uploadFirstDay") and
          (Round.findByContest(contest.getId) must beEmpty)
      }
    }

    "show the choice on a new round's form, the contest's dates disabled while it has none [A-34]" in {
      implicit val p: Pages = new Pages
      testDbAppFaking(Fakes.commons(new Commons(Nil))) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil, Map.empty)
        val none = Jsoup.parse(contentAsString(getAs(app, admin, s"/admin/rounds/new?contestId=${contest.getId}")))
        TestData.setUploadPeriod(contest.getId, Some(LocalDate.of(2026, 5, 1)), Some(LocalDate.of(2026, 5, 31)),
          "Europe/Kyiv")
        val some = Jsoup.parse(contentAsString(getAs(app, admin, s"/admin/rounds/new?contestId=${contest.getId}")))
        (none.select("#upload-rule-none[checked]").size === 1) and (none.select(
          "#upload-rule-contest[disabled]").size === 1) and
          (some.select("#upload-rule-contest[disabled]").size === 0) and
          (some.select("#upload-contest-period").text must contain("Europe/Kyiv")) and
          (some.select("a.help-link[data-help-topic=upload-dates]").size === 1)
      }
    }
  }

  "a round without upload dates" should {
    "be filled as before, whatever its files' first uploads, asking Commons nothing [A-34]" in {
      implicit val p: Pages = new Pages
      val images = (1L to 3L).map(file(_))
      val commons = new Commons(images.map(FakeFile(_)))
      testDbAppFaking(Fakes.commons(commons)) { implicit app =>
        val (contest, admin) =
          contestWithFiles(images, Map(1L -> periodStart.minusSeconds(3600), 2L -> periodEnd.plusSeconds(3600)))
        // a form without the choice (an older page), and one with no rule
        status(postAs(app, Some(admin), "/admin/rounds/save", baseFields(contest.getId))) must_== SEE_OTHER
        status(postAs(app, Some(admin), "/admin/rounds/save",
          baseFields(contest.getId).map {
            case ("name", _) => "name" -> "Second"; case p => p
          } ++ upload("none"))) must_== SEE_OTHER
        val rounds = Round.findByContest(contest.getId)
        (rounds.map(_.uploadWindow) === Seq(None, None)) and
          (rounds.map(r => inRound(r.getId)) === Seq(Set(1L, 2L, 3L), Set(1L, 2L, 3L))) and
          (commons.asked must beEmpty) and (rounds.map(r => fillState(app, r).pruned.uploads.isEmpty) === Seq(true, true))
      }
    }
  }

  "a list round with upload dates" should {
    "give its mixed-date files their dispositions, and take an unknown one once a later fill learns it [A-34]" in {
      implicit val p: Pages = new Pages
      val images = (101L to 104L).map(file(_))
      // 101 in the range, 102 before it, 103 after it, 104 unknown (Commons answers no history yet)
      val commons = new Commons(Seq(FakeFile(images(0), firstUpload = answer(inside)),
        FakeFile(images(1), firstUpload = answer(periodStart.minusSeconds(1))),
        FakeFile(images(2), firstUpload = answer(periodEnd)),
        FakeFile(images(3))))
      testDbAppFaking(Fakes.commons(commons)) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil, Map.empty)
        status(postAs(app, Some(admin), "/admin/rounds/save",
          baseFields(contest.getId, "list") ++ Seq("sourceFileList" -> images.map(_.title).mkString("\n")) ++
            upload("custom", "2026-05-01", "2026-05-31"))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        val sourceId = DistributionSource.currentList(round.getId).get
        def dispositions =
          sql"SELECT page_id, disposition FROM round_source_file WHERE source_id = $sourceId ORDER BY page_id"
            .map(rs => p.n(rs.long(1)) -> rs.string(2)).list()
        val resolved = dispositions
        val taken = inRound(round.getId)
        // its lines on Matching files' lines tab (design D, step 4, part 3)
        val page = Jsoup.parse(contentAsString(
          getAs(app, admin, s"/admin/rounds/${round.getId}/files?tab=lines&version=$sourceId&show=ineligible")))
        val review = Jsoup.parse(contentAsString(getAs(app, admin, s"/admin/rounds/${round.getId}/files")))
        commons.answers = commons.answers + (p(104) -> inside)
        app.injector.instanceOf[RoundService].distributeNewFiles(round.getId, admin.id)
        (resolved === Seq(101L -> "eligible", 102L -> "early", 103L -> "late", 104L -> "unknown")) and
          (taken === Set(101L)) and
          (page.text must contain("Not eligible: uploaded before the upload dates")) and
          (page.text must contain("Not eligible: uploaded after the upload dates")) and
          (page.text must contain("Upload time not checked yet")) and
          (review.select("#round-review-upload-counts").text must contain(
            "1 uploaded before, 1 uploaded after, 1 with the upload time not checked yet")) and
          (dispositions === Seq(101L -> "eligible", 102L -> "early", 103L -> "late", 104L -> "eligible")) and
          (inRound(round.getId) === Set(101L, 104L))
      }
    }
  }

  "a round's files with no upload time" should {
    "be counted apart from those not checked yet, never asked again, in the fill and in a list [A-34]" in {
      implicit val p: Pages = new Pages
      val images = (1L to 3L).map(file(_)) ++ Seq(file(101L), file(102L))
      val commons = new Commons(images.map(FakeFile(_)))
      // 2: checked before, no time on Commons; 101 (listed): Commons answers its history with no time
      commons.noTime = Set(p(101))
      commons.answers = Map(p(102) -> inside)
      testDbAppFaking(Fakes.commons(commons)) { implicit app =>
        val (contest, admin) = contestWithFiles(images.take(3), Map(1L -> inside))
        sql"UPDATE images SET first_upload_checked = TRUE WHERE page_id = ${p(2)}".update()
        status(postAs(app, Some(admin), "/admin/rounds/save",
          baseFields(contest.getId) ++ upload("custom", "2026-05-01", "2026-05-31"))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        val tally = fillState(app, round).pruned.uploads
        val review = Jsoup.parse(contentAsString(getAs(app, admin, s"/admin/rounds/${round.getId}/files")))
        val askedForRound = commons.asked
        status(postAs(app, Some(admin), "/admin/rounds/save",
          baseFields(contest.getId, "list").map {
            case ("name", _) => "name" -> "Listed"; case p => p
          } ++ Seq("sourceFileList" -> s"${p.title(101)}\n${p.title(102)}") ++ upload("custom", "2026-05-01",
            "2026-05-31"))) must_== SEE_OTHER
        val listed = Round.findByContest(contest.getId).find(_.name.contains("Listed")).get
        val sourceId = DistributionSource.currentList(listed.getId).get
        val dispositions =
          sql"SELECT page_id, disposition FROM round_source_file WHERE source_id = $sourceId ORDER BY page_id"
            .map(rs => p.n(rs.long(1)) -> rs.string(2)).list()
        val page = Jsoup.parse(contentAsString(
          getAs(app, admin, s"/admin/rounds/${listed.getId}/files?tab=lines&version=$sourceId&show=ineligible")
        ))
        (inRound(round.getId) === Set(1L)) and (tally.noTime === 1) and (tally.unknown === 1) and
          // 2 is never asked: Commons gave its history already; 3 (not checked) is
          (askedForRound.map(p.n).toSet === Set(3L)) and
          (review.select("#round-review-upload-counts").text must contain(
            "1 with the upload time not checked yet, 1 with no upload time on Commons")) and
          (dispositions === Seq(101L -> "no_time", 102L -> "eligible")) and (inRound(listed.getId) === Set(102L)) and
          (page.text must contain("No upload time on Commons"))
      }
    }
  }

  "a fill whose first-upload lookup Commons doesn't answer at all" should {
    "fail at its cursor, and its Retry look the same files up again and finish [A-34]" in {
      implicit val p: Pages = new Pages
      val images = (1L to 2L).map(file(_))
      val commons = new Commons(images.map(FakeFile(_)))
      commons.answers = Map(p(2) -> inside)
      commons.down = true
      testDbAppFaking(Fakes.commons(commons)) { implicit app =>
        val (contest, admin) = contestWithFiles(images, Map(1L -> inside))
        status(postAs(app, Some(admin), "/admin/rounds/save",
          baseFields(contest.getId) ++ upload("custom", "2026-05-01", "2026-05-31"))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        val job = app.injector.instanceOf[RoundService].distributionJob(round.getId).get
        val failed = (job.status, RoundDistributionHandler.stateOf(job).phase,
          job.error.map(JobError.decode(_).key), inRound(round.getId))
        commons.down = false
        val retried = app.injector.instanceOf[JobScheduler].retry(job.id)
        (failed === ((JobStatus.Failed, RoundDistributionHandler.Phase.Uploads,
          Some(FirstUploadBackfillHandler.FailedKey), Set.empty[Long]))) and
          (retried must beRight) and (inRound(round.getId) === Set(1L, 2L))
      }
    }
  }

  "Count new files and the cut list" should {
    "say how many candidates have no recorded upload time yet, which the fill then looks up and takes [A-34]" in {
      implicit val p: Pages = new Pages
      val first = Seq(file(1L))
      val later = Seq(file(11L), file(12L))
      val commons = new Commons((first ++ later).map(FakeFile(_)))
      // 11 is not checked yet; Commons answers it in the range
      commons.answers = Map(p(11) -> inside)
      testDbAppFaking(Fakes.commons(commons)) { implicit app =>
        val (contest, admin) = contestWithFiles(first, Map(1L -> inside))
        status(postAs(app, Some(admin), "/admin/rounds/save",
          baseFields(contest.getId) ++ upload("custom", "2026-05-01", "2026-05-31"))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        addContestFiles(contest.getId, later)
        sql"UPDATE images SET first_upload_ms = ${inside.toEpochMilli}, first_upload_checked = TRUE WHERE page_id = ${p(12)}".update()
        val counted = app.injector.instanceOf[RoundDistributionHandler].countNewDetail(round.getId)
        val json = contentAsJson(getAs(app, admin, s"/admin/rounds/newfiles?id=${round.getId}"))
        app.injector.instanceOf[RoundService].distributeNewFiles(round.getId, admin.id)
        (counted === RoundDistributionHandler.NewFiles(1L, 1L)) and ((json \ "count").as[Long] === 1L) and
          ((json \ "note").as[String] must contain("1 with no recorded upload time yet")) and
          (inRound(round.getId) === Set(1L, 11L, 12L))
      }
    }

    "refuse a top N with a date rule while its ranked files include unchecked ones, the cut list saying so [A-34]" in {
      implicit val p: Pages = new Pages
      val images = (1L to 4L).map(file(_))
      val commons = new Commons(images.map(FakeFile(_)))
      commons.answers = Map(p(2) -> inside)
      testDbAppFaking(Fakes.commons(commons)) { implicit app =>
        // 1 and 3 in the range, 2 not checked yet, 4 late
        val (contest, admin) = contestWithFiles(images, Map(1L -> inside, 3L -> inside, 4L -> periodEnd))
        val jurors =
          Seq("j1", "j2").map(j =>
            TestData.createAccount(User(j, Unique.email(j), None, Set("jury"), contestId = contest.id)))
        val prev =
          TestData.insertRound(Round(None, 1, Some("Rated"), contest.getId, rates = Round.ratesById(10), active = false))
        TestData.addRoundUsers(prev, jurors.map(u => RoundUser(prev.getId, u.getId, "jury", active = true)))
        for ((page, rate) <- Seq(1L -> 9, 2L -> 8, 3L -> 7, 4L -> 6); j <- jurors)
          TestData.insertVote(p(page), rate, j.getId, prev.getId)
        val fields =
          baseFields(contest.getId, "previous") ++ Seq("previousRound[0]" -> prev.getId.toString, "topImages" -> "1")
        val list = route(app,
          FakeRequest(POST, "/admin/rounds/cut-list")
            .withFormUrlEncodedBody((fields ++ upload("custom", "2026-05-01", "2026-05-31")): _*)
            .withSession(Secured.UserName -> admin.email).withHeaders(
              "X-Requested-With" -> "XMLHttpRequest").withCSRFToken)
          .get
        val box = Jsoup.parse(contentAsString(list))
        val refused =
          postAs(app, Some(admin), "/admin/rounds/save", fields ++ upload("custom", "2026-05-01", "2026-05-31"))
        val refusedPage = Jsoup.parse(contentAsString(refused))
        val refusedStatus = status(refused)
        val none = Round.findByContest(contest.getId).size
        // "Save anyway": saved, the fill looks file 2 up and ranks again
        val anyway = status(postAs(app, Some(admin), "/admin/rounds/save",
          fields ++ upload("custom", "2026-05-01", "2026-05-31") ++ Seq("uploadSaveAnyway" -> "true")))
        val dated = Round.findByContest(contest.getId).find(_.id != prev.id).get
        val plain = status(postAs(app, Some(admin), "/admin/rounds/save", fields ++ upload("none")))
        (box.select("#top-n-unchecked").text must contain("1 of these files have no recorded upload time yet")) and
          (refusedStatus === BAD_REQUEST) and
          (refusedPage.select("[id^=topImages_error]").text must contain(
            "Ask the tool's administrators to check first uploads")) and
          (refusedPage.select("[id^=topImages_error]").text must contain(p.title(2))) and
          (refusedPage.select("input#uploadSaveAnyway[type=checkbox]:not([checked])").size === 1) and
          (none === 1) and (anyway === SEE_OTHER) and (inRound(dated.getId) === Set(1L)) and
          (plain === SEE_OTHER) and (Round.findByContest(contest.getId).size === 3)
      }
    }

    "saved anyway, stop the fill with the tie's message when the files it looks up put the cut inside a tie [A-34]" in {
      implicit val p: Pages = new Pages
      val images = (1L to 3L).map(file(_))
      val commons = new Commons(images.map(FakeFile(_)))
      commons.answers = Map(p(2) -> inside)
      testDbAppFaking(Fakes.commons(commons)) { implicit app =>
        // 1 and 3 in the range, 2 not checked yet: ranked without it, N = 2 is no tie; with it, 2 and 3 tie at 8
        val (contest, admin) = contestWithFiles(images, Map(1L -> inside, 3L -> inside))
        val jurors =
          Seq("j1", "j2").map(j =>
            TestData.createAccount(User(j, Unique.email(j), None, Set("jury"), contestId = contest.id)))
        val prev =
          TestData.insertRound(Round(None, 1, Some("Rated"), contest.getId, rates = Round.ratesById(10), active = false))
        TestData.addRoundUsers(prev, jurors.map(u => RoundUser(prev.getId, u.getId, "jury", active = true)))
        for ((page, rate) <- Seq(1L -> 9, 2L -> 8, 3L -> 8); j <- jurors)
          TestData.insertVote(p(page), rate, j.getId, prev.getId)
        val fields =
          baseFields(contest.getId, "previous") ++ Seq("previousRound[0]" -> prev.getId.toString, "topImages" -> "2") ++
            upload("custom", "2026-05-01", "2026-05-31")
        val refused = status(postAs(app, Some(admin), "/admin/rounds/save", fields))
        val saved = status(postAs(app, Some(admin), "/admin/rounds/save", fields ++ Seq("uploadSaveAnyway" -> "true")))
        val round = Round.findByContest(contest.getId).find(_.id != prev.id).get
        val job = app.injector.instanceOf[RoundService].distributionJob(round.getId).get
        val error = job.error.map(JobError.decode)
        (refused === BAD_REQUEST) and (saved === SEE_OTHER) and (job.status === JobStatus.Failed) and
          (error.map(_.key) must beSome(
            beOneOf(TopNCandidates.InTieKey, TopNCandidates.InTieUpperKey))) and
          (inRound(round.getId) must beEmpty)
      }
    }
  }

  "the round form's upload dates" should {
    "be refused, saving nothing, to another contest's admin, an organizer, a juror, an inactive membership and the signed out [A-34]" in {
      implicit val p: Pages = new Pages
      val images = Seq(file(1L))
      testDbAppFaking(Fakes.commons(new Commons(images.map(FakeFile(_))))) { implicit app =>
        val (contest, _) = contestWithFiles(images, Map(1L -> inside))
        val other = TestData.insertContest("WLE", 2026, "Nepal")
        // the admin is contestWithFiles'; the inactive member an admin of the other contest, with no role here
        val cast = AuthzCast(contest.getId, other.getId, inactive = AuthzCast.Inactive.NoRoleHere(User.ADMIN_ROLE),
          root = false, admin = false, tag = Unique.tag()).create()
        val body = baseFields(contest.getId) ++ upload("custom", "2026-05-01", "2026-05-31")
        val refused = Seq(cast.otherAdmin, cast.organizer, cast.juror, cast.inactive.get).map(u =>
          status(postAs(app, Some(u), "/admin/rounds/save", body)))
        val signedOut = postAs(app, None, "/admin/rounds/save", body)
        (refused === Seq(FORBIDDEN, FORBIDDEN, FORBIDDEN, FORBIDDEN)) and (status(signedOut) === SEE_OTHER) and
          (redirectLocation(signedOut) must beSome(startWith("/auth"))) and
          (Round.findByContest(contest.getId) must beEmpty)
      }
    }
  }
}
