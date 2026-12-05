package controllers

import db.scalikejdbc._
import flow.Phase
import play.api.Application
import play.api.mvc.{EssentialAction, Result}
import play.api.test.CSRFTokenHelper._
import play.api.test.{FakeRequest, PlaySpecification}

import java.lang.reflect.Modifier
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths}
import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** The retired addresses of a round's pages as one set (design D; [[RetiredRoundPages]]): the block "RETIRED ROUND
  * PAGES" of `conf/routes` routes exactly the class's actions, each a GET, and nothing else routes to it; each answers
  * an account that may open its target a redirect (303) to an address of this application that answers 200; no
  * template or script links one; a redirect writes its fixed name on `round.retired`. Deleting the set deletes the
  * class, the block and this spec together.
  *
  * The rules of each redirect (what it carries, whom it refuses) are its page's specs': `RoundFilesPageSpec` for the
  * review page's two, `RoundJurorsAuthorizationSpec`, `RoundReassignAuthorizationSpec` and
  * `RoundQuorumAuthorizationSpec` for the jurors page's three.
  */
class RetiredRoundPagesSpec extends PlaySpecification with PlayTestDb with RoundPhaseFixtures {

  sequential

  private val Header = "# RETIRED ROUND PAGES"
  private val End    = "# END OF RETIRED ROUND PAGES"

  /** The route lines of `conf/routes` (no comment, no blank), each with whether it is inside the block. */
  private lazy val routeLines: Seq[(String, Boolean)] = {
    val lines = Files.readAllLines(Paths.get("conf/routes"), UTF_8).asScala.toSeq
    val start = lines.indexWhere(_.startsWith(Header))
    val end   = lines.indexWhere(_.startsWith(End))
    require(start >= 0 && end > start, "the block of retired round pages, with its header and its end, in conf/routes")
    lines.zipWithIndex.collect { case (l, i) if l.trim.nonEmpty && !l.trim.startsWith("#") => (l.trim, i > start && i < end) }
  }

  /** The public actions of the class, by name. */
  private lazy val actions: Set[String] =
    classOf[RetiredRoundPages].getDeclaredMethods.toSeq
      .filter(m => Modifier.isPublic(m.getModifiers) && !m.isSynthetic && !m.getName.contains("$") &&
        classOf[EssentialAction].isAssignableFrom(m.getReturnType))
      .map(_.getName).toSet

  private val Target = """@?controllers\.RetiredRoundPages\.(\w+)\(""".r

  private def get(app: Application, user: User, contestId: Long, path: String): Future[Result] =
    route(app, FakeRequest(GET, path).withSession(Secured.UserName -> user.email, Secured.CurrentContestId -> contestId.toString)
      .withCSRFToken).get

  "the block of retired round pages in conf/routes" should {

    "route only GETs to RetiredRoundPages inside it, nothing to it outside it, and every action of the class" in {
      val inside  = routeLines.filter(_._2).map(_._1)
      val outside = routeLines.filterNot(_._2).map(_._1)
      val routed  = inside.flatMap(l => Target.findFirstMatchIn(l).map(_.group(1)))
      (inside must not(beEmpty)) and
        (inside.filterNot(l => l.startsWith("GET ") && Target.findFirstIn(l).isDefined) must beEmpty) and
        (outside.filter(_.contains("RetiredRoundPages")) must beEmpty) and
        (routed.toSet === actions) and (routed.distinct.size === routed.size) and
        // not vacuous: the five of design D's steps 2 and 4
        (actions === Set("addJuror", "reassignJuror", "quorum", "review", "reviewFile"))
    }

    "be linked by no template or script: no reverse route of RetiredRoundPages in app/, none of its old review addresses in a script" in {
      val sources = security.SourceScan.files("app", ".scala", ".html").filterNot(_.path.endsWith("RetiredRoundPages.scala"))
      val scripts = security.SourceScan.files("public/javascripts", ".js")
      (sources.filter(_.text.contains("routes.RetiredRoundPages")).map(_.path) must beEmpty) and
        (scripts.filter(s => """/admin/rounds/[^"'`]*/review""".r.findFirstIn(s.text).isDefined).map(_.path) must beEmpty) and
        (sources must not(beEmpty)) and (scripts must not(beEmpty))
    }
  }

  "each retired address" should {

    "answer an account that may open its target a redirect to an address of this application that answers 200" in {
      testDbApp { app =>
        val c     = phaseContest()
        val r     = roundIn(c, Phase.Open).getId
        val file  = c.id * 1000 + 1
        val juror = c.jurors.head.getId
        val old = Seq(
          s"/admin/rounds/$r/add-juror",
          s"/admin/rounds/$r/reassign-juror",
          s"/admin/rounds/$r/reassign-juror?juror=$juror",
          s"/admin/rounds/$r/quorum?to=1",
          s"/admin/rounds/$r/review?status=deleted",
          s"/admin/rounds/$r/review/file/$file")
        val seen = old.map { path =>
          val res      = get(app, c.admin, c.id, path)
          val location = redirectLocation(res).getOrElse("")
          val target   = location.takeWhile(_ != '#')
          val local    = target.startsWith("/") && !target.startsWith("//")
          val opened   = if (local) status(get(app, c.admin, c.id, target)) else 0
          (path, status(res), local, opened)
        }
        // each of the class's actions tried (the paths above route to them all)
        val tried = old.map(p => routeLines.filter(_._2).map(_._1).find { l =>
          val pattern = l.split("\\s+")(1).replaceAll(":\\w+", "[^/]+")
          p.takeWhile(_ != '?').matches(pattern)
        }.flatMap(l => Target.findFirstMatchIn(l).map(_.group(1)))).flatten.toSet
        (seen.filterNot { case (_, code, local, opened) => code == SEE_OTHER && local && opened == OK } must beEmpty) and
          (tried === actions)
      }
    }

    "write its fixed name on round.retired when it redirects, never the query or the account; nothing when it refuses" in {
      testDbApp { app =>
        val c = phaseContest()
        val r = roundIn(c, Phase.Ready).getId
        val (used, refused) = retiredLog {
          val ok = status(get(app, c.admin, c.id, s"/admin/rounds/$r/review?status=dq&type=rated&page=2"))
          ok
        } -> retiredLog(status(get(app, c.jurors.head, c.id, s"/admin/rounds/$r/review")))
        (used._1 === SEE_OTHER) and (used._2 === Seq("retired_round_page name=review")) and
          (refused._1 === FORBIDDEN) and (refused._2 must beEmpty)
      }
    }
  }

  /** The lines the `round.retired` logger writes while `f` runs, at INFO whatever the configuration says. */
  private def retiredLog[T](f: => T): (T, Seq[String]) = {
    val logger   = org.slf4j.LoggerFactory.getLogger("round.retired").asInstanceOf[ch.qos.logback.classic.Logger]
    val appender = new ch.qos.logback.core.read.ListAppender[ch.qos.logback.classic.spi.ILoggingEvent]
    val level    = logger.getLevel
    logger.setLevel(ch.qos.logback.classic.Level.INFO)
    appender.start()
    logger.addAppender(appender)
    try {
      val result = f
      (result, appender.list.asScala.toSeq.map(_.getFormattedMessage))
    } finally {
      logger.detachAppender(appender)
      logger.setLevel(level)
    }
  }
}
