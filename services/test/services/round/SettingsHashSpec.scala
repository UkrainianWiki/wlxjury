package services
package round

import db.scalikejdbc.Round
import org.specs2.mutable.Specification

/** The settings fingerprint (R2b plan §5, [[SettingsHash]], [[RoundService.canonicalSettings]]): the same
  * settings give the same hash whatever order their sets were entered in; another setting another hash.
  */
class SettingsHashSpec extends Specification {
  sequential

  private val round = Round(Some(7L), 1, Some("R"), 10L, excludeRounds = Seq(5L, 3L), regions = Some("14,12"),
    prevMinAvgRate = Some(BigDecimal("1.5000")))

  private def hash(r: Round, mode: Option[String] = Some("all")) =
    SettingsHash.of(RoundService.canonicalSettings(r, Nil, mode))

  "the settings hash" should {

    "be the same for the same sets in another order, and for a number's trailing zeros" in {
      hash(round) === hash(round.copy(excludeRounds = Seq(3L, 5L, 3L), regions = Some("12,14,12"),
        prevMinAvgRate = Some(BigDecimal("1.5"))))
    }

    "read the regions as the fill does (Round.regionIds: nothing trimmed or dropped): a space or an empty entry differs" in {
      (hash(round) !== hash(round.copy(regions = Some("14, 12")))) and
        (hash(round) !== hash(round.copy(regions = Some("14,,12")))) and
        (hash(round.copy(regions = None)) !== hash(round.copy(regions = Some(""))))
    }

    "differ for another set, another source mode or another conflict-of-interest choice" in {
      (hash(round) !== hash(round.copy(excludeRounds = Seq(3L)))) and
        (hash(round) !== hash(round.copy(regions = Some("12")))) and
        (hash(round) !== hash(round, Some("category"))) and
        (hash(round) !== hash(round.copy(excludeCoi = true)))
    }

    "be 64 hex digits" in {
      hash(round) must beMatching("[0-9a-f]{64}")
    }
  }
}
