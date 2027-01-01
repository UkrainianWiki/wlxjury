package controllers
package contest

import controllers.ContestsFilter._
import org.specs2.mutable.Specification
import ua.org.wikimedia.wlx.jury.ContestJury

import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.time.{Year => JYear}
import java.util.Locale

/** [[ContestsFilter]] and [[ContestsFilterBar]] without a database or an app: parsing the params
  * (unknown, invalid and empty values the defaults), the URL of a filter and back, a country's
  * place (a known campaign, International, a known country by code or name in any of the app's
  * languages, another text as it is), the contests the menus keep and in which order, the menus'
  * entries and counts, and the list after Add and Import. The page's wiring, its rendering and
  * who may see it: [[ContestsFilterSpec]].
  */
class ContestsFilterUnitSpec extends Specification {
  sequential

  private val WLM = "Wiki Loves Monuments"
  private val WLE = "Wiki Loves Earth"
  private val Page = "/contests"
  private val Uk = Locale.forLanguageTag("uk")

  private def contest(id: Long, name: String, year: Int, country: String, campaign: Option[String] = None,
      series: Option[Long] = None, retired: Boolean = false) =
    ContestJury(Some(id), name, year, country, None, campaign = campaign, seriesId = series, retired = retired)

  // ContestsFilterSpec's contests of 2023-2025, ids in the order added: WLM Ukraine 2025 before 2024
  private val wlmUa2023 = contest(1, WLM, 2023, "Ukraine")
  private val wlmUa2025 = contest(2, WLM, 2025, "Ukraine")
  private val wlmUa2024 = contest(3, WLM, 2024, "Ukraine")
  private val wleUa2025 = contest(4, WLE, 2025, "Ukraine")
  private val wleAm2025 = contest(5, WLE, 2025, "Armenia")
  private val wleIntl2025 = contest(6, WLE, 2025, "International")
  private val six = Seq(wlmUa2023, wlmUa2025, wlmUa2024, wleUa2025, wleAm2025, wleIntl2025)

  /** The filter of a page's URL: its params decoded, the first of a repeated key as the route's
    * binder takes it (that the page does: [[ContestsFilterSpec]]).
    */
  private def parse(url: String): ContestsFilter = {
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
    ContestsFilter.of(first(TypeParam), first(YearParam), first(CountryParam), first(OrderParam), first(SeriesParam),
      first(StatusParam))
  }

  private def bar(filter: ContestsFilter, contests: Seq[ContestJury] = six, locale: Locale = Locale.ENGLISH) =
    ContestsFilterBar(filter, _.addTo(Page), contests, locale)

  private def shown(url: String, contests: Seq[ContestJury] = six, locale: Locale = Locale.ENGLISH) =
    bar(parse(url), contests, locale).shown

  private val ua = Country.Code("ua")
  private val am = Country.Code("am")

  "ContestsFilter.of" should {

    "be the default without params" in {
      parse(Page) === Default
      ContestsFilter.of(None, None, None, None) === Default
      Default === ContestsFilter(None, Country.All, Year.Latest, Order.Oldest, SeriesChoice.All, Status.Live)
    }

    "read each param, case and spaces aside" in {
      parse("/contests?contestType=+Wiki+Loves+Earth+").kind === Some(WLE)
      parse("/contests?year=2024").year === Year.In(2024)
      parse("/contests?year=+ALL+").year === Year.All
      parse("/contests?order=NEWEST").order === Order.Newest
      parse("/contests?order=country").order === Order.ByCountry
      parse("/contests?order=oldest").order === Order.Oldest
      parse("/contests?series=None").series === SeriesChoice.NoSeries
      parse("/contests?series=7").series === SeriesChoice.In(7)
      parse("/contests?status=Retired").status === Status.Retired
      parse("/contests?status=all").status === Status.Any
      parse("/contests?status=live").status === Status.Live
    }

    "take an unknown, invalid or empty value for the default, never an error" in {
      val defaults = Seq(
        "contestType=" -> Default,
        "contestType=+" -> Default,
        "year=last" -> Default,
        "year=" -> Default,
        "year=20x4" -> Default,
        "order=sideways" -> Default,
        "order=" -> Default,
        "country=" -> Default,
        "country=+%C2%A0" -> Default,
        "series=x" -> Default,
        "series=" -> Default,
        "status=gone" -> Default,
        "status=" -> Default,
        "colour=red" -> Default
      )
      forall(defaults) { case (query, expected) => parse(s"/contests?$query") aka query must_== expected }
    }

    "open the old type-and-year links as before" in {
      parse("/contests?contestType=Wiki%20Loves%20Monuments&year=2024") ===
        Default.withKind(Some(WLM)).withYear(Year.In(2024))
      shown("/contests?contestType=Wiki%20Loves%20Monuments&year=2024") === Seq(wlmUa2024)
      shown("/contests?year=2023") === Seq(wlmUa2023)
    }
  }

