package controllers
package account.members

import controllers.ContestsFilter._
import db.scalikejdbc.{User, UserContest}
import org.specs2.mutable.Specification
import ua.org.wikimedia.wlx.jury.ContestJury

import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale

/** [[UsersFilter]] and [[UsersFilterBar]] without a database or an app: parsing the params (unknown,
  * invalid and empty values the defaults, all years by default), the URL of a filter and back, the
  * accounts each choice keeps (an active membership in a matching contest with the chosen role in
  * that same contest; every account when all menus are on All), the menus' entries and counts, and
  * each link listing what its count says. The page's wiring, its rendering, what the database
  * decides (deleted accounts, the memberships loaded) and who may see it: [[UsersFilterSpec]].
  */
class UsersFilterUnitSpec extends Specification {
  sequential

  private val WLM = "Wiki Loves Monuments"
  private val WLE = "Wiki Loves Earth"
  private val Page = "/admin/allUsers"

  private def contest(id: Long, name: String, year: Int, country: String) =
    ContestJury(Some(id), name, year, country, None)

  // UsersFilterSpec's contests and accounts, ids in the order created
  private val wlmUa2024 = contest(1, WLM, 2024, "Ukraine")
  private val wlmUa2025 = contest(2, WLM, 2025, "Ukraine")
  private val wleAm2025 = contest(3, WLE, 2025, "Armenia")
  private val wleIntl2025 = contest(4, WLE, 2025, "International")
  private val wleAnimals2025 = contest(5, WLE, 2025, "Ukraine, Animals") // a country text the tool doesn't know
  private val five = Seq(wlmUa2024, wlmUa2025, wleAm2025, wleIntl2025, wleAnimals2025)

  private def account(id: Long, name: String, memberships: (ContestJury, String)*): User =
    User(name, s"${name.toLowerCase}@example.com", id = Some(id),
      userContests = memberships.map { case (c, role) => UserContest(id, c.getId, role) })

  private val root = account(1, "Root").copy(roles = Set(User.ROOT_ROLE), isRoot = true)
  private val ann = account(2, "Ann", wlmUa2024 -> "admin", wleAm2025 -> "jury")
  private val bob = account(3, "Bob", wlmUa2025 -> "organizer")
  private val cat = account(4, "Cat", wleIntl2025 -> "jury")
  private val dan = account(5, "Dan", wleAnimals2025 -> "jury")
  private val eve = account(6, "Eve")
  private val fay = account(7, "Fay", wlmUa2025 -> User.NO_ROLE, wleAm2025 -> User.BOARD_ROLE) // inactive
  private val gus = account(8, "Gus", wleIntl2025 -> "admin", wlmUa2025 -> "jury")
  private val everyone = Seq(root, ann, bob, cat, dan, eve, fay, gus)

  /** The filter of a page's URL: its params decoded, the first of a repeated key as the route's
    * binder takes it (that the page does: [[UsersFilterSpec]]).
    */
  private def parse(url: String): UsersFilter = {
    val query = url.indexOf('?') match {
      case -1 => ""
      case i  => url.substring(i + 1)
    }
    val params = query.split('&').toSeq.filter(_.nonEmpty).map { kv =>
      val (k, v) = kv.indexOf('=') match {
        case -1 => (kv, "")
        case i  => (kv.substring(0, i), kv.substring(i + 1))
      }
      URLDecoder.decode(k, StandardCharsets.UTF_8) -> URLDecoder.decode(v, StandardCharsets.UTF_8)
    }
    def first(key: String) = params.collectFirst { case (`key`, v) => v }
    UsersFilter.of(first(TypeParam), first(YearParam), first(CountryParam), first(UsersFilter.RoleParam))
  }

  private def bar(filter: UsersFilter, users: Seq[User] = everyone, contests: Seq[ContestJury] = five) =
    UsersFilterBar(filter, _.addTo(Page), users, contests)

  private def listed(url: String, users: Seq[User] = everyone): Seq[String] =
    bar(parse(url), users).shown.map(_.fullname)

  private val ua = Country.Code("ua")
  private val am = Country.Code("am")
  private val animals = Country.Other("Ukraine, Animals")

