package controllers
package gallery.comments

import db.scalikejdbc._
import org.jsoup.Jsoup
import org.jsoup.nodes.{Document, Element}
import play.api.Application
import play.api.libs.json.Json
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import testkit.TestData
import testkit.Unique
import testkit.{CsvRows, NavMenus, ScopedAppDbSpec}
import ua.org.wikimedia.wlx.jury._

import java.io.StringReader
import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** The organisers' comments report ([[GalleryView.Comments]]) and its CSV
  * ([[GalleryView.CommentsCsv]]): for those who may view the round's organiser info only; the
  * list's files with a comment in its scope ([[CommentScope]]: this round's by default, or all the
  * contest's), each with those comments; the list's juror, filter, region and pager kept; ordered
  * by the list's own order or by the latest comment in the scope.
  */
class CommentsReportSpec extends ScopedAppDbSpec {

  import CommentsReportFixture.{EvilBody, EvilName, Fixture, fixture}

  private def get(app: Application, viewer: User, path: String, headers: (String, String)*): Future[Result] =
    route(app,
      FakeRequest(GET, path).withSession(Secured.UserName -> viewer.email).withHeaders(headers: _*)
        .withCSRFToken)
      .get

  private def page(app: Application, viewer: User, path: String): Document = {
    val result = get(app, viewer, path)
    status(result) aka path must_== OK
    Jsoup.parse(contentAsString(result))
  }

  private def rows(doc: Document): Seq[Long] =
    doc.select("article.wlx-comments-row").asScala.map(_.attr("data-page-id").toLong).toSeq

  /** The report's row of the file (its data-page-id), or null. */
  private def row(doc: Document, pageId: Long): Element =
    doc.selectFirst(s"article.wlx-comments-row[data-page-id=$pageId]")

  private def csvOf(app: Application, viewer: User, path: String): List[List[String]] = {
    val result = get(app, viewer, path)
    status(result) aka path must_== OK
    contentType(result) must beSome("text/csv")
    val text = contentAsString(result)(defaultAwaitTimeout, app.materializer)
    text must startWith("﻿")
    CsvRows(text)
  }

  private def path(f: Fixture, asUserId: Long, query: String = "") =
    s"/comments/round/${f.round.getId}/user/$asUserId/page/1$query"

