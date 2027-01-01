package controllers
package gallery.comments

import db.scalikejdbc._
import org.jsoup.Jsoup
import org.jsoup.nodes.{Document, Element}
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import testkit.TestData
import testkit.Unique
import testkit.{CsvRows, NavMenus, ScopedAppDbSpec}
import ua.org.wikimedia.wlx.jury._

import java.io.StringReader
import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** The comments report's filter by author ([[RoundList.commenter]], `commenter=<user id>`): only
  * the files with a comment by that account in the scope, counted, ordered by the latest of
  * theirs and exported by it, combined with the list's juror, tab, region, scope and order, kept
  * by its links and the large view's neighbours; chosen in the navbar's "Comments by" menu, which
  * lists every author of the report's comments with the number the list filtered by them counts,
  * or by the funnel after each comment's author (the same link; on the filtered author's comments
  * filled and current, removing the filter); each comment's icon link to its author's one-juror gallery of the comment's round (a juror of it
  * the viewer may see); the organisers' only, as the report.
  */
class CommentsByPersonSpec extends ScopedAppDbSpec {

  import CommentsByPersonFixture.{EvilName, Fixture, fixture}

  private def get(app: Application, viewer: User, path: String, headers: (String, String)*): Future[Result] =
    route(app,
      FakeRequest(GET, path).withSession(Secured.UserName -> viewer.email).withHeaders(headers: _*)
        .withCSRFToken)
      .get

  private def page(app: Application, viewer: User, path: String, headers: (String, String)*): Document = {
    val result = get(app, viewer, path, headers: _*)
    status(result) aka path must_== OK
    Jsoup.parse(contentAsString(result))
  }

  private def rows(doc: Document): Seq[Long] =
    doc.select("article.wlx-comments-row").asScala.map(_.attr("data-page-id").toLong).toSeq

  /** The report's row of the file (its data-page-id), or null. */
  private def row(doc: Document, pageId: Long): Element =
    doc.selectFirst(s"article.wlx-comments-row[data-page-id=$pageId]")

  private def path(f: Fixture, asUserId: Long, query: String) =
    s"/comments/round/${f.round.getId}/user/$asUserId/page/1$query"

  /** A row's comments shown (not folded), and those folded under them, by their texts. */
  private def shown(row: Element): (Seq[String], Seq[String]) = {
    val folded = row.select("details.wlx-comments-others .wlx-comment-body").asScala.map(_.text).toSeq
    (row.select(".wlx-comment-body").asScala.map(_.text).toSeq.filterNot(folded.contains), folded)
  }

  /** The Comments menu's "Comments by" section's items: (name, count, href, current). */
  private def menu(doc: Document): Seq[(String, Int, String, Boolean)] =
    doc.select("#comments-menu .wlx-comments-by-item").asScala.map { a =>
      // the count shown (a person's in its pill: its number, aria-hidden, after their words for screen readers)
      val count = Option(a.selectFirst(".wlx-menu-count [aria-hidden=true]")).getOrElse(a.selectFirst(".wlx-menu-count"))
      (a.ownText.trim, count.text.toInt, a.attr("href"), a.attr("aria-current") == "true")
    }.toSeq

  /** The Comments button's text, as screen readers read it ("Comments list · Juror 1"). */
  private def menuButton(doc: Document): String = doc.selectFirst("#comments-menu > button").text

  /** The number of comments the report's heading counts ("· 3 files, 4 comments[ by …]"). */
  private def headingComments(doc: Document): Int =
    """, (\d+) comments?""".r.findFirstMatchIn(doc.selectFirst("#comments-report-count").text).map(
      _.group(1).toInt).getOrElse(-1)

  /** The comments a report shows unfolded: with the filter by author, theirs. */
  private def unfolded(doc: Document): Int =
    doc.select("article.wlx-comments-row .msg").asScala.count(_.parents.asScala.forall(_.tagName != "details"))

  /** The icon links after a comment's author: (kind, href, title, aria-label, text). */
  private def links(msg: Element): Seq[(String, String, String, String, String)] =
    msg.select("a.wlx-comment-author-link").asScala.map { a =>
      (if (a.hasClass("wlx-comment-filter-link")) "filter" else "gallery", a.attr("href"), a.attr("title"),
        a.attr("aria-label"), a.text)
    }.toSeq

