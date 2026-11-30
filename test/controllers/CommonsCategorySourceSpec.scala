package controllers

import db.scalikejdbc.{ImageJdbc, PlayTestDb, Round, RoundImageJdbc, TestDb, User, UserContestJdbc}
import org.intracer.wmua.Image
import org.intracer.wmua.cmd.DistributeImages
import org.jsoup.Jsoup
import play.api.Application
import play.api.i18n.{Lang, MessagesApi}
import play.api.inject.bind
import play.api.test.CSRFTokenHelper._
import play.api.test.{FakeRequest, PlaySpecification}
import scalikejdbc._
import services.distribution.{DistributionSource, RoundDistributionHandler, RoundSourceSnapshot}
import services.imports.{CommonsSource, FakeCommonsSource, FakeFile}

import scala.jdk.CollectionConverters._

/** The round form's "Commons category (all its files)" (R6b, V122): offered and labelled apart from "Category within
  * contest files", with its own "Also add these files to the contest's files" box, unticked; saved by the round
  * form's one button, its files listed and looked up by the fill; its lines browsable as a list's. Saved only by the
  * contest's admins (the round form's permission), with the CSRF token.
  */
class CommonsCategorySourceSpec extends PlaySpecification with PlayTestDb {
  sequential

  private val Intake = "Category:Intake"

  private def image(id: Long) = Image(id, s"File:Image$id.jpg", None, None, 1000, 800)

  /** Commons: the contest's files 1-3 and file 101, outside the contest; the category has 1 and 101. */
  private val commons = new FakeCommonsSource((Seq(1L, 2L, 3L, 101L)).map(i => FakeFile(image(i))),
    members = Map(Intake -> Seq(1L, 101L), Empty -> Nil))

  /** A category with no file on Commons. */
  private lazy val Empty = "Category:Empty"

  /** The category filter's files, from the same members. */
  private val distributeImages = new DistributeImages(ImageJdbc) {
    override def categoryFileIds(category: Option[String]): Iterable[Long] =
      category.filter(_ == Intake).fold(Seq.empty[Long])(_ => Seq(1L, 101L))
  }

  private def app[T](body: Application => T): T =
    testDbAppWith(bind[CommonsSource].toInstance(commons), bind[DistributeImages].toInstance(distributeImages))(body)

