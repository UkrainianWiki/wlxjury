package testkit

import java.util.concurrent.ConcurrentHashMap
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

  /** A contest year no other call returns, from 3001, above every year a spec writes itself: for a WLx contest whose
    * country categories (`Category:Images from <name> <year> in <country>`, `ContestCountries.prefixes`) must be the
    * example's own. A category's title is a key compared by the column's collation, accents and case ignored, so
    * another example's `… 2026 in Bénin` would be its `… 2026 in Benin` (testing practices §2.1a).
    */
  def year(): Int = Math.toIntExact(3000 + next())

  /** `-<n>`, to append to a name or an email's local part. */
  def tag(): String = s"-${next()}"

  /** `<local>-<n>@<domain>`: an address no other account of the JVM has. */
  def email(local: String, domain: String = "example.com"): String = s"$local${tag()}@$domain"

  /** `<base> <n>`: a name no other call returns. */
  def name(base: String): String = s"$base ${next()}"

  /** `<base> <n>`, or `<base>_<n>` for a base written with underscores (`Board_member`): a wiki account name no
    * other call returns, for an account's `users.wiki_account` and the files' authors that name it. The app looks a
    * wiki account up among every account, not the example's contest only (another account with the name on the edit
    * form, a verified name's owner, sign-in by Wikimedia, the root users in every contest's conflicts of interest),
    * so a name two examples in flight both write lets one see the other's account (testing practices §1.9a). The
    * number keeps the base's separator, so a base in MediaWiki's form (the first letter capitalized, spaces, as the
    * app stores it) gives a name in that form, and one with underscores the same name as MediaWiki writes it in a
    * link; `.replace(' ', '_')` of one gives the other's form of the same name.
    */
  def wikiName(base: String): String = {
    require(base.nonEmpty && base.trim == base, s"a base without spaces at its ends: '$base'")
    val separator = if (base.contains('_') && !base.contains(' ')) "_" else " "
    s"$base$separator${next()}"
  }

  /** `count` consecutive page ids no other call returns, from [[FirstPageId]] up. */
  def pageIds(count: Int): Seq[Long] = {
    require(count >= 0, s"count $count")
    val first = pages.getAndAdd(count.toLong)
    first until first + count
  }

  /** A block of [[MonumentBlock.Size]] numbers of `range` for the example's monuments: ids of its own in the lists'
    * form (`NN-NNN-NNNN`), where a spec's assertions need the form (a region is the id's first two digits, a sub-region
    * its first six). The `monument` table is keyed by id and `TestData.insertMonuments` upserts, so a spec in flight
    * beside another that writes the same id replaces the other's row, its name and `adm1` (the parallel-tests plan's
    * specs-ab: `MonumentControllerSpec`'s `07-101-0001`, named by `GroupedListSpec`). Each spec that writes monument
    * rows in the lists' form takes its own range of the last four digits, which no other spec uses:
    *
    * | range     | spec                     |
    * |-----------|--------------------------|
    * | 1000-2999 | `GroupedListSpec`        |
    * | 3000-3999 | `RoundListDbSpec`        |
    * | 4000-4499 | `RegionMenuSpec`         |
    * | 4500-4699 | `HelpLinksPageSpec`      |
    * | 4700-5299 | `RoundImageReadParitySpec` (six blocks an example) |
    * | 8000-8099 | `MonumentCardRegionSpec` |
    * | 9000-9999 | `MonumentControllerSpec` |
    *
    * Below 1000: the fixed ids of specs that write no monument row (an image's monument id only), the serial specs'
    * (`MonumentListImportSpec`) and `RegionStatSpec`'s and `MonumentSpec`'s
    * `<region>-<n>-0001`. The calls with one range take its blocks in turn, from a counter of the range's: a block
    * comes back only after all the others, a finished example's by then (a spec's range has a block for many more
    * examples than run at once), whose rows the new example's upsert replaces before it reads them.
    */
  def monuments(range: Range): MonumentBlock = {
    require(
      range.step == 1 && range.nonEmpty && range.start >= 0 && range.last <= 9999 &&
        range.size % MonumentBlock.Size == 0,
      s"a range of whole blocks of four-digit numbers: $range")
    val taken = monumentBlocks.computeIfAbsent(range.start, _ => new AtomicLong(0)).getAndIncrement()
    MonumentBlock(range.start + (taken % (range.size / MonumentBlock.Size)).toInt * MonumentBlock.Size)
  }

  /** The blocks each range (by its start) gave. */
  private val monumentBlocks = new ConcurrentHashMap[Int, AtomicLong]()

  /** [[MonumentBlock.Size]] monument numbers from `first`: an example's own (see [[monuments]]). */
  final case class MonumentBlock(first: Int) {

    /** `id` (`<prefix><nnnn>`, as a spec writes it: `07-101-0002`) with its last four digits `n`, below
      * [[MonumentBlock.Size]], moved into the block: `07-101-<first + n>`. The order of the ids of one prefix stays.
      */
    def apply(id: String): String = id match {
      case MonumentBlock.Written(prefix, n) if n.toInt < MonumentBlock.Size => f"$prefix${first + n.toInt}%04d"
      case _ => throw new IllegalArgumentException(s"not <prefix><four digits below ${MonumentBlock.Size}>: $id")
    }
  }

  object MonumentBlock {

    /** The numbers of a block. */
    val Size = 10

    private val Written = """(.*)(\d{4})""".r
  }
}
