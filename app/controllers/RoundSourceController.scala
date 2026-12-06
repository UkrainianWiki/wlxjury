package controllers

import db.scalikejdbc.{Round, RoundImageJdbc, User}
import modules.BlockingExecutionContext
import org.apache.pekko.stream.scaladsl.Source
import play.api.mvc.{ControllerComponents, EssentialAction, RequestHeader}
import services.distribution.RoundSourceSnapshot

import javax.inject.Inject
import scala.concurrent.Future

/** A round's list source: its line report as CSV ([[report]]) and the round's entries as CSV ([[entries]]). A list
  * version's lines are shown on Matching files' lines tab (design D, step 4, part 3:
  * [[RoundReviewController.files]] with `tab=lines`; the page of its own, `/admin/rounds/source/{id}`, is
  * [[RetiredRoundPages.sourceLines]] now). Who sees a version ([[RoundSourceController.visibleList]]): the round's
  * contest's admins and organizers, as its review page; a source preview's proposed version (R2b PR 2, V120) with its
  * preview page's visibility ([[RoundSourcePreviewController.page]]): besides those roles, only a viewer who sees other
  * jurors' votes in the round ([[services.GalleryService.othersVotesVisible]]: not a juror of the open round); anyone
  * else gets the same 404 as for a version that doesn't exist, so the downloads tell nobody else whether it does.
  *
  * Why a file is not eligible (V124) is shown to every viewer, but a conflict of interest (its author is one of the
  * contest's people) only to those who may see the round's conflicts ([[RoundSourceController.showsCoi]]); the others
  * see "Not eligible".
  */
class RoundSourceController @Inject() (cc: ControllerComponents, blocking: BlockingExecutionContext)
    extends Secured(cc) with play.api.i18n.I18nSupport {

  import RoundSourceController.{showsCoi, visibleList, visibleRound}

  private def notFound(user: User)(implicit request: RequestHeader) =
    NotFound(views.html.errorPage(Some(user), "error.title", "error.not.found")(request2Messages(request), request))

  /** The list version's line report as CSV (R6a): each line's number, its file name and the `file_id` it
    * gave as entered, its outcome and status (codes, and the status in the viewer's language, with why a file is not
    * eligible as the page shows it, V124), and the
    * title and page id it was resolved to. For those who see the list's lines ([[RoundSourceController.visibleList]]); a download,
    * never switching the session's contest.
    */
  def report(id: Long): EssentialAction = noStore(withAuthOn(blocking)(
    rolePermission(Secured.ViewerRoles, derived = true)) { sessionUser => implicit request =>
    visibleList(sessionUser, id) match {
      case None => notFound(sessionUser)
      case Some((round, _, user)) =>
        val messages = request2Messages(request)
        val showCoi = showsCoi(user, round)
        // a list of up to RoundSourceSnapshot.MaxLines lines: read Csv.Chunk lines at a time as they are sent
        val rows = Source.unfoldAsync(Option(0)) {
          case None => Future.successful(None)
          case Some(after) => Future {
            val window = RoundSourceSnapshot.linesAfter(id, after, Csv.Chunk)
            Some((Option.when(window.size == Csv.Chunk)(window.last.number), window))
          }(blocking)
        }.mapConcat(_.map { line =>
          // the file_id as given, also one that is no page id (`badid`)
          Seq(line.number, line.name, line.givenIdText, line.outcome, line.status,
            messages(line.statusKeyFor(showCoi)), line.file.fold("")(_.title), line.file.map(_.pageId).orElse(
              Option.when(line.shownOutcome == RoundSourceSnapshot.Mismatch)(line.pageId).flatten).fold("")(_.toString))
        })
        Csv.uploadDownload(Source.single(Csv.addBom(Seq(RoundSourceController.ReportHeader)).head) ++ rows,
          s"WLXJury_round_${round.getId}_list_$id")
    }
  })

  /** A round's entries as CSV (R6a): every file it has (in it, deleted on Commons, disqualified) by its
    * stable Commons page id, with its title, a `filename` and `file_id` (so the file can be uploaded as a
    * round's file list), how it was added and by which job, the round's source (its version and mode, a
    * list's line and the file's eligibility there) and its disqualification (status, reason code, time). No
    * vote-derived column: the review page's visibility (its contest's admins and organizers, root); anyone
    * else gets a 404, as for a round that doesn't exist. Streamed in windows of [[Csv.Chunk]] files.
    */
  def entries(roundId: Long): EssentialAction = noStore(withAuthOn(blocking)(
    rolePermission(Secured.ViewerRoles, derived = true)) { sessionUser => implicit request =>
    Round.findById(roundId).flatMap(visibleRound(sessionUser, _)) match {
      case None => notFound(sessionUser)
      // its files being searched (a fill or a re-apply running): the export would hold the files of before, or none;
      // refused until the search ends (the maintainer, 2026-12-02; the review page offers no link then)
      case Some((round, user)) if services.distribution.RoundStartBlock.of(round).contains(services.distribution.RoundStartBlock.Selecting) =>
        Conflict(views.html.errorPage(Some(user), "error.title", RoundSourceController.EntriesSearchingKey)(
          request2Messages(request), request))
      case Some((round, _)) =>
        val source = RoundSourceSnapshot.summariesFor(Seq(round)).get(round.getId)
        // the version the round shows: its last one read while a newer Commons category reading isn't (R6b)
        val version = source.flatMap(s => s.shownId.orElse(s.id))
        val mode = source.flatMap(_.mode).getOrElse("")
        // a list's version, or a Commons category's (R6b): its lines and dispositions
        val listVersion = version.filter(_ => source.flatMap(_.mode).exists(RoundSourceSnapshot.Checked))
        val lineOf = listVersion.fold(Map.empty[Long, Int])(RoundSourceSnapshot.lineOfFiles)
        val rows = Source.unfoldAsync(Option(0L)) {
          case None => Future.successful(None)
          case Some(after) => Future {
            val window = RoundImageJdbc.entries(round.getId, listVersion, after, Csv.Chunk)
            Some((Option.when(window.size == Csv.Chunk)(window.last.pageId), window))
          }(blocking)
        }.mapConcat(_.map { e =>
          Seq(e.title.stripPrefix("File:"), e.pageId, e.title, e.status, e.addedHow, e.addedByJob.fold("")(_.toString),
            e.addedAt.fold("")(_.toString), version.fold("")(_.toString), mode, lineOf.get(e.pageId).fold("")(_.toString),
            e.listDisposition.getOrElse(""), e.dqCode.getOrElse(""), e.dqAt.fold("")(_.toString))
        })
        Csv.uploadDownload(Source.single(Csv.addBom(Seq(RoundSourceController.EntriesHeader)).head) ++ rows,
          s"WLXJury_round_${round.getId}_entries")
    }
  })
}

