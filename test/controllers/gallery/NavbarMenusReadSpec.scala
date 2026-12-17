package controllers
package gallery

import db.scalikejdbc._
import org.jsoup.nodes.Document
import play.api.Application
import testkit.NavMenus

import scala.jdk.CollectionConverters._

/** The examples of [[NavbarMenusSpec]] that only read: the navbar's Votes and Comments menus for a
  * juror and for the organisers, the region kept by a Votes choice with counts in it (also in a round
  * of sub-regions), no Votes menu in a comments-only round, the file list's menus, the Pages menu by
  * role and Statistics in it (also in a contest without rounds), the groups' order, the menus' buttons
  * and current items, and what a juror's menus never link. The fixture is built once
  * ([[testkit.ReadOnlyFixtureSpec]]).
  */
class NavbarMenusReadSpec extends testkit.ReadOnlyFixtureSpec[NavbarMenusPages.WithEmptyContest] {

  import NavbarMenusPages.{WithEmptyContest, gallery, get, page}

  override protected def buildFixture(app: Application): WithEmptyContest = {
    val base = NavbarMenusPages.build()
    // a contest without rounds, its admin and its organizer ("not list Statistics in a contest without rounds")
    val empty = contestDao.create(None, "WLE", 2026, "Ukraine")
    val admin =
      userDao.create(User("Empty Admin", "emptyadmin@example.com", None, Set("admin"), contestId = empty.id))
    val org = userDao.create(User("Empty Org", "emptyorg@example.com", None, Set("organizer"), contestId = empty.id))
    WithEmptyContest(base, empty, admin, org)
  }

  private def counts(doc: Document): Seq[(String, Option[Int])] = NavMenus.votes(doc).map(i => i.name -> i.count)

  /** The navbar's groups, by their class, in order. */
  private def groups(doc: Document): Seq[String] =
    doc.select("nav .wlx-nav-groups > ul").asScala.toSeq.map(_.classNames.asScala.find(_.startsWith("wlx-nav-")).get)

