package views

import controllers.{ContestFilesView, GalleryView, Neighbourhood, RoundList, VoteFilter}
import db.scalikejdbc.{ImageJdbc, Round, User}
import play.api.http.HeaderNames.HOST
import play.api.i18n.DefaultMessagesApi
import play.api.i18n.{Lang, Messages}
import play.api.mvc.request.RemoteConnection
import play.api.mvc.{AnyContentAsEmpty, Cookie, Flash, Request}
import play.api.test.CSRFTokenHelper._
import play.api.test.{FakeRequest, Helpers}
import ua.org.wikimedia.wlx.jury._

import java.io.File
import java.time.ZonedDateTime

/** The large views rendered without a database or a Play app, as served at
  * https://jury.example behind a TLS-terminating proxy: the request is secure and its Host
  * is not the default one, so a URL built from the request (`absoluteURL`) shows up as
  * `http://jury.example/...`. Used by [[large.LargeViewUrlsSpec]] and [[large.LargeViewFixturesSpec]].
  */
object LargeViewRenders {

  val Host = "jury.example"

  /** A juror, and the one whose votes another juror's view shows (id 2). */
  val juror: User = User("Juror", "juror@example.org", id = Some(1), roles = Set("jury"), contestId = Some(1))
  val otherJurorId = 2L

  val binaryRound: Round =
    Round(id = Some(1), number = 1, contestId = 1, active = true, rates = Round.binaryRound)
  val ratedRound: Round =
    Round(id = Some(1), number = 1, contestId = 1, active = true, rates = Round.ratesById(5))

  /** Rated 1..10 in half stars: five stars, a rate of 7 drawn as 3.5. */
  val halfStarRound: Round = ratedRound.copy(rates = Round.ratesById(10), halfStar = true)

  /** A round of two criteria ([[roundCriteria]]), their ids read as the galleries and the large view read them, so the
    * navbar reads nothing for it (`NavbarFacts.load` reads the criterion of a round of at most one): no database.
    */
  val criteriaRound: Round = ratedRound.copy(hasCriteria = true, criterionIds = Seq(1L, 2L))

  /** [[criteriaRound]]'s criteria: keys without a message, so shown by their fallback names. */
  val roundCriteria: Seq[Criterion] = Seq(
    Criterion(1, "criterion.test.quality", "Quality"),
    Criterion(2, "criterion.test.composition", "Composition"))

  /** [[criteriaRound]] in half stars, rated 1..10 per criterion. */
  val halfStarCriteriaRound: Round = criteriaRound.copy(rates = Round.ratesById(10), halfStar = true)

  /** 13 files, page ids 101..113: the middle index 6 has distinct Up / Down / Page Up /
    * Page Down / Home / End targets (102 and 111 for the pages, 101 and 113 for the ends).
    */
  val fileCount = 13
  val middle = 6
  def pageIdAt(i: Int): Long = 101L + i

  /** The files in the juror's view: `rated` maps an index to the juror's rate there; those at
    * `videos` are videos (webm, 1920 × 1080), the rest images, of unknown size unless `sizes`
    * has the index's (width, height).
    */
  def files(rated: Map[Int, Int] = Map.empty, videos: Set[Int] = Set.empty,
      sizes: Map[Int, (Int, Int)] = Map.empty): Seq[ImageWithRating] =
    (0 until fileCount).map { i =>
      val pageId = pageIdAt(i)
      ImageWithRating(
        if (videos(i))
          Image(
            pageId = pageId,
            title = s"File:Video $pageId.webm",
            url = Some(s"https://upload.wikimedia.org/wikipedia/commons/c/cd/Video_$pageId.webm"),
            width = 1920,
            height = 1080
          )
        else
          Image(
            pageId = pageId,
            title = s"File:Image $pageId.jpg",
            url = Some(s"https://upload.wikimedia.org/wikipedia/commons/a/ab/Image_$pageId.jpg"),
            width = sizes.get(i).fold(0)(_._1),
            height = sizes.get(i).fold(0)(_._2)
          ),
        // a juror's view has the juror's row for each file, rated or not
        votes = Seq(Vote(pageId, juror.getId, 1,
          rated.getOrElse(i, 0)))
      )
    }

