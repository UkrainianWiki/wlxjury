package testkit

import db.scalikejdbc.HikariTestPool
import org.apache.pekko.stream.Materializer
import org.specs2.matcher.ThrownExpectations
import play.api.Application
import play.api.mvc.{DefaultActionBuilder, Result, Results}
import play.api.test.FakeRequest
import scalikejdbc._

import scala.concurrent.Future

/** [[ScopedAppDbSpec]]'s refusal of a call of the app while the example's thread holds a connection of the shared pool
  * (testing practices §2.4a): the count of the connections a thread holds ([[HikariTestPool.heldOnThread]]) and the
  * refusal through Play's `route`, as the converted specs call the app, through a helper object's ([[AppRequests]]),
  * as their fixtures do, and of an action the example applies to a request itself (`runChecked`, `applyChecked`).
  */
class HeldConnectionCallSpec extends ScopedAppDbSpec with ThrownExpectations {
  import HeldConnectionCallSpec.HelperRequests

  "a thread's connections" should {

    "be counted while a transaction or a read holds one, and not after it" in {
      testDbApp { _ =>
        val before = HikariTestPool.heldOnThread
        val inTx = DB.localTx(_ => HikariTestPool.heldOnThread)
        val inRead = DB.readOnly(_ => HikariTestPool.heldOnThread)
        sql"SELECT 1".map(_.int(1)).single.apply()
        (before === 0) and (inTx === 1) and (inRead === 1) and (HikariTestPool.heldOnThread === 0)
      }
    }
  }

  "an example of examples at once" should {

    "call the app holding no connection" in {
      testDbApp { implicit app =>
        status(route(app, FakeRequest(GET, "/")).get) must beOneOf(OK, SEE_OTHER)
      }
    }

    "be refused a call of the app inside its own transaction" in {
      testDbApp { implicit app =>
        // the refusal names the connections the thread holds, so a leaked count is traceable
        DB.localTx(_ => route(app, FakeRequest(GET, "/"))) must throwAn[IllegalStateException].like { case e =>
          (e.getMessage must startWith(AppCallCheck.HeldMessage)) and
            (e.getMessage must contain("held on this thread: 1 "))
        }
      }
    }

    "be refused a call of the app inside a read" in {
      testDbApp { implicit app =>
        DB.readOnly(_ => route(app, FakeRequest(GET, "/"))) must
          throwAn[IllegalStateException](AppCallCheck.HeldMessage.take(40))
      }
    }

    "be refused a call of the app a helper object sends inside its transaction, and answered outside it" in {
      testDbApp { implicit app =>
        DB.localTx(_ => HelperRequests.home(app)) must
          throwAn[IllegalStateException](AppCallCheck.HeldMessage.take(40))
        status(HelperRequests.home(app).get) must beOneOf(OK, SEE_OTHER)
      }
    }

    "be refused an action it applies to a request inside its transaction, and answered outside it" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val actions = app.injector.instanceOf[DefaultActionBuilder]
        val action = actions(Results.Ok)
        // as the request was written (`action(request).run()`, `action(request)`), each after the check
        (DB.localTx(_ => runChecked(action)(FakeRequest())) must
          throwAn[IllegalStateException](AppCallCheck.HeldMessage.take(40))) and
          (DB.localTx(_ => applyChecked(action)(FakeRequest())) must
            throwAn[IllegalStateException](AppCallCheck.HeldMessage.take(40))) and
          (status(runChecked(action)(FakeRequest())) === OK) and (status(applyChecked(action)(FakeRequest())) === OK)
      }
    }
  }
}

object HeldConnectionCallSpec {
  import AppRequests.route
  import play.api.test.Helpers.writeableOf_AnyContentAsEmpty

  /** A helper object's request, as the specs' fixtures send theirs: through the spec's `route` ([[AppRequests]]). */
  private object HelperRequests {
    def home(app: Application)(
        implicit requests: AppRequests): Option[Future[Result]] = route(app, FakeRequest("GET", "/"))
  }
}
