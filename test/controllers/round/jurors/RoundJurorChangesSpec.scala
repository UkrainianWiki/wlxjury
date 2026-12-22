package controllers
package round.jurors

import controllers.round.jurors.RoundJurorChangesFixture.{entries, fixture, line}
import db.scalikejdbc._
import org.jsoup.Jsoup
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import testkit.{AppDbSpec, LogCapture, SerialGroup}

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** A round stopped, started again, or closed by creating the next round, by an account that judges
  * it (the maintainer's decision of 2026-11-24, with the conflict-of-interest rule): a
  * `contest_change` entry of the round's kind and a WARN line on `security.authz` (ids only); none
  * when an admin who doesn't judge the round does the same. The round's statistics page shows the
  * entries, with who, to those who see its organiser view and to an admin who judges the open round (the maintainer,
  * 2026-12-10), not to an organizer who judges it. The examples without the Play app are in
  * [[RoundJurorChangesDbSpec]].
  */
class RoundJurorChangesSpec extends AppDbSpec with SerialGroup {
  override protected def serialReason: String =
    "empties the tables inside an example or a fixture"

  private def setRound(app: Application, by: User, round: Round, active: Boolean): Future[Result] =
    route(app,
      FakeRequest(POST, "/admin/setround")
        .withFormUrlEncodedBody("currentId" -> round.getId.toString, "setActive" -> active.toString)
        .withSession(Secured.UserName -> by.email)
        .withCSRFToken)
      .get

  private def statPage(app: Application, viewer: User, round: Round) =
    Jsoup.parse(contentAsString(route(app,
      FakeRequest(GET, s"/roundstat/${round.getId}")
        .withSession(Secured.UserName -> viewer.email).withCSRFToken)
      .get))

  "a round's open state changed by a juror of it" should {

    "be logged on stop and on start again, with an entry each, and none for an admin who doesn't judge it" in {
      testDbApp { app =>
        val f = fixture()
        val (codes, logs) = LogCapture.everyThread("security.authz") {
          Seq(
            status(setRound(app, f.adminJ, f.round, active = false)),
            status(setRound(app, f.adminJ, f.round, active = true)),
            // the same twice: no change, nothing logged
            status(setRound(app, f.adminJ, f.round, active = true)),
            status(setRound(app, f.admin, f.round, active = false)),
            status(setRound(app, f.admin, f.round, active = true)))
        }
        (codes.forall(_ == SEE_OTHER) must beTrue) and
          (entries(f).map(e => (e.kind, e.actorId, (e.detail \ "number").asOpt[Long])) === Seq(
            (ContestChangeJdbc.RoundJurorStopped, f.adminJ.getId, Some(1L)),
            (ContestChangeJdbc.RoundJurorReopened, f.adminJ.getId, Some(1L)))) and
          (logs("security.authz") === Seq(
            line(ContestChangeJdbc.RoundJurorStopped, f.adminJ, f),
            line(ContestChangeJdbc.RoundJurorReopened, f.adminJ, f))) and
          // a contest's own kinds only for an undo's "changed since"
          (ContestChangeJdbc.latestOf(Seq(f.contest.getId)) must beEmpty)
      }
    }

    "show on the round's statistics with who, to those who see its organiser view and to an admin who judges the open round (2026-12-10)" in {
      testDbApp { app =>
        val f = fixture()
        status(setRound(app, f.adminJ, f.round, active = false)) === SEE_OTHER
        // stopped: closed, so its jurors see its organiser view too
        val closed = statPage(app, f.admin, f.round)
        val closedJ = statPage(app, f.adminJ, f.round)
        status(setRound(app, f.adminJ, f.round, active = true)) === SEE_OTHER
        val open = statPage(app, f.admin, f.round)
        val openJ = statPage(app, f.adminJ, f.round)
        (closed.select("#round-juror-changes li").eachText().asScala.map(_.replaceFirst("^.* UTC — ", "")) ===
          Seq("stopped by Admin Juror, a juror of this round")) and
          (closedJ.select("#round-juror-changes li").size === 1) and
          (open.select("#round-juror-changes li.round-juror-change").eachAttr("data-kind").asScala ===
            Seq(ContestChangeJdbc.RoundJurorReopened, ContestChangeJdbc.RoundJurorStopped)) and
          // an admin who judges the open round administers it: the entries as the admin's (was none)
          (openJ.select("#round-juror-changes li").eachText() === open.select("#round-juror-changes li").eachText())
      }
    }
  }
}