  "UsersFilter.of" should {

    "be all accounts without params: every menu on All, all years" in {
      parse(Page) === UsersFilter.Default
      UsersFilter.of(None, None, None, None) === UsersFilter.Default
      UsersFilter.Default === UsersFilter(ContestsFilter.Default.withYear(Year.All), None)
      UsersFilter.Default.isAll must beTrue
    }

    "read each param, case and spaces aside" in {
      parse(s"$Page?contestType=+Wiki+Loves+Earth+").contests.kind === Some(WLE)
      parse(s"$Page?country=Ukraine").contests.country === ua
      parse(s"$Page?country=+INTERNATIONAL+").contests.country === Country.International
      parse(s"$Page?country=ukraine,%C2%A0animals").contests.country === Country.Other("ukraine, animals")
      parse(s"$Page?year=2024").contests.year === Year.In(2024)
      parse(s"$Page?year=+ALL+").contests.year === Year.All
      UsersFilter.Roles === Seq("admin", "organizer", "jury")
      forall(UsersFilter.Roles)(r => parse(s"$Page?role=$r").role aka r must beSome(r))
      parse(s"$Page?role=+ADMIN+").role === Some("admin")
    }

    "take an unknown, invalid or empty value, or a role that gives no access, for the default, never an error" in {
      val defaults = Seq("contestType=", "contestType=+", "year=last", "year=", "year=20x4", "year=all", "country=",
        "country=+%C2%A0", "role=", "role=root", "role=no", "role=board", "role=auditor", "role=staff",
        "role=juror", "colour=red")
      forall(defaults)(q => parse(s"$Page?$q") aka q must_== UsersFilter.Default)
    }

    "leave out the contests page's order, series and status" in {
      parse(s"$Page?order=newest&series=none&status=all") === UsersFilter.Default
    }

    "be all accounts only with every menu on All" in {
      UsersFilter.Default.withRole(Some("jury")).isAll must beFalse
      UsersFilter.Default.withContests(UsersFilter.AllContests.withKind(Some(WLE))).isAll must beFalse
      UsersFilter.Default.withContests(UsersFilter.AllContests.withCountry(ua)).isAll must beFalse
      UsersFilter.Default.withContests(UsersFilter.AllContests.withYear(Year.In(2025))).isAll must beFalse
      UsersFilter.Default.withContests(UsersFilter.AllContests.withYear(Year.Latest)).isAll must beFalse
    }
  }

  "params and addTo" should {

    "leave out the defaults, all years too, and add the others in a fixed order, URL-encoded" in {
      UsersFilter.Default.params === Nil
      UsersFilter.Default.addTo(Page) === Page
      val all = UsersFilter(
        UsersFilter.AllContests.withKind(Some(WLE)).withCountry(Country.International)
          .withYear(Year.In(2025)),
        Some("jury"))
      all.params === Seq(TypeParam -> WLE, CountryParam -> "international", YearParam -> "2025",
        UsersFilter.RoleParam -> "jury")
      UsersFilter.Default.withContests(UsersFilter.AllContests.withCountry(animals)).addTo(Page) ===
        s"$Page?country=Ukraine%2C+Animals"
      // never the contests page's order
      UsersFilter.Default.withContests(UsersFilter.AllContests.withOrder(Order.Newest)).addTo(Page) === Page
    }

    "open the filter it was made from (parse(url(f)) == f)" in {
      val kinds = Seq(None, Some(WLM), Some("Photo & co = 1?"))
      val countries = Seq(Country.All, Country.International, ua, animals)
      val years = Seq(Year.All, Year.In(2024))
      val roles = None +: UsersFilter.Roles.map(Some(_))
      val filters = for { k <- kinds; c <- countries; y <- years; r <- roles } yield UsersFilter(
        UsersFilter.AllContests.withKind(k).withCountry(c).withYear(y), r)
      filters.size === 96
      forall(filters)(f => parse(f.addTo(Page)) aka f.addTo(Page) must_== f)
    }

    "keep the other menus' choices in each menu's links, the defaults left out" in {
      val b = bar(parse(s"$Page?contestType=Wiki+Loves+Earth&year=2025&role=jury"))
      val menus = b.contestsBar
      menus.url(menus.filter.withKind(None)) === s"$Page?year=2025&role=jury"
      menus.url(menus.filter.withKind(Some(WLM))) === s"$Page?contestType=Wiki+Loves+Monuments&year=2025&role=jury"
      menus.url(menus.filter.withCountry(Country.International)) ===
        s"$Page?contestType=Wiki+Loves+Earth&country=international&year=2025&role=jury"
      menus.url(menus.filter.withCountry(animals)) ===
        s"$Page?contestType=Wiki+Loves+Earth&country=Ukraine%2C+Animals&year=2025&role=jury"
      menus.url(menus.filter.withYear(menus.yearChoice(None))) === s"$Page?contestType=Wiki+Loves+Earth&role=jury"
      menus.url(menus.filter.withYear(menus.yearChoice(Some(2024)))) ===
        s"$Page?contestType=Wiki+Loves+Earth&year=2024&role=jury"
      b.url(b.filter.withRole(None)) === s"$Page?contestType=Wiki+Loves+Earth&year=2025"
      b.url(b.filter.withRole(Some("admin"))) === s"$Page?contestType=Wiki+Loves+Earth&year=2025&role=admin"
      // from the default page: the defaults stay implicit
      val plain = bar(UsersFilter.Default)
      plain.contestsBar.url(plain.contestsBar.filter.withYear(plain.contestsBar.yearChoice(None))) === Page
      plain.url(plain.filter.withRole(None)) === Page
      plain.url(plain.filter.withRole(Some("organizer"))) === s"$Page?role=organizer"
      plain.url(UsersFilter.Default) === Page
      b.url(UsersFilter.Default) === Page // the none-match notice's reset
    }
  }

