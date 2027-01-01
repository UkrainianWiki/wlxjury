package controllers
package gallery.votes

import db.scalikejdbc._
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.specs2.matcher.ThrownExpectations
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import testkit.ScopedAppDbSpec
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury.Vote

import java.util.regex.Pattern
import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** A juror's gallery by vote time ([[ListOrder.LatestVote]], [[ListOrder.OldestVote]], V97's
  * `vote.voted_at`): the timed votes by their time, the untimed ones (voted before V97) older than
  * any timed one, the unrated last, ties in file order; the same order on every page, in the
  * large view's places and through the router; the order menu's entries per tab. Thrown
  * expectations: the helpers' status checks count.
  */
class VoteTimeOrderSpec extends ScopedAppDbSpec with ThrownExpectations {

  import VoteTimeOrderFixture.{Fixture, binaryRates, fixture, starRates, time}

  "a juror's gallery page" should {

    def get(path: String, f: Fixture)(implicit app: Application): Future[Result] =
      route(app,
        FakeRequest(GET, path).withSession(Secured.UserName -> f.juror.email)
          .withHeaders(ACCEPT -> "text/html").withCSRFToken)
        .get

    def page(path: String, f: Fixture)(implicit app: Application): String = {
      val result = get(path, f)
      status(result) === OK
      contentAsString(result)
    }

    def tiles(page: String): List[Long] =
      """class="wlx-tile [^"]*" data-page-id="(\d+)"""".r.findAllMatchIn(page).map(
        _.group(1).toLong).toList

    /** The order menu's entries, and the one shown chosen; or the fixed text in its place. */
    def menu(html: String): (List[String], String) = {
      val nav = Jsoup.parse(html).select("nav")
      val items = nav.select("a.dropdown-item[href*=sort=]").asScala.filter(_.attr("href").contains("/gallery/"))
        .map(_.text).toList.filter(t =>
          Set("In file order", "By my rating", "By rating", "Newest votes first", "Oldest votes first")(t))
      val active = nav.select("a.dropdown-item.active[href*=sort=]").asScala.map(_.text)
        .find(t => items.contains(t)).getOrElse(nav.select("span.gallery-order-fixed").text)
      (items, active)
    }

    def gallery(f: Fixture, query: String) = s"/gallery/round/${f.round.getId}/user/${f.juror.getId}/page/1$query"

    "list the files by vote time, and offer the orders each tab has" in {
      testDbApp { implicit app =>
        val f = fixture(Round.binaryRound, binaryRates)
        val all = Seq("In file order", "By my rating", "Newest votes first", "Oldest votes first")
        val oneRate = Seq("In file order", "Newest votes first", "Oldest votes first")
        (tiles(page(gallery(f, "?sort=latest-vote"), f)) === f.ps(1, 5, 8, 3, 4, 7, 2, 6)) and
          (tiles(page(gallery(f, "?sort=oldest-vote"), f)) === f.ps(4, 7, 3, 8, 1, 5, 2, 6)) and
          (menu(page(gallery(f, "?sort=latest-vote"), f)) === ((all, "Newest votes first"))) and
          (menu(page(gallery(f, "?filter=selected&sort=oldest-vote"), f)) === ((oneRate, "Oldest votes first"))) and
          (menu(page(gallery(f, "?filter=rejected&sort=rate"), f)) === ((oneRate, "In file order"))) and
          (menu(page(gallery(f, "?filter=unrated&sort=latest-vote"), f)) === ((Nil, "In file order"))) and
          // the older values still work
          (tiles(page(gallery(f, "?sort=rate"), f)).take(4) === f.ps(1, 3, 4, 8)) and
          (menu(page(gallery(f, "?sort=file"), f)) === ((all, "In file order")))
      }
    }

    "remember the order by vote time" in {
      testDbApp { implicit app =>
        val f = fixture(Round.ratesById(5), starRates)
        cookies(get(gallery(f, "?sort=latest-vote"), f)).get(RoundList.SortCookie).map(_.value) === Some("latest-vote")
      }
    }

