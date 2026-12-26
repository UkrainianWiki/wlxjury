package controllers
package round.header

import controllers.round.header.RoundFrameFixture.{
  AdminTabs,
  Files,
  Jurors,
  OrganizerTabs,
  Rules,
  Stat,
  Three,
  en,
  get,
  page,
  params,
  three,
  url
}
import db.scalikejdbc._
import org.jsoup.Jsoup
import org.jsoup.nodes.{Document, Element}
import play.api.Application
import play.api.i18n.{Lang, MessagesApi}
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc.GlobalSettings
import testkit.FixtureRows
import testkit.ReadOnlyFixtureSpec
import testkit.SerialGroup
import views.HelpLinksCheck

import java.nio.charset.StandardCharsets
import java.nio.file.Paths
import java.nio.file.{Files => NioFiles}
import scala.jdk.CollectionConverters._

/** The round's four tabs as one page, read ([[RoundFrameSpec]]'s plan and tasks): the bar of rounds and its filter, the
  * help line, the same frame on each tab, the Pages button's names, the pages' root mark, the frame's container, the
  * print rule and the statements a GET reads, for an admin and an organizer of a contest of three rounds. Its examples
  * only read: the contest is built once ([[testkit.ReadOnlyFixtureSpec]]); those that write stay in [[RoundFrameSpec]].
  */
class RoundFrameReadSpec extends ReadOnlyFixtureSpec[Three] with SerialGroup {
  override protected def serialReason: String =
    "sets ScalikeJDBC's JVM-wide statement listener to count a page's statements, which another spec's statements would join"

  override protected def buildFixture(app: Application): Three = three()

  override protected def fixtureRows(f: Three): FixtureRows.Roots =
    f.c.rows

  /** A page in a language (its Accept-Language). */
  private def pageIn(app: Application, user: User, path: String, lang: String): Document = {
    val result = route(app,
      FakeRequest(GET, path).withSession(Secured.UserName -> user.email)
        .withHeaders("Accept-Language" -> lang).withCSRFToken)
      .get
    status(result) aka s"GET $path in $lang" must_== OK
    Jsoup.parse(contentAsString(result))
  }

  /** The bar of rounds' items: each round's id and its link. */
  private def bar(d: Document): Seq[(String, String)] =
    d.select("#round-frame > #round-stat-rounds .page-item[data-round]").asScala.toSeq.map(li =>
      li.attr("data-round") -> li.selectFirst("a.page-link").attr("href"))

  /** The frame's markup above the tab's content, as its elements in document order (tag, id and classes), without
    * what tells the tabs apart: the current tab's mark (text on its own page, a link on the others; its classes and
    * `aria-current`, which are attributes) and the hidden fields of the header's forms (Matching files' buttons post
    * the tab of files they are pressed on), which render nothing; and the Loading files menu (`tileLoadingMenu`), which
    * only a tab of tiles (Matching files) has in its tools row (task A3, `round/tools`), with the row's own containers
    * where the menu is all they hold (a round of one page with no place menu: no row without it).
    */
  private def frameShape(d: Document): Seq[String] = {
    val frame = d.getElementById("round-frame")
    def self(e: Element) = e +: e.parents.asScala.toSeq
    def inContent(e: Element) = self(e).exists(_.hasClass("wlx-round-content"))
    def inMenu(e: Element) = self(e).exists(_.id == "tile-loading-menu")
    // the tools row's containers of the menu that hold nothing else: no list item of their own
    def menuRow(e: Element) = self(e).exists(_.id == "round-tools") &&
      e.select("#tile-loading-menu").size == 1 && e.select("li").asScala.forall(inMenu)
    frame.select("*").asScala.toSeq.filterNot(e => inContent(e) || inMenu(e) || menuRow(e)).filterNot(e =>
      e.tagName == "input" && e.attr("type") == "hidden").map { e =>
      val tab = e.id.startsWith("round-header-tab-")
      val classes = e.classNames.asScala.toSeq
        .filterNot(Set("wlx-setup-current", "wlx-round-header-menu-link", "wlx-round-header-menu-text")).sorted
      s"${if (tab) "tab" else e.tagName}#${e.id}.${classes.mkString(".")}"
    }
  }