  /** A comment's funnel after its author: (href, title, aria-label, current, filled, text). */
  private def funnel(msg: Element): Option[(String, String, String, Boolean, Boolean, String)] =
    Option(msg.selectFirst("a.wlx-comment-filter-link")).map { a =>
      (a.attr("href"), a.attr("title"), a.attr("aria-label"), a.attr("aria-current") == "true",
        a.hasClass("active") && a.select("i.bi-funnel-fill[aria-hidden=true]").size == 1 && a.select(
          "i.bi-funnel").isEmpty,
        a.text)
    }

  /** The Comments menu's "Comments by" item's link for a name ("Everyone" for everyone's). */
  private def menuHref(doc: Document, name: String): String = menu(doc).find(_._1 == name).map(_._3).get

  private def msgOf(doc: Document, body: String): Element =
    doc.select(".msg").asScala.find(_.selectFirst(".wlx-comment-body").text == body).get

  "the comments report page" should {

    "link each author with an account by icons: the filter, and their gallery of a round they are a juror of" in {
      testDbApp { app =>
        val f = fixture()
        val doc = page(app, f.organizer, path(f, 0, "?scope=contest"))
        val j1 = links(msgOf(doc, "j1 on one"))
        // the funnel (quick access to the Comments menu's "Comments by"), then the gallery
        j1.map(_._1) === Seq("filter", "gallery")
        j1(1)._2 === s"/gallery/round/${f.round.getId}/user/${f.juror1.getId}/page/1"
        // icons only: the words in title and aria-label
        forall(j1)(l => (l._5 === "") and (l._3 === l._4))
        j1.head._3 === "Show only Juror 1's comments"
        j1(1)._3 === "Gallery of juror Juror 1 in round “Round 2”"
        msgOf(doc, "j1 on one").select("a.wlx-comment-author-link i[aria-hidden=true]").size === 2
        // the funnel: outlined, not current, the list filtered by them with the scope and order kept,
        // the same link as their item in the Comments menu
        val (href, _, _, current, filled, _) = funnel(msgOf(doc, "j1 on one")).get
        current must beFalse
        filled must beFalse
        msgOf(doc, "j1 on one").select("a.wlx-comment-filter-link i.bi-funnel").size === 1
        href must startWith(s"/comments/round/${f.round.getId}/user/0/page/1?")
        forall(Seq(s"commenter=${f.juror1.getId}", "scope=contest", "sort=latest-comment"))(href must contain(_))
        href === menuHref(doc, "Juror 1")
        rows(page(app, f.organizer, href)) === f.ps(7, 1, 5)
        // every funnel the same link as its author's menu item, none current; no chip
        forall(Seq("j2 on seven" -> EvilName, "pre on three" -> "Pre", "org on one" -> "Org")) { case (body, name) =>
          funnel(msgOf(doc, body)).map(l => (l._1, l._4)) must_== Some((menuHref(doc, name), false))
        }
        doc.select(
          ".wlx-comment-filter-link.active, .bi-funnel-fill, .wlx-comment-filter-link[aria-current]").size === 0
        doc.select("#comments-report-commenter, .wlx-commenter-chip").size === 0
        // the author's name stays text
        msgOf(doc, "j1 on one").select(".wlx-comment-meta strong a").size === 0
        msgOf(doc, "j1 on one").selectFirst(".wlx-comment-meta strong").text === "Juror 1"
        // the pre-screener's gallery is the earlier round's, where they are a juror
        links(msgOf(doc, "pre on three")).filter(_._1 == "gallery").map(l => l._2 -> l._3) === Seq(
          s"/gallery/round/${f.earlier.getId}/user/${f.prescreener.getId}/page/1" -> "Gallery of juror Pre in round “Pre-screening”")
        // an organizer who commented: the funnel alone; a comment without an account: none
        links(msgOf(doc, "org on one")).map(l => (l._1, l._3)) === Seq("filter" -> "Show only Org's comments")
        links(msgOf(doc, "legacy on six")) === Nil
        msgOf(doc, "legacy on six").selectFirst(".wlx-comment-meta strong").text === "Legacy"
      }
    }

    "link no gallery of a round the viewer may not see, nor of one its author is no juror of" in {
      testDbApp { app =>
        val f = fixture()
        // a comment of contest A written in contest B's round, where juror 1 is a juror
        TestData.insertComment(f.juror1.getId, "Juror 1", f.roundB.getId, Some(f.contest.getId), f.p(2),
          "j1 in B's round")
        // juror 2 on a file of the earlier round, which they are no juror of
        TestData.insertComment(f.juror2.getId, "Juror 2", f.earlier.getId, Some(f.contest.getId), f.p(3), "j2 in pre")
        val doc = page(app, f.organizer, path(f, 0, "?scope=contest"))
        links(msgOf(doc, "j1 in B's round")).map(_._1) === Seq("filter")
        links(msgOf(doc, "j2 in pre")).map(_._1) === Seq("filter")
        doc.select(s"a[href^=/gallery/round/${f.roundB.getId}/]").size === 0
      }
    }

    "show the filter in the Comments by menu, their comments first and the others folded" in {
      testDbApp { app =>
        val f = fixture()
        // the organizer's second comment on file 1: three comments on two files, so the menu's
        // count (comments, not files) tells them apart
        TestData.insertComment(f.organizer.getId, "Org", f.round.getId, Some(f.contest.getId), f.p(1),
          "org again on one")
        val doc = page(app, f.organizer, path(f, 0, s"?scope=contest&filter=selected&commenter=${f.juror1.getId}"))
        // the selected files (1, 2, 5, 7) with a comment of juror 1's
        rows(doc) === f.ps(7, 1, 5)
        doc.selectFirst("#comments-report-count").text === "· 3 files, 3 comments by Juror 1"
        // the Comments menu's "Comments by" section (no menu of its own: the maintainer's decision
        // of 2026-11-15), after a divider and its header: the author current; the button naming
        // them after its words (cut short if long, whole in its title)
        doc.select("#commenters-menu").size === 0
        doc.select("#comments-menu .dropdown-header").asScala.map(_.text) === Seq("Comments by")
        doc.select("#comments-menu .dropdown-header").first.parent.previousElementSibling.select(
          "hr.dropdown-divider").size === 1
        menuButton(doc) === "Comments list · Juror 1"
        doc.selectFirst("#comments-menu > button").attr("title") === "Comments list · Juror 1"
        doc.select("#comments-menu > button .wlx-comments-by-name.wlx-truncate").text === "Juror 1"
        doc.select("#comments-menu > button > i.bi[aria-hidden=true]").size === 1
        val items = menu(doc)
        items.filter(_._4).map(_._1) === Seq("Juror 1")
        doc.select("#comments-menu .wlx-comments-by-item.active").size === 1
        // a group named by its header; its current item aria-current="true", the menu's own list
        // item the one "page" (one page, one current page)
        doc.select(
          "#comments-menu [role=group][aria-labelledby=comments-by-header] > ul > li > .wlx-comments-by-item").size === items.size
        doc.select("#comments-menu [aria-current=page]").asScala.map(_.text) === Seq("Recent comments list")
        doc.select("#comments-menu .wlx-comments-by-item[aria-current]").asScala.map(_.attr("aria-current")) === Seq(
          "true")
        // each item's text as read: everyone's the words and the count; a person's (a name may end
        // in digits) the name, a comma and their comments in words ("Juror 1, 3 comments", not
        // "Juror 13"), shown as a pill of its own (snippets/count `spoken`)
        def read(e: Element) = { val c = e.clone(); c.select("[aria-hidden=true]").remove(); c.text }
        doc.select("#comments-menu .wlx-comments-by-item").asScala.map(read).toSeq ===
          items.zipWithIndex.map { case ((name, n, _, _), i) =>
            if (i == 0) s"$name $n" else s"$name, $n ${if (n == 1) "comment" else "comments"}"
          }
        items.find(_._1 == "Org").map(_._2) === Some(3)
        doc.select("#comments-menu .wlx-comments-by-item").asScala.drop(1).forall(
          _.select("> .wlx-menu-count.wlx-count-pill").size == 1) must beTrue
        // the menu's own states: the list current, as before
        NavMenus.comments(doc).map(i => (i.name, i.active)) ===
          Seq(("All files", false), ("Only with comments", false), ("Recent comments list", true))
        // everyone's: the filter removed, the scope, votes choice and order kept
        val everyone = items.head
        everyone._1 === "Everyone"
        everyone._3 must not(contain("commenter="))
        forall(Seq("scope=contest", "filter=selected", "sort=latest-comment"))(everyone._3 must contain(_))
        // the latest comment first: the organizer's second on file 1 (written above), then 5 and 7
        rows(page(app, f.organizer, everyone._3)) === f.ps(1, 5, 7)
        // juror 1's comments shown, the others folded under them, each in the order written
        shown(row(doc, f.p(7))) === ((Seq("j1 on seven"), Seq("j2 on seven")))
        shown(row(doc, f.p(5))) === ((Seq("j1 on five"), Seq("pre on five", "org on five")))
        row(doc, f.p(5)).selectFirst(
          "details.wlx-comments-others summary").text === "2 other comments on this file"
        row(doc, f.p(5)).select("details[open]").size === 0
        // no chip: the menu and its button show the filter
        doc.select("#comments-report-commenter, .wlx-commenter-chip").size === 0
        // juror 1's funnels: filled and current, named for what they do, linking the list without
        // the filter, as the menu's "Everyone" (its scope, votes choice and order kept)
        val j1Funnels = Seq("j1 on seven", "j1 on one", "j1 on five").map(b => funnel(msgOf(doc, b)).get)
        forall(j1Funnels) { case (href, title, label, current, filled, text) =>
          (current must beTrue) and (filled must beTrue) and (text === "") and
            (title === "Show all authors' comments") and (label === title) and (href === everyone._3)
        }
        doc.select("a.wlx-comment-filter-link.active").size === 3
        doc.select("a.wlx-comment-filter-link[aria-current=true]").size === 3
        // the menu agrees: juror 1's item is the current one, "Everyone" the funnels' link
        items.find(_._4).map(_._1) === Some("Juror 1")
        // another author's funnel (folded under theirs) switches to them, as their menu item (named
        // by the comment's own signature, beside it; the menu by their latest comment's)
        funnel(msgOf(doc, "j2 on seven")).map(l => (l._1, l._2, l._4, l._5)) ===
          Some((menuHref(doc, EvilName), "Show only Juror 2's comments", false, false))
        funnel(msgOf(doc, "org on five")).map(_._1) === Some(menuHref(doc, "Org"))
        menu(page(app, f.organizer, funnel(msgOf(doc, "j2 on seven")).get._1)).find(_._4).map(_._1) === Some(EvilName)
        // the order and scope menus, the CSV, the region menu and the files' large views keep it
        forall(Seq("#comments-report-order a", "#comments-report-scope a", "#comments-report-csv",
          "article.wlx-comments-row h2 a")) { sel =>
          forall(doc.select(sel).asScala.map(_.attr("href")))(_ must contain(s"commenter=${f.juror1.getId}"))
        }
        // without the filter: everyone current, nothing folded
        val plain = page(app, f.organizer, path(f, 0, "?scope=contest"))
        // on everyone's: the button's words alone
        menuButton(plain) must startWith("Comments list")
        plain.select("#comments-menu > button .wlx-comments-by-name").size === 0
        // the comments list's results bar marked, for its tighter compact form (main.css), the gallery's not
        plain.select("nav.navbar.wlx-nav-results.wlx-nav-comments").size === 1
        page(app, f.organizer, s"/gallery/round/${f.round.getId}/user/0/page/1").select(
          "nav.navbar.wlx-nav-comments").size === 0
        menu(plain).filter(_._4).map(_._1) === Seq("Everyone")
        plain.select("details.wlx-comments-others").size === 0
        // unfiltered: no funnel current
        plain.select(
          "a.wlx-comment-filter-link.active, a.wlx-comment-filter-link[aria-current], .bi-funnel-fill").size === 0
      }
    }

    "list every author in the menu with the number the list filtered by them counts, the most first" in {
      testDbApp { app =>
        val f = fixture()
        val urls = Seq(path(f, 0, ""), path(f, 0, "?scope=contest"), path(f, 0, "?scope=contest&filter=selected"),
          path(f, 0, "?filter=rejected"), path(f, f.juror2.getId, ""),
          s"/comments/round/${f.round.getId}/user/0/region/80/page/1?scope=contest")
        forall(urls) { url =>
          val doc = page(app, f.organizer, url)
          val items = menu(doc)
          // everyone's: all the report's comments, a comment without an account included
          (items.head._2 aka s"$url everyone" must_== headingComments(doc)) and
            // each author: what the list filtered by them counts and shows, the most first, then by name
            forall(items.tail) { case (name, n, href, _) =>
              val filtered = page(app, f.organizer, href)
              (headingComments(filtered) aka s"$url $name" must_== n) and
                (unfolded(filtered) aka s"$url $name shown" must_== n) and
                (menu(filtered).find(_._4).map(_._1) must_== Some(name))
            } and
            (items.tail.map(i => (-i._2, i._1.toLowerCase)) must_== items.tail.map(i =>
              (-i._2, i._1.toLowerCase)).sorted)
        }
        // this round's: juror 1 (3), juror 2 (2, under their latest comment's name), the organizer,
        // who has no files of their own (2); not the pre-screener (theirs are the earlier
        // round's); the comment without an account in everyone's only
        menu(page(app, f.organizer, path(f, 0, ""))).map(i => (i._1, i._2)) ===
          Seq("Everyone" -> 8, "Juror 1" -> 3, EvilName -> 2, "Org" -> 2)
        // all the contest's: the pre-screener too
        menu(page(app, f.organizer, path(f, 0, "?scope=contest"))).map(i => (i._1, i._2)) ===
          Seq("Everyone" -> 10, "Juror 1" -> 3, EvilName -> 2, "Org" -> 2, "Pre" -> 2)
        // juror 2's list (files 5-8): every author's comments on them
        menu(page(app, f.organizer, path(f, f.juror2.getId, ""))).map(i => (i._1, i._2)) ===
          Seq("Everyone" -> 5, "Juror 1" -> 2, EvilName -> 1, "Org" -> 1)
      }
    }

    "escape the author's name in the menu and the links' titles" in {
      testDbApp { app =>
        val f = fixture()
        val html = contentAsString(get(app, f.organizer, path(f, 0, s"?commenter=${f.juror2.getId}")))
        html must not(contain("<b>x</b>"))
        val doc = Jsoup.parse(html)
        doc.select("#comments-menu b").size === 0
        // juror 2's latest comment is signed with it
        menuButton(doc) === s"Comments list · $EvilName"
        doc.selectFirst("#comments-menu > button").attr("title") === s"Comments list · $EvilName"
        menu(doc).filter(_._4).map(_._1) === Seq(EvilName)
        val evil = msgOf(page(app, f.organizer, path(f, 0, "")), "j2 on four")
        evil.selectFirst("a.wlx-comment-gallery-link").attr(
          "title") === s"Gallery of juror $EvilName in round “Round 2”"
        funnel(evil).map(l => (l._2, l._3)) === Some(
          (s"Show only $EvilName's comments", s"Show only $EvilName's comments"))
        evil.select(".wlx-comment-meta b").size === 0
      }
    }

    "say in the page's language what the menu and the icons do" in {
      testDbApp { app =>
        val f = fixture()
        val doc = page(app, f.organizer, path(f, 0, s"?commenter=${f.juror1.getId}"), "Accept-Language" -> "uk")
        menuButton(doc) === "Список коментарів · Juror 1"
        doc.select("#comments-menu .dropdown-header").text === "Коментарі від"
        menu(doc).head._1 === "Усіх"
        menuButton(page(app, f.organizer, path(f, 0, ""), "Accept-Language" -> "uk")) must startWith("Список коментарів")
        doc.selectFirst("#comments-report-count").text === "· 3 файли, 3 коментарі, автор: Juror 1"
        val msg = msgOf(doc, "j2 on seven")
        links(msg).map(l => (l._3, l._4, l._5)) === Seq(
          ("Показати лише коментарі автора Juror 2", "Показати лише коментарі автора Juror 2", ""),
          ("Галерея члена журі Juror 2 у раунді «Round 2»", "Галерея члена журі Juror 2 у раунді «Round 2»", ""))
        funnel(msgOf(doc, "j1 on seven")).map(l => (l._2, l._3)) ===
          Some(("Показати коментарі всіх авторів", "Показати коментарі всіх авторів"))
        row(doc, f.p(7)).selectFirst("details summary").text === "Ще 1 коментар до цього файлу"
      }
    }

    "say when the author has no comment in the scope, naming them, or the account without one" in {
      testDbApp { app =>
        val f = fixture()
        val pre = page(app, f.organizer, path(f, 0, s"?commenter=${f.prescreener.getId}"))
        rows(pre) === Nil
        pre.selectFirst("#comments-report-empty").text ===
          "No file in this list has a comment by Pre written in this round."
        // still named in the menu, current, with none here
        menuButton(pre) === "Comments list · Pre"
        menu(pre).filter(_._4).map(i => (i._1, i._2)) === Seq("Pre" -> 0)
        // an account with no comment in the contest: never named from the users table (999999: no account; the
        // database assigns ids from 1,000,000)
        val unknown = page(app, f.organizer, path(f, 0, "?scope=contest&commenter=999999"))
        menuButton(unknown) === "Comments list · account #999999"
        unknown.selectFirst("#comments-report-empty").text must contain("in this contest")
        // a real account of contest B, whose comments are all B's: not named from the users table
        val other = TestData.createAccount(User("Other Person", Unique.email("other"), None, Set("jury"),
          contestId = Some(f.roundB.contestId)))
        TestData.insertComment(other.getId, "Other Person", f.roundB.getId, Some(f.roundB.contestId), f.p(2),
          "only in B")
        val html = contentAsString(get(app, f.organizer, path(f, 0, s"?scope=contest&commenter=${other.getId}")))
        menuButton(Jsoup.parse(html)) === s"Comments list · account #${other.getId}"
        html must not(contain("Other Person"))
        html must not(contain("only in B"))
      }
    }

    "make the large view opened from it move among the filtered files" in {
      testDbApp { app =>
        val f = fixture()
        val doc = page(app, f.organizer,
          s"/large/round/${f.round.getId}/user/0/pageid/${f.p(1)}?module=comments&commenter=${f.juror1.getId}")
        val large = doc.select(s"a[href^=/large/round/${f.round.getId}/]").asScala.map(_.attr("href")).toSeq
        large must not(beEmpty)
        forall(large)(_ must contain(s"commenter=${f.juror1.getId}"))
        // the files around 1 are 7 and 5, never another author's only (4, 6)
        large.exists(_.contains(s"/pageid/${f.p(7)}")) must beTrue
        large.exists(_.contains(s"/pageid/${f.p(5)}")) must beTrue
        large.exists(h => h.contains(s"/pageid/${f.p(4)}?") || h.contains(s"/pageid/${f.p(6)}?")) must beFalse
      }
    }
  }

