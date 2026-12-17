package controllers

import db.scalikejdbc.{Rates, Round}
import play.api.data.FormError
import play.api.data.format.Formatter

/** A round's rating as the round form and the jurors form choose it (the maintainer's decision of 2026-12-01): a vote
  * type (`voteType`: comments only, yes/no, rating) and, for a rating, its highest rate (`maxRate`, "Highest rate",
  * an `<input type="number">`), instead of one select of every rating. The stored model is unchanged: the two map to
  * the rates id ([[Round.rates]]: 0 comments only, 1 yes/no, N a 1-N rating) here, and back for display.
  *
  * A client without `voteType` (an older page, a script) may post the rates id as `rates`, as before; an id that is no
  * rating is refused there. A rating's maximum outside [[MinMax]]..[[MaxMax]] or missing is refused at `maxRate`; a
  * maximum posted with another vote type is ignored (the box is hidden then by the script; without scripts it is shown,
  * and its value is ignored the same way).
  */
object RatingChoice {

  val CommentsOnly = "comments"
  val YesNo = "binary"
  val Rated = "rated"

  /** The vote types in the select's order, with their label keys. */
  val VoteTypes: Seq[(String, String)] =
    Seq(CommentsOnly -> "rating.comments.only", YesNo -> "rating.yes.no", Rated -> "round.vote.type.rated")

  val VoteTypeField = "voteType"
  val MaxRateField = "maxRate"
  val LegacyField = "rates"

  /** The highest rates a rating may have: every N in between is a stored rating ([[Round.rateRounds]], 1 to N). */
  val MinMax: Int = Round.rateRounds.map(_.maxRate).min
  val MaxMax: Int = Round.rateRounds.map(_.maxRate).max

  val MaxRateRequiredKey = "round.max.rate.required"
  val MaxRateRangeKey = "round.max.rate.range"

  /** The vote type of a stored rating. */
  def voteTypeOf(rates: Rates): String =
    if (rates.id == Round.commentsOnlyRound.id) CommentsOnly
    else if (rates.id == Round.binaryRound.id) YesNo
    else Rated

  /** The highest rate of a stored rating, a rating's only. */
  def maxRateOf(rates: Rates): Option[Int] = Option.when(voteTypeOf(rates) == Rated)(rates.maxRate)

  /** The rating a vote type and a posted maximum mean: its rates id, or the errors (at `maxRate`, `voteType`). */
  def ratesId(voteType: String, maxRate: Option[String], maxKey: String = MaxRateField,
      typeKey: String = VoteTypeField): Either[Seq[FormError], Int] =
    voteType.trim match {
      case CommentsOnly => Right(Round.commentsOnlyRound.id)
      case YesNo        => Right(Round.binaryRound.id)
      case Rated        =>
        maxRate.map(_.trim).filter(_.nonEmpty) match {
          case None       => Left(Seq(FormError(maxKey, MaxRateRequiredKey, Seq(MinMax, MaxMax))))
          case Some(text) =>
            text.toIntOption.filter(n => n >= MinMax && n <= MaxMax).flatMap(Round.ratesById.get)
              .filter(r => r.minRate == 1 && voteTypeOf(r) == Rated).map(_.id)
              .toRight(Seq(FormError(maxKey, MaxRateRangeKey, Seq(MinMax, MaxMax))))
        }
      case "" => Left(Seq(FormError(typeKey, "error.required")))
      case _  => Left(Seq(FormError(typeKey, "error.invalid")))
    }

  /** The form's fields for a stored rating: the vote type, and a rating's maximum. */
  def fields(ratesId: Int, prefix: String = ""): Map[String, String] =
    Round.ratesById.get(ratesId).fold(Map.empty[String, String]) { rates =>
      Map(key(prefix, VoteTypeField) -> voteTypeOf(rates)) ++ maxRateOf(rates).map(n =>
        key(prefix, MaxRateField) -> n.toString)
    }

