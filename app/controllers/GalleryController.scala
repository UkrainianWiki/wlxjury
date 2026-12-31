package controllers

import db.scalikejdbc._
import graphql.ImageCursor
import modules.VoteExecutionContext
import modules.{BlockingExecutionContext, RequestTiming}
import org.apache.pekko.stream.scaladsl.Source
import play.api.Configuration
import play.api.i18n.{I18nSupport, Messages}
import play.api.libs.json.Json
import play.api.mvc._
import scalikejdbc.DBSession
import services.CutPicker
import services.GalleryService
import services.LocalImageCacheService
import services.imports.ContestCountries
import services.places.{Place, PlaceScheme}
import services.regions.{ContestKind, RegionScheme}
import ua.org.wikimedia.wlx.jury._
import views.{ScreenProfileReport, TileChunk, TileMore, TileNext, TileShowEarlier}

import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.text.Collator
import java.util.Locale
import javax.inject.Inject

/** Backend for getting and displaying images
  */
class GalleryController @Inject() (
    galleryService: GalleryService,
    cc: ControllerComponents,
    blocking: BlockingExecutionContext,
    votes: VoteExecutionContext,
    tx: TxRunner,
    cache: LocalImageCacheService,
    config: Configuration = Configuration.empty
) extends Secured(cc)
    with I18nSupport {

  /** Whether the session cookie is Secure (production.conf): the sort cookies follow it. */
  private val sessionSecure = config.getOptional[Boolean]("play.http.session.secure").getOrElse(false)

  val Selected = "selected"

  val Filter = "filter"

  val UrlInProgress =
    "https://upload.wikimedia.org/wikipedia/commons/thumb/8/8e/Icon_tools.svg/120px-Icon_tools.svg.png"

  /** Whether the contest files page's region counts are cached ([[RegionCountCache]]). */
  private val countCache = config.getOptional[Boolean]("regions.countCache").getOrElse(true)

  /** Which round galleries' region navs show their regions' file counts
    * (`gallery.regionCounts`): "off", a juror's ("juror"), or also the whole round's, the
    * organisers' (`user/0`) views ("all"). docs/performance/practices.md §3.3 (measured in 98a8a79e:docs/plans/2026-10-25-region-improvements.md)
    * has the measurements behind the default.
    */
  private val roundRegionCounts = config.getOptional[String]("gallery.regionCounts").getOrElse("all")

  /** All the jurors' lists from `round_image`'s counts (`roundImage.read`, P2b; off by default):
    * [[RoundList.countsQuery]], each statement's snapshot proved ([[RoundList.fromCounts]]).
    */
  private val countsRead = config.getOptional[Boolean]("roundImage.read").getOrElse(false)

  /** All the category's files' counts per region, cached unless switched off. */
  private def categoryCounts(categoryId: Long)(implicit session: DBSession): RegionCountCache.Counts =
    if (countCache) RegionCountCache.category(categoryId)(ImageJdbc.categoryRegionCounts(categoryId))
    else ImageJdbc.categoryRegionCounts(categoryId)

  /** A round's files as [[RoundList]] has them: its view (gallery, by rate, file list, CSV),
    * a juror's (or all jurors', with `asUserId` 0) votes, a page, a region; the filter and
    * order from the request's query.
    *
    * @param module one of "gallery", "byrate", "filelist" or "csv"
    */
  def query(
      module: String,
      asUserId: Option[Long],
      page: Int = 1,
      region: String = "all",
      roundId: Long = 0
  ): EssentialAction =
    listGeneric(GalleryView.parse(module), asUserId.getOrElse(0), Left(page), region, roundId)

  /** The gallery of a juror's votes, or of all the jurors' (`asUserId` 0) as the view menu's
    * Gallery opens it; their by-rate gallery is [[byRate]].
    */
  def list(asUserId: Long, page: Int = 1, region: String = "all", roundId: Long = 0): EssentialAction =
    listGeneric(Some(GalleryView.Gallery), asUserId, Left(page), region, roundId)

  /** The page of the list with the file ([[RoundList.atUrl]]): a redirect to it, so the URL
    * shows the page.
    */
  def listAtId(asUserId: Long, pageId: Long, region: String = "all", roundId: Long = 0): EssentialAction =
    listGeneric(Some(GalleryView.Gallery), asUserId, Right(pageId), region, roundId)

  def byRate(asUserId: Long, page: Int = 1, region: String = "all", roundId: Long = 0): EssentialAction =
    listGeneric(Some(GalleryView.ByRate), asUserId, Left(page), region, roundId)

  /** The page of the list by rate with the file. */
  def byRateAt(asUserId: Long, pageId: Long, region: String = "all", roundId: Long = 0): EssentialAction =
    listGeneric(Some(GalleryView.ByRate), asUserId, Right(pageId), region, roundId)

  def fileList(
      asUserId: Long,
      page: Int = 1,
      region: String = "all",
      roundId: Long = 0,
      format: String = "wiki"
  ): EssentialAction =
    listGeneric(Some(GalleryView.FileList), asUserId, Left(page), region, roundId)

  /** The comments report of a round's list ([[GalleryView.Comments]]): its files with comments
    * in its scope ([[CommentScope]]), a page of them, each with its comments. The organisers'
    * of any list; a juror's of their own list only, with all the contest's comments ([[gallery]]).
    */
  def comments(asUserId: Long, page: Int = 1, region: String = "all", roundId: Long): EssentialAction =
    listGeneric(Some(GalleryView.Comments), asUserId, Left(page), region, roundId)

  /** The page of the comments report with the file ([[RoundList.atUrl]]), as [[listAtId]]. */
  def commentsAt(asUserId: Long, pageId: Long, region: String = "all", roundId: Long): EssentialAction =
    listGeneric(Some(GalleryView.Comments), asUserId, Right(pageId), region, roundId)

  /** The comments report's comments as CSV ([[Csv.commentRows]]): the organisers' only ([[gallery]]). */
  def commentsCsv(asUserId: Long, region: String = "all", roundId: Long): EssentialAction =
    listGeneric(Some(GalleryView.CommentsCsv), asUserId, Left(1), region, roundId)

  def listCurrent(page: Int = 1, region: String = "all"): EssentialAction =
    withAuth(rolePermission(Secured.ViewerRoles, derived = true)) { user => implicit request =>
      Redirect(routes.GalleryController.list(user.getId, page, region, 0).url, request.queryString)
    }

  /** A round's list (the user's active round's for round 0) at a page, or at the page with a
    * file; an unknown view (`/query?module=`) a page that does not exist. Never cached, as it
    * shows votes ([[noStore]]).
    */
  def listGeneric(
      view: Option[GalleryView],
      asUserId: Long,
      at: Either[Int, Long],
      region: String = "all",
      roundId: Long = 0
  ): EssentialAction = noStore(withAuthOn(blocking)(rolePermission(Secured.ViewerRoles, derived = true)) {
    sessionUser => implicit request =>
      // one read: the round (the user's first open one for round 0), then the gallery's ([[gallery]]); the page drawn
      // after it
      val page: () => Result = tx.read { implicit s =>
        val maybeRound =
          if (roundId == 0) JurorContests.firstOpenRound(sessionUser)
          else Round.findById(roundId)
        maybeRound.fold[() => Result] {
          // no such round, or no active one: a page saying so, not a server error
          if (roundId == 0) JurorContests.noRoundPageOf(sessionUser)
          else () => NotFound(views.html.errorPage(Some(sessionUser), "error.title", "error.round.not.found"))
        } { round =>
          // a round of another of the user's contests opens in that contest
          val user = Secured.inContest(sessionUser, round.contestId)
          val shown = gallery(user, view, asUserId, at, region, round)
          () => Secured.switchingContest(sessionUser, user)(shown())
        }
      }
      page()
  })

  private def gallery(
      user: User,
      view: Option[GalleryView],
      asUserId: Long,
      at: Either[Int, Long],
      region: String,
      round: Round
  )(implicit request: Request[AnyContent], session: DBSession): () => Result = {
    // in the action's read: the rounds listed beside it, the viewer's checks ([[checked]]), and only once they allow
    // it the list's page; the page is drawn by the function returned, after the read
    val rounds = galleryService.viewerRounds(user, round)
    checked(user, view, asUserId, round, rounds, chunk = false) {
      view.fold[() => Result](() => NotFound(views.html.errorPage(Some(user), "error.title", "error.not.found"))) {
        view =>
          // a round not yet distributed has no votes: its gallery, by rate and file list would only be empty, so a
          // request of one (an old bookmark, a typed URL) goes to its files, Matching files, for those who may open
          // that page (the maintainer, 2026-12-02); nobody may see more than before (its jurors don't get here:
          // refusal)
          RoundReviewController.filesPageFor(user, round, view).filterNot(_ => Secured.isScriptRequest(request)) match {
            case Some(files) => () => Redirect(files, SEE_OTHER)
            case None        =>
              ContestJuryJdbc.findById(round.contestId).fold[() => Result](() =>
                NotFound(views.html.errorPage(Some(user), "error.title", "error.contest.not.found"))
              ) { contest =>
                val list = RoundList.of(round, user, asUserId, region, view).withCountsRead(countsRead).withThumbSizes
                at.fold(
                  page => {
                    val shown = galleryOf(user, list, page, rounds, contest)
                    () =>
                      shown().withCookies(RoundList.remembered(list, user, sessionSecure).toSeq: _*)
                        .withHeaders(hintsAsked(list): _*)
                  },
                  // the page with the file, or where it would be if the filter now leaves it out; at #top-<pageId>
                  // for the file at the window's top that continuous loading's address follows (`top=1`,
                  // tile-loader.js), a file seen, not opened, which file-anchor.js marks nothing at
                  pageId => {
                    val position = list.position(pageId)
                    val fragment = RoundList.fragmentAt(pageId, request)
                    // the round form's cut kept, as the pager keeps it (galleryByRate), for the address the
                    // script follows on a cut's page
                    val cut = request.getQueryString(CutPicker.CutParam).flatMap(_.trim.toIntOption)
                      .fold("")(n => "&" + CutPicker.CutParam + "=" + n)
                    () =>
                      Redirect(position.fold(list.pageUrl(1) + cut)(p =>
                        list.pageUrl(Pager.pageOf(p, list.pageSize)) + cut + fragment))
                  }
                )
              }
          }
      }
    }
  }

  /** A page of continuous loading asks for the window's size in the client hints of the next requests
    * ([[TileBatch.AcceptHints]]); none for a page of pages.
    */
  private def hintsAsked(list: RoundList): Seq[(String, String)] = GalleryController.hintsAsked(list.loadsContinuously)

  /** The viewer's checks of a round's list, in the action's read, in their order: the refusal, the pause, then, the
    * comments view allowed, whose votes they may view; once they allow it, `allowed` with the rounds listed beside it.
    * The refusals are JSON to a script, and to a batch of continuous loading whatever asks for it (`chunk`: a batch
    * is never a page); a refusal of whose votes is a page to a page's script, as before.
    */
  private def checked(user: User, view: Option[GalleryView], asUserId: Long, round: Round, rounds: Seq[Round],
      chunk: Boolean)(allowed: => () => Result)(implicit request: Request[AnyContent], session: DBSession)
      : () => Result = {
    val json = chunk || Secured.isScriptRequest(request)
    // the comments report and its CSV: the round's contest's admins, organizers and root, as the view menu that
    // offers it; a juror only their own list's report (the round filters proposal v4 §2.2), never its CSV, another
    // juror's or all the jurors' (refused below, as JSON to a script, before viewAs, whose refusal is a page)
    val commentsRefused = view.exists(_.comments) && !user.canViewOrgInfo(round) &&
      !(view.contains(GalleryView.Comments) && user.id.contains(asUserId))
    val refusal = galleryService.refusal(user, Some(round), round.contestId, rounds)
    lazy val paused = galleryService.pausedFor(user, round)
    lazy val viewAs = galleryService.viewAs(user, round, asUserId)
    if (refusal.contains(GalleryService.Refusal.Denied)) { () =>
      // not a viewer of the round (another contest, an inactive membership, not a juror of the
      // round): JSON to a script, as the comments refusal below
      val denial = Secured.Denial.round(round, Secured.ViewerRoles)
      if (json) onUnAuthorizedJson(user, request, denial)
      else onUnAuthorized(user, request, denial)
    } else if (refusal.isDefined) { () =>
      // its juror on a round stopped, still being distributed, or with the juror stopped on it:
      // a state, not a denial (DG7)
      roundStateResult(user, round, refusal.collect { case s: GalleryService.RoundState => s }.get, rounds,
        json = json)
    } else if (paused) { () =>
      // its juror while a job moves the round's files: a state, not a denial (no authz line)
      if (json) Conflict(Json.obj("error" -> "round_paused"))
      else Ok(views.html.roundPaused(user, round, rounds, request.uri))
    } else if (commentsRefused) { () =>
      // the comments report and its CSV refused (above)
      val denial = Secured.Denial.round(round, User.ADMIN_ROLES ++ User.ORG_COM_ROLES)
      if (json) onUnAuthorizedJson(user, request, denial)
      else onUnAuthorized(user, request, denial)
    } else if (viewAs != GalleryService.ViewAs.Allowed) {
      // a juror's votes are their own: another's, or all together, for the organisers
      val refused = viewAs
      () => viewAsRefused(user, round, refused, json = chunk)
    } else allowed
  }

  /** A batch of continuous loading of a round's gallery (its tiles after page `page`, tile-loader.js, the
    * own-gallery plan §3.6): [[listChunk]].
    */
  def listTiles(asUserId: Long, page: Int, region: String, roundId: Long): EssentialAction =
    listChunk(GalleryView.Gallery, asUserId, page, region, roundId)

  /** A batch of continuous loading of a round's list by rate: [[listChunk]]. */
  def byRateTiles(asUserId: Long, page: Int, region: String, roundId: Long): EssentialAction =
    listChunk(GalleryView.ByRate, asUserId, page, region, roundId)

  /** A batch of a round's list's tiles (the list's page's tiles at its size, [[TileBatch]]): the section
    * tile-loader.js adds to the list, marked by [[views.TileChunk.Header]]. A script's request, by the page's rules
    * ([[checked]]: the round's viewers, whose votes, the round's state), every refusal JSON; a round or contest that
    * does not exist a JSON 404. The juror's list goes on from the place its `after` cursor names (another list's
    * cursor: 400, `bad_cursor`), the others by their pages. It reads no counts but a ranked list's ranks; it never
    * switches the session's contest, nor stores the list's order. Never cached, as it shows votes.
    */
  private def listChunk(view: GalleryView, asUserId: Long, page: Int, region: String, roundId: Long)
      : EssentialAction =
    noStore(withAuthJsonOn(blocking)(rolePermission(Secured.ViewerRoles, derived = true)) {
      sessionUser => implicit request =>
        // one read: the round, the viewer's checks, then the batch; drawn after it
        val chunk: () => Result = tx.read { implicit s =>
          Round.findById(roundId).fold[() => Result](() =>
            Secured.jsonError(NOT_FOUND, "round_not_found", Some(sessionUser))) {
            round =>
              val user = Secured.inContest(sessionUser, round.contestId)
              val rounds = galleryService.viewerRounds(user, round)
              checked(user, Some(view), asUserId, round, rounds, chunk = true) {
                ContestJuryJdbc.findById(round.contestId).fold[() => Result](() =>
                  Secured.jsonError(NOT_FOUND, "contest_not_found",
                    Some(user))
                ) { _ =>
                  val list = RoundList.of(round, user, asUserId, region, view).withThumbSizes
                  // the place it goes on from, or whose earlier files it reads: one, of this list
                  val after = request.getQueryString(RoundList.AfterParam).map(list.place)
                  val before = request.getQueryString(RoundList.BeforeParam).map(list.place)
                  if (after.exists(_.isEmpty) || before.exists(_.isEmpty) || (after.isDefined && before.isDefined))
                    () => Secured.jsonError(BAD_REQUEST, "bad_cursor", Some(user))
                  else chunkOf(user, list, math.max(1, page), after.flatten, before.flatten)
                }
              }
          }
        }
        chunk()
    })

  /** A batch's tiles, read in the action's read: the files (after the place `after` names, or before the place
    * `before` names, else page `page`'s), their comments' counts, deleted marks, and a by-rate list's ranks and
    * criteria, as its page reads them; the section drawn by the function returned, with the batches after and before
    * it.
    */
  private def chunkOf(user: User, list: RoundList, page: Int, after: Option[ImageCursor.Place],
      before: Option[ImageCursor.Place])(
      implicit
      request: Request[AnyContent],
      session: DBSession): () => Result = {
    val round = list.round
    val batch = before.fold(list.batchAt(page, after))(list.batchBefore(page, _))
    val files = batch.files
    val next = TileChunk.next(list, page, batch)
    val earlier = TileChunk.earlier(list, page, batch)
    val badges = CommentJdbc.countsByRoom(round.contestId, files.map(_.pageId), list.hiddenCommentRounds)
    val withDeleted = list.withDeleted(files.map(_.pageId))
    val first = list.offsetOf(page)
    if (list.view == GalleryView.Gallery && round.isBinary) { () =>
      TileChunk.result(views.html.galleryChunk(user, withDeleted, files, badges, next, earlier, first))
    } else {
      val ranked = Option.when(list.ranked)(list.rankCounts()).fold(Seq.empty[String])(list.ranks(files, _))
      val criteria = criteriaResults(list, files)
      () =>
        TileChunk.result(
          views.html.galleryByRateChunk(user, withCriteria(withDeleted, criteria), files, ranked, criteria, badges, next,
            earlier, first))
    }
  }

  /** A page of a round's list, read in the action's read (`session`): what its view shows read now, the page drawn
    * by the function returned, after the read.
    */
  private def galleryOf(
      user: User,
      list: RoundList,
      page: Int,
      rounds: Seq[Round],
      contest: ContestJury
  )(implicit request: Request[AnyContent], session: DBSession): () => Result = {
    val round = list.round
    val asUserId = list.asUserId

    lazy val asUser = galleryService.getAsUser(asUserId, user)

    // a juror's list: its total, region counts and tabs from one query over the juror's files.
    // Lazy, as the pager, menu and tabs: a CSV streams all the list's files without them
    lazy val counts = list.jurorCounts()

    // a ranked list's (a file list, by rate): the number of its files of each rank key, which
    // rank the page, and whose sum is its total: no count of its own
    lazy val rankCounts = Option.when(list.ranked)(list.rankCounts())
    def ranks(files: Seq[ImageWithRating]): Seq[String] = rankCounts.fold(Seq.empty[String])(list.ranks(files, _))

    // in continuous loading, the page's files as a batch (RoundList.batchAt), whose last file's place the next batch
    // goes on from; from a batch's cursor (`after`, the next files' link the script leaves: TileChunk.next) where the
    // URL names one of this list, the pager then at the batch's first file
    lazy val after =
      if (list.loadsContinuously) request.getQueryString(RoundList.AfterParam).flatMap(list.place) else None
    lazy val batch = Option.when(list.loadsContinuously)(list.batchAt(page, after))
    lazy val start = after.flatMap(_ => batch.flatMap(_.files.headOption)).flatMap(f => list.position(f.pageId))

    // the list's total: a juror's from their counts, a ranked list's from its rank counts
    lazy val pager = Pager(start.fold(page)(Pager.pageOf(_, list.pageSize)),
      counts.map(_.total(list.filter, list.region)).orElse(rankCounts.map(_.map(_._2).sum)).getOrElse(list.count()),
      list.pageSize)
    lazy val files = batch.fold(list.files(pager))(_.files)
    lazy val more = batch.flatMap(b =>
      TileChunk.more(list, pager, TileChunk.next(list, pager.page, b), TileChunk.earlier(list, pager.page, b), start))

    // the place menu, whose places are read when it is opened (regions, countries): the staff's
    // countries in an international contest, else the regions
    lazy val menu = placeMenu(user, list, contest)

    // the Votes menu's counts: the list's juror's (the viewer's own, or one juror's as the
    // organisers view them; none for all the jurors' votes together), each choice counting what it
    // opens (decision 2 = A): within the monument, author and comments filters and the region
    lazy val rates =
      if (asUserId == 0) RateDistribution.empty
      else votesCounts(list, counts, pager.count)

    // the Comments menu's number: the list's files with comments, the list's own total when on
    lazy val commented = Some(if (list.comments) pager.count else list.commentedCount())

    // the page's files' comments in the contest, for their badges (one grouped query)
    lazy val commentCounts = CommentJdbc.countsByRoom(round.contestId, files.map(_.pageId), list.hiddenCommentRounds)

    lazy val jurors =
      if (user.canViewOrgInfo(round) && asUserId == 0) User.findByRoundSelection(round.getId)
      else Seq(asUser)

    // the jurors' notice that the round's rating changed after it was given out (task 8b): only for one who votes in the
    // round viewing their own files, until their first vote in it. Their counts per rate (read for the Votes menu)
    // showing a vote: nothing more read; showing none (no vote, or one outside the counted files: another region or
    // filter, a criterion's mark only, a vote aside), whether they have a cast vote, then the change. Never another
    // juror's files as the organisers view them. On each page of the round's files whose `rates` this request reads
    // anyway: the gallery, by rate, the comments report (a juror's own, from the Comments menu) and the file list. Not
    // on the CSVs (no page) nor the large view (the voting loop: it reads no counts, so it would cost a read there)
    lazy val ratingChange =
      if (asUserId != user.getId || !user.mayVoteIn(round) || rates.all > rates.unrated) None
      else if (VoteJdbc.castBy(round.getId, asUserId, round.hasCriteria)) None
      else RoundRatingChanges.latest(round.getId, round.contestId)

    // the account's stored screen profile, which the page's script reports again only when the screen's differs (the
    // own-gallery plan §3.5): for one who votes in the round viewing their own files, on its gallery and by rate
    lazy val screenProfile =
      Option.when(asUserId == user.getId && user.mayVoteIn(round))(ScreenProfileReport(ScreenProfileJdbc.find(asUserId)))

    list.view match {
      case GalleryView.Gallery if round.isBinary =>
        val (shown, pages, placeMenu, votes, withComments, badges, change, profile, following) =
          (files, pager, menu, rates, commented, commentCounts, ratingChange, screenProfile, more)
        val withDeleted = list.withDeleted(shown.map(_.pageId))
        () =>
          Ok(RequestTiming.render(views.html.gallery(user, withDeleted, shown, pages, rounds, placeMenu, votes,
            withComments, badges, change, profile, following)))

      case GalleryView.Csv =>
        // the jurors, a criteria round's average columns, named in the viewer's language (U8), the list's page ids
        // and rank keys and whether the legend notes worst marks now; their votes a chunk at a time as the rows stream
        val (columns, keys, anyWorst) = (jurors, Csv.rateKeys(list), Csv.worstGiven(round))
        val criteria = if (round.hasCriteria) RoundCriterion.ofRound(round.getId).map(c => c.id -> c.name) else Nil
        () =>
          csvStream(Csv.rateRows(list, keys, anyWorst, columns, criteria)(blocking),
            "WLXJury_Round_" + round.description)

      case GalleryView.Comments =>
        // the page's files' comments in the scope, and the names of the other rounds they were
        // written in (all the contest's), for their badges: the organisers' only, as in the large
        // view (LargeViewController.showsCommentRounds); a juror's own report names no round
        val staff = user.canViewOrgInfo(round)
        val shown = files
        // the page's comments and the filtered author's name
        // (the filter by author's name, from their comments in the contest: [[CommentJdbc.authorName]])
        val comments = list.commentsOf(shown)
        val commenter = list.commentsBy.map(id => id -> CommentJdbc.authorName(round.contestId, id))
        // the Comments menu's "Comments by" authors and counts: the organisers' only; the report's
        // total is theirs (all of them, or the filtered author's: the same as commentCount, one
        // query fewer), a juror's report counts its own; and the jurors' galleries the report links
        val authors = if (staff) list.commentAuthors() else Nil
        val total =
          if (!staff) list.commentCount()
          else list.commentsBy.fold(authors.map(_._2).sum)(id => authors.find(_._1 == id).fold(0)(_._2))
        val galleries = if (staff) jurorGalleries(comments.values.flatten.toSeq, rounds) else Set.empty[(Long, Long)]
        val (pages, placeMenu, votes, change) = (pager, menu, rates, ratingChange)
        // a criteria round's results drawn per criterion, as by rate: the round with its number
        // of criteria (withCriteria), else a 3-criteria 4/4/4 vote would be 12 stars
        val criteria = criteriaResults(list, shown)
        val otherRounds =
          if (!staff) Nil else comments.values.flatten.map(_.roundId).filter(_ != round.getId).toSeq.distinct
        val commentRounds =
          if (otherRounds.isEmpty) Map.empty[Long, Round]
          else Round.findByIds(round.contestId, otherRounds).map(r => r.getId -> r).toMap
        val withDeleted = list.withDeleted(shown.map(_.pageId))
        () => {
          Ok(RequestTiming.render(views.html.commentsReport(user, withCriteria(withDeleted, criteria),
            shown, pages, rounds, placeMenu, votes, comments, commentRounds, total, commenter, galleries, authors,
            change)))
        }

      case GalleryView.CommentsCsv =>
        // the list's page ids and the contest's rounds now; their files and comments a chunk at a time as the rows stream
        val pageIds = Csv.commentPageIds(list)
        val contestRounds = Round.findByContest(round.contestId)
        () =>
          csvStream(Csv.commentRows(list, pageIds, contestRounds)(blocking, messagesApi.preferred(request)),
            "WLXJury_Round_" + round.description + "_comments")

      case GalleryView.FileList =>
        val (viewed, shown, pages, placeMenu, votes, withComments, juryOf, change) =
          (asUser, files, pager, menu, rates, commented, jurors, ratingChange)
        val ranked = ranks(shown)
        val criteria = criteriaResults(list, shown)
        val withDeleted = list.withDeleted(shown.map(_.pageId))
        () => {
          val useTable = !round.isBinary || asUserId == 0
          val showAuthor = user.canViewOrgInfo(round) && shown.exists(_.image.author.nonEmpty)
          Ok(views.html.fileList(user, withCriteria(withDeleted, criteria), viewed, shown, ranked, juryOf, rounds,
            placeMenu,
            pages, "wiki", useTable, votes, showAuthor, criteria, withComments, change))
        }

      case GalleryView.Gallery | GalleryView.ByRate =>
        val (shown, pages, placeMenu, votes, withComments, badges, change, profile, following) =
          (files, pager, menu, rates, commented, commentCounts, ratingChange, screenProfile, more)
        val ranked = ranks(shown)
        // the cut the round form's cut control links to (`?cut=N`), on the page with file N: after that
        // file, where this list shows it (RoundList.cutAt)
        val selectedCut = for {
          n <- request.getQueryString(CutPicker.CutParam).flatMap(_.trim.toIntOption)
          counts <- rankCounts
          text <- list.cutAt(n, counts)
        } yield n -> CutPicker.text(text)
        // a criteria round's stars are per criterion, and its files' criteria averages: read
        // once for the page
        val criteria = criteriaResults(list, shown)
        val withDeleted = list.withDeleted(shown.map(_.pageId))
        () => {
          // the by-rate gallery's ranks among all the list's files, as a file list's; none in file
          // order, which they would not follow (RoundList.ranked)
          val cut = selectedCut.flatMap { case (n, text) =>
            val index = n - 1 - pages.offset
            Option.when(index >= 0 && index < shown.size)(index -> text)
          }
          Ok(RequestTiming.render(
            views.html.galleryByRate(user, withCriteria(withDeleted, criteria), shown, pages, rounds,
              placeMenu, votes, ranked, criteria, withComments, badges, cut, selectedCut.map(_._1), change, profile,
              following)))
        }
    }
  }

  /** The Votes menu's counts of a juror's list (navbar.scala.html votesMenu): from the juror's
    * counts read for the pager (`counts`), in the list's region, else, under a monument, author
    * or comments filter, from [[RoundList.tabCounts]]. In a round of sub-regions there are no
    * counts by sub-region: in all of them its juror's files by rate (the filtered list's counts,
    * else all their files in the round); in one of them one count per choice, the shown
    * choice's being the pager's `total` (D8 of the navigation proposal v3, measured in its PR).
    */
  private def votesCounts(list: RoundList, counts: Option[JurorCounts], total: => Int)(implicit
      session: DBSession): RateDistribution =
    counts match {
      case Some(c)                                                => RateDistribution.of(c, list.region)
      case None if list.query.subRegions && list.region.isDefined =>
        val choices = VoteFilter.ofRound(list.round)
          .map(f => f -> (if (f == list.filter) total else list.withFilter(f).count())).toMap
        RateDistribution.ofChoices(choices, ImageJdbc.rateDistribution(list.asUserId, list.roundId).nonEmpty)
      case None =>
        list.tabCounts().fold(new RateDistribution(ImageJdbc.rateDistribution(list.asUserId, list.roundId)))(
          RateDistribution.of(_, None))
    }

  /** Of the comments' authors, by the rounds they were written in, those whose one-juror gallery
    * of that round the comments report links ((round id, user id)): a juror of the round
    * ([[User.roundsJuredIn]], as the galleries' juror menu and [[GalleryService.viewAs]] decide it)
    * in a round the viewer may see (`rounds`, [[GalleryService.viewerRounds]]); never a comment
    * without an account (`user_id` 0). One query per author on the page.
    */
  private def jurorGalleries(comments: Seq[Comment], rounds: Seq[Round])(implicit
      session: DBSession): Set[(Long, Long)] = {
    // not a round not yet distributed: its galleries are empty (the maintainer, 2026-12-02)
    val visible = rounds.filterNot(_.distributing).flatMap(_.id).toSet
    comments.filter(c => c.userId > 0 && visible.contains(c.roundId))
      .groupMap(_.userId)(_.roundId).toSeq
      .flatMap { case (userId, roundIds) => User.roundsJuredIn(userId, roundIds.distinct).map(_ -> userId) }
      .toSet
  }

  /** A criteria round's results of a page of its list's files: the averages of the list's
    * juror (all of them for `asUserId` 0), whose votes the viewer may see ([[gallery]]'s
    * `viewAs`); none in a round without criteria.
    */
  private def criteriaResults(list: RoundList, files: Seq[ImageWithRating])(implicit
      session: DBSession): CriteriaResults =
    CriteriaResults.of(list.round, files.map(_.pageId), list.asUserId)

  /** The list with its round's criteria and their number, which draws its stars per criterion
    * (a round of one criterion: [[Round.singleCriterion]]).
    */
  private def withCriteria(list: RoundList, criteria: CriteriaResults): RoundList =
    if (!list.round.hasCriteria) list
    else list.withRound(list.round.copy(criteriaCount = criteria.criteria.size.max(1),
      criterionIds = criteria.criteria.map(_.id)))

  /** The region menu of a round's list in a contest of monuments: the region shown, and the
    * URL of its regions ([[regions]]); None in a contest whose files have no monument ids, and
    * while the list has one monument's files (a monument is in one region).
    */
  private def regionMenu(list: RoundList, contest: ContestJury)(implicit messages: Messages)
      : Option[RegionMenu] =
    Option.when(ContestKind.monumentIdTemplate(contest).isDefined && list.monument.isEmpty) {
      val current = list.region.map(RegionScheme.of(contest).region(_, None).name)
      RegionMenu.regions(current, list.withRegion("all").pageUrl(1), list.pageUrl(1), list.regionsUrl)
    }

  /** A round's list's place menu ([[services.places.PlaceScheme]]): in an international contest
    * the countries, for the round's staff only (User.canViewOrgInfo: jurors get no country menu);
    * else the region menu ([[regionMenu]]), for everyone, where the contest has regions.
    */
  private def placeMenu(user: User, list: RoundList, contest: ContestJury)(implicit
      messages: Messages
  ): Option[RegionMenu] =
    if (user.canViewOrgInfo(list.round) && PlaceScheme.byCountries(contest))
      Some(RegionMenu.countries(list.country, list.withCountry(None).pageUrl(1), list.pageUrl(1), list.countriesUrl))
    else regionMenu(list, contest)

  /** The countries of a round's list in an international contest ([[RoundList.countriesUrl]]:
    * its viewer, filter, order and view), with its files of each (without its country filter),
    * counted as every page counts them ([[services.places.PlaceScheme.Countries.counts]]): the
    * staff's country menu's, read when it is first opened. For the round's staff only
    * (User.canViewOrgInfo; a juror gets JSON 403, as the menu isn't theirs), by the gallery's
    * rules otherwise (the round's contest, whose votes); a script request, never switching the
    * session's contest.
    */
  def countries(asUserId: Long, region: String, roundId: Long): EssentialAction =
    withAuthJsonOn(blocking)(rolePermission(Secured.ViewerRoles, derived = true)) { sessionUser => implicit request =>
      import play.api.libs.json.Json
      val messages: Messages = messagesApi.preferred(request)
      // one read: the round, the user's rounds, the viewer's checks (whether they may view the round, and whose votes)
      // and, once they allow it, the contest's countries and the list's files in each
      val menu: () => Result = tx.read { implicit s =>
        Round.findById(roundId).fold[() => Result](() =>
          Secured.jsonError(NOT_FOUND, "round_not_found", Some(sessionUser))) { round =>
          val user = Secured.inContest(sessionUser, round.contestId)
          val rounds = galleryService.viewerRounds(user, round)
          Option.when(galleryService.mayViewRound(user, round, rounds) && user.canViewOrgInfo(round))(
            galleryService.viewAs(user, round, asUserId)) match {
            case None =>
              () =>
                onUnAuthorizedJson(user, request, Secured.Denial.round(round, User.ADMIN_ROLES ++ User.ORG_COM_ROLES))
            case Some(refusal) if refusal != GalleryService.ViewAs.Allowed =>
              () => viewAsRefused(user, round, refusal, json = true)
            case Some(_) =>
              val view = request.getQueryString("module").flatMap(GalleryView.parse).getOrElse(GalleryView.Gallery)
              val list = RoundList.of(round, user, asUserId, region, view).withCountsRead(countsRead)
              ContestJuryJdbc.findById(round.contestId).flatMap(PlaceScheme.countries)
                .map(countries => countries -> countries.counts(list.pageIdsOfAllCountries()))
                .fold[() => Result](() => Secured.jsonError(NOT_FOUND, "not_found", Some(user))) {
                  case (countries, counts) =>
                    () =>
                      Ok(PlaceMenu.json(list.country, messages("country.all"), list.withCountry(None).pageUrl(1),
                        countries.places(counts.map { case (c, n) => c -> Some(n) })(messages),
                        name => list.withCountry(Some(name)).pageUrl(1)))
                }
          }
        }
      }
      menu()
    }

  /** The list's regions (without its region filter), named by the contest's kind, with the
    * files the list's filter has in each where they are counted (`gallery.regionCounts`; not
    * sub-regions): from a juror's counts, else the whole round's. None in a contest whose files
    * have no monument ids.
    */
  private def listRegions(list: RoundList, contest: ContestJury, counts: Option[JurorCounts])(
      implicit
      messages: Messages,
      session: DBSession
  ): Seq[Region] =
    if (ContestKind.monumentIdTemplate(contest).isEmpty) Nil
    else {
      val subRegions = list.query.subRegions
      val counted = !subRegions && (roundRegionCounts == "all" || roundRegionCounts == "juror" && list.asUserId != 0)
      val byRegion = counts match {
        case Some(c) => c.regions(list.filter).map { case (id, n) => id -> Option.when(counted)(n) }
        case None    =>
          if (counted) list.regionCounts().map { case (id, n) => id -> Option(n) }
          else list.query.copy(regions = Set.empty).byRegionStat()
      }
      RegionScheme.of(contest).regions(byRegion, subRegions)
    }

  /** The regions of a round's list ([[RoundList.regionsUrl]]: its viewer, filter, order and
    * view), as JSON for the gallery's region menu, read when it is first opened
    * (region-menu.js): each region's name, its file count if counted, and its list's first
    * page; and the list in all regions. By the gallery's rules (the round's contest, may view
    * it, whose votes); sent by script, it never switches the session's contest.
    */
  def regions(asUserId: Long, region: String, roundId: Long): EssentialAction =
    withAuthJsonOn(blocking)(rolePermission(Secured.ViewerRoles, derived = true)) { sessionUser => implicit request =>
      import play.api.libs.json.Json
      val messages: Messages = messagesApi.preferred(request)
      // one read: the round, the user's rounds, the viewer's checks (the round's state to a juror it is not open to now,
      // or whose votes they may view) and, once they allow it, the list's regions
      val menu: () => Result = tx.read { implicit s =>
        Round.findById(roundId).fold[() => Result](() =>
          Secured.jsonError(NOT_FOUND, "round_not_found", Some(sessionUser))) { round =>
          val user = Secured.inContest(sessionUser, round.contestId)
          val rounds = galleryService.viewerRounds(user, round)
          if (!galleryService.mayViewRound(user, round, rounds)) {
            // its juror on a round not open to them now: the gallery's 409 with its reason (DG7)
            val state = galleryService.roundState(user, round, rounds)
            () =>
              state.fold(onUnAuthorizedJson(user, request, Secured.Denial.round(round, Secured.ViewerRoles)))(state =>
                roundStateResult(user, round, state, Nil, json = true))
          } else
            galleryService.viewAs(user, round, asUserId) match {
              case refusal if refusal != GalleryService.ViewAs.Allowed =>
                () => viewAsRefused(user, round, refusal, json = true)
              case _ =>
                ContestJuryJdbc.findById(round.contestId).fold[() => Result](() =>
                  Secured.jsonError(NOT_FOUND, "contest_not_found",
                    Some(user))
                ) { contest =>
                  val view = request.getQueryString("module").flatMap(GalleryView.parse).getOrElse(GalleryView.Gallery)
                  val list = RoundList.of(round, user, asUserId, region, view).withCountsRead(countsRead)
                  val regions = listRegions(list, contest, list.jurorCounts())(messages, s)
                  () =>
                    Ok(PlaceMenu.json(list.region, messages("region.all"), list.withRegion("all").pageUrl(1),
                      regions.map(r => Place(r.id, r.name, r.count, r.kind.toString)),
                      id => list.withRegion(id).pageUrl(1)))
                }
            }
        }
      }
      menu()
    }

  def selectWS(roundId: Long, pageId: Long, select: Int, criteria: Option[Long] = None, rates: Option[Int] = None)
      : EssentialAction =
    // a tile's vote, sent by script: JSON answers (401, 403 with the denial's reference, 409,
    // 400 for a rate the round doesn't take, a request that names no rating, a criteria round's vote without its
    // criterion or another round's with one, or a `rates` that is no rating; 409 round_rating_changed for a page of
    // another rating than the round's now) that the gallery explains (vote-errors.js). It changes only the
    // juror's own selection of the file in the round (VoteJdbc.rateIfOpen), or its rate of a criterion
    // (CriteriaRate.rateCriterionIfOpen, as the large view's: the stars of a round of one criterion,
    // TileStars): a file not assigned to them, or a criterion the round hasn't, changes nothing
    // and is a 404. Only a
    // juror of the round's contest votes (Secured.VotePermission): an organizer, admin or root
    // without that role is a 403. On the votes' own dispatcher (modules.VoteExecutionContext): the vote's gate may wait
    // (Round.VoteGateWait at most) for a structural writer of the round, never holding the default
    // dispatcher's threads nor the blocking one's (galleries, form saves).
    withAuthJsonOn(votes)(Secured.VotePermission(roundId)) { user => implicit request =>
      // Votes only in a round open to its jurors: not in a stopped round, a previous round
      // frozen while a distribution reads its votes, or a round still being distributed; and only
      // by a juror not stopped on the round (P6: as if the round were stopped for them). A round
      // paused while a job moves its files (Round.pausedCond) says so: its jurors reload shortly.
      // One read before the vote: the round, whether it is paused, whether the juror is stopped on it (where the
      // answer depends on it) and, for a criterion's vote that goes ahead, the juror's own vote of the file
      val (round, paused, stopped, criterionVote) = tx.read { implicit s =>
        val round = Round.findById(roundId)
        val paused = round.exists(r => r.mayBePaused && Round.isPaused(roundId))
        val stopped = (paused || round.exists(_.openToJurors)) && RoundUser.isStopped(roundId, user.getId)
        val goesAhead = !stopped && round.exists(r =>
          r.openToJurors && rates.contains(r.rates.id) && r.acceptsRate(select) && r.hasCriteria == criteria.isDefined)
        (round, paused, stopped,
          if (goesAhead && criteria.isDefined) VoteJdbc.findBy(pageId, user.getId, roundId) else None)
      }
      if (paused && !stopped)
        Conflict(Json.obj("error" -> "round_paused"))
      else if (!round.exists(_.openToJurors) || stopped)
        Conflict(Json.obj("error" -> "round_closed"))
      // the rating the page showed (tile-votes.js: the round's rates id, data-vote-rates)
      else rates match {
        // None: a page opened before the pages sent the rating, always refused, nothing stored (the maintainer's decision
        // of 2026-12-05: no read of the round's change log on the vote path). Such a page still runs that release's
        // vote-errors.js, which reads every 409 but round_paused as "closed": it is answered 400 invalid_rate, which that
        // script explains as "This round doesn't take that rate. Reload the page and vote again."
        // (vote.error.invalid.rate); the reload then sends the rating
        case None => Secured.jsonError(BAD_REQUEST, "invalid_rate", Some(user))
        // a value that is no rating, a bad request
        case Some(id) if !Round.ratesById.contains(id) =>
          Secured.jsonError(BAD_REQUEST, "invalid_rates", Some(user))
        // another rating than the round's now (its vote type or highest rate changed since the page), refused at once,
        // before its rate is judged by the new one. The check that counts is the gate's, under the round's lock
        case Some(id) if round.exists(_.rates.id != id) =>
          Conflict(Json.obj("error" -> "round_rating_changed"))
        // a criteria round's votes are per criterion: a file's own rate would overwrite the sum of
        // its criteria (only a round of one criterion has stars on its files, which rate it)
        case Some(_) if !round.exists(r => r.acceptsRate(select) && r.hasCriteria == criteria.isDefined) =>
          Secured.jsonError(BAD_REQUEST, "invalid_rate", Some(user))
        case Some(shown) =>
          // the vote checks the round again in its own transaction, share-locked (the airtight pause, Round.voteGate):
          // a job's freeze that came after the checks above refuses it here, never lets it land in a frozen round
          val voted: Either[Round.VoteGate, Boolean] = criteria match {
            case None => VoteJdbc.rateIfOpen(pageId = pageId, juryId = user.getId, roundId = roundId, rate = select,
                shown = shown).map(_ > 0)
            case Some(criterion) =>
              criterionVote.fold[Either[Round.VoteGate, Boolean]](Right(false))(v =>
                CriteriaRate.rateCriterionIfOpen(roundId, v.getId, criterion, rate = select, shown = shown).map(
                  _.isDefined))
          }
          voted match {
            // paused, or held longer than the gate waits (Busy): the script alerts "being updated, reload the page shortly"
            case Left(Round.VoteGate.Paused | Round.VoteGate.Busy) =>
              Conflict(Json.obj("error" -> "round_paused"))
            // the round's rating changed since the page (read under the round's lock): the page's script says so
            // (vote-errors.js: 409 round_rating_changed)
            case Left(Round.VoteGate.RatingChanged) =>
              Conflict(Json.obj("error" -> "round_rating_changed"))
            case Left(_) => Conflict(Json.obj("error" -> "round_closed"))
            // stopped on the round since the check above (the vote's locked read of round_user refused it): closed, as
            // above, not "not found". A read of its own: it must follow the vote's transaction
            case Right(false) if tx.read(implicit s => RoundUser.isStopped(roundId, user.getId)) =>
              Conflict(Json.obj("error" -> "round_closed"))
            case Right(false) => Secured.jsonError(NOT_FOUND, "not_found", Some(user))
            case Right(true)  => Ok("success")
          }
      }
    }

  /** CSV rows as a download, sent as they are read ([[Csv.rateRows]]). */
  def csvStream(lines: Source[Seq[String], _], filename: String): Result = Csv.download(lines, filename)

  /** The contest's files, those deleted on Commons too, marked; or only those
    * (`deleted`); or, with `round`, the round's files deleted on Commons
    * ([[ImageJdbc.roundDeletedFiles]]). All, or those of a region or of a country (the
    * contest's country categories the files are in, of a contest of many, [[ContestCountries]]),
    * chosen in the navbar's menus, as in a round's gallery: they read the regions and the
    * countries with their files' counts when opened ([[contestFileRegions]],
    * [[contestFileCountries]]); the page reads only the counts of its tabs and its pager. For
    * the contest's admins and organizers ([[User.canViewContestFiles]]). A tile opens the
    * file's large view ([[contestFileLarge]]); a deleted file's mark links its page on Commons.
    * With `coi`, the files that are conflicts of interest ([[CoiMembers.files]]), each with
    * the person it is by and their role: which files a round leaves out, so never for jurors.
    * With `author`, the files whose stored author is exactly that (byte for byte,
    * [[ImageJdbc.categoryAuthorFiles]]), in any of these lists but a round's; only for those
    * who see authors ([[User.canViewAuthors]]), ignored for anyone else. With `monument`, the
    * files of that monument id exactly ([[ImageJdbc.categoryMonumentFiles]]), likewise; the
    * monument page links it.
    *
    * Never for the contest's jurors (the maintainer's decision of 2026-11-14, reversing D9 of
    * 2026-11-13): they browse within their round, whose lists take a monument filter
    * ([[RoundList.monument]]); a juror gets the 403 page, with the suggestion of their round.
    */
  def contestFiles(contestId: Long, page: Int, deleted: Boolean, round: Option[Long], region: String,
      country: Option[String], coi: Boolean = false, author: Option[String] = None,
      monument: Option[String] = None): EssentialAction =
    withAuthOn(blocking)(contestPermission(User.ADMIN_ROLES ++ User.ORG_COM_ROLES, Some(contestId), derived = true)) {
      user => implicit request =>
        // the page's files and counts in one read, then the page
        tx.read { implicit s =>
          contestFilesView(user, contestId, deleted, round, region, country, coi, author, monument)
            .map(_.withBatch(request, user)).map { listed =>
              // all the category's files' counts (cached), which also give their number
              val all = categoryCountsOf(listed)
              val view = listed.round match {
                case Some(r) =>
                  val (deletedCount, counted) = ImageJdbc.roundDeletedFileCounts(r.getId)
                  listed.copy(deletedCount = deletedCount, countedInRound = counted)
                case None =>
                  listed.copy(allCount = all.fold(0)(_.total),
                    deletedCount = listed.contest.categoryId.fold(0)(ImageJdbc.categoryDeletedCount(_)),
                    // the conflicts of interest's tab's count on every tab (the maintainer, 2026-11-16),
                    // for those who may see their list (canViewAuthors, as coiFiles: today everyone who
                    // may open this page); on their own tab the list's size, else counted in the database
                    coiCount = listed.coiFiles.map(_.size).orElse(Option.when(user.canViewAuthors(contestId))(
                      listed.contest.categoryId.fold(0)(CoiMembers.filesCount(_, CoiMembers.forContest(contestId))))))
              }
              // of the country (the monument, ...): its files, or its files deleted on Commons
              val listCount = view.countryFilter.fold(if (view.deletedOnly) view.deletedCount else view.allCount) {
                country =>
                  if (view.deletedOnly) view.contest.categoryId.fold(0)(ImageJdbc.categoryDeletedCount(_, Some(country)))
                  else country.pageIds.size
              }
              // as many files per page as the galleries (a batch's, TileBatch); in a region, the list's files in it
              val pager =
                Pager(math.max(page, 1), view.region.fold(listCount)(fileRegionCounts(view, all).getOrElse(_, 0)),
                  view.pageSize)
              val files = view.list.fold(Seq.empty[ImageJdbc.StoredFile])(
                ImageJdbc.listFiles(_, view.region, pager.pageSize, pager.offset)
              )
              (files, pager, view)
            }
        }.fold(notFoundPage(user, _),
          { case (files, pager, view) =>
            // the deleted files' widths on disk, after the read: a directory listed per deleted file on the page
            Ok(views.html.contestFiles(user, files, pager, view.copy(onDisk = cache.widthsOnDiskOfDeleted(files))))
              .withHeaders(GalleryController.hintsAsked(view.loadsContinuously): _*)
          })
    }

  /** A batch of continuous loading of the contest files page's list ([[contestFiles]]: its tiles after page `page`,
    * tile-loader.js, the own-gallery plan §3.6): the section tile-loader.js adds, marked ([[views.TileChunk.Header]]),
    * by that page's offset, `n` + 1 files read, its tiles the page's (snippets/contestTiles: a deleted file's badge, its
    * undeletion link, a conflict of interest's person). A script's request, for those who may open the page (its
    * permission), every refusal JSON; no such contest, round in it or country a JSON 404. It reads no counts, sets no
    * cookie and never switches the session's contest. Never cached, as the page.
    */
  def contestFilesTiles(contestId: Long, page: Int, deleted: Boolean, round: Option[Long], region: String,
      country: Option[String], coi: Boolean = false, author: Option[String] = None,
      monument: Option[String] = None): EssentialAction =
    noStore(withAuthJsonOn(blocking)(contestPermission(User.ADMIN_ROLES ++ User.ORG_COM_ROLES, Some(contestId),
      derived = true)) { user => implicit request =>
      // the list and the batch's files in one read, then the section
      tx.read { implicit s =>
        contestFilesView(user, contestId, deleted, round, region, country, coi, author, monument)
          .map(_.withBatch(request, user)).map { view =>
            val first = view.offsetOf(page)
            val read = view.list.fold(Seq.empty[ImageJdbc.StoredFile])(
              ImageJdbc.listFiles(_, view.region, view.pageSize + 1, first)
            )
            (view, read.take(view.pageSize), read.sizeIs > view.pageSize, first)
          }
      }.fold(notFoundJson(user, _),
        { case (view, files, more, first) =>
          // the deleted files' widths on disk, after the read
          TileChunk.result(views.html.contestFilesChunk(files,
            view.copy(onDisk = cache.widthsOnDiskOfDeleted(files)), view.next(math.max(1, page), more),
            view.earlier(math.max(1, page)), first))
        })
    })

  /** The contest files page's list at the file (`…/files/at/:pageId`, [[ContestFilesView.atUrl]]): a redirect to the
    * page that holds it now, at its batch's size, ending in its fragment ([[RoundList.fragmentAt]]: `#file-`, or `#top-`
    * for `top=1`, the address continuous loading follows); a file not in the list, the page where it would be. For those
    * who may open the page (its permission and its 404 page).
    */
  def contestFilesAt(contestId: Long, pageId: Long, deleted: Boolean, round: Option[Long], region: String,
      country: Option[String], coi: Boolean = false, author: Option[String] = None,
      monument: Option[String] = None): EssentialAction =
    withAuthOn(blocking)(contestPermission(User.ADMIN_ROLES ++ User.ORG_COM_ROLES, Some(contestId), derived = true)) {
      user => implicit request =>
        // the list and the file's place in it in one read
        tx.read { implicit s =>
          contestFilesView(user, contestId, deleted, round, region, country, coi, author, monument)
            .map(_.withBatch(request, user)).map { view =>
              view -> view.list.fold(0)(ImageJdbc.fileRank(_, view.region, pageId))
            }
        }.fold(notFoundPage(user, _),
          { case (view, rank) =>
            Redirect(view.pageUrl(Pager.pageOf(rank, view.pageSize)) + RoundList.fragmentAt(pageId, request))
          })
    }

  /** The regions of a contest files page's list (without its region), with the list's files in
    * each: its region menu's, read when the menu is opened (region-menu.js). For those who may
    * see the page (a juror gets JSON 403); a script request, which never switches the session's
    * contest.
    */
  def contestFileRegions(contestId: Long, deleted: Boolean, round: Option[Long], region: String,
      country: Option[String], coi: Boolean = false, author: Option[String] = None,
      monument: Option[String] = None): EssentialAction =
    withAuthJsonOn(blocking)(contestPermission(User.ADMIN_ROLES ++ User.ORG_COM_ROLES, Some(contestId), derived = true)) {
      user => implicit request =>
        val messages: Messages = messagesApi.preferred(request)
        // the list and its files in each region, in one read
        tx.read { implicit s =>
          contestFilesView(user, contestId, deleted, round, region, country, coi, author, monument).map { view =>
            view -> (if (!view.byMonuments) Map.empty[String, Int] else fileRegionCounts(view, categoryCountsOf(view)))
          }
        }.fold(notFoundJson(user, _),
          { case (view, counts) =>
            val regions =
              if (!view.byMonuments) Seq.empty[Place]
              else PlaceScheme.Regions(view.contest).places(counts.map { case (id, n) => id -> Some(n) })(messages)
            Ok(PlaceMenu.json(view.region, messages("region.all"), view.regionUrl("all"), regions, view.regionUrl))
          })
    }

  /** The countries of a contest files page's list, of a contest of many, with their files: its
    * country menu's, read when the menu is opened, as [[contestFileRegions]].
    */
  def contestFileCountries(contestId: Long, deleted: Boolean, round: Option[Long], region: String,
      country: Option[String], author: Option[String] = None, monument: Option[String] = None): EssentialAction =
    withAuthJsonOn(blocking)(contestPermission(User.ADMIN_ROLES ++ User.ORG_COM_ROLES, Some(contestId), derived = true)) {
      user => implicit request =>
        tx.read(implicit s =>
          contestFilesView(user, contestId, deleted, round, region, country, author = author, monument = monument))
          .fold(notFoundJson(user, _),
            { view =>
              val messages: Messages = messagesApi.preferred(request)
              val countries = view.countries.fold(Seq.empty[Place])(cs =>
                cs.places(countryCounts(view, cs).map { case (name, n) => name -> Some(n) })(messages))
              Ok(
                PlaceMenu.json(view.country, messages("country.all"), view.countryUrl("all"), countries, view.countryUrl))
            })
    }

  /** All the category's files' counts (cached), for the contest's files rather than a round's. */
  private def categoryCountsOf(view: ContestFilesView)(implicit session: DBSession): Option[RegionCountCache.Counts] =
    view.contest.categoryId.filter(_ => view.round.isEmpty).map(categoryCounts)

  /** The files of the page's list (without its region) in each region: the category's, from
    * `all`'s cached counts, else counted.
    */
  private def fileRegionCounts(view: ContestFilesView, all: Option[RegionCountCache.Counts])(implicit
      session: DBSession): Map[String, Int] =
    view.list match {
      case Some(ImageJdbc.FileList.Category(_, false, None)) => all.fold(Map.empty[String, Int])(_.byRegion)
      case list => list.fold(Map.empty[String, Int])(ImageJdbc.regionCounts(_))
    }

  /** The contest's files of each country (of the author's and the monument's files, with
    * them), for a contest of many countries: counted as every page counts a list's files by
    * country ([[services.places.PlaceScheme.Countries.counts]]).
    */
  private def countryCounts(view: ContestFilesView, countries: PlaceScheme.Countries)
      : Map[String, Int] = {
    val narrowed = Seq(view.authorFiles, view.monumentFiles).flatten.map(_.toSet)
    countries.counts(countries.byFile.keys.filter(pageId => narrowed.forall(_(pageId))))
  }

  /** The large view of a file of the contest files page ([[contestFiles]]), in the same list
    * (all, deleted or a round's deleted files, in a region or all): the files around it,
    * to go to the previous and next ones, its monument and author, and its page on Commons
    * (a deleted file's undeletion there too). Read-only: no round or votes. For those who
    * may see the files page.
    */
  def contestFileLarge(contestId: Long, pageId: Long, deleted: Boolean, round: Option[Long], region: String,
      country: Option[String], coi: Boolean = false, author: Option[String] = None,
      monument: Option[String] = None): EssentialAction =
    withAuthOn(blocking)(contestPermission(User.ADMIN_ROLES ++ User.ORG_COM_ROLES, Some(contestId), derived = true)) {
      user => implicit request =>
        // the list, the files around the file and its monument in one read, then the page
        tx.read { implicit s =>
          contestFilesView(user, contestId, deleted, round, region, country, coi, author, monument)
            .map(_.withBatch(request, user)).map { view =>
              // two files before it and five in all to move among, as a round's large view has them,
              // and on to the last one its strip of following files shows
              val (read, offset) = view.list.fold((Seq.empty[ImageJdbc.StoredFile], 0)) { list =>
                val offset = math.max(0, ImageJdbc.fileRank(list, view.region, pageId) - Neighbourhood.Side)
                (ImageJdbc.listFiles(list, view.region, Neighbourhood.Side + 1 + Neighbourhood.Following, offset),
                  offset)
              }
              val files = read.take(Neighbourhood.Window)
              val index = files.indexWhere(_.image.pageId == pageId)
              val monument =
                files.lift(index).flatMap(_.image.monumentId).filter(_.trim.nonEmpty).flatMap(MonumentJdbc.find(_))
              (view, read, offset, files, index, monument)
            }
        }.fold(
          notFoundPage(user, _),
          { case (view, read, offset, files, index, monument) =>
            if (index < 0) Redirect(view.pageUrl(1))
            else {
              val following = read.drop(index + 1).take(Neighbourhood.Following)
              // the deleted files' widths on disk, the file's and its strip's, after the read
              val shown = view.copy(onDisk = cache.widthsOnDiskOfDeleted(files.lift(index).toSeq ++ following))
              // the list's page with the file at the list's batch (its way back), as its links carry it
              Ok(
                views.html.large.contestFile(user, shown, files, index, following,
                  Pager.pageOf(offset + index, view.pageSize), monument))
            }
          })
    }

  /** The list of the files page: the contest's files, all or deleted, or the round's deleted
    * ones, in the region and of the country (not of a round's) or all, or the conflicts of
    * interest (`coi`, not of a round's, of any country); of the author (not of a round's,
    * only for a `user` who sees authors: [[User.canViewAuthors]], else ignored); of the monument
    * (not of a round's); its counts not read yet. Only for those who may open the page (its
    * actions' permission). If there is no such contest, round in it, or country category: the
    * message key saying so. An author or a monument without files in the contest is an empty list.
    */
  private def contestFilesView(user: User, contestId: Long, deleted: Boolean, round: Option[Long],
      region: String, country: Option[String], coi: Boolean = false, author: Option[String] = None,
      monument: Option[String] = None)(implicit session: DBSession): Either[String, ContestFilesView] = {
    val contest = ContestJuryJdbc.findById(contestId)
    val maybeRound = round.flatMap(Round.findById).filter(_.contestId == contestId)
    // the monument id exactly as given (an import stores it trimmed)
    val chosenMonument = monument.filter(m => m.trim.nonEmpty && maybeRound.isEmpty)
    val monumentFiles = chosenMonument.map { m =>
      contest.flatMap(_.categoryId).fold(Seq.empty[Long])(ImageJdbc.categoryMonumentFiles(_, m))
    }
    // the author exactly as given (an import stores it trimmed), only for those who see authors
    val chosenAuthor = author.filter(a => a.trim.nonEmpty && maybeRound.isEmpty && user.canViewAuthors(contestId))
    val authorFiles = chosenAuthor.map { a =>
      contest.flatMap(_.categoryId).fold(Seq.empty[Long])(ImageJdbc.categoryAuthorFiles(_, a))
    }
    // the people of the conflicts of interest name the files' authors: only for those who see them
    val coiFiles = Option.when(coi && maybeRound.isEmpty && user.canViewAuthors(contestId)) {
      contest.flatMap(_.categoryId).fold(Map.empty[Long, CoiMembers.Member])(
        CoiMembers.files(_, CoiMembers.forContest(contestId)))
    }
    val chosenCountry = country.filter(_ => maybeRound.isEmpty && coiFiles.isEmpty)
    // the countries of an international contest (services.places.PlaceScheme): its files' links
    // to its country categories, read once
    val countries = contest.filter(_ => maybeRound.isEmpty).flatMap(PlaceScheme.countries)
    if (contest.isEmpty) Left("error.contest.not.found")
    else if (round.isDefined && maybeRound.isEmpty) Left("error.round.not.found")
    else if (chosenCountry.exists(c => !countries.exists(_.has(c))))
      Left("error.not.found")
    else
      Right(ContestFilesView(contest.get, deletedOnly = deleted || maybeRound.isDefined, maybeRound,
        Some(region).filter(_ != "all"), chosenCountry, countries, coiFiles = coiFiles, author = chosenAuthor,
        authorFiles = authorFiles, monument = chosenMonument, monumentFiles = monumentFiles,
        thumbSizes = ContestJuryJdbc.thumbSizes(contestId)))
  }

  private def notFoundPage(user: User, messageKey: String)(implicit request: RequestHeader): Result =
    NotFound(views.html.errorPage(Some(user), "error.title", messageKey))

  /** A script request's 404: the message key as its error code (`contest_not_found`, ...), with its reference. */
  private def notFoundJson(user: User, messageKey: String)(implicit request: RequestHeader): Result =
    Secured.jsonError(NOT_FOUND, Secured.errorCode(messageKey), Some(user))
}