  "UsersFilterBar's list" should {

    "be every account by default, those without a membership or with inactive ones too, in the order given" in {
      bar(UsersFilter.Default).shown === everyone
      bar(UsersFilter.Default, everyone.reverse).shown === everyone.reverse
      bar(UsersFilter.Default, Nil).shown must beEmpty
      // an unknown year or role, or all years, is the default
      listed(s"$Page?year=last&role=root") === everyone.map(_.fullname)
      listed(s"$Page?year=all") === everyone.map(_.fullname)
    }

    "filter by each menu alone" in {
      listed(s"$Page?contestType=Wiki+Loves+Earth") === Seq("Ann", "Cat", "Dan", "Gus")
      listed(s"$Page?contestType=Wiki+Loves+Monuments") === Seq("Ann", "Bob", "Gus")
      listed(s"$Page?country=ua") === Seq("Ann", "Bob", "Gus")
      listed(s"$Page?country=Armenia") === Seq("Ann")
      listed(s"$Page?year=2024") === Seq("Ann")
      listed(s"$Page?year=2025") === Seq("Ann", "Bob", "Cat", "Dan", "Gus")
      listed(s"$Page?role=admin") === Seq("Ann", "Gus")
      listed(s"$Page?role=organizer") === Seq("Bob")
      listed(s"$Page?role=jury") === Seq("Ann", "Cat", "Dan", "Gus")
    }

    "filter by the menus together, the role in the same contest as the other choices" in {
      // Ann is an admin in 2024 and a juror in 2025: not an admin of a 2025 contest
      listed(s"$Page?year=2025&role=admin") === Seq("Gus")
      listed(s"$Page?year=2024&role=admin") === Seq("Ann")
      listed(s"$Page?year=2025&role=jury") === Seq("Ann", "Cat", "Dan", "Gus")
      listed(s"$Page?contestType=Wiki+Loves+Monuments&role=jury") === Seq("Gus")
      listed(s"$Page?contestType=Wiki+Loves+Monuments&role=admin") === Seq("Ann")
      listed(s"$Page?contestType=Wiki+Loves+Earth&country=am&role=admin") must beEmpty
      listed(s"$Page?contestType=Wiki+Loves+Monuments&country=ua&year=2025") === Seq("Bob", "Gus")
      listed(s"$Page?contestType=Wiki+Loves+Monuments&country=ua&year=2025&role=organizer") === Seq("Bob")
      listed(s"$Page?country=international&role=jury") === Seq("Cat")
      listed(s"$Page?contestType=Wiki+Loves+Folklore&role=jury") must beEmpty
    }

    "match no inactive membership: no role, board, audit committee, staff, or a role that isn't one" in {
      val hal = account(9, "Hal", wlmUa2025 -> User.AUDITOR_ROLE)
      val ida = account(10, "Ida", wleIntl2025 -> User.STAFF_ROLE)
      val odd = account(11, "Odd", wleIntl2025 -> "jury,root", wleAm2025 -> "Jury")
      val users = everyone ++ Seq(hal, ida, odd)
      listed(Page, users) === users.map(_.fullname) // every account by default
      listed(s"$Page?contestType=Wiki+Loves+Monuments&country=ua&year=2025", users) === Seq("Bob", "Gus")
      listed(s"$Page?country=international", users) === Seq("Cat", "Gus")
      listed(s"$Page?country=Armenia", users) === Seq("Ann")
      val roles = bar(UsersFilter.Default, users)
      (None +: UsersFilter.Roles.map(Some(_))).map(roles.countRole) === Seq(11, 2, 1, 4)
    }

    "list a root by its memberships only, and ignore a membership of a contest not listed" in {
      val jo = account(9, "Jo", wleAm2025 -> "jury").copy(roles = Set(User.ROOT_ROLE), isRoot = true)
      val gone = account(10, "Kim", contest(99, WLE, 2025, "Ukraine") -> "jury")
      val users = everyone ++ Seq(jo, gone)
      listed(s"$Page?role=jury", users) === Seq("Ann", "Cat", "Dan", "Gus", "Jo")
      listed(s"$Page?country=Armenia", users) === Seq("Ann", "Jo")
      listed(s"$Page?role=admin", users) === Seq("Ann", "Gus")
      listed(Page, users) === users.map(_.fullname)
    }

    "list International and a country text the tool doesn't know as their own entries" in {
      listed(s"$Page?country=international") === Seq("Cat", "Gus")
      listed(s"$Page?country=+INTERNATIONAL+") === Seq("Cat", "Gus")
      listed(s"$Page?country=Ukraine%2C+Animals") === Seq("Dan")
      listed(s"$Page?country=ukraine,%C2%A0animals") === Seq("Dan")
      // Ukraine, by its code or a name, isn't "Ukraine, Animals"
      listed(s"$Page?country=Ukraine") === Seq("Ann", "Bob", "Gus")
      val chosen = bar(parse(s"$Page?country=ukraine,%C2%A0animals"))
      chosen.contestsBar.country === animals // as the contests spell it
      chosen.contestsBar.name(chosen.contestsBar.country) === "Ukraine, Animals"
    }
  }