  "the comments report's default order" should {

    "show it chosen in the order menu, its rows and every link by it, and an explicit order kept" in {
      testDbApp { app =>
        val f = fixture()
        val all = page(app, f.organizer, path(f, 0))
        val juror = page(app, f.organizer, path(f, f.juror1.getId, "?scope=contest"))
        val chosen = page(app, f.organizer, path(f, 0, "?sort=file"))
        (rows(all) === f.ps(4, 1, 7, 5)) and
          (all.select("#comments-report-order .dropdown-toggle").text must contain("Latest comment first")) and
          (all.select("#comments-report-order a.dropdown-item.active").text === "Latest comment first") and
          (all.selectFirst("#comments-report-csv").attr("href") must contain("sort=latest-comment")) and
          (all.selectFirst("h2 a").attr("href") must
            startWith(s"/large/round/${f.round.getId}/user/0/pageid/${f.p(4)}?module=comments&sort=latest-comment")) and
          (rows(juror) === f.ps(4, 5, 1, 3)) and
          (juror.select("#comments-report-order a.dropdown-item.active").text === "Latest comment first") and
          (rows(chosen) === f.ps(1, 5, 4, 7)) and
          (chosen.select("#comments-report-order a.dropdown-item.active").text must not(contain("Latest comment")))
      }
    }

    "open from the Comments menu and the round statistics by the latest comment, and leave it by the list's order" in {
      testDbApp { app =>
        val f = fixture()
        val r = f.round.getId
        val gallery = page(app, f.organizer, s"/gallery/round/$r/user/0/page/1?sort=approvals-only")
        // the Comments menu's list: all the contest's comments (D7 of the navigation proposal v3);
        // the view menu no longer lists the report
        val menuLink =
          gallery.selectFirst(s"#comments-menu a.dropdown-item[href^=/comments/round/$r/user/0/page/1]").attr("href")
        val viewMenu = gallery.select("ul.navbar-nav li.dropdown").asScala.filter(_.select("i.bi-filetype-csv").size > 0)
        val stat = page(app, f.organizer, s"/roundstat/$r")
        val report = page(app, f.organizer, path(f, 0))
        val back = report.selectFirst(s"a.dropdown-item[href^=/byrate/round/$r/user/0/page/1]").attr("href")
        (menuLink must endWith("?scope=contest&sort=latest-comment")) and
          (viewMenu.size === 1) and
          (viewMenu.head.select(s"a[href^=/comments/]").size === 0) and
          (stat.selectFirst("#round-comments-link a").attr("href") must endWith("sort=latest-comment")) and
          (back must endWith("sort=rate"))
      }
    }

    "open by the latest comment from every entry with a remembered yes/no order, and leave it by that order" in {
      testDbApp { app =>
        val f = fixture()
        val r = f.round.getId
        // choosing "approvals only" in all the jurors' gallery remembers it (RoundList.BinarySortCookie)
        val chosen = get(app, f.organizer, s"/gallery/round/$r/user/0/page/1?sort=approvals-only")
        status(chosen) must_== OK
        val remembered = cookies(chosen).get(RoundList.BinarySortCookie).toSeq
        def withRemembered(path: String): (Document, Option[String]) = {
          val result = route(app,
            FakeRequest(GET, path).withSession(Secured.UserName -> f.organizer.email)
              .withCookies(remembered: _*).withCSRFToken)
            .get
          status(result) aka path must_== OK
          (Jsoup.parse(contentAsString(result)), cookies(result).get(RoundList.BinarySortCookie).map(_.value))
        }
        def href(doc: Document, css: String): String = Option(doc.selectFirst(css)).fold("")(_.attr("href"))
        def sorts(doc: Document, css: String): List[String] =
          doc.select(css).asScala.map(_.attr("href")).toList.map(h => h.substring(h.indexOf("sort=") + 5))
        val (gallery, _) = withRemembered(s"/gallery/round/$r/user/0/page/1")
        val (stat, _) = withRemembered(s"/roundstat/$r")
        // the Comments menu's list has all the contest's comments, file 3's earlier one too
        val entries = Seq(
          ("comments menu", href(gallery, s"#comments-menu a.dropdown-item[href^=/comments/round/$r/user/0/page/1]"),
            f.ps(4, 5, 1, 7, 3)),
          ("round statistics", href(stat, "#round-comments-link a"), f.ps(4, 1, 7, 5)),
          ("no order", path(f, 0), f.ps(4, 1, 7, 5)))
        (remembered.map(_.value) === Seq(BinaryOrder.ApprovalsOnly.param)) and
          // the gallery without an order is in the remembered one
          (sorts(gallery, "a.dropdown-item.active") must contain("approvals-only")) and
          forall(entries) { case (entry, url, expected) =>
            val (doc, set) = withRemembered(url)
            (entry, url, rows(doc), doc.select("#comments-report-order .dropdown-toggle").text,
              sorts(doc, "#comments-report-order a.dropdown-item"),
              sorts(doc, "#comments-report-order a.dropdown-item.active"), set) ===
              ((entry, url, expected, "Order: Latest comment first",
                List("latest-comment", "approvals", "difference", "approvals-only", "file"), List("latest-comment"),
                None))
          } and
          (entries.take(2).map(_._2) must contain(endWith("sort=latest-comment")).forall) and {
            // leaving the report: the gallery's link by rate is in the remembered order again
            val (report, _) = withRemembered(path(f, 0))
            val back = href(report, s"a.dropdown-item[href^=/gallery/round/$r/user/0/page/1]")
            val (left, set) = withRemembered(back)
            (back must endWith("sort=rate")) and (set must beNone) and
              (sorts(left, "a.dropdown-item.active") must contain("approvals-only")) and
              (sorts(left, "a.dropdown-item.active") must not(contain(beEqualTo("rate"))))
          } and {
            // an order chosen in the report stays in it
            val (own, _) = withRemembered(path(f, 0, "?sort=difference"))
            sorts(own, "#comments-report-order a.dropdown-item.active") === List("difference")
          }
      }
    }

    "make the large view without an order move among the report's files by the latest comment" in {
      testDbApp { app =>
        val f = fixture()
        val doc = page(app, f.organizer, s"/large/round/${f.round.getId}/user/0/pageid/${f.p(4)}?module=comments")
        doc.select(
          s"a[href^='/large/round/${f.round.getId}/user/0/pageid/${f.p(1)}?module=comments&sort=latest-comment']").size must be_>(
          0)
      }
    }
  }