object GalleryController {

  /** A page of continuous loading asks for the window's size in the client hints of the next requests
    * ([[TileBatch.AcceptHints]]); none for a page of pages.
    */
  def hintsAsked(continuous: Boolean): Seq[(String, String)] =
    if (continuous) Seq("Accept-CH" -> TileBatch.AcceptHints) else Nil
}

/** What [[GalleryController.contestFiles]] shows: the contest's files, all or only those
  * deleted on Commons, or a round's deleted ones; in a region or all; and how many there are.
  * A round's review list too ([[RoundReviewController]]: `reviewStatus`), of a country or all.
  *
  * @param region         the region's id ([[db.scalikejdbc.rewrite.ImageDbNew.regionOf]]), if one is chosen
  * @param country        the country ([[ContestCountries]]), if one is chosen
  * @param countries      the countries of the contest's files, of an international contest
  *                       ([[services.places.PlaceScheme.countries]]), if read
  * @param countedInRound of the round's deleted files, those still in its galleries and results
  * @param coiFiles       the conflicts of interest, if they are the list: by page id, with the
  *                       person each file is by
  * @param coiCount       the number of conflicts of interest, for their tab, on every tab, if
  *                       the viewer may see authors
  * @param author         the author whose files the list is narrowed to, as stored, if one is
  *                       chosen (only for those who see authors, [[User.canViewAuthors]])
  * @param authorFiles    the author's files in the contest, by page id, if one is chosen
  * @param monument       the monument id whose files the list is narrowed to, if one is chosen
  * @param monumentFiles  the monument's files in the contest, by page id, if one is chosen
  */
