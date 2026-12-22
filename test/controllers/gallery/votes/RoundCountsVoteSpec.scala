package controllers
package gallery.votes

import db.scalikejdbc.RoundCounts.Counts
import db.scalikejdbc._
import org.intracer.wmua._
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import services.counts.RoundCountsRecompute
import testkit.TestData
import testkit.Unique
import testkit.{AppDbSpec, SerialGroup}

import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}
import scala.concurrent.Future

/** Votes through the app's routes keep round_image's counts right (P2a, V89): the gallery's
  * vote (`selectWS`) and the large view's (`rateByPageId`), a file's and a criterion's, mark their
  * files, and after a recompute the counts equal the votes' (invariant 5, [[RoundImageInvariants]]);
  * the worst mark's way through both, and the vote gate. The counts' arithmetic (a rated round's
  * stars, half stars in stored units, a vote changed or repeated) is
  * [[db.scalikejdbc.round.files.RoundCountsSpec]]'s, on the votes' writes themselves.
  */
class RoundCountsVoteSpec extends AppDbSpec with SerialGroup {
  override protected def serialReason: String =
    "runs its work on threads of its own"

  private val recompute = new RoundCountsRecompute(RoundCountsRecompute.Settings(background = false))

  private case class Fixture(contest: ContestJury, round: Round, jurors: Seq[User], pages: Seq[Long]) {

    /** The page id of file `n` (1-3), allocated per example. */
    def p(n: Int): Long = pages(n - 1)

    /** The page ids of files `ns`, in that order. */
    def ps(ns: Int*): Seq[Long] = ns.map(p)
  }

  private var lastUser = 0

  /** A round of `rates` with two jurors and three files, each juror assigned every file. */
  private def fixture(rates: Rates, halfStar: Boolean = false, criteria: Seq[Long] = Nil,
      worstMark: Boolean = false): Fixture = {
    val contest = TestData.insertContest("WLE", 2024, "Ukraine")
    val round =
      TestData.insertRound(Round(None, 1, Some("Round"), contestId = contest.getId, rates = rates, active = true,
        halfStar = halfStar, criterionIds = criteria, worstMark = worstMark))
    val jurors = (1 to 2).map { _ =>
      lastUser += 1
      TestData.createAccount(
        User(s"Juror $lastUser", Unique.email(s"juror$lastUser"), None, Set("jury"), contestId = contest.id))
    }
    TestData.addRoundUsers(round, jurors.map(j => RoundUser(round.getId, j.getId, "jury", active = true)))
    val images = Unique.pageIds(3).map(id => Image(id, s"File:Image$id.jpg", None, None, 640, 480, Some(s"12-345-$id")))
    TestData.insertImages(images)
    TestData.insertVotes(for (j <- jurors; image <- images) yield Vote(image, j, round, rate = 0))
    recompute.untilClean()
    Fixture(contest, round, jurors, images.map(_.pageId))
  }

  private def post(app: Application, f: Fixture, juror: User, path: String, form: (String, String)*): Future[Result] =
    route(app,
      FakeRequest(POST, path)
        .withSession(Secured.UserName -> juror.email, Secured.CurrentContestId -> f.contest.getId.toString)
        .withHeaders("X-Requested-With" -> "XMLHttpRequest")
        .withFormUrlEncodedBody(form: _*)
        .withCSRFToken)
      .get

  /** The gallery's vote (tile-votes.js), and the large view's vote form, each naming the page's rating, the round's
    * (every vote names it: the query's `rates`, the form's field).
    */
  private def gallery(app: Application, f: Fixture, juror: User, pageId: Long, rate: Int) =
    post(app, f, juror, s"/rate/round/${f.round.getId}/pageid/$pageId/select/$rate?rates=${f.round.rates.id}")

  private def large(app: Application, f: Fixture, juror: User, pageId: Long, rate: Int,
      criterion: Option[Long] = None) =
    post(app, f, juror,
      s"/large/round/${f.round.getId}/pageid/$pageId/select/$rate" +
        criterion.fold("?rate=0")(c => s"?criteria=$c"),
      LargeViewController.RatesField -> f.round.rates.id.toString)

