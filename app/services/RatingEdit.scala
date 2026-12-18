package services

import db.scalikejdbc.{Rates, Round}

/** What a save of a round's rating settings writes and checks: its vote type and highest rate, its criteria and its
  * worst mark, decided from the round as read under its lock and what was posted. Two saves read it, each in its
  * transaction under the round's lock (db practices §5.4), and do the reads it asks for there:
  *  - the jurors form's Distribute of a round in review ([[RoundService.distributeReviewed]], [[Form.Distribute]]);
  *  - "Jurors and voting"'s Rating section of a round given out ([[RoundService.saveRating]], [[Form.Section]]).
  *
  * The two have the same rule but in three places, kept as they were when they were made one value (2026-12-18,
  * docs/plans/2026-12-15-test-levels.md, `extract-rules`; for the maintainer to decide):
  *  1. criteria posted for a yes/no or comments-only round whose vote type stays: Distribute ignores them (the stored
  *     ones kept), the Section takes them, and refuses them ([[Plan.criteriaRatedOnly]]) when they differ;
  *  1. a change of the criteria alone: Distribute checks it against the rating's rule
  *     ([[RoundService.ratingChangeRefusal]]: a cast vote, a later round taking its files, a job, a half-applied
  *     change, frozen), the Section only against the criteria's own lock (`RoundCriterion.updateIn`: running or with a
  *     vote);
  *  1. the worst mark: Distribute drops a stored one, not posted, when the criteria change to some, and refuses only
  *     one posted on; the Section keeps a stored one, not posted, and refuses it as it would one posted on.
  * Changed to yes/no or comments only, both clear the criteria and drop the worst mark (the round form's #184 rule).
  * Which of several refusals is reported, and the file score rule, are the saves' own.
  */
object RatingEdit {

  /** The save that reads the rule, where the two differ (see above). */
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
    *                          ([[org.intracer.wmua.Criterion.validationError]]) and written
    *                          (`RoundCriterion.updateIn`, which refuses them once the round runs or has a vote)
    * @param worstMark         the worst mark after the save
    * @param ruleApplies       the save is refused if the rating's rule refuses a change
    *                          ([[RoundService.ratingChangeRefusal]], read under the lock)
    * @param criteriaRatedOnly refused: other criteria for a yes/no or comments-only round
    *                          ([[org.intracer.wmua.Criterion.RatedOnly]]); never for Distribute, which ignores them
    * @param worstMarkRefused  refused: a worst mark for a round that is not rated, or has criteria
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
      // difference 1: a vote type that stays unrated keeps its criteria on Distribute, whatever was posted
      else if (distribute && !rated) stored
      else posted.criteria.getOrElse(stored)
    val criteriaChanged = criteria != stored
    val worstMark =
      if (toUnrated) false
      else posted.worstMark.getOrElse(
        // difference 3: Distribute drops a stored worst mark when criteria come
        if (distribute && criteriaChanged && criteria.nonEmpty) false else round.worstMark)
    val worstMarkNotAllowed = !rated || criteria.nonEmpty
    Plan(
      rates = rates,
      ratingChanged = ratingChanged,
      rated = rated,
      criteria = criteria,
      criteriaChanged = criteriaChanged,
      worstMark = worstMark,
      // difference 2: on Distribute a change of the criteria alone is the rating's rule's too
      ruleApplies = ratingChanged || (distribute && criteriaChanged),
      criteriaRatedOnly = criteriaChanged && !rated && !ratingChanged,
      // difference 3: Distribute refuses only a worst mark posted on
      worstMarkRefused = worstMark && worstMarkNotAllowed && (!distribute || posted.worstMark.contains(true))
    )
  }
}
