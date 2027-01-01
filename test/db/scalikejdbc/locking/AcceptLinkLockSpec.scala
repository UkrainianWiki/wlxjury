package db.scalikejdbc
package locking

import controllers.RouteAccountLinks
import db.scalikejdbc.PasswordUse
import play.api.Configuration
import play.api.i18n.Messages
import play.api.test.Helpers.stubMessagesApi
import scalikejdbc._
import services.oauth.{ExternalProfile, IdentityLinker, LinkError, OAuthProviders}
import services.{AccountTokenService, UserService}
import testkit.{DbSpec, RecordingMail, SerialGroup, TestData, Unique}

import java.util.concurrent.{CountDownLatch, TimeUnit}
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}

/** A link accepted with a provider's identity ([[AccountTokenService.acceptLinkByProvider]]) against a transaction that
  * holds the account's row (db practices §7.1): the acceptance waits for it, then decides on what it committed. The
  * other transaction is the real add of the account to another contest, held before its commit.
  */
class AcceptLinkLockSpec extends DbSpec with SerialGroup {
  override protected def serialReason: String =
    "waits on another transaction's locks, seen as root and runs its work on threads of its own"

  /** Its plain transactions, once done, say so and wait for `go` before they commit. */
  private final class HeldBeforeCommit(done: CountDownLatch, go: CountDownLatch) extends PoolTxRunner {
    override def localTx[A](f: DBSession => A): A = super.localTx { s =>
      val result = f(s)
      done.countDown()
      go.await(30, TimeUnit.SECONDS): Unit
      result
    }
  }

  "a shared link accepted with a provider's identity" should {

    "wait for the account's add to another contest, then be refused: its creator may no longer share it" in {
      implicit val ec: ExecutionContext = ExecutionContext.global
      implicit val messages: Messages = stubMessagesApi().preferred(Nil)
      val contest = newContest()
      val other = newContest()
      val admin = TestData.createAccount(User("Admin", Unique.email("admin"), None, Set("admin"), None, contest.id))
      val juror = TestData.createAccount(User("Juror", Unique.email("juror"), None, Set("jury"), None, contest.id))
      val (linkId, token) = TestData.createLink(juror.getId, AccountTokenJdbc.Invitation, juror.emailLo, contest.id,
        Some("jury"), admin.id, shared = true)
      val profile = ExternalProfile(OAuthProviders.Google, s"g${Unique.tag()}", Some(Unique.email("holder")), true)
      val added = new CountDownLatch(1)
      val go = new CountDownLatch(1)
      val users = new UserService(new RecordingMail, Configuration.empty, PasswordUse.On, new HeldBeforeCommit(added, go),
        links = new RouteAccountLinks)

      val adding = Future(users.addAccountToContest(TestData.createRoot(), juror.getId, other, "jury"))
      added.await(30, TimeUnit.SECONDS) must beTrue
      val accepting = Future(AccountTokenService.acceptLinkByProvider[LinkError](AccountTokenService.hash(token),
        wikimediaSignIn = false)((u, s) => IdentityLinker.linkAccepted(u.getId, profile)(s)))
      try LockWaits.rowLockWaits("users", juror.getId, Seq("X"), accepting) === "LOCK WAIT"
      finally go.countDown()

      Await.result(adding, 30.seconds): Unit
      Await.result(accepting, 30.seconds) === Left(Left(AccountTokenService.CreatorNotAllowed))
      UserContestJdbc.find(juror.getId, other.getId).map(_.role) === Some("jury")
      AccountTokenJdbc.find(linkId).exists(_.live) must beTrue
      UserIdentityJdbc.findAny(profile.provider, profile.subject) must beNone
    }
  }
}
