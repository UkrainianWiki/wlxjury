package testkit

import java.util.concurrent.atomic.AtomicLong

/** Values a fixture must not share with another example: an account's email (`users.email` is unique), a name a
  * spec asserts on or that has a unique key (a live series' name), a file's Commons page id (`images.page_id`, the
  * file's key, from Wikimedia, not the database). Ids the database assigns are not here: a fixture takes the id its
  * insert returns (testing practices §1.9a).
  *
  * Each call returns a value no other call in this JVM returned, also when examples of several specs run at once:
  * a counter per JVM, as each test JVM has its own database (testing practices §8.5), whose rows a cleanup once per
  * fork would keep for the whole run, so a value must never come back within the JVM. A sequence in the database
  * would be unique across JVMs too, which none needs, at a statement per value.
  */
object Unique {

  private val counter = new AtomicLong(0)

  /** The first page id [[pageIds]] gives: above the page ids specs write themselves (small numbers, a few in the
    * hundreds of millions) and those `RoundPhaseFixtures.phaseContest` derives from its contest's assigned id
    * (`1000 × id + n`, from 1,000,000,000: half a million contests in a JVM before they reach this), and below
    * `Int.MaxValue`, as Commons' own are.
    */
  val FirstPageId: Long = 1500000000L

  private val pages = new AtomicLong(FirstPageId)

  /** A number no other call returns. */
  def next(): Long = counter.incrementAndGet()

  /** `-<n>`, to append to a name or an email's local part. */
  def tag(): String = s"-${next()}"

  /** `<local>-<n>@<domain>`: an address no other account of the JVM has. */
  def email(local: String, domain: String = "example.com"): String = s"$local${tag()}@$domain"

  /** `<base> <n>`: a name no other call returns. */
  def name(base: String): String = s"$base ${next()}"

  /** `count` consecutive page ids no other call returns, from [[FirstPageId]] up. */
  def pageIds(count: Int): Seq[Long] = {
    require(count >= 0, s"count $count")
    val first = pages.getAndAdd(count.toLong)
    first until first + count
  }
}
