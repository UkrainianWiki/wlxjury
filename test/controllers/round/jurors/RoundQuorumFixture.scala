package controllers
package round.jurors

import db.scalikejdbc._
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import play.api.test.Helpers._
import scalikejdbc._
import services.TestRoundServices
import services.distribution.{RoundQuorum, RoundRebalanceHandler, RoundRebalanceService}
import services.series.{ContestSeries, SeriesAdmins}
import testkit.AppRequests
import testkit.AppRequests.route
import testkit.SignIn._
import testkit.TestData
import testkit.TestData.{addContestFiles, member}
import testkit.{AuthzCast, Unique}
import ua.org.wikimedia.wlx.jury.Image

import java.time.Year
import scala.concurrent.Future

/** The contests, rounds and accounts, the requests and the counts of [[RoundQuorumAuthorizationSpec]] and
  * [[RoundQuorumAuthorizationReadSpec]].
  */
private[jurors] object RoundQuorumFixture extends TestDb {

  private implicit val autoSession: DBSession = AutoSession

  private val thisYear = Year.now().getValue

  /** @param now   the contest of this year, in a series: three jurors, a round of 2 jurors per file
    * @param old   the series' 2019 contest: a round of one juror
    * @param other another contest with its admin and a round
    */
  final case class Fixture(now: Long, old: Long, other: Long, round: Round, oldRound: Round, otherRound: Round,
      cast: AuthzCast)

  def setUp(): Fixture = {
    import org.specs2.matcher.MustThrownMatchers._
    // the cast's tag: root, made first, at the cast's `root<tag>@example.com` (the cast has no root of its own)
    val tag = Unique.tag()
    val root =
      TestData.createAccountIn(User("Root", AuthzCast.email("root" + tag), None, Set(User.ROOT_ROLE), isRoot = true))
    val seriesId = ContestSeries.createSeriesTx(Unique.name("Nepal"), Some("wlm"), Some("Nepal"), None, root.getId)
      .toOption.get
    val Seq(old, now) = Seq(2019, thisYear).map { y =>
      val c = TestData.insertContest("Wiki Loves Monuments", y, "Nepal")
      ContestSeries.setSeries(c.getId, Some(seriesId), root.getId, None)
      TestDb.setSource(c.getId, Some(s"Images from ${c.name} $y"))
      val imgs = Unique.pageIds(4).zipWithIndex.map { case (p, i) =>
        Image(p, s"File:C${c.getId}-${i + 1}.jpg", None, None, 3000, 2000, Some(s"12-345-${i + 1}"))
      }
      addContestFiles(c.getId, imgs)
      c.getId
    }
    val other = newContest().getId
    val cast = AuthzCast(now, other, jurors = (1 to 3).map(i => s"juror$i"), inactive = AuthzCast.Inactive.NoRole(),
      others = Seq("admin", "jury"), root = false, tag = tag)
    val members = cast.create()
    val (jurors, otherJuror) = (members.jurors, members.otherJuror.get)
    val oldJuror = member(cast.email("old-juror"), "jury", old)
    val sa = member(cast.email("series"), "organizer", now)
    SeriesAdmins.grant(root, seriesId, sa.getId, None, None) must beRight
    UserContestJdbc.delete(sa.getId, now)
    val service = TestRoundServices.roundService()
    val round =
      service.createNewRound(Round(None, 0, Some("Open"), now, distribution = 2, active = true), jurors.map(_.getId))
    val oldRound = service.createNewRound(Round(None, 0, Some("Old"), old, active = true), Seq(oldJuror.getId))
    val otherRound = service.createNewRound(Round(None, 0, Some("Other"), other, active = true), Seq(otherJuror.getId))
    Fixture(now, old, other, Round.findById(round.getId).get, oldRound, otherRound, cast)
  }

  /** The contest given, else the series' old contest for its juror (`old-juror<tag>@`); the cast's for everyone else.
    */
  private def contestOf(f: Fixture, email: Option[String], contest: Option[Long]): Option[Long] =
    contest.orElse(Option.when(email.exists(_.startsWith("old-")))(f.old))

  def get(app: Application, f: Fixture, email: Option[String], path: String, contest: Option[Long] = None)(
      implicit requests: AppRequests)
      : Future[Result] =
    route(app, FakeRequest(GET, path).signedInTo(f.cast, email, contestOf(f, email, contest)).withCSRFToken).get

  def post(app: Application, f: Fixture, email: Option[String], r: Long, body: Seq[(String, String)],
      contest: Option[Long] = None, query: String = "")(implicit requests: AppRequests): Future[Result] = {
    val req = FakeRequest(POST, s"/admin/rounds/$r/quorum$query").withFormUrlEncodedBody(body: _*)
    route(app, req.signedInTo(f.cast, email, contestOf(f, email, contest)).withCSRFToken).get
  }

  /** "Jurors and voting" with the preview of `to`; the old preview's address; the round's File rules. */
  def page(r: Long, to: Option[Int] = None): String = s"/admin/rounds/$r/jurors" + to.fold("")(n => s"?perFile=$n")
  def old(r: Long, to: Option[Int] = None): String = s"/admin/rounds/$r/quorum" + to.fold("")(n => s"?to=$n")
  def form(r: Long, contest: Long): String = s"/admin/rounds/$r/rules"

  /** The form's fields as the page shows them, for N `to`. */
  def body(round: Round, to: Int): Seq[(String, String)] = {
    val fresh = Round.findById(round.getId).get
    Seq("from" -> fresh.distribution.toString, "to" -> to.toString,
      "jury" -> RoundRebalanceService.signature(RoundRebalanceService.juryOf(fresh).jurors),
      "outcome" -> RoundQuorum.preview(fresh, Some(to)).plan.fold("-")(_.outcome))
  }

  /** The rebalance jobs of the fixture's contests: other examples' jobs stay (testing practices §2.1a). */
  def rebalanceJobs(f: Fixture): Long =
    sql"""SELECT COUNT(*) FROM job WHERE kind = ${RoundRebalanceHandler.Kind}
          AND contest_id IN (${f.now}, ${f.old}, ${f.other})""".map(_.long(1)).single().getOrElse(0L)

  /** The change log of the fixture's contests. */
  def changeCount(f: Fixture): Long =
    sql"SELECT COUNT(*) FROM contest_change WHERE contest_id IN (${f.now}, ${f.old}, ${f.other})"
      .map(_.long(1)).single().getOrElse(0L)

  def distribution(r: Long): Int = Round.findById(r).get.distribution

  /** The round form's "Change…" link, as rendered (its id attribute). */
  val FormLink = "id=\"round-quorum-form-link\""
}
