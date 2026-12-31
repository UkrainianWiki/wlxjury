package services.series

import db.scalikejdbc.{CategoryLinkJdbc, ContestJuryJdbc}
import scalikejdbc._
import services.diagnostics.HealthFixtures
import services.diagnostics.HealthFixtures._
import services.imports.ImportState
import testkit.ScopedDbSpec
import testkit.Unique
import ua.org.wikimedia.wlx.jury.ContestJury

/** The inline reuse check (contest series plan §3.2; D-1a's H1 logic, and every round's signals:
  * the maintainer's refinement of 2026-11-20) and how it keeps contests out of the assignment
  * proposals (§3.5). Committed rows (the check reads with `autoSession`).
  */
class ContestReuseSpec extends ScopedDbSpec {

  private val settings = ContestReuse.Settings()
  private def signs(c: ContestJury, config: ContestReuse.Settings = settings) =
    ContestReuse.checkAll(Seq(c), config).getOrElse(c.getId, Nil)

  private val NepalWlm25 = "Category:Images from Wiki Loves Monuments 2025 in Nepal"
  private val Wlm25 = "Category:Images from Wiki Loves Monuments 2025 in "

  "the inline reuse check" should {

    "pass a contest whose sources and rounds are its own year and country" in {
      val p = new Pages(20)
      val c = contestWithFiles("Wiki Loves Monuments", 2025, "Nepal", Some(NepalWlm25), p(1 to 20))
      importJob(c, NepalWlm25, ImportState(seen = 20, inserted = 20))
      inCountries(Wlm25, "Nepal" -> p(1 to 20))
      round(c, 1, "First", files = p(1 to 20))
      signs(c) must beEmpty
    }

    "flag an import source or the contest's source of another type, year or country" in {
      val n = nepal()
      signs(n.contest).collect { case ContestReuse.OtherSource(source, _) => source } must contain(NepalCategory)
    }

    "take any country of its type and year as an international contest's own" in {
      val p = new Pages(20)
      val c = contestWithFiles("Wiki Loves Earth", 2020, "International",
        Some("Category:Images from Wiki Loves Earth 2020"), p(1 to 20))
      importJob(c, "Category:Images from Wiki Loves Earth 2020 in Armenia", ImportState(seen = 10, inserted = 10))
      importJob(c, "Category:Images from Wiki Loves Earth 2020 in Bhutan", ImportState(seen = 10, inserted = 10))
      inCountries(WleCountries, "Armenia" -> p(1 to 10), "Bhutan" -> p(11 to 20))
      round(c, 1, "Armenia", files = p(1 to 10))
      round(c, 2, "Bhutan", files = p(11 to 20))
      signs(c) must beEmpty
      // another year is still another contest
      importJob(c, "Category:Images from Wiki Loves Earth 2021 in Armenia", ImportState())
      signs(c).collect { case s: ContestReuse.OtherSource => s.source } === Seq(
        "Category:Images from Wiki Loves Earth 2021 in Armenia")
    }

    "flag a national contest whose rounds come from two other countries, though its own source is right" in {
      val p = new Pages(30)
      val c = contestWithFiles("Wiki Loves Monuments", 2025, "Nepal", Some(NepalWlm25), p(1 to 30))
      importJob(c, NepalWlm25, ImportState(seen = 10, inserted = 10))
      inCountries(Wlm25, "Nepal" -> p(1 to 10), "Armenia" -> p(11 to 20), "Bhutan" -> p(21 to 30))
      round(c, 1, "Nepal", files = p(1 to 10))
      val armenia = round(c, 2, "Armenia", files = p(11 to 20))
      val bhutan = round(c, 3, "Bhutan", files = p(21 to 30))
      val found = signs(c)
      found.collect { case ContestReuse.RoundFiles(r, named, n, of) => (r, named.country, n, of) }.toSet ===
        Set((armenia.getId, Some("Armenia"), 10L, 10L), (bhutan.getId, Some("Bhutan"), 10L, 10L))
      found.collect { case ContestReuse.RoundCountries(cs) => cs } === Seq(Seq("AM", "BT", "NP"))
      // and the proposals leave it out, beside no series: `SeriesProposals.of` sets a reused contest aside before it
      // looks at any series, so the series can't change the result; the example has none of its own, and reads no
      // other spec's (testing practices §2.1a)
      val result = SeriesProposals.of(Seq(ContestJuryJdbc.findById(c.getId).get), Nil,
        ContestReuse.checkAll(Seq(c)))
      result.proposals must beEmpty
      result.left.map(l => l.contest.getId -> l.reason) === Seq(c.getId -> "reuse")
    }

    "flag a round whose files are another contest's, and a round filtered by another contest's category" in {
      val p = new Pages(50)
      val other = contestWithFiles("Wiki Loves Monuments", 2024, "Armenia", None, p(41 to 50))
      val c = contestWithFiles("Wiki Loves Monuments", 2025, "Nepal", Some(NepalWlm25), p(1 to 10) ++ p(41 to 50))
      val r = round(c, 1, "Mixed", files = p(1 to 10) ++ p(41 to 50))
      val filtered = round(c, 2, "Filtered", category = Some("Category:Images from Wiki Loves Monuments 2025 in Bhutan"))
      val found = signs(c)
      found.collect { case ContestReuse.RoundFiles(id, named, n, of) => (id, named.year, n, of) } === Seq(
        (r.getId, Some(2024), 10L, 20L))
      found.collect { case ContestReuse.RoundSource(id, _, _) => id } === Seq(filtered.getId)
      other.getId must be_>(0L)
    }

    "take no identity from a blank-titled category, whatever contest has it" in {
      val p = new Pages(50)
      val other = contestWithFiles("Wiki Loves Monuments", 2024, "Armenia", None, p(41 to 50))
      val c = contestWithFiles("Wiki Loves Monuments", 2025, "Nepal", Some(NepalWlm25), p(1 to 10) ++ p(41 to 50))
      // the other contest's category is the row every unnamed import once shared (production's 248)
      // (one per database, as titles are unique: the examples that use it share its row)
      def categoryOfOther(title: String): Unit = {
        sql"INSERT IGNORE INTO category (title) VALUES ($title)".update.apply()
        val id = sql"SELECT id FROM category WHERE title = $title".map(_.long(1)).single.apply().get
        CategoryLinkJdbc.linkIgnore(id, p(41 to 50))
        sql"UPDATE contest_jury SET category_id = $id WHERE id = ${other.getId}".update.apply()
      }
      categoryOfOther("")
      round(c, 1, "Mixed", files = p(1 to 10) ++ p(41 to 50))
      signs(c) must beEmpty
      // titled, a category of the same files is the other contest's: a sign (the blank row stays untitled, as other
      // examples share it)
      categoryOfOther(Unique.name("Category:Other files"))
      signs(c).collect { case ContestReuse.RoundFiles(_, named, n, of) => (named.year, n, of) } === Seq(
        (Some(2024), 10L, 20L))
    }

    "read the rounds' files by keys only, in the forced order" in {
      val p = new Pages(30)
      val c = contestWithFiles("Wiki Loves Monuments", 2025, "Nepal", Some(NepalWlm25), p(1 to 30))
      inCountries(Wlm25, "Armenia" -> p(1 to 30))
      val r = round(c, 1, "First", files = p(1 to 30))
      val plan = sql"EXPLAIN ${ContestReuse.roundFilesQuery(Seq(r.getId))}"
        .map(rs => (rs.string("table"), rs.stringOpt("key"))).list.apply()
      plan.map(_._1) === Seq("r", "cj", "ri", "cm")
      plan.map(_._2) === Seq(Some("PRIMARY"), Some("PRIMARY"), Some("PRIMARY"), Some("FK_category_member_page_id"))
    }

    "leave a few foreign files below the thresholds, and flag round ids far apart" in {
      val p = new Pages(300)
      val c = contestWithFiles("Wiki Loves Monuments", 2025, "Nepal", Some(NepalWlm25), p(1 to 300))
      inCountries(Wlm25, "Armenia" -> p(1 to 4))
      round(c, 1, "First", files = p(1 to 300))
      round(c, 2, "Second", previous = Nil)
      signs(c) must beEmpty
      // the span alone never flags; beside another sign it is shown
      signs(c, settings.copy(roundIdSpan = 0)) must beEmpty
      round(c, 3, "Filtered", category = Some("Category:Images from Wiki Loves Monuments 2024 in Nepal"))
      signs(c, settings.copy(roundIdSpan = 0)).collect { case s: ContestReuse.RoundSpan => s } must haveSize(1)
    }
  }
}
