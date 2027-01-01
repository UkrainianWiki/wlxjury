package controllers
package gallery.comments

import db.scalikejdbc._
import org.jsoup.Jsoup
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import testkit.{NavMenus, ScopedAppDbSpec}
import ua.org.wikimedia.wlx.jury._

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** The comments badge and the list's toggle of only the files with comments ([[RoundList.comments]],
  * `comments=1`): the files with a comment in the round's contest (any round's, any author's, as
  * the large view shows them), within what the viewer may already see; the toggle combined with
  * the tabs and kept by every URL of the list; a page's badges from one grouped query.
  */
class CommentsFilterSpec extends ScopedAppDbSpec {

  import CommentsFilterFixture.{fixture, list}

  private def get(app: Application, viewer: User, path: String): Future[Result] =
    route(app, FakeRequest(GET, path).withSession(Secured.UserName -> viewer.email).withCSRFToken).get

  "a round's gallery with the toggle" should {

    "list a juror's own commented files, the Comments menu on with its number, and badges on the tiles" in {
      testDbApp { app =>
        val f = fixture()
        val page =
          contentAsString(get(app, f.juror1, s"/gallery/round/${f.round.getId}/user/${f.juror1.getId}/page/1?comments=1"))
        val doc = Jsoup.parse(page)
        doc.select("#gallery-tiles > .wlx-tile").asScala.map(_.attr("data-page-id").toLong) === f.ps(1, 3, 5)
        // the menu on, its number the page's (its rendering: views.site.NavbarMenusViewSpec); "All files" drops the filter
        NavMenus.button(doc, "comments-menu") === Some("With comments 3")
        val on = NavMenus.current(doc, "comments-menu").get
        on.name === "Only with comments"
        on.count === Some(3)
        NavMenus.comments(doc).find(_.name == "All files").flatMap(_.href).get must not(contain("comments="))
        // each tile's comments' chip: the number shown, the words for screen readers
        doc.select("#gallery-tiles > .wlx-tile").asScala.map(t =>
          t.attr("data-page-id") -> t.select("a.wlx-chip-comments .wlx-chip-shown").text) ===
          Seq(f.p(1).toString -> "2", f.p(3).toString -> "1", f.p(5).toString -> "1")
        doc.selectFirst("#gallery-tiles a.wlx-chip-comments .visually-hidden").text === "2 comments: open the comments"
        // the Votes choices keep the filter, counting what they open: the choice's files with
        // comments (decision 2 = A of the round filters proposal v4; all the juror's files before)
        val selected = NavMenus.votes(doc).find(_.href.exists(_.contains("filter=selected"))).get
        selected.href.get must contain("comments=1")
        selected.count === Some(1)
        NavMenus.votes(doc).find(_.name == "All").flatMap(_.count) === Some(3)
        // and "Recent comments list", the comments report of the same files
        NavMenus.comments(doc).find(_.name == "Recent comments list").flatMap(_.href).get must
          startWith(s"/comments/round/${f.round.getId}/user/${f.juror1.getId}/page/1?scope=contest")
      }
    }

    "offer the Comments menu off with the choice's number of commented files" in {
      testDbApp { app =>
        val f = fixture()
        val doc = Jsoup.parse(contentAsString(
          get(app, f.juror1, s"/gallery/round/${f.round.getId}/user/${f.juror1.getId}/page/1?filter=selected")))
        doc.select("#gallery-tiles > .wlx-tile").asScala.map(_.attr("data-page-id").toLong) === f.ps(1, 2)
        NavMenus.button(doc, "comments-menu") === Some("Comments 1")
        NavMenus.current(doc, "comments-menu").map(_.name) === Some("All files")
        val on = NavMenus.comments(doc).find(_.name == "Only with comments").get
        on.count === Some(1)
        on.href.get must contain("comments=1")
        on.href.get must contain("filter=selected")
      }
    }

    "refuse a juror another juror's list, with the toggle as without [J-27]" in {
      testDbApp { app =>
        val f = fixture()
        val result = get(app, f.juror1, s"/gallery/round/${f.round.getId}/user/${f.juror2.getId}/page/1?comments=1")
        status(result) === FORBIDDEN
        contentAsString(result) must not(contain(s"File:Image${f.p(7)}.jpg"))
        status(get(app, f.juror1, s"/byrate/round/${f.round.getId}/user/0/page/1?comments=1")) === FORBIDDEN
      }
    }

    "show the organisers a juror's and all the jurors' commented files" in {
      testDbApp { app =>
        val f = fixture()
        def ids(path: String) = Jsoup.parse(contentAsString(get(app, f.organizer, path)))
        val juror2 = ids(s"/gallery/round/${f.round.getId}/user/${f.juror2.getId}/page/1?comments=1")
        juror2.select("#gallery-tiles > .wlx-tile").asScala.map(_.attr("data-page-id").toLong) === f.ps(5, 7)
        NavMenus.button(juror2, "comments-menu") === Some("With comments 2")
        val all = ids(s"/byrate/round/${f.round.getId}/user/0/page/1?comments=1")
        all.select(".wlx-tile").asScala.map(_.attr("data-page-id").toLong).sorted === f.ps(1, 3, 5, 7)
        // the by-rate tiles' comment chips, links to each file's large view at its comments in this
        // list, their words for screen readers saying so
        all.select(".wlx-tile a.wlx-chip-comments .visually-hidden").asScala.map(_.text).sorted ===
          Seq("1 comment: open the comments", "1 comment: open the comments", "1 comment: open the comments",
            "2 comments: open the comments")
        forall(all.select(".wlx-tile a.wlx-chip-comments").asScala) { chip =>
          chip.attr("href") must beMatching(
            s"/large/round/${f.round.getId}/user/0/pageid/${chip.closest(".wlx-tile").attr("data-page-id")}\\?.*comments=1.*#comments")
        }
        // all the jurors' votes: no count on the button (D5 of the navigation proposal v3), the items have it
        NavMenus.button(all, "comments-menu") === Some("With comments")
        NavMenus.current(all, "comments-menu").flatMap(_.count) === Some(4)
      }
    }
  }

