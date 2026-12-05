package services

import controllers.{RoundController, RoundPhaseFixtures}
import db.scalikejdbc._
import flow.Phase
import org.intracer.wmua.AverageRule
import org.specs2.mutable.Specification
import org.specs2.specification.{BeforeAll, BeforeEach}
import play.api.libs.json.JsObject
import scalikejdbc._
import services.RoundService.{RatingChange, RatingSaved}
import services.distribution.{RoundDistributionHandler, RoundMembershipHandler}

import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}

/** The change of a given-out round's vote type and highest rate on "Jurors and voting", applied under the round's lock
  * (`RoundService.saveRating`; docs/plans/2026-12-04-jurors-and-voting.md, part 3, task 8; the states of
  * docs/plans/2026-12-01-rating-lock-new-rounds.md, "Tests"): saved in each open state, with the criteria and the worst
  * mark the round form's rule gives; refused in each other state with its key and nothing changed; and a vote racing
  * the change (db practices §7.6: two connections and `INNODB_TRX`'s `LOCK WAIT`).
  */
class RoundRatingChangeSpec extends Specification with TestDb with RoundPhaseFixtures with BeforeAll with BeforeEach {

  sequential

  override def beforeAll(): Unit = SharedTestDb.init()
  override protected def before: Any = SharedTestDb.truncateAll()

  private val Rated5  = Round.ratesById(5)
  private val Rated10 = Round.ratesById(10)

  private def stored(r: Round): Round = Round.findById(r.getId).get
  private def votes(r: Round): Seq[org.intracer.wmua.Vote] = VoteJdbc.byRound(r.getId)

  /** The round's entries of the Rating section's path, the newest first. */
  private def ratingEntries(r: Round): Seq[JsObject] =
    ContestChangeJdbc.findByRound(r.contestId, r.getId, 50).map(_.detail)
      .filter(d => (d \ "path").asOpt[String].contains(RoundChanges.Path.Rating))

  /** The settings the section saves, and whether the round is open, as stored. */
  private def settings(r: Round): (Int, AverageRule, Boolean, Seq[Long], Boolean, Option[String]) = {
    val s = stored(r)
    (s.rates.id, s.averageRule, s.worstMark, RoundCriterion.idsOf(r.getId), s.active, s.status)
  }

  private def rated(r: Round, rates: Rates = Rated5, criteria: Seq[Long] = Nil, worstMark: Boolean = false): Round = {
    DB.localTx { implicit s =>
      Round.updateRates(r.getId, rates)
      RoundCriterion.insert(r.getId, criteria)
      if (worstMark) Round.updateRound(r.getId, stored(r).copy(worstMark = true))
    }
    stored(r)
  }

  private def criteria(n: Int): Seq[Long] = CriterionJdbc.all().take(n).map(_.id)

