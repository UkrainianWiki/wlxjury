package db.scalikejdbc
package platform

import scalikejdbc._
import testkit.Unique
import testkit.{ExampleScope, ScopedDbSpec}

import scala.util.Try

/** The nesting guard (the explicit-sessions plan's `nesting-guard`, testing practices §2.4a): the tests' pool
  * ([[HikariTestPool]]) refuses a borrow from a thread inside a session of the runner ([[PoolTxRunner]]'s
  * transactions, reads and auto-commit sessions, its quiet ones) or an example's own transaction
  * ([[AutoRollbackDb]]), and an example that caught a refusal fails at its end ([[ExampleScope]]). Each example
  * that provokes a refusal takes it in a scope of its own ([[NestedBorrows.expecting]]), on its own thread, so that
  * neither its example's scope nor another example's sees it.
  */
class NestingGuardSpec extends ScopedDbSpec {

  private val tx: TxRunner = PoolTxRunner

  private def one(implicit s: DBSession): Int = sql"SELECT 1".map(_.int(1)).single.apply().get

  /** A statement on an auto session: a connection of its own, borrowed for it. */
  private def autoOne(): Int = one(AutoSession)

  /** `body` refused once, the refusal thrown and recorded, and taken as expected. */
  private def refused[A](body: => A) = {
    val (thrown, recorded) = NestedBorrows.expecting(body must throwA[NestedBorrows.Refused])
    thrown and (recorded must haveSize(1))
  }

  "the tests' pool" should {

    "refuse a read nested in a read" in {
      refused(tx.read(_ => tx.read(implicit s => one)))
    }

    "refuse an auto session's statement inside each kind of the runner's sessions" in {
      (refused(tx.read(_ => autoOne())) and
        refused(tx.localTx(_ => autoOne())) and
        refused(tx.write(_ => autoOne())) and
        refused(tx.autoCommit(_ => autoOne())) and
        refused(tx.quiet.localTx(_ => autoOne())) and
        refused(tx.quiet.autoCommit(_ => autoOne())))
    }

    "leave the transaction refused in, which goes on on its own connection" in {
      val inside = tx.read { implicit s =>
        val (caught, recorded) = NestedBorrows.expecting(Try(autoOne()))
        (caught.isFailure, recorded.size, one)
      }
      inside === ((true, 1, 1))
    }

    "let a lone read follow a committed transaction, and one that threw" in {
      // a title of the example's own: other examples' categories stay (testing practices §2.1a)
      val title = Unique.name("committed")
      tx.localTx(implicit s => sql"INSERT INTO category (title) VALUES ($title)".update.apply())
      Try(tx.localTx[Int](_ => throw new IllegalStateException("rolled back")))
      (tx.read(implicit s =>
        sql"SELECT title FROM category WHERE title = $title".map(_.string(1)).list.apply()) === List(title)) and
        (autoOne() === 1)
    }

    "refuse an auto session's statement inside an example's own rolled-back transaction" in {
      var inside: Try[Int] = null
      val (_, recorded) = NestedBorrows.expecting(AutoRollbackDb { _ =>
        inside = Try(autoOne())
      })
      (inside.failed.toOption must beSome(beAnInstanceOf[NestedBorrows.Refused])) and (recorded must haveSize(1)) and
        (autoOne() === 1)
    }

    "refuse the ORM's read of a table's column names inside a session, which no mapper needs after the start" in {
      // a mapper of its own on a table no DAO maps; its columns cleared from ScalikeJDBC's cache (keyed by pool and
      // table, the mappers' tables untouched), so that the read below borrows whatever ran before in the JVM
      object Probe extends SQLSyntaxSupport[Nothing] { override val tableName = "job" }
      Probe.clearLoadedColumns()
      // the app's mappers: read before any example (MapperColumns.load, from SharedTestDb), so nothing to borrow
      val (listed, none) = NestedBorrows.expecting(tx.read(_ => MapperColumns.Mappers.map(_.columns.nonEmpty)))
      (refused(tx.read(_ => Probe.columns)) and (listed must not(contain(false))) and (none must beEmpty)) and
        // outside a session the probe reads its columns on a connection of its own
        (Probe.columns must contain("kind"))
    }

    "fail an example's scope whose code caught a refusal" in {
      val (scope, _) = NestedBorrows.expecting(Try(ExampleScope.checked(Try(tx.read(_ => autoOne())).isFailure)))
      scope.failed.toOption.map(_.getCause) must beSome(beAnInstanceOf[NestedBorrows.Refused])
    }
  }
}
