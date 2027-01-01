package controllers
package contest.imports

import db.scalikejdbc.User
import play.api.Application
import play.api.libs.json.{JsNull, JsString}
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import services.imports.{FakeCommonsSource, FakeFile, FakeMonumentListSource, ImageImportHandler, NameProbe}
import services.jobs.JobJdbc
import testkit.SharedWikimedia.Fakes
import testkit.TestData
import testkit.{AuthzCast, ScopedAppDbSpec, Unique}
import ua.org.wikimedia.wlx.jury.{ContestJury, Image}

import java.net.URLEncoder
import java.nio.charset.StandardCharsets.UTF_8
import java.util.regex.Pattern
import scala.concurrent.Future

/** The import form's identity warning (support diagnostics plan, DG10): the health page's H1 check
  * of the form's source against the contest's name, year and country, shown with the form and as
  * the admin types (the script's GET), before anything is queued; a warning only, never a refusal.
  * Over a stub Commons ([[FakeCommonsSource]]).
  */
class ImportIdentityWarningSpec extends ScopedAppDbSpec {

  /** The example's sources, each its own ([[Unique]]): a suffix in brackets, which ends the country the check reads
    * (`ContestIdentity`), so the warning names them as without it.
    *
    * @param nepalCategory the category of another contest, year and country
    * @param matching      the category of the contest's own year and kind, which matches it
    * @param nepalName     a name with no prefix, which Commons has both as a page and as a category
    */
  private final case class Sources(nepalCategory: String, matching: String, nepalName: String)

  private def sources(): Sources = {
    val n = Unique.next()
    Sources(s"Category:Images from Wiki Loves Monuments 2026 in Nepal ($n)",
      s"Category:Images from Wiki Loves Earth 2020 ($n)", s"Wiki Loves Monuments 2026 in Nepal ($n)")
  }

  private val warning =
    "This contest is Wiki Loves Earth 2020, but the source names Wiki Loves Monuments 2026 in Nepal."

  private def withCommons[T](body: Sources => Application => T): T = {
    val src = sources()
    // the stub Commons file: an import writes it, so its page id and title are the example's own
    val page = Unique.pageIds(1).head
    val file = FakeFile(Image(page, s"File:Nepal temple $page.jpg", None, None, 640, 480, None))
    testDbAppFaking(
      Fakes.commons(new FakeCommonsSource(Seq(file),
        names =
          Map(src.nepalName -> NameProbe(page = true, category = true, categoryFiles = 12, pageFiles = Some(3)))))
        .withMonumentLists(new FakeMonumentListSource())
        // the sources its examples import or the files page counts
        .owning(src.nepalCategory, src.matching)
    )(body(src))
  }

  /** An old international WLE 2020 contest (the Nepal case), with its admin. */
  private def fixture(source: Option[String] = None, email: String = Unique.email("admin")): (ContestJury, User) = {
    val contest = TestData.insertContest("Wiki Loves Earth", 2020, "", images = source)
    val admin = TestData.createAccount(User("Admin", email, None, Set("admin"), contestId = contest.id))
    (contest, admin)
  }

  private def get(app: Application, path: String, user: User, script: Boolean = false): Future[Result] = {
    val request = FakeRequest(GET, path).withSession(Secured.UserName -> user.email)
    route(app, if (script) request.withHeaders("X-Requested-With" -> "XMLHttpRequest") else request).get
  }

  private def check(app: Application, contest: ContestJury, user: User, source: String): Future[Result] =
    get(app, s"/contest/${contest.getId}/importimages/source-identity?source=${URLEncoder.encode(source, UTF_8)}", user,
      script = true)

  private def importSource(contest: ContestJury): Option[String] =
    JobJdbc.latestBySubjects(ImageImportHandler.Kind, ImageImportHandler.SubjectType, Seq(contest.getId))
      .get(contest.getId).map(ImageImportHandler.paramsOf(_).source)

