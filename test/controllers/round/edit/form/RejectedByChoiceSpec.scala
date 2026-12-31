package controllers
package round.edit.form

import db.scalikejdbc.{Round, User}
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.i18n.Messages
import play.api.test.Helpers
import testkit.AppSpec
import ua.org.wikimedia.wlx.jury.RejectedMode

import scala.jdk.CollectionConverters._

/** The round form's rejection choice and compatibility with the two older fields. */
class RejectedByChoiceSpec extends AppSpec {
  private implicit val messages: Messages = Helpers.stubMessages()

  private val base = Map(
    "number" -> "0", "name" -> "Final", "contest" -> "1", "roles" -> "jury",
    "distribution" -> "0", "rates" -> "1", "minMpx" -> "", "minSize" -> "", "mediaType" -> "all",
    "jurors[0]" -> "1")

  private def bound(data: Map[String, String]): Option[Int] =
    EditRound.editRoundForm.bind(base ++ data).get.round.prevRejectedBy

  /** The choices (value, text) and the selected value, for a round stored with `prevRejectedBy`. */
  private def choices(
      prevRejectedBy: Option[Int],
      mode: RejectedMode = RejectedMode.Default
  ): (Seq[(String, String)], Seq[String]) = {
    val round = new Round(id = Some(2), number = 2, name = Some("Final"), contestId = 1, rates = Round.binaryRound,
      previous = Some("1"), prevRejectedBy = prevRejectedBy, prevRejectedMode = mode)
    val form = EditRound.editRoundForm.fill(EditRound(round, Seq(1L), None))
    val html = views.html.round.edit
      .imageFiltering(form, Seq(round.copy(id = Some(1), previous = None)), Map.empty, User("u", "e@e", Some(1L)),
        noEdit = false)
      .body
    val options = Jsoup.parse(html).select("#rejectFilters select#rejectionFilter option").asScala.toSeq
    (options.map(o => o.attr("value") -> o.text), options.filter(_.hasAttr("selected")).map(_.attr("value")))
  }

  private def filters(round: Round, rounds: Seq[Round]) = {
    val form = EditRound.editRoundForm.fill(EditRound(round, Seq(1L), None))
    Jsoup.parse(views.html.round.edit.imageFiltering(form, rounds, Map.empty, User("u", "e@e", Some(1L)), noEdit = false)
      .body)
  }

  "the rejected-by filter" should {
    val binary = new Round(id = Some(1), number = 1, contestId = 1, rates = Round.binaryRound)
    val rated = binary.copy(id = Some(2), number = 2, rates = Round.ratesById(5))
    val sources = Seq(binary, rated, rated.copy(id = Some(3), worstMark = true),
      rated.copy(id = Some(4), hasCriteria = true), binary.copy(id = Some(5), rates = Round.commentsOnlyRound))
    val next = binary.copy(id = None, number = 6)

    "be offered only from a yes/no round or a rated round with worst marks enabled" in {
      filters(next, sources).getElementById("rejectFilters").className === "round1 round3"
    }

    "hide inapplicable filters when the form already has a previous round selected" in {
      val plain = filters(next.copy(previous = Some("2")), sources)
      val worst = filters(next.copy(previous = Some("3")), sources)
      // the hidden attribute, never a style attribute (the CSP's style-src, the own-gallery plan's G-7)
      def hidden(doc: Document, id: String) = doc.getElementById(id).hasAttr("hidden")
      (hidden(plain, "rejectFilters") must beTrue) and (hidden(plain, "selectFilters") must beTrue) and
        (hidden(worst, "rejectFilters") must beFalse) and (hidden(worst, "selectFilters") must beTrue) and
        (hidden(plain, "prevRoundFilters") must beFalse) and
        (hidden(filters(next, sources), "prevRoundFilters") must beTrue) and
        (plain.select("[style]").size === 0) and (worst.select("[style]").size === 0)
    }

    "show a saved rejection filter if its source has since turned worst marks off" in {
      val saved = next.copy(id = Some(6), previous = Some("2"), prevRejectedBy = Some(2))
      val rejection = filters(saved, sources :+ saved).getElementById("rejectFilters")
      (rejection.hasClass("round2") must beTrue) and
        (rejection.hasAttr("hidden") must beFalse)
    }

    "offer one control with no guessed thresholds before the cut preview loads" in {
      val selects = filters(next.copy(previous = Some("1")), sources).select("#rejectFilters select").asScala.toSeq
      val values = selects.flatMap(_.select("option").asScala.map(_.attr("value")))
      (selects.map(_.attr("name")) === Seq("rejectionFilter")) and
        (values === Seq("none"))
    }
  }

