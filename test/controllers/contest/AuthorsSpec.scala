package controllers
package contest

import db.scalikejdbc._
import org.intracer.wmua.BinaryOrder
import org.intracer.wmua.{CriteriaRate, Vote}
import org.jsoup.Jsoup
import testkit.TestData
import testkit.{AppDbSpec, SerialGroup}
import views.WikiLinks

import scala.jdk.CollectionConverters._

/** Authors for staff, through the app: links from an author's name to their files in the
  * contest and to their Commons user page in the round's and the contest files page's large
  * views, the round's file list and the contest files page's conflicts of interest; the authors
  * list of a criteria round. The examples that only read the common fixture (the filter, the list,
  * their refusals) are [[AuthorsReadSpec]]'s. All of it only for the contest's admins, organizers
  * and root: never for jurors, nor for another contest's organizers. The authors list's order,
  * columns and numbers are tested on its page model ([[AuthorsPageSpec]]) and its table
  * ([[views.gallery.AuthorsViewSpec]]); what its rows count on the database
  * ([[db.scalikejdbc.authors.AuthorStatsSpec]]).
  */
class AuthorsSpec extends AppDbSpec with SerialGroup {
  override protected def serialReason: String =
    "empties the tables inside an example or a fixture"

  import AuthorsFixture._

  /** [[AuthorsFixture.build]] on empty tables. */
  private def fixture(): Fixture = {
    SharedTestDb.truncateAll()
    RegionCountCache.clear()
    build()
  }

  "the author links" should {

    "be on the round's large view, the contest files large view, the round's file list and the conflicts of interest" in {
      testDbApp { app =>
        val f = fixture()
        val (_, large) = get(app, f.organizer, s"/large/round/${f.binary.getId}/user/0/pageid/${f.p(4)}")
        val (_, contestLarge) = get(app, f.organizer, s"/contest/${f.contest.getId}/files/${f.p(4)}")
        val (_, fileList) = get(app, f.organizer, s"/filelist/round/${f.binary.getId}/user/0/page/1")
        val (_, coi) = get(app, f.organizer, routes.GalleryController.contestFiles(f.contest.getId, coi = true).url)
        // in a round's pages the name opens the round's list (the large view's and the file
        // list's own: all the jurors' votes in the binary order) with the author; the large view
        // has the contest files page as an icon beside it, the file list's rows have no third link
        val ofList = RoundList(f.binary, 0, order = ListOrder.Binary(BinaryOrder.Default))
          .withAuthor(Some(f.petro))
        def inRound(url: String) = (f.petro, url, WikiLinks.commonsUserUrl(f.petro))
        (authorLinks(large) === Seq(inRound(ofList.pageUrl(1)))) and
          (Jsoup.parse(large).selectFirst("#author a.author-files").attr("href") === filesUrl(f, Some(f.petro))) and
          (authorLinks(contestLarge) === Seq(petroLink(f))) and
          (authorLinks(fileList) must contain(inRound(ofList.withView(GalleryView.FileList).pageUrl(1)))) and
          (Jsoup.parse(fileList).select("td.file-author a.author-files").asScala must beEmpty) and
          (authorLinks(fileList).map(_._1) must contain(allOf("Ivan", "ivan", "Iván", "O'Brien"))) and
          (Jsoup.parse(coi).select("#coi-people .author-links").asScala.map(_.selectFirst("a.author-files").text) ===
            Seq(f.petro)) and
          (authorLinks(coi) === Seq(petroLink(f))) and (tiles(coi) === List(f.p(4))) and
          (tiles(get(app, f.organizer, authorLinks(coi).head._2)._2) === List(f.p(4))) and
          // the counts as the bar's (snippets/count, the maintainer's decision of 2026-11-16): the
          // tab's on every tab, not only its own, and each person's files, without brackets
          {
            val all = Jsoup.parse(get(app, f.organizer, routes.GalleryController.contestFiles(f.contest.getId).url)._2)
            val coiDoc = Jsoup.parse(coi)
            (all.select("#coi-tab:not(.active) > span.wlx-count").text === "1") and
              (coiDoc.select("#coi-tab.active > span.wlx-count").text === "1") and
              (coiDoc.select("#coi-people > li > span.wlx-count-pill > [aria-hidden=true]").asScala.map(
                _.text).toList === List("1")) and
              (coiDoc.select("#coi-people > li > span.wlx-count-pill > .visually-hidden").text === ", 1 file") and
              // (the words " (opens in a new tab)" of a Commons link, for screen readers, aside)
              (coiDoc.select("#coi-people > li").asScala.map { li =>
                val c = li.clone(); c.select(".wlx-ext-mark + .visually-hidden").remove(); c.text
              }
                .mkString(" ") must not(contain("("))) and
              (all.select("#file-tabs a").text must not(contain("(")))
          }
      }
    }
  }

  "the authors list" should {

    "read a criteria round's number of criteria, its averages shown per criterion" in {
      testDbApp { app =>
        val f = fixture()
        val criteria = TestData.insertRound(Round(None, 2, Some("Criteria"), contestId = f.contest.getId,
          rates = Round.ratesById(10), active = true, criterionIds = Seq(1L, 2L)))
        TestData.addRoundUsers(criteria, Seq(RoundUser(criteria.getId, f.juror.getId, "jury", active = true)))
        TestData.insertVotes(Seq(Vote(f.p(1), f.juror.getId, criteria.getId)))
        val vote = VoteJdbc.findBy(f.p(1), f.juror.getId, criteria.getId).get
        // 10 + 10 stored as 20: 10 stars a criterion
        val rated = Seq(1L, 2L).map(c => CriteriaRate.updateRate(vote.getId, c, 10))
        (rated === Seq(true, true)) and
          (rows(get(app, f.organizer, authorsUrl(f, Some(criteria)))._2) === Seq(
            "Ivan" -> Seq("1", "1 (100.0%)", "10.00")))
      }
    }
  }
}
