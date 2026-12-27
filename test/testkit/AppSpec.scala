package testkit

import db.scalikejdbc.{HikariTestPool, PlayTestDb, PoolPeak}
import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.ByteString
import play.api.http.Writeable
import play.api.mvc.{Action, EssentialAction, Request, RequestHeader, Result}
import play.api.test.PlaySpecification

import scala.concurrent.Future

/** The base of a spec that uses Play's test helpers (`FakeRequest`, `status`, `contentAsString`, the
  * HTTP verbs): a view's render, a form, a controller on stubbed components; with `PlayTestDb`, a spec
  * through the Play app that needs no more of [[AppDbSpec]]. Its examples run one after another (`sequential`):
  * Play's sbt plugin gave every spec `sequential true` until the build dropped it (the explicit-sessions plan's
  * `parallel-specs`, `play-sequential`), and the bases now say it themselves until their packages are converted
  * (testing practices §2.7a).
  *
  * An abstract class rather than the `PlaySpecification` trait mixed into each spec: a trait's
  * members get forwarders in every class that mixes it in, and `PlaySpecification` brings specs2's
  * `SpecificationLike` and ten Play traits, so the compiler generated them in each of the 197
  * specs; through this class they are generated once (plan 2026-11-30-test-framework-evaluation.md
  * §3 H1, §5.1's base classes). specs2's own `mutable.Specification` is such a class already.
  */
abstract class AppSpec extends PlaySpecification {
  sequential
}

/** What [[AppDbSpec]] and [[ScopedAppDbSpec]] share: a spec through a Play app on the shared test database,
  * [[PlayTestDb]]'s `testDbApp { implicit app => }` (the shared app; the tables cleaned once per JVM, testing practices
  * §2.1a), and the DAO accessors of `TestDb`. It says neither `sequential` nor why its examples may run at once: a spec
  * extends one of the two, which say it. Not under [[AppSpec]], which says `sequential`.
  *
  * It gives its helper objects the spec's own `route` ([[appRequests]]), so that a helper's request is checked as the
  * spec's are ([[ScopedAppDbSpec.call]]).
  */
abstract class AppDbSpecBase extends PlaySpecification with PlayTestDb {

  /** The spec's `route` for the helper objects that send its requests ([[AppRequests]]). */
  protected implicit val appRequests: AppRequests = new AppRequests(this)
}

/** The base of a spec through a Play app on the shared test database ([[AppDbSpecBase]]), whose examples run one
  * after another (`sequential`) until its package's fixtures are converted (the explicit-sessions plan's
  * `parallel-specs`): then it extends [[ScopedAppDbSpec]].
  */
abstract class AppDbSpec extends AppDbSpecBase {
  sequential
}

/** [[AppDbSpec]] with its examples at once: the base of a converted app spec (the explicit-sessions plan's
  * `parallel-specs`, package 3; testing practices §2.7a), whose every example builds its own rows (the ids the database
  * assigns, [[Unique]] values), owns its Commons keys ([[SharedWikimedia]]), captures its log lines by its ids
  * ([[LogCapture.ids]]) and reads and writes only its own rows, on the shared app, which keeps nothing of one example
  * for another (its fakes and their answers are by key; its caches are id-keyed). specs2 runs them on its own pool
  * (testing practices §8.5), and their requests on the app's dispatchers, beside the other examples' requests, as
  * production's requests of other contests and rounds are.
  *
  * An example calls the app holding no connection ([[call]]): its request's thread borrows one of the shared pool,
  * and an example that held one meanwhile would take two, or wait for itself on a lock its open transaction holds,
  * which neither the nesting guard (its mark is the thread's) nor the pool's size (testing practices §2.4) covers. A
  * spec under it whose examples must still run in order says `sequential` with a
  * [[SequentialExamples.sequentialReason]] (`ExamplesAtOnceSpec`). When every spec on [[AppDbSpec]] is converted,
  * `AppDbSpec` drops its `sequential` and gives this reason, and this base goes.
  */
abstract class ScopedAppDbSpec extends AppDbSpecBase with ExamplesAtOnce {
  override protected def parallelReason: String =
    "each example's rows, Commons keys and log lines are its own (database-assigned ids, Unique values)"

  /** Every `route` and `call` of the spec (Play's `route` calls this), refused while the example's thread holds a
    * connection of the shared pool ([[HikariTestPool.heldOnThread]]: its own `DB.localTx`, an `AutoRollbackDb`, a
    * runner's session): the request runs on the app's threads and borrows another, so an example would hold two of
    * the pool's connections, and a request that waited for a row the example's transaction locks would wait until
    * the lock timed out.
    */
  override def call[T](action: EssentialAction, rh: RequestHeader, body: T)(implicit w: Writeable[T],
      mat: Materializer): Future[Result] = {
    AppCallCheck.requireNoConnection()
    super.call(action, rh, body)
  }

  /** `action` applied to `rh` as an example applied it directly (`action(rh).run()`, or `.run(Source.single(body))`
    * with a `body`), after [[call]]'s check: its headers as they are (no `Content-Length`, no body's `Content-Type`)
    * and no body but the one given, where [[call]] would add them. A class on this base applies an action to a request
    * only so, through [[applyChecked]] or through [[call]] (the wart `warts.NoDirectActionCall`).
    */
  @SuppressWarnings(Array("warts.NoDirectActionCall")) // the checked path itself
  protected def runChecked(action: EssentialAction)(rh: RequestHeader, body: Option[ByteString] = None)(implicit
      mat: Materializer): Future[Result] = {
    AppCallCheck.requireNoConnection()
    body.fold(action(rh).run())(b => action(rh).run(Source.single(b)))
  }

  /** `action` applied to `request` with its body as it is, not parsed (`action(request)`), after [[call]]'s check, as
    * [[runChecked]] is.
    */
  @SuppressWarnings(Array("warts.NoDirectActionCall")) // the checked path itself
  protected def applyChecked[A](action: Action[A])(request: Request[A]): Future[Result] = {
    AppCallCheck.requireNoConnection()
    action(request)
  }
}

/** The check of [[ScopedAppDbSpec.call]]: an object of its own, not the spec's companion, since a spec's public
  * members are only its overrides (`SpecMembersSpec`).
  */
object AppCallCheck {

  /** What the refusal of [[ScopedAppDbSpec.call]] starts with; [[requireNoConnection]] adds the connections held and,
    * with `PoolPeak` on, where each was borrowed.
    */
  val HeldMessage: String =
    "an example of a ScopedAppDbSpec calls the app while its thread holds a connection of the shared pool (its own " +
      "DB.localTx, an AutoRollbackDb or a runner's session): the request borrows another on the app's threads; " +
      "commit first, then call the app (testing practices §2.4a)"

  /** Fails when the current thread holds a connection of the shared pool. It runs at the call, when the request is
    * sent: a connection the thread borrows after, while the example waits for the answer (`status(...)`), is not seen
    * here (the nesting guard sees a second borrow on that thread).
    */
  def requireNoConnection(): Unit = {
    val held = HikariTestPool.heldOnThread
    if (held > 0) {
      val where =
        if (PoolPeak.enabled) PoolPeak.heldAt(Thread.currentThread()).map(at => s"borrowed at $at").mkString("; ")
        else s"where: run with -D${PoolPeak.Property}=true"
      throw new IllegalStateException(s"$HeldMessage; held on this thread: $held ($where)")
    }
  }
}