  "the filter's access" should {

    "be the organisers': refused to a juror with all the jurors' report and the CSV, ignored in their own report, gallery and large view" in {
      testDbApp { app =>
        val f = fixture()
        forall(Seq(path(f, 0, s"?commenter=${f.juror2.getId}"),
          s"/comments/round/${f.round.getId}/user/${f.juror1.getId}/region/all/csv?commenter=${f.juror1.getId}")) { p =>
          val result = get(app, f.juror1, p)
          status(result) aka p must_== FORBIDDEN
          contentAsString(result) must not(contain("j2 on seven"))
        }
        // their own report: the filter ignored, no "Comments by" menu, no filter links
        val own = page(app, f.juror1, path(f, f.juror1.getId, s"?commenter=${f.juror1.getId}"))
        own.select(
          "#commenters-menu, #comments-by-header, .wlx-comments-by-item, .wlx-comments-by-name, #comments-report-commenter, .wlx-comment-filter-link, .bi-funnel, .bi-funnel-fill, a[href*=commenter=]").size === 0
        // nor without the parameter: jurors never get funnels
        val ownPlain = page(app, f.juror1, path(f, f.juror1.getId, ""))
        ownPlain.select(".wlx-comment-author-link").size === 0
        ownPlain.select(".wlx-comment-filter-link, .bi-funnel, .bi-funnel-fill, a[href*=commenter=]").size === 0
        val gallery = page(app, f.juror1,
          s"/gallery/round/${f.round.getId}/user/${f.juror1.getId}/page/1?commenter=${f.juror2.getId}")
        gallery.select("a[href*=commenter=]").size === 0
        val large = page(app, f.juror1,
          s"/large/round/${f.round.getId}/user/${f.juror1.getId}/pageid/${f.p(1)}?module=comments&commenter=${f.juror2.getId}")
        large.select("a[href*=commenter=]").size === 0
        large.select("a[href*=/comments/]").asScala.forall(
          _.attr("href").startsWith(s"/comments/round/${f.round.getId}/user/${f.juror1.getId}/")) must beTrue
      }
    }
  }

  "the comments CSV filtered by an author" should {

    "have their comments only, in the report's order" in {
      testDbApp { app =>
        val f = fixture()
        val result = get(app, f.organizer,
          s"/comments/round/${f.round.getId}/user/0/region/all/csv?scope=contest&commenter=${f.juror1.getId}")
        status(result) === OK
        val csv = CsvRows(contentAsString(result)(defaultAwaitTimeout, app.materializer))
        csv.tail.map(r => (r(1), r(3), r(6))) === List(
          (f.p(7).toString, "Juror 1", "j1 on seven"), (f.p(1).toString, "Juror 1", "j1 on one"),
          (f.p(5).toString, "Juror 1", "j1 on five"))
      }
    }
  }
}