  /** A secure request for `path` on [[Host]], with a CSRF token and `cookies`. */
  def request(path: String, cookies: Seq[Cookie] = Nil): Request[AnyContentAsEmpty.type] =
    FakeRequest("GET", path)
      .withHeaders(HOST -> Host)
      .withCookies(cookies: _*)
      .withConnection(RemoteConnection("203.0.113.7", secure = true, clientCertificateChain = None))
      .withCSRFToken
      .asInstanceOf[Request[AnyContentAsEmpty.type]]

  def messages(implicit request: Request[_]): Messages = {
    implicit val lang: Lang = Lang("en-US")
    Helpers.stubMessagesApi().preferred(request)
  }

  /** The English texts of conf/messages.en, formatted as the app formats them, without an app. */
  lazy val realMessages: Messages = {
    val source = Messages.UrlMessageSource(new File("conf/messages.en").toURI.toURL)
    val en = Messages.parse(source, "messages.en").fold(e => throw e, identity)
    new DefaultMessagesApi(Map("default" -> en)).preferred(Seq(Lang("en")))
  }

  /** The round's large view (LargeViewController.large) of index `index`, as `asUserId`'s; in `texts` (stub
    * messages, which show the keys, by default).
    */
  def large(
      round: Round,
      index: Int,
      asUserId: Long = juror.getId,
      user: User = juror,
      rated: Map[Int, Int] = Map.empty,
      module: String = "gallery",
      rate: Option[Int] = None,
      cookies: Seq[Cookie] = Nil,
      criteriaRates: Option[Map[Int, Int]] = None,
      videos: Set[Int] = Set.empty,
      sizes: Map[Int, (Int, Int)] = Map.empty,
      texts: Option[Messages] = None
  ): String = {
    val fs = files(rated, videos, sizes)
    implicit val req: Request[AnyContentAsEmpty.type] =
      request(s"/large/round/${round.getId}/user/$asUserId/pageid/${fs(index).pageId}", cookies)
    implicit val msgs: Messages = texts.getOrElse(messages)
    implicit val flash: Flash = Flash()
    val rates = criteriaRates.getOrElse(Map(1 -> 2, 2 -> 3))
    val criteria = if (round.hasCriteria) roundCriteria.map(c => c -> rates.getOrElse(c.id.toInt, 0).toDouble) else Nil
    val list = RoundList(round, asUserId, filter = rate.fold[VoteFilter](VoteFilter.All)(VoteFilter.ofRate),
      view = GalleryView.parse(module).get)
    views.html.large.large(
      user = user,
      list = list,
      hood = Neighbourhood(fs, index, index),
      monument = None,
      comments = Nil,
      votes = Nil,
      criteria = criteria
    ).body
  }

  val contest: ContestJury =
    ContestJury(id = Some(1), name = "Wiki Loves Monuments", year = 2026, country = "Ukraine", images = None,
      categoryId = Some(1))

  /** A contest files page's large view (GalleryController.contestFileLarge) of index `index`; in `texts` (stub
    * messages by default).
    */
  def contestFile(index: Int, cookies: Seq[Cookie] = Nil, videos: Set[Int] = Set.empty,
      deleted: Set[Int] = Set.empty, sizes: Map[Int, (Int, Int)] = Map.empty,
      onDisk: Map[Int, Seq[Int]] = Map.empty, texts: Option[Messages] = None): String = {
    val shown = files(videos = videos, sizes = sizes)
    // the widths on disk of the deleted files, by index (LocalImageCacheService.widthsOnDiskOfDeleted's, by page id)
    val view = ContestFilesView(contest, deletedOnly = false, round = None,
      onDisk = onDisk.map { case (i, widths) => shown(i).image.pageId -> widths })
    val stored = shown.zipWithIndex.map { case (f, i) =>
      ImageJdbc.StoredFile(f.image,
        deletedAt = Option.when(deleted(i))(ZonedDateTime.parse("2026-11-01T00:00:00Z")))
    }
    implicit val req: Request[AnyContentAsEmpty.type] = request(view.largeUrl(stored(index).image.pageId), cookies)
    implicit val msgs: Messages = texts.getOrElse(messages)
    implicit val flash: Flash = Flash()
    views.html.large.contestFile(organizer, view, stored, index,
      following = stored.drop(index + 1).take(Neighbourhood.Following), page = 1, monument = None).body
  }

  val organizer: User = User("Organizer", "org@example.org", id = Some(3), roles = Set("organizer"), contestId = Some(1))
}
