package controllers
package gallery.votes

import controllers.gallery.votes.VoteRatingGuardFixture.{
  Rated10,
  Rated5,
  change,
  criteria,
  error,
  gallery,
  largeVote,
  notice,
  rateOf,
  ratedAs,
  rows,
  tileVote
}
import db.scalikejdbc._
import flow.Phase
import play.api.mvc.Result
import scalikejdbc._
import testkit.{AppDbSpec, RoundPhaseFixtures}

import scala.concurrent.Future

/** A vote from a page that shows a round's old rating is refused, and jurors are told that the rating changed
  * (docs/plans/2026-12-04-jurors-and-voting.md, task 8b; Review Focus 6). Each vote request names the rating its page
  * showed (the round's rates id): the gallery's tile votes as the query's `rates`, the large view's vote form as its
  * field `rates`. A different one is refused under the vote's gate, nothing stored; a request that names none (a page
  * opened before the release) is always refused before the gate, nothing stored (the maintainer's decision of
  * 2026-12-05). A juror of the round with no cast vote in it sees, on the round's galleries,
  * what changed and when, until their first vote; never an organizer or admin viewing a juror's files; never on the
  * large view (the voting loop: no read added there). The examples that only read are [[VoteRatingGuardReadSpec]]'s;
  * here those that store a vote, or that need one stored first.
  */
class VoteRatingGuardSpec extends AppDbSpec with RoundPhaseFixtures {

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
          (status(tileVote(app, c, juror, binary, b.pageId, 4, Some("5"))) === OK) and
          (rateOf(binary, juror, b.pageId) === Some(4)) and
          (status(tileVote(app, c, juror, rated, p.pageId, 8, Some("10"))) === OK) and
          (rateOf(rated, juror, p.pageId) === Some(8))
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
        (status(cleared) === CONFLICT) and (error(cleared) === "round_rating_changed") and
          (rateOf(round, juror, p.pageId) === Some(6))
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
        (status(unchanged) === BAD_REQUEST) and (error(unchanged) === "invalid_rate") and
          (rateOf(never, juror, p.pageId) === Some(0)) and
          (status(after) === BAD_REQUEST) and (error(after) === "invalid_rate") and
          (rateOf(changed, juror, q.pageId) === Some(0)) and
          // the same page's vote with its rating is stored
          (status(tileVote(app, c, juror, never, p.pageId, 1, Some("1"))) === OK) and
          (rateOf(never, juror, p.pageId) === Some(1))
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
        (status(cleared) === BAD_REQUEST) and (error(cleared) === "invalid_rate") and
          (rateOf(round, juror, p.pageId) === Some(1))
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
          (redirectLocation(cleared) must beSome(contain(s"/pageid/${p.pageId}"))) and
          (rateOf(round, juror, p.pageId) === Some(6))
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
        outdated(largeVote(app, c, juror, never, p.pageId, 1, None), p.pageId) and
          (rateOf(never, juror, p.pageId) === Some(0)) and
          outdated(largeVote(app, c, juror, changed, q.pageId, 1, None), q.pageId) and
          (rateOf(changed, juror, q.pageId) === Some(0)) and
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
  }

  "the jurors' notice that the round's rating changed [J-40]" should {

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
