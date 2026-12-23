package controllers
package round.header

import ch.qos.logback.classic.Level
import db.scalikejdbc._
import flow.Phase
import play.api.Application
import play.api.mvc.{EssentialAction, Result}
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import security.SourceScan
import testkit.{LogCapture, RoundPhaseFixtures, ScopedAppDbSpec}

import java.lang.reflect.Modifier
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths}
import java.util.regex.Pattern
import scala.concurrent.Future
import scala.jdk.CollectionConverters._
import scala.util.matching.Regex

/** The retired addresses of a round's pages as one set (design D; [[RetiredRoundPages]]): the block "RETIRED ROUND
  * PAGES" of `conf/routes` routes exactly the class's actions, each a GET preceded by the comment of the release that
  * retired it, and nothing else routes to it; each answers an account that may open its target a redirect (303) to an
  * address of this application that answers 200; nothing in `app/` or `public/javascripts` links one, by a reverse
  * route or a retired path written as text (the paths read from the block itself, also as a script would concatenate
  * them; comments apart); a redirect writes its fixed name and the account's, the round's and the contest's ids on
  * `round.retired`. Deleting the set deletes the
  * class, the block and this spec together.
  *
  * The rules of each redirect (what it carries, whom it refuses) are its page's specs': `RoundFilesPageSpec` for the
  * review page's two, `RoundFilesDisqualifiedSpec` for the Disqualified files page's, `RoundFilesLinesSpec` for a list's
  * lines, `RoundJurorsAuthorizationSpec`, `RoundReassignAuthorizationSpec` and `RoundQuorumAuthorizationSpec` for the
  * jurors page's three, `RoundRulesPageSpec` for the round form's and Round info's.
  */
class RetiredRoundPagesSpec extends ScopedAppDbSpec with RoundPhaseFixtures {

  private val Header = "# RETIRED ROUND PAGES"
  private val End = "# END OF RETIRED ROUND PAGES"

  /** The route lines of `conf/routes` (no comment, no blank), each with whether it is inside the block. */
  private lazy val routeLines: Seq[(String, Boolean)] = {
    val lines = Files.readAllLines(Paths.get("conf/routes"), UTF_8).asScala.toSeq
    val start = lines.indexWhere(_.startsWith(Header))
    val end = lines.indexWhere(_.startsWith(End))
    require(start >= 0 && end > start, "the block of retired round pages, with its header and its end, in conf/routes")
    lines.zipWithIndex.collect {
      case (l, i) if l.trim.nonEmpty && !l.trim.startsWith("#") => (l.trim, i > start && i < end)
    }
  }

  /** The block's lines, header and end marker apart, as written. */
  private lazy val blockLines: Seq[String] = {
    val lines = Files.readAllLines(Paths.get("conf/routes"), UTF_8).asScala.toSeq
    lines.slice(lines.indexWhere(_.startsWith(Header)) + 1, lines.indexWhere(_.startsWith(End)))
  }

  /** The retired paths, from the block's own routes (`/admin/rounds/:id/review`, ...). */
  private lazy val retiredPaths: Seq[String] = routeLines.filter(_._2).map(_._1.split("\\s+")(1))

  /** A retired path written as text, as exactly that path (a longer live path that starts with it, such as a future
    * `/admin/rounds/source/:id/report` beside `/admin/rounds/source/:id`, is not it):
    *  - whole, each `:param` anything but a slash, a quote or a space, then anything but a word character, a slash or a
    *    hyphen (the end, a query, a fragment, a quote);
    *  - built by concatenation as a script would (`'/admin/rounds/' + id + '/review'`): the path up to its first
    *    parameter closing its string, then on the same line a string that starts with the fixed part after that
    *    parameter (followed by a slash if another parameter follows); for a path that ends in its parameter, the
    *    parameter's expression with no further string concatenated after it.
    */
  private def written(path: String): Seq[Regex] = {
    def quote(t: String) = Pattern.quote(t)
    val segments = path.split("/").toSeq
    val param = """[^/\s"'`]++"""
    val end = """(?![\w/-])"""
    val whole = segments.map(s => if (s.startsWith(":")) param else quote(s)).mkString("/")
    val first = segments.indexWhere(_.startsWith(":"))
    val prefix = segments.take(first).mkString("/") + "/"
    val fixed = segments.drop(first + 1).takeWhile(!_.startsWith(":"))
    val more = segments.drop(first + 1 + fixed.size).nonEmpty
    val concat =
      if (fixed.isEmpty && !more) quote(prefix) + """['"`]\s*\+\s*[^\s+;,)'"`]++(?!\s*\+\s*['"`]/)"""
      else quote(prefix) + """['"`]\s*\+[^\n]*['"`]""" + quote("/" + fixed.mkString("/")) + (if (more) "/" else end)
    Seq((whole + end).r, concat.r)
  }

