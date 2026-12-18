package controllers
package contest.imports

import db.scalikejdbc._
import org.intracer.wmua.ContestJury
import org.jsoup.Jsoup
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import testkit.AppDbSpec
import testkit.CsrfTestApp.{token, withCsrfApp}
import testkit.TestData

import java.time.LocalDate
import scala.concurrent.Future

/** A contest's eligible upload period and timezone (V121, round editing parity R3a), set on its files page
  * by those who set its files source (its admins and root): both days or neither, the first not after the
  * last, an IANA timezone; a refusal saves nothing and shows the values with the error at its field;
  * refused, unchanged, to another contest's admin, an organizer, a juror, an inactive membership and the
  * signed out, and without the CSRF token. A contest without one has none and Europe/Kyiv.
  */
class UploadPeriodSpec extends AppDbSpec {

  private case class Fixture(contest: ContestJury, admin: User, organizer: User, juror: User, adminB: User,
      inactive: User)

  private def fixture(): Fixture = {
    val contest = contestDao.create(None, "Wiki Loves Earth", 2026, "Ukraine")
    val other = contestDao.create(None, "Wiki Loves Earth", 2026, "Nepal")
    def user(name: String, role: String, c: ContestJury) =
      TestData.createAccount(User(name, s"${name.toLowerCase}@example.com", None, Set(role), contestId = c.id))
    val inactive = user("Inactive", "admin", other)
    UserContestJdbc.createMembership(inactive.getId, contest.getId, User.NO_ROLE)
    Fixture(contest, user("Admin", "admin", contest), user("Org", "organizer", contest), user("Juror", "jury", contest),
      user("AdminB", "admin", other), inactive)
  }

  private def save(app: Application, viewer: Option[User], contestId: Long, fields: (String, String)*): Future[Result] = {
    val request = FakeRequest(POST, s"/contest/$contestId/upload-period").withFormUrlEncodedBody(fields: _*)
    route(app,
      viewer.fold(request)(v =>
        request.withSession(Secured.UserName -> v.email,
          Secured.CurrentContestId -> contestId.toString)).withCSRFToken)
      .get
  }

  private def period(first: String, last: String, zone: String = "Europe/Kyiv") =
    Seq("uploadFirstDay" -> first, "uploadLastDay" -> last, "timezone" -> zone)

  private def stored(c: ContestJury) = {
    val s = ContestJuryJdbc.findById(c.getId).get
    (s.uploadFirstDay, s.uploadLastDay, s.timezone)
  }

