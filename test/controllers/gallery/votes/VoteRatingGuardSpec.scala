package controllers
package gallery.votes

import db.scalikejdbc._
import flow.Phase
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import services.RoundService
import services.RoundService.{RatingChange, RatingSaved}
import testkit.SignIn._
import testkit.{AppDbSpec, RoundPhaseFixtures}

import java.time.{LocalDate, ZoneOffset}
import scala.concurrent.Future

/** A vote from a page that shows a round's old rating is refused, and jurors are told that the rating changed
  * (docs/plans/2026-12-04-jurors-and-voting.md, task 8b; Review Focus 6). Each vote request names the rating its page
  * showed (the round's rates id): the gallery's tile votes as the query's `rates`, the large view's vote form as its
  * field `rates`. A different one is refused under the vote's gate, nothing stored; a request that names none (a page
  * opened before the release) is always refused before the gate, nothing stored (the maintainer's decision of
  * 2026-12-05). A juror of the round with no cast vote in it sees, on the round's galleries,
  * what changed and when, until their first vote; never an organizer or admin viewing a juror's files; never on the
  * large view (the voting loop: no read added there).
  */
class VoteRatingGuardSpec extends AppDbSpec with RoundPhaseFixtures {

  private val Rated5 = Round.ratesById(5)
  private val Rated10 = Round.ratesById(10)

  private def stored(r: Round): Round = Round.findById(r.getId).get

  private def rows(r: Round, juror: User): Seq[org.intracer.wmua.Vote] =
    VoteJdbc.byRound(r.getId).filter(_.juryId == juror.getId)

  private def rateOf(r: Round, juror: User, pageId: Long): Option[Int] =
    VoteJdbc.findBy(pageId, juror.getId, r.getId).map(_.rate)

  /** The round's rating changed on "Jurors and voting" (task 8's save), as its admin. */
  private def change(c: PhaseContest, r: Round, rates: Rates, criteria: Option[Seq[Long]] = None): Round = {
    RoundService.saveRating(r.getId, c.admin.id, RatingChange(rates = Some(rates), criteria = criteria)) must_===
      RatingSaved.Saved(ratingChanged = true)
    stored(r)
  }

  /** Given `rates` (and criteria) before any change: as set up, no log entry. */
  private def ratedAs(r: Round, rates: Rates, criteria: Seq[Long] = Nil): Round = {
    DB.localTx { implicit s =>
      Round.updateRates(r.getId, rates)
      RoundCriterion.insert(r.getId, criteria)
    }
    stored(r)
  }

  private def criteria(n: Int): Seq[Long] = CriterionJdbc.all().take(n).map(_.id)

  private def signed[A](request: FakeRequest[A], user: User, c: PhaseContest): FakeRequest[A] =
    request.signedInAs(user, Some(c.id))

  /** The gallery's tile vote (tile-votes.js): `rates` in the query, the token in the header. */
  private def tileVote(app: Application, c: PhaseContest, juror: User, r: Round, pageId: Long, rate: Int,
      rates: Option[String], criterion: Option[Long] = None): Future[Result] = {
    val query = (rates.map("rates=" + _) ++ criterion.map("criteria=" + _)).mkString("&")
    val path = s"/rate/round/${r.getId}/pageid/$pageId/select/$rate" + (if (query.isEmpty) "" else "?" + query)
    route(app,
      signed(FakeRequest(POST, path), juror, c).withHeaders("X-Requested-With" -> "XMLHttpRequest").withCSRFToken).get
  }

  /** The large view's vote form (large-view.js): `rates` a field of the form, beside its CSRF token. */
  private def largeVote(app: Application, c: PhaseContest, juror: User, r: Round, pageId: Long, rate: Int,
      rates: Option[String], criterion: Option[Long] = None): Future[Result] = {
    val path = s"/large/round/${r.getId}/pageid/$pageId/select/$rate" + criterion.fold("")(id => s"?criteria=$id")
    route(app,
      signed(FakeRequest(POST, path), juror, c).withFormUrlEncodedBody(rates.map("rates" -> _).toSeq: _*)
        .withCSRFToken)
      .get
  }

  private def error(result: Future[Result]): String = (contentAsJson(result) \ "error").as[String]

  private def get(app: Application, c: PhaseContest, user: User, path: String): Document = {
    val result = route(app, signed(FakeRequest(GET, path), user, c).withCSRFToken).get
    status(result) aka path must_== OK
    Jsoup.parse(contentAsString(result))
  }

