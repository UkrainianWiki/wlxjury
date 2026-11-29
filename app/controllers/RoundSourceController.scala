package controllers

import db.scalikejdbc.{ContestJuryJdbc, ImageJdbc, Round, User, WriteTx}
import modules.BlockingExecutionContext
import play.api.Logging
import play.api.data.Form
import play.api.data.Forms._
import play.api.libs.json.Json
import play.api.mvc.{ControllerComponents, EssentialAction, Result}
import scalikejdbc._
import services.imports.{CommonsSource, FileTitles, ImageText}
import services.distribution.{RoundDistributionHandler, RoundSourceSnapshot}
import services.RoundService
import services.regions.ContestKind

import javax.inject.Inject
import scala.util.control.NonFatal

/** Checks a pasted source without creating a round or altering contest membership. */
class RoundSourceController @Inject() (
    cc: ControllerComponents, blocking: BlockingExecutionContext, commons: CommonsSource,
    distribution: RoundDistributionHandler, roundController: RoundController, roundsService: RoundService
) extends Secured(cc) with Logging with play.api.i18n.I18nSupport {
  import RoundSourceController._

  private val checkForm = Form(mapping(
    "contest" -> longNumber(min = 1),
    "fileList" -> optional(text),
    "sourceFileList" -> optional(text)
  )((_, _, _))(Some(_)))

  def check(): EssentialAction = noStore(withAuthOn(blocking, Some(MaxFormBytes))(
      rolePermission(User.ADMIN_ROLES, derived = true)) { user => implicit request =>
    val posted = request.body.asFormUrlEncoded.getOrElse(Map.empty)
    val data = posted.view.mapValues(_.headOption.getOrElse("")).toMap
    val ui = data.get("sourceCheckUi").contains("true")
    def refused(contestId: Option[Long], key: String, args: Any*): Result = {
      if (!ui || contestId.isEmpty) BadRequest(Json.obj("error" -> key, "reference" -> Secured.newReference()))
      else if (!contestPermission(User.ADMIN_ROLES, contestId)(user))
        onUnAuthorized(user, request, Secured.Denial.contest(contestId, User.ADMIN_ROLES))
      else {
        val bound = EditRound.editRoundForm.bindFromRequest()
        val form = bound.withError("sourceFileList", key, args: _*)
        val target = data.get("id").filter(_.trim.nonEmpty).flatMap(_.toLongOption).flatMap(Round.findById)
        if (data.get("id").exists(_.trim.nonEmpty) &&
            !target.exists(r => r.contestId == contestId.get && Secured.administersRound(user, r)))
          onUnAuthorized(user, request, Secured.Denial.contest(contestId, User.ADMIN_ROLES))
        else {
          val round = target.getOrElse(Round(None, data.get("number").flatMap(_.toLongOption).getOrElse(0L), contestId = contestId.get))
          roundController.refusedForm(Secured.inContest(user, contestId.get), round, form,
            Option.when(target.isEmpty)(RoundController.formToken(RoundController.submitToken(request))).flatten)
        }
      }
    }
    checkForm.bindFromRequest().fold(
      _ => refused(data.get("contest").flatMap(_.toLongOption), "error.invalid"),
      { case (contestId, extraList, sourceList) =>
        val list = (if (ui) sourceList else sourceList.orElse(extraList)).getOrElse("")
        if (!contestPermission(User.ADMIN_ROLES, Some(contestId))(user))
          onUnAuthorized(user, request, Secured.Denial.contest(Some(contestId), User.ADMIN_ROLES))
        else ContestJuryJdbc.findById(contestId).fold[play.api.mvc.Result](NotFound(Json.obj("error" -> "error.not.found"))) { contest =>
          val titles = FileTitles(list)
          val nonemptyLines = list.split("\\r\\n|\\n|\\r", -1).count(_.trim.nonEmpty)
          val edit = sourceList.flatMap(_ => EditRound.editRoundForm.bindFromRequest().value)
          val rawTarget = data.get("id").filter(_.trim.nonEmpty)
          val target = rawTarget.flatMap(_.toLongOption).flatMap(Round.findById)
          if (rawTarget.isDefined && target.isEmpty)
            NotFound(Json.obj("error" -> "error.not.found"))
          else if (target.exists(r => r.contestId != contestId || !Secured.administersRound(user, r)))
            onUnAuthorized(user, request, Secured.Denial.contest(Some(contestId), User.ADMIN_ROLES))
          else if (target.exists(r => !roundsService.reapplyable(r)))
            refused(Some(contestId), "round.source.stale")
          else if (nonemptyLines > MaxLines || list.length > MaxChars)
            refused(Some(contestId), TooLongKey, MaxLines, MaxChars)
          else if (nonemptyLines == 0 || (sourceList.isDefined && !edit.exists(_.sourceMode.contains("list"))))
            refused(Some(contestId), "round.source.list.required")
          else try {
            val baseSource = target.flatMap(r => services.distribution.DistributionSource.currentSource(r.getId).map(_._1))
            val baseSettings = target.map(r => Json.stringify(RoundSourceSnapshot.filters(r)))
            val pages = titles.grouped(commons.maxIdsPerRequest).flatMap(commons.filesByTitles(_, info = true, text = true)).toSeq
            val usable = pages.filter(p => p.id.isDefined && p.images.headOption.exists(i => i.width.isDefined && i.height.isDefined))
            val returned = ImageText.imagesWithAuthors(usable, contest, ContestKind.monumentIdTemplate(contest), commons)
              .distinctBy(_.pageId)
              val byTitle = returned.map(i => i.title -> i.pageId).toMap
              val missing = pages.filter(_.missing).map(_.title).toSet
              // a file Commons gives under another title answers the line whose title it redirects
              // from (the API's redirects, asked only for the titles not matched): never guessed
              val unmatched = titles.filterNot(t => byTitle.contains(t) || missing.contains(t))
              val targets = unmatched.grouped(commons.maxIdsPerRequest).flatMap(commons.titleTargets).toMap
              def attributed(title: String): Option[Long] = byTitle.get(title).orElse(targets.get(title).flatMap(byTitle.get))
              // only files a submitted line names enter the source; any other file is left out
              val named = titles.flatMap(attributed).toSet
              val images = returned.filter(i => named(i.pageId))
              val eligible = edit.map(e => distribution.previewList(e.round, images))
              val checkedSettings = edit.map(RoundSourceSnapshot.settings)
              val localImages = ImageJdbc.findByPageIds(images.map(_.pageId))
              val seen = scala.collection.mutable.Set.empty[String]
              val seenFiles = scala.collection.mutable.Set.empty[Long]
              val outcomes = list.split("\\r\\n|\\n|\\r", -1).toSeq.zipWithIndex.collect {
                case (raw, index) if raw.trim.nonEmpty =>
                  val title = FileTitles.title(raw.trim)
                  val pageId = title.flatMap(attributed)
                  // the same title, or another title of a file listed already (its old and new names)
                  val duplicate = title.exists(seen.contains) || pageId.exists(seenFiles.contains)
                  title.foreach(seen.add)
                  pageId.foreach(seenFiles.add)
                  val outcome = if (title.isEmpty) "unreadable"
                    else if (duplicate) "duplicate"
                    else if (title.exists(byTitle.contains)) "found"
                    else if (pageId.isDefined) "renamed"
                    else if (title.exists(t => missing.contains(t) || targets.get(t).exists(missing.contains))) "missing"
                    else "unresolved"
                  (index + 1, raw, outcome, pageId)
              }
              val source = WriteTx.write { implicit session =>
                val targetId = target.flatMap(_.id)
                // drafts don't pile up: expired ones (a batch), this admin's older draft of the same
                // round, and beyond the newest few of this admin's
                sql"""DELETE FROM round_source WHERE round_id IS NULL
                      AND created_at < DATE_SUB(CURRENT_TIMESTAMP, INTERVAL 1 DAY) ORDER BY id LIMIT 100""".update()
                targetId.foreach(t => sql"""DELETE FROM round_source WHERE round_id IS NULL
                      AND checked_by = ${user.getId} AND target_round_id = $t""".update())
                val id = sql"""INSERT INTO round_source
                              (contest_id, checked_by, mode, settings_json, target_round_id, base_source_id, base_settings_json)
                              VALUES ($contestId, ${user.getId}, 'list', $checkedSettings, $targetId, $baseSource, $baseSettings)"""
                  .updateAndReturnGeneratedKey()
                images.foreach { image =>
                  val info = Json.stringify(Json.toJson(image)(RoundSourceSnapshot.imageFormat))
                  val local = localImages.get(image.pageId).map(i => Json.stringify(Json.toJson(i)(RoundSourceSnapshot.imageFormat)))
                  require(info.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 1000000, "source metadata too large")
                  val disposition = eligible.fold("pending")(ids => if (ids(image.pageId)) "eligible" else "held")
                  sql"""INSERT INTO round_source_file (source_id, page_id, checked_title, checked_info, local_info, disposition)
                         VALUES ($id, ${image.pageId}, ${image.title}, $info, $local, $disposition)""".update()
                }
                outcomes.foreach { case (line, submitted, outcome, pageId) =>
                  sql"""INSERT INTO round_source_input (source_id, line_number, submitted, outcome, page_id)
                         VALUES ($id, $line, $submitted, $outcome, $pageId)""".update()
                }
                val beyond = sql"""SELECT id FROM round_source WHERE round_id IS NULL AND checked_by = ${user.getId}
                      ORDER BY id DESC LIMIT 1000 OFFSET $MaxDrafts""".map(_.long(1)).list()
                if (beyond.nonEmpty) sql"DELETE FROM round_source WHERE id IN ($beyond) AND round_id IS NULL".update()
                id
              }
              if (ui) {
                val fields = posted.toSeq.flatMap { case (name, values) =>
                  if (Set("csrfToken", "sourceId", "sourceCheckUi")(name)) Nil else values.map(name -> _)
                }
                Ok(views.html.roundSourceConfirm(user, contestId, source, fields, images.take(15).map(_.title),
                  eligible.fold(0)(_.size), images.size - eligible.fold(0)(_.size),
                  images.count(i => localImages.get(i.pageId).exists(_ != i.copy(pageUrl = None))),
                  outcomes.count(_._3 == "missing"), outcomes.count(_._3 == "unreadable"), outcomes.count(_._3 == "unresolved")))
              } else Ok(Json.obj("sourceId" -> source, "resolved" -> images.size,
                "missing" -> outcomes.count(_._3 == "missing"), "unreadable" -> outcomes.count(_._3 == "unreadable"),
                "unresolved" -> outcomes.count(_._3 == "unresolved")))
          } catch {
            case NonFatal(e) =>
              val reference = Secured.newReference()
              logger.warn(s"round_source_check_failed contestId=$contestId ref=$reference error=${e.getClass.getSimpleName}")
              if (ui) refused(Some(contestId), "round.source.check.failed", reference)
              else ServiceUnavailable(Json.obj("error" -> "error.invalid", "reference" -> reference))
          }
        }
      })
  })

  /** A draft is private to the checking admin; a bound source follows round review visibility. */
  def browse(id: Long, page: Int, report: Boolean): EssentialAction = noStore(withAuthOn(blocking)(
    rolePermission(RoundReviewController.ViewRoles, derived = true)) { sessionUser => implicit request =>
    val source = DB.readOnly { implicit s =>
      sql"""SELECT contest_id, round_id, checked_by FROM round_source WHERE id = $id
            AND (round_id IS NOT NULL OR created_at >= DATE_SUB(CURRENT_TIMESTAMP, INTERVAL 1 DAY))"""
        .map(rs => (rs.longOpt(1), rs.longOpt(2), rs.longOpt(3))).single()
    }
    source.flatMap { case (contest, round, checkedBy) => contest.map(c => (c, round, checkedBy)) } match {
      case None => NotFound(views.html.errorPage(Some(sessionUser), "error.title", "error.not.found"))
      case Some((contestId, roundId, checkedBy)) =>
        val user = Secured.inContest(sessionUser, contestId)
        val bound = roundId.flatMap(Round.findById).filter(_.contestId == contestId)
        val allowed = if (roundId.isDefined)
          bound.exists(_ => contestPermission(RoundReviewController.ViewRoles, Some(contestId))(user))
        else checkedBy.contains(user.getId) && contestPermission(User.ADMIN_ROLES, Some(contestId))(user)
        if (!allowed) onUnAuthorized(sessionUser, request, Secured.Denial.contest(Some(contestId), RoundReviewController.ViewRoles))
        else {
          val (pager, entries, lines) = DB.readOnly { implicit s =>
            val count = if (report) sql"SELECT COUNT(*) FROM round_source_input WHERE source_id = $id".map(_.int(1)).single().getOrElse(0)
              else sql"SELECT COUNT(*) FROM round_source_file WHERE source_id = $id".map(_.int(1)).single().getOrElse(0)
            val last = math.max(1, (count + Pager.pageSize - 1) / Pager.pageSize)
            val pager = Pager(math.min(math.max(1, page), last), count)
            val rows = if (report) Nil else sql"""SELECT page_id, checked_title, disposition, checked_info, local_info FROM round_source_file
                            WHERE source_id = $id ORDER BY page_id LIMIT ${pager.pageSize} OFFSET ${pager.offset}"""
              .map { rs =>
                val id = rs.long(1)
                val title = rs.stringOpt(2).getOrElse("")
                val info = Json.parse(rs.stringOpt(4).getOrElse("{}"))
                val url = (info \ "url").asOpt[String]
                  .filter(_.startsWith("https://upload.wikimedia.org/wikipedia/commons/"))
                val width = (info \ "width").asOpt[Int].getOrElse(0)
                val height = (info \ "height").asOpt[Int].getOrElse(0)
                val thumb = url.filter(_ => width > 0 && height > 0).map { u =>
                  Global.resizeTo(org.intracer.wmua.Image(id, title, Some(u), width = width, height = height), 120)
                }
                val checked = info.as[org.intracer.wmua.Image](RoundSourceSnapshot.imageFormat)
                val different = rs.stringOpt(5).exists { value =>
                  Json.parse(value).as[org.intracer.wmua.Image](RoundSourceSnapshot.imageFormat) != checked.copy(pageUrl = None)
                }
                RoundSourceController.Entry(id, title, rs.string(3), thumb, different)
              }.list()
            val lines = if (!report) Nil else sql"""SELECT line_number, submitted, outcome FROM round_source_input
              WHERE source_id = $id ORDER BY line_number LIMIT ${pager.pageSize} OFFSET ${pager.offset}"""
              .map(rs => RoundSourceController.InputLine(rs.int(1), rs.string(2), rs.string(3))).list()
            (pager, rows, lines)
          }
          Ok(views.html.roundSource(user, contestId, id, pager, entries, lines, report))
        }
    }
  })
}

object RoundSourceController {

  /** A list's limits: its non-empty lines and its characters. */
  val MaxLines = 1000
  val MaxChars = 200000

  /** The refusal of a list over them. */
  val TooLongKey = "round.source.list.too.long"

  /** The round form's body, with a list at its limits (a Cyrillic name is six bytes a letter when
    * URL-encoded) and its other fields: the source check, the round's save and the cut list take
    * this much rather than Play's 100 KB.
    */
  val MaxFormBytes: Long = 2L * 1024 * 1024

  /** The newest drafts kept per admin (each up to 1,000 files). */
  val MaxDrafts = 5

  final case class Entry(pageId: Long, title: String, disposition: String, thumbnail: Option[String], localDifferent: Boolean)
  final case class InputLine(number: Int, submitted: String, outcome: String)
}