  "a contest's upload period" should {

    "be none with the default timezone until set, then saved by its admin, and cleared [A-33]" in {
      testDbApp { app =>
        val f = fixture()
        val before = stored(f.contest)
        val saved = save(app, Some(f.admin), f.contest.getId, period("2026-05-01", "2026-05-31", "America/New_York"): _*)
        val savedStatus = status(saved)
        val after = stored(f.contest)
        val page = route(app,
          FakeRequest(GET, s"/contest/${f.contest.getId}/images")
            .withSession(Secured.UserName -> f.admin.email))
          .get
        val doc = Jsoup.parse(contentAsString(page))
        val clearing = save(app, Some(f.admin), f.contest.getId, period("", "", "Europe/Kyiv"): _*)
        val cleared = status(clearing)
        (before === ((None, None, "Europe/Kyiv"))) and (savedStatus === SEE_OTHER) and
          // the note says which: a period saved, or none (only the timezone) (2026-12-02)
          (flash(saved).get(ImageController.UploadPeriodFlash) must beSome("saved")) and
          (flash(clearing).get(ImageController.UploadPeriodFlash) must beSome("saved.none")) and
          (redirectLocation(saved) must beSome(endWith("#upload-period"))) and
          (after === ((Some(LocalDate.of(2026, 5, 1)), Some(LocalDate.of(2026, 5, 31)), "America/New_York"))) and
          (doc.select("#uploadFirstDay").attr("value") === "2026-05-01") and
          // the timezone a select of the known ids, the stored one chosen, each with its offset and short
          // names; no "Choose a timezone"; narrow, made searchable by select-search.js with the page's texts
          (doc.select("select#timezone option[selected]").attr("value") === "America/New_York") and
          (doc.select("select#timezone option[selected]").text must beMatching(
            """America/New_York \(UTC-0[45]:00, EST/EDT\)""")) and
          (doc.select("select#timezone option[value='Europe/Kyiv']").text must startWith("Europe/Kyiv (UTC+0")) and
          (doc.select("select#timezone option").size === org.intracer.wmua.UploadWindow.ZoneIds.size) and
          (doc.select("select#timezone").hasAttr("required") must beTrue) and
          (doc.select("select#timezone").hasClass("wlx-field-narrow") must beTrue) and
          (doc.select("select#timezone").attr("data-select-search") === """{"noResults":"No matches"}""") and
          (doc.select("script[src*='javascripts/select-search.js']").size === 1) and
          (doc.select("a.help-link[data-help-topic=contest-upload-period]").size === 1) and
          (cleared === SEE_OTHER) and (stored(f.contest) === ((None, None, "Europe/Kyiv")))
      }
    }

    "refuse one day without the other, a reversed or invalid day and an unknown timezone, saving nothing [A-33]" in {
      testDbApp { app =>
        val f = fixture()
        def refused(fields: Seq[(String, String)], field: String) = {
          val result = save(app, Some(f.admin), f.contest.getId, fields: _*)
          (status(result) === BAD_REQUEST) and
            (Jsoup.parse(contentAsString(result)).select(s"#${field}_error_0").text must not(beEmpty))
        }
        refused(period("2026-05-01", ""), "uploadLastDay") and
          refused(period("", "2026-05-31"), "uploadFirstDay") and
          refused(period("2026-05-31", "2026-05-01"), "uploadLastDay") and
          refused(period("20026-05-01", "2026-05-31"), "uploadFirstDay") and
          refused(period("2026-05-01", "2026-05-31", "+02:00"), "timezone") and
          refused(period("2026-05-01", "2026-05-31", "Kyiv"), "timezone") and
          refused(period("2026-05-01", "2026-05-31", "Europe/Kyiv1111"), "timezone") and
          refused(period("2026-05-01", "2026-05-31", ""), "timezone") and
          // an old page's free text, refused: shown with "Choose a timezone" first and chosen, the error at it
          {
            val doc = Jsoup.parse(contentAsString(save(app, Some(f.admin), f.contest.getId,
              period("2026-05-01", "2026-05-31", "Kyiv"): _*)))
            val first = doc.select("select#timezone option").first()
            (first.attr("value") === "") and (first.text === "Choose a timezone") and
              (doc.select("select#timezone option[selected]").size === 0) and
              (doc.select("select#timezone").attr("aria-describedby") must contain("timezone_error_0")) and
              (doc.select("#timezone_error_0").text === "Choose a timezone from the list.")
          } and
          (stored(f.contest) === ((None, None, "Europe/Kyiv")))
      }
    }

    "be refused, unchanged, to another contest's admin, an organizer, a juror, an inactive membership and the signed out [A-33]" in {
      testDbApp { app =>
        val f = fixture()
        val body = period("2026-05-01", "2026-05-31")
        val refused =
          Seq(f.adminB, f.organizer, f.juror, f.inactive).map(u => status(save(app, Some(u), f.contest.getId, body: _*)))
        val signedOut = save(app, None, f.contest.getId, body: _*)
        (refused === Seq(FORBIDDEN, FORBIDDEN, FORBIDDEN, FORBIDDEN)) and (status(signedOut) === SEE_OTHER) and
          (redirectLocation(signedOut) must beSome(startWith("/auth"))) and
          (stored(f.contest) === ((None, None, "Europe/Kyiv")))
      }
    }

    "need the CSRF token [A-33]" in {
      withCsrfApp { app =>
        val f = fixture()
        val csrf = token(app)
        def send(extra: (String, String)*) = route(app,
          FakeRequest(POST, s"/contest/${f.contest.getId}/upload-period")
            .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", ACCEPT -> "text/html")
            .withSession(Secured.UserName -> f.admin.email, Secured.CurrentContestId -> f.contest.getId.toString,
              "csrfToken" -> csrf)
            .withFormUrlEncodedBody((period("2026-05-01", "2026-05-31") ++ extra): _*))
          .get
        val missing = status(send())
        val forged = status(send("csrfToken" -> "forged"))
        val unchanged = stored(f.contest)
        (missing === FORBIDDEN) and (forged === FORBIDDEN) and (unchanged === ((None, None, "Europe/Kyiv"))) and
          (status(send("csrfToken" -> csrf)) === SEE_OTHER) and
          (stored(f.contest)._1 must beSome(LocalDate.of(2026, 5, 1)))
      }
    }
  }
}
