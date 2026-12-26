package views
package site

import controllers.Secured
import db.scalikejdbc.User
import org.jsoup.Jsoup
import org.jsoup.select.Elements
import play.api.Application
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import testkit.AccountTestSupport
import testkit.{ScopedAppDbSpec, Unique}

/** The navbar's user menu says who is signed in (logged.scala.html): the account's own name,
  * wiki login, sign-in email and role in the current contest (root: root), as text before the
  * menu's items, never another account's.
  */
class AccountMenuViewSpec extends ScopedAppDbSpec with AccountTestSupport {

  /** The signed-in account's own profile page, as a page through the router. */
  private def menu(user: User, contestId: Option[Long])(implicit app: Application) = {
    val request = FakeRequest(GET, s"/users/edit/${user.getId}")
      .withSession(Seq(Secured.UserName -> user.email) ++ contestId.map(Secured.CurrentContestId -> _.toString): _*)
      .withCSRFToken
    val result = route(app, request).get
    status(result) === OK
    val doc = Jsoup.parse(contentAsString(result))
    doc.select("#navbar-account")
  }

  private def named(email: String, contestId: Option[Long], role: String, name: String, wiki: Option[String],
      root: Boolean = false): User = {
    val created = account(email, contestId, role, wikiAccount = wiki, root = root)
    User.updateUser(created.getId, name, None)
    created.copy(fullname = name)
  }

  "the user menu" should {

    "name the signed-in juror and admin, with wiki login, email and contest role, and nobody else" in {
      testDbApp { implicit app =>
        val contest = newContest()
        val (janaWiki, olgaWiki) = (Unique.wikiName("JanaWiki"), Unique.wikiName("OlgaWiki"))
        val juror = named(Unique.email("juror"), contest.id, "jury", "Jana Juror", Some(janaWiki))
        val admin = named(Unique.email("admin"), contest.id, "admin", "Adam Admin", None)
        val other = named(Unique.email("other"), contest.id, "jury", "Olga Other", Some(olgaWiki))

        val ofJuror = menu(juror, contest.id)
        val ofAdmin = menu(admin, contest.id)
        def shows(m: Elements, texts: String*) = texts.filterNot(m.text.contains) must beEmpty
        def hides(m: Elements, texts: String*) = texts.filter(m.text.contains) must beEmpty

        (ofJuror.size === 1) and
          (ofJuror.select(".dropdown-item, a, button").size === 0) and
          shows(ofJuror, "Signed in as", "Jana Juror", janaWiki, juror.email) and
          (ofJuror.select(".navbar-account-role").text === "Role: Juror") and
          (ofJuror.select(".navbar-account-wiki .visually-hidden").text === "Wiki account:") and
          // the role first, then which login
          (ofJuror.select(".navbar-account-role, .navbar-account-wiki, .navbar-account-email").eachAttr("class")
            .toArray.toSeq.map(_.toString.split(' ').filter(_.startsWith("navbar-account-")).mkString) ===
            Seq("navbar-account-role", "navbar-account-wiki", "navbar-account-email")) and
          hides(ofJuror, other.fullname, olgaWiki, other.email, "Admin") and
          shows(ofAdmin, "Adam Admin", admin.email) and
          (ofAdmin.select(".navbar-account-role").text === "Role: Admin") and
          (ofAdmin.select(".navbar-account-wiki").size === 0) and
          hides(ofAdmin, other.fullname, other.email, juror.fullname, juror.email, "Juror")
      }
    }

    "show root as root" in {
      testDbApp { implicit app =>
        newContest()
        val root = named(Unique.email("root"), None, "jury", "Rita Root", None, root = true)
        val ofRoot = menu(root, None)
        (ofRoot.text must contain("Rita Root")) and (ofRoot.text must contain(root.email)) and
          (ofRoot.select(".navbar-account-role").text must contain("Root"))
      }
    }

    "escape what it shows" in {
      testDbApp { implicit app =>
        val contest = newContest()
        val juror = named(Unique.email("x"), contest.id, "jury", "<b>Bold</b>", Some("Wiki<i>"))
        val ofJuror = menu(juror, contest.id)
        (ofJuror.select("b, i:not(.bi)").size === 0) and (ofJuror.text must contain("<b>Bold</b>"))
      }
    }
  }
}
