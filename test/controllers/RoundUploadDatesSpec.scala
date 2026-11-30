package controllers

import db.scalikejdbc.{ContestJuryJdbc, PlayTestDb, Round, RoundImageJdbc, TestDb, User, UserContestJdbc}
import org.intracer.wmua.{ContestJury, Image, UploadWindow}
import org.jsoup.Jsoup
import play.api.Application
import play.api.inject.bind
import play.api.test.CSRFTokenHelper._
import play.api.test.{FakeRequest, PlaySpecification}
import scalikejdbc._
import services.RoundService
import services.distribution.{DistributionSource, RoundDistributionHandler}
import services.imports.{CommonsSource, FakeCommonsSource, FakeFile}

import java.time.{Instant, LocalDate}

/** A round's upload-date rule (V121, round editing parity R3a; the maintainer's decision 4 of 2026-11-30):
  * chosen on the round form (none, the contest's upload dates, a custom range in the contest's timezone)
  * and saved as the window it applies; a file is taken by its first upload on Commons, the window's end
  * exclusive; files uploaded before, after or at an unknown time are counted apart, and the unknown ones
  * looked up again by every later fill, entering once Commons answers; the same decision in "Count new
  * files", the fill and a re-apply; a list's files get their dispositions; a contest's later change never
  * changes a saved round; a round without a rule is filled as before.
  */
class RoundUploadDatesSpec extends PlaySpecification with PlayTestDb {
  sequential

  // May 2026 in Kyiv is UTC+3: the custom range 1–31 May is [30 April 21:00 UTC, 31 May 21:00 UTC)
  private val periodStart = Instant.parse("2026-04-30T21:00:00Z")
  private val periodEnd = Instant.parse("2026-05-31T21:00:00Z")
  private val inside = Instant.parse("2026-05-10T12:00:00Z")

  private def file(id: Long) = Image(id, s"File:Upload $id.jpg", None, None, 1000, 800)
  private def answer(at: Instant) = Some(CommonsSource.FirstUpload(Some(at), Some("Uploader")))

  /** Commons whose first-upload answers can change between fills. */
  private class Commons(files: Seq[FakeFile]) extends FakeCommonsSource(files) {
    @volatile var answers: Map[Long, Instant] = files.flatMap(f => f.firstUpload.flatMap(_.at).map(f.image.pageId -> _)).toMap
    @volatile var asked: Seq[Long] = Nil
    override def firstUploads(pageIds: Seq[Long]): CommonsSource.FirstUploads = {
      asked = asked ++ pageIds
      val distinct = pageIds.distinct
      CommonsSource.FirstUploads(distinct.flatMap(id => answers.get(id).map(at => id -> CommonsSource.FirstUpload(Some(at), Some("Uploader")))).toMap,
        asked = distinct.size, batches = distinct.grouped(CommonsSource.AuthorBatch).size)
    }
  }

