package testkit

import org.specs2.mutable.Specification

/** Which transactions of `INNODB_TRX` the write check reports as left open ([[DbWrites.openWrite]],
  * testing practices §2.1b): a client connection's that wrote rows, not InnoDB's own (connection 0:
  * the statistics thread's save of a table's persistent statistics, in the `mysql` schema), which
  * failed read-only specs on CI while it waited for a CPU.
  */
class DbWritesSpec extends Specification with SerialGroup {
  sequential

  override protected def serialReason: String =
    "reads the whole server's state as root"

  "a transaction open in INNODB_TRX" should {

    "be reported when a client connection opened it and wrote rows, with its connection, rows and start" in {
      DbWrites.openWrite(7, 2, "2026-12-18 18:54:18") must beSome("connection 7: 2 rows since 2026-12-18 18:54:18")
    }

    "not be reported when it wrote no row" in {
      DbWrites.openWrite(7, 0, "2026-12-18 18:54:18") must beNone
    }

    "not be reported when InnoDB's own thread opened it (connection 0), whatever it wrote" in {
      (DbWrites.openWrite(0, 4, "2026-12-18 18:54:18") must beNone) and
        (DbWrites.openWrite(0, 52, "2026-12-18 16:57:37") must beNone)
    }
  }
}
