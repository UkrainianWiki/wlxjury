package controllers
package gallery.votes

import db.scalikejdbc._
import flow.Phase
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import play.api.test.Helpers._
import scalikejdbc._
import services.RoundService
import services.RoundService.{RatingChange, RatingSaved}
import testkit.AppRequests
import testkit.AppRequests.route
import testkit.RoundPhaseFixtures
import testkit.SignIn._
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury.Vote

import java.time.{LocalDate, ZoneOffset}
import scala.concurrent.Future

/** The ratings, the rounds' changes, the vote requests and the pages of [[VoteRatingGuardSpec]] and
  * [[VoteRatingGuardReadSpec]], and the latter's contest: a round in each state its examples read. Of any spec's
  * contest (its `RoundPhaseFixtures`).
  */
private[votes] object VoteRatingGuardFixture extends TestDb with RoundPhaseFixtures {

  // the fixture's reads, as the specs' bases' session (testkit.DbSpec)
  private implicit val s: DBSession = AutoSession

  val Rated5: Rates = Round.ratesById(5)
  val Rated10: Rates = Round.ratesById(10)

  def stored(r: Round): Round = Round.findById(r.getId).get

  def rows(r: Round, juror: User): Seq[Vote] = rows(r, juror, s)

  /** [[rows]] on `session`: a caller's own transaction's, so that a read inside it takes no second connection of the
    * pool.
    */
  def rows(r: Round, juror: User, session: DBSession): Seq[Vote] =
    VoteJdbc.byRound(r.getId)(session).filter(_.juryId == juror.getId)

  def rateOf(r: Round, juror: User, pageId: Long): Option[Int] =
    VoteJdbc.findBy(pageId, juror.getId, r.getId).map(_.rate)

  /** The round's rating changed on "Jurors and voting" (task 8's save), as its admin. */
  def change(c: RoundPhaseFixtures#PhaseContest, r: Round, rates: Rates, criteria: Option[Seq[Long]] = None): Round = {
    import org.specs2.matcher.MustThrownMatchers._
    RoundService.saveRating(r.getId, c.admin.id, RatingChange(rates = Some(rates), criteria = criteria)) must_===
      RatingSaved.Saved(ratingChanged = true)
    stored(r)
  }

  /** Given `rates` (and criteria) before any change: as set up, no log entry. */
  def ratedAs(r: Round, rates: Rates, criteria: Seq[Long] = Nil): Round = {
    DB.localTx { implicit s =>
      Round.updateRates(r.getId, rates)
      RoundCriterion.insert(r.getId, criteria)
    }
    stored(r)
  }

  def criteria(n: Int): Seq[Long] = CriterionJdbc.all().take(n).map(_.id)

  def signed[A](request: FakeRequest[A], user: User, c: RoundPhaseFixtures#PhaseContest): FakeRequest[A] =
    request.signedInAs(user, Some(c.id))

  /** The gallery's tile vote (tile-votes.js): `rates` in the query, the token in the header. */
  def tileVote(app: Application, c: RoundPhaseFixtures#PhaseContest, juror: User, r: Round, pageId: Long, rate: Int,
      rates: Option[String], criterion: Option[Long] = None)(implicit requests: AppRequests): Future[Result] = {
    val query = (rates.map("rates=" + _) ++ criterion.map("criteria=" + _)).mkString("&")
    val path = s"/rate/round/${r.getId}/pageid/$pageId/select/$rate" + (if (query.isEmpty) "" else "?" + query)
    route(app,
      signed(FakeRequest(POST, path), juror, c).withHeaders("X-Requested-With" -> "XMLHttpRequest").withCSRFToken).get
  }

  /** The large view's vote form (large-view.js): `rates` a field of the form, beside its CSRF token. */
  def largeVote(app: Application, c: RoundPhaseFixtures#PhaseContest, juror: User, r: Round, pageId: Long, rate: Int,
      rates: Option[String], criterion: Option[Long] = None)(implicit requests: AppRequests): Future[Result] = {
    val path = s"/large/round/${r.getId}/pageid/$pageId/select/$rate" + criterion.fold("")(id => s"?criteria=$id")
    route(app,
      signed(FakeRequest(POST, path), juror, c).withFormUrlEncodedBody(rates.map("rates" -> _).toSeq: _*)
        .withCSRFToken)
      .get
  }

  def error(result: Future[Result]): String = (contentAsJson(result) \ "error").as[String]

  /** The page at `path`, its status checked as a spec's expectation (a failure of the example). */
  def get(app: Application, c: RoundPhaseFixtures#PhaseContest, user: User, path: String)(implicit
      requests: AppRequests): Document = {
    import org.specs2.matcher.MustThrownMatchers._
    val result = route(app, signed(FakeRequest(GET, path), user, c).withCSRFToken).get
    status(result) aka path must_== OK
    Jsoup.parse(contentAsString(result))
  }

  def gallery(app: Application, c: RoundPhaseFixtures#PhaseContest, viewer: User, r: Round, juror: User)(implicit
      requests: AppRequests): Document =
    get(app, c, viewer, s"/gallery/round/${r.getId}/user/${juror.getId}/page/1")

  def notice(page: Document): Option[Element] = Option(page.getElementById("rating-changed-notice"))

  def today: String = LocalDate.now(ZoneOffset.UTC).toString

  /** [[VoteRatingGuardReadSpec]]'s contest: its rounds, each in the state of the examples that read it, nothing voted.
    *
    * @param open            open, its rating never changed
    * @param stopped         stopped
    * @param held            open, held for its jurors (paused)
    * @param jurorStopped    open, its first juror stopped on it
    * @param rated5          open, given a 1-5 rating before any change (no log entry)
    * @param changed5        open, changed to a 1-5 rating
    * @param commentsOnly    open, changed to comments only
    * @param changed5Rated10 open, changed to a 1-5 rating, then given 1-10 by another path (no log entry)
    * @param madeBinary      open, given a 1-5 rating, then changed to yes/no
    * @param other           another contest ("WLE", Poland)
    * @param outside         a juror of the contest who is not the rounds'
    */
  final case class Fixture(c: PhaseContest, open: Round, stopped: Round, held: Round, jurorStopped: Round,
      rated5: Round, changed5: Round, commentsOnly: Round, changed5Rated10: Round, madeBinary: Round,
      other: PhaseContest, outside: User)

  def build(): Fixture = {
    val c = phaseContest()
    val open = roundIn(c, Phase.Open)
    val stopped = roundIn(c, Phase.Stopped)
    val held = roundIn(c, Phase.HeldOpen)
    val jurorStopped = roundIn(c, Phase.Open)
    TestData.setRoundUserActive(jurorStopped.getId, c.jurors.head.getId, active = false)
    val rated5 = ratedAs(roundIn(c, Phase.Open), Rated5)
    val changed5 = change(c, roundIn(c, Phase.Open), Rated5)
    val commentsOnly = change(c, roundIn(c, Phase.Open), Round.commentsOnlyRound)
    // written since by another path than the section's, which logs no `rating` entry
    val changed5Rated10 = ratedAs(change(c, roundIn(c, Phase.Open), Rated5), Rated10)
    val madeBinary = change(c, ratedAs(roundIn(c, Phase.Open), Rated5), Round.binaryRound)
    val other = phaseContest("WLE", "Poland")
    val outsideEmail = Unique.email("outside.juror")
    val outside = TestData.createAccount(User(outsideEmail, outsideEmail, None, Set("jury"), Some("hash"), c.contest.id))
    Fixture(c, open, stopped, held, stored(jurorStopped), rated5, changed5, commentsOnly, changed5Rated10, madeBinary,
      other, outside)
  }
}
