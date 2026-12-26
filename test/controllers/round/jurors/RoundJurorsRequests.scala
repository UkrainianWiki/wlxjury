package controllers
package round.jurors

import db.scalikejdbc._
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import services.distribution.RoundRebalanceService
import testkit.SignIn._
import testkit.{AppDbSpecBase, RoundPhaseFixtures, TestData, Unique}

import scala.concurrent.Future

/** "Jurors and voting"'s requests as the page sends them ([[RoundJurorsPageSpec]], [[RoundJurorsStatementsSpec]],
  * [[RoundJurorsOwnAppSpec]]).
  */
trait RoundJurorsRequests { this: AppDbSpecBase with RoundPhaseFixtures =>

  protected def jurorsPath(r: Round) = s"/admin/rounds/${r.getId}/jurors"
  protected def textsPath(r: Round) = s"/admin/rounds/${r.getId}/jurors/texts"

  protected def signed[A](request: FakeRequest[A], user: Option[User], current: Option[Long]): FakeRequest[A] =
    user.fold(request)(request.signedInAs(_, current))

  protected def get(app: Application, user: Option[User], path: String, current: Option[Long] = None,
      flash: Seq[(String, String)] = Nil): Future[Result] =
    route(app, signed(FakeRequest(GET, path), user, current).withFlash(flash: _*).withCSRFToken).get

  protected def doc(result: Future[Result]): Document = Jsoup.parse(contentAsString(result))

  protected def get_(app: Application, user: User, r: Round): Future[Result] = get(app, Some(user), jurorsPath(r))

  protected def texts(directions: String, note: String, deadline: String): Seq[(String, String)] =
    Seq("directions" -> directions, "coordinatorNote" -> note, "deadline" -> deadline)

  protected def post(app: Application, user: Option[User], r: Round, body: Seq[(String, String)],
      current: Option[Long] = None): Future[Result] =
    route(app,
      signed(FakeRequest(POST, textsPath(r)).withFormUrlEncodedBody(body: _*), user, current).withCSRFToken).get

  protected val Shares = "Each juror's share changed. Check the directions and the deadline below."

  /** A juror of the contest in none of its rounds: the one to add. */
  protected def candidate(c: PhaseContest): User = {
    val email = Unique.email("candidate")
    TestData.createAccount(User(email, email, None, Set("jury"), Some("hash"), c.contest.id))
  }

  protected def postTo(app: Application, user: User, path: String, body: (String, String)*): Future[Result] =
    route(app, signed(FakeRequest(POST, path).withFormUrlEncodedBody(body: _*), Some(user), None).withCSRFToken).get

  protected def votes(r: Round, u: User): Long =
    sql"SELECT COUNT(*) FROM vote WHERE round_id = ${r.getId} AND jury_id = ${u.getId}"
      .map(_.long(1)).single().getOrElse(0L)

  protected def jury(r: Round): String = RoundRebalanceService.signature(
    RoundRebalanceService.juryOf(roundDao.findById(r.getId).get).jurors)
}
