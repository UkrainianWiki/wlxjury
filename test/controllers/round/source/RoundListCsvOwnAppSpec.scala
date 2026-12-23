package controllers
package round.source

import db.scalikejdbc.Round
import org.intracer.wmua.Image
import org.jsoup.Jsoup
import play.api.i18n.{Lang, MessagesApi}
import play.api.inject.bind
import security.ProductionFilters
import services.imports.{CommonsSource, FakeCommonsSource, FakeFile}
import testkit.{AppDbSpec, CsrfTestApp, SerialGroup, Unique}

import java.nio.charset.StandardCharsets

/** An uploaded CSV file through the release's filters, on a Play app of their own: the CSRF token in the multipart
  * body, and the limits of a body and of its file. The other examples of R6a are [[RoundListCsvSpec]]'s.
  */
class RoundListCsvOwnAppSpec extends AppDbSpec with RoundListCsvRequests with SerialGroup {
  override protected def serialReason: String =
    "builds and stops a Play app of its own"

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
  }
}
