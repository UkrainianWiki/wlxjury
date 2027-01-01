package services
package round

import db.scalikejdbc.{Rates, Round}
import org.specs2.mutable.Specification
import services.RatingEdit.{Form, Plan, Posted}

/** [[RatingEdit]]'s rule without a database: what a save of a round's rating settings writes and checks, for each
  * case of the vote type, the criteria and the worst mark, by the jurors form's Distribute and by "Jurors and
  * voting"'s Rating section: one rule for both (the maintainer's decisions of 2026-12-18), and side by side the one
  * place where they differ, each right for its form. Each expected plan is stated here. That
  * the saves act on it (one check per call site and per thing a plan decides) is `RoundReviewJurorsReapplyPageSpec`'s
  * (Distribute) and `RoundRatingChangeSpec`'s (the Section) with the POST specs of the Rating section.
  */
class RatingEditSpec extends Specification {
  sequential

  private val Binary = Round.binaryRound
  private val Comments = Round.commentsOnlyRound
  private val Rated5 = Round.ratesById(5)
  private val Rated10 = Round.ratesById(10)

  /** What `form` plans for a round of `rates` and `worstMark` whose criteria are `stored`, given `posted`. */
  private def plan(form: Form, rates: Rates, stored: Seq[Long], worstMark: Boolean, posted: Posted): Plan =
    RatingEdit.plan(form, Round(None, 1, Some("R"), 10L, rates = rates, worstMark = worstMark), stored, posted)

  /** The plans of both saves: Distribute's, then the Section's. */
  private def both(rates: Rates, stored: Seq[Long] = Nil, worstMark: Boolean = false,
      posted: Posted = Posted()): (Plan, Plan) =
    (plan(Form.Distribute, rates, stored, worstMark, posted), plan(Form.Section, rates, stored, worstMark, posted))

  /** Stars: neither yes/no nor comments only. */
  private def ratedOn(rates: Rates): Boolean = rates != Binary && rates != Comments

  /** A plan that writes and refuses nothing, but a stored worst mark it clears (`worstMark` false). */
  private def kept(rates: Rates, criteria: Seq[Long] = Nil, worstMark: Boolean = false): Plan =
    Plan(rates, ratingChanged = false, rated = ratedOn(rates), criteria = criteria, criteriaChanged = false,
      worstMark = worstMark, ruleApplies = false, criteriaRatedOnly = false, worstMarkRefused = false)

