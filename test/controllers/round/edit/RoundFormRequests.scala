package controllers
package round.edit

import db.scalikejdbc._
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import services.TestRoundServices
import testkit.{AppDbSpecBase, RoundFormSource, RoundPhaseFixtures}
import ua.org.wikimedia.wlx.jury.ContestJury

import java.util.UUID
import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** The round form's contest, rounds and saves as the page posts them ([[RoundFormRefusalSpec]],
  * [[RoundFormRefusalLockSpec]]).
  */
trait RoundFormRequests { this: AppDbSpecBase with RoundPhaseFixtures =>

  /** A Ukrainian contest (its round form has the regions menu): files 1-4 small (0.8 Mpx), 5-8
    * large (6 Mpx) in its category, two jurors and a third outside every round, an organizer and an
    * admin; another contest with its own admin.
    */
  protected def setUp(): PhaseContest =
    phaseContest(jurors = 3, adminJuror = false, root = false, other = Some("WLE" -> "Ukraine"))

  protected def admin(implicit c: PhaseContest): User = c.admin

  /** A round held in review (its files matched, no juror), with `filters`. */
  protected def inReview(contest: ContestJury, round: Round = null): Round = {
    val r = Option(round).getOrElse(Round(None, 0, Some("Semi"), contest.getId, active = true))
    roundDao.findById(TestRoundServices.roundService().submit(r, Nil, None, review = true).round.getId).get
  }

  protected def request(method: String, email: String, path: String, body: Seq[(String, String)]) =
    FakeRequest(method, path).withFormUrlEncodedBody(RoundFormSource.withSource(body): _*)
      .withSession(Secured.UserName -> email).withCSRFToken

  protected def save(app: Application, email: String, body: (String, String)*): Future[Result] =
    route(app, request(POST, email, "/admin/rounds/save", body)).get

  /** An existing round's fields, its rating as the page posts it (the vote type and a rating's maximum), with `extra`
    * replacing or adding; an older page's `rates` in `extra` replaces both.
    */
  protected def edit(r: Round, extra: (String, String)*): Seq[(String, String)] = {
    val base = Seq("id" -> r.getId.toString, "number" -> r.number.toString, "name" -> r.name.getOrElse(""),
      "contest" -> r.contestId.toString, "roles" -> "jury", "distribution" -> "0",
      "minMpx" -> "No", "minSize" -> "No", "mediaType" -> "all") ++ RatingChoice.fields(r.rates.id).toSeq
    val rating = if (extra.exists(_._1 == "rates")) Set("voteType", "maxRate") else Set.empty[String]
    // a round given out: a section's own form of File rules (task B5 of
    // docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md), Name and track's unless `extra` names another
    val section = Option.when(Round.findById(r.getId).exists(RoundEditState.givenOut) && !extra.exists(_._1 == "section"))(
      "section" -> "name")
    base.filterNot(f => extra.exists(_._1 == f._1) || rating(f._1)) ++ section ++ extra
  }

  /** The new-round form's fields, with `extra` replacing or adding. */
  protected def newRound(contest: ContestJury, token: String, extra: (String, String)*): Seq[(String, String)] = {
    val base = Seq("number" -> "0", "name" -> "Final", "contest" -> contest.getId.toString, "roles" -> "jury",
      "rates" -> "1", "minMpx" -> "No", "minSize" -> "No", "mediaType" -> "all", "submitToken" -> token)
    base.filterNot(f => extra.exists(_._1 == f._1)) ++ extra
  }

  protected def token() = UUID.randomUUID().toString

  protected def doc(result: Future[Result]): Document = Jsoup.parse(contentAsString(result))

  /** The summary's lines: (the link's target, the line's text). */
  protected def summary(page: Document): Seq[(String, String)] =
    page.select("#round-form-errors li").asScala.toSeq.map(li => li.select("a").attr("href") -> li.text)
}
