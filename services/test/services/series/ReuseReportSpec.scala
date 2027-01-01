package services.series

import db.scalikejdbc.{Round, User}
import scalikejdbc._
import services.diagnostics.HealthFixtures._
import services.imports.ImportState
import services.series.ReuseReport.{Action, Eras, Kind, Verdict, YearCentre}
import testkit.CleanTablesEachExample
import testkit.DbSpec
import testkit.SerialGroup
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury.ContestJury

/** The reuse dry-run report of one contest (contest series plan §4.1–§4.3, CY-0): its clusters
  * under `previous`, each cluster's identity from its own signals (S5r, S2; never the host's, R4),
  * its kind (R1, R2, R4), buckets against that identity, what it proposes (move, leave, root's
  * choice, stays), and the people a move would concern. A contest shaped like 466 (WLE 2020 Nepal,
  * §4.7) covers every kind at once. Committed rows (the report reads like the scan does).
  */
class ReuseReportSpec extends DbSpec with SerialGroup with CleanTablesEachExample {
  override protected def serialReason: String =
    "empties the tables before each example (CleanTablesEachExample)"

  override protected def cleanTablesReason: String =
    "the report proposes the live series of a contest's type and country among every series of the database: another example's WLE Nepal series would be offered"

  private val settings = ReuseReport.Settings()
  private def wle(year: Int) = s"Category:Images from Wiki Loves Earth $year in "
  private def report(c: ContestJury, eras: Eras = Eras.empty) = ReuseReport.report(c, eras, settings)
  private def account(name: String) =
    TestData.createAccount(User(name, Unique.email(name.replace(' ', '.'), "example.org")))

  /** Contest 466 in small (§4.7): WLE 2020 Nepal holding its own 2020 rounds, WLE Nepal 2021 (R1),
    * Wiki Loves Fashion 2022 in the Philippines (R2), WLE 2023 Philippines rounds with no files
    * (R4, empty), WLE 2026 Bhutan, active (R4), a round filtered by "2023 in Philippines" whose files
    * are Nepal's 2023 (signals disagree), and WLE 2024 Nepal with a fifth of Rwanda's files (R3).
    */
  private final case class Nepal466(contest: ContestJury, own: Seq[Round], r2021: Seq[Round], fashion: Round,
      philippines: Round,
      bhutan: Round, disagreeing: Round, mixed: Round, juror: User, deleted: User, admin: User)

  private def nepal466(): Nepal466 = {
    val p = new Pages(525)
    val all = p(1 to 20) ++ p(101 to 120) ++ p(201 to 210) ++ p(301 to 310) ++ p(401 to 420) ++ p(501 to 525)
    val c = contestWithFiles("Wiki Loves Earth", 2020, "Nepal", Some(wle(2020) + "Nepal"), all)
    inCountries(wle(2020), "Nepal" -> p(1 to 20))
    inCountries(wle(2021), "Nepal" -> p(101 to 120))
    inCountries("Category:Images from Wiki Loves Fashion 2022 in ", "the Philippines" -> p(201 to 210))
    inCountries(wle(2026), "Bhutan" -> p(301 to 310))
    inCountries(wle(2023), "Nepal" -> p(401 to 420))
    inCountries(wle(2024), "Nepal" -> p(501 to 520), "Rwanda" -> p(521 to 525))
    val juror = account("Nepal Juror")
    val deleted = account("Gone Juror")
    val admin = account("Nepal Admin")
    TestData.addMembership(juror.getId, c.getId, User.JURY_ROLE)
    TestData.addMembership(admin.getId, c.getId, User.ADMIN_ROLE)
    sql"UPDATE users SET deleted_at = NOW() WHERE id = ${deleted.getId}".update.apply()
    val paused = Round.Status.Paused
    val o1 = round(c, 1, "Round 1 WLE 2020", status = paused, files = p(1 to 20), jurors = Seq(juror))
    val o2 = round(c, 2, "Final 2020", status = paused, previous = Seq(o1.getId), files = p(1 to 5), jurors = Seq(juror))
    val y1 = round(c, 3, "First Round 2021", status = paused, category = Some(wle(2021) + "Nepal"), files = p(101 to 120),
      jurors = Seq(juror))
    val y2 =
      round(c, 4, "Second round 2021", status = paused, previous = Seq(y1.getId), files = p(101 to 104),
        jurors = Seq(juror))
    val fashion = round(c, 5, "Wiki Loves Fashion 2022 (1st round)", status = paused, files = p(201 to 210))
    val philippines =
      round(c, 6, "WLE Philippines First round", status = paused, category = Some(wle(2023) + "the Philippines"))
    val disagreeing =
      round(c, 7, "WLE NP Test", status = paused, category = Some(wle(2023) + "Philippines"), files = p(401 to 420))
    val mixed =
      round(c, 8, "WLE 2024 Filter", status = paused, category = Some(wle(2024) + "Nepal"), files = p(501 to 525))
    val bhutan = round(c, 9, "WLE Bhutan 2026", category = Some(wle(2026) + "Bhutan"), files = p(301 to 310),
      jurors = Seq(deleted))
    sql"UPDATE round SET status_changed_by = ${admin.getId} WHERE id = ${bhutan.getId}".update.apply()
    Nepal466(c, Seq(o1, o2), Seq(y1, y2), fashion, philippines, bhutan, disagreeing, mixed, juror, deleted, admin)
  }

