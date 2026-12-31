package controllers
package round.source

import db.scalikejdbc.{RoundImageJdbc, TestDb, User}
import org.apache.pekko.util.ByteString
import play.api.Application
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import testkit.TestData.addContestFiles
import testkit.{AppDbSpecBase, TestData, Unique}
import ua.org.wikimedia.wlx.jury.Image

import java.net.URLEncoder

/** What [[RoundListCsvSpec]] and [[RoundListCsvOwnAppSpec]] share: an example's page ids and contest, and the round
  * form's requests, url-encoded and multipart, through the shared app or the release's filters.
  */
trait RoundListCsvRequests { this: AppDbSpecBase =>

  protected val Boundary = "----wlxjuryTestBoundary7MA4YWxk"

  /** An example's page ids: `pg(n)` the n-th (up to 103) of a block no other example has ([[Unique.pageIds]]), so its
    * files' keys are its own (testing practices §1.9a).
    */
  protected final class Pages {
    private val first = Unique.pageIds(104).head
    def apply(n: Long): Long = first + n
  }

  /** A contest with `images` in its category, and its admin. */
  protected def contestWithFiles(images: Seq[Image]) = {
    val contest = TestData.insertContest("WLE", 2026, "Nepal")
    TestDb.setSource(contest.getId, Some("Category:Contest"))
    if (images.nonEmpty) {
      addContestFiles(contest.getId, images)
    }
    (contest, TestData.createAccount(User("Admin", Unique.email("admin"), None, Set("admin"), contestId = contest.id)))
  }

  protected def inRound(roundId: Long): Set[Long] = RoundImageJdbc.byRound(roundId).map(_.pageId).toSet

  protected def listFields(contestId: Long, list: String): Seq[(String, String)] =
    Seq("number" -> "0", "name" -> "Final", "contest" -> contestId.toString, "roles" -> "jury", "rates" -> "1",
      "minMpx" -> "No", "minSize" -> "No", "mediaType" -> "all", "sourceMode" -> "list",
      "sourceControlsShown" -> "true", "sourceFileList" -> list)

  protected def getAs(app: Application, user: Option[User], path: String, current: Long = 0L) = {
    val request = FakeRequest(GET, path)
    route(app,
      user.fold(request)(u =>
        request.withSession(((Secured.UserName -> u.email) +:
          (if (current > 0) Seq(Secured.CurrentContestId -> current.toString) else Nil)): _*)))
      .get
  }

  protected def postAs(app: Application, user: User, fields: Seq[(String, String)]) =
    route(app,
      FakeRequest(POST, "/admin/rounds/save").withFormUrlEncodedBody(fields: _*)
        .withSession(Secured.UserName -> user.email).withCSRFToken)
      .get

  /** A multipart body as a browser sends the round form: its fields, then the CSV file (if any). */
  protected def multipart(fields: Seq[(String, String)], file: Option[Array[Byte]]): ByteString = {
    val parts = fields.map { case (k, v) =>
      ByteString(s"--$Boundary\r\nContent-Disposition: form-data; name=\"$k\"\r\n\r\n") ++ ByteString(v,
        "UTF-8") ++ ByteString("\r\n")
    } ++ file.map(bytes =>
      ByteString(s"--$Boundary\r\nContent-Disposition: form-data; name=\"${RoundController.SourceFileField}\"; " +
        "filename=\"list.csv\"\r\nContent-Type: text/csv\r\n\r\n") ++ ByteString(bytes) ++ ByteString("\r\n"))
    parts.foldLeft(ByteString.empty)(_ ++ _) ++ ByteString(s"--$Boundary--\r\n")
  }

  protected def postMultipart(app: Application, user: User, fields: Seq[(String, String)], file: Option[Array[Byte]],
      headers: (String, String)*) =
    route(app,
      FakeRequest(POST, "/admin/rounds/save")
        .withHeaders((CONTENT_TYPE -> s"multipart/form-data; boundary=$Boundary") +: headers: _*)
        .withSession(Secured.UserName -> user.email).withCSRFToken,
      multipart(fields, file)).get

  /** A browser's url-encoded form post through the release's filters, with the session's CSRF token. */
  protected def browserUrlEncoded(app: Application, user: User, token: String, fields: Seq[(String, String)]) = {
    def enc(text: String) = URLEncoder.encode(text, "UTF-8")
    route(app,
      FakeRequest(POST, "/admin/rounds/save")
        .withHeaders(CONTENT_TYPE -> "application/x-www-form-urlencoded", HOST -> "localhost")
        .withSession(Secured.UserName -> user.email, "csrfToken" -> token),
      ByteString(fields.map { case (k, v) => s"${enc(k)}=${enc(v)}" }.mkString("&"))).get
  }

  /** [[postMultipart]] through the release's filters, the session's CSRF token `token` (the body carries it or not). */
  protected def browserMultipart(app: Application, user: User, token: String, fields: Seq[(String, String)],
      file: Option[Array[Byte]]) =
    route(app,
      FakeRequest(POST, "/admin/rounds/save")
        .withHeaders(CONTENT_TYPE -> s"multipart/form-data; boundary=$Boundary", HOST -> "localhost")
        .withSession(Secured.UserName -> user.email, "csrfToken" -> token),
      multipart(fields, file)).get
}