  "a juror's Votes menu" should {

    "show the current choice and its count, and on all files only how many are unrated (D1, D2)" in {
      readApp { app =>
        val f = fixture.base
        val all = page(app, f.juror, gallery(f.round, f.juror.getId))
        counts(all) === Seq("All" -> Some(8), "Unrated" -> Some(4), "Selected" -> Some(3), "Rejected" -> Some(1))
        // counts without brackets (the maintainer's decision of 2026-11-15): an item's at its right
        // edge in its own span, after a space, so that it reads "All 8"; the button's after the choice
        all.select("#votes-menu .dropdown-item.wlx-menu-item > .wlx-menu-count").asScala.map(_.text).toList ===
          List("8", "4", "3", "1")
        all.select("#votes-menu .dropdown-item").asScala.map(_.text).toList === List("All 8", "Unrated 4", "Selected 3",
          "Rejected 1")
        all.select("#votes-menu > button > .wlx-votes-count.wlx-count").text === "8"
        all.select("#votes-menu").text must not(contain("("))
        // no visible word: "Votes" read by screen readers and in the title
        NavMenus.button(all, "votes-menu") === Some("Votes: All 8 · 4 unrated")
        all.select("#votes-menu > button > .visually-hidden").text === "Votes:"
        all.selectFirst("#votes-menu > button").attr("title") === "Votes: All 8 · 4 unrated"
        forall(Seq("unrated" -> "Votes: Unrated 4", "selected" -> "Votes: Selected 3", "rejected" -> "Votes: Rejected 1")) {
          case (filter, text) =>
            NavMenus.button(page(app, f.juror, gallery(f.round, f.juror.getId, query = s"?filter=$filter")),
              "votes-menu") ===
              Some(text)
        }
        // within the comments filter: the list's unrated
        // the icon of the choice (the maintainer's decision of 2026-11-15), hidden from screen
        // readers: on All the round's marks together, the circle, ✓ and ✗, squeezed into one
        // icon's box (wlx-vote-icons, a yes/no round's triangle: main.css); each choice its own
        def icons(doc: org.jsoup.nodes.Document) =
          doc.select("#votes-menu > button > span[aria-hidden=true] > i").asScala.map(_.className).toList
        (icons(all) === List("bi bi-circle wlx-vote-icon-unrated", "bi bi-check-lg wlx-vote-icon-selected",
          "bi bi-x-lg wlx-vote-icon-rejected")) and
          (forall(
            Seq("unrated" -> "bi bi-circle wlx-vote-icon-unrated", "selected" -> "bi bi-check-lg wlx-vote-icon-selected",
              "rejected" -> "bi bi-x-lg wlx-vote-icon-rejected")) { case (filter, icon) =>
            icons(page(app, f.juror, gallery(f.round, f.juror.getId, query = s"?filter=$filter"))) === List(icon)
          }) and
          (all.select("#votes-menu > button i.bi-check2-square").size === 0) and
          (all.select("#votes-menu > button > span").first.className === "wlx-vote-icons wlx-lead-icon") and
          (NavMenus.button(page(app, f.juror, gallery(f.round, f.juror.getId, query = "?comments=1")), "votes-menu") ===
            Some("Votes: All 2 · 0 unrated"))
      }
    }

    "keep the region, each choice counted in it (D8)" in {
      readApp { app =>
        val f = fixture.base
        val doc = page(app, f.juror, gallery(f.round, f.juror.getId, "14"))
        counts(doc) === Seq("All" -> Some(4), "Unrated" -> Some(2), "Selected" -> Some(2), "Rejected" -> Some(0))
        NavMenus.button(doc, "votes-menu") === Some("Votes: All 4 · 2 unrated")
        forall(NavMenus.votes(doc).flatMap(_.href))(
          _ must startWith(s"/gallery/round/${f.round.getId}/user/${f.juror.getId}/region/14/page/1"))
        // each count is what its choice opens
        forall(NavMenus.votes(doc)) { item =>
          page(app, f.juror, item.href.get).select(
            "#gallery img[data-pageId]").size aka item.name must_== item.count.get
        }
      }
    }

    "keep the region in a round of sub-regions too, one count per choice (D8, Via Regia)" in {
      readApp { app =>
        val f = fixture.base
        val doc = page(app, f.juror, gallery(f.viaRegia, f.juror.getId, "12"))
        counts(doc) === Seq("All" -> Some(4), "Unrated" -> Some(2), "Selected" -> Some(1), "Rejected" -> Some(1))
        forall(NavMenus.votes(doc).flatMap(_.href))(_ must contain("/region/12/"))
        // each count is what its choice opens
        forall(NavMenus.votes(doc)) { item =>
          page(app, f.juror, item.href.get).select(
            "#gallery img[data-pageId]").size aka item.name must_== item.count.get
        }
        // in all of them: all the juror's files
        counts(page(app, f.juror, gallery(f.viaRegia, f.juror.getId))) ===
          Seq("All" -> Some(8), "Unrated" -> Some(4), "Selected" -> Some(3), "Rejected" -> Some(1))
      }
    }

    "not be shown in a comments-only round, whose Comments menu stays (§6 S2)" in {
      readApp { app =>
        val f = fixture.base
        val doc = page(app, f.juror, gallery(f.commentsOnly, f.juror.getId))
        doc.select("#votes-menu").size === 0
        doc.select("#comments-menu").size === 1
      }
    }

    "be on the file list, its choices and order staying in the file list (§2.7)" in {
      readApp { app =>
        val f = fixture.base
        val doc = page(app, f.juror, s"/filelist/round/${f.round.getId}/user/${f.juror.getId}/page/1")
        counts(doc).map(_._2) === Seq(Some(8), Some(4), Some(3), Some(1))
        forall(NavMenus.votes(doc).flatMap(_.href))(_ must startWith("/filelist/"))
        doc.select("#comments-menu").size === 1
        forall(doc.select(".wlx-nav-order a.dropdown-item").asScala.map(_.attr("href")))(_ must startWith("/filelist/"))
      }
    }
  }

