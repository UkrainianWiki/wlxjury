package db.scalikejdbc

import ua.org.wikimedia.wlx.jury.ThumbSizes

import java.util.concurrent.atomic.AtomicLong
import scala.collection.concurrent.TrieMap

/** Contests' thumbnail size schemes (`contest_jury.thumb_sizes`, V127), each kept `ttlMs` once read.
  *
  * @param now milliseconds
  */
class ContestThumbSizes(ttlMs: Long, now: () => Long) {

  /** A contest's version as a read saw it: the cache's generation ([[clear]] moves it) and the contest's own
    * ([[invalidate]] moves it).
    */
  private final case class Stamp(generation: Long, contest: Long)

  private final case class Entry(sizes: ThumbSizes, at: Long, version: Stamp)

  private val entries = TrieMap.empty[Long, Entry]
  private val versions = TrieMap.empty[Long, AtomicLong]
  private val generation = new AtomicLong

  /** The contest's version now: the generation read first, so a [[clear]] between the two reads still moves it. */
  private def version(contestId: Long): Stamp = {
    val g = generation.get
    Stamp(g, versions.getOrElseUpdate(contestId, new AtomicLong).get)
  }

  /** The contest's scheme: kept if read within `ttlMs`, else read with `load` and kept, unless an [[invalidate]] or a
    * [[clear]] came while it was read.
    */
  def get(contestId: Long)(load: => ThumbSizes): ThumbSizes = {
    val at = now()
    val before = version(contestId) // read BEFORE loading
    entries.get(contestId).filter(e => at - e.at < ttlMs && e.version == before).map(_.sizes).getOrElse {
      val sizes = load
      if (version(contestId) == before) entries.put(contestId, Entry(sizes, at, before))
      sizes
    }
  }

  /** Drops the contest's scheme, and a read of it under way: its next read loads it. Called AFTER the write that
    * changes it commits: a read that starts before the commit and ends after this is not kept.
    */
  def invalidate(contestId: Long): Unit = {
    versions.getOrElseUpdate(contestId, new AtomicLong).incrementAndGet()
    val _ = entries.remove(contestId)
  }

  /** Forgets every contest's, and a read under way. */
  def clear(): Unit = {
    generation.incrementAndGet()
    entries.clear()
    versions.clear()
  }
}

/** The app's contests' schemes, kept a minute ([[ContestJuryJdbc.thumbSizes]]): every page with thumbnails asks for
  * its contest's, so a page costs at most one small query a minute per contest (the own-gallery plan §3.5).
  *
  * A flip ([[ContestJuryJdbc.setThumbSizes]]) is followed, once committed, by its [[invalidate]] (db practices §3.4).
  * A page rendered around a flip may ask for either scheme's widths, which is harmless: the image proxy serves both at
  * all times. The minute bounds a change from outside the app (root's SQL). It assumes one app instance, as
  * [[RoundImageCounts]] does. Tests that truncate the tables, which reuses contest ids, [[clear]] it before each
  * example.
  */
object ContestThumbSizes extends ContestThumbSizes(60 * 1000L, () => System.currentTimeMillis())
