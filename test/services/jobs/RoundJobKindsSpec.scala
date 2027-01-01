package services.jobs

import org.specs2.mutable.Specification
import services.distribution.{
  RoundConflictsHandler,
  RoundDistributionHandler,
  RoundMembershipHandler,
  RoundRebalanceHandler
}
import testkit.ExamplesAtOnce

/** [[RoundJobKinds]], which the queries over rounds read: the same words as the handlers', and as the rows stored. */
class RoundJobKindsSpec extends Specification with ExamplesAtOnce {

  protected def parallelReason: String = "compares constants"

  "the kinds a round's queries name" should {

    "be the handlers' own, as the rows store them" in {
      (RoundJobKinds.Distribution === "round_distribution") and
        (RoundDistributionHandler.Kind === RoundJobKinds.Distribution) and
        (RoundJobKinds.Rebalance === "round_rebalance") and
        (RoundRebalanceHandler.Kind === RoundJobKinds.Rebalance) and
        (RoundJobKinds.Membership === "round_membership") and
        (RoundMembershipHandler.Kind === RoundJobKinds.Membership) and
        (RoundJobKinds.Conflicts === "round_conflicts") and
        (RoundConflictsHandler.Kind === RoundJobKinds.Conflicts)
    }

    "be, for a round held paused, the rebalance, the membership and the conflicts" in {
      RoundRebalanceHandler.PausingKinds === Seq("round_rebalance", "round_membership", "round_conflicts")
    }

    "have one key for a round's jobs that move its files" in {
      (RoundDistributionHandler.dedupeKey(7) === "round_distribution:round:7") and
        (RoundJobKinds.distributionKey(7) === "round_distribution:round:7") and
        (RoundJobKinds.DistributionKeyPrefix === "round_distribution:round:")
    }
  }
}