    /** Another juror of the round, voting on every file at other times (2 and 6 their latest), and
      * an organiser of the contest.
      */
    def others(f: Fixture): (User, User) = {
      val other =
        TestData.createAccount(User("Other", Unique.email("other"), None, Set("jury"), contestId = f.contest.id))
      TestData.addRoundUsers(f.round, Seq(RoundUser(f.round.getId, other.getId, "jury", active = true)))
      TestData.insertVotes((1 to 8).map(p =>
        Vote(f.p(p), other.getId, f.round.getId, if (p % 2 == 0) 1 else -1,
          votedAt = time(if (p == 2) 59 else if (p == 6) 58 else p))))
      val organizer =
        TestData.createAccount(User("Organizer", Unique.email("org"), None, Set("organizer"), contestId = f.contest.id))
      (other, organizer)
    }

    def getAs(path: String, viewer: User)(implicit app: Application): Future[Result] =
      route(app,
        FakeRequest(GET, path).withSession(Secured.UserName -> viewer.email)
          .withHeaders(ACCEPT -> "text/html").withCSRFToken)
        .get

    "order one juror's votes viewed by an organiser by that juror's vote times, with By rating" in {
      testDbApp { implicit app =>
        val f = fixture(Round.binaryRound, binaryRates)
        val (_, organizer) = others(f)
        def html(query: String) = {
          val result = getAs(gallery(f, query), organizer)
          status(result) === OK
          contentAsString(result)
        }
        val all = List("In file order", "By rating", "Newest votes first", "Oldest votes first")
        val oneRate = List("In file order", "Newest votes first", "Oldest votes first")
        (tiles(html("?sort=latest-vote")) === f.ps(1, 5, 8, 3, 4, 7, 2, 6)) and
          (tiles(html("?sort=oldest-vote")) === f.ps(4, 7, 3, 8, 1, 5, 2, 6)) and
          (menu(html("?sort=latest-vote")) === ((all, "Newest votes first"))) and
          (menu(html("?sort=rate")) === ((all, "By rating"))) and
          (html("?sort=rate") must not(contain("By my rating"))) and
          (menu(html("?filter=selected&sort=oldest-vote")) === ((oneRate, "Oldest votes first"))) and
          (tiles(html("?filter=selected&sort=oldest-vote")) === f.ps(4, 3, 8, 1)) and
          (menu(html("?filter=unrated&sort=latest-vote")) === ((Nil, "In file order"))) and
          // the menu's links stay in that juror's list
          (Jsoup.parse(html("?sort=file")).select("a.dropdown-item[href*=sort=latest-vote]").asScala.map(_.attr("href"))
            .filter(_.startsWith("/gallery/")) === Seq(gallery(f, "?sort=latest-vote")))
      }
    }

    "not let a juror see another juror's votes by naming an order" in {
      testDbApp { implicit app =>
        val f = fixture(Round.binaryRound, binaryRates)
        val (other, _) = others(f)
        val path = s"/gallery/round/${f.round.getId}/user/${other.getId}/page/1"
        val plain = getAs(path, f.juror)
        val ordered = getAs(path + "?sort=latest-vote", f.juror)
        (status(plain) must not(beEqualTo(OK))) and (status(ordered) === status(plain)) and
          (contentAsString(ordered) must not(contain("class=\"wlx-tile ")))
      }
    }

