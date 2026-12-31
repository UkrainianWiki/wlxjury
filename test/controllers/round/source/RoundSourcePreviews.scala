package controllers
package round.source

import db.scalikejdbc._
import org.apache.pekko.util.ByteString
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
import testkit.AppRequests
import testkit.AppRequests.route
import testkit.SignIn._
import testkit.TestData
import testkit.TestData.{addToContestCategory, member}
import testkit.{AuthzCast, Unique}
import ua.org.wikimedia.wlx.jury.ContestJury
import ua.org.wikimedia.wlx.jury.Image

import scala.concurrent.Future

/** The contests, the requests and the forms of [[RoundSourcePreviewSpec]] and [[RoundSourcePreviewReadSpec]]. */
private[source] object RoundSourcePreviews extends TestDb {

  // the fixture's reads, as the specs' bases' session (testkit.DbSpec)
  private implicit val s: DBSession = AutoSession

  /** A setUp's files, their page ids allocated before the app starts ([[Unique.pageIds]]: the fake Commons of an
    * example lists them): the n-th, from 1, `File:Image<page id>.jpg`; 1-6 stored, 1-2 small, 3-6 large; the 7th
    * ([[missing]]) on Commons only, not stored.
    */
  final case class Files(ids: Seq[Long]) {
    def id(n: Int): Long = ids(n - 1)
    def title(n: Int): String = s"File:Image${id(n)}.jpg"
    def stored: Seq[Long] = ids.take(6)

    /** The file Commons has and the contest doesn't. */
    def missing: Long = id(7)

    /** The n-th file as Commons has it. */
    def image(n: Int): Image = Image(id(n), title(n), None, None, 3000, 2000, Some(s"14-101-$n"))

    /** Commons for a list's lookup: the contest's files and the missing one. */
    def commons: FakeCommonsSource = new FakeCommonsSource((1 to 7).map(n => FakeFile(image(n))))
  }

  /** The page ids of a setUp's files ([[Files]]). */
  def previewFiles(): Files = Files(Unique.pageIds(7))

  /** What [[setUp]] built: its cast, the contest, the other contest, the retired one, the files and the rounds. */
  final case class Previews(cast: AuthzCast, contest: ContestJury, otherContest: ContestJury, retired: ContestJury,
      files: Files, open: Round, review: Round, other: Round) {
    def contestId: Long = contest.getId
    def email(name: String): String = cast.email(name)
    def rounds: (Round, Round, Round) = (open, review, other)

    /** The retired contest's distributed round. */
    def retiredRound: Round = Round.findByContest(retired.getId).head
  }

  /** The contest: files 1-2 small, 3-6 large; a distributed round and a round in review; its juror,
    * organizer, admin and a member with no role; another contest's admin and round; a retired contest with its
    * admin (a membership that opens nothing, [[UserContest.opens]]) and a distributed round; root. Each contest takes
    * the id the database assigns, the cast's emails a tag of the example's own (testing practices §1.9a).
    */
  def setUp(files: Files = previewFiles()): Previews = {
    val Seq(contest, otherContest, retired) = newContests(3)
    val contestId = contest.getId
    val cast = AuthzCast(contestId, other = otherContest.getId, inactive = AuthzCast.Inactive.NoRole(),
      tag = Unique.tag())
    val imgs = (1 to 6).map { n =>
      val (w, h) = if (n <= 2) (1000, 800) else (3000, 2000)
      Image(files.id(n), files.title(n), None, None, w, h, Some(s"14-101-$n"))
    }
    ImageJdbc.batchInsert(imgs)
    addToContestCategory(contestId, imgs)
    val juror = cast.create().juror
    val service = TestRoundServices.roundService()
    val open = service.createNewRound(Round(None, 0, Some("Open"), contestId, active = true), Seq(juror.getId))
    val review = service.submit(Round(None, 0, Some("Review"), contestId, active = true), Seq(juror.getId), None,
      review = true).round
    val other = TestData.insertRound(Round(None, 1, Some("O"), otherContest.getId, active = false))
    val retiredJuror = member(cast.email("retired-juror"), "jury", contestId = retired.getId)
    member(cast.email("retired-admin"), "admin", contestId = retired.getId)
    service.createNewRound(Round(None, 0, Some("Retired"), retired.getId, active = true), Seq(retiredJuror.getId))
    sql"UPDATE contest_jury SET retired_at = NOW(3) WHERE id = ${retired.getId}".update()
    Previews(cast, contest, otherContest, retired, files, open, review, other)
  }

  def cutList(app: Application, email: String, contest: Long, r: Long, flag: Boolean)(
      implicit
      f: Previews,
      requests: AppRequests): Future[Result] =
    post(app, Some(email), "/admin/rounds/cut-list",
      Seq("contest" -> contest.toString, "id" -> r.toString) ++ (if (flag) Seq("sourcePreview" -> "true") else Nil): _*)

  def request(method: String, email: Option[String], path: String, body: Seq[(String, String)])(implicit
      f: Previews) = {
    // the retired contest's members sign in to theirs
    val retired = Option.when(email.exists(_.startsWith("retired-")))(f.retired.getId)
    FakeRequest(method, path).withFormUrlEncodedBody(body: _*).signedInTo(f.cast, email, retired).withCSRFToken
  }

  def get(app: Application, email: Option[String], path: String)(implicit f: Previews,
      requests: AppRequests): Future[Result] =
    route(app, request(GET, email, path, Nil)).get

  def post(app: Application, email: Option[String], path: String, body: (String, String)*)(
      implicit
      f: Previews,
      requests: AppRequests): Future[Result] =
    route(app, request(POST, email, path, body)).get

  /** File rules: its Which files of a round given out is the source edit page's form since task B5 of
    * docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md (the old address retired).
    */
  def edit(r: Long) = s"/admin/rounds/$r/rules"
  def submit(r: Long) = s"/admin/rounds/$r/source/preview"

  /** Whether File rules offers `email` the round's Which files form (task B5: the source edit page's form, posting to the
    * preview): the page opens, with the preview's submit.
    */
  def offered(app: Application, email: String, r: Long)(implicit f: Previews, requests: AppRequests): Boolean = {
    val result = get(app, Some(email), edit(r))
    status(result) == OK && contentAsString(result).contains("round-source-preview-submit")
  }
  def page(r: Long, job: Long, show: String = "unvoted") = s"/admin/rounds/$r/source/preview/$job?show=$show"

  /** The form's filters as a browser posts them: all contest files, at least 1 Mpx. */
  val narrowed = Seq("sourceMode" -> "all", "sourceControlsShown" -> "true", "minMpx" -> "1", "minSize" -> "No",
    "mediaType" -> MediaType.All, "sourcePreview" -> "true")

  /** The form's filters with a file list as the source. */
  def listed(list: String): Seq[(String, String)] =
    narrowed.filterNot(_._1 == "sourceMode") ++ Seq("sourceMode" -> "list", "sourceFileList" -> list)

  def previews(r: Long): Seq[(Long, String)] = DB.readOnly(implicit s =>
    sql"SELECT id, status FROM job WHERE kind = ${SourcePreview.Kind} AND subject_id = $r ORDER BY id"
      .map(rs => rs.long(1) -> rs.string(2)).list())

  /** The jobs of the fixture's contests: other examples' jobs stay (testing practices §2.1a). */
  def jobCount(implicit f: Previews): Long = DB.readOnly(implicit s =>
    sql"""SELECT COUNT(*) FROM job
          WHERE contest_id IN (${f.contestId}, ${f.otherContest.getId}, ${f.retired.getId})""".map(_.long(1)).single()
      .get)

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
      file: Option[Array[Byte]])(implicit f: Previews, requests: AppRequests): Future[Result] = {
    val r = FakeRequest(POST, path).withHeaders(CONTENT_TYPE -> s"multipart/form-data; boundary=$Boundary")
    route(app,
      email.fold(r)(e => r.withSession(Secured.UserName -> e, Secured.CurrentContestId -> f.contestId.toString))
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

  /** [[RoundSourcePreviewReadSpec]]'s fixture: [[setUp]]'s, and an admin of the contest who is also an admin of the
    * retired contest (`dual-admin`).
    */
  def buildRead(): Previews = {
    val f = setUp()
    val dual = member(f.email("dual-admin"), "admin", f.contestId)
    TestData.addMembership(dual.getId, f.retired.getId, "admin")
    f
  }
}