  "the large view with the toggle" should {

    "link its neighbours, strip, vote and comment with the toggle, and show the comments' author and time" in {
      testDbApp { app =>
        val f = fixture()
        val doc = Jsoup.parse(contentAsString(
          get(app, f.juror1, s"/large/round/${f.round.getId}/user/${f.juror1.getId}/pageid/${f.p(3)}?comments=1")))
        val links = doc.select("a[href*=/large/]").asScala.map(_.attr("href"))
        links must not(beEmpty)
        forall(links)(_ must contain("comments=1"))
        doc.select(s"a[href*=/pageid/${f.p(1)}?]").size must be_>(0)
        doc.select(s"a[href*=/pageid/${f.p(5)}?]").size must be_>(0)
        doc.select(s"a[href*=/pageid/${f.p(2)}?], a[href*=/pageid/${f.p(4)}?]").size === 0
        doc.selectFirst("form#addComment").attr("action") must contain("comments=1")
        // the strip's file 5, with its comment chip: a link to its large view in this list at its
        // comments, beside the thumbnail's link (not in it)
        doc.select(".gallerybox .wlx-chip-comments .visually-hidden").asScala.map(_.text) === Seq(
          "1 comment: open the comments")
        val stripChip =
          doc.selectFirst("#large-next .thumb_small > .wlx-tile-foot > .wlx-tile-chips > a.wlx-chip-comments")
        stripChip.attr("href") must beMatching(
          s"/large/round/${f.round.getId}/user/${f.juror1.getId}/pageid/${f.p(5)}\\?.*comments=1.*#comments")
        stripChip.parents().asScala.filter(_.tagName == "a") must beEmpty
        // file 3's one comment: from the earlier round, its stored time (a zone id) read
        val comment = doc.selectFirst(".large-comments .msg")
        comment.selectFirst(".wlx-comment-meta strong").text === "Org"
        comment.selectFirst("time.wlx-comment-time").attr("datetime") === "2016-10-05T09:34:56Z"
        comment.selectFirst(".wlx-comment-body").text === "from the earlier round"
      }
    }

    "show a juror a comment from another round with its author, time and text, never that round's name or id" in {
      testDbApp { app =>
        val f = fixture()
        val path = s"/large/round/${f.round.getId}/user/${f.juror1.getId}/pageid/${f.p(3)}"
        val html = contentAsString(get(app, f.juror1, path))
        val comment = Jsoup.parse(html).selectFirst(".large-comments .msg")
        comment.selectFirst(".wlx-comment-meta strong").text === "Org"
        comment.selectFirst("time.wlx-comment-time").attr("datetime") === "2016-10-05T09:34:56Z"
        comment.selectFirst(".wlx-comment-body").text === "from the earlier round"
        comment.select(".wlx-comment-round").size === 0
        // the author and the time only: no round name, and no round id in its place
        comment.selectFirst(".wlx-comment-meta").text === "Org · 2016-10-05T09:34:56Z"
        html must not(contain("Pre-screening"))
        html must not(contain("Written in round"))
        // the large view's JSON has no comments at all
        val json = contentAsString(route(app,
          FakeRequest(GET, path).withSession(Secured.UserName -> f.juror1.email)
            .withHeaders("Accept" -> "application/json").withCSRFToken)
          .get)
        json must not(contain("Pre-screening"))
        json must not(contain("from the earlier round"))
      }
    }

    "show the organisers that round's name on its comments, in one juror's and all the jurors' large view" in {
      testDbApp { app =>
        val f = fixture()
        forall(Seq(f.juror1.getId, 0L)) { asUserId =>
          val doc = Jsoup.parse(contentAsString(
            get(app, f.organizer, s"/large/round/${f.round.getId}/user/$asUserId/pageid/${f.p(3)}")))
          doc.selectFirst(".large-comments .wlx-comment-round").text must contain("Pre-screening")
        }
      }
    }

    "show no round badge on this round's comments" in {
      testDbApp { app =>
        val f = fixture()
        val doc = Jsoup.parse(contentAsString(
          get(app, f.juror1, s"/large/round/${f.round.getId}/user/${f.juror1.getId}/pageid/${f.p(1)}")))
        doc.select(".large-comments .msg").asScala.map(_.selectFirst(".wlx-comment-body").text) === Seq("first",
          "second")
        doc.select(".large-comments .wlx-comment-round").size === 0
        doc.select(".large-comments time.wlx-comment-time").asScala.map(_.attr("datetime")) ===
          Seq("2026-11-12T12:05:00Z", "2026-11-12T12:05:00Z")
      }
    }

    "go back after a comment to the list it was made in: a juror's or all the jurors' for the organisers, the viewer's own for a juror" in {
      testDbApp { app =>
        val f = fixture()
        def commentFrom(viewer: User, l: RoundList, pageId: Long) = {
          val result = route(app,
            FakeRequest(POST, l.commentUrl(pageId))
              .withSession(Secured.UserName -> viewer.email)
              .withFormUrlEncodedBody("id" -> "0", "text" -> "a comment")
              .withCSRFToken)
            .get
          status(result) === SEE_OTHER
          redirectLocation(result).get
        }
        val fromJuror2 = commentFrom(f.organizer, list(f, f.juror2.getId), f.p(5))
        fromJuror2 must startWith(s"/large/round/${f.round.getId}/user/${f.juror2.getId}/pageid/${f.p(5)}?")
        fromJuror2 must contain("comments=1")
        val fromAll = commentFrom(f.organizer,
          list(f, 0, VoteFilter.Rate(1), ListOrder.Binary(BinaryOrder.Default),
            GalleryView.ByRate),
          f.p(7))
        fromAll must startWith(s"/large/round/${f.round.getId}/user/0/pageid/${f.p(7)}?")
        forall(Seq("module=byrate", "filter=selected", "comments=1"))(p => fromAll must contain(p))
        // a juror naming another juror's list: their comment on their own file is added, and they go
        // back to their own list, never the other's
        val juror = commentFrom(f.juror1, list(f, f.juror2.getId), f.p(5))
        juror must startWith(s"/large/round/${f.round.getId}/user/${f.juror1.getId}/pageid/${f.p(5)}?")
        CommentJdbc.findBySubjectAndContest(f.p(5), f.contest.getId).count(_.userId == f.juror1.getId) === 1
      }
    }

    "go on to the next commented file after a vote, keeping the toggle" in {
      testDbApp { app =>
        val f = fixture()
        val l = list(f, f.juror1.getId)
        // the vote form, its field naming the page's rating, the round's (every vote names it)
        val result = route(app,
          FakeRequest(POST, l.voteUrl(f.p(3), 1))
            .withSession(Secured.UserName -> f.juror1.email).withFormUrlEncodedBody(
              LargeViewController.RatesField -> f.round.rates.id.toString).withCSRFToken)
          .get
        status(result) === SEE_OTHER
        val location = redirectLocation(result).get
        location must contain(s"/pageid/${f.p(5)}")
        location must contain("comments=1")
      }
    }
  }