  "the rejected-by choices" should {
    "select the no-filter choice by default" in {
      val (options, selected) = choices(None)
      (options.headOption must beSome("none" -> "rejected.by.no.filter")) and
        (selected === Seq("none"))
    }

    "select a stored mode and count, including an older count above six" in {
      (choices(Some(2))._2 === Seq("exclude:2")) and
        (choices(Some(2), RejectedMode.Only)._2 === Seq("only:2")) and
        (choices(Some(8), RejectedMode.Only)._2 === Seq("only:8"))
    }
  }

  "the rejected-by field" should {
    "store the empty choice, 0 and none as no filter, a number as itself" in {
      (bound(Map("rejectedBy" -> "")) must beNone) and (bound(Map("rejectedBy" -> "0")) must beNone) and
        (bound(Map.empty) must beNone) and (bound(Map("rejectedBy" -> "2")) must beSome(2))
    }
  }

  "the rejected-by mode (V93)" should {
    def round(data: Map[String, String]) = EditRound.editRoundForm.bind(base ++ data).get.round

    "bind the mode and count together and allow clearing a filter with one choice" in {
      val exclude = round(Map("rejectionFilter" -> "exclude:2"))
      val only = round(Map("rejectionFilter" -> "only:4"))
      (exclude.prevRejectedMode === RejectedMode.Exclude) and
        (exclude.prevRejectedBy must beSome(2)) and
        (only.prevRejectedMode === RejectedMode.Only) and
        (only.prevRejectedBy must beSome(4)) and
        (round(Map("rejectionFilter" -> "none", "rejectedBy" -> "3")).prevRejectedBy must beNone)
    }

    "reject incomplete or invalid combined choices" in {
      Seq("only", "none:2", "exclude:0", "only:-1", "unknown:2", "exclude:2:3").forall { value =>
        EditRound.editRoundForm.bind(base + ("rejectionFilter" -> value)).error("rejectionFilter").isDefined
      } must beTrue
    }

    "exclude for a client without it (the meaning before V93), keep only with \"only\", none with \"none\"" in {
      (round(Map("rejectedBy" -> "2")).prevRejectedMode === RejectedMode.Exclude) and
        (round(Map("rejectedBy" -> "2",
          "rejectedMode" -> "exclude"))
          .prevRejectedMode === RejectedMode.Exclude) and
        (round(Map("rejectedBy" -> "2",
          "rejectedMode" -> "only"))
          .prevRejectedMode === RejectedMode.Only) and
        (round(Map("rejectedBy" -> "2", "rejectedMode" -> "only")).prevRejectedBy must beSome(2)) and
        (round(Map("rejectedMode" -> "none")).prevRejectedBy must beNone) and
        (round(Map.empty).prevRejectedBy must beNone)
    }

    "refuse a mode without X, and X with \"none\", by their messages" in {
      def errors(data: Map[String, String]) = EditRound.editRoundForm.bind(base ++ data).globalErrors.map(_.message)
      (errors(Map("rejectedMode" -> "exclude")) === Seq(EditRound.RejectedByCountMissing)) and
        (errors(Map("rejectedMode" -> "only", "rejectedBy" -> "")) === Seq(EditRound.RejectedByCountMissing)) and
        (errors(Map("rejectedMode" -> "none", "rejectedBy" -> "2")) === Seq(EditRound.RejectedByWithoutMode)) and
        (errors(Map("rejectedMode" -> "none")) must beEmpty)
    }

    "refuse an unknown mode" in {
      (EditRound.editRoundForm.bind(
        base ++ Map("rejectedBy" -> "2", "rejectedMode" -> "all")).hasErrors must beTrue) and
        (EditRound.editRoundForm.bind(base ++ Map("rejectedBy" -> "2", "rejectedMode" -> "ONLY")).hasErrors must beTrue)
    }

  }
}
