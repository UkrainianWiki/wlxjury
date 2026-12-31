package controllers
package account.members

import db.scalikejdbc.User
import org.jsoup.Jsoup
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import testkit.ScopedAppDbSpec
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury.ContestJury

/** Root's all-users page's Type, Country, Year and Role menus (the maintainer's decision of
  * 2026-11-19, [[UsersFilter]]) through the app: the page reads the filter from the request (the
  * router's decoding included) and renders its list and menus (each menu's counts of accounts, the
  * chosen item and All kept at 0, the links); the none-match notice; what the database decides (no
  * deleted account, the memberships loaded); no menus on a contest's users page; and the page still
  * root's only. Which accounts each choice keeps, the counts and the URLs: [[UsersFilterUnitSpec]].
  *
  * The page lists every account of the database, beside other examples' accounts: an example's accounts and contest
  * types carry a word of its own ([[UsersFilterPages.Fixture]]), and it reads its own names among those listed, or a
  * page of its own type, whose menus count only its accounts. The default page's counts and the page at production's
  * size: [[UsersFilterAllAccountsSpec]].
  */
class UsersFilterSpec extends ScopedAppDbSpec with UsersFilterPages {

  "root's all-users page [R-03]" should {

    "read the filter from the request's params, and link each item to the page with the others kept" in {
      testDbApp { implicit app =>
        val f = fixture(ownWord())
        val (wle, wlm) = (f.param(f.wle), f.param(f.wlm))
        val doc = page(app, f.root, s"$Page?contestType=$wle&year=2025&role=jury")
        f.short(names(doc)) === Seq("Ann", "Cat", "Dan") // Gus: a juror of WLM, an admin of WLE
        toggle(doc, "users-type-menu") === s"Type: ${f.wle}"
        toggle(doc, "users-country-menu") === "Country: All countries"
        toggle(doc, "users-year-menu") === "Year: 2025"
        toggle(doc, "users-role-menu") === "Role: Juror"
        active(doc, "users-role-menu") === "Juror"
        doc.select("#users-filter-none").size === 0
        // the role menu within the other choices: Organizer, at 0, left out
        items(doc, "users-role-menu") === Seq("All" -> Some(4), "Admin" -> Some(1), "Juror" -> Some(3))
        href(doc, "users-type-menu", "All") === s"$Page?year=2025&role=jury"
        href(doc, "users-type-menu", f.wlm) === s"$Page?contestType=$wlm&year=2025&role=jury"
        href(doc, "users-country-menu", "International") ===
          s"$Page?contestType=$wle&country=international&year=2025&role=jury"
        href(doc, "users-country-menu", "Ukraine, Animals") ===
          s"$Page?contestType=$wle&country=Ukraine%2C+Animals&year=2025&role=jury"
        href(doc, "users-year-menu", "All years") === s"$Page?contestType=$wle&role=jury"
        href(doc, "users-role-menu", "All") === s"$Page?contestType=$wle&year=2025"
        href(doc, "users-role-menu", "Admin") === s"$Page?contestType=$wle&year=2025&role=admin"
        // plain links: no script needed
        doc.select(Menus.map(m => s"#$m a.dropdown-item[onclick]").mkString(", ")).size === 0
        // the router's decoding: a percent-encoded text, the first of a repeated key
        val animals = page(app, f.root, s"$Page?country=ukraine,%C2%A0animals")
        f.own(names(animals)) === Seq("Dan")
        toggle(animals, "users-country-menu") === "Country: Ukraine, Animals"
        active(animals, "users-country-menu") === "Ukraine, Animals" // as the contests spell it
        f.own(listed(app, f, "?role=admin&role=jury")) === Seq("Ann", "Gus")
      }
    }

    "name the countries and sort them in the page's language" in {
      testDbApp { implicit app =>
        val f = fixture(ownWord())
        val wleSe2025 = TestData.insertContest(f.wle, 2025, "Sweden") // Швеція: after Україна in Ukrainian
        val sven = TestData.createAccount(User(f.named("Sven"), Unique.email("sven"), password = Some("hash")))
        TestData.addMembership(sven.getId, wleSe2025.getId, "jury")
        def ukPage(path: String) = Jsoup.parse(contentAsString(route(app,
          FakeRequest(GET, path)
            .withSession(Secured.UserName -> f.root.email).withHeaders("Accept-Language" -> "uk").withCSRFToken)
          .get))
        val uk = ukPage(Page)
        // the example's countries among every contest's, in Ukrainian order (in English: Armenia, Sweden, Ukraine)
        val own = Set("Вірменія", "Україна", "Швеція")
        items(uk, "users-country-menu").map(_._1).filter(own) === Seq("Вірменія", "Україна", "Швеція")
        toggle(ukPage(s"$Page?country=ua"), "users-country-menu") must endWith("Україна")
      }
    }

    "list no deleted account and count none, and match the memberships the database holds" in {
      testDbApp { implicit app =>
        val f = fixture(ownWord())
        def account(name: String, roles: Set[String], memberships: (ContestJury, String)*): User = {
          val u = TestData.createAccount(
            User(f.named(name), Unique.email(name.toLowerCase), roles = roles, password = Some("hash")))
          memberships.foreach { case (c, role) => TestData.addMembership(u.getId, c.getId, role) }
          u
        }
        account("Jo", Set(User.ROOT_ROLE), f.wleAm2025 -> "jury") // a root who is also a juror
        val kim = account("Kim", Set.empty, f.wleIntl2025 -> "jury")
        sql"UPDATE users SET deleted_at = NOW() WHERE id = ${kim.getId}".update.apply()

        // by default every live account: Kim, deleted, isn't listed
        f.own(listed(app, f, "")) === Everyone :+ "Jo"
        // a root by its memberships; Fay's "no role" in WLM Ukraine 2025 never matches
        f.own(listed(app, f, "?role=jury")) === Seq("Ann", "Cat", "Dan", "Gus", "Jo")
        f.short(listed(app, f, s"?contestType=${f.param(f.wlm)}&country=ua&year=2025")) === Seq("Bob", "Gus")
        // a deleted account neither listed nor counted on a filtered page
        val doc = page(app, f.root, s"$Page?contestType=${f.param(f.wle)}&country=international&role=jury")
        f.short(names(doc)) === Seq("Cat")
        items(doc, "users-role-menu") === Seq("All" -> Some(2), "Admin" -> Some(1), "Juror" -> Some(1))
        items(doc, "users-country-menu").find(_._1 == "International") must beSome("International" -> Some(1))
      }
    }

    "keep the chosen item and All in a menu, also at 0, and leave out the other items of 0" in {
      testDbApp { implicit app =>
        val f = fixture(ownWord())
        val doc = page(app, f.root, s"$Page?contestType=${f.param(f.wle)}&country=international&role=organizer")
        names(doc) === Nil
        items(doc, "users-role-menu") ===
          Seq("All" -> Some(2), "Admin" -> Some(1), "Organizer" -> Some(0), "Juror" -> Some(1))
        active(doc, "users-role-menu") === "Organizer"
        toggle(doc, "users-role-menu") === "Role: Organizer"
        items(doc, "users-country-menu") === Seq("All countries" -> Some(0), "International" -> Some(0))
        active(doc, "users-country-menu") === "International"
        items(doc, "users-year-menu") === Seq("All years" -> Some(0))
        // the type menu counts every contest's organizers of International: of the example's types, the chosen one
        // kept at 0, its other one (WLM, at 0) left out
        items(doc, "users-type-menu").headOption.map(_._1) must beSome("All")
        items(doc, "users-type-menu").filter(i => i._1 == f.wle || i._1 == f.wlm) === Seq(f.wle -> Some(0))
      }
    }

    "say when no account matches, with a link to all of them" in {
      testDbApp { implicit app =>
        val f = fixture(ownWord())
        val folklore = s"Wiki Loves Folklore ${f.word}" // a type no contest has
        val none =
          page(app, f.root, s"$Page?contestType=${f.param(folklore)}&country=de&year=2019&role=jury")
        names(none) must beEmpty
        // choices no contest has: each toggle names its own
        toggle(none, "users-type-menu") === s"Type: $folklore"
        toggle(none, "users-country-menu") === "Country: Germany"
        toggle(none, "users-year-menu") === "Year: 2019"
        none.select("#users-filter-none").text must contain("No accounts match these choices.")
        none.select("#users-filter-reset").attr("href") === Page
      }
    }
  }

