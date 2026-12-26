package controllers
package round.edit.form

import db.scalikejdbc._
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import services.CutPicker
import testkit.FixtureRows
import testkit.{ReadOnlyFixtureSpec, RoundFormSource}

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** The round form's cut picker, the examples that only read (the fixture built once,
  * testkit.ReadOnlyFixtureSpec): the new-round form's top N (no free number box, no threshold field, the
  * cut list's URL); the cut list's answers that list no cut (no previous round, the form's own errors, a
  * refused list of rounds to leave out) and its refusals (another contest's round, a missing one, an
  * organizer, a juror, another contest's admin, signed out); a started round's stored cut read only in
  * File rules; the rating view's divider, its page, and its authorization unchanged. The rest is
  * [[CutPickerFormSpec]]'s.
  */
class CutPickerFormReadSpec extends ReadOnlyFixtureSpec[CutPickerForms.ReadFixture] {

  import CutPickerForms._

  override protected def buildFixture(app: Application): ReadFixture = buildRead()

  override protected def fixtureRows(f: ReadFixture): FixtureRows.Roots =
    f.cut.accounts.rows ++ FixtureRows.Roots(contests = Set(f.elsewhere.contestId))

  "the new-round form" should {

    "have no free top-N box and no \"Choose N\", but the stored N (none), the cut list's URL and the no-script line" in {
      readApp { implicit app =>
        val contest = fixture.contest
        val page = doc(route(app,
          request(GET, fixture.cut.admin, s"/admin/rounds/new?contestId=${contest.getId}",
            Nil))
          .get)
        (page.select("input[name=topImages][type=number]").size === 0) and
          (page.select("select#topImages").size === 0) and
          (page.select("#topImages_field #topImages").text === "No top N: all matching files") and
          (page.select("#topImages-choose, [formaction*=cut-preview]").size === 0) and
          (page.select(s"#top-n[data-cut-url=$CutList]:not([data-cut-loaded])").size === 1) and
          (page.select("#round-form").attr("data-csrf-token") must not(beEmpty)) and
          // without scripts: a line says the list needs them (the form needs scripts anyway)
          (Jsoup.parse(page.select("#top-n noscript").html()).text ===
            "The list of cuts needs JavaScript: turn it on and reload the page.") and
          (page.select("#top-n-status[role=status][aria-live=polite]").size === 1) and
          (page.select("#topImages_help").text === "Choose the previous rounds first.") and
          // no target (decided 2026-11-26): the admin picks from the list
          (page.select("#topImagesTarget").size === 0)
      }
    }
  }

  "the cut list (loaded in place)" should {

    "without a previous round, say to choose one, with no ranking and no error" in {
      readApp { implicit app =>
        val (contest, prev) = (fixture.contest, fixture.prev)
        val result =
          preview(app, fixture.cut.admin, newRound(contest, prev).filterNot(_._1.startsWith("previousRound")): _*)
        val page = doc(result)
        (status(result) === OK) and (page.select("select#topImages").size === 0) and
          (page.select("#topImages_help").text === "Choose the previous rounds first.") and
          (page.select(".invalid-feedback, .is-invalid").size === 0)
      }
    }

    "say the form's own errors keep the list from loading, naming a form-wide one" in {
      readApp { implicit app =>
        val (contest, prev) = (fixture.contest, fixture.prev)
        val binary = fixture.binary
        val result =
          preview(app, fixture.cut.admin, newRound(contest, prev, "previousRound[1]" -> binary.getId.toString): _*)
        val page = doc(result)
        (status(result) === OK) and (page.select("select#topImages").size === 0) and
          (page.select("#top-n-form-invalid").text must startWith(
            "The cuts are listed once the form’s errors are corrected.")) and
          (page.select("div[data-cut-announce]").attr("data-cut-announce") ===
            "The cuts are listed once the form’s errors are corrected.")
      }
    }

    "show a refused list of rounds to leave out as its translated message, in the box" in {
      readApp { implicit app =>
        val (contest, prev) = (fixture.contest, fixture.prev)
        // the previous round can't also be left out (V95): refused, its message translated, as a save shows it
        val result =
          preview(app, fixture.cut.admin, newRound(contest, prev, "excludeRounds[0]" -> prev.getId.toString): _*)
        val page = doc(result)
        (status(result) === OK) and (page.select("select#topImages").size === 0) and
          (page.select("#top-n-form-invalid span").text ===
            "A round to leave out can't also be a previous round of this round: it would leave out all its files.")
      }
    }

    "answer 403 for another contest's round and 404 for a missing one" in {
      readApp { implicit app =>
        val (contest, prev) = (fixture.contest, fixture.prev)
        val elsewhere = fixture.elsewhere
        val other = preview(app, fixture.cut.admin, newRound(contest, prev, "id" -> elsewhere.getId.toString): _*)
        // 999999: an id the database never assigns (generated ids start at 1,000,000, testing practices §2.1a)
        val missing = preview(app, fixture.cut.admin, newRound(contest, prev, "id" -> "999999"): _*)
        (status(other) === FORBIDDEN) and ((contentAsJson(other) \ "error").as[String] === "forbidden") and
          (contentAsString(other) must not(contain("topImages"))) and
          (status(missing) === NOT_FOUND) and ((contentAsJson(missing) \ "error").as[String] === "round_not_found")
      }
    }

    "be refused to an organizer, a juror and another contest's admin, as JSON; signed out, a JSON 401" in {
      readApp { implicit app =>
        val (contest, prev) = (fixture.contest, fixture.prev)
        val body = newRound(contest, prev)
        val signedOut = route(app,
          FakeRequest(POST, CutList).withFormUrlEncodedBody(RoundFormSource.withSource(body): _*)
            .withCSRFToken)
          .get
        val script = route(app,
          FakeRequest(POST, CutList).withFormUrlEncodedBody(RoundFormSource.withSource(body): _*)
            .withHeaders("X-Requested-With" -> "XMLHttpRequest").withCSRFToken)
          .get
        val organizer = preview(app, fixture.cut.organizer, body: _*)
        (status(preview(app, fixture.cut.organizer, body: _*)) === FORBIDDEN) and
          (status(preview(app, fixture.cut.juror1, body: _*)) === FORBIDDEN) and
          (status(preview(app, fixture.cut.otherAdmin, body: _*)) === FORBIDDEN) and
          (status(signedOut) === UNAUTHORIZED) and (status(script) === UNAUTHORIZED) and
          ((contentAsJson(script) \ "error").as[String] === "unauthenticated") and
          ((contentAsJson(organizer) \ "error").as[String] === "forbidden") and
          (contentAsString(organizer) must not(contain("topImages")))
      }
    }
  }

  "an existing round's top N" should {

    "hold a stored N, even one inside a tie, in File rules' Which files of a round given out (its own form, task B5), until its cut list loads; the cut list posted without the form's flag says why not" in {
      readApp { implicit app =>
        val (contest, prev) = (fixture.contest, fixture.prev)
        val stored = fixture.stored
        val page = doc(route(app,
          request(GET, fixture.cut.admin,
            s"/admin/rounds/${stored.getId}/rules", Nil))
          .get)
        val sent = preview(app, fixture.cut.admin,
          newRound(contest, prev, "id" -> stored.getId.toString,
            "number" -> "2"): _*)
        (page.select("#round-rules-files form#round-form input[type=hidden][name=topImages]").attr("value") === "3") and
          (page.select("#round-rules-files form#round-form input[name=sourcePreview][value=true]").size === 1) and
          (status(sent) === CONFLICT) and ((contentAsJson(sent) \ "error").as[String] === "not_editable") and
          ((contentAsJson(sent) \ "message").as[String] ===
            "The files of round “Old” are no longer chosen by its filters, so its top N can’t be changed.")
      }
    }

    "hold a started round's stored threshold, or both, in File rules' Which files of a round given out (task B5)" in {
      readApp { implicit app =>
        val (contest, prev) = (fixture.contest, fixture.prev)
        val both = fixture.both
        val page = doc(route(app,
          request(GET, fixture.cut.admin,
            s"/admin/rounds/${both.getId}/rules", Nil))
          .get)
        (page.select("#round-rules-files form#round-form input[type=hidden][name=topImages]").attr("value") === "5") and
          (page.select("#round-rules-files form#round-form input[type=hidden][name=minAvgRate]").attr(
            "value") must contain("7.5"))
      }
    }
  }

  "the rating view's cut" should {

    def byRate(app: Application, email: String, round: Round, query: String, page: Int = 1): Future[Result] =
      route(app, request(GET, email, s"/byrate/round/${round.getId}/user/0/page/$page$query", Nil)).get

    def divider(page: Document): Option[(String, Int)] =
      Option(page.selectFirst(".wlx-cut-divider")).map(d =>
        d.text -> d.parent.children.asScala.indexWhere(_ == d))

    "show the divider after file N, named as the control names it, only at a cut" in {
      readApp { implicit app =>
        val prev = fixture.prev
        val at4 = doc(byRate(app, fixture.cut.admin, prev, "?sort=rate&cut=4"))
        val inTie = doc(byRate(app, fixture.cut.admin, prev, "?sort=rate&cut=3"))
        val text = doc(byRate(app, fixture.cut.admin, prev, "?sort=rate&cut=zz%3Cscript%3E"))
        (divider(at4) === Some("Cut: top 4 · score ≥ 8.0" -> 4)) and
          (at4.select(".wlx-cut-divider[data-file-anchor=cut]").size === 1) and
          (divider(inTie) must beNone) and (divider(text) must beNone) and
          (contentAsString(byRate(app, fixture.cut.admin, prev, "?sort=rate&cut=zz%3Cscript%3E")) must not(
            contain("zz<script>")))
      }
    }

    "show it on the page of file N only" in {
      readApp { implicit app =>
        val prev = fixture.prev
        // the fixture's 20 files more, places 9 to 28
        // 8 + 10 files score at least 4: the cut 18 is on page 2, its 3rd file
        val url = CutPicker.viewUrl(prev.getId, None, 18)
        val page2 = doc(route(app, request(GET, fixture.cut.admin, url.stripSuffix("#cut"), Nil)).get)
        val page1 = doc(byRate(app, fixture.cut.admin, prev, "?sort=rate&cut=18"))
        val next = page1.selectFirst("#pagenav a[rel=next]").attr("href")
        val previous = page2.selectFirst("#pagenav a[rel=prev]").attr("href")
        val jump = page1.selectFirst("#pagenav form.pager-jump").attr("data-page-url")
        val invalid = doc(byRate(app, fixture.cut.admin, prev, "?sort=rate&cut=zz%3Cscript%3E"))
        val invalidNext = invalid.selectFirst("#pagenav a[rel=next]").attr("href")
        val returned = doc(route(app, request(GET, fixture.cut.admin, next, Nil)).get)
        (url must contain("/page/2?")) and (divider(page2).map(_._2) === Some(3)) and
          (divider(page2).map(_._1) === Some("Cut: top 18 · score ≥ 4.0")) and (divider(page1) must beNone) and
          (next must contain("cut=18")) and (previous must contain("cut=18")) and
          (jump must contain("cut=18")) and (invalidNext must not(contain("cut="))) and
          (divider(returned) === divider(page2))
      }
    }

    "leave the view's authorization as it is" in {
      readApp { implicit app =>
        val prev = fixture.prev
        forall(Seq(fixture.cut.admin, fixture.cut.organizer, fixture.cut.juror1, fixture.cut.otherAdmin)) {
          email =>
            (email -> status(byRate(app, email, prev, "?sort=rate&cut=4"))) ===
              (email -> status(byRate(app, email, prev, "?sort=rate")))
        } and (doc(byRate(app, fixture.cut.juror1, prev, "?sort=rate&cut=4")).select(
          ".wlx-cut-divider, .wlx-tile").size === 0)
      }
    }
  }
}
