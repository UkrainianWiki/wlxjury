package views

import db.scalikejdbc.Round
import org.specs2.mutable.Specification
import play.api.i18n.Messages.{parse, UrlMessageSource}
import play.api.i18n.{DefaultMessagesApi, Lang, MessagesImpl}
import services.distribution.RoundMembershipHandler
import services.jobs.JobError

import java.nio.file.Paths

/** How texts name a round (the maintainer, 2026-12-02): a named round by its name in the language's quotes, a
  * round with no name by its number, never "Round 3 (3)" (Round.description is the number then), with the
  * messages files as shipped.
  */
class RoundLabelSpec extends Specification {

  private val langs = Seq("en", "fr", "uk", "ru")

  private lazy val api: DefaultMessagesApi = new DefaultMessagesApi(langs.map { l =>
    l -> (parse(UrlMessageSource(Paths.get(s"conf/messages.$l").toUri.toURL), s"messages.$l") match {
      case Right(m)    => m
      case Left(error) => throw error
    })
  }.toMap)

  private def messages(lang: String) = MessagesImpl(Lang(lang), api)

  private val unnamed = Round(None, 3, None, contestId = 1L)
  private val blank   = Round(None, 3, Some("  "), contestId = 1L)
  private val named   = Round(None, 3, Some(" Final "), contestId = 1L)

  "a round's label" should {

    "be its number without a name, its name in the language's quotes with one" in {
      val quoted = langs.map(l => l -> RoundLabel.of(named)(messages(l))).toMap
      (RoundLabel.of(unnamed)(messages("en")) === "3") and (RoundLabel.of(blank)(messages("en")) === "3") and
        (quoted === Map("en" -> "“Final”", "uk" -> "«Final»", "ru" -> "«Final»", "fr" -> "«\u00a0Final\u00a0»")) and
        (RoundLabel.of(3L, Some("Final"))(messages("en")) === "“Final”")
    }

    "name a round in a page heading and in a refusal: Round 3, or Round “Final”, never Round 3 (3)" in {
      implicit val en: MessagesImpl = messages("en")
      // the round's header's h1 (round/menu), every round page's one heading
      (en("round.links.round", RoundLabel.of(unnamed)) === "Round 3") and
        (en("round.links.round", RoundLabel.of(named)) === "Round “Final”") and
        // the browser's title of a page with the round's header (RoundHeader.pageTitle): the round form's, File rules
        (en("round.page.title", en("round.tab.rules"), RoundLabel.of(unnamed)) === "File rules: round 3") and
        (en("round.page.title", en("round.tab.rules"), RoundLabel.of(named)) === "File rules: round “Final”") and
        (en("round.start.refused.retired", RoundLabel.of(unnamed)) === "Round 3 can't be started: its contest is retired.") and
        (en("round.start.refused.retired", RoundLabel.of(named)) ===
          "Round “Final” can't be started: its contest is retired.") and
        // a later placeholder, renumbered: what the job does
        (en("round.held.saved.start", RoundLabel.of(unnamed), "a juror is being added") ===
          "Round 3 will be started when its job ends (a juror is being added). Its jurors can't vote until then.")
    }

    "name the source edit's page by the words of the link that opens it, without the ellipsis, in every language" in {
      foreach(langs) { l =>
        val m = messages(l)
        (l, m("round.source.edit.title")) === ((l, m("round.source.edit.link").stripSuffix("…")))
      }
    }

    "name it so in every language, the number never in parentheses" in {
      foreach(langs) { l =>
        val m     = messages(l)
        val plain = m("round.links.round", RoundLabel.of(unnamed)(m))
        val quote = m("round.links.round", RoundLabel.of(named)(m))
        (plain must not(contain("(3)"))) and (plain must contain("3")) and (quote must contain(RoundLabel.of(named)(m))) and
          (quote must not(contain("3")))
      }
    }

    "name it in a job's refusal by its number or its name, stored without the reader's language" in {
      implicit val en: MessagesImpl = messages("en")
      val byNumber = RoundMembershipHandler.roundRefusal(RoundMembershipHandler.LinkedBusyKey, unnamed)
      val byName   = RoundMembershipHandler.roundRefusal(RoundMembershipHandler.ExcludedBusyKey, named)
      // as a job stored it before: its number and Round.description, shown as stored
      val legacy = JobError("round.membership.refused.linked.busy", Seq("3", "Final"))
      (byNumber.args === Seq("3")) and (byNumber.message must startWith("Round 3, which takes")) and
        (byName.args === Seq("Final")) and (byName.message must startWith("Round “Final”, whose files")) and
        (JobError.decode(byName.encode) === byName) and (JobError.decode(legacy.encode) === legacy) and
        (legacy.message must startWith("Round 3 (Final), which takes")) and
        (byName.message(messages("uk")) must contain("«Final»"))
    }
  }
}