  "a juror's Comments menu" should {

    "grey out its items at 0, no count on the button (D3)" in {
      readApp { app =>
        val f = fixture.base
        val doc = page(app, f.quiet, gallery(f.round, f.quiet.getId))
        NavMenus.button(doc, "comments-menu") === Some("Comments")
        NavMenus.comments(doc) === Seq(
          NavMenus.Item("All files", None, Some(gallery(f.round, f.quiet.getId, query = "?sort=file")), active = true,
            disabled = false),
          NavMenus.Item("Only with comments", Some(0), None, active = false, disabled = true),
          NavMenus.Item("Recent comments list", Some(0), None, active = false, disabled = true))
        doc.select("#comments-menu span.dropdown-item.disabled[aria-disabled=true]").size === 2
      }
    }

    "count the report's files in the report, its list item current" in {
      readApp { app =>
        val f = fixture.base
        val doc = page(app, f.juror, s"/comments/round/${f.round.getId}/user/${f.juror.getId}/page/1")
        NavMenus.button(doc, "comments-menu") === Some("Comments list 2")
        NavMenus.current(doc, "comments-menu").map(i => (i.name, i.count)) === Some(("Recent comments list", Some(2)))
        // the report's order in the bar's order group
        doc.select(".wlx-nav-order #comments-report-order").size === 1
      }
    }

    "never link another juror's list, the organisers' scope or their filter by author" in {
      readApp { app =>
        val f = fixture.base
        val j = f.juror.getId
        val pages = Seq(gallery(f.round, j), gallery(f.round, j, query = "?comments=1"),
          s"/comments/round/${f.round.getId}/user/$j/page/1?scope=round&commenter=${f.organizer.getId}")
        forall(pages) { path =>
          val links = page(app, f.juror, path).select("#comments-menu a, #votes-menu a").asScala.map(_.attr("href"))
          (links must not(beEmpty)) and forall(links) { href =>
            (href must contain(s"/user/$j/")) and (href must not(contain("scope=round"))) and
              (href must not(contain("commenter=")))
          }
        }
      }
    }
  }

  "the organisers' bar" should {

    "have the same Votes menu, counted for one juror and not for all of them (D5)" in {
      readApp { app =>
        val f = fixture.base
        val one = page(app, f.organizer, gallery(f.round, f.juror.getId))
        counts(one) === Seq("All" -> Some(8), "Unrated" -> Some(4), "Selected" -> Some(3), "Rejected" -> Some(1))
        NavMenus.button(one, "votes-menu") === Some("Votes: All 8 · 4 unrated")
        // the count always shown; the unrated read by screen readers only below 1700 px (main.css wlx-nav-suffix)
        one.select("#votes-menu > button .wlx-votes-count").text === "8"
        one.select("#votes-menu > button .wlx-nav-suffix").text === "· 4 unrated"
        one.select("nav").hasClass("wlx-nav-results") must beTrue
        // the juror's name cut short if long, whole in the title
        one.select("#juror-menu .wlx-truncate").text === "Juror"
        one.select("#juror-menu > button").attr("title") === "Juror"
        val all = page(app, f.organizer, gallery(f.round, 0))
        counts(all) === Seq("All" -> None, "Unrated" -> None, "Selected" -> None, "Rejected" -> None)
        (NavMenus.button(all, "votes-menu") === Some("Votes: All")) and
          // decision C of 2026-11-14: the juror menu's people icon and "All jurors" (or the juror's
          // name), the Votes button's vote icon, both hidden from screen readers
          (NavMenus.button(all, "juror-menu") === Some("All jurors")) and
          (NavMenus.current(all, "juror-menu").map(_.name) === Some("All jurors")) and
          (all.select("#juror-menu > button > i.bi-people[aria-hidden=true]").size === 1) and
          (one.select("#juror-menu > button > i.bi-people[aria-hidden=true]").size === 1) and
          (all.select("#votes-menu > button > span.wlx-vote-icons[aria-hidden=true] > i").size === 3) and
          (one.select("#votes-menu > button > span.wlx-vote-icons[aria-hidden=true] > i").size === 3) and
          // in Ukrainian «Усе журі», shorter for the bar than «Усі члени журі» (the maintainer, 2026-11-15)
          (NavMenus.button(page(app, f.organizer, gallery(f.round, 0), "Accept-Language" -> "uk"), "juror-menu") ===
            Some("Усе журі")) and
          // the file list of all jurors says so in its heading, not "Juror: All" (fr "Juré : Toutes")
          (page(app, f.organizer, s"/filelist/round/${f.round.getId}/user/0/page/1", "Accept-Language" -> "fr")
            .select("[contenteditable] h2").text must contain("Tous les jurés"))
      }
    }

    "count one juror's choices in the region, each what it opens (D5, D8)" in {
      readApp { app =>
        val f = fixture.base
        val doc = page(app, f.organizer, gallery(f.round, f.juror.getId, "14"))
        counts(doc) === Seq("All" -> Some(4), "Unrated" -> Some(2), "Selected" -> Some(2), "Rejected" -> Some(0))
        forall(NavMenus.votes(doc)) { item =>
          (item.href.get must contain("/region/14/")) and
            (page(app, f.organizer, item.href.get).select(
              "#gallery img[data-pageId]").size aka item.name must_== item.count.get)
        }
      }
    }

    "give an organizer who judges the round their own gallery, without the organisers' bar" in {
      readApp { app =>
        val f = fixture.base
        val own = page(app, f.orgJuror, gallery(f.round, f.orgJuror.getId))
        (own.select("#juror-menu").size === 0) and (own.select("#menu-my-votes").size === 0) and
          (own.select("#gallery img[data-pageId]").size === 2)
      }
    }

    "group the bar: the page links, the filters, the order and view after a divider (§2)" in {
      readApp { app =>
        val f = fixture.base
        val staff = page(app, f.organizer, gallery(f.round, f.juror.getId))
        // and the guide's results link (HelpLinks) last
        groups(staff) === Seq("wlx-nav-links", "wlx-nav-filters", "wlx-nav-order", "wlx-nav-help")
        staff.select(".wlx-nav-filters").hasClass("border-start") must beTrue
        staff.select(".wlx-nav-order").hasClass("border-start") must beTrue
        staff.select(".wlx-nav-filters > li").asScala.map(li =>
          Option(li.id).filter(_.nonEmpty).getOrElse(li.className)).toList must
          containTheSameElementsAs(List("round-menu", "juror-menu", "votes-menu", "comments-menu"))
        val juror = page(app, f.juror, gallery(f.round, f.juror.getId))
        // the jurors' Help last (HelpLinks)
        groups(juror) === Seq("wlx-nav-filters", "wlx-nav-order", "wlx-nav-help")
        juror.select(".wlx-nav-groups > ul").asScala.map(_.attr("aria-label")).toList === List("Filters",
          "Sorting and view", "Help")
      }
    }
  }

