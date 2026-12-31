package controllers
package contest.imports

import db.scalikejdbc.User
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import services.imports.{FakeCommonsSource, FakeFile, FakeMonumentListSource, ImageImportHandler}
import services.jobs.JobJdbc
import testkit.ScopedAppDbSpec
import testkit.SharedWikimedia.Fakes
import testkit.{TestData, Unique}
import ua.org.wikimedia.wlx.jury.{ContestJury, Image}

import scala.concurrent.Future

/** A source pasted with a wiki link's brackets (#111): the plain title is saved and imported; one that
  * is no title at all is a form error (400), never a 500.
  */
class WikiLinkSourceSpec extends ScopedAppDbSpec {

  /** The shared app over a stub Commons, which answers the example's `sources` too (each its own: [[Unique]]). */
  private def withCommons[T](sources: String*)(body: Application => T): T = {
    // the stub Commons file: an import writes it, so its page id and title are the example's own
    val page = Unique.pageIds(1).head
    val file = FakeFile(Image(page, s"File:Brazil $page.jpg", None, None, 640, 480, None))
    testDbAppFaking(
      Fakes.commons(new FakeCommonsSource(Seq(file))).withMonumentLists(new FakeMonumentListSource())
        .owning(sources: _*)
    )(body)
  }

  private def fixture(): (ContestJury, User) = {
    val contest = TestData.insertContest("Wiki Loves Earth", 2020, "Brazil")
    val admin = TestData.createAccount(User("Admin", Unique.email("admin"), None, Set("admin"), contestId = contest.id))
    (contest, admin)
  }

  private def send(app: Application, contest: ContestJury, user: User, source: String): Future[Result] =
    route(app,
      FakeRequest(POST, s"/contest/${contest.getId}/importimages")
        .withSession(Secured.UserName -> user.email)
        .withFormUrlEncodedBody("source" -> source, "list" -> "", "action" -> "import.files")
        .withCSRFToken)
      .get

  private def importSource(contest: ContestJury): Option[String] =
    JobJdbc.latestBySubjects(ImageImportHandler.Kind, ImageImportHandler.SubjectType, Seq(contest.getId))
      .get(contest.getId).map(ImageImportHandler.paramsOf(_).source)

  "an images source pasted as a wiki link (#111)" should {

    "import the plain category title" in {
      val category = s"Category:Images from Wiki Loves Earth 2020 in Brazil - Best ${Unique.next()}"
      withCommons(category) { implicit app =>
        val (contest, admin) = fixture()
        status(send(app, contest, admin, s"[[$category]]")) === SEE_OTHER
        importSource(contest) must beSome(category)
      }
    }

    "import the plain title of a link with a colon and a sort key" in {
      val category = Unique.name("Category:Foo bar")
      withCommons(category) { implicit app =>
        val (contest, admin) = fixture()
        status(send(app, contest, admin, s" [[:${category.replace(' ', '_')}|sort key]] ")) === SEE_OTHER
        importSource(contest) must beSome(category)
      }
    }

    "refuse a source that is no title with a form error, not a server error" in {
      withCommons() { implicit app =>
        val (contest, admin) = fixture()
        val answer = send(app, contest, admin, "[[[Category:Foo#bar]]]")
        status(answer) === BAD_REQUEST
        contentAsString(answer) must contain("not a valid Commons page or category title")
        importSource(contest) must beNone
      }
    }

    "save the plain title with the files page's source form of the rounds page" in {
      withCommons() { implicit app =>
        val (contest, admin) = fixture()
        val ok = route(app,
          FakeRequest(POST, s"/admin/setimages?contestId=${contest.getId}")
            .withSession(Secured.UserName -> admin.email)
            .withFormUrlEncodedBody("images" -> "[[Category:Foo]]").withCSRFToken)
          .get
        status(ok) === SEE_OTHER
        contestDao.findById(contest.getId).flatMap(_.images) must beSome("Category:Foo")

        val bad = route(app,
          FakeRequest(POST, s"/admin/setimages?contestId=${contest.getId}")
            .withSession(Secured.UserName -> admin.email)
            .withFormUrlEncodedBody("images" -> "Category:A{B}").withCSRFToken)
          .get
        status(bad) === SEE_OTHER
        flash(bad).get("error").exists(_.contains("not a valid Commons page or category title")) must beTrue
        contestDao.findById(contest.getId).flatMap(_.images) must beSome("Category:Foo")
      }
    }
  }
}