  /** The top bar's items by id, and its groups (the pages, the filters, the order, the pager: `ul.navbar-nav`'s classes).
    * A round's tab's own tools (Matching files' place menu and pager) are in its tools row under the tabs (task A3),
    * never in the top bar.
    */
  private def topBar(d: Document): (Seq[String], Seq[String]) =
    (d.select("body > nav.navbar [id]").asScala.toSeq.map(_.id),
      d.select("body > nav.navbar ul.navbar-nav").asScala.toSeq.map(
        _.classNames.asScala.toSeq.filter(_.startsWith("wlx-nav-")).sorted.mkString(".")))

  /** The body's classes. */
  private def bodyClasses(d: Document): Set[String] = d.body.classNames.asScala.toSet

  "the round's tabs" should {

    "render the bar of rounds on each tab, each round a link to the same tab of that round, the current one marked, for an admin on the four tabs and an organizer on Matching files and Statistics [task A1]" in {
      readApp { app =>
        val t = fixture
        val ids = t.all.map(_.getId.toString)
        val seen = for {
          (who, tabs) <- Seq(t.c.admin -> AdminTabs, t.c.organizer -> OrganizerTabs)
          tab <- tabs
        } yield {
          val d = page(app, who, url(tab, t.open))
          val items = bar(d)
          val where = s"${who.email}, ${tab.id}"
          Seq(
            Option.when(d.select("#round-frame").size != 1)(s"$where: no frame"),
            Option.when(Option(d.getElementById("round-frame")).map(_.attr("data-tab")) != Some(tab.id))(
              s"$where: the frame's data-tab"),
            Option.when(items.map(_._1) != ids)(s"$where: the bar's rounds ${items.map(_._1)}"),
            Option.when(items.map(_._2) != t.all.map(url(tab, _)))(s"$where: the bar's links ${items.map(_._2)}"),
            Option.when(d.select("#round-stat-rounds .page-item.active").attr("data-round") != t.open.getId.toString ||
              d.select("#round-stat-rounds [aria-current=page]").attr("href") != url(tab, t.open))(
              s"$where: the current round's mark"),
            // the bar, then the header: the bar of rounds above the round's own tabs (design D's plan §9, 2)
            Option.when(d.select("#round-stat-rounds ~ #round-header").size != 1)(
              s"$where: the bar not above the header"),
            Option.when(
              d.select("body > nav.navbar #rounds-status-menu, body > nav.navbar #rounds-order-menu").size != 2
            )(s"$where: the bar's menus not in the top bar")
          ).flatten
        }
        seen.flatten must beEmpty
      }
    }

    "keep the Rounds page's filter on the bar's links and menus; a menu's item opens this round if its filter keeps it, else the first round it keeps, on the same tab [task A1]" in {
      readApp { app =>
        val t = fixture
        val query = "status=active&order=newest"
        // as stored: the open round is active, the stopped one not; the one held in review is not open to jurors yet
        val newest = t.all.sortBy(-_.getId)
        val listed = newest.filter(r => r.active || r.id == t.open.id).map(_.getId.toString)
        val inactive = if (!t.open.active) t.open else newest.find(!_.active).get
        val seen = for (tab <- AdminTabs) yield {
          val d = page(app, t.c.admin, s"${url(tab, t.open)}${if (url(tab, t.open).contains('?')) "&" else "?"}$query")
          val where = tab.id
          val links = bar(d)
          // the Status menu's items: "Inactive" opens the first inactive round, newest first; "All" keeps this one
          val items = d.select("body > nav.navbar #rounds-status-menu a.dropdown-item").asScala.toSeq.map(_.attr("href"))
          def item(status: Option[String]) = items.find(h => params(h).get("status") == status)
          // the page and the round it opens (the round form names its round in its query)
          def path(h: String) = (h.takeWhile(_ != '?'), params(h).get("id"))
          Seq(
            Option.when(links.isEmpty || links.exists { case (_, h) =>
              params(h).get("status") != Some("active") || params(h).get("order") != Some("newest")
            })(
              s"$where: the bar's links without the filter $links"),
            Option.when(links.map(_._1) != listed)(s"$where: the bar's rounds ${links.map(_._1)}, not $listed"),
            Option.when(!item(Some("inactive")).exists(h =>
              path(h) == path(url(tab, inactive)) && params(h).get("order") == Some("newest")))(
              s"$where: Status Inactive ${item(Some("inactive"))}, not round ${inactive.getId}'s ${tab.id}"),
            Option.when(!item(None).exists(h => path(h) == path(url(tab, t.open))))(
              s"$where: Status All ${item(None)}, not this round's ${tab.id}")
          ).flatten
        }
        (t.all.exists(!_.active) must beTrue) and (seen.flatten must beEmpty)
      }
    }

    "lead from Jurors and voting of an open round to that of a round being set up, and from Matching files' Disqualified tab to another round's first tab, with the filter and nothing of this tab's page or place [Review Focus 6]" in {
      readApp { app =>
        val t = fixture
        val jurors = page(app, t.c.admin, s"${url(Jurors, t.open)}?order=newest")
        val toReady = bar(jurors).find(_._1 == t.ready.getId.toString).map(_._2)
        val dq =
          page(app, t.c.admin, s"/admin/rounds/${t.open.getId}/files?tab=dq&page=2&region=80&status=all&order=newest")
        val toStopped = bar(dq).find(_._1 == t.stopped.getId.toString).map(_._2)
        (toReady must beSome(url(Jurors, t.ready, RoundsFilter.of(Map("order" -> "newest").get)))) and
          (status(get(app, t.c.admin, toReady.get)) === OK) and
          (toStopped must beSome(url(Files, t.stopped, RoundsFilter.of(Map("order" -> "newest").get)))) and
          (params(toStopped.get).keySet -- Set("order") must beEmpty) and
          (status(get(app, t.c.admin, toStopped.get)) === OK)
      }
    }

    "put the tab's help line under the round's tabs, its words and its guide's topic, on every tab; none in the top bar [task A1]" in {
      readApp { app =>
        val t = fixture
        val messages = en(app)
        val seen = for {
          (who, tabs) <- Seq(t.c.admin -> AdminTabs, t.c.organizer -> OrganizerTabs)
          tab <- tabs
        } yield {
          val d = page(app, who, url(tab, t.open))
          val help = Option(d.selectFirst("#round-frame > #round-header + #round-tab-help"))
          val where = s"${who.email}, ${tab.id}"
          Seq(
            Option.when(!help.exists(h => HelpLinksCheck.visibleText(h) == messages(tab.helpKey)))(
              s"$where: the help line ${help.map(_.text)}"),
            // an organizer's File rules, read: the guide's section of it (Round info's topic before task B3)
            Option.when(!help.exists(_.select("a.help-link").asScala.map(_.attr("data-help-topic")).toSeq ==
              Seq(if (who == t.c.organizer && tab == Rules) "round-info" else tab.topic)))(
              s"$where: its topic ${help.map(_.select("a.help-link").attr("data-help-topic"))}"),
            Option.when(d.select("#nav-page-help").size != 0)(s"$where: a page help in the top bar"),
            Option.when(d.select("#round-rules-help, #round-files-help, #round-jurors-help").size != 0)(
              s"$where: a tab's own help line")
          ).flatten
        }
        seen.flatten must beEmpty
      }
    }

    "render the same frame above the content on the four tabs of one round for an admin: the same elements, ids and classes in the same order, the same body classes and the same top bar [the acceptance test] [A-43]" in {
      readApp { app =>
        val t = fixture
        val pages = AdminTabs.map(tab => tab.id -> page(app, t.c.admin, url(tab, t.open)))
        val shapes = pages.map { case (id, d) => id -> frameShape(d) }
        val first = shapes.head._2
        // the frame's content is its last child, and the page's one h1 is the header's
        def contentLast(d: Document) = Option(d.getElementById("round-frame")).flatMap(f => Option(f.children.last))
          .exists(_.hasClass("wlx-round-content"))
        (first must not(beEmpty)) and
          forall(shapes.tail) { case (id, shape) => (id, shape) === ((id, first)) } and
          forall(pages) { case (id, d) =>
            ((id, contentLast(d), d.select("h1").asScala.map(_.id).toSeq) === ((id, true,
              Seq("round-header-name")))) and
              ((id, bodyClasses(d)) === ((id, bodyClasses(pages.head._2)))) and
              ((id, topBar(d)) === ((id, topBar(pages.head._2))))
          }
      }
    }

    "give the Pages button the same box on each tab: the names of all the viewer's tabs laid over each other, the current one shown, the others hidden from sight and from screen readers, in each of the four languages [F2]" in {
      readApp { app =>
        val t = fixture
        val messagesApi = app.injector.instanceOf[MessagesApi]
        def names(d: Document) = d.select("body > nav.navbar #pages-menu .wlx-nav-label-name").asScala.toSeq
        val seen = for {
          lang <- Seq("en", "fr", "ru", "uk")
          m = messagesApi.preferred(Seq(Lang(lang)))
          (who, tabs, keys) <- Seq(
            (t.c.admin, AdminTabs.map(tab => tab -> url(tab, t.open)),
              Seq("round.tab.rules", "round.tab.files", "round.tab.jurors", "statistics")),
            // an organizer's File rules, every section read (task B3), names itself so too
            (t.c.organizer,
              Seq(Rules -> s"/admin/rounds/${t.open.getId}/rules", Files -> url(Files, t.open), Stat -> url(Stat, t.open)),
              Seq("round.tab.rules", "round.tab.files", "statistics")))
          ((tab, path), i) <- tabs.zipWithIndex
        } yield {
          val d = pageIn(app, who, path, lang)
          val ns = names(d)
          val shown = ns.filterNot(_.hasAttr("aria-hidden"))
          val where = s"$lang, ${who.email}, ${tab.id}"
          Seq(
            Option.when(ns.map(_.text) != keys.map(m(_)))(s"$where: the names ${ns.map(_.text)}"),
            Option.when(shown.map(_.text) != Seq(m(keys(i))))(s"$where: the shown name ${shown.map(_.text)}"),
            Option.when(ns.filter(_.hasAttr("aria-hidden")).exists(_.attr("aria-hidden") != "true"))(
              s"$where: aria-hidden"),
            Option.when(ns.exists(n => n.hasAttr("tabindex") || n.select("a, button, [tabindex]").size > 0))(
              s"$where: a focusable name")
          ).flatten
        }
        // the other pages' Pages button as it was: one name
        val users = page(app, t.c.admin, s"/admin/users?contestId=${t.c.id}")
        (seen.flatten must beEmpty) and (names(users).size === 0) and
          (users.select("body > nav.navbar #pages-menu .wlx-nav-label").size === 1)
      }
    }

    "mark the root of every page the viewer's tabs lead to, the organizer's Round info too, so that each keeps the window's scrollbar's room; no other page" in {
      readApp { app =>
        val t = fixture
        def marked(d: Document) = d.selectFirst("html").hasClass("wlx-round-tab")
        val admin = AdminTabs.map(tab => s"admin ${tab.id}" -> marked(page(app, t.c.admin, url(tab, t.open))))
        val organizer = Seq(s"/admin/rounds/${t.open.getId}/rules", url(Files, t.open), url(Stat, t.open))
          .map(p => s"organizer $p" -> marked(page(app, t.c.organizer, p)))
        val others =
          Seq(s"/admin/users?contestId=${t.c.id}", s"/contest/${t.c.id}/files", s"/admin/rounds?contestId=${t.c.id}")
            .map(p => p -> marked(page(app, t.c.admin, p)))
        ((admin ++ organizer).filterNot(_._2) must beEmpty) and (others.filter(_._2) must beEmpty)
      }
    }

    "wrap the frame in the same elements on every tab: the layout's fluid container, nothing narrower [F7]" in {
      readApp { app =>
        val t = fixture
        def chain(d: Document) = d.getElementById("round-frame").parents.asScala.toSeq
          .map(e => (e.tagName +: e.classNames.asScala.toSeq.sorted).mkString("."))
        val chains = AdminTabs.map(tab => tab.id -> chain(page(app, t.c.admin, url(tab, t.open))))
        (chains.head._2 === Seq("div.container-fluid", "body.wlx-topbar-sticky", "html.wlx-round-tab")) and
          forall(chains) { case (id, c) => (id, c) === ((id, chains.head._2)) }
      }
    }

    "hide the Pages button's reserved names in print too, where main.css (screen only) does not reach: by a print rule in a stylesheet linked for every medium [N2]" in {
      readApp { app =>
        val t = fixture
        val d = page(app, t.c.admin, url(Stat, t.open))
        def links(media: String => Boolean) = d.select("head link[rel=stylesheet]").asScala.toSeq
          .filter(l => media(l.attr("media"))).map(_.attr("href"))
        val everyMedium = links(m => m.isEmpty || m == "all")
        val codex =
          new String(NioFiles.readAllBytes(Paths.get("public/stylesheets/codex-theme.css")),
            StandardCharsets.UTF_8)
        val start = codex.indexOf("@media print")
        val print = if (start < 0) "" else codex.substring(start)
        (everyMedium.exists(_.contains("codex-theme.css")) must beTrue) and
          (links(_ == "screen").exists(_.contains("main.css")) must beTrue) and
          (print must contain(".wlx-nav-label-name[aria-hidden=\"true\"] { display: none; }"))
      }
    }

    "read no more statements on a GET of each tab than before the frame" in {
      readApp { app =>
        val t = fixture
        def statements(path: String, who: User = t.c.admin): Int = {
          status(get(app, who, path))
          var seen = 0
          val previous = GlobalSettings.queryCompletionListener
          GlobalSettings.queryCompletionListener =
            (sql, params, ms) => { synchronized(seen += 1); previous(sql, params, ms) }
          try status(get(app, who, path))
          finally GlobalSettings.queryCompletionListener = previous
          synchronized(seen)
        }
        val counts = AdminTabs.map(tab => tab.id -> statements(url(tab, t.open))).toMap
        println(s"RoundFrameReadSpec statements per GET (an admin, an open round of three): $counts")
        // File rules for an organizer: read (design D, step 5, task B3)
        val organizerRules = statements(url(Rules, t.open), t.c.organizer)
        println(
          s"RoundFrameReadSpec statements per GET of File rules (an organizer, an open round of three): $organizerRules")
        // before the frame, counted by this example on the pages as they were (master 7bf3d8f1): each tab builds the bar
        // from the contest's rounds and the contest it read already; an organizer's File rules, Round info at …/info,
        // counted by this example before task B2 (28); an admin's File rules reads the round by its id first since task B2
        // (its address names the round, no longer its contest: the page's check), and its header's facts from the contest
        // the form read since task B3 (one statement fewer): the form's 46 again; an organizer's File rules, every section
        // read since task B3, 17 (Round info's was 28)
        // read since the Pages menu's Statistics names the page's round (fix/pages-menu-statistics): one fewer on File
        // rules, Matching files and Jurors and voting, whose navbar no longer counts the contest's rounds
        val before = Map("rules" -> 44, "files" -> 36, "jurors" -> 77, "stat" -> 41)
        forall(AdminTabs.map(_.id)) { id =>
          (id, counts(id)) must beLike { case (_, n) => n must be_<=(before(id)) }
        } and
          (organizerRules must be_<=(16))
      }
    }
  }
}