final case class ContestFilesView(
    contest: ContestJury,
    deletedOnly: Boolean,
    round: Option[Round],
    region: Option[String] = None,
    country: Option[String] = None,
    countries: Option[PlaceScheme.Countries] = None,
    allCount: Int = 0,
    deletedCount: Int = 0,
    countedInRound: Int = 0,
    coiFiles: Option[Map[Long, CoiMembers.Member]] = None,
    coiCount: Option[Int] = None,
    author: Option[String] = None,
    authorFiles: Option[Seq[Long]] = None,
    monument: Option[String] = None,
    monumentFiles: Option[Seq[Long]] = None,
    // the round's review list (P3, RoundReviewController): its files of this status, all of them
    reviewStatus: Option[String] = None,
    // the review list's Rounds page filter (design D, step 4), carried by every address it builds; the contest's own
    // files page has none
    filter: RoundsFilter = RoundsFilter.Default,
    // the review list's large view opened from Matching files' Disqualified tab (`back=dq`,
    // RoundReviewController.backOf): its way back to the list leads there; its previous, next and comment form keep it
    back: Option[String] = None,
    // the contest's thumbnail size scheme (ContestJuryJdbc.thumbSizes), which the page's thumbnails take, but a deleted
    // file's: those on disk (onDisk)
    thumbSizes: ThumbSizes = ThumbSizes.Legacy,
    // the widths on disk of the files deleted on Commons the page shows (LocalImageCacheService.widthsOnDisk), by page
    // id: their thumbnails can't be fetched again, so the page asks for those only
    onDisk: Map[Long, Seq[Int]] = Map.empty,
    // the list's batch (TileBatch: the URL's `n`, or the window's for one who loads continuously), its pages that many
    // files and its links carrying it; None: the pager's pages ([[withBatch]])
    batch: Option[Int] = None,
    // whether the viewer loads the list's files continuously (TileLoading.Continuous): its page ends in the link to
    // the next files (snippets/tileMore), whose tiles tile-loader.js adds
    continuous: Boolean = false,
    // whether the viewer has the trial "Show earlier files" on ([[FeatureFlag.ShowEarlier]], root only: [[earlier]])
    showEarlier: Boolean = false,
    // whether the viewer has the windowing trial on ([[FeatureFlag.Windowing]], root only: [[more]])
    windowing: Boolean = false
) {

  /** The list's files are tiles: the contest's files, a round's deleted ones, Matching files' In and Deleted tabs (not
    * its Disqualified and lines tabs, which are tables and lines: [[ContestFilesView.TileTabs]]).
    */
  def tiled: Boolean = reviewStatus.forall(ContestFilesView.TileTabs.contains)

  /** The list for `viewer` in `request`: its batch ([[TileBatch.of]]) and way of loading, in a tile list only. */
  def withBatch(request: RequestHeader, viewer: User): ContestFilesView =
    if (!tiled) this
    else copy(batch = TileBatch.of(request, viewer), continuous = TileLoading.of(viewer) == TileLoading.Continuous,
      showEarlier = FeatureFlag.isOn(viewer, FeatureFlag.ShowEarlier),
      windowing = FeatureFlag.isOn(viewer, FeatureFlag.Windowing))

  /** Files to a page: the batch's, else the pager's. */
  def pageSize: Int = batch.getOrElse(Pager.pageSize)

  /** Whether the list's page is a batch of continuous loading. */
  def loadsContinuously: Boolean = continuous && tiled

  /** The index of page `page`'s first file where the list's count is not read (a batch, [[Pager.offsetOf]]). */
  def offsetOf(page: Int): Int = Pager.offsetOf(page, pageSize)

  /** The batch after page `page`, if `more` files follow it: by the next page's offset (these lists are no juror's,
    * which go on from a cursor: [[RoundList.batchAt]]), as a page without script and as tiles alone.
    */
  def next(page: Int, more: Boolean): Option[TileNext] =
    Option.when(more)(TileNext(pageUrl(page + 1), chunkUrl(page + 1)))

  /** The batch before page `page`, on a page after the first ("Show earlier files", for a viewer with its trial on:
    * [[showEarlier]]): by the page before's offset, as a page without script and as tiles alone.
    */
  def earlier(page: Int): Option[TileNext] =
    Option.when(showEarlier && page > 1)(TileNext(pageUrl(page - 1), chunkUrl(page - 1)))

  /** What follows the tiles of the list's page in continuous loading (snippets/tileMore): the next batch, the list's
    * address at a file, the pager's range and total, the page before (with the trial on, "Show earlier files" and
    * the page's number: [[TileShowEarlier]]), and the windowing trial ([[windowing]]); None with pages.
    */
  def more(pager: Pager): Option[TileMore] =
    Option.when(loadsContinuously)(TileMore(next(pager.page, pager.hasNext), atUrlTemplate, pager.first,
      pager.count, Option.when(pager.page > 1)(pageUrl(pager.page - 1)),
      Option.when(showEarlier)(TileShowEarlier(pager.page, earlier(pager.page))), windowing))

  /** `url` with the list's batch ([[TileBatch.Param]]), if it has one. */
  private def sized(url: String): String =
    batch.fold(url)(n => url + (if (url.contains('?')) "&" else "?") + TileBatch.Param + "=" + n)

  /** The file's thumbnail shown `shownPx` wide: at the contest's scheme ([[thumbSizes]]), with `scheme`; a file deleted
    * on Commons at one of its widths on disk ([[LocalImageCacheService.cachedPx]]), else (none) at the legacy scheme's,
    * as before the schemes, which fails to load and shows its box.
    */
  private def src(file: ImageJdbc.StoredFile, shownPx: Int)(scheme: ThumbSizes => String): String =
    if (file.deletedAt.isEmpty) scheme(thumbSizes)
    else LocalImageCacheService.cachedPx(shownPx, onDisk.getOrElse(file.image.pageId, Nil))
      .fold(scheme(ThumbSizes.Legacy))(Global.resizeToPx(file.image, _))

  /** The file's thumbnail in the large view's strip ([[src]]). */
  def stripSrc(file: ImageJdbc.StoredFile): String =
    src(file, file.image.resizeTo(Global.thumbSizeX, Global.thumbSizeY))(
      Global.resizeTo(file.image, Global.thumbSizeX, Global.thumbSizeY, _))

  /** The `srcset` of the file's thumbnail in the large view's strip: at the contest's scheme, a deleted file's of its
    * widths on disk ([[LocalImageCacheService.cachedSrcSet]]).
    */
  def stripSrcSet(file: ImageJdbc.StoredFile): String =
    if (file.deletedAt.isEmpty) Global.srcSet(file.image, Global.thumbSizeX, Global.thumbSizeY, thumbSizes)
    else LocalImageCacheService.cachedSrcSet(file.image, Global.thumbSizeX, Global.thumbSizeY,
      onDisk.getOrElse(file.image.pageId, Nil))

  /** A file deleted on Commons in the large view: its widest thumbnail on disk, its width and url. None if there is
    * none (a grey box), or the file isn't deleted.
    */
  def largestCached(file: ImageJdbc.StoredFile): Option[(Int, String)] =
    file.deletedAt.flatMap(_ => onDisk.getOrElse(file.image.pageId, Nil).lastOption)
      .map(px => px -> Global.resizeToPx(file.image, px))

  /** The page is a round's review ([[RoundReviewController]]), not the contest's files. */
  def review: Boolean = reviewStatus.isDefined && round.isDefined

  /** The list is the conflicts of interest. */
  def coi: Boolean = coiFiles.isDefined

  /** The chosen country's files, by page id, if one is chosen. */
  private def countryFiles: Option[Seq[Long]] = country.map(c => countries.fold(Seq.empty[Long])(_.filesOf(c)))

  /** The files listed, if there are any: none for a contest without a category. */
  def list: Option[ImageJdbc.FileList] =
    round.map(r =>
      reviewStatus.fold[ImageJdbc.FileList](ImageJdbc.FileList.RoundDeleted(r.getId))(
        ImageJdbc.FileList.RoundImages(r.getId, _, countryFiles.map(ImageJdbc.CountryFilter(_)))))
      .orElse(contest.categoryId.map(ImageJdbc.FileList.Category(_, deletedOnly, countryFilter)))

  /** The files the list is narrowed to ([[ImageJdbc.CountryFilter]]): the conflicts of
    * interest or the chosen country's, the chosen author's and the chosen monument's; those in
    * all of them.
    */
  def countryFilter: Option[ImageJdbc.CountryFilter] =
    Seq(coiFiles.map(_.keys.toSeq).orElse(countryFiles), authorFiles, monumentFiles).flatten
      .reduceOption { (a, b) =>
        val inB = b.toSet; a.filter(inB)
      }
      .map(ids => ImageJdbc.CountryFilter(ids.sorted))

  /** The people whose files are the conflicts of interest, with their numbers of files, by
    * account; none if they aren't the list.
    */
  def coiPeople: Seq[(CoiMembers.Member, Int)] =
    coiFiles.fold(Seq.empty[(CoiMembers.Member, Int)]) { files =>
      val collator = Collator.getInstance(Locale.ROOT)
      files.values.groupMapReduce(identity)(_ => 1)(_ + _).toSeq
        .sortWith((a, b) => collator.compare(a._1.account, b._1.account) < 0)
    }

  private def roundId: Option[Long] = round.flatMap(_.id)

  /** This list's page. */
  def pageUrl(page: Int): String = pageUrl(page, region.getOrElse("all"), country)

  /** This list's first page in the region, or all of it ("all"). */
  def regionUrl(region: String): String = pageUrl(1, region, country)

  /** This list's first page of the country, or all of it ("all"), in all regions. */
  def countryUrl(country: String): String = pageUrl(1, "all", Some(country).filter(_ != "all"))

  /** This list's first page without its author: the author chip's remove link. */
  def withoutAuthorUrl: String =
    sized(routes.GalleryController.contestFiles(contest.getId, 1, deletedOnly, roundId, region.getOrElse("all"),
      country, coi, None, monument).url)

  /** This list's first page without its monument: the monument chip's remove link. */
  def withoutMonumentUrl: String =
    sized(routes.GalleryController.contestFiles(contest.getId, 1, deletedOnly, roundId, region.getOrElse("all"),
      country, coi, author).url)

  private def pageUrl(page: Int, region: String, country: Option[String]): String =
    sized((round, reviewStatus) match {
      case (Some(r), Some(status)) =>
        filter.addTo(routes.RoundReviewController.files(r.getId, status, page, region, country).url)
      case _ =>
        routes.GalleryController.contestFiles(contest.getId, page, deletedOnly, roundId, region, country, coi, author,
          monument).url
    })

  /** The list's batch of continuous loading after page `page` (tile-loader.js): its tiles alone
    * ([[GalleryController.contestFilesTiles]], [[RoundReviewController.filesTiles]]), by that page's offset.
    */
  def chunkUrl(page: Int): String =
    sized((round, reviewStatus) match {
      case (Some(r), Some(status)) =>
        filter.addTo(
          routes.RoundReviewController.filesTiles(r.getId, status, page, region.getOrElse("all"), country).url)
      case _ =>
        routes.GalleryController.contestFilesTiles(contest.getId, page, deletedOnly, roundId, region.getOrElse("all"),
          country, coi, author, monument).url
    })

  /** The list's page with the file ([[GalleryController.contestFilesAt]], [[RoundReviewController.filesAt]]: a
    * redirect to the page that holds it now, at its fragment, [[RoundList.fileFragment]]): the address tile-loader.js
    * keeps at the file opened, and at the file at the window's top (with `top=1`).
    */
  def atUrl(pageId: Long): String =
    sized((round, reviewStatus) match {
      case (Some(r), Some(status)) =>
        filter.addTo(routes.RoundReviewController.filesAt(r.getId, pageId, status, region.getOrElse("all"), country).url)
      case _ =>
        routes.GalleryController.contestFilesAt(contest.getId, pageId, deletedOnly, roundId, region.getOrElse("all"),
          country, coi, author, monument).url
    }) + RoundList.fileFragment(pageId)

  /** [[atUrl]] with `{file}` in place of the page id, for tile-loader.js. */
  def atUrlTemplate: String =
    atUrl(ContestFilesView.NoFile).replace(ContestFilesView.NoFile.toString, "{file}")

  /** The large view's way back to the list ("back to the list" and Esc): this list's page; opened from Matching files'
    * Disqualified tab (`back`), that tab, with the filter.
    */
  def listUrl(page: Int): String =
    (round, back) match {
      case (Some(r), Some(_)) if review =>
        filter.addTo(routes.RoundReviewController.files(r.getId, RoundImageJdbc.Status.Dq).url)
      case _ => pageUrl(page)
    }

  /** The large view's way back to the list ([[listUrl]]) at its file: the page's ends in the file's fragment
    * ([[RoundList.fileFragment]]), where file-anchor.js scrolls to the file's tile and marks it last viewed, as a
    * round's list does; the Disqualified tab's, a list of lines, starts at its top.
    */
  def backUrl(page: Int, pageId: Long): String =
    (round, back) match {
      case (Some(_), Some(_)) if review => listUrl(page)
      case _                            => listUrl(page) + RoundList.fileFragment(pageId)
    }

  /** The large view of a file in this list. */
  def largeUrl(pageId: Long): String =
    sized((round, reviewStatus) match {
      case (Some(r), Some(status)) =>
        filter.addTo(
          routes.RoundReviewController.file(r.getId, pageId, status, region.getOrElse("all"), country, back).url)
      case _ =>
        routes.GalleryController.contestFileLarge(contest.getId, pageId, deletedOnly, roundId, region.getOrElse("all"),
          country, coi, author, monument).url
    })

  /** A comment on the file of a round's review list, from its large view, going back to it there
    * ([[ImageDiscussionController.addComment]]: its tab (`review`), country, its way back (`back`), the list's batch
    * (`n`) and the Rounds page's filter as query parameters).
    */
  def commentUrl(pageId: Long): Option[String] =
    for {
      r <- round
      status <- reviewStatus
    } yield {
      val path = routes.ImageDiscussionController.addComment(pageId, region.getOrElse("all"), r.id, None, None).url
      val params =
        (ImageDiscussionController.ReviewParam -> status) +: (country.map(RoundList.CountryParam -> _).toSeq ++
          back.map(RoundReviewController.BackParam -> _) ++ batch.map(TileBatch.Param -> _.toString))
      filter.addTo(path + (if (path.contains('?')) "&" else "?") +
        params.map { case (k, v) => k + "=" + URLEncoder.encode(v, StandardCharsets.UTF_8) }
          .mkString("&"))
    }

  /** A contest of monuments, whose files are in regions: of one country (the one level of
    * places, [[services.places.PlaceScheme]]: an international contest's are countries).
    */
  def byMonuments: Boolean = PlaceScheme.byRegions(contest)

  /** The region menu of a contest of monuments, in the navbar: of the conflicts of interest
    * too, their regions counted.
    */
  def regionMenu(implicit messages: Messages): Option[RegionMenu] =
    Option.when(byMonuments)(RegionMenu.regions(region.map(RegionScheme.of(contest).region(_, None).name),
      regionUrl("all"), pageUrl(1),
      (round, reviewStatus) match {
        case (Some(r), Some(status)) =>
          filter.addTo(routes.RoundReviewController.regions(r.getId, status, region.getOrElse("all"), country).url)
        case _ =>
          routes.GalleryController.contestFileRegions(contest.getId, deletedOnly, roundId, "all", country, coi,
            author, monument).url
      }))

  /** The country menu of an international contest ([[services.places.PlaceScheme.byCountries]]),
    * in the navbar: of its files (not of a round's deleted ones, nor the conflicts of interest),
    * or of a round's review list ([[RoundReviewController.regions]] serves its places).
    */
  def countryMenu: Option[RegionMenu] =
    Option.when((round.isEmpty || review) && !coi && PlaceScheme.byCountries(contest))(
      RegionMenu.countries(country, countryUrl("all"), pageUrl(1),
        (round, reviewStatus) match {
          case (Some(r), Some(status)) =>
            filter.addTo(routes.RoundReviewController.regions(r.getId, status, region.getOrElse("all"), country).url)
          case _ =>
            routes.GalleryController.contestFileCountries(contest.getId, deletedOnly, roundId, region.getOrElse("all"),
              country, author, monument).url
        }))

  /** The page's place menu: its contest's one level of places, countries or regions. */
  def placeMenu(implicit messages: Messages): Option[RegionMenu] = countryMenu.orElse(regionMenu)
}

