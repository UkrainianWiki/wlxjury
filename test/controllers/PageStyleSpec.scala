package controllers

import db.scalikejdbc.{Series, User}
import org.intracer.wmua.ContestJury
import org.specs2.mutable.Specification
import play.api.mvc.{AnyContentAsEmpty, Request, Results}
import play.api.test.FakeRequest
import services.ContestStyles

import java.time.Instant
import scala.collection.mutable

/** Which colours a page shows (docs/plans/2026-12-10-contest-themes.md, "Which colours a page shows",
  * D1), without a database: the contest's default by its series' type, campaign and name; the
  * user's own choice over it; the contest the page runs in, moved by an action's own switch; and
  * what `Secured`'s builders put on the request and the result. The router, the database and the
  * cookie: [[StyleSpec]].
  */
class PageStyleSpec extends Specification {

  private def contest(name: String, campaign: Option[String] = None, country: String = "Ukraine") =
    ContestJury(Some(1), name, 2025, country, None, campaign = campaign)

  private def series(contestType: Option[String]) =
    Series(1, "A series", contestType, Some("Ukraine"), None, None, Instant.EPOCH, None, None)

  "a contest's default set" should {

    "be Spring for WLE and Autumn for WLM, by the campaign, else the name" in {
      ContestStyles.of(contest("Wiki Loves Earth"), None) === Style.Spring
      ContestStyles.of(contest("Wiki Loves Monuments"), None) === Style.Autumn
      ContestStyles.of(contest("wiki loves monuments"), None) === Style.Autumn
      ContestStyles.of(contest("WLE 2025 in Ukraine"), None) === Style.Spring
      ContestStyles.of(contest("Custom", Some("wle-UA"), "Whatever"), None) === Style.Spring
      // the campaign wins over the name
      ContestStyles.of(contest("Wiki Loves Earth", Some("wlm-de")), None) === Style.Autumn
    }

    "be Wikimedia Codex for any other type, and for a contest of no type" in {
      ContestStyles.of(contest("Wiki Loves Folklore"), None) === Style.Codex
      ContestStyles.of(contest("Wiki Loves Science"), None) === Style.Codex
      ContestStyles.of(contest("Photo contest"), None) === Style.Codex
      ContestStyles.of(contest("contest10"), None) === Style.Codex
      ContestStyles.of(contest(""), None) === Style.Codex
    }

    "be its series' type when the series has one, else its own" in {
      ContestStyles.of(contest("Photo contest"), Some(series(Some("wle")))) === Style.Spring
      ContestStyles.of(contest("Wiki Loves Earth"), Some(series(Some("wlm")))) === Style.Autumn
      ContestStyles.of(contest("Wiki Loves Monuments"), Some(series(Some("folklore")))) === Style.Codex
      ContestStyles.of(contest("Wiki Loves Monuments"), Some(series(None))) === Style.Autumn
    }

    "map the type codes exactly, case and spaces aside" in {
      Style.ofContestType(Some("wle")) === Style.Spring
      Style.ofContestType(Some("WLM")) === Style.Autumn
      Style.ofContestType(Some(" wlm ")) === Style.Autumn
      Style.ofContestType(Some("wl")) === Style.Codex
      Style.ofContestType(Some("wlme")) === Style.Codex
      Style.ofContestType(Some("spring")) === Style.Codex
      Style.ofContestType(None) === Style.Codex
    }
  }

  "a choice of POST /style" should {
    "be contest (As the contest) or one of the sets, exactly" in {
      Style.choice("contest") === Some(None)
      Style.choice("codex") === Some(Some(Style.Codex))
      Style.choice("spring") === Some(Some(Style.Spring))
      Style.choice("autumn") === Some(Some(Style.Autumn))
      forall(Seq("Contest", "Spring", " autumn", "", "wle", "wlm", "dark", "none", "\"><b>"))(v => Style.choice(v) must beNone)
    }
  }

  /** A contest reader that counts its reads: contest 1 is Autumn, 2 Spring, any other Codex. */
  private class Reads extends (Long => Style) {
    val ids: mutable.Buffer[Long] = mutable.Buffer.empty
    def apply(id: Long): Style = { ids += id; Map(1L -> (Style.Autumn: Style), 2L -> Style.Spring).getOrElse(id, Style.Codex) }
  }

