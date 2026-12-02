package views

import org.jsoup.nodes.Element

/** An element's text as it reads on the page, without its help links (snippets/helpLink: the icon's
  * visually hidden words and the word joiner before it), so that a test of a heading's, a label's or a
  * line's words doesn't change when the help-link principle gives it an icon (docs/ui/practices.md §4.4).
  */
object HelpLinksCheck {

  def visibleText(e: Element): String =
    Option(e).fold("") { el =>
      val copy = el.clone()
      copy.select("span.wlx-help-joiner, a.help-link").remove()
      copy.text
    }
}