object RoundSourceController {

  /** The list version `id` with its round, its preview job if it is a source preview's proposed version (V120),
    * and the user as a member of the round's contest, if they may see it (the review page's roles there; a
    * proposed version as its preview page: also seeing other jurors' votes in the round); anyone else is
    * logged as denied and gets None, as for a version that doesn't exist. The line report's check, and that of the
    * retired page's address ([[RetiredRoundPages.sourceLines]]).
    */
  def visibleList(sessionUser: User, id: Long)(implicit request: RequestHeader): Option[(Round, Option[Long], User)] =
    RoundSourceSnapshot.listRound(id)
      .flatMap { case (roundId, contestId, previewJob) =>
        Round.findById(roundId).filter(_.contestId == contestId).map(_ -> previewJob) }
      .flatMap { case (round, previewJob) =>
        // a preview's proposed list: as its preview page (CLAUDE.md "own votes")
        visibleRound(sessionUser, round, extra = user => previewJob.isEmpty || proposedVisible(user, round))
          .map { case (r, user) => (r, previewJob, user) }
      }

  /** The round with the user as a member of its contest, if they may see its review page (and pass `extra`);
    * else logged as a denial (security.authz) and None.
    */
  def visibleRound(sessionUser: User, round: Round, extra: User => Boolean = _ => true)(implicit
      request: RequestHeader): Option[(Round, User)] = {
    val user = Secured.inContest(sessionUser, round.contestId)
    val allowed = Secured.ContestPermission(RoundReviewController.ViewRoles, Some(round.contestId))(user) && extra(user)
    if (!allowed) Secured.logDenial(sessionUser, request, Secured.Denial.round(round, RoundReviewController.ViewRoles))
    Option.when(allowed)(round -> user)
  }

  /** Whether `user` (in the round's contest) may see a source preview's proposed list of the round: as its preview page,
    * only one who sees other jurors' votes in it ([[services.GalleryService.othersVotesVisible]]; CLAUDE.md "own
    * votes").
    */
  def proposedVisible(user: User, round: Round): Boolean = services.GalleryService.othersVotesVisible(user, round)

  /** The viewer (as a member of the round's contest) may be shown a conflict-of-interest reason: they may see the round's
    * conflicts of interest ([[User.canViewRoundConflicts]], the check of the links to Matching files' Disqualified tab,
    * which `RoundReviewController.mayOpen` gates and a spec holds equal to it). Today everyone who may open the lines
    * may; the check keeps the two apart should either change.
    */
  def showsCoi(user: User, round: Round): Boolean = user.canViewRoundConflicts(round.contestId)

  /** The files' CSV asked for while the round's files are being searched ([[entries]]). */
  val EntriesSearchingKey = "round.entries.searching"

  /** The line report's header (R6a), in English as the other exports' are. */
  val ReportHeader: Seq[String] =
    Seq("line", "input", "file_id_given", "outcome", "status", "status_text", "resolved_title", "resolved_page_id")

  /** The entries export's header (R6a): `filename` and `file_id` first, so it can be uploaded as a list. */
  val EntriesHeader: Seq[String] = Seq("filename", "file_id", "title", "status", "added_how", "added_by_job",
    "added_at_utc", "source_version", "source_mode", "list_line", "list_status", "dq_reason", "dq_at_utc")

  /** The round form's body, with a list at its limits (a Cyrillic name is six bytes a letter when
    * URL-encoded) and its other fields: the round's save and the cut list take this much rather than
    * Play's 100 KB.
    */
  val MaxFormBytes: Long = 2L * 1024 * 1024

  /** A checked file's thumbnail, from its checked information: Commons' upload host only. */
  def thumbnail(file: RoundSourceSnapshot.File): Option[String] = {
    val image = file.checked
    image.url.filter(_.startsWith("https://upload.wikimedia.org/wikipedia/commons/"))
      .filter(_ => image.width > 0 && image.height > 0)
      .map(u => Global.resizeTo(org.intracer.wmua.Image(file.pageId, file.title, Some(u), width = image.width,
        height = image.height), 120))
  }
}
