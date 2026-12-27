package controllers
package round.header

import db.scalikejdbc._
import flow.Phase
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.Application
import play.api.i18n.{Lang, Messages, MessagesApi}
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import play.api.test.Helpers._
import scalikejdbc.{AutoSession, DBSession}
import testkit.AppRequests
import testkit.AppRequests.route
import testkit.RoundPhaseFixtures

import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import scala.concurrent.Future

/** The contest of three rounds, the round's tabs and the page requests of [[RoundFrameSpec]] and
  * [[RoundFrameReadSpec]].
  */
private[header] object RoundFrameFixture extends TestDb with RoundPhaseFixtures {

  // the fixture's reads, as the specs' bases' session (testkit.DbSpec)
  private implicit val s: DBSession = AutoSession

  /** A contest of three rounds: open, stopped and one held in review (being set up, its files checked). */
  final case class Three(c: PhaseContest, open: Round, stopped: Round, ready: Round) {
    def all: Seq[Round] = Seq(open, stopped, ready)
  }

  def three(): Three = {
    val c = phaseContest()
    val open = roundIn(c, Phase.Open)
    val stopped = roundIn(c, Phase.Stopped)
    val ready = roundIn(c, Phase.Ready)
    def stored(r: Round) = roundDao.findById(r.getId).get
    Three(c, stored(open), stored(stopped), stored(ready))
  }

  /** The tabs, each with the round page that is its address (the round form is File rules for those who administer the
    * round) and the help line's key and topic for a round given out.
    */
  final case class Tab(id: String, origin: RoundOrigin, helpKey: String, topic: String)
  val Rules: Tab = Tab("rules", RoundOrigin.Rules, "round.rules.help", "edit-round")
  val Files: Tab = Tab("files", RoundOrigin.Review, "round.files.help", "review")
  val Jurors: Tab = Tab("jurors", RoundOrigin.Jurors, "round.jurors.help", "jurors-and-voting")
  val Stat: Tab = Tab("stat", RoundOrigin.Stat, "round.stat.help", "statistics")
  val AdminTabs: Seq[Tab] = Seq(Rules, Files, Jurors, Stat)
  // an organizer's File rules in the frame too since design D's step 5, task B3 (Round info's own bar before)
  val OrganizerTabs: Seq[Tab] = Seq(Rules, Files, Stat)

  def url(tab: Tab, r: Round, filter: RoundsFilter = RoundsFilter.Default): String =
    RoundOrigin.url(tab.origin, r, filter)

  def params(url: String): Map[String, String] =
    url.split('?').drop(1).headOption.toSeq.flatMap(_.split('&')).map { kv =>
      val Array(k, v) = kv.split("=", 2)
      k -> URLDecoder.decode(v, StandardCharsets.UTF_8)
    }.toMap

  def en(app: Application): Messages = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))

  def get(app: Application, user: User, path: String)(implicit requests: AppRequests): Future[Result] =
    route(app, FakeRequest(GET, path).withSession(Secured.UserName -> user.email).withCSRFToken).get

  /** The page at `path`, its status checked as a spec's expectation (a failure of the example). */
  def page(app: Application, user: User, path: String)(implicit requests: AppRequests): Document = {
    import org.specs2.matcher.MustThrownMatchers._
    val result = get(app, user, path)
    status(result) aka s"GET $path" must_== OK
    Jsoup.parse(contentAsString(result))
  }
}
