package controllers
package gallery

import db.scalikejdbc._
import org.jsoup.nodes.Document
import scalikejdbc.SQL
import testkit.AppDbSpec
import testkit.TestData

import scala.jdk.CollectionConverters._

/** The navbar's menus (the navigation proposal v3), the examples that write or build their own data:
  * an organizer who judges the open round refused the organisers' bar until it is closed, the Pages
  * menu's links in a bar without filters (and a contest without files), Statistics not listed for staff
  * of another contest or a deactivated member; and who may see Statistics. The examples that only read
  * are [[NavbarMenusReadSpec]]'s.
  */
class NavbarMenusSpec extends AppDbSpec {

  import NavbarMenusPages.{build, gallery, get, page}

  "the organisers' bar" should {

    "refuse an organizer who judges the open round all the jurors' votes in it, not once it is closed" in {
      testDbApp { app =>
        val f = build()
        // the maintainer's decisions of 2026-11-24: a juror of an open round sees only their own votes
        // in it, whatever their role; the organisers' bar and its juror menu are not theirs there.
        // Once the round is closed they see its results as any organizer
        val open = (status(get(app, f.orgJuror, gallery(f.round, 0))) === FORBIDDEN) and
          (status(get(app, f.orgJuror, gallery(f.round, f.quiet.getId))) === FORBIDDEN) and
          (status(get(app, f.organizer, gallery(f.round, 0))) === OK)
        SQL(s"UPDATE round SET active = 0 WHERE id = ${f.round.getId}").update()
        open and (status(get(app, f.orgJuror, gallery(f.round, 0))) === OK) and
          (page(app, f.orgJuror, gallery(f.round, 0)).select("#juror-menu").size === 1)
      }
    }
  }

