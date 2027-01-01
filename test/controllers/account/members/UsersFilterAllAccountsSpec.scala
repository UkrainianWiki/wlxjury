package controllers
package account.members

import org.jsoup.Jsoup
import scalikejdbc._
import testkit.AppDbSpec
import testkit.CleanTablesEachExample
import testkit.SerialGroup
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury.ContestJury

import scala.collection.mutable

/** Root's all-users page over every account of the database: the default page's list and each menu's counts of
  * accounts (no choice made, every account is counted), and the page's statements at production's size (3,000
  * accounts, 630 contests). The rest of the page, by a word of the example's own: [[UsersFilterSpec]].
  */
class UsersFilterAllAccountsSpec extends AppDbSpec with SerialGroup with CleanTablesEachExample with UsersFilterPages {
  override protected def serialReason: String =
    "empties the tables before each example (CleanTablesEachExample)"

  override protected def cleanTablesReason: String =
    "root's all-users page with no choice made lists and counts every account of the database, its menus every " +
      "country and role; the production-size example adds 3,000 accounts and 630 contests"

  "root's all-users page over every account [R-03]" should {

    "render the default page: every account, all menus on All, each item with its count of accounts" in {
      testDbApp { implicit app =>
        val f = fixture("")
        val doc = page(app, f.root, Page)
        names(doc) === Everyone
        toggle(doc, "users-type-menu") === "Type: All"
        toggle(doc, "users-country-menu") === "Country: All countries"
        toggle(doc, "users-year-menu") === "Year: All years"
        toggle(doc, "users-role-menu") === "Role: All"
        active(doc, "users-year-menu") === "All years"
        // the accounts each choice lists, not the contests (the contests page's menus count those)
        items(doc, "users-type-menu") === Seq("All" -> Some(8), WLE -> Some(4), WLM -> Some(3))
        items(doc, "users-country-menu") === Seq("All countries" -> Some(8), "International" -> Some(2),
          "Armenia" -> Some(1), "Ukraine" -> Some(3), "Ukraine, Animals" -> Some(1))
        items(doc, "users-year-menu") === Seq("All years" -> Some(8), "2025" -> Some(5), "2024" -> Some(1))
        items(doc, "users-role-menu") ===
          Seq("All" -> Some(8), "Admin" -> Some(2), "Organizer" -> Some(1), "Juror" -> Some(4))
        // in the navbar's filter group; the contest grid gone, the duplicates report kept
        doc.select(Menus.map(m => s"ul.wlx-nav-filters #$m").mkString(", ")).size === 4
        doc.select("a[href^=/contests?]").size === 0
        doc.select("a.duplicates-link").attr("href") must not(beEmpty[String])
        doc.select("#users-filter-none").size === 0
        // the defaults stay implicit; a link lists what its count says
        href(doc, "users-year-menu", "All years") === Page
        href(doc, "users-year-menu", "2024") === s"$Page?year=2024"
        href(doc, "users-role-menu", "All") === Page
        href(doc, "users-role-menu", "Organizer") === s"$Page?role=organizer"
        names(page(app, f.root, href(doc, "users-type-menu", WLE))).size === 4
      }
    }

    "run as many statements for many accounts and contests as for a few, in a bounded time" in {
      testDbApp { implicit app =>
        val f = fixture("")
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
        val filtered = s"$Page?contestType=Wiki+Loves+Earth&country=ua&year=2020&role=jury"
        statements(Page) // warm-up: templates, campaign configs
        val (few, _) = statements(Page)
        val (fewFiltered, _) = statements(filtered)

        // production's size and more: 3,000 accounts, 630 contests, 9,000 memberships
        val countries = Seq("Ukraine", "Armenia", "Germany", "France", "Poland", "Spain", "Italy", "Sweden",
          "Estonia", "Ghana", "Nepal", "India", "Brazil", "Mexico", "International")
        val more = for {
          year <- 2012 to 2025
          name <- Seq(WLM, WLE, "Wiki Loves Folklore")
          country <- countries
        } yield ContestJury(None, name, year, country, None)
        TestData.insertContests(more)
        // this example's own: p<tag>-<i>@example.org, read back by the tag
        val people = s"p${Unique.tag()}"
        DB.localTx { implicit s =>
          (1 to 3000).grouped(500).foreach { batch =>
            val rows = batch.map(i => sqls"(${s"Person $i"}, ${s"$people-$i@example.org"})")
            sql"INSERT INTO users (fullname, email) VALUES ${sqls.csv(rows: _*)}".update.apply()
          }
          val contestIds = sql"SELECT id FROM contest_jury ORDER BY id".map(_.long(1)).list.apply().toVector
          val userIds =
            sql"SELECT id FROM users WHERE email LIKE ${s"$people-%@example.org"} ORDER BY id".map(_.long(1)).list.apply()
          val roles = Seq("jury", "jury", "organizer", "admin", "no")
          val memberships = userIds.zipWithIndex.flatMap { case (id, i) =>
            (0 until 3).map(k => (id, contestIds((i * 7 + k * 101) % contestIds.size), roles((i + k) % roles.size)))
          }.distinctBy(m => (m._1, m._2))
          memberships.grouped(1000).foreach { batch =>
            val rows = batch.map { case (u, c, r) => sqls"($u, $c, $r)" }
            sql"INSERT INTO user_contest (user_id, contest_id, role) VALUES ${sqls.csv(rows: _*)}".update.apply()
          }
        }
        statements(Page) // warm-up of the new campaigns
        statements(filtered)
        // the median of 5 requests each, all of them printed
        val defaultRuns = (1 to 5).map(_ => statements(Page))
        val filteredRuns = (1 to 5).map(_ => statements(filtered))
        val many = defaultRuns.head._1
        val manyFiltered = filteredRuns.head._1
        def median(runs: Seq[(Seq[String], Long)]) = runs.map(_._2).sorted.apply(runs.size / 2)
        val millis = median(defaultRuns)
        println(s"[UsersFilterAllAccountsSpec] 3008 accounts, ${more.size + 5} contests: default median ${millis} ms " +
          s"(${defaultRuns.map(_._2).mkString(", ")}), filtered median ${median(filteredRuns)} ms " +
          s"(${filteredRuns.map(_._2).mkString(", ")}); ${many.size} statements (${few.size} for 8 accounts)")
        many.size === few.size
        manyFiltered.size === fewFiltered.size
        names(Jsoup.parse(contentAsString(get(app, Some(f.root), Page)))).size === 3008
        millis must be_<(10000L)
      }
    }
  }
}