  "the comments report page" should {

    "show the organisers each file with its thumbnail, result and this round's comments" in {
      testDbApp { app =>
        val f = fixture()
        val doc = page(app, f.organizer, path(f, 0, "?sort=file"))
        rows(doc) === f.ps(1, 5, 4, 7)
        doc.selectFirst("#comments-report-count").text === "· 4 files, 5 comments"
        val one = row(doc, f.p(1))
        one.selectFirst("h2 a").text === s"File:Image${f.p(1)}.jpg"
        one.selectFirst("h2 a").attr("href") must startWith(s"/large/round/${f.round.getId}/user/0/pageid/${f.p(1)}?")
        one.selectFirst("h2 a").attr("href") must contain("module=comments")
        one.selectFirst("a.wlx-comments-thumb img").attr("src") must not(beEmpty[String])
        // all the jurors' tally: file 1 selected by juror 1
        one.selectFirst(".wlx-comments-result .wlx-approvals .visually-hidden").text must contain("1")
        // after the vote marks the comment chip: the row's own comments, a link to the file's large
        // view in this list at its comments, named where it goes
        val chip = one.selectFirst(".wlx-comments-result > a.wlx-chip-comments")
        chip.selectFirst("span[aria-hidden=true]").text === "2"
        chip.selectFirst(".visually-hidden").text === "2 comments: open the comments"
        chip.attr("title") === "2 comments: open the comments"
        chip.attr("href") === one.selectFirst("h2 a").attr("href") + "#comments"
        chip.previousElementSibling.hasClass("rate-stars") === true
        doc.select("article.wlx-comments-row").asScala.map(
          _.selectFirst("a.wlx-chip-comments span[aria-hidden=true]").text) ===
          Seq("2", "1", "1", "1")
        one.select(".msg .wlx-comment-body").asScala.map(_.text) === Seq("one, first", "one, second")
        one.select(".msg .wlx-comment-meta strong").asScala.map(_.text) === Seq("Juror 1", "Org")
        one.select(".msg time.wlx-comment-time").asScala.map(_.attr("datetime")) ===
          Seq("2026-11-12T12:05:00Z", "2026-11-12T12:05:00Z")
        doc.select(".wlx-comment-round").size === 0
        // the scope switch: this round pressed, all the rounds kept the list
        val scopes = doc.select("#comments-report-scope a").asScala
        scopes.map(_.hasClass("active")) === Seq(true, false)
        scopes.head.attr("aria-current") === "page"
        scopes(1).attr("href") must contain("scope=contest")
        // the order menu: the latest comment first, then the binary orders and file order
        doc.select("#comments-report-order a.dropdown-item").asScala.map(_.attr("href")).toList.map(h =>
          h.substring(h.indexOf("sort=") + 5)) === List("latest-comment", "approvals", "difference", "approvals-only",
          "file")
        doc.selectFirst("#comments-report-csv").attr("href") must startWith(
          s"/comments/round/${f.round.getId}/user/0/region/all/csv")
        // the Comments menu with the report current; in this round's scope its gallery can have
        // more files, so no count (the navigation proposal v3 §3)
        NavMenus.button(doc, "comments-menu") === Some("Comments list")
        NavMenus.comments(doc).map(i => (i.name, i.count, i.active)) ===
          Seq(("All files", None, false), ("Only with comments", None, false), ("Recent comments list", None, true))
        // the order menu sits in the navbar's order group, not in the report
        doc.select(".wlx-nav-order #comments-report-order").size === 1
        doc.select(".wlx-comments-report #comments-report-order, #comments-report-gallery").size === 0
      }
    }

    "show all the contest's comments in that scope, another round's with its name" in {
      testDbApp { app =>
        val f = fixture()
        val doc = page(app, f.organizer, path(f, 0, "?scope=contest&sort=latest-comment"))
        rows(doc) === f.ps(4, 5, 1, 7, 3)
        doc.selectFirst("#comments-report-count").text === "· 5 files, 7 comments"
        val five = row(doc, f.p(5)).select(".msg").asScala
        five.map(_.selectFirst(".wlx-comment-body").text) === Seq("five, this round", "five, earlier")
        five.map(_.select(".wlx-comment-round [aria-hidden=true]").text) === Seq("", "Round “Pre-screening”")
        five.map(_.select(".wlx-comment-round .visually-hidden").text) === Seq("", "Written in round “Pre-screening”")
        five.map(_.hasClass("wlx-comment-other-round")) === Seq(false, true)
        row(doc, f.p(3)).selectFirst("time.wlx-comment-time").attr(
          "datetime") === "2016-10-05T09:34:56Z"
        // the comment chip counts the row's comments in this scope, another round's included
        row(doc, f.p(5)).selectFirst("a.wlx-chip-comments").attr(
          "title") === "2 comments: open the comments"
        row(doc, f.p(5)).selectFirst("a.wlx-chip-comments").attr("href") must endWith("#comments")
        doc.select("#comments-report-scope a.active").text === "All rounds of the contest"
        doc.select("#comments-report-order .dropdown-toggle").text must contain("Latest comment first")
      }
    }

    "escape its authors and texts, keeping a text's line breaks" in {
      testDbApp { app =>
        val f = fixture()
        val html = contentAsString(get(app, f.organizer, path(f, 0)))
        val doc = Jsoup.parse(html)
        doc.select("img[onerror]").size === 0
        row(doc, f.p(4)).select("b").size === 0
        html must not(contain("<img src=x"))
        val msg = row(doc, f.p(4)).selectFirst(".msg")
        msg.selectFirst(".wlx-comment-meta strong").text === EvilName
        msg.selectFirst(".wlx-comment-body").wholeText === EvilBody
        // a time that can't be read: none shown
        msg.select("time").size === 0
      }
    }

    "show one juror's votes and comments, and the list's tab and region, paged" in {
      testDbApp { app =>
        val f = fixture()
        val juror2 = page(app, f.organizer, path(f, f.juror2.getId))
        // by the latest comment (by default): 7 (comment 4), then 5 (comment 1)
        rows(juror2) === f.ps(7, 5)
        // one juror's vote, not a tally: file 7 selected by juror 2
        row(juror2, f.p(7)).select(".wlx-comments-result .wlx-approvals").size === 0
        rows(page(app, f.organizer, path(f, 0, "?filter=selected&sort=file"))) === f.ps(1, 5, 7)
        // by the binary order (approvals, then rejections) when chosen
        rows(page(app, f.organizer, path(f, 0, "?filter=selected&sort=approvals"))) === f.ps(1, 7, 5)
        rows(page(app, f.organizer, s"/comments/round/${f.round.getId}/user/0/region/80/page/1?sort=file")) === f.ps(4,
          7)
        // the page with a file: a redirect to its page, scrolled to it
        val at =
          get(app, f.organizer,
            s"/comments/round/${f.round.getId}/user/0/region/all/pageid/${f.p(7)}?sort=latest-comment")
        status(at) === SEE_OTHER
        redirectLocation(at).get must startWith(s"/comments/round/${f.round.getId}/user/0/page/1?")
        redirectLocation(at).get must endWith(s"#file-${f.p(7)}")
      }
    }

    "say when no file has a comment in the scope" in {
      testDbApp { app =>
        val f = fixture()
        val doc = page(app, f.organizer, path(f, f.juror1.getId, "?filter=selected&scope=round"))
        // juror 1's selected: 1 (this round's comments), 2 (another contest's only)
        rows(doc) === f.ps(1)
        val empty = page(app, f.organizer, s"/comments/round/${f.earlier.getId}/user/0/page/1")
        rows(empty) === Nil
        empty.getElementById("comments-report-empty").text must contain("written in this round")
      }
    }

    "be open to the contest's admins and root too" in {
      testDbApp { app =>
        val f = fixture()
        val root = TestData.createAccount(User("root", Unique.email("root"), None, Set(User.ROOT_ROLE), Some("hash")))
        rows(page(app, f.admin, path(f, 0, "?sort=file"))) === f.ps(1, 5, 4, 7)
        rows(page(app, root, path(f, 0, "?sort=file"))) === f.ps(1, 5, 4, 7)
        csvOf(app, f.admin, s"/comments/round/${f.round.getId}/user/0/region/all/csv").size === 6
      }
    }
  }