    "refuse an organiser of another contest, and a non-juror of the round, as without the order" in {
      testDbApp { implicit app =>
        val f = fixture(Round.binaryRound, binaryRates)
        val (_, organizer) = others(f)
        val elsewhere = TestData.insertContest("Wiki Loves Earth", 2026, "Ukraine")
        val stranger =
          TestData.createAccount(
            User("Stranger", Unique.email("stranger"), None, Set("organizer"), contestId = elsewhere.id))
        // a juror of the contest, not of the round
        val outsider =
          TestData.createAccount(User("Outsider", Unique.email("outsider"), None, Set("jury"), contestId = f.contest.id))
        def both(viewer: User, asUser: Long) = {
          val path = s"/gallery/round/${f.round.getId}/user/$asUser/page/1"
          val plain = getAs(path, viewer)
          val ordered = getAs(path + "?sort=latest-vote", viewer)
          (status(plain), status(ordered), contentAsString(ordered).contains("class=\"wlx-tile "))
        }
        val (strangerPlain, strangerOrdered, strangerFiles) = both(stranger, f.juror.getId)
        val (outsiderPlain, outsiderOrdered, outsiderFiles) = both(organizer, outsider.getId)
        val (selfPlain, selfOrdered, selfFiles) = both(f.juror, outsider.getId)
        (strangerPlain must not(
          beEqualTo(OK))) and (strangerOrdered === strangerPlain) and (strangerFiles must beFalse) and
          (outsiderPlain === NOT_FOUND) and (outsiderOrdered === outsiderPlain) and (outsiderFiles must beFalse) and
          (selfPlain must not(beEqualTo(OK))) and (selfOrdered === selfPlain) and (selfFiles must beFalse)
      }
    }

    "leave all the jurors' votes together without an order by vote time" in {
      testDbApp { implicit app =>
        val f = fixture(Round.binaryRound, binaryRates)
        val (_, organizer) = others(f)
        def html(query: String) = {
          val result = getAs(s"/byrate/round/${f.round.getId}/user/0/page/1$query", organizer)
          status(result) === OK
          contentAsString(result)
        }
        val byTime = html("?sort=latest-vote")
        (tiles(byTime) === tiles(html(""))) and
          (byTime must not(contain("Newest votes first"))) and (byTime must not(contain("By rating<")))
      }
    }

    def iso(seconds: Int): String = time(seconds).get.toInstant.toString

    /** Each binary gallery tile's vote chip, in the page's order: its mark ("✓", "✗"), its time's value after a space;
      * "" for none.
      */
    def voteChips(
        html: String): List[String] = Jsoup.parse(html).select("#gallery-tiles > .wlx-tile").asScala.map { t =>
      Option(t.selectFirst(".wlx-tile-chips > .wlx-chip-vote")).fold("") { c =>
        (if (c.select(".bi-check-lg").size == 1) "✓" else "✗") +
          Option(c.selectFirst(".wlx-chip-shown time")).fold("")(" " + _.attr("datetime"))
      }
    }.toList

    "show the vote times on the tiles only in an order by vote time, a vote without one its mark alone" in {
      testDbApp { implicit app =>
        val f = fixture(Round.binaryRound, binaryRates)
        val byTime = page(gallery(f, "?sort=latest-vote"), f)
        // latest first: 1, 5, 8, 3 timed, 4 and 7 untimed (their marks alone), the unrated 2 and 6 no chip; the
        // juror's own list says a vote's time follows it on the page (tile-votes.js)
        (voteChips(byTime) === List(s"✓ ${iso(5)}", s"✗ ${iso(5)}", s"✓ ${iso(3)}", s"✓ ${iso(1)}", "✓", "✗", "",
          "")) and
          (Jsoup.parse(byTime).selectFirst("#gallery-tiles").attr("data-vote-times") === "true") and
          (voteChips(page(gallery(f, "?sort=file"), f)).filter(_.contains(" ")) must beEmpty) and
          (voteChips(page(gallery(f, "?sort=rate"), f)).filter(_.contains(" ")) must beEmpty)
      }
    }

