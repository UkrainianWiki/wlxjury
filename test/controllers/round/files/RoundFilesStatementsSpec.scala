package controllers
package round.files

import controllers.round.files.RoundListVersions.L
import flow.Phase
import play.api.Application
import play.api.mvc.AnyContentAsEmpty
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import services.distribution.RoundImageCheckHandler
import services.jobs.JobJdbc
import testkit.RoundPhaseFixtures.Who
import testkit.SignIn._
import testkit.{AppDbSpec, RoundPhaseFixtures, SerialGroup}

import scala.collection.mutable.ListBuffer
import scala.concurrent.Future

/** What Matching files' GETs read, by the statements they run on the app's threads: the examples of
  * [[RoundFilesLinesSpec]] and [[RoundFilesPageSpec]] that count a request's statements, in a spec of their own so that
  * those two stay out of the serial group (testing practices §2.7). Each with its spec's fixture, requests and
  * expectations: the In-the-round tab reads no line of a list still being looked up, the lines tab reads the lines and
  * no gallery, and root's first tab alone reads the latest repair of the round's file list.
  */
class RoundFilesStatementsSpec extends AppDbSpec with RoundPhaseFixtures with RoundListVersions with SerialGroup {

  override protected def serialReason: String =
    "counts the statements of requests to the app, run on its threads, by ScalikeJDBC's JVM-wide listener"

  private def signed(who: Who, base: FakeRequest[AnyContentAsEmpty.type]) =
    who.user.fold(base)(base.signedInAs(_, who.current)).withCSRFToken

  private def get(app: Application, who: Who, path: String): Future[Result] =
    route(app, signed(who, FakeRequest(GET, path))).get

  private def files(r: Long) = s"/admin/rounds/$r/files"
  private def tab(r: Long) = s"${files(r)}?tab=lines"
  private def old(version: Long) = s"/admin/rounds/source/$version"

  /** The statements of `who`'s GET of `path`, after a first GET that warms what is cached. */
  private def statements(app: Application, who: Who, path: String): Seq[String] = {
    status(get(app, who, path)) // the first request warms what is cached
    val seen = ListBuffer.empty[String]
    val previous = GlobalSettings.queryCompletionListener
    GlobalSettings.queryCompletionListener = (sql, params, ms) => {
      seen.synchronized(seen += (sql + " " + params.mkString("[", ", ", "]"))); previous(sql, params, ms)
    }
    try status(get(app, who, path))
    finally GlobalSettings.queryCompletionListener = previous
    seen.synchronized(seen.toList)
  }

  /** A page of a list's lines: the lines' own read (not the summaries' counts). */
  private def readsLines(s: Seq[String]): Boolean = s.exists(_.contains("round_source_input i LEFT JOIN"))

  "the lines tab of Matching files" should {

    "leave the In-the-round tab as it was while a list is still being looked up: no line of the list read [Review Focus 5]" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = viewers(c)
        val round = roundIn(c, Phase.Ready)
        val r = round.getId
        version(c, round, five(c).take(1) ++ Seq(L("File:Later.jpg", "pending"), L("File:Later 2.jpg", "pending")))
        readsLines(statements(app, a.admin, files(r))) must beFalse
      }
    }

    "read the lines only for its own tab, and no gallery for it; the statements per GET printed for the report [each tab reads its own data]" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = viewers(c)
        val round = roundIn(c, Phase.Open)
        val r = round.getId
        val v = version(c, round, five(c))
        def gallery(s: Seq[String]) = s.count(q => q.contains("ri.status = ?") && q.contains("[" + r))
        val inAdmin = statements(app, a.admin, files(r))
        val inOrg = statements(app, a.organizer, files(r))
        val linesAdmin = statements(app, a.admin, tab(r))
        val linesOrg = statements(app, a.organizer, tab(r))
        val oldAdmin = statements(app, a.admin, old(v))
        val oldOrg = statements(app, a.organizer, old(v))
        println(
          s"statements per GET: tab=in admin ${inAdmin.size}, organizer ${inOrg.size}; tab=lines admin ${linesAdmin.size}, " +
            s"organizer ${linesOrg.size}; /admin/rounds/source/{id} admin ${oldAdmin.size}, organizer ${oldOrg.size}"
        )
        (readsLines(inAdmin) must beFalse) and (readsLines(inOrg) must beFalse) and
          (readsLines(linesAdmin) must beTrue) and (readsLines(linesOrg) must beTrue) and
          (gallery(linesAdmin) === 0) and (gallery(linesOrg) === 0) and (gallery(inAdmin) must beGreaterThan(0))
      }
    }
  }

  "root's repair of the round's file list [task 7]" should {

    "read the latest repair's state for root on the first tab only" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = viewers(c)
        val r = roundIn(c, Phase.Stopped)
        val id = r.getId
        def repairs(s: Seq[String]) = s.count(_.contains(RoundImageCheckHandler.Kind))
        // a repair queued and never run, the state the counts name (one repair queued); no POST runs
        JobJdbc.insert(RoundImageCheckHandler.roundJob(id, c.id, c.root), owner = None)
        val rootFirst = repairs(statements(app, a.root, files(id)))
        val rootDeleted = repairs(statements(app, a.root, s"${files(id)}?tab=deleted"))
        val adminFirst = repairs(statements(app, a.admin, files(id)))
        (rootFirst === 1) and (rootDeleted === 0) and (adminFirst === 0)
      }
    }
  }
}