object ContestFilesView {

  /** Matching files' tabs of tiles ([[RoundReviewController.Tabs]] but the Disqualified one): those with batches. */
  val TileTabs: Seq[String] = Seq(RoundImageJdbc.Status.In, RoundImageJdbc.Status.Deleted)

  /** A page id no file has, which [[ContestFilesView.atUrlTemplate]] replaces. */
  private val NoFile = 987654321987L
}

/** A list's files by the Votes menu's choices (navbar.scala.html votesMenu): what each choice
  * would list ([[count]]), and whether its juror has files in the round ([[hasFiles]]: the
  * juror's menu and order menu show only then).
  */
final class RateDistribution private (counts: VoteFilter => Int, val hasFiles: Boolean) {

  /** From the files per rate (all regions; [[RateDistribution.fromRates]]): a file with any
    * rate counted, also as 0, is the juror's.
    */
  def this(rateMap: Map[Int, Int]) = this(RateDistribution.fromRates(rateMap), rateMap.nonEmpty)

  /** The files the choice would list. */
  def count(filter: VoteFilter): Int = counts(filter)

  def unrated: Int = count(VoteFilter.Unrated)

  def selected: Int = count(VoteFilter.Rate(1))

  def rejected: Int = count(VoteFilter.Rate(-1))

