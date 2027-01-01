package controllers
package round.header

import db.scalikejdbc._
import flow.Phase
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import testkit.{RoundPhaseFixtures, ScopedAppDbSpec}

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** The heading outline of a round's four tabs (File rules, Matching files and its tabs of files, Jurors and voting,
  * Statistics) and of a preview, in every phase of the round, for an admin, an admin who judges it and an organizer:
  * one `h1`, the round's header (`#round-header-name`), each tab's sections `h2`, their parts `h3`, no level skipped
  * (axe's `heading-order`; WCAG 1.3.1). The layout's item 2 of docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md,
  * part D "Visual consistency".
  */
class RoundHeadingsSpec extends ScopedAppDbSpec with RoundPhaseFixtures {

  private def get(app: Application, user: User, path: String): Future[Result] =
    route(app, FakeRequest(GET, path).withSession(Secured.UserName -> user.email).withCSRFToken).get

  /** The page's status for the viewer, and the page where it opens (200). */
  private def page(app: Application, user: User, path: String): (Int, Option[Document]) = {
    val result = get(app, user, path)
    val code = status(result)
    code -> Option.when(code == OK)(Jsoup.parse(contentAsString(result)))
  }

  /** What the viewer is answered: every page of the round, but Jurors and voting to an organizer, refused (403). */
  private def expected(who: User, organizer: User, path: String): Int =
    if (who.getId == organizer.getId && path.endsWith("/jurors")) FORBIDDEN else OK

  /** A page answered otherwise than expected, else its outline's problems. */
  private def checked(where: String, answer: (Int, Option[Document]), want: Int): Seq[String] = answer match {
    case (code, _) if code != want => Seq(s"$where: $code, not $want")
    case (_, Some(d))              => problems(where, d)
    case _                         => Nil
  }

  /** The page's headings in document order, but the top bar's (its menus' group headers, Bootstrap's `h6.dropdown-header`,
    * shown only while a menu is open): their level and their text.
    */
  private def outline(d: Document): Seq[(Int, String)] =
    d.select("h1, h2, h3, h4, h5, h6, [role=heading]").asScala.toSeq
      .filterNot(_.parents.asScala.exists(p => p.tagName == "nav" && p.hasClass("navbar") && p.parent == d.body)).map {
        h =>
          // an h1-h6 its own level, else aria-level, else 2 (ARIA's default for role=heading)
          val level = h.tagName match {
            case t if t.matches("h[1-6]") && !h.hasAttr("aria-level") => t.drop(1).toInt
            case _                                                    => h.attr("aria-level").toIntOption.getOrElse(2)
          }
          level -> s"${h.tagName}#${h.id} ${h.text.take(40)}"
      }

  /** What is wrong with the outline: not one h1, the h1 not the round's name, a level skipped going down. */
  private def problems(where: String, d: Document): Seq[String] = {
    val o = outline(d)
    val h1s = o.filter(_._1 == 1)
    val one =
      Option.when(h1s.size != 1 || d.select("h1#round-header-name").size != 1)(s"$where: the h1s ${h1s.map(_._2)}")
    val skips = (((1, "the start") +: o) zip o).collect {
      case ((prev, p), (level, h)) if level > prev + 1 => s"$where: $h (h$level) after $p (h$prev)"
    }
    one.toSeq ++ skips
  }

  /** Each tab's address and Matching files' tabs of files. */
  private def paths(r: Round): Seq[String] = {
    val id = r.getId
    Seq(s"/admin/rounds/$id/rules", s"/admin/rounds/$id/jurors", s"/roundstat/$id") ++
      Seq("in", "deleted", "dq").map(tab => s"/admin/rounds/$id/files?tab=$tab")
  }

  "a round's tabs" should {

    "have one h1, the round's header, each tab's sections h2 and their parts h3, no level skipped, in every phase, for an admin, an admin who judges the round and an organizer" in {
      testDbApp { app =>
        val c = phaseContest()
        val seen = for {
          phase <- Phase.all
          r = roundIn(c, phase)
          who <- Seq(c.admin, c.adminJuror, c.organizer)
          path <- paths(r)
        } yield checked(s"${phase.id}, ${who.email.takeWhile(_ != '.')}, $path", page(app, who, path),
          expected(who, c.organizer, path))
        seen.flatten[String] must beEmpty
      }
    }

    "have the same outline on a preview of a round given out and on the List lines tab of a round of a list" in {
      testDbApp { app =>
        val c = phaseContest()
        val open = roundIn(c, Phase.Open)
        val preview = s"/admin/rounds/${open.getId}/source/preview/${previewJob(c, open)}"
        val version = listVersion(c, open)
        val lines = s"/admin/rounds/${open.getId}/files?tab=lines&version=$version"
        val seen = for {
          who <- Seq(c.admin, c.organizer)
          path <- Seq(preview, lines)
        } yield checked(s"${who.email.takeWhile(_ != '.')}, $path", page(app, who, path), OK)
        seen.flatten[String] must beEmpty
      }
    }
  }
}