  private def gallery(app: Application, c: PhaseContest, viewer: User, r: Round, juror: User): Document =
    get(app, c, viewer, s"/gallery/round/${r.getId}/user/${juror.getId}/page/1")

  private def notice(
      page: Document): Option[org.jsoup.nodes.Element] = Option(page.getElementById("rating-changed-notice"))

  private def today: String = LocalDate.now(ZoneOffset.UTC).toString

  "the gallery's tile vote [J-40]" should {

    "refuse a page of the old vote type and one of the old highest rate with round_rating_changed, storing nothing; take the current rating" in {
      testDbApp { app =>
        val c = phaseContest()
        val juror = c.jurors.head
        val binary = roundIn(c, Phase.Open)
        val rated = ratedAs(roundIn(c, Phase.Open), Rated5)
        val Seq(a, b) = rows(binary, juror).take(2)
        val p = rows(rated, juror).head
        change(c, binary, Rated5)
        change(c, rated, Rated10)
        val oldType = tileVote(app, c, juror, binary, a.pageId, 1, Some("1"))
        val oldMax = tileVote(app, c, juror, rated, p.pageId, 3, Some("5"))
        (status(oldType) === CONFLICT) and (error(oldType) === "round_rating_changed") and
          (status(oldMax) === CONFLICT) and (error(oldMax) === "round_rating_changed") and
          (rateOf(binary, juror, a.pageId) === Some(0)) and (rateOf(rated, juror, p.pageId) === Some(0)) and
          (status(tileVote(app, c, juror, binary, b.pageId, 4, Some("5"))) === OK) and (rateOf(binary, juror,
            b.pageId) === Some(4)) and
          (status(tileVote(app, c, juror, rated, p.pageId, 8, Some("10"))) === OK) and (rateOf(rated, juror,
            p.pageId) === Some(8))
      }
    }

    "refuse a clear from a page of the old rating too, leaving the vote" in {
      testDbApp { app =>
        val c = phaseContest()
        val juror = c.jurors.head
        val round = ratedAs(roundIn(c, Phase.Open), Rated5)
        val p = rows(round, juror).head
        change(c, round, Rated10)
        status(tileVote(app, c, juror, round, p.pageId, 6, Some("10"))) must_=== OK
        val cleared = tileVote(app, c, juror, round, p.pageId, 0, Some("5"))
        (status(cleared) === CONFLICT) and (error(cleared) === "round_rating_changed") and (rateOf(round, juror,
          p.pageId) === Some(6))
      }
    }

    // An old page's request (the maintainer's decision of 2026-12-05: a vote that names no rating is always refused).
    // Only a page opened before the release names no rating, and it runs that release's vote-errors.js
    // (git show 5a2ce77f:public/javascripts/vote-errors.js), which maps every 409 but round_paused to "closed":
    //     if (status === 409 && error === "round_paused") return texts.paused;
    //     if (status === 409) return texts.closed;
    //     if (status === 400 && error === "invalid_rate") return texts.invalidRate;
    // texts.invalidRate is vote.error.invalid.rate, rendered into that page: "This round doesn't take that rate.
    // Reload the page and vote again." So the refusal of such a request is 400 invalid_rate, never 409.
    "refuse a request that names no rating with 400 invalid_rate (the old page's reload text), storing nothing, on a round never changed and on one changed" in {
      testDbApp { app =>
        val c = phaseContest()
        val juror = c.jurors.head
        val never = roundIn(c, Phase.Open)
        val changed = change(c, roundIn(c, Phase.Open), Rated5)
        val p = rows(never, juror).head
        val q = rows(changed, juror).head
        val unchanged = tileVote(app, c, juror, never, p.pageId, 1, None)
        val after = tileVote(app, c, juror, changed, q.pageId, 1, None)
        (status(unchanged) === BAD_REQUEST) and (error(unchanged) === "invalid_rate") and (rateOf(never, juror,
          p.pageId) === Some(0)) and
          (status(after) === BAD_REQUEST) and (error(after) === "invalid_rate") and (rateOf(changed, juror,
            q.pageId) === Some(0)) and
          // the same page's vote with its rating is stored
          (status(tileVote(app, c, juror, never, p.pageId, 1, Some("1"))) === OK) and (rateOf(never, juror,
            p.pageId) === Some(1))
      }
    }

    "refuse a clear that names no rating the same way, leaving the vote" in {
      testDbApp { app =>
        val c = phaseContest()
        val juror = c.jurors.head
        val round = roundIn(c, Phase.Open)
        val p = rows(round, juror).head
        status(tileVote(app, c, juror, round, p.pageId, 1, Some("1"))) must_=== OK
        val cleared = tileVote(app, c, juror, round, p.pageId, 0, None)
        (status(cleared) === BAD_REQUEST) and (error(cleared) === "invalid_rate") and (rateOf(round, juror,
          p.pageId) === Some(1))
      }
    }

    "refuse a criterion's mark that names no rating with 400 invalid_rate, storing nothing" in {
      testDbApp { app =>
        val c = phaseContest()
        val juror = c.jurors.head
        val round = ratedAs(roundIn(c, Phase.Open), Rated10, criteria(2))
        val p = rows(round, juror).head
        val criterion = criteria(2).head
        def marks = org.intracer.wmua.CriteriaRate.getRates(p.getId).map(_.rate)
        val old = tileVote(app, c, juror, round, p.pageId, 7, None, Some(criterion))
        (status(old) === BAD_REQUEST) and (error(old) === "invalid_rate") and (marks must beEmpty) and
          (status(tileVote(app, c, juror, round, p.pageId, 7, Some("10"), Some(criterion))) === OK) and (marks === Seq(7))
      }
    }

    "answer a request that names no rating as today when the round is closed (the round's checks first)" in {
      testDbApp { app =>
        val c = phaseContest()
        val juror = c.jurors.head
        val round = roundIn(c, Phase.Stopped)
        val p = rows(round, juror).head
        val closed = tileVote(app, c, juror, round, p.pageId, 1, None)
        (status(closed) === CONFLICT) and (error(closed) === "round_closed") and (rateOf(round, juror,
          p.pageId) === Some(0))
      }
    }

    "refuse a value that is no rating as a bad request, with no request text" in {
      testDbApp { app =>
        val c = phaseContest()
        val juror = c.jurors.head
        val round = roundIn(c, Phase.Open)
        val p = rows(round, juror).head
        val unknown = tileVote(app, c, juror, round, p.pageId, 1, Some("2"))
        val word = tileVote(app, c, juror, round, p.pageId, 1, Some("yes"))
        (status(unknown) === BAD_REQUEST) and (error(unknown) === "invalid_rates") and
          (status(word) === BAD_REQUEST) and (contentAsString(word) must not(contain("yes"))) and
          (rateOf(round, juror, p.pageId) === Some(0))
      }
    }

    "refuse a criterion's mark from a page of the old highest rate, storing nothing; take the current one" in {
      testDbApp { app =>
        val c = phaseContest()
        val juror = c.jurors.head
        val round = ratedAs(roundIn(c, Phase.Open), Rated10, criteria(2))
        val p = rows(round, juror).head
        val criterion = criteria(2).head
        change(c, round, Rated5, criteria = Some(criteria(2)))
        val old = tileVote(app, c, juror, round, p.pageId, 7, Some("10"), Some(criterion))
        def marks = org.intracer.wmua.CriteriaRate.getRates(p.getId).map(_.rate)
        (status(old) === CONFLICT) and (error(old) === "round_rating_changed") and (marks must beEmpty) and
          (status(tileVote(app, c, juror, round, p.pageId, 3, Some("5"), Some(criterion))) === OK) and (marks === Seq(3))
      }
    }
  }