  "a country param or text" should {

    "be International in any case and spacing, a known country by its code, else its text" in {
      val cases = Seq(
        "international" -> Country.International,
        " INTERNATIONAL " -> Country.International,
        "Ukraine" -> ua,
        "ukraine" -> ua,
        "UA" -> ua,
        "ua" -> ua,
        "Україна" -> ua, // a name in one of the app's languages
        "Украина" -> ua,
        "Armenia" -> am,
        "Ukriane" -> Country.Other("Ukriane"), // a text the tool doesn't know
        "Ukraine, Animals" -> Country.Other("Ukraine, Animals"),
        " ukraine,\u00A0 animals " -> Country.Other("ukraine, animals"), // white space runs as one space
        "" -> Country.All,
        " \u00A0" -> Country.All
      )
      forall(cases) { case (text, place) => Country.parse(text) aka text must_== place }
    }

    "match another text case aside" in {
      Country.matches(Country.Other("Ukraine, Animals"), Country.Other("ukraine, animals")) must beTrue
      Country.matches(Country.Other("Ukriane"), Country.Other("Ukraine")) must beFalse
      Country.matches(ua, ua) must beTrue
      Country.matches(ua, am) must beFalse
      Country.matches(Country.All, Country.International) must beTrue
      Country.matches(Country.International, ua) must beFalse
    }
  }

  "placeOf" should {

    "place a known campaign by its country, International for an empty or International text, else by the text" in {
      val cases = Seq(
        contest(1, "Custom", 2025, "Whatever", campaign = Some("wle-UA")) -> ua, // the campaign's country wins
        wleUa2025 -> ua,
        contest(1, WLE, 2025, "UA") -> ua,
        contest(1, WLM, 2025, "Україна") -> ua,
        contest(1, WLM, 2025, "Украина") -> ua,
        wleAm2025 -> am,
        wleIntl2025 -> Country.International,
        contest(1, "Photo contest", 2025, "") -> Country.International,
        contest(1, "Photo contest", 2025, "INTERNATIONAL") -> Country.International,
        contest(1, "Photo contest", 2025, " international ") -> Country.International,
        contest(1, WLM, 2025, "Ukriane") -> Country.Other("Ukriane"),
        contest(1, WLM, 2025, " Ukraine,\u00A0Animals ") -> Country.Other("Ukraine, Animals")
      )
      forall(cases) { case (c, place) => placeOf(c) aka s"${c.name} '${c.country}' ${c.campaign}" must_== place }
    }

    "name a known country in the page's language" in {
      countryName("ua", Locale.ENGLISH) === "Ukraine"
      countryName("ua", Uk) === "Україна"
      countryName("am", Uk) === "Вірменія"
      countryName("zz", Locale.ENGLISH) === "ZZ" // a code the tool doesn't know, as it is
    }
  }