  /** The large view's link to its comments section (navigationButtons commentsLink): the tiles'
    * comment chip after the vote's summary, as many as the section shows, to its heading
    * (#comments); none without comments.
    */
  "the large view's comments link" should {

    /** The link's shown number, its words, its target, the summary's parts before it, and the
      * section's comments, of `viewer`'s large view `path`.
      */
    def linkOf(app: Application, viewer: User, path: String) = {
      val doc = Jsoup.parse(contentAsString(get(app, viewer, path)))
      // the side column's (the strip's thumbnails have their own: "the large view with the toggle")
      val links = doc.select(".wlx-large-summary a.wlx-chip-comments")
      val shown = links.asScala.map(_.selectFirst("span[aria-hidden=true]").text)
      val said = links.asScala.map(_.selectFirst(".visually-hidden").text)
      val summary = Option(doc.selectFirst(".wlx-large-summary")).toSeq
        .flatMap(_.children.asScala.map(_.className.split(" ").head))
      (links.asScala.map(_.attr("href")), shown, said, summary, doc.select(".large-comments .msg").size,
        doc.select(".large-comments h2#comments").size)
    }

    "show a juror the count their comments section shows, linking it, after their vote" in {
      testDbApp { app =>
        val f = fixture()
        val (hrefs, shown, said, summary, msgs, anchors) =
          linkOf(app, f.juror1, s"/large/round/${f.round.getId}/user/${f.juror1.getId}/pageid/${f.p(1)}")
        msgs === 2
        hrefs === Seq("#comments")
        anchors === 1
        shown === Seq(msgs.toString)
        said === Seq("2 comments: open the comments")
        summary.last === "badge"
        // file 3: one comment, from an earlier round, as its section shows
        val (_, shown3, said3, _, msgs3, _) =
          linkOf(app, f.juror1, s"/large/round/${f.round.getId}/user/${f.juror1.getId}/pageid/${f.p(3)}")
        (msgs3, shown3, said3) === ((1, Seq("1"), Seq("1 comment: open the comments")))
      }
    }

    "be absent for a file without comments" in {
      testDbApp { app =>
        val f = fixture()
        val (hrefs, _, _, _, msgs, anchors) =
          linkOf(app, f.juror1, s"/large/round/${f.round.getId}/user/${f.juror1.getId}/pageid/${f.p(4)}")
        msgs === 0
        anchors === 1 // the open round's comment box
        hrefs must beEmpty
      }
    }

    "follow the tally in the organisers' all-jurors view, and the vote in their view of one juror" in {
      testDbApp { app =>
        val f = fixture()
        val (hrefs, shown, said, summary, msgs, anchors) =
          linkOf(app, f.organizer, s"/large/round/${f.round.getId}/user/0/pageid/${f.p(1)}")
        (hrefs, shown, said, msgs, anchors) === ((Seq("#comments"), Seq("2"), Seq("2 comments: open the comments"), 2, 1))
        summary === Seq("wlx-large-tally", "badge")
        val (hrefs1, shown1, _, _, msgs1, _) =
          linkOf(app, f.organizer, s"/large/round/${f.round.getId}/user/${f.juror1.getId}/pageid/${f.p(3)}")
        (hrefs1, shown1, msgs1) === ((Seq("#comments"), Seq("1"), 1))
      }
    }
  }
}
