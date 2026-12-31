package services

import db.scalikejdbc.{Rates, Round}

/** What a save of a round's rating settings writes and checks: its vote type and highest rate, its criteria and its
  * worst mark, decided from the round as read under its lock and what was posted. Two saves read it, each in its
  * transaction under the round's lock (db practices §5.4), and do the reads it asks for there:
  *  - the jurors form's Distribute of a round in review ([[RoundService.distributeReviewed]], [[Form.Distribute]]);
  *  - "Jurors and voting"'s Rating section of a round given out ([[RoundService.saveRating]], [[Form.Section]]).
  *
  * One rule for both (the maintainer's decisions of 2026-12-18, docs/plans/2026-12-15-test-levels.md, `extract-rules`):
  *  - the criteria change with the rating: a change of either is refused when the rating's rule refuses one
  *    ([[RoundService.ratingChangeRefusal]]: a cast vote, a later round taking its files, a job, a half-applied change,
  *    frozen), before the criteria's own lock (`RoundCriterion.updateIn`: running or with a vote);
  *  - the worst mark only for a rated round without criteria: one the round can't have after the save, not posted, is
  *    cleared (a legacy stored one too, and a yes/no round's stored one when it becomes rated); only one posted on is
  *    refused;
  *  - changed to yes/no or comments only: the criteria cleared and the worst mark dropped (the round form's #184 rule).
  * They differ in one place, each right for its form (decided too): criteria posted for a yes/no or comments-only round
  * whose vote type stays. Distribute, whose form shows no criteria for such a round, ignores them (the stored ones
  * kept); the Section takes them, and refuses them ([[Plan.criteriaRatedOnly]]) when they differ. Which of several
  * refusals is reported, and the file score rule, are the saves' own.
  */
object RatingEdit {

  /** The save that reads the rule: they differ in the criteria of a round that stays unrated (see above). */
  sealed trait Form
  object Form {

    /** The jurors form's Distribute of a round in review. */
    case object Distribute extends Form

    /** "Jurors and voting"'s Rating section of a round given out. */
    case object Section extends Form
  }

  /** What was posted: each None keeps the stored value (a field the page didn't have, or a client without it). */
  final case class Posted(
      rates: Option[Rates] = None,
      criteria: Option[Seq[Long]] = None,
      worstMark: Option[Boolean] = None
  )

  /** What the save writes and checks.
    *
    * @param rates             the vote type and the highest rate it writes, if `ratingChanged`
    * @param ratingChanged     the vote type or the highest rate changes
    * @param rated             `rates` is a rating on stars (neither yes/no nor comments only)
    * @param criteria          the round's criteria after the save
    * @param criteriaChanged   `criteria` are not the stored ones: checked
    *                          ([[ua.org.wikimedia.wlx.jury.Criterion.validationError]]) and written
    *                          (`RoundCriterion.updateIn`, which refuses them once the round runs or has a vote)
    * @param worstMark         the worst mark after the save
    * @param ruleApplies       the save is refused if the rating's rule refuses a change
    *                          ([[RoundService.ratingChangeRefusal]], read under the lock)
    * @param criteriaRatedOnly refused: other criteria for a yes/no or comments-only round
    *                          ([[ua.org.wikimedia.wlx.jury.Criterion.RatedOnly]]); never for Distribute, which ignores them
    * @param worstMarkRefused  refused: a worst mark posted on for a round that is not rated, or has criteria
    *                          ([[controllers.EditRound.WorstMarkRatedOnly]])
    */
  final case class Plan(
      rates: Rates,
      ratingChanged: Boolean,
      rated: Boolean,
      criteria: Seq[Long],
      criteriaChanged: Boolean,
      worstMark: Boolean,
      ruleApplies: Boolean,
      criteriaRatedOnly: Boolean,
      worstMarkRefused: Boolean
  )

  /** A save that posts no worst mark keeps `round`'s stored one (its criteria `stored`) only where the round could have
    * it before and can after the save (`rated`, with `criteria`): rated and without criteria. An inert one (a legacy
    * criteria round's, a yes/no round's) and one the save's criteria or vote type rule out are cleared (the
    * maintainer, 2026-12-18). The round form's save of a round not given out reads it too, when it changes the rating
    * or the criteria (one that changes neither keeps every value its page doesn't show).
    */
  def storedWorstMarkKept(round: Round, stored: Seq[Long], rated: Boolean, criteria: Seq[Long]): Boolean =
    round.worstMark && round.isRated && stored.isEmpty && rated && criteria.isEmpty

  /** The save of `posted` by `form` to `round` (read under its lock), whose criteria are `stored`. */
  def plan(form: Form, round: Round, stored: Seq[Long], posted: Posted): Plan = {
    val distribute = form == Form.Distribute
    val rates = posted.rates.getOrElse(round.rates)
    val ratingChanged = rates != round.rates
    val rated = round.copy(rates = rates).isRated
    // changed to yes/no or comments only: no criteria, no worst mark
    val toUnrated = ratingChanged && !rated
    val criteria =
      if (toUnrated) Nil
      // a vote type that stays unrated keeps its criteria on Distribute, whatever was posted (the one difference)
      else if (distribute && !rated) stored
      else posted.criteria.getOrElse(stored)
    val criteriaChanged = criteria != stored
    val worstMarkAllowed = rated && criteria.isEmpty
    val worstMark = !toUnrated && posted.worstMark.getOrElse(storedWorstMarkKept(round, stored, rated, criteria))
    Plan(
      rates = rates,
      ratingChanged = ratingChanged,
      rated = rated,
      criteria = criteria,
      criteriaChanged = criteriaChanged,
      worstMark = worstMark,
      // the criteria change with the rating
      ruleApplies = ratingChanged || criteriaChanged,
      criteriaRatedOnly = criteriaChanged && !rated && !ratingChanged,
      // only a worst mark posted on: a stored one the round can't have is cleared above
      worstMarkRefused = worstMark && !worstMarkAllowed
    )
  }
}