  private def key(prefix: String, name: String): String = if (prefix.isEmpty) name else s"$prefix.$name"

  /** The posted rating: None when the form has neither the vote type nor the older `rates`. */
  private def bindOptional(prefix: String, data: Map[String, String]): Either[Seq[FormError], Option[Int]] =
    data.get(key(prefix, VoteTypeField)) match {
      case Some(voteType) =>
        ratesId(voteType, data.get(key(prefix, MaxRateField)), key(prefix, MaxRateField),
          key(prefix, VoteTypeField)).map(Some(_))
      case None =>
        data.get(key(prefix, LegacyField)).map(_.trim).filter(_.nonEmpty) match {
          case None         => Right(None)
          case Some(legacy) =>
            legacy.toIntOption.filter(Round.ratesById.contains).map(Some(_))
              .toRight(Seq(FormError(key(prefix, LegacyField), "error.invalid")))
        }
    }

  /** The round form's rating (`"" -> of(RatingChoice.required)`): required. */
  val required: Formatter[Int] = new Formatter[Int] {
    def bind(prefix: String, data: Map[String, String]): Either[Seq[FormError], Int] =
      bindOptional(prefix, data).flatMap(_.toRight(Seq(FormError(key(prefix, VoteTypeField), "error.required"))))
    def unbind(prefix: String, value: Int): Map[String, String] = fields(value, prefix)
  }

  /** The jurors form's rating (`"" -> of(RatingChoice.optional)`): None keeps the round's. */
  val optional: Formatter[Option[Int]] = new Formatter[Option[Int]] {
    def bind(prefix: String, data: Map[String, String]): Either[Seq[FormError], Option[Int]] = bindOptional(prefix, data)
    def unbind(prefix: String, value: Option[Int]): Map[String, String] =
      value.fold(Map.empty[String, String])(fields(_, prefix))
  }

  /** The highest rate the box starts with when the rating isn't chosen yet (the maintainer's decision of 2026-12-01). */
  val DefaultMax = 5

  /** The box's prefill: [[DefaultMax]], or the largest highest rate among the chosen previous rounds that are ratings,
    * if larger (the maintainer's decision of 2026-12-01: a 1-10 previous round prefills 10, a 1-3 or a yes/no one 5).
    */
  def prefill(previous: Seq[Round]): Int = (DefaultMax +: previous.flatMap(r => maxRateOf(r.rates))).max

  /** The highest rate of each of `rounds` that is a rating, by id: what round-form.js reads to prefill again when the
    * previous rounds change.
    */
  def ratedMaxes(rounds: Seq[Round]): Map[Long, Int] =
    rounds.flatMap(r => for (id <- r.id; max <- maxRateOf(r.rates)) yield id -> max).toMap

  /** An older client's posted form (a valid `rates`, no `voteType`) with the two controls' fields added, so a refused
    * save shows its rating in them.
    */
  def withLegacyFields[T](form: play.api.data.Form[T]): play.api.data.Form[T] =
    if (form.data.contains(VoteTypeField)) form
    else form.data.get(LegacyField).flatMap(_.trim.toIntOption).filter(Round.ratesById.contains)
      .fold(form)(id => form.copy(data = form.data ++ fields(id)))

  /** `data` with its rating replaced by the rating `ratesId` (its controls' fields; an older client's `rates` dropped). */
  def replaced(data: Map[String, String], ratesId: Int): Map[String, String] =
    data -- Seq(VoteTypeField, MaxRateField, LegacyField) ++ fields(ratesId)

  /** Whether `error` is the rating's: at the vote type, the box, or an older client's `rates`. */
  def isAnyRatingError(error: FormError): Boolean = isRatingError(error) || error.key == LegacyField

  /** The fields whose errors are the rating's (the forms show them at those fields). */
  def isRatingError(error: FormError): Boolean = {
    val field = error.key.split('.').last
    field == VoteTypeField || field == MaxRateField
  }
}