  "a Commons category source" should {

    "be offered on the round form apart from Category within contest files, with its own box unticked" in {
      app { implicit app =>
        val (contest, admin) = contestWithFiles()
        val page = Jsoup.parse(contentAsString(getAs(app, admin, s"/admin/rounds/edit?contestId=${contest.getId}")))
        val messages = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))
        val label = page.select("label[for=source-mode-commons_category]").text
        val box = page.select("#source-panel-commons_category input[type=checkbox][name=categoryToContest]")
        (label === messages("round.source.commons_category")) and
          (page.select("label[for=source-mode-category]").text === messages("round.source.category")) and
          (box.size === 1) and (box.hasAttr("checked") must beFalse) and
          (page.select("#source-panel-commons_category a[data-help-topic=commons-category]").size === 1)
      }
    }

    "be saved with the one button, take the category's files from Commons and link the outside ones when ticked" in {
      app { implicit app =>
        val (contest, admin) = contestWithFiles()
        val saved = postAs(app, Some(admin.email), fields(contest.getId) :+ ("categoryToContest" -> "true"))
        // the save (and its inline fill) done before the round is read
        status(saved) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        val sourceId = DistributionSource.currentList(round.getId).get
        val review = Jsoup.parse(contentAsString(getAs(app, admin, s"/admin/rounds/${round.getId}/review")))
        val browse = Jsoup.parse(contentAsString(getAs(app, admin, s"/admin/rounds/source/$sourceId")))
        val messages = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))
        val category = contestDao.findById(contest.getId).get.categoryId.get
        (status(saved) === SEE_OTHER) and (redirectLocation(saved) must beSome(contain("/review"))) and
          (DistributionSource.currentSource(round.getId).map(_._2) must beSome(RoundSourceSnapshot.CommonsCategory)) and
          (RoundImageJdbc.byRound(round.getId).map(_.pageId).toSet === Set(1L, 101L)) and
          (review.select(s"#round-review-source a[href^='/admin/rounds/source/$sourceId']").text ===
            messages("round.source.summary.commons_category", 2, 0, 0)) and
          (browse.select("h1").text must startWith(messages("round.source.page.title.commons_category", round.number,
            round.description))) and
          (browse.select("#round-source-lines tbody tr").asScala.map(_.attr("data-outcome")).toSeq === Seq("found", "found")) and
          (DB.readOnly(implicit s => linkedIn(category, Seq(101L))) === Set(101L))
      }
    }

    "keep its outside files the round's only when unticked" in {
      app { implicit app =>
        val (contest, admin) = contestWithFiles()
        status(postAs(app, Some(admin.email), fields(contest.getId))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        val category = contestDao.findById(contest.getId).get.categoryId.get
        (RoundImageJdbc.byRound(round.getId).map(_.pageId).toSet === Set(1L, 101L)) and
          (DB.readOnly(implicit s => linkedIn(category, Seq(101L))) must beEmpty)
      }
    }

    "be refused without a category, and take a name without its namespace as the category" in {
      app { implicit app =>
        val (contest, admin) = contestWithFiles()
        val messages = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))
        val none = postAs(app, Some(admin.email), fields(contest.getId, ""))
        val page = Jsoup.parse(contentAsString(none))
        // said at "Only files in category" (review F53), not as "Choose a file source"
        val refused = (status(none),
          page.select("#category-first").text.contains(messages(EditRound.CommonsCategoryRequiredKey)),
          page.text.contains(messages("round.source.mode.required")), Round.findByContest(contest.getId).size)
        status(postAs(app, Some(admin.email), fields(contest.getId, "Intake"))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        (refused === ((BAD_REQUEST, true, false, 0))) and (round.category must beSome(Intake)) and
          (RoundImageJdbc.byRound(round.getId).map(_.pageId).toSet === Set(1L, 101L))
      }
    }

    "not be saved by an organizer, a juror, another contest's admin, an inactive member or a signed-out user" in {
      app { implicit app =>
        val (contest, admin) = contestWithFiles()
        val other = contestDao.create(None, "WLM", 2026, "Nepal")
        val organizer = userDao.create(User("Org", "org@example.com", None, Set("organizer"), contestId = contest.id))
        val juror = userDao.create(User("Jury", "jury@example.com", None, Set("jury"), contestId = contest.id))
        val outsider = userDao.create(User("Other", "other@example.com", None, Set("admin"), contestId = other.id))
        val inactive = userDao.create(User("Former", "former@example.com", None, Set("admin"), contestId = other.id))
        UserContestJdbc.createMembership(inactive.getId, contest.getId, User.NO_ROLE)
        // the inactive member in the round's contest, where its membership is 'no'
        val denied = Seq(organizer -> contest.getId, juror -> contest.getId, outsider -> other.getId,
          inactive -> contest.getId).map { case (u, current) =>
          status(postAs(app, Some(u.email), fields(contest.getId), Secured.CurrentContestId -> current.toString))
        }
        val signedOut = postAs(app, None, fields(contest.getId))
        val versions = DB.readOnly(implicit s => sql"SELECT COUNT(*) FROM round_source".map(_.int(1)).single().get)
        (denied === Seq.fill(4)(FORBIDDEN)) and (status(signedOut) === SEE_OTHER) and
          (redirectLocation(signedOut) must beSome(startWith("/auth"))) and
          (Round.findByContest(contest.getId) must beEmpty) and (versions === 0)
      }
    }
  }

  "the round form's POST with a Commons category" should {

    "show a failed reading's reason in its summary, not 0 eligible files (review F51)" in {
      app { implicit app =>
        val (contest, admin) = contestWithFiles()
        val messages = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))
        val saved = postAs(app, Some(admin.email), fields(contest.getId, Empty))
        val review = Jsoup.parse(contentAsString(getAs(app, admin, redirectLocation(saved).get)))
        val reason = messages(RoundDistributionHandler.CategoryEmptyKey, Empty, 1L)
        (status(saved) === SEE_OTHER) and
          (review.select(".round-source-unread").text must startWith(messages("round.source.summary.commons_category.failed", reason))) and
          (review.text must not(contain(messages("round.source.summary.commons_category", 0, 0, 0))))
      }
    }

    "say beside Count that it counts the category's last reading and when, or that it isn't read (F52, G3)" in {
      app { implicit app =>
        val (contest, admin) = contestWithFiles()
        // the database's clock around the reading (DbTime: whatever the JVM's and the session's zones)
        def dbNow = DB.readOnly(implicit s => sql"SELECT UNIX_TIMESTAMP(NOW(3))".map(rs =>
          db.scalikejdbc.DbTime.fromEpochSeconds(rs.bigDecimal(1))).single().get)
        val from = dbNow.truncatedTo(java.time.temporal.ChronoUnit.MINUTES)
        status(postAs(app, Some(admin.email), fields(contest.getId))) must_== SEE_OTHER
        val to = dbNow
        val round = Round.findByContest(contest.getId).head
        status(postAs(app, Some(admin.email), fields(contest.getId, Empty).map {
          case ("name", _) => "name" -> "Empty"; case p => p })) must_== SEE_OTHER
        val empty = Round.findByContest(contest.getId).find(_.name.contains("Empty")).get
        val messages = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))
        def note(r: Round) = (contentAsJson(getAs(app, admin, s"/admin/rounds/newfiles?id=${r.getId}")) \ "note").asOpt[String]
        val Time = """.*(\d{4}-\d{2}-\d{2} \d{2}:\d{2} UTC).*""".r
        val read = note(round)
        val at = read.collect { case Time(t) => java.time.Instant.from(RoundController.ReadAtFormat.parse(t)) }
        (read must beSome(messages(RoundController.CategoryReadCountKey, at.map(RoundController.ReadAtFormat.format).getOrElse("?")))) and
          (at must beSome[java.time.Instant].which(t => !t.isBefore(from) && !t.isAfter(to))) and
          (note(empty) must beSome(messages(RoundController.CategoryReadCountKey + ".failed")))
      }
    }

    "render both choices of the refusals' category count, through the job's message (review of G3)" in {
      app { implicit app =>
        implicit val messages: play.api.i18n.Messages = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))
        import services.jobs.JobError
        val max = RoundSourceSnapshot.MaxLines.toString
        (JobError(RoundDistributionHandler.CategoryEmptyKey, Seq("Category:A", "1")).message ===
          "The category Category:A has no files directly in it, or does not exist (files of subcategories are not taken).") and
          (JobError(RoundDistributionHandler.CategoryEmptyKey, Seq("Category:A, Category:B", "2")).message ===
            "The categories Category:A, Category:B have no files directly in them, or do not exist (files of subcategories are not taken).") and
          (JobError(RoundDistributionHandler.CategoryTooLargeKey, Seq("Category:A", max, "1")).message ===
            "The category Category:A has more than 100,000 files: a round takes at most 100,000 files from a Commons category or a file list.") and
          (JobError(RoundDistributionHandler.CategoryTooLargeKey, Seq("Category:A, Category:B", max, "2")).message ===
            "The categories Category:A, Category:B together have more than 100,000 files: a round takes at most 100,000 files from a Commons category or a file list.")
      }
    }

    "show a failed reading on the Rounds page with its reason and its job's link (review of G3)" in {
      app { implicit app =>
        val (contest, admin) = contestWithFiles()
        val messages = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))
        status(postAs(app, Some(admin.email), fields(contest.getId, Empty))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        val job = services.RoundService.latestFillJob(round).get
        val page = Jsoup.parse(contentAsString(getAs(app, admin, s"/admin/rounds?contestId=${contest.getId}")))
        val unread = page.select(".round-source-unread")
        (unread.text must contain(messages("round.source.summary.commons_category.failed",
          messages(RoundDistributionHandler.CategoryEmptyKey, Empty, 1L)))) and
          (unread.select(s"a[href='/admin/jobs/${job.id}']").size === 1)
      }
    }

    "be refused without the CSRF token, writing nothing" in {
      CsrfTestApp.withCsrfApp { implicit app =>
        val (contest, admin) = contestWithFiles()
        val response = route(app, FakeRequest(POST, "/admin/rounds/save").withFormUrlEncodedBody(fields(contest.getId): _*)
          .withSession(Secured.UserName -> admin.email)).get
        (status(response) === FORBIDDEN) and (Round.findByContest(contest.getId) must beEmpty) and
          (DB.readOnly(implicit s => sql"SELECT COUNT(*) FROM round_source".map(_.int(1)).single().get) === 0)
      }
    }
  }

  /** A contest with files 1-3 in its category, and its admin. */
  private def contestWithFiles()(implicit app: Application) = {
    val contest = contestDao.create(None, "WLE", 2026, "Nepal")
    TestDb.setSource(contest.getId, Some("Category:Contest"))
    val images = Seq(1L, 2L, 3L).map(image)
    imageDao.batchInsert(images)
    db.scalikejdbc.CategoryLinkJdbc.addToCategory(contestDao.findById(contest.getId).get.categoryId.get, images)
    (contest, userDao.create(User("Admin", s"admin${contest.getId}@example.com", None, Set("admin"), contestId = contest.id)))
  }

  private def fields(contestId: Long, category: String = Intake): Seq[(String, String)] =
    Seq("number" -> "0", "name" -> "Final", "contest" -> contestId.toString, "roles" -> "jury", "rates" -> "1",
      "minMpx" -> "No", "minSize" -> "No", "mediaType" -> "all", "sourceMode" -> RoundSourceSnapshot.CommonsCategory,
      "sourceControlsShown" -> "true", "source" -> category)

  private def getAs(app: Application, user: User, path: String) =
    route(app, FakeRequest(GET, path).withSession(Secured.UserName -> user.email)).get

  private def postAs(app: Application, email: Option[String], fields: Seq[(String, String)], session: (String, String)*) = {
    val request = FakeRequest(POST, "/admin/rounds/save").withFormUrlEncodedBody(fields: _*)
    route(app, email.fold(request)(e => request.withSession(((Secured.UserName -> e) +: session): _*)).withCSRFToken).get
  }

  /** Of `pageIds`, those in the category `categoryId` (its `category_members`): read here, as #258's specs do. */
  private def linkedIn(categoryId: Long, pageIds: Seq[Long])(implicit session: DBSession): Set[Long] =
    if (pageIds.isEmpty) Set.empty
    else sql"SELECT page_id FROM category_members WHERE category_id = $categoryId AND page_id IN ($pageIds)"
      .map(_.long(1)).list().toSet
}
