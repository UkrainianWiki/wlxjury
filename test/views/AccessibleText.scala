package views

import org.jsoup.nodes.Element

import scala.jdk.CollectionConverters._

/** What a view spec reads of an element as its users get it, not by its CSS classes (testing practices §6.1): the
  * words a screen reader reads, the marks drawn for the eye only, and the icons drawn.
  */
object AccessibleText {

  /** What a screen reader reads of `e`: its text without the parts hidden from it (`aria-hidden="true"`), the
    * visually hidden words included.
    */
  def spoken(e: Element): String = {
    val read = e.clone()
    read.select("[aria-hidden=true]").remove()
    read.text
  }

  /** The text of the parts of `e` drawn for the eye only (`aria-hidden="true"`, the outermost of them), in order. */
  def shown(e: Element): String =
    e.select("[aria-hidden=true]").asScala.filterNot(_.parents.asScala.exists(_.attr("aria-hidden") == "true"))
      .map(_.text).filter(_.nonEmpty).mkString(" ")

  /** The Bootstrap Icons drawn in `e`, in order, by their glyph's name (`<i class="bi bi-check-lg">`: "check-lg"):
    * which icon a user sees, the class being the glyph itself (§6.1's exception), never its colour or place.
    */
  def glyphs(e: Element): Seq[String] =
    e.select("i.bi").asScala.toSeq.flatMap(_.classNames.asScala.find(c => c.startsWith("bi-")).map(_.stripPrefix("bi-")))
}
