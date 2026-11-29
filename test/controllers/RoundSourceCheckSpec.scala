package controllers

import db.scalikejdbc.{PlayTestDb, Round, RoundImageJdbc, TestDb, User, UserContestJdbc}
import org.intracer.wmua.Image
import org.jsoup.Jsoup
import play.api.inject.bind
import play.api.test.CSRFTokenHelper._
import play.api.test.{FakeRequest, PlaySpecification}
import scalikejdbc._
import services.imports.{CommonsSource, FakeCommonsSource, FakeFile}
import scala.jdk.CollectionConverters._

class RoundSourceCheckSpec extends PlaySpecification with PlayTestDb {
  sequential

  "checking a round list" should {
    "resolve and cache distinct Commons files before any round is created" in {
      val files = Seq(
        FakeFile(Image(101L, "File:One.jpg", None, None, 1000, 800)),
        FakeFile(Image(102L, "File:Two.jpg", None, None, 1200, 900)))
      val commons = new FakeCommonsSource(files)
      testDbAppWith(bind[CommonsSource].toInstance(commons)) { implicit app =>
        val contest = contestDao.create(None, "WLE", 2026, "Nepal")
        val admin = userDao.create(User("Admin", "admin@example.com", None, Set("admin"), contestId = contest.id))
        val request = FakeRequest(POST, "/admin/rounds/source-check")
          .withSession(Secured.UserName -> admin.email)
          .withFormUrlEncodedBody("contest" -> contest.getId.toString,
            "fileList" -> "File:One.jpg\nFile:Two.jpg\nFile:One.jpg\nFile:Missing.jpg")
          .withCSRFToken
        val response = route(app, request)
        (response.map(status).getOrElse(NOT_FOUND) === OK) and
          (response.map(contentAsJson).map(j => (j \ "resolved").as[Int]) must beSome(2)) and
          (db.scalikejdbc.Round.findByContest(contest.getId) must beEmpty)
      }
    }

    "let the creator browse a checked draft without voting controls while refusing another admin" in {
      val commons = new FakeCommonsSource(Seq(FakeFile(Image(101L, "File:One.jpg",
        Some("https://upload.wikimedia.org/wikipedia/commons/a/ab/One.jpg"), None, 1000, 800))))
      testDbAppWith(bind[CommonsSource].toInstance(commons)) { implicit app =>
        val contest = contestDao.create(None, "WLE", 2026, "Nepal")
        val admin = userDao.create(User("Admin", "admin@example.com", None, Set("admin"), contestId = contest.id))
        val other = userDao.create(User("Other", "other@example.com", None, Set("admin"), contestId = contest.id))
        val check = route(app, FakeRequest(POST, "/admin/rounds/source-check")
          .withSession(Secured.UserName -> admin.email)
          .withFormUrlEncodedBody("contest" -> contest.getId.toString, "fileList" -> "File:One.jpg")
          .withCSRFToken).get
        val id = (contentAsJson(check) \ "sourceId").as[Long]
        def browse(email: String) = route(app, FakeRequest(GET, s"/admin/rounds/source/$id")
          .withSession(Secured.UserName -> email))
        val own = browse(admin.email)
        val otherView = browse(other.email)
        (own.map(status).getOrElse(NOT_FOUND) === OK) and
          (own.map(contentAsString) must beSome(contain("File:One.jpg"))) and
          (own.map(contentAsString) must beSome(contain("class=\"source-thumbnail\""))) and
          (own.map(contentAsString) must beSome(not(contain("data-jury=\"true\"")))) and
          (otherView.map(status).getOrElse(NOT_FOUND) === FORBIDDEN)
      }
    }

    "use contest review visibility after a source is bound to a round" in {
      val commons = new FakeCommonsSource(Seq(FakeFile(Image(101L, "File:One.jpg", None, None, 1000, 800))))
      testDbAppWith(bind[CommonsSource].toInstance(commons)) { implicit app =>
        val contest = contestDao.create(None, "WLE", 2026, "Nepal")
        val other = contestDao.create(None, "WLM", 2026, "Nepal")
        val admin = userDao.create(User("Admin", "admin@example.com", None, Set("admin"), contestId = contest.id))
        val organizer = userDao.create(User("Org", "org@example.com", None, Set("organizer"), contestId = contest.id))
        val jury = userDao.create(User("Jury", "jury@example.com", None, Set("jury"), contestId = contest.id))
        val outsider = userDao.create(User("Other", "other@example.com", None, Set("admin"), contestId = other.id))
        val response = route(app, FakeRequest(POST, "/admin/rounds/source-check")
          .withSession(Secured.UserName -> admin.email)
          .withFormUrlEncodedBody("contest" -> contest.getId.toString, "fileList" -> "File:One.jpg")
          .withCSRFToken).get
        val id = (contentAsJson(response) \ "sourceId").as[Long]
        val round = roundDao.create(Round(None, 1, Some("Review"), contest.getId))
        DB.autoCommit(implicit s => sql"UPDATE round_source SET round_id = ${round.getId} WHERE id = $id".update())
        def browse(user: User) = status(route(app, FakeRequest(GET, s"/admin/rounds/source/$id")
          .withSession(Secured.UserName -> user.email)).get)
        (browse(organizer) === OK) and (browse(jury) === FORBIDDEN) and (browse(outsider) === FORBIDDEN)
      }
    }

    "retain line outcomes for found, duplicate, unreadable and missing input" in {
      val commons = new FakeCommonsSource(Seq(FakeFile(Image(101L, "File:One.jpg", None, None, 1000, 800))))
      testDbAppWith(bind[CommonsSource].toInstance(commons)) { implicit app =>
        val contest = contestDao.create(None, "WLE", 2026, "Nepal")
        val admin = userDao.create(User("Admin", "admin@example.com", None, Set("admin"), contestId = contest.id))
        val response = route(app, FakeRequest(POST, "/admin/rounds/source-check")
          .withSession(Secured.UserName -> admin.email)
          .withFormUrlEncodedBody("contest" -> contest.getId.toString,
            "fileList" -> "File:One.jpg\nFile:One.jpg\nhttps://example.org/x\nFile:Missing.jpg")
          .withCSRFToken).get
        val outcome = if (status(response) == OK) {
          val id = (contentAsJson(response) \ "sourceId").as[Long]
          DB.readOnly(implicit s => sql"SELECT line_number, outcome FROM round_source_input WHERE source_id = $id ORDER BY line_number"
            .map(rs => rs.int(1) -> rs.string(2)).list())
        } else Nil
        (status(response) === OK) and
          (outcome === Seq(1 -> "found", 2 -> "duplicate", 3 -> "unreadable", 4 -> "missing"))
      }
    }

    "show a paged report of unresolved input lines" in {
      val commons = new FakeCommonsSource(Seq(FakeFile(Image(101L, "File:One.jpg", None, None, 1000, 800))))
      testDbAppWith(bind[CommonsSource].toInstance(commons)) { implicit app =>
        val contest = contestDao.create(None, "WLE", 2026, "Nepal")
        val admin = userDao.create(User("Admin", "admin@example.com", None, Set("admin"), contestId = contest.id))
        val response = route(app, FakeRequest(POST, "/admin/rounds/source-check")
          .withSession(Secured.UserName -> admin.email)
          .withFormUrlEncodedBody("contest" -> contest.getId.toString,
            "fileList" -> "File:One.jpg\nFile:Missing.jpg\nhttps://example.org/x")
          .withCSRFToken).get
        val id = (contentAsJson(response) \ "sourceId").as[Long]
        val report = route(app, FakeRequest(GET, s"/admin/rounds/source/$id?report=true")
          .withSession(Secured.UserName -> admin.email)).get
        (status(report) === OK) and (contentAsString(report) must contain("File:Missing.jpg")) and
          (contentAsString(report) must contain("https://example.org/x"))
      }
    }

    "retain a report when no input resolves without allowing an empty round" in {
      testDbAppWith(bind[CommonsSource].toInstance(new FakeCommonsSource(Nil))) { implicit app =>
        val contest = contestDao.create(None, "WLE", 2026, "Nepal")
        val admin = userDao.create(User("Admin", "admin@example.com", None, Set("admin"), contestId = contest.id))
        val response = route(app, FakeRequest(POST, "/admin/rounds/source-check")
          .withSession(Secured.UserName -> admin.email)
          .withFormUrlEncodedBody("contest" -> contest.getId.toString, "fileList" -> "File:Missing.jpg")
          .withCSRFToken).get
        val resolved = Option.when(status(response) == OK)((contentAsJson(response) \ "resolved").as[Int])
        (status(response) === OK) and (resolved must beSome(0)) and
          (Round.findByContest(contest.getId) must beEmpty)
      }
    }

    "expire an abandoned draft before it can be browsed" in {
      val commons = new FakeCommonsSource(Seq(FakeFile(Image(101L, "File:One.jpg", None, None, 1000, 800))))
      testDbAppWith(bind[CommonsSource].toInstance(commons)) { implicit app =>
        val contest = contestDao.create(None, "WLE", 2026, "Nepal")
        val admin = userDao.create(User("Admin", "admin@example.com", None, Set("admin"), contestId = contest.id))
        val response = route(app, FakeRequest(POST, "/admin/rounds/source-check")
          .withSession(Secured.UserName -> admin.email)
          .withFormUrlEncodedBody("contest" -> contest.getId.toString, "fileList" -> "File:One.jpg")
          .withCSRFToken).get
        val id = (contentAsJson(response) \ "sourceId").as[Long]
        DB.autoCommit(implicit s => sql"UPDATE round_source SET created_at = DATE_SUB(CURRENT_TIMESTAMP, INTERVAL 2 DAY) WHERE id = $id".update())
        status(route(app, FakeRequest(GET, s"/admin/rounds/source/$id")
          .withSession(Secured.UserName -> admin.email)).get) === NOT_FOUND
      }
    }

    "create a round from exactly its reviewed list rather than the contest set" in {
      val files = Seq(FakeFile(Image(101L, "File:One.jpg", None, None, 1000, 800)),
        FakeFile(Image(102L, "File:Two.jpg", None, None, 1200, 900)))
      testDbAppWith(bind[CommonsSource].toInstance(new FakeCommonsSource(files))) { implicit app =>
        val contest = contestDao.create(None, "WLE", 2026, "Nepal")
        TestDb.setSource(contest.getId, Some("Category:Contest"))
        val contestFiles = (1L to 5L).map(id => Image(id, s"File:Contest$id.jpg", None, None, 1000, 800))
        imageDao.batchInsert(contestFiles)
        db.scalikejdbc.CategoryLinkJdbc.addToCategory(contestDao.findById(contest.getId).get.categoryId.get, contestFiles)
        val admin = userDao.create(User("Admin", "admin@example.com", None, Set("admin"), contestId = contest.id))
        val base = Seq("number" -> "0", "name" -> "Final", "contest" -> contest.getId.toString,
          "roles" -> "jury", "rates" -> "1", "minMpx" -> "No", "minSize" -> "No", "mediaType" -> "all",
          "sourceMode" -> "list", "sourceControlsShown" -> "true", "sourceFileList" -> "File:One.jpg\nFile:Two.jpg")
        def post(path: String, fields: Seq[(String, String)]) = route(app, FakeRequest(POST, path)
          .withSession(Secured.UserName -> admin.email).withFormUrlEncodedBody(fields: _*).withCSRFToken).get
        val checked = post("/admin/rounds/source-check", base)
        val saved = if (status(checked) == OK) {
          val id = (contentAsJson(checked) \ "sourceId").as[Long]
          Some(post("/admin/rounds/save", base :+ ("sourceId" -> id.toString)))
        } else None
        val savedStatus = saved.map(status)
        val savedLocation = saved.flatMap(redirectLocation)
        val rounds = Round.findByContest(contest.getId)
        val selected = rounds.headOption.toSeq
          .flatMap(r => RoundImageJdbc.byRound(r.getId).map(_.pageId)).toSet
        (status(checked) === OK) and (savedStatus must beSome(SEE_OTHER)) and
          (savedLocation must beSome(contain("/admin/rounds"))) and
          (rounds.size === 1) and (selected === Set(101L, 102L))
      }
    }

    "use reviewed Commons metadata without overwriting an older shared image" in {
      val commons = new FakeCommonsSource(Seq(FakeFile(Image(101L, "File:One.jpg", None, None, 2000, 1600))))
      testDbAppWith(bind[CommonsSource].toInstance(commons)) { implicit app =>
        val contest = contestDao.create(None, "WLE", 2026, "Nepal")
        TestDb.setSource(contest.getId, Some("Category:Contest"))
        val old = Image(101L, "File:One.jpg", None, None, 1000, 800)
        imageDao.batchInsert(Seq(old))
        db.scalikejdbc.CategoryLinkJdbc.addToCategory(contestDao.findById(contest.getId).get.categoryId.get, Seq(old))
        val admin = userDao.create(User("Admin", "admin@example.com", None, Set("admin"), contestId = contest.id))
        val fields = Seq("number" -> "0", "name" -> "Final", "contest" -> contest.getId.toString,
          "roles" -> "jury", "rates" -> "1", "minMpx" -> "2", "minSize" -> "No", "mediaType" -> "all",
          "sourceMode" -> "list", "sourceControlsShown" -> "true", "sourceFileList" -> "File:One.jpg")
        def post(path: String, body: Seq[(String, String)]) = route(app, FakeRequest(POST, path)
          .withSession(Secured.UserName -> admin.email).withFormUrlEncodedBody(body: _*).withCSRFToken).get
        val check = post("/admin/rounds/source-check", fields)
        val id = (contentAsJson(check) \ "sourceId").as[Long]
        val preview = route(app, FakeRequest(GET, s"/admin/rounds/source/$id")
          .withSession(Secured.UserName -> admin.email)).get
        val different = contentAsString(preview).contains("data-metadata-diff=\"true\"")
        val result = status(post("/admin/rounds/save", fields :+ ("sourceId" -> id.toString)))
        val selected = Round.findByContest(contest.getId).headOption.toSeq
          .flatMap(r => RoundImageJdbc.byRound(r.getId).map(_.pageId)).toSet
        (different must beTrue) and (result === SEE_OTHER) and (selected === Set(101L)) and
          (db.scalikejdbc.ImageJdbc.findByPageIds(Seq(101L)).get(101L).map(_.width) must beSome(1000))
      }
    }

    "switch a checked list source to all contest files in review" in {
      val one = Image(101L, "File:One.jpg", None, None, 1000, 800)
      val two = Image(102L, "File:Two.jpg", None, None, 1000, 800)
      testDbAppWith(bind[CommonsSource].toInstance(new FakeCommonsSource(Seq(FakeFile(one), FakeFile(two))))) { implicit app =>
        val contest = contestDao.create(None, "WLE", 2026, "Nepal")
        TestDb.setSource(contest.getId, Some("Category:Contest"))
        imageDao.batchInsert(Seq(one, two))
        db.scalikejdbc.CategoryLinkJdbc.addToCategory(contestDao.findById(contest.getId).get.categoryId.get, Seq(one, two))
        val admin = userDao.create(User("Admin", "admin@example.com", None, Set("admin"), contestId = contest.id))
        val fields = Seq("number" -> "0", "name" -> "Final", "contest" -> contest.getId.toString,
          "roles" -> "jury", "rates" -> "1", "minMpx" -> "No", "minSize" -> "No", "mediaType" -> "all",
          "sourceMode" -> "list", "sourceControlsShown" -> "true", "sourceFileList" -> "File:One.jpg")
        def post(path: String, body: Seq[(String, String)]) = route(app, FakeRequest(POST, path)
          .withSession(Secured.UserName -> admin.email).withFormUrlEncodedBody(body: _*).withCSRFToken).get
        val sourceId = (contentAsJson(post("/admin/rounds/source-check", fields)) \ "sourceId").as[Long]
        status(post("/admin/rounds/save", fields :+ ("sourceId" -> sourceId.toString))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        val edit = Jsoup.parse(contentAsString(route(app, FakeRequest(GET,
          s"/admin/rounds/edit?id=${round.getId}&contestId=${contest.getId}")
          .withSession(Secured.UserName -> admin.email)).get))
        val changed = fields.filterNot(p => Set("number", "sourceMode", "sourceFileList")(p._1)) ++
          Seq("id" -> round.getId.toString, "number" -> round.number.toString, "sourceMode" -> "all", "reapply" -> "true")
        val saved = status(post("/admin/rounds/save", changed))
        val afterAll = RoundImageJdbc.byRound(round.getId).map(_.pageId).toSet
        val backToList = changed.filterNot(_._1 == "sourceMode") ++
          Seq("sourceMode" -> "list", "sourceFileList" -> "File:One.jpg")
        val rechecked = post("/admin/rounds/source-check", backToList)
        val newId = (contentAsJson(rechecked) \ "sourceId").as[Long]
        val resaved = status(post("/admin/rounds/save", backToList :+ ("sourceId" -> newId.toString)))
        (edit.select("input[name=sourceMode][value=all]").size === 1) and
          (saved === SEE_OTHER) and (afterAll === Set(101L, 102L)) and
          (resaved === SEE_OTHER) and (RoundImageJdbc.byRound(round.getId).map(_.pageId).toSet === Set(101L))
      }
    }

    "recheck a held list file and add it when filters are widened in review" in {
      val files = Seq(FakeFile(Image(101L, "File:One.jpg", None, None, 1000, 800)),
        FakeFile(Image(102L, "File:Two.jpg", None, None, 1200, 900)))
      testDbAppWith(bind[CommonsSource].toInstance(new FakeCommonsSource(files))) { implicit app =>
        val contest = contestDao.create(None, "WLE", 2026, "Nepal")
        TestDb.setSource(contest.getId, Some("Category:Contest"))
        val admin = userDao.create(User("Admin", "admin@example.com", None, Set("admin"), contestId = contest.id))
        val fields = Seq("number" -> "0", "name" -> "Final", "contest" -> contest.getId.toString,
          "roles" -> "jury", "rates" -> "1", "minMpx" -> "1", "minSize" -> "No", "mediaType" -> "all",
          "sourceMode" -> "list", "sourceControlsShown" -> "true", "sourceFileList" -> "File:One.jpg\nFile:Two.jpg")
        def post(path: String, body: Seq[(String, String)]) = route(app, FakeRequest(POST, path)
          .withSession(Secured.UserName -> admin.email).withFormUrlEncodedBody(body: _*).withCSRFToken).get
        val firstCheck = post("/admin/rounds/source-check", fields)
        val firstId = (contentAsJson(firstCheck) \ "sourceId").as[Long]
        val firstSave = status(post("/admin/rounds/save", fields :+ ("sourceId" -> firstId.toString)))
        val round = Round.findByContest(contest.getId).head
        val initially = RoundImageJdbc.byRound(round.getId).map(_.pageId).toSet
        val widened = fields.filterNot(p => Set("number", "minMpx", "sourceControlsShown")(p._1)) ++
          Seq("id" -> round.getId.toString, "number" -> round.number.toString, "minMpx" -> "No", "reapply" -> "true")
        val secondCheck = post("/admin/rounds/source-check", widened)
        val checkStatus = status(secondCheck)
        val secondId = if (checkStatus == OK) Some((contentAsJson(secondCheck) \ "sourceId").as[Long]) else None
        val secondSave = secondId.map(id => status(post("/admin/rounds/save", widened :+ ("sourceId" -> id.toString))))
        val after = RoundImageJdbc.byRound(round.getId).map(_.pageId).toSet
        (firstSave === SEE_OTHER) and (initially === Set(102L)) and
          (checkStatus === OK) and (secondSave must beSome(SEE_OTHER)) and (after === Set(101L, 102L))
      }
    }

    "store first-upload metadata for a newly checked list file" in {
      val at = java.time.Instant.parse("2020-05-01T12:00:00Z")
      val commons = new FakeCommonsSource(Seq(FakeFile(Image(101L, "File:One.jpg", None, None, 1000, 800)))) {
        override def firstUploads(ids: Seq[Long]): Map[Long, CommonsSource.FirstUpload] =
          ids.map(_ -> CommonsSource.FirstUpload(Some(at), Some("Uploader"))).toMap
      }
      testDbAppWith(bind[CommonsSource].toInstance(commons)) { implicit app =>
        val contest = contestDao.create(None, "WLE", 2026, "Nepal")
        val admin = userDao.create(User("Admin", "admin@example.com", None, Set("admin"), contestId = contest.id))
        val fields = Seq("number" -> "0", "name" -> "Final", "contest" -> contest.getId.toString,
          "roles" -> "jury", "rates" -> "1", "minMpx" -> "No", "minSize" -> "No", "mediaType" -> "all",
          "sourceMode" -> "list", "sourceControlsShown" -> "true", "sourceFileList" -> "File:One.jpg")
        def post(path: String, body: Seq[(String, String)]) = route(app, FakeRequest(POST, path)
          .withSession(Secured.UserName -> admin.email).withFormUrlEncodedBody(body: _*).withCSRFToken).get
        val sourceId = (contentAsJson(post("/admin/rounds/source-check", fields)) \ "sourceId").as[Long]
        val result = status(post("/admin/rounds/save", fields :+ ("sourceId" -> sourceId.toString)))
        (result === SEE_OTHER) and (db.scalikejdbc.FirstUploadJdbc.find(Seq(101L)).get(101L) must
          beSome(db.scalikejdbc.FirstUploadJdbc.Checked(Some(at), Some("Uploader"))))
      }
    }

    "review a list in the normal form and submit the reviewed selection" in {
      val commons = new FakeCommonsSource(Seq(FakeFile(Image(101L, "File:One.jpg", None, None, 1000, 800))))
      testDbAppWith(bind[CommonsSource].toInstance(commons)) { implicit app =>
        val contest = contestDao.create(None, "WLE", 2026, "Nepal")
        TestDb.setSource(contest.getId, Some("Category:Contest"))
        val admin = userDao.create(User("Admin", "admin@example.com", None, Set("admin"), contestId = contest.id))
        val fields = Seq("number" -> "0", "name" -> "Final", "contest" -> contest.getId.toString,
          "roles" -> "jury", "rates" -> "1", "minMpx" -> "No", "minSize" -> "No", "mediaType" -> "all",
          "sourceMode" -> "list", "sourceControlsShown" -> "true", "sourceFileList" -> "File:One.jpg",
          "sourceCheckUi" -> "true")
        def post(path: String, body: Seq[(String, String)]) = route(app, FakeRequest(POST, path)
          .withSession(Secured.UserName -> admin.email).withFormUrlEncodedBody(body: _*).withCSRFToken).get
        val checked = post("/admin/rounds/source-check", fields)
        val html = if (status(checked) == OK) contentAsString(checked) else ""
        val form = Jsoup.parse(html).select("form#source-confirm")
        val hidden = form.select("input[type=hidden]").asScala.map(e => e.attr("name") -> e.attr("value"))
          .filterNot(_._1 == "csrfToken").toSeq
        val saved = if (form.size == 1) Some(post("/admin/rounds/save", hidden)) else None
        val saveStatus = saved.map(status)
        val selected = Round.findByContest(contest.getId).headOption.toSeq
          .flatMap(r => RoundImageJdbc.byRound(r.getId).map(_.pageId)).toSet
        (status(checked) === OK) and (form.size === 1) and (html must contain("File:One.jpg")) and
          (saveStatus must beSome(SEE_OTHER)) and (selected === Set(101L))
      }
    }

    "retain the source input when checked settings become stale" in {
      val commons = new FakeCommonsSource(Seq(FakeFile(Image(101L, "File:One.jpg", None, None, 1000, 800))))
      testDbAppWith(bind[CommonsSource].toInstance(commons)) { implicit app =>
        val contest = contestDao.create(None, "WLE", 2026, "Nepal")
        val admin = userDao.create(User("Admin", "admin@example.com", None, Set("admin"), contestId = contest.id))
        val fields = Seq("number" -> "0", "name" -> "Final", "contest" -> contest.getId.toString,
          "roles" -> "jury", "rates" -> "1", "minMpx" -> "No", "minSize" -> "No", "mediaType" -> "all",
          "sourceMode" -> "list", "sourceControlsShown" -> "true", "sourceFileList" -> "File:One.jpg")
        def post(path: String, body: Seq[(String, String)]) = route(app, FakeRequest(POST, path)
          .withSession(Secured.UserName -> admin.email).withFormUrlEncodedBody(body: _*).withCSRFToken).get
        val sourceId = (contentAsJson(post("/admin/rounds/source-check", fields)) \ "sourceId").as[Long]
        val changed = fields.map { case ("minMpx", _) => "minMpx" -> "1"; case item => item } :+ ("sourceId" -> sourceId.toString)
        val response = post("/admin/rounds/save", changed)
        val html = Jsoup.parse(contentAsString(response))
        (status(response) === BAD_REQUEST) and (html.select("textarea[name=sourceFileList]").text === "File:One.jpg") and
          (html.select("input[name=sourceMode][value=list][checked]").size === 1)
      }
    }

    "show a localized stale-source error when counting a deleted checked file" in {
      val commons = new FakeCommonsSource(Seq(FakeFile(Image(101L, "File:One.jpg", None, None, 1000, 800))))
      testDbAppWith(bind[CommonsSource].toInstance(commons)) { implicit app =>
        val contest = contestDao.create(None, "WLE", 2026, "Nepal")
        TestDb.setSource(contest.getId, Some("Category:Contest"))
        val admin = userDao.create(User("Admin", "admin@example.com", None, Set("admin"), contestId = contest.id))
        val fields = Seq("number" -> "0", "name" -> "Final", "contest" -> contest.getId.toString,
          "roles" -> "jury", "rates" -> "1", "minMpx" -> "No", "minSize" -> "No", "mediaType" -> "all",
          "sourceMode" -> "list", "sourceControlsShown" -> "true", "sourceFileList" -> "File:One.jpg")
        def post(path: String, body: Seq[(String, String)]) = route(app, FakeRequest(POST, path)
          .withSession(Secured.UserName -> admin.email).withFormUrlEncodedBody(body: _*).withCSRFToken).get
        val sourceId = (contentAsJson(post("/admin/rounds/source-check", fields)) \ "sourceId").as[Long]
        status(post("/admin/rounds/save", fields :+ ("sourceId" -> sourceId.toString))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        DB.autoCommit(implicit s => sql"UPDATE images SET deleted_at = NOW(3) WHERE page_id = 101".update())
        val response = route(app, FakeRequest(GET, s"/admin/rounds/newfiles?id=${round.getId}")
          .withSession(Secured.UserName -> admin.email)).get
        (status(response) === CONFLICT) and ((contentAsJson(response) \ "error").as[String] === "stale") and
          ((contentAsJson(response) \ "message").as[String] must not(beEqualTo("round.source.stale")))
      }
    }

    "show the saved source on review and rounds pages and load its list for rechecking" in {
      val commons = new FakeCommonsSource(Seq(FakeFile(Image(101L, "File:One.jpg", None, None, 1000, 800))))
      testDbAppWith(bind[CommonsSource].toInstance(commons)) { implicit app =>
        val contest = contestDao.create(None, "WLE", 2026, "Nepal")
        TestDb.setSource(contest.getId, Some("Category:Contest"))
        val admin = userDao.create(User("Admin", "admin@example.com", None, Set("admin"), contestId = contest.id))
        val organizer = userDao.create(User("Org", "org@example.com", None, Set("organizer"), contestId = contest.id))
        val fields = Seq("number" -> "0", "name" -> "Final", "contest" -> contest.getId.toString,
          "roles" -> "jury", "rates" -> "1", "minMpx" -> "No", "minSize" -> "No", "mediaType" -> "all",
          "sourceMode" -> "list", "sourceControlsShown" -> "true", "sourceFileList" -> "File:One.jpg")
        def post(path: String, body: Seq[(String, String)]) = route(app, FakeRequest(POST, path)
          .withSession(Secured.UserName -> admin.email).withFormUrlEncodedBody(body: _*).withCSRFToken).get
        val check = post("/admin/rounds/source-check", fields)
        val sourceId = (contentAsJson(check) \ "sourceId").as[Long]
        status(post("/admin/rounds/save", fields :+ ("sourceId" -> sourceId.toString))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        def get(path: String, user: User) = route(app, FakeRequest(GET, path).withSession(Secured.UserName -> user.email)).get
        val review = Jsoup.parse(contentAsString(get(s"/admin/rounds/${round.getId}/review", organizer)))
        val rounds = Jsoup.parse(contentAsString(get(s"/admin/rounds?contestId=${contest.getId}", admin)))
        val edit = Jsoup.parse(contentAsString(get(s"/admin/rounds/edit?id=${round.getId}&contestId=${contest.getId}", admin)))
        val link = s"/admin/rounds/source/$sourceId"
        (review.select(s"a[href^='$link']").size must be_>=(1)) and
          (rounds.select(s"a[href^='$link']").size must be_>=(1)) and
          (edit.select("textarea[name=sourceFileList]").text === "File:One.jpg") and
          (edit.select("button[name=sourceCheckUi]").size === 1)
      }
    }

    "refuse another contest's admin, an inactive member, an organizer, a juror, and a signed-out request" in {
      val commons = new FakeCommonsSource(Seq(FakeFile(Image(101L, "File:One.jpg", None, None, 1000, 800))))
      testDbAppWith(bind[CommonsSource].toInstance(commons)) { implicit app =>
        val contest = contestDao.create(None, "WLE", 2026, "Nepal")
        val other = contestDao.create(None, "WLM", 2026, "Nepal")
        val outsiders = Seq(
          User("Other", "other@example.com", None, Set("admin"), contestId = other.id),
          User("Org", "org@example.com", None, Set("organizer"), contestId = contest.id),
          User("Jury", "jury@example.com", None, Set("jury"), contestId = contest.id),
          User("Former", "former@example.com", None, Set("jury"), contestId = other.id)).map(userDao.create(_))
        UserContestJdbc.createMembership(outsiders.last.getId, contest.getId, User.NO_ROLE)
        def send(email: Option[String]) = {
          val request = FakeRequest(POST, "/admin/rounds/source-check")
            .withFormUrlEncodedBody("contest" -> contest.getId.toString, "fileList" -> "File:One.jpg")
          route(app, email.fold(request)(e => request.withSession(Secured.UserName -> e)).withCSRFToken)
            .map(status).getOrElse(NOT_FOUND)
        }
        val denied = outsiders.map(u => send(Some(u.email)))
        val signedOut = send(None)
        val saved = DB.readOnly(implicit s => sql"SELECT COUNT(*) FROM round_source".map(_.int(1)).single().get)
        (denied must containTheSameElementsAs(Seq.fill(4)(FORBIDDEN))) and
          (signedOut must not(beEqualTo(OK))) and (saved === 0)
      }
    }

    "refuse a checked-source request naming another contest's round" in {
      val commons = new FakeCommonsSource(Seq(FakeFile(Image(101L, "File:One.jpg", None, None, 1000, 800))))
      testDbAppWith(bind[CommonsSource].toInstance(commons)) { implicit app =>
        val contest = contestDao.create(None, "WLE", 2026, "Nepal")
        val other = contestDao.create(None, "WLM", 2026, "Nepal")
        val foreignRound = roundDao.create(Round(None, 1, Some("Other"), other.getId))
        val admin = userDao.create(User("Admin", "admin@example.com", None, Set("admin"), contestId = contest.id))
        val fields = Seq("id" -> foreignRound.getId.toString, "number" -> "1", "name" -> "Final",
          "contest" -> contest.getId.toString, "roles" -> "jury", "rates" -> "1", "minMpx" -> "No",
          "minSize" -> "No", "mediaType" -> "all", "sourceMode" -> "list", "sourceFileList" -> "File:One.jpg")
        val response = route(app, FakeRequest(POST, "/admin/rounds/source-check")
          .withSession(Secured.UserName -> admin.email).withFormUrlEncodedBody(fields: _*).withCSRFToken).get
        val result = status(response)
        val count = DB.readOnly(implicit s => sql"SELECT COUNT(*) FROM round_source".map(_.int(1)).single().get)
        (result must not(beEqualTo(OK))) and (count === 0)
      }
    }
  }
}
