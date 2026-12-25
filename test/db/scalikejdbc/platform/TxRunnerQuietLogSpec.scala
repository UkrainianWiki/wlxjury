package db.scalikejdbc
package platform

import scalikejdbc._
import testkit.Unique
import testkit.{DbSpec, LogCapture, SerialGroup}

import scala.util.Try

/** The quiet sessions of the production transaction runner ([[TxRunner.quiet]], [[PoolTxRunner]]): ScalikeJDBC logs
  * neither their statements nor their failures, where the same runner's ordinary sessions log both
  * ([[testkit.LogCapture.EveryThreadCapture.sql]], every thread's statement lines). [[TxRunnerSpec]] has the rest of
  * the runner.
  */
class TxRunnerQuietLogSpec extends DbSpec with TxRunnerTitles with SerialGroup {
  override protected def serialReason: String =
    "turns on ScalikeJDBC's statement and failure logs and captures every thread's statement lines"

  private val runner: TxRunner = PoolTxRunner

  @volatile private var tag: String = ""

  protected def suffix: String = tag

  override protected def before: Any = {
    super.before
    tag = Unique.tag()
  }

  "quiet" should {
    "log neither its statements nor their failures, where an ordinary session logs both" in {
      runner.localTx(implicit s => add("MARKER-taken"))
      val (_, loud) = LogCapture.everyThread.sql {
        runner.autoCommit(implicit s => add("MARKER-loud"))
        Try(runner.autoCommit(implicit s => add("MARKER-taken")))
      }
      val (failed, quiet) = LogCapture.everyThread.sql {
        runner.quiet.autoCommit(q => add("MARKER-quiet")(q.session))
        Try(runner.quiet.localTx(q => add("MARKER-taken")(q.session)))
      }
      (loud.count(_.contains("MARKER-loud")) must be_>=(1)) and
        (loud.count(_.contains("MARKER-taken")) must be_>=(1)) and (failed.isFailure must beTrue) and
        (quiet.filter(_.contains("MARKER-")) must beEmpty) and
        (titles() === Set("MARKER-taken", "MARKER-loud", "MARKER-quiet"))
    }
  }
}
