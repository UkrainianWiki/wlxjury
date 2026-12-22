package controllers
package round.edit.form

import db.scalikejdbc.Rates
import db.scalikejdbc.Round
import org.specs2.mutable.Specification
import play.api.data.Forms.{of, single}
import play.api.data.{Form, FormError}

/** [[RatingChoice]] without a database (the maintainer's decision of 2026-12-01): the vote type and a rating's highest
  * rate bind to every stored rating and back, a missing or out-of-range maximum is refused at `maxRate`, a maximum with
  * another vote type is ignored, and an older client's `rates` still binds. The jurors form's binding is
  * [[RoundReviewController.distributeForm]]'s.
  */
class RatingChoiceSpec extends Specification {
  sequential

  private val required = Form(single("" -> of(RatingChoice.required)))

  private def bind(data: (String, String)*): Either[Seq[FormError], Int] =
    required.bind(data.toMap).fold(f => Left(f.errors), Right(_))

  private def distribute(data: (String, String)*): Either[Seq[FormError], Option[Int]] =
    RoundReviewController.distributeForm.bind(data.toMap).fold(f => Left(f.errors), c => Right(c.rates))

  "the model" should {
    "have every highest rate from 3 to 20 as a 1-N rating, so the box can take any of them" in {
      (RatingChoice.MinMax, RatingChoice.MaxMax) === ((3, 20))
      forall(3 to 20) { n =>
        Round.ratesById.get(n).map(r => (r.minRate, r.maxRate)) must beSome((1, n))
      }
    }

    "express every stored rating with the two controls" in {
      Round.rates.map(r => RatingChoice.fields(r.id)) ===
        Seq(Map("voteType" -> "comments"), Map("voteType" -> "binary")) ++
        (3 to 20).map(n => Map("voteType" -> "rated", "maxRate" -> n.toString))
    }
  }

  "the round form's binding" should {
    "bind each vote type, and a rating with each maximum from 3 to 20" in {
      (bind("voteType" -> "comments") === Right(0)) and (bind("voteType" -> "binary") === Right(1)) and
        forall(3 to 20)(n => bind("voteType" -> "rated", "maxRate" -> n.toString) === Right(n)) and
        (bind("voteType" -> "rated", "maxRate" -> " 7 ") === Right(7))
    }

    "show a stored rating as the vote type and its maximum, binding back to the same rating" in {
      forall(Round.rates) { r =>
        val filled = required.fill(r.id)
        (filled("voteType").value must beSome(RatingChoice.voteTypeOf(r))) and
          (filled("maxRate").value === Option.when(r.id > 1)(r.id.toString)) and
          (bind(filled.data.toSeq: _*) === Right(r.id))
      }
    }

    "refuse a rating without a maximum, at maxRate" in {
      forall(Seq(Nil, Seq("maxRate" -> ""), Seq("maxRate" -> "  "))) { max =>
        bind(("voteType" -> "rated") +: max: _*) === Left(
          Seq(FormError("maxRate", RatingChoice.MaxRateRequiredKey, Seq(3, 20))))
      }
    }

    "refuse a maximum outside 3 to 20, or no whole number, at maxRate" in {
      forall(Seq("2", "1", "0", "-5", "21", "100", "5.5", "five", "1e1", "99999999999")) { max =>
        bind("voteType" -> "rated", "maxRate" -> max) === Left(
          Seq(FormError("maxRate", RatingChoice.MaxRateRangeKey, Seq(3, 20))))
      }
    }

    "ignore a maximum posted with another vote type (its box hidden, or without scripts, said to be for a rating)" in {
      (bind("voteType" -> "binary", "maxRate" -> "99") === Right(1)) and
        (bind("voteType" -> "comments", "maxRate" -> "7") === Right(0))
    }

    "refuse a missing or unknown vote type, at voteType" in {
      (bind() === Left(Seq(FormError("voteType", "error.required")))) and
        (bind("voteType" -> "") === Left(Seq(FormError("voteType", "error.required")))) and
        (bind("voteType" -> "5", "maxRate" -> "5") === Left(Seq(FormError("voteType", "error.invalid"))))
    }

    "take an older client's rates id, when it posts no vote type, and refuse one that is no rating" in {
      (bind("rates" -> "5") === Right(5)) and (bind("rates" -> "0") === Right(0)) and
        (bind("voteType" -> "binary", "rates" -> "5") === Right(1)) and
        (bind("rates" -> "2") === Left(Seq(FormError("rates", "error.invalid")))) and
        (bind("rates" -> "x") === Left(Seq(FormError("rates", "error.invalid"))))
    }
  }

