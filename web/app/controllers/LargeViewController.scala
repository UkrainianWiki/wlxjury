package controllers

import db.scalikejdbc.{ContestJuryJdbc, MonumentJdbc, Round, RoundCriterion, RoundUser, TxRunner, User, VoteJdbc}
import modules.RequestTiming
import modules.VoteExecutionContext
import play.api.Configuration
import play.api.i18n.I18nSupport
import play.api.mvc.Results
import play.api.mvc.{AnyContent, ControllerComponents, EssentialAction, Request, Result}
import scalikejdbc.DBSession
import services.GalleryService
import services.imports.StoredAuthors
import services.regions.RegionScheme
import ua.org.wikimedia.wlx.jury._

import javax.inject.Inject

class LargeViewController @Inject() (
    cc: ControllerComponents,
    galleryService: GalleryService,
    votes: VoteExecutionContext,
    tx: TxRunner,
    config: Configuration = Configuration.empty
) extends SecuredController(cc)
    with I18nSupport {

  /** The large view for all the jurors from `round_image`'s counts (`roundImage.read`, P2b). */
  private val countsRead = config.getOptional[Boolean]("roundImage.read").getOrElse(false)

  import play.api.libs.json._

  implicit val voteWrites: OWrites[Vote] = Json.writes[Vote]
  implicit val imageWrites: OWrites[Image] = Json.writes[Image]

  /** The votes keep their JSON name, "selection", from before the rename to `votes`. */
  implicit val iwrWrites: OWrites[ImageWithRating] =
    Json.writes[ImageWithRating].transform { (o: JsObject) =>
      JsObject(o.fields.map { case ("votes", v) => "selection" -> v; case f => f })
    }

  /** A round's file in the large view; never cached, as it shows votes ([[noStore]]). */
  def large(asUserId: Long, pageId: Long, region: String = "all", roundId: Long): EssentialAction =
    noStore(withAuth(rolePermission(Secured.ViewerRoles, derived = true)) { sessionUser => implicit request =>
      // one read: the round (the user's first open one for round 0), then the view's ([[show]]); the page drawn after
      tx.read { implicit s =>
        val maybeRound =
          if (roundId == 0) JurorContests.firstOpenRound(sessionUser)
          else Round.findById(roundId)
        // a round of another of the user's contests opens in that contest
        val user = maybeRound.fold(sessionUser)(r => Secured.inContest(sessionUser, r.contestId))
        val shown = show(pageId, user, asUserId, region, roundId, maybeRound)
        () => Secured.switchingContest(sessionUser, user)(shown())
      }()
    })

  def largeCurrentUser(pageId: Long, region: String = "all"): EssentialAction =
    noStore(withAuth(rolePermission(Secured.ViewerRoles, derived = true)) { sessionUser => implicit request =>
      // as round 0 in [[large]]: the juror's open round, in another of their contests if need be; one read
      tx.read { implicit s =>
        val maybeRound = JurorContests.firstOpenRound(sessionUser)
        val user = maybeRound.fold(sessionUser)(r => Secured.inContest(sessionUser, r.contestId))
        val shown = show(pageId, user, user.getId, region, 0, maybeRound)
        () => Secured.switchingContest(sessionUser, user)(shown())
      }()
    })

  /** A vote in the large view, going on in its list ([[RoundList.voteUrl]]): to the file after
    * this one (before the vote), or the one before at the list's end; to the same file in a
    * round with criteria.
    */
  def rateByPageId(
      roundId: Long,
      pageId: Long,
      select: Int,
      region: String = "all",
      criteria: Option[Long] = None
  ): EssentialAction =
    // only a juror of the round's contest votes (Secured.VotePermission), by the buttons, the
    // keys or a criterion's rate: an organizer, admin or root without that role is a 403 page. On the votes' own
    // dispatcher (modules.VoteExecutionContext): the vote's gate may wait (Round.VoteGateWait at most) for a
    // structural writer of the round
    withAuthOn(votes)(Secured.VotePermission(roundId)) { user => implicit request =>
      // the rating the page showed (its vote form's field, large/main_large): None without the field, Some(None) for a
      // value that is no rating
      val pageRates = LargeViewController.pageRates(request).map(_.toOption.filter(Round.ratesById.contains))
      // one read before the vote: the round, whether it is open to its jurors and the juror not stopped on it (P6), the
      // juror's list the vote is cast in and, when the vote goes ahead, the file's place and where the vote goes on to,
      // before the vote changes the list, and a criterion's vote's row (the juror's own vote of the file in the round).
      // Not open: as a stopped round, to the first page of that list (its tab, order and monument kept), whose page
      // says the round is closed
      val checked: Either[String, (Round, RoundList, Option[Neighbourhood], Option[Vote])] = tx.read { implicit s =>
        val maybeRound = Round.findById(roundId)
        maybeRound.filter(_.openToJurors).filterNot(_ => RoundUser.isStopped(roundId, user.getId)) match {
          case None =>
            Left(maybeRound.fold(routes.GalleryController.list(user.getId, 1, region, roundId).url)(round =>
              RoundList.of(round, user, user.getId, region, GalleryView.of(request)).pageUrl(1)))
          case Some(round) =>
            val list = RoundList.of(round, user, user.getId, region, GalleryView.of(request))
            val goesAhead = pageRates.exists(_.contains(round.rates.id)) && round.acceptsRate(select) &&
              criteria.isDefined == round.hasCriteria
            Right((round, list, if (goesAhead) list.around(pageId) else None,
              if (goesAhead && criteria.isDefined) VoteJdbc.findBy(pageId, user.getId, round.getId) else None))
        }
      }
      checked.fold(
        url => Redirect(url),
        { case (round, list, hood, criterionVote) =>
          pageRates match {
            // no field: a page opened before the pages sent the rating, always refused, nothing stored (the maintainer's
            // decision of 2026-12-05: no read of the round's change log on the vote path). The same file again, rendered
            // by this build (its form has the field, its controls the round's rating now), saying that the page was out
            // of date, not that the rating changed, which it may not have; before its rate is judged by the round's
            // rating
            case None =>
              LargeViewController.outdated(list, pageId)
            // a value that is no rating, a bad request
            case Some(None) =>
              BadRequest(views.html.errorPage(Some(user), "error.title", "error.bad.request"))
            // another rating than the round's now (its vote type or highest rate changed since the page): the same file
            // again, with the new rating's controls, saying so; refused at once, before its rate is judged by the new
            // rating. The check that counts is the gate's, under the round's lock (below)
            case Some(Some(id)) if id != round.rates.id =>
              LargeViewController.ratingChanged(list, pageId)
            // a rate the round doesn't take (the stars and keys give none), or a vote the round
            // doesn't take: a criteria round's votes are per criterion (a vote of the file's own
            // rate would overwrite the sum of its criteria), another round's are of the file: a page
            // saying so
            case Some(Some(_)) if !round.acceptsRate(select) || criteria.isDefined != round.hasCriteria =>
              BadRequest(views.html.errorPage(Some(user), "error.title", "vote.error.invalid.rate"))
            case Some(Some(shown)) =>
              // the juror's own vote of the file in the round, or of one of the round's criteria; a
              // file the juror has no vote for in the round, or a criterion the round hasn't,
              // changes nothing and is a 404
              // the number of the round's criteria voted in (read with the vote), 0 for a plain vote. The vote checks the
              // round again in its own transaction, share-locked (the airtight pause, Round.voteGate): a round paused or
              // closed since the check above is Left, nothing written
              val gated: Either[Round.VoteGate, Option[Int]] = criteria match {
                case None =>
                  VoteJdbc.rateIfOpen(pageId = pageId, juryId = user.getId, roundId = round.getId, rate = select,
                    shown = shown)
                    .map(n => Option.when(n > 0)(0))
                case Some(criterion) =>
                  criterionVote.fold[Either[Round.VoteGate, Option[Int]]](Right(None))(vote =>
                    CriteriaRate.rateCriterionIfOpen(round.getId, vote.getId, criterion, rate = select, shown = shown))
              }
              val voted = gated.toOption.flatten

              // held longer than the gate waits (Busy): the same file again, to vote once more; paused or closed
              // meanwhile, or the juror stopped on the round since the check above: the list's first page, whose page
              // says so (as a closed round above)
              if (gated == Left(Round.VoteGate.Busy))
                Redirect(list.largeUrl(pageId)).flashing(LargeViewController.VoteBusy -> "1")
              // the round's rating changed since the page, read under the round's lock: as the check above
              else if (gated == Left(Round.VoteGate.RatingChanged)) LargeViewController.ratingChanged(list, pageId)
              // (whether the juror is stopped: a read of its own, it must follow the vote's transaction)
              else if (gated.isLeft || (voted.isEmpty && tx.read(implicit s => RoundUser.isStopped(roundId, user.getId))))
                Redirect(list.pageUrl(1))
              // a file not the juror's in the round (disqualified, reassigned or removed since the page was loaded, or
              // never theirs: the same answer, nothing revealed): a 404 saying what the gallery's vote says, with the way
              // back to their files of the round
              else if (voted.isEmpty)
                NotFound(views.html.errorPage(Some(user), "error.title", LargeViewController.NotAssignedKey,
                  back = Some(list.pageUrl(1)), backKey = LargeViewController.NotAssignedBackKey))
              else {
                // the file itself in a round of several criteria, voted for one by one; else, a
                // round of one criterion too (its vote rates the file, as a rated round's), the next
                // file, saying so if the vote moved the file out of the list; the list's first page
                // if it has no other
                val stays = voted.exists(_ > 1)
                val next = hood.flatMap(h => if (stays) Some(h.file) else h.next)
                // a read of its own: it must follow the vote's commit, to see the file's new place
                val moved = hood.filter(_ => !stays).flatMap(h =>
                  tx.read(implicit s => list.voteMoved(pageId, h.position, select)))
                Redirect(next.fold(list.pageUrl(1))(file => list.largeUrl(file.pageId))).flashing(
                  moved.map(_.flash).toSeq: _*)
              }
          }
        }
      )
    }

  /** The large view of a round's file, by the round gallery's rules: the round must exist
    * ([[GalleryController.listGeneric]]'s pages if not), the user may view it
    * ([[GalleryService.mayViewRound]]) and with `asUserId`'s votes ([[GalleryService.viewAs]]). Read in the action's
    * read (`session`): the viewer's checks first, the file's page once they allow it; drawn by the function returned,
    * after the read.
    */
  def show(
      pageId: Long,
      user: User,
      asUserId: Long,
      region: String,
      roundId: Long,
      maybeRound: Option[Round]
  )(implicit request: Request[Any], session: DBSession): () => Result =
    maybeRound match {
      case None =>
        // no such round, or no active one: a page saying so, not a server error (the "no round" page's facts read
        // here, for the page whatever the format asked)
        val noRound = Option.when(roundId == 0)(JurorContests.noRoundPageOf(user))
        () =>
          render {
            case Accepts.Html() =>
              noRound.fold(NotFound(views.html.errorPage(Some(user), "error.title", "error.round.not.found")))(_())
            case Accepts.Json() =>
              Secured.jsonError(NOT_FOUND, if (roundId == 0) "no_round" else "round_not_found", Some(user))
          }
      case Some(round) =>
        // the rounds listed beside it, the viewer's checks, in their order (the refusal, the pause, whose votes they
        // may view), and once they allow it the file in its list with what its page shows
        val rounds = galleryService.viewerRounds(user, round)
        locally {
          val refusal = galleryService.refusal(user, Some(round), round.contestId, rounds)
          lazy val paused = galleryService.pausedFor(user, round)
          lazy val viewAs = galleryService.viewAs(user, round, asUserId)
          refusal match {
            // its juror on a round stopped, still being distributed, or with the juror stopped on
            // it: a state, not a denial (DG7)
            case Some(state: GalleryService.RoundState) =>
              () =>
                render {
                  case Accepts.Html() => roundStateResult(user, round, state, rounds, json = false)
                  case Accepts.Json() => roundStateResult(user, round, state, rounds, json = true)
                }
            case Some(_) =>
              () => {
                val denial = Secured.Denial.round(round, Secured.ViewerRoles)
                render {
                  case Accepts.Html() => onUnAuthorized(user, request, denial)
                  case Accepts.Json() => onUnAuthorizedJson(user, request, denial)
                }
              }
            case None if paused =>
              // its juror while a job moves the round's files: a state, not a denial (no authz line)
              () =>
                render {
                  case Accepts.Html() => Ok(views.html.roundPaused(user, round, rounds, request.uri))
                  case Accepts.Json() => Conflict(Json.obj("error" -> "round_paused"))
                }
            // a juror's votes are their own: another's, or all together, for the organisers
            case None if viewAs != GalleryService.ViewAs.Allowed =>
              val refused = viewAs
              () =>
                render {
                  case Accepts.Html() => viewAsRefused(user, round, refused, json = false)
                  case Accepts.Json() => viewAsRefused(user, round, refused, json = true)
                }
            case None =>
              // the file in its list, with the files around it; a file not in the viewer's round (or region), the
              // list's first page
              val list = RoundList.of(round, user, asUserId, region, GalleryView.of(request)).withCountsRead(countsRead)
                .withThumbSizes
              list.around(pageId).fold[() => Result](() => Redirect(list.pageUrl(1)))(
                showFile(_, user, list))
          }
        }
    }

  /** The large view of the file (`hood`), read in the action's read (`session`): what its page shows read now, the
    * page drawn by the function returned, after the read.
    */
  private def showFile(hood: Neighbourhood, user: User, viewed: RoundList)(
      implicit
      request: Request[Any],
      session: DBSession): () => Result = {
    val asUserId = viewed.asUserId
    val pageId = hood.file.pageId
    val roundCriteria = if (viewed.round.hasCriteria) RoundCriterion.ofRound(viewed.round.getId) else Nil
    // whether the viewer sees every juror's vote on the file (the conflict-of-interest rule)
    val others = GalleryService.othersVotesVisible(user, viewed.round)
    // a criteria round's results are drawn per criterion (Round.perCriterion)
    val list = if (roundCriteria.isEmpty) viewed
    else viewed.withRound(viewed.round.copy(criteriaCount = roundCriteria.size, criterionIds = roundCriteria.map(_.id)))
    val round = list.round

    // the round's criteria in their order (also when it is the current round, roundId 0), in
    // stored units: each with the viewed juror's rate (0 without one: rates are written by
    // votes; none without a vote), or for all the jurors together (only organisers view them,
    // GalleryService.viewAs) each one's average over the votes rated in every criterion, 0
    // for none (C3). The viewed juror's vote is the file's row in their list (`hood`, read in this read: a juror's
    // list reads their votes whole), so the controls are of the file shown
    val criteria: Seq[(Criterion, Double)] =
      if (roundCriteria.isEmpty) Nil
      else if (asUserId == 0) {
        val averages = CriteriaRate.averages(round.getId, Seq(pageId)).getOrElse(pageId, Map.empty)
        roundCriteria.map(c => c -> averages.get(c.id).fold(0.0)(_.toDouble))
      } else hood.file.votes.find(_.juryId == asUserId).fold(Seq.empty[(Criterion, Double)]) { vote =>
        val rates = CriteriaRate.getRates(vote.getId).map(c => c.criterionId -> c.rate).toMap
        roundCriteria.map(c => c -> rates.getOrElse(c.id, 0).toDouble)
      }

    // every juror's vote on the file: not for a juror of the round (the conflict-of-interest rule)
    val votes = if (others) VoteJdbc.byRoundAndImageWithJury(round.getId, pageId) else Seq.empty
    // each juror's rates of the criteria, for the organisers' list of the file's votes
    val fileRates = if (roundCriteria.isEmpty || votes.isEmpty) Map.empty[Long, Map[Long, Int]]
    else CriteriaRate.ratesOfFile(round.getId, pageId)

    val monument = hood.file.image.monumentId.filter(_.trim.nonEmpty).flatMap(MonumentJdbc.find(_))
    // the card names a nomination's own monument after it (RegionScheme.monumentRegion)
    val regions = monument.flatMap(_ => ContestJuryJdbc.findById(round.contestId)).map(RegionScheme.of)
    // the monument's files in this list, from the file's monument id even without a monument row
    // (decision 1 = A of the round filters proposal): the card's line into the list filtered by it
    val monumentLine = list.monumentLine(hood.file)

    val comments = LargeViewController.visibleComments(list,
      CommentJdbc.findBySubjectAndContest(pageId, round.contestId))
    // the comments of the files the strip shows, for their badges (one grouped query)
    val commentCounts = CommentJdbc.countsByRoom(round.contestId, hood.following.map(_.pageId),
      list.hiddenCommentRounds)
    // the strip's files deleted on Commons, whose thumbnails take the legacy scheme (RoundList.thumbSizesOf)
    val shownList = list.withDeleted(hood.following.map(_.pageId))

    // the other rounds the comments were written in, for their badges (views.CommentRound), where the
    // viewer is shown them (LargeViewController.showsCommentRounds)
    val otherRounds =
      if (!LargeViewController.showsCommentRounds(user, round)) Nil
      else comments.map(_.roundId).filter(_ != round.getId).distinct
    val commentRounds =
      if (otherRounds.isEmpty) Map.empty[Long, Round]
      else Round.findByIds(round.contestId, otherRounds).map(r => r.getId -> r).toMap

    () => {
      val jurorCriteria = JurorCriteria(roundCriteria, fileRates)

      render {
        case Accepts.Html() =>
          Ok(
            RequestTiming.render(
              views.html.large.large(
                user,
                shownList,
                hood,
                monument,
                comments,
                votes,
                criteria,
                jurorCriteria,
                commentCounts,
                commentRounds,
                LargeViewController.showsCommentRounds(user, round),
                monumentLine,
                regions
              )
            )
          )
        case Accepts.Json() =>
          // nothing in the app reads this JSON (no page script requests it); it follows the
          // page's rules: the votes as viewAs allows, authors (and the descriptions, which may
          // name them) only to those the page shows authors to (large.scala.html's authorInfo,
          // secure-coding.md §22), absent otherwise; the author as the page shows it, an account
          // (StoredAuthors.shown), never an older import's wikitext
          val showAuthor = user.canViewOrgInfo(round)
          Ok(
            Json.toJson(
              hood.files.map { file =>
                val image =
                  if (showAuthor) file.image.copy(author = StoredAuthors.shown(file.image.author))
                  else file.image.copy(author = None, description = None)
                file.copy(image = image, votes = file.votes.map(_.copy(createdAt = None)))
              }
            )
          )
      }
    }
  }
}