  "the large view's vote [J-40]" should {

    "show the same file again saying the rating changed, storing nothing, for a page of the old vote type or highest rate; take the current rating" in {
      testDbApp { app =>
        val c = phaseContest()
        val juror = c.jurors.head
        val binary = roundIn(c, Phase.Open)
        val rated = ratedAs(roundIn(c, Phase.Open), Rated5)
        val Seq(a, b) = rows(binary, juror).take(2)
        val p = rows(rated, juror).head
        change(c, binary, Rated5)
        change(c, rated, Rated10)
        val oldType = largeVote(app, c, juror, binary, a.pageId, 1, Some("1"))
        val oldMax = largeVote(app, c, juror, rated, p.pageId, 3, Some("5"))
        def sameFile(result: Future[Result], pageId: Long) =
          (status(result) === SEE_OTHER) and (redirectLocation(result) must beSome(contain(s"/pageid/$pageId"))) and
            (flash(result).get(LargeViewController.VoteRatingChanged) must beSome)
        sameFile(oldType, a.pageId) and sameFile(oldMax, p.pageId) and
          (rateOf(binary, juror, a.pageId) === Some(0)) and (rateOf(rated, juror, p.pageId) === Some(0)) and {
            val current = largeVote(app, c, juror, binary, b.pageId, 4, Some("5"))
            (status(current) === SEE_OTHER) and (flash(current).get(
              LargeViewController.VoteRatingChanged) must beNone) and
              (rateOf(binary, juror, b.pageId) === Some(4))
          } and {
            status(largeVote(app, c, juror, rated, p.pageId, 8, Some("10")))
            rateOf(rated, juror, p.pageId) === Some(8)
          }
      }
    }

    "say on the file shown again what the round's rating is now" in {
      testDbApp { app =>
        val c = phaseContest()
        val juror = c.jurors.head
        val round = roundIn(c, Phase.Open)
        val p = rows(round, juror).head
        change(c, round, Rated5)
        val path = s"/large/round/${round.getId}/user/${juror.getId}/pageid/${p.pageId}"
        val result = route(app,
          signed(FakeRequest(GET, path), juror, c).withFlash(LargeViewController.VoteRatingChanged -> "1")
            .withCSRFToken)
          .get
        val note = Option(Jsoup.parse(contentAsString(result)).getElementById("vote-rating-changed"))
        (status(result) === OK) and (note.map(_.attr("role")) must beSome("status")) and
          (note.map(_.text) must beSome(contain("1-5 rating")))
      }
    }

    "not ask for a vote again on a round changed to comments only, which takes none" in {
      testDbApp { app =>
        val c = phaseContest()
        val juror = c.jurors.head
        val round = roundIn(c, Phase.Open)
        val p = rows(round, juror).head
        change(c, round, Round.commentsOnlyRound)
        val path = s"/large/round/${round.getId}/user/${juror.getId}/pageid/${p.pageId}"
        val result = route(app,
          signed(FakeRequest(GET, path), juror, c).withFlash(LargeViewController.VoteRatingChanged -> "1")
            .withCSRFToken)
          .get
        val note = Option(Jsoup.parse(contentAsString(result)).getElementById("vote-rating-changed")).map(_.text)
        (status(result) === OK) and
          (note must beSome(
            "Your vote wasn't saved: this round's rating has changed and is now Comments only, so it no longer takes votes."))
      }
    }

    "refuse a clear from a page of the old rating too, leaving the vote" in {
      testDbApp { app =>
        val c = phaseContest()
        val juror = c.jurors.head
        val round = ratedAs(roundIn(c, Phase.Open), Rated5)
        val p = rows(round, juror).head
        change(c, round, Rated10)
        status(largeVote(app, c, juror, round, p.pageId, 6, Some("10"))) must_=== SEE_OTHER
        val cleared = largeVote(app, c, juror, round, p.pageId, 0, Some("5"))
        (status(cleared) === SEE_OTHER) and (flash(cleared).get(LargeViewController.VoteRatingChanged) must beSome) and
          (redirectLocation(cleared) must beSome(contain(s"/pageid/${p.pageId}"))) and (rateOf(round, juror,
            p.pageId) === Some(6))
      }
    }

    // A form without the field: a page opened before the release (the maintainer's decision of 2026-12-05: always
    // refused). The same file's large view again, rendered by this build (its form has the field), saying that the page
    // was out of date; never that the rating changed, which it may not have
    "show the same file again saying the page was out of date, storing nothing, for a form without the field, on a round never changed and on one changed" in {
      testDbApp { app =>
        val c = phaseContest()
        val juror = c.jurors.head
        val never = roundIn(c, Phase.Open)
        val changed = change(c, roundIn(c, Phase.Open), Rated5)
        val p = rows(never, juror).head
        val q = rows(changed, juror).head
        def outdated(result: Future[Result], pageId: Long) =
          (status(result) === SEE_OTHER) and (redirectLocation(result) must beSome(contain(s"/pageid/$pageId"))) and
            (flash(result).get(LargeViewController.VoteOutdated) must beSome) and
            (flash(result).get(LargeViewController.VoteRatingChanged) must beNone)
        outdated(largeVote(app, c, juror, never, p.pageId, 1, None), p.pageId) and (rateOf(never, juror,
          p.pageId) === Some(0)) and
          outdated(largeVote(app, c, juror, changed, q.pageId, 1, None), q.pageId) and (rateOf(changed, juror,
            q.pageId) === Some(0)) and
          // a clear the same way: a vote stored with its rating first, then kept
          {
            val voted = rows(never, juror)(1)
            status(largeVote(app, c, juror, never, voted.pageId, 1, Some("1"))) must_=== SEE_OTHER
            (rateOf(never, juror, voted.pageId) === Some(1)) and
              outdated(largeVote(app, c, juror, never, voted.pageId, 0, None), voted.pageId) and
              (rateOf(never, juror, voted.pageId) === Some(1))
          } and {
            // and a criterion's mark
            val criteriaRound = ratedAs(roundIn(c, Phase.Open), Rated10, criteria(2))
            val r = rows(criteriaRound, juror).head
            outdated(largeVote(app, c, juror, criteriaRound, r.pageId, 7, None, Some(criteria(2).head)), r.pageId) and
              (org.intracer.wmua.CriteriaRate.getRates(r.getId) must beEmpty)
          } and {
            // the page reloaded: its form names the rating, and the vote is stored
            status(largeVote(app, c, juror, never, p.pageId, 1, Some("1")))
            rateOf(never, juror, p.pageId) === Some(1)
          }
      }
    }

    "say on the file shown again that the page was out of date, as a status region; on a comments-only round, that it takes no votes" in {
      testDbApp { app =>
        val c = phaseContest()
        val juror = c.jurors.head
        val round = roundIn(c, Phase.Open)
        val other = change(c, roundIn(c, Phase.Open), Round.commentsOnlyRound)
        def note(r: Round) = {
          val path = s"/large/round/${r.getId}/user/${juror.getId}/pageid/${rows(r, juror).head.pageId}"
          val result = route(app,
            signed(FakeRequest(GET, path), juror, c).withFlash(LargeViewController.VoteOutdated -> "1")
              .withCSRFToken)
            .get
          status(result) must_=== OK
          val page = Jsoup.parse(contentAsString(result))
          (Option(page.getElementById("vote-outdated")), Option(page.getElementById("vote-rating-changed")))
        }
        val (shown, notChanged) = note(round)
        val (comments, _) = note(other)
        (shown.map(_.attr("role")) must beSome("status")) and
          (shown.map(_.text) must beSome(
            "Your vote wasn't saved: the page was out of date. It shows the round as it is now: vote again.")) and
          (notChanged must beNone) and
          (comments.map(_.text) must beSome(
            "Your vote wasn't saved: the page was out of date. This round takes comments only, no votes."))
      }
    }

    "answer a form without the field as today when the round is closed (the round's checks first)" in {
      testDbApp { app =>
        val c = phaseContest()
        val juror = c.jurors.head
        val round = roundIn(c, Phase.Stopped)
        val p = rows(round, juror).head
        val closed = largeVote(app, c, juror, round, p.pageId, 1, None)
        (status(closed) === SEE_OTHER) and (redirectLocation(closed) must beSome(
          not(contain(s"/pageid/${p.pageId}")))) and
          (flash(closed).get(LargeViewController.VoteOutdated) must beNone) and (rateOf(round, juror, p.pageId) === Some(
            0))
      }
    }

    "refuse a value that is no rating as a bad request page" in {
      testDbApp { app =>
        val c = phaseContest()
        val juror = c.jurors.head
        val round = roundIn(c, Phase.Open)
        val p = rows(round, juror).head
        val unknown = largeVote(app, c, juror, round, p.pageId, 1, Some("2"))
        val word = largeVote(app, c, juror, round, p.pageId, 1, Some("yes"))
        (status(unknown) === BAD_REQUEST) and (status(word) === BAD_REQUEST) and
          (contentAsString(word) must not(contain("yes"))) and (rateOf(round, juror, p.pageId) === Some(0))
      }
    }

    "refuse a criterion's mark from a page of the old highest rate, storing nothing" in {
      testDbApp { app =>
        val c = phaseContest()
        val juror = c.jurors.head
        val round = ratedAs(roundIn(c, Phase.Open), Rated10, criteria(2))
        val p = rows(round, juror).head
        val criterion = criteria(2).head
        change(c, round, Rated5, criteria = Some(criteria(2)))
        val old = largeVote(app, c, juror, round, p.pageId, 7, Some("10"), Some(criterion))
        def marks = org.intracer.wmua.CriteriaRate.getRates(p.getId).map(_.rate)
        (status(old) === SEE_OTHER) and (flash(old).get(
          LargeViewController.VoteRatingChanged) must beSome) and (marks must beEmpty) and {
          status(largeVote(app, c, juror, round, p.pageId, 3, Some("5"), Some(criterion)))
          marks === Seq(3)
        }
      }
    }

    "carry the page's rating in the vote form, beside its CSRF token" in {
      testDbApp { app =>
        val c = phaseContest()
        val juror = c.jurors.head
        val round = ratedAs(roundIn(c, Phase.Open), Rated5)
        val p = rows(round, juror).head
        val page = get(app, c, juror, s"/large/round/${round.getId}/user/${juror.getId}/pageid/${p.pageId}")
        page.select("#vote-form input[name=rates]").attr("value") === "5"
      }
    }
  }

