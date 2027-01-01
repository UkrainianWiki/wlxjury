package controllers
package contest

import org.jsoup.Jsoup
import play.api.Application
import play.api.libs.json.JsValue
import testkit.FixtureRows
import testkit.ReadOnlyFixtureSpec
import views.ExternalLinksCheck

import scala.jdk.CollectionConverters._

/** Authors for staff, through the app, the examples that only read (the fixture built once,
  * testkit.ReadOnlyFixtureSpec): the author links' Commons page and a juror who sees no author;
  * the contest files page's author filter (exact: "Ivan", "ivan" and "Iván" are three authors)
  * with its removable chip; the authors list served from its page model, linked, and refused.
  * Only for the contest's admins, organizers and root: never for jurors, nor for another
  * contest's organizers. The examples that write or add to the fixture are [[AuthorsSpec]]'s.
  */
class AuthorsReadSpec extends ReadOnlyFixtureSpec[AuthorsFixture.Fixture] {

  import AuthorsFixture._

  override protected def buildFixture(app: Application): Fixture = build()

  override protected def fixtureRows(f: Fixture): FixtureRows.Roots =
    FixtureRows.Roots(contests = Set(f.contest.getId, f.otherRound.contestId), accounts = Set(f.root.getId),
      pageIds = f.pages.toSet)

  "the author links" should {

    "open the Commons user page in a new tab, and link the files with the author as stored" in {
      readApp { app =>
        val f = fixture
        val (_, large) = get(app, f.organizer, s"/contest/${f.contest.getId}/files/${f.p(7)}")
        val commons = Jsoup.parse(large).selectFirst("#author a.author-commons")
        (commons.attr("href") === "https://commons.wikimedia.org/wiki/User:O%27Brien") and
          (commons.attr("target") === "_blank") and (commons.attr("rel") === "noopener") and
          (Jsoup.parse(large).selectFirst("#author a.author-files").attr("href") === filesUrl(f, Some("O'Brien")))
      }
    }

    "show a juror no author anywhere: large view, its JSON, file list" in {
      readApp { app =>
        val f = fixture
        val r = f.binary.getId
        val u = f.juror.getId
        val (_, large) = get(app, f.juror, s"/large/round/$r/user/$u/pageid/${f.p(4)}")
        val json = request(app, f.juror, s"/large/round/$r/user/$u/pageid/${f.p(4)}", json = true)
        val (_, list) = get(app, f.juror, s"/filelist/round/$r/user/$u/page/1")
        val jsonAuthors = contentAsJson(json).as[Seq[JsValue]].map(v => (v \ "image" \ "author").asOpt[String])
        (large must not(contain("Грушко"))) and (large must not(contain("author-files"))) and
          (large must not(contain("author-round-files"))) and
          (large must not(contain("commons.wikimedia.org/wiki/User:"))) and
          (jsonAuthors must contain(beNone).forall) and
          (list must not(contain("author-links"))) and (list must not(contain("Грушко"))) and
          (list must not(contain("O'Brien")))
      }
    }
  }

  "the contest files page's author filter" should {

    "list the author's files only, matched exactly: case and accents count" in {
      readApp { app =>
        val f = fixture
        (tiles(get(app, f.organizer, filesUrl(f, Some("Ivan")))._2) === List(f.p(1), f.p(5))) and
          (tiles(get(app, f.organizer, filesUrl(f, Some("ivan")))._2) === List(f.p(2))) and
          (tiles(get(app, f.organizer, filesUrl(f, Some("Iván")))._2) === List(f.p(3))) and
          (tiles(get(app, f.organizer, filesUrl(f, Some("IVAN")))._2) === Nil) and
          (tiles(get(app, f.organizer, filesUrl(f, Some("Ivan ")))._2) === Nil) and
          (tiles(get(app, f.organizer, filesUrl(f, Some(f.petro)))._2) === List(f.p(4))) and
          (tiles(get(app, f.organizer, filesUrl(f, Some("Ivan"), deleted = true))._2) === List(f.p(5)))
      }
    }

    "link the author's Commons page beside the filter in a new tab, with Commons' mark" in {
      readApp { app =>
        val f = fixture
        val doc = Jsoup.parse(get(app, f.organizer, filesUrl(f, Some(f.petro)))._2)
        (doc.select("a.author-commons").size === 1) and
          (ExternalLinksCheck.problems(doc) must beEmpty) and
          // and the guide's help link (HelpLinks), on GitHub
          (ExternalLinksCheck.sites(doc) === Set("commons", "other"))
      }
    }

    "show a chip with the author and the files' count, which removes the filter" in {
      readApp { app =>
        val f = fixture
        val (code, page) = get(app, f.organizer, filesUrl(f, Some("Ivan")))
        val chip = Jsoup.parse(page).selectFirst("#author-filter")
        val remove = chip.selectFirst("#author-filter-remove").attr("href")
        val (_, all) = get(app, f.organizer, remove)
        (code === OK) and (chip.selectFirst(".author-chip").text must startWith("Author: Ivan")) and
          // the count a pill of its own (a name may end in digits), read as ", 2 files"
          (chip.select(".author-chip > span.wlx-count-pill > [aria-hidden=true]").text === "2") and
          (chip.select(".author-chip > span.wlx-count-pill > .visually-hidden").text === ", 2 files") and
          (remove === filesUrl(f)) and (tiles(all) === List(f.p(1), f.p(2), f.p(3), f.p(4), f.p(5), f.p(6), f.p(7))) and
          (all must not(contain("author-filter")))
      }
    }

    "keep the author in the large view and its neighbours" in {
      readApp { app =>
        val f = fixture
        val (_, page) = get(app, f.organizer, filesUrl(f, Some("Ivan")))
        val largeUrl =
          """class="wlx-tile-link" href="([^"]*)"""".r.findFirstMatchIn(page).get.group(1).replace("&amp;", "&")
        val (_, large) = get(app, f.organizer, largeUrl)
        val next = """href="([^"]*)" title="Next""".r.findFirstMatchIn(large).map(_.group(1).replace("&amp;", "&"))
        (largeUrl === routes.GalleryController.contestFileLarge(f.contest.getId, f.p(1), author = Some("Ivan")).url) and
          (next === Some(routes.GalleryController.contestFileLarge(f.contest.getId, f.p(5), author = Some("Ivan")).url))
      }
    }

    "refuse a juror and another contest's organizer, and let root in" in {
      readApp { app =>
        val f = fixture
        (get(app, f.juror, filesUrl(f, Some("Ivan")))._1 === FORBIDDEN) and
          (get(app, f.otherOrganizer, filesUrl(f, Some("Ivan")))._1 === FORBIDDEN) and
          (tiles(get(app, f.root, filesUrl(f, Some("Ivan")))._2) === List(f.p(1), f.p(5)))
      }
    }
  }