  "the comments report's results" should {

    /** A rated round (5 stars) and a criteria round (10 stars, 2 criteria) of a contest, juror 1
      * and juror 2 on files 1 and 2, each file with a comment in each round. Rated: file 1 4 and 2
      * stars, file 2 5 and unrated. Criteria: file 1 8 + 6 by juror 1 (Σ 14, 7 a criterion) and
      * 6 + 9 by juror 2; file 2 5 + 5 by juror 1.
      */
    def results() = {
      val a = TestData.insertContest("WLE", 2026, "Ukraine")
      val rated = TestData.insertRound(Round(None, 1, Some("Rated"), contestId = a.getId, rates = Round.ratesById(5),
        active = true))
      val criteria =
        TestData.insertRound(Round(None, 2, Some("Criteria"), contestId = a.getId, rates = Round.ratesById(10),
          active = true, criterionIds = Seq(1L, 2L)))
      def user(name: String, role: String) =
        TestData.createAccount(
          User(name, Unique.email(name.toLowerCase.replace(" ", "")), None, Set(role), contestId = a.id))
      val Seq(juror1, juror2) = Seq("Juror 1", "Juror 2").map(user(_, "jury"))
      val organizer = user("Org", "organizer")
      val images = Unique.pageIds(2).map(id => Image(id, s"File:Image$id.jpg", None, None, 640, 480, Some(s"12-345-$id")))
      TestData.insertImages(images)
      for (r <- Seq(rated, criteria)) {
        TestData.addRoundUsers(r, Seq(juror1, juror2).map(j => RoundUser(r.getId, j.getId, "jury", active = true)))
        images.foreach(i => TestData.insertComment(1, "Org", r.getId, Some(a.getId), i.pageId, s"on ${i.pageId}"))
      }
      TestData.insertVotes(Seq(Vote(images(0), juror1, rated, 4), Vote(images(0), juror2, rated, 2),
        Vote(images(1), juror1, rated, 5), Vote(images(1), juror2, rated, 0)) ++
        (for (j <- Seq(juror1, juror2); i <- images) yield Vote(i, j, criteria, 0)))
      def rate(image: Image, juror: User, rates: (Long, Int)*): Unit = {
        val vote = VoteJdbc.findBy(image.pageId, juror.getId, criteria.getId).get
        rates.foreach { case (criterion, r) => CriteriaRate.updateRate(vote.getId, criterion, r) must beTrue }
      }
      rate(images(0), juror1, 1L -> 8, 2L -> 6)
      rate(images(0), juror2, 1L -> 6, 2L -> 9)
      rate(images(1), juror1, 1L -> 5, 2L -> 5)
      (rated, roundDao.findById(criteria.getId).get, juror1, organizer, images)
    }

    /** Each file's result in the report: its text and its stars' icons, by page id. */
    def reportResults(doc: Document): Map[Long, (String, Seq[String])] =
      doc.select("article.wlx-comments-row").asScala.map { row =>
        val stars = row.selectFirst(".wlx-comments-result .rate-stars")
        row.attr("data-page-id").toLong -> (stars.text, stars.select("i.wlx-star").asScala.map(_.className).toSeq)
      }.toMap

    /** The same of the by-rate view, the reference. */
    def byRateResults(doc: Document): Map[Long, (String, Seq[String])] =
      doc.select(".wlx-tile").asScala.map { box =>
        val stars = box.selectFirst(".rank-line .rate-stars")
        box.attr("data-page-id").toLong -> (stars.text, stars.select("i.wlx-star").asScala.map(_.className).toSeq)
      }.toMap

    "be the by-rate view's in a rated and a criteria round, of one juror and of all the jurors" in {
      testDbApp { app =>
        val (rated, criteria, juror1, organizer, images) = results()
        forall(Seq(rated, criteria)) { round =>
          forall(Seq(juror1.getId, 0L)) { asUserId =>
            val report = reportResults(page(app, organizer, s"/comments/round/${round.getId}/user/$asUserId/page/1"))
            val byRate = byRateResults(page(app, organizer, s"/byrate/round/${round.getId}/user/$asUserId/page/1"))
            report.keySet === images.map(_.pageId).toSet
            report aka s"round ${round.description}, user $asUserId" must_== byRate.view.filterKeys(report.keySet).toMap
          }
        }
        // juror 1's 8 + 6 of 10 stars in two criteria: 7 a criterion, Σ 14; never 14 stars
        val one =
          reportResults(page(app, organizer, s"/comments/round/${criteria.getId}/user/${juror1.getId}/page/1"))(
            images.head.pageId)
        one._1 must contain("Σ 14")
        one._1 must not(startWith("14"))
      }
    }
  }

