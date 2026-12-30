package controllers
package contest

import db.scalikejdbc.ContestJuryJdbc
import db.scalikejdbc.PoolTxRunner
import db.scalikejdbc.User
import org.intracer.wmua.{ContestJury, ThumbSizes}
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.Application
import play.api.inject.bind
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc.GlobalSettings
import services.ContestService
import testkit.CleanTablesEachExample
import testkit.TestData
import testkit.Unique
import testkit.{AppDbSpec, SerialGroup}

import scala.collection.mutable
import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** The contests page's Type, Country, Year and Order menus (the maintainer's request of
  * 2026-11-19, [[ContestsFilter]]) through the app: the page reads the filter from the request
  * (the router's decoding included) and renders its list and menus (counts, the chosen item and All
  * kept at 0, the links, the navbar's groups), in the request's language; the none-match notice;
  * Add and Import back to the list, its choices carried, and Add's error page (escaped); the
  * page's statements not growing with the contests; and the page still root's only. What the
  * filter keeps, in which order, its counts and URLs: [[ContestsFilterUnitSpec]].
  */
class ContestsFilterSpec extends AppDbSpec with SerialGroup with CleanTablesEachExample {
  override protected def serialReason: String =
    "builds and stops a Play app of its own"

  override protected def cleanTablesReason: String =
    "root's contests page lists every contest of the database, its menus every year and country, and an empty list when there are none"

  private val WLM = "Wiki Loves Monuments"
  private val WLE = "Wiki Loves Earth"

  private case class Fixture(
      wlmUa2023: ContestJury,
      wlmUa2024: ContestJury,
      wlmUa2025: ContestJury,
      wleUa2025: ContestJury,
      wleAm2025: ContestJury,
      wleIntl2025: ContestJury,
      root: User
  )

  /** Contests of 2023-2025 (none of the calendar year, 2026), added out of year order: WLM
    * Ukraine 2025 before 2024. WLE "International": of no one country.
    */
  private def fixture(): Fixture = {
    val wlmUa2023 = TestData.insertContest(WLM, 2023, "Ukraine")
    val wlmUa2025 = TestData.insertContest(WLM, 2025, "Ukraine")
    val wlmUa2024 = TestData.insertContest(WLM, 2024, "Ukraine")
    val wleUa2025 = TestData.insertContest(WLE, 2025, "Ukraine")
    val wleAm2025 = TestData.insertContest(WLE, 2025, "Armenia")
    val wleIntl2025 = TestData.insertContest(WLE, 2025, "International")
    val root =
      TestData.createAccount(User("Root", Unique.email("root"), roles = Set(User.ROOT_ROLE), password = Some("hash")))
    Fixture(wlmUa2023, wlmUa2024, wlmUa2025, wleUa2025, wleAm2025, wleIntl2025, root)
  }

  private def get(app: Application, viewer: Option[User], path: String): Future[Result] = {
    val base = FakeRequest(GET, path)
    route(app, viewer.fold(base)(u => base.withSession(Secured.UserName -> u.email)).withCSRFToken).get
  }

  private def page(app: Application, viewer: User, path: String): Document = {
    val result = get(app, Some(viewer), path)
    status(result) aka path must_== OK
    Jsoup.parse(contentAsString(result))
  }

  /** The list's contests, as "name year country", in order. */
  private def rows(doc: Document): Seq[String] =
    doc.select("table.wlx-contests-table tr.contest-row").asScala.toSeq
      .map(_.select("> td").asScala.take(3).map(_.text.trim).mkString(" "))

  private def row(c: ContestJury) = s"${c.name} ${c.country} ${c.year}"

  private def toggle(doc: Document, menu: String): String = doc.select(s"#$menu > button").text.trim

  /** A menu's items: text (without its count) -> count, in order. */
  private def items(doc: Document, menu: String): Seq[(String, Option[Int])] =
    doc.select(s"#$menu .dropdown-item").asScala.toSeq.map { a =>
      val count = Option(a.selectFirst(".wlx-menu-count")).map(_.text.trim.replaceAll("\\D", "").toInt)
      val text = Option(a.selectFirst("span:not(.wlx-menu-count)")).fold(a.text)(_.text).trim
      text -> count
    }

  private def href(doc: Document, menu: String, item: String): String =
    doc.select(s"#$menu .dropdown-item").asScala.find { a =>
      Option(a.selectFirst("span:not(.wlx-menu-count)")).fold(a.text)(_.text).trim == item
    }.map(_.attr("href")).getOrElse(sys.error(s"no $item in $menu"))

  private def active(doc: Document, menu: String): String =
    Option(doc.selectFirst(s"#$menu .dropdown-item.active[aria-current=page]"))
      .map(a => Option(a.selectFirst("span:not(.wlx-menu-count)")).fold(a.text)(_.text).trim).getOrElse("")

  "the contests page's menus" should {

    "render the default page's menus and list: the latest year of the contests, oldest first" in {
      testDbApp { implicit app =>
        val f = fixture()
        val doc = page(app, f.root, "/contests")
        toggle(doc, "contests-year-menu") === "Year: 2025"
        active(doc, "contests-year-menu") === "2025"
        toggle(doc, "contests-type-menu") === "Type: All"
        toggle(doc, "contests-country-menu") === "Country: All countries"
        toggle(doc, "contests-order-menu") === "Order: Oldest first"
        rows(doc) === Seq(f.wlmUa2025, f.wleUa2025, f.wleAm2025, f.wleIntl2025).map(row)
        // each item with its count; International first, then the countries; the order menu without counts
        items(doc, "contests-type-menu") === Seq("All" -> Some(4), WLE -> Some(3), WLM -> Some(1))
        items(doc, "contests-country-menu") ===
          Seq("All countries" -> Some(4), "International" -> Some(1), "Armenia" -> Some(1), "Ukraine" -> Some(2))
        items(doc, "contests-year-menu") ===
          Seq("All years" -> Some(6), "2025" -> Some(4), "2024" -> Some(1), "2023" -> Some(1))
        items(doc, "contests-order-menu") === Seq("Oldest first" -> None, "Newest first" -> None, "By country" -> None)
        // in the navbar's filter and order groups
        doc.select("ul.wlx-nav-filters #contests-type-menu, ul.wlx-nav-filters #contests-country-menu, " +
          "ul.wlx-nav-filters #contests-year-menu")
          .size === 3
        doc.select("ul.wlx-nav-order #contests-order-menu").size === 1
        // the country menu scrolls inside it, as the galleries' region menu
        doc.select("#contests-country-menu ul.dropdown-menu.region-menu-list").size === 1
      }
    }

    "read the filter from the request's params, and link each item to the page with the others kept" in {
      testDbApp { implicit app =>
        val f = fixture()
        val doc = page(app, f.root, "/contests?contestType=Wiki+Loves+Monuments&country=Ukraine&year=all&order=newest")
        rows(doc) === Seq(f.wlmUa2025, f.wlmUa2024, f.wlmUa2023).map(row)
        toggle(doc, "contests-order-menu") === "Order: Newest first"
        toggle(doc, "contests-year-menu") === "Year: All years"
        href(doc, "contests-year-menu", "2024") ===
          "/contests?contestType=Wiki+Loves+Monuments&country=ua&year=2024&order=newest"
        href(doc, "contests-type-menu", "All") === "/contests?country=ua&year=all&order=newest"
        href(doc, "contests-country-menu", "All countries") ===
          "/contests?contestType=Wiki+Loves+Monuments&year=all&order=newest"
        href(doc, "contests-order-menu",
          "Oldest first") === "/contests?contestType=Wiki+Loves+Monuments&country=ua&year=all"
        // each link opens what its count says
        val plain = page(app, f.root, "/contests")
        href(plain, "contests-type-menu", WLE) === "/contests?contestType=Wiki+Loves+Earth"
        href(plain, "contests-year-menu", "All years") === "/contests?year=all"
        rows(page(app, f.root, href(plain, "contests-type-menu", WLE))).size === 3
        // the router's decoding: an old link's %20, a percent-encoded name, the first of a repeated key
        rows(page(app, f.root, "/contests?contestType=Wiki%20Loves%20Monuments&year=2024")) === Seq(row(f.wlmUa2024))
        rows(page(app, f.root, "/contests?country=%D0%A3%D0%BA%D1%80%D0%B0%D1%97%D0%BD%D0%B0")) ===
          Seq(f.wlmUa2025, f.wleUa2025).map(row)
        rows(page(app, f.root, "/contests?year=2024&year=2023")) === Seq(row(f.wlmUa2024))
        val intl = page(app, f.root, "/contests?country=international")
        toggle(intl, "contests-country-menu") === "Country: International"
        active(intl, "contests-country-menu") === "International"
        // a text chosen in another case: the toggle and the active item as the contests spell it
        TestData.insertContest(WLM, 2025, "Ukriane")
        val odd = page(app, f.root, "/contests?country=ukriane")
        toggle(odd, "contests-country-menu") === "Country: Ukriane"
        active(odd, "contests-country-menu") === "Ukriane"
      }
    }

    "keep the chosen item and All in a menu, also at 0, and leave out the other items of 0" in {
      testDbApp { implicit app =>
        val f = fixture()
        val doc = page(app, f.root, "/contests?contestType=Wiki+Loves+Monuments&country=Armenia&year=all")
        rows(doc) === Nil
        items(doc, "contests-country-menu") === Seq("All countries" -> Some(3), "Armenia" -> Some(0),
          "Ukraine" -> Some(3))
        active(doc, "contests-country-menu") === "Armenia"
        toggle(doc, "contests-country-menu") === "Country: Armenia"
        items(doc, "contests-type-menu") === Seq("All" -> Some(1), WLE -> Some(1), WLM -> Some(0))
        active(doc, "contests-type-menu") === WLM
        items(doc, "contests-year-menu") === Seq("All years" -> Some(0))
        active(doc, "contests-year-menu") === "All years"
        // the order menu has no counts: all its items
        items(doc, "contests-order-menu").size === 3
      }
    }

    "name the countries and order by country in the page's language" in {
      testDbApp { implicit app =>
        val f = fixture()
        val wleSe2025 = TestData.insertContest(WLE, 2025, "Sweden") // Швеція: after Україна in Ukrainian
        val wleIe2025 = TestData.insertContest(WLE, 2025, "Ireland") // Ірландія: І after У by code point
        def ukPage(path: String) = Jsoup.parse(contentAsString(route(app,
          FakeRequest(GET, path)
            .withSession(Secured.UserName -> f.root.email).withHeaders("Accept-Language" -> "uk").withCSRFToken)
          .get))
        val uk = ukPage("/contests?order=country")
        toggle(uk, "contests-order-menu") === "Порядок: За країною"
        items(uk, "contests-country-menu").map(_._1).drop(2) === Seq("Вірменія", "Ірландія", "Україна", "Швеція")
        rows(uk) === Seq(f.wleAm2025, wleIe2025, f.wlmUa2025, f.wleUa2025, wleSe2025, f.wleIntl2025).map(row)
        toggle(ukPage("/contests?country=ua"), "contests-country-menu") must endWith("Україна")
      }
    }

    "take an unknown year or order for the default, and say when nothing matches" in {
      testDbApp { implicit app =>
        val f = fixture()
        val odd = page(app, f.root, "/contests?year=last&order=sideways")
        toggle(odd, "contests-year-menu") === "Year: 2025"
        toggle(odd, "contests-order-menu") === "Order: Oldest first"
        rows(odd).size === 4
        odd.select("#contests-filter-none").size === 0

        val none = page(app, f.root, "/contests?contestType=Wiki+Loves+Folklore&order=newest")
        rows(none) must beEmpty
        toggle(none, "contests-type-menu") === "Type: Wiki Loves Folklore"
        none.select("#contests-filter-none").text must contain("No contests match these choices.")
        none.select("#contests-filter-reset").attr("href") === "/contests?year=all&order=newest"
      }
    }

    "list nothing and no menu items but All for no contests" in {
      testDbApp { implicit app =>
        val root =
          TestData.createAccount(User("Root", Unique.email("root"), roles = Set(User.ROOT_ROLE), password = Some("hash")))
        val doc = page(app, root, "/contests")
        rows(doc) must beEmpty
        doc.select("#contests-filter-none").size === 0
        items(doc, "contests-year-menu") === Seq("All years" -> Some(0))
      }
    }

    "carry the list's type, country and order through Add to the new contest's year" in {
      testDbApp { implicit app =>
        val f = fixture()
        val shown = page(app, f.root, "/contests?contestType=Wiki+Loves+Earth&country=Ukraine&year=all&order=newest")
        shown.select("input[type=hidden][name^=list.]").asScala.map(i => i.attr("name") -> i.attr("value")).toSet ===
          Set("list.contestType" -> WLE, "list.country" -> "ua", "list.order" -> "newest")
        val same = route(app,
          FakeRequest(POST, "/contests/save")
            .withSession(Secured.UserName -> f.root.email)
            .withFormUrlEncodedBody("name" -> WLE, "country" -> "UA", "year" -> "2019", "useGreeting" -> "true",
              "list.contestType" -> WLE, "list.country" -> "ua", "list.order" -> "newest")
            .withCSRFToken)
          .get
        status(same) === SEE_OTHER
        redirectLocation(same) must beSome("/contests?contestType=Wiki+Loves+Earth&country=ua&year=2019&order=newest")
        rows(page(app, f.root, redirectLocation(same).get)) === Seq(s"$WLE UA 2019")
        // added at Wikimedia's own thumbnail widths (the own-gallery plan's Q10, services.ContestService)
        val added = ContestJuryJdbc.findAll().filter(c => c.name == WLE && c.country == "UA" && c.year == 2019)
        added.map(c => ContestJuryJdbc.storedThumbSizes(c.getId)) === Seq(ThumbSizes.Standard)
      }
    }

    "keep the menus and the carried list on Add's error page" in {
      testDbApp { implicit app =>
        val f = fixture()
        val result = route(app,
          FakeRequest(POST, "/contests/save")
            .withSession(Secured.UserName -> f.root.email)
            .withFormUrlEncodedBody("name" -> "", "country" -> "Armenia", "year" -> "2019", "useGreeting" -> "true",
              "list.contestType" -> WLE, "list.order" -> "newest")
            .withCSRFToken)
          .get
        status(result) === BAD_REQUEST
        val doc = Jsoup.parse(contentAsString(result))
        toggle(doc, "contests-type-menu") === s"Type: $WLE"
        toggle(doc, "contests-order-menu") === "Order: Newest first"
        toggle(doc, "contests-year-menu") === "Year: 2025"
        rows(doc) === Seq(f.wleIntl2025, f.wleAm2025, f.wleUa2025).map(row)
        // the carried list rendered again in the add form
        doc.select("input[type=hidden][name^=list.]").asScala.map(i => i.attr("name") -> i.attr("value")).toSet ===
          Set("list.contestType" -> WLE, "list.order" -> "newest")
      }
    }

    "echo a carried country escaped on Add's error page" in {
      testDbApp { implicit app =>
        val f = fixture()
        val evil = "\"><script>alert(1)</script>"
        val result = route(app,
          FakeRequest(POST, "/contests/save")
            .withSession(Secured.UserName -> f.root.email)
            .withFormUrlEncodedBody("name" -> "", "country" -> "Armenia", "year" -> "2019", "useGreeting" -> "true",
              "list.country" -> evil)
            .withCSRFToken)
          .get
        status(result) === BAD_REQUEST
        val html = contentAsString(result)
        html must not contain evil
        html must not contain "<script>alert(1)"
        val doc = Jsoup.parse(html)
        doc.select("input[type=hidden][name=list.country]").attr("value") === evil
        doc.select("script").asScala.exists(_.data.contains("alert(1)")) must beFalse
        rows(doc) must beEmpty
      }
    }

    "open the imported contests' year after Import" in {
      val stub = new ContestService(null, tx = PoolTxRunner) {
        override def importContests(formContest: String, actorId: Option[Long]): Iterable[ContestJury] =
          Seq(TestData.insertContest(WLE, 2016, "Armenia"), TestData.insertContest(WLE, 2016, "Ukraine"))
      }
      testDbAppWith(bind[ContestService].toInstance(stub)) { implicit app =>
        val f = fixture()
        val result = route(app,
          FakeRequest(POST, "/contests/import")
            .withSession(Secured.UserName -> f.root.email)
            .withFormUrlEncodedBody("source" -> "Category:Images from Wiki Loves Earth 2016")
            .withCSRFToken)
          .get
        status(result) === SEE_OTHER
        redirectLocation(result) must beSome("/contests?year=2016")
      }
    }

    "run as many statements for many contests as for a few, in a bounded time" in {
      testDbApp { implicit app =>
        val f = fixture()
        def statements(path: String): (Seq[String], Long) = {
          val seen = mutable.Buffer.empty[String]
          val previous = GlobalSettings.queryCompletionListener
          GlobalSettings.queryCompletionListener =
            (sql, params, ms) => { seen.synchronized(seen += sql); previous(sql, params, ms) }
          try {
            val start = System.nanoTime()
            val result = get(app, Some(f.root), path)
            status(result) === OK
            contentAsString(result)
            (seen.synchronized(seen.toList), (System.nanoTime() - start) / 1000000)
          } finally GlobalSettings.queryCompletionListener = previous
        }
        statements("/contests") // warm-up: templates, campaign configs
        val (few, _) = statements("/contests")
        val countries = Seq("Ukraine", "Armenia", "Germany", "France", "Poland", "Spain", "Italy", "Sweden",
          "Estonia", "Ghana", "Nepal", "India", "Brazil", "Mexico", "International")
        val more = for {
          year <- 2012 to 2025
          name <- Seq(WLM, WLE, "Wiki Loves Folklore")
          country <- countries
        } yield ContestJury(None, name, year, country, None)
        TestData.insertContests(more)
        statements("/contests?year=all") // warm-up of the new campaigns
        val (many, millis) = statements("/contests?year=all")
        val (manyDefault, defaultMillis) = statements("/contests")
        println(
          s"[ContestsFilterSpec] ${more.size + 6} contests: year=all ${millis} ms, default ${defaultMillis} ms; " +
            s"${many.size} statements (${few.size} for 6)")
        many.size === few.size
        manyDefault.size === few.size
        millis must be_<(5000L)
      }
    }
  }

  "the contests page" should {

    "stay root's only, with the menus' params too" in {
      testDbApp { implicit app =>
        val f = fixture()
        def member(name: String, role: String) =
          TestData.createAccount(
            User(name, Unique.email(name.toLowerCase), None, Set(role), contestId = f.wlmUa2025.id))
        val people = Seq(member("Admin", "admin"), member("Org", "organizer"), member("Juror", "jury"))
        for (u <- people; path <- Seq("/contests", "/contests?year=all&country=international&order=newest")) {
          val result = get(app, Some(u), path)
          status(result) aka s"${u.fullname} $path" must_== FORBIDDEN
          contentAsString(result) must not contain "contests-type-menu"
        }
        val signedOut = get(app, None, "/contests?year=all")
        status(signedOut) must_== SEE_OTHER
        redirectLocation(signedOut).getOrElse("") must startWith("/auth")
      }
    }
  }
}