object LargeViewController {

  /** A vote not saved because its round was held longer than the gate waits ([[db.scalikejdbc.Round.VoteGate.Busy]]):
    * the flash of the same file's large view, saying so ([[views.html.large.voteMoved]]), so that the juror votes again.
    */
  val VoteBusy = "voteBusy"

  /** A vote not saved because the round's rating is no longer the one its page showed
    * ([[db.scalikejdbc.Round.VoteGate.RatingChanged]]): the flash of the same file's large view, saying what the
    * rating is now ([[views.html.large.voteMoved]]), so that the juror votes again on the new controls.
    */
  val VoteRatingChanged = "voteRatingChanged"

  /** A vote not saved because its form named no rating (a page opened before the pages sent it, the maintainer's
    * decision of 2026-12-05): the flash of the same file's large view, rendered by this build, saying that the page was
    * out of date ([[views.html.large.voteMoved]]), so that the juror votes again. It never says that the rating changed,
    * which it may not have.
    */
  val VoteOutdated = "voteOutdated"

  /** A vote refused for the round's new rating: the same file's large view in the list, saying so. */
  private def ratingChanged(list: RoundList, pageId: Long): Result =
    Results.Redirect(list.largeUrl(pageId)).flashing(VoteRatingChanged -> "1")

  /** A vote refused for a form that named no rating: the same file's large view in the list, saying the page was out
    * of date ([[VoteOutdated]]).
    */
  private def outdated(list: RoundList, pageId: Long): Result =
    Results.Redirect(list.largeUrl(pageId)).flashing(VoteOutdated -> "1")

