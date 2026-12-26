package controllers
package gallery.votes

import controllers.gallery.votes.VoteRatingGuardFixture.{
  Fixture,
  build,
  error,
  gallery,
  get,
  largeVote,
  notice,
  rateOf,
  rows,
  signed,
  tileVote,
  today
}
import db.scalikejdbc._
import org.jsoup.Jsoup
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import testkit.FixtureRows
import testkit.ReadOnlyFixtureSpec

import scala.concurrent.Future

/** A vote from a page of a round's old rating, read ([[VoteRatingGuardSpec]]'s rule): the refusals that store nothing
  * (a value that is no rating, a closed or paused round, a juror stopped on it, one who may not vote), the large
  * view's notes on a file shown again, the vote form's rating, and where the jurors' notice that the rating changed is
  * shown and where not, on a contest with a round in each state they read. Its examples only read: the contest is
  * built once ([[testkit.ReadOnlyFixtureSpec]]); those that store a vote, or that need one stored first, stay in
  * [[VoteRatingGuardSpec]].
  */
class VoteRatingGuardReadSpec extends ReadOnlyFixtureSpec[Fixture] {

  override protected def buildFixture(app: Application): Fixture = build()

  override protected def fixtureRows(f: Fixture): FixtureRows.Roots =
    f.c.rows ++ f.other.rows ++ FixtureRows.Roots(accounts = Set(f.outside.getId))

  "the gallery's tile vote [J-40]" should {

    "answer a request that names no rating as today when the round is closed (the round's checks first)" in {
      readApp { app =>
        val f = fixture
        val c = f.c
        val juror = c.jurors.head
        val round = f.stopped
        val p = rows(round, juror).head
        val closed = tileVote(app, c, juror, round, p.pageId, 1, None)
        (status(closed) === CONFLICT) and (error(closed) === "round_closed") and
          (rateOf(round, juror, p.pageId) === Some(0))
      }
    }

    "refuse a value that is no rating as a bad request, with no request text" in {
      readApp { app =>
        val f = fixture
        val c = f.c
        val juror = c.jurors.head
        val round = f.open
        val p = rows(round, juror).head
        val unknown = tileVote(app, c, juror, round, p.pageId, 1, Some("2"))
        val word = tileVote(app, c, juror, round, p.pageId, 1, Some("yes"))
        (status(unknown) === BAD_REQUEST) and (error(unknown) === "invalid_rates") and
          (status(word) === BAD_REQUEST) and (contentAsString(word) must not(contain("yes"))) and
          (rateOf(round, juror, p.pageId) === Some(0))
      }
    }
  }

