package controllers

import db.scalikejdbc._
import flow.Phase
import org.specs2.mutable.Specification
import org.specs2.specification.{BeforeAll, BeforeEach}
import services.distribution.{RoundDistributionHandler, RoundJobHold, RoundStartBlock}

/** A round's phase (`flow.Phase`) from what the Rounds page reads of it: the round of each phase is in it, a round
  * in a state nobody listed has a phase too, and the four phases of a round being set up are `RoundNextStep`'s.
  */
class RoundPhasesSpec extends Specification with TestDb with RoundPhaseFixtures with BeforeAll with BeforeEach {

  sequential

  override def beforeAll(): Unit = SharedTestDb.init()
  override protected def before: Any = SharedTestDb.truncateAll()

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
      val states = Map[Phase, RoundNextStep.State](Phase.Matching -> RoundNextStep.Matching, Phase.NoFiles -> RoundNextStep.NoFiles,
        Phase.Unfinished -> RoundNextStep.Unfinished, Phase.Ready -> RoundNextStep.Ready)
      Phase.all.map { phase =>
        val round = roundIn(c, phase)
        val job   = RoundStartBlock.latestByKind(Seq(round.getId)).get(RoundDistributionHandler.Kind).flatMap(_.get(round.getId))
        val count = RoundNextStep.inCount(round)
        val read  = RoundPhases.of(round, job, RoundJobHold.of(round), leftFrozen = false, filesIn = count)
        states.get(read) -> RoundNextStep.of(round, job, count).map(_.state)
      } must_== Phase.all.map(p => states.get(p) -> states.get(p))
    }
  }
}