  /** The vote form's field naming the rating its page showed: the round's rates id, compared under the vote's gate
    * ([[db.scalikejdbc.Round.voteGate]]).
    */
  val RatesField = "rates"

  /** A vote on a file that is not the juror's in the round: the 404 page's words and its link back to their files. */
  val NotAssignedKey = "vote.error.not.found.page"
  val NotAssignedBackKey = "vote.error.not.found.back"

  /** The rates id the vote's page posted (large/main_large's vote form): None without the field (a page from before
    * it, refused: [[VoteOutdated]]); Left for a value that is not a number.
    */
  def pageRates(request: Request[AnyContent]): Option[Either[String, Int]] =
    request.body.asFormUrlEncoded.flatMap(_.get(RatesField)).flatMap(_.headOption)
      .map(v => v.trim.toIntOption.toRight(v))

  /** Whether the large view names the round a comment from another round of the contest was
    * written in (its badge): only to those who see the round's organiser info (admins,
    * organizers, root; [[User.canViewOrgInfo]]), the maintainer's decision of 2026-11-13. A juror
    * would otherwise learn of rounds they aren't in and of the file's way through them, which
    * round lineage keeps from jurors (decision 11). Jurors see the comment itself.
    */
  def showsCommentRounds(user: User, round: Round): Boolean = user.canViewOrgInfo(round)

  /** A file's comments in the contest as the viewer of the round's large view sees them: all of
    * them for its staff; for a juror, not those written in a round not yet distributed (its
    * review, P3, where its staff comment), which they see once it is distributed, as any of its
    * comments: the list's [[RoundList.hiddenCommentRounds]], as every comment read of the list.
    */
  def visibleComments(list: RoundList, comments: Seq[Comment]): Seq[Comment] =
    if (list.hiddenCommentRounds.isEmpty) comments
    else {
      val hidden = list.hiddenCommentRounds.toSet
      comments.filterNot(c => hidden.contains(c.roundId))
    }
}
