package services
package distribution
package source

import testkit.Unique

import scala.collection.concurrent.TrieMap

/** An example's files by its spec's numbering: the spec's file `i` (from 1 to [[ExamplePages.Block]] - 1) is page id
  * `apply(i)`, of a block of page ids no other example has ([[Unique.pageIds]], testing practices §1.9a). A spec
  * keeps its numbering ("files 1-10", "file 2 by the board member") and maps it at the database's edge: `apply` for a
  * page id it writes or asks for, [[index]] for one it reads back. [[index]] refuses a page id outside the block, so
  * an assertion can't pass on another example's file.
  */
final class ExamplePages {
  private val base = Unique.pageIds(ExamplePages.Block).head - 1

  /** The page id of the spec's file `i`. */
  def apply(i: Long): Long = {
    require(i >= 1 && i < ExamplePages.Block, s"file $i: outside 1 to ${ExamplePages.Block - 1}")
    base + i
  }

  /** The page ids of the spec's files. */
  def apply(is: Iterable[Long]): Seq[Long] = is.map(apply(_)).toSeq

  /** The page ids of the spec's files, as a set. */
  def set(is: Iterable[Long]): Set[Long] = is.map(apply(_)).toSet

  /** The lowest and the highest page id of the block: `page_id BETWEEN lowest AND highest` is the example's files. */
  def lowest: Long = base + 1
  def highest: Long = base + ExamplePages.Block - 1

  /** The spec's number of the example's page id. */
  def index(pageId: Long): Long = {
    require(pageId > base && pageId < base + ExamplePages.Block, s"page id $pageId: not one of this example's")
    pageId - base
  }

  /** `File:Image<page id>.jpg`, the title of the spec's file `i`: no other example's file has it (a list is
    * resolved by title).
    */
  def title(i: Long): String = s"File:Image${apply(i)}.jpg"

  private val wikiNames = TrieMap.empty[String, String]

  /** The example's wiki account name of `base` ([[Unique.wikiName]]: `Board member <n>`), the same at each call of the
    * example: the account a fixture gives it and the authors of the files it names ("file 2 by the board member").
    * The app looks a wiki account up among every account (a root user's is a conflict of interest in every contest),
    * so no other example has it (testing practices §1.9a).
    */
  def wikiName(base: String): String = wikiNames.getOrElseUpdate(base, Unique.wikiName(base))
}

object ExamplePages {

  /** The page ids an example takes: its specs number their files below 6000. */
  val Block = 6000
}
