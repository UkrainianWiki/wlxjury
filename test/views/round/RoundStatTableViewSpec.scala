package views
package round

import controllers.RoundOrigin
import controllers.RoundStat
import db.scalikejdbc.{Round, User}
import flow.Availability
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.i18n.Messages
import play.api.mvc.{Flash, Request}
import testkit.AppSpec

import scala.jdk.CollectionConverters._

/** The round statistics' table (roundStatTable.scala.html), also the Jurors table of "Jurors and voting": each
  * juror's gallery and file list in any round, as links drawn as buttons (never a button inside a link), disabled
  * with no files; Pause/Resume as the page's `flow.RoundActions` answer has it; the jury's changes only where the page
  * passes them ("Jurors and voting"), never on the statistics; the other jurors' votes only where the page's controller
  * says the viewer sees them (`others`, GalleryService.othersVotesVisible). No database or Play app: its rounds have
  * no jurors per file and no reassign offered, so the template's two reads left (the waiting files, the jurors whose
  * files can be reassigned) are not run.
  */
class RoundStatTableViewSpec extends AppSpec {

  import LargeViewRenders._

  private implicit val req: Request[_] = LargeViewRenders.request("/roundstat/1")
  private implicit val flash: Flash = Flash()
  private implicit val msgs: Messages = LargeViewRenders.messages(req)

  private val admin = User("Admin", "admin@example.org", id = Some(9), roles = Set("admin"), contestId = Some(1))
  private val idle = User("Idle", "idle@example.org", id = Some(2), roles = Set("jury"), contestId = Some(1))

  private def render(round: Round): Document = Jsoup.parse(contentAsString(views.html.roundStatTable(admin, round,
    RoundStat(Seq(juror, idle), round, Seq(round), Map(juror.getId -> 3), Map(juror.getId -> Map(1 -> 2, 0 -> 1)), 3,
      Map(1 -> 2)),
    Availability.Offered, others = true)))

  /** A juror's row's files cell: the fifth. */
  private def filesCell(doc: Document, row: Int) = doc.select("tbody tr").get(row).select("td").get(4)