  "a contest's users page" should {

    "show no menus" in {
      testDbApp { implicit app =>
        val f = fixture(ownWord())
        val admin = TestData.createAccount(User(f.named("Admin"), Unique.email("admin"), password = Some("hash")))
        TestData.addMembership(admin.getId, f.wlmUa2025.getId, "admin")
        for (viewer <- Seq(f.root, admin)) {
          val plain = page(app, viewer, s"/admin/users?contestId=${f.wlmUa2025.getId}")
          val doc = page(app, viewer, s"/admin/users?contestId=${f.wlmUa2025.getId}&role=jury&year=2024&country=am")
          doc.select(Menus.map("#" + _).mkString(", ")).size aka viewer.fullname must_== 0
          // its own members, the filter's params ignored: the same list as without them
          f.short(names(plain)) must containAllOf(Seq("Bob", "Gus"))
          names(doc) aka viewer.fullname must_== names(plain)
        }
        ok
      }
    }
  }

  "the all-users page" should {

    "stay root's only, with the menus' params too" in {
      testDbApp { implicit app =>
        val f = fixture(ownWord())
        def member(name: String, role: String) =
          TestData.createAccount(
            User(name, Unique.email(name.toLowerCase, "example.org"), None, Set(role), contestId = f.wlmUa2025.id))
        val people = Seq(member("Admin", "admin"), member("Org", "organizer"), member("Juror", "jury"))
        for (u <- people;
          path <- Seq(Page, s"$Page?contestType=Wiki+Loves+Earth&country=international&year=2025&role=admin")) {
          val result = get(app, Some(u), path)
          status(result) aka s"${u.fullname} $path" must_== FORBIDDEN
          contentAsString(result) must not contain "users-role-menu"
        }
        val signedOut = get(app, None, s"$Page?role=admin")
        status(signedOut) must_== SEE_OTHER
        redirectLocation(signedOut).getOrElse("") must startWith("/auth")
      }
    }
  }
}