  /** Whether a live POST's reverse route on `line` (the text `before` it) is a form's action: in a template, inside
    * `@form(Call("POST", …` or a `<form … action=` written before it on its line; in a Scala source, anything but a
    * redirect (`Redirect(`, `SeeOther(`) on its line.
    */
  private def usedAsForm(path: String, before: String, line: String): Boolean =
    if (path.endsWith(".html"))
      before.contains("Call(\"POST\"") || (before.contains("<form") && before.contains("action="))
    else !line.contains("Redirect(") && !line.contains("SeeOther(")

  /** The public actions of the class, by name. */
  private lazy val actions: Set[String] =
    classOf[RetiredRoundPages].getDeclaredMethods.toSeq
      .filter(m =>
        Modifier.isPublic(m.getModifiers) && !m.isSynthetic && !m.getName.contains("$") &&
          classOf[EssentialAction].isAssignableFrom(m.getReturnType))
      .map(_.getName).toSet

  private val Target = """@?controllers\.RetiredRoundPages\.(\w+)\(""".r

  private def get(app: Application, user: User, contestId: Long, path: String): Future[Result] =
    route(app,
      FakeRequest(GET, path).withSession(Secured.UserName -> user.email, Secured.CurrentContestId -> contestId.toString)
        .withCSRFToken)
      .get