  /** The files stored with the contest, those with a first upload recorded on their shared row. */
  private def contestWithFiles(images: Seq[Image], recorded: Map[Long, Instant]): (ContestJury, User) = {
    val contest = contestDao.create(None, "WLE", 2026, "Ukraine")
    TestDb.setSource(contest.getId, Some("Category:Contest"))
    if (images.nonEmpty) {
      imageDao.batchInsert(images)
      db.scalikejdbc.CategoryLinkJdbc.addToCategory(contestDao.findById(contest.getId).get.categoryId.get, images)
    }
    DB.autoCommit { implicit s =>
      recorded.foreach { case (id, at) =>
        sql"UPDATE images SET first_upload_ms = ${at.toEpochMilli}, first_upload_checked = TRUE WHERE page_id = $id".update()
      }
    }
    (contest, userDao.create(User("Admin", "admin@example.com", None, Set("admin"), contestId = contest.id)))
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

  private def inRound(roundId: Long): Set[Long] = RoundImageJdbc.byRound(roundId).map(_.pageId).toSet

  private def fillState(app: Application, round: Round) =
    RoundDistributionHandler.stateOf(RoundService.latestFillJob(round).get)

  "a round with upload dates" should {

    "take only files first uploaded in its custom range, the end exclusive, counting early, late and unknown apart [A-34]" in {
      val images = (1L to 7L).map(file)
      val recorded = Map(1L -> periodStart, 2L -> periodStart.minusMillis(1), 3L -> periodEnd.minusMillis(1), 4L -> periodEnd,
        // 7: overwritten after the contest; its first upload, the only one stored, is in time
        7L -> inside)
      // 5: unknown, and Commons doesn't answer; 6: unknown, Commons answers in the range
      val commons = new Commons(images.map(i => FakeFile(i, firstUpload = if (i.pageId == 6L) answer(inside) else None)))
      testDbAppWith(bind[CommonsSource].toInstance(commons)) { implicit app =>
        val (contest, admin) = contestWithFiles(images, recorded)
        val saved = postAs(app, Some(admin), "/admin/rounds/save",
          baseFields(contest.getId) ++ upload("custom", "2026-05-01", "2026-05-31"))
        val savedStatus = status(saved)
        val round = Round.findByContest(contest.getId).head
        val tally = fillState(app, round).pruned.uploads
        val review = Jsoup.parse(contentAsString(getAs(app, admin, s"/admin/rounds/${round.getId}/review")))
        (savedStatus === SEE_OTHER) and
          (round.uploadWindow must beSome(UploadWindow(UploadWindow.Custom, periodStart, periodEnd, contest.zone))) and
          (inRound(round.getId) === Set(1L, 3L, 6L, 7L)) and
          (tally.early === 1) and (tally.late === 1) and (tally.unknown === 1) and
          (tally.unknownTitles === Seq("File:Upload 5.jpg")) and
          // only the unknown files were asked, before the fill
          (commons.asked.toSet === Set(5L, 6L)) and
          (review.select("#round-review-upload-rule").text must contain("Custom upload range")) and
          (review.select("#round-review-upload-rule").text must contain("Europe/Kyiv")) and
          (review.select("#round-review-upload-counts").text must contain("1 uploaded before, 1 uploaded after, 1 with upload time unknown")) and
          (review.select("#round-review-upload-unknown li").text === "File:Upload 5.jpg")
      }
    }

    "look an unknown first upload up again on a later fill, taking the file once Commons answers in the range [A-34]" in {
      val images = (1L to 2L).map(file)
      val commons = new Commons(images.map(FakeFile(_)))
      testDbAppWith(bind[CommonsSource].toInstance(commons)) { implicit app =>
        val (contest, admin) = contestWithFiles(images, Map(1L -> inside))
        status(postAs(app, Some(admin), "/admin/rounds/save",
          baseFields(contest.getId) ++ upload("custom", "2026-05-01", "2026-05-31"))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        val first = inRound(round.getId)
        commons.answers = Map(2L -> inside)
        app.injector.instanceOf[RoundService].distributeNewFiles(round.getId, admin.id)
        (first === Set(1L)) and (inRound(round.getId) === Set(1L, 2L)) and
          (db.scalikejdbc.FirstUploadJdbc.find(Seq(2L)).get(2L).flatMap(_.at) must beSome(inside))
      }
    }

    "decide each file the same in Count new files, the fill and a re-apply [A-34]" in {
      val first = (1L to 3L).map(file)
      val later = (11L to 15L).map(file)
      val recorded = Map(1L -> inside, 2L -> periodStart.minusSeconds(60), 3L -> periodEnd,
        11L -> inside, 12L -> periodStart, 13L -> periodEnd.plusSeconds(1), 14L -> periodStart.minusMillis(1))
      val commons = new Commons((first ++ later).map(FakeFile(_)))
      testDbAppWith(bind[CommonsSource].toInstance(commons)) { implicit app =>
        val (contest, admin) = contestWithFiles(first, recorded.filter(_._1 < 10))
        status(postAs(app, Some(admin), "/admin/rounds/save",
          baseFields(contest.getId) ++ upload("custom", "2026-05-01", "2026-05-31"))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        val filled = inRound(round.getId)
        // new contest files: two in the range, two outside it, one unknown (15)
        imageDao.batchInsert(later)
        db.scalikejdbc.CategoryLinkJdbc.addToCategory(contestDao.findById(contest.getId).get.categoryId.get, later)
        DB.autoCommit(implicit s => recorded.filter(_._1 > 10).foreach { case (id, at) =>
          sql"UPDATE images SET first_upload_ms = ${at.toEpochMilli}, first_upload_checked = TRUE WHERE page_id = $id".update()
        })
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
      val images = (1L to 2L).map(file)
      val june = Instant.parse("2026-06-15T12:00:00Z")
      val commons = new Commons(images.map(FakeFile(_)))
      testDbAppWith(bind[CommonsSource].toInstance(commons)) { implicit app =>
        val (contest, admin) = contestWithFiles(images, Map(1L -> inside, 2L -> june))
        ContestJuryJdbc.setUploadPeriod(contest.getId, Some(LocalDate.of(2026, 5, 1)), Some(LocalDate.of(2026, 5, 31)), "Europe/Kyiv")
        status(postAs(app, Some(admin), "/admin/rounds/save", baseFields(contest.getId) ++ upload("contest"))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        val saved = round.uploadWindow
        val before = inRound(round.getId)
        // the contest's period moves to June, in another timezone
        status(postAs(app, Some(admin), s"/contest/${contest.getId}/upload-period",
          Seq("uploadFirstDay" -> "2026-06-01", "uploadLastDay" -> "2026-06-30", "timezone" -> "Europe/Warsaw"))) must_== SEE_OTHER
        val kept = Round.findById(round.getId).get.uploadWindow
        val form = Jsoup.parse(contentAsString(getAs(app, admin, s"/admin/rounds/edit?id=${round.getId}&contestId=${contest.getId}")))
        status(postAs(app, Some(admin), "/admin/rounds/save", reapplyFields(round, upload("contest")))) must_== SEE_OTHER
        val reapplied = Round.findById(round.getId).get.uploadWindow
        (saved.map(_.startMs) must beSome(periodStart.toEpochMilli)) and (before === Set(1L)) and (kept === saved) and
          (form.select("#upload-contest-changed").size === 1) and
          (reapplied.map(w => (w.firstDay, w.lastDay, w.zone.getId)) must
            beSome((LocalDate.of(2026, 6, 1), LocalDate.of(2026, 6, 30), "Europe/Warsaw"))) and
          (inRound(round.getId) === Set(2L))
      }
    }

    "show a distributed round's rule read only, a save keeping it [A-34]" in {
      val images = (1L to 2L).map(file)
      testDbAppWith(bind[CommonsSource].toInstance(new Commons(images.map(FakeFile(_))))) { implicit app =>
        val (contest, admin) = contestWithFiles(images, Map(1L -> inside, 2L -> inside))
        val window = UploadWindow.of(UploadWindow.Custom, LocalDate.of(2026, 5, 1), LocalDate.of(2026, 5, 31), contest.zone)
        val round = roundDao.create(Round(None, 1, Some("Open"), contest.getId, active = true, uploadWindow = Some(window)))
        val form = Jsoup.parse(contentAsString(getAs(app, admin, s"/admin/rounds/edit?id=${round.getId}&contestId=${contest.getId}")))
        // a forged choice on a plain edit changes nothing
        val saved = status(postAs(app, Some(admin), "/admin/rounds/save",
          baseFields(contest.getId).filterNot(_._1 == "number") ++ Seq("id" -> round.getId.toString, "number" -> "1") ++
            upload("none")))
        (form.select("#round-upload-saved").text must contain("Custom upload range")) and
          (form.select("input[name=uploadRule]").size === 0) and (saved === SEE_OTHER) and
          (Round.findById(round.getId).get.uploadWindow must beSome(window))
      }
    }

    "refuse the contest's dates while it has none, an incomplete or reversed custom range, saving nothing [A-34]" in {
      testDbAppWith(bind[CommonsSource].toInstance(new Commons(Nil))) { implicit app =>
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
      testDbAppWith(bind[CommonsSource].toInstance(new Commons(Nil))) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil, Map.empty)
        val none = Jsoup.parse(contentAsString(getAs(app, admin, s"/admin/rounds/edit?contestId=${contest.getId}")))
        ContestJuryJdbc.setUploadPeriod(contest.getId, Some(LocalDate.of(2026, 5, 1)), Some(LocalDate.of(2026, 5, 31)), "Europe/Kyiv")
        val some = Jsoup.parse(contentAsString(getAs(app, admin, s"/admin/rounds/edit?contestId=${contest.getId}")))
        (none.select("#upload-rule-none[checked]").size === 1) and (none.select("#upload-rule-contest[disabled]").size === 1) and
          (some.select("#upload-rule-contest[disabled]").size === 0) and
          (some.select("#upload-contest-period").text must contain("Europe/Kyiv")) and
          (some.select("a.help-link[data-help-topic=upload-dates]").size === 1)
      }
    }
  }

  "a round without upload dates" should {
    "be filled as before, whatever its files' first uploads, asking Commons nothing [A-34]" in {
      val images = (1L to 3L).map(file)
      val commons = new Commons(images.map(FakeFile(_)))
      testDbAppWith(bind[CommonsSource].toInstance(commons)) { implicit app =>
        val (contest, admin) = contestWithFiles(images, Map(1L -> periodStart.minusSeconds(3600), 2L -> periodEnd.plusSeconds(3600)))
        // a form without the choice (an older page), and one with no rule
        status(postAs(app, Some(admin), "/admin/rounds/save", baseFields(contest.getId))) must_== SEE_OTHER
        status(postAs(app, Some(admin), "/admin/rounds/save", baseFields(contest.getId).map {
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
      val images = (101L to 104L).map(file)
      // 101 in the range, 102 before it, 103 after it, 104 unknown (Commons answers no history yet)
      val commons = new Commons(Seq(FakeFile(images(0), firstUpload = answer(inside)),
        FakeFile(images(1), firstUpload = answer(periodStart.minusSeconds(1))), FakeFile(images(2), firstUpload = answer(periodEnd)),
        FakeFile(images(3))))
      testDbAppWith(bind[CommonsSource].toInstance(commons)) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil, Map.empty)
        status(postAs(app, Some(admin), "/admin/rounds/save",
          baseFields(contest.getId, "list") ++ Seq("sourceFileList" -> images.map(_.title).mkString("\n")) ++
            upload("custom", "2026-05-01", "2026-05-31"))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        val sourceId = DistributionSource.currentList(round.getId).get
        def dispositions = DB.readOnly(implicit s =>
          sql"SELECT page_id, disposition FROM round_source_file WHERE source_id = $sourceId ORDER BY page_id"
            .map(rs => rs.long(1) -> rs.string(2)).list())
        val resolved = dispositions
        val taken = inRound(round.getId)
        val page = Jsoup.parse(contentAsString(getAs(app, admin, s"/admin/rounds/source/$sourceId?show=ineligible")))
        val review = Jsoup.parse(contentAsString(getAs(app, admin, s"/admin/rounds/${round.getId}/review")))
        commons.answers = commons.answers + (104L -> inside)
        app.injector.instanceOf[RoundService].distributeNewFiles(round.getId, admin.id)
        (resolved === Seq(101L -> "eligible", 102L -> "early", 103L -> "late", 104L -> "unknown")) and
          (taken === Set(101L)) and
          (page.text must contain("Not eligible: uploaded before the contest period")) and
          (page.text must contain("Not eligible: uploaded after the contest period")) and
          (page.text must contain("Upload time unknown")) and
          (review.select("#round-review-upload-counts").text must contain("1 uploaded before, 1 uploaded after, 1 with upload time unknown")) and
          (dispositions === Seq(101L -> "eligible", 102L -> "early", 103L -> "late", 104L -> "eligible")) and
          (inRound(round.getId) === Set(101L, 104L))
      }
    }
  }

  "the round form's upload dates" should {
    "be refused, saving nothing, to another contest's admin, an organizer, a juror, an inactive membership and the signed out [A-34]" in {
      val images = Seq(file(1L))
      testDbAppWith(bind[CommonsSource].toInstance(new Commons(images.map(FakeFile(_))))) { implicit app =>
        val (contest, _) = contestWithFiles(images, Map(1L -> inside))
        val other = contestDao.create(None, "WLE", 2026, "Nepal")
        def user(name: String, role: String, c: ContestJury) =
          userDao.create(User(name, s"${name.toLowerCase}@example.com", None, Set(role), contestId = c.id))
        val adminB = user("AdminB", "admin", other)
        val organizer = user("Org", "organizer", contest)
        val juror = user("Juror", "jury", contest)
        val inactive = user("Inactive", "admin", other)
        UserContestJdbc.createMembership(inactive.getId, contest.getId, User.NO_ROLE)
        val body = baseFields(contest.getId) ++ upload("custom", "2026-05-01", "2026-05-31")
        val refused = Seq(adminB, organizer, juror, inactive).map(u => status(postAs(app, Some(u), "/admin/rounds/save", body)))
        val signedOut = postAs(app, None, "/admin/rounds/save", body)
        (refused === Seq(FORBIDDEN, FORBIDDEN, FORBIDDEN, FORBIDDEN)) and (status(signedOut) === SEE_OTHER) and
          (redirectLocation(signedOut) must beSome(startWith("/auth"))) and (Round.findByContest(contest.getId) must beEmpty)
      }
    }
  }
}