  "params and addTo" should {

    "leave out the defaults, and add the others in a fixed order, URL-encoded" in {
      Default.params === Nil
      Default.addTo(Page) === Page
      val all = Default.withStatus(Status.Any).withSeries(SeriesChoice.NoSeries).withOrder(Order.Newest)
        .withYear(Year.All).withCountry(Country.International).withKind(Some(WLE))
      all.params === Seq(TypeParam -> WLE, CountryParam -> "international", YearParam -> "all",
        OrderParam -> "newest", SeriesParam -> "none", StatusParam -> "all")
      Default.withCountry(Country.Other("Ukraine, Animals")).addTo(Page) === "/contests?country=Ukraine%2C+Animals"
      Default.withYear(Year.In(2024)).addTo("/contests?x=1") === "/contests?x=1&year=2024"
    }

    "open the filter it was made from (parse(url(f)) == f)" in {
      val kinds = Seq(None, Some(WLM), Some("Photo & co = 1?"))
      val countries = Seq(Country.All, Country.International, ua, Country.Other("Ukraine, Animals"))
      val years = Seq(Year.Latest, Year.All, Year.In(2024))
      val series = Seq(SeriesChoice.All, SeriesChoice.NoSeries, SeriesChoice.In(7))
      val filters = for {
        k <- kinds; c <- countries; y <- years; o <- Order.values; s <- series; st <- Status.values
      } yield ContestsFilter(k, c, y, o, s, st)
      filters.size === 972
      forall(filters)(f => parse(f.addTo(Page)) aka f.addTo(Page) must_== f)
    }

    "open a filter made from other spellings as the parsed one" in {
      // a known country's name or another case: by its code; another text's spaces as one
      parse(Default.withCountry(Country.Other("Ukraine")).addTo(Page)) === Default.withCountry(ua)
      parse(Default.withCountry(Country.Other(" Ukraine,\u00A0 Animals")).addTo(Page)) ===
        Default.withCountry(Country.Other("Ukraine, Animals"))
      parse(Default.withKind(Some(" Wiki Loves Earth ")).addTo(Page)) === Default.withKind(Some(WLE))
    }

    "keep the other menus' choices in each menu's links, the defaults left out" in {
      val f = parse("/contests?contestType=Wiki+Loves+Monuments&country=Ukraine&year=all&order=newest")
      f.withYear(Year.In(2024)).addTo(
        Page) === "/contests?contestType=Wiki+Loves+Monuments&country=ua&year=2024&order=newest"
      f.withKind(None).addTo(Page) === "/contests?country=ua&year=all&order=newest"
      f.withOrder(Order.Oldest).addTo(Page) === "/contests?contestType=Wiki+Loves+Monuments&country=ua&year=all"
      f.withKind(Some(WLE)).withCountry(Country.International).addTo(Page) ===
        "/contests?contestType=Wiki+Loves+Earth&country=international&year=all&order=newest"
      parse("/contests?year=all&order=country").withYear(Year.In(2025)).addTo(
        Page) === "/contests?year=2025&order=country"
      // from the default page: the default year stays implicit
      Default.withKind(Some(WLE)).addTo(Page) === "/contests?contestType=Wiki+Loves+Earth"
      Default.withYear(Year.All).addTo(Page) === "/contests?year=all"
      Default.withCountry(ua).addTo(Page) === "/contests?country=ua"
      // the Year menu's choice of a year, or of all years
      bar(Default).yearChoice(Some(2024)) === Year.In(2024)
      bar(Default).yearChoice(None) === Year.All
    }
  }