  "the Pages menu" should {

    "be links in a bar without filters, order or pager, the menu kept for narrow windows (26.11.9 feedback)" in {
      testDbApp { app =>
        val f = build()
        val c = f.contest.getId
        // the links: (id, name, href, current), and the menu's items the same way, in order
        def links(doc: Document) = doc.select(".wlx-nav-pages-inline > li.wlx-page-link > a.nav-link").asScala.toList
          .map(a => (a.id, a.text.trim, a.attr("href"), a.hasClass("active") && a.attr("aria-current") == "page"))
        def menu(doc: Document) = doc.select("#pages-menu a.dropdown-item").asScala.toList
          .map(a =>
            (a.id.replaceFirst("^menu-", "page-"), a.text.trim, a.attr("href"),
              a.hasClass("active") && a.attr("aria-current") == "page"))
        def current(doc: Document) = links(doc).filter(_._4).map(_._1)
        val rounds = page(app, f.admin, s"/admin/rounds?contestId=$c")
        val users = page(app, f.admin, s"/admin/users?contestId=$c")
        val stat = page(app, f.organizer, s"/roundstat/${f.round.getId}")
        val rootUsers = page(app, f.root, s"/admin/users?contestId=$c")
        val orgGallery = page(app, f.organizer, gallery(f.round, f.juror.getId))
        (links(users).map(_._1) === List("page-contest-files", "page-users", "page-rounds", "page-statistics")) and
          (links(users).map(_._2) === List("Contest files", "Users", "Rounds", "Statistics")) and
          (current(users) === List("page-users")) and
          // the same items, order, names, links and current page as the Pages menu, still there
          // for narrow windows (main.css shows one of the two)
          forall(Seq(users, rootUsers))(doc => (links(doc) must not(beEmpty)) and (links(doc) === menu(doc))) and
          (links(rootUsers).map(_._1).take(2) === List("page-contests", "page-contest-files")) and
          // one group, the links before the menu, no ids twice
          (users.select(".wlx-nav-groups > ul").size === 1) and
          (users.select(".wlx-nav-pages-inline > li").last.id === "pages-menu") and
          (users.select("nav.navbar [id]").asScala.map(_.id).groupBy(identity).collect {
            case (id, s) if s.size > 1 => id
          } must beEmpty) and
          // the Rounds and statistics pages have their Status, Type and Order menus (2026-11-18):
          // a bar with filters, so the Pages menu alone, as a gallery's, this page current in it
          forall(Seq(rounds -> "menu-rounds", stat -> "menu-statistics")) { case (doc, id) =>
            (doc.select(".wlx-nav-pages-inline, .wlx-page-link").size === 0) and
              (doc.select("#pages-menu a.dropdown-item.active[aria-current=page]").asScala.map(_.id).toList === List(
                id)) and
              (doc.select("nav.navbar [id]").asScala.map(_.id).groupBy(identity).collect {
                case (i, s) if s.size > 1 => i
              } must beEmpty)
          } and
          (menu(stat).map(_._1) === List("page-contest-files", "page-statistics")) and
          // root's all-users page has its Type, Country, Year and Role menus (2026-11-19): a bar
          // with filters, so its page links are in the Pages menu, as on /contests
          {
            val allUsers = page(app, f.root, "/admin/allUsers")
            (allUsers.select(".wlx-nav-pages-inline, .wlx-page-link").size === 0) and
              (allUsers.select("#pages-menu").size === 1) and
              (allUsers.select("#users-role-menu").size === 1)
          } and
          // a bar with filters, order and pager (a round's gallery) keeps the menu alone
          (orgGallery.select(".wlx-nav-pages-inline, .wlx-page-link").size === 0) and
          (orgGallery.select("#pages-menu").size === 1) and
          // a juror has no pages: no links either
          (page(app, f.juror, gallery(f.round, f.juror.getId)).select(".wlx-page-link, #pages-menu").size === 0) and
          // a gallery-type page whose bar happens to be empty (the contest files of a contest
          // without files: one page, no region menu) keeps the menu alone: pagesInline
          {
            val empty = TestData.insertContest("WLE", 2026, "Ukraine")
            val files = page(app, f.root, s"/contest/${empty.getId}/files")
            // its pager's group holds the Loading files menu alone (snippets/tileLoadingMenu)
            (files.select(".wlx-nav-filters, .wlx-nav-order").size === 0) and
              (files.select(".wlx-nav-pager > li").asScala.map(_.id).toList === List("tile-loading-menu")) and
              (files.select(".wlx-nav-pages-inline, .wlx-page-link").size === 0) and
              (files.select("#pages-menu").size === 1)
          } and
          // a form whose page isn't one of them: the links, none marked current
          {
            val edit = page(app, f.admin, s"/users/edit/${f.juror.getId}?contestId=$c")
            (links(edit) must not(beEmpty)) and (edit.select(".wlx-nav-pages-inline [aria-current]").size === 0)
          }
      }
    }

    "not list Statistics for staff of another contest or a deactivated member, nor open it for them" in {
      testDbApp { app =>
        val f = build()
        val c = f.contest.getId
        // the organizer of contest A is a juror of contest B: on B's pages a juror, no Statistics
        val b = TestData.insertContest("WLE", 2026, "Ukraine")
        val rb =
          TestData.insertRound(Round(None, 1, Some("B 1"), contestId = b.getId, rates = Round.binaryRound, active = true))
        TestData.addMembership(f.organizer.getId, b.getId, "jury")
        TestData.addRoundUsers(rb, Seq(RoundUser(rb.getId, f.organizer.getId, "jury", active = true)))
        val onB = page(app, f.organizer, gallery(rb, f.organizer.getId))
        val bStat = get(app, f.organizer, s"/roundstat?contestId=${b.getId}")
        val bStatLanded = redirectLocation(bStat).fold(status(bStat))(to => status(get(app, f.organizer, to)))
        // back in A (a page GET switches the contest), the organizer has it again
        val onA = page(app, f.organizer, s"/contest/$c/files")
        // an admin of A whose membership is deactivated (the "no" role): no page of A, no Statistics
        TestData.setRole(f.admin.getId, c, User.NO_ROLE)
        val files = get(app, f.admin, s"/contest/$c/files")
        (onB.select("#pages-menu, #menu-statistics").size === 0) and
          (bStatLanded === FORBIDDEN) and
          (onA.select("#pages-menu #menu-statistics").size === 1) and
          (status(files) !== OK) and
          (contentAsString(files) must not(contain("menu-statistics"))) and
          (status(get(app, f.admin, s"/roundstat?contestId=$c")) !== OK) and
          (status(get(app, f.admin, s"/roundstat/${f.round.getId}")) !== OK)
      }
    }

    "show Statistics to the same people as a round's organizer views (canViewContestStats = canViewOrgInfo)" in {
      val (c, other) = (7L, 8L)
      val round = Round(None, 1, contestId = c)
      val cases = for {
        roles <- Seq(Set("jury"), Set("organizer"), Set("admin"), Set(User.ROOT_ROLE), Set(User.NO_ROLE),
          Set(User.BOARD_ROLE), Set.empty[String])
        contest <- Seq(Some(c), Some(other), None)
      } yield User("U", "u@example.com", None, roles, contestId = contest)
      forall(cases)(u =>
        (u.roles, u.contestId, u.canViewContestStats(c)) === ((u.roles, u.contestId, u.canViewOrgInfo(round))))
    }
  }
}
