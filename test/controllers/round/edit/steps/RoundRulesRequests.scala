package controllers
package round.edit.steps

import db.scalikejdbc._
import org.jsoup.Jsoup
import org.jsoup.nodes.{Document, FormElement}
import play.api.Application
import play.api.i18n.{Lang, Messages, MessagesApi}
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc.SQL
import testkit.AppDbSpecBase
import testkit.RoundPhaseFixtures.Who

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** File rules' requests as a browser sends them, and the round's stored state, read by round id
  * ([[RoundRulesPageSpec]], [[RoundRulesLockSpec]]).
  */
trait RoundRulesRequests { this: AppDbSpecBase =>

  protected def get(app: Application, who: Who, path: String): Future[Result] = {
    val base = FakeRequest(GET, path).withHeaders(ACCEPT_LANGUAGE -> "en")
    val signed = who.user.fold(base)(u =>
      base.withSession((Seq(Secured.UserName -> u.email) ++ who.current.map(Secured.CurrentContestId -> _.toString)): _*))
    route(app, signed.withCSRFToken).get
  }

  protected def doc(app: Application, who: Who, path: String): Document = {
    val result = get(app, who, path)
    status(result) aka s"${who.name} $path" must_== OK
    Jsoup.parse(contentAsString(result))
  }

  /** The fields a browser posts for `form`: its enabled named controls, a checkbox or radio only checked, a multiple
    * select only its selected options (`FormElement.formData` gives an unselected multiple select its first option).
    */
  protected def posted(form: FormElement): Seq[(String, String)] =
    form.elements.asScala.toSeq.filter(e =>
      e.hasAttr("name") && !e.hasAttr("disabled") && e.tagName != "button").flatMap { e =>
      val name = e.attr("name")
      e.tagName match {
        case "select" =>
          val selected = e.select("option[selected]").asScala.toSeq
          val chosen =
            if (selected.nonEmpty || e.hasAttr("multiple")) selected else e.select("option").asScala.toSeq.take(1)
          chosen.map(o => name -> (if (o.hasAttr("value")) o.attr("value") else o.text))
        case "textarea" => Seq(name -> e.wholeText)
        case _          => e.attr("type").toLowerCase match {
            case "checkbox" | "radio" =>
              if (e.hasAttr("checked")) Seq(name -> (if (e.hasAttr("value")) e.attr("value") else "on")) else Nil
            case "submit" | "button" | "file" | "image" | "reset" => Nil
            case _                                                => Seq(name -> e.attr("value"))
          }
      }
    }

  protected def rules(r: Round) = s"/admin/rounds/${r.getId}/rules"

  protected def messagesEn(app: Application): Messages =
    app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))

  /** A POST of `body` to `path` as `who` (None: signed out), the session in `current`. */
  protected def postAs(app: Application, who: Who, path: String, body: Seq[(String, String)]): Future[Result] = {
    val base = FakeRequest(POST, path).withFormUrlEncodedBody(body: _*).withHeaders(ACCEPT_LANGUAGE -> "en")
    route(app,
      who.user.fold(base)(u =>
        base.withSession((Seq(Secured.UserName -> u.email) ++
          who.current.map(Secured.CurrentContestId -> _.toString)): _*))
        .withCSRFToken)
      .get
  }

  /** The round's stored row, every column as text. */
  protected def roundRow(id: Long): Map[String, String] = SQL(s"SELECT * FROM round WHERE id = $id").map(_.toMap().map {
    case (k, v) => k -> String.valueOf(v)
  })
    .single.apply().get

  /** The jobs of round `id`, by kind (a round's: another subject's id may be the same number). */
  protected def jobsOf(id: Long): Seq[String] =
    SQL(s"SELECT kind FROM job WHERE subject_type = 'round' AND subject_id = $id ORDER BY id").map(
      _.string(1)).list.apply()

  /** The round's row and what hangs on it: every column, its jurors, its criteria, its jobs by kind. */
  protected def snapshot(id: Long): Map[String, String] = {
    def rows(sql: String) = SQL(sql).map(_.toMap().toSeq.sortBy(_._1).map { case (k, v) =>
      s"$k=$v"
    }.mkString(","))
      .list.apply().mkString(" | ")
    val row = SQL(s"SELECT * FROM round WHERE id = $id").map { rs =>
      (1 to rs.metaData.getColumnCount).map(i =>
        rs.metaData.getColumnLabel(i).toLowerCase -> String.valueOf(rs.any(i))).toMap
    }.single.apply().get
    row ++ Map(
      "~round_user" -> rows(s"SELECT user_id, role, active FROM round_user WHERE round_id = $id ORDER BY user_id"),
      "~round_criterion" -> rows(
        s"SELECT position, criterion_id FROM round_criterion WHERE round_id = $id ORDER BY position"),
      "~jobs" -> rows(s"SELECT kind FROM job WHERE subject_type = 'round' AND subject_id = $id ORDER BY id"))
  }
}