  "the authors list" should {

    "show the contest's distinct authors (byte for byte) with their files, linked" in {
      readApp { app =>
        val f = fixture
        val (code, page) = get(app, f.organizer, authorsUrl(f))
        val doc = Jsoup.parse(page)
        (code === OK) and
          (doc.selectFirst(
            "#authors-summary").text === "Contest: 5 authors, 7 files; most by one author: 2 (28.6%)") and
          (doc.selectFirst("#authors-without").text === "Files without a stored author: 1") and
          (rows(page).map { case (a, cells) => a -> cells.head } ===
            Seq("Ivan" -> "2", "ivan" -> "1", "Iván" -> "1", "O'Brien" -> "1", f.petro -> "1")) and
          (authorLinks(page) must contain(petroLink(f)))
      }
    }

    "show a round's votes in the order asked, its column heads toggling it with the round tabs' choices kept" in {
      readApp { app =>
        val f = fixture
        val choices = "&order=newest&group=none"
        val (code, page) = get(app, f.organizer, authorsUrl(f, Some(f.binary), Some("-approval")) + choices)
        val doc = Jsoup.parse(page)
        val links = doc.select("#authors-table th a").asScala.toSeq
        // approval rates 100% (Ivan, Петро), 0% (ivan, O'Brien), none (Iván)
        (code === OK) and (rows(page).map(_._1) === Seq("Ivan", f.petro, "ivan", "O'Brien", "Iván")) and
          (rows(page).toMap.apply("Ivan") === Seq("1", "1 (100.0%)", "0 (0.0%)", "0 (0.0%)", "100.0%")) and
          (heads(page) === Seq("N", "Author", "Files", "Approved", "Rejected by all", "Not voted yet",
            "Approval rate")) and
          (doc.selectFirst("th[aria-sort]").attr("aria-sort") === "descending") and
          (doc.selectFirst("th a[data-sort=approval]").attr("href") ===
            authorsUrl(f, Some(f.binary), Some("approval")) + choices) and
          (links must not(beEmpty)) and (links.forall(_.attr("href").endsWith(choices)) must beTrue) and
          // the request's language reaches the numbers' form
          (rows(get(app, f.organizer, authorsUrl(f, Some(f.binary), Some("-approval")), lang = "uk")._2).toMap
            .apply("Ivan") === Seq("1", "1 (100,0%)", "0 (0,0%)", "0 (0,0%)", "100,0%"))
      }
    }

    "be linked from the contest files page and the round's statistics" in {
      readApp { app =>
        val f = fixture
        val (_, files) = get(app, f.organizer, filesUrl(f))
        val (_, stat) = get(app, f.organizer, s"/roundstat/${f.binary.getId}")
        (Jsoup.parse(files).selectFirst("#authors-link").attr("href") === authorsUrl(f)) and
          (Jsoup.parse(stat).selectFirst("#round-authors-link a").attr("href") === (authorsUrl(f,
            Some(f.binary)) + "&group=none"))
      }
    }

    "refuse a juror and another contest's organizer; a round of another contest is not found" in {
      readApp { app =>
        val f = fixture
        val (jurorCode, jurorPage) = get(app, f.juror, authorsUrl(f))
        (jurorCode === FORBIDDEN) and (jurorPage must not(contain("Ivan"))) and
          (get(app, f.juror, authorsUrl(f, Some(f.binary)))._1 === FORBIDDEN) and
          (get(app, f.otherOrganizer, authorsUrl(f))._1 === FORBIDDEN) and
          (get(app, f.otherOrganizer, authorsUrl(f, Some(f.binary)))._1 === FORBIDDEN) and
          (get(app, f.organizer, authorsUrl(f, Some(f.otherRound)))._1 === NOT_FOUND) and
          (get(app, f.admin, authorsUrl(f))._1 === OK) and
          (get(app, f.root, authorsUrl(f))._1 === OK) and
          (get(app, f.root, authorsUrl(f, Some(f.binary)))._1 === OK)
      }
    }
  }
}
