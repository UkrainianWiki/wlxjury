package controllers

import db.scalikejdbc.Round
import modules.BlockingExecutionContext
import play.api.libs.json.Json
import play.api.mvc.{ControllerComponents, EssentialAction}
import scalikejdbc._
import services.distribution.RoundSourceSnapshot

import javax.inject.Inject

/** A round's list source, read only (decided 2026-11-29: checked in step 2 of the round's setup): its
  * lines, each with what the round's fill found for it, the file it names with the information Commons
  * gave then, and whether the round's rules took that file. Paged; all lines, or those of one status.
  * For the round's contest's admins and organizers, as its review page (a juror gets the 403 page);
  * the round checked in its own contest ([[Secured.inContest]]), 404 if there is none.
  */
class RoundSourceController @Inject() (cc: ControllerComponents, blocking: BlockingExecutionContext)
    extends Secured(cc) with play.api.i18n.I18nSupport {

  import RoundSourceController._

  def browse(id: Long, page: Int, show: String): EssentialAction = noStore(withAuthOn(blocking)(
    rolePermission(RoundReviewController.ViewRoles, derived = true)) { sessionUser => implicit request =>
    val source = DB.readOnly { implicit s =>
      sql"SELECT round_id, contest_id FROM round_source WHERE id = $id AND mode = 'list'"
        .map(rs => rs.long(1) -> rs.long(2)).single()
    }
    source.flatMap { case (roundId, contestId) => Round.findById(roundId).filter(_.contestId == contestId) } match {
      case None => NotFound(views.html.errorPage(Some(sessionUser), "error.title", "error.not.found"))
      case Some(round) =>
        val user = Secured.inContest(sessionUser, round.contestId)
        if (!contestPermission(RoundReviewController.ViewRoles, Some(round.contestId))(user))
          onUnAuthorized(sessionUser, request, Secured.Denial.round(round, RoundReviewController.ViewRoles))
        else {
          val filter = Filters.find(_ == show).getOrElse(ShowAll)
          val where = filter match {
            case ShowEligible   => sqls"AND i.outcome IN ('found', 'renamed') AND f.disposition = 'eligible'"
            case ShowIneligible => sqls"AND i.outcome IN ('found', 'renamed') AND f.disposition = 'ineligible'"
            case ShowNotFound   => sqls"AND i.outcome IN (${RoundSourceSnapshot.NotFound})"
            case _          => sqls""
          }
          val join = sqls"""FROM round_source_input i LEFT JOIN round_source_file f
                            ON f.source_id = i.source_id AND f.page_id = i.page_id AND i.outcome IN ('found', 'renamed')"""
          val (pager, lines) = DB.readOnly { implicit s =>
            val count = sql"SELECT COUNT(*) $join WHERE i.source_id = $id $where".map(_.int(1)).single().getOrElse(0)
            val last = math.max(1, (count + Pager.pageSize - 1) / Pager.pageSize)
            val pager = Pager(math.min(math.max(1, page), last), count)
            val lines = sql"""SELECT i.line_number, i.submitted, i.outcome, i.page_id, f.checked_title, f.disposition,
                                     f.checked_info, f.local_info
                              $join WHERE i.source_id = $id $where
                              ORDER BY i.line_number LIMIT ${pager.pageSize} OFFSET ${pager.offset}"""
              .map(rs => line(rs)).list()
            (pager, lines)
          }
          val summary = RoundSourceSnapshot.summaries(Seq(round.getId)).get(round.getId).filter(_.id == id)
          Secured.switchingContest(sessionUser, user)(
            Ok(views.html.roundSource(user, round, id, pager, lines, filter, summary)))
        }
    }
  })

  /** A line of the page: its file's thumbnail from the checked information, and whether the shared file
    * information differed from it then.
    */
  private def line(rs: WrappedResultSet): Line = {
    val pageId = rs.longOpt(4)
    val file = for (id <- pageId; title <- rs.stringOpt(5); disposition <- rs.stringOpt(6)) yield {
      val info = Json.parse(rs.stringOpt(7).getOrElse("{}"))
      val url = (info \ "url").asOpt[String].filter(_.startsWith("https://upload.wikimedia.org/wikipedia/commons/"))
      val width = (info \ "width").asOpt[Int].getOrElse(0)
      val height = (info \ "height").asOpt[Int].getOrElse(0)
      val thumb = url.filter(_ => width > 0 && height > 0)
        .map(u => Global.resizeTo(org.intracer.wmua.Image(id, title, Some(u), width = width, height = height), 120))
      val checked = info.as[org.intracer.wmua.Image](RoundSourceSnapshot.imageFormat)
      val different = rs.stringOpt(8).exists { value =>
        Json.parse(value).as[org.intracer.wmua.Image](RoundSourceSnapshot.imageFormat) != checked.copy(pageUrl = None)
      }
      File(id, title, disposition, thumb, different)
    }
    Line(rs.int(1), rs.string(2), rs.string(3), file)
  }
}

object RoundSourceController {

  /** The round form's body, with a list at its limits (a Cyrillic name is six bytes a letter when
    * URL-encoded) and its other fields: the round's save and the cut list take this much rather than
    * Play's 100 KB.
    */
  val MaxFormBytes: Long = 2L * 1024 * 1024

  /** The page's lines: all, or those of one status. */
  val ShowAll = "all"
  val ShowEligible = "eligible"
  val ShowIneligible = "ineligible"
  val ShowNotFound = "notfound"
  val Filters: Seq[String] = Seq(ShowAll, ShowEligible, ShowIneligible, ShowNotFound)

  final case class File(pageId: Long, title: String, disposition: String, thumbnail: Option[String],
      localDifferent: Boolean)

  /** A line as submitted, its outcome, and the file it names (found or renamed). */
  final case class Line(number: Int, submitted: String, outcome: String, file: Option[File]) {

    /** Its status's message key: a named file's eligibility, else its outcome. */
    def statusKey: String = file.fold(s"round.source.outcome.$outcome")(f => s"round.source.status.${f.disposition}")
  }
}
