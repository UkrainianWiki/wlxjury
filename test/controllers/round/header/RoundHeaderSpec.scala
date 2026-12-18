package controllers
package round.header

import controllers.round.header.RoundHeaderFixture.{builderUser, failedChange, filter, stored}
import db.scalikejdbc._
import flow.{Availability, MenuTab, Phase}
import org.jsoup.Jsoup
import play.api.Application
import play.api.i18n.{Lang, Messages, MessagesApi}
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import services.distribution.{RoundFreezes, RoundMembershipHandler}
import services.jobs.{JobJdbc, JobStatus}
import testkit.SignIn._
import testkit.{AppDbSpec, RoundPhaseFixtures}

import scala.concurrent.Future

/** The buttons of a round's header against the app (design D, step 3, task 2; docs/plans/2026-12-04-round-pages-d.md
  * §1): Start and Stop, root's release of a round left frozen and root's abandon of a failed change land on the page
  * named by the request's origin (`from`), done or refused, with the message they give today; without one, as before;
  * refused as before to those who may not press them; the session's contest unchanged. With the header's reads for a
  * page no origin names and the browser's title of the statistics.
  *
  * What the header shows, for a round of every phase and each viewer, is `views.round.RoundHeaderViewSpec`'s (from values);
  * what it reads, and its buttons against the full facts, [[RoundHeaderDbSpec]]'s; each page's header, the pages' specs'
  * (`RoundActionsPagesSpec`).
  */
class RoundHeaderSpec extends AppDbSpec with RoundPhaseFixtures {