    "show one juror's vote times to an organiser in the by-rate view by vote time, X's own" in {
      testDbApp { implicit app =>
        val f = fixture(Round.binaryRound, binaryRates)
        val (_, organizer) = others(f)
        def html(query: String) =
          contentAsString(getAs(s"/byrate/round/${f.round.getId}/user/${f.juror.getId}/page/1$query", organizer))
        // each shown once in its vote chip (the chip's words have it again, for screen readers)
        def times(h: String) =
          Jsoup.parse(h).select(".wlx-chip-shown time.wlx-vote-time").asScala.map(_.attr("datetime")).toList
        val byTime = html("?sort=oldest-vote")
        // in the files' vote chips, as on the gallery's tiles: a vote from before vote times with its
        // mark alone (a rated round's says the time wasn't recorded)
        (times(byTime) === List(iso(1), iso(3), iso(5), iso(5))) and
          (byTime must not(contain("Time not recorded"))) and
          (Jsoup.parse(byTime).select(".wlx-tile .wlx-tile-chips > .wlx-chip-vote").size === 6) and
          (times(html("?sort=rate")) must beEmpty) and (html("?sort=rate") must not(contain("Time not recorded")))
      }
    }

    "show the vote time in the large view of one juror's votes in any order, never of all the jurors'" in {
      testDbApp { implicit app =>
        val f = fixture(Round.binaryRound, binaryRates)
        val (_, organizer) = others(f)
        val r = f.round.getId
        def large(viewer: User, asUser: Long, pageId: Long, query: String = "?sort=file") = {
          val result = getAs(s"/large/round/$r/user/$asUser/pageid/$pageId$query", viewer)
          status(result) === OK
          contentAsString(result)
        }
        val own = large(f.juror, f.juror.getId, f.p(1))
        val ownUntimed = large(f.juror, f.juror.getId, f.p(4), "?sort=rate")
        val ownUnrated = large(f.juror, f.juror.getId, f.p(2))
        val asOrganizer = large(organizer, f.juror.getId, f.p(8), "?sort=latest-vote")
        val all = large(organizer, 0L, f.p(1), "")
        (own must beMatching(
          s"""(?s).*Voted\\s*<time class="wlx-vote-time" datetime="${Pattern.quote(iso(5))}">.*""")) and
          (ownUntimed must contain(
            """<span class="wlx-vote-time-none text-body-secondary">Time not recorded</span>""")) and
          (ownUnrated must not(contain("wlx-large-vote-time"))) and
          (asOrganizer must contain(s"""<time class="wlx-vote-time" datetime="${iso(3)}">""")) and
          (all must not(contain("wlx-large-vote-time"))) and (all must not(contain("wlx-vote-time")))
      }
    }