  def all: Int = count(VoteFilter.All)

  def rated: Int = count(VoteFilter.Rated)
}

object RateDistribution {

  /** No counts: all the jurors' votes, or a page without a round's list. */
  val empty: RateDistribution = new RateDistribution(Map.empty[Int, Int])

  /** The choices' counts from the files per rate: rated is every file not unrated. */
  def fromRates(rateMap: Map[Int, Int])(filter: VoteFilter): Int = filter match {
    case VoteFilter.All     => rateMap.values.sum
    case VoteFilter.Unrated => rateMap.getOrElse(0, 0)
    case VoteFilter.Rated   => rateMap.values.sum - rateMap.getOrElse(0, 0)
    case VoteFilter.Rate(n) => rateMap.getOrElse(n, 0)
  }

  /** A juror's counts in the list's region (all of them for None), each choice counting what it
    * opens there (D8 of the navigation proposal v3: a choice keeps the region), as the pager's
    * total ([[JurorCounts.total]]): no query of its own. The juror has files if they have any in
    * the round, in any region.
    */
  def of(counts: JurorCounts, region: Option[String]): RateDistribution =
    new RateDistribution(counts.total(_, region), counts.byRegionRate.nonEmpty)

  /** Each choice's count read on its own (a round of sub-regions in one of them, whose juror
    * counts are by top-level region: one count per choice, [[RoundList.count]]); a choice not
    * given counts 0.
    */
  def ofChoices(counts: Map[VoteFilter, Int], hasFiles: Boolean): RateDistribution =
    new RateDistribution(counts.getOrElse(_, 0), hasFiles)
}