  "the reuse report" should {

    "split a 466-like contest into clusters, each with its own identity, kind and proposal" in {
      val n = nepal466()
      val r = report(n.contest)
      def of(round: Round) = r.clusters.find(_.roundIds.contains(round.getId)).get

      r.clusters.map(_.roundIds) === Seq(n.own.map(_.getId), n.r2021.map(_.getId)) ++
        Seq(n.fashion, n.philippines, n.disagreeing, n.mixed, n.bhutan).map(x => Seq(x.getId))
      r.national must beTrue

      val own = of(n.own.head)
      (own.kind, own.action, own.identity.describe) === ((Kind.Own, Action.Stay, "Wiki Loves Earth 2020 in Nepal"))
      own.buckets === ReuseReport.Buckets(20, 0, 0)

      val y2021 = of(n.r2021.head)
      (y2021.kind, y2021.action) === ((Kind.OtherYear, Action.Move))
      y2021.identity.year must beSome(2021)
      y2021.target.map(t => (t.seriesType.code, t.place.key, t.year, t.seriesName, t.seriesId)) must
        beSome(("wle", "np", 2021, "Wiki Loves Earth in Nepal", None))
      y2021.buckets === ReuseReport.Buckets(20, 0, 0)
      y2021.signals.s5r.map(_._1) === Seq(n.r2021.head.getId)

      val fashion = of(n.fashion)
      (fashion.kind, fashion.action) === ((Kind.OtherType, Action.Move))
      fashion.target.map(t => (t.seriesType.code, t.year, t.seriesName)) must
        beSome(("fashion", 2022, "Wiki Loves Fashion in Philippines"))

      val philippines = of(n.philippines)
      (philippines.kind, philippines.action, philippines.empty) === ((Kind.OtherCountry, Action.Leave, true))

      val disagreeing = of(n.disagreeing)
      disagreeing.action === Action.Choose
      disagreeing.disagreements.map(d => (d.signal, d.part)) === Seq(("s2", "country"))

      val mixed = of(n.mixed)
      (mixed.kind, mixed.action, mixed.mixed) === ((Kind.OtherYear, Action.Leave, true))
      mixed.buckets === ReuseReport.Buckets(20, 5, 0)

      val bhutan = of(n.bhutan)
      (bhutan.kind, bhutan.action) === ((Kind.OtherCountry, Action.Move))
      bhutan.activeRounds === Seq(n.bhutan.getId)
      bhutan.target.map(_.place.key) must beSome("bt")
      // its buckets against its own identity, not the host's: Bhutan's files match
      bhutan.buckets === ReuseReport.Buckets(10, 0, 0)

      r.r4Host must beTrue
      r.verdict === Verdict.Choose
      r.moveCount === 3
    }

    "list the jurors and runners a move would concern, with their memberships" in {
      val n = nepal466()
      val r = report(n.contest)
      def of(round: Round) = r.clusters.find(_.roundIds.contains(round.getId)).get
      val own = of(n.own.head)
      own.jurors.map(j => (j.name, j.hostRole, j.otherClusters, j.skip)) ===
        Seq(("Nepal Juror", Some(User.JURY_ROLE), Seq(of(n.r2021.head).index), None))
      of(n.r2021.head).signals.s6 === Seq(own.index -> 1)
      val bhutan = of(n.bhutan)
      bhutan.jurors.map(j => (j.name, j.hostRole, j.skip)) === Seq(("Gone Juror", None, Some("deleted")))
      bhutan.runners.map(x => (x.name, x.hostRole)) === Seq(("Nepal Admin", Some(User.ADMIN_ROLE)))
      // the 2021 move adds the juror; the deleted Bhutan juror is skipped; the juror still judges 2020 here
      r.jurorsToAdd === 1
      r.onlyMovedJurors === 1
      // the files only the moving clusters use (2021, Fashion, Bhutan), none shared with staying rounds
      r.unusedInSource === 40L
      val summary = ReuseReport.summary(r)
      (summary.verdict, summary.moves, summary.activeToMove, summary.r4Host, summary.filesToLink) ===
        ((Verdict.Choose, 3, Seq(n.bhutan.getId), true, 40L))
      summary.kinds === Map(Kind.Own -> 1, Kind.OtherYear -> 2, Kind.OtherType -> 1, Kind.OtherCountry -> 3)
      summary.actions === Map(Action.Stay -> 1, Action.Move -> 3, Action.Leave -> 2, Action.Choose -> 1)
    }

    "offer an existing series and its contest of the year as the target" in {
      val n = nepal466()
      val root =
        TestData.createAccount(
          User("Root", Unique.email("root", "example.org"), None, Set(User.ROOT_ROLE), isRoot = true))
      val seriesName = Unique.name("WLE Nepal")
      val seriesId =
        ContestSeries.createSeriesTx(seriesName, Some("wle"), Some("Nepal"), None, root.getId).toOption.get
      val y2021 = TestData.insertContest("Wiki Loves Earth", 2021, "Nepal")
      ContestSeries.setSeries(y2021.getId, Some(seriesId), root.getId, None) must beRight
      TestData.addMembership(n.juror.getId, y2021.getId, "organizer")
      val cluster = report(n.contest).clusters.find(_.roundIds.contains(n.r2021.head.getId)).get
      cluster.target.map(t => (t.seriesId, t.seriesName, t.contests)) must beSome(
        (Some(seriesId), seriesName, Seq(y2021.getId)))
      // O14: an Organizer there can't be given the Juror role
      cluster.jurors.map(_.skip) === Seq(Some("conflict"))
    }

    "take any country of its type and year as an international contest's own" in {
      val p = new Pages(20)
      val c = contestWithFiles("Wiki Loves Earth", 2020, "International",
        Some("Category:Images from Wiki Loves Earth 2020"), p(1 to 20))
      inCountries(wle(2020), "Armenia" -> p(1 to 10), "Bhutan" -> p(11 to 20))
      round(c, 1, "Armenia", category = Some(wle(2020) + "Armenia"), files = p(1 to 10))
      round(c, 2, "All", files = p(1 to 20))
      val r = report(c)
      r.national must beFalse
      r.clusters.map(c => (c.kind, c.action)) === Seq((Kind.Own, Action.Stay), (Kind.Own, Action.Stay))
      r.clusters(1).identity.country must beSome("International")
      r.clusters(1).signals.s2ManyCountries must beTrue
      r.verdict === Verdict.Clean
      // another year is still another contest
      round(c, 3, "Next year", category = Some(wle(2021) + "Armenia"))
      report(c).clusters.last.kind === Kind.OtherYear
    }

    "never send a contest of many countries' other year to one country's series: root's choice, as of many" in {
      val p = new Pages(20)
      val c =
        contestWithFiles("Wiki Loves Earth", 2020, "International", Some("Category:Images from Wiki Loves Earth 2020"),
          p(1 to 20))
      inCountries(wle(2021), "Armenia" -> p(1 to 20))
      round(c, 1, "Armenia 2021", category = Some(wle(2021) + "Armenia"), files = p(1 to 20))
      val cluster = report(c).clusters.head
      (cluster.kind, cluster.action) === ((Kind.OtherYear, Action.Choose))
      cluster.disagreements.map(d => (d.signal, d.part)) === Seq(("s5r", "international"))
      cluster.identity.country must beSome("International")
      cluster.target.map(t => (t.place, t.year, t.seriesName)) must
        beSome((SeriesIdentity.International, 2021, "Wiki Loves Earth International"))
      // its files are of the target's type and year, any country
      cluster.buckets === ReuseReport.Buckets(20, 0, 0)
    }

    "read a country as Commons writes it as national: \"the Philippines\" (production's 281, 467)" in {
      val p = new Pages(20)
      val c = contestWithFiles("Wiki Loves Earth", 2020, "the Philippines", None, p(1 to 20))
      inCountries(wle(2021), "the Philippines" -> p(1 to 20))
      round(c, 1, "2021", category = Some(wle(2021) + "the Philippines"), files = p(1 to 20))
      val r = report(c)
      r.national must beTrue
      r.clusters.map(c => (c.kind, c.action, c.identity.country)) === Seq(
        (Kind.OtherYear, Action.Move, Some("the Philippines")))
      r.clusters.head.target.map(_.place.key) must beSome("ph")
    }

    "count a type and year's files once over all its categories" in {
      val p = new Pages(20)
      val c = contestWithFiles("Wiki Loves Earth", 2025, "Nepal", None, p(1 to 20))
      // a country's category and its part's, of WLE 2024, holding the same 8 files: 8 of 20, not 16
      inCountries(wle(2024), "Nepal" -> p(1 to 8), "Nepal - Bagmati" -> p(1 to 8))
      round(c, 1, "First", files = p(1 to 20))
      report(c).clusters.map(c => (c.kind, c.identity.year)) === Seq((Kind.Unknown, Some(2025)))
      // with 4 more files in the part's: 12 of 20 name WLE 2024 in Nepal
      inCountries(wle(2024), "Nepal - Bagmati" -> p(9 to 12))
      report(c).clusters.map(c => (c.kind, c.identity.year, c.identity.country)) ===
        Seq((Kind.OtherYear, Some(2024), Some("Nepal")))
    }

    "treat a contest of no known country as of many: another year's country round is root's choice" in {
      val p = new Pages(120)
      val c = contestWithFiles("Wiki Loves Earth", 2020, "Africa", None, p(1 to 40))
      inCountries(wle(2021), "Kenya" -> p(1 to 20))
      inCountries("Category:Images from Wiki Loves Earth 2021", "" -> p(21 to 40))
      round(c, 1, "Kenya 2021", category = Some(wle(2021) + "Kenya"), files = p(1 to 20))
      round(c, 2, "All 2021", category = Some("Category:Images from Wiki Loves Earth 2021"), files = p(21 to 40))
      val r = report(c)
      r.national must beFalse
      val kenya = r.clusters.head
      (kenya.kind, kenya.action, kenya.identity.country) === ((Kind.OtherYear, Action.Choose, Some("International")))
      kenya.disagreements.map(d => (d.signal, d.part)) === Seq(("s5r", "international"))
      // no country named: the host's own place ("Africa"), its series' next year, as its series is
      val all = r.clusters(1)
      (all.kind, all.action, all.identity.country) === ((Kind.OtherYear, Action.Move, Some("Africa")))
      all.target.map(t => (t.place, t.year)) must beSome((SeriesIdentity.Unusual("Africa"), 2021))
      // a contest whose country doesn't resolve ("Wales"): its own country's other year is its own
      val w = contestWithFiles("Wiki Loves Earth", 2021, "Wales", None, p(101 to 120))
      inCountries(wle(2022), "Wales" -> p(101 to 120))
      round(w, 1, "2022", category = Some(wle(2022) + "Wales"), files = p(101 to 120))
      report(w).clusters.map(c => (c.kind, c.action, c.identity.country)) === Seq(
        (Kind.OtherYear, Action.Move, Some("Wales")))
    }

    "read a country's parts as the country, and never take a country that doesn't resolve as another" in {
      val p = new Pages(30)
      // production's WLE 2020 Brazil (454) and WLM 2016 Bulgaria (119), each read as R4 before this
      val c = contestWithFiles("Wiki Loves Earth", 2020, "Brazil", None, p(1 to 30))
      inCountries(wle(2020), "Brazil" -> p(1 to 20), "Brazil - São Paulo" -> p(1 to 15),
        "Brazil - Best 115" -> p(16 to 30))
      round(c, 1, "Best", files = p(1 to 30))
      round(c, 2, "Last round", category = Some(wle(2020) + "Brazil last round"), files = p(1 to 10))
      val r = report(c)
      r.clusters.map(c => (c.kind, c.action, c.identity.country)) ===
        Seq((Kind.Own, Action.Stay, Some("Brazil")), (Kind.Own, Action.Stay, Some("Brazil")))
      r.verdict === Verdict.Clean
    }

    "pass a national contest of its own rounds, and leave a cluster no signal names as it is" in {
      val p = new Pages(30)
      val c = contestWithFiles("Wiki Loves Monuments", 2025, "Nepal",
        Some("Category:Images from Wiki Loves Monuments 2025 in Nepal"),
        p(1 to 30))
      importJob(c, "Category:Images from Wiki Loves Monuments 2025 in Nepal", ImportState(seen = 30, inserted = 30))
      val r1 = round(c, 1, "First", files = p(1 to 30))
      round(c, 2, "Second", previous = Seq(r1.getId), files = p(1 to 10))
      val r = report(c)
      r.clusters.map(c => (c.kind, c.action)) === Seq((Kind.Unknown, Action.Stay))
      r.verdict === Verdict.Clean
      r.clusters.head.buckets === ReuseReport.Buckets(0, 0, 30)
    }

    "place a cluster no signal names by its file era, as root's choice, never a move" in {
      val p = new Pages(1010)
      val c = contestWithFiles("Wiki Loves Monuments", 2025, "Nepal", None, p(1 to 10) ++ p(1001 to 1010))
      round(c, 1, "This year", files = p(1001 to 1010))
      round(c, 2, "Old files", files = p(1 to 10))
      val eras = Eras(Seq(YearCentre(2016, Some(p(5)), 1), YearCentre(2025, Some(p(1005)), 2)))
      val r = report(c, eras)
      r.eras must beTrue
      r.clusters.map(c => (c.signals.s1Year, c.kind, c.action)) ===
        Seq((Some(2025), Kind.Unknown, Action.Stay), (Some(2016), Kind.OtherYear, Action.Choose))
      r.clusters(1).disagreements.map(_.part) === Seq("host")
      r.clusters(1).target.map(_.year) must beSome(2016)
    }

    "read the eras as the median of each year's contests, and a value beyond every year as none" in {
      val eras = Eras.of(Seq(
        ReuseReport.EraSample(1, 2020, Some(90), 700), ReuseReport.EraSample(2, 2020, Some(92), 720),
        ReuseReport.EraSample(3, 2020, Some(9000000), 710), ReuseReport.EraSample(4, 2021, Some(107), 950)))
      eras.years === Seq(YearCentre(2020, Some(92), 710), YearCentre(2021, Some(107), 950))
      eras.yearOfPage(95) must beSome(2020)
      eras.yearOfPage(104) must beSome(2021)
      eras.yearOfPage(9000000) must beNone
      eras.yearOfRound(900) must beSome(2021)
    }

    "read a cluster's files by keys only" in {
      val p = new Pages(30)
      val c = contestWithFiles("Wiki Loves Earth", 2020, "Nepal", None, p(1 to 30))
      inCountries(wle(2020), "Nepal" -> p(1 to 30))
      val r = round(c, 1, "First", files = p(1 to 30))
      def plan(q: SQLSyntax) = sql"EXPLAIN $q".map(rs => (rs.string("table"), rs.stringOpt("key"))).list.apply()
      plan(ReuseReport.categoryCountsQuery(Seq(r.getId), c.categoryId)) ===
        Seq("ri" -> Some("PRIMARY"), "cm" -> Some("FK_category_member_page_id"))
      val buckets = plan(ReuseReport.bucketsQuery(Seq(r.getId), Seq(1L), Seq(1L, 2L)))
      buckets.map(_._1) === Seq("ri", "cm")
      buckets.head._2 must beSome("PRIMARY")
      buckets(1)._2 must beSome(beOneOf("FK_category_member_page_id", "cm_category_page"))
    }
  }
}
