package controllers
package account.members

import db.scalikejdbc.{AccountChangeJdbc, ContestJuryJdbc, LockWaits, User, UserContestJdbc}
import play.api.i18n.Messages
import scalikejdbc._
import services.UserService
import testkit.Fixtures.adminContest
import testkit.{AccountTestSupport, AppDbSpec, RecordingMail, SerialGroup, Unique}

import java.util.concurrent.CountDownLatch
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.util.Failure

/** "Add to this contest" while another transaction holds the account's row (accounts plan A-1): an account deleted
  * meanwhile is refused, nothing written. The add runs on a thread of its own, and the spec waits, as root, until it
  * waits for the lock ([[LockWaits]]). The search's and the add's other examples are [[AccountSearchSpec]]'s.
  */
class AccountSearchLockSpec extends AppDbSpec with AccountTestSupport with SerialGroup {
  override protected def serialReason: String =
    "waits on another transaction's locks, seen as root and runs its work on threads of its own"

  "Add to this contest, from the search [A-22]" should {

    "refuse an account deleted while the add waited for its row lock, writing nothing" in {
      testDbApp { implicit app =>
        val ac = adminContest(named = true)
        val (admin, contestId) = (ac.admin, ac.contest.getId)
        val target = person("Target", Unique.email("target", "example.org"), None)
        implicit val messages: Messages = messagesOf
        implicit val ec: ExecutionContext = ExecutionContext.global
        val contest = ContestJuryJdbc.findById(contestId).get
        val locked = new CountDownLatch(1)
        val release = new CountDownLatch(1)
        // another transaction holds the row and deletes the account, uncommitted
        val holder = Future {
          DB.localTx { implicit s =>
            val _ = User.lockRow(target.getId)
            sql"UPDATE users SET deleted_at = NOW() WHERE id = ${target.getId}".update.apply()
            locked.countDown()
            release.await()
          }
        }
        locked.await()
        // the lookup before the lock sees the account (the delete isn't committed), then waits
        val adding =
          Future(userService(new RecordingMail).addAccountToContest(admin, target.getId, contest, "jury").added)
        try LockWaits.rowLockWaits("users", target.getId, Seq("X"), adding) === "LOCK WAIT"
        finally release.countDown()
        Await.result(holder, 20.seconds)
        Await.ready(adding, 20.seconds).value.get must beLike {
          case Failure(_: UserService.AccountNotFound) => ok
        }
        UserContestJdbc.findByUser(target.getId) must beEmpty
        AccountChangeJdbc.findByUser(target.getId, None, 10) must beEmpty
      }
    }
  }
}
