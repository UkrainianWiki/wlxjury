package controllers
package round

import db.scalikejdbc._
import flow.Phase
import scalikejdbc._
import services.distribution.{
  RoundConflictsHandler,
  RoundDistributionHandler,
  RoundFreezes,
  RoundJobHold,
  RoundMembershipHandler,
  RoundRebalanceHandler,
  RoundStartBlock
}
import services.jobs.JobStatus
import testkit.{RoundPhaseFixtures, ScopedDbSpec}

/** A round's phase (`flow.Phase`) from what the Rounds page reads of it: the round of each phase is in it, a round
  * in a state nobody listed has a phase too, and the four phases of a round being set up are `RoundNextStep`'s.
  */
class RoundPhasesSpec extends ScopedDbSpec with RoundPhaseFixtures {

  import RoundPhasesBatchFixture.twentyRounds

  "a round's phase" should {
    "be the one its fixture was made in, for every phase" in {
      val c = phaseContest()
      Phase.all.map(phase => phase -> RoundPhases.read(roundIn(c, phase))) must_== Phase.all.map(p => p -> p)
    }
    "be stopped for a round of a status nothing writes yet, given out and not open" in {
      val c = phaseContest()
      val finalized = roundIn(c, Phase.Stopped).copy(status = Some(Round.Status.Finalized))
      RoundPhases.of(finalized, None, None, leftFrozen = false, filesIn = 0) must_== Phase.Stopped
    }
    "follow the creation's rule for a round both open and being created" in {
      val c = phaseContest()
      val both = roundIn(c, Phase.Open).copy(active = true, distributing = true, status = None)
      RoundPhases.of(both, None, None, leftFrozen = false, filesIn = 8) must_== Phase.CreationIncomplete
    }
    "never read the files' count of a round not in review" in {
      val c = phaseContest()
      def count: Int = sys.error("read")
      RoundPhases.of(roundIn(c, Phase.Open), None, None, leftFrozen = false, filesIn = count) must_== Phase.Open
    }
    "be RoundNextStep's state for a round being set up, and none of its four otherwise" in {
      val c = phaseContest()
      val states = Map[Phase, RoundNextStep.State](Phase.Matching -> RoundNextStep.Matching,
        Phase.NoFiles -> RoundNextStep.NoFiles,
        Phase.Unfinished -> RoundNextStep.Unfinished, Phase.Ready -> RoundNextStep.Ready)
      Phase.all.map { phase =>
        val round = roundIn(c, phase)
        val job =
          RoundStartBlock.latestByKind(Seq(round.getId)).get(RoundDistributionHandler.Kind).flatMap(_.get(round.getId))
        val count = RoundNextStep.inCount(round)
        val read = RoundPhases.of(round, job, RoundJobHold.of(round), leftFrozen = false, filesIn = count)
        states.get(read) -> RoundNextStep.of(round, job, count).map(_.state)
      } must_== Phase.all.map(p => states.get(p) -> states.get(p))
    }
  }

  "the rounds' readings" should {

    "give each round the reading of that round alone, in every phase, with what it was read from" in {
      val (_, rounds, reapply) = twentyRounds()
      val read = RoundPhases.readings(rounds)
      val failed = read.byRound(reapply.getId)
      val alone = rounds.map(r => r.getId -> RoundPhases.reading(r)).toMap
      val count = (r: Round) => RoundImageJdbc.statusCounts(r.getId).getOrElse(RoundImageJdbc.Status.In, 0)
      val latest = RoundStartBlock.latestJobs(rounds.flatMap(_.id))
      val phases = alone.values.map(_.phase).toSet
      (rounds.size === 20) and (read.byRound === alone) and
        // a failed re-apply behind a newer job of another kind: unfinished, its start block from its distribution
        (failed.phase === Phase.Unfinished) and
        (failed.latestJob.map(_.kind) must beSome(RoundRebalanceHandler.Kind)) and
        (failed.latestDistribution.map(j => j.kind -> j.status) must
          beSome(RoundDistributionHandler.Kind -> JobStatus.Failed)) and
        (RoundStartBlock.of(reapply, failed.latestDistribution) === Some(RoundStartBlock.ReapplyFailed)) and
        // the two forms with what the caller read: the same reading
        (rounds.map(r => RoundPhases.readingWith(r, count(r))) === rounds.map(r => alone(r.getId))) and
        (rounds.map(r => RoundPhases.reading(r, alone(r.getId).latestDistribution, count(r))(AutoSession)) ===
          rounds.map(r => alone(r.getId))) and
        // the phases asked for: being set up, matching, none matched, ready, open, a failed re-apply, stopped, closed
        (phases must containAllOf(Seq(Phase.CreationIncomplete, Phase.Matching, Phase.NoFiles, Phase.Ready, Phase.Open,
          Phase.Unfinished, Phase.Stopped))) and (phases === Phase.all.toSet) and
        // what they were read from, as the Rounds page read it before
        (read.jobs === latest) and (read.holds === RoundJobHold.of(rounds, latest)) and
        (read.leftFrozen === RoundFreezes.leftFrozen(rounds)) and
        (read.distributions ===
          RoundStartBlock.latestByKind(rounds.flatMap(_.id))(AutoSession)(RoundDistributionHandler.Kind)) and
        (alone.collect { case (id, rd) if rd.phase == Phase.Ready || rd.phase == Phase.NoFiles => id }.toSet
          .subsetOf(read.filesIn.keySet) must beTrue) and
        (read.filesIn.forall { case (id, n) => n === count(rounds.find(_.id.contains(id)).get) } must beTrue)
    }
  }
}

/** The Rounds page's contest of 20 rounds that [[RoundPhasesSpec]] and [[RoundPhasesBatchSpec]] read. */
private[round] object RoundPhasesBatchFixture extends TestDb with RoundPhaseFixtures {

  // the fixture's reads, as the specs' bases' session (testkit.DbSpec)
  private implicit val s: DBSession = AutoSession

  /** A contest with a round of each phase (15 rounds: a frozen one's next round is one more) and 5 more: ready, open, a
    * re-apply that failed, stopped, and one closed (finalized): 20. With more jobs, as RoundsPageReadsSpec makes them:
    * the extra ready round's latest job a juror's add (not its distribution), the extra open one's a failed fill and a
    * queued conflicts job, and the extra failed re-apply's a newer juror's add, done (#378's case); that round third.
    */
  def twentyRounds(): (PhaseContest, Seq[Round], Round) = {
    val c = phaseContest()
    Phase.all.foreach(roundIn(c, _))
    val ready = roundIn(c, Phase.Ready)
    job(c, ready, RoundMembershipHandler.Kind, Some("failed"), "roundId" -> ready.getId)
    job(c, ready, RoundRebalanceHandler.Kind, Some("done"), "add" -> c.jurors.head.getId)
    val open = roundIn(c, Phase.Open)
    job(c, open, RoundDistributionHandler.Kind, Some("failed"), "mode" -> RoundDistributionHandler.Mode.Fill)
    job(c, open, RoundConflictsHandler.Kind, None)
    val reapply = roundIn(c, Phase.Unfinished)
    job(c, reapply, RoundRebalanceHandler.Kind, Some("done"), "add" -> c.jurors.head.getId)
    roundIn(c, Phase.Stopped)
    val closed = roundIn(c, Phase.Stopped)
    DB.autoCommit { implicit s =>
      sql"UPDATE round SET status = ${Round.Status.Finalized} WHERE id = ${closed.getId}".update()
    }
    (c, Round.findByContest(c.id), reapply)
  }
}