  "the Pages menu" should {

    "list the pages each role may open, this page's current and on its button" in {
      readApp { app =>
        val f = fixture.base
        def items(doc: Document) = doc.select("#pages-menu a.dropdown-item").asScala.map(_.id).toList
        val stat = s"/roundstat/${f.round.getId}"
        val org = page(app, f.organizer, gallery(f.round, f.juror.getId))
        val admin = page(app, f.admin, stat)
        val root = page(app, f.root, gallery(f.round, 0))
        (items(org) === List("menu-contest-files", "menu-statistics")) and
          (NavMenus.button(org, "pages-menu") === Some("Go to: Gallery")) and
          (org.select("#pages-menu [aria-current]").size === 0) and
          (items(admin) === List("menu-contest-files", "menu-users", "menu-rounds", "menu-statistics")) and
          (NavMenus.button(admin, "pages-menu") === Some("Go to: Statistics")) and
          (admin.select("#pages-menu a[aria-current=page]").asScala.map(_.id).toList === List("menu-statistics")) and
          (admin.selectFirst("#menu-statistics").attr("href") === stat) and
          (items(root).take(2) === List("menu-contests", "menu-contest-files")) and
          (items(root) must contain("menu-statistics")) and
          // the pages menu is the bar's first group, before the filters
          (org.select(".wlx-nav-groups > ul").first.select("#pages-menu").size === 1) and
          // the current round's statistics (no round in the URL) is the statistics page too
          {
            val current = get(app, f.admin, s"/roundstat?contestId=${f.contest.getId}")
            val landed = redirectLocation(current).getOrElse(s"/roundstat?contestId=${f.contest.getId}")
            page(app, f.admin, landed).select("#pages-menu a[aria-current=page]").asScala.map(_.id).toList ===
              List("menu-statistics")
          } and
          // a juror has none of these pages: no menu
          (page(app, f.juror, gallery(f.round, f.juror.getId)).select("#pages-menu, .wlx-nav-links").size === 0)
      }
    }

    "list Statistics on every page of the contest for its organizers and admins, the link working (2026-11-14)" in {
      readApp { app =>
        val f = fixture.base
        val c = f.contest.getId
        val files = s"/contest/$c/files"
        val roundGallery = gallery(f.round, f.juror.getId)
        val current = s"/roundstat?contestId=$c"
        def statHref(viewer: User, path: String): Option[String] =
          Option(page(app, viewer, path).selectFirst("#pages-menu #menu-statistics")).map(_.attr("href"))
        // the link opens a round's statistics page (the current round's through its redirect)
        def opens(viewer: User, href: String) = {
          val target = redirectLocation(get(app, viewer, href)).getOrElse(href)
          (target must startWith("/roundstat/")) and
            (page(app, viewer, target).select("#pages-menu a[aria-current=page]").asScala.map(_.id).toList ===
              List("menu-statistics"))
        }
        val adminPages = Seq(s"/admin/rounds?contestId=$c", s"/admin/users?contestId=$c", files, roundGallery)
        val orgPages = Seq(files, roundGallery)
        (adminPages.filter(p => statHref(f.admin, p).isEmpty) must beEmpty) and
          (orgPages.filter(p => statHref(f.organizer, p).isEmpty) must beEmpty) and
          // on a page without a round, the current round's statistics; on a round's, that round's
          (statHref(f.admin, s"/admin/users?contestId=$c") === Some(current)) and
          (statHref(f.organizer, files) === Some(current)) and
          (statHref(f.organizer, roundGallery) === Some(s"/roundstat/${f.round.getId}")) and
          (statHref(f.root, s"/admin/users?contestId=$c") === Some(current)) and
          opens(f.organizer, current) and opens(f.admin, current) and
          // a juror: no Pages menu, so no Statistics, on their gallery; the contest files page refused
          (page(app, f.juror, roundGallery).select("#pages-menu, #menu-statistics").size === 0) and
          (status(get(app, f.juror, files)) === FORBIDDEN) and
          // and the statistics stay refused to them
          (status(get(app, f.juror, current)) === FORBIDDEN) and
          (status(get(app, f.juror, s"/roundstat/${f.round.getId}")) === FORBIDDEN)
      }
    }

    "not list Statistics in a contest without rounds, whose current statistics are no error" in {
      readApp { app =>
        val f = fixture.base
        val e = fixture.empty.getId
        val (admin, org) = (fixture.emptyAdmin, fixture.emptyOrg)
        def items(viewer: User, path: String) =
          page(app, viewer, path).select("#pages-menu a.dropdown-item").asScala.map(_.id).toList
        (items(admin, s"/admin/rounds?contestId=$e") === List("menu-contest-files", "menu-users", "menu-rounds")) and
          (items(admin, s"/admin/users?contestId=$e") === List("menu-contest-files", "menu-users", "menu-rounds")) and
          (items(org, s"/contest/$e/files") === List("menu-contest-files")) and
          (items(f.root, s"/admin/users?contestId=$e") must not(contain("menu-statistics"))) and
          // reached by hand, the current round's statistics are a state page, not an error
          (status(get(app, org, s"/roundstat?contestId=$e")) === OK) and
          (status(get(app, admin, s"/roundstat?contestId=$e")) === OK)
      }
    }
  }

