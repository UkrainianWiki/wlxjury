package controllers
package round.edit.form

import db.scalikejdbc.{Round, User}
import org.jsoup.Jsoup
import play.api.i18n.Messages
import play.api.test.Helpers
import testkit.AppSpec

import scala.jdk.CollectionConverters._

/** The round form shows "No filter" and preserves its stored threshold while the preview loads
  * the reachable choices (CutPickerFormSpec). The legacy 0 still binds as no filter.
  */
class MinJurorsChoiceSpec extends AppSpec {
  private implicit val messages: Messages = Helpers.stubMessages()

  private val base = Map(
    "number" -> "0", "name" -> "Final", "contest" -> "1", "roles" -> "jury",
    "distribution" -> "0", "rates" -> "1", "minMpx" -> "", "minSize" -> "", "mediaType" -> "all",
    "jurors[0]" -> "1")

  private def bound(minJurors: String): Option[Int] =
    EditRound.editRoundForm.bind(base + ("minJurors" -> minJurors)).get.round.prevSelectedBy

  /** The image filtering part of the form, for a round stored with `prevSelectedBy`. */
  private def page(prevSelectedBy: Option[Int]) = {
    val round = new Round(id = Some(2), number = 2, name = Some("Final"), contestId = 1, rates = Round.binaryRound,
      previous = Some("1"), prevSelectedBy = prevSelectedBy)
    val form = EditRound.editRoundForm.fill(EditRound(round, Seq(1L), None))
    val html = views.html.round.edit
      .imageFiltering(form, Seq(round.copy(id = Some(1), previous = None)), Map.empty, User("u", "e@e", Some(1L)),
        noEdit = false)
      .body
    Jsoup.parse(html)
  }

  /** The choices (value, text) and the selected value, for a round stored with `prevSelectedBy`. */
  private def choices(prevSelectedBy: Option[Int]): (Seq[(String, String)], Seq[String]) = {
    val options = page(prevSelectedBy).select("select#minJurors option").asScala.toSeq
    (options.map(o => o.attr("value") -> o.text), options.filter(_.hasAttr("selected")).map(_.attr("value")))
  }

  "the minimum jurors choices" should {
    "show only no filter before loading the preview for a form without a stored threshold" in {
      val (options, selected) = choices(None)
      (options === Seq("" -> "selected.by.no.filter")) and (selected === Seq(""))
    }

    "have no help" in {
      page(None).select("#minJurors_help").isEmpty must beTrue
    }

    "include and select the stored threshold while the preview loads" in {
      val (options, selected) = choices(Some(2))
      (options.map(_._1) === Seq("", "2")) and (selected === Seq("2"))
    }

    "show a stored 0 as no filter, with the same choices" in {
      val (options, selected) = choices(Some(0))
      (options === choices(None)._1) and (selected === Seq(""))
    }
  }

  "the minimum jurors field" should {
    "store the empty choice and 0 as no filter, a number as itself" in {
      (bound("") must beNone) and (bound("0") must beNone) and (bound("2") must beSome(2))
    }
  }
}