  // A request that names no rating from one who may not vote, or on a round that takes no vote now, gets the answer it
  // got before the rule: authorization and the round's checks come first, so it never learns more than before (never
  // invalid_rate, never the "out of date" note), and nothing is stored
  "a vote that names no rating, from one who may not vote or on a round that takes none now [J-40]" should {

    def noVotes(r: Round) = VoteJdbc.byRound(r.getId).map(_.rate).toSet === Set(0)

    def notOutdated(result: Future[Result]) =
      flash(result).get(LargeViewController.VoteOutdated) must beNone

    "be answered as signed out: 401 in the gallery, the sign-in page from the large view" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        val p = rows(round, c.jurors.head).head
        val tile = route(app,
          FakeRequest(POST, s"/rate/round/${round.getId}/pageid/${p.pageId}/select/1")
            .withHeaders("X-Requested-With" -> "XMLHttpRequest").withCSRFToken)
          .get
        val large = route(app,
          FakeRequest(POST, s"/large/round/${round.getId}/pageid/${p.pageId}/select/1")
            .withFormUrlEncodedBody().withCSRFToken)
          .get
        (status(tile) === UNAUTHORIZED) and (error(tile) === "unauthenticated") and
          (status(large) === SEE_OTHER) and (redirectLocation(large) must beSome(
            startWith(routes.LoginController.login(None).url))) and
          notOutdated(large) and noVotes(round)
      }
    }

    "be refused to an organizer of the contest (403)" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        val p = rows(round, c.jurors.head).head
        val tile = tileVote(app, c, c.organizer, round, p.pageId, 1, None)
        val large = largeVote(app, c, c.organizer, round, p.pageId, 1, None)
        (status(tile) === FORBIDDEN) and (error(tile) === "forbidden") and
          (status(large) === FORBIDDEN) and noVotes(round)
      }
    }

    "be refused to a member of another contest (403)" in {
      testDbApp { app =>
        val c = phaseContest()
        val other = phaseContest("WLE", "Poland")
        val round = roundIn(c, Phase.Open)
        val p = rows(round, c.jurors.head).head
        val tile = tileVote(app, other, other.jurors.head, round, p.pageId, 1, None)
        val large = largeVote(app, other, other.jurors.head, round, p.pageId, 1, None)
        (status(tile) === FORBIDDEN) and (error(tile) === "forbidden") and
          (status(large) === FORBIDDEN) and noVotes(round)
      }
    }

    // The vote permission is the round's contest's (User.mayVoteIn): such a juror holds it. A request without the rating
    // gets the one answer everyone holding it gets, before any vote row is read (as a wrong rating's 409): it tells them
    // nothing about the round or the file, less than the 404 a request with the rating gets
    "be answered to a juror of the contest who is not the round's as to any holder of the vote permission (400 invalid_rate; the out-of-date page, then the round's refusal)" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        val outside = User.create(User("outside.juror@example.com", "outside.juror@example.com", None, Set("jury"),
          Some("hash"), c.contest.id))
        val p = rows(round, c.jurors.head).head
        val tile = tileVote(app, c, outside, round, p.pageId, 1, None)
        val large = largeVote(app, c, outside, round, p.pageId, 1, None)
        val shown = redirectLocation(large).map(path =>
          status(route(app, signed(FakeRequest(GET, path), outside, c).withCSRFToken).get))
        (status(tile) === BAD_REQUEST) and (error(tile) === "invalid_rate") and
          (status(large) === SEE_OTHER) and (redirectLocation(large) must beSome(contain(s"/pageid/${p.pageId}"))) and
          (flash(large).get(LargeViewController.VoteOutdated) must beSome) and
          (shown must beSome(FORBIDDEN)) and noVotes(round) and
          (VoteJdbc.byRound(round.getId).exists(_.juryId == outside.getId) must beFalse)
      }
    }

    "be answered round_paused on a round paused for its jurors, and in the large view as before (the list's first page)" in {
      testDbApp { app =>
        val c = phaseContest()
        val juror = c.jurors.head
        val round = roundIn(c, Phase.HeldOpen)
        val p = rows(round, juror).head
        val tile = tileVote(app, c, juror, round, p.pageId, 1, None)
        val large = largeVote(app, c, juror, round, p.pageId, 1, None)
        (status(tile) === CONFLICT) and (error(tile) === "round_paused") and
          (status(large) === SEE_OTHER) and (redirectLocation(large) must beSome(
            not(contain(s"/pageid/${p.pageId}")))) and
          notOutdated(large) and noVotes(round)
      }
    }

    "be answered round_closed to a juror stopped on the round, and in the large view as before (the list's first page)" in {
      testDbApp { app =>
        val c = phaseContest()
        val juror = c.jurors.head
        val round = roundIn(c, Phase.Open)
        val p = rows(round, juror).head
        RoundUser.setActive(round.getId, juror.getId, active = false)
        val tile = tileVote(app, c, juror, round, p.pageId, 1, None)
        val large = largeVote(app, c, juror, round, p.pageId, 1, None)
        (status(tile) === CONFLICT) and (error(tile) === "round_closed") and
          (status(large) === SEE_OTHER) and (redirectLocation(large) must beSome(
            not(contain(s"/pageid/${p.pageId}")))) and
          notOutdated(large) and noVotes(round)
      }
    }
  }

  "the jurors' notice that the round's rating changed [J-40]" should {

    "show a juror with no cast vote, on the round's gallery, the rating now and before and the date, never who changed it" in {
      testDbApp { app =>
        val c = phaseContest()
        val juror = c.jurors.head
        val round = change(c, roundIn(c, Phase.Open), Rated5)
        val shown = notice(gallery(app, c, juror, round, juror))
        (shown.map(_.attr("role")) must beSome("status")) and
          (shown.map(_.text) must beSome(contain("1-5 rating") and contain("Yes/No") and contain(today))) and
          (shown.map(_.text) must beSome(not(contain(c.admin.email)) and not(contain(c.admin.fullname))))
      }
    }

    "say the rating now as the round has it, not as the log entry's `to`; what it was from the entry" in {
      testDbApp { app =>
        val c = phaseContest()
        val juror = c.jurors.head
        val round = change(c, roundIn(c, Phase.Open), Rated5)
        // written since by another path than the section's, which logs no `rating` entry
        val now = ratedAs(round, Rated10)
        notice(gallery(app, c, juror, now, juror)).map(_.text) must beSome(
          contain("1-10 rating") and contain("Yes/No") and
            not(contain("1-5 rating")))
      }
    }

    "show it on a yes/no round's gallery too (a rated round made yes/no)" in {
      testDbApp { app =>
        val c = phaseContest()
        val juror = c.jurors.head
        val round = change(c, ratedAs(roundIn(c, Phase.Open), Rated5), Round.binaryRound)
        notice(gallery(app, c, juror, round, juror)).map(_.text) must beSome(contain("Yes/No") and contain("1-5 rating"))
      }
    }

    "be gone after the juror's first vote in the round, and stay for a juror who has not voted" in {
      testDbApp { app =>
        val c = phaseContest()
        val juror = c.jurors.head
        val round = change(c, roundIn(c, Phase.Open), Rated5)
        val before = notice(gallery(app, c, juror, round, juror))
        status(tileVote(app, c, juror, round, rows(round, juror).last.pageId, 3, Some("5"))) must_=== OK
        (before must beSome) and (notice(gallery(app, c, juror, round, juror)) must beNone) and
          // the other juror has not voted: still told
          (notice(gallery(app, c, c.jurors(1), round, c.jurors(1))) must beSome)
      }
    }

    "be gone for a juror whose only cast vote is a criterion's mark (a partly rated vote, its own rate 0)" in {
      testDbApp { app =>
        val c = phaseContest()
        val juror = c.jurors.head
        val round = change(c, ratedAs(roundIn(c, Phase.Open), Rated10, criteria(2)), Rated5, criteria = Some(criteria(2)))
        val before = notice(gallery(app, c, juror, round, juror))
        DB.localTx { implicit s =>
          sql"""INSERT INTO criteria_rate (vote_id, criterion_id, rate)
                VALUES (${rows(round, juror).head.getId}, ${criteria(2).head}, 3)""".update(): Unit
        }
        (before must beSome) and (rows(round, juror).map(_.rate).toSet === Set(0)) and
          (notice(gallery(app, c, juror, round, juror)) must beNone)
      }
    }

    "be gone for a juror whose only cast vote was moved aside (its file deleted on Commons)" in {
      testDbApp { app =>
        val c = phaseContest()
        val juror = c.jurors.head
        val round = change(c, roundIn(c, Phase.Open), Rated5)
        val before = notice(gallery(app, c, juror, round, juror))
        DB.localTx { implicit s =>
          val id = rows(round, juror).head.getId
          sql"INSERT INTO vote_aside SELECT * FROM vote WHERE id = $id".update()
          sql"UPDATE vote_aside SET rate = 3 WHERE id = $id".update()
          sql"DELETE FROM vote WHERE id = $id".update(): Unit
        }
        (before must beSome) and (rows(round, juror).map(_.rate).toSet === Set(0)) and
          (notice(gallery(app, c, juror, round, juror)) must beNone)
      }
    }

    "be shown on the juror's own comments report and file list of the round too, not on an organizer's view of them" in {
      testDbApp { app =>
        val c = phaseContest()
        val juror = c.jurors.head
        val round = change(c, roundIn(c, Phase.Open), Rated5)
        val comments = s"/comments/round/${round.getId}/user/${juror.getId}/page/1"
        val files = s"/filelist/round/${round.getId}/user/${juror.getId}/page/1"
        (notice(get(app, c, juror, comments)).map(_.text) must beSome(contain("1-5 rating"))) and
          (notice(get(app, c, juror, files)).map(_.text) must beSome(contain("1-5 rating"))) and
          (notice(get(app, c, c.organizer, comments)) must beNone) and (notice(
            get(app, c, c.organizer, files)) must beNone)
      }
    }

    "not be shown on a round never changed, nor for a change of another round" in {
      testDbApp { app =>
        val c = phaseContest()
        val juror = c.jurors.head
        val never = roundIn(c, Phase.Open)
        change(c, roundIn(c, Phase.Open), Rated5)
        notice(gallery(app, c, juror, never, juror)) must beNone
      }
    }

    "not be shown to an organizer or an admin viewing a juror's files" in {
      testDbApp { app =>
        val c = phaseContest()
        val juror = c.jurors.head
        val round = change(c, roundIn(c, Phase.Open), Rated5)
        (notice(gallery(app, c, c.organizer, round, juror)) must beNone) and (notice(
          gallery(app, c, c.admin, round, juror)) must beNone)
      }
    }

    "not be shown on the large view, which reads nothing for it" in {
      testDbApp { app =>
        val c = phaseContest()
        val juror = c.jurors.head
        val round = change(c, roundIn(c, Phase.Open), Rated5)
        val p = rows(round, juror).head
        notice(get(app, c, juror, s"/large/round/${round.getId}/user/${juror.getId}/pageid/${p.pageId}")) must beNone
      }
    }

    s"not be shown for a change older than the contest's ${RoundRatingChanges.RecentEntries} newest entries (the read's bound)" in {
      testDbApp { app =>
        val c = phaseContest()
        val juror = c.jurors.head
        val round = change(c, roundIn(c, Phase.Open), Rated5)
        val before = notice(gallery(app, c, juror, round, juror))
        DB.localTx { implicit s =>
          (1 to RoundRatingChanges.RecentEntries).foreach(_ =>
            ContestChangeJdbc.create(Some(c.id), None, c.admin.getId, ContestChangeJdbc.Identity))
        }
        (before must beSome) and (notice(gallery(app, c, juror, round, juror)) must beNone)
      }
    }
  }
}
