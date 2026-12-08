package controllers

import db.scalikejdbc._
import flow.Phase
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.Application
import play.api.i18n.{Lang, Messages, MessagesApi}
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.{FakeRequest, PlaySpecification}
import scalikejdbc.GlobalSettings

import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** The round's four tabs as one page (docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md, part A, tasks A1 and
  * A2): File rules, Matching files, Jurors and voting and Statistics render one frame (`#round-frame`,
  * `views.html.round.frame`) above the tab's content: the bar of rounds, the round's header and menu, the tab's help
  * line. On each tab the bar lists the contest's rounds, each a link to the same tab of that round with the Rounds
  * page's filter, and its Status, Type, Track and Order menus are in the top bar; the statistics' help is the help line,
  * no longer in the top bar. The acceptance test in HTML terms: for an admin the four tabs of one round render the same
  * frame markup, the same `body` classes and the same top bar, but what the plan's task A3 moves.
  */
class RoundFrameSpec extends PlaySpecification with PlayTestDb with RoundPhaseFixtures {

  sequential

  private def en(app: Application): Messages = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))

  private def get(app: Application, user: User, path: String): Future[Result] =
    route(app, FakeRequest(GET, path).withSession(Secured.UserName -> user.email).withCSRFToken).get

  private def page(app: Application, user: User, path: String): Document = {
    val result = get(app, user, path)
    status(result) aka s"GET $path" must_== OK
    Jsoup.parse(contentAsString(result))
  }

  /** The tabs, each with the round page that is its address (the round form is File rules for those who administer the
    * round) and the help line's key and topic for a round given out.
    */
  private final case class Tab(id: String, origin: RoundOrigin, helpKey: String, topic: String)
  private val Rules  = Tab("rules", RoundOrigin.Form, "round.rules.help", "edit-round")
  private val Files  = Tab("files", RoundOrigin.Review, "round.files.help", "review")
  private val Jurors = Tab("jurors", RoundOrigin.Jurors, "round.jurors.help", "jurors-and-voting")
  private val Stat   = Tab("stat", RoundOrigin.Stat, "round.stat.help", "statistics")
  private val AdminTabs     = Seq(Rules, Files, Jurors, Stat)
  private val OrganizerTabs = Seq(Files, Stat)

  private def url(tab: Tab, r: Round, filter: RoundsFilter = RoundsFilter.Default): String = RoundOrigin.url(tab.origin, r, filter)

  private def params(url: String): Map[String, String] =
    url.split('?').drop(1).headOption.toSeq.flatMap(_.split('&')).map { kv =>
      val Array(k, v) = kv.split("=", 2)
      k -> URLDecoder.decode(v, StandardCharsets.UTF_8)
    }.toMap

  /** The bar of rounds' items: each round's id and its link. */
  private def bar(d: Document): Seq[(String, String)] =
    d.select("#round-frame > #round-stat-rounds .page-item[data-round]").asScala.toSeq.map(li =>
      li.attr("data-round") -> li.selectFirst("a.page-link").attr("href"))

  /** A contest of three rounds: open, stopped and one held in review (being set up, its files checked). */
  private final case class Three(c: PhaseContest, open: Round, stopped: Round, ready: Round) {
    def all: Seq[Round] = Seq(open, stopped, ready)
  }

  private def three(): Three = {
    val c = phaseContest()
    val open    = roundIn(c, Phase.Open)
    val stopped = roundIn(c, Phase.Stopped)
    val ready   = roundIn(c, Phase.Ready)
    def stored(r: Round) = roundDao.findById(r.getId).get
    Three(c, stored(open), stored(stopped), stored(ready))
  }

  "the round's tabs" should {

    "render the bar of rounds on each tab, each round a link to the same tab of that round, the current one marked, for an admin on the four tabs and an organizer on Matching files and Statistics [task A1]" in {
      testDbApp { app =>
        val t   = three()
        val ids = t.all.map(_.getId.toString)
        val seen = for {
          (who, tabs) <- Seq(t.c.admin -> AdminTabs, t.c.organizer -> OrganizerTabs)
          tab         <- tabs
        } yield {
          val d     = page(app, who, url(tab, t.open))
          val items = bar(d)
          val where = s"${who.email}, ${tab.id}"
          Seq(
            Option.when(d.select("#round-frame").size != 1)(s"$where: no frame"),
            Option.when(Option(d.getElementById("round-frame")).map(_.attr("data-tab")) != Some(tab.id))(s"$where: the frame's data-tab"),
            Option.when(items.map(_._1) != ids)(s"$where: the bar's rounds ${items.map(_._1)}"),
            Option.when(items.map(_._2) != t.all.map(url(tab, _)))(s"$where: the bar's links ${items.map(_._2)}"),
            Option.when(d.select("#round-stat-rounds .page-item.active").attr("data-round") != t.open.getId.toString ||
                d.select("#round-stat-rounds [aria-current=page]").attr("href") != url(tab, t.open))(s"$where: the current round's mark"),
            // the bar, then the header: the bar of rounds above the round's own tabs (design D's plan §9, 2)
            Option.when(d.select("#round-stat-rounds ~ #round-header").size != 1)(s"$where: the bar not above the header"),
            Option.when(d.select("body > nav.navbar #rounds-status-menu, body > nav.navbar #rounds-order-menu").size != 2)(s"$where: the bar's menus not in the top bar")
          ).flatten
        }
        seen.flatten must beEmpty
      }
    }

    "keep the Rounds page's filter on the bar's links and menus; a menu's item opens this round if its filter keeps it, else the first round it keeps, on the same tab [task A1]" in {
      testDbApp { app =>
        val t     = three()
        val query = "status=active&order=newest"
        // as stored: the open round is active, the stopped one not; the one held in review is not open to jurors yet
        val newest   = t.all.sortBy(-_.getId)
        val listed   = newest.filter(r => r.active || r.id == t.open.id).map(_.getId.toString)
        val inactive = if (!t.open.active) t.open else newest.find(!_.active).get
        val seen = for (tab <- AdminTabs) yield {
          val d     = page(app, t.c.admin, s"${url(tab, t.open)}${if (url(tab, t.open).contains('?')) "&" else "?"}$query")
          val where = tab.id
          val links = bar(d)
          // the Status menu's items: "Inactive" opens the first inactive round, newest first; "All" keeps this one
          val items = d.select("body > nav.navbar #rounds-status-menu a.dropdown-item").asScala.toSeq.map(_.attr("href"))
          def item(status: Option[String]) = items.find(h => params(h).get("status") == status)
          // the page and the round it opens (the round form names its round in its query)
          def path(h: String) = (h.takeWhile(_ != '?'), params(h).get("id"))
          Seq(
            Option.when(links.isEmpty || links.exists { case (_, h) => params(h).get("status") != Some("active") || params(h).get("order") != Some("newest") })(
              s"$where: the bar's links without the filter $links"),
            Option.when(links.map(_._1) != listed)(s"$where: the bar's rounds ${links.map(_._1)}, not $listed"),
            Option.when(!item(Some("inactive")).exists(h => path(h) == path(url(tab, inactive)) && params(h).get("order") == Some("newest")))(
              s"$where: Status Inactive ${item(Some("inactive"))}, not round ${inactive.getId}'s ${tab.id}"),
            Option.when(!item(None).exists(h => path(h) == path(url(tab, t.open))))(
              s"$where: Status All ${item(None)}, not this round's ${tab.id}")
          ).flatten
        }
        (t.all.exists(!_.active) must beTrue) and (seen.flatten must beEmpty)
      }
    }

    "lead from Jurors and voting of an open round to that of a round being set up, and from Matching files' Disqualified tab to another round's first tab, with the filter and nothing of this tab's page or place [Review Focus 6]" in {
      testDbApp { app =>
        val t      = three()
        val jurors = page(app, t.c.admin, s"${url(Jurors, t.open)}?order=newest")
        val toReady = bar(jurors).find(_._1 == t.ready.getId.toString).map(_._2)
        val dq = page(app, t.c.admin, s"/admin/rounds/${t.open.getId}/files?tab=dq&page=2&region=80&status=all&order=newest")
        val toStopped = bar(dq).find(_._1 == t.stopped.getId.toString).map(_._2)
        (toReady must beSome(url(Jurors, t.ready, RoundsFilter.of(Map("order" -> "newest").get)))) and
          (status(get(app, t.c.admin, toReady.get)) === OK) and
          (toStopped must beSome(url(Files, t.stopped, RoundsFilter.of(Map("order" -> "newest").get)))) and
          (params(toStopped.get).keySet -- Set("order") must beEmpty) and
          (status(get(app, t.c.admin, toStopped.get)) === OK)
      }
    }

    "put the tab's help line under the round's tabs, its words and its guide's topic, on every tab; none in the top bar [task A1]" in {
      testDbApp { app =>
        val t        = three()
        val messages = en(app)
        val seen = for {
          (who, tabs) <- Seq(t.c.admin -> AdminTabs, t.c.organizer -> OrganizerTabs)
          tab         <- tabs
        } yield {
          val d     = page(app, who, url(tab, t.open))
          val help  = Option(d.selectFirst("#round-frame > #round-header + #round-tab-help"))
          val where = s"${who.email}, ${tab.id}"
          Seq(
            Option.when(!help.exists(h => views.HelpLinksCheck.visibleText(h) == messages(tab.helpKey)))(
              s"$where: the help line ${help.map(_.text)}"),
            Option.when(!help.exists(_.select("a.help-link").asScala.map(_.attr("data-help-topic")).toSeq == Seq(tab.topic)))(
              s"$where: its topic ${help.map(_.select("a.help-link").attr("data-help-topic"))}"),
            Option.when(d.select("#nav-page-help").size != 0)(s"$where: a page help in the top bar"),
            Option.when(d.select("#round-rules-help, #round-files-help, #round-jurors-help").size != 0)(s"$where: a tab's own help line")
          ).flatten
        }
        seen.flatten must beEmpty
      }
    }

    "read no more statements on a GET of each tab than before the frame" in {
      testDbApp { app =>
        val t = three()
        def statements(path: String): Int = {
          status(get(app, t.c.admin, path))
          var seen = 0
          val previous = GlobalSettings.queryCompletionListener
          GlobalSettings.queryCompletionListener = (sql, params, ms) => { synchronized(seen += 1); previous(sql, params, ms) }
          try status(get(app, t.c.admin, path))
          finally GlobalSettings.queryCompletionListener = previous
          synchronized(seen)
        }
        val counts = AdminTabs.map(tab => tab.id -> statements(url(tab, t.open))).toMap
        println(s"RoundFrameSpec statements per GET (an admin, an open round of three): $counts")
        // before the frame, counted by this example on the pages as they were (master 7bf3d8f1): each tab builds the bar
        // from the contest's rounds and the contest it read already
        val before = Map("rules" -> 46, "files" -> 37, "jurors" -> 98, "stat" -> 63)
        forall(AdminTabs.map(_.id)) { id => (id, counts(id)) must beLike { case (_, n) => n must be_<=(before(id)) } }
      }
    }
  }
}
