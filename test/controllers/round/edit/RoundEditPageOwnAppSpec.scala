package controllers
package round.edit

import db.scalikejdbc.User
import org.mockito.Mockito
import play.api.inject.bind
import services.RoundService
import testkit.{AppDbSpec, SerialGroup}

import java.util.UUID

/** The new-round form's example on a Play app of its own, whose round service fails: the page names a reference, never
  * the failure's text. The form's other examples are [[RoundEditPageSpec]]'s.
  */
class RoundEditPageOwnAppSpec extends AppDbSpec with RoundEditRequests with SerialGroup {
  override protected def serialReason: String =
    "builds and stops a Play app of its own"

  "the new-round form [A-01]" should {

    "show any other failure of the creation as a reference, not its text" in {
      val failing = Mockito.mock(classOf[RoundService])
      import org.mockito.ArgumentMatchers.any
      Mockito.when(failing.submit(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
        .thenThrow(new IllegalStateException("Duplicate entry 'secret' for key 'round.name'"))
      testDbAppWith(bind[RoundService].toInstance(failing)) { implicit app =>
        val (contest, admin, round) = fixture()
        val jurors = User.findRoundJurors(round.getId).map(_.getId)
        val result = route(app, saveNewRound(contest.getId, jurors, UUID.randomUUID().toString, admin)).get
        status(result) must_== BAD_REQUEST
        val html = contentAsString(result)
        html must contain(
          "Could not create the round. If it happens again, send the tool&#x27;s administrators this reference:")
        html must not(contain("Duplicate entry"))
      }
    }
  }
}