  "the import form's identity warning (DG10) [A-29]" should {

    "be shown with the form for the contest's source, and hidden for a matching one" in {
      withCommons { src => implicit app =>
        val (contest, admin) = fixture(Some(src.nepalCategory))
        val html = contentAsString(get(app, s"/contest/${contest.getId}/images", admin))
        html must contain(warning)
        html must beMatching(
          """(?s).*<div id="source-identity-warning" class="alert alert-warning py-2" role="status"\s+data-src="[^"]+"\s+>This contest.*""")
        html must contain(s"""data-src="/contest/${contest.getId}/importimages/source-identity"""")

        val (own, ownAdmin) = fixture(Some(src.matching), Unique.email("own.admin"))
        val ownHtml = contentAsString(get(app, s"/contest/${own.getId}/images", ownAdmin))
        ownHtml must beMatching("""(?s).*<div id="source-identity-warning"[^>]*\s+hidden></div>.*""")
      }
    }

    "answer the script's check of a typed source, without a Commons call, for the contest's admins only" in {
      withCommons { src => implicit app =>
        val (contest, admin) = fixture()
        val r = check(app, contest, admin, src.nepalCategory)
        status(r) === OK
        header(CACHE_CONTROL, r) must beSome("no-store")
        (contentAsJson(r) \ "warning").get === JsString(warning + " Imported files are added to the files the contest " +
          "already has. For a new contest or year, ask the tool administrators for a new contest. You can still import.")
        (contentAsJson(check(app, contest, admin, "Category:Images from Wiki Loves Earth 2020 in Nepal")) \ "warning")
          .get === JsNull
        (contentAsJson(check(app, contest, admin, "")) \ "warning").get === JsNull

        val other = TestData.insertContest("Wiki Loves Earth", 2026, "")
        // the admin is the fixture's; the inactive member has the role "no" here
        val cast =
          AuthzCast(contest.getId, other.getId, inactive = AuthzCast.Inactive.NoRole(), admin = false,
            tag = Unique.tag()).create()
        for (user <- Seq(cast.organizer, cast.juror, cast.inactive.get, cast.otherAdmin)) {
          val denied = check(app, contest, user, src.nepalCategory)
          status(denied) === FORBIDDEN
          contentAsString(denied) must not(contain("Wiki Loves Monuments"))
        }
        status(route(app,
          FakeRequest(GET, s"/contest/${contest.getId}/importimages/source-identity?source=x")
            .withHeaders("X-Requested-With" -> "XMLHttpRequest"))
          .get) === UNAUTHORIZED

        // root: no member, allowed
        val asRoot = check(app, contest, cast.root.get, src.nepalCategory)
        status(asRoot) === OK
        (contentAsJson(asRoot) \ "warning").as[String] must startWith(warning)
      }
    }

    "never switch the session's contest: a script's request (CLAUDE.md, Contest switching)" in {
      withCommons { src => implicit app =>
        val (contest, admin) = fixture()
        val (second, _) = fixture(None, Unique.email("second.admin"))
        TestData.addMembership(admin.getId, second.getId, "admin")
        val r = route(app,
          FakeRequest(GET, s"/contest/${second.getId}/importimages/source-identity?source=x")
            .withSession(Secured.UserName -> admin.email, Secured.CurrentContestId -> contest.getId.toString)
            .withHeaders("X-Requested-With" -> "XMLHttpRequest"))
          .get
        status(r) === OK
        header(SET_COOKIE, r) must beNone
        session(r).get(Secured.CurrentContestId) must beNone
      }
    }

    "never refuse: the import is queued, and the page then warns for the contest's new source" in {
      withCommons { src => implicit app =>
        val (contest, admin) = fixture()
        val sent = route(app,
          FakeRequest(POST, s"/contest/${contest.getId}/importimages")
            .withSession(Secured.UserName -> admin.email)
            .withFormUrlEncodedBody("source" -> src.nepalCategory, "list" -> "", "action" -> "import.files")
            .withCSRFToken)
          .get
        status(sent) === SEE_OTHER
        importSource(contest) must beSome(src.nepalCategory)
        // said with the queued job (also for a send without the script), once: not again in the box
        val said = flash(sent).get(ImageController.SourceWarningFlash)
        said.getOrElse("") must startWith(warning)
        val html = contentAsString(route(app,
          FakeRequest(GET, s"/contest/${contest.getId}/images")
            .withSession(Secured.UserName -> admin.email).withFlash(ImageController.SourceWarningFlash -> said.get))
          .get)
        html must contain("""id="import-identity-flash"""")
        html.split(Pattern.quote(warning), -1).length - 1 === 1
        html must beMatching("""(?s).*<div id="source-identity-warning"[^>]*\s+hidden></div>.*""")
        // later, without the flash: the box says it for the contest's source
        contentAsString(get(app, s"/contest/${contest.getId}/images", admin)) must contain(warning)
        // a matching source: no flash
        val (own, ownAdmin) = fixture(None, Unique.email("own.admin"))
        val ok = route(app,
          FakeRequest(POST, s"/contest/${own.getId}/importimages")
            .withSession(Secured.UserName -> ownAdmin.email)
            .withFormUrlEncodedBody("source" -> src.matching, "list" -> "",
              "action" -> "import.files")
            .withCSRFToken)
          .get
        status(ok) === SEE_OTHER
        flash(ok).get(ImageController.SourceWarningFlash) must beNone
      }
    }

    "show the warning with the both-exist choice for the typed name, before anything is queued" in {
      withCommons { src => implicit app =>
        val (contest, admin) = fixture()
        val asked = route(app,
          FakeRequest(POST, s"/contest/${contest.getId}/importimages")
            .withSession(Secured.UserName -> admin.email)
            .withFormUrlEncodedBody("source" -> src.nepalName, "list" -> "", "action" -> "import.files")
            .withCSRFToken)
          .get
        status(asked) === OK
        val html = contentAsString(asked)
        html must contain("""id="source-choice"""")
        html must contain(warning)
        importSource(contest) must beNone
      }
    }
  }
}
