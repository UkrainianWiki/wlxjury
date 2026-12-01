package security

import org.specs2.mutable.Specification

/** The airtight pause's tripwire (docs/plans/2026-12-01-airtight-round-pause.md): in `app/`, a juror's vote is written
  * only through the gated writers, [[db.scalikejdbc.VoteJdbc.rateIfOpen]] and
  * [[org.intracer.wmua.CriteriaRate.rateCriterionIfOpen]], which share-lock the round and check it in the vote's own
  * transaction. The ungated `VoteJdbc.rate`, `CriteriaRate.updateRate` and `CriteriaRate.rateCriterion` stay for the
  * tests and data setup; a call of them elsewhere in `app/` fails here until it is routed through a gated writer or
  * listed with its reason.
  */
class JurorVoteWritesSpec extends Specification {

  /** file -> why it may call an ungated vote writer. */
  private val Allowed: Map[String, String] = Map(
    "app/db/scalikejdbc/VoteJdbc.scala" -> "the writers themselves (rateIfOpen gates, then calls the shared body)",
    "app/org/intracer/wmua/CriteriaRate.scala" -> "the writers themselves (updateRate delegates to rateCriterion)"
  )

  private val ungated = """\b(VoteJdbc\.rate|CriteriaRate\.updateRate|CriteriaRate\.rateCriterion)\(""".r

  private def callers: Set[String] =
    SourceScan.files("app", ".scala").filter(s => ungated.findFirstIn(s.text).isDefined).map(_.path).toSet

  "a juror's vote in app/" should {
    "be written only through the gated writers" in {
      (callers -- Allowed.keySet) must beEmpty
    }
  }
}
