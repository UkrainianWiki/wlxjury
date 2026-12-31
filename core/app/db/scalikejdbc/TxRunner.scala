package db.scalikejdbc

import scalikejdbc._

import scala.util.Random

/** Where a transaction or a session starts (db practices §5.1; the explicit-sessions plan,
  * `docs/plans/2026-12-16-explicit-db-sessions.md` §3.1): services and controllers take their
  * sessions from it and pass them on to the DAOs. Bound by Guice ([[modules.AppModule]], to
  * [[PoolTxRunner]]), so that a test can bind another runner (the plan's §5: one that hands out the
  * example's own transaction and rolls it back).
  *
  * The isolation is the pool's (READ COMMITTED, db practices §5.1a, §6.1): a runner sets none.
  * Never start one inside a caller's transaction: that is a second connection (§5.1).
  * Not named `Tx`: `import scalikejdbc._` would bring in ScalikeJDBC's own `Tx` in its place.
  */
trait TxRunner {

  /** A write transaction, run again while it is a deadlock's victim (error 1213, up to
    * [[TxRunner.Attempts]] times in all): the body decides from what it reads inside it and has no
    * effect outside the database before commit (db practices §5.3, §5.4, §7.5).
    */
  def write[A](f: DBSession => A): A

  /** A plain transaction, not retried: committed when `f` returns, rolled back when it throws. */
  def localTx[A](f: DBSession => A): A

  /** A read-only session: a write through it is refused. */
  def read[A](f: DBSession => A): A

  /** An auto-commit session, no transaction: for one statement, or statements that need no
    * atomicity; commits each at once, as the former auto session did (a failing statement leaves
    * the ones before it committed).
    */
  def autoCommit[A](f: DBSession => A): A

  /** This runner's quiet sessions ([[QuietSession]]): ScalikeJDBC logs neither their statements
    * (`loggingSQLAndTime`, the slow-statement warning included) nor their failures
    * (`loggingSQLErrors`), both of which print the bound values. Every statement that binds a
    * password hash takes one ([[User.setPasswordHash]], [[User.createFirstRoot]], an account's
    * proof in [[services.AccountTokenService]]; secure-coding §3, §13), so that it can't run in
    * an ordinary session.
    *
    * The contract of every implementation, a test's runner included: its sessions run with
    * [[TxRunner.QuietSettings]] (`TxRunnerSpec`'s quiet examples check a runner for it).
    */
  def quiet: QuietTxRunner
}

/** A session ScalikeJDBC logs nothing of ([[TxRunner.QuietSettings]]): what a statement that binds
  * a password hash takes in place of a [[DBSession]], so that it can't run in an ordinary one. Made
  * by a [[QuietTxRunner]] in this package, and for specs only by `SpecSessions.asQuiet` on a spec's
  * own session, whose fixture hashes may be logged (its constructor is package-private; the guard
  * `security.data.SessionDefaultsSpec` keeps it to `TxRunner.scala` and that test file). A body
  * brings `session` in as its implicit for the other DAO calls of its transaction.
  */
final class QuietSession private[scalikejdbc] (val session: DBSession)

/** [[TxRunner.quiet]]: its transactions and auto-commit sessions as [[QuietSession]]s. */
trait QuietTxRunner {

  /** A plain transaction, not retried ([[TxRunner.localTx]]), quiet. */
  def localTx[A](f: QuietSession => A): A

  /** An auto-commit session ([[TxRunner.autoCommit]]), quiet. */
  def autoCommit[A](f: QuietSession => A): A
}

object TxRunner {

  /** Attempts in all of [[TxRunner.write]] while it fails as a deadlock's victim. */
  val Attempts = 3

  /** ScalikeJDBC's settings of a [[TxRunner.quiet]] session: no statement log, no failure log (the
    * global settings for the rest).
    */
  val QuietSettings: SettingsProvider = SettingsProvider.default.copy(
    loggingSQLAndTime = _.copy(enabled = false, warningEnabled = false),
    loggingSQLErrors = _ => false
  )

  /** `tx` again, up to [[Attempts]] times in all, while it fails as a deadlock's victim
    * ([[DbErrors.isDeadlock]]); a lock wait timeout (1205) is not retried here.
    */
  def retry[A](tx: => A): A = {
    var attempt = 1
    var result: Option[A] = None
    while (result.isEmpty)
      try result = Some(tx)
      catch {
        case e: Throwable if attempt < Attempts && DbErrors.isDeadlock(e) =>
          attempt += 1
          Thread.sleep(5L * attempt + Random.nextInt(10))
      }
    result.get
  }
}

/** The production runner: connections of the default pool, their sessions with ScalikeJDBC's
  * settings ([[TxRunner.QuietSettings]] for [[quiet]]'s). While a session is open its thread is marked
  * ([[OpenSessions]]), after the connection was borrowed: the tests' pool refuses another borrow from it.
  */
class PoolTxRunner extends TxRunner {

  override def write[A](f: DBSession => A): A = TxRunner.retry(DB.localTx(marked(f)))

  override def localTx[A](f: DBSession => A): A = DB.localTx(marked(f))

  override def read[A](f: DBSession => A): A = DB.readOnly(marked(f))

  override def autoCommit[A](f: DBSession => A): A = DB.autoCommit(marked(f))

  override val quiet: QuietTxRunner = new QuietTxRunner {
    private implicit val settings: SettingsProvider = TxRunner.QuietSettings

    override def localTx[A](f: QuietSession => A): A = DB.localTx(s => OpenSessions.within(f(new QuietSession(s))))

    override def autoCommit[A](f: QuietSession => A): A =
      DB.autoCommit(s => OpenSessions.within(f(new QuietSession(s))))
  }

  private def marked[S, A](f: S => A): S => A = s => OpenSessions.within(f(s))
}

/** The one production runner, for the code that isn't injected yet ([[WriteTx]]) and for
  * Guice's binding.
  */
object PoolTxRunner extends PoolTxRunner