  "ContestsFilterBar's list" should {

    "be the latest year of the contests by default, not the calendar's, oldest first" in {
      JYear.now.getValue must be_>(2025)
      val b = bar(Default)
      b.latestYear === Some(2025)
      b.year === Some(2025)
      b.shown === Seq(wlmUa2025, wleUa2025, wleAm2025, wleIntl2025)
    }

    "filter by each menu alone" in {
      shown("/contests?contestType=Wiki+Loves+Earth") === Seq(wleUa2025, wleAm2025, wleIntl2025)
      shown("/contests?country=Ukraine") === Seq(wlmUa2025, wleUa2025)
      shown("/contests?country=ukraine") === Seq(wlmUa2025, wleUa2025)
      shown("/contests?country=Armenia") === Seq(wleAm2025)
      shown("/contests?country=international") === Seq(wleIntl2025)
      shown("/contests?year=2024") === Seq(wlmUa2024)
      shown("/contests?order=newest") === Seq(wleIntl2025, wleAm2025, wleUa2025, wlmUa2025)
    }

    "list all years with year=all, by year and then as added, in either order" in {
      shown("/contests?year=all") === Seq(wlmUa2023, wlmUa2024, wlmUa2025, wleUa2025, wleAm2025, wleIntl2025)
      bar(parse("/contests?year=all")).year must beNone
      shown("/contests?year=all&order=newest") ===
        Seq(wleIntl2025, wleAm2025, wleUa2025, wlmUa2025, wlmUa2024, wlmUa2023)
    }

    "combine the menus" in {
      shown("/contests?contestType=Wiki+Loves+Monuments&country=Ukraine&year=all") === Seq(wlmUa2023, wlmUa2024,
        wlmUa2025)
      shown("/contests?contestType=Wiki+Loves+Monuments&country=Ukraine&year=all&order=newest") ===
        Seq(wlmUa2025, wlmUa2024, wlmUa2023)
      shown("/contests?contestType=Wiki+Loves+Earth&country=Ukraine") === Seq(wleUa2025)
      shown("/contests?contestType=Wiki+Loves+Earth&country=international&year=2025") === Seq(wleIntl2025)
      shown("/contests?contestType=Wiki+Loves+Monuments&country=Armenia&year=all") must beEmpty
      shown("/contests?contestType=Wiki+Loves+Folklore&order=newest") must beEmpty
    }

    "take an unknown year or order for the default" in {
      val odd = bar(parse("/contests?year=last&order=sideways"))
      odd.year === Some(2025)
      odd.filter.order === Order.Oldest
      odd.shown.size === 4
    }

    "order by country: the Country menu's names in the page's language, International last, by year and id in a country" in {
      val wleUa2024 = contest(7, WLE, 2024, "UA") // Ukraine's other spelling, added last
      val wleSe2025 = contest(8, WLE, 2025, "Sweden") // Швеція: after Україна in Ukrainian
      val photo2023 = contest(9, "Photo contest", 2023, "") // International
      val odd2025 = contest(10, WLM, 2025, "Ukriane") // a text the tool doesn't know
      val contests = six ++ Seq(wleUa2024, wleSe2025, photo2023, odd2025)
      val ukraine = Seq(wlmUa2023, wlmUa2024, wleUa2024, wlmUa2025, wleUa2025)
      val international = Seq(photo2023, wleIntl2025)
      shown("/contests?year=all&order=country", contests) ===
        Seq(wleAm2025, wleSe2025) ++ ukraine ++ Seq(odd2025) ++ international
      // Вірменія, Україна, Швеція; the Latin "Ukriane" by its text among them; International last
      val uk = shown("/contests?year=all&order=country", contests, Uk)
      uk.filterNot(_ == odd2025) === Seq(wleAm2025) ++ ukraine ++ Seq(wleSe2025) ++ international
      uk.takeRight(2) === international
    }

    "list nothing, and no year, for no contests" in {
      val empty = bar(Default, Nil)
      empty.shown must beEmpty
      empty.latestYear must beNone
      empty.year must beNone
      empty.years must beEmpty
      empty.kinds must beEmpty
      empty.countries must beEmpty
      empty.hasInternational must beFalse
      empty.countYear(None) === 0
    }

    "list the live contests by default, the retired or all by the Status menu, and a series' by the Series menu" in {
      val retired = contest(7, WLE, 2025, "Ukraine", retired = true, series = Some(1))
      val inSeries = contest(8, WLM, 2025, "Armenia", series = Some(1))
      val inOther = contest(9, WLM, 2025, "Sweden", series = Some(2))
      val contests = six ++ Seq(retired, inSeries, inOther)
      def of(f: ContestsFilter) = bar(f, contests).shown.toSet
      val live2025 = Set(wlmUa2025, wleUa2025, wleAm2025, wleIntl2025, inSeries, inOther)
      of(Default) === live2025
      of(Default.withStatus(Status.Retired)) === Set(retired)
      of(Default.withStatus(Status.Any)) === live2025 + retired
      of(Default.withSeries(SeriesChoice.In(1))) === Set(inSeries)
      of(Default.withSeries(SeriesChoice.In(1)).withStatus(Status.Any)) === Set(inSeries, retired)
      of(Default.withSeries(SeriesChoice.NoSeries)) === Set(wlmUa2025, wleUa2025, wleAm2025, wleIntl2025)
      of(Default.withSeries(SeriesChoice.In(3))) must beEmpty
      // each menu's counts within the other's choice
      val b = bar(Default.withSeries(SeriesChoice.In(1)), contests)
      b.countStatus(Status.Live) === 1
      b.countStatus(Status.Retired) === 1
      b.countStatus(Status.Any) === 2
      b.countSeries(SeriesChoice.All) === 8
      b.countSeries(SeriesChoice.NoSeries) === 6
      b.countSeries(SeriesChoice.In(2)) === 1
      // the other menus choose among the Series and Status choices' contests
      b.countKind(None) === 1
      b.kinds === Seq(WLE, WLM) // the entries: all the contests' types
    }
  }

