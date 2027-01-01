package controllers
package site

import controllers.site.JurorContestsFixture.{member, openRound}
import db.scalikejdbc.{Round, RoundUser, User}
import org.jsoup.Jsoup
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test._
import services.GalleryService
import testkit.ScopedAppDbSpec
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury.ContestJury

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** A juror who keeps a past year's membership ([[JurorContests]]): the contest switcher leaves
  * out a juror-only contest without a round open to them (the current one always shown), the
  * start page goes on to a contest of theirs with an open round, and the "no round yet" page has
  * no link back to the start page (which showed it again), but Sign out and the user's other
  * contests. The examples without the Play app are in [[JurorContestsDbSpec]].
  */
class JurorContestsSpec extends ScopedAppDbSpec {

  private def send(app: Application, method: String, path: String, user: User, contestId: Long,
      headers: (String, String)*): Future[Result] =
    route(app,
      FakeRequest(method, path)
        .withHeaders(Seq(ACCEPT -> "text/html") ++ headers: _*)
        .withSession(Secured.UserName -> user.email, Secured.CurrentContestId -> contestId.toString).withCSRFToken)
      .get

  /** The contests the navbar's switcher offers on the user's profile page (none: no switcher). */
  private def switcher(app: Application, user: User, contestId: Long): Seq[String] = {
    val html = contentAsString(send(app, GET, s"/users/edit/${user.getId}", user, contestId))
    Jsoup.parse(html).select("form.navbar-menu-form[action^=/switch-contest/]").asScala.map(_.attr("action")).toSeq
  }

  /** The switch form's action to the contest. */
  private def switchTo(contest: ContestJury): String = s"/switch-contest/${contest.getId}"

  "a juror with last year's membership and this year's round" should {

    "see no switcher in this year's contest: last year's has no open round" in {
      testDbApp { implicit app =>
        val Seq(lastYear, thisYear) = newContests(2)
        val juror = member(Unique.email("juror"), thisYear.getId -> "jury", lastYear.getId -> "jury")
        openRound(thisYear.getId, juror)
        (switcher(app, juror, thisYear.getId) must beEmpty) and
          // in last year's contest (switched by hand), both: where they are and where to go
          (switcher(app, juror, lastYear.getId).sorted === Seq(switchTo(lastYear), switchTo(thisYear)).sorted)
      }
    }

    "still switch to last year's contest by a POST, and be taken back by the start page" in {
      testDbApp { implicit app =>
        val Seq(lastYear, thisYear) = newContests(2)
        val juror = member(Unique.email("juror"), thisYear.getId -> "jury", lastYear.getId -> "jury")
        val round = openRound(thisYear.getId, juror)

        val switched = send(app, POST, switchTo(lastYear), juror, thisYear.getId)
        val start = send(app, GET, "/", juror, lastYear.getId)
        (status(switched) === SEE_OTHER) and
          (session(switched).get(Secured.CurrentContestId) must beSome(lastYear.getId.toString)) and
          (status(start) === SEE_OTHER) and
          (redirectLocation(start) must beSome(contain(s"/round/${round.getId}/"))) and
          (session(start).get(Secured.CurrentContestId) must beSome(thisYear.getId.toString))
      }
    }

    "open this year's round from a gallery link without a round in last year's contest" in {
      testDbApp { implicit app =>
        val Seq(lastYear, thisYear) = newContests(2)
        val juror = member(Unique.email("juror"), thisYear.getId -> "jury", lastYear.getId -> "jury")
        openRound(thisYear.getId, juror)
        val gallery = send(app, GET, s"/gallery/user/${juror.getId}/page/1", juror, lastYear.getId)
        (status(gallery) === OK) and
          (contentAsString(gallery) must not(contain("No round configured yet."))) and
          (session(gallery).get(Secured.CurrentContestId) must beSome(thisYear.getId.toString))
      }
    }
  }