  "the large view's vote [J-40]" should {

    "say on the file shown again what the round's rating is now" in {
      readApp { app =>
        val f = fixture
        val c = f.c
        val juror = c.jurors.head
        val round = f.changed5
        val p = rows(round, juror).head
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
      readApp { app =>
        val f = fixture
        val c = f.c
        val juror = c.jurors.head
        val round = f.commentsOnly
        val p = rows(round, juror).head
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

    "say on the file shown again that the page was out of date, as a status region; on a comments-only round, that it takes no votes" in {
      readApp { app =>
        val f = fixture
        val c = f.c
        val juror = c.jurors.head
        val round = f.open
        val other = f.commentsOnly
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
      readApp { app =>
        val f = fixture
        val c = f.c
        val juror = c.jurors.head
        val round = f.stopped
        val p = rows(round, juror).head
        val closed = largeVote(app, c, juror, round, p.pageId, 1, None)
        (status(closed) === SEE_OTHER) and
          (redirectLocation(closed) must beSome(not(contain(s"/pageid/${p.pageId}")))) and
          (flash(closed).get(LargeViewController.VoteOutdated) must beNone) and
          (rateOf(round, juror, p.pageId) === Some(0))
      }
    }

    "refuse a value that is no rating as a bad request page" in {
      readApp { app =>
        val f = fixture
        val c = f.c
        val juror = c.jurors.head
        val round = f.open
        val p = rows(round, juror).head
        val unknown = largeVote(app, c, juror, round, p.pageId, 1, Some("2"))
        val word = largeVote(app, c, juror, round, p.pageId, 1, Some("yes"))
        (status(unknown) === BAD_REQUEST) and (status(word) === BAD_REQUEST) and
          (contentAsString(word) must not(contain("yes"))) and (rateOf(round, juror, p.pageId) === Some(0))
      }
    }

    "carry the page's rating in the vote form, beside its CSRF token" in {
      readApp { app =>
        val f = fixture
        val c = f.c
        val juror = c.jurors.head
        val round = f.rated5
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
      readApp { app =>
        val f = fixture
        val c = f.c
        val round = f.open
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
      readApp { app =>
        val f = fixture
        val c = f.c
        val round = f.open
        val p = rows(round, c.jurors.head).head
        val tile = tileVote(app, c, c.organizer, round, p.pageId, 1, None)
        val large = largeVote(app, c, c.organizer, round, p.pageId, 1, None)
        (status(tile) === FORBIDDEN) and (error(tile) === "forbidden") and
          (status(large) === FORBIDDEN) and noVotes(round)
      }
    }

    "be refused to a member of another contest (403)" in {
      readApp { app =>
        val f = fixture
        val c = f.c
        val other = f.other
        val round = f.open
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
      readApp { app =>
        val f = fixture
        val c = f.c
        val round = f.open
        val outside = f.outside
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
      readApp { app =>
        val f = fixture
        val c = f.c
        val juror = c.jurors.head
        val round = f.held
        val p = rows(round, juror).head
        val tile = tileVote(app, c, juror, round, p.pageId, 1, None)
        val large = largeVote(app, c, juror, round, p.pageId, 1, None)
        (status(tile) === CONFLICT) and (error(tile) === "round_paused") and
          (status(large) === SEE_OTHER) and
          (redirectLocation(large) must beSome(not(contain(s"/pageid/${p.pageId}")))) and
          notOutdated(large) and noVotes(round)
      }
    }

    "be answered round_closed to a juror stopped on the round, and in the large view as before (the list's first page)" in {
      readApp { app =>
        val f = fixture
        val c = f.c
        val juror = c.jurors.head
        val round = f.jurorStopped
        val p = rows(round, juror).head
        val tile = tileVote(app, c, juror, round, p.pageId, 1, None)
        val large = largeVote(app, c, juror, round, p.pageId, 1, None)
        (status(tile) === CONFLICT) and (error(tile) === "round_closed") and
          (status(large) === SEE_OTHER) and
          (redirectLocation(large) must beSome(not(contain(s"/pageid/${p.pageId}")))) and
          notOutdated(large) and noVotes(round)
      }
    }
  }

  "the jurors' notice that the round's rating changed [J-40]" should {

    "show a juror with no cast vote, on the round's gallery, the rating now and before and the date, never who changed it" in {
      readApp { app =>
        val f = fixture
        val c = f.c
        val juror = c.jurors.head
        val round = f.changed5
        val shown = notice(gallery(app, c, juror, round, juror))
        (shown.map(_.attr("role")) must beSome("status")) and
          (shown.map(_.text) must beSome(contain("1-5 rating") and contain("Yes/No") and contain(today))) and
          (shown.map(_.text) must beSome(not(contain(c.admin.email)) and not(contain(c.admin.fullname))))
      }
    }

    "say the rating now as the round has it, not as the log entry's `to`; what it was from the entry" in {
      readApp { app =>
        val f = fixture
        val c = f.c
        val juror = c.jurors.head
        // written since by another path than the section's, which logs no `rating` entry
        val now = f.changed5Rated10
        notice(gallery(app, c, juror, now, juror)).map(_.text) must beSome(
          contain("1-10 rating") and contain("Yes/No") and
            not(contain("1-5 rating")))
      }
    }

    "show it on a yes/no round's gallery too (a rated round made yes/no)" in {
      readApp { app =>
        val f = fixture
        val c = f.c
        val juror = c.jurors.head
        val round = f.madeBinary
        notice(gallery(app, c, juror, round, juror)).map(_.text) must beSome(contain("Yes/No") and contain("1-5 rating"))
      }
    }

    "be shown on the juror's own comments report and file list of the round too, not on an organizer's view of them" in {
      readApp { app =>
        val f = fixture
        val c = f.c
        val juror = c.jurors.head
        val round = f.changed5
        val comments = s"/comments/round/${round.getId}/user/${juror.getId}/page/1"
        val files = s"/filelist/round/${round.getId}/user/${juror.getId}/page/1"
        (notice(get(app, c, juror, comments)).map(_.text) must beSome(contain("1-5 rating"))) and
          (notice(get(app, c, juror, files)).map(_.text) must beSome(contain("1-5 rating"))) and
          (notice(get(app, c, c.organizer, comments)) must beNone) and (notice(
            get(app, c, c.organizer, files)) must beNone)
      }
    }

    "not be shown on a round never changed, nor for a change of another round" in {
      readApp { app =>
        val f = fixture
        val c = f.c
        val juror = c.jurors.head
        val never = f.open
        // another round of the contest changed: the fixture's changed5
        notice(gallery(app, c, juror, never, juror)) must beNone
      }
    }

    "not be shown to an organizer or an admin viewing a juror's files" in {
      readApp { app =>
        val f = fixture
        val c = f.c
        val juror = c.jurors.head
        val round = f.changed5
        (notice(gallery(app, c, c.organizer, round, juror)) must beNone) and (notice(
          gallery(app, c, c.admin, round, juror)) must beNone)
      }
    }

    "not be shown on the large view, which reads nothing for it" in {
      readApp { app =>
        val f = fixture
        val c = f.c
        val juror = c.jurors.head
        val round = f.changed5
        val p = rows(round, juror).head
        notice(get(app, c, juror, s"/large/round/${round.getId}/user/${juror.getId}/pageid/${p.pageId}")) must beNone
      }
    }
  }
}