  "UsersFilterBar's menus" should {

    "list all the contests' types, countries and years, and count each choice's accounts within the others" in {
      val b = bar(UsersFilter.Default)
      b.contestsBar.kinds === Seq(WLE, WLM)
      b.contestsBar.hasInternational must beTrue
      b.contestsBar.countries === Seq(am, ua, animals)
      b.contestsBar.years === Seq(2025, 2024)
      b.contestsBar.year must beNone
      Seq(None, Some(WLE), Some(WLM)).map(b.countKind) === Seq(8, 4, 3)
      Seq(Country.All, Country.International, am, ua, animals).map(b.countCountry) === Seq(8, 2, 1, 3, 1)
      Seq(None, Some(2025), Some(2024)).map(b.countYear) === Seq(8, 5, 1)
      (None +: UsersFilter.Roles.map(Some(_))).map(b.countRole) === Seq(8, 2, 1, 4)

      val chosen = bar(parse(s"$Page?year=2025&role=admin"))
      chosen.contestsBar.year === Some(2025)
      Seq(None, Some(WLE), Some(WLM)).map(chosen.countKind) === Seq(1, 1, 0)
      Seq(None, Some(2025), Some(2024)).map(chosen.countYear) === Seq(2, 1, 1)
      (None +: UsersFilter.Roles.map(Some(_))).map(chosen.countRole) === Seq(5, 1, 1, 4)
      Seq(Country.All, Country.International, am, ua, animals).map(chosen.countCountry) === Seq(1, 1, 0, 0, 0)
    }

    "count a chosen item of 0 and the others within it" in {
      val b = bar(parse(s"$Page?country=international&role=organizer"))
      b.shown must beEmpty
      (None +: UsersFilter.Roles.map(Some(_))).map(b.countRole) === Seq(2, 1, 0, 1)
      Seq(Country.All, Country.International, am, ua, animals).map(b.countCountry) === Seq(1, 0, 0, 1, 0)
      Seq(None, Some(WLE), Some(WLM)).map(b.countKind) === Seq(0, 0, 0)
      Seq(None, Some(2025), Some(2024)).map(b.countYear) === Seq(0, 0, 0)
    }

    "link each choice to a list of as many accounts as its count" in {
      val pages = Seq(UsersFilter.Default, parse(s"$Page?year=2025&role=admin"),
        parse(s"$Page?country=international&role=organizer"))
      forall(pages) { f =>
        val b = bar(f)
        val menus = b.contestsBar
        val choices: Seq[(String, Int)] =
          (None +: menus.kinds.map(Some(_))).map(k => menus.url(menus.filter.withKind(k)) -> b.countKind(k)) ++
            (Country.All +: Country.International +: menus.countries)
              .map(c => menus.url(menus.filter.withCountry(c)) -> b.countCountry(c)) ++
            (None +: menus.years.map(Some(_)))
              .map(y => menus.url(menus.filter.withYear(menus.yearChoice(y))) -> b.countYear(y)) ++
            (None +: UsersFilter.Roles.map(Some(_))).map(r => b.url(f.withRole(r)) -> b.countRole(r))
        choices.size === 15
        forall(choices) { case (url, count) => bar(parse(url)).shown.size aka url must_== count }
      }
    }
  }
}