  "a juror waiting for this year's first round" should {
    "stay in this year's contest, last year's open round offered as a switch, not entered" in {
      testDbApp { implicit app =>
        val Seq(lastYear, thisYear) = newContests(2)
        val juror = member(Unique.email("juror"), thisYear.getId -> "jury", lastYear.getId -> "jury")
        // last year's final round stays active
        openRound(lastYear.getId, juror)
        val start = send(app, GET, "/", juror, thisYear.getId)
        val gallery = send(app, GET, s"/gallery/user/${juror.getId}/page/1", juror, thisYear.getId)
        val page = Jsoup.parse(contentAsString(start))
        (status(start) === OK) and
          (page.text must contain("No round configured yet.")) and
          (page.select("form.no-round-switch").asScala.map(_.attr("action")).toSeq === Seq(switchTo(lastYear))) and
          (session(start).get(Secured.CurrentContestId) must not(beSome(lastYear.getId.toString))) and
          (contentAsString(gallery) must contain("No round configured yet.")) and
          (session(gallery).get(Secured.CurrentContestId) must not(beSome(lastYear.getId.toString)))
      }
    }
  }

  "the move to a newer contest" should {
    "not happen for a script request or a prefetch, which leave the session's contest" in {
      testDbApp { implicit app =>
        val Seq(lastYear, thisYear) = newContests(2)
        val juror = member(Unique.email("juror"), lastYear.getId -> "jury", thisYear.getId -> "jury")
        openRound(thisYear.getId, juror)
        val gallery = s"/gallery/user/${juror.getId}/page/1"
        val notPages = Seq(
          "/" -> ("X-Requested-With" -> "XMLHttpRequest"),
          "/" -> ("Sec-Purpose" -> "prefetch"),
          gallery -> ("Sec-Fetch-Mode" -> "cors"),
          gallery -> ("Purpose" -> "prefetch"))
        val switched = notPages.map { case (path, header) =>
          (path, header) -> session(send(app, GET, path, juror, lastYear.getId, header)).get(Secured.CurrentContestId)
        }
        (switched.filter(_._2.contains(thisYear.getId.toString)) must beEmpty) and
          // the same page opened in the browser does move
          (session(send(app, GET, "/", juror, lastYear.getId)).get(Secured.CurrentContestId) must
            beSome(thisYear.getId.toString))
      }
    }

    "not happen for an organizer of the current contest who is a juror in a newer one" in {
      testDbApp { implicit app =>
        val Seq(current, newer) = newContests(2)
        val organizer = member(Unique.email("org"), current.getId -> "organizer", newer.getId -> "jury")
        openRound(newer.getId, organizer)
        val gallery = send(app, GET, s"/gallery/user/${organizer.getId}/page/1", organizer, current.getId)
        val large = send(app, GET, "/large/pageid/1", organizer, current.getId)
        (session(gallery).get(Secured.CurrentContestId) must not(beSome(newer.getId.toString))) and
          (session(large).get(Secured.CurrentContestId) must not(beSome(newer.getId.toString))) and
          (contentAsString(gallery) must contain("No round configured yet."))
      }
    }
  }

  "a juror without an open round anywhere" should {
    "get the no-round page with Sign out and no link back to the start page" in {
      testDbApp { implicit app =>
        val Seq(lastYear, thisYear) = newContests(2)
        val juror = member(Unique.email("juror"), thisYear.getId -> "jury", lastYear.getId -> "jury")
        val start = send(app, GET, "/", juror, thisYear.getId)
        val alert = Jsoup.parse(contentAsString(start)).select("main .alert, .alert").first()
        (status(start) === OK) and
          (alert.text must contain("No round configured yet.")) and
          (alert.select("form.no-round-logout[method=post][action=/logout]").size === 1) and
          (alert.select("a[href=/]").size === 0) and
          (alert.select("form.no-round-switch").size === 0) and
          (session(start).get(Secured.CurrentContestId) must beNone.or(beSome(thisYear.getId.toString)))
      }
    }
  }

  "an organizer" should {
    "keep all their contests in the switcher" in {
      testDbApp { implicit app =>
        val Seq(lastYear, thisYear) = newContests(2)
        val organizer = member(Unique.email("org"), thisYear.getId -> "organizer", lastYear.getId -> "organizer")
        switcher(app, organizer, thisYear.getId).sorted === Seq(switchTo(lastYear), switchTo(thisYear)).sorted
      }
    }
  }