  "ContestsFilterBar's menus" should {

    "list every type, country and year, International aside, and count each choice within the other menus' choices" in {
      val b = bar(Default)
      b.kinds === Seq(WLE, WLM)
      b.countries === Seq(am, ua)
      b.hasInternational must beTrue
      b.years === Seq(2025, 2024, 2023)
      Seq(None, Some(WLE), Some(WLM)).map(b.countKind) === Seq(4, 3, 1)
      Seq(Country.All, Country.International, am, ua).map(b.countCountry) === Seq(4, 1, 1, 2)
      Seq(None, Some(2025), Some(2024), Some(2023)).map(b.countYear) === Seq(6, 4, 1, 1)

      val wlm = bar(parse("/contests?contestType=Wiki+Loves+Monuments&year=all"))
      Seq(None, Some(2025), Some(2024), Some(2023)).map(wlm.countYear) === Seq(3, 1, 1, 1)
      Seq(None, Some(WLE), Some(WLM)).map(wlm.countKind) === Seq(6, 3, 3)
      // International and Armenia have no WLM contest
      Seq(Country.All, Country.International, am, ua).map(wlm.countCountry) === Seq(3, 0, 0, 3)
    }

    "count a chosen item of 0 and the others within it" in {
      val b = bar(parse("/contests?contestType=Wiki+Loves+Monuments&country=Armenia&year=all"))
      b.shown must beEmpty
      b.country === am
      Seq(Country.All, am, ua).map(b.countCountry) === Seq(3, 0, 3)
      Seq(None, Some(WLE), Some(WLM)).map(b.countKind) === Seq(1, 1, 0)
      Seq(None, Some(2025)).map(b.countYear) === Seq(0, 0)
    }

    "list a country text scalawiki doesn't know under its own name, and one country's spellings as one" in {
      val contests = six ++ Seq(
        contest(7, WLE, 2025, "UA"),
        contest(8, WLM, 2025, "Ukriane"),
        contest(9, WLM, 2025, "Ukraine, Animals"),
        contest(10, "Photo contest", 2025, "")
      )
      val b = bar(Default, contests)
      b.countries === Seq(am, ua, Country.Other("Ukraine, Animals"), Country.Other("Ukriane"))
      b.countries.map(b.name) === Seq("Armenia", "Ukraine", "Ukraine, Animals", "Ukriane")
      Seq(Country.All, Country.International, ua, Country.Other("Ukriane")).map(b.countCountry) === Seq(8, 2, 3, 1)
      shown("/contests?country=ua", contests) === Seq(wlmUa2025, wleUa2025, contests(6))
      shown("/contests?country=ukriane", contests) === Seq(contests(7))
      shown("/contests?country=Ukraine%2C+Animals", contests) === Seq(contests(8))
      shown("/contests?country=international", contests) === Seq(wleIntl2025, contests(9))
      // a text chosen in another case is shown as the contests spell it
      val chosen = bar(parse("/contests?country=ukriane"), contests)
      chosen.country === Country.Other("Ukriane")
      chosen.name(chosen.country) === "Ukriane"
    }

    "group a campaign, other languages' names and a text's spacings with their entry, named and sorted in the page's language" in {
      val contests = six ++ Seq(
        contest(7, "Custom", 2025, "Whatever", campaign = Some("wle-UA")),
        contest(8, WLM, 2025, "Україна"),
        contest(9, WLM, 2025, "Украина"),
        contest(10, "Photo contest", 2025, "INTERNATIONAL"),
        contest(11, "Photo contest", 2025, " international "),
        contest(12, WLM, 2025, "Ukraine, Animals"),
        contest(13, WLM, 2025, "ukraine,  animals"),
        contest(14, WLM, 2025, " Ukraine,\u00A0Animals "),
        contest(15, WLM, 2025, "Ireland") // Ірландія in Ukrainian: І after У by code point
      )
      val ie = Country.Code("ie")
      val animals = Country.Other("Ukraine, Animals")
      val b = bar(Default, contests)
      b.countries === Seq(am, ie, ua, animals)
      Seq(Country.All, Country.International, am, ie, ua, animals).map(b.countCountry) === Seq(13, 3, 1, 1, 5, 3)
      shown("/contests?country=ua", contests).map(_.id.get) === Seq(2L, 4L, 7L, 8L, 9L)
      shown("/contests?country=%D0%A3%D0%BA%D1%80%D0%B0%D1%97%D0%BD%D0%B0", contests).size === 5
      shown("/contests?country=+INTERNATIONAL+", contests).size === 3
      shown("/contests?country=UKRAINE,%C2%A0%C2%A0animals", contests).size === 3
      // the page language's alphabetical order: Вірменія, Ірландія, Україна; the Latin text's place left open
      val uk = bar(Default, contests, Uk)
      uk.countries.map(uk.name).filterNot(_ == "Ukraine, Animals") === Seq("Вірменія", "Ірландія", "Україна")
    }
  }

