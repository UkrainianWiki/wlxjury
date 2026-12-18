package controllers
package round.list

import db.scalikejdbc._
import org.intracer.wmua._
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.specs2.matcher.MustThrownMatchers
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import play.api.test.Helpers._
import testkit.{AuthzCast, TestData}

import scala.concurrent.Future

/** The contests, rounds and accounts that [[RoundsFilterSpec]] and [[RoundsFilterReadSpec]] read, and
  * their page requests.
  */
private[list] object RoundsFilterPages extends TestDb with MustThrownMatchers {

  case class Fixture(
      a: ContestJury,
      b: ContestJury,
      pre: Round, // 1: yes/no, stopped
      stars: Round, // 2: 1-5 rating, active
      criteria: Round, // 3: 1-10 rating, stopped
      comments: Round, // 4: comments only, active
      fin: Round, // 5: yes/no, active
      roundB: Round, // contest B's yes/no round, active
      admin: User,
      organizer: User,
      juror: User,
      adminB: User
  )

  def build(): Fixture = {
    val a = TestData.insertContest(None, "WLM", 2026, "Ukraine")
    val b = TestData.insertContest(None, "WLE", 2026, "Ukraine")
    def round(c: ContestJury, n: Int, name: String, rates: Rates, active: Boolean) =
      TestData.insertRound(Round(None, n, Some(name), contestId = c.getId, rates = rates, active = active))
    val pre = round(a, 1, "Pre", Round.binaryRound, active = false)
    val stars = round(a, 2, "Stars", Round.rateRounds.find(_.id == 5).get, active = true)
    val criteria = round(a, 3, "Criteria", Round.rateRounds.find(_.id == 10).get, active = false)
    val comments = round(a, 4, "Comments", Round.commentsOnlyRound, active = true)
    val fin = round(a, 5, "Final", Round.binaryRound, active = true)
    val roundB = round(b, 1, "Other contest", Round.binaryRound, active = true)
    val cast = AuthzCast(a.getId, b.getId, root = false).create()
    val juror = cast.juror
    val images = (1L to 2L).map(id => Image(id, s"File:Image$id.jpg", None, None, 640, 480, Some(s"12-345-$id")))
    imageDao.batchInsert(images)
    for (r <- Seq(pre, stars, fin)) {
      TestData.addRoundUsers(r, Seq(RoundUser(r.getId, juror.getId, "jury", active = true)))
      selectionDao.batchInsert(images.map(i => Vote(i, juror, r, 0)))
    }
    Fixture(a, b, pre, stars, criteria, comments, fin, roundB, cast.admin.get, cast.organizer, juror, cast.otherAdmin)
  }

  def get(app: Application, viewer: User, path: String): Future[Result] =
    route(app, FakeRequest(GET, path).withSession(Secured.UserName -> viewer.email).withCSRFToken).get

  def page(app: Application, viewer: User, path: String): Document = {
    val result = get(app, viewer, path)
    status(result) aka path must_== OK
    Jsoup.parse(contentAsString(result))
  }

  def rounds(f: Fixture, query: String = "") = s"/admin/rounds?contestId=${f.a.getId}$query"
}
