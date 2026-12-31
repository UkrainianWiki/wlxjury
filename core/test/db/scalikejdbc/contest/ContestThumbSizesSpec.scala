package db.scalikejdbc
package contest

import org.specs2.mutable.Specification
import testkit.ExamplesAtOnce
import ua.org.wikimedia.wlx.jury.ThumbSizes

import java.util.concurrent.atomic.{AtomicInteger, AtomicLong}

/** The contests' schemes kept once read ([[ContestThumbSizes]]), as values: each example on a cache and a clock of its
  * own, none of the app's.
  */
class ContestThumbSizesSpec extends Specification with ExamplesAtOnce {
  override protected def parallelReason: String = "each example builds its own cache and clock"

  /** A cache kept a minute on a clock of its own; the clock; the number of reads. */
  private def cache() = {
    val clock = new AtomicLong(1000L)
    (new ContestThumbSizes(60000L, () => clock.get), clock, new AtomicInteger)
  }

  "a contest's scheme" should {

    "be read once, and kept for the minute after it" in {
      val (sizes, clock, reads) = cache()
      def read(s: ThumbSizes) = sizes.get(1L) { reads.incrementAndGet(); s }
      val first = read(ThumbSizes.Standard)
      clock.addAndGet(59999L)
      val kept = read(ThumbSizes.Legacy)
      clock.addAndGet(1L)
      val again = read(ThumbSizes.Legacy)
      (first, kept, again, reads.get) === ((ThumbSizes.Standard, ThumbSizes.Standard, ThumbSizes.Legacy, 2))
    }

    "be read again once invalidated, another contest's kept" in {
      val (sizes, _, reads) = cache()
      def read(id: Long, s: ThumbSizes) = sizes.get(id) { reads.incrementAndGet(); s }
      read(1L, ThumbSizes.Legacy)
      read(2L, ThumbSizes.Legacy)
      sizes.invalidate(1L)
      (read(1L, ThumbSizes.Standard), read(2L, ThumbSizes.Standard), reads.get) ===
        ((ThumbSizes.Standard, ThumbSizes.Legacy, 3))
    }

    "not be kept from a read an invalidation came in, the write it followed committed meanwhile" in {
      val (sizes, _, reads) = cache()
      val during = sizes.get(1L) { sizes.invalidate(1L); reads.incrementAndGet(); ThumbSizes.Legacy }
      val after = sizes.get(1L) { reads.incrementAndGet(); ThumbSizes.Standard }
      (during, after, reads.get) === ((ThumbSizes.Legacy, ThumbSizes.Standard, 2))
    }

    "be read again after a clear, and not kept from a read a clear came in" in {
      val (sizes, _, reads) = cache()
      sizes.get(1L)(ThumbSizes.Legacy)
      sizes.clear()
      // a read while a clear came: answered, not kept
      val during = sizes.get(1L) { sizes.clear(); reads.incrementAndGet(); ThumbSizes.Standard }
      val after = sizes.get(1L) { reads.incrementAndGet(); ThumbSizes.Legacy }
      (during, after, reads.get) === ((ThumbSizes.Standard, ThumbSizes.Legacy, 2))
    }
  }
}