  "a juror in one contest and an organizer in another" should {
    "be offered the organizer's contest, not a juror one without an open round, also on the no-round page" in {
      testDbApp { implicit app =>
        val Seq(juryOld, organized, juryNow) = newContests(3)
        val mixed = member(Unique.email("mixed"), juryNow.getId -> "jury", organized.getId -> "organizer",
          juryOld.getId -> "jury")
        val start = send(app, GET, "/", mixed, juryNow.getId)
        val switches =
          Jsoup.parse(contentAsString(start)).select("form.no-round-switch").asScala.map(_.attr("action")).toSeq
        (switcher(app, mixed, juryNow.getId).sorted === Seq(switchTo(organized), switchTo(juryNow)).sorted) and
          (status(start) === OK) and
          (switches === Seq(switchTo(organized)))
      }
    }
  }

  "a juror whose rounds are closed now" should {

    /** The no-round page's closed-round items: (round id, reason, text). */
    def closedItems(html: String): Seq[(String, String, String)] =
      Jsoup.parse(html).select("#no-round-closed-rounds li").asScala.toSeq
        .map(li => (li.attr("data-round"), li.attr("data-reason"), li.text))

    "see each of their rounds and why it is closed, headed 'Your rounds are closed now'" in {
      testDbApp { implicit app =>
        val contest = newContest()
        val juror = member(Unique.email("juror"), contest.getId -> "jury")
        val stopped =
          TestData.insertRound(Round(None, 1, contestId = contest.getId, active = false, name = Some("Stopped round")))
        TestData.addRoundUsers(stopped, Seq(RoundUser(stopped.getId, juror.getId, "jury", active = true)))
        val paused = TestData.insertRound(
          Round(None, 2, contestId = contest.getId, active = true, name = Some("Paused juror round")))
        TestData.addRoundUsers(paused, Seq(RoundUser(paused.getId, juror.getId, "jury", active = false)))
        val start = send(app, GET, "/", juror, contest.getId)
        val html = contentAsString(start)
        val page = Jsoup.parse(html)
        (status(start) === OK) and
          (page.select(".alert h1").text === "Your rounds are closed now") and
          (page.title must contain("Your rounds are closed now")) and
          (html must not(contain("No round configured yet."))) and
          (closedItems(html).map(i => (i._1, i._2)) === Seq(
            stopped.getId.toString -> "round_stopped", paused.getId.toString -> "juror_stopped")) and
          (closedItems(html).head._3 must contain("Stopped round: Round stopped")) and
          (closedItems(html).head._3 must contain("Round “Stopped round” is stopped")) and
          (closedItems(html)(1)._3 must contain("Paused juror round: Your voting in this round is paused")) and
          (closedItems(html)(1)._3 must contain("has paused your voting in round “Paused juror round”")) and
          // the page's own forms keep working: Sign out is there
          (page.select("form.no-round-logout").size === 1)
      }
    }

    "see a round still being prepared, and the same list in the gallery without a round" in {
      testDbApp { implicit app =>
        val contest = newContest()
        val juror = member(Unique.email("juror"), contest.getId -> "jury")
        val distributing = openRound(contest.getId, juror, distributing = true)
        val gallery = send(app, GET, s"/gallery/user/${juror.getId}/page/1", juror, contest.getId)
        (status(gallery) === OK) and
          (closedItems(contentAsString(gallery)).map(i => (i._1, i._2)) ===
            Seq(distributing.getId.toString -> "round_distributing"))
      }
    }

    "never see another contest's rounds or rounds they are not a juror of" in {
      testDbApp { implicit app =>
        val Seq(contest, otherContest) = newContests(2)
        val juror = member(Unique.email("juror"), contest.getId -> "jury", otherContest.getId -> "jury")
        val other = member(Unique.email("other"), contest.getId -> "jury")
        // their own stopped round, but of another contest
        openRound(otherContest.getId, juror, active = false)
        // a stopped round and a juror-stopped one of the current contest, of another juror only
        openRound(contest.getId, other, active = false)
        openRound(contest.getId, other, jurorActive = false)
        // a stopped round of the current contest with no juror
        TestData.insertRound(Round(None, 3, contestId = contest.getId, active = false))
        val start = send(app, GET, "/", juror, contest.getId)
        val html = contentAsString(start)
        (status(start) === OK) and
          (closedItems(html) must beEmpty) and
          (Jsoup.parse(html).select(".alert h1").text === "No round yet") and
          (html must contain("No round configured yet.")) and
          (GalleryService.closedRounds(
            Secured.inCurrentContest(User.findById(juror.getId).get, Some(contest.getId.toString))) must beEmpty)
      }
    }
  }
}