  private def en(app: Application): Messages = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))

  "the header" should {

    "read no fact for a page no origin names, and give it no button: only the viewer and the phase's reading" in {
      testDbApp { _ =>
        val c = phaseContest()
        val open = stored(roundIn(c, Phase.Open))
        val user = builderUser(c.admin, c.id)
        def statements(run: => Any): Set[String] = {
          val seen = scala.collection.mutable.ListBuffer.empty[String]
          val previous = GlobalSettings.queryCompletionListener
          GlobalSettings.queryCompletionListener = (sql, params, ms) => {
            seen.synchronized(seen += (sql + " " + params.mkString("[", ", ", "]"))); previous(sql, params, ms)
          }
          try run
          finally GlobalSettings.queryCompletionListener = previous
          seen.synchronized(seen.toSet)
        }
        val base = statements { RoundViewers.of(user, open); RoundPhases.reading(open) }
        val load = statements(RoundHeader.load(open, user, MenuTab.Files, None, filter))
        val unnamed = Seq(c.admin, c.root).flatMap(u =>
          RoundHeader.load(open, builderUser(u, c.id), MenuTab.Files, None,
            filter))
        ((load -- base) must beEmpty) and (unnamed.size === 2) and
          (unnamed.flatMap(h => Seq(h.startStop, h.release, h.abandon)).toSet === Set[Availability](Availability.Hidden))
      }
    }

    "land a refused Start of a retired contest's round on its page, with the reason its header shows in the button's place" in {
      testDbApp { app =>
        val c = phaseContest()
        val messages = en(app)
        val r = stored(roundIn(c, Phase.Stopped))
        DB.autoCommit(implicit s => sql"UPDATE contest_jury SET retired_at = NOW(3) WHERE id = ${c.id}".update())
        val h = RoundHeader.load(r, sessionOf(c.root, c.id), MenuTab.Statistics, Some(RoundOrigin.Stat), filter).get
        val label = views.RoundLabel.of(r)(messages)
        // a start refused under the round's lock (Round.setActiveOutcome): back on the page, with the reason
        val result = post(app, Some(c.root), "/admin/setround", startStop(r, active = true, Some("stat")))
        (h.startStop === Availability.Refused("round.start.refused.retired")) and
          (redirectLocation(result) must beSome(page("stat", r))) and
          (flash(result).get("error") must beSome(messages("round.start.refused.retired", label))) and
          (stored(r).active must beFalse)
      }
    }

    "give the statistics the browser title of the tab and the round, a round's name never read as a key, and escaped" in {
      testDbApp { app =>
        val c = phaseContest()
        val asKey = roundIn(c, Phase.Open)
        val markup = roundIn(c, Phase.Open)
        DB.autoCommit { implicit s =>
          sql"UPDATE round SET name = 'statistics' WHERE id = ${asKey.getId}".update()
          sql"UPDATE round SET name = '<b>A & B</b>' WHERE id = ${markup.getId}".update(): Unit
        }
        def page(r: Round) = contentAsString(route(app,
          signed(FakeRequest(GET, s"/roundstat/${r.getId}"), Some(c.admin), Some(c.id))
            .withCSRFToken)
          .get)
        val (keyPage, markupPage) = (page(asKey), page(markup))
        (Jsoup.parse(keyPage).title === "Statistics: round “statistics”") and
          (Jsoup.parse(markupPage).title === "Statistics: round “<b>A & B</b>”") and
          (markupPage must contain("<title>Statistics: round “&lt;b&gt;A &amp; B&lt;/b&gt;”</title>"))
      }
    }
  }

  private def signed[A](request: FakeRequest[A], user: Option[User], current: Option[Long]): FakeRequest[A] =
    user.fold(request)(request.signedInAs(_, current))

  private def post(app: Application, user: Option[User], path: String, body: Seq[(String, String)],
      current: Option[Long] = None): Future[Result] =
    route(app, signed(FakeRequest(POST, path).withFormUrlEncodedBody(body: _*), user, current).withCSRFToken).get

  /** Start (`active`) or Stop of `r`, as the header's form posts it from page `from`. */
  private def startStop(r: Round, active: Boolean, from: Option[String], extra: (String, String)*)
      : Seq[(String, String)] =
    Seq("currentId" -> r.getId.toString, "parentId" -> r.contestId.toString, "setActive" -> active.toString) ++
      from.map("from" -> _) ++ filter.params ++ extra

  /** Where page `from` of `r` is, with the filter where it takes one. */
  private def page(from: String, r: Round): String = RoundOrigin.url(RoundOrigin.parse(Some(from)).get, r, filter)

  /** Another contest's admin, and a member of `c` whose membership is inactive. */
  private def outsiders(c: PhaseContest): (User, User) = {
    val other = phaseContest("WLE", "Nepal")
    UserContestJdbc.createMembership(other.adminJuror.getId, other.id, User.ADMIN_ROLE)
    UserContestJdbc.createMembership(other.adminJuror.getId, c.id, User.NO_ROLE)
    (other.admin, other.adminJuror)
  }

  private val Origins = Seq("stat", "review", "rules", "jurors")

  "Start and Stop with an origin" should {

    "land on that page when done: the statistics, the review page, the round form and Jurors and voting" in {
      testDbApp { app =>
        val c = phaseContest()
        val r = stored(roundIn(c, Phase.Open))
        val seen = Origins.zipWithIndex.map { case (from, i) =>
          val active = i % 2 == 1 // stop, start, stop, start
          val result = post(app, Some(c.admin), "/admin/setround", startStop(r, active, Some(from)))
          (from, status(result), redirectLocation(result), stored(r).active == active)
        }
        seen === Origins.map(from => (from, SEE_OTHER, Some(page(from, r)), true))
      }
    }

    "land on that page when refused, with the refusal's message; and for a round a job holds, with \"will be started when its job ends\"" in {
      testDbApp { app =>
        val c = phaseContest()
        val messages = en(app)
        val ready = stored(roundIn(c, Phase.Ready))
        val held = stored(roundIn(c, Phase.HeldStopped))
        val open = stored(roundIn(c, Phase.Open))
        val refused = Origins.map(from =>
          from -> post(app, Some(c.admin), "/admin/setround", startStop(ready, active = true, Some(from))))
        val saved = post(app, Some(c.admin), "/admin/setround", startStop(held, active = true, Some("stat")))
        // started by someone else since the page was drawn: Start again, on the page it was pressed on
        val again = post(app, Some(c.admin), "/admin/setround", startStop(open, active = true, Some("review")))
        forall(refused) { case (from, result) =>
          (status(result) === SEE_OTHER) and (redirectLocation(result) must beSome(page(from, ready))) and
            (flash(result).get("error") must beSome(
              messages("round.start.refused.not.distributed", views.RoundLabel.of(ready)(messages))))
        } and (stored(ready).active must beFalse) and
          (redirectLocation(saved) must beSome(page("stat", held))) and
          (flash(saved).get("success") must beSome(contain("will be started when its job ends"))) and
          (status(again) === SEE_OTHER) and (redirectLocation(again) must beSome(page("review", open))) and
          (stored(open).active must beTrue)
      }
    }

    "answer as before without an origin; the old Disqualified files page's returnTo read no more; Matching files' tab kept [design D, step 4, part 2]" in {
      testDbApp { app =>
        val c = phaseContest()
        val r = stored(roundIn(c, Phase.Open))
        val plain = post(app, Some(c.admin), "/admin/setround", startStop(r, active = false, None))
        val started = post(app, Some(c.admin), "/admin/setround", startStop(r, active = true, None))
        // the old page's Stop (returnTo=conflicts), from a page left open: the origin's page, as any header button
        val coi = post(app, Some(c.admin), "/admin/setround",
          startStop(r, active = false, Some("stat"), "returnTo" -> "conflicts"))
        val dq =
          post(app, Some(c.admin), "/admin/setround", startStop(stored(r), active = true, Some("review"), "tab" -> "dq"))
        (redirectLocation(plain) must beSome(s"/admin/rounds?contestId=${c.id}&status=active&type=rated")) and
          (redirectLocation(started) must beSome(s"/admin/rounds?contestId=${c.id}&status=active&type=rated")) and
          (redirectLocation(coi) must beSome(s"/roundstat/${r.getId}?status=active&type=rated")) and
          (redirectLocation(dq) must beSome(s"/admin/rounds/${r.getId}/files?tab=dq&status=active&type=rated"))
      }
    }

    "be refused as before to another contest's admin, an organizer, a juror, an inactive membership and the signed out, nothing changed" in {
      testDbApp { app =>
        val c = phaseContest()
        val (other, inactive) = outsiders(c)
        val r = stored(roundIn(c, Phase.Open))
        val body = startStop(r, active = false, Some("stat"))
        val codes =
          Seq(other, c.organizer, c.jurors.head, inactive).map(u => status(post(app, Some(u), "/admin/setround", body)))
        val signedOut = post(app, None, "/admin/setround", body)
        (codes === Seq(FORBIDDEN, FORBIDDEN, FORBIDDEN, FORBIDDEN)) and (status(signedOut) === SEE_OTHER) and
          (redirectLocation(signedOut) must beSome(startWith("/auth"))) and (stored(r).active must beTrue)
      }
    }

    "never switch the session's contest" in {
      testDbApp { app =>
        val c = phaseContest()
        val other = phaseContest("WLE", "Nepal")
        UserContestJdbc.createMembership(c.admin.getId, other.id, User.JURY_ROLE)
        val r = stored(roundIn(c, Phase.Open))
        val result = post(app, Some(c.admin), "/admin/setround", startStop(r, active = false, Some("stat")),
          current = Some(other.id))
        (status(result) === SEE_OTHER) and (redirectLocation(result) must beSome(page("stat", r))) and
          (session(result).get(Secured.CurrentContestId) must not(beSome(c.id.toString))) and
          (stored(r).active must beFalse)
      }
    }
  }

  "root's release of a round left frozen, with an origin" should {

    "land on that page, done or refused, with the message it gives today; without one, on the Rounds page as before" in {
      testDbApp { app =>
        val c = phaseContest()
        val messages = en(app)
        val frozen = stored(roundIn(c, Phase.LeftFrozen))
        val open = stored(roundIn(c, Phase.Open))
        val frozen2 = stored(roundIn(c, Phase.LeftFrozen))
        val other = phaseContest("WLE", "Nepal")
        // root's session in another contest: a POST never switches it
        def release(r: Round, body: (String, String)*) =
          post(app, Some(c.root), s"/admin/rounds/${r.getId}/release-freeze", body, current = Some(other.id))
        val done = release(frozen, ("from" -> "jurors") +: filter.params: _*)
        val none = release(open, ("from" -> "stat") +: filter.params: _*)
        val plain = release(frozen2)
        (redirectLocation(done) must beSome(page("jurors", frozen))) and
          (flash(done).get("success") must beSome(
            messages("round.freeze.released", views.RoundLabel.of(frozen)(messages)))) and
          (RoundFreezes.leftFrozen(Seq(stored(frozen))) must beEmpty) and
          (redirectLocation(none) must beSome(page("stat", open))) and
          (flash(none).get("error") must beSome(messages("round.freeze.none", views.RoundLabel.of(open)(messages)))) and
          (redirectLocation(plain) must beSome(s"/admin/rounds?contestId=${c.id}")) and
          (Seq(done, none, plain).map(session(_).get(Secured.CurrentContestId)) must contain(
            not(beSome(c.id.toString))).forall)
      }
    }

    "be refused as before to an admin, another contest's admin, an organizer, a juror, an inactive membership and the signed out, nothing released" in {
      testDbApp { app =>
        val c = phaseContest()
        val (other, inactive) = outsiders(c)
        val r = stored(roundIn(c, Phase.LeftFrozen))
        val path = s"/admin/rounds/${r.getId}/release-freeze"
        val body = Seq("from" -> "stat")
        val codes =
          Seq(c.admin, other, c.organizer, c.jurors.head, inactive).map(u => status(post(app, Some(u), path, body)))
        val signedOut = post(app, None, path, body)
        (codes === Seq(FORBIDDEN, FORBIDDEN, FORBIDDEN, FORBIDDEN, FORBIDDEN)) and (status(signedOut) === SEE_OTHER) and
          (redirectLocation(signedOut) must beSome(startWith("/auth"))) and
          (RoundFreezes.leftFrozen(Seq(stored(r))) must not(beEmpty))
      }
    }
  }

  "root's abandon of a failed change, with an origin" should {

    "land on that page, done or refused, with the message it gives today; without one, at its return address as before" in {
      testDbApp { app =>
        val c = phaseContest()
        val messages = en(app)
        val r = stored(roundIn(c, Phase.Open))
        val other = phaseContest("WLE", "Nepal")
        // root's session in another contest: a POST never switches it
        def abandon(job: Long, body: (String, String)*) =
          post(app, Some(c.root), s"/admin/jobs/$job/abandon", body, current = Some(other.id))
        val first = failedChange(c, r)
        val refused = abandon(first, Seq("reason" -> "   ", "from" -> "rules") ++ filter.params: _*)
        val done = abandon(first, Seq("reason" -> "Stuck", "from" -> "stat") ++ filter.params: _*)
        val second = failedChange(c, r)
        val plain = abandon(second, "reason" -> "   ", "returnTo" -> s"/admin/rounds?contestId=${c.id}")
        // a job of no round: an origin names no page, so its return address as before
        val roundless = failedChange(c, r, subject = false)
        val noRound =
          abandon(roundless, "reason" -> "   ", "from" -> "stat", "returnTo" -> s"/admin/rounds?contestId=${c.id}")
        (redirectLocation(refused) must beSome(page("rules", r))) and
          (flash(refused).get("error") must beSome(messages(RoundMembershipHandler.ReasonKey))) and
          (redirectLocation(noRound) must beSome(s"/admin/rounds?contestId=${c.id}")) and
          (Seq(refused, done, plain, noRound).map(session(_).get(Secured.CurrentContestId)) must
            contain(not(beSome(c.id.toString))).forall) and
          (redirectLocation(done) must beSome(page("stat", r))) and
          (flash(done).get("success") must beSome(messages(RoundMembershipHandler.AbandonedKey))) and
          (JobJdbc.findById(first).map(_.status) must beSome(JobStatus.Cancelled)) and
          (redirectLocation(plain) must beSome(s"/admin/rounds?contestId=${c.id}"))
      }
    }

    "be refused as before to an admin, another contest's admin, an organizer, a juror, an inactive membership and the signed out, nothing abandoned" in {
      testDbApp { app =>
        val c = phaseContest()
        val (other, inactive) = outsiders(c)
        val r = stored(roundIn(c, Phase.Open))
        val job = failedChange(c, r)
        val path = s"/admin/jobs/$job/abandon"
        val body = Seq("reason" -> "Stuck", "from" -> "stat")
        val codes =
          Seq(c.admin, other, c.organizer, c.jurors.head, inactive).map(u => status(post(app, Some(u), path, body)))
        val signedOut = post(app, None, path, body)
        (codes === Seq(FORBIDDEN, FORBIDDEN, FORBIDDEN, FORBIDDEN, FORBIDDEN)) and (status(signedOut) === SEE_OTHER) and
          (redirectLocation(signedOut) must beSome(startWith("/auth"))) and
          (JobJdbc.findById(job).map(_.status) must beSome(JobStatus.Failed))
      }
    }
  }
}
