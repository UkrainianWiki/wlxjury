package db.scalikejdbc

import org.intracer.wmua.ThumbSizes

import java.util.concurrent.atomic.AtomicLong
import scala.collection.concurrent.TrieMap

/** Contests' thumbnail size schemes (`contest_jury.thumb_sizes`, V127), each kept `ttlMs` once read.
  *
  * @param now milliseconds
  */
class ContestThumbSizes(ttlMs: Long, now: () => Long) {

  private final case class Entry(sizes: ThumbSizes, at: Long, generation: Long)

  private val entries = TrieMap.empty[Long, Entry]
  private val generation = new AtomicLong

  /** The contest's scheme: kept if read within `ttlMs`, else read with `load` and kept, unless a [[clear]] came
    * while it was read.
    */
  def get(contestId: Long)(load: => ThumbSizes): ThumbSizes = {
    val at = now()
    val g = generation.get
    entries.get(contestId).filter(e => at - e.at < ttlMs && e.generation == g).map(_.sizes).getOrElse {
      val sizes = load
      if (generation.get == g) entries.put(contestId, Entry(sizes, at, g))
      sizes
    }
  }

  /** Drops the contest's scheme: its next read loads it. */
  def invalidate(contestId: Long): Unit = { val _ = entries.remove(contestId) }

  /** Forgets every contest's, and a read under way. */
  def clear(): Unit = {
    generation.incrementAndGet()
    entries.clear()
  }
}

/** The app's contests' schemes, kept a minute ([[ContestJuryJdbc.thumbSizes]]): every page with thumbnails asks for
  * its contest's, so a page costs at most one small query a minute per contest (the own-gallery plan §3.5).
  *
  * A flip ([[ContestJuryJdbc.setThumbSizes]]) drops the contest's entry. A page read just before or after a flip may
  * ask for either scheme's widths for a minute at most, which is harmless: the image proxy serves both at all times.
  * It assumes one app instance, as [[RoundImageCounts]] does. Tests that truncate the tables, which reuses contest
  * ids, [[clear]] it before each example.
  */
object ContestThumbSizes extends ContestThumbSizes(60 * 1000L, () => System.currentTimeMillis())
