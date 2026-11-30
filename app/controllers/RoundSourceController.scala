package controllers

import db.scalikejdbc.Round
import modules.BlockingExecutionContext
import play.api.mvc.{ControllerComponents, EssentialAction}
import services.distribution.RoundSourceSnapshot

import javax.inject.Inject

/** A round's list source, read only (decided 2026-11-29: checked in step 2 of the round's setup): its
  * lines, each with what the round's fill found for it, the file it names with the information Commons
  * gave then, and whether the round's rules took that file. Paged; all lines, or those of one status.
  * For the round's contest's admins and organizers, as its review page; anyone else gets the same 404
  * as for a version that doesn't exist, so the page tells nobody else whether it does.
  *
  * A source preview's proposed version (R2b PR 2, V120) is shown with its preview page's visibility
  * ([[RoundSourcePreviewController.page]]): besides those roles, only to a viewer who sees other jurors' votes
  * in the round ([[services.GalleryService.othersVotesVisible]]: not a juror of the open round), the same 404
  * otherwise; its page links back to the preview.
  */
class RoundSourceController @Inject() (cc: ControllerComponents, blocking: BlockingExecutionContext)
    extends Secured(cc) with play.api.i18n.I18nSupport {

  // any signed-in member reaches the action, so that the contest's check below answers everyone else alike
  def browse(id: Long, page: Int, show: String): EssentialAction = noStore(withAuthOn(blocking)(
    rolePermission(Secured.ViewerRoles, derived = true)) { sessionUser => implicit request =>
    val found = RoundSourceSnapshot.listRound(id)
      .flatMap { case (roundId, contestId, previewJob) =>
        Round.findById(roundId).filter(_.contestId == contestId).map(round => (round, previewJob)) }
      .map { case (round, previewJob) => (round, previewJob, Secured.inContest(sessionUser, round.contestId)) }
    val visible = found.filter { case (round, previewJob, user) =>
      val allowed = contestPermission(RoundReviewController.ViewRoles, Some(round.contestId))(user) &&
        // a preview's proposed list: as its preview page (CLAUDE.md "own votes")
        (previewJob.isEmpty || services.GalleryService.othersVotesVisible(user, round))
      // logged as any denial (security.authz), answered as a missing version
      if (!allowed) Secured.logDenial(sessionUser, request, Secured.Denial.round(round, RoundReviewController.ViewRoles))
      allowed
    }
    visible match {
      case None => NotFound(views.html.errorPage(Some(sessionUser), "error.title", "error.not.found"))
      case Some((round, previewJob, user)) =>
        val filter = RoundSourceSnapshot.Show.Values.find(_ == show).getOrElse(RoundSourceSnapshot.Show.All)
        val count = RoundSourceSnapshot.lineCount(id, filter)
        val last = math.max(1, (count + Pager.pageSize - 1) / Pager.pageSize)
        val pager = Pager(math.min(math.max(1, page), last), count)
        val lines = RoundSourceSnapshot.linesPage(id, filter, pager.pageSize, pager.offset)
        // the round's current version, or the proposed one itself (never current)
        val summary =
          if (previewJob.isDefined) RoundSourceSnapshot.summaryOf(id)
          else RoundSourceSnapshot.summaries(Seq(round.getId)).get(round.getId).filter(_.id.contains(id))
        Secured.switchingContest(sessionUser, user)(
          Ok(views.html.roundSource(user, round, id, pager, lines, filter, summary, previewJob)))
    }
  })
}

object RoundSourceController {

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
