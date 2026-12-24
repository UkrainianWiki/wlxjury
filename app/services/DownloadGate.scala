package services

import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicLong
import scala.concurrent.duration._
import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.util.control.NonFatal

/** The one limit on the thumbnail cache's downloads from Wikimedia (the own-gallery plan §9.8 item 2, Q24): every
  * request to it waits here for a slot ([[DownloadGate.apply]]), the gallery's misses and the background downloads
  * alike ("Download images locally", the switch's and the prefetch's fills, a 429's retries, a renamed or re-uploaded
  * file's download again). At most `slots` run at once, and one starts at most every `1 / perSecond` s, so together
  * they download at most `perSecond` a second.
  *
  * Priority: a waiting miss (a juror waiting for a tile) is let in before every background download, the newest miss
  * first, so that the tiles in view go before those scrolled past; the background downloads in the order they came.
  * The background downloads hold at most `max(1, slots - 1)` slots, so with two slots or more a miss never waits for
  * a long fill's downloads to end, only for the next start the rate allows; with one slot it waits for the download
  * under way.
  *
  * Bounded: a miss has one deadline, `missWait` after it started ([[miss]]), for all its waits here, before its
  * retries and for the writes under way of its file ([[untilDeadline]]); past it a wait fails with [[DownloadGate.WaitedTooLong]] (the proxy redirects it to Wikimedia); at most `missQueue` misses wait, a new one dropping the oldest (failed so too); at most
  * `backgroundQueue` background downloads wait, a new one beyond that refused with [[DownloadGate.QueueFull]]. A miss
  * whose client has gone away stays until it is let in or times out: Play doesn't tell an action of it.
  *
  * A download starts on the thread that lets it in (the caller's, the one that ended the download before it, or the
  * timer's), at the moment the rate allows: not later, on another thread, where starts let in apart could bunch up.
  *
  * @param nanoTime the clock, in nanoseconds
  * @param schedule runs the function once after the delay
  */