  "the round statistics" should {

    "link each juror's gallery and file list, in a rated, a criteria and a yes/no round" in {
      forall(Seq(ratedRound, criteriaRound, binaryRound)) { round =>
        val links = filesCell(render(round), 0).select("a").asScala.toList
        (links.map(_.attr("href")) must_== List(
          s"/gallery/round/${round.getId}/user/${juror.getId}/page/1?sort=rate",
          s"/filelist/round/${round.getId}/user/${juror.getId}/page/1?sort=rate")) and
          (links.map(_.attr("aria-label")) must_== List("gallery", "filelist")) and
          (links.map(_.attr("title")) must_== List("gallery", "filelist")) and
          (links.forall(_.hasClass("btn")) must beTrue) and
          (links.exists(_.hasClass("disabled")) must beFalse) and
          (filesCell(render(round), 0).text must_== "3")
      }
    }

    "disable a juror's links with no files: no href, out of the tab order, still a link by its role" in {
      // an <a> without href has no role, and its aria-label is then not allowed: the role keeps the name
      val links = filesCell(render(ratedRound), 1).select("a").asScala.toList
      (links.size must_== 2) and
        (links.forall(l =>
          l.hasClass("disabled") && !l.hasAttr("href") && l.attr("aria-disabled") == "true" &&
            l.attr("tabindex") == "-1" && l.attr("role") == "link" && l.attr("aria-label").nonEmpty) must beTrue)
    }

    "count a binary round's files with an approval, a vote yet to come and a rejection, linking each list" in {
      val doc = Jsoup.parse(contentAsString(views.html.roundStatTable(admin, binaryRound,
        RoundStat(Seq(juror), binaryRound, Seq(binaryRound), Map(juror.getId -> 3),
          Map(juror.getId -> Map(1 -> 2, 0 -> 1)), 4, Map(1 -> 2, 0 -> 3, -1 -> 1)),
        Availability.Hidden, others = true)))
      val footer = doc.select("tfoot th").asScala.toList
      val byRate = footer.drop(2)
      (footer.size must_== 5) and
        // as wide as the rows: the total's four columns, the files, selected, unrated, rejected
        (doc.select("thead th").size must_== 8) and
        (footer.head.attr("colspan") must_== "4") and
        (footer.head.select("small").text must_== "round.stat.total.note") and
        (byRate.map(_.ownText) must_== List("2", "3", "1")) and
        (byRate.map(_.select("a").asScala.toList.map(_.attr("href"))) must_== List("selected", "unrated", "rejected")
          .map(filter =>
            List(s"/byrate/round/${binaryRound.getId}/user/0/page/1?filter=$filter&sort=rate",
              s"/filelist/round/${binaryRound.getId}/user/0/page/1?filter=$filter&sort=rate")))
    }

    "show the jurors' pause buttons where Pause/Resume is offered; where refused, each juror's state and the reason once; where hidden, the state" in {
      val organizer = User("Org", "org@example.org", id = Some(8), roles = Set("organizer"), contestId = Some(1))
      val paused = idle.copy(active = Some(false))
      def table(viewer: User, pause: Availability) = Jsoup.parse(
        contentAsString(views.html.roundStatTable(viewer, ratedRound,
          RoundStat(Seq(juror, paused), ratedRound, Seq(ratedRound), Map(juror.getId -> 3), Map.empty, 3, Map.empty),
          pause, others = true)))

      /** Each row's fourth cell, the state's. */
      def states(doc: Document) = doc.select("tbody tr").asScala.toList.map(_.select("td").get(3))
      val asAdmin = table(admin, Availability.Offered)
      def asText(doc: Document) =
        (doc.select("form[id^=set-active-form-]").size must_== 0) and
          (doc.select("tbody button").size must_== 0) and
          // the same columns, the state as text
          (doc.select("thead th").size must_== 7) and
          (doc.select("thead th").get(3).text must_== "juror.voting") and
          (states(doc).map(_.attr("data-state")) must_== List("active", "paused")) and
          (states(doc).map(_.text) must_== List("juror.voting.active", "juror.voting.paused")) and
          (doc.select("tfoot th").first.attr("colspan") must_== "4") and
          (doc.select("tbody tr").first.select("td").get(4).text must_== "3")
      val refused = table(admin, Availability.Refused("round.juror.busy"))
      (asAdmin.select("form[id^=set-active-form-]").size must_== 2) and
        (asAdmin.select("thead th").get(3).ownText must_== "juror.pause.resume") and
        (asAdmin.select("thead th a[data-help-topic=pause-juror]").size must_== 1) and
        (asAdmin.select(".juror-voting").size must_== 0) and
        (asAdmin.select("#round-juror-pause-refused").size must_== 0) and
        // a paused juror's button resumes their voting
        (states(asAdmin).map(_.select("button").attr("aria-label")) must_== List("juror.stop", "juror.start")) and
        // on the statistics, the forms come back there
        (asAdmin.select("form[id^=set-active-form-] input[name=from]").asScala.map(_.attr("value")).toSet must_== Set(
          "stat")) and
        asText(refused) and (refused.select("#round-juror-pause-refused").text must_== "round.juror.busy") and
        forall(Seq(organizer, admin)) { viewer =>
          val doc = table(viewer, Availability.Hidden)
          asText(doc) and (doc.select("#round-juror-pause-refused").size must_== 0)
        }
    }

    "link none of the jury's changes on the statistics, and a paused juror's Resume and give a fair share… on Jurors and voting where the add is offered" in {
      val paused = idle.copy(active = Some(false))
      val stat =
        RoundStat(Seq(juror, paused), ratedRound, Seq(ratedRound), Map(juror.getId -> 3), Map.empty, 3, Map.empty)
      val changes =
        "a.round-juror-share, a.round-juror-reassign, #round-juror-add-link, #round-quorum-link, #round-stat-table-actions"
      val statistics =
        Jsoup.parse(contentAsString(views.html.roundStatTable(admin, ratedRound, stat, Availability.Offered, true)))
      val jurorsPage =
        Jsoup.parse(contentAsString(views.html.roundStatTable(admin, ratedRound, stat, Availability.Offered, true,
          here = RoundOrigin.Jurors, jurorsAdd = Availability.Offered)))
      val refusedAdd =
        Jsoup.parse(contentAsString(views.html.roundStatTable(admin, ratedRound, stat, Availability.Offered, true,
          here = RoundOrigin.Jurors, jurorsAdd = Availability.Refused("job.error.rebalance.busy"))))
      (statistics.select(changes).size must_== 0) and
        (jurorsPage.select("a.round-juror-share").asScala.map(_.attr("href")).toList must_==
          List(s"/admin/rounds/${ratedRound.getId}/jurors?add=${paused.getId}#round-jurors-add")) and
        (jurorsPage.select("form[id^=set-active-form-] input[name=from]").asScala.map(_.attr("value")).toSet must_== Set(
          "jurors")) and
        (refusedAdd.select("a.round-juror-share").size must_== 0)
    }

    "show a viewer who does not see the other jurors' votes (a juror of the open round) each juror's progress and their own lists only: no other juror's selections, rejections or lists, no lists or totals of all the jurors' votes" in {
      val stat = RoundStat(Seq(juror, idle), binaryRound, Seq(binaryRound), Map(juror.getId -> 3, idle.getId -> 2),
        Map(juror.getId -> Map(1 -> 2, 0 -> 1), idle.getId -> Map(1 -> 1, -1 -> 1)), 4, Map(1 -> 3, 0 -> 1, -1 -> 1))
      def table(others: Boolean) = Jsoup.parse(contentAsString(views.html.roundStatTable(juror, binaryRound, stat,
        Availability.Hidden, others)))
      def links(doc: Document, of: Long) = doc.select(s"table a[href*=/user/$of/]").size
      def cells(doc: Document, css: String) = doc.select(css).asScala.toList.map(_.text)
      val own = table(others = false)
      val all = table(others = true)
      (links(own, juror.getId) must be_>(0)) and (links(own, idle.getId) === 0) and (links(own, 0) === 0) and
        (cells(own, "td.juror-selected").map(_ == "—") === List(false, true)) and
        (cells(own, "td.juror-rejected").last === "—") and
        (cells(own, "th.round-total-rate") === List("—", "—", "—")) and
        (filesCell(own, 1).text === "2") and
        // the same table where the viewer sees them
        (links(all, idle.getId) must be_>(0)) and (links(all, 0) must be_>(0)) and
        (cells(all, "th.round-total-rate") must beEmpty)
    }

    "have no button inside a link" in {
      forall(Seq(ratedRound, binaryRound)) { round =>
        render(round).select("a button").size must_== 0
      }
    }
  }
}