  "the block of retired round pages in conf/routes" should {

    "route only GETs to RetiredRoundPages inside it, nothing to it outside it, and every action of the class" in {
      val inside = routeLines.filter(_._2).map(_._1)
      val outside = routeLines.filterNot(_._2).map(_._1)
      val routed = inside.flatMap(l => Target.findFirstMatchIn(l).map(_.group(1)))
      (inside must not(beEmpty)) and
        (inside.filterNot(l => l.startsWith("GET ") && Target.findFirstIn(l).isDefined) must beEmpty) and
        (outside.filter(_.contains("RetiredRoundPages")) must beEmpty) and
        (routed.toSet === actions) and (routed.distinct.size === routed.size) and
        // not vacuous: the seven of design D's steps 2 and 4, and step 5's round form and Round info
        (actions === Set("addJuror", "reassignJuror", "quorum", "review", "reviewFile", "conflicts", "sourceLines",
          "editRound", "info", "sourceEdit"))
    }

    "be linked by no template or script: no reverse route of RetiredRoundPages in app/, no retired address written as text in app/ or a script" in {
      val sources =
        SourceScan.files("app", ".scala", ".html").filterNot(_.path.endsWith("RetiredRoundPages.scala"))
      val scripts = SourceScan.files("public/javascripts", ".js")
      val patterns = retiredPaths.flatMap(written)
      val texts = for {
        source <- sources ++ scripts
        pattern <- patterns
        hit <- pattern.findAllMatchIn(source.text).toSeq
      } yield s"${source.path}:${source.lineOf(hit.start)}: ${hit.matched}"
      (sources.filter(_.text.contains("routes.RetiredRoundPages")).map(
        _.path) must beEmpty) and (texts must beEmpty) and
        (sources must not(beEmpty)) and (scripts must not(beEmpty)) and
        // not vacuous: the patterns find the forms they are for
        (patterns.exists(
          _.findFirstIn("""href="/admin/rounds/@round.getId/review?status=dq"""").isDefined) must beTrue) and
        (patterns.exists(
          _.findFirstIn("""fetch('/admin/rounds/' + id + '/review/file/' + page)""").isDefined) must beTrue) and
        (patterns.exists(_.findFirstIn("""href="/admin/rounds/7/review-notes"""").isDefined) must beFalse)
    }

    "find a retired path written as text, and not a longer live path beside it: shown on a path that ends in its parameter" in {
      // `/admin/rounds/source/:id` (retired by step 4's part 3, in the block; `/admin/rounds/source/:id/report` stays live)
      val patterns = written("/admin/rounds/source/:id")
      def hit(text: String) = patterns.exists(_.findFirstIn(text).isDefined)
      (hit("""href="/admin/rounds/source/@version"""") must beTrue) and
        (hit("""href="/admin/rounds/source/5?show=ineligible&page=2"""") must beTrue) and
        (hit("""fetch('/admin/rounds/source/' + id)""") must beTrue) and
        (hit("""href="/admin/rounds/source/5/report"""") must beFalse) and
        (hit("""fetch('/admin/rounds/source/' + id + '/report')""") must beFalse) and
        (retiredPaths must contain("/admin/rounds/source/:id")) and (retiredPaths must not(
          contain("/admin/rounds/source/:id/report"))) and
        // the paths of the block today, likewise
        (retiredPaths.flatMap(written).exists(
          _.findFirstIn("""fetch('/admin/rounds/' + id + '/review/file/' + page)""").isDefined) must beTrue) and
        (retiredPaths.flatMap(written).exists(
          _.findFirstIn("""href="/admin/rounds/7/review/notes"""").isDefined) must beFalse)
    }

    "use the reverse route of a live POST that shares a retired GET's path only as a form's action, never as a link or a redirect" in {
      // `…/add-juror`, `…/reassign-juror`, `…/quorum`: their POSTs stay live; a link (or a redirect) built from the
      // POST's reverse route would be a GET of the retired address
      val sharing = routeLines.filterNot(_._2).map(_._1.split("\\s+")).collect {
        case Array("POST", path, target, _*) if retiredPaths.contains(path) =>
          "routes." + target.stripPrefix("@").stripPrefix("controllers.").takeWhile(_ != '(') + "("
      }
      val sources =
        SourceScan.files("app", ".scala", ".html").filterNot(_.path.endsWith("RetiredRoundPages.scala"))
      val misused = for {
        source <- sources
        route <- sharing
        at <- Pattern.quote(route).r.findAllMatchIn(source.text).toSeq
        line = source.text.linesIterator.drop(source.lineOf(at.start) - 1).next()
        before = line.substring(0, math.max(0, line.indexOf(route)))
        if !usedAsForm(source.path, before, line)
      } yield s"${source.path}:${source.lineOf(at.start)}: ${line.trim.take(160)}"
      (sharing.size === 3) and (misused must beEmpty) and
        // not vacuous: today's three forms are found, and the rule tells a form from a link and a redirect
        (sources.count(src => sharing.exists(src.text.contains)) must beGreaterThanOrEqualTo(3)) and
        (usedAsForm("x.scala.html", "@form(Call(\"POST\", filter.addTo(", "") must beTrue) and
        (usedAsForm("x.scala.html", "<a href=\"@", "") must beFalse) and
        (usedAsForm("X.scala", "", "Redirect(routes.RoundQuorumController.change(id))") must beFalse)
    }

    "say before each route the release that retired it: a comment line `# retired in <release>`" in {
      val missing = blockLines.zipWithIndex.collect {
        case (l, i)
            if l.trim.nonEmpty && !l.trim.startsWith("#") &&
              !(i > 0 && """# retired in \d+\.\d+(\.\d+)*\b.*""".r.matches(blockLines(i - 1).trim)) => l.trim
      }
      (missing must beEmpty) and (blockLines.count(l => l.trim.nonEmpty && !l.trim.startsWith("#")) must beGreaterThan(0))
    }
  }

  "each retired address" should {

    "answer an account that may open its target a redirect to an address of this application that answers 200" in {
      testDbApp { app =>
        val c = phaseContest()
        val r = roundIn(c, Phase.Open).getId
        val file = c.id * 1000 + 1
        val juror = c.jurors.head.getId
        val lines = listVersion(c, Round.findById(r).get)
        val old = Seq(
          s"/admin/rounds/$r/add-juror",
          s"/admin/rounds/$r/reassign-juror",
          s"/admin/rounds/$r/reassign-juror?juror=$juror",
          s"/admin/rounds/$r/quorum?to=1",
          s"/admin/rounds/$r/review?status=deleted",
          s"/admin/rounds/$r/review/file/$file",
          s"/admin/rounds/$r/conflicts?from=info&status=active",
          s"/admin/rounds/source/$lines?show=ineligible&page=2&status=active",
          s"/admin/rounds/edit?id=$r&contestId=${c.id}&from=info&status=active&section=files",
          s"/admin/rounds/edit?contestId=${c.id}&topImages=10",
          s"/admin/rounds/$r/info?status=active",
          s"/admin/rounds/$r/source/edit?from=review&status=active")
        val seen = old.map { path =>
          val res = get(app, c.admin, c.id, path)
          val location = redirectLocation(res).getOrElse("")
          val target = location.takeWhile(_ != '#')
          val local = target.startsWith("/") && !target.startsWith("//")
          val opened = if (local) status(get(app, c.admin, c.id, target)) else 0
          (path, status(res), local, opened)
        }
        // each of the class's actions tried (the paths above route to them all)
        val tried = old.map(p =>
          routeLines.filter(_._2).map(_._1).find { l =>
            val pattern = l.split("\\s+")(1).replaceAll(":\\w+", "[^/]+")
            p.takeWhile(_ != '?').matches(pattern)
          }.flatMap(l => Target.findFirstMatchIn(l).map(_.group(1)))).flatten.toSet
        (seen.filterNot { case (_, code, local, opened) =>
          code == SEE_OTHER && local && opened == OK
        } must beEmpty) and
          (tried === actions)
      }
    }

    "write its fixed name and the account's, the round's and the contest's ids on round.retired when it redirects, never the query; nothing when it refuses" in {
      testDbApp { app =>
        val c = phaseContest()
        val r = roundIn(c, Phase.Ready).getId
        // the lines that name the contest's accounts: a request's line names its account (a refused one's would too)
        def retiredLog[T](f: => T): (T, Seq[String]) =
          LogCapture.ids(accounts = (Seq(c.admin, c.organizer) ++ c.jurors).map(_.getId))
            .lines("round.retired", Level.INFO)(f)
        def line(name: String, who: User) = Seq(s"retired_round_page name=$name accountId=${who.getId} roundId=$r " +
          s"contestId=${c.id}")
        val (used, refused) = retiredLog {
          val ok = status(get(app, c.admin, c.id, s"/admin/rounds/$r/review?status=dq&type=rated&page=2"))
          ok
        } -> retiredLog(status(get(app, c.jurors.head, c.id, s"/admin/rounds/$r/review")))
        val conflicts =
          retiredLog(status(get(app, c.organizer, c.id, s"/admin/rounds/$r/conflicts?from=stat&status=active")))
        val refusedConflicts = retiredLog(status(get(app, c.jurors.head, c.id, s"/admin/rounds/$r/conflicts")))
        val lines = listVersion(c, Round.findById(r).get)
        val sourceLines =
          retiredLog(status(get(app, c.organizer, c.id, s"/admin/rounds/source/$lines?show=all&status=active")))
        val refusedLines = retiredLog(status(get(app, c.jurors.head, c.id, s"/admin/rounds/source/$lines")))
        val editRound =
          retiredLog(status(get(app, c.admin, c.id, s"/admin/rounds/edit?id=$r&contestId=${c.id}&from=info")))
        val refusedEdit = retiredLog(status(get(app, c.organizer, c.id, s"/admin/rounds/edit?id=$r&contestId=${c.id}")))
        // another contest's round and a missing one: Add round of the address's contest, as before, the line without a
        // roundId (never the request's id unchecked)
        val foreign = roundIn(phaseContest("WLE", "Nepal"), Phase.Ready).getId
        def toNew(id: Long) = retiredLog {
          val res = get(app, c.admin, c.id, s"/admin/rounds/edit?id=$id&contestId=${c.id}")
          (status(res), redirectLocation(res))
        }
        val foreignEdit = toNew(foreign)
        val missingEdit = toNew(Long.MaxValue)
        val noRound = Seq(s"retired_round_page name=edit-round accountId=${c.admin.getId} contestId=${c.id}")
        val info = retiredLog(status(get(app, c.organizer, c.id, s"/admin/rounds/$r/info?status=active")))
        val refusedInfo = retiredLog(status(get(app, c.jurors.head, c.id, s"/admin/rounds/$r/info")))
        val sourceEdit = retiredLog(status(get(app, c.admin, c.id, s"/admin/rounds/$r/source/edit?from=review")))
        val refusedSourceEdit = retiredLog(status(get(app, c.organizer, c.id, s"/admin/rounds/$r/source/edit")))
        (used._1 === SEE_OTHER) and (used._2 === line("review", c.admin)) and
          (refused._1 === FORBIDDEN) and (refused._2 must beEmpty) and
          (conflicts._1 === SEE_OTHER) and (conflicts._2 === line("conflicts", c.organizer)) and
          (refusedConflicts._1 === FORBIDDEN) and (refusedConflicts._2 must beEmpty) and
          (sourceLines._1 === SEE_OTHER) and (sourceLines._2 === line("source-lines", c.organizer)) and
          (refusedLines._1 === NOT_FOUND) and (refusedLines._2 must beEmpty) and
          (editRound._1 === SEE_OTHER) and (editRound._2 === line("edit-round", c.admin)) and
          (refusedEdit._1 === FORBIDDEN) and (refusedEdit._2 must beEmpty) and
          (foreignEdit._1 === ((SEE_OTHER, Some(s"/admin/rounds/new?contestId=${c.id}")))) and
          (foreignEdit._2 === noRound) and
          (missingEdit._1 === ((SEE_OTHER, Some(s"/admin/rounds/new?contestId=${c.id}")))) and
          (missingEdit._2 === noRound) and
          (info._1 === SEE_OTHER) and (info._2 === line("round-info", c.organizer)) and
          (refusedInfo._1 === FORBIDDEN) and (refusedInfo._2 must beEmpty) and
          (sourceEdit._1 === SEE_OTHER) and (sourceEdit._2 === line("source-edit", c.admin)) and
          (refusedSourceEdit._1 === FORBIDDEN) and (refusedSourceEdit._2 must beEmpty)
      }
    }
  }
}