final class DownloadGate(
    slots: Int,
    perSecond: Int,
    missQueue: Int,
    missWait: FiniteDuration,
    backgroundQueue: Int,
    nanoTime: () => Long,
    schedule: (FiniteDuration, () => Unit) => Unit
) {
  import DownloadGate._

  require(slots >= 1, "wlxjury.thumbs.fetches must be at least 1")
  require(perSecond >= 1, "wlxjury.thumbs.rate-per-second must be at least 1")
  require(missQueue >= 1, "wlxjury.thumbs.miss-queue must be at least 1")
  require(missWait > Duration.Zero, "wlxjury.thumbs.miss-wait must be positive")

  private val spacingNanos = 1000000000L / perSecond
  private val backgroundSlots = math.max(1, slots - 1)

  private final class Waiter(val priority: Priority) {
    val admitted: Promise[Unit] = Promise[Unit]()
  }

  // all under `this`'s lock
  private var running = 0
  private var runningBackground = 0
  private var nextStart = Long.MinValue
  private var timerArmed = false
  private val misses = new ArrayDeque[Waiter]() // newest first
  private val background = new ArrayDeque[Waiter]() // oldest first

  private val admittedCount = new AtomicLong

  /** Runs `fetch` once a slot is free and the rate allows ([[DownloadGate]]), on the thread that lets it in; the slot
    * is held until its future ends.
    */
  def apply[T](priority: Priority)(fetch: => Future[T]): Future[T] =
    admit(priority).flatMap { _ =>
      val result =
        try fetch
        catch { case NonFatal(ex) => Future.failed(ex) }
      result.onComplete(_ => release(priority))(ExecutionContext.parasitic)
      result
    }(ExecutionContext.parasitic)

  private def admit(priority: Priority): Future[Unit] = {
    val waiter = new Waiter(priority)
    val dropped: Option[Waiter] = synchronized {
      priority match {
        case Miss(until) if until - nanoTime() <= 0 =>
          waiter.admitted.tryFailure(new WaitedTooLong)
          None
        case _: Miss =>
          misses.addFirst(waiter)
          if (misses.size > missQueue) Option(misses.pollLast()) else None
        case Background =>
          if (background.size >= backgroundQueue) {
            waiter.admitted.tryFailure(new QueueFull)
            None
          } else {
            background.addLast(waiter)
            None
          }
      }
    }
    dropped.foreach(_.admitted.tryFailure(new WaitedTooLong))
    pump()
    priority match {
      case Miss(until) if !waiter.admitted.isCompleted =>
        schedule(math.max(0L, until - nanoTime()).nanos, () => timeOut(waiter))
      case _ =>
    }
    waiter.admitted.future
  }

  /** A miss still waiting at its deadline leaves the queue, failed. */
  private def timeOut(waiter: Waiter): Unit = {
    val removed = synchronized(misses.remove(waiter))
    if (removed) waiter.admitted.tryFailure(new WaitedTooLong)
  }

  private def release(priority: Priority): Unit = {
    synchronized {
      running -= 1
      if (priority == Background) runningBackground -= 1
    }
    pump()
  }

  /** Lets in the waiters a free slot and the rate allow, misses first; arms the timer for the next start the rate
    * allows if one still waits for it.
    */
  private def pump(): Unit = {
    val (admitted, expired, wakeIn) = synchronized {
      var admitted = List.empty[Waiter]
      var expired = List.empty[Waiter]
      var wakeIn: Option[Long] = None
      var more = true
      while (more) {
        // a miss past its deadline whose timer hasn't run yet leaves, failed, without a slot or a start
        while (!misses.isEmpty && (misses.peekFirst().priority match {
            case Miss(until) => until - nanoTime() <= 0
            case Background  => false
          }))
          expired ::= misses.pollFirst()
        val next =
          if (running >= slots) None
          else if (!misses.isEmpty) Some(misses)
          else if (!background.isEmpty && runningBackground < backgroundSlots) Some(background)
          else None
        next match {
          case None        => more = false
          case Some(queue) =>
            val now = nanoTime()
            if (nextStart != Long.MinValue && now < nextStart) {
              if (!timerArmed) {
                timerArmed = true
                wakeIn = Some(nextStart - now)
              }
              more = false
            } else {
              val waiter = queue.pollFirst()
              nextStart = now + spacingNanos
              running += 1
              if (waiter.priority == Background) runningBackground += 1
              admittedCount.incrementAndGet()
              admitted ::= waiter
            }
        }
      }
      (admitted.reverse, expired, wakeIn)
    }
    expired.foreach(_.admitted.tryFailure(new WaitedTooLong))
    wakeIn.foreach(nanos => schedule(nanos.nanos, () => { synchronized { timerArmed = false }; pump() }))
    admitted.foreach { waiter =>
      // a slot taken for a waiter that has failed meanwhile (it can't: it left the queue to be let in) is given back
      if (!waiter.admitted.trySuccess(())) release(waiter.priority)
    }
  }

  /** A new miss's priority: its deadline `missWait` from now, for all its waits ([[DownloadGate]]). */
  def miss(): Miss = Miss(nanoTime() + missWait.toNanos)

  /** Done when `wait` is, or at the miss's deadline if that comes first: a wait before the gate (a miss's for the
    * writes under way of its file) bounded by the same deadline as its waits here. At once if the deadline has passed.
    */
  def untilDeadline(miss: Miss, wait: Future[Unit]): Future[Unit] = {
    val left = miss.until - nanoTime()
    if (wait.isCompleted || left <= 0) Future.unit
    else {
      val done = Promise[Unit]()
      wait.onComplete(_ => done.trySuccess(()))(ExecutionContext.parasitic)
      schedule(left.nanos, () => { done.trySuccess(()); () })
      done.future
    }
  }

  /** Whether a wait of `delay` from now would end past `priority`'s deadline (a miss's; a background download has
    * none): a miss's retry is not made then.
    */
  def pastDeadline(priority: Priority, delay: FiniteDuration): Boolean = priority match {
    case Miss(until) => nanoTime() + delay.toNanos >= until
    case Background  => false
  }

  /** The downloads let in so far (specs: every request to Wikimedia passes here). */
  private[services] def admitted: Long = admittedCount.get

  /** The downloads under way and those waiting (specs). */
  private[services] def runningNow: Int = synchronized(running)
  private[services] def waiting: Int = synchronized(misses.size + background.size)
}

object DownloadGate {

  /** Whose download: a miss of the image proxy, a juror waiting ([[Miss]]), or work in the background. */
  sealed trait Priority

  /** A miss, given up at `until` (the gate's clock, nanoseconds): [[DownloadGate.miss]]. */
  final case class Miss(until: Long) extends Priority
  case object Background extends Priority

  /** A miss reached its deadline waiting for a slot, or was dropped from a full queue. */
  final class WaitedTooLong extends Exception("Waited too long for a Wikimedia download")

  /** The background downloads' queue was full. */
  final class QueueFull extends Exception("Too many Wikimedia downloads waiting")

  /** The background downloads waiting at most: those of the runs under way, a few dozen at most. */
  val BackgroundQueue = 1000
}