  "the comments report's access" should {

    "be refused to a juror for another juror's and all the jurors' files, and the CSV, as a page or JSON; their own open" in {
      testDbApp { app =>
        val f = fixture()
        val paths = Seq(path(f, f.juror2.getId), path(f, 0), s"/query?module=comments&round=${f.round.getId}&user=0",
          s"/comments/round/${f.round.getId}/user/${f.juror1.getId}/region/all/csv",
          s"/comments/round/${f.round.getId}/user/${f.juror2.getId}/region/all/pageid/${f.p(7)}",
          s"/query?module=comments-csv&round=${f.round.getId}&user=${f.juror1.getId}")
        forall(paths) { p =>
          val result = get(app, f.juror1, p)
          status(result) aka p must_== FORBIDDEN
          val body = contentAsString(result)
          body must not(contain("one, second"))
          body must not(contain("seven"))
        }
        val json = get(app, f.juror1, path(f, f.juror2.getId), "X-Requested-With" -> "XMLHttpRequest")
        status(json) === FORBIDDEN
        (Json.parse(contentAsString(json)) \ "error").as[String] === "forbidden"
        (Json.parse(contentAsString(json)) \ "reference").as[String] must not(beEmpty[String])
        // their own list's report: all the contest's comments on their files (JurorCommentsReportSpec)
        forall(Seq(path(f, f.juror1.getId), s"/query?module=comments&round=${f.round.getId}&user=${f.juror1.getId}")) {
          p =>
            status(get(app, f.juror1, p)) aka p must_== OK
        }
        // the page with a file: to the report's page with it
        val at =
          get(app, f.juror1, s"/comments/round/${f.round.getId}/user/${f.juror1.getId}/region/all/pageid/${f.p(1)}")
        status(at) === SEE_OTHER
        redirectLocation(at).get must startWith(s"/comments/round/${f.round.getId}/user/${f.juror1.getId}/page/1")
        rows(page(app, f.juror1, path(f, f.juror1.getId))) === f.ps(4, 5, 1, 3)
      }
    }

    "be refused for another contest's round, to its organizers and admins" in {
      testDbApp { app =>
        val f = fixture()
        TestData.insertComment(1, "B", f.roundB.getId, Some(f.roundB.contestId), f.p(2), "secret of B")
        forall(Seq(f.organizer, f.admin)) { viewer =>
          forall(Seq(s"/comments/round/${f.roundB.getId}/user/0/page/1",
            s"/comments/round/${f.roundB.getId}/user/0/region/all/csv")) { p =>
            val result = get(app, viewer, p)
            status(result) aka p must_== FORBIDDEN
            contentAsString(result) must not(contain("secret of B"))
          }
        }
      }
    }

    "keep a juror's large view naming it in their own report, never another's, nor the CSV" in {
      testDbApp { app =>
        val f = fixture()
        val doc = page(app, f.juror1,
          s"/large/round/${f.round.getId}/user/${f.juror1.getId}/pageid/${f.p(1)}?module=comments&sort=latest-comment")
        doc.select("a[href*=module=comments]").size must be_>(0)
        doc.select("a[href*=/comments/round/]").asScala.map(_.attr("href")).forall(
          _.startsWith(s"/comments/round/${f.round.getId}/user/${f.juror1.getId}/")) must beTrue
        doc.select("a[href*=comments-csv], a[href*=/csv]").size === 0
        status(get(app, f.juror1,
          s"/large/round/${f.round.getId}/user/${f.juror2.getId}/pageid/${f.p(5)}?module=comments")) === FORBIDDEN
      }
    }

    "offer all the jurors' report in the Comments menu and round statistics to the organisers only, a juror only their own" in {
      testDbApp { app =>
        val f = fixture()
        val org = page(app, f.organizer, s"/byrate/round/${f.round.getId}/user/0/page/1")
        org.select(s"a[href^=/comments/round/${f.round.getId}/user/0/page/1]").size === 1
        val stat = page(app, f.organizer, s"/roundstat/${f.round.getId}")
        stat.selectFirst("#round-comments-link a").attr("href") must startWith(
          s"/comments/round/${f.round.getId}/user/0/page/1")
        // a juror's Comments menu: their own list's report only (D4 of the navigation proposal v3)
        val juror = page(app, f.juror1, s"/gallery/round/${f.round.getId}/user/${f.juror1.getId}/page/1")
        val reports = juror.select("a[href*=/comments/round/]").asScala.map(_.attr("href")).toList
        (reports must not(beEmpty)) and
          (reports must contain(startWith(s"/comments/round/${f.round.getId}/user/${f.juror1.getId}/page/1")).forall)
      }
    }
  }