  "a page's set" should {

    "be the user's choice, whatever the contest, without reading it" in {
      val reads = new Reads
      forall(Seq("codex" -> Style.Codex, "spring" -> Style.Spring, "autumn" -> Style.Autumn)) { case (value, set) =>
        val page = PageStyle(Some(value), Some(1L), reads)
        page.moveTo(Some(2L))
        page.style === set
      }
      reads.ids must beEmpty
    }

    "be the contest's for no choice and for any other stored value, read once" in {
      forall(Seq(None, Some("wle"), Some("Spring"), Some(""), Some("contest"))) { stored =>
        val reads = new Reads
        val page = PageStyle(stored, Some(1L), reads)
        (page.style === Style.Autumn) and (page.style === Style.Autumn) and (reads.ids.toSeq === Seq(1L))
      }
    }

    "be Wikimedia Codex with no contest (root without one), reading nothing" in {
      val reads = new Reads
      PageStyle(None, None, reads).style === Style.Codex
      reads.ids must beEmpty
    }

    "follow the contest the page moves to, read at once if it was read before" in {
      val reads = new Reads
      val page = PageStyle(None, Some(1L), reads)
      page.resolve()
      page.moveTo(Some(2L))
      reads.ids.toSeq === Seq(1L, 2L)
      page.style === Style.Spring
      page.moveTo(Some(2L)) // the same contest: no read
      page.moveTo(None)
      page.style === Style.Codex
      reads.ids.toSeq === Seq(1L, 2L)

      // not read before: read when asked, for the contest it is in then
      val lazyReads = new Reads
      val later = PageStyle(None, Some(1L), lazyReads)
      later.moveTo(Some(2L))
      lazyReads.ids must beEmpty
      later.style === Style.Spring
      lazyReads.ids.toSeq === Seq(2L)
    }

    "stay fixed when fixed" in {
      val page = PageStyle.fixed(Style.Spring)
      page.moveTo(Some(1L))
      page.style === Style.Spring
    }
  }

  private val juror1 = User("Juror", "juror@example.org", id = Some(5), roles = Set("jury"), contestId = Some(1))
  private val juror2 = juror1.copy(contestId = Some(2))

  "Secured.styled, around a page builder's action" should {

    "put the user's set on the request, read before the action, and mark a page GET's result" in {
      val reads = new Reads
      var during = Option.empty[Style]
      var readBefore = false
      val result = Secured.styled(juror1, FakeRequest("GET", "/x"), reads) { request =>
        readBefore = reads.ids.nonEmpty
        during = Some(Style.forPage(request))
        Results.Ok
      }
      readBefore must beTrue
      during === Some(Style.Autumn)
      result.attrs.get(Style.Shown) === Some(Style.Autumn)
    }

    "mark no POST, script request or prefetch, and read nothing for a script before it asks" in {
      val requests = Seq(
        FakeRequest("POST", "/x"),
        FakeRequest("GET", "/x").withHeaders("X-Requested-With" -> "XMLHttpRequest"),
        FakeRequest("GET", "/x").withHeaders("Sec-Fetch-Mode" -> "cors"),
        FakeRequest("GET", "/x").withHeaders("Sec-Purpose" -> "prefetch")
      )
      forall(requests) { request =>
        Secured.styled(juror1, request, new Reads)(_ => Results.Ok).attrs.get(Style.Shown) must beNone
      }
      val reads = new Reads
      Secured.styled(juror1, FakeRequest("GET", "/x").withHeaders("X-Requested-With" -> "XMLHttpRequest"), reads)(
        _ => Results.Ok)
      reads.ids must beEmpty
    }

    "keep a set already on the request" in {
      val reads = new Reads
      val fixed: Request[AnyContentAsEmpty.type] = FakeRequest("GET", "/x").addAttr(Style.Page, PageStyle.fixed(Style.Spring))
      val result = Secured.styled(juror1, fixed, reads)(request => Results.Ok(Style.forPage(request).value))
      reads.ids must beEmpty
      result.attrs.get(Style.Shown) === Some(Style.Spring)
    }

    "show the resource's contest after an action's own switch" in {
      val reads = new Reads
      val result = Secured.styled(juror1, FakeRequest("GET", "/x"), reads) { implicit request =>
        Secured.switchingContest(juror1, juror2)(Results.Ok(Style.forPage(request).value))
      }
      result.attrs.get(Style.Shown) === Some(Style.Spring)
      reads.ids.toSeq === Seq(1L, 2L)
    }
  }

  "a page without a set (signed out)" should {
    "show the style cookie's" in {
      Style.forPage(FakeRequest().withCookies(play.api.mvc.Cookie(Style.CookieName, "autumn"))) === Style.Autumn
      Style.forPage(FakeRequest()) === Style.Codex
      Style.forPage(FakeRequest().withCookies(play.api.mvc.Cookie(Style.CookieName, "autumn"))
        .addAttr(Style.Page, PageStyle.fixed(Style.Spring))) === Style.Spring
    }
  }
}
