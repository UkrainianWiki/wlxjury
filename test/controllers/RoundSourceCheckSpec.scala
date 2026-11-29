package controllers

import db.scalikejdbc.{ImageJdbc, PlayTestDb, Round, RoundImageJdbc, TestDb, User, UserContestJdbc}
import org.apache.pekko.util.ByteString
import org.intracer.wmua.Image
import org.intracer.wmua.cmd.DistributeImages
import org.jsoup.Jsoup
import play.api.{Application, Configuration}
import play.api.i18n.{Lang, MessagesApi}
import play.api.inject.bind
import play.api.test.CSRFTokenHelper._
import play.api.test.{FakeRequest, PlaySpecification}
import scalikejdbc._
import security.ProductionFilters
import services.distribution.RoundDistributionHandler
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
        val (contest, other) = twoContests()
        val outsider = userDao.create(User("Other", "other@example.com", None, Set("admin"), contestId = other.id))
        val organizer = userDao.create(User("Org", "org@example.com", None, Set("organizer"), contestId = contest.id))
        val juror = userDao.create(User("Jury", "jury@example.com", None, Set("jury"), contestId = contest.id))
        val inactive = inactiveMember(contest.getId, other.getId)
        val fields = Seq("contest" -> contest.getId.toString, "fileList" -> "File:One.jpg")
        // each session in the user's own working contest; the outsider's and the inactive member's is
        // the other one, where they are admins: the outer role check passes, the named contest refuses
        val denied = Seq(outsider -> other, organizer -> contest, juror -> contest, inactive -> other).map {
          case (user, current) => status(postAs(app, Some(user.email), "/admin/rounds/source-check", fields,
            Secured.CurrentContestId -> current.getId.toString))
        }
        val signedOut = status(postAs(app, None, "/admin/rounds/source-check", fields))
        (denied === Seq.fill(4)(FORBIDDEN)) and (signedOut must not(beEqualTo(OK))) and (sourceCount() === 0)
      }
    }

    "refuse browsing another admin's draft signed out, as an inactive member or as another contest's admin [S7]" in {
      val commons = new FakeCommonsSource(Seq(FakeFile(Image(101L, "File:One.jpg", None, None, 1000, 800))))
      testDbAppWith(bind[CommonsSource].toInstance(commons)) { implicit app =>
        val (contest, other) = twoContests()
        val admin = userDao.create(User("Admin", "admin@example.com", None, Set("admin"), contestId = contest.id))
        val outsider = userDao.create(User("Other", "other@example.com", None, Set("admin"), contestId = other.id))
        val inactive = inactiveMember(contest.getId, other.getId)
        val id = checkDraft(app, admin, contest.getId, "File:One.jpg")
        def browse(email: Option[String]) = {
          val request = FakeRequest(GET, s"/admin/rounds/source/$id")
          status(route(app, email.fold(request)(e => request.withSession(Secured.UserName -> e,
            Secured.CurrentContestId -> other.getId.toString))).get)
        }
        (browse(None) must not(beEqualTo(OK))) and (browse(Some(inactive.email)) === FORBIDDEN) and
          (browse(Some(outsider.email)) === FORBIDDEN)
      }
    }

    "not apply another admin's or another contest's checked source, nor one by an organizer [S7]" in {
      val commons = new FakeCommonsSource(Seq(FakeFile(Image(101L, "File:One.jpg", None, None, 1000, 800))))
      testDbAppWith(bind[CommonsSource].toInstance(commons)) { implicit app =>
        val (contest, other) = twoContests()
        val admin = userDao.create(User("Admin", "admin@example.com", None, Set("admin"), contestId = contest.id))
        val second = userDao.create(User("Second", "second@example.com", None, Set("admin"), contestId = contest.id))
        val organizer = userDao.create(User("Org", "org@example.com", None, Set("organizer"), contestId = contest.id))
        val both = userDao.create(User("Both", "both@example.com", None, Set("admin"), contestId = other.id))
        UserContestJdbc.createMembership(both.getId, contest.getId, User.ADMIN_ROLE)
        val othersDraft = checkDraft(app, second, contest.getId, "File:One.jpg")
        val foreignDraft = checkDraft(app, both, other.getId, "File:One.jpg")
        val own = checkDraft(app, admin, contest.getId, "File:One.jpg")
        def save(user: User, id: Long) = status(postAs(app, Some(user.email), "/admin/rounds/save",
          listFields(contest.getId, "File:One.jpg") :+ ("sourceId" -> id.toString),
          Secured.CurrentContestId -> contest.getId.toString))
        (save(admin, othersDraft) === BAD_REQUEST) and (save(both, foreignDraft) === BAD_REQUEST) and
          (save(admin, foreignDraft) === BAD_REQUEST) and (save(organizer, own) === FORBIDDEN) and
          (Round.findByContest(contest.getId) must beEmpty) and (Round.findByContest(other.getId) must beEmpty)
      }
    }

    "need the CSRF token to check a list [S7]" in {
      val commons = new FakeCommonsSource(Seq(FakeFile(Image(101L, "File:One.jpg", None, None, 1000, 800))))
      ProductionFilters.withAppWith(Map.empty, bind[CommonsSource].toInstance(commons)) { app =>
        val contest = contestDao.create(None, "WLE", 2026, "Nepal")
        val admin = userDao.create(User("Admin", "admin@example.com", None, Set("admin"), contestId = contest.id))
        val token = CsrfTestApp.token(app)
        val fields = Seq("contest" -> contest.getId.toString, "fileList" -> "File:One.jpg")
        val without = status(browserPost(app, admin, "/admin/rounds/source-check", token, fields))
        val savedWithout = sourceCount()
        val withToken = status(browserPost(app, admin, "/admin/rounds/source-check", token,
          ("csrfToken" -> token) +: fields))
        (without === FORBIDDEN) and (savedWithout === 0) and (withToken === OK) and (sourceCount() === 1)
      }
    }

    "take a list of 1,000 long Cyrillic file names through the browser's form [S5]" in {
      val titles = (1 to 1000).map(i => s"File:Церква Святого Миколая Чудотворця в селі Нижній Березів $i.jpg")
      val commons = new FakeCommonsSource(Seq(FakeFile(Image(101L, titles.head, None, None, 1000, 800))), 500)
      ProductionFilters.withAppWith(Map.empty, bind[CommonsSource].toInstance(commons)) { app =>
        val contest = contestDao.create(None, "WLE", 2026, "Nepal")
        TestDb.setSource(contest.getId, Some("Category:Contest"))
        val admin = userDao.create(User("Admin", "admin@example.com", None, Set("admin"), contestId = contest.id))
        val token = CsrfTestApp.token(app)
        val fields = ("csrfToken" -> token) +: listFields(contest.getId, titles.mkString("\r\n"))
        val checked = browserPost(app, admin, "/admin/rounds/source-check", token, fields)
        val checkStatus = status(checked)
        val saved = Option.when(checkStatus == OK) {
          val id = (contentAsJson(checked) \ "sourceId").as[Long]
          status(browserPost(app, admin, "/admin/rounds/save", token, fields :+ ("sourceId" -> id.toString)))
        }
        (checkStatus === OK) and (saved must beSome(SEE_OTHER))
      }
    }

    "say that a list is over the limit [S5]" in {
      testDbAppWith(bind[CommonsSource].toInstance(new FakeCommonsSource(Nil))) { implicit app =>
        val contest = contestDao.create(None, "WLE", 2026, "Nepal")
        val admin = userDao.create(User("Admin", "admin@example.com", None, Set("admin"), contestId = contest.id))
        def error(list: String) = {
          val response = postAs(app, Some(admin.email), "/admin/rounds/source-check",
            Seq("contest" -> contest.getId.toString, "fileList" -> list))
          (status(response), (contentAsJson(response) \ "error").as[String])
        }
        val tooManyLines = error((1 to 1001).map(i => s"File:$i.jpg").mkString("\n"))
        val tooLong = error("File:" + "a" * 200001 + ".jpg")
        (tooManyLines === (BAD_REQUEST -> "round.source.list.too.long")) and
          (tooLong === (BAD_REQUEST -> "round.source.list.too.long"))
      }
    }

    "attribute renamed files to their lines by Commons redirects [S1]" in {
      val files = Seq(FakeFile(Image(101L, "File:New one.jpg", None, None, 1000, 800)),
        FakeFile(Image(102L, "File:New two.jpg", None, None, 1000, 800)))
      val commons = new FakeCommonsSource(files, renamed = Map("File:Old one.jpg" -> "File:New one.jpg",
        "File:Old two.jpg" -> "File:New two.jpg"))
      testDbAppWith(bind[CommonsSource].toInstance(commons)) { implicit app =>
        val contest = contestDao.create(None, "WLE", 2026, "Nepal")
        val admin = userDao.create(User("Admin", "admin@example.com", None, Set("admin"), contestId = contest.id))
        val id = checkDraft(app, admin, contest.getId, "File:Old one.jpg\nFile:Old two.jpg")
        (outcomes(id) === Seq("renamed" -> Some(101L), "renamed" -> Some(102L))) and
          (sourceFiles(id) === Seq(101L, 102L))
      }
    }

    "leave out a returned file that no submitted line names [S1]" in {
      val commons = new FakeCommonsSource(Seq(FakeFile(Image(102L, "File:Something else.jpg", None, None, 1000, 800))),
        renamed = Map("File:Asked.jpg" -> "File:Something else.jpg")) {
        // Commons gives a file without saying which title it answers
        override def titleTargets(titles: Seq[String]): Map[String, String] = Map.empty
      }
      testDbAppWith(bind[CommonsSource].toInstance(commons)) { implicit app =>
        val contest = contestDao.create(None, "WLE", 2026, "Nepal")
        val admin = userDao.create(User("Admin", "admin@example.com", None, Set("admin"), contestId = contest.id))
        val id = checkDraft(app, admin, contest.getId, "File:Asked.jpg")
        (outcomes(id) === Seq("unresolved" -> None)) and (sourceFiles(id) must beEmpty)
      }
    }

    "ask to check an edited list before re-applying it, taking line endings as equal [B2]" in {
      val files = Seq(FakeFile(Image(101L, "File:One.jpg", None, None, 1000, 800)),
        FakeFile(Image(102L, "File:Two.jpg", None, None, 1000, 800)))
      testDbAppWith(bind[CommonsSource].toInstance(new FakeCommonsSource(files))) { implicit app =>
        val contest = contestDao.create(None, "WLE", 2026, "Nepal")
        TestDb.setSource(contest.getId, Some("Category:Contest"))
        val admin = userDao.create(User("Admin", "admin@example.com", None, Set("admin"), contestId = contest.id))
        val id = checkDraft(app, admin, contest.getId, "File:One.jpg\nFile:Two.jpg")
        // the browser posts a textarea with CRLF line endings
        val created = status(postAs(app, Some(admin.email), "/admin/rounds/save",
          listFields(contest.getId, "File:One.jpg\r\nFile:Two.jpg") :+ ("sourceId" -> id.toString)))
        val round = Round.findByContest(contest.getId).head
        def reapply(list: String) = postAs(app, Some(admin.email), "/admin/rounds/save", reapplyFields(round, list))
        val same = status(reapply("File:One.jpg\r\nFile:Two.jpg"))
        val edited = reapply("File:One.jpg")
        val message = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))("round.source.check.first")
        (created === SEE_OTHER) and (same === SEE_OTHER) and (status(edited) === BAD_REQUEST) and
          (Jsoup.parse(contentAsString(edited)).text must contain(message)) and
          (inRound(round.getId) === Set(101L, 102L))
      }
    }

    "check the list again and apply it after a creation's fill failed [S2]" in {
      val files = Seq(FakeFile(Image(101L, "File:One.jpg", None, None, 1000, 800)),
        FakeFile(Image(102L, "File:Two.jpg", None, None, 1000, 800)))
      val commons = new FakeCommonsSource(files)
      val failing = new java.util.concurrent.atomic.AtomicBoolean(true)
      val handler = new RoundDistributionHandler(new DistributeImages(ImageJdbc),
        Configuration("jobs.roundDistribution.chunkRows" -> 100), commons) {
        override protected def beforeInsert(round: Round, images: Seq[Image])(implicit session: DBSession): Unit =
          if (failing.getAndSet(false)) throw new RuntimeException("simulated failure of the first fill")
      }
      testDbAppWith(bind[CommonsSource].toInstance(commons), bind[RoundDistributionHandler].toInstance(handler)) {
        implicit app =>
          val contest = contestDao.create(None, "WLE", 2026, "Nepal")
          TestDb.setSource(contest.getId, Some("Category:Contest"))
          val admin = userDao.create(User("Admin", "admin@example.com", None, Set("admin"), contestId = contest.id))
          val id = checkDraft(app, admin, contest.getId, "File:One.jpg")
          val created = status(postAs(app, Some(admin.email), "/admin/rounds/save",
            listFields(contest.getId, "File:One.jpg") :+ ("sourceId" -> id.toString)))
          val round = Round.findByContest(contest.getId).head
          val failed = (Round.findById(round.getId).get.status, inRound(round.getId))
          val edit = Jsoup.parse(contentAsString(route(app, FakeRequest(GET,
            s"/admin/rounds/edit?id=${round.getId}&contestId=${contest.getId}")
            .withSession(Secured.UserName -> admin.email)).get))
          val fields = reapplyFields(round, "File:One.jpg\nFile:Two.jpg")
          val checked = postAs(app, Some(admin.email), "/admin/rounds/source-check", fields)
          val checkStatus = status(checked)
          val saved = Option.when(checkStatus == OK) {
            val newId = (contentAsJson(checked) \ "sourceId").as[Long]
            status(postAs(app, Some(admin.email), "/admin/rounds/save", fields :+ ("sourceId" -> newId.toString)))
          }
          (created === SEE_OTHER) and (failed === (Some(Round.Status.Draft) -> Set.empty[Long])) and
            (edit.select("input[name=reapply]").size === 1) and
            (edit.select("button[name=sourceCheckUi]").size === 1) and
            (checkStatus === OK) and (saved must beSome(SEE_OTHER)) and
            (inRound(round.getId) === Set(101L, 102L)) and (Round.findById(round.getId).get.inReview must beTrue)
      }
    }

    "keep few drafts per admin and drop expired ones, never a saved source [S4]" in {
      val commons = new FakeCommonsSource(Seq(FakeFile(Image(101L, "File:One.jpg", None, None, 1000, 800))))
      testDbAppWith(bind[CommonsSource].toInstance(commons)) { implicit app =>
        val contest = contestDao.create(None, "WLE", 2026, "Nepal")
        val admin = userDao.create(User("Admin", "admin@example.com", None, Set("admin"), contestId = contest.id))
        val second = userDao.create(User("Second", "second@example.com", None, Set("admin"), contestId = contest.id))
        val round = roundDao.create(Round(None, 1, Some("Kept"), contest.getId))
        val expired = checkDraft(app, second, contest.getId, "File:One.jpg")
        val bound = checkDraft(app, second, contest.getId, "File:One.jpg")
        DB.autoCommit { implicit s =>
          sql"UPDATE round_source SET round_id = ${round.getId} WHERE id = $bound".update()
          sql"""UPDATE round_source SET created_at = DATE_SUB(CURRENT_TIMESTAMP, INTERVAL 2 DAY)
                WHERE id IN (${Seq(expired, bound)})""".update()
        }
        val drafts = (1 to 8).map(_ => checkDraft(app, admin, contest.getId, "File:One.jpg"))
        val kept = DB.readOnly(implicit s => sql"SELECT id FROM round_source ORDER BY id".map(_.long(1)).list())
        val orphans = DB.readOnly(implicit s => sql"""SELECT COUNT(*) FROM round_source_input i
          LEFT JOIN round_source s ON s.id = i.source_id WHERE s.id IS NULL""".map(_.int(1)).single().get)
        (kept === (bound +: drafts.takeRight(5)).toList) and (orphans === 0)
      }
    }

    "select exactly the 12 listed files of a contest of 340 [A-31]" in {
      val contestFiles = (1L to 340L).map(id => Image(id, s"File:Contest $id.jpg", None, None, 1000, 800))
      val listed = (1 to 12).map(i => contestFiles(i * 27))
      testDbAppWith(bind[CommonsSource].toInstance(new FakeCommonsSource(contestFiles.map(FakeFile(_))))) { implicit app =>
        val (contest, admin) = contestWithFiles(contestFiles)
        val list = listed.map(_.title).mkString("\n")
        val id = checkDraft(app, admin, contest.getId, list)
        val saved = status(postAs(app, Some(admin.email), "/admin/rounds/save",
          listFields(contest.getId, list) :+ ("sourceId" -> id.toString)))
        val rounds = Round.findByContest(contest.getId)
        (saved === SEE_OTHER) and (rounds.size === 1) and
          (inRound(rounds.head.getId) === listed.map(_.pageId).toSet)
      }
    }

    "count, preview and fill the same files of a filtered list [R1]" in {
      val images = (1L to 6L).map(id => Image(id, s"File:F$id.jpg", None, None,
        if (id <= 4) 2000 else 500, if (id <= 4) 1500 else 400))
      testDbAppWith(bind[CommonsSource].toInstance(new FakeCommonsSource(images.map(FakeFile(_))))) { implicit app =>
        val (contest, admin) = contestWithFiles(images)
        val list = images.map(_.title).mkString("\n")
        val fields = listFields(contest.getId, list).filterNot(_._1 == "minMpx") :+ ("minMpx" -> "2")
        val id = (contentAsJson(postAs(app, Some(admin.email), "/admin/rounds/source-check", fields)) \ "sourceId").as[Long]
        val preview = DB.readOnly(implicit s => sql"""SELECT page_id FROM round_source_file
          WHERE source_id = $id AND disposition = 'eligible'""".map(_.long(1)).list().toSet)
        val saved = status(postAs(app, Some(admin.email), "/admin/rounds/save", fields :+ ("sourceId" -> id.toString)))
        val round = Round.findByContest(contest.getId).head
        val filled = inRound(round.getId)
        val handler = app.injector.instanceOf[RoundDistributionHandler]
        val nothingNew = handler.countNew(round.getId)
        DB.autoCommit(implicit s => sql"DELETE FROM round_image WHERE round_id = ${round.getId} AND page_id = 1".update())
        val oneNew = handler.countNew(round.getId)
        (saved === SEE_OTHER) and (preview === Set(1L, 2L, 3L, 4L)) and (filled === preview) and
          (nothingNew === 0L) and (oneNew === 1L)
      }
    }

    "make one round and no second assignment of a list submitted twice [R1]" in {
      val images = (1L to 4L).map(id => Image(id, s"File:F$id.jpg", None, None, 1000, 800))
      testDbAppWith(bind[CommonsSource].toInstance(new FakeCommonsSource(images.map(FakeFile(_))))) { implicit app =>
        val (contest, admin) = contestWithFiles(images)
        val list = images.map(_.title).mkString("\n")
        val id = checkDraft(app, admin, contest.getId, list)
        val fields = listFields(contest.getId, list) ++
          Seq("sourceId" -> id.toString, "submitToken" -> "0b9a1a52-4bd4-4d5e-9a57-1f1f4f7d2a10")
        val first = status(postAs(app, Some(admin.email), "/admin/rounds/save", fields))
        val second = status(postAs(app, Some(admin.email), "/admin/rounds/save", fields))
        val rounds = Round.findByContest(contest.getId)
        val rows = DB.readOnly(implicit s => sql"SELECT COUNT(*) FROM round_image WHERE round_id = ${rounds.head.getId}"
          .map(_.int(1)).single().get)
        (first === SEE_OTHER) and (second === SEE_OTHER) and (rounds.size === 1) and (rows === 4)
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
    imageDao.batchInsert(images)
    db.scalikejdbc.CategoryLinkJdbc.addToCategory(contestDao.findById(contest.getId).get.categoryId.get, images)
    (contest, userDao.create(User("Admin", "admin@example.com", None, Set("admin"), contestId = contest.id)))
  }

  private def sourceCount(): Int =
    DB.readOnly(implicit s => sql"SELECT COUNT(*) FROM round_source".map(_.int(1)).single().get)

  private def outcomes(sourceId: Long): Seq[(String, Option[Long])] = DB.readOnly(implicit s =>
    sql"SELECT outcome, page_id FROM round_source_input WHERE source_id = $sourceId ORDER BY line_number"
      .map(rs => rs.string(1) -> rs.longOpt(2)).list())

  private def sourceFiles(sourceId: Long): Seq[Long] = DB.readOnly(implicit s =>
    sql"SELECT page_id FROM round_source_file WHERE source_id = $sourceId ORDER BY page_id".map(_.long(1)).list())

  private def inRound(roundId: Long): Set[Long] = RoundImageJdbc.byRound(roundId).map(_.pageId).toSet

  private def listFields(contestId: Long, list: String): Seq[(String, String)] =
    Seq("number" -> "0", "name" -> "Final", "contest" -> contestId.toString, "roles" -> "jury", "rates" -> "1",
      "minMpx" -> "No", "minSize" -> "No", "mediaType" -> "all", "sourceMode" -> "list",
      "sourceControlsShown" -> "true", "sourceFileList" -> list)

  private def reapplyFields(round: Round, list: String): Seq[(String, String)] =
    listFields(round.contestId, list).filterNot(_._1 == "number") ++
      Seq("id" -> round.getId.toString, "number" -> round.number.toString, "reapply" -> "true")

  private def postAs(app: Application, email: Option[String], path: String, fields: Seq[(String, String)],
      session: (String, String)*) = {
    val request = FakeRequest(POST, path).withFormUrlEncodedBody(fields: _*)
    route(app, email.fold(request)(e => request.withSession(((Secured.UserName -> e) +: session): _*)).withCSRFToken).get
  }

  private def checkDraft(app: Application, user: User, contestId: Long, list: String): Long = {
    val response = postAs(app, Some(user.email), "/admin/rounds/source-check", listFields(contestId, list),
      Secured.CurrentContestId -> contestId.toString)
    status(response) must_== OK
    (contentAsJson(response) \ "sourceId").as[Long]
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
