package controllers
package round.source

import db.scalikejdbc.DbTime
import db.scalikejdbc.{Round, RoundImageJdbc, TestDb, User, UserContestJdbc}
import org.jsoup.Jsoup
import play.api.Application
import play.api.i18n.Messages
import play.api.i18n.{Lang, MessagesApi}
import play.api.libs.json.JsObject
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import services.RoundService
import services.distribution.{DistributionSource, RoundDistributionHandler, RoundSourceSnapshot}
import services.imports.{FakeCommonsSource, FakeFile}
import services.imports.{FileTitlePage, ImportSource}
import services.jobs.JobStatus
import testkit.SharedWikimedia.Fakes
import testkit.TestData
import testkit.TestData.addContestFiles
import testkit.{AuthzCast, CsrfTestApp, ScopedAppDbSpec, Unique}
import ua.org.wikimedia.wlx.jury.Image
import views.RoundLabel

import java.time.Instant
import java.time.temporal.ChronoUnit
import scala.jdk.CollectionConverters._

/** The round form's "Commons category (all its files)" (R6b, V122): offered and labelled apart from "Category within
  * contest files", with its own "Also add these files to the contest's files" box, unticked; saved by the round
  * form's one button, its files listed and looked up by the fill; its lines browsable as a list's. Saved only by the
  * contest's admins (the round form's permission), with the CSRF token.
  */
class CommonsCategorySourceSpec extends ScopedAppDbSpec {

  private def image(id: Long) = Image(id, s"File:Image$id.jpg", None, None, 1000, 800)

  /** An example's files, their page ids its own ([[Unique.pageIds]]), allocated before its app: the contest's 1-3 and
    * the 4th ([[outside]]), outside the contest; its categories and its [[Commons]].
    */
  private final class Files(val ids: Seq[Long]) {
    def id(n: Int): Long = ids(n - 1)
    def outside: Long = id(4)

    /** The category of the example's round, the example's own ([[Unique]]), as its fakes' keys are (testing practices
      * §2.6).
      */
    val intake: String = Unique.name("Category:Intake")

    /** A category with no file on Commons, the example's own as [[intake]]. */
    val empty: String = Unique.name("Category:Empty")
    val commons = new Commons(this)
  }

  /** Commons: the contest's files 1-3 and file 4, outside the contest; the category has 1 and 4. */
  private class Commons(files: Files) extends FakeCommonsSource(files.ids.map(i => FakeFile(image(i))),
        members = Map(files.intake -> Seq(files.id(1), files.outside), files.empty -> Nil)) {

    /** The category [[Files.intake]] with no file on Commons now (a newer reading of it fails). */
    @volatile var intakeEmptied = false
    override def listFileTitles(source: ImportSource, cursor: JsObject,
        limit: Int): FileTitlePage =
      if (intakeEmptied && source.title == files.intake) FileTitlePage(Nil, None)
      else super.listFileTitles(source, cursor, limit)
    override def categoryFileCount(category: String): Option[Long] =
      if (intakeEmptied && category == files.intake) Some(0L) else super.categoryFileCount(category)
  }

  /** The category filter's files, from the same members. */
  private def categoryFiles(files: Files): Map[String, Seq[Long]] = Map(files.intake -> Seq(files.id(1), files.outside))

  /** The example's app, with its files' Commons. */
  private def app[T](body: Files => Application => T): T = {
    val files = new Files(Unique.pageIds(4))
    testDbAppFaking(Fakes.commons(files.commons).withCategoryFiles(categoryFiles(files)))(body(files))
  }