  "the navbar's menus" should {

    "open from real buttons, their current items marked as this page (§2.4)" in {
      readApp { app =>
        val f = fixture.base
        forall(Seq(f.juror -> gallery(f.round, f.juror.getId, "14"), f.organizer -> gallery(f.round, f.juror.getId))) {
          case (viewer, path) =>
            val doc = page(app, viewer, path)
            val toggles = doc.select("nav .wlx-nav-groups .dropdown-toggle").asScala.filterNot(_.hasClass("page-link"))
            (toggles must not(beEmpty)) and
              forall(toggles)(t => (t.tagName === "button") and (t.attr("type") === "button")) and
              forall(
                doc.select("nav .wlx-nav-groups ul.dropdown-menu .dropdown-item.active").asScala.filter(_.tagName == "a")
              )(
                _.attr("aria-current") === "page")
        }
      }
    }

    "show no author to a juror, whatever the URL asks" in {
      readApp { app =>
        val f = fixture.base
        val doc = page(app, f.juror, gallery(f.round, f.juror.getId, query = "?author=Someone"))
        (doc.select("#author-filter").size === 0) and (doc.select("nav").text must not(contain("Someone"))) and
          forall(doc.select("nav a").asScala.map(_.attr("href")))(_ must not(contain("author=")))
      }
    }
  }
}