  "the comments CSV" should {

    "have a row per comment in the scope, its file, author, time, round and text, formula-safe" in {
      testDbApp { app =>
        val f = fixture()
        val csv = csvOf(app, f.organizer, s"/comments/round/${f.round.getId}/user/0/region/all/csv?sort=latest-comment")
        csv.head === Csv.CommentHeader.toList
        csv.tail.map(r => (r.head, r(1), r(5), r(6))) === List(
          (s"File:Image${f.p(4)}.jpg", f.p(4).toString, "Round “Round 2”", "'" + EvilBody),
          (s"File:Image${f.p(1)}.jpg", f.p(1).toString, "Round “Round 2”", "one, first"),
          (s"File:Image${f.p(1)}.jpg", f.p(1).toString, "Round “Round 2”", "one, second"),
          (s"File:Image${f.p(7)}.jpg", f.p(7).toString, "Round “Round 2”", "seven"),
          (s"File:Image${f.p(5)}.jpg", f.p(5).toString, "Round “Round 2”", "five, this round"))
        val evil = csv(1)
        // as the contest files page links it (Global.commonsPageUrl)
        evil(2) === s"https://commons.wikimedia.org/wiki/File%3AImage${f.p(4)}.jpg"
        evil(3) === "'" + EvilName
        // a time that can't be read: as stored
        evil(4) === "not a time"
        csv(2)(4) === "2026-11-12T12:05:00Z"
      }
    }

    "follow the scope and the list's filters" in {
      testDbApp { app =>
        val f = fixture()
        val all =
          csvOf(app, f.organizer, s"/comments/round/${f.round.getId}/user/0/region/all/csv?scope=contest&sort=file")
        val r2 = "Round “Round 2”"
        val pre = "Round “Pre-screening”"
        all.tail.map(r => (r(1), r(5))) === List(f.p(1).toString -> r2, f.p(1).toString -> r2, f.p(3).toString -> pre,
          f.p(5).toString -> r2, f.p(5).toString -> pre, f.p(4).toString -> r2, f.p(7).toString -> r2)
        val juror2 = csvOf(app, f.organizer,
          s"/comments/round/${f.round.getId}/user/${f.juror2.getId}/region/80/csv?filter=selected")
        juror2.tail.map(_(1)) === List(f.p(7).toString)
      }
    }
  }

