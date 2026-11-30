package db.scalikejdbc

import scalikejdbc._

import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.util.Try

/** A lock spec's competing transaction: `op` runs while another transaction holds a round `FOR UPDATE`
  * (testing practices §3, db practices §7.6). Both run on a pool of their own (two threads: the holder
  * blocks one, whatever the machine's CPU count), the lock is taken before `op` starts (else the spec
  * fails), and `op` is waited for after the holder is released, also when it ran out of time, so that
  * it never writes while the next example truncates the tables.
  */
object HeldRoundLock {

  /** `op`'s outcome within `within` while `roundId` is held: its result, or the failure it ended with
    * (a timeout: it waited on the held lock), kept as the outcome even when `op` finishes after the
    * release.
    */
  def whileHeld[A](roundId: Long, within: FiniteDuration = 25.seconds)(op: => A): Try[A] = {
    val pool = Executors.newFixedThreadPool(2)
    implicit val ec: ExecutionContext = ExecutionContext.fromExecutorService(pool)
    val locked = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    try {
      val holder = Future(DB.localTx { implicit s =>
        sql"SELECT id FROM round WHERE id = $roundId FOR UPDATE".map(_.long(1)).single()
        locked.countDown()
        release.await(2, TimeUnit.MINUTES)
      })
      var operation: Option[Future[A]] = None
      val outcome =
        try {
          if (!locked.await(20, TimeUnit.SECONDS))
            throw new IllegalStateException(s"round $roundId was not locked by the competing transaction in 20 s")
          val started = Future(op)
          operation = Some(started)
          Try(Await.result(started, within))
        } finally {
          release.countDown()
          Await.ready(holder, 30.seconds)
          operation.foreach(Await.ready(_, 2.minutes))
        }
      holder.value.flatMap(_.failed.toOption).foreach(e => throw new IllegalStateException("the competing transaction failed", e))
      outcome
    } finally pool.shutdownNow()
  }
}