  "the box's prefill (2026-12-01)" should {
    def round(id: Long, rates: Rates) = Round(Some(id), id, None, contestId = 1, rates = rates)

    "be 5, or the largest highest rate of the previous rounds that are ratings, if larger" in {
      (RatingChoice.prefill(Nil) === 5) and
        (RatingChoice.prefill(Seq(round(1, Round.ratesById(10)))) === 10) and
        (RatingChoice.prefill(Seq(round(1, Round.ratesById(3)))) === 5) and
        (RatingChoice.prefill(Seq(round(1, Round.binaryRound))) === 5) and
        (RatingChoice.prefill(Seq(round(1, Round.commentsOnlyRound))) === 5) and
        (RatingChoice.prefill(
          Seq(round(1, Round.ratesById(7)), round(2, Round.ratesById(12)), round(3, Round.binaryRound))) === 12)
    }

    "list the rated rounds' highest rates by id, for the script" in {
      RatingChoice.ratedMaxes(Seq(round(1, Round.ratesById(10)), round(2, Round.binaryRound), round(3, Round.ratesById(3)),
        round(4, Round.commentsOnlyRound))) === Map(1L -> 10, 3L -> 3)
    }
  }

  "an older client's rates" should {
    "fill the two controls of a refused form that has no vote type, and nothing else" in {
      val legacy = required.bind(Map("rates" -> "7")).withError("other", "error.invalid")
      (RatingChoice.withLegacyFields(legacy).data === Map("rates" -> "7", "voteType" -> "rated", "maxRate" -> "7")) and
        (RatingChoice.withLegacyFields(required.bind(Map("rates" -> "1"))).data ===
          Map("rates" -> "1", "voteType" -> "binary")) and
        (RatingChoice.withLegacyFields(required.bind(Map("rates" -> "2"))).data === Map("rates" -> "2")) and
        (RatingChoice.withLegacyFields(required.bind(Map("voteType" -> "rated", "rates" -> "7"))).data ===
          Map("voteType" -> "rated", "rates" -> "7"))
    }

    "be replaced, with the controls, by another rating" in {
      RatingChoice.replaced(Map("rates" -> "2", "voteType" -> "rated", "maxRate" -> "", "name" -> "R"), 1) ===
        Map("name" -> "R", "voteType" -> "binary")
    }
  }

  "the jurors form's binding" should {
    "bind each combination, and none (the round's rating kept) without the fields" in {
      (distribute("voteType" -> "comments") === Right(Some(0))) and
        (distribute("voteType" -> "binary", "maxRate" -> "") === Right(Some(1))) and
        (distribute("voteType" -> "rated", "maxRate" -> "20") === Right(Some(20))) and
        (distribute("rates" -> "10") === Right(Some(10))) and
        (distribute() === Right(None))
    }

    "refuse a rating without a maximum or outside 3 to 20, at maxRate" in {
      (distribute("voteType" -> "rated") === Left(
        Seq(FormError("maxRate", RatingChoice.MaxRateRequiredKey, Seq(3, 20))))) and
        (distribute("voteType" -> "rated", "maxRate" -> "21") ===
          Left(Seq(FormError("maxRate", RatingChoice.MaxRateRangeKey, Seq(3, 20))))) and
        (distribute("rates" -> "2") === Left(Seq(FormError("rates", "error.invalid"))))
    }

    "say which errors are the rating's (the jurors form shows those at their fields)" in {
      (RatingChoice.isRatingError(FormError("maxRate", "x")) must beTrue) and
        (RatingChoice.isRatingError(FormError("voteType", "x")) must beTrue) and
        (RatingChoice.isRatingError(FormError("rates", "x")) must beFalse) and
        (RatingChoice.isRatingError(FormError("jurors", "x")) must beFalse)
    }
  }
}
