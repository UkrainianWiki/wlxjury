package controllers
package round.source

import db.scalikejdbc._
import org.apache.pekko.util.ByteString
import org.intracer.wmua.Image
import play.api.Application
import play.api.i18n.{Lang, Messages, MessagesApi}
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import play.api.test.Helpers._
import scalikejdbc._
import services.TestRoundServices
import services.distribution.SourcePreview
import services.imports.{FakeCommonsSource, FakeFile}
import testkit.AuthzCast
import testkit.SignIn._
import testkit.TestData
import testkit.TestData.{addToContestCategory, createFiles, member}

import scala.concurrent.Future

/** The contests, the requests and the forms of [[RoundSourcePreviewSpec]] and [[RoundSourcePreviewReadSpec]]. */
private[source] object RoundSourcePreviews extends TestDb {

  // the fixture's reads, as the specs' bases' session (testkit.DbSpec)
  private implicit val s: DBSession = AutoSession

  val contestId = 10L

  val cast = AuthzCast(contestId, other = 20, inactive = AuthzCast.Inactive.NoRole())

  /** Contest 10: files 1-2 small, 3-6 large; a distributed round and a round in review; its juror,
    * organizer, admin and a member with no role; contest 20's admin and round; contest 30, retired, with its
    * admin (a membership that opens nothing, [[UserContest.opens]]) and a distributed round; root.
    */
  def setUp(): (Round, Round, Round) = {
    val contests = createContests(contestId, 20, 30)
    val imgs =
      createFiles(1L to 2L, 1000, 800)(i => s"14-101-$i") ++ createFiles(3L to 6L, 3000, 2000)(i => s"14-101-$i")
    addToContestCategory(contestId, imgs)
    val juror = cast.create().juror
    val service = TestRoundServices.roundService()
    val open = service.createNewRound(Round(None, 0, Some("Open"), contestId, active = true), Seq(juror.getId))
    val review = service.submit(Round(None, 0, Some("Review"), contestId, active = true), Seq(juror.getId), None,
      review = true).round
    val other = TestData.insertRound(Round(None, 1, Some("O"), contests(1).getId, active = false))
    val retiredJuror = member("retired-juror@example.com", "jury", contestId = 30)
    member("retired-admin@example.com", "admin", contestId = 30)
    service.createNewRound(Round(None, 0, Some("Retired"), 30L, active = true), Seq(retiredJuror.getId))
    DB.autoCommit(implicit s => sql"UPDATE contest_jury SET retired_at = NOW(3) WHERE id = 30".update())
    (open, review, other)
  }

  /** Contest 30's distributed round (its contest retired). */
  def retiredRound: Round = Round.findByContest(30L).head

  def cutList(app: Application, email: String, contest: Long, r: Long, flag: Boolean): Future[Result] =
    post(app, Some(email), "/admin/rounds/cut-list",
      Seq("contest" -> contest.toString, "id" -> r.toString) ++ (if (flag) Seq("sourcePreview" -> "true") else Nil): _*)

  def request(method: String, email: Option[String], path: String, body: Seq[(String, String)]) = {
    // the retired contest's members sign in to theirs
    val retired = Option.when(email.exists(_.startsWith("retired-")))(30L)
    FakeRequest(method, path).withFormUrlEncodedBody(body: _*).signedInTo(cast, email, retired).withCSRFToken
  }

  def get(app: Application, email: Option[String], path: String): Future[Result] =
    route(app, request(GET, email, path, Nil)).get

  def post(app: Application, email: Option[String], path: String, body: (String, String)*): Future[Result] =
    route(app, request(POST, email, path, body)).get

  /** File rules: its Which files of a round given out is the source edit page's form since task B5 of
    * docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md (the old address retired).
    */
  def edit(r: Long) = s"/admin/rounds/$r/rules"
  def submit(r: Long) = s"/admin/rounds/$r/source/preview"

  /** Whether File rules offers `email` the round's Which files form (task B5: the source edit page's form, posting to the
    * preview): the page opens, with the preview's submit.
    */
  def offered(app: Application, email: String, r: Long): Boolean = {
    val result = get(app, Some(email), edit(r))
    status(result) == OK && contentAsString(result).contains("round-source-preview-submit")
  }
  def page(r: Long, job: Long, show: String = "unvoted") = s"/admin/rounds/$r/source/preview/$job?show=$show"

  /** The form's filters as a browser posts them: all contest files, at least 1 Mpx. */
  val narrowed = Seq("sourceMode" -> "all", "sourceControlsShown" -> "true", "minMpx" -> "1", "minSize" -> "No",
    "mediaType" -> MediaType.All, "sourcePreview" -> "true")

  /** Commons for a list's lookup: the contest's files and file 100, which is not stored. */
  def commons = new FakeCommonsSource(((1L to 6L) :+ 100L).map(i =>
    FakeFile(Image(i, s"File:Image$i.jpg", None, None, 3000, 2000, Some(s"14-101-$i")))))

  /** The form's filters with a file list as the source. */
  def listed(list: String): Seq[(String, String)] =
    narrowed.filterNot(_._1 == "sourceMode") ++ Seq("sourceMode" -> "list", "sourceFileList" -> list)

  def previews(r: Long): Seq[(Long, String)] = DB.readOnly(implicit s =>
    sql"SELECT id, status FROM job WHERE kind = ${SourcePreview.Kind} AND subject_id = $r ORDER BY id"
      .map(rs => rs.long(1) -> rs.string(2)).list())

  def jobCount: Long = DB.readOnly(implicit s => sql"SELECT COUNT(*) FROM job".map(_.long(1)).single().get)

  val Boundary = "----wlxSourceEditBoundary"

  /** A multipart body as a browser sends the source edit page: its fields, then the CSV file (if any). */
  def multipart(fields: Seq[(String, String)], file: Option[Array[Byte]]): ByteString = {
    import org.apache.pekko.util.ByteString
    val parts = fields.map { case (k, v) =>
      ByteString(s"--$Boundary\r\nContent-Disposition: form-data; name=\"$k\"\r\n\r\n") ++ ByteString(v,
        "UTF-8") ++ ByteString("\r\n")
    } ++ file.map(bytes =>
      ByteString(s"--$Boundary\r\nContent-Disposition: form-data; name=\"${RoundController.SourceFileField}\"; " +
        "filename=\"list.csv\"\r\nContent-Type: text/csv\r\n\r\n") ++ ByteString(bytes) ++ ByteString("\r\n"))
    parts.foldLeft(ByteString.empty)(_ ++ _) ++ ByteString(s"--$Boundary--\r\n")
  }

  /** The source edit page's POST as multipart, with its CSV file (if any), as `email` (None: signed out). */
  def postMultipart(app: Application, email: Option[String], path: String, fields: Seq[(String, String)],
      file: Option[Array[Byte]]): Future[Result] = {
    val r = FakeRequest(POST, path).withHeaders(CONTENT_TYPE -> s"multipart/form-data; boundary=$Boundary")
    route(app,
      email.fold(r)(e => r.withSession(Secured.UserName -> e, Secured.CurrentContestId -> contestId.toString))
        .withCSRFToken,
      multipart(fields, file)).get
  }

  /** The page's "Also add these files to the contest's files" (V123) as a File list posts it: the page had the box. */
  def toContest(on: Boolean, confirmed: Boolean = false): Seq[(String, String)] =
    Seq(RoundSourcePreviewController.ToContestShownField -> "true") ++
      (if (on) Seq("listToContest" -> "true") else Nil) ++ (if (confirmed) Seq("listToContestConfirmed" -> "true")
                                                            else Nil)

  /** The Which files form with every file of the contest, and the upload-date choice `rule` with its days. */
  def dated(rule: String, first: String = "", last: String = ""): Seq[(String, String)] =
    Seq("sourceMode" -> "all", "sourceControlsShown" -> "true", "minMpx" -> "No", "minSize" -> "No",
      "mediaType" -> MediaType.All, "sourcePreview" -> "true", "uploadRuleShown" -> "true", "uploadRule" -> rule,
      "uploadFirstDay" -> first, "uploadLastDay" -> last)

  /** [[dated]] with May 2026. */
  val may: Seq[(String, String)] = dated("custom", "2026-05-01", "2026-05-31")
  def messages(app: Application): Messages =
    app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))

  /** [[RoundSourcePreviewReadSpec]]'s fixture: [[setUp]]'s, and an admin of contest 10 who is also an admin of the
    * retired contest 30 (`dual-admin`).
    */
  def buildRead(): (Round, Round, Round) = {
    val rounds = setUp()
    val dual = member("dual-admin@example.com", "admin", contestId)
    TestData.addMembership(dual.getId, 30L, "admin")
    rounds
  }
}