    "show one juror's yes/no vote with its time read-only in the large view's side bar, no controls, none in the others" in {
      testDbApp { implicit app =>
        val f = fixture(Round.binaryRound, binaryRates)
        val (_, organizer) = others(f)
        val r = f.round.getId
        def large(viewer: User, asUser: Long, pageId: Long) = {
          val result = getAs(s"/large/round/$r/user/$asUser/pageid/$pageId?sort=file", viewer)
          status(result) === OK
          Jsoup.parse(contentAsString(result))
        }

        /** The side bar's vote block: its mark's class and words, its time, if any. */
        def block(doc: Document) =
          Option(doc.selectFirst(".large-side .wlx-large-viewed-vote")).map { b =>
            val mark = b.selectFirst(".wlx-viewed-vote-mark")
            (mark.className, mark.text, Option(b.selectFirst(".wlx-large-vote-time")).map(_.text))
          }
        def controls(doc: Document) = doc.select(".large-side [data-vote-url]").size
        val yes = large(organizer, f.juror.getId, f.p(8))
        val no = large(organizer, f.juror.getId, f.p(5))
        val untimed = large(organizer, f.juror.getId, f.p(4))
        val unrated = large(organizer, f.juror.getId, f.p(2))
        (block(yes) === Some(("wlx-viewed-vote-mark wlx-vote-selected", "Selected", Some(s"· Voted ${iso(3)}")))) and
          (block(no) === Some(("wlx-viewed-vote-mark wlx-vote-rejected", "Rejected", Some(s"· Voted ${iso(5)}")))) and
          (block(untimed) === Some(
            ("wlx-viewed-vote-mark wlx-vote-selected", "Selected", Some("· Time not recorded")))) and
          (block(unrated) === Some(("wlx-viewed-vote-mark text-body-secondary", "Unrated", None))) and
          (forall(Seq(yes, no, untimed, unrated))(doc => controls(doc) === 0)) and
          // the marks' icons: ✓ selected, ✗ rejected (the maintainer's decision of 2026-11-15)
          (yes.select(".wlx-viewed-vote-mark > i.bi-check-lg[aria-hidden=true]").size === 1) and
          (no.select(".wlx-viewed-vote-mark > i.bi-x-lg[aria-hidden=true]").size === 1) and
          (unrated.select(".wlx-viewed-vote-mark > i").size === 0) and
          // the juror's own buttons on an unrated file: ✓ to select, ✗ to reject, titles as before
          (large(f.juror, f.juror.getId, f.p(2)).select(".large-side [data-vote-url]").asScala.map(b =>
            (b.selectFirst("i").className, b.attr("title"))).toList ===
            List(("bi bi-check-lg", "Select image <Space>"), ("bi bi-x-lg", "Reject image <Delete>"))) and
          // whose vote it is: the large view has no navbar juror menu
          (forall(Seq(yes, no, untimed, unrated))(doc =>
            doc.select(".large-side .wlx-viewed-juror").text === "Juror")) and
          (large(f.juror, f.juror.getId, f.p(8)).select(".wlx-viewed-juror").size === 0) and
          (large(organizer, 0L, f.p(8)).select(".wlx-viewed-juror").size === 0) and
          // the juror's own view: their vote buttons and the time after them, as before
          (block(large(f.juror, f.juror.getId, f.p(8))) must beNone) and
          (controls(large(f.juror, f.juror.getId, f.p(8))) must be_>(0)) and
          (large(f.juror, f.juror.getId, f.p(8)).select(
            ".large-side .wlx-large-vote-time").text === s"Voted ${iso(3)}") and
          // all the jurors' votes together: no one juror's vote or time
          (block(large(organizer, 0L, f.p(8))) must beNone) and
          (large(organizer, 0L, f.p(8)).select(".wlx-large-vote-time").size === 0) and
          // a one-juror view and the juror's own have no tally
          (large(organizer, f.juror.getId, f.p(8)).select(".wlx-large-tally").size === 0) and
          (large(f.juror, f.juror.getId, f.p(8)).select(".wlx-large-tally").size === 0)
      }
    }

    "show all the jurors' tally in the large view of their votes together, as the gallery's tile, to the organisers only" in {
      testDbApp { implicit app =>
        val f = fixture(Round.binaryRound, binaryRates)
        val (other, organizer) = others(f)
        val r = f.round.getId
        // the tiles' tally chips (snippets.tileChips), their words by file
        val gallery = getAs(s"/gallery/round/$r/user/0/page/1?sort=file", organizer)
        val tiles = Jsoup.parse(contentAsString(gallery)).select("#gallery-tiles > .wlx-tile").asScala
          .map(t => t.attr("data-page-id").toLong -> t.select(".wlx-chip-tally > .visually-hidden").text).toMap
        def tally(viewer: User, asUser: Long, pageId: Long) = {
          val result = getAs(s"/large/round/$r/user/$asUser/pageid/$pageId?sort=file", viewer)
          if (status(result) != OK) None
          else Option(Jsoup.parse(contentAsString(result)).selectFirst(".large-side .wlx-large-tally"))
            .map(t => (t.select("[aria-hidden=true]").text, t.select(".visually-hidden").text))
        }
        // the juror's and the other's votes: 8 yes and yes, 5 no and no, 3 yes and no, 2 unrated and yes
        (tally(organizer, 0L, f.p(8)) === Some(("2 0", "2 approvals, 0 rejections"))) and
          (tally(organizer, 0L, f.p(5)) === Some(("0 2", "0 approvals, 2 rejections"))) and
          (tally(organizer, 0L, f.p(3)) === Some(("1 1", "1 approval, 1 rejection"))) and
          (forall(f.ps(8, 5, 3, 2))(p => tally(organizer, 0L, p).map(_._2) === tiles.get(p))) and
          // never for a juror: their own view, and all the jurors' votes refused or without it
          (tally(f.juror, f.juror.getId, f.p(8)) must beNone) and
          (tally(f.juror, 0L, f.p(8)) must beNone) and
          (tally(other, 0L, f.p(8)) must beNone)
      }
    }