  "a Commons category source" should {

    "be offered on the round form apart from Category within contest files, with its own box unticked" in {
      app { files => implicit app =>
        val (contest, admin) = contestWithFiles(files)
        val page = Jsoup.parse(contentAsString(getAs(app, admin, s"/admin/rounds/new?contestId=${contest.getId}")))
        val messages = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))
        val label = page.select("label[for=source-mode-commons_category]").text
        val box = page.select("#source-panel-commons_category input[type=checkbox][name=categoryToContest]")
        (label === messages("round.source.commons_category")) and
          (page.select("label[for=source-mode-category]").text === messages("round.source.category")) and
          (box.size === 1) and (box.hasAttr("checked") must beFalse) and
          (page.select("#source-commons-category-help a[data-help-topic=commons-category]").size === 1)
      }
    }

    "be saved with the one button, take the category's files from Commons and link the outside ones when ticked" in {
      app { files => implicit app =>
        val (contest, admin) = contestWithFiles(files)
        val saved = postAs(app, Some(admin.email),
          fields(contest.getId, files.intake) ++ Seq("categoryToContest" -> "true",
            "categoryToContestConfirmed" -> "true"))
        // the save (and its inline fill) done before the round is read
        status(saved) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        val sourceId = DistributionSource.currentList(round.getId).get
        val review = Jsoup.parse(contentAsString(getAs(app, admin, s"/admin/rounds/${round.getId}/files")))
        // its lines on Matching files' lines tab (design D, step 4, part 3; the page /admin/rounds/source/{id} before)
        val browse = Jsoup.parse(contentAsString(getAs(app, admin, s"/admin/rounds/${round.getId}/files?tab=lines")))
        val messages = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))
        val category = contestDao.findById(contest.getId).get.categoryId.get
        (status(saved) === SEE_OTHER) and (redirectLocation(saved) must beSome(contain("/files"))) and
          (DistributionSource.currentSource(round.getId).map(_._2) must beSome(RoundSourceSnapshot.CommonsCategory)) and
          (RoundImageJdbc.byRound(round.getId).map(_.pageId).toSet === Set(files.id(1), files.outside)) and
          (review.select(s"#round-review-source a[href^='/admin/rounds/${round.getId}/files?tab=lines']").text ===
            messages("round.source.summary.commons_category", 2, 0, 0)) and
          (browse.select("h2#round-source-title").text must startWith(
            messages("round.source.page.title.commons_category",
              RoundLabel.of(round)(messages)))) and
          (browse.select("#round-source-lines tbody tr").asScala.map(_.attr("data-outcome")).toSeq === Seq("found",
            "found")) and
          (linkedIn(category, Seq(files.outside)) === Set(files.outside))
      }
    }

    "keep its outside files the round's only when unticked" in {
      app { files => implicit app =>
        val (contest, admin) = contestWithFiles(files)
        status(postAs(app, Some(admin.email), fields(contest.getId, files.intake))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        val category = contestDao.findById(contest.getId).get.categoryId.get
        (RoundImageJdbc.byRound(round.getId).map(_.pageId).toSet === Set(files.id(1), files.outside)) and
          (linkedIn(category, Seq(files.outside)) must beEmpty)
      }
    }

    "be refused without a category, and take a name without its namespace as the category" in {
      app { files => implicit app =>
        val (contest, admin) = contestWithFiles(files)
        val messages = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))
        val none = postAs(app, Some(admin.email), fields(contest.getId, ""))
        val page = Jsoup.parse(contentAsString(none))
        // said at "Only files in category" (review F53), not as "Choose a file source"
        val refused = (status(none),
          page.select("#category-first").text.contains(messages(EditRound.CommonsCategoryRequiredKey)),
          page.text.contains(messages("round.source.mode.required")), Round.findByContest(contest.getId).size)
        status(postAs(app, Some(admin.email),
          fields(contest.getId, files.intake.stripPrefix("Category:")))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        (refused === ((BAD_REQUEST, true, false, 0))) and (round.category must beSome(files.intake)) and
          (RoundImageJdbc.byRound(round.getId).map(_.pageId).toSet === Set(files.id(1), files.outside))
      }
    }

    "not be saved by an organizer, a juror, another contest's admin, an inactive member or a signed-out user" in {
      app { files => implicit app =>
        val (contest, admin) = contestWithFiles(files)
        val other = TestData.insertContest("WLM", 2026, "Nepal")
        // the admin is contestWithFiles'; the inactive member an admin of the other contest, with no role here
        val cast = AuthzCast(contest.getId, other.getId, inactive = AuthzCast.Inactive.NoRoleHere(User.ADMIN_ROLE),
          root = false, admin = false, tag = Unique.tag()).create()
        // the inactive member in the round's contest, where its membership is 'no'
        val denied = Seq(cast.organizer -> contest.getId, cast.juror -> contest.getId, cast.otherAdmin -> other.getId,
          cast.inactive.get -> contest.getId).map { case (u, current) =>
          status(
            postAs(app, Some(u.email), fields(contest.getId, files.intake), Secured.CurrentContestId -> current.toString))
        }
        val signedOut = postAs(app, None, fields(contest.getId, files.intake))
        status(signedOut) // refused before the versions are counted
        // the versions of the example's contests: other examples' rows stay (testing practices §2.1a)
        val versions = sql"SELECT COUNT(*) FROM round_source WHERE contest_id IN (${contest.getId}, ${other.getId})"
          .map(_.int(1)).single().get
        (denied === Seq.fill(4)(FORBIDDEN)) and (status(signedOut) === SEE_OTHER) and
          (redirectLocation(signedOut) must beSome(startWith("/auth"))) and
          (Round.findByContest(contest.getId) must beEmpty) and (versions === 0)
      }
    }
  }

  "the round form's POST with a Commons category" should {

    "show a failed reading's reason in its summary, not 0 eligible files (review F51)" in {
      app { files => implicit app =>
        val (contest, admin) = contestWithFiles(files)
        val messages = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))
        val saved = postAs(app, Some(admin.email), fields(contest.getId, files.empty))
        val review = Jsoup.parse(contentAsString(getAs(app, admin, redirectLocation(saved).get)))
        val reason = messages(RoundDistributionHandler.CategoryEmptyKey, files.empty, 1L)
        (status(saved) === SEE_OTHER) and
          (review.select(".round-source-unread").text must startWith(
            messages("round.source.summary.commons_category.failed", reason))) and
          (review.text must not(contain(messages("round.source.summary.commons_category", 0, 0, 0))))
      }
    }

    "say beside Count that it counts the category's last reading and when, or that it isn't read (F52, G3)" in {
      app { files => implicit app =>
        val (contest, admin) = contestWithFiles(files)
        // the database's clock around the reading (DbTime: whatever the JVM's and the session's zones)
        def dbNow = sql"SELECT UNIX_TIMESTAMP(NOW(3))".map(rs =>
          DbTime.fromEpochSeconds(rs.bigDecimal(1))).single().get
        val from = dbNow.truncatedTo(ChronoUnit.MINUTES)
        status(postAs(app, Some(admin.email), fields(contest.getId, files.intake))) must_== SEE_OTHER
        val to = dbNow
        val round = Round.findByContest(contest.getId).head
        status(postAs(app, Some(admin.email),
          fields(contest.getId, files.empty).map {
            case ("name", _) => "name" -> "Empty"; case p => p
          })) must_== SEE_OTHER
        val empty = Round.findByContest(contest.getId).find(_.name.contains("Empty")).get
        val messages = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))
        def note(r: Round) =
          (contentAsJson(getAs(app, admin, s"/admin/rounds/newfiles?id=${r.getId}")) \ "note").asOpt[String]
        val Time = """.*(\d{4}-\d{2}-\d{2} \d{2}:\d{2} UTC).*""".r
        val read = note(round)
        val at = read.collect { case Time(t) => Instant.from(RoundController.ReadAtFormat.parse(t)) }
        (read must beSome(messages(RoundController.CategoryReadCountKey,
          at.map(RoundController.ReadAtFormat.format).getOrElse("?")))) and
          (at must beSome[Instant].which(t => !t.isBefore(from) && !t.isAfter(to))) and
          (note(empty) must beSome(messages(RoundController.CategoryReadCountKey + ".failed")))
      }
    }

    "render both choices of the refusals' category count, through the job's message (review of G3)" in {
      app { files => implicit app =>
        implicit val messages: Messages = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))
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

    "show a failed reading on the Rounds page with its reason, Retry beside the job's status for an admin only" in {
      app { files => implicit app =>
        val (contest, admin) = contestWithFiles(files)
        val organizer = TestData.createAccount(User("Org", s"org${contest.getId}@example.com", None, Set("organizer"),
          contestId = contest.id))
        val messages = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))
        val saved = postAs(app, Some(admin.email), fields(contest.getId, files.empty))
        status(saved) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        val job = RoundService.latestFillJob(round).get
        val reason = messages("round.source.summary.commons_category.failed",
          messages(RoundDistributionHandler.CategoryEmptyKey, files.empty, 1L))
        val page = Jsoup.parse(contentAsString(getAs(app, admin, s"/admin/rounds?contestId=${contest.getId}")))
        // an organizer sees the reason on the review page, with no Retry and no job link
        val asOrganizer = Jsoup.parse(contentAsString(getAs(app, organizer, redirectLocation(saved).get)))
        (page.select(".round-source-unread").text === reason) and
          (page.select(".round-source-unread a").size === 0) and
          (page.select(s"form.job-retry[action='/admin/jobs/${job.id}/retry']").size === 1) and
          (asOrganizer.select(".round-source-unread").text === reason) and
          (asOrganizer.select("form.job-retry").size === 0) and (asOrganizer.select(".round-source-unread a").size === 0)
      }
    }

    "keep the last reading's lines, left-out files and entries on the review page while a newer reading fails" in {
      app { files => implicit app =>
        val (contest, admin) = contestWithFiles(files)
        val messages = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))
        val saved = postAs(app, Some(admin.email), fields(contest.getId, files.intake))
        status(saved) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        val read = DistributionSource.currentList(round.getId).get
        // the files its fill left out, as a fill records them
        val fill = RoundService.latestFillJob(round).get
        sql"""UPDATE job SET state = JSON_SET(state, '$$.pruned',
          JSON_OBJECT('leftOut', 1, 'leftOutTitles', JSON_ARRAY('File:Left.jpg'))) WHERE id = ${fill.id}""".update()
        // a newer reading fails: the category empty on Commons now
        files.commons.intakeEmptied = true
        app.injector.instanceOf[RoundService].distributeNewFiles(round.getId, Some(admin.getId))
        val review = Jsoup.parse(contentAsString(getAs(app, admin, redirectLocation(saved).get)))
        // the lines tab, without a version: the version the round shows, the last one read
        val lines = Jsoup.parse(contentAsString(getAs(app, admin, s"/admin/rounds/${round.getId}/files?tab=lines")))
        val entries = contentAsString(getAs(app, admin, s"/admin/rounds/${round.getId}/entries"))(defaultAwaitTimeout,
          app.materializer)
        (DistributionSource.currentList(round.getId).get must be_>(read)) and
          (review.select(s"#round-review-source a[href^='/admin/rounds/${round.getId}/files?tab=lines']").text ===
            messages("round.source.summary.commons_category", 2, 0, 0)) and
          (lines.select("#round-source-report").attr("href") must startWith(s"/admin/rounds/source/$read/report")) and
          (lines.select("#round-source-lines tbody tr").size === 2) and
          (review.select(".round-source-unread").text === messages("round.source.summary.commons_category.newest.failed",
            messages(RoundDistributionHandler.CategoryEmptyKey, files.intake, 1L))) and
          (review.select("#round-review-left-out").text must contain(messages("round.source.left.out", 1))) and
          (entries must contain(s",$read,commons_category,"))
      }
    }

    "keep the Commons category title on the page of a version read before the current one (review of #263)" in {
      app { files => implicit app =>
        val (contest, admin) = contestWithFiles(files)
        val messages = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))
        status(postAs(app, Some(admin.email), fields(contest.getId, files.intake))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        val first = DistributionSource.currentList(round.getId).get
        // a newer reading, read too: the first one is an older version now
        app.injector.instanceOf[RoundService].distributeNewFiles(round.getId, Some(admin.getId))
        val page =
          Jsoup.parse(contentAsString(getAs(app, admin, s"/admin/rounds/${round.getId}/files?tab=lines&version=$first")))
        (DistributionSource.currentList(round.getId).get must be_>(first)) and
          (page.select("h2#round-source-title").text must startWith(messages("round.source.page.title.commons_category",
            RoundLabel.of(round)(messages))))
      }
    }

    "say on Count that the category is being read, not read, or read at a time not known (review of G3)" in {
      app { files => implicit app =>
        val (contest, admin) = contestWithFiles(files)
        val messages = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))
        def note(r: Round) =
          (contentAsJson(getAs(app, admin, s"/admin/rounds/newfiles?id=${r.getId}")) \ "note").asOpt[String]
        def setStatus(jobId: Long, status: String) =
          sql"UPDATE job SET status = $status WHERE id = $jobId".update()
        status(postAs(app, Some(admin.email), fields(contest.getId, files.empty))) must_== SEE_OTHER
        val empty = Round.findByContest(contest.getId).head
        val emptyFill = RoundService.latestFillJob(empty).get
        setStatus(emptyFill.id, JobStatus.Running)
        val reading = note(empty)
        setStatus(emptyFill.id, JobStatus.Cancelled)
        val unread = note(empty)
        // a version read whose fill didn't end done (failed after its listing): read, at a time not known
        status(postAs(app, Some(admin.email), fields(contest.getId, files.intake))) must_== SEE_OTHER
        val read = Round.findByContest(contest.getId).maxBy(_.getId)
        setStatus(RoundService.latestFillJob(read).get.id, JobStatus.Failed)
        (reading must beSome(messages(RoundController.CategoryReadCountKey + ".reading"))) and
          (unread must beSome(messages(RoundController.CategoryReadCountKey + ".unread"))) and
          (note(read) must beSome(messages(RoundController.CategoryReadCountKey + ".untimed")))
      }
    }

    "be refused without the CSRF token, writing nothing" in {
      CsrfTestApp.withCsrfApp { implicit app =>
        val files = new Files(Unique.pageIds(4))
        val (contest, admin) = contestWithFiles(files)
        val response = route(app,
          FakeRequest(POST, "/admin/rounds/save").withFormUrlEncodedBody(fields(contest.getId, files.intake): _*)
            .withSession(Secured.UserName -> admin.email))
          .get
        (status(response) === FORBIDDEN) and (Round.findByContest(contest.getId) must beEmpty) and
          (sql"SELECT COUNT(*) FROM round_source WHERE contest_id = ${contest.getId}".map(_.int(1)).single().get === 0)
      }
    }
  }

  /** A contest with files 1-3 in its category, and its admin. */
  private def contestWithFiles(files: Files)(implicit app: Application) = {
    val contest = TestData.insertContest("WLE", 2026, "Nepal")
    TestDb.setSource(contest.getId, Some("Category:Contest"))
    val images = files.ids.take(3).map(image)
    addContestFiles(contest.getId, images)
    (contest,
      TestData.createAccount(
        User("Admin", s"admin${contest.getId}@example.com", None, Set("admin"), contestId = contest.id)))
  }

  private def fields(contestId: Long, category: String): Seq[(String, String)] =
    Seq("number" -> "0", "name" -> "Final", "contest" -> contestId.toString, "roles" -> "jury", "rates" -> "1",
      "minMpx" -> "No", "minSize" -> "No", "mediaType" -> "all", "sourceMode" -> RoundSourceSnapshot.CommonsCategory,
      "sourceControlsShown" -> "true", "source" -> category)

  private def getAs(app: Application, user: User, path: String) =
    route(app, FakeRequest(GET, path).withSession(Secured.UserName -> user.email)).get

  private def postAs(app: Application, email: Option[String], fields: Seq[(String, String)],
      session: (String, String)*) = {
    val request = FakeRequest(POST, "/admin/rounds/save").withFormUrlEncodedBody(fields: _*)
    route(app,
      email.fold(request)(e => request.withSession(((Secured.UserName -> e) +: session): _*)).withCSRFToken).get
  }

  /** Of `pageIds`, those in the category `categoryId` (its `category_members`): read here, as #258's specs do. */
  private def linkedIn(categoryId: Long, pageIds: Seq[Long])(implicit s: DBSession): Set[Long] =
    if (pageIds.isEmpty) Set.empty
    else sql"SELECT page_id FROM category_members WHERE category_id = $categoryId AND page_id IN ($pageIds)"
      .map(_.long(1)).list().toSet
}