  "both saves" should {

    "keep a round as it is when nothing is posted, or its own values" in {
      (both(Rated5) === (kept(Rated5) -> kept(Rated5))) and
        (both(Rated10, Seq(1L, 2L), posted = Posted(Some(Rated10), Some(Seq(1L, 2L)))) ===
          (kept(Rated10, Seq(1L, 2L)) -> kept(Rated10, Seq(1L, 2L)))) and
        (both(Binary, posted = Posted(Some(Binary), Some(Nil), Some(false))) === (kept(Binary) -> kept(Binary))) and
        (both(Comments) === (kept(Comments) -> kept(Comments)))
    }

    "change the highest rate of a criteria round, its criteria kept, under the rating's rule" in {
      val expected = Plan(Rated5, ratingChanged = true, rated = true, criteria = Seq(1L, 2L), criteriaChanged = false,
        worstMark = false, ruleApplies = true, criteriaRatedOnly = false, worstMarkRefused = false)
      (both(Rated10, Seq(1L, 2L), posted = Posted(Some(Rated5), Some(Seq(1L, 2L)))) === (expected -> expected)) and
        // a client without the selects
        (both(Rated10, Seq(1L, 2L), posted = Posted(Some(Rated5))) === (expected -> expected))
    }

    "clear the criteria and drop the worst mark of a round changed to yes/no or comments only, whatever was posted" in {
      def toUnrated(to: Rates, criteria: Seq[Long]) = Plan(to, ratingChanged = true, rated = false, criteria = Nil,
        criteriaChanged = criteria.nonEmpty, worstMark = false, ruleApplies = true, criteriaRatedOnly = false,
        worstMarkRefused = false)
      (both(Rated10, Seq(1L, 2L), posted = Posted(Some(Binary), Some(Seq(1L, 2L)))) ===
        (toUnrated(Binary, Seq(1L, 2L)) -> toUnrated(Binary, Seq(1L, 2L)))) and
        (both(Rated5, worstMark = true, posted = Posted(Some(Binary), worstMark = Some(true))) ===
          (toUnrated(Binary, Nil) -> toUnrated(Binary, Nil))) and
        (both(Rated5, Seq(3L), posted = Posted(Some(Comments), Some(Seq(3L, 4L)), Some(true))) ===
          (toUnrated(Comments, Seq(3L)) -> toUnrated(Comments, Seq(3L))))
    }

    "change yes/no or comments only to a rating, with the criteria posted" in {
      def toRated(criteria: Seq[Long]) = Plan(Rated5, ratingChanged = true, rated = true, criteria = criteria,
        criteriaChanged = criteria.nonEmpty, worstMark = false, ruleApplies = true, criteriaRatedOnly = false,
        worstMarkRefused = false)
      (both(Binary, posted = Posted(Some(Rated5), Some(Seq(3L)))) === (toRated(Seq(3L)) -> toRated(Seq(3L)))) and
        (both(Comments, posted = Posted(Some(Rated5))) === (toRated(Nil) -> toRated(Nil)))
    }

    "turn the worst mark of a rated round without criteria on and off, and keep it when not posted" in {
      val toRated10 = Plan(Rated10, ratingChanged = true, rated = true, criteria = Nil, criteriaChanged = false,
        worstMark = true, ruleApplies = true, criteriaRatedOnly = false, worstMarkRefused = false)
      (both(Rated5, posted = Posted(worstMark = Some(true))) ===
        (kept(Rated5, worstMark = true) -> kept(Rated5, worstMark = true))) and
        (both(Rated5, worstMark = true, posted = Posted(worstMark = Some(false))) ===
          (kept(Rated5) -> kept(Rated5))) and
        (both(Rated5, worstMark = true) === (kept(Rated5, worstMark = true) -> kept(Rated5, worstMark = true))) and
        // a new highest rate: the round can have it before the save and after, so it is kept
        (both(Rated5, worstMark = true, posted = Posted(Some(Rated10))) === (toRated10 -> toRated10))
    }

    "refuse a worst mark posted on for a round with criteria or one that is not rated" in {
      def refused(rates: Rates, criteria: Seq[Long], criteriaChanged: Boolean, ratingChanged: Boolean) =
        Plan(rates, ratingChanged = ratingChanged, rated = ratedOn(rates), criteria = criteria,
          criteriaChanged = criteriaChanged, worstMark = true, ruleApplies = ratingChanged, criteriaRatedOnly = false,
          worstMarkRefused = true)
      val withCriteria = refused(Rated10, Seq(1L, 2L), criteriaChanged = false, ratingChanged = false)
      val yesNo = refused(Binary, Nil, criteriaChanged = false, ratingChanged = false)
      (both(Rated10, Seq(1L, 2L), posted = Posted(worstMark = Some(true))) === (withCriteria -> withCriteria)) and
        (both(Binary, posted = Posted(worstMark = Some(true))) === (yesNo -> yesNo)) and
        (both(Comments, posted = Posted(worstMark = Some(true))) ===
          (refused(Comments, Nil, false, false) -> refused(Comments, Nil, false, false))) and
        // a new rating with criteria: under the rating's rule too
        (both(Binary, posted = Posted(Some(Rated5), Some(Seq(4L)), Some(true))) ===
          (refused(Rated5, Seq(4L), criteriaChanged = true, ratingChanged = true) ->
            refused(Rated5, Seq(4L), criteriaChanged = true, ratingChanged = true)))
    }

    "check a change of the criteria alone against the rating's rule, dropping them all too" in {
      def changed(criteria: Seq[Long]) = Plan(Rated10, ratingChanged = false, rated = true, criteria = criteria,
        criteriaChanged = true, worstMark = false, ruleApplies = true, criteriaRatedOnly = false,
        worstMarkRefused = false)
      forall(Seq(Seq(2L, 3L), Seq(2L, 1L), Seq(1L, 2L, 3L), Seq(5L), Nil)) { criteria =>
        both(Rated10, Seq(1L, 2L), posted = Posted(criteria = Some(criteria))) ===
          (changed(criteria) -> changed(criteria))
      }
    }

    "clear a stored worst mark of a round that can't have it, unless posted on" in {
      val refused = kept(Rated5, Seq(1L), worstMark = true).copy(worstMarkRefused = true)
      val dropped = Plan(Rated5, ratingChanged = false, rated = true, criteria = Nil, criteriaChanged = true,
        worstMark = false, ruleApplies = true, criteriaRatedOnly = false, worstMarkRefused = false)
      // a legacy criteria round's, with nothing posted, or its own rating and criteria
      (both(Rated5, Seq(1L), worstMark = true) === (kept(Rated5, Seq(1L)) -> kept(Rated5, Seq(1L)))) and
        (both(Rated5, Seq(1L), worstMark = true, posted = Posted(Some(Rated5), Some(Seq(1L)))) ===
          (kept(Rated5, Seq(1L)) -> kept(Rated5, Seq(1L)))) and
        // a yes/no or comments-only round's
        (both(Binary, worstMark = true) === (kept(Binary) -> kept(Binary))) and
        (both(Comments, worstMark = true, posted = Posted(Some(Comments))) === (kept(Comments) -> kept(Comments))) and
        // posted on: refused
        (both(Rated5, Seq(1L), worstMark = true, posted = Posted(worstMark = Some(true))) === (refused -> refused)) and
        // the criteria dropped: a legacy criteria round's mark doesn't come into force
        (both(Rated5, Seq(1L), worstMark = true, posted = Posted(criteria = Some(Nil))) === (dropped -> dropped))
    }

    "not let a yes/no round's stored worst mark into the rating it changes to" in {
      val toRated = Plan(Rated5, ratingChanged = true, rated = true, criteria = Nil, criteriaChanged = false,
        worstMark = false, ruleApplies = true, criteriaRatedOnly = false, worstMarkRefused = false)
      (both(Binary, worstMark = true, posted = Posted(Some(Rated5))) === (toRated -> toRated)) and
        // posted on with the new rating: taken
        (both(Binary, worstMark = true, posted = Posted(Some(Rated5), worstMark = Some(true))) ===
          (toRated.copy(worstMark = true) -> toRated.copy(worstMark = true)))
    }

    "clear a stored worst mark when criteria come, unless posted on" in {
      def withCriteria(worstMark: Boolean) = Plan(Rated5, ratingChanged = false, rated = true, criteria = Seq(1L),
        criteriaChanged = true, worstMark = worstMark, ruleApplies = true, criteriaRatedOnly = false,
        worstMarkRefused = worstMark)
      (both(Rated5, worstMark = true, posted = Posted(criteria = Some(Seq(1L)))) ===
        (withCriteria(false) -> withCriteria(false))) and
        (both(Rated5, worstMark = true, posted = Posted(criteria = Some(Seq(1L)), worstMark = Some(false))) ===
          (withCriteria(false) -> withCriteria(false))) and
        (both(Rated5, worstMark = true, posted = Posted(criteria = Some(Seq(1L)), worstMark = Some(true))) ===
          (withCriteria(true) -> withCriteria(true)))
    }
  }

  "where the two saves differ (the one place, decided 2026-12-18)" should {

    "ignore criteria posted for a round whose vote type stays unrated on Distribute; the Section refuses them" in {
      // the Section's: a change of the criteria, under the rating's rule too
      val taken = Plan(Binary, ratingChanged = false, rated = false, criteria = Seq(1L, 2L), criteriaChanged = true,
        worstMark = false, ruleApplies = true, criteriaRatedOnly = true, worstMarkRefused = false)
      val dropped = Plan(Comments, ratingChanged = false, rated = false, criteria = Nil, criteriaChanged = true,
        worstMark = false, ruleApplies = true, criteriaRatedOnly = true, worstMarkRefused = false)
      (both(Binary, posted = Posted(Some(Binary), Some(Seq(1L, 2L)))) === (kept(Binary) -> taken)) and
        // a legacy yes/no round with criteria (V83), its selects posted empty
        (both(Comments, Seq(6L, 7L), posted = Posted(criteria = Some(Nil))) ===
          (kept(Comments, Seq(6L, 7L)) -> dropped)) and
        // not posted: kept by both
        (both(Binary, Seq(6L, 7L)) === (kept(Binary, Seq(6L, 7L)) -> kept(Binary, Seq(6L, 7L))))
    }
  }
}