    "show one juror's rate read-only with its time in a rated round's large view side bar, the unrated without one" in {
      testDbApp { implicit app =>
        val f = fixture(Round.ratesById(5), starRates)
        val (_, organizer) = others(f)
        def large(pageId: Long) = {
          val result = getAs(s"/large/round/${f.round.getId}/user/${f.juror.getId}/pageid/$pageId?sort=file", organizer)
          status(result) === OK
          Jsoup.parse(contentAsString(result)).selectFirst(".large-side")
        }
        val rated = large(f.p(8))
        val unrated = large(f.p(2))
        (rated.select(".wlx-viewed-juror").text === "Juror") and
          (rated.selectFirst("#rate-number").text === "5") and
          (rated.selectFirst("#rate-image").attr("data-readonly") === "true") and
          (rated.select(".wlx-large-vote-time").text === s"Voted ${iso(3)}") and
          (rated.select("[data-vote-url], [data-vote-prefix]").size === 0) and
          (unrated.selectFirst("#rate-number").text === "–") and
          (unrated.select(".wlx-large-vote-time").size === 0) and {
            // a juror without a name: no empty line for it
            sql"UPDATE users SET fullname = '' WHERE id = ${f.juror.getId}".update()
            large(f.p(8)).select(".wlx-viewed-juror").size === 0
          }
      }
    }

    "show one juror's yes/no votes read-only to an organiser, never in the all-jurors view" in {
      testDbApp { implicit app =>
        val f = fixture(Round.binaryRound, binaryRates)
        val (_, organizer) = others(f)
        val oneJuror = contentAsString(getAs(gallery(f, "?sort=file"), organizer))
        val all = contentAsString(getAs(s"/gallery/round/${f.round.getId}/user/0/page/1", organizer))
        val own = page(gallery(f, "?sort=file"), f)
        def votes(html: String) =
          Jsoup.parse(html).select("#gallery-tiles .wlx-tile-votes").asScala.map(_.attr("data-rate")).toList
        // the viewed juror's votes on the tiles, in file order: yes, unrated, yes, yes, no, unrated, no, yes
        (voteChips(oneJuror) === List("✓", "", "✓", "✓", "✗", "", "✗", "✓")) and
          // nothing to vote with: the tiles aren't the viewer's
          (votes(oneJuror) must beEmpty) and
          // all the jurors' tally instead of one juror's vote
          (voteChips(all).filter(_.nonEmpty) must beEmpty) and
          (Jsoup.parse(all).select("#gallery-tiles .wlx-chip-tally").size === 8) and (votes(all) must beEmpty) and
          // the juror's own tiles vote, as before
          (votes(own) === List("1", "0", "1", "1", "-1", "0", "-1", "1")) and
          (voteChips(own) === List("✓", "", "✓", "✓", "✗", "", "✗", "✓"))
      }
    }

    "show one juror's stars read-only to an organiser in a rated round, as before (its by-rate list)" in {
      testDbApp { implicit app =>
        val f = fixture(Round.ratesById(5), starRates)
        val (_, organizer) = others(f)
        val oneJuror = contentAsString(getAs(gallery(f, "?sort=file"), organizer))
        val doc = Jsoup.parse(oneJuror)
        // a line of stars per file, static (no juror's own stars to click: wlx-byrate-stars)
        (doc.select(".wlx-tile .rate-stars").size === 8) and
          (doc.select(".wlx-byrate-stars").size === 0) and
          (doc.select(".wlx-tile-votes").size === 0)
      }
    }
  }
}
