package controllers
package contest.series

import db.scalikejdbc.{ContestJuryJdbc, Round, SeriesJdbc, SharedTestDb}
import org.jsoup.Jsoup
import play.api.test._
import services.diagnostics.HealthFixtures
import testkit.TestData.createRoot
import testkit.{AppDbSpec, SerialGroup, TestData, Unique}

import scala.jdk.CollectionConverters._

/** Root's series proposals and the contests list (contest series plan §5.3, §6): root creates a
  * series, confirms proposals in bulk and undoes the batch, assigns, retires and un-retires a
  * contest; the contests page's Series and Status menus; a proposal beside a same-year contest
  * flagged by its round files only. The proposals group every contest by type and country, and the
  * assignment refuses one that changed since root saw it, so the examples empty the tables first
  * and run alone. The series pages' other examples are [[SeriesControllerSpec]]'s.
  */
class SeriesAssignSpec extends AppDbSpec with SeriesRequests with SerialGroup {
  override protected def serialReason: String =
    "empties the tables inside an example: root's proposals and the contests list read every contest"

  "root's series proposals" should {

    "let root create a series, confirm proposals as a batch, undo it, and retire a contest" in {
      testDbApp { implicit app =>
        // the proposals and the contests list read every contest: none of the earlier specs'
        SharedTestDb.truncateAll()
        val root = createRoot()
        // live series' names are unique (series.live_name): the names root gives, tagged
        val (wle, wlm) = (Unique.name("Wiki Loves Earth in Ukraine"), Unique.name("WLM in Ukraine"))
        val y24 = TestData.insertContest("Wiki Loves Monuments", 2024, "Ukraine")
        val y25 = TestData.insertContest("Wiki Loves Monuments", 2025, "Ukraine")
        val created =
          send(POST, "/admin/series", Some(root), "name" -> wle, "contestType" -> "wle",
            "country" -> "Ukraine")
        status(created) === SEE_OTHER
        SeriesJdbc.findAll().map(_.name) === Seq(wle)

        val page = Jsoup.parse(contentAsString(send(GET, "/admin/series/assign", Some(root))))
        page.select("fieldset.series-proposal").asScala.map(_.attr("data-proposal")).toSeq === Seq("wlm:ua")
        page.select("input[name=existing.wlm:ua]").attr("value") === "none"
        page.select("input[name=c.wlm:ua]").asScala.map(_.attr("value")).toSet === Set(y24.getId.toString,
          y25.getId.toString)

        // y24 left out by unticking it
        // what root didn't see is refused, nothing written: a contest not in the proposal, another series offered
        val other = TestData.insertContest("Wiki Loves Earth", 2025, "Nepal")
        for (form <- Seq(
            Seq("p" -> "wlm:ua", "existing.wlm:ua" -> "none", "c.wlm:ua" -> other.getId.toString),
            Seq("p" -> "wlm:ua", "existing.wlm:ua" -> "7", "c.wlm:ua" -> y25.getId.toString),
            Seq("p" -> "wle:np", "existing.wle:np" -> "none", "c.wle:np" -> other.getId.toString,
              "c.wle:np" -> y25.getId.toString))) {
          val refused = send(POST, "/admin/series/assign", Some(root), form: _*)
          flash(refused).get("series-error") must beSome("series.assign.changed")
        }
        ContestJuryJdbc.findAll().flatMap(_.seriesId) must beEmpty
        SeriesJdbc.findAll().map(_.name) === Seq(wle)
        TestData.deleteContest(other.getId)

        val confirmed =
          send(POST, "/admin/series/assign", Some(root), "p" -> "wlm:ua", "name.wlm:ua" -> wlm,
            "existing.wlm:ua" -> "none", "c.wlm:ua" -> y25.getId.toString)
        status(confirmed) === SEE_OTHER
        flash(confirmed).get("series-done") must beSome("series.assign.done")
        val series = SeriesJdbc.findAll().find(_.name == wlm).get
        ContestJuryJdbc.findById(y25.getId).flatMap(_.seriesId) must beSome(series.id)
        ContestJuryJdbc.findById(y24.getId).flatMap(_.seriesId) must beNone

        val batch = flash(confirmed).get("series-batch").get.toLong
        val list = contentAsString(send(GET, "/admin/series", Some(root)))
        list must contain(s"/admin/series/batches/$batch/undo")
        status(send(POST, s"/admin/series/batches/$batch/undo", Some(root))) === SEE_OTHER
        ContestJuryJdbc.findById(y25.getId).flatMap(_.seriesId) must beNone

        // a contest's series page: assign, retire, un-retire
        status(send(POST, s"/admin/contests/${y24.getId}/series", Some(root),
          "seriesId" -> series.id.toString)) === SEE_OTHER
        ContestJuryJdbc.findById(y24.getId).flatMap(_.seriesId) must beSome(series.id)
        val retired = send(POST, s"/admin/contests/${y24.getId}/retire", Some(root), "comment" -> "a test")
        flash(retired).get("series-done") must beSome("contest.retired.done")
        ContestJuryJdbc.findById(y24.getId).exists(_.retired) must beTrue
        val contestPage = contentAsString(send(GET, s"/admin/contests/${y24.getId}/series", Some(root)))
        contestPage must contain("a test")
        "series\\.[a-z.]+".r.findAllIn(contestPage.replaceAll("data-[a-z]+=\"[^\"]*\"", "")).toSeq must beEmpty

        // the contests page: retired ones only behind the Status menu, the series column and menu
        val contests = Jsoup.parse(contentAsString(send(GET, "/contests?year=all", Some(root))))
        contests.select("tr.contest-row").asScala.map(_.attr("data-contest")).toSeq === Seq(y25.getId.toString)
        val retiredOnly = Jsoup.parse(contentAsString(send(GET, "/contests?year=all&status=retired", Some(root))))
        retiredOnly.select("tr.contest-row").asScala.map(_.attr("data-contest")).toSeq === Seq(y24.getId.toString)
        retiredOnly.select("tr.contest-row td.contest-series a").text() === wlm
        val bySeries =
          Jsoup.parse(contentAsString(send(GET, s"/contests?year=all&status=all&series=${series.id}", Some(root))))
        bySeries.select("tr.contest-row").asScala.map(_.attr("data-contest")).toSeq === Seq(y24.getId.toString)
        bySeries.select("#contests-series-menu").size === 1
      }
    }

    "confirm a proposal beside a same-year contest flagged by its round files only" in {
      testDbApp { implicit app =>
        // the proposals and the contests list read every contest: none of the earlier specs'
        SharedTestDb.truncateAll()
        val root = createRoot()
        val ticked = TestData.insertContest("Wiki Loves Monuments", 2025, "Ukraine")
        // the same type, country and year, flagged only by its round's files (Armenia's)
        val files = Unique.pageIds(10)
        val host = HealthFixtures.contestWithFiles("Wiki Loves Monuments", 2025, "Ukraine",
          None, files)
        HealthFixtures.inCountries("Category:Images from Wiki Loves Monuments 2025 in ",
          "Armenia" -> files)
        HealthFixtures.round(host, 1, "Armenia", files = files,
          status = Round.Status.Paused)
        val page = Jsoup.parse(contentAsString(send(GET, "/admin/series/assign", Some(root))))
        page.select("input[name=c.wlm:ua]").asScala.map(_.attr("value")).toSeq === Seq(ticked.getId.toString)
        page.select(s"tr.series-left-row[data-contest=${host.getId}]").attr("data-reason") === "reuse"
        val confirmed =
          send(POST, "/admin/series/assign", Some(root), "p" -> "wlm:ua", "name.wlm:ua" -> Unique.name("WLM in Ukraine"),
            "existing.wlm:ua" -> "none", "c.wlm:ua" -> ticked.getId.toString)
        flash(confirmed).get("series-error") must beNone
        flash(confirmed).get("series-done") must beSome("series.assign.done")
        ContestJuryJdbc.findById(ticked.getId).flatMap(_.seriesId) must beSome
        ContestJuryJdbc.findById(host.getId).flatMap(_.seriesId) must beNone
      }
    }

  }
}
