package views

import org.jsoup.nodes.{Element, Node, TextNode}

import scala.jdk.CollectionConverters._

/** What a view spec reads of an element as its users get it, not by its CSS classes (testing practices §6.1): the
  * words a screen reader reads, the marks drawn for the eye only, and the icons drawn. Markup only: no style sheet
  * is applied, so `display: none` set by CSS is not seen (`hidden` and `aria-hidden` are).
  */
object AccessibleText {

  /** What a screen reader reads of `e`, as the accessible name's text of its content: the parts hidden from it
    * (`aria-hidden="true"`, `hidden`) left out, the visually hidden words read; an element with `aria-labelledby`
    * read as the text of the elements it names, else one with a non-empty `aria-label` as that label, in place of
    * its content. Whitespace collapsed, as jsoup's `text` does.
    */
  def spoken(e: Element): String = words(e).replaceAll("\\s+", " ").trim

  private def hidden(e: Element): Boolean = e.attr("aria-hidden") == "true" || e.hasAttr("hidden")

  private def words(node: Node): String = node match {
    case t: TextNode                                      => t.getWholeText
    case e: Element if hidden(e)                          => ""
    case e: Element if labelledBy(e).nonEmpty             => " " + labelledBy(e).map(_.text).mkString(" ") + " "
    case e: Element if e.attr("aria-label").trim.nonEmpty => " " + e.attr("aria-label").trim + " "
    case e: Element                                       =>
      val inner = e.childNodes.asScala.map(words).mkString
      if (e.isBlock || e.normalName == "br") s" $inner " else inner
    case _ => ""
  }

  /** The elements `e`'s `aria-labelledby` names, found in its document; none outside a document. */
  private def labelledBy(e: Element): Seq[Element] =
    Option(e.ownerDocument).toSeq.flatMap { doc =>
      e.attr("aria-labelledby").trim.split("\\s+").toSeq.filter(_.nonEmpty).flatMap(id => Option(doc.getElementById(id)))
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