  private def entries(roundId: Long): Seq[Long] =
    sql"SELECT page_id FROM round_image_dirty WHERE round_id = $roundId ORDER BY page_id"
      .map(_.long(1)).list()

  private def counts(f: Fixture): Seq[Counts] = f.pages.map(p => RoundCounts.of(f.round.getId, p).get)

  /** After a recompute: the round clean, no violation (invariant 5 included). */
  private def recounted(f: Fixture) = {
    recompute.untilClean()
    (RoundCounts.isClean(f.round.getId) must beTrue) and (RoundImageInvariants.violations(f.round.getId) must beEmpty)
  }

  "a binary round's votes, from the gallery and the large view" should {
    "mark the files they change, and be counted by the recompute" in {
      testDbApp { app =>
        val f = fixture(Round.binaryRound)
        val Seq(j1, j2) = f.jurors
        val statuses = Seq(
          gallery(app, f, j1, f.p(1), 1), gallery(app, f, j1, f.p(2), -1), large(app, f, j2, f.p(1), 1),
          large(app, f, j2, f.p(3), -1)
        ).map(status(_))
        val marked = entries(f.round.getId)
        (statuses.forall(s => s == OK || s == SEE_OTHER) must beTrue) and (marked === f.ps(1, 2, 3)) and
          // shadow until P2b: the counts wait for the recompute
          (counts(f) === Seq.fill(3)(Counts(2, 0, 0, 0, 0))) and recounted(f) and
          (counts(f) === Seq(Counts(2, 2, 2, 0, 2), Counts(2, 1, 0, 1, -1), Counts(2, 1, 0, 1, -1)))
      }
    }
  }

  "a criteria round's votes" should {
    "count a vote once every criterion is rated, and its sum" in {
      testDbApp { app =>
        val f = fixture(Round.ratesById(10), criteria = Seq(1L, 2L))
        val Seq(j1, j2) = f.jurors
        status(large(app, f, j1, f.p(1), 6, criterion = Some(1L)))
        val partly = (entries(f.round.getId), { recompute.untilClean(); counts(f).head })
        Seq(large(app, f, j1, f.p(1), 8, criterion = Some(2L)), large(app, f, j2, f.p(1), 3, criterion = Some(1L)),
          large(app, f, j2, f.p(1), 4, criterion = Some(2L))).map(status(_))
        (partly === ((Nil, Counts(2, 0, 0, 0, 0)))) and recounted(f) and (counts(f).head === Counts(2, 2, 2, 0, 21))
      }
    }
  }

  private def rate(f: Fixture, juror: User, pageId: Long): Int =
    VoteJdbc.findBy(pageId, juror.getId, f.round.getId).get.rate

