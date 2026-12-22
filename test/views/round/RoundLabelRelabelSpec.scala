package views
package round

import db.scalikejdbc.Round
import org.specs2.mutable.Specification
import play.api.i18n.Messages.{UrlMessageSource, parse}
import play.api.i18n.{DefaultMessagesApi, Lang, MessagesImpl}
import services.jobs.JobError

import java.nio.file.Paths

/** A service's refusal shown on a round page names its rounds as the page does ([[RoundLabel.relabel]], review I2): an
  * argument the English text puts after the word "round" that is the number of a round the caller has becomes that
  * round's label; an account, a count, a `{i,choice}` stay; a round the caller doesn't have keeps its number. With the
  * messages files as shipped, in every language.
  */
class RoundLabelRelabelSpec extends Specification {
  sequential

  private val langs = Seq("en", "fr", "uk", "ru")

  private lazy val api: DefaultMessagesApi = new DefaultMessagesApi(langs.map { l =>
    l -> (parse(UrlMessageSource(Paths.get(s"conf/messages.$l").toUri.toURL), s"messages.$l") match {
      case Right(m)    => m
      case Left(error) => throw error
    })
  }.toMap)

  private def messages(lang: String) = MessagesImpl(Lang(lang), api)

  private val finale = Round(Some(10L), 2, Some("Finale"), 1L)
  private val top = Round(Some(11L), 3, Some("Top"), 1L)
  private val plain = Round(Some(12L), 4, None, 1L)

  "a refusal's rounds" should {

    "be named by their labels where the English text puts the argument after \"round\"" in {
      implicit val en: MessagesImpl = messages("en")
      (RoundLabel.roundArgs("job.error.rebalance.already.juror") === Set(1)) and
        (RoundLabel.roundArgs("round.half.applied.score.rule") === Set(0, 1)) and
        (RoundLabel.roundArgs("round.quorum.refused.same") === Set(0)) and
        (RoundLabel.roundArgs("job.error.rebalance.receiver") === Set(1)) and
        (RoundLabel.message(JobError("job.error.rebalance.already.juror", Seq("Jane", "2")), Seq(finale)) must
          contain("Jane is already an active juror of round “Finale”"))
    }

    "name the round at hand and another the caller has, each by its own label; one it hasn't by its number" in {
      implicit val en: MessagesImpl = messages("en")
      val both = RoundLabel.message(JobError("round.half.applied.score.rule", Seq("2", "3")), Seq(finale, top))
      val atHand = RoundLabel.message(JobError("round.half.applied.score.rule", Seq("2", "3")), Seq(finale))
      (both must contain("“Finale”")) and (both must contain("a change to round “Top”")) and
        (atHand must contain("“Finale”")) and (atHand must contain("a change to round 3"))
    }

    "leave an argument that isn't a round as it is, even one equal to a round's number" in {
      implicit val en: MessagesImpl = messages("en")
      // an account's id 2, a round 2 at hand: only the round's argument relabelled
      val receiver = RoundLabel.message(JobError("job.error.rebalance.receiver", Seq("2", "2")), Seq(finale))
      // the jurors per file, a {1,choice}: a number still
      val same = RoundLabel.message(JobError("round.quorum.refused.same", Seq("2", "2")), Seq(finale))
      (receiver must startWith("Account 2,")) and (receiver must contain("round “Finale”")) and
        (same must contain("“Finale”")) and (same must contain("2 jurors"))
    }

    "name a round with no name by its number, and say so in every language" in {
      (RoundLabel.message(JobError("job.error.rebalance.already.juror", Seq("Jane", "4")), Seq(plain))(
        messages("en")) must
        contain("round 4")) and
        foreach(langs) { l =>
          val m = messages(l)
          val text = RoundLabel.message(JobError("job.error.rebalance.already.juror", Seq("Jane", "2")), Seq(finale))(m)
          (text must contain("Finale")) and (text must not(contain(" 2"))) and (text must not(contain("{")))
        }
    }
  }
}