  "a comment from a round that no longer exists" should {

    "be marked \"a deleted round\", never by the round's id, on its badge, in the large view and in the CSV (#381)" in {
      testDbApp { app =>
        val f = fixture()
        val gone = 987654L
        sql"UPDATE comment SET round_id = $gone WHERE body = 'five, earlier' AND round_id = ${f.earlier.getId}".update()
        val doc = page(app, f.organizer, path(f, 0, "?scope=contest&sort=latest-comment"))
        val five = row(doc, f.p(5)).select(".msg").asScala
        val large =
          Jsoup.parse(contentAsString(get(app, f.organizer, s"/large/round/${f.round.getId}/user/0/pageid/${f.p(5)}")))
        val csv =
          csvOf(app, f.organizer, s"/comments/round/${f.round.getId}/user/0/region/all/csv?scope=contest&sort=file")
        (five.map(_.select(".wlx-comment-round [aria-hidden=true]").text) === Seq("", "a deleted round")) and
          (five.map(_.select(".wlx-comment-round").attr("title")) === Seq("", "Written in a deleted round")) and
          (five.map(_.select(".wlx-comment-round .visually-hidden").text) === Seq("", "Written in a deleted round")) and
          (large.select(".large-comments .wlx-comment-round [aria-hidden=true]").text === "a deleted round") and
          (csv.tail.filter(_(1) == f.p(5).toString).map(_(5)) === List("Round “Round 2”", "a deleted round")) and
          (doc.html must not(contain(gone.toString))) and (large.html must not(contain(gone.toString))) and
          (csv.flatten[String].exists(_.contains(gone.toString)) must beFalse)
      }
    }
  }
}