  /** A change of the jurors per file or of the files that failed after saving: half applied. */
  private def halfApplied(c: PhaseContest, r: Round): Unit = DB.localTx { implicit s =>
    val state  = """{"phase": "remove", "committed": true, "sourceVersion": 999999}"""
    val params = s"""{"roundId": ${r.getId}, "previewJobId": 0, "action": "source_edit", "voted": "keep", "reason": "Why"}"""
    sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, status, params, state)
          VALUES (${RoundMembershipHandler.Kind}, ${c.id}, 'round', ${r.getId}, 'failed', $params, $state)""".update(): Unit
  }

  private def save(c: PhaseContest, r: Round, change: RatingChange): RatingSaved =
    RoundService.saveRating(r.getId, c.admin.id, change)

  /** The rating a vote's page showed: the round's `rates` when it was rendered. */
  private def shown(rates: Rates): Round.PageRating = Round.PageRating.Shown(rates.id)

  private def refusedFor(key: String, args: String*): RatingSaved =
    RatingSaved.Refused(RoundController.RatesLockedKey, key +: args)

  /** Three threads: a vote in progress, the change, and a vote arriving while both wait. */
  private def withPool[A](body: ExecutionContext => A): A = {
    val pool = Executors.newFixedThreadPool(3)
    try body(ExecutionContext.fromExecutor(pool))
    finally pool.shutdownNow(): Unit
  }

  "the Rating section's save of a round given out" should {

    "save a new rating of an open round with rows of rate 0 only, keep it open, and log it under its own path" in {
      val c     = phaseContest()
      val round = roundIn(c, Phase.Open)
      val rows  = votes(round)
      (rows must not(beEmpty)) and (rows.map(_.rate).toSet === Set(0)) and
        (save(c, round, RatingChange(rates = Some(Rated5))) === RatingSaved.Saved(ratingChanged = true)) and
        (settings(round) === ((5, AverageRule.Default, false, Nil, true, stored(round).status))) and
        (votes(round).map(_.rate).toSet === Set(0)) and
        (ratingEntries(round).map(e => (e \ "changed" \ "rates" \ "from").as[String] -> (e \ "changed" \ "rates" \ "to").as[String]) ===
          Seq(Round.binaryRound.name -> Rated5.name)) and
        // the round takes votes again, of the new rating
        (VoteJdbc.rateIfOpen(rows.head.pageId, rows.head.juryId, round.getId, 4, shown(Rated5)) === Right(1))
    }

    "save a new rating of a stopped round with no cast vote, and keep it stopped" in {
      val c     = phaseContest()
      val round = roundIn(c, Phase.Stopped)
      val before = stored(round)
      (save(c, round, RatingChange(rates = Some(Round.commentsOnlyRound))) === RatingSaved.Saved(ratingChanged = true)) and
        (stored(round).rates.id === Round.commentsOnlyRound.id) and (stored(round).active must beFalse) and
        (stored(round).status === before.status) and (ratingEntries(round).size === 1)
    }

    "drop the worst mark and clear the criteria when the rating becomes yes/no, as the round form's rule" in {
      val c       = phaseContest()
      val worst   = rated(roundIn(c, Phase.Stopped), worstMark = true)
      val withCri = rated(roundIn(c, Phase.Stopped), Rated10, criteria(2))
      (save(c, worst, RatingChange(rates = Some(Round.binaryRound), worstMark = Some(true))) === RatingSaved.Saved(true)) and
        (stored(worst).rates.id === Round.binaryRound.id) and (stored(worst).worstMark must beFalse) and
        (save(c, withCri, RatingChange(rates = Some(Round.binaryRound))) === RatingSaved.Saved(true)) and
        (stored(withCri).rates.id === Round.binaryRound.id) and (RoundCriterion.idsOf(withCri.getId) must beEmpty) and
        (stored(withCri).hasCriteria must beFalse)
    }

    "change the highest rate of a criteria round and keep its criteria, also while it is open" in {
      val c     = phaseContest()
      val round = rated(roundIn(c, Phase.Open), Rated10, criteria(2))
      (save(c, round, RatingChange(rates = Some(Rated5), criteria = Some(criteria(2)))) === RatingSaved.Saved(true)) and
        (stored(round).rates.id === 5) and (RoundCriterion.idsOf(round.getId) === criteria(2))
    }

    "refuse to drop the criteria of an open round (they can't change while it runs), changing nothing" in {
      val c      = phaseContest()
      val round  = rated(roundIn(c, Phase.Open), Rated10, criteria(2))
      val before = settings(round)
      (save(c, round, RatingChange(rates = Some(Round.binaryRound))) === RatingSaved.Refused("criteria.locked", Nil)) and
        (settings(round) === before) and (ratingEntries(round) must beEmpty)
    }

    "refuse a worst mark with criteria, and criteria for yes/no, changing nothing" in {
      val c      = phaseContest()
      val round  = rated(roundIn(c, Phase.Stopped), Rated10, criteria(2))
      val binary = roundIn(c, Phase.Stopped)
      (save(c, round, RatingChange(worstMark = Some(true))) === RatingSaved.Refused(controllers.EditRound.WorstMarkRatedOnly, Nil)) and
        (save(c, binary, RatingChange(criteria = Some(criteria(2)))) === RatingSaved.Refused(org.intracer.wmua.Criterion.RatedOnly, Nil)) and
        (stored(round).worstMark must beFalse) and (RoundCriterion.idsOf(binary.getId) must beEmpty)
    }

    "save the file score rule of a round with cast votes, whose rating is locked" in {
      val c     = phaseContest()
      val round = rated(roundIn(c, Phase.Open))
      VoteJdbc.rate(votes(round).head.pageId, votes(round).head.juryId, round.getId, 3)
      val other = AverageRule.all.find(_ != AverageRule.Default).get
      (save(c, round, RatingChange(rates = Some(Rated5), averageRule = Some(other))) === RatingSaved.Saved(ratingChanged = false)) and
        (stored(round).averageRule === other) and (ratingEntries(round).map(e => (e \ "changed" \ "rates").isDefined) === Seq(false))
    }

    "refuse a new rating in each state the rule refuses, with its key, changing nothing" in {
      val c = phaseContest()
      def rows(r: Round) = votes(r)
      // a cast vote; a "no" of a yes/no round; a criterion's mark only; a vote aside only
      val cast = roundIn(c, Phase.Open)
      VoteJdbc.rate(rows(cast).head.pageId, rows(cast).head.juryId, cast.getId, 1)
      val no = roundIn(c, Phase.Open)
      VoteJdbc.rate(rows(no).head.pageId, rows(no).head.juryId, no.getId, -1)
      val marked = rated(roundIn(c, Phase.Stopped), Rated5, criteria(2))
      DB.localTx { implicit s =>
        sql"INSERT INTO criteria_rate (vote_id, criterion_id, rate) VALUES (${rows(marked).head.getId}, ${criteria(1).head}, 3)".update(): Unit
      }
      val aside = roundIn(c, Phase.Stopped)
      DB.localTx { implicit s =>
        val id = rows(aside).head.getId
        sql"INSERT INTO vote_aside SELECT * FROM vote WHERE id = $id".update()
        sql"UPDATE vote_aside SET rate = 1 WHERE id = $id".update()
        sql"DELETE FROM vote WHERE id = $id".update(): Unit
      }
      // a job on its key that does not hold it; a later round taking its files; half applied; held; frozen
      val busy = roundIn(c, Phase.Open)
      job(c, busy, RoundDistributionHandler.Kind, None, "roundId" -> busy.getId, "mode" -> RoundDistributionHandler.Mode.Distribute)
      val taken = roundIn(c, Phase.Stopped)
      val later = roundDao.create(Round(None, 0, Some("Later"), c.id, previous = Some(taken.getId.toString)))
      val half   = roundIn(c, Phase.Stopped)
      halfApplied(c, half)
      val held   = roundIn(c, Phase.HeldOpen)
      val frozen = roundIn(c, Phase.FrozenForOther)
      val left   = roundIn(c, Phase.LeftFrozen)
      val cases = Seq(
        cast -> refusedFor(RoundService.RatingVotedKey),
        no -> refusedFor(RoundService.RatingVotedKey),
        marked -> refusedFor(RoundService.RatingVotedKey),
        aside -> refusedFor(RoundService.RatingVotedKey),
        busy -> refusedFor(RoundService.RatingJobKey),
        taken -> refusedFor(RoundService.RatingTakenKey, later.number.toString),
        half -> refusedFor(RoundService.RatingHalfAppliedKey),
        held -> refusedFor(RoundService.RatingJobKey),
        // a next round being created reads it, and takes its files
        frozen -> refusedFor(RoundService.RatingTakenKey,
          RoundService.takenBy(frozen.getId, Round.findByContest(c.id)).get.toString),
        left -> refusedFor(RoundService.RatingFrozenKey))
      val before = cases.map { case (r, _) => r.getId -> settings(r) }.toMap
      val outcomes = cases.map { case (r, _) =>
        val target = if (stored(r).rates.id == Rated10.id) Round.binaryRound else Rated10
        r.getId -> save(c, r, RatingChange(rates = Some(target)))
      }.toMap
      (cases.map { case (r, expected) => outcomes(r.getId) === expected }.reduce(_ and _)) and
        (cases.map { case (r, _) => settings(r) === before(r.getId) }.reduce(_ and _)) and
        (cases.flatMap { case (r, _) => ratingEntries(r) } must beEmpty)
    }

    "read the viewer's own-votes fact only when the rating changes" in {
      val c     = phaseContest()
      val round = roundIn(c, Phase.Stopped)
      var asked = 0
      def ownVotes(r: Round): Boolean = { asked += 1; false }
      val other = AverageRule.all.find(_ != AverageRule.Default).get
      val ruleOnly = RoundService.saveRating(round.getId, c.admin.id, RatingChange(averageRule = Some(other)), ownVotes)
      val askedForRule = asked
      (ruleOnly === RatingSaved.Saved(ratingChanged = false)) and (askedForRule === 0) and
        (RoundService.saveRating(round.getId, c.admin.id, RatingChange(rates = Some(Rated5)), ownVotes) === RatingSaved.Saved(true)) and
        (asked === 1)
    }

    "refuse a round not given out, changing nothing" in {
      val c     = phaseContest()
      val round = roundIn(c, Phase.Ready)
      (save(c, round, RatingChange(rates = Some(Rated5))) === RatingSaved.NotGivenOut) and (stored(round).rates.id === Round.binaryRound.id)
    }
  }

  "a vote racing the change" should {

    "refuse the change under the lock when a vote in progress is cast before it: the lock waits for the vote's commit" in
      withPool { implicit ec =>
        val c     = phaseContest()
        val round = roundIn(c, Phase.Open)
        val row   = votes(round).head
        val ready = new CountDownLatch(1)
        val go    = new CountDownLatch(1)
        // a juror's vote past its gate (the round shared), before its write: the page showed no cast vote
        val voting = Future(DB.localTx { implicit s =>
          val gate = Round.voteGate(round.getId, shown(Round.binaryRound))
          ready.countDown()
          go.await(30, TimeUnit.SECONDS)
          VoteJdbc.rate(row.pageId, row.juryId, round.getId, 1)
          gate
        })
        ready.await(30, TimeUnit.SECONDS) must beTrue
        val change = Future(save(c, round, RatingChange(rates = Some(Rated5))))
        (LockWaits.lockWait(change) === "LOCK WAIT") and {
          go.countDown()
          (Await.result(voting, 30.seconds) === Round.VoteGate.Open) and
            (Await.result(change, 30.seconds) === refusedFor(RoundService.RatingVotedKey)) and
            (stored(round).rates.id === Round.binaryRound.id) and (VoteJdbc.findBy(row.pageId, row.juryId, round.getId).map(_.rate) === Some(1))
        }
      }

    // A vote that arrives while the change waits for the round's lock (behind a vote in progress) queues behind the
    // change's FOR UPDATE: InnoDB grants the round's shared lock to no newcomer while an exclusive request waits. Its
    // page showed the old rating (its controller checked the rate against the round it read before the change): its
    // gate reads the new rating under the lock and refuses it (task 8b), where it was stored before
    "refuse a vote from a page of the old rating that waits for the change at its gate, storing nothing; take one of the new rating after" in
      withPool { implicit ec =>
        val c     = phaseContest()
        val round = roundIn(c, Phase.Open)
        val Seq(first, second) = votes(round).take(2)
        val ready = new CountDownLatch(1)
        val go    = new CountDownLatch(1)
        // a juror's vote past its gate, before its write: it then writes nothing (its rate as it was)
        val inProgress = Future(DB.localTx { implicit s =>
          Round.voteGate(round.getId, shown(Round.binaryRound))
          ready.countDown()
          go.await(30, TimeUnit.SECONDS)
        })
        ready.await(30, TimeUnit.SECONDS) must beTrue
        val change = Future(save(c, round, RatingChange(rates = Some(Rated5))))
        (LockWaits.lockWait(change) === "LOCK WAIT") and {
          // the yes/no page's "yes", which the round read before the change takes
          val arriving = Future(VoteJdbc.rateIfOpen(second.pageId, second.juryId, round.getId, 1, shown(Round.binaryRound)))
          (LockWaits.lockWaits(2, arriving) === "LOCK WAIT") and {
            go.countDown()
            Await.result(inProgress, 30.seconds)
            (Await.result(change, 30.seconds) === RatingSaved.Saved(ratingChanged = true)) and
              (Await.result(arriving, 30.seconds) === Left(Round.VoteGate.RatingChanged)) and (stored(round).rates.id === 5) and
              (VoteJdbc.findBy(second.pageId, second.juryId, round.getId).map(_.rate) === Some(0)) and
              (VoteJdbc.findBy(first.pageId, first.juryId, round.getId).map(_.rate) === Some(0)) and
              // the page reloaded: the new rating's vote is stored
              (VoteJdbc.rateIfOpen(second.pageId, second.juryId, round.getId, 4, shown(Rated5)) === Right(1)) and
              (VoteJdbc.findBy(second.pageId, second.juryId, round.getId).map(_.rate) === Some(4))
          }
        }
      }

    "answer a vote that waits for the change longer than the gate's limit with \"reload shortly\", store nothing, and take votes after" in
      withPool { implicit ec =>
        val c     = phaseContest()
        val round = roundIn(c, Phase.Open)
        val row   = votes(round).head
        val ready = new CountDownLatch(1)
        val go    = new CountDownLatch(1)
        val inProgress = Future(DB.localTx { implicit s =>
          Round.voteGate(round.getId, shown(Round.binaryRound))
          ready.countDown()
          go.await(30, TimeUnit.SECONDS)
        })
        ready.await(30, TimeUnit.SECONDS) must beTrue
        val change = Future(save(c, round, RatingChange(rates = Some(Rated5))))
        (LockWaits.lockWait(change) === "LOCK WAIT") and {
          // behind the waiting change for longer than Round.VoteGateWaitSeconds: the gallery's and the large view's
          // round_paused ("reload shortly")
          val during = VoteJdbc.rateIfOpen(row.pageId, row.juryId, round.getId, 1, shown(Round.binaryRound))
          val storedDuring = VoteJdbc.findBy(row.pageId, row.juryId, round.getId).map(_.rate)
          go.countDown()
          Await.result(inProgress, 30.seconds)
          (during === Left(Round.VoteGate.Busy)) and (storedDuring === Some(0)) and
            (Await.result(change, 30.seconds) === RatingSaved.Saved(ratingChanged = true)) and
            (VoteJdbc.rateIfOpen(row.pageId, row.juryId, round.getId, 4, shown(Rated5)) === Right(1)) and (stored(round).active must beTrue)
        }
      }

    "refuse a new rating as one who judges the round while it is open, under the lock, never saying that a vote was cast" in {
      val c     = phaseContest()
      val round = roundIn(c, Phase.Open)
      val row   = votes(round).head
      VoteJdbc.rate(row.pageId, row.juryId, round.getId, 1)
      // the viewer's fact read again under the lock (the controller passes RoundActionFacts.ownVotesOnly)
      def as(u: User) = RoundService.saveRating(round.getId, u.id, RatingChange(rates = Some(Rated5)),
        controllers.RoundActionFacts.ownVotesOnly(sessionOf(u, c.id), _))
      (as(c.adminJuror) === refusedFor(controllers.RoundEditState.RatesLockedOwnVotesKey)) and
        (as(c.admin) === refusedFor(RoundService.RatingVotedKey)) and (stored(round).rates.id === Round.binaryRound.id)
    }
  }

  /** The latest rating change as (from, to), as [[RoundRatingChanges.latest]] finds it. */
  private def latestChange(r: Round): Option[(Option[Rates], Option[Rates])] =
    DB.readOnly(implicit s => RoundRatingChanges.latest(r.getId, r.contestId)).map(ch => ch.from -> ch.to)

  private def rateOf(row: org.intracer.wmua.Vote): Option[Int] = VoteJdbc.findBy(row.pageId, row.juryId, row.roundId).map(_.rate)

  "a vote's check of the rating its page showed (task 8b), under its gate" should {

    "refuse a vote and a clear from a page of the old vote type, storing nothing, and take one of the new rating" in {
      val c     = phaseContest()
      val round = roundIn(c, Phase.Open)
      val Seq(a, b) = votes(round).take(2)
      save(c, round, RatingChange(rates = Some(Rated5))) === RatingSaved.Saved(true)
      (VoteJdbc.rateIfOpen(a.pageId, a.juryId, round.getId, 1, shown(Round.binaryRound)) === Left(Round.VoteGate.RatingChanged)) and
        (VoteJdbc.rateIfOpen(a.pageId, a.juryId, round.getId, 0, shown(Round.binaryRound)) === Left(Round.VoteGate.RatingChanged)) and
        (rateOf(a) === Some(0)) and
        (VoteJdbc.rateIfOpen(b.pageId, b.juryId, round.getId, 4, shown(Rated5)) === Right(1)) and (rateOf(b) === Some(4))
    }

    "refuse a vote from a page of the old highest rate, storing nothing, and take one of the new" in {
      val c     = phaseContest()
      val round = rated(roundIn(c, Phase.Open), Rated5)
      val row   = votes(round).head
      save(c, round, RatingChange(rates = Some(Rated10))) === RatingSaved.Saved(true)
      (VoteJdbc.rateIfOpen(row.pageId, row.juryId, round.getId, 3, shown(Rated5)) === Left(Round.VoteGate.RatingChanged)) and
        (rateOf(row) === Some(0)) and
        (VoteJdbc.rateIfOpen(row.pageId, row.juryId, round.getId, 8, shown(Rated10)) === Right(1)) and (rateOf(row) === Some(8))
    }

    "refuse a criterion's mark from a page of the old highest rate, storing nothing, and take one of the new" in {
      val c     = phaseContest()
      val round = rated(roundIn(c, Phase.Open), Rated10, criteria(2))
      val row   = votes(round).head
      val criterion = criteria(2).head
      save(c, round, RatingChange(rates = Some(Rated5), criteria = Some(criteria(2)))) === RatingSaved.Saved(true)
      def marks = org.intracer.wmua.CriteriaRate.getRates(row.getId).map(_.rate)
      (org.intracer.wmua.CriteriaRate.rateCriterionIfOpen(round.getId, row.getId, criterion, 7, shown(Rated10)) ===
        Left(Round.VoteGate.RatingChanged)) and (marks must beEmpty) and
        (org.intracer.wmua.CriteriaRate.rateCriterionIfOpen(round.getId, row.getId, criterion, 3, shown(Rated5)) === Right(Some(2))) and
        (marks === Seq(3))
    }

    "take a vote that names no rating (a page from before the release) before a change, and refuse it after" in {
      val c     = phaseContest()
      val round = roundIn(c, Phase.Open)
      val row   = votes(round).head
      val before = VoteJdbc.rateIfOpen(row.pageId, row.juryId, round.getId, 1, Round.PageRating.Unknown)
      val storedBefore = rateOf(row)
      // cleared again: no cast vote, so the rating may change
      VoteJdbc.rateIfOpen(row.pageId, row.juryId, round.getId, 0, Round.PageRating.Unknown) === Right(1)
      save(c, round, RatingChange(rates = Some(Rated5))) === RatingSaved.Saved(true)
      (before === Right(1)) and (storedBefore === Some(1)) and
        (VoteJdbc.rateIfOpen(row.pageId, row.juryId, round.getId, 1, Round.PageRating.Unknown) === Left(Round.VoteGate.RatingChanged)) and
        (rateOf(row) === Some(0))
    }

    "find a round's latest rating change, from and to; none for a round never changed, another round, or a change of its score rule only" in {
      val c     = phaseContest()
      val round = roundIn(c, Phase.Open)
      val other = roundIn(c, Phase.Open)
      val rule  = roundIn(c, Phase.Stopped)
      save(c, round, RatingChange(rates = Some(Rated5)))
      save(c, round, RatingChange(rates = Some(Rated10)))
      save(c, rule, RatingChange(averageRule = Some(AverageRule.all.find(_ != AverageRule.Default).get))) === RatingSaved.Saved(false)
      (latestChange(round) === Some(Some(Rated5) -> Some(Rated10))) and (latestChange(other) === None) and (latestChange(rule) === None) and
        (DB.readOnly(implicit s => RoundRatingChanges.latest(round.getId, round.contestId)).map(_.at.toEpochMilli) must
          beSome(beBetween(System.currentTimeMillis() - 60000L, System.currentTimeMillis() + 60000L)))
    }

    s"not find a change older than the contest's ${RoundRatingChanges.RecentEntries} newest entries: a page of the old rating that names none then has its vote stored (the read's bound)" in {
      val c     = phaseContest()
      val round = roundIn(c, Phase.Open)
      val row   = votes(round).head
      save(c, round, RatingChange(rates = Some(Rated5))) === RatingSaved.Saved(true)
      val found = latestChange(round)
      // later entries of the contest, of any kind: the change is past the bound
      DB.localTx { implicit s =>
        (1 to RoundRatingChanges.RecentEntries).foreach(_ =>
          ContestChangeJdbc.create(Some(c.id), None, c.admin.getId, ContestChangeJdbc.Identity))
      }
      (found === Some(Some(Round.binaryRound) -> Some(Rated5))) and (latestChange(round) === None) and
        // the yes/no page's "yes", stored as one star of five: the limit of the bounded read
        (VoteJdbc.rateIfOpen(row.pageId, row.juryId, round.getId, 1, Round.PageRating.Unknown) === Right(1)) and
        (rateOf(row) === Some(1)) and
        // a page that names its rating is refused whatever the bound
        (VoteJdbc.rateIfOpen(votes(round)(1).pageId, votes(round)(1).juryId, round.getId, 1, shown(Round.binaryRound)) ===
          Left(Round.VoteGate.RatingChanged))
    }
  }
}