  "a rated round's worst mark (rate -1) [J-38]" should {
    "be taken from the gallery and the large view as -1, mark its file, count as voted and as a rejection" in {
      testDbApp { app =>
        val f = fixture(Round.ratesById(5), worstMark = true)
        val Seq(j1, j2) = f.jurors
        val statuses =
          Seq(gallery(app, f, j1, f.p(1), -1), large(app, f, j2, f.p(1), 4), large(app, f, j1, f.p(2), -1)).map(status(_))
        val marked = entries(f.round.getId)
        (statuses === Seq(OK, SEE_OTHER, SEE_OTHER)) and (marked === f.ps(1, 2)) and
          (Seq(rate(f, j1, f.p(1)), rate(f, j2, f.p(1)), rate(f, j1, f.p(2))) === Seq(-1, 4, -1)) and recounted(f) and
          // (assigned, voted, approvals, rejections, rate_sum): the grades' sum is rate_sum + rejections
          (counts(f) === Seq(Counts(2, 2, 1, 1, 3), Counts(2, 1, 0, 1, -1), Counts(2, 0, 0, 0, 0)))
      }
    }

    "be cleared apart (back to 0, unrated), the clear marking the file too" in {
      testDbApp { app =>
        val f = fixture(Round.ratesById(5), worstMark = true)
        val Seq(j1, _) = f.jurors
        status(gallery(app, f, j1, f.p(1), -1))
        recounted(f)
        status(large(app, f, j1, f.p(1), 0))
        val marked = entries(f.round.getId)
        (rate(f, j1, f.p(1)) === 0) and (marked === f.ps(1)) and recounted(f) and (counts(f).head === Counts(2, 0, 0, 0,
          0))
      }
    }

    "be refused with 400 in a rated round without the option, the vote left as it was" in {
      testDbApp { app =>
        val f = fixture(Round.ratesById(5))
        val Seq(j1, _) = f.jurors
        status(gallery(app, f, j1, f.p(1), 3))
        val tile = gallery(app, f, j1, f.p(1), -1)
        val largeView = large(app, f, j1, f.p(1), -1)
        (status(tile) === BAD_REQUEST) and (contentAsJson(tile) \ "error").as[String] === "invalid_rate" and
          (status(largeView) === BAD_REQUEST) and (rate(f, j1, f.p(1)) === 3)
      }
    }

    "be refused in a criteria round, whatever its stored option (its votes are per criterion)" in {
      testDbApp { app =>
        val f = fixture(Round.ratesById(10), criteria = Seq(1L, 2L), worstMark = true)
        val Seq(j1, _) = f.jurors
        (status(large(app, f, j1, f.p(1), -1, criterion = Some(1L))) === BAD_REQUEST) and
          (status(gallery(app, f, j1, f.p(1), -1)) === BAD_REQUEST) and (rate(f, j1, f.p(1)) === 0)
      }
    }

    "leave a yes/no round's -1, its no, as it was" in {
      testDbApp { app =>
        val f = fixture(Round.binaryRound)
        val Seq(j1, _) = f.jurors
        (status(gallery(app, f, j1, f.p(1), -1)) === OK) and (rate(f, j1, f.p(1)) === -1)
      }
    }
  }
  "a vote while a structural writer holds the round longer than the gate waits (the airtight pause)" should {
    "answer the gallery's 409 round_paused and the large view's same file again within the bound, never a server error" in {
      testDbApp { app =>
        val f = fixture(Round.binaryRound)
        val Seq(j1, _) = f.jurors
        val r = f.round.getId
        val ready = new CountDownLatch(1)
        val go = new CountDownLatch(1)
        val pool = Executors.newSingleThreadExecutor()
        // an import's step, say: the round for update for longer than Round.VoteGateWaitSeconds
        val holder = pool.submit(new Runnable {
          def run(): Unit = DB.localTx { implicit s =>
            RoundWrites.lock(Seq(r)); ready.countDown(); go.await(60, TimeUnit.SECONDS); ()
          }
        })
        try {
          ready.await(30, TimeUnit.SECONDS) must beTrue
          // both at once: each waits out the gate beside the other
          val t0 = System.nanoTime()
          val tile = gallery(app, f, j1, f.p(1), 1)
          val view = large(app, f, j1, f.p(2), 1)
          val (tileStatus, tileBody) = (status(tile), contentAsString(tile))
          val tileMs = (System.nanoTime() - t0) / 1000000L
          val (viewStatus, viewTo, viewFlash) =
            (status(view), redirectLocation(view), flash(view).get(LargeViewController.VoteBusy))
          go.countDown()
          holder.get(30, TimeUnit.SECONDS)
          (tileStatus === CONFLICT) and (tileBody must contain("round_paused")) and
            (tileMs must beLessThan(Round.VoteGateWaitSeconds * 1000L + 3000L)) and
            // the same file's large view (page 2), saying the vote wasn't saved
            (viewStatus === SEE_OTHER) and (viewTo.exists(_.contains(s"/pageid/${f.p(2)}")) must beTrue) and
            (viewTo.exists(_.startsWith("/large/")) must beTrue) and (viewFlash === Some("1")) and
            (rate(f, j1, f.p(1)) === 0) and (rate(f, j1, f.p(2)) === 0) and
            // the holder gone, the vote goes in
            (status(gallery(app, f, j1, f.p(1), 1)) === OK) and (rate(f, j1, f.p(1)) === 1)
        } finally { go.countDown(); pool.shutdownNow(): Unit }
      }
    }
  }
}