  "the list after Add and Import" should {

    "carry the add form's type, country and order, parsed as the params, the latest year" in {
      def form(fields: (String, String)*): ContestsFilter = ContestsFilter.fromForm(fields.toMap.get)
      form() === Default
      form("list.contestType" -> WLE, "list.country" -> "ua", "list.order" -> "newest") ===
        Default.withKind(Some(WLE)).withCountry(ua).withOrder(Order.Newest)
      // an unknown order the default; a year never carried
      form("list.order" -> "sideways", "list.year" -> "all") === Default
      form("list.country" -> "Ukraine") === Default.withCountry(ua)
    }

    "open the new contest's year with the carried type and country it is of, and the carried order" in {
      val carried = Default.withKind(Some(WLE)).withCountry(ua).withOrder(Order.Newest)
      afterAdd(carried, contest(7, WLE, 2019, "UA")).addTo(Page) ===
        "/contests?contestType=Wiki+Loves+Earth&country=ua&year=2019&order=newest"
      afterAdd(carried, contest(7, WLM, 2019, "Armenia")).addTo(Page) === "/contests?year=2019&order=newest"
      afterAdd(Default, contest(7, WLM, 2020, "Armenia")).addTo(Page) === "/contests?year=2020"
      afterAdd(Default.withOrder(Order.ByCountry), contest(7, WLM, 2019, "Armenia")).addTo(Page) ===
        "/contests?year=2019&order=country"
      // a carried International or another text, case aside
      afterAdd(Default.withCountry(Country.International), contest(7, "Photo contest", 2019, "")).country ===
        Country.International
      afterAdd(Default.withCountry(Country.Other("ukriane")), contest(7, WLM, 2019, "Ukriane")).country ===
        Country.Other("ukriane")
      // the new contest is listed on the page it opens
      val added = contest(7, WLE, 2019, "UA")
      bar(afterAdd(carried, added), six :+ added).shown === Seq(added)
    }

    "open the imported contests' year if they share one, else all years" in {
      afterImport(Seq(contest(7, WLE, 2016, "Armenia"), contest(8, WLE, 2016, "Ukraine"))).addTo(Page) ===
        "/contests?year=2016"
      afterImport(Seq(contest(7, WLE, 2014, "Armenia"), contest(8, WLE, 2015, "Armenia"))).addTo(Page) ===
        "/contests?year=all"
      afterImport(Nil).addTo(Page) === "/contests?year=all" // all of them already there
    }
  }
}
