package db.scalikejdbc

import scalikejdbc._

import java.util.concurrent.{CountDownLatch, Executors, TimeUnit, TimeoutException}
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.util.control.NonFatal
import scala.util.{Failure, Success, Try}

/** A lock spec's competing transaction: `op` runs while another transaction holds a round `FOR UPDATE`
  * (testing practices §3, db practices §7.6). Both run on a pool of their own (two threads: the holder
  * blocks one, whatever the machine's CPU count), the lock is taken before `op` starts (else the spec
  * fails), and `op` is waited for after the holder is released, also when it ran out of time, so that
  * it never writes while the next example runs.
  *
  * An `op` still running after that wait is recorded as stuck: no later example starts and the shared
  * tables are not truncated any more ([[requireNoStuckOperation]], called before each example by
  * `SharedTestDb.beforeExample` and by every cleanup), so every later example of the JVM fails loudly in
  * its setup instead of running on tables the stuck operation may still write to.
  */
object HeldRoundLock {

  @volatile private var stuckOperation: Option[String] = None

  /** Refuses to go on (the next example, a truncation of the shared tables) while a lock spec's operation may
    * still write.
    */
  def requireNoStuckOperation(): Unit =
    stuckOperation.foreach(what =>
      throw new IllegalStateException(
        s"not going on with the test tables: $what never finished and may still write to them"))

  /** `op`'s outcome within `within` while `roundId` is held: its result, or the failure it ended with
    * (a timeout: it waited on the held lock), kept as the outcome even when `op` finishes after the
    * release. The cleanup waits for both tasks, each wait on its own; its failures (the holder not
    * ending, or failing) are added to the outcome's failure as suppressed, or thrown when `op`
    * succeeded. The lock not taken in time throws, with the holder's failure as its cause if it failed;
    * an `op` that never finishes throws and stops the truncations.
    */
  def whileHeld[A](roundId: Long, within: FiniteDuration = 25.seconds)(op: => A): Try[A] = {
    val what = s"the operation run while round $roundId was held"
    val pool = Executors.newFixedThreadPool(2)
    implicit val ec: ExecutionContext = ExecutionContext.fromExecutorService(pool)
    val locked = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    val holder = Future(DB.localTx { implicit s =>
      sql"SELECT id FROM round WHERE id = $roundId FOR UPDATE".map(_.long(1)).single()
      locked.countDown()
      release.await(2, TimeUnit.MINUTES)
    })
    var operation: Option[Future[A]] = None
    // a failure of the setup (the lock not taken) is the outer failure, thrown after the cleanup
    val outcome: Try[Try[A]] = Try {
      if (!locked.await(20, TimeUnit.SECONDS))
        throw new IllegalStateException(s"round $roundId was not locked by the competing transaction in 20 s",
          holder.value.flatMap(_.failed.toOption).orNull)
      val started = Future(op)
      operation = Some(started)
      Try(Await.result(started, within))
    }
    // the cleanup: release, then each wait on its own, whatever the other's
    release.countDown()
    val holderEnded = Try(Await.ready(holder, 30.seconds)).failed.toOption
      .map(e => new IllegalStateException(s"the competing transaction on round $roundId did not end", e))
    val holderFailed = holder.value.flatMap(_.failed.toOption)
      .filterNot(e => outcome.failed.toOption.exists(_.getCause eq e))
      .map(e => new IllegalStateException(s"the competing transaction on round $roundId failed", e))
    val cleanup = holderEnded.toSeq ++ holderFailed
    val unfinished = operation.exists { f =>
      try { Await.ready(f, 2.minutes); false }
      catch { case _: TimeoutException => true; case NonFatal(_) => !f.isCompleted }
    }
    pool.shutdownNow()
    if (unfinished) {
      stuckOperation = Some(what)
      val error = new IllegalStateException(s"$what is still running 2 minutes after the release; " +
        "the test tables are no longer truncated in this JVM")
      (outcome.failed.toOption ++ outcome.toOption.flatMap(_.failed.toOption) ++ cleanup).foreach(error.addSuppressed)
      throw error
    }
    outcome match {
      case Failure(setup) =>
        cleanup.foreach(setup.addSuppressed)
        throw setup
      case Success(result @ Failure(original)) =>
        cleanup.foreach(original.addSuppressed)
        result
      case Success(result) =>
        cleanup.headOption.foreach { first =>
          cleanup.tail.foreach(first.addSuppressed)
          throw first
        }
        result
    }
  }
}
