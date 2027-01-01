package controllers
package round.source

import db.scalikejdbc.Round
import org.jsoup.Jsoup
import play.api.i18n.{Lang, MessagesApi}
import play.api.inject.bind
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import security.ProductionFilters
import services.imports.{CommonsSource, FakeCommonsSource, FakeFile}
import testkit.{AppDbSpec, CsrfTestApp, SerialGroup, Unique}
import ua.org.wikimedia.wlx.jury.Image

import java.nio.charset.StandardCharsets

/** An uploaded CSV file on a Play app of its own: through the release's filters (the CSRF token in the multipart
  * body, the limits of a body and of its file), and the examples that take or count the permits of the app's
  * [[FormFileParser]] (a singleton's semaphore: on the shared app, another spec's large upload would hold one, and a
  * permit this one took would be the other specs'). The other examples of R6a are [[RoundListCsvSpec]]'s.
  */
class RoundListCsvOwnAppSpec extends AppDbSpec with RoundListCsvRequests with SerialGroup {
  override protected def serialReason: String =
    "builds and stops a Play app of its own, and takes and counts its form parser's permits"

  "an uploaded CSV file" should {

    "go through the release's filters: the CSRF token in the multipart body, refused without it, 413 over 10 MB [S7]" in {
      val t = Unique.tag() // its files' titles, its own
      val pg = new Pages
      val commons = new FakeCommonsSource(Seq(FakeFile(Image(pg(101), s"File:One${t}.jpg", None, None, 1000, 800))))
      ProductionFilters.withAppWith(Map.empty, bind[CommonsSource].toInstance(commons)) { app =>
        val (contest, admin) = contestWithFiles(Nil)
        val token = CsrfTestApp.token(app)
        val csv = Some(s"filename\nOne${t}.jpg\n".getBytes(StandardCharsets.UTF_8))
        val refused = status(browserMultipart(app, admin, token, listFields(contest.getId, ""), csv))
        val none = Round.findByContest(contest.getId)
        val tooLarge = browserMultipart(app, admin, token, ("csrfToken" -> token) +: listFields(contest.getId, ""),
          Some(Array.fill[Byte](FormFileParser.MaxFileBytes.toInt + 10)('a'.toByte)))
        // a typed list over the form's 2 MB: the page says to upload it as a CSV file
        val pasted = browserUrlEncoded(app, admin, token,
          ("csrfToken" -> token) +:
            listFields(contest.getId, "File:x.jpg\n" * 200000))
        val messages = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))
        val saved =
          status(browserMultipart(app, admin, token, ("csrfToken" -> token) +: listFields(contest.getId, ""), csv))
        val round = Round.findByContest(contest.getId).headOption
        // a large body whose file is over its limit, once refused: its permit given back
        val tooLargeStatus = status(tooLarge)
        val permits = app.injector.instanceOf[FormFileParser].inFlight.availablePermits()
        (refused === FORBIDDEN) and (none must beEmpty) and (tooLargeStatus === REQUEST_ENTITY_TOO_LARGE) and
          (permits === FormFileParser.MaxInFlight) and
          (status(pasted) === REQUEST_ENTITY_TOO_LARGE) and
          (Jsoup.parse(contentAsString(pasted)).text must contain(messages("round.form.too.large"))) and
          (Jsoup.parse(contentAsString(tooLarge)).text must contain(messages("round.form.file.too.large"))) and
          (saved === SEE_OTHER) and (round.map(r => inRound(r.getId)) === Some(Set(pg(101))))
      }
    }

    "refuse a signed-out multipart body before reading it, and more files at once than MaxInFlight with a 503 (#258)" in {
      val t = Unique.tag() // its files' titles, its own
      val pg = new Pages
      val commons = new FakeCommonsSource(Seq(FakeFile(Image(pg(101), s"File:One${t}.jpg", None, None, 1000, 800))))
      testDbAppWith(bind[CommonsSource].toInstance(commons)) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        val messages = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))
        // over the file limit: read, it would be a 413; signed out, it is refused before
        val signedOut = route(app,
          FakeRequest(POST, "/admin/rounds/save")
            .withHeaders(CONTENT_TYPE -> s"multipart/form-data; boundary=$Boundary").withCSRFToken,
          multipart(listFields(contest.getId, ""),
            Some(Array.fill[Byte](FormFileParser.MaxFileBytes.toInt + 10)('a'.toByte))))
          .get
        val parser = app.injector.instanceOf[FormFileParser]
        val csv = Some(s"filename\nOne${t}.jpg\n".getBytes(StandardCharsets.UTF_8))
        val form = s"/admin/rounds/new?contestId=${contest.getId}"
        parser.inFlight.acquire(FormFileParser.MaxInFlight)
        // a large body (over the form's 2 MB by its Content-Length) waits for a permit: the 503, with a link back to
        // the form it came from (a same-host round form only); a small one (within the 2 MB) takes none (review F43)
        val large = CONTENT_LENGTH -> (RoundSourceController.MaxFormBytes + 1).toString
        val busy =
          postMultipart(app, admin, listFields(contest.getId, ""), csv, REFERER -> s"http://localhost$form", large)
        val busyStatus = status(busy)
        val busyPage = Jsoup.parse(contentAsString(busy))
        val elsewhere = Jsoup.parse(contentAsString(postMultipart(app, admin, listFields(contest.getId, ""), csv,
          REFERER -> s"http://elsewhere.example$form", large)))
        val body = multipart(listFields(contest.getId, ""), csv)
        val small = status(postMultipart(app, admin, listFields(contest.getId, ""), csv,
          CONTENT_LENGTH -> body.length.toString))
        parser.inFlight.release(FormFileParser.MaxInFlight)
        val saved = status(postMultipart(app, admin, listFields(contest.getId, ""), csv))
        (status(signedOut) === SEE_OTHER) and (redirectLocation(signedOut) must beSome(startWith("/auth"))) and
          (busyStatus === SERVICE_UNAVAILABLE) and (busyPage.text must contain(messages("round.form.busy"))) and
          (busyPage.select(s"a[href='$form']").text === messages("error.back.form")) and
          (elsewhere.text must not(contain(messages("error.back.form")))) and
          (small === SEE_OTHER) and (saved === SEE_OTHER) and
          (parser.inFlight.availablePermits() === FormFileParser.MaxInFlight)
      }
    }

    "say a body over about 12 MB is a file too large, not a typed list (review of #269)" in {
      testDbAppWith(bind[CommonsSource].toInstance(new FakeCommonsSource(Nil))) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        val messages = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))
        val parser = app.injector.instanceOf[FormFileParser]
        val huge = postMultipart(app, admin, listFields(contest.getId, ""),
          Some(Array.fill[Byte](13 * 1024 * 1024)('a'.toByte)))
        // a large body, refused past its cap: its permit given back
        (status(huge) === REQUEST_ENTITY_TOO_LARGE) and
          (Jsoup.parse(contentAsString(huge)).text must contain(messages("round.form.file.too.large"))) and
          (Round.findByContest(contest.getId) must beEmpty) and
          (parser.inFlight.availablePermits() === FormFileParser.MaxInFlight)
      }
    }
  }
}
